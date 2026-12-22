package org.mobileagent.v2.spi

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentDecision
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentIds
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentRequest
import org.mobileagent.v2.spi.fastbrain.IntentMatchKind
import org.mobileagent.v2.spi.fastbrain.NoOpSemanticIntentClassifier
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillRiskTier

/** Contract & fail-closed invariant unit tests for `:core-spi`. */
class CoreSpiContractsTest {

    @Test
    fun rectBoundsObservedSurfaceAndActionProposalEnforceInvariants() {
        val rect = RectPx(10, 20, 110, 220)
        assertEquals(100, rect.width)
        assertEquals(200, rect.height)
        assertTrue(rect.contains(10, 20))
        assertTrue(rect.contains(109, 219))
        assertFalse(rect.contains(110, 220))
        assertThrows(IllegalArgumentException::class.java) { RectPx(20, 0, 10, 10) }
        assertThrows(IllegalArgumentException::class.java) { RectPx(0, 20, 10, 10) }

        val surface = ObservedSurface(
            captureId = "cap-1",
            monotonicNanos = 100L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "org.example.app",
            viewportWidthPx = 1080,
            viewportHeightPx = 2400,
            isSecureFlagSuspected = false,
            nodes = listOf(PrunedNode("n0", text = "Hello", bounds = rect)),
            rawTextByteCount = 5,
            surfaceFingerprint = "fp-1",
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )
        assertEquals(WindowSecurityState.CONFIRMED_SAFE, surface.effectiveWindowSecurityState)
        assertEquals("Hello", surface.nodeById("n0")?.text)
        assertNull(surface.nodeById("missing"))

        val protectedSurface = surface.copy(isSecureFlagSuspected = true)
        assertEquals(WindowSecurityState.SUSPECTED_PROTECTED, protectedSurface.effectiveWindowSecurityState)

        assertThrows(IllegalArgumentException::class.java) {
            surface.copy(viewportWidthPx = -1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ActionProposal(
                actionId = " ",
                sessionId = "s1",
                captureId = "cap-1",
                monotonicDeadlineNanos = 1L,
                actionKind = ActionKind.TAP,
            )
        }
    }

    @Test
    fun tokenUsageAndPreflightCheckProtectAgainstOverflowAndInvalidStates() {
        val valid = TokenUsage(promptTokens = 120L, completionTokens = 30L)
        assertEquals(150L, valid.totalTokens)
        assertTrue(valid.isExactAndNonNegative())

        val overflow = TokenUsage(promptTokens = Long.MAX_VALUE, completionTokens = 1L)
        assertNull(overflow.totalTokens)
        assertFalse(overflow.isExactAndNonNegative())

        assertFalse(TokenUsage(-1L, 5L).isExactAndNonNegative())
        assertFalse(TokenUsage(null, 5L).isExactAndNonNegative())

        assertTrue(PreFlightResult(adbEnabled = false, accessibilityEnabled = false, accessoryReady = true).accepted)
        assertFalse(PreFlightResult(adbEnabled = true, accessibilityEnabled = false, accessoryReady = true).accepted)
        assertFalse(PreFlightResult(adbEnabled = false, accessibilityEnabled = true, accessoryReady = true).accepted)
        assertFalse(PreFlightResult(adbEnabled = false, accessibilityEnabled = false, accessoryReady = false).accepted)
    }

    @Test
    fun fastBrainAndSkillSpiModelsEnforceBoundsAndEquality() {
        assertTrue(FastBrainIntentIds.L2_SENTINEL_INTENTS.contains(FastBrainIntentIds.START_RECORDING))
        assertTrue(FastBrainIntentIds.L2_SENTINEL_INTENTS.contains(FastBrainIntentIds.SEND_SMS))

        val taintedNoop = NoOpSemanticIntentClassifier.classify(
            FastBrainIntentRequest(utterance = "hello", tainted = true),
        )
        assertEquals(IntentMatchKind.REJECTED_TAINTED, taintedNoop.matchKind)

        assertThrows(IllegalArgumentException::class.java) {
            FastBrainIntentDecision(matchKind = IntentMatchKind.SEMANTIC_MODEL, confidence = Float.NaN, engineTag = "e")
        }
        assertThrows(IllegalArgumentException::class.java) {
            FastBrainIntentDecision(matchKind = IntentMatchKind.SEMANTIC_MODEL, surpriseScore = 1.01f, engineTag = "e")
        }
        assertThrows(IllegalArgumentException::class.java) {
            FastBrainIntentDecision(matchKind = IntentMatchKind.SEMANTIC_MODEL, latencyMs = -1L, engineTag = "e")
        }

        assertFalse(SkillRiskTier.L0_READ_ONLY.exceedsL1())
        assertFalse(SkillRiskTier.L1_LOW.exceedsL1())
        assertTrue(SkillRiskTier.L2_HIGH.exceedsL1())
        assertEquals(RiskLevel.L1_LOW, SkillRiskTier.L0_READ_ONLY.toCoreRiskLevel())
        assertEquals(RiskLevel.L2_HIGH, SkillRiskTier.L2_HIGH.toCoreRiskLevel())

        val meta = SkillAttachmentMeta("ref-1", "Guide", "text/plain", 4, "abc")
        val a1 = SkillAttachment(meta, byteArrayOf(1, 2, 3, 4))
        val a2 = SkillAttachment(meta, byteArrayOf(1, 2, 3, 4))
        val a3 = SkillAttachment(meta, byteArrayOf(1, 2, 3, 5))
        assertEquals(a1, a2)
        assertEquals(a1.hashCode(), a2.hashCode())
        assertNotEquals(a1, a3)
    }
}
