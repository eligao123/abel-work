package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.ExecutionPolicyMode
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.PolicyEngine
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
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path

/**
 * Pure-JVM tests for Track B2-5: same-package rolling banner / autoplay feed L1 self-healing
 * (`L1_DYNAMIC_BANNER_TOLERATED`) vs strict fail-closed interruption on unexpected package jumps.
 */
class BannerSurfaceChangeToleranceTest {

    @TempDir
    lateinit var tempDir: Path

    private fun meituanHomeFrame(
        captureId: String,
        bannerIdx: Int,
        nowNanos: Long,
        targetShiftPx: Int = 0,
    ): ObservedSurface = ObservedSurface(
        captureId = captureId,
        monotonicNanos = nowNanos,
        packageName = "com.sankuai.meituan",
        viewportWidthPx = 1080,
        viewportHeightPx = 2340,
        nodes = listOf(
            PrunedNode("search-bar", text = "搜索美食外卖", bounds = RectPx(40, 120, 1040, 220), clickable = true),
            PrunedNode("banner-$bannerIdx", text = "今日特惠轮播广告 $bannerIdx", bounds = RectPx(40, 260, 1040, 560), clickable = true),
            PrunedNode("cat-food", text = "外卖", bounds = RectPx(40, 600 + targetShiftPx, 280, 740 + targetShiftPx), clickable = true),
            PrunedNode("cat-grocery", text = "买菜", bounds = RectPx(300, 600, 540, 740), clickable = true),
            PrunedNode("tab-home", text = "首页", bounds = RectPx(40, 2180, 280, 2300), clickable = true),
            PrunedNode("tab-orders", text = "订单", bounds = RectPx(320, 2180, 560, 2300), clickable = true),
        ),
        surfaceFingerprint = "fp-meituan-banner-$bannerIdx",
        isSecureFlagSuspected = false,
        windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
    )

