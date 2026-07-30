package com.arix.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.Choreographer
import android.view.View
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView

/**
 * Neovide 风格的动画光标浮层 —— 盖在 [TerminalView] 之上，替它把光标画出来
 * （vendor 侧由 `TerminalView.setCursorHidden(true)` 让出绘制权，见 terminal-view 的 patch #1）。
 *
 * Neovide 那个光标好看在两点，这里都复刻了：
 *  1. **它是「滑」过去的**，不是瞬间跳过去 —— 位置做指数逼近（每帧朝目标收敛固定比例），
 *     所以移动快时步子大、临近目标时自动减速，天然是缓出曲线，且**与帧率无关**（按真实 dt 算）。
 *  2. **拖尾（smear）**：把「当前画到哪」与「要去哪」两个矩形的**凸包**填成半透明一块，
 *     于是快速移动时身后拖出一条尾巴，停下时凸包退化回矩形本身、尾巴自然消失。
 *     不是画一串残影 —— 那种做法在低刷新率上会看出一颗颗断点。
 *
 * 工程上的两个硬约束（本项目一贯的坑）：
 *  · **必须用 [Choreographer] 逐帧手推**，不能用 ValueAnimator/ViewPropertyAnimator ——
 *    手表常把系统「动画时长缩放」设成 0，那些补间会直接跳到终点（等于没动画）。
 *  · **闲下来就停帧**：位置到位且不需要呼吸时不再请求下一帧，绝不留一个 60fps 的空转循环烤电池。
 */
class CursorOverlayView(context: Context) : View(context) {

    // ---- 外观配置（由 TermActivity 从 prefs 灌进来）----
    var style: String = STYLE_AUTO
    var animMode: String = ANIM_TRAIL
    /** 速度倍率：1 = 默认（约 60ms 到位），越大越快。 */
    var speed: Float = 1f
    var blink: Boolean = true
    /** 块状光标的不透明度：太实会盖住底下的字，0.7 左右刚好还看得见。 */
    var blockAlpha: Float = 0.72f

    companion object {
        const val STYLE_AUTO = "auto"
        const val STYLE_BLOCK = "block"
        const val STYLE_BAR = "bar"
        const val STYLE_UNDERLINE = "underline"

        const val ANIM_OFF = "off"
        const val ANIM_SMOOTH = "smooth"
        const val ANIM_TRAIL = "trail"

        /** 每 16ms 朝目标收敛的比例基数；配合 dt 做成与帧率无关。 */
        private const val CONVERGE_PER_FRAME = 0.42f
        /** 差这么点像素就当到位了，免得永远收敛不完一直请求帧。 */
        private const val SNAP_EPS = 0.6f
        private const val BLINK_PERIOD_MS = 1200f
        /** 停止输入多久后才开始呼吸（刚打完字就闪会很吵）。 */
        private const val BLINK_IDLE_MS = 600L
        /** poke 之后继续跟帧的时长（滚动/惯性期间跟住光标位置）。 */
        private const val ACTIVE_TAIL_MS = 450L

        /** 只剩呼吸时的帧间隔（≈15fps）。正弦淡入淡出在这个频率下肉眼无差，功耗差四倍。 */
        private const val BREATH_FRAME_MS = 66L
    }

    private var terminal: TerminalView? = null

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path()

    // 当前画到哪（像素，浮点）与目标
    private var curX = 0f; private var curY = 0f
    private var curW = 0f; private var curH = 0f
    private var tgtX = 0f; private var tgtY = 0f
    private var tgtW = 0f; private var tgtH = 0f
    private var hasCur = false

    private var lastFrameNs = 0L
    private var scheduled = false

    /** 光标已到位（只剩呼吸），据此把帧率降到 [BREATH_FRAME_MS]。 */
    private var atRest = false
    private var lastMoveMs = 0L
    private var activeUntilMs = 0L

    init {
        isFocusable = false
        isClickable = false
        setWillNotDraw(false)
    }

