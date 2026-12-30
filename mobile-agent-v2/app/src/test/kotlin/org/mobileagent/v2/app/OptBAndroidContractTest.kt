package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.offline.OfflineKbQueryMode
import org.mobileagent.v2.app.offline.OfflineKbRow
import org.mobileagent.v2.app.offline.isFts5UnavailableError
import org.mobileagent.v2.app.offline.offlineKbSchemaDecision
import org.mobileagent.v2.app.offline.scanOfflineKbRows
import org.mobileagent.v2.app.proactive.ProactiveAlert
import org.mobileagent.v2.app.proactive.ProactiveWatcher
import org.mobileagent.v2.app.proactive.ProactiveWatcherCopy
import org.mobileagent.v2.app.proactive.WatcherKind
import org.mobileagent.v2.app.ui.composer.ComposerDraftLayoutPolicy
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsEstopTokens
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.CappedScrollLayoutAction
import org.mobileagent.v2.app.ui.widget.cappedScrollHeightUpdateAction
import java.io.File

/** OPT-B-ANDROID regression contracts for the V36-EMU-QA P1/P2 polish batch. */
class OptBAndroidContractTest {
    @Test
    fun estopReceiptIsThrottledAndDangerTokensStayHighContrast() {
        assertEquals("已物理急停 · 所有控机与语音任务已中止", ESTOP_RECEIPT_TOAST)
        assertEquals(1_500L, ESTOP_RECEIPT_THROTTLE_MS)
        assertTrue(estopReceiptToastDue(nowMs = 10_000L, lastMs = Long.MIN_VALUE))
        assertTrue(estopReceiptToastDue(nowMs = 10_000L, lastMs = 8_500L))
        assertFalse(estopReceiptToastDue(nowMs = 10_000L, lastMs = 9_000L))
        for (palette in listOf(MarsThemeTokens.EYE_CARE_DARK, MarsThemeTokens.EYE_CARE_LIGHT)) {
            assertTrue(MarsColorMath.contrastRatio(MarsEstopTokens.fill(palette), MarsEstopTokens.onFill(palette)) >= 4.5)
            assertFalse(isPureBlackOrWhite(MarsEstopTokens.fill(palette)))
            assertFalse(isPureBlackOrWhite(MarsEstopTokens.onFill(palette)))
        }
    }

    @Test
    fun elderCareUsesWarmPaperSurfaceAndReadableContrast() {
        val paper = MarsThemeTokens.ELDER_CARE_PAPER
        val coldLight = MarsThemeTokens.EYE_CARE_LIGHT
        assertFalse(paper.bgCanvas == coldLight.bgCanvas)
        assertEquals(ElderCareLayoutPolicy.WARM_PAPER_CANVAS, paper.bgCanvas)
        val r = (paper.bgCanvas shr 16) and 0xFF
        val b = paper.bgCanvas and 0xFF
        assertTrue(r > b, "elder canvas must be warm paper, not cold gray-white")
        assertTrue(MarsColorMath.contrastRatio(paper.textPrimary, paper.bgCanvas) >= 7.0)
        assertTrue(MarsColorMath.contrastRatio(paper.textSecondary, paper.bgCanvas) >= 4.5)
        assertFalse(isPureBlackOrWhite(paper.bgCanvas))
        assertTrue(paper.border != paper.borderSubtle, "light card border must be stronger than subtle divider")
    }

    @Test
    fun elderVoiceRetryStopsAfterTwoUnavailableErrorsWithCappedBackoff() {
        val policy = ElderVoiceRetryPolicy
        assertEquals(2, policy.MAX_CONSECUTIVE_UNAVAILABLE)
        assertTrue(policy.isUnavailableError("ASR_SERVICE_UNAVAILABLE"))
        assertTrue(policy.isUnavailableError("语音暂不可用"))
        assertTrue(policy.isUnavailableError("ASR_ERR_5"))
        assertTrue(policy.shouldRetry(0, "ASR_SERVICE_UNAVAILABLE"))
        assertTrue(policy.shouldRetry(1, "ASR_SERVICE_UNAVAILABLE"))
        assertFalse(policy.shouldRetry(2, "ASR_SERVICE_UNAVAILABLE"))
        assertEquals(3_500L, policy.retryDelayMs(0))
        assertEquals(7_000L, policy.retryDelayMs(1))
        assertEquals(14_000L, policy.retryDelayMs(2))
        assertEquals(14_000L, policy.retryDelayMs(9))
        assertEquals(policy.UNAVAILABLE_COPY, policy.micLabel(active = false, notice = "ASR_SERVICE_UNAVAILABLE"))
        assertEquals("正在听，点此停止", policy.micLabel(active = true, notice = "ASR_SERVICE_UNAVAILABLE"))
    }

