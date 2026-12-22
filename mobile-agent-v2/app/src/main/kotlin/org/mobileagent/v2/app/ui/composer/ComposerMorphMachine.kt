package org.mobileagent.v2.app.ui.composer

import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsType

/**
 * Bottom dual-mode dock (Gemini Live–style) as a pure state machine.
 * The timeline above keeps scrolling in every state; only the 56dp dock morphs in place.
 */
enum class ComposerMode {
    /** Text field + trailing button (voice when draft empty, send otherwise). */
    TYPING,
    /** Dock already morphed into the voice bar; realtime session handshake in flight. */
    VOICE_CONNECTING,
    /** Live duplex call: [mute] (( waveform + caption )) [keypad][hang-up]. */
    VOICE_LIVE,
    /** Live call kept open while a compact text field is shown for steering / clarification taps. */
    VOICE_LIVE_KEYPAD,
}

enum class TrailingAction { VOICE, SEND }
internal enum class TypingControl { EMERGENCY_STOP, VOICE_OR_SEND }
internal enum class TypingStopAction { EMERGENCY_STOP, STOP_GENERATION }

enum class ComposerMiniBadgeKind { PLAN_FIRST, AUTONOMY_AUTO, AUTONOMY_FULL, THINKING_MODE }

data class ComposerMiniBadge(
    val kind: ComposerMiniBadgeKind,
    val label: String,
    val atmosphericStroke: Boolean = false,
    val dangerTone: Boolean = false,
)

object ComposerMiniBadgePolicy {
    fun resolve(
        planFirstEnabled: Boolean,
        autonomyBadgeLabel: String?,
        autonomyWarningTone: Boolean,
        thinkingModeLabel: String,
        isNonDefaultThinkingMode: Boolean,
        composerMode: ComposerMode,
        elderCare: Boolean,
    ): List<ComposerMiniBadge> {
        if (composerMode != ComposerMode.TYPING ||
            (!planFirstEnabled && autonomyBadgeLabel.isNullOrBlank() && !isNonDefaultThinkingMode)
        ) return emptyList()

        return buildList {
            if (planFirstEnabled) add(ComposerMiniBadge(ComposerMiniBadgeKind.PLAN_FIRST, "✓ 先出计划 ×"))
            if (!autonomyBadgeLabel.isNullOrBlank()) {
                val badge = if (autonomyWarningTone) {
                    ComposerMiniBadge(ComposerMiniBadgeKind.AUTONOMY_FULL, autonomyBadgeLabel, dangerTone = true)
                } else {
                    ComposerMiniBadge(ComposerMiniBadgeKind.AUTONOMY_AUTO, autonomyBadgeLabel, atmosphericStroke = true)
                }
                add(badge)
            }
            if (!elderCare && isNonDefaultThinkingMode) {
                add(ComposerMiniBadge(ComposerMiniBadgeKind.THINKING_MODE, "$thinkingModeLabel ×"))
            }
        }
    }
}

object SlashTriggerDetector {
    fun shouldTrigger(
        previousDraft: String,
        currentDraft: String,
        mode: ComposerMode,
        programmaticUpdate: Boolean,
    ): Boolean = !programmaticUpdate && mode == ComposerMode.TYPING && previousDraft.isEmpty() && currentDraft == "/"
}

sealed interface ComposerEvent {
    data class DraftChanged(val text: String) : ComposerEvent
    data object TapTrailing : ComposerEvent
    data object VoiceConnecting : ComposerEvent
    data object VoiceConnected : ComposerEvent
    data object VoiceEnded : ComposerEvent
    data class VoiceFailed(val reason: String) : ComposerEvent
    data object DismissVoiceError : ComposerEvent
    data object ToggleMute : ComposerEvent
    data object ToggleKeypad : ComposerEvent
    data object HangUp : ComposerEvent
    /** Global stop: collapses to typing immediately, no morph animation, mic torn down by the bus. */
    data object EmergencyStop : ComposerEvent
}

data class ComposerState(
    val mode: ComposerMode = ComposerMode.TYPING,
    val draft: String = "",
    val hasAttachment: Boolean = false,
    val muted: Boolean = false,
    val lastError: String? = null,
)

