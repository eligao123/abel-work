package org.mobileagent.v2.app.offline

import android.database.sqlite.SQLiteDatabase
import org.mobileagent.v2.marsnative.KbHitDto
import java.io.File
import java.util.Locale

enum class OfflineKbQueryMode { FTS5, LIKE_FALLBACK }

internal data class OfflineKbSchemaDecision(
    val accepted: Boolean,
    val queryMode: OfflineKbQueryMode = OfflineKbQueryMode.FTS5,
)

internal data class OfflineKbRow(
    val id: Long,
    val source: String,
    val title: String,
    val section: String,
    val body: String,
)

/** True when the SQLite build cannot resolve the FTS5 module (stock Android SQLite). */
internal fun isFts5UnavailableError(error: Throwable?): Boolean {
    var current: Throwable? = error
    var depth = 0
    while (current != null && depth < 8) {
        val message = current.message?.lowercase(Locale.ROOT).orEmpty()
        if ("no such module: fts5" in message ||
            "unknown module: fts5" in message ||
            "fts5" in message ||
            "no such module" in message
        ) {
            return true
        }
        current = current.cause
        depth++
    }
    return false
}

/**
 * Pure schema decision: both tables must exist; a failing probe is only tolerated when it is the
 * FTS5 module that is missing, in which case search degrades to LIKE/scan over `docs`.
 */
internal fun offlineKbSchemaDecision(tableCount: Int, probeError: Throwable?): OfflineKbSchemaDecision {
    if (tableCount != 2) return OfflineKbSchemaDecision(accepted = false)
    if (probeError == null) return OfflineKbSchemaDecision(accepted = true, queryMode = OfflineKbQueryMode.FTS5)
    if (isFts5UnavailableError(probeError)) {
        return OfflineKbSchemaDecision(accepted = true, queryMode = OfflineKbQueryMode.LIKE_FALLBACK)
    }
    return OfflineKbSchemaDecision(accepted = false)
}

/** Deterministic offline scan mirroring the FTS5 ranking (score desc, title, source, id). */
internal fun scanOfflineKbRows(rows: List<OfflineKbRow>, terms: Set<String>, limit: Int): List<KbHitDto> {
    if (terms.isEmpty() || limit <= 0) return emptyList()
    val hits = ArrayList<KbHitDto>()
    for (row in rows) {
        val scored = OfflineKbTokenizer.scoreDocument(terms, row.title, row.body) ?: continue
        hits.add(
            KbHitDto(
                id = row.id,
                source = row.source,
                title = row.title,
                section = row.section,
                snippet = OfflineKbTokenizer.extractSnippet(row.body, scored.firstMatchOffset),
                score = scored.score,
            ),
        )
    }
    return hits.sortedWith(
        compareByDescending<KbHitDto> { it.score }
            .thenBy { it.title }
            .thenBy { it.source }
            .thenBy { it.id },
    ).take(limit)
}

/**
 * Read-only SQLite fallback used when libmars_native.so is unavailable (for
 * example on x86_64 emulators). It mirrors the Rust OfflineKbStore schema
 * probe, tokenizer, scoring, ordering and snippet window.
 */
