package org.mobileagent.v2.app.proactive

import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.kernel.JdbcSqliteStore

class ProactiveWatcherSchedulerTest {
    private fun acceptWatcher(
        store: ProactiveWatcherStore,
        id: String = "due-reminder",
        intervalMinutes: Int = 15,
    ) {
        val result = store.upsert(
            ProactiveWatcherDraft(
                watcherId = id,
                title = "到期提醒",
                kind = WatcherKind.REMINDER,
                target = "喝水",
                intervalMinutes = intervalMinutes,
            ),
        )
        assertTrue(result is ProactiveWatcherWriteResult.Accepted, "expected Accepted, got $result")
    }

    private fun engine(
        store: ProactiveWatcherStore,
        bus: EmergencyStopBus = EmergencyStopBus(),
    ): ProactiveWatcherEngine = ProactiveWatcherEngine(
        store = store,
        fetcher = { throw AssertionError("REMINDER must not touch the network") },
        emergencyStopBus = bus,
        nowMs = { 1_000_000L },
    )

    @Test
    fun tickSyncsHostAlertsBeforeRunningDueWatchersAndSwallowsSyncerFailure() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            acceptWatcher(store)
            val engine = engine(store)
            var syncCalls = 0
            var checkedDuringSync: Long? = -1L
            val scheduler = ProactiveWatcherScheduler(
                engine = engine,
                emergencyStopBus = EmergencyStopBus(),
                hostAlertSyncer = {
                    syncCalls += 1
                    checkedDuringSync = store.get("due-reminder")?.lastCheckedAtMs
                    0
                },
            )

            val results = scheduler.tickOnce(now)
            assertEquals(1, syncCalls)
            assertNull(checkedDuringSync, "host syncer must run before engine.runDue")
            assertEquals(listOf("due-reminder"), results.map { it.watcherId })
            assertEquals(ProactiveCheckStatus.REMINDER, results.single().status)
            assertEquals(now, store.get("due-reminder")?.lastCheckedAtMs)
            scheduler.stop()

