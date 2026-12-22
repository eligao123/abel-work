package org.mobileagent.v2.app.variant

import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.Clock
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * Model-pool-backed Stage 1 fast router targeting [ModelRoleSlot.FAST_ROUTER].
 * Strictly enforces a 4-6s timeout, validates JSON via [StrictJsonCodec] + [MarsVariantManifestCodec.decodeAdHocSafe],
 * and silently degrades to [VariantFastRouterOutcome.Unavailable] on any timeout, error, or malformed output.
 */
class ModelPoolVariantFastRouterClient(
    private val poolProvider: () -> ModelPoolConfig,
    private val modelPoolRouter: ModelPoolRouter,
    private val clock: Clock,
    private val emergencyKilled: () -> Boolean = { false },
    private val invokeProfile: (
        profile: ModelPoolProfile,
        systemPrompt: String,
        userData: String,
        timeoutMs: Long,
    ) -> String = { profile, systemPrompt, userData, timeoutMs ->
        val timeoutNanos = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val brain = HttpsCloudSlowBrain(
            endpointUrl = profile.baseUrl,
            model = profile.model,
            apiKey = requireNotNull(profile.apiKey),
            clock = clock,
            emergencyKilled = emergencyKilled,
            maxCallTimeoutNanos = timeoutNanos,
        )
        brain.completeStructuredReadOnly(systemPrompt, userData, timeoutNanos).text
    },
) : VariantFastRouterClient {

    override fun synthesizeAdHoc(request: VariantFastRouterRequest): VariantFastRouterOutcome {
        val startedAtNanos = clock.monotonicNanos()
        fun elapsedMs(): Long = ((clock.monotonicNanos() - startedAtNanos).coerceAtLeast(0L) / 1_000_000L)

        if (emergencyKilled()) {
            return VariantFastRouterOutcome.Unavailable("FAST_ROUTER_KILLED")
        }
        if (Gate1TaintScanner.containsTaint(request.userInput) || VariantSecretGuard.containsSecret(request.userInput)) {
            return VariantFastRouterOutcome.StayGeneral
        }

        val effectiveTimeoutMs = request.timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val systemPrompt = buildSystemPrompt(request.allowedReadOnlyTools, request.existingVariantIds)
        val userData = buildUserPayload(request)

        return try {
            val pool = poolProvider()
            val execution = modelPoolRouter.execute(
                pool = pool,
                slot = ModelRoleSlot.FAST_ROUTER,
                requiresTools = false,
                requiresVision = false,
                emergencyKilled = emergencyKilled,
            ) { profile ->
                val profileTimeoutMs = minOf(effectiveTimeoutMs, profile.timeoutSeconds * 1_000L)
                    .coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
                invokeProfile(profile, systemPrompt, userData, profileTimeoutMs)
            }
            parseOutcome(execution.value, request.existingVariantIds).also { outcome ->
                if (outcome is VariantFastRouterOutcome.Unavailable) {
                    MarsDiagLog.variantFastRouterDegraded(outcome.reasonCode, elapsedMs())
                }
            }
        } catch (error: Throwable) {
            val reason = when {
                error is InterruptedException || emergencyKilled() -> "FAST_ROUTER_INTERRUPTED"
                error is ModelPoolExhaustedException -> "FAST_ROUTER_POOL_UNAVAILABLE"
                generateSequence(error) { it.cause }.take(6).any { it is SocketTimeoutException } -> "FAST_ROUTER_TIMEOUT"
                else -> "FAST_ROUTER_ERROR"
            }
            MarsDiagLog.variantFastRouterDegraded(reason, elapsedMs())
            VariantFastRouterOutcome.Unavailable(reason)
        }
    }

    private fun parseOutcome(
        rawText: String,
        existingVariantIds: Set<String>,
    ): VariantFastRouterOutcome {
        val stripped = stripOptionalJsonFence(rawText).trim()
        if (stripped.isEmpty()) return VariantFastRouterOutcome.Unavailable("FAST_ROUTER_EMPTY")
        if (VariantSecretGuard.containsSecret(stripped) || Gate1TaintScanner.containsTaint(stripped)) {
            return VariantFastRouterOutcome.Unavailable("FAST_ROUTER_REJECTED_CONTENT")
        }
        val obj = runCatching { STRICT_CODEC.parseObject(stripped) }.getOrNull()
            ?: return VariantFastRouterOutcome.Unavailable("FAST_ROUTER_MALFORMED_JSON")

        if (obj["stayGeneral"] == true) {
            return VariantFastRouterOutcome.StayGeneral
        }

        return runCatching {
            MarsVariantManifestCodec.decodeAdHocSafe(stripped, existingVariantIds)
            VariantFastRouterOutcome.CandidateJson(stripped)
        }.getOrElse {
            VariantFastRouterOutcome.Unavailable("FAST_ROUTER_INVALID_SCHEMA")
        }
    }

    private fun buildSystemPrompt(
        allowedReadOnlyTools: Set<String>,
        existingVariantIds: Set<String>,
    ): String {
        val allowed = allowedReadOnlyTools.sorted().joinToString(", ")
        val reserved = existingVariantIds.sorted().take(24).joinToString(", ")
        return """
            你是 Mars 的任务变种极速路由器。仅返回一段合法 JSON，不要输出任何额外解释或 Markdown。
            若无需专精或仅属普通对话，返回 {"stayGeneral":true}。
            否则合成一个严格只读的瞬时变种 JSON，字段仅限：
            variantId(小写字母数字连字符,不可与已有ID重复:$reserved),
            displayBadge(<=12字中文标签),
            origin("ad_hoc"),
            routingHints(1-5条短关键词),
            modelSlot("default_chat"|"long_writing"|"tool_reliable"|"multilingual_audio"),
            reasoningEffort("DEFAULT"|"LOW"|"MEDIUM"),
            allowedTools(仅可从[$allowed]中按需选取,不需要则[]),
            maxRiskCap("read_only"),
            memoryNamespace("ns_"+小写下划线),
            promptOverlay(<=240字专业指令覆盖,不得含凭据)。
        """.trimIndent()
    }

    private fun buildUserPayload(request: VariantFastRouterRequest): String {
        val summary = request.context.activeContextSummary?.take(120).orEmpty()
        return StrictJsonCodec.encode(
            linkedMapOf<String, Any?>(
                "userInput" to request.userInput.take(360),
                "activeEdgePreset" to request.context.activeEdgePreset?.name,
                "contextSummary" to summary.ifBlank { null },
            ),
        )
    }

    private fun stripOptionalJsonFence(raw: String): String {
        val trimmed = raw.trim()
        val match = FENCE_REGEX.find(trimmed)
        return match?.groupValues?.getOrNull(1)?.trim() ?: trimmed
    }

    companion object {
        const val MIN_TIMEOUT_MS = 4_000L
        const val MAX_TIMEOUT_MS = 6_000L
        private val STRICT_CODEC = StrictJsonCodec(
            maxDepth = 12,
            rejectDuplicateKeys = true,
            rejectUnescapedControls = true,
        )
        private val FENCE_REGEX = Regex("""```(?:[ \t]*json)?\s*(\{[\s\S]*\})\s*```""", RegexOption.IGNORE_CASE)
    }
}
