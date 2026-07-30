package com.arix.terminal.gfx

import android.content.Context
import android.util.Log
import com.arix.terminal.EnvRegistry
import com.arix.terminal.PkgFamily
import com.arix.terminal.Proot
import com.arix.terminal.TerminalEnv
import com.arix.terminal.Utf8Streamer
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

/**
 * VNC 后端：**X server 跑在容器里**（tigervnc 的 `Xvnc`），画面经 RFB 协议送给我们自己的内置查看器。
 * 与 [X11Server] 那条互补 —— 那条要用户另装一个 GPLv3 的 App，这条什么都不用装，
 * 代价是多一层图像编码（慢一些），换来的是「装个包就能用」。
 *
 * ## 一、为什么不用 `vncserver`
 * 发行版里那个 `vncserver` 是 **perl 脚本**。在 Termux 上 perl 是 66MB 的依赖，只为跑一个包装脚本
 * 完全不值；而且它自带一整套 `xstartup` / `~/.vnc` 下的日志 / `:N` 分配的约定，
 * （注：上一行原本写的是通配符形式，但 Kotlin 的块注释**可以嵌套** —— 注释里出现斜杠加星号
 *  会开一个内层注释，把整个文件后半段吞掉。这类字符串一律避开，别在注释里写它。）
 * 跟我们「显示号由 [GraphicsEnv] 决定、日志进 App 内的缓冲区」的做法处处打架。
 * 所以这里**直接 exec `Xvnc`**，参数自己给全，脚本那一层整个跳过。
 *
 * ## 二、为什么 Xvnc 必须是「那条命令的前台进程」
 * 本仓四条启动路径的 proot 都带 `--kill-on-exit`（userns 那条则是 `--pid --fork`，退出即拆命名空间）。
 * 这意味着**在容器里用 `&` / `nohup` 起的守护进程，会随顶层进程一起被杀**——
 * 「跑一条命令让它把 Xvnc 丢到后台，然后命令返回」这种写法在这里必定当场死掉。
 *
 * 正确做法是反过来：让 Xvnc 自己**就是**那条命令的前台进程（脚本末尾 `exec Xvnc …`），
 * 由宿主侧一个长期存活的 [java.lang.Process] 托管它的整个生命周期：
 *  - 进程活着 = 服务在跑（[isRunning] 就是问这个）；
 *  - [stop] = `destroyForcibly()` 这个进程，`--kill-on-exit` 顺手把容器里整棵进程树带走，
 *    不需要在容器里再去 `pkill`（那才是真容易杀漏、留下僵尸 X 锁的做法）。
 * 桌面（xterm/openbox/xfce4）反过来才是那个 `&` 到后台的：它是 Xvnc 的**子**进程，
 * Xvnc 一死它跟着没，正好。
 *
 * ## 三、密码为什么不能省
 * `-localhost` 只把 RFB 端口限制在回环地址上，而**同一台手机上的任何一个 App 都能连 127.0.0.1**。
 * Android 上「本机 = 可信」这条在 PC 上勉强成立的假设完全不成立：不设密码就等于把桌面
 * （连着你的容器、你的文件）开放给机器上所有装了的软件。所以密码是强制的，
 * 首次使用自动生成一个随机的存起来，用户不用管、也没法忘（内置查看器自己读来用）。
 *
 * ⚠ 全文件真机未验证：Xvnc 的具体参数是否被各发行版打包的版本全部接受、
 * Termux 版 tigervnc 在 proot 下能否起来、`vncpasswd -f` 的输出格式，都只能上机看。
 * 下文凡标「推算未实测」的体积数字，都是按包索引推的，不是量出来的。
 */
object VncServer {

    private const val TAG = "VncServer"

    private const val UI_PREFS = "term_ui"              // 与 TerminalEnv / GraphicsEnv 同一份
    private const val KEY_DESKTOP = "gfx_vnc_desktop"
    private const val KEY_PASSWORD = "gfx_vnc_password"

