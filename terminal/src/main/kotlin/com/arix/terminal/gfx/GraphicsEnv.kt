package com.arix.terminal.gfx

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import com.arix.terminal.TerminalEnv
import java.io.File

/**
 * 图形化（X11 / VNC）的**地基**：容器里的 X 客户端要能连上 X server，只差三样东西 ——
 * 一条 unix socket、一块共享内存、一个 `DISPLAY`。这里把这三样统一收口，
 * 四条启动路径（Termux proot / 发行版 proot / 发行版 userns / chroot）都从这儿取，
 * 免得同一件事在四处各写一遍、改一处漏三处。
 *
 * ## socket 在哪
 * X11 的 unix socket **不是** abstract socket，是文件系统里的真文件，路径由 server 侧的 `TMPDIR` 决定
 * （`$TMPDIR/.X11-unix/X<n>`）。于是做法是：
 *  - server（安卓侧 APK，跑在我们自己的 uid 上）启动时 `TMPDIR=`[hostX11Dir]；
 *  - 容器里把 [hostSocketDir] 绑到客户端会去找的位置。
 *
 * ⚠ **客户端找的位置两个发行版不一样**：标准 glibc 的 libX11 编译进去的是 `/tmp/.X11-unix`，
 * 而 **Termux 的 libX11 被上游改成了前缀内的 `$PREFIX/tmp/.X11-unix`**。所以 Termux 环境要**两个都绑**
 * （绑重了无害，少绑一个就是「连不上、报 `cannot open display`」）。
 *
 * ## 为什么要 /dev/shm
 * MIT-SHM 扩展让客户端把整幅图放共享内存、只经 socket 传个句柄，省掉逐像素拷贝。
 * Android 没有真正的 `/dev/shm`，所以拿一个宿主目录顶上并给 1777（proot-distro 也是这么干的）。
 * 绑不上顶多退化成 socket 传图（慢，但能用），不会失败。
 *
 * ## 默认关着
 * 这些绑定对已经跑通的终端是新增变量，所以 [enabled] 默认 false，用户在「图形界面」页打开才生效；
 * 开关进 [signature]，`TerminalEnv.sessionSignature` 带上它 → 改完回终端会自动重开会话。
 *
 * 全部只在真机可验（proot 的绑定行为、libX11 的实际查找路径），本文件未经真机验证。
 */
object GraphicsEnv {

    private const val UI_PREFS = "term_ui"          // 与 TerminalEnv / EnvRegistry 同一份

    private const val KEY_ENABLED = "gfx_enabled"
    private const val KEY_BACKEND = "gfx_backend"   // "x11" / "vnc"
    private const val KEY_X11_DISPLAY = "gfx_x11_display"
    private const val KEY_VNC_DISPLAY = "gfx_vnc_display"
    private const val KEY_WIDTH = "gfx_width"
    private const val KEY_HEIGHT = "gfx_height"
    private const val KEY_DPI = "gfx_dpi"

    /** 图形后端。两条路可以同时装着，但 `DISPLAY` 只能指一个，由用户选。 */
    enum class Backend(val id: String, val label: String) {
        X11("x11", "X11（外部 X server App）"),
        VNC("vnc", "VNC（容器内 Xvnc + 内置查看器）"),
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
        if (on) ensureHostDirs(ctx)
    }

    fun backend(ctx: Context): Backend =
        if (prefs(ctx).getString(KEY_BACKEND, Backend.X11.id) == Backend.VNC.id) Backend.VNC else Backend.X11

    fun setBackend(ctx: Context, b: Backend) {
        prefs(ctx).edit().putString(KEY_BACKEND, b.id).apply()
    }

    /**
     * 显示号。X11 默认 `:0`（外部 X server 的惯例），VNC 默认 `:1`（Xvnc 的惯例，端口 5900+N）。
     * 两条路各存各的，切后端时不会互相踩。
     */
    fun displayNumber(ctx: Context, b: Backend = backend(ctx)): Int = when (b) {
        Backend.X11 -> prefs(ctx).getInt(KEY_X11_DISPLAY, 0)
        Backend.VNC -> prefs(ctx).getInt(KEY_VNC_DISPLAY, 1)
    }

    fun setDisplayNumber(ctx: Context, b: Backend, n: Int) {
        val key = if (b == Backend.X11) KEY_X11_DISPLAY else KEY_VNC_DISPLAY
        prefs(ctx).edit().putInt(key, n.coerceIn(0, 99)).apply()
    }

    /** VNC 的 RFB 端口 = 5900 + 显示号，这是 VNC 世界的固定约定。 */
    fun vncPort(ctx: Context): Int = 5900 + displayNumber(ctx, Backend.VNC)

