package org.mobileagent.v2.app.proactive

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background scheduler that periodically wakes the proactive watcher engine.
 *
 * Fail-Closed guarantees:
 * - [tickOnce] performs zero work once stopped or when the emergency stop bus is active.
 * - Re-entrant ticks are skipped through an [AtomicBoolean] gate.
 * - Host alert syncer failures are swallowed so local watchers still run.
 * - Persistent OS [ProactiveSystemJobDriver] jobs are cancelled immediately on E-Stop
 *   and preserved across normal process [stop].
 */
class ProactiveWatcherScheduler(
    private val engine: ProactiveWatcherEngine,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val hostAlertSyncer: () -> Int = { 0 },
    private val initialDelaySeconds: Long = 30L,
    private val periodSeconds: Long = 60L,
    private val systemJobDriver: ProactiveSystemJobDriver = ProactiveSystemJobDriver.NO_OP,
    private val schedulerFactory: () -> ScheduledExecutorService = {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "v2-proactive-watcher").apply { isDaemon = true }
        }
    },
) {
    private val lock = Any()
    private val inFlight = AtomicBoolean(false)
    @Volatile
    private var stopped = false
    private var hooksRegistered = false
    private var scheduler: ScheduledExecutorService? = null
    private var future: ScheduledFuture<*>? = null

    private val killHook: (EmergencyStopSource) -> Unit = {
        runCatching { systemJobDriver.cancel() }
    }
    private val busListener: () -> Unit = {
        if (!emergencyStopBus.isKilled()) {
            syncSystemJob()
        } else {
            runCatching { systemJobDriver.cancel() }
        }
    }

    fun isStopped(): Boolean = stopped

    fun syncSystemJob() {
        val watchers = runCatching { engine.listWatchers() }.getOrDefault(emptyList())
        val spec = ProactiveJobPolicy.compute(watchers, emergencyStopBus.isKilled())
        runCatching {
            if (spec.shouldSchedule) {
                systemJobDriver.sync(spec)
            } else {
                systemJobDriver.cancel()
            }
        }
    }

    fun start() {
        var shouldSync = false
        synchronized(lock) {
            if (stopped || future != null) return
            if (!hooksRegistered) {
                emergencyStopBus.addKillHook(killHook)
                emergencyStopBus.addListener(busListener)
                hooksRegistered = true
            }
            ProactiveJobExecutionCoordinator.register(this)
            val executor = schedulerFactory()
            scheduler = executor
            try {
                val delaySeconds = initialDelaySeconds.coerceAtLeast(0L)
                val period = periodSeconds.coerceAtLeast(1L)
                future = executor.scheduleWithFixedDelay(
                    {
                        runCatching { tickOnce() }
                    },
                    delaySeconds,
                    period,
                    TimeUnit.SECONDS,
                )
                shouldSync = true
            } catch (_: Exception) {
                scheduler = null
                future = null
                runCatching { executor.shutdownNow() }
            }
        }
        if (shouldSync) {
            syncSystemJob()
        }
    }

    fun tickOnce(nowMs: Long = System.currentTimeMillis()): List<ProactiveCheckResult> {
        if (stopped || emergencyStopBus.isKilled()) return emptyList()
        if (!inFlight.compareAndSet(false, true)) return emptyList()
        return try {
            if (stopped || emergencyStopBus.isKilled()) return emptyList()
            runCatching { hostAlertSyncer() }
            engine.runDue(nowMs)
        } finally {
            inFlight.set(false)
        }
    }

    fun stop() {
        val scheduledFuture: ScheduledFuture<*>?
        val executor: ScheduledExecutorService?
        val removeHooks: Boolean
        synchronized(lock) {
            stopped = true
            ProactiveJobExecutionCoordinator.unregister(this)
            removeHooks = hooksRegistered
            hooksRegistered = false
            scheduledFuture = future
            executor = scheduler
            future = null
            scheduler = null
        }
        if (removeHooks) {
            runCatching { emergencyStopBus.removeKillHook(killHook) }
            runCatching { emergencyStopBus.removeListener(busListener) }
        }
        runCatching { scheduledFuture?.cancel(true) }
        runCatching { executor?.shutdownNow() }
        // Preserve persistent OS jobs on normal process stop so watchers survive process death.
        if (emergencyStopBus.isKilled()) {
            runCatching { systemJobDriver.cancel() }
        }
    }
}