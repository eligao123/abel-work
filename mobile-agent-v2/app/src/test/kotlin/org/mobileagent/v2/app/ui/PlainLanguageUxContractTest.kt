package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostAgentCopy
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentCopy
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelErrors
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelBusyAction
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelCopy
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelProbeResult
import org.mobileagent.v2.app.remote.tunnel.HostCapabilities
import org.mobileagent.v2.app.remote.tunnel.PairedHostRecord
import org.mobileagent.v2.app.ui.memory.MemoryHubSection
import org.mobileagent.v2.app.ui.memory.formatLessonCardMeta
import org.mobileagent.v2.app.ui.memory.formatLessonDatePrefix
import org.mobileagent.v2.app.ui.memory.plainMemoryHubSectionLabel
import org.mobileagent.v2.app.ui.widget.MarsReadinessStateResolver
import org.mobileagent.v2.app.ui.widget.STARTER_QUICK_PROMPTS
import org.mobileagent.v2.app.ui.widget.plainVariantNamespace
import org.mobileagent.v2.app.ui.widget.plainVariantResolutionReason
import org.mobileagent.v2.app.ui.widget.plainVariantRiskCap
import org.mobileagent.v2.app.ui.widget.plainVariantStats
import org.mobileagent.v2.app.ui.widget.plainVariantTools
import org.mobileagent.v2.app.variant.VariantResolutionReason
import org.mobileagent.v2.app.variant.VariantRiskCap
import java.io.File
import java.lang.reflect.Modifier
import java.time.ZoneId
import java.time.ZonedDateTime

/** Track UX-PLAIN-COPY: source-level contracts for the five everyday-language UX upgrades. */
class PlainLanguageUxContractTest {
    private val modifiedFiles = listOf(
        "ui/widget/MarsVariantControlSheetView.kt",
        "ui/widget/MarsTimelineCardViews.kt",
        "ui/widget/MarsUnifiedTimelineSection.kt",
        "ui/widget/MarsEdgePanelOverlayView.kt",
        "ui/memory/MemoryHubWorkstreamPane.kt",
        "ui/memory/MemoryHubHandoffDialog.kt",
        "ui/memory/MemoryHubHandoffCoordinator.kt",
        "ui/memory/MemoryHubUiController.kt",
        "remote/tunnel/AbelWorkTunnelDialog.kt",
    )

