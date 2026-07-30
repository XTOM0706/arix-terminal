package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;

import com.termux.terminal.WcWidth;

/**
 * Arix 新增（vendor patch #2）—— 本文件整体由 Arix 编写，不是 Termux 上游代码。
 * <p/>
 * Ghostty 式 "sprite face"：制表符 / 块元素 / powerline / Braille 这几段码点<b>不去读字体</b>，
 * 一律按 cell 的宽高比例用几何图形画出来。手表上装 Nerd Font 麻烦、缺字形会渲染成方块，
 * 这层做完之后这些字符的显示与「字体里有没有这个字形」彻底无关，并且永远严丝合缝对齐 cell 网格。
 * <p/>
 * 覆盖范围：
 * <ul>
 * <li>U+2500–U+257F 制表符（box drawing）：细/粗/双线、虚线、圆角、对角线、丁字与交叉，<b>全套</b>。</li>
 * <li>U+2580–U+259F 块元素：半块、1/8 阶梯块、阴影块（alpha 填充）、四分块。</li>
 * <li>U+2800–U+28FF Braille：2×4 点阵，Unicode 标准点序。</li>
 * <li>U+E0B0–U+E0B7 powerline：实心三角、细分隔线、实心/细半圆。</li>
 * </ul>
 * <p/>
 * 对齐原则：所有横向坐标一律由「绝对列号 × fontWidth 再取整」得到（见
 * {@link #drawRun}），保证相邻 cell 的边界落在同一个整数上，不会留 1px 缝也不会重叠 1px。
 * 纵向 cell 高度是整数（mFontLineSpacing），天然对齐。
 * <p/>
 * 性能：{@link #isSpriteCodePoint(int)} 第一条比较就把 ASCII 全部排除；绘制路径上不 new 对象
 * （Paint / Path / RectF 都是复用字段）。
 */
final class TerminalSprites {

    /** 线型：无 / 细 / 粗 / 双。用两 bit 存进 {@link #BOX} 表。 */
    private static final int N = 0, L = 1, H = 2, D = 3;

    private static final int ROUND = 1 << 12;
    private static final int DIAG_SHIFT = 13;
    private static final int DIAG_FWD = 1 << DIAG_SHIFT;   // ╱
    private static final int DIAG_BACK = 2 << DIAG_SHIFT;  // ╲
    private static final int DIAG_CROSS = 3 << DIAG_SHIFT; // ╳

    /**
     * U+2500–U+257F 每个码点的编码：
     * bit0-1 上、bit2-3 右、bit4-5 下、bit6-7 左（值 = N/L/H/D），
     * bit8-11 虚线段数（0=实线），bit12 圆角，bit13-14 对角线。
     */
    private static final int[] BOX = new int[0x80];

    private static int e(int up, int right, int down, int left) {
        return up | (right << 2) | (down << 4) | (left << 6);
    }

    private static int dash(int n) {
        return n << 8;
    }

