package org.mobileagent.v2.app.ui.widget

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

class MarsFieldChoreographerTest {
    @Test fun emergencyHasHighestPriorityAndFreezesDangerStage() {
        val result = MarsFieldChoreographer.resolve(true, false, true, true, true, true, true, true, 4, true)
        assertEquals(MarsFieldStage.MODE1_TELEMETRY, result.stage)
        assertEquals(MarsSemantic.DANGER, result.semantic)
        assertEquals(true, result.immediate)
    }

    @Test fun activeVoiceTaskAndInterventionMapToTheirVisualStages() {
        assertEquals(MarsFieldStage.VOICE_IMMERSIVE, MarsFieldChoreographer.resolve(true, false, false, false, true, true, false, false).stage)
        val task = MarsFieldChoreographer.resolve(true, false, false, false, false, true, false, false)
        assertEquals(MarsFieldStage.MODE1_TELEMETRY, task.stage)
        assertEquals(MarsSemantic.ACCENT, task.semantic)
        val wait = MarsFieldChoreographer.resolve(true, false, false, false, false, true, true, false)
        assertEquals(MarsSemantic.WARNING, wait.semantic)
    }

    @Test fun subframeHistoryLoadKeepsGatherAndTransitionsToItsQueuedDestination() {
        val result = MarsFieldChoreographer.resolve(
            pageVisible = true, elderCare = false, empty = false, loadingHistory = true,
            voiceActive = false, taskActive = false, awaitingHumanOrApproval = false, thinking = false,
        )
        assertEquals(MarsFieldStage.NEW_CHAT_GATHER, result.stage)
        val transition = MarsFieldTransition()
        transition.request(MarsFieldStage.NEW_CHAT_GATHER, animate = true)
        transition.request(MarsFieldStage.CHAT_AMBIENT, animate = true)
        assertEquals(MarsFieldStage.NEW_CHAT_GATHER, transition.stage)
        assertEquals(false, transition.advance(180f))
        assertTrue(transition.progress in 0f..1f)
        assertEquals(true, transition.advance(180f))
        transition.startDestination()
        assertEquals(MarsFieldStage.CHAT_AMBIENT, transition.stage)
        assertEquals(false, transition.advance(380f))
        assertEquals(1f, transition.progress)
    }

    @Test fun immediateStageCancelsGatherQueueAndLeavesNoTransitionToAdvance() {
        val transition = MarsFieldTransition()
        transition.request(MarsFieldStage.NEW_CHAT_GATHER, animate = true)
        transition.request(MarsFieldStage.CHAT_AMBIENT, animate = true)
        transition.request(MarsFieldStage.MODE1_TELEMETRY, animate = false)

        assertEquals(MarsFieldStage.MODE1_TELEMETRY, transition.stage)
        assertEquals(1f, transition.progress)
        assertEquals(false, transition.advance(16f))
        assertEquals(1f, transition.progress)
    }

    @Test fun chatAmbientDecorationAlphaPreservesTwelveToOneTextContrast() {
        for (palette in listOf(
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
            MarsThemeTokens.EYE_CARE_LIGHT,
        )) {
            for (tint in listOf(palette.accentPrimary, palette.accentWarning, palette.accentDanger)) {
                val alpha = MarsFieldChoreographer.chatOverlayAlpha(palette, tint)
                val blended = MarsColorMath.lerp(palette.bgCanvas, tint, alpha)
                assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, blended) >= 12.0)
            }
        }
    }

    @Test fun chatBubbleRetainsTwelveToOneContrastInAllThemes() {
        for (palette in listOf(
            MarsThemeTokens.EYE_CARE_DARK,
            MarsThemeTokens.EYE_CARE_DARK_WARM,
            MarsThemeTokens.EYE_CARE_LIGHT,
        )) {
            val fill = MarsFieldChoreographer.chatBubbleColor(palette)
            assertTrue(MarsColorMath.contrastRatio(palette.textPrimary, fill) >= 12.0)
        }
    }

    @Test fun loadingHomeChatThinkingAndSwarmAreDistinguished() {
        assertEquals(MarsFieldStage.NEW_CHAT_GATHER, MarsFieldChoreographer.resolve(true, false, true, true, false, false, false, false).stage)
        assertEquals(MarsFieldStage.HOME_ORBIT, MarsFieldChoreographer.resolve(true, false, true, false, false, false, false, false).stage)
        assertEquals(MarsFieldStage.THINKING_PULSE, MarsFieldChoreographer.resolve(true, false, false, false, false, false, false, true).stage)
        val swarm = MarsFieldChoreographer.resolve(true, false, false, false, false, false, false, false, 9)
        assertEquals(MarsFieldStage.SWARM_CONSTELLATION, swarm.stage)
        assertEquals(4, swarm.swarmNodeCount)
    }

    @Test fun chatThinkingAndVoiceRibbonsSitInTheLowerFocusBand() {
        assertTrue(MarsFieldStage.CHAT_AMBIENT.centerY in 0.80f..0.88f)
        assertTrue(MarsFieldStage.THINKING_PULSE.centerY in 0.80f..0.88f)
        assertTrue(MarsFieldStage.VOICE_IMMERSIVE.centerY in 0.80f..0.88f)
    }
}
