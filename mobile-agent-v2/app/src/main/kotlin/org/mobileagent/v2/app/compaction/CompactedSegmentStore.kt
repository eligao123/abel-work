package org.mobileagent.v2.app.compaction

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.security.MessageDigest

/** One folded message as persisted inside a compacted history segment. */
data class CompactedMessageRecord(
    val role: String,
    val content: String,
    val untrusted: Boolean = false,
    val taintTag: String? = null,
)

/** Self-contained persisted segment produced by deterministic history folding (no LLM call). */
data class CompactedSegment(
    val segmentId: String,
    val scopeKey: String,
    val domain: String,
    val createdAtMs: Long,
    val foldedCount: Int,
    val containsUntrusted: Boolean,
    val taintSummary: String,
    val summaryText: String,
    val payloadText: String,
    val payloadBytes: Int,
    val sha256: String,
)

/** Bounded read-back slice of a persisted segment. */
data class CompactedSegmentSlice(
    val segmentId: String,
    val offsetChars: Int,
    val totalChars: Int,
    val content: String,
    val hasMore: Boolean,
    val nextOffsetChars: Int?,
    val payloadBytes: Int,
    val sha256: String,
    val containsUntrusted: Boolean,
    val taintSummary: String,
)

/**
 * Fail-closed storage boundary for deterministic compacted segments.
 *
 * Every read is scoped: a segment persisted for one run/session can never be read through another
 * scope key, even when the caller knows the exact segment id.
 */
interface CompactedSegmentStore {
    fun save(segment: CompactedSegment)

    fun readSlice(
        segmentId: String,
        expectedScopeKey: String,
        offsetChars: Int = 0,
        maxChars: Int = DEFAULT_SLICE_CHARS,
    ): CompactedSegmentSlice?

    fun pruneScope(scopeKey: String, keepLatest: Int = DEFAULT_KEEP_LATEST) {}

    companion object {
        const val MAX_PAYLOAD_BYTES: Int = 256 * 1024
        const val DEFAULT_SLICE_CHARS: Int = 4_000
        const val MAX_SLICE_CHARS: Int = 16_000
        const val DEFAULT_KEEP_LATEST: Int = 20
        const val MAX_SEGMENT_ID_CHARS: Int = 80
        val SEGMENT_ID_REGEX: Regex = Regex("^[A-Za-z0-9_-]{4,80}$")
    }
}

internal object CompactedSegmentNormalization {
    fun validateAndNormalize(segment: CompactedSegment): CompactedSegment {
        require(CompactedSegmentStore.SEGMENT_ID_REGEX.matches(segment.segmentId)) {
            "INVALID_SEGMENT_ID: segmentId must match ^[A-Za-z0-9_-]{4,80}$"
        }
        require(segment.scopeKey.isNotBlank()) { "INVALID_SCOPE_KEY: scopeKey must not be blank" }
        require(segment.domain.isNotBlank()) { "INVALID_DOMAIN: domain must not be blank" }
        val payloadBytes = segment.payloadText.toByteArray(Charsets.UTF_8).size
        require(payloadBytes <= CompactedSegmentStore.MAX_PAYLOAD_BYTES) {
            "PAYLOAD_TOO_LARGE: segment payload is $payloadBytes bytes (max ${CompactedSegmentStore.MAX_PAYLOAD_BYTES})"
        }
        return segment.copy(
            payloadBytes = payloadBytes,
            sha256 = sha256Hex(segment.payloadText),
        )
    }

