package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EffortAwareSlowBrainBackend
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.world.TaskPlanSlice
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import org.mobileagent.v2.app.world.WorldTransitionRecord
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.UtcDateProvider
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

class FunnelM2M3Test {

    @TempDir
    lateinit var tempDir: Path

    private val clock = object : Clock {
        override fun monotonicNanos(): Long = System.nanoTime()
    }

    private fun surface(
        pkg: String = "com.sankuai.meituan",
        fp: String = "fp-home-01",
        nodes: List<PrunedNode> = defaultSearchNodes(),
        vpW: Int = 1080,
        vpH: Int = 2400,
        secure: Boolean = false,
        windowState: WindowSecurityState = if (secure) WindowSecurityState.SUSPECTED_PROTECTED else WindowSecurityState.CONFIRMED_SAFE,
    ): ObservedSurface = ObservedSurface(
        captureId = "cap-${UUID.randomUUID().toString().take(8)}",
        monotonicNanos = 1_000_000L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = pkg,
        viewportWidthPx = vpW,
        viewportHeightPx = vpH,
        isSecureFlagSuspected = secure,
        nodes = nodes,
        surfaceFingerprint = fp,
        windowSecurityState = windowState,
    )

    private fun defaultSearchNodes(): List<PrunedNode> = listOf(
        PrunedNode(
            nodeId = "n_search_bar",
            text = "搜索商家或商品",
            className = "android.widget.TextView",
            bounds = RectPx(120, 180, 920, 280),
            clickable = true,
            semanticRole = "search_box",
        ),
        PrunedNode(
            nodeId = "n_food_tab",
            text = "外卖",
            className = "android.widget.TextView",
            bounds = RectPx(80, 420, 260, 520),
            clickable = true,
            semanticRole = "tab",
        ),
    )

    private fun tapProposal(surface: ObservedSurface, nodeId: String = "n_search_bar"): ActionProposal {
        val node = surface.nodeById(nodeId)
        val cx = node?.let { (it.bounds.left + it.bounds.right) / 2 } ?: 500
        val cy = node?.let { (it.bounds.top + it.bounds.bottom) / 2 } ?: 230
        return ActionProposal(
            actionId = UUID.randomUUID().toString(),
            sessionId = "test-l3",
            captureId = surface.captureId,
            monotonicDeadlineNanos = Long.MAX_VALUE,
            actionKind = ActionKind.TAP,
            nodeId = nodeId,
            xPx = cx,
            yPx = cy,
            expectedSurfaceFingerprint = surface.surfaceFingerprint,
        )
    }

