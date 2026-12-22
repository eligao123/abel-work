package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.input.BackDismissTarget
import org.mobileagent.v2.app.ui.input.BackNavigationStackPolicy
import org.mobileagent.v2.app.ui.input.NewSessionDedupPolicy
import org.mobileagent.v2.app.ui.input.SlashPrefixParser
import org.mobileagent.v2.app.ui.input.TimelineScrollPolicy
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

class MarsErgonomicsTest {

    @Test
    fun jumpToBottomAppearsOnlyBeyondThresholdWhenConversationHasMessages() {
        val thresholdPx = TimelineScrollPolicy.JUMP_TO_BOTTOM_THRESHOLD_DP

        assertFalse(TimelineScrollPolicy.shouldShowJumpToBottom(0, thresholdPx, hasMessages = true))
        assertFalse(TimelineScrollPolicy.shouldShowJumpToBottom(thresholdPx, thresholdPx, hasMessages = true))
        assertTrue(TimelineScrollPolicy.shouldShowJumpToBottom(thresholdPx + 1, thresholdPx, hasMessages = true))
        assertFalse(TimelineScrollPolicy.shouldShowJumpToBottom(thresholdPx + 1, thresholdPx, hasMessages = false))
    }

    @Test
    fun newUserMessageOrFirstStreamingDeltaForcesFollowEvenWhenUserScrolledUp() {
        assertFalse(TimelineScrollPolicy.shouldAutoFollow(userScrolledUp = true, sessionChanged = false))
        assertTrue(TimelineScrollPolicy.shouldAutoFollow(userScrolledUp = true, sessionChanged = true))
        // A newly sent user message always pulls the timeline back to the latest position.
        assertTrue(TimelineScrollPolicy.shouldForceFollowForNewTurn(
            previousUserMessageIds = setOf("u1"),
            currentUserMessageIds = setOf("u1", "u2"),
            previousStreamingReplyIds = emptySet(),
            currentStreamingReplyIds = emptySet(),
        ))
        // The first non-blank streaming delta of a new assistant reply also forces follow.
        assertTrue(TimelineScrollPolicy.shouldForceFollowForNewTurn(
            previousUserMessageIds = setOf("u1", "u2"),
            currentUserMessageIds = setOf("u1", "u2"),
            previousStreamingReplyIds = emptySet(),
            currentStreamingReplyIds = setOf("a1"),
        ))
        // Later deltas of the same reply keep whatever scroll position the user chose.
        assertFalse(TimelineScrollPolicy.shouldForceFollowForNewTurn(
            previousUserMessageIds = setOf("u1", "u2"),
            currentUserMessageIds = setOf("u1", "u2"),
            previousStreamingReplyIds = setOf("a1"),
            currentStreamingReplyIds = setOf("a1"),
        ))
    }

    @Test
    fun emptySessionIsReusedOnlyForAnEmptyIdleChat() {
        assertTrue(NewSessionDedupPolicy.shouldReuseEmptySession(
            hasMessages = false,
            hasLiveTask = false,
            activeTabIsChat = true,
        ))
        assertFalse(NewSessionDedupPolicy.shouldReuseEmptySession(
            hasMessages = true,
            hasLiveTask = false,
            activeTabIsChat = true,
        ))
        assertFalse(NewSessionDedupPolicy.shouldReuseEmptySession(
            hasMessages = false,
            hasLiveTask = true,
            activeTabIsChat = true,
        ))
        assertFalse(NewSessionDedupPolicy.shouldReuseEmptySession(
            hasMessages = false,
            hasLiveTask = false,
            activeTabIsChat = false,
        ))
    }

    @Test
    fun backNavigationResolvesTheTopmostLayerFirst() {
        fun resolve(
            plus: Boolean = false,
            slash: Boolean = false,
            drawer: Boolean = false,
            settings: Boolean = false,
            chat: Boolean = true,
        ) = BackNavigationStackPolicy.resolve(plus, slash, drawer, settings, chat)

        assertEquals(BackDismissTarget.PLUS_PANEL, resolve(plus = true, slash = true, drawer = true, settings = true))
        assertEquals(BackDismissTarget.SLASH_PANEL, resolve(slash = true, drawer = true, settings = true))
        assertEquals(BackDismissTarget.DRAWER, resolve(drawer = true, settings = true))
        assertEquals(BackDismissTarget.SETTINGS_SUBSECTION, resolve(settings = true, chat = false))
        assertEquals(BackDismissTarget.NON_CHAT_TAB, resolve(chat = false))
        assertEquals(BackDismissTarget.SYSTEM_BACK, resolve())
    }

    @Test
    fun slashPrefixQueryUpdatesAsDraftChangesAndFiltersActionsCaseInsensitively() {
        val actions = listOf("Plan a task", "Search the web", "Settings")

        assertEquals("", SlashPrefixParser.extractQuery("/"))
        assertEquals("pl", SlashPrefixParser.extractQuery("/pl"))
        assertEquals(listOf("Plan a task"), SlashPrefixParser.filterActions("pl", actions) { it })
        assertEquals(listOf("Search the web"), SlashPrefixParser.filterActions("WEB", actions) { it })
        assertEquals(actions, SlashPrefixParser.filterActions("", actions) { it })
        assertNull(SlashPrefixParser.extractQuery("hello /pl"))
        assertNull(SlashPrefixParser.extractQuery("/two words"))
        assertNull(SlashPrefixParser.extractQuery("/two\nlines"))
    }

    @Test
    fun drawerThemeActionAdvancesExactlyOneModePerTap() {
        val firstTap = MarsThemeTokens.next(MarsThemeMode.FOLLOW_SYSTEM)
        val secondTap = MarsThemeTokens.next(firstTap)
        val thirdTap = MarsThemeTokens.next(secondTap)

        assertEquals(MarsThemeMode.EYE_CARE_DARK, firstTap)
        assertEquals(MarsThemeMode.EYE_CARE_LIGHT, secondTap)
        assertEquals(MarsThemeMode.FOLLOW_SYSTEM, thirdTap)
    }
}
