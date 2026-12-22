package org.mobileagent.v2.app.shopping

import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.MemoryBlackboardDriver
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.kernel.skill.SkillValidator
import org.mobileagent.v2.spi.skill.DistillSourcePolicy
import org.mobileagent.v2.spi.skill.MismatchAction
import org.mobileagent.v2.spi.skill.SafetyInvariants
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillPreference
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSkeletonStep
import org.mobileagent.v2.spi.skill.SkillSlotSpec
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body

/** Idempotent outcome emitted for each built-in skill seed check. */
enum class SeedOutcomeKind {
    CREATED,
    UNCHANGED_IDEMPOTENT,
    UPDATED,
    SKIPPED_LOCKED_BY_USER,
    REJECTED_INVALID,
}

/** Structured result of seeding one built-in [SkillSpec]. */
data class SkillSeedResult(
    val skillId: String,
    val outcome: SeedOutcomeKind,
    val version: Int?,
    val contentSha256: String?,
    val detail: String,
)

/**
 * Built-in `SkillSpec v1.1` seed providing the cross-app parallel price-comparison skill
 * (`gui.cross_app_price_compare`, `L2_GUIDED_GRAPH` + initial L1 preferences) and its
 * `fallbackFor` companion when GUI capabilities are unavailable.
 *
 * Guarantees idempotent writes, strict [SkillValidator] checks, and respect for `locked == true`.
 */
object DefaultPriceCompareSkillSeed {
    const val SKILL_ID: String = "gui.cross_app_price_compare"
    const val FALLBACK_SKILL_ID: String = "general.manual_price_compare_fallback"
    const val GRAPH_STYLE_HINT: String = "L2_GUIDED_GRAPH"

    fun buildPrimarySpec(nowEpochMs: Long = 0L): SkillSpec {
        val raw = SkillSpec(
            schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
            tier0 = Tier0Index(
                skillId = SKILL_ID,
                title = "跨平台平行商品比价",
                domain = SkillDomain.GUI,
                level = SkillLevel.L2_SKELETON,
                summary = "按 L2_GUIDED_GRAPH 平行多平台比价，0-Token 清弹窗，核对规格折算单价，遇滑块/登录/结算立即让权绝不自动下单",
                triggerKeywords = listOf("比价", "查价格", "跨平台比价", "哪家便宜", "报价", "price compare"),
                contextHints = listOf(GRAPH_STYLE_HINT, "shopping", "parallel_background", "burn_after_reading"),
                requiresCapabilities = setOf(
                    GuiCapabilityDriver.CAP_LAUNCH_APP,
                    GuiCapabilityDriver.CAP_DISMISS_POPUP,
                    GuiCapabilityDriver.CAP_COLLECT_QUOTE,
                    MemoryBlackboardDriver.CAP_WRITE,
                ),
            ),
            tier1 = Tier1Body(
                instructions = buildString {
                    append("模式：L2_GUIDED_GRAPH 跨平台平行比价（不抢占工作站与其他无关前台任务）。\n")
                    append("1. 依次切换到各目标平台，切平台前立即阅后即焚清理上一页原始 UI 上下文，仅保留结构化黑板。\n")
                    append("2. 0-Token 仅关闭常规跳过/关闭/稍后再说浮层；遇到滑块/验证码、登录墙或结算/支付确认页立即停手让权或跳过平台，严禁拖动滑块与自动下单付款。\n")
                    append("3. 采集报价后优先核对规格/净含量并折算统一单价，规格不明条目明确标注待核对；外部采集命中 Gate 1 污染立即隔离且不蒸馏。")
                },
                slots = listOf(
                    SkillSlotSpec(
                        name = "platform_package",
                        description = "目标电商平台 Android 包名",
                        required = true,
                        sensitive = false,
                    ),
                    SkillSlotSpec(
                        name = "query",
                        description = "需要比价的商品名称与关键词",
                        required = true,
                        sensitive = false,
                    ),
                    SkillSlotSpec(
                        name = "platform_id",
                        description = "平台短标识（用于黑板键命名）",
                        required = false,
                        sensitive = false,
                        defaultValue = "shop",
                    ),
                ),
                preferences = listOf(
                    SkillPreference(
                        key = "non_preemptive_parallel",
                        rule = "作为独立平行任务调度，不抢占或打断用户当前工作站及其他无关操作",
                        rationale = "保障工作站与日常操作连续性",
                    ),
                    SkillPreference(
                        key = "verify_spec_and_unit_price",
                        rule = "优先核对商品规格与净含量并折算统一单价，规格不明条目必须标注待核对",
                        rationale = "防止不同容量/装量商品仅按标示总价误判最低价",
                    ),
                    SkillPreference(
                        key = "yield_on_anti_bot_and_never_auto_pay",
                        rule = "遇到滑块验证码、登录墙或结算/支付确认页立即让权或跳过平台，严禁自动滑块，严禁自主提交订单或付款",
                        rationale = "严格遵守 Fail-Closed 安全门禁与人工最终决策权",
                    ),
                ),
                skeleton = listOf(
                    SkillSkeletonStep(
                        stepId = "launch_platform",
                        domain = SkillDomain.GUI,
                        capability = GuiCapabilityDriver.CAP_LAUNCH_APP,
                        arguments = mapOf("package_name" to "{{platform_package}}"),
                        declaredRisk = SkillRiskTier.L1_LOW,
                        assertion = SkillStepAssertion("contains", "launched:"),
                        onMismatch = MismatchAction.HALT_FOR_USER,
                    ),
                    SkillSkeletonStep(
                        stepId = "dismiss_benign_popup",
                        domain = SkillDomain.GUI,
                        capability = GuiCapabilityDriver.CAP_DISMISS_POPUP,
                        declaredRisk = SkillRiskTier.L1_LOW,
                        onMismatch = MismatchAction.SKIP_AND_MARK,
                    ),
                    SkillSkeletonStep(
                        stepId = "collect_platform_quote",
                        domain = SkillDomain.GUI,
                        capability = GuiCapabilityDriver.CAP_COLLECT_QUOTE,
                        arguments = mapOf("item_hint" to "{{query}}"),
                        declaredRisk = SkillRiskTier.L0_READ_ONLY,
                        assertion = SkillStepAssertion("taint_clean", "true"),
                        onMismatch = MismatchAction.DEGRADE_TO_PLANNER,
                    ),
                    SkillSkeletonStep(
                        stepId = "record_blackboard_marker",
                        domain = SkillDomain.GENERAL,
                        capability = MemoryBlackboardDriver.CAP_WRITE,
                        arguments = mapOf(
                            "key" to "price_compare.last_{{platform_id}}",
                            "value" to "{{query}}",
                        ),
                        declaredRisk = SkillRiskTier.L1_LOW,
                        assertion = SkillStepAssertion("contains", "stored:price_compare.last_"),
                        onMismatch = MismatchAction.SKIP_AND_MARK,
                    ),
                ),
            ),
            governance = SkillGovernance(
                origin = SkillOrigin.BUILTIN,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
                pinned = false,
                locked = false,
                version = 1,
                createdAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = 0L,
            ),
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        return raw.copy(
            governance = raw.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(raw)),
        )
    }

