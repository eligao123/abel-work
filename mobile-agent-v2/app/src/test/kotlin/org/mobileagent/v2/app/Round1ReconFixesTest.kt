package org.mobileagent.v2.app

import android.text.InputType
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.orchestration.MarsRootOrchestratorTest.RecordingExecutor
import org.mobileagent.v2.app.orchestration.routeCatalog
import org.mobileagent.v2.app.stall.StallAndBlockerGuard
import org.mobileagent.v2.app.voice.plugins.CascadeAsrBridge
import org.mobileagent.v2.app.voice.plugins.CascadeRecognition
import org.mobileagent.v2.app.voice.plugins.CascadeTtsBridge
import org.mobileagent.v2.app.voice.plugins.CascadeVoicePlugin
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState
import org.mobileagent.v2.spi.voice.VoiceEngineEndpointConfig
import org.mobileagent.v2.spi.voice.VoiceSessionEvent
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Locale

class Round1ReconFixesTest {
    @AfterEach
    fun tearDown() {
        MarsDiagLog.sinkForTesting = null
    }

    @Test
    fun `P0 volatile non-interactive telemetry normalizes in fingerprint without altering raw nodes`() {
        fun tree(eta: String, counter: String) = AccessibilityTreePruner.Node(
            text = "高德导航",
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                AccessibilityTreePruner.Node(
                    text = eta,
                    bounds = AccessibilityTreePruner.RawBounds(40, 200, 600, 260),
                ),
                AccessibilityTreePruner.Node(
                    text = counter,
                    bounds = AccessibilityTreePruner.RawBounds(40, 300, 400, 360),
                ),
                AccessibilityTreePruner.Node(
                    text = "搜索",
                    clickable = true,
                    bounds = AccessibilityTreePruner.RawBounds(800, 100, 1020, 180),
                ),
            ),
        )

        val first = AccessibilityTreePruner().prune(tree("预计12分钟 · 距离1.2公里", "1/5 · 月售998"), 1080, 2340)
        val second = AccessibilityTreePruner().prune(tree("预计13分钟 · 距离1.3公里", "2/5 · 月售999+"), 1080, 2340)

