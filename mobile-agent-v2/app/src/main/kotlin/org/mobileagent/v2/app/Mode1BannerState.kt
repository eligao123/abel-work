package org.mobileagent.v2.app

import android.os.Build
import android.view.Gravity
import android.view.WindowManager.LayoutParams
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import kotlin.math.abs
import kotlin.math.roundToInt

internal object Mode1BannerLayout {
    const val TYPE = LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
    const val GRAVITY = Gravity.TOP or Gravity.CENTER_HORIZONTAL
    const val FLAGS = LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCH_MODAL or
        LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or LayoutParams.FLAG_LAYOUT_IN_SCREEN
    const val CUTOUT_MODE = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    const val TOP_GAP_DP = 6
    const val ISLAND_TOP_GAP_DP = 3
    const val ISLAND_HEIGHT_DP = 36
    const val ISLAND_WIDTH_WITH_CUTOUT_DP = 252
    const val ISLAND_WIDTH_NO_CUTOUT_DP = 224
    const val ISLAND_MAX_BOTTOM_PX = 160
    const val AVOIDANCE_TOP_ZONE_PX = 420
    const val AVOIDANCE_MARGIN_PX = 24

    data class DynamicIslandGeometry(
        val hasCenteredCutout: Boolean,
        val islandWidthPx: Int,
        val islandHeightPx: Int,
        val islandTopPx: Int,
        val cutoutGapPx: Int,
        val expandedTopPaddingPx: Int,
    )

    data class WindowSize(val width: Int, val height: Int)

    fun windowSize(compact: Boolean, geometry: DynamicIslandGeometry, expandedWidth: () -> Int): WindowSize =
        if (compact) WindowSize(geometry.islandWidthPx, geometry.islandHeightPx)
        else WindowSize(expandedWidth(), LayoutParams.WRAP_CONTENT)

    fun cutoutMode(sdkInt: Int = Build.VERSION.SDK_INT): Int =
        if (sdkInt >= Build.VERSION_CODES.R) LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        else CUTOUT_MODE

    fun flags(passThrough: Boolean, focusable: Boolean = false): Int {
        val base = if (focusable && !passThrough) {
            FLAGS and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            FLAGS or LayoutParams.FLAG_NOT_FOCUSABLE
        }
        return if (passThrough) base or LayoutParams.FLAG_NOT_TOUCHABLE else base
    }

    /**
     * Computes Dynamic Island pill geometry around a centered top punch-hole camera cutout
     * (e.g., Galaxy S24 Rect(511, 0, 569, 103) at density=3.0) so the pitch-black capsule
     * cleanly envelops the lens inside the status bar without covering app search bars.
     */
    fun computeIslandGeometry(
        displayWidthPx: Int,
        density: Float,
        cutoutLeftPx: Int = 0,
        cutoutTopPx: Int = 0,
        cutoutRightPx: Int = 0,
        cutoutBottomPx: Int = 0,
        config: DynamicIslandConfig = DynamicIslandConfig(),
    ): DynamicIslandGeometry {
        val clamped = config.clamped()
        val cutoutWidth = (cutoutRightPx - cutoutLeftPx).coerceAtLeast(0)
        val cutoutCenterX = (cutoutLeftPx + cutoutRightPx) / 2
        val centered = cutoutWidth > 0 && cutoutBottomPx > 0 &&
            cutoutTopPx <= (16 * density).roundToInt() &&
            abs(cutoutCenterX - displayWidthPx / 2) <= (24 * density).roundToInt()
        val maxSafeWidth = (displayWidthPx - (16 * density).roundToInt()).coerceAtLeast(1)
        val userHeightPx = (clamped.heightDp * density).roundToInt()
        if (!centered) {
            val topOffset = if (clamped.topOffsetDp == DynamicIslandConfig.DEFAULT_TOP_OFFSET_DP) {
                TOP_GAP_DP
            } else {
                clamped.topOffsetDp.coerceAtLeast(0)
            }
            val targetWidthDp = if (clamped.widthDp == DynamicIslandConfig.DEFAULT_WIDTH_DP) {
                ISLAND_WIDTH_NO_CUTOUT_DP
            } else {
                clamped.widthDp
            }
            return DynamicIslandGeometry(
                hasCenteredCutout = false,
                islandWidthPx = minOf((targetWidthDp * density).roundToInt(), maxSafeWidth).coerceAtLeast(1),
                islandHeightPx = userHeightPx,
                islandTopPx = (topOffset * density).roundToInt(),
                cutoutGapPx = 0,
                expandedTopPaddingPx = (8 * density).roundToInt(),
            )
        }
        val topPx = (clamped.topOffsetDp * density).roundToInt().coerceAtLeast(0)
        val heightPx = if (clamped.heightDp != DynamicIslandConfig.DEFAULT_HEIGHT_DP) {
            userHeightPx
        } else {
            maxOf(userHeightPx, cutoutBottomPx - topPx + (4 * density).roundToInt())
        }
        val cutoutGapPx = (cutoutWidth + (12 * density)).roundToInt()
        val widthPx = minOf((clamped.widthDp * density).roundToInt(), maxSafeWidth)
            .coerceAtLeast(minOf(cutoutGapPx + (120 * density).roundToInt(), maxSafeWidth))
        val expandedTopPad = maxOf(
            (10 * density).roundToInt(),
            cutoutBottomPx - topPx + (6 * density).roundToInt(),
        )
        return DynamicIslandGeometry(
            hasCenteredCutout = true,
            islandWidthPx = widthPx,
            islandHeightPx = heightPx,
            islandTopPx = topPx,
            cutoutGapPx = cutoutGapPx,
            expandedTopPaddingPx = expandedTopPad,
        )
    }

