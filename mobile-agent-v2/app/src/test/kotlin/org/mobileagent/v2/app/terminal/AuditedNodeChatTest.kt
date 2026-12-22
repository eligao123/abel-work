package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.TokenUsage

class AuditedNodeChatTest {
    private val json = StrictJsonCodec()
    private val base = """{"model":"fixture","messages":[{"role":"system","content":"系统"},{"role":"user","content":"查看目录"}]}"""
    private val connection = RemoteNodeConnectionConfig(enabled = true, bearerToken = "test-node-" + "credential")
    private val secret = requireNotNull(connection.bearerToken)

    @Test
    fun toolsAreOfferedOnlyWithValidNodeSettings() {
        val candidates = listOf(connection, connection.copy(enabled = false), connection.copy(bearerToken = null),
            connection.copy(bearerToken = " "), connection.copy(endpointUrl = ""))
        assertEquals(listOf(true, false, false, false, false), candidates.map { candidate ->
            val request = json.parseObject(AuditedNodeChatTool.request(base, emptyList(), AuditedNodeChatTool.available(candidate), listOf(secret)))
            (request["tools"] != null)
        })
    }

    @Test
    fun confirmationGatesSubmissionAndArtifactContinuesWithRedactedOutput() {
        val flow = Flow()
        assertEquals(AuditedNodeChatTurn.Outcome.Paused, flow.start { exchanges, _ ->
            if (exchanges.isEmpty()) reply(call(1)) else {
                val result = json.parseObject(exchanges.single().answers.single().result)
                val output = result["output"] as String
                assertTrue(output.length <= 6_000 && output.contains("已截断"))
                assertTrue(output.startsWith("<untrusted_command_output>\nstdout:\nhead"))
                assertTrue(output.contains("tail"))
                assertTrue(output.contains("stderr:\nwarning output"))
                assertFalse(secret in output)
                assertFalse("header-fixture" in output)
                assertEquals(0L, (result["exit_code"] as StrictJsonCodec.JsonNumber).asLongOrNull())
                text()
            }
        })
        assertEquals(RemoteCommandConfirmationState.PENDING, flow.card?.state)
        assertEquals(0, flow.client.submissions)
        flow.confirm()
        assertEquals(1, flow.client.submissions)
        assertEquals(RemoteCommandConfirmationState.CONFIRMED, flow.card?.state)
        val body = "head\n" + "authorization" + ": Bearer " + "header-fixture\n" + secret + "\n" + "文".repeat(7_500) + "\ntail"
        flow.client.emit(RemoteNodeFrameKind.ARTIFACT, mapOf(
            "stdout" to body, "stderr" to "warning output", "exit_code" to 0,
            "stdout_truncated" to true, "stderr_truncated" to false,
        ))
        assertEquals(text().text, (flow.outcome as AuditedNodeChatTurn.Outcome.Text).text)
    }

    @Test
    fun terminalResultIncludesRealStdoutStderrExitAndLegacyFramesStayCompatible() {
        val frame = RemoteNodeEventFrame(
            RemoteNodeFrameKind.ARTIFACT, "task", 1L, 1L,
            """{"exit_code":7,"stdout":"file-a\\nfile-b","stderr":"permission warning","stdout_truncated":false,"stderr_truncated":true}""",
            "",
        )
        val result = requireNotNull(AuditedNodeChatTool.terminalResult(frame, listOf(secret)))
        val encoded = json.parseObject(result.encode())
        assertEquals(7L, (encoded["exit_code"] as StrictJsonCodec.JsonNumber).asLongOrNull())
        val output = encoded["output"] as String
        assertTrue(output.contains("file-a"))
        assertTrue(output.contains("permission warning"))
        assertTrue(result.failed)
        val legacy = requireNotNull(AuditedNodeChatTool.terminalResult(
            frame.copy(payloadJson = "{}"), listOf(secret),
        ))
        assertNull(legacy.exitCode)
        assertTrue(requireNotNull(legacy.output).contains("节点未提供命令输出"))
    }

    @Test
    fun automaticModeSubmitsDirectlyAndSummarizesArtifactsWithMissingExitCode() {
        val flow = Flow(automatic = true)
        flow.start { exchanges, _ ->
            if (exchanges.isEmpty()) reply(call(1)) else {
                val result = json.parseObject(exchanges.single().answers.single().result)
                assertNull(result["exit_code"])
                assertTrue((result["output"] as String).contains("report.txt"))
                text()
            }
        }
        assertEquals(1, flow.client.submissions)
        assertEquals(RemoteCommandConfirmationState.AUTO_EXECUTED, flow.card?.state)
        assertTrue(RemoteCommandConfirmationCard.decode(flow.card?.encode())?.automatic == true)
        flow.client.emit(RemoteNodeFrameKind.ARTIFACT, mapOf("files" to listOf(mapOf("path" to "report.txt"))))
        assertEquals(text().text, (flow.outcome as AuditedNodeChatTurn.Outcome.Text).text)
    }

