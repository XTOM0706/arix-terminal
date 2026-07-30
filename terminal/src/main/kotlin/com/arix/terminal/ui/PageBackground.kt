package com.arix.terminal.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import coil.compose.rememberAsyncImagePainter
import java.io.File

/**
 * 每页背景图 —— 与主 App **共用同一个图库**（用户要求"两个 App 都能换背景而且不打架"）。
 * 约定：图片都在 `/sdcard/Arix/backgrounds/`，各写各的 key、互不覆盖：
 *   - 终端这边的页面 → `term_<page>.img`
 *   - 主 App 的页面 → `app_<page>.img`（那边写）
 *   - 通用背景 → `shared_all.img`，**两边在自己没设专属背景时都回退到它**
 *     → 主 App 设一张"通用"，终端跟着变；某一页想不一样就单独设，互不影响。
 *
 * 两个 App 独立进程、引不到彼此的代码，只能各写一份读同一约定（主 App 侧见
 * app/.../PageBackgroundPrefs.kt，改约定时两边都要改）。
 * 选图一律**复制成文件**而不是存 SAF uri：那种授权重启后会失效，别的 App 也读不到。
 */
object PageBackgroundPrefs {
    private const val PREFS = "page_bg"
    private const val KEY_DIM = "dim"

    /** 共享图库（没存储权限时读写都会失败，那就退回只用本 App 私有目录那份）。 */
    private fun sharedDir(): File =
        File(android.os.Environment.getExternalStorageDirectory(), "Arix/backgrounds")

    private fun sharedFile(page: String): File = File(sharedDir(), "term_$page.img")
    private fun sharedAll(): File = File(sharedDir(), "shared_all.img")
    private fun localFile(ctx: Context, page: String): File = File(ctx.filesDir, "backgrounds/$page.img")

    private fun File.usable(): File? = takeIf { it.isFile && it.length() > 0 }

    /** 本页最终用哪张：本页专属（共享库/本地）→ 通用背景。 */
    fun file(ctx: Context, page: String): File? =
        sharedFile(page).usable() ?: localFile(ctx, page).usable() ?: sharedAll().usable()

    fun has(ctx: Context, page: String): Boolean = file(ctx, page) != null

    /**
     * 暗色遮罩强度 0..1：背景再花也得让字看得清。
     * 默认从 0.45 降到 **0.35** —— 原来遮罩太重把壁纸压得发灰发脏（用户反馈）。
     * 配色已锁深色、列表主文字用近白的 onSurface，0.35 的黑纱既够文字对比、又能让壁纸透出层次。
     * （没有设置页去改它，所以默认值就是最终观感，取值偏保守以保证可读性。）
     */
    fun dim(ctx: Context): Float =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_DIM, 0.35f)

    /**
     * 把 SAF 选中的图复制进来：优先落共享图库（主 App 也看得到这张的存在），
     * 没存储权限就退回自己的私有目录，至少终端自己能用。
     */
    fun set(ctx: Context, page: String, uri: Uri): Boolean {
        if (runCatching { copyIn(ctx, uri, sharedFile(page)) }.getOrDefault(false)) {
            runCatching { localFile(ctx, page).delete() }   // 已落共享库，别留一份旧的抢在前面
            return true
        }
        return runCatching { copyIn(ctx, uri, localFile(ctx, page)) }.getOrDefault(false)
    }

    /** 先写临时文件再改名：另一个 App 正好在读时，不会读到写了一半的图。 */
    private fun copyIn(ctx: Context, src: Uri, dest: File): Boolean {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, dest.name + ".tmp")
        ctx.contentResolver.openInputStream(src)?.use { input ->
            tmp.outputStream().use { input.copyTo(it) }
        } ?: return false
        if (dest.exists()) dest.delete()
        return tmp.renameTo(dest)
    }

    /** 只清本页自己的，不动通用那张（那是主 App 与其它页共用的）。 */
    fun clear(ctx: Context, page: String) {
        runCatching { sharedFile(page).delete() }
        runCatching { localFile(ctx, page).delete() }
    }
}

/**
 * 页面容器：铺背景图 + 暗色遮罩，内容画在上面；**同时是玻璃管线的供给方**。
 *
 * 玻璃面板要模糊的正是这一层，所以 backdrop 只能在这里算——它知道壁纸是哪张、
 * 遮罩多深、整层多大、原点在窗口何处。算好后经 [LocalGlass] 下发给整棵子树，
 * 全页共用这一张模糊图（"模糊一次多处采样"，见 ArixGlass.kt）。
 *
 * [version] 变了就重新读图（换完背景要立刻看到）。
 */
@Composable
fun PageWithBackground(
    page: String,
    modifier: Modifier = Modifier,
    version: Int = 0,
    content: @Composable () -> Unit,
) {
    val ctx = LocalContext.current
    val bg = remember(page, version) { PageBackgroundPrefs.file(ctx, page) }
    val dim = remember(page, version) { PageBackgroundPrefs.dim(ctx) }

    var sizePx by remember { mutableStateOf(IntSize.Zero) }
    val origin = remember { mutableStateOf(Offset.Zero) }
    // 稳定 lambda：直接写 { origin.value } 会每次重组新建实例，导致 GlassState 永不相等、
    // 所有玻璃面板全量重组（主 App 踩过同一个坑）。
    val originProvider = remember { { origin.value } }

    val base = MaterialTheme.colorScheme.background
    val backdrop = rememberGlassBackdrop(bg, base, dim, sizePx)

    Box(
        modifier
            .fillMaxSize()
            // 没设壁纸时这一层原来是透明的，露出 window 背景 → 列表落在不确定的底上。
            // 垫一层品牌深色 background（#11111B）：无壁纸也是「深色纯净底 + 近白字」的干净观感，
            // 有壁纸时被下面的 Image 盖住、零代价。
            .background(base)
            .onSizeChanged { sizePx = it }
            .onGloballyPositioned { origin.value = it.positionInWindow() }
    ) {
        if (bg != null) {
            Image(
                painter = rememberAsyncImagePainter(bg),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,   // 自动裁剪填充，别拉伸变形
            )
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = dim)))
        }
        CompositionLocalProvider(
            LocalGlass provides GlassState(
                // 没壁纸就没得模糊，直接关掉玻璃走纯色，省一次无谓的判断分支
                on = bg != null,
                backdrop = backdrop,
                srcW = sizePx.width,
                srcH = sizePx.height,
                originProvider = originProvider,
            )
        ) { content() }
    }
}
