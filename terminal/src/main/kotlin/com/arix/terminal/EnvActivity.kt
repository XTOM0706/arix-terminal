package com.arix.terminal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Backup
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.arix.terminal.ui.ArixLinearIndeterminate
import com.arix.terminal.ui.ArixLinearProgress
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.SettingsHint
import com.arix.terminal.ui.SettingsSection
import com.arix.terminal.ui.SettingsSelectRow
import com.arix.terminal.ui.SettingsToggle
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 「运行环境」页 —— **终端后面跑的是什么、怎么跑**。归类原则（2026-07-25 重排）：
 * 当前环境 → 系统终端 root → 运行后端 → 软件源 → 可安装的发行版(套餐/自定义镜像) → 备份恢复。
 * 「长什么样、什么手感」那一类（配色/字体/提示符/光标/Shell/输入法/快捷命令）全在
 * 「个性化」页（[TermSettingsActivity]）；**「运行后端」原先错放在那边，已搬到本页**。
 *
 * 三类环境（共享契约见 [EnvModel]，本页只读写这些类型，绝不另建）：
 *  - **Termux**（[EnvRegistry.TERMUX]）：随 App 内置，永远在列，不能删。
 *  - **系统终端**（[EnvRegistry.SYSTEM]）：不进容器，直接是安卓自己的 shell；有 root 时可用 su 起。
 *  - **发行版**（[DistroSpec]）：按需从 **OCI/Docker 官方镜像**拉取解压到 filesDir/distros/<id>。
 *
 * 生效时机：切换只改 prefs（active_env），**回到终端页时会自动重开当前会话**（[TermActivity.onResume]
 * 比对环境指纹）——所以这里不再说「请手动重开终端」那种话。
 *
 * 长任务（拉镜像）：一个可取消的 [Job] + 进度 + 阶段文字，进度条走本项目自绘的帧驱动版
 * （[ArixLinearProgress]/[ArixLinearIndeterminate]），别用 M3 那套带内置补间的——手表「动画缩放=0」时它是死线。
 */
class EnvActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        setContent { EnvScreen() }
    }

    /** 盖住系统返回键 / 返回手势两条路径的转场，和其余页一致。 */
    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EnvScreen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()

    var bgVersion by remember { mutableIntStateOf(0) }
    var bgMenu by remember { mutableStateOf(false) }

    // 环境状态：当前激活 + 已装发行版列表。切换/装/删后重读这两项即可整页刷新。
    var active by remember { mutableStateOf(EnvRegistry.activeEnv(ctx)) }
    var installed by remember { mutableStateOf(EnvRegistry.installedDistros(ctx)) }
    var distros by remember { mutableStateOf(EnvRegistry.all(ctx)) }
    var sysRoot by remember { mutableStateOf(TerminalEnv.systemRootEnabled(ctx)) }
    val suExists = remember { TerminalEnv.suAvailable() }
    // 运行后端（proot / chroot）—— 2026-07-25 从「外观」页搬来：它属于「怎么跑」，不是「长什么样」
    var backend by remember { mutableStateOf(TerminalEnv.activeBackend(ctx)) }
    var verifyingRoot by remember { mutableStateOf(false) }
    var confirmChroot by remember { mutableStateOf(false) }   // 切 chroot 前的安全警告确认

    // 安装中的那一个（同一时刻只允许一个长任务）：id + 进度(-1=不确定) + 阶段文字 + 可取消的 job + 错误。
    var installing by remember { mutableStateOf<String?>(null) }
    var progress by remember { mutableFloatStateOf(-1f) }
    var stage by remember { mutableStateOf("") }
    var job by remember { mutableStateOf<Job?>(null) }
    var err by remember { mutableStateOf<String?>(null) }

    // 装之前先选套餐（装完首次进入自动补装软件）
    var flavor by remember { mutableStateOf(Flavor.MINIMAL) }
    var pickFlavorFor by remember { mutableStateOf<DistroSpec?>(null) }
    var confirmRemove by remember { mutableStateOf<DistroSpec?>(null) }
    var showCustom by remember { mutableStateOf(false) }

    // 换源
    var mirror by remember { mutableStateOf(DistroProvision.currentMirror(ctx, active)) }
    var mirrorMsg by remember { mutableStateOf<String?>(null) }

    // 备份
    var backups by remember { mutableStateOf(emptyList<BackupManager.BackupFile>()) }
    var busyBackup by remember { mutableStateOf(false) }
    var backupProgress by remember { mutableFloatStateOf(-1f) }
    var backupMsg by remember { mutableStateOf<String?>(null) }
    var confirmRestore by remember { mutableStateOf<BackupManager.BackupFile?>(null) }

    // 「设为当前 / 换套餐 / 装完 / 删完」每个回调都会调它，而它要解两遍自定义镜像 JSON、
    // 对十个发行版各做几次 lstat、再读一次 prefs —— 放主线程上就是点一下卡一帧。
    // 上一轮只把**派生**数据记忆化了，数据源本身还在主线程，这里补上。
    fun refresh() {
        scope.launch {
            val a = withContext(Dispatchers.IO) { EnvRegistry.activeEnv(ctx) }
            val ins = withContext(Dispatchers.IO) { EnvRegistry.installedDistros(ctx) }
            val all = withContext(Dispatchers.IO) { EnvRegistry.all(ctx) }
            val m = withContext(Dispatchers.IO) { DistroProvision.currentMirror(ctx, a) }
            active = a; installed = ins; distros = all; mirror = m
        }
    }

    // ---- 派生数据全部记忆化（对齐主 App 那轮的「派生集合必须 remember」）----
    // 之前这几项是**在列表循环里逐行现算**的：`EnvRegistry.spec()` 每次都要把自定义镜像那串 JSON
    // 重新解析一遍，`flavorOf()` 每行读一次 prefs——页面每重组一次就全跑一轮。
    val specById = remember(distros) { distros.associateBy { it.id } }
    val flavors = remember(distros, installed) {
        installed.associateWith { EnvRegistry.flavorOf(ctx, it) }
    }
    val activeFamily = remember(active, distros) { TermBeautify.familyOf(ctx, active) }
    val mirrorOptions = remember(activeFamily, active) { DistroProvision.mirrorOptions(activeFamily, active) }
    /**
     * 各环境自报的名字（`/etc/os-release`）—— **这是真·磁盘读**，原先每行每次重组都读一遍。
     * 挪到 [produceState] + IO：换页/切环境时后台读一次，读完才回主线程刷 UI。
     */
    val prettyNames by produceState(initialValue = emptyMap<String, String>(), installed) {
        value = withContext(Dispatchers.IO) {
            installed.mapNotNull { id -> DistroProvision.prettyName(ctx, id)?.let { id to it } }.toMap()
        }
    }
    /** 备份列表 = listFiles + 逐个 stat，也别在组合里同步做；backupsVersion 一 bump 就后台重扫。 */
    var backupsVersion by remember { mutableIntStateOf(0) }
    val loadedBackups by produceState(initialValue = emptyList<BackupManager.BackupFile>(), backupsVersion) {
        value = withContext(Dispatchers.IO) { BackupManager.list() }
    }
    LaunchedEffect(loadedBackups) { backups = loadedBackups }

    val pickBg = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 大图 copyTo 搬到 IO 线程，别卡主线程；拷成功回主线程 bump version 让 PageWithBackground 重读
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { PageBackgroundPrefs.set(ctx, "env", uri) }
            if (ok) bgVersion++
        }
    }

    /** 起一次镜像拉取：进度/阶段实时喂 UI，失败落 err，取消要真能停。 */
    fun startInstall(spec: DistroSpec, chosen: Flavor) {
        if (installing != null) return
        installing = spec.id
        progress = -1f
        stage = ""
        err = null
        job = scope.launch {
            try {
                val e = DistroInstaller.install(
                    ctx, spec,
                    onProgress = { p -> progress = p },
                    onLog = { s -> stage = s },
                )
                err = e
                if (e == null) {
                    // 套餐脚本：写进容器，首次进入时自动装那批软件
                    withContext(Dispatchers.IO) { DistroProvision.writeProvision(ctx, spec, chosen) }
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                throw c              // 必须重抛原来那个：新造一个会丢掉取消来源，协程树也认不出是同一次取消
            } catch (e: Exception) {
                err = "安装失败：${e.message ?: e.toString()}"
            } finally {
                installing = null
                progress = -1f
                stage = ""
                refresh()            // 成功=多出一个已装；取消/失败=rootfs 不完整不计入，都靠重读归位
            }
        }
    }

    ArixTerminalTheme {
      TerminalNavDrawer(TermDest.ENV) { openDrawer ->
        PageWithBackground(page = "env", version = bgVersion) {
            val scheme = MaterialTheme.colorScheme
            val hasBg = remember(bgVersion) { PageBackgroundPrefs.has(ctx, "env") }
            Column(
                Modifier
                    .fillMaxSize()
                    .arixSafeTop()
                    .arixSafeSides()
                    .verticalScroll(rememberScrollState())
                    .then(Modifier.arixSafeBottom()),
            ) {
                // 纯净头部（不带玻璃条）+ 大标题 —— 逐样对齐外观页
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "菜单") }
                    Spacer(Modifier.weight(1f))
                    Box {
                        IconButton(onClick = { bgMenu = true }) { Icon(Icons.Filled.Image, contentDescription = "背景") }
                        DropdownMenu(expanded = bgMenu, onDismissRequest = { bgMenu = false }) {
                            DropdownMenuItem(text = { Text("更换背景", style = MaterialTheme.typography.bodyMedium) }, onClick = { bgMenu = false; pickBg.launch("image/*") })
                            DropdownMenuItem(text = { Text("清除背景", style = MaterialTheme.typography.bodyMedium) }, onClick = { bgMenu = false; PageBackgroundPrefs.clear(ctx, "env"); bgVersion++ })
                        }
                    }
                }
                Text(
                    "运行环境",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                    modifier = Modifier.padding(start = 20.dp, top = 8.dp, bottom = 16.dp),
                )

                Column(Modifier.padding(horizontal = 12.dp)) {

                    // ---- 当前环境（单选：Termux + 系统终端 + 每个已装发行版）----
                    SettingsSection("当前环境", icon = Icons.Filled.CheckCircle, translucent = hasBg) {
                        SettingsSelectRow(
                            "Termux（内置）",
                            selected = active == EnvRegistry.TERMUX,
                            subtitle = "随 App 内置的 Linux 环境，pkg 装东西",
                            onClick = { EnvRegistry.setActiveEnv(ctx, EnvRegistry.TERMUX); refresh() },
                        )
                        SettingsSelectRow(
                            EnvRegistry.SYSTEM_LABEL,
                            selected = active == EnvRegistry.SYSTEM,
                            subtitle = "不进容器，直接是手机自己的 shell：pm / am / dumpsys / logcat 都能用",
                            onClick = { EnvRegistry.setActiveEnv(ctx, EnvRegistry.SYSTEM); refresh() },
                        )
                        installed.forEach { id ->
                            SettingsSelectRow(
                                specById[id]?.label ?: id,
                                selected = active == id,
                                subtitle = prettyNames[id],
                                onClick = { EnvRegistry.setActiveEnv(ctx, id); refresh() },
                            )
                        }
                        SettingsHint("回到终端页会自动用新环境重开会话。")
                    }

                    // ---- 系统终端的 root 开关 ----
                    if (active == EnvRegistry.SYSTEM) {
                        SettingsSection("系统终端", icon = Icons.Filled.Public, translucent = hasBg) {
                            SettingsToggle(
                                icon = null,
                                title = "以 root 启动（su）",
                                subtitle = if (suExists) "每次开会话会弹一次授权框；关掉就以 App 自己的身份跑"
                                else "没检测到 su：这台机器没 root，只能以 App 身份跑",
                                checked = sysRoot && suExists,
                                enabled = suExists,
                                onCheckedChange = { on -> TerminalEnv.setSystemRoot(ctx, on); sysRoot = on },
                            )
                            SettingsHint(
                                "系统终端看到的是手机真实的文件系统，能查日志、改设置、装卸 App。" +
                                    "它没有 apt —— 要装 Linux 软件请切回 Termux 或某个发行版。",
                            )
                        }
                    }

                    // ---- 运行后端（proot / chroot）----
                    SettingsSection("运行后端", icon = Icons.Filled.Bolt, translucent = hasBg) {
                        SettingsSelectRow("proot（默认 · 免 root）", selected = backend == TerminalEnv.Backend.PROOT,
                            onClick = { TerminalEnv.setBackend(ctx, TerminalEnv.Backend.PROOT); backend = TerminalEnv.Backend.PROOT })
                        if (suExists) {
                            SettingsSelectRow(
                                if (verifyingRoot) "chroot（正在校验 root…）" else "chroot（需 root · 更快，无 proot 损耗）",
                                selected = backend == TerminalEnv.Backend.CHROOT,
                                onClick = {
                                    // 选 chroot 先弹安全警告确认，确认后才校验 root 切换
                                    if (!verifyingRoot && backend != TerminalEnv.Backend.CHROOT) confirmChroot = true
                                })
                            SettingsHint(
                                "chroot 更快、兼容更全，但把容器跑成设备级 root：手滑 rm -rf/格机会被容器兜住(不伤手机)，" +
                                    "但别在里面跑 AI 或不可信程序——它们理论上能借 root 越狱攻击手机。信得过里面跑的东西再用。" +
                                    "更安全又快的选 userns（发行版已自动用）。",
                                error = true,
                            )
                            if (confirmChroot) {
                                AlertDialog(
                                    onDismissRequest = { confirmChroot = false },
                                    icon = { Icon(Icons.Filled.Bolt, contentDescription = null) },
                                    title = { Text("切到 chroot？", style = MaterialTheme.typography.titleSmall) },
                                    text = {
                                        Text(
                                            "chroot 更快，但容器里是设备级 root：\n" +
                                                "· 手滑删文件 / 格机 → 只毁容器，碰不到你手机 ✓\n" +
                                                "· 但若在里面跑 AI 或不可信程序 → 它们理论上能借 root 越狱攻击手机 ✗\n\n" +
                                                "只在你信得过容器里跑的东西时用。继续会弹 su 授权框。",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                    },
                                    confirmButton = {
                                        TextButton(onClick = {
                                            confirmChroot = false
                                            verifyingRoot = true
                                            scope.launch {
                                                val ok = withContext(Dispatchers.IO) { TerminalEnv.verifyRoot() }
                                                verifyingRoot = false
                                                if (ok) {
                                                    TerminalEnv.setBackend(ctx, TerminalEnv.Backend.CHROOT); backend = TerminalEnv.Backend.CHROOT
                                                    android.widget.Toast.makeText(ctx, "已切到 chroot，重开终端生效", android.widget.Toast.LENGTH_SHORT).show()
                                                } else {
                                                    android.widget.Toast.makeText(ctx, "拿不到 root（su 授权被拒或不可用），保持 proot", android.widget.Toast.LENGTH_LONG).show()
                                                }
                                            }
                                        }) { Text("我清楚，启用") }
                                    },
                                    dismissButton = { TextButton(onClick = { confirmChroot = false }) { Text("取消") } },
                                )
                            }
                        } else {
                            SettingsHint("未检测到 root（su），chroot 不可用——proot 已够用，功能不受影响。")
                        }
                    }

                    // ---- 一键换源 ----
                    if (active != EnvRegistry.SYSTEM) {
                        SettingsSection("软件源（${activeFamily.label}）", icon = Icons.Filled.Public, translucent = hasBg) {
                            mirrorOptions.forEach { m ->
                                SettingsSelectRow(
                                    m.label,
                                    selected = mirror == m.id,
                                    onClick = {
                                        // 换源要读写容器里好几个配置文件（Fedora 那条还要逐行重写 .repo）→ 放 IO，别卡点击那一帧
                                        val envId = active
                                        scope.launch {
                                            val e = withContext(Dispatchers.IO) { DistroProvision.applyMirror(ctx, envId, m.id) }
                                            mirrorMsg = e ?: "已换到「${m.label}」，下次装包就走它了"
                                            if (e == null) mirror = m.id
                                        }
                                    },
                                )
                            }
                            mirrorMsg?.let { SettingsHint(it, error = it.contains("失败") || it.contains("没找到")) }
                            SettingsHint("国内直连官方源普遍很慢；换成镜像站后 apt/apk 会快很多。")
                        }
                    }

                    // ---- 可安装的发行版 ----
                    SettingsSection("可安装的发行版", icon = Icons.Filled.Layers, translucent = hasBg) {
                        SettingsHint("全部来自各家官方容器基础镜像（自动挑 arm64、国内镜像加速）。")
                        distros.forEachIndexed { i, spec ->
                            if (i > 0) HorizontalDivider(color = scheme.outlineVariant)
                            DistroRow(
                                spec = spec,
                                isInstalled = spec.id in installed,
                                isActive = active == spec.id,
                                installable = EnvRegistry.installable(spec),
                                installingThis = installing == spec.id,
                                busy = installing != null,
                                progress = progress,
                                stage = stage,
                                flavor = flavors[spec.id] ?: Flavor.NONE,
                                onInstall = { flavor = Flavor.MINIMAL; pickFlavorFor = spec },
                                onCancel = { job?.cancel() },
                                onSetActive = { EnvRegistry.setActiveEnv(ctx, spec.id); refresh() },
                                onRemove = { confirmRemove = spec },
                                onFlavor = { pickFlavorFor = spec; flavor = flavors[spec.id] ?: Flavor.NONE },
                            )
                        }
                        if (err != null) SettingsHint(err!!, error = true)
                        Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                            TextButton(onClick = { showCustom = true }, enabled = installing == null) {
                                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("自定义镜像")
                            }
                        }
                    }

                    // ---- 备份 / 恢复 ----
                    SettingsSection("备份与恢复", icon = Icons.Filled.Backup, translucent = hasBg) {
                        SettingsHint("备份成普通 .tar.gz 存到 /sdcard/Arix/backups，电脑上也能直接打开。")
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                            FilledTonalButton(
                                enabled = !busyBackup && active != EnvRegistry.SYSTEM,
                                onClick = {
                                    busyBackup = true; backupMsg = null; backupProgress = -1f
                                    val envId = active
                                    scope.launch {
                                        try {
                                            BackupManager.backup(
                                                ctx, envId, System.currentTimeMillis(),
                                                onProgress = { backupProgress = it },
                                                onLog = { backupMsg = it },
                                            )
                                        } catch (c: kotlinx.coroutines.CancellationException) {
                                            throw c
                                        } catch (e: Exception) {
                                            backupMsg = "备份失败：${e.message}"
                                        } finally {
                                            busyBackup = false; backupProgress = -1f
                                            backupsVersion++
                                        }
                                    }
                                },
                            ) { Text("备份当前环境") }
                        }
                        if (busyBackup) {
                            if (backupProgress >= 0f) ArixLinearProgress(backupProgress, Modifier.fillMaxWidth().padding(top = 6.dp))
                            else ArixLinearIndeterminate(Modifier.fillMaxWidth().padding(top = 6.dp))
                        }
                        backupMsg?.let { SettingsHint(it, error = it.contains("失败")) }
                        if (backups.isEmpty()) {
                            SettingsHint("还没有备份。")
                        } else {
                            backups.take(8).forEach { b ->
                                Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(b.file.name, style = MaterialTheme.typography.bodySmall, color = scheme.onSurface, maxLines = 1)
                                        Text(
                                            BackupManager.human(b.sizeBytes),
                                            style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant,
                                        )
                                    }
                                    TextButton(onClick = { confirmRestore = b }, enabled = !busyBackup) {
                                        Icon(Icons.Filled.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(2.dp))
                                        Text("恢复")
                                    }
                                    IconButton(onClick = { scope.launch { withContext(Dispatchers.IO) { BackupManager.delete(b.file) }; backupsVersion++ } }, enabled = !busyBackup) {
                                        Icon(Icons.Filled.DeleteOutline, contentDescription = "删除", tint = scheme.error, modifier = Modifier.size(18.dp))
                                    }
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

    // ---- 套餐选择（装之前 / 装好之后改都走这个框）----
    pickFlavorFor?.let { spec ->
        val alreadyInstalled = spec.id in installed
        AlertDialog(
            onDismissRequest = { pickFlavorFor = null },
            icon = { Icon(Icons.Filled.Layers, contentDescription = null) },
            title = { Text(if (alreadyInstalled) "换套餐" else "装 ${spec.label}", style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Text(
                        "基础镜像是光板（连 vim/curl 都没有）。选一档，**首次进入这个环境时**自动帮你装上；" +
                            "装的过程你能看见，失败了敲 arix-setup 重试。",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Spacer(Modifier.height(8.dp))
                    Flavor.entries.forEach { f ->
                        SettingsSelectRow(
                            f.label, selected = flavor == f, subtitle = f.desc,
                            onClick = { flavor = f },
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        DistroProvision.packagePreview(spec.family, flavor),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val chosen = flavor
                    pickFlavorFor = null
                    if (alreadyInstalled) {
                        scope.launch {
                            withContext(Dispatchers.IO) { DistroProvision.changeFlavor(ctx, spec, chosen) }
                            refresh()
                        }
                    } else {
                        EnvRegistry.setFlavor(ctx, spec.id, chosen)
                        startInstall(spec, chosen)
                    }
                }) { Text(if (alreadyInstalled) "应用" else "开始安装") }
            },
            dismissButton = { TextButton(onClick = { pickFlavorFor = null }) { Text("取消") } },
        )
    }

    // ---- 自定义镜像 ----
    if (showCustom) {
        CustomImageDialog(
            onDismiss = { showCustom = false },
            onAdd = { repo, tag, registry, family, label ->
                EnvRegistry.addCustomDistro(ctx, repo, tag, registry, family, label)
                showCustom = false
                refresh()
            },
        )
    }

    // ---- 删除确认 ----
    confirmRemove?.let { spec ->
        AlertDialog(
            onDismissRequest = { confirmRemove = null },
            icon = { Icon(Icons.Filled.DeleteOutline, contentDescription = null) },
            title = { Text("删除 ${spec.label}？", style = MaterialTheme.typography.titleSmall) },
            text = {
                Text(
                    "将永久删除 ${spec.label} 环境及其中的全部文件（软件、配置、数据），无法恢复。" +
                        "若它正是当前环境，会自动切回 Termux。" +
                        if (spec.custom) "\n（自定义镜像条目也会一并移除）" else "",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val id = spec.id
                    val custom = spec.custom
                    confirmRemove = null
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            if (custom) EnvRegistry.removeCustomDistro(ctx, id) else EnvRegistry.removeDistro(ctx, id)
                        }
                        refresh()
                    }
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { confirmRemove = null }) { Text("取消") } },
        )
    }

    // ---- 恢复确认（会覆盖现有环境，必须说清楚）----
    confirmRestore?.let { b ->
        AlertDialog(
            onDismissRequest = { confirmRestore = null },
            icon = { Icon(Icons.Filled.Restore, contentDescription = null) },
            title = { Text("恢复到 ${EnvRegistry.labelOf(ctx, b.envId)}？", style = MaterialTheme.typography.titleSmall) },
            text = {
                Text(
                    "会**先清空**「${EnvRegistry.labelOf(ctx, b.envId)}」现有的全部内容，再用这份备份还原。当前环境里没备份过的东西会丢。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val file: File = b.file
                    val envId = b.envId
                    confirmRestore = null
                    busyBackup = true; backupMsg = null
                    scope.launch {
                        try {
                            backupMsg = BackupManager.restore(
                                ctx, envId, file,
                                onProgress = { backupProgress = it },
                                onLog = { backupMsg = it },
                            ) ?: "恢复完成"
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (e: Exception) {
                            backupMsg = "恢复失败：${e.message}"
                        } finally {
                            busyBackup = false; backupProgress = -1f
                            refresh()
                        }
                    }
                }) { Text("确认恢复") }
            },
            dismissButton = { TextButton(onClick = { confirmRestore = null }) { Text("取消") } },
        )
    }
}

/**
 * 发行版一行：标签 + 状态副标题 + 右侧动作区。手表屏窄，按钮走第二行右对齐，别和标签挤在一排。
 * 三种态：已装（设为当前/换套餐/删除）、可装（安装 / 安装中进度+取消）、不可装（暂不可用灰置）。
 */
@Composable
private fun DistroRow(
    spec: DistroSpec,
    isInstalled: Boolean,
    isActive: Boolean,
    installable: Boolean,
    installingThis: Boolean,
    busy: Boolean,
    progress: Float,
    stage: String,
    flavor: Flavor,
    onInstall: () -> Unit,
    onCancel: () -> Unit,
    onSetActive: () -> Unit,
    onRemove: () -> Unit,
    onFlavor: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(spec.label, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, color = scheme.onSurface)
                val sub = when {
                    isInstalled -> listOf("已安装", "套餐：${flavor.label}").joinToString("  ·  ")
                    !installable -> "暂不可用（没有下载源）"
                    else -> listOf("未安装", spec.sizeHint).filter { it.isNotBlank() }.joinToString("  ·  ")
                }
                Text(sub, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                if (spec.note.isNotBlank() && !isInstalled) {
                    Text(spec.note, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant.copy(alpha = 0.7f))
                }
            }
            if (isInstalled && isActive) {
                Text(
                    "当前",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.primary,
                    modifier = Modifier
                        .background(scheme.primary.copy(alpha = 0.15f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        }

        when {
            // 安装中：帧驱动进度条 —— 确定值按百分比，不确定态配阶段文字（别只给条，看着像卡死）
            installingThis -> {
                Spacer(Modifier.height(8.dp))
                if (progress >= 0f) ArixLinearProgress(progress, Modifier.fillMaxWidth())
                else ArixLinearIndeterminate(Modifier.fillMaxWidth())
                Text(
                    if (progress >= 0f) "${(progress.coerceIn(0f, 1f) * 100).toInt()}%  $stage" else stage.ifBlank { "连接中…" },
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onCancel) { Text("取消") }
                }
            }

            isInstalled -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    if (!isActive) {
                        TextButton(onClick = onSetActive, enabled = !busy) { Text("设为当前") }
                    }
                    TextButton(onClick = onFlavor, enabled = !busy) { Text("套餐") }
                    TextButton(onClick = onRemove, enabled = !busy) {
                        Icon(Icons.Filled.DeleteOutline, contentDescription = null, tint = scheme.error, modifier = Modifier.size(16.dp))
                        Text("删除", color = scheme.error)
                    }
                }
            }

            installable -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    FilledTonalButton(onClick = onInstall, enabled = !busy) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("安装")
                    }
                }
            }
        }
    }
}

