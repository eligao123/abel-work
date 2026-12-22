package org.mobileagent.v2.app.world

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.L2ApprovalProvider
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1InterventionDecision
import org.mobileagent.v2.app.Mode1InterventionRequest
import org.mobileagent.v2.app.Mode1PlanStep
import org.mobileagent.v2.app.Mode1TaskOrchestrator
import org.mobileagent.v2.app.SurfaceCaptureProvider
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.concurrent.Executor

class WorldTransitionOrchestratorTest {
    @Test
    fun plannedMissingAppClickAndCompletionRecordThreeAlignedTriplets() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val fixture = Fixture(sqlite)
            val planBackend = backend { surface, deadline ->
                CloudSlowBrainProtocol.ParsedTaskPlan(
                    understoodGoal = "打开列表并核对详情",
                    steps = listOf(Mode1PlanStep(1, "打开列表"), Mode1PlanStep(2, "核对详情")),
                    usage = TokenUsage(3, 2),
                ).toBrainResponse(surface, deadline)
            }
            var step = 0
            val result = fixture.orchestrator(
                planner = planBackend,
                stepBackend = backend { state, deadline ->
                    when (++step) {
                        1 -> response(state, deadline, ActionKind.LAUNCH_APP, mapOf("packageName" to "org.missing"))
                        2 -> response(state, deadline, ActionKind.TAP)
                        3 -> response(state, deadline, ActionKind.UNKNOWN, done = true)
                        else -> fail("unexpected cloud step")
                    }
                },
            ).run("task", "先打开列表然后核对详情", maxSteps = 4, sessionId = "session")

