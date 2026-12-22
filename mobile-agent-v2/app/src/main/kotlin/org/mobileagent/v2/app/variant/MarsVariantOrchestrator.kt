package org.mobileagent.v2.app.variant

import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import java.util.Locale

/** Input passed to line-4A's fast-router model pool to synthesize an AD_HOC read-only variant. */
data class VariantFastRouterRequest(
    val userInput: String,
    val context: VariantRoutingContext,
    val existingVariantIds: Set<String>,
    val allowedReadOnlyTools: Set<String> = VariantToolPolicy.READ_ONLY_TOOLS,
    val timeoutMs: Long = DEFAULT_FAST_ROUTER_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_FAST_ROUTER_TIMEOUT_MS = 5_000L
    }
}

/** Result returned by [VariantFastRouterClient]. */
sealed interface VariantFastRouterOutcome {
    data class CandidateJson(val rawJson: String) : VariantFastRouterOutcome
    data object StayGeneral : VariantFastRouterOutcome
    data class Unavailable(val reasonCode: String) : VariantFastRouterOutcome
}

/**
 * Decoupled fast-router client contract (for line 4A multi-key FAST_ROUTER slot integration).
 * Implementations must never throw; timeouts/errors should return [VariantFastRouterOutcome.Unavailable].
 */
fun interface VariantFastRouterClient {
    fun synthesizeAdHoc(request: VariantFastRouterRequest): VariantFastRouterOutcome
}

/** Default local no-op fast router when line 4A model pool is not wired yet. */
object NoOpVariantFastRouterClient : VariantFastRouterClient {
    override fun synthesizeAdHoc(request: VariantFastRouterRequest): VariantFastRouterOutcome =
        VariantFastRouterOutcome.Unavailable("FAST_ROUTER_UNCONFIGURED")
}

/** Decoupled runtime capability provider (for line 4A / TaskRuntime wiring). */
fun interface VariantCapabilityProvider {
    fun snapshot(): RuntimeCapabilitySnapshot
}

/** Default read-only capability snapshot for this branch (node offline, accessibility unattached). */
object DefaultReadOnlyCapabilityProvider : VariantCapabilityProvider {
    override fun snapshot(): RuntimeCapabilitySnapshot = RuntimeCapabilitySnapshot(
        remoteNodeOnline = false,
        accessibilityAlive = false,
        registeredTools = VariantToolPolicy.READ_ONLY_TOOLS,
    )
}

/** Context signals available to Stage 0 on-device variant classification. */
data class VariantRoutingContext(
    val sessionId: String? = null,
    val activeEdgePreset: ScreenAnalysisPreset? = null,
    val activeAppPackage: String? = null,
    val activeContextSummary: String? = null,
    val isNewSession: Boolean = false,
    val nowMs: Long = System.currentTimeMillis(),
)

/** Per-session sticky variant state held across turns. */
data class VariantSessionState(
    val sessionId: String? = null,
    val activeVariant: ResolvedVariant = ResolvedVariant(MarsSeedVariants.GENERAL, emptySet()),
    val locked: Boolean = false,
    val lastActivityAtMs: Long = 0L,
    val pendingSuggestion: VariantPromotionSuggestion? = null,
)

/** Output of one orchestrator routing step. */
data class VariantResolutionOutput(
    val resolved: ResolvedVariant,
    val nextSession: VariantSessionState,
    val fastRouterInvoked: Boolean = false,
)

/**
 * Two-stage (on-device fast match + decoupled AD_HOC synthesizer) variant orchestrator
 * with Stage 2 Fail-Closed capability intersection.
 */
