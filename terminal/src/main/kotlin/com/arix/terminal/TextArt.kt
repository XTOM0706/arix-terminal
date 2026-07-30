package com.arix.terminal

import android.graphics.Bitmap
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 图片 → 终端字符画。
 *
 * 用在「启动信息」那条链上：系统终端(mksh)里没有包管理器，装不了 chafa/fastfetch，
 * 所以图必须由宿主自己转成字节流，rc 里 `cat` 一下就完事。三种环境统一喂同一份文本。
 *
 * 三种模式各有各的强项：
 *  - [Mode.HALF_BLOCK]：每格 `▀` 带前景+背景两个真彩色像素，**颜色最准**，照片/彩色 logo 用它。
 *  - [Mode.BRAILLE]：每格 2×4=8 个二值点 + 1 个平均色，**纵向分辨率 4 倍**，线稿/剪影用它。
 *    手表 ~20 列的窄屏上这个差别是实打实的。
 *  - [Mode.ASCII]：每格 1 字符 1 色，最省字节，兜底。
 *
 * 思路来自 img2text（MIT），但有三处**刻意不照抄**：
 *  1. 它的盲文位映射不符合 Unicode 标准（只有首尾两位对，中间六位乱序），
 *     后果很阴——点数和颜色都还对、整体还像那张图，但每格内部点位被打乱、细节成麻子。这里用标准点序。
 *  2. 它每个字符都重发完整前景+背景 SGR。这些字节要过我们自己的 TerminalEmulator 状态机逐字节解析，
 *     所以这里做了**相邻同色不重发**，实测能砍掉一半以上载荷。
 *  3. 它把字符格宽高比硬编码成 0.5。我们有真实字体度量，[Options.cellAspect] 由调用方传
 *     `mFontLineSpacing / mFontWidth`，不要猜。
 *
 * 另外透明处理是自己加的：alpha 通道**单独用 NEAREST 缩**，不能跟着 RGB 一起插值，
 * 否则半透明边缘会出脏边、并且预乘黑会在轮廓外糊一圈黑晕。
 */
object TextArt {

    /** 列数钳制范围。上限纯粹是防手滑传个 100000 进来把内存打爆。 */
    private const val MIN_COLS = 4
    private const val MAX_COLS = 512

    /** 行数上限。超了就反过来压缩列数，保持原图宽高比而不是硬裁。 */
    private const val MAX_ROWS = 256

    /** 转义头。用 Char(27) 构造，不在源码里塞裸的 0x1B 字节——控制字符迟早被编辑器/diff 工具弄没。 */
    private val ESC: Char = Char(27)

    /** 「当前没设过色」的哨兵，配合行尾 `ESC[0m` 复位。 */
    private const val NONE = -1

    private const val DEFAULT_RAMP = " .:-=+*#%@"

    /**
     * Unicode Braille Patterns 的标准点序，按 `[行*2+列]` 查出该点对应的**位值**。
     *
     * bit0→(0,0) bit1→(1,0) bit2→(2,0) bit3→(0,1) bit4→(1,1) bit5→(2,1) bit6→(3,0) bit7→(3,1)
     */
    private val BRAILLE_BIT = intArrayOf(
        1, 8,      // 行 0：列 0 → bit0，列 1 → bit3
        2, 16,     // 行 1：列 0 → bit1，列 1 → bit4
        4, 32,     // 行 2：列 0 → bit2，列 1 → bit5
        64, 128,   // 行 3：列 0 → bit6，列 1 → bit7
    )

    enum class Mode { HALF_BLOCK, BRAILLE, ASCII }

