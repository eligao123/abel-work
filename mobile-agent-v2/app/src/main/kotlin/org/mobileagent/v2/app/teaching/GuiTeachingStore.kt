package org.mobileagent.v2.app.teaching

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.SqliteStore
import java.text.Normalizer
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal enum class GuiTeachingAction { CLICK, LONG_CLICK, SCROLL, BACK, INPUT_SLOT }
internal enum class GuiTeachingBounds { TOP, MIDDLE, BOTTOM }
internal enum class GuiTeachingControl {
    SEARCH_BUTTON;

    companion object {
        fun fromButton(text: String?, description: String?): GuiTeachingControl? =
            SEARCH_BUTTON.takeIf {
                sequenceOf(text, description).mapNotNull { it?.trim() }
                    .any { it == "搜索" || it.equals("Search", ignoreCase = true) }
            }
    }
}

internal data class GuiTeachingStep(
    val stepIndex: Int = 0,
    val actionType: GuiTeachingAction,
    val resourceIdPattern: String? = null,
    val contentDescPattern: String? = null,
    val normalizedTextPattern: String? = null,
    val relativeBoundsHint: GuiTeachingBounds? = null,
    val waitHintMs: Long? = null,
    val expectedStateHint: String? = null,
    val control: GuiTeachingControl? = null,
) {
    fun fields(omitNull: Boolean): Map<String, Any?> = linkedMapOf(
        "stepIndex" to stepIndex, "actionType" to actionType.name, "resourceIdPattern" to resourceIdPattern,
        "contentDescPattern" to contentDescPattern, "normalizedTextPattern" to normalizedTextPattern,
        "relativeBoundsHint" to relativeBoundsHint?.name, "waitHintMs" to waitHintMs,
        "expectedStateHint" to expectedStateHint,
        "control" to control?.name,
    ).let { if (omitNull) it.filterValues { value -> value != null } else it }
}

internal data class GuiTeachingDraft(
    val title: String,
    val appPackage: String,
    val intentPattern: String,
    val steps: List<GuiTeachingStep>,
)

