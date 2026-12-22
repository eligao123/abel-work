package org.mobileagent.v2.app.chat.tool

import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.util.Locale
import java.util.UUID

data class LanguageNoteEntry(
    val noteId: String,
    val memoryNamespace: String,
    val category: String,
    val term: String,
    val explanation: String,
    val example: String = "",
    val reviewDue: Boolean = true,
    val createdAtMs: Long = 0L,
    val updatedAtMs: Long = 0L,
)

interface LanguageNoteStore {
    fun saveNote(
        memoryNamespace: String,
        category: String,
        term: String,
        explanation: String,
        example: String = "",
        reviewDue: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): LanguageNoteEntry

    fun listNotes(
        memoryNamespace: String,
        onlyDue: Boolean = false,
        limit: Int = 20,
    ): List<LanguageNoteEntry>

    fun markReviewed(
        memoryNamespace: String,
        noteId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): Boolean

    fun recallPromptMemory(
        memoryNamespace: String,
        limit: Int = 8,
        charBudget: Int = 900,
    ): String
}

/**
 * Namespace-isolated local SQLite ledger for language vocabulary, mistakes, and SRS review items.
 * Shares `v2-variants.db` safely via a dedicated `variant_language_notes` table.
 */
class SqliteLanguageNoteStore(
    private val store: SqliteStore,
) : LanguageNoteStore {

    init {
        store.transaction { initializeTables(this) }
    }

    override fun saveNote(
        memoryNamespace: String,
        category: String,
        term: String,
        explanation: String,
        example: String,
        reviewDue: Boolean,
        nowMs: Long,
    ): LanguageNoteEntry {
        val ns = sanitizeNamespace(memoryNamespace)
        val cleanCategory = normalizeCategory(category)
        val cleanTerm = sanitizeText(term, 120)
        val cleanExplanation = sanitizeText(explanation, 320)
        val cleanExample = sanitizeText(example, 240)
        require(cleanTerm.isNotEmpty() && cleanExplanation.isNotEmpty()) { "词条与释义不能为空" }

        return store.transaction {
            val existing = query(
                """SELECT note_id, created_at_ms
                   FROM $TABLE_NOTES WHERE memory_namespace = ? AND term = ? LIMIT 1""".trimIndent(),
                listOf(ns, cleanTerm),
            ).singleOrNull()

            if (existing == null) {
                val id = UUID.randomUUID().toString().take(12)
                execute(
                    """INSERT INTO $TABLE_NOTES (
                        note_id, memory_namespace, category, term, explanation, example, review_due, created_at_ms, updated_at_ms
                    ) VALUES (?,?,?,?,?,?,?,?,?)""".trimIndent(),
                    listOf(id, ns, cleanCategory, cleanTerm, cleanExplanation, cleanExample, if (reviewDue) 1 else 0, nowMs, nowMs),
                )
                LanguageNoteEntry(
                    noteId = id,
                    memoryNamespace = ns,
                    category = cleanCategory,
                    term = cleanTerm,
                    explanation = cleanExplanation,
                    example = cleanExample,
                    reviewDue = reviewDue,
                    createdAtMs = nowMs,
                    updatedAtMs = nowMs,
                )
            } else {
                val id = existing.str("note_id")
                val createdAt = existing.num("created_at_ms")
                execute(
                    """UPDATE $TABLE_NOTES
                       SET category = ?, explanation = ?, example = ?, review_due = ?, updated_at_ms = ?
                       WHERE memory_namespace = ? AND note_id = ?""".trimIndent(),
                    listOf(cleanCategory, cleanExplanation, cleanExample, if (reviewDue) 1 else 0, nowMs, ns, id),
                )
                LanguageNoteEntry(
                    noteId = id,
                    memoryNamespace = ns,
                    category = cleanCategory,
                    term = cleanTerm,
                    explanation = cleanExplanation,
                    example = cleanExample,
                    reviewDue = reviewDue,
                    createdAtMs = createdAt,
                    updatedAtMs = nowMs,
                )
            }
        }
    }

    override fun listNotes(
        memoryNamespace: String,
        onlyDue: Boolean,
        limit: Int,
    ): List<LanguageNoteEntry> {
        val ns = sanitizeNamespace(memoryNamespace)
        val boundedLimit = limit.coerceIn(1, 50)
        return store.transaction {
            val sql = if (onlyDue) {
                """SELECT note_id, memory_namespace, category, term, explanation, example, review_due, created_at_ms, updated_at_ms
                   FROM $TABLE_NOTES WHERE memory_namespace = ? AND review_due = 1
                   ORDER BY updated_at_ms DESC LIMIT ?""".trimIndent()
            } else {
                """SELECT note_id, memory_namespace, category, term, explanation, example, review_due, created_at_ms, updated_at_ms
                   FROM $TABLE_NOTES WHERE memory_namespace = ?
                   ORDER BY review_due DESC, updated_at_ms DESC LIMIT ?""".trimIndent()
            }
            query(sql, listOf(ns, boundedLimit)).map(::decodeRow)
        }
    }

    override fun markReviewed(
        memoryNamespace: String,
        noteId: String,
        nowMs: Long,
    ): Boolean {
        val ns = sanitizeNamespace(memoryNamespace)
        val cleanId = noteId.trim()
        if (cleanId.isEmpty()) return false
        return store.transaction {
            execute(
                """UPDATE $TABLE_NOTES
                   SET review_due = 0, updated_at_ms = ?
                   WHERE memory_namespace = ? AND note_id = ?""".trimIndent(),
                listOf(nowMs, ns, cleanId),
            ) > 0
        }
    }

    override fun recallPromptMemory(
        memoryNamespace: String,
        limit: Int,
        charBudget: Int,
    ): String {
        val notes = listNotes(memoryNamespace, onlyDue = false, limit = limit)
        if (notes.isEmpty()) return ""
        val sb = StringBuilder()
        for (note in notes) {
            val dueTag = if (note.reviewDue) "待复习" else "已复习"
            val examplePart = if (note.example.isNotBlank()) "｜例：${note.example}" else ""
            val line = "- [${note.category}·$dueTag] ${note.term}: ${note.explanation}$examplePart"
            if (sb.length + line.length + 1 > charBudget) break
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(line)
        }
        return sb.toString()
    }

    private fun sanitizeNamespace(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
        require(NAMESPACE_REGEX.matches(cleaned)) { "memoryNamespace 格式非法" }
        require(!VariantSecretGuard.containsSecret(cleaned)) { "memoryNamespace 不可包含凭据" }
        return cleaned
    }

    private fun normalizeCategory(raw: String): String {
        val clean = raw.trim().lowercase(Locale.ROOT)
        return when (clean) {
            "vocab", "vocabulary", "生词" -> "vocab"
            "mistake", "error", "错题" -> "mistake"
            "grammar", "语法", "变位" -> "grammar"
            "review", "srs", "待复习" -> "review"
            else -> "vocab"
        }
    }

    private fun sanitizeText(raw: String, maxChars: Int): String {
        val trimmed = raw.trim().replace(Regex("[\\r\\n\\t]+"), " ").take(maxChars)
        require(!Gate1TaintScanner.containsTaint(trimmed)) { "输入包含受拦截的指令内容" }
        require(!VariantSecretGuard.containsSecret(trimmed)) { "笔记不可包含密钥或凭据" }
        return VariantSecretGuard.redact(trimmed)
    }

    private fun decodeRow(row: Map<String, Any?>): LanguageNoteEntry = LanguageNoteEntry(
        noteId = row.str("note_id"),
        memoryNamespace = row.str("memory_namespace"),
        category = row.str("category"),
        term = row.str("term"),
        explanation = row.str("explanation"),
        example = row.str("example"),
        reviewDue = row.num("review_due") != 0L,
        createdAtMs = row.num("created_at_ms"),
        updatedAtMs = row.num("updated_at_ms"),
    )

    private fun initializeTables(tx: SqliteTransaction) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_NOTES (
                note_id TEXT NOT NULL,
                memory_namespace TEXT NOT NULL,
                category TEXT NOT NULL,
                term TEXT NOT NULL,
                explanation TEXT NOT NULL,
                example TEXT NOT NULL DEFAULT '',
                review_due INTEGER NOT NULL DEFAULT 1,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                PRIMARY KEY(memory_namespace, note_id)
            )""".trimIndent(),
        )
        tx.execute(
            "CREATE INDEX IF NOT EXISTS idx_variant_language_notes_ns_updated ON $TABLE_NOTES(memory_namespace, updated_at_ms DESC)",
        )
    }

    private fun Map<String, Any?>.str(key: String): String = get(key)?.toString() ?: ""
    private fun Map<String, Any?>.num(key: String): Long =
        (get(key) as? Number)?.toLong() ?: get(key)?.toString()?.toLongOrNull() ?: 0L

    companion object {
        const val TABLE_NOTES = "variant_language_notes"
        private val NAMESPACE_REGEX = Regex("""^[a-z0-9][a-z0-9_]{1,47}$""")
    }
}
