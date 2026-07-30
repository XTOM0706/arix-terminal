package com.arix.terminal

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 终端后端绑定服务。主 App 经 AIDL 绑定驱动。
 *  - 环境安装/重置：TerminalEnv（解压原版 bootstrap + 安置 proot）。
 *  - 一次性 exec：proot 管道跑一条命令、stdout/stderr 合流干净输出（AI linux_exec 用）。
 *  - 长驻管道进程：stdin 可持续写、stderr 分离（MCP stdio server 用）。
 * 人用的交互终端不在这儿——那是终端 App 自己的 TermActivity（Termux TerminalView 自带 pty）。
 * 三者跑在同一前缀 → AI 装的包，人一进终端就能用。
 */
private const val TAG = "TerminalService"

class TerminalService : Service() {

    private val io = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val procs = ConcurrentHashMap<String, Job>()
    private val idSeq = AtomicInteger(1)

    /** 关 stdin 的哨兵（空数组不能兼作哨兵，那是"写 0 字节"）。 */
    private val EOF = ByteArray(0)

    /**
     * 一次性 exec 的服务端硬上限。客户端那层 `withTimeoutOrNull` 只让**调用方**返回，
     * 打断不了阻塞在 read 上的这条线，进程会一直跑下去。装大包确实要久，所以给得宽。
     */
    private val EXEC_MAX_MS = 30L * 60 * 1000