    @Test
    fun composerDraftCapsVisibleLinesAndScrollsInternally() {
        val policy = ComposerDraftLayoutPolicy
        assertEquals(3, policy.MAX_VISIBLE_LINES)
        assertEquals(48, policy.MIN_CAPSULE_HEIGHT_DP)
        assertEquals(1, policy.lineCount(""))
        assertEquals(1, policy.visibleLines("one line"))
        assertEquals(3, policy.visibleLines("a\nb\nc\nd"))
        assertFalse(policy.needsInternalScroll("a\nb\nc"))
        assertTrue(policy.needsInternalScroll("a\nb\nc\nd"))
    }

    @Test
    fun fts5MissingFallsBackToReadOnlyDocsScanAndPreservesSchemaRejection() {
        val missingModule = IllegalStateException("no such module: fts5")
        assertTrue(isFts5UnavailableError(missingModule))
        assertTrue(isFts5UnavailableError(RuntimeException("probe failed", missingModule)))
        assertFalse(isFts5UnavailableError(IllegalStateException("database disk image is malformed")))
        assertFalse(isFts5UnavailableError(null))

        val fallback = offlineKbSchemaDecision(tableCount = 2, probeError = missingModule)
        assertTrue(fallback.accepted)
        assertEquals(OfflineKbQueryMode.LIKE_FALLBACK, fallback.queryMode)
        assertEquals(OfflineKbQueryMode.FTS5, offlineKbSchemaDecision(2, null).queryMode)
        assertFalse(offlineKbSchemaDecision(1, missingModule).accepted)
        assertFalse(offlineKbSchemaDecision(2, IllegalStateException("malformed")).accepted)

        val rows = listOf(
            OfflineKbRow(1, "a", "外伤止血", "急救", "压迫止血并抬高患肢，持续观察。"),
            OfflineKbRow(2, "b", "心肺复苏", "急救", "确认呼吸后开始胸外按压。"),
            OfflineKbRow(3, "c", "止血带", "急救", "大出血时使用止血带并记录时间。"),
        )
        val hits = scanOfflineKbRows(rows, setOf("止血"), limit = 10)
        assertTrue(hits.isNotEmpty())
        assertEquals(2, hits.size)
        assertEquals("外伤止血", hits.first().title)
        hits.forEach { assertFalse(it.snippet.isBlank()) }
        assertEquals(1, scanOfflineKbRows(rows, setOf("止血"), limit = 1).size)
        assertTrue(scanOfflineKbRows(rows, emptySet(), limit = 10).isEmpty())
    }

    @Test
    fun cappedScrollDefersHeightRelayoutOutOfMeasureAndLayoutPasses() {
        assertEquals(CappedScrollLayoutAction.NONE, cappedScrollHeightUpdateAction(false, false, false))
        assertEquals(CappedScrollLayoutAction.REQUEST_LAYOUT, cappedScrollHeightUpdateAction(true, false, false))
        assertEquals(CappedScrollLayoutAction.POST_REQUEST_LAYOUT, cappedScrollHeightUpdateAction(true, true, false))
        assertEquals(CappedScrollLayoutAction.POST_REQUEST_LAYOUT, cappedScrollHeightUpdateAction(true, false, true))
    }