    fun slice(segment: CompactedSegment, offsetChars: Int, maxChars: Int): CompactedSegmentSlice {
        val payload = segment.payloadText
        val safeOffset = offsetChars.coerceIn(0, payload.length)
        val clampedMax = maxChars.coerceIn(1, CompactedSegmentStore.MAX_SLICE_CHARS)
        val end = (safeOffset.toLong() + clampedMax.toLong()).coerceAtMost(payload.length.toLong()).toInt()
        val hasMore = end < payload.length
        return CompactedSegmentSlice(
            segmentId = segment.segmentId,
            offsetChars = safeOffset,
            totalChars = payload.length,
            content = if (safeOffset >= end) "" else payload.substring(safeOffset, end),
            hasMore = hasMore,
            nextOffsetChars = if (hasMore) end else null,
            payloadBytes = segment.payloadBytes,
            sha256 = segment.sha256,
            containsUntrusted = segment.containsUntrusted,
            taintSummary = segment.taintSummary,
        )
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}

/** In-memory store for pure JVM tests and appContext-less runtime fallback. */
class InMemoryCompactedSegmentStore : CompactedSegmentStore {
    private val lock = Any()
    private val segments = LinkedHashMap<String, CompactedSegment>()

    override fun save(segment: CompactedSegment) {
        val normalized = CompactedSegmentNormalization.validateAndNormalize(segment)
        synchronized(lock) {
            val existing = segments[normalized.segmentId]
            require(existing == null || existing.scopeKey == normalized.scopeKey) {
                "SEGMENT_ID_SCOPE_CONFLICT: segmentId already belongs to a different scope"
            }
            segments[normalized.segmentId] = normalized
        }
    }

    override fun readSlice(
        segmentId: String,
        expectedScopeKey: String,
        offsetChars: Int,
        maxChars: Int,
    ): CompactedSegmentSlice? {
        if (!CompactedSegmentStore.SEGMENT_ID_REGEX.matches(segmentId) || expectedScopeKey.isBlank()) {
            return null
        }
        val segment = synchronized(lock) {
            segments[segmentId]?.takeIf { it.scopeKey == expectedScopeKey }
        } ?: return null
        return CompactedSegmentNormalization.slice(segment, offsetChars, maxChars)
    }

    override fun pruneScope(scopeKey: String, keepLatest: Int) {
        if (scopeKey.isBlank()) return
        synchronized(lock) {
            val scoped = segments.values
                .filter { it.scopeKey == scopeKey }
                .sortedWith(compareByDescending<CompactedSegment> { it.createdAtMs }.thenByDescending { it.segmentId })
            scoped.drop(keepLatest.coerceAtLeast(0)).forEach { segments.remove(it.segmentId) }
        }
    }
}

/** Isolated lightweight SQLite store (`compacted_segments.db`); never touches ChatHistoryStore tables. */
class SqliteCompactedSegmentStore(context: Context) : CompactedSegmentStore {
    private val helper = Helper(context.applicationContext ?: context)

