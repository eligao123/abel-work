package org.mobileagent.v2.app.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.tool.approval.ApprovalHardwareTier
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalBinding
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalCredential
import org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier
import org.mobileagent.v2.app.decomposer.EngineeringDecomposerEngine
import org.mobileagent.v2.app.decomposer.EngineeringPlan
import org.mobileagent.v2.app.decomposer.PlanRunStatus
import org.mobileagent.v2.app.decomposer.SubtaskCheckpointStore
import org.mobileagent.v2.app.decomposer.SubtaskExecutionOutcome
import org.mobileagent.v2.app.decomposer.SubtaskExecutor
import org.mobileagent.v2.app.decomposer.SubtaskSpec
import org.mobileagent.v2.app.decomposer.SubtaskToolInvocation
import org.mobileagent.v2.app.decomposer.SubtaskToolWhitelist
import org.mobileagent.v2.spi.SignedActionToken
import org.mobileagent.v2.spi.TokenSignatureVerifier

class HighRiskApprovalCredentialTest {
    private val args = mapOf("amount" to 12L, "merchant" to "shop")
    private val orderSchema = ToolSchema(listOf(
        ToolParamSpec("amount", ToolParamType.INTEGER, "Order amount", required = true),
        ToolParamSpec("merchant", ToolParamType.STRING, "Merchant", required = true),
    ))
    private val now = 1_000L

    private fun setup(
        validSignature: Boolean = true,
        hardwareTier: ApprovalHardwareTier = ApprovalHardwareTier.STRONGBOX,
        deadlineMs: Long = 2_000L,
        bus: EmergencyStopBus = EmergencyStopBus(),
    ): Fixture {
        val registry = ToolRegistry()
        registry.register(ToolSpec("commit_order", ToolCategory.UI_CONTROL, "Commit an approved order", ToolSideEffect.HIGH_RISK_COMMIT, schema = orderSchema)) { _, _, _ ->
            ToolResult(true, "commit_order", ToolCategory.UI_CONTROL, "committed")
        }
        val verifier = OneTimeHighRiskApprovalVerifier(
            object : TokenSignatureVerifier {
                override fun verify(payload: ByteArray, signature: ByteArray): Boolean =
                    validSignature && payload.contentEquals(signature)
            },
            bus,
        ) { now }
        val pipeline = ToolPipeline(registry, highRiskApprovalVerifier = verifier, nowMs = { now })
        val binding = binding(deadlineMs)
        val payload = binding.canonicalPayload()
        val credential = HighRiskApprovalCredential(
            binding,
            SignedActionToken(payload, if (validSignature) payload else "forged".toByteArray()),
            hardwareTier,
        )
        return Fixture(pipeline, bus, binding, credential)
    }

    private fun binding(
        deadlineMs: Long = 2_000L,
        callId: String = "call-1",
        fingerprint: String = "fp-1",
        planId: String = "plan-1",
    ) = OneTimeHighRiskApprovalVerifier.bindingFor(
        "commit_order", args, fingerprint, "capture-1", planId, "subtask-1", callId, deadlineMs,
    )!!

    private fun execute(fixture: Fixture, callId: String = "call-1", fingerprint: String = "fp-1", planId: String = "plan-1", suppliedArgs: Map<String, Any?> = args, approvalGranted: Boolean = false,
        credential: HighRiskApprovalCredential = fixture.credential) =
        fixture.pipeline.execute("commit_order", suppliedArgs, ToolCallContext(
            callId = callId,
            expectedFingerprint = fingerprint,
            approvalGranted = approvalGranted,
            approvalCredential = credential,
            emergencyStopBus = fixture.bus,
            metadata = mapOf("capture_id" to "capture-1", "plan_id" to planId, "subtask_id" to "subtask-1"),
        ))

    @Test fun bareBooleanAndMissingCredentialFailClosed() {
        val registry = ToolRegistry()
        registry.register(ToolSpec("commit_order", ToolCategory.UI_CONTROL, "Commit an approved order", ToolSideEffect.HIGH_RISK_COMMIT, schema = orderSchema)) { _, _, _ ->
            ToolResult(true, "commit_order", ToolCategory.UI_CONTROL, "committed")
        }
        val pipeline = ToolPipeline(registry)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("commit_order", args, ToolCallContext(approvalGranted = true)).errorCode)