/** Side effects the Android view / controller must perform; never executed by the model itself. */
sealed interface ComposerEffect {
    data object StartVoiceSession : ComposerEffect
    data object StopVoiceSession : ComposerEffect
    data class SetMicMuted(val muted: Boolean) : ComposerEffect
    /** Text typed while idle → new task; text typed while live or while a task runs → steering note. */
    data class SubmitText(val text: String, val duringLiveCall: Boolean) : ComposerEffect
    data class Cue(val cue: MarsFeedbackCue) : ComposerEffect
    data class Morph(val toVoice: Boolean, val animate: Boolean) : ComposerEffect
}

data class ComposerTransition(val state: ComposerState, val effects: List<ComposerEffect>)

data class ComposerVisual(
    val showTextField: Boolean,
    val showVoiceBar: Boolean,
    val trailing: TrailingAction?,
    val showMute: Boolean,
    val showKeypadToggle: Boolean,
    val showHangUp: Boolean,
    val waveformActive: Boolean,
    val hint: String,
)

internal data class ComposerLayout(val elderCare: Boolean) {
    val touchDp = if (elderCare) 52 else MarsDimens.MIN_TOUCH_TARGET_DP
    val bodySp = if (elderCare) 23f else MarsType.BODY_SP
    val controlSp = if (elderCare) 20f else MarsType.CAPTION_SP
    val errorSp = if (elderCare) bodySp else MarsType.BODY_SP

    fun stackTypingActions(contentWidthDp: Float, stopGapDp: Int): Boolean =
        contentWidthDp < MIN_EDITOR_WIDTH_DP + 3 * touchDp + stopGapDp

    companion object {
        const val MIN_EDITOR_WIDTH_DP = 160
    }
}

internal data class ComposerErrorColors(val ink: Int, val fill: Int) {
    companion object {
        fun from(palette: MarsPalette) =
            ComposerErrorColors(palette.inkDanger, palette.badgeContainer(MarsSemantic.DANGER))
    }
}

object ComposerMorphMachine {
    const val MAX_DRAFT_CHARS = 2_000

    internal fun typingControls(showEmergencyStop: Boolean, showStopGeneration: Boolean = false): List<TypingControl> = buildList {
        if (showEmergencyStop || showStopGeneration) add(TypingControl.EMERGENCY_STOP)
        add(TypingControl.VOICE_OR_SEND)
    }

    internal fun typingStopAction(showEmergencyStop: Boolean, showStopGeneration: Boolean): TypingStopAction? = when {
        showEmergencyStop -> TypingStopAction.EMERGENCY_STOP
        showStopGeneration -> TypingStopAction.STOP_GENERATION
        else -> null
    }

