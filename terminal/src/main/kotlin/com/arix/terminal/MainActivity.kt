package com.arix.terminal

import android.app.Activity
import android.os.Bundle
import android.widget.TextView
import com.arix.terminal.ui.ArixViewColors
import com.arix.terminal.ui.applyCloseTransition
import com.arix.terminal.ui.installArixTransitions
import com.arix.terminal.ui.screenFitInsetPx
import com.arix.terminal.ui.setupArixWindow

/**
 * 极简状态页。终端本身由 Arix 主 App 驱动、在主 App 里渲染；
 * 这个 Activity 只是让第二个 APK 能被安装/点开、看环境是否就绪（也方便 P2 真机单测）。
 */
class MainActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setupArixWindow()
        installArixTransitions()
        val colors = ArixViewColors.of(this)
        val ready = TerminalEnv.isInstalled(this)
        val tv = TextView(this).apply {
            text = buildString {
                append("Arix 终端后端\n\n")
                append("环境：").append(if (ready) "已安装" else "未安装").append("\n")
                append("前缀：").append(TerminalEnv.prefixDir(this@MainActivity).absolutePath).append("\n\n")
                append("由 Arix 主 App 通过绑定服务驱动。")
            }
            textSize = 15f
            setPadding(48, 64, 48, 48)
            setTextColor(colors.onSurface)
            setBackgroundColor(colors.background)
        }
        setContentView(tv)
        // 这页是纯 TextView，没有自己的 Scaffold；系统栏让位只能在这里按 inset 现补。
        // 同样只吃 systemBars + 挖孔，不碰 IME（本页没有输入框，但保持全模块一个规矩）。
        val round = screenFitInsetPx(this)
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(tv) { v, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            v.setPadding(48 + bars.left + round, 64 + bars.top, 48 + bars.right + round, 48 + bars.bottom)
            insets
        }
    }

    override fun finish() {
        super.finish()
        applyCloseTransition()
    }
}