    fun buildFallbackSpec(nowEpochMs: Long = 0L): SkillSpec {
        val raw = SkillSpec(
            schemaVersion = SkillSpec.SCHEMA_VERSION_1_1,
            tier0 = Tier0Index(
                skillId = FALLBACK_SKILL_ID,
                title = "无GUI手工报价记录降级",
                domain = SkillDomain.GENERAL,
                level = SkillLevel.L1_PREFERENCE,
                summary = "无障碍 GUI 能力不可用时改为请求用户粘贴报价并写入黑板进行折算对比",
                triggerKeywords = listOf("比价", "查价格", "报价", "price compare"),
                contextHints = listOf("shopping", "fallback"),
                requiresCapabilities = setOf(MemoryBlackboardDriver.CAP_WRITE),
                fallbackFor = setOf(GuiCapabilityDriver.CAP_COLLECT_QUOTE),
            ),
            tier1 = Tier1Body(
                instructions = "当 GUI 无障碍采集能力不可用时，引导用户提供各平台商品标价与规格，再通过 memory.write 写入比价黑板完成排序。",
                preferences = listOf(
                    SkillPreference(
                        key = "fallback_manual_quote_entry",
                        rule = "GUI 不可用时不尝试越权操作，请用户提供价格与规格后整理横向比价表",
                        rationale = "无障碍未连接时的优雅降级",
                    ),
                ),
            ),
            governance = SkillGovernance(
                origin = SkillOrigin.BUILTIN,
                trustState = SkillTrustState.TRUSTED,
                lifecycle = SkillLifecycle.ACTIVE,
                pinned = false,
                locked = false,
                version = 1,
                createdAtEpochMs = nowEpochMs,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = 0L,
            ),
            safetyInvariants = SafetyInvariants(
                neverBypassGate = true,
                maxAutoRisk = SkillRiskTier.L1_LOW,
                distillSourcePolicy = DistillSourcePolicy.CLEAN_TRACES_ONLY,
            ),
        )
        return raw.copy(
            governance = raw.governance.copy(contentSha256 = SkillContentHasher.hashSkillSpec(raw)),
        )
    }

