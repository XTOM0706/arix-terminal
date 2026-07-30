package com.arix.terminal

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.expandVertically
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Article
import androidx.compose.material.icons.automirrored.filled.Sort
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import com.arix.terminal.ui.PageBackgroundPrefs
import com.arix.terminal.ui.NoShape
import com.arix.terminal.ui.ArixLinearIndeterminate
import com.arix.terminal.ui.ArixMotion
import com.arix.terminal.ui.ArixSpinner
import com.arix.terminal.ui.ArixTerminalTheme
import com.arix.terminal.ui.PageWithBackground
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.glassSurface
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.arixRoundFit
import com.arix.terminal.ui.arixSafeBottom
import com.arix.terminal.ui.arixSafeSides
import com.arix.terminal.ui.arixSafeTop
import com.arix.terminal.ui.setupArixWindow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 图形化包管理页 —— 把 apt/dpkg 那套命令行包成能在手表小屏上点的界面。
 *
 * 设计取舍：
 * - 不自己解析 apt 的机器可读接口（那套在 Termux 上版本差异大），一律走**人也会敲的那几条命令**
 *   （dpkg-query / apt-cache search / apt-get），输出用最朴素的方式切。命令挂了至少还能把原始输出
 *   摊给用户看，不会变成一个沉默的黑盒。
 * - 所有耗时命令跑在 lifecycleScope 里，UI 只拿状态；apt 装大包动辄好几分钟，超时给到 10 分钟。
 * - 装/卸/升级都过同一个「实时输出面板」：一个可取消的 Job + 一个 StringBuilder 快照，
 *   Proot.run 的 onChunk 边跑边喂。取消 = cancel 那个 Job，Proot.run 内部会 destroy 掉进程。
 */
class PkgActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        setContent { PkgScreen() }
    }

    /** 盖住系统返回键 / 返回手势两条路径，只在按钮回调里补是漏的。 */
    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}

/** apt 这类长任务的超时：装个 python/ffmpeg 在慢网下真能跑几分钟，给足别误杀。 */
private const val LONG_TIMEOUT_MS = 10 * 60_000L
private const val QUERY_TIMEOUT_MS = 90_000L

/** 控制台面板保留的末尾字符数：只给人看最新输出，从源头挡住无界增长导致的 OOM。 */
private const val CONSOLE_MAX_CHARS = 200_000

/** 真正喂给 Text 渲染的字符数。20 万字符的等宽 layout 每秒做几十次＝主线程直接躺平。 */
private const val CONSOLE_VISIBLE_CHARS = 8_000

/** 控制台刷新节流：apt 每秒回调几十次，没必要每次都重组。 */
private const val CONSOLE_FLUSH_MS = 100L

/** 已安装的包。[sizeKb] 来自 dpkg 的 Installed-Size（单位 KB）。 */
private data class InstalledPkg(val name: String, val version: String, val sizeKb: Long)

/** apt-cache search 的一行结果。 */
private data class FoundPkg(val name: String, val desc: String)

private enum class SortBy { NAME, SIZE }
private enum class Tab(val label: String) { INSTALLED("已装"), SEARCH("搜索"), COMMON("常用") }