    /**
     * @param cols        目标字符列数（会被钳到 4..512）
     * @param cellAspect  字符格的高/宽比 = `fontLineSpacing / fontWidth`，由调用方传真实字体度量
     * @param color       false = 只出字符不带 ANSI 色
     * @param invert      反相。ASCII 是反转梯度方向，HALF_BLOCK 是反相颜色，BRAILLE 是点亮「亮」的那一侧
     * @param k           局部阈值系数，`threshold = localMean - k * localStd`（仅 BRAILLE）
     * @param sigma       求局部均值/标准差的高斯半径（仅 BRAILLE）
     * @param asciiRamp   浅 → 深 的字符梯度（仅 ASCII）
     */
    data class Options(
        val cols: Int,
        val mode: Mode,
        val cellAspect: Float,
        val color: Boolean = true,
        val invert: Boolean = false,
        val alphaThreshold: Int = 128,
        val k: Float = 0.2f,
        val sigma: Float = 1.5f,
        val asciiRamp: String = DEFAULT_RAMP,
    )

    /**
     * 转成一段带 ANSI 转义的多行文本（每行以 `\n` 结尾）。
     * 图片非法（已回收 / 宽高为 0）时返回空串，不抛异常——这条链最终是喂给 shell 的，崩了不如没有。
     */
    fun render(bitmap: Bitmap, opts: Options): String {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return ""

        // HARDWARE 位图既不能 getPixels 也不能 createScaledBitmap，先落回软件位图。
        val hw = bitmap.config == Bitmap.Config.HARDWARE
        val src = if (hw) bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return "" else bitmap
        try {
            return renderInner(src, opts)
        } catch (_: OutOfMemoryError) {
            return ""
        } finally {
            if (hw && src !== bitmap) src.recycle()
        }
    }

    private fun renderInner(src: Bitmap, opts: Options): String {
        // 每格覆盖多少像素
        val pw = if (opts.mode == Mode.BRAILLE) 2 else 1
        val ph = when (opts.mode) {
            Mode.HALF_BLOCK -> 2
            Mode.BRAILLE -> 4
            Mode.ASCII -> 1
        }

        val srcW = src.width
        val srcH = src.height
        val aspect = if (opts.cellAspect.isFinite() && opts.cellAspect > 0.05f) opts.cellAspect else 2f

        // 屏幕上要保持原图比例：rows * lineSpacing / (cols * fontWidth) == srcH / srcW
        var cols = opts.cols.coerceIn(MIN_COLS, MAX_COLS)
        var rows = (cols * srcH / (srcW * aspect)).roundToInt().coerceAtLeast(1)
        if (rows > MAX_ROWS) {
            rows = MAX_ROWS
            cols = (rows * aspect * srcW / srcH).roundToInt().coerceIn(MIN_COLS, cols)
        }

        // 目标像素尺寸；高度天然就是 ph 的倍数（rows 是整数），不用再单独取整
        val w = cols * pw
        val h = rows * ph
        val n = w * h

        val px = samplePixels(src, w, h, opts.alphaThreshold.coerceIn(0, 255)) ?: return ""

        val cells = cols.toLong() * rows
        val cap = (cells * (if (opts.color) 14 else 2) + rows * 8L + 64L)
            .coerceAtMost((1 shl 20).toLong()).toInt()
        val sb = StringBuilder(cap)

        when (opts.mode) {
            Mode.HALF_BLOCK -> renderHalfBlock(sb, px, w, cols, rows, opts)
            Mode.BRAILLE -> renderBraille(sb, px, w, h, n, cols, rows, opts)
            Mode.ASCII -> renderAscii(sb, px, w, cols, rows, opts)
        }
        return sb.toString()
    }

    // ------------------------------------------------------------------ 采样

