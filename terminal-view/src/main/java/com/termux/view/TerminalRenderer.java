package com.termux.view;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.Typeface;

import com.termux.terminal.TerminalBuffer;
import com.termux.terminal.TerminalEmulator;
import com.termux.terminal.TerminalRow;
import com.termux.terminal.TextStyle;
import com.termux.terminal.WcWidth;

/**
 * Renderer of a {@link TerminalEmulator} into a {@link Canvas}.
 * <p/>
 * Saves font metrics, so needs to be recreated each time the typeface or font size changes.
 */
public final class TerminalRenderer {

    final int mTextSize;
    final Typeface mTypeface;
    private final Paint mTextPaint = new Paint();

    /** The width of a single mono spaced character obtained by {@link Paint#measureText(String)} on a single 'X'. */
    final float mFontWidth;
    /** The {@link Paint#getFontSpacing()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    final int mFontLineSpacing;
    /** The {@link Paint#ascent()}. See http://www.fampennings.nl/maarten/android/08numgrid/font.png */
    private final int mFontAscent;
    /** The {@link #mFontLineSpacing} + {@link #mFontAscent}. */
    final int mFontLineSpacingAndAscent;

    private final float[] asciiMeasures = new float[127];

    /**
     * Arix 修改（vendor patch #1）：置 true 时本渲染器**不画光标**，把光标交给上层的动画浮层
     * （com.arix.terminal.CursorOverlayView，做 Neovide 式的平滑位移/拖尾/呼吸）。
     * 不这么改是做不到的：光标是在 drawTextRun 里跟文字同批画的，且 TerminalView 每次按键都会
     * 把 emulator 的 blink 状态强制置 true，外部无法稳定地把它藏住。
     */
    public boolean mHideCursor = false;

    /**
     * Arix 修改（vendor patch #1）：第 0 行字符格**顶边**相对 View 顶部的偏移
     * （= mFontLineSpacing + ascent，与 render() 里 heightOffset 的排布一致）。
     * 浮层要靠它 + 已有的 getFontWidth()/getFontLineSpacing() 把「第几行第几列」换算成像素矩形。
     */
    public int getCellTopOffset() {
        return mFontLineSpacingAndAscent;
    }

    /**
     * Arix 修改（vendor patch #2）：Ghostty 式 sprite face 总开关。置 true 时
     * 制表符 / 块元素 / powerline / Braille 这几段码点不读字体，改由 {@link TerminalSprites}
     * 按 cell 网格几何绘制（手表上缺字形会出方块，这层能彻底绕开字体）。
     * 出问题时置 false 即可一键退回原来的字体渲染路径。
     */
    public boolean mSpriteEnabled = true;

    /** Arix 新增（vendor patch #2）：sprite 绘制器，随字号/字体重建。 */
    private final TerminalSprites mSprites;

    public TerminalRenderer(int textSize, Typeface typeface) {
        mTextSize = textSize;
        mTypeface = typeface;

        mTextPaint.setTypeface(typeface);
        mTextPaint.setAntiAlias(true);
        mTextPaint.setTextSize(textSize);

        mFontLineSpacing = (int) Math.ceil(mTextPaint.getFontSpacing());
        mFontAscent = (int) Math.ceil(mTextPaint.ascent());
        mFontLineSpacingAndAscent = mFontLineSpacing + mFontAscent;
        mFontWidth = mTextPaint.measureText("X");
        // Arix 新增（vendor patch #2）：传 mTextPaint 是为了让 sprite 的下划线/删除线
        // 用与 Paint.setUnderlineText 相同的基线偏移，否则框线字的装饰线会比文字低 1-2px 成台阶。
        mSprites = new TerminalSprites(mFontWidth, mTextPaint);

        StringBuilder sb = new StringBuilder(" ");
        for (int i = 0; i < asciiMeasures.length; i++) {
            sb.setCharAt(0, (char) i);
            asciiMeasures[i] = mTextPaint.measureText(sb, 0, 1);
        }
    }

