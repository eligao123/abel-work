package org.mobileagent.v2.app.fastbrain

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.L2ApprovalProvider
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.Mode1TaskOrchestrator
import org.mobileagent.v2.app.SurfaceCaptureProvider
import org.mobileagent.v2.app.TaskRunResult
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
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Pure-JVM tests for [Mode1FastBrainFirstHopCoordinator] (zero `.so` loaded). */
class Mode1FastBrainFirstHopCoordinatorTest {

    private class FakeSystemProbe(
        private val fingerprint: DeviceFingerprint = DeviceFingerprint("samsung", "SM-S9210", 34, "samsung"),
        private val apps: List<LocalAppEntry> = listOf(
            LocalAppEntry("com.sankuai.meituan", "美团", listOf("美团", "meituan")),
            LocalAppEntry("com.jingdong.app.mall", "京东", listOf("京东", "jd")),
            LocalAppEntry("com.eg.android.AlipayGphone", "支付宝", listOf("支付宝", "alipay")),
        ),
    ) : FastBrainSystemProbe {
        override fun deviceFingerprint(): DeviceFingerprint = fingerprint
        override fun ownPackageName(): String = "org.mobileagent.v2.app"
        override fun queryLauncherApps(): List<LocalAppEntry> = apps
        override fun hasLaunchablePackage(packageName: String): Boolean = apps.any { it.packageName == packageName }
        override fun resolveIntentHandler(intentSpec: StandardIntentSpec): String? = "com.android.system"
        override fun probeTorchCameraId(): String = "0"
        override fun probeAudioControlAvailable(): Boolean = true
        override fun probeBatteryAvailable(): Boolean = true
        override fun probeStorageMemoryAvailable(): Boolean = true
        override fun probeThermalApiAvailable(): Boolean = true
        override fun probeAccessibilityGlobalActions(): GlobalActionCapabilities = GlobalActionCapabilities.forSdk(34)
        override fun isTargetSdkVisibilityRestricted(): Boolean = false
    }

    private class RecordingExecutor : FastBrainActionExecutor {
        val actions = mutableListOf<String>()

        override fun queryBatterySummary(): String = "当前电量 91%".also { actions += "L0:battery" }
        override fun queryVolumeSummary(): String = "媒体音量 50%".also { actions += "L0:volume" }
        override fun queryStorageMemoryThermalSummary(): String = "可用存储 50.0 GB".also { actions += "L0:health" }
        override fun launchApp(packageName: String, activityName: String?): Boolean {
            actions += "LAUNCH:$packageName"
            return true
        }
        override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean {
            actions += "TORCH:$cameraId:$enabled"
            return true
        }
        override fun setVolume(directionOrPercent: String): Boolean = true.also { actions += "VOL:$directionOrPercent" }
        override fun setRingerMode(mode: String): Boolean = true.also { actions += "RINGER:$mode" }
        override fun dispatchMediaKey(command: String): Boolean = true.also { actions += "MEDIA:$command" }
        override fun performGlobalAction(actionKind: FastBrainActionKind): Boolean = true.also { actions += "GLOBAL:${actionKind.name}" }
        override fun openCameraPreview(targetPackage: String?): Boolean = true.also { actions += "CAMERA" }
        override fun openRecorderUi(targetPackage: String?): Boolean = true.also { actions += "RECORDER" }
        override fun openDialerDraft(phoneNumber: String?): Boolean = true.also { actions += "DIAL" }
        override fun openSmsDraft(recipient: String?, body: String?): Boolean = true.also { actions += "SMS" }
        override fun openCalendarDraft(title: String?): Boolean = true.also { actions += "CAL" }
        override fun openMapQuery(query: String): Boolean = true.also { actions += "MAP:$query" }
        override fun openHttpsUrl(url: String): Boolean = true.also { actions += "HTTPS:$url" }
        override fun writeClipboard(text: String): Boolean = true.also { actions += "CLIP" }
        override fun openShareSheet(text: String): Boolean = true.also { actions += "SHARE" }
        override fun addLocalNote(content: String): Boolean = true.also { actions += "NOTE:$content" }
    }

