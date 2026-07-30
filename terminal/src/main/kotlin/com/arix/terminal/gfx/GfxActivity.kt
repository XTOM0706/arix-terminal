package com.arix.terminal.gfx

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.DesktopMac
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arix.terminal.TermDest
import com.arix.terminal.TerminalNavDrawer
import com.arix.terminal.ui.ArixLinearIndeterminate
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.SettingsHint
import com.arix.terminal.ui.SettingsSection
import com.arix.terminal.ui.SettingsSelectRow
import com.arix.terminal.ui.SettingsToggle
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 「图形界面」控制页 —— 把两条图形化路线摊在同一页上，而不是让用户去背命令。
 *
 * 两条路的分工（不是二选一，装哪条用哪条）：
 *  - **X11**：X server 是外部 App（GPLv3，不能进我们的包），出图链路最短，容器里只需装 X 客户端，
 *    rootfs 增量最小 —— 小内存/小存储设备上唯一有戏的一条。
 *  - **VNC**：X server 就在容器里（Xvnc），不依赖任何外部 App，代价是要装 200MB 起步的依赖闭包
 *    （🔶 按包索引推算，未实测），并且多一层 RFB 编解码。查看器是我们自写的，见 [VncViewerActivity]。
 *
 * 页面上所有耗时动作都走 lifecycleScope + 实时输出面板，跟包管理页一个套路。
 */
class GfxActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        setContent { GfxScreen() }
    }

    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

/** 常用分辨率。小屏优先排前面 —— 手表上跑 1024×768 等于什么都看不见。 */
private val GEOMETRY_PRESETS = listOf(
    480 to 480, 600 to 600, 720 to 720, 800 to 600, 1024 to 768, 1280 to 720,
)

private const val CONSOLE_VISIBLE_CHARS = 6000

