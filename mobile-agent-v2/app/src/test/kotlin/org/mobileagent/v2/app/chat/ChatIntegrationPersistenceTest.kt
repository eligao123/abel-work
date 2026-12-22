package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class ChatIntegrationPersistenceTest {
    @TempDir lateinit var directory: Path

    @Test
    fun partitionedEditsAndMemoryDeletionSurviveReloadingALegacyArchive() {
        val path = directory.resolve("soul")
        val db = JvmChatStore(path)
        val soul = SoulDocumentStore(db)
        db.transaction {
            execute(
                "INSERT INTO soul_versions (updated_at_ms, entries_json) VALUES (?, ?)",
                listOf(100L, """["下次选冷萃","记住我喜欢少冰"]"""),
            )
        }
        val baseline = soul.document().systemBaseline
        val saved = soul.saveEditable("回复请用简洁中文\n我喜欢冷饮")
        assertEquals("回复请用简洁中文\n我喜欢冷饮", saved.userEditable)
        assertEquals(baseline, saved.systemBaseline)
        assertEquals(listOf("下次选冷萃", "记住我喜欢少冰"), saved.autoMemory)
        assertTrue(soul.promptSummary().startsWith(saved.userEditable))

        val reloaded = SoulDocumentStore(JvmChatStore(path))
        val edited = reloaded.deleteAutoMemory("下次选冷萃")
        assertEquals(saved.userEditable, edited.userEditable)
        assertEquals(baseline, edited.systemBaseline)
        assertEquals(listOf("记住我喜欢少冰"), edited.autoMemory)
        val blank = reloaded.saveEditable("")
        assertEquals("", blank.userEditable)
        assertEquals(edited.autoMemory, blank.autoMemory)
        assertEquals(baseline, blank.systemBaseline)
    }

    @Test
    fun emptyCallKeepsItsRecordAndDoesNotInsertAnEmptySummaryCard() {
        val history = ChatHistoryStore(JvmChatStore(directory.resolve("history")))
        val session = history.createSession("chat")
        val empty = VoiceCallRecord("call0", session.sessionId, "fixture", 1, 2, "hangup", "", durationSeconds = 0, turnCount = 0)
        assertTrue(history.finishVoiceCall(empty))
        assertFalse(history.finishVoiceCall(empty))
        assertEquals("call0", history.loadVoiceCalls(session.sessionId).single().callId)
        assertTrue(history.loadMessages(session.sessionId).isEmpty())

        assertTrue(history.finishVoiceCall(empty.copy(callId = "call1", turnCount = 1, sanitizedSummary = "我：你好")))
        assertEquals(ChatMessageKind.VOICE_CALL_SUMMARY, history.loadMessages(session.sessionId).single().kind)
    }

    @Test
    fun userAttachmentPreviewPersistsOnlyItsThumbnailAndName() {
        val history = ChatHistoryStore(JvmChatStore(directory.resolve("attachments")))
        val session = history.createSession("chat")
        val attached = ChatAttachment.Image("照片.jpg", byteArrayOf(1, 2, 3), byteArrayOf(4, 5, 6))
        history.appendMessage(
            session.sessionId, ChatRole.USER, ChatMessageKind.TEXT, "看一下这张图片",
            cardJson = ChatAttachmentPreview.from(attached).encode(),
        )
        val message = history.loadMessages(session.sessionId).single()
        val preview = checkNotNull(ChatAttachmentPreview.decode(message.cardJson))
        assertEquals(attached.name, preview.name)
        assertArrayEquals(attached.thumbnail, preview.thumbnail)
        assertFalse("AQID" in checkNotNull(message.cardJson))
    }
}