    @Test
    fun malformedAndShellLikeArgumentsCannotSubmitInEitherMode() {
        val invalidArguments = listOf(
            """{"command":"pwd","explanation":"目录"}""",
            """{"command":[],"explanation":"目录"}""",
            """{"command":["ls","|","pwd"],"explanation":"目录"}""",
            """{"command":["pwd"],"workspace":"../outside","explanation":"目录"}""",
        )
        for (automatic in listOf(false, true)) for (arguments in invalidArguments) {
            val flow = Flow(automatic)
            val outcome = flow.start { exchanges, _ ->
                if (exchanges.isEmpty()) reply(call(1).copy(arguments = arguments)) else {
                    val answer = exchanges.single().answers.single()
                    assertEquals("{}", answer.arguments)
                    assertEquals("invalid_arguments", json.parseObject(answer.result)["status"])
                    text()
                }
            }
            assertTrue(outcome is AuditedNodeChatTurn.Outcome.Text)
            assertNull(flow.card)
            assertEquals(0, flow.client.submissions)
        }
    }

    @Test
    fun multipleToolCallsOnlyExecuteFirstAndHaveMatchingWireResults() {
        val flow = Flow(automatic = true)
        flow.start { exchanges, _ ->
            if (exchanges.isEmpty()) {
                CloudSlowBrainProtocol.parseAuditedChatCompletion(StrictJsonCodec.encode(mapOf("choices" to listOf(mapOf(
                    "message" to mapOf("role" to "assistant", "content" to null, "tool_calls" to (1..2).map {
                        val call = call(it)
                        mapOf("id" to call.id, "type" to "function", "function" to mapOf("name" to call.name, "arguments" to call.arguments))
                    }), "finish_reason" to "tool_calls",
                )))))
            } else {
                val body = json.parseObject(AuditedNodeChatTool.request(base, exchanges, true, listOf(secret)))
                val messages = (body["messages"] as List<*>).map { it as Map<*, *> }.takeLast(3)
                val calls = (messages.first()["tool_calls"] as List<*>).map { (it as Map<*, *>)["id"] }
                assertEquals(listOf("call_1", "call_2"), calls)
                assertEquals(calls, messages.drop(1).map { it["tool_call_id"] })
                assertEquals("not_executed_single_call_limit", json.parseObject(messages.last()["content"] as String)["status"])
                text()
            }
        }
        flow.artifact()
        assertEquals(1, flow.client.submissions)
    }

    @Test
    fun successiveStepsEachRequireTheirOwnConfirmationAndStopAtThree() {
        val flow = Flow()
        val offered = mutableListOf<Boolean>()
        flow.start { exchanges, offer ->
            offered += offer
            if (offer) reply(call(exchanges.size + 1)) else text()
        }
        repeat(3) { step ->
            assertEquals(step, flow.client.submissions)
            assertEquals(RemoteCommandConfirmationState.PENDING, flow.card?.state)
            flow.confirm()
            flow.artifact()
        }
        assertEquals(listOf(true, true, true, false), offered)
        assertEquals(3, flow.client.submissions)
        assertTrue(flow.outcome is AuditedNodeChatTurn.Outcome.Text)
    }

    @Test
    fun stoppingAutomaticTurnDuringResultContinuationBlocksLaterSubmission() {
        val flow = Flow(automatic = true)
        flow.start { exchanges, _ ->
            if (exchanges.isNotEmpty()) flow.invalidate()
            reply(call(exchanges.size + 1))
        }
        flow.artifact()
        assertEquals(1, flow.client.submissions)
        flow.assertCleanNextRequest()
    }

    @Test
    fun cancelledExpiredAndSupersededPreviewsLeaveNoToolHistory() {
        for (expiry in listOf(false, true)) {
            val flow = Flow()
            flow.start { _, _ -> reply(call(1)) }
            if (expiry) flow.expire() else flow.cancel()
            assertEquals(if (expiry) RemoteCommandConfirmationState.EXPIRED else RemoteCommandConfirmationState.CANCELLED, flow.card?.state)
            assertFalse(flow.confirm())
            assertEquals(0, flow.client.submissions)
            flow.assertCleanNextRequest()
        }
        val replaced = Flow()
        replaced.start { _, _ -> reply(call(1)) }
        replaced.invalidate()
        replaced.cancel()
        assertFalse(replaced.confirm())
        replaced.assertCleanNextRequest()
    }

    @Test
    fun rejectedAutomaticSubmissionForcesSummaryWithoutRetryAndManualCanRetry() {
        val auto = Flow(automatic = true)
        auto.client.online = false
        auto.start { exchanges, offer ->
            if (exchanges.isEmpty()) reply(call(1)) else {
                assertFalse(offer)
                assertEquals("submission_failed", json.parseObject(exchanges.single().answers.single().result)["status"])
                text()
            }
        }
        assertEquals(RemoteCommandConfirmationState.FAILED, auto.card?.state)
        assertEquals(1, auto.client.submissions)
        val manual = Flow()
        manual.client.online = false
        manual.start { exchanges, _ -> if (exchanges.isEmpty()) reply(call(1)) else text() }
        assertTrue(manual.confirm())
        assertEquals(RemoteCommandConfirmationState.FAILED, manual.card?.state)
        manual.client.online = true
        assertTrue(manual.confirm())
        manual.artifact()
        assertTrue(manual.outcome is AuditedNodeChatTurn.Outcome.Text)
    }