    /**
     * 桌面配方：起了 Xvnc 之后往这块虚拟屏里放什么。
     *
     * 体积差得很远，所以让用户选而不是替他决定：
     * 光一个 Xvnc 就能用（自己在终端里 `DISPLAY=:1 某程序 &`），
     * 而一整套 xfce4 在 Debian 上是几百 MB 级别的下载（推算未实测，见 [desktopPkgs] 的注释）。
     */
    enum class Desktop(val id: String, val label: String, val desc: String) {
        NONE("none", "只起 X（不装桌面）", "只有一块空屏。自己在终端里 `DISPLAY=:1 程序名 &` 把窗口丢上去，最省空间"),
        XTERM("xterm", "xterm 终端", "屏幕上给一个终端窗口，几 MB，够验证图形通不通"),
        OPENBOX("openbox", "Openbox 窗口管理器", "能拖动/缩放/叠放窗口，外加一个 xterm，十几 MB"),
        XFCE4("xfce4", "Xfce4 完整桌面", "有面板、文件管理器、设置的完整桌面，几百 MB，小设备慎选"),
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)

    fun desktop(ctx: Context): Desktop {
        val v = prefs(ctx).getString(KEY_DESKTOP, Desktop.XTERM.id)
        return Desktop.entries.firstOrNull { it.id == v } ?: Desktop.XTERM
    }

    fun setDesktop(ctx: Context, d: Desktop) {
        prefs(ctx).edit().putString(KEY_DESKTOP, d.id).apply()
    }

    // ============================================================
    // 当前环境：家目录 + 包管理器族
    // ============================================================

    /**
     * 「Xvnc 会跑在哪个环境里」的一次性解算结果。
     *
     * 必须与 [TerminalEnv.buildLaunchArgv] 的分派**逐条对齐**，否则会出现
     * 「按发行版的 /root 写密码文件，实际却跑在 Termux 容器里」这种查半天的错位：
     *  - 系统终端 → null（它压根没有容器，也没有 Xvnc）；
     *  - 激活的发行版**且已装好** → 该发行版（家目录 `spec.home`，通常 /root）；
     *  - 其余一切情况（Termux、或选了发行版但还没装完）→ 内置 Termux 环境。
     *    最后这条不是偷懒：`buildLaunchArgv` 在发行版没装好时就是这么回落的，我们跟着回落才不会说谎。
     */
    private data class Guest(val home: String, val family: PkgFamily, val label: String)

    private fun guestOf(ctx: Context): Guest? {
        val env = EnvRegistry.activeEnv(ctx)
        if (env == EnvRegistry.SYSTEM) return null
        if (env != EnvRegistry.TERMUX) {
            val spec = EnvRegistry.spec(ctx, env)
            if (spec != null && EnvRegistry.isDistroInstalled(ctx, spec.id)) {
                return Guest(spec.home, spec.family, spec.label)
            }
        }
        return Guest(TerminalEnv.GUEST_HOME, PkgFamily.TERMUX, "Termux")
    }

    private const val NO_CONTAINER =
        "系统终端里没有 Xvnc（它就是安卓本身，不是 Linux 容器）。请先在「环境」里切到 Termux 或某个发行版。"

    // ============================================================
    // 安装
    // ============================================================

    /**
     * 各族装 tigervnc 的命令。**只负责 tigervnc 本体**，桌面包由 [desktopPkgs] 追加。
     *
     * Termux 那条**必须先装 `x11-repo`**：Termux 把所有 X 相关的包放在一个独立仓库里，
     * 不先启用它，`pkg install tigervnc` 得到的是「找不到这个包」，而不是任何有用的提示。
     */
    private fun tigervncPkgs(family: PkgFamily): List<String> = when (family) {
        PkgFamily.TERMUX -> listOf("tigervnc")
        PkgFamily.DEBIAN -> listOf("tigervnc-standalone-server")
        PkgFamily.ALPINE -> listOf("tigervnc")
        PkgFamily.ARCH -> listOf("tigervnc")
        PkgFamily.FEDORA -> listOf("tigervnc-server")
        PkgFamily.SUSE -> listOf("tigervnc")
        PkgFamily.VOID -> listOf("tigervnc")
        PkgFamily.UNKNOWN -> emptyList()
    }