/** 常用包快捷卡片：高频到"不值得让用户去搜"的那几个。 */
private val COMMON_PKGS = listOf(
    Triple("python", "Python 3 解释器", Icons.Filled.Code),
    Triple("nodejs", "Node.js 运行时", Icons.Filled.Javascript),
    Triple("git", "版本控制", Icons.Filled.AccountTree),
    Triple("vim", "文本编辑器", Icons.Filled.Edit),
    Triple("curl", "HTTP 下载", Icons.Filled.CloudDownload),
    Triple("wget", "文件下载", Icons.Filled.Download),
    Triple("openssh", "SSH 客户端/服务端", Icons.Filled.Lock),
    Triple("ffmpeg", "音视频处理", Icons.Filled.Movie),
    Triple("nano", "轻量编辑器", Icons.AutoMirrored.Filled.Article),
    Triple("htop", "进程监视", Icons.Filled.Monitor),
    Triple("zip", "压缩解压", Icons.Filled.FolderZip),
    Triple("tree", "目录树", Icons.Filled.Folder),
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PkgScreen() {
    val ctx = LocalContext.current
    val scope = (ctx as ComponentActivity).lifecycleScope
    val focus = LocalFocusManager.current

    val installedOk = remember { TerminalEnv.isInstalled(ctx) }

    var bgVersion by remember { mutableIntStateOf(0) }
    var tab by remember { mutableStateOf(Tab.INSTALLED) }

    var installed by remember { mutableStateOf<List<InstalledPkg>>(emptyList()) }
    var loadingList by remember { mutableStateOf(false) }
    // 命令失败要如实说，别把 dpkg-query 挂了渲染成"0 个包"（那是在骗用户系统是空的）
    var listError by remember { mutableStateOf<String?>(null) }
    var filter by remember { mutableStateOf("") }
    var sortBy by remember { mutableStateOf(SortBy.NAME) }

    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<FoundPkg>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }
    var searchNote by remember { mutableStateOf("") }

    // 实时输出面板状态
    var consoleTitle by remember { mutableStateOf<String?>(null) }
    var consoleText by remember { mutableStateOf("") }
    var consoleRunning by remember { mutableStateOf(false) }
    var consoleJob by remember { mutableStateOf<Job?>(null) }

    val installedNames = remember(installed) { installed.mapTo(HashSet()) { it.name } }

    // 换背景：SAF 选图 → 复制进 filesDir → bump version 让 PageWithBackground 重读
    val pickBg = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        // 大图 copyTo 搬到 IO 线程，别卡主线程；拷成功回主线程 bump version 让 PageWithBackground 重读
        if (uri != null) scope.launch {
            val ok = withContext(Dispatchers.IO) { PageBackgroundPrefs.set(ctx, "pkg", uri) }
            if (ok) bgVersion++
        }
    }
    var bgMenu by remember { mutableStateOf(false) }

    /** 刷新已装列表。 */
    fun refreshInstalled() {
        if (!installedOk || loadingList) return
        loadingList = true
        scope.launch {
            val r = Proot.run(ctx, DPKG_LIST_CMD, timeoutMs = QUERY_TIMEOUT_MS)
            val parsed = parseInstalled(r.output)
            // dpkg-query 挂了（非零退出且没解析出任何一行）→ 报错，别静默显示"0 个包"。
            // 注意不能只看 parsed.isEmpty()：真·空系统也会空，得配合退出码区分。
            if (!r.ok && parsed.isEmpty()) {
                listError = "读取已装列表失败：${r.output.take(200).trim().ifEmpty { "退出码 ${r.exitCode}" }}"
            } else {
                listError = null
                installed = parsed
            }
            loadingList = false
        }
    }

    /**
     * 跑一条长命令并把输出实时摊在面板上。
     * 完成后刷新已装列表（装/卸/升级都会改变它）。
     */
    fun runWithConsole(title: String, cmd: String, refreshAfter: Boolean = true) {
        if (!installedOk || consoleRunning) return
        consoleTitle = title
        consoleRunning = true
        // 输出攒在一个 StringBuilder 里，只留末尾一段：装大包时 apt 会刷几十万行下载进度，
        // 原来 `consoleText += chunk` 每 8KB 就全量重建一次整串 → O(n²) 内存 → OOM
        // （而 catch(Exception) 抓不住 OutOfMemoryError）。环形上限从源头把它框死。
        // onChunk 在 IO 线程串行回调，buf 只此一个线程碰；写回 consoleText 用**整串替换**
        // 而不是跨线程读-改-写（`+=` 会丢块），MutableState 的整串赋值本身是线程安全的。
        val buf = StringBuilder("$ $cmd\n")
        var lastFlushMs = 0L
        // 显示层只喂末尾一小段：CONSOLE_MAX_CHARS 框住的是**内存**，框不住渲染 ——
        // 把 20 万字符塞进一个 Text，`apt-get upgrade` 每秒几十次刷新就是每秒几十次
        // 对 20 万字符等宽文本做主线程 layout，整页当场卡死。人眼要看的只有最新几屏。
        fun flush(force: Boolean = false) {
            if (buf.length > CONSOLE_MAX_CHARS) buf.delete(0, buf.length - CONSOLE_MAX_CHARS)
            val now = System.currentTimeMillis()
            if (!force && now - lastFlushMs < CONSOLE_FLUSH_MS) return   // 再按 100ms 节流一道
            lastFlushMs = now
            consoleText = if (buf.length > CONSOLE_VISIBLE_CHARS)
                "…（前面 ${buf.length - CONSOLE_VISIBLE_CHARS} 字已折叠）\n" +
                    buf.substring(buf.length - CONSOLE_VISIBLE_CHARS)
            else buf.toString()
        }
        flush(force = true)
        consoleJob = scope.launch {
            try {
                val r = Proot.run(ctx, cmd, timeoutMs = LONG_TIMEOUT_MS) { chunk ->
                    buf.append(chunk); flush()
                }
                buf.append("\n[退出码 ${r.exitCode}]${if (r.ok) " 完成" else " 失败"}\n"); flush(force = true)
            } catch (c: kotlinx.coroutines.CancellationException) {
                buf.append("\n[已取消]\n"); flush(force = true)
                throw c              // 必须重抛**原来那个**：新造一个会丢掉取消的来源，协程树也认不出是同一次取消
            } finally {
                consoleRunning = false
                if (refreshAfter) refreshInstalled()
            }
        }
    }

    fun doSearch() {
        val q = query.trim()
        if (!installedOk || q.isEmpty() || searching) return
        focus.clearFocus()
        searching = true
        searchNote = ""
        scope.launch {
            val r = Proot.run(ctx, "apt-cache search ${shellQuote(q)}", timeoutMs = QUERY_TIMEOUT_MS)
            results = parseSearch(r.output)
            // 区分"命令失败"与"真的没匹配"：apt-cache 挂了不能糊弄成"没有结果"。
            searchNote = when {
                results.isNotEmpty() -> ""
                !r.ok -> "搜索失败：${r.output.take(200).trim().ifEmpty { "退出码 ${r.exitCode}" }}"
                else -> "没有结果。若从未更新过软件源，先点右上角刷新执行 apt update。"
            }
            searching = false
        }
    }

    LaunchedEffect(installedOk) { if (installedOk) refreshInstalled() }

    ArixTerminalTheme {
      TerminalNavDrawer(TermDest.PKG) { openDrawer ->
        PageWithBackground(page = "pkg", version = bgVersion) {
            Scaffold(
                containerColor = Color.Transparent,
                // 全屏：背景铺满整屏，让位交给顶栏/内容各自处理（见 ArixWindow）
                contentWindowInsets = WindowInsets(0),
                topBar = {
                    LargeTopAppBar(
                        // 纯净大标题头部（对齐外观页/主 App 设置页）：去掉玻璃小条，透明底铺在壁纸上，标题由 Large 自动放大。
                        modifier = Modifier
                            .arixSafeTop()
                            .arixRoundFit(),
                        navigationIcon = {
                            IconButton(onClick = openDrawer) { Icon(Icons.Filled.Menu, contentDescription = "菜单") }
                        },
                        title = { Text("软件包") },
                        colors = TopAppBarDefaults.topAppBarColors(
                            containerColor = Color.Transparent,
                            scrolledContainerColor = Color.Transparent,
                        ),
                        actions = {
                            // 背景：更换 / 清除 收进一个溢出菜单，和文件管理页一个规矩
                            // （原来只有"换背景"、没有"清除背景"，设了就撤不掉）
                            Box {
                                IconButton(onClick = { bgMenu = true }) {
                                    Icon(Icons.Filled.Image, contentDescription = "背景")
                                }
                                DropdownMenu(expanded = bgMenu, onDismissRequest = { bgMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("更换背景", style = MaterialTheme.typography.bodyMedium) },
                                        onClick = { bgMenu = false; pickBg.launch("image/*") },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("清除背景", style = MaterialTheme.typography.bodyMedium) },
                                        onClick = { bgMenu = false; PageBackgroundPrefs.clear(ctx, "pkg"); bgVersion++ },
                                    )
                                }
                            }
                            IconButton(
                                enabled = installedOk && !consoleRunning,
                                onClick = { runWithConsole("更新软件源", "apt update", refreshAfter = false) },
                            ) { Icon(Icons.Filled.Refresh, contentDescription = "更新软件源") }
                            IconButton(
                                enabled = installedOk && !consoleRunning,
                                onClick = {
                                    runWithConsole(
                                        "升级全部",
                                        "apt update && apt list --upgradable && apt-get upgrade -y",
                                    )
                                },
                            ) { Icon(Icons.Filled.Upgrade, contentDescription = "升级全部") }
                        },
                    )
                },
            ) { pad ->
                // arixSafeBottom：底部让开导航栏/手势条，否则最后一行列表被系统栏盖住
                Column(Modifier.padding(pad).fillMaxSize().arixSafeSides().arixSafeBottom()) {
                    if (!installedOk) {
                        EnvNotReady()
                        return@Column
                    }

                    // 小屏放不下带图标的大 Tab，用紧凑文字页签
                    SecondaryTabRow(
                        selectedTabIndex = tab.ordinal,
                        containerColor = Color.Transparent,
                    ) {
                        Tab.entries.forEach { t ->
                            Tab(
                                selected = tab == t,
                                onClick = { tab = t },
                                text = { Text(t.label, style = MaterialTheme.typography.labelLarge) },
                            )
                        }
                    }

                    // 列表区垫一层半透的品牌深色底：包名/版本等近白文字始终落在干净深色上
                    // （"深色纯净底 + 近白字"），又留 0.55 透度让壁纸隐约透出；顶栏那条玻璃更透，成层次。
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .background(MaterialTheme.colorScheme.background.copy(alpha = 0.55f))
                    ) {
                    // 页签内容横滑切换：页签是并排的，内容也横向走才对得上"左右两个页签"的空间关系。
                    // 方向由 ordinal 大小定，与主 App 换页同一套（新页整幅滑入、旧页反向半程 + 缩 0.92 + 淡出）。
                    AnimatedContent(
                        targetState = tab,
                        transitionSpec = {
                            val dir = if (targetState.ordinal > initialState.ordinal) 1 else -1
                            (slideInHorizontally(ArixMotion.page()) { w -> dir * w } +
                                fadeIn(ArixMotion.fade())) togetherWith
                                (slideOutHorizontally(ArixMotion.page()) { w -> -dir * w / 2 } +
                                    scaleOut(ArixMotion.page(), targetScale = 0.92f) +
                                    fadeOut(ArixMotion.fade()))
                        },
                        label = "pkgTab",
                    ) { current ->
                        when (current) {
                            Tab.INSTALLED -> InstalledTab(
                                list = installed,
                                error = listError,
                                filter = filter,
                                onFilter = { filter = it },
                                sortBy = sortBy,
                                onSort = { sortBy = it },
                                loading = loadingList,
                                busy = consoleRunning,
                                onRemove = { p ->
                                    runWithConsole("卸载 ${p.name}", "apt-get remove -y ${shellQuote(p.name)}")
                                },
                            )

                            Tab.SEARCH -> SearchTab(
                                query = query,
                                onQuery = { query = it },
                                onSubmit = { doSearch() },
                                searching = searching,
                                results = results,
                                note = searchNote,
                                installedNames = installedNames,
                                busy = consoleRunning,
                                onInstall = { name ->
                                    runWithConsole("安装 $name", "apt-get install -y ${shellQuote(name)}")
                                },
                            )

                            Tab.COMMON -> CommonTab(
                                installedNames = installedNames,
                                busy = consoleRunning,
                                onInstall = { name ->
                                    runWithConsole("安装 $name", "apt-get install -y ${shellQuote(name)}")
                                },
                            )
                        }
                    }
                    }   // 关闭列表区深色底 Box
                }
            }

            consoleTitle?.let { title ->
                ConsoleDialog(
                    title = title,
                    text = consoleText,
                    running = consoleRunning,
                    onCancel = { consoleJob?.cancel() },
                    onClose = { consoleTitle = null; consoleText = "" },
                )
            }
        }
      }
    }
}

