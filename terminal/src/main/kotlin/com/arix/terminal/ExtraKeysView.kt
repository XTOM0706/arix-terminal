package com.arix.terminal

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import com.arix.terminal.ui.ArixViewColors
import com.termux.terminal.KeyHandler
import com.termux.view.TerminalView

/**
 * 额外按键条 —— 对齐 Termux 的手感（真机反馈"没 Termux 实用"后重做）。
 *
 * 与上一版的差别，逐条都是被吐槽的点：
 *  - **两行**（Termux 就是两行）：第一行修饰键与常用控制键，第二行方向键与符号，不用横滑找键；
 *    仍各自可横向滚动，窄表盘也放得下。
 *  - **长按弹备用键**：一个键位承载多个键（如 `-` 长按出 `_` `=` `+`，方向键长按出 HOME/END/PGUP/PGDN，
 *    ESC 长按出 F1–F12），键数不膨胀但都够得着。
 *  - **方向键/退格长按连发**：TUI 里挪光标、删一串字符不用狂点。
 *  - **整条可收起**：TUI 全屏时（vim/htop）按 ▾ 收起把屏幕还给内容。
 *
 * CTRL/ALT 仍是粘滞键：点一下管一个字符、长按锁定；由 [TerminalViewClient.readControlKey] 读走，
 * 所以 IME 敲进来的字符也吃得到（vendor 未改，是 TerminalView.inputCodePoint 本来就 OR 了这个读取）。
 */
class ExtraKeysView(context: Context) : LinearLayout(context) {

    private var terminalView: TerminalView? = null

    private var ctrlArmed = false
    private var ctrlLocked = false
    private var altArmed = false
    private var altLocked = false

    private lateinit var ctrlBtn: TextView
    private lateinit var altBtn: TextView

    /**
     * 配色现在跟随系统深浅色 + Monet，编译期定不下来，只能构造时按 Context 现取一份。
     * 系统切深浅色会重建 Activity，这个 View 也跟着重建，所以取一次就够。
     */
    private val palette = ArixViewColors.of(context)

    private val row1 = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val row2 = LinearLayout(context).apply { orientation = HORIZONTAL }
    private val body = LinearLayout(context).apply { orientation = VERTICAL }
    private val row1Holder = scroller(row1)
    private val row2Holder = scroller(row2)

    /** 点「⌨」时切软键盘，由 Activity 提供。 */
    var onToggleKeyboard: (() -> Unit)? = null

    /**
     * 字号加减（参数是增量 sp）。手表屏上双指捏合几乎没法做——两根手指按下去就把屏幕盖住了，
     * 所以捏合之外必须有一个"点得到"的入口，否则字号功能等于不存在。
     */
    var onFontStep: ((Int) -> Unit)? = null

    private var collapsed = false
    private lateinit var toggleBtn: TextView

    /** 当前弹着的备用键浮窗。detach 时若不 dismiss 会漏一个 window（"View not attached" / 泄漏）。 */
    private var altPopup: PopupWindow? = null

    /** 全部连发按键共用的 Handler。detach（Activity 结束/View 拆除）时一次清空，
     *  否则手指还按着就被拆掉的键会让 repeat 回调对着已死的 View/Activity 无限重投。
     *  共用一个而不是一键一个：备用键浮窗每次弹出都会重建按钮，一键一个等于持续泄漏。 */
    private val sharedHandler = android.os.Handler(android.os.Looper.getMainLooper())