    static {
        BOX[0x00] = e(N, L, N, L);            // ─
        BOX[0x01] = e(N, H, N, H);            // ━
        BOX[0x02] = e(L, N, L, N);            // │
        BOX[0x03] = e(H, N, H, N);            // ┃
        BOX[0x04] = e(N, L, N, L) | dash(3);  // ┄
        BOX[0x05] = e(N, H, N, H) | dash(3);  // ┅
        BOX[0x06] = e(L, N, L, N) | dash(3);  // ┆
        BOX[0x07] = e(H, N, H, N) | dash(3);  // ┇
        BOX[0x08] = e(N, L, N, L) | dash(4);  // ┈
        BOX[0x09] = e(N, H, N, H) | dash(4);  // ┉
        BOX[0x0A] = e(L, N, L, N) | dash(4);  // ┊
        BOX[0x0B] = e(H, N, H, N) | dash(4);  // ┋
        BOX[0x0C] = e(N, L, L, N);            // ┌
        BOX[0x0D] = e(N, H, L, N);            // ┍
        BOX[0x0E] = e(N, L, H, N);            // ┎
        BOX[0x0F] = e(N, H, H, N);            // ┏
        BOX[0x10] = e(N, N, L, L);            // ┐
        BOX[0x11] = e(N, N, L, H);            // ┑
        BOX[0x12] = e(N, N, H, L);            // ┒
        BOX[0x13] = e(N, N, H, H);            // ┓
        BOX[0x14] = e(L, L, N, N);            // └
        BOX[0x15] = e(L, H, N, N);            // ┕
        BOX[0x16] = e(H, L, N, N);            // ┖
        BOX[0x17] = e(H, H, N, N);            // ┗
        BOX[0x18] = e(L, N, N, L);            // ┘
        BOX[0x19] = e(L, N, N, H);            // ┙
        BOX[0x1A] = e(H, N, N, L);            // ┚
        BOX[0x1B] = e(H, N, N, H);            // ┛
        BOX[0x1C] = e(L, L, L, N);            // ├
        BOX[0x1D] = e(L, H, L, N);            // ┝
        BOX[0x1E] = e(H, L, L, N);            // ┞
        BOX[0x1F] = e(L, L, H, N);            // ┟
        BOX[0x20] = e(H, L, H, N);            // ┠
        BOX[0x21] = e(H, H, L, N);            // ┡
        BOX[0x22] = e(L, H, H, N);            // ┢
        BOX[0x23] = e(H, H, H, N);            // ┣
        BOX[0x24] = e(L, N, L, L);            // ┤
        BOX[0x25] = e(L, N, L, H);            // ┥
        BOX[0x26] = e(H, N, L, L);            // ┦
        BOX[0x27] = e(L, N, H, L);            // ┧
        BOX[0x28] = e(H, N, H, L);            // ┨
        BOX[0x29] = e(H, N, L, H);            // ┩
        BOX[0x2A] = e(L, N, H, H);            // ┪
        BOX[0x2B] = e(H, N, H, H);            // ┫
        BOX[0x2C] = e(N, L, L, L);            // ┬
        BOX[0x2D] = e(N, L, L, H);            // ┭
        BOX[0x2E] = e(N, H, L, L);            // ┮
        BOX[0x2F] = e(N, H, L, H);            // ┯
        BOX[0x30] = e(N, L, H, L);            // ┰
        BOX[0x31] = e(N, L, H, H);            // ┱
        BOX[0x32] = e(N, H, H, L);            // ┲
        BOX[0x33] = e(N, H, H, H);            // ┳
        BOX[0x34] = e(L, L, N, L);            // ┴
        BOX[0x35] = e(L, L, N, H);            // ┵
        BOX[0x36] = e(L, H, N, L);            // ┶
        BOX[0x37] = e(L, H, N, H);            // ┷
        BOX[0x38] = e(H, L, N, L);            // ┸
        BOX[0x39] = e(H, L, N, H);            // ┹
        BOX[0x3A] = e(H, H, N, L);            // ┺
        BOX[0x3B] = e(H, H, N, H);            // ┻
        BOX[0x3C] = e(L, L, L, L);            // ┼
        BOX[0x3D] = e(L, L, L, H);            // ┽
        BOX[0x3E] = e(L, H, L, L);            // ┾
        BOX[0x3F] = e(L, H, L, H);            // ┿
        BOX[0x40] = e(H, L, L, L);            // ╀
        BOX[0x41] = e(L, L, H, L);            // ╁
        BOX[0x42] = e(H, L, H, L);            // ╂
        BOX[0x43] = e(H, L, L, H);            // ╃
        BOX[0x44] = e(H, H, L, L);            // ╄
        BOX[0x45] = e(L, L, H, H);            // ╅
        BOX[0x46] = e(L, H, H, L);            // ╆
        BOX[0x47] = e(H, H, L, H);            // ╇
        BOX[0x48] = e(L, H, H, H);            // ╈
        BOX[0x49] = e(H, L, H, H);            // ╉
        BOX[0x4A] = e(H, H, H, L);            // ╊
        BOX[0x4B] = e(H, H, H, H);            // ╋
        BOX[0x4C] = e(N, L, N, L) | dash(2);  // ╌
        BOX[0x4D] = e(N, H, N, H) | dash(2);  // ╍
        BOX[0x4E] = e(L, N, L, N) | dash(2);  // ╎
        BOX[0x4F] = e(H, N, H, N) | dash(2);  // ╏
        BOX[0x50] = e(N, D, N, D);            // ═
        BOX[0x51] = e(D, N, D, N);            // ║
        BOX[0x52] = e(N, D, L, N);            // ╒
        BOX[0x53] = e(N, L, D, N);            // ╓
        BOX[0x54] = e(N, D, D, N);            // ╔
        BOX[0x55] = e(N, N, L, D);            // ╕
        BOX[0x56] = e(N, N, D, L);            // ╖
        BOX[0x57] = e(N, N, D, D);            // ╗
        BOX[0x58] = e(L, D, N, N);            // ╘
        BOX[0x59] = e(D, L, N, N);            // ╙
        BOX[0x5A] = e(D, D, N, N);            // ╚
        BOX[0x5B] = e(L, N, N, D);            // ╛
        BOX[0x5C] = e(D, N, N, L);            // ╜
        BOX[0x5D] = e(D, N, N, D);            // ╝
        BOX[0x5E] = e(L, D, L, N);            // ╞
        BOX[0x5F] = e(D, L, D, N);            // ╟
        BOX[0x60] = e(D, D, D, N);            // ╠
        BOX[0x61] = e(L, N, L, D);            // ╡
        BOX[0x62] = e(D, N, D, L);            // ╢
        BOX[0x63] = e(D, N, D, D);            // ╣
        BOX[0x64] = e(N, D, L, D);            // ╤
        BOX[0x65] = e(N, L, D, L);            // ╥
        BOX[0x66] = e(N, D, D, D);            // ╦
        BOX[0x67] = e(L, D, N, D);            // ╧
        BOX[0x68] = e(D, L, N, L);            // ╨
        BOX[0x69] = e(D, D, N, D);            // ╩
        BOX[0x6A] = e(L, D, L, D);            // ╪
        BOX[0x6B] = e(D, L, D, L);            // ╫
        BOX[0x6C] = e(D, D, D, D);            // ╬
        BOX[0x6D] = e(N, L, L, N) | ROUND;    // ╭
        BOX[0x6E] = e(N, N, L, L) | ROUND;    // ╮
        BOX[0x6F] = e(L, N, N, L) | ROUND;    // ╯
        BOX[0x70] = e(L, L, N, N) | ROUND;    // ╰
        BOX[0x71] = DIAG_FWD;                 // ╱
        BOX[0x72] = DIAG_BACK;                // ╲
        BOX[0x73] = DIAG_CROSS;               // ╳
        BOX[0x74] = e(N, N, N, L);            // ╴
        BOX[0x75] = e(L, N, N, N);            // ╵
        BOX[0x76] = e(N, L, N, N);            // ╶
        BOX[0x77] = e(N, N, L, N);            // ╷
        BOX[0x78] = e(N, N, N, H);            // ╸
        BOX[0x79] = e(H, N, N, N);            // ╹
        BOX[0x7A] = e(N, H, N, N);            // ╺
        BOX[0x7B] = e(N, N, H, N);            // ╻
        BOX[0x7C] = e(N, H, N, L);            // ╼
        BOX[0x7D] = e(L, N, H, N);            // ╽
        BOX[0x7E] = e(N, L, N, H);            // ╾
        BOX[0x7F] = e(H, N, L, N);            // ╿
    }

