package com.arix.terminal

import android.content.Context
import com.arix.terminal.gfx.GraphicsEnv
import com.arix.terminal.gfx.VncServer
import com.arix.terminal.gfx.X11Server

/**
 * 给 **AI** 看的环境简报。
 *
 * 起因：`linux_exec` 的工具描述是写死的，说的是「这里有个 Linux」，但没说**这一台此刻是哪个 Linux**——
 * 用户可能刚把环境从 Termux 切成了 Alpine（`apk` 不是 `apt`）、可能装了发行版但没装好、
 * 可能刚打开图形化（于是 `DISPLAY` 有值、GUI 程序真能跑）。AI 拿不到这些就只能靠猜，
 * 猜错的表现是「一上来敲 apt-get，容器里根本没有 apt」这类无谓的来回。
 *
 * 三条写作规矩（本仓既定）：
 *  - **英文**：这段是给模型看的，中文在同等信息量下更费 token。
 *  - **只给事实，不规定 AI 怎么答**：写「包管理器是 apk」，不写「你应该先告诉用户…」。
 *  - **只写这台机器此刻为真的东西**：所有内容运行时现算，不写通用教程；没开的功能一个字都不提。
 *
 * 长度是刻意控制的（几百 token）——它会被塞进上下文，写成手册就是每轮都在烧钱。
 */
object TerminalBrief {

    /**
     * 一份紧凑的英文简报。调用方（主 App 的 linux_exec）可以按需取，也可以只在会话第一次用终端时给一次。
     *
     * ⚠️ 这里描述的是 **AI 这条路**（非交互、`interactive=false`）看到的世界，
     * 与用户亲手在终端里敲字看到的**不完全一样**：系统终端和 chroot 后端只对交互终端生效，
     * AI 这条路一律留在容器里（安全红线，见 [TerminalEnv] 里 isSystemEnv / launchIsChroot 的注释）。
     * 所以下面写的执行后端、`su` 是否可用，都按 AI 那条路的真实情况写。
     */
    fun forAi(ctx: Context): String {
        val sb = StringBuilder()
        val envId = EnvRegistry.activeEnv(ctx)
        val distro = EnvRegistry.spec(ctx, envId)?.takeIf {
            envId != EnvRegistry.TERMUX && envId != EnvRegistry.SYSTEM && EnvRegistry.isDistroInstalled(ctx, envId)
        }

        sb.append("ARIX TERMINAL — live environment facts.\n")

        if (!TerminalEnv.isInstalled(ctx)) {
            sb.append("State: not installed yet. The first command you run installs it automatically (takes a while).\n")
            return sb.toString()
        }

        // ---- 跑的是哪个 Linux ----
        if (distro != null) {
            val backend = if (TerminalEnv.usernsSupported(ctx)) "rootless container (unshare user+mount+pid, then chroot)"
            else "proot (ptrace translation, slower)"
            sb.append("Distro: ").append(distro.label).append(" at ").append(distro.home)
                .append(", running as root inside a ").append(backend).append(".\n")
            sb.append("Package manager: ").append(pkgHint(distro.family)).append('\n')
        } else {
            // 系统终端对 AI 不开放 → 回落 Termux，这里就照实说回落后的那个
            if (envId == EnvRegistry.SYSTEM) {
                sb.append("Note: the user picked the Android system shell, but that path is not available to you; ")
                sb.append("your commands run in the Termux container instead.\n")
            }
            sb.append("Distro: Termux (bionic libc, prefix layout) in proot, HOME=").append(TerminalEnv.GUEST_HOME)
                .append(", PREFIX=").append(TerminalEnv.GUEST_PREFIX).append(".\n")
            sb.append("Package manager: pkg install -y <name> (apt underneath). ")
            sb.append("You run as a normal user, not root — that is required: Termux's apt refuses to run as root.\n")
        }

        // ---- 别去撞的墙 ----
        sb.append("No root: su and sudo are blocked on this path even on rooted devices. ")
        sb.append("No systemd/service manager — start daemons yourself. ")
        sb.append("Parts of /proc and /sys are faked or unreadable.\n")

        // ---- 和安卓交换文件 ----
        val sharedGuest = distro?.let { "${it.home}/shared" } ?: TerminalEnv.GUEST_SHARED
        sb.append("Shared folder: ").append(sharedGuest).append(" is the same storage as ")
            .append(TerminalEnv.sharedHostDir().absolutePath)
            .append(" on Android — put files there to hand them to the user or to other apps, and read files they left there.\n")

        // ---- 已装的其它环境（切换是用户的事，但知道有哪些能避免瞎装）----
        val installed = EnvRegistry.installedDistros(ctx)
        if (installed.isNotEmpty()) {
            sb.append("Other installed environments (the user switches them, you cannot): ")
                .append(installed.joinToString(", ") { EnvRegistry.labelOf(ctx, it) }).append(".\n")
        }

        // ---- 图形化：只在真开着的时候才提 ----
        sb.append(graphicsLine(ctx))

        // ---- 长任务 ----
        sb.append("Long jobs: a one-shot command is killed after its timeout; use the session actions ")
            .append("(start/input/read/kill) for builds, big installs and anything interactive.\n")

        return sb.toString()
    }

