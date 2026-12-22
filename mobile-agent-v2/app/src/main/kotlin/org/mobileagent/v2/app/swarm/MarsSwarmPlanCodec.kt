package org.mobileagent.v2.app.swarm

import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.model.ModelCapability
import org.mobileagent.v2.app.model.ModelPoolCodec
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale

class SwarmPlanSchemaException(
    val code: String,
    message: String,
) : IllegalArgumentException(message)

/**
 * Strict JSON parser and DAG/security validator for [AgentSquadPlan].
 *
 * Enforces:
 * - Zero unknown fields via [StrictJsonCodec] (`rejectDuplicateKeys = true`, `rejectUnescapedControls = true`);
 * - Role count <= [SwarmBudget.maxRoles], unique `roleId`, and valid `dependsOn` references;
 * - Topological DAG cycle detection (rejects self-dependencies and cycles);
 * - Fail-Closed tool pruning to [VariantRiskCap.READ_ONLY] (forcibly strips `run_audited_node_command`);
 * - Secret and Gate-1 taint rejection across `goalSummary`, `displayRole`, `objective`, and `aggregationHint`.
 */
object MarsSwarmPlanCodec {
    private val jsonCodec = StrictJsonCodec(
        maxDepth = 16,
        rejectDuplicateKeys = true,
        rejectUnescapedControls = true,
    )

    private val ROLE_ID_REGEX = Regex("""^[a-z0-9][a-z0-9_-]{1,31}$""")
    private val FENCE_REGEX = Regex("""```(?:[ \t]*json)?\s*(\{[\s\S]*\})\s*```""", RegexOption.IGNORE_CASE)

    private const val MAX_JSON_CHARS = 16_384
    private const val MAX_GOAL_SUMMARY_CHARS = 200
    private const val MAX_DISPLAY_ROLE_CHARS = 24
    private const val MAX_OBJECTIVE_CHARS = 600
    private const val MAX_AGGREGATION_HINT_CHARS = 240

    private const val F_SHOULD_USE_SWARM = "shouldUseSwarm"
    private const val F_GOAL_SUMMARY = "goalSummary"
    private const val F_ROLES = "roles"
    private const val F_AGGREGATION_HINT = "aggregationHint"
    private const val F_SINGLE_TURN_WORKER_ALIAS = "singleTurnWorkerAlias"
    private const val F_SINGLE_TURN_REASONING_EFFORT = "singleTurnReasoningEffort"

    private val ROOT_FIELDS = setOf(
        F_SHOULD_USE_SWARM,
        F_GOAL_SUMMARY,
        F_ROLES,
        F_AGGREGATION_HINT,
        F_SINGLE_TURN_WORKER_ALIAS,
        F_SINGLE_TURN_REASONING_EFFORT,
    )

    private const val F_ROLE_ID = "roleId"
    private const val F_DISPLAY_ROLE = "displayRole"
    private const val F_OBJECTIVE = "objective"
    private const val F_PREFERRED_TIER = "preferredTier"
    private const val F_REQUIRED_CAPABILITIES = "requiredCapabilities"
    private const val F_REQUESTED_TOOLS = "requestedTools"
    private const val F_DEPENDS_ON = "dependsOn"
    private const val F_MAX_OUTPUT_CHARS = "maxOutputChars"
    private const val F_PREFERRED_WORKER_ALIAS = "preferredWorkerAlias"
    private const val F_REASONING_EFFORT = "reasoningEffort"

    private val ROLE_FIELDS = setOf(
        F_ROLE_ID,
        F_DISPLAY_ROLE,
        F_OBJECTIVE,
        F_PREFERRED_TIER,
        F_REQUIRED_CAPABILITIES,
        F_REQUESTED_TOOLS,
        F_DEPENDS_ON,
        F_MAX_OUTPUT_CHARS,
        F_PREFERRED_WORKER_ALIAS,
        F_REASONING_EFFORT,
    )

