package com.arix.terminal.ui

import android.content.Context
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.ui.graphics.luminance
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlin.math.min

/**
 * 终端 App 的主题 —— 与主 App（app/.../theme/）**观感一致但代码独立**。
 *
 * 为什么不复用主 App 的文件：两个 App 各自独立 applicationId、独立进程，
 * terminal 模块也没依赖 :app（依赖过去会把整个主 App 拖进来，这个模块存在的意义就是瘦）。
 *
 * ## 为什么**固定深色、不跟随系统、不用 Monet**
 * 之前这里走「跟随系统深浅色 + Monet 动态取色」，指望和主 App 的「跟随系统」档趋同。
 * 但实测两个坑：
 *  1. 系统在**浅色**时，顶栏/按键条被刷成浅色，配底下始终深色的 VT 终端字符区，割裂又发白；
 *  2. Monet 浅色 surface 天生发灰，列表主文字翻成深灰压在近黑身体上，对比度极低、几乎看不清。
 * 而用户日常用的主 App 就是**固定深色品牌风**。所以这里直接锁死主 App 那份 fallbackDark，
 * 不再读系统深浅色、不再读 Monet/system_accent 资源——只剩一条深色路径，配色对齐、代码也简化。
 *
 * 色值与主 App 的 `fallbackDark()`（app/.../theme/ArixColorSchemes.kt）**逐字一致**，
 * 改配色时两边一起改。
 */

/** 品牌深色配色 —— 抄主 App 的 fallbackDark（Arix 蓝 300 作强调 + Catppuccin 底）。 */
private fun brandDark(): ColorScheme = darkColorScheme(
    primary = Color(0xFF82ABD0),                    // Arix 蓝 300
    onPrimary = Color(0xFF0A2036),
    primaryContainer = Color(0xFF2C4A66),
    onPrimaryContainer = Color(0xFFD4E4F5),
    secondary = Color(0xFF89DCEB),
    onSecondary = Color(0xFF1E1E2E),
    secondaryContainer = Color(0xFF313244),
    onSecondaryContainer = Color(0xFFCDD6F4),
    tertiary = Color(0xFFCBA6F7),
    onTertiary = Color(0xFF1E1E2E),
    tertiaryContainer = Color(0xFF45475A),
    onTertiaryContainer = Color(0xFFCDD6F4),
    error = Color(0xFFF38BA8),
    onError = Color(0xFF1E1E2E),
    errorContainer = Color(0xFF45475A),
    onErrorContainer = Color(0xFFF38BA8),
    background = Color(0xFF11111B),
    onBackground = Color(0xFFCDD6F4),
    surface = Color(0xFF1E1E2E),
    onSurface = Color(0xFFCDD6F4),
    surfaceVariant = Color(0xFF313244),
    onSurfaceVariant = Color(0xFFBAC2DE),
    surfaceTint = Color(0xFF82ABD0),
    outline = Color(0xFF45475A),
    outlineVariant = Color(0xFF313244),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFFCDD6F4),
    inverseOnSurface = Color(0xFF1E1E2E),
    inversePrimary = Color(0xFF5A8BC5),
    surfaceDim = Color(0xFF11111B),
    surfaceBright = Color(0xFF45475A),
    surfaceContainerLowest = Color(0xFF11111B),
    surfaceContainerLow = Color(0xFF181825),
    surfaceContainer = Color(0xFF1E1E2E),
    surfaceContainerHigh = Color(0xFF313244),
    surfaceContainerHighest = Color(0xFF45475A),
)