    /** U+2596–U+259F 四分块，bit0=左上 bit1=右上 bit2=左下 bit3=右下。 */
    private static final byte[] QUAD = {
        0b0100,             // ▖ 左下
        0b1000,             // ▗ 右下
        0b0001,             // ▘ 左上
        0b1101,             // ▙ 左上+左下+右下
        0b1001,             // ▚ 左上+右下
        0b0111,             // ▛ 左上+右上+左下
        0b1011,             // ▜ 左上+右上+右下
        0b0010,             // ▝ 右上
        0b0110,             // ▞ 右上+左下
        0b1110,             // ▟ 右上+左下+右下
    };

    /** 直线/矩形用：关抗锯齿，避免糊边和相邻 cell 之间出现半透明缝。 */
    private final Paint mSolid = new Paint();
    /** 三角/圆弧/Braille 点用：开抗锯齿。 */
    private final Paint mSmooth = new Paint();
    /** 圆角、对角线、细 powerline 分隔线用：描边 + 抗锯齿。 */
    private final Paint mStroke = new Paint();
    private final Path mPath = new Path();
    private final RectF mOval = new RectF();

    /** 细线宽 ≈ fontWidth/8，至少 1px（手表小字号下不能消失）。 */
    private final int mThin;
    /** 粗线宽 ≈ 细线的两倍。 */
    private final int mHeavy;