    /**
     * 各族的桌面包名。同一个桌面每家的拆包方式都不同，照 [com.arix.terminal.DistroProvision.pkgs] 的写法按族列全。
     *
     * **体积代价（全部为按包索引推算，未实测）**：
     *  - Debian 上光 `tigervnc-standalone-server` 的依赖闭包就 200MB 级（它拖进整套 Xorg 的
     *    dix/输入/字体依赖）；
     *  - 再加 `xfce4` 元包，整体到 700MB～1GB 级别 —— 手表和小内存机器上这一档基本不现实，
     *    UI 上应当把这个代价明说，而不是让用户点下去等半小时再发现空间满了；
     *  - `xterm` 一档只多几 MB，`openbox` 一档多十几 MB，这两档才是小设备该选的。
     *  这些数字**没有在真机上量过**，不要当成确定值往用户面前写死。
     *
     * Fedora/SUSE 的 xfce 不用元包/组名（`@xfce-desktop-environment`、`patterns-xfce-xfce`），
     * 而是直接点名四件套 + 终端：组名在不同版本上叫法变过，点名包更不容易整条命令失败。
     * （这条是权衡，不是实测结论。）
     */
    private fun desktopPkgs(family: PkgFamily, d: Desktop): List<String> = when (d) {
        Desktop.NONE -> emptyList()
        Desktop.XTERM -> listOf("xterm")
        Desktop.OPENBOX -> listOf("openbox", "xterm")
        Desktop.XFCE4 -> when (family) {
            // Termux 的 xfce4 是个元包，终端在 xfce4-terminal 里单列；这里只装元包，
            // 少一个可能不存在的包名就少一次「整条命令失败」。
            PkgFamily.TERMUX -> listOf("xfce4")
            PkgFamily.DEBIAN -> listOf("xfce4", "xfce4-terminal")
            PkgFamily.ALPINE -> listOf("xfce4", "xfce4-terminal")
            PkgFamily.ARCH -> listOf("xfce4")     // Arch 的 xfce4 是包组，--needed 下会整组装上
            PkgFamily.FEDORA -> listOf("xfce4-session", "xfce4-panel", "xfwm4", "xfdesktop", "xfce4-terminal")
            PkgFamily.SUSE -> listOf("xfce4-session", "xfce4-panel", "xfwm4", "xfdesktop", "xfce4-terminal")
            PkgFamily.VOID -> listOf("xfce4", "xfce4-terminal")
            PkgFamily.UNKNOWN -> emptyList()
        }
    }

    /** 拼出完整的装包命令；[PkgFamily.UNKNOWN] 返回 null（调用方据此报「不知道用哪个包管理器」）。 */
    private fun installCommand(family: PkgFamily, d: Desktop): String? {
        val pkgs = (tigervncPkgs(family) + desktopPkgs(family, d)).joinToString(" ")
        if (pkgs.isBlank()) return null
        return when (family) {
            // x11-repo 单独一步、且必须成功才往下走：仓库没启用时后面那步的报错
            // （"unable to locate package tigervnc"）会把人引到完全错误的方向。
            PkgFamily.TERMUX -> "pkg install -y x11-repo && pkg install -y $pkgs"
            PkgFamily.DEBIAN ->
                "export DEBIAN_FRONTEND=noninteractive; apt-get update && " +
                    "apt-get install -y --no-install-recommends $pkgs"
            PkgFamily.ALPINE -> "apk add --no-cache $pkgs"
            PkgFamily.ARCH -> "pacman -Syu --noconfirm --needed $pkgs"
            PkgFamily.FEDORA -> "dnf -y install $pkgs"
            PkgFamily.SUSE -> "zypper --non-interactive install $pkgs"
            PkgFamily.VOID -> "xbps-install -Suy && xbps-install -y $pkgs"
            PkgFamily.UNKNOWN -> null
        }
    }

    /**
     * 装 Xvnc 的超时。xfce4 那一档是几百 MB 的下载 + 解包，国内不换源时半小时都算正常，
     * 给短了只会在快装完的时候把它掐死、留下一个半截的 dpkg 状态（那才是真麻烦）。
     */
    private const val INSTALL_TIMEOUT_MS = 30 * 60 * 1000L

    /** 探测用的超时：只是 `command -v`，但容器冷启动（proot 首次拉起）在慢设备上要好几秒。 */
    private const val PROBE_TIMEOUT_MS = 60_000L

    /**
     * 上次探测到的结果。[statusText] 是 UI 直接调的同步函数，不能在那儿跑 IO，
     * 所以状态由 [isInstalled] / [install] 顺手刷进来；null = 还没探过。
     */
    @Volatile private var installedCache: Boolean? = null

    /** 探到的可执行文件名（`Xvnc` 或 `Xtigervnc`），仅供显示；真正启动时脚本里会再解析一次。 */
    @Volatile private var binaryName: String? = null

