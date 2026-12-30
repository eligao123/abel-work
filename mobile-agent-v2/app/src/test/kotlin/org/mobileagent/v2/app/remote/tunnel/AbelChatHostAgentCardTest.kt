package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.cognitive.V36ModuleChatTools
import org.mobileagent.v2.app.memory.SpaceChecklistStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File

class AbelChatHostAgentCardTest {

    private fun sampleProposal(
        backend: AbelHostAgentBackend = AbelHostAgentBackend.CODEX,
        prompt: String = "修复登录单测并整理改动",
    ) = AbelHostAgentProposal(
        proposalId = "proposal-test-1",
        hostNodeId = "host-node-1",
        backend = backend,
        prompt = prompt,
        workspaceDir = "/home/user/repo",
        timeoutSecs = 240L,
        tokenBudgetLimit = 60_000L,
        createdAtMs = 10_000L,
    )

    private fun sampleSnapshot(
        state: AbelHostAgentRunState,
        errorMessage: String? = null,
        files: List<AbelHostAgentChangedFile> = listOf(AbelHostAgentChangedFile("src/Main.kt", "M")),
        events: List<AbelHostAgentEventSummary> = listOf(
            AbelHostAgentEventSummary(kind = "tool_use", summary = "读取 src/Main.kt", toolName = "Read"),
        ),
    ) = AbelHostAgentRunSnapshot(
        runId = "run-01",
        backend = "codex",
        sessionId = "sess-01",
        workspaceBaseRev = "abc1234",
        worktreePath = "/tmp/wt/run-01",
        branchName = "agent/run-01",
        state = state,
        events = events,
        readback = AbelHostAgentReadBack(
            statusPorcelain = "M src/Main.kt",
            changedFiles = files,
            evidenceSha256 = "0".repeat(64),
        ),
        usage = AbelHostAgentUsage(inputTokens = 100, outputTokens = 50, cacheReadTokens = 20, reasoningTokens = 10),
        errorCode = null,
        errorMessage = errorMessage,
        startedMs = 10_000L,
        finishedMs = if (state.isTerminal) 12_000L else null,
    )

    @Test
    fun stateTransitionsCoverProposalRunningTerminalAndRequestMapping() {
        val proposal = sampleProposal()
        val req = proposal.toRunRequest()
        assertEquals(AbelHostAgentBackend.CODEX, req.backend)
        assertEquals(proposal.prompt, req.prompt)
        assertEquals(proposal.workspaceDir, req.workspaceDir)
        assertEquals(proposal.timeoutSecs, req.timeoutSecs)
        assertEquals(proposal.tokenBudgetLimit, req.tokenBudgetLimit)

        val proposed = AbelChatHostAgentCardState.fromProposal(proposal)
        assertEquals(HostAgentCardStatus.PROPOSED, proposed.status)
        assertFalse(proposed.isTerminal)
        assertNull(proposed.runId)

        val starting = proposed.markStarting()
        assertEquals(HostAgentCardStatus.STARTING, starting.status)
        assertTrue(starting.busy)

        val queued = starting.applySnapshot(sampleSnapshot(AbelHostAgentRunState.QUEUED))
        assertEquals(HostAgentCardStatus.RUNNING, queued.status)
        assertFalse(queued.busy)
        assertEquals("run-01", queued.runId)

        val running = queued.applySnapshot(sampleSnapshot(AbelHostAgentRunState.RUNNING))
        assertEquals(HostAgentCardStatus.RUNNING, running.status)
        assertFalse(running.isTerminal)

        val completed = running.applySnapshot(sampleSnapshot(AbelHostAgentRunState.COMPLETED))
        assertEquals(HostAgentCardStatus.COMPLETED, completed.status)
        assertTrue(completed.isTerminal)

        for (terminalFailure in listOf(
            AbelHostAgentRunState.FAILED,
            AbelHostAgentRunState.CANCELLED,
            AbelHostAgentRunState.TIMED_OUT,
            AbelHostAgentRunState.ESTOP_KILLED,
        )) {
            val failed = running.applySnapshot(sampleSnapshot(terminalFailure, errorMessage = "stopped"))
            assertEquals(HostAgentCardStatus.FAILED, failed.status, "state=$terminalFailure")
            assertTrue(failed.isTerminal)
            assertEquals("stopped", failed.errorMessage)
        }

        val failedMsg = proposed.markFailed("   ")
        assertEquals(HostAgentCardStatus.FAILED, failedMsg.status)
        assertEquals(AbelChatHostAgentCopy.GENERIC_FAILED_HINT, failedMsg.errorMessage)
    }