    /**
     * 虚拟屏分辨率。**小屏设备（手表）上这个值直接决定能不能用** —— X 的几何是矩形，
     * 圆屏四角是裁掉的，服务端就该跑小分辨率 + 无边框全屏，而不是指望客户端缩放救。
     * 默认给 720×720：手机上够看，圆屏上也不至于把窗口标题栏顶出可视区。
     */
    fun width(ctx: Context): Int = prefs(ctx).getInt(KEY_WIDTH, 720).coerceIn(160, 4096)
    fun height(ctx: Context): Int = prefs(ctx).getInt(KEY_HEIGHT, 720).coerceIn(160, 4096)
    fun dpi(ctx: Context): Int = prefs(ctx).getInt(KEY_DPI, 96).coerceIn(48, 480)

    fun setGeometry(ctx: Context, w: Int, h: Int) {
        prefs(ctx).edit()
            .putInt(KEY_WIDTH, w.coerceIn(160, 4096))
            .putInt(KEY_HEIGHT, h.coerceIn(160, 4096))
            .apply()
    }

    fun setDpi(ctx: Context, d: Int) {
        prefs(ctx).edit().putInt(KEY_DPI, d.coerceIn(48, 480)).apply()
    }

    fun geometryArg(ctx: Context): String = "${width(ctx)}x${height(ctx)}"

    // ============================================================
    // 宿主侧目录
    // ============================================================

    /** X server 的 `TMPDIR`。server 会在这下面建 `.X11-unix/X<n>`。 */
    fun hostX11Dir(ctx: Context): File = File(ctx.filesDir, "x11")

    /** socket 所在目录（= `$TMPDIR/.X11-unix`），也是绑进容器的那个。 */
    fun hostSocketDir(ctx: Context): File = File(hostX11Dir(ctx), ".X11-unix")

    /** 顶替 `/dev/shm` 的宿主目录（Android 没有真的 /dev/shm）。 */
    fun hostShmDir(ctx: Context): File = File(ctx.filesDir, "shm")

    /** X server 那条 socket 在不在 —— UI 用它显示「server 是否已就绪」。 */
    fun socketExists(ctx: Context, display: Int): Boolean =
        File(hostSocketDir(ctx), "X$display").exists()

    /**
     * 建目录并给权限。`.X11-unix` 惯例是 1777（多用户机器上人人可建自己的 socket）；
     * 我们其实是单 uid，给 0777 就够，但照惯例来省得哪个客户端做权限检查。
     */
    fun ensureHostDirs(ctx: Context) {
        val socket = hostSocketDir(ctx)
        val shm = hostShmDir(ctx)
        runCatching { socket.mkdirs() }
        runCatching { shm.mkdirs() }
        chmod(hostX11Dir(ctx), MODE_0777)
        chmod(socket, MODE_1777)
        chmod(shm, MODE_1777)
    }

    private const val MODE_0777 = 511    // 0777
    private const val MODE_1777 = 1023   // 01777（sticky）

    private fun chmod(f: File, mode: Int) {
        if (!f.exists()) return
        try { Os.chmod(f.absolutePath, mode) } catch (_: ErrnoException) {}
    }

    // ============================================================
    // guest 侧路径
    // ============================================================

    /** 标准 FHS 里 X socket 的位置，发行版的 libX11 找的就是这儿。 */
    const val GUEST_SOCKET_FHS = "/tmp/.X11-unix"

    /** Termux 的 libX11 被改成在前缀里找，所以 Termux 环境要多绑这一条。 */
    val GUEST_SOCKET_TERMUX = "${TerminalEnv.GUEST_PREFIX}/tmp/.X11-unix"

    const val GUEST_SHM = "/dev/shm"

    /** 某个环境里，X socket 需要出现在哪几个 guest 路径上。 */
    private fun guestSocketPaths(termux: Boolean): List<String> =
        if (termux) listOf(GUEST_SOCKET_FHS, GUEST_SOCKET_TERMUX) else listOf(GUEST_SOCKET_FHS)

    // ============================================================
    // 给四条启动路径用的产物
    // ============================================================

