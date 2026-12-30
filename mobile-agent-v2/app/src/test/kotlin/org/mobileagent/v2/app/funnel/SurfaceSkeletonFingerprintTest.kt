package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.agent.contracts.CasDecisionTriple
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
import java.util.UUID

class SurfaceSkeletonFingerprintTest {
    private fun node(
        id: String,
        text: String?,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        clickable: Boolean = true,
        editable: Boolean = false,
        scrollable: Boolean = false,
        role: String? = "button",
        sensitive: Boolean = false,
    ) = PrunedNode(
        nodeId = id,
        text = text,
        className = "android.widget.TextView",
        bounds = RectPx(left, top, right, bottom),
        clickable = clickable,
        editable = editable,
        scrollable = scrollable,
        semanticRole = role,
        sensitive = sensitive,
    )

    private fun surface(
        fp: String,
        nodes: List<PrunedNode>,
        pkg: String = "com.example.app",
        windowState: WindowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        secure: Boolean = false,
    ) = ObservedSurface(
        captureId = "cap-${UUID.randomUUID().toString().take(8)}",
        monotonicNanos = 1_000_000L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = pkg,
        viewportWidthPx = 1080,
        viewportHeightPx = 2400,
        isSecureFlagSuspected = secure,
        nodes = nodes,
        surfaceFingerprint = fp,
        windowSecurityState = windowState,
    )

    private fun stableNodes(price: String = "¥19.9", time: String = "12:30", badge: String = "99+"): List<PrunedNode> = listOf(
        node("search", "搜索商家或商品", 120, 180, 920, 280, role = "search_box"),
        node("food", "外卖", 80, 420, 260, 520, role = "tab"),
        node("mine", "我的", 800, 420, 980, 520, role = "tab"),
        node("clock", time, 40, 40, 160, 90, clickable = false, role = "text"),
        node("price", price, 120, 900, 400, 980, clickable = false, role = "text"),
        node("battery", "电量 80%", 900, 40, 1040, 90, clickable = false, role = "text"),
        node("badge", badge, 260, 400, 320, 450, clickable = false, role = "text"),
        node("ad", "广告", 120, 1500, 300, 1580, role = "button"),
        node("secret", "账户余额 12345.67", 120, 1700, 500, 1780, clickable = false, role = "text", sensitive = true),
    )

    @Test
    fun skeletonIsStableAcrossDynamicTextAndAdsButReflectsStructuralEdits() {
        val first = SurfaceSkeletonFingerprint.extract(surface("fp-1", stableNodes()))
        val refreshed = SurfaceSkeletonFingerprint.extract(
            surface("fp-2", stableNodes(price = "¥299.00", time = "23:59", badge = "12")),
        )
        assertEquals(first.skeletonFingerprint, refreshed.skeletonFingerprint)
        assertEquals(first.anchorTokens, refreshed.anchorTokens)
        assertEquals(1.0, SurfaceSkeletonFingerprint.jaccardSimilarity(first.anchorTokens, refreshed.anchorTokens))

        // Changing a sensitive node's text must not move the fingerprint.
        val sensitiveChanged = stableNodes().map {
            if (it.sensitive) it.copy(text = "账户余额 99999.00") else it
        }
        assertEquals(first.skeletonFingerprint, SurfaceSkeletonFingerprint.extract(surface("fp-3", sensitiveChanged)).skeletonFingerprint)

        // Structural change: extra interactive button in a new grid cell changes the skeleton.
        val edited = SurfaceSkeletonFingerprint.extract(
            surface("fp-4", stableNodes() + node("add", "新增入口", 60, 2000, 360, 2120)),
        )
        assertNotEquals(first.skeletonFingerprint, edited.skeletonFingerprint)
        assertTrue(SurfaceSkeletonFingerprint.jaccardSimilarity(first.anchorTokens, edited.anchorTokens) < 1.0)
        assertEquals(0.0, SurfaceSkeletonFingerprint.jaccardSimilarity(emptySet(), emptySet()))
        assertEquals(0.0, SurfaceSkeletonFingerprint.jaccardSimilarity(setOf("a"), emptySet()))
    }

