package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class OfficeToolsUiControllerTest {
    @Test
    fun exportOptionsAndFileNamesRespectDeveloperGateAndPathSafety() {
        val normal = OfficeToolsUiPolicy.exportOptions(developerShortcutsEnabled = false)
        val developer = OfficeToolsUiPolicy.exportOptions(developerShortcutsEnabled = true)
        assertEquals(5, normal.size)
        assertEquals(6, developer.size)
        assertEquals(OfficeExportFormat.WEBHOOK, developer.last().format)

        assertEquals("exports/mars-message.docx", OfficeToolsUiPolicy.exportRelativePath("message-1234", OfficeExportFormat.DOCX))
        assertEquals("exports/mars-abc.pdf", OfficeToolsUiPolicy.exportRelativePath("abc/../../unsafe", OfficeExportFormat.PDF))
        assertNull(OfficeToolsUiPolicy.exportRelativePath("message-1234", OfficeExportFormat.CALENDAR))

        assertTrue(OfficeToolsUiPolicy.isSafeExportRelativePath("exports/mars-message.docx"))
        assertFalse(OfficeToolsUiPolicy.isSafeExportRelativePath("exports/../message.docx"))
        assertFalse(OfficeToolsUiPolicy.isSafeExportRelativePath("exports/mars-message.exe"))
    }

    @Test
    fun webhookConfigurationIsIgnoredWithoutDeveloperAccessAndConfiguredBeforeSending() {
        assertEquals(
            OfficeWebhookAction.IGNORE,
            OfficeToolsUiPolicy.webhookAction("https://example.test/hook", developerShortcutsEnabled = false),
        )
        assertEquals(
            OfficeWebhookAction.CONFIGURE,
            OfficeToolsUiPolicy.webhookAction(" ", developerShortcutsEnabled = true),
        )
        assertEquals(
            OfficeWebhookAction.SEND,
            OfficeToolsUiPolicy.webhookAction("https://example.test/hook", developerShortcutsEnabled = true),
        )
    }

    @Test
    fun knowledgeBaseSelectionAndMeetingStateConvergeToExplicitActions() {
        assertEquals(KnowledgeBaseSelectionAction.IMPORT, OfficeToolsUiPolicy.knowledgeBaseSelection(0, 2))
        assertEquals(KnowledgeBaseSelectionAction.DOCUMENT, OfficeToolsUiPolicy.knowledgeBaseSelection(2, 2))
        assertEquals(KnowledgeBaseSelectionAction.IGNORE, OfficeToolsUiPolicy.knowledgeBaseSelection(3, 2))
        assertEquals(KnowledgeBaseSelectionAction.IGNORE, OfficeToolsUiPolicy.knowledgeBaseSelection(-1, 2))

        assertEquals(MeetingMinutesAction.FINISH, OfficeToolsUiPolicy.meetingMinutesAction(active = true))
        assertEquals(MeetingMinutesAction.START, OfficeToolsUiPolicy.meetingMinutesAction(active = false))
    }
}