    fun decodeFromModelOutput(
        rawOutput: String,
        budget: SwarmBudget = SwarmBudget(),
    ): AgentSquadPlan {
        val stripped = stripOptionalJsonFence(rawOutput).trim()
        return decodeStrict(stripped, budget)
    }

    fun decodeStrict(
        json: String,
        budget: SwarmBudget = SwarmBudget(),
    ): AgentSquadPlan {
        if (json.length > MAX_JSON_CHARS) {
            throw SwarmPlanSchemaException("JSON_TOO_LARGE", "编队计划 JSON 超过长度限制")
        }
        val root = try {
            jsonCodec.parseObject(json)
        } catch (error: IllegalArgumentException) {
            throw SwarmPlanSchemaException("MALFORMED_JSON", error.message ?: "编队计划 JSON 非法")
        }
        for (key in root.keys) {
            if (key !in ROOT_FIELDS) {
                throw SwarmPlanSchemaException("UNKNOWN_FIELD", "编队计划存在未定义字段：$key")
            }
        }
        val shouldUseSwarm = root[F_SHOULD_USE_SWARM] as? Boolean
            ?: throw SwarmPlanSchemaException("INVALID_SHOULD_USE_SWARM", "shouldUseSwarm 必须为布尔值")

        val goalSummary = optionalString(root, F_GOAL_SUMMARY, MAX_GOAL_SUMMARY_CHARS) ?: ""
        val aggregationHint = optionalString(root, F_AGGREGATION_HINT, MAX_AGGREGATION_HINT_CHARS) ?: ""
        val singleTurnWorkerAlias = parseOptionalWorkerAlias(root, F_SINGLE_TURN_WORKER_ALIAS)
        val singleTurnReasoningEffort = parseOptionalEffort(root, F_SINGLE_TURN_REASONING_EFFORT)
        checkNoSecretOrTaint(goalSummary, "goalSummary")
        checkNoSecretOrTaint(aggregationHint, "aggregationHint")

        val rawRoles = root[F_ROLES]
        val roleList: List<*> = when {
            rawRoles == null && !shouldUseSwarm -> emptyList<Any?>()
            rawRoles is List<*> -> rawRoles
            else -> throw SwarmPlanSchemaException("INVALID_ROLES", "roles 必须为数组")
        }
        if (roleList.size > budget.maxRoles) {
            throw SwarmPlanSchemaException("TOO_MANY_ROLES", "子角色数量 ${roleList.size} 超过上限 ${budget.maxRoles}")
        }

        val parsedRoles = roleList.map { entry ->
            val obj = entry as? Map<*, *>
                ?: throw SwarmPlanSchemaException("INVALID_ROLE_ENTRY", "roles 元素必须为对象")
            parseRole(obj, budget)
        }

        val plan = AgentSquadPlan(
            shouldUseSwarm = shouldUseSwarm,
            goalSummary = if (shouldUseSwarm && goalSummary.isBlank()) "多角色协作" else goalSummary,
            roles = parsedRoles,
            aggregationHint = aggregationHint,
            singleTurnWorkerAlias = singleTurnWorkerAlias,
            singleTurnReasoningEffort = singleTurnReasoningEffort,
        )
        validate(plan, budget)
        return plan
    }