    /** 下划线顶边相对 cell 顶边的偏移（像素）。见构造函数里的对齐说明。 */
    private final int mUnderlineTop;
    /** 删除线顶边相对 cell 顶边的偏移（像素）。 */
    private final int mStrikeTop;
    /** 下划线 / 删除线的粗细（与 Paint 一致：字号/18，至少 1px）。 */
    private final int mDecorThickness;

    /**
     * @param textPaint 正文用的 Paint（只在构造时读一次度量，不持有）。必须与 TerminalRenderer
     *                  画字用的是同一支笔，否则下划线/删除线对不上。
     */
    TerminalSprites(float fontWidth, Paint textPaint) {
        mThin = Math.max(1, Math.round(fontWidth / 8f));
        mHeavy = Math.max(mThin + 1, Math.round(fontWidth / 4f));

        // 下划线/删除线必须画在 Paint 画的位置上，不能画在 cell 底边 —— 否则一行里
        // sprite 字符（框线）下方的横线比普通文字的低 1–2px，连起来成台阶。
        //
        // 位置怎么算：TerminalRenderer 里 baseline = y - mFontLineSpacingAndAscent、
        // cellTop = round(y) - mFontLineSpacing，两式相减 → baseline 相对 cell 顶边的偏移
        // 恒等于 -ceil(ascent)（ascent 是负数）。
        // 再套 Android 画文字装饰的默认量（hwui Canvas::drawTextDecorations + Skia
        // SkTextFormatParams）：下划线 offset=字号/9、删除线 offset=-字号*6/21、
        // 两者粗细都是字号/18，矩形顶边 = baseline + offset - 粗细/2。
        // 注：字体自带 underlinePosition 时 Skia 会优先用字体的，那个值 Paint 没开放公有 API
        // 拿不到，这里一律用默认量 —— 对不齐也只差不到 1px，比原来画在 cell 底边好得多。
        final float textSize = textPaint.getTextSize();
        final int baselineFromCellTop = -((int) Math.ceil(textPaint.ascent()));
        final float thickness = textSize / 18f;
        mDecorThickness = Math.max(1, Math.round(thickness));
        mUnderlineTop = Math.round(baselineFromCellTop + textSize / 9f - thickness / 2f);
        mStrikeTop = Math.round(baselineFromCellTop - textSize * 6f / 21f - thickness / 2f);

        mSolid.setAntiAlias(false);
        mSolid.setStyle(Paint.Style.FILL);

        mSmooth.setAntiAlias(true);
        mSmooth.setStyle(Paint.Style.FILL);

        mStroke.setAntiAlias(true);
        mStroke.setStyle(Paint.Style.STROKE);
        mStroke.setStrokeCap(Paint.Cap.BUTT);
        mStroke.setStrokeJoin(Paint.Join.ROUND);
    }

    /**
     * 热路径判定：第一条比较就把 ASCII（绝大多数字符）排除掉，之后最多再比较几次。
     * 返回 true 的码点必须全部能画，否则会渲染成空白。
     */
    static boolean isSpriteCodePoint(int codePoint) {
        if (codePoint < 0x2500) return false;
        if (codePoint <= 0x259F) return true;   // 制表符 + 块元素
        if (codePoint < 0x2800) return false;
        if (codePoint <= 0x28FF) return true;   // Braille
        return codePoint >= 0xE0B0 && codePoint <= 0xE0B7; // powerline
    }

