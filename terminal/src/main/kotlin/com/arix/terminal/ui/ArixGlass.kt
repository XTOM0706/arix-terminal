package com.arix.terminal.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 「模糊一次、多处采样」玻璃管线 —— 与主 App（app/.../ui/ArixGlassPipeline.kt + ArixGlass.kt）
 * 同一套做法，代码独立重写（terminal 模块不依赖 :app）。
 *
 * 为什么不用现成的模糊库 / RenderEffect：
 *  - 每个玻璃面板各自 blur 一次，面板一多就是几十次全屏模糊，手表上直接掉帧；
 *  - 常见库的 downsample 走**点采样**放大回去，糊出来是马赛克方块（项目踩过，见记忆里的
 *    "玻璃降采样别激进"）。这里下采样 1/4 后画回去用 drawImage 默认的双线性过滤，才是平滑的。
 *
 * 做法：整张壁纸**只**在 1/4 尺寸上模糊一次得到 backdrop，然后每个玻璃面板把这张图
 * 拉伸到全屏大小、按自己在窗口里的偏移量**负向平移**着画 —— 于是各自露出自己那一块，
 * 视觉上就是"每块玻璃都在模糊它背后的东西"，代价却只有一次模糊。
 */

/**
 * 下采样倍率：1/DOWNSCALE 边长。从 4 调到 **3**——4（面积 1/16）降得太狠，放大回去边缘发块、
 * 像马赛克（项目记忆的教训：手表要**温和**降采样，别激进）。3（面积 1/9）更柔，多出的
 * 那点算力在手表小屏上（几万像素级）可忽略。
 */
private const val DOWNSCALE = 3

/**
 * 小图上的 box 半径。跑 3 遍 box ≈ 高斯。从 6 调到 **9**：等效全屏半径 ≈ 9*3 ≈ 27，
 * 比原来（6*4=24）更大更柔，是"柔和磨砂"而不是"糊成一团"。降采样变温和后要靠更大的
 * 半径把颗粒抹匀，两者配合才像玻璃。
 */
private const val BLUR_R = 9

/**
 * 生产 backdrop：壁纸解码到 1/4 → 居中裁剪贴到画布 → **把暗色遮罩一起烤进去** → 模糊。
 * 遮罩必须在模糊**之前**烤进去，否则每块玻璃还得各自再叠一层，颜色会越叠越深。
 *
 * 没有壁纸时返回 null —— 玻璃会退化成"半透明纯色"，仍然好看，只是没有背景纹理。
 */
@Composable
internal fun rememberGlassBackdrop(
    bg: File?,
    baseColor: Color,
    dim: Float,
    sizePx: IntSize,
): ImageBitmap? {
    val ctx = LocalContext.current
    val baseArgb = baseColor.toArgb()
    val scrimArgb = Color.Black.copy(alpha = dim).toArgb()
    // key 里带上所有输入：壁纸/底色/遮罩/尺寸没变就绝不重算（静止时是零成本）
    val state = produceState<ImageBitmap?>(
        initialValue = null,
        bg?.absolutePath, bg?.lastModified(), baseArgb, scrimArgb, sizePx.width, sizePx.height,
    ) {
        if (bg == null || sizePx.width <= 0 || sizePx.height <= 0) {
            value = null
            return@produceState
        }
        val dw = max(1, sizePx.width / DOWNSCALE)
        val dh = max(1, sizePx.height / DOWNSCALE)
        value = try {
            // 直接让 Coil 解码到目标小尺寸：绝不把整张 4000px 壁纸读进内存再缩
            // （项目有过读大文件 OOM 的前科，这里 size() 就是那道闸）。
            val src = withContext(Dispatchers.IO) {
                val req = ImageRequest.Builder(ctx)
                    .data(bg)
                    .allowHardware(false)   // 要 getPixels，硬件 bitmap 读不了像素
                    .size(dw, dh)
                    .build()
                ctx.imageLoader.execute(req).drawable?.toBitmap()
            }
            if (src == null) null else withContext(Dispatchers.Default) {
                blurToBackdrop(src, dw, dh, baseArgb, scrimArgb)
            }
        } catch (c: CancellationException) {
            throw c                          // 取消必须重抛，别被下面的 Throwable 吞掉
        } catch (_: Throwable) {
            null                             // 壁纸坏了就退化成纯色玻璃，不该让整页崩
        }
    }
    return state.value
}

