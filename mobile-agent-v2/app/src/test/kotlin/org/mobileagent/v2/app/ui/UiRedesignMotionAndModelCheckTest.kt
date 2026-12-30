package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.buildQuickModelChoices
import org.mobileagent.v2.app.formatChatModelSummary
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.video.VideoAspectRatio
import org.mobileagent.v2.app.video.VideoRenderProgress
import org.mobileagent.v2.app.video.VideoRenderStage
import org.mobileagent.v2.app.ui.motion.MarsPerformanceMode
import org.mobileagent.v2.app.ui.motion.MarsSpringPhysics
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.DragSortGeometry
import org.mobileagent.v2.app.ui.widget.TabularTickerDiff
import org.mobileagent.v2.app.ui.widget.TickerSlot
import java.io.File

class UiRedesignMotionAndModelCheckTest {

    private fun source(relativePath: String): String {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        return File(root, "org/mobileagent/v2/app/$relativePath").readText()
    }

    @Test
    fun `design tokens follow 4dp 8dp grid, type ladder, and precision bezier curves`() {
        assertEquals(4, MarsDimens.SPACE_XXS)
        assertEquals(8, MarsDimens.SPACE_XS)
        assertEquals(12, MarsDimens.SPACE_SM)
        assertEquals(16, MarsDimens.SPACE_MD)
        assertEquals(24, MarsDimens.SPACE_LG)
        assertEquals(32, MarsDimens.SPACE_XL)
        assertEquals(16, MarsDimens.SCREEN_GUTTER_DP)
        assertEquals(12, MarsDimens.TIMELINE_ITEM_GAP_DP)
        assertEquals(16, MarsShape.CARD_RADIUS_DP)
        assertEquals(48, MarsDimens.MIN_TOUCH_TARGET_DP)

        assertEquals(24f, MarsType.DISPLAY_SP)
        assertEquals(18f, MarsType.PAGE_TITLE_SP)
        assertEquals(16f, MarsType.TITLE_SP)
        assertEquals(14f, MarsType.BODY_SP)
        assertEquals(12f, MarsType.CAPTION_SP)
        assertEquals("tnum", MarsType.TABULAR_NUMS)

        assertEquals(MarsEasing(0.22f, 1f, 0.36f, 1f), MarsEasing.PRIMARY_DECEL)
        assertEquals(MarsEasing(0.4f, 0f, 0.2f, 1f), MarsEasing.QUICK_SWITCH)
    }

    @Test
    fun `md3 window size classes cover s24 portrait, dex split, and dex expanded`() {
        assertEquals(WindowSizeClass.COMPACT, ResponsiveContentLayoutPolicy.windowSizeClass(1080, 2.75f))
        assertEquals(WindowSizeClass.MEDIUM, ResponsiveContentLayoutPolicy.windowSizeClass(1400, 2.0f))
        assertEquals(WindowSizeClass.EXPANDED, ResponsiveContentLayoutPolicy.windowSizeClass(1920, 2.0f))
    }

    @Test
    fun `spring physics converges cleanly and degraded mode fails safe`() {
        val spring = MarsSpringPhysics(stiffness = 380f, dampingRatio = 0.78f)
        var x = 0f
        var v = 0f
        repeat(80) {
            val next = spring.step(x, v, 1f, 1f / 60f)
            x = next.value
            v = next.velocity
        }
        assertTrue(spring.isSettled(x, v, 1f), "expected spring to settle at 1.0, got x=$x v=$v")

        assertFalse(MarsPerformanceMode.resolveDegraded(userDegraded = false, animatorsEnabled = true))
        assertTrue(MarsPerformanceMode.resolveDegraded(userDegraded = true, animatorsEnabled = true))
        assertTrue(MarsPerformanceMode.resolveDegraded(userDegraded = false, animatorsEnabled = false))
        assertTrue(MarsPerformanceMode.resolveDegraded(userDegraded = false, animatorsEnabled = true, elderCare = true))
        assertTrue(MarsPerformanceMode.resolveDegraded(userDegraded = false, animatorsEnabled = true, powerSaveMode = true))
    }

    @Test
    fun `tabular ticker tokenizer anchors punctuation and resolves roll direction`() {
        val slots = TabularTickerDiff.tokenize("+2.38%")
        assertEquals(TickerSlot.Fixed('+'), slots[0])
        assertEquals(TickerSlot.Digit('2', 2), slots[1])
        assertEquals(TickerSlot.Fixed('.'), slots[2])
        assertEquals(TickerSlot.Digit('3', 3), slots[3])
        assertEquals(TickerSlot.Digit('8', 8), slots[4])
        assertEquals(TickerSlot.Fixed('%'), slots[5])

        assertEquals(1, TabularTickerDiff.computeRollDirection("+1.20%", "+2.38%"))
        assertEquals(-1, TabularTickerDiff.computeRollDirection("3.942", "3.810"))
    }

    @Test
    fun `drag sort geometry resolves target indices safely and reorders immutably`() {
        val items = listOf("510300.SH", "510500.SH", "159915.SZ", "518880.SH")
        assertEquals(2, DragSortGeometry.resolveTargetIndex(0, 195f, 100f, items.size))
        assertEquals(0, DragSortGeometry.resolveTargetIndex(1, -500f, 100f, items.size))
        assertEquals(3, DragSortGeometry.resolveTargetIndex(1, 900f, 100f, items.size))

        val reordered = DragSortGeometry.reorder(items, 0, 2)
        assertEquals(listOf("510500.SH", "159915.SZ", "510300.SH", "518880.SH"), reordered)
        assertEquals("510300.SH", items[0])
    }