    /**
     * 画一段全部由 sprite 码点组成的 run。
     *
     * @param startColumn run 的起始绝对列号；每个 cell 的左右边界都由「绝对列号 × fontWidth 取整」
     *                    算出，保证相邻 cell 共用同一个整数边界。
     * @param cellTop     run 所在行 cell 的顶边（像素，整数）。
     * @param cellHeight  cell 高度（= mFontLineSpacing）。
     * @param color       已经由 TerminalRenderer 决议好的前景色（含 inverse/dim/bold 的结果）。
     */
    void drawRun(Canvas canvas, char[] text, int startCharIndex, int runWidthChars, int startColumn,
                 float fontWidth, int cellTop, int cellHeight, int color,
                 boolean underline, boolean strikeThrough) {
        mSolid.setColor(color);
        mSmooth.setColor(color);
        mStroke.setColor(color);

        final int cellBottom = cellTop + cellHeight;
        final int runLeft = Math.round(startColumn * fontWidth);
        int x0 = runLeft;
        int column = startColumn;
        final int end = startCharIndex + runWidthChars;
        for (int i = startCharIndex; i < end; ) {
            final char ch = text[i];
            final int codePoint;
            if (Character.isHighSurrogate(ch) && i + 1 < end) {
                codePoint = Character.toCodePoint(ch, text[i + 1]);
                i += 2;
            } else {
                codePoint = ch;
                i += 1;
            }
            final int cellColumns = WcWidth.width(codePoint);
            // 组合字符（宽度 <= 0）被 render() 并进了本 run，sprite 不支持组合，跳过。
            if (cellColumns <= 0) continue;
            final int x1 = Math.round((column + cellColumns) * fontWidth);
            if (isSpriteCodePoint(codePoint)) draw(canvas, codePoint, x0, cellTop, x1, cellBottom);
            column += cellColumns;
            x0 = x1;
        }

        // 下划线/删除线原本是 Paint 的文字装饰，走 sprite 就没有了，这里自己补上。
        // 位置/粗细在构造函数里按 Paint 的默认算法算好，和普通文字那段连成一条直线（不故意裁到
        // cell 内：Paint 画的装饰同样可能压过 cell 底边，裁了反而对不齐）。
        if (underline) {
            final int top = cellTop + mUnderlineTop;
            canvas.drawRect(runLeft, top, x0, top + mDecorThickness, mSolid);
        }
        if (strikeThrough) {
            final int top = cellTop + mStrikeTop;
            canvas.drawRect(runLeft, top, x0, top + mDecorThickness, mSolid);
        }
    }

    private void draw(Canvas canvas, int codePoint, int x0, int y0, int x1, int y1) {
        if (x1 <= x0 || y1 <= y0) return;
        // 圆角 / 对角线 / powerline 是描边或抗锯齿图形，笔宽有一半会落在 cell 边界之外，
        // 会糊到相邻格里去。这几个（也只有这几个）先裁剪到自己的 cell。
        // 直线、矩形、块元素、Braille 都是精确落在格内的，不裁剪 —— 免得在热路径上白花 save/restore。
        final boolean needsClip = (codePoint >= 0x256D && codePoint <= 0x2573) || codePoint >= 0xE0B0;
        if (needsClip) {
            canvas.save();
            canvas.clipRect(x0, y0, x1, y1);
        }
        if (codePoint <= 0x257F) drawBox(canvas, codePoint, x0, y0, x1, y1);
        else if (codePoint <= 0x259F) drawBlock(canvas, codePoint, x0, y0, x1, y1);
        else if (codePoint <= 0x28FF) drawBraille(canvas, codePoint, x0, y0, x1, y1);
        else drawPowerline(canvas, codePoint, x0, y0, x1, y1);
        if (needsClip) canvas.restore();
    }

    // ---------------------------------------------------------------- box drawing

    private int bandSize(int style) {
        if (style == H) return mHeavy;
        if (style == D) return 3 * mThin; // 两条细线 + 一条同宽的缝
        return mThin;
    }

    private void hSeg(Canvas canvas, int xa, int xb, int top, int thickness) {
        if (xb > xa) canvas.drawRect(xa, top, xb, top + thickness, mSolid);
    }

    private void vSeg(Canvas canvas, int left, int ya, int yb, int thickness) {
        if (yb > ya) canvas.drawRect(left, ya, left + thickness, yb, mSolid);
    }