    /**
     * 要不要由我们接管画光标。全默认（不动画 + 跟随终端形状）时干脆还给 vendor：
     * 那条路是跟文字同批画的，比多叠一层 View 省。
     */
    private val takingOver: Boolean get() = animMode != ANIM_OFF || style != STYLE_AUTO || blink

    /** 接上终端视图并接管光标绘制。传 null = 解除接管（把光标还给 vendor）。 */
    fun attach(view: TerminalView?) {
        terminal?.takeIf { it !== view }?.setCursorHidden(false)   // 换会话时把上一个还回去
        terminal = view
        view?.setCursorHidden(takingOver)
        hasCur = false
        request()
    }

    /** 配置变了：重新决定要不要接管，并立刻重画一次。 */
    fun refreshConfig() {
        terminal?.setCursorHidden(takingOver)
        hasCur = false
        request()
    }

    /**
     * 终端有输出/按键/被摸了时调一下：呼吸重置成「亮着」，并**保持几百毫秒的活跃帧**。
     *
     * 为什么不是只踢一帧：滚动历史时字符矩阵在动、光标的行号跟着变，但我们是独立的一层
     * （TerminalView 的 invalidate 不会传导过来），只画一帧就会跟丢。给一小段活跃期，
     * 滚动/惯性滑动期间跟得住，手停下来就自动歇下，不留常驻循环。
     */
    fun poke() {
        val now = System.currentTimeMillis()
        lastMoveMs = now
        activeUntilMs = now + ACTIVE_TAIL_MS
        request()
    }

    override fun onDetachedFromWindow() {
        stopFraming()
        super.onDetachedFromWindow()
    }

