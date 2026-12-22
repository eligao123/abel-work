package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.TokenUsage
import java.nio.file.Path

class StrategyTuningOrchestratorTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `first attempt sandbox failure feeds back into second attempt repair and waits for explicit promotion`() {
        val store = StrategyVersionStore(tempDir.resolve("strat_repair").toFile())
        val baselineScript = "if bar_count() < 60 { false } else { last_close() > ma(60) }"
        store.ensureBaselineInitialized { baselineScript }

        val repairedScript = "if bar_count() < 60 { false } else { last_close() > ma(20) && ma(20) > ma(60) }"
        val candidateDigest = "a".repeat(64)
        val seenFailures = mutableListOf<String?>()

        val fakeGateway = object : StubQuantGateway() {
            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult {
                if ("broken_syntax" in script) {
                    throw QuantGatewayException(QuantErrorCode.SANDBOX_SYNTAX_ERROR, "语法错误: unexpected token")
                }
                val digest = if (script == baselineScript) GoldenParityExpected.EXPECTED_SANDBOX_SHA256 else candidateDigest
                return sampleSandboxResult(digest)
            }
        }

        val fakeGenerator = StrategyDiffGenerator { _, _, _, prevFailure, attempt ->
            seenFailures += prevFailure
            when (attempt) {
                1 -> GeneratedCandidate(
                    candidateScript = "if broken_syntax ( last_close()",
                    summary = "首轮草案",
                    tokenUsage = TokenUsage(100, 40),
                )
                else -> GeneratedCandidate(
                    candidateScript = repairedScript,
                    summary = "修复语法并增加 MA20/MA60 双均线过滤",
                    tokenUsage = TokenUsage(120, 50),
                )
            }
        }

        val orchestrator = StrategyTuningOrchestrator(
            gateway = fakeGateway,
            versionStore = store,
            diffGenerator = fakeGenerator,
        )

        val states = mutableListOf<TuningState>()
        val finalState = orchestrator.tune(
            userGoal = "收紧回撤过滤",
            datasetId = "golden_ma60",
            symbol = "510300.SH",
            onState = { states += it },
        )

        assertTrue(finalState is TuningState.ReadyForReview, "expected ReadyForReview, got $finalState")
        val review = finalState as TuningState.ReadyForReview
        assertEquals(2, review.attempt)
        assertEquals(candidateDigest, review.candidateSandbox.paritySha256)
        assertEquals(310L, review.totalTokensUsed)
        assertTrue(review.diff.hasChanges)
        assertEquals(null, seenFailures[0])
        assertTrue(seenFailures[1].orEmpty().contains("SANDBOX_SYNTAX_ERROR"))

