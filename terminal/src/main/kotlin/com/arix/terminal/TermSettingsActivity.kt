package com.arix.terminal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FontDownload
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.ImportExport
import androidx.compose.material.icons.filled.KeyboardAlt
import androidx.compose.material.icons.filled.Palette
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arix.terminal.ui.NoShape
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.SettingsHint
import com.arix.terminal.ui.SettingsSection
import com.arix.terminal.ui.SettingsSelectRow
import com.arix.terminal.ui.SettingsToggle
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.glassSurface
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.arixRoundFit
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「个性化」页 —— **终端长什么样、用起来什么手感**。归类原则（2026-07-25 重排）：
 *
 *  - **看起来**：配色方案 → 字体 → 提示符美化 → 光标 → 背景
 *  - **用起来**：Shell → 输入法 → 快捷命令
 *
 * 「跑什么、跑在哪」那一类（当前环境 / 运行后端 / 软件源 / 发行版 / 套餐 / 备份）**全部归到
 * 「运行环境」页**（[EnvActivity]）——原先「运行后端」混在这一页里，与本页主题不搭，已搬走。
 *
 * 生效时机：
 *  - 配色/字体：写进 `~/.termux/`，返回 [TermActivity] 时 onResume→refreshStyle **自动重读**，无需重开。
 *  - 光标/输入法：也是回到终端页即生效（onResume 重灌配置）。
 *  - Shell / 提示符美化：要**新会话**才切——现在回终端页会自动重开会话（环境指纹比对），不用手动重开。
 *  - 背景：只作用于本 App 的 Compose 页面；活的终端字符矩阵是 vendor 不透明渲染，
 *    没法在其后透出壁纸，所以终端本身的"背景"= 配色方案里的底色。
 */
class TermSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        setContent { TermSettingsScreen() }
    }

    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

