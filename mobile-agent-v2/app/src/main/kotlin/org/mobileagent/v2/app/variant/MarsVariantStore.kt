package org.mobileagent.v2.app.variant

import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction

/** Outcome of a turn executed under an active variant, tracked for promotion/quality metrics. */
enum class VariantTurnOutcome {
    CLEAN_COMPLETION,
    TIMEOUT_OR_ERROR,
    USER_CORRECTION,
}

/** Per-variant runtime metrics persisted locally without secrets or raw prompt bodies. */
data class VariantUsageStats(
    val variantId: String,
    val triggerCount: Int = 0,
    val cleanCompletionCount: Int = 0,
    val timeoutOrErrorCount: Int = 0,
    val userCorrectionCount: Int = 0,
    val lastUsedAtMs: Long = 0L,
) {
    val errorOrCorrectionCount: Int
        get() = timeoutOrErrorCount + userCorrectionCount

    val errorOrCorrectionRate: Double
        get() = if (triggerCount <= 0) 0.0 else errorOrCorrectionCount.toDouble() / triggerCount.toDouble()
}

/** Persisted user-confirmed permanent variant with version history for rollback. */
data class PromotedVariantRecord(
    val manifest: MarsVariantManifest,
    val version: Int,
    val promotedAtMs: Long,
    val updatedAtMs: Long,
    val canRollback: Boolean,
    val snapshotCount: Int,
)

/** Thresholds governing when an AD_HOC variant qualifies for non-blocking promotion suggestion. */
data class VariantPromotionPolicy(
    val minTriggerCount: Int = 3,
    val maxErrorOrCorrectionRate: Double = 0.25,
) {
    init {
        require(minTriggerCount >= 1) { "minTriggerCount must be >= 1" }
        require(maxErrorOrCorrectionRate in 0.0..1.0) { "maxErrorOrCorrectionRate must be in 0.0..1.0" }
    }
}

/** Read-only suggestion rendered in UI; persisted as PROMOTED only after explicit user confirmation. */
data class VariantPromotionSuggestion(
    val candidateManifest: MarsVariantManifest,
    val stats: VariantUsageStats,
    val rationaleZh: String,
)

/** Storage contract for promoted variants, per-variant metrics, and promotion suggestions. */
interface MarsVariantStore {
    fun listPromoted(): List<PromotedVariantRecord>
    fun getPromoted(variantId: String): PromotedVariantRecord?
    fun promote(manifest: MarsVariantManifest, nowMs: Long = System.currentTimeMillis()): PromotedVariantRecord
    fun rollbackPromoted(variantId: String, nowMs: Long = System.currentTimeMillis()): PromotedVariantRecord?
    fun deletePromoted(variantId: String): Boolean

    fun recordTrigger(manifest: MarsVariantManifest, nowMs: Long = System.currentTimeMillis()): VariantUsageStats
    fun recordOutcome(
        variantId: String,
        outcome: VariantTurnOutcome,
        nowMs: Long = System.currentTimeMillis(),
    ): VariantUsageStats

    fun getStats(variantId: String): VariantUsageStats?
    fun listAllStats(): List<VariantUsageStats>

    fun dismissPromotionSuggestion(variantId: String)
    fun evaluatePromotionSuggestion(
        variantId: String,
        policy: VariantPromotionPolicy = VariantPromotionPolicy(),
    ): VariantPromotionSuggestion?
}

/**
 * Isolated SQLite-backed implementation of [MarsVariantStore].
 *
 * Manages 3 dedicated `variant_*` tables so it never alters or interferes with
 * `SqliteSkillRegistryStore` tables (`skills`, `skill_versions`, etc.) in the shared DB.
 */
