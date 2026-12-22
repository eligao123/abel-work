package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec

class RemoteAuditedCommandPlannerTest {
    private val planner = RemoteAuditedCommandPlanner()

    @Test
    fun plansExplicitCommandAndOnlyConfirmationSubmitsSavedPlan() {
        var plannerCall = false
        val result = planner.plan("查看当前仓库状态") { system, request ->
            plannerCall = true
            assertTrue("只读命令规划器" in system)
            assertTrue("查看当前仓库状态" in request)
            """{"command":["git","status"],"workspace":"mobile-agent-v2","ask_user":null,"summary":"查看仓库状态"}"""
        }
        assertTrue(plannerCall)
        val plan = assertInstanceOf(RemoteAuditedCommandPlanner.Result.Ready::class.java, result).plan
        assertEquals(listOf("git", "--no-optional-locks", "-c", "core.fsmonitor=false", "status", "--ignore-submodules=all"), plan.command)

        val config = RemoteNodeConnectionConfig(true, bearerToken = "never-display-this")
        val generation = Any()
        val drafts = RemoteAuditedCommandDrafts(nowMs = { 0L })
        val draft = drafts.begin("chat-a", config, generation)
        assertTrue(drafts.publish("chat-a", draft, plan) { true })
        assertNull(drafts.confirm("chat-a", "wrong", config, generation))
        assertNull(drafts.confirm("chat-b", draft.code, config, generation))
        assertNull(drafts.confirm("chat-a", draft.code, config.copy(endpointUrl = "https://node.example"), generation))
        val submission = requireNotNull(drafts.confirm("chat-a", draft.code, config, generation))
        assertEquals(plan, submission.plan)
        drafts.finish(submission, started = true)
        assertNull(drafts.confirm("chat-a", draft.code, config, generation))
    }

    @Test
    fun refusesRawNaturalLanguageShellAndUnsupportedCommands() {
        val rawGoal = planner.parseAndValidate("""{"command":["请帮我检查这个仓库"],"summary":"检查仓库"}""")
        assertInstanceOf(RemoteAuditedCommandPlanner.Result.Rejected::class.java, rawGoal)
        for (cmd in listOf(
            listOf("sh", "-c", "git status"), listOf("bash", "-c", "echo ok"),
            listOf("python3", "check.py"), listOf("git", "status", "--porcelain"),
            listOf("ls", "-la\n; rm -rf /"), listOf("pwd\u0000"),
        )) {
            assertInstanceOf(
                RemoteAuditedCommandPlanner.Result.Rejected::class.java,
                planner.parseAndValidate(StrictJsonCodec.encode(mapOf("command" to cmd, "summary" to "查看"))),
            )
        }
    }

    @Test
    fun refusesPathTraversalAbsoluteWorkspaceDangerousCommandAndCredentials() {
        for (workspace in listOf("../../etc", "/home/user", "repo/../outside", "repo//dir", "./src")) {
            assertInstanceOf(
                RemoteAuditedCommandPlanner.Result.Rejected::class.java,
                planner.parseAndValidate("""{"command":["ls"],"workspace":"$workspace","summary":"查看"}"""),
            )
        }
        for (command in listOf(listOf("rm", "-rf", "/"), listOf("mkfs"), listOf("dd"), listOf("shutdown"), listOf("reboot"))) {
            assertInstanceOf(
                RemoteAuditedCommandPlanner.Result.Rejected::class.java,
                planner.parseAndValidate(StrictJsonCodec.encode(mapOf("command" to command, "summary" to "操作"))),
            )
        }
        assertInstanceOf(
            RemoteAuditedCommandPlanner.Result.Rejected::class.java,
            planner.parseAndValidate("""{"command":["ls"],"workspace":"private\u002dtoken","summary":"查看"}""", "private-token"),
        )
        assertTrue(containsRemoteSecret(mapOf("ask_user" to "enter private-token"), "private-token"))
    }

    @Test
    fun credentialIsBlockedBeforeModelAccessAndInDecodedEventPayload() {
        var modelCalled = false
        val result = planner.plan("检查 private-token", "private-token") { _, _ ->
            modelCalled = true
            error("credential sent to model")
        }
        assertInstanceOf(RemoteAuditedCommandPlanner.Result.Rejected::class.java, result)
        assertFalse(modelCalled)

        val event = RemoteNodeEventFrame(
            RemoteNodeFrameKind.ASK_USER, "task-1", 1, 0,
            """{"question":"private\u002dtoken"}""", "digest",
        )
        val target = ProjectExecutionTarget.RemoteMarsNode("qa", "http://127.0.0.1:9420")
        assertNull(RemoteMarsNodeFrameMapper.map(event, target, "private-token"))
        assertInstanceOf(MappedRemoteNodeEvent.AskUser::class.java, RemoteMarsNodeFrameMapper.map(event, target))
    }

    @Test
    fun explicitRouteIsOptIn() {
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.NotRemote, RemoteAuditedCommandRoutePolicy.parse("你好，帮我查下天气", true))
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.NotRemote, RemoteAuditedCommandRoutePolicy.parse("/remote 查看", false))
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.NotRemote, RemoteAuditedCommandRoutePolicy.parse("/remotely inspect", true))
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.Plan("查看仓库状态"), RemoteAuditedCommandRoutePolicy.parse("/remote 查看仓库状态", true))
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.Cancel, RemoteAuditedCommandRoutePolicy.parse("/remote-cancel", true))
        assertEquals(RemoteAuditedCommandRoutePolicy.Decision.Answer("id1", "完成"), RemoteAuditedCommandRoutePolicy.parse("/remote-answer id1 完成", true))
    }
}
