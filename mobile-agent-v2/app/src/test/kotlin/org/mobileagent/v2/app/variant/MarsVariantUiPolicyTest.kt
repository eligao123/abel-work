package org.mobileagent.v2.app.variant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchLayout
import org.mobileagent.v2.app.ui.widget.VariantBadgePolicy
import org.mobileagent.v2.app.ui.widget.VariantBadgeTone
import org.mobileagent.v2.app.ui.widget.VariantSheetFormatter
import java.io.File

class MarsVariantUiPolicyTest {

    @Test
    fun badgeColorsMeetWcagAaAcrossAllPalettesAndNeverUsePureBlackOrWhite() {
        val palettes = listOf(
            "DARK" to MarsThemeTokens.EYE_CARE_DARK,
            "DARK_WARM" to MarsThemeTokens.EYE_CARE_DARK_WARM,
            "LIGHT" to MarsThemeTokens.EYE_CARE_LIGHT,
        )
        val states = listOf(
            VariantBadgePolicy.resolveVisual(
                ResolvedVariant(MarsSeedVariants.GENERAL, emptySet()),
                locked = false,
                hasPromotionSuggestion = false,
            ),
            VariantBadgePolicy.resolveVisual(
                ResolvedVariant(MarsSeedVariants.OPS_ENGINEER, setOf(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND)),
                locked = false,
                hasPromotionSuggestion = false,
            ),
            VariantBadgePolicy.resolveVisual(
                ResolvedVariant(
                    MarsVariantManifest(
                        variantId = "script-writer",
                        displayBadge = "口播撰稿",
                        origin = VariantOrigin.AD_HOC,
                        memoryNamespace = "ns_script",
                    ),
                    emptySet(),
                ),
                locked = true,
                hasPromotionSuggestion = true,
            ),
            VariantBadgePolicy.resolveVisual(
                ResolvedVariant(
                    MarsSeedVariants.OPS_ENGINEER.copy(variantId = "custom-promoted", origin = VariantOrigin.PROMOTED),
                    emptySet(),
                ),
                locked = false,
                hasPromotionSuggestion = false,
            ),
            VariantBadgePolicy.resolveVisual(
                ResolvedVariant(
                    MarsSeedVariants.OPS_ENGINEER,
                    effectiveTools = emptySet(),
                    prunedTools = setOf(VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND),
                    degradedNotice = "远端节点离线",
                ),
                locked = false,
                hasPromotionSuggestion = false,
            ),
        )

        assertEquals(VariantBadgeTone.NEUTRAL_GENERAL, states[0].tone)
        assertEquals("通用", states[0].displayText)
        assertEquals(VariantBadgeTone.SPECIALIZED_SEED, states[1].tone)
        assertEquals(VariantBadgeTone.SPECIALIZED_AD_HOC, states[2].tone)
        assertEquals("专精·口播撰稿", states[2].displayText)
        assertEquals(VariantBadgeTone.SPECIALIZED_PROMOTED, states[3].tone)
        assertEquals(VariantBadgeTone.DEGRADED_WARNING, states[4].tone)

        for ((paletteName, palette) in palettes) {
            for (reduced in listOf(false, true)) {
                val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reduced)
                for (state in states) {
                    val colors = VariantBadgePolicy.resolveColors(palette, state, matte)
                    for (c in listOf(colors.fill, colors.border, colors.text, colors.dot)) {
                        val rgb = c and 0xFFFFFF
                        assertTrue(rgb != 0x000000 && rgb != 0xFFFFFF, "$paletteName used pure black/white")
                    }
                    val contrast = MarsColorMath.contrastRatio(colors.text, colors.fill)
                    assertTrue(
                        contrast >= 4.5,
                        "$paletteName ${state.tone} contrast=$contrast < 4.5",
                    )
                }
            }
        }
    }

    @Test
    fun topBarCenterClusterLeavesRoomForSideTouchTargetsAtNarrowAndWideWidths() {
        for (width in listOf(320, 360, 480, 840)) {
            for (elderCare in listOf(false, true)) {
                val (statusMax, badgeMax) = VariantBadgePolicy.maxLabelWidthsDp(width, elderCare)
                val touch = MarsWorkbenchLayout.touchHeightDp(elderCare)
                val margin = MarsWorkbenchLayout.statusCapsuleMargin(touch, MarsWorkbenchLayout.TOP_BAR_GAP_DP)
                val availableCenter = width - 2 * (4 + margin)
                assertTrue(statusMax >= 52 && badgeMax >= 44)
                assertTrue(statusMax + badgeMax + 69 <= availableCenter, "width=$width elder=$elderCare overflowed")
            }
        }
    }

    @Test
    fun sheetFormatterRedactsSecretsAndHandlesEmptyAndExtremeStats() {
        assertEquals("触发 0 次 · 尚无运行统计", VariantSheetFormatter.formatStats(null))
        assertEquals(
            "触发 10 次 · 正常 9 · 异常/纠偏 1 (10%)",
            VariantSheetFormatter.formatStats(
                VariantUsageStats("v1", triggerCount = 10, cleanCompletionCount = 9, timeoutOrErrorCount = 1),
            ),
        )
        assertEquals("无（纯对话只读）", VariantSheetFormatter.formatTools(emptySet(), emptySet()))
        assertTrue(
            VariantSheetFormatter.formatTools(
                setOf("compare_product_prices"),
                setOf("inspect_current_screen"),
            ).contains("已裁剪"),
        )
        val sanitized = VariantSheetFormatter.sanitizeCopy("Authorization: Bearer sk-abcdef1234567890 shared_key=xyz")
        assertFalse(sanitized.contains("sk-abcdef1234567890"))
        assertFalse(sanitized.contains("shared_key"))
    }

    @Test
    fun sheetFormatterMapsAllKnownToolsToReadableLabelsWithoutFallback() {
        val expectedLabels = mapOf(
            VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE to "知识库检索",
            VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT to "工作区只读",
            VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS to "示教列表",
            VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES to "比价",
            VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN to "读屏",
            VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE to "记录语言笔记",
            VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND to "受审电脑命令",
            VariantToolPolicy.TOOL_MEMORY_SEARCH to "记忆搜索",
            VariantToolPolicy.TOOL_HOST_RAG_SEARCH to "宿主机知识检索",
            VariantToolPolicy.TOOL_ACTIVATE_SPECIALIST to "专精调度",
            VariantToolPolicy.TOOL_DISCOVER_TOOLS to "工具发现",
            VariantToolPolicy.TOOL_RECALL_MEMORY to "记忆召回",
            VariantToolPolicy.TOOL_UPSERT_WORKSTREAM to "任务流更新",
            VariantToolPolicy.TOOL_RECORD_TACTICAL_LESSON to "经验记录",
        )
        assertEquals(14, expectedLabels.size)
        for ((toolId, expectedLabel) in expectedLabels) {
            val actual = VariantSheetFormatter.formatTools(setOf(toolId), emptySet())
            assertEquals(expectedLabel, actual, "unexpected label for $toolId")
            assertFalse(actual.contains("其他受限工具"), "$toolId must not fall back")
        }
    }

    @Test
    fun sheetFormatterDeduplicatesUnknownToolFallbackLabels() {
        val unknownActive = setOf("unknown_tool_a", "unknown_tool_b")
        val unknownPruned = setOf("unknown_tool_c", "unknown_tool_d")
        val formatted = VariantSheetFormatter.formatTools(unknownActive, unknownPruned)
        assertEquals("其他受限工具（已裁剪：其他受限工具）", formatted)
        assertFalse(formatted.contains("其他受限工具、其他受限工具"))
        assertFalse(formatted.contains("其他受限工具（已裁剪：其他受限工具、"))
        assertEquals(
            "其他受限工具",
            VariantSheetFormatter.formatTools(unknownActive, emptySet()),
        )
        assertEquals(
            "无（纯对话只读）（已裁剪：其他受限工具）",
            VariantSheetFormatter.formatTools(emptySet(), unknownPruned),
        )
    }

    @Test
    fun variantUiSourcesRespectMattePolicyTabularNumsAndNoForbiddenTokens() {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        val files = listOf(
            "org/mobileagent/v2/app/ui/widget/MarsVariantUiModel.kt",
            "org/mobileagent/v2/app/ui/widget/MarsVariantBadgeView.kt",
            "org/mobileagent/v2/app/ui/widget/MarsVariantControlSheetView.kt",
        ).map { File(root, it) }

        for (file in files) {
            val text = file.readText()
            assertFalse(text.contains("#000000", ignoreCase = true), "${file.name} must not contain #000000")
            assertFalse(text.contains("#FFFFFF", ignoreCase = true), "${file.name} must not contain #FFFFFF")
            assertFalse(text.contains("MARS_ATMOSPHERE_GRADIENT"), "${file.name} must not use atmosphere gradient")
            assertFalse(text.contains("atmosphereGradient"), "${file.name} must not use atmosphere gradient")
        }

        val badgeSrc = files[1].readText()
        val sheetSrc = files[2].readText()
        assertTrue(badgeSrc.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(badgeSrc.contains("ANIMATOR_DURATION_SCALE"))
        assertTrue(sheetSrc.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(sheetSrc.contains("MarsType.TABULAR_NUMS"))
    }
}
