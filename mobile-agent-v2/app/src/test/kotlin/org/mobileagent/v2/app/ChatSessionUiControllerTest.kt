package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class ChatSessionUiControllerTest {
    @Test
    fun loadedTimelineOnlyAppliesToTheRuntimeActiveSession() {
        assertTrue(ChatSessionUiPolicy.isLoadedSessionActive("session-a", "session-a"))
        assertFalse(ChatSessionUiPolicy.isLoadedSessionActive("session-a", "session-b"))
        assertFalse(ChatSessionUiPolicy.isLoadedSessionActive("session-a", null))
    }

    @Test
    fun deletingTheActiveSessionRequiresClearingTheOwnerSelection() {
        assertEquals(
            ChatSessionSelectionAction.CLEAR_ACTIVE,
            ChatSessionUiPolicy.selectionAfterDelete("session-a", "session-a"),
        )
        assertEquals(
            ChatSessionSelectionAction.KEEP_ACTIVE,
            ChatSessionUiPolicy.selectionAfterDelete("session-a", "session-b"),
        )
        assertEquals(
            ChatSessionSelectionAction.KEEP_ACTIVE,
            ChatSessionUiPolicy.selectionAfterDelete("session-a", null),
        )
    }

    @Test
    fun mainActivityInjectsPrivateChatSessionHostWithoutImplementingTheInternalContract() {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        val activity = File(root, "org/mobileagent/v2/app/MainActivity.kt").readText()

        assertTrue(activity.contains("class MainActivity : ComponentActivity() {"))
        assertFalse(activity.contains("class MainActivity : ComponentActivity(), ChatSessionUiHost"))
        assertTrue(activity.contains("private val chatSessionHost = object : ChatSessionUiHost"))
        assertTrue(activity.contains("mainDialogHost,\n            chatSessionHost,"))
        assertTrue(activity.contains("internal fun renderLiveConversation(sessionId: String)"))
        assertTrue(activity.contains("internal fun dispatchEdgeTaskText(text: String): Boolean"))
        assertTrue(activity.contains("private fun workstationModeSwitchEnabled() = !runtime.elderCare"))
    }
}