    /**
     * 缩到目标尺寸并取出像素。返回值里 **alpha 只有 0 / 255 两态**（0 = 该像素判为透明），
     * 低 24 位是 RGB。
     *
     * 两条讲究：
     *  - RGB 走**平滑缩放**，alpha 走 **NEAREST 单独缩一份**再按阈值二值化——alpha 一旦被插值，
     *    抗锯齿边缘会变成一圈半透明脏边，二值判定就跟着抖。
     *  - 安卓位图是预乘的，透明像素的 RGB 是 0，双线性会把轮廓外糊出一圈黑晕。
     *    所以凡是「NEAREST 判定不透明、但平滑图那边 alpha 掉下来了」的边缘像素，改取 NEAREST 的原色。
     */
    private fun samplePixels(src: Bitmap, w: Int, h: Int, alphaThreshold: Int): IntArray? {
        val n = w * h
        val smooth = scaleSmooth(src, w, h) ?: return null
        val px = IntArray(n)
        try {
            smooth.getPixels(px, 0, w, 0, 0, w, h)
        } finally {
            if (smooth !== src) smooth.recycle()
        }

        var near: IntArray? = null
        val nearest = if (src.width == w && src.height == h) null
        else runCatching { Bitmap.createScaledBitmap(src, w, h, false) }.getOrNull()
        if (nearest != null) {
            near = IntArray(n)
            try {
                nearest.getPixels(near, 0, w, 0, 0, w, h)
            } finally {
                nearest.recycle()
            }
        }

        for (i in 0 until n) {
            val p = px[i]
            val q = near?.get(i) ?: p
            val a = q ushr 24
            if (a < alphaThreshold) {
                px[i] = 0
            } else {
                // 平滑图在边缘被预乘黑污染了就退回 NEAREST 的原色
                val rgb = if ((p ushr 24) < 250) q and 0xFFFFFF else p and 0xFFFFFF
                px[i] = 0xFF000000.toInt() or rgb
            }
        }
        return px
    }

    /**
     * 平滑缩放。安卓的双线性在缩小超过 2 倍时只采 4 个点、等于抽样（细节会闪、直线会断），
     * 所以先逐级折半再收尾。中间产物一级比一级小，不会堆内存；**调用方的原图绝不回收**。
     */
    private fun scaleSmooth(src: Bitmap, w: Int, h: Int): Bitmap? {
        if (src.width == w && src.height == h) return src
        var cur = src
        try {
            while (cur.width >= w * 2 && cur.height >= h * 2) {
                val nw = (cur.width / 2).coerceAtLeast(w)
                val nh = (cur.height / 2).coerceAtLeast(h)
                if (nw == cur.width && nh == cur.height) break
                val next = Bitmap.createScaledBitmap(cur, nw, nh, true)
                if (cur !== src && cur !== next) cur.recycle()
                cur = next
            }
            if (cur.width == w && cur.height == h) return cur
            val out = Bitmap.createScaledBitmap(cur, w, h, true)
            if (cur !== src && cur !== out) cur.recycle()
            return out
        } catch (_: Exception) {
            if (cur !== src) cur.recycle()
            return null
        } catch (_: OutOfMemoryError) {
            if (cur !== src) cur.recycle()
            return null
        }
    }

    // ------------------------------------------------------------------ 三种模式

    private fun renderHalfBlock(
        sb: StringBuilder, px: IntArray, w: Int, cols: Int, rows: Int, opts: Options,
    ) {
        val line = LineWriter(sb, opts.color)
        for (cy in 0 until rows) {
            line.begin()
            val topRow = (cy * 2) * w
            val botRow = (cy * 2 + 1) * w
            for (cx in 0 until cols) {
                val t = px[topRow + cx]
                val b = px[botRow + cx]
                // 上下任一透明就整格留白（**不填黑**：填黑在深色终端上看不出来、在浅色终端上是一坨墨）
                if ((t ushr 24) == 0 || (b ushr 24) == 0) {
                    line.blank()
                    continue
                }
                var tr = t and 0xFFFFFF
                var br = b and 0xFFFFFF
                if (opts.invert) {
                    tr = tr.inv() and 0xFFFFFF
                    br = br.inv() and 0xFFFFFF
                }
                if (opts.color) {
                    line.cell('▀', tr, br)   // ▀ 上半格＝前景，下半格＝背景
                } else {
                    // 无色时满屏 ▀ 等于没画，退化成四个块字符按明暗拼
                    val up = lum(tr) >= 128
                    val dn = lum(br) >= 128
                    val ch = when {
                        up && dn -> '█'   // 上下都亮：整格
                        up -> '▀'         // 只有上半亮
                        dn -> '▄'         // 只有下半亮
                        else -> ' '       // 都暗：留白（深色终端上本来就是背景）
                    }
                    if (ch == ' ') line.blank() else line.cell(ch, NONE, NONE)
                }
            }
            line.end()
        }
    }