@Composable
private fun GfxScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var enabled by remember { mutableStateOf(GraphicsEnv.enabled(ctx)) }
    var backend by remember { mutableStateOf(GraphicsEnv.backend(ctx)) }
    var w by remember { mutableStateOf(GraphicsEnv.width(ctx)) }
    var h by remember { mutableStateOf(GraphicsEnv.height(ctx)) }
    var desktop by remember { mutableStateOf(VncServer.desktop(ctx)) }
    var x11Flags by remember { mutableStateOf(X11Server.flags(ctx)) }

    var vncInstalled by remember { mutableStateOf<Boolean?>(null) }
    // busy 拆成「标志 + Job」两份：只留 Job 的话，协程可能在 `busy = launch{}` 赋值前就跑完并置空，
    // 结果被随后的赋值覆盖成"永远在忙"。标志在 launch 之前置位就没这个竞态。
    var busy by remember { mutableStateOf(false) }
    var busyJob by remember { mutableStateOf<Job?>(null) }
    var console by remember { mutableStateOf("") }
    var note by remember { mutableStateOf("") }

    // 状态是外部进程的，Compose 看不见它变化 → 轻量轮询（1 秒一次，只在本页可见时跑）
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        while (true) { delay(1000); tick++ }
    }
    val x11Status = remember(tick) { X11Server.statusText(ctx) }
    val vncStatus = remember(tick) { VncServer.statusText(ctx) }
    val x11SocketUp = remember(tick) { GraphicsEnv.socketExists(ctx, GraphicsEnv.displayNumber(ctx, GraphicsEnv.Backend.X11)) }

    LaunchedEffect(Unit) {
        vncInstalled = runCatching { VncServer.isInstalled(ctx) }.getOrDefault(false)
    }

    fun runTask(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        busyJob = scope.launch {
            try { block() } finally { busy = false; busyJob = null }
        }
    }

    ArixTerminalTheme {
      TerminalNavDrawer(TermDest.GFX) { openDrawer ->
        PageWithBackground(page = "gfx") {
            val scheme = MaterialTheme.colorScheme
            val hasBg = remember { PageBackgroundPrefs.has(ctx, "gfx") }
            Column(
                Modifier
                    .fillMaxSize()
                    .arixSafeTop()
                    .arixSafeSides()
                    .verticalScroll(rememberScrollState())
                    .then(Modifier.arixSafeBottom()),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "菜单") }
                }
                Text(
                    "图形界面",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                )

                Column(Modifier.padding(horizontal = 12.dp)) {

                    // ---- 总开关 ----
                    SettingsSection("图形支持", icon = Icons.Filled.DesktopWindows, translucent = hasBg) {
                        SettingsToggle(
                            icon = null,
                            title = "启用",
                            subtitle = "给容器接上 X socket 与 /dev/shm，并设好 DISPLAY。关着时终端与之前完全一致。",
                            checked = enabled,
                            onCheckedChange = {
                                GraphicsEnv.setEnabled(ctx, it); enabled = it
                            },
                        )
                        SettingsHint("改完回到终端页会自动重开会话，DISPLAY 才会进到 shell 里。")
                    }

                    if (enabled) {
                        // ---- 后端 ----
                        SettingsSection("显示方式", icon = Icons.Filled.DesktopMac, translucent = hasBg) {
                            SettingsSelectRow(
                                GraphicsEnv.Backend.X11.label,
                                selected = backend == GraphicsEnv.Backend.X11,
                                subtitle = "出图最快、容器里只装 X 客户端；X server 是另装的 App（它是 GPLv3，不能内置）",
                                onClick = { GraphicsEnv.setBackend(ctx, GraphicsEnv.Backend.X11); backend = GraphicsEnv.Backend.X11 },
                            )
                            SettingsSelectRow(
                                GraphicsEnv.Backend.VNC.label,
                                selected = backend == GraphicsEnv.Backend.VNC,
                                subtitle = "不依赖外部 App，查看器内置；代价是容器里要装一大坨依赖",
                                onClick = { GraphicsEnv.setBackend(ctx, GraphicsEnv.Backend.VNC); backend = GraphicsEnv.Backend.VNC },
                            )
                            SettingsHint("DISPLAY 指向当前选中的这条：${'$'}DISPLAY = :${GraphicsEnv.displayNumber(ctx)}")
                        }

                        // ---- 分辨率 ----
                        SettingsSection("虚拟屏", icon = Icons.Filled.AspectRatio, translucent = hasBg) {
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                GEOMETRY_PRESETS.forEach { (pw, ph) ->
                                    val sel = pw == w && ph == h
                                    if (sel) {
                                        Button(onClick = {}) { Text("${pw}×${ph}") }
                                    } else {
                                        OutlinedButton(onClick = {
                                            GraphicsEnv.setGeometry(ctx, pw, ph); w = pw; h = ph
                                        }) { Text("${pw}×${ph}") }
                                    }
                                }
                            }
                            SettingsHint(
                                "圆屏上 X 的几何是矩形、四角看不见 —— 正确姿势是服务端就跑小分辨率 + 无边框全屏单窗口，" +
                                    "而不是指望客户端缩放。分辨率对 X11 后端只影响窗口初始大小，对 VNC 是 Xvnc 的屏幕尺寸。",
                            )
                        }

                        when (backend) {
                            GraphicsEnv.Backend.X11 -> X11Section(
                                hasBg = hasBg,
                                status = x11Status,
                                socketUp = x11SocketUp,
                                flags = x11Flags,
                                onFlag = { f, on -> X11Server.setFlag(ctx, f, on); x11Flags = X11Server.flags(ctx) },
                                onStart = {
                                    note = X11Server.start(ctx) ?: ""
                                    GfxService.refresh(ctx)
                                    if (note.isEmpty()) X11Server.openViewer(ctx)?.let { note = it }
                                },
                                onStop = { X11Server.stop(ctx); GfxService.refresh(ctx) },
                                onViewer = { X11Server.openViewer(ctx)?.let { note = it } },
                                onDownload = { X11Server.openDownloadPage(ctx) },
                                installed = X11Server.installed(ctx) != null,
                            )

                            GraphicsEnv.Backend.VNC -> VncSection(
                                hasBg = hasBg,
                                status = vncStatus,
                                installed = vncInstalled,
                                desktop = desktop,
                                onDesktop = { VncServer.setDesktop(ctx, it); desktop = it },
                                busy = busy,
                                onInstall = {
                                    console = ""
                                    runTask {
                                        val ok = VncServer.install(ctx) { chunk -> console = (console + chunk).takeLast(CONSOLE_VISIBLE_CHARS) }
                                        vncInstalled = ok || runCatching { VncServer.isInstalled(ctx) }.getOrDefault(false)
                                        note = if (ok) "" else "安装没成功，看下面的输出"
                                    }
                                },
                                onStart = {
                                    note = VncServer.start(ctx) ?: ""
                                    GfxService.refresh(ctx)
                                },
                                onStop = { VncServer.stop(); GfxService.refresh(ctx) },
                                onOpenViewer = {
                                    ctx.startActivity(Intent(ctx, VncViewerActivity::class.java))
                                },
                                onOpenExternal = {
                                    val uri = Uri.parse("vnc://127.0.0.1:${GraphicsEnv.vncPort(ctx)}")
                                    runCatching {
                                        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                                    }.onFailure { note = "没有能处理 vnc:// 的 App（内置查看器不受影响）" }
                                },
                                password = VncServer.password(ctx),
                                port = GraphicsEnv.vncPort(ctx),
                            )
                        }

                        // ---- 怎么用 ----
                        SettingsSection("在终端里怎么用", icon = Icons.AutoMirrored.Filled.Article, translucent = hasBg) {
                            SettingsHint(
                                "会话里 DISPLAY 已经设好，直接敲图形程序名即可，比如：\n" +
                                    "  xterm &\n" +
                                    "  xfce4-session &\n" +
                                    "客户端要自己装：Termux 环境先 `pkg install x11-repo`，再 `pkg search xterm` " +
                                    "按搜到的包名装（Termux 的 X 包命名和发行版不一致，别照抄）；" +
                                    "发行版直接用它自己的包名（xterm / openbox / xfce4）。",
                            )
                            SettingsHint(
                                "OCI 发行版（Debian/Ubuntu…）用不了 Termux 的 x11-repo —— 前缀和 libc 都不一样，" +
                                    "装发行版自己的包。",
                            )
                        }

                        // ---- 输出 ----
                        val logText = remember(tick, console) {
                            if (console.isNotEmpty()) console
                            else when (backend) {
                                GraphicsEnv.Backend.X11 -> X11Server.log()
                                GraphicsEnv.Backend.VNC -> VncServer.log()
                            }.takeLast(CONSOLE_VISIBLE_CHARS)
                        }
                        if (logText.isNotBlank() || busy) {
                            SettingsSection("输出", icon = Icons.AutoMirrored.Filled.Article, translucent = hasBg) {
                                // 用自家帧驱动的进度条：系统动画缩放=0（手表/省电模式）时，
                                // M3 那个 infiniteRepeatable 的会是一条死线。
                                if (busy) ArixLinearIndeterminate(Modifier.fillMaxWidth().padding(vertical = 4.dp))
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = scheme.surfaceContainerHighest,
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp),
                                ) {
                                    Text(
                                        logText.ifBlank { "（暂无输出）" },
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Monospace,
                                        color = scheme.onSurfaceVariant,
                                        modifier = Modifier.verticalScroll(rememberScrollState()).padding(8.dp),
                                    )
                                }
                                Row(Modifier.padding(top = 6.dp)) {
                                    OutlinedButton(onClick = {
                                        console = ""; X11Server.clearLog(); VncServer.clearLog()
                                    }) { Text("清空") }
                                    Spacer(Modifier.width(8.dp))
                                    if (busy) OutlinedButton(onClick = { busyJob?.cancel() }) { Text("取消") }
                                }
                            }
                        }

                        if (note.isNotBlank()) SettingsHint(note, error = true)

                        SettingsSection("风险与已知限制", translucent = hasBg) {
                            SettingsHint(
                                "· Android 12+ 的「幻影进程」上限会杀掉子进程数量过多的进程树，图形会话（尤其 VNC，" +
                                    "Xvnc + 窗口管理器 + 应用一串）最容易撞上。撞上的表现是画面突然断开。\n" +
                                    "· 音频、GPU 加速（virgl/Turnip）这一期没做。\n" +
                                    "· 这一整套还没有在真机上验证过。",
                            )
                        }
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
      }
    }
}

