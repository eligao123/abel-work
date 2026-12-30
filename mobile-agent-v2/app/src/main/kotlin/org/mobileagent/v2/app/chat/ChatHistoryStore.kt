package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.research.WebResearchContext
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.util.Locale
import java.util.UUID

enum class ChatRole { USER, ASSISTANT, SYSTEM }

enum class ChatMessageKind {
    TEXT, VOICE_TRANSCRIPT, VOICE_CALL_SUMMARY, TASK_CARD, L2_APPROVAL_CARD,
    PRICE_TABLE_CARD, STEERING_NOTE, SOUL_DIFF_CARD, WEB_RESEARCH_PROGRESS, WEB_RESEARCH_REPORT,
    WORKSTATION_PLAN_CARD, WORKSTATION_DELIVERY_CARD, REMOTE_COMMAND_CONFIRMATION_CARD,
    VIDEO_DELIVERY_CARD,
}

enum class ChatChannel { TEXT, VOICE }

/** 会话种类：MAIN 进入主会话抽屉；SIDE 为 24h 临时只读旁路会话，绝不污染主列表。 */
enum class ChatSessionKind { MAIN, SIDE }

data class ChatSession(
    val sessionId: String,
    val title: String,
    val channelOrigin: ChatChannel,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val pinned: Boolean,
    val topicCategory: ChatTopicCategory = ChatTopicCategory.GENERAL_CHAT,
    val topicSummary: String = "",
    val topicLocked: Boolean = false,
    val parentSessionId: String? = null,
    val sessionKind: ChatSessionKind = ChatSessionKind.MAIN,
    val expiresAtMs: Long = 0L,
)

data class ChatMessage(
    val messageId: String,
    val sessionId: String,
    val role: ChatRole,
    val kind: ChatMessageKind,
    val content: String,
    val cardJson: String?,
    val createdAtMs: Long,
    val usage: TokenUsageSnapshot? = null,
    val voiceElapsedMs: Long? = null,
    val isStreaming: Boolean = false,
    // Transient assistant job state. Only the settled summary is persisted in cardJson.
    val swarmProgress: org.mobileagent.v2.app.swarm.SwarmLiveProgress? = null,
)

data class ChatSearchHit(val sessionId: String, val messageId: String?, val snippet: String)

data class VoiceCallRecord(
    val callId: String,
    val sessionId: String,
    val engineId: String,
    val startedAtMs: Long,
    val endedAtMs: Long,
    val endReason: String,
    val sanitizedSummary: String,
    val usageJson: String? = null,
    val durationSeconds: Int? = null,
    val turnCount: Int? = null,
    val usage: TokenUsageSnapshot? = null,
)

class ChatHistoryStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS chat_sessions (
                   session_id TEXT PRIMARY KEY, title TEXT NOT NULL, channel_origin TEXT NOT NULL,
                   created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, pinned INTEGER NOT NULL DEFAULT 0,
                   topic_category TEXT NOT NULL DEFAULT 'GENERAL_CHAT',
                   topic_summary TEXT NOT NULL DEFAULT '',
                   topic_locked INTEGER NOT NULL DEFAULT 0,
                   parent_session_id TEXT,
                   session_kind TEXT NOT NULL DEFAULT 'MAIN',
                   expires_at_ms INTEGER NOT NULL DEFAULT 0)""",
            )
            runCatching {
                val cols = query("PRAGMA table_info(chat_sessions)").mapNotNull { it["name"] as? String }.toSet()
                if (cols.isNotEmpty()) {
                    if ("topic_category" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN topic_category TEXT NOT NULL DEFAULT 'GENERAL_CHAT'")
                    }
                    if ("topic_summary" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN topic_summary TEXT NOT NULL DEFAULT ''")
                    }
                    if ("topic_locked" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN topic_locked INTEGER NOT NULL DEFAULT 0")
                    }
                    if ("parent_session_id" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN parent_session_id TEXT")
                    }
                    if ("session_kind" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN session_kind TEXT NOT NULL DEFAULT 'MAIN'")
                    }
                    if ("expires_at_ms" !in cols) {
                        execute("ALTER TABLE chat_sessions ADD COLUMN expires_at_ms INTEGER NOT NULL DEFAULT 0")
                    }
                }
            }
            execute(
                """CREATE TABLE IF NOT EXISTS chat_messages (
                   message_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, role TEXT NOT NULL, kind TEXT NOT NULL,
                   content TEXT NOT NULL, card_json TEXT, created_at_ms INTEGER NOT NULL)""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS voice_call_records (
                   call_id TEXT PRIMARY KEY, session_id TEXT NOT NULL, engine_id TEXT NOT NULL,
                   started_at_ms INTEGER NOT NULL, ended_at_ms INTEGER NOT NULL, end_reason TEXT NOT NULL,
                   sanitized_summary TEXT NOT NULL, usage_json TEXT)""",
            )
            execute("CREATE INDEX IF NOT EXISTS chat_messages_session_time ON chat_messages(session_id, created_at_ms)")
            execute("CREATE INDEX IF NOT EXISTS chat_messages_content ON chat_messages(content)")
            execute("CREATE INDEX IF NOT EXISTS voice_call_records_session ON voice_call_records(session_id, started_at_ms)")
        }
    }

    fun createSession(title: String, channelOrigin: ChatChannel = ChatChannel.TEXT): ChatSession =
        store.transaction { insertSession(title, channelOrigin) }

    internal fun currentOrCreateSession(channelOrigin: ChatChannel): ChatSession = store.transaction {
        query("$SESSION_LIST LIMIT 1").singleOrNull()?.let(::decodeSession)
            ?: insertSession("新会话", channelOrigin)
    }

    fun listSessions(): List<ChatSession> = store.transaction { query(SESSION_LIST).map(::decodeSession) }

    fun findSessionByIdOrPrefix(idOrPrefix: String): ChatSession? {
        val cleaned = idOrPrefix.trim().removePrefix("conversation://").trim()
        if (cleaned.isEmpty()) return null
        val sessions = listSessions()
        sessions.firstOrNull { it.sessionId.equals(cleaned, ignoreCase = true) }?.let { return it }
        if (cleaned.length < 6) return null
        return sessions.firstOrNull { it.sessionId.startsWith(cleaned, ignoreCase = true) }
    }

    fun buildInheritedContextPrompt(
        source: ChatSession,
        maxMessages: Int = 8,
        maxChars: Int = 2_400,
    ): String {
        val recent = loadMessages(source.sessionId, limit = (maxMessages * 2).coerceAtLeast(16))
            .filter { (it.role == ChatRole.USER || it.role == ChatRole.ASSISTANT) && it.kind == ChatMessageKind.TEXT && it.content.isNotBlank() }
            .takeLast(maxMessages)
        val header = "【继承自旧对话】标题：${source.title}\n来源会话 ID：${source.sessionId}\n"
        if (recent.isEmpty()) return "${header}暂无可摘要的文本消息，你可以继续在此对话中推进。"
        val lines = mutableListOf<String>()
        var used = header.length + 24
        for (msg in recent) {
            val speaker = if (msg.role == ChatRole.USER) "用户" else "Abel"
            val snippet = msg.content.replace(Regex("\\s+"), " ").trim().take(280)
            val line = "- $speaker：$snippet"
            if (used + line.length + 1 > maxChars && lines.isNotEmpty()) break
            lines += line
            used += line.length + 1
        }
        return buildString {
            append(header)
            append("\n近期关键上下文：\n")
            append(lines.joinToString("\n"))
        }
    }

    fun createInheritedSession(sourceSessionIdOrPrefix: String): Pair<ChatSession, ChatSession>? {
        val source = findSessionByIdOrPrefix(sourceSessionIdOrPrefix) ?: return null
        val summary = buildInheritedContextPrompt(source)
        val created = createSession("续接 · ${source.title.take(24)}")
        appendMessage(created.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, summary)
        return created to source
    }

    /** 创建 24h 临时旁路会话（session_kind = SIDE，不进入主会话列表）。 */
    fun createSideSession(
        parentSessionId: String,
        title: String = "顺便问",
        channelOrigin: ChatChannel = ChatChannel.TEXT,
        ttlMs: Long = DEFAULT_SIDE_TTL_MS,
    ): ChatSession = store.transaction {
        val now = nowMs()
        insertSession(
            title = title,
            channel = channelOrigin,
            parentSessionId = parentSessionId,
            sessionKind = ChatSessionKind.SIDE,
            expiresAtMs = now + ttlMs.coerceAtLeast(0L),
        )
    }

    /** 仅返回该主线会话下尚未过期的 SIDE 旁路会话。 */
    fun listSideSessions(parentSessionId: String): List<ChatSession> = store.transaction {
        val now = nowMs()
        query(
            """SELECT * FROM chat_sessions WHERE session_kind = 'SIDE' AND parent_session_id = ?
               AND (expires_at_ms <= 0 OR expires_at_ms > ?) ORDER BY updated_at_ms DESC, rowid DESC""",
            listOf(parentSessionId, now),
        ).map(::decodeSession)
    }

    /** 清理过期 SIDE 旁路会话及其 chat_messages；绝不动 MAIN 会话。返回删除的旁路会话数。 */
    fun pruneExpiredSideSessions(now: Long = nowMs()): Int = store.transaction {
        execute(
            """DELETE FROM chat_messages WHERE session_id IN (
                   SELECT session_id FROM chat_sessions
                   WHERE session_kind = 'SIDE' AND expires_at_ms > 0 AND expires_at_ms <= ?)""",
            listOf(now),
        )
        execute(
            "DELETE FROM chat_sessions WHERE session_kind = 'SIDE' AND expires_at_ms > 0 AND expires_at_ms <= ?",
            listOf(now),
        )
    }

    /**
     * 把旁路结论摘要注入主线会话。使用 USER + STEERING_NOTE 写入，
     * 主线下一次 conversationHistory 会带上该条（SYSTEM 角色不会进入模型历史）。
     */
    fun appendSideSummaryToParent(parentSessionId: String, summary: String): ChatMessage? {
        val cleaned = clean(summary).take(SIDE_SUMMARY_MAX_CHARS)
        if (cleaned.isEmpty()) return null
        return store.transaction {
            val row = query("SELECT session_kind FROM chat_sessions WHERE session_id = ?", listOf(parentSessionId))
                .singleOrNull() ?: return@transaction null
            if ((row["session_kind"] as? String) == ChatSessionKind.SIDE.name) return@transaction null
            val message = ChatMessage(
                messageId = UUID.randomUUID().toString(),
                sessionId = parentSessionId,
                role = ChatRole.USER,
                kind = ChatMessageKind.STEERING_NOTE,
                content = cleaned,
                cardJson = null,
                createdAtMs = nowMs(),
            )
            insertMessage(message)
            message
        }
    }

    internal fun loadPendingSoulProposal(sessionId: String, messageId: String): SoulDiffProposal? = store.transaction {
        val row = query(
            "SELECT card_json FROM chat_messages WHERE session_id = ? AND message_id = ? AND role = 'SYSTEM' AND kind = 'SOUL_DIFF_CARD'",
            listOf(sessionId, messageId),
        ).singleOrNull() ?: return@transaction null
        val fields = json.parseObject(row.string("card_json"))
        val base = (fields.getValue("baseVersion") as StrictJsonCodec.JsonNumber).asLongOrNull() ?: return@transaction null
        fun strings(key: String) = (fields.getValue(key) as List<*>).map { it as String }
        SoulDiffProposal(base, strings("additions"), strings("removals"))
    }

    internal fun dismissSoulProposal(sessionId: String, messageId: String): Boolean = store.transaction {
        execute(
            "DELETE FROM chat_messages WHERE session_id = ? AND message_id = ? AND role = 'SYSTEM' AND kind = 'SOUL_DIFF_CARD'",
            listOf(sessionId, messageId),
        ) == 1
    }

    fun renameSession(sessionId: String, title: String): Boolean = store.transaction {
        execute(
            "UPDATE chat_sessions SET title = ?, topic_locked = 1, updated_at_ms = max(updated_at_ms, ?) WHERE session_id = ?",
            listOf(cleanTitle(title), nowMs(), sessionId),
        ) == 1
    }

    /** Manually sets a session's Topic category and locks it against automatic re-classification. */
    fun setManualTopicCategory(sessionId: String, category: ChatTopicCategory): Boolean = store.transaction {
        execute(
            "UPDATE chat_sessions SET topic_category = ?, topic_locked = 1 WHERE session_id = ?",
            listOf(category.name, sessionId),
        ) == 1
    }

    /**
     * Automatically updates a session's title, 1-line summary, and Topic category from conversation content.
     * Respects [ChatSession.topicLocked] so manual renames or manual re-classifications are never overwritten.
     */
    fun autoUpdateTopic(
        sessionId: String,
        userText: String,
        assistantReply: String? = null,
        routeHint: String? = null,
    ): ChatSession? = store.transaction {
        val row = query("SELECT * FROM chat_sessions WHERE session_id = ?", listOf(sessionId)).singleOrNull()
            ?: return@transaction null
        val current = decodeSession(row)
        val computed = SessionTopicClassifier.classify(userText, assistantReply, routeHint)
        if (current.topicLocked) {
            val nextSummary = if (current.topicSummary.isBlank() && computed.summary.isNotBlank()) {
                clean(computed.summary).take(80)
            } else {
                current.topicSummary
            }
            if (nextSummary != current.topicSummary) {
                execute(
                    "UPDATE chat_sessions SET topic_summary = ? WHERE session_id = ?",
                    listOf(nextSummary, sessionId),
                )
            }
            return@transaction current.copy(topicSummary = nextSummary)
        }
        val shouldReplaceTitle = isGenericTitle(current.title) || current.topicSummary.isBlank()
        val nextTitle = if (shouldReplaceTitle) cleanTitle(computed.title) else current.title
        val nextSummary = clean(computed.summary).take(80)
        val nextCategory = if (current.topicCategory == ChatTopicCategory.GENERAL_CHAT || routeHint != null) {
            computed.category
        } else {
            current.topicCategory
        }
        execute(
            "UPDATE chat_sessions SET title = ?, topic_category = ?, topic_summary = ? WHERE session_id = ?",
            listOf(nextTitle, nextCategory.name, nextSummary, sessionId),
        )
        current.copy(title = nextTitle, topicCategory = nextCategory, topicSummary = nextSummary)
    }

    /** Lazily classifies older sessions that have not yet been summarized/categorized. */
    fun backfillUncategorizedTopics(maxSessions: Int = 30): Int = store.transaction {
        val candidates = query(
            "SELECT * FROM chat_sessions WHERE topic_locked = 0 AND topic_summary = '' ORDER BY updated_at_ms DESC LIMIT ?",
            listOf(maxSessions.coerceIn(1, 100)),
        ).map(::decodeSession)
        var updated = 0
        for (session in candidates) {
            val firstUser = query(
                "SELECT content FROM chat_messages WHERE session_id = ? AND role = 'USER' ORDER BY created_at_ms ASC, rowid ASC LIMIT 1",
                listOf(session.sessionId),
            ).singleOrNull()?.get("content") as? String ?: continue
            val firstReply = query(
                "SELECT content FROM chat_messages WHERE session_id = ? AND role = 'ASSISTANT' ORDER BY created_at_ms ASC, rowid ASC LIMIT 1",
                listOf(session.sessionId),
            ).singleOrNull()?.get("content") as? String
            val computed = SessionTopicClassifier.classify(firstUser, firstReply)
            val nextTitle = if (isGenericTitle(session.title)) cleanTitle(computed.title) else session.title
            val nextSummary = clean(computed.summary).take(80)
            execute(
                "UPDATE chat_sessions SET title = ?, topic_category = ?, topic_summary = ? WHERE session_id = ?",
                listOf(nextTitle, computed.category.name, nextSummary, session.sessionId),
            )
            updated++
        }
        updated
    }

    fun setPinned(sessionId: String, pinned: Boolean): Boolean = store.transaction {
        execute("UPDATE chat_sessions SET pinned = ? WHERE session_id = ?", listOf(if (pinned) 1 else 0, sessionId)) == 1
    }

    fun deleteSession(sessionId: String): Boolean = store.transaction {
        execute("DELETE FROM voice_call_records WHERE session_id = ?", listOf(sessionId))
        execute("DELETE FROM chat_messages WHERE session_id = ?", listOf(sessionId))
        execute("DELETE FROM chat_sessions WHERE session_id = ?", listOf(sessionId)) == 1
    }

    fun appendMessage(
        sessionId: String,
        role: ChatRole,
        kind: ChatMessageKind,
        content: String,
        cardJson: String? = null,
        createdAtMs: Long = nowMs(),
        usage: TokenUsageSnapshot? = null,
        voiceElapsedMs: Long? = null,
        messageId: String = UUID.randomUUID().toString(),
    ): ChatMessage? {
        val message = ChatMessage(
            messageId, sessionId, role, kind, clean(content), cleanJson(cardJson), createdAtMs, usage, voiceElapsedMs,
        )
        return store.transaction {
            if (!sessionExists(sessionId)) return@transaction null
            insertMessage(message)
            message
        }
    }

    fun deleteMessage(sessionId: String, messageId: String): Boolean = store.transaction {
        execute(
            "DELETE FROM chat_messages WHERE message_id = ? AND session_id = ?",
            listOf(messageId, sessionId),
        ) == 1
    }

    /** Inserts a timeline card message or updates its content/card_json in-place (preserving created_at_ms). */
    fun upsertMessage(
        sessionId: String,
        role: ChatRole,
        kind: ChatMessageKind,
        content: String,
        cardJson: String? = null,
        createdAtMs: Long = nowMs(),
        usage: TokenUsageSnapshot? = null,
        messageId: String,
    ): ChatMessage? {
        val cleanContent = clean(content)
        val cleanCard = cleanJson(cardJson)
        return store.transaction {
            if (!sessionExists(sessionId)) return@transaction null
            val existing = query(
                "SELECT created_at_ms FROM chat_messages WHERE message_id = ? AND session_id = ?",
                listOf(messageId, sessionId),
            ).singleOrNull()
            if (existing != null) {
                val origTs = (existing["created_at_ms"] as Number).toLong()
                val updated = ChatMessage(messageId, sessionId, role, kind, cleanContent, cleanCard, origTs, usage, null)
                val encodedCard = ChatMessageMetadata.encode(updated)
                execute(
                    "UPDATE chat_messages SET content = ?, card_json = ? WHERE message_id = ? AND session_id = ?",
                    listOf(cleanContent, encodedCard, messageId, sessionId),
                )
                execute(
                    "UPDATE chat_sessions SET updated_at_ms = max(updated_at_ms, ?) WHERE session_id = ?",
                    listOf(nowMs(), sessionId),
                )
                updated
            } else {
                val message = ChatMessage(messageId, sessionId, role, kind, cleanContent, cleanCard, createdAtMs, usage, null)
                insertMessage(message)
                message
            }
        }
    }

    /** Atomically transforms a message's card_json without touching content, role, or created_at_ms. */
    internal fun updateMessageCardJson(
        sessionId: String,
        messageId: String,
        transform: (String?) -> String?,
    ): Boolean = store.transaction {
        val existing = query(
            "SELECT card_json FROM chat_messages WHERE message_id = ? AND session_id = ?",
            listOf(messageId, sessionId),
        ).singleOrNull() ?: return@transaction false
        val currentRaw = existing["card_json"] as? String
        val updatedRaw = cleanJson(transform(currentRaw))
        if (updatedRaw == currentRaw) return@transaction false
        execute(
            "UPDATE chat_messages SET card_json = ? WHERE message_id = ? AND session_id = ?",
            listOf(updatedRaw, messageId, sessionId),
        ) == 1
    }

    /** Updates a saved confirmation without recreating a card deleted from the timeline. */
    internal fun updateRemoteConfirmation(sessionId: String, messageId: String, content: String, cardJson: String): Boolean =
        store.transaction {
            execute(
                """UPDATE chat_messages SET content = ?, card_json = ?
                   WHERE message_id = ? AND session_id = ? AND kind = 'REMOTE_COMMAND_CONFIRMATION_CARD'""",
                listOf(clean(content), cleanJson(cardJson), messageId, sessionId),
            ) == 1
        }

    /** The latest page in chronological order, with a stable tie-break for simultaneous turns. */
    fun loadMessages(sessionId: String, limit: Int = 100, offset: Int = 0): List<ChatMessage> = store.transaction {
        require(offset >= 0)
        query(
            """SELECT * FROM chat_messages WHERE session_id = ?
               ORDER BY created_at_ms DESC, rowid DESC LIMIT ? OFFSET ?""",
            listOf(sessionId, limit.coerceIn(0, 500), offset),
        ).map(::decodeMessage).asReversed()
    }

    internal data class TypedChatTurn(
        val role: String,
        val kind: ChatMessageKind,
        val content: String,
        val createdAtMs: Long,
    )

    internal data class ChatAttentionHistory(
        val turns: List<VoiceMemoryTurn>,
        val trailingNonTaskTextTurnsAfterTask: Int,
    )

    internal fun conversationHistoryForChat(
        sessionId: String,
        limit: Int,
        excludeMessageId: String = "",
        currentUserText: String = "",
    ): ChatAttentionHistory {
        val rawTurns = store.transaction {
            query(
                """SELECT role, kind, content, created_at_ms FROM chat_messages WHERE session_id = ? AND message_id <> ?
                   AND role IN ('USER', 'ASSISTANT')
                   AND kind IN ('TEXT', 'VOICE_TRANSCRIPT', 'VOICE_CALL_SUMMARY', 'TASK_CARD', 'STEERING_NOTE')
                   ORDER BY created_at_ms DESC, rowid DESC LIMIT ?""",
                listOf(sessionId, excludeMessageId, limit),
            ).asReversed().mapNotNull { row ->
                val content = row.string("content")
                if (content.isBlank() || Gate1TaintScanner.containsTaint(content)) return@mapNotNull null
                val role = if (row["role"] == "USER") VoiceMemoryTurn.ROLE_USER else VoiceMemoryTurn.ROLE_ASSISTANT
                val kind = runCatching { ChatMessageKind.valueOf(row.string("kind")) }.getOrDefault(ChatMessageKind.TEXT)
                TypedChatTurn(role, kind, content, row.long("created_at_ms"))
            }
        }
        return filterHistoryForChatAttention(rawTurns, currentUserText)
    }

    internal fun filterHistoryForChatAttention(
        rawTurns: List<TypedChatTurn>,
        currentUserText: String,
    ): ChatAttentionHistory {
        val lastTaskIndex = rawTurns.indexOfLast { it.kind == ChatMessageKind.TASK_CARD }
        val trailingTextTurns = if (lastTaskIndex < 0) {
            0
        } else {
            rawTurns.subList(lastTaskIndex + 1, rawTurns.size).count { it.kind == ChatMessageKind.TEXT }
        }
        val keepTaskCards = lastTaskIndex < 0 ||
            trailingTextTurns < 2 ||
            CHAT_TASK_REFERENCE_CUE.containsMatchIn(currentUserText)
        val filtered = if (keepTaskCards) {
            rawTurns
        } else {
            buildList {
                for (i in rawTurns.indices) {
                    val turn = rawTurns[i]
                    if (turn.kind == ChatMessageKind.TASK_CARD) continue
                    val next = rawTurns.getOrNull(i + 1)
                    if (turn.role == VoiceMemoryTurn.ROLE_USER &&
                        next?.kind == ChatMessageKind.TASK_CARD &&
                        i < lastTaskIndex
                    ) {
                        continue
                    }
                    add(turn)
                }
            }
        }
        return ChatAttentionHistory(
            turns = filtered.map { VoiceMemoryTurn(it.role, it.content, it.createdAtMs) },
            trailingNonTaskTextTurnsAfterTask = trailingTextTurns,
        )
    }

    internal fun conversationHistory(sessionId: String, limit: Int, excludeMessageId: String = ""): List<VoiceMemoryTurn> =
        store.transaction {
            query(
                """SELECT role, content, created_at_ms FROM chat_messages WHERE session_id = ? AND message_id <> ?
                   AND role IN ('USER', 'ASSISTANT')
                   AND kind IN ('TEXT', 'VOICE_TRANSCRIPT', 'VOICE_CALL_SUMMARY', 'TASK_CARD', 'STEERING_NOTE')
                   ORDER BY created_at_ms DESC, rowid DESC LIMIT ?""",
                listOf(sessionId, excludeMessageId, limit),
            ).asReversed().mapNotNull { row ->
                val content = row.string("content")
                if (content.isBlank() || Gate1TaintScanner.containsTaint(content)) return@mapNotNull null
                val role = if (row["role"] == "USER") VoiceMemoryTurn.ROLE_USER else VoiceMemoryTurn.ROLE_ASSISTANT
                VoiceMemoryTurn(role, content, row.long("created_at_ms"))
            }
        }

    internal fun webResearchContext(sessionId: String, developerMode: Boolean = false): String? =
        webResearchSnapshot(sessionId, developerMode)?.text

    internal fun webResearchSnapshot(
        sessionId: String, developerMode: Boolean = false, locale: Locale = Locale.CHINA,
    ): WebResearchContext.Snapshot? {
        val cards = store.transaction {
            query(
                """SELECT message_id, kind, card_json FROM chat_messages WHERE session_id = ? AND role = 'ASSISTANT'
                   AND kind IN ('WEB_RESEARCH_REPORT', 'PRICE_TABLE_CARD') AND card_json IS NOT NULL
                   ORDER BY created_at_ms DESC, rowid DESC LIMIT 8""",
                listOf(sessionId),
            )
        }
        return WebResearchContext.fromCards(cards, developerMode, locale)
    }

    fun searchHistory(keyword: String, limit: Int = 30): List<ChatSearchHit> {
        val needle = clean(keyword).take(120)
        if (needle.isEmpty() || limit <= 0) return emptyList()
        return store.transaction {
            query(
                """SELECT session_id, message_id, substr(text, max(1, hit - 36), length(?) + 72) AS snippet
                   FROM (
                       SELECT session_id, NULL AS message_id, title AS text, updated_at_ms AS at, rowid AS ordinal,
                              instr(lower(title), lower(?)) AS hit FROM chat_sessions
                       UNION ALL
                       SELECT session_id, message_id, content AS text, created_at_ms AS at, rowid AS ordinal,
                              instr(lower(content), lower(?)) AS hit FROM chat_messages
                   )
                   WHERE hit > 0 ORDER BY at DESC, ordinal DESC, session_id, message_id LIMIT ?""",
                listOf(needle, needle, needle, limit.coerceAtMost(100)),
            ).map { ChatSearchHit(it.string("session_id"), it["message_id"] as String?, it.string("snippet")) }
        }
    }

    /** A call record and its timeline entry are committed together. Retried hangups are idempotent. */
    fun finishVoiceCall(record: VoiceCallRecord): Boolean {
        val summary = clean(record.sanitizedSummary).take(1_000)
        val usage = cleanJson(record.usageJson)
        return store.transaction {
            if (!sessionExists(record.sessionId)) return@transaction false
            val inserted = execute(
                """INSERT OR IGNORE INTO voice_call_records
                   (call_id, session_id, engine_id, started_at_ms, ended_at_ms, end_reason, sanitized_summary, usage_json)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                listOf(
                    record.callId, record.sessionId, clean(record.engineId), record.startedAtMs,
                    record.endedAtMs, clean(record.endReason), summary, usage,
                ),
            )
            if (inserted == 0) return@transaction false
            if (record.turnCount?.let(ChatCopySanitizer::shouldPersistCallSummary) == false) return@transaction true
            val card = buildMap {
                record.durationSeconds?.let { put("durationSeconds", it) }
                record.turnCount?.let { put("turnCount", it) }
            }
            insertMessage(ChatMessage(
                record.callId, record.sessionId, ChatRole.ASSISTANT, ChatMessageKind.VOICE_CALL_SUMMARY,
                summary, card.takeIf { it.isNotEmpty() }?.let(StrictJsonCodec::encode), record.endedAtMs, record.usage,
            ))
            true
        }
    }

    fun loadVoiceCalls(sessionId: String): List<VoiceCallRecord> = store.transaction {
        query(
            """SELECT c.*, m.card_json AS summary_card_json FROM voice_call_records c
               LEFT JOIN chat_messages m ON m.message_id = c.call_id AND m.session_id = c.session_id
                   AND m.kind = 'VOICE_CALL_SUMMARY'
               WHERE c.session_id = ? ORDER BY c.started_at_ms, c.rowid""",
            listOf(sessionId),
        ).map {
            val card = it["summary_card_json"] as? String
            val fields = card?.let { raw -> runCatching { json.parseObject(raw) }.getOrNull() }.orEmpty()
            fun nonnegativeInt(key: String) =
                (fields[key] as? StrictJsonCodec.JsonNumber)?.asIntOrNull()?.takeIf { value -> value >= 0 }
            VoiceCallRecord(
                it.string("call_id"), it.string("session_id"), it.string("engine_id"), it.long("started_at_ms"),
                it.long("ended_at_ms"), it.string("end_reason"), it.string("sanitized_summary"), it["usage_json"] as String?,
                nonnegativeInt("durationSeconds"), nonnegativeInt("turnCount"), TokenUsageSnapshot.fromFields(fields["usage"]),
            )
        }
    }

    private fun SqliteTransaction.sessionExists(sessionId: String): Boolean =
        query("SELECT 1 FROM chat_sessions WHERE session_id = ?", listOf(sessionId)).isNotEmpty()

    private fun SqliteTransaction.insertSession(
        title: String,
        channel: ChatChannel,
        parentSessionId: String? = null,
        sessionKind: ChatSessionKind = ChatSessionKind.MAIN,
        expiresAtMs: Long = 0L,
    ): ChatSession {
        val now = nowMs()
        val session = ChatSession(
            UUID.randomUUID().toString(), cleanTitle(title), channel, now, now, false,
            parentSessionId = parentSessionId,
            sessionKind = sessionKind,
            expiresAtMs = expiresAtMs,
        )
        execute(
            "INSERT INTO chat_sessions (session_id, title, channel_origin, created_at_ms, updated_at_ms, parent_session_id, session_kind, expires_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
            listOf(
                session.sessionId, session.title, channel.name, now, now,
                parentSessionId, sessionKind.name, expiresAtMs,
            ),
        )
        return session
    }

    private fun SqliteTransaction.insertMessage(message: ChatMessage) {
        execute(
            "INSERT INTO chat_messages (message_id, session_id, role, kind, content, card_json, created_at_ms) VALUES (?, ?, ?, ?, ?, ?, ?)",
            listOf(
                message.messageId, message.sessionId, message.role.name, message.kind.name, message.content,
                ChatMessageMetadata.encode(message), message.createdAtMs,
            ),
        )
        execute(
            "UPDATE chat_sessions SET updated_at_ms = max(updated_at_ms, ?) WHERE session_id = ?",
            listOf(message.createdAtMs, message.sessionId),
        )
    }

    private fun decodeSession(row: Map<String, Any?>) = ChatSession(
        sessionId = row.string("session_id"),
        title = row.string("title"),
        channelOrigin = ChatChannel.valueOf(row.string("channel_origin")),
        createdAtMs = row.long("created_at_ms"),
        updatedAtMs = row.long("updated_at_ms"),
        pinned = row.long("pinned") != 0L,
        topicCategory = ChatTopicCategory.parse(row["topic_category"] as? String),
        topicSummary = (row["topic_summary"] as? String).orEmpty(),
        topicLocked = ((row["topic_locked"] as? Number)?.toLong() ?: 0L) != 0L,
        parentSessionId = row["parent_session_id"] as? String,
        sessionKind = ChatSessionKind.entries.firstOrNull { it.name == row["session_kind"] as? String }
            ?: ChatSessionKind.MAIN,
        expiresAtMs = (row["expires_at_ms"] as? Number)?.toLong() ?: 0L,
    )

    private fun decodeMessage(row: Map<String, Any?>): ChatMessage {
        val cardJson = row["card_json"] as String?
        val metadata = ChatMessageMetadata.decode(cardJson)
        return ChatMessage(
            row.string("message_id"), row.string("session_id"), ChatRole.valueOf(row.string("role")),
            ChatMessageKind.valueOf(row.string("kind")), row.string("content"), cardJson,
            row.long("created_at_ms"), metadata.usage, metadata.voiceElapsedMs,
        )
    }

    private fun Map<String, Any?>.string(name: String): String = getValue(name) as String
    private fun Map<String, Any?>.long(name: String): Long = (getValue(name) as Number).toLong()

    companion object {
        /** 旁路会话默认存活 24 小时。 */
        const val DEFAULT_SIDE_TTL_MS = 24L * 60 * 60 * 1000
        private const val SIDE_SUMMARY_MAX_CHARS = 600
        private const val SESSION_LIST =
            "SELECT * FROM chat_sessions WHERE session_kind = 'MAIN' ORDER BY pinned DESC, updated_at_ms DESC, rowid DESC"
        private val json = StrictJsonCodec()
        private val policy = SensitiveTextRedactor.Policy(surfaceReplacement = "[REDACTED_SURFACE]", legacyVoiceKeyPrefixes = true)
        private val CHINESE_CREDENTIAL = Regex(
            """(?:密码|口令|密钥)(?:是|为|[：:＝=])\s*["'“‘]?[^\s，。；"'”’]+""",
        )
        private val PRIVATE_KEY = Regex("(?s)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)")
        private val CANONICAL_UUID = Regex(
            """\b[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}\b""",
        )
        private val STRUCTURAL_ID_FIELD = Regex(
            "^(?:runId|approvalId|sessionId|parentSessionId|videoId|taskId|messageId|assetId|jobId|cardId)$",
        )
        private val CREDENTIAL_FIELD = Regex(
            "(?i)authorization|bearer|x-goog-api-key|api[-_ ]?key|password|passcode|pin|otp|secret|cvv|ssn|private[-_ ]?key|" +
                "(?:access|refresh|auth|session)[-_ ]?token|密码|口令|密钥|验证码",
        )
        private val CHAT_TASK_REFERENCE_CUE = Regex(
            "(?:控机|任务|进度|急停|美团|外卖|淘宝|下单|购物车|咖啡)",
        )

        internal fun clean(raw: String): String {
            val credentialsRemoved = CHINESE_CREDENTIAL.replace(PRIVATE_KEY.replace(raw, "[REDACTED]"), "[REDACTED]")
            val preservedUuids = mutableListOf<String>()
            val masked = CANONICAL_UUID.replace(credentialsRemoved) { match ->
                val idx = preservedUuids.size
                preservedUuids.add(match.value)
                "__ABEL_UUID_PRESERVE_${idx}__"
            }
            var redacted = SensitiveTextRedactor.redact(masked, policy)
            for (idx in preservedUuids.indices) {
                redacted = redacted.replace("__ABEL_UUID_PRESERVE_${idx}__", preservedUuids[idx])
            }
            return redacted.trim()
        }

        private fun cleanTitle(raw: String): String =
            clean(raw).replace(Regex("\\s+"), " ").take(100).ifBlank { "新会话" }

        internal fun isGenericTitle(title: String): Boolean {
            val t = title.trim()
            return t.isEmpty() || t == "新会话" || t == "新对话" || t == "语音通话" || t.startsWith("会话 ")
        }

        private fun cleanJson(raw: String?): String? =
            raw?.let { StrictJsonCodec.encode(redactJson(json.parseObject(it))) }

        private fun redactJson(value: Any?): Any? = when (value) {
            is Map<*, *> -> value.entries.associate { (key, item) ->
                val label = key as String
                clean(label) to when {
                    item != null && CREDENTIAL_FIELD.matches(label) -> "[REDACTED]"
                    item is String && STRUCTURAL_ID_FIELD.matches(label) -> item
                    else -> redactJson(item)
                }
            }
            is List<*> -> value.map(::redactJson)
            is String -> clean(value)
            is StrictJsonCodec.JsonNumber -> clean(value.raw).let { if (it == value.raw) value else it }
            else -> value
        }
    }
}
