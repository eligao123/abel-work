package org.mobileagent.v2.app.swarm

import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.model.ModelCapability
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.app.variant.VariantRiskCap
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.TokenUsage
import java.util.Locale

/** Hard resource and security envelope for multi-agent swarm execution. */
data class SwarmBudget(
    val maxRoles: Int = 4,
    val maxConcurrentWorkers: Int = 3,
    val maxDepth: Int = 1,
    val plannerTimeoutMs: Long = 10_000L,
    val perRoleTimeoutMs: Long = 45_000L,
    val squadTimeoutMs: Long = 90_000L,
    val maxRoleOutputChars: Int = 1_500,
    val maxHighEffortRoles: Int = 2,
) {
    init {
        require(maxRoles in 2..8) { "maxRoles must be in 2..8" }
        require(maxConcurrentWorkers in 1..4) { "maxConcurrentWorkers must be in 1..4" }
        require(maxDepth == 1) { "swarm nesting depth is hard-locked to 1" }
        require(plannerTimeoutMs > 0L && perRoleTimeoutMs > 0L && squadTimeoutMs > 0L)
        require(maxRoleOutputChars in 200..4_000)
        require(maxHighEffortRoles in 0..maxRoles) { "maxHighEffortRoles must be in 0..maxRoles" }
    }
}

/**
 * Declarative specification for one sub-agent worker in a bounded DAG.
 * Dynamically spawned workers are hard-capped to [VariantRiskCap.READ_ONLY] and depth 1.
 */
data class SubAgentRoleSpec(
    val roleId: String,
    val displayRole: String,
    val objective: String,
    val preferredTier: ModelTier = ModelTier.BALANCED,
    val requiredCapabilities: Set<ModelCapability> = emptySet(),
    val requestedTools: Set<String> = emptySet(),
    val dependsOn: List<String> = emptyList(),
    val maxOutputChars: Int = DEFAULT_MAX_OUTPUT_CHARS,
    val preferredWorkerAlias: String? = null,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
) {
    val maxRiskCap: VariantRiskCap get() = VariantRiskCap.READ_ONLY

    companion object {
        const val DEFAULT_MAX_OUTPUT_CHARS = 1_500
    }
}

/** Strict squad plan emitted by the planner and validated by [MarsSwarmPlanCodec]. */
data class AgentSquadPlan(
    val shouldUseSwarm: Boolean,
    val goalSummary: String,
    val roles: List<SubAgentRoleSpec>,
    val aggregationHint: String = "",
    val singleTurnWorkerAlias: String? = null,
    val singleTurnReasoningEffort: ReasoningEffort? = null,
)

enum class SubAgentStatus(val wireValue: String, val labelZh: String) {
    SUCCEEDED("succeeded", "已完成"),
    FAILED("failed", "已失败"),
    SKIPPED_UPSTREAM_FAILED("skipped_upstream_failed", "上游失败跳过"),
    CANCELLED("cancelled", "已取消"),
    ;

    companion object {
        fun fromWire(raw: String?): SubAgentStatus? =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
    }
}

/** In-flight lifecycle status for one sub-agent role during an active swarm run. */
enum class SwarmLiveRoleStatus(val wireValue: String, val labelZh: String) {
    QUEUED("queued", "排队中"),
    RUNNING("running", "执行中"),
    SUCCEEDED("succeeded", "已完成"),
    FAILED("failed", "已失败"),
    SKIPPED("skipped", "已跳过"),
    CANCELLED("cancelled", "已取消"),
}

/** Live progress row emitted while a bounded swarm squad is still executing. */
data class SwarmLiveRoleState(
    val roleId: String,
    val displayRole: String,
    val tierLabel: String,
    val status: SwarmLiveRoleStatus,
    val elapsedMs: Long = 0L,
    val effectiveWorkerAlias: String? = null,
    val effectiveReasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val dispatchClamped: Boolean = false,
)

/** Live progress snapshot emitted whenever a wave or sub-agent role transitions state. */
data class SwarmLiveProgress(
    val taskId: String,
    val goalSummary: String,
    val waveIndex: Int,
    val totalWaves: Int,
    val completedRoles: Int,
    val totalRoles: Int,
    val roles: List<SwarmLiveRoleState>,
    val elapsedMs: Long,
    val hasAttachmentContext: Boolean = false,
)

/** Deterministic guardrails coupling [ReasoningEffort] to per-role timeout, maxTokens, and high-effort quotas. */
object SwarmEffortPolicy {
    data class EffortResourceBudget(
        val timeoutMs: Long,
        val maxTokens: Int,
    )

