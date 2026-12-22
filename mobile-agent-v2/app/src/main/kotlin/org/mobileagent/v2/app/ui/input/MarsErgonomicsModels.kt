package org.mobileagent.v2.app.ui.input

import kotlin.math.abs

enum class BackDismissTarget { PLUS_PANEL, SLASH_PANEL, DRAWER, SETTINGS_SUBSECTION, NON_CHAT_TAB, SYSTEM_BACK }

object BackNavigationStackPolicy {
    fun resolve(
        plusPanelOpen: Boolean,
        slashPanelOpen: Boolean,
        drawerOpen: Boolean,
        inSettingsSubsection: Boolean,
        activeTabIsChat: Boolean,
    ): BackDismissTarget = when {
        plusPanelOpen -> BackDismissTarget.PLUS_PANEL
        slashPanelOpen -> BackDismissTarget.SLASH_PANEL
        drawerOpen -> BackDismissTarget.DRAWER
        inSettingsSubsection -> BackDismissTarget.SETTINGS_SUBSECTION
        !activeTabIsChat -> BackDismissTarget.NON_CHAT_TAB
        else -> BackDismissTarget.SYSTEM_BACK
    }
}

object TimelineScrollPolicy {
    const val JUMP_TO_BOTTOM_THRESHOLD_DP = 120

    fun shouldShowJumpToBottom(distanceFromBottomPx: Int, thresholdPx: Int, hasMessages: Boolean): Boolean =
        hasMessages && distanceFromBottomPx > thresholdPx

    fun shouldAutoFollow(userScrolledUp: Boolean, sessionChanged: Boolean): Boolean =
        sessionChanged || !userScrolledUp

    /**
     * A brand-new user message or the first streaming delta of a reply always pulls the
     * timeline back to the latest position, even if the user was browsing older history.
     */
    fun shouldForceFollowForNewTurn(
        previousUserMessageIds: Set<String>,
        currentUserMessageIds: Set<String>,
        previousStreamingReplyIds: Set<String>,
        currentStreamingReplyIds: Set<String>,
    ): Boolean =
        (currentUserMessageIds - previousUserMessageIds).isNotEmpty() ||
            (currentStreamingReplyIds - previousStreamingReplyIds).isNotEmpty()
}

object NewSessionDedupPolicy {
    fun shouldReuseEmptySession(hasMessages: Boolean, hasLiveTask: Boolean, activeTabIsChat: Boolean): Boolean =
        activeTabIsChat && !hasMessages && !hasLiveTask
}

object SlashPrefixParser {
    fun extractQuery(draft: String): String? =
        if (draft.startsWith("/") && !draft.contains('\n') && !draft.contains(' ')) draft.substring(1).trim()
        else null

    fun <T> filterActions(query: String, items: List<T>, searchableText: (T) -> String): List<T> =
        if (query.isBlank()) items else items.filter { searchableText(it).contains(query, ignoreCase = true) }
}

object DrawerSwipeGesturePolicy {
    const val SYSTEM_BACK_GUARD_DP = 28
    const val OPEN_MAX_START_X_DP = 96
    const val TRIGGER_DX_DP = 44

    fun shouldOpenFromRightSwipe(
        startX: Float,
        dx: Float,
        dy: Float,
        edgeGuardPx: Float,
        maxStartXPx: Float,
        triggerDxPx: Float,
    ): Boolean =
        startX >= edgeGuardPx && startX <= maxStartXPx && dx >= triggerDxPx && abs(dx) >= 1.6f * abs(dy)

    fun shouldCloseFromLeftSwipe(dx: Float, dy: Float, triggerDxPx: Float): Boolean =
        dx <= -triggerDxPx && abs(dx) >= 1.6f * abs(dy)
}

object MessageActionOverflowPolicy {
    const val COMPACT_WIDTH_DP = 380f

    fun foldSecondaryActions(availableWidthDp: Float, elderCare: Boolean): Boolean =
        elderCare || availableWidthDp < COMPACT_WIDTH_DP
}
