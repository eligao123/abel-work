package org.mobileagent.v2.app.managed

import android.content.SharedPreferences
import java.io.File
import java.lang.reflect.Proxy
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.kernel.JdbcSqliteStore

class ManagedPhoneOrchestratorTest {
    private val baseNow = 2_000_000L
    private val activeExpires = baseNow + 60_000L
    private val allowedPackage = "com.example.chat"

    private val closeables = mutableListOf<AutoCloseable>()

    @AfterEach
    fun tearDown() {
        closeables.asReversed().forEach { runCatching { it.close() } }
        closeables.clear()
    }

    private fun <T : AutoCloseable> track(closeable: T): T = closeable.also { closeables += it }

    private fun newStore(): ManagedPhoneStore =
        ManagedPhoneStore(JdbcSqliteStore.openUrl("jdbc:sqlite::memory:"))

    private fun activeConfig(
        tier: ManagedPhoneTier = ManagedPhoneTier.L1_WHITELIST_AGENT,
        expiresAtMs: Long = activeExpires,
        allowedPackages: Set<String> = setOf(allowedPackage),
        allowedActions: Set<ManagedActionKind> = setOf(ManagedActionKind.SEND_MESSAGE),
    ) = ManagedPhoneConfig(
        tier = tier,
        expiresAtMs = expiresAtMs,
        allowedPackages = allowedPackages,
        allowedActions = allowedActions,
    )

    private fun request(
        kind: ManagedActionKind = ManagedActionKind.SEND_MESSAGE,
        pkg: String = allowedPackage,
        scheduledAtMs: Long = 0L,
    ) = ManagedActionRequest(
        actionKind = kind,
        targetPackage = pkg,
        scheduledAtMs = scheduledAtMs,
    )

    private fun orchestrator(
        bus: EmergencyStopBus,
        store: ManagedPhoneStore?,
        nowMs: () -> Long,
        executor: ManagedTaskExecutor,
        guard: HumanTakeoverGuard = HumanTakeoverGuard(nowMs = nowMs),
        elderCareProvider: () -> Boolean = { false },
        taintLockedProvider: () -> Boolean = { false },
        maxStepsPerTask: Int = ManagedPhoneOrchestrator.DEFAULT_MAX_STEPS_PER_TASK,
        maxTokensPerTask: Int = ManagedPhoneOrchestrator.DEFAULT_MAX_TOKENS_PER_TASK,
        maxConsecutiveFailures: Int = ManagedPhoneGate.DEFAULT_MAX_CONSECUTIVE_FAILURES,
    ) = ManagedPhoneOrchestrator(
        bus = bus,
        store = store,
        executor = executor,
        guard = guard,
        nowMs = nowMs,
        elderCareProvider = elderCareProvider,
        taintLockedProvider = taintLockedProvider,
        maxStepsPerTask = maxStepsPerTask,
        maxTokensPerTask = maxTokensPerTask,
        maxConsecutiveFailures = maxConsecutiveFailures,
    )

    private fun ManagedPhoneStore.auditEvents(): List<ManagedAuditEventType> =
        listAudit(limit = 1000).map { it.eventType }

