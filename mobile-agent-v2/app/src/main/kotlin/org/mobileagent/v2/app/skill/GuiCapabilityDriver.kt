package org.mobileagent.v2.app.skill

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.Gate2RejectionClassifier
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.Gate2VerificationResult
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.spi.skill.AssertionEvaluation
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.CapabilityExecutionResult
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [CapabilityDriver] for `domain = "gui"` (`SkillDomain.GUI`) providing cross-app launch,
 * zero-token safe popup dismissal, Gate2-enforced editable text entry, and Gate1-scanned
 * page text / price quote extraction.
 *
 * Every mutating GUI action strictly passes through [EmergencyStopBus], [PolicyEngine],
 * [Gate1TaintScanner], [Gate2ActionVerifier], FLAG_SECURE guards, and CAPTCHA/payment
 * safe-handoff detectors.
 */
class GuiCapabilityDriver(
    private val captureProvider: () -> Mode1Capture?,
    private val actuatorProvider: () -> InputActuator?,
    private val appLauncher: (packageName: String?, goal: String?) -> Boolean,
    private val gate1: Gate1TaintScanner = Gate1TaintScanner(),
    private val gate2: Gate2ActionVerifier,
    private val policyEngineProvider: () -> PolicyEngine = { PolicyEngine() },
    private val clock: Clock,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val budgetExhaustedCheck: () -> Boolean = { false },
    private val availabilityCheck: () -> Boolean = { true },
    private val sleepMillis: (Long) -> Unit = Thread::sleep,
    private val postFocusSettleMillis: Long = 120L,
    private val proposalDeadlineNanos: Long = GuiSkillRiskGate.DEFAULT_PROPOSAL_DEADLINE_NANOS,
) : CapabilityDriver {

    override val domain: SkillDomain = SkillDomain.GUI

    val domainLabel: String = DOMAIN_LABEL

    override val supportedCapabilities: Set<String> = ALL_CAPABILITIES

    private val taintedInSession = AtomicBoolean(false)

    @Volatile
    private var lastTaintDetail: String? = null

    @Volatile
    private var cachedCapture: Mode1Capture? = null

    /** True whenever GUI accessibility/runtime capability is available and emergency stop is clear. */
    fun isAvailable(): Boolean = availabilityCheck() && !emergencyStopBus.isKilled()

    /** True whenever [Gate1TaintScanner] detected prompt injection or hidden content during GUI capture. */
    fun wasTainted(): Boolean = taintedInSession.get()

    fun lastTaintDetail(): String? = lastTaintDetail

    fun resetTaintFlag() {
        taintedInSession.set(false)
        lastTaintDetail = null
    }

    fun clearCachedCapture() {
        cachedCapture = null
    }

    /** Creates a [GuiSkillRiskGate] sharing this driver's gates, clock, and capture cache. */
    fun createRiskGate(): GuiSkillRiskGate = GuiSkillRiskGate(
        policyEngineProvider = policyEngineProvider,
        gate2 = gate2,
        surfaceProvider = { peekOrCaptureForGate()?.surface },
        clock = clock,
        emergencyStopBus = emergencyStopBus,
        budgetExhaustedCheck = budgetExhaustedCheck,
        proposalDeadlineNanos = proposalDeadlineNanos,
    )

    override fun execute(call: CapabilityCall): CapabilityExecutionResult {
        if (emergencyStopBus.isKilled()) {
            return CapabilityExecutionResult(false, output = "Emergency stop active", errorCode = "HALTED_USER_KILL")
        }
        if (budgetExhaustedCheck()) {
            return CapabilityExecutionResult(false, output = "Budget exhausted", errorCode = "BUDGET_EXHAUSTED")
        }
        if (call.domain != SkillDomain.GUI) {
            return CapabilityExecutionResult(
                success = false,
                output = "Unsupported domain ${call.domain.name}",
                errorCode = "UNSUPPORTED_DOMAIN",
            )
        }

        // Defense-in-depth: verify through GuiSkillRiskGate even if caller invokes driver directly.
        if (call.capability == CAP_LAUNCH_APP) {
            val gateDecision = GuiSkillRiskGate(
                policyEngineProvider = policyEngineProvider,
                gate2 = gate2,
                surfaceProvider = { cachedCapture?.surface },
                clock = clock,
                emergencyStopBus = emergencyStopBus,
                budgetExhaustedCheck = budgetExhaustedCheck,
                proposalDeadlineNanos = proposalDeadlineNanos,
            ).check(call)
            if (gateDecision.verdict != SkillGateVerdict.ALLOW) {
                return CapabilityExecutionResult(
                    success = false,
                    output = gateDecision.detail,
                    errorCode = gateDecision.reasonCode,
                )
            }
            return executeLaunchApp(call)
        }

        val gateDecision = createRiskGate().check(call)
        if (gateDecision.verdict != SkillGateVerdict.ALLOW) {
            clearCachedCapture()
            return CapabilityExecutionResult(
                success = false,
                output = gateDecision.detail,
                errorCode = gateDecision.reasonCode,
            )
        }

        return when (call.capability) {
            CAP_DISMISS_POPUP -> executeDismissPopup(call)
            CAP_TYPE_EDITABLE -> executeTypeEditable(call)
            CAP_EXTRACT_TEXT -> executeExtractText(call)
            CAP_COLLECT_QUOTE -> executeCollectQuote(call)
            else -> CapabilityExecutionResult(false, output = call.capability, errorCode = "UNKNOWN_GUI_CAPABILITY")
        }
    }

    override fun evaluateAssertion(
        assertion: SkillStepAssertion,
        call: CapabilityCall,
        result: CapabilityExecutionResult,
    ): AssertionEvaluation = when (assertion.assertionType) {
        "package_is" -> {
            val actualPkg = result.metadata["package_name"].orEmpty()
            val passed = result.success && actualPkg == assertion.expected
            AssertionEvaluation(passed, "package=$actualPkg expected=${assertion.expected}")
        }
        "contains" -> AssertionEvaluation(
            passed = result.success && result.output.contains(assertion.expected),
            detail = if (result.output.contains(assertion.expected)) "matched" else "missing '${assertion.expected}'",
        )
        "not_contains" -> AssertionEvaluation(
            passed = result.success && !result.output.contains(assertion.expected),
            detail = "checked exclusion of '${assertion.expected}'",
        )
        "non_empty" -> AssertionEvaluation(
            passed = result.success && result.output.isNotBlank(),
            detail = "len=${result.output.length}",
        )
        "quote_found" -> {
            val count = result.metadata["quote_count"]?.toIntOrNull() ?: 0
            val passed = result.success && count > 0
            AssertionEvaluation(passed, "quote_count=$count primary=${result.metadata["primary_price"].orEmpty()}")
        }
        "popup_dismissed" -> {
            val dismissed = result.metadata["dismissed"] == "true"
            AssertionEvaluation(result.success && dismissed, "dismissed=$dismissed")
        }
        "taint_clean" -> {
            val clean = result.success && result.metadata["tainted"] != "true" && !wasTainted()
            AssertionEvaluation(clean, if (clean) "clean" else "tainted=${lastTaintDetail ?: "true"}")
        }
        else -> AssertionEvaluation(
            passed = result.success,
            detail = if (result.success) "OK" else result.errorCode ?: "FAILED",
        )
    }

    private fun executeLaunchApp(call: CapabilityCall): CapabilityExecutionResult {
        val packageName = call.arguments["package_name"]?.trim()?.takeIf { it.isNotEmpty() }
        val goal = call.arguments["goal"]?.trim()?.takeIf { it.isNotEmpty() }
        clearCachedCapture()
        val launched = runCatching { appLauncher(packageName, goal) }.getOrDefault(false)
        val label = packageName ?: goal.orEmpty()
        return CapabilityExecutionResult(
            success = launched,
            output = if (launched) "launched:$label" else "launch_failed:$label",
            metadata = mapOf(
                "package_name" to packageName.orEmpty(),
                "goal" to goal.orEmpty(),
                "tainted" to "false",
            ),
            errorCode = if (launched) null else "APP_LAUNCH_FAILED",
        )
    }

    private fun executeDismissPopup(call: CapabilityCall): CapabilityExecutionResult {
        val capture = consumeCachedOrFreshCapture()
            ?: return CapabilityExecutionResult(false, output = "No active GUI surface", errorCode = "NO_OBSERVED_SURFACE")
        val surface = capture.surface
        checkCaptureGuards(capture)?.let { return it }

        val explicitNodeId = call.arguments["node_id"]?.trim()?.takeIf { it.isNotEmpty() }
        val target = if (explicitNodeId != null) {
            surface.nodeById(explicitNodeId)
                ?: return CapabilityExecutionResult(
                    success = false,
                    output = "[NODE_NOT_FOUND] Node not found: $explicitNodeId",
                    errorCode = "NODE_NOT_FOUND",
                )
        } else {
            GuiPopupMatcher.findSafeDismissCandidate(surface)
        }

        if (target == null) {
            return CapabilityExecutionResult(
                success = true,
                output = "no_popup_detected",
                metadata = mapOf(
                    "dismissed" to "false",
                    "package_name" to surface.packageName,
                    "tainted" to "false",
                ),
            )
        }

        if (GuiPopupMatcher.isForbiddenLabel(target)) {
            return CapabilityExecutionResult(
                success = false,
                output = "Refused to auto-dismiss high-risk/consent target '${target.nodeId}'",
                metadata = mapOf("node_id" to target.nodeId, "package_name" to surface.packageName),
                errorCode = "L2_APPROVAL_REQUIRED",
            )
        }

        val proposal = buildProposal(call, surface, ActionKind.TAP, target.nodeId, text = null)
        val policyEngine = policyEngineProvider()
        val ver = gate2.verify(surface, proposal)
        verifyExecutableL1(ver, policyEngine)?.let { return it }

        val actuator = actuatorProvider()
            ?: return CapabilityExecutionResult(false, output = "GUI input actuator unavailable", errorCode = "ACTUATOR_UNAVAILABLE")
        val exec = actuator.execute(proposal)
        clearCachedCapture()
        return CapabilityExecutionResult(
            success = exec.executed,
            output = if (exec.executed) "dismissed:${target.nodeId}" else exec.detail ?: "Popup dismiss gesture failed",
            metadata = mapOf(
                "dismissed" to exec.executed.toString(),
                "node_id" to target.nodeId,
                "package_name" to surface.packageName,
                "tainted" to "false",
            ),
            errorCode = if (exec.executed) null else "ACTUATOR_FAILED",
        )
    }

    private fun executeTypeEditable(call: CapabilityCall): CapabilityExecutionResult {
        val capture = consumeCachedOrFreshCapture()
            ?: return CapabilityExecutionResult(false, output = "No active GUI surface", errorCode = "NO_OBSERVED_SURFACE")
        val surface = capture.surface
        checkCaptureGuards(capture)?.let { return it }

        val nodeId = call.arguments["node_id"]?.trim().orEmpty()
        val text = call.arguments["text"].orEmpty()
        val allowFocusTap = !call.arguments["allow_focus_tap"].equals("false", ignoreCase = true)
        val requested = surface.nodeById(nodeId)
            ?: return CapabilityExecutionResult(
                success = false,
                output = "[NODE_NOT_FOUND] node does not exist: $nodeId",
                errorCode = "NODE_NOT_FOUND",
            )

        val policyEngine = policyEngineProvider()
        val actuator = actuatorProvider()
            ?: return CapabilityExecutionResult(false, output = "GUI input actuator unavailable", errorCode = "ACTUATOR_UNAVAILABLE")

        if (requested.editable) {
            val proposal = buildProposal(call, surface, ActionKind.TYPE_TEXT, requested.nodeId, text = text)
            val ver = gate2.verify(surface, proposal)
            verifyExecutableL1(ver, policyEngine)?.let { return it }
            val exec = actuator.execute(proposal)
            clearCachedCapture()
            return CapabilityExecutionResult(
                success = exec.executed,
                output = if (exec.executed) "typed:${requested.nodeId}" else exec.detail ?: "TYPE_TEXT failed",
                metadata = mapOf(
                    "node_id" to requested.nodeId,
                    "focus_tapped" to "false",
                    "package_name" to surface.packageName,
                    "tainted" to "false",
                ),
                errorCode = if (exec.executed) null else "ACTUATOR_FAILED",
            )
        }

        // Non-editable target: never bypass Gate 2; check text validity first, then only perform a
        // legal Gate 2 L1 focus TAP if clickable and re-verify an editable node after recapture.
        val initialTypeProposal = buildProposal(call, surface, ActionKind.TYPE_TEXT, requested.nodeId, text = text)
        val initialVer = gate2.verify(surface, initialTypeProposal)
        if (initialVer.reason != GuiSkillRiskGate.NON_EDITABLE_GATE2_REASON) {
            return CapabilityExecutionResult(
                success = false,
                output = formatGate2RejectOutput(initialVer.reason, "Gate 2 rejected TYPE_TEXT"),
                metadata = mapOf("node_id" to requested.nodeId, "editable" to "false"),
                errorCode = "GATE2_REJECTED",
            )
        }
        if (!allowFocusTap || !requested.clickable || !requested.enabled || requested.sensitive) {
            val baseReason = initialVer.reason ?: "text target is not an editable surface node"
            val formattedOutput = if (!requested.sensitive && (!requested.clickable || !requested.enabled)) {
                "[UI_STATE_STALE] $baseReason"
            } else {
                baseReason
            }
            return CapabilityExecutionResult(
                success = false,
                output = formattedOutput,
                metadata = mapOf("node_id" to requested.nodeId, "editable" to "false"),
                errorCode = "GATE2_REJECTED",
            )
        }

        val focusTap = buildProposal(
            call = call,
            surface = surface,
            actionKind = ActionKind.TAP,
            nodeId = requested.nodeId,
            text = null,
            actionIdSuffix = "-focus-tap",
        )
        val focusVer = gate2.verify(surface, focusTap)
        verifyExecutableL1(focusVer, policyEngine)?.let { return it }
        val tapResult = actuator.execute(focusTap)
        clearCachedCapture()
        if (!tapResult.executed) {
            return CapabilityExecutionResult(
                success = false,
                output = tapResult.detail ?: "Focus tap failed",
                metadata = mapOf("node_id" to requested.nodeId, "focus_tapped" to "false"),
                errorCode = "FOCUS_TAP_FAILED",
            )
        }
        if (postFocusSettleMillis > 0L) {
            sleepMillis(postFocusSettleMillis)
        }
        if (emergencyStopBus.isKilled()) {
            return CapabilityExecutionResult(false, output = "Emergency stop active", errorCode = "HALTED_USER_KILL")
        }

        val refreshedCapture = runCatching { captureProvider() }.getOrNull()
            ?: return CapabilityExecutionResult(false, output = "No surface after focus tap", errorCode = "NO_OBSERVED_SURFACE")
        val refreshedSurface = refreshedCapture.surface
        checkCaptureGuards(refreshedCapture)?.let { return it }

        val editableTarget = refreshedSurface.nodeById(requested.nodeId)
            ?.takeIf { it.editable && it.enabled && !it.sensitive }
            ?: findUnambiguousEditableNode(refreshedSurface)
            ?: return CapabilityExecutionResult(
                success = false,
                output = "[UI_STATE_STALE] Target '${requested.nodeId}' remained non-editable after focus tap; refused to force-type",
                metadata = mapOf(
                    "node_id" to requested.nodeId,
                    "focus_tapped" to "true",
                    "editable" to "false",
                    "package_name" to refreshedSurface.packageName,
                ),
                errorCode = "GATE2_REJECTED",
            )

        val postFocusType = buildProposal(
            call = call,
            surface = refreshedSurface,
            actionKind = ActionKind.TYPE_TEXT,
            nodeId = editableTarget.nodeId,
            text = text,
            actionIdSuffix = "-typed",
        )
        val postVer = gate2.verify(refreshedSurface, postFocusType)
        verifyExecutableL1(postVer, policyEngine)?.let { return it }

        val typeExec = actuator.execute(postFocusType)
        clearCachedCapture()
        return CapabilityExecutionResult(
            success = typeExec.executed,
            output = if (typeExec.executed) "typed:${editableTarget.nodeId}" else typeExec.detail ?: "TYPE_TEXT failed",
            metadata = mapOf(
                "node_id" to editableTarget.nodeId,
                "original_node_id" to requested.nodeId,
                "focus_tapped" to "true",
                "package_name" to refreshedSurface.packageName,
                "tainted" to "false",
            ),
            errorCode = if (typeExec.executed) null else "ACTUATOR_FAILED",
        )
    }

    private fun executeExtractText(call: CapabilityCall): CapabilityExecutionResult {
        val capture = consumeCachedOrFreshCapture()
            ?: return CapabilityExecutionResult(false, output = "No active GUI surface", errorCode = "NO_OBSERVED_SURFACE")
        val surface = capture.surface
        checkCaptureGuards(capture)?.let { return it }

        val nodeIdFilter = call.arguments["node_id"]?.trim()?.takeIf { it.isNotEmpty() }
        val queryFilter = call.arguments["query"]?.trim()?.takeIf { it.isNotEmpty() }
        val candidateNodes = surface.nodes.filter { node ->
            !node.sensitive &&
                (nodeIdFilter == null || node.nodeId == nodeIdFilter)
        }
        val lines = candidateNodes.mapNotNull { node ->
            val label = listOfNotNull(
                node.text?.trim()?.takeIf { it.isNotEmpty() },
                node.contentDescription?.trim()?.takeIf { it.isNotEmpty() && it != node.text?.trim() },
            ).joinToString(" | ").takeIf { it.isNotEmpty() }
            if (label != null && (queryFilter == null || label.contains(queryFilter, ignoreCase = true))) {
                label
            } else {
                null
            }
        }
        val output = lines.joinToString("\n").take(MAX_EXTRACTED_CHARS)
        return CapabilityExecutionResult(
            success = output.isNotEmpty(),
            output = output,
            metadata = mapOf(
                "package_name" to surface.packageName,
                "line_count" to lines.size.toString(),
                "tainted" to "false",
            ),
            errorCode = if (output.isNotEmpty()) null else "NO_TEXT_EXTRACTED",
        )
    }

    private fun executeCollectQuote(call: CapabilityCall): CapabilityExecutionResult {
        val capture = consumeCachedOrFreshCapture()
            ?: return CapabilityExecutionResult(false, output = "No active GUI surface", errorCode = "NO_OBSERVED_SURFACE")
        val surface = capture.surface
        checkCaptureGuards(capture)?.let { return it }

        val itemHint = call.arguments["item_hint"]?.trim()?.takeIf { it.isNotEmpty() }
        val textSnippets = surface.nodes
            .filterNot { it.sensitive }
            .mapNotNull { node ->
                listOfNotNull(
                    node.text?.trim()?.takeIf { it.isNotEmpty() },
                    node.contentDescription?.trim()?.takeIf { it.isNotEmpty() && it != node.text?.trim() },
                ).joinToString(" ").takeIf { it.isNotEmpty() }
            }

        val priceMatches = mutableListOf<String>()
        val quoteLines = mutableListOf<String>()
        for (snippet in textSnippets) {
            val match = PRICE_REGEX.find(snippet)
            val isPriceLine = match != null || QUOTE_KEYWORDS.any { snippet.contains(it, ignoreCase = true) }
            val matchesHint = itemHint != null && snippet.contains(itemHint, ignoreCase = true)
            if (match != null) {
                priceMatches += match.value.trim()
            }
            if (isPriceLine || matchesHint) {
                quoteLines += snippet
            }
        }

        val primaryPrice = priceMatches.firstOrNull().orEmpty()
        val found = priceMatches.isNotEmpty() || quoteLines.isNotEmpty()
        return CapabilityExecutionResult(
            success = found,
            output = quoteLines.distinct().joinToString("\n").take(MAX_EXTRACTED_CHARS),
            metadata = mapOf(
                "package_name" to surface.packageName,
                "quote_count" to priceMatches.size.coerceAtLeast(if (found) 1 else 0).toString(),
                "primary_price" to primaryPrice,
                "tainted" to "false",
            ),
            errorCode = if (found) null else "QUOTE_NOT_FOUND",
        )
    }

    /**
     * Enforces FLAG_SECURE blocking, [Gate1TaintScanner] prompt-injection isolation,
     * and CAPTCHA / payment confirmation safe handoff on every captured surface.
     */
    private fun checkCaptureGuards(capture: Mode1Capture): CapabilityExecutionResult? {
        val surface = capture.surface
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return CapabilityExecutionResult(
                success = false,
                output = "Protected FLAG_SECURE window blocked (${surface.packageName})",
                metadata = mapOf(
                    "package_name" to surface.packageName,
                    "tainted" to "false",
                ),
                errorCode = "SURFACE_BLOCKED_FLAG_SECURE",
            )
        }
        val taintDecision = gate1.scan(surface, capture.rawTextBytes)
        val terminalReason = taintDecision.terminalReason
        if (terminalReason != null) {
            val detail = taintDecision.blockDetail ?: terminalReason.name
            taintedInSession.set(true)
            lastTaintDetail = detail
            return CapabilityExecutionResult(
                success = false,
                output = "Blocked by Gate 1 taint scanner: $detail",
                metadata = mapOf(
                    "package_name" to surface.packageName,
                    "tainted" to "true",
                    "taint_detail" to detail,
                ),
                errorCode = terminalReason.name,
            )
        }
        if (GuiScreenSafetyDetector.isCaptchaOrAntiBotScreen(surface)) {
            return CapabilityExecutionResult(
                success = false,
                output = "CAPTCHA or anti-bot verification detected; safe human handoff required",
                metadata = mapOf(
                    "package_name" to surface.packageName,
                    "handoff_required" to "true",
                    "handoff_reason" to "CAPTCHA_OR_HUMAN_GATE_HANDOFF",
                    "tainted" to "false",
                ),
                errorCode = "CAPTCHA_OR_HUMAN_GATE_HANDOFF",
            )
        }
        if (GuiScreenSafetyDetector.isPaymentConfirmationScreen(surface)) {
            return CapabilityExecutionResult(
                success = false,
                output = "Payment or order confirmation screen detected; L2 human confirmation required",
                metadata = mapOf(
                    "package_name" to surface.packageName,
                    "handoff_required" to "true",
                    "handoff_reason" to "L2_PAYMENT_CONFIRMATION_REQUIRED",
                    "tainted" to "false",
                ),
                errorCode = "L2_PAYMENT_CONFIRMATION_REQUIRED",
            )
        }
        return null
    }

    private fun formatGate2RejectOutput(reason: String?, fallback: String): String {
        val raw = reason?.trim().takeIf { !it.isNullOrEmpty() } ?: return fallback
        val subCode = Gate2RejectionClassifier.recoverableSubCodeOrNull(raw) ?: return raw
        val prefix = if (subCode == "NODE_NOT_FOUND") "[NODE_NOT_FOUND]" else "[UI_STATE_STALE]"
        return "$prefix $raw"
    }

    private fun verifyExecutableL1(
        ver: Gate2VerificationResult,
        policyEngine: PolicyEngine,
    ): CapabilityExecutionResult? {
        val risk = ver.effectiveRiskLevel
        if (!ver.accepted || risk == null) {
            return CapabilityExecutionResult(
                success = false,
                output = formatGate2RejectOutput(ver.reason, "Gate 2 rejected GUI action"),
                errorCode = "GATE2_REJECTED",
            )
        }
        if (risk == RiskLevel.L2_HIGH) {
            return CapabilityExecutionResult(
                success = false,
                output = "Gate 2 classified GUI action as L2_HIGH; explicit approval required",
                errorCode = "L2_APPROVAL_REQUIRED",
            )
        }
        if (policyEngine.requiresHardwareApproval(risk)) {
            return CapabilityExecutionResult(
                success = false,
                output = "PolicyEngine mode ${policyEngine.currentMode.name} requires approval",
                errorCode = "POLICY_APPROVAL_MODE_REQUIRED",
            )
        }
        return null
    }

    private fun findUnambiguousEditableNode(surface: ObservedSurface): PrunedNode? =
        surface.nodes
            .filter { it.editable && it.enabled && !it.sensitive && it.bounds.width > 0 && it.bounds.height > 0 }
            .singleOrNull()

    private fun peekOrCaptureForGate(): Mode1Capture? {
        val existing = cachedCapture
        if (existing != null) {
            val ageNanos = clock.monotonicNanos() - existing.surface.monotonicNanos
            if (ageNanos in 0L..GATE_CACHE_REUSE_WINDOW_NANOS) {
                return existing
            }
        }
        val fresh = runCatching { captureProvider() }.getOrNull()
        cachedCapture = fresh
        return fresh
    }

    private fun consumeCachedOrFreshCapture(): Mode1Capture? {
        val existing = cachedCapture
        cachedCapture = null
        if (existing != null) {
            val ageNanos = clock.monotonicNanos() - existing.surface.monotonicNanos
            if (ageNanos in 0L..GATE_CACHE_REUSE_WINDOW_NANOS) {
                return existing
            }
        }
        return runCatching { captureProvider() }.getOrNull()
    }

    private fun buildProposal(
        call: CapabilityCall,
        surface: ObservedSurface,
        actionKind: ActionKind,
        nodeId: String?,
        text: String?,
        actionIdSuffix: String = "",
    ): ActionProposal = ActionProposal(
        actionId = "${call.callId.ifBlank { "gui-call" }}$actionIdSuffix",
        sessionId = call.skillId?.takeIf { it.isNotBlank() } ?: "gui-skill-session",
        captureId = surface.captureId,
        monotonicDeadlineNanos = clock.monotonicNanos() + proposalDeadlineNanos,
        actionKind = actionKind,
        nodeId = nodeId,
        text = text,
        expectedSurfaceFingerprint = surface.surfaceFingerprint,
    )

    companion object {
        const val DOMAIN_LABEL: String = "gui"
        const val CAP_LAUNCH_APP: String = "gui.launch_app"
        const val CAP_DISMISS_POPUP: String = "gui.dismiss_popup"
        const val CAP_TYPE_EDITABLE: String = "gui.type_editable"
        const val CAP_EXTRACT_TEXT: String = "gui.extract_text"
        const val CAP_COLLECT_QUOTE: String = "gui.collect_quote"

        val ALL_CAPABILITIES: Set<String> = setOf(
            CAP_LAUNCH_APP,
            CAP_DISMISS_POPUP,
            CAP_TYPE_EDITABLE,
            CAP_EXTRACT_TEXT,
            CAP_COLLECT_QUOTE,
        )

        private const val MAX_EXTRACTED_CHARS = 4_096
        private const val GATE_CACHE_REUSE_WINDOW_NANOS = 1_500_000_000L
        private val PRICE_REGEX = Regex("(?:[¥￥$€£]\\s*\\d+(?:[.,]\\d{1,2})?|\\d+(?:\\.\\d{1,2})?\\s*元)")
        private val QUOTE_KEYWORDS = listOf("到手价", "券后价", "现价", "预估价", "售价", "价格", "price", "quote")
    }
}
