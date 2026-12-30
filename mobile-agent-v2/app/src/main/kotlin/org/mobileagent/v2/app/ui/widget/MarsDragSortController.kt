package org.mobileagent.v2.app.ui.widget

import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.motion.MarsSpringAnimator
import kotlin.math.roundToInt

/** Pure-JVM geometry math for dnd-kit–style vertical drag sorting. */
object DragSortGeometry {
    fun resolveTargetIndex(
        fromIndex: Int,
        dyPx: Float,
        itemStridePx: Float,
        itemCount: Int,
    ): Int {
        if (itemCount <= 1 || itemStridePx <= 0f) return fromIndex.coerceIn(0, (itemCount - 1).coerceAtLeast(0))
        val slotDelta = (dyPx / itemStridePx).roundToInt()
        return (fromIndex + slotDelta).coerceIn(0, itemCount - 1)
    }

    fun <T> reorder(items: List<T>, fromIndex: Int, toIndex: Int): List<T> {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return items
        val mutable = items.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return mutable
    }
}

/**
 * Native dnd-kit equivalent for LinearLayout lists (zero RecyclerView dependency).
 * Long-press or touch on a child's drag handle lifts it (scale 1.03x + elevation + haptic),
 * proactively displaces siblings before drop with springs, and commits the reordered index on release.
 */
object MarsDragSortController {
    fun attach(
        container: LinearLayout,
        handleForChild: (View) -> View = { it },
        onReordered: (fromIndex: Int, toIndex: Int) -> Unit,
    ) {
        for (i in 0 until container.childCount) {
            val child = container.getChildAt(i)
            val handle = handleForChild(child)
            attachChild(container, child, handle, onReordered)
        }
    }

    private fun attachChild(
        container: LinearLayout,
        child: View,
        handle: View,
        onReordered: (fromIndex: Int, toIndex: Int) -> Unit,
    ) {
        val density = container.resources.displayMetrics.density
        var startY = 0f
        var originIndex = -1
        var currentTarget = -1
        var stridePx = 0f
        var dragging = false

        handle.setOnLongClickListener {
            val idx = container.indexOfChild(child)
            if (idx < 0 || container.childCount < 2) return@setOnLongClickListener false
            dragging = true
            originIndex = idx
            currentTarget = idx
            val lp = child.layoutParams as? LinearLayout.LayoutParams
            val gap = (lp?.topMargin ?: 0) + (lp?.bottomMargin ?: 0)
            stridePx = (child.height + gap).toFloat().coerceAtLeast(1f)
            container.parent?.requestDisallowInterceptTouchEvent(true)
            val degraded = MarsPerformanceMode.isDegraded(container.context)
            if (!degraded) {
                child.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                MarsSpringAnimator(child, View.SCALE_X).animateTo(1.03f, degraded = false)
                MarsSpringAnimator(child, View.SCALE_Y).animateTo(1.03f, degraded = false)
                child.elevation = 8f * density
            }
            true
        }

        handle.setOnTouchListener { _, event ->
            val degraded = MarsPerformanceMode.isDegraded(container.context)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging) return@setOnTouchListener false
                    val dy = event.rawY - startY
                    child.translationY = dy
                    val nextTarget = DragSortGeometry.resolveTargetIndex(
                        originIndex, dy, stridePx, container.childCount,
                    )
                    if (nextTarget != currentTarget) {
                        currentTarget = nextTarget
                        if (!degraded) child.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        for (i in 0 until container.childCount) {
                            val sibling = container.getChildAt(i)
                            if (sibling === child) continue
                            val shift = when {
                                originIndex < currentTarget && i in (originIndex + 1)..currentTarget -> -stridePx
                                originIndex > currentTarget && i in currentTarget until originIndex -> stridePx
                                else -> 0f
                            }
                            MarsSpringAnimator(sibling, View.TRANSLATION_Y).animateTo(shift, degraded)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (!dragging) return@setOnTouchListener false
                    dragging = false
                    container.parent?.requestDisallowInterceptTouchEvent(false)
                    child.elevation = 0f
                    MarsSpringAnimator(child, View.SCALE_X).animateTo(1f, degraded)
                    MarsSpringAnimator(child, View.SCALE_Y).animateTo(1f, degraded)
                    for (i in 0 until container.childCount) {
                        container.getChildAt(i).translationY = 0f
                    }
                    val from = originIndex
                    val to = currentTarget
                    if (event.actionMasked == MotionEvent.ACTION_UP && from >= 0 && to >= 0 && from != to) {
                        container.removeView(child)
                        container.addView(child, to.coerceIn(0, container.childCount))
                        onReordered(from, to)
                    }
                    originIndex = -1
                    currentTarget = -1
                    true
                }
                else -> false
            }
        }
    }
}