        // Critical red line: active.rhai MUST NOT be overwritten before explicit user confirmation.
        assertEquals(baselineScript, store.activeScript())
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.activeVersionId())

        // User explicitly confirms promotion -> now active.rhai updates atomically.
        val promoted = orchestrator.promoteApprovedCandidate(review)
        assertEquals(repairedScript, store.activeScript())
        assertEquals(promoted.versionId, store.activeVersionId())
        assertEquals(StrategyVersionStore.BASELINE_VERSION_ID, store.previousVersionId())

        // Rollback restores original baseline cleanly.
        orchestrator.rollbackTo(StrategyVersionStore.BASELINE_VERSION_ID)
        assertEquals(baselineScript, store.activeScript())
    }

    @Test
    fun `precheck violation and NaN metrics trigger automatic retries before succeeding on attempt 3`() {
        val store = StrategyVersionStore(tempDir.resolve("strat_guards").toFile())
        val baselineScript = "last_close() > ma(60)"
        store.ensureBaselineInitialized { baselineScript }

        var sandboxCallsForCandidates = 0
        val fakeGateway = object : StubQuantGateway() {
            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult {
                if (script == baselineScript) {
                    return sampleSandboxResult(GoldenParityExpected.EXPECTED_SANDBOX_SHA256)
                }
                sandboxCallsForCandidates++
                return if ("nan_trigger" in script) {
                    sampleSandboxResult("b".repeat(64)).copy(signal = Double.NaN)
                } else {
                    sampleSandboxResult("c".repeat(64))
                }
            }
        }

        val fakeGenerator = StrategyDiffGenerator { _, _, _, _, attempt ->
            when (attempt) {
                1 -> GeneratedCandidate("eval(\"1+1\")", "attempt 1 unsafe")
                2 -> GeneratedCandidate("let nan_trigger = 1; last_close() > ma(60)", "attempt 2 nan")
                else -> GeneratedCandidate("last_close() > ma(30)", "attempt 3 clean")
            }
        }

        val orchestrator = StrategyTuningOrchestrator(fakeGateway, store, fakeGenerator)
        val result = orchestrator.tune("调整均线周期", "golden_ma60", "510300.SH")

        assertTrue(result is TuningState.ReadyForReview)
        assertEquals(3, (result as TuningState.ReadyForReview).attempt)
        // Attempt 1 was blocked by RhaiCandidateGuard BEFORE hitting QuantEngineGateway!
        assertEquals(2, sandboxCallsForCandidates)
        assertEquals(baselineScript, store.activeScript())
    }

    @Test
    fun `halts in Failed state after 3 consecutive failures without mutating active script`() {
        val store = StrategyVersionStore(tempDir.resolve("strat_fail3").toFile())
        val baselineScript = "last_close() > ma(60)"
        store.ensureBaselineInitialized { baselineScript }

        val fakeGateway = object : StubQuantGateway() {
            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult {
                if (script == baselineScript) return sampleSandboxResult(GoldenParityExpected.EXPECTED_SANDBOX_SHA256)
                throw QuantGatewayException(QuantErrorCode.OP_LIMIT_EXCEEDED, "Rhai 脚本超过步数上限 (50000)")
            }
        }

        var generatorCalls = 0
        val fakeGenerator = StrategyDiffGenerator { _, _, _, _, attempt ->
            generatorCalls++
            GeneratedCandidate("loop {} // try $attempt", "infinite loop $attempt")
        }

        val orchestrator = StrategyTuningOrchestrator(fakeGateway, store, fakeGenerator, maxAttempts = 3)
        val result = orchestrator.tune("无限循环测试", "golden_ma60", "510300.SH")

        assertTrue(result is TuningState.Failed)
        val failed = result as TuningState.Failed
        assertEquals(3, failed.attemptsTried)
        assertEquals(3, failed.maxAttempts)
        assertEquals(3, generatorCalls)
        assertEquals(3, failed.history.size)
        assertFalse(failed.budgetExhausted)
        assertTrue(failed.lastFailureReason.contains("OP_LIMIT_EXCEEDED"))
        assertEquals(baselineScript, store.activeScript())
    }

    @Test
    fun `cloud generator enforces BudgetAndUsageGuard and halts immediately when budget is exhausted`() {
        val sqlite = JdbcSqliteStore.open(tempDir.resolve("budget.sqlite").toString())
        try {
            val clock = object : Clock {
                override fun monotonicNanos(): Long = 1_000_000L
            }
            val zeroBudget = BudgetAndUsageGuard(
                store = sqlite,
                taskTokenLimit = 1000L,
                taskStepLimit = 0L,
                dailyTokenLimit = 1000L,
                dailyStepLimit = 0L,
                clock = clock,
            )
            var httpOpened = false
            val cloudGenerator = CloudStrategyDiffGenerator(
                sessionProvider = {
                    CloudTuningSessionContext(
                        settings = EncryptedConfigStore.CloudSettings(
                            baseUrl = "https://api.example.test/v1",
                            model = "gpt-test",
                            apiKey = "sk-test-dummy",
                        ),
                        budgetGuard = zeroBudget,
                        clock = clock,
                        taskId = "quant-tune-test",
                    )
                },
                connectionFactory = {
                    httpOpened = true
                    error("must never open network when budget is exhausted")
                },
            )

            val versionStore = StrategyVersionStore(tempDir.resolve("strat_budget").toFile())
            versionStore.ensureBaselineInitialized { "last_close() > ma(60)" }

            val orchestrator = StrategyTuningOrchestrator(StubQuantGateway(), versionStore, cloudGenerator)
            val result = orchestrator.tune("收紧过滤", "golden_ma60", "510300.SH")

            assertTrue(result is TuningState.Failed)
            val failed = result as TuningState.Failed
            assertTrue(failed.budgetExhausted)
            assertEquals(1, failed.attemptsTried)
            assertFalse(httpOpened)
        } finally {
            sqlite.close()
        }
    }

    @Test
    fun `cloud candidate response parser handles fenced json and bills usage on truncated replies`() {
        val fenced = """
            {
              "choices": [{
                "finish_reason": "stop",
                "message": {
                  "role": "assistant",
                  "content": "```json\n{\"candidateScript\":\"last_close() > ma(20)\",\"summary\":\"切换至 MA20\"}\n```"
                }
              }],
              "usage": {"prompt_tokens": 90, "completion_tokens": 35, "total_tokens": 125}
            }
        """.trimIndent()
        val parsed = CloudStrategyDiffGenerator.parseCandidateResponseJson(fenced)
        assertEquals("last_close() > ma(20)", parsed.candidateScript)
        assertEquals("切换至 MA20", parsed.summary)
        assertEquals(TokenUsage(90, 35), parsed.tokenUsage)

        val truncated = """
            {
              "choices": [{"finish_reason": "length", "message": {"content": "{"}}],
              "usage": {"prompt_tokens": 80, "completion_tokens": 40, "total_tokens": 120}
            }
        """.trimIndent()
        val err = assertThrows(RefusedResponseWithUsageException::class.java) {
            CloudStrategyDiffGenerator.parseCandidateResponseJson(truncated)
        }
        assertNotNull(err.usage)
        assertEquals(120L, err.usage.totalTokens)
    }
}