    data class ClampedSquadRole(
        val role: SubAgentRoleSpec,
        val requestedEffort: ReasoningEffort,
        val postQuotaEffort: ReasoningEffort,
        val quotaClamped: Boolean,
    )

    fun budgetFor(effort: ReasoningEffort, squadTimeoutCapMs: Long = Long.MAX_VALUE): EffortResourceBudget {
        val (rawTimeoutMs, maxTokens) = when (effort) {
            ReasoningEffort.NONE, ReasoningEffort.DEFAULT -> 30_000L to 2048
            ReasoningEffort.LOW, ReasoningEffort.MINIMAL -> 45_000L to 3072
            ReasoningEffort.MEDIUM, ReasoningEffort.AUTO -> 60_000L to 4096
            ReasoningEffort.HIGH -> 120_000L to 8192
        }
        return EffortResourceBudget(
            timeoutMs = minOf(rawTimeoutMs, squadTimeoutCapMs.coerceAtLeast(1L)),
            maxTokens = maxTokens,
        )
    }

    /**
     * Enforces [maxHighEffortRoles] across a squad: prioritizes `DEEP_REASONING` tier roles (then earlier order)
     * and smoothly downgrades excess `HIGH` roles to `MEDIUM`, marking `quotaClamped = true`.
     */
    fun clampSquadHighEffort(
        roles: List<SubAgentRoleSpec>,
        maxHighEffortRoles: Int,
    ): List<ClampedSquadRole> {
        val highIndices = roles.withIndex()
            .filter { it.value.reasoningEffort == ReasoningEffort.HIGH }
            .sortedWith(
                compareBy<IndexedValue<SubAgentRoleSpec>>(
                    { if (it.value.preferredTier == ModelTier.DEEP_REASONING) 0 else 1 },
                    { it.index },
                ),
            )
            .map { it.index }
        val allowedHighSet = highIndices.take(maxHighEffortRoles.coerceAtLeast(0)).toSet()
        return roles.mapIndexed { idx, role ->
            val requested = role.reasoningEffort
            val downgraded = requested == ReasoningEffort.HIGH && idx !in allowedHighSet
            val effective = if (downgraded) ReasoningEffort.MEDIUM else requested
            ClampedSquadRole(
                role = role.copy(reasoningEffort = effective),
                requestedEffort = requested,
                postQuotaEffort = effective,
                quotaClamped = downgraded,
            )
        }
    }

    /**
     * Clamps [effort] to [ReasoningEffort.NONE] if the leased worker profile has
     * `supportsReasoningEffort == false`, returning `(effectiveEffort, clamped)`.
     */
    fun clampForProfile(
        effort: ReasoningEffort,
        supportsReasoningEffort: Boolean,
    ): Pair<ReasoningEffort, Boolean> {
        if (supportsReasoningEffort) return effort to false
        return if (effort == ReasoningEffort.NONE) {
            ReasoningEffort.NONE to false
        } else {
            ReasoningEffort.NONE to true
        }
    }

    fun shortLabelZh(effort: ReasoningEffort): String = when (effort) {
        ReasoningEffort.NONE, ReasoningEffort.DEFAULT -> "无"
        ReasoningEffort.MINIMAL -> "极简"
        ReasoningEffort.LOW -> "低"
        ReasoningEffort.MEDIUM -> "中"
        ReasoningEffort.HIGH -> "高"
        ReasoningEffort.AUTO -> "自动"
    }

    fun fromWire(raw: String?): ReasoningEffort? {
        val normalized = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
        return ReasoningEffort.entries.firstOrNull {
            it.name == normalized || it.wireValue?.equals(normalized, ignoreCase = true) == true
        }
    }
}

/** Sanitized single-turn dispatch metadata when planner steers a single turn without spawning a squad. */
data class SingleTurnDispatchMeta(
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: ReasoningEffort? = null,
    val effectiveReasoningEffort: ReasoningEffort? = null,
    val dispatchClamped: Boolean = false,
)

/** Runtime outcome of a single sub-agent worker (never contains raw credentials or endpoints). */
data class SubAgentExecutionResult(
    val roleId: String,
    val displayRole: String,
    val preferredTier: ModelTier,
    val actualTier: ModelTier = preferredTier,
    val status: SubAgentStatus,
    val output: String = "",
    val elapsedMs: Long = 0L,
    val leaseSwitches: Int = 0,
    val failureReason: String? = null,
    val usage: TokenUsage? = null,
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val effectiveReasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val dispatchClamped: Boolean = false,
) {
    fun toTrace(): SwarmRoleTrace = SwarmRoleTrace(
        roleId = roleId,
        displayRole = VariantSecretGuard.redact(displayRole).take(24),
        tierLabel = actualTier.labelZh,
        status = status,
        elapsedMs = elapsedMs.coerceAtLeast(0L),
        requestedWorkerAlias = requestedWorkerAlias,
        effectiveWorkerAlias = effectiveWorkerAlias,
        requestedReasoningEffort = requestedReasoningEffort,
        effectiveReasoningEffort = effectiveReasoningEffort,
        dispatchClamped = dispatchClamped,
    )
}