    /**
     * proot 的绑定参数（Termux 与发行版共用）。
     *
     * @param rootfs 该环境的 rootfs 根目录 —— **挂载点必须先在 rootfs 里物理存在**，proot 不会替你建
     *   （这条是本仓已有的既定坑，见 TerminalEnv 里共享目录那段）。
     * @param termux 是不是内置 Termux 环境（决定要不要多绑一条前缀内的 socket 路径）。
     *
     * 关掉图形支持时返回空表 —— 一个字节的行为差异都不引入，保持和验过的那条基线一致。
     */
    fun prootBindArgs(ctx: Context, rootfs: File, termux: Boolean): List<String> {
        if (!enabled(ctx)) return emptyList()
        ensureHostDirs(ctx)
        val out = mutableListOf<String>()
        val socketHost = hostSocketDir(ctx).absolutePath
        for (guest in guestSocketPaths(termux)) {
            if (!mkGuestDir(rootfs, guest)) continue
            out += "-b"; out += "$socketHost:$guest"
        }
        if (mkGuestDir(rootfs, GUEST_SHM)) {
            out += "-b"; out += "${hostShmDir(ctx).absolutePath}:$GUEST_SHM"
        }
        return out
    }

    /** 在 rootfs 里把 guest 绝对路径对应的目录建出来（当挂载点）。建不出来就别绑，不报错。 */
    private fun mkGuestDir(rootfs: File, guestPath: String): Boolean =
        runCatching {
            val d = File(rootfs, guestPath.trimStart('/'))
            d.isDirectory || d.mkdirs()
        }.getOrDefault(false)

    /**
     * userns / chroot 那两条**内联 shell 脚本**里的挂载片段。脚本里 rootfs 存在变量 `$R` 中，
     * 与调用方约定一致（两处都是 `R='<rootfs>'`）。
     *
     * 宿主路径来自 App 私有目录（固定常量），但仍单引号包起来 —— 这段在 chroot 那条里是**以 root 运行**的，
     * 防注入的规矩不因为「这次的值是安全的」而放松。
     */
    fun mountScript(ctx: Context, termux: Boolean): String {
        if (!enabled(ctx)) return ""
        ensureHostDirs(ctx)
        val socketHost = hostSocketDir(ctx).absolutePath
        val shmHost = hostShmDir(ctx).absolutePath
        return buildString {
            for (guest in guestSocketPaths(termux)) {
                append("mkdir -p \"\$R").append(guest).append("\" 2>/dev/null\n")
                append("mount -o bind '").append(socketHost).append("' \"\$R").append(guest).append("\" 2>/dev/null\n")
            }
            append("mkdir -p \"\$R").append(GUEST_SHM).append("\" 2>/dev/null\n")
            append("mount -o bind '").append(shmHost).append("' \"\$R").append(GUEST_SHM).append("\" 2>/dev/null\n")
        }
    }

    /** chroot 那条要在退出时卸载，卸载列表得包含我们加的这几个（漏了就把挂载泄漏到重启）。 */
    fun umountTargets(termux: Boolean): List<String> =
        guestSocketPaths(termux) + GUEST_SHM

    /**
     * 喂给容器内进程的环境变量。
     *
     * `XDG_RUNTIME_DIR` 不设的话，一堆 GTK/Qt 程序每次启动都刷一行警告、有的干脆退出；
     * 指向容器的 tmp 即可（我们本来就有一个可写的 /tmp）。
     *
     * 音频（`PULSE_SERVER`）**故意不给** —— 整条链路一次都没验证过，给了只会让人以为有声音。
     * 这是排在图形之后的一步，不是遗漏。
     */
    fun guestEnv(ctx: Context, termux: Boolean): Map<String, String> {
        if (!enabled(ctx)) return emptyMap()
        return linkedMapOf(
            "DISPLAY" to ":${displayNumber(ctx)}",
            "XDG_RUNTIME_DIR" to if (termux) "${TerminalEnv.GUEST_PREFIX}/tmp" else "/tmp",
        )
    }

    /** `env -i` 白名单那两条路要的是 `K=V` 形式。 */
    fun guestEnvArgs(ctx: Context, termux: Boolean): List<String> =
        guestEnv(ctx, termux).map { (k, v) -> "$k=$v" }

    /** 内联脚本里 `env -i` 后面拼的那串（前后各留一个空格由调用方管）。 */
    fun guestEnvInline(ctx: Context, termux: Boolean): String =
        guestEnv(ctx, termux).entries.joinToString(" ") { (k, v) -> "$k=$v" }

    /**
     * 会话身份指纹的图形部分。改了开关/后端/显示号，回到终端会自动重开会话 ——
     * 否则用户开完图形回终端，`DISPLAY` 还是空的，只会得到一句 `cannot open display`。
     * （分辨率不进指纹：它只影响 server 侧，不影响容器里的 env。）
     */
    fun signature(ctx: Context): String =
        if (!enabled(ctx)) "off" else "${backend(ctx).id}:${displayNumber(ctx)}"
}
