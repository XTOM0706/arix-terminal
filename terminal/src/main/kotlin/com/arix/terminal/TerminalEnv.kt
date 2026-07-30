package com.arix.terminal

import android.content.Context
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import com.arix.terminal.gfx.GraphicsEnv
import java.io.File
import java.util.concurrent.TimeUnit
import org.tukaani.xz.XZInputStream

/**
 * 终端环境：把官方原版 Termux bootstrap 解到 rootfs 内的**真实** com.termux 前缀
 * `rootfs/data/data/com.termux/files/usr`，用 `proot -r <rootfs>` 把 rootfs 当作 /。
 * 于是 Termux 二进制里写死的 `/data/data/com.termux/files/usr/...` 在 rootfs 里物理存在、直接命中，
 * 无需改写任何二进制，也无需在只读的 /data/data 上创建绑定点（那正是绑定式失败的根因）。
 *
 * Termux 二进制用系统链接器 `/system/bin/linker64` + bionic libc，故运行时要 bind /system、/apex、/linkerconfig。
 * proot 自身（宿主直接 exec）放 filesDir/proot-bin，依赖 libtalloc.so.2 + libandroid-shmem.so 同放该目录。
 *
 * install/argv 走 Android/proot 运行时，只能真机验。
 */
object TerminalEnv {
    private const val TAG = "TerminalEnv"
    private const val MODE_0755 = 493 // rwxr-xr-x

    /** 内置 bootstrap 资产（tar.xz，见 tools/pack_bootstrap.py）。 */
    private const val BOOTSTRAP_ASSET = "bootstrap-aarch64.tar.xz"

    /** 宿主 ld.config.txt 读不到时的兜底：让 bionic linker 在已 bind 的系统目录里找库。 */
    private val MINIMAL_LD_CONFIG = """
        dir.system = /
        [system]
        namespace.default.isolated = false
        namespace.default.search.paths = /system/${'$'}{LIB}:/system/${'$'}{LIB}/vndk-sp:/apex/com.android.runtime/${'$'}{LIB}/bionic:/vendor/${'$'}{LIB}
        namespace.default.permitted.paths = /
    """.trimIndent() + "\n"

    fun rootfsDir(ctx: Context): File = File(ctx.filesDir, "rootfs")
    fun termuxFiles(ctx: Context): File = File(rootfsDir(ctx), "data/data/com.termux/files")
    fun prefixDir(ctx: Context): File = File(termuxFiles(ctx), "usr")
    fun homeDir(ctx: Context): File = File(termuxFiles(ctx), "home")
    fun tmpDir(ctx: Context): File = File(prefixDir(ctx), "tmp")
    fun prootDir(ctx: Context): File = File(ctx.filesDir, "proot-bin")
    private fun prootTmp(ctx: Context): File = File(ctx.filesDir, "proot-tmp")
    private fun bashFile(ctx: Context): File = File(prefixDir(ctx), "bin/bash")

    // guest（proot 内）视角的固定路径
    const val GUEST_FILES = "/data/data/com.termux/files"
    const val GUEST_PREFIX = "$GUEST_FILES/usr"
    const val GUEST_HOME = "$GUEST_FILES/home"

    /**
     * 共享目录：终端里的 `~/shared` 就是安卓的 `/sdcard/Arix/shared`，同一份文件。
     * 主 App、文件管理器、别的 App、电脑传过来的东西都落这儿，
     * 省得再为「怎么把文件弄进 Linux」发明一套导入导出。
     */
    const val GUEST_SHARED = "$GUEST_HOME/shared"

    fun sharedHostDir(): File =
        File(android.os.Environment.getExternalStorageDirectory(), "Arix/shared")

    fun isInstalled(ctx: Context): Boolean =
        bashFile(ctx).let { it.exists() && it.canExecute() } &&
            File(prootDir(ctx), "proot").canExecute() &&
            File(prootDir(ctx), "libandroid-shmem.so").exists()

    fun info(ctx: Context): String =
        "{\"installed\":${isInstalled(ctx)},\"prefix\":\"${prefixDir(ctx).absolutePath}\"}"

    // ============================================================
    // 安装：解压原版 bootstrap → 重建 SYMLINKS → 安置 proot → 赋可执行位
    // ============================================================
    @Synchronized
    fun install(ctx: Context, log: (String) -> Unit) {
        // 清掉旧布局（filesDir/termux，绑定式时代的残留），回收空间
        File(ctx.filesDir, "termux").let { if (it.exists()) it.deleteRecursively() }

        val prefix = prefixDir(ctx)
        prefix.mkdirs()
        // 完成标记走**独立哨兵文件**，不能拿「bin/bash 在不在」当判据：
        // 首装若在「解出了 bash」之后、applySymlinks/chmodTree 之前被打断（存储满/进程被杀），
        // 下次 install() 会认定 bootstrap 已完成而跳过重建，但 isInstalled 要求 bash.canExecute()
        // → 永远「终端环境准备失败」，用户只能靠重置逃出去。哨兵在全部步骤成功后才写。
        val stamp = File(prefix, ".bootstrap-ok")
        val bootstrapDone = stamp.exists() && File(prefix, "bin/bash").exists()
        if (!bootstrapDone) {
            // 半截环境：清掉重来，别在残骸上叠加
            if (File(prefix, "bin/bash").exists()) log("上次没装完，清理残留 …")
            log("解压官方 bootstrap …")
            // 资产是 **.tar.xz** 不是 zip：同样的内容 zip(deflate) 要 20MB，xz 只要 12.7MB，
            // APK 直接少 7 个多 MB。解码器用本来就在依赖里的 org.tukaani:xz（纯 Java，无 native）。
            // 打包用 preset 6（8MB 字典）而不是 9（64MB 字典）—— 后者解压端就要吃 64MB，手表上会 OOM。
            // 打包脚本见 tools/pack_bootstrap.py；条目路径与旧 zip 完全一致，SYMLINKS.txt 那套不用改。
            // extractTarStream 是 suspend（内部逐条 ensureActive）；install() 本身就是
            // @Synchronized 的阻塞 API、调用方已经在 IO 线程上，这里用 runBlocking 桥一下即可。
            ctx.assets.open(BOOTSTRAP_ASSET).buffered().use { raw ->
                XZInputStream(raw).use { xz ->
                    kotlinx.coroutines.runBlocking {
                        DistroInstaller.extractTarStream(xz, prefix, whiteout = false)
                    }
                }
            }
            log("重建符号链接 …")
            applySymlinks(prefix)
        }

        log("安置 proot …")
        installProot(ctx)
        ensureQuietEnv(ctx)

        if (!bootstrapDone) {
            log("赋可执行权限 …")
            chmodTree(prefix)
            runCatching { stamp.writeText("ok\n") }   // 到这儿才算真装完
        }

        homeDir(ctx).mkdirs()
        tmpDir(ctx).mkdirs()
        prootTmp(ctx).mkdirs()
        log("完成")
    }