    /** Render the terminal to a canvas with at a specified row scroll, and an optional rectangular selection. */
    public final void render(TerminalEmulator mEmulator, Canvas canvas, int topRow,
                             int selectionY1, int selectionY2, int selectionX1, int selectionX2) {
        final boolean reverseVideo = mEmulator.isReverseVideo();
        final int endRow = topRow + mEmulator.mRows;
        final int columns = mEmulator.mColumns;
        final int cursorCol = mEmulator.getCursorCol();
        final int cursorRow = mEmulator.getCursorRow();
        // Arix 修改（vendor patch #1）：mHideCursor 时不画光标，让位给动画浮层
        final boolean cursorVisible = !mHideCursor && mEmulator.shouldCursorBeVisible();
        final TerminalBuffer screen = mEmulator.getScreen();
        final int[] palette = mEmulator.mColors.mCurrentColors;
        final int cursorShape = mEmulator.getCursorStyle();

        if (reverseVideo)
            canvas.drawColor(palette[TextStyle.COLOR_INDEX_FOREGROUND], PorterDuff.Mode.SRC);

        float heightOffset = mFontLineSpacingAndAscent;
        for (int row = topRow; row < endRow; row++) {
            heightOffset += mFontLineSpacing;

            final int cursorX = (row == cursorRow && cursorVisible) ? cursorCol : -1;
            int selx1 = -1, selx2 = -1;
            if (row >= selectionY1 && row <= selectionY2) {
                if (row == selectionY1) selx1 = selectionX1;
                selx2 = (row == selectionY2) ? selectionX2 : mEmulator.mColumns;
            }

            TerminalRow lineObject = screen.allocateFullLineIfNecessary(screen.externalToInternalRow(row));
            final char[] line = lineObject.mText;
            final int charsUsedInLine = lineObject.getSpaceUsed();

            long lastRunStyle = 0;
            boolean lastRunInsideCursor = false;
            boolean lastRunInsideSelection = false;
            int lastRunStartColumn = -1;
            int lastRunStartIndex = 0;
            boolean lastRunFontWidthMismatch = false;
            boolean lastRunIsSprite = false; // Arix 新增（vendor patch #2）
            int currentCharIndex = 0;
            float measuredWidthForRun = 0.f;

            for (int column = 0; column < columns; ) {
                final char charAtIndex = line[currentCharIndex];
                final boolean charIsHighsurrogate = Character.isHighSurrogate(charAtIndex);
                final int charsForCodePoint = charIsHighsurrogate ? 2 : 1;
                final int codePoint = charIsHighsurrogate ? Character.toCodePoint(charAtIndex, line[currentCharIndex + 1]) : charAtIndex;
                final int codePointWcWidth = WcWidth.width(codePoint);
                final boolean insideCursor = (cursorX == column || (codePointWcWidth == 2 && cursorX == column + 1));
                final boolean insideSelection = column >= selx1 && column <= selx2;
                final long style = lineObject.getStyle(column);

                // Arix 新增（vendor patch #2）：sprite face —— 命中的码点不走字体，
                // 因此既不需要量字宽，也绝不能触发下面的横向缩放（会破坏 cell 网格对齐）。
                final boolean spriteCodePoint = mSpriteEnabled && TerminalSprites.isSpriteCodePoint(codePoint);

                // Check if the measured text width for this code point is not the same as that expected by wcwidth().
                // This could happen for some fonts which are not truly monospace, or for more exotic characters such as
                // smileys which android font renders as wide.
                // If this is detected, we draw this code point scaled to match what wcwidth() expects.
                final float measuredCodePointWidth = spriteCodePoint ? (codePointWcWidth * mFontWidth)
                    : ((codePoint < asciiMeasures.length) ? asciiMeasures[codePoint] : mTextPaint.measureText(line,
                    currentCharIndex, charsForCodePoint));
                final boolean fontWidthMismatch = !spriteCodePoint && Math.abs(measuredCodePointWidth / mFontWidth - codePointWcWidth) > 0.01;

                // Arix 修改（vendor patch #2）：sprite 与非 sprite 不能混在同一个 run 里，加一个断点条件。
                if (style != lastRunStyle || insideCursor != lastRunInsideCursor || insideSelection != lastRunInsideSelection || fontWidthMismatch || lastRunFontWidthMismatch || spriteCodePoint != lastRunIsSprite) {
                    if (column == 0) {
                        // Skip first column as there is nothing to draw, just record the current style.
                    } else {
                        final int columnWidthSinceLastRun = column - lastRunStartColumn;
                        final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
                        int cursorColor = lastRunInsideCursor ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
                        boolean invertCursorTextColor = false;
                        if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                            invertCursorTextColor = true;
                        }
                        drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun,
                            lastRunStartIndex, charsSinceLastRun, measuredWidthForRun,
                            cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                            lastRunIsSprite);
                    }
                    measuredWidthForRun = 0.f;
                    lastRunStyle = style;
                    lastRunInsideCursor = insideCursor;
                    lastRunInsideSelection = insideSelection;
                    lastRunStartColumn = column;
                    lastRunStartIndex = currentCharIndex;
                    lastRunFontWidthMismatch = fontWidthMismatch;
                    lastRunIsSprite = spriteCodePoint; // Arix 新增（vendor patch #2）
                }
                measuredWidthForRun += measuredCodePointWidth;
                column += codePointWcWidth;
                currentCharIndex += charsForCodePoint;
                while (currentCharIndex < charsUsedInLine && WcWidth.width(line, currentCharIndex) <= 0) {
                    // Eat combining chars so that they are treated as part of the last non-combining code point,
                    // instead of e.g. being considered inside the cursor in the next run.
                    currentCharIndex += Character.isHighSurrogate(line[currentCharIndex]) ? 2 : 1;
                }
            }