class MarsVariantOrchestrator(
    private val variantStore: MarsVariantStore? = null,
    private val fastRouterClient: VariantFastRouterClient = NoOpVariantFastRouterClient,
    private val capabilityProvider: VariantCapabilityProvider = DefaultReadOnlyCapabilityProvider,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
) {
    fun resolve(
        userInput: String,
        context: VariantRoutingContext = VariantRoutingContext(),
        currentSession: VariantSessionState = VariantSessionState(),
        capabilities: RuntimeCapabilitySnapshot = capabilityProvider.snapshot(),
    ): VariantResolutionOutput {
        val nowMs = context.nowMs
        val sessionChanged = currentSession.sessionId != null &&
            context.sessionId != null &&
            currentSession.sessionId != context.sessionId
        val timedOut = currentSession.lastActivityAtMs > 0L &&
            (nowMs - currentSession.lastActivityAtMs) >= idleTimeoutMs
        val shouldReset = context.isNewSession || sessionChanged || timedOut

        val effectiveSession = if (shouldReset) {
            VariantSessionState(
                sessionId = context.sessionId ?: currentSession.sessionId,
                activeVariant = intersectCapabilities(
                    manifest = MarsSeedVariants.GENERAL,
                    capabilities = capabilities,
                    locked = false,
                    reason = if (context.isNewSession || sessionChanged) {
                        VariantResolutionReason.NEW_SESSION_RESET
                    } else {
                        VariantResolutionReason.IDLE_RESET_GENERAL
                    },
                    nowMs = nowMs,
                ),
                locked = false,
                lastActivityAtMs = nowMs,
                pendingSuggestion = null,
            )
        } else {
            currentSession
        }

        val normalizedInput = userInput.trim()
        if (normalizedInput.isEmpty()) {
            val emptyManifest = if (effectiveSession.locked) {
                effectiveSession.activeVariant.manifest
            } else {
                MarsSeedVariants.GENERAL
            }
            val emptyReason = when {
                effectiveSession.locked -> VariantResolutionReason.USER_LOCKED
                context.isNewSession || sessionChanged -> VariantResolutionReason.NEW_SESSION_RESET
                timedOut -> VariantResolutionReason.IDLE_RESET_GENERAL
                else -> VariantResolutionReason.GENERAL_DEFAULT
            }
            val resolved = intersectCapabilities(emptyManifest, capabilities, effectiveSession.locked, emptyReason, nowMs)
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = effectiveSession.copy(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        // Manual lock preserves the active specialized/general variant across turns.
        if (effectiveSession.locked) {
            val resolved = intersectCapabilities(
                manifest = effectiveSession.activeVariant.manifest,
                capabilities = capabilities,
                locked = true,
                reason = VariantResolutionReason.USER_LOCKED,
                nowMs = nowMs,
            )
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = effectiveSession.copy(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    locked = true,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        val lowerInput = normalizedInput.lowercase(Locale.ROOT)
        val lowerContext = context.activeContextSummary?.trim()?.lowercase(Locale.ROOT).orEmpty()

        // Explicit user request to return to general mode.
        if (EXPLICIT_GENERAL_RESET_CUES.any { lowerInput.contains(it) }) {
            val resolved = intersectCapabilities(
                manifest = MarsSeedVariants.GENERAL,
                capabilities = capabilities,
                locked = false,
                reason = VariantResolutionReason.USER_RESET_GENERAL,
                nowMs = nowMs,
            )
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = VariantSessionState(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    locked = false,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        // Stage 0: On-device millisecond classification across built-in seeds and promoted variants.
        val promoted = runCatching { variantStore?.listPromoted().orEmpty().map { it.manifest } }
            .getOrDefault(emptyList())
        val stage0Match = matchKnownVariant(
            lowerInput = lowerInput,
            lowerContext = lowerContext,
            activeEdgePreset = context.activeEdgePreset,
            promoted = promoted,
        )

        if (stage0Match != null) {
            val reason = when {
                !effectiveSession.activeVariant.isGeneral &&
                    effectiveSession.activeVariant.variantId == stage0Match.variantId ->
                    VariantResolutionReason.STICKY_FOLLOW_UP
                !effectiveSession.activeVariant.isGeneral ->
                    VariantResolutionReason.DOMAIN_DRIFT_SWITCH
                stage0Match.origin == VariantOrigin.PROMOTED ->
                    VariantResolutionReason.PROMOTED_MATCH
                else ->
                    VariantResolutionReason.SEED_MATCH
            }
            val resolved = intersectCapabilities(stage0Match, capabilities, locked = false, reason = reason, nowMs = nowMs)
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = VariantSessionState(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    locked = false,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        val chitchatTopicShift = isChitchatTopicShift(lowerInput)
        val simpleChitchat = chitchatTopicShift || isSimpleChitchat(lowerInput)
        val professionalTask = !simpleChitchat && looksLikeProfessionalTask(lowerInput, lowerContext)

        // Simple chitchat passes straight to general with zero network call.
        if (simpleChitchat && (effectiveSession.activeVariant.isGeneral || chitchatTopicShift)) {
            val reason = when {
                !effectiveSession.activeVariant.isGeneral -> VariantResolutionReason.DOMAIN_DRIFT_SWITCH
                shouldReset && !currentSession.activeVariant.isGeneral ->
                    if (context.isNewSession || sessionChanged) {
                        VariantResolutionReason.NEW_SESSION_RESET
                    } else {
                        VariantResolutionReason.IDLE_RESET_GENERAL
                    }
                else -> VariantResolutionReason.GENERAL_DEFAULT
            }
            val resolved = intersectCapabilities(MarsSeedVariants.GENERAL, capabilities, locked = false, reason = reason, nowMs = nowMs)
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = VariantSessionState(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    locked = false,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        // Same-domain sticky follow-up when no new domain/chitchat shift occurred.
        if (!effectiveSession.activeVariant.isGeneral && !professionalTask) {
            val resolved = intersectCapabilities(
                manifest = effectiveSession.activeVariant.manifest,
                capabilities = capabilities,
                locked = false,
                reason = VariantResolutionReason.STICKY_FOLLOW_UP,
                nowMs = nowMs,
            )
            return VariantResolutionOutput(
                resolved = resolved,
                nextSession = VariantSessionState(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = resolved,
                    locked = false,
                    lastActivityAtMs = nowMs,
                ),
            )
        }

        // Stage 1: Unknown professional task -> invoke decoupled fast router to synthesize AD_HOC (READ_ONLY).
        if (professionalTask) {
            val existingIds = MarsSeedVariants.RESERVED_IDS + promoted.map { it.variantId }
            val routerRequest = VariantFastRouterRequest(
                userInput = normalizedInput,
                context = context,
                existingVariantIds = existingIds,
            )
            val outcome = runCatching { fastRouterClient.synthesizeAdHoc(routerRequest) }
                .getOrElse { VariantFastRouterOutcome.Unavailable("FAST_ROUTER_EXCEPTION") }

            val adHocManifest = when (outcome) {
                is VariantFastRouterOutcome.CandidateJson -> runCatching {
                    MarsVariantManifestCodec.decodeAdHocSafe(outcome.rawJson, existingIds)
                }.getOrNull()
                VariantFastRouterOutcome.StayGeneral,
                is VariantFastRouterOutcome.Unavailable,
                -> null
            }

            if (adHocManifest != null) {
                val resolved = intersectCapabilities(
                    manifest = adHocManifest,
                    capabilities = capabilities,
                    locked = false,
                    reason = VariantResolutionReason.AD_HOC_SYNTHESIZED,
                    nowMs = nowMs,
                )
                return VariantResolutionOutput(
                    resolved = resolved,
                    nextSession = VariantSessionState(
                        sessionId = context.sessionId ?: effectiveSession.sessionId,
                        activeVariant = resolved,
                        locked = false,
                        lastActivityAtMs = nowMs,
                    ),
                    fastRouterInvoked = true,
                )
            }

            // Fail-safe silent fallback to general without throwing or blocking chat.
            val fallback = intersectCapabilities(
                manifest = MarsSeedVariants.GENERAL,
                capabilities = capabilities,
                locked = false,
                reason = VariantResolutionReason.AD_HOC_FALLBACK_GENERAL,
                nowMs = nowMs,
            )
            return VariantResolutionOutput(
                resolved = fallback,
                nextSession = VariantSessionState(
                    sessionId = context.sessionId ?: effectiveSession.sessionId,
                    activeVariant = fallback,
                    locked = false,
                    lastActivityAtMs = nowMs,
                ),
                fastRouterInvoked = true,
            )
        }

        // Default general fallback (no fast-router overhead for everyday questions).
        val generalReason = if (shouldReset && !currentSession.activeVariant.isGeneral) {
            if (context.isNewSession || sessionChanged) {
                VariantResolutionReason.NEW_SESSION_RESET
            } else {
                VariantResolutionReason.IDLE_RESET_GENERAL
            }
        } else {
            VariantResolutionReason.GENERAL_DEFAULT
        }
        val resolved = intersectCapabilities(
            manifest = MarsSeedVariants.GENERAL,
            capabilities = capabilities,
            locked = false,
            reason = generalReason,
            nowMs = nowMs,
        )
        return VariantResolutionOutput(
            resolved = resolved,
            nextSession = VariantSessionState(
                sessionId = context.sessionId ?: effectiveSession.sessionId,
                activeVariant = resolved,
                locked = false,
                lastActivityAtMs = nowMs,
            ),
        )
    }

    /** Stage 2: Fail-Closed capability intersection (`allowedTools ∩ availableTools`). */
    fun intersectCapabilities(
        manifest: MarsVariantManifest,
        capabilities: RuntimeCapabilitySnapshot = capabilityProvider.snapshot(),
        locked: Boolean,
        reason: VariantResolutionReason,
        nowMs: Long = System.currentTimeMillis(),
    ): ResolvedVariant {
        val riskPermitted = VariantToolPolicy.filterForRiskCap(manifest.allowedTools, manifest.maxRiskCap)
        val effective = riskPermitted.intersect(capabilities.availableTools)
        val pruned = manifest.allowedTools - effective
        val notice = buildDegradedNotice(pruned, capabilities)
        return ResolvedVariant(
            manifest = manifest,
            effectiveTools = effective,
            prunedTools = pruned,
            locked = locked,
            resolutionReason = reason,
            resolvedAtMs = nowMs,
            degradedNotice = notice,
        )
    }

    private fun buildDegradedNotice(
        prunedTools: Set<String>,
        capabilities: RuntimeCapabilitySnapshot,
    ): String? {
        if (prunedTools.isEmpty()) return null
        val reasons = buildList {
            if (VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND in prunedTools && !capabilities.remoteNodeOnline) {
                add("远端节点离线，已裁剪远端命令工具")
            }
            if (VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN in prunedTools && !capabilities.accessibilityAlive) {
                add("无障碍未连接，已裁剪屏幕读取工具")
            }
        }
        if (reasons.isNotEmpty()) return reasons.joinToString("；")
        return "部分工具未就绪，已按 Fail-Closed 裁剪：${prunedTools.sorted().joinToString(", ")}"
    }

    private fun matchKnownVariant(
        lowerInput: String,
        lowerContext: String,
        activeEdgePreset: ScreenAnalysisPreset?,
        promoted: List<MarsVariantManifest>,
    ): MarsVariantManifest? {
        var bestManifest: MarsVariantManifest? = null
        var bestScore = 0

        for (seed in MarsSeedVariants.SPECIALIZED_SEEDS) {
            val score = scoreSeed(seed, lowerInput, lowerContext, activeEdgePreset)
            if (score > bestScore) {
                bestScore = score
                bestManifest = seed
            }
        }

        for (candidate in promoted) {
            val score = scorePromoted(candidate, lowerInput, lowerContext, activeEdgePreset)
            if (score > bestScore) {
                bestScore = score
                bestManifest = candidate
            }
        }

        return if (bestScore >= STAGE0_MATCH_THRESHOLD) bestManifest else null
    }

    private fun scoreSeed(
        seed: MarsVariantManifest,
        lowerInput: String,
        lowerContext: String,
        activeEdgePreset: ScreenAnalysisPreset?,
    ): Int {
        var score = 0
        if (seed.edgePreset != null && seed.edgePreset == activeEdgePreset) {
            score += 3
        }
        val combined = "$lowerInput\n$lowerContext"
        val cues = when (seed.variantId) {
            MarsSeedVariants.ID_OPS_ENGINEER -> OPS_CUES
            MarsSeedVariants.ID_PRICE_BUYER -> PRICE_CUES
            MarsSeedVariants.ID_FRENCH_TUTOR -> FRENCH_CUES
            else -> seed.routingHints
        }
        for (cue in cues) {
            if (combined.contains(cue)) score += 2
        }
        return score
    }

    private fun scorePromoted(
        manifest: MarsVariantManifest,
        lowerInput: String,
        lowerContext: String,
        activeEdgePreset: ScreenAnalysisPreset?,
    ): Int {
        var score = 0
        if (manifest.edgePreset != null && manifest.edgePreset == activeEdgePreset) {
            score += 2
        }
        val combined = "$lowerInput\n$lowerContext"
        for (hint in manifest.routingHints) {
            val h = hint.trim().lowercase(Locale.ROOT)
            if (h.isNotEmpty() && combined.contains(h)) {
                score += 2
            }
        }
        return score
    }

    private fun isChitchatTopicShift(lowerInput: String): Boolean =
        CHITCHAT_TOPIC_SHIFT_CUES.any { lowerInput.contains(it) }

    private fun isSimpleChitchat(lowerInput: String): Boolean {
        if (lowerInput.length <= 16 && GREETING_OR_ACK_EXACT.any { lowerInput == it || lowerInput.startsWith("$it ") || lowerInput.startsWith("$it，") || lowerInput.startsWith("$it,") }) {
            return true
        }
        return CHITCHAT_TOPIC_SHIFT_CUES.any { lowerInput.contains(it) }
    }

    private fun looksLikeProfessionalTask(lowerInput: String, lowerContext: String): Boolean {
        val combined = "$lowerInput\n$lowerContext"
        return PROFESSIONAL_TASK_CUES.any { combined.contains(it) }
    }

    companion object {
        const val DEFAULT_IDLE_TIMEOUT_MS = 15 * 60 * 1_000L
        private const val STAGE0_MATCH_THRESHOLD = 2

        private val EXPLICIT_GENERAL_RESET_CUES = listOf(
            "切回通用", "回到通用", "退出专精", "关闭专精", "恢复默认", "回到默认模式",
        )

        private val OPS_CUES = listOf(
            "远端节点", "受审工作区", "远端命令", "执行命令", "服务器", "ssh",
            "systemd", "systemctl", "journalctl", "docker", "git status", "git diff",
            "adb", "日志排查", "节点状态", "看下日志", "查看日志", "部署",
        )

        private val PRICE_CUES = listOf(
            "比价", "查价", "核价", "到手价", "券后价", "百亿补贴", "哪个平台便宜",
            "哪家便宜", "哪家更便宜", "多少钱", "买手", "京东", "淘宝", "拼多多",
            "满减", "优惠券", "商品对比",
        )

        private val FRENCH_CUES = listOf(
            "法语", "法文", "法语私教", "français", "francais", "french",
            "动词变位", "阴阳性", "连诵", "bonjour", "merci", "conjugaison",
        )

        private val CHITCHAT_TOPIC_SHIFT_CUES = listOf(
            "天气怎么样", "今天天气", "明天天气", "讲个笑话", "讲笑话", "吃什么好",
            "晚饭吃什么", "午饭吃什么", "无聊", "聊聊天", "陪我聊聊", "早安", "晚安",
        )

        private val GREETING_OR_ACK_EXACT = setOf(
            "你好", "您好", "嗨", "哈喽", "hi", "hello", "hey", "早上好", "中午好", "晚上好",
            "谢谢", "多谢", "感谢", "好的", "好", "ok", "okay", "收到", "明白", "哈哈", "呵呵",
            "你是谁", "在吗",
        )

        private val PROFESSIONAL_TASK_CUES = listOf(
            "口播", "撰稿", "脚本", "短视频", "小红书", "公众号", "文案", "润色",
            "合同", "法务", "条款", "财报", "研报", "简历", "面试", "架构设计",
            "需求文档", "prd", "周报", "复盘", "论文", "文献", "sql", "python",
            "kotlin", "rust", "数据分析", "策划案", "营销方案", "英语", "日语", "德语",
            "西班牙语", "翻译成", "专栏", "播客大纲",
        )
    }
}
