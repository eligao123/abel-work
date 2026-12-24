package org.mobileagent.v2.app.offline

import android.database.sqlite.SQLiteDatabase
import org.mobileagent.v2.marsnative.KbHitDto
import java.io.File

/**
 * Read-only SQLite fallback used when libmars_native.so is unavailable (for
 * example on x86_64 emulators). It mirrors the Rust OfflineKbStore schema
 * probe, tokenizer, scoring, ordering and snippet window.
 */
class AndroidSqliteOfflineKbFacade private constructor(
    private val databases: List<SQLiteDatabase>,
) : OfflineKbFacade {
    private val lock = Any()
    @Volatile private var closed = false

    override val engineName: String get() = "SQLite"
    override val loadedDbCount: Int
        get() = synchronized(lock) { if (closed) 0 else databases.size }

    override fun search(query: String, limit: Int): List<KbHitDto> {
        val matchExpr = OfflineKbTokenizer.buildFts5MatchExpr(query) ?: return emptyList()
        val terms = OfflineKbTokenizer.tokenizeForKb(query)
            .split(' ')
            .filter { it.isNotEmpty() }
            .toSet()
        if (terms.isEmpty()) return emptyList()
        val requestedLimit = limit.coerceIn(1, 20)
        val hits = mutableListOf<KbHitDto>()
        synchronized(lock) {
            if (closed) return emptyList()
            for (database in databases) {
                val cursor = database.rawQuery(MATCH_SQL, arrayOf(matchExpr))
                try {
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(0)
                        val source = cursor.getString(1) ?: ""
                        val title = cursor.getString(2) ?: ""
                        val section = cursor.getString(3) ?: ""
                        val body = cursor.getString(4) ?: ""
                        val scored = OfflineKbTokenizer.scoreDocument(terms, title, body) ?: continue
                        hits.add(
                            KbHitDto(
                                id = id,
                                source = source,
                                title = title,
                                section = section,
                                snippet = OfflineKbTokenizer.extractSnippet(body, scored.firstMatchOffset),
                                score = scored.score,
                            )
                        )
                    }
                } finally {
                    cursor.close()
                }
            }
        }
        return hits.sortedWith(
            compareByDescending<KbHitDto> { it.score }
                .thenBy { it.title }
                .thenBy { it.source }
                .thenBy { it.id }
        ).take(requestedLimit)
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            for (database in databases) {
                runCatching { database.close() }
            }
        }
    }

    companion object {
        private const val MATCH_SQL = "SELECT d.id, d.source, d.title, d.section, d.body " +
            "FROM docs_fts JOIN docs AS d ON d.id = docs_fts.rowid WHERE docs_fts MATCH ?1"
        private const val TABLE_COUNT_SQL =
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name IN ('docs', 'docs_fts')"
        private const val SCHEMA_PROBE_SQL =
            "SELECT d.id FROM docs_fts JOIN docs AS d ON d.id = docs_fts.rowid " +
                "WHERE docs_fts MATCH '\"mars_schema_check\"' LIMIT 1"

        fun open(paths: List<String>): AndroidSqliteOfflineKbFacade? {
            val opened = ArrayList<SQLiteDatabase>()
            try {
                for (path in paths) {
                    val database = try {
                        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    if (acceptsSchema(database)) {
                        opened.add(database)
                    } else {
                        runCatching { database.close() }
                    }
                }
            } catch (_: Throwable) {
                for (database in opened) runCatching { database.close() }
                return null
            }
            if (opened.isEmpty()) return null
            return AndroidSqliteOfflineKbFacade(opened)
        }

        fun validateKnowledgeDbFile(file: File): Boolean {
            if (!file.isFile || file.length() <= 0L) return false
            var database: SQLiteDatabase? = null
            return try {
                val opened = SQLiteDatabase.openDatabase(file.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
                database = opened
                acceptsSchema(opened)
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { database?.close() }
            }
        }

        private fun acceptsSchema(database: SQLiteDatabase): Boolean {
            val tableCount = try {
                val cursor = database.rawQuery(TABLE_COUNT_SQL, null)
                try {
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                } finally {
                    cursor.close()
                }
            } catch (_: Throwable) {
                return false
            }
            if (tableCount != 2) return false
            return try {
                val cursor = database.rawQuery(SCHEMA_PROBE_SQL, null)
                try {
                    while (cursor.moveToNext()) {
                        // The probe only needs to compile and run; zero rows is expected.
                    }
                } finally {
                    cursor.close()
                }
                true
            } catch (_: Throwable) {
                false
            }
        }
    }
}