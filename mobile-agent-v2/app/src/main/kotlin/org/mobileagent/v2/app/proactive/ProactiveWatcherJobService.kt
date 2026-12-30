package org.mobileagent.v2.app.proactive

import android.Manifest
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import org.mobileagent.v2.app.AndroidSqliteStore
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.memory.WorkstreamStateStore
import java.util.concurrent.atomic.AtomicBoolean

data class ProactiveJobScheduleSpec(
    val shouldSchedule: Boolean,
    val periodMs: Long,
    val flexMs: Long,
    val requiresNetwork: Boolean,
)

/**
 * Pure-Kotlin policy deriving the single persistent [JobScheduler] periodic job
 * specification from current proactive watchers and emergency stop state.
 */
object ProactiveJobPolicy {
    const val JOB_ID = 0x610A
    const val MIN_PERIOD_MS = 15L * 60_000L
    const val MAX_PERIOD_MS = 1440L * 60_000L
    const val MIN_FLEX_MS = 5L * 60_000L
    const val MAX_FLEX_MS = 60L * 60_000L

    fun compute(
        watchers: List<ProactiveWatcher>,
        emergencyStopped: Boolean,
    ): ProactiveJobScheduleSpec {
        if (emergencyStopped) {
            return ProactiveJobScheduleSpec(
                shouldSchedule = false,
                periodMs = 0L,
                flexMs = 0L,
                requiresNetwork = false,
            )
        }
        val enabled = watchers.filter { it.enabled }
        if (enabled.isEmpty()) {
            return ProactiveJobScheduleSpec(
                shouldSchedule = false,
                periodMs = 0L,
                flexMs = 0L,
                requiresNetwork = false,
            )
        }
        val minMinutes = enabled.minOf { it.intervalMinutes }.coerceIn(
            ProactiveWatcherStore.MIN_INTERVAL_MINUTES,
            ProactiveWatcherStore.MAX_INTERVAL_MINUTES,
        )
        val periodMs = (minMinutes.toLong() * 60_000L).coerceIn(MIN_PERIOD_MS, MAX_PERIOD_MS)
        val flexMs = (periodMs / 5L).coerceIn(MIN_FLEX_MS, minOf(MAX_FLEX_MS, periodMs))
        val requiresNetwork = enabled.all {
            it.kind == WatcherKind.URL_CHANGE || it.kind == WatcherKind.HOST_WATCHER
        }
        return ProactiveJobScheduleSpec(
            shouldSchedule = true,
            periodMs = periodMs,
            flexMs = flexMs,
            requiresNetwork = requiresNetwork,
        )
    }
}

interface ProactiveSystemJobDriver {
    fun sync(spec: ProactiveJobScheduleSpec)
    fun cancel()

    companion object {
        val NO_OP: ProactiveSystemJobDriver = object : ProactiveSystemJobDriver {
            override fun sync(spec: ProactiveJobScheduleSpec) = Unit
            override fun cancel() = Unit
        }
    }
}

/** Native Android [JobScheduler] driver requiring zero external dependencies. */
class AndroidJobSchedulerProactiveDriver(
    context: Context,
) : ProactiveSystemJobDriver {
    private val appContext = context.applicationContext

    @Suppress("DEPRECATION")
    override fun sync(spec: ProactiveJobScheduleSpec) {
        if (!spec.shouldSchedule) {
            cancel()
            return
        }
        val scheduler = appContext.getSystemService(JobScheduler::class.java) ?: return
        val component = ComponentName(appContext, ProactiveWatcherJobService::class.java)
        val networkType = if (spec.requiresNetwork) JobInfo.NETWORK_TYPE_ANY else JobInfo.NETWORK_TYPE_NONE
        val persisted = appContext.checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED) ==
            PackageManager.PERMISSION_GRANTED
        val existing = runCatching { scheduler.getPendingJob(ProactiveJobPolicy.JOB_ID) }.getOrNull()
        if (existing != null &&
            existing.isPeriodic &&
            existing.intervalMillis == spec.periodMs &&
            existing.flexMillis == spec.flexMs &&
            existing.networkType == networkType &&
            existing.isPersisted == persisted &&
            existing.service == component
        ) {
            return
        }
        val info = JobInfo.Builder(ProactiveJobPolicy.JOB_ID, component)
            .setPeriodic(spec.periodMs, spec.flexMs)
            .setRequiredNetworkType(networkType)
            .setPersisted(persisted)
            .build()
        runCatching { scheduler.schedule(info) }
    }

    override fun cancel() {
        runCatching {
            appContext.getSystemService(JobScheduler::class.java)?.cancel(ProactiveJobPolicy.JOB_ID)
        }
    }
}

