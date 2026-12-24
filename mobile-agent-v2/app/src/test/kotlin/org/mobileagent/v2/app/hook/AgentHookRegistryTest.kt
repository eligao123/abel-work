package org.mobileagent.v2.app.hook

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolExecutor
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.terminal.AgentRunState
import org.mobileagent.v2.app.terminal.PlanTodoItem
import org.mobileagent.v2.app.terminal.WorkstationAgentOrchestrator
import org.mobileagent.v2.app.terminal.WorkstationLlmAction
import org.mobileagent.v2.app.terminal.WorkstationLlmClient
import org.mobileagent.v2.app.terminal.WorkstationLlmMessage
import org.mobileagent.v2.app.terminal.WorkstationLlmReply
import org.mobileagent.v2.app.terminal.WorkstationOrchestratorCallbacks
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.terminal.WorkstationProjectPlan
import org.mobileagent.v2.app.terminal.WorkstationSnapshotManager
import org.mobileagent.v2.app.terminal.WorkstationToolCall
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AgentHookRegistryTest {

    private fun context(
        event: AgentHookEvent,
        domain: String = "test",
        scopeKey: String = "scope:1",
        toolName: String? = "read_file",
        riskTier: String? = "L0_READ_ONLY",
        success: Boolean? = null,
        containsUntrusted: Boolean = false,
        metadata: Map<String, String> = emptyMap(),
    ) = AgentHookContext(
        event = event,
        domain = domain,
        scopeKey = scopeKey,
        toolName = toolName,
        riskTier = riskTier,
        success = success,
        containsUntrusted = containsUntrusted,
        metadata = metadata,
    )

    private fun registration(
        id: String,
        events: Set<AgentHookEvent> = AgentHookEvent.values().toSet(),
        priority: Int = 100,
        failurePolicy: HookFailurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
        handler: (AgentHookContext) -> HookDecision,
    ) = AgentHookRegistration(
        id = id,
        events = events,
        priority = priority,
        failurePolicy = failurePolicy,
        handler = AgentHookHandler { handler(it) },
    )

    @Test
    fun ordersHooksByPriorityThenRegistrationOrderAndListsDeterministically() {
        val registry = AgentHookRegistry()
        val order = mutableListOf<String>()
        registry.register(registration("hook.p100", priority = 100) { order += "p100"; HookDecision.Allow })
        registry.register(registration("hook.p50.first", priority = 50) { order += "p50.first"; HookDecision.Allow })
        registry.register(registration("hook.p50.second", priority = 50) { order += "p50.second"; HookDecision.Allow })
        registry.register(registration("hook.p10", priority = 10) { order += "p10"; HookDecision.Allow })
        registry.register(
            registration(
                id = "hook.p50.after_only",
                events = setOf(AgentHookEvent.AFTER_TOOL_CALL),
                priority = 50,
            ) { order += "after_only"; HookDecision.Allow },
        )

        val result = registry.dispatch(
            AgentHookEvent.BEFORE_TOOL_CALL,
            context(AgentHookEvent.BEFORE_TOOL_CALL),
        )

        assertTrue(result.allowed)
        assertEquals(listOf("p10", "p50.first", "p50.second", "p100"), order)
        assertEquals(
            listOf("hook.p10", "hook.p50.first", "hook.p50.second", "hook.p50.after_only", "hook.p100"),
            registry.list().map { it.id },
        )
    }

    @Test
    fun rejectsInvalidAndDuplicateIdsAndSupportsUnregister() {
        val registry = AgentHookRegistry()
        val calls = mutableListOf<String>()
        registry.register(registration("hook.one") { calls += "one"; HookDecision.Allow })

        assertThrows(IllegalArgumentException::class.java) {
            registry.register(registration("hook.one") { calls += "duplicate"; HookDecision.Allow })
        }
        assertThrows(IllegalArgumentException::class.java) {
            registry.register(registration("x") { HookDecision.Allow })
        }
        assertThrows(IllegalArgumentException::class.java) {
            registry.register(registration("bad id!") { HookDecision.Allow })
        }

        assertTrue(registry.unregister("hook.one"))
        assertFalse(registry.unregister("hook.one"))
        assertTrue(registry.list().isEmpty())
        val result = registry.dispatch(AgentHookEvent.BEFORE_TOOL_CALL, context(AgentHookEvent.BEFORE_TOOL_CALL))
        assertTrue(result.allowed)
        assertTrue(calls.isEmpty())
    }

    @Test
    fun blockShortCircuitsPreservingAnnotationsAndAnnotationsAreTruncated() {
        val registry = AgentHookRegistry()
        val invoked = mutableListOf<String>()
        registry.register(registration("hook.annotate.first", priority = 10) {
            invoked += "annotate.first"
            HookDecision.Annotate("first note")
        })
        registry.register(registration("hook.annotate.long", priority = 20) {
            invoked += "annotate.long"
            HookDecision.Annotate("  " + "超长提示".repeat(120) + "\nsecond line  ")
        })
        registry.register(registration("hook.block", priority = 30) {
            invoked += "block"
            HookDecision.Block("TEST_BLOCK", "blocked by test hook")
        })
        registry.register(registration("hook.after.block", priority = 40) {
            invoked += "after.block"
            HookDecision.Annotate("must not run")
        })

        val result = registry.dispatch(AgentHookEvent.BEFORE_TOOL_CALL, context(AgentHookEvent.BEFORE_TOOL_CALL))

        assertFalse(result.allowed)
        assertEquals("hook.block", result.blockedBy)
        assertEquals("TEST_BLOCK", result.blockReasonCode)
        assertEquals("blocked by test hook", result.blockDetail)
        assertEquals(listOf("annotate.first", "annotate.long", "block"), invoked)
        assertEquals(2, result.annotations.size)
        assertEquals("first note", result.annotations[0])
        assertEquals(AgentHookRegistry.MAX_ANNOTATION_CHARS, result.annotations[1].length)
        assertFalse(result.annotations[1].contains('\n'))
        assertTrue(result.errors.isEmpty())
    }

    @Test
    fun failClosedExceptionShortCircuitsWhileFailOpenRecordsAndContinues() {
        val failClosed = AgentHookRegistry()
        val laterInvoked = mutableListOf<String>()
        failClosed.register(
            registration(
                id = "hook.fail_closed",
                priority = 1,
                failurePolicy = HookFailurePolicy.FAIL_CLOSED,
            ) { throw IllegalStateException("sensitive message must not leak") },
        )
        failClosed.register(registration("hook.later", priority = 2) {
            laterInvoked += "later"
            HookDecision.Allow
        })

        val closed = failClosed.dispatch(AgentHookEvent.BEFORE_TOOL_CALL, context(AgentHookEvent.BEFORE_TOOL_CALL))
        assertFalse(closed.allowed)
        assertEquals("hook.fail_closed", closed.blockedBy)
        assertEquals("HOOK_EXCEPTION:hook.fail_closed", closed.blockReasonCode)
        assertFalse(closed.blockDetail.orEmpty().contains("sensitive message"))
        assertTrue(closed.errors.any { "hook.fail_closed" in it && "FAIL_CLOSED" in it })
        assertTrue(laterInvoked.isEmpty())

        val failOpen = AgentHookRegistry()
        failOpen.register(
            registration(
                id = "hook.fail_open",
                priority = 1,
                failurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
            ) { throw IllegalArgumentException("telemetry offline") },
        )
        failOpen.register(registration("hook.observes", priority = 2) {
            laterInvoked += "observes"
            HookDecision.Annotate("observed")
        })

        val open = failOpen.dispatch(AgentHookEvent.BEFORE_TOOL_CALL, context(AgentHookEvent.BEFORE_TOOL_CALL))
        assertTrue(open.allowed)
        assertEquals(listOf("observes"), laterInvoked)
        assertEquals(listOf("observed"), open.annotations)
        assertTrue(open.errors.any { "hook.fail_open" in it && "FAIL_OPEN_LOG" in it })
        assertFalse(open.errors.any { "telemetry offline" in it })
    }

    @Test
    fun neverSwallowsInterruptedException() {
        val registry = AgentHookRegistry()
        registry.register(
            registration(
                id = "hook.interrupted",
                failurePolicy = HookFailurePolicy.FAIL_OPEN_LOG,
            ) { throw InterruptedException("stop") },
        )

        assertThrows(InterruptedException::class.java) {
            registry.dispatch(AgentHookEvent.BEFORE_TOOL_CALL, context(AgentHookEvent.BEFORE_TOOL_CALL))
        }
    }

    @Test
    fun builtInUntrustedHookAnnotatesOnlyConfiguredEventsAndUntrustedData() {
        val registration = BuiltInAgentHooks.untrustedOutputAnnotationHook()
        assertEquals(setOf(AgentHookEvent.AFTER_TOOL_CALL, AgentHookEvent.AFTER_COMPACTION), registration.events)
        assertEquals(HookFailurePolicy.FAIL_OPEN_LOG, registration.failurePolicy)

        val registry = AgentHookRegistry().also { it.register(registration) }
        val untrusted = registry.dispatch(
            AgentHookEvent.AFTER_TOOL_CALL,
            context(AgentHookEvent.AFTER_TOOL_CALL, containsUntrusted = true),
        )
        assertTrue(untrusted.allowed)
        assertEquals(listOf(BuiltInAgentHooks.UNTRUSTED_DATA_OBSERVED), untrusted.annotations)

        val clean = registry.dispatch(
            AgentHookEvent.AFTER_COMPACTION,
            context(AgentHookEvent.AFTER_COMPACTION, containsUntrusted = false),
        )
        assertTrue(clean.allowed)
        assertTrue(clean.annotations.isEmpty())

        val wrongEvent = registry.dispatch(
            AgentHookEvent.BEFORE_TOOL_CALL,
            context(AgentHookEvent.BEFORE_TOOL_CALL, containsUntrusted = true),
        )
        assertTrue(wrongEvent.allowed)
        assertTrue(wrongEvent.annotations.isEmpty())
    }

    @Test
    fun builtInAuditCallbackCoversAllEventsAndNeverLeaksMetadataValues() {
        val audits = mutableListOf<Pair<String, String>>()
        val registration = BuiltInAgentHooks.auditCallbackHook { event, detail -> audits += event to detail }
        assertEquals(AgentHookEvent.values().toSet(), registration.events)
        assertEquals(HookFailurePolicy.FAIL_OPEN_LOG, registration.failurePolicy)

        val registry = AgentHookRegistry().also { it.register(registration) }
        for (event in AgentHookEvent.values()) {
            val result = registry.dispatch(
                event,
                context(
                    event = event,
                    domain = "workstation",
                    scopeKey = "workstation:run-1",
                    toolName = "read_file",
                    riskTier = "L0_READ_ONLY",
                    success = true,
                    containsUntrusted = true,
                    metadata = mapOf("raw_args" to "hidden-argument-value", "token" to "hidden-token-value"),
                ),
            )
            assertTrue(result.allowed)
        }

        assertEquals(AgentHookEvent.values().size, audits.size)
        assertEquals(AgentHookEvent.BEFORE_TOOL_CALL.name, audits.first().first)
        for ((_, detail) in audits) {
            assertTrue(detail.contains("domain=workstation"))
            assertTrue(detail.contains("scopeKey=workstation:run-1"))
            assertTrue(detail.contains("toolName=read_file"))
            assertTrue(detail.contains("riskTier=L0_READ_ONLY"))
            assertTrue(detail.contains("success=true"))
            assertTrue(detail.contains("containsUntrusted=true"))
            assertFalse(detail.contains("hidden-argument-value"))
            assertFalse(detail.contains("hidden-token-value"))
            assertFalse(detail.contains("raw_args"))
        }
    }

    @Test
    fun defaultRegistryIncludesUntrustedHookAndOptionalAuditCallback() {
        val noAudit = BuiltInAgentHooks.defaultRegistry()
        assertEquals(listOf(BuiltInAgentHooks.UNTRUSTED_OUTPUT_HOOK_ID), noAudit.list().map { it.id })

        val audits = mutableListOf<Pair<String, String>>()
        val withAudit = BuiltInAgentHooks.defaultRegistry { event, detail -> audits += event to detail }
        assertEquals(
            setOf(BuiltInAgentHooks.UNTRUSTED_OUTPUT_HOOK_ID, BuiltInAgentHooks.AUDIT_CALLBACK_HOOK_ID),
            withAudit.list().map { it.id }.toSet(),
        )
        withAudit.dispatch(
            AgentHookEvent.AFTER_TOOL_CALL,
            context(AgentHookEvent.AFTER_TOOL_CALL, containsUntrusted = true),
        )
        assertEquals(1, audits.size)
        assertEquals(AgentHookEvent.AFTER_TOOL_CALL.name, audits.single().first)
    }

    @Test
    fun chatToolRegistryBeforeHookBlocksExecutorAndSeesSessionScope() {
        val registry = ChatToolRegistry()
        var executed = 0
        registry.register(
            spec = ChatToolSpec(
                name = "echo",
                description = "echo",
                parametersSchema = mapOf("type" to "object"),
                readOnly = true,
            ),
            executor = ChatToolExecutor { _, _ ->
                executed += 1
                ChatToolExecutionResult.Immediate(status = "ok", body = "echo")
            },
        )
        val seen = mutableListOf<AgentHookContext>()
        val hooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.chat.block",
                    events = setOf(AgentHookEvent.BEFORE_TOOL_CALL),
                    failurePolicy = HookFailurePolicy.FAIL_CLOSED,
                ) { ctx ->
                    seen += ctx
                    HookDecision.Block("CHAT_TEST_BLOCK", "blocked chat tool")
                },
            )
        }
        registry.setHookRegistry(hooks)

        val result = registry.execute(
            ChatToolCall("call_1", "echo", "{}"),
            setOf("echo"),
            ChatToolExecutionContext(sessionId = "sess-1"),
        ) as ChatToolExecutionResult.Immediate

        assertEquals("hook_blocked", result.status)
        assertTrue(result.body.contains("HOOK_BLOCKED(CHAT_TEST_BLOCK)"))
        assertTrue(result.body.contains("blocked chat tool"))
        assertEquals(0, executed)
        assertEquals(1, seen.size)
        assertEquals(AgentHookEvent.BEFORE_TOOL_CALL, seen.single().event)
        assertEquals("chat", seen.single().domain)
        assertEquals("chat:sess-1", seen.single().scopeKey)
        assertEquals("echo", seen.single().toolName)
        assertEquals("L0_READ_ONLY", seen.single().riskTier)
    }

    @Test
    fun chatToolRegistryFailClosedExceptionBlocksAndAfterHookSeesUntrustedAndSuccess() {
        val afterContexts = mutableListOf<AgentHookContext>()
        val hooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.chat.after",
                    events = setOf(AgentHookEvent.AFTER_TOOL_CALL),
                ) { ctx ->
                    afterContexts += ctx
                    HookDecision.Allow
                },
            )
        }
        val registry = ChatToolRegistry(hookRegistry = hooks)
        registry.register(
            spec = ChatToolSpec("wrapped", "wrapped", mapOf("type" to "object"), readOnly = true),
            executor = ChatToolExecutor { _, _ ->
                ChatToolExecutionResult.Immediate(
                    status = "ok",
                    body = "<untrusted_tool_output tool=\"wrapped\">\nuntrusted body\n</untrusted_tool_output>",
                )
            },
        )
        registry.register(
            spec = ChatToolSpec("plain", "plain", mapOf("type" to "object"), readOnly = true),
            executor = ChatToolExecutor { _, _ ->
                ChatToolExecutionResult.Immediate(status = "ok", body = "plain output")
            },
        )
        registry.register(
            spec = ChatToolSpec("failed", "failed", mapOf("type" to "object"), readOnly = false),
            executor = ChatToolExecutor { _, _ ->
                ChatToolExecutionResult.Immediate(status = "blocked_taint", body = "rejected")
            },
        )

        registry.execute(
            ChatToolCall("c1", "wrapped", "{}"),
            setOf("wrapped"),
            ChatToolExecutionContext(sessionId = "sess-2"),
        )
        registry.execute(
            ChatToolCall("c2", "plain", "{}"),
            setOf("plain"),
            ChatToolExecutionContext(sessionId = "sess-2"),
        )
        registry.execute(
            ChatToolCall("c3", "failed", "{}"),
            setOf("failed"),
            ChatToolExecutionContext(sessionId = "sess-2"),
        )

        assertEquals(3, afterContexts.size)
        assertTrue(afterContexts[0].containsUntrusted)
        assertEquals(true, afterContexts[0].success)
        assertEquals("chat:sess-2", afterContexts[0].scopeKey)
        assertFalse(afterContexts[1].containsUntrusted)
        assertEquals(true, afterContexts[1].success)
        assertFalse(afterContexts[2].containsUntrusted)
        assertEquals(false, afterContexts[2].success)
        assertEquals("L1_SANDBOX_AUTO", afterContexts[2].riskTier)

        val blockingHooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.chat.fail_closed",
                    events = setOf(AgentHookEvent.BEFORE_TOOL_CALL),
                    failurePolicy = HookFailurePolicy.FAIL_CLOSED,
                ) { throw IllegalStateException("boom") },
            )
        }
        registry.setHookRegistry(blockingHooks)
        val blocked = registry.execute(
            ChatToolCall("c4", "plain", "{}"),
            setOf("plain"),
            ChatToolExecutionContext(sessionId = "sess-2"),
        ) as ChatToolExecutionResult.Immediate
        assertEquals("hook_blocked", blocked.status)
        assertTrue(blocked.body.contains("HOOK_EXCEPTION:hook.chat.fail_closed"))
    }

    @Test
    fun workstationHardDenyIsNotBypassedByAllowHook(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, ".env").writeText("SECRET_VALUE_DO_NOT_READ", StandardCharsets.UTF_8)
        val hookContexts = mutableListOf<AgentHookContext>()
        val hooks = allowAllRegistry(hookContexts)
        val llm = ScriptedLlmClient(
            listOf(
                reply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("read_file", mapOf("path" to ".env")),
                    ),
                ),
                reply(WorkstationLlmAction.FinalAnswer("已拒绝读取敏感文件")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = orchestrator(workspace, filesDir, llm, hooks, audits)

        orchestrator.startTask("检查 .env")

        val completed = orchestrator.state() as AgentRunState.Completed
        assertEquals("已拒绝读取敏感文件", completed.summary)
        assertTrue(audits.any { it.first == "WORKSTATION_HARD_DENY" })
        assertTrue(llm.seenUserMessages.any { "HARD_DENY" in it })
        assertFalse(llm.seenUserMessages.any { "SECRET_VALUE_DO_NOT_READ" in it })
        assertTrue(hookContexts.none { it.event == AgentHookEvent.BEFORE_TOOL_CALL })
    }

    @Test
    fun workstationL2ApprovalIsNotSkippedByAllowHook(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        val hookContexts = mutableListOf<AgentHookContext>()
        val hooks = allowAllRegistry(hookContexts)
        val llm = ScriptedLlmClient(
            listOf(
                reply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("run_command", mapOf("command" to "rm -rf tmp_dir")),
                    ),
                ),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = orchestrator(workspace, filesDir, llm, hooks, audits)

        orchestrator.startTask("执行高危命令")

        assertTrue(orchestrator.state() is AgentRunState.WaitingL2Approval)
        assertTrue(
            hookContexts.any {
                it.event == AgentHookEvent.BEFORE_TOOL_CALL &&
                    it.toolName == "run_command" &&
                    it.riskTier == "L2_HUMAN_APPROVAL"
            },
        )
        assertTrue(audits.any { it.first == "WORKSTATION_L2_SUSPENDED" })
        assertFalse(audits.any { it.first == "WORKSTATION_L2_APPROVED" })
    }

    @Test
    fun workstationVerificationGateRejectionIsNotBypassedByAllowHook(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("def val():\n    return 1\n", StandardCharsets.UTF_8)
        val verificationCommand = "python3 -m py_compile app.py"
        val plan = WorkstationProjectPlan(
            planId = "plan-hook-gate",
            title = "Fix app.py",
            projectDir = "demo",
            summary = "Patch then verify",
            plannedFiles = listOf("app.py"),
            verificationCommand = verificationCommand,
            todos = listOf(PlanTodoItem("1", "Patch app.py")),
        )
        val hookContexts = mutableListOf<AgentHookContext>()
        val hooks = allowAllRegistry(hookContexts)
        val llm = ScriptedLlmClient(
            listOf(
                reply(WorkstationLlmAction.PlanProposal(plan)),
                reply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall(
                            "apply_patch",
                            mapOf("path" to "app.py", "old_text" to "return 1", "new_text" to "return 42"),
                        ),
                    ),
                ),
                reply(WorkstationLlmAction.FinalAnswer("完成，已验证 1")),
                reply(WorkstationLlmAction.FinalAnswer("完成，已验证 2")),
                reply(WorkstationLlmAction.FinalAnswer("完成，已验证 3")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = orchestrator(workspace, filesDir, llm, hooks, audits)

        orchestrator.startTask("修复 app.py 并验证")

        val finalState = orchestrator.state() as AgentRunState.PendingFinalReview
        assertTrue("UNVERIFIED" in finalState.summary)
        assertTrue(audits.any { it.first == "WORKSTATION_VERIFICATION_GATE_REJECTED" })
        assertTrue(llm.seenUserMessages.count { "VERIFICATION_REQUIRED:" in it } >= 2)
        assertTrue(hookContexts.none { it.event == AgentHookEvent.BEFORE_FINAL_ANSWER })
        assertTrue(File(workspace, "app.py").readText(StandardCharsets.UTF_8).contains("return 42"))
    }

    @Test
    fun workstationBeforeToolHookBlockPreventsExecutionAndReturnsHookBlockedFeedback(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("HOOK_BLOCK_SECRET_FILE_BODY", StandardCharsets.UTF_8)
        val hooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.workstation.block",
                    events = setOf(AgentHookEvent.BEFORE_TOOL_CALL),
                    failurePolicy = HookFailurePolicy.FAIL_CLOSED,
                ) { HookDecision.Block("POLICY_BLOCK", "blocked by workstation hook") },
            )
        }
        val llm = ScriptedLlmClient(
            listOf(
                reply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("read_file", mapOf("path" to "app.py")),
                    ),
                ),
                reply(WorkstationLlmAction.FinalAnswer("已停止")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = orchestrator(workspace, filesDir, llm, hooks, audits)

        orchestrator.startTask("读取 app.py")

        assertTrue(orchestrator.state() is AgentRunState.Completed)
        assertTrue(llm.seenUserMessages.any { "HOOK_BLOCKED(POLICY_BLOCK)" in it })
        assertFalse(llm.seenUserMessages.any { "HOOK_BLOCK_SECRET_FILE_BODY" in it })
        assertTrue(audits.any { it.first == "WORKSTATION_HOOK_BLOCKED" && "POLICY_BLOCK" in it.second })
    }

    @Test
    fun workstationAfterToolHookReceivesUntrustedMarker(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        File(workspace, "app.py").writeText("fun main() = println(42)\n", StandardCharsets.UTF_8)
        val afterContexts = mutableListOf<AgentHookContext>()
        val hooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.workstation.after",
                    events = setOf(AgentHookEvent.AFTER_TOOL_CALL),
                ) { ctx ->
                    afterContexts += ctx
                    HookDecision.Allow
                },
            )
        }
        val llm = ScriptedLlmClient(
            listOf(
                reply(
                    WorkstationLlmAction.ToolInvocation(
                        WorkstationToolCall("read_file", mapOf("path" to "app.py")),
                    ),
                ),
                reply(WorkstationLlmAction.FinalAnswer("读取完成")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        orchestrator(workspace, filesDir, llm, hooks, audits).startTask("读取 app.py")

        assertEquals(1, afterContexts.size)
        assertEquals(AgentHookEvent.AFTER_TOOL_CALL, afterContexts.single().event)
        assertEquals("read_file", afterContexts.single().toolName)
        assertEquals(true, afterContexts.single().success)
        assertTrue(afterContexts.single().containsUntrusted)
    }

    @Test
    fun workstationFinalAnswerHookBlockReturnsToModelAndNeverFinishesEarly(@TempDir tempDir: Path) {
        val workspace = tempDir.resolve("ws").toFile().apply { mkdirs() }
        val filesDir = tempDir.resolve("files").toFile().apply { mkdirs() }
        val finalAttempts = AtomicInteger(0)
        val hooks = AgentHookRegistry().also {
            it.register(
                registration(
                    id = "hook.workstation.final",
                    events = setOf(AgentHookEvent.BEFORE_FINAL_ANSWER),
                    failurePolicy = HookFailurePolicy.FAIL_CLOSED,
                ) {
                    if (finalAttempts.getAndIncrement() == 0) {
                        HookDecision.Block("NEED_MORE_WORK", "finish later")
                    } else {
                        HookDecision.Allow
                    }
                },
            )
        }
        val llm = ScriptedLlmClient(
            listOf(
                reply(WorkstationLlmAction.FinalAnswer("第一次回答")),
                reply(WorkstationLlmAction.FinalAnswer("第二次回答")),
            ),
        )
        val audits = mutableListOf<Pair<String, String>>()
        val orchestrator = orchestrator(workspace, filesDir, llm, hooks, audits)

        orchestrator.startTask("输出最终回答")

        val completed = orchestrator.state() as AgentRunState.Completed
        assertEquals("第二次回答", completed.summary)
        assertEquals(2, finalAttempts.get())
        assertTrue(llm.seenUserMessages.any { "FINAL_ANSWER_HOOK_BLOCKED(NEED_MORE_WORK)" in it })
        assertTrue(audits.any { it.first == "WORKSTATION_FINAL_ANSWER_HOOK_BLOCKED" && "NEED_MORE_WORK" in it.second })
    }

    private fun allowAllRegistry(contexts: MutableList<AgentHookContext>): AgentHookRegistry =
        AgentHookRegistry().also { registry ->
            registry.register(
                registration(
                    id = "hook.allow_all",
                    events = AgentHookEvent.values().toSet(),
                    priority = 1,
                ) { ctx ->
                    contexts += ctx
                    HookDecision.Allow
                },
            )
        }

    private fun reply(action: WorkstationLlmAction): WorkstationLlmReply =
        WorkstationLlmReply(action, TokenUsage(promptTokens = 20, completionTokens = 10))

    private fun orchestrator(
        workspace: File,
        filesDir: File,
        llm: WorkstationLlmClient,
        hooks: AgentHookRegistry,
        audits: MutableList<Pair<String, String>>,
    ): WorkstationAgentOrchestrator = WorkstationAgentOrchestrator(
        workspaceRoot = workspace,
        policyGate = WorkstationPolicyGate(workspace),
        snapshotManager = WorkstationSnapshotManager(filesDir),
        llmClientProvider = { llm },
        gatewayProvider = { error("Unexpected terminal gateway invocation in hook test") },
        shellEnvProvider = { "/bin/sh" to emptyMap() },
        ioExecutor = Executor { runnable -> runnable.run() },
        emergencyStopBus = EmergencyStopBus(),
        callbacks = object : WorkstationOrchestratorCallbacks {
            override fun onAuditEvent(eventType: String, detail: String) {
                audits += eventType to detail
            }
        },
        hookRegistry = hooks,
    )

    private class ScriptedLlmClient(replies: List<WorkstationLlmReply>) : WorkstationLlmClient {
        private val queue = ArrayDeque(replies)
        val seenUserMessages = mutableListOf<String>()

        override fun complete(
            taskId: String,
            messages: List<WorkstationLlmMessage>,
            deadlineNanos: Long,
            cancelHandle: AtomicReference<(() -> Unit)?>,
        ): WorkstationLlmReply {
            messages.lastOrNull { it.role == "user" }?.let { seenUserMessages += it.content }
            if (queue.isEmpty()) throw IllegalStateException("unexpected extra LLM call")
            return queue.removeFirst()
        }
    }
}
