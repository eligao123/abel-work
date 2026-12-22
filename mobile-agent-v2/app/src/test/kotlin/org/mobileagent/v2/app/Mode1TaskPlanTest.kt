package org.mobileagent.v2.app

import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.kernel.AntiDowngradeSessionController
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.kernel.EcdsaP256TokenSigner
import org.mobileagent.v2.kernel.EcdsaP256TokenVerifier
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
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.ScreenObserver
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1TaskPlanTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun `planning policy triggers on multi-platform and complex goals while skipping trivial actions`() {
        assertTrue(Mode1TaskPlanningPolicy.shouldDecompose("现在帮我打开所有平台比价找一条最便宜的铁质感最好的牛仔背带裤"))
        assertTrue(Mode1TaskPlanningPolicy.shouldDecompose("全网比价拿铁"))
        assertTrue(Mode1TaskPlanningPolicy.shouldDecompose("打开美团点一杯冰美式"))
        assertFalse(Mode1TaskPlanningPolicy.shouldDecompose("打开设置"))
        assertFalse(Mode1TaskPlanningPolicy.shouldDecompose("返回"))
        assertFalse(Mode1TaskPlanningPolicy.shouldDecompose("   "))
    }

    @Test
    fun `protocol parses task plan and step progress while rejecting invalid plans with exact usage`() {
        val req = CloudSlowBrainProtocol.buildTaskPlanRequestJson(
            model = "gpt-4o",
            taskGoal = "打开所有平台比价找一条最便宜的铁质感最好的牛仔背带裤",
            installedApps = listOf("淘宝", "京东", "拼多多"),
        )
        assertTrue("TASK_PLANNER" in req || "understoodGoal" in req)
        assertTrue("""INSTALLED_APPS\n淘宝, 京东, 拼多多""" in req)

        val validPlanJson = """
            {
              "understoodGoal": "在已安装购物平台对比硬挺质感牛仔背带裤价格并找出最便宜款",
              "steps": [
                {"title": "在淘宝搜索牛仔背带裤查看最低价与好评", "targetApp": "淘宝"},
                {"title": "在京东搜索同款比价", "targetApp": "京东"},
                {"title": "在拼多多比价并汇总推荐最划算款式", "targetApp": "拼多多"}
              ],
              "clarificationQuestion": null,
              "clarificationOptions": null
            }
        """.trimIndent()
        val parsed = CloudSlowBrainProtocol.parseTaskPlanResponseJson(CloudSlowBrainProtocolTest.envelope(validPlanJson))
        assertEquals(3, parsed.steps.size)
        assertEquals("淘宝", parsed.steps[0].targetApp)

        val surface = ObservedSurface(
            captureId = "cap-plan",
            monotonicNanos = 100L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "org.mobileagent.v2.app",
            viewportWidthPx = 1,
            viewportHeightPx = 1,
            isSecureFlagSuspected = false,
            surfaceFingerprint = "fp-plan",
        )
        val extracted = CloudSlowBrainProtocol.extractTaskPlan(parsed.toBrainResponse(surface, 10_000_000_000L))!!
        assertEquals(3, extracted.steps.size)

        // Check step progress extension fields on standard slow-brain action payload.
        val progressJson = """
            {"actionKind":"TAP","nodeId":"n0","xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":false,"summary":null,"planStepCompleted":1,"planNote":"淘宝最低 ¥79"}
        """.trimIndent()
        val parsedAction = CloudSlowBrainProtocol.parseResponseJson(CloudSlowBrainProtocolTest.envelope(progressJson))
        val (completedIdx, note) = CloudSlowBrainProtocol.extractPlanProgress(parsedAction.toBrainResponse(surface, 10_000_000_000L))
        assertEquals(1, completedIdx)
        assertEquals("淘宝最低 ¥79", note)

        // > 6 steps or blank title must fail with exact usage preserved.
        val sevenSteps = (1..7).joinToString(",") { """{"title":"Step $it","targetApp":null}""" }
        val tooManyStepsJson = """
            {"understoodGoal":"goal","steps":[$sevenSteps],"clarificationQuestion":null,"clarificationOptions":null}
        """.trimIndent()
        val err = assertThrows(RefusedResponseWithUsageException::class.java) {
            CloudSlowBrainProtocol.parseTaskPlanResponseJson(CloudSlowBrainProtocolTest.envelope(tooManyStepsJson))
        }
        assertEquals(TokenUsage(3L, 2L), err.usage)
    }

    @Test
    fun `plan model tracks progress notes and formats prompt checklist and voice summary`() {
        val initial = Mode1TaskPlan(
            understoodGoal = "三平台比价牛仔背带裤",
            steps = listOf(
                Mode1PlanStep(1, "淘宝搜索比价", "淘宝"),
                Mode1PlanStep(2, "京东搜索比价", "京东"),
                Mode1PlanStep(3, "汇总最便宜硬挺款", null),
            ),
        ).activateFirstPending()

        assertEquals(Mode1PlanStepStatus.IN_PROGRESS, initial.steps[0].status)
        assertTrue("收到，我已规划 3 步" in initial.formatVoiceSummary())

        val afterStep1 = initial.applyProgress(completedStepIndex = 1, note = "淘宝最低 ¥79")
        assertEquals(Mode1PlanStepStatus.DONE, afterStep1.steps[0].status)
        assertEquals("淘宝最低 ¥79", afterStep1.steps[0].note)
        assertEquals(Mode1PlanStepStatus.IN_PROGRESS, afterStep1.steps[1].status)
        val formatted = afterStep1.formatForPrompt()
        assertTrue("[x] 1. 淘宝搜索比价 (app=淘宝; note: 淘宝最低 ¥79)" in formatted)
        assertTrue("[>] 2. 京东搜索比价 (app=京东)" in formatted)
    }

    @Test
    fun `orchestrator plans complex goal launches planned app updates milestones and handles voice reporting`() {
        val dbFile = directory.resolve("plan-e2e.sqlite").toString()
        val store = JdbcSqliteStore.open(dbFile)
        try {
            var now = 1_000_000L
            val clock = object : Clock {
                override fun monotonicNanos(): Long = now
            }
            val keys = EcdsaP256TokenVerifier.generateKeyPair()
            val ledger = DurableActionLedger(store, clock, EcdsaP256TokenVerifier(keys.public))
            val budget = BudgetAndUsageGuard(store, 50_000, 30, 50_000, 30, clock)
            val audit = AuditLogStore(store)
            val bus = EmergencyStopBus()
            val events = mutableListOf<Mode1TaskEvent>()
            val prompts = mutableListOf<String>()
            val spoken = mutableListOf<String>()
            val reporter = ThrottledMode1VoiceReporter(
                speak = { spoken += it },
                canSpeak = { !bus.isKilled() },
                nowMillis = { now / 1_000_000L },
                suppressInitialStartedAnnouncement = true,
            )

            val launchedPkgs = mutableListOf<String>()
            val resolver = InstalledAppResolver(
                ownPackageName = "org.mobileagent.v2.app",
                queryLauncherEntries = {
                    listOf(
                        InstalledAppEntry("com.taobao.taobao", "淘宝"),
                        InstalledAppEntry("com.jingdong.app.mall", "京东"),
                    )
                },
                hasLaunchablePackage = { it in setOf("com.taobao.taobao", "com.jingdong.app.mall") },
                launchByPackage = { pkg, _ ->
                    launchedPkgs += pkg
                    true
                },
            )

            fun mkSurface(pkg: String, id: String, label: String): ObservedSurface = ObservedSurface(
                captureId = id,
                monotonicNanos = now,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = pkg,
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = listOf(
                    PrunedNode("btn-$id", text = label, bounds = RectPx(10, 10, 400, 120), clickable = true),
                    PrunedNode("lbl-$id", text = "信息 $label", bounds = RectPx(10, 140, 400, 220)),
                ),
                surfaceFingerprint = "fp-$id",
            )

            val desktop = mkSurface("com.android.launcher", "cap-home", "桌面")
            val taobao = mkSurface("com.taobao.taobao", "cap-tb", "搜索")
            val jingdong = mkSurface("com.jingdong.app.mall", "cap-jd", "推荐")

            var currentObs = desktop
            var executedCount = 0
            val controller = AntiDowngradeSessionController.mode1(
                object : ScreenObserver {
                    override fun observe(): ObservedSurface = currentObs
                },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult {
                        executedCount++
                        return ActionExecutionResult(true)
                    }
                },
            )
            bus.bindSession(controller)

            var brainCalls = 0
            var plannerAppsSeen: List<String> = emptyList()
            val orch = Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider {
                    val base = when {
                        launchedPkgs.isEmpty() -> desktop
                        executedCount == 0 -> taobao
                        else -> jingdong
                    }
                    val cap = Mode1Capture(base.copy(monotonicNanos = now), "ok".toByteArray())
                    currentObs = cap.surface
                    cap
                },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        brainCalls++
                        prompts += prompt
                        return if (brainCalls == 1) {
                            CloudSlowBrainProtocol.parseResponseJson(
                                CloudSlowBrainProtocolTest.envelope(
                                    """{"actionKind":"TAP","nodeId":"btn-cap-tb","xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":false,"summary":null,"planStepCompleted":1,"planNote":"淘宝最低 ¥79"}""",
                                ),
                            ).toBrainResponse(surface, deadlineNanos)
                        } else {
                            CloudSlowBrainProtocol.parseResponseJson(
                                CloudSlowBrainProtocolTest.envelope(
                                    """{"actionKind":null,"nodeId":null,"xPx":null,"yPx":null,"endXPx":null,"endYPx":null,"text":null,"done":true,"summary":"淘宝 ¥79 更便宜且纯棉硬挺","planStepCompleted":2,"planNote":"京东 ¥99"}""",
                                ),
                            ).toBrainResponse(surface, deadlineNanos)
                        }
                    }
                },
                budgetGuard = budget,
                session = controller,
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { sessionId, proposal, hash, _ ->
                    val token = DurableActionLedger.signCanonical(
                        EcdsaP256TokenSigner(keys.private),
                        sessionId,
                        proposal.actionId,
                        currentObs.surfaceFingerprint,
                        hash,
                        proposal.monotonicDeadlineNanos,
                    )
                    L2ApprovalResult.approved(token, L2AuthMethod.BIOMETRIC)
                },
                emergencyKilled = bus::isKilled,
                clock = clock,
                auditLog = audit,
                appResolver = resolver,
                sleep = { delay -> now += delay * 1_000_000L },
                ownPackageName = "org.mobileagent.v2.app",
                onTaskEvent = { ev ->
                    events += ev
                    reporter.onEvent(ev)
                },
                taskPlannerBackend = { apps ->
                    plannerAppsSeen = apps
                    object : SlowBrainBackend {
                        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                            return CloudSlowBrainProtocol.parseTaskPlanResponseJson(
                                CloudSlowBrainProtocolTest.envelope(
                                    """{"understoodGoal":"打开购物平台比价牛仔背带裤","steps":[{"title":"淘宝搜牛仔背带裤看价格","targetApp":"淘宝"},{"title":"京东对比价格汇总","targetApp":"京东"}],"clarificationQuestion":null,"clarificationOptions":null}""",
                                ),
                            ).toBrainResponse(surface, deadlineNanos)
                        }
                    }
                },
            )

            val res = orch.run("t-plan", "现在帮我打开所有平台比价找一条最便宜的牛仔背带裤", maxSteps = 5, sessionId = "s-plan")
            assertTrue(res.completed)
            assertEquals(listOf("淘宝", "京东"), plannerAppsSeen)
            assertEquals(listOf("com.taobao.taobao"), launchedPkgs)
            assertEquals(2, brainCalls)
            assertTrue("TASK_PLAN\ngoal=打开购物平台比价牛仔背带裤\n[>] 1. 淘宝搜牛仔背带裤看价格" in prompts[0])
            assertTrue("TASK_PLAN\ngoal=打开购物平台比价牛仔背带裤\n[x] 1. 淘宝搜牛仔背带裤看价格 (app=淘宝; note: 淘宝最低 ¥79)\n[>] 2. 京东对比价格汇总" in prompts[1])
            assertTrue(events.any { it is Mode1TaskEvent.PlanCreated })
            assertEquals(2, events.count { it is Mode1TaskEvent.PlanUpdated })
            assertTrue(spoken.any { "收到，我已规划 2 步" in it })
            assertTrue(spoken.last().startsWith("任务已完成："))
            // Budget accounted 1 planning call + 2 slow brain calls = 3 invocations * 5 tokens = 15 tokens.
            assertEquals(15L, budget.snapshot("t-plan").taskTokens)
        } finally {
            store.close()
        }
    }

    @Test
    fun `planner transient protocol failure falls back cleanly to reactive execution`() {
        val dbFile = directory.resolve("plan-fallback.sqlite").toString()
        val store = JdbcSqliteStore.open(dbFile)
        try {
            var now = 1_000_000L
            val clock = object : Clock {
                override fun monotonicNanos(): Long = now
            }
            val keys = EcdsaP256TokenVerifier.generateKeyPair()
            val ledger = DurableActionLedger(store, clock, EcdsaP256TokenVerifier(keys.public))
            val budget = BudgetAndUsageGuard(store, 50_000, 30, 50_000, 30, clock)
            val bus = EmergencyStopBus()
            val s = ObservedSurface(
                captureId = "cap-1",
                monotonicNanos = now,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.example.shop",
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = listOf(
                    PrunedNode("n1", text = "A", bounds = RectPx(0, 0, 100, 100), clickable = true),
                    PrunedNode("n2", text = "B", bounds = RectPx(0, 100, 100, 200)),
                ),
                surfaceFingerprint = "fp-1",
            )
            val controller = AntiDowngradeSessionController.mode1(
                object : ScreenObserver {
                    override fun observe(): ObservedSurface = s
                },
                object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult = ActionExecutionResult(true)
                },
            )
            bus.bindSession(controller)
            val orch = Mode1TaskOrchestrator(
                captureProvider = SurfaceCaptureProvider { Mode1Capture(s.copy(monotonicNanos = now), "ok".toByteArray()) },
                slowBrain = object : SlowBrainBackend {
                    override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                        assertFalse("TASK_PLAN" in prompt)
                        return BrainResponse(
                            proposal = ActionProposal("a1", "s", surface.captureId, deadlineNanos, ActionKind.UNKNOWN, expectedSurfaceFingerprint = surface.surfaceFingerprint),
                            usage = TokenUsage(2, 2),
                            done = true,
                            summary = "兜底完成",
                        )
                    }
                },
                budgetGuard = budget,
                session = controller,
                ledger = ledger,
                gate2 = Gate2ActionVerifier(clock),
                approval = L2ApprovalProvider { _, _, _, _ -> null },
                emergencyKilled = bus::isKilled,
                clock = clock,
                sleep = { delay -> now += delay * 1_000_000L },
                ownPackageName = "org.mobileagent.v2.app",
                taskPlannerBackend = {
                    object : SlowBrainBackend {
                        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                            throw RefusedResponseWithUsageException(TokenUsage(2, 1), "PROTOCOL_ERROR: malformed")
                        }
                    }
                },
            )

            val res = orch.run("t-fb", "打开商城比价并买最便宜的那一条", maxSteps = 3, sessionId = "s-fb")
            assertTrue(res.completed)
            assertEquals("兜底完成", res.summary)
        } finally {
            store.close()
        }
    }
}
