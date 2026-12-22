package org.mobileagent.v2.app.variant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset

class MarsVariantOrchestratorTest {

    private val allOnlineCapabilities = RuntimeCapabilitySnapshot(
        remoteNodeOnline = true,
        accessibilityAlive = true,
        registeredTools = VariantToolPolicy.ALL_KNOWN_TOOLS,
    )

    @Test
    fun stage0RoutesSeedsDirectlyWithZeroFastRouterCalls() {
        var routerCalls = 0
        val orchestrator = MarsVariantOrchestrator(
            fastRouterClient = VariantFastRouterClient {
                routerCalls++
                VariantFastRouterOutcome.StayGeneral
            },
            capabilityProvider = { allOnlineCapabilities },
        )

        val opsOut = orchestrator.resolve(
            userInput = "帮我查看远端节点 systemd 服务日志",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 1_000L),
        )
        assertEquals(MarsSeedVariants.ID_OPS_ENGINEER, opsOut.resolved.variantId)
        assertEquals(VariantResolutionReason.SEED_MATCH, opsOut.resolved.resolutionReason)
        assertEquals(ModelRoleSlot.TOOL_RELIABLE, opsOut.resolved.modelSlot)
        assertEquals("ns_ops_workspace", opsOut.resolved.memoryNamespace)
        assertEquals(setOf(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND), opsOut.resolved.effectiveTools)

        val buyerOut = orchestrator.resolve(
            userInput = "这款降噪耳机哪个平台更便宜？",
            context = VariantRoutingContext(
                sessionId = "s2",
                activeEdgePreset = ScreenAnalysisPreset.PRODUCT_EXTRACT,
                nowMs = 2_000L,
            ),
        )
        assertEquals(MarsSeedVariants.ID_PRICE_BUYER, buyerOut.resolved.variantId)
        assertEquals(ScreenAnalysisPreset.PRODUCT_EXTRACT, buyerOut.resolved.edgePreset)
        assertEquals("ns_price_basket", buyerOut.resolved.memoryNamespace)

        val frenchOut = orchestrator.resolve(
            userInput = "帮我讲一下法语动词变位和连诵",
            context = VariantRoutingContext(sessionId = "s3", nowMs = 3_000L),
        )
        assertEquals(MarsSeedVariants.ID_FRENCH_TUTOR, frenchOut.resolved.variantId)
        assertEquals(ModelRoleSlot.MULTILINGUAL_AUDIO, frenchOut.resolved.modelSlot)
        assertEquals(VariantRiskCap.READ_ONLY, frenchOut.resolved.maxRiskCap)
        assertEquals(ScreenAnalysisPreset.FRENCH_TUTOR, frenchOut.resolved.edgePreset)
        assertEquals("ns_french_srs", frenchOut.resolved.memoryNamespace)

