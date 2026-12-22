package org.mobileagent.v2.app.tool

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.Mode1TaskOrchestrator
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.funnel.FastBrainToolRegistry
import org.mobileagent.v2.app.funnel.MarsSelfStorageInspector
import org.mobileagent.v2.app.orchestration.MarsRootOrchestratorTest
import org.mobileagent.v2.app.orchestration.routeCatalog
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderOfflineReplay
import org.mobileagent.v2.app.research.WebFetchFailure
import org.mobileagent.v2.app.research.WebFetchResult
import org.mobileagent.v2.app.terminal.CloudWorkstationLlmClient
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.voice.VoiceToolBridge
import org.mobileagent.v2.spi.*
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoiceToolCallRequest
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch

class FourCategoryToolsIntegrationTest {
    @TempDir lateinit var temp: File

    @Test fun mapsExternalDiagnosticFailuresAndKeepsProbeBoundaries() {
        val registry = ToolRegistry()
        var response = WebFetchResult.Rejected(WebFetchFailure.NON_PUBLIC_IP)
        ExternalDiagTools.register(registry, object : ExternalDiagPort {
            override fun probe(url: String, canContinue: () -> Boolean) = response
        })
        val pipeline = ToolPipeline(registry)
        val args = mapOf("url" to "https://example.test")
        val cases = listOf(
            WebFetchResult.Rejected(WebFetchFailure.UNSAFE_DESTINATION) to ToolErrorCode.BLOCKED_POLICY,
            WebFetchResult.Rejected(WebFetchFailure.NON_PUBLIC_IP) to ToolErrorCode.BLOCKED_POLICY,
            WebFetchResult.Rejected(WebFetchFailure.TAINT_BLOCKED) to ToolErrorCode.BLOCKED_POLICY,
            WebFetchResult.Rejected(WebFetchFailure.DNS_FAILURE) to ToolErrorCode.TRANSIENT_FAILURE,
            WebFetchResult.Rejected(WebFetchFailure.HTTP_REJECTED, 503) to ToolErrorCode.TRANSIENT_FAILURE,
            WebFetchResult.Rejected(WebFetchFailure.HTTP_REJECTED, 404) to ToolErrorCode.FATAL_FAILURE,
            WebFetchResult.Rejected(WebFetchFailure.TOO_LARGE) to ToolErrorCode.FATAL_FAILURE,
            WebFetchResult.Rejected(WebFetchFailure.CANCELLED) to ToolErrorCode.CANCELLED,
        )
        for ((rejection, code) in cases) {
            response = rejection
            val result = pipeline.execute("net_http_probe", args)
            assertEquals(code, result.errorCode, rejection.toString())
            assertEquals(code == ToolErrorCode.TRANSIENT_FAILURE, result.retryable, rejection.toString())
        }
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("net_http_probe", args, ToolCallContext(tainted = true)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, ToolPipeline(ToolRegistry().apply {
            ExternalDiagTools.register(this, DefaultExternalDiagPort())
        }).execute("net_http_probe", mapOf("url" to "http://127.0.0.1/")).errorCode)
    }

