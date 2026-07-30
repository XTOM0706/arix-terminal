package com.arix.terminal

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import com.arix.terminal.ui.ArixViewColors
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.screenFitInsetPx
import com.arix.terminal.ui.setupArixWindow
import com.arix.terminal.ui.startActivityAnimated
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 真·终端 Activity：Termux 官方 TerminalView + TerminalSession（跑 proot / userns / 系统 shell）。
 * 完整 VT/xterm 仿真：颜色、光标、全屏 TUI（vim/top/htop 都能画）。
 * 主 App 通过 Intent(com.arix.terminal/.TermActivity) 拉起；也可直接点终端 App 图标打开。
 *
 * **多会话**（2026-07-25 加）：一个 TerminalView + N 个 TerminalSession，顶部标签切换——
 * 和官方 Termux 同一套路（视图只有一个，切的是挂在上面的 session）。
 * 每个标签**记住自己是在哪个环境里起的**：可以左边 Termux 编译、右边 Ubuntu 跑服务、再来一个系统 shell 看日志。
 *
 * **环境切换即时生效**（修 bug）：会话的 argv 只在**起会话那一刻**读一次设置，所以以前在「运行环境」页
 * 切了容器、返回终端却还在旧容器里 —— 这不是切换没生效，是屏幕上那个会话根本没重开。
 * 现在每个会话记一个 [TerminalEnv.sessionSignature]，回到前台一比对，不一致就自动重开当前会话（见 [onResume]）。
 */
class TermActivity : Activity() {

    private companion object {
        const val PREFS = "term_ui"
        const val KEY_FONT = "font_sp"
        const val KEY_QUICKBAR = "quickbar_on"
        const val DEFAULT_FONT = 15
        const val MIN_FONT = 6      // 手表屏也要能看全 80 列
        const val MAX_FONT = 32
        const val MAX_TABS = 8      // 每个会话都是一棵 proot 进程树，手表上开太多纯属自找卡顿
    }

    /** 一个标签 = 一条会话 + 它出生时所在的环境。 */
    private class Tab(
        val session: TerminalSession,
        val envId: String,
        val label: String,
        /** 起会话那一刻的环境指纹；跟当前设置不一致就说明该重开了。 */
        val signature: String,
        /** 出生时刻：用来区分「用户敲了 exit」和「根本就没起来」，见 onSessionFinished。 */
        val bornMs: Long = System.currentTimeMillis(),
    )

    private lateinit var terminalView: TerminalView
    private lateinit var cursorOverlay: CursorOverlayView
    private lateinit var extraKeys: ExtraKeysView
    private lateinit var tabRow: LinearLayout
    private lateinit var quickBar: HorizontalScrollView
    private lateinit var quickRow: LinearLayout

    private val tabs = mutableListOf<Tab>()
    private var activeTab = -1
    private val current: Tab? get() = tabs.getOrNull(activeTab)

    /**
     * 终端内 `arix-env` 指令的宿主侧后端：盯共享目录里的 request 文件，收到 use/install/remove 就
     * 切/装/删环境，并在切换后回调这里重起交互会话（切根才生效）。onDestroy 注销别泄漏。
     */
    private var envControl: EnvControl? = null

    // 左侧抽屉导航（对齐主 App）：一个自绘 scrim + 面板叠在内容之上，避免 DrawerLayout 的 insets 纠缠。
    private lateinit var drawerPanel: LinearLayout
    private lateinit var scrim: View
    private var drawerOpen = false

    /** 字号（sp）。捏合改、记住，下次开终端保持。 */
    private var fontSize = DEFAULT_FONT

    private fun setFontSize(sp: Int) {
        if (sp == fontSize) return
        fontSize = sp
        terminalView.setTextSize(dp(sp))
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putInt(KEY_FONT, sp).apply()
    }

    private val ui = CoroutineScope(Dispatchers.Main + SupervisorJob())