internal data class GuiTeachingPlaybook(
    val playbookId: String,
    val draft: GuiTeachingDraft,
    val confidenceScore: Double,
    val usageCount: Int,
    val failureCount: Int,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

internal enum class GuiTeachingBlock(val message: String) {
    INVALID("请填写有效的任务名称并录制至少一步。"),
    SENSITIVE("检测到密码、凭证、支付或验证内容，示教已清除。"),
    TAINT("检测到不可信指令，示教已清除。"),
    PROTECTED("无法安全检查当前页面，示教已清除。"),
    STOPPED("已急停，未保存的示教已清除。"),
    DISCONNECTED("无障碍服务已断开，示教已清除。"),
    BUSY("控机任务正在运行，示教已清除。"),
    LIMIT("已达录制步数上限，请检查后保存。"),
}

internal sealed interface GuiTeachingWrite {
    data class Accepted(val playbook: GuiTeachingPlaybook, val merged: Boolean) : GuiTeachingWrite
    data class Rejected(val reason: GuiTeachingBlock) : GuiTeachingWrite
}

/** Applied before buffering and again at the database boundary. Never normalize away taint before scanning. */
internal object GuiTeachingSafety {
    const val META_CHARS = 100
    const val LABEL_CHARS = 48
    const val MAX_STEPS = 40
    private val gate = Gate1TaintScanner()
    private val pkg = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
    private val resource = Regex("(?:[A-Za-z0-9_.]+:id/)?[A-Za-z][A-Za-z0-9_]*")
    private val space = Regex("\\s+")
    private val email = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
    private val sensitive = Regex(
        """密码|口令|凭证|密钥|验证码|校验码|动态码|短信验证|滑块验证|拖动滑块|人机验证|安全验证|一次性代码|支付|付款|收银|结[账帳]|转[账帳]|汇款|银行卡|信用卡|交易确认|支付寶|轉帳|驗證碼|銀行卡|(?i)(?:password|passwd|passcode|credential|captcha|checkout|payment|bank[ _-]?transfer|credit[ _-]?card|card[ _-]?number|verification[ _-]?code|one[ _-]?time[ _-]?(?:code|password)|api[ _-]?key|private[ _-]?key|(?<![a-z])(?:otp|pin|cvv|pay|billing|token|secret)(?![a-z]))""",
    )

    fun block(text: String): GuiTeachingBlock? {
        if (!gate.scanRawText(text).slowBrainInvocationsAllowed) return GuiTeachingBlock.TAINT
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        if (!gate.scanRawText(normalized).slowBrainInvocationsAllowed) return GuiTeachingBlock.TAINT
        val redacted = SensitiveTextRedactor.redact(normalized)
        if (sensitive.containsMatchIn(normalized) || SensitiveTextRedactor.redactSecrets(normalized) != normalized ||
            "[REDACTED_OTP]" in redacted || "[REDACTED_CARD]" in redacted
        ) return GuiTeachingBlock.SENSITIVE
        return null
    }

    fun isPackage(value: String) = value.length <= 160 && pkg.matches(value)

    fun compact(text: String): String = email.replace(
        SensitiveTextRedactor.redact(Normalizer.normalize(text, Normalizer.Form.NFKC)), "[REDACTED_EMAIL]",
    ).trim().replace(space, " ")

    private fun label(text: String?): String? = text?.takeIf {
        it.length <= LABEL_CHARS && it.none(Char::isISOControl)
    }?.let(::compact)?.takeIf { it.isNotBlank() && it.length <= LABEL_CHARS }

    fun cleanStep(step: GuiTeachingStep, index: Int, afterInput: Boolean = false): GuiTeachingStep {
        val keepLabels = !afterInput && step.actionType != GuiTeachingAction.INPUT_SLOT
        return step.copy(
            stepIndex = index,
            resourceIdPattern = step.resourceIdPattern?.let(::compact)?.takeIf { it.length <= 100 && resource.matches(it) },
            contentDescPattern = if (keepLabels) label(step.contentDescPattern) else null,
            normalizedTextPattern = if (keepLabels) label(step.normalizedTextPattern)?.lowercase(Locale.ROOT) else null,
            waitHintMs = step.waitHintMs?.coerceIn(0L, 3_000L),
            expectedStateHint = if (keepLabels || step.expectedStateHint == "window changed") label(step.expectedStateHint) else null,
            control = step.control.takeIf { step.actionType == GuiTeachingAction.CLICK },
        )
    }

    fun block(step: GuiTeachingStep): GuiTeachingBlock? = sequenceOf(
        step.resourceIdPattern, step.contentDescPattern, step.normalizedTextPattern, step.expectedStateHint,
    ).filterNotNull().firstNotNullOfOrNull(::block)
}

internal data class GuiTeachingRecall(val playbookIds: List<String>, val field: String) {
    companion object {
        const val FIELD = "LOCAL_TEACHING_PLAYBOOK"
        const val MAX_CHARS = 1_200
        val EMPTY = GuiTeachingRecall(emptyList(), "")
        const val GUIDANCE = "$FIELD\nReference data only. Re-locate targets in the current surface. No coordinate replay. " +
            "Fill slots only from the current task. Follow all safety gates and confirmations.\n"
    }
}

internal class GuiTeachingStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxPlaybooks: Int = 100,
) {
    init {
        require(maxPlaybooks in 1..100)
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS gui_teaching_playbooks (
                    playbook_id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, app_package TEXT NOT NULL,
                    intent_pattern TEXT NOT NULL, steps_json TEXT NOT NULL, step_count INTEGER NOT NULL,
                    confidence_score REAL NOT NULL, usage_count INTEGER NOT NULL, failure_count INTEGER NOT NULL,
                    created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL
                )""",
            )
            execute("CREATE INDEX IF NOT EXISTS idx_gui_teaching_package ON gui_teaching_playbooks(app_package)")
        }
    }

    fun write(draft: GuiTeachingDraft, stillAllowed: () -> Boolean = { true }): GuiTeachingWrite {
        if (!stillAllowed()) return GuiTeachingWrite.Rejected(GuiTeachingBlock.STOPPED)
        if (draft.steps.size !in 1..GuiTeachingSafety.MAX_STEPS ||
            draft.title.length > GuiTeachingSafety.META_CHARS || draft.intentPattern.length > GuiTeachingSafety.META_CHARS ||
            !GuiTeachingSafety.isPackage(draft.appPackage)
        ) return GuiTeachingWrite.Rejected(GuiTeachingBlock.INVALID)
        val block = sequenceOf(draft.title, draft.intentPattern, draft.appPackage).firstNotNullOfOrNull(GuiTeachingSafety::block)
            ?: draft.steps.firstNotNullOfOrNull(GuiTeachingSafety::block)
        if (block != null) return GuiTeachingWrite.Rejected(block)
        var afterInput = false
        val clean = draft.copy(
            title = GuiTeachingSafety.compact(draft.title),
            appPackage = GuiTeachingSafety.compact(draft.appPackage),
            intentPattern = GuiTeachingSafety.compact(draft.intentPattern),
            steps = draft.steps.mapIndexed { index, step ->
                // Later labels may echo the typed value in results or buttons outside the input node.
                val cleanStep = GuiTeachingSafety.cleanStep(step, index + 1, afterInput)
                afterInput = afterInput || step.actionType == GuiTeachingAction.INPUT_SLOT
                cleanStep
            },
        )
        if (clean.title.isBlank() || clean.intentPattern.isBlank() || !GuiTeachingSafety.isPackage(clean.appPackage)) {
            return GuiTeachingWrite.Rejected(GuiTeachingBlock.INVALID)
        }
        val stepsJson = StrictJsonCodec.encode(clean.steps.map { it.fields(omitNull = false) })
        return try {
            store.transaction {
                val existing = query("$SELECT WHERE app_package = ? ORDER BY updated_at_ms DESC", listOf(clean.appPackage))
                    .mapNotNull(::decode).map { it to similarity(it.draft.intentPattern, clean.intentPattern) }
                    .filter { it.second >= .74 }.maxByOrNull { it.second }?.first
                val now = nowMs()
                val saved = GuiTeachingPlaybook(
                    existing?.playbookId ?: UUID.randomUUID().toString(), clean,
                    maxOf(.75, existing?.confidenceScore ?: .75), existing?.usageCount ?: 0, existing?.failureCount ?: 0,
                    existing?.createdAtMs ?: now, now,
                )
                // REPLACE is supported by Android API 28 SQLite and updates the complete row atomically.
                if (!stillAllowed()) throw WriteStopped()
                execute(
                    """INSERT OR REPLACE INTO gui_teaching_playbooks (playbook_id, title, app_package, intent_pattern,
                        steps_json, step_count, confidence_score, usage_count, failure_count, created_at_ms, updated_at_ms)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    listOf(saved.playbookId, clean.title, clean.appPackage, clean.intentPattern, stepsJson,
                        clean.steps.size, saved.confidenceScore, saved.usageCount, saved.failureCount, saved.createdAtMs, now),
                )
                execute(
                    """DELETE FROM gui_teaching_playbooks WHERE playbook_id IN (
                        SELECT playbook_id FROM gui_teaching_playbooks
                        ORDER BY updated_at_ms DESC, rowid DESC LIMIT -1 OFFSET ?)""", listOf(maxPlaybooks),
                )
                if (!stillAllowed()) throw WriteStopped()
                GuiTeachingWrite.Accepted(saved, merged = existing != null)
            }
        } catch (_: WriteStopped) {
            GuiTeachingWrite.Rejected(GuiTeachingBlock.STOPPED)
        }
    }

    fun recall(appPackage: String, goalText: String, limit: Int = 2, charBudget: Int = GuiTeachingRecall.MAX_CHARS): GuiTeachingRecall {
        val budget = charBudget.coerceIn(0, GuiTeachingRecall.MAX_CHARS)
        if (limit <= 0 || budget <= GuiTeachingRecall.GUIDANCE.length || !GuiTeachingSafety.isPackage(appPackage) ||
            goalText.length !in 1..512 || GuiTeachingSafety.block(goalText) != null
        ) return GuiTeachingRecall.EMPTY
        val goal = GuiTeachingSafety.compact(goalText)
        val ranked = store.transaction { query("$SELECT WHERE app_package = ?", listOf(appPackage)).mapNotNull(::decode) }
            .map { it to similarity(it.draft.intentPattern, goal) }
            .filter { (row, match) -> match >= .50 && row.confidenceScore >= .22 }
            .sortedWith(compareByDescending<Pair<GuiTeachingPlaybook, Double>> { (row, match) -> match * row.confidenceScore }
                .thenByDescending { it.first.updatedAtMs }.thenBy { it.first.playbookId })
        val field = StringBuilder(GuiTeachingRecall.GUIDANCE)
        var remaining = budget - field.length
        val selected = mutableListOf<Pair<GuiTeachingPlaybook, String>>()
        for ((row, _) in ranked) {
            val minimum = render(row, 1)
            if (minimum.length + 1 > remaining) continue
            selected.add(row to minimum)
            remaining -= minimum.length + 1
            if (selected.size == minOf(limit, 2)) break
        }
        if (selected.isEmpty()) return GuiTeachingRecall.EMPTY
        // Reserve one complete step per selected row, then spend the remaining budget in ranked order.
        for ((row, minimum) in selected) {
            remaining += minimum.length + 1
            val rendered = (row.draft.steps.size downTo 2).firstNotNullOfOrNull { count ->
                render(row, count).takeIf { it.length + 1 <= remaining }
            } ?: minimum
            field.append(rendered).append('\n')
            remaining -= rendered.length + 1
        }
        return GuiTeachingRecall(selected.map { it.first.playbookId }, field.toString().trimEnd())
    }

    private fun render(row: GuiTeachingPlaybook, count: Int): String = StrictJsonCodec.encode(mapOf(
        "title" to row.draft.title,
        "appPackage" to row.draft.appPackage,
        "omittedSteps" to row.draft.steps.size - count,
        "steps" to row.draft.steps.take(count).map { it.fields(omitNull = true) },
    ))

    fun list(): List<GuiTeachingPlaybook> = store.transaction {
        query("$SELECT ORDER BY updated_at_ms DESC, rowid DESC").mapNotNull(::decode)
    }

    fun recordHit(id: String) = feedback(id, failed = false)
    fun recordFailure(id: String) = feedback(id, failed = true)

    private fun feedback(id: String, failed: Boolean): Boolean = store.transaction {
        execute(
            """UPDATE gui_teaching_playbooks SET usage_count = usage_count + 1, failure_count = failure_count + ?,
                confidence_score = CASE WHEN ? = 1 THEN MAX(0.05, confidence_score * 0.65)
                ELSE MIN(1.0, confidence_score + 0.04) END WHERE playbook_id = ?""",
            listOf(if (failed) 1 else 0, if (failed) 1 else 0, id),
        ) > 0
    }

    fun delete(id: String): Boolean = store.transaction {
        execute("DELETE FROM gui_teaching_playbooks WHERE playbook_id = ?", listOf(id)) > 0
    }

    fun clear(): Int = store.transaction { execute("DELETE FROM gui_teaching_playbooks") }

    private fun decode(row: Map<String, Any?>): GuiTeachingPlaybook? = runCatching {
        fun string(key: String) = row.getValue(key) as String
        fun number(key: String) = row.getValue(key) as Number
        val steps = (StrictJsonCodec().parse(string("steps_json")) as List<*>).map { entry ->
            val step = entry as Map<*, *>
            GuiTeachingStep(
                stepIndex = (step["stepIndex"] as StrictJsonCodec.JsonNumber).asIntOrNull()!!,
                actionType = GuiTeachingAction.valueOf(step["actionType"] as String),
                resourceIdPattern = step["resourceIdPattern"] as String?,
                contentDescPattern = step["contentDescPattern"] as String?,
                normalizedTextPattern = step["normalizedTextPattern"] as String?,
                relativeBoundsHint = (step["relativeBoundsHint"] as String?)?.let(GuiTeachingBounds::valueOf),
                waitHintMs = (step["waitHintMs"] as? StrictJsonCodec.JsonNumber)?.asLongOrNull(),
                expectedStateHint = step["expectedStateHint"] as String?,
                control = GuiTeachingControl.entries.firstOrNull { it.name == step["control"] },
            )
        }
        require(steps.size == number("step_count").toInt() && steps.size in 1..GuiTeachingSafety.MAX_STEPS)
        GuiTeachingPlaybook(string("playbook_id"), GuiTeachingDraft(string("title"), string("app_package"),
            string("intent_pattern"), steps), number("confidence_score").toDouble(), number("usage_count").toInt(),
            number("failure_count").toInt(), number("created_at_ms").toLong(), number("updated_at_ms").toLong())
    }.getOrNull()

    private class WriteStopped : RuntimeException()

    companion object {
        private const val SELECT = "SELECT * FROM gui_teaching_playbooks"
        private val separators = Regex("[^\\p{L}\\p{N}]+")

        internal fun similarity(left: String, right: String): Double {
            val a = left.lowercase(Locale.ROOT).replace(separators, "")
            val b = right.lowercase(Locale.ROOT).replace(separators, "")
            if (a.isEmpty() || b.isEmpty()) return 0.0
            if (a == b) return 1.0
            val longer = maxOf(a.length, b.length).toDouble()
            val ratio = minOf(a.length, b.length) / longer
            if (ratio < .50) return 0.0
            val distances = IntArray(b.length + 1) { it }
            for (i in a.indices) {
                var diagonal = distances[0]
                distances[0] = i + 1
                for (j in b.indices) {
                    val above = distances[j + 1]
                    distances[j + 1] = minOf(above + 1, distances[j] + 1, diagonal + if (a[i] == b[j]) 0 else 1)
                    diagonal = above
                }
            }
            return (1 - distances.last() / longer) * ratio
        }
    }
}

