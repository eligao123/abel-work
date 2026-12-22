package org.mobileagent.v2.app.shopping

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.skill.GuiCapabilityDriver
import org.mobileagent.v2.app.skill.SqliteSkillRegistryStore
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.PolicyEngine
import org.mobileagent.v2.kernel.skill.InMemorySkillRegistry
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.InputActuator
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Pure-JVM tests for [PriceCompareUiController] (zero `.so` loaded). */
class PriceCompareUiControllerTest {

    private fun makeCapture(
        packageName: String,
        fingerprint: String,
        nodes: List<PrunedNode>,
        activityHint: String? = null,
    ): Mode1Capture {
        val rawText = nodes.joinToString("\n") { listOfNotNull(it.text, it.contentDescription).joinToString(" ") }
        return Mode1Capture(
            surface = ObservedSurface(
                captureId = "cap-$fingerprint",
                monotonicNanos = 1_000L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = packageName,
                activityHint = activityHint,
                viewportWidthPx = 1080,
                viewportHeightPx = 2400,
                isSecureFlagSuspected = false,
                nodes = nodes,
                rawTextByteCount = rawText.toByteArray(Charsets.UTF_8).size,
                surfaceFingerprint = fingerprint,
                windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
            ),
            rawTextBytes = rawText.toByteArray(Charsets.UTF_8),
        )
    }

