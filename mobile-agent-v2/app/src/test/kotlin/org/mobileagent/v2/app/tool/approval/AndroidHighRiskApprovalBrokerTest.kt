package org.mobileagent.v2.app.tool.approval

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource

class AndroidHighRiskApprovalBrokerTest {
    @Test
    fun missingHostFailsClosedBeforeSignerOrCredentialProduction() {
        var signerRequested = false
        val broker = AndroidHighRiskApprovalBroker(
            foregroundActivity = { null },
            signerProvider = { signerRequested = true; error("signer must not be requested") },
            emergencyStopBus = EmergencyStopBus(),
        )
        assertNull(broker.request(binding()))
        assertFalse(signerRequested)
    }

    @Test
    fun emergencyStopFailsClosedBeforeApprovalRequest() {
        val bus = EmergencyStopBus().apply { triggerKill(EmergencyStopSource.ACTIVITY_BUTTON) }
        var hostRequested = false
        val broker = AndroidHighRiskApprovalBroker(
            foregroundActivity = { hostRequested = true; null },
            signerProvider = { error("signer must not be requested") },
            emergencyStopBus = bus,
        )
        assertNull(broker.request(binding()))
        assertFalse(hostRequested)
    }

    private fun binding(): HighRiskApprovalBinding = HighRiskApprovalBinding(
        toolName = "commit_order",
        argsSha256 = "a".repeat(64),
        expectedFingerprint = "fingerprint",
        captureId = "capture",
        planId = "plan",
        subtaskId = "step",
        callId = "call",
        deadlineMs = System.currentTimeMillis() + 60_000L,
    )
}