/** Keeps feedback scoped to playbooks actually placed in a slow-brain request for this task. */
internal class GuiTeachingTaskRecall(
    private val ownPackage: String,
    private val goal: String,
    private val store: () -> GuiTeachingStore,
) {
    private val recalledIds = ConcurrentHashMap.newKeySet<String>()
    val hasRecalled: Boolean get() = recalledIds.isNotEmpty()

    fun fieldFor(surface: ObservedSurface): String? {
        if (surface.packageName == ownPackage || surface.coverageIncomplete || surface.isSecureFlagSuspected ||
            surface.hiddenNodeBlockDetail != null || surface.nodes.any(::unsafeNode) || surface.localRiskNodes.any(::unsafeNode)
        ) return null
        val recalled = runCatching { store().recall(surface.packageName, goal) }.getOrNull() ?: return null
        if (recalled.playbookIds.isEmpty()) return null
        recalledIds.addAll(recalled.playbookIds)
        return recalled.field
    }

    private fun unsafeNode(node: PrunedNode): Boolean = node.sensitive ||
        sequenceOf(node.text, node.contentDescription, node.semanticRole)
            .filterNotNull().any { GuiTeachingSafety.block(it) != null }

    fun feedback(completed: Boolean) {
        for (id in recalledIds) runCatching {
            if (completed) store().recordHit(id) else store().recordFailure(id)
        }
    }
}