    private void drawBox(Canvas canvas, int codePoint, int x0, int y0, int x1, int y1) {
        final int enc = BOX[codePoint - 0x2500];
        final int diag = enc >>> DIAG_SHIFT;
        final int w = x1 - x0, h = y1 - y0;

        if (diag != 0) {
            mStroke.setStrokeWidth(mThin);
            if (diag != 2) canvas.drawLine(x0, y1, x1, y0, mStroke); // ╱
            if (diag != 1) canvas.drawLine(x0, y0, x1, y1, mStroke); // ╲
            return;
        }

        final int up = enc & 3, right = (enc >>> 2) & 3, down = (enc >>> 4) & 3, left = (enc >>> 6) & 3;

        // 纵向线所占的横向带、横向线所占的纵向带。没有对应方向的臂时退化成细线宽，
        // 这样 ╴╵╶╷ 这类半线的端点正好停在 cell 中心附近。
        final int vSpan = bandSize(Math.max(up, down));
        final int vx0 = x0 + (w - vSpan) / 2, vx1 = vx0 + vSpan;
        final int hSpan = bandSize(Math.max(left, right));
        final int hy0 = y0 + (h - hSpan) / 2, hy1 = hy0 + hSpan;

        if ((enc & ROUND) != 0) {
            drawRoundedCorner(canvas, up, right, down, left, x0, y0, x1, y1, vx0 + vSpan / 2f, hy0 + hSpan / 2f);
            return;
        }

        final int dashCount = (enc >>> 8) & 0xF;
        if (dashCount != 0) {
            if (left != N) drawDashes(canvas, dashCount, true, bandSize(left), x0, x1, y0 + (h - bandSize(left)) / 2);
            else drawDashes(canvas, dashCount, false, bandSize(up), y0, y1, x0 + (w - bandSize(up)) / 2);
            return;
        }

        // 双线的两条线，各自的内端点取决于同侧的垂直臂在不在：在 → 停在**与之相交的那条细线的远边**
        // （即 vx0+mThin / vx1-mThin，而不是整条带子的 vx0/vx1），不在 → 越过整条带子到远边（把外角封上）。
        // 细/粗线只有一条，一律到远边。
        //
        // ⚠️ 这里必须是「相交细线的远边」而不是「带子的近边」：收在带子近边时，横股止于 x=vx0、
        // 竖股止于 y=hy0，拐角像素 (vx0, hy0) 两股都盖不到 → 每个拐角/丁字口留一个 mThin×mThin 的缺口，
        // 两股线只在一个点上斜着相碰。这会让 ╬╔╗╚╝╠╣╦╩ 全族的角被"咬掉一口"
        // （字号大到 mThin=2 时是 2×2 px，肉眼可见）。中心那个方孔是字形本来就该有的，别和这个混为一谈。
        final int dblOffset = 2 * mThin;
        if (left == D) {
            final int ya = y0 + (h - 3 * mThin) / 2;
            hSeg(canvas, x0, (up != N) ? vx0 + mThin : vx1, ya, mThin);
            hSeg(canvas, x0, (down != N) ? vx0 + mThin : vx1, ya + dblOffset, mThin);
        } else if (left != N) {
            final int t = bandSize(left);
            hSeg(canvas, x0, vx1, y0 + (h - t) / 2, t);
        }
        if (right == D) {
            final int ya = y0 + (h - 3 * mThin) / 2;
            // 有竖臂时起点收到「与之相交的那条细线的远边」vx1-mThin（不是带子近边 vx1），否则拐角缺一格。
            hSeg(canvas, (up != N) ? vx1 - mThin : vx0, x1, ya, mThin);
            hSeg(canvas, (down != N) ? vx1 - mThin : vx0, x1, ya + dblOffset, mThin);
        } else if (right != N) {
            final int t = bandSize(right);
            hSeg(canvas, vx0, x1, y0 + (h - t) / 2, t);
        }
        if (up == D) {
            final int xa = x0 + (w - 3 * mThin) / 2;
            // 有横臂时终点收到「与之相交的那条细线的远边」hy0+mThin（不是带子近边 hy0），否则拐角缺一格。
            vSeg(canvas, xa, y0, (left != N) ? hy0 + mThin : hy1, mThin);
            vSeg(canvas, xa + dblOffset, y0, (right != N) ? hy0 + mThin : hy1, mThin);
        } else if (up != N) {
            final int t = bandSize(up);
            vSeg(canvas, x0 + (w - t) / 2, y0, hy1, t);
        }
        if (down == D) {
            final int xa = x0 + (w - 3 * mThin) / 2;
            // 有横臂时起点收到「与之相交的那条细线的远边」hy1-mThin（不是带子近边 hy1），否则拐角缺一格。
            vSeg(canvas, xa, (left != N) ? hy1 - mThin : hy0, y1, mThin);
            vSeg(canvas, xa + dblOffset, (right != N) ? hy1 - mThin : hy0, y1, mThin);
        } else if (down != N) {
            final int t = bandSize(down);
            vSeg(canvas, x0 + (w - t) / 2, hy0, y1, t);
        }
    }