    @Test
    fun summaryPromptIncludesKeyMetadataAndRespectsUtf8ByteLimit() {
        val proposal = sampleProposal(backend = AbelHostAgentBackend.CLAUDE_CODE)
        val normalPrompt = AbelChatHostAgentCopy.summaryPrompt(
            proposal,
            sampleSnapshot(AbelHostAgentRunState.COMPLETED),
        )
        assertTrue(normalPrompt.contains("Claude Code"))
        assertTrue(normalPrompt.contains("run-01"))
        assertTrue(normalPrompt.contains("agent/run-01"))
        assertTrue(normalPrompt.contains("M src/Main.kt"))
        assertTrue(normalPrompt.contains("输入 100 / 输出 50 / 缓存读取 20 / 思考 10"))
        assertTrue(normalPrompt.contains("读取 src/Main.kt"))
        assertTrue(normalPrompt.toByteArray(Charsets.UTF_8).size <= AbelChatHostAgentCopy.SUMMARY_MAX_BYTES)

        val hugeFiles = (1..25).map { AbelHostAgentChangedFile("very/long/path/module_$it/" + "汉".repeat(80), "M") }
        val hugeEvents = (1..10).map { AbelHostAgentEventSummary(kind = "tool_use", summary = "执行验证".repeat(40), toolName = "Bash") }
        val hugePrompt = AbelChatHostAgentCopy.summaryPrompt(
            proposal,
            sampleSnapshot(AbelHostAgentRunState.COMPLETED, files = hugeFiles, events = hugeEvents),
        )
        assertTrue(
            hugePrompt.toByteArray(Charsets.UTF_8).size <= AbelChatHostAgentCopy.SUMMARY_MAX_BYTES,
            "summaryPrompt exceeded UTF-8 byte cap",
        )
    }

    @Test
    fun proposeRunEmitsChatProposalCallbackWithoutExecutingHostRpc() {
        val sqlite = JdbcSqliteStore.openUrl("jdbc:sqlite::memory:")
        try {
            var listCalls = 0
            var statusCalls = 0
            var emittedSession: String? = null
            var emittedProposal: AbelHostAgentProposal? = null
            val registry = ChatToolRegistry()
            val gateway = object : V36ModuleChatTools.HostAgentChatGateway {
                override fun pairedHostId(): String = "host-node-1"
                override fun listRuns(hostNodeId: String): List<AbelHostAgentRunSnapshot> {
                    listCalls++
                    return emptyList()
                }
                override fun getStatus(hostNodeId: String, runId: String): AbelHostAgentRunSnapshot {
                    statusCalls++
                    error("unexpected status call")
                }
            }
            V36ModuleChatTools.registerAll(
                registry = registry,
                proactiveWatcherStore = ProactiveWatcherStore(sqlite) { 1000L },
                spaceChecklistStore = SpaceChecklistStore(sqlite) { 1000L },
                hostAgentGateway = gateway,
                emergencyStopBus = EmergencyStopBus(),
                elderCareProvider = { false },
                nowMsProvider = { 1000L },
                proposalIdProvider = { "proposal-chat-1" },
                onHostAgentProposed = { sid, prop ->
                    emittedSession = sid
                    emittedProposal = prop
                },
            )
            val result = registry.execute(
                ChatToolCall(
                    id = "c1",
                    name = V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN,
                    arguments = """{"backend":"claude_code","prompt":"补充单测","workspace_dir":"/repo"}""",
                ),
                setOf(V36ModuleChatTools.TOOL_HOST_AGENT_PROPOSE_RUN),
                ChatToolExecutionContext(sessionId = "sess-42", isCurrent = { true }),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", result.status)
            val body = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true).parseObject(result.body)
            assertEquals("PROPOSAL_ONLY", body["outcome"])
            assertEquals(false, body["executed"])
            assertEquals("电脑工作台", body["confirm_in"])
            assertEquals(0, listCalls)
            assertEquals(0, statusCalls)
            assertEquals("sess-42", emittedSession)
            assertEquals("proposal-chat-1", emittedProposal?.proposalId)
            assertEquals("host-node-1", emittedProposal?.hostNodeId)
            assertEquals(AbelHostAgentBackend.CLAUDE_CODE, emittedProposal?.backend)
            assertEquals("补充单测", emittedProposal?.prompt)
            assertEquals("/repo", emittedProposal?.workspaceDir)
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun unifiedDialogAndChatAgentCardObeyUiSpecContracts() {
        val baseDir = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
        ).first(File::isDirectory)
        val banned = Regex("""Color\.(?:BLACK|WHITE)|Color\.parseColor|WebView|MARS_ATMOSPHERE_GRADIENT|#(?:000000|FFFFFF)|0x(?:FF000000|FFFFFFFF)""", RegexOption.IGNORE_CASE)
        for (name in listOf("AbelChatHostAgentCardState.kt", "AbelChatHostAgentCardView.kt", "AbelWorkTunnelDialog.kt")) {
            val text = File(baseDir, name).readText(Charsets.UTF_8)
            assertFalse(banned.containsMatchIn(text), "Banned token found in $name")
        }
        val cardView = File(baseDir, "AbelChatHostAgentCardView.kt").readText(Charsets.UTF_8)
        assertTrue(cardView.contains("MarsMatteSurfacePolicy"))
        assertTrue(cardView.contains("MarsType.TABULAR_NUMS"))
        assertTrue(cardView.contains("dp(48)"))
        val dialog = File(baseDir, "AbelWorkTunnelDialog.kt").readText(Charsets.UTF_8)
        assertTrue(dialog.contains("AbelWorkHubTab"))
        assertTrue(dialog.contains("workHubCard"))
        assertTrue(dialog.contains("initialAgentState"))
        assertFalse(dialog.contains("private fun buildJobsCard()"))
        assertFalse(dialog.contains("private fun buildAgentCard()"))
    }
}
