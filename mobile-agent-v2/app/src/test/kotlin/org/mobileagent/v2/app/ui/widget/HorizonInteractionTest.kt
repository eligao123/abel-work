package org.mobileagent.v2.app.ui.widget

import org.mobileagent.v2.app.capability.HorizonTool
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.swarm.SwarmTriggerGate
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.spi.voice.VoiceSessionState

class HorizonInteractionTest {
    private fun search(query: String = "", elder: Boolean = false, prices: Boolean = true, developer: Boolean = false) =
        HorizonTool.available(query, elder, prices, developer)

    @Test fun allToolsHaveUniqueManualRoutes() {
        assertEquals(HorizonTool.entries, search(developer = true))
        for (tool in HorizonTool.entries) assertEquals(tool, HorizonTool.navigation("打开 ${tool.title}。"))
        assertTrue(search().containsAll(HorizonTool.favorites))
        assertNull(HorizonTool.navigation("怎么打开知识库"))
        assertNull(HorizonTool.navigation("打开知识库\n打开设置"))
    }

    @Test fun modelSeesOnlyVisibleNavigationTargets() {
        val guide = HorizonTool.modelGuide(elder = false, prices = false, developer = false)
        for (tool in HorizonTool.entries) {
            assertEquals(tool in search(prices = false), tool.title in guide, tool.title)
        }
        assertEquals("", HorizonTool.modelGuide(elder = true, prices = true, developer = true))
    }

    @Test fun careAndDeveloperLocksApplyEvenWhenSearching() {
        assertTrue(search(elder = true, developer = true).isEmpty())
        assertTrue(search("比价", prices = false).isEmpty())
        assertTrue(search("终端").isEmpty())
        assertFalse(HorizonTool.WORKSTATION.permitted(false, true, false))
        assertFalse(HorizonTool.REMOTE.permitted(true, true, true))
    }

    @Test fun searchSupportsDetailsEmptyResetAndLongQueries() {
        assertEquals(listOf(HorizonTool.NOTES), search(" 转写 "))
        assertTrue(search("x".repeat(20000)).isEmpty())
        assertEquals(search(), search("   "))
    }

    @Test fun switchingDraftModesOnlyReplacesOneKnownPrefix() {
        val body = "火星\n" + "轨道".repeat(9000)
        val report = HorizonInteraction.draft("/plan $body", HorizonInteraction.REPORT)
        assertEquals(HorizonInteraction.REPORT + body, report)
        assertEquals(report, HorizonInteraction.draft(report, HorizonInteraction.REPORT))
        assertEquals("/deep $body", HorizonInteraction.draft(report, "/deep "))
        assertEquals("/swarm ", HorizonInteraction.draft("/", "/swarm "))
    }

    @Test fun unrelatedCommandsAndRemoteQueriesStaySeparate() {
        for (draft in listOf("/remote 查询", "/unknown", " /remote", "/plan /unknown")) {
            assertEquals(draft, HorizonInteraction.draft(draft, HorizonInteraction.REPORT))
        }
        assertEquals("日记", HorizonInteraction.draft("日记", HorizonInteraction.REMOTE))
        assertEquals(HorizonInteraction.REMOTE, HorizonInteraction.draft("", HorizonInteraction.REMOTE))
    }

    @Test fun placeholderAloneIsNotATask() {
        for (prefix in listOf(HorizonInteraction.REPORT, HorizonInteraction.SEARCH, "/swarm ", "/plan ")) {
            assertTrue(HorizonInteraction.missingSubject(prefix.trimEnd()))
            assertFalse(HorizonInteraction.missingSubject(prefix + "火星"))
        }
    }

    @Test fun remoteConfigurationDoesNotHijackReports() {
        val text = HorizonInteraction.REPORT + "远端办公趋势"
        assertFalse(AuditedNodeChatTool.offerForChat(text))
        assertTrue(SwarmTriggerGate.shouldConsiderSwarm(text))
        assertTrue(SwarmTriggerGate.isExplicitCommand(" /SWARM\n远端办公趋势"))
        assertFalse(SwarmTriggerGate.isExplicitCommand("/swarming"))
        assertTrue(AuditedNodeChatTool.offerForChat(HorizonInteraction.REMOTE))
        assertFalse(AuditedNodeChatTool.offerForChat("远端工作站是什么？"))
        assertFalse(AuditedNodeChatTool.offerForChat("帮我查一份资料"))
    }