    @Test fun searchesSingleFilesAndDirectoriesInsideWorkspaceJail() {
        val workspace = temp.resolve("workspace").apply { mkdir() }
        val nested = workspace.resolve("nested").apply { mkdir() }
        nested.resolve("notes.txt").writeText("needle first\nneedle second\n")
        nested.resolve(".env").writeText("needle private")
        val outside = temp.resolve("outside.txt").apply { writeText("needle outside") }
        Files.createSymbolicLink(nested.resolve("linked.txt").toPath(), outside.toPath())
        val registry = ToolRegistry()
        ExternalDiagTools.register(registry, DefaultExternalDiagPort(policyGate = WorkstationPolicyGate(workspace)))
        val pipeline = ToolPipeline(registry)
        fun query(path: String, limits: Map<String, Long> = emptyMap()) =
            pipeline.execute("workspace_query_files", mapOf("path" to path, "query" to "needle") + limits)
        assertEquals("needle first", query("nested/notes.txt", mapOf("max_lines" to 1L)).output)
        val recursive = query(".")
        assertTrue(recursive.ok)
        assertEquals("nested/notes.txt: needle first\nnested/notes.txt: needle second", recursive.output)
        assertEquals(1, query(".", mapOf("max_matches" to 1L)).data["matches"])
        assertEquals(ToolErrorCode.FATAL_FAILURE, query("nested/notes.txt", mapOf("max_bytes" to 4L)).errorCode)
        for (path in listOf("../outside.txt", "nested/linked.txt", "nested/.env")) {
            assertEquals(ToolErrorCode.BLOCKED_POLICY, query(path).errorCode, path)
        }
        val entry = MarsDiagLog.recentEntries(1).single()
        assertEquals(listOf("${entry.ts} ${entry.level}/${entry.tag} ${entry.message}"), DefaultExternalDiagPort().collectLogs(1))
        val logs = pipeline.execute("diag_collect_logs", mapOf("max_lines" to 1L))
        assertEquals(1, logs.data["line_count"])
        assertTrue(logs.output.endsWith("${entry.level}/${entry.tag} ${entry.message}"))
    }

    @Test fun perceptionReportsSurfaceStatesAndTrimsNodeCount() {
        var surface: ObservedSurface? = ObservedSurface("capture", 1, ExecutionMode.MODE_1_ACCESSIBILITY, "pkg",
            viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false,
            nodes = (1..3).map { PrunedNode("node-$it", text = "label-$it", bounds = RectPx(0, 0, 10, 10)) }, surfaceFingerprint = "fp")
        var ready = true
        val registry = ToolRegistry()
        PerceptionQueryTools.register(registry, object : PerceptionQueryPort {
            override fun currentSurface() = surface
            override fun accessibilityReady() = ready
        })
        val pipeline = ToolPipeline(registry)
        val trimmed = pipeline.execute("ui_read_tree", mapOf("max_nodes" to 2L))
        assertEquals("READY", trimmed.data["surface_state"])
        assertEquals(3, trimmed.data["total_nodes"])
        assertEquals(2, trimmed.data["returned_nodes"])
        assertEquals(1, trimmed.data["omitted_nodes"])
        surface = surface!!.copy(nodes = emptyList())
        assertEquals("EMPTY", pipeline.execute("ui_read_tree").data["surface_state"])
        surface = surface!!.copy(isSecureFlagSuspected = true)
        assertEquals("PROTECTED", pipeline.execute("ui_read_tree").data["surface_state"])
        ready = false
        assertEquals("UNAVAILABLE", pipeline.execute("ui_read_tree").data["surface_state"])
    }

    @Test fun timesOutWhenSurfaceReadBlocks() {
        val registry = ToolRegistry()
        PerceptionQueryTools.register(registry, object : PerceptionQueryPort {
            override fun currentSurface(): ObservedSurface? {
                CountDownLatch(1).await()
                return null
            }
        })
        assertEquals(ToolErrorCode.TIMEOUT, ToolPipeline(registry)
            .execute("ui_read_tree", context = ToolCallContext(timeoutMs = 100)).errorCode)
    }