internal object ProactiveJobExecutionCoordinator {
    @Volatile
    private var activeScheduler: ProactiveWatcherScheduler? = null

    fun register(scheduler: ProactiveWatcherScheduler) {
        activeScheduler = scheduler
    }

    fun unregister(scheduler: ProactiveWatcherScheduler) {
        if (activeScheduler === scheduler) {
            activeScheduler = null
        }
    }

    fun current(): ProactiveWatcherScheduler? = activeScheduler

    fun runBackgroundTick(
        emergencyStopBus: EmergencyStopBus,
        warmSchedulerProvider: () -> ProactiveWatcherScheduler?,
        coldTickRunner: () -> List<ProactiveCheckResult>,
    ): List<ProactiveCheckResult> {
        if (emergencyStopBus.isKilled()) return emptyList()
        val warm = warmSchedulerProvider()
        if (warm != null && !warm.isStopped()) {
            return warm.tickOnce()
        }
        return coldTickRunner()
    }
}

/**
 * Persistent OS-scheduled worker for proactive watchers.
 *
 * When the app process is warm, it delegates to the active [ProactiveWatcherScheduler] so
 * host alert syncing and single-flight locking stay unified. After process death or reboot,
 * it opens SQLite directly, checks due watchers, posts local alerts, and re-syncs job spec.
 */
class ProactiveWatcherJobService : JobService() {
    private val cancelled = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (EmergencyStopBus.GLOBAL.isKilled()) {
            AndroidJobSchedulerProactiveDriver(applicationContext).cancel()
            jobFinished(params, false)
            return false
        }
        cancelled.set(false)
        val thread = Thread {
            try {
                ProactiveJobExecutionCoordinator.runBackgroundTick(
                    emergencyStopBus = EmergencyStopBus.GLOBAL,
                    warmSchedulerProvider = { ProactiveJobExecutionCoordinator.current() },
                    coldTickRunner = { runColdTick() },
                )
            } catch (_: Exception) {
                // Fail-Closed: swallow unexpected background errors without crashing the OS job host.
            } finally {
                workerThread = null
                runCatching { jobFinished(params, false) }
            }
        }.apply {
            name = "v2-proactive-job"
            isDaemon = true
        }
        workerThread = thread
        thread.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        cancelled.set(true)
        workerThread?.interrupt()
        return !EmergencyStopBus.GLOBAL.isKilled()
    }

    private fun runColdTick(): List<ProactiveCheckResult> {
        if (cancelled.get() || EmergencyStopBus.GLOBAL.isKilled()) return emptyList()
        return AndroidSqliteStore(applicationContext).use { sqlite ->
            if (cancelled.get() || EmergencyStopBus.GLOBAL.isKilled()) return@use emptyList()
            val watcherStore = ProactiveWatcherStore(sqlite)
            val workstreamStore = WorkstreamStateStore(sqlite)
            val notifier = ProactiveAlertNotifier(applicationContext)
            val engine = ProactiveWatcherEngine(
                store = watcherStore,
                pinnedWorkstreamsProvider = { workstreamStore.listPinnedActive(3) },
                onAlertEmitted = { alert -> runCatching { notifier.notifyAlert(alert) } },
                emergencyStopBus = EmergencyStopBus.GLOBAL,
            )
            val results = engine.runDue()
            val spec = ProactiveJobPolicy.compute(watcherStore.list(), EmergencyStopBus.GLOBAL.isKilled())
            AndroidJobSchedulerProactiveDriver(applicationContext).sync(spec)
            results
        }
    }
}
