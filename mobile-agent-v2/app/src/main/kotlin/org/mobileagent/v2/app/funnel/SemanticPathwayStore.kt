package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import org.mobileagent.v2.spi.WindowSecurityState
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/** Lifecycle state for a learned CAS symbolic pathway edge. */
enum class PathwayStatus {
    CANDIDATE,
    PROMOTED,
    DEMOTED;

    companion object {
        fun fromNameOrDefault(raw: String?, fallback: PathwayStatus = CANDIDATE): PathwayStatus =
            entries.firstOrNull { it.name.equals(raw?.trim(), ignoreCase = true) } ?: fallback
    }
}

/**
 * Resolution-independent semantic anchor extracted from a redacted [PrunedNode].
 * Never locks onto absolute pixel coordinates; uses normalized [0..1000] viewport buckets.
 */
data class PathwayAnchorSignature(
    val semanticRole: String? = null,
    val classSimpleName: String? = null,
    val sanitizedLabel: String? = null,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val viewportBucketX: Int = 500,
    val viewportBucketY: Int = 500,
    val swipeEndBucketX: Int? = null,
    val swipeEndBucketY: Int? = null,
    val typedTextTemplate: String? = null,
) {
    fun shortLabel(): String = buildString {
        sanitizedLabel?.takeIf { it.isNotBlank() }?.let { append(it) }
            ?: semanticRole?.takeIf { it.isNotBlank() }?.let { append(it) }
            ?: classSimpleName?.takeIf { it.isNotBlank() }?.let { append(it) }
            ?: append("node")
        append("@(").append(viewportBucketX).append(',').append(viewportBucketY).append(')')
    }

    fun toJson(): String = StrictJsonCodec.encode(
        buildMap<String, Any?> {
            semanticRole?.let { put("role", it) }
            classSimpleName?.let { put("cls", it) }
            sanitizedLabel?.let { put("label", it) }
            put("click", clickable)
            put("edit", editable)
            put("scroll", scrollable)
            put("bx", viewportBucketX)
            put("by", viewportBucketY)
            swipeEndBucketX?.let { put("ebx", it) }
            swipeEndBucketY?.let { put("eby", it) }
            typedTextTemplate?.let { put("txt", it) }
        },
    )

    companion object {
        const val GOAL_QUERY_PLACEHOLDER = "{{GOAL_QUERY}}"
        private val jsonCodec = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true, rejectUnescapedControls = true)

        fun fromJson(raw: String): PathwayAnchorSignature? = runCatching {
            val map = jsonCodec.parseObject(raw)
            PathwayAnchorSignature(
                semanticRole = (map["role"] as? String)?.takeIf { it.isNotBlank() },
                classSimpleName = (map["cls"] as? String)?.takeIf { it.isNotBlank() },
                sanitizedLabel = (map["label"] as? String)?.takeIf { it.isNotBlank() },
                clickable = map["click"] as? Boolean ?: false,
                editable = map["edit"] as? Boolean ?: false,
                scrollable = map["scroll"] as? Boolean ?: false,
                viewportBucketX = (map["bx"] as? Number)?.toInt()?.coerceIn(0, 1000) ?: 500,
                viewportBucketY = (map["by"] as? Number)?.toInt()?.coerceIn(0, 1000) ?: 500,
                swipeEndBucketX = (map["ebx"] as? Number)?.toInt()?.coerceIn(0, 1000),
                swipeEndBucketY = (map["eby"] as? Number)?.toInt()?.coerceIn(0, 1000),
                typedTextTemplate = (map["txt"] as? String)?.takeIf { it.isNotBlank() },
            )
        }.getOrNull()

        fun normalizeBucket(px: Int, viewportPx: Int): Int {
            if (viewportPx <= 0) return 500
            return ((px.toLong() * 1000L) / viewportPx.toLong()).toInt().coerceIn(0, 1000)
        }

        fun sanitizeStaticLabel(raw: String?): String? {
            val cleaned = raw?.let { Normalizer.normalize(it, Normalizer.Form.NFKC) }
                ?.replace(Regex("\\s+"), " ")
                ?.trim()
                ?.take(48)
                ?.takeIf { it.isNotEmpty() }
                ?: return null
            if (Gate1TaintScanner.containsTaint(cleaned)) return null
            // Strip obvious PII (phone/email/long digit IDs) before storing in pathway graph.
            if (PII_LABEL_REGEX.containsMatchIn(cleaned)) return null
            return cleaned
        }

        private val PII_LABEL_REGEX = Regex("""(?:\b1[3-9]\d{9}\b|\b\d{6,}\b|[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,})""")
    }
}

/** Execution health of a learned pathway; drives automatic DEMOTED enforcement. */
data class PathwayHealthMetrics(
    val hitCount: Int = 0,
    val successCount: Int = 0,
    val lastDriftTimeMs: Long = 0L,
    val consecutiveFailures: Int = 0,
) {
    val successRate: Double
        get() = if (hitCount <= 0) 1.0 else successCount.toDouble() / hitCount.toDouble()
}

/** Structured record emitted whenever a lookup degrades to weak matching due to a blank semantic anchor. */
data class WeakMatchRecord(
    val pathwayId: String,
    val edgeSemanticAnchorHash: String,
    val querySemanticAnchorHash: String,
    val matchSource: String,
    val reason: String = "WEAK_MATCH",
)

data class SemanticPathwayEdge(
    val pathwayId: String,
    val packageName: String,
    val fromSurfaceFp: String,
    val subgoalTag: String,
    val actionType: ActionKind,
    val anchor: PathwayAnchorSignature,
    val expectedNextFp: String,
    val status: PathwayStatus,
    val cleanStreak: Int,
    val surpriseCount: Int,
    val lastSessionId: String,
    val distinctSessions: List<String>,
    val totalHits: Long,
    val updatedAtMs: Long,
    val fromSkeletonFp: String = "",
    val expectedNextSkeletonFp: String = "",
    val appVersionCode: Long = 0L,
    val anchorTokens: Set<String> = emptySet(),
    val fromSemanticAnchorHash: String = "",
    val expectedNextSemanticAnchorHash: String = "",
    val health: PathwayHealthMetrics = PathwayHealthMetrics(),
)

data class PathwayTrajectorySample(
    val sessionId: String,
    val packageName: String,
    val goalTag: String,
    val compactStateJson: String,
    val decisionKind: String,
    val actionType: String,
    val outcomeCode: String,
    val createdAtMs: Long,
)

