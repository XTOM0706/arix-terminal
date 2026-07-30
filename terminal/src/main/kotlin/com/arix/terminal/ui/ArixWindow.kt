package com.arix.terminal.ui

import android.app.Activity
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.view.WindowManager
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.arix.terminal.R

// ============================================================
// 全屏（edge-to-edge）与换页转场 —— 三个页面共用一份，别各写各的
// ============================================================

/**
 * 全屏铺满：内容延伸到系统栏后面、系统栏透明、允许画进挖孔区。
 *
 * `LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES` 而不是 ALWAYS：ALWAYS 会连长边的挖孔一起铺，
 * 横屏时终端字符区容易被侧边挖孔切掉一列；SHORT_EDGES 只吃短边（也就是通常的顶部挖孔/水滴），
 * 再配合各页按 displayCutout inset 让位，就既没黑边也不切字。
 *
 * App 已锁品牌深色（见 ArixTheme），系统栏透明、底下永远是深色内容，所以系统栏图标一律走
 * **浅色（白）图标**，不再跟随系统深浅色——跟随的话系统浅色时会给深色图标，压在深内容上看不见。
 */
fun Activity.setupArixWindow() {
    WindowCompat.setDecorFitsSystemWindows(window, false)
    // 「半透明系统栏」这套老 flag 会让系统自己往栏里刷一层灰渐变，且 statusBarColor 设了不认；
    // 必须先清掉它、再声明由应用来画系统栏背景，透明才真的透明（API 26~29 上尤其明显）。
    window.clearFlags(
        WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS or
            WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION
    )
    window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
    window.statusBarColor = AndroidColor.TRANSPARENT
    window.navigationBarColor = AndroidColor.TRANSPARENT
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }
    // 固定深色内容 → 系统栏要浅色（白）图标，不跟随系统（appearance-light = false）。
    WindowInsetsControllerCompat(window, window.decorView).apply {
        isAppearanceLightStatusBars = false
        isAppearanceLightNavigationBars = false
    }
}

/**
 * 页面该让开的那圈 —— **系统栏 + 挖孔，故意不含 IME**。
 *
 * 键盘让位这件事本项目有一条真机教训（主 App ChatScreen 第 1522 行那段注释）：
 * 本工程 targetSdk=28 且各 Activity 声明了 `windowSoftInputMode=adjustResize`，
 * 走的是 R 之前的旧规则——**键盘弹出时系统已经把窗口 resize 过一次**了。
 * 这时再叠一个 imePadding()/safeDrawing（safeDrawing 是含 ime 的）就是**双重让位**，
 * 输入框会被顶到键盘上方整整一个键盘高度的半空中。
 * 静态推理会得出"edge-to-edge 下窗口不 resize、必须自己让位"的相反结论，但实机不是这样，
 * 这条以真机为准。所以这里只 union 了 systemBars 与 displayCutout。
 */
private val ArixSafeInsets: WindowInsets
    @Composable get() = WindowInsets.systemBars.union(WindowInsets.displayCutout)

/** 顶部让位（状态栏 / 顶部挖孔）。给顶栏用。 */
@Composable
fun Modifier.arixSafeTop(): Modifier =
    this.windowInsetsPadding(ArixSafeInsets.only(WindowInsetsSides.Top))

/** 底部让位（导航栏 / 手势条）。给底栏用。 */
@Composable
fun Modifier.arixSafeBottom(): Modifier =
    this.windowInsetsPadding(ArixSafeInsets.only(WindowInsetsSides.Bottom))

/** 左右让位（横屏时的挖孔/导航栏）。给整页根容器用。 */
@Composable
fun Modifier.arixSafeSides(): Modifier =
    this.windowInsetsPadding(ArixSafeInsets.only(WindowInsetsSides.Horizontal))

/**
 * 圆屏内缩：贴边的东西（顶栏内容、底栏按钮）在圆表盘上会被表圈切掉，往里收一点。
 * 方屏上 [TermScreenFit] 全是 0，这个 modifier 就是个空操作。
 */
@Composable
fun Modifier.arixRoundFit(): Modifier {
    val fit = LocalTermScreenFit.current
    return this.padding(horizontal = fit.insetH)
}

/** 悬浮/贴边更狠的那一层（浮层、吐司）用更大的量。 */
@Composable
fun Modifier.arixFloatFit(): Modifier {
    val fit = LocalTermScreenFit.current
    return this.padding(horizontal = fit.floatInset)
}

// ============================================================
// Activity 之间的换页转场
// ============================================================

/**
 * Android 14 起 `overridePendingTransition` 对 targetSdk≥34 的应用失效，官方改口 API 是
 * `overrideActivityTransition`（在 onCreate 里声明，而不是在跳转之后补一句）。
 * 本模块 targetSdk 钉在 28，旧 API 其实还管用，但两条路都接上更省心：新系统走新 API，
 * 老系统走旧 API，将来 targetSdk 抬上去也不用回头改。
 *
 * 注意：**系统「窗口动画缩放 = 0」会直接掐掉 Activity 转场**，这层是系统 WindowManager 干的，
 * 应用侧无解（页面内的动画我们用 withFrameNanos 绕开了，见 ArixMotion）。
 */
fun Activity.installArixTransitions() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        overrideActivityTransition(
            Activity.OVERRIDE_TRANSITION_OPEN, R.anim.arix_open_enter, R.anim.arix_open_exit,
        )
        overrideActivityTransition(
            Activity.OVERRIDE_TRANSITION_CLOSE, R.anim.arix_close_enter, R.anim.arix_close_exit,
        )
    }
}

/** 前进：新页从右侧推进来。 */
@Suppress("DEPRECATION")
fun Activity.startActivityAnimated(intent: Intent) {
    startActivity(intent)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        overridePendingTransition(R.anim.arix_open_enter, R.anim.arix_open_exit)
    }
}

/**
 * 后退：当前页滑回右侧。
 * 各页在 `override fun finish()` 里调这个，才能把系统返回键、返回手势、页内退出按钮
 * 这几条路径**一次盖全**（只在按钮回调里补一句的话，按系统返回就没动画）。
 */
@Suppress("DEPRECATION")
fun Activity.applyCloseTransition() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        overridePendingTransition(R.anim.arix_close_enter, R.anim.arix_close_exit)
    }
}
