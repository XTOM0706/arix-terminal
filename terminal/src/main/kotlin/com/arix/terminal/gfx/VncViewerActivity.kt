package com.arix.terminal.gfx

import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.arix.terminal.gfx.rfb.Keysyms
import com.arix.terminal.gfx.rfb.RfbClient
import com.arix.terminal.ui.ArixSpinner
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.delay

/**
 * 内置 VNC 查看器 —— 连的是**本机回环**上、跑在我们自己容器里的那个 Xvnc。
 *
 * 为什么自己做而不是丢给第三方 VNC App：
 *  - 能嵌进 APK 的客户端全是 GPL（AVNC/bVNC/libvncclient），链进来整包传染；
 *  - 手表上根本找不到任何一个 VNC 客户端，"发个 vnc:// deep link 让别人处理"在小屏设备上等于没做。
 * 所以协议层是自写的（见 [RfbClient]），这里只管界面与输入。
 *
 * 屏幕常亮：远程桌面看着看着熄屏、回来还要重连，体验很差；只在本页加 KEEP_SCREEN_ON。
 */
class VncViewerActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { ArixTerminalTheme { VncViewerScreen(onExit = { finish() }) } }
    }

    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

/** 连接状态机：三态足够，别把重试次数也塞进 UI。 */
private enum class ConnState { CONNECTING, CONNECTED, FAILED }