// ============================================================
// 各页签
// ============================================================

@Composable
private fun EnvNotReady() {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(
            Icons.Filled.ErrorOutline,
            contentDescription = null,
            modifier = Modifier.size(40.dp),
            tint = MaterialTheme.colorScheme.error,
        )
        Spacer(Modifier.height(12.dp))
        Text("终端环境尚未安装", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            "请先打开终端页完成环境安装，装好后再回来管理软件包。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun InstalledTab(
    list: List<InstalledPkg>,
    error: String?,
    filter: String,
    onFilter: (String) -> Unit,
    sortBy: SortBy,
    onSort: (SortBy) -> Unit,
    loading: Boolean,
    busy: Boolean,
    onRemove: (InstalledPkg) -> Unit,
) {
    val shown = remember(list, filter, sortBy) {
        val f = filter.trim().lowercase()
        list.asSequence()
            .filter { f.isEmpty() || it.name.lowercase().contains(f) }
            .sortedWith(
                if (sortBy == SortBy.NAME) compareBy { it.name }
                else compareByDescending { it.sizeKb },
            )
            .toList()
    }
    var confirm by remember { mutableStateOf<InstalledPkg?>(null) }

    Column(Modifier.fillMaxSize()) {
        SearchField(filter, onFilter, "过滤已装包", onSubmit = {})
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                when {
                    loading -> "读取中…"
                    error != null -> error
                    else -> "${shown.size} 个包"
                },
                style = MaterialTheme.typography.labelMedium,
                // 失败要显眼一点，别和普通计数一个颜色被当成"就是 0 个包"
                color = if (error != null) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            // 排序切换：一个按钮两态，小屏上比一排 chip 省地方
            TextButton(onClick = { onSort(if (sortBy == SortBy.NAME) SortBy.SIZE else SortBy.NAME) }) {
                Icon(Icons.AutoMirrored.Filled.Sort, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(
                    if (sortBy == SortBy.NAME) "按名字" else "按大小",
                    style = MaterialTheme.typography.labelMedium,
                )
            }
        }
        // 加载条只在首次拉列表时出现，一出一进都是整条高度，展开动画免得列表猛地一跳
        AnimatedVisibility(
            visible = loading && list.isEmpty(),
            enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
            exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
        ) { ArixLinearIndeterminate(Modifier.fillMaxWidth()) }
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(shown, key = { it.name }, contentType = { "installed" }) { p ->
                Column(Modifier.animateItem()) {   // 过滤/换排序时条目重排，让它们滑过去
                    PkgRow(
                        title = p.name,
                        subtitle = remember(p) { "${p.version}  ·  ${formatKb(p.sizeKb)}" },
                        trailing = {
                            IconButton(enabled = !busy, onClick = { confirm = p }) {
                                Icon(
                                    Icons.Filled.DeleteOutline,
                                    contentDescription = "卸载",
                                    tint = MaterialTheme.colorScheme.error,
                                )
                            }
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }

    confirm?.let { p ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            icon = { Icon(Icons.Filled.DeleteOutline, contentDescription = null) },
            title = { Text("卸载 ${p.name}？", style = MaterialTheme.typography.titleSmall) },
            text = {
                Text(
                    "将执行 apt-get remove -y ${p.name}，依赖它的包可能一并被移除。",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = { TextButton(onClick = { confirm = null; onRemove(p) }) { Text("卸载") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("取消") } },
        )
    }
}

@Composable
private fun SearchTab(
    query: String,
    onQuery: (String) -> Unit,
    onSubmit: () -> Unit,
    searching: Boolean,
    results: List<FoundPkg>,
    note: String,
    installedNames: Set<String>,
    busy: Boolean,
    onInstall: (String) -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        SearchField(query, onQuery, "搜索可安装的包", onSubmit = onSubmit)
        // apt-cache search 在慢机上要好几秒，这条是用户唯一的"我点到了"凭据，必须真的在动
        AnimatedVisibility(
            visible = searching,
            enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
            exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
        ) { ArixLinearIndeterminate(Modifier.fillMaxWidth()) }
        AnimatedVisibility(
            visible = note.isNotEmpty(),
            enter = expandVertically(ArixMotion.fast()) + fadeIn(ArixMotion.fade()),
            exit = shrinkVertically(ArixMotion.fast()) + fadeOut(ArixMotion.fade()),
        ) {
            Text(
                note,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
            )
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            items(results, key = { it.name }, contentType = { "found" }) { p ->
                val has = p.name in installedNames
                Column(Modifier.animateItem()) {
                    PkgRow(
                        title = p.name,
                        subtitle = p.desc,
                        badge = if (has) "已装" else null,
                        trailing = {
                            IconButton(enabled = !busy && !has, onClick = { onInstall(p.name) }) {
                                Icon(
                                    if (has) Icons.Filled.CheckCircle else Icons.Filled.Download,
                                    contentDescription = if (has) "已安装" else "安装",
                                    tint = if (has) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurface,
                                )
                            }
                        },
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}

@Composable
private fun CommonTab(
    installedNames: Set<String>,
    busy: Boolean,
    onInstall: (String) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(12.dp)) {
        items(COMMON_PKGS, key = { it.first }, contentType = { "common" }) { (name, desc, icon) ->
            val has = name in installedNames
            // 装完 has 会翻面，卡片底色跟着变——补间一下，用户才知道刚那次安装生效在这一张上
            val cardBg by animateColorAsState(
                if (has) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                else MaterialTheme.colorScheme.surfaceContainer,
                ArixMotion.fast(), label = "commonCard",
            )
            Card(
                Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .animateItem()
                    .clickable(enabled = !busy && !has) { onInstall(name) },
                colors = CardDefaults.cardColors(containerColor = cardBg),
                shape = MaterialTheme.shapes.small,
            ) {
                Row(
                    Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(name, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            desc,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Icon(
                        if (has) Icons.Filled.CheckCircle else Icons.Filled.Download,
                        contentDescription = if (has) "已安装" else "安装",
                        tint = if (has) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

// ============================================================
// 小部件
// ============================================================

@Composable
private fun SearchField(
    value: String,
    onValue: (String) -> Unit,
    hint: String,
    onSubmit: () -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        placeholder = { Text(hint, style = MaterialTheme.typography.bodySmall) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyMedium,
        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null, modifier = Modifier.size(18.dp)) },
        trailingIcon = {
            if (value.isNotEmpty()) {
                IconButton(onClick = { onValue("") }) {
                    Icon(Icons.Filled.Close, contentDescription = "清空", modifier = Modifier.size(18.dp))
                }
            }
        },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { onSubmit() }),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** 列表行：小屏上尽量矮，主副两行 + 尾部一个够大的按钮。 */
@Composable
private fun PkgRow(
    title: String,
    subtitle: String,
    badge: String? = null,
    trailing: @Composable () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.bodyMedium,
                    // 主文字（包名 apt/bash/clang…）必须高对比：显式用 onSurface（深色下近白）。
                    // 原来没给色 → 继承默认 LocalContentColor（黑）→ 深色底上几乎隐形。
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (badge != null) {
                    Spacer(Modifier.width(6.dp))
                    Text(
                        badge,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier
                            .background(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.15f),
                                RoundedCornerShape(4.dp),
                            )
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            if (subtitle.isNotEmpty()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing()
    }
}

/**
 * 实时输出面板：等宽字体、自动滚到底、跑的时候可取消、跑完可关闭。
 * 不用 AlertDialog 的 text 槽（它不给滚动），自己搭一个带 verticalScroll 的框。
 */
@Composable
private fun ConsoleDialog(
    title: String,
    text: String,
    running: Boolean,
    onCancel: () -> Unit,
    onClose: () -> Unit,
) {
    val scroll = rememberScrollState()
    // 输出一变就滚到底：长任务时用户想看的永远是最新几行
    LaunchedEffect(text) { scroll.animateScrollTo(scroll.maxValue) }

    AlertDialog(
        // 跑着的时候不许点外面关掉：进程还在，关了就没人管了
        onDismissRequest = { if (!running) onClose() },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // 转圈用自绘的：M3 的 CircularProgressIndicator 走 infiniteRepeatable，
                // 手表上「动画缩放=0」时它是个**完全静止**的圈——而这里正是用户盯着等 apt 装完的地方，
                // 一个不转的圈会被直接读成"卡死了"。见 ArixMotion.rememberFramePhase。
                AnimatedVisibility(
                    visible = running,
                    enter = fadeIn(ArixMotion.fade()),
                    exit = fadeOut(ArixMotion.fade()),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ArixSpinner(size = 16.dp, strokeWidth = 2.dp)
                        Spacer(Modifier.width(8.dp))
                    }
                }
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        },
        text = {
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 320.dp)
                    // 控制台块用 inverseSurface：深色主题下它是浅的、浅色主题下是深的，
                    // 两边都能和对话框自身的面拉开层次；原来写死半透明黑，浅色主题下是一坨突兀的黑砖。
                    .background(MaterialTheme.colorScheme.inverseSurface, MaterialTheme.shapes.extraSmall)
                    .padding(8.dp)
                    .verticalScroll(scroll),
            ) {
                Text(
                    text,
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.inverseOnSurface,
                )
            }
        },
        confirmButton = {
            if (running) {
                TextButton(onClick = onCancel) {
                    Icon(Icons.Filled.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("取消")
                }
            } else {
                TextButton(onClick = onClose) { Text("关闭") }
            }
        },
    )
}

// ============================================================
// 命令与解析
// ============================================================

/**
 * 已装列表。用 dpkg-query 的自定义格式一次拿齐三项，制表符分隔——
 * 比解析 `dpkg -l` 的对齐表格稳得多（包名一长它就换行错列）。
 */
private val DPKG_LIST_CMD =
    "dpkg-query -W -f='\${Package}\\t\${Version}\\t\${Installed-Size}\\n'"

private fun parseInstalled(output: String): List<InstalledPkg> =
    output.lineSequence().mapNotNull { line ->
        val parts = line.split('\t')
        if (parts.size < 3) return@mapNotNull null
        val name = parts[0].trim()
        if (name.isEmpty() || name.contains(' ')) return@mapNotNull null  // 挡掉 linker 警告之类的杂行
        InstalledPkg(name, parts[1].trim(), parts[2].trim().toLongOrNull() ?: 0L)
    }.toList()

/** apt-cache search 一行长这样：`pkgname - 一句话简介`。 */
private fun parseSearch(output: String): List<FoundPkg> =
    output.lineSequence().mapNotNull { line ->
        val i = line.indexOf(" - ")
        if (i <= 0) return@mapNotNull null
        val name = line.substring(0, i).trim()
        if (name.isEmpty() || name.contains(' ')) return@mapNotNull null
        FoundPkg(name, line.substring(i + 3).trim())
    }.distinctBy { it.name }.toList()

/** 用户输入要进 shell，单引号包起来并转义内部单引号。 */
private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

private fun formatKb(kb: Long): String = when {
    kb <= 0L -> "-"
    kb < 1024 -> "$kb KB"
    kb < 1024 * 1024 -> String.format("%.1f MB", kb / 1024.0)
    else -> String.format("%.2f GB", kb / (1024.0 * 1024))
}