/** 从预设 colors.properties 文本里抠一个键的 #hex，供小色块预览。 */
private fun hexOf(content: String, key: String): Color? {
    val m = Regex("(?m)^\\s*${Regex.escape(key)}\\s*=\\s*#([0-9a-fA-F]{6})\\s*$").find(content) ?: return null
    return try { Color(("ff" + m.groupValues[1]).toLong(16)) } catch (_: Exception) { null }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TermSettingsScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var bgVersion by remember { mutableIntStateOf(0) }
    var shellSel by remember { mutableStateOf(TerminalEnv.selectedShell(ctx)) }
    val shells = remember { TerminalEnv.detectShells(ctx) }
    var presetId by remember { mutableStateOf(TermuxStyle.selectedPresetId(ctx)) }
    var hasFont by remember { mutableStateOf(TermuxStyle.hasFont(ctx)) }
    var bgMenu by remember { mutableStateOf(false) }
    // 美化 / 光标 / 输入法 / 快捷命令
    var imeDelRepeat by remember { mutableStateOf(TermInputPrefs.deleteRepeat(ctx)) }
    val activeEnv = remember { EnvRegistry.activeEnv(ctx) }
    // labelOf / familyOf 内部都要过一遍 EnvRegistry.all()（含自定义镜像的 JSON 解析）——
    // 当前环境在本页生命周期内不变，算一次记住即可，别每次重组重算（对齐主 App「派生集合记忆化」）。
    val activeEnvLabel = remember(activeEnv) { EnvRegistry.labelOf(ctx, activeEnv) }
    val activeFamily = remember(activeEnv) { TermBeautify.familyOf(ctx, activeEnv) }
    var promptStyle by remember { mutableStateOf(TermBeautify.selectedStyle(ctx)) }
    var greeting by remember { mutableStateOf(TermBeautify.greetingEnabled(ctx)) }
    var beautifyMsg by remember { mutableStateOf<String?>(null) }
    // 启动信息（fastfetch / 自定义 logo）
    var fetchMode by remember { mutableStateOf(FetchSetup.mode(ctx)) }
    var fetchArt by remember { mutableStateOf(FetchSetup.artMode(ctx)) }
    var fetchCols by remember { mutableFloatStateOf(FetchSetup.cols(ctx).toFloat()) }
    var hasFetchImage by remember { mutableStateOf(FetchSetup.hasImage(ctx)) }
    var hasFetchAscii by remember { mutableStateOf(FetchSetup.hasAscii(ctx)) }
    var fetchMsg by remember { mutableStateOf<String?>(null) }
    // 源里有没有 fastfetch / 怎么装：都要读容器里的 os-release，按环境算一次记住（别每次重组重读文件）
    val fetchWarn = remember(activeEnv) { FetchSetup.repoWarning(ctx, activeEnv) }
    val fetchInstallCmd = remember(activeEnv) { FetchSetup.installFastfetchCommand(ctx, activeEnv) }
    // 生成字符画 + 写好几个文件，全在 FetchSetup.apply 内部的 IO 线程做，这里只接结果
    // 导出与导入
    var xferWithEnvs by remember { mutableStateOf(false) }
    var xferBusy by remember { mutableStateOf(false) }
    var xferProgress by remember { mutableFloatStateOf(0f) }
    var xferMsg by remember { mutableStateOf<String?>(null) }
    // 旧版数据只在进页面时扫一次：它读的是外置存储，每次重组都去 listFiles 就是首帧同步 I/O
    var legacy by remember { mutableStateOf(runCatching { TermTransfer.scanLegacy() }.getOrNull()) }

    // ⚠️ 不能用 scope.launch：scope 是 rememberCoroutineScope()，页面一销毁就取消。
    // 而模式是**同步**写进 prefs 的 —— 点「关闭」立刻返回的话，prefs 记成 off、钩子还在磁盘上，
    // 而且没有任何地方会在下次启动补做，永久不一致。落盘走 FetchSetup 的进程级 scope。
    val applyFetch: () -> Unit = {
        FetchSetup.applyDetached(ctx, activeEnv) { err ->
            fetchMsg = err ?: "已应用到「$activeEnvLabel」，回终端会自动重开会话生效"
        }
    }
    var curStyle by remember { mutableStateOf(CursorPrefs.style(ctx)) }
    var curAnim by remember { mutableStateOf(CursorPrefs.anim(ctx)) }
    var curSpeed by remember { mutableFloatStateOf(CursorPrefs.speed(ctx)) }
    var curBlink by remember { mutableStateOf(CursorPrefs.blink(ctx)) }
    var quickMsg by remember { mutableStateOf<String?>(null) }

    val pickBg = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 大图 copyTo 搬到 IO 线程，别卡主线程；拷成功回主线程 bump version 让 PageWithBackground 重读
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { PageBackgroundPrefs.set(ctx, "settings", uri) }
            if (ok) bgVersion++
        }
    }
    val pickFont = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 字体文件可以有几十 MB（上限 32M）——**在主线程 copyTo 会直接 ANR**，
        // 和之前修过的「主线程拷大图」是同一类坑，一律后台拷、成功了再回主线程刷状态。
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { TermuxStyle.setFontFromUri(ctx, uri) }
            hasFont = ok
        }
    }
    // 启动信息的两个 SAF：**拷贝和解码/渲染一律后台**（图片上限 16MB，主线程拷 = ANR，
    // 和上面字体那条是同一类坑）；FetchSetup.apply 内部也是 withContext(IO)。
    // 导出/导入的 SAF。落盘一律走 FetchSetup 的进程级 scope（同 applyFetch 的理由：
    // 导出可能要几分钟，用户切走页面就取消的话，只会留下半截 zip）。
    val exportDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) {
            xferBusy = true; xferProgress = 0f; xferMsg = null
            // 只打包**装好了的**环境：没装的 rootfs 目录根本不存在，BackupManager 会当场失败。
            // 系统终端不在此列 —— 它是手机本体，没有可备份的容器。
            val envs = if (!xferWithEnvs) emptyList() else buildList {
                if (TerminalEnv.isInstalled(ctx)) add(EnvRegistry.TERMUX)
                addAll(EnvRegistry.installedDistros(ctx))
            }
            FetchSetup.runDetached {
                val err = TermTransfer.export(
                    ctx, uri, envs, System.currentTimeMillis(),
                    onProgress = { p -> xferProgress = p },
                    onLog = { s -> xferMsg = s },
                )
                xferBusy = false
                xferMsg = err ?: "已导出"
            }
        }
    }
    val importDoc = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            xferBusy = true; xferProgress = 0f; xferMsg = null
            FetchSetup.runDetached {
                val err = TermTransfer.import(
                    ctx, uri,
                    onProgress = { p -> xferProgress = p },
                    onLog = { s -> xferMsg = s },
                )
                xferBusy = false
                if (err != null) xferMsg = err
                // 导入会改设置，页面上那堆 remember 得跟着刷新
                fetchMode = FetchSetup.mode(ctx)
                hasFetchImage = FetchSetup.hasImage(ctx)
                hasFetchAscii = FetchSetup.hasAscii(ctx)
                legacy = TermTransfer.scanLegacy()
            }
        }
    }

    val pickFetchImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { FetchSetup.setImageFromUri(ctx, uri) }
            // 拷贝失败时**不能动状态位**：原来有图的话，一次失败的「换一张」会把它抹成「还没选」，
            // 可实际上旧图还在、还在用着。
            if (ok) { hasFetchImage = true; applyFetch() } else fetchMsg = "读不了这张图（太大或格式不认）"
        }
    }
    val pickFetchAscii = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { FetchSetup.setAsciiFromUri(ctx, uri) }
            // 同上：失败不动状态位。
            if (ok) { hasFetchAscii = true; applyFetch() } else fetchMsg = "读不了这个文件（上限 256KB）"
        }
    }

    ArixTerminalTheme {
      TerminalNavDrawer(TermDest.SETTINGS) { openDrawer ->
        PageWithBackground(page = "settings", version = bgVersion) {
            val scheme = MaterialTheme.colorScheme
            val hasBg = remember(bgVersion) { PageBackgroundPrefs.has(ctx, "settings") }
            Column(
                Modifier
                    .fillMaxSize()
                    .arixSafeTop()
                    .arixSafeSides()
                    .verticalScroll(rememberScrollState())
                    .then(Modifier.arixSafeBottom()),
            ) {
                // 纯净头部（不带玻璃条）+ 大标题 —— 逐样对齐主 App 设置页
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "菜单") }
                    Spacer(Modifier.weight(1f))
                    Box {
                        IconButton(onClick = { bgMenu = true }) { Icon(Icons.Filled.Image, contentDescription = "背景") }
                        DropdownMenu(expanded = bgMenu, onDismissRequest = { bgMenu = false }) {
                            DropdownMenuItem(text = { Text("更换背景", style = MaterialTheme.typography.bodyMedium) }, onClick = { bgMenu = false; pickBg.launch("image/*") })
                            DropdownMenuItem(text = { Text("清除背景", style = MaterialTheme.typography.bodyMedium) }, onClick = { bgMenu = false; PageBackgroundPrefs.clear(ctx, "settings"); bgVersion++ })
                        }
                    }
                }
                Text(
                    "个性化",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                )
                Column(Modifier.padding(horizontal = 12.dp)) {

                    // ---- 配色 ----
                    SettingsSection("配色方案", icon = Icons.Filled.Palette, translucent = hasBg) {
                        SettingsSelectRow("默认", selected = presetId == TermuxStyle.PRESET_DEFAULT,
                            onClick = { TermuxStyle.applyPreset(ctx, TermuxStyle.PRESET_DEFAULT); presetId = TermuxStyle.PRESET_DEFAULT })
                        TermuxStyle.COLOR_PRESETS.forEach { p ->
                            SettingsSelectRow(p.name, selected = presetId == p.id,
                                onClick = { TermuxStyle.applyPreset(ctx, p.id); presetId = p.id },
                                trailing = { Swatches(p.content) })
                        }
                        SettingsHint("返回终端即生效。")
                    }

                    // ---- 字体 ----
                    SettingsSection("字体", icon = Icons.Filled.FontDownload, translucent = hasBg) {
                        SettingsHint(if (hasFont) "当前：自定义字体" else "当前：默认等宽")
                        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FilledTonalButton(onClick = { pickFont.launch("*/*") }, modifier = Modifier.weight(1f)) { Text("选字体文件") }
                            OutlinedButton(onClick = { TermuxStyle.clearFont(ctx); hasFont = false }, enabled = hasFont, modifier = Modifier.weight(1f)) { Text("恢复默认") }
                        }
                    }

                    // ---- 提示符美化（我们自己的一套，不装 oh-my-zsh 那种重框架）----
                    SettingsSection("提示符美化", icon = Icons.Filled.AutoAwesome, translucent = hasBg) {
                        TermBeautify.STYLES.forEach { s ->
                            SettingsSelectRow(
                                s.label,
                                selected = promptStyle == s.id,
                                subtitle = s.desc,
                                onClick = {
                                    // 要写 .arixrc.sh / .bashrc / .zshrc / config.fish 好几个文件 → 放 IO
                                    promptStyle = s.id
                                    scope.launch {
                                        val e = withContext(Dispatchers.IO) { TermBeautify.apply(ctx, activeEnv, s.id) }
                                        beautifyMsg = e ?: "已应用到「$activeEnvLabel」，回终端会自动重开会话生效"
                                    }
                                },
                            )
                        }
                        SettingsToggle(
                            icon = null,
                            title = "进终端时显示环境提示条",
                            subtitle = "一行小字，告诉你现在在哪个环境、有哪些命令可用",
                            checked = greeting,
                            onCheckedChange = { on ->
                                greeting = on
                                TermBeautify.setGreeting(ctx, on)
                                if (promptStyle != TermBeautify.STYLE_OFF) scope.launch {
                                    withContext(Dispatchers.IO) { TermBeautify.apply(ctx, activeEnv, promptStyle) }
                                }
                            },
                        )
                        beautifyMsg?.let { SettingsHint(it, error = it.contains("失败")) }
                        SettingsHint(
                            "配置只写进**当前环境**（$activeEnvLabel）的家目录，" +
                                "换环境要再点一次。bash/zsh 会顺带打开补全和「敲一半按 ↑ 按前缀翻历史」（学 fish 的那条）；" +
                                "装了 fish 就用它原生的自动建议。",
                        )
                    }

                    // ---- 启动信息（fastfetch / 自定义 logo）----
                    // 钩子**不挂在美化的问候条上**：美化选「不美化」时 TermBeautify 会删掉 .arixrc.sh，
                    // 挂那儿会跟着一起消失。详见 FetchSetup 的类注释。
                    SettingsSection("启动信息", icon = Icons.Filled.RocketLaunch, translucent = hasBg) {
                        listOf(
                            Triple(FetchSetup.MODE_OFF, "关闭", "进终端不打开场白"),
                            Triple(FetchSetup.MODE_BUILTIN, "内置", "装了 fastfetch 就用它（系统/内核/CPU/内存…），没装就打一个小字标"),
                            Triple(FetchSetup.MODE_IMAGE, "自定义图片", "选一张图，在手机上转成带色字符画——终端画不了真图，只能用字符拼"),
                            Triple(FetchSetup.MODE_ASCII, "自定义 ASCII", "直接用你自己写好的一份字符画文本"),
                        ).forEach { (id, label, desc) ->
                            SettingsSelectRow(
                                label,
                                selected = fetchMode == id,
                                subtitle = desc,
                                onClick = { fetchMode = id; FetchSetup.setMode(ctx, id); applyFetch() },
                            )
                        }

                        if (fetchMode == FetchSetup.MODE_IMAGE) {
                            HorizontalDivider(color = scheme.outlineVariant)
                            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FilledTonalButton(onClick = { pickFetchImage.launch("image/*") }, modifier = Modifier.weight(1f)) {
                                    Text(if (hasFetchImage) "换一张图" else "选图片")
                                }
                            }
                            SettingsSelectRow("半格块 ▀", selected = fetchArt == FetchSetup.ART_HALF,
                                subtitle = "一格两个真彩色像素，颜色最准（照片、彩色 logo）",
                                onClick = { fetchArt = FetchSetup.ART_HALF; FetchSetup.setArtMode(ctx, fetchArt); applyFetch() })
                            SettingsSelectRow("盲文点阵 ⠿", selected = fetchArt == FetchSetup.ART_BRAILLE,
                                subtitle = "一格 2×4 个点，纵向分辨率高 4 倍，线稿/剪影最清楚",
                                onClick = { fetchArt = FetchSetup.ART_BRAILLE; FetchSetup.setArtMode(ctx, fetchArt); applyFetch() })
                            SettingsSelectRow("ASCII 梯度", selected = fetchArt == FetchSetup.ART_ASCII,
                                subtitle = "复古味，字节最省，字体缺字形也不怕",
                                onClick = { fetchArt = FetchSetup.ART_ASCII; FetchSetup.setArtMode(ctx, fetchArt); applyFetch() })
                            SettingsHint("宽度：${fetchCols.toInt()} 列（手表屏建议 18~24）")
                            Slider(
                                value = fetchCols,
                                onValueChange = { fetchCols = it },
                                // 拖动过程中不重算：每动一格都解码+渲染一遍纯属白烧，松手才落地
                                onValueChangeFinished = { FetchSetup.setCols(ctx, fetchCols.toInt()); applyFetch() },
                                valueRange = FetchSetup.COLS_MIN.toFloat()..FetchSetup.COLS_MAX.toFloat(),
                                steps = FetchSetup.COLS_MAX - FetchSetup.COLS_MIN - 1,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }

                        if (fetchMode == FetchSetup.MODE_ASCII) {
                            HorizontalDivider(color = scheme.outlineVariant)
                            SettingsHint(if (hasFetchAscii) "已选一份字符画文本" else "还没选文件（上限 256KB，原样打印，可以带 ANSI 颜色转义）")
                            Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                FilledTonalButton(onClick = { pickFetchAscii.launch("*/*") }, modifier = Modifier.weight(1f)) {
                                    Text(if (hasFetchAscii) "换一份" else "选文本文件")
                                }
                            }
                        }

                        fetchMsg?.let { SettingsHint(it, error = it.contains("失败") || it.startsWith("读不了")) }
                        if (fetchMode != FetchSetup.MODE_OFF) {
                            fetchWarn?.let { SettingsHint(it) }
                            if (fetchInstallCmd != null) {
                                SettingsHint("想要完整的系统信息，在终端里装一下 fastfetch：$fetchInstallCmd（没装也不影响，会直接打上面的字符画）")
                            } else {
                                SettingsHint("这个环境没有包管理器，装不了 fastfetch —— 只打我们生成的字符画。")
                            }
                        }
                    }

                    // ---- 光标（Neovide 式动画）----
                    SettingsSection("光标", icon = Icons.Filled.TextFields, translucent = hasBg) {
                        SettingsSelectRow("跟随终端（程序说了算）", selected = curStyle == CursorOverlayView.STYLE_AUTO,
                            onClick = { curStyle = CursorOverlayView.STYLE_AUTO; CursorPrefs.set(ctx, style = curStyle) })
                        SettingsSelectRow("方块", selected = curStyle == CursorOverlayView.STYLE_BLOCK,
                            onClick = { curStyle = CursorOverlayView.STYLE_BLOCK; CursorPrefs.set(ctx, style = curStyle) })
                        SettingsSelectRow("竖线", selected = curStyle == CursorOverlayView.STYLE_BAR,
                            onClick = { curStyle = CursorOverlayView.STYLE_BAR; CursorPrefs.set(ctx, style = curStyle) })
                        SettingsSelectRow("下划线", selected = curStyle == CursorOverlayView.STYLE_UNDERLINE,
                            onClick = { curStyle = CursorOverlayView.STYLE_UNDERLINE; CursorPrefs.set(ctx, style = curStyle) })
                        HorizontalDivider(color = scheme.outlineVariant)
                        SettingsSelectRow("不动画", selected = curAnim == CursorOverlayView.ANIM_OFF,
                            subtitle = "光标直接跳过去（最省电）",
                            onClick = { curAnim = CursorOverlayView.ANIM_OFF; CursorPrefs.set(ctx, anim = curAnim) })
                        SettingsSelectRow("平滑移动", selected = curAnim == CursorOverlayView.ANIM_SMOOTH,
                            subtitle = "滑过去，不拖尾",
                            onClick = { curAnim = CursorOverlayView.ANIM_SMOOTH; CursorPrefs.set(ctx, anim = curAnim) })
                        SettingsSelectRow("平滑 + 拖尾", selected = curAnim == CursorOverlayView.ANIM_TRAIL,
                            subtitle = "Neovide 那种滑行拖影",
                            onClick = { curAnim = CursorOverlayView.ANIM_TRAIL; CursorPrefs.set(ctx, anim = curAnim) })
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(0.6f to "慢", 1f to "标准", 1.8f to "快").forEach { (v, l) ->
                                FilledTonalButton(
                                    onClick = { curSpeed = v; CursorPrefs.set(ctx, speed = v) },
                                    modifier = Modifier.weight(1f),
                                    colors = if (kotlin.math.abs(curSpeed - v) < 0.01f) ButtonDefaults.filledTonalButtonColors()
                                    else ButtonDefaults.filledTonalButtonColors(containerColor = scheme.surfaceVariant.copy(alpha = 0.4f)),
                                ) { Text(l, style = MaterialTheme.typography.labelSmall) }
                            }
                        }
                        SettingsToggle(
                            icon = null,
                            title = "闲置时呼吸",
                            subtitle = "停手一会儿后淡入淡出（不是硬闪）",
                            checked = curBlink,
                            onCheckedChange = { on -> curBlink = on; CursorPrefs.set(ctx, blink = on) },
                        )
                        SettingsHint("返回终端即生效。")
                    }

                    // ---- 背景 ----
                    SettingsSection("背景", icon = Icons.Filled.Image, translucent = hasBg) {
                        SettingsHint("壁纸作用于设置/文件/软件包这些页（右上角图标换）。活的终端是不透明字符矩阵，壁纸透不到它后面，所以终端本身底色请用上面的「配色方案」调。")
                    }

                    // ---- Shell ----
                    SettingsSection("Shell", icon = Icons.Filled.Terminal, translucent = hasBg) {
                        SettingsSelectRow("自动 / 默认 (bash)", selected = shellSel == null,
                            onClick = { TerminalEnv.setSelectedShell(ctx, null); shellSel = null })
                        shells.forEach { sh ->
                            SettingsSelectRow(sh.name, selected = shellSel == sh.guestPath,
                                onClick = { TerminalEnv.setSelectedShell(ctx, sh.guestPath); shellSel = sh.guestPath })
                        }
                        SettingsHint("改完回到终端会自动重开会话生效。")
                        val missing = listOf("zsh", "fish").filterNot { m -> shells.any { it.name == m } }
                        if (missing.isNotEmpty()) {
                            SettingsHint(
                                "没看到 ${missing.joinToString("/")}？在终端里装一下：" +
                                    TermBeautify.installShellCommand(activeFamily, missing.joinToString(" ")),
                            )
                        }
                    }

                    // ---- 输入法 ----
                    SettingsSection("输入法", icon = Icons.Filled.KeyboardAlt, translucent = hasBg) {
                        SettingsToggle(
                            icon = null,
                            title = "长按退格连续删除",
                            subtitle = "按住软键盘的退格键一直删，越删越快",
                            checked = imeDelRepeat,
                            onCheckedChange = { on -> imeDelRepeat = on; TermInputPrefs.setDeleteRepeat(ctx, on) },
                        )
                        SettingsHint(
                            "原理：终端不是普通输入框，输入法问「光标前面有字吗」时永远拿到空——" +
                                "于是它认为没得删、长按只删一个。打开这项后我们回一段占位文本，输入法就敢一直发删除。" +
                                "极个别输入法可能因此表现异常，那就关掉它。",
                        )
                    }

                    // ---- 快捷命令 ----
                    SettingsSection("快捷命令", icon = Icons.Filled.FlashOn, translucent = hasBg) {
                        SettingsHint(
                            "终端顶栏的「⚡」开关一排常用命令按钮，内容按当前环境的包管理器自动给" +
                                "（在 Alpine 里就不会给你 apt-get）。",
                        )
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                            OutlinedButton(onClick = { QuickCmds.reset(ctx); quickMsg = "已恢复默认（跟随环境）" }) { Text("恢复默认") }
                        }
                        quickMsg?.let { SettingsHint(it) }
                    }

                    // ---- 导出与导入 ----
                    SettingsSection("导出与导入", icon = Icons.Filled.ImportExport, translucent = hasBg) {
                        SettingsHint(
                            "换手机、重装、或者从旧版搬过来。设置和素材是一个几百 KB 的小包，秒出；" +
                                "勾上环境会把容器一起打包，那就是几百 MB、要等几分钟。",
                        )
                        SettingsToggle(
                            icon = null,
                            title = "连环境一起导出",
                            checked = xferWithEnvs,
                            onCheckedChange = { xferWithEnvs = it },
                            subtitle = if (xferWithEnvs)
                                "把已装环境的容器整个打进去，换机后不用重装"
                            else
                                "只导设置与素材（提示符、启动信息、配色、字体、背景、快捷命令）",
                        )
                        Row(
                            Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { exportDoc.launch(TermTransfer.suggestName(xferWithEnvs, System.currentTimeMillis())) },
                                enabled = !xferBusy,
                                modifier = Modifier.weight(1f),
                            ) { Text("导出") }
                            FilledTonalButton(
                                onClick = { importDoc.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                                enabled = !xferBusy,
                                modifier = Modifier.weight(1f),
                            ) { Text("导入") }
                        }
                        if (xferBusy) {
                            LinearProgressIndicator(
                                progress = { xferProgress },
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                            )
                        }
                        xferMsg?.let { SettingsHint(it, error = it.contains("失败") || it.startsWith("打不开")) }

                        // 旧版（OnyxAI）数据：更名后 applicationId 变了 = 两个独立 App，旧包的私有目录读不到，
                        // 但外置存储上的 /sdcard/OnyxAI/ 读得到。旧包没有导出功能，只能从这儿捞。
                        legacy?.let { lg ->
                            HorizontalDivider(color = scheme.outlineVariant)
                            SettingsHint(
                                "发现旧版（OnyxAI）留在手机里的数据：" +
                                    listOfNotNull(
                                        lg.backups.size.takeIf { it > 0 }?.let { "$it 份环境备份" },
                                        "素材".takeIf { lg.hasShared || lg.hasBackgrounds || lg.hasTheme },
                                    ).joinToString("、") +
                                    "。接管时只读旧目录、不改动它，出问题旧数据还在原地。",
                            )
                            Row(
                                Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                OutlinedButton(
                                    onClick = {
                                        xferBusy = true; xferMsg = null
                                        FetchSetup.runDetached {
                                            val err = TermTransfer.adoptLegacyAssets(lg) { s -> xferMsg = s }
                                            xferBusy = false
                                            if (err != null) xferMsg = err
                                            legacy = TermTransfer.scanLegacy()
                                        }
                                    },
                                    enabled = !xferBusy,
                                    modifier = Modifier.weight(1f),
                                ) { Text("接管素材") }
                            }
                            if (lg.backups.isNotEmpty()) {
                                SettingsHint("旧版环境备份要一份一份导（每份都是几百 MB）：")
                                lg.backups.take(6).forEach { bak ->
                                    val envId = bak.name.substringBefore('@')
                                    SettingsSelectRow(
                                        "${EnvRegistry.labelOf(ctx, envId)}  ${TermTransfer.human(bak.length())}",
                                        selected = false,
                                        subtitle = "恢复这份旧备份，并自动把容器里的旧名迁移成新版",
                                        onClick = {
                                            if (!xferBusy) {
                                                xferBusy = true; xferProgress = 0f; xferMsg = null
                                                FetchSetup.runDetached {
                                                    val err = TermTransfer.importLegacyBackup(
                                                        ctx, bak, envId,
                                                        onProgress = { p -> xferProgress = p },
                                                        onLog = { s -> xferMsg = s },
                                                    )
                                                    xferBusy = false
                                                    xferMsg = err ?: "已恢复「${EnvRegistry.labelOf(ctx, envId)}」，回终端重开会话生效"
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                }
            }
        }
      }
    }
}

/**
 * 配色预览：背景 + 几个前景色的小方块。
 *
 * 颜色**按 content 记忆化**：原先是每次重组都对每个预设跑 6 次正则（4 个预设 = 24 次正则匹配），
 * 而这一页上随便点个开关就会重组一次——纯属白烧主线程。预设文本是常量，算一次就够。
 */
@Composable
private fun Swatches(content: String) {
    val colors = remember(content) {
        listOf("background", "color1", "color2", "color4", "color5", "color6").mapNotNull { hexOf(content, it) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        colors.forEach { c ->
            Box(Modifier.size(14.dp).clip(RoundedCornerShape(3.dp)).background(c))
        }
    }
}