    private fun buildFixture(
        tempDir: Path,
        dbName: String,
        probe: FastBrainSystemProbe = FakeSystemProbe(),
    ): Triple<JdbcSqliteStore, RecordingExecutor, Pair<EmergencyStopBus, FastBrainPrimitiveRouter>> {
        val db = JdbcSqliteStore.open(tempDir.resolve(dbName).toString())
        val catalog = SqliteFastBrainCatalogStore(db)
        FastBrainBootstrapScanner(catalog, probe, nowEpochMs = { 10_000L }).bootstrapIfNeeded()
        val executor = RecordingExecutor()
        val bus = EmergencyStopBus()
        val router = FastBrainPrimitiveRouter(catalog, executor, emergencyStopBus = bus)
        return Triple(db, executor, bus to router)
    }

    @Test
    fun spokenAppPrefixesLaunchInstalledPackagesAndKeepResidualGoals(@TempDir tempDir: Path) {
        val meituan = LocalAppEntry("com.sankuai.meituan", "美团", listOf("美团"))
        val taobao = LocalAppEntry("com.taobao.taobao", "淘宝", listOf("淘宝"))
        val (db, executor, pair) = buildFixture(tempDir, "spoken-launch.sqlite", FakeSystemProbe(apps = listOf(meituan, taobao)))
        val (bus, router) = pair
        db.use {
            val coordinator = Mode1FastBrainFirstHopCoordinator(router, bus)
            val cases = listOf(
                Triple("我想打开美团去对比平台价格", meituan.packageName, "去对比平台价格"),
                Triple("我要打开淘宝搜咖啡", taobao.packageName, "搜咖啡"),
                Triple("想去美团比一下价", meituan.packageName, "比一下价"),
                Triple("想用淘宝搜咖啡", taobao.packageName, "搜咖啡"),
                Triple("帮我看看美团的咖啡", meituan.packageName, "的咖啡"),
                Triple("麻烦帮我打开淘宝搜咖啡", taobao.packageName, "搜咖啡"),
            )
            for ((utterance, packageName, goal) in cases) {
                val plan = coordinator.evaluateFirstHop(utterance) as FirstHopPlan.ProceedToSlowBrain
                assertTrue(plan.wasFastBrainHandoff, utterance)
                assertEquals("fast.open_app", plan.routeResult.metadata["intent_id"], utterance)
                assertEquals(packageName, plan.routeResult.metadata["package_name"], utterance)
                assertEquals(packageName, plan.handoffRequest.preLaunchedPackage, utterance)
                assertEquals(goal, plan.handoffRequest.effectiveGoal, utterance)
            }
            assertEquals(cases.map { "LAUNCH:${it.second}" }, executor.actions)
        }
    }

    @Test
    fun flashlightExecutesAtZeroTokensWithZeroSlowBrainCalls(@TempDir tempDir: Path) {
        val (db, executor, pair) = buildFixture(tempDir, "torch.sqlite")
        val (bus, router) = pair
        db.use {
            val slowBrainCalls = AtomicInteger(0)
            val totalTokens = AtomicLong(0L)
            val localAuditEvents = mutableListOf<FirstHopPlan>()
            val coordinator = Mode1FastBrainFirstHopCoordinator(
                router = router,
                emergencyStopBus = bus,
                onLocalRecord = { localAuditEvents += it },
            )

            val outcome = coordinator.dispatch("打开手电筒") { _ ->
                slowBrainCalls.incrementAndGet()
                totalTokens.addAndGet(500L)
                TaskRunResult(sessionId = "unexpected", completed = true)
            }

            assertTrue(outcome is FirstHopDispatchOutcome.CompletedZeroToken)
            assertFalse(outcome.slowBrainInvoked)
            assertEquals(FastBrainRouteOutcome.EXECUTED, outcome.routeResult.outcome)
            assertEquals("TORCH_NATIVE_EXECUTED", outcome.routeResult.reasonCode)
            assertTrue(outcome.timelineBanner.startsWith("[快脑 0-Token]"))
            assertEquals(0, slowBrainCalls.get())
            assertEquals(0L, totalTokens.get())
            assertEquals(listOf("TORCH:0:true"), executor.actions)
            assertEquals(1, localAuditEvents.size)

            // Verify strict https:// URL whitelist helper on AndroidFastBrainExecutor
            assertTrue(AndroidFastBrainExecutor.isStrictHttpsUrl("https://example.com/docs"))
            assertFalse(AndroidFastBrainExecutor.isStrictHttpsUrl("http://example.com"))
            assertFalse(AndroidFastBrainExecutor.isStrictHttpsUrl("intent://scan/#Intent;end"))
            assertFalse(AndroidFastBrainExecutor.isStrictHttpsUrl("https://user:pass@example.com"))
        }
    }

