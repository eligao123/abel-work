package org.mobileagent.v2.app.managed

import java.text.Normalizer

/** Anti-screen-fighting states. AI may only act in READY_FOR_AI. */
enum class HumanTakeoverState {
    READY_FOR_AI,
    YIELDED_USER_ACTIVE,
    YIELDED_PHONE_CALL,
    YIELDED_SECURE_WINDOW,
    PAUSED_ESTOP,
    ;

    val yielded: Boolean get() = this != READY_FOR_AI
}

/**
 * Pure-Kotlin human-takeover state machine. It never touches a screen: callers feed
 * deterministic signals (user touch, phone call, secure/payment window, emergency stop)
 * and the guard decides whether the AI may act.
 *
 * Priority (fail-closed): emergency stop > phone call > secure window > recent user touch.
 * A touch yields the AI for [idleGraceMs] (default 15s). After the grace period the guard
 * returns to READY_FOR_AI; an explicit user handover phrase ("交给你办") resumes immediately
 * from a touch yield, but never bypasses a call, secure window, or emergency stop.
 */
class HumanTakeoverGuard(
    private val idleGraceMs: Long = DEFAULT_IDLE_GRACE_MS,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        require(idleGraceMs >= 0L) { "idleGraceMs must be non-negative" }
    }

    private var lastUserTouchAtMs: Long? = null
    private var inPhoneCall: Boolean = false
    private var inSecureWindow: Boolean = false
    private var estopPaused: Boolean = false

    @Volatile
    var state: HumanTakeoverState = HumanTakeoverState.READY_FOR_AI
        private set

    val isReadyForAi: Boolean get() = state == HumanTakeoverState.READY_FOR_AI

    @Synchronized
    fun onUserTouch(atMs: Long = nowMs()): HumanTakeoverState {
        lastUserTouchAtMs = atMs
        return recompute(atMs)
    }

    @Synchronized
    fun onPhoneCallChanged(active: Boolean, atMs: Long = nowMs()): HumanTakeoverState {
        inPhoneCall = active
        return recompute(atMs)
    }

    @Synchronized
    fun onSecureWindowChanged(secure: Boolean, atMs: Long = nowMs()): HumanTakeoverState {
        inSecureWindow = secure
        return recompute(atMs)
    }

    @Synchronized
    fun onExplicitHandover(
        phrase: String? = EXPLICIT_HANDOVER_PHRASE,
        atMs: Long = nowMs(),
    ): HumanTakeoverState {
        if (isExplicitHandoverPhrase(phrase)) {
            // Explicit handover cancels the touch-yield only; phone calls, secure windows
            // and emergency stop stay fail-closed.
            lastUserTouchAtMs = null
        }
        return recompute(atMs)
    }

    @Synchronized
    fun onEmergencyStop(): HumanTakeoverState {
        estopPaused = true
        state = HumanTakeoverState.PAUSED_ESTOP
        return state
    }

    @Synchronized
    fun onEmergencyReset(atMs: Long = nowMs()): HumanTakeoverState {
        estopPaused = false
        lastUserTouchAtMs = null
        return recompute(atMs)
    }

    @Synchronized
    fun tick(atMs: Long = nowMs()): HumanTakeoverState = recompute(atMs)

    fun canAiAct(atMs: Long = nowMs()): Boolean = tick(atMs) == HumanTakeoverState.READY_FOR_AI

    @Synchronized
    fun remainingGraceMs(atMs: Long = nowMs()): Long {
        val touchedAt = lastUserTouchAtMs ?: return 0L
        if (idleGraceMs <= 0L) return 0L
        return (touchedAt + idleGraceMs - atMs).coerceAtLeast(0L)
    }

    private fun recompute(atMs: Long): HumanTakeoverState {
        val next = when {
            estopPaused -> HumanTakeoverState.PAUSED_ESTOP
            inPhoneCall -> HumanTakeoverState.YIELDED_PHONE_CALL
            inSecureWindow -> HumanTakeoverState.YIELDED_SECURE_WINDOW
            touchedWithinGrace(atMs) -> HumanTakeoverState.YIELDED_USER_ACTIVE
            else -> HumanTakeoverState.READY_FOR_AI
        }
        state = next
        return next
    }

    private fun touchedWithinGrace(atMs: Long): Boolean {
        val touchedAt = lastUserTouchAtMs ?: return false
        if (idleGraceMs <= 0L) return false
        val elapsed = atMs - touchedAt
        // A backwards clock jump is treated as still active (fail-closed).
        return elapsed < idleGraceMs
    }

    companion object {
        const val DEFAULT_IDLE_GRACE_MS: Long = 15_000L
        const val EXPLICIT_HANDOVER_PHRASE: String = "交给你办"

        fun isExplicitHandoverPhrase(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            val cleaned = Normalizer.normalize(text, Normalizer.Form.NFKC)
                .trim()
                .trim('。', '.', '！', '!', '，', ',', '～', '~', ' ')
            return cleaned.isNotEmpty() && cleaned.contains(EXPLICIT_HANDOVER_PHRASE)
        }
    }
}