    private fun source(relativePath: String): String {
        val candidates = listOf(
            File("src/main/kotlin/org/mobileagent/v2/app/$relativePath"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/$relativePath"),
        )
        val file = candidates.firstOrNull { it.isFile }
            ?: error("Could not locate $relativePath from ${File(".").absolutePath}")
        return file.readText(Charsets.UTF_8)
    }

    @Test
    fun `mode sheet uses friendly copy and hides raw ids`() {
        val sheet = source("ui/widget/MarsVariantControlSheetView.kt")
        assertTrue(sheet.contains("titleView.text = \"助手模式\""))
        assertTrue(sheet.contains("\"按你当前要做的事，自动匹配最顺手的工具和安全范围\""))
        assertTrue(sheet.contains("\"自动切换：\""))
        assertTrue(sheet.contains("\"模式策略：\""))
        assertTrue(sheet.contains("\"安全范围：\""))
        assertTrue(sheet.contains("\"可用能力：\""))
        assertTrue(sheet.contains("\"一键切换场景\""))
        assertTrue(sheet.contains("\"常用固定模式\""))
        assertTrue(sheet.contains("\"高频使用某个场景后，会自动收藏在这里方便一键切换。\""))
        assertTrue(sheet.contains("\"固定此模式\""))
        assertTrue(sheet.contains("\"取消固定\""))
        assertTrue(sheet.contains("\"恢复通用\""))

        listOf(
            "装配依据：",
            "模型槽位：",
            "风险封顶：",
            "生效工具：",
            "内置专精切换",
            "已固化常驻变体",
            "锁定当前专精",
            "切回通用",
        ).forEach { jargon ->
            assertFalse(sheet.contains(jargon), "mode sheet jargon must be gone: $jargon")
        }
        assertFalse(sheet.contains("VariantSheetFormatter.formatSummaryLine"), "raw variant ids must not be rendered")
        assertEquals("通用", plainVariantNamespace("ns_general"))
        assertEquals("通用", plainVariantNamespace(" "))
        assertEquals("ns_travel", plainVariantNamespace("ns_travel"))

        assertEquals(
            "默认通用模式",
            plainVariantResolutionReason(VariantResolutionReason.GENERAL_DEFAULT),
        )
        assertEquals("只读，不会改动数据", plainVariantRiskCap(VariantRiskCap.READ_ONLY))
        assertEquals("外部操作会留下记录", plainVariantRiskCap(VariantRiskCap.AUDITED_EXTERNAL))
        assertEquals("仅对话，不改动手机", plainVariantTools("无（纯对话只读）"))
        assertEquals("还没用过", plainVariantStats("触发 0 次 · 尚无运行统计"))
    }

    @Test
    fun `empty home shows four starter quick prompt chips`() {
        assertEquals(
            listOf("点外卖 / 比价", "帮我操作手机", "帮我盯消息提醒", "规划一次行程"),
            STARTER_QUICK_PROMPTS,
        )
        val timeline = source("ui/widget/MarsUnifiedTimelineSection.kt")
        assertTrue(timeline.contains("今天想做点什么？"))
        assertTrue(timeline.contains("buildStarterQuickChips()"))
        assertTrue(timeline.contains("STARTER_QUICK_PROMPTS.chunked(2)"))
        assertTrue(timeline.contains("minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(timeline.contains("MarsMatteSurfacePolicy.resolve(next, reducedMotion = reducedMotion)"))
        assertTrue(
            timeline.contains(
                "chip.background = MarsDrawables.matteCapsule(activity, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp)",
            ),
        )
        assertTrue(timeline.contains("onPrefillPrompt(prompt)"))
        assertTrue(timeline.contains("val visible = showEmpty && pageVisible && !immersiveVoiceVisible && voiceLabel == null"))
        assertTrue(timeline.contains("if (elderCare) return"))
    }

    @Test
    fun `memory hub exposes plain export and preference copy`() {
        assertEquals("空间", plainMemoryHubSectionLabel(MemoryHubSection.WORKSTREAMS))
        assertEquals("偏好", plainMemoryHubSectionLabel(MemoryHubSection.IDENTITY))
        assertEquals("经验", plainMemoryHubSectionLabel(MemoryHubSection.LESSONS))
        assertEquals("导出", plainMemoryHubSectionLabel(MemoryHubSection.HANDOFF))

        val pane = source("ui/memory/MemoryHubWorkstreamPane.kt")
        val dialog = source("ui/memory/MemoryHubHandoffDialog.kt")
        val coordinator = source("ui/memory/MemoryHubHandoffCoordinator.kt")
        val controller = source("ui/memory/MemoryHubUiController.kt")

        assertTrue(pane.contains("MemoryHubWidgets.button(context, palette, \"导出交接\")"))
        assertTrue(pane.contains("\"分组名称（留空默认通用）\""))
        assertTrue(pane.contains("MemoryHubWidgets.label(context, palette, \"分组名称\", 13f)"))
        assertTrue(dialog.contains("\"切换导出目标\""))
        assertTrue(dialog.contains("个人偏好档案"))
        assertTrue(coordinator.contains("\"暂无可导出的空间，请先创建或置顶一个空间\""))
        assertTrue(coordinator.contains("\"已复制交接文档，已静默记录反馈\""))
        assertTrue(controller.contains("applyPlainHubTabLabels(view, elder)"))
        assertTrue(controller.contains("个人偏好档案"))
        listOf(pane, dialog, coordinator, controller).forEach { file ->
            assertFalse(file.contains("转嫁"), "memory hub jargon must be gone")
        }
    }

    @Test
    fun `approval card and edge panel use unmistakable plain labels`() {
        val cards = source("ui/widget/MarsTimelineCardViews.kt")
        assertTrue(cards.contains("text = \"安全确认 · 硬件加密\""))
        assertFalse(cards.contains("text = \"L2 · StrongBox\""), "raw L2 badge must not be visible text")
        assertTrue(cards.contains("contentDescription = \"L2 · StrongBox\""))
        assertTrue(cards.contains("titleView.text = \"记住这条新偏好？\""))
        assertTrue(cards.contains("adoptButton.text = \"记好了\""))
        assertTrue(cards.contains("ignoreButton.text = \"忽略\""))
        assertTrue(cards.contains("titleView.text = \"需要你确认这一步\""))
        assertTrue(cards.contains("text = \"不允许\""))

        val edge = source("ui/widget/MarsEdgePanelOverlayView.kt")
        assertTrue(edge.contains("if (halted) \"已急停\" else \"立即急停\""))
        assertTrue(edge.contains("\"看懂当前页\""))
        assertTrue(edge.contains("\"多图对比\""))
        assertTrue(edge.contains("if (render.voiceLive) \"结束实时语音\" else \"实时语音\""))
        assertTrue(edge.contains("\"回到对话\""))
        listOf(
            "物理急停",
            "拼多屏（最多 4 屏）",
            "切换实时通话",
            "结束实时通话",
            "回到 Abel 对话",
            "\"分析当前页\"",
        ).forEach { oldLabel ->
            assertFalse(edge.contains(oldLabel), "old edge label must be gone: $oldLabel")
        }
    }

    @Test
    fun `remote coding card speaks everyday language`() {
        assertEquals("电脑编程", AbelHostAgentCopy.CARD_TITLE)
        assertEquals("输入需求后，电脑会在隔离目录里完成改动，不会弄乱主分支。", AbelHostAgentCopy.CARD_SUBTITLE)
        assertEquals("让电脑开始做", AbelHostAgentCopy.START_ACTION)
        val dialog = source("remote/tunnel/AbelWorkTunnelDialog.kt")
        assertFalse(dialog.contains("托管外部 CLI"))
        assertFalse(dialog.contains("隔离沙箱"))
    }

    @Test
    fun `modified files contain no forbidden color literals or WebView`() {
        val forbiddenTokens = listOf(
            "Color." + "BLACK",
            "Color." + "WHITE",
            "Color." + "parseColor",
            "Web" + "View",
        )
        val pureZeroHex = "#" + "0".repeat(6)
        val pureMaxHex = "#" + "f".repeat(6)
        val argbZeroHex = "0x[0-9a-f]{2}" + "0".repeat(6)
        val argbMaxHex = "0x[0-9a-f]{2}" + "f".repeat(6)
        val pureEndpointRegex = Regex("(?i)$pureZeroHex|$pureMaxHex|$argbZeroHex|$argbMaxHex")
        for (path in modifiedFiles) {
            val src = source(path)
            forbiddenTokens.forEach { token ->
                assertFalse(src.contains(token), "$path must not contain $token")
            }
            assertFalse(pureEndpointRegex.containsMatchIn(src), "$path must not contain pure endpoint hex literals")
        }
    }

    @Test
    fun `user facing normal mode copy bans engineering jargon`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val sample = sampleLesson(lessonTimestamp(2026, 12, 26, zone))

        assertNoEngineeringJargon(
            "formatLessonCardMeta(normal)",
            formatLessonCardMeta(sample, developerMode = false, zoneId = zone),
        )
        assertNoEngineeringJargon(
            "formatLessonDatePrefix",
            formatLessonDatePrefix(sample.updatedAtMs, zone),
        )
        stringConstantsOf(AbelHostAgentCopy).forEach { (name, value) ->
            assertNoEngineeringJargon("AbelHostAgentCopy.$name", value)
        }
        stringConstantsOf(AbelWorkTunnelCopy).forEach { (name, value) ->
            assertNoEngineeringJargon("AbelWorkTunnelCopy.$name", value)
        }

        val host = sampleHost()
        val probe = AbelWorkTunnelProbeResult(
            hostNodeId = host.hostNodeId,
            healthy = true,
            latencyMs = 128L,
            hostVersion = host.capabilities.version,
            hostOs = host.capabilities.os,
            hostArch = host.capabilities.arch,
            doctorOk = true,
        )
        listOf(
            "entrySummary empty" to AbelWorkTunnelCopy.entrySummary(emptyList(), developerMode = false),
            "entrySummary" to AbelWorkTunnelCopy.entrySummary(listOf(host), developerMode = false),
            "dialogHeadline" to AbelWorkTunnelCopy.dialogHeadline(listOf(host), developerMode = false),
            "hostTitle" to AbelWorkTunnelCopy.hostTitle(host),
            "hostSelectedMessage" to AbelWorkTunnelCopy.hostSelectedMessage(host),
            "hostCapabilitySummary" to AbelWorkTunnelCopy.hostCapabilitySummary(host, developerMode = false),
            "pairSuccessMessage" to AbelWorkTunnelCopy.pairSuccessMessage(host, developerMode = false),
            "probeSummary" to AbelWorkTunnelCopy.probeSummary(probe, developerMode = false),
            "estopSuccessMessage" to AbelWorkTunnelCopy.estopSuccessMessage(2),
            "estopUnavailableMessage" to AbelWorkTunnelCopy.estopUnavailableMessage(),
            "busyMessage" to AbelWorkTunnelCopy.busyMessage(AbelWorkTunnelBusyAction.PROBING),
            "errorMessage" to AbelWorkTunnelCopy.errorMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, developerMode = false),
            "backendNotice" to AbelWorkTunnelCopy.nativeBackendNotice(ready = false),
        ).forEach { (label, text) ->
            assertNoEngineeringJargon("AbelWorkTunnelCopy $label", text)
        }
        STARTER_QUICK_PROMPTS.forEach { prompt ->
            assertNoEngineeringJargon("STARTER_QUICK_PROMPTS", prompt)
        }
    }

    @Test
    fun `memory lesson card hides developer telemetry unless developerMode is enabled`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val stamp = lessonTimestamp(2026, 12, 26, zone)
        val lesson = sampleLesson(stamp)

        assertEquals("12 月 26 日学到", formatLessonDatePrefix(stamp, zone))
        assertEquals("最近学到", formatLessonDatePrefix(0L, zone))
        assertEquals("最近学到", formatLessonDatePrefix(-5L, zone))

        val normal = formatLessonCardMeta(lesson, developerMode = false, zoneId = zone)
        assertEquals("12 月 26 日学到", normal)
        listOf("命中", "置信度", "com.example.chat", "对话", "0.87", "4").forEach { hidden ->
            assertFalse(normal.contains(hidden), "normal lesson caption leaked developer telemetry '$hidden': $normal")
        }

        val developer = formatLessonCardMeta(lesson, developerMode = true, zoneId = zone)
        assertTrue(developer.contains("12 月 26 日学到"), "developer caption should keep the date: $developer")
        assertTrue(developer.contains("命中 4"), "developer caption should include hit count: $developer")
        assertTrue(developer.contains("置信度 0.87"), "developer caption should include confidence: $developer")
        assertTrue(developer.contains("com.example.chat"), "developer caption should include the package: $developer")
        assertTrue(developer.contains("对话"), "developer caption should include the scope label: $developer")

        val pane = source("ui/memory/MemoryHubWorkstreamPane.kt")
        val metaStart = pane.indexOf("internal fun formatLessonCardMeta(")
        assertTrue(metaStart >= 0, "formatLessonCardMeta helper must live in MemoryHubWorkstreamPane.kt")
        val metaEnd = pane.indexOf("\n}", metaStart).takeIf { it > metaStart } ?: pane.length
        val metaBody = pane.substring(metaStart, metaEnd)
        val normalReturn = metaBody.indexOf("if (!developerMode) return")
        assertTrue(normalReturn >= 0, "formatLessonCardMeta must early-return plain copy in normal mode")
        val normalReturnLineEnd = metaBody.indexOf('\n', normalReturn)
        val developerMetaBranch = metaBody.substring(normalReturnLineEnd + 1)
        assertTrue(developerMetaBranch.contains("命中"), "hit count must live in the developer branch")
        assertTrue(developerMetaBranch.contains("置信度"), "confidence must live in the developer branch")

        val renderStart = pane.indexOf("private fun renderLessons()")
        val renderEnd = pane.indexOf("private fun renderNotes()", renderStart)
        assertTrue(renderStart >= 0 && renderEnd > renderStart, "renderLessons block must exist")
        val renderBody = pane.substring(renderStart, renderEnd)
        val devIf = renderBody.indexOf("if (developerMode) {")
        val devElse = renderBody.indexOf("} else {", devIf)
        assertTrue(devIf >= 0 && devElse > devIf, "renderLessons must branch on developerMode")
        val developerCardBlock = renderBody.substring(devIf, devElse)
        val normalCardBlock = renderBody.substring(devElse)

        assertTrue(developerCardBlock.contains("formatLessonCardMeta(lesson, developerMode = true)"))
        assertTrue(developerCardBlock.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(normalCardBlock.contains("formatLessonDatePrefix(lesson.updatedAtMs)"))
        assertTrue(normalCardBlock.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        listOf("formatLessonCardMeta", "命中", "置信度", "appPackage", "scopeLabel").forEach { forbidden ->
            assertFalse(normalCardBlock.contains(forbidden), "normal lesson card must not expose '$forbidden'")
        }
        assertEquals(0, Regex("命中").findAll(renderBody).count(), "renderLessons must not inline hit metrics")
        assertEquals(0, Regex("置信度").findAll(renderBody).count(), "renderLessons must not inline confidence metrics")
        assertEquals(1, Regex("命中").findAll(pane).count(), "hit metric copy must appear once, inside developer branch")
        assertEquals(1, Regex("置信度").findAll(pane).count(), "confidence copy must appear once, inside developer branch")
    }

    @Test
    fun `plain ux helper enforces card action budget and short captions`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val sample = sampleLesson(lessonTimestamp(2026, 12, 26, zone))

        assertThrows(AssertionError::class.java) {
            assertSimpleCardBudget("two primaries", "短说明", primaryActionCount = 2, visibleActionCount = 1)
        }
        assertThrows(AssertionError::class.java) {
            assertSimpleCardBudget("too many actions", "短说明", primaryActionCount = 1, visibleActionCount = 4)
        }
        assertThrows(AssertionError::class.java) {
            assertSimpleCardBudget("long caption", "说".repeat(41), primaryActionCount = 1, visibleActionCount = 1)
        }
        assertSimpleCardBudget("boundary", "说".repeat(40), primaryActionCount = 1, visibleActionCount = 3)

        // MemoryHubLessonsPane: one plain caption and a single secondary delete action.
        assertSimpleCardBudget(
            cardName = "MemoryHubLessonsPane lesson card",
            caption = formatLessonCardMeta(sample, developerMode = false, zoneId = zone),
            primaryActionCount = 0,
            visibleActionCount = 1,
        )
        val pane = source("ui/memory/MemoryHubWorkstreamPane.kt")
        val renderStart = pane.indexOf("private fun renderLessons()")
        val renderEnd = pane.indexOf("private fun renderNotes()", renderStart)
        val renderBody = pane.substring(renderStart, renderEnd)
        assertEquals(1, Regex("MemoryHubWidgets\\.button\\(").findAll(renderBody).count())
        assertTrue(renderBody.contains("\"删除\""))
        assertTrue(pane.contains("minHeight = dp(context, 48)"))

        // MarsReadinessCardView: three visible actions at most, two-step headline stays short.
        val readiness = source("ui/widget/MarsReadinessCardView.kt")
        assertEquals(3, Regex("actionButton\\(\"").findAll(readiness).count())
        assertSimpleCardBudget(
            cardName = "MarsReadinessCardView two-step",
            caption = MarsReadinessStateResolver.HEADLINE_TWO_STEPS,
            primaryActionCount = 1,
            visibleActionCount = 3,
        )
        assertSimpleCardBudget(
            cardName = "MarsReadinessCardView model step",
            caption = MarsReadinessStateResolver.HEADLINE_MODEL_ONLY,
            primaryActionCount = 1,
            visibleActionCount = 2,
        )

        // AbelChatHostAgentCardView: each state keeps one primary action and at most three visible actions.
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView proposed",
            caption = AbelChatHostAgentCopy.TITLE_PROPOSED,
            primaryActionCount = 1,
            visibleActionCount = 3,
        )
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView starting",
            caption = AbelChatHostAgentCopy.TITLE_STARTING,
            primaryActionCount = 1,
            visibleActionCount = 2,
        )
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView running",
            caption = AbelChatHostAgentCopy.TITLE_RUNNING,
            primaryActionCount = 0,
            visibleActionCount = 2,
        )
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView completed",
            caption = AbelChatHostAgentCopy.TITLE_COMPLETED,
            primaryActionCount = 1,
            visibleActionCount = 2,
        )
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView failed",
            caption = AbelChatHostAgentCopy.TITLE_FAILED,
            primaryActionCount = 0,
            visibleActionCount = 2,
        )
        assertSimpleCardBudget(
            cardName = "AbelChatHostAgentCardView isolation hint",
            caption = AbelChatHostAgentCopy.ISOLATION_HINT,
            primaryActionCount = 0,
            visibleActionCount = 0,
        )
    }
}

