package com.arix.terminal

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import kotlin.math.ceil
import kotlin.math.max

/**
 * 启动信息（fastfetch / 自定义 logo）—— 进终端时先亮一屏「这是什么机器、什么系统」。
 *
 * 三条设计前提（都是读码/调研得出的，别凭印象改）：
 *
 *  1. **我们的终端画不了真图**。vendor 的 TerminalEmulator 不支持 sixel/kitty/iterm 图形协议
 *     （sixel 还会满屏乱码），但 **24bit 真彩色是全支持的**。所以「显示图片」= 宿主侧把图片
 *     转成带 ANSI 颜色的字符画（[TextArt]），再当普通文本打印。vendor 零改动。
 *
 *  2. **钩子不能挂在 [TermBeautify] 的问候条上**。`TermBeautify.apply()` 在美化选 `off` 时会
 *     **删掉 `.arixrc.sh`**，启动信息会跟着一起消失。所以本文件自己写一套钩子，和提示符美化
 *     互不干涉（标记名也换成 `# >>> Arix fetch >>>`，别和它那块打架）。
 *
 *  3. **必须只对交互登录生效**。非交互命令走 `shell -l -c '…'`，`-l` 同样会 source /etc/profile；
 *     不加 `case $- in *i*)` 这道门，开场白会**灌进 AI 的 linux_exec 结果里**——本仓修过一次
 *     （见 [DistroProvision] 里 00-arix-provision.sh 的同款交互门），别再犯第二次。
 *
 * 三种环境的分工：
 *
 * | 环境 | 钩子 | logo | fastfetch |
 * |---|---|---|---|
 * | Termux | `$PREFIX/etc/profile.d/01-arix-fetch.sh` | `~/.config/fastfetch/logo.txt` | `pkg install fastfetch` 有 |
 * | OCI 发行版 | `<rootfs>/etc/profile.d/01-arix-fetch.sh` | `<home>/.config/fastfetch/logo.txt` | 见 [installFastfetchCommand] 的版本警告 |
 * | 系统终端 (mksh) | `~/.mkshrc` 标记块（`$ENV` 指向它） | `~/.arix-logo.txt` | **装不了，无包管理器 → 只能 cat 字符画** |
 */
object FetchSetup {

    private const val TAG = "FetchSetup"
    private const val UI_PREFS = "term_ui"

    /**
     * **rc 文件（`.mkshrc` / `.bashrc` / `.arixrc.sh` …）的全局写锁**。
     *
     * 这些文件都是 read-modify-write 的标记块替换：本文件的 [hookBlock] / [unhookBlock] 与
     * **提示符美化**（`TermBeautify.apply()`）改的是同一批文件。两边并发（用户快速连点两个开关）
     * 会 lost update —— 后写的那份基于旧内容，另一块标记凭空消失。
     *
     * 放在这里是因为两边都能引用到；**任何会读改写 rc 文件的入口都要先拿这把锁**：
     * `com.arix.terminal.FetchSetup.rcMutex`（suspend 侧 `rcMutex.withLock { … }`，
     * 非 suspend 侧 `runBlocking { rcMutex.withLock { … } }`）。
     */
    internal val rcMutex = Mutex()

    /**
     * **进程级**作用域。设置页的 `rememberCoroutineScope()` 会随 Composable 销毁而取消
     * ——点「关闭」后立刻返回，prefs 已经记成 off、`uninstall()` 却没跑完，磁盘和 prefs 永久不一致
     * （全仓没有任何地方在启动时补做 apply）。Activity 的 `lifecycleScope` 同样会跟着 Activity 死，
     * 所以落盘必须挂在不随页面生命周期取消的作用域上（关键段再套一层 [NonCancellable] 兜底）。
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ---- prefs（跟随本模块既有的扁平小写下划线命名）----
    private const val KEY_MODE = "fetch_mode"
    private const val KEY_ART = "fetch_art_mode"
    private const val KEY_COLS = "fetch_cols"

    const val MODE_OFF = "off"
    const val MODE_BUILTIN = "builtin"
    const val MODE_IMAGE = "image"
    const val MODE_ASCII = "ascii"

    const val ART_HALF = "half"
    const val ART_BRAILLE = "braille"
    const val ART_ASCII = "ascii"

    const val COLS_DEFAULT = 20
    const val COLS_MIN = 8
    const val COLS_MAX = 60

    /** 图片交给 BitmapFactory 采样解码，不整张进堆；这个上限只是挡明显不是图的巨物。 */
    private const val MAX_IMAGE_BYTES = 16L * 1024 * 1024
    /** 字符画文本要整份读进内存再原样打印，给小一点。 */
    private const val MAX_ASCII_BYTES = 256L * 1024
    /** 只有字节上限挡不住「一行一个字符的 20 万行文件」——再加一道行数闸，超了直接截断。 */
    private const val MAX_ASCII_LINES = 500

    /** 解码后最长边的像素上限：字符画最多 60 列，再大的源图纯属白烧内存。 */
    private const val DECODE_MAX_EDGE = 1024

    // 终端字号（与 TermActivity 同一份 prefs；它那几个常量在 private companion 里，跨类取不到）
    private const val FONT_SP_KEY = "font_sp"
    private const val FONT_SP_DEFAULT = 15
    private const val FONT_SP_MIN = 6
    private const val FONT_SP_MAX = 32

