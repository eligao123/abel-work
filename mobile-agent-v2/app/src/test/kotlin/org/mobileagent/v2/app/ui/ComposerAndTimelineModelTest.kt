package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.ui.composer.ComposerEffect
import org.mobileagent.v2.app.ui.composer.ComposerErrorColors
import org.mobileagent.v2.app.ui.composer.ComposerEvent
import org.mobileagent.v2.app.ui.composer.ComposerLayout
import org.mobileagent.v2.app.ui.composer.ComposerMode
import org.mobileagent.v2.app.ui.composer.ComposerMorphMachine
import org.mobileagent.v2.app.ui.composer.ComposerState
import org.mobileagent.v2.app.ui.composer.TrailingAction
import org.mobileagent.v2.app.ui.composer.WaveformEnvelope
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.timeline.EngineStatus
import org.mobileagent.v2.app.ui.timeline.MarsStatusCapsule
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.PriceOffer
import org.mobileagent.v2.app.ui.timeline.PriceRow
import org.mobileagent.v2.app.ui.timeline.PriceTableFormatter
import org.mobileagent.v2.app.ui.timeline.PriceTableInput
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind

class ComposerAndTimelineModelTest {

    @Test
    fun composerMorphsInPlaceSupportsLiveHybridKeypadAndCollapsesImmediatelyOnEmergencyStop() {
        var state = ComposerState()
        assertEquals(TrailingAction.VOICE, ComposerMorphMachine.visual(state).trailing)

        // Typing text flips trailing icon to SEND; tapping submits without morphing into voice.
        state = ComposerMorphMachine.reduce(state, ComposerEvent.DraftChanged("  比一下美团咖啡券后价  ")).state
        assertEquals(TrailingAction.SEND, ComposerMorphMachine.visual(state).trailing)
        val submitTurn = ComposerMorphMachine.reduce(state, ComposerEvent.TapTrailing)
        state = submitTurn.state
        assertEquals("", state.draft)
        assertEquals(ComposerMode.TYPING, state.mode)
        assertTrue(submitTurn.effects.contains(ComposerEffect.SubmitText("比一下美团咖啡券后价", duringLiveCall = false)))
        assertTrue(submitTurn.effects.contains(ComposerEffect.Cue(MarsFeedbackCue.ACK_TICK)))

        // Tapping trailing when empty morphs to voice dock and emits MIC_OPEN.
        val openVoice = ComposerMorphMachine.reduce(state, ComposerEvent.TapTrailing)
        state = openVoice.state
        assertEquals(ComposerMode.VOICE_CONNECTING, state.mode)
        assertTrue(openVoice.effects.contains(ComposerEffect.Morph(toVoice = true, animate = true)))
        assertTrue(openVoice.effects.contains(ComposerEffect.Cue(MarsFeedbackCue.MIC_OPEN)))
        assertTrue(openVoice.effects.contains(ComposerEffect.StartVoiceSession))

        state = ComposerMorphMachine.reduce(state, ComposerEvent.VoiceConnected).state
        assertEquals(ComposerMode.VOICE_LIVE, state.mode)
        assertTrue(ComposerMorphMachine.visual(state).waveformActive)

        // Hybrid keypad during live call keeps voice session alive while sending inline steering text.
        state = ComposerMorphMachine.reduce(state, ComposerEvent.ToggleKeypad).state
        assertEquals(ComposerMode.VOICE_LIVE_KEYPAD, state.mode)
        assertTrue(ComposerMorphMachine.visual(state).showVoiceBar)
        assertTrue(ComposerMorphMachine.visual(state).showTextField)

        state = ComposerMorphMachine.reduce(state, ComposerEvent.DraftChanged("只要自营现货")).state
        val hybridSend = ComposerMorphMachine.reduce(state, ComposerEvent.TapTrailing)
        state = hybridSend.state
        assertEquals(ComposerMode.VOICE_LIVE_KEYPAD, state.mode)
        assertTrue(hybridSend.effects.contains(ComposerEffect.SubmitText("只要自营现货", duringLiveCall = true)))
        assertFalse(hybridSend.effects.contains(ComposerEffect.StopVoiceSession))

        // Emergency stop collapses to typing with animate=false and tears down voice session.
        val estop = ComposerMorphMachine.reduce(state, ComposerEvent.EmergencyStop)
        assertEquals(ComposerMode.TYPING, estop.state.mode)
        assertTrue(estop.effects.contains(ComposerEffect.StopVoiceSession))
        assertTrue(estop.effects.contains(ComposerEffect.Morph(toVoice = false, animate = false)))
    }

