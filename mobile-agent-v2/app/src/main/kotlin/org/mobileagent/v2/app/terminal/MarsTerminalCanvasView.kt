package org.mobileagent.v2.app.terminal

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.text.InputType
import android.util.TypedValue
import android.view.Choreographer
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import kotlin.math.abs

/**
 * 60fps zero-allocation Canvas terminal view backed by Rust `VtGrid` RLE snapshots.
 *
 * - Driven by [Choreographer.FrameCallback] with `dirty_version` short-circuiting so idle frames
 *   skip redraw and perform zero JNI/file I/O.
 * - Immediately unregisters [Choreographer.FrameCallback] and pending resize callbacks when hidden
 *   or detached from window.
 * - Pre-allocates all [Paint], [Typeface], and palette structures so [onDraw] allocates zero objects.
 * - Debounces [onSizeChanged] grid resize notifications by 80 ms (`cols` 20..240, `rows` 8..120).
 * - Compatible with `minSdk = 28` (`workstation`) and `minSdk = 31` (`standard`).
 */
class MarsTerminalCanvasView(
    context: Context,
    private val modifierState: OneShotModifierState,
    private val dirtyVersionProvider: () -> Long,
    private val snapshotProvider: (lastSeenDirtyVersion: Long) -> TerminalScreenSnapshot?,
    private val onInputBytes: (ByteArray) -> Unit,
    private val onResizeDebounced: (cols: Int, rows: Int) -> Unit,
    private val onModifiersChanged: (ModifierSnapshot) -> Unit = {},
    private val onFontSizeChanged: (Float) -> Unit = {},
    private val onVisibilityToggled: (Boolean) -> Unit = {},
    initialFontSizeSp: Float = WorkstationUiState.DEFAULT_FONT_SIZE_SP,
) : View(context) {

    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = TYPEFACE_NORMAL
        color = DEFAULT_FG_COLOR
    }
    private val bgPaint = Paint().apply {
        style = Paint.Style.FILL
    }
    private val cursorPaint = Paint().apply {
        style = Paint.Style.FILL
        color = CURSOR_COLOR
    }
    private val fontMetrics = Paint.FontMetrics()

    private var fontSizeSp: Float = initialFontSizeSp.coerceIn(
        WorkstationUiState.MIN_FONT_SIZE_SP,
        WorkstationUiState.MAX_FONT_SIZE_SP,
    )
    private var cellWidth: Float = 16f
    private var cellHeight: Float = 28f
    private var baselineOffset: Float = 22f

    private var cachedSnapshot: TerminalScreenSnapshot? = null
    private var renderedDirtyVersion: Long = WorkstationController.NO_DIRTY_VERSION
    private var lastReportedCols: Int = -1
    private var lastReportedRows: Int = -1
    private var pendingCols: Int = WorkstationUiState.MIN_VIEWPORT_COLS
    private var pendingRows: Int = WorkstationUiState.MIN_VIEWPORT_ROWS

    private var tabActive: Boolean = false
    private var rawInputEnabled: Boolean = false
    private var frameLoopRunning: Boolean = false
    private var scalingInProgress: Boolean = false
    private var downX: Float = 0f
    private var downY: Float = 0f

    private val resizeRunnable = Runnable {
        val cols = pendingCols
        val rows = pendingRows
        if (cols != lastReportedCols || rows != lastReportedRows) {
            lastReportedCols = cols
            lastReportedRows = rows
            onResizeDebounced(cols, rows)
        }
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!frameLoopRunning) return
            val latestVer = dirtyVersionProvider()
            if (latestVer != renderedDirtyVersion) {
                val snap = snapshotProvider(renderedDirtyVersion)
                if (snap != null) {
                    cachedSnapshot = snap
                    renderedDirtyVersion = snap.dirtyVersion
                    invalidate()
                }
            }
            if (frameLoopRunning) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                scalingInProgress = true
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                if (factor.isFinite() && factor > 0f) {
                    applyFontSizeSp(fontSizeSp * factor, notifyListener = true)
                    scheduleDebouncedResize()
                    invalidate()
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                scalingInProgress = false
            }
        },
    )

    init {
        isFocusable = false
        isFocusableInTouchMode = false
        setBackgroundColor(DEFAULT_BG_COLOR)
        applyFontSizeSp(fontSizeSp, notifyListener = false)
    }

    fun setTabActive(active: Boolean) {
        if (tabActive == active) return
        tabActive = active
        reconcileFrameLoop()
    }

    /**
     * Switches between read-only 60fps monitor mode (default `false`: tapping never pops up
     * raw IME) and raw passthrough terminal input mode (`true`).
     */
    fun setRawInputEnabled(enabled: Boolean) {
        if (rawInputEnabled == enabled) return
        rawInputEnabled = enabled
        isFocusable = enabled
        isFocusableInTouchMode = enabled
        if (enabled) {
            requestFocus()
        } else {
            clearFocus()
            hideSoftKeyboard()
        }
    }

    fun isRawInputEnabled(): Boolean = rawInputEnabled

    fun applyExternalFontSizeSp(sp: Float) {
        if (abs(sp - fontSizeSp) >= 0.1f) {
            applyFontSizeSp(sp, notifyListener = false)
            scheduleDebouncedResize()
            invalidate()
        }
    }

    fun currentViewportGridSize(): Pair<Int, Int> {
        val availW = (width - paddingLeft - paddingRight).coerceAtLeast(1)
        val availH = (height - paddingTop - paddingBottom).coerceAtLeast(1)
        if (width <= 0 || height <= 0 || cellWidth <= 0f || cellHeight <= 0f) {
            return TerminalSessionConfig.DEFAULT_COLS to TerminalSessionConfig.DEFAULT_ROWS
        }
        val cols = (availW / cellWidth).toInt()
            .coerceIn(WorkstationUiState.MIN_VIEWPORT_COLS, WorkstationUiState.MAX_VIEWPORT_COLS)
        val rows = (availH / cellHeight).toInt()
            .coerceIn(WorkstationUiState.MIN_VIEWPORT_ROWS, WorkstationUiState.MAX_VIEWPORT_ROWS)
        return cols to rows
    }

    fun release() {
        stopFrameLoop()
        removeCallbacks(resizeRunnable)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reconcileFrameLoop()
    }

    override fun onDetachedFromWindow() {
        stopFrameLoop()
        removeCallbacks(resizeRunnable)
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        reconcileFrameLoop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        reconcileFrameLoop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            scheduleDebouncedResize()
        }
    }

    override fun onCheckIsTextEditor(): Boolean = rawInputEnabled

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? {
        if (!rawInputEnabled) return null
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val raw = text?.toString()
                if (!raw.isNullOrEmpty()) {
                    emitBytes(modifierState.consumeForText(raw))
                }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                val count = beforeLength.coerceAtLeast(1)
                for (i in 0 until count) {
                    emitBytes(modifierState.consumeForSpecialKey(TerminalSpecialKey.BACKSPACE))
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return handleTerminalKeyDown(event.keyCode, event)
                }
                return true
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (rawInputEnabled && handleTerminalKeyDown(keyCode, event)) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.x
                downY = event.y
                return true
            }
            MotionEvent.ACTION_UP -> {
                val dx = abs(event.x - downX)
                val dy = abs(event.y - downY)
                if (!scalingInProgress && dx < TAP_SLOP_PX && dy < TAP_SLOP_PX) {
                    performClick()
                }
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        if (rawInputEnabled) {
            requestFocus()
            showSoftKeyboard()
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(DEFAULT_BG_COLOR)

        val snap = cachedSnapshot
        val padLeft = paddingLeft.toFloat()
        val padTop = paddingTop.toFloat()

        if (snap == null || snap.lines.isEmpty()) {
            textPaint.typeface = TYPEFACE_NORMAL
            textPaint.isUnderlineText = false
            textPaint.color = PLACEHOLDER_FG_COLOR
            canvas.drawText(EMPTY_PLACEHOLDER_LINE_1, padLeft, padTop + baselineOffset, textPaint)
            canvas.drawText(EMPTY_PLACEHOLDER_LINE_2, padLeft, padTop + cellHeight + baselineOffset, textPaint)
            return
        }

        val lines = snap.lines
        val rowCount = lines.size
        var cursorRow = 0
        var cursorCol = 0

        for (rowIdx in 0 until rowCount) {
            val line = lines[rowIdx]
            val top = padTop + rowIdx * cellHeight
            val bottom = top + cellHeight
            val baselineY = top + baselineOffset
            val spans = line.spans
            val spanCount = spans.size
            var col = 0

            for (spanIdx in 0 until spanCount) {
                val span = spans[spanIdx]
                val text = span.text
                val len = text.length
                if (len == 0) continue

                val x = padLeft + col * cellWidth
                val spanWidth = len * cellWidth
                var fg = resolveColor(span.fg, DEFAULT_FG_COLOR)
                var bg = resolveColor(span.bg, DEFAULT_BG_COLOR)
                if (span.inverse) {
                    val tmp = fg
                    fg = bg
                    bg = tmp
                }
                if (bg != DEFAULT_BG_COLOR) {
                    bgPaint.color = bg
                    canvas.drawRect(x, top, x + spanWidth, bottom, bgPaint)
                }

                textPaint.color = fg
                textPaint.typeface = cachedTypeface(span.bold, span.italic)
                textPaint.isUnderlineText = span.underline
                canvas.drawText(text, x, baselineY, textPaint)
                col += len
            }

            if (line.text.isNotEmpty()) {
                cursorRow = rowIdx
                cursorCol = line.text.length.coerceAtMost((snap.cols - 1).coerceAtLeast(0))
            }
        }

        val cursorX = padLeft + cursorCol * cellWidth
        val cursorTop = padTop + cursorRow * cellHeight
        canvas.drawRect(cursorX, cursorTop, cursorX + cellWidth, cursorTop + cellHeight, cursorPaint)
    }

    private fun handleTerminalKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // Never intercept hardware emergency stop keys or Android system navigation.
        if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN ||
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_HOME ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
            keyCode == KeyEvent.KEYCODE_POWER
        ) {
            return false
        }

        val physCtrl = event.isCtrlPressed
        val physAlt = event.isAltPressed

        val special = when (keyCode) {
            KeyEvent.KEYCODE_ESCAPE -> TerminalSpecialKey.ESC
            KeyEvent.KEYCODE_TAB -> TerminalSpecialKey.TAB
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> TerminalSpecialKey.ENTER
            KeyEvent.KEYCODE_DEL -> TerminalSpecialKey.BACKSPACE
            KeyEvent.KEYCODE_FORWARD_DEL -> TerminalSpecialKey.DELETE
            KeyEvent.KEYCODE_DPAD_UP -> TerminalSpecialKey.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> TerminalSpecialKey.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> TerminalSpecialKey.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> TerminalSpecialKey.RIGHT
            KeyEvent.KEYCODE_MOVE_HOME -> TerminalSpecialKey.HOME
            KeyEvent.KEYCODE_MOVE_END -> TerminalSpecialKey.END
            KeyEvent.KEYCODE_PAGE_UP -> TerminalSpecialKey.PAGE_UP
            KeyEvent.KEYCODE_PAGE_DOWN -> TerminalSpecialKey.PAGE_DOWN
            else -> null
        }
        if (special != null) {
            emitBytes(modifierState.consumeForSpecialKey(special, physCtrl, physAlt))
            return true
        }

        val cleanMeta = event.metaState and (KeyEvent.META_CTRL_MASK or KeyEvent.META_ALT_MASK).inv()
        val unicode = event.getUnicodeChar(cleanMeta)
        if (unicode != 0 && (unicode and KeyCharacterMap.COMBINING_ACCENT) == 0) {
            emitBytes(modifierState.consumeForChar(unicode.toChar(), physCtrl, physAlt))
            return true
        }
        return false
    }

    private fun emitBytes(bytes: ByteArray) {
        if (bytes.isNotEmpty()) {
            onInputBytes(bytes)
        }
        onModifiersChanged(modifierState.snapshot())
    }

    private fun showSoftKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideSoftKeyboard() {
        val imm = context.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun applyFontSizeSp(sp: Float, notifyListener: Boolean) {
        val clamped = sp.coerceIn(
            WorkstationUiState.MIN_FONT_SIZE_SP,
            WorkstationUiState.MAX_FONT_SIZE_SP,
        )
        fontSizeSp = clamped
        textPaint.textSize = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            clamped,
            resources.displayMetrics,
        )
        textPaint.typeface = TYPEFACE_NORMAL
        textPaint.getFontMetrics(fontMetrics)
        cellWidth = textPaint.measureText("M").coerceAtLeast(6f)
        cellHeight = (fontMetrics.descent - fontMetrics.ascent + fontMetrics.leading).coerceAtLeast(10f)
        baselineOffset = -fontMetrics.ascent
        if (notifyListener) {
            onFontSizeChanged(clamped)
        }
    }

    private fun scheduleDebouncedResize() {
        if (width <= 0 || height <= 0) return
        val (cols, rows) = currentViewportGridSize()
        pendingCols = cols
        pendingRows = rows
        removeCallbacks(resizeRunnable)
        postDelayed(resizeRunnable, RESIZE_DEBOUNCE_MS)
    }

    private fun reconcileFrameLoop() {
        val shouldRun = tabActive && isAttachedToWindow && visibility == VISIBLE && windowVisibility == VISIBLE
        onVisibilityToggled(shouldRun)
        if (shouldRun) {
            startFrameLoop()
        } else {
            stopFrameLoop()
        }
    }

    private fun startFrameLoop() {
        if (frameLoopRunning) return
        frameLoopRunning = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopFrameLoop() {
        if (!frameLoopRunning) return
        frameLoopRunning = false
        Choreographer.getInstance().removeFrameCallback(frameCallback)
    }

    private fun resolveColor(style: TerminalColorStyle, defaultColor: Int): Int = when (style) {
        is TerminalColorStyle.Default -> defaultColor
        is TerminalColorStyle.Indexed -> ANSI_256_PALETTE[style.index and 0xFF]
        is TerminalColorStyle.Rgb ->
            (0xFF shl 24) or ((style.r and 0xFF) shl 16) or ((style.g and 0xFF) shl 8) or (style.b and 0xFF)
    }

    private fun cachedTypeface(bold: Boolean, italic: Boolean): Typeface = when {
        bold && italic -> TYPEFACE_BOLD_ITALIC
        bold -> TYPEFACE_BOLD
        italic -> TYPEFACE_ITALIC
        else -> TYPEFACE_NORMAL
    }

    companion object {
        private const val RESIZE_DEBOUNCE_MS: Long = 80L
        private const val TAP_SLOP_PX: Float = 24f
        private const val DEFAULT_BG_COLOR: Int = 0xFF141414.toInt()
        private const val DEFAULT_FG_COLOR: Int = 0xFFECECEC.toInt()
        private const val PLACEHOLDER_FG_COLOR: Int = 0xFF929292.toInt()
        private const val CURSOR_COLOR: Int = 0xAA999999.toInt()
        private const val EMPTY_PLACEHOLDER_LINE_1: String = "Abel 工作站终端未启动"
        private const val EMPTY_PLACEHOLDER_LINE_2: String = "点击上方「启动/重启 Shell」开始会话（点击此画布唤起输入法，双指缩放字号）"

        private val TYPEFACE_NORMAL: Typeface = Typeface.MONOSPACE
        private val TYPEFACE_BOLD: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        private val TYPEFACE_ITALIC: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.ITALIC)
        private val TYPEFACE_BOLD_ITALIC: Typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD_ITALIC)

        private val ANSI_256_PALETTE: IntArray = buildAnsi256Palette()

        private fun buildAnsi256Palette(): IntArray {
            val palette = IntArray(256)
            val base16 = intArrayOf(
                0xFF1A1A1A.toInt(), 0xFFA1A1A1.toInt(), 0xFF898989.toInt(), 0xFF9C9C9C.toInt(),
                0xFF999999.toInt(), 0xFFA7A7A7.toInt(), 0xFF9C9C9C.toInt(), 0xFFB8B8B8.toInt(),
                0xFF757575.toInt(), 0xFFBCBCBC.toInt(), 0xFFA1A1A1.toInt(), 0xFFB4B4B4.toInt(),
                0xFFB2B2B2.toInt(), 0xFFBEBEBE.toInt(), 0xFFAFAFAF.toInt(), 0xFFF2F2F2.toInt(),
            )
            for (i in 0 until 16) palette[i] = base16[i]
            val steps = intArrayOf(24, 80, 128, 176, 216, 240)
            var idx = 16
            for (r in 0..5) {
                for (g in 0..5) {
                    for (b in 0..5) {
                        val level = ((steps[r] * 77 + steps[g] * 150 + steps[b] * 29) / 256).coerceIn(20, 236)
                        palette[idx++] = (0xFF shl 24) or (level shl 16) or (level shl 8) or level
                    }
                }
            }
            for (gray in 0 until 24) {
                val level = (20 + gray * 9).coerceIn(20, 236)
                palette[232 + gray] = (0xFF shl 24) or (level shl 16) or (level shl 8) or level
            }
            return palette
        }
    }
}
