package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.TrajectoryFeedbackWait
import org.mobileagent.v2.app.swarm.SingleTurnDispatchMeta
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.variant.ModelRoleSlot
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService

/**
 * Runtime module owning trajectory collection, export and feedback persistence wiring.
 * Storage, executors, config reads and emergency-stop checks are injected; the
 * interruptible feedback wait is reused from the shared kernel helper.
 */
internal class TrajectoryRuntimeModule(
    private val trajectoryStore: SqliteTrajectoryStore,
    private val trajectoryCollectionEnabled: () -> Boolean,
    private val runtimeSensitiveValues: () -> List<String>,
    private val feedbackExecutor: () -> Executor,
    private val maintenanceScheduler: () -> ScheduledExecutorService,
    private val isEmergencyStopped: () -> Boolean = { false },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    val exporter: TrajectoryJsonlExporter by lazy {
        TrajectoryJsonlExporter(trajectoryStore, runtimeSensitiveValues = runtimeSensitiveValues)
    }

    val collector: TrajectoryCollector by lazy {
        maintenanceScheduler()
        TrajectoryCollector(TrajectorySanitizer(enabled = trajectoryCollectionEnabled)) {
            trajectoryStore.insert(it)
            trajectoryStore.finalizePendingTurnsBefore(it.createdAtMs)
        }
    }

    val feedbackSink: TrajectoryFeedbackSink get() = trajectoryStore
    private val latestTrajectoryTurn = TrajectoryLatestTurnTracker(clock)
    private data class RecentTrajectoryInput(val atMs: Long, val turnId: String, val normalized: Set<String>)
    private val recentTrajectoryInputs = ConcurrentHashMap<String, RecentTrajectoryInput>()

    fun recordTrajectory(
        sessionId: String?, input: String, reply: String, failed: Boolean = false,
        summary: SwarmRunSummary? = null,
        dispatchMeta: SingleTurnDispatchMeta? = null,
        modelSlot: ModelRoleSlot = ModelRoleSlot.DEFAULT_CHAT,
        channel: TrajectoryChannel = TrajectoryChannel.TEXT,
        pausedForAudit: Boolean = false,
    ) {
        val sid = sessionId?.takeIf(String::isNotBlank) ?: return
        val nowMs = clock()
        val normalizedTokens = input.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.length >= 2 }.toSet()
        val previous = recentTrajectoryInputs[sid]
        if (previous != null && nowMs - previous.atMs in 0..30_000 && normalizedTokens.isNotEmpty()) {
            val union = previous.normalized union normalizedTokens
            val similarity = if (union.isEmpty()) 0.0 else (previous.normalized intersect normalizedTokens).size.toDouble() / union.size
            if (similarity >= 0.8) {
                submitFeedback(
                    turnId = previous.turnId,
                    type = TrajectoryFeedbackType.REPHRASE_RETRY,
                    exists = { trajectoryStore.exists(previous.turnId) },
                    isCancelled = isEmergencyStopped,
                )
            }
        }
        val dispatches = summary?.roles.orEmpty().map { role -> TrajectoryWorkerDispatch(
            roleId = role.roleId, tier = role.tierLabel,
            requestedWorkerAlias = role.requestedWorkerAlias, effectiveWorkerAlias = role.effectiveWorkerAlias,
            requestedReasoningEffort = role.requestedReasoningEffort.name,
            effectiveReasoningEffort = role.effectiveReasoningEffort.name,
            status = role.status.name, latencyMs = role.elapsedMs,
        ) }
        val raw = RawTurnTrajectory(
            turnId = UUID.randomUUID().toString(), sessionId = sid, sequence = nowMs,
            channel = channel, createdAtMs = nowMs, userInput = input, assistantReply = reply,
            outcome = when {
                failed -> TrajectoryOutcome.PROTOCOL_ERROR
                pausedForAudit -> TrajectoryOutcome.PAUSED
                else -> TrajectoryOutcome.CLEAN_COMPLETION
            },
            modelSlot = modelSlot,
            requestedWorkerAlias = dispatchMeta?.requestedWorkerAlias ?: summary?.requestedWorkerAlias,
            effectiveWorkerAlias = dispatchMeta?.effectiveWorkerAlias ?: summary?.effectiveWorkerAlias,
            requestedReasoningEffort = dispatchMeta?.requestedReasoningEffort?.name ?: summary?.requestedReasoningEffort?.name,
            reasoningEffort = dispatchMeta?.effectiveReasoningEffort?.name ?: summary?.effectiveReasoningEffort?.name,
            dispatchClamped = dispatchMeta?.dispatchClamped ?: (summary?.dispatchClamped ?: false),
            workerDispatches = dispatches,
        )
        latestTrajectoryTurn.mark(raw.turnId)
        recentTrajectoryInputs[sid] = RecentTrajectoryInput(nowMs, raw.turnId, normalizedTokens)
        feedbackExecutor().execute {
            runCatching { trajectoryStore.finalizePendingTurns(clock()) }
        }
        collector.recordWithSecrets(raw, runtimeSensitiveValues)
    }

    fun submitFeedback(
        turnId: String,
        type: TrajectoryFeedbackType,
        correctedVariantId: String? = null,
        exists: () -> Boolean,
        isCancelled: () -> Boolean = isEmergencyStopped,
        sink: TrajectoryFeedbackSink = feedbackSink,
        executor: Executor = feedbackExecutor(),
        eventId: () -> String = { UUID.randomUUID().toString() },
        nowMs: () -> Long = clock,
    ) {
        executor.execute {
            runCatching {
                // The bounded collector may still be sanitizing/inserting the just-finished turn.
                // Wait in interruptible slices so feedback cannot race ahead of its FK parent,
                // while emergency-stop and executor shutdown cancel the wait promptly.
                val found = TrajectoryFeedbackWait.awaitRecord(
                    exists = exists,
                    isCancelled = isCancelled,
                )
                if (found) {
                    sink.submit(TrajectoryFeedbackEvent(eventId(), turnId, type, nowMs(), correctedVariantId))
                }
            }
        }
    }

    fun awaitFeedbackRecord(
        exists: () -> Boolean,
        isCancelled: () -> Boolean = isEmergencyStopped,
    ): Boolean = TrajectoryFeedbackWait.awaitRecord(exists = exists, isCancelled = isCancelled)

    fun submitLatestFeedback(
        type: TrajectoryFeedbackType,
        correctedVariantId: String? = null,
        existsFor: (String) -> Boolean,
        isCancelled: () -> Boolean = isEmergencyStopped,
        sink: TrajectoryFeedbackSink = feedbackSink,
        executor: Executor = feedbackExecutor(),
    ) {
        latestTrajectoryTurn.latestFresh()?.let { turnId ->
            submitFeedback(
                turnId = turnId,
                type = type,
                correctedVariantId = correctedVariantId,
                exists = { existsFor(turnId) },
                isCancelled = isCancelled,
                sink = sink,
                executor = executor,
            )
        }
    }

    fun recordEdgeScreenTrajectory(
        sessionId: String?, input: String, reply: String, screenJsx: String?,
        secureWindowTouched: Boolean, containsPasswordField: Boolean,
        outcome: TrajectoryOutcome = TrajectoryOutcome.CLEAN_COMPLETION,
    ) {
        val sid = sessionId?.takeIf(String::isNotBlank) ?: "edge-screen"
        val nowMs = clock()
        val turn = RawTurnTrajectory(
            turnId = UUID.randomUUID().toString(), sessionId = sid, sequence = nowMs,
            channel = TrajectoryChannel.EDGE_SCREEN, createdAtMs = nowMs,
            userInput = input, assistantReply = reply, outcome = outcome, screenJsx = screenJsx,
            secureWindowTouched = secureWindowTouched, containsPasswordField = containsPasswordField,
        )
        latestTrajectoryTurn.mark(turn.turnId)
        collector.recordWithSecrets(turn, runtimeSensitiveValues)
    }
}