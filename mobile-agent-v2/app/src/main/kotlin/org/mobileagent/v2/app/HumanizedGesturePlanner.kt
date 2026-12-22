package org.mobileagent.v2.app

import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.random.Random

/** A point along a gesture with elapsed time from its start. */
data class GesturePoint(
    val x: Float,
    val y: Float,
    val timeMillis: Long,
)

data class GesturePath(
    val points: List<GesturePoint>,
    val durationMillis: Long,
) {
    init {
        require(points.isNotEmpty()) { "gesture path must contain at least one point" }
        require(durationMillis > 0) { "gesture duration must be positive" }
    }
}

/**
 * Produces bounded, non-instantaneous paths used by the accessibility actuator.
 * The random source is injectable so JVM tests can use deterministic output.
 */
class HumanizedGesturePlanner(
    private val viewportWidthPx: Int,
    private val viewportHeightPx: Int,
    private val random: Random = Random.Default,
    private val longPressTimeoutMillis: Int = 500,
) {
    init {
        require(viewportWidthPx > 0) { "viewportWidthPx must be positive" }
        require(viewportHeightPx > 0) { "viewportHeightPx must be positive" }
        require(longPressTimeoutMillis >= 0)
    }

    fun planTap(xPx: Int, yPx: Int): GesturePath {
        val duration = random.nextInt(TAP_MIN_MILLIS, TAP_MAX_MILLIS + 1).toLong()
        val center = clamp(xPx.toFloat(), yPx.toFloat())
        val jitterX = random.nextFloat() * 2f - 1f
        val jitterY = random.nextFloat() * 2f - 1f
        val touched = clamp(center.first + jitterX, center.second + jitterY)
        return GesturePath(
            points = listOf(
                GesturePoint(touched.first, touched.second, 0L),
                GesturePoint(touched.first, touched.second, duration),
            ),
            durationMillis = duration,
        )
    }

    fun planLongPress(xPx: Int, yPx: Int): GesturePath {
        val minimum = maxOf(LONG_PRESS_MIN_MILLIS, longPressTimeoutMillis.toLong() + 35L)
        val duration = minimum + random.nextInt(0, 301)
        val center = clamp(xPx.toFloat(), yPx.toFloat())
        val jitterX = random.nextFloat() * 1.5f - 0.75f
        val jitterY = random.nextFloat() * 1.5f - 0.75f
        val touched = clamp(center.first + jitterX, center.second + jitterY)
        return GesturePath(
            points = listOf(
                GesturePoint(touched.first, touched.second, 0L),
                GesturePoint(touched.first, touched.second, duration),
            ),
            durationMillis = duration,
        )
    }

    fun planSwipe(startXPx: Int, startYPx: Int, endXPx: Int, endYPx: Int): GesturePath {
        val start = clamp(startXPx.toFloat(), startYPx.toFloat())
        val end = clamp(endXPx.toFloat(), endYPx.toFloat())
        val distance = hypot((end.first - start.first).toDouble(), (end.second - start.second).toDouble())
        val durationScale = (distance / SWIPE_DISTANCE_FOR_MAX_DURATION_PX).coerceAtMost(1.0)
        val duration = SWIPE_MIN_MILLIS + ((SWIPE_MAX_MILLIS - SWIPE_MIN_MILLIS) * durationScale).roundToLong()
        val segmentCount = segmentCount(distance)
        val dx = end.first - start.first
        val dy = end.second - start.second
        val distancePx = distance.toFloat()
        val offset = (distancePx * 0.08f).coerceAtMost(52f)
        val normalScale = if (distancePx == 0f) 0f else offset / distancePx
        val direction = if (random.nextBoolean()) 1f else -1f
        val controlX = (start.first + end.first) / 2f - dy * normalScale * direction
        val controlY = (start.second + end.second) / 2f + dx * normalScale * direction
        val points = (0..segmentCount).map { index ->
            val progress = smoothStep(index.toFloat() / segmentCount)
            val inverse = 1f - progress
            val controlWeight = 2f * inverse * progress
            val x = inverse * inverse * start.first + controlWeight * controlX + progress * progress * end.first
            val y = inverse * inverse * start.second + controlWeight * controlY + progress * progress * end.second
            val (boundedX, boundedY) = clamp(x, y)
            GesturePoint(boundedX, boundedY, duration * index / segmentCount)
        }
        return GesturePath(points, duration)
    }

    private fun segmentCount(distance: Double): Int = when {
        distance < 80.0 -> 6
        distance < 400.0 -> 8
        else -> 12
    }

    private fun smoothStep(value: Float): Float = value * value * (3f - 2f * value)

    private fun clamp(x: Float, y: Float): Pair<Float, Float> =
        x.coerceIn(0f, (viewportWidthPx - 1).toFloat()) to
            y.coerceIn(0f, (viewportHeightPx - 1).toFloat())

    companion object {
        const val TAP_MIN_MILLIS = 55
        const val TAP_MAX_MILLIS = 120
        private const val LONG_PRESS_MIN_MILLIS = 535L
        const val SWIPE_MIN_MILLIS = 350
        const val SWIPE_MAX_MILLIS = 550
        private const val SWIPE_DISTANCE_FOR_MAX_DURATION_PX = 1_600.0
    }
}