class SqliteVariantStore(
    private val store: SqliteStore,
) : MarsVariantStore {

    init {
        store.transaction { initializeTables(this) }
    }

    /** Returns the subset of created `variant_*` tables (for schema coexistence diagnostics/tests). */
    fun listVariantTableNames(): Set<String> = store.transaction {
        query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name IN (?,?,?)",
            ALL_TABLES.toList(),
        ).map { it.str("name") }.toSet()
    }

    override fun listPromoted(): List<PromotedVariantRecord> = store.transaction {
        val rows = query(
            """SELECT variant_id, version, promoted_at_ms, updated_at_ms, manifest_json
               FROM $TABLE_PROMOTED ORDER BY updated_at_ms DESC, variant_id ASC""".trimIndent(),
        )
        rows.map { row -> decodePromotedRow(this, row) }
    }

    override fun getPromoted(variantId: String): PromotedVariantRecord? = store.transaction {
        query(
            """SELECT variant_id, version, promoted_at_ms, updated_at_ms, manifest_json
               FROM $TABLE_PROMOTED WHERE variant_id = ?""".trimIndent(),
            listOf(variantId),
        ).singleOrNull()?.let { decodePromotedRow(this, it) }
    }

    override fun promote(manifest: MarsVariantManifest, nowMs: Long): PromotedVariantRecord {
        if (manifest.variantId in MarsSeedVariants.RESERVED_IDS) {
            throw VariantSchemaException("RESERVED_VARIANT_ID", "内置变体 ID 不可被固化覆盖：${manifest.variantId}")
        }
        val safeCap = if (manifest.origin == VariantOrigin.AD_HOC) VariantRiskCap.READ_ONLY else manifest.maxRiskCap
        val promotedManifest = manifest.copy(
            origin = VariantOrigin.PROMOTED,
            maxRiskCap = safeCap,
            allowedTools = VariantToolPolicy.filterForRiskCap(manifest.allowedTools, safeCap),
        )
        val encoded = MarsVariantManifestCodec.encode(promotedManifest)

        return store.transaction {
            val existing = query(
                """SELECT version, promoted_at_ms, manifest_json
                   FROM $TABLE_PROMOTED WHERE variant_id = ?""".trimIndent(),
                listOf(promotedManifest.variantId),
            ).singleOrNull()

            if (existing == null) {
                val version = 1
                execute(
                    """INSERT INTO $TABLE_PROMOTED (
                        variant_id, version, promoted_at_ms, updated_at_ms, manifest_json
                    ) VALUES (?,?,?,?,?)""".trimIndent(),
                    listOf(promotedManifest.variantId, version, nowMs, nowMs, encoded),
                )
                ensureSnapshot(this, promotedManifest.variantId, version, encoded, nowMs)
                PromotedVariantRecord(
                    manifest = promotedManifest,
                    version = version,
                    promotedAtMs = nowMs,
                    updatedAtMs = nowMs,
                    canRollback = false,
                    snapshotCount = 1,
                )
            } else {
                val prevVersion = existing.num("version").toInt()
                val prevJson = existing.str("manifest_json")
                val promotedAtMs = existing.num("promoted_at_ms")
                ensureSnapshot(this, promotedManifest.variantId, prevVersion, prevJson, nowMs)

                val nextVersion = prevVersion + 1
                execute(
                    """UPDATE $TABLE_PROMOTED
                       SET version = ?, updated_at_ms = ?, manifest_json = ?
                       WHERE variant_id = ?""".trimIndent(),
                    listOf(nextVersion, nowMs, encoded, promotedManifest.variantId),
                )
                ensureSnapshot(this, promotedManifest.variantId, nextVersion, encoded, nowMs)
                val snapshotCount = countSnapshots(this, promotedManifest.variantId)
                PromotedVariantRecord(
                    manifest = promotedManifest,
                    version = nextVersion,
                    promotedAtMs = promotedAtMs,
                    updatedAtMs = nowMs,
                    canRollback = snapshotCount > 1,
                    snapshotCount = snapshotCount,
                )
            }
        }
    }

    override fun rollbackPromoted(variantId: String, nowMs: Long): PromotedVariantRecord? = store.transaction {
        val current = query(
            """SELECT version, promoted_at_ms
               FROM $TABLE_PROMOTED WHERE variant_id = ?""".trimIndent(),
            listOf(variantId),
        ).singleOrNull() ?: return@transaction null

        val currentVersion = current.num("version").toInt()
        val promotedAtMs = current.num("promoted_at_ms")
        val previousSnapshot = query(
            """SELECT version, manifest_json
               FROM $TABLE_SNAPSHOTS
               WHERE variant_id = ? AND version < ?
               ORDER BY version DESC LIMIT 1""".trimIndent(),
            listOf(variantId, currentVersion),
        ).singleOrNull() ?: return@transaction null

        val targetVersion = previousSnapshot.num("version").toInt()
        val targetJson = previousSnapshot.str("manifest_json")
        val restoredManifest = MarsVariantManifestCodec.decodeStrict(targetJson)

        execute(
            """UPDATE $TABLE_PROMOTED
               SET version = ?, updated_at_ms = ?, manifest_json = ?
               WHERE variant_id = ?""".trimIndent(),
            listOf(targetVersion, nowMs, targetJson, variantId),
        )
        execute(
            "DELETE FROM $TABLE_SNAPSHOTS WHERE variant_id = ? AND version > ?",
            listOf(variantId, targetVersion),
        )
        val remainingSnapshots = countSnapshots(this, variantId)
        PromotedVariantRecord(
            manifest = restoredManifest,
            version = targetVersion,
            promotedAtMs = promotedAtMs,
            updatedAtMs = nowMs,
            canRollback = remainingSnapshots > 1,
            snapshotCount = remainingSnapshots,
        )
    }

    override fun deletePromoted(variantId: String): Boolean = store.transaction {
        val deleted = execute("DELETE FROM $TABLE_PROMOTED WHERE variant_id = ?", listOf(variantId))
        execute("DELETE FROM $TABLE_SNAPSHOTS WHERE variant_id = ?", listOf(variantId))
        deleted > 0
    }

    override fun recordTrigger(manifest: MarsVariantManifest, nowMs: Long): VariantUsageStats {
        val safeCandidateJson = if (manifest.origin == VariantOrigin.AD_HOC) {
            MarsVariantManifestCodec.encode(manifest)
        } else {
            null
        }
        return store.transaction {
            val existing = query(
                """SELECT trigger_count, clean_completion_count, timeout_or_error_count,
                          user_correction_count, last_used_at_ms, last_ad_hoc_manifest_json,
                          promotion_dismissed_at_trigger
                   FROM $TABLE_STATS WHERE variant_id = ?""".trimIndent(),
                listOf(manifest.variantId),
            ).singleOrNull()

            if (existing == null) {
                execute(
                    """INSERT INTO $TABLE_STATS (
                        variant_id, trigger_count, clean_completion_count, timeout_or_error_count,
                        user_correction_count, last_used_at_ms, last_ad_hoc_manifest_json,
                        promotion_dismissed_at_trigger
                    ) VALUES (?,?,?,?,?,?,?,?)""".trimIndent(),
                    listOf(manifest.variantId, 1, 0, 0, 0, nowMs, safeCandidateJson, 0),
                )
                VariantUsageStats(
                    variantId = manifest.variantId,
                    triggerCount = 1,
                    lastUsedAtMs = nowMs,
                )
            } else {
                val nextTrigger = existing.num("trigger_count").toInt() + 1
                val cleanCount = existing.num("clean_completion_count").toInt()
                val errCount = existing.num("timeout_or_error_count").toInt()
                val corrCount = existing.num("user_correction_count").toInt()
                val manifestJsonToStore = safeCandidateJson ?: existing.optStr("last_ad_hoc_manifest_json")
                execute(
                    """UPDATE $TABLE_STATS
                       SET trigger_count = ?, last_used_at_ms = ?, last_ad_hoc_manifest_json = ?
                       WHERE variant_id = ?""".trimIndent(),
                    listOf(nextTrigger, nowMs, manifestJsonToStore, manifest.variantId),
                )
                VariantUsageStats(
                    variantId = manifest.variantId,
                    triggerCount = nextTrigger,
                    cleanCompletionCount = cleanCount,
                    timeoutOrErrorCount = errCount,
                    userCorrectionCount = corrCount,
                    lastUsedAtMs = nowMs,
                )
            }
        }
    }

    override fun recordOutcome(
        variantId: String,
        outcome: VariantTurnOutcome,
        nowMs: Long,
    ): VariantUsageStats = store.transaction {
        val existing = query(
            """SELECT trigger_count, clean_completion_count, timeout_or_error_count,
                      user_correction_count, last_used_at_ms
               FROM $TABLE_STATS WHERE variant_id = ?""".trimIndent(),
            listOf(variantId),
        ).singleOrNull()

        val triggerCount = existing?.num("trigger_count")?.toInt() ?: 0
        var cleanCount = existing?.num("clean_completion_count")?.toInt() ?: 0
        var errCount = existing?.num("timeout_or_error_count")?.toInt() ?: 0
        var corrCount = existing?.num("user_correction_count")?.toInt() ?: 0
        when (outcome) {
            VariantTurnOutcome.CLEAN_COMPLETION -> cleanCount++
            VariantTurnOutcome.TIMEOUT_OR_ERROR -> errCount++
            VariantTurnOutcome.USER_CORRECTION -> corrCount++
        }

        if (existing == null) {
            execute(
                """INSERT INTO $TABLE_STATS (
                    variant_id, trigger_count, clean_completion_count, timeout_or_error_count,
                    user_correction_count, last_used_at_ms, last_ad_hoc_manifest_json,
                    promotion_dismissed_at_trigger
                ) VALUES (?,?,?,?,?,?,?,?)""".trimIndent(),
                listOf(variantId, triggerCount, cleanCount, errCount, corrCount, nowMs, null, 0),
            )
        } else {
            execute(
                """UPDATE $TABLE_STATS
                   SET clean_completion_count = ?, timeout_or_error_count = ?,
                       user_correction_count = ?, last_used_at_ms = ?
                   WHERE variant_id = ?""".trimIndent(),
                listOf(cleanCount, errCount, corrCount, nowMs, variantId),
            )
        }
        VariantUsageStats(
            variantId = variantId,
            triggerCount = triggerCount,
            cleanCompletionCount = cleanCount,
            timeoutOrErrorCount = errCount,
            userCorrectionCount = corrCount,
            lastUsedAtMs = nowMs,
        )
    }

    override fun getStats(variantId: String): VariantUsageStats? = store.transaction {
        query(
            """SELECT variant_id, trigger_count, clean_completion_count, timeout_or_error_count,
                      user_correction_count, last_used_at_ms
               FROM $TABLE_STATS WHERE variant_id = ?""".trimIndent(),
            listOf(variantId),
        ).singleOrNull()?.let(::decodeStatsRow)
    }

    override fun listAllStats(): List<VariantUsageStats> = store.transaction {
        query(
            """SELECT variant_id, trigger_count, clean_completion_count, timeout_or_error_count,
                      user_correction_count, last_used_at_ms
               FROM $TABLE_STATS ORDER BY last_used_at_ms DESC, variant_id ASC""".trimIndent(),
        ).map(::decodeStatsRow)
    }

    override fun dismissPromotionSuggestion(variantId: String) {
        store.transaction {
            val row = query(
                "SELECT trigger_count FROM $TABLE_STATS WHERE variant_id = ?",
                listOf(variantId),
            ).singleOrNull() ?: return@transaction
            val triggerCount = row.num("trigger_count").toInt()
            execute(
                "UPDATE $TABLE_STATS SET promotion_dismissed_at_trigger = ? WHERE variant_id = ?",
                listOf(triggerCount, variantId),
            )
        }
    }

    override fun evaluatePromotionSuggestion(
        variantId: String,
        policy: VariantPromotionPolicy,
    ): VariantPromotionSuggestion? {
        if (variantId in MarsSeedVariants.RESERVED_IDS) return null
        return store.transaction {
            val alreadyPromoted = query(
                "SELECT variant_id FROM $TABLE_PROMOTED WHERE variant_id = ?",
                listOf(variantId),
            ).isNotEmpty()
            if (alreadyPromoted) return@transaction null

            val row = query(
                """SELECT variant_id, trigger_count, clean_completion_count, timeout_or_error_count,
                          user_correction_count, last_used_at_ms, last_ad_hoc_manifest_json,
                          promotion_dismissed_at_trigger
                   FROM $TABLE_STATS WHERE variant_id = ?""".trimIndent(),
                listOf(variantId),
            ).singleOrNull() ?: return@transaction null

            val stats = decodeStatsRow(row)
            val dismissedAt = row.num("promotion_dismissed_at_trigger").toInt()
            if (stats.triggerCount < policy.minTriggerCount) return@transaction null
            if (dismissedAt > 0 && stats.triggerCount < dismissedAt + policy.minTriggerCount) {
                return@transaction null
            }
            if (stats.errorOrCorrectionRate > policy.maxErrorOrCorrectionRate) return@transaction null

            val rawManifest = row.optStr("last_ad_hoc_manifest_json") ?: return@transaction null
            val candidate = runCatching {
                MarsVariantManifestCodec.decodeAdHocSafe(rawManifest, MarsSeedVariants.RESERVED_IDS)
            }.getOrNull() ?: return@transaction null

            val pct = ((1.0 - stats.errorOrCorrectionRate) * 100.0).toInt().coerceIn(0, 100)
            VariantPromotionSuggestion(
                candidateManifest = candidate,
                stats = stats,
                rationaleZh = "已累计触发 ${stats.triggerCount} 次，稳定率 $pct%，可固化为常驻专精（仍保持只读安全边界）。",
            )
        }
    }

    private fun decodePromotedRow(tx: SqliteTransaction, row: Map<String, Any?>): PromotedVariantRecord {
        val variantId = row.str("variant_id")
        val manifest = MarsVariantManifestCodec.decodeStrict(row.str("manifest_json"))
        val snapshotCount = countSnapshots(tx, variantId)
        return PromotedVariantRecord(
            manifest = manifest,
            version = row.num("version").toInt(),
            promotedAtMs = row.num("promoted_at_ms"),
            updatedAtMs = row.num("updated_at_ms"),
            canRollback = snapshotCount > 1,
            snapshotCount = snapshotCount,
        )
    }

    private fun decodeStatsRow(row: Map<String, Any?>): VariantUsageStats = VariantUsageStats(
        variantId = row.str("variant_id"),
        triggerCount = row.num("trigger_count").toInt(),
        cleanCompletionCount = row.num("clean_completion_count").toInt(),
        timeoutOrErrorCount = row.num("timeout_or_error_count").toInt(),
        userCorrectionCount = row.num("user_correction_count").toInt(),
        lastUsedAtMs = row.num("last_used_at_ms"),
    )

    private fun ensureSnapshot(
        tx: SqliteTransaction,
        variantId: String,
        version: Int,
        manifestJson: String,
        recordedAtMs: Long,
    ) {
        val exists = tx.query(
            "SELECT version FROM $TABLE_SNAPSHOTS WHERE variant_id = ? AND version = ?",
            listOf(variantId, version),
        ).isNotEmpty()
        if (!exists) {
            tx.execute(
                """INSERT INTO $TABLE_SNAPSHOTS (
                    variant_id, version, manifest_json, recorded_at_ms
                ) VALUES (?,?,?,?)""".trimIndent(),
                listOf(variantId, version, manifestJson, recordedAtMs),
            )
        }
    }

    private fun countSnapshots(tx: SqliteTransaction, variantId: String): Int {
        val row = tx.query(
            "SELECT COUNT(*) AS cnt FROM $TABLE_SNAPSHOTS WHERE variant_id = ?",
            listOf(variantId),
        ).singleOrNull()
        return row?.num("cnt")?.toInt() ?: 0
    }

    private fun initializeTables(tx: SqliteTransaction) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_PROMOTED (
                variant_id TEXT PRIMARY KEY,
                version INTEGER NOT NULL,
                promoted_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                manifest_json TEXT NOT NULL
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_SNAPSHOTS (
                variant_id TEXT NOT NULL,
                version INTEGER NOT NULL,
                manifest_json TEXT NOT NULL,
                recorded_at_ms INTEGER NOT NULL,
                PRIMARY KEY(variant_id, version)
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_STATS (
                variant_id TEXT PRIMARY KEY,
                trigger_count INTEGER NOT NULL,
                clean_completion_count INTEGER NOT NULL,
                timeout_or_error_count INTEGER NOT NULL,
                user_correction_count INTEGER NOT NULL,
                last_used_at_ms INTEGER NOT NULL,
                last_ad_hoc_manifest_json TEXT,
                promotion_dismissed_at_trigger INTEGER NOT NULL DEFAULT 0
            )""".trimIndent(),
        )
        tx.execute("CREATE INDEX IF NOT EXISTS idx_variant_promoted_updated ON $TABLE_PROMOTED(updated_at_ms)")
    }

    private fun Map<String, Any?>.str(key: String): String = get(key)?.toString() ?: ""
    private fun Map<String, Any?>.optStr(key: String): String? = get(key)?.toString()
    private fun Map<String, Any?>.num(key: String): Long =
        (get(key) as? Number)?.toLong() ?: get(key)?.toString()?.toLongOrNull() ?: 0L

    companion object {
        const val TABLE_PROMOTED: String = "variant_promoted"
        const val TABLE_SNAPSHOTS: String = "variant_promoted_snapshots"
        const val TABLE_STATS: String = "variant_usage_stats"

        val ALL_TABLES: Set<String> = setOf(
            TABLE_PROMOTED,
            TABLE_SNAPSHOTS,
            TABLE_STATS,
        )
    }
}