    init {
        orientation = VERTICAL
        setBackgroundColor(palette.background)
        body.addView(row1Holder)
        body.addView(row2Holder)
        addView(body, LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        buildKeys()
    }

    private fun scroller(row: LinearLayout): HorizontalScrollView =
        HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row, LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    fun attach(view: TerminalView) { terminalView = view }

    /**
     * View 被拆除时收尾：dismiss 掉可能还开着的备用键浮窗（否则漏 window），
     * 并清掉所有连发 Handler 的挂起回调（否则手指按着连发时 Activity 结束，
     * repeat 会对着已死的 Activity 无限重投）。
     */
    override fun onDetachedFromWindow() {
        altPopup?.dismiss()
        altPopup = null
        sharedHandler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    // ---- 修饰键状态，供 TerminalViewClient 读 ----

    /**
     * 读一次 Ctrl；非锁定时**当场**熄灭 —— 必须同步，不能 post 延后：
     * IME 一次 commitText 可能提交一整个词（手写/联想/语音输入在手表上是常态），
     * TerminalView 会在同一个主线程消息里逐字符调这里，延后熄灭会让整个词都带上 Ctrl
     * （armed 后打 "ls" 会变成 Ctrl-L + Ctrl-S）。
     */
    fun consumeCtrl(): Boolean {
        if (!ctrlArmed) return false
        if (!ctrlLocked) { ctrlArmed = false; refresh(ctrlBtn, false, false) }
        return true
    }

    fun consumeAlt(): Boolean {
        if (!altArmed) return false
        if (!altLocked) { altArmed = false; refresh(altBtn, false, false) }
        return true
    }

    private fun keyMod(): Int {
        var m = 0
        if (ctrlArmed) m = m or KeyHandler.KEYMOD_CTRL
        if (altArmed) m = m or KeyHandler.KEYMOD_ALT
        return m
    }

    // ---- 键位表 ----

    private fun buildKeys() {
        ctrlBtn = modifierKey("CTRL", { ctrlArmed }, { ctrlLocked }, { a, l -> ctrlArmed = a; ctrlLocked = l })
        altBtn = modifierKey("ALT", { altArmed }, { altLocked }, { a, l -> altArmed = a; altLocked = l })

        // 第一行：修饰键 + 控制键（ESC 长按出 F 键）
        row1.addView(keyCode("ESC", KeyEvent.KEYCODE_ESCAPE, alts = (1..12).map { AltKey("F$it", fnKeyCode(it)) }))
        row1.addView(ctrlBtn)
        row1.addView(altBtn)
        row1.addView(keyCode("TAB", KeyEvent.KEYCODE_TAB))
        row1.addView(keyCode("⌫", KeyEvent.KEYCODE_DEL, repeat = true))
        row1.addView(keyCode("↵", KeyEvent.KEYCODE_ENTER))
        row1.addView(text("|", alts = listOf(AltKey("\\", null, "\\"), AltKey("&", null, "&"), AltKey(";", null, ";"))))
        row1.addView(text("~", alts = listOf(AltKey("$", null, "$"), AltKey("*", null, "*"), AltKey("#", null, "#"))))
        row1.addView(button("⌨") { onToggleKeyboard?.invoke() })
        // 字号加减：长按连发，从 6sp 调到 32sp 不用点 26 下
        row1.addView(button("A-", repeat = true) { onFontStep?.invoke(-1) })
        row1.addView(button("A+", repeat = true) { onFontStep?.invoke(+1) })

        // 第二行：方向键（长按连发，**不挂备用键**——长按这个手势留给连发，两者抢会互相打架）
        row2.addView(keyCode("←", KeyEvent.KEYCODE_DPAD_LEFT, repeat = true))
        row2.addView(keyCode("↓", KeyEvent.KEYCODE_DPAD_DOWN, repeat = true))
        row2.addView(keyCode("↑", KeyEvent.KEYCODE_DPAD_UP, repeat = true))
        row2.addView(keyCode("→", KeyEvent.KEYCODE_DPAD_RIGHT, repeat = true))
        // 翻页/行首行尾单独占一个键位，长按展开
        row2.addView(keyCode("⇱", KeyEvent.KEYCODE_MOVE_HOME, alts = listOf(
            AltKey("END", KeyEvent.KEYCODE_MOVE_END),
            AltKey("PGUP", KeyEvent.KEYCODE_PAGE_UP),
            AltKey("PGDN", KeyEvent.KEYCODE_PAGE_DOWN),
        )))
        row2.addView(text("-", alts = listOf(AltKey("_", null, "_"), AltKey("=", null, "="), AltKey("+", null, "+"))))
        row2.addView(text("/", alts = listOf(AltKey(".", null, "."), AltKey(",", null, ","), AltKey(":", null, ":"))))
        row2.addView(text("\"", alts = listOf(AltKey("'", null, "'"), AltKey("`", null, "`"))))
        row2.addView(text("{", alts = listOf(AltKey("}", null, "}"), AltKey("[", null, "["), AltKey("]", null, "]"),
            AltKey("(", null, "("), AltKey(")", null, ")"))))
        row2.addView(text("<", alts = listOf(AltKey(">", null, ">"))))
        toggleBtn = button("▾") { setCollapsed(!collapsed) }
        row2.addView(toggleBtn)
    }

    /** F1..F12 的 keycode 是连号的，别写 12 个 when 分支。 */
    private fun fnKeyCode(n: Int): Int = KeyEvent.KEYCODE_F1 + (n - 1)

    /** 长按弹出的备用键：要么发 keycode，要么直接写文本。 */
    private class AltKey(val label: String, val code: Int?, val text: String? = null)

    /** 展开时第一行的自然高度，收起动画要拿它当起点。首次收起前量一次即可（键的尺寸是固定的）。 */
    private var row1Height = 0

    /**
     * 收起/展开整条按键条。收起时只留一条细边和展开按钮，屏幕还给 TUI。
     *
     * 用 [driveFrames] 手推帧而不是 ValueAnimator/ViewPropertyAnimator：后两者都要乘上系统的
     * **动画时长缩放**，手表上这个值常年是 0（省电模式 / A11 默认），一乘就是瞬间到位 = 没动画。
     * 这条按键条一收就是小半个屏幕的高度变化，硬跳会让下面的终端内容"闪"一下，很难受。
     */
    private fun setCollapsed(v: Boolean) {
        if (collapsed == v) return
        collapsed = v
        toggleBtn.text = if (v) "▴" else "▾"

        if (row1Height <= 0) row1Height = row1Holder.height.takeIf { it > 0 } ?: dp(46)
        // 第二行里除了展开按钮之外的键：只淡出淡入，不动高度（那一行的高度要留给展开按钮）
        val others = (0 until row2.childCount).map { row2.getChildAt(it) }.filter { it !== toggleBtn }

        if (!v) {   // 展开：先摆回可见，再从 0 长上去，否则第一帧无处可画
            row1Holder.visibility = VISIBLE
            others.forEach { it.visibility = VISIBLE }
        }
        val from = if (v) row1Height else 0
        val to = if (v) 0 else row1Height
        driveFrames(COLLAPSE_MS) { t ->
            val p = t * t * (3f - 2f * t)      // smoothstep，两头缓、中间快
            row1Holder.layoutParams = row1Holder.layoutParams.apply {
                height = (from + (to - from) * p).toInt()
            }
            row1Holder.requestLayout()
            val a = if (v) 1f - p else p
            row1Holder.alpha = a
            others.forEach { it.alpha = a }
            if (t >= 1f) {
                if (v) {
                    row1Holder.visibility = GONE
                    others.forEach { it.visibility = GONE }
                } else {
                    // 收工后把高度交还给 WRAP_CONTENT，免得字号变化后这条被钉死在旧高度
                    row1Holder.layoutParams = row1Holder.layoutParams.apply {
                        height = ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                    row1Holder.requestLayout()
                }
            }
        }
    }

    /**
     * Choreographer 帧回调驱动的补间。[onFrame] 收到 0f..1f 的进度，最后一帧一定是 1f。
     * View 侧的 withFrameNanos 等价物——绕开动画时长缩放（理由见 [setCollapsed]）。
     */
    private fun driveFrames(durationMs: Long, onFrame: (Float) -> Unit) {
        val ch = android.view.Choreographer.getInstance()
        var start = 0L
        lateinit var cb: android.view.Choreographer.FrameCallback
        cb = android.view.Choreographer.FrameCallback { now ->
            if (start == 0L) start = now
            val t = ((now - start) / 1_000_000f / durationMs).coerceIn(0f, 1f)
            onFrame(t)
            if (t < 1f) ch.postFrameCallback(cb)
        }
        ch.postFrameCallback(cb)
    }

    // ---- 按钮构造 ----

    private fun keyCode(
        label: String,
        code: Int,
        repeat: Boolean = false,
        alts: List<AltKey> = emptyList(),
    ): TextView = button(label, repeat = repeat, alts = alts) { sendCode(code) }

    private fun sendCode(code: Int) {
        val v = terminalView ?: return
        if (v.currentSession == null) return   // handleKeyCode 会解引用 session
        v.handleKeyCode(code, keyMod())
        disarmAfterUse()
    }

    /**
     * 直接写字符。**不动粘滞修饰键**：这条路绕过 inputCodePoint，Ctrl/Alt 根本没被应用，
     * 熄灭它等于把用户 armed 的修饰键悄悄吃掉。
     */
    private fun text(s: String, alts: List<AltKey> = emptyList()): TextView =
        button(s, alts = alts) { terminalView?.currentSession?.write(s) }

    private fun modifierKey(
        label: String,
        armed: () -> Boolean,
        locked: () -> Boolean,
        set: (Boolean, Boolean) -> Unit,
    ): TextView {
        lateinit var v: TextView
        v = button(label) {
            if (armed()) set(false, false) else set(true, false)
            refresh(v, armed(), locked())
        }
        v.setOnLongClickListener {
            if (locked()) set(false, false) else set(true, true)   // 长按锁定/解锁
            refresh(v, armed(), locked())
            true
        }
        return v
    }

    private fun disarmAfterUse() {
        if (ctrlArmed && !ctrlLocked) { ctrlArmed = false; refresh(ctrlBtn, false, false) }
        if (altArmed && !altLocked) { altArmed = false; refresh(altBtn, false, false) }
    }

    private fun button(
        label: String,
        repeat: Boolean = false,
        alts: List<AltKey> = emptyList(),
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(palette.onSurface)
        textSize = 13f
        minWidth = dp(38)
        setPadding(dp(9), dp(7), dp(9), dp(7))
        isClickable = true
        isFocusable = false          // 别跟 TerminalView 抢焦点，否则软键盘会收起
        background = keyBg(false)
        layoutParams = LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(dp(2), dp(3), dp(2), dp(3)) }
        val state = TouchState()
        // 连发过就把这一次抬手的 click 吃掉：否则长按删完一串，松手还会再多删一个字符。
        setOnClickListener { if (!state.consumeSuppressedClick()) onClick() }

        // 长按这个手势只能给一个用途：要么弹备用键，要么连发。调用方二选一。
        if (alts.isNotEmpty()) setOnLongClickListener { showAlts(this, alts); true }
        // 触摸监听**只能挂一个**（后挂的会顶掉先挂的），所以按下反馈和长按连发合在同一个里面。
        attachTouch(this, state, repeatAction = if (alts.isEmpty() && repeat) onClick else null)
    }

    /** 一次按压的状态：连发是否真的发生过（用来吃掉抬手时那次多余的 click）。 */
    private class TouchState {
        var didRepeat = false
        fun consumeSuppressedClick(): Boolean {
            val s = didRepeat
            didRepeat = false
            return s
        }
    }

    /**
     * 按下反馈 + 长按连发。
     *
     * 按下反馈直接设 scale 而不是补间：按下/抬起本来就是瞬时状态，不经动画时长缩放，
     * 到哪台机器上都一定看得到（手表上手指盖住大半个键，涟漪根本看不见）。
     * 连发是方向键挪光标、退格删一串的刚需，靠点是点不动的。
     */
    private fun attachTouch(v: TextView, state: TouchState, repeatAction: (() -> Unit)?) {
        var repeating = false
        var interval = REPEAT_MS
        // 整个 View 共用一个 Handler。原来每个按钮 new 一个再 `+=` 进列表、永不移除，
        // 而长按 ESC 弹备用键每次都会重建 12 个按钮 → 列表无界增长，detach 时还要遍历它。
        val handler = sharedHandler
        lateinit var tick: Runnable
        tick = Runnable {
            if (repeating) {
                repeatAction?.invoke()
                state.didRepeat = true
                // 越删越快：一路加速到 MIN_REPEAT_MS，删一条长路径不用按着等半天；
                // 但起手仍是慢的，避免"想删一个字"却一下子删掉一片。
                interval = (interval * REPEAT_ACCEL).toLong().coerceAtLeast(MIN_REPEAT_MS)
                handler.postDelayed(tick, interval)
            }
        }
        v.setOnTouchListener { view, e ->
            when (e.action) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    view.scaleX = PRESS_SCALE; view.scaleY = PRESS_SCALE
                    if (repeatAction != null) {
                        repeating = false
                        interval = REPEAT_MS
                        state.didRepeat = false
                        // 关键：按住期间不许外层 HorizontalScrollView 抢走手势。
                        // 表盘上手指按住很难纹丝不动，抖过 touchSlop 滚动容器就会 intercept →
                        // 我们收到 ACTION_CANCEL、连发当场断掉，表现就是"长按删除根本不连发"。
                        view.parent?.requestDisallowInterceptTouchEvent(true)
                        handler.postDelayed({ repeating = true; tick.run() }, FIRST_REPEAT_MS)
                    }
                }
                android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                    view.scaleX = 1f; view.scaleY = 1f
                    if (repeatAction != null) {
                        view.parent?.requestDisallowInterceptTouchEvent(false)
                        handler.removeCallbacksAndMessages(null)
                        repeating = false
                    }
                }
            }
            false   // 不消费，点击/长按照常走
        }
    }

    /** 长按弹出备用键：一排小按钮，点一下发出去并关掉。 */
    private fun showAlts(anchor: TextView, alts: List<AltKey>) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat(); setColor(palette.surface)
            }
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        altPopup?.dismiss()   // 同一时刻只留一个浮窗，别叠罗汉
        val popup = PopupWindow(row, ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, true)
        altPopup = popup
        popup.setOnDismissListener { if (altPopup === popup) altPopup = null }
        // 键多了（F1–F12）就让它能横滑，别顶出屏幕
        val holder = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(row)
        }
        popup.contentView = holder
        for (a in alts) {
            row.addView(button(a.label) {
                when {
                    a.text != null -> terminalView?.currentSession?.write(a.text)
                    a.code != null -> sendCode(a.code)
                }
                popup.dismiss()
            })
        }
        popup.isOutsideTouchable = true
        popup.elevation = dp(8).toFloat()
        popup.showAsDropDown(anchor, 0, -dp(96))
    }

    private fun refresh(v: TextView, armed: Boolean, locked: Boolean) {
        v.background = keyBg(armed)
        // armed 时底色换成 primary，文字得跟着换成 onPrimary，否则浅色 Monet 下是浅底浅字＝看不见
        v.setTextColor(if (armed) palette.onPrimary else palette.onSurface)
        // 锁定态用更醒目的底色区分"管一个字符"与"一直按着"
        if (locked) v.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat(); setColor(palette.warning)
        }
    }

    private fun keyBg(active: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(8).toFloat()
        setColor(if (active) palette.primary else palette.surfaceContainerHigh)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private companion object {
        const val FIRST_REPEAT_MS = 400L
        const val REPEAT_MS = 55L
        /** 连发加速：每发一次间隔乘这个系数，直到 [MIN_REPEAT_MS]。删长路径不用按着干等。 */
        const val REPEAT_ACCEL = 0.90f
        const val MIN_REPEAT_MS = 22L
        const val COLLAPSE_MS = 180L
        const val PRESS_SCALE = 0.92f
    }
}