    @Test
    fun `connection check lives inside model configuration with auto-check after save`() {
        val settings = source("SettingsPanelSection.kt")
        val home = settings.substringAfter("private fun buildHomeView()")
            .substringBefore("private fun managedPhoneSummary()")
        assertFalse(home.contains("action(\"检测连接\""), "home card must not host a separate connection check button")

        val modelSection = settings.substringAfter("private fun buildModelOrchestrationSection()")
            .substringBefore("private fun buildVoicePersonaSection(")
        val connUi = source("SettingsModelConnectionUi.kt")
        assertTrue(modelSection.contains("buildModelConnectionStatusRow()"))
        assertTrue(modelSection.contains("buildSaveAndCheckButton"))
        assertTrue(modelSection.contains("autoCheckAfterSave = true"))
        assertTrue(modelSection.contains("buildModelCheckButton(::inspectConnection)"))
        assertTrue(connUi.contains("检测连接并拉取模型"))
        assertTrue(connUi.contains("modelConnectionDot"))
        assertTrue(connUi.contains("modelConnectionResult"))

        val motionKit = source("ui/motion/MarsMotionKit.kt")
        assertTrue(motionKit.contains("Build.VERSION.SDK_INT >= Build.VERSION_CODES.S"))
        assertTrue(motionKit.contains("RenderEffect.createBlurEffect"))

        val appearance = source("SettingsDynamicIslandSection.kt")
        assertTrue(appearance.contains("performanceDegradedMode"))
    }

    @Test
    fun `plus panel quick model switcher deduplicates choices and formats summary`() {
        val choices = buildQuickModelChoices(
            current = "gpt-6.2",
            defaultModel = "gpt-4o-mini",
            discoveredIds = listOf("gpt-6.2", "  ", "claude-sonnet-4", "gpt-4o-mini", "deepseek-chat"),
        )
        assertEquals(listOf("gpt-6.2", "gpt-4o-mini", "claude-sonnet-4", "deepseek-chat"), choices)

        assertEquals("未配置模型 · 点此连接" to false, formatChatModelSummary("OpenAI 官方", "gpt-4o-mini", false))
        assertEquals("OpenAI 官方 · gpt-6.2" to true, formatChatModelSummary("OpenAI 官方", "gpt-6.2", true))

        val plusPanel = source("ui/widget/HorizonPlusPanel.kt")
        assertTrue(plusPanel.contains("onSwitchModel"))
        assertTrue(plusPanel.contains("切换 ▾"))

        val connUi = source("SettingsModelConnectionUi.kt")
        assertTrue(connUi.contains("showQuickModelSwitcherDialog"))
        assertTrue(connUi.contains("刷新模型列表"))
        assertTrue(connUi.contains("切换服务商"))
    }

    @Test
    fun `empty state ambient sheen stays behind particle horizon layer`() {
        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        assertFalse(
            timeline.contains("emptyStateBox.background = AmbientSheenDrawable"),
            "emptyStateBox sits above horizon and must remain transparent",
        )
        assertTrue(
            timeline.contains("timelineRoot.background = AmbientSheenDrawable"),
            "ambient sheen must render on timelineRoot behind the particle planet",
        )
    }

    @Test
    fun `structural ids stay intact, video follow-up stays in chat, and progress card computes percent safely`() {
        val chatStore = source("chat/ChatHistoryStore.kt")
        assertTrue(chatStore.contains("STRUCTURAL_ID_FIELD"))
        assertTrue(chatStore.contains("findSessionByIdOrPrefix"))
        assertTrue(chatStore.contains("createInheritedSession"))

        val orchestrator = source("terminal/WorkstationAgentOrchestrator.kt")
        assertTrue(orchestrator.contains("[REDACTED_PHONE]"))
        assertTrue(orchestrator.contains("DEFAULT_MAX_ROUNDS: Int = 40"))

        assertTrue(MarsRootOrchestrator.shouldKeepVideoRenderInChat("OK 没问题", "《侠女的诞生》6页竖屏分镜渲染管线"))
        assertTrue(MarsRootOrchestrator.shouldKeepVideoRenderInChat("继续生成视频", null))
        assertFalse(MarsRootOrchestrator.shouldKeepVideoRenderInChat("帮我写一个 python 脚本调用 ffmpeg 剪视频", "视频脚本"))

        val progress = VideoRenderProgress(
            videoId = "vid_test",
            title = "侠女的诞生",
            aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
            stage = VideoRenderStage.RENDERING,
            progress = 1.4f,
            currentSlide = 3,
            totalSlides = 6,
            detail = "正在逐帧渲染编码",
            startedAtMs = 1_000L,
            updatedAtMs = 15_200L,
        )
        assertEquals(100, progress.percent)
        assertEquals(2, progress.stage.stepIndex)
        assertEquals("渲染", progress.stage.labelZh)
        assertEquals(0, progress.copy(progress = -0.5f).percent)

        val progressCard = source("video/VideoRenderProgressCardView.kt")
        assertTrue(progressCard.contains("VideoAspectRatio.PORTRAIT_9_16"))
        assertTrue(progressCard.contains("VideoAspectRatio.LANDSCAPE_16_9"))
        assertTrue(progressCard.contains("VideoAspectRatio.SQUARE_1_1"))
    }
}