private fun blurToBackdrop(
    src: Bitmap,
    dw: Int,
    dh: Int,
    baseArgb: Int,
    scrimArgb: Int,
): ImageBitmap {
    val out = Bitmap.createBitmap(dw, dh, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    canvas.drawColor(baseArgb)
    // 居中裁剪：显示侧用的是 ContentScale.Crop，这里必须用同样的取景，
    // 否则模糊出来的内容和你看到的壁纸对不上位，玻璃会"串味"。
    val scale = max(dw.toFloat() / src.width, dh.toFloat() / src.height)
    val m = Matrix().apply {
        setScale(scale, scale)
        postTranslate((dw - src.width * scale) / 2f, (dh - src.height * scale) / 2f)
    }
    canvas.drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
    canvas.drawColor(scrimArgb)

    val px = IntArray(dw * dh)
    out.getPixels(px, 0, dw, 0, 0, dw, dh)
    boxBlur(px, dw, dh, BLUR_R)
    out.setPixels(px, 0, dw, 0, 0, dw, dh)
    return out.asImageBitmap()
}

/** 可分离 box 模糊，横竖各跑 3 遍逼近高斯。纯 IntArray 运算，不碰 Bitmap 更快。 */
private fun boxBlur(px: IntArray, w: Int, h: Int, r: Int) {
    val tmp = IntArray(px.size)
    repeat(3) {
        boxPass(px, tmp, w, h, r, horizontal = true)
        boxPass(tmp, px, w, h, r, horizontal = false)
    }
}

private fun boxPass(src: IntArray, dst: IntArray, w: Int, h: Int, r: Int, horizontal: Boolean) {
    val outer = if (horizontal) h else w
    val inner = if (horizontal) w else h
    for (o in 0 until outer) {
        var sa = 0; var sr = 0; var sg = 0; var sb = 0; var n = 0
        // 先把窗口 [0, r] 填满，之后滑窗只做一加一减，复杂度与半径无关
        for (i in 0..minOf(r, inner - 1)) {
            val c = src[idx(o, i, w, horizontal)]
            sa += (c ushr 24) and 0xFF; sr += (c ushr 16) and 0xFF
            sg += (c ushr 8) and 0xFF; sb += c and 0xFF; n++
        }
        for (i in 0 until inner) {
            dst[idx(o, i, w, horizontal)] =
                ((sa / n) shl 24) or ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
            val add = i + r + 1
            if (add < inner) {
                val c = src[idx(o, add, w, horizontal)]
                sa += (c ushr 24) and 0xFF; sr += (c ushr 16) and 0xFF
                sg += (c ushr 8) and 0xFF; sb += c and 0xFF; n++
            }
            val sub = i - r
            if (sub >= 0) {
                val c = src[idx(o, sub, w, horizontal)]
                sa -= (c ushr 24) and 0xFF; sr -= (c ushr 16) and 0xFF
                sg -= (c ushr 8) and 0xFF; sb -= c and 0xFF; n--
            }
        }
    }
}

private fun idx(outer: Int, inner: Int, w: Int, horizontal: Boolean): Int =
    if (horizontal) outer * w + inner else inner * w + outer

// ============================================================
// 消费侧
// ============================================================

/**
 * @param originProvider 背景层在窗口里的原点。**必须是个稳定的 lambda**（remember 住），
 *   否则每次重组都产生新实例 → GlassState 永远不相等 → 所有玻璃面板全量重组。
 */
data class GlassState(
    val on: Boolean,
    val backdrop: ImageBitmap? = null,
    val srcW: Int = 0,
    val srcH: Int = 0,
    val originProvider: () -> Offset = { Offset.Zero },
)

val LocalGlass = staticCompositionLocalOf { GlassState(on = false) }

/**
 * 玻璃表面。[base] 必须是**不透明**色（会被自动降透明度当作染色层）。
 *
 * 三档退化，保证任何机器上都不会开天窗：
 *  1. 玻璃关 → 纯色；
 *  2. 玻璃开但没壁纸 → 半透明纯色；
 *  3. 玻璃开且有 backdrop → 画 backdrop 的对应区域 + 一层薄染色。
 */
@Composable
fun Modifier.glassSurface(shape: Shape, base: Color): Modifier {
    val glass = LocalGlass.current
    if (!glass.on) return this.background(base, shape)
    // 玻璃开着但还没算出 backdrop（首帧/壁纸解码中）：退化成半透深色纯色。锁深色后 base 是
    // 深色令牌，0.66 的不透明度是"半透深色磨砂"、有分量而不发虚。
    val backdrop = glass.backdrop ?: return this.background(base.copy(alpha = 0.66f), shape)

    // 染色层：base 是深色令牌，只薄薄铺一层给玻璃定调。从 0.35 降到 **0.20**——原来太重，
    // 叠在已烤进 backdrop 的黑纱上，把玻璃面压成"灰蒙蒙一片"而非"半透深色磨砂"的高级感。
    val tint = base.copy(alpha = 0.20f)
    // pos 必须是**被 drawBehind 读到的 State**：滚动时 LazyColumn/Column 只平移卡片图层、不会重跑 drawBehind，
    // 于是玻璃里那张模糊图跟着卡片一起被平移、和固定的壁纸错位 = 露馅（一滑就穿帮）。把 pos 存成 State、
    // drawBehind 里读它，位置一变就让 draw 失效、按新偏移重画 → 玻璃"钉"在壁纸上，滚动也不露馅。
    // （固定面板如顶栏：pos 不变，不会多触发重画，无损耗。）
    val pos = remember { mutableStateOf(Offset.Zero) }
    return this
        .onGloballyPositioned { pos.value = it.positionInWindow() }
        .clip(shape)
        .drawBehind {
            val origin = glass.originProvider()
            val p = pos.value
            val dx = (p.x - origin.x).roundToInt()
            val dy = (p.y - origin.y).roundToInt()
            // 整张小图拉到全屏尺寸、再按本面板的偏移负向平移 → 露出"我背后"那一块。
            // drawImage 默认 FilterQuality.Low = 双线性，放大不会出马赛克。
            drawImage(
                image = backdrop,
                dstOffset = IntOffset(-dx, -dy),
                dstSize = IntSize(glass.srcW, glass.srcH),
            )
            drawRect(tint)
        }
}
