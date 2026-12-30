package org.mobileagent.v2.app.ui.memory

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.memory.SpaceCard
import org.mobileagent.v2.app.memory.SpaceCardKind
import org.mobileagent.v2.app.memory.SpaceChecklistItem
import org.mobileagent.v2.app.memory.SpaceProgress

class SpaceBoardPolicyTest {
    private fun item(
        id: String,
        text: String,
        checked: Boolean = false,
        sortOrder: Int = id.takeLast(1).toIntOrNull() ?: 0,
        updatedAtMs: Long = 1_000L,
    ) = SpaceChecklistItem(
        itemId = "ci-$id",
        workstreamId = "ws-trip",
        text = text,
        checked = checked,
        sortOrder = sortOrder,
        updatedAtMs = updatedAtMs,
    )

    private fun card(
        id: String,
        kind: SpaceCardKind,
        title: String,
        detail: String = "详情",
        updatedAtMs: Long = 1_000L,
    ) = SpaceCard(
        cardId = "card-$id",
        workstreamId = "ws-trip",
        kind = kind,
        title = title,
        detail = detail,
        updatedAtMs = updatedAtMs,
    )

    @Test
    fun templateDefinitionsStayStable() {
        assertEquals(
            listOf("旅行规划", "购物比价", "长期项目", "自定义"),
            SpaceTemplate.values().map { it.label },
        )
        assertEquals("例：日本五日行", SpaceTemplate.TRAVEL.defaultTitleHint)
        assertEquals(
            listOf("确认出行日期与预算", "对比往返机票", "预订住宿", "整理必备清单"),
            SpaceTemplate.TRAVEL.starterChecklist,
        )
        assertEquals("例：选购降噪耳机", SpaceTemplate.SHOPPING.defaultTitleHint)
        assertEquals(
            listOf("明确核心需求与预算上限", "收集 3 个候选型号", "核对保修与退换政策"),
            SpaceTemplate.SHOPPING.starterChecklist,
        )
        assertEquals("例：家庭装修清单", SpaceTemplate.PROJECT.defaultTitleHint)
        assertEquals(
            listOf("拆分关键里程碑", "确认本周下一步", "记录关键约束与决策"),
            SpaceTemplate.PROJECT.starterChecklist,
        )
        assertEquals("空间标题（必填）", SpaceTemplate.CUSTOM.defaultTitleHint)
        assertTrue(SpaceTemplate.CUSTOM.starterChecklist.isEmpty())
    }

