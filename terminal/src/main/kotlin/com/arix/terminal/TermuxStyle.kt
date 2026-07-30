package com.arix.terminal

import android.content.Context
import android.graphics.Typeface
import android.util.Log
import com.termux.terminal.TerminalColors
import com.termux.view.TerminalView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties

/**
 * 第三方「美化包」的落点适配。
 *
 * 这类包（oh-my-termux / termux-style 之类）的通行做法是往 `$HOME/.termux/` 写
 * `colors.properties` + `font.ttf`，然后调 `termux-reload-settings` 让官方 Termux App 重读。
 * 我们是独立 App + proot，那条广播发给的是 com.termux（本机根本没装），所以**只有我们自己读**才算数——
 * 在此之前宿主侧压根没碰过这两个文件，装了美化包等于没装。
 *
 * 文件位置无需猜：guest 的 HOME 就是 [TerminalEnv.GUEST_HOME]，proot `-r rootfs` 之下它的宿主真实路径
 * 正是 [TerminalEnv.homeDir]，所以美化包写进去的东西宿主直接就能读到。
 */
object TermuxStyle {
    private const val TAG = "TermuxStyle"

    /** 配色文件按行解析，双重上限：整包字节数 + 行数。曾有 readText() 读大文件把 app 撑爆的前科，这里不给机会。 */
    private const val MAX_COLORS_BYTES = 64 * 1024
    private const val MAX_COLORS_LINES = 512

    /** 字体交给 Typeface 自己 mmap，不进堆；只挡明显不是字体的巨物，省得系统解析器白忙。 */
    private const val MAX_FONT_BYTES = 32L * 1024 * 1024

    /** 只认这几个键，其余一律丢弃——vendor 的 updateWith 见到不认识的键会直接抛异常，绝不能让它抛到终端起不来。 */
    private val KEY_RE = Regex("^(foreground|background|cursor|color([0-9]|[1-9][0-9]|1[0-9]{2}|2[0-4][0-9]|25[0-5]))$")

    /** 解析结果。两项都可能为 null，意思是「这一项用默认」，而不是失败。 */
    data class Style(val colors: Properties?, val typeface: Typeface?)

    private fun styleDir(ctx: Context): File = File(TerminalEnv.homeDir(ctx), ".termux")

    /** 磁盘 IO 全在这儿，调用方只在 Main 上拿结果。 */
    suspend fun load(ctx: Context): Style = withContext(Dispatchers.IO) {
        Style(loadColors(File(styleDir(ctx), "colors.properties")), loadFont(File(styleDir(ctx), "font.ttf")))
    }

    /**
     * 应用到 View / Emulator。
     *
     * 配色的契约是 vendor 那套静态调色板：`TerminalColors.COLOR_SCHEME` 存的是**默认色**，
     * 每个 TerminalColors 实例在 reset() 时才从它拷一份当前色。所以改完静态表还要对活着的
     * emulator 调一次 reset()，否则要等下次 OSC 4 复位才看得见。
     */
    fun apply(view: TerminalView, style: Style) {
        try {
            // 传 null（没有配色文件）也要走一遍：把上一轮用户配色清回默认，否则删了美化包还残留。
            TerminalColors.COLOR_SCHEME.updateWith(style.colors ?: Properties())
        } catch (e: Exception) {
            // 预校验之后理论上进不来；真进来了说明有漏网的键，回默认配色，终端照常能用。
            Log.w(TAG, "配色应用失败，回退默认：${e.message}")
            try { TerminalColors.COLOR_SCHEME.updateWith(Properties()) } catch (_: Exception) {}
        }
        try { view.mEmulator?.mColors?.reset() } catch (_: Exception) {}

        // 用户选什么字体就用什么（哪怕不是等宽，那是他自己的选择）；只有加载不出来才回落等宽默认。
        try { view.setTypeface(style.typeface ?: Typeface.MONOSPACE) } catch (_: Exception) {}

        try { view.onScreenUpdated() } catch (_: Exception) {}
    }

    // ============================================================
    // 内置美化：配色预设 + 字体 —— 由设置页写进 ~/.termux/，返回 TermActivity 时 onResume→refreshStyle 自动生效
    // ============================================================
    private const val UI_PREFS = "term_ui"
    private const val KEY_PRESET = "colors_preset"
    const val PRESET_DEFAULT = "default"   // 无配色文件 = vendor 默认

    data class ColorPreset(val id: String, val name: String, val content: String)

