package org.mobileagent.v2.app.memory

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import kotlin.math.ln

/** The three execution surfaces which may consume an autonomous lesson. */
enum class LessonScope { GUI, WORKSTATION, CHAT }

enum class LessonSource { AUTO_RECOVERY, USER_CORRECTION, TASK_SUCCESS, MANUAL }

/** Ownership dimension for lesson recall: general, host environment, or host×model adaptation. */
enum class LessonOwnership(val wire: String) {
    GENERAL("general"),
    HOST_ENV("host_env"),
    MODEL_ADAPT("model_adapt");

    companion object {
        fun fromWire(raw: String?): LessonOwnership =
            entries.firstOrNull { it.wire == raw } ?: GENERAL
    }
}

data class AgentLessonDraft(
    val scope: LessonScope,
    val appPackage: String = "",
    val triggerPattern: String,
    val pitfallSummary: String,
    val resolutionAdvice: String,
    val source: LessonSource,
    val confidenceScore: Double = 0.65,
    val hostId: String = AgentLessonStore.DEFAULT_HOST_ID,
    val modelId: String = AgentLessonStore.DEFAULT_MODEL_ID,
    val ownership: LessonOwnership = LessonOwnership.GENERAL,
)

data class AgentLesson(
    val lessonId: String,
    val scope: LessonScope,
    val appPackage: String,
    val triggerPattern: String,
    val pitfallSummary: String,
    val resolutionAdvice: String,
    val source: LessonSource,
    val confidenceScore: Double,
    val hitCount: Int,
    val failureCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val hostId: String = AgentLessonStore.DEFAULT_HOST_ID,
    val modelId: String = AgentLessonStore.DEFAULT_MODEL_ID,
    val ownership: LessonOwnership = LessonOwnership.GENERAL,
)

enum class LessonWriteRejection {
    INVALID,
    SENSITIVE_CONTENT,
    TAINTED_CONTENT,
}

sealed class LessonWriteResult {
    data class Accepted(val lesson: AgentLesson, val merged: Boolean) : LessonWriteResult()
    data class Rejected(val reason: LessonWriteRejection) : LessonWriteResult()

    val accepted: Boolean get() = this is Accepted
}

/**
 * Durable, bounded lesson memory. This store deliberately stays separate from SOUL.md: lessons
 * describe recoverable execution pitfalls, never identity or personal preferences.
 */
class AgentLessonStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxLessons: Int = DEFAULT_MAX_LESSONS,
) {
    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS agent_lessons (
                    lesson_id TEXT PRIMARY KEY NOT NULL,
                    scope TEXT NOT NULL,
                    app_package TEXT NOT NULL,
                    trigger_pattern TEXT NOT NULL,
                    pitfall_summary TEXT NOT NULL,
                    resolution_advice TEXT NOT NULL,
                    source TEXT NOT NULL,
                    confidence_score REAL NOT NULL,
                    hit_count INTEGER NOT NULL DEFAULT 0,
                    failure_count INTEGER NOT NULL DEFAULT 0,
                    created_at_ms INTEGER NOT NULL,
                    updated_at_ms INTEGER NOT NULL,
                    host_id TEXT NOT NULL DEFAULT 'default',
                    model_id TEXT NOT NULL DEFAULT 'default',
                    lesson_scope TEXT NOT NULL DEFAULT 'general'
                )""",
            )
            migrateLegacyColumns()
            execute("CREATE INDEX IF NOT EXISTS idx_agent_lessons_scope_app ON agent_lessons(scope, app_package)")
            execute("CREATE INDEX IF NOT EXISTS idx_agent_lessons_updated ON agent_lessons(updated_at_ms)")
            execute(
                "CREATE INDEX IF NOT EXISTS idx_agent_lessons_dimensions " +
                    "ON agent_lessons(scope, host_id, model_id, lesson_scope)",
            )
        }
    }

    private fun SqliteTransaction.migrateLegacyColumns() {
        val columns = query("PRAGMA table_info(agent_lessons)").mapNotNull { row ->
            val name = row["name"] ?: row["NAME"]
                ?: row.entries.firstOrNull { it.key.equals("name", ignoreCase = true) }?.value
            name?.toString()
        }.toSet()
        if ("host_id" !in columns) {
            execute("ALTER TABLE agent_lessons ADD COLUMN host_id TEXT NOT NULL DEFAULT 'default'")
        }
        if ("model_id" !in columns) {
            execute("ALTER TABLE agent_lessons ADD COLUMN model_id TEXT NOT NULL DEFAULT 'default'")
        }
        if ("lesson_scope" !in columns) {
            execute("ALTER TABLE agent_lessons ADD COLUMN lesson_scope TEXT NOT NULL DEFAULT 'general'")
        }
        execute("UPDATE agent_lessons SET host_id = 'default' WHERE host_id IS NULL OR TRIM(host_id) = ''")
        execute("UPDATE agent_lessons SET model_id = 'default' WHERE model_id IS NULL OR TRIM(model_id) = ''")
        execute(
            "UPDATE agent_lessons SET lesson_scope = 'general' " +
                "WHERE lesson_scope IS NULL OR TRIM(lesson_scope) = ''",
        )
    }

    fun write(draft: AgentLessonDraft): LessonWriteResult {
        val clean = sanitize(draft) ?: return rejection(draft)
        val timestamp = nowMs()
        return store.transaction {
            val existing = query(
                """SELECT * FROM agent_lessons
                   WHERE scope = ? AND app_package = ? AND host_id = ? AND model_id = ? AND lesson_scope = ?
                   ORDER BY updated_at_ms DESC""",
                listOf(
                    clean.scope.name, clean.appPackage, clean.hostId, clean.modelId, clean.ownership.wire,
                ),
            ).map(::rowToLesson).firstOrNull { triggerSimilarity(it.triggerPattern, clean.triggerPattern) >= DEDUP_SIMILARITY }
            if (existing != null) {
                val merged = existing.copy(
                    triggerPattern = mergeText(existing.triggerPattern, clean.triggerPattern, MAX_TRIGGER_CHARS),
                    pitfallSummary = mergeText(existing.pitfallSummary, clean.pitfallSummary, MAX_PITFALL_CHARS),
                    resolutionAdvice = mergeText(existing.resolutionAdvice, clean.resolutionAdvice, MAX_ADVICE_CHARS),
                    source = clean.source,
                    confidenceScore = ((existing.confidenceScore * 0.65) + (clean.confidenceScore * 0.35))
                        .coerceIn(0.05, 1.0),
                    updatedAtMs = timestamp,
                )
                execute(
                    """UPDATE agent_lessons SET trigger_pattern = ?, pitfall_summary = ?,
                       resolution_advice = ?, source = ?, confidence_score = ?, updated_at_ms = ?
                       WHERE lesson_id = ?""",
                    listOf(
                        merged.triggerPattern, merged.pitfallSummary, merged.resolutionAdvice,
                        merged.source.name, merged.confidenceScore, merged.updatedAtMs, merged.lessonId,
                    ),
                )
                trimToLimit()
                LessonWriteResult.Accepted(merged, merged = true)
            } else {
                val lesson = AgentLesson(
                    lessonId = UUID.randomUUID().toString(),
                    scope = clean.scope,
                    appPackage = clean.appPackage,
                    triggerPattern = clean.triggerPattern,
                    pitfallSummary = clean.pitfallSummary,
                    resolutionAdvice = clean.resolutionAdvice,
                    source = clean.source,
                    confidenceScore = clean.confidenceScore.coerceIn(0.05, 1.0),
                    hitCount = 0,
                    failureCount = 0,
                    createdAtMs = timestamp,
                    updatedAtMs = timestamp,
                    hostId = clean.hostId,
                    modelId = clean.modelId,
                    ownership = clean.ownership,
                )
                execute(
                    """INSERT INTO agent_lessons(
                       lesson_id, scope, app_package, trigger_pattern, pitfall_summary,
                       resolution_advice, source, confidence_score, hit_count, failure_count,
                       created_at_ms, updated_at_ms, host_id, model_id, lesson_scope)
                       VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    listOf(
                        lesson.lessonId, lesson.scope.name, lesson.appPackage, lesson.triggerPattern,
                        lesson.pitfallSummary, lesson.resolutionAdvice, lesson.source.name,
                        lesson.confidenceScore, lesson.hitCount, lesson.failureCount,
                        lesson.createdAtMs, lesson.updatedAtMs, lesson.hostId, lesson.modelId,
                        lesson.ownership.wire,
                    ),
                )
                trimToLimit()
                LessonWriteResult.Accepted(lesson, merged = false)
            }
        }
    }

    fun upsert(draft: AgentLessonDraft): LessonWriteResult = write(draft)

    fun list(
        scope: LessonScope? = null,
        appPackage: String? = null,
        hostId: String? = null,
        modelId: String? = null,
    ): List<AgentLesson> = store.transaction {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        scope?.let { clauses += "scope = ?"; args += it.name }
        appPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { clauses += "app_package = ?"; args += it }
        appendDimensionFilter(clauses, args, hostId, modelId)
        val where = if (clauses.isEmpty()) "" else " WHERE ${clauses.joinToString(" AND ")}"
        query("SELECT * FROM agent_lessons$where ORDER BY updated_at_ms DESC", args).map(::rowToLesson)
    }

    /**
     * Applies the (host_id × model_id) visibility rules:
     * - general lessons (default/default + general) are always visible;
     * - host environment lessons follow the current host regardless of model;
     * - model adaptation lessons require both the current host and current model;
     * - hostId-only queries expose only general and host environment lessons.
     * A null or blank hostId preserves the legacy unfiltered recall contract for existing callers.
     */
    private fun appendDimensionFilter(
        clauses: MutableList<String>,
        args: MutableList<Any?>,
        hostId: String?,
        modelId: String?,
    ) {
        val rawHost = hostId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val scopedHost = sanitizeDimensionOrNull(rawHost) ?: DEFAULT_HOST_ID
        val scopedModel = modelId?.trim()?.takeIf { it.isNotEmpty() }?.let(::sanitizeDimensionOrNull)
        val visibility = mutableListOf<String>()
        visibility += "(host_id = ? AND model_id = ? AND lesson_scope = ?)"
        args += DEFAULT_HOST_ID
        args += DEFAULT_MODEL_ID
        args += LessonOwnership.GENERAL.wire
        visibility += "(host_id = ? AND lesson_scope = ?)"
        args += scopedHost
        args += LessonOwnership.HOST_ENV.wire
        if (scopedModel != null) {
            visibility += "(host_id = ? AND model_id = ? AND lesson_scope = ?)"
            args += scopedHost
            args += scopedModel
            args += LessonOwnership.MODEL_ADAPT.wire
        }
        clauses += "(${visibility.joinToString(" OR ")})"
    }

    /** Returns ranked lessons; the returned entries together render within [charBudget]. */
    fun recall(
        scope: LessonScope,
        appPackage: String? = null,
        queryText: String = "",
        limit: Int = DEFAULT_RECALL_LIMIT,
        charBudget: Int = DEFAULT_RECALL_CHAR_BUDGET,
        hostId: String? = null,
        modelId: String? = null,
    ): List<AgentLesson> {
        if (limit <= 0 || charBudget <= 0) return emptyList()
        val safeQuery = safeQuery(queryText)
        val candidates = list(scope, appPackage, hostId, modelId)
            .map { lesson -> lesson to triggerSimilarity(lesson.triggerPattern, safeQuery) }
            .filter { (lesson, similarity) -> safeQuery.isBlank() || similarity > 0.0 || lesson.hitCount > 0 }
            .sortedWith(
                compareByDescending<Pair<AgentLesson, Double>> { (_, similarity) -> similarity }
                    .thenByDescending { (lesson, _) -> lesson.confidenceScore * (1.0 + ln((lesson.hitCount + 1).toDouble())) / (1.0 + lesson.failureCount) }
                    .thenByDescending { (lesson, _) -> lesson.updatedAtMs },
            )
        val result = ArrayList<AgentLesson>(limit)
        var used = 0
        for ((lesson, _) in candidates.take(limit)) {
            val cost = rendered(lesson).length + if (result.isEmpty()) 0 else 1
            if (used + cost > charBudget) break
            result += lesson
            used += cost
        }
        return result
    }

    fun recallContext(
        scope: LessonScope,
        appPackage: String? = null,
        queryText: String = "",
        limit: Int = DEFAULT_RECALL_LIMIT,
        charBudget: Int = DEFAULT_RECALL_CHAR_BUDGET,
        hostId: String? = null,
        modelId: String? = null,
    ): String = recall(scope, appPackage, queryText, limit, charBudget, hostId, modelId)
        .joinToString("\n") { rendered(it) }
        .take(charBudget.coerceAtLeast(0))

    fun recordHit(lessonId: String): Boolean = feedback(lessonId, successful = true)

    fun recordFailure(lessonId: String): Boolean = feedback(lessonId, successful = false)

    fun feedback(lessonId: String, successful: Boolean): Boolean = store.transaction {
        val changed = execute(
            if (successful) {
                """UPDATE agent_lessons SET hit_count = hit_count + 1,
                   confidence_score = MIN(1.0, confidence_score + 0.04), updated_at_ms = ? WHERE lesson_id = ?"""
            } else {
                """UPDATE agent_lessons SET failure_count = failure_count + 1,
                   confidence_score = MAX(0.05, confidence_score * 0.70), updated_at_ms = ? WHERE lesson_id = ?"""
            },
            listOf(nowMs(), lessonId),
        )
        changed > 0
    }

    fun delete(lessonId: String): Boolean = store.transaction {
        execute("DELETE FROM agent_lessons WHERE lesson_id = ?", listOf(lessonId)) > 0
    }

    fun clear(scope: LessonScope? = null, appPackage: String? = null): Int = store.transaction {
        val clauses = mutableListOf<String>()
        val args = mutableListOf<Any?>()
        scope?.let { clauses += "scope = ?"; args += it.name }
        appPackage?.trim()?.takeIf { it.isNotEmpty() }?.let { clauses += "app_package = ?"; args += it }
        val where = if (clauses.isEmpty()) "" else " WHERE ${clauses.joinToString(" AND ")}"
        execute("DELETE FROM agent_lessons$where", args)
    }

    fun rendered(lesson: AgentLesson): String {
        val dateTag = PromptTimelineFormatter.formatDateTag(lesson.updatedAtMs)
        val prefix = if (dateTag.isNotEmpty()) "- [$dateTag] " else "- "
        return "$prefix${lesson.pitfallSummary.take(MAX_PITFALL_CHARS)} → ${lesson.resolutionAdvice.take(MAX_ADVICE_CHARS)}"
    }

    private fun rejection(draft: AgentLessonDraft): LessonWriteResult {
        val raw = listOf(draft.appPackage, draft.triggerPattern, draft.pitfallSummary, draft.resolutionAdvice)
            .joinToString("\n")
        return LessonWriteResult.Rejected(
            when {
                Gate1TaintScanner.containsTaint(raw) -> LessonWriteRejection.TAINTED_CONTENT
                containsSensitivePayload(raw) -> LessonWriteRejection.SENSITIVE_CONTENT
                else -> LessonWriteRejection.INVALID
            },
        )
    }

    private fun sanitize(draft: AgentLessonDraft): AgentLessonDraft? {
        if (draft.triggerPattern.isBlank() || draft.pitfallSummary.isBlank() || draft.resolutionAdvice.isBlank()) return null
        val clean = draft.copy(
            appPackage = redact(draft.appPackage, MAX_PACKAGE_CHARS),
            triggerPattern = redact(draft.triggerPattern, MAX_TRIGGER_CHARS),
            pitfallSummary = redact(draft.pitfallSummary, MAX_PITFALL_CHARS),
            resolutionAdvice = redact(draft.resolutionAdvice, MAX_ADVICE_CHARS),
            hostId = normalizeDimension(draft.hostId, DEFAULT_HOST_ID),
            modelId = normalizeDimension(draft.modelId, DEFAULT_MODEL_ID),
        )
        val raw = listOf(draft.appPackage, draft.triggerPattern, draft.pitfallSummary, draft.resolutionAdvice).joinToString("\n")
        if (Gate1TaintScanner.containsTaint(raw)) return null
        if (containsSensitivePayload(raw)) return null
        if (listOf(clean.appPackage, clean.triggerPattern, clean.pitfallSummary, clean.resolutionAdvice)
                .any(Gate1TaintScanner::containsTaint)
        ) return null
        if (clean.appPackage.length > MAX_PACKAGE_CHARS || clean.triggerPattern.length > MAX_TRIGGER_CHARS) return null
        return clean
    }

    private fun redact(value: String, max: Int): String =
        SensitiveTextRedactor.redact(value.trim()).replace(Regex("\\s+"), " ").trim().take(max)

    private fun normalizeDimension(raw: String, fallback: String): String =
        sanitizeDimensionOrNull(raw) ?: fallback

    private fun sanitizeDimensionOrNull(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isISOControl() }) return null
        val collapsed = trimmed.replace(Regex("\\s+"), "-")
        if (Gate1TaintScanner.containsTaint(trimmed) || Gate1TaintScanner.containsTaint(collapsed)) return null
        if (PAYMENT_OR_OTP.containsMatchIn(trimmed) || PAYMENT_OR_OTP.containsMatchIn(collapsed)) return null
        if (DIMENSION_CREDENTIAL.containsMatchIn(trimmed) || DIMENSION_CREDENTIAL.containsMatchIn(collapsed)) {
            return null
        }
        if (!DIMENSION_CHARSET.matches(collapsed)) return null
        val cleaned = collapsed.take(MAX_DIMENSION_CHARS)
        if (cleaned.isEmpty()) return null
        return cleaned
    }

    private fun containsSensitivePayload(value: String): Boolean {
        val redacted = SensitiveTextRedactor.redact(value)
        if (redacted != value) return true
        return PAYMENT_OR_OTP.containsMatchIn(value)
    }

    private fun SqliteTransaction.trimToLimit() {
        if (maxLessons <= 0) {
            execute("DELETE FROM agent_lessons", emptyList())
            return
        }
        execute(
            """DELETE FROM agent_lessons WHERE lesson_id NOT IN (
               SELECT lesson_id FROM agent_lessons ORDER BY updated_at_ms DESC LIMIT ?)""",
            listOf(maxLessons),
        )
    }

    private fun rowToLesson(row: Map<String, Any?>): AgentLesson = AgentLesson(
        lessonId = row.string("lesson_id"),
        scope = runCatching { LessonScope.valueOf(row.string("scope")) }.getOrDefault(LessonScope.CHAT),
        appPackage = row.string("app_package"),
        triggerPattern = row.string("trigger_pattern"),
        pitfallSummary = row.string("pitfall_summary"),
        resolutionAdvice = row.string("resolution_advice"),
        source = runCatching { LessonSource.valueOf(row.string("source")) }.getOrDefault(LessonSource.MANUAL),
        confidenceScore = row.number("confidence_score").toDouble(),
        hitCount = row.number("hit_count").toInt(),
        failureCount = row.number("failure_count").toInt(),
        createdAtMs = row.number("created_at_ms").toLong(),
        updatedAtMs = row.number("updated_at_ms").toLong(),
        hostId = row.string("host_id").ifBlank { DEFAULT_HOST_ID },
        modelId = row.string("model_id").ifBlank { DEFAULT_MODEL_ID },
        ownership = LessonOwnership.fromWire(row.string("lesson_scope")),
    )

    private fun safeQuery(value: String): String =
        if (Gate1TaintScanner.containsTaint(value)) "" else
            SensitiveTextRedactor.redact(value).replace(Regex("\\s+"), " ").trim().take(MAX_TRIGGER_CHARS)

    private fun triggerSimilarity(left: String, right: String): Double {
        if (left.isBlank() || right.isBlank()) return 0.0
        val a = canonical(left)
        val b = canonical(right)
        if (a.isEmpty() || b.isEmpty()) return 0.0
        if (a == b) return 1.0
        if (a.contains(b) || b.contains(a)) {
            return minOf(a.length, b.length).toDouble() / maxOf(a.length, b.length).toDouble()
        }
        val leftTokens = tokens(a)
        val rightTokens = tokens(b)
        if (leftTokens.isEmpty() || rightTokens.isEmpty()) return 0.0
        val intersection = leftTokens.intersect(rightTokens).size.toDouble()
        return intersection / (leftTokens.size + rightTokens.size - intersection)
    }

    private fun canonical(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT).replace(Regex("[^\\p{L}\\p{N}]+"), "").trim()

    private fun tokens(value: String): Set<String> =
        Regex("[a-z0-9]+|[\\p{IsHan}]").findAll(value.lowercase(Locale.ROOT)).map { it.value }.toSet()

    private fun mergeText(old: String, next: String, max: Int): String =
        if (old == next || old.contains(next)) old.take(max) else "$old；$next".take(max)

    private fun Map<String, Any?>.string(key: String): String = this[key]?.toString().orEmpty()
    private fun Map<String, Any?>.number(key: String): Number = this[key] as? Number ?: 0

    companion object {
        const val DEFAULT_HOST_ID = "default"
        const val DEFAULT_MODEL_ID = "default"
        const val DEFAULT_MAX_LESSONS = 200
        const val DEFAULT_RECALL_LIMIT = 4
        const val DEFAULT_RECALL_CHAR_BUDGET = 1_200
        const val MAX_DIMENSION_CHARS = 128
        const val MAX_PACKAGE_CHARS = 160
        const val MAX_TRIGGER_CHARS = 180
        const val MAX_PITFALL_CHARS = 220
        const val MAX_ADVICE_CHARS = 280
        private const val DEDUP_SIMILARITY = 0.72
        private val PAYMENT_OR_OTP = Regex(
            "(?i)(支付|付款|转账|下单|订单|金额|验证码|一次性密码|otp|verification\\s*code|cvv|银行卡|信用卡|password|passcode|authorization|access[_ -]?token)",
        )
        private val DIMENSION_CHARSET = Regex("^[A-Za-z0-9._:@/+-]+$")
        private val DIMENSION_CREDENTIAL = Regex(
            "(?i)(?:sk-[A-Za-z0-9_-]{8,}|bearer|api[_-]?key|secret\\s*[=:]|token\\s*[=:]|password\\s*[=:])",
        )
    }
}