    @Test
    fun failedVoiceAttemptShowsAReasonAndClearsOnTypingRetryDismissOrEmergencyStop() {
        val connection = ComposerMorphMachine.reduce(ComposerState(), ComposerEvent.TapTrailing).state
        val reason = "未授予麦克风权限。"
        val failure = ComposerMorphMachine.reduce(connection, ComposerEvent.VoiceFailed(reason))
        assertEquals(ComposerMode.TYPING, failure.state.mode)
        assertEquals(reason, failure.state.lastError)
        assertEquals(TrailingAction.VOICE, ComposerMorphMachine.visual(failure.state).trailing)
        assertTrue(failure.effects.contains(ComposerEffect.Morph(toVoice = false, animate = true)))
        val fallback = ComposerMorphMachine.reduce(connection, ComposerEvent.VoiceFailed("  "))
        assertEquals("暂时无法连接语音，请稍后再试。", fallback.state.lastError)

        val typing = ComposerMorphMachine.reduce(failure.state, ComposerEvent.DraftChanged("改用文字"))
        assertEquals("改用文字", typing.state.draft)
        assertNull(typing.state.lastError)
        val retry = ComposerMorphMachine.reduce(failure.state, ComposerEvent.TapTrailing)
        assertEquals(ComposerMode.VOICE_CONNECTING, retry.state.mode)
        assertNull(retry.state.lastError)
        assertTrue(retry.effects.contains(ComposerEffect.StartVoiceSession))
        assertNull(ComposerMorphMachine.reduce(failure.state, ComposerEvent.VoiceConnecting).state.lastError)

        for (event in listOf(ComposerEvent.DismissVoiceError, ComposerEvent.EmergencyStop)) {
            val cleared = ComposerMorphMachine.reduce(failure.state, event)
            assertEquals(ComposerMode.TYPING, cleared.state.mode)
            assertNull(cleared.state.lastError)
        }
    }

    @Test
    fun lateConnectionResultsDoNotChangeTypingAfterHangupOrInterruptALiveCall() {
        val connecting = ComposerMorphMachine.reduce(ComposerState(), ComposerEvent.TapTrailing).state
        val ended = ComposerMorphMachine.reduce(connecting, ComposerEvent.HangUp).state
        assertEquals(ComposerMode.TYPING, ended.mode)

        val lateFailure = ComposerEvent.VoiceFailed("迟到的连接失败")
        for (event in listOf(lateFailure, ComposerEvent.VoiceConnected)) {
            val ignored = ComposerMorphMachine.reduce(ended, event)
            assertEquals(ended, ignored.state)
            assertTrue(ignored.effects.isEmpty())
        }

        val live = ComposerMorphMachine.reduce(connecting, ComposerEvent.VoiceConnected).state
        val keypad = ComposerMorphMachine.reduce(live, ComposerEvent.ToggleKeypad).state
        for (current in listOf(live, keypad)) {
            val ignored = ComposerMorphMachine.reduce(current, lateFailure)
            assertEquals(current, ignored.state)
            assertTrue(ignored.effects.isEmpty())
        }
    }

    @Test
    fun composerUsesAccessibleTouchSizesAndStacksActionsBeforeSqueezingTheEditor() {
        val standard = ComposerLayout(elderCare = false)
        val care = ComposerLayout(elderCare = true)
        assertTrue(standard.touchDp >= 48)
        assertTrue(care.touchDp >= 52)
        assertTrue(care.bodySp >= 23f)
        assertTrue(care.controlSp >= 20f)
        assertTrue(care.errorSp >= 23f)

        // 320dp after the screen gutters and composer padding.
        assertTrue(standard.stackTypingActions(contentWidthDp = 284f, stopGapDp = 8))
        assertTrue(care.stackTypingActions(contentWidthDp = 284f, stopGapDp = 8))
        assertFalse(standard.stackTypingActions(contentWidthDp = 312f, stopGapDp = 8))
        assertTrue(care.stackTypingActions(contentWidthDp = 312f, stopGapDp = 8))
        assertFalse(care.stackTypingActions(contentWidthDp = 324f, stopGapDp = 8))
    }

