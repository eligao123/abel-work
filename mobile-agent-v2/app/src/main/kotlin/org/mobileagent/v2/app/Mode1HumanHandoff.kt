package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import java.util.Locale

/** Stops a segment on the blocked capture and gives control to the user before another segment starts. */
internal class Mode1HumanHandoff(
    private val pause: Mode1UserPause,
    private val gate1: Gate1TaintScanner,
    private val locale: Locale = Locale.CHINA,
    private val tone: ControlTone = ControlTone.WARM,
) {
    data class Blocker(val type: HumanHandoffBlockerDetector.Type, val packageName: String, val epoch: Long)

    private var pending: Blocker? = null
    private var count = 0

    fun inspect(capture: Mode1Capture, epoch: Long, canSuspend: () -> Boolean = { true }) {
        val blocker = detect(capture, epoch) ?: return
        if (!canSuspend()) return
        gate1.scan(capture.surface, capture.rawTextBytes).let { decision ->
            decision.terminalReason?.let { throw Mode1TaskOrchestrator.Halt(it.name, decision.blockDetail) }
        }
        pending = blocker
        throw Mode1TaskOrchestrator.Halt(REQUIRED, blocker.type.reasonCode)
    }

    fun blockerFor(
        outcome: TaskRunResult,
        captureInterruptedWindow: (String) -> Mode1Capture?,
    ): Blocker? {
        val captured = pending.also { pending = null }
        if (outcome.completed || outcome.securityBlocked) return null
        return when (outcome.haltedReason?.substringBefore(" ·")) {
            REQUIRED -> captured
            Mode1UserPause.PAUSED -> {
                val request = pause.snapshot
                val pkg = request.interruptedPackage ?: return null
                val capture = captureInterruptedWindow(pkg) ?: return null
                if (capture.surface.packageName != pkg) return null
                val blocker = detect(capture, request.epoch) ?: return null
                blocker.takeIf {
                    it.type == HumanHandoffBlockerDetector.Type.SYSTEM_PERMISSION &&
                        gate1.scan(capture.surface, capture.rawTextBytes).terminalReason == null
                }
            }
            else -> null
        }
    }

    fun pauseFor(blocker: Blocker, taskActive: () -> Boolean): Start {
        if (!taskActive() || pause.snapshot.epoch != blocker.epoch || pause.snapshot.state == Mode1UserPause.State.ENDED) {
            return Start.Unavailable
        }
        if (count >= MAX_HANDOFFS) return Start.LimitReached
        val message = blocker.type.message(locale, tone)
        val epoch = pause.pauseForHumanHandoff(message, blocker.packageName, blocker.epoch, blocker.type)
            ?: return Start.Unavailable
        count++
        return Start.Paused(message, epoch)
    }

    fun announce(
        handoff: Start.Paused,
        taskActive: () -> Boolean,
        voiceEnabled: () -> Boolean,
        feedback: (FeedbackEvent) -> Unit,
        speak: (String, () -> Boolean) -> Unit,
    ) {
        val isWaiting = {
            taskActive() && pause.snapshot.let {
                it.epoch == handoff.epoch && it.state == Mode1UserPause.State.PAUSED_BY_USER
            }
        }
        if (isWaiting()) feedback(FeedbackEvent.INTERVENTION_REQUIRED)
        val canSpeak = { isWaiting() && voiceEnabled() }
        if (canSpeak()) speak(handoff.message, canSpeak)
    }

    private fun detect(capture: Mode1Capture, epoch: Long): Blocker? =
        HumanHandoffBlockerDetector.detect(capture.surface)?.let { Blocker(it, capture.surface.packageName, epoch) }

    sealed interface Start {
        data class Paused(val message: String, val epoch: Long) : Start
        data object LimitReached : Start
        data object Unavailable : Start
    }

    companion object {
        const val REQUIRED = "HUMAN_HANDOFF_REQUIRED"
        const val LIMIT = "HUMAN_HANDOFF_LIMIT"
        private const val MAX_HANDOFFS = 3
    }
}
