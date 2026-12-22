package org.mobileagent.v2.app.ui.widget

/** Android-free geometry used to keep task gestures clear of floating controls. */
internal object OverlayCollisionPolicy {
    data class Rect(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        init { require(right >= left && bottom >= top) }
        fun expanded(margin: Float) = Rect(left - margin, top - margin, right + margin, bottom + margin)
        fun intersects(other: Rect) = left < other.right && right > other.left && top < other.bottom && bottom > other.top
        fun contains(x: Float, y: Float) = x >= left && x <= right && y >= top && y <= bottom
    }

    enum class Action { KEEP, MOVE_TO_OPPOSITE_CORNER, HIDE_DURING_GESTURE }

    fun decide(target: Rect, overlay: Rect, safeMargin: Float, longPath: Boolean = false): Action {
        if (!target.expanded(safeMargin).intersects(overlay)) return Action.KEEP
        return if (longPath) Action.HIDE_DURING_GESTURE else Action.MOVE_TO_OPPOSITE_CORNER
    }

    fun pathRequiresHide(startX: Float, startY: Float, endX: Float, endY: Float, overlay: Rect, safeMargin: Float): Boolean {
        val expanded = overlay.expanded(safeMargin)
        val steps = kotlin.math.ceil(maxOf(kotlin.math.abs(endX - startX), kotlin.math.abs(endY - startY)) / 8f).toInt().coerceAtLeast(1)
        for (step in 0..steps) {
            val f = step.toFloat() / steps
            if (expanded.contains(startX + (endX - startX) * f, startY + (endY - startY) * f)) return true
        }
        return false
    }
}