    @Test
    fun voiceErrorMessageAndDismissControlMeetContrastAcrossAllThemes() {
        val palettes = listOf(
            MarsThemeTokens.EYE_CARE_LIGHT,
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
        )
        for (palette in palettes) {
            val colors = ComposerErrorColors.from(palette)
            assertEquals(palette.inkDanger, colors.ink)
            assertEquals(palette.badgeContainer(MarsSemantic.DANGER), colors.fill)
            assertTrue(MarsColorMath.contrastRatio(colors.ink, colors.fill) >= 4.5)
        }
    }

    @Test
    fun waveformEnvelopeHandlesSpeechPeaksNonFiniteInputsAndSettlesToZeroFrames() {
        val env = WaveformEnvelope(barCount = 21)
        assertTrue(env.isSettled(active = false))

        env.pushPcmRms(8_000.0)
        val activeBars = env.step(dtMs = 32f, active = true)
        assertEquals(21, activeBars.size)
        // Center bar rises higher than outer edge bars due to spatial taper.
        assertTrue(activeBars[10] > activeBars[0])

        env.push(Float.NaN)
        repeat(40) { env.step(dtMs = 32f, active = false) }
        assertTrue(env.isSettled(active = false))
    }

    @Test
    fun priceTableHighlightsLowestLandedOfferComputesSpreadAndFlagsGate1BlockedSources() {
        val vm = PriceTableFormatter.format(
            PriceTableInput(
                channels = listOf("京东自营", "拼多多百亿补贴", "天猫官旗"),
                rows = listOf(
                    PriceRow(
                        model = "S24 12+256G",
                        offers = listOf(
                            PriceOffer("京东自营", 449_900),
                            PriceOffer("拼多多百亿补贴", 398_800),
                            PriceOffer("天猫官旗", 459_900),
                        ),
                    ),
                    PriceRow(
                        model = "S24+ 12+512G",
                        offers = listOf(
                            PriceOffer("京东自营", 589_900),
                            PriceOffer("拼多多百亿补贴", null),
                            PriceOffer("天猫官旗", 579_900),
                        ),
                    ),
                ),
                sourceCount = 7,
                gate1BlockedSources = 2,
            ),
        )

        assertEquals(listOf("型号", "京东自营", "拼多多百亿补贴", "天猫官旗", "到手差价"), vm.header)
        val r0 = vm.rows[0]
        assertFalse(r0.zebra)
        assertEquals("¥3,988.00", r0.cells[1].text)
        assertTrue(r0.cells[1].isLowestInRow)
        assertTrue(r0.cells[1].isGlobalLowest)
        assertEquals("¥611.00", r0.spreadText)

        val r1 = vm.rows[1]
        assertTrue(r1.zebra)
        assertTrue(r1.cells[1].missing)
        assertEquals("—", r1.cells[1].text)
        assertTrue(r1.cells[2].isLowestInRow)
        assertEquals("¥100.00", r1.spreadText)

        assertTrue(vm.footerWarning)
        assertEquals("来源 7 个 · 已跳过 2 个不安全来源", vm.footer)
    }

    @Test
    fun timelineCardSpecsMapSemanticsTailCornersAndStatusCapsuleAccurately() {
        val userBubble = MarsTimelineCardSpec.forBubble(fromUser = true)
        val agentBubble = MarsTimelineCardSpec.forBubble(fromUser = false)
        assertEquals(MarsShape.BUBBLE_TAIL_RADIUS_DP, userBubble.corners.bottomEnd)
        assertEquals(MarsShape.BUBBLE_TAIL_RADIUS_DP, agentBubble.corners.bottomStart)
        assertFalse(userBubble.showStatusBar)

        val handoff = MarsTimelineCardSpec.forTask(TaskCardPhase.HANDOFF_REQUIRED)
        assertEquals(MarsSemantic.WARNING, handoff.semantic)
        assertTrue(handoff.breathing)
        assertEquals(MarsFeedbackCue.ATTENTION_HANDOFF, handoff.entryCue)

        val gateBlock = MarsTimelineCardSpec.forKind(TimelineCardKind.GATE_BLOCK_CARD)
        assertEquals(MarsSemantic.DANGER, gateBlock.semantic)
        assertEquals(MarsFeedbackCue.HARD_STOP, gateBlock.entryCue)

        val research = MarsStatusCapsule.spec(EngineStatus.RUNNING)
        assertEquals("运行中", research.label)
        assertTrue(research.pulsingDot)
    }
}
