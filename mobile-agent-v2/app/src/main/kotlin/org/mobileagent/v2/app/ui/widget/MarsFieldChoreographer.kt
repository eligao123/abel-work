package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic

/** Visual-only state mapping for the persistent Horizon canvas. */
internal enum class MarsFieldStage(
    val centerY: Float,
    val spreadX: Float,
    val spreadY: Float,
    val opacity: Float,
    val depth: Float,
    val speed: Float,
    val parallax: Float,
    val durationMs: Float,
    val live: Boolean = false,
) {
    HOME_ORBIT(0.50f, 1.00f, 1.00f, 0.85f, 1.00f, 1.00f, 0f, 320f),
    NEW_CHAT_GATHER(0.46f, 0.68f, 0.68f, 0.64f, 0.92f, 1.30f, 0f, 360f),
    CHAT_AMBIENT(0.84f, 1.65f, 0.62f, 0.16f, 0.35f, 0.40f, 1f, 380f),
    THINKING_PULSE(0.82f, 1.25f, 0.72f, 0.24f, 0.45f, 1.45f, 0.67f, 260f, true),
    SWARM_CONSTELLATION(0.23f, 1.35f, 0.72f, 0.34f, 0.55f, 0.85f, 0.67f, 360f, true),
    MODE1_TELEMETRY(0.23f, 1.10f, 0.64f, 0.30f, 0.60f, 1.15f, 0.50f, 220f, true),
    VOICE_IMMERSIVE(0.84f, 1.18f, 1.18f, 0.92f, 1.00f, 1.00f, 0f, 280f, true),
}

/** Keeps a gather visible when SQLite finishes before the first frame. Active stages may interrupt it. */
internal class MarsFieldTransition {
    var stage = MarsFieldStage.HOME_ORBIT
        private set
    var progress = 1f
        private set
    private var elapsedMs = 0f
    private var destination = stage

    fun request(next: MarsFieldStage, animate: Boolean) {
        destination = next
        if (animate && stage == MarsFieldStage.NEW_CHAT_GATHER && progress < 1f &&
            (next == MarsFieldStage.HOME_ORBIT || next == MarsFieldStage.CHAT_AMBIENT)
        ) return
        if (stage != next || !animate) {
            stage = next
            elapsedMs = if (animate) 0f else stage.durationMs
            progress = if (animate) 0f else 1f
        }
    }

    /** Returns true when the gather completes and a queued destination can start. */
    fun advance(dtMs: Float): Boolean {
        elapsedMs = (elapsedMs + dtMs).coerceAtMost(stage.durationMs)
        progress = dampedFraction(elapsedMs / stage.durationMs)
        return progress == 1f && stage != destination
    }

    fun startDestination() = request(destination, animate = true)

    companion object {
        internal fun dampedFraction(fraction: Float): Float {
            val u = fraction.coerceIn(0f, 1f)
            if (u == 1f) return 1f
            // Normalized critically damped step, with zero initial slope and no overshoot.
            return (1f - (1f + 6f * u) * kotlin.math.exp(-6f * u)) / (1f - 7f * kotlin.math.exp(-6f))
        }
    }
}

internal data class MarsFieldDecision(
    val stage: MarsFieldStage,
    val semantic: MarsSemantic,
    val immediate: Boolean,
    val swarmNodeCount: Int,
)

/** Pure Kotlin so status precedence and semantic coloring remain JVM-testable. */
internal object MarsFieldChoreographer {
    private const val CHAT_CONTRAST = 12.0

    fun chatBubbleColor(palette: MarsPalette): Int =
        readableBlend(palette.bgCanvas, palette.bgUserBubble, palette.textPrimary)

    fun chatDecorationLimit(palette: MarsPalette): Int =
        readableBlend(palette.bgCanvas, palette.textPrimary, palette.textPrimary)

    fun chatOverlayAlpha(palette: MarsPalette, tint: Int): Float {
        var low = 0f
        var high = 0.24f
        repeat(12) {
            val candidate = (low + high) * 0.5f
            val composite = MarsColorMath.lerp(palette.bgCanvas, tint, candidate)
            if (MarsColorMath.contrastRatio(palette.textPrimary, composite) >= CHAT_CONTRAST) low = candidate
            else high = candidate
        }
        return low
    }

    /** Bound each channel so overlapping decorations still meet contrast against chat text. */
    fun limitDecoration(color: Int, limit: Int, dark: Boolean): Int {
        fun clamp(channel: Int, bound: Int): Int = if (dark) minOf(channel, bound) else maxOf(channel, bound)
        val rgb = (clamp(MarsColorMath.red(color), MarsColorMath.red(limit)) shl 16) or
            (clamp(MarsColorMath.green(color), MarsColorMath.green(limit)) shl 8) or
            clamp(MarsColorMath.blue(color), MarsColorMath.blue(limit))
        return MarsColorMath.withAlpha(rgb, MarsColorMath.alpha(color))
    }

    private fun readableBlend(canvas: Int, desired: Int, text: Int): Int {
        if (MarsColorMath.contrastRatio(text, desired) >= CHAT_CONTRAST) return desired
        var lower = 0f
        var upper = 1f
        repeat(10) {
            val mid = (lower + upper) * 0.5f
            if (MarsColorMath.contrastRatio(text, MarsColorMath.lerp(canvas, desired, mid)) >= CHAT_CONTRAST) lower = mid
            else upper = mid
        }
        return MarsColorMath.lerp(canvas, desired, lower)
    }

    fun resolve(
        pageVisible: Boolean,
        elderCare: Boolean,
        empty: Boolean,
        loadingHistory: Boolean,
        voiceActive: Boolean,
        taskActive: Boolean,
        awaitingHumanOrApproval: Boolean,
        thinking: Boolean,
        swarmNodeCount: Int = 0,
        emergencyKilled: Boolean = false,
    ): MarsFieldDecision {
        val nodes = swarmNodeCount.coerceIn(0, 4)
        if (emergencyKilled) return MarsFieldDecision(MarsFieldStage.MODE1_TELEMETRY, MarsSemantic.DANGER, true, 0)
        if (!pageVisible || elderCare) return MarsFieldDecision(MarsFieldStage.CHAT_AMBIENT, MarsSemantic.NEUTRAL, true, 0)
        if (voiceActive) return MarsFieldDecision(MarsFieldStage.VOICE_IMMERSIVE, MarsSemantic.ACCENT, false, 0)
        if (taskActive || awaitingHumanOrApproval) {
            return MarsFieldDecision(
                MarsFieldStage.MODE1_TELEMETRY,
                if (awaitingHumanOrApproval) MarsSemantic.WARNING else MarsSemantic.ACCENT,
                false,
                0,
            )
        }
        if (nodes > 0) return MarsFieldDecision(MarsFieldStage.SWARM_CONSTELLATION, MarsSemantic.ACCENT, false, nodes)
        if (thinking) return MarsFieldDecision(MarsFieldStage.THINKING_PULSE, MarsSemantic.ACCENT, false, 0)
        if (empty || loadingHistory) return MarsFieldDecision(
            if (loadingHistory) MarsFieldStage.NEW_CHAT_GATHER else MarsFieldStage.HOME_ORBIT,
            MarsSemantic.ACCENT,
            false,
            0,
        )
        return MarsFieldDecision(MarsFieldStage.CHAT_AMBIENT, MarsSemantic.NEUTRAL, false, 0)
    }
}