    private const val SCRIPT_NAME = "01-arix-fetch.sh"
    private const val MARKER = "# >>> Arix fetch >>>"
    private const val MARKER_END = "# <<< Arix fetch <<<"

    // ============================================================
    // 一、prefs
    // ============================================================
    private fun sp(ctx: Context) = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)

    fun mode(ctx: Context): String = sp(ctx).getString(KEY_MODE, MODE_OFF) ?: MODE_OFF
    fun setMode(ctx: Context, m: String) { sp(ctx).edit().putString(KEY_MODE, m).apply() }

    fun artMode(ctx: Context): String = sp(ctx).getString(KEY_ART, ART_HALF) ?: ART_HALF
    fun setArtMode(ctx: Context, m: String) { sp(ctx).edit().putString(KEY_ART, m).apply() }

    fun cols(ctx: Context): Int = sp(ctx).getInt(KEY_COLS, COLS_DEFAULT).coerceIn(COLS_MIN, COLS_MAX)
    fun setCols(ctx: Context, c: Int) { sp(ctx).edit().putInt(KEY_COLS, c.coerceIn(COLS_MIN, COLS_MAX)).apply() }

    // ============================================================
    // 二、用户选的素材落盘
    // ============================================================
    /**
     * 素材落点：共享目录 `/sdcard/Arix/shared/fetch`（四条启动路径都已 bind，任何环境里都看得见）。
     * 没有存储权限时回落到 App 私有目录——素材只有宿主侧读（转字符画在宿主做），私有目录一样够用。
     *
     * **刻意不用 `TermuxStyle.styleDir()`**：那个写死 Termux 家目录、不跟随 activeEnv，是个现成的坑。
     */
    private fun assetDir(ctx: Context): File {
        val shared = runCatching {
            File(TerminalEnv.sharedHostDir(), "fetch").takeIf { it.isDirectory || it.mkdirs() }
        }.getOrNull()
        return shared ?: File(ctx.filesDir, "fetch").apply { mkdirs() }
    }

    private fun imageFile(ctx: Context) = File(assetDir(ctx), "logo-src.img")
    private fun asciiFile(ctx: Context) = File(assetDir(ctx), "logo-src.txt")

    fun hasImage(ctx: Context): Boolean = imageFile(ctx).let { it.isFile && it.length() > 0 }
    fun hasAscii(ctx: Context): Boolean = asciiFile(ctx).let { it.isFile && it.length() > 0 }

    /**
     * 从 SAF 选中的图片复制进来（写 `.tmp` 再改名，避免读到写一半）。**调用方必须在 IO 线程**——
     * 主线程拷十几 MB 直接 ANR，和之前修过的「主线程拷大图/大字体」是同一类坑。
     */
    fun setImageFromUri(ctx: Context, uri: Uri): Boolean = copyIn(ctx, uri, imageFile(ctx), MAX_IMAGE_BYTES)

    /** 同上，自定义 ASCII 文本。 */
    fun setAsciiFromUri(ctx: Context, uri: Uri): Boolean = copyIn(ctx, uri, asciiFile(ctx), MAX_ASCII_BYTES)

    /** 清掉用户选的素材（图 / 字符画源文件）。关闭启动信息时由 [uninstallAll] 调用。 */
    fun clearAssets(ctx: Context) {
        runCatching { imageFile(ctx).delete() }
        runCatching { asciiFile(ctx).delete() }
        // .tmp 残骸也一起扫掉（老版本失败路径不删 tmp，留了一堆）
        runCatching { File(imageFile(ctx).path + ".tmp").delete() }
        runCatching { File(asciiFile(ctx).path + ".tmp").delete() }
    }

    /**
     * 复制素材进来。
     *
     * **边拷边计数**：老实现是整份 `copyTo` 落盘之后才看 `length()` —— 误选一个 4GB 的文件会先把存储写爆
     * 再说「太大了」。现在一超上限立刻中断、删 tmp。
     *
     * 失败路径一律在 `finally` 里清 tmp（异常/超限/空文件都算失败）。
     */
    private fun copyIn(ctx: Context, uri: Uri, dest: File, maxBytes: Long): Boolean {
        val parent = dest.parentFile
        parent?.mkdirs()
        val tmp = File(parent, dest.name + ".tmp")
        var ok = false
        try {
            val ins = ctx.contentResolver.openInputStream(uri) ?: return false
            var copied = 0L
            var overflow = false
            ins.use { input ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (copied + n > maxBytes) { overflow = true; break }
                        out.write(buf, 0, n)
                        copied += n
                    }
                    out.flush()
                }
            }
            if (overflow) { Log.w(TAG, "素材超过上限 $maxBytes 字节，已中止"); return false }
            if (copied == 0L) return false
            ok = swapIn(tmp, dest)
            return ok
        } catch (e: Exception) {
            Log.w(TAG, "复制素材失败：${e.message}"); return false
        } finally {
            if (!ok) runCatching { tmp.delete() }
        }
    }

    /**
     * 换上新文件：**旧的先改名到 `.old`，新的再改名上去，最后删 `.old`**。
     *
     * 老实现是「先 delete 旧的、再 rename 新的」——rename 万一失败（跨挂载点、SELinux、盘满），
     * 新旧两份就都没了。现在任何一步失败都能把旧的滚回来。
     */
    private fun swapIn(tmp: File, dest: File): Boolean {
        if (!dest.exists()) return tmp.renameTo(dest)
        val old = File(dest.parentFile, dest.name + ".old")
        runCatching { old.delete() }
        if (!dest.renameTo(old)) return false      // 旧的挪不动就别硬来：旧文件原样保住
        return if (tmp.renameTo(dest)) {
            runCatching { old.delete() }; true
        } else {
            runCatching { old.renameTo(dest) }     // 回滚
            false
        }
    }

    // ============================================================
    // 三、字体度量 → 字符格宽高比
    // ============================================================
    /**
     * 一个字符格的 **高 / 宽**（typical 等宽字体约 2.0）。img2text 是硬编码 0.5 的，我们有真实度量就别猜。
     *
     * ⚠️ **方向别搞反**：[TextArt.Options.cellAspect] 要的是 `fontLineSpacing / fontWidth`（≈2），
     * 不是宽/高（≈0.5）。初版这里返回的是宽/高、还把区间钳在 0.2..1.5，
     * 于是 `rows = cols * srcH / (srcW * aspect)` 算出来是正确值的约 4 倍 —— 方图被拉成一根竖条，
     * 且 0.5 是「合法但语义反了」的值，躲得过 TextArt 内部 `> 0.05f` 的哨兵，那个 `2f` 兜底永远不触发。
     *
     * 取法与 vendor 的 `terminal-view/src/main/java/com/termux/view/TerminalRenderer.java` 构造函数
     * （L61-64）逐行对齐：
     *   `mFontLineSpacing = (int) ceil(paint.getFontSpacing())` 、 `mFontWidth = paint.measureText("X")`
     * ——注意 vendor 量的是 `"X"` 不是 `"M"`，这里跟着它，好让结果和终端里真实排版一致。
     *
     * 设置页没有活着的 `TerminalView`，`TerminalRenderer` 实例拿不到（它的
     * `getFontWidth()` / `getFontLineSpacing()` 虽是 public，但没有实例可调），
     * 所以按 [TermActivity] 里的同一套参数（`term_ui/font_sp` 字号 × 屏幕 density、
     * 用户自定义字体或等宽默认）现造一个 Paint 算一遍。
     */
    fun cellAspect(ctx: Context, typeface: Typeface?): Float {
        return try {
            // TermActivity 的这几个常量在 `private companion object` 里，跨类拿不到，只能同值重列一遍
            val sp = ctx.getSharedPreferences(UI_PREFS, Context.MODE_PRIVATE)
                .getInt(FONT_SP_KEY, FONT_SP_DEFAULT)
                .coerceIn(FONT_SP_MIN, FONT_SP_MAX)
            // TermActivity 用的是 dp(sp) = sp * density 后调 setTextSize(px)，这里照搬
            val px = sp * ctx.resources.displayMetrics.density
            val paint = Paint().apply {
                this.typeface = typeface ?: Typeface.MONOSPACE
                textSize = px
            }
            val w = paint.measureText("X")
            val h = ceil(paint.fontSpacing).toInt()
            if (w > 0f && h > 0) (h / w).coerceIn(1.2f, 3.0f) else 2f
        } catch (e: Exception) {
            Log.w(TAG, "算字体度量失败，回落 2.0：${e.message}"); 2f
        }
    }

    // ============================================================
    // 四、生成 logo 文本
    // ============================================================
    /**
     * 内置兜底字符画：手表屏一屏都金贵，故意做得很矮。fastfetch 没装时就打它。
     * 配色走 256 色索引（任何 TERM 都认），与 [TermBeautify] 的取色一致。
     * ESC 写成 `\u001B` 转义而不是塞真字节——源码里放不可见控制字符，改起来看不见、diff 也读不懂。
     */
    private const val E = "\u001B"
    private const val BUILTIN_LOGO =
        "  $E[38;5;177m▄▄▄$E[0m   $E[1mArix$E[0m\n" +
            " $E[38;5;177m█$E[38;5;39m▀▀▀$E[38;5;177m█$E[0m  $E[38;5;245mterminal$E[0m\n" +
            "  $E[38;5;177m▀▀▀$E[0m\n"

    /**
     * 按当前模式生成要打印的文本。**耗时在这儿（解码 + 渲染），必须在 IO/Default 线程调用。**
     *
     * **不再静默回落 BUILTIN**：没选素材 / 素材读不出来时返回 null，由 [applyWith] 给用户一句明确的失败原因
     * （老实现「没选图也说已应用」，看着生效了其实是内置小字标）。
     *
     * @return null = 这个模式生不成文本（素材缺失 / 读不出 / 转不出来）。
     */
    private fun buildLogoText(ctx: Context, typeface: Typeface?): String? = when (mode(ctx)) {
        MODE_BUILTIN -> BUILTIN_LOGO
        MODE_ASCII -> readAsciiArt(ctx)
        MODE_IMAGE -> renderImage(ctx, typeface)
        else -> null
    }

    /**
     * 读用户那份字符画文本：**解码（编码探测）→ 洗控制序列 → 截行数**。
     * @return null = 文件缺失/超限/读不出/洗完是空的。
     */
    private fun readAsciiArt(ctx: Context): String? {
        val f = asciiFile(ctx).takeIf { it.isFile && it.length() in 1..MAX_ASCII_BYTES } ?: return null
        val raw = runCatching { decodeText(f.readBytes()) }.getOrNull() ?: return null
        return sanitizeArt(raw).takeIf { it.isNotBlank() }
    }

    // ------------------------------------------------------------
    // 4.1 编码探测：别写死 UTF-8
    // ------------------------------------------------------------
    /**
     * `File.readText()` 写死 UTF-8 且**坏字节静默替换成 U+FFFD** —— 一份 GBK 的 ascii art 进来就是满屏「�」。
     * 这里改成**严格模式试探**：UTF-8 严格解码通过就是 UTF-8（GBK 字节串几乎不可能是合法 UTF-8）；
     * 报错就换 GB18030（GBK 的超集，覆盖国内 ascii art 的绝大多数）；都不行才宽松 UTF-8 兜底。
     */
    private fun decodeText(bytes: ByteArray): String {
        val s = decodeStrict(bytes, Charsets.UTF_8)
            ?: GBK?.let { decodeStrict(bytes, it) }
            ?: String(bytes, Charsets.UTF_8)
        // 记事本存的 UTF-8 BOM（U+FEFF）别当成可打印字符打出来
        return if (s.isNotEmpty() && s[0].code == 0xFEFF) s.substring(1) else s
    }

    private val GBK: Charset? = runCatching { Charset.forName("GB18030") }
        .recoverCatching { Charset.forName("GBK") }
        .getOrNull()

    /** 严格解码：遇到非法/不可映射字节直接抛，返回 null —— 不产生 U+FFFD，所以「有没有坏字节」是确定的。 */
    private fun decodeStrict(bytes: ByteArray, cs: Charset): String? = try {
        cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: Exception) {
        null
    }

    // ------------------------------------------------------------
    // 4.2 控制序列过滤（**宿主侧生成时就洗干净**）
    // ------------------------------------------------------------
    /**
     * 把任意文件原样 `cat` 进终端 = 把终端交给这份文件。**必须在写进 logo.txt 之前洗**，
     * 不能指望 guest 侧的 cat 管道（那边没有可靠的过滤器，而且钩子是开机自动跑的）。
     *
     * 白名单只有两类：
     *  - **可打印字符 + 换行**；
     *  - **CSI SGR**（`ESC [ 参数 m`，参数只允许数字和 `;`）—— 字符画要的就是这个，24bit 真彩色也走它。
     *
     * 其余一律丢弃，包括：
     *  - `OSC`（`ESC ]`）：`OSC 52` 会**静默改写系统剪贴板**、`OSC 0/2` 改窗口标题；
     *  - `DCS`（`ESC P`）：termcap 查询那条回显式命令注入链，被「开机自动 cat」变成自动触发；
     *  - 其它 CSI（`ESC[?1049h` 换屏、`ESC[r` 改滚动区、`ESC[?7l` 禁自动换行）→ 会话直接废掉；
     *  - `\r`（回车覆盖行首，能把已打印内容抹掉重写）、其它 <0x20 控制字节、`DEL`、
     *    以及 C1 区（0x80..0x9F，8-bit 形式的 CSI/OSC/DCS 引导符）。
     *
     * `\t` 展开成 4 个空格（终端 tab stop 与我们算的列宽对不上，展开最省心）。
     * 顺带做行数上限（[MAX_ASCII_LINES]）。
     */
    internal fun sanitizeArt(raw: String): String {
        val out = StringBuilder(raw.length)
        var lines = 0
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            when {
                c.code == 0x1B -> {   // ESC
                    // 只放行 ESC [ (数字|;)* m
                    var passed = false
                    if (i + 1 < n && raw[i + 1] == '[') {
                        var k = i + 2
                        while (k < n && (raw[k] in '0'..'9' || raw[k] == ';')) k++
                        if (k < n && raw[k] == 'm') {
                            out.append(raw, i, k + 1)
                            i = k + 1
                            passed = true
                        }
                    }
                    if (!passed) i = skipEscape(raw, i)   // 整条吃掉，别把参数当正文漏出去
                }
                c == '\n' -> {
                    out.append('\n')
                    i++
                    if (++lines >= MAX_ASCII_LINES) break
                }
                c == '\t' -> { out.append("    "); i++ }
                c.code < 0x20 || c.code == 0x7F || c.code in 0x80..0x9F -> i++
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** 从 `start`（ESC 的位置）起吃掉一整条转义序列，返回它后面第一个字符的下标。 */
    private fun skipEscape(s: String, start: Int): Int {
        val n = s.length
        var i = start + 1
        if (i >= n) return n
        return when (s[i]) {
            // CSI：参数字节 0x30-0x3F → 中间字节 0x20-0x2F → 末字节 0x40-0x7E
            '[' -> {
                i++
                while (i < n && s[i].code in 0x30..0x3F) i++
                while (i < n && s[i].code in 0x20..0x2F) i++
                if (i < n) i + 1 else n
            }
            // OSC / DCS / SOS / PM / APC：吃到 ST(`ESC \`) 或 BEL 为止
            ']', 'P', 'X', '^', '_' -> {
                i++
                while (i < n) {
                    if (s[i].code == 0x07) return i + 1                                   // BEL
                    if (s[i].code == 0x1B && i + 1 < n && s[i + 1] == '\\') return i + 2  // ST = ESC \
                    i++
                }
                n
            }
            // nF 类（如 `ESC ( B` 换字符集）：中间字节串 + 一个末字节
            in ' '..'/' -> {
                while (i < n && s[i].code in 0x20..0x2F) i++
                if (i < n) i + 1 else n
            }
            // Fe/Fs/Fp：双字符转义
            else -> i + 1
        }
    }

    private fun renderImage(ctx: Context, typeface: Typeface?): String? {
        val f = imageFile(ctx)
        if (!f.isFile || f.length() == 0L || f.length() > MAX_IMAGE_BYTES) return null
        val bmp = decodeSampled(f) ?: return null
        return try {
            val opts = TextArt.Options(
                cols = cols(ctx),
                mode = when (artMode(ctx)) {
                    ART_BRAILLE -> TextArt.Mode.BRAILLE
                    ART_ASCII -> TextArt.Mode.ASCII
                    else -> TextArt.Mode.HALF_BLOCK
                },
                cellAspect = cellAspect(ctx, typeface),
            )
            TextArt.render(bmp, opts)
        } catch (e: Exception) {
            Log.w(TAG, "生成字符画失败：${e.message}"); null
        } finally {
            runCatching { bmp.recycle() }
        }
    }

    /** 两遍解码：先只读边界算采样率，再按采样率真解——16MB 的照片直接解会 OOM。 */
    private fun decodeSampled(f: File): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.absolutePath, bounds)
        var sample = 1
        val edge = max(bounds.outWidth, bounds.outHeight)
        while (edge / sample > DECODE_MAX_EDGE) sample *= 2
        BitmapFactory.decodeFile(
            f.absolutePath,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888   // 要 alpha：透明像素在字符画里输出空格
            },
        )
    } catch (e: Exception) {
        Log.w(TAG, "解码图片失败：${e.message}"); null
    }

    // ============================================================
    // 五、落地到某个环境
    // ============================================================
    /**
     * 环境的家目录在宿主上的真实位置 —— 直接用 [TermBeautify.homeOf]，别在这儿另写一份。
     * （初版因为「只准改本文件」的限制复制过一份，已收口成单一实现。）
     */
    private fun homeOf(ctx: Context, envId: String): File? = TermBeautify.homeOf(ctx, envId)

    /** 同一个家目录在**环境内部**看到的路径（写进脚本/配置里的必须是这个，不是宿主路径）。 */
    private fun guestHomeOf(ctx: Context, envId: String): String? = when (envId) {
        EnvRegistry.TERMUX -> TerminalEnv.GUEST_HOME
        // 系统终端没有 proot，容器内外是同一套路径
        EnvRegistry.SYSTEM -> TerminalEnv.systemHome(ctx).absolutePath
        else -> EnvRegistry.spec(ctx, envId)?.home
    }

    /**
     * 应用（或关闭）启动信息到指定环境。**下次起会话生效**（钩子是 shell 启动时读的）。
     * 内部全在 IO 线程做（解码图片 + 写好几个文件）。
     * @return null=成功；非 null=失败原因。
     */
    suspend fun apply(ctx: Context, envId: String): String? {
        // 字符画的格宽高比要按**用户真正在用的字体**算 —— 复用 TermuxStyle 已有的加载逻辑（它自己在 IO 上跑）
        val typeface = runCatching { TermuxStyle.load(ctx).typeface }.getOrNull()
        return applyWith(ctx, envId, typeface)
    }

    private suspend fun applyWith(ctx: Context, envId: String, typeface: Typeface?): String? = withContext(Dispatchers.IO) {
        // rcMutex：这里和「提示符美化」写的是同一批 rc 文件，`.mkshrc` 更是 read-modify-write。
        // 不串行化的话，快速连点两个模式 = 两次 writeText 抢同一个文件（谁后完成谁赢不确定），
        // 和美化并发 = lost update，整个标记块凭空消失。
        rcMutex.withLock {
        val m = mode(ctx)
        // 「关闭」是全局动作，不能只卸当前环境：用户在系统终端开着、切到 Termux 再点关闭，
        // 系统终端那份钩子会原封不动留着 —— 他以为关了，切回去照样弹。
        if (m == MODE_OFF) return@withLock uninstallAll(ctx)

        val home = homeOf(ctx, envId) ?: return@withLock "这个环境还没装好，先装好再设启动信息"
        val guestHome = guestHomeOf(ctx, envId) ?: return@withLock "认不出这个环境的家目录"
        try {
            // ---- ① logo 文本 ----
            // 以前这里是 `?: BUILTIN_LOGO` 静默回落，UI 却照样报「已应用」——
            // 用户选了图片却看到内置小字标，只会以为是 bug。素材缺了就明说。
            val built = buildLogoText(ctx, typeface)
            if (built == null) {
                when (m) {
                    MODE_IMAGE -> return@withLock if (hasImage(ctx)) "这张图读不出来，换一张试试" else "还没选图片"
                    MODE_ASCII -> return@withLock if (hasAscii(ctx)) "这份文本没有可显示的内容（控制字符已被过滤掉）" else "还没选文本文件"
                }
            }
            val text = built ?: BUILTIN_LOGO
            val body = if (text.endsWith("\n")) text else text + "\n"
            // 系统终端没有 fastfetch，logo 就是它唯一要打印的东西，按调研的约定放 ~/.arix-logo.txt；
            // 其余环境跟 fastfetch 的配置放一起。
            val logoRel = if (envId == EnvRegistry.SYSTEM) ".arix-logo.txt" else ".config/fastfetch/logo.txt"
            val logoHost = File(home, logoRel).also { it.parentFile?.mkdirs() }
            logoHost.writeText(body)
            val logoGuest = "$guestHome/$logoRel"

            // ---- ② fastfetch 配置（系统终端装不了 fastfetch，不写）----
            if (envId != EnvRegistry.SYSTEM) {
                val cfg = File(home, ".config/fastfetch/config.jsonc").also { it.parentFile?.mkdirs() }
                backupUserFastfetchConfig(cfg)   // 用户手写的配置先备份再覆盖，见函数注释
                cfg.writeText(fastfetchConfig(m, logoGuest))
            }

            // ---- ③ 启动钩子 ----
            when (envId) {
                EnvRegistry.SYSTEM ->
                    // mksh 交互时读 $ENV 指向的 .mkshrc（TerminalEnv 已把 ENV 指到这里）。
                    // 提示符美化也往这个文件写，所以用**不同的标记名**、整块替换，互不覆盖。
                    hookBlock(File(home, ".mkshrc"), catOnlyScript(logoGuest))
                EnvRegistry.TERMUX ->
                    writeExec(File(TerminalEnv.prefixDir(ctx), "etc/profile.d/$SCRIPT_NAME"), profileScript(logoGuest))
                else ->
                    writeExec(File(EnvRegistry.distroRootfs(ctx, envId), "etc/profile.d/$SCRIPT_NAME"), profileScript(logoGuest))
            }
            null
        } catch (e: Exception) {
            Log.w(TAG, "写启动信息失败：${e.message}")
            "写配置失败：${e.message ?: e.javaClass.simpleName}"
        }
        }
    }

    /**
     * 从 UI 触发的应用：**落盘不跟着页面的生命周期走**。
     *
     * 设置项是同步写 prefs 的，落盘却是协程。如果协程挂在 `rememberCoroutineScope()` 上，
     * 用户点完「关闭」立刻返回 → 协程当场被取消 → prefs 记成 off、钩子还留在磁盘上，
     * 而且**永久不一致**（全仓没有任何地方会在下次启动时补做这件事）。
     * 所以用进程级的 [appScope] + [NonCancellable] 跑；页面还活着就把结果回调回去，销毁了回调无害。
     */
    /**
     * 在进程级作用域里跑一段活，**块内对 UI 状态的写入自动回到主线程**。
     *
     * 给「导出/导入」这类耗时几分钟、又不能跟着页面生命周期被取消的活用
     * （用户点了导出就切走页面是很正常的操作，取消掉只会留下半截文件）。
     * 与 [applyDetached] 同一条理由、同一个 [appScope]。
     */
    fun runDetached(block: suspend () -> Unit) {
        appScope.launch {
            withContext(NonCancellable) {
                runCatching { withContext(Dispatchers.Main) { block() } }
                    .onFailure { Log.w(TAG, "后台任务失败：${it.message}") }
            }
        }
    }

    fun applyDetached(ctx: Context, envId: String, onResult: (String?) -> Unit) {
        val app = ctx.applicationContext
        appScope.launch {
            val r = withContext(NonCancellable) { apply(app, envId) }
            withContext(Dispatchers.Main) { onResult(r) }
        }
    }

    /**
     * 关闭 = 把**所有**环境的钩子都摘干净，不只当前这个（见 applyWith 里的说明）。
     * 某个环境没装好 / 摘失败只跳过，不打断其余的，也不往上报错 ——
     * 「关闭」这个动作不该因为某个用户根本没装的环境而失败。
     */
    private fun uninstallAll(ctx: Context): String? {
        val ids = (listOf(EnvRegistry.SYSTEM, EnvRegistry.TERMUX) + EnvRegistry.installedDistros(ctx)).distinct()
        for (id in ids) {
            val home = runCatching { homeOf(ctx, id) }.getOrNull() ?: continue
            runCatching { uninstall(ctx, id, home) }
                .onFailure { Log.w(TAG, "摘 $id 的启动信息失败：${it.message}") }
        }
        // 顺手把素材也清了（logo-src.img/.txt/.tmp）。clearAssets 以前全仓没有调用者，
        // 这正是「关了启动信息，素材还一直占着空间」的原因。
        runCatching { clearAssets(ctx) }
        return null
    }

    /** 干净卸载：删脚本、删生成的 logo、摘掉 .mkshrc 里的标记块。用户自己的内容一个字不动。 */
    private fun uninstall(ctx: Context, envId: String, home: File) {
        when (envId) {
            EnvRegistry.SYSTEM -> {
                unhookBlock(File(home, ".mkshrc"))
                runCatching { File(home, ".arix-logo.txt").delete() }
            }
            EnvRegistry.TERMUX ->
                runCatching { File(TerminalEnv.prefixDir(ctx), "etc/profile.d/$SCRIPT_NAME").delete() }
            else ->
                runCatching { File(EnvRegistry.distroRootfs(ctx, envId), "etc/profile.d/$SCRIPT_NAME").delete() }
        }
        runCatching { File(home, ".config/fastfetch/logo.txt").delete() }
        restoreUserFastfetchConfig(File(home, ".config/fastfetch/config.jsonc"))
    }

    // ---- 用户手写的 fastfetch 配置：绝不静默删、绝不静默覆盖 ----
    /** 我们生成的 config.jsonc 首行带这句，用它区分「我们写的」和「用户手写的」。 */
    private const val CFG_SIGNATURE = "Arix 生成"

    private fun isOurFastfetchConfig(f: File): Boolean =
        runCatching { f.useLines { seq -> seq.firstOrNull()?.contains(CFG_SIGNATURE) == true } }.getOrDefault(false)

    private fun backupFileOf(cfg: File) = File(cfg.parentFile, cfg.name + ".arix-bak")

    /**
     * 覆盖前备份。只在「文件存在且**不是**我们生成的」时备份，也就是用户自己手写的那份；
     * 已经有备份就不再动（否则第二次应用会拿我们自己的配置去把真备份冲掉）。
     */
    private fun backupUserFastfetchConfig(cfg: File) {
        if (!cfg.isFile || isOurFastfetchConfig(cfg)) return
        val bak = backupFileOf(cfg)
        if (bak.exists()) return
        runCatching { cfg.copyTo(bak, overwrite = false) }
            .onFailure { Log.w(TAG, "备份用户的 fastfetch 配置失败：${it.message}") }
    }

    /**
     * 卸载时的还原。**只删我们生成的那份**：以前是无条件 delete，
     * 用户自己手写的 config.jsonc 会被静默删掉，无提示无备份。
     * 删完若有备份就还回去，让文件回到我们没来过的样子。
     */
    private fun restoreUserFastfetchConfig(cfg: File) {
        if (!cfg.isFile) return
        if (!isOurFastfetchConfig(cfg)) return   // 用户自己的，一个字都别动
        runCatching { cfg.delete() }
        val bak = backupFileOf(cfg)
        if (bak.isFile) runCatching { bak.renameTo(cfg) }
    }

    // ---- 生成的脚本 ----
    /**
     * profile.d 脚本。
     *
     * **`case $- in *i*)` 这道交互门是必须的**（照抄 [DistroProvision.writeProvision] 里
     * `00-arix-provision.sh` 的原文写法）：非交互命令走 `shell -l -c '…'`，`-l` 同样 source
     * /etc/profile，没有这道门开场白会灌进 AI 的 `linux_exec` 结果里。判据用 `$-` 里有没有 `i`
     * ——POSIX 通用，bash/dash/ash/mksh 都认，比 `[ -t 0 ]` 可靠。
     *
     * 逻辑：装了 fastfetch 就用它（它会自己读 config.jsonc 里的 logo），没装就直接 cat 我们生成的字符画。
     */
    private fun profileScript(logoGuest: String): String =
        "# Arix：进终端时显示启动信息（仅交互登录，别灌进自动化命令里）\n" +
            "case \$- in *i*)\n" +
            "  if [ -z \"\$ARIX_FETCHED\" ]; then\n" +
            "    ARIX_FETCHED=1; export ARIX_FETCHED\n" +
            "    if command -v fastfetch >/dev/null 2>&1; then\n" +
            "      fastfetch\n" +
            "    elif [ -f '$logoGuest' ]; then\n" +
            "      cat '$logoGuest'\n" +
            "    fi\n" +
            "  fi\n" +
            "  ;;\n" +
            "esac\n"

    /** 系统终端（mksh）：没有包管理器，装不了 fastfetch，**一定走 cat 分支**。 */
    private fun catOnlyScript(logoGuest: String): String =
        "case \$- in *i*)\n" +
            "  if [ -z \"\$ARIX_FETCHED\" ]; then\n" +
            "    ARIX_FETCHED=1; export ARIX_FETCHED\n" +
            "    [ -f '$logoGuest' ] && cat '$logoGuest'\n" +
            "  fi\n" +
            "  ;;\n" +
            "esac\n"

    /**
     * fastfetch 配置。logo 段用 **`file-raw`** 而不是 `file`：后者会做 `$1..$9` 颜色占位符替换，
     * 我们的字符画本身就是带 ANSI 真彩色的原始字节，一替换就毁了。
     * modules 给一份克制的列表——手表屏放不下 fastfetch 默认那二十来行。
     */
    private fun fastfetchConfig(mode: String, logoGuest: String): String {
        val logo = if (mode == MODE_BUILTIN)
            "\"type\": \"builtin\""
        else
            "\"type\": \"file-raw\", \"source\": \"$logoGuest\""
        return """
            // Arix 生成（改「启动信息」会覆盖本文件）
            {
              "logo": { $logo, "padding": { "top": 0, "left": 0, "right": 2 } },
              "modules": ["os", "kernel", "host", "cpu", "memory", "shell", "terminal"]
            }
        """.trimIndent() + "\n"
    }

    // ---- 文件工具 ----
    /**
     * 写可执行脚本（含 `Os.chmod 0755`）—— 直接用 [DistroProvision.writeExec]，别在这儿另写一份。
     * （初版因为「只准改本文件」的限制复制过一份，已收口成单一实现。）
     */
    private fun writeExec(f: File, content: String) = DistroProvision.writeExec(f, content)

    /**
     * 幂等标记块（与 `TermBeautify.hook()` 同机制，**换了标记名**免得和提示符美化那块互相吃掉）：
     * 文件里已有我们的标记就整块替换，没有就追加，用户自己的内容一字不动。
     */
    private fun hookBlock(f: File, content: String) {
        val block = "$MARKER\n$content$MARKER_END\n"
        val old = if (f.isFile) runCatching { f.readText() }.getOrDefault("") else ""
        val text = when {
            !old.contains(MARKER) ->
                (if (old.isBlank()) "" else old.trimEnd() + "\n\n") + block
            old.contains(MARKER_END) ->
                old.substringBefore(MARKER) + block + old.substringAfter(MARKER_END, "").removePrefix("\n")
            else -> {
                // 起始标记在、结束标记不在（上次写到一半崩了，或用户手删了）。
                // 此时**绝不能**按「起始标记之后全归我们」去截 —— 后面跟着的可能是用户自己的配置，
                // 也可能是排在后面的 `# >>> Arix prompt >>>` 整块，一截就是静默删除。
                // 保守做法：只摘掉那一行孤儿起始标记，其余一字不动，新块追加到末尾。
                Log.w(TAG, "${f.name} 的 Arix 标记块缺结束标记，保留原有内容、只追加新块")
                val kept = (old.substringBefore(MARKER) + old.substringAfter(MARKER).removePrefix("\n")).trimEnd()
                (if (kept.isBlank()) "" else kept + "\n\n") + block
            }
        }
        f.parentFile?.mkdirs()
        f.writeText(text)
    }

    private fun unhookBlock(f: File) {
        if (!f.isFile) return
        val old = runCatching { f.readText() }.getOrDefault("")
        if (!old.contains(MARKER)) return
        val text = if (old.contains(MARKER_END)) {
            old.substringBefore(MARKER).trimEnd() + "\n" +
                old.substringAfter(MARKER_END, "").removePrefix("\n")
        } else {
            // 同 hookBlock：缺结束标记时只摘孤儿起始标记行，后面的内容一概不动。
            Log.w(TAG, "${f.name} 的 Arix 标记块缺结束标记，只摘掉起始标记、保留其余内容")
            old.substringBefore(MARKER) + old.substringAfter(MARKER).removePrefix("\n")
        }
        runCatching { f.writeText(text) }
    }

    // ============================================================
    // 六、装 fastfetch 的命令 / 版本警告
    // ============================================================
    /**
     * 给用户一条能直接粘进终端的装包命令（复用 [TermBeautify.installShellCommand]，
     * apt/apk/pacman/dnf/zypper/xbps/pkg 八族分支它那边已经齐全）。
     *
     * @return null = 这个环境装不了（系统终端没有包管理器 → 只能用我们生成的字符画）。
     */
    fun installFastfetchCommand(ctx: Context, envId: String): String? {
        if (envId == EnvRegistry.SYSTEM) return null
        val family = TermBeautify.familyOf(ctx, envId)
        if (family == PkgFamily.UNKNOWN) return null
        return TermBeautify.installShellCommand(family, "fastfetch")
    }

    /**
     * 源里到底有没有 fastfetch 的警告文案。
     *
     * ⚠️ **Ubuntu 24.04(noble) 和 Debian bookworm 的官方源里都没有 fastfetch**
     * （Ubuntu 24.10+ 才有；Debian trixie/sid 才有，bookworm 连 backports 都没有），
     * 而**我们内置的发行版正是 `library/ubuntu:24.04`** —— 也就是说默认环境里 `apt install fastfetch`
     * 一定 404。这种情况下只能：① 用户自己去 GitHub Release 下 `-polyfilled` 那个二进制（~1.48MB，
     * glibc rootfs 里能跑，Termux 的 bionic 跑不了）；② 或者就退回我们生成的字符画（默认行为，够用）。
     *
     * **故意不在代码里硬下载**：下二进制要联网、要校验、要跟着上游版本走，塞进设置页就是给自己挖坑，
     * 这里只给提示，装不装由用户决定。
     *
     * @return null = 没什么好警告的。
     */
    fun repoWarning(ctx: Context, envId: String): String? {
        if (envId == EnvRegistry.SYSTEM || envId == EnvRegistry.TERMUX) return null
        val os = runCatching { DistroProvision.readOsRelease(EnvRegistry.distroRootfs(ctx, envId)) }
            .getOrDefault(emptyMap())
        val codename = (os["VERSION_CODENAME"] ?: os["DEBIAN_CODENAME"] ?: "").lowercase()
        return when (codename) {
            "noble" -> "Ubuntu 24.04 官方源里没有 fastfetch（24.10+ 才有）。可以去 fastfetch 的 GitHub Release 下 aarch64 的 -polyfilled 二进制丢进容器，或者就用下面生成的字符画。"
            "bookworm" -> "Debian bookworm 官方源里没有 fastfetch（连 backports 也没有，trixie 才有）。同上：要么手动放一个 -polyfilled 二进制，要么用字符画。"
            else -> null
        }
    }
}