    private void drawDashes(Canvas canvas, int count, boolean horizontal, int thickness,
                            int start, int end, int crossStart) {
        final int len = end - start;
        if (len <= 0) return;
        int gap = Math.max(1, Math.round(len / (count * 3f)));
        int dashLen = (len - (count - 1) * gap) / count;
        if (dashLen < 1) {
            dashLen = 1;
            gap = 1;
        }
        for (int i = 0; i < count; i++) {
            final int a = start + i * (dashLen + gap);
            if (a >= end) break;
            final int b = Math.min(a + dashLen, end);
            if (horizontal) canvas.drawRect(a, crossStart, b, crossStart + thickness, mSolid);
            else canvas.drawRect(crossStart, a, crossStart + thickness, b, mSolid);
        }
    }

    /** U+256D–U+2570 圆角。四个都是「一条竖臂 + 一条横臂」的细线。 */
    private void drawRoundedCorner(Canvas canvas, int up, int right, int down, int left,
                                   int x0, int y0, int x1, int y1, float cx, float cy) {
        final float maxR = Math.min(Math.min(cx - x0, x1 - cx), Math.min(cy - y0, y1 - cy));
        final float r = Math.min(Math.min(x1 - x0, y1 - y0) * 0.4f, maxR);
        final float vy = (up != N) ? y0 : y1;          // 竖臂通向的那条边
        final float hx = (left != N) ? x0 : x1;        // 横臂通向的那条边
        final float vyIn = (up != N) ? cy - r : cy + r;
        final float hxIn = (left != N) ? cx - r : cx + r;

        mPath.rewind();
        mPath.moveTo(cx, vy);
        mPath.lineTo(cx, vyIn);
        mPath.quadTo(cx, cy, hxIn, cy);
        mPath.lineTo(hx, cy);
        mStroke.setStrokeWidth(mThin);
        canvas.drawPath(mPath, mStroke);
    }

    // ---------------------------------------------------------------- block elements

    private void drawBlock(Canvas canvas, int codePoint, int x0, int y0, int x1, int y1) {
        final int w = x1 - x0, h = y1 - y0;
        if (codePoint == 0x2580) { // ▀ 上半块
            canvas.drawRect(x0, y0, x1, y0 + Math.round(h * 0.5f), mSolid);
            return;
        }
        if (codePoint <= 0x2588) { // ▁▂▃▄▅▆▇█ 下方 1/8 ~ 8/8
            final int eighths = codePoint - 0x2580;
            canvas.drawRect(x0, y1 - Math.round(h * eighths / 8f), x1, y1, mSolid);
            return;
        }
        if (codePoint <= 0x258F) { // ▉▊▋▌▍▎▏ 左侧 7/8 ~ 1/8
            final int eighths = 0x2590 - codePoint;
            canvas.drawRect(x0, y0, x0 + Math.round(w * eighths / 8f), y1, mSolid);
            return;
        }
        if (codePoint == 0x2590) { // ▐ 右半块
            canvas.drawRect(x0 + Math.round(w * 0.5f), y0, x1, y1, mSolid);
            return;
        }
        if (codePoint <= 0x2593) { // ░▒▓ 阴影块：用 alpha 填充（比点阵便宜，小字号下也不会摩尔纹）
            final int alpha = (codePoint == 0x2591) ? 0x40 : (codePoint == 0x2592) ? 0x80 : 0xC0;
            final int color = mSolid.getColor();
            mSolid.setAlpha(alpha * ((color >>> 24) & 0xFF) / 0xFF);
            canvas.drawRect(x0, y0, x1, y1, mSolid);
            mSolid.setColor(color);
            return;
        }
        if (codePoint == 0x2594) { // ▔ 上方 1/8
            canvas.drawRect(x0, y0, x1, y0 + Math.round(h / 8f), mSolid);
            return;
        }
        if (codePoint == 0x2595) { // ▕ 右侧 1/8
            canvas.drawRect(x1 - Math.round(w / 8f), y0, x1, y1, mSolid);
            return;
        }
        // ▖▗▘▙▚▛▜▝▞▟ 四分块
        final int mask = QUAD[codePoint - 0x2596];
        final int mx = x0 + Math.round(w * 0.5f);
        final int my = y0 + Math.round(h * 0.5f);
        if ((mask & 0b0001) != 0) canvas.drawRect(x0, y0, mx, my, mSolid);
        if ((mask & 0b0010) != 0) canvas.drawRect(mx, y0, x1, my, mSolid);
        if ((mask & 0b0100) != 0) canvas.drawRect(x0, my, mx, y1, mSolid);
        if ((mask & 0b1000) != 0) canvas.drawRect(mx, my, x1, y1, mSolid);
    }