    fun validate(
        plan: AgentSquadPlan,
        budget: SwarmBudget = SwarmBudget(),
    ) {
        checkNoSecretOrTaint(plan.goalSummary, "goalSummary")
        checkNoSecretOrTaint(plan.aggregationHint, "aggregationHint")
        if (plan.roles.size > budget.maxRoles) {
            throw SwarmPlanSchemaException("TOO_MANY_ROLES", "子角色数量 ${plan.roles.size} 超过上限 ${budget.maxRoles}")
        }
        if (!plan.shouldUseSwarm) {
            if (plan.roles.isNotEmpty()) {
                topologicalWaves(plan.roles)
            }
            return
        }
        if (plan.roles.size < 2) {
            throw SwarmPlanSchemaException("INSUFFICIENT_ROLES", "启用编队至少需要 2 个子角色")
        }
        val seenIds = linkedSetOf<String>()
        for (role in plan.roles) {
            if (!ROLE_ID_REGEX.matches(role.roleId)) {
                throw SwarmPlanSchemaException("INVALID_ROLE_ID", "roleId 格式非法：${role.roleId}")
            }
            if (!seenIds.add(role.roleId)) {
                throw SwarmPlanSchemaException("DUPLICATE_ROLE_ID", "roleId 重复：${role.roleId}")
            }
            val display = role.displayRole.trim()
            if (display.isEmpty() || display.length > MAX_DISPLAY_ROLE_CHARS) {
                throw SwarmPlanSchemaException("INVALID_DISPLAY_ROLE", "displayRole 为空或超长")
            }
            val objective = role.objective.trim()
            if (objective.isEmpty() || objective.length > MAX_OBJECTIVE_CHARS) {
                throw SwarmPlanSchemaException("INVALID_OBJECTIVE", "objective 为空或超长")
            }
            checkNoSecretOrTaint(role.roleId, "roleId")
            checkNoSecretOrTaint(display, "displayRole")
            checkNoSecretOrTaint(objective, "objective")
            if (role.requestedTools.any { !VariantToolPolicy.isReadOnlyTool(it) }) {
                throw SwarmPlanSchemaException("NON_READ_ONLY_TOOL", "子角色仅允许只读工具")
            }
        }
        for (role in plan.roles) {
            for (dep in role.dependsOn) {
                if (dep == role.roleId) {
                    throw SwarmPlanSchemaException("DAG_CYCLE_DETECTED", "子角色存在自依赖：${role.roleId}")
                }
                if (dep !in seenIds) {
                    throw SwarmPlanSchemaException("UNKNOWN_DEPENDENCY", "dependsOn 引用了未声明角色：$dep")
                }
            }
        }
        topologicalWaves(plan.roles)
    }

    /**
     * Computes deterministic topological execution waves for a DAG of [SubAgentRoleSpec]s.
     * Throws [SwarmPlanSchemaException] if any cycle or unresolved dependency exists.
     */
    fun topologicalWaves(roles: List<SubAgentRoleSpec>): List<List<SubAgentRoleSpec>> {
        if (roles.isEmpty()) return emptyList()
        val byId = roles.associateBy { it.roleId }
        val inDegree = LinkedHashMap<String, Int>(roles.size)
        val dependents = LinkedHashMap<String, MutableList<String>>(roles.size)
        for (role in roles) {
            val uniqueDeps = role.dependsOn.distinct()
            for (dep in uniqueDeps) {
                if (dep == role.roleId) {
                    throw SwarmPlanSchemaException("DAG_CYCLE_DETECTED", "子角色存在自依赖：${role.roleId}")
                }
                if (dep !in byId) {
                    throw SwarmPlanSchemaException("UNKNOWN_DEPENDENCY", "dependsOn 引用了未声明角色：$dep")
                }
                dependents.getOrPut(dep) { mutableListOf() }.add(role.roleId)
            }
            inDegree[role.roleId] = uniqueDeps.size
        }

        val waves = mutableListOf<List<SubAgentRoleSpec>>()
        var ready = roles.filter { inDegree[it.roleId] == 0 }
        var placed = 0
        while (ready.isNotEmpty()) {
            waves += ready
            placed += ready.size
            val nextIds = mutableListOf<String>()
            for (role in ready) {
                for (childId in dependents[role.roleId].orEmpty()) {
                    val deg = (inDegree[childId] ?: 0) - 1
                    inDegree[childId] = deg
                    if (deg == 0) nextIds += childId
                }
            }
            val nextSet = nextIds.toSet()
            ready = roles.filter { it.roleId in nextSet }
        }
        if (placed != roles.size) {
            throw SwarmPlanSchemaException("DAG_CYCLE_DETECTED", "编队计划存在循环依赖，已拒绝执行")
        }
        return waves
    }