    /**
     * Idempotently seeds the built-in price-comparison skill (and optional fallback skill) into [registry].
     * - Strictly validates every seed through [validator] before writing.
     * - Repeated calls with identical content produce zero duplicate rows or version snapshots.
     * - Respects `existing.governance.locked == true` unconditionally.
     */
    fun ensureSeeded(
        registry: SkillRegistryPort,
        validator: SkillValidator = SkillValidator(),
        nowEpochMs: Long = System.currentTimeMillis(),
        includeFallback: Boolean = true,
        customPrimarySpec: SkillSpec? = null,
    ): List<SkillSeedResult> {
        val seeds = buildList {
            add(customPrimarySpec ?: buildPrimarySpec(nowEpochMs))
            if (includeFallback) add(buildFallbackSpec(nowEpochMs))
        }
        return seeds.map { candidate ->
            seedSingle(registry, validator, candidate, nowEpochMs)
        }
    }

    private fun seedSingle(
        registry: SkillRegistryPort,
        validator: SkillValidator,
        rawCandidate: SkillSpec,
        nowEpochMs: Long,
    ): SkillSeedResult {
        val candidateHash = SkillContentHasher.hashSkillSpec(rawCandidate)
        val candidate = rawCandidate.copy(
            governance = rawCandidate.governance.copy(contentSha256 = candidateHash),
        )
        val validation = validator.validateSkill(candidate, requireActiveEligible = true)
        if (!validation.isValid) {
            val detail = validation.errors.joinToString("; ") { "${it.code}: ${it.message}" }
            return SkillSeedResult(
                skillId = candidate.skillId,
                outcome = SeedOutcomeKind.REJECTED_INVALID,
                version = null,
                contentSha256 = null,
                detail = detail,
            )
        }

        val existing = registry.getSkill(candidate.skillId)
        if (existing == null) {
            registry.putSkill(candidate)
            registry.saveVersionSnapshot(
                SkillVersionSnapshot(
                    skillId = candidate.skillId,
                    version = candidate.governance.version,
                    contentSha256 = candidateHash,
                    spec = candidate,
                    recordedAtEpochMs = nowEpochMs,
                ),
            )
            return SkillSeedResult(
                skillId = candidate.skillId,
                outcome = SeedOutcomeKind.CREATED,
                version = candidate.governance.version,
                contentSha256 = candidateHash,
                detail = "Seeded built-in skill v${candidate.governance.version}",
            )
        }

        if (existing.governance.locked) {
            return SkillSeedResult(
                skillId = existing.skillId,
                outcome = SeedOutcomeKind.SKIPPED_LOCKED_BY_USER,
                version = existing.governance.version,
                contentSha256 = existing.governance.contentSha256,
                detail = "Skill '${existing.skillId}' is locked by user; seed skipped",
            )
        }

        val existingHash = existing.governance.contentSha256.ifBlank {
            SkillContentHasher.hashSkillSpec(existing)
        }
        if (existingHash == candidateHash || existing.governance.origin != SkillOrigin.BUILTIN) {
            return SkillSeedResult(
                skillId = existing.skillId,
                outcome = SeedOutcomeKind.UNCHANGED_IDEMPOTENT,
                version = existing.governance.version,
                contentSha256 = existingHash,
                detail = "Existing skill already up to date or user-customized; no write performed",
            )
        }

        val nextVersion = existing.governance.version + 1
        val upgraded = candidate.copy(
            governance = candidate.governance.copy(
                pinned = existing.governance.pinned,
                locked = false,
                version = nextVersion,
                contentSha256 = candidateHash,
                createdAtEpochMs = existing.governance.createdAtEpochMs,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = existing.governance.lastUsedEpochMs,
            ),
            telemetry = existing.telemetry,
        )
        registry.putSkill(upgraded)
        registry.saveVersionSnapshot(
            SkillVersionSnapshot(
                skillId = upgraded.skillId,
                version = nextVersion,
                contentSha256 = candidateHash,
                spec = upgraded,
                recordedAtEpochMs = nowEpochMs,
            ),
        )
        return SkillSeedResult(
            skillId = upgraded.skillId,
            outcome = SeedOutcomeKind.UPDATED,
            version = nextVersion,
            contentSha256 = candidateHash,
            detail = "Upgraded unlocked built-in skill to v$nextVersion",
        )
    }
}
