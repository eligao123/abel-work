package org.mobileagent.v2.app.world

import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.agent.contracts.WorldModelAdvice
import org.mobileagent.v2.app.agent.contracts.WorldModelHook
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.min

/**
 * In-process micro world model backed by the shared kernel SQLite store.
 *
 * It mirrors the semantics of the embedded node world model (edge weights, surprise score,
 * deterministic skip, popup / high-risk prediction) while adding:
 *  - 14-day half-life exponential decay for historical edge weights,
 *  - `appVersionCode` isolation (mismatched rows are down-weighted to 0.25 and excluded from
 *    deterministic-skip decisions so an app upgrade re-accumulates evidence),
 *  - real surprise score derived from the `(lastStateHash, lastAction)` outgoing distribution,
 *  - no-op click pitfall warnings (`noOpWarning` / [queryPitfallWarnings]).
 *
 * The model only owns `v2_micro_world_edges` and `v2_micro_world_states`; it never touches
 * `v2_world_transitions` schema or hash chain fields.
 */
class SqliteMicroWorldModel(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : WorldModelHook {
    private val schema by lazy {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS $TABLE_EDGES (
                    state_hash TEXT NOT NULL,
                    action_key TEXT NOT NULL,
                    next_state_hash TEXT NOT NULL,
                    app_version_code INTEGER NOT NULL,
                    ewma_weight REAL NOT NULL DEFAULT 0,
                    no_change_weight REAL NOT NULL DEFAULT 0,
                    highest_risk TEXT NOT NULL DEFAULT 'LOW',
                    updated_at_ms INTEGER NOT NULL,
                    from_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    to_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (
                        state_hash, from_semantic_anchor_hash, action_key,
                        next_state_hash, to_semantic_anchor_hash, app_version_code
                    )
                )""".trimIndent(),
            )
            migrateEdgeColumns()
            execute(
                """CREATE TABLE IF NOT EXISTS $TABLE_STATES (
                    state_hash TEXT NOT NULL,
                    app_version_code INTEGER NOT NULL,
                    total_weight REAL NOT NULL DEFAULT 0,
                    dominant_weight REAL NOT NULL DEFAULT 0,
                    highest_risk TEXT NOT NULL DEFAULT 'LOW',
                    saw_popup INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL,
                    PRIMARY KEY (state_hash, app_version_code)
                )""".trimIndent(),
            )
            Unit
        }
    }

    /**
     * Idempotent migration driven strictly by `PRAGMA table_info($TABLE_EDGES)` (never blind
     * ALTER + catch): adds the semantic-anchor columns and rebuilds the table to upgrade the
     * primary key to `(state_hash, from_semantic_anchor_hash, action_key) ->
     * (next_state_hash, to_semantic_anchor_hash)` when a legacy table is detected.
     */
    private fun SqliteTransaction.migrateEdgeColumns() {
        val before = query("PRAGMA table_info($TABLE_EDGES)")
        val columnNames = before.mapNotNull { it["name"]?.toString() }.toSet()
        if ("from_semantic_anchor_hash" !in columnNames) {
            execute(
                "ALTER TABLE $TABLE_EDGES ADD COLUMN from_semantic_anchor_hash TEXT NOT NULL DEFAULT ''",
            )
        }
        if ("to_semantic_anchor_hash" !in columnNames) {
            execute(
                "ALTER TABLE $TABLE_EDGES ADD COLUMN to_semantic_anchor_hash TEXT NOT NULL DEFAULT ''",
            )
        }
        val pkColumns = query("PRAGMA table_info($TABLE_EDGES)")
            .filter { ((it["pk"] as? Number)?.toInt() ?: 0) > 0 }
            .sortedBy { (it["pk"] as? Number)?.toInt() ?: 0 }
            .mapNotNull { it["name"]?.toString() }
        val keyUpgraded = pkColumns.contains("from_semantic_anchor_hash") &&
            pkColumns.contains("to_semantic_anchor_hash")
        if (!keyUpgraded) {
            execute("DROP TABLE IF EXISTS $TABLE_EDGES_MIGRATING")
            execute(
                """CREATE TABLE $TABLE_EDGES_MIGRATING (
                    state_hash TEXT NOT NULL,
                    action_key TEXT NOT NULL,
                    next_state_hash TEXT NOT NULL,
                    app_version_code INTEGER NOT NULL,
                    ewma_weight REAL NOT NULL DEFAULT 0,
                    no_change_weight REAL NOT NULL DEFAULT 0,
                    highest_risk TEXT NOT NULL DEFAULT 'LOW',
                    updated_at_ms INTEGER NOT NULL,
                    from_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    to_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    PRIMARY KEY (
                        state_hash, from_semantic_anchor_hash, action_key,
                        next_state_hash, to_semantic_anchor_hash, app_version_code
                    )
                )""".trimIndent(),
            )
            execute(
                """INSERT INTO $TABLE_EDGES_MIGRATING(
                    state_hash, action_key, next_state_hash, app_version_code,
                    ewma_weight, no_change_weight, highest_risk, updated_at_ms,
                    from_semantic_anchor_hash, to_semantic_anchor_hash
                )
                SELECT state_hash, action_key, next_state_hash, app_version_code,
                       ewma_weight, no_change_weight, highest_risk, updated_at_ms,
                       from_semantic_anchor_hash, to_semantic_anchor_hash
                FROM $TABLE_EDGES""".trimIndent(),
            )
            execute("DROP TABLE $TABLE_EDGES")
            execute("ALTER TABLE $TABLE_EDGES_MIGRATING RENAME TO $TABLE_EDGES")
        }
    }

    private data class EdgeRow(
        val actionKey: String,
        val nextStateHash: String,
        val appVersionCode: Long,
        val ewmaWeight: Double,
        val noChangeWeight: Double,
        val highestRisk: TransitionRisk,
        val updatedAtMs: Long,
        val fromSemanticAnchorHash: String = "",
        val toSemanticAnchorHash: String = "",
    )

    override fun advise(stateHash: String, candidateOptions: List<String>): WorldModelAdvice =
        advise(stateHash, candidateOptions, lastStateHash = null, lastAction = null, appVersionCode = 0L)

    override fun advise(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String?,
        lastAction: String?,
        appVersionCode: Long,
    ): WorldModelAdvice = advise(
        stateHash = stateHash,
        candidateOptions = candidateOptions,
        lastStateHash = lastStateHash,
        lastAction = lastAction,
        appVersionCode = appVersionCode,
        semanticAnchorHash = "",
        lastSemanticAnchorHash = "",
    )

    /**
     * Semantic-anchor-aware advice. [semanticAnchorHash] identifies the current surface's
     * semantic anchors (destination key), [lastSemanticAnchorHash] the previous surface's anchors
     * (source key). Blank anchors stay backward compatible with legacy rows (weak match).
     */
    fun advise(
        stateHash: String,
        candidateOptions: List<String>,
        lastStateHash: String?,
        lastAction: String?,
        appVersionCode: Long,
        semanticAnchorHash: String = "",
        lastSemanticAnchorHash: String = "",
    ): WorldModelAdvice {
        if (stateHash.isBlank()) return emptyAdvice()
        ensureSchema()
        val now = nowMs()
        val options = candidateOptions.map(String::trim).filter(String::isNotEmpty).distinct()
        val currentAnchor = semanticAnchorHash.trim()
        val previousAnchor = lastSemanticAnchorHash.trim()
        val stateEdges = store.transaction { queryEdgesForState(stateHash, currentAnchor) }
        val lastEdges = if (!lastStateHash.isNullOrBlank() && !lastAction.isNullOrBlank()) {
            store.transaction {
                queryEdgesForAction(lastStateHash.trim(), lastAction.trim(), previousAnchor)
            }
        } else {
            emptyList()
        }

        var surprise = 0f
        if (lastEdges.isNotEmpty()) {
            var total = 0.0
            var seen = 0.0
            for (edge in lastEdges) {
                val weight = decayedWeight(edge, now) * versionFactor(edge.appVersionCode, appVersionCode)
                total += weight
                if (edge.nextStateHash == stateHash &&
                    semanticAnchorCompatible(edge.toSemanticAnchorHash, currentAnchor)
                ) {
                    seen += weight
                }
            }
            if (total > 0.0) {
                surprise = ((total - seen) / total).toFloat().coerceIn(0f, 1f)
            }
        }

        val highRisk = stateEdges.any { edge ->
            edge.actionKey in options && edge.highestRisk == TransitionRisk.HIGH_RISK_GATE2
        }
        val popupHistory = stateEdges.any { it.highestRisk == TransitionRisk.UNEXPECTED_POPUP } ||
            sawPopupRegistered(stateHash, appVersionCode)

        val predictedRisk: TransitionRisk
        val shortHint: String?
        when {
            highRisk -> {
                predictedRisk = TransitionRisk.HIGH_RISK_GATE2
                shortHint = HINT_HIGH_RISK
            }
            surprise >= SURPRISE_POPUP_THRESHOLD || popupHistory -> {
                predictedRisk = TransitionRisk.UNEXPECTED_POPUP
                shortHint = HINT_POPUP
            }
            else -> {
                predictedRisk = TransitionRisk.LOW
                shortHint = null
            }
        }

        val compatibleEdges = stateEdges.filter { !isVersionMismatch(it.appVersionCode, appVersionCode) }
        var totalCompatible = 0.0
        var dominantCompatible = 0.0
        var highestCompatible = TransitionRisk.LOW
        for (edge in compatibleEdges) {
            val weight = decayedWeight(edge, now)
            totalCompatible += weight
            if (weight > dominantCompatible) dominantCompatible = weight
            highestCompatible = maxRisk(highestCompatible, edge.highestRisk)
        }
        val deterministicHistory = totalCompatible >= DETERMINISTIC_MIN_WEIGHT &&
            dominantCompatible * 10.0 >= totalCompatible * 9.0
        val isDeterministicSkip = predictedRisk == TransitionRisk.LOW &&
            highestCompatible == TransitionRisk.LOW &&
            (options.size <= 1 || deterministicHistory)

        val effectiveTotal = stateEdges.sumOf { edge ->
            decayedWeight(edge, now) * versionFactor(edge.appVersionCode, appVersionCode)
        }
        val confidence = min(1.0, effectiveTotal / CONFIDENCE_FULL_WEIGHT).toFloat()
        val noOpWarning = if (options.size == 1) {
            pitfallWarningFor(stateEdges, options.first(), appVersionCode, now)
        } else {
            null
        }

        return WorldModelAdvice(
            isDeterministicSkip = isDeterministicSkip,
            surpriseScore = surprise,
            predictedRisk = predictedRisk,
            shortHint = shortHint,
            noOpWarning = noOpWarning,
            confidence = confidence,
        )
    }

    override fun recordDecision(triple: CasDecisionTriple) {
        recordDecision(triple, fromSemanticAnchorHash = "", toSemanticAnchorHash = "")
    }

    fun recordDecision(
        triple: CasDecisionTriple,
        fromSemanticAnchorHash: String = "",
        toSemanticAnchorHash: String = "",
    ) {
        val stateHash = triple.stateHash.trim()
        val actionKey = triple.userAction.trim()
        if (stateHash.isEmpty() || actionKey.isEmpty()) return
        val nextHash = triple.deltaNextStateHash.trim().ifEmpty { UNKNOWN_NEXT }
        recordEdge(
            stateHash = stateHash,
            actionKey = actionKey,
            nextStateHash = nextHash,
            appVersionCode = triple.appVersionCode,
            risk = triple.riskTag,
            ewmaIncrement = 1.0,
            noChangeIncrement = if (triple.surfaceChanged) 0.0 else 1.0,
            fromSemanticAnchorHash = fromSemanticAnchorHash.trim(),
            toSemanticAnchorHash = toSemanticAnchorHash.trim(),
        )
    }

    /**
     * Feeds a sanitized world transition ledger row into the micro model.
     * Tainted rows, protected auth surfaces and rows without a before-surface fingerprint are ignored.
     */
    fun recordTransitionRecord(
        record: WorldTransitionRecord,
        appVersionCode: Long = 0L,
        fromSemanticAnchorHash: String = "",
        toSemanticAnchorHash: String = "",
    ) {
        if (record.tainted) return
        if (record.beforeUiSummary == WorldLedgerSanitizer.PROTECTED_AUTH_SURFACE ||
            record.afterUiSummary == WorldLedgerSanitizer.PROTECTED_AUTH_SURFACE
        ) return
        val stateHash = record.beforeSurfaceFingerprint?.trim().orEmpty()
        if (stateHash.isEmpty()) return
        val actionKey = record.actionTargetSummary?.trim()?.takeIf(String::isNotEmpty)
            ?: record.actionKind?.trim()?.takeIf(String::isNotEmpty)
            ?: "UNKNOWN"
        val nextHash = record.afterSurfaceFingerprint?.trim()?.takeIf(String::isNotEmpty) ?: UNKNOWN_NEXT
        val noChange = !record.surfaceChanged || record.outcomeCode.equals("NO_CHANGE", ignoreCase = true)
        recordEdge(
            stateHash = stateHash,
            actionKey = actionKey,
            nextStateHash = nextHash,
            appVersionCode = appVersionCode,
            risk = riskForRecord(record),
            ewmaIncrement = 1.0,
            noChangeIncrement = if (noChange) 1.0 else 0.0,
            fromSemanticAnchorHash = fromSemanticAnchorHash.trim(),
            toSemanticAnchorHash = toSemanticAnchorHash.trim(),
        )
    }

    /**
     * Returns up to [maxHints] short anti-loop hints for actions whose decayed history shows
     * repeated no-page-change clicks on [stateHash]. Output is taint-filtered, redacted and
     * truncated to [MAX_HINT_CHARS] characters.
     */
    fun queryPitfallWarnings(
        stateHash: String,
        appVersionCode: Long = 0L,
        maxHints: Int = 2,
        semanticAnchorHash: String = "",
    ): List<String> {
        if (stateHash.isBlank() || maxHints <= 0) return emptyList()
        ensureSchema()
        val now = nowMs()
        val edges = store.transaction { queryEdgesForState(stateHash, semanticAnchorHash.trim()) }
        val byAction = LinkedHashMap<String, DoubleArray>()
        for (edge in edges) {
            val factor = versionFactor(edge.appVersionCode, appVersionCode)
            val accumulator = byAction.getOrPut(edge.actionKey) { DoubleArray(2) }
            accumulator[0] += decayedWeight(edge, now) * factor
            accumulator[1] += decayedNoChangeWeight(edge, now) * factor
        }
        return byAction.entries
            .asSequence()
            .filter { (_, weights) ->
                weights[1] >= NO_CHANGE_MIN_WEIGHT && weights[0] > 0.0 &&
                    weights[1] / weights[0] >= NO_CHANGE_RATIO
            }
            .sortedByDescending { (_, weights) -> weights[1] }
            .mapNotNull { (action, _) -> pitfallHint(action) }
            .distinct()
            .take(maxHints)
            .toList()
    }

    private fun pitfallWarningFor(
        edges: List<EdgeRow>,
        action: String,
        requestedVersion: Long,
        now: Long,
    ): String? {
        var ewma = 0.0
        var noChange = 0.0
        for (edge in edges) {
            if (edge.actionKey != action) continue
            val factor = versionFactor(edge.appVersionCode, requestedVersion)
            ewma += decayedWeight(edge, now) * factor
            noChange += decayedNoChangeWeight(edge, now) * factor
        }
        if (noChange < NO_CHANGE_MIN_WEIGHT || ewma <= 0.0 || noChange / ewma < NO_CHANGE_RATIO) return null
        return pitfallHint(action)
    }

    private fun pitfallHint(action: String): String? {
        val compact = action.replace(WHITESPACE, " ").trim().take(MAX_ACTION_CHARS)
        if (compact.isEmpty()) return null
        val raw = "历史提示：${compact}在该页多次无页面变化，建议换路径"
        if (Gate1TaintScanner.containsTaint(raw)) return null
        val redacted = runCatching { SensitiveTextRedactor.redact(raw) }.getOrDefault(raw)
        if (Gate1TaintScanner.containsTaint(redacted)) return null
        return redacted.take(MAX_HINT_CHARS)
    }

    private fun recordEdge(
        stateHash: String,
        actionKey: String,
        nextStateHash: String,
        appVersionCode: Long,
        risk: TransitionRisk,
        ewmaIncrement: Double,
        noChangeIncrement: Double,
        fromSemanticAnchorHash: String = "",
        toSemanticAnchorHash: String = "",
    ) {
        ensureSchema()
        val now = nowMs()
        store.transaction {
            val existing = query(
                """SELECT * FROM $TABLE_EDGES
                   WHERE state_hash=? AND action_key=? AND next_state_hash=? AND app_version_code=?
                     AND from_semantic_anchor_hash=? AND to_semantic_anchor_hash=?""",
                listOf(
                    stateHash, actionKey, nextStateHash, appVersionCode,
                    fromSemanticAnchorHash, toSemanticAnchorHash,
                ),
            ).singleOrNull()?.toEdgeRow()
            val decay = decayFactor(now - (existing?.updatedAtMs ?: now))
            val ewma = (existing?.ewmaWeight ?: 0.0) * decay + ewmaIncrement
            val noChange = (existing?.noChangeWeight ?: 0.0) * decay + noChangeIncrement
            val highest = maxRisk(existing?.highestRisk ?: TransitionRisk.LOW, risk)
            execute(
                """INSERT INTO $TABLE_EDGES(
                    state_hash, action_key, next_state_hash, app_version_code,
                    ewma_weight, no_change_weight, highest_risk, updated_at_ms,
                    from_semantic_anchor_hash, to_semantic_anchor_hash
                ) VALUES(?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(
                    state_hash, from_semantic_anchor_hash, action_key,
                    next_state_hash, to_semantic_anchor_hash, app_version_code
                ) DO UPDATE SET
                    ewma_weight=excluded.ewma_weight,
                    no_change_weight=excluded.no_change_weight,
                    highest_risk=excluded.highest_risk,
                    updated_at_ms=excluded.updated_at_ms""".trimIndent(),
                listOf(
                    stateHash, actionKey, nextStateHash, appVersionCode,
                    ewma, noChange, highest.name, now,
                    fromSemanticAnchorHash, toSemanticAnchorHash,
                ),
            )
            refreshStateRow(stateHash, appVersionCode, now)
        }
    }

    private fun SqliteTransaction.refreshStateRow(stateHash: String, appVersionCode: Long, now: Long) {
        val rows = query(
            "SELECT ewma_weight, highest_risk, updated_at_ms FROM $TABLE_EDGES WHERE state_hash=? AND app_version_code=?",
            listOf(stateHash, appVersionCode),
        )
        var total = 0.0
        var dominant = 0.0
        var highest = TransitionRisk.LOW
        for (row in rows) {
            val weight = row.double("ewma_weight") * decayFactor(now - row.long("updated_at_ms"))
            total += weight
            if (weight > dominant) dominant = weight
            highest = maxRisk(highest, parseRisk(row["highest_risk"] as? String))
        }
        val previousPopup = query(
            "SELECT saw_popup FROM $TABLE_STATES WHERE state_hash=? AND app_version_code=?",
            listOf(stateHash, appVersionCode),
        ).singleOrNull()?.long("saw_popup") == 1L
        val sawPopup = previousPopup || highest == TransitionRisk.UNEXPECTED_POPUP
        execute(
            """INSERT INTO $TABLE_STATES(
                state_hash, app_version_code, total_weight, dominant_weight,
                highest_risk, saw_popup, updated_at_ms
            ) VALUES(?,?,?,?,?,?,?)
            ON CONFLICT(state_hash, app_version_code) DO UPDATE SET
                total_weight=excluded.total_weight,
                dominant_weight=excluded.dominant_weight,
                highest_risk=excluded.highest_risk,
                saw_popup=excluded.saw_popup,
                updated_at_ms=excluded.updated_at_ms""".trimIndent(),
            listOf(stateHash, appVersionCode, total, dominant, highest.name, if (sawPopup) 1L else 0L, now),
        )
    }

    private fun SqliteTransaction.queryEdgesForState(
        stateHash: String,
        semanticAnchorHash: String = "",
    ): List<EdgeRow> =
        query("SELECT * FROM $TABLE_EDGES WHERE state_hash=?", listOf(stateHash))
            .mapNotNull { it.toEdgeRow() }
            .filter { semanticAnchorCompatible(it.fromSemanticAnchorHash, semanticAnchorHash) }

    private fun SqliteTransaction.queryEdgesForAction(
        stateHash: String,
        actionKey: String,
        semanticAnchorHash: String = "",
    ): List<EdgeRow> =
        query(
            "SELECT * FROM $TABLE_EDGES WHERE state_hash=? AND action_key=?",
            listOf(stateHash, actionKey),
        ).mapNotNull { it.toEdgeRow() }
            .filter { semanticAnchorCompatible(it.fromSemanticAnchorHash, semanticAnchorHash) }

    /**
     * Both anchors known -> must match exactly (semantic fork isolation).
     * Either anchor blank -> legacy-compatible weak fallback (never crashes existing callers).
     */
    private fun semanticAnchorCompatible(edgeAnchor: String, requestedAnchor: String): Boolean {
        if (edgeAnchor.isBlank() || requestedAnchor.isBlank()) return true
        return edgeAnchor == requestedAnchor
    }

    private fun sawPopupRegistered(stateHash: String, requestedVersion: Long): Boolean {
        val rows = store.transaction {
            query(
                "SELECT app_version_code, saw_popup FROM $TABLE_STATES WHERE state_hash=?",
                listOf(stateHash),
            )
        }
        return rows.any { row ->
            row.long("saw_popup") == 1L &&
                !isVersionMismatch(row.long("app_version_code"), requestedVersion)
        }
    }

    private fun ensureSchema() = schema

    private fun emptyAdvice(): WorldModelAdvice = WorldModelAdvice(
        isDeterministicSkip = false,
        surpriseScore = 0f,
        predictedRisk = TransitionRisk.LOW,
        shortHint = null,
        noOpWarning = null,
        confidence = 0f,
    )

    private fun riskForRecord(record: WorldTransitionRecord): TransitionRisk {
        val outcome = record.outcomeCode.uppercase(Locale.ROOT)
        val riskLevel = record.riskLevel?.uppercase(Locale.ROOT).orEmpty()
        val gate2 = record.gate2Status?.uppercase(Locale.ROOT).orEmpty()
        if (outcome == "AUTH_REQUIRED" || outcome == "BLOCKED_PROMPT_INJECTION" ||
            outcome.contains("GATE2") || outcome.contains("HIGH_RISK") ||
            riskLevel == "L2_HIGH" || gate2 == "REJECTED" || gate2 == "HIGH_RISK" ||
            gate2 == "GATE2" || gate2 == "BLOCKED"
        ) {
            return TransitionRisk.HIGH_RISK_GATE2
        }
        if (outcome.contains("POPUP") || outcome.contains("弹窗")) {
            return TransitionRisk.UNEXPECTED_POPUP
        }
        return TransitionRisk.LOW
    }

    private fun Map<String, Any?>.toEdgeRow(): EdgeRow? {
        val actionKey = this["action_key"] as? String ?: return null
        val nextStateHash = this["next_state_hash"] as? String ?: return null
        return EdgeRow(
            actionKey = actionKey,
            nextStateHash = nextStateHash,
            appVersionCode = long("app_version_code"),
            ewmaWeight = double("ewma_weight"),
            noChangeWeight = double("no_change_weight"),
            highestRisk = parseRisk(this["highest_risk"] as? String),
            updatedAtMs = long("updated_at_ms"),
            fromSemanticAnchorHash = this["from_semantic_anchor_hash"]?.toString().orEmpty(),
            toSemanticAnchorHash = this["to_semantic_anchor_hash"]?.toString().orEmpty(),
        )
    }

    private fun Map<String, Any?>.long(column: String): Long = (this[column] as? Number)?.toLong() ?: 0L
    private fun Map<String, Any?>.double(column: String): Double = (this[column] as? Number)?.toDouble() ?: 0.0

    companion object {
        const val HALF_LIFE_MS = 14L * 24 * 60 * 60 * 1000L
        const val TABLE_EDGES = "v2_micro_world_edges"
        const val TABLE_EDGES_MIGRATING = "v2_micro_world_edges_migrating"
        const val TABLE_STATES = "v2_micro_world_states"
        const val SURPRISE_POPUP_THRESHOLD = 0.8f
        const val NO_CHANGE_MIN_WEIGHT = 1.8
        const val NO_CHANGE_RATIO = 0.70
        const val VERSION_MISMATCH_PENALTY = 0.25
        const val MAX_HINT_CHARS = 80
        const val HINT_HIGH_RISK = "该操作可能触发安全确认"
        const val HINT_POPUP = "页面异常，说跳过或取消"
        private const val DETERMINISTIC_MIN_WEIGHT = 3.0
        private const val CONFIDENCE_FULL_WEIGHT = 3.0
        private const val UNKNOWN_NEXT = "UNKNOWN"
        private const val MAX_ACTION_CHARS = 40
        private val WHITESPACE = Regex("\\s+")

        fun decayFactor(elapsedMs: Long): Double =
            exp(-ln(2.0) * elapsedMs.coerceAtLeast(0L).toDouble() / HALF_LIFE_MS.toDouble())

        fun versionFactor(rowVersion: Long, requestedVersion: Long): Double =
            if (isVersionMismatch(rowVersion, requestedVersion)) VERSION_MISMATCH_PENALTY else 1.0

        fun isVersionMismatch(rowVersion: Long, requestedVersion: Long): Boolean =
            rowVersion != 0L && requestedVersion != 0L && rowVersion != requestedVersion

        private fun decayedWeight(edge: EdgeRow, now: Long): Double =
            edge.ewmaWeight * decayFactor(now - edge.updatedAtMs)

        private fun decayedNoChangeWeight(edge: EdgeRow, now: Long): Double =
            edge.noChangeWeight * decayFactor(now - edge.updatedAtMs)

        private fun riskRank(risk: TransitionRisk): Int = when (risk) {
            TransitionRisk.LOW -> 0
            TransitionRisk.UNEXPECTED_POPUP -> 1
            TransitionRisk.HIGH_RISK_GATE2 -> 2
        }

        private fun maxRisk(a: TransitionRisk, b: TransitionRisk): TransitionRisk =
            if (riskRank(a) >= riskRank(b)) a else b

        private fun parseRisk(raw: String?): TransitionRisk =
            TransitionRisk.entries.firstOrNull { it.name == raw } ?: TransitionRisk.LOW
    }
}