        val fixture = setup()
        assertEquals(ToolErrorCode.BLOCKED_POLICY, fixture.pipeline.execute("commit_order", args, ToolCallContext(
            approvalGranted = true, emergencyStopBus = fixture.bus,
            expectedFingerprint = "fp-1", callId = "call-1",
            metadata = mapOf("capture_id" to "capture-1", "plan_id" to "plan-1", "subtask_id" to "subtask-1"),
        )).errorCode)
    }

    @Test fun decomposerDefaultAndInvocationBooleanCannotAuthorizeHighRiskTool() {
        val registry = ToolRegistry()
        registry.register(ToolSpec("commit_order", ToolCategory.UI_CONTROL, "Commit an approved order", ToolSideEffect.HIGH_RISK_COMMIT, schema = orderSchema)) { _, _, _ ->
            ToolResult(true, "commit_order", ToolCategory.UI_CONTROL, "committed")
        }
        val pipeline = ToolPipeline(registry)
        val checkpointStore = SubtaskCheckpointStore(TaskStateStore())
        val riskySubtask = SubtaskSpec(
            "commit", "Commit the order", toolWhitelist = SubtaskToolWhitelist(
                allowedTools = setOf("commit_order"), allowHighRiskCommit = true,
            ),
        )
        val plan = EngineeringPlan("plan-default", "task-default", "Commit order", listOf(riskySubtask))
        var executorCalls = 0
        val invocation = SubtaskExecutor { _, dispatcher ->
            executorCalls++
            val result = dispatcher.invoke(SubtaskToolInvocation("commit_order", args, approvalGranted = true))
            SubtaskExecutionOutcome(toolResults = listOf(result), lastErrorCode = result.errorCode)
        }

        val defaultRun = EngineeringDecomposerEngine(pipeline, checkpointStore).execute(plan, invocation)
        assertEquals(PlanRunStatus.VALIDATION_FAILED, defaultRun.status)
        assertEquals(0, executorCalls)

        val enabledRun = EngineeringDecomposerEngine(
            pipeline, checkpointStore, allowHighRiskTools = true,
        ).execute(plan.copy(planId = "plan-enabled"), invocation)
        assertEquals(PlanRunStatus.GATE_OR_ABORTED, enabledRun.status)
        assertEquals(1, executorCalls)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, enabledRun.records.last().lastErrorCode)
    }

    @Test fun exactCredentialSucceedsOnceAndReplayIsRejected() {
        val fixture = setup()
        assertTrue(execute(fixture).ok)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(fixture).errorCode)
    }

    @Test fun changedArgumentsFingerprintCallOrPlanAreRejected() {
        val cases = listOf(
            execute(setup(), suppliedArgs = args + ("amount" to 13L)),
            execute(setup(), fingerprint = "fp-changed"),
            execute(setup(), callId = "call-changed"),
            execute(setup(), planId = "plan-changed"),
        )
        cases.forEach { assertEquals(ToolErrorCode.BLOCKED_POLICY, it.errorCode) }
    }

    @Test fun forgedExpiredAndNonStrongBoxCredentialsAreRejected() {
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(setup(validSignature = false)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(setup(deadlineMs = now - 1L)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(setup(hardwareTier = ApprovalHardwareTier.UNAVAILABLE)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(setup(hardwareTier = ApprovalHardwareTier.TEE)).errorCode)
    }

    @Test fun alteredCanonicalPayloadIsRejectedWithoutConsumingTheValidCredential() {
        val fixture = setup()
        val altered = fixture.credential.copy(
            token = SignedActionToken("altered".toByteArray(), fixture.credential.token.signature),
        )
        assertEquals(ToolErrorCode.BLOCKED_POLICY, execute(fixture, credential = altered).errorCode)
        assertTrue(execute(fixture).ok)
    }

    @Test fun userRefusalAndEmergencyStopDoNotIssueOrConsumeCredential() {
        val refusal = setup()
        // A broker refusal is represented by no credential in ToolCallContext.
        assertEquals(ToolErrorCode.BLOCKED_POLICY, refusal.pipeline.execute("commit_order", args, ToolCallContext(
            expectedFingerprint = "fp-1", callId = "call-1", emergencyStopBus = refusal.bus,
        )).errorCode)

        val stopped = setup()
        stopped.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertEquals(ToolErrorCode.CANCELLED, execute(stopped).errorCode)
        stopped.bus.reset()
        assertTrue(execute(stopped).ok)
    }

    private data class Fixture(
        val pipeline: ToolPipeline,
        val bus: EmergencyStopBus,
        val binding: HighRiskApprovalBinding,
        val credential: HighRiskApprovalCredential,
    )
}