    /**
     * Returns true when a gesture target falls inside the banner bounds (with safety margin).
     * When the banner is in compact Dynamic Island mode (inside the status bar),
     * app search bars below the status bar are completely unobstructed and need zero pass-through delay.
     * When expanded into a full card, the full top avoidance zone protects top search bars.
     */
    fun shouldAvoidGesture(
        x: Int,
        y: Int,
        bannerLeft: Int,
        bannerTop: Int,
        bannerRight: Int,
        bannerBottom: Int,
        topZonePx: Int = AVOIDANCE_TOP_ZONE_PX,
        marginPx: Int = AVOIDANCE_MARGIN_PX,
        compactIslandMaxBottomPx: Int = ISLAND_MAX_BOTTOM_PX,
    ): Boolean {
        if (bannerBottom > compactIslandMaxBottomPx && y < maxOf(topZonePx, bannerBottom + marginPx)) {
            return true
        }
        return x >= bannerLeft - marginPx && x < bannerRight + marginPx &&
            y >= bannerTop - marginPx && y < bannerBottom + marginPx
    }

    fun width(safeWidthPx: Int, density: Float): Int =
        minOf((460 * density).roundToInt(), safeWidthPx - 2 * (12 * density).roundToInt()).coerceAtLeast(1)

    fun compactVisualHeightPx(
        geometry: DynamicIslandGeometry,
        hasInlineActionButtons: Boolean,
        minTouchPx: Int,
    ): Int = if (hasInlineActionButtons) maxOf(geometry.islandHeightPx, minTouchPx) else geometry.islandHeightPx

    fun compactVisualRadiusDp(heightDp: Int): Int =
        ((heightDp.coerceIn(DynamicIslandConfig.MIN_HEIGHT_DP, DynamicIslandConfig.MAX_HEIGHT_DP) + 1) / 2)
            .coerceIn(15, 28)

    fun notificationExpandedWidth(
        safeWidthPx: Int,
        density: Float,
        config: DynamicIslandConfig = DynamicIslandConfig(),
    ): Int {
        val maxSafe = width(safeWidthPx, density)
        val desired = (config.clamped().expandedWidthDp * density).roundToInt()
        val minFloor = minOf((DynamicIslandConfig.MIN_EXPANDED_WIDTH_DP * density).roundToInt(), maxSafe)
        return desired.coerceIn(minFloor, maxSafe).coerceAtLeast(1)
    }

    fun notificationExpandedMaxHeightPx(
        availableHeightPx: Int,
        density: Float,
        config: DynamicIslandConfig = DynamicIslandConfig(),
    ): Int {
        val desired = (config.clamped().expandedMaxHeightDp * density).roundToInt()
        return minOf(desired, availableHeightPx.coerceAtLeast(1)).coerceAtLeast(1)
    }

    fun notificationBodyMaxLines(config: DynamicIslandConfig = DynamicIslandConfig()): Int =
        ((config.clamped().expandedMaxHeightDp - 110) / 18).coerceIn(2, 12)
}

/** Presentation of the single overlay window. All inputs and transitions run on the main thread. */
internal class Mode1BannerState {
    enum class Presentation {
        HIDDEN, FOLDED, COMPACT, INTERVENTION, LOOP_PAUSE;

        val showsPromptPanel: Boolean get() = this == INTERVENTION || this == LOOP_PAUSE

        fun usesCompactWindow(paused: Boolean, manualExpanded: Boolean): Boolean =
            this == FOLDED || (this == COMPACT && !paused && !manualExpanded)
    }

    private var task: Mode1UserPause? = null
    private var folded = false
    var prompt: Mode1InterventionPrompt? = null
        private set
    var loop: Mode1LoopPrompt? = null
        private set
    var presentation = Presentation.HIDDEN
        private set

    fun update(
        run: Mode1UserPause,
        state: Mode1UserPause.State,
        externalForeground: Boolean,
        pending: Mode1InterventionPrompt?,
        killed: Boolean,
        pendingLoop: Mode1LoopPrompt? = null,
        loopForeground: Boolean = externalForeground,
    ): Presentation {
        if (task !== run) clear()
        if (killed || state == Mode1UserPause.State.ENDED) {
            clear()
            return presentation
        }
        task = run
        val next = pending?.takeIf { externalForeground && !it.sandbox && !it.decision.isDone }
        val waitingLoop = pendingLoop?.takeIf { !it.sandbox && !it.decision.isDone }
        val nextLoop = waitingLoop?.takeIf { externalForeground && loopForeground && next == null }
        if (next !== prompt || nextLoop !== loop) folded = false
        prompt = next
        loop = nextLoop
        presentation = if (!externalForeground && (waitingLoop != null || state != Mode1UserPause.State.PAUSED_BY_USER)) {
            Presentation.HIDDEN
        } else {
            visiblePresentation()
        }
        return presentation
    }

    fun setFolded(value: Boolean): Boolean {
        if (presentation == Presentation.HIDDEN || folded == value) return false
        folded = value
        presentation = visiblePresentation()
        return true
    }

    private fun visiblePresentation(): Presentation = when {
        folded -> Presentation.FOLDED
        prompt != null -> Presentation.INTERVENTION
        loop != null -> Presentation.LOOP_PAUSE
        else -> Presentation.COMPACT
    }

    fun responseAccepted(answered: Mode1InterventionPrompt) {
        // Manual authentication remains pending after the order summary is acknowledged.
        if (prompt === answered) setFolded(true)
    }

    fun clear() {
        task = null
        prompt = null
        loop = null
        folded = false
        presentation = Presentation.HIDDEN
    }
}

internal fun mode1BannerSwipe(dx: Float, dy: Float, slop: Int): Boolean? {
    if (abs(dy) < slop || abs(dy) <= abs(dx)) return null
    return dy < 0
}