    /**
     * 图形化那一段。**关着就明说关着**，别让 AI 以为敲个 `xterm` 就有窗口 ——
     * 没有 `DISPLAY` 时 X 程序的失败信息（`cannot open display`）对 AI 很有误导性，
     * 它会去装一堆包试图"修好"，而实际上只是开关没开。
     */
    private fun graphicsLine(ctx: Context): String {
        if (!GraphicsEnv.enabled(ctx)) {
            // 只陈述事实，不写「你应该告诉用户…」：怎么回话是模型的事，这里只负责别让它误判。
            // 「怎么打开」不在这儿重复 —— 工具描述里已经写了 action=gfx，那份每轮都在上下文里。
            return "Graphics: off. DISPLAY is unset; GUI programs cannot run. " +
                "The switch lives outside the container, so no shell command changes this, " +
                "and installing more packages does not either.\n"
        }
        val display = ":${GraphicsEnv.displayNumber(ctx)}"
        val sb = StringBuilder("Graphics: on, DISPLAY=").append(display)
            .append(", virtual screen ").append(GraphicsEnv.geometryArg(ctx)).append(". ")
        when (GraphicsEnv.backend(ctx)) {
            GraphicsEnv.Backend.X11 -> {
                sb.append("Backend is an external X server app")
                sb.append(if (X11Server.isRunning()) " and it is running. " else " which is NOT running right now. ")
            }
            GraphicsEnv.Backend.VNC -> {
                sb.append("Backend is Xvnc inside this container")
                sb.append(if (VncServer.isRunning()) " and it is running. " else " which is NOT running right now. ")
            }
        }
        sb.append("X clients must be installed by you (xterm, openbox, xfce4 …); ")
            .append("run a GUI program in the background so your command returns, e.g. `xterm &`.\n")
        return sb.toString()
    }

    /**
     * 包管理器一句话。
     *
     * 这里**故意不复用** [DistroProvision] 里那份命令模板：那份是给「套餐批量装包」用的，
     * 带 update / 换源 / `--no-install-recommends` 一整套；给 AI 看的只要「装一个包敲什么」，
     * 塞进去反而是噪声。两处目的不同，不是重复。
     */
    private fun pkgHint(family: PkgFamily): String = when (family) {
        PkgFamily.DEBIAN -> "apt-get install -y <name> (run apt-get update first; set DEBIAN_FRONTEND=noninteractive)"
        PkgFamily.ALPINE -> "apk add --no-cache <name>"
        PkgFamily.ARCH -> "pacman -S --noconfirm --needed <name>"
        PkgFamily.FEDORA -> "dnf -y install <name>"
        PkgFamily.SUSE -> "zypper --non-interactive install <name>"
        PkgFamily.VOID -> "xbps-install -y <name>"
        PkgFamily.TERMUX -> "pkg install -y <name>"
        PkgFamily.UNKNOWN -> "unknown — check which package manager exists before installing anything"
    }
}
