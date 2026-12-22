package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.widget.MarkdownBlock
import org.mobileagent.v2.app.ui.widget.MarsMarkdownParser
import org.mobileagent.v2.kernel.JdbcSqliteStore
import java.nio.file.Path

class HarnessChatAndTopicTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun topicClassifierCoversAllFiveHumanCategoriesAndRedactsSecrets() {
        val life = SessionTopicClassifier.classify("帮我点一杯少冰拿铁外卖")
        assertEquals(ChatTopicCategory.LIFE_ERRANDS, life.category)
        assertTrue(life.title.length <= SessionTopicClassifier.MAX_TITLE_CHARS)

        val eng = SessionTopicClassifier.classify("/plan 用 Python 写一个双均线量化回测脚本并跑单测")
        assertEquals(ChatTopicCategory.ENGINEERING, eng.category)

        val research = SessionTopicClassifier.classify("帮我对比一下 Codex 和 Antigravity 的架构与参数优缺点")
        assertEquals(ChatTopicCategory.RESEARCH, research.category)

        val device = SessionTopicClassifier.classify("帮我查看本机存储空间并打开蓝牙设置")
        assertEquals(ChatTopicCategory.DEVICE_SYSTEM, device.category)

        val chat = SessionTopicClassifier.classify("今天心情不错，陪我聊聊天吧")
        assertEquals(ChatTopicCategory.GENERAL_CHAT, chat.category)

        val redacted = SessionTopicClassifier.classify("我的密码是 superSecret123456 帮我记一下")
        assertFalse("superSecret123456" in redacted.title)
        assertFalse("superSecret123456" in redacted.summary)
    }

    @Test
    fun legacyChatSessionsMigrateCleanlyBackfillTopicsAndRespectManualLock() {
        val dbPath = tempDir.resolve("legacy-chat.db").toString()
        // 1) Simulate an old pre-upgrade DB schema without topic_* columns
        JdbcSqliteStore.open(dbPath).use { db ->
            db.transaction {
                execute(
                    """CREATE TABLE chat_sessions (
                       session_id TEXT PRIMARY KEY, title TEXT NOT NULL, channel_origin TEXT NOT NULL,
                       created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0)""",
                )
                execute(
                    """CREATE TABLE chat_messages (
                       message_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, role TEXT NOT NULL, kind TEXT NOT NULL,
                       content TEXT NOT NULL, card_json TEXT, created_at_ms INTEGER NOT NULL)""",
                )
                execute(
                    "INSERT INTO chat_sessions (session_id, title, channel_origin, created_at_ms, updated_at_ms, pinned) VALUES (?, ?, ?, ?, ?, ?)",
                    listOf("s-legacy", "新会话", "TEXT", 100L, 100L, 0),
                )
                execute(
                    "INSERT INTO chat_messages (message_id, session_id, role, kind, content, card_json, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?)",
                    listOf("m-1", "s-legacy", "USER", "TEXT", "帮我重构 Kotlin 数据库模块", null, 100L),
                )
            }
        }

        // 2) Open with upgraded ChatHistoryStore -> ALTER TABLE runs cleanly + lazy backfill categorizes legacy session
        JdbcSqliteStore.open(dbPath).use { db ->
            val store = ChatHistoryStore(db)
            val updatedCount = store.backfillUncategorizedTopics()
            assertEquals(1, updatedCount)

            val migrated = store.listSessions().single()
            assertEquals(ChatTopicCategory.ENGINEERING, migrated.topicCategory)
            assertTrue(migrated.title.contains("重构"))
            assertFalse(migrated.topicLocked)

            // 3) Manual re-classification sets topicLocked = true and blocks future automatic overwrites
            assertTrue(store.setManualTopicCategory("s-legacy", ChatTopicCategory.RESEARCH))
            store.autoUpdateTopic("s-legacy", "帮我点外卖奶茶", routeHint = "MODE1_GUI")
            val locked = store.listSessions().single()
            assertEquals(ChatTopicCategory.RESEARCH, locked.topicCategory)
            assertTrue(locked.topicLocked)
        }
    }

    @Test
    fun markdownParserHandlesHeadingsListsParagraphsAndFencedCodeBlocks() {
        val sample = """
            ## 执行摘要
            已完成 **两段式语音导购** 与 `OverlayVoiceRelayController` 接入。
            - 支持 300ms 延迟开麦
            - 支持 6 秒静默自动收麦
            ```kotlin
            val ok = true
            println(ok)
            ```
        """.trimIndent()

        assertTrue(MarsMarkdownParser.hasRichMarkdown(sample))
        val blocks = MarsMarkdownParser.parse(sample)
        assertEquals(4, blocks.size)
        assertEquals(MarkdownBlock.Heading(2, "执行摘要"), blocks[0])
        assertTrue(blocks[1] is MarkdownBlock.Paragraph)
        assertEquals(MarkdownBlock.BulletList(listOf("支持 300ms 延迟开麦", "支持 6 秒静默自动收麦")), blocks[2])
        assertEquals(MarkdownBlock.CodeBlock("kotlin", "val ok = true\nprintln(ok)"), blocks[3])
    }

    @Test
    fun quietGrayAndSoftWhiteThemeMaintainsLowSaturationAndHighReadability() {
        val light = MarsThemeTokens.EYE_CARE_LIGHT
        val dark = MarsThemeTokens.EYE_CARE_DARK

        // Warm basalt and sandstone surfaces keep a low RGB channel spread.
        fun channelSpread(color: Int): Int {
            val r = MarsColorMath.red(color)
            val g = MarsColorMath.green(color)
            val b = MarsColorMath.blue(color)
            return maxOf(r, g, b) - minOf(r, g, b)
        }
        assertTrue(channelSpread(light.bgCanvas) <= 12)
        assertTrue(channelSpread(light.bgSurface) <= 20)
        assertTrue(channelSpread(light.bgUserBubble) <= 26)
        assertTrue(channelSpread(dark.bgCanvas) <= 6)
        assertTrue(channelSpread(dark.bgSurface) <= 10)
        assertTrue(MarsColorMath.contrastRatio(light.textPrimary, light.bgCanvas) >= 13.0)
        assertTrue(MarsColorMath.contrastRatio(dark.textPrimary, dark.bgCanvas) >= 12.0)
    }
}