    @Test
    fun semanticPathwayMergesAcrossDynamicFingerprintsAndPromotesAfterThreeSessions() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val anchor = PathwayAnchorSignature(semanticRole = "button", sanitizedLabel = "搜索商家或商品", clickable = true)
            val tokens = setOf("button|c|0|0|搜索商家或商品", "button|c|0|0|外卖")

            val edges = (1..3).map { idx ->
                store.recordCleanObservation(
                    sessionId = "s-$idx",
                    packageName = "com.example.app",
                    fromSurfaceFp = "fp-dynamic-$idx",
                    subgoalTag = "OPEN_SEARCH",
                    actionType = ActionKind.TAP,
                    anchor = anchor,
                    expectedNextFp = "fp-next-$idx",
                    fromSkeletonFp = "sk-home",
                    expectedNextSkeletonFp = "sk-search",
                    appVersionCode = 3L,
                    anchorTokens = tokens,
                )
            }
            assertEquals(listOf(1, 2, 3), edges.map { it.cleanStreak })
            assertEquals(PathwayStatus.PROMOTED, edges.last().status)
            assertEquals(1, store.stats().promotedEdges)

            // Exact fingerprint of the latest merged row hits without fallback.
            assertEquals(1, store.findPromoted("com.example.app", "fp-dynamic-3").size)
            // New dynamic fingerprint falls back to skeleton + anchor tokens.
            val viaSkeleton = store.findPromoted("com.example.app", "fp-brand-new", "sk-home", tokens)
            assertEquals(1, viaSkeleton.size)
            assertEquals(edges.last().pathwayId, viaSkeleton.single().pathwayId)
            assertEquals("fp-dynamic-3", viaSkeleton.single().fromSurfaceFp)
            assertEquals("sk-search", viaSkeleton.single().expectedNextSkeletonFp)
            // Anchor Jaccard below 0.70 must not match.
            assertTrue(
                store.findPromoted(
                    "com.example.app", "fp-brand-new", "sk-home",
                    setOf("totally", "different", "tokens"),
                ).isEmpty(),
            )
            // Wrong app version does not hit a promoted edge.
            assertTrue(store.findPromoted("com.example.app", "fp-dynamic-3", appVersionCode = 9L).isEmpty())
        }
    }

    @Test
    fun appVersionUpgradeResetsPromotedPathwayToCandidateAndReaccumulates() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val anchor = PathwayAnchorSignature(semanticRole = "button", sanitizedLabel = "搜索", clickable = true)
            val tokens = setOf("t1", "t2")
            for (idx in 1..3) {
                store.recordCleanObservation(
                    sessionId = "v1-$idx", packageName = "com.example.app", fromSurfaceFp = "fp-$idx",
                    subgoalTag = "OPEN_SEARCH", actionType = ActionKind.TAP, anchor = anchor,
                    expectedNextFp = "next-$idx", fromSkeletonFp = "sk-home",
                    expectedNextSkeletonFp = "sk-next", appVersionCode = 1L, anchorTokens = tokens,
                )
            }
            assertEquals(1, store.findPromoted("com.example.app", "fp-3", "sk-home", tokens, appVersionCode = 1L).size)
            assertTrue(store.findPromoted("com.example.app", "fp-3", "sk-home", tokens, appVersionCode = 2L).isEmpty())

            val reset = store.recordCleanObservation(
                sessionId = "v2-1", packageName = "com.example.app", fromSurfaceFp = "fp-v2-1",
                subgoalTag = "OPEN_SEARCH", actionType = ActionKind.TAP, anchor = anchor,
                expectedNextFp = "next-v2-1", fromSkeletonFp = "sk-home",
                expectedNextSkeletonFp = "sk-next", appVersionCode = 2L, anchorTokens = tokens,
            )
            assertEquals(PathwayStatus.CANDIDATE, reset.status)
            assertEquals(1, reset.cleanStreak)
            assertEquals(2L, reset.appVersionCode)
            assertTrue(store.findCandidatesAndPromoted("com.example.app", "fp-v2-1", "sk-home", tokens, 2L).isNotEmpty())
            assertTrue(store.findPromoted("com.example.app", "fp-v2-1", "sk-home", tokens, appVersionCode = 2L).isEmpty())

            val promoted = store.recordCleanObservation(
                sessionId = "v2-2", packageName = "com.example.app", fromSurfaceFp = "fp-v2-2",
                subgoalTag = "OPEN_SEARCH", actionType = ActionKind.TAP, anchor = anchor,
                expectedNextFp = "next-v2-2", fromSkeletonFp = "sk-home",
                expectedNextSkeletonFp = "sk-next", appVersionCode = 2L, anchorTokens = tokens,
            )
            assertEquals(2, promoted.cleanStreak)
            val finalEdge = store.recordCleanObservation(
                sessionId = "v2-3", packageName = "com.example.app", fromSurfaceFp = "fp-v2-3",
                subgoalTag = "OPEN_SEARCH", actionType = ActionKind.TAP, anchor = anchor,
                expectedNextFp = "next-v2-3", fromSkeletonFp = "sk-home",
                expectedNextSkeletonFp = "sk-next", appVersionCode = 2L, anchorTokens = tokens,
            )
            assertEquals(PathwayStatus.PROMOTED, finalEdge.status)
            assertEquals(1, store.findPromoted("com.example.app", "fp-v2-3", "sk-home", tokens, appVersionCode = 2L).size)
        }
    }

    @Test
    fun surpriseDetectorSuppressesS1DriftForDynamicRefreshWithSameSkeleton() {
        val baseNodes = listOf(
            node("search", "搜索商家或商品", 120, 180, 920, 280, role = "search_box"),
            node("food", "外卖", 80, 420, 260, 520, role = "tab"),
            node("mine", "我的", 800, 420, 980, 520, role = "tab"),
        )
        val expected = surface("fp-search-old", baseNodes)
        val expectedSkeleton = SurfaceSkeletonFingerprint.extract(expected).skeletonFingerprint
        val dynamicNodes = baseNodes + node("time", "12:30", 40, 40, 160, 90, clickable = false, role = "text")
        val refreshed = surface("fp-search-new", dynamicNodes)

        val pending = PendingL1Execution(
            pathwayId = "pw-1",
            expectedNextFp = "fp-search-old",
            subgoalTag = "OPEN_SEARCH",
            expectedNextSkeletonFp = expectedSkeleton,
            expectedPackageName = "com.example.app",
        )
        assertNull(SurpriseDetector.detectPreDecision(refreshed, pending))

        // Structural drift still raises S1_DRIFT.
        val drifted = surface("fp-other", listOf(node("other", "订单详情", 120, 900, 600, 1000)))
        assertEquals(
            SurpriseKind.S1_DRIFT,
            SurpriseDetector.detectPreDecision(drifted, pending)?.kind,
        )
        // Legacy pending without skeleton metadata keeps the strict fingerprint check.
        val legacyPending = pending.copy(expectedNextSkeletonFp = "")
        assertEquals(
            SurpriseKind.S1_DRIFT,
            SurpriseDetector.detectPreDecision(refreshed, legacyPending)?.kind,
        )
    }

    @Test
    fun routerFeedsMicroWorldModelAndAppendsPitfallHintsToDynamicPromptTail() {
        val baseNodes = listOf(
            node("search", "搜索商家或商品", 120, 180, 920, 280, role = "search_box"),
            node("food", "外卖", 80, 420, 260, 520, role = "tab"),
            node("refresh", "刷新", 800, 420, 980, 520, role = "button"),
        )
        val first = surface("fp-first", baseNodes)
        val second = surface("fp-second", baseNodes + node("mine", "我的", 800, 800, 980, 900, role = "tab"))
        val skeletonFirst = SurfaceSkeletonFingerprint.extract(first).skeletonFingerprint

        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val now = 1_700_000_000_000L
            val model = SqliteMicroWorldModel(sqlite) { now }
            // Seed two no-op clicks on the current skeleton -> pitfall hint for L2/L3 tail.
            repeat(2) {
                model.recordDecision(
                    CasDecisionTriple(
                        stateHash = skeletonFirst,
                        userAction = "刷新",
                        deltaNextStateHash = skeletonFirst,
                        timestampMs = now,
                        surfaceChanged = false,
                    ),
                )
            }
            val prompts = mutableListOf<String>()
            val l3 = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    prompts += prompt
                    return BrainResponse(
                        proposal = ActionProposal(
                            actionId = UUID.randomUUID().toString(),
                            sessionId = "s",
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = ActionKind.TAP,
                            nodeId = "search",
                            xPx = 500,
                            yPx = 230,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        usage = TokenUsage(1L, 1L),
                        done = false,
                        summary = null,
                    )
                }
            }
            val store = SemanticPathwayStore(sqlite)
            val router = AdaptiveDualBrainRouter(
                sessionId = "session",
                taskGoal = "测试",
                slowBrainL3 = l3,
                pathwayStore = store,
                modeProvider = { PathwayExecutionMode.OFF },
                worldModel = model,
                appVersionProvider = { 0L },
            )
            router.invoke(first, "BASE PROMPT", Long.MAX_VALUE)
            assertTrue(prompts.single().startsWith("BASE PROMPT\n"))
            assertTrue(prompts.single().contains("历史提示：刷新在该页多次无页面变化"))
            assertTrue(prompts.single().trimEnd().endsWith("建议换路径"))

            // Second frame feeds (first skeleton, action) -> second skeleton into the micro model.
            router.invoke(second, "BASE PROMPT 2", Long.MAX_VALUE)
            val edge = sqlite.transaction {
                query(
                    "SELECT * FROM ${SqliteMicroWorldModel.TABLE_EDGES} WHERE state_hash=? AND action_key=?",
                    listOf(skeletonFirst, "搜索商家或商品"),
                ).single()
            }
            assertEquals(skeletonFirst, edge["state_hash"])
            assertEquals("搜索商家或商品", edge["action_key"])
            assertEquals(SurfaceSkeletonFingerprint.extract(second).skeletonFingerprint, edge["next_state_hash"])

            // Dynamic prompt codec keeps the static cache prefix untouched and puts hints at the tail.
            val dynamic = OrchestratorPromptCodec.buildDynamicUserPrompt(
                OrchestratorCompactInput(
                    sessionId = "s",
                    packageName = "com.example.app",
                    surfaceFingerprint = "fp",
                    goal = "目标",
                    compactUiSummary = "pkg=com.example.app",
                    pitfallHints = listOf("历史提示：刷新在该页多次无页面变化，建议换路径"),
                ),
            )
            assertTrue(dynamic.trimEnd().endsWith("PITFALL_HINTS: 历史提示：刷新在该页多次无页面变化，建议换路径"))
            assertFalse(OrchestratorPromptCodec.STATIC_CACHE_PREFIX.contains("PITFALL_HINTS"))
            assertFalse(OrchestratorPromptCodec.STATIC_CACHE_PREFIX.contains("刷新"))
        }
    }

    @Test
    fun semanticAnchorHashSeparatesSameSkeletonProductPagesAndEscalatesToS3Fork() {
        fun productNodes(product: String): List<PrunedNode> = listOf(
            node("search", "搜索商品", 120, 180, 920, 280, role = "search_box"),
            node("home", "首页", 80, 420, 260, 520, role = "tab"),
            node("buy", "加入购物车", 120, 1800, 960, 1940, role = "button").copy(
                contentDescription = "$product 加入购物车",
            ),
        )
        val surfaceA = surface("fp-product-a", productNodes("商品A"), pkg = "com.example.shop")
        val surfaceB = surface("fp-product-b", productNodes("商品B"), pkg = "com.example.shop")
        val skA = SurfaceSkeletonFingerprint.extract(surfaceA)
        val skB = SurfaceSkeletonFingerprint.extract(surfaceB)

        assertEquals(skA.skeletonFingerprint, skB.skeletonFingerprint)
        assertEquals(skA.anchorTokens, skB.anchorTokens)
        assertTrue(skA.gridDensity in 1..25)
        assertEquals(skA.gridDensity, skB.gridDensity)
        assertEquals(32, skA.semanticAnchorHash.length)
        assertTrue(skA.semanticAnchorHash.all { it in '0'..'9' || it in 'a'..'f' })
        assertNotEquals(skA.semanticAnchorHash, skB.semanticAnchorHash)

        // Dynamic numeric / hex / random-id suffixes are normalized away before hashing.
        assertEquals(
            SurfaceSkeletonFingerprint.normalizeSemanticAnchor("商品A SKU 8f3a2c1d"),
            SurfaceSkeletonFingerprint.normalizeSemanticAnchor("商品A SKU 12345"),
        )
        assertEquals("商品a", SurfaceSkeletonFingerprint.normalizeSemanticAnchor(" 商品A-8F3A2C1D "))

        // Same 5x5 skeleton + different interactive semantic anchor => S3_SEMANTIC_FORK, not a clean refresh.
        val pending = PendingL1Execution(
            pathwayId = "pw-product-a",
            expectedNextFp = "fp-product-a",
            subgoalTag = "OPEN_SEARCH",
            expectedNextSkeletonFp = skA.skeletonFingerprint,
            expectedPackageName = "com.example.shop",
            expectedNextSemanticAnchorHash = skA.semanticAnchorHash,
        )
        val fork = SurpriseDetector.detectPreDecision(
            surface = surfaceB,
            pendingL1 = pending,
            expectedSemanticAnchorHash = skA.semanticAnchorHash,
            actualSemanticAnchorHash = skB.semanticAnchorHash,
        )
        assertEquals(SurpriseKind.S3_SEMANTIC_FORK, fork?.kind)
        assertFalse(fork?.forceSlowBrainL3 == true)

        // Dynamic refresh keeping the same semantic anchors remains a clean skeleton refresh.
        val refreshedA = surface("fp-product-a-refreshed", productNodes("商品A"), pkg = "com.example.shop")
        assertNull(
            SurpriseDetector.detectPreDecision(
                surface = refreshedA,
                pendingL1 = pending,
                expectedSemanticAnchorHash = skA.semanticAnchorHash,
                actualSemanticAnchorHash = skA.semanticAnchorHash,
            ),
        )

        // Interactive node without any stable label yields an empty semantic anchor hash.
        val unlabeled = surface(
            "fp-unlabeled",
            listOf(node("icon", null, 100, 100, 220, 220, role = "button")),
            pkg = "com.example.shop",
        )
        val unlabeledSkeleton = SurfaceSkeletonFingerprint.extract(unlabeled)
        assertEquals("", unlabeledSkeleton.semanticAnchorHash)
        assertEquals(1, unlabeledSkeleton.gridDensity)
    }

    @Test
    fun routerNeverUsesL1AcrossSemanticForkPagesWithSameSkeleton() {
        fun productNodes(product: String): List<PrunedNode> = listOf(
            node("search", "搜索商品", 120, 180, 920, 280, role = "search_box"),
            node("home", "首页", 80, 420, 260, 520, role = "tab"),
            node("buy", "加入购物车", 120, 1800, 960, 1940, role = "button").copy(
                contentDescription = "$product 加入购物车",
            ),
        )
        val surfaceA = surface("fp-product-a", productNodes("商品A"), pkg = "com.example.shop")
        val surfaceB = surface("fp-product-b", productNodes("商品B"), pkg = "com.example.shop")
        val skA = SurfaceSkeletonFingerprint.extract(surfaceA)
        val skB = SurfaceSkeletonFingerprint.extract(surfaceB)
        assertEquals(skA.skeletonFingerprint, skB.skeletonFingerprint)
        assertNotEquals(skA.semanticAnchorHash, skB.semanticAnchorHash)

        fun l3Backend(onCall: () -> Unit): SlowBrainBackend = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                onCall()
                return BrainResponse(
                    proposal = ActionProposal(
                        actionId = UUID.randomUUID().toString(),
                        sessionId = "fork-test",
                        captureId = surface.captureId,
                        monotonicDeadlineNanos = deadlineNanos,
                        actionKind = ActionKind.TAP,
                        nodeId = "search",
                        expectedSurfaceFingerprint = surface.surfaceFingerprint,
                    ),
                    usage = TokenUsage(10L, 5L),
                    done = false,
                    summary = null,
                )
            }
        }

        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val anchor = PathwayAnchorSignature(
                semanticRole = "search_box",
                sanitizedLabel = "搜索商品",
                clickable = true,
                viewportBucketX = 481,
                viewportBucketY = 95,
            )
            for (idx in 1..3) {
                store.recordCleanObservation(
                    sessionId = "fork-seed-$idx",
                    packageName = "com.example.shop",
                    fromSurfaceFp = "fp-product-a",
                    subgoalTag = "OPEN_SEARCH",
                    actionType = ActionKind.TAP,
                    anchor = anchor,
                    expectedNextFp = "fp-search-next",
                    fromSkeletonFp = skA.skeletonFingerprint,
                    expectedNextSkeletonFp = "sk-search-next",
                    anchorTokens = skA.anchorTokens,
                    fromSemanticAnchorHash = skA.semanticAnchorHash,
                    expectedNextSemanticAnchorHash = "b".repeat(32),
                )
            }
            assertEquals(
                1,
                store.findPromoted(
                    "com.example.shop", "fp-product-a", skA.skeletonFingerprint,
                    skA.anchorTokens, 0L, skA.semanticAnchorHash,
                ).size,
            )
            assertTrue(
                store.findPromoted(
                    "com.example.shop", "fp-product-b", skB.skeletonFingerprint,
                    skB.anchorTokens, 0L, skB.semanticAnchorHash,
                ).isEmpty(),
            )

            var l3CallsA = 0
            val routerA = AdaptiveDualBrainRouter(
                sessionId = "fork-run-a",
                taskGoal = "打开搜索",
                slowBrainL3 = l3Backend { l3CallsA++ },
                pathwayStore = store,
                modeProvider = { PathwayExecutionMode.ACTIVE },
            )
            val responseA = routerA.invoke(surfaceA, "p", Long.MAX_VALUE)
            assertEquals(0, l3CallsA)
            assertEquals(0L, responseA.usage.totalTokens)
            assertEquals(
                AdaptiveDualBrainRouter.TIER_FAST_PATHWAY,
                responseA.proposal.metadata[PathwayMatcher.META_BRAIN_TIER],
            )

            var l3CallsB = 0
            val routerB = AdaptiveDualBrainRouter(
                sessionId = "fork-run-b",
                taskGoal = "打开搜索",
                slowBrainL3 = l3Backend { l3CallsB++ },
                pathwayStore = store,
                modeProvider = { PathwayExecutionMode.ACTIVE },
            )
            val responseB = routerB.invoke(surfaceB, "p", Long.MAX_VALUE)
            assertEquals(1, l3CallsB)
            assertNotEquals(
                AdaptiveDualBrainRouter.TIER_FAST_PATHWAY,
                responseB.proposal.metadata[PathwayMatcher.META_BRAIN_TIER],
            )
            assertEquals(
                AdaptiveDualBrainRouter.TIER_CLOUD_SLOW_BRAIN,
                responseB.proposal.metadata[PathwayMatcher.META_BRAIN_TIER],
            )
        }
    }
}