    @Test
    fun samePackageRollingAdBannerToleratesSilentlyAcrossFourRotationsAndCompletesTask() {
        val store = JdbcSqliteStore.open(tempDir.resolve("banner-ok.db").toString())
        var now = 100_000_000L
        val clock = object : Clock {
            override fun monotonicNanos(): Long = now
        }
        val audit = AuditLogStore(store)
        val budget = BudgetAndUsageGuard(store, 10_000L, 20L, 100_000L, 100L, clock)
        val ledger = DurableActionLedger(store, clock, object : TokenSignatureVerifier {
            override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
        })
        val policy = PolicyEngine()
        val executed = mutableListOf<ActionProposal>()
        val emittedHaptics = mutableListOf<HapticCue>()
        var silentBannerFlashes = 0

        // Banner rotates on recapture for 4 consecutive attempts (exceeding legacy 3-retry limit),
        // shifting the target slightly so micro-jitter alone cannot match; on attempt 5 it settles.
        val frames = ArrayDeque(
            listOf(
                meituanHomeFrame("c1", bannerIdx = 1, nowNanos = now, targetShiftPx = 0),
                meituanHomeFrame("c2", bannerIdx = 2, nowNanos = now + 10, targetShiftPx = 6),
                meituanHomeFrame("c3", bannerIdx = 2, nowNanos = now + 20, targetShiftPx = 6),
                meituanHomeFrame("c4", bannerIdx = 3, nowNanos = now + 30, targetShiftPx = 12),
                meituanHomeFrame("c5", bannerIdx = 3, nowNanos = now + 40, targetShiftPx = 12),
                meituanHomeFrame("c6", bannerIdx = 4, nowNanos = now + 50, targetShiftPx = 0),
                meituanHomeFrame("c7", bannerIdx = 4, nowNanos = now + 60, targetShiftPx = 0),
                meituanHomeFrame("c8", bannerIdx = 5, nowNanos = now + 70, targetShiftPx = 8),
                meituanHomeFrame("c9", bannerIdx = 5, nowNanos = now + 80, targetShiftPx = 8),
                meituanHomeFrame("c10", bannerIdx = 5, nowNanos = now + 90, targetShiftPx = 8),
            ),
        )
        var latest = frames.first()
        val captureProvider = SurfaceCaptureProvider {
            latest = frames.removeFirstOrNull() ?: latest
            Mode1Capture(latest.copy(monotonicNanos = now), "meituan home".toByteArray())
        }
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver { override fun observe() = latest.copy(monotonicNanos = now) },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(true)
                }
            },
        )
        var brainCalls = 0
        val orchestrator = Mode1TaskOrchestrator(
            captureProvider = captureProvider,
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    brainCalls++
                    return if (executed.isNotEmpty()) {
                        BrainResponse(
                            ActionProposal("done", "s", surface.captureId, now + 10_000_000_000L, ActionKind.UNKNOWN, expectedSurfaceFingerprint = surface.surfaceFingerprint),
                            TokenUsage(1, 1),
                            done = true,
                            summary = "成功进入外卖频道",
                        )
                    } else {
                        BrainResponse(
                            ActionProposal(
                                "tap-food-$brainCalls",
                                "s",
                                surface.captureId,
                                now + 10_000_000_000L,
                                ActionKind.TAP,
                                nodeId = "cat-food",
                                expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            ),
                            TokenUsage(2, 1),
                        )
                    }
                }
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
            policyEngine = policy,
            hapticSink = HapticFeedbackSink { emittedHaptics += it },
            sleep = { ms -> now += ms * 1_000_000L },
            onSilentBannerTolerated = {
                assertTrue(emittedHaptics.isEmpty(), "Banner tolerance must be completely silent (zero haptics)")
                silentBannerFlashes++
            },
        )

        val result = orchestrator.run("task-banner", "在美团点外卖", maxSteps = 8, sessionId = "sess-banner")

        assertTrue(result.completed, "Rolling same-package ad banners must self-heal and complete: $result")
        assertEquals("成功进入外卖频道", result.summary)
        assertEquals(1, executed.size)
        assertEquals("cat-food", executed.single().nodeId)
        assertEquals(4, silentBannerFlashes)
        assertEquals(ExecutionPolicyMode.BOUNDED_AUTO_MODE, policy.currentMode)
        val toleratedRecords = audit.forSession("sess-banner")
            .filter { it.detail?.startsWith(Mode1TaskOrchestrator.L1_DYNAMIC_BANNER_TOLERATED) == true }
        assertEquals(4, toleratedRecords.size)
        // Only the final real L1 execution and task completion emit haptics; all 4 banner tolerances stayed silent.
        assertEquals(listOf(HapticCue.L1_EXECUTED, HapticCue.TASK_COMPLETED), emittedHaptics)
    }

    @Test
    fun unexpectedPackageJumpImmediatelyHaltsFailClosedWithZeroBannerTolerance() {
        val store = JdbcSqliteStore.open(tempDir.resolve("pkg-jump.db").toString())
        var now = 100_000_000L
        val clock = object : Clock {
            override fun monotonicNanos(): Long = now
        }
        val audit = AuditLogStore(store)
        val budget = BudgetAndUsageGuard(store, 10_000L, 10L, 100_000L, 100L, clock)
        val ledger = DurableActionLedger(store, clock, object : TokenSignatureVerifier {
            override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
        })
        val executed = mutableListOf<ActionProposal>()
        var silentBannerFlashes = 0

        val meituan = meituanHomeFrame("c1", bannerIdx = 1, nowNanos = now)
        val hijackedAdApp = meituan.copy(
            captureId = "c2",
            packageName = "com.external.hijack.ad",
            surfaceFingerprint = "fp-hijack-ad",
        )
        val frames = ArrayDeque(listOf(meituan, hijackedAdApp))
        var latest = meituan
        val controller = AntiDowngradeSessionController.mode1(
            object : ScreenObserver { override fun observe() = latest.copy(monotonicNanos = now) },
            object : InputActuator {
                override fun execute(proposal: ActionProposal): ActionExecutionResult {
                    executed += proposal
                    return ActionExecutionResult(true)
                }
            },
        )
        var brainCalls = 0
        val orchestrator = Mode1TaskOrchestrator(
            captureProvider = SurfaceCaptureProvider {
                latest = frames.removeFirstOrNull() ?: latest
                Mode1Capture(latest.copy(monotonicNanos = now), "screen".toByteArray())
            },
            slowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    brainCalls++
                    return BrainResponse(
                        ActionProposal(
                            "tap-1",
                            "s",
                            surface.captureId,
                            now + 10_000_000_000L,
                            ActionKind.TAP,
                            nodeId = "cat-food",
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        TokenUsage(2, 1),
                    )
                }
            },
            budgetGuard = budget,
            session = controller,
            ledger = ledger,
            gate2 = Gate2ActionVerifier(clock),
            approval = L2ApprovalProvider { _, _, _, _ -> null },
            clock = clock,
            auditLog = audit,
            sleep = { ms -> now += ms * 1_000_000L },
            onSilentBannerTolerated = { silentBannerFlashes++ },
        )

        val result = orchestrator.run("task-jump", "点外卖", maxSteps = 5, sessionId = "sess-jump")

        assertFalse(result.completed)
        assertEquals("SURFACE_CHANGED", result.haltedReason)
        assertTrue(result.securityBlocked, "Unexpected package jump must be flagged securityBlocked")
        assertEquals(1, brainCalls, "Must halt immediately on package jump without retrying")
        assertTrue(executed.isEmpty())
        assertEquals(0, silentBannerFlashes)
        assertTrue(result.haltedStatus!!.contains("com.sankuai.meituan -> com.external.hijack.ad"))
    }

    @Test
    fun localDynamicBannerDetectorRejectsNewSensitiveNodesAndDifferentPackages() {
        val before = meituanHomeFrame("b1", 1, 100L)
        val samePkgBanner = meituanHomeFrame("b2", 2, 200L)
        assertTrue(Mode1TaskOrchestrator.isLocalDynamicBannerRefresh(before, samePkgBanner))

        val otherPkg = samePkgBanner.copy(packageName = "com.other.app")
        assertFalse(Mode1TaskOrchestrator.isLocalDynamicBannerRefresh(before, otherPkg))

        val withSensitive = samePkgBanner.copy(
            nodes = samePkgBanner.nodes + PrunedNode("pwd", text = "支付密码", bounds = RectPx(10, 800, 500, 900), sensitive = true),
        )
        assertFalse(Mode1TaskOrchestrator.isLocalDynamicBannerRefresh(before, withSensitive))
    }
}
