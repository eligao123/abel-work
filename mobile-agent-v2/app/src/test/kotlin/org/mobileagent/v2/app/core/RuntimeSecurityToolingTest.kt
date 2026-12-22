package org.mobileagent.v2.app.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.TaskBudgetStore
import org.mobileagent.v2.app.TaskTokenBudgetTier
import org.mobileagent.v2.app.tool.approval.ApprovalHardwareTier
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalCredential
import org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TerminalHaltReason
import org.mobileagent.v2.spi.TokenSignatureVerifier
import org.mobileagent.v2.spi.TokenUsage

class RuntimeSecurityToolingTest {
    private class FakeSigner(val id: String, val tier: String)

    private fun cache(
        signer: FakeSigner,
        rotateTo: FakeSigner = signer,
        verifyResult: Boolean = true,
        throwOnVerify: Boolean = false,
        onVerify: (FakeSigner) -> Unit = {},
    ): SignerCache<FakeSigner> = SignerCache(
        create = { signer },
        rotateFactory = { rotateTo },
        attestationTier = FakeSigner::tier,
        verifier = { active ->
            object : TokenSignatureVerifier {
                override fun verify(payload: ByteArray, signature: ByteArray): Boolean {
                    onVerify(active)
                    if (throwOnVerify) throw IllegalStateException("verifier unavailable")
                    return verifyResult && payload.contentEquals(signature)
                }
            }
        },
    )

    @Test
    fun signerVerificationFailsClosedOnFactoryOrVerifierExceptions() {
        val brokenFactory = SignerCache<FakeSigner>(
            create = { error("keystore unavailable") },
            rotateFactory = { FakeSigner("rotated", "STRONGBOX") },
            attestationTier = FakeSigner::tier,
            verifier = { _: FakeSigner -> throw IllegalStateException("unreachable") },
        )
        assertFalse(brokenFactory.verifyFailClosed("payload".toByteArray(), "payload".toByteArray()))
        assertFalse(brokenFactory.verifyStrongBoxOnly("payload".toByteArray(), "payload".toByteArray()))

        val brokenVerifier = cache(FakeSigner("first", "STRONGBOX"), throwOnVerify = true)
        assertFalse(brokenVerifier.verifyFailClosed("payload".toByteArray(), "payload".toByteArray()))
        assertFalse(brokenVerifier.verifyStrongBoxOnly("payload".toByteArray(), "payload".toByteArray()))

        val rejectingVerifier = cache(FakeSigner("first", "STRONGBOX"), verifyResult = false)
        assertFalse(rejectingVerifier.verifyFailClosed("payload".toByteArray(), "payload".toByteArray()))
    }

    @Test
    fun rotateAtomicallyReplacesCachedSignerForSubsequentReads() {
        val first = FakeSigner("first", "STRONGBOX")
        val second = FakeSigner("second", "STRONGBOX")
        var created = 0
        val verifiedIds = mutableListOf<String>()
        val cache = SignerCache(
            create = {
                created++
                first
            },
            rotateFactory = { second },
            attestationTier = FakeSigner::tier,
            verifier = { active ->
                object : TokenSignatureVerifier {
                    override fun verify(payload: ByteArray, signature: ByteArray): Boolean {
                        verifiedIds += active.id
                        return payload.contentEquals(signature)
                    }
                }
            },
        )

        assertSame(first, cache.get())
        assertSame(first, cache.get())
        assertEquals(1, created)
        assertTrue(cache.verifyFailClosed("p".toByteArray(), "p".toByteArray()))
        assertEquals(listOf("first"), verifiedIds)

        val rotated = cache.rotate()
        assertSame(second, rotated)
        assertSame(second, cache.get())
        assertEquals(1, created, "rotation must replace cache without recreating through create()")
        assertTrue(cache.verifyFailClosed("p".toByteArray(), "p".toByteArray()))
        assertEquals(listOf("first", "second"), verifiedIds)
    }

    @Test
    fun strongBoxVerificationRejectsNonStrongBoxSignersAndFailClosedErrors() {
        val payload = "payload".toByteArray()
        val strongBox = cache(FakeSigner("sb", "STRONGBOX"))
        val tee = cache(FakeSigner("tee", "TEE"))
        val unavailable = cache(FakeSigner("na", "UNAVAILABLE"))

        assertTrue(strongBox.verifyStrongBoxOnly(payload, payload))
        assertFalse(tee.verifyStrongBoxOnly(payload, payload), "TEE signer must be rejected")
        assertFalse(unavailable.verifyStrongBoxOnly(payload, payload))
        assertFalse(cache(FakeSigner("sb", "STRONGBOX"), throwOnVerify = true).verifyStrongBoxOnly(payload, payload))

        val fakeVerifier = object : TokenSignatureVerifier {
            override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
        }
        assertTrue(RuntimeSecurityRules.strongBoxOnly("STRONGBOX", payload, payload, fakeVerifier))
        assertFalse(RuntimeSecurityRules.strongBoxOnly("TEE", payload, payload, fakeVerifier))
    }