    private fun buildRunnerFixture(
        db: JdbcSqliteStore? = null,
        bus: EmergencyStopBus,
        captureQueue: () -> Mode1Capture?,
        recordedProposals: MutableList<ActionProposal>,
        onLaunchPackage: (String?) -> Unit = {},
        availabilityCheck: () -> Boolean = { true },
    ): ParallelPriceCompareRunner {
        val clock = object : Clock {
            private val ticks = AtomicLong(10_000_000L)
            override fun monotonicNanos(): Long = ticks.addAndGet(1_000_000L)
        }
        val registry = db?.let(::SqliteSkillRegistryStore) ?: InMemorySkillRegistry()
        val actuator = object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                recordedProposals += proposal
                return ActionExecutionResult(true, "ok")
            }
        }
        val guiDriver = GuiCapabilityDriver(
            captureProvider = captureQueue,
            actuatorProvider = { actuator },
            appLauncher = { pkg, _ ->
                if (bus.isKilled()) {
                    false
                } else {
                    onLaunchPackage(pkg)
                    true
                }
            },
            gate1 = Gate1TaintScanner(),
            gate2 = Gate2ActionVerifier(clock),
            policyEngineProvider = { PolicyEngine() },
            clock = clock,
            emergencyStopBus = bus,
            availabilityCheck = availabilityCheck,
        )
        val bridge = WorkstationSkillBridge(registry = registry).apply {
            registerGui(guiDriver, guiDriver.createRiskGate(), isAvailable = guiDriver::isAvailable)
        }
        return ParallelPriceCompareRunner(
            skillBridge = bridge,
            guiDriver = guiDriver,
            blackboard = PriceCompareBlackboard(),
            captureProvider = captureQueue,
            gate1 = Gate1TaintScanner(),
            emergencyStopBus = bus,
            seedInitializer = { ts -> DefaultPriceCompareSkillSeed.ensureSeeded(registry, nowEpochMs = ts) },
            nowEpochMs = { 100_000L },
        )
    }

    @Test
    fun `mode 1 GUI owner prevents price comparison from querying or launching any platform`() {
        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        val mode1 = checkNotNull(lease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, "task"))
        val controller = PriceCompareUiController(
            runner = buildRunnerFixture(bus = bus, captureQueue = { error("capture") }, recordedProposals = mutableListOf()),
            ioExecutor = { error("executor") },
            emergencyStopBus = bus,
            guiLease = lease,
            isPlatformInstalled = { error("installation probe") },
        )
        try {
            assertFalse(controller.startComparison("咖啡"))
            val rejected = controller.currentState()
            assertEquals(PriceCompareUiPhase.GUI_BUSY, rejected.phase)
            assertTrue("占用屏幕" in rejected.statusLine)
            assertEquals(GuiExecutionLease.Owner.MODE1_TASK, lease.currentOwner())
        } finally {
            controller.release()
            lease.release(mode1)
        }
    }

    @Test
    fun `only installed platforms execute and skipped badges stay visible after completion`() {
        val targets = PriceCompareUiController.DEFAULT_PLATFORMS.take(2)
        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        val launched = mutableListOf<String?>()
        var installations: Set<String> = setOf(targets.first().platformId)
        val controller = PriceCompareUiController(
            runner = buildRunnerFixture(
                bus = bus,
                captureQueue = { null },
                recordedProposals = mutableListOf(),
                onLaunchPackage = { launched += it },
            ),
            ioExecutor = { it.run() },
            emergencyStopBus = bus,
            progressPollIntervalMs = 0,
            guiLease = lease,
            isPlatformInstalled = { it.platformId in installations },
        )
        try {
            assertTrue(controller.startComparison("咖啡", targets))
            val result = controller.currentState()
            assertEquals(PriceCompareUiPhase.COMPLETED, result.phase)
            assertEquals(1, result.totalPlatformCount)
            assertEquals(1, result.completedPlatformCount)
            assertEquals(targets.map { it.platformId }.toSet(), result.selectedPlatformIds)
            val skipped = result.platformBadges.single { it.platformId == targets.last().platformId }
            assertEquals(PlatformStatus.SKIPPED_NOT_INSTALLED, skipped.status)
            assertEquals(0, skipped.stepsUsed)
            assertTrue("未安装跳过" in skipped.badgeText && "未安装跳过" in result.statusLine)
            assertEquals(listOf(targets.first().packageName), launched)
            assertNull(lease.currentOwner())

            installations = emptySet()
            assertFalse(controller.startComparison("咖啡", targets))
            val none = controller.currentState()
            assertEquals(PriceCompareUiPhase.NO_INSTALLED_PLATFORMS, none.phase)
            assertTrue("所选平台均未安装" in none.statusLine)
            assertTrue(none.platformBadges.all { it.status == PlatformStatus.SKIPPED_NOT_INSTALLED })
            assertEquals(1, launched.size)
            assertNull(lease.currentOwner())
        } finally {
            controller.release()
        }
    }

    @Test
    fun `unavailable GUI degrades immediately and a rejected submission also releases the lease`() {
        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        var guiAvailable = false
        var scheduled = 0
        val controller = PriceCompareUiController(
            runner = buildRunnerFixture(
                bus = bus,
                captureQueue = { error("capture") },
                recordedProposals = mutableListOf(),
                availabilityCheck = { guiAvailable },
            ),
            ioExecutor = {
                scheduled++
                throw java.util.concurrent.RejectedExecutionException()
            },
            emergencyStopBus = bus,
            guiLease = lease,
        )
        try {
            assertFalse(controller.startComparison("咖啡"))
            assertEquals(PriceCompareUiPhase.DEGRADED_GUI_UNAVAILABLE, controller.currentState().phase)
            assertTrue("开启 V2 无障碍服务" in controller.currentState().statusLine)
            assertEquals(0, scheduled)
            assertNull(lease.currentOwner())

            guiAvailable = true
            assertFalse(controller.startComparison("咖啡"))
            assertEquals(1, scheduled)
            assertFalse(controller.currentState().isRunning)
            assertNull(lease.currentOwner())
        } finally {
            controller.release()
        }
    }

    @Test
    fun `cancelled queued comparison releases the GUI without launching when its worker runs later`() {
        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        val work = mutableListOf<Runnable>()
        val launches = mutableListOf<String?>()
        val controller = PriceCompareUiController(
            runner = buildRunnerFixture(
                bus = bus, captureQueue = { null }, recordedProposals = mutableListOf(),
                onLaunchPackage = { launches += it },
            ),
            ioExecutor = work::add,
            emergencyStopBus = bus,
            guiLease = lease,
        )
        try {
            assertTrue(controller.startComparison("咖啡"))
            controller.cancelComparison()
            val next = checkNotNull(lease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, "next"))
            work.single().run()
            assertTrue(launches.isEmpty())
            assertTrue(lease.isHeld(next))
            assertEquals(PriceCompareUiPhase.CANCELLED, controller.currentState().phase)
            lease.release(next)
        } finally {
            controller.release()
        }
    }

    @Test
    fun projectsLiveMultiPlatformProgressUnitPriceRankingAndUnverifiedSpecAnnotation(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("pc_ui_rank.sqlite").toString()
        val executor = Executors.newSingleThreadExecutor()
        try {
            JdbcSqliteStore.open(dbPath).use { db ->
                val bus = EmergencyStopBus()
                val proposals = CopyOnWriteArrayList<ActionProposal>()

                // First run: verify live intermediate progress + unit-price sorting (1L @ ¥36 = ¥36/L beats 500ml @ ¥24 = ¥48/L)
                val firstPlatformDone = CountDownLatch(1)
                val allowSecondPlatform = CountDownLatch(1)
                val currentPkg = java.util.concurrent.atomic.AtomicReference<String?>(null)

                val jdCapture = makeCapture(
                    packageName = "com.jingdong.app.mall",
                    fingerprint = "fp-jd-1",
                    nodes = listOf(
                        PrunedNode("n1", "冷萃冰美式咖啡 500ml 京东自营", bounds = RectPx(10, 10, 900, 120)),
                        PrunedNode("n2", "¥24.00", bounds = RectPx(10, 140, 300, 220)),
                    ),
                )
                val taobaoCapture = makeCapture(
                    packageName = "com.taobao.taobao",
                    fingerprint = "fp-tb-1",
                    nodes = listOf(
                        PrunedNode("n1", "冷萃冰美式咖啡 1L 品牌旗舰店", bounds = RectPx(10, 10, 900, 120)),
                        PrunedNode("n2", "¥36.00", bounds = RectPx(10, 140, 300, 220)),
                    ),
                )

                val runner = buildRunnerFixture(
                    db = db,
                    bus = bus,
                    captureQueue = {
                        when (currentPkg.get()) {
                            "com.jingdong.app.mall" -> jdCapture
                            "com.taobao.taobao" -> taobaoCapture
                            else -> jdCapture
                        }
                    },
                    recordedProposals = proposals,
                    onLaunchPackage = { pkg ->
                        if (pkg == "com.taobao.taobao") {
                            // JD has fully completed & recorded onto blackboard; pause before Taobao to assert live progress!
                            firstPlatformDone.countDown()
                            allowSecondPlatform.await(3, TimeUnit.SECONDS)
                        }
                        currentPkg.set(pkg)
                    },
                )

                val controller = PriceCompareUiController(
                    runner = runner,
                    ioExecutor = executor,
                    emergencyStopBus = bus,
                    progressPollIntervalMs = 25L,
                )
                val observedStates = CopyOnWriteArrayList<PriceCompareUiState>()
                val completedLatch = CountDownLatch(1)
                val token = controller.attachUi(
                    dispatchUi = { it() },
                    listener = { st ->
                        observedStates += st
                        if (st.phase == PriceCompareUiPhase.COMPLETED) {
                            completedLatch.countDown()
                        }
                    },
                )

                val targets = listOf(
                    PriceComparePlatformTarget("jd", "京东", "com.jingdong.app.mall", "京东"),
                    PriceComparePlatformTarget("taobao", "淘宝", "com.taobao.taobao", "淘宝"),
                )
                assertTrue(controller.startComparison("冷萃冰美式咖啡", targets))
                assertTrue(firstPlatformDone.await(3, TimeUnit.SECONDS))

                // Force a synchronous blackboard projection while Taobao is paused -> proves live 1/2 progress!
                val midState = controller.refreshProgressFromBlackboard()
                assertTrue(midState.isRunning)
                assertEquals(1, midState.completedPlatformCount)
                assertEquals(2, midState.totalPlatformCount)
                assertEquals(PlatformStatus.COLLECTED, midState.platformBadges.first { it.platformId == "jd" }.status)
                assertEquals(PlatformStatus.PENDING, midState.platformBadges.first { it.platformId == "taobao" }.status)

                allowSecondPlatform.countDown()
                assertTrue(completedLatch.await(3, TimeUnit.SECONDS))

                val finalState = controller.currentState()
                assertEquals(PriceCompareUiPhase.COMPLETED, finalState.phase)
                assertFalse(finalState.isRunning)
                assertEquals(2, finalState.rankedQuotes.size)
                // Unit-price ranking: Taobao 1L @ ¥36 (¥36.00/L) MUST rank #1 ahead of JD 500ml @ ¥24 (¥48.00/L)!
                assertEquals("taobao", finalState.rankedQuotes[0].platformId)
                assertEquals("¥36.00/L", finalState.rankedQuotes[0].unitPriceLabel)
                assertEquals("jd", finalState.rankedQuotes[1].platformId)
                assertEquals("¥48.00/L", finalState.rankedQuotes[1].unitPriceLabel)
                assertEquals(0, finalState.unverifiedSpecCount)
                assertTrue(observedStates.any { it.phase == PriceCompareUiPhase.RUNNING })

                controller.detachUi(token)
                controller.release()

                // Second run: verify ambiguous/missing spec gets explicit `[规格待核对]` annotation
                val ambiguousRunner = buildRunnerFixture(
                    db = db,
                    bus = bus,
                    captureQueue = {
                        makeCapture(
                            packageName = "com.xunmeng.pinduoduo",
                            fingerprint = "fp-pdd-ambiguous",
                            nodes = listOf(
                                PrunedNode("n1", "冷萃冰美式家庭装优惠礼盒 百亿补贴", bounds = RectPx(10, 10, 900, 120)),
                                PrunedNode("n2", "¥19.90", bounds = RectPx(10, 140, 300, 220)),
                            ),
                        )
                    },
                    recordedProposals = proposals,
                )
                val specController = PriceCompareUiController(
                    runner = ambiguousRunner,
                    ioExecutor = { it.run() },
                    emergencyStopBus = bus,
                    progressPollIntervalMs = 0L,
                )
                assertTrue(
                    specController.startComparison(
                        "冷萃冰美式",
                        listOf(PriceComparePlatformTarget("pdd", "拼多多", "com.xunmeng.pinduoduo", "拼多多")),
                    ),
                )
                val specState = specController.currentState()
                assertEquals(PriceCompareUiPhase.COMPLETED, specState.phase)
                assertEquals(1, specState.unverifiedSpecCount)
                assertTrue(specState.rankedQuotes.single().specNeedsVerification)
                assertTrue(specState.rankedQuotes.single().formattedLine.contains("[规格待核对]"))
                assertTrue(specState.summaryMarkdown.contains("[规格待核对]"))

                // Verify draft & expansion state persistence for screen rotation / Samsung DeX docking
                specController.updateQueryDraft("意式浓缩咖啡豆 1kg")
                specController.setCardExpanded(true)
                assertEquals("意式浓缩咖啡豆 1kg", specController.currentState().queryDraft)
                assertTrue(specController.currentState().isCardExpanded)
                specController.release()
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun projectsCaptchaLoginWallAndCheckoutHandoffNoticesAndSupportsCancelAndEmergencyStopWithZeroAutoOrder(
        @TempDir tempDir: Path,
    ) {
        val dbPath = tempDir.resolve("pc_ui_barriers.sqlite").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val bus = EmergencyStopBus()
            val proposals = CopyOnWriteArrayList<ActionProposal>()
            val idx = AtomicInteger(0)

            val captchaSurface = makeCapture(
                packageName = "com.jingdong.app.mall",
                fingerprint = "fp-captcha",
                nodes = listOf(PrunedNode("n1", "安全验证：请拖动下方滑块完成拼图", bounds = RectPx(10, 10, 900, 200))),
            )
            val loginWallSurface = makeCapture(
                packageName = "com.taobao.taobao",
                fingerprint = "fp-login",
                nodes = listOf(PrunedNode("n1", "手机号登录 · 登录后查看商品优惠", bounds = RectPx(10, 10, 900, 200))),
            )
            val checkoutSurface = makeCapture(
                packageName = "com.xunmeng.pinduoduo",
                fingerprint = "fp-checkout",
                nodes = listOf(
                    PrunedNode("n1", "确认订单 · 实付款 ¥19.90", bounds = RectPx(10, 10, 900, 160)),
                    PrunedNode("n2", "立即支付", bounds = RectPx(100, 2000, 900, 2200), clickable = true),
                ),
            )

            val runner = buildRunnerFixture(
                db = db,
                bus = bus,
                captureQueue = {
                    when (idx.getAndIncrement()) {
                        0 -> captchaSurface
                        1 -> loginWallSurface
                        else -> checkoutSurface
                    }
                },
                recordedProposals = proposals,
            )
            val controller = PriceCompareUiController(
                runner = runner,
                ioExecutor = { it.run() },
                emergencyStopBus = bus,
                progressPollIntervalMs = 0L,
            )

            val targets = listOf(
                PriceComparePlatformTarget("jd", "京东", "com.jingdong.app.mall", "京东"),
                PriceComparePlatformTarget("taobao", "淘宝", "com.taobao.taobao", "淘宝"),
                PriceComparePlatformTarget("pdd", "拼多多", "com.xunmeng.pinduoduo", "拼多多"),
            )
            assertTrue(controller.startComparison("冰美式", targets))

            val state = controller.currentState()
            assertEquals(PriceCompareUiPhase.YIELDED_FOR_HUMAN, state.phase)
            assertTrue(state.requiresHumanHandoff)
            assertEquals(3, state.barrierNotices.size)
            assertTrue(state.barrierNotices.any { it.barrier == ShoppingBarrierKind.CAPTCHA_OR_SLIDER && it.userPrompt.contains("滑块") })
            assertTrue(state.barrierNotices.any { it.barrier == ShoppingBarrierKind.LOGIN_WALL && it.userPrompt.contains("登录墙") })
            assertTrue(state.barrierNotices.any { it.barrier == ShoppingBarrierKind.PAYMENT_OR_CHECKOUT && it.userPrompt.contains("严禁自动下单") })
            // Zero gestures / orders executed on CAPTCHA, login wall, or checkout!
            assertTrue(proposals.isEmpty())

            // Test manual cancel during an in-flight async run
            val asyncExec = Executors.newSingleThreadExecutor()
            try {
                val entered = CountDownLatch(1)
                val blockingRunner = buildRunnerFixture(
                    db = db,
                    bus = bus,
                    captureQueue = {
                        entered.countDown()
                        try {
                            Thread.sleep(5_000L)
                        } catch (_: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        null
                    },
                    recordedProposals = proposals,
                )
                val cancelController = PriceCompareUiController(
                    runner = blockingRunner,
                    ioExecutor = asyncExec,
                    emergencyStopBus = bus,
                    progressPollIntervalMs = 0L,
                )
                assertTrue(cancelController.startComparison("矿泉水", targets.take(1)))
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                cancelController.cancelComparison(triggerEmergencyStop = false)
                assertEquals(PriceCompareUiPhase.CANCELLED, cancelController.currentState().phase)
                assertFalse(cancelController.currentState().isRunning)
                assertTrue(cancelController.currentState().statusLine.contains("零自动下单"))

                // Test global EmergencyStopBus integration: kills immediately and blocks restarts
                bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
                assertEquals(PriceCompareUiPhase.HALTED_EMERGENCY_STOP, cancelController.currentState().phase)
                assertFalse(cancelController.startComparison("矿泉水", targets.take(1)))
                assertEquals(PriceCompareUiPhase.HALTED_EMERGENCY_STOP, cancelController.currentState().phase)
                assertTrue(proposals.isEmpty())

                cancelController.release()
            } finally {
                asyncExec.shutdownNow()
            }
            controller.release()
        }
    }
}
