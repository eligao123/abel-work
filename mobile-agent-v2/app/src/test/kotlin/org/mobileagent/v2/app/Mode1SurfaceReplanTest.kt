package org.mobileagent.v2.app

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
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
import org.mobileagent.v2.spi.TokenSignatureVerifier
import org.mobileagent.v2.spi.TokenUsage

class Mode1SurfaceReplanTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `a refreshed page is replanned and the obsolete action never reaches the actuator`() {
        val store = JdbcSqliteStore.open(tempDir.resolve("surface.db").toString())
        var now = 100L
        val clock = object : Clock {
            override fun monotonicNanos(): Long = now * 1_000_000L
        }
        val executed = mutableListOf<ActionProposal>()
        val plannerInputs = mutableListOf<ObservedSurface>()
        val initial = frame(84, "initial", clock)
        val loading = frame(4, "loading", clock)
        var current = initial.capture.surface
        var normalReads = 0
        var settleNextCapture = false
        var stabilizationReads = 0
        val captureProvider = SurfaceCaptureProvider {
            val capture = when {
                settleNextCapture -> {
                    settleNextCapture = false
                    checkNotNull(Mode1SurfaceStabilizer.await(
                        referenceSurface = initial.capture.surface,
                        windowId = initial.windowId,
                        read = {
                            stabilizationReads++
                            if (stabilizationReads <= 3) loading
                            else frame(106, "settled", clock, "fresh-$stabilizationReads")
                        },
                        nowMillis = { now },
                        checkRunning = {},
                        sleep = { now += it },
                    ))
                }
                ++normalReads == 1 -> initial.capture
                normalReads == 2 -> loading.capture
                executed.isNotEmpty() -> frame(40, "result", clock).capture
                else -> frame(106, "settled", clock, "gate-$normalReads").capture
            }
            capture.also { current = it.surface }
        }
        val session = AntiDowngradeSessionController.mode1(
            object : ScreenObserver { override fun observe() = current },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(true)
                }
            },
        )
        val audit = AuditLogStore(store)
        val orchestrator = Mode1TaskOrchestrator(
            captureProvider = captureProvider,
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    plannerInputs += surface
                    val done = executed.isNotEmpty()
                    return BrainResponse(
                        ActionProposal(
                            "proposal-${plannerInputs.size}", "run", surface.captureId, clock.monotonicNanos() + 10_000_000_000L,
                            if (done) ActionKind.UNKNOWN else ActionKind.TAP,
                            nodeId = if (done) null else "target-${surface.surfaceFingerprint}",
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        TokenUsage(1, 1),
                        done = done,
                        summary = if (done) "搜索结果已打开" else null,
                    )
                }
            },
            budgetGuard = BudgetAndUsageGuard(store, 10_000L, 20L, 100_000L, 100L, clock),
            session = session,
            ledger = DurableActionLedger(store, clock, object : TokenSignatureVerifier {
                override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
            }),
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            auditLog = audit,
            clock = clock,
            sleep = { now += it },
            progress = { if (it.startsWith("页面刷新，重抓重试")) settleNextCapture = true },
        )

        val result = orchestrator.run("task", "打开咖啡搜索结果", maxSteps = 6, sessionId = "run")

        assertTrue(result.completed, result.toString())
        assertTrue(stabilizationReads > 4)
        assertEquals(listOf("initial", "settled", "result"), plannerInputs.map { it.surfaceFingerprint })
        assertEquals("target-settled", executed.single().nodeId)
        assertTrue(audit.forSession("run").first().detail.orEmpty().startsWith("SURFACE_CHANGED_RETRY"))
    }

    private fun frame(nodes: Int, fingerprint: String, clock: Clock, captureId: String = fingerprint): Mode1WindowCapture {
        val surface = ObservedSurface(
            captureId = captureId,
            monotonicNanos = clock.monotonicNanos(),
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            nodes = List(nodes) { index ->
                val top = if (nodes <= 8) index * 65 else 700 + index * 10
                PrunedNode(
                    if (index == 0) "target-$fingerprint" else "$fingerprint-node-$index",
                    text = if (index == 0) "搜索咖啡" else "列表 $index",
                    bounds = RectPx(10, top, 1000, top + 50),
                    clickable = index == 0,
                )
            },
            surfaceFingerprint = fingerprint,
            isSecureFlagSuspected = false,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        )
        return Mode1WindowCapture(Mode1Capture(surface, byteArrayOf()), 7)
    }
}
