package org.mobileagent.v2.app.swarm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.MarsSwarmTraceUiFormatter

class MarsSwarmTraceUiModelTest {

    @Test
    fun formatsCollapsedSummaryDegradedBannerAndHandlesEmptyState() {
        assertNull(MarsSwarmTraceUiFormatter.format(null))
        assertNull(
            MarsSwarmTraceUiFormatter.format(
                SwarmRunSummary(usedSwarm = false, goalSummary = "无", roles = emptyList(), waveCount = 0, totalLatencyMs = 0),
            ),
        )

        val normalSummary = SwarmRunSummary(
            usedSwarm = true,
            goalSummary = "架构与成本多角度对比",
            roles = listOf(
                SwarmRoleTrace("r1", "架构分析", "均衡", SubAgentStatus.SUCCEEDED, 1_420L, effectiveReasoningEffort = ReasoningEffort.MEDIUM),
                SwarmRoleTrace("r2", "风险检查", "极速", SubAgentStatus.SUCCEEDED, 650L, effectiveReasoningEffort = ReasoningEffort.NONE),
                SwarmRoleTrace("r3", "总审校", "深度", SubAgentStatus.SUCCEEDED, 2_130L, effectiveReasoningEffort = ReasoningEffort.HIGH),
            ),
            waveCount = 2,
            totalLatencyMs = 4_200L,
            leaseSwitches = 1,
            degraded = false,
        )
        val ui = MarsSwarmTraceUiFormatter.format(normalSummary)!!
        assertEquals("多角色协作 · 3 个角色 · 4.2s", ui.collapsedSummary)
        assertEquals("2 波次 · 容灾切换 1 次", ui.metaLine)
        assertNull(ui.degradedNotice)
        assertEquals("1.4s", ui.roleRows[0].durationText)
        assertEquals("650ms", ui.roleRows[1].durationText)
        assertEquals("推理: 中", ui.roleRows[0].reasoningEffortText)
        assertEquals("推理: 无", ui.roleRows[1].reasoningEffortText)
        assertEquals("推理: 高", ui.roleRows[2].reasoningEffortText)
        assertEquals("展开", ui.toggleHintCollapsed)
        assertEquals("收起", ui.toggleHintExpanded)

        val degradedUi = MarsSwarmTraceUiFormatter.format(
            normalSummary.copy(
                degraded = true,
                degradedReason = "部分子角色未完成，已降级汇总",
                roles = listOf(
                    SwarmRoleTrace("r1", "架构分析", "均衡", SubAgentStatus.SUCCEEDED, 1_200L),
                    SwarmRoleTrace("r2", "风险检查", "极速", SubAgentStatus.FAILED, 500L),
                ),
            ),
        )!!
        assertEquals("多角色协作（部分降级） · 2 个角色 · 4.2s", degradedUi.collapsedSummary)
        assertEquals(MarsSemantic.WARNING, degradedUi.headerSemantic)
        assertNotNull(degradedUi.degradedNotice)
    }

    @Test
    fun redactsSecretsAndUrlsAndMeetsWcagAaContrastInAllThemes() {
        val secretKey = "sk-trace-secret-token-9999"
        val secretSummary = SwarmRunSummary(
            usedSwarm = true,
            goalSummary = "调用 https://secret.example.test/v1 与 Bearer $secretKey",
            roles = listOf(
                SwarmRoleTrace("r1", "角色 https://a.test/v1 $secretKey", "均衡", SubAgentStatus.SUCCEEDED, 500L),
            ),
            waveCount = 1,
            totalLatencyMs = 500L,
            degraded = true,
            degradedReason = "Authorization: Bearer $secretKey",
        )
        val encoded = SwarmRunSummaryCodec.encodeIntoCardJson(null, secretSummary)!!
        assertFalse(encoded.contains(secretKey))
        assertFalse(encoded.contains("https://"))

        val decoded = SwarmRunSummaryCodec.decodeFromCardJson(encoded)!!
        val ui = MarsSwarmTraceUiFormatter.format(decoded)!!
        assertFalse(ui.goalSubtitle.contains(secretKey))
        assertFalse(ui.goalSubtitle.contains("https://"))
        assertFalse(ui.roleRows.single().displayRole.contains(secretKey))
        assertFalse(ui.degradedNotice.orEmpty().contains(secretKey))

        for (palette in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_DARK_WARM, MarsThemeTokens.EYE_CARE_LIGHT)) {
            val matte = MarsMatteSurfacePolicy.resolve(palette)
            for (semantic in MarsSemantic.entries) {
                val cardColors = MarsSwarmTraceUiFormatter.resolveCardColors(palette, matte, semantic)
                assertTrue(MarsColorMath.contrastRatio(cardColors.titleText, cardColors.containerFill) >= 4.5)
                assertTrue(MarsColorMath.contrastRatio(cardColors.secondaryText, cardColors.containerFill) >= 4.5)
                assertTrue(MarsColorMath.contrastRatio(cardColors.badgeText, cardColors.badgeFill) >= 4.5)

                val (fill, _, text) = MarsSwarmTraceUiFormatter.resolveRoleBadgeColors(palette, semantic)
                assertTrue(MarsColorMath.contrastRatio(text, fill) >= 4.5)
            }
        }
    }
}