/** Sanitized per-role trace item rendered inside the collapsible swarm trajectory card. */
data class SwarmRoleTrace(
    val roleId: String,
    val displayRole: String,
    val tierLabel: String,
    val status: SubAgentStatus,
    val elapsedMs: Long,
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val effectiveReasoningEffort: ReasoningEffort = ReasoningEffort.LOW,
    val dispatchClamped: Boolean = false,
)

/**
 * Sanitized summary of a multi-agent swarm run attached to an assistant reply.
 * Strictly stores role labels, abstract tier labels, sanitized aliases, reasoning effort, status, and timings — zero keys or URLs.
 */
data class SwarmRunSummary(
    val usedSwarm: Boolean = true,
    val goalSummary: String,
    val roles: List<SwarmRoleTrace>,
    val waveCount: Int,
    val totalLatencyMs: Long,
    val leaseSwitches: Int = 0,
    val degraded: Boolean = false,
    val degradedReason: String? = null,
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String? = null,
    val requestedReasoningEffort: ReasoningEffort? = null,
    val effectiveReasoningEffort: ReasoningEffort? = null,
    val dispatchClamped: Boolean = roles.any { it.dispatchClamped },
)

/** Strict JSON serializer for embedding [SwarmRunSummary] inside `ChatMessage.cardJson`. */
object SwarmRunSummaryCodec {
    const val CARD_JSON_FIELD = "swarmSummary"
    private val jsonCodec = StrictJsonCodec(
        maxDepth = 12,
        rejectDuplicateKeys = true,
        rejectUnescapedControls = true,
    )

    fun toJsonMap(summary: SwarmRunSummary): Map<String, Any?> {
        val safeGoal = sanitizeLabel(summary.goalSummary, 80)
        val safeReason = summary.degradedReason?.let { sanitizeLabel(it, 64) }
        return linkedMapOf(
            "usedSwarm" to summary.usedSwarm,
            "goalSummary" to safeGoal,
            "waveCount" to summary.waveCount.coerceAtLeast(0),
            "totalLatencyMs" to summary.totalLatencyMs.coerceAtLeast(0L),
            "leaseSwitches" to summary.leaseSwitches.coerceAtLeast(0),
            "degraded" to summary.degraded,
            "degradedReason" to safeReason,
            "requestedWorkerAlias" to summary.requestedWorkerAlias?.let { sanitizeAlias(it) },
            "effectiveWorkerAlias" to summary.effectiveWorkerAlias?.let { sanitizeAlias(it) },
            "requestedReasoningEffort" to summary.requestedReasoningEffort?.name,
            "effectiveReasoningEffort" to summary.effectiveReasoningEffort?.name,
            "dispatchClamped" to summary.dispatchClamped,
            "roles" to summary.roles.take(8).map { role ->
                linkedMapOf(
                    "roleId" to sanitizeLabel(role.roleId, 32),
                    "displayRole" to sanitizeLabel(role.displayRole, 24),
                    "tierLabel" to sanitizeLabel(role.tierLabel, 12),
                    "status" to role.status.wireValue,
                    "elapsedMs" to role.elapsedMs.coerceAtLeast(0L),
                    "requestedWorkerAlias" to role.requestedWorkerAlias?.let { sanitizeAlias(it) },
                    "effectiveWorkerAlias" to role.effectiveWorkerAlias?.let { sanitizeAlias(it) },
                    "requestedReasoningEffort" to role.requestedReasoningEffort.name,
                    "effectiveReasoningEffort" to role.effectiveReasoningEffort.name,
                    "dispatchClamped" to role.dispatchClamped,
                )
            },
        )
    }

    fun encodeIntoCardJson(existingCardJson: String?, summary: SwarmRunSummary?): String? {
        if (summary == null) return existingCardJson
        val root = existingCardJson?.let { runCatching { jsonCodec.parseObject(it) }.getOrNull() }
            .orEmpty()
            .toMutableMap()
        root[CARD_JSON_FIELD] = toJsonMap(summary)
        return StrictJsonCodec.encode(root)
    }

