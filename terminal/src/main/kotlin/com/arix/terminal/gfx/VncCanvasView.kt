package com.arix.terminal.gfx

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.os.SystemClock
import android.text.InputType
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.arix.terminal.gfx.rfb.Keysyms
import com.arix.terminal.gfx.rfb.RfbClient

/**
 * VNC 画布 —— 远端桌面的像素落在一张 [Bitmap] 上，这里负责把它画出来、
 * 并把安卓的触摸/按键翻译成 RFB 的指针/键盘事件。
 *
 * ## 两套指针模式（小屏设备上这决定了能不能用）
 * X 世界假设有鼠标指针，触摸屏没有。所以给两套：
 *  - [PointerMode.DIRECT]：手指按哪儿指针就在哪儿，按下即左键按下 —— 点按钮、拖窗口最直觉，
 *    但**点不准小控件**（手指遮住了目标）。
 *  - [PointerMode.TRACKPAD]：手指当触控板用，相对移动一个虚拟指针，抬手前指针一直看得见位置；
 *    轻点=左键单击，双指轻点=右键，双指拖=滚轮。**小圆屏上这是唯一能点中菜单项的方式。**
 *
 * 两种模式下双指都可以缩放/平移画面本身（远端分辨率通常大于表盘）。
 *
 * ## 线程
 * [onFrame] 在 RFB 的 IO 线程上回调，而 [onDraw] 在主线程 —— 两边都碰同一张 Bitmap，
 * 所以共用一把锁。不加锁的话轻则撕裂、重则在某些 ROM 上画到一半的位图上崩。
 *
 * 真机未验证：触摸手感、IME 行为、缩放边界都只能上机调。
 */
class VncCanvasView(context: Context) : View(context), RfbClient.Listener {

    enum class PointerMode { DIRECT, TRACKPAD }

    /** 缩放上下限。下限允许比"贴合屏幕"再小一点点，免得算出来的贴合值刚好卡在边界上抖。 */
    private val minScale = 0.2f
    private val maxScale = 8f

    private val bitmapLock = Any()
    private var bitmap: Bitmap? = null
    private var fbWidth = 0
    private var fbHeight = 0