    private fun renderBraille(
        sb: StringBuilder, px: IntArray, w: Int, h: Int, n: Int, cols: Int, rows: Int, opts: Options,
    ) {
        // 自适应局部阈值：threshold = localMean - k * localStd，localMean/localStd 都靠高斯滤波求。
        // 比全局阈值对 logo 好太多——渐变背景、抗锯齿边缘不会整块糊掉。
        val gray = FloatArray(n)
        for (i in 0 until n) {
            val p = px[i]
            // 透明像素按「背景 = 亮」计入统计，否则预乘黑会把周围的阈值整体拉低、轮廓外冒点
            gray[i] = if ((p ushr 24) == 0) 255f else lum(p and 0xFFFFFF).toFloat()
        }

        val kernel = gaussKernel(opts.sigma)
        val tmp = FloatArray(n)
        val sq = FloatArray(n)
        for (i in 0 until n) sq[i] = gray[i] * gray[i]
        blur(sq, sq, tmp, w, h, kernel)          // E[x²]
        val mean = FloatArray(n)
        blur(gray, mean, tmp, w, h, kernel)      // E[x]
        // 就地把 mean 改写成阈值，省一个全尺寸数组
        val kk = if (opts.k.isFinite()) opts.k else 0.2f
        for (i in 0 until n) {
            val m = mean[i]
            val v = sq[i] - m * m
            mean[i] = m - kk * sqrt(if (v > 0f) v else 0f)
        }

        val line = LineWriter(sb, opts.color)
        for (cy in 0 until rows) {
            line.begin()
            for (cx in 0 until cols) {
                var mask = 0
                var sr = 0
                var sg = 0
                var sbl = 0
                var cnt = 0
                for (dy in 0 until 4) {
                    val row = (cy * 4 + dy) * w
                    for (dx in 0 until 2) {
                        val i = row + cx * 2 + dx
                        val p = px[i]
                        if ((p ushr 24) == 0) continue    // 透明像素不点亮、也不参与平均色
                        cnt++
                        sr += (p shr 16) and 0xFF
                        sg += (p shr 8) and 0xFF
                        sbl += p and 0xFF
                        val g = gray[i]
                        val t = mean[i]
                        val on = if (opts.invert) g > t else g < t
                        if (on) mask = mask or BRAILLE_BIT[dy * 2 + dx]
                    }
                }
                if (cnt == 0 || mask == 0) {
                    // 整格透明，或者一个点都没亮——U+2800 是空白盲文，跟空格视觉一样，
                    // 那就直接出空格：不占色、还能被行尾裁掉
                    line.blank()
                } else {
                    val rgb = ((sr / cnt) shl 16) or ((sg / cnt) shl 8) or (sbl / cnt)
                    line.cell(Char(0x2800 + mask), if (opts.color) rgb else NONE, NONE)
                }
            }
            line.end()
        }
    }

    private fun renderAscii(
        sb: StringBuilder, px: IntArray, w: Int, cols: Int, rows: Int, opts: Options,
    ) {
        val ramp = opts.asciiRamp.ifEmpty { DEFAULT_RAMP }
        val last = ramp.length - 1
        val line = LineWriter(sb, opts.color)
        for (cy in 0 until rows) {
            line.begin()
            val row = cy * w
            for (cx in 0 until cols) {
                val p = px[row + cx]
                if ((p ushr 24) == 0) {
                    line.blank()
                    continue
                }
                val rgb = p and 0xFFFFFF
                val l = lum(rgb)
                // ramp 是浅 → 深：亮度高取前面的字符
                val t = if (opts.invert) l else 255 - l
                val ch = if (last <= 0) ramp[0] else ramp[(t * last / 255).coerceIn(0, last)]
                if (ch == ' ') line.blank() else line.cell(ch, if (opts.color) rgb else NONE, NONE)
            }
            line.end()
        }
    }