    /**
     * 容器里装没装 Xvnc。
     *
     * 判据是 `command -v Xvnc || command -v Xtigervnc`：**有的发行版把二进制装成 `Xtigervnc`**，
     * `Xvnc` 只是指过去的软链（Debian 系就是这样），而某些精简安装下那条软链并不存在。
     * 只认 `Xvnc` 会得到「明明装了却说没装」。
     */
    suspend fun isInstalled(ctx: Context): Boolean {
        if (guestOf(ctx) == null) {
            // 系统终端没有容器，探也是白探（而且非交互命令会被回落到 Termux 容器里执行，探出来的
            // 是别人家的情况，比"没装"更容易误导）。
            installedCache = false
            binaryName = null
            return false
        }
        val r = Proot.run(
            ctx,
            "command -v Xvnc 2>/dev/null || command -v Xtigervnc 2>/dev/null",
            timeoutMs = PROBE_TIMEOUT_MS,
        )
        val path = r.lines.lastOrNull { it.trim().startsWith("/") }?.trim()
        installedCache = path != null
        binaryName = path?.substringAfterLast('/')
        return path != null
    }

    /**
     * 装 Xvnc + 当前所选桌面需要的包。输出经 [onChunk] 实时回传（这是个几分钟起步的过程，
     * 不给进度用户只会以为卡死了）。
     *
     * @return 是否成功（以包管理器的退出码为准）。
     */
    suspend fun install(ctx: Context, onChunk: (String) -> Unit): Boolean {
        val guest = guestOf(ctx) ?: run {
            onChunk(NO_CONTAINER + "\n")
            return false
        }
        val d = desktop(ctx)
        val cmd = installCommand(guest.family, d) ?: run {
            onChunk("这个环境（${guest.label}）的包管理器我还不认识，不知道该用哪条命令装 tigervnc。\n")
            onChunk("可以自己在终端里装好 Xvnc，再回来点「启动」。\n")
            return false
        }
        onChunk("环境：${guest.label}（${guest.family.label}）\n")
        onChunk("桌面：${d.label}\n")
        if (d == Desktop.XFCE4) onChunk("提示：完整桌面是几百 MB 的下载，慢的话先去「一键换源」。\n")
        onChunk("$ $cmd\n\n")

        val r = Proot.run(ctx, cmd, cwd = guest.home, timeoutMs = INSTALL_TIMEOUT_MS, onChunk = onChunk)
        if (!r.ok) {
            onChunk("\n装包没成功（退出码 ${r.exitCode}）。多半是网络或软件源的问题，换源后再试一次。\n")
            installedCache = false
            return false
        }
        // 以「真的能找到二进制」为准，而不是以退出码为准：包管理器返回 0 但装的是个不带
        // Xvnc 的包（比如某些发行版把 server 拆到别的包里）这种事发生过。
        val ok = isInstalled(ctx)
        onChunk(if (ok) "\n装好了。\n" else "\n包装上了，但容器里仍然找不到 Xvnc / Xtigervnc。\n")
        return ok
    }

    // ============================================================
    // 密码
    // ============================================================

    private const val PASSWORD_LEN = 16

    /** 只用字母数字：VncAuth 那套本来就没法承载符号带来的额外强度（见 [password]），
     *  却会给「密码要穿过一层 shell」增加无谓的风险面。 */
    private const val PW_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    /**
     * 随机密码，首次调用生成并持久化。用 [SecureRandom] 而不是 [kotlin.random.Random] ——
     * 这串东西是这块屏幕唯一的门锁，可预测的伪随机等于没锁。
     *
     * ⚠ 协议限制：**经典 VncAuth 只用密码的前 8 个字节**（它就是一次 DES 加密，密钥 8 字节）。
     * 也就是说这 16 位里真正起作用的是前 8 位；这里仍存 16 位，是因为客户端一侧
     * 各家实现都统一按「自己截前 8 字节」处理，长一点不会出错，而将来换成
     * 支持长密码的安全类型（如 TLSVnc/x509）时不必再改存储格式。
     */
    fun password(ctx: Context): String {
        val p = prefs(ctx)
        p.getString(KEY_PASSWORD, null)?.takeIf { it.isNotBlank() }?.let { return it }
        val rnd = SecureRandom()
        val pw = buildString(PASSWORD_LEN) {
            repeat(PASSWORD_LEN) { append(PW_ALPHABET[rnd.nextInt(PW_ALPHABET.length)]) }
        }
        p.edit().putString(KEY_PASSWORD, pw).apply()
        return pw
    }

