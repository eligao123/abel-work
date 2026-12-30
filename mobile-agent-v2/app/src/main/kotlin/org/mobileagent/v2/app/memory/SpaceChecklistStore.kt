package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.net.URI
import java.util.Locale
import java.util.UUID

enum class SpaceCardKind { FACT, PRICE_SNAPSHOT, LINK, MILESTONE }

data class SpaceProgress(val completed: Int, val total: Int) {
    companion object {
        val EMPTY = SpaceProgress(0, 0)
    }
}

data class SpaceChecklistItem(
    val itemId: String,
    val workstreamId: String,
    val text: String,
    val checked: Boolean,
    val sortOrder: Int,
    val updatedAtMs: Long,
)

data class SpaceCard(
    val cardId: String,
    val workstreamId: String,
    val kind: SpaceCardKind,
    val title: String,
    val detail: String,
    val updatedAtMs: Long,
)

sealed class SpaceChecklistWriteResult {
    data class Accepted(val item: SpaceChecklistItem) : SpaceChecklistWriteResult()
    data class Rejected(val reason: String) : SpaceChecklistWriteResult()
}

sealed class SpaceCardWriteResult {
    data class Accepted(val card: SpaceCard) : SpaceCardWriteResult()
    data class Rejected(val reason: String) : SpaceCardWriteResult()
}

/**
 * SQLite-backed structured workstream board: checklist items and key information cards.
 *
 * The store only creates its own tables and never alters `workstream_states`.
 * Every write is Fail-Closed: bounded counts, validated workstream ids, taint/secret checks
 * on every text field and strict https-only link cards without embedded userinfo.
 */
class SpaceChecklistStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS space_checklist_items (
                    item_id TEXT PRIMARY KEY NOT NULL,
                    workstream_id TEXT NOT NULL,
                    text TEXT NOT NULL,
                    checked INTEGER NOT NULL DEFAULT 0,
                    sort_order INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_space_checklist_workstream
                   ON space_checklist_items(workstream_id, sort_order, updated_at_ms)""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS space_cards (
                    card_id TEXT PRIMARY KEY NOT NULL,
                    workstream_id TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    title TEXT NOT NULL,
                    detail TEXT NOT NULL,
                    updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute(
                """CREATE INDEX IF NOT EXISTS idx_space_cards_workstream
                   ON space_cards(workstream_id, updated_at_ms DESC)""",
            )
        }
    }

    fun addChecklistItem(
        workstreamId: String,
        text: String,
        sortOrder: Int = -1,
    ): SpaceChecklistWriteResult {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) return SpaceChecklistWriteResult.Rejected(REASON_INVALID_WORKSTREAM_ID)
        val cleanText = text.trim()
        validateChecklistText(cleanText)?.let { return SpaceChecklistWriteResult.Rejected(it) }
        return store.transaction {
            if (countChecklistRows(id) >= MAX_CHECKLIST_ITEMS) {
                return@transaction SpaceChecklistWriteResult.Rejected(REASON_CHECKLIST_LIMIT_EXCEEDED)
            }
            val order = if (sortOrder >= 0) sortOrder else nextChecklistSortOrder(id)
            val item = SpaceChecklistItem(
                itemId = newId("ci"),
                workstreamId = id,
                text = cleanText,
                checked = false,
                sortOrder = order,
                updatedAtMs = nowMs(),
            )
            insertChecklistItem(item)
            SpaceChecklistWriteResult.Accepted(item)
        }
    }

    fun setChecklistChecked(itemId: String, checked: Boolean): Boolean {
        val id = itemId.trim()
        if (!ITEM_ID_REGEX.matches(id)) return false
        return store.transaction {
            execute(
                "UPDATE space_checklist_items SET checked = ?, updated_at_ms = ? WHERE item_id = ?",
                listOf(if (checked) 1 else 0, nowMs(), id),
            ) > 0
        }
    }

    fun deleteChecklistItem(itemId: String): Boolean {
        val id = itemId.trim()
        if (!ITEM_ID_REGEX.matches(id)) return false
        return store.transaction {
            execute("DELETE FROM space_checklist_items WHERE item_id = ?", listOf(id)) > 0
        }
    }

    fun listChecklist(workstreamId: String): List<SpaceChecklistItem> {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) return emptyList()
        return store.transaction {
            query(
                """SELECT * FROM space_checklist_items WHERE workstream_id = ?
                   ORDER BY sort_order ASC, updated_at_ms ASC, item_id ASC""",
                listOf(id),
            ).map(::rowToChecklistItem)
        }
    }

    fun progressFor(workstreamId: String): SpaceProgress {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) return SpaceProgress.EMPTY
        return store.transaction {
            val row = query(
                """SELECT COUNT(*) AS total,
                          COALESCE(SUM(CASE WHEN checked = 1 THEN 1 ELSE 0 END), 0) AS completed
                   FROM space_checklist_items WHERE workstream_id = ?""",
                listOf(id),
            ).firstOrNull() ?: return@transaction SpaceProgress.EMPTY
            val total = (row["total"] as? Number)?.toInt() ?: 0
            val completed = ((row["completed"] as? Number)?.toInt() ?: 0).coerceIn(0, total)
            SpaceProgress(completed, total)
        }
    }

    fun progressByWorkstream(): Map<String, SpaceProgress> = store.transaction {
        query(
            """SELECT workstream_id, COUNT(*) AS total,
                      COALESCE(SUM(CASE WHEN checked = 1 THEN 1 ELSE 0 END), 0) AS completed
               FROM space_checklist_items GROUP BY workstream_id""",
        ).mapNotNull { row ->
            val id = row["workstream_id"]?.toString()?.trim().orEmpty()
            if (!isValidWorkstreamId(id)) return@mapNotNull null
            val total = (row["total"] as? Number)?.toInt() ?: 0
            val completed = ((row["completed"] as? Number)?.toInt() ?: 0).coerceIn(0, total)
            id to SpaceProgress(completed, total)
        }.toMap()
    }

    fun progressByWorkstream(workstreamIds: Collection<String>): Map<String, SpaceProgress> {
        val ids = workstreamIds.map { it.trim() }
            .filter(::isValidWorkstreamId)
            .distinct()
        if (ids.isEmpty()) return emptyMap()
        val all = progressByWorkstream()
        val result = LinkedHashMap<String, SpaceProgress>(ids.size)
        ids.forEach { id -> result[id] = all[id] ?: SpaceProgress.EMPTY }
        return result
    }

    fun upsertCard(
        workstreamId: String,
        kind: SpaceCardKind,
        title: String,
        detail: String,
    ): SpaceCardWriteResult = upsertCard(newId("card"), workstreamId, kind, title, detail)

    fun upsertCard(
        cardId: String,
        workstreamId: String,
        kind: SpaceCardKind,
        title: String,
        detail: String,
    ): SpaceCardWriteResult {
        val id = cardId.trim()
        if (!CARD_ID_REGEX.matches(id)) return SpaceCardWriteResult.Rejected(REASON_INVALID_CARD_ID)
        val ws = workstreamId.trim()
        if (!isValidWorkstreamId(ws)) return SpaceCardWriteResult.Rejected(REASON_INVALID_WORKSTREAM_ID)
        val cleanTitle = title.trim()
        val cleanDetail = detail.trim()
        validateCardTitle(cleanTitle)?.let { return SpaceCardWriteResult.Rejected(it) }
        if (kind == SpaceCardKind.LINK) {
            if (!isAllowedHttpsLink(cleanDetail)) return SpaceCardWriteResult.Rejected(REASON_INVALID_LINK)
            validateCardDetail(cleanDetail)?.let { return SpaceCardWriteResult.Rejected(it) }
        } else {
            validateCardDetail(cleanDetail)?.let { return SpaceCardWriteResult.Rejected(it) }
        }
        return store.transaction {
            val existing = query("SELECT * FROM space_cards WHERE card_id = ?", listOf(id))
                .firstOrNull()?.let(::rowToCard)
            if (existing == null || existing.workstreamId != ws) {
                if (countCardRows(ws) >= MAX_SPACE_CARDS) {
                    return@transaction SpaceCardWriteResult.Rejected(REASON_CARD_LIMIT_EXCEEDED)
                }
            }
            val card = SpaceCard(
                cardId = id,
                workstreamId = ws,
                kind = kind,
                title = cleanTitle,
                detail = cleanDetail,
                updatedAtMs = nowMs(),
            )
            if (existing == null) {
                execute(
                    """INSERT INTO space_cards(card_id, workstream_id, kind, title, detail, updated_at_ms)
                       VALUES (?, ?, ?, ?, ?, ?)""",
                    listOf(card.cardId, card.workstreamId, card.kind.name, card.title, card.detail, card.updatedAtMs),
                )
            } else {
                execute(
                    """UPDATE space_cards SET workstream_id = ?, kind = ?, title = ?, detail = ?,
                       updated_at_ms = ? WHERE card_id = ?""",
                    listOf(card.workstreamId, card.kind.name, card.title, card.detail, card.updatedAtMs, card.cardId),
                )
            }
            SpaceCardWriteResult.Accepted(card)
        }
    }

    fun deleteCard(cardId: String): Boolean {
        val id = cardId.trim()
        if (!CARD_ID_REGEX.matches(id)) return false
        return store.transaction {
            execute("DELETE FROM space_cards WHERE card_id = ?", listOf(id)) > 0
        }
    }

    fun listCards(workstreamId: String): List<SpaceCard> {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) return emptyList()
        return store.transaction {
            query(
                """SELECT * FROM space_cards WHERE workstream_id = ?
                   ORDER BY updated_at_ms DESC, card_id ASC""",
                listOf(id),
            ).map(::rowToCard)
        }
    }

    fun deleteForWorkstream(workstreamId: String): Boolean {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) return false
        return store.transaction {
            val deletedItems = execute("DELETE FROM space_checklist_items WHERE workstream_id = ?", listOf(id))
            val deletedCards = execute("DELETE FROM space_cards WHERE workstream_id = ?", listOf(id))
            deletedItems + deletedCards > 0
        }
    }

    /**
     * Atomically seeds template checklist items for a workstream.
     * Any invalid item or capacity overflow rejects the whole batch with an explicit reason.
     */
    fun seedTemplateItems(workstreamId: String, items: List<String>): List<SpaceChecklistWriteResult> {
        val id = workstreamId.trim()
        if (!isValidWorkstreamId(id)) {
            return listOf(SpaceChecklistWriteResult.Rejected(REASON_INVALID_WORKSTREAM_ID))
        }
        if (items.isEmpty()) return emptyList()
        if (items.size > MAX_CHECKLIST_ITEMS) {
            return listOf(SpaceChecklistWriteResult.Rejected(REASON_CHECKLIST_LIMIT_EXCEEDED))
        }
        val cleaned = items.map { it.trim() }
        cleaned.forEach { text ->
            validateChecklistText(text)?.let { reason ->
                return listOf(SpaceChecklistWriteResult.Rejected(reason))
            }
        }
        return store.transaction {
            if (countChecklistRows(id) + cleaned.size > MAX_CHECKLIST_ITEMS) {
                return@transaction listOf(SpaceChecklistWriteResult.Rejected(REASON_CHECKLIST_LIMIT_EXCEEDED))
            }
            val baseOrder = nextChecklistSortOrder(id)
            val timestamp = nowMs()
            cleaned.mapIndexed { index, text ->
                val item = SpaceChecklistItem(
                    itemId = newId("ci"),
                    workstreamId = id,
                    text = text,
                    checked = false,
                    sortOrder = baseOrder + index,
                    updatedAtMs = timestamp,
                )
                insertChecklistItem(item)
                SpaceChecklistWriteResult.Accepted(item)
            }
        }
    }

    private fun SqliteTransaction.insertChecklistItem(item: SpaceChecklistItem) {
        execute(
            """INSERT INTO space_checklist_items(
               item_id, workstream_id, text, checked, sort_order, updated_at_ms)
               VALUES (?, ?, ?, ?, ?, ?)""",
            listOf(
                item.itemId, item.workstreamId, item.text, if (item.checked) 1 else 0,
                item.sortOrder, item.updatedAtMs,
            ),
        )
    }

    private fun SqliteTransaction.countChecklistRows(workstreamId: String): Int =
        (query(
            "SELECT COUNT(*) AS c FROM space_checklist_items WHERE workstream_id = ?",
            listOf(workstreamId),
        ).firstOrNull()?.get("c") as? Number)?.toInt() ?: 0

    private fun SqliteTransaction.nextChecklistSortOrder(workstreamId: String): Int =
        ((query(
            """SELECT COALESCE(MAX(sort_order), -1) AS m
               FROM space_checklist_items WHERE workstream_id = ?""",
            listOf(workstreamId),
        ).firstOrNull()?.get("m") as? Number)?.toInt() ?: -1) + 1

    private fun SqliteTransaction.countCardRows(workstreamId: String): Int =
        (query(
            "SELECT COUNT(*) AS c FROM space_cards WHERE workstream_id = ?",
            listOf(workstreamId),
        ).firstOrNull()?.get("c") as? Number)?.toInt() ?: 0

    private fun isValidWorkstreamId(value: String): Boolean = WORKSTREAM_ID_REGEX.matches(value)

    private fun newId(prefix: String): String {
        val suffix = UUID.randomUUID().toString().lowercase(Locale.ROOT).replace("-", "").take(24)
        return "$prefix-$suffix"
    }

    private fun validateChecklistText(text: String): String? {
        if (text.isEmpty() || text.any(Character::isISOControl)) return REASON_INVALID_TEXT
        if (text.length > MAX_CHECKLIST_TEXT_CHARS) return REASON_FIELD_TOO_LONG
        return unsafeReason(text)
    }

    private fun validateCardTitle(title: String): String? {
        if (title.isEmpty() || title.any(Character::isISOControl)) return REASON_INVALID_TITLE
        if (title.length > MAX_CARD_TITLE_CHARS) return REASON_FIELD_TOO_LONG
        return unsafeReason(title)
    }

    private fun validateCardDetail(detail: String): String? {
        if (detail.any { it.isISOControl() && it != '\n' && it != '\t' }) return REASON_INVALID_DETAIL
        if (detail.length > MAX_CARD_DETAIL_CHARS) return REASON_FIELD_TOO_LONG
        return unsafeReason(detail)
    }

    private fun unsafeReason(value: String): String? = when {
        Gate1TaintScanner.containsTaint(value) -> REASON_TAINTED_CONTENT
        ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(value) -> REASON_SENSITIVE_CONTENT
        SensitiveTextRedactor.redact(value) != value -> REASON_SENSITIVE_CONTENT
        else -> null
    }

    private fun rowToChecklistItem(row: Map<String, Any?>): SpaceChecklistItem = SpaceChecklistItem(
        itemId = row["item_id"].toString(),
        workstreamId = row["workstream_id"].toString(),
        text = row["text"]?.toString().orEmpty(),
        checked = (row["checked"] as? Number)?.toInt() == 1,
        sortOrder = (row["sort_order"] as? Number)?.toInt() ?: 0,
        updatedAtMs = (row["updated_at_ms"] as? Number)?.toLong() ?: 0L,
    )

    private fun rowToCard(row: Map<String, Any?>): SpaceCard = SpaceCard(
        cardId = row["card_id"].toString(),
        workstreamId = row["workstream_id"].toString(),
        kind = runCatching { SpaceCardKind.valueOf(row["kind"].toString()) }
            .getOrDefault(SpaceCardKind.FACT),
        title = row["title"]?.toString().orEmpty(),
        detail = row["detail"]?.toString().orEmpty(),
        updatedAtMs = (row["updated_at_ms"] as? Number)?.toLong() ?: 0L,
    )

    companion object {
        const val MAX_CHECKLIST_ITEMS = 30
        const val MAX_SPACE_CARDS = 15
        const val MAX_CHECKLIST_TEXT_CHARS = 500
        const val MAX_CARD_TITLE_CHARS = 160
        const val MAX_CARD_DETAIL_CHARS = 1_000

        const val REASON_INVALID_WORKSTREAM_ID = "INVALID_WORKSTREAM_ID"
        const val REASON_INVALID_ITEM_ID = "INVALID_ITEM_ID"
        const val REASON_INVALID_CARD_ID = "INVALID_CARD_ID"
        const val REASON_INVALID_TEXT = "INVALID_TEXT"
        const val REASON_INVALID_TITLE = "INVALID_TITLE"
        const val REASON_INVALID_DETAIL = "INVALID_DETAIL"
        const val REASON_FIELD_TOO_LONG = "FIELD_TOO_LONG"
        const val REASON_TAINTED_CONTENT = "TAINTED_CONTENT"
        const val REASON_SENSITIVE_CONTENT = "SENSITIVE_CONTENT"
        const val REASON_CHECKLIST_LIMIT_EXCEEDED = "CHECKLIST_LIMIT_EXCEEDED"
        const val REASON_CARD_LIMIT_EXCEEDED = "CARD_LIMIT_EXCEEDED"
        const val REASON_INVALID_LINK = "INVALID_LINK"

        private val WORKSTREAM_ID_REGEX = Regex("[a-z0-9_-]{2,48}")
        private val ITEM_ID_REGEX = Regex("[a-z0-9_-]{2,64}")
        private val CARD_ID_REGEX = Regex("[a-z0-9_-]{2,64}")

        /** Strict link-card rule: absolute https URL with no userinfo and no whitespace. */
        fun isAllowedHttpsLink(raw: String): Boolean {
            val value = raw.trim()
            if (value.isEmpty() || value.length > MAX_CARD_DETAIL_CHARS) return false
            if (value.any { it.isWhitespace() || it.isISOControl() }) return false
            if (!value.startsWith("https://", ignoreCase = true)) return false
            val uri = runCatching { URI(value) }.getOrNull() ?: return false
            if (!uri.isAbsolute || !uri.scheme.equals("https", ignoreCase = true)) return false
            if (uri.rawUserInfo != null) return false
            val authority = uri.rawAuthority ?: return false
            if (authority.contains("@")) return false
            val host = uri.host?.trim().orEmpty()
            if (host.isEmpty()) return false
            if (uri.port != -1 && uri.port !in 1..65535) return false
            return true
        }
    }
}