    @Test
    fun `submit enforces gate outcomes and records structured audits`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        val applied = orchestrator.applyConfig(activeConfig())
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, applied.tier)
        val snapshot = orchestrator.snapshot()
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, snapshot.tier)
        assertEquals(activeExpires, snapshot.expiresAtMs)
        assertEquals(60_000L, snapshot.remainingMs)
        assertEquals(setOf(allowedPackage), snapshot.allowedPackages)
        assertEquals(setOf(ManagedActionKind.SEND_MESSAGE), snapshot.allowedActions)

        val readOnly = orchestrator.submit(
            request(kind = ManagedActionKind.CROSS_APP_LOOKUP, pkg = "com.example.notes"),
        )
        assertTrue(readOnly.accepted)
        assertNotNull(readOnly.taskId)
        assertEquals(ManagedGateDecision.ALLOW, readOnly.decision)
        assertEquals(ManagedGateReason.ALLOWED_READ_ONLY, readOnly.reason)
        val readOnlyTask = store.getTask(readOnly.taskId!!)!!
        assertEquals(ManagedTaskStatus.QUEUED, readOnlyTask.status)
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, readOnlyTask.tier)
        assertEquals("com.example.notes", readOnlyTask.targetPackage)
        assertEquals(ManagedActionKind.CROSS_APP_LOOKUP, readOnlyTask.actionKind)

        val whitelisted = orchestrator.submit(request(kind = ManagedActionKind.SEND_MESSAGE, pkg = allowedPackage))
        assertTrue(whitelisted.accepted)
        assertNotNull(whitelisted.taskId)
        assertEquals(ManagedGateDecision.ALLOW, whitelisted.decision)
        assertEquals(ManagedGateReason.ALLOWED_WHITELISTED, whitelisted.reason)

        val packageNotWhitelisted = orchestrator.submit(
            request(kind = ManagedActionKind.SEND_MESSAGE, pkg = "com.example.other"),
        )
        assertFalse(packageNotWhitelisted.accepted)
        assertTrue(packageNotWhitelisted.requiresHumanApproval)
        assertEquals(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, packageNotWhitelisted.decision)
        assertEquals(ManagedGateReason.PACKAGE_NOT_IN_WHITELIST, packageNotWhitelisted.reason)
        assertNull(packageNotWhitelisted.taskId)

        val prohibited = orchestrator.submit(
            request(kind = ManagedActionKind.PAYMENT_TRANSFER, pkg = allowedPackage),
        )
        assertFalse(prohibited.accepted)
        assertEquals(ManagedGateDecision.DENY, prohibited.decision)
        assertEquals(ManagedGateReason.PROHIBITED_ACTION_KIND, prohibited.reason)

        val financial = orchestrator.submit(
            request(kind = ManagedActionKind.NOTIFICATION_TRIAGE, pkg = "com.tencent.mm"),
        )
        assertFalse(financial.accepted)
        assertEquals(ManagedGateDecision.DENY, financial.decision)
        assertEquals(ManagedGateReason.PROHIBITED_FINANCIAL_APP, financial.reason)

        assertEquals(2, store.countTasks())
        assertEquals(2, orchestrator.snapshot().queuedCount)
        val events = store.auditEvents()
        assertEquals(2, events.count { it == ManagedAuditEventType.TASK_QUEUED })
        assertEquals(1, events.count { it == ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED })
        assertEquals(2, events.count { it == ManagedAuditEventType.TASK_BLOCKED })
        assertTrue(events.contains(ManagedAuditEventType.CONFIG_CHANGED))
        val blocked = store.listAudit(1000).filter { it.eventType == ManagedAuditEventType.TASK_BLOCKED }
        assertTrue(blocked.any { it.reasonCode == ManagedGateReason.PROHIBITED_ACTION_KIND.name })
        assertTrue(blocked.any { it.reasonCode == ManagedGateReason.PROHIBITED_FINANCIAL_APP.name })
    }

    @Test
    fun `drain executes due tasks serially in scheduled order with visible running state`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val executed = mutableListOf<String>()
        var midDrainSnapshot: ManagedOrchestratorSnapshot? = null
        lateinit var orchestratorRef: ManagedPhoneOrchestrator
        orchestratorRef = orchestrator(
            bus = bus,
            store = store,
            nowMs = { now },
            executor = ManagedTaskExecutor { task, stepIndex ->
                executed += "${task.taskId}@$stepIndex"
                if (executed.size == 1) {
                    midDrainSnapshot = orchestratorRef.snapshot()
                }
                ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
            },
        )
        track(orchestratorRef)
        orchestratorRef.applyConfig(activeConfig())

        val firstId = orchestratorRef.submit(request(scheduledAtMs = baseNow)).taskId!!
        val secondId = orchestratorRef.submit(request(scheduledAtMs = baseNow - 500L)).taskId!!
        val thirdId = orchestratorRef.submit(request(scheduledAtMs = baseNow)).taskId!!

        val report = orchestratorRef.drain()
        assertEquals(3, report.processedTasks)
        assertEquals(3, report.completedTasks)
        assertEquals(0, report.failedTasks)
        assertFalse(report.yielded)
        assertNull(report.blockedReason)
        assertEquals(listOf("$secondId@0", "$firstId@0", "$thirdId@0"), executed)

        val mid = midDrainSnapshot!!
        assertEquals(secondId, mid.runningTaskId)
        assertEquals(2, mid.queuedCount)
        assertEquals(0, mid.completedCount)

        for (taskId in listOf(firstId, secondId, thirdId)) {
            val task = store.getTask(taskId)!!
            assertEquals(ManagedTaskStatus.COMPLETED, task.status)
            assertEquals(1, task.attempts)
            assertEquals(0, task.tokensUsed)
            assertNull(task.errorCode)
            assertTrue(task.updatedAtMs >= baseNow)
        }
        val events = store.auditEvents()
        assertEquals(3, events.count { it == ManagedAuditEventType.TASK_QUEUED })
        assertEquals(3, events.count { it == ManagedAuditEventType.TASK_STARTED })
        assertEquals(3, events.count { it == ManagedAuditEventType.TASK_COMPLETED })
        val finalSnapshot = orchestratorRef.snapshot()
        assertEquals(3, finalSnapshot.completedCount)
        assertEquals(0, finalSnapshot.failedCount)
        assertEquals(0, finalSnapshot.queuedCount)
        assertNull(finalSnapshot.runningTaskId)
        assertEquals(0, finalSnapshot.consecutiveFailures)
    }

    @Test
    fun `multi-step task moves in progress to completed with attempts and token totals`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val seenSteps = mutableListOf<Int>()
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, stepIndex ->
                    seenSteps += stepIndex
                    when (stepIndex) {
                        0 -> ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 100)
                        1 -> ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 150)
                        2 -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED, tokensUsed = 50)
                        else -> ManagedStepResult(ManagedStepOutcome.FAILED, reasonCode = "UNEXPECTED_STEP")
                    }
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request(kind = ManagedActionKind.SEND_MESSAGE, pkg = allowedPackage)).taskId!!
        assertEquals(ManagedTaskStatus.QUEUED, store.getTask(taskId)!!.status)

        val report = orchestrator.drain()
        assertEquals(1, report.processedTasks)
        assertEquals(1, report.completedTasks)
        assertEquals(0, report.failedTasks)
        assertEquals(listOf(0, 1, 2), seenSteps)

        val task = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.COMPLETED, task.status)
        assertEquals(3, task.attempts)
        assertEquals(300, task.tokensUsed)
        assertNull(task.errorCode)
        val snapshot = orchestrator.snapshot()
        assertEquals(1, snapshot.completedCount)
        assertEquals(0, snapshot.failedCount)
        assertEquals(1, store.auditEvents().count { it == ManagedAuditEventType.TASK_COMPLETED })
    }

    @Test
    fun `step cap fails a runaway task at the configured limit`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 1)
                },
                maxStepsPerTask = 3,
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request()).taskId!!

        val report = orchestrator.drain()
        assertEquals(3, calls)
        assertEquals(1, report.processedTasks)
        assertEquals(0, report.completedTasks)
        assertEquals(1, report.failedTasks)
        val task = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.FAILED, task.status)
        assertEquals("STEP_CAP_EXCEEDED", task.errorCode)
        assertEquals(3, task.attempts)
        assertEquals(3, task.tokensUsed)
        assertEquals(1, orchestrator.snapshot().failedCount)
        assertEquals(1, orchestrator.snapshot().consecutiveFailures)
    }

    @Test
    fun `token cap stops runaway token usage mid step and between steps`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 60)
                },
                maxTokensPerTask = 100,
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request()).taskId!!

        val report = orchestrator.drain()
        assertEquals(2, calls)
        assertEquals(1, report.failedTasks)
        val task = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.FAILED, task.status)
        assertEquals("TOKEN_CAP_EXCEEDED", task.errorCode)
        assertEquals(2, task.attempts)
        assertEquals(120, task.tokensUsed)

        // Exactly reaching the token cap after IN_PROGRESS fails before the next step.
        val bus2 = EmergencyStopBus()
        val store2 = track(newStore())
        var calls2 = 0
        val orchestrator2 = track(
            orchestrator(
                bus = bus2,
                store = store2,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    calls2 += 1
                    ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 100)
                },
                maxTokensPerTask = 100,
            ),
        )
        orchestrator2.applyConfig(activeConfig())
        val taskId2 = orchestrator2.submit(request()).taskId!!
        val report2 = orchestrator2.drain()
        assertEquals(1, calls2)
        assertEquals(1, report2.failedTasks)
        val task2 = store2.getTask(taskId2)!!
        assertEquals(ManagedTaskStatus.FAILED, task2.status)
        assertEquals("TOKEN_CAP_EXCEEDED", task2.errorCode)
        assertEquals(1, task2.attempts)
        assertEquals(100, task2.tokensUsed)
    }

    @Test
    fun `three consecutive failures open the circuit breaker and reset recovers`() {
        var now = baseNow
        var shouldFail = true
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    if (shouldFail) {
                        ManagedStepResult(ManagedStepOutcome.FAILED, reasonCode = "EXEC_FAIL")
                    } else {
                        ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                    }
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())

        val first = orchestrator.submit(request()).taskId!!
        val drain1 = orchestrator.drain()
        assertEquals(1, drain1.failedTasks)
        assertEquals(1, orchestrator.snapshot().consecutiveFailures)
        assertFalse(orchestrator.snapshot().circuitBreakerOpen)
        assertEquals("EXEC_FAIL", store.getTask(first)!!.errorCode)

        val second = orchestrator.submit(request()).taskId!!
        val drain2 = orchestrator.drain()
        assertEquals(1, drain2.failedTasks)
        assertEquals(2, orchestrator.snapshot().consecutiveFailures)
        assertFalse(orchestrator.snapshot().circuitBreakerOpen)
        assertEquals(ManagedTaskStatus.FAILED, store.getTask(second)!!.status)

        val third = orchestrator.submit(request()).taskId!!
        val drain3 = orchestrator.drain()
        assertEquals(1, drain3.failedTasks)
        assertEquals(ManagedGateReason.CIRCUIT_BREAKER_OPEN, drain3.blockedReason)
        val tripped = orchestrator.snapshot()
        assertEquals(3, tripped.consecutiveFailures)
        assertTrue(tripped.circuitBreakerOpen)
        assertEquals(ManagedGateReason.CIRCUIT_BREAKER_OPEN, tripped.lastReason)
        assertEquals(ManagedTaskStatus.FAILED, store.getTask(third)!!.status)
        assertEquals(1, store.auditEvents().count { it == ManagedAuditEventType.CIRCUIT_BREAKER_OPEN })

        val blockedSubmit = orchestrator.submit(request())
        assertFalse(blockedSubmit.accepted)
        assertEquals(ManagedGateDecision.DENY, blockedSubmit.decision)
        assertEquals(ManagedGateReason.CIRCUIT_BREAKER_OPEN, blockedSubmit.reason)

        orchestrator.resetCircuitBreaker()
        val reset = orchestrator.snapshot()
        assertEquals(0, reset.consecutiveFailures)
        assertFalse(reset.circuitBreakerOpen)
        assertNull(reset.lastReason)
        assertEquals(1, store.auditEvents().count { it == ManagedAuditEventType.CIRCUIT_BREAKER_RESET })

        // Repeating reset with a clean breaker does not append another audit row.
        orchestrator.resetCircuitBreaker()
        assertEquals(1, store.auditEvents().count { it == ManagedAuditEventType.CIRCUIT_BREAKER_RESET })

        shouldFail = false
        val recovered = orchestrator.submit(request())
        assertTrue(recovered.accepted)
        val drain4 = orchestrator.drain()
        assertEquals(1, drain4.completedTasks)
        assertEquals(0, drainedFailures(drain4))
        val finalSnapshot = orchestrator.snapshot()
        assertEquals(0, finalSnapshot.consecutiveFailures)
        assertFalse(finalSnapshot.circuitBreakerOpen)
        assertEquals(ManagedTaskStatus.COMPLETED, store.getTask(recovered.taskId!!)!!.status)
        assertTrue(existsSucceededTask(store))
    }

    private fun drainedFailures(report: ManagedDrainReport): Int = report.failedTasks

    private fun existsSucceededTask(store: ManagedPhoneStore): Boolean =
        store.listTasks(limit = 100).any { it.status == ManagedTaskStatus.COMPLETED }

    @Test
    fun `a successful task resets the consecutive failure counter`() {
        var now = baseNow
        var shouldFail = true
        val bus = EmergencyStopBus()
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = null,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    if (shouldFail) ManagedStepResult(ManagedStepOutcome.FAILED, reasonCode = "EXEC_FAIL")
                    else ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        orchestrator.submit(request())
        orchestrator.drain()
        orchestrator.submit(request())
        orchestrator.drain()
        assertEquals(2, orchestrator.snapshot().consecutiveFailures)

        shouldFail = false
        orchestrator.submit(request())
        orchestrator.drain()
        assertEquals(0, orchestrator.snapshot().consecutiveFailures)
        assertEquals(1, orchestrator.snapshot().completedCount)

        // A later failure starts a fresh streak instead of tripping immediately.
        shouldFail = true
        orchestrator.submit(request())
        orchestrator.drain()
        assertEquals(1, orchestrator.snapshot().consecutiveFailures)
        assertFalse(orchestrator.snapshot().circuitBreakerOpen)
    }

    @Test
    fun `emergency stop kill hook interrupts an active step and clears queued tasks`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val executed = mutableListOf<String>()
        var killedOnce = false
        lateinit var firstId: String
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { task, stepIndex ->
                    executed += "${task.taskId}@$stepIndex"
                    if (!killedOnce && task.taskId == firstId) {
                        killedOnce = true
                        bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                        ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 7)
                    } else {
                        ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                    }
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        firstId = orchestrator.submit(request()).taskId!!
        val secondId = orchestrator.submit(request()).taskId!!
        assertEquals(2, orchestrator.snapshot().queuedCount)

        val report = orchestrator.drain()
        assertFalse(report.yielded)
        assertEquals(ManagedGateReason.ESTOP_KILLED, report.blockedReason)
        assertEquals(listOf("$firstId@0"), executed)
        assertTrue(bus.isKilled())
        assertEquals(EmergencyStopSource.FLOATING_PILL, bus.snapshot().source)

        val firstTask = store.getTask(firstId)!!
        assertEquals(ManagedTaskStatus.STOPPED, firstTask.status)
        assertEquals("ESTOP_KILLED", firstTask.errorCode)
        assertEquals(1, firstTask.attempts)
        assertEquals(7, firstTask.tokensUsed)
        val secondTask = store.getTask(secondId)!!
        assertEquals(ManagedTaskStatus.STOPPED, secondTask.status)
        assertEquals("ESTOP_KILLED", secondTask.errorCode)
        assertEquals(0, secondTask.attempts)

        val stoppedSnapshot = orchestrator.snapshot()
        assertTrue(stoppedSnapshot.emergencyStopped)
        assertEquals(0, stoppedSnapshot.queuedCount)
        assertNull(stoppedSnapshot.runningTaskId)
        assertEquals(ManagedGateReason.ESTOP_KILLED, stoppedSnapshot.lastReason)
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, stoppedSnapshot.humanTakeoverState)

        val blockedSubmit = orchestrator.submit(request())
        assertFalse(blockedSubmit.accepted)
        assertEquals(ManagedGateDecision.DENY, blockedSubmit.decision)
        assertEquals(ManagedGateReason.ESTOP_KILLED, blockedSubmit.reason)
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, orchestrator.onExplicitHandover("交给你办"))

        bus.reset()
        val resetSnapshot = orchestrator.snapshot()
        assertFalse(resetSnapshot.emergencyStopped)
        assertEquals(HumanTakeoverState.READY_FOR_AI, resetSnapshot.humanTakeoverState)
        val recovered = orchestrator.submit(request())
        assertTrue(recovered.accepted)
        val drain2 = orchestrator.drain()
        assertEquals(1, drain2.completedTasks)
        assertEquals(ManagedTaskStatus.COMPLETED, store.getTask(recovered.taskId!!)!!.status)
    }

    @Test
    fun `emergency stop and exit turns managed mode off and kills the bus`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val queuedId = orchestrator.submit(request(scheduledAtMs = baseNow + 5_000L)).taskId!!
        assertEquals(1, orchestrator.snapshot().queuedCount)

        orchestrator.emergencyStopAndExit()

        assertTrue(bus.isKilled())
        assertEquals(EmergencyStopSource.ACTIVITY_BUTTON, bus.snapshot().source)
        val snapshot = orchestrator.snapshot()
        assertEquals(ManagedPhoneTier.OFF, snapshot.tier)
        assertEquals(0L, snapshot.expiresAtMs)
        assertTrue(snapshot.emergencyStopped)
        assertEquals(0, snapshot.queuedCount)
        assertNull(snapshot.runningTaskId)
        assertEquals(ManagedGateReason.ESTOP_KILLED, snapshot.lastReason)
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, snapshot.humanTakeoverState)

        val task = store.getTask(queuedId)!!
        assertEquals(ManagedTaskStatus.STOPPED, task.status)
        assertEquals("ESTOP_KILLED", task.errorCode)
        val events = store.auditEvents()
        assertTrue(events.contains(ManagedAuditEventType.EMERGENCY_STOP))
        val emergencyAudit = store.listAudit(1000).first { it.eventType == ManagedAuditEventType.EMERGENCY_STOP }
        assertEquals(ManagedGateReason.ESTOP_KILLED.name, emergencyAudit.reasonCode)

        val blockedSubmit = orchestrator.submit(request())
        assertFalse(blockedSubmit.accepted)
        assertEquals(ManagedGateReason.ESTOP_KILLED, blockedSubmit.reason)
    }

    @Test
    fun `session ttl expiry stops queued and mid-flight tasks and denies new submissions`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var executorCalls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    executorCalls += 1
                    ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig(expiresAtMs = baseNow + 1_000L))
        val queuedId = orchestrator.submit(request(scheduledAtMs = baseNow + 500L)).taskId!!
        val earlyDrain = orchestrator.drain()
        assertEquals(0, earlyDrain.processedTasks)
        assertNull(earlyDrain.blockedReason)
        assertEquals(1, orchestrator.snapshot().queuedCount)
        assertEquals(0, executorCalls)

        now = baseNow + 1_000L
        val expiredDrain = orchestrator.drain()
        assertEquals(0, executorCalls)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, expiredDrain.blockedReason)
        val queuedTask = store.getTask(queuedId)!!
        assertEquals(ManagedTaskStatus.STOPPED, queuedTask.status)
        assertEquals("SESSION_EXPIRED", queuedTask.errorCode)
        val snapshot = orchestrator.snapshot()
        assertTrue(snapshot.sessionExpired)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, snapshot.lastReason)
        assertEquals(0, snapshot.queuedCount)
        assertTrue(store.auditEvents().contains(ManagedAuditEventType.SESSION_EXPIRED))

        val denied = orchestrator.submit(request())
        assertFalse(denied.accepted)
        assertEquals(ManagedGateDecision.DENY, denied.decision)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, denied.reason)

        // Mid-flight expiry: the executor advances the clock past expiry and no second step runs.
        now = baseNow
        val store2 = track(newStore())
        val seenSteps = mutableListOf<Int>()
        val orchestrator2 = track(
            orchestrator(
                bus = EmergencyStopBus(),
                store = store2,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, stepIndex ->
                    seenSteps += stepIndex
                    if (stepIndex == 0) {
                        now = baseNow + 2_000L
                        ManagedStepResult(ManagedStepOutcome.IN_PROGRESS)
                    } else {
                        error("step after expiry must not run")
                    }
                },
            ),
        )
        orchestrator2.applyConfig(activeConfig(expiresAtMs = baseNow + 1_000L))
        val runningId = orchestrator2.submit(request()).taskId!!
        val midFlight = orchestrator2.drain()
        assertEquals(listOf(0), seenSteps)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, midFlight.blockedReason)
        val stopped = store2.getTask(runningId)!!
        assertEquals(ManagedTaskStatus.STOPPED, stopped.status)
        assertEquals("SESSION_EXPIRED", stopped.errorCode)

        // A zero/negative expiry on an active config is treated as already expired.
        val store3 = track(newStore())
        val orchestrator3 = track(
            orchestrator(
                bus = EmergencyStopBus(),
                store = store3,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        val applied = orchestrator3.applyConfig(activeConfig(expiresAtMs = 0L))
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, applied.tier)
        assertTrue(orchestrator3.snapshot().sessionExpired)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, orchestrator3.snapshot().lastReason)
        assertEquals(ManagedGateReason.SESSION_EXPIRED, orchestrator3.submit(request()).reason)
    }

    @Test
    fun `human touch yields active task and resumes after grace or explicit handover`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val guard = HumanTakeoverGuard(nowMs = { now })
        val seenSteps = mutableListOf<Int>()
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                guard = guard,
                executor = ManagedTaskExecutor { _, stepIndex ->
                    seenSteps += stepIndex
                    if (stepIndex == 0) {
                        ManagedStepResult(ManagedStepOutcome.IN_PROGRESS, tokensUsed = 12)
                    } else {
                        ManagedStepResult(ManagedStepOutcome.SUCCEEDED, tokensUsed = 3)
                    }
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val firstId = orchestrator.submit(request()).taskId!!

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.onUserTouch())
        val yieldDrain = orchestrator.drain()
        assertTrue(yieldDrain.yielded)
        assertTrue(seenSteps.isEmpty())
        val yieldedTask = store.getTask(firstId)!!
        assertEquals(ManagedTaskStatus.YIELDED, yieldedTask.status)
        assertNull(yieldedTask.errorCode)
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.snapshot().humanTakeoverState)
        val yieldAudits = store.listAudit(1000).filter { it.eventType == ManagedAuditEventType.YIELDED_TO_HUMAN }
        assertEquals(1, yieldAudits.size)
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE.name, yieldAudits.single().reasonCode)

        now += 14_999L
        val stillYielded = orchestrator.drain()
        assertTrue(stillYielded.yielded)
        assertTrue(seenSteps.isEmpty())
        assertEquals(1, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.YIELDED_TO_HUMAN })

        now += 1L
        val resumed = orchestrator.drain()
        assertEquals(1, resumed.completedTasks)
        assertEquals(0, resumed.failedTasks)
        assertEquals(listOf(0, 1), seenSteps)
        val completed = store.getTask(firstId)!!
        assertEquals(ManagedTaskStatus.COMPLETED, completed.status)
        assertEquals(2, completed.attempts)
        assertEquals(15, completed.tokensUsed)
        assertEquals(HumanTakeoverState.READY_FOR_AI, orchestrator.snapshot().humanTakeoverState)
        assertEquals(1, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.RESUMED_FROM_YIELD })

        // Explicit handover phrase resumes immediately without waiting for the grace window.
        val secondId = orchestrator.submit(request()).taskId!!
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.onUserTouch())
        val secondYield = orchestrator.drain()
        assertTrue(secondYield.yielded)
        assertEquals(ManagedTaskStatus.YIELDED, store.getTask(secondId)!!.status)

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.onExplicitHandover("还没准备好"))
        assertEquals(0, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.HANDOVER_RECEIVED })

        assertEquals(HumanTakeoverState.READY_FOR_AI, orchestrator.onExplicitHandover("交给你办"))
        assertEquals(1, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.HANDOVER_RECEIVED })
        val handoverDrain = orchestrator.drain()
        assertEquals(1, handoverDrain.completedTasks)
        assertEquals(ManagedTaskStatus.COMPLETED, store.getTask(secondId)!!.status)
        assertEquals(listOf(0, 1, 0, 1), seenSteps)
        assertEquals(2, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.RESUMED_FROM_YIELD })
    }

    @Test
    fun `phone call and secure window yield with priority and cannot be bypassed`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request()).taskId!!

        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, orchestrator.onPhoneCallChanged(true))
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, orchestrator.onSecureWindowChanged(true))
        val callYield = orchestrator.drain()
        assertTrue(callYield.yielded)
        assertEquals(0, calls)
        val yielded = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.YIELDED, yielded.status)
        val yieldAudit = store.listAudit(1000).first { it.eventType == ManagedAuditEventType.YIELDED_TO_HUMAN }
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL.name, yieldAudit.reasonCode)

        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, orchestrator.onExplicitHandover("交给你办"))
        assertTrue(orchestrator.drain().yielded)
        assertEquals(0, calls)

        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, orchestrator.onPhoneCallChanged(false))
        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, orchestrator.onExplicitHandover("交给你办"))
        assertTrue(orchestrator.drain().yielded)
        assertEquals(0, calls)

        assertEquals(HumanTakeoverState.READY_FOR_AI, orchestrator.onSecureWindowChanged(false))
        val resumed = orchestrator.drain()
        assertEquals(1, resumed.completedTasks)
        assertEquals(1, calls)
        val completed = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.COMPLETED, completed.status)
        assertEquals(1, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.YIELDED_TO_HUMAN })
        assertEquals(1, store.listAudit(1000).count { it.eventType == ManagedAuditEventType.RESUMED_FROM_YIELD })
    }

    @Test
    fun `elder care mode forces managed mode off and audits the lock`() {
        var now = baseNow
        var elderCare = false
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                elderCareProvider = { elderCare },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, orchestrator.applyConfig(activeConfig()).tier)
        val queuedId = orchestrator.submit(request(scheduledAtMs = baseNow + 5_000L)).taskId!!

        elderCare = true
        val locked = orchestrator.applyConfig(activeConfig())
        assertEquals(ManagedPhoneTier.OFF, locked.tier)
        assertEquals(0L, locked.expiresAtMs)
        val snapshot = orchestrator.snapshot()
        assertEquals(ManagedPhoneTier.OFF, snapshot.tier)
        assertTrue(snapshot.elderCareLocked)
        assertEquals(ManagedGateReason.ELDER_CARE_LOCKED, snapshot.lastReason)
        assertEquals(0, snapshot.queuedCount)
        val stopped = store.getTask(queuedId)!!
        assertEquals(ManagedTaskStatus.STOPPED, stopped.status)
        assertEquals("TIER_OFF", stopped.errorCode)

        val events = store.auditEvents()
        assertTrue(events.contains(ManagedAuditEventType.ELDER_CARE_LOCKED))
        val elderAudit = store.listAudit(1000).first { it.eventType == ManagedAuditEventType.ELDER_CARE_LOCKED }
        assertEquals(ManagedGateReason.ELDER_CARE_LOCKED.name, elderAudit.reasonCode)

        val denied = orchestrator.submit(request())
        assertFalse(denied.accepted)
        assertEquals(ManagedGateDecision.DENY, denied.decision)
        assertEquals(ManagedGateReason.ELDER_CARE_LOCKED, denied.reason)

        elderCare = false
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, orchestrator.applyConfig(activeConfig()).tier)
        val accepted = orchestrator.submit(request())
        assertTrue(accepted.accepted)
        assertFalse(orchestrator.snapshot().elderCareLocked)
    }

    @Test
    fun `elder care flip during a queued drain stops tasks without executing`() {
        var now = baseNow
        var elderCare = false
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                elderCareProvider = { elderCare },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request(scheduledAtMs = baseNow + 1_000L)).taskId!!
        elderCare = true
        val report = orchestrator.drain()
        assertEquals(ManagedGateReason.ELDER_CARE_LOCKED, report.blockedReason)
        assertEquals(0, calls)
        val task = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.STOPPED, task.status)
        assertEquals("ELDER_CARE_LOCKED", task.errorCode)
        assertEquals(ManagedGateReason.ELDER_CARE_LOCKED, orchestrator.snapshot().lastReason)
    }

    @Test
    fun `gate one taint lock denies submissions and stops queued work`() {
        var now = baseNow
        var taint = false
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                taintLockedProvider = { taint },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val queuedId = orchestrator.submit(request(scheduledAtMs = baseNow + 1_000L)).taskId!!
        assertTrue(orchestrator.submit(request(kind = ManagedActionKind.NOTIFICATION_TRIAGE)).accepted)

        taint = true
        val denied = orchestrator.submit(request(kind = ManagedActionKind.NOTIFICATION_TRIAGE))
        assertFalse(denied.accepted)
        assertEquals(ManagedGateDecision.DENY, denied.decision)
        assertEquals(ManagedGateReason.GATE1_TAINT_LOCKED, denied.reason)
        val snapshot = orchestrator.snapshot()
        assertTrue(snapshot.taintLocked)
        assertEquals(ManagedGateReason.GATE1_TAINT_LOCKED, snapshot.lastReason)

        val drain = orchestrator.drain()
        assertEquals(0, calls)
        assertEquals(ManagedGateReason.GATE1_TAINT_LOCKED, drain.blockedReason)
        val stopped = store.getTask(queuedId)!!
        assertEquals(ManagedTaskStatus.STOPPED, stopped.status)
        assertEquals("GATE1_TAINT_LOCKED", stopped.errorCode)
        assertEquals(0, orchestrator.snapshot().queuedCount)
    }

    @Test
    fun `switching tier off clears the queue and is idempotently audited`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val queuedId = orchestrator.submit(request(scheduledAtMs = baseNow + 5_000L)).taskId!!
        assertEquals(1, orchestrator.snapshot().queuedCount)

        val off = orchestrator.applyConfig(ManagedPhoneConfig.SAFE_DEFAULT)
        assertEquals(ManagedPhoneTier.OFF, off.tier)
        assertEquals(0L, off.expiresAtMs)
        assertEquals(0, orchestrator.snapshot().queuedCount)
        val stopped = store.getTask(queuedId)!!
        assertEquals(ManagedTaskStatus.STOPPED, stopped.status)
        assertEquals("TIER_OFF", stopped.errorCode)

        val denied = orchestrator.submit(request())
        assertFalse(denied.accepted)
        assertEquals(ManagedGateDecision.DENY, denied.decision)
        assertEquals(ManagedGateReason.TIER_OFF, denied.reason)

        val configChanges = store.auditEvents().count { it == ManagedAuditEventType.CONFIG_CHANGED }
        assertEquals(2, configChanges)
        orchestrator.applyConfig(ManagedPhoneConfig.SAFE_DEFAULT)
        assertEquals(configChanges, store.auditEvents().count { it == ManagedAuditEventType.CONFIG_CHANGED })
    }

    @Test
    fun `per-step gate recheck requires human approval when whitelist shrinks mid-flight`() {
        var now = baseNow
        val bus = EmergencyStopBus()
        val store = track(newStore())
        var calls = 0
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { now },
                executor = ManagedTaskExecutor { _, _ ->
                    calls += 1
                    ManagedStepResult(ManagedStepOutcome.SUCCEEDED)
                },
            ),
        )
        orchestrator.applyConfig(activeConfig())
        val taskId = orchestrator.submit(request()).taskId!!

        orchestrator.applyConfig(activeConfig(allowedActions = emptySet()))
        val report = orchestrator.drain()
        assertEquals(0, calls)
        assertEquals(1, report.processedTasks)
        assertEquals(0, report.completedTasks)
        assertEquals(0, report.failedTasks)
        val task = store.getTask(taskId)!!
        assertEquals(ManagedTaskStatus.NEEDS_HUMAN_APPROVAL, task.status)
        assertEquals("ACTION_NOT_IN_WHITELIST", task.errorCode)
        assertEquals(0, task.attempts)
        assertEquals(ManagedGateReason.ACTION_NOT_IN_WHITELIST, orchestrator.snapshot().lastReason)
        val approvalAudits = store.listAudit(1000).filter { it.eventType == ManagedAuditEventType.HUMAN_APPROVAL_REQUIRED }
        assertTrue(approvalAudits.any { it.taskId == taskId && it.reasonCode == "ACTION_NOT_IN_WHITELIST" })
    }

    @Test
    fun `store persists only structured rows and drops untrusted free text`() {
        val jdbc = JdbcSqliteStore.openUrl("jdbc:sqlite::memory:")
        val store = track(ManagedPhoneStore(jdbc))

        val task = ManagedTaskRecord(
            taskId = "task-1",
            createdAtMs = 100L,
            updatedAtMs = 200L,
            scheduledAtMs = 150L,
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            actionKind = ManagedActionKind.SEND_MESSAGE,
            targetPackage = "com.example.chat",
            status = ManagedTaskStatus.QUEUED,
        )
        assertTrue(store.insertTask(task))
        assertEquals(task, store.getTask("task-1"))
        assertFalse(store.insertTask(task.copy(taskId = "bad task id!")))
        assertFalse(store.insertTask(task.copy(taskId = "task-2", targetPackage = "bad package!")))
        assertFalse(store.insertTask(task.copy(taskId = "验证码 123456")))
        assertEquals(1, store.countTasks())

        assertTrue(store.updateTask("task-1", ManagedTaskStatus.RUNNING, 300L, 1, 42, "SAFE_CODE"))
        val running = store.getTask("task-1")!!
        assertEquals(ManagedTaskStatus.RUNNING, running.status)
        assertEquals(300L, running.updatedAtMs)
        assertEquals(1, running.attempts)
        assertEquals(42, running.tokensUsed)
        assertEquals("SAFE_CODE", running.errorCode)
        assertFalse(store.updateTask("missing", ManagedTaskStatus.FAILED, 1L, 0, 0, null))
        assertFalse(store.updateTask("bad id!", ManagedTaskStatus.FAILED, 1L, 0, 0, null))

        assertTrue(store.updateTask("task-1", ManagedTaskStatus.FAILED, 400L, 2, 43, "验证码 123456"))
        val failed = store.getTask("task-1")!!
        assertEquals(ManagedTaskStatus.FAILED, failed.status)
        assertNull(failed.errorCode)
        assertEquals(43, failed.tokensUsed)
        assertNull(store.getTask("missing"))
        assertNull(store.getTask("bad id!"))
        assertTrue(store.listTasks(limit = 0).isEmpty())

        val auditId = store.appendAudit(
            ManagedAuditRecord(
                timestampMs = 123L,
                eventType = ManagedAuditEventType.TASK_QUEUED,
                tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                taskId = "task-1",
                actionKind = ManagedActionKind.SEND_MESSAGE,
                targetPackage = "com.example.chat",
                reasonCode = "ALLOWED_WHITELISTED",
            ),
        )
        assertTrue(auditId > 0L)
        val audit = store.listAudit().single()
        assertEquals(auditId, audit.id)
        assertEquals(123L, audit.timestampMs)
        assertEquals(ManagedAuditEventType.TASK_QUEUED, audit.eventType)
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, audit.tier)
        assertEquals("task-1", audit.taskId)
        assertEquals(ManagedActionKind.SEND_MESSAGE, audit.actionKind)
        assertEquals("com.example.chat", audit.targetPackage)
        assertEquals("ALLOWED_WHITELISTED", audit.reasonCode)

        store.appendAudit(
            ManagedAuditRecord(
                timestampMs = 124L,
                eventType = ManagedAuditEventType.TASK_BLOCKED,
                tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                taskId = "验证码 123456",
                actionKind = null,
                targetPackage = "com.bad package!",
                reasonCode = "短信验证码 998877",
            ),
        )
        val sanitized = store.listAudit().first()
        assertEquals(ManagedAuditEventType.TASK_BLOCKED, sanitized.eventType)
        assertNull(sanitized.taskId)
        assertNull(sanitized.targetPackage)
        assertNull(sanitized.reasonCode)
        assertTrue(store.listAudit(limit = 0).isEmpty())

        val taskColumns = jdbc.transaction {
            query("PRAGMA table_info(managed_tasks)")
        }.map { it["name"] as String }.toSet()
        assertEquals(
            setOf(
                "task_id",
                "created_at_ms",
                "updated_at_ms",
                "scheduled_at_ms",
                "tier",
                "action_kind",
                "target_package",
                "status",
                "attempts",
                "tokens_used",
                "error_code",
            ),
            taskColumns,
        )
        val auditColumns = jdbc.transaction {
            query("PRAGMA table_info(managed_audit_log)")
        }.map { it["name"] as String }.toSet()
        assertEquals(
            setOf(
                "id",
                "timestamp_ms",
                "event_type",
                "tier",
                "task_id",
                "action_kind",
                "target_package",
                "reason_code",
            ),
            auditColumns,
        )
        val forbidden = listOf("title", "body", "raw", "content", "message", "text", "payload", "notification")
        for (column in taskColumns + auditColumns) {
            val lower = column.lowercase()
            assertTrue(forbidden.none { lower.contains(it) }, "unexpected free-text column: $column")
        }

        store.clearAll()
        assertEquals(0, store.countTasks())
        assertEquals(0, store.countAudit())
    }

    @Test
    fun `store enforces bounded retention at sixty tasks and four hundred audit rows`() {
        assertEquals(60, ManagedPhoneStore.DEFAULT_MAX_TASKS)
        assertEquals(400, ManagedPhoneStore.DEFAULT_MAX_AUDIT_ROWS)
        assertEquals("managed-phone.db", ManagedPhoneStore.DB_NAME)
        assertEquals("managed_tasks", ManagedPhoneStore.TABLE_TASKS)
        assertEquals("managed_audit_log", ManagedPhoneStore.TABLE_AUDIT)

        val jdbc = JdbcSqliteStore.openUrl("jdbc:sqlite::memory:")
        val store = track(ManagedPhoneStore(jdbc))

        for (index in 1..65) {
            assertTrue(
                store.insertTask(
                    ManagedTaskRecord(
                        taskId = "task-$index",
                        createdAtMs = index.toLong(),
                        updatedAtMs = index.toLong(),
                        scheduledAtMs = index.toLong(),
                        tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                        actionKind = ManagedActionKind.NOTIFICATION_TRIAGE,
                        targetPackage = "com.example.app",
                        status = ManagedTaskStatus.QUEUED,
                    ),
                ),
            )
        }
        assertEquals(60, store.countTasks())
        val taskIds = store.listTasks(limit = 100).map { it.taskId }.toSet()
        assertEquals(60, taskIds.size)
        assertFalse(taskIds.contains("task-1"))
        assertFalse(taskIds.contains("task-5"))
        assertTrue(taskIds.contains("task-6"))
        assertTrue(taskIds.contains("task-65"))

        for (index in 1..405) {
            assertTrue(
                store.appendAudit(
                    ManagedAuditRecord(
                        timestampMs = index.toLong(),
                        eventType = ManagedAuditEventType.NOTIFICATION_TRIAGED,
                        tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                        reasonCode = "R$index",
                    ),
                ) > 0L,
            )
        }
        assertEquals(400, store.countAudit())
        val audits = store.listAudit(limit = 1000)
        assertEquals(400, audits.size)
        assertEquals(405L, audits.first().timestampMs)
        assertEquals(6L, audits.last().timestampMs)
        assertTrue(audits.none { it.timestampMs <= 5L })

        assertEquals(0, store.prune())
        assertThrows(IllegalArgumentException::class.java) {
            ManagedPhoneStore(JdbcSqliteStore.openUrl("jdbc:sqlite::memory:"), maxTasks = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            ManagedPhoneStore(JdbcSqliteStore.openUrl("jdbc:sqlite::memory:"), maxAuditRows = 0)
        }
    }

    @Test
    fun `sanitize code allow-list accepts only structured codes`() {
        assertEquals("ABC_123.abc:xyz-1", ManagedPhoneStore.sanitizeCode("  ABC_123.abc:xyz-1  "))
        assertNull(ManagedPhoneStore.sanitizeCode(null))
        assertNull(ManagedPhoneStore.sanitizeCode(""))
        assertNull(ManagedPhoneStore.sanitizeCode("   "))
        assertNull(ManagedPhoneStore.sanitizeCode("验证码 123456"))
        assertNull(ManagedPhoneStore.sanitizeCode("has space"))
        assertNull(ManagedPhoneStore.sanitizeCode("semi;colon"))
        assertNull(ManagedPhoneStore.sanitizeCode("a".repeat(49)))
        assertEquals("a".repeat(48), ManagedPhoneStore.sanitizeCode("a".repeat(48)))
    }

    @Test
    fun `prefs store round trips normalized config through shared preferences`() {
        assertEquals("mars_managed_phone", ManagedPhonePrefsStore.PREFS_NAME)
        assertEquals("mars_experience", ManagedPhonePrefsStore.EXPERIENCE_PREFS_NAME)

        val values = mutableMapOf<String, Any?>()
        val loader = SharedPreferences::class.java.classLoader
        val editor = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences.Editor::class.java)) { proxy, method, args ->
            when (method.name) {
                "putString" -> {
                    values[args[0] as String] = args[1] as String?
                    proxy
                }
                "putLong" -> {
                    values[args[0] as String] = args[1] as Long?
                    proxy
                }
                "putStringSet" -> {
                    values[args[0] as String] = (args[1] as? Set<*>)?.filterIsInstance<String>()?.toSet()
                    proxy
                }
                "apply" -> null
                else -> error(method.name)
            }
        } as SharedPreferences.Editor
        val prefs = Proxy.newProxyInstance(loader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
            when (method.name) {
                "getString" -> values[args[0] as String] as? String ?: args[1]
                "getLong" -> values[args[0] as String] as? Long ?: args[1]
                "getStringSet" -> values[args[0] as String] as? Set<String> ?: args[1]
                else -> error(method.name)
            }
        } as SharedPreferences

        val defaults = ManagedPhonePrefsStore.readFrom(prefs)
        assertEquals(ManagedPhoneTier.OFF, defaults.tier)
        assertEquals(0L, defaults.expiresAtMs)
        assertTrue(defaults.allowedPackages.isEmpty())
        assertTrue(defaults.allowedActions.isEmpty())

        val raw = ManagedPhoneConfig(
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            expiresAtMs = activeExpires,
            allowedPackages = setOf(" $allowedPackage ", "bad package", "com.example.todo"),
            allowedActions = setOf(
                ManagedActionKind.SEND_MESSAGE,
                ManagedActionKind.PAYMENT_TRANSFER,
                ManagedActionKind.NOTIFICATION_TRIAGE,
                ManagedActionKind.SUBMIT_ORDER,
            ),
        )
        ManagedPhonePrefsStore.writeTo(editor, raw).apply()
        assertEquals("L1_WHITELIST_AGENT", values["tier"])
        assertEquals(activeExpires, values["expires_at_ms"])
        assertEquals(setOf(allowedPackage, "com.example.todo"), values["allowed_packages"])
        assertEquals(setOf("SEND_MESSAGE", "SUBMIT_ORDER"), values["allowed_actions"])
        assertEquals(
            ManagedActionKind.readOnlyKinds.map { it.name }.toSet(),
            values["enabled_read_only_actions"],
        )

        val loaded = ManagedPhonePrefsStore.readFrom(prefs)
        assertEquals(ManagedPhoneTier.L1_WHITELIST_AGENT, loaded.tier)
        assertEquals(activeExpires, loaded.expiresAtMs)
        assertEquals(setOf(allowedPackage, "com.example.todo"), loaded.allowedPackages)
        assertEquals(setOf(ManagedActionKind.SEND_MESSAGE, ManagedActionKind.SUBMIT_ORDER), loaded.allowedActions)
        assertEquals(ManagedActionKind.readOnlyKinds, loaded.enabledReadOnlyActions)

        values["tier"] = "L2_UNLIMITED"
        assertEquals(ManagedPhoneTier.OFF, ManagedPhonePrefsStore.readFrom(prefs).tier)

        values["tier"] = "L0_READ_ONLY_BUTLER"
        values["expires_at_ms"] = -50L
        values["allowed_packages"] = setOf("com.example.chat", "bad package")
        values["allowed_actions"] = setOf("NOT_A_KIND", "FILL_FORM", "OTP_OR_2FA")
        val repaired = ManagedPhonePrefsStore.readFrom(prefs)
        assertEquals(ManagedPhoneTier.L0_READ_ONLY_BUTLER, repaired.tier)
        assertEquals(0L, repaired.expiresAtMs)
        assertEquals(setOf("com.example.chat"), repaired.allowedPackages)
        assertEquals(setOf(ManagedActionKind.FILL_FORM), repaired.allowedActions)
    }

    @Test
    fun `panel state resolver covers all five states with documented thresholds`() {
        assertEquals(ManagedPhonePanelState.EMPTY, ManagedPhonePanelStateResolver.resolve(ManagedPhonePanelSnapshot()))
        assertEquals(
            ManagedPhonePanelState.NORMAL,
            ManagedPhonePanelStateResolver.resolve(ManagedPhonePanelSnapshot(completedCount = 1)),
        )
        assertEquals(
            ManagedPhonePanelState.RUNNING,
            ManagedPhonePanelStateResolver.resolve(ManagedPhonePanelSnapshot(queuedCount = 1)),
        )
        assertEquals(
            ManagedPhonePanelState.RUNNING,
            ManagedPhonePanelStateResolver.resolve(ManagedPhonePanelSnapshot(runningLabel = "发送消息 · chat")),
        )
        assertEquals(
            ManagedPhonePanelState.EXTREME,
            ManagedPhonePanelStateResolver.resolve(
                ManagedPhonePanelSnapshot(lastTriageSummary = "x".repeat(65)),
            ),
        )

        val blockingSnapshots = listOf(
            ManagedPhonePanelSnapshot(emergencyStopped = true),
            ManagedPhonePanelSnapshot(elderCareLocked = true),
            ManagedPhonePanelSnapshot(circuitBreakerOpen = true),
            ManagedPhonePanelSnapshot(sessionExpired = true),
            ManagedPhonePanelSnapshot(taintLocked = true),
            ManagedPhonePanelSnapshot(lastReason = ManagedGateReason.ELDER_CARE_LOCKED),
            ManagedPhonePanelSnapshot(lastReason = ManagedGateReason.ESTOP_KILLED),
            ManagedPhonePanelSnapshot(lastReason = ManagedGateReason.CIRCUIT_BREAKER_OPEN),
            ManagedPhonePanelSnapshot(lastReason = ManagedGateReason.SESSION_EXPIRED),
            ManagedPhonePanelSnapshot(lastReason = ManagedGateReason.GATE1_TAINT_LOCKED),
        )
        for (blocking in blockingSnapshots) {
            assertEquals(ManagedPhonePanelState.BLOCKED, ManagedPhonePanelStateResolver.resolve(blocking))
        }
        assertEquals(
            ManagedPhonePanelState.BLOCKED,
            ManagedPhonePanelStateResolver.resolve(
                ManagedPhonePanelSnapshot(
                    queuedCount = 500,
                    completedCount = 5_000,
                    lastTriageSummary = "x".repeat(200),
                    emergencyStopped = true,
                ),
            ),
        )
        assertEquals(
            ManagedPhonePanelState.RUNNING,
            ManagedPhonePanelStateResolver.resolve(
                ManagedPhonePanelSnapshot(
                    queuedCount = 1,
                    completedCount = 5_000,
                    lastTriageSummary = "x".repeat(200),
                ),
            ),
        )
        assertEquals(
            ManagedPhonePanelState.NORMAL,
            ManagedPhonePanelStateResolver.resolve(
                ManagedPhonePanelSnapshot(
                    queuedCount = 0,
                    completedCount = 999,
                    allowedPackages = (1..12).map { "com.example.app$it" }.toSet(),
                    lastTriageSummary = "x".repeat(64),
                ),
            ),
        )

        assertEquals(99, ManagedPhonePanelStateResolver.EXTREME_QUEUE_THRESHOLD)
        assertEquals(999, ManagedPhonePanelStateResolver.EXTREME_COUNT_THRESHOLD)
        assertEquals(12, ManagedPhonePanelStateResolver.EXTREME_PACKAGE_THRESHOLD)
        assertEquals(64, ManagedPhonePanelStateResolver.EXTREME_TEXT_LENGTH)

        assertFalse(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot()))
        assertTrue(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot(queuedCount = 100)))
        assertTrue(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot(completedCount = 1_000)))
        assertTrue(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot(failedCount = 1_000)))
        assertTrue(
            ManagedPhonePanelStateResolver.isExtreme(
                ManagedPhonePanelSnapshot(allowedPackages = (1..13).map { "com.example.app$it" }.toSet()),
            ),
        )
        assertTrue(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot(lastTriageSummary = "x".repeat(65))))
        assertTrue(ManagedPhonePanelStateResolver.isExtreme(ManagedPhonePanelSnapshot(runningLabel = "x".repeat(65))))
        assertEquals(5, ManagedPhonePanelState.entries.size)
    }

    // ---- Source-level UI / safety spec contract ----

    private fun mainSourceRoot(): File =
        sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)

    private fun readMainSource(relativePath: String): String =
        File(mainSourceRoot(), relativePath).readText()

    private fun assertNoRegex(fileLabel: String, text: String, pattern: Regex) {
        val hits = pattern.findAll(text).map { match ->
            val line = text.substring(0, match.range.first).count { it == '\n' } + 1
            "$fileLabel:$line=${match.value}"
        }.toList()
        assertTrue(hits.isEmpty(), "$fileLabel violates source contract: $hits")
    }

    private val pureBlackWhite = Regex(
        """Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""",
        RegexOption.IGNORE_CASE,
    )
    private val rawColorLiteral = Regex(
        """Color\.(?:parseColor|argb|rgb)|\b0x[0-9a-fA-F]{8}\b|#[0-9a-fA-F]{6,8}\b""",
    )

    @Test
    fun `managed panel view follows visual and motion spec`() {
        val panelPath = "org/mobileagent/v2/app/managed/ManagedPhonePanelView.kt"
        val panel = readMainSource(panelPath)
        for (token in listOf(
            "MarsMatteSurfacePolicy.resolve(",
            "MarsPalette",
            "MarsEstopTokens",
            "MarsType.TABULAR_NUMS",
            "MIN_TOUCH_TARGET_DP",
            "ManagedPhoneCopy.ESTOP_LABEL",
            "ANIMATOR_DURATION_SCALE",
            "MarsMotion.breathingAlpha",
            "MarsLegacyPanelStyler.ripple",
            "MarsDrawables.roundedRect(",
            "MarsShape.CARD_RADIUS_DP",
            "palette.bgSurfaceAlt",
        )) {
            assertTrue(panel.contains(token), "ManagedPhonePanelView.kt is missing $token")
        }
        assertEquals("立即急停并退出托管", ManagedPhoneCopy.ESTOP_LABEL)
        assertEquals(48, org.mobileagent.v2.app.ui.theme.MarsDimens.MIN_TOUCH_TARGET_DP)
        assertFalse(panel.contains("MARS_ATMOSPHERE_GRADIENT"))
        assertFalse(panel.contains("WebView"))
        assertNoRegex(panelPath, panel, pureBlackWhite)
        assertNoRegex(panelPath, panel, rawColorLiteral)
        // Root matte card + one inner summary strip only: no nested card drawables beyond those.
        assertTrue(panel.contains("summaryStrip.background = MarsDrawables.roundedRect("))
    }

    @Test
    fun `dialog controller uses the shared eye-care panel styler`() {
        val path = "org/mobileagent/v2/app/managed/ManagedPhoneDialogController.kt"
        val dialog = readMainSource(path)
        assertTrue(dialog.contains("MarsLegacyPanelStyler.dialogBuilder("))
        assertTrue(dialog.contains("MarsLegacyPanelStyler.showDialog("))
        assertTrue(dialog.contains("MarsLegacyPanelStyler.styleDialog("))
        assertTrue(dialog.contains("setNegativeButton("))
        assertFalse(dialog.contains("AlertDialog.Builder("))
        assertFalse(dialog.contains("WebView"))
        assertNoRegex(path, dialog, pureBlackWhite)
        assertNoRegex(path, dialog, rawColorLiteral)
    }

    @Test
    fun `managed package stays free of logging webview and raw color literals`() {
        val managedDir = File(mainSourceRoot(), "org/mobileagent/v2/app/managed")
        val files = managedDir.listFiles { file -> file.isFile && file.extension == "kt" }
            ?.sortedBy { it.name }
            .orEmpty()
        assertEquals(8, files.size, "expected exactly 8 managed production files")
        assertEquals(
            setOf(
                "ManagedPhoneModels.kt",
                "ManagedPhonePolicy.kt",
                "HumanTakeoverGuard.kt",
                "ManagedNotificationTriageEngine.kt",
                "ManagedPhoneStore.kt",
                "ManagedPhoneOrchestrator.kt",
                "ManagedPhonePanelView.kt",
                "ManagedPhoneDialogController.kt",
            ),
            files.map { it.name }.toSet(),
        )
        for (file in files) {
            val text = file.readText()
            assertFalse(text.contains("android.util.Log"), "${file.name} must not import android.util.Log")
            assertNoRegex("${file.name} log call", text, Regex("""\bLog\.[dviwe]\s*\("""))
            assertFalse(text.contains("WebView"), "${file.name} must not use WebView")
            assertFalse(text.contains("MARS_ATMOSPHERE_GRADIENT"), "${file.name} must not use deprecated gradient")
            assertNoRegex("${file.name} pure bw", text, pureBlackWhite)
            assertNoRegex("${file.name} color literal", text, rawColorLiteral)
        }
    }

    @Test
    fun `thin integration hooks remain present and safe`() {
        val service = readMainSource("org/mobileagent/v2/app/DynamicIslandNotificationListenerService.kt")
        assertTrue(service.contains("ManagedPhoneNotificationBus.dispatch(sanitized)"))
        assertTrue(service.contains("ManagedPhoneNotificationBus"))

        val settings = readMainSource("org/mobileagent/v2/app/SettingsPanelSection.kt")
        assertTrue(settings.contains("ManagedPhoneCopy.ENTRY_TITLE"))
        assertTrue(settings.contains("openManagedPhoneDialog"))
        assertTrue(settings.contains("refreshManagedPhoneRow"))

        val activity = readMainSource("org/mobileagent/v2/app/MainActivity.kt")
        assertTrue(activity.contains("ManagedPhoneUiController.attach("))
        assertTrue(activity.contains("managedPhoneUi?.onUserTouch()"))
        assertTrue(activity.contains("managedPhoneUi?.onResume()"))
        assertTrue(activity.contains("managedPhoneUi?.onPause()"))
        assertTrue(activity.contains("managedPhoneUi?.close()"))
        assertTrue(activity.contains("managedPhoneUi?.applyPalette(palette)"))
    }

    @Test
    fun `copy helpers format bounded user-facing labels`() {
        assertEquals("AI 全托管手机模式", ManagedPhoneCopy.ENTRY_TITLE)
        assertEquals("已过期", ManagedPhoneCopy.formatRemaining(0L))
        assertEquals("已过期", ManagedPhoneCopy.formatRemaining(-10L))
        assertEquals("剩 1m", ManagedPhoneCopy.formatRemaining(1L))
        assertEquals("剩 1m", ManagedPhoneCopy.formatRemaining(60_000L))
        assertEquals("剩 2m", ManagedPhoneCopy.formatRemaining(60_001L))
        assertEquals("剩 1h00m", ManagedPhoneCopy.formatRemaining(3_600_000L))
        assertEquals("剩 2h05m", ManagedPhoneCopy.formatRemaining(7_500_000L))
        assertEquals(ManagedPhoneCopy.OFF_SUMMARY, ManagedPhoneCopy.tierSummary(ManagedPhoneTier.OFF, activeExpires, baseNow))
        assertEquals(
            "L1 白名单代理 · 剩 1m",
            ManagedPhoneCopy.tierSummary(ManagedPhoneTier.L1_WHITELIST_AGENT, baseNow + 60_000L, baseNow),
        )
        assertEquals("", ManagedPhoneCopy.compactBadge(ManagedPhoneTier.OFF, activeExpires, baseNow))
        assertEquals(
            "托管 L0 · 剩 1m",
            ManagedPhoneCopy.compactBadge(ManagedPhoneTier.L0_READ_ONLY_BUTLER, baseNow + 60_000L, baseNow),
        )
        assertEquals("白名单为空（L1 仅可执行只读动作）", ManagedPhoneCopy.whitelistSummary(emptySet(), emptySet()))
        assertEquals(
            "白名单 1 个应用 · 1 个动作",
            ManagedPhoneCopy.whitelistSummary(setOf(allowedPackage), setOf(ManagedActionKind.SEND_MESSAGE)),
        )
        assertEquals("99", ManagedPhoneCopy.countLabel(99))
        assertEquals("99+", ManagedPhoneCopy.countLabel(100))

        val task = ManagedTaskRecord(
            taskId = "t1",
            createdAtMs = 1L,
            updatedAtMs = 2L,
            scheduledAtMs = 1L,
            tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
            actionKind = ManagedActionKind.SEND_MESSAGE,
            targetPackage = allowedPackage,
            status = ManagedTaskStatus.QUEUED,
        )
        assertEquals("发送消息 · chat", task.displayLabel())
    }

    @Test
    fun `starter whitelist presets and action toggles normalize and persist fields`() {
        assertEquals(
            listOf("美团", "淘宝", "高德地图", "日历"),
            ManagedPhonePresets.starterApps.map { it.labelZh },
        )
        assertEquals(
            listOf(
                "com.sankuai.meituan",
                "com.taobao.taobao",
                "com.autonavi.minimap",
                "com.android.calendar",
            ),
            ManagedPhonePresets.starterApps.map { it.packageName },
        )
        assertEquals(
            listOf("整理通知", "跨应用查资料", "加购/选品（支付前停下）", "白名单回复"),
            ManagedPhonePresets.actionToggles.map { it.labelZh },
        )

        val start = activeConfig(tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER, allowedPackages = emptySet(), allowedActions = emptySet())
        val withMeituan = ManagedPhonePresets.togglePackage(start, "com.sankuai.meituan")
        assertTrue("com.sankuai.meituan" in withMeituan.allowedPackages)
        assertFalse("com.sankuai.meituan" in ManagedPhonePresets.togglePackage(withMeituan, "com.sankuai.meituan").allowedPackages)
        assertEquals(withMeituan, ManagedPhonePresets.togglePackage(withMeituan, "com.bank.finance"))

        val toggledOrder = ManagedPhonePresets.toggleAction(withMeituan, ManagedActionKind.SUBMIT_ORDER)
        val replied = ManagedPhonePresets.toggleAction(toggledOrder, ManagedActionKind.SEND_MESSAGE)
        assertTrue(ManagedActionKind.SUBMIT_ORDER in replied.allowedActions)
        assertTrue(ManagedActionKind.SEND_MESSAGE in replied.allowedActions)
        val triageOff = ManagedPhonePresets.toggleAction(replied, ManagedActionKind.NOTIFICATION_TRIAGE)
        assertFalse(ManagedActionKind.NOTIFICATION_TRIAGE in triageOff.enabledReadOnlyActions)
        val restored = ManagedPhonePresets.toggleAction(triageOff, ManagedActionKind.NOTIFICATION_TRIAGE)
        assertTrue(ManagedActionKind.NOTIFICATION_TRIAGE in restored.enabledReadOnlyActions)

        val gateDefault = ManagedPhoneGate.evaluate(
            ManagedPhoneGateState(
                tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
                expiresAtMs = activeExpires,
                nowMs = baseNow,
            ),
            ManagedActionRequest(ManagedActionKind.CROSS_APP_LOOKUP, "com.example.notes"),
        )
        assertEquals(ManagedGateDecision.ALLOW, gateDefault.decision)
        val gateOff = ManagedPhoneGate.evaluate(
            ManagedPhoneGateState(
                tier = ManagedPhoneTier.L0_READ_ONLY_BUTLER,
                expiresAtMs = activeExpires,
                nowMs = baseNow,
                enabledReadOnlyActions = emptySet(),
            ),
            ManagedActionRequest(ManagedActionKind.CROSS_APP_LOOKUP, "com.example.notes"),
        )
        assertEquals(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, gateOff.decision)
    }

    @Test
    fun `duration chips update expires cleanly and selected duration tracks remaining`() {
        val start = activeConfig(expiresAtMs = activeExpires)
        val extended = ManagedPhonePresets.withDuration(start, ManagedPhonePresets.DURATION_2H_MS, baseNow)
        assertEquals(baseNow + ManagedPhonePresets.DURATION_2H_MS, extended.expiresAtMs)
        assertEquals(start.tier, extended.tier)
        assertEquals(start.allowedPackages, extended.allowedPackages)
        assertEquals(start.allowedActions, extended.allowedActions)

        val off = ManagedPhoneConfig()
        assertEquals(off, ManagedPhonePresets.withDuration(off, ManagedPhonePresets.DURATION_2H_MS, baseNow))
        assertEquals(ManagedPhonePresets.DURATION_30M_MS, ManagedPhonePresets.selectedDurationMs(10_000L))
        assertEquals(ManagedPhonePresets.DURATION_2H_MS, ManagedPhonePresets.selectedDurationMs(90L * 60_000L))
        assertEquals(ManagedPhonePresets.DURATION_8H_MS, ManagedPhonePresets.selectedDurationMs(5L * 60L * 60_000L))
    }

    @Test
    fun `snapshot exposes queue labels and handover resumes immediately`() {
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { baseNow },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        orchestrator.applyConfig(
            activeConfig(allowedActions = setOf(ManagedActionKind.SEND_MESSAGE, ManagedActionKind.SUBMIT_ORDER)),
        )
        orchestrator.submit(request(kind = ManagedActionKind.SEND_MESSAGE, scheduledAtMs = baseNow + 60_000L))
        orchestrator.submit(request(kind = ManagedActionKind.SUBMIT_ORDER, scheduledAtMs = baseNow + 120_000L))
        val queued = orchestrator.snapshot()
        assertEquals(2, queued.queuedCount)
        assertEquals(listOf("白名单回复 · chat", "加购/选品（支付前停下） · chat"), queued.queuedTaskLabels)

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.onUserTouch())
        assertEquals(HumanTakeoverState.READY_FOR_AI, orchestrator.onExplicitHandover())
        assertTrue(ManagedPhoneCopy.timelineEntry(
            ManagedAuditRecord(
                timestampMs = baseNow,
                eventType = ManagedAuditEventType.TASK_STARTED,
                tier = ManagedPhoneTier.L1_WHITELIST_AGENT,
                actionKind = ManagedActionKind.SEND_MESSAGE,
                targetPackage = allowedPackage,
            ),
        ).contains("开始办：白名单回复 · chat"))
    }

    @Test
    fun `panel and dialog copy use plain labels and single close affordance`() {
        assertEquals("已关闭", ManagedPhoneTier.OFF.plainLabelZh)
        assertEquals("只看消息", ManagedPhoneTier.L0_READ_ONLY_BUTLER.plainLabelZh)
        assertEquals("白名单代办", ManagedPhoneTier.L1_WHITELIST_AGENT.plainLabelZh)
        assertEquals(ManagedPhoneCopy.OFF_PLAIN_SUMMARY, ManagedPhoneCopy.plainTierSummary(ManagedPhoneTier.OFF, activeExpires, baseNow))
        assertEquals("交给你办", ManagedPhoneCopy.HANDOVER_ACTION)

        val panel = File("src/main/kotlin/org/mobileagent/v2/app/managed/ManagedPhonePanelView.kt").let {
            if (it.isFile) it.readText() else File("app/src/main/kotlin/org/mobileagent/v2/app/managed/ManagedPhonePanelView.kt").readText()
        }
        val dialog = File("src/main/kotlin/org/mobileagent/v2/app/managed/ManagedPhoneDialogController.kt").let {
            if (it.isFile) it.readText() else File("app/src/main/kotlin/org/mobileagent/v2/app/managed/ManagedPhoneDialogController.kt").readText()
        }
        assertTrue(panel.contains("onSelectTier(tier)"))
        assertTrue(panel.contains("onSelectDuration(durationMs)"))
        assertTrue(panel.contains("ManagedPhonePresets.starterApps"))
        assertTrue(panel.contains("ManagedPhonePresets.actionToggles"))
        assertTrue(panel.contains("托管战报"))
        assertTrue(panel.contains("ManagedPhoneCopy.HANDOVER_ACTION"))
        assertTrue(panel.contains("EditText"))
        assertTrue(panel.contains("输入要交给 AI 排队办的事..."))
        assertTrue(panel.contains("加入队列"))
        assertTrue(panel.contains("清空队列"))
        assertTrue(panel.contains("onEnqueueTask"))
        assertTrue(panel.contains("onClearQueue"))
        assertTrue(panel.contains("onCancelTask"))
        assertTrue(panel.contains("TIMELINE_ROWS = 5"))
        assertTrue(panel.contains("MarsEstopTokens.fill(palette)"))
        assertFalse(panel.contains("primaryButton"))
        assertFalse(panel.contains("关闭托管"))
        assertTrue(dialog.contains("setNegativeButton(\"完成\""))
        assertTrue(dialog.contains("onSelectTier = ::selectTier"))
        assertTrue(dialog.contains("onHandover = ::handoverToAi"))
        assertTrue(dialog.contains("onEnqueueTask = ::enqueueTask"))
        assertTrue(dialog.contains("requestExplicitHandover()"))
        assertTrue(dialog.contains("clipToPadding = false"))
        assertTrue(dialog.contains("context.dp(16)"))
        assertTrue(dialog.contains("listAudit(TIMELINE_LIMIT)"))
        assertTrue(dialog.contains("TIMELINE_LIMIT = 5"))
    }

    @Test
    fun `quick queue supports enqueue cancel clear and explicit handover alias`() {
        val bus = EmergencyStopBus()
        val store = track(newStore())
        val orchestrator = track(
            orchestrator(
                bus = bus,
                store = store,
                nowMs = { baseNow },
                executor = ManagedTaskExecutor { _, _ -> ManagedStepResult(ManagedStepOutcome.SUCCEEDED) },
            ),
        )
        orchestrator.applyConfig(activeConfig(expiresAtMs = baseNow + 10 * 60_000L))
        val blank = orchestrator.enqueueTask("   ")
        assertFalse(blank.accepted)
        val first = orchestrator.enqueueTask("整理今天的消息")
        assertTrue(first.accepted)
        val second = orchestrator.enqueueTask("查一下周末天气")
        assertTrue(second.accepted)
        val snapshot = orchestrator.snapshot()
        assertEquals(2, snapshot.queuedCount)
        assertEquals(2, snapshot.queuedTaskIds.size)
        assertEquals(listOf("跨应用查资料 · chat", "跨应用查资料 · chat"), snapshot.queuedTaskLabels)

        assertTrue(orchestrator.cancelTask(snapshot.queuedTaskIds.first()))
        assertEquals(1, orchestrator.snapshot().queuedCount)
        assertFalse(orchestrator.cancelTask("missing-task-id"))
        assertEquals(1, orchestrator.clearQueue())
        assertEquals(0, orchestrator.snapshot().queuedCount)
        assertEquals(0, orchestrator.clearQueue())

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, orchestrator.onUserTouch())
        assertEquals(HumanTakeoverState.READY_FOR_AI, orchestrator.requestExplicitHandover())
    }
}