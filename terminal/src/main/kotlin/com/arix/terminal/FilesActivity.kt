package com.arix.terminal

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.webkit.MimeTypeMap
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.automirrored.filled.DriveFileMove
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.arix.terminal.ui.BarAction
import com.arix.terminal.ui.IconTile
import com.arix.terminal.ui.LocalArixAccents
import com.arix.terminal.ui.MinTouch
import com.arix.terminal.ui.NoShape
import com.arix.terminal.ui.ArixIconButton
import com.arix.terminal.ui.ArixLinearIndeterminate
import com.arix.terminal.ui.ArixLinearProgress
import com.arix.terminal.ui.ArixMotion
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.glassSurface
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.arixFloatFit
import com.arix.terminal.ui.arixRoundFit
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 图形化文件管理页（双栏并排 + 底部操作栏，布局照用户给的参考图重做）。
 *
 * 为什么值得单独做一页：这个 App 的核心价值就是"安卓侧的文件"和"Linux 侧的文件"能互相搬。
 * 而 proot 的 rootfs 就摆在自己的 filesDir 里（TerminalEnv.rootfsDir），
 * **Linux 那边的文件用普通 java.io.File 就能直接读写**，不用 fork 一个 proot 去跑 cp——
 * 既快、又能给进度、又能取消。所以本页几乎不碰 Proot.run。
 *
 * 本模块 targetSdk=28，走分区存储之前的旧规则，/sdcard 也是普通 java.io 直读直写。
 */
class FilesActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        // 存储权限：TermActivity 也申请过，但用户可能是从别处直接进本页的，自己再兜一次。
        val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
            runCatching { requestPermissions(arrayOf(perm), 2001) }
        }
        setContent { ArixTerminalTheme { FilesScreen(onExit = { finish() }) } }
    }

    /** 盖住系统返回键 / 返回手势 / 页内退出三条路径，只在按钮回调里补是漏的。 */
    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

// ============================================================
// 根 / 排序 / 列表项
// ============================================================

/** 一个"根"：面包屑到此为止，上一级按钮到此禁用。 */
private class RootDef(val name: String, val dir: File, val icon: ImageVector)

private fun rootsOf(ctx: android.content.Context): List<RootDef> = listOf(
    RootDef("手机存储", Environment.getExternalStorageDirectory(), Icons.Filled.Smartphone),
    // Linux 侧：rootfs 里 com.termux 的真实前缀目录，进去就是 home/ 与 usr/
    RootDef("Linux 环境", TerminalEnv.termuxFiles(ctx), Icons.Filled.Code),
    // 共享目录：两侧同一份文件（proot 里绑成 ~/shared），做成醒目入口省得用户来回找
    RootDef("共享 ~/shared", TerminalEnv.sharedHostDir(), Icons.Filled.FolderShared),
)

private enum class Sort(val label: String) { NAME("名称"), SIZE("大小"), TIME("时间") }

private class Entry(val file: File) {
    val name: String = file.name
    val isDir: Boolean = file.isDirectory
    val size: Long = if (isDir) 0L else file.length()
    val time: Long = file.lastModified()
    val path: String = file.absolutePath
}

/** 一栏列完目录后的全部结果：条目 + 参考图顶部要显示的那行统计。 */
private class Listing(
    val entries: List<Entry> = emptyList(),
    val dirs: Int = 0,
    val files: Int = 0,
    val used: Long = 0,
    val total: Long = 0,
)

/** 一栏的全部状态。两栏各自独立（各自的根、路径、历史、选择、排序、过滤）。 */
private class PaneState(rootIdx: Int) {
    var rootIdx by mutableStateOf(rootIdx)
    var dir by mutableStateOf<File?>(null)
    var selection by mutableStateOf(setOf<String>())
    var sort by mutableStateOf(Sort.NAME)
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)

    /**
     * 前进/后退历史。参考图底部专门给了这两个按钮，说明用户期望的是**浏览器式**导航：
     * "后退"回到上一次待过的目录（可能是兄弟目录），而不是"上一级"（父目录）——两者不是一回事，
     * 所以底部两个按钮都要保留。
     */
    private val back = ArrayDeque<File>()
    private val forward = ArrayDeque<File>()
    var histVersion by mutableStateOf(0)   // 栈是普通集合，改完手动 bump 才会重组

    /** 手动 ++ 触发重新列目录（增删改之后刷新）。 */
    var version by mutableStateOf(0)

    val canBack: Boolean get() = histVersion.let { back.isNotEmpty() }
    val canForward: Boolean get() = histVersion.let { forward.isNotEmpty() }

    fun refresh() { version++ }
    fun clearSel() { selection = emptySet() }

    private fun land(d: File) { dir = d; clearSel(); query = ""; searching = false }

    /** 正常跳转：记进后退栈，并清空前进栈（分叉了，旧的前进路径不再成立）。 */
    fun goto(d: File) {
        dir?.let { back.addLast(it) }
        forward.clear()
        histVersion++
        land(d)
    }

    fun goBack() {
        val prev = back.removeLastOrNull() ?: return
        dir?.let { forward.addLast(it) }
        histVersion++
        land(prev)
    }

    fun goForward() {
        val next = forward.removeLastOrNull() ?: return
        dir?.let { back.addLast(it) }
        histVersion++
        land(next)
    }

    fun switchRoot(idx: Int, roots: List<RootDef>) { rootIdx = idx; goto(roots[idx].dir) }
}

