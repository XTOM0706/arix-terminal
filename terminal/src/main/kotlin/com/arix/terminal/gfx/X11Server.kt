package com.arix.terminal.gfx

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import java.io.File

/**
 * X11 后端：**X server 不在我们的 APK 里**，来自另一个独立安装的 App。
 *
 * ## 为什么必须是外部 App（这是法律约束，不是技术选择）
 * 能用的成熟 Android X server 只有 termux-x11 的 `lorie`，它是 **GPL-3.0**。
 * 把它编进 `com.arix.terminal` 会让**整个 APK** 变成 GPLv3 派生作品。
 * 而「X 客户端连 X server」是公开协议下的跨进程通信，与任何 X 应用连 Xorg 的关系一样，
 * 不构成派生作品 —— 所以这里只做**启动方**，一行 GPL 代码都不进我们的包。
 * （🔶 这是法律推断不是律师意见，但与我们本来就是多 App 的架构天然契合。）
 *
 * ## 启动链为什么是 app_process 而不是 startService
 * X server 必须以「能写到 socket 目录」的 uid 运行 —— 那个目录是**我们的**私有目录
 * （[GraphicsEnv.hostX11Dir]）。装在别的包里的 Service 是别的 uid，写不进来。
 * 所以走官方为第三方集成留的口子：用 `app_process` 把对方 APK 里的入口类
 * **在我们自己的 uid 下**跑起来（`CLASSPATH` 指向对方的 apk 文件，`TMPDIR` 指向我们的目录）。
 * 官方的 Loader / 广播 / 签名校验那一整套是给「Termux 与 Termux:X11 两个 uid」的场景准备的，
 * 我们这条路用不上。
 *
 * server 起来后会周期性广播自己的 Binder，直到显示端（对方 App 的 Activity）连上 —— 所以
 * [start] 之后要 [openViewer]。
 *
 * ⚠ 全文件真机未验证：`app_process` 在 targetSdk 28 的 App 里能否 exec、
 * 对方入口类名是否随版本变动、socket 是否真落在我们给的 TMPDIR 下，都只能上机看。
 */
object X11Server {

    private const val TAG = "X11Server"

    private const val UI_PREFS = "term_ui"
    private const val KEY_FLAGS = "gfx_x11_flags"

    /**
     * 认得的 X server App，**按优先级排**。
     *
     * @param entry `app_process` 要跑的入口类全名。fork 出来的包如果换了包名但没改类名，
     *   这里就得单列一条 —— 类名是跨 App 边界的契约，不会因为 applicationId 改了而自动跟着变。
     * @param viewer 显示端 Activity（server 广播 Binder 给它）。
     */
    data class ServerApp(
        val pkg: String,
        val label: String,
        val entry: String,
        val viewer: String,
    )

    val KNOWN: List<ServerApp> = listOf(
        // 我们自己的 fork（尚未构建；一旦有了就自动优先用它）。
        ServerApp("com.arix.x11", "Arix X11", "com.termux.x11.CmdEntryPoint", "com.termux.x11.MainActivity"),
        // 官方 Termux:X11（nightly）。
        ServerApp("com.termux.x11", "Termux:X11", "com.termux.x11.CmdEntryPoint", "com.termux.x11.MainActivity"),
    )

    /** 官方 nightly 的下载页（没装 X server 时给用户一个去处，不内嵌任何 GPL 代码）。 */
    const val DOWNLOAD_URL = "https://github.com/termux/termux-x11/releases"

    /**
     * 可用于降级的 server 参数 —— 出图路径是三套（AHardwareBuffer / ashmem / SysV shm），
     * 某台机器上黑屏/花屏时靠这些一条条试，比让用户去装别的版本现实。
     */
    val FALLBACK_FLAGS: List<Pair<String, String>> = listOf(
        "-legacy-drawing" to "老式绘制（GPU 路径出问题时用）",
        "-force-bgra" to "强制 BGRA 像素序（颜色发蓝/发红时用）",
        "-disable-dri3" to "关掉 DRI3",
        "-force-sysvshm" to "强制 SysV 共享内存（MIT-SHM 不工作时用）",
    )

    fun flags(ctx: Context): Set<String> =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getStringSet(KEY_FLAGS, emptySet())
            ?: emptySet()

    fun setFlag(ctx: Context, flag: String, on: Boolean) {
        val cur = flags(ctx).toMutableSet()
        if (on) cur += flag else cur -= flag
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putStringSet(KEY_FLAGS, cur).apply()
    }

    // ============================================================
    // 探测
    // ============================================================

    /**
     * 装了哪个 X server App。targetSdk 28 < 30，**不受包可见性限制**，无需 `<queries>`。
     */
    fun installed(ctx: Context): ServerApp? =
        KNOWN.firstOrNull { app ->
            runCatching { ctx.packageManager.getPackageInfo(app.pkg, 0) }.isSuccess
        }

    /**
     * 对方 APK 的物理路径，拼成 `CLASSPATH`。
     * 带 split 的安装（App Bundle）要把 split 一起放进去，否则入口类可能在某个 split 里而找不到。
     */
    private fun classpathOf(ctx: Context, pkg: String): String? = runCatching {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        val parts = mutableListOf(ai.sourceDir)
        ai.splitSourceDirs?.let { parts += it }
        parts.filter { !it.isNullOrBlank() }.joinToString(":")
    }.getOrNull()

    // ============================================================
    // 生命周期
    // ============================================================

    @Volatile private var proc: Process? = null
    @Volatile private var startedDisplay: Int = -1

