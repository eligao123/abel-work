package org.mobileagent.v2.app.cognitive
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolExecutor
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.variant.MarsSeedVariants
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantResolutionReason
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale
import kotlin.math.floor
/** Read-only progressive meta-tools: activate a catalog specialist or discover deferred tools. */
internal object ProgressiveSkillTools {
    const val TOOL_ACTIVATE_SPECIALIST = VariantToolPolicy.TOOL_ACTIVATE_SPECIALIST
    const val TOOL_DISCOVER_TOOLS = VariantToolPolicy.TOOL_DISCOVER_TOOLS
    const val MAX_REASON_CHARS = 120
    const val MAX_QUERY_CHARS = 80
    const val DEFAULT_DISCOVER_LIMIT = 4
    const val MAX_DISCOVER_LIMIT = 6
    const val MAX_STAGE2_MEMORY_CHARS = 600
    val META_TOOL_NAMES: Set<String> = setOf(TOOL_ACTIVATE_SPECIALIST, TOOL_DISCOVER_TOOLS)
    val ACTIVATE_SPECIALIST_SPEC = ChatToolSpec(
        name = TOOL_ACTIVATE_SPECIALIST,
        description = "按渐进式目录激活一个只读或受审专精，返回专精推理视角、命名空间记忆与下一步可用的精简工具集；传 variant_id=general 可随时安全回退通用态。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "variant_id" to mapOf("type" to "string", "description" to "目录中列出的专精 variantId，或 general", "maxLength" to 48),
                "reason" to mapOf("type" to "string", "description" to "可选，简短说明为何激活该专精", "maxLength" to MAX_REASON_CHARS),
            ),
            "required" to listOf("variant_id"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "用户任务匹配渐进式专精目录中的某一项时，先调用 $TOOL_ACTIVATE_SPECIALIST 激活，再使用下一跳展开的专业工具；不要臆造未列出的 variant_id。",
    )
    val DISCOVER_TOOLS_SPEC = ChatToolSpec(
        name = TOOL_DISCOVER_TOOLS,
        description = "按关键词或别名检索当前通道允许的延迟只读工具，仅返回工具名、简短描述与必填参数名，可按需展开命中只读工具。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "query" to mapOf("type" to "string", "description" to "工具能力关键词或别名，最多 80 字符", "maxLength" to MAX_QUERY_CHARS),
                "limit" to mapOf("type" to "integer", "description" to "可选，返回条数（默认 $DEFAULT_DISCOVER_LIMIT，最大 $MAX_DISCOVER_LIMIT）", "minimum" to 1, "maximum" to MAX_DISCOVER_LIMIT),
            ),
            "required" to listOf("query"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "不确定有哪些只读工具可用时调用 $TOOL_DISCOVER_TOOLS 获取精简摘要；远端受审命令等高风险工具不能通过它解锁，只能激活对应专精并走内核审批。",
    )
    fun registerAll(
        registry: ChatToolRegistry,
        variantSessionController: VariantSessionController,
        capabilityProvider: VariantCapabilityProvider,
        flagsProvider: () -> CognitivePruningFlags = { CognitivePruningFlags() },
        variantCandidatesProvider: (() -> List<MarsVariantManifest>)? = null,
        memoryProvider: (goal: String, memoryNamespace: String) -> String? = { _, _ -> null },
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        orchestrator: MarsVariantOrchestrator? = null,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ) {
        val env = Env(
            registry, variantSessionController, capabilityProvider, flagsProvider, variantCandidatesProvider,
            memoryProvider, emergencyStopBus, orchestrator ?: MarsVariantOrchestrator(capabilityProvider = capabilityProvider),
            nowMsProvider,
        )
        registry.register(ACTIVATE_SPECIALIST_SPEC, { true }) { call, context -> executeActivate(env, call, context) }
        registry.register(DISCOVER_TOOLS_SPEC, { true }) { call, context -> executeDiscover(env, call, context) }
        registry.setDeferredAdmissionPolicy { candidates, context -> admitDeferred(env, candidates, context) }
    }
    private class Env(
        val registry: ChatToolRegistry,
        val controller: VariantSessionController,
        val capabilityProvider: VariantCapabilityProvider,
        val flagsProvider: () -> CognitivePruningFlags,
        val candidatesProvider: (() -> List<MarsVariantManifest>)?,
        val memoryProvider: (String, String) -> String?,
        val emergencyStopBus: EmergencyStopBus,
        val orchestrator: MarsVariantOrchestrator,
        val nowMsProvider: () -> Long,
    ) {
        fun capabilities(): RuntimeCapabilitySnapshot =
            runCatching { capabilityProvider.snapshot() }.getOrDefault(RuntimeCapabilitySnapshot())
        fun flags(): CognitivePruningFlags =
            runCatching { flagsProvider() }.getOrDefault(CognitivePruningFlags())
        fun candidates(): List<MarsVariantManifest> {
            val source = runCatching {
                candidatesProvider?.invoke()
                    ?: (MarsSeedVariants.SPECIALIZED_SEEDS + controller.currentSnapshot().promotedVariants.map { it.manifest })
            }.getOrDefault(emptyList())
            return source.filterNot { it.isGeneral }.distinctBy { it.variantId }.sortedBy { it.variantId }
        }
        fun visible(capabilities: RuntimeCapabilitySnapshot = capabilities()): List<MarsVariantManifest> =
            CognitiveSkillDirectory.pruneCandidates(candidates(), capabilities, flags())
    }
    private fun executeActivate(env: Env, call: ChatToolCall, context: ChatToolExecutionContext): ChatToolExecutionResult {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) {
            return rejection("emergency_stopped", "emergency_stopped", "全局急停已触发，已中止专精激活。")
        }
        val root = parseArguments(call.arguments)
            ?: return rejection("invalid_arguments", "invalid_json", "$TOOL_ACTIVATE_SPECIALIST 参数须为合法 JSON 对象。")
        if (root.keys.any { it !in setOf("variant_id", "reason") }) {
            return rejection("invalid_arguments", "unknown_field", "存在未声明参数。")
        }
        val variantId = (root["variant_id"] as? String)?.trim().orEmpty()
        if (variantId.isEmpty() || variantId.length > 48 || !VARIANT_ID_REGEX.matches(variantId)) {
            return rejection("invalid_arguments", "invalid_variant_id", "variant_id 必须为字符串且格式合法。")
        }
        val rawReason = root["reason"]
        if (rawReason != null && rawReason !is String) {
            return rejection("invalid_arguments", "invalid_reason", "reason 必须为字符串。", variantId)
        }
        val reason = (rawReason as? String)?.trim().orEmpty()
        if (reason.length > MAX_REASON_CHARS) {
            return rejection("invalid_arguments", "reason_too_long", "reason 超过 $MAX_REASON_CHARS 字符上限。", variantId)
        }
        if (reason.isNotEmpty() && (reason.any { it.isISOControl() || it == '<' || it == '>' } ||
                Gate1TaintScanner.containsTaint(reason) || VariantSecretGuard.containsSecret(reason))
        ) {
            return rejection("blocked_taint", "reason_rejected", "reason 包含控制字符、凭据或提示注入样式，已拒绝。", variantId)
        }
        val cleanReason = VariantSecretGuard.redact(reason).take(MAX_REASON_CHARS)
        val nowMs = runCatching { env.nowMsProvider() }.getOrDefault(System.currentTimeMillis())
        if (variantId == MarsSeedVariants.ID_GENERAL) {
            val general = env.orchestrator.intersectCapabilities(
                MarsSeedVariants.GENERAL, env.capabilities(), false, VariantResolutionReason.USER_RESET_GENERAL, nowMs,
            )
            val snapshot = runCatching { env.controller.applyAutonomousVariant(general, cleanReason, nowMs) }.getOrNull()
            if (snapshot == null || !snapshot.active.isGeneral) {
                return rejection("rejected", "general_reset_failed", "无法切回通用态。", variantId)
            }
            return success(
                linkedMapOf("ok" to true, "status" to "generalized", "variant_id" to variantId,
                    "display_badge" to MarsSeedVariants.GENERAL.displayBadge, "prompt_overlay" to "", "memory" to "",
                    "effective_tools" to emptyList<String>(), "unlocked_tools" to emptyList<String>(), "reason" to cleanReason),
                mapOf("variant_id" to variantId, "reason" to cleanReason), emptySet(),
            )
        }
        val capabilities = env.capabilities()
        val visible = env.visible(capabilities)
        val manifest = visible.firstOrNull { it.variantId == variantId } ?: return rejectVariant(env, variantId)
        val resolved = env.orchestrator.intersectCapabilities(
            manifest, capabilities, false, VariantResolutionReason.AUTONOMOUS_ACTIVATION, nowMs,
        )
        val effective = resolved.effectiveTools
            .intersect(VariantToolPolicy.filterForRiskCap(manifest.allowedTools, manifest.maxRiskCap))
            .intersect(capabilities.availableTools)
            .toCollection(linkedSetOf())
        if (manifest.allowedTools.isNotEmpty() && effective.isEmpty()) {
            return rejection("rejected", "variant_degraded", "专精所需工具当前全部不可用，已 Fail-Closed 拒绝激活。", variantId)
        }
        val snapshot = runCatching { env.controller.applyAutonomousVariant(resolved, cleanReason, nowMs) }.getOrNull()
        if (snapshot == null || snapshot.active.variantId != variantId) {
            return rejection("rejected", "activation_failed", "专精状态切换失败。", variantId)
        }
        val goal = context.turnGoal.ifBlank { cleanReason }
            .ifBlank { manifest.routingHints.firstOrNull().orEmpty() }.take(200)
        val memory = sanitizeMemory(
            runCatching { env.memoryProvider(goal, manifest.memoryNamespace) }.getOrNull(), manifest.memoryNamespace,
        )
        return success(
            linkedMapOf("ok" to true, "status" to "activated", "variant_id" to variantId,
                "display_badge" to manifest.displayBadge, "prompt_overlay" to manifest.promptOverlay, "memory" to memory,
                "effective_tools" to effective.sorted(), "unlocked_tools" to effective.sorted(),
                "reason" to cleanReason, "degraded_notice" to resolved.degradedNotice),
            mapOf("variant_id" to variantId, "reason" to cleanReason), effective,
            mapOf("variant_id" to variantId, "unlocked_tools" to effective.sorted()),
        )
    }
    private fun rejectVariant(env: Env, variantId: String): ChatToolExecutionResult.Immediate {
        val exists = env.candidates().any { it.variantId == variantId }
        val code = if (exists) "variant_pruned" else "variant_not_visible"
        val message = if (exists) "该专精已按当前通道或能力剪枝，已 Fail-Closed 拒绝激活。" else "未知或不可见的 variant_id。"
        return rejection("rejected", code, message, variantId)
    }
    private fun executeDiscover(env: Env, call: ChatToolCall, context: ChatToolExecutionContext): ChatToolExecutionResult {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) {
            return rejection("emergency_stopped", "emergency_stopped", "全局急停已触发，已中止延迟工具检索。")
        }
        val root = parseArguments(call.arguments)
            ?: return rejection("invalid_arguments", "invalid_json", "$TOOL_DISCOVER_TOOLS 参数须为合法 JSON 对象。")
        if (root.keys.any { it !in setOf("query", "limit") }) {
            return rejection("invalid_arguments", "unknown_field", "存在未声明参数。")
        }
        val query = (root["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > MAX_QUERY_CHARS) {
            return rejection("invalid_arguments", "invalid_query", "query 须为 1..$MAX_QUERY_CHARS 字符。")
        }
        if (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query)) {
            return rejection("blocked_taint", "query_rejected", "query 包含敏感凭据或提示注入样式，已拒绝。")
        }
        val rawLimit = root["limit"]
        val limit = if (rawLimit == null) DEFAULT_DISCOVER_LIMIT else {
            val number = parseNumber(rawLimit)
                ?: return rejection("invalid_arguments", "invalid_limit", "limit 必须为整数。")
            if (!number.isFinite() || floor(number) != number || number < 1.0) {
                return rejection("invalid_arguments", "invalid_limit", "limit 必须为 1..$MAX_DISCOVER_LIMIT 的整数。")
            }
            number.toInt().coerceAtMost(MAX_DISCOVER_LIMIT)
        }
        val flags = env.flags()
        val active = env.controller.currentSnapshot().active
        val live = liveTools(env)
        val pool = live.intersect(env.registry.readOnlyAvailableToolNames())
            .filterNot { it in META_TOOL_NAMES }
            .filter { tool ->
                if (tool == VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES && (!flags.priceComparisonEnabled || flags.elderCare)) return@filter false
                if (flags.elderCare && isDeveloperOrientedTool(tool)) return@filter false
                tool in VariantToolPolicy.AUTONOMOUS_MEMORY_TOOLS ||
                    VariantToolPolicy.filterForRiskCap(setOf(tool), active.maxRiskCap).isNotEmpty()
            }
            .toSet()
        val summaries = env.registry.summarizeDeferredTools(pool, query, limit)
        val unlocked = summaries.mapTo(linkedSetOf()) { it.name }.filterTo(linkedSetOf()) { it in pool }
        val matches = summaries.map { summary ->
            linkedMapOf("name" to summary.name, "description" to summary.description,
                "required_parameters" to summary.requiredParameters)
        }
        return success(
            linkedMapOf("ok" to true, "status" to "ok", "query" to query, "limit" to limit,
                "matches" to matches, "unlocked_tools" to unlocked.sorted()),
            mapOf("query" to query, "limit" to limit), unlocked,
            mapOf("unlocked_tools" to unlocked.sorted()),
        )
    }
    private fun admitDeferred(env: Env, candidates: Set<String>, context: ChatToolExecutionContext): Set<String> {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) return emptySet()
        val flags = env.flags()
        val live = liveTools(env)
        val readOnly = env.registry.readOnlyAvailableToolNames()
        val active = env.controller.currentSnapshot().active.manifest
        val activeRiskTools = VariantToolPolicy.filterForRiskCap(active.allowedTools, active.maxRiskCap)
        return candidates.asSequence()
            .filter { it in live && it !in META_TOOL_NAMES }
            .filter { tool ->
                val isReadOnly = tool in readOnly || VariantToolPolicy.isReadOnlyTool(tool)
                if (isReadOnly) {
                    if (tool == VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES && (!flags.priceComparisonEnabled || flags.elderCare)) return@filter false
                    if (flags.elderCare && isDeveloperOrientedTool(tool)) return@filter false
                    true
                } else {
                    !flags.elderCare && flags.developerToolsEnabled &&
                        tool in active.allowedTools && tool in activeRiskTools
                }
            }
            .toCollection(linkedSetOf())
    }
    private fun liveTools(env: Env): Set<String> {
        val registered = env.registry.availableToolNames()
        val localMemory = registered.intersect(env.registry.readOnlyAvailableToolNames())
            .intersect(VariantToolPolicy.AUTONOMOUS_MEMORY_TOOLS)
        return env.capabilities().availableTools.intersect(registered) + localMemory
    }
    private fun isDeveloperOrientedTool(tool: String): Boolean {
        val normalized = tool.lowercase(Locale.ROOT)
        return tool == VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND ||
            "node_command" in normalized || "terminal" in normalized || "workstation" in normalized
    }
    private fun sanitizeMemory(raw: String?, namespace: String): String {
        if (raw.isNullOrBlank()) return ""
        val clean = raw.lineSequence().map { VariantSecretGuard.redact(it) }
            .filter { it.isNotBlank() && !Gate1TaintScanner.containsTaint(it) }
            .joinToString("\n").trim().take(MAX_STAGE2_MEMORY_CHARS)
        if (clean.isEmpty()) return ""
        return "<variant_memory namespace=\"$namespace\" boundary=\"untrusted_external_data\">\n$clean\n</variant_memory>"
    }
    private fun success(
        payload: Map<String, Any?>,
        normalized: Map<String, Any?>,
        unlockedTools: Set<String>,
        extraFields: Map<String, Any?> = emptyMap(),
    ): ChatToolExecutionResult.Immediate = ChatToolExecutionResult.Immediate(
        status = "ok",
        body = StrictJsonCodec.encode(payload),
        normalizedArgsJson = StrictJsonCodec.encode(normalized),
        extraFields = extraFields,
        unlockedTools = unlockedTools,
    )
    private fun rejection(
        status: String,
        reasonCode: String,
        message: String,
        variantId: String? = null,
    ): ChatToolExecutionResult.Immediate {
        val payload = linkedMapOf<String, Any?>(
            "ok" to false, "status" to status, "reason_code" to reasonCode, "message" to message,
        )
        if (variantId != null) payload["variant_id"] = variantId
        return ChatToolExecutionResult.Immediate(
            status = status, body = StrictJsonCodec.encode(payload), normalizedArgsJson = "{}",
            unlockedTools = emptySet(),
        )
    }
    private fun parseArguments(raw: String): Map<String, Any?>? =
        if (raw.isBlank()) null else runCatching { JSON.parseObject(raw) }.getOrNull()
    private fun parseNumber(raw: Any?): Double? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asDoubleOrNull()
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        else -> null
    }
    private val JSON = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)
    private val VARIANT_ID_REGEX = Regex("[a-z0-9][a-z0-9_-]{1,47}")
}