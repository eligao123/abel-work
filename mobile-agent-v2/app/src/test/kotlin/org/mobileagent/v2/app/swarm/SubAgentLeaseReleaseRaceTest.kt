package org.mobileagent.v2.app.swarm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.model.AgentKeyPoolAllocator
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.spi.Clock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/** Wave 3 (P0): verifies deterministic lease cleanup on rapid emergency-stop with both owned and shared executors. */
class SubAgentLeaseReleaseRaceTest {
    private val clock = object : Clock {
        override fun monotonicNanos(): Long = System.nanoTime()
    }

    private val pool = ModelPoolConfig(
        profiles = listOf(
            ModelPoolProfile("fast-1", "Fast 1", "https://f1.example.test/v1", "gpt-4o-mini", "sk-fast-1-123456", supportsTools = true, tier = ModelTier.FAST),
            ModelPoolProfile("fast-2", "Fast 2", "https://f2.example.test/v1", "qwen-turbo", "sk-fast-2-123456", supportsTools = true, tier = ModelTier.FAST),
            ModelPoolProfile("deep-1", "Deep 1", "https://d1.example.test/v1", "deepseek-r1", "sk-deep-1-123456", supportsTools = true, tier = ModelTier.DEEP_REASONING),
        ),
    )

    private val planJson = """
        {
          "shouldUseSwarm": true,
          "goalSummary": "并发急停租约压测",
          "roles": [
            { "roleId": "r1", "displayRole": "分析一", "objective": "执行1", "preferredTier": "fast", "dependsOn": [] },
            { "roleId": "r2", "displayRole": "分析二", "objective": "执行2", "preferredTier": "fast", "dependsOn": [] },
            { "roleId": "r3", "displayRole": "汇总", "objective": "汇总", "preferredTier": "deep_reasoning", "dependsOn": ["r1", "r2"] }
          ]
        }
    """.trimIndent()

    @Test
    fun emergencyStopImmediatelyReleasesAllLeasesAcrossOwnedAndSharedExecutors() {
        val shared = Executors.newFixedThreadPool(4)
        try {
            for (useShared in listOf(false, true)) {
                repeat(5) { round ->
                    val router = ModelPoolRouter()
                    val allocator = AgentKeyPoolAllocator(router)
                    val bus = EmergencyStopBus { clock.monotonicNanos() }
                    val gen = bus.dispatchGeneration()!!
                    val started = CountDownLatch(2)
                    val stopRequested = CountDownLatch(1)
                    val workersExited = CountDownLatch(2)
                    val bothWorkersStarted = AtomicBoolean(false)
                    val killTriggered = AtomicBoolean(false)
                    val stopperFailure = AtomicReference<Throwable?>(null)
                    val orchestrator = MarsSwarmOrchestrator(
                        allocator = allocator,
                        clock = clock,
                        sharedExecutor = if (useShared) shared else null,
                        plannerClient = { planJson },
                        modelExecutor = { req ->
                            started.countDown()
                            try {
                                while (!req.emergencyKilled() && !Thread.currentThread().isInterrupted) {
                                    // Block deterministically until the stopper signals; bounded slices
                                    // simply re-check the stop condition if no signal arrives yet.
                                    stopRequested.await(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                                }
                                throw InterruptedException("stopped")
                            } finally {
                                workersExited.countDown()
                            }
                        },
                    )
                    val stopper = Thread({
                        try {
                            val ready = started.await(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                            bothWorkersStarted.set(ready)
                        } catch (failure: Throwable) {
                            stopperFailure.set(failure)
                        } finally {
                            try {
                                bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                                killTriggered.set(true)
                            } catch (failure: Throwable) {
                                stopperFailure.compareAndSet(null, failure)
                            } finally {
                                stopRequested.countDown()
                            }
                        }
                    }, "swarm-lease-stopper-$useShared-$round").apply {
                        isDaemon = true
                        start()
                    }

                    fun snapshot(): String = leaseRaceSnapshot(
                        useShared = useShared,
                        round = round,
                        started = started,
                        stopRequested = stopRequested,
                        workersExited = workersExited,
                        bothWorkersStarted = bothWorkersStarted.get(),
                        killTriggered = killTriggered.get(),
                        stopperAlive = stopper.isAlive,
                        stopperFailure = stopperFailure.get(),
                        allocator = allocator,
                    )

                    assertThrows(InterruptedException::class.java) {
                        orchestrator.orchestrate(
                            taskId = "race-$useShared-$round",
                            utterance = "用多角色协作对比分析",
                            pool = pool,
                            emergencyKilled = { bus.dispatchGeneration() !== gen },
                            synthesize = { _, _ -> SwarmSynthesisReply("never") },
                        )
                    }
                    stopper.join(TimeUnit.SECONDS.toMillis(SYNC_TIMEOUT_SECONDS))
                    val stopperError = stopperFailure.get()
                    assertTrue(stopperError == null, "stopper failed: ${stopperError?.javaClass?.simpleName} | ${snapshot()}")
                    assertFalse(stopper.isAlive, "stopper thread did not finish | ${snapshot()}")
                    assertTrue(killTriggered.get(), "emergency stop was not triggered | ${snapshot()}")
                    assertTrue(bothWorkersStarted.get(), "both workers did not enter model executor before stop | ${snapshot()}")
                    assertTrue(
                        workersExited.await(SYNC_TIMEOUT_SECONDS, TimeUnit.SECONDS),
                        "workers did not exit after emergency stop | ${snapshot()}",
                    )
                    awaitZeroLeases(allocator, LEASE_DRAIN_TIMEOUT_MS)
                    assertEquals(0, allocator.totalActiveLeases(), "leaked lease on shared=$useShared round=$round | ${snapshot()}")
                }
            }
        } finally {
            shared.shutdownNow()
        }
    }

    private fun leaseRaceSnapshot(
        useShared: Boolean,
        round: Int,
        started: CountDownLatch,
        stopRequested: CountDownLatch,
        workersExited: CountDownLatch,
        bothWorkersStarted: Boolean,
        killTriggered: Boolean,
        stopperAlive: Boolean,
        stopperFailure: Throwable?,
        allocator: AgentKeyPoolAllocator,
    ): String {
        val perProfile = pool.profiles.joinToString(",") { profile ->
            "${profile.profileId}=${allocator.activeLeaseCount(profile.profileId)}"
        }
        return "shared=$useShared round=$round startedRemaining=${started.count} " +
            "stopSignalRemaining=${stopRequested.count} workersExitedRemaining=${workersExited.count} " +
            "bothWorkersStarted=$bothWorkersStarted killTriggered=$killTriggered " +
            "stopperAlive=$stopperAlive stopperFailure=${stopperFailure?.javaClass?.simpleName ?: "none"} " +
            "activeLeases=${allocator.totalActiveLeases()} perProfile=[$perProfile]"
    }

    private fun awaitZeroLeases(allocator: AgentKeyPoolAllocator, timeoutMs: Long) {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (allocator.totalActiveLeases() != 0 && System.nanoTime() < deadlineNanos) {
            LockSupport.parkNanos(LEASE_POLL_NANOS)
        }
    }

    private companion object {
        const val SYNC_TIMEOUT_SECONDS = 5L
        const val LEASE_DRAIN_TIMEOUT_MS = 5_000L
        const val LEASE_POLL_NANOS = 1_000_000L
    }
}