    /** 全用 #rrggbb + 只用 foreground/background/cursor/color0..15，落进 [KEY_RE] 白名单，稳过 updateWith。 */
    val COLOR_PRESETS: List<ColorPreset> = listOf(
        ColorPreset("tokyonight", "东京夜", """
            background=#1a1b26
            foreground=#c0caf5
            cursor=#c0caf5
            color0=#15161e
            color1=#f7768e
            color2=#9ece6a
            color3=#e0af68
            color4=#7aa2f7
            color5=#bb9af7
            color6=#7dcfff
            color7=#a9b1d6
            color8=#414868
            color9=#f7768e
            color10=#9ece6a
            color11=#e0af68
            color12=#7aa2f7
            color13=#bb9af7
            color14=#7dcfff
            color15=#c0caf5
        """.trimIndent()),
        ColorPreset("dracula", "德古拉", """
            background=#282a36
            foreground=#f8f8f2
            cursor=#f8f8f2
            color0=#21222c
            color1=#ff5555
            color2=#50fa7b
            color3=#f1fa8c
            color4=#bd93f9
            color5=#ff79c6
            color6=#8be9fd
            color7=#f8f8f2
            color8=#6272a4
            color9=#ff6e6e
            color10=#69ff94
            color11=#ffffa5
            color12=#d6acff
            color13=#ff92df
            color14=#a4ffff
            color15=#ffffff
        """.trimIndent()),
        ColorPreset("gruvbox", "Gruvbox 暗", """
            background=#282828
            foreground=#ebdbb2
            cursor=#ebdbb2
            color0=#282828
            color1=#cc241d
            color2=#98971a
            color3=#d79921
            color4=#458588
            color5=#b16286
            color6=#689d6a
            color7=#a89984
            color8=#928374
            color9=#fb4934
            color10=#b8bb26
            color11=#fabd2f
            color12=#83a598
            color13=#d3869b
            color14=#8ec07c
            color15=#ebdbb2
        """.trimIndent()),
        ColorPreset("nord", "Nord", """
            background=#2e3440
            foreground=#d8dee9
            cursor=#d8dee9
            color0=#3b4252
            color1=#bf616a
            color2=#a3be8c
            color3=#ebcb8b
            color4=#81a1c1
            color5=#b48ead
            color6=#88c0d0
            color7=#e5e9f0
            color8=#4c566a
            color9=#bf616a
            color10=#a3be8c
            color11=#ebcb8b
            color12=#81a1c1
            color13=#b48ead
            color14=#8fbcbb
            color15=#eceff4
        """.trimIndent()),
    )

    private fun colorsFile(ctx: Context) = File(styleDir(ctx), "colors.properties")
    private fun fontFile(ctx: Context) = File(styleDir(ctx), "font.ttf")

    /** 当前选中的配色 id（给设置页高亮用）；无记录 = 默认。 */
    fun selectedPresetId(ctx: Context): String =
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).getString(KEY_PRESET, PRESET_DEFAULT) ?: PRESET_DEFAULT

    /** 选一套配色：写进 colors.properties（default = 删文件回 vendor 默认）。返回 TermActivity 时自动重读生效。 */
    fun applyPreset(ctx: Context, id: String) {
        val dir = styleDir(ctx); if (!dir.exists()) dir.mkdirs()
        if (id == PRESET_DEFAULT) {
            runCatching { colorsFile(ctx).delete() }
        } else {
            val p = COLOR_PRESETS.firstOrNull { it.id == id } ?: return
            runCatching { colorsFile(ctx).writeText(p.content + "\n") }
        }
        ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE).edit().putString(KEY_PRESET, id).apply()
    }

    fun hasFont(ctx: Context): Boolean = fontFile(ctx).let { it.isFile && it.length() > 0 }

    /** 从 SAF 选中的字体复制成 font.ttf（写临时再改名，避免读到写一半）。返回是否成功。 */
    fun setFontFromUri(ctx: Context, uri: android.net.Uri): Boolean {
        return try {
            val dir = styleDir(ctx); if (!dir.exists()) dir.mkdirs()
            val dest = fontFile(ctx); val tmp = File(dir, "font.ttf.tmp")
            val ins = ctx.contentResolver.openInputStream(uri) ?: return false
            ins.use { input -> tmp.outputStream().use { input.copyTo(it) } }
            if (tmp.length() > MAX_FONT_BYTES || tmp.length() == 0L) { tmp.delete(); false }
            else { if (dest.exists()) dest.delete(); tmp.renameTo(dest) }
        } catch (e: Exception) { Log.w(TAG, "设置字体失败：${e.message}"); false }
    }

    /** 恢复默认等宽字体（删 font.ttf）。 */
    fun clearFont(ctx: Context) { runCatching { fontFile(ctx).delete() } }

    /**
     * 手写逐行解析而不是 Properties.load()：一来能顺手卡住体积上限，
     * 二来能把格式错的行**单独丢掉**而不是整份文件作废——美化包质量参差，一行写歪不该让整套配色失效。
     */
    private fun loadColors(f: File): Properties? {
        if (!f.isFile || f.length() > MAX_COLORS_BYTES) return null
        val props = Properties()
        try {
            f.bufferedReader().use { r ->
                var lines = 0
                while (lines++ < MAX_COLORS_LINES) {
                    val line = r.readLine() ?: break
                    val s = line.trim()
                    if (s.isEmpty() || s.startsWith('#') || s.startsWith('!')) continue
                    val eq = s.indexOf('=')
                    if (eq <= 0) continue
                    val key = s.substring(0, eq).trim()
                    val value = s.substring(eq + 1).trim()
                    if (KEY_RE.matches(key) && isParsableColor(value)) props.setProperty(key, value)
                }
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            Log.w(TAG, "读 colors.properties 失败：${e.message}")
            return null
        }
        return if (props.isEmpty) null else props
    }

    /**
     * 复刻 vendor `TerminalColors.parse` 能接受的形式（它是包私有的，跨包调不到）。
     * 这层预校验的唯一目的：别让不合法的值走进 updateWith 触发 IllegalArgumentException。
     */
    private fun isParsableColor(v: String): Boolean = when {
        v.startsWith("#") -> {
            val body = v.substring(1)
            body.length % 3 == 0 && body.isNotEmpty() && body.length <= 12 && body.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        }
        v.startsWith("rgb:") -> {
            val parts = v.substring(4).split('/')
            parts.size == 3 && parts.all { p -> p.length in 1..4 && p.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' } }
        }
        else -> false
    }

    private fun loadFont(f: File): Typeface? {
        if (!f.isFile || f.length() == 0L || f.length() > MAX_FONT_BYTES) return null
        return try {
            Typeface.createFromFile(f)
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            // createFromFile 对坏字体会抛 RuntimeException，吞掉即可——回落等宽字体总比终端起不来强。
            Log.w(TAG, "加载 font.ttf 失败，用等宽默认：${e.message}")
            null
        }
    }
}
