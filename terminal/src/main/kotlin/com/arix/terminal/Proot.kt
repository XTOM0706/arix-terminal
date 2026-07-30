package com.arix.terminal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import android.content.Context

/**
 * 在 proot 环境里跑一条命令并拿回输出——给包管理、文件管理这些 UI 用的同步小助手。
 * （AI 那条路走的是 TerminalService.exec 的跨进程流式接口；这里是本进程内直接跑，简单得多。）
 */
object Proot {

    /**
     * 累积输出的硬上限（字符）。`apt-get upgrade` 一类命令会刷海量下载进度，
     * 无界 StringBuilder 会一路涨到 OOM——而 `catch (Exception)` **抓不住 OutOfMemoryError**
     * （本项目有崩溃前科），所以必须从源头把内存框住，而不是指望事后去 catch。
     * 超过就丢最前面的旧内容：人看的是最新输出，装包/查询也只关心尾部结论。
     */
    private const val MAX_OUTPUT_CHARS = 1_000_000

    private fun appendBounded(sb: StringBuilder, t: String) {
        sb.append(t)
        if (sb.length > MAX_OUTPUT_CHARS) sb.delete(0, sb.length - MAX_OUTPUT_CHARS)
    }

    data class Result(val output: String, val exitCode: Int) {
        val ok: Boolean get() = exitCode == 0
        val lines: List<String> get() = output.lineSequence().filter { it.isNotBlank() }.toList()
    }

    /**
     * 跑一条命令。[onChunk] 非空时边跑边回传（装包这种长任务要看着进度）。
     * stdout/stderr 合流：这些 UI 场景要的是"人看的输出"，分流反而麻烦。
     */
    suspend fun run(
        ctx: Context,
        command: String,
        cwd: String? = null,
        timeoutMs: Long = 120_000,
        onChunk: ((String) -> Unit)? = null,
    ): Result = withContext(Dispatchers.IO) {
        if (!TerminalEnv.isInstalled(ctx)) {
            // 首次可能还没装（用户装了发行版但没开过交互终端就让 AI 执行命令）→ 补装一次，
            // 别直接报错（对齐 TermActivity / TerminalService.ensureInstalled 的自动安装）。
            runCatching { TerminalEnv.install(ctx) {} }
            if (!TerminalEnv.isInstalled(ctx)) return@withContext Result("终端环境尚未安装完成", -1)
        }
        val guest = cwd?.takeIf { it.isNotBlank() } ?: TerminalEnv.GUEST_HOME
        val full = "cd '${guest.replace("'", "'\\''")}' 2>/dev/null; $command"
        val argv = TerminalEnv.buildLaunchArgv(ctx, interactive = false, command = full)
        val proc = ProcessBuilder(argv).apply {
            directory(TerminalEnv.prootDir(ctx))
            environment().putAll(TerminalEnv.buildEnv(ctx, interactive = false))
            redirectErrorStream(true)
        }.start()

        // 取消兜底：读循环阻塞在 ins.read() 上，没有挂起点，协程取消永远到不了下面的 catch。
        // 挂一个 job 完成回调——取消/正常结束都强杀进程，被杀掉后阻塞的 read 立刻返回 -1、循环退出。
        // destroy() 对 proot 常杀不干净（它 fork 出子进程），destroyForcibly() 才断得掉。
        val killer = coroutineContext.job.invokeOnCompletion { runCatching { proc.destroyForcibly() } }

        val sb = StringBuilder()
        // 逐块读+增量解码：中文输出被 8K 块切开时，逐块 String(bytes) 会切出乱码
        val utf8 = Utf8Streamer()

        // 超时看门狗**必须是独立线程**：下面那圈的 deadline 检查在阻塞的 ins.read() 之前，
        // 命令只要不产出任何字节（sleep、dpkg 抢锁、网络挂起），就永远走不到检查那一行 ——
        // timeoutMs 形同虚设、协程永久挂住。杀掉进程后 read 才会返回 -1 让循环退出。
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                if (!proc.waitFor(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                    timedOut.set(true)
                    runCatching { proc.destroyForcibly() }
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {}
        }.apply { isDaemon = true; name = "proot-timeout" }.also { it.start() }

        try {
            val buf = ByteArray(8192)
            val ins = proc.inputStream
            while (true) {
                // 每圈显式检查取消：被 killer 打断后这里会抛 CancellationException，走下面重抛
                ensureActive()
                val n = ins.read(buf)
                if (n < 0) break
                if (n > 0) {
                    val t = utf8.decode(buf.copyOf(n))
                    if (t.isNotEmpty()) { appendBounded(sb, t); onChunk?.invoke(t) }
                }
            }
            val tail = utf8.flush()
            if (tail.isNotEmpty()) { appendBounded(sb, tail); onChunk?.invoke(tail) }
            if (timedOut.get()) sb.append("\n[超时，已中止]")
        } catch (c: CancellationException) {
            throw c              // 取消必须重抛原件，别被下面的 catch(Exception) 吞掉
        } catch (_: Exception) {
        } finally {
            killer.dispose()     // 正常结束就摘掉回调，别把它挂在协程树上
            watchdog.interrupt()
        }
        val code = runCatching { proc.waitFor() }.getOrDefault(-1)
        Result(sb.toString(), code)
    }
}

/**
 * 增量 UTF-8 解码器：按块读的流里，一个中文字常被切在两块之间；
 * 逐块解码会让两边各得一个 U+FFFD。这里把不完整的尾巴留到下一块。
 */
internal class Utf8Streamer {
    private val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
        .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
    private var pending = ByteArray(0)

    fun decode(data: ByteArray): String {
        if (data.isEmpty() && pending.isEmpty()) return ""
        val buf = java.nio.ByteBuffer.wrap(pending + data)
        val out = java.nio.CharBuffer.allocate(buf.remaining() + 1)
        decoder.decode(buf, out, false)
        pending = ByteArray(buf.remaining()).also { buf.get(it) }
        out.flip()
        return out.toString()
    }

    fun flush(): String {
        if (pending.isEmpty()) return ""
        val buf = java.nio.ByteBuffer.wrap(pending)
        val out = java.nio.CharBuffer.allocate(pending.size + 1)
        decoder.decode(buf, out, true)
        decoder.flush(out)
        pending = ByteArray(0)
        out.flip()
        return out.toString()
    }
}
