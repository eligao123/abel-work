package org.mobileagent.v2.app.agent

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionAdvisor
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionProposal
import org.mobileagent.v2.app.agent.contracts.ScreenOption
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState

class ScreenDecisionWorldModelTest {
    private data class AdviceCall(
        val stateHash: String,
        val options: List<String>,
        val lastStateHash: String?,
        val lastAction: String?,
    )

    private class RecordingWorldModel : WorldModelHook {
        val adviceCalls = mutableListOf<AdviceCall>()
        val triples = mutableListOf<CasDecisionTriple>()

        override fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice =
            WorldModelAdvice(false, 0f, TransitionRisk.LOW, shortHint = "hint")

        override fun advise(
            stateHash: String,
            candidateOptions: List<String>,
            lastStateHash: String?,
            lastAction: String?,
            appVersionCode: Long,
        ): WorldModelAdvice {
            adviceCalls += AdviceCall(stateHash, candidateOptions, lastStateHash, lastAction)
            return WorldModelAdvice(false, 0f, TransitionRisk.LOW, shortHint = "hint")
        }

        override fun recordDecision(triple: CasDecisionTriple) {
            triples += triple
        }
    }

    private val advisor = object : ScreenDecisionAdvisor {
        override fun propose(
            dehydratedScreenText: String,
            habitHints: List<String>,
            worldAdvice: WorldModelAdvice?,
        ): ScreenDecisionProposal = ScreenDecisionProposal(
            screenSummary = "2 options",
            options = listOf(
                ScreenOption(index = 1, label = "省电", nodeId = "first"),
                ScreenOption(index = 2, label = "高性能", nodeId = "second"),
            ),
            recommendedIndex = 1,
            spokenQuestion = "选哪个？",
        )
    }

    private fun capture(
        fp: String = "original",
        windowState: WindowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
    ) = Mode1Capture(
        surface = ObservedSurface(
            captureId = "capture",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "org.example.settings",
            viewportWidthPx = 100,
            viewportHeightPx = 100,
            isSecureFlagSuspected = windowState == WindowSecurityState.SUSPECTED_PROTECTED,
            surfaceFingerprint = fp,
            windowSecurityState = windowState,
            nodes = listOf(
                PrunedNode("first", "省电", bounds = RectPx(0, 0, 40, 20), clickable = true, semanticRole = "button"),
                PrunedNode("second", "高性能", bounds = RectPx(0, 20, 40, 40), clickable = true, semanticRole = "button"),
            ),
        ),
        rawTextBytes = "省电 高性能".toByteArray(),
    )

    private fun clarification() = Mode1InterventionRequest.Clarification(
        step = 2,
        targetPackage = "org.example.settings",
        question = "您更喜欢哪种模式？",
        options = listOf("省电", "高性能"),
        budgetSummary = "",
    )

    @Test
    fun forwardsLastStepToAdviseAndRecordsObservedSurfaceChange() {
        val world = RecordingWorldModel()
        val interaction = ScreenDecisionInteraction(advisor, world) { 321L }

        val first = requireNotNull(interaction.prepare(clarification(), capture()) { emptyList() })
        assertEquals(1, world.adviceCalls.size)
        assertNull(world.adviceCalls.first().lastStateHash)
        assertNull(world.adviceCalls.first().lastAction)
        assertTrue(world.adviceCalls.first().options.containsAll(listOf("省电", "高性能")))

        // Next screen only changed dynamic content: raw fp differs, real surfaceChanged stays true.
        requireNotNull(first.accepted(Mode1InterventionDecision.ClarificationAnswer("高性能")))(capture(fp = "changed-dynamic"))
        val triple = world.triples.single()
        assertEquals("original", triple.stateHash)
        assertEquals("高性能", triple.userAction)
        assertEquals("changed-dynamic", triple.deltaNextStateHash)
        assertEquals(321L, triple.timestampMs)
        assertEquals(TransitionRisk.LOW, triple.riskTag)
        assertTrue(triple.surfaceChanged)

        val second = requireNotNull(interaction.prepare(clarification(), capture(fp = "changed-dynamic")) { emptyList() })
        assertEquals("original", world.adviceCalls.last().lastStateHash)
        assertEquals("高性能", world.adviceCalls.last().lastAction)

        // Unknown null next screen must not be marked NO_CHANGE.
        requireNotNull(second.accepted(Mode1InterventionDecision.ClarificationAnswer("省电")))(null)
        val unknownNext = world.triples.last()
        assertEquals("", unknownNext.deltaNextStateHash)
        assertTrue(unknownNext.surfaceChanged)

        // Same fingerprint next screen is a real NO_CHANGE.
        val third = requireNotNull(interaction.prepare(clarification(), capture(fp = "changed-dynamic")) { emptyList() })
        requireNotNull(third.accepted(Mode1InterventionDecision.ClarificationAnswer("高性能")))(capture(fp = "changed-dynamic"))
        val noChange = world.triples.last()
        assertEquals("changed-dynamic", noChange.deltaNextStateHash)
        assertTrue(!noChange.surfaceChanged)
    }

    @Test
    fun protectedNextSurfaceTagsHighRiskWithoutLeakingFingerprint() {
        val world = RecordingWorldModel()
        val interaction = ScreenDecisionInteraction(advisor, world) { 7L }
        val pending = requireNotNull(interaction.prepare(clarification(), capture()) { emptyList() })
        val protectedCapture = capture(
            fp = "secret-auth-fp",
            windowState = WindowSecurityState.SUSPECTED_PROTECTED,
        )
        requireNotNull(pending.accepted(Mode1InterventionDecision.ClarificationAnswer("省电")))(protectedCapture)

        val triple = world.triples.single()
        assertEquals("", triple.deltaNextStateHash)
        assertEquals(TransitionRisk.HIGH_RISK_GATE2, triple.riskTag)
        assertTrue(triple.surfaceChanged)
        assertNotNull(world.adviceCalls.single())
    }
}