        assertEquals(first.surfaceFingerprint, second.surfaceFingerprint)
        assertEquals("预计12分钟 · 距离1.2公里", first.nodes[1].text)
        assertEquals("预计13分钟 · 距离1.3公里", second.nodes[1].text)
        assertTrue(first.rawText.contains("1.2公里"))
        assertTrue(second.rawText.contains("1.3公里"))
    }

    @Test
    fun `P0 fingerprint never ignores interactive billing price auth or tainted text changes`() {
        val pruner = AccessibilityTreePruner()
        val priceA = AccessibilityTreePruner.Node(text = "实付 ¥19.90", bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        val priceB = AccessibilityTreePruner.Node(text = "实付 ¥29.90", bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        assertNotEquals(
            pruner.prune(priceA, 400, 400).surfaceFingerprint,
            pruner.prune(priceB, 400, 400).surfaceFingerprint,
        )

        val clickableA = AccessibilityTreePruner.Node(text = "预计12分钟", clickable = true, bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        val clickableB = AccessibilityTreePruner.Node(text = "预计13分钟", clickable = true, bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        assertNotEquals(
            pruner.prune(clickableA, 400, 400).surfaceFingerprint,
            pruner.prune(clickableB, 400, 400).surfaceFingerprint,
        )

        val taintedA = AccessibilityTreePruner.Node(text = "预计12分钟\u200B", bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        val taintedB = AccessibilityTreePruner.Node(text = "预计13分钟\u200B", bounds = AccessibilityTreePruner.RawBounds(0, 0, 200, 50))
        assertNotEquals(
            pruner.prune(taintedA, 400, 400).surfaceFingerprint,
            pruner.prune(taintedB, 400, 400).surfaceFingerprint,
        )
    }

    @Test
    fun `P0 calibrated token estimate budgets Chinese dense surface conservatively`() {
        val chineseText = "美团外卖商家商品列表推荐".repeat(100) // 1200 CJK chars
        val estimated = CloudSlowBrainProtocol.estimateInputTokens(chineseText)
        assertTrue(estimated >= 1_400, "Expected conservative CJK estimate >= 1400, got $estimated")
    }

    @Test
    fun `P0 Meituan search field still submits in one step when hintText clears after setText`() {
        var imeSubmitted = false
        val node = FakeMutableSearchNode(
            initialHint = "输入商家、商品名称",
            viewIdResourceName = "com.sankuai.meituan:id/et_keyword",
            clearHintOnSetText = true,
            onImeEnter = {
                imeSubmitted = true
                true
            },
        )
        val result = executeTextAction(
            node = node,
            text = "瑞幸咖啡",
            windowId = 7,
            packageName = "com.sankuai.meituan",
            findInputFocus = { node },
            canSubmitSearch = { true },
            dispatch = { action -> ActionExecutionResult(action()) },
        )
        assertTrue(result.executed)
        assertTrue(imeSubmitted)
        assertEquals("search_submit_succeeded", result.detail)
    }

    @Test
    fun `P0 search submit still skips if refreshed node becomes sensitive or non-search`() {
        var imeSubmitted = false
        val node = FakeMutableSearchNode(
            initialHint = "搜索商品",
            viewIdResourceName = "com.sankuai.meituan:id/search_box",
            clearHintOnSetText = false,
            becomePasswordOnRefresh = true,
            onImeEnter = {
                imeSubmitted = true
                true
            },
        )
        val result = executeTextAction(
            node = node,
            text = "咖啡",
            windowId = 7,
            packageName = "com.sankuai.meituan",
            findInputFocus = { node },
            canSubmitSearch = { true },
            dispatch = { action -> ActionExecutionResult(action()) },
        )
        assertTrue(result.executed)
        assertFalse(imeSubmitted)
        assertEquals("search_submit_skipped", result.detail)
    }

    @Test
    fun `P1 uncaught Mode1 failure classifier maps network timeout and strips exception details`() {
        val timeout = classifyUncaughtMode1Failure(
            error = RuntimeException("wrapped", SocketTimeoutException("read timed out api_key=secret")),
            stopped = false,
            cancelled = false,
        )
        assertEquals(MODE1_LLM_TIMEOUT, timeout.auditStatus)
        assertEquals(MODE1_LLM_TIMEOUT_MESSAGE, timeout.userSummary)
        assertFalse(timeout.auditStatus.contains("secret"))

        val io = classifyUncaughtMode1Failure(IOException("host unreachable"), stopped = false, cancelled = false)
        assertEquals(MODE1_LLM_TIMEOUT, io.auditStatus)

        val generic = classifyUncaughtMode1Failure(
            IllegalStateException("phone=13800000000"),
            stopped = false,
            cancelled = false,
        )
        assertEquals("TASK_FAILED_IllegalStateException", generic.auditStatus)
        assertFalse(generic.auditStatus.contains("13800000000"))
        assertFalse(generic.userSummary.contains("13800000000"))

        val stopped = classifyUncaughtMode1Failure(IllegalStateException("x"), stopped = true, cancelled = false)
        assertEquals("HALTED_USER_KILL", stopped.auditStatus)
    }

    @Test
    fun escapedMode1HaltPreservesProtocolCodeAndSafeOrigin() {
        val halt = Mode1TaskOrchestrator.Halt("ACTION_PROTOCOL_INVALID", "private model text and api_key=secret")
        halt.stackTrace = arrayOf(StackTraceElement(
            "org.mobileagent.v2.app.Mode1TaskOrchestrator", "runSteps", "Mode1TaskOrchestrator.kt", 910,
        ))
        val failure = classifyUncaughtMode1Failure(halt, stopped = false, cancelled = false)
        assertEquals("Halt", failure.errorType)
        assertEquals("ACTION_PROTOCOL_INVALID", failure.auditStatus)
        assertEquals("haltReason=ACTION_PROTOCOL_INVALID origin=Mode1TaskOrchestrator.kt:910", failure.haltDiagnostic)
        assertFalse("secret" in failure.toString())

        val arbitrary = classifyUncaughtMode1Failure(
            Mode1TaskOrchestrator.Halt("PRIVATE_123", "sensitive details"), stopped = false, cancelled = false,
        )
        assertEquals("TASK_FAILED_Halt", arbitrary.auditStatus)
        assertEquals("haltReason=UNCLASSIFIED", arbitrary.haltDiagnostic)
        assertFalse("PRIVATE_123" in arbitrary.toString())

        val accessibility = classifyUncaughtMode1Failure(
            Mode1TaskOrchestrator.Halt(MODE1_INITIAL_CAPTURE_UNAVAILABLE), stopped = false, cancelled = false,
        )
        assertEquals(MODE1_INITIAL_CAPTURE_UNAVAILABLE, accessibility.auditStatus)
        assertEquals(MODE1_INITIAL_CAPTURE_GUIDANCE, accessibility.userSummary)
    }

    @Test
    fun `P1 structured diagnostic telemetry emits status codes with zero PII`() {
        val events = mutableListOf<Pair<String, String>>()
        MarsDiagLog.sinkForTesting = { tag, line -> events += tag to line }

        // 1. ScreenRisk Tier 2 with fictional PII
        val surface = ObservedSurface(
            captureId = "c1",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.android.chrome",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                PrunedNode("n0", "机构名称：星河智联测试有限公司", null, "TextView", RectPx(0, 0, 500, 50), false, false, false),
                PrunedNode("n1", "联系人：测试甲 手机：13800000000", null, "TextView", RectPx(0, 60, 500, 110), false, false, false),
            ),
            rawTextByteCount = 60,
            surfaceFingerprint = "fp",
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )
        val inspector = ScreenRiskInspector(
            acquire = { ScreenRiskInspector.Capture.Readable(Mode1Capture(surface, "机构名称：星河智联测试有限公司".encodeToByteArray())) },
            complete = { _, _ -> error("should not hit cloud for Tier 2") },
        )
        val res = inspector.inspect(Locale.CHINA, LanguageMode.AUTO) { true }
        assertEquals("星河智联测试有限公司", res.researchQuery)

        // 2. DeceptiveBilling
        val billingSurface = surface.copy(
            nodes = listOf(
                PrunedNode("b0", "0元开通自动续费月卡", null, "Button", RectPx(10, 10, 300, 100), true, false, false),
            ),
        )
        val risk = DeceptiveBillingGuard.evaluate(
            billingSurface,
            ActionProposal("a1", "test", "c1", 1_000_000L, ActionKind.TAP, "b0", expectedSurfaceFingerprint = "fp"),
            strictPolicy = true,
        )
        assertEquals(DeceptiveBillingGuard.Risk.RENEWAL, risk)

        // 3. StallGuard
        val guard = StallAndBlockerGuard()
        val step = StallAndBlockerGuard.Step("pkg:same", listOf("测试甲 13800000000"), "CLICK")
        guard.record(step)
        guard.record(step)
        guard.record(step)

        // 4. ActivityBoard
        val board = CrossModuleActivityBoard()
        board.record(CrossModuleActivityBoard.Module.WEB_RESEARCH, CrossModuleActivityBoard.Status.SUCCEEDED, "星河智联测试有限公司", "测试甲 13800000000", "s1", "m1")
        board.promptData("s1", coveredWebIds = setOf("m1"))

        assertTrue(events.any { it.first == "ScreenRisk" && "tier=VERIFY" in it.second && "finding=VERIFY" in it.second })
        assertTrue(events.any { it.first == "DeceptiveBilling" && "risk=RENEWAL" in it.second })
        assertTrue(events.any { it.first == "StallGuard" && "reason=UNCHANGED_SURFACE" in it.second })
        assertTrue(events.any { it.first == "ActivityBoard" && "dedupedWeb=1" in it.second })
        for ((_, line) in events) {
            assertFalse("13800000000" in line, "PII leaked in log: $line")
            assertFalse("测试甲" in line, "PII leaked in log: $line")
            assertFalse("星河智联" in line, "Entity text leaked in log: $line")
        }
    }

    @Test
    fun `P2 standard screen risk excludes own package and launchers when inspecting previous page`() {
        val excluded = TaskRuntime.screenRiskExclusionPackages(
            previousPage = true,
            ownPackage = "com.termux",
            launchers = setOf("com.sec.android.app.launcher"),
        )
        assertEquals(setOf("com.termux", "com.sec.android.app.launcher"), excluded)
        assertEquals(emptySet<String>(), TaskRuntime.screenRiskExclusionPackages(false, "com.termux", setOf("com.sec.android.app.launcher")))
    }

    @Test
    fun `P2 offline SODA error 12 and network errors surface actionable guidance and telemetry`() {
        val err12 = CascadeVoicePlugin.formatAsrFailureMessage("ASR_ERR_12", retriesExhausted = false)
        assertTrue("离线语音包" in err12 && "ASR_ERR_12" in err12)
        val err2 = CascadeVoicePlugin.formatAsrFailureMessage("ASR_ERR_2", retriesExhausted = false)
        assertTrue("无网络" in err2 && "离线语音包" in err2 && "ASR_ERR_2" in err2)

        val diag = mutableListOf<Pair<String, String>>()
        MarsDiagLog.sinkForTesting = { tag, line -> diag += tag to line }
        var emitAsrError: ((String) -> Unit)? = null
        val asr = object : CascadeAsrBridge {
            override fun startListening(
                canListen: () -> Boolean,
                onPartial: (String) -> Unit,
                onFinal: (String) -> Unit,
                onError: (String) -> Unit,
            ): Boolean {
                emitAsrError = onError
                return true
            }

            override fun startListeningWithResult(
                canListen: () -> Boolean,
                onPartial: (String) -> Unit,
                onFinal: (CascadeRecognition) -> Unit,
                onError: (String) -> Unit,
                onSpeechStarted: () -> Unit,
            ): Boolean {
                emitAsrError = onError
                return true
            }

            override fun stopListening() = Unit
        }
        val tts = object : CascadeTtsBridge {
            override fun speak(text: String, canSpeak: () -> Boolean, onDone: () -> Unit) = onDone()
            override fun stopImmediately() = Unit
            override fun shutdown() = Unit
        }
        val bus = EmergencyStopBus()
        val firstHop = Mode1FastBrainFirstHopCoordinator(
            FastBrainPrimitiveRouter(routeCatalog(), RecordingExecutor(), emergencyStopBus = bus),
            emergencyStopBus = bus,
        )
        val plugin = CascadeVoicePlugin(firstHop, asr, tts)
        val received = mutableListOf<VoiceSessionEvent>()
        plugin.connect(VoiceEngineEndpointConfig(plugin.engineKind)) { received += it }
        emitAsrError!!.invoke("ASR_ERR_12")
        val errEvent = received.filterIsInstance<VoiceSessionEvent.SessionError>().single()
        assertEquals("ASR_ERR_12", errEvent.errorCode)
        assertTrue("离线语音包" in errEvent.message)
        assertTrue(diag.any { it.first == "VoiceSession" && "code=ASR_ERR_12" in it.second && "firstNotice=true" in it.second })
        plugin.disconnect("test_done")
    }

    private class FakeMutableSearchNode(
        initialHint: String?,
        override val viewIdResourceName: String?,
        private val clearHintOnSetText: Boolean,
        private val becomePasswordOnRefresh: Boolean = false,
        private val onImeEnter: () -> Boolean,
    ) : TextInputNode {
        override val windowId = 7
        override val packageName = "com.sankuai.meituan"
        override val isVisibleToUser = true
        override val isEditable = true
        override var isFocused = true
        override var isPassword = false
        override val isMultiLine = false
        override val isDataSensitive = false
        override val inputType = InputType.TYPE_CLASS_TEXT
        override var hintText: String? = initialHint
        override val contentDescription: String? = null
        override val childCount = 0
        override fun getChild(index: Int): TextInputNode? = null
        override fun requestFocus() = true
        override fun setText(text: String): Boolean {
            if (clearHintOnSetText) hintText = null
            return true
        }
        override fun refresh(): Boolean {
            if (becomePasswordOnRefresh) isPassword = true
            return true
        }
        override fun imeEnterAction(): (() -> Boolean)? = onImeEnter
    }
}