    fun decodeFromCardJson(cardJson: String?): SwarmRunSummary? {
        if (cardJson.isNullOrBlank()) return null
        val root = runCatching { jsonCodec.parseObject(cardJson) }.getOrNull() ?: return null
        val raw = root[CARD_JSON_FIELD] as? Map<*, *> ?: return null
        return decodeMap(raw)
    }

    fun decodeMap(raw: Map<*, *>): SwarmRunSummary? {
        val usedSwarm = raw["usedSwarm"] as? Boolean ?: true
        val goalSummary = sanitizeLabel((raw["goalSummary"] as? String).orEmpty(), 80)
        val waveCount = parseLong(raw["waveCount"])?.toInt()?.coerceAtLeast(0) ?: 0
        val totalLatencyMs = parseLong(raw["totalLatencyMs"])?.coerceAtLeast(0L) ?: 0L
        val leaseSwitches = parseLong(raw["leaseSwitches"])?.toInt()?.coerceAtLeast(0) ?: 0
        val degraded = raw["degraded"] as? Boolean ?: false
        val degradedReason = (raw["degradedReason"] as? String)?.let { sanitizeLabel(it, 64) }?.takeIf { it.isNotBlank() }
        val requestedAlias = (raw["requestedWorkerAlias"] as? String)?.let(::sanitizeAlias)
        val effectiveAlias = (raw["effectiveWorkerAlias"] as? String)?.let(::sanitizeAlias)
        val requestedEffort = SwarmEffortPolicy.fromWire(raw["requestedReasoningEffort"] as? String)
        val effectiveEffort = SwarmEffortPolicy.fromWire(raw["effectiveReasoningEffort"] as? String)
        val rawRoles = (raw["roles"] as? List<*>).orEmpty()
        val roles = rawRoles.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val roleId = sanitizeLabel((obj["roleId"] as? String).orEmpty(), 32)
            val displayRole = sanitizeLabel((obj["displayRole"] as? String).orEmpty(), 24)
            val tierLabel = sanitizeLabel((obj["tierLabel"] as? String).orEmpty(), 12).ifBlank { ModelTier.BALANCED.labelZh }
            val status = SubAgentStatus.fromWire(obj["status"] as? String) ?: return@mapNotNull null
            val elapsedMs = parseLong(obj["elapsedMs"])?.coerceAtLeast(0L) ?: 0L
            if (displayRole.isEmpty()) return@mapNotNull null
            val roleReqAlias = (obj["requestedWorkerAlias"] as? String)?.let(::sanitizeAlias)
            val roleEffAlias = (obj["effectiveWorkerAlias"] as? String)?.let(::sanitizeAlias)
            val roleReqEffort = SwarmEffortPolicy.fromWire(obj["requestedReasoningEffort"] as? String) ?: ReasoningEffort.LOW
            val roleEffEffort = SwarmEffortPolicy.fromWire(obj["effectiveReasoningEffort"] as? String) ?: ReasoningEffort.LOW
            val roleClamped = obj["dispatchClamped"] as? Boolean ?: false
            SwarmRoleTrace(
                roleId = roleId.ifEmpty { "role" },
                displayRole = displayRole,
                tierLabel = tierLabel,
                status = status,
                elapsedMs = elapsedMs,
                requestedWorkerAlias = roleReqAlias,
                effectiveWorkerAlias = roleEffAlias,
                requestedReasoningEffort = roleReqEffort,
                effectiveReasoningEffort = roleEffEffort,
                dispatchClamped = roleClamped,
            )
        }
        if (roles.isEmpty() && usedSwarm) return null
        val dispatchClamped = raw["dispatchClamped"] as? Boolean ?: roles.any { it.dispatchClamped }
        return SwarmRunSummary(
            usedSwarm = usedSwarm,
            goalSummary = goalSummary,
            roles = roles,
            waveCount = waveCount,
            totalLatencyMs = totalLatencyMs,
            leaseSwitches = leaseSwitches,
            degraded = degraded,
            degradedReason = degradedReason,
            requestedWorkerAlias = requestedAlias,
            effectiveWorkerAlias = effectiveAlias,
            requestedReasoningEffort = requestedEffort,
            effectiveReasoningEffort = effectiveEffort,
            dispatchClamped = dispatchClamped,
        )
    }

    private fun sanitizeAlias(raw: String): String? =
        sanitizeLabel(raw, 48).takeIf { it.isNotEmpty() }

    private fun sanitizeLabel(raw: String, maxChars: Int): String =
        VariantSecretGuard.redact(raw)
            .replace(Regex("""https?://\S+""", RegexOption.IGNORE_CASE), "[URL]")
            .trim()
            .take(maxChars)

    private fun parseLong(raw: Any?): Long? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asLongOrNull()
        is Number -> raw.toLong()
        else -> null
    }
}