/** 进行中的批量操作：给进度条 + 取消用。 */
private data class OpState(
    val label: String,
    val current: String,
    val done: Long,
    val total: Long,
    val job: Job?,
)

// ============================================================
// 主界面
// ============================================================

@Composable
private fun FilesScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val roots = remember { rootsOf(ctx) }

    // 左栏默认手机存储、右栏默认 Linux —— 这一页存在的意义就是这两边互搬
    val left = remember { PaneState(0).also { it.dir = roots[0].dir } }
    val right = remember { PaneState(1).also { it.dir = roots[1].dir } }
    /** 窄屏时当前显示哪一栏；宽屏时表示"焦点栏"（决定顶栏路径与按钮方向的主语）。 */
    var active by remember { mutableIntStateOf(0) }

    var bgVersion by remember { mutableIntStateOf(0) }
    val op = remember { MutableStateFlow<OpState?>(null) }
    val opState by op.collectAsState()
    var toast by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<PaneState?>(null) }
    var menuFor by remember { mutableStateOf<Pair<PaneState, Entry>?>(null) }
    var renameFor by remember { mutableStateOf<Pair<PaneState, Entry>?>(null) }
    var propsFor by remember { mutableStateOf<Entry?>(null) }
    var mkdirIn by remember { mutableStateOf<PaneState?>(null) }
    var transferFor by remember { mutableStateOf<PaneState?>(null) }
    var rootMenu by remember { mutableStateOf(false) }
    var overflow by remember { mutableStateOf(false) }

    val hasStorage = remember(bgVersion) {
        ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED
    }

    val pickBg = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 大图 copyTo 搬到 IO 线程，别卡主线程；拷成功回主线程 bump version 让 PageWithBackground 重读
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { PageBackgroundPrefs.set(ctx, "files", uri) }
            if (ok) bgVersion++
        }
    }

    fun paneOf(i: Int) = if (i == 0) left else right
    fun other(p: PaneState) = if (p === left) right else left

    // ---- 批量操作：复制 / 移动 / 删除 ----
    fun runOp(label: String, src: PaneState, dst: PaneState?, move: Boolean, delete: Boolean) {
        val picked = src.selection.toList()
        if (picked.isEmpty()) { toast = "没有选中的项目"; return }
        val target = dst?.dir
        if (!delete && target == null) { toast = "目标目录无效"; return }

        val job = scope.launch(Dispatchers.IO) {
            try {
                // 校验也在 IO 线程做：每个选中项一次 stat，isInside 里的 canonicalPath 更是
                // 逐段 readlink 的重系统调用 —— 选中几百个文件时，放在点击那一帧上主线程当场卡死。
                val files = picked.map(::File).filter { it.exists() }
                if (files.isEmpty()) {
                    withContext(Dispatchers.Main) { toast = "没有选中的项目"; op.value = null }
                    return@launch
                }
                // 防呆：把目录拷进它自己（或它的子目录）会无限递归
                if (target != null && files.any { isInside(target, it) }) {
                    withContext(Dispatchers.Main) { toast = "不能把目录复制/移动进它自己"; op.value = null }
                    return@launch
                }
                val total = if (delete) files.size.toLong() else files.sumOf { totalBytes(it) }
                op.value = OpState(label, "", 0, total, null)
                var done = 0L
                var lastPush = 0L
                for (f in files) {
                    currentCoroutineContext().ensureActive()
                    if (delete) {
                        f.deleteRecursively()
                        done++
                        op.value = op.value?.copy(current = f.name, done = done)
                    } else {
                        copyInto(f, target!!, move) { bytes, cur ->
                            done += bytes
                            // copyInto 每 64KB 回调一次：1GB 就是一万六千次全量 copy() + 进度对话框重组，
                            // 正好和 IO 抢主线程。按 100ms 合并一次，进度条看着一样顺。
                            val now = System.currentTimeMillis()
                            if (now - lastPush >= PROGRESS_PUSH_MS || done >= total) {
                                lastPush = now
                                op.value = op.value?.copy(current = cur, done = done)
                            }
                        }
                    }
                }
                withContext(Dispatchers.Main) {
                    toast = "$label 完成（${files.size} 项）"
                    src.clearSel(); src.refresh(); dst?.refresh()
                }
            } catch (c: CancellationException) {
                withContext(Dispatchers.Main) { toast = "$label 已取消"; src.refresh(); dst?.refresh() }
                throw c
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast = "$label 失败：${e.message}"; src.refresh(); dst?.refresh() }
            } finally {
                op.value = null
            }
        }
        // 只在操作**还在进行**（op.value 非空）时把 job 补进去。
        // 原来的 `?: OpState(...)` 会在快操作已经跑完、finally 已把 op.value 置空之后，
        // 又凭空造回一个「持有已完成 job」的 OpState —— 于是进度弹窗重新弹出，而唯一的出口
        // job.cancel() 对已完成的 job 是空操作、onDismissRequest 又是 {}，弹窗就永远关不掉了。
        op.value = op.value?.copy(job = job)
    }

    // ---- 返回键：先退多选态 → 再退历史 → 再退上一级 → 最后才退出页面 ----
    BackHandler {
        val p = paneOf(active)
        val root = roots[p.rootIdx].dir
        when {
            opState != null -> opState?.job?.cancel()
            p.selection.isNotEmpty() -> p.clearSel()
            p.searching -> { p.searching = false; p.query = "" }
            p.canBack -> p.goBack()
            p.dir?.absolutePath != root.absolutePath && p.dir?.parentFile != null -> p.goto(p.dir!!.parentFile!!)
            else -> onExit()
        }
    }

    // 两栏的列目录结果提到这一层来算：顶栏的统计行要显示**焦点栏**的数字，
    // 放在 Pane 里面算的话顶栏拿不到（而且窄屏下另一栏没渲染，也就没人去算它）。
    val leftListing = rememberListing(left, roots)
    val rightListing = rememberListing(right, roots)
    fun listingOf(p: PaneState) = if (p === left) leftListing else rightListing

    TerminalNavDrawer(TermDest.FILES) { openDrawer ->
    PageWithBackground(page = "files", version = bgVersion) {
        // 全屏：背景图铺到屏幕最边（含系统栏/挖孔后面），让位只发生在**内容**这一层，
        // 所以 Scaffold 的自带 inset 关掉（WindowInsets(0)），由顶栏/底栏各自去让。
        Scaffold(containerColor = Color.Transparent, contentWindowInsets = WindowInsets(0)) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().arixSafeSides()) {
                val cur = paneOf(active)
                val curDir = cur.dir ?: roots[cur.rootIdx].dir
                val curListing = listingOf(cur)

                // ---- 顶栏：汉堡（切换根）+ 路径 + 溢出菜单，下面一行统计 ----
                FilesTopBar(
                    path = curDir.absolutePath,
                    listing = curListing,
                    rootMenuOpen = rootMenu,
                    overflowOpen = overflow,
                    onDrawer = openDrawer,
                    onHamburger = { rootMenu = true },
                    onRootMenuDismiss = { rootMenu = false },
                    onOverflow = { overflow = true },
                    onOverflowDismiss = { overflow = false },
                    roots = roots,
                    selectedRoot = cur.rootIdx,
                    onPickRoot = { i -> rootMenu = false; cur.switchRoot(i, roots) },
                    sort = cur.sort,
                    onSort = { s -> cur.sort = s },
                    searching = cur.searching,
                    onToggleSearch = { cur.searching = !cur.searching; if (!cur.searching) cur.query = "" },
                    onPickBg = { overflow = false; pickBg.launch("image/*") },
                    onClearBg = { overflow = false; PageBackgroundPrefs.clear(ctx, "files"); bgVersion++ },
                    onExit = onExit,
                )

                // 没存储权限时"手机存储"那一栏会是空的，不提示的话像是坏了。
                // 授权后这条要消失，展开/收起给个高度动画，别凭空跳掉一整行让列表猛地上移。
                AnimatedVisibility(
                    visible = !hasStorage,
                    enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
                    exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
                ) {
                    Text(
                        "缺少存储权限，手机存储与共享目录不可用。请在系统设置里授予「存储」权限。",
                        Modifier
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.errorContainer)
                            .padding(10.dp),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                    )
                }

                // 过滤框是"从顶栏底下抽出来"的，展开动画让它的来处一目了然
                AnimatedVisibility(
                    visible = cur.searching,
                    enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
                    exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
                ) {
                    OutlinedTextField(
                        value = cur.query, onValueChange = { cur.query = it },
                        placeholder = { Text("过滤当前目录…", style = MaterialTheme.typography.bodySmall) },
                        singleLine = true,
                        shape = MaterialTheme.shapes.large,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }

                BoxWithConstraints(
                    Modifier
                        .weight(1f)
                        // 列表主文字是**近白**的，直接压在壁纸上（尤其浅色壁纸）对比度不保。
                        // 给列表区垫一层半透的品牌深色底：文字始终落在干净深色上（"深色纯净底 + 近白字"），
                        // 又留 0.55 的透度让壁纸仍隐约透出层次——顶栏/底栏那两条玻璃则更透，形成层次。
                        .background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
                ) {
                    // 参考图是左右双栏。但手表/窄手机放不下两列文件名（会挤成省略号海），
                    // 低于 520dp 就退化成单栏 + 顶部两个标签切换，功能一个不少。
                    val wide = maxWidth >= 520.dp
                    // 双栏↔单栏是布局形态的整体切换（转屏/折叠屏展开会触发），交叉淡入比硬切少一次视觉断裂
                    AnimatedContent(
                        targetState = wide,
                        transitionSpec = { fadeIn(ArixMotion.fade()) togetherWith fadeOut(ArixMotion.fade()) },
                        label = "panes",
                    ) { isWide ->
                        if (isWide) {
                            Row(Modifier.fillMaxSize()) {
                                Pane(left, roots, leftListing, Modifier.weight(1f), focused = active == 0,
                                    onFocus = { active = 0 }, onMenu = { menuFor = left to it })
                                VerticalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                Pane(right, roots, rightListing, Modifier.weight(1f), focused = active == 1,
                                    onFocus = { active = 1 }, onMenu = { menuFor = right to it })
                            }
                        } else {
                            Column(Modifier.fillMaxSize()) {
                                PaneTabs(roots, ::paneOf, active) { active = it }
                                // 单栏时切换左右栏 = 换了个位置，横向滑动才说得清"我去了另一边"；
                                // 方向由目标索引决定（去右栏从右来，回左栏从左来）。
                                AnimatedContent(
                                    targetState = active,
                                    transitionSpec = {
                                        val dir = if (targetState > initialState) 1 else -1
                                        (slideInHorizontally(ArixMotion.page()) { w -> dir * w } +
                                            fadeIn(ArixMotion.fade())) togetherWith
                                            (slideOutHorizontally(ArixMotion.page()) { w -> -dir * w / 2 } +
                                                scaleOut(ArixMotion.page(), targetScale = 0.92f) +
                                                fadeOut(ArixMotion.fade()))
                                    },
                                    modifier = Modifier.weight(1f),
                                    label = "pane",
                                ) { idx ->
                                    val p = paneOf(idx)
                                    Pane(p, roots, listingOf(p), Modifier.fillMaxSize(), focused = true,
                                        onFocus = {}, onMenu = { menuFor = p to it })
                                }
                            }
                        }
                    }
                }

                // ---- 底部操作栏：后退 / 前进 / 新建 / 传输 / 上一级（照参考图）----
                val dst = other(cur)
                FilesBottomBar(
                    hint = if (cur.selection.isEmpty()) null
                    else "已选 ${cur.selection.size} 项 → ${dst.dir?.name ?: "?"}",
                    canBack = cur.canBack,
                    canForward = cur.canForward,
                    canUp = curDir.absolutePath != roots[cur.rootIdx].dir.absolutePath && curDir.parentFile != null,
                    canTransfer = cur.selection.isNotEmpty() && opState == null,
                    onBack = { cur.goBack() },
                    onForward = { cur.goForward() },
                    onNew = { mkdirIn = cur },
                    onTransfer = { transferFor = cur },
                    onUp = { curDir.parentFile?.let { cur.goto(it) } },
                )
            }
        }
    }

    // ---- 传输菜单：参考图只给了一个「⇄」，具体做什么在这里选 ----
    transferFor?.let { p ->
        val dst = other(p)
        AlertDialog(
            onDismissRequest = { transferFor = null },
            icon = { Icon(Icons.Filled.SwapHoriz, null) },
            title = { Text("传输 ${p.selection.size} 项", style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Text(
                        "目标：${dst.dir?.absolutePath ?: "?"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    MenuRow(Icons.Filled.ContentCopy, "复制到另一栏") {
                        transferFor = null; runOp("复制", p, dst, move = false, delete = false)
                    }
                    MenuRow(Icons.AutoMirrored.Filled.DriveFileMove, "移动到另一栏") {
                        transferFor = null; runOp("移动", p, dst, move = true, delete = false)
                    }
                    MenuRow(Icons.Filled.Delete, "删除所选") {
                        transferFor = null; confirmDelete = p
                    }
                }
            },
            confirmButton = { TextButton(onClick = { transferFor = null }) { Text("取消") } },
        )
    }

    // ---- 进度对话框（可取消）----
    opState?.let { s ->
        // 兜底关闭：取消 job（还在跑就触发 finally 清空 op.value），并**直接**清空一次——
        // 万一 job 已完成（cancel 是空操作），也能保证弹窗一定关得掉，不会卡死成一个关不掉的模态。
        val dismiss = { s.job?.cancel(); op.value = null }
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(s.label, style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    Text(s.current, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(8.dp))
                    // 进度条走自绘版本：M3 的不定长指示器是 infiniteRepeatable 驱动的，
                    // 手表上「动画缩放=0」时它是一条完全不动的死线，用户会以为拷贝卡住了。
                    if (s.total > 0) {
                        ArixLinearProgress(
                            progress = s.done.toFloat() / s.total,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text("${humanSize(s.done)} / ${humanSize(s.total)}",
                            style = MaterialTheme.typography.labelSmall)
                    } else {
                        ArixLinearIndeterminate(Modifier.fillMaxWidth())
                    }
                }
            },
            confirmButton = { TextButton(onClick = dismiss) { Text("取消") } },
        )
    }

    // ---- 删除二次确认 ----
    confirmDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            icon = { Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("删除 ${p.selection.size} 项？", style = MaterialTheme.typography.titleSmall) },
            text = { Text("删除后无法恢复。", style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    runOp("删除", p, null, move = false, delete = true)
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }

    // ---- 单项菜单（长按/更多）----
    menuFor?.let { (pane, e) ->
        AlertDialog(
            onDismissRequest = { menuFor = null },
            title = { Text(e.name, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.titleSmall) },
            text = {
                Column {
                    MenuRow(Icons.Filled.DriveFileRenameOutline, "重命名") { renameFor = pane to e; menuFor = null }
                    MenuRow(Icons.Filled.Info, "属性") { propsFor = e; menuFor = null }
                    if (!e.isDir) MenuRow(Icons.AutoMirrored.Filled.OpenInNew, "用其它 App 打开") {
                        menuFor = null
                        openWith(ctx, e.file)?.let { toast = it }
                    }
                    MenuRow(Icons.Filled.CheckBox, "选中此项") {
                        pane.selection = pane.selection + e.path; menuFor = null
                    }
                }
            },
            confirmButton = { TextButton(onClick = { menuFor = null }) { Text("关闭") } },
        )
    }

    // ---- 重命名 ----
    renameFor?.let { (pane, e) ->
        TextInputDialog("重命名", e.name, "确定", onDismiss = { renameFor = null }) { newName ->
            renameFor = null
            val t = File(e.file.parentFile, newName)
            toast = if (newName.isBlank() || newName.contains('/')) "名称非法"
            else if (t.exists()) "已存在同名项目"
            else if (e.file.renameTo(t)) { pane.refresh(); "已重命名" } else "重命名失败"
        }
    }

    // ---- 新建文件夹 ----
    mkdirIn?.let { pane ->
        TextInputDialog("新建文件夹", "", "创建", onDismiss = { mkdirIn = null }) { name ->
            mkdirIn = null
            val d = File(pane.dir, name)
            toast = if (name.isBlank() || name.contains('/')) "名称非法"
            else if (d.exists()) "已存在同名项目"
            else if (d.mkdirs()) { pane.refresh(); "已创建" } else "创建失败（可能无写权限）"
        }
    }

    // ---- 属性 ----
    propsFor?.let { e ->
        val info by produceState("统计中…", e.path) {
            value = withContext(Dispatchers.IO) { describe(e.file) }
        }
        AlertDialog(
            onDismissRequest = { propsFor = null },
            title = { Text("属性", style = MaterialTheme.typography.titleSmall) },
            text = { Text(info, style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = { propsFor = null }) { Text("关闭") } },
        )
    }

    // 吐司：内容记在 lastToast 里，让 AnimatedVisibility 在**退场动画播完之前**还有东西可画
    // （直接 `toast?.let{}` 的话 toast 一置 null 组件就整个消失，退场动画根本没机会跑）。
    var lastToast by remember { mutableStateOf("") }
    LaunchedEffect(toast) { if (toast != null) lastToast = toast!! }
    toast?.let { msg -> LaunchedEffect(msg) { kotlinx.coroutines.delay(2200); toast = null } }
    Box(Modifier.fillMaxSize().arixFloatFit(), contentAlignment = Alignment.BottomCenter) {
        AnimatedVisibility(
            visible = toast != null,
            enter = slideInVertically(ArixMotion.fast()) { it / 2 } + fadeIn(ArixMotion.fade()),
            exit = fadeOut(ArixMotion.fade()),
        ) {
            Surface(
                color = MaterialTheme.colorScheme.inverseSurface,
                shape = MaterialTheme.shapes.large,
                modifier = Modifier.padding(bottom = 96.dp),
            ) {
                Text(
                    lastToast, Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
    }
    }
}

// ============================================================
// 顶栏 / 底栏 / 标签
// ============================================================

@Composable
private fun FilesTopBar(
    path: String,
    listing: Listing,
    rootMenuOpen: Boolean,
    overflowOpen: Boolean,
    onDrawer: () -> Unit,
    onHamburger: () -> Unit,
    onRootMenuDismiss: () -> Unit,
    onOverflow: () -> Unit,
    onOverflowDismiss: () -> Unit,
    roots: List<RootDef>,
    selectedRoot: Int,
    onPickRoot: (Int) -> Unit,
    sort: Sort,
    onSort: (Sort) -> Unit,
    searching: Boolean,
    onToggleSearch: () -> Unit,
    onPickBg: () -> Unit,
    onClearBg: () -> Unit,
    onExit: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            // 纯净大标题头部（对齐外观页/主 App）：不再用玻璃小条，透明铺在壁纸上。
            .arixSafeTop()
            .arixRoundFit()
            .padding(horizontal = 4.dp, vertical = 2.dp)
    ) {
        // 大标题「文件」——与外观页/软件包页一致的纯净大标题
        Text(
            "文件",
            style = MaterialTheme.typography.headlineMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            ArixIconButton(Icons.Filled.Menu, "菜单", onDrawer)
            Box {
                ArixIconButton(Icons.Filled.Storage, "切换位置", onHamburger)
                DropdownMenu(expanded = rootMenuOpen, onDismissRequest = onRootMenuDismiss) {
                    roots.forEachIndexed { i, r ->
                        DropdownMenuItem(
                            text = { Text(r.name, style = MaterialTheme.typography.bodyMedium) },
                            leadingIcon = { Icon(r.icon, null, Modifier.size(18.dp)) },
                            trailingIcon = {
                                if (i == selectedRoot) Icon(Icons.Filled.Check, null, Modifier.size(16.dp))
                            },
                            onClick = { onPickRoot(i) },
                        )
                    }
                }
            }
            // 路径太长就从**尾部**开始看：用户关心的是"我现在在哪个目录"，不是根前缀
            val scroll = rememberScrollState()
            LaunchedEffect(path) { runCatching { scroll.scrollTo(scroll.maxValue) } }
            Text(
                path,
                Modifier.weight(1f).horizontalScroll(scroll).padding(horizontal = 4.dp),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
            )
            Box {
                ArixIconButton(Icons.Filled.MoreVert, "更多", onOverflow)
                DropdownMenu(expanded = overflowOpen, onDismissRequest = onOverflowDismiss) {
                    DropdownMenuItem(
                        text = { Text(if (searching) "关闭过滤" else "过滤当前目录",
                            style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.Search, null, Modifier.size(18.dp)) },
                        onClick = { onOverflowDismiss(); onToggleSearch() },
                    )
                    HorizontalDivider()
                    Sort.entries.forEach { s ->
                        DropdownMenuItem(
                            text = { Text("按${s.label}排序", style = MaterialTheme.typography.bodyMedium) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.Sort, null, Modifier.size(18.dp)) },
                            trailingIcon = {
                                if (sort == s) Icon(Icons.Filled.Check, null, Modifier.size(16.dp))
                            },
                            onClick = { onOverflowDismiss(); onSort(s) },
                        )
                    }
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("更换背景", style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.Image, null, Modifier.size(18.dp)) },
                        onClick = onPickBg,
                    )
                    DropdownMenuItem(
                        text = { Text("清除背景", style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.Filled.HideImage, null, Modifier.size(18.dp)) },
                        onClick = onClearBg,
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("退出文件管理", style = MaterialTheme.typography.bodyMedium) },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null, Modifier.size(18.dp)) },
                        onClick = { onOverflowDismiss(); onExit() },
                    )
                }
            }
        }
        // 统计行（照参考图）：文件夹 / 文件 / 储存占用
        Text(
            "文件夹: ${listing.dirs}   文件: ${listing.files}" +
                if (listing.total > 0) "   储存: ${compactSize(listing.used)}/${compactSize(listing.total)}" else "",
            Modifier.padding(start = 8.dp, bottom = 3.dp),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** 窄屏退化用的两个标签（宽屏不显示，因为两栏本来就并排看得见）。 */
@Composable
private fun PaneTabs(
    roots: List<RootDef>,
    paneOf: (Int) -> PaneState,
    active: Int,
    onPick: (Int) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (i in 0..1) {
            val p = paneOf(i)
            val on = active == i
            val shape = MaterialTheme.shapes.large
            Row(
                Modifier
                    .weight(1f)
                    .clip(shape)
                    .glassSurface(
                        shape,
                        if (on) MaterialTheme.colorScheme.primaryContainer
                        else MaterialTheme.colorScheme.surfaceContainer,
                    )
                    .border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape)
                    .clickable { onPick(i) }
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                val fg = if (on) MaterialTheme.colorScheme.onPrimaryContainer
                else MaterialTheme.colorScheme.onSurfaceVariant
                Icon(roots[p.rootIdx].icon, null, Modifier.size(16.dp), tint = fg)
                Spacer(Modifier.width(6.dp))
                Text(roots[p.rootIdx].name, style = MaterialTheme.typography.labelMedium,
                    color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** 底部操作栏：后退 / 前进 / 新建 / 传输 / 上一级（参考图那五个）。 */
@Composable
private fun FilesBottomBar(
    hint: String?,
    canBack: Boolean,
    canForward: Boolean,
    canUp: Boolean,
    canTransfer: Boolean,
    onBack: () -> Unit,
    onForward: () -> Unit,
    onNew: () -> Unit,
    onTransfer: () -> Unit,
    onUp: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .glassSurface(NoShape, MaterialTheme.colorScheme.surfaceContainerHigh)
            .arixSafeBottom()
            .arixRoundFit()
            .padding(vertical = 2.dp)
    ) {
        // 只在有选中时占这一行高度：手表屏上没必要为一句常驻提示牺牲两行像素。
        // 它一出现整条底栏会长高、把列表往上顶，所以必须是展开动画而不是瞬间冒出来。
        var lastHint by remember { mutableStateOf("") }
        LaunchedEffect(hint) { if (hint != null) lastHint = hint }
        AnimatedVisibility(
            visible = hint != null,
            enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
            exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
        ) {
            Text(
                lastHint,
                Modifier.padding(horizontal = 10.dp),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BarAction(Icons.AutoMirrored.Filled.ArrowBack, "后退", canBack, onBack)
            BarAction(Icons.AutoMirrored.Filled.ArrowForward, "前进", canForward, onForward)
            BarAction(Icons.Filled.Add, "新建", true, onNew)
            BarAction(Icons.Filled.SwapHoriz, "传输", canTransfer, onTransfer)
            BarAction(Icons.Filled.ArrowUpward, "上一级", canUp, onUp)
        }
    }
}

// ============================================================
// 一栏（纯列表；根切换/路径/排序都提到顶栏去了）
// ============================================================

/**
 * 列目录 + 统计。放 IO：目录里几千个文件时 listFiles + stat 会卡主线程。
 * 提取成独立函数是因为顶栏和列表都要用同一份结果，算两遍就是白烧两次 IO。
 */
@Composable
private fun rememberListing(p: PaneState, roots: List<RootDef>): Listing {
    val dir = p.dir ?: roots[p.rootIdx].dir
    val state = produceState(Listing(), dir.absolutePath, p.sort, p.query, p.version) {
        value = withContext(Dispatchers.IO) {
            val all = dir.listFiles()?.map(::Entry).orEmpty()
            val shown = all.filter { p.query.isBlank() || it.name.contains(p.query, ignoreCase = true) }
            // 目录永远排在文件前面，组内再按所选字段排
            val cmp = when (p.sort) {
                Sort.NAME -> compareBy<Entry> { it.name.lowercase() }
                Sort.SIZE -> compareByDescending { it.size }
                Sort.TIME -> compareByDescending { it.time }
            }
            // 统计走**未过滤**的 all：用户过滤时想知道的仍是这个目录里到底有多少东西
            var total = 0L
            var used = 0L
            try {
                val st = StatFs(dir.absolutePath)
                total = st.blockCountLong * st.blockSizeLong
                used = total - st.availableBlocksLong * st.blockSizeLong
            } catch (_: Exception) {
                // 某些 proot 目录 statfs 会失败，统计里就不显示储存那一段
            }
            Listing(
                entries = shown.sortedWith(compareByDescending<Entry> { it.isDir }.then(cmp)),
                dirs = all.count { it.isDir },
                files = all.count { !it.isDir },
                used = used,
                total = total,
            )
        }
    }
    return state.value
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Pane(
    p: PaneState,
    roots: List<RootDef>,
    listing: Listing,
    modifier: Modifier = Modifier,
    focused: Boolean,
    onFocus: () -> Unit,
    onMenu: (Entry) -> Unit,
) {
    val dir = p.dir ?: roots[p.rootIdx].dir
    val root = roots[p.rootIdx].dir
    val atRoot = dir.absolutePath == root.absolutePath || dir.parentFile == null

    // 焦点栏轻微提亮：宽屏双栏时用户必须一眼看出"我的操作作用在哪一栏"。
    // 焦点在两栏之间跳时用颜色补间，硬切会让人分不清是哪一下点击导致的。
    val focusBg by animateColorAsState(
        if (focused) MaterialTheme.colorScheme.primary.copy(alpha = 0.06f) else Color.Transparent,
        ArixMotion.fast(), label = "paneFocus",
    )
    Column(
        modifier
            .fillMaxHeight()
            .background(focusBg)
            .clickable(onClick = onFocus)
    ) {
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 2.dp)) {
            // 参考图第一项固定是 ".."（回上级）。到根了就不显示，免得点了没反应
            if (!atRoot) {
                item(key = "..") {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable { onFocus(); dir.parentFile?.let { p.goto(it) } }
                            .heightIn(min = MinTouch)
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        IconTile(Icons.Filled.ArrowUpward, MaterialTheme.colorScheme.secondary)
                        Spacer(Modifier.width(10.dp))
                        Text("..", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface)
                    }
                }
            }

            if (listing.entries.isEmpty()) {
                item(key = "__empty__") {
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("（空目录）", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }

            // contentType 分「目录/文件」两类：两种行的组成不同（图标色块、副标题有无大小），
            // 分开告诉 Lazy 列表才能复用到同类型的旧行，滚动时少一次重建（对齐主 App 那轮的做法）。
            items(listing.entries, key = { it.path }, contentType = { if (it.isDir) "dir" else "file" }) { e ->
                val selected = e.path in p.selection
                // 勾选/取消的底色补间：多选时用户是连点好几行，硬闪一下反而看不清点中了哪行
                val selBg by animateColorAsState(
                    if (selected) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f)
                    else Color.Transparent,
                    ArixMotion.fast(), label = "rowSel",
                )
                Row(
                    Modifier
                        .fillMaxWidth()
                        // 换目录/排序/过滤后条目会重排，animateItem 让它们滑到新位置而不是整屏重画
                        .animateItem()
                        .background(selBg)
                        .combinedClickable(
                            onClick = {
                                onFocus()
                                // 已在多选态时，普通点击就是勾选/取消
                                if (p.selection.isNotEmpty()) {
                                    p.selection = if (selected) p.selection - e.path else p.selection + e.path
                                } else if (e.isDir) p.goto(e.file) else onMenu(e)
                            },
                            onLongClick = {
                                onFocus()
                                p.selection = if (selected) p.selection - e.path else p.selection + e.path
                            },
                        )
                        // 小屏（手表）也得点得到：44dp 高度是底线
                        .heightIn(min = MinTouch)
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val (icon, tint) = iconFor(e)
                    IconTile(icon, tint)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            e.name,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        // 参考图的副行：修改时间 + 大小
                        Text(
                            // Entry 已在 compose_stability.conf 里标稳，remember(e) 才真能命中缓存
                            remember(e) { stamp(e.time) + "   " + if (e.isDir) "目录" else compactSize(e.size) },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    // 对勾弹出来一下：多选是这一页最重的交互，值得一个明确的"收到"反馈
                    AnimatedVisibility(
                        visible = selected,
                        enter = scaleIn(ArixMotion.fast(), initialScale = 0.6f) + fadeIn(ArixMotion.fade()),
                        exit = scaleOut(ArixMotion.fast(), targetScale = 0.6f) + fadeOut(ArixMotion.fade()),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Filled.CheckCircle, "已选中", Modifier.size(18.dp),
                                tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.width(4.dp))
                        }
                    }
                    ArixIconButton(Icons.Filled.MoreVert, "更多", { onMenu(e) }, Modifier.size(32.dp))
                }
            }
        }
    }
}

/** 按扩展名给图标与色：参考图里 apk 是专门的图标，其余按大类分。 */
@Composable
private fun iconFor(e: Entry): Pair<ImageVector, Color> {
    val scheme = MaterialTheme.colorScheme
    // 强调色现在分深浅两档（浅底上原来那三个粉彩色几乎看不见），从 CompositionLocal 取当前档
    val accents = LocalArixAccents.current
    if (e.isDir) return Icons.Filled.Folder to scheme.primary
    return when (e.file.extension.lowercase()) {
        "apk" -> Icons.Filled.Android to accents.success
        "png", "jpg", "jpeg", "gif", "webp", "bmp" -> Icons.Filled.Image to scheme.tertiary
        "mp3", "wav", "ogg", "flac", "m4a" -> Icons.Filled.MusicNote to scheme.tertiary
        "mp4", "mkv", "webm", "avi", "mov" -> Icons.Filled.Movie to scheme.tertiary
        "zip", "tar", "gz", "xz", "bz2", "7z", "rar", "deb" -> Icons.Filled.Archive to accents.warning
        "sh", "py", "kt", "java", "c", "cpp", "h", "js", "ts", "rs", "go" ->
            Icons.Filled.Code to accents.info
        "txt", "md", "log", "json", "xml", "conf", "yml", "yaml" ->
            Icons.Filled.Description to scheme.onSurfaceVariant
        else -> Icons.AutoMirrored.Filled.InsertDriveFile to scheme.onSurfaceVariant
    }
}

@Composable
private fun MenuRow(icon: ImageVector, label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick)
            .heightIn(min = MinTouch)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun TextInputDialog(
    title: String,
    initial: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleSmall) },
        text = {
            OutlinedTextField(
                value = text, onValueChange = { text = it }, singleLine = true,
                shape = MaterialTheme.shapes.large,
                textStyle = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = { TextButton(onClick = { onConfirm(text.trim()) }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ============================================================
// 纯逻辑辅助
// ============================================================

/** [child] 是否位于 [parent] 之内（含自身）——防止把目录拷进它自己。 */
private fun isInside(parent: File, child: File): Boolean = try {
    val p = child.canonicalPath
    val q = parent.canonicalPath
    q == p || q.startsWith("$p/")
} catch (_: Exception) { false }

private fun totalBytes(f: File): Long =
    if (f.isDirectory) f.walkTopDown().filter { it.isFile }.sumOf { it.length() } else f.length()

/** 同名时自动加后缀，绝不静默覆盖用户的东西。 */
private fun uniqueTarget(dir: File, name: String): File {
    var t = File(dir, name)
    if (!t.exists()) return t
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    var i = 1
    while (t.exists()) { t = File(dir, "$base ($i)$ext"); i++ }
    return t
}

/**
 * 递归复制/移动到 [destDir]。
 * 移动优先试 renameTo（同一文件系统内是 O(1)）；跨盘（/sdcard ↔ rootfs 必然跨）时退回复制 + 删源。
 * [onBytes] 每写一块回调一次增量字节，用来喂进度条。
 */
private suspend fun copyInto(src: File, destDir: File, move: Boolean, onBytes: (Long, String) -> Unit) {
    if (move) {
        val t = uniqueTarget(destDir, src.name)
        if (src.renameTo(t)) { onBytes(totalBytes(t), t.name); return }
    }
    copyTree(src, uniqueTarget(destDir, src.name), onBytes)
    if (move) src.deleteRecursively()
}

private suspend fun copyTree(src: File, dest: File, onBytes: (Long, String) -> Unit) {
    currentCoroutineContext().ensureActive()
    if (src.isDirectory) {
        dest.mkdirs()
        src.listFiles()?.forEach { copyTree(it, File(dest, it.name), onBytes) }
        return
    }
    dest.parentFile?.mkdirs()
    src.inputStream().use { input ->
        dest.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                // 每块查一次取消：大文件拷到一半也能立刻停下
                currentCoroutineContext().ensureActive()
                val n = input.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
                onBytes(n.toLong(), src.name)
            }
        }
    }
    runCatching { dest.setLastModified(src.lastModified()) }
    // Linux 侧的可执行位得跟着走，不然拷过去的脚本/二进制跑不起来
    if (src.canExecute()) runCatching { dest.setExecutable(true, false) }
}

private fun describe(f: File): String = buildString {
    append("路径：").append(f.absolutePath).append('\n')
    append("类型：").append(if (f.isDirectory) "目录" else "文件").append('\n')
    if (f.isDirectory) {
        val n = f.walkTopDown().count() - 1
        append("包含：").append(n).append(" 项\n")
    }
    append("大小：").append(humanSize(totalBytes(f))).append('\n')
    append("修改：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(f.lastModified()))).append('\n')
    append("权限：")
        .append(if (f.canRead()) 'r' else '-')
        .append(if (f.canWrite()) 'w' else '-')
        .append(if (f.canExecute()) 'x' else '-')
        .append("（本进程视角）")
}

/** 用其它 App 打开；返回出错提示，成功返回 null。 */
private fun openWith(ctx: android.content.Context, f: File): String? = try {
    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", f)
    val ext = f.extension.lowercase()
    val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
    ctx.startActivity(
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mime)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    )
    null
} catch (e: Exception) {
    "打不开：${e.message}"
}

private fun humanSize(b: Long): String = when {
    b < 1024 -> "$b B"
    b < 1024L * 1024 -> String.format(Locale.US, "%.1f KB", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.1f MB", b / 1048576.0)
    else -> String.format(Locale.US, "%.2f GB", b / 1073741824.0)
}

/** 参考图那种紧凑写法（`78.38M` / `183.50G`）：列表一行里塞得下。 */
private fun compactSize(b: Long): String = when {
    b < 1024 -> "${b}B"
    b < 1024L * 1024 -> String.format(Locale.US, "%.2fK", b / 1024.0)
    b < 1024L * 1024 * 1024 -> String.format(Locale.US, "%.2fM", b / 1048576.0)
    else -> String.format(Locale.US, "%.2fG", b / 1073741824.0)
}

/**
 * 参考图的时间戳格式 `26-07-19 15:55`（两位年份，一行塞得下）。
 *
 * 格式器**复用一个实例**：`SimpleDateFormat` 的构造要解析 pattern + 拉一整套 locale 数据，
 * 原先是每行每次重组都新建一个——目录里几百个文件时，这就是滚动掉帧里那份看不见的税。
 * 它不是线程安全的，但这里只在组合（主线程）里用，够不着并发。
 */
/** 批量操作进度回写的最小间隔：每 64KB 刷一次 state 会把主线程刷死。 */
private const val PROGRESS_PUSH_MS = 100L

private val STAMP_FORMAT by lazy(LazyThreadSafetyMode.NONE) {
    SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault())
}

private fun stamp(t: Long): String = if (t <= 0) "-" else STAMP_FORMAT.format(Date(t))
