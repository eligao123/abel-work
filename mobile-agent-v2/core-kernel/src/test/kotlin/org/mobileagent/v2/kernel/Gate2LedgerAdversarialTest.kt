package org.mobileagent.v2.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RiskLevel
import java.nio.file.Files

class Gate2LedgerAdversarialTest {
    @Test
    fun `gate two requires fingerprint and escalates content and every target kind`() {
        val verifier = Gate2ActionVerifier(FixedClock(100L))
        assertFalse(verifier.verify(surface(), proposal(expectedFingerprint = null)).accepted)

        val dangerousNode = PrunedNode(
            nodeId = "pay",
            text = "Continue",
            contentDescription = "支付",
            bounds = RectPx(0, 0, 50, 50),
            clickable = true,
        )
        val high = verifier.verify(surface(listOf(dangerousNode)), proposal(nodeId = "pay"))
        assertTrue(high.accepted)
        assertEquals(RiskLevel.L2_HIGH, high.effectiveRiskLevel)

        val sensitiveEditable = PrunedNode(
            nodeId = "secret",
            text = "Input",
            bounds = RectPx(0, 0, 50, 50),
            editable = true,
            sensitive = true,
        )
        val sensitive = verifier.verify(
            surface(listOf(sensitiveEditable)),
            proposal(kind = ActionKind.TYPE_TEXT, nodeId = "secret", text = "hello"),
        )
        assertTrue(sensitive.accepted)
        assertEquals(RiskLevel.L1_LOW, sensitive.effectiveRiskLevel)
    }

    @Test
    fun `gate two rejects forged text controls placeholders and oversized text`() {
        val verifier = Gate2ActionVerifier(FixedClock(100L))
        assertFalse(verifier.verify(surface(), proposal(text = "[REDACTED_SENSITIVE]")).accepted)
        assertFalse(verifier.verify(surface(), proposal(text = "hello\u200Bworld")).accepted)
        assertFalse(verifier.verify(surface(), proposal(text = "x".repeat(1025))).accepted)
    }

    @Test
    fun `ledger binds action hash and records approval abort`() {
        val path = Files.createTempFile("v2-ledger-action-hash", ".db")
        JdbcSqliteStore.open(path.toString()).use { store ->
            val clock = FixedClock(100L)
            val pair = EcdsaP256TokenVerifier.generateKeyPair()
            val ledger = DurableActionLedger(store, clock, EcdsaP256TokenVerifier(pair.public))
            val hash = DurableActionLedger.actionSpecHash("com.example", ActionKind.TAP, "target", 1, 1, null)
            assertTrue(ledger.putPending("session", "approve", "fp", 200L, hash))
            val signer = EcdsaP256TokenSigner(pair.private)
            val token = DurableActionLedger.signCanonical(signer, "session", "approve", "fp", hash, 200L)
            assertTrue(ledger.markSignedReady("approve", token))
            assertTrue(ledger.abortPendingOrReady("approve"))
            assertEquals(LedgerState.ABORTED, ledger.stateOf("approve"))
            assertFalse(ledger.beginExecution("approve", token))

            assertTrue(ledger.putPending("session", "tamper", "fp", 200L, hash))
            val wrongHash = DurableActionLedger.actionSpecHash("com.example", ActionKind.DELETE, "target", 1, 1, null)
            val wrongToken = DurableActionLedger.signCanonical(signer, "session", "tamper", "fp", wrongHash, 200L)
            assertFalse(ledger.markSignedReady("tamper", wrongToken))
        }
        Files.deleteIfExists(path)
    }