private val bannedEngineeringJargon = listOf("SHA-256", "描述符", "签发", "置信度", "endpoint", "token")

private fun assertNoEngineeringJargon(label: String, text: String) {
    bannedEngineeringJargon.forEach { jargon ->
        assertFalse(
            text.contains(jargon, ignoreCase = true),
            "$label must not expose engineering jargon '$jargon': $text",
        )
    }
}

/**
 * Pure budget gate for simplified cards: at most one primary action, at most three visible
 * actions, and a caption that fits on one short line.
 */
internal fun assertSimpleCardBudget(
    cardName: String,
    caption: String,
    primaryActionCount: Int,
    visibleActionCount: Int,
) {
    assertTrue(
        primaryActionCount <= 1,
        "$cardName must keep at most 1 primary action, got $primaryActionCount",
    )
    assertTrue(
        visibleActionCount <= 3,
        "$cardName must keep at most 3 visible actions, got $visibleActionCount",
    )
    assertTrue(
        caption.length <= 40,
        "$cardName caption must stay within 40 chars, got ${caption.length}: $caption",
    )
}

private fun stringConstantsOf(target: Any): List<Pair<String, String>> =
    target::class.java.declaredFields
        .filter { it.type == String::class.java }
        .mapNotNull { field ->
            field.isAccessible = true
            val owner = if (Modifier.isStatic(field.modifiers)) null else target
            (field.get(owner) as? String)?.let { field.name to it }
        }

private fun lessonTimestamp(year: Int, month: Int, day: Int, zone: ZoneId): Long =
    ZonedDateTime.of(year, month, day, 9, 30, 0, 0, zone).toInstant().toEpochMilli()

private fun sampleLesson(updatedAtMs: Long): AgentLesson = AgentLesson(
    lessonId = "lesson-1",
    scope = LessonScope.CHAT,
    appPackage = "com.example.chat",
    triggerPattern = "点发送没反应",
    pitfallSummary = "按钮被键盘挡住",
    resolutionAdvice = "先收起键盘再点发送",
    source = LessonSource.USER_CORRECTION,
    confidenceScore = 0.87,
    hitCount = 4,
    failureCount = 0,
    createdAtMs = updatedAtMs,
    updatedAtMs = updatedAtMs,
)

private fun sampleHost(): PairedHostRecord = PairedHostRecord(
    hostNodeId = "a".repeat(64),
    displayLabel = "书房主机",
    fingerprint = "1a2b3c4d",
    pairedAtEpochMs = 1_000L,
    capabilities = HostCapabilities(
        version = "0.1.0",
        os = "linux",
        arch = "x86_64",
        supportedTiers = listOf("read_only", "dry_run", "gated"),
    ),
)