    /** 顶栏/状态文字的配色。跟随系统深浅色 + Monet，只能运行时取（见 ui/ArixTheme.kt）。 */
    private lateinit var colors: ArixViewColors

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        colors = ArixViewColors.of(this)
        fontSize = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_FONT, DEFAULT_FONT)
            .coerceIn(MIN_FONT, MAX_FONT)
        requestStorageIfNeeded()

        val root = FrameLayout(this)
        terminalView = TerminalView(this, null).apply {
            // 代码 new 出来的 View 必须显式可获焦（Termux 原本在 XML 里设），否则触摸模式拿不到焦点=打不了字
            isFocusable = true
            isFocusableInTouchMode = true
            setTextSize(dp(fontSize))
            setTerminalViewClient(viewClient)
            keepScreenOn = true
            TermInputPrefs.applyTo(this@TermActivity, this)   // 软键盘长按退格连删（vendor patch #2）
        }
        // 动画光标浮层盖在字符矩阵之上（vendor 那份光标由 setCursorHidden 让位，见 CursorOverlayView）
        cursorOverlay = CursorOverlayView(this)
        val termHolder = FrameLayout(this).apply {
            addView(terminalView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(cursorOverlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        extraKeys = ExtraKeysView(this).apply {
            attach(terminalView)
            onToggleKeyboard = { toggleKeyboard() }
            onFontStep = { d -> setFontSize((fontSize + d).coerceIn(MIN_FONT, MAX_FONT)) }
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(topBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(termHolder, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        column.addView(buildQuickBar(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        column.addView(extraKeys, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(column, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        buildDrawerOverlay(root)   // 抽屉叠在内容之上（初始隐藏）；放在 applyWindowInsets 前，让 inset 监听首帧就能给面板顶部让位
        applyWindowInsets(root, column)

        val status = TextView(this).apply {
            text = "正在准备终端环境（首次会解压运行时，请稍候）…"
            setPadding(48, 80, 48, 48)
            setTextColor(colors.onSurface)
        }
        root.addView(status)
        setContentView(root)

        ui.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
                    if (!TerminalEnv.isInstalled(this@TermActivity)) TerminalEnv.install(this@TermActivity) {}
                    TerminalEnv.ensureQuietEnv(this@TermActivity)   // 老环境也补上消噪（幂等）
                    TerminalEnv.isInstalled(this@TermActivity)
                } catch (_: Throwable) { false }
            }
            root.removeView(status)
            if (!ok) {
                root.addView(TextView(this@TermActivity).apply {
                    text = "终端环境准备失败（缺 bootstrap 资产或解压出错）。"
                    setPadding(48, 80, 48, 48)
                    setTextColor(colors.onSurface)
                })
                return@launch
            }
            // 先套美化再起会话：配色是 vendor 的静态默认表，会话建起来时就该是最终值。
            refreshStyle()
            // arix-env：装脚本进当前环境（幂等）→ 起宿主监听（写 state / 盯 request）
            envControl = EnvControl(applicationContext, ui) { id -> restartSession(id) }.also {
                it.ensureScriptForActive()
                it.start()
            }
            openTab(EnvRegistry.activeEnv(this@TermActivity))
            CursorPrefs.applyTo(this@TermActivity, cursorOverlay)
            terminalView.requestFocus()
            showKeyboard()
        }
    }

    // ============================================================
    // 会话（标签）管理
    // ============================================================
    /** 起一条新会话并切过去。[envId] 只用于显示与记账，真正的 argv 仍按「当前激活环境」构造。 */
    private fun openTab(envId: String) {
        if (tabs.size >= MAX_TABS) {
            toast("最多同时开 $MAX_TABS 个会话")
            return
        }
        // argv/env/指纹都要摸磁盘（探 shell、lstat rootfs、探 su）。起会话本身必须在主线程做
        // （TerminalSession 要挂到 View 上），所以只把「算参数」这段挪到 IO，算完再回来建会话。
        ui.launch {
            data class Launch(val argv: Array<String>, val env: Array<String>, val sig: String)
            val l = withContext(Dispatchers.IO) {
                Launch(
                    TerminalEnv.buildLaunchArgv(this@TermActivity, interactive = true, command = null).toTypedArray(),
                    TerminalEnv.buildEnv(this@TermActivity, interactive = true).map { "${it.key}=${it.value}" }.toTypedArray(),
                    TerminalEnv.sessionSignature(this@TermActivity),
                )
            }
            val s = TerminalSession(l.argv[0], filesDir.absolutePath, l.argv, l.env, 2000, sessionClient)
            tabs.add(Tab(s, envId, shortLabel(envId), l.sig))
            switchTo(tabs.size - 1)
            rebuildTabs()
            rebuildQuickCmds()
        }
    }

    private fun switchTo(index: Int) {
        val t = tabs.getOrNull(index) ?: return
        activeTab = index
        terminalView.attachSession(t.session)
        cursorOverlay.attach(terminalView)
        CursorPrefs.applyTo(this, cursorOverlay)
        terminalView.onScreenUpdated()
        rebuildTabs()
        rebuildQuickCmds()
    }

    private fun closeTab(index: Int) {
        val t = tabs.getOrNull(index) ?: return
        runCatching { t.session.finishIfRunning() }
        tabs.removeAt(index)
        if (tabs.isEmpty()) { finish(); return }
        switchTo(index.coerceAtMost(tabs.size - 1))
    }

    /**
     * arix-env `use`（或图形页切环境）触发的会话重起——**切根只对新会话生效**，
     * 所以必须把当前这条换掉，不能只改 prefs。旧会话先 finish 干净别泄漏，脚本先装进新环境。
     */
    private fun restartSession(newEnvId: String) {
        ui.launch {
            envControl?.ensureScriptForActive()          // 新环境也要有 arix-env
            val idx = activeTab
            if (idx >= 0 && idx < tabs.size) {
                runCatching { tabs[idx].session.finishIfRunning() }
                tabs.removeAt(idx)
            }
            refreshStyle()
            openTab(newEnvId)
            terminalView.requestFocus()
            toast("已切换到 ${EnvRegistry.labelOf(this@TermActivity, newEnvId)}（已重开会话）")
        }
    }

    /** 标签上的短名。`EnvRegistry.spec()` 要解一遍自定义镜像的 JSON，缓存一份别反复解。 */
    private val labelCache = HashMap<String, String>()

    private fun shortLabel(envId: String): String = labelCache.getOrPut(envId) {
        when (envId) {
            EnvRegistry.TERMUX -> "Termux"
            EnvRegistry.SYSTEM -> "系统"
            else -> EnvRegistry.spec(this, envId)?.label?.substringBefore(' ') ?: envId
        }
    }

    /**
     * 重读 ~/.termux 下的配色/字体并应用。
     *
     * 官方 Termux 靠 `termux-reload-settings` 广播热重载，那条广播是发给 com.termux 的、对我们无效；
     * 这里改成「回到前台就重读」——用户装完美化包多半是切出去再切回来，成本只有两次小文件 IO，
     * 不值得为它另造一套广播/FileObserver 机制。
     */
    private suspend fun refreshStyle() {
        val style = TermuxStyle.load(this)
        TermuxStyle.apply(terminalView, style)
    }

    /**
     * 回到前台：① 重读配色字体 ② **比对环境指纹**——用户可能刚在「运行环境」/「外观」页
     * 切了容器、换了后端或 shell，那当前这条会话就已经过期了，自动重开一条新的。
     */
    override fun onResume() {
        super.onResume()
        // 主动告知更新：开 App 时顺手查一次（内部一天最多一次），有新版才发通知。
        // 放最前面且完全不阻塞——它失败与否跟终端能不能用没有任何关系。
        ui.launch {
            withContext(Dispatchers.IO) {
                runCatching { OtaUpdater.notifyIfUpdate(this@TermActivity, System.currentTimeMillis()) }
            }
        }
        val t = current
        if (t != null) {
            ui.launch { refreshStyle() }
            CursorPrefs.applyTo(this, cursorOverlay)
            // 输入法那条开关改了要让 IME 重新建连接才读得到新的 InputConnection
            TermInputPrefs.applyTo(this, terminalView)
            runCatching {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).restartInput(terminalView)
            }
            // 环境指纹要读 passwd / lstat rootfs / 探 su —— **都是磁盘 IO，不能放在 onResume 的主线程上**
            // （回到页面这一帧本来就最紧张）。放 IO 算完再回主线程比对；差一帧才重开会话，用户无感。
            //
            // **只在这条标签就是当前激活环境时才比**：指纹算的是「全局激活环境」，而新建标签会
            // setActiveEnv。不加这个条件的话，「Termux 标签跑着编译 → 新建一个 Ubuntu 标签 →
            // 点回 Termux 标签 → 切出去再回来」就会把还在编译的 Termux 标签当成「环境变了」重开掉。
            ui.launch {
                val active = EnvRegistry.activeEnv(this@TermActivity)
                if (t.envId != active) return@launch          // 这条标签本来就不是当前环境，别碰它
                val now = withContext(Dispatchers.IO) { TerminalEnv.sessionSignature(this@TermActivity) }
                if (now != t.signature && current === t) restartSession(active)
            }
        }
        // 回前台刷一次环境状态：用户可能刚在图形「运行环境」页装/切过，让 arix-env list 读到最新。
        envControl?.refreshState()
    }

    // ============================================================
    // 顶栏 + 标签条
    // ============================================================
    /**
     * 顶部细条：☰ 菜单 + 会话标签（可横滑）+ 新建。做得很矮——手表屏高度金贵，终端本身才是主角。
     */
    private fun topBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        setBackgroundColor(colors.background)
        setPadding(dp(4), dp(2), dp(4), dp(2))
        addView(iconButton(R.drawable.ic_menu) { openDrawer() })
        tabRow = LinearLayout(this@TermActivity).apply { orientation = LinearLayout.HORIZONTAL }
        addView(
            HorizontalScrollView(this@TermActivity).apply {
                isHorizontalScrollBarEnabled = false
                isFocusable = false
                addView(tabRow)
            },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        addView(textButton("＋") { promptNewTab() })
        addView(textButton("⚡") { toggleQuickBar() })
    }

    private fun rebuildTabs() {
        if (!::tabRow.isInitialized) return
        tabRow.removeAllViews()
        tabs.forEachIndexed { i, t ->
            val sel = i == activeTab
            tabRow.addView(TextView(this).apply {
                text = t.label
                textSize = 12f
                maxLines = 1
                isFocusable = false
                setTextColor(if (sel) colors.onSecondaryContainer else colors.onSurfaceVariant)
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    // 注意用 this@TermActivity.colors：GradientDrawable 自己有个 getColors()，直接写 colors 会撞上它
                    setColor(if (sel) this@TermActivity.colors.secondaryContainer else android.graphics.Color.TRANSPARENT)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(dp(2), 0, dp(2), 0) }
                setOnClickListener { if (i != activeTab) switchTo(i) }
                setOnLongClickListener { confirmCloseTab(i); true }
            })
        }
    }

    private fun confirmCloseTab(index: Int) {
        val t = tabs.getOrNull(index) ?: return
        android.app.AlertDialog.Builder(this)
            .setTitle("关闭会话「${t.label}」？")
            .setMessage("里面正在跑的东西会被结束。")
            .setPositiveButton("关闭") { _, _ -> closeTab(index) }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 新建会话：先问在哪个环境里开（选完顺手把它设为当前环境，argv 才会照它构造）。 */
    private fun promptNewTab() {
        val ids = buildList {
            add(EnvRegistry.TERMUX)
            add(EnvRegistry.SYSTEM)
            addAll(EnvRegistry.installedDistros(this@TermActivity))
        }
        val names = ids.map { EnvRegistry.labelOf(this, it) }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("在哪个环境开新会话")
            .setItems(names) { _, which ->
                val id = ids[which]
                EnvRegistry.setActiveEnv(this, id)
                ui.launch {
                    envControl?.ensureScriptForActive()
                    openTab(id)
                    terminalView.requestFocus()
                }
            }
            .show()
    }

    // ============================================================
    // 快捷命令条
    // ============================================================
    private fun buildQuickBar(): HorizontalScrollView {
        quickRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        quickBar = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFocusable = false
            setBackgroundColor(colors.background)
            addView(quickRow)
            visibility = if (getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_QUICKBAR, false))
                View.VISIBLE else View.GONE
        }
        return quickBar
    }

    private fun toggleQuickBar() {
        val on = quickBar.visibility != View.VISIBLE
        quickBar.visibility = if (on) View.VISIBLE else View.GONE
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_QUICKBAR, on).apply()
        if (on) rebuildQuickCmds()
    }

    /** 命令按环境走（在 Alpine 里给 apt-get 是没意义的，见 [QuickCmds.defaults]）。 */
    private fun rebuildQuickCmds() {
        if (!::quickRow.isInitialized || quickBar.visibility != View.VISIBLE) return
        quickRow.removeAllViews()
        val envId = current?.envId ?: EnvRegistry.activeEnv(this)
        QuickCmds.forEnv(this, envId).forEach { c ->
            quickRow.addView(textButton(c.label) { sendCommand(c.command, c.run) })
        }
        quickRow.addView(textButton("⋯") {
            startActivityAnimated(Intent(this, TermSettingsActivity::class.java))
        })
    }

    /** 往当前会话塞命令。[run]=false 只填不回车，危险命令留给用户自己确认。 */
    private fun sendCommand(cmd: String, run: Boolean) {
        val s = current?.session ?: return
        s.write(if (run) cmd + "\r" else cmd)
        terminalView.requestFocus()
        cursorOverlay.poke()
    }

    // ============================================================
    // 让位 / 抽屉 / 手势（与改版前一致）
    // ============================================================
    /**
     * 全屏让位。
     *
     * **横向/顶部：只吃 systemBars 与 displayCutout，故意不碰 IME**。挖孔那份必须算进来：
     * 终端是等宽字符矩阵，挖孔切掉的不是"一点边距"而是**整列字符**，而 VT 内容是不换行重排的，
     * 切掉就是看不见。圆屏再额外内缩一圈（[screenFitInsetPx]），否则四角的字被表圈吃掉。
     *
     * **底部：只有额外按键条(extraKeys)单独吃 IME**，取 `ime` 与 `systemBars` 的较大值当底部内边距；
     * column 整体底部不再吃 systemBars（挪给按键条），终端字符矩阵按 weight 自然填充、绝不额外补 ime。
     * 详见改版前的长注释：本模块 edge-to-edge 关掉了 adjustResize，键盘直接盖内容，必须自己吃 ime。
     */
    private fun applyWindowInsets(root: FrameLayout, column: LinearLayout) {
        val round = screenFitInsetPx(this)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(androidx.core.view.WindowInsetsCompat.Type.ime())
            column.setPadding(bars.left + round, bars.top, bars.right + round, 0)
            if (::extraKeys.isInitialized) {
                extraKeys.setPadding(
                    extraKeys.paddingLeft, extraKeys.paddingTop, extraKeys.paddingRight,
                    maxOf(ime.bottom, bars.bottom),
                )
            }
            if (::drawerPanel.isInitialized) drawerPanel.setPadding(bars.left + round, bars.top, 0, dp(12))
            insets
        }
    }

    private fun iconButton(iconRes: Int, onClick: () -> Unit): android.widget.ImageButton =
        android.widget.ImageButton(this).apply {
            setImageResource(iconRes)
            imageTintList = android.content.res.ColorStateList.valueOf(colors.onSurface)
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(this@TermActivity.colors.surfaceContainerHigh)
            }
            val s = dp(34)
            layoutParams = LinearLayout.LayoutParams(s, s)
            setPadding(dp(7), dp(7), dp(7), dp(7))
            isFocusable = false          // 别跟 TerminalView 抢焦点
            setOnClickListener { onClick() }
            pressScale()
        }

    private fun textButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 13f
            maxLines = 1
            isFocusable = false
            setTextColor(colors.onSurface)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(this@TermActivity.colors.surfaceContainerHigh)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(dp(3), dp(2), dp(3), dp(2)) }
            setOnClickListener { onClick() }
            pressScale()
        }

    /** 按下缩一点点：即时设值而非补间，动画缩放=0 的机器上照样看得见（同 ExtraKeysView 的做法）。 */
    private fun View.pressScale() = setOnTouchListener { v, e ->
        when (e.action) {
            MotionEvent.ACTION_DOWN -> { v.scaleX = 0.94f; v.scaleY = 0.94f }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { v.scaleX = 1f; v.scaleY = 1f }
        }
        false
    }

    // ---- 左侧抽屉 ----
    private fun drawerWidthPx(): Int =
        (resources.displayMetrics.widthPixels * 0.80f).toInt().coerceAtMost(dp(320))

    private fun buildDrawerOverlay(root: FrameLayout) {
        scrim = View(this).apply {
            setBackgroundColor(0x99000000.toInt())
            visibility = View.GONE
            alpha = 0f
            setOnClickListener { closeDrawer() }
        }
        root.addView(scrim, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        drawerPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            elevation = dp(10).toFloat()
            val r = dp(20).toFloat()
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(this@TermActivity.colors.surface)
                // 只圆右侧两角（对齐主 App 抽屉 topEnd/bottomEnd）
                cornerRadii = floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
            }
            visibility = View.GONE
            setPadding(0, 0, 0, dp(12))
            addView(TextView(this@TermActivity).apply {
                text = "Arix 终端"
                setTextColor(this@TermActivity.colors.primary)
                textSize = 18f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(dp(18), dp(16), dp(18), dp(12))
            })
            // 顺序与 TermDest 一致（2026-07-25 重新归类）：终端 → 运行环境 → 软件包 → 文件 → 个性化
            addView(navRow("终端", R.drawable.ic_nav_terminal, current = true) { closeDrawer() })
            addView(navRow("运行环境", R.drawable.ic_nav_env, current = false) {
                closeDrawer(); startActivityAnimated(Intent(this@TermActivity, EnvActivity::class.java))
            })
            addView(navRow("软件包", R.drawable.ic_nav_packages, current = false) {
                closeDrawer(); startActivityAnimated(Intent(this@TermActivity, PkgActivity::class.java))
            })
            addView(navRow("文件", R.drawable.ic_nav_folder, current = false) {
                closeDrawer(); startActivityAnimated(Intent(this@TermActivity, FilesActivity::class.java))
            })
            addView(navRow("个性化", R.drawable.ic_nav_appearance, current = false) {
                closeDrawer(); startActivityAnimated(Intent(this@TermActivity, TermSettingsActivity::class.java))
            })
        }
        drawerPanel.translationX = -drawerWidthPx().toFloat()
        root.addView(drawerPanel, FrameLayout.LayoutParams(
            drawerWidthPx(), ViewGroup.LayoutParams.MATCH_PARENT, android.view.Gravity.START))
    }

    /**
     * 抽屉一行 —— 逐样照主 App NavItem：**纯描边灰图标 + 文字，无色块底座**；选中才铺 secondaryContainer 圆角底。
     */
    private fun navRow(label: String, iconRes: Int, current: Boolean, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            val hm = dp(12)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(hm, dp(1), hm, dp(1)) }
            setPadding(dp(16), dp(10), dp(16), dp(10))
            isClickable = true
            isFocusable = false
            if (current) background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(this@TermActivity.colors.secondaryContainer)
            }
            val iconTint = if (current) this@TermActivity.colors.onSecondaryContainer else this@TermActivity.colors.onSurfaceVariant
            addView(android.widget.ImageView(this@TermActivity).apply {
                setImageResource(iconRes)
                imageTintList = android.content.res.ColorStateList.valueOf(iconTint)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                val s = dp(24)
                layoutParams = LinearLayout.LayoutParams(s, s)
            })
            addView(TextView(this@TermActivity).apply {
                text = label
                setTextColor(if (current) this@TermActivity.colors.onSecondaryContainer else this@TermActivity.colors.onSurface)
                textSize = 15f
                setPadding(dp(16), 0, 0, 0)
            })
            setOnClickListener { onClick() }
            pressScale()
        }

    private fun openDrawer() {
        if (drawerOpen) return
        drawerOpen = true
        // 抽屉出来时收掉软键盘，别让键盘盖住抽屉
        runCatching {
            (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
                .hideSoftInputFromWindow(terminalView.windowToken, 0)
        }
        animateDrawer(true)
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        animateDrawer(false)
    }

    /**
     * 用 Choreographer 逐帧驱动滑动，而不是 ViewPropertyAnimator/ValueAnimator——后两者都吃系统
     * 「动画时长缩放」，手表上常被设为 0，抽屉就会瞬跳不滑（本项目一贯用 withFrameNanos 手推的道理）。
     */
    private fun animateDrawer(open: Boolean) {
        if (!::drawerPanel.isInitialized) return
        val w = drawerWidthPx()
        val from = drawerPanel.translationX
        val to = if (open) 0f else -w.toFloat()
        if (open) { drawerPanel.visibility = View.VISIBLE; scrim.visibility = View.VISIBLE }
        val startNs = System.nanoTime(); val durMs = 220f
        android.view.Choreographer.getInstance().postFrameCallback(object : android.view.Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val t = (((System.nanoTime() - startNs) / 1_000_000f) / durMs).coerceIn(0f, 1f)
                val e = 1f - (1f - t) * (1f - t)   // ease-out
                drawerPanel.translationX = from + (to - from) * e
                scrim.alpha = if (open) e else (1f - e)
                if (t < 1f) android.view.Choreographer.getInstance().postFrameCallback(this)
                else if (!open) { drawerPanel.visibility = View.GONE; scrim.visibility = View.GONE }
            }
        })
    }

    @Suppress("DEPRECATION", "MissingSuperCall")
    override fun onBackPressed() {
        if (drawerOpen) { closeDrawer(); return }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /**
     * 共享目录（~/shared ↔ /sdcard/Arix/shared）要存储权限才建得出来。
     * 拒绝了也不拦着用终端——只是那个目录不出现，其余照常。
     */
    private fun requestStorageIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return
        val perm = android.Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            runCatching { requestPermissions(arrayOf(perm), 1001) }
        }
    }

    private fun showKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }

    /** 按键条上的「⌨」：软键盘收起时叫出来、开着就收掉（手表屏小，留给 TUI 看内容）。 */
    private fun toggleKeyboard() {
        terminalView.requestFocus()
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .toggleSoftInput(InputMethodManager.SHOW_IMPLICIT, InputMethodManager.HIDE_IMPLICIT_ONLY)
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    /**
     * 摸屏幕就给光标浮层踢一下。
     * 光标是独立的一层，TerminalView 因滚动而重绘时不会带上它；靠这里在滑动/惯性期间保持跟随。
     */
    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (::cursorOverlay.isInitialized) cursorOverlay.poke()
        return super.dispatchTouchEvent(ev)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** 主 App 用 Intent 拉起终端时，退出也该顺着同一条转场滑回去。 */
    override fun finish() {
        super.finish()
        applyCloseTransition()
    }

    override fun onDestroy() {
        tabs.forEach { runCatching { it.session.finishIfRunning() } }
        tabs.clear()
        envControl?.stop()          // 注销 FileObserver，别泄漏
        envControl = null
        ui.cancel()
        super.onDestroy()
    }

    // ---- TerminalSession 回调（多数无操作；剪贴板/刷新要接）----
    private val sessionClient = object : TerminalSessionClient {
        override fun onTextChanged(changedSession: TerminalSession) {
            // 只有当前显示的这条会话才触发重绘；后台标签照跑不占 UI
            if (current?.session === changedSession) {
                terminalView.onScreenUpdated()
                cursorOverlay.poke()
            }
        }
        override fun onTitleChanged(changedSession: TerminalSession) {}
        override fun onSessionFinished(finishedSession: TerminalSession) {
            val idx = tabs.indexOfFirst { it.session === finishedSession }
            if (idx < 0) return
            val t = tabs[idx]
            runOnUiThread {
                // 刚起来就没了 = 根本没起成（su 被拒、二进制缺失、rootfs 坏了…）。
                // 这时候**绝不能**顺手关掉标签/Activity —— 那样屏幕一闪就没了，错误输出用户一眼都看不到。
                if (System.currentTimeMillis() - t.bornMs < 2000) {
                    toast("会话没能起来，错误输出留在屏幕上；长按标签可关闭")
                    return@runOnUiThread
                }
                // 正常退出（用户敲了 exit）：收掉这个标签，最后一个也退了就关终端，符合直觉。
                closeTab(idx)
            }
        }
        override fun onCopyTextToClipboard(session: TerminalSession, text: String?) {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("terminal", text ?: ""))
        }
        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this@TermActivity)?.toString()
            if (!t.isNullOrEmpty()) current?.session?.write(t)
        }
        override fun onBell(session: TerminalSession) {}
        override fun onColorsChanged(session: TerminalSession) {}
        override fun onTerminalCursorStateChange(state: Boolean) {}
        override fun setTerminalShellPid(session: TerminalSession, pid: Int) {}
        override fun getTerminalCursorStyle(): Int? = null
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }

    // ---- TerminalView 回调（手势/按键；用默认行为即可）----
    private val viewClient = object : TerminalViewClient {
        /**
         * 双指捏合改字号。
         *
         * 这里的返回值语义很反直觉，之前就是栽在这上面导致"缩放完全没反应"：
         * vendor 侧是 `mScaleFactor *= scale; mScaleFactor = mClient.onScale(mScaleFactor)`
         * ——传进来的是**累计**倍率，返回值会被写回累计器。
         * ScaleGestureDetector 每帧只报 1.01~1.05 这种极小增量，所以必须让累计器**攒着**
         * （落在死区内就原样返回 scale），攒过 ±10% 才改一档字号并返回 1f 复位。
         */
        override fun onScale(scale: Float): Float {
            if (scale < 0.9f || scale > 1.1f) {
                setFontSize((fontSize + if (scale > 1f) 1 else -1).coerceIn(MIN_FONT, MAX_FONT))
                return 1f       // 已消费这一档，累计器复位重新攒
            }
            return scale        // 死区内继续累计，别打回 1
        }
        override fun onSingleTapUp(e: MotionEvent?) { showKeyboard(); cursorOverlay.poke() }
        override fun shouldBackButtonBeMappedToEscape(): Boolean = false
        override fun shouldEnforceCharBasedInput(): Boolean = true
        override fun shouldUseCtrlSpaceWorkaround(): Boolean = false
        override fun isTerminalViewSelected(): Boolean = true
        override fun copyModeChanged(copyMode: Boolean) {}
        override fun onKeyDown(keyCode: Int, e: KeyEvent?, session: TerminalSession?): Boolean = false
        override fun onKeyUp(keyCode: Int, e: KeyEvent?): Boolean = false
        override fun onLongPress(event: MotionEvent?): Boolean = false
        // 粘滞修饰键来自额外按键条（IME 敲进来的字符也会读这里）。
        // 用 isInitialized 兜住：viewClient 在 extraKeys 构造之前就装给了 TerminalView。
        override fun readControlKey(): Boolean = if (::extraKeys.isInitialized) extraKeys.consumeCtrl() else false
        override fun readAltKey(): Boolean = if (::extraKeys.isInitialized) extraKeys.consumeAlt() else false
        override fun readShiftKey(): Boolean = false
        override fun readFnKey(): Boolean = false
        override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean = false
        override fun onEmulatorSet() {}
        override fun logError(tag: String?, message: String?) {}
        override fun logWarn(tag: String?, message: String?) {}
        override fun logInfo(tag: String?, message: String?) {}
        override fun logDebug(tag: String?, message: String?) {}
        override fun logVerbose(tag: String?, message: String?) {}
        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {}
        override fun logStackTrace(tag: String?, e: Exception?) {}
    }
}