    private val matrix = Matrix()
    private val inverse = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val cursorOutline = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f
    }

    private var client: RfbClient? = null

    var pointerMode: PointerMode = PointerMode.DIRECT
        set(v) { field = v; invalidate() }

    /** 虚拟指针（触控板模式用），单位是帧缓冲坐标。 */
    private val cursor = PointF(0f, 0f)

    /** 当前按下的鼠标键位掩码（bit0=左 bit1=中 bit2=右 bit3/4=滚轮上/下）。 */
    private var buttonMask = 0

    /** 粘滞修饰键：小屏上没有实体 Ctrl，靠按钮"latch"一下，下一个键带上它。 */
    private val latched = mutableSetOf<Int>()

    private var scale = 1f
    private var transX = 0f
    private var transY = 0f
    private var everFitted = false

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        setBackgroundColor(Color.BLACK)
    }

    fun attach(c: RfbClient) { client = c }

    fun detach() { client = null }

    // ============================================================
    // RfbClient.Listener —— 全部在 IO 线程上
    // ============================================================

    override fun onDesktopSize(width: Int, height: Int) {
        synchronized(bitmapLock) {
            if (width <= 0 || height <= 0) return
            // 尺寸变了就换一张位图。旧内容不搬：DesktopSize 之后服务端必然重发整屏。
            bitmap?.recycle()
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            fbWidth = width
            fbHeight = height
        }
        post { fitToScreen(); invalidate() }
    }

    override fun onFrame(
        pixels: IntArray, width: Int, height: Int,
        dirtyLeft: Int, dirtyTop: Int, dirtyRight: Int, dirtyBottom: Int,
    ) {
        val w = dirtyRight - dirtyLeft
        val h = dirtyBottom - dirtyTop
        if (w <= 0 || h <= 0) return
        synchronized(bitmapLock) {
            val bmp = bitmap ?: return
            if (bmp.width != width || bmp.height != height) return   // 尺寸对不上就等下一帧，别越界写
            // offset/stride 按整幅帧缓冲算，x/y/w/h 才是脏矩形 —— 这是 setPixels 最容易搞反的两组参数。
            runCatching {
                bmp.setPixels(pixels, dirtyTop * width + dirtyLeft, width, dirtyLeft, dirtyTop, w, h)
            }
        }
        postInvalidateOnAnimation()
    }

    override fun onDesktopName(name: String) {}

    override fun onError(message: String) {}

    override fun onClosed() {}

    // ============================================================
    // 绘制
    // ============================================================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (!everFitted && fbWidth > 0) fitToScreen()
    }

    /** 让整幅远端桌面贴合当前视口（居中、不裁切）。 */
    fun fitToScreen() {
        if (fbWidth <= 0 || fbHeight <= 0 || width == 0 || height == 0) return
        scale = minOf(width.toFloat() / fbWidth, height.toFloat() / fbHeight).coerceIn(minScale, maxScale)
        transX = (width - fbWidth * scale) / 2f
        transY = (height - fbHeight * scale) / 2f
        everFitted = true
        cursor.set(fbWidth / 2f, fbHeight / 2f)
        invalidate()
    }

    /** 1:1 像素（远端一个像素对屏幕一个像素），居中。 */
    fun resetZoom() {
        if (fbWidth <= 0) return
        scale = 1f
        transX = (width - fbWidth * scale) / 2f
        transY = (height - fbHeight * scale) / 2f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        synchronized(bitmapLock) {
            val bmp = bitmap ?: return
            matrix.reset()
            matrix.postScale(scale, scale)
            matrix.postTranslate(transX, transY)
            canvas.drawBitmap(bmp, matrix, paint)
        }
        if (pointerMode == PointerMode.TRACKPAD) drawCursor(canvas)
    }

    /** 触控板模式下画一个虚拟指针 —— 看不见指针的触控板等于瞎点。 */
    private fun drawCursor(canvas: Canvas) {
        val cx = cursor.x * scale + transX
        val cy = cursor.y * scale + transY
        val r = 6f
        canvas.drawCircle(cx, cy, r, cursorPaint)
        canvas.drawCircle(cx, cy, r, cursorOutline)
    }

    // ============================================================
    // 触摸
    // ============================================================

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val old = scale
            scale = (scale * d.scaleFactor).coerceIn(minScale, maxScale)
            // 以捏合中心为锚点缩放，否则画面会往左上角跑
            val k = scale / old
            transX = d.focusX - (d.focusX - transX) * k
            transY = d.focusY - (d.focusY - transY) * k
            invalidate()
            return true
        }
    })

    private var lastPan = PointF()
    private var panning = false
    private var downTime = 0L
    private var downAt = PointF()
    private var moved = false
    private var twoFingerHandled = false

    /** 轻点判据：时间短 + 位移小。手表上手指抖动比手机大，阈值给宽一点。 */
    private val tapSlopPx by lazy { 16f * resources.displayMetrics.density }
    private val tapTimeMs = 260L

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        val c = client
        if (c == null || fbWidth <= 0) return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                requestFocus()
                downTime = SystemClock.uptimeMillis()
                downAt.set(event.x, event.y)
                lastPan.set(event.x, event.y)
                moved = false
                panning = false
                twoFingerHandled = false
                if (pointerMode == PointerMode.DIRECT) {
                    moveTo(c, event.x, event.y)
                    press(c, BTN_LEFT)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指落下：不管哪种模式，都从"操作远端"切成"操作画面"
                if (pointerMode == PointerMode.DIRECT && buttonMask and BTN_LEFT != 0) release(c, BTN_LEFT)
                panning = true
                lastPan.set(midX(event), midY(event))
            }

            MotionEvent.ACTION_MOVE -> {
                if (panning) {
                    if (event.pointerCount >= 2 && !scaleDetector.isInProgress) {
                        val mx = midX(event); val my = midY(event)
                        transX += mx - lastPan.x
                        transY += my - lastPan.y
                        lastPan.set(mx, my)
                        invalidate()
                    }
                } else {
                    if (dist(event.x, event.y, downAt.x, downAt.y) > tapSlopPx) moved = true
                    when (pointerMode) {
                        PointerMode.DIRECT -> moveTo(c, event.x, event.y)
                        PointerMode.TRACKPAD -> {
                            // 相对移动：屏幕位移换算回帧缓冲位移（除以缩放），否则放大后指针飞
                            cursor.x = (cursor.x + (event.x - lastPan.x) / scale).coerceIn(0f, (fbWidth - 1).toFloat())
                            cursor.y = (cursor.y + (event.y - lastPan.y) / scale).coerceIn(0f, (fbHeight - 1).toFloat())
                            lastPan.set(event.x, event.y)
                            c.sendPointer(buttonMask, cursor.x.toInt(), cursor.y.toInt())
                            invalidate()
                        }
                    }
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                // 双指轻点 = 右键（触控板世界的通行做法）
                if (pointerMode == PointerMode.TRACKPAD && !twoFingerHandled &&
                    SystemClock.uptimeMillis() - downTime < tapTimeMs &&
                    dist(midX(event), midY(event), downAt.x, downAt.y) < tapSlopPx * 2
                ) {
                    twoFingerHandled = true
                    click(c, BTN_RIGHT)
                }
            }

            MotionEvent.ACTION_UP -> {
                when (pointerMode) {
                    PointerMode.DIRECT -> if (buttonMask and BTN_LEFT != 0) {
                        moveTo(c, event.x, event.y)
                        release(c, BTN_LEFT)
                    }
                    PointerMode.TRACKPAD -> if (!panning && !moved &&
                        SystemClock.uptimeMillis() - downTime < tapTimeMs
                    ) click(c, BTN_LEFT)
                }
                panning = false
            }

            MotionEvent.ACTION_CANCEL -> {
                if (buttonMask != 0) { buttonMask = 0; c.sendPointer(0, cursor.x.toInt(), cursor.y.toInt()) }
                panning = false
            }
        }
        return true
    }

    private fun midX(e: MotionEvent) = if (e.pointerCount >= 2) (e.getX(0) + e.getX(1)) / 2 else e.x
    private fun midY(e: MotionEvent) = if (e.pointerCount >= 2) (e.getY(0) + e.getY(1)) / 2 else e.y
    private fun dist(x1: Float, y1: Float, x2: Float, y2: Float): Float {
        val dx = x1 - x2; val dy = y1 - y2
        return kotlin.math.sqrt(dx * dx + dy * dy)
    }

    /** 屏幕坐标 → 帧缓冲坐标（走缩放平移的逆变换，并夹在画面内）。 */
    private fun toFb(x: Float, y: Float): PointF {
        matrix.reset()
        matrix.postScale(scale, scale)
        matrix.postTranslate(transX, transY)
        matrix.invert(inverse)
        val pts = floatArrayOf(x, y)
        inverse.mapPoints(pts)
        return PointF(
            pts[0].coerceIn(0f, (fbWidth - 1).toFloat()),
            pts[1].coerceIn(0f, (fbHeight - 1).toFloat()),
        )
    }

    private fun moveTo(c: RfbClient, x: Float, y: Float) {
        val p = toFb(x, y)
        cursor.set(p.x, p.y)
        c.sendPointer(buttonMask, p.x.toInt(), p.y.toInt())
    }

    private fun press(c: RfbClient, btn: Int) {
        buttonMask = buttonMask or btn
        c.sendPointer(buttonMask, cursor.x.toInt(), cursor.y.toInt())
    }

    private fun release(c: RfbClient, btn: Int) {
        buttonMask = buttonMask and btn.inv()
        c.sendPointer(buttonMask, cursor.x.toInt(), cursor.y.toInt())
    }

    private fun click(c: RfbClient, btn: Int) {
        press(c, btn)
        release(c, btn)
    }

    /** 滚轮：RFB 里滚轮就是"按一下第 4/5 号键"。 */
    fun scroll(up: Boolean) {
        val c = client ?: return
        val btn = if (up) BTN_WHEEL_UP else BTN_WHEEL_DOWN
        click(c, btn)
    }

    // ============================================================
    // 键盘
    // ============================================================

    override fun onCheckIsTextEditor(): Boolean = true

    /**
     * 我们不是文本框，没有可编辑内容 —— 用 [BaseInputConnection] 的"哑"模式（fullEditor=false），
     * 拿到的是 commitText 与 sendKeyEvent。输入法类型声明成 TYPE_NULL 才能让多数输入法
     * 退化成"直接发按键"，中文输入法则会走 commitText 把整串字交上来（那条我们逐字发 keysym）。
     */
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!text.isNullOrEmpty()) sendTextWithLatch(text.toString())
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return when (event.action) {
                    KeyEvent.ACTION_DOWN -> onKeyDown(event.keyCode, event)
                    KeyEvent.ACTION_UP -> onKeyUp(event.keyCode, event)
                    else -> super.sendKeyEvent(event)
                }
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength) { tapKey(Keysyms.BACKSPACE) }
                repeat(afterLength) { tapKey(Keysyms.DELETE) }
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // 返回键留给系统（否则用户退不出这个页面）
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyDown(keyCode, event)
        val c = client ?: return super.onKeyDown(keyCode, event)
        val sym = keysymOf(keyCode, event) ?: return super.onKeyDown(keyCode, event)
        withLatched { c.sendKey(sym, true) }
        return true
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) return super.onKeyUp(keyCode, event)
        val c = client ?: return super.onKeyUp(keyCode, event)
        val sym = keysymOf(keyCode, event) ?: return super.onKeyUp(keyCode, event)
        c.sendKey(sym, false)
        return true
    }

    /** 安卓 keyCode → keysym：先查特殊键表，再退回输入法给的 unicode 字符。 */
    private fun keysymOf(keyCode: Int, event: KeyEvent): Int? {
        Keysyms.forAndroidKeyCode(keyCode)?.let { return it }
        val ch = event.unicodeChar
        if (ch != 0) return Keysyms.forChar(ch.toChar())
        return null
    }

    /** 粘滞修饰键：按下的这一下带上已 latch 的 Ctrl/Alt/Shift，用完即清。 */
    private inline fun withLatched(body: () -> Unit) {
        val c = client ?: return
        val mods = latched.toList()
        mods.forEach { c.sendKey(it, true) }
        body()
        // 修饰键的抬起要等对应的 keyUp 之后才合理，但我们没法预知，所以在 down 这一拍就配平；
        // 对 Ctrl+C 这类组合足够（服务端看到的是 Ctrl 按住期间收到了 C）。
        mods.asReversed().forEach { c.sendKey(it, false) }
        if (mods.isNotEmpty()) { latched.clear(); onLatchChanged?.invoke(emptySet()) }
    }

    /** latch 状态变化时通知 UI（按钮要高亮）。 */
    var onLatchChanged: ((Set<Int>) -> Unit)? = null

    fun toggleLatch(keysym: Int) {
        if (!latched.remove(keysym)) latched.add(keysym)
        onLatchChanged?.invoke(latched.toSet())
    }

    fun latchedKeys(): Set<Int> = latched.toSet()

    /** 点一下就走的键（Esc/Tab/方向键，以及扩展键条上的那些）。 */
    fun tapKey(keysym: Int) {
        val c = client ?: return
        withLatched {
            c.sendKey(keysym, true)
            c.sendKey(keysym, false)
        }
    }

    private fun sendTextWithLatch(text: String) {
        val c = client ?: return
        if (latched.isEmpty()) { c.sendText(text); return }
        // 有 latch 时逐字带上修饰键（Ctrl+C 走的是这条：输入法把 'c' 用 commitText 交上来）
        for (ch in text) withLatched {
            val sym = Keysyms.forChar(ch)
            c.sendKey(sym, true)
            c.sendKey(sym, false)
        }
    }

    companion object {
        const val BTN_LEFT = 1
        const val BTN_MIDDLE = 2
        const val BTN_RIGHT = 4
        const val BTN_WHEEL_UP = 8
        const val BTN_WHEEL_DOWN = 16
    }
}