/** Ocean 暗（抄主 App oceanDark，供取色同步）。 */
private fun oceanDark(): ColorScheme = darkColorScheme(
    primary = Color(0xFF8BD0EF), onPrimary = Color(0xFF003546),
    primaryContainer = Color(0xFF004D64), onPrimaryContainer = Color(0xFFBDE9FF),
    secondary = Color(0xFFB4CAD6), onSecondary = Color(0xFF1F333C),
    secondaryContainer = Color(0xFF354A53), onSecondaryContainer = Color(0xFFD0E6F2),
    tertiary = Color(0xFFC6C2EA), onTertiary = Color(0xFF2E2D4D),
    tertiaryContainer = Color(0xFF454364), onTertiaryContainer = Color(0xFFE3DFFF),
    error = Color(0xFFFFB4AB), onError = Color(0xFF690005),
    errorContainer = Color(0xFF93000A), onErrorContainer = Color(0xFFFFDAD6),
    background = Color(0xFF0F1417), onBackground = Color(0xFFDFE3E7),
    surface = Color(0xFF0F1417), onSurface = Color(0xFFDFE3E7),
    surfaceVariant = Color(0xFF40484C), onSurfaceVariant = Color(0xFFC0C8CD),
    surfaceTint = Color(0xFF8BD0EF),
    outline = Color(0xFF8A9297), outlineVariant = Color(0xFF40484C),
    scrim = Color(0xFF000000),
    inverseSurface = Color(0xFFDFE3E7), inverseOnSurface = Color(0xFF2C3134), inversePrimary = Color(0xFF116682),
    surfaceDim = Color(0xFF0F1417), surfaceBright = Color(0xFF353A3D),
    surfaceContainerLowest = Color(0xFF0A0F11), surfaceContainerLow = Color(0xFF171C1F),
    surfaceContainer = Color(0xFF1B2023), surfaceContainerHigh = Color(0xFF262B2D), surfaceContainerHighest = Color(0xFF303538),
)

/** 自定义种子（暗）：种子驱动 primary + 反差前景，其余取 brandDark（抄主 App customScheme 的暗色分支）。 */
private fun customDark(seed: Long): ColorScheme {
    val base = brandDark()
    val primary = Color(seed.toInt() and 0x00FFFFFF or 0xFF000000.toInt())
    val onPrimary = if (primary.luminance() > 0.5f) Color(0xFF1E1E2E) else Color(0xFFF5F5F5)
    return base.copy(primary = primary, onPrimary = onPrimary, surfaceTint = primary)
}

/** 系统 Monet 暗（API31+ 用官方动态色）；低版本回退 brandDark。 */
private fun monetDark(context: Context): ColorScheme =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dynamicDarkColorScheme(context) else brandDark()

/**
 * 读共享 `theme.json`（主 App 发布的 colorSource+customSeed），解析出终端要用的**暗色**配色。
 * 终端一律深色（见文件头注释：浅色下 VT 割裂/发灰），所以只同步「取色」、始终取各来源的深色变体。
 * 读不到/FALLBACK/未知 → brandDark（Arix 蓝，原样）。
 */
internal fun resolveTermScheme(context: Context): ColorScheme {
    val (source, seed) = readSharedTheme() ?: return brandDark()
    return when (source) {
        "WALLPAPER", "MONET" -> monetDark(context)
        "OCEAN" -> oceanDark()
        "CUSTOM" -> customDark(seed)
        else -> brandDark()
    }
}

/**
 * theme.json 的进程内缓存。
 *
 * 这是**外部存储上的文件**，而每个 Activity 冷启都要读它（Compose 侧 `remember(ctx)` 一次、
 * View 侧 `ArixViewColors.of()` 又一次、ExtraKeysView 再一次），全都落在启动最紧张的那一帧上。
 * 主 App 改主题后要重开终端才生效——本来就是这个约定，那么进程内读一次就够了。
 */
@Volatile private var sharedThemeCache: Pair<String, Long>? = null
@Volatile private var sharedThemeRead = false

private fun readSharedTheme(): Pair<String, Long>? {
    if (sharedThemeRead) return sharedThemeCache
    synchronized(ArixThemeLock) {
        if (sharedThemeRead) return sharedThemeCache
        sharedThemeCache = try {
            val f = java.io.File(android.os.Environment.getExternalStorageDirectory(), "Arix/theme.json")
            if (!f.isFile || f.length() > 64 * 1024) null
            else {
                val o = org.json.JSONObject(f.readText())
                o.optString("colorSource", "FALLBACK") to o.optLong("customSeed", 0xFF89B4FAL)
            }
        } catch (_: Exception) { null }
        sharedThemeRead = true
        return sharedThemeCache
    }
}

private val ArixThemeLock = Any()

/** 圆角刻度对齐主 App 的 EXPRESSIVE（8/12/18/24/32）——那是主 App 的默认档。 */
private val ArixShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp),
)

/**
 * 强调色三兄弟（成功/警告/信息）。它们不在 M3 色板里，单列一份。
 * 锁深色后只保留深色取值（浅底那档已随「跟随系统」一起删掉）。
 */
@Immutable
data class ArixAccentColors(val success: Color, val warning: Color, val info: Color)

/** 深色品牌强调色（Catppuccin 的绿/黄/青）。 */
val ArixDarkAccents = ArixAccentColors(
    success = Color(0xFFA6E3A1),
    warning = Color(0xFFF9E2AF),
    info = Color(0xFF89DCEB),
)