    @Test
    fun `gate two validates launch app quick settings and nodeless global swipe fail closed`() {
        val verifier = Gate2ActionVerifier(FixedClock(100L))
        val minimalSurface = surface(nodes = listOf(PrunedNode("clock", "12:00", bounds = RectPx(10, 10, 40, 25))))
        val secureSurface = minimalSurface.copy(isSecureFlagSuspected = true)

        // 1. OPEN_QUICK_SETTINGS: allowed as L1_LOW with no target, blocked with target or FLAG_SECURE
        val qsOk = verifier.verify(
            minimalSurface,
            ActionProposal("a1", "s", "capture", 200L, ActionKind.OPEN_QUICK_SETTINGS, expectedSurfaceFingerprint = "fp"),
        )
        assertTrue(qsOk.accepted)
        assertEquals(RiskLevel.L1_LOW, qsOk.effectiveRiskLevel)
        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal("a2", "s", "capture", 200L, ActionKind.OPEN_QUICK_SETTINGS, nodeId = "clock", expectedSurfaceFingerprint = "fp"),
            ).accepted,
        )
        assertFalse(
            verifier.verify(
                secureSurface,
                ActionProposal("a3", "s", "capture", 200L, ActionKind.OPEN_QUICK_SETTINGS, expectedSurfaceFingerprint = "fp"),
            ).accepted,
        )

        // Launching any allowed app is distinct from a financial commit.
        val launchOk = verifier.verify(
            minimalSurface,
            ActionProposal(
                "a4", "s", "capture", 200L, ActionKind.LAUNCH_APP,
                expectedSurfaceFingerprint = "fp",
                metadata = mapOf("packageName" to "com.sankuai.meituan", "appName" to "美团"),
            ),
        )
        assertTrue(launchOk.accepted)
        assertEquals(RiskLevel.L1_LOW, launchOk.effectiveRiskLevel)

        val launchAlipay = verifier.verify(
            minimalSurface,
            ActionProposal(
                "a5", "s", "capture", 200L, ActionKind.LAUNCH_APP,
                expectedSurfaceFingerprint = "fp",
                metadata = mapOf("packageName" to "com.eg.android.AlipayGphone", "appName" to "支付宝"),
            ),
        )
        assertTrue(launchAlipay.accepted)
        assertEquals(RiskLevel.L1_LOW, launchAlipay.effectiveRiskLevel)

        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal(
                    "a6", "s", "capture", 200L, ActionKind.LAUNCH_APP,
                    expectedSurfaceFingerprint = "fp",
                    metadata = mapOf("packageName" to "com.android.packageinstaller"),
                ),
            ).accepted,
        )
        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal("a7", "s", "capture", 200L, ActionKind.LAUNCH_APP, expectedSurfaceFingerprint = "fp"),
            ).accepted,
        )

        // 3. Node-less global SWIPE: allowed in bounds with non-zero displacement, rejects OOB / zero displacement / missing end / FLAG_SECURE
        val globalSwipeOk = verifier.verify(
            minimalSurface,
            ActionProposal(
                "a8", "s", "capture", 200L, ActionKind.SWIPE,
                nodeId = null, xPx = 50, yPx = 80,
                expectedSurfaceFingerprint = "fp",
                metadata = mapOf("endXPx" to "50", "endYPx" to "20"),
            ),
        )
        assertTrue(globalSwipeOk.accepted)
        assertEquals(RiskLevel.L1_LOW, globalSwipeOk.effectiveRiskLevel)

        // Zero displacement rejected
        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal(
                    "a9", "s", "capture", 200L, ActionKind.SWIPE,
                    nodeId = null, xPx = 50, yPx = 50,
                    expectedSurfaceFingerprint = "fp",
                    metadata = mapOf("endXPx" to "50", "endYPx" to "50"),
                ),
            ).accepted,
        )
        // Out-of-bounds endpoint rejected
        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal(
                    "a10", "s", "capture", 200L, ActionKind.SWIPE,
                    nodeId = null, xPx = 50, yPx = 80,
                    expectedSurfaceFingerprint = "fp",
                    metadata = mapOf("endXPx" to "50", "endYPx" to "150"),
                ),
            ).accepted,
        )
        // Missing endpoint rejected
        assertFalse(
            verifier.verify(
                minimalSurface,
                ActionProposal(
                    "a11", "s", "capture", 200L, ActionKind.SWIPE,
                    nodeId = null, xPx = 50, yPx = 80,
                    expectedSurfaceFingerprint = "fp",
                ),
            ).accepted,
        )
        // Protected FLAG_SECURE window rejected
        assertFalse(
            verifier.verify(
                secureSurface,
                ActionProposal(
                    "a12", "s", "capture", 200L, ActionKind.SWIPE,
                    nodeId = null, xPx = 50, yPx = 80,
                    expectedSurfaceFingerprint = "fp",
                    metadata = mapOf("endXPx" to "50", "endYPx" to "20"),
                ),
            ).accepted,
        )
    }

    private class FixedClock(private val now: Long) : Clock {
        override fun monotonicNanos(): Long = now
    }

    private fun surface(nodes: List<PrunedNode> = listOf(node())) = ObservedSurface(
        captureId = "capture",
        monotonicNanos = 90L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "com.example",
        viewportWidthPx = 100,
        viewportHeightPx = 100,
        isSecureFlagSuspected = false,
        nodes = nodes,
        surfaceFingerprint = "fp",
    )

    private fun node() = PrunedNode("target", "Tap", bounds = RectPx(0, 0, 50, 50), clickable = true)

    private fun proposal(
        kind: ActionKind = ActionKind.TAP,
        nodeId: String? = "target",
        text: String? = null,
        expectedFingerprint: String? = "fp",
    ) = ActionProposal(
        actionId = "action",
        sessionId = "session",
        captureId = "capture",
        monotonicDeadlineNanos = 200L,
        actionKind = kind,
        nodeId = nodeId,
        xPx = if (nodeId == null) 1 else 1,
        yPx = 1,
        text = text,
        expectedSurfaceFingerprint = expectedFingerprint,
    )
}