    /**
     * 窗口不可见就彻底停帧。
     *
     * 光标停下来之后 [keepFraming] 会因为「还要呼吸」恒为 true，帧回调无限自投 ——
     * 而切到运行环境/软件包/文件页时 TermActivity 只是 stopped、这个 View 仍然 attached，
     * 于是一个看不见的光标在后台按满帧烤电池。手表上这是实打实的耗电。
     */
    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) request() else stopFraming()
    }

    private fun stopFraming() {
        scheduled = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun request() {
        if (scheduled || !isAttachedToWindow || windowVisibility != VISIBLE) return
        scheduled = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(nowNs: Long) {
            scheduled = false
            val dtMs = if (lastFrameNs == 0L) 16f else ((nowNs - lastFrameNs) / 1_000_000f).coerceIn(1f, 64f)
            lastFrameNs = nowNs
            if (step(dtMs) && isAttachedToWindow && windowVisibility == VISIBLE) {
                // 还在动 / 还要呼吸 → 继续下一帧；到位且不呼吸就停，别空转烤电池。
                // 光标已经到位、只剩呼吸时降到 ~15fps：淡入淡出根本看不出差别，功耗差四倍。
                scheduled = true
                if (atRest) Choreographer.getInstance().postFrameCallbackDelayed(this, BREATH_FRAME_MS)
                else Choreographer.getInstance().postFrameCallback(this)
            }
            invalidate()
        }
    }

    /** 推进一帧动画；返回 true 表示还需要继续画。 */
    private fun step(dtMs: Float): Boolean {
        val t = terminal ?: return false
        val em = t.mEmulator ?: return false
        val r = t.mRenderer ?: return false

        val cw = r.fontWidth
        val ch = r.fontLineSpacing.toFloat()
        if (cw <= 0f || ch <= 0f) return false

        val row = em.cursorRow - t.topRow
        val col = em.cursorCol
        tgtW = cw
        tgtH = ch
        tgtX = col * cw
        tgtY = row * ch + r.cellTopOffset

        if (!hasCur || animMode == ANIM_OFF) {
            curX = tgtX; curY = tgtY; curW = tgtW; curH = tgtH; hasCur = true
            atRest = true
            return keepFraming()
        }

        val dx = tgtX - curX
        val dy = tgtY - curY
        if (kotlin.math.abs(dx) < SNAP_EPS && kotlin.math.abs(dy) < SNAP_EPS) {
            curX = tgtX; curY = tgtY
            curW = tgtW; curH = tgtH
            atRest = true
            return keepFraming()
        }
        atRest = false
        // 指数逼近：每 16ms 收敛 CONVERGE_PER_FRAME，按真实 dt 换算 → 掉帧/高刷屏下速度一致
        val perFrameKeep = (1f - CONVERGE_PER_FRAME * speed.coerceIn(0.2f, 3f)).toDouble().coerceIn(0.01, 0.99)
        val k = (1.0 - Math.pow(perFrameKeep, (dtMs / 16f).toDouble())).toFloat()
        curX += dx * k
        curY += dy * k
        curW = tgtW; curH = tgtH
        lastMoveMs = System.currentTimeMillis()
        return true
    }

    /** 到位之后还要不要继续跟帧：呼吸中，或还在 poke 的活跃尾巴里。 */
    private fun keepFraming(): Boolean =
        blinkNeeded() || System.currentTimeMillis() < activeUntilMs

    private fun blinkNeeded(): Boolean =
        blink && System.currentTimeMillis() - lastMoveMs > BLINK_IDLE_MS

    override fun onDraw(canvas: Canvas) {
        if (!takingOver) return                  // 没接管：光标由 vendor 自己画，这层什么都不做
        val t = terminal ?: return
        val em = t.mEmulator ?: return
        if (!hasCur) return
        if (!em.isCursorEnabled) return          // 程序主动隐藏了光标（如 TUI 全屏应用）

        val color = runCatching { em.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] }
            .getOrDefault(Color.WHITE)

        // 呼吸：不是硬闪，是正弦淡入淡出（Neovide 同款；硬闪在高刷屏上很跳）
        var alphaScale = 1f
        if (blinkNeeded()) {
            val phase = ((System.currentTimeMillis() % BLINK_PERIOD_MS.toLong()) / BLINK_PERIOD_MS) * 2f * Math.PI.toFloat()
            alphaScale = 0.35f + 0.65f * ((kotlin.math.cos(phase) + 1f) / 2f)
        }

        val shape = resolveShape(em)
        // 拖尾：当前位置 → 目标位置的凸包。到位时凸包=矩形本身，等于没画额外东西。
        if (animMode == ANIM_TRAIL && (kotlin.math.abs(tgtX - curX) > 1f || kotlin.math.abs(tgtY - curY) > 1f)) {
            paint.color = color
            paint.alpha = (alphaScale * 0.30f * 255).toInt().coerceIn(0, 255)
            buildHull(curX, curY, curW, curH, tgtX, tgtY, tgtW, tgtH)
            canvas.drawPath(path, paint)
        }

        paint.color = color
        val (rx, ry, rw, rh) = shapeRect(shape, curX, curY, curW, curH)
        paint.alpha = ((if (shape == STYLE_BLOCK) blockAlpha else 1f) * alphaScale * 255).toInt().coerceIn(0, 255)
        canvas.drawRect(rx, ry, rx + rw, ry + rh, paint)
    }

    /** auto = 跟随终端里程序自己设的形状（DECSCUSR）；其余为用户强制指定。 */
    private fun resolveShape(em: com.termux.terminal.TerminalEmulator): String {
        if (style != STYLE_AUTO) return style
        return when (em.cursorStyle) {
            com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE -> STYLE_UNDERLINE
            com.termux.terminal.TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR -> STYLE_BAR
            else -> STYLE_BLOCK
        }
    }

    private data class R4(val x: Float, val y: Float, val w: Float, val h: Float)

    private fun shapeRect(shape: String, x: Float, y: Float, w: Float, h: Float): R4 = when (shape) {
        STYLE_BAR -> R4(x, y, (w * 0.22f).coerceAtLeast(2f), h)
        STYLE_UNDERLINE -> R4(x, y + h - (h * 0.16f).coerceAtLeast(2f), w, (h * 0.16f).coerceAtLeast(2f))
        else -> R4(x, y, w, h)
    }

    /**
     * 两个同尺寸矩形的凸包（8 点 Andrew monotone chain）。
     * 用通用凸包而不是手推六边形：斜着移动（换行同时换列）时六边形的顶点顺序会翻，凸包不会出错。
     */
    private fun buildHull(ax: Float, ay: Float, aw: Float, ah: Float, bx: Float, by: Float, bw: Float, bh: Float) {
        val pts = arrayOf(
            floatArrayOf(ax, ay), floatArrayOf(ax + aw, ay), floatArrayOf(ax + aw, ay + ah), floatArrayOf(ax, ay + ah),
            floatArrayOf(bx, by), floatArrayOf(bx + bw, by), floatArrayOf(bx + bw, by + bh), floatArrayOf(bx, by + bh),
        )
        pts.sortWith(compareBy({ it[0] }, { it[1] }))
        val hull = ArrayList<FloatArray>(16)
        fun cross(o: FloatArray, a: FloatArray, b: FloatArray): Float =
            (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        for (p in pts) {
            while (hull.size >= 2 && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0f) hull.removeAt(hull.size - 1)
            hull.add(p)
        }
        val lower = hull.size + 1
        for (i in pts.indices.reversed()) {
            val p = pts[i]
            while (hull.size >= lower && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0f) hull.removeAt(hull.size - 1)
            hull.add(p)
        }
        path.reset()
        if (hull.size < 3) return
        path.moveTo(hull[0][0], hull[0][1])
        for (i in 1 until hull.size - 1) path.lineTo(hull[i][0], hull[i][1])
        path.close()
    }
}