    @Test fun uiControlsFailClosedAndRecoverTapCoordinates() {
        var tapped: Pair<Int, Int>? = null
        val surface = ObservedSurface("capture", 1, ExecutionMode.MODE_1_ACCESSIBILITY, "pkg", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, nodes = listOf(PrunedNode("button", "button", "Continue", null, RectPx(10, 10, 30, 30), clickable = true)), surfaceFingerprint = "fp")
        val registry = ToolRegistry()
        UiControlTools.register(registry, object : UiControlPort {
            override fun tap(nodeId: String?, x: Int, y: Int): String { tapped = x to y; return "tapped" }
            override fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) = "swiped"
            override fun inputText(nodeId: String?, text: String) = "entered"
            override fun navigate(destination: String) = "navigated"
            override fun launchApp(packageName: String) = "launched"
            override fun currentSurface() = surface
            override fun isKnownDeadPoint(x: Int, y: Int) = x == 0 && y == 0
            override fun isEditable(nodeId: String?) = false
        })
        val pipeline = ToolPipeline(registry)
        val recovered = pipeline.execute("ui_tap", mapOf("x" to 99L, "y" to 99L, "node_id" to "button"))
        assertTrue(recovered.ok)
        assertEquals(20 to 20, tapped)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_tap", mapOf("x" to 0, "y" to 0)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_input_text", mapOf("text" to "hello")).errorCode)
    }

    @Test fun paymentCommitRequiresApprovalTicketAndBlocksProtectedSurface() {
        var commits = 0
        var surface = ObservedSurface("capture", 1, ExecutionMode.MODE_1_ACCESSIBILITY, "pkg", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, nodes = emptyList(), surfaceFingerprint = "fp")
        val registry = ToolRegistry()
        UiControlTools.register(registry, object : UiControlPort {
            override fun tap(nodeId: String?, x: Int, y: Int) = ""
            override fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) = ""
            override fun inputText(nodeId: String?, text: String) = ""
            override fun navigate(destination: String) = ""
            override fun launchApp(packageName: String) = ""
            override fun currentSurface() = surface
            override fun paymentCommit(args: Map<String, Any?>): UiPaymentDecision {
                commits++
                return UiPaymentDecision(true, "ok")
            }
        })
        val pipeline = ToolPipeline(registry)
        val args = mapOf("approval_ticket_id" to "ticket", "expected_fingerprint" to "fp")
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_payment_commit", args, ToolCallContext(approvalGranted = false)).errorCode)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_payment_commit", args, ToolCallContext(approvalGranted = true)).errorCode)
        val approved = ToolCallContext(approvalGranted = true, approvalTicketId = "ticket")
        assertEquals(ToolErrorCode.INVALID_ARGS, pipeline.execute("ui_payment_commit", args + ("approval_ticket_id" to " "), approved).errorCode)
        assertEquals(ToolErrorCode.STALE_STATE, pipeline.execute("ui_payment_commit", args + ("expected_fingerprint" to "old"), approved).errorCode)
        surface = surface.copy(windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_payment_commit", args, approved).errorCode)
        surface = surface.copy(windowSecurityState = WindowSecurityState.CONFIRMED_SAFE, isSecureFlagSuspected = true)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_payment_commit", args, approved).errorCode)
        surface = surface.copy(isSecureFlagSuspected = false, nodes = listOf(
            PrunedNode("renewal", text = "确认开通自动续费", bounds = RectPx(10, 10, 30, 30), clickable = true),
        ))
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("ui_payment_commit", args, approved).errorCode)
        assertEquals(0, commits)
        surface = surface.copy(nodes = emptyList())
        assertTrue(pipeline.execute("ui_payment_commit", args, approved).ok)
        assertEquals(1, commits)
    }

    @Test fun mode1BridgePreservesOriginalActuatorResultAndDeduplicates() {
        var calls = 0
        val actuator = object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult {
                calls++
                return when (proposal.actionId) {
                    "success" -> ActionExecutionResult(true)
                    "empty-detail" -> ActionExecutionResult(true, "")
                    else -> ActionExecutionResult(false, "detail with phone 13800138000", outcomeUnknown = true)
                }
            }
        }
        val bridge = Mode1ActuatorToolBridge(ToolPipeline(ToolRegistry()), actuator)
        val proposal = ActionProposal("success", "session", "capture", Long.MAX_VALUE, ActionKind.TAP)
        assertEquals(ActionExecutionResult(true), bridge.execute(proposal))
        assertEquals(ActionExecutionResult(true, ""), bridge.execute(proposal.copy(actionId = "empty-detail")))
        val uncertain = proposal.copy(actionId = "uncertain")
        val expected = ActionExecutionResult(false, "detail with phone 13800138000", outcomeUnknown = true)
        assertEquals(expected, bridge.execute(uncertain))
        assertEquals(expected, bridge.execute(uncertain))
        assertEquals(3, calls)

        val halt = Mode1TaskOrchestrator.Halt("EMERGENCY_STOP", "stopped")
        val haltingBridge = Mode1ActuatorToolBridge(ToolPipeline(ToolRegistry()), object : InputActuator {
            override fun execute(proposal: ActionProposal): ActionExecutionResult = throw halt
        })
        val propagated = assertThrows(Mode1TaskOrchestrator.Halt::class.java) {
            haltingBridge.execute(proposal.copy(actionId = "halt"))
        }
        assertSame(halt, propagated)
    }

    @Test fun fastBrainRegistryKeepsCleanupReportAndDebouncesRepeatedCalls() {
        val files = temp.resolve("files").apply { mkdir() }
        val cache = temp.resolve("cache").apply { mkdir() }
        val fixture = cache.resolve("cache-item").apply { writeText("data") }
        val fast = FastBrainToolRegistry(MarsSelfStorageInspector(files, cache, nowMs = { 0L }), { error("unused") })
        assertTrue(fast.availableToolNames().contains(FastBrainToolRegistry.TOOL_CLEANUP_SAFE_CACHE))
        val args = mapOf("keep_sessions" to "5")
        val first = fast.invoke(FastBrainToolRegistry.TOOL_CLEANUP_SAFE_CACHE, args)
        assertTrue(first.ok)
        assertTrue(first.output.startsWith("Abel 安全清理已完成"))
        assertTrue(first.output.contains("删除缓存文件：1 个"))
        assertFalse(fixture.exists())
        assertEquals(first, fast.invoke(FastBrainToolRegistry.TOOL_CLEANUP_SAFE_CACHE, args))
        assertEquals("UNSUPPORTED_LOCAL_TOOL:unknown", fast.invoke("unknown").output)
    }

    @Test fun voiceBridgeReusesDispatchAndPreservesVoiceStatusAndPayload() {
        val bus = EmergencyStopBus()
        val executor = MarsRootOrchestratorTest.RecordingExecutor()
        val coordinator = Mode1FastBrainFirstHopCoordinator(FastBrainPrimitiveRouter(routeCatalog(), executor, bus), bus)
        val bridge = VoiceToolBridge(coordinator, bus, slowBrainHandler = { _, _ -> error("unused") },
            conversationContextProvider = { includeResearch -> mapOf("web_research_requested" to includeResearch.toString()) })
        val request = VoiceToolCallRequest("voice-call", VoiceToolBridge.TOOL_READ_CONVERSATION_CONTEXT,
            mapOf("web_research" to "true"), VoiceEngineKind.GEMINI_LIVE)
        assertTrue(bridge.availableTools().any { it.name == request.toolName })
        assertEquals(mapOf("web_research_requested" to "true"), bridge.execute(request).payload)
        assertEquals(mapOf("web_research_requested" to "false"), bridge.execute(request.copy(arguments = emptyMap())).payload)
        assertEquals("TAINTED_TOOL_ARGS", bridge.execute(request.copy(tainted = true)).errorCode)
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertEquals(VoiceToolBridge.STATUS_EMERGENCY_STOPPED, bridge.execute(request).status)
    }

    @Test fun workstationLlmRequestUsesCatalogDefinitions() {
        val specs = WorkstationToolCatalog.listSpecs()
        assertTrue(specs.all { it.description.length <= 140 })
        val readFile = specs.single { it.name == WorkstationPolicyGate.TOOL_READ_FILE }
        assertTrue(readFile.schema.params.single { it.name == "path" }.required)
        val catalogJson = WorkstationToolCatalog.exportOpenAiToolsJson()
        val request = CloudWorkstationLlmClient.buildChatRequestJson("test-model", emptyList(), includeTools = true)
        assertTrue(request.contains("\"tools\":$catalogJson"))
    }

    @Test fun updatesTaskStateAndReadsLedgerAndReplay() {
        val registry = ToolRegistry()
        TaskStateTools.register(registry, TaskStateToolDependencies(TaskStateStore(), OrderAuditLedger(), OrderOfflineReplay()))
        val pipeline = ToolPipeline(registry)
        val task = mapOf("task_id" to "task")
        fun transition(state: String, version: Long) =
            pipeline.execute("task_transition_state", task + mapOf("state" to state, "expected_version" to version))
        assertEquals(1L, transition("RUNNING", 0).data["version"])
        assertEquals(2L, transition("COMPLETED", 1).data["version"])
        assertEquals(ToolErrorCode.BLOCKED_POLICY, transition("RUNNING", 2).errorCode)
        assertEquals(1L, pipeline.execute("task_ledger_write", task + ("type" to "TEST_EVENT")).data["sequence"])
        assertTrue(pipeline.execute("task_ledger_write", mapOf("task_id" to "another", "type" to "OTHER_EVENT")).ok)
        val events = pipeline.execute("task_ledger_read", task).data["events"] as List<*>
        assertEquals("TEST_EVENT", (events.single() as Map<*, *>)["type"])
        val states = listOf("S1_OPEN_APP_AND_STORE", "S2_SEARCH_AND_BROWSE")
        assertEquals(states, pipeline.execute("task_replay_state", mapOf("states" to states.joinToString(","))).data["states"])
        assertEquals(ToolErrorCode.INVALID_ARGS, pipeline.execute("task_replay_state", mapOf("states" to states.last())).errorCode)
    }

    @Test fun registersAllFourCategoriesAndBoundsPerception() {
        val registry = ToolRegistry()
        UiControlTools.register(registry, object : UiControlPort {
            override fun tap(nodeId: String?, x: Int, y: Int) = "$x,$y"
            override fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long) = "swiped"
            override fun inputText(nodeId: String?, text: String) = "entered"
            override fun navigate(destination: String) = "navigated"
            override fun launchApp(packageName: String) = "launched"
            override fun isEditable(nodeId: String?) = true
        })
        val surface = ObservedSurface("capture", 1, ExecutionMode.MODE_1_ACCESSIBILITY, "pkg", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, nodes = emptyList(), surfaceFingerprint = "fp")
        PerceptionQueryTools.register(registry, object : PerceptionQueryPort { override fun currentSurface() = surface })
        ExternalDiagTools.register(registry, object : ExternalDiagPort {
            override fun probe(url: String, canContinue: () -> Boolean) = WebFetchResult.Clean("public", "ok", emptyList())
        })
        val stateStore = TaskStateStore()
        TaskStateTools.register(registry, TaskStateToolDependencies(stateStore))
        assertTrue(registry.listSpecs().all { it.description.length <= 140 })
        assertEquals(6, registry.listSpecs(ToolCategory.UI_CONTROL).size)
        assertEquals(4, registry.listSpecs(ToolCategory.PERCEPTION_QUERY).size)
        assertEquals(3, registry.listSpecs(ToolCategory.EXTERNAL_DIAG).size)
        assertEquals(6, registry.listSpecs(ToolCategory.TASK_STATE).size)
        val pipeline = ToolPipeline(registry)
        val empty = pipeline.execute("ui_read_tree")
        assertEquals("EMPTY", empty.data["surface_state"])
        assertTrue(pipeline.execute("ui_tap", mapOf("x" to 5, "y" to 7)).ok)
        assertTrue(pipeline.execute("net_http_probe", mapOf("url" to "https://example.test")).ok)
        assertTrue(pipeline.execute("task_transition_state", mapOf("task_id" to "task", "state" to "RUNNING")).ok)
        assertEquals(ToolErrorCode.BLOCKED_POLICY, pipeline.execute("task_checkpoint_write", mapOf("task_id" to "task", "key" to "api_key", "value" to "sk-test-1234567890")).errorCode)
    }

    @Test fun concurrentTaskStateCompareAndSetAllowsOneWriter() {
        val store = TaskStateStore()
        val outcomes = java.util.Collections.synchronizedList(mutableListOf<ToolErrorCode?>())
        val start = java.util.concurrent.CountDownLatch(1)
        val workers = (1..8).map { index -> Thread {
            start.await()
            runCatching { store.transition("t", if (index % 2 == 0) "RUNNING" else "PAUSED", 0L) }
                .onSuccess { outcomes += null }
                .onFailure { outcomes += (it as? ToolExecutionException)?.errorCode }
        } }
        workers.forEach(Thread::start)
        start.countDown()
        workers.forEach { it.join() }
        assertEquals(1, outcomes.count { it == null })
        assertEquals(7, outcomes.count { it == ToolErrorCode.CONFLICT })
    }
}
