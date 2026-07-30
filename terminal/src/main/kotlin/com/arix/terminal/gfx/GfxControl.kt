package com.arix.terminal.gfx

import android.content.Context
import android.content.Intent

/**
 * 把图形化的**开关与启停**交给 AI。
 *
 * 为什么需要这么一层：AI 只能在容器里敲命令，而图形化那三样东西全在**宿主侧** ——
 * 总开关是 SharedPreferences、X server 是我们 fork 的 `app_process` 子进程、Xvnc 是宿主托管的
 * `Process`。AI 在容器里怎么敲都碰不到它们。于是它只能停在「装好了 xterm，但一跑就
 * `cannot open display`」这一步，然后开始装更多的包试图修好一个根本不在容器里的问题。
 *
 * 这里给的是**最小一组动作**（on/off/start/stop/view/status），刻意不给：改分辨率、改后端、
 * 改降级 flag、装 X server App。那些要么是用户的审美选择，要么需要用户在系统层面点同意，
 * AI 替他决定没有意义。
 *
 * ## 权限
 * 这条路走 AIDL，服务本身由签名级权限 `BIND_TERMINAL` 保护（只有主 App 能绑）；
 * 主 App 那侧每个动作都过工具审批（默认询问），所以「AI 悄悄把图形打开」不会发生。
 *
 * ## 一个不需要重开会话的差别
 * 用户的交互终端是**一条长命的 shell**，改了 `DISPLAY` 要重开会话才生效（靠 sessionSignature）。
 * 但 AI 这条路每条命令都是**新起一个 proot**，环境是当场算的 —— 所以 [op] = `on` 之后，
 * **AI 的下一条命令就已经有 `DISPLAY` 了**，不用做任何额外的事。回复里要把这点说清楚，
 * 否则模型会画蛇添足地去 source 什么东西。
 */
object GfxControl {

    /**
     * 执行一个动作，返回给模型看的一句话（英文，与 [TerminalBrief] 同一套口径）。
     * 任何失败都返回**能照着做下一步**的原因，而不是 "failed"。
     */
    fun run(ctx: Context, op: String?): String = when (op?.trim()?.lowercase()) {
        "on" -> turnOn(ctx)
        "off" -> turnOff(ctx)
        "start" -> start(ctx)
        "stop" -> stop(ctx)
        "view" -> view(ctx)
        "status", null, "" -> status(ctx)
        else -> "Unknown graphics operation '$op'. Valid: on, off, start, stop, view, status."
    }

    private fun turnOn(ctx: Context): String {
        if (GraphicsEnv.enabled(ctx)) return "Graphics was already on. " + status(ctx)
        GraphicsEnv.setEnabled(ctx, true)
        return "Graphics turned on, DISPLAY=:${GraphicsEnv.displayNumber(ctx)}. " +
            "Your next command already has it — nothing to source or reload. " +
            "The X server itself is a separate step (start). " + status(ctx)
    }

    /**
     * 关：**同时把跑着的后端停掉**。只翻开关不停后端的话，会留下一个没人看得见、
     * 却还在占内存和进程数的 X server —— 而进程数正是 Android 12+ 幻影进程上限盯着的东西。
     */
    private fun turnOff(ctx: Context): String {
        val wasRunning = X11Server.isRunning() || VncServer.isRunning()
        X11Server.stop(ctx)
        VncServer.stop()
        GraphicsEnv.setEnabled(ctx, false)
        GfxService.refresh(ctx)
        return if (wasRunning) "Graphics turned off and the running server was stopped. DISPLAY is unset from now on."
        else "Graphics turned off. DISPLAY is unset from now on."
    }

    private fun start(ctx: Context): String {
        if (!GraphicsEnv.enabled(ctx))
            return "Graphics is off — turn it on first, otherwise the container has no DISPLAY and no X socket."
        val backend = GraphicsEnv.backend(ctx)
        val err = when (backend) {
            GraphicsEnv.Backend.X11 -> X11Server.start(ctx)
            GraphicsEnv.Backend.VNC -> VncServer.start(ctx)
        }
        GfxService.refresh(ctx)
        if (err != null) return "Could not start the ${backend.id} backend: $err"
        return when (backend) {
            GraphicsEnv.Backend.X11 ->
                "X server started on DISPLAY=:${GraphicsEnv.displayNumber(ctx)}. " +
                    "Run GUI programs in the background (e.g. `xterm &`) so your command returns. " +
                    "The user sees them in the external X server app."
            GraphicsEnv.Backend.VNC ->
                "Xvnc starting on DISPLAY=:${GraphicsEnv.displayNumber(ctx)} " +
                    "(RFB on 127.0.0.1:${GraphicsEnv.vncPort(ctx)}). It needs a second or two to listen. " +
                    "Run GUI programs in the background (e.g. `xterm &`). " +
                    "The user opens the desktop from the terminal app's graphics page, or you can open it for them (view)."
        }
    }

    private fun stop(ctx: Context): String {
        if (!X11Server.isRunning() && !VncServer.isRunning()) return "Nothing was running."
        X11Server.stop(ctx)
        VncServer.stop()
        GfxService.refresh(ctx)
        return "Stopped. Anything that was showing on that display is gone with it."
    }

    /**
     * 把桌面**推到用户眼前**。这会抢占屏幕，所以它是一个单独的动作，不塞进 start 里
     * —— AI 起个后台桌面是一回事，把用户正在看的界面顶掉是另一回事。
     */
    private fun view(ctx: Context): String {
        if (!GraphicsEnv.enabled(ctx)) return "Graphics is off, there is nothing to show."
        return when (GraphicsEnv.backend(ctx)) {
            GraphicsEnv.Backend.X11 ->
                X11Server.openViewer(ctx)?.let { "Could not open the X server app: $it" }
                    ?: "Opened the X server app on the user's screen."
            GraphicsEnv.Backend.VNC -> {
                if (!VncServer.isRunning()) return "Xvnc is not running — start it first."
                runCatching {
                    ctx.startActivity(
                        Intent(ctx, VncViewerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }.fold(
                    { "Opened the desktop on the user's screen." },
                    { "Could not open the viewer: ${it.message}" },
                )
            }
        }
    }

    /** 现状一句话。和 [TerminalBrief] 里那段同源，措辞刻意保持一致，免得模型以为是两回事。 */
    private fun status(ctx: Context): String {
        if (!GraphicsEnv.enabled(ctx)) return "Graphics: off, DISPLAY unset."
        val backend = GraphicsEnv.backend(ctx)
        val running = when (backend) {
            GraphicsEnv.Backend.X11 -> X11Server.isRunning()
            GraphicsEnv.Backend.VNC -> VncServer.isRunning()
        }
        val what = when (backend) {
            GraphicsEnv.Backend.X11 -> if (X11Server.installed(ctx) == null)
                "external X server app (NOT installed — only the user can install it)" else "external X server app"
            GraphicsEnv.Backend.VNC -> "Xvnc in this container"
        }
        return "Graphics: on, DISPLAY=:${GraphicsEnv.displayNumber(ctx)}, ${GraphicsEnv.geometryArg(ctx)}, " +
            "backend = $what, currently ${if (running) "running" else "stopped"}."
    }
}
