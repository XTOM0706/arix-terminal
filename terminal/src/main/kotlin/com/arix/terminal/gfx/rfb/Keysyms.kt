package com.arix.terminal.gfx.rfb

/**
 * X11 keysym 常量与映射表。
 *
 * 这是自写实现的一部分（见 [RfbClient] 文件头说明）：现成的 VNC 客户端都是 GPL，
 * 连它们那份「keysym 表」也不能抄，所以这里只按 X11 的 `keysymdef.h` 公开定义
 * 手写我们真用得上的那几十个键 —— 定义本身是事实性数值，不构成受版权保护的表达。
 *
 * ## 只有两条规则
 *  - Latin-1（U+0000..U+00FF）的 keysym **就等于码位本身**，这是 X11 的历史约定；
 *  - 其余 Unicode 字符统一是 `0x01000000 + 码位`（X11 的 Unicode keysym 段）。
 *
 * 功能键（方向、F1..F12、修饰键）不在这两条规则里，必须查表。
 */
object Keysyms {

    // ---- 编辑与控制 ----
    const val BACKSPACE = 0xFF08
    const val TAB = 0xFF09
    const val RETURN = 0xFF0D
    const val ESCAPE = 0xFF1B

    // ---- 光标移动 ----
    const val HOME = 0xFF50
    const val LEFT = 0xFF51
    const val UP = 0xFF52
    const val RIGHT = 0xFF53
    const val DOWN = 0xFF54
    const val PAGE_UP = 0xFF55
    const val PAGE_DOWN = 0xFF56
    const val END = 0xFF57

    const val INSERT = 0xFF63
    const val DELETE = 0xFFFF

    // ---- 功能键（连续段，0xFFBE 起）----
    const val F1 = 0xFFBE
    const val F2 = 0xFFBF
    const val F3 = 0xFFC0
    const val F4 = 0xFFC1
    const val F5 = 0xFFC2
    const val F6 = 0xFFC3
    const val F7 = 0xFFC4
    const val F8 = 0xFFC5
    const val F9 = 0xFFC6
    const val F10 = 0xFFC7
    const val F11 = 0xFFC8
    const val F12 = 0xFFC9

    // ---- 修饰键（只给左侧的那一组：手机/手表上没有物理右修饰键）----
    const val SHIFT_L = 0xFFE1
    const val CONTROL_L = 0xFFE3
    const val ALT_L = 0xFFE9
    const val SUPER_L = 0xFFEB

    /** Unicode keysym 段的基址：非 Latin-1 字符一律 `BASE + 码位`。 */
    private const val UNICODE_BASE = 0x01000000

    /**
     * 单个字符 → keysym。
     *
     * 注意 BMP 之外的字符（emoji 等）在 Kotlin 里是两个 [Char]（代理对），
     * 逐 Char 调这个函数会得到两个无意义的 keysym；发字符串请走
     * [RfbClient.sendText]，它按码位切分后调的是 [forCodePoint]。
     */
    fun forChar(c: Char): Int = forCodePoint(c.code)

    /**
     * 码位 → keysym。
     *
     * 控制字符（< 0x20）单独处理：X11 里没有「keysym 0x0A」这种东西，
     * 换行/制表/退格必须发对应的功能键 keysym，否则服务端收到的是一个非法 keysym，
     * 表现为「打字没反应」——这是自写客户端最容易踩的一个坑。
     */
    fun forCodePoint(cp: Int): Int = when {
        cp == 0x08 -> BACKSPACE
        cp == 0x09 -> TAB
        // \r 和 \n 都当回车：终端里用户要的就是「换一行并执行」。
        cp == 0x0A || cp == 0x0D -> RETURN
        cp == 0x1B -> ESCAPE
        cp == 0x7F -> DELETE
        cp <= 0xFF -> cp                 // Latin-1：keysym == 码位
        else -> UNICODE_BASE + cp
    }

    /**
     * `android.view.KeyEvent` 的 keyCode → keysym；不认识的返回 null（交给上层按字符处理）。
     *
     * 这里**故意写字面量而不 import android.view.KeyEvent**：本文件要保持纯 JVM，
     * 方便在 Android 之外跑单测，也免得 gfx 这层被拖进 Android framework 的依赖。
     * 数值取自 AOSP 的公开常量，长期稳定（改了会破坏所有已发布 App，Google 不会动）。
     */
    fun forAndroidKeyCode(keyCode: Int): Int? = when (keyCode) {
        67 -> BACKSPACE     // KEYCODE_DEL
        66 -> RETURN        // KEYCODE_ENTER
        61 -> TAB           // KEYCODE_TAB
        111 -> ESCAPE       // KEYCODE_ESCAPE
        19 -> UP            // KEYCODE_DPAD_UP
        20 -> DOWN          // KEYCODE_DPAD_DOWN
        21 -> LEFT          // KEYCODE_DPAD_LEFT
        22 -> RIGHT         // KEYCODE_DPAD_RIGHT
        92 -> PAGE_UP       // KEYCODE_PAGE_UP
        93 -> PAGE_DOWN     // KEYCODE_PAGE_DOWN
        122 -> HOME         // KEYCODE_MOVE_HOME
        123 -> END          // KEYCODE_MOVE_END
        112 -> DELETE       // KEYCODE_FORWARD_DEL
        else -> null
    }
}
