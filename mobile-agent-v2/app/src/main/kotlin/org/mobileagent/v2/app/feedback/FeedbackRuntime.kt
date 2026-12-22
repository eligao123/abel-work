package org.mobileagent.v2.app.feedback

import android.content.Context
import org.mobileagent.v2.app.AndroidHapticFeedbackSink
import org.mobileagent.v2.app.HapticCue
import org.mobileagent.v2.app.HapticFeedbackSink
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.ops.MarsOpsAutoDiagnosticsReporter
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader
import org.mobileagent.v2.spi.feedback.FeedbackDispatchContext
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile

/** Pure feedback routing policy for cue mapping, mic-window transitions and OFF-profile suppression. */
internal object FeedbackRoutingPolicy {
    fun eventForCue(cue: MarsFeedbackCue): FeedbackEvent? = when (cue) {
        MarsFeedbackCue.MIC_OPEN -> FeedbackEvent.VOICE_MIC_OPEN
        MarsFeedbackCue.MIC_CLOSE -> FeedbackEvent.VOICE_MIC_CLOSED
        MarsFeedbackCue.ACK_TICK -> FeedbackEvent.FAST_BRAIN_DONE
        MarsFeedbackCue.MICRO_DETENT -> FeedbackEvent.VOICE_BARGE_IN
        MarsFeedbackCue.SILENT_SELF_HEAL -> null
        MarsFeedbackCue.ATTENTION_HANDOFF -> FeedbackEvent.INTERVENTION_REQUIRED
        MarsFeedbackCue.TASK_COMPLETE -> FeedbackEvent.FAST_BRAIN_DONE
        MarsFeedbackCue.HARD_STOP -> FeedbackEvent.EMERGENCY_STOP
    }

    fun cueWindow(
        voiceAudioActive: Boolean,
        emergencyKilled: Boolean,
        systemMutedOrDnd: Boolean = false,
    ): MicCaptureWindow = when {
        emergencyKilled || systemMutedOrDnd -> MicCaptureWindow.CLOSED
        voiceAudioActive -> MicCaptureWindow.DUPLEX_ACTIVE
        else -> MicCaptureWindow.CLOSED
    }

    fun blockedByProfile(profile: FeedbackProfile, cue: MarsFeedbackCue): Boolean =
        profile == FeedbackProfile.OFF && cue != MarsFeedbackCue.HARD_STOP

    fun eventContext(voiceAudioActive: Boolean, systemMutedOrDnd: Boolean = false): FeedbackDispatchContext =
        FeedbackDispatchContext(isVoiceAudioActive = voiceAudioActive, isSystemMutedOrDnd = systemMutedOrDnd)
}

internal class FeedbackRuntime(
    private val appContext: Context,
    private val voiceAudioActive: () -> Boolean,
    private val emergencyKilled: () -> Boolean,
    private val loadConfig: () -> MarsOpsAutoDiagnosticsReporter.ConfigSnapshot,
    private val upload: (String, String, String) -> MarsOpsDiagnosticsUploader.Result,
    private val dispatch: (() -> Unit) -> Unit,
) {
    val autoDiagnosticsReporter: MarsOpsAutoDiagnosticsReporter by lazy {
        MarsOpsAutoDiagnosticsReporter(
            loadConfig = loadConfig,
            upload = upload,
            dispatch = dispatch,
        )
    }

    val feedbackEngine: AndroidMarsFeedbackEngine by lazy {
        AndroidMarsFeedbackEngine(appContext) { voiceAudioActive() }
    }

    private val legacyHaptics by lazy { AndroidHapticFeedbackSink(appContext) }

    val haptics: HapticFeedbackSink = HapticFeedbackSink { cue ->
        when (cue) {
            HapticCue.EMERGENCY_STOP -> Unit // The bus emits this for every physical or UI stop.
            HapticCue.L2_AWAITING_APPROVAL -> emitFeedback(FeedbackEvent.INTERVENTION_REQUIRED)
            else -> if (feedbackEngine.currentProfile() != FeedbackProfile.OFF) legacyHaptics.emit(cue)
        }
    }

    fun emitFeedback(event: FeedbackEvent) {
        feedbackEngine.emit(event, FeedbackRoutingPolicy.eventContext(voiceAudioActive()))
    }

    fun emitFeedbackCue(cue: MarsFeedbackCue) {
        if (FeedbackRoutingPolicy.blockedByProfile(feedbackEngine.currentProfile(), cue)) return
        val window = FeedbackRoutingPolicy.cueWindow(
            voiceAudioActive = voiceAudioActive(),
            emergencyKilled = emergencyKilled(),
        )
        feedbackEngine.emitCue(cue, window)
    }

    fun emitFirstHopFeedback(plan: FirstHopPlan) {
        if (emergencyKilled()) return
        when (plan) {
            is FirstHopPlan.CompletedZeroToken -> emitFeedback(FeedbackEvent.FAST_BRAIN_DONE)
            is FirstHopPlan.ProceedToSlowBrain -> Unit
            is FirstHopPlan.BlockedHardStop -> if (plan.requiresL2Approval) {
                emitFeedback(FeedbackEvent.L2_BLOCKED)
            } else {
                haptics.emit(HapticCue.GATE1_BLOCKED)
            }
        }
    }
}
