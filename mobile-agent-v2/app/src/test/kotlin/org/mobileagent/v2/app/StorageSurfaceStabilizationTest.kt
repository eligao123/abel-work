package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenSignatureVerifier
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

class StorageSurfaceStabilizationTest {
    private class Harness(
        private val fixedPackage: String,
        private val initial: AccessibilityTreePruner.PruneResult,
        private val changed: AccessibilityTreePruner.PruneResult,
        private val changedPackage: String = fixedPackage,
    ) {
        private var now = 100_000_000L
        private val clock = object : Clock {
            override fun monotonicNanos(): Long = now
        }
        private val store = TaskBudgetStore()
        private val budget = BudgetAndUsageGuard(store, 10_000L, 20L, 100_000L, 100L, clock)
        private val ledger = DurableActionLedger(store, clock, object : TokenSignatureVerifier {
            override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
        })
        val warnings = mutableListOf<String>()
        val executed = mutableListOf<ActionProposal>()
        private var latest = surface("cap-0", fixedPackage, initial)
        private val observer = object : ScreenObserver {
            override fun observe(): ObservedSurface = latest.copy(monotonicNanos = now)
        }
        private val actuator = object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                executed += proposal
                return ActionExecutionResult(true)
            }
        }

        fun run(targetText: String): TaskRunResult {
            val targetNode = initial.nodes.firstOrNull { it.text == targetText }?.nodeId
                ?: error("fixture target missing: $targetText")
            var brainCalls = 0
            var captureIndex = 0
            val captureProvider = SurfaceCaptureProvider {
                val index = captureIndex++
                val frame = if (brainCalls == 0) {
                    latest = surface("cap-$index", fixedPackage, initial)
                    latest
                } else {
                    latest = surface("cap-$index", changedPackage, changed)
                    latest
                }
                Mode1Capture(frame, "storage settings".toByteArray())
            }
            val brain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    brainCalls++
                    return if (brainCalls == 1) {
                        BrainResponse(
                            ActionProposal(
                                "tap-storage", "session", surface.captureId, deadlineNanos, ActionKind.TAP,
                                nodeId = targetNode,
                                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            TokenUsage(2, 1),
                        )
                    } else {
                        BrainResponse(
                            ActionProposal(
                                "done", "session", surface.captureId, deadlineNanos, ActionKind.UNKNOWN,
                                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            TokenUsage(1, 1),
                            done = true,
                            summary = "检查完成",
                        )
                    }
                }
            }
            return Mode1TaskOrchestrator(
                captureProvider = captureProvider,
                slowBrain = brain,
                budgetGuard = budget,
                session = AntiDowngradeSessionController.mode1(observer, actuator),
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> null },
                clock = clock,
                policyEngine = PolicyEngine(),
                hapticSink = HapticFeedbackSink {},
                sleep = { ms -> now += ms * 1_000_000L },
                warn = { warnings += it },
            ).run("storage-task", "检查存储和电池", maxSteps = 5, sessionId = "storage-session")
        }

        private fun surface(
            captureId: String,
            packageName: String,
            pruned: AccessibilityTreePruner.PruneResult,
        ): ObservedSurface = ObservedSurface(
            captureId = captureId,
            monotonicNanos = now,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = packageName,
            viewportWidthPx = 1080,
            viewportHeightPx = 2400,
            isSecureFlagSuspected = false,
            nodes = pruned.nodes,
            rawTextByteCount = pruned.rawTextByteCount,
            surfaceFingerprint = pruned.surfaceFingerprint,
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )
    }

    private fun storageTree(
        capacity: String,
        usage: String,
        buttonText: String = "Storage",
        dialog: Boolean = false,
    ): AccessibilityTreePruner.Node = AccessibilityTreePruner.Node(
        bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2400),
        children = buildList {
            add(AccessibilityTreePruner.Node(text = "Internal shared storage", bounds = AccessibilityTreePruner.RawBounds(40, 180, 900, 260)))
            add(AccessibilityTreePruner.Node(text = capacity, bounds = AccessibilityTreePruner.RawBounds(40, 300, 900, 420)))
            add(AccessibilityTreePruner.Node(text = usage, bounds = AccessibilityTreePruner.RawBounds(40, 440, 900, 520)))
            add(AccessibilityTreePruner.Node(text = buttonText, clickable = true, bounds = AccessibilityTreePruner.RawBounds(40, 560, 500, 640)))
            add(AccessibilityTreePruner.Node(text = "Apps", bounds = AccessibilityTreePruner.RawBounds(40, 680, 500, 740)))
            add(AccessibilityTreePruner.Node(text = "Images", bounds = AccessibilityTreePruner.RawBounds(40, 760, 500, 820)))
            add(AccessibilityTreePruner.Node(text = "Audio", bounds = AccessibilityTreePruner.RawBounds(40, 840, 500, 900)))
            add(AccessibilityTreePruner.Node(text = "System", bounds = AccessibilityTreePruner.RawBounds(40, 920, 500, 980)))
            if (dialog) {
                add(AccessibilityTreePruner.Node(text = "Confirmation dialog", bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2400)))
                add(AccessibilityTreePruner.Node(text = "Allow Settings to access storage?", bounds = AccessibilityTreePruner.RawBounds(80, 1200, 900, 1280)))
                add(AccessibilityTreePruner.Node(text = "Allow", clickable = true, bounds = AccessibilityTreePruner.RawBounds(600, 1320, 900, 1400)))
                add(AccessibilityTreePruner.Node(text = "Deny", clickable = true, bounds = AccessibilityTreePruner.RawBounds(200, 1320, 500, 1400)))
            }
        },
    )

    @Test
    fun `same page storage telemetry refresh does not trigger surface changed and completes`() {
        val pruner = AccessibilityTreePruner()
        val initial = pruner.prune(storageTree("Calculating...", "Calculating..."), 1080, 2400)
        val changed = pruner.prune(storageTree("3.9 GB used / 8.0 GB total", "49% used - 4.07 GB free"), 1080, 2400)
        val harness = Harness("com.android.settings", initial, changed)

        val result = harness.run("Storage")

        assertTrue(result.completed, result.haltedStatus)
        assertEquals(1, harness.executed.size)
        assertTrue(harness.warnings.none { it.startsWith("SURFACE_CHANGED") }, harness.warnings.toString())
    }

    @Test
    fun `surface changed still blocks cross package jumps and new confirmation dialogs`() {
        val pruner = AccessibilityTreePruner()
        val initial = pruner.prune(storageTree("3.8 GB used / 8.0 GB total", "48% used - 4.17 GB free"), 1080, 2400)

        val crossPackage = pruner.prune(storageTree("3.8 GB used / 8.0 GB total", "48% used - 4.17 GB free"), 1080, 2400)
        val crossResult = Harness(
            fixedPackage = "com.android.settings",
            initial = initial,
            changed = crossPackage,
            changedPackage = "com.android.chrome",
        ).run("Storage")
        assertFalse(crossResult.completed)
        assertEquals("SURFACE_CHANGED", crossResult.haltedReason)
        assertTrue(crossResult.haltedStatus.orEmpty().contains("com.android.settings -> com.android.chrome"))
        assertTrue(crossResult.securityBlocked)

        val dialog = pruner.prune(storageTree("3.8 GB used / 8.0 GB total", "48% used - 4.17 GB free", dialog = true), 1080, 2400)
        val dialogHarness = Harness("com.android.settings", initial, dialog)
        dialogHarness.run("Storage")
        assertTrue(dialogHarness.warnings.any { it.startsWith("SURFACE_CHANGED") }, dialogHarness.warnings.toString())
        assertTrue(dialogHarness.executed.isEmpty())
    }

    @Test
    fun `surface changed still detects dangerous button text mutation`() {
        val pruner = AccessibilityTreePruner()
        val initial = pruner.prune(storageTree("3.8 GB used / 8.0 GB total", "48% used - 4.17 GB free"), 1080, 2400)
        val mutated = pruner.prune(storageTree("3.8 GB used / 8.0 GB total", "48% used - 4.17 GB free", buttonText = "Delete all data"), 1080, 2400)
        val harness = Harness("com.android.settings", initial, mutated)

        harness.run("Storage")

        assertTrue(harness.warnings.any { it.startsWith("SURFACE_CHANGED") }, harness.warnings.toString())
        assertTrue(harness.executed.isEmpty())
    }
}