@Composable
private fun X11Section(
    hasBg: Boolean,
    status: String,
    socketUp: Boolean,
    installed: Boolean,
    flags: Set<String>,
    onFlag: (String, Boolean) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onViewer: () -> Unit,
    onDownload: () -> Unit,
) {
    SettingsSection("X11", icon = Icons.Filled.DesktopWindows, translucent = hasBg) {
        SettingsHint(status + if (socketUp) "，socket 已就绪" else "")
        if (!installed) {
            SettingsHint(
                "X server 受 GPLv3 约束：把它编进我们的 APK 会让整个 App 变成 GPLv3 派生作品，" +
                    "所以只能作为**另一个 App** 安装。装好后本页会自动认出来。",
            )
            Row(Modifier.padding(top = 6.dp)) {
                Button(onClick = onDownload) {
                    Icon(Icons.Filled.Download, null); Spacer(Modifier.width(6.dp)); Text("去下载 X server")
                }
            }
        } else {
            Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onStart) {
                    Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(4.dp)); Text("启动")
                }
                OutlinedButton(onClick = onStop) {
                    Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(4.dp)); Text("停止")
                }
                OutlinedButton(onClick = onViewer) {
                    Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Spacer(Modifier.width(4.dp)); Text("显示端")
                }
            }
            SettingsHint("X server 跑在我们自己的 uid 下（app_process 启动），socket 才写得进 App 私有目录。")
        }
    }

    if (installed) {
        SettingsSection("出图降级选项", translucent = hasBg) {
            SettingsHint("黑屏/花屏/颜色不对时，一条条试。改完要重启 X server。")
            X11Server.FALLBACK_FLAGS.forEach { (flag, desc) ->
                SettingsToggle(
                    icon = null,
                    title = flag,
                    subtitle = desc,
                    checked = flag in flags,
                    onCheckedChange = { onFlag(flag, it) },
                )
            }
        }
    }
}