    @Test fun horizonReleasesVoiceStateOnDisconnectOrFailure() {
        assertNull(HorizonInteraction.voiceLabel(VoiceSessionState.IDLE, false))
        assertEquals("正在连接语音…", HorizonInteraction.voiceLabel(VoiceSessionState.CONNECTING, false))
        assertEquals("Abel 正在回答", HorizonInteraction.voiceLabel(VoiceSessionState.SPEAKING, false))
        assertEquals("麦克风已静音", HorizonInteraction.voiceLabel(VoiceSessionState.SPEAKING, true))
        assertNull(HorizonInteraction.voiceLabel(VoiceSessionState.ERROR, true))
        assertNull(HorizonInteraction.voiceLabel(VoiceSessionState.STOPPED, false))
    }

    @Test fun timelineVoiceHorizonIsSuppressedOutsideElderCare() {
        assertEquals(
            "正在连接语音…",
            HorizonInteraction.timelineVoiceLabel(VoiceSessionState.CONNECTING, false, elderCare = true),
        )
        assertEquals(
            "麦克风已静音",
            HorizonInteraction.timelineVoiceLabel(VoiceSessionState.LISTENING, true, elderCare = true),
        )
        assertNull(HorizonInteraction.timelineVoiceLabel(VoiceSessionState.LISTENING, false, elderCare = false))
        assertNull(HorizonInteraction.timelineVoiceLabel(VoiceSessionState.LISTENING, true, elderCare = false))
    }

    @Test fun dayAndNightTargetsAndContrast() {
        assertTrue(HorizonInteraction.touch(false) >= 48)
        assertTrue(HorizonInteraction.touch(true) >= 56)
        for (palette in listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK)) {
            for (bg in listOf(palette.bgCanvas, palette.bgSurface, palette.surfaceElevated)) {
                for (ink in listOf(palette.textPrimary, palette.textSecondary, palette.inkPrimary)) {
                    assertTrue(MarsColorMath.contrastRatio(ink, bg) >= 4.5)
                }
            }
        }
    }

    @Test fun homeSceneFillsSpaceBehindSheetAndClampsOnResize() {
        assertEquals(258 + MarsShape.COMPOSER_RADIUS_DP, HorizonInteraction.sceneHeight(258, false))
        assertEquals(190, HorizonInteraction.sceneHeight(Int.MIN_VALUE, false))
        assertEquals(420, HorizonInteraction.sceneHeight(Int.MAX_VALUE, false))
        assertEquals(260, HorizonInteraction.sceneHeight(65, true))
        assertEquals(488, HorizonInteraction.sceneHeight(488, true))
        assertEquals(600, HorizonInteraction.sceneHeight(1200, true))

        // Cramped states (IME / emergency stop / large font) yield rather than forcing 190/260dp.
        assertEquals(120, HorizonInteraction.adaptiveSceneHeight(availableDp = 120, copyHeightDp = 80, voice = false, cramped = true))
        assertEquals(100, HorizonInteraction.adaptiveSceneHeight(availableDp = 40, copyHeightDp = 80, voice = false, cramped = true))
        assertEquals(150, HorizonInteraction.adaptiveSceneHeight(availableDp = 150, copyHeightDp = 70, voice = true, cramped = true))
    }

    @Test fun toolsAdaptForSplitScreenAndLargeFonts() {
        assertEquals(3, HorizonInteraction.toolColumns(360, 1f))
        assertEquals(2, HorizonInteraction.toolColumns(320, 1f))
        assertEquals(2, HorizonInteraction.toolColumns(360, 1.5f))
        assertEquals(1, HorizonInteraction.toolColumns(270, 1f))
        assertEquals(1, HorizonInteraction.toolColumns(700, 2f))
    }

    @Test fun remoteScopeFollowsDraftAndMenuWithoutTakingOverHome() {
        fun visible(draft: String = "", plus: Boolean = false, slash: Boolean = false, typing: Boolean = true) =
            HorizonInteraction.remoteContext(typing, plus, slash, draft)
        assertFalse(visible())
        assertTrue(visible(plus = true))
        assertTrue(visible(HorizonInteraction.REMOTE))
        assertFalse(visible(HorizonInteraction.REPORT + "远端办公"))
        assertFalse(visible(HorizonInteraction.REMOTE, slash = true))
        assertFalse(visible(HorizonInteraction.REMOTE, typing = false))
    }

    @Test fun voiceButtonAndSearchRetainReadableContrast() {
        for (palette in listOf(MarsThemeTokens.EYE_CARE_LIGHT, MarsThemeTokens.EYE_CARE_DARK)) {
            assertTrue(MarsColorMath.contrastRatio(palette.onFill, palette.accentPrimary) >= 4.5)
            assertTrue(MarsColorMath.contrastRatio(palette.textHint, palette.bgSurfaceAlt) >= 2.5)
            assertTrue(MarsColorMath.contrastRatio(palette.textHint, palette.surfaceElevated) >= 2.5)
        }
    }
}