    private fun parseRole(obj: Map<*, *>, budget: SwarmBudget): SubAgentRoleSpec {
        for (rawKey in obj.keys) {
            val key = rawKey as? String ?: throw SwarmPlanSchemaException("INVALID_ROLE_KEY", "角色键名非法")
            if (key !in ROLE_FIELDS) {
                throw SwarmPlanSchemaException("UNKNOWN_ROLE_FIELD", "子角色存在未定义字段：$key")
            }
        }
        val roleId = requireNonBlankString(obj, F_ROLE_ID, 32).lowercase(Locale.ROOT)
        val displayRole = requireNonBlankString(obj, F_DISPLAY_ROLE, MAX_DISPLAY_ROLE_CHARS)
        val objective = requireNonBlankString(obj, F_OBJECTIVE, MAX_OBJECTIVE_CHARS)
        checkNoSecretOrTaint(roleId, F_ROLE_ID)
        checkNoSecretOrTaint(displayRole, F_DISPLAY_ROLE)
        checkNoSecretOrTaint(objective, F_OBJECTIVE)

        val tier = when (val rawTier = obj[F_PREFERRED_TIER]) {
            null -> ModelTier.BALANCED
            is String -> ModelTier.fromWire(rawTier)
                ?: throw SwarmPlanSchemaException("INVALID_TIER", "未知能力档位：$rawTier")
            else -> throw SwarmPlanSchemaException("INVALID_TIER", "preferredTier 必须为字符串")
        }

        val requiredCapabilities = parseCapabilities(obj[F_REQUIRED_CAPABILITIES])
        val rawRequestedTools = parseStringList(obj[F_REQUESTED_TOOLS], F_REQUESTED_TOOLS, 8, 64).toSet()
        // Fail-Closed pruning: dynamic sub-agents are strictly capped to READ_ONLY tools.
        // Non-read-only tools (such as run_audited_node_command) and unknown tools are forcibly stripped.
        val prunedTools = VariantToolPolicy.filterForRiskCap(rawRequestedTools, VariantRiskCap.READ_ONLY)
        val effectiveCapabilities = if (prunedTools.isNotEmpty()) {
            requiredCapabilities + ModelCapability.TOOLS
        } else {
            requiredCapabilities
        }

        val dependsOn = parseStringList(obj[F_DEPENDS_ON], F_DEPENDS_ON, budget.maxRoles, 32)
            .map { it.lowercase(Locale.ROOT) }
            .distinct()

        val maxOutputChars = when (val rawMax = obj[F_MAX_OUTPUT_CHARS]) {
            null -> budget.maxRoleOutputChars
            is StrictJsonCodec.JsonNumber -> rawMax.asIntOrNull()
                ?: throw SwarmPlanSchemaException("INVALID_MAX_OUTPUT_CHARS", "maxOutputChars 必须为整数")
            is Number -> rawMax.toInt()
            else -> throw SwarmPlanSchemaException("INVALID_MAX_OUTPUT_CHARS", "maxOutputChars 必须为整数")
        }.coerceIn(200, budget.maxRoleOutputChars)

        val preferredWorkerAlias = parseOptionalWorkerAlias(obj, F_PREFERRED_WORKER_ALIAS)
        val reasoningEffort = parseOptionalEffort(obj, F_REASONING_EFFORT) ?: ReasoningEffort.LOW

        return SubAgentRoleSpec(
            roleId = roleId,
            displayRole = displayRole,
            objective = objective,
            preferredTier = tier,
            requiredCapabilities = effectiveCapabilities,
            requestedTools = prunedTools,
            dependsOn = dependsOn,
            maxOutputChars = maxOutputChars,
            preferredWorkerAlias = preferredWorkerAlias,
            reasoningEffort = reasoningEffort,
        )
    }

    private fun parseOptionalWorkerAlias(obj: Map<*, *>, key: String): String? {
        val raw = optionalString(obj, key, ModelPoolProfile.MAX_WORKER_ALIAS_CHARS) ?: return null
        if (raw.isEmpty()) return null
        checkNoSecretOrTaint(raw, key)
        if (raw.contains("://") || !ModelPoolCodec.WORKER_ALIAS_REGEX.matches(raw)) {
            throw SwarmPlanSchemaException("INVALID_$key", "字段 $key 仅允许 [a-zA-Z0-9._-] 且不得含 URL")
        }
        return raw
    }

