package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.memory.AgentLessonDistiller
import org.mobileagent.v2.app.memory.AgentLessonStore
import org.mobileagent.v2.app.memory.LessonDistillResult
import org.mobileagent.v2.app.memory.LessonObservation
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.runtime.DeviceTier

/** Bounded, deterministic idle-time reflection over finalized correction trajectories. */
class TrajectorySleepReflector(
    private val trajectoryStore: SqliteTrajectoryStore,
    private val lessonStore: AgentLessonStore,
    private val lessonDistiller: AgentLessonDistiller = AgentLessonDistiller(),
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val deviceTierProvider: () -> DeviceTier = { DeviceTier.HIGH },
) {
    fun reflectOnce(nowMs: Long): SleepReflectionResult {
        if (emergencyStopBus.isKilled()) {
            return SleepReflectionResult("emergency_stopped", 0, 0, 0, currentCursor())
        }
        val tier = runCatching { deviceTierProvider() }.getOrDefault(DeviceTier.HIGH)
        val cooldownMs = if (tier == DeviceTier.LOW) LOW_TIER_COOLDOWN_MS else NORMAL_COOLDOWN_MS
        val lastRun = trajectoryStore.getMeta(KEY_LAST_RUN)?.toLongOrNull()
        if (lastRun != null && nowMs >= lastRun && nowMs - lastRun < cooldownMs) {
            return SleepReflectionResult("cooldown", 0, 0, 0, currentCursor())
        }
        val cursor = currentCursor()
        val candidates = runCatching { trajectoryStore.queryReflectionCandidates(cursor, MAX_BATCH) }
            .getOrDefault(emptyList())
        var written = 0
        var rejected = 0
        candidates.forEach { candidate ->
            val observation = observationFor(candidate)
            when (lessonDistiller.distillAndWrite(observation, lessonStore)) {
                is LessonDistillResult.Accepted -> written++
                is LessonDistillResult.Rejected -> rejected++
            }
        }
        if (candidates.isNotEmpty()) {
            trajectoryStore.putMeta(KEY_LAST_CURSOR, candidates.maxOf { it.createdAtMs }.toString())
        }
        trajectoryStore.putMeta(KEY_LAST_RUN, nowMs.toString())
        return SleepReflectionResult("ok", candidates.size, written, rejected, currentCursor())
    }

    private fun currentCursor(): Long =
        trajectoryStore.getMeta(KEY_LAST_CURSOR)?.toLongOrNull() ?: 0L

    private fun observationFor(candidate: ReflectionTrajectoryTurn): LessonObservation {
        val trigger = compact(candidate.userInput).ifBlank { "用户纠偏轨迹" }
        val pitfall = compact(candidate.assistantReply).ifBlank { "原回复未满足用户纠正要求" }
        val resolution = resolutionFor(candidate.feedbackTypes)
        val scope = when (candidate.channel) {
            TrajectoryChannel.EDGE_SCREEN -> LessonScope.GUI
            TrajectoryChannel.TEXT, TrajectoryChannel.VOICE -> LessonScope.CHAT
        }
        return LessonObservation(
            scope = scope,
            appPackage = "",
            triggerText = trigger,
            pitfallText = pitfall,
            resolutionText = resolution,
            source = LessonSource.USER_CORRECTION,
            confidenceScore = REFLECTION_CONFIDENCE,
        )
    }

    private fun resolutionFor(types: Set<TrajectoryFeedbackType>): String = buildList {
        if (TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE in types) {
            add("尊重用户手动选择的专精路径，不再自动覆盖")
        }
        if (TrajectoryFeedbackType.EXPLICIT_CORRECTION in types) {
            add("按用户明确纠正修订回复后继续执行")
        }
        if (TrajectoryFeedbackType.REPHRASE_RETRY in types) {
            add("换用更清晰的表达重述并先确认用户意图")
        }
    }.joinToString("；").ifBlank { "按用户纠偏反馈调整后续行为" }

    private fun compact(value: String): String = value
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .filter { !it.isISOControl() }
        .replace(Regex("\\s+"), " ")
        .trim()
        .take(MAX_EVIDENCE_CHARS)

    companion object {
        const val KEY_LAST_CURSOR = "last_reflected_created_at_ms"
        const val KEY_LAST_RUN = "last_sleep_reflect_at_ms"
        const val NORMAL_COOLDOWN_MS = 3 * 60 * 1000L
        const val LOW_TIER_COOLDOWN_MS = 10 * 60 * 1000L
        const val MAX_BATCH = 10
        const val REFLECTION_CONFIDENCE = 0.55
        const val MAX_EVIDENCE_CHARS = 180
    }
}

data class SleepReflectionResult(
    val status: String,
    val processed: Int,
    val written: Int,
    val rejected: Int,
    val cursorMs: Long,
)