/**
 * 自定义镜像：让用户填任意 `repo:tag`。加之前先 [OciImagePuller.probe] 探一下——
 * 与其让用户等下载几十兆之后才发现「这镜像没有 arm64」，不如两秒钟先把话说清楚。
 */
@Composable
private fun CustomImageDialog(
    onDismiss: () -> Unit,
    onAdd: (repo: String, tag: String, registry: String, family: PkgFamily, label: String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var repo by remember { mutableStateOf("") }
    var tag by remember { mutableStateOf("latest") }
    var registry by remember { mutableStateOf(OciImagePuller.DOCKER_HUB) }
    var family by remember { mutableStateOf(PkgFamily.DEBIAN) }
    var checking by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    var familyMenu by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Add, contentDescription = null) },
        title = { Text("自定义镜像", style = MaterialTheme.typography.titleSmall) },
        text = {
            Column {
                Text(
                    "填容器镜像名，例如 rockylinux/rockylinux、library/busybox、gentoo/stage3。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = repo, onValueChange = { repo = it.trim() },
                    label = { Text("镜像（repo）") }, singleLine = true,
                    keyboardOptions = KeyboardOptions.Default,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = tag, onValueChange = { tag = it.trim() },
                    label = { Text("标签（tag）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("包管理器：", style = MaterialTheme.typography.bodySmall)
                    Box {
                        TextButton(onClick = { familyMenu = true }) { Text(family.label) }
                        DropdownMenu(expanded = familyMenu, onDismissRequest = { familyMenu = false }) {
                            PkgFamily.entries.filter { it != PkgFamily.TERMUX }.forEach { f ->
                                DropdownMenuItem(text = { Text(f.label) }, onClick = { family = f; familyMenu = false })
                            }
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("源：", style = MaterialTheme.typography.bodySmall)
                    listOf(OciImagePuller.DOCKER_HUB to "Docker Hub", OciImagePuller.GHCR to "ghcr", OciImagePuller.QUAY to "quay").forEach { (r, l) ->
                        TextButton(onClick = { registry = r }) {
                            Text(l, color = if (registry == r) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                msg?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = repo.isNotBlank() && !checking,
                onClick = {
                    checking = true; msg = null
                    scope.launch {
                        val e = try {
                            OciImagePuller.probe(DistroSource.Oci(repo, tag.ifBlank { "latest" }, registry))
                        } catch (c: kotlinx.coroutines.CancellationException) {
                            throw c
                        } catch (ex: Exception) {
                            "检查失败：${ex.message}"
                        }
                        checking = false
                        if (e == null) onAdd(repo, tag.ifBlank { "latest" }, registry, family, repo.substringAfterLast('/'))
                        else msg = e
                    }
                },
            ) { Text(if (checking) "检查中…" else "检查并添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