            final int columnWidthSinceLastRun = columns - lastRunStartColumn;
            final int charsSinceLastRun = currentCharIndex - lastRunStartIndex;
            int cursorColor = lastRunInsideCursor ? mEmulator.mColors.mCurrentColors[TextStyle.COLOR_INDEX_CURSOR] : 0;
            boolean invertCursorTextColor = false;
            if (lastRunInsideCursor && cursorShape == TerminalEmulator.TERMINAL_CURSOR_STYLE_BLOCK) {
                invertCursorTextColor = true;
            }
            drawTextRun(canvas, line, palette, heightOffset, lastRunStartColumn, columnWidthSinceLastRun, lastRunStartIndex, charsSinceLastRun,
                measuredWidthForRun, cursorColor, cursorShape, lastRunStyle, reverseVideo || invertCursorTextColor || lastRunInsideSelection,
                lastRunIsSprite);
        }
    }

    /** Arix 修改（vendor patch #2）：末尾多了一个 isSpriteRun 参数。 */
    private void drawTextRun(Canvas canvas, char[] text, int[] palette, float y, int startColumn, int runWidthColumns,
                             int startCharIndex, int runWidthChars, float mes, int cursor, int cursorStyle,
                             long textStyle, boolean reverseVideo, boolean isSpriteRun) {
        int foreColor = TextStyle.decodeForeColor(textStyle);
        final int effect = TextStyle.decodeEffect(textStyle);
        int backColor = TextStyle.decodeBackColor(textStyle);
        final boolean bold = (effect & (TextStyle.CHARACTER_ATTRIBUTE_BOLD | TextStyle.CHARACTER_ATTRIBUTE_BLINK)) != 0;
        final boolean underline = (effect & TextStyle.CHARACTER_ATTRIBUTE_UNDERLINE) != 0;
        final boolean italic = (effect & TextStyle.CHARACTER_ATTRIBUTE_ITALIC) != 0;
        final boolean strikeThrough = (effect & TextStyle.CHARACTER_ATTRIBUTE_STRIKETHROUGH) != 0;
        final boolean dim = (effect & TextStyle.CHARACTER_ATTRIBUTE_DIM) != 0;

        if ((foreColor & 0xff000000) != 0xff000000) {
            // Let bold have bright colors if applicable (one of the first 8):
            if (bold && foreColor >= 0 && foreColor < 8) foreColor += 8;
            foreColor = palette[foreColor];
        }

        if ((backColor & 0xff000000) != 0xff000000) {
            backColor = palette[backColor];
        }

        // Reverse video here if _one and only one_ of the reverse flags are set:
        final boolean reverseVideoHere = reverseVideo ^ (effect & (TextStyle.CHARACTER_ATTRIBUTE_INVERSE)) != 0;
        if (reverseVideoHere) {
            int tmp = foreColor;
            foreColor = backColor;
            backColor = tmp;
        }

        // Arix 修改（vendor patch #3）开始：背景矩形 / 光标矩形改走整数格边界。
        // 上游把这两个矩形和文字一起画在「可能被横向缩放」的坐标系里，x 用的是未取整的
        // startColumn * mFontWidth（小数）。两个后果：
        //   1) 一行会因样式变化被切成多个 run，相邻矩形共用一条小数边界时，开着 AA 的 paint
        //      只把该列像素上到约 77.5% 的新背景 —— 带背景色的表格里，每个框线字两侧各出现一条
        //      1px 偏暗竖线；
        //   2) TerminalSprites 是按 Math.round(绝对列号 * fontWidth) 的整数格边界画的，与小数矩形
        //      最多差半个像素，反色 / 选中时 █ ▐ ▀ 边上会多出一条细边或一条缝。
        // 修法：矩形按**绝对列号**取整（不是「起点 + 宽度累加」，累加的浮点误差会让相邻 run 的
        // 边界对不上），这样相邻矩形必然共用同一个整数边界，接缝和与 sprite 的半像素错位一起消失。
        // 另外这两个矩形描述的是 cell 网格，本来就不该跟着字形横向缩放：上游是靠把 left/right
        // 预先除以缩放比来抵消，几何等价；这里改成在 canvas.scale 之前画完，结果一致但是精确的。
        // y 方向本来就是整数（heightOffset = 整数 mFontLineSpacingAndAscent + n * 整数 mFontLineSpacing，
        // mFontAscent 也是整数），只有下划线光标的 /4 会出小数，顺手取整。
        final int cellLeft = Math.round(startColumn * mFontWidth);
        final int cellRight = Math.round((startColumn + runWidthColumns) * mFontWidth);

        if (backColor != palette[TextStyle.COLOR_INDEX_BACKGROUND]) {
            // Only draw non-default background.
            mTextPaint.setColor(backColor);
            mTextPaint.setAntiAlias(false);   // Arix：纯色矩形边界已是整数像素，AA 只会制造接缝
            canvas.drawRect(cellLeft, y - mFontLineSpacingAndAscent + mFontAscent, cellRight, y, mTextPaint);
            mTextPaint.setAntiAlias(true);
        }

        if (cursor != 0) {
            mTextPaint.setColor(cursor);
            float cursorHeight = mFontLineSpacingAndAscent - mFontAscent;
            int cursorRight = cellRight;
            if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_UNDERLINE) cursorHeight = Math.round(cursorHeight / 4.f);
            else if (cursorStyle == TerminalEmulator.TERMINAL_CURSOR_STYLE_BAR) cursorRight = cellLeft + Math.round((cellRight - cellLeft) / 4.f);
            mTextPaint.setAntiAlias(false);   // Arix：同上
            canvas.drawRect(cellLeft, y - cursorHeight, cursorRight, y, mTextPaint);
            mTextPaint.setAntiAlias(true);
        }
        // Arix 修改（vendor patch #3）结束。

        // 文字起点保持上游的小数坐标（不取整）：字形位置必须只由列号决定，取整会让同一个字符
        // 因为 run 起点不同（选中 / 光标 / 样式边界一移动就变）而左右抖半个像素。
        float left = startColumn * mFontWidth;

        mes = mes / mFontWidth;
        boolean savedMatrix = false;
        if (Math.abs(mes - runWidthColumns) > 0.01) {
            canvas.save();
            canvas.scale(runWidthColumns / mes, 1.f);
            left *= mes / runWidthColumns;
            savedMatrix = true;
        }

        if ((effect & TextStyle.CHARACTER_ATTRIBUTE_INVISIBLE) == 0) {
            if (dim) {
                int red = (0xFF & (foreColor >> 16));
                int green = (0xFF & (foreColor >> 8));
                int blue = (0xFF & foreColor);
                // Dim color handling used by libvte which in turn took it from xterm
                // (https://bug735245.bugzilla-attachments.gnome.org/attachment.cgi?id=284267):
                red = red * 2 / 3;
                green = green * 2 / 3;
                blue = blue * 2 / 3;
                foreColor = 0xFF000000 + (red << 16) + (green << 8) + blue;
            }

            // Arix 新增（vendor patch #2）：整段都是 sprite 码点时改走几何绘制。
            // foreColor 直接复用上面已经决议完的结果（含 inverse / 选中 / dim / bold 提亮），不重算。
            // cell 顶边 = y - mFontLineSpacing（与上面背景矩形的 y - mFontLineSpacingAndAscent + mFontAscent 等价），
            // 横向边界在 TerminalSprites 里按绝对列号取整，保证相邻 cell 严丝合缝。
            if (isSpriteRun) {
                mSprites.drawRun(canvas, text, startCharIndex, runWidthChars, startColumn, mFontWidth,
                    Math.round(y) - mFontLineSpacing, mFontLineSpacing, foreColor, underline, strikeThrough);
            } else {
                mTextPaint.setFakeBoldText(bold);
                mTextPaint.setUnderlineText(underline);
                mTextPaint.setTextSkewX(italic ? -0.35f : 0.f);
                mTextPaint.setStrikeThruText(strikeThrough);
                mTextPaint.setColor(foreColor);

                // The text alignment is the default Paint.Align.LEFT.
                canvas.drawTextRun(text, startCharIndex, runWidthChars, startCharIndex, runWidthChars, left, y - mFontLineSpacingAndAscent, false, mTextPaint);
            }
        }

        if (savedMatrix) canvas.restore();
    }

    public float getFontWidth() {
        return mFontWidth;
    }

    public int getFontLineSpacing() {
        return mFontLineSpacing;
    }
}