val LocalArixAccents = staticCompositionLocalOf { ArixDarkAccents }

/**
 * 屏幕适配：圆屏被表圈切掉四角、圆角矩形屏被设备圆角裁掉边缘，贴边内容要往里收。
 *
 * 主 App 那边是用户在个性化页手调的（LocalScreenFit）；终端没有设置页，也不值得为它开一页，
 * 所以这里**自动判**：`configuration.isScreenRound` 为真就按屏幕短边取一个保守比例。
 * 比例取短边的 5.5%（贴边浮层 9%）——圆屏上四角被切掉的弦高大约就是这个量级，
 * 再多会让本来就窄的终端列数掉一截。
 */
@Immutable
data class TermScreenFit(
    val insetH: Dp = 0.dp,
    val insetV: Dp = 0.dp,
    /** 贴边浮着的东西（顶栏/底栏/浮层）被切得更狠，单独一个更大的量。 */
    val floatInset: Dp = 0.dp,
)

val LocalTermScreenFit = staticCompositionLocalOf { TermScreenFit() }

/** View 侧也要这个量（TermActivity 的顶栏 / ExtraKeysView 是纯 View）。返回 px。 */
fun screenFitInsetPx(context: Context): Int {
    val cfg = context.resources.configuration
    if (!cfg.isScreenRound) return 0
    val dm = context.resources.displayMetrics
    return (min(dm.widthPixels, dm.heightPixels) * 0.055f).toInt()
}

@Composable
fun ArixTerminalTheme(content: @Composable () -> Unit) {
    val cfg = LocalConfiguration.current
    val ctx = LocalContext.current
    // 取色同步主 App：读共享 theme.json 解析取色（始终取深色变体）。读不到就 brandDark。
    // 进入页面时读一次即可（终端多是重新打开的；在主 App 改完色再回已开着的终端不即时刷，属可接受边界）。
    val scheme = remember(ctx) { resolveTermScheme(ctx) }
    val fit = remember(cfg.isScreenRound, cfg.screenWidthDp, cfg.screenHeightDp) {
        if (!cfg.isScreenRound) TermScreenFit()
        else {
            val shortSide = min(cfg.screenWidthDp, cfg.screenHeightDp)
            TermScreenFit(
                insetH = (shortSide * 0.055f).dp,
                insetV = (shortSide * 0.055f).dp,
                floatInset = (shortSide * 0.09f).dp,
            )
        }
    }
    CompositionLocalProvider(
        LocalArixAccents provides ArixDarkAccents,
        LocalTermScreenFit provides fit,
        // 可读性兜底：MaterialTheme 本身不设 LocalContentColor，没被 Surface 包住的
        // Text（如 PkgRow 标题）会落到默认的**纯黑**——深色底上等于隐形。这里把默认前景
        // 顶成 onSurface（近白），凡是没显式给色的文字都自动高对比，不再看不清。
        LocalContentColor provides scheme.onSurface,
    ) {
        MaterialTheme(colorScheme = scheme, shapes = ArixShapes, content = content)
    }
}

/**
 * 供 View 侧（TermActivity 的顶栏、ExtraKeysView）取同一套色，别再各写各的十六进制。
 * 锁深色后是一份**编译期常量**色板，onCreate 里取一次即可。
 */
@Immutable
class ArixViewColors private constructor(scheme: ColorScheme, accents: ArixAccentColors) {
    val background = scheme.background.toArgb()
    val surface = scheme.surface.toArgb()
    val surfaceContainerHigh = scheme.surfaceContainerHigh.toArgb()
    val surfaceContainerHighest = scheme.surfaceContainerHighest.toArgb()
    val onSurface = scheme.onSurface.toArgb()
    val onSurfaceVariant = scheme.onSurfaceVariant.toArgb()
    val primary = scheme.primary.toArgb()
    val onPrimary = scheme.onPrimary.toArgb()
    val secondaryContainer = scheme.secondaryContainer.toArgb()
    val onSecondaryContainer = scheme.onSecondaryContainer.toArgb()
    val warning = accents.warning.toArgb()
    val outlineVariant = scheme.outlineVariant.toArgb()

    companion object {
        // View 侧（顶栏/抽屉/ExtraKeys）同样走取色同步：读共享 theme.json 解析出深色配色。
        fun of(context: Context): ArixViewColors =
            ArixViewColors(resolveTermScheme(context), ArixDarkAccents)
    }
}

internal val NoShape: Shape = RectangleShape