    private fun call(step: Int) = AuditedNodeChatTool.Call("call_$step", AuditedNodeChatTool.NAME,
        """{"command":["pwd"],"explanation":"查看当前目录"}""")
    private fun reply(call: AuditedNodeChatTool.Call) = AuditedNodeChatTool.Completion("", TokenUsage(0, 0), listOf(call))
    private fun text() = AuditedNodeChatTool.Completion("查询完成。", TokenUsage(0, 0))

    private inner class Flow(private val automatic: Boolean = false) {
        var card: RemoteCommandConfirmationCard? = null
        var outcome: AuditedNodeChatTurn.Outcome? = null
        val client = FakeNode()
        private val backend = RemoteProjectExecutionBackend(requireNotNull(connection.validatedTarget()), client)
        private val generation = Any()
        private var now = 0L
        private var current = true
        private lateinit var draft: RemoteAuditedCommandDrafts.Draft
        private lateinit var pending: AuditedNodeChatTurn.Pending
        private val drafts = RemoteAuditedCommandDrafts({ now }) { _, _, state ->
            card = state
            if (state.state == RemoteCommandConfirmationState.CANCELLED || state.state == RemoteCommandConfirmationState.EXPIRED) invalidate()
        }
        private val turn = AuditedNodeChatTurn(listOf(secret), { current }) { proposal ->
            pending = proposal
            if (automatic) {
                card = RemoteCommandConfirmationCard(proposal.plan, "01234567", RemoteCommandConfirmationState.AUTO_SUBMITTING, true)
                if (!submit { update(RemoteCommandConfirmationState.AUTO_EXECUTED) }) {
                    update(RemoteCommandConfirmationState.FAILED)
                    resume(AuditedNodeChatTool.Result("submission_failed"), true)
                }
                true
            } else {
                draft = drafts.begin("chat", connection, generation)
                drafts.publish("chat", draft, proposal.plan) { card = it; true }
            }
        }
        fun start(model: (List<AuditedNodeChatTool.Exchange>, Boolean) -> AuditedNodeChatTool.Completion) = turn.run(model)
        fun invalidate() { current = false }
        fun expire() { now = RemoteAuditedCommandDrafts.CONFIRMATION_TTL_MS; drafts.expireIfDue("chat", draft.messageId) }
        fun cancel() = drafts.cancel("chat", draft.messageId)
        fun artifact() = client.emit(RemoteNodeFrameKind.ARTIFACT, emptyMap())
        fun confirm(): Boolean {
            val submission = drafts.confirm("chat", requireNotNull(card).confirmCode, connection, generation) ?: return false
            if (!submit { drafts.finish(submission, true) }) drafts.finish(submission, false)
            return true
        }
        fun assertCleanNextRequest() {
            val request = AuditedNodeChatTool.request(base, emptyList(), false, listOf(secret))
            assertFalse("tool_calls" in request || "tool_call_id" in request)
        }
        private fun update(state: RemoteCommandConfirmationState) { card = card?.copy(state = state) }
        private fun submit(accepted: () -> Unit): Boolean = backend.startTrackedCommand(
            pending.plan.command, pending.plan.workspace, null, canStart = { current }, bearerToken = secret,
            onAccepted = { accepted() }, onToolResult = { resume(it, false) }, onTrackedEvent = {},
        )
        private fun resume(result: AuditedNodeChatTool.Result, forceFinal: Boolean) {
            try {
                outcome = pending.resume(result, forceFinal)
            } catch (_: InterruptedException) {
                // The runtime discards results for invalidated turns.
            }
        }
    }

    private class FakeNode : RemoteMarsNodeTaskClient {
        var submissions = 0
        var online = true
        private lateinit var stream: (RemoteNodeEventFrame) -> Unit
        override fun submitTask(command: List<String>, workspace: String?, askUser: String?): String {
            submissions++
            check(online)
            return "task"
        }
        override fun getTaskStatus(taskId: String): RemoteNodeTaskStatus? = null
        override fun streamEvents(taskId: String, lastSeq: Long, onFrame: (RemoteNodeEventFrame) -> Unit) { stream = onFrame }
        override fun answer(taskId: String, answer: String) = false
        override fun approve(taskId: String, approved: Boolean) = false
        override fun cancel(taskId: String) = true
        fun emit(kind: RemoteNodeFrameKind, payload: Map<String, Any?>) {
            stream(RemoteNodeEventFrame(kind, "task", 1, 0, StrictJsonCodec.encode(payload), ""))
        }
    }
}