    @Test
    fun proactiveCopyDeduplicatesStatusAndMapsRawIdsToReadableSources() {
        val watcher = ProactiveWatcher(
            watcherId = "pw_remind_1",
            title = "吃药提醒",
            kind = WatcherKind.REMINDER,
            target = "",
            intervalMinutes = 15,
            enabled = true,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )
        val line = ProactiveWatcherCopy.statusLine(watcher) { "今天 09:00" }
        assertEquals(1, Regex("尚未检查").findAll(line).count())
        assertEquals("每 15 分钟 · 运行中 · 尚未检查", line)

        val failed = watcher.copy(lastStatus = "FAILED", lastCheckedAtMs = 42L, consecutiveFailures = 2)
        assertEquals("每 15 分钟 · 运行中 · 检查失败 · 今天 09:00 · 连续失败 2", ProactiveWatcherCopy.statusLine(failed) { "今天 09:00" })

        val alert = ProactiveAlert(
            alertId = "a1",
            watcherId = "pw_remind_1",
            title = "提醒",
            summary = "",
            createdAtMs = 1L,
            dedupeKey = "k",
        )
        assertEquals("定时提醒 · 吃药提醒", ProactiveWatcherCopy.readableSourceLabel(alert, listOf(watcher)))
        assertEquals("定时提醒", ProactiveWatcherCopy.readableSourceLabel(alert, emptyList()))
        assertEquals("网页变化追踪", ProactiveWatcherCopy.readableSourceLabel(alert.copy(watcherId = "pw_url_x"), emptyList()))
    }

    @Test
    fun sourceContractsCoverP1P2Wiring() {
        val composer = source("ui/widget/MarsDualModeComposerView.kt")
        assertTrue(composer.contains("ComposerDraftLayoutPolicy.MAX_VISIBLE_LINES"))
        assertTrue(composer.contains("isScrollContainer = true"))
        assertTrue(composer.contains("setHorizontallyScrolling(false)"))
        assertTrue(composer.contains("\"打字\""))
        assertTrue(composer.contains("showEmergencyStop && !typing && !sizing.elderCare"))
        assertTrue(source("ElderCareHomeView.kt").contains("MarsThemeTokens.ELDER_CARE_PAPER"))
        assertTrue(source("ElderCareHomeView.kt").contains("ElderCareLayoutPolicy.ESTOP_STOP_HINT"))
        val drawer = source("ui/widget/MarsWorkbenchDrawerView.kt")
        assertTrue(drawer.contains("minimumHeight = dp(48)"))
        assertTrue(drawer.contains("maxOf(touchSize, dp(48))"))
        val space = source("ui/memory/SpaceDetailSheetView.kt")
        assertTrue(space.contains("MarsShape.ERROR_BANNER_RADIUS_DP"))
        assertTrue(space.contains("requestRectangleOnScreen"))
        assertTrue(space.contains("textAction(\"删除\""))
        assertFalse(space.contains("palette.borderSubtle"))
        val main = source("MainActivity.kt")
        assertTrue(main.contains("showKilledReceiptToast(applicationContext)"))
        assertTrue(main.contains("maxLines = if (elderUi) 3 else 2"))
        val watcherPanel = source("proactive/ProactiveWatcherPanelView.kt")
        assertTrue(watcherPanel.contains("elderCare: Boolean = false"))
        assertTrue(watcherPanel.contains("base * 1.25f"))
        assertTrue(source("ui/widget/HorizonPlusPanel.kt").contains("cappedScrollHeightUpdateAction"))
    }

    @Test
    fun settingsPanelSectionIsSplitIntoCohesiveInternalFiles() {
        val host = source("SettingsPanelSection.kt")
        val lines = host.lines().size
        assertTrue(lines <= 3_650, "SettingsPanelSection.kt should drop >= 40% from 6082 lines, was $lines")
        for (name in listOf(
            "SettingsOtaController.kt",
            "SettingsProactiveDialogs.kt",
            "SettingsLocalModelSection.kt",
            "SettingsDynamicIslandSection.kt",
            "SettingsCareDialogs.kt",
        )) {
            assertNotNull(source(name))
        }
        assertTrue(source("SettingsProactiveDialogs.kt").contains("errorBanner"))
        assertTrue(source("SettingsProactiveDialogs.kt").contains("proactiveRejectReasonMessage"))
        assertTrue(source("SettingsOtaController.kt").contains("showOtaSourceDialog"))
        assertTrue(source("SettingsLocalModelSection.kt").contains("buildLocalLlmCatalogCard"))
        assertTrue(source("SettingsDynamicIslandSection.kt").contains("progressTintList"))
        assertTrue(source("SettingsCareDialogs.kt").contains("自动听说话"))
    }

    private fun isPureBlackOrWhite(color: Int): Boolean {
        val r = (color shr 16) and 0xFF
        val g = (color shr 8) and 0xFF
        val b = color and 0xFF
        return (r == 0 && g == 0 && b == 0) || (r == 255 && g == 255 && b == 255)
    }

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }
}