package org.mobileagent.v2.app.memory

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import java.util.concurrent.Executor

data class LessonObservation(
    val scope: LessonScope,
    val appPackage: String = "",
    val triggerText: String,
    val pitfallText: String,
    val resolutionText: String,
    val source: LessonSource,
    val confidenceScore: Double = 0.65,
    /** Optional local-only evidence. It is inspected and never persisted. */
    val rawScreenText: String? = null,
    val hostId: String = AgentLessonStore.DEFAULT_HOST_ID,
    val modelId: String = AgentLessonStore.DEFAULT_MODEL_ID,
    val ownership: LessonOwnership = LessonOwnership.GENERAL,
)

sealed class LessonDistillResult {
    data class Accepted(val draft: AgentLessonDraft) : LessonDistillResult()
    data class Rejected(val reason: String) : LessonDistillResult()
}

/** Deterministic, bounded lesson extraction; no model call is required. */
class AgentLessonDistiller(
    private val summaryHook: ((LessonObservation) -> AgentLessonDraft?)? = null,
) {
    fun distill(observation: LessonObservation): LessonDistillResult {
        val all = listOf(observation.triggerText, observation.pitfallText, observation.resolutionText)
        if (all.any { it.isBlank() }) return LessonDistillResult.Rejected("EMPTY")
        if (observation.rawScreenText?.length ?: 0 > MAX_RAW_EVIDENCE_CHARS) {
            return LessonDistillResult.Rejected("RAW_SCREEN_TEXT_TOO_LONG")
        }
        if (all.any { Gate1TaintScanner.containsTaint(it) }) return LessonDistillResult.Rejected("TAINTED")
        if (all.any { SensitiveTextRedactor.redact(it) != it } ||
            SensitiveTextRedactor.redact(observation.rawScreenText.orEmpty()) != observation.rawScreenText.orEmpty()
        ) return LessonDistillResult.Rejected("SENSITIVE")
        if (PERSONAL_OR_TEMPORARY.containsMatchIn(all.joinToString(" "))) {
            return LessonDistillResult.Rejected("PERSONAL_OR_TEMPORARY")
        }
        val hookDraft = summaryHook?.invoke(observation)
        val draft = (hookDraft ?: AgentLessonDraft(
            scope = observation.scope,
            appPackage = compact(observation.appPackage, AgentLessonStore.MAX_PACKAGE_CHARS),
            triggerPattern = compact(observation.triggerText, AgentLessonStore.MAX_TRIGGER_CHARS),
            pitfallSummary = compact(observation.pitfallText, AgentLessonStore.MAX_PITFALL_CHARS),
            resolutionAdvice = compact(observation.resolutionText, AgentLessonStore.MAX_ADVICE_CHARS),
            source = observation.source,
            confidenceScore = observation.confidenceScore,
            hostId = compact(observation.hostId, AgentLessonStore.MAX_DIMENSION_CHARS),
            modelId = compact(observation.modelId, AgentLessonStore.MAX_DIMENSION_CHARS),
            ownership = observation.ownership,
        )).let(::normalizeDraft)
        return if (draft == null) LessonDistillResult.Rejected("INVALID_SUMMARY")
        else LessonDistillResult.Accepted(draft)
    }

    fun distillAndWrite(
        observation: LessonObservation,
        store: AgentLessonStore,
    ): LessonDistillResult = when (val result = distill(observation)) {
        is LessonDistillResult.Accepted -> {
            when (val written = store.write(result.draft)) {
                is LessonWriteResult.Accepted -> result
                is LessonWriteResult.Rejected -> LessonDistillResult.Rejected("STORE_${written.reason.name}")
            }
        }
        is LessonDistillResult.Rejected -> result
    }

    fun distillAndWriteAsync(
        observation: LessonObservation,
        store: AgentLessonStore,
        executor: Executor,
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        onComplete: (LessonDistillResult) -> Unit = {},
    ) {
        if (emergencyStopBus.isKilled()) return
        runCatching {
            executor.execute {
                if (emergencyStopBus.isKilled()) return@execute
                val result = distillAndWrite(observation, store)
                if (!emergencyStopBus.isKilled()) onComplete(result)
            }
        }
    }

    private fun normalizeDraft(draft: AgentLessonDraft): AgentLessonDraft? {
        val fields = listOf(draft.triggerPattern, draft.pitfallSummary, draft.resolutionAdvice)
        if (fields.any { it.isBlank() || Gate1TaintScanner.containsTaint(it) }) return null
        if (fields.any { SensitiveTextRedactor.redact(it) != it }) return null
        if (Gate1TaintScanner.containsTaint(draft.appPackage)) return null
        return draft.copy(
            appPackage = compact(draft.appPackage, AgentLessonStore.MAX_PACKAGE_CHARS),
            triggerPattern = compact(draft.triggerPattern, AgentLessonStore.MAX_TRIGGER_CHARS),
            pitfallSummary = compact(draft.pitfallSummary, AgentLessonStore.MAX_PITFALL_CHARS),
            resolutionAdvice = compact(draft.resolutionAdvice, AgentLessonStore.MAX_ADVICE_CHARS),
        )
    }

    private fun compact(value: String, max: Int): String =
        value.trim().replace(Regex("\\s+"), " ").lineSequence().first().take(max)

    companion object {
        private const val MAX_RAW_EVIDENCE_CHARS = 400
        private val PERSONAL_OR_TEMPORARY = Regex(
            "(?i)(我喜欢|我偏好|称呼我|叫我|人设|语气|我的习惯|个人偏好|今天|刚才|本次|一次性|订单|金额|价格|验证码)",
        )
    }
}
