package org.mobileagent.v2.app

import org.mobileagent.v2.app.fastbrain.FastBrainRouteOutcome

/** Outcome classification for the slow-brain handoff foreground and safety launch guard. */
enum class SlowBrainLaunchDecisionKind {
    ALLOW,
    CANCEL_EMERGENCY_STOP,
    CANCEL_LEFT_FOREGROUND,
    CANCEL_OVERLAY_NOT_PROMOTED,
    CANCEL_ACCESSIBILITY_DISCONNECTED,
}

/** Pure-Kotlin input snapshot evaluated immediately before launching `Mode1TaskOrchestrator`. */
data class SlowBrainLaunchCheckInput(
    val emergencyStopped: Boolean,
    val isActivityForeground: Boolean,
    val isFastBrainHandoff: Boolean,
    val preLaunchedPackage: String?,
    val servicePromoted: Boolean = true,
    val serviceFailureReason: String? = null,
    val accessibilityConnected: Boolean = true,
)

/** Deterministic decision produced by [SlowBrainLaunchGuard]. */
data class SlowBrainLaunchDecision(
    val allowed: Boolean,
    val kind: SlowBrainLaunchDecisionKind,
    val failureMessage: String? = null,
    val backgroundHandoffExempted: Boolean = false,
)

/**
 * Pure-Kotlin launch guard enforcing:
 * 1. `EmergencyStopBus` always holds highest priority (never bypassed by any handoff).
 * 2. Initial task submission requires `MainActivity` to be in the foreground BEFORE first-hop runs.
 * 3. After FastBrain first-hop completes a valid `HANDOFF_TO_SLOW_BRAIN` with a non-blank
 *    `preLaunchedPackage` (which legitimately moves the target app to foreground and pauses
 *    `MainActivity`), slow-brain takeover is allowed to proceed while `MainActivity` is in the
 *    background.
 * 4. All non-handoff launches (`preLaunchedPackage == null` or not `HANDOFF_TO_SLOW_BRAIN`)
 *    preserve strict foreground anti-sneak cancellation.
 */
object SlowBrainLaunchGuard {
    const val REASON_EMERGENCY_STOP = "HALTED_USER_KILL"
    const val REASON_EMERGENCY_STOP_START = "HALTED_USER_KILL · 请先重置急停"
    const val REASON_LEFT_FOREGROUND = "任务启动已取消 · 界面已离开前台"
    const val REASON_ACCESSIBILITY_DISCONNECTED = "无障碍服务已断开"

    /** Strict foreground and emergency-stop check enforced BEFORE FastBrain first-hop runs. */
    fun evaluateInitialDispatch(
        emergencyStopped: Boolean,
        isActivityForeground: Boolean,
    ): SlowBrainLaunchDecision = when {
        emergencyStopped -> SlowBrainLaunchDecision(
            allowed = false,
            kind = SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP,
            failureMessage = REASON_EMERGENCY_STOP_START,
        )
        !isActivityForeground -> SlowBrainLaunchDecision(
            allowed = false,
            kind = SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND,
            failureMessage = REASON_LEFT_FOREGROUND,
        )
        else -> SlowBrainLaunchDecision(
            allowed = true,
            kind = SlowBrainLaunchDecisionKind.ALLOW,
        )
    }

    /** Convenience overload accepting [FastBrainRouteOutcome] directly. */
    fun evaluate(
        routeOutcome: FastBrainRouteOutcome,
        emergencyStopped: Boolean,
        isActivityForeground: Boolean,
        preLaunchedPackage: String?,
        servicePromoted: Boolean = true,
        serviceFailureReason: String? = null,
        accessibilityConnected: Boolean = true,
    ): SlowBrainLaunchDecision = evaluate(
        SlowBrainLaunchCheckInput(
            emergencyStopped = emergencyStopped,
            isActivityForeground = isActivityForeground,
            isFastBrainHandoff = routeOutcome == FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN,
            preLaunchedPackage = preLaunchedPackage,
            servicePromoted = servicePromoted,
            serviceFailureReason = serviceFailureReason,
            accessibilityConnected = accessibilityConnected,
        ),
    )

    /** Evaluates whether slow-brain execution may start for the given launch context. */
    fun evaluate(input: SlowBrainLaunchCheckInput): SlowBrainLaunchDecision {
        if (input.emergencyStopped) {
            return SlowBrainLaunchDecision(
                allowed = false,
                kind = SlowBrainLaunchDecisionKind.CANCEL_EMERGENCY_STOP,
                failureMessage = REASON_EMERGENCY_STOP,
            )
        }
        val validFastBrainPreLaunch = input.isFastBrainHandoff && !input.preLaunchedPackage.isNullOrBlank()
        if (!input.isActivityForeground && !validFastBrainPreLaunch) {
            return SlowBrainLaunchDecision(
                allowed = false,
                kind = SlowBrainLaunchDecisionKind.CANCEL_LEFT_FOREGROUND,
                failureMessage = REASON_LEFT_FOREGROUND,
            )
        }
        if (!input.servicePromoted) {
            val detail = input.serviceFailureReason?.takeIf { it.isNotBlank() } ?: "UNAVAILABLE"
            return SlowBrainLaunchDecision(
                allowed = false,
                kind = SlowBrainLaunchDecisionKind.CANCEL_OVERLAY_NOT_PROMOTED,
                failureMessage = "前台急停服务启动失败 · $detail",
            )
        }
        if (!input.accessibilityConnected) {
            return SlowBrainLaunchDecision(
                allowed = false,
                kind = SlowBrainLaunchDecisionKind.CANCEL_ACCESSIBILITY_DISCONNECTED,
                failureMessage = REASON_ACCESSIBILITY_DISCONNECTED,
            )
        }
        return SlowBrainLaunchDecision(
            allowed = true,
            kind = SlowBrainLaunchDecisionKind.ALLOW,
            backgroundHandoffExempted = !input.isActivityForeground && validFastBrainPreLaunch,
        )
    }
}