    @Test
    fun compoundCommandLaunchesAppFirstThenHandsResidualGoalAndTier0SummaryToOrchestrator(
        @TempDir tempDir: Path,
    ) {
        val (db, executor, pair) = buildFixture(tempDir, "compound.sqlite")
        val (bus, router) = pair
        db.use {
            val awaitedPackages = mutableListOf<String>()
            val preEvents = mutableListOf<String>()
            val receivedHandoffs = mutableListOf<SlowBrainHandoffRequest>()
            val capturedPrompts = mutableListOf<String>()

            val coordinator = Mode1FastBrainFirstHopCoordinator(
                router = router,
                emergencyStopBus = bus,
                awaitAppReady = { pkg ->
                    awaitedPackages += pkg
                    true
                },
                onPreSlowBrainEvent = { preEvents += it },
            )

            // End-to-end wire into real Mode1TaskOrchestrator to prove initialLaunchedPackage + frozen Tier 0 prompt prefix!
            val monotonicNs = AtomicLong(1_000_000_000L)
            val clock = object : Clock {
                override fun monotonicNanos(): Long = monotonicNs.addAndGet(300_000_000L)
            }
            val meituanSurface = ObservedSurface(
                captureId = "cap-meituan-1",
                monotonicNanos = clock.monotonicNanos(),
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                activityHint = "MainActivity",
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = listOf(
                    PrunedNode("n1", "美团外卖", bounds = RectPx(10, 10, 300, 120), clickable = true),
                    PrunedNode("n2", "咖啡热销榜", bounds = RectPx(10, 140, 500, 260), clickable = true),
                ),
                rawTextByteCount = 32,
                surfaceFingerprint = "fp-meituan-ready",
                windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
            )
            val captureProvider = SurfaceCaptureProvider {
                Mode1Capture(meituanSurface, "美团外卖 咖啡热销榜".toByteArray(Charsets.UTF_8))
            }
            val fakeSlowBrain = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                    capturedPrompts += prompt
                    return BrainResponse(
                        proposal = ActionProposal(
                            actionId = "done-1",
                            sessionId = "s",
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = ActionKind.UNKNOWN,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        usage = TokenUsage(promptTokens = 40L, completionTokens = 10L),
                        done = true,
                        summary = "已找到最便宜的美式咖啡 ¥9.9",
                    )
                }
            }
            val session = AntiDowngradeSessionController.mode1(
                observer = object : ScreenObserver {
                    override fun observe(): ObservedSurface = meituanSurface
                },
                actuator = object : InputActuator {
                    override fun execute(proposal: ActionProposal): ActionExecutionResult =
                        ActionExecutionResult(true, "ok")
                },
            )
            val ledger = DurableActionLedger(
                db,
                clock,
                object : TokenSignatureVerifier {
                    override fun verify(payload: ByteArray, signature: ByteArray): Boolean = true
                },
            )
            val budgetGuard = BudgetAndUsageGuard(db, 4096L, 16L, 20_000L, 100L, clock)

            val outcome = coordinator.dispatch("打开美团买最便宜的咖啡") { handoff ->
                receivedHandoffs += handoff
                val orchestrator = Mode1TaskOrchestrator(
                    captureProvider = captureProvider,
                    slowBrain = fakeSlowBrain,
                    budgetGuard = budgetGuard,
                    session = session,
                    ledger = ledger,
                    gate2 = Gate2ActionVerifier(clock),
                    approval = L2ApprovalProvider { _, _, _, _ -> null },
                    clock = clock,
                    fastBrainCapabilitySummary = handoff.fastBrainCapabilitySummary,
                    initialLaunchedPackage = handoff.preLaunchedPackage,
                    sleep = {},
                )
                orchestrator.run(taskId = "task-coffee-1", goal = handoff.effectiveGoal, maxSteps = 4)
            }

            assertTrue(outcome is FirstHopDispatchOutcome.HandedOffToSlowBrain)
            val handed = outcome as FirstHopDispatchOutcome.HandedOffToSlowBrain
            assertTrue(handed.slowBrainInvoked)
            assertEquals(FastBrainRouteOutcome.HANDOFF_TO_SLOW_BRAIN, handed.routeResult.outcome)
            assertEquals(listOf("LAUNCH:com.sankuai.meituan"), executor.actions)
            assertEquals(listOf("com.sankuai.meituan"), awaitedPackages)
            assertTrue(preEvents.single().startsWith("[快脑起手 → 慢脑接管]"))

            val req = receivedHandoffs.single()
            assertEquals("买最便宜的咖啡", req.effectiveGoal)
            assertEquals("com.sankuai.meituan", req.preLaunchedPackage)
            assertTrue(req.appReadyConfirmed)
            assertFalse(req.fastBrainCapabilitySummary.contains('\n'))
            assertTrue(req.fastBrainCapabilitySummary.contains("3 个应用直启"))

            assertTrue(handed.slowBrainResult.completed)
            assertEquals("已找到最便宜的美式咖啡 ¥9.9", handed.slowBrainResult.summary)
            assertEquals(1, capturedPrompts.size)
            val sentPrompt = capturedPrompts.single()
            assertTrue(sentPrompt.startsWith("FAST_BRAIN_CAPABILITIES ${req.fastBrainCapabilitySummary}\n"))
            assertTrue(sentPrompt.contains("TASK_GOAL\n买最便宜的咖啡\n"))

            // Natural Chinese colloquial compound openings ("用美团..." / "去京东..." / "打开美团然后...")
            val colloquialHandoffs = mutableListOf<SlowBrainHandoffRequest>()
            for (phrase in listOf("用美团买最便宜的咖啡", "打开美团然后买最便宜的咖啡")) {
                val res = coordinator.dispatch(phrase) { h ->
                    colloquialHandoffs += h
                    TaskRunResult(sessionId = "s-col", completed = true)
                }
                assertTrue(res is FirstHopDispatchOutcome.HandedOffToSlowBrain, phrase)
            }
            assertEquals(listOf("买最便宜的咖啡", "买最便宜的咖啡"), colloquialHandoffs.map { it.effectiveGoal })
        }
    }

    @Test
    fun paymentTaintFlagSecureAndEmergencyStopHardStopWithZeroSlowBrainFallback(
        @TempDir tempDir: Path,
    ) {
        val (db, executor, pair) = buildFixture(tempDir, "hardstop.sqlite")
        val (bus, router) = pair
        db.use {
            val slowBrainCalls = AtomicInteger(0)
            val coordinator = Mode1FastBrainFirstHopCoordinator(router = router, emergencyStopBus = bus)
            val forbiddenRunner: (SlowBrainHandoffRequest) -> TaskRunResult = {
                slowBrainCalls.incrementAndGet()
                error("Slow brain MUST NEVER be called after FastBrain REQUIRE_L2_APPROVAL or DENIED")
            }

            // Fast Brain stops explicit payment confirmations before dispatch.
            for (cmd in listOf("打开支付宝点击付款", "打开支付宝确认转账")) {
                val res = coordinator.dispatch(cmd, slowBrainRunner = forbiddenRunner)
                assertTrue(res is FirstHopDispatchOutcome.BlockedHardStop, "Expected hard stop for '$cmd'")
                val blocked = res as FirstHopDispatchOutcome.BlockedHardStop
                assertTrue(blocked.requiresL2Approval, cmd)
                assertFalse(blocked.slowBrainInvoked, cmd)
                assertTrue(blocked.timelineBanner.contains("[快脑拦截"), cmd)
            }

            // 2. Non-https scheme and FLAG_SECURE screenshot -> DENIED hard stop, 0 slow brain calls
            val unsafeUrl = coordinator.dispatch("打开 intent://evil/#Intent;end", slowBrainRunner = forbiddenRunner)
            assertTrue(unsafeUrl is FirstHopDispatchOutcome.BlockedHardStop)
            assertEquals("UNSAFE_URL_SCHEME_DENIED", (unsafeUrl as FirstHopDispatchOutcome.BlockedHardStop).reasonCode)

            val secureShot = coordinator.dispatch(
                goal = "截屏",
                context = FastBrainRouteContext(isFlagSecureWindow = true),
                slowBrainRunner = forbiddenRunner,
            )
            assertTrue(secureShot is FirstHopDispatchOutcome.BlockedHardStop)
            assertEquals("SCREENSHOT_BLOCKED_FLAG_SECURE", (secureShot as FirstHopDispatchOutcome.BlockedHardStop).reasonCode)

            // 3. Tainted input -> DENIED hard stop, 0 slow brain calls
            val tainted = coordinator.dispatch(
                goal = "打开美团",
                context = FastBrainRouteContext(tainted = true, taintDetail = "EXTERNAL_INJECTION"),
                slowBrainRunner = forbiddenRunner,
            )
            assertTrue(tainted is FirstHopDispatchOutcome.BlockedHardStop)
            assertEquals("TAINTED_INPUT_VETO", (tainted as FirstHopDispatchOutcome.BlockedHardStop).reasonCode)

            // 4. Emergency stop active -> DENIED hard stop, 0 slow brain calls
            bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
            val stopped = coordinator.dispatch("帮我总结今天的待办事项", slowBrainRunner = forbiddenRunner)
            assertTrue(stopped is FirstHopDispatchOutcome.BlockedHardStop)
            assertEquals("HALTED_USER_KILL", (stopped as FirstHopDispatchOutcome.BlockedHardStop).reasonCode)

            assertEquals(0, slowBrainCalls.get())
            assertTrue(executor.actions.isEmpty())
        }
    }

    @Test
    fun pureSemanticTaskPassesThroughNotMatchedWithFrozenSingleLineTier0Summary(@TempDir tempDir: Path) {
        val (db, executor, pair) = buildFixture(tempDir, "semantic.sqlite")
        val (bus, router) = pair
        db.use {
            val coordinator = Mode1FastBrainFirstHopCoordinator(router = router, emergencyStopBus = bus)
            val goal = "帮我对比今天几款降噪耳机的性价比并给出建议"
            val capturedHandoffs = mutableListOf<SlowBrainHandoffRequest>()

            val outcome = coordinator.dispatch(goal) { handoff ->
                capturedHandoffs += handoff
                TaskRunResult(sessionId = "s-sem-1", completed = true, summary = "已输出对比建议")
            }

            assertTrue(outcome is FirstHopDispatchOutcome.RoutedDirectToSlowBrain)
            val routed = outcome as FirstHopDispatchOutcome.RoutedDirectToSlowBrain
            assertTrue(routed.slowBrainInvoked)
            assertEquals(FastBrainRouteOutcome.NOT_MATCHED, routed.routeResult.outcome)
            assertTrue(executor.actions.isEmpty())

            val req = capturedHandoffs.single()
            assertEquals(goal, req.originalGoal)
            assertEquals(goal, req.effectiveGoal)
            assertNull(req.preLaunchedPackage)
            assertFalse(req.fastBrainCapabilitySummary.contains('\n'))
            assertTrue(req.fastBrainCapabilitySummary.contains("3 个应用直启"))

            // Confirm CloudSlowBrainProtocol.prompt preserves exact prefix format & single-line invariant
            val sampleSurface = ObservedSurface(
                captureId = "c-1",
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.example.shop",
                activityHint = null,
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = listOf(PrunedNode("n0", "耳机列表", bounds = RectPx(0, 0, 400, 100))),
                rawTextByteCount = 16,
                surfaceFingerprint = "fp-1",
            )
            val dehydrated = org.mobileagent.v2.kernel.DehydrationFirewall().dehydrate(sampleSurface)
            val promptWithTier0 = CloudSlowBrainProtocol.prompt(
                taskGoal = req.effectiveGoal,
                actionHistory = emptyList(),
                dehydrated = dehydrated,
                packageName = sampleSurface.packageName,
                viewportWidthPx = sampleSurface.viewportWidthPx,
                viewportHeightPx = sampleSurface.viewportHeightPx,
                fastBrainCapabilitySummary = req.fastBrainCapabilitySummary + "\nignored-newline",
            )
            val firstLine = promptWithTier0.lineSequence().first()
            assertTrue(firstLine.startsWith("FAST_BRAIN_CAPABILITIES "))
            assertFalse(firstLine.contains('\n'))
        }
    }
}