    @Test
    fun progressLabelAndResumeAdditionsAreBounded() {
        assertEquals("暂无清单", SpaceBoardPolicy.formatProgressLabel(SpaceProgress(0, 0)))
        assertEquals("暂无清单", SpaceBoardPolicy.formatProgressLabel(SpaceProgress(0, 0).copy(total = 0)))
        assertEquals("已完成 2/4", SpaceBoardPolicy.formatProgressLabel(SpaceProgress(2, 4)))
        assertEquals("已完成 4/4", SpaceBoardPolicy.formatProgressLabel(SpaceProgress(9, 4)))

        val checklist = listOf(
            item("0", "待办 0"),
            item("1", "待办 1", sortOrder = 2),
            item("2", "已完成项", checked = true, sortOrder = 1),
            item("3", "待办 3", sortOrder = 3),
            item("4", "待办 4", sortOrder = 4),
            item("5", "待办 5", sortOrder = 5),
            item("6", "待办 6", sortOrder = 6),
            item("7", "待办 7", sortOrder = 7),
        )
        val cards = listOf(
            card("1", SpaceCardKind.LINK, "链接卡片", updatedAtMs = 9_000L),
            card("2", SpaceCardKind.FACT, "事实卡片", updatedAtMs = 8_000L),
            card("3", SpaceCardKind.PRICE_SNAPSHOT, "比价卡片", updatedAtMs = 7_000L),
            card("4", SpaceCardKind.MILESTONE, "里程碑卡片", updatedAtMs = 6_000L),
            card("5", SpaceCardKind.FACT, "次要事实", updatedAtMs = 1_000L),
        )
        val formatted = SpaceBoardPolicy.formatResumeAdditions(checklist, cards)
        assertTrue(formatted.startsWith("空间看板："))
        assertTrue(formatted.contains("- 待办 0"))
        assertTrue(formatted.contains("- 待办 1"))
        assertTrue(formatted.contains("- 待办 3"))
        assertTrue(formatted.contains("- 待办 4"))
        assertTrue(formatted.contains("- 待办 5"))
        assertFalse(formatted.contains("待办 6"))
        assertFalse(formatted.contains("已完成项"))
        assertTrue(formatted.contains("[里程碑] 里程碑卡片"))
        assertTrue(formatted.contains("[比价] 比价卡片"))
        assertTrue(formatted.contains("[事实] 事实卡片"))
        assertFalse(formatted.contains("链接卡片"))
        assertFalse(formatted.contains("次要事实"))
        assertTrue(formatted.length <= SpaceBoardPolicy.DEFAULT_RESUME_CHAR_BUDGET)

        // Strict character budget: never exceeds the requested budget, including mid-line cuts.
        val budgeted = SpaceBoardPolicy.formatResumeAdditions(checklist, cards, charBudget = 72)
        assertTrue(budgeted.length <= 72, "expected <= 72 chars, got ${budgeted.length}: $budgeted")
        val tiny = SpaceBoardPolicy.formatResumeAdditions(checklist, cards, charBudget = 12)
        assertTrue(tiny.length <= 12)
        assertEquals("", SpaceBoardPolicy.formatResumeAdditions(checklist, cards, charBudget = 0))
        assertEquals("", SpaceBoardPolicy.formatResumeAdditions(emptyList(), emptyList()))
        assertEquals(
            "",
            SpaceBoardPolicy.formatResumeAdditions(listOf(item("1", "已完成项", checked = true)), emptyList()),
        )
        val veryLong = listOf(item("1", "超长内容".repeat(200)))
        val longFormatted = SpaceBoardPolicy.formatResumeAdditions(veryLong, emptyList(), charBudget = 43)
        assertTrue(longFormatted.length <= 43)
    }