    // ---------------------------------------------------------------- Braille

    /**
     * U+2800–U+28FF：2 列 × 4 行点阵。Unicode Braille Patterns 的标准点序是
     * bit0→(行0,列0) bit1→(行1,列0) bit2→(行2,列0) bit3→(行0,列1)
     * bit4→(行1,列1) bit5→(行2,列1) bit6→(行3,列0) bit7→(行3,列1)。
     */
    private void drawBraille(Canvas canvas, int codePoint, int x0, int y0, int x1, int y1) {
        final int bits = codePoint - 0x2800;
        if (bits == 0) return; // U+2800 空点型
        final float cellW = (x1 - x0) / 2f;
        final float cellH = (y1 - y0) / 4f;
        // 点半径按 cell 尺寸取，别太小 —— 手表小字号下会直接消失；也不留太大的缝，
        // 图转字符画时成片的点要能连成面。
        final float radius = Math.max(1f, Math.min(cellW, cellH) * 0.45f);
        for (int bit = 0; bit < 8; bit++) {
            if ((bits & (1 << bit)) == 0) continue;
            final int col, row;
            if (bit < 6) {
                col = bit / 3;
                row = bit % 3;
            } else {
                col = bit - 6;
                row = 3;
            }
            canvas.drawCircle(x0 + (col + 0.5f) * cellW, y0 + (row + 0.5f) * cellH, radius, mSmooth);
        }
    }

    // ---------------------------------------------------------------- powerline

    private void drawPowerline(Canvas canvas, int codePoint, int x0, int y0, int x1, int y1) {
        final float cy = (y0 + y1) / 2f;
        final float t = mThin;
        switch (codePoint) {
            case 0xE0B0: // 实心右三角
                mPath.rewind();
                mPath.moveTo(x0, y0);
                mPath.lineTo(x1, cy);
                mPath.lineTo(x0, y1);
                mPath.close();
                canvas.drawPath(mPath, mSmooth);
                break;
            case 0xE0B2: // 实心左三角
                mPath.rewind();
                mPath.moveTo(x1, y0);
                mPath.lineTo(x0, cy);
                mPath.lineTo(x1, y1);
                mPath.close();
                canvas.drawPath(mPath, mSmooth);
                break;
            case 0xE0B1: // 细右分隔线
            case 0xE0B3: { // 细左分隔线
                final boolean toRight = codePoint == 0xE0B1;
                final float apex = toRight ? x1 - t / 2f : x0 + t / 2f;
                final float base = toRight ? x0 : x1;
                // 上下顶到 cell 边（上下相邻的分隔线要连成一条），越界部分由 draw() 的裁剪吃掉。
                mPath.rewind();
                mPath.moveTo(base, y0);
                mPath.lineTo(apex, cy);
                mPath.lineTo(base, y1);
                mStroke.setStrokeWidth(t);
                canvas.drawPath(mPath, mStroke);
                break;
            }
            case 0xE0B4: // 实心右半圆
            case 0xE0B5: // 细右半圆
            case 0xE0B6: // 实心左半圆
            case 0xE0B7: { // 细左半圆
                final boolean toRight = codePoint == 0xE0B4 || codePoint == 0xE0B5;
                final boolean thin = codePoint == 0xE0B5 || codePoint == 0xE0B7;
                final int w = x1 - x0;
                final float inset = thin ? t / 2f : 0f;
                if (toRight) mOval.set(x0 - w + inset, y0 + inset, x1 - inset, y1 - inset);
                else mOval.set(x0 + inset, y0 + inset, x1 + w - inset, y1 - inset);
                final float startAngle = toRight ? -90f : 90f;
                if (thin) {
                    mStroke.setStrokeWidth(t);
                    canvas.drawArc(mOval, startAngle, 180f, false, mStroke);
                } else {
                    canvas.drawArc(mOval, startAngle, 180f, true, mSmooth);
                }
                break;
            }
            default:
                break;
        }
    }
}