    @Test
    fun budgetGuardIsPassedThroughWithConsistentState() {
        val clock = object : Clock {
            override fun monotonicNanos(): Long = 100L
        }
        val surface = ObservedSurface(
            "capture", 100L, ExecutionMode.MODE_1_ACCESSIBILITY, "test.app",
            viewportWidthPx = 200, viewportHeightPx = 200, isSecureFlagSuspected = false, surfaceFingerprint = "tree",
        )
        fun backend(tokens: Long) = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
                BrainResponse(ActionProposal("action", "test", surface.captureId, deadlineNanos, ActionKind.UNKNOWN), TokenUsage(tokens, 0))
        }

        val deniedGuard = RuntimeSecurityRules.createBudgetGuard(
            TaskBudgetStore(),
            EncryptedConfigStore.CloudSettings(
                taskTokenBudgetTier = TaskTokenBudgetTier.STANDARD_100K,
                taskStepLimit = 0L,
                dailyTokenLimit = Long.MAX_VALUE,
                dailyStepLimit = Long.MAX_VALUE,
            ),
            clock,
        )
        val denied = deniedGuard.invokeOnce("denied-task", surface, "fixture", backend(1L))
        assertFalse(denied.accepted)
        assertEquals(TerminalHaltReason.BUDGET_EXHAUSTED, denied.haltReason)
        assertEquals(0L, deniedGuard.snapshot("denied-task").taskSteps)

        val allowedGuard = RuntimeSecurityRules.createBudgetGuard(
            TaskBudgetStore(),
            EncryptedConfigStore.CloudSettings(
                taskTokenBudgetTier = TaskTokenBudgetTier.STANDARD_100K,
                taskStepLimit = 2L,
                dailyTokenLimit = Long.MAX_VALUE,
                dailyStepLimit = Long.MAX_VALUE,
            ),
            clock,
        )
        val allowed = allowedGuard.invokeOnce("allowed-task", surface, "fixture", backend(5L))
        assertTrue(allowed.accepted)
        val snapshot = allowedGuard.snapshot("allowed-task")
        assertEquals(5L, snapshot.taskTokens)
        assertEquals(1L, snapshot.taskSteps)
    }

    @Test
    fun highRiskApprovalConsumesOnlyStrongBoxVerifiedCredentials() {
        val now = 1_000L
        fun binding(callId: String) = OneTimeHighRiskApprovalVerifier.bindingFor(
            toolName = "commit_order",
            args = mapOf("amount" to 12L, "merchant" to "shop"),
            expectedFingerprint = "fp-1",
            captureId = "capture-1",
            planId = "plan-1",
            subtaskId = "subtask-1",
            callId = callId,
            deadlineMs = 2_000L,
        )!!
        fun credential(binding: org.mobileagent.v2.app.tool.approval.HighRiskApprovalBinding, tier: ApprovalHardwareTier): HighRiskApprovalCredential {
            val payload = binding.canonicalPayload()
            return HighRiskApprovalCredential(binding, SignedActionToken(payload, payload), tier)
        }
        fun verifierFor(signerCache: SignerCache<FakeSigner>): OneTimeHighRiskApprovalVerifier =
            OneTimeHighRiskApprovalVerifier(
                signatureVerifier = object : TokenSignatureVerifier {
                    override fun verify(payload: ByteArray, signature: ByteArray): Boolean =
                        signerCache.verifyStrongBoxOnly(payload, signature)
                },
                emergencyStopBus = EmergencyStopBus(),
                nowMs = { now },
            )

        val allowedBinding = binding("call-strongbox")
        assertTrue(
            verifierFor(cache(FakeSigner("sb", "STRONGBOX")))
                .consume(credential(allowedBinding, ApprovalHardwareTier.STRONGBOX), allowedBinding),
        )

        val teeSignerBinding = binding("call-tee-signer")
        assertFalse(
            verifierFor(cache(FakeSigner("tee", "TEE")))
                .consume(credential(teeSignerBinding, ApprovalHardwareTier.STRONGBOX), teeSignerBinding),
        )

        val teeCredentialBinding = binding("call-tee-credential")
        assertFalse(
            verifierFor(cache(FakeSigner("sb", "STRONGBOX")))
                .consume(credential(teeCredentialBinding, ApprovalHardwareTier.TEE), teeCredentialBinding),
        )
    }
}