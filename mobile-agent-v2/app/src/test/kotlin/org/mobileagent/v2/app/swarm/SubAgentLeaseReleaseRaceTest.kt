package org.mobileagent.v2.app.swarm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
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
                    val orchestrator = MarsSwarmOrchestrator(
                        allocator = allocator,
                        clock = clock,
                        sharedExecutor = if (useShared) shared else null,
                        plannerClient = { planJson },
                        modelExecutor = { req ->
                            started.countDown()
                            while (!req.emergencyKilled() && !Thread.currentThread().isInterrupted) {
                                Thread.sleep(10)
                            }
                            throw InterruptedException("stopped")
                        },
                    )
                    val stopper = Thread {
                        started.await(2, TimeUnit.SECONDS)
                        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                    }.apply { start() }

                    assertThrows(InterruptedException::class.java) {
                        orchestrator.orchestrate(
                            taskId = "race-$useShared-$round",
                            utterance = "用多角色协作对比分析",
                            pool = pool,
                            emergencyKilled = { bus.dispatchGeneration() !== gen },
                            synthesize = { _, _ -> SwarmSynthesisReply("never") },
                        )
                    }
                    stopper.join(1_000)
                    assertEquals(0, allocator.totalActiveLeases(), "leaked lease on shared=$useShared round=$round")
                }
            }
        } finally {
            shared.shutdownNow()
        }
    }
}