    // ============================================================
    // 生命周期
    // ============================================================

    @Volatile private var proc: Process? = null
    @Volatile private var startedDisplay: Int = -1
    @Volatile private var startedPort: Int = -1

    private val logBuf = StringBuilder()

    /**
     * 日志上限。X server 出错时会一行一行地刷个不停，无界 StringBuilder 会一路涨到 OOM ——
     * 而 `catch (Exception)` **抓不住 OutOfMemoryError**（本仓有过这样的崩溃）。
     * 所以从源头框住，超了丢最前面：人要看的永远是最后那几行。
     */
    private const val MAX_LOG = 64 * 1024

    fun isRunning(): Boolean = proc?.isAlive == true

    @Synchronized
    fun log(): String = logBuf.toString()

    @Synchronized
    fun clearLog() { logBuf.setLength(0) }

    @Synchronized
    private fun appendLog(s: String) {
        if (s.isEmpty()) return
        logBuf.append(s)
        if (logBuf.length > MAX_LOG) logBuf.delete(0, logBuf.length - MAX_LOG)
    }

    /** shell 单引号转义：把任意字符串安全地内联进脚本（`'` → `'\''`）。 */
    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * 桌面的启动命令（**内联进启动脚本，不写 xstartup 文件**）。
     *
     * 不落 `~/.vnc/xstartup` 是有意的：那会多出一个跨宿主/容器边界的文件契约 ——
     * 改了这边的逻辑、忘了重写那个文件，用户就会拿着上一版的桌面配方跑，
     * 而且完全看不出为什么。本仓在改名那次已经吃过一模一样的亏（脚本内容漏改）。
     * 内联的代价只是脚本长一点，换来的是「配方永远等于代码里写的这份」。
     */
    private fun desktopCommand(d: Desktop): String? = when (d) {
        Desktop.NONE -> null
        Desktop.XTERM -> "xterm"
        // openbox-session 需要发行版把 session 脚本装上；没有的话退回「窗口管理器 + 一个终端」，
        // 这样至少屏幕上不是全黑的（全黑最难排查：分不清是 X 没起来还是桌面没起来）。
        Desktop.OPENBOX -> "openbox-session || { openbox & xterm; }"
        Desktop.XFCE4 -> "startxfce4"
    }

    /**
     * 起 Xvnc。**幂等**：已经在跑就直接返回 null（UI 上多点两下不该起出两个抢同一个端口的 server）。
     * 不阻塞 —— 进程起来就返回，输出由守护线程抽进 [log]。
     *
     * 「起来了没有」这件事这里**不假装知道**：Xvnc 可能在两秒后才因为端口占用/缺字体退出。
     * 真正的判据交给 UI 层去轮询 RFB 端口；这里的职责是把 Xvnc 说的每一句话如实记进日志。
     *
     * @return null 表示已经把进程拉起来了，否则是给人看的失败原因。
     */
    @Synchronized
    fun start(ctx: Context): String? {
        if (isRunning()) return null
        val guest = guestOf(ctx) ?: return NO_CONTAINER
        if (!TerminalEnv.isInstalled(ctx)) return "终端环境还没装好，先进一次终端把它装上。"

        // socket / shm 的宿主目录：VNC 这条其实用不上它们（Xvnc 和它的客户端都在容器内，
        // 走的是容器自己的 /tmp），但 buildLaunchArgv 里的绑定参数会去读这些目录，先建好省得绑失败。
        GraphicsEnv.ensureHostDirs(ctx)

        val display = GraphicsEnv.displayNumber(ctx, GraphicsEnv.Backend.VNC)
        val port = GraphicsEnv.vncPort(ctx)
        val pwFile = "${guest.home}/.vnc/passwd"
        val script = buildScript(ctx, guest, display, port)

        val argv = TerminalEnv.buildLaunchArgv(ctx, interactive = false, command = script)
        val p = try {
            ProcessBuilder(argv).apply {
                directory(TerminalEnv.prootDir(ctx))
                environment().putAll(TerminalEnv.buildEnv(ctx, interactive = false))
                redirectErrorStream(true)
            }.start()
        } catch (e: Exception) {
            Log.w(TAG, "Xvnc 起不来", e)
            return "启动失败：${e.message ?: e.toString()}"
        }

        proc = p
        startedDisplay = display
        startedPort = port
        appendLog("[启动 Xvnc :$display，端口 $port，环境 ${guest.label}，桌面 ${desktop(ctx).label}]\n")
        appendLog("[密码文件 $pwFile]\n")
        // 图形总开关关着不影响本条（Xvnc 和桌面都在容器里、DISPLAY 由脚本显式给），
        // 但用户在**交互终端**里敲的程序拿不到 DISPLAY，会一头雾水，所以明说一句。
        if (!GraphicsEnv.enabled(ctx)) {
            appendLog("[提示：图形总开关没打开，终端会话里不会有 DISPLAY，自己敲的程序连不上这块屏]\n")
        }
        pump(p)
        return null
    }