    @Test
    fun sourceLevelEyeCareFailClosedAndWiringContract() {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin"))
            .first(File::isDirectory)
        fun source(relative: String): String = File(root, relative).readText()

        val store = source("org/mobileagent/v2/app/memory/SpaceChecklistStore.kt")
        assertTrue(store.contains("CREATE TABLE IF NOT EXISTS space_checklist_items"))
        assertTrue(store.contains("CREATE TABLE IF NOT EXISTS space_cards"))
        assertFalse(store.contains("ALTER TABLE workstream_states"))
        assertFalse(store.contains("CREATE TABLE IF NOT EXISTS workstream_states"))
        assertTrue(store.contains("MAX_CHECKLIST_ITEMS = 30"))
        assertTrue(store.contains("MAX_SPACE_CARDS = 15"))
        assertTrue(store.contains("Gate1TaintScanner.containsTaint"))
        assertTrue(store.contains("ConsumerPreferenceMemory.hasSensitiveOrTaintedContent"))
        assertTrue(store.contains("SensitiveTextRedactor.redact"))
        assertTrue(store.contains("SpaceCardKind { FACT, PRICE_SNAPSHOT, LINK, MILESTONE }"))
        assertTrue(store.contains("progressFor"))
        assertTrue(store.contains("progressByWorkstream"))
        assertTrue(store.contains("seedTemplateItems"))
        assertTrue(store.contains("deleteForWorkstream"))
        assertTrue(store.contains("isAllowedHttpsLink"))

        val policy = source("org/mobileagent/v2/app/ui/memory/SpaceBoardPolicy.kt")
        assertFalse(policy.contains("import android."), "SpaceBoardPolicy must remain pure JVM Kotlin")
        assertFalse(policy.contains("android."))
        assertTrue(policy.contains("enum class SpaceTemplate"))
        assertTrue(policy.contains("formatProgressLabel"))
        assertTrue(policy.contains("formatResumeAdditions"))

        val sheet = source("org/mobileagent/v2/app/ui/memory/SpaceDetailSheetView.kt")
        val pureBlackOrWhite = Regex(
            """Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""",
            RegexOption.IGNORE_CASE,
        )
        val literalColors = Regex("""Color\.(?:parseColor|argb|rgb)\s*\(""")
        assertFalse(pureBlackOrWhite.containsMatchIn(sheet), "sheet contains pure black/white literal")
        assertFalse(literalColors.containsMatchIn(sheet), "sheet contains hardcoded Color.* literal")
        assertFalse(sheet.contains("WebView", ignoreCase = true), "sheet must not use WebView")
        assertTrue(sheet.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(sheet.contains("MarsPalette"))
        assertTrue(sheet.contains("MarsDrawables"))
        assertTrue(sheet.contains("MarsType.TABULAR_NUMS"))
        assertTrue(sheet.contains("MarsDimens.MIN_TOUCH_TARGET_DP"))
        assertTrue(sheet.contains("touchTarget("))
        assertTrue(sheet.contains("ellipsize"))
        assertTrue(sheet.contains("已完成"))
        assertTrue(sheet.contains("关联守望"))
        assertTrue(sheet.contains("空间清单"))
        assertTrue(sheet.contains("关键信息卡片"))
        assertTrue(sheet.contains("添加清单"))
        assertTrue(sheet.contains("添加卡片"))
        assertTrue(sheet.contains("删除"))
        assertTrue(sheet.contains("正在保存"))
        assertTrue(sheet.contains("在对话中继续此空间"))
        assertTrue(sheet.contains("为此空间新建守望"))
        assertTrue(sheet.contains("renderLoading"))
        assertTrue(sheet.contains("renderError"))
        assertTrue(sheet.contains("showValidationError"))

        val module = source("org/mobileagent/v2/app/memory/MemoryRuntimeModule.kt")
        assertTrue(module.contains("val spaceChecklistStore: SpaceChecklistStore by lazy { SpaceChecklistStore(store) }"))

        val assembler = source("org/mobileagent/v2/app/memory/CoreMemoryAssembler.kt")
        assertTrue(assembler.contains("spaceChecklistSummary: String = \"\""))
        assertTrue(assembler.contains("空间看板："))

        val pane = source("org/mobileagent/v2/app/ui/memory/MemoryHubWorkstreamPane.kt")
        assertTrue(pane.contains("SpaceBoardPolicy.formatProgressLabel"))
        assertTrue(pane.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(pane.contains("打开空间看板"))
        assertTrue(pane.contains("onOpenSpaceBoard"))
        assertTrue(pane.contains("SpaceTemplate.values()"))
        assertTrue(pane.contains("onSaveWorkstream(draft, if (existing == null) selectedTemplate else null)"))
        assertTrue(pane.contains("progressForWorkstream"))

        val controller = source("org/mobileagent/v2/app/ui/memory/MemoryHubUiController.kt")
        assertTrue(controller.contains("spaceChecklistStore"))
        assertTrue(controller.contains("seedTemplateItems"))
        assertTrue(controller.contains("deleteForWorkstream"))
        assertTrue(controller.contains("openSpaceBoard"))
        assertTrue(controller.contains("SpaceDetailSheetView"))
        assertTrue(controller.contains("countForWorkstream"))
        assertTrue(controller.contains("clearWorkstreamLink"))
        assertTrue(controller.contains("onCreateSpaceWatcher"))
        assertTrue(controller.contains("showCreateSpaceWatcherDialog"))
        assertTrue(controller.contains("定时提醒"))
        assertTrue(controller.contains("网页变化追踪"))
        assertTrue(controller.contains("宿主机守望"))
        assertTrue(controller.contains("workstreamId = state.workstreamId"))
        assertFalse(controller.contains("proactiveWatcherStore.list().size"))
        assertFalse(pureBlackOrWhite.containsMatchIn(controller))
        assertFalse(literalColors.containsMatchIn(controller))
        assertTrue(controller.contains("dialogHost.palette()"))
        assertTrue(controller.contains("MarsDrawables.roundedRect"))
        assertTrue(controller.contains("palette.surfaceInput"))
        assertTrue(controller.contains("SpaceBoardPolicy.formatResumeAdditions"))
        assertTrue(controller.contains("buildResumePrompt"))

        assertEquals(
            listOf("WORKSTREAMS", "IDENTITY", "LESSONS", "HANDOFF"),
            MemoryHubSection.values().map { it.name },
        )
    }
}