data class FunnelRuntimeStats(
    val promotedEdges: Int = 0,
    val candidateEdges: Int = 0,
    val demotedEdges: Int = 0,
    val trajectoryCount: Long = 0L,
    val shadowCandidates: Long = 0L,
    val shadowAgreements: Long = 0L,
    val activeL1Hits: Long = 0L,
    val activeL2Hits: Long = 0L,
    val l3Escalations: Long = 0L,
    val surpriseS1: Long = 0L,
    val surpriseS2: Long = 0L,
    val surpriseS3: Long = 0L,
    val surpriseS4: Long = 0L,
    val estimatedSavedTokens: Long = 0L,
) {
    val shadowAgreementRatePct: Int?
        get() = if (shadowCandidates <= 0L) null else ((shadowAgreements * 100L) / shadowCandidates).toInt()

    fun formatCompactLine(): String {
        val shadowPart = shadowAgreementRatePct?.let { "影子一致率 ${it}% ($shadowAgreements/$shadowCandidates)" }
            ?: "影子样本 0"
        return "已晋升 $promotedEdges / 候选 $candidateEdges / 降级 $demotedEdges · " +
            "L1直通 $activeL1Hits · L2快编排 $activeL2Hits · L3慢脑 $l3Escalations · " +
            "$shadowPart · 预计省 ${estimatedSavedTokens} tok · " +
            "中断(S1=$surpriseS1/S2=$surpriseS2/S3=$surpriseS3/S4=$surpriseS4)"
    }
}

/**
 * Hardcoded, non-overridable high-risk action blacklist shared by both
 * [CasExperienceDistiller] (100% refusal to record) and [SurpriseDetector] (S4 forced L3 escalation).
 */
object PathwaySafetyBlacklist {
    val ALLOWED_PATHWAY_ACTIONS: Set<ActionKind> = setOf(
        ActionKind.TAP,
        ActionKind.LONG_PRESS,
        ActionKind.SWIPE,
        ActionKind.TYPE_TEXT,
        ActionKind.BACK,
    )

    val FORBIDDEN_ACTION_KINDS: Set<ActionKind> = setOf(
        ActionKind.PAY,
        ActionKind.SUBMIT,
        ActionKind.SEND,
        ActionKind.DELETE,
        ActionKind.UNKNOWN,
    )

    private val FORBIDDEN_TEXT_REGEX = Regex(
        """(?i)(?:立即购买|提交订单|去结算|去付款|结算|立即打车|立即叫车|确认呼叫|呼叫快车|呼叫出租|呼叫|付款|立即支付|确认支付|支付|免密|开通|授权|同意并开通|登录|注册|验证码|短信验证|密码|人脸识别|指纹|转账|汇款|充值|提现|绑定银行卡|确认下单|下单|买单|购买会员|确认开通|续费|解绑|注销|删除账号|pay\s*now|checkout|place\s*order|submit\s*order|confirm\s*pay|verify\s*code|one[- ]?time|otp|password|passcode|login|log\s*in|sign\s*in|authorize|transfer|withdraw)""",
    )

    fun containsForbiddenText(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC)
        return FORBIDDEN_TEXT_REGEX.containsMatchIn(normalized) ||
            FinancialActionRisk.requiresApproval(normalized)
    }

    fun isNodeForbidden(node: PrunedNode?): Boolean {
        if (node == null) return false
        if (node.sensitive) return true
        return containsForbiddenText(node.text) || containsForbiddenText(node.contentDescription)
    }

    /** Returns non-null refusal reason if this step must NEVER be recorded into L1 pathways. */
    fun refusalReasonForRecording(
        surface: ObservedSurface,
        proposal: ActionProposal,
        targetNode: PrunedNode?,
    ): String? {
        if (proposal.actionKind in FORBIDDEN_ACTION_KINDS || proposal.actionKind !in ALLOWED_PATHWAY_ACTIONS) {
            return "FORBIDDEN_ACTION_KIND:${proposal.actionKind.name}"
        }
        if (surface.isSecureFlagSuspected || surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) {
            return "FLAG_SECURE_SURFACE"
        }
        if (isNodeForbidden(targetNode)) {
            return "FORBIDDEN_TARGET_NODE"
        }
        if (containsForbiddenText(proposal.text)) {
            return "FORBIDDEN_PROPOSAL_TEXT"
        }
        if (proposal.modelRiskLevel?.name == "L2_HIGH") {
            return "MODEL_L2_HIGH_RISK"
        }
        // Check if any visible primary CTA on the surface is a checkout/payment/auth gate boundary.
        val hasHighRiskBoundary = surface.nodes.any { node ->
            node.sensitive || (node.clickable && isNodeForbidden(node))
        }
        if (hasHighRiskBoundary) {
            return "SURFACE_GATE_BOUNDARY"
        }
        return null
    }
}

/**
 * Independent non-red-line business store for L1 CAS Symbolic Pathways (`v2_semantic_pathways`),
 * sanitized fine-tuning trajectories (`v2_pathway_trajectories`), and shadow/active metrics
 * (`v2_pathway_shadow_stats`). Strictly never modifies `v2_world_transitions` or `v2_audit_log`.
 */
class SemanticPathwayStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val weakMatchCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val weakMatchLock = Any()

    /** Total count of degraded (blank semantic anchor on either side) pathway lookups. */
    val weakMatchCount: Long
        get() = weakMatchCounter.get()

    /** Optional listener for structured WEAK_MATCH telemetry (never relies on android.util.Log). */
    @Volatile
    var onWeakMatch: ((WeakMatchRecord) -> Unit)? = null

    /** Most recent structured WEAK_MATCH records (bounded) for debugging and tests. */
    private val recentWeakMatches = java.util.concurrent.CopyOnWriteArrayList<WeakMatchRecord>()
    val weakMatches: List<WeakMatchRecord>
        get() = recentWeakMatches.toList()

    private val schema by lazy {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS $TABLE_PATHWAYS (
                    pathway_id TEXT PRIMARY KEY,
                    pkg_name TEXT NOT NULL,
                    from_surface_fp TEXT NOT NULL,
                    subgoal_tag TEXT NOT NULL,
                    action_type TEXT NOT NULL,
                    anchor_signature_json TEXT NOT NULL,
                    expected_next_fp TEXT NOT NULL,
                    status TEXT NOT NULL,
                    clean_streak INTEGER NOT NULL DEFAULT 0,
                    surprise_count INTEGER NOT NULL DEFAULT 0,
                    last_session_id TEXT NOT NULL,
                    distinct_sessions_json TEXT NOT NULL,
                    total_hits INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL,
                    from_skeleton_fp TEXT NOT NULL DEFAULT '',
                    expected_next_skeleton_fp TEXT NOT NULL DEFAULT '',
                    app_version_code INTEGER NOT NULL DEFAULT 0,
                    anchor_tokens_json TEXT NOT NULL DEFAULT '[]',
                    from_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    expected_next_semantic_anchor_hash TEXT NOT NULL DEFAULT '',
                    health_hit_count INTEGER NOT NULL DEFAULT 0,
                    health_success_count INTEGER NOT NULL DEFAULT 0,
                    consecutive_failures INTEGER NOT NULL DEFAULT 0,
                    last_drift_time_ms INTEGER NOT NULL DEFAULT 0
                )""".trimIndent(),
            )
            migratePathwayColumns()
            execute(
                "CREATE INDEX IF NOT EXISTS idx_v2_semantic_pathways_lookup ON $TABLE_PATHWAYS (pkg_name, from_surface_fp, status)",
            )
            execute(
                "CREATE INDEX IF NOT EXISTS idx_v2_semantic_pathways_skeleton ON $TABLE_PATHWAYS (pkg_name, from_skeleton_fp, status)",
            )
            execute(
                "CREATE INDEX IF NOT EXISTS idx_v2_semantic_pathways_semantic ON $TABLE_PATHWAYS (pkg_name, from_skeleton_fp, from_semantic_anchor_hash, status)",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS $TABLE_TRAJECTORIES (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    session_id TEXT NOT NULL,
                    pkg_name TEXT NOT NULL,
                    goal_tag TEXT NOT NULL,
                    compact_state_json TEXT NOT NULL,
                    decision_kind TEXT NOT NULL,
                    action_type TEXT NOT NULL,
                    outcome_code TEXT NOT NULL,
                    created_at_ms INTEGER NOT NULL
                )""".trimIndent(),
            )
            execute(
                """CREATE TABLE IF NOT EXISTS $TABLE_STATS (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    shadow_candidates INTEGER NOT NULL DEFAULT 0,
                    shadow_agreements INTEGER NOT NULL DEFAULT 0,
                    active_l1_hits INTEGER NOT NULL DEFAULT 0,
                    active_l2_hits INTEGER NOT NULL DEFAULT 0,
                    l3_escalations INTEGER NOT NULL DEFAULT 0,
                    surprise_s1 INTEGER NOT NULL DEFAULT 0,
                    surprise_s2 INTEGER NOT NULL DEFAULT 0,
                    surprise_s3 INTEGER NOT NULL DEFAULT 0,
                    surprise_s4 INTEGER NOT NULL DEFAULT 0,
                    estimated_saved_tokens INTEGER NOT NULL DEFAULT 0,
                    updated_at_ms INTEGER NOT NULL DEFAULT 0
                )""".trimIndent(),
            )
            execute("INSERT OR IGNORE INTO $TABLE_STATS (id, updated_at_ms) VALUES (1, ?)", listOf(nowMs()))
            Unit
        }
    }

    private fun ensureSchema() = schema

    /** Idempotent column migration for databases created before skeleton/version columns existed. */
    private fun SqliteTransaction.migratePathwayColumns() {
        val columns = query("PRAGMA table_info($TABLE_PATHWAYS)").mapNotNull { it["name"]?.toString() }.toSet()
        if ("from_skeleton_fp" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN from_skeleton_fp TEXT NOT NULL DEFAULT ''")
        }
        if ("expected_next_skeleton_fp" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN expected_next_skeleton_fp TEXT NOT NULL DEFAULT ''")
        }
        if ("app_version_code" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN app_version_code INTEGER NOT NULL DEFAULT 0")
        }
        if ("anchor_tokens_json" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN anchor_tokens_json TEXT NOT NULL DEFAULT '[]'")
        }
        if ("from_semantic_anchor_hash" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN from_semantic_anchor_hash TEXT NOT NULL DEFAULT ''")
        }
        if ("expected_next_semantic_anchor_hash" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN expected_next_semantic_anchor_hash TEXT NOT NULL DEFAULT ''")
        }
        if ("health_hit_count" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN health_hit_count INTEGER NOT NULL DEFAULT 0")
        }
        if ("health_success_count" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN health_success_count INTEGER NOT NULL DEFAULT 0")
        }
        if ("consecutive_failures" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN consecutive_failures INTEGER NOT NULL DEFAULT 0")
        }
        if ("last_drift_time_ms" !in columns) {
            execute("ALTER TABLE $TABLE_PATHWAYS ADD COLUMN last_drift_time_ms INTEGER NOT NULL DEFAULT 0")
        }
    }

    /**
     * Records a clean verified transition from a COMPLETED, zero-alert session.
     * Promotes to [PathwayStatus.PROMOTED] once observed cleanly across >= [PROMOTION_CLEAN_STREAK]
     * distinct sessions. When exact fingerprint lookup misses, a non-blank [fromSkeletonFp] falls back
     * to merging across dynamic fingerprints of the same skeleton (when anchors/versions are compatible)
     * so cross-session streaks still accumulate; an app version change restarts probation.
     */
    fun recordCleanObservation(
        sessionId: String,
        packageName: String,
        fromSurfaceFp: String,
        subgoalTag: String,
        actionType: ActionKind,
        anchor: PathwayAnchorSignature,
        expectedNextFp: String,
        fromSkeletonFp: String = "",
        expectedNextSkeletonFp: String = "",
        appVersionCode: Long = 0L,
        anchorTokens: Set<String> = emptySet(),
        fromSemanticAnchorHash: String = "",
        expectedNextSemanticAnchorHash: String = "",
    ): SemanticPathwayEdge {
        ensureSchema()
        val anchorJson = anchor.toJson()
        val normalizedAnchorHash = fromSemanticAnchorHash.trim()
        val normalizedNextAnchorHash = expectedNextSemanticAnchorHash.trim()
        val pathwayId = computePathwayId(
            packageName, fromSurfaceFp, subgoalTag, actionType, normalizedAnchorHash,
        )
        val ts = nowMs()
        return store.transaction {
            val exact = query(
                "SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?",
                listOf(pathwayId),
            ).singleOrNull()?.toEdge()
            val skeletonMatches = if (exact == null && fromSkeletonFp.isNotBlank()) {
                query(
                    """SELECT * FROM $TABLE_PATHWAYS
                       WHERE pkg_name=? AND from_skeleton_fp=? AND subgoal_tag=? AND action_type=?
                       ORDER BY clean_streak DESC, updated_at_ms DESC""".trimIndent(),
                    listOf(packageName, fromSkeletonFp, subgoalTag, actionType.name),
                ).mapNotNull { it.toEdge() }
            } else {
                emptyList()
            }
            val semanticCompatibleSkeletonMatches = skeletonMatches.filter {
                semanticAnchorCompatible(it.fromSemanticAnchorHash, normalizedAnchorHash)
            }
            val existing: SemanticPathwayEdge? = exact?.takeIf {
                semanticAnchorCompatible(it.fromSemanticAnchorHash, normalizedAnchorHash)
            }
                ?: semanticCompatibleSkeletonMatches.firstOrNull { anchorsCompatible(it.anchorTokens, anchorTokens) }
                ?: semanticCompatibleSkeletonMatches.firstOrNull {
                    isVersionChanged(it.appVersionCode, appVersionCode)
                }

            val versionChanged = existing != null && isVersionChanged(existing.appVersionCode, appVersionCode)
            val updated = if (existing == null) {
                SemanticPathwayEdge(
                    pathwayId = pathwayId,
                    packageName = packageName,
                    fromSurfaceFp = fromSurfaceFp,
                    subgoalTag = subgoalTag,
                    actionType = actionType,
                    anchor = anchor,
                    expectedNextFp = expectedNextFp,
                    status = PathwayStatus.CANDIDATE,
                    cleanStreak = 1,
                    surpriseCount = 0,
                    lastSessionId = sessionId,
                    distinctSessions = listOf(sessionId),
                    totalHits = 0L,
                    updatedAtMs = ts,
                    fromSkeletonFp = fromSkeletonFp,
                    expectedNextSkeletonFp = expectedNextSkeletonFp,
                    appVersionCode = appVersionCode,
                    anchorTokens = anchorTokens,
                    fromSemanticAnchorHash = normalizedAnchorHash,
                    expectedNextSemanticAnchorHash = normalizedNextAnchorHash,
                )
            } else if (versionChanged) {
                // App upgraded: restart probation and re-accumulate evidence under the new version.
                existing.copy(
                    fromSurfaceFp = fromSurfaceFp,
                    anchor = anchor,
                    expectedNextFp = expectedNextFp,
                    status = PathwayStatus.CANDIDATE,
                    cleanStreak = 1,
                    surpriseCount = 0,
                    lastSessionId = sessionId,
                    distinctSessions = listOf(sessionId),
                    updatedAtMs = ts,
                    fromSkeletonFp = fromSkeletonFp.ifBlank { existing.fromSkeletonFp },
                    expectedNextSkeletonFp = expectedNextSkeletonFp,
                    appVersionCode = appVersionCode,
                    anchorTokens = anchorTokens.ifEmpty { existing.anchorTokens },
                    fromSemanticAnchorHash = normalizedAnchorHash.ifBlank { existing.fromSemanticAnchorHash },
                    expectedNextSemanticAnchorHash = normalizedNextAnchorHash.ifBlank { existing.expectedNextSemanticAnchorHash },
                    health = PathwayHealthMetrics(),
                )
            } else if (existing.status == PathwayStatus.DEMOTED) {
                // Re-taught cleanly by L2/L3 after a prior demotion: restart candidate probation.
                existing.copy(
                    fromSurfaceFp = fromSurfaceFp,
                    anchor = anchor,
                    expectedNextFp = expectedNextFp,
                    status = PathwayStatus.CANDIDATE,
                    cleanStreak = 1,
                    surpriseCount = 0,
                    lastSessionId = sessionId,
                    distinctSessions = listOf(sessionId),
                    totalHits = existing.totalHits,
                    updatedAtMs = ts,
                    fromSkeletonFp = fromSkeletonFp.ifBlank { existing.fromSkeletonFp },
                    expectedNextSkeletonFp = expectedNextSkeletonFp,
                    appVersionCode = if (appVersionCode == 0L) existing.appVersionCode else appVersionCode,
                    anchorTokens = anchorTokens.ifEmpty { existing.anchorTokens },
                    fromSemanticAnchorHash = normalizedAnchorHash.ifBlank { existing.fromSemanticAnchorHash },
                    expectedNextSemanticAnchorHash = normalizedNextAnchorHash.ifBlank { existing.expectedNextSemanticAnchorHash },
                    health = PathwayHealthMetrics(),
                )
            } else {
                val alreadyCounted = existing.lastSessionId == sessionId || sessionId in existing.distinctSessions
                val nextSessions = if (alreadyCounted) {
                    existing.distinctSessions
                } else {
                    (existing.distinctSessions + sessionId).takeLast(MAX_TRACKED_SESSIONS)
                }
                val nextStreak = if (alreadyCounted) existing.cleanStreak else existing.cleanStreak + 1
                val nextStatus = if (nextStreak >= PROMOTION_CLEAN_STREAK) PathwayStatus.PROMOTED else existing.status
                existing.copy(
                    fromSurfaceFp = fromSurfaceFp,
                    anchor = anchor,
                    expectedNextFp = expectedNextFp,
                    status = nextStatus,
                    cleanStreak = nextStreak,
                    surpriseCount = 0,
                    lastSessionId = sessionId,
                    distinctSessions = nextSessions,
                    updatedAtMs = ts,
                    fromSkeletonFp = fromSkeletonFp.ifBlank { existing.fromSkeletonFp },
                    expectedNextSkeletonFp = expectedNextSkeletonFp,
                    appVersionCode = if (appVersionCode == 0L) existing.appVersionCode else appVersionCode,
                    anchorTokens = anchorTokens.ifEmpty { existing.anchorTokens },
                    fromSemanticAnchorHash = normalizedAnchorHash.ifBlank { existing.fromSemanticAnchorHash },
                    expectedNextSemanticAnchorHash = normalizedNextAnchorHash.ifBlank { existing.expectedNextSemanticAnchorHash },
                    health = existing.health,
                )
            }

            execute(
                """INSERT INTO $TABLE_PATHWAYS(
                    pathway_id, pkg_name, from_surface_fp, subgoal_tag, action_type,
                    anchor_signature_json, expected_next_fp, status, clean_streak, surprise_count,
                    last_session_id, distinct_sessions_json, total_hits, updated_at_ms,
                    from_skeleton_fp, expected_next_skeleton_fp, app_version_code, anchor_tokens_json,
                    from_semantic_anchor_hash, expected_next_semantic_anchor_hash,
                    health_hit_count, health_success_count, consecutive_failures, last_drift_time_ms
                ) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(pathway_id) DO UPDATE SET
                    pkg_name=excluded.pkg_name,
                    from_surface_fp=excluded.from_surface_fp,
                    subgoal_tag=excluded.subgoal_tag,
                    action_type=excluded.action_type,
                    anchor_signature_json=excluded.anchor_signature_json,
                    expected_next_fp=excluded.expected_next_fp,
                    status=excluded.status,
                    clean_streak=excluded.clean_streak,
                    surprise_count=excluded.surprise_count,
                    last_session_id=excluded.last_session_id,
                    distinct_sessions_json=excluded.distinct_sessions_json,
                    total_hits=excluded.total_hits,
                    updated_at_ms=excluded.updated_at_ms,
                    from_skeleton_fp=excluded.from_skeleton_fp,
                    expected_next_skeleton_fp=excluded.expected_next_skeleton_fp,
                    app_version_code=excluded.app_version_code,
                    anchor_tokens_json=excluded.anchor_tokens_json,
                    from_semantic_anchor_hash=excluded.from_semantic_anchor_hash,
                    expected_next_semantic_anchor_hash=excluded.expected_next_semantic_anchor_hash,
                    health_hit_count=excluded.health_hit_count,
                    health_success_count=excluded.health_success_count,
                    consecutive_failures=excluded.consecutive_failures,
                    last_drift_time_ms=excluded.last_drift_time_ms""".trimIndent(),
                listOf(
                    updated.pathwayId,
                    updated.packageName,
                    updated.fromSurfaceFp,
                    updated.subgoalTag,
                    updated.actionType.name,
                    anchorJson,
                    updated.expectedNextFp,
                    updated.status.name,
                    updated.cleanStreak,
                    updated.surpriseCount,
                    updated.lastSessionId,
                    StrictJsonCodec.encode(mapOf("ids" to updated.distinctSessions)),
                    updated.totalHits,
                    updated.updatedAtMs,
                    updated.fromSkeletonFp,
                    updated.expectedNextSkeletonFp,
                    updated.appVersionCode,
                    StrictJsonCodec.encode(updated.anchorTokens.sorted()),
                    updated.fromSemanticAnchorHash,
                    updated.expectedNextSemanticAnchorHash,
                    updated.health.hitCount,
                    updated.health.successCount,
                    updated.health.consecutiveFailures,
                    updated.health.lastDriftTimeMs,
                ),
            )
            updated
        }
    }

    fun findPromoted(
        packageName: String,
        fromSurfaceFp: String,
        fromSkeletonFp: String = "",
        anchorTokens: Set<String> = emptySet(),
        appVersionCode: Long = 0L,
        fromSemanticAnchorHash: String = "",
    ): List<SemanticPathwayEdge> {
        ensureSchema()
        val queryAnchor = fromSemanticAnchorHash.trim()
        return store.transaction {
            val exactCandidates = query(
                """SELECT * FROM $TABLE_PATHWAYS
                   WHERE pkg_name=? AND from_surface_fp=? AND status=?
                   ORDER BY clean_streak DESC, total_hits DESC, updated_at_ms DESC
                   LIMIT 12""".trimIndent(),
                listOf(packageName, fromSurfaceFp, PathwayStatus.PROMOTED.name),
            ).mapNotNull { it.toEdge() }
                .filter { isVersionCompatible(it.appVersionCode, appVersionCode) }
            val exact = filterBySemanticAnchor(exactCandidates, queryAnchor, "EXACT_FP")
            if (exact.isNotEmpty() || fromSkeletonFp.isBlank()) return@transaction exact
            val skeletonCandidates = query(
                """SELECT * FROM $TABLE_PATHWAYS
                   WHERE pkg_name=? AND from_skeleton_fp=? AND status=?
                   ORDER BY clean_streak DESC, total_hits DESC, updated_at_ms DESC
                   LIMIT 24""".trimIndent(),
                listOf(packageName, fromSkeletonFp, PathwayStatus.PROMOTED.name),
            ).mapNotNull { it.toEdge() }
                .filter { edge ->
                    isVersionCompatible(edge.appVersionCode, appVersionCode) &&
                        anchorsCompatible(edge.anchorTokens, anchorTokens)
                }
            filterBySemanticAnchor(skeletonCandidates, queryAnchor, "SKELETON_FALLBACK").take(12)
        }
    }

    fun findCandidatesAndPromoted(
        packageName: String,
        fromSurfaceFp: String,
        fromSkeletonFp: String = "",
        anchorTokens: Set<String> = emptySet(),
        appVersionCode: Long = 0L,
        fromSemanticAnchorHash: String = "",
    ): List<SemanticPathwayEdge> {
        ensureSchema()
        val queryAnchor = fromSemanticAnchorHash.trim()
        return store.transaction {
            val exactCandidates = query(
                """SELECT * FROM $TABLE_PATHWAYS
                   WHERE pkg_name=? AND from_surface_fp=? AND status IN (?,?)
                   ORDER BY CASE status WHEN 'PROMOTED' THEN 0 ELSE 1 END, clean_streak DESC, updated_at_ms DESC
                   LIMIT 12""".trimIndent(),
                listOf(packageName, fromSurfaceFp, PathwayStatus.PROMOTED.name, PathwayStatus.CANDIDATE.name),
            ).mapNotNull { it.toEdge() }
                .filter { isVersionCompatible(it.appVersionCode, appVersionCode) }
            val exact = filterBySemanticAnchor(exactCandidates, queryAnchor, "EXACT_FP")
            if (exact.isNotEmpty() || fromSkeletonFp.isBlank()) return@transaction exact
            val skeletonCandidates = query(
                """SELECT * FROM $TABLE_PATHWAYS
                   WHERE pkg_name=? AND from_skeleton_fp=? AND status IN (?,?)
                   ORDER BY CASE status WHEN 'PROMOTED' THEN 0 ELSE 1 END, clean_streak DESC, updated_at_ms DESC
                   LIMIT 24""".trimIndent(),
                listOf(
                    packageName, fromSkeletonFp,
                    PathwayStatus.PROMOTED.name, PathwayStatus.CANDIDATE.name,
                ),
            ).mapNotNull { it.toEdge() }
                .filter { edge ->
                    isVersionCompatible(edge.appVersionCode, appVersionCode) &&
                        anchorsCompatible(edge.anchorTokens, anchorTokens)
                }
            filterBySemanticAnchor(skeletonCandidates, queryAnchor, "SKELETON_FALLBACK").take(12)
        }
    }

    /**
     * Semantic fork guard:
     *  - both non-blank and equal   -> accept (strong match)
     *  - both non-blank and unequal -> reject (never hit L1 across semantic forks)
     *  - either blank               -> accept as WEAK_MATCH fallback and record structured telemetry
     */
    private fun filterBySemanticAnchor(
        edges: List<SemanticPathwayEdge>,
        queryAnchor: String,
        matchSource: String,
    ): List<SemanticPathwayEdge> {
        if (edges.isEmpty()) return emptyList()
        val accepted = ArrayList<SemanticPathwayEdge>(edges.size)
        for (edge in edges) {
            if (!semanticAnchorCompatible(edge.fromSemanticAnchorHash, queryAnchor)) continue
            accepted += edge
            if (edge.fromSemanticAnchorHash.isBlank() || queryAnchor.isBlank()) {
                recordWeakMatch(
                    WeakMatchRecord(
                        pathwayId = edge.pathwayId,
                        edgeSemanticAnchorHash = edge.fromSemanticAnchorHash,
                        querySemanticAnchorHash = queryAnchor,
                        matchSource = matchSource,
                    ),
                )
            }
        }
        return accepted
    }

    private fun recordWeakMatch(record: WeakMatchRecord) {
        weakMatchCounter.incrementAndGet()
        synchronized(weakMatchLock) {
            if (recentWeakMatches.size >= MAX_WEAK_MATCH_RECORDS) {
                recentWeakMatches.removeAt(0)
            }
            recentWeakMatches.add(record)
        }
        runCatching { onWeakMatch?.invoke(record) }
    }

    private fun semanticAnchorCompatible(edgeAnchor: String, queryAnchor: String): Boolean {
        if (edgeAnchor.isBlank() || queryAnchor.isBlank()) return true
        return edgeAnchor == queryAnchor
    }

    fun getById(pathwayId: String): SemanticPathwayEdge? {
        ensureSchema()
        return store.transaction {
            query("SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?", listOf(pathwayId))
                .singleOrNull()?.toEdge()
        }
    }

    /**
     * Records a verified L1 fast-pathway hit whose next surface matched `expectedNextFp`.
     * Also folds a health success into [PathwayHealthMetrics] (hit + success, resets failures).
     */
    fun recordActiveHitVerified(pathwayId: String) {
        ensureSchema()
        val ts = nowMs()
        store.transaction {
            val edge = query("SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?", listOf(pathwayId))
                .singleOrNull()?.toEdge()
            if (edge == null) {
                execute(
                    """UPDATE $TABLE_PATHWAYS
                       SET surprise_count=0, total_hits=total_hits+1, updated_at_ms=?
                       WHERE pathway_id=?""",
                    listOf(ts, pathwayId),
                )
                return@transaction
            }
            val health = edge.health.copy(
                hitCount = edge.health.hitCount + 1,
                successCount = edge.health.successCount + 1,
                consecutiveFailures = 0,
            )
            execute(
                """UPDATE $TABLE_PATHWAYS
                   SET surprise_count=0, total_hits=total_hits+1, updated_at_ms=?,
                       health_hit_count=?, health_success_count=?,
                       consecutive_failures=?, last_drift_time_ms=?
                   WHERE pathway_id=?""",
                listOf(
                    ts,
                    health.hitCount,
                    health.successCount,
                    health.consecutiveFailures,
                    health.lastDriftTimeMs,
                    pathwayId,
                ),
            )
        }
    }

    /** Returns the persisted execution health of [pathwayId], or null when the pathway is unknown. */
    fun getHealthMetrics(pathwayId: String): PathwayHealthMetrics? {
        ensureSchema()
        return store.transaction {
            query("SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?", listOf(pathwayId))
                .singleOrNull()?.toEdge()?.health
        }
    }

    /**
     * Records one pathway execution outcome and applies automatic demotion rules:
     *  - consecutiveFailures >= [HEALTH_CONSECUTIVE_FAILURE_DEMOTE] (3), or
     *  - hitCount >= [HEALTH_MIN_HITS_FOR_RATE_DEMOTE] (5) && successRate < [HEALTH_MIN_SUCCESS_RATE] (0.5)
     * => status becomes [PathwayStatus.DEMOTED] and the edge is never returned by [findPromoted] again.
     */
    fun recordExecutionOutcome(
        pathwayId: String,
        succeeded: Boolean,
        drifted: Boolean = false,
    ): SemanticPathwayEdge? {
        ensureSchema()
        val ts = nowMs()
        return store.transaction {
            val edge = query("SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?", listOf(pathwayId))
                .singleOrNull()?.toEdge() ?: return@transaction null
            val previous = edge.health
            val nextHitCount = previous.hitCount + 1
            val nextHealth = if (succeeded) {
                previous.copy(
                    hitCount = nextHitCount,
                    successCount = previous.successCount + 1,
                    consecutiveFailures = 0,
                )
            } else {
                previous.copy(
                    hitCount = nextHitCount,
                    consecutiveFailures = previous.consecutiveFailures + 1,
                    lastDriftTimeMs = if (drifted) ts else previous.lastDriftTimeMs,
                )
            }
            val shouldDemote = edge.status != PathwayStatus.DEMOTED && shouldAutoDemote(nextHealth)
            val nextStatus = if (shouldDemote) PathwayStatus.DEMOTED else edge.status
            val nextStreak = if (shouldDemote) 0 else edge.cleanStreak
            execute(
                """UPDATE $TABLE_PATHWAYS
                   SET health_hit_count=?, health_success_count=?, consecutive_failures=?,
                       last_drift_time_ms=?, status=?, clean_streak=?, updated_at_ms=?
                   WHERE pathway_id=?""",
                listOf(
                    nextHealth.hitCount,
                    nextHealth.successCount,
                    nextHealth.consecutiveFailures,
                    nextHealth.lastDriftTimeMs,
                    nextStatus.name,
                    nextStreak,
                    ts,
                    pathwayId,
                ),
            )
            edge.copy(
                health = nextHealth,
                status = nextStatus,
                cleanStreak = nextStreak,
                updatedAtMs = ts,
            )
        }
    }

    private fun shouldAutoDemote(health: PathwayHealthMetrics): Boolean {
        if (health.consecutiveFailures >= HEALTH_CONSECUTIVE_FAILURE_DEMOTE) return true
        return health.hitCount >= HEALTH_MIN_HITS_FOR_RATE_DEMOTE &&
            health.successRate < HEALTH_MIN_SUCCESS_RATE
    }

    /**
     * Records a surprise interrupt (S1 drift or S2 missing anchor).
     * Circuit-breaks and demotes the edge to [PathwayStatus.DEMOTED] after >= [DEMOTION_SURPRISE_THRESHOLD]
     * consecutive surprises, and keeps [PathwayHealthMetrics] in sync (failure + drift timestamp).
     */
    fun recordSurprise(pathwayId: String): SemanticPathwayEdge? {
        ensureSchema()
        val ts = nowMs()
        return store.transaction {
            val edge = query("SELECT * FROM $TABLE_PATHWAYS WHERE pathway_id=?", listOf(pathwayId))
                .singleOrNull()?.toEdge() ?: return@transaction null
            val nextSurprise = edge.surpriseCount + 1
            val nextHealth = edge.health.copy(
                hitCount = edge.health.hitCount + 1,
                consecutiveFailures = edge.health.consecutiveFailures + 1,
                lastDriftTimeMs = ts,
            )
            val demoted = nextSurprise >= DEMOTION_SURPRISE_THRESHOLD || shouldAutoDemote(nextHealth)
            val nextStatus = if (demoted) PathwayStatus.DEMOTED else edge.status
            val nextStreak = if (demoted) 0 else edge.cleanStreak
            execute(
                """UPDATE $TABLE_PATHWAYS
                   SET surprise_count=?, status=?, clean_streak=?, updated_at_ms=?,
                       health_hit_count=?, health_success_count=?,
                       consecutive_failures=?, last_drift_time_ms=?
                   WHERE pathway_id=?""",
                listOf(
                    nextSurprise,
                    nextStatus.name,
                    nextStreak,
                    ts,
                    nextHealth.hitCount,
                    nextHealth.successCount,
                    nextHealth.consecutiveFailures,
                    nextHealth.lastDriftTimeMs,
                    pathwayId,
                ),
            )
            edge.copy(
                surpriseCount = nextSurprise,
                status = nextStatus,
                cleanStreak = nextStreak,
                updatedAtMs = ts,
                health = nextHealth,
            )
        }
    }

    fun appendTrajectory(sample: PathwayTrajectorySample) {
        ensureSchema()
        store.transaction {
            execute(
                """INSERT INTO $TABLE_TRAJECTORIES(
                    session_id, pkg_name, goal_tag, compact_state_json,
                    decision_kind, action_type, outcome_code, created_at_ms
                ) VALUES(?,?,?,?,?,?,?,?)""",
                listOf(
                    sample.sessionId,
                    sample.packageName,
                    sample.goalTag,
                    sample.compactStateJson,
                    sample.decisionKind,
                    sample.actionType,
                    sample.outcomeCode,
                    sample.createdAtMs,
                ),
            )
            // Keep bounded local training buffer.
            execute(
                """DELETE FROM $TABLE_TRAJECTORIES
                   WHERE id NOT IN (SELECT id FROM $TABLE_TRAJECTORIES ORDER BY id DESC LIMIT ?)""",
                listOf(MAX_STORED_TRAJECTORIES),
            )
            Unit
        }
    }

    /** Exports sanitized fine-tuning trajectories in JSONL format for future on-device 1.7B training. */
    fun exportTrajectoriesJsonl(limit: Int = 500): String {
        ensureSchema()
        val rows = store.transaction {
            query(
                "SELECT * FROM $TABLE_TRAJECTORIES ORDER BY id DESC LIMIT ?",
                listOf(limit.coerceIn(1, MAX_STORED_TRAJECTORIES)),
            )
        }
        return rows.joinToString("\n") { row ->
            StrictJsonCodec.encode(
                mapOf(
                    "session_id" to (row["session_id"]?.toString().orEmpty()),
                    "pkg_name" to (row["pkg_name"]?.toString().orEmpty()),
                    "goal_tag" to (row["goal_tag"]?.toString().orEmpty()),
                    "compact_state" to (row["compact_state_json"]?.toString().orEmpty()),
                    "decision_kind" to (row["decision_kind"]?.toString().orEmpty()),
                    "action_type" to (row["action_type"]?.toString().orEmpty()),
                    "outcome_code" to (row["outcome_code"]?.toString().orEmpty()),
                    "created_at_ms" to ((row["created_at_ms"] as? Number)?.toLong() ?: 0L),
                ),
            )
        }
    }

    fun recordShadowComparison(agreed: Boolean, estimatedSavedTokens: Long = 0L) {
        ensureSchema()
        store.transaction {
            execute(
                """UPDATE $TABLE_STATS
                   SET shadow_candidates = shadow_candidates + 1,
                       shadow_agreements = shadow_agreements + ?,
                       estimated_saved_tokens = estimated_saved_tokens + ?,
                       updated_at_ms = ?
                   WHERE id = 1""",
                listOf(if (agreed) 1 else 0, if (agreed) estimatedSavedTokens.coerceAtLeast(0L) else 0L, nowMs()),
            )
        }
    }

    fun recordTierExecution(tier: String, estimatedSavedTokens: Long = 0L) {
        ensureSchema()
        val column = when (tier) {
            "FAST_PATHWAY" -> "active_l1_hits"
            "CLOUD_FLASH", "LOCAL_EMBEDDED_MODEL" -> "active_l2_hits"
            else -> "l3_escalations"
        }
        store.transaction {
            execute(
                """UPDATE $TABLE_STATS
                   SET $column = $column + 1,
                       estimated_saved_tokens = estimated_saved_tokens + ?,
                       updated_at_ms = ?
                   WHERE id = 1""",
                listOf(estimatedSavedTokens.coerceAtLeast(0L), nowMs()),
            )
        }
    }

    fun recordSurpriseStat(kind: SurpriseKind) {
        ensureSchema()
        val column = when (kind) {
            SurpriseKind.S1_DRIFT -> "surprise_s1"
            SurpriseKind.S2_ANCHOR_MISSING -> "surprise_s2"
            SurpriseKind.S3_SEMANTIC_FORK -> "surprise_s3"
            SurpriseKind.S4_GATE_BOUNDARY -> "surprise_s4"
        }
        store.transaction {
            execute(
                "UPDATE $TABLE_STATS SET $column = $column + 1, updated_at_ms = ? WHERE id = 1",
                listOf(nowMs()),
            )
        }
    }

    fun stats(): FunnelRuntimeStats {
        ensureSchema()
        return store.transaction {
            var promoted = 0
            var candidate = 0
            var demoted = 0
            query("SELECT status, COUNT(*) AS cnt FROM $TABLE_PATHWAYS GROUP BY status").forEach { row ->
                val cnt = (row["cnt"] as? Number)?.toInt() ?: 0
                when (row["status"]?.toString()) {
                    PathwayStatus.PROMOTED.name -> promoted = cnt
                    PathwayStatus.CANDIDATE.name -> candidate = cnt
                    PathwayStatus.DEMOTED.name -> demoted = cnt
                }
            }
            val trajCount = (query("SELECT COUNT(*) AS cnt FROM $TABLE_TRAJECTORIES").singleOrNull()?.get("cnt") as? Number)?.toLong() ?: 0L
            val statRow = query("SELECT * FROM $TABLE_STATS WHERE id = 1").singleOrNull()
            FunnelRuntimeStats(
                promotedEdges = promoted,
                candidateEdges = candidate,
                demotedEdges = demoted,
                trajectoryCount = trajCount,
                shadowCandidates = (statRow?.get("shadow_candidates") as? Number)?.toLong() ?: 0L,
                shadowAgreements = (statRow?.get("shadow_agreements") as? Number)?.toLong() ?: 0L,
                activeL1Hits = (statRow?.get("active_l1_hits") as? Number)?.toLong() ?: 0L,
                activeL2Hits = (statRow?.get("active_l2_hits") as? Number)?.toLong() ?: 0L,
                l3Escalations = (statRow?.get("l3_escalations") as? Number)?.toLong() ?: 0L,
                surpriseS1 = (statRow?.get("surprise_s1") as? Number)?.toLong() ?: 0L,
                surpriseS2 = (statRow?.get("surprise_s2") as? Number)?.toLong() ?: 0L,
                surpriseS3 = (statRow?.get("surprise_s3") as? Number)?.toLong() ?: 0L,
                surpriseS4 = (statRow?.get("surprise_s4") as? Number)?.toLong() ?: 0L,
                estimatedSavedTokens = (statRow?.get("estimated_saved_tokens") as? Number)?.toLong() ?: 0L,
            )
        }
    }

    private fun Map<String, Any?>.toEdge(): SemanticPathwayEdge? {
        val anchorJson = this["anchor_signature_json"]?.toString() ?: return null
        val anchor = PathwayAnchorSignature.fromJson(anchorJson) ?: return null
        val actionType = ActionKind.entries.firstOrNull {
            it.name == this["action_type"]?.toString()
        } ?: return null
        val sessions = parseSessionList(this["distinct_sessions_json"]?.toString().orEmpty())
        return SemanticPathwayEdge(
            pathwayId = this["pathway_id"]?.toString() ?: return null,
            packageName = this["pkg_name"]?.toString() ?: return null,
            fromSurfaceFp = this["from_surface_fp"]?.toString() ?: return null,
            subgoalTag = this["subgoal_tag"]?.toString() ?: return null,
            actionType = actionType,
            anchor = anchor,
            expectedNextFp = this["expected_next_fp"]?.toString().orEmpty(),
            status = PathwayStatus.fromNameOrDefault(this["status"]?.toString()),
            cleanStreak = (this["clean_streak"] as? Number)?.toInt() ?: 0,
            surpriseCount = (this["surprise_count"] as? Number)?.toInt() ?: 0,
            lastSessionId = this["last_session_id"]?.toString().orEmpty(),
            distinctSessions = sessions,
            totalHits = (this["total_hits"] as? Number)?.toLong() ?: 0L,
            updatedAtMs = (this["updated_at_ms"] as? Number)?.toLong() ?: 0L,
            fromSkeletonFp = this["from_skeleton_fp"]?.toString().orEmpty(),
            expectedNextSkeletonFp = this["expected_next_skeleton_fp"]?.toString().orEmpty(),
            appVersionCode = (this["app_version_code"] as? Number)?.toLong() ?: 0L,
            anchorTokens = parseAnchorTokens(this["anchor_tokens_json"]?.toString().orEmpty()),
            fromSemanticAnchorHash = this["from_semantic_anchor_hash"]?.toString().orEmpty(),
            expectedNextSemanticAnchorHash = this["expected_next_semantic_anchor_hash"]?.toString().orEmpty(),
            health = PathwayHealthMetrics(
                hitCount = (this["health_hit_count"] as? Number)?.toInt() ?: 0,
                successCount = (this["health_success_count"] as? Number)?.toInt() ?: 0,
                lastDriftTimeMs = (this["last_drift_time_ms"] as? Number)?.toLong() ?: 0L,
                consecutiveFailures = (this["consecutive_failures"] as? Number)?.toInt() ?: 0,
            ),
        )
    }

    private fun parseAnchorTokens(raw: String): Set<String> = runCatching {
        (jsonCodec.parse(raw) as? List<*>)
            ?.mapNotNull { (it as? String)?.takeIf(String::isNotBlank) }
            ?.toSet()
            .orEmpty()
    }.getOrDefault(emptySet())

    private fun anchorsCompatible(existing: Set<String>, incoming: Set<String>): Boolean {
        if (existing.isEmpty() || incoming.isEmpty()) return true
        return jaccard(existing, incoming) >= ANCHOR_MERGE_JACCARD
    }

    private fun isVersionChanged(existingVersion: Long, incomingVersion: Long): Boolean =
        existingVersion > 0L && incomingVersion > 0L && existingVersion != incomingVersion

    private fun isVersionCompatible(edgeVersion: Long, requestedVersion: Long): Boolean =
        edgeVersion == 0L || requestedVersion == 0L || edgeVersion == requestedVersion

    private fun parseSessionList(raw: String): List<String> = runCatching {
        val parsed = jsonCodec.parseObject(raw)["ids"] as? List<*> ?: return emptyList()
        parsed.mapNotNull { it as? String }.filter { it.isNotBlank() }
    }.getOrDefault(emptyList())

    companion object {
        const val TABLE_PATHWAYS = "v2_semantic_pathways"
        const val TABLE_TRAJECTORIES = "v2_pathway_trajectories"
        const val TABLE_STATS = "v2_pathway_shadow_stats"
        const val PROMOTION_CLEAN_STREAK = 3
        const val DEMOTION_SURPRISE_THRESHOLD = 2
        const val ANCHOR_MERGE_JACCARD = 0.70
        const val HEALTH_CONSECUTIVE_FAILURE_DEMOTE = 3
        const val HEALTH_MIN_HITS_FOR_RATE_DEMOTE = 5
        const val HEALTH_MIN_SUCCESS_RATE = 0.5
        private const val MAX_TRACKED_SESSIONS = 12
        private const val MAX_STORED_TRAJECTORIES = 2_000
        private const val MAX_WEAK_MATCH_RECORDS = 64
        private val jsonCodec = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true, rejectUnescapedControls = true)

        fun computePathwayId(
            packageName: String,
            fromSurfaceFp: String,
            subgoalTag: String,
            actionType: ActionKind,
            fromSemanticAnchorHash: String = "",
        ): String {
            val anchorSuffix = fromSemanticAnchorHash.trim().takeIf { it.isNotEmpty() }?.let { "|$it" }.orEmpty()
            val digest = MessageDigest.getInstance("SHA-256")
                .digest("$packageName|$fromSurfaceFp|$subgoalTag|${actionType.name}$anchorSuffix".toByteArray(Charsets.UTF_8))
            return "pw-" + digest.take(12).joinToString("") { "%02x".format(Locale.ROOT, it) }
        }
    }
}
