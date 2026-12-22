package org.mobileagent.v2.app.tool

import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.app.DeceptiveBillingGuard

interface UiControlPort {
    fun tap(nodeId: String?, x: Int, y: Int): String
    fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long): String
    fun inputText(nodeId: String?, text: String): String
    fun navigate(destination: String): String
    fun launchApp(packageName: String): String
    fun paymentCommit(args: Map<String, Any?>): UiPaymentDecision = UiPaymentDecision(false, "Payment port is not configured")
    fun currentSurface(): ObservedSurface? = null
    fun nodeBounds(nodeId: String): RectPx? = currentSurface()?.nodeById(nodeId)?.bounds
    fun isKnownDeadPoint(x: Int, y: Int): Boolean = false
    fun isEditable(nodeId: String?): Boolean = nodeId?.let { currentSurface()?.nodeById(it)?.editable } == true
    fun withExpectedFingerprint(expectedFingerprint: String?, action: () -> String): String = action()
}

data class UiPaymentDecision(val authorized: Boolean, val detail: String, val postFingerprint: String? = null)

object UiControlTools {
    private val string = ToolParamType.STRING
    private val integer = ToolParamType.INTEGER
    private fun p(name: String, type: ToolParamType, required: Boolean = true, min: Double? = null, max: Double? = null) =
        ToolParamSpec(name, type, name.replace('_', ' '), required,
            minNumber = min ?: Int.MIN_VALUE.toDouble().takeIf { type == integer },
            maxNumber = max ?: Int.MAX_VALUE.toDouble().takeIf { type == integer })

    fun register(registry: ToolRegistry, port: UiControlPort) {
        fun register(name: String, description: String, schema: ToolSchema, sideEffect: ToolSideEffect = ToolSideEffect.UI_MUTATION,
                     approval: Boolean = false, handler: ToolHandler) = registry.register(
            ToolSpec(name, ToolCategory.UI_CONTROL, description, sideEffect, schema, supportsFingerprintCheck = true,
                requiresApproval = approval), handler)
        fun finish(name: String, action: () -> String, data: Map<String, Any?> = emptyMap(), expectedFingerprint: String? = null): ToolResult {
            if (expectedFingerprint != null && port.currentSurface()?.surfaceFingerprint != expectedFingerprint) {
                return ToolResult(false, name, ToolCategory.UI_CONTROL, "Surface fingerprint changed",
                    errorCode = ToolErrorCode.STALE_STATE, errorDetail = "Surface fingerprint changed", retryable = true)
            }
            val text = try {
                port.withExpectedFingerprint(expectedFingerprint, action)
            } catch (e: UiControlExecutionException) {
                return ToolResult(false, name, ToolCategory.UI_CONTROL, e.message.orEmpty(), data = data,
                    errorCode = e.errorCode, errorDetail = e.message, retryable = e.retryable)
            }
            val surface = port.currentSurface()
            return ToolResult(true, name, ToolCategory.UI_CONTROL, text, data = data,
                postStateFingerprint = surface?.surfaceFingerprint)
        }
        register("ui_tap", "Tap a visible UI target safely", ToolSchema(listOf(p("x", integer), p("y", integer), p("node_id", string, false)))) { args, context, cancel ->
            cancel.throwIfCancelled()
            val x = (args["x"] as Number).toInt(); val y = (args["y"] as Number).toInt(); val node = args["node_id"] as? String
            val bounds = node?.let(port::nodeBounds)
            val recovered = bounds != null && (x !in bounds.left..bounds.right || y !in bounds.top..bounds.bottom)
            val safeX = if (recovered) (bounds!!.left + bounds.right) / 2 else x
            val safeY = if (recovered) (bounds!!.top + bounds.bottom) / 2 else y
            if (port.isKnownDeadPoint(x, y) || (recovered && port.isKnownDeadPoint(safeX, safeY))) {
                throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Known dead touch point", correctionHint = "Choose a visible target center")
            }
            cancel.throwIfCancelled()
            finish("ui_tap", { port.tap(node, safeX, safeY) }, if (recovered) mapOf("recovered_target" to true) else emptyMap(), context.expectedFingerprint)
        }
        register("ui_swipe", "Swipe between visible screen points", ToolSchema(listOf(p("start_x", integer), p("start_y", integer), p("end_x", integer), p("end_y", integer), p("duration_ms", integer, false, 1.0, 5000.0)))) { a, context, c ->
            c.throwIfCancelled(); finish("ui_swipe", { port.swipe((a["start_x"] as Number).toInt(), (a["start_y"] as Number).toInt(), (a["end_x"] as Number).toInt(), (a["end_y"] as Number).toInt(), (a["duration_ms"] as? Number)?.toLong() ?: 300L) }, expectedFingerprint = context.expectedFingerprint)
        }
        register("ui_input_text", "Enter text into an editable UI field", ToolSchema(listOf(p("text", string), p("node_id", string, false)))) { a, context, c ->
            c.throwIfCancelled(); val node = a["node_id"] as? String
            if (!port.isEditable(node)) throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Target is not an editable field", correctionHint = "Select an editable field and retry")
            finish("ui_input_text", { port.inputText(node, a["text"] as String) }, expectedFingerprint = context.expectedFingerprint)
        }
        register("ui_navigate", "Use a global navigation destination", ToolSchema(listOf(p("destination", string)))) { a, context, c -> c.throwIfCancelled(); finish("ui_navigate", { port.navigate(a["destination"] as String) }, expectedFingerprint = context.expectedFingerprint) }
        register("ui_launch_app", "Launch an installed application", ToolSchema(listOf(p("package_name", string)))) { a, context, c -> c.throwIfCancelled(); finish("ui_launch_app", { port.launchApp(a["package_name"] as String) }, expectedFingerprint = context.expectedFingerprint) }
        register("ui_payment_commit", "Commit a user approved payment", ToolSchema(listOf(p("approval_ticket_id", string), p("expected_fingerprint", string))), ToolSideEffect.HIGH_RISK_COMMIT, true) { a, context, cancel ->
            cancel.throwIfCancelled()
            val ticketId = (a["approval_ticket_id"] as? String)?.trim().orEmpty()
            if (ticketId.isEmpty())
                throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Approval ticket is required")
            val surface = port.currentSurface()
            if (context.expectedFingerprint != null &&
                (context.currentFingerprintProvider?.invoke() ?: surface?.surfaceFingerprint) != context.expectedFingerprint
            ) throw ToolExecutionException(ToolErrorCode.STALE_STATE, "Checkout surface changed", retryable = true)
            if (surface != null) {
                val expectedFingerprint = a["expected_fingerprint"] as String
                if (surface.surfaceFingerprint != expectedFingerprint)
                    throw ToolExecutionException(ToolErrorCode.STALE_STATE, "Checkout surface changed", retryable = true)
                if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED || surface.isSecureFlagSuspected)
                    throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "Protected checkout surface")
                // The payment port does not expose a target, so check each visible control.
                for (target in surface.nodes + surface.localRiskNodes) {
                    if (!target.enabled || target.sensitive || target.editable ||
                        target.bounds.width == 0 || target.bounds.height == 0
                    ) continue
                    val proposal = ActionProposal(
                        actionId = "payment-commit", sessionId = context.sessionId, captureId = surface.captureId,
                        monotonicDeadlineNanos = Long.MAX_VALUE, actionKind = ActionKind.PAY, nodeId = target.nodeId,
                        xPx = target.bounds.left + target.bounds.width / 2,
                        yPx = target.bounds.top + target.bounds.height / 2,
                        expectedSurfaceFingerprint = expectedFingerprint,
                    )
                    DeceptiveBillingGuard.evaluate(surface, proposal, strictPolicy = true)?.let { risk ->
                        throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, "${DeceptiveBillingGuard.BLOCKED} · ${risk.name}")
                    }
                }
            }
            cancel.throwIfCancelled()
            val decision = port.paymentCommit(a)
            if (!decision.authorized) throw ToolExecutionException(ToolErrorCode.BLOCKED_POLICY, decision.detail)
            cancel.throwIfCancelled()
            ToolResult(true, "ui_payment_commit", ToolCategory.UI_CONTROL, "Payment commit accepted", postStateFingerprint = decision.postFingerprint ?: port.currentSurface()?.surfaceFingerprint)
        }
    }
}