    /**
     * 容器里要跑的那段脚本。顺序是有讲究的：
     *  ① 写密码文件（不先写，Xvnc 会因为 `-PasswordFile` 指向不存在的文件而直接退出）；
     *  ② 清上一次残留的 X 锁和 socket ——被 SIGKILL 掉的 server 留下的 `/tmp/.X<N>-lock`
     *     会让新的 server 认为显示号被占，直接拒绝启动，而且报的错很不像「有个死文件」；
     *  ③ 桌面丢到后台，`sleep 2` 是等 Xvnc 把 socket 建出来（`exec` 在下一行，两者是竞态的；
     *     桌面先跑会得到 `cannot open display` 然后死掉，屏幕全黑）；
     *  ④ `exec Xvnc` —— 见类注释第二节，它必须是这条命令的前台进程。
     */
    private fun buildScript(ctx: Context, guest: Guest, display: Int, port: Int): String {
        val pw = password(ctx)
        val home = guest.home
        val vncDir = "$home/.vnc"
        val deskCmd = desktopCommand(desktop(ctx))
        return buildString {
            append("set -u\n")
            // 二进制名两种可能（见 isInstalled 的说明），这里现场解析，不吃宿主侧缓存的旧结论。
            append("XVNC=$(command -v Xvnc 2>/dev/null || command -v Xtigervnc 2>/dev/null)\n")
            append("if [ -z \"\$XVNC\" ]; then echo '容器里没有 Xvnc / Xtigervnc，先在图形页点「安装」。'; exit 127; fi\n")
            // ① 密码：vncpasswd -f 从 stdin 读明文、把混淆后的内容吐到 stdout（tigervnc 自带，
            //    不需要那个 perl 的 vncserver 脚本）。0600 是必须的，Xvnc 会拒绝读权限过宽的密码文件。
            append("mkdir -p ").append(shq(vncDir)).append(" || exit 1\n")
            append("printf '%s\\n' ").append(shq(pw))
                .append(" | \"\$(dirname \"\$XVNC\")/vncpasswd\" -f > ").append(shq("$vncDir/passwd"))
                .append(" 2>/dev/null || printf '%s\\n' ").append(shq(pw))
                .append(" | vncpasswd -f > ").append(shq("$vncDir/passwd")).append("\n")
            append("chmod 600 ").append(shq("$vncDir/passwd")).append(" 2>/dev/null\n")
            append("if [ ! -s ").append(shq("$vncDir/passwd")).append(" ]; then echo '写不出密码文件，vncpasswd 可能没装上。'; exit 1; fi\n")
            // ② 清残留。X 的锁和 socket 在两个可能的位置：标准 FHS 的 /tmp，
            //    以及 Termux 打的补丁把它改到了 $PREFIX/tmp（同一套二进制，路径不同）。两边都清。
            append("for T in /tmp \"\${PREFIX:-/nonexistent}/tmp\"; do\n")
            append("  rm -f \"\$T/.X").append(display).append("-lock\" \"\$T/.X11-unix/X").append(display).append("\" 2>/dev/null\n")
            append("done\n")
            // ③ 桌面：后台起，日志单独落一份文件（它和 Xvnc 的输出混在一起会很难读）。
            if (deskCmd != null) {
                append("( sleep 2; DISPLAY=:").append(display).append(" ").append(deskCmd)
                    .append(" ) > ").append(shq("$vncDir/desktop.log")).append(" 2>&1 &\n")
            } else {
                append("echo '桌面：不启动任何东西。自己在终端里 DISPLAY=:").append(display).append(" 程序名 & 试试。'\n")
            }
            // ④ Xvnc 本体。参数逐条的理由：
            //    -rfbport      端口 = 5900 + 显示号，VNC 世界的固定约定（GraphicsEnv.vncPort 就是这么算的）
            //    -localhost    只监听回环。注意这**不等于安全**——同机别的 App 一样连得上，所以密码必须有
            //    -SecurityTypes VncAuth + -PasswordFile   见类注释第三节
            //    -AlwaysShared 我们的查看器断线重连时，别把上一条还没超时的连接连同会话一起踢掉
            //    -desktop      桌面名，客户端标题栏上显示的那个
            //    -depth 24     RFB 常规色深；32 位在很多客户端上反而要额外转换
            //    -dpi          Xorg 通用选项，字体大小按它算（推断：tigervnc 基于 Xorg dix，应当接受）
            //    -nolisten tcp 关掉 X 协议自己的 TCP 口（6000+N）。我们没有配 xauth cookie，
            //                  留着它等于给同机所有 App 一个免密的 X 连接入口（推断未实测）
            append("exec \"\$XVNC\" :").append(display)
                .append(" -geometry ").append(GraphicsEnv.geometryArg(ctx))
                .append(" -depth 24")
                .append(" -dpi ").append(GraphicsEnv.dpi(ctx))
                .append(" -rfbport ").append(port)
                .append(" -localhost")
                .append(" -AlwaysShared")
                .append(" -desktop Arix")
                .append(" -SecurityTypes VncAuth -PasswordFile ").append(shq("$vncDir/passwd"))
                .append(" -nolisten tcp")
                .append("\n")
        }
    }