@Composable
private fun VncViewerScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val canvas = remember { VncCanvasView(ctx) }

    var state by remember { mutableStateOf(ConnState.CONNECTING) }
    var message by remember { mutableStateOf("") }
    var attempt by remember { mutableStateOf(0) }
    var showKeys by remember { mutableStateOf(false) }
    var trackpad by remember { mutableStateOf(false) }
    var latched by remember { mutableStateOf(emptySet<Int>()) }

    DisposableEffect(canvas) {
        canvas.onLatchChanged = { latched = it }
        onDispose { canvas.onLatchChanged = null }
    }

    // 连接：Xvnc 刚起来那一两秒端口还没监听，所以失败要自动重试几次再判死。
    DisposableEffect(attempt) {
        val port = GraphicsEnv.vncPort(ctx)
        val client = RfbClient(
            host = "127.0.0.1",
            port = port,
            password = VncServer.password(ctx),
            listener = object : RfbClient.Listener {
                override fun onDesktopSize(width: Int, height: Int) {
                    canvas.onDesktopSize(width, height)
                    canvas.post { state = ConnState.CONNECTED; message = "" }
                }

                override fun onFrame(
                    pixels: IntArray, width: Int, height: Int,
                    dirtyLeft: Int, dirtyTop: Int, dirtyRight: Int, dirtyBottom: Int,
                ) = canvas.onFrame(pixels, width, height, dirtyLeft, dirtyTop, dirtyRight, dirtyBottom)

                override fun onDesktopName(name: String) = canvas.onDesktopName(name)

                override fun onError(m: String) {
                    canvas.post { state = ConnState.FAILED; message = m }
                }

                override fun onClosed() {
                    canvas.post { if (state == ConnState.CONNECTED) { state = ConnState.FAILED; message = "连接已断开" } }
                }
            },
        )
        canvas.attach(client)
        client.start()
        onDispose {
            canvas.detach()
            client.close()
        }
    }

    // 前 6 次失败自动重连（约 6 秒），够 Xvnc 起来了；再失败就把按钮交给用户，别无限重试耗电。
    LaunchedEffect(state, attempt) {
        if (state == ConnState.FAILED && attempt < 6) {
            delay(1000)
            state = ConnState.CONNECTING
            attempt++
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { canvas },
            modifier = Modifier.fillMaxSize(),
            update = { it.pointerMode = if (trackpad) VncCanvasView.PointerMode.TRACKPAD else VncCanvasView.PointerMode.DIRECT },
        )

        if (state != ConnState.CONNECTED) {
            Box(Modifier.fillMaxSize().background(Color(0xCC000000)), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (state == ConnState.CONNECTING) {
                        // 自家帧驱动的转圈：系统动画缩放=0（手表/省电）时 M3 那个是静止的
                        ArixSpinner(size = 28.dp)
                        Spacer(Modifier.height(12.dp))
                        Text("正在连接 127.0.0.1:${GraphicsEnv.vncPort(ctx)}", color = Color.White)
                    } else {
                        Text(message.ifBlank { "连不上 Xvnc" }, color = Color.White)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "确认「图形界面」页里 Xvnc 已启动",
                            color = Color.White.copy(alpha = 0.7f),
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Spacer(Modifier.height(12.dp))
                        Row {
                            AssistChip(
                                onClick = { state = ConnState.CONNECTING; attempt++ },
                                label = { Text("重试") },
                                leadingIcon = { Icon(Icons.Filled.Refresh, null) },
                            )
                            Spacer(Modifier.width(8.dp))
                            AssistChip(onClick = onExit, label = { Text("退出") })
                        }
                    }
                }
            }
        }

        // 顶部一排小按钮：半透明浮在画面上，不占版面（远端桌面本来就不够大）
        Surface(
            color = Color(0x99000000),
            shape = RoundedCornerShape(bottomStart = 14.dp, bottomEnd = 14.dp),
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onExit) { Icon(Icons.Filled.Close, "退出", tint = Color.White) }
                IconButton(onClick = { trackpad = !trackpad }) {
                    Icon(
                        if (trackpad) Icons.Filled.Mouse else Icons.Filled.TouchApp,
                        if (trackpad) "触控板模式" else "直接触摸模式",
                        tint = if (trackpad) MaterialTheme.colorScheme.primary else Color.White,
                    )
                }
                IconButton(onClick = { canvas.fitToScreen() }) { Icon(Icons.Filled.FitScreen, "贴合屏幕", tint = Color.White) }
                IconButton(onClick = { showKeys = !showKeys; toggleIme(ctx, canvas, showKeys) }) {
                    Icon(Icons.Filled.Keyboard, "键盘", tint = if (showKeys) MaterialTheme.colorScheme.primary else Color.White)
                }
            }
        }

        // 扩展键条：软键盘给不了 Esc/Ctrl/方向键，而这些恰恰是 Linux 桌面上最常用的
        if (showKeys) {
            Row(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color(0xB3000000))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                KeyChip("Esc") { canvas.tapKey(Keysyms.ESCAPE) }
                KeyChip("Tab") { canvas.tapKey(Keysyms.TAB) }
                LatchChip("Ctrl", Keysyms.CONTROL_L in latched) { canvas.toggleLatch(Keysyms.CONTROL_L) }
                LatchChip("Alt", Keysyms.ALT_L in latched) { canvas.toggleLatch(Keysyms.ALT_L) }
                LatchChip("Shift", Keysyms.SHIFT_L in latched) { canvas.toggleLatch(Keysyms.SHIFT_L) }
                LatchChip("Super", Keysyms.SUPER_L in latched) { canvas.toggleLatch(Keysyms.SUPER_L) }
                KeyChip("←") { canvas.tapKey(Keysyms.LEFT) }
                KeyChip("↓") { canvas.tapKey(Keysyms.DOWN) }
                KeyChip("↑") { canvas.tapKey(Keysyms.UP) }
                KeyChip("→") { canvas.tapKey(Keysyms.RIGHT) }
                KeyChip("PgUp") { canvas.tapKey(Keysyms.PAGE_UP) }
                KeyChip("PgDn") { canvas.tapKey(Keysyms.PAGE_DOWN) }
                KeyChip("滚上") { canvas.scroll(true) }
                KeyChip("滚下") { canvas.scroll(false) }
            }
        }
    }
}

@Composable
private fun KeyChip(label: String, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        colors = AssistChipDefaults.assistChipColors(labelColor = Color.White),
    )
}

@Composable
private fun LatchChip(label: String, on: Boolean, onClick: () -> Unit) {
    AssistChip(
        onClick = onClick,
        label = { Text(label, style = MaterialTheme.typography.labelMedium) },
        colors = AssistChipDefaults.assistChipColors(
            containerColor = if (on) MaterialTheme.colorScheme.primaryContainer else Color.Transparent,
            labelColor = if (on) MaterialTheme.colorScheme.onPrimaryContainer else Color.White,
        ),
    )
}

/** 软键盘开关。画布必须先拿到焦点，否则 IME 不知道该把字给谁。 */
private fun toggleIme(ctx: Context, view: VncCanvasView, show: Boolean) {
    val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
    if (show) {
        view.requestFocus()
        imm.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    } else {
        imm.hideSoftInputFromWindow(view.windowToken, 0)
    }
}