    /** 删掉 rootfs 重装（不动 proot-bin 缓存也一并重铺）。 */
    @Synchronized
    fun reset(ctx: Context, log: (String) -> Unit) {
        log("清除旧环境 …")
        rootfsDir(ctx).deleteRecursively()
        prootDir(ctx).deleteRecursively()
        install(ctx, log)
    }

    /** SYMLINKS.txt 每行 `目标←链接路径`（链接相对 usr，形如 ./lib/x.so），分隔符 U+2190。 */
    private fun applySymlinks(prefix: File) {
        val f = File(prefix, "SYMLINKS.txt")
        if (!f.exists()) return
        f.forEachLine { raw ->
            val line = raw.trim()
            val idx = line.indexOf('←')
            if (idx <= 0 || idx >= line.length - 1) return@forEachLine
            val target = line.substring(0, idx)
            val linkRel = line.substring(idx + 1).removePrefix("./")
            val link = File(prefix, linkRel)
            link.parentFile?.mkdirs()
            try { if (isSymlink(link) || link.exists()) link.delete() } catch (_: Exception) {}
            try { Os.symlink(target, link.absolutePath) } catch (e: ErrnoException) {
                Log.w(TAG, "symlink $linkRel -> $target: ${e.message}")
            }
        }
    }

    private fun installProot(ctx: Context) {
        val d = prootDir(ctx)
        d.mkdirs()
        // proot 依赖：libtalloc.so.2 + libandroid-shmem.so（SysV 共享内存垫片，Android bionic 无）。
        // 都放 proot-bin，由 LD_LIBRARY_PATH=proot-bin 让宿主链接器找到。
        for (n in listOf("proot", "loader", "loader32", "libtalloc.so.2", "libandroid-shmem.so")) {
            val out = File(d, n)
            ctx.assets.open("proot/$n").use { i -> out.outputStream().use { i.copyTo(it) } }
        }
        for (n in listOf("proot", "loader", "loader32")) {
            try { Os.chmod(File(d, n).absolutePath, MODE_0755) } catch (_: ErrnoException) {}
        }
    }

    /**
     * 消噪补丁：幂等、极廉价，**每次起终端都调**（老用户环境早就装好了、不会再走 install()）。
     */
    fun ensureQuietEnv(ctx: Context) {
        if (!prefixDir(ctx).exists()) return
        installLinkerConfig(ctx)
        removeFailingSecondStage(prefixDir(ctx))
    }

    /**
     * 消掉每条命令都刷一行的 `WARNING: linker: ... /linkerconfig/ld.config.txt: No such file`。
     * 宿主的 /linkerconfig 绑不进来（这台 ROM 建挂载点 permission denied），但 proot 用 -r 把
     * rootfs 当 /，所以 guest 的 /linkerconfig 就是 rootfs/linkerconfig —— 直接把宿主那份**拷进去**
     * 即可（里面全是 /system、/apex 这些已 bind 的绝对路径，拷过来语义不变）。
     * 宿主那份读不到（部分 ROM 限制）才退回一份最小配置；再不行也只是恢复成原来的警告，无回归。
     */
    private fun installLinkerConfig(ctx: Context) {
        val dir = File(rootfsDir(ctx), "linkerconfig")
        val out = File(dir, "ld.config.txt")
        if (out.exists() && out.length() > 0) return
        dir.mkdirs()
        val host = File("/linkerconfig/ld.config.txt")
        try {
            if (host.canRead()) { host.copyTo(out, overwrite = true); return }
        } catch (e: Exception) {
            Log.w(TAG, "拷宿主 ld.config.txt 失败：${e.message}")
        }
        try {
            out.writeText(MINIMAL_LD_CONFIG)
        } catch (e: Exception) {
            Log.w(TAG, "写最小 ld.config.txt 失败：${e.message}")
        }
    }

    /**
     * bootstrap 的二段 fallback 脚本每次登录都跑、每次都失败（它判 `id -u`，而 linker 警告串进了
     * 输出 → "uid not valid"）。环境实际已由 install() 铺好（SYMLINKS+chmod），这脚本没有存在价值，
     * 只贡献噪声，删掉。
     */
    private fun removeFailingSecondStage(prefix: File) {
        val f = File(prefix, "etc/profile.d/01-termux-bootstrap-second-stage-fallback.sh")
        if (f.exists()) try { f.delete() } catch (_: Exception) {}
    }

    /**
     * 整树 0755。用 [FsUtil.chmodTree] 的手写递归而非 `walkTopDown()`：后者会**跟随目录符号链接**，
     * 而这个函数恰好跑在 [applySymlinks] 之后，rootfs 里遍地都是软链（含指向宿主真目录的绝对软链）。
     */
    private fun chmodTree(prefix: File) = FsUtil.chmodTree(prefix, MODE_0755)

    private fun isSymlink(f: File): Boolean = FsUtil.isSymlink(f)

    // ============================================================
    // 登录 shell 选择（bash/zsh/fish/…）—— App 自己控制，不赌 guest 的 chsh
    // ============================================================
    private const val UI_PREFS = "term_ui"     // 与 TermActivity 同一份
    private const val KEY_SHELL = "shell"       // 存 guest 全路径，如 /data/data/com.termux/files/usr/bin/zsh
    /** 认得的 shell 名，按常见度排；只列出 $PREFIX/bin 里**真装了**的。 */
    private val KNOWN_SHELLS = listOf("bash", "zsh", "fish", "dash", "ash", "ksh", "mksh", "tcsh", "sh")

    data class ShellInfo(val name: String, val guestPath: String)

    /** guest `/data/data/com.termux/files/...` 在 `proot -r rootfs` 下物理落在 rootfs 同路径，宿主侧直接可校验。 */
    private fun guestToHost(ctx: Context, guestPath: String): File = File(rootfsDir(ctx), guestPath.trimStart('/'))
    private fun shellUsable(ctx: Context, guestPath: String): Boolean =
        guestToHost(ctx, guestPath).let { it.isFile && it.canExecute() }

    /** 检测已装的 shell（给设置页列表用）。装了才出现——用户一眼看出 zsh/fish 到底装没装。 */
    fun detectShells(ctx: Context): List<ShellInfo> {
        val bin = File(prefixDir(ctx), "bin")
        return KNOWN_SHELLS.mapNotNull { name ->
            val f = File(bin, name)
            if (f.isFile && f.canExecute()) ShellInfo(name, "$GUEST_PREFIX/bin/$name") else null
        }
    }