    private val logBuf = StringBuilder()

    /** 日志上限：X server 出问题时会疯狂刷屏，无界 StringBuilder 会 OOM（本仓有前科）。 */
    private const val MAX_LOG = 64 * 1024

    fun isRunning(): Boolean = proc?.isAlive == true

    /** 正在跑的显示号（没跑返回 -1）——UI 用它显示状态。 */
    fun runningDisplay(): Int = if (isRunning()) startedDisplay else -1

    @Synchronized
    fun log(): String = logBuf.toString()

    @Synchronized
    private fun appendLog(s: String) {
        logBuf.append(s)
        if (logBuf.length > MAX_LOG) logBuf.delete(0, logBuf.length - MAX_LOG)
    }

    @Synchronized
    fun clearLog() { logBuf.setLength(0) }

    /**
     * 起 X server。已经在跑就直接返回成功（幂等 —— UI 上多点两下不该起出两个来）。
     *
     * @return null 表示成功，否则是给人看的失败原因。
     */
    @Synchronized
    fun start(ctx: Context): String? {
        if (isRunning()) return null
        val app = installed(ctx) ?: return "没有装 X server App。X server 受 GPLv3 约束，不能内置在本 App 里，需要单独装一个。"
        val cp = classpathOf(ctx, app.pkg) ?: return "读不到 ${app.label} 的安装路径"
        val appProcess = File("/system/bin/app_process")
        if (!appProcess.canExecute()) return "这台机器没有可执行的 /system/bin/app_process"

        GraphicsEnv.ensureHostDirs(ctx)
        val display = GraphicsEnv.displayNumber(ctx, GraphicsEnv.Backend.X11)
        // 上一次崩掉/被杀会留下死 socket，新 server 见到它可能拒绝启动。开工前清一次。
        runCatching { File(GraphicsEnv.hostSocketDir(ctx), "X$display").delete() }

        val argv = mutableListOf(
            appProcess.absolutePath,
            "/",                                  // cmd-dir，app_process 的位置参数
            "--nice-name=arix-x11",
            app.entry,
            ":$display",
        )
        argv += flags(ctx)

        val pb = ProcessBuilder(argv).apply {
            // 继承本进程环境（ANDROID_DATA / ANDROID_ROOT 这些 app_process 要用），只补两条关键的：
            //  · CLASSPATH：让 app_process 在对方 APK 里找到入口类；
            //  · TMPDIR：决定 socket 落在哪 —— 整套图形化能不能连上，就系在这一条上。
            environment()["CLASSPATH"] = cp
            environment()["TMPDIR"] = GraphicsEnv.hostX11Dir(ctx).absolutePath
            // proot 那套库路径绝不能漏进来：app_process 是系统二进制，塞给它我们的 libtalloc 只会出怪事。
            environment().remove("LD_LIBRARY_PATH")
            environment().remove("LD_PRELOAD")
            redirectErrorStream(true)
        }
        val p = try {
            pb.start()
        } catch (e: Exception) {
            Log.w(TAG, "app_process 起不来", e)
            return "启动失败：${e.message ?: e.toString()}"
        }
        proc = p
        startedDisplay = display
        appendLog("$ ${argv.joinToString(" ")}\n")
        pump(p)
        return null
    }

    /** 把 server 的输出抽进日志缓冲（守护线程，进程一死流关自然结束）。 */
    private fun pump(p: Process) {
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { appendLog(it + "\n") }
            } catch (_: Exception) {
            } finally {
                appendLog("[X server 退出，code=${runCatching { p.exitValue() }.getOrElse { -1 }}]\n")
            }
        }.apply { isDaemon = true; name = "x11-log" }.start()
    }

    @Synchronized
    fun stop(ctx: Context) {
        val p = proc ?: return
        proc = null
        runCatching { p.destroyForcibly() }
        runCatching { p.waitFor(2, java.util.concurrent.TimeUnit.SECONDS) }
        // socket 留着会让下次启动看到一个连不上的死文件，顺手清掉
        if (startedDisplay >= 0) runCatching { File(GraphicsEnv.hostSocketDir(ctx), "X$startedDisplay").delete() }
        startedDisplay = -1
    }

    /**
     * 打开显示端界面。server 每秒重播一次自己的 Binder 直到显示端连上，所以
     * 「先 start 后 openViewer」和「先 openViewer 后 start」都能对上，不用管顺序。
     */
    fun openViewer(ctx: Context): String? {
        val app = installed(ctx) ?: return "没有装 X server App"
        val intent = Intent().apply {
            component = ComponentName(app.pkg, app.viewer)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(intent)
            null
        } catch (e: Exception) {
            // 对方换了 Activity 名字就走这条；退回用 launcher intent 碰运气，总比什么都不做强。
            val fallback = ctx.packageManager.getLaunchIntentForPackage(app.pkg)
                ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (fallback != null) {
                runCatching { ctx.startActivity(fallback) }.fold({ null }, { "打不开 ${app.label}：${it.message}" })
            } else {
                "打不开 ${app.label}：${e.message}"
            }
        }
    }

    /** 打开下载页（没装 X server 时）。 */
    fun openDownloadPage(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse(DOWNLOAD_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }

    /** 供 UI 显示：装没装、装的哪个。 */
    fun statusText(ctx: Context): String {
        val app = installed(ctx)
        return when {
            app == null -> "未安装 X server App"
            isRunning() -> "${app.label} 运行中（:${startedDisplay}）"
            else -> "${app.label} 已安装，未启动"
        }
    }
}
