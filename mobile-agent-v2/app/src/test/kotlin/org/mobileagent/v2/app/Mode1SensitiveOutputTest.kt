package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenSignatureVerifier
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1SensitiveOutputTest {
    private val openAiKey = "sk-fixture-123456789"
    private val geminiKey = "AIza" + "fixture_1234567890"

    @Test
    fun taskDetailMasksBareKeysBeforeTruncating() {
        val surface = ObservedSurface(
            "capture", 1L, ExecutionMode.MODE_1_ACCESSIBILITY, "org.example",
            viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false,
            nodes = listOf(PrunedNode("label", text = "列表", bounds = RectPx(0, 0, 80, 20))),
            surfaceFingerprint = "fixture", windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )
        val store = TaskBudgetStore()
        val clock = object : Clock { override fun monotonicNanos() = 1L }
        val result = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider { Mode1Capture(surface, "列表".toByteArray()) },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): Nothing {
                    throw RefusedResponseWithUsageException(
                        TokenUsage(1L, 1L),
                        "IllegalStateException: $openAiKey $geminiKey " + "details ".repeat(60),
                    )
                }
            },
            budgetGuard = BudgetAndUsageGuard(store, 100, 10, 100, 10, clock),
            session = AntiDowngradeSessionController.mode1(
                object : ScreenObserver { override fun observe() = surface },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult = error("unexpected action")
                },
            ),
            ledger = DurableActionLedger(store, clock, object : TokenSignatureVerifier {
                override fun verify(payload: ByteArray, signature: ByteArray) = false
            }),
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> error("unexpected approval") },
            clock = clock,
        ).run("task", "读取列表", maxSteps = 1)

        val status = checkNotNull(result.haltedStatus)
        assertTrue(status.startsWith("USAGE_MISSING_REFUSED · [REDACTED] [REDACTED] details"))
        assertEquals(256, status.substringAfter(" · ").length)
        assertFalse(openAiKey in status || geminiKey in status)
    }

    @Test
    fun interventionNotificationMasksBareKeysAndDropsSurfaceData() {
        val raw = "$geminiKey\n$openAiKey <SURFACE_DATA_test>private screen</SURFACE_DATA_test> " + "details ".repeat(30)
        val body = Mode1InterventionNotificationRouter.sanitize(raw, 48)

        assertEquals(48, body.length)
        assertTrue(body.startsWith("[REDACTED] [REDACTED] [REDACTED_SURFACE]"))
        assertFalse(listOf(openAiKey, geminiKey, "private screen", "SURFACE_DATA_test", "\n").any { it in body })
    }
}