    override fun save(segment: CompactedSegment) {
        val normalized = CompactedSegmentNormalization.validateAndNormalize(segment)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val existingScope = db.rawQuery(
                "SELECT scope_key FROM $TABLE WHERE $COL_ID = ? LIMIT 1",
                arrayOf(normalized.segmentId),
            ).use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
            require(existingScope == null || existingScope == normalized.scopeKey) {
                "SEGMENT_ID_SCOPE_CONFLICT: segmentId already belongs to a different scope"
            }
            val values = ContentValues().apply {
                put(COL_ID, normalized.segmentId)
                put(COL_SCOPE, normalized.scopeKey)
                put(COL_DOMAIN, normalized.domain)
                put(COL_CREATED, normalized.createdAtMs)
                put(COL_FOLDED, normalized.foldedCount)
                put(COL_UNTRUSTED, if (normalized.containsUntrusted) 1 else 0)
                put(COL_TAINT, normalized.taintSummary)
                put(COL_SUMMARY, normalized.summaryText)
                put(COL_PAYLOAD, normalized.payloadText)
                put(COL_BYTES, normalized.payloadBytes)
                put(COL_SHA, normalized.sha256)
            }
            db.insertWithOnConflict(TABLE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun readSlice(
        segmentId: String,
        expectedScopeKey: String,
        offsetChars: Int,
        maxChars: Int,
    ): CompactedSegmentSlice? {
        if (!CompactedSegmentStore.SEGMENT_ID_REGEX.matches(segmentId) || expectedScopeKey.isBlank()) {
            return null
        }
        val db = helper.readableDatabase
        val segment = db.rawQuery(
            "SELECT $COL_ID, $COL_SCOPE, $COL_DOMAIN, $COL_CREATED, $COL_FOLDED, $COL_UNTRUSTED, " +
                "$COL_TAINT, $COL_SUMMARY, $COL_PAYLOAD, $COL_BYTES, $COL_SHA " +
                "FROM $TABLE WHERE $COL_ID = ? AND $COL_SCOPE = ? LIMIT 1",
            arrayOf(segmentId, expectedScopeKey),
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            CompactedSegment(
                segmentId = cursor.getString(0),
                scopeKey = cursor.getString(1),
                domain = cursor.getString(2),
                createdAtMs = cursor.getLong(3),
                foldedCount = cursor.getInt(4),
                containsUntrusted = cursor.getInt(5) != 0,
                taintSummary = cursor.getString(6),
                summaryText = cursor.getString(7),
                payloadText = cursor.getString(8),
                payloadBytes = cursor.getInt(9),
                sha256 = cursor.getString(10),
            )
        } ?: return null
        if (segment.scopeKey != expectedScopeKey) return null
        return CompactedSegmentNormalization.slice(segment, offsetChars, maxChars)
    }

    override fun pruneScope(scopeKey: String, keepLatest: Int) {
        if (scopeKey.isBlank()) return
        val keep = keepLatest.coerceAtLeast(0)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (keep == 0) {
                db.delete(TABLE, "$COL_SCOPE = ?", arrayOf(scopeKey))
            } else {
                db.execSQL(
                    "DELETE FROM $TABLE WHERE $COL_SCOPE = ? AND $COL_ID NOT IN (" +
                        "SELECT $COL_ID FROM $TABLE WHERE $COL_SCOPE = ? " +
                        "ORDER BY $COL_CREATED DESC, $COL_ID DESC LIMIT ?)",
                    arrayOf(scopeKey, scopeKey, keep),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private class Helper(context: Context) : SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE (" +
                    "$COL_ID TEXT PRIMARY KEY NOT NULL, " +
                    "$COL_SCOPE TEXT NOT NULL, " +
                    "$COL_DOMAIN TEXT NOT NULL, " +
                    "$COL_CREATED INTEGER NOT NULL, " +
                    "$COL_FOLDED INTEGER NOT NULL, " +
                    "$COL_UNTRUSTED INTEGER NOT NULL, " +
                    "$COL_TAINT TEXT NOT NULL, " +
                    "$COL_SUMMARY TEXT NOT NULL, " +
                    "$COL_PAYLOAD TEXT NOT NULL, " +
                    "$COL_BYTES INTEGER NOT NULL, " +
                    "$COL_SHA TEXT NOT NULL)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_${TABLE}_scope_created ON $TABLE ($COL_SCOPE, $COL_CREATED)",
            )
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            onCreate(db)
        }
    }

    private companion object {
        const val DB_NAME = "compacted_segments.db"
        const val DB_VERSION = 1
        const val TABLE = "compacted_segments"
        const val COL_ID = "segment_id"
        const val COL_SCOPE = "scope_key"
        const val COL_DOMAIN = "domain"
        const val COL_CREATED = "created_at_ms"
        const val COL_FOLDED = "folded_count"
        const val COL_UNTRUSTED = "contains_untrusted"
        const val COL_TAINT = "taint_summary"
        const val COL_SUMMARY = "summary_text"
        const val COL_PAYLOAD = "payload_text"
        const val COL_BYTES = "payload_bytes"
        const val COL_SHA = "sha256"
    }
}