/**
 * 输入相关设置（与其它终端设置同一份 `term_ui`）。
 *
 * 目前只有一项：软键盘长按退格能不能连续删除。它落到 vendor 的
 * `TerminalView.setImeDeleteRepeatWorkaround()`（patch #2）——终端不是普通输入框，
 * 输入法问「光标前有字吗」永远拿到空串就不肯连发删除，开这项后回一段占位文本骗过它。
 */
object TermInputPrefs {
    private const val UI_PREFS = "term_ui"
    private const val KEY_DEL_REPEAT = "ime_delete_repeat"

    fun deleteRepeat(ctx: Context): Boolean =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_DEL_REPEAT, true)

    fun setDeleteRepeat(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_DEL_REPEAT, on).apply()
    }

    /** 灌进终端视图（起会话/回前台时调）。改完要**重新 attach 输入法连接**才生效，见 TermActivity。 */
    fun applyTo(ctx: Context, v: com.termux.view.TerminalView) {
        v.setImeDeleteRepeatWorkaround(deleteRepeat(ctx))
    }
}

/** 光标设置的存取（与其它终端设置同一份 `term_ui`）。 */
object CursorPrefs {
    private const val UI_PREFS = "term_ui"

    fun style(ctx: Context): String =
        p(ctx).getString("cursor_style", CursorOverlayView.STYLE_AUTO) ?: CursorOverlayView.STYLE_AUTO

    fun anim(ctx: Context): String =
        p(ctx).getString("cursor_anim", CursorOverlayView.ANIM_TRAIL) ?: CursorOverlayView.ANIM_TRAIL

    fun speed(ctx: Context): Float = p(ctx).getFloat("cursor_speed", 1f)

    fun blink(ctx: Context): Boolean = p(ctx).getBoolean("cursor_blink", true)

    fun set(ctx: Context, style: String? = null, anim: String? = null, speed: Float? = null, blink: Boolean? = null) {
        p(ctx).edit().apply {
            style?.let { putString("cursor_style", it) }
            anim?.let { putString("cursor_anim", it) }
            speed?.let { putFloat("cursor_speed", it) }
            blink?.let { putBoolean("cursor_blink", it) }
        }.apply()
    }

    /** 把当前设置一次性灌进浮层（TermActivity 起会话 / 从设置页回来时调）。 */
    fun applyTo(ctx: Context, v: CursorOverlayView) {
        v.style = style(ctx)
        v.animMode = anim(ctx)
        v.speed = speed(ctx)
        v.blink = blink(ctx)
        v.refreshConfig()
    }

    private fun p(ctx: Context) = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
}