            assertTrue(result.completed, result.haltedStatus)
            assertEquals(1, result.executedActions)
            assertEquals(9, fixture.captures)
            assertEquals(ChainVerificationResult(true, 3), fixture.world.verifyChainIntegrity())
            val rows = fixture.world.listCleanTriplets(10)
            assertEquals(listOf("APP_NOT_INSTALLED", "SUCCESS", "SUCCESS"), rows.map { it.outcomeCode })
            assertEquals(listOf(1, 2, 3), rows.map { it.stepIndex })
            assertEquals(listOf("list-fp", "list-fp", "detail-fp"), rows.map { it.beforeSurfaceFingerprint })
            assertEquals(listOf("list-fp", "detail-fp", "detail-fp"), rows.map { it.afterSurfaceFingerprint })
            assertEquals(listOf("org.example.list", "org.example.list", "org.example.detail"), rows.map { it.beforePackage })
            assertEquals(listOf("org.example.list", "org.example.detail", "org.example.detail"), rows.map { it.afterPackage })
            assertEquals("打开列表并核对详情", rows[0].taskPlan.planGoalSummary)
            assertEquals("IN_PROGRESS", rows[0].taskPlan.activeStepStatus)
            assertEquals("打开列表", rows[0].taskPlan.activeStepTitle)
            assertEquals(1, rows[1].taskPlan.recoveryCount)
            assertEquals("APP_NOT_INSTALLED", rows[1].taskPlan.lastRecoveryReason)
            assertEquals(2, rows[2].taskPlan.totalSteps)
            assertEquals(1, rows[2].taskPlan.completedSteps)
            assertEquals("ACCEPTED", rows[1].gate2Status)
            assertEquals(3L, rows[1].promptTokens)
            assertEquals("TAP", rows[1].actionKind)
            assertNull(rows[2].actionKind)
            assertTrue(rows[1].surfaceChanged)
            assertTrue(rows[1].packageChanged)
            rows.zipWithNext().forEach { (earlier, later) -> assertEquals(earlier.contentHash, later.prevEntryHash) }
        }
    }

    @Test
    fun paymentAuthHandoffUsesMarkerAndLeavesNoPageTextInSqlite() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val fixture = Fixture(sqlite)
            val secret = "private account payee canary"
            fixture.surface = fixture.surface.copy(
                nodes = listOf(PrunedNode("auth", "Enter PIN to verify identity: $secret", bounds = RectPx(1, 1, 30, 20))),
            )
            val result = fixture.orchestrator(
                stepBackend = backend { _, _ -> fail("auth page must pause before slow brain") },
                onIntervention = { request ->
                    assertTrue(request is Mode1InterventionRequest.PaymentAuthHandoff)
                    Mode1InterventionDecision.AuthDoneFinish
                },
            ).run("task", "查看当前页", sessionId = "session")

            assertTrue(result.completed, result.haltedStatus)
            val stored = fixture.world.listCleanTriplets(10).single()
            assertEquals("AUTH_REQUIRED", stored.outcomeCode)
            assertEquals(WorldLedgerSanitizer.PROTECTED_AUTH_SURFACE, stored.beforeUiSummary)
            assertEquals(WorldLedgerSanitizer.PROTECTED_AUTH_SURFACE, stored.afterUiSummary)
            assertEquals("org.example.list", stored.beforePackage)
            assertNull(stored.beforeSurfaceFingerprint)
            assertNull(stored.beforeRawBytes)
            val sqlRow = sqlite.transaction { query("SELECT * FROM v2_world_transitions").single() }
            assertFalse(sqlRow.values.any { it is String && (secret in it || "Enter PIN" in it) })
        }
    }

    @Test
    fun appendFailurePreservesTaskCompletionAndReportsStructuredWarning() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            sqlite.transaction { execute("CREATE TABLE v2_world_transitions (secret TEXT)") }
            val fixture = Fixture(sqlite)
            val result = fixture.orchestrator(
                stepBackend = backend { surface, deadline -> response(surface, deadline, ActionKind.UNKNOWN, done = true) },
            ).run("task", "查看当前页", sessionId = "session")

            assertTrue(result.completed)
            assertEquals(1, fixture.warnings.size)
            assertTrue(fixture.warnings.single().startsWith("event=world_transition_write_failed error=SQLiteException failed_count=1"))
        }
    }

    private class Fixture(private val sqlite: JdbcSqliteStore) {
        private var now = 1_000_000L
        private val clock = object : Clock { override fun monotonicNanos(): Long = now }
        var captures = 0
        val warnings = mutableListOf<String>()
        val world = WorldTransitionCasStore(sqlite)
        var surface = ObservedSurface(
            "capture", now, ExecutionMode.MODE_1_ACCESSIBILITY, "org.example.list",
            viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false,
            nodes = listOf(
                PrunedNode("target", "查看详情", bounds = RectPx(1, 1, 30, 20), clickable = true, semanticRole = "button"),
                PrunedNode("status", "可用", bounds = RectPx(1, 21, 30, 40)),
            ),
            surfaceFingerprint = "list-fp",
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )

        fun orchestrator(
            stepBackend: SlowBrainBackend,
            planner: SlowBrainBackend? = null,
            onIntervention: ((Mode1InterventionRequest) -> Mode1InterventionDecision)? = null,
        ): Mode1TaskOrchestrator {
            val controller = AntiDowngradeSessionController.mode1(
                object : ScreenObserver { override fun observe() = surface },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult {
                        assertEquals(ActionKind.TAP, proposal.actionKind)
                        surface = surface.copy(packageName = "org.example.detail", surfaceFingerprint = "detail-fp")
                        return ActionExecutionResult(true)
                    }
                },
            )
            return Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider {
                    captures++
                    Mode1Capture(surface.copy(monotonicNanos = now), "clean".toByteArray())
                },
                slowBrain = stepBackend,
                budgetGuard = BudgetAndUsageGuard(sqlite, 1_000, 20, 1_000, 20, clock),
                session = controller,
                ledger = DurableActionLedger(sqlite, clock),
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> fail("unexpected approval") },
                clock = clock,
                sleep = { now += it * 1_000_000L },
                appResolver = InstalledAppResolver(
                    ownPackageName = "org.mobileagent.v2.app",
                    queryLauncherEntries = { emptyList() },
                    hasLaunchablePackage = { false },
                    launchByPackage = { _, _ -> fail("missing package must not launch") },
                ),
                onHumanIntervention = onIntervention,
                taskPlannerBackend = planner?.let { { _ -> it } },
                warn = warnings::add,
                worldTransitionStore = world,
                worldTransitionExecutor = Executor(Runnable::run),
            )
        }
    }

    private fun backend(body: (ObservedSurface, Long) -> BrainResponse): SlowBrainBackend = object : SlowBrainBackend {
        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long) = body(surface, deadlineNanos)
    }

    private fun response(
        surface: ObservedSurface,
        deadline: Long,
        kind: ActionKind,
        metadata: Map<String, String> = emptyMap(),
        done: Boolean = false,
    ) = BrainResponse(
        ActionProposal(
            "action-${kind.name}", "session", surface.captureId, deadline, kind,
            nodeId = "target".takeIf { kind == ActionKind.TAP },
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
            metadata = metadata,
        ),
        TokenUsage(3, 2), done = done,
    )
}
