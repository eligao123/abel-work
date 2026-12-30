package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
import org.mobileagent.v2.app.agent.contracts.TransitionRisk
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.world.SqliteMicroWorldModel
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class MicroWorldModelL1GuardTest {

    @TempDir
    lateinit var tempDir: Path

    private fun sampleSurface(
        fp: String,
        label: String,
        nodeId: String = "n1",
    ): ObservedSurface = ObservedSurface(
        captureId = "cap-${UUID.randomUUID().toString().take(8)}",
        monotonicNanos = 1_000_000L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "com.sankuai.meituan",
        viewportWidthPx = 1080,
        viewportHeightPx = 2400,
        isSecureFlagSuspected = false,
        nodes = listOf(
            PrunedNode(
                nodeId = nodeId,
                className = "android.widget.TextView",
                text = label,
                contentDescription = null,
                bounds = RectPx(100, 200, 500, 300),
                clickable = true,
                editable = false,
                scrollable = false,
                checkable = false,
                checked = false,
                enabled = true,
                sensitive = false,
                semanticRole = "button",
            ),
        ),
        surfaceFingerprint = fp,
        windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
    )

    @Test
    fun `default pathway execution mode is ACTIVE`() {
        assertEquals(PathwayExecutionMode.ACTIVE, MarsControlConfig().pathwayExecutionMode)
    }

    @Test
    fun `distiller populates semantic anchor hashes on distilled pathway edges`() {
        val db = JdbcSqliteStore.open(tempDir.resolve("distill-anchors.db").toString())
        try {
            val store = SemanticPathwayStore(db)
            val distiller = CasExperienceDistiller(store)
            val before = sampleSurface(fp = "fp-home", label = "搜索框")
            val after = sampleSurface(fp = "fp-search", label = "取消")
            val proposal = ActionProposal(
                actionId = "act-1",
                sessionId = "s-1",
                captureId = before.captureId,
                monotonicDeadlineNanos = Long.MAX_VALUE,
                actionKind = ActionKind.TAP,
                nodeId = "n1",
                expectedSurfaceFingerprint = before.surfaceFingerprint,
            )
            val result = distiller.distillSession(
                sessionId = "s-1",
                goal = "搜美式咖啡",
                completed = true,
                hadSecurityAlerts = false,
                observations = listOf(
                    SessionStepObservation(
                        stepIndex = 1,
                        beforeSurface = before,
                        proposal = proposal,
                        subgoalTag = "OPEN_SEARCH",
                        brainTier = AdaptiveDualBrainRouter.TIER_CLOUD_SLOW_BRAIN,
                        afterSurface = after,
                    ),
                ),
            )
            assertEquals(1, result.distilledEdges)
            val beforeSkeleton = SurfaceSkeletonFingerprint.extract(before)
            val afterSkeleton = SurfaceSkeletonFingerprint.extract(after)
            val edges = store.findCandidatesAndPromoted(
                packageName = before.packageName,
                fromSurfaceFp = before.surfaceFingerprint,
                fromSkeletonFp = beforeSkeleton.skeletonFingerprint,
                anchorTokens = beforeSkeleton.anchorTokens,
                fromSemanticAnchorHash = beforeSkeleton.semanticAnchorHash,
            )
            assertEquals(1, edges.size)
            assertEquals(beforeSkeleton.semanticAnchorHash, edges.first().fromSemanticAnchorHash)
            assertEquals(afterSkeleton.semanticAnchorHash, edges.first().expectedNextSemanticAnchorHash)
            assertTrue(edges.first().fromSemanticAnchorHash.isNotBlank())
            assertTrue(edges.first().expectedNextSemanticAnchorHash.isNotBlank())
        } finally {
            db.close()
        }
    }

    @Test
    fun `router blocks promoted L1 edge when micro world model reports repeated no-op`() {
        val db = JdbcSqliteStore.open(tempDir.resolve("wm-guard.db").toString())
        try {
            val now = 1_700_000_000_000L
            val pathwayStore = SemanticPathwayStore(db, nowMs = { now })
            val worldModel = SqliteMicroWorldModel(db, nowMs = { now })
            val before = sampleSurface(fp = "fp-home", label = "外卖")
            val after = sampleSurface(fp = "fp-waimai", label = "咖啡")
            val beforeSkeleton = SurfaceSkeletonFingerprint.extract(before)
            val afterSkeleton = SurfaceSkeletonFingerprint.extract(after)
            val anchor = PathwayAnchorSignature(
                semanticRole = "button",
                classSimpleName = "TextView",
                sanitizedLabel = "外卖",
                clickable = true,
                viewportBucketX = 277,
                viewportBucketY = 104,
            )
            repeat(SemanticPathwayStore.PROMOTION_CLEAN_STREAK) { idx ->
                pathwayStore.recordCleanObservation(
                    sessionId = "seed-$idx",
                    packageName = before.packageName,
                    fromSurfaceFp = before.surfaceFingerprint,
                    subgoalTag = "OPEN_WAIMAI",
                    actionType = ActionKind.TAP,
                    anchor = anchor,
                    expectedNextFp = after.surfaceFingerprint,
                    fromSkeletonFp = beforeSkeleton.skeletonFingerprint,
                    expectedNextSkeletonFp = afterSkeleton.skeletonFingerprint,
                    anchorTokens = beforeSkeleton.anchorTokens,
                    fromSemanticAnchorHash = beforeSkeleton.semanticAnchorHash,
                    expectedNextSemanticAnchorHash = afterSkeleton.semanticAnchorHash,
                )
            }
            // Seed repeated no-op history for ("外卖") on this exact skeleton + semantic anchor.
            repeat(3) {
                worldModel.recordDecision(
                    CasDecisionTriple(
                        stateHash = beforeSkeleton.skeletonFingerprint,
                        userAction = "外卖",
                        deltaNextStateHash = beforeSkeleton.skeletonFingerprint,
                        timestampMs = now,
                        riskTag = TransitionRisk.LOW,
                        appVersionCode = 0L,
                        surfaceChanged = false,
                    ),
                    fromSemanticAnchorHash = beforeSkeleton.semanticAnchorHash,
                    toSemanticAnchorHash = beforeSkeleton.semanticAnchorHash,
                )
            }

            val l3Calls = AtomicInteger(0)
            val lastPrompt = AtomicReference("")
            val tierEvents = mutableListOf<String>()
            val fakeL3 = object : SlowBrainBackend {
                override fun invoke(
                    surface: ObservedSurface,
                    prompt: String,
                    deadlineNanos: Long,
                ): BrainResponse {
                    l3Calls.incrementAndGet()
                    lastPrompt.set(prompt)
                    return BrainResponse(
                        proposal = ActionProposal(
                            actionId = "l3-${l3Calls.get()}",
                            sessionId = "sess",
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = ActionKind.SWIPE,
                            xPx = 540,
                            yPx = 1600,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                            metadata = mapOf("endXPx" to "540", "endYPx" to "600"),
                        ),
                        usage = TokenUsage(100L, 20L),
                        done = false,
                        summary = null,
                    )
                }
            }
            val router = AdaptiveDualBrainRouter(
                sessionId = "run-wm-guard",
                taskGoal = "去外卖搜咖啡",
                slowBrainL3 = fakeL3,
                pathwayStore = pathwayStore,
                modeProvider = { PathwayExecutionMode.ACTIVE },
                worldModel = worldModel,
                onTierDecision = { tierEvents += it },
            )
            val response = router.invoke(before, "GOAL", Long.MAX_VALUE)
            assertEquals(1, l3Calls.get())
            assertEquals(ActionKind.SWIPE, response.proposal.actionKind)
            assertTrue(lastPrompt.get().contains("多次无页面变化"), lastPrompt.get())
            assertTrue(tierEvents.any { it.contains("L1_BLOCKED_BY_WORLD_MODEL") }, tierEvents.toString())
        } finally {
            db.close()
        }
    }
}
