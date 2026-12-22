package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.BackgroundReasoningMode
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.cloud.EndpointCapabilityCache
import org.mobileagent.v2.app.cloud.endpointCapabilityKey
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.Clock
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URL
import java.nio.file.Path
import java.security.Principal
import java.security.cert.Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

class WorkstationLlmClientTest {

    @Test
    fun `DeepSeek relay enables native tools only for the exact host and HTTPS remains required`() {
        assertTrue(supportsWorkstationNativeToolsHost("api.example.com"))
        assertTrue(supportsWorkstationNativeToolsHost("api.example.com."))
        assertFalse(supportsWorkstationNativeToolsHost("api.example.com.attacker.test"))
        assertFalse(supportsWorkstationNativeToolsHost("example.com"))

        assertEquals(
            "https://api.example.com/v1/chat/completions",
            org.mobileagent.v2.app.CloudSlowBrainProtocol.chatCompletionsEndpoint("https://api.example.com/v1").toString(),
        )
        assertThrows(IllegalArgumentException::class.java) {
            org.mobileagent.v2.app.CloudSlowBrainProtocol.chatCompletionsEndpoint("http://api.example.com/v1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            org.mobileagent.v2.app.CloudSlowBrainProtocol.chatCompletionsEndpoint("https:///v1")
        }
        assertThrows(IllegalArgumentException::class.java) {
            org.mobileagent.v2.app.CloudSlowBrainProtocol.chatCompletionsEndpoint("https://user@api.example.com/v1")
        }
    }

    @Test
    fun systemPromptEnforcesReadFileAndApplyPatchOverShellRedirection() {
        val prompt = CloudWorkstationLlmClient.SYSTEM_PROMPT

        assertTrue(prompt.contains("read_file"), "SYSTEM_PROMPT must mention read_file")
        assertTrue(prompt.contains("apply_patch"), "SYSTEM_PROMPT must mention apply_patch")
        assertTrue(prompt.contains("mars_diag/recent_diag.jsonl"))
        assertTrue(prompt.contains("scripts/s24-autofix-pr.sh"))
        assertTrue(CloudWorkstationLlmClient.PLAN_SYSTEM_PROMPT.contains("mars_diag/recent_diag.jsonl"))
        assertTrue(CloudWorkstationLlmClient.PLAN_SYSTEM_PROMPT.contains("scripts/s24-autofix-pr.sh"))
        assertTrue(
            prompt.contains("local snapshots") && prompt.contains("Diff"),
            "SYSTEM_PROMPT must explain snapshot & Diff review routing",
        )
        assertTrue(
            prompt.contains("NEVER use run_command") &&
                prompt.contains("echo >") &&
                prompt.contains("printf >") &&
                prompt.contains("cat >") &&
                prompt.contains("sed -i"),
            "SYSTEM_PROMPT must explicitly forbid shell redirection writes via run_command",
        )
        assertTrue(
            prompt.contains("Use run_command ONLY"),
            "SYSTEM_PROMPT must restrict run_command to build/test/read-only inspection",
        )
    }

    @Test
    fun parsesApplyPatchToolResponseWithoutAndroidJsonDependency() {
        val raw = """
            {
              "choices": [
                {
                  "finish_reason": "stop",
                  "message": {
                    "content": "{\"type\":\"tool\",\"tool\":\"apply_patch\",\"args\":{\"path\":\"src/Demo.kt\",\"old_text\":\"a\",\"new_text\":\"b\"},\"thought\":\"使用 apply_patch 修改\"}"
                  }
                }
              ],
              "usage": {
                "prompt_tokens": 120,
                "completion_tokens": 35,
                "total_tokens": 155
              }
            }
        """.trimIndent()

        val reply = CloudWorkstationLlmClient.parseCompletionResponseJson(raw)
        val invocation = reply.action as WorkstationLlmAction.ToolInvocation
        assertEquals("apply_patch", invocation.call.toolName)
        assertEquals("src/Demo.kt", invocation.call.arguments["path"])
        assertEquals("a", invocation.call.arguments["old_text"])
        assertEquals("b", invocation.call.arguments["new_text"])
        assertEquals(155L, reply.usage.totalTokens)
    }

    @Test
    fun consecutiveDispatchesAcrossLongClockAdvancesAlwaysUseFreshDeadlines(@TempDir dir: Path) {
        var nowNanos = TimeUnit.SECONDS.toNanos(1_000L)
        val clock = object : Clock {
            override fun monotonicNanos(): Long = nowNanos
        }
        val okJson = """
            {
              "choices":[{"finish_reason":"stop","message":{"content":"{\"type\":\"final\",\"summary\":\"完成\"}"}}],
              "usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}
            }
        """.trimIndent()
        JdbcSqliteStore.open(dir.resolve("ws-deadline.sqlite").toString()).use { store ->
            val settings = EncryptedConfigStore.CloudSettings(
                baseUrl = "https://provider.test/v1",
                model = "gpt-4o-mini",
                apiKey = "test-key",
            )
            val guard = BudgetAndUsageGuard(store, 10_000, 20, 10_000, 50, clock)
            val client = CloudWorkstationLlmClient(
                sessionProvider = { CloudWorkstationSessionContext(settings, guard, clock) },
                connectionFactory = { url -> FakeWsHttpsConnection(url, okJson) },
            )

            val first = client.complete(
                taskId = "ws-run-1",
                messages = listOf(WorkstationLlmMessage("user", "task 1")),
                deadlineNanos = clock.monotonicNanos() + TimeUnit.SECONDS.toNanos(90),
            )
            assertEquals("完成", (first.action as WorkstationLlmAction.FinalAnswer).summary)

            // Advance monotonic clock well past the first 90s deadline (e.g. 300s later), then dispatch again.
            nowNanos += TimeUnit.SECONDS.toNanos(300L)
            val second = client.complete(
                taskId = "ws-run-2",
                messages = listOf(WorkstationLlmMessage("user", "task 2")),
                deadlineNanos = clock.monotonicNanos() + TimeUnit.SECONDS.toNanos(90),
            )
            assertEquals("完成", (second.action as WorkstationLlmAction.FinalAnswer).summary)

            // Genuine wall-clock expiry throws WorkstationTimeoutException with elapsed/limit details instead of budget exhaustion.
            val expiredClient = CloudWorkstationLlmClient(
                sessionProvider = { CloudWorkstationSessionContext(settings, guard, clock) },
                connectionFactory = { url ->
                    FakeWsHttpsConnection(url, okJson) {
                        nowNanos += TimeUnit.SECONDS.toNanos(91L)
                    }
                },
            )
            val timeoutErr = assertThrows(WorkstationTimeoutException::class.java) {
                expiredClient.complete(
                    taskId = "ws-run-timeout",
                    messages = listOf(WorkstationLlmMessage("user", "slow task")),
                    deadlineNanos = clock.monotonicNanos() + TimeUnit.SECONDS.toNanos(90),
                )
            }
            assertTrue(timeoutErr.detail.contains("请求超时"))
            assertTrue(timeoutErr.detail.contains("90s"))
        }
    }

    @Test
    fun refusesMalformedOuterAndInnerAtDifferentLayersAndSettlesOnlyVerifiedUsage(@TempDir dir: Path) {
        val inputs = listOf(
            "<html>private response</html>",
            completion("garbage private response"),
            completion("""{type:"final","summary":"private response"}"""),
            completion("""{"type":"final","summary":"private response"}""").replace("\"total_tokens\":15", "\"total_tokens\":16"),
            """{"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15},"choices":[]}""",
        )
        withClient(dir, inputs.map { 200 to it }) { client, guard, connections ->
            val outer = assertThrows(WorkstationProtocolException::class.java) { call(client, "outer") }
            assertEquals(WorkstationResponseError.OUTER_JSON, outer.layer)
            assertEquals(0, outer.offset)
            assertEquals(0L, guard.snapshot("outer").taskTokens)
            for ((index, expected) in listOf("invalid JSON token at 0", "expected '\"'").withIndex()) {
                val taskId = "inner-$index"
                val error = assertThrows(WorkstationActionResponseException::class.java) { call(client, taskId) }
                assertEquals(WorkstationResponseError.INNER_JSON, error.layer)
                assertEquals(expected, error.message)
                assertEquals(index, error.offset)
                assertEquals(15L, error.usage.totalTokens)
                assertEquals(15L, guard.snapshot(taskId).taskTokens)
            }
            val usage = assertThrows(WorkstationProtocolException::class.java) { call(client, "usage") }
            assertEquals(WorkstationResponseError.USAGE, usage.layer)
            assertEquals(0L, guard.snapshot("usage").taskTokens)
            val envelope = assertThrows(WorkstationActionResponseException::class.java) { call(client, "invalid-envelope") }
            assertEquals(WorkstationResponseError.OUTER_JSON, envelope.layer)
            assertFalse(WorkstationAgentOrchestrator.isRecoverableJsonOrSchemaError(envelope))
            assertEquals(15L, guard.snapshot("invalid-envelope").taskTokens)
            assertEquals(5, connections.size)
        }
    }

    @Test
    fun refusesAmbiguousAndPartialCandidatesBeforeAnyToolDispatch(@TempDir dir: Path) {
        val valid = """{"type":"tool","tool":"read_file","args":{"path":"data.txt"}}"""
        val second = """{"type":"final","summary":"done"}"""
        val malformed = listOf(
            "$valid $second",
            """{"type":"tool","tool":"read_file","args":{"path":"data.txt","path":"other.txt"}}""",
            """{"type":"tool","tool":"read_file","name":"list_tree","args":{"path":"data.txt"}}""",
            """{"type":"tool_batch","calls":[{"tool":"read_file","args":{"path":"data.txt"}},{"args":{}}]}""",
            """```json
                |$valid
                |```
                |$second""".trimMargin(),
            "Prose $valid " + """{"type":"tool","tool":"read_file","args":""",
        )
        for (input in malformed) {
            val rejected = assertThrows(WorkstationActionResponseException::class.java) {
                CloudWorkstationLlmClient.parseCompletionResponseJson(completion(input))
            }
            assertEquals(15L, rejected.usage.totalTokens)
        }
        val fenced = "```json\n$second\n```"
        assertEquals(WorkstationLlmAction.FinalAnswer("done"), CloudWorkstationLlmClient.parseCompletionResponseJson(completion(fenced)).action)

        val outerError = "<html>private response</html>"
        withClient(dir, listOf(200 to completion(malformed.first()), 200 to completion("garbage"), 200 to outerError)) { client, guard, connections ->
            val orchestrator = orchestrator(dir, client)
            orchestrator.startTask("read the file")
            val failed = orchestrator.state() as AgentRunState.Failed
            assertEquals(30L, failed.totalTokensUsed)
            assertEquals(30L, guard.snapshot("workstation-${failed.runId}").taskTokens)
            assertEquals(3, connections.size)
            assertFalse(orchestrator.chatItems().any { it is WorkstationChatItem.ReadOnlyGroupCard })
        }
    }

    @Test
    fun normalizesMultipleHomogeneousToolActionsIntoBoundedBatch() {
        val raw = """
            Inspect the workspace.
            {"type":"tool","tool":"read_file","args":{"path":"a.txt"},"thought":"collect context"}
            {"name":"list_tree","args":{}}
            {"type":"tool_batch","calls":[{"tool":"read_file","args":{"path":"b.txt"}},{"tool":"list_tree","args":{"depth":"2"}}]}
        """.trimIndent()
        val action = CloudWorkstationLlmClient.parseCompletionResponseJson(completion(raw)).action
        val batch = action as WorkstationLlmAction.ToolBatchInvocation
        assertEquals(listOf("read_file", "list_tree", "read_file", "list_tree"), batch.calls.map { it.toolName })
        assertEquals(listOf("a.txt", null, "b.txt", null), batch.calls.map { it.arguments["path"] })
        assertEquals("collect context", batch.thought)

        val fenced = """
            ```json
            {"type":"tool","tool":"read_file","args":{"path":"a.txt"}}
            {"type":"tool","tool":"read_file","args":{"path":"b.txt"}}
            ```
        """.trimIndent()
        val fencedBatch = CloudWorkstationLlmClient.parseCompletionResponseJson(completion(fenced)).action as WorkstationLlmAction.ToolBatchInvocation
        assertEquals(listOf("a.txt", "b.txt"), fencedBatch.calls.map { it.arguments["path"] })

        val sixCalls = (1..6).joinToString("\n") { index ->
            """{"type":"tool","tool":"read_file","args":{"path":"$index.txt"}}"""
        }
        val six = CloudWorkstationLlmClient.parseCompletionResponseJson(completion(sixCalls)).action
        assertEquals(6, (six as WorkstationLlmAction.ToolBatchInvocation).calls.size)

        val sevenCalls = (1..7).joinToString("\n") { index ->
            """{"type":"tool","tool":"read_file","args":{"path":"$index.txt"}}"""
        }
        val overLimit = assertThrows(WorkstationActionResponseException::class.java) {
            CloudWorkstationLlmClient.parseCompletionResponseJson(completion(sevenCalls))
        }
        assertEquals(WorkstationResponseError.ACTION_SCHEMA, overLimit.layer)

        val invalidMember = assertThrows(WorkstationActionResponseException::class.java) {
            CloudWorkstationLlmClient.parseCompletionResponseJson(completion(
                """{"type":"tool","tool":"read_file","args":{}} {"type":"tool","args":{}}""",
            ))
        }
        assertEquals(WorkstationResponseError.ACTION_SCHEMA, invalidMember.layer)
    }

    @Test
    fun retriesLengthOnceWithinRoundLimitAndNeverDispatchesTruncatedActions(@TempDir dir: Path) {
        val truncated = completion("""{"type":"tool","tool":"list_tree","args":{}}""", "length")
        val final = completion("""{"type":"final","summary":"done"}""")
        val cases = listOf(listOf(truncated, final) to 2, listOf(truncated, truncated) to 3, listOf(truncated) to 1)
        cases.forEachIndexed { index, (replies, maxRounds) ->
            val caseDir = dir.resolve("case-$index").also { java.nio.file.Files.createDirectory(it) }
            withClient(caseDir, replies.map { 200 to it }) { client, guard, connections ->
                val orchestrator = orchestrator(caseDir, client, maxRounds)
                orchestrator.startTask("inspect")
                val (runId, tokens) = when (val state = orchestrator.state()) {
                    is AgentRunState.Completed -> {
                        assertEquals(0, index)
                        assertEquals(2, state.roundsUsed)
                        state.runId to state.totalTokensUsed
                    }
                    is AgentRunState.Failed -> {
                        assertTrue(index > 0)
                        assertTrue(state.reason.contains("finish_reason=length"))
                        state.runId to state.totalTokensUsed
                    }
                    else -> error("Unexpected state ${state.javaClass.simpleName}")
                }
                assertEquals(replies.size, connections.size)
                assertEquals(15L * replies.size, tokens)
                assertEquals(tokens, guard.snapshot("workstation-$runId").taskTokens)
                if (replies.size == 2) assertTrue(connections[1].requestBody().contains("previous response was truncated"))
                assertFalse(orchestrator.chatItems().any { it is WorkstationChatItem.ReadOnlyGroupCard })
            }
        }
    }

    @Test
    fun retriesPlanAndContinuesExecutionWithoutReplayingEarlierTools(@TempDir dir: Path) {
        val truncated = completion("""{"type":"tool","tool":"list_tree","args":{}}""", "length")
        val plan = completion("""{"type":"plan","title":"Plan","todos":["Inspect files"]}""")
        val tool = completion("""{"type":"tool","tool":"list_tree","args":{}}""")
        val final = completion("""{"type":"final","summary":"done"}""")
        withClient(dir, listOf(truncated, plan, tool, truncated, final).map { 200 to it }) { client, guard, connections ->
            val orchestrator = orchestrator(dir, client)
            assertTrue(orchestrator.startProjectTask("inspect"))
            val approval = orchestrator.state() as AgentRunState.AwaitingPlanApproval
            assertEquals(30L, approval.totalTokensUsed)
            assertEquals(30L, guard.snapshot("workstation-plan-${approval.runId}").taskTokens)
            assertFalse(orchestrator.chatItems().any { it is WorkstationChatItem.ReadOnlyGroupCard })
            assertTrue(orchestrator.approvePlan(approval.runId))
            val completed = orchestrator.state() as AgentRunState.Completed
            assertEquals(75L, completed.totalTokensUsed)
            assertEquals(45L, guard.snapshot("workstation-${approval.runId}").taskTokens)
            assertEquals(5, connections.size)
            val reads = orchestrator.chatItems().filterIsInstance<WorkstationChatItem.ReadOnlyGroupCard>().flatMap { it.entries }
            assertEquals(listOf("list_tree"), reads.map { it.toolName })
        }
    }

    @Test
    fun retriesWithoutResponseFormatOnlyOnExplicitRejectionAndLogsNoRawContent(@TempDir dir: Path) {
        val rejected = """{"error":{"param":"response_format","code":"unsupported_parameter","message":"PRIVATE_ERROR"}}"""
        val ok = completion("""{"type":"final","summary":"PRIVATE_REPLY"}""")
        val refused = """{"error":{"param":"messages","code":"invalid_value","message":"PRIVATE_ERROR"}}"""
        val before = MarsDiagLog.recentEntries().lastOrNull()
        withClient(dir, listOf(422 to rejected, 200 to ok, 200 to ok), supportsFormat = true) { client, guard, connections ->
            assertEquals(WorkstationLlmAction.FinalAnswer("PRIVATE_REPLY"), call(client, "fallback").action)
            assertEquals(15L, guard.snapshot("fallback").taskTokens)
            assertEquals(1L, guard.snapshot("fallback").taskSteps)
            assertTrue(connections[0].requestBody().contains("\"response_format\":{\"type\":\"json_object\"}"))
            assertFalse(connections[1].requestBody().contains("response_format"))
            call(client, "cached")
            assertFalse(connections[2].requestBody().contains("response_format"))
        }
        withClient(dir, listOf(400 to refused), supportsFormat = true) { client, guard, connections ->
            val failure = assertThrows(WorkstationProtocolException::class.java) { call(client, "http-error") }
            assertEquals(WorkstationResponseError.HTTP, failure.layer)
            assertEquals(1, connections.size)
            assertTrue(connections.single().requestBody().contains("response_format"))
            assertEquals(0L, guard.snapshot("http-error").taskTokens)
        }
        withClient(dir, listOf(400 to "The response_format parameter is not supported", 200 to ok), supportsFormat = true) { client, guard, connections ->
            call(client, "text-rejection")
            assertEquals(2, connections.size)
            assertEquals(15L, guard.snapshot("text-rejection").taskTokens)
        }
        withClient(dir, listOf(200 to completion("PRIVATE_INVALID", finishReason = "length"))) { client, _, _ ->
            val failure = assertThrows(WorkstationActionResponseException::class.java) { call(client, "truncated") }
            assertEquals(WorkstationResponseError.LENGTH, failure.layer)
        }
        val diagnostics = MarsDiagLog.recentEntries().let { entries ->
            entries.drop(entries.indexOfLast { it === before } + 1)
        }
        val protocol = diagnostics.filter { it.tag == "CloudProtocol" && it.event == "PROTOCOL_ERROR" }
        assertTrue(protocol.any { "channel=workstation layer=HTTP attempt=1" in it.message &&
            "issue=RESPONSE_FORMAT_UNSUPPORTED httpStatus=422" in it.message && "field=response_format" in it.message })
        assertTrue(protocol.any { "issue=HTTP_ERROR httpStatus=400" in it.message })
        assertTrue(protocol.any { "issue=TRUNCATED httpStatus=200" in it.message &&
            "finishReason=length" in it.message && "usageTokens=15" in it.message })
        assertFalse(diagnostics.any { it.tag == "PaymentContinuation" || it.event == "WORKSTATION_LLM" })
        assertFalse(diagnostics.any { "PRIVATE_" in it.message || "test-key" in it.message })
    }

    private fun completion(content: String, finishReason: String = "stop"): String =
        """{"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15},"choices":[{"finish_reason":"$finishReason","message":{"content":${CloudWorkstationLlmClient.quoteJson(content)}}}]}"""

    @Test
    fun streamingToolResponseSurfacesReasoningAndTextAndResolvesAutoToMedium(@TempDir dir: Path) {
        EndpointCapabilityCache.clearForTesting()
        val finalAction = """{"type":"final","summary":"完成","verification":"ok"}"""
        val content = CloudWorkstationLlmClient.quoteJson(finalAction)
        val sse = """
            data: {"choices":[{"delta":{"reasoning_content":"先检查工作区。"}}],"usage":null}

            data: {"choices":[{"delta":{"content":$content},"finish_reason":"stop"}],"usage":null}

            data: {"choices":[],"usage":{"prompt_tokens":30,"completion_tokens":15,"total_tokens":45}}

            data: [DONE]
        """.trimIndent()
        withClient(dir, listOf(200 to sse), settings = streamingSettings()) { client, guard, connections ->
            val reasoning = mutableListOf<String>()
            val text = mutableListOf<String>()
            var effort: ReasoningEffort? = null
            val reply = client.completeAttemptStreaming(
                taskId = "streamed-task",
                messages = listOf(WorkstationLlmMessage("user", "PRIVATE_PROMPT")),
                deadlineNanos = 0L,
                cancelHandle = java.util.concurrent.atomic.AtomicReference(null),
                attempt = 1,
                reasoningMode = BackgroundReasoningMode.STANDARD,
                onEffortResolved = { effort = it },
                onReasoningDelta = reasoning::add,
                onTextDelta = text::add,
                isCancelled = { false },
            )

            assertEquals(WorkstationLlmAction.FinalAnswer("完成", "ok"), reply.action)
            assertEquals(ReasoningEffort.MEDIUM, effort)
            assertEquals(listOf("先检查工作区。"), reasoning)
            assertEquals(listOf(finalAction), text)
            assertEquals(45L, guard.snapshot("streamed-task").taskTokens)
            val body = connections.single().requestBody()
            assertTrue("\"stream\":true" in body)
            assertTrue("\"stream_options\":{\"include_usage\":true}" in body)
            assertTrue("\"reasoning_effort\":\"medium\"" in body)
        }
    }

    @Test
    fun streamingFallsBackToCompleteJsonAndStillReportsNonStreamMetrics(@TempDir dir: Path) {
        EndpointCapabilityCache.clearForTesting()
        val body = completion("""{"type":"final","summary":"回退完成"}""")
        withClient(dir, listOf(200 to body), settings = streamingSettings()) { client, _, connections ->
            val reasoning = mutableListOf<String>()
            val before = MarsDiagLog.recentEntries().lastOrNull()
            val reply = client.completeAttemptStreaming(
                "fallback-task",
                listOf(WorkstationLlmMessage("user", "PRIVATE_PROMPT")),
                0L,
                java.util.concurrent.atomic.AtomicReference(null),
                1,
                reasoningMode = BackgroundReasoningMode.STANDARD,
                onReasoningDelta = reasoning::add,
            )
            assertEquals(WorkstationLlmAction.FinalAnswer("回退完成"), reply.action)
            assertTrue(reasoning.isEmpty())
            assertTrue("\"stream\":true" in connections.single().requestBody())
            val metrics = MarsDiagLog.recentEntries().drop(MarsDiagLog.recentEntries().indexOfLast { it === before } + 1)
                .filter { it.event == "LLM_STREAM_METRICS" }
            assertTrue(metrics.any {
                "channel=workstation" in it.message && "streamed=false" in it.message &&
                    "fallback_non_stream=true" in it.message && "effective_effort=medium" in it.message
            })
        }
    }

    @Test
    fun reasoningEffortRejectionRetriesWithoutFieldAndCachesCapability(@TempDir dir: Path) {
        EndpointCapabilityCache.clearForTesting()
        val rejected = """{"error":{"code":"unknown_parameter","message":"Unsupported parameter: reasoning_effort"}}"""
        val ok = completion("""{"type":"final","summary":"兼容完成"}""")
        withClient(dir, listOf(400 to rejected, 200 to ok, 200 to ok), settings = streamingSettings()) { client, _, connections ->
            val reply = client.completeAttemptStreaming(
                "reasoning-cache",
                listOf(WorkstationLlmMessage("user", "PRIVATE_PROMPT")),
                0L,
                java.util.concurrent.atomic.AtomicReference(null),
                1,
                reasoningMode = BackgroundReasoningMode.STANDARD,
            )
            assertEquals(WorkstationLlmAction.FinalAnswer("兼容完成"), reply.action)
            assertTrue("\"reasoning_effort\":\"medium\"" in connections[0].requestBody())
            assertFalse("reasoning_effort" in connections[1].requestBody())
            client.completeAttemptStreaming(
                "reasoning-cache-next",
                listOf(WorkstationLlmMessage("user", "PRIVATE_PROMPT")),
                0L,
                java.util.concurrent.atomic.AtomicReference(null),
                1,
                reasoningMode = BackgroundReasoningMode.STANDARD,
            )
            assertFalse("reasoning_effort" in connections[2].requestBody())
            assertFalse(
                EndpointCapabilityCache.get(
                    endpointCapabilityKey(URL("https://provider.test/v1/chat/completions"), "gpt-4o-mini"),
                ).supportsReasoningEffort,
            )
        }
        EndpointCapabilityCache.clearForTesting()
    }

    private fun streamingSettings() = EncryptedConfigStore.CloudSettings(
        baseUrl = "https://provider.test/v1",
        model = "gpt-4o-mini",
        apiKey = "test-key",
        reasoningEffort = ReasoningEffort.AUTO,
    )

    private fun call(client: WorkstationLlmClient, taskId: String) =
        client.complete(taskId, listOf(WorkstationLlmMessage("user", "PRIVATE_PROMPT")), 0L)

    private fun orchestrator(dir: Path, client: WorkstationLlmClient, maxRounds: Int = 5) =
        WorkstationAgentOrchestrator(
            workspaceRoot = dir.toFile(),
            policyGate = WorkstationPolicyGate(dir.toFile()),
            snapshotManager = WorkstationSnapshotManager(dir.resolve("files").toFile()),
            llmClientProvider = { client },
            gatewayProvider = { error("Unexpected tool dispatch") },
            shellEnvProvider = { "/bin/sh" to emptyMap() },
            ioExecutor = java.util.concurrent.Executor { it.run() },
            emergencyStopBus = EmergencyStopBus(),
            maxRounds = maxRounds,
        )

    private fun withClient(
        dir: Path,
        replies: List<Pair<Int, String>>,
        supportsFormat: Boolean = false,
        settings: EncryptedConfigStore.CloudSettings = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://provider.test/v1", model = "gpt-4o-mini", apiKey = "test-key",
        ),
        block: (CloudWorkstationLlmClient, BudgetAndUsageGuard, List<FakeWsHttpsConnection>) -> Unit,
    ) {
        JdbcSqliteStore.open(dir.resolve("protocol.sqlite").toString()).use { store ->
            val clock = object : Clock {
                override fun monotonicNanos() = System.nanoTime()
            }
            val guard = BudgetAndUsageGuard(store, 10_000, 20, 10_000, 50, clock)
            val connections = mutableListOf<FakeWsHttpsConnection>()
            val client = CloudWorkstationLlmClient(
                sessionProvider = { CloudWorkstationSessionContext(settings, guard, clock) },
                connectionFactory = { url ->
                    val (status, body) = replies[connections.size]
                    val sse = body.trimStart().startsWith("data:")
                    FakeWsHttpsConnection(
                        url,
                        body,
                        status,
                        mime = if (sse) "text/event-stream; charset=utf-8" else "application/json",
                    ).also(connections::add)
                },
                supportsJsonResponseFormat = { _, _ -> supportsFormat },
            )
            block(client, guard, connections)
        }
    }

    private class FakeWsHttpsConnection(
        url: URL,
        private val body: String,
        private val status: Int = 200,
        private val mime: String = "application/json",
        private val onConnect: () -> Unit = {},
    ) : HttpsURLConnection(url) {
        private val out = ByteArrayOutputStream()
        override fun connect() = onConnect()
        override fun disconnect() = Unit
        override fun usingProxy() = false
        override fun setFixedLengthStreamingMode(contentLength: Int) = Unit
        override fun setRequestProperty(key: String, value: String) = Unit
        override fun getOutputStream() = out
        override fun getInputStream() = ByteArrayInputStream(body.toByteArray())
        override fun getErrorStream() = if (status >= 400) ByteArrayInputStream(body.toByteArray()) else null
        override fun getResponseCode() = status
        override fun getContentType() = mime
        fun requestBody() = out.toString(Charsets.UTF_8.name())
        override fun getCipherSuite() = "TLS_FAKE"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = throw SSLPeerUnverifiedException("fake")
        override fun getPeerPrincipal(): Principal = Principal { "fake" }
        override fun getLocalPrincipal(): Principal = Principal { "fake" }
    }
}