@Composable
private fun VncSection(
    hasBg: Boolean,
    status: String,
    installed: Boolean?,
    desktop: VncServer.Desktop,
    onDesktop: (VncServer.Desktop) -> Unit,
    busy: Boolean,
    onInstall: () -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onOpenViewer: () -> Unit,
    onOpenExternal: () -> Unit,
    password: String,
    port: Int,
) {
    SettingsSection("桌面", icon = Icons.Filled.DesktopMac, translucent = hasBg) {
        VncServer.Desktop.entries.forEach { d ->
            SettingsSelectRow(
                d.label,
                selected = d == desktop,
                subtitle = d.desc,
                onClick = { onDesktop(d) },
            )
        }
    }

    SettingsSection("Xvnc", icon = Icons.Filled.DesktopWindows, translucent = hasBg) {
        SettingsHint(status)
        when (installed) {
            null -> SettingsHint("正在检查容器里装没装 Xvnc …")
            false -> {
                SettingsHint("容器里还没有 Xvnc。装它会连带装进来一大堆依赖（🔶 按包索引推算，未实测：Debian 上 200MB 起）。")
                Button(onClick = onInstall, enabled = !busy, modifier = Modifier.padding(top = 6.dp)) {
                    Icon(Icons.Filled.Download, null); Spacer(Modifier.width(6.dp)); Text("安装 Xvnc 与桌面")
                }
            }
            true -> {
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onStart) {
                        Icon(Icons.Filled.PlayArrow, null); Spacer(Modifier.width(4.dp)); Text("启动")
                    }
                    OutlinedButton(onClick = onStop) {
                        Icon(Icons.Filled.Stop, null); Spacer(Modifier.width(4.dp)); Text("停止")
                    }
                }
                Row(Modifier.padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onOpenViewer) {
                        Icon(Icons.Filled.Visibility, null); Spacer(Modifier.width(4.dp)); Text("打开桌面")
                    }
                    OutlinedButton(onClick = onOpenExternal) {
                        Icon(Icons.AutoMirrored.Filled.OpenInNew, null); Spacer(Modifier.width(4.dp)); Text("用别的客户端")
                    }
                }
                OutlinedButton(onClick = onInstall, enabled = !busy, modifier = Modifier.padding(top = 6.dp)) {
                    Text("按当前桌面配方补装缺的包")
                }
            }
        }
        SettingsHint(
            "监听 127.0.0.1:$port，只收本机连接。密码是自动生成的（内置查看器会自动带上）：$password\n" +
                "同一台机器上别的 App 也能连回环，所以密码不能省。",
        )
    }
}
