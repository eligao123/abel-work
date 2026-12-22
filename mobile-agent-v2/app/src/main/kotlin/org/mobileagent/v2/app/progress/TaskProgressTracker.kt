package org.mobileagent.v2.app.progress

import java.util.Collections
import kotlin.math.ceil
import kotlin.math.floor

/** Tracks one milestone plan using a monotonic millisecond clock. */
class TaskProgressTracker(
    milestones: List<String>,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
) {
    enum class Template(internal val milestones: List<String>) {
        FOOD_ORDER(listOf("确认餐品需求", "选择店铺和餐品", "核对订单与地址", "核对支付结果")),
        WEB_RESEARCH(listOf("确认检索问题", "检索公开资料", "核对并汇总来源")),
        DEVICE_CONTROL(listOf("确认操作目标", "执行设备操作", "核对操作结果")),
    }

    enum class Phase {
        RUNNING, ASK_USER, PAUSED_BY_USER, WAITING_L2, COMPLETED;

        internal val isWaiting: Boolean get() = this == ASK_USER || this == PAUSED_BY_USER || this == WAITING_L2
    }

    data class EtaRange(val lowerSeconds: Long, val upperSeconds: Long) {
        val text: String get() = "约 $lowerSeconds–$upperSeconds 秒"
    }

    data class Snapshot(
        val milestones: List<String>,
        val completedMilestones: Int,
        val phase: Phase,
        val activeElapsedMillis: Long,
        val currentMilestoneElapsedMillis: Long,
        val emaMilestoneMillis: Double?,
        val eta: EtaRange?,
    ) {
        val currentMilestone: String? get() = milestones.getOrNull(completedMilestones)
        val progressPercent: Int get() = completedMilestones * 100 / milestones.size
        val etaText: String get() = eta?.text ?: "已完成"
    }

    constructor(
        template: Template,
        nowMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    ) : this(template.milestones, nowMillis)

    private val milestones = Collections.unmodifiableList(milestones.map(String::trim))

    init {
        require(this.milestones.size in 3..5) { "A plan must contain 3–5 milestones." }
        require(this.milestones.none(String::isEmpty)) { "Milestone names must be nonblank." }
    }

    private var completedMilestones = 0
    private var completedElapsedMillis = 0L
    private var currentElapsedBeforeResumeMillis = 0L
    private var phase = Phase.RUNNING
    private var runningSinceMillis = nowMillis()
    private var emaMilestoneMillis: Double? = null

    /** Milestone indices start at 1. Duplicate, out-of-order, and waiting events are ignored. */
    @Synchronized
    fun completeMilestone(index: Int): Snapshot {
        val now = nowMillis()
        if (phase == Phase.RUNNING && index == completedMilestones + 1) {
            val elapsed = currentMilestoneElapsedAt(now)
            emaMilestoneMillis = emaMilestoneMillis?.let { it + EMA_ALPHA * (elapsed - it) } ?: elapsed.toDouble()
            completedElapsedMillis += elapsed
            completedMilestones++
            currentElapsedBeforeResumeMillis = 0L
            runningSinceMillis = now
            if (completedMilestones == milestones.size) phase = Phase.COMPLETED
        }
        return snapshotAt(now)
    }

    @Synchronized
    fun pause(waitingPhase: Phase): Snapshot {
        require(waitingPhase.isWaiting) { "Expected ASK_USER, PAUSED_BY_USER, or WAITING_L2." }
        val now = nowMillis()
        if (phase == Phase.RUNNING) currentElapsedBeforeResumeMillis = currentMilestoneElapsedAt(now)
        if (phase != Phase.COMPLETED) phase = waitingPhase
        return snapshotAt(now)
    }

    @Synchronized
    fun resume(): Snapshot {
        val now = nowMillis()
        if (phase.isWaiting) {
            runningSinceMillis = now
            phase = Phase.RUNNING
        }
        return snapshotAt(now)
    }

    @Synchronized
    fun snapshot(): Snapshot = snapshotAt(nowMillis())

    private fun currentMilestoneElapsedAt(now: Long): Long =
        currentElapsedBeforeResumeMillis + if (phase == Phase.RUNNING) {
            (now - runningSinceMillis).coerceAtLeast(0L)
        } else {
            0L
        }

    private fun snapshotAt(now: Long): Snapshot {
        val currentElapsed = currentMilestoneElapsedAt(now)
        val remaining = milestones.size - completedMilestones
        return Snapshot(
            milestones, completedMilestones, phase, completedElapsedMillis + currentElapsed,
            currentElapsed, emaMilestoneMillis, if (remaining == 0) null else estimateEta(remaining, currentElapsed),
        )
    }

    private fun estimateEta(remaining: Int, elapsedMillis: Long): EtaRange {
        val stepMillis = emaMilestoneMillis ?: INITIAL_MILESTONE_MILLIS
        val currentRemaining = (stepMillis - elapsedMillis).coerceAtLeast(0.0)
        val seconds = (stepMillis * (remaining - 1) + currentRemaining) / 1_000.0
        val lower = floor(seconds * 0.8).toLong().coerceAtLeast(1)
        val upper = ceil(seconds * 1.3).toLong().coerceAtLeast(lower + 1)
        return EtaRange(lower, upper)
    }

    private companion object {
        const val INITIAL_MILESTONE_MILLIS = 10_000.0
        const val EMA_ALPHA = 0.4
    }
}