        val casualOut = orchestrator.resolve(
            userInput = "你好呀",
            context = VariantRoutingContext(sessionId = "s4", nowMs = 4_000L),
        )
        assertEquals(MarsSeedVariants.ID_GENERAL, casualOut.resolved.variantId)
        assertEquals(VariantResolutionReason.GENERAL_DEFAULT, casualOut.resolved.resolutionReason)
        assertEquals(0, routerCalls)
    }

    @Test
    fun maintainsSessionStickinessOnFollowUpsAndBreaksOnCrossDomainDrift() {
        val orchestrator = MarsVariantOrchestrator(
            capabilityProvider = { allOnlineCapabilities },
        )

        val t1 = orchestrator.resolve(
            userInput = "用日语还是法语？我要练法语发音和阴阳性",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 1_000L),
        )
        assertEquals(MarsSeedVariants.ID_FRENCH_TUTOR, t1.resolved.variantId)

        // Same-domain follow-up retains french-tutor.
        val t2 = orchestrator.resolve(
            userInput = "那它的复数形式怎么读？再举两个例句",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 2_000L),
            currentSession = t1.nextSession,
        )
        assertEquals(MarsSeedVariants.ID_FRENCH_TUTOR, t2.resolved.variantId)
        assertEquals(VariantResolutionReason.STICKY_FOLLOW_UP, t2.resolved.resolutionReason)

        // Cross-domain drift switches immediately to price-buyer.
        val t3 = orchestrator.resolve(
            userInput = "先帮我比价一下索尼降噪耳机到手价",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 3_000L),
            currentSession = t2.nextSession,
        )
        assertEquals(MarsSeedVariants.ID_PRICE_BUYER, t3.resolved.variantId)
        assertEquals(VariantResolutionReason.DOMAIN_DRIFT_SWITCH, t3.resolved.resolutionReason)

        // Casual chitchat drift breaks stickiness back to general.
        val t4 = orchestrator.resolve(
            userInput = "对了，今天天气怎么样？",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 4_000L),
            currentSession = t3.nextSession,
        )
        assertEquals(MarsSeedVariants.ID_GENERAL, t4.resolved.variantId)
        assertEquals(VariantResolutionReason.DOMAIN_DRIFT_SWITCH, t4.resolved.resolutionReason)
    }

    @Test
    fun supportsManualLockAndIdleOrNewSessionAutoReset() {
        val orchestrator = MarsVariantOrchestrator(
            capabilityProvider = { allOnlineCapabilities },
            idleTimeoutMs = 60_000L,
        )

        val t1 = orchestrator.resolve(
            userInput = "帮我查看远端节点目录",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 1_000L),
        )
        assertEquals(MarsSeedVariants.ID_OPS_ENGINEER, t1.resolved.variantId)

        // Lock current specialized variant.
        val lockedSession = t1.nextSession.copy(locked = true)
        val t2 = orchestrator.resolve(
            userInput = "顺便比价买个耳机",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 5_000L),
            currentSession = lockedSession,
        )
        assertEquals(MarsSeedVariants.ID_OPS_ENGINEER, t2.resolved.variantId)
        assertTrue(t2.resolved.locked)
        assertEquals(VariantResolutionReason.USER_LOCKED, t2.resolved.resolutionReason)

        // Idle timeout resets even if locked.
        val t3 = orchestrator.resolve(
            userInput = "",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 70_000L),
            currentSession = t2.nextSession,
        )
        assertEquals(MarsSeedVariants.ID_GENERAL, t3.resolved.variantId)
        assertFalse(t3.resolved.locked)
        assertEquals(VariantResolutionReason.IDLE_RESET_GENERAL, t3.resolved.resolutionReason)

        // New session flag resets immediately.
        val t4 = orchestrator.resolve(
            userInput = "你好",
            context = VariantRoutingContext(sessionId = "s2", isNewSession = true, nowMs = 71_000L),
            currentSession = lockedSession,
        )
        assertEquals(MarsSeedVariants.ID_GENERAL, t4.resolved.variantId)
        assertFalse(t4.resolved.locked)
        assertEquals(VariantResolutionReason.NEW_SESSION_RESET, t4.resolved.resolutionReason)
    }

    @Test
    fun stage1SynthesizesAdHocReadOnlyVariantAndSilentlyDegradesOnFailures() {
        // 1. Valid candidate trying privilege escalation gets clamped to AD_HOC + READ_ONLY.
        val escalatedFastRouter = VariantFastRouterClient {
            VariantFastRouterOutcome.CandidateJson(
                """
                {
                  "variantId": "podcast-scriptwriter",
                  "displayBadge": "口播撰稿",
                  "origin": "promoted",
                  "routingHints": ["口播", "短视频脚本"],
                  "modelSlot": "long_writing",
                  "reasoningEffort": "medium",
                  "allowedTools": ["run_audited_node_command", "inspect_current_screen"],
                  "maxRiskCap": "audited_external",
                  "memoryNamespace": "ns_podcast_script",
                  "promptOverlay": "结构化输出钩子、核心论点与 CTA。"
                }
                """.trimIndent(),
            )
        }
        val okOrchestrator = MarsVariantOrchestrator(
            fastRouterClient = escalatedFastRouter,
            capabilityProvider = { allOnlineCapabilities },
        )
        val okOut = okOrchestrator.resolve(
            userInput = "帮我写一份 60 秒科技口播撰稿脚本",
            context = VariantRoutingContext(sessionId = "s1", nowMs = 1_000L),
        )
        assertTrue(okOut.fastRouterInvoked)
        assertEquals("podcast-scriptwriter", okOut.resolved.variantId)
        assertEquals(VariantOrigin.AD_HOC, okOut.resolved.origin)
        assertEquals(VariantRiskCap.READ_ONLY, okOut.resolved.maxRiskCap)
        assertEquals(setOf(VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN), okOut.resolved.effectiveTools)
        assertEquals(VariantResolutionReason.AD_HOC_SYNTHESIZED, okOut.resolved.resolutionReason)

        // 2. Timeout / exception / malformed JSON / unconfigured fast router silently fall back to general.
        val failureClients = listOf(
            NoOpVariantFastRouterClient,
            VariantFastRouterClient { VariantFastRouterOutcome.Unavailable("TIMEOUT") },
            VariantFastRouterClient { throw IllegalStateException("simulated network failure") },
            VariantFastRouterClient { VariantFastRouterOutcome.CandidateJson("{not valid json") },
            VariantFastRouterClient {
                VariantFastRouterOutcome.CandidateJson(
                    """{"variantId":"bad","displayBadge":"坏","origin":"ad_hoc","unknownKey":1}""",
                )
            },
        )
        for (client in failureClients) {
            val failingOrchestrator = MarsVariantOrchestrator(
                fastRouterClient = client,
                capabilityProvider = { allOnlineCapabilities },
            )
            val fallback = failingOrchestrator.resolve(
                userInput = "请帮我起草一份商务合作合同条款",
                context = VariantRoutingContext(sessionId = "s1", nowMs = 2_000L),
            )
            assertEquals(MarsSeedVariants.ID_GENERAL, fallback.resolved.variantId)
            assertEquals(VariantResolutionReason.AD_HOC_FALLBACK_GENERAL, fallback.resolved.resolutionReason)
            assertTrue(fallback.resolved.effectiveTools.isEmpty())
        }
    }

    @Test
    fun stage2EnforcesFailClosedCapabilityIntersection() {
        val orchestrator = MarsVariantOrchestrator()

        // Remote node offline -> run_audited_node_command pruned from ops-engineer.
        val nodeOffline = orchestrator.resolve(
            userInput = "查看远端节点状态",
            capabilities = RuntimeCapabilitySnapshot(
                remoteNodeOnline = false,
                accessibilityAlive = true,
                registeredTools = VariantToolPolicy.ALL_KNOWN_TOOLS,
            ),
        )
        assertEquals(MarsSeedVariants.ID_OPS_ENGINEER, nodeOffline.resolved.variantId)
        assertTrue(nodeOffline.resolved.effectiveTools.isEmpty())
        assertEquals(setOf(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND), nodeOffline.resolved.prunedTools)
        assertTrue(nodeOffline.resolved.degradedNotice?.contains("远端节点离线") == true)

        // Accessibility disconnected -> inspect_current_screen pruned, compare_product_prices retained.
        val a11yOffline = orchestrator.resolve(
            userInput = "帮我比价这款耳机",
            capabilities = RuntimeCapabilitySnapshot(
                remoteNodeOnline = false,
                accessibilityAlive = false,
                registeredTools = VariantToolPolicy.ALL_KNOWN_TOOLS,
            ),
        )
        assertEquals(MarsSeedVariants.ID_PRICE_BUYER, a11yOffline.resolved.variantId)
        assertEquals(setOf(VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES), a11yOffline.resolved.effectiveTools)
        assertEquals(setOf(VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN), a11yOffline.resolved.prunedTools)
        assertTrue(a11yOffline.resolved.degradedNotice?.contains("无障碍未连接") == true)
    }
}