    private fun parseOptionalEffort(obj: Map<*, *>, key: String): ReasoningEffort? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        val raw = obj[key] as? String
            ?: throw SwarmPlanSchemaException("INVALID_$key", "字段 $key 必须为字符串")
        return SwarmEffortPolicy.fromWire(raw)
            ?: throw SwarmPlanSchemaException("INVALID_$key", "未知思考深度：$raw")
    }

    private fun parseCapabilities(raw: Any?): Set<ModelCapability> {
        if (raw == null) return emptySet()
        val list = raw as? List<*>
            ?: throw SwarmPlanSchemaException("INVALID_CAPABILITIES", "requiredCapabilities 必须为字符串数组")
        if (list.size > ModelCapability.entries.size) {
            throw SwarmPlanSchemaException("TOO_MANY_CAPABILITIES", "requiredCapabilities 数量超过上限")
        }
        return list.mapTo(linkedSetOf()) { item ->
            val value = item as? String
                ?: throw SwarmPlanSchemaException("INVALID_CAPABILITY", "requiredCapabilities 元素必须为字符串")
            ModelCapability.fromWire(value)
                ?: throw SwarmPlanSchemaException("UNKNOWN_CAPABILITY", "未知能力标签：$value")
        }
    }

    private fun parseStringList(raw: Any?, field: String, maxItems: Int, maxChars: Int): List<String> {
        if (raw == null) return emptyList()
        val list = raw as? List<*>
            ?: throw SwarmPlanSchemaException("INVALID_$field", "字段 $field 必须为字符串数组")
        if (list.size > maxItems) {
            throw SwarmPlanSchemaException("TOO_MANY_$field", "字段 $field 数量超过上限 $maxItems")
        }
        return list.map { entry ->
            val str = (entry as? String)?.trim()
                ?: throw SwarmPlanSchemaException("INVALID_$field", "字段 $field 元素必须为字符串")
            if (str.isEmpty() || str.length > maxChars) {
                throw SwarmPlanSchemaException("INVALID_$field", "字段 $field 存在空值或超长元素")
            }
            checkNoSecretOrTaint(str, field)
            str
        }
    }

    private fun requireNonBlankString(obj: Map<*, *>, key: String, maxChars: Int): String {
        val raw = obj[key] as? String
            ?: throw SwarmPlanSchemaException("MISSING_$key", "字段 $key 必须为字符串")
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > maxChars) {
            throw SwarmPlanSchemaException("INVALID_$key", "字段 $key 为空或超过 $maxChars 字符")
        }
        return trimmed
    }

    private fun optionalString(obj: Map<*, *>, key: String, maxChars: Int): String? {
        if (!obj.containsKey(key) || obj[key] == null) return null
        val raw = obj[key] as? String
            ?: throw SwarmPlanSchemaException("INVALID_$key", "字段 $key 必须为字符串")
        val trimmed = raw.trim()
        if (trimmed.length > maxChars) {
            throw SwarmPlanSchemaException("OVERLONG_$key", "字段 $key 超过 $maxChars 字符")
        }
        return trimmed
    }

    private fun checkNoSecretOrTaint(text: String, field: String) {
        if (VariantSecretGuard.containsSecret(text)) {
            throw SwarmPlanSchemaException("SECRET_REJECTED", "字段 $field 禁止包含密钥或鉴权明文")
        }
        if (Gate1TaintScanner.containsTaint(text)) {
            throw SwarmPlanSchemaException("TAINT_REJECTED", "字段 $field 触发 Gate 1 污点拦截")
        }
    }

    private fun stripOptionalJsonFence(raw: String): String {
        val trimmed = raw.trim()
        val match = FENCE_REGEX.find(trimmed)
        return match?.groupValues?.getOrNull(1)?.trim() ?: trimmed
    }
}