            val nextDue = now + 16 * 60_000L
            val failingScheduler = ProactiveWatcherScheduler(
                engine = engine,
                emergencyStopBus = EmergencyStopBus(),
                hostAlertSyncer = { throw IllegalStateException("host unavailable") },
            )
            val failedSyncStillRuns = failingScheduler.tickOnce(nextDue)
            assertEquals(1, failedSyncStillRuns.size)
            assertEquals(ProactiveCheckStatus.REMINDER, failedSyncStillRuns.single().status)
            failingScheduler.stop()
        }
    }

    @Test
    fun emergencyStopAndStoppedSchedulerPerformZeroWork() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            acceptWatcher(store)
            val bus = EmergencyStopBus()
            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
            var syncCalls = 0
            val scheduler = ProactiveWatcherScheduler(
                engine = engine(store, bus),
                emergencyStopBus = bus,
                hostAlertSyncer = {
                    syncCalls += 1
                    0
                },
            )

            assertTrue(scheduler.tickOnce(now).isEmpty())
            assertEquals(0, syncCalls)
            assertNull(store.get("due-reminder")?.lastCheckedAtMs)

            scheduler.stop()
            assertTrue(scheduler.tickOnce(now).isEmpty())
            assertEquals(0, syncCalls)
            assertNull(store.get("due-reminder")?.lastCheckedAtMs)
        }
    }

    @Test
    fun reentrantTickIsSkippedByAtomicInFlightGate() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            acceptWatcher(store)
            lateinit var scheduler: ProactiveWatcherScheduler
            var syncCalls = 0
            var nested: List<ProactiveCheckResult>? = null
            scheduler = ProactiveWatcherScheduler(
                engine = engine(store),
                emergencyStopBus = EmergencyStopBus(),
                hostAlertSyncer = {
                    syncCalls += 1
                    nested = scheduler.tickOnce(now)
                    0
                },
            )

            val outer = scheduler.tickOnce(now)
            assertEquals(1, syncCalls)
            assertEquals(emptyList<ProactiveCheckResult>(), nested)
            assertEquals(1, outer.size)
            scheduler.stop()
        }
    }

    @Test
    fun startIsIdempotentAndStopCancelsFutureAndShutsDownExecutor() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            acceptWatcher(store)
            val executor = RecordingScheduledExecutor()
            val scheduler = ProactiveWatcherScheduler(
                engine = engine(store),
                emergencyStopBus = EmergencyStopBus(),
                hostAlertSyncer = { 0 },
                initialDelaySeconds = 30L,
                periodSeconds = 60L,
            ) { executor }

            scheduler.start()
            scheduler.start()
            assertEquals(1, executor.scheduleCalls)
            assertEquals(30L, executor.initialDelaySeconds)
            assertEquals(60L, executor.periodSeconds)
            assertEquals(TimeUnit.SECONDS, executor.timeUnit)
            assertNotNull(executor.lastFuture)

            // The scheduled wrapper catches exceptions instead of killing the timer thread.
            executor.lastCommand?.run()
            assertEquals(1, store.listAlerts(10).size)

            scheduler.stop()
            assertTrue(executor.lastFuture!!.isCancelled)
            assertEquals(1, executor.shutdownNowCalls)
            scheduler.stop()
            assertEquals(1, executor.shutdownNowCalls)
            assertTrue(scheduler.tickOnce(now + 1_000L).isEmpty())
        }
    }

    @Test
    fun jobPolicyMatrixHandlesEmptyEstopNetworkAndClamping() {
        fun watcher(
            id: String,
            kind: WatcherKind,
            intervalMinutes: Int = 60,
            enabled: Boolean = true,
        ): ProactiveWatcher = ProactiveWatcher(
            watcherId = id,
            title = id,
            kind = kind,
            target = if (kind == WatcherKind.URL_CHANGE) "https://example.com/status" else "note",
            intervalMinutes = intervalMinutes,
            enabled = enabled,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

        val empty = ProactiveJobPolicy.compute(emptyList(), emergencyStopped = false)
        assertFalse(empty.shouldSchedule)

        val onlyDisabled = ProactiveJobPolicy.compute(
            listOf(watcher("w1", WatcherKind.REMINDER, enabled = false)),
            emergencyStopped = false,
        )
        assertFalse(onlyDisabled.shouldSchedule)

        val killed = ProactiveJobPolicy.compute(
            listOf(watcher("w1", WatcherKind.REMINDER, intervalMinutes = 15)),
            emergencyStopped = true,
        )
        assertFalse(killed.shouldSchedule)

        val offlineReminder = ProactiveJobPolicy.compute(
            listOf(watcher("w1", WatcherKind.REMINDER, intervalMinutes = 1)),
            emergencyStopped = false,
        )
        assertTrue(offlineReminder.shouldSchedule)
        assertEquals(ProactiveJobPolicy.MIN_PERIOD_MS, offlineReminder.periodMs)
        assertEquals(ProactiveJobPolicy.MIN_FLEX_MS, offlineReminder.flexMs)
        assertFalse(offlineReminder.requiresNetwork)

        val urlOnly = ProactiveJobPolicy.compute(
            listOf(watcher("w1", WatcherKind.URL_CHANGE, intervalMinutes = 1440)),
            emergencyStopped = false,
        )
        assertTrue(urlOnly.shouldSchedule)
        assertEquals(ProactiveJobPolicy.MAX_PERIOD_MS, urlOnly.periodMs)
        assertEquals(ProactiveJobPolicy.MAX_FLEX_MS, urlOnly.flexMs)
        assertTrue(urlOnly.requiresNetwork)

        val hostOnly = ProactiveJobPolicy.compute(
            listOf(watcher("w1", WatcherKind.HOST_WATCHER, intervalMinutes = 60)),
            emergencyStopped = false,
        )
        assertTrue(hostOnly.shouldSchedule)
        assertEquals(60L * 60_000L, hostOnly.periodMs)
        assertEquals(12L * 60_000L, hostOnly.flexMs)
        assertTrue(hostOnly.requiresNetwork)

        val mixed = ProactiveJobPolicy.compute(
            listOf(
                watcher("u1", WatcherKind.URL_CHANGE, intervalMinutes = 60),
                watcher("r1", WatcherKind.REMINDER, intervalMinutes = 30),
            ),
            emergencyStopped = false,
        )
        assertTrue(mixed.shouldSchedule)
        assertEquals(30L * 60_000L, mixed.periodMs)
        assertEquals(6L * 60_000L, mixed.flexMs)
        assertFalse(mixed.requiresNetwork)
    }

    @Test
    fun schedulerSyncsSystemJobAcrossStoreMutationsEstopResetAndPreservesOnNormalStop() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            val bus = EmergencyStopBus()
            val driver = RecordingSystemJobDriver()
            val scheduler = ProactiveWatcherScheduler(
                engine = engine(store, bus),
                emergencyStopBus = bus,
                systemJobDriver = driver,
                schedulerFactory = { RecordingScheduledExecutor() },
            )
            store.setOnWatchersChangedListener { scheduler.syncSystemJob() }

            scheduler.start()
            assertEquals(0, driver.syncedSpecs.size)
            assertEquals(1, driver.cancelCalls)

            acceptWatcher(store, id = "url-watch", intervalMinutes = 60)
            assertEquals(1, driver.syncedSpecs.size)
            assertEquals(60L * 60_000L, driver.syncedSpecs.last().periodMs)

            assertTrue(store.setEnabled("url-watch", false))
            assertEquals(2, driver.cancelCalls)

            assertTrue(store.setEnabled("url-watch", true))
            assertEquals(2, driver.syncedSpecs.size)

            val cancelsBeforeKill = driver.cancelCalls
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertTrue(driver.cancelCalls >= cancelsBeforeKill + 1, "E-Stop must cancel system job")
            val cancelsAfterKill = driver.cancelCalls

            bus.reset()
            assertEquals(3, driver.syncedSpecs.size)

            // Normal stop must preserve OS-scheduled periodic jobs across process death.
            scheduler.stop()
            assertEquals(cancelsAfterKill, driver.cancelCalls)

            assertTrue(store.delete("url-watch"))
            assertEquals(cancelsAfterKill + 1, driver.cancelCalls)
        }
    }

    @Test
    fun jobExecutionCoordinatorRoutesWarmColdAndEstopPaths() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_000_000L
            val store = ProactiveWatcherStore(sqlite) { now }
            acceptWatcher(store)
            val bus = EmergencyStopBus()
            var coldCalls = 0
            val scheduler = ProactiveWatcherScheduler(
                engine = engine(store, bus),
                emergencyStopBus = bus,
                schedulerFactory = { RecordingScheduledExecutor() },
            )

            // E-Stop performs zero work.
            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
            assertTrue(
                ProactiveJobExecutionCoordinator.runBackgroundTick(
                    emergencyStopBus = bus,
                    warmSchedulerProvider = { scheduler },
                    coldTickRunner = {
                        coldCalls += 1
                        emptyList()
                    },
                ).isEmpty(),
            )
            assertEquals(0, coldCalls)
            bus.reset()

            // Warm active scheduler handles tick without running cold path.
            val warmResults = ProactiveJobExecutionCoordinator.runBackgroundTick(
                emergencyStopBus = bus,
                warmSchedulerProvider = { scheduler },
                coldTickRunner = {
                    coldCalls += 1
                    emptyList()
                },
            )
            assertEquals(listOf("due-reminder"), warmResults.map { it.watcherId })
            assertEquals(0, coldCalls)

            // Stopped warm scheduler or null scheduler falls back to cold runner.
            scheduler.stop()
            ProactiveJobExecutionCoordinator.runBackgroundTick(
                emergencyStopBus = bus,
                warmSchedulerProvider = { scheduler },
                coldTickRunner = {
                    coldCalls += 1
                    emptyList()
                },
            )
            assertEquals(1, coldCalls)

            ProactiveJobExecutionCoordinator.runBackgroundTick(
                emergencyStopBus = bus,
                warmSchedulerProvider = { null },
                coldTickRunner = {
                    coldCalls += 1
                    emptyList()
                },
            )
            assertEquals(2, coldCalls)
        }
    }

    @Test
    fun manifestAndJobServiceHygieneContract() {
        val mainRoot = sequenceOf(File("src/main"), File("app/src/main"))
            .first(File::isDirectory)
        val manifest = File(mainRoot, "AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android.permission.RECEIVE_BOOT_COMPLETED"))
        assertTrue(manifest.contains("android:name=\".proactive.ProactiveWatcherJobService\""))
        assertTrue(manifest.contains("android:exported=\"false\""))
        assertTrue(manifest.contains("android:permission=\"android.permission.BIND_JOB_SERVICE\""))
        assertTrue(manifest.contains("android:usesCleartextTraffic=\"false\""))

        val jobService = File(mainRoot, "kotlin/org/mobileagent/v2/app/proactive/ProactiveWatcherJobService.kt").readText()
        assertFalse(jobService.contains("setBackoffCriteria"))
        assertFalse(jobService.contains("setMinimumLatency"))
        assertFalse(jobService.contains("WebView"))
        assertFalse(
            Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(jobService),
        )
    }

    private class RecordingSystemJobDriver : ProactiveSystemJobDriver {
        val syncedSpecs = mutableListOf<ProactiveJobScheduleSpec>()
        var cancelCalls = 0

        override fun sync(spec: ProactiveJobScheduleSpec) {
            syncedSpecs += spec
        }

        override fun cancel() {
            cancelCalls += 1
        }
    }

    private class RecordingScheduledExecutor(
        private val delegate: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "test-proactive-scheduler").apply { isDaemon = true }
        },
    ) : ScheduledExecutorService by delegate {

        var scheduleCalls = 0
        var initialDelaySeconds = -1L
        var periodSeconds = -1L
        var timeUnit: TimeUnit? = null
        var lastCommand: Runnable? = null
        var lastFuture: ScheduledFuture<*>? = null
        var shutdownNowCalls = 0

        override fun scheduleWithFixedDelay(
            command: Runnable,
            initialDelay: Long,
            delay: Long,
            unit: TimeUnit,
        ): ScheduledFuture<*> {
            scheduleCalls += 1
            initialDelaySeconds = initialDelay
            periodSeconds = delay
            timeUnit = unit
            lastCommand = command
            return delegate.scheduleWithFixedDelay(command, 1, 1, TimeUnit.DAYS).also { lastFuture = it }
        }

        override fun shutdownNow(): MutableList<Runnable> {
            shutdownNowCalls += 1
            return delegate.shutdownNow()
        }
    }
}