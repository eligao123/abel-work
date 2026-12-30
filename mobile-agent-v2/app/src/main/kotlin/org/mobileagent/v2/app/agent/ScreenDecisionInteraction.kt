package org.mobileagent.v2.app.agent

import java.text.Normalizer
import java.util.Locale
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.PaymentAuthSurfaceDetector
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionAdvisor
import org.mobileagent.v2.app.agent.contracts.ScreenDecisionProposal
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.WindowSecurityState

internal class ScreenDecisionInteraction(
    private val advisor: ScreenDecisionAdvisor,
    private val worldModel: WorldModelHook,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val firewall = DehydrationFirewall()
    private val gate1 = Gate1TaintScanner()
    @Volatile private var lastStateHash: String? = null
    @Volatile private var lastAction: String? = null

    fun prepare(
        request: Mode1InterventionRequest.Clarification,
        capture: Mode1Capture,
        habitHints: () -> List<String>,
    ): Pending? {
        val surface = capture.surface
        if (request.step == 0 || request.targetPackage != surface.packageName || !canUse(capture)) return null
        val requestedLabels = request.options.map(::normalize).filter(String::isNotEmpty).toSet()
        val question = normalize(request.question)
        val candidates = surface.nodes.filter { node ->
            if (node.sensitive || !node.enabled) return@filter false
            val label = normalize(node.text?.takeIf(String::isNotBlank) ?: node.contentDescription.orEmpty())
            if (requestedLabels.isEmpty()) label.length > 1 && label in question else label in requestedLabels
        }
        if (candidates.size < 2) return null
        val dehydrated = firewall.dehydrate(surface.copy(nodes = candidates))
        val labels = dehydrated.nodes.mapNotNull { it.text?.takeIf(String::isNotBlank) ?: it.contentDescription }
        val stateHash = surface.surfaceFingerprint
        val advice = runCatching {
            worldModel.advise(stateHash, labels, lastStateHash, lastAction)
        }.getOrNull()
        val proposal = advisor.propose(dehydrated.payload, habitHints(), advice) ?: return null
        val optionLabels = proposal.options.map { it.label }
        val normalizedOptions = optionLabels.map(::normalize)
        // Preserve the original clarification if any of its choices cannot be grounded on this screen.
        if (normalizedOptions.distinct().size != optionLabels.size ||
            (requestedLabels.isNotEmpty() && normalizedOptions.toSet() != requestedLabels)
        ) return null
        return Pending(request.copy(options = optionLabels), proposal, stateHash, advice)
    }

    inner class Pending(
        val request: Mode1InterventionRequest.Clarification,
        val proposal: ScreenDecisionProposal,
        private val stateHash: String,
        private val advice: WorldModelAdvice? = null,
    ) {
        fun voiceAnswer(text: String): Mode1InterventionDecision.ClarificationAnswer? {
            val normalized = normalize(text)
            val choice = normalized.removePrefix("我").removePrefix("选择").removePrefix("选").trim()
            val indexText = ordinal.matchEntire(choice)?.groupValues?.get(1)
            val index = indexText?.toIntOrNull() ?: chineseNumbers[indexText]
            val option = proposal.options.singleOrNull { normalize(it.label) == normalized }
                ?: proposal.options.singleOrNull { normalize(it.label) == choice }
                ?: proposal.options.singleOrNull { it.index == index }
                ?: proposal.options.singleOrNull { normalized in affirmations && it.index == proposal.recommendedIndex }
                ?: return null
            return Mode1InterventionDecision.ClarificationAnswer(option.label)
        }

        fun accepted(decision: Mode1InterventionDecision): ((Mode1Capture?) -> Unit)? {
            val answer = (decision as? Mode1InterventionDecision.ClarificationAnswer)?.answer ?: return null
            val option = proposal.options.singleOrNull { normalize(it.label) == normalize(answer) } ?: return null
            val timestampMs = nowMs()
            return { next ->
                val nextSurface = next?.surface
                val nextProtected = nextSurface != null && (
                    nextSurface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
                        PaymentAuthSurfaceDetector.detectAuthSurface(nextSurface, inPaymentFlow = false) != null
                    )
                val nextUsable = next != null && !nextProtected && canUse(next)
                val nextHash = if (nextUsable) nextSurface!!.surfaceFingerprint else ""
                // Unknown next screens are never labelled NO_CHANGE.
                val surfaceChanged = when {
                    next == null || nextProtected || !nextUsable -> true
                    else -> nextSurface!!.surfaceFingerprint != stateHash
                }
                val riskTag = if (nextProtected) {
                    TransitionRisk.HIGH_RISK_GATE2
                } else {
                    advice?.predictedRisk ?: TransitionRisk.LOW
                }
                lastStateHash = stateHash
                lastAction = option.label
                runCatching {
                    worldModel.recordDecision(
                        CasDecisionTriple(
                            stateHash = stateHash,
                            userAction = option.label,
                            deltaNextStateHash = nextHash,
                            timestampMs = timestampMs,
                            riskTag = riskTag,
                            surfaceChanged = surfaceChanged,
                        ),
                    )
                }
            }
        }
    }

    private fun canUse(capture: Mode1Capture): Boolean =
        capture.surface.effectiveWindowSecurityState != WindowSecurityState.SUSPECTED_PROTECTED &&
            PaymentAuthSurfaceDetector.detectAuthSurface(capture.surface, inPaymentFlow = false) == null &&
            gate1.scan(capture.surface, capture.rawTextBytes).slowBrainInvocationsAllowed

    private fun normalize(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFKC).trim()
            .trimEnd('。', '!', '?', ',', '、', '.').lowercase(Locale.ROOT)

    private companion object {
        val ordinal = Regex("(?:第)?\\s*([1-4一二三四两])\\s*(?:个|项|号)?")
        val chineseNumbers = mapOf("一" to 1, "二" to 2, "两" to 2, "三" to 3, "四" to 4)
        val affirmations = setOf("是", "好", "可以", "按习惯", "就这样", "确认")
    }
}