    /** 把 Xvnc 的输出抽进日志缓冲。用增量 UTF-8 解码：8K 块会把中文报错切成两半，逐块解码得到乱码。 */
    private fun pump(p: Process) {
        Thread {
            val utf8 = Utf8Streamer()
            val buf = ByteArray(4096)
            try {
                val ins = p.inputStream
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    if (n > 0) appendLog(utf8.decode(buf.copyOf(n)))
                }
                appendLog(utf8.flush())
            } catch (_: Exception) {
            } finally {
                appendLog("\n[Xvnc 退出，code=${runCatching { p.exitValue() }.getOrElse { -1 }}]\n")
                // 自己死掉（端口被占、缺字体…）时也要把状态清干净，否则 isRunning 之外的
                // startedDisplay/startedPort 会一直显示着一个早就不存在的会话。
                synchronized(this@VncServer) {
                    if (proc === p) { proc = null; startedDisplay = -1; startedPort = -1 }
                }
            }
        }.apply { isDaemon = true; name = "vnc-log" }.start()
    }

    /**
     * 停。只需要杀宿主侧这一个进程：proot 的 `--kill-on-exit`（userns 那条则是 pid 命名空间）
     * 会把容器里 Xvnc 连同它拉起来的整个桌面一起带走 —— 这正是「Xvnc 必须是前台进程」换来的好处，
     * 不用在容器里 pkill 一遍还担心杀漏。
     *
     * `destroy()` 对 proot 常常杀不干净（它 fork 子进程），必须 `destroyForcibly()`。
     */
    @Synchronized
    fun stop() {
        val p = proc ?: return
        proc = null
        startedDisplay = -1
        startedPort = -1
        runCatching { p.destroyForcibly() }
        runCatching { p.waitFor(2, TimeUnit.SECONDS) }
        appendLog("[已停止]\n")
    }

    /** UI 用的一句话状态。装没装用的是上次探测的结果（[isInstalled] 才是真去问容器的那个）。 */
    fun statusText(ctx: Context): String = when {
        isRunning() -> "运行中 :$startedDisplay（端口 $startedPort）"
        guestOf(ctx) == null -> "系统终端没有容器，用不了 VNC"
        installedCache == false -> "未安装 Xvnc"
        // 显示探到的真实二进制名：Debian 系装出来的常叫 Xtigervnc，写死 "Xvnc" 会让人以为探错了
        installedCache == true -> "${binaryName ?: "Xvnc"} 已装，未启动"
        else -> "尚未检查 Xvnc 是否安装"
    }
}