class Mode1ActuatorToolBridge(
    private val pipeline: ToolPipeline,
    private val actuator: InputActuator,
    private val emergencyStopBus: org.mobileagent.v2.app.EmergencyStopBus = org.mobileagent.v2.app.EmergencyStopBus.GLOBAL,
) : InputActuator {
    init {
        if (!pipeline.registry.contains("mode1_action")) registerAdapter(pipeline.registry, actuator)
    }

    override fun execute(proposal: ActionProposal): ActionExecutionResult {
        val result = pipeline.execute("mode1_action", mapOf("proposal" to proposal), ToolCallContext(
            callId = proposal.actionId, sessionId = proposal.sessionId, expectedFingerprint = proposal.expectedSurfaceFingerprint,
            idempotencyKey = proposal.actionId,
            emergencyStopBus = emergencyStopBus,
        ))
        (result.data["propagated_halt"] as? org.mobileagent.v2.app.Mode1TaskOrchestrator.Halt)?.let { throw it }
        // Preserve the local actuator contract independently of the sanitized tool output.
        return result.data["actuator_result"] as? ActionExecutionResult
            ?: ActionExecutionResult(result.ok, result.errorDetail ?: result.output.takeIf(String::isNotEmpty))
    }

    companion object {
        fun registerAdapter(registry: ToolRegistry, actuator: InputActuator) {
            registry.register(ToolSpec("mode1_action", ToolCategory.UI_CONTROL, "Execute a gated Mode 1 action", ToolSideEffect.UI_MUTATION,
                ToolSchema(allowAdditionalParams = true),
                maxOutputChars = 512, supportsFingerprintCheck = true, defaultTimeoutMs = 30_000L), ToolHandler { args, _, cancel ->
                cancel.throwIfCancelled()
                val proposal = args["proposal"] as? ActionProposal ?: return@ToolHandler ToolResult(false, "mode1_action", ToolCategory.UI_CONTROL, "Invalid action proposal", errorCode = ToolErrorCode.INVALID_ARGS)
                val result = try {
                    actuator.execute(proposal)
                } catch (halt: org.mobileagent.v2.app.Mode1TaskOrchestrator.Halt) {
                    return@ToolHandler ToolResult(false, "mode1_action", ToolCategory.UI_CONTROL, "halted",
                        errorCode = ToolErrorCode.CANCELLED, data = mapOf("propagated_halt" to halt))
                }
                ToolResult(result.executed, "mode1_action", ToolCategory.UI_CONTROL, result.detail.orEmpty(),
                    errorCode = if (result.executed) null else ToolErrorCode.BLOCKED_POLICY,
                    data = mapOf("actuator_result" to result))
            })
        }
    }
}