    /**
     * 一个长驻子进程：stdin 走**专用队列线程**——binder 线程绝不能直接写管道，
     * 对端不读时 64K 管道写满会把 binder 线程连同调用方持有的锁一起阻塞死。
     */
    private inner class Job(val id: String, val proc: Process) {
        private val queue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
        @Volatile private var stopped = false
        @Volatile var death: IBinder.DeathRecipient? = null
        @Volatile var cbBinder: IBinder? = null

        private val writer = Thread {
            try {
                while (true) {
                    val chunk = queue.take()
                    if (chunk === EOF) { proc.outputStream.close(); break }
                    proc.outputStream.write(chunk)
                    proc.outputStream.flush()
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; name = "stdin-$id"; start() }

        fun enqueue(data: ByteArray) { if (!stopped) queue.offer(data) }

        /**
         * 收尾：停写线程、关三条流、摘死亡通知。
         * **调用前必须确保子进程已死**（killJob 先 destroy、waiter 是 waitFor 返回后才调）——
         * interrupt() 打断不了阻塞在 java.io 流 write 上的线程（只有 NIO 通道可中断），
         * 靠的是子进程一死管道读端关闭、那次 write 拿 EPIPE 失败退出。
         * 若在进程还活着时 release()，等于把 fd 从正在 write 的线程脚下抽走，
         * fd 号被复用后那些字节会写进另一个无关的文件。
         */
        fun release() {
            stopped = true
            writer.interrupt()
            try { proc.outputStream.close() } catch (_: Exception) {}
            try { proc.inputStream.close() } catch (_: Exception) {}
            try { proc.errorStream.close() } catch (_: Exception) {}
            death?.let { d -> try { cbBinder?.unlinkToDeath(d, 0) } catch (_: Exception) {} }
            death = null; cbBinder = null
        }
    }

    /**
     * 杀一条作业并收尾。
     *
     * **先 destroyForcibly 并等它真死，再 release**：`destroy()` 只发 SIGTERM 且是异步的，
     * proot 那棵进程树对 TERM 更是常常不理（见 Proot.run 的注释）。若在进程还活着时就 release()，
     * 等于把 fd 从正在 write 的 stdin 线程脚下抽走 —— 正是 [Job.release] 文档里写的那种
     * 「fd 号被复用后字节写进另一个文件」。等不到就只能放手，但至少不是立刻抽。
     */
    private fun killJob(id: String) {
        val job = procs.remove(id) ?: return
        try { job.proc.destroyForcibly() } catch (_: Exception) {}
        try { job.proc.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
        job.release()
    }

    /** 在 proot 里起一条命令（管道式）。mergeStderr=true 给 AI 单一干净流，false 给 stdio 协议。 */
    private fun startProot(command: String, cwd: String?, mergeStderr: Boolean): Process {
        val guest = if (cwd.isNullOrBlank()) TerminalEnv.GUEST_HOME else cwd
        val full = "cd ${shQuote(guest)} 2>/dev/null; $command"
        val argv = TerminalEnv.buildLaunchArgv(this, interactive = false, command = full)
        return ProcessBuilder(argv).apply {
            directory(TerminalEnv.prootDir(this@TerminalService))
            environment().putAll(TerminalEnv.buildEnv(this@TerminalService, interactive = false))
            redirectErrorStream(mergeStderr)
        }.start()
    }

    /** 把一个流抽干、按块回调（守护线程，流关了自然结束）。 */
    private fun pump(name: String, ins: java.io.InputStream, onChunk: (ByteArray) -> Unit) {
        Thread {
            val buf = ByteArray(8192)
            try {
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n > 0) onChunk(buf.copyOf(n))
                }
            } catch (_: Exception) {}
        }.apply { isDaemon = true; this.name = name }.start()
    }

    private fun ITerminalCallback?.env(kind: String, msg: String) {
        try { this?.onEnvEvent(kind, msg) } catch (_: Exception) {}
    }

    private val binder = object : ITerminalService.Stub() {

        override fun isReady(): Boolean = TerminalEnv.isInstalled(this@TerminalService)
        override fun bootstrapInfo(): String = TerminalEnv.info(this@TerminalService)

        /**
         * 给 AI 的环境简报。全是本地状态读取（prefs + 文件存在性），没有 IO 等待，
         * 在 binder 线程上直接算掉即可 —— 唯一一个可能慢的是 usernsSupported 的首次探测
         * （真起一个命名空间跑 true，3 秒超时兜底），结果有缓存，之后都是常数时间。
         */
        override fun aiBrief(): String =
            runCatching { TerminalBrief.forAi(this@TerminalService) }
                .getOrElse { "ARIX TERMINAL — environment state unavailable (${it.message}).\n" }

        /**
         * 图形化开关/启停。**同步执行**：每个动作都只是翻个 pref 或 fork 一个进程，不等它跑完
         * （X server 与 Xvnc 都是起完就返回、由各自的日志线程接管），binder 线程不会被占住。
         * 唯一会阻塞一下的是 stop 里等子进程死那 2 秒，可接受。
         */
        override fun gfxControl(op: String?): String =
            runCatching { com.arix.terminal.gfx.GfxControl.run(this@TerminalService, op) }
                .getOrElse { "Graphics control failed: ${it.message ?: it.toString()}" }

        override fun ensureInstalled(cb: ITerminalCallback?) {
            io.launch {
                try {
                    if (TerminalEnv.isInstalled(this@TerminalService)) { cb.env("done", "已就绪"); return@launch }
                    TerminalEnv.install(this@TerminalService) { cb.env("progress", it) }
                    cb.env("done", "环境已就绪")
                } catch (e: Throwable) { cb.env("error", e.message ?: e.toString()) }
            }
        }

        override fun resetEnv(cb: ITerminalCallback?) {
            io.launch {
                try {
                    TerminalEnv.reset(this@TerminalService) { cb.env("progress", it) }
                    cb.env("done", "已重置")
                } catch (e: Throwable) { cb.env("error", e.message ?: e.toString()) }
            }
        }

        // —— 长驻管道进程（MCP stdio server 用）：stdin 持续写，stderr 与 stdout 分开 ——
        override fun openProcess(command: String?, cwd: String?, cb: ITerminalCallback?): String {
            if (!TerminalEnv.isInstalled(this@TerminalService)) { cb.env("error", "环境未安装，请先 ensureInstalled"); return "" }
            val id = "p" + idSeq.getAndIncrement()
            val p = try {
                startProot(command ?: "true", cwd, mergeStderr = false)
            } catch (e: Throwable) { cb.env("error", e.message ?: e.toString()); return "" }
            val job = Job(id, p)
            procs[id] = job

            pump("out-$id", p.inputStream) { bytes ->
                // 回调是 oneway，异步事务缓冲写满会抛 TransactionTooLargeException：对 JSON-RPC 来说
                // 那是丢一整条响应、调用方只能干等超时。至少留个日志，别静静吞掉。
                try { cb?.onOutput(id, bytes) } catch (e: Exception) { Log.w(TAG, "onOutput($id) 丢块：${e.message}") }
            }
            pump("err-$id", p.errorStream) { bytes -> cb.env("stderr", String(bytes)) }

            // 调用方（主 App）死了就别把 MCP server 留在这儿空跑
            val death = IBinder.DeathRecipient { killJob(id) }
            try { cb?.asBinder()?.linkToDeath(death, 0); job.death = death; job.cbBinder = cb?.asBinder() } catch (_: Exception) {}

            Thread {
                val code = try { p.waitFor() } catch (_: Exception) { -1 }
                // 只有摘到自己这条才收尾；被 killJob 抢先摘走的话它已经 release 过了
                if (procs.remove(id) != null) job.release()
                try { cb?.onExit(id, code) } catch (_: Exception) {}
            }.apply { isDaemon = true; name = "wait-$id" }.start()

            return id
        }

        override fun writeStdin(jobId: String?, data: ByteArray?) {
            if (data == null) return
            // 不在 binder 线程上直接写：对端不读时管道满会阻塞住整条调用链
            procs[jobId ?: return]?.enqueue(data)
        }

        override fun closeStdin(jobId: String?) { procs[jobId ?: return]?.enqueue(EOF) }

        override fun killProcess(jobId: String?) { killJob(jobId ?: return) }

        // —— 一次性命令（AI linux_exec 用）：proot 管道，干净输出 ——
        //
        // 这条路以前起了进程却**不登记进 procs**，于是：killProcess(jobId) 是空操作（AI 停不掉自己起的命令）、
        // onDestroy 的清场也漏掉它们、而且没有任何超时兜底 —— 跑一条 `top`/`ping` 就永久泄漏一棵 proot 树。
        // 现在与 openProcess 一样登记 + 收尾，另加一道服务端硬上限（客户端那层超时只能让调用方自己返回，
        // 打断不了阻塞在 read 上的这条线，进程照跑）。
        override fun exec(command: String?, cwd: String?, cb: ITerminalCallback?): String {
            val jobId = "e" + idSeq.getAndIncrement()
            io.launch {
                var job: Job? = null
                try {
                    if (!TerminalEnv.isInstalled(this@TerminalService)) {
                        cb.env("error", "环境未安装"); try { cb?.onExit(jobId, -1) } catch (_: Exception) {}; return@launch
                    }
                    val p = startProot(command ?: "true", cwd, mergeStderr = true)   // AI 要单一干净流
                    job = Job(jobId, p).also { procs[jobId] = it }

                    // 硬上限看门狗：到点直接 destroyForcibly，read 那头会因管道关闭而返回 -1
                    val deadline = Thread {
                        try { if (!p.waitFor(EXEC_MAX_MS, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                            Log.w(TAG, "exec($jobId) 超过 ${EXEC_MAX_MS / 1000}s，强杀")
                            cb.env("error", "命令超时被终止（超过 ${EXEC_MAX_MS / 60000} 分钟）")
                            runCatching { p.destroyForcibly() }
                        } } catch (_: Exception) {}
                    }.apply { isDaemon = true; name = "deadline-$jobId" }.also { it.start() }

                    val buf = ByteArray(8192); val ins = p.inputStream
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        if (n > 0) try { cb?.onOutput(jobId, buf.copyOf(n)) } catch (_: Exception) {}
                    }
                    val code = try { p.waitFor() } catch (_: Exception) { -1 }
                    deadline.interrupt()
                    try { cb?.onExit(jobId, code) } catch (_: Exception) {}
                } catch (c: CancellationException) {
                    throw c
                } catch (e: Throwable) {
                    cb.env("error", e.message ?: e.toString())
                    try { cb?.onExit(jobId, -1) } catch (_: Exception) {}
                } finally {
                    // 被 killProcess 抢先摘走的话它已经 release 过了，这里只收自己那条
                    if (job != null && procs.remove(jobId) != null) job.release()
                }
            }
            return jobId
        }
    }

    private fun shQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        procs.keys.toList().forEach { killJob(it) }
        io.cancel()
        super.onDestroy()
    }
}