    @Test
    fun storePromotesAfterThreeDistinctSessionsDemotesAfterTwoSurprisesAndPreservesWorldCasChain() {
        val dbPath = tempDir.resolve("funnel_store.db").toString()
        JdbcSqliteStore.open(dbPath).use { sqlite ->
            val worldCas = WorldTransitionCasStore(sqlite)
            worldCas.append(
                WorldTransitionRecord(
                    entryId = "ca08741f-8849-4d22-ae5c-f893c38f43ec",
                    sessionId = "s0",
                    taskId = "t0",
                    stepIndex = 1,
                    recordedAtMs = 1000L,
                    monotonicNanos = 1000L,
                    taskPlan = TaskPlanSlice(planGoalSummary = "test", totalSteps = 1),
                    beforePackage = "com.sankuai.meituan",
                    beforeSurfaceFingerprint = "fp-home-01",
                    beforeNodeCount = 2,
                    beforeRawBytes = 100,
                    beforeDehydratedBytes = 50,
                    beforeUiSummary = "home",
                    actionId = "a1",
                    actionKind = "TAP",
                    actionTargetSummary = "search",
                    gate1Status = "PASS",
                    gate2Status = "PASS",
                    riskLevel = "L1_LOW",
                    promptTokens = 100,
                    completionTokens = 20,
                    afterPackage = "com.sankuai.meituan",
                    afterSurfaceFingerprint = "fp-search-02",
                    afterNodeCount = 3,
                    afterUiSummary = "search",
                    outcomeCode = "SUCCESS",
                ),
            )

            val store = SemanticPathwayStore(sqlite)
            val anchor = PathwayAnchorSignature(
                semanticRole = "search_box",
                classSimpleName = "TextView",
                sanitizedLabel = "搜索商家或商品",
                clickable = true,
                viewportBucketX = 481,
                viewportBucketY = 95,
            )

            // Session 1 repeated twice must stay clean_streak = 1 (distinct session gate).
            val e1a = store.recordCleanObservation("sess-1", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02")
            val e1b = store.recordCleanObservation("sess-1", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02")
            assertEquals(PathwayStatus.CANDIDATE, e1a.status)
            assertEquals(1, e1b.cleanStreak)

            // Session 2 -> streak 2, still CANDIDATE
            val e2 = store.recordCleanObservation("sess-2", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02")
            assertEquals(PathwayStatus.CANDIDATE, e2.status)
            assertEquals(2, e2.cleanStreak)

            // Session 3 -> streak 3, PROMOTED!
            val e3 = store.recordCleanObservation("sess-3", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02")
            assertEquals(PathwayStatus.PROMOTED, e3.status)
            assertEquals(3, e3.cleanStreak)
            assertEquals(1, store.findPromoted("com.sankuai.meituan", "fp-home-01").size)

            // 1st surprise keeps PROMOTED; 2nd consecutive surprise demotes to DEMOTED!
            val s1 = store.recordSurprise(e3.pathwayId)
            assertEquals(PathwayStatus.PROMOTED, s1?.status)
            assertEquals(1, s1?.surpriseCount)

            val s2 = store.recordSurprise(e3.pathwayId)
            assertEquals(PathwayStatus.DEMOTED, s2?.status)
            assertEquals(0, s2?.cleanStreak)
            assertTrue(store.findPromoted("com.sankuai.meituan", "fp-home-01").isEmpty())

            // Re-teaching after DEMOTED restarts cleanly at CANDIDATE streak=1.
            val retaught = store.recordCleanObservation("sess-4", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-03")
            assertEquals(PathwayStatus.CANDIDATE, retaught.status)
            assertEquals(1, retaught.cleanStreak)
            assertEquals(0, retaught.surpriseCount)
            assertEquals("fp-search-03", retaught.expectedNextFp)

            // World CAS chain untouched and 100% intact.
            assertTrue(worldCas.verifyChainIntegrity().valid)
        }
    }

    @Test
    fun distillerRejectsHighRiskBlacklist100PercentAndExportsSanitizedTrajectories() {
        val dbPath = tempDir.resolve("distiller.db").toString()
        JdbcSqliteStore.open(dbPath).use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val distiller = CasExperienceDistiller(store)
            val nextSurface = surface(fp = "fp-next")

            val forbiddenLabels = listOf(
                "立即购买", "提交订单", "去结算", "立即打车", "呼叫快车",
                "立即支付", "确认付款", "开通免密", "授权登录", "获取验证码",
            )
            val badObs = forbiddenLabels.mapIndexed { idx, label ->
                val node = PrunedNode(
                    nodeId = "bad_$idx",
                    text = label,
                    className = "android.widget.Button",
                    bounds = RectPx(200, 2000, 880, 2140),
                    clickable = true,
                    semanticRole = "button",
                )
                val before = surface(fp = "fp-bad-$idx", nodes = listOf(node))
                SessionStepObservation(
                    stepIndex = idx + 1,
                    beforeSurface = before,
                    proposal = tapProposal(before, node.nodeId),
                    subgoalTag = "TAP_BAD",
                    brainTier = "CLOUD_SLOW_BRAIN",
                    executed = true,
                    afterSurface = nextSurface,
                )
            } + listOf(
                // Forbidden ActionKind.PAY even with innocuous label
                run {
                    val before = surface(fp = "fp-pay-kind")
                    SessionStepObservation(
                        stepIndex = 90,
                        beforeSurface = before,
                        proposal = tapProposal(before, "n_search_bar").copy(actionKind = ActionKind.PAY),
                        subgoalTag = "PAY",
                        brainTier = "CLOUD_SLOW_BRAIN",
                        executed = true,
                        afterSurface = nextSurface,
                    )
                },
                // Sensitive node
                run {
                    val sensitiveNode = PrunedNode(
                        nodeId = "n_pwd",
                        text = "输入框",
                        className = "android.widget.EditText",
                        bounds = RectPx(100, 500, 900, 600),
                        editable = true,
                        sensitive = true,
                    )
                    val before = surface(fp = "fp-sensitive", nodes = listOf(sensitiveNode))
                    SessionStepObservation(
                        stepIndex = 91,
                        beforeSurface = before,
                        proposal = tapProposal(before, "n_pwd"),
                        subgoalTag = "TYPE_INPUT",
                        brainTier = "CLOUD_SLOW_BRAIN",
                        executed = true,
                        afterSurface = nextSurface,
                    )
                },
                // FLAG_SECURE surface
                run {
                    val before = surface(fp = "fp-secure", secure = true)
                    SessionStepObservation(
                        stepIndex = 92,
                        beforeSurface = before,
                        proposal = tapProposal(before, "n_search_bar"),
                        subgoalTag = "OPEN_SEARCH",
                        brainTier = "CLOUD_SLOW_BRAIN",
                        executed = true,
                        afterSurface = nextSurface,
                    )
                },
            )

            val resBad = distiller.distillSession(
                sessionId = "s-bad",
                goal = "下单测试",
                completed = true,
                hadSecurityAlerts = false,
                observations = badObs,
            )
            assertEquals(0, resBad.distilledEdges)
            assertEquals(0, resBad.trajectoriesSaved)
            assertEquals(badObs.size, resBad.rejectedBlacklist)

            // Non-completed or alerted session must also be completely skipped.
            val cleanBefore = surface(fp = "fp-clean-1")
            val cleanObs = listOf(
                SessionStepObservation(
                    stepIndex = 1,
                    beforeSurface = cleanBefore,
                    proposal = tapProposal(cleanBefore, "n_search_bar"),
                    subgoalTag = "OPEN_SEARCH",
                    brainTier = "CLOUD_SLOW_BRAIN",
                    executed = true,
                    afterSurface = nextSurface,
                ),
            )
            assertEquals(
                "SESSION_NOT_COMPLETED",
                distiller.distillSession("s-inc", "打开美团搜咖啡", completed = false, hadSecurityAlerts = false, cleanObs).skippedReason,
            )
            assertEquals(
                "SESSION_HAD_SECURITY_ALERTS",
                distiller.distillSession("s-alert", "打开美团搜咖啡", completed = true, hadSecurityAlerts = true, cleanObs).skippedReason,
            )

            // Clean completed session records edge + PII-free JSONL trajectory.
            val ok = distiller.distillSession("s-ok-1", "打开美团搜瑞幸咖啡", completed = true, hadSecurityAlerts = false, cleanObs)
            assertEquals(1, ok.distilledEdges)
            assertEquals(1, ok.trajectoriesSaved)
            assertEquals(0, ok.rejectedBlacklist)
            val jsonl = store.exportTrajectoriesJsonl(10)
            assertTrue(jsonl.contains("OPEN_SEARCH"))
            assertTrue(jsonl.contains("com.sankuai.meituan"))
        }
    }

    @Test
    fun pathwayMatcherHandlesCrossResolutionDynamicGoalQueryAndAmbiguityGuard() {
        val anchor = PathwayAnchorSignature(
            semanticRole = "search_box",
            classSimpleName = "TextView",
            sanitizedLabel = "搜索商家或商品",
            clickable = true,
            viewportBucketX = 481,
            viewportBucketY = 95,
        )
        val edge = SemanticPathwayEdge(
            pathwayId = "pw-search",
            packageName = "com.sankuai.meituan",
            fromSurfaceFp = "fp-home-01",
            subgoalTag = "OPEN_SEARCH",
            actionType = ActionKind.TAP,
            anchor = anchor,
            expectedNextFp = "fp-search-02",
            status = PathwayStatus.PROMOTED,
            cleanStreak = 4,
            surpriseCount = 0,
            lastSessionId = "s3",
            distinctSessions = listOf("s1", "s2", "s3"),
            totalHits = 2,
            updatedAtMs = 100L,
        )

        // Higher-res device (1440x3200) -> proportional box matches cleanly!
        val hiResSurface = surface(
            vpW = 1440,
            vpH = 3200,
            nodes = listOf(
                PrunedNode(
                    nodeId = "n_hi_search",
                    text = "搜索商家或商品",
                    className = "android.widget.TextView",
                    bounds = RectPx(160, 240, 1220, 360),
                    clickable = true,
                    semanticRole = "search_box",
                ),
            ),
        )
        val hiMatch = PathwayMatcher.match(hiResSurface, edge, "打开美团搜咖啡")
        assertTrue(hiMatch is PathwayMatchResult.Matched)
        assertEquals("n_hi_search", (hiMatch as PathwayMatchResult.Matched).matchedNode?.nodeId)

        // Dynamic TYPE_TEXT {{GOAL_QUERY}} extracts new query from current goal!
        val typeEdge = edge.copy(
            pathwayId = "pw-type",
            actionType = ActionKind.TYPE_TEXT,
            subgoalTag = "TYPE_SEARCH_QUERY",
            anchor = PathwayAnchorSignature(
                semanticRole = "input",
                classSimpleName = "EditText",
                sanitizedLabel = "输入关键词",
                editable = true,
                viewportBucketX = 450,
                viewportBucketY = 100,
                typedTextTemplate = PathwayAnchorSignature.GOAL_QUERY_PLACEHOLDER,
            ),
        )
        val editSurface = surface(
            nodes = listOf(
                PrunedNode(
                    nodeId = "n_edit",
                    text = "输入关键词",
                    className = "android.widget.EditText",
                    bounds = RectPx(120, 190, 860, 290),
                    editable = true,
                    semanticRole = "input",
                ),
            ),
        )
        val typeMatch = PathwayMatcher.match(editSurface, typeEdge, "打开美团搜霸王茶姬")
        assertTrue(typeMatch is PathwayMatchResult.Matched)
        assertEquals("霸王茶姬", (typeMatch as PathwayMatchResult.Matched).resolvedText)

        // Ambiguous tie (two identical buttons) -> S2 AnchorMissing, never blindly clicks!
        val ambigSurface = surface(
            nodes = listOf(
                PrunedNode("n1", "搜索商家或商品", className = "android.widget.TextView", bounds = RectPx(120, 180, 920, 280), clickable = true, semanticRole = "search_box"),
                PrunedNode("n2", "搜索商家或商品", className = "android.widget.TextView", bounds = RectPx(120, 200, 920, 300), clickable = true, semanticRole = "search_box"),
            ),
        )
        val ambigRes = PathwayMatcher.match(ambigSurface, edge, "打开美团搜咖啡")
        assertTrue(ambigRes is PathwayMatchResult.AnchorMissing)
        assertTrue((ambigRes as PathwayMatchResult.AnchorMissing).reason.startsWith("ANCHOR_AMBIGUOUS"))
    }

    @Test
    fun surpriseDetectorTriggersS4OverS1AndS3AndDetectsDriftAndSemanticFork() {
        val pending = PendingL1Execution("pw-1", expectedNextFp = "fp-expected", subgoalTag = "OPEN_SEARCH")

        // S4 checkout CTA overrides even S1 drift!
        val checkoutSurface = surface(
            fp = "fp-unexpected-checkout",
            nodes = listOf(
                PrunedNode("n_pay", "去结算", className = "android.widget.Button", bounds = RectPx(700, 2100, 1020, 2240), clickable = true),
            ),
        )
        val s4 = SurpriseDetector.detectPreDecision(checkoutSurface, pending)
        assertEquals(SurpriseKind.S4_GATE_BOUNDARY, s4?.kind)
        assertTrue(s4?.forceSlowBrainL3 == true)

        // S1 drift when actual fp != expectedNextFp on normal page
        val driftSurface = surface(fp = "fp-popup-unexpected")
        val s1 = SurpriseDetector.detectPreDecision(driftSurface, pending)
        assertEquals(SurpriseKind.S1_DRIFT, s1?.kind)
        assertFalse(s1?.forceSlowBrainL3 == true)

        // S3 semantic fork on minimum-order shortfall / multi-SKU spec screen
        val forkSurface = surface(
            fp = "fp-expected",
            nodes = listOf(
                PrunedNode("n_fork", "还差¥12起送，去凑单", className = "android.widget.TextView", bounds = RectPx(100, 2100, 600, 2200), clickable = true),
            ),
        )
        val s3 = SurpriseDetector.detectPreDecision(forkSurface, pending)
        assertEquals(SurpriseKind.S3_SEMANTIC_FORK, s3?.kind)
    }

    @Test
    fun routerShadowModeLogsAgreementWithoutTakingControl() {
        val dbPath = tempDir.resolve("shadow.db").toString()
        JdbcSqliteStore.open(dbPath).use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val sHome = surface(fp = "fp-home-01")
            val anchor = PathwayAnchorSignature("search_box", "TextView", "搜索商家或商品", clickable = true, viewportBucketX = 481, viewportBucketY = 95)
            for (i in 1..3) {
                store.recordCleanObservation("seed-$i", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02")
            }

            val l3Calls = AtomicInteger(0)
            val fakeL3 = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    l3Calls.incrementAndGet()
                    return BrainResponse(tapProposal(surface, "n_search_bar"), TokenUsage(4200L, 180L))
                }
            }

            val router = AdaptiveDualBrainRouter(
                sessionId = "shadow-run-1",
                taskGoal = "打开美团搜咖啡",
                slowBrainL3 = fakeL3,
                pathwayStore = store,
                modeProvider = { PathwayExecutionMode.SHADOW },
            )
            val resp = router.invoke(sHome, "prompt", Long.MAX_VALUE)
            assertEquals(1, l3Calls.get())
            assertEquals(4380L, resp.usage.totalTokens)
            assertEquals("CLOUD_SLOW_BRAIN", resp.proposal.metadata[PathwayMatcher.META_BRAIN_TIER])

            val stats = store.stats()
            assertEquals(1L, stats.shadowCandidates)
            assertEquals(1L, stats.shadowAgreements)
            assertEquals(100, stats.shadowAgreementRatePct)
            assertEquals(4380L, stats.estimatedSavedTokens)
        }
    }

    @Test
    fun routerActiveModeExecutesL1ZeroTokenThroughBudgetGuardHandlesDriftsS4AndL2TwoStepEscalation() {
        val dbPath = tempDir.resolve("active.db").toString()
        JdbcSqliteStore.open(dbPath).use { sqlite ->
            val store = SemanticPathwayStore(sqlite)
            val anchor = PathwayAnchorSignature("search_box", "TextView", "搜索商家或商品", clickable = true, viewportBucketX = 481, viewportBucketY = 95)
            lateinit var promotedId: String
            for (i in 1..3) {
                promotedId = store.recordCleanObservation(
                    "seed-$i", "com.sankuai.meituan", "fp-home-01", "OPEN_SEARCH", ActionKind.TAP, anchor, "fp-search-02",
                ).pathwayId
            }

            val l3Calls = AtomicInteger(0)
            val l2Calls = AtomicInteger(0)
            val fakeL3 = object : EffortAwareSlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    l3Calls.incrementAndGet()
                    return BrainResponse(tapProposal(surface, surface.nodes.first().nodeId), TokenUsage(3000L, 100L))
                }
                override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend = this
            }
            val escalatingL2 = object : OrchestratorBackend {
                override val backendTag: String = "CLOUD_FLASH"
                override fun decide(input: OrchestratorCompactInput, deadlineNanos: Long): OrchestratorDecisionOutput {
                    l2Calls.incrementAndGet()
                    return OrchestratorDecisionOutput(
                        decision = OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN,
                        escalationReason = "NEED_L3",
                        usage = TokenUsage(200L, 20L),
                        backendTag = backendTag,
                    )
                }
            }

            val budgetGuard = BudgetAndUsageGuard(
                store = sqlite,
                taskTokenLimit = 50_000L,
                taskStepLimit = 20L,
                dailyTokenLimit = 200_000L,
                dailyStepLimit = 100L,
                clock = clock,
                dateProvider = UtcDateProvider { "2026-12-03" },
            )

            var killed = false
            val router = AdaptiveDualBrainRouter(
                sessionId = "active-run-1",
                taskGoal = "打开美团搜咖啡",
                slowBrainL3 = fakeL3,
                pathwayStore = store,
                modeProvider = { PathwayExecutionMode.ACTIVE },
                l2BackendProvider = { escalatingL2 },
                emergencyKilled = { killed },
                enableL2WithoutCandidates = true,
            )

            // Step 1: L1 PROMOTED edge executes at 0 Token and passes real BudgetAndUsageGuard!
            val step1Surface = surface(fp = "fp-home-01")
            val guarded1 = budgetGuard.invokeWithBudget(
                taskId = "active-run-1",
                surface = step1Surface,
                prompt = "p1",
                backend = router.withReasoningEffort(ReasoningEffort.MEDIUM),
                deadlineNanos = clock.monotonicNanos() + 30_000_000_000L,
            )
            assertTrue(guarded1.accepted)
            assertEquals(0L, guarded1.response?.usage?.totalTokens)
            assertEquals("FAST_PATHWAY", guarded1.response?.proposal?.metadata?.get(PathwayMatcher.META_BRAIN_TIER))
            assertEquals(0, l3Calls.get())
            assertEquals(0, l2Calls.get())

            // Step 2: Unexpected surface fp triggers S1_DRIFT -> L2 called (escalates) -> L3 called with combined exact usage!
            val driftSurface1 = surface(fp = "fp-ad-popup-1")
            val resp2 = router.withReasoningEffort(ReasoningEffort.HIGH).invoke(driftSurface1, "p2", Long.MAX_VALUE)
            assertEquals(1, l2Calls.get())
            assertEquals(1, l3Calls.get())
            assertEquals(3200L, resp2.usage.promptTokens) // 200 (L2) + 3000 (L3) exact sum!
            assertEquals(120L, resp2.usage.completionTokens) // 20 (L2) + 100 (L3) exact sum!
            assertEquals(1, store.getById(promotedId)?.surpriseCount)

            // Step 3: Stay on same surface fp -> L2 escalates 2nd consecutive time -> counter reaches 2.
            router.invoke(driftSurface1, "p3", Long.MAX_VALUE)
            assertEquals(2, l2Calls.get())
            assertEquals(2, l3Calls.get())

            // Step 4: Still same surface fp -> consecutiveL2NonConverge == 2 -> L2 BYPASSED, straight to L3!
            router.invoke(driftSurface1, "p4", Long.MAX_VALUE)
            assertEquals(2, l2Calls.get()) // did NOT call L2 again!
            assertEquals(3, l3Calls.get())

            // Step 5: S4 Gate Boundary (checkout) forces direct L3 bypass even on new surface!
            val checkoutSurface = surface(
                fp = "fp-checkout-99",
                nodes = listOf(PrunedNode("n_pay", "立即支付", className = "android.widget.Button", bounds = RectPx(600, 2100, 1020, 2240), clickable = true)),
            )
            router.invoke(checkoutSurface, "p5", Long.MAX_VALUE)
            assertEquals(2, l2Calls.get()) // L2 bypassed on S4!
            assertEquals(4, l3Calls.get())

            // Step 6: Emergency stop aborts immediately without calling any backend!
            killed = true
            assertThrows(IllegalStateException::class.java) {
                router.invoke(step1Surface, "p6", Long.MAX_VALUE)
            }
            assertEquals(4, l3Calls.get())

            val finalStats = store.stats()
            assertEquals(1L, finalStats.activeL1Hits)
            assertEquals(1L, finalStats.surpriseS1)
            assertEquals(1L, finalStats.surpriseS4)
            assertTrue(finalStats.estimatedSavedTokens >= AdaptiveDualBrainRouter.ESTIMATED_SAVED_TOKENS_PER_L1_STEP)
        }
    }
}
