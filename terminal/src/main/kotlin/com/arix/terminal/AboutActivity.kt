package com.arix.terminal

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arix.terminal.ui.ArixLinearIndeterminate
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.SettingsHint
import com.arix.terminal.ui.SettingsSection
import com.arix.terminal.ui.SettingsToggle
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.launch

/**
 * 「关于与更新」。
 *
 * 单开一页而不是塞进个性化页：更新是**用户会主动来找**的东西，藏在外观设置里等于没有。
 * 这里也顺带承担对外信息（开发者、联系方式、许可、社群）——装了 App 的人不会去看仓库 README。
 */
class AboutActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        setContent { AboutScreen() }
    }

    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

private const val DEVELOPER_EMAIL = "tomrz666@qq.com"
private const val QQ_GROUP = "1063208484"

@Composable
private fun AboutScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    val version = remember { OtaUpdater.currentVersion(ctx) }
    var checking by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<OtaUpdater.Release?>(null) }
    var downloading by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf(0f) }
    var auto by remember { mutableStateOf(OtaUpdater.autoCheckEnabled(ctx)) }
    var pre by remember { mutableStateOf(OtaUpdater.acceptPrerelease(ctx)) }

    fun runCheck(silent: Boolean) {
        if (checking || downloading) return
        checking = true
        status = ""
        scope.launch {
            when (val r = OtaUpdater.check(ctx, silent, System.currentTimeMillis())) {
                is OtaUpdater.CheckResult.Available -> { found = r.release; status = "" }
                OtaUpdater.CheckResult.UpToDate -> if (!silent) status = "已经是最新版了"
                is OtaUpdater.CheckResult.Failed -> if (!silent) status = r.reason
            }
            checking = false
        }
    }

    // 进页面时按节流自动查一次（一天一次），用户手动点则不受限制。
    // 顺手把通知撤掉——人已经在这一页了，通知栏再挂着那条就是重复打扰。
    LaunchedEffect(Unit) {
        OtaUpdater.cancelNotification(ctx)
        if (OtaUpdater.dueForAutoCheck(ctx, System.currentTimeMillis())) runCheck(silent = true)
    }

    ArixTerminalTheme {
      TerminalNavDrawer(TermDest.ABOUT) { openDrawer ->
        PageWithBackground(page = "about") {
            val scheme = MaterialTheme.colorScheme
            val hasBg = remember { PageBackgroundPrefs.has(ctx, "about") }
            Column(
                Modifier.fillMaxSize().arixSafeTop().arixSafeSides()
                    .verticalScroll(rememberScrollState()).then(Modifier.arixSafeBottom()),
            ) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "菜单") }
                }
                Text(
                    "关于与更新",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                )

                Column(Modifier.padding(horizontal = 12.dp)) {

                    SettingsSection("应用", icon = Icons.Filled.Info, translucent = hasBg) {
                        SettingsHint("Arix 终端 · 版本 $version")
                        SettingsHint("安卓上的完整 Linux 终端，不用 root。")
                    }

                    // ---- 更新 ----
                    SettingsSection("更新", icon = Icons.Filled.SystemUpdate, translucent = hasBg) {
                        if (downloading) {
                            SettingsHint(if (progress < 0f) "正在下载 …" else "正在下载 ${(progress * 100).toInt()}%")
                            ArixLinearIndeterminate(Modifier.fillMaxWidth().padding(vertical = 6.dp))
                        } else {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { runCheck(silent = false) }, enabled = !checking) {
                                    Text(if (checking) "检查中 …" else "检查更新")
                                }
                                OutlinedButton(onClick = { OtaUpdater.openReleasesPage(ctx) }) { Text("发布页") }
                            }
                            if (checking) ArixLinearIndeterminate(Modifier.fillMaxWidth().padding(top = 8.dp))
                        }
                        if (status.isNotBlank()) SettingsHint(status)

                        SettingsToggle(
                            icon = null,
                            title = "自动检查",
                            subtitle = "进这一页时最多一天查一次，只看不装",
                            checked = auto,
                            onCheckedChange = { OtaUpdater.setAutoCheck(ctx, it); auto = it },
                        )
                        SettingsToggle(
                            icon = null,
                            title = "接收先行版",
                            subtitle = "先行版会更早拿到新功能，但没验充分。关掉就只收正式版。",
                            checked = pre,
                            onCheckedChange = { OtaUpdater.setAcceptPrerelease(ctx, it); pre = it },
                        )
                        SettingsHint("更新包来自 GitHub Releases，安装前会校验签名与当前应用一致，对不上直接丢弃。")
                    }

                    // ---- 开发者 / 社群 ----
                    SettingsSection("开发者", icon = Icons.Filled.Person, translucent = hasBg) {
                        SettingsHint("XTOM")
                        Text(
                            DEVELOPER_EMAIL,
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.primary,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp).clickable {
                                runCatching {
                                    ctx.startActivity(
                                        Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:$DEVELOPER_EMAIL"))
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                            },
                        )
                        SettingsHint("第一次做项目，不足之处欢迎直接指出。")
                    }

                    SettingsSection("社群", icon = Icons.Filled.Group, translucent = hasBg) {
                        SettingsHint("QQ 群 $QQ_GROUP")
                        SettingsHint("Telegram @onyxui_project")
                    }

                    SettingsSection("开源许可", translucent = hasBg) {
                        SettingsHint("本应用采用 GNU AGPL-3.0-only。终端视图与模拟器来自 Termux（Apache-2.0），改动已在 NOTICE 里逐条声明；proot 以独立可执行文件随包分发（GPL-2.0-or-later，未修改）。")
                        SettingsHint("容器里 apt/pkg 装的一切不随本应用分发，版权归各自上游。")
                    }
                }
                Spacer(Modifier.height(24.dp))
            }
        }
      }
    }

    // ---- 发现新版的弹窗 ----
    found?.let { rel ->
        AlertDialog(
            onDismissRequest = { found = null },
            title = { Text("发现新版本 ${rel.version}" + if (rel.prerelease) "（先行版）" else "") },
            text = {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHighest, shape = RoundedCornerShape(12.dp)) {
                    Text(
                        rel.notes.ifBlank { rel.title }.take(1500),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState()).padding(10.dp),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val r = rel
                    found = null
                    if (!OtaUpdater.canRequestInstall(ctx)) {
                        status = "需要先允许本应用安装未知来源的应用"
                        OtaUpdater.openInstallPermission(ctx)
                        return@TextButton
                    }
                    downloading = true; progress = 0f
                    scope.launch {
                        val err = OtaUpdater.downloadAndInstall(ctx, r) { p -> progress = p }
                        downloading = false
                        status = err ?: "已交给系统安装器"
                    }
                }) { Text("下载并安装") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { OtaUpdater.skipVersion(ctx, rel.version); found = null }) { Text("跳过此版本") }
                    Spacer(Modifier.width(4.dp))
                    TextButton(onClick = { found = null }) { Text("以后再说") }
                }
            },
        )
    }
}