    // ------------------------------------------------------------------ 输出

    /**
     * 逐行写出，负责两件事：
     *  1. **SGR 去重**——相邻格颜色相同就不再发转义序列。行尾统一 `ESC[0m`，所以每行开头状态都是「默认」。
     *  2. **行尾空白裁剪**——尾部连续的空格一律截掉（连带那段里发过的转义序列），
     *     同时把颜色状态回滚到最后一个可见字符处，不然去重就对不上了。
     */
    private class LineWriter(private val sb: StringBuilder, private val color: Boolean) {
        private var fg = NONE
        private var bg = NONE
        private var keepLen = 0
        private var keepFg = NONE
        private var keepBg = NONE

        fun begin() {
            fg = NONE; bg = NONE
            keepLen = sb.length; keepFg = NONE; keepBg = NONE
        }

        /** 空格：不带任何颜色（带背景色的空格是可见色块，我们从不生成那种）。 */
        fun blank() {
            if (color && bg != NONE) {
                sb.append(TextArt.ESC).append("[49m")
                bg = NONE
            }
            sb.append(' ')
        }

        fun cell(ch: Char, wantFg: Int, wantBg: Int) {
            if (color) {
                if (wantBg == NONE) {
                    if (bg != NONE) { sb.append(TextArt.ESC).append("[49m"); bg = NONE }
                } else if (wantBg != bg) {
                    sgr(48, wantBg); bg = wantBg
                }
                if (wantFg != NONE && wantFg != fg) {
                    sgr(38, wantFg); fg = wantFg
                }
            }
            sb.append(ch)
            keepLen = sb.length; keepFg = fg; keepBg = bg
        }

        fun end() {
            if (sb.length > keepLen) {
                sb.setLength(keepLen)
                fg = keepFg; bg = keepBg
            }
            if (fg != NONE || bg != NONE) sb.append(TextArt.ESC).append("[0m")
            sb.append('\n')
            fg = NONE; bg = NONE
        }

        private fun sgr(which: Int, rgb: Int) {
            sb.append(TextArt.ESC).append('[').append(which).append(";2;")
                .append((rgb shr 16) and 0xFF).append(';')
                .append((rgb shr 8) and 0xFF).append(';')
                .append(rgb and 0xFF).append('m')
        }
    }

    // ------------------------------------------------------------------ 小工具

    private fun lum(rgb: Int): Int {
        val r = (rgb shr 16) and 0xFF
        val g = (rgb shr 8) and 0xFF
        val b = rgb and 0xFF
        return (299 * r + 587 * g + 114 * b) / 1000
    }

    /** 一维归一化高斯核（可分离，横一遍竖一遍就够，不引任何依赖）。 */
    private fun gaussKernel(sigma: Float): FloatArray {
        val s = if (sigma.isFinite()) sigma.coerceIn(0.3f, 16f) else 1.5f
        val r = ceil(3f * s).toInt().coerceIn(1, 48)
        val k = FloatArray(2 * r + 1)
        val d = 2f * s * s
        var sum = 0f
        for (i in -r..r) {
            val v = exp(-(i * i).toFloat() / d)
            k[i + r] = v
            sum += v
        }
        for (i in k.indices) k[i] /= sum
        return k
    }

    /**
     * 可分离高斯模糊：横一遍写进 [tmp]，竖一遍写进 [dst]。边界取最近像素。
     * [dst] 允许和 [src] 是同一个数组——横向那遍跑完就不再读 src 了。
     */
    private fun blur(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, kernel: FloatArray) {
        val r = kernel.size / 2
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (i in -r..r) {
                    val xx = (x + i).coerceIn(0, w - 1)
                    acc += src[row + xx] * kernel[i + r]
                }
                tmp[row + x] = acc
            }
        }
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (i in -r..r) {
                    val yy = (y + i).coerceIn(0, h - 1)
                    acc += tmp[yy * w + x] * kernel[i + r]
                }
                dst[row + x] = acc
            }
        }
    }
}