    fun selectedShell(ctx: Context): String? =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_SHELL, null)
    fun setSelectedShell(ctx: Context, guestPath: String?) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (guestPath == null) remove(KEY_SHELL) else putString(KEY_SHELL, guestPath) }.apply()
    }

    /**
     * 交互终端要起哪个 shell。优先级：
     *  ① App 设置里用户选的（最可靠——App 直接控制 argv，不依赖 guest 里 chsh 是否真写进了 passwd）；
     *  ② guest 里 `chsh` 设的登录 shell（读 `$PREFIX/etc/passwd` 第 7 段），兼容用命令行改的；
     *  ③ 回落 bash。
     * 每一步都**校验该 shell 真装了**（对应宿主二进制存在可执行）才用，坏值一律往下回落，绝不让终端起不来。
     */
    fun loginShell(ctx: Context): String {
        val fallback = "$GUEST_PREFIX/bin/bash"
        // ① 设置里选的
        selectedShell(ctx)?.let { if (shellUsable(ctx, it)) return it }
        // ② chsh 写的 passwd
        try {
            val passwd = File(prefixDir(ctx), "etc/passwd")
            if (passwd.isFile && passwd.length() <= 256 * 1024) {
                var homeMatch: String? = null; var firstValid: String? = null
                passwd.bufferedReader().useLines { lines ->
                    for (raw in lines) {
                        val line = raw.trim()
                        if (line.isEmpty() || line.startsWith('#')) continue
                        val f = line.split(':')
                        if (f.size < 7) continue
                        val sh = f[6].trim(); if (sh.isEmpty()) continue
                        if (firstValid == null) firstValid = sh
                        if (f[5].trim() == GUEST_HOME) { homeMatch = sh; break }
                    }
                }
                (homeMatch ?: firstValid)?.let { sh ->
                    val guestPath = if (sh.startsWith("/")) sh else "$GUEST_PREFIX/bin/${sh.substringAfterLast('/')}"
                    if (shellUsable(ctx, guestPath)) return guestPath
                }
            }
        } catch (_: Exception) {}
        return fallback
    }

    // ============================================================
    // 执行后端：proot（默认·免 root）/ chroot（需 root，无 proot 的翻译损耗）
    // 同一份 rootfs 两种后端通用：proot 用 `-r rootfs` 把它当 /，chroot 直接 `chroot rootfs`，
    // Termux 前缀 /data/data/com.termux/files/usr 在 rootfs 里物理存在，两边都命中。
    // ============================================================
    enum class Backend { PROOT, CHROOT }

    private const val KEY_BACKEND = "backend"   // 存 term_ui（与 shell 同一份）

    /** su 常见落点；`suAvailable` 静默探这些（存在≠已授权），`suPath` 取第一个可执行的。 */
    private val SU_PATHS = listOf(
        "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/magisk/.core/bin/su", "/debug_ramdisk/su", "/system/sbin/su", "/vendor/bin/su",
    )

    fun activeBackend(ctx: Context): Backend =
        if (ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_BACKEND, null) == "chroot")
            Backend.CHROOT else Backend.PROOT

    fun setBackend(ctx: Context, b: Backend) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_BACKEND, if (b == Backend.CHROOT) "chroot" else "proot").apply()
    }

    /** su 二进制在不在（静默、**不弹授权框**）——用来决定 UI 要不要给出 chroot 选项。存在≠已授权。 */
    fun suAvailable(): Boolean =
        SU_PATHS.any { runCatching { File(it).canExecute() }.getOrDefault(false) }

    private fun suPath(): String =
        SU_PATHS.firstOrNull { runCatching { File(it).canExecute() }.getOrDefault(false) } ?: "su"

    /**
     * 真跑一次 `su -c id -u` 确认能拿到 root（**会弹 Magisk/SuperSU 授权框**，可能阻塞等用户点授权）。
     * 只在用户在设置里主动启用 chroot 时调；调用方务必放 IO 线程。
     */
    fun verifyRoot(): Boolean = runCatching {
        val p = ProcessBuilder(suPath(), "-c", "id -u").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out.lineSequence().any { it.trim() == "0" }
    }.getOrDefault(false)

    // ============================================================
    // 启动构造（argv + env）—— 按后端分派
    // ============================================================
    /**
     * chroot 只作用于**交互终端**（用户亲自坐在前面、显式在设置里选了 chroot 的那条路）。
     * **安全红线**：AI / 插件 / MCP 走的一次性命令与管道（interactive=false）一律留在 proot——
     *   ① 绝不让自动化路径随一个 pref 设置就静默拿到 root（chroot 里进程即 uid 0）；
     *   ② Termux 的 apt/pkg 本就拒绝 root 运行，非交互装包也必须待在 proot(app uid) 才work。
     */
    private fun launchIsChroot(ctx: Context, interactive: Boolean): Boolean =
        interactive && activeBackend(ctx) == Backend.CHROOT && activeDistro(ctx) == null

    /** 当前激活且已装好的发行版（非 Termux/系统终端）；否则 null（回落 Termux）。 */
    private fun activeDistro(ctx: Context): DistroSpec? =
        EnvRegistry.activeEnv(ctx)
            .takeIf { it != EnvRegistry.TERMUX && it != EnvRegistry.SYSTEM }
            ?.let { EnvRegistry.spec(ctx, it) }
            ?.takeIf { EnvRegistry.isDistroInstalled(ctx, it.id) }

    /**
     * 系统终端**只对交互终端生效**（用户亲手坐在前面点开的那条路）。
     *
     * **安全红线**（与 chroot 那条同源，见本文件下方 chroot 段与红队结论）：AI 的 linux_exec、插件、
     * MCP 走的一次性命令与长驻管道（interactive=false）一律留在 proot 容器里 ——
     *  ① 自动化路径不该因为用户在 UI 上选了「系统终端」，就静默获得对手机本体的直接 shell；
     *  ② 开了「以 root 启动」时更是如此：那等于把 su 递给了 AI，这是绝对不行的。
     * 因此非交互场景遇到 SYSTEM 环境时，按「回落 Termux」处理。
     */
    private fun isSystemEnv(ctx: Context, interactive: Boolean): Boolean =
        interactive && EnvRegistry.activeEnv(ctx) == EnvRegistry.SYSTEM

    /**
     * 把 `su` 从**非交互**容器里遮掉。
     *
     * 上面那条红线只管住了「哪条路会跳过容器」，管不住「容器里有什么」：proot 无条件 `-b /system`
     * （Termux 的二进制要靠系统 linker + bionic），于是 `/system/bin/su` 也一起进了容器。
     * 在已 root 且授权过本 App 的机器上，AI 的 linux_exec 只要敲 `/system/bin/su -c '…'` 就拿到真 root，
     * 红线等于绕过去了。做法：拿一个**空的不可执行文件**盖住所有已知 su 路径。
     *
     * 交互终端不动（用户亲手开的系统终端本来就该能 su，那是明示功能）。
     */
    private fun maskSuArgs(ctx: Context, interactive: Boolean): List<String> {
        if (interactive) return emptyList()
        val blank = File(prootDir(ctx), ".nosu")
        runCatching {
            if (!blank.isFile) { blank.parentFile?.mkdirs(); blank.writeText("") }
            Os.chmod(blank.absolutePath, 256)   // 0400：读得到、绝对执行不了
        }
        if (!blank.isFile) return emptyList()
        val out = mutableListOf<String>()
        for (p in SU_PATHS) if (File(p).exists()) { out += "-b"; out += "${blank.absolutePath}:$p" }
        return out
    }

    // ============================================================
    // 系统终端：不进任何容器，直接跑安卓自己的 shell
    // ============================================================
    private const val KEY_SYS_ROOT = "system_root"   // 系统终端是否以 su 起

    fun systemRootEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_SYS_ROOT, false)

    fun setSystemRoot(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_SYS_ROOT, on).apply()
    }

    /**
     * 系统终端的家目录：App 私有目录下单开一间，别和 proot 的 rootfs 混在一起。
     * 顺手把 `~/shared` 软链到共享目录 —— 容器里那份是 proot 绑挂上去的，系统终端没有 proot，
     * 只能靠软链，好让 `arix-env`（它固定读 `$HOME/shared/.arix-env`）在系统终端里也能用。
     */
    fun systemHome(ctx: Context): File = File(ctx.filesDir, "sysroot-home").apply {
        mkdirs()
        val link = File(this, "shared")
        if (!link.exists()) runCatching {
            val host = sharedHostDir()
            if (host.exists() || host.mkdirs()) Os.symlink(host.absolutePath, link.absolutePath)
        }
    }

    /**
     * 系统终端的 argv —— 跑的是 `/system/bin/sh`（安卓自带 toybox 的 shell），
     * **看到的就是手机真实的文件系统**：/data、/sdcard、/proc、/system 全在原位，
     * `pm`、`am`、`dumpsys`、`settings`、`logcat`、`getprop` 这些安卓命令直接能用。
     *
     * 与 proot 容器的分工：容器是「跑 Linux 软件」（apt 装东西、编译、跑服务），
     * 系统终端是「调手机本体」（看日志、改设置、装卸 App、查进程）。两者互补，不是替代关系。
     *
     * root：开关打开且机器有 su 时用 `su` 起——**每次起会话都会弹一次授权框**（Magisk/KernelSU 的行为），
     * 这是应该的，不该被我们绕过。没 root 就老老实实以 App 自己的 uid 跑，
     * 那时能看的东西受安卓沙盒限制（/data/data 别家的目录进不去），但 /sdcard 和大部分 /proc 仍可读。
     */
    private fun buildSystemArgv(ctx: Context, interactive: Boolean, command: String?): List<String> {
        val useRoot = systemRootEnabled(ctx) && suAvailable()
        val sh = listOf("/system/bin/sh", "/bin/sh").firstOrNull { File(it).canExecute() } ?: "/system/bin/sh"
        return when {
            useRoot && interactive -> listOf(suPath())          // 裸 su = 交互 root shell（各家 su 都支持）
            useRoot -> listOf(suPath(), "-c", command ?: "true")
            interactive -> listOf(sh, "-i")
            else -> listOf(sh, "-c", command ?: "true")
        }
    }

    private fun buildSystemEnv(ctx: Context): Map<String, String> = linkedMapOf(
        // 加上 Termux 的 bin 没意义（那些二进制离开 proot 就找不到自己的 lib），故意只给系统路径；
        // 家目录也进 PATH，好让我们自己放进去的 arix-env 直接敲得到。
        "PATH" to "${systemHome(ctx).absolutePath}:/system/bin:/system/xbin:/vendor/bin:/product/bin",
        "HOME" to systemHome(ctx).absolutePath,
        "TMPDIR" to ctx.cacheDir.absolutePath,
        "TERM" to "xterm-256color",
        "LANG" to "en_US.UTF-8",
        "ANDROID_ROOT" to "/system",
        "ANDROID_DATA" to "/data",
        "EXTERNAL_STORAGE" to "/sdcard",
        "HOSTNAME" to "android",
        // 安卓的 sh 是 mksh：交互式启动时会 source `$ENV` 指向的文件 —— 美化配置就挂在这儿
        // （mksh 不读 .bashrc/.profile，不设 ENV 的话我们写的提示符对系统终端一点用没有）
        "ENV" to File(systemHome(ctx), ".mkshrc").absolutePath,
    )

    /**
     * 会话「身份指纹」——**当前这条 argv 是由哪些设置决定的**。
     * TermActivity 拿它跟活着的会话比对：一旦用户在别的页面改了环境/后端/shell，回到终端就能发现
     * 「屏幕上这个会话已经不是你现在选的那个了」，从而自动重开。
     *
     * （这正是「切了容器却还在 Termux 里」那个 bug 的根子：切换只写 prefs，而 argv 只在起会话时读一次，
     * 活着的会话不会自己变身。）
     */
    fun sessionSignature(ctx: Context): String {
        val env = EnvRegistry.activeEnv(ctx)
        val base = when (env) {
            EnvRegistry.SYSTEM -> "system|root=${systemRootEnabled(ctx) && suAvailable()}"
            EnvRegistry.TERMUX -> "termux|${activeBackend(ctx)}|${loginShell(ctx)}"
            else -> {
                val ready = EnvRegistry.isDistroInstalled(ctx, env)
                if (ready) "distro:$env" else "termux|${activeBackend(ctx)}|${loginShell(ctx)}"  // 没装好会回落 Termux
            }
        }
        // 提示符美化和启动信息都是写进 rc / profile.d 的，**只有新会话才读得到**。
        // 它们不进签名的话，设置页那句「回终端会自动重开会话生效」就是假的：
        // TermActivity 比对签名发现没变、不重开，用户回终端什么都看不到（改完还以为没生效）。
        // 图形开关/后端/显示号也进签名：改完不重开会话的话，容器里 DISPLAY 还是空的，
        // 用户开完图形回来敲 xterm 只会得到 "cannot open display"。
        return "$base|ps=${TermBeautify.selectedStyle(ctx)}|greet=${TermBeautify.greetingEnabled(ctx)}" +
            "|fetch=${FetchSetup.mode(ctx)}|gfx=${GraphicsEnv.signature(ctx)}"
    }

    fun buildLaunchArgv(ctx: Context, interactive: Boolean, command: String?): List<String> {
        // 系统终端：直接跑安卓的 shell，什么容器都不套（仅交互，见 isSystemEnv 的红线说明）
        if (isSystemEnv(ctx, interactive)) return buildSystemArgv(ctx, interactive, command)
        // 激活的是某个已装发行版：
        //  · 内核放行 unprivileged user namespace → 走 rootless 容器快路（unshare -Urmpf + chroot）：
        //    容器内假 root（apt/apk 装得动），宿主上仍是 App 普通 uid（rm -rf 出不去、无后门），
        //    且内核原生命名空间隔离**无 proot 的 ptrace 逐系统调用拦截**，明显更快，仍免手机 root。
        //  · 不支持（老内核/被 ROM 禁用）→ 自动退回现有 proot（-0 假 root）。通用一套、不挑设备。
        // 发行版**不走 chroot 后端**：chroot-as-root 对发行版是同一个提权问题；userns 的“root”只是命名空间内的假 root，安全。
        activeDistro(ctx)?.let { spec ->
            return if (usernsSupported(ctx)) buildDistroUsernsArgv(ctx, spec, interactive, command)
            else buildDistroProotArgv(ctx, spec, interactive, command)
        }
        return if (launchIsChroot(ctx, interactive)) buildChrootArgv(ctx)
        else buildProotArgv(ctx, interactive, command)
    }

    private fun buildProotArgv(ctx: Context, interactive: Boolean, command: String?): List<String> {
        val proot = File(prootDir(ctx), "proot").absolutePath
        val rootfs = rootfsDir(ctx).absolutePath
        val argv = mutableListOf(
            proot,
            "--kill-on-exit",
            // 不加 -0：Termux 的 pkg/apt 设计为以普通用户(app uid)运行，伪 root(uid 0)会被 pkg 明确拒绝、
            // bootstrap 二段也判 uid 0 无效。proot 靠 -r 做路径虚拟化，不需要伪 root。
            "-r", rootfs,                // rootfs 当 /，com.termux 前缀物理命中
            "-b", "/proc",
            "-b", "/dev",
            "-b", "/dev/pts",
            "-b", "/sys",
            "-b", "/system",             // Termux 二进制用系统 linker + bionic libc
        )
        // 存在才 bind。/linkerconfig 不 bind：常因权限 bind 失败，且缺它只是让 linker 回退默认配置+打个警告(无害)。
        for (p in listOf("/apex", "/vendor", "/product", "/storage", "/sdcard")) {
            if (File(p).exists()) { argv += "-b"; argv += p }
        }
        argv += maskSuArgs(ctx, interactive)      // 非交互路径里把 su 盖掉，见该函数注释
        // 图形化：X socket + /dev/shm（关着就是空表，行为与开图形前完全一致）
        argv += GraphicsEnv.prootBindArgs(ctx, rootfsDir(ctx), termux = true)
        // 共享目录：宿主 /sdcard/Arix/shared → guest ~/shared。
        // 挂载点必须在 rootfs 里先存在（proot 不会替你建），没存储权限时 mkdirs 会失败，那就不绑、不报错。
        runCatching {
            val host = sharedHostDir()
            if (host.exists() || host.mkdirs()) {
                File(rootfsDir(ctx), GUEST_SHARED.trimStart('/')).mkdirs()
                argv += "-b"; argv += "${host.absolutePath}:$GUEST_SHARED"
            }
        }
        // 交互终端起用户 chsh 设的登录 shell（这才让 zsh/oh-my-zsh 美化生效）；非交互的一次性命令(linux_exec/code_runner)
        // 仍用 bash——那条路不需要用户的花式 shell，还免得每次都 source 一遍 oh-my-zsh 拖慢。--login 对 bash/zsh 都通。
        val shell = if (interactive) loginShell(ctx) else "$GUEST_PREFIX/bin/bash"
        argv += listOf("-w", GUEST_HOME, shell, "--login")
        if (interactive) argv += "-i" else { argv += "-c"; argv += (command ?: "true") }
        return argv
    }

    // ---- 通用发行版（Debian/Ubuntu/Alpine…）跑在 proot 里 ----
    // 与 Termux 那条的差异：① 发行版自带 glibc/musl + 自己的 linker，不靠系统 bionic（/system 绑着无害、按存在绑）；
    // ② 期望以 root 运行 → 加 -0（proot 假 root，仍被关在 app-uid 沙盒里，rm -rf 出不去宿主）；
    // ③ apt/dpkg 在 Android 无硬链接的文件系统上要 --link2symlink；④ 标准 FHS：根=/、家=/root、shell=/bin/bash。
    // proot 二进制/loader 复用 Termux 装的那份（prootDir），guest 环境经 argv 里的 `env -i` 传。
    // ⚠ 具体 flag 参照 proot-distro，「查源」核实后可能微调。
    /** 发行版首跑前的幂等准备：伪造 /proc 下若干项 与 /sys/fs/selinux（Android 限制真读，proot 把这些 bind 进去骗过程序）、
     *  写 DNS/hosts（发行版起来常空白解析不了域名）、建挂载点。参照 proot-distro 的 setup_fake_sysdata。 */
    private fun ensureDistroRuntime(ctx: Context, spec: DistroSpec) {
        val rootfs = EnvRegistry.distroRootfs(ctx, spec.id)
        if (!rootfs.isDirectory) return
        val procFakes = mapOf(
            "proc/.loadavg" to "0.00 0.00 0.00 0/1 1\n",
            "proc/.stat" to "cpu  0 0 0 0 0 0 0 0 0 0\n",
            "proc/.uptime" to "0.00 0.00\n",
            "proc/.version" to "Linux version 6.1.0 (arix@proot) #1 SMP PREEMPT\n",
            "proc/.vmstat" to "nr_free_pages 0\n",
            "proc/.sysctl_entry_cap_last_cap" to "40\n",
            "proc/.sysctl_inotify_max_user_watches" to "8192\n",
        )
        for ((rel, content) in procFakes) File(rootfs, rel).let {
            if (!it.exists()) { it.parentFile?.mkdirs(); runCatching { it.writeText(content) } }
        }
        File(rootfs, "sys/.empty").let { if (!it.exists()) runCatching { it.mkdirs() } }
        // resolv.conf / hosts：镜像里这两个常是软链，若指向 rootfs 外面的路径，
        // 直接 writeText 会**跟随软链写到容器外**。先把软链摘掉再写。
        File(rootfs, "etc/resolv.conf").let {
            if (FsUtil.isSymlink(it)) it.delete()
            if (!it.isFile || it.length() == 0L) { it.parentFile?.mkdirs(); runCatching { it.writeText("nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n") } }
        }
        File(rootfs, "etc/hosts").let {
            if (FsUtil.isSymlink(it)) it.delete()
            if (!it.isFile || it.length() == 0L) { it.parentFile?.mkdirs(); runCatching { it.writeText("127.0.0.1 localhost\n") } }
        }
        for (d in listOf("proc", "dev", "sys", "root", "tmp")) runCatching { File(rootfs, d).mkdirs() }
    }

    private fun buildDistroProotArgv(ctx: Context, spec: DistroSpec, interactive: Boolean, command: String?): List<String> {
        ensureDistroRuntime(ctx, spec)
        val proot = File(prootDir(ctx), "proot").absolutePath
        val rootfs = EnvRegistry.distroRootfs(ctx, spec.id).absolutePath
        val argv = mutableListOf(
            proot,
            "--kill-on-exit",
            "--link2symlink",       // Android FS 无硬链接：apt/dpkg 建硬链接时 proot 转成符号链接
            "-0",                   // 容器内假 root（发行版期望 root；proot 仍限制在 app uid，宿主安全）
            "-r", rootfs,
            "-w", spec.home,
            "-b", "/dev",
            "-b", "/dev/urandom:/dev/random",
            "-b", "/proc",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "/sys",
            // 伪造 /proc（由 ensureDistroRuntime 预置文件）
            "-b", "$rootfs/proc/.loadavg:/proc/loadavg",
            "-b", "$rootfs/proc/.stat:/proc/stat",
            "-b", "$rootfs/proc/.uptime:/proc/uptime",
            "-b", "$rootfs/proc/.version:/proc/version",
            "-b", "$rootfs/proc/.vmstat:/proc/vmstat",
            "-b", "$rootfs/proc/.sysctl_entry_cap_last_cap:/proc/sys/kernel/cap_last_cap",
            "-b", "$rootfs/proc/.sysctl_inotify_max_user_watches:/proc/sys/fs/inotify/max_user_watches",
            "-b", "$rootfs/sys/.empty:/sys/fs/selinux",
        )
        for (p in listOf("/system", "/vendor", "/apex", "/linkerconfig/ld.config.txt", "/storage", "/sdcard")) {
            if (File(p).exists()) { argv += "-b"; argv += p }
        }
        argv += maskSuArgs(ctx, interactive)
        argv += GraphicsEnv.prootBindArgs(ctx, EnvRegistry.distroRootfs(ctx, spec.id), termux = false)
        // 共享目录：宿主 /sdcard/Arix/shared → guest <home>/shared（挂载点须先在 rootfs 里存在）
        val guestShared = "${spec.home}/shared"
        runCatching {
            val host = sharedHostDir()
            if (host.exists() || host.mkdirs()) {
                File(rootfs, guestShared.trimStart('/')).mkdirs()
                argv += "-b"; argv += "${host.absolutePath}:$guestShared"
            }
        }
        // 交互优先 bash（发行版多半装了），没有就 sh。proot-distro 从 /etc/passwd 取登录 shell，这里简化为 bash/sh -l
        val shell = if (File(rootfs, "bin/bash").isFile) "/bin/bash" else "/bin/sh"
        argv += listOf(
            "/usr/bin/env", "-i",
            "HOME=${spec.home}",
            "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM=xterm-256color",
            "TMPDIR=/tmp",
        )
        argv += GraphicsEnv.guestEnvArgs(ctx, termux = false)   // DISPLAY / XDG_RUNTIME_DIR（关着则为空）
        argv += listOf(
            shell, "-l",           // 登录 shell；交互靠 pty 天然进交互态，非交互补 -c
        )
        if (!interactive) { argv += "-c"; argv += (command ?: "true") }
        return argv
    }

    // ---- 发行版快路：unprivileged user namespace（rootless 容器，免手机 root、无 proot 翻译损耗）----
    //
    // 思路：`unshare --user --map-root-user --mount --pid --fork` 起一个新的 user+mount+pid 命名空间——
    //   · --map-root-user 把当前 App uid 映射成命名空间内的 0，于是容器里 `id` 是 root，apt/apk 装得动；
    //   · 但这只是**命名空间内的假 root**，宿主内核看到的仍是 App 的普通 uid，无任何真实提权（无后门）；
    //   · --mount 给独立挂载表，容器里的 bind mount 不泄漏到宿主；退出时命名空间销毁自动清理，无需 umount 善后；
    //   · --pid --fork 让 shell 成为新 pid ns 的 init(pid 1)，退出即拆掉整个 ns，进程清干净；
    //   · chroot 到 rootfs 后，rm -rf / 只砸命名空间内那份 rootfs，**出不去宿主文件系统**（和 proot 同样安全边界）；
    //   · 全程内核原生隔离，**没有 proot 逐 syscall 的 ptrace 拦截翻译**，故明显更快。
    // 不支持时由 buildLaunchArgv 自动回退 buildDistroProotArgv。unshare/mount/chroot 都用系统 toybox（/system/bin）。

    @Volatile private var usernsCache: Boolean? = null

    /** 系统 unshare（Android toybox 自带）。优先绝对路径，取不到就靠 PATH（buildEnv 给了 /system/bin）。 */
    private fun unsharePath(): String =
        File("/system/bin/unshare").let { if (it.canExecute()) it.absolutePath else "unshare" }

    /**
     * 内核是否放行 unprivileged user namespace（rootless 容器）。**运行时真测**、结果缓存（只测一次）。
     * 判据：真起一个 user+mount ns 跑 `true`，退出码 0 即放行；辅以 /proc/sys/user/max_user_namespaces>0
     * （显式为 0 表示 ROM 禁用了，直接判否）。任何异常 / 3s 超时一律 false → 回退 proot。
     * ⚠ 检测通过≠一定能起容器（不同内核对 mount/pid ns 的细节差异大）；真机若切过去起不来，用户可在设置回 proot。
     */
    fun usernsSupported(ctx: Context): Boolean {
        usernsCache?.let { return it }
        synchronized(this) {
            usernsCache?.let { return it }
            val result = runCatching { probeUserns() }.getOrDefault(false)
            usernsCache = result
            return result
        }
    }

    private fun probeUserns(): Boolean {
        // 内核开关：文件存在且显式为 0 = 被禁用，省掉真测直接判否（文件缺失=未知，仍往下真测）。
        File("/proc/sys/user/max_user_namespaces").let { f ->
            if (f.exists()) {
                val n = runCatching { f.readText().trim().toLongOrNull() }.getOrNull() ?: -1L
                if (n == 0L) return false
            }
        }
        // 真测：起 user+mount ns 跑 true。--map-root-user 需内核放行 unprivileged userns，否则非 0 退出。
        // **flag 必须和真启动那条完全一致**（见 buildDistroUsernsArgv）：老 toybox 的 unshare 没有
        // --pid/--fork，只测 --user --mount 会「探测通过、真起立刻失败」，用户只看到闪一下的空标签。
        val p = ProcessBuilder(unsharePath(), "--user", "--map-root-user", "--mount", "--pid", "--fork", "true")
            .redirectErrorStream(true).start()
        return try {
            if (!p.waitFor(3, TimeUnit.SECONDS)) { runCatching { p.destroyForcibly() }; false }
            else p.exitValue() == 0
        } finally {
            runCatching { p.destroyForcibly() }
        }
    }

    /** shell 单引号转义：把命令安全地内联进 `sh -c` 脚本（' → '\''），堵注入。 */
    private fun shSingleQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    private fun buildDistroUsernsArgv(ctx: Context, spec: DistroSpec, interactive: Boolean, command: String?): List<String> {
        ensureDistroRuntime(ctx, spec)                 // 复用 proot 那条的幂等准备（伪 /proc、DNS/hosts、挂载点）
        val rootfsFile = EnvRegistry.distroRootfs(ctx, spec.id)
        val rootfs = rootfsFile.absolutePath
        // shell 选择同 proot 那条：装了 bash 用 bash，否则 sh。均为固定 FHS 路径。
        val shell = if (File(rootfsFile, "bin/bash").isFile) "/bin/bash" else "/bin/sh"
        val guestShared = "${spec.home}/shared"
        // 宿主共享目录：存在/可建才挂（无存储权限则跳过、不报错）。路径是固定 App 常量，仍单引号内联防御。
        val sharedHost = runCatching {
            sharedHostDir().takeIf { it.exists() || it.mkdirs() }?.absolutePath
        }.getOrNull()

        // 容器内最终进程：chroot 进 rootfs → env -i 净化环境 → 登录 shell。非交互补 -c（命令做单引号转义）。
        val execTail = buildString {
            append("exec chroot \"\$R\" /usr/bin/env -i")
            append(" HOME=").append(spec.home)
            append(" LANG=C.UTF-8")
            append(" PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin")
            append(" TERM=xterm-256color TMPDIR=/tmp ")
            GraphicsEnv.guestEnvInline(ctx, termux = false).let { if (it.isNotEmpty()) append(it).append(' ') }
            append(shell).append(" -l")
            if (!interactive) { append(" -c ").append(shSingleQuote(command ?: "true")) }
        }

        // 内联脚本（作为 sh -c 的单个参数；rootfs/共享路径来自固定常量，仍单引号包裹）。
        // 这段以“命名空间内 root”运行——不是真提权，只在容器内 bind + chroot，比真 root chroot 安全得多。
        // bind 用 `-o bind`（toybox mount 认，与本仓 chroot 那条同款；`--bind` 长选项部分 toybox 不识别）。
        val script = buildString {
            append("R='").append(rootfs).append("'\n")
            // bind 目标须先存在（ensureDistroRuntime 已建 proc/dev/sys/tmp，这里补 dev/pts 及系统目录挂载点）
            append("for d in proc dev sys dev/pts apex vendor system tmp; do mkdir -p \"\$R/\$d\"; done\n")
            append("mount -t proc proc \"\$R/proc\" 2>/dev/null || mount -o bind /proc \"\$R/proc\"\n")
            append("mount -o bind /dev \"\$R/dev\"\n")
            append("mount -o bind /sys \"\$R/sys\"\n")
            append("[ -d /apex ] && mount -o bind /apex \"\$R/apex\"\n")   // 发行版多半不需要，绑着无害
            append("[ -d /vendor ] && mount -o bind /vendor \"\$R/vendor\"\n")
            append("[ -d /system ] && mount -o bind /system \"\$R/system\"\n")
            append("mount -t devpts devpts \"\$R/dev/pts\" 2>/dev/null || mount -o bind /dev/pts \"\$R/dev/pts\"\n")
            if (sharedHost != null) {
                append("mkdir -p \"\$R").append(guestShared).append("\"\n")
                append("mount -o bind '").append(sharedHost).append("' \"\$R").append(guestShared).append("\" 2>/dev/null\n")
            }
            append(GraphicsEnv.mountScript(ctx, termux = false))   // X socket + /dev/shm（关着则为空串）
            append(execTail).append("\n")
        }

        // -Urmpf：user(假root)+mount(独立挂载表)+pid(shell 成 init)+fork。exec 顶掉 sh，shell 退出即拆 ns，清干净。
        return listOf(
            unsharePath(), "--user", "--map-root-user", "--mount", "--pid", "--fork",
            "sh", "-c", script,
        )
    }

    // ---- chroot（需 root，仅交互终端）----
    //
    // chroot 不像 proot 能在用户态虚拟挂载：得以 root 真 `mount --bind` 把 /dev、/proc、/sys、
    // /system（Termux 二进制的 linker+bionic）、/apex 等塞进 rootfs，再 `chroot`。
    //
    // 安全做法（这段以 root 运行，任何注入=提权，故格外收紧）：
    //  · **整段脚本内联进 `su -c` 参数**，不落盘——落盘脚本在 app 私有目录，而 guest 与 app 同 uid，
    //    能在「写脚本→su 读脚本」之间把它改掉（TOCTOU 提权）。内联后无文件可改。
    //  · 脚本里唯一的**可变量**是登录 shell 路径（来自 guest 可写的 passwd 第 7 段）→ 用 [SAFE_SHELL]
    //    白名单化，含引号/分号一律回落 bash，堵住「passwd 里塞 `bash'; rm -rf /;'` 提权」。
    //  · 退出时 `umount -l` 清理（不赌 unshare 存在）；rootfs 布局与 proot `-r` 完全通用。
    //
    // ⚠ 需 root 真机验：挂载能否成功、/dev/pts 能否给 PTY、退出后挂载是否干净、以及
    //   **chroot 里的 shell 以 uid 0 运行**（Termux apt/pkg 会因此拒绝装包——见下节报告，是已知取舍）。
    private fun buildChrootArgv(ctx: Context): List<String> {
        val rootfs = rootfsDir(ctx).absolutePath
        // 登录 shell 白名单化：非法字符（引号/分号/空格…）一律回落 bash，绝不让它注入 root 脚本。
        val shell = loginShell(ctx).takeIf { SAFE_SHELL.matches(it) } ?: "$GUEST_PREFIX/bin/bash"
        val sharedHost = runCatching {
            sharedHostDir().takeIf { it.exists() || it.mkdirs() }?.absolutePath
        }.getOrNull()?.takeIf { SAFE_SHELL.matches(it) }   // 共享路径也过白名单（防御性，正常是固定 app 路径）
        val script = buildString {
            append("R='").append(rootfs).append("'\n")
            append("for d in dev proc sys dev/pts system apex vendor product linkerconfig; do [ -d \"\$R/\$d\" ] || mkdir -p \"\$R/\$d\"; done\n")
            // 卸载列表（挂载与清理共用一份，别两处各写各的漏掉项）
            append("ARIX_MNT=\"\$R/dev/pts \$R/dev \$R/proc \$R/sys \$R/system \$R/apex \$R/vendor \$R/product \$R")
                .append(GUEST_SHARED)
            // 图形化那几个也得进卸载表，漏了就把 bind mount 泄漏到重启（chroot 这条是真挂载，不是 proot 的虚拟绑定）
            for (t in GraphicsEnv.umountTargets(termux = true)) append(" \$R").append(t)
            append("\"\n")
            append("arix_umount() { umount -l \$ARIX_MNT 2>/dev/null; }\n")
            // ① 先清一遍上次残留：会话被 SIGKILL 掉时下面的 trap 是跑不到的（KILL 不可捕获），
            //    那些 bind mount 会一直挂到重启。开工前无条件卸一次，等于每次进来自愈。
            append("arix_umount\n")
            // ② 可捕获的退出路径都清理（正常 exit / 被 TERM / 挂断 / Ctrl-C）
            append("trap arix_umount EXIT INT TERM HUP\n")
            append("mount -o bind /dev \"\$R/dev\" 2>/dev/null\n")
            append("mount -o bind /proc \"\$R/proc\" 2>/dev/null\n")
            append("mount -o bind /sys \"\$R/sys\" 2>/dev/null\n")
            append("mount -t devpts devpts \"\$R/dev/pts\" 2>/dev/null || mount -o bind /dev/pts \"\$R/dev/pts\" 2>/dev/null\n")
            append("mount -o bind /system \"\$R/system\" 2>/dev/null\n")
            append("[ -d /apex ] && mount -o bind /apex \"\$R/apex\" 2>/dev/null\n")
            append("[ -d /vendor ] && mount -o bind /vendor \"\$R/vendor\" 2>/dev/null\n")
            append("[ -d /product ] && mount -o bind /product \"\$R/product\" 2>/dev/null\n")
            if (sharedHost != null) {
                append("mkdir -p \"\$R").append(GUEST_SHARED).append("\" 2>/dev/null\n")
                append("mount -o bind '").append(sharedHost).append("' \"\$R").append(GUEST_SHARED).append("\" 2>/dev/null\n")
            }
            append(GraphicsEnv.mountScript(ctx, termux = true))    // X socket + /dev/shm（关着则为空串）
            // env … chroot：把 guest 环境喂给 chroot 里的进程（不赌 su 透传外层 env）。
            append("env PREFIX='").append(GUEST_PREFIX)
                .append("' HOME='").append(GUEST_HOME)
                .append("' TMPDIR='").append(GUEST_PREFIX).append("/tmp'")
                .append(" PATH='").append(GUEST_PREFIX).append("/bin'")
                .append(" TERM=xterm-256color LANG=en_US.UTF-8 SHELL='").append(shell).append("' ")
            GraphicsEnv.guestEnvInline(ctx, termux = true).let { if (it.isNotEmpty()) append(it).append(' ') }
            append("chroot \"\$R\" '").append(shell).append("' --login -i\n")
            // 退出即卸载（-l 惰性，忙时也不失败）。没走 unshare -m，靠这步清理，别泄漏挂载。
            // trap 已经覆盖了各条退出路径，这里再显式来一次（幂等），免得 trap 在某些 sh 上没生效。
            append("arix_umount\n")
        }
        // 整段作为 su 的单个 -c 参数：execve 直传给 su→sh -c，中途无外层 shell 再解析，无需转义脚本本身。
        return listOf(suPath(), "-c", script)
    }

    /** chroot 脚本里内联路径的安全字符集：只允许绝对路径常见字符，含引号/分号/空格即判非法。 */
    private val SAFE_SHELL = Regex("^[A-Za-z0-9/._-]+$")

    fun buildEnv(ctx: Context, interactive: Boolean): Map<String, String> {
        if (isSystemEnv(ctx, interactive)) return buildSystemEnv(ctx)
        // 只有「交互 + chroot」这条真跑 su：guest 环境在脚本里用 env 喂进去，这里只给 su 进程一个
        // 能找到 su/sh/mount/chroot/umount 的 PATH。非交互即便 backend=chroot 也跑 proot（见 buildLaunchArgv），故给 proot env。
        if (launchIsChroot(ctx, interactive))
            return linkedMapOf("PATH" to "/system/bin:/system/xbin:/sbin:/vendor/bin")
        val pd = prootDir(ctx).absolutePath
        if (activeDistro(ctx) != null) {
            // userns 快路：外层是系统 toybox 的 unshare/mount/chroot/env，不需要 proot loader/库，
            // 只需一个能找到它们的 PATH（容器内进程的环境已由 argv 里的 `env -i` 独立设定）。
            if (usernsSupported(ctx)) return linkedMapOf("PATH" to "/system/bin:/system/xbin")
            // 发行版 proot：guest 环境经 argv 的 `env -i` 传进去，这里只给 proot 自身运行需要的（loader/tmp/库路径）。
            return linkedMapOf(
                "PROOT_LOADER" to "$pd/loader",
                "PROOT_LOADER_32" to "$pd/loader32",
                "PROOT_TMP_DIR" to prootTmp(ctx).absolutePath,
                "LD_LIBRARY_PATH" to pd,
            )
        }
        return linkedMapOf(
            "PROOT_LOADER" to "$pd/loader",
            "PROOT_LOADER_32" to "$pd/loader32",
            "PROOT_TMP_DIR" to prootTmp(ctx).absolutePath,
            "LD_LIBRARY_PATH" to pd,      // proot 自身找 libtalloc/libandroid-shmem
            "PREFIX" to GUEST_PREFIX,
            "HOME" to GUEST_HOME,
            "SHELL" to loginShell(ctx),   // 原先没设 SHELL：很多提示符框架/工具靠它判当前 shell，缺了 oh-my-zsh 之类会认错
            "PATH" to "$GUEST_PREFIX/bin",
            "TMPDIR" to "$GUEST_PREFIX/tmp",
            "TERM" to "xterm-256color",
            "LANG" to "en_US.UTF-8",
        ).also {
            // Termux 这条没有 `env -i`，proot 直接把宿主环境透给 guest → DISPLAY 挂这儿即可
            it.putAll(GraphicsEnv.guestEnv(ctx, termux = true))
        }
    }
}