    fun reduce(state: ComposerState, event: ComposerEvent): ComposerTransition = when (event) {
        is ComposerEvent.DraftChanged -> same(state.copy(draft = event.text.take(MAX_DRAFT_CHARS), lastError = null))

        ComposerEvent.TapTrailing -> when (state.mode) {
            ComposerMode.TYPING -> if (state.draft.isBlank() && !state.hasAttachment) {
                ComposerTransition(
                    state.copy(mode = ComposerMode.VOICE_CONNECTING, muted = false, lastError = null),
                    listOf(
                        ComposerEffect.Morph(toVoice = true, animate = true),
                        ComposerEffect.Cue(MarsFeedbackCue.MIC_OPEN),
                        ComposerEffect.StartVoiceSession,
                    ),
                )
            } else {
                submit(state, duringLiveCall = false)
            }
            ComposerMode.VOICE_LIVE_KEYPAD -> if (state.draft.isBlank() && !state.hasAttachment) same(state) else submit(state, duringLiveCall = true)
            ComposerMode.VOICE_CONNECTING, ComposerMode.VOICE_LIVE -> same(state)
        }

        ComposerEvent.VoiceConnecting -> if (state.mode == ComposerMode.TYPING) {
            ComposerTransition(
                state.copy(mode = ComposerMode.VOICE_CONNECTING, lastError = null),
                listOf(ComposerEffect.Morph(toVoice = true, animate = true)),
            )
        } else same(state)

        ComposerEvent.VoiceConnected -> if (state.mode == ComposerMode.VOICE_CONNECTING) {
            same(state.copy(mode = ComposerMode.VOICE_LIVE))
        } else same(state)

        ComposerEvent.VoiceEnded -> if (state.mode == ComposerMode.TYPING) same(state) else ComposerTransition(
            state.copy(mode = ComposerMode.TYPING, muted = false),
            listOf(ComposerEffect.Morph(toVoice = false, animate = true)),
        )

        is ComposerEvent.VoiceFailed -> if (state.mode == ComposerMode.VOICE_CONNECTING) {
            ComposerTransition(
                state.copy(
                    mode = ComposerMode.TYPING,
                    muted = false,
                    lastError = event.reason.trim().ifBlank { "暂时无法连接语音，请稍后再试。" },
                ),
                listOf(ComposerEffect.Morph(toVoice = false, animate = true)),
            )
        } else same(state)

        ComposerEvent.DismissVoiceError -> same(state.copy(lastError = null))

        ComposerEvent.ToggleMute -> if (state.mode == ComposerMode.VOICE_LIVE || state.mode == ComposerMode.VOICE_LIVE_KEYPAD) {
            val muted = !state.muted
            ComposerTransition(state.copy(muted = muted), listOf(ComposerEffect.SetMicMuted(muted)))
        } else {
            same(state)
        }

        ComposerEvent.ToggleKeypad -> when (state.mode) {
            ComposerMode.VOICE_LIVE -> same(state.copy(mode = ComposerMode.VOICE_LIVE_KEYPAD))
            ComposerMode.VOICE_LIVE_KEYPAD -> same(state.copy(mode = ComposerMode.VOICE_LIVE))
            else -> same(state)
        }

        ComposerEvent.HangUp -> if (state.mode == ComposerMode.TYPING) {
            same(state)
        } else {
            ComposerTransition(
                state.copy(mode = ComposerMode.TYPING, muted = false),
                listOf(
                    ComposerEffect.StopVoiceSession,
                    ComposerEffect.Morph(toVoice = false, animate = true),
                    ComposerEffect.Cue(MarsFeedbackCue.MIC_CLOSE),
                ),
            )
        }

        ComposerEvent.EmergencyStop -> ComposerTransition(
            state.copy(mode = ComposerMode.TYPING, muted = false, lastError = null),
            buildList {
                if (state.mode != ComposerMode.TYPING) {
                    add(ComposerEffect.StopVoiceSession)
                    add(ComposerEffect.Morph(toVoice = false, animate = false))
                }
            },
        )
    }

    fun visual(state: ComposerState): ComposerVisual = when (state.mode) {
        ComposerMode.TYPING -> ComposerVisual(
            showTextField = true,
            showVoiceBar = false,
            trailing = if (state.draft.isBlank() && !state.hasAttachment) TrailingAction.VOICE else TrailingAction.SEND,
            showMute = false,
            showKeypadToggle = false,
            showHangUp = false,
            waveformActive = false,
            hint = "发消息给 Abel",
        )
        ComposerMode.VOICE_CONNECTING -> ComposerVisual(false, true, null, true, false, true, false, "正在连接实时语音…")
        ComposerMode.VOICE_LIVE -> ComposerVisual(false, true, null, true, true, true, !state.muted, if (state.muted) "已静音" else "正在聆听")
        ComposerMode.VOICE_LIVE_KEYPAD -> ComposerVisual(
            showTextField = true,
            showVoiceBar = true,
            trailing = TrailingAction.SEND,
            showMute = true,
            showKeypadToggle = true,
            showHangUp = true,
            waveformActive = !state.muted,
            hint = "通话中补充文字（不中断语音）",
        )
    }

    private fun submit(state: ComposerState, duringLiveCall: Boolean): ComposerTransition {
        val text = state.draft.trim()
        return ComposerTransition(
            state.copy(draft = "", hasAttachment = false),
            listOf(ComposerEffect.SubmitText(text, duringLiveCall), ComposerEffect.Cue(MarsFeedbackCue.ACK_TICK)),
        )
    }

    private fun same(state: ComposerState) = ComposerTransition(state, emptyList())
}