class AndroidSqliteOfflineKbFacade private constructor(
    private val openedDbs: List<OpenedDb>,
) : OfflineKbFacade {
    private class OpenedDb(
        val database: SQLiteDatabase,
        @Volatile var mode: OfflineKbQueryMode,
    )

    private val lock = Any()
    @Volatile private var closed = false

    override val engineName: String get() = "SQLite"
    override val loadedDbCount: Int
        get() = synchronized(lock) { if (closed) 0 else openedDbs.size }

    val queryMode: OfflineKbQueryMode
        get() = if (openedDbs.any { it.mode == OfflineKbQueryMode.LIKE_FALLBACK }) {
            OfflineKbQueryMode.LIKE_FALLBACK
        } else {
            OfflineKbQueryMode.FTS5
        }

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
            for (db in openedDbs) {
                if (db.mode == OfflineKbQueryMode.FTS5) {
                    val ftsHits = runCatching { queryFts(db.database, matchExpr, terms) }
                        .getOrElse { error ->
                            if (!isFts5UnavailableError(error)) return emptyList()
                            db.mode = OfflineKbQueryMode.LIKE_FALLBACK
                            warnFallback(error)
                            null
                        }
                    if (ftsHits != null) {
                        hits.addAll(ftsHits)
                        continue
                    }
                }
                hits.addAll(queryFallback(db.database, terms, requestedLimit))
            }
        }
        return hits.sortedWith(
            compareByDescending<KbHitDto> { it.score }
                .thenBy { it.title }
                .thenBy { it.source }
                .thenBy { it.id },
        ).take(requestedLimit)
    }

    private fun queryFts(
        database: SQLiteDatabase,
        matchExpr: String,
        terms: Set<String>,
    ): List<KbHitDto> {
        val hits = mutableListOf<KbHitDto>()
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
                    ),
                )
            }
        } finally {
            cursor.close()
        }
        return hits
    }

    private fun queryFallback(database: SQLiteDatabase, terms: Set<String>, limit: Int): List<KbHitDto> {
        val rows = ArrayList<OfflineKbRow>()
        val cursor = database.rawQuery(FALLBACK_SCAN_SQL, null)
        try {
            while (cursor.moveToNext()) {
                rows.add(
                    OfflineKbRow(
                        id = cursor.getLong(0),
                        source = cursor.getString(1) ?: "",
                        title = cursor.getString(2) ?: "",
                        section = cursor.getString(3) ?: "",
                        body = cursor.getString(4) ?: "",
                    ),
                )
            }
        } finally {
            cursor.close()
        }
        return scanOfflineKbRows(rows, terms, limit.coerceAtLeast(rows.size))
    }

    private fun warnFallback(error: Throwable) {
        runCatching {
            android.util.Log.w(
                TAG,
                "FTS5 unavailable on this SQLite build; degrading to read-only docs scan: ${error.message}",
            )
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            for (opened in openedDbs) {
                runCatching { opened.database.close() }
            }
        }
    }

    companion object {
        private const val TAG = "AndroidSqliteOfflineKb"
        private const val MATCH_SQL = "SELECT d.id, d.source, d.title, d.section, d.body " +
            "FROM docs_fts JOIN docs AS d ON d.id = docs_fts.rowid WHERE docs_fts MATCH ?1"
        private const val FALLBACK_SCAN_SQL = "SELECT id, source, title, section, body FROM docs"
        private const val TABLE_COUNT_SQL =
            "SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name IN ('docs', 'docs_fts')"
        private const val SCHEMA_PROBE_SQL =
            "SELECT d.id FROM docs_fts JOIN docs AS d ON d.id = docs_fts.rowid " +
                "WHERE docs_fts MATCH '\"mars_schema_check\"' LIMIT 1"

        fun open(paths: List<String>): AndroidSqliteOfflineKbFacade? {
            val opened = ArrayList<OpenedDb>()
            try {
                for (path in paths) {
                    val database = try {
                        SQLiteDatabase.openDatabase(path, null, SQLiteDatabase.OPEN_READONLY)
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val mode = acceptsSchema(database)
                    if (mode != null) {
                        opened.add(OpenedDb(database, mode))
                    } else {
                        runCatching { database.close() }
                    }
                }
            } catch (_: Throwable) {
                for (item in opened) runCatching { item.database.close() }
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
                acceptsSchema(opened) != null
            } catch (_: Throwable) {
                false
            } finally {
                runCatching { database?.close() }
            }
        }

        /** Returns the accepted query mode, or null when the file is not a knowledge DB. */
        private fun acceptsSchema(database: SQLiteDatabase): OfflineKbQueryMode? {
            val tableCount = try {
                val cursor = database.rawQuery(TABLE_COUNT_SQL, null)
                try {
                    if (cursor.moveToFirst()) cursor.getInt(0) else 0
                } finally {
                    cursor.close()
                }
            } catch (_: Throwable) {
                return null
            }
            var probeError: Throwable? = null
            try {
                val cursor = database.rawQuery(SCHEMA_PROBE_SQL, null)
                try {
                    while (cursor.moveToNext()) {
                        // The probe only needs to compile and run; zero rows is expected.
                    }
                } finally {
                    cursor.close()
                }
            } catch (error: Throwable) {
                probeError = error
            }
            val decision = offlineKbSchemaDecision(tableCount, probeError)
            if (decision.accepted && decision.queryMode == OfflineKbQueryMode.LIKE_FALLBACK) {
                runCatching {
                    android.util.Log.w(
                        TAG,
                        "FTS5 schema probe failed (${probeError?.message}); using read-only LIKE scan fallback",
                    )
                }
            }
            return decision.takeIf { it.accepted }?.queryMode
        }
    }
}