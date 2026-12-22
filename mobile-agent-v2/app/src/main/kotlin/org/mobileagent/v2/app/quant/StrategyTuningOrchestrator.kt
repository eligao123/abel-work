package org.mobileagent.v2.app.quant

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TerminalHaltReason
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState

/** Candidate Rhai strategy produced by an LLM before static precheck and sandbox verification. */
data class GeneratedCandidate(
    val candidateScript: String,
    val summary: String,
    val tokenUsage: TokenUsage? = null,
)

/** Signals that `BudgetAndUsageGuard` halted tuning; orchestrator must not spend extra retries. */
class BudgetExhaustedTuningException(
    val detail: String,
) : RuntimeException("BUDGET_EXHAUSTED: $detail")

/** Model-side generator abstraction so pure JVM tests can inject deterministic fake generators. */
fun interface StrategyDiffGenerator {
    fun generate(
        currentScript: String,
        userGoal: String,
        datasetId: String,
        previousFailureReason: String?,
        attempt: Int,
    ): GeneratedCandidate
}

sealed class TuningState {
    data object Idle : TuningState()

    data class Running(
        val attempt: Int,
        val maxAttempts: Int,
        val phase: String,
        val lastFailureReason: String? = null,
    ) : TuningState()

    data class ReadyForReview(
        val attempt: Int,
        val datasetId: String,
        val symbol: String,
        val summary: String,
        val baselineVersionId: String,
        val baselineScript: String,
        val candidateScript: String,
        val diff: StrategyDiff,
        val baselineSandbox: QuantSandboxResult?,
        val candidateSandbox: QuantSandboxResult,
        val backtestResult: QuantBacktestResult?,
        val totalTokensUsed: Long,
    ) : TuningState()

    data class Failed(
        val attemptsTried: Int,
        val maxAttempts: Int,
        val lastFailureReason: String,
        val history: List<String>,
        val budgetExhausted: Boolean = false,
    ) : TuningState()
}

/**
 * Pure Kotlin closed-loop orchestrator:
 * AI candidate generation -> `RhaiCandidateGuard.precheck` -> `QuantEngineGateway` sandbox execution ->
 * `RhaiCandidateGuard.validateSandboxMetrics` -> retry up to [maxAttempts] on failure ->
 * stop at [TuningState.ReadyForReview] awaiting explicit human promotion.
 */
class StrategyTuningOrchestrator(
    private val gateway: QuantEngineGateway,
    private val versionStore: StrategyVersionStore,
    private val diffGenerator: StrategyDiffGenerator,
    private val guard: RhaiCandidateGuard = RhaiCandidateGuard,
    private val maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
    private val maxSandboxOps: Long = GoldenParityExpected.MAX_OPS,
) {
    init {
        require(maxAttempts in 1..10) { "maxAttempts must be in 1..10" }
        require(maxSandboxOps in 1L..RhaiCandidateGuard.MAX_SANDBOX_OPS) { "invalid maxSandboxOps" }
    }

    fun tune(
        userGoal: String,
        datasetId: String,
        symbol: String,
        onState: (TuningState) -> Unit = {},
    ): TuningState {
        val cleanGoal = userGoal.trim()
        if (cleanGoal.isEmpty()) {
            val failed = TuningState.Failed(0, maxAttempts, "调优目标不能为空", listOf("INVALID_GOAL"))
            onState(failed)
            return failed
        }
        val validDatasetId = try {
            DatasetIdValidator.requireValid(datasetId)
        } catch (e: QuantGatewayException) {
            val failed = TuningState.Failed(0, maxAttempts, e.userMessage, listOf(e.code.name))
            onState(failed)
            return failed
        }
        val cleanSymbol = symbol.trim()
        if (cleanSymbol.isEmpty()) {
            val failed = TuningState.Failed(0, maxAttempts, "标的代码不能为空", listOf("INVALID_SYMBOL"))
            onState(failed)
            return failed
        }

        val baselineVersionId = versionStore.activeVersionId()
        val baselineScript = try {
            versionStore.activeScript()
        } catch (t: Throwable) {
            val msg = QuantPanelController.formatSanitizedError(t)
            val failed = TuningState.Failed(0, maxAttempts, msg, listOf(msg))
            onState(failed)
            return failed
        }

        // Baseline snapshot for before/after metric comparison in ReadyForReview.
        val baselineSandbox = runCatching {
            gateway.runRhaiOnDataset(validDatasetId, cleanSymbol, baselineScript, maxSandboxOps)
        }.getOrNull()
        val referenceBacktest = runCatching {
            gateway.runMa60Backtest(validDatasetId, cleanSymbol, GoldenParityExpected.STANDARD_PARAMS)
        }.getOrNull()

        var previousFailure: String? = null
        val failureHistory = mutableListOf<String>()
        var totalTokensUsed = 0L

        for (attempt in 1..maxAttempts) {
            onState(
                TuningState.Running(
                    attempt = attempt,
                    maxAttempts = maxAttempts,
                    phase = "第 $attempt/$maxAttempts 轮：AI 生成候选策略…",
                    lastFailureReason = previousFailure,
                ),
            )

            val candidate = try {
                diffGenerator.generate(
                    currentScript = baselineScript,
                    userGoal = cleanGoal,
                    datasetId = validDatasetId,
                    previousFailureReason = previousFailure,
                    attempt = attempt,
                )
            } catch (e: BudgetExhaustedTuningException) {
                val reason = "BUDGET_EXHAUSTED · ${e.detail}"
                failureHistory += "第 $attempt 轮: $reason"
                val failed = TuningState.Failed(
                    attemptsTried = attempt,
                    maxAttempts = maxAttempts,
                    lastFailureReason = reason,
                    history = failureHistory.toList(),
                    budgetExhausted = true,
                )
                onState(failed)
                return failed
            } catch (t: Throwable) {
                val reason = "MODEL_ERROR · ${QuantPanelController.formatSanitizedError(t)}"
                previousFailure = reason
                failureHistory += "第 $attempt 轮: $reason"
                continue
            }

            candidate.tokenUsage?.totalTokens?.let { totalTokensUsed += it }

            val precheck = guard.precheck(candidate.candidateScript)
            if (!precheck.accepted) {
                val reason = "PRECHECK_REJECTED(${precheck.reasonCode}) · ${precheck.detail}"
                previousFailure = reason
                failureHistory += "第 $attempt 轮: $reason"
                continue
            }

            onState(
                TuningState.Running(
                    attempt = attempt,
                    maxAttempts = maxAttempts,
                    phase = "第 $attempt/$maxAttempts 轮：Rhai 沙盒验测中…",
                    lastFailureReason = previousFailure,
                ),
            )

            val sandboxResult = try {
                gateway.runRhaiOnDataset(validDatasetId, cleanSymbol, candidate.candidateScript, maxSandboxOps)
            } catch (t: Throwable) {
                val reason = "SANDBOX_FAILED · ${QuantPanelController.formatSanitizedError(t)}"
                previousFailure = reason
                failureHistory += "第 $attempt 轮: $reason"
                continue
            }

            val metricsCheck = guard.validateSandboxMetrics(sandboxResult, referenceBacktest)
            if (!metricsCheck.accepted) {
                val reason = "METRICS_REJECTED(${metricsCheck.reasonCode}) · ${metricsCheck.detail}"
                previousFailure = reason
                failureHistory += "第 $attempt 轮: $reason"
                continue
            }

            val diff = LineDiffFormatter.diff(
                beforeScript = baselineScript,
                afterScript = candidate.candidateScript,
                beforeLabel = "$baselineVersionId.rhai",
                afterLabel = "candidate_try$attempt.rhai",
            )

            // Never silently overwrite active.rhai; stop at ReadyForReview for explicit user confirmation.
            val ready = TuningState.ReadyForReview(
                attempt = attempt,
                datasetId = validDatasetId,
                symbol = cleanSymbol,
                summary = candidate.summary.trim().ifBlank { "第 $attempt 轮沙盒验测通过" }.take(200),
                baselineVersionId = baselineVersionId,
                baselineScript = baselineScript,
                candidateScript = candidate.candidateScript,
                diff = diff,
                baselineSandbox = baselineSandbox,
                candidateSandbox = sandboxResult,
                backtestResult = referenceBacktest,
                totalTokensUsed = totalTokensUsed,
            )
            onState(ready)
            return ready
        }

        val failed = TuningState.Failed(
            attemptsTried = maxAttempts,
            maxAttempts = maxAttempts,
            lastFailureReason = previousFailure ?: "连续 $maxAttempts 轮沙盒验测未通过",
            history = failureHistory.toList(),
        )
        onState(failed)
        return failed
    }

    /** Explicitly promotes a human-approved candidate into [StrategyVersionStore]. */
    fun promoteApprovedCandidate(review: TuningState.ReadyForReview): StrategySnapshot {
        val precheck = guard.precheck(review.candidateScript)
        if (!precheck.accepted) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "采用被拦截: ${precheck.detail}",
            )
        }
        val metrics = guard.validateSandboxMetrics(review.candidateSandbox, review.backtestResult)
        if (!metrics.accepted) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "采用被拦截: ${metrics.detail}",
            )
        }
        return versionStore.promoteCandidate(
            candidateScript = review.candidateScript,
            summary = review.summary,
            datasetId = review.datasetId,
            symbol = review.symbol,
            sandboxResult = review.candidateSandbox,
            backtestResult = review.backtestResult,
        )
    }

    fun rollbackTo(versionId: String): StrategySnapshot = versionStore.rollbackTo(versionId)

    companion object {
        const val DEFAULT_MAX_ATTEMPTS = 3
    }
}

/** Runtime configuration bundle supplied to [CloudStrategyDiffGenerator] on a background thread. */
data class CloudTuningSessionContext(
    val settings: EncryptedConfigStore.CloudSettings,
    val budgetGuard: BudgetAndUsageGuard,
    val clock: Clock,
    val taskId: String,
)

/**
 * Production HTTPS + `BudgetAndUsageGuard` adapter implementing [StrategyDiffGenerator].
 * Reuses the app's configured OpenAI-compatible HTTPS endpoint and persistent SQLite budget guard
 * without ever invoking accessibility actions, Android Intents, or L2 biometric signing.
 */
class CloudStrategyDiffGenerator(
    private val sessionProvider: () -> CloudTuningSessionContext,
    private val connectionFactory: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) : StrategyDiffGenerator {

    override fun generate(
        currentScript: String,
        userGoal: String,
        datasetId: String,
        previousFailureReason: String?,
        attempt: Int,
    ): GeneratedCandidate {
        val ctx = sessionProvider()
        val settings = ctx.settings
        val apiKey = settings.apiKey?.takeIf { it.isNotBlank() }
            ?: throw QuantGatewayException(
                code = QuantErrorCode.INVALID_ARGUMENT,
                userMessage = "尚未配置云端 API Key，请先在「设置与体检」中保存",
            )
        val endpoint = CloudSlowBrainProtocol.chatCompletionsEndpoint(settings.baseUrl).toURL()
        val userPrompt = buildTuningUserPrompt(
            currentScript = currentScript,
            userGoal = userGoal,
            datasetId = datasetId,
            previousFailureReason = previousFailureReason,
            attempt = attempt,
        )
        val capturedCandidate = AtomicReference<GeneratedCandidate?>(null)
        val syntheticSurface = ObservedSurface(
            captureId = "quant-tuning-$datasetId-$attempt",
            monotonicNanos = ctx.clock.monotonicNanos(),
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "org.mobileagent.v2.quant.sandbox",
            viewportWidthPx = 1,
            viewportHeightPx = 1,
            isSecureFlagSuspected = false,
            nodes = emptyList(),
            surfaceFingerprint = "quant-tuning-$datasetId",
            windowSecurityState = WindowSecurityState.UNKNOWN,
        )

        val backend = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                val start = ctx.clock.monotonicNanos()
                val duration = (deadlineNanos - start).coerceAtMost(TimeUnit.SECONDS.toNanos(30))
                if (duration <= 0) throw SocketTimeoutException("cloud tuning deadline expired")
                val deadline = start + duration
                val body = buildChatPayload(
                    model = settings.model,
                    userContent = prompt,
                    reasoningEffort = settings.reasoningEffort,
                ).toByteArray(Charsets.UTF_8)

                val connection = connectionFactory(endpoint)
                val cutoff = deadlines.schedule(connection::disconnect, remainingNanos(ctx.clock, deadline), TimeUnit.NANOSECONDS)
                var consumed = false
                try {
                    connection.requestMethod = "POST"
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false
                    connection.doOutput = true
                    connection.setFixedLengthStreamingMode(body.size)
                    connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    connection.setRequestProperty("Authorization", "Bearer $apiKey")
                    connection.connectTimeout = timeoutMillis(ctx.clock, deadline)
                    connection.readTimeout = timeoutMillis(ctx.clock, deadline)
                    connection.connect()
                    remainingNanos(ctx.clock, deadline)
                    connection.outputStream.use { it.write(body) }
                    connection.readTimeout = timeoutMillis(ctx.clock, deadline)
                    val code = connection.responseCode
                    if (code !in 200..299) {
                        consumed = drainError(connection, code, ctx.clock, deadline)
                        throw IllegalStateException("cloud tuning HTTP $code")
                    }
                    val bytes = connection.inputStream.use { readBounded(it, ctx.clock, deadline) }
                    consumed = true
                    val rawJson = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
                    val parsed = parseCandidateResponseJson(rawJson)
                    capturedCandidate.set(parsed)
                    val usage = parsed.tokenUsage ?: TokenUsage(0, 0)
                    return BrainResponse(
                        proposal = ActionProposal(
                            actionId = UUID.randomUUID().toString(),
                            sessionId = "quant-tuning",
                            captureId = surface.captureId,
                            monotonicDeadlineNanos = deadlineNanos,
                            actionKind = ActionKind.UNKNOWN,
                            expectedSurfaceFingerprint = surface.surfaceFingerprint,
                        ),
                        usage = usage,
                        done = true,
                        summary = parsed.summary,
                    )
                } finally {
                    cutoff.cancel(false)
                    if (!consumed) connection.disconnect()
                }
            }
        }

        val deadlineNanos = ctx.clock.monotonicNanos() + TimeUnit.SECONDS.toNanos(30)
        val guarded = ctx.budgetGuard.invokeWithBudget(
            taskId = ctx.taskId,
            surface = syntheticSurface,
            prompt = userPrompt,
            backend = backend,
            deadlineNanos = deadlineNanos,
        )
        if (!guarded.accepted) {
            if (guarded.haltReason == TerminalHaltReason.BUDGET_EXHAUSTED) {
                val tierMessage = settings.taskTokenBudgetTier.stopMessageFor(
                    guarded.haltReason?.name, runCatching { ctx.budgetGuard.snapshot(ctx.taskId).taskTokens }.getOrDefault(0),
                )
                throw BudgetExhaustedTuningException(tierMessage ?: guarded.detail ?: "任务或当日 Token/步数预算已耗尽")
            }
            throw QuantGatewayException(
                code = QuantErrorCode.INTERNAL_ERROR,
                userMessage = guarded.detail ?: guarded.haltReason?.name ?: "云端模型返回被拒",
            )
        }
        return capturedCandidate.get()
            ?: throw QuantGatewayException(QuantErrorCode.INTERNAL_ERROR, "未解析到候选 Rhai 策略")
    }

    private fun remainingNanos(clock: Clock, deadline: Long): Long {
        val rem = deadline - clock.monotonicNanos()
        if (rem <= 0L || Thread.currentThread().isInterrupted) throw SocketTimeoutException("tuning request stopped")
        return rem
    }

    private fun timeoutMillis(clock: Clock, deadline: Long): Int =
        (remainingNanos(clock, deadline) / 1_000_000L).coerceAtLeast(1L).toInt()

    private fun drainError(conn: HttpsURLConnection, status: Int, clock: Clock, deadline: Long): Boolean = try {
        val stream = conn.errorStream ?: if (status in 300..399) conn.inputStream else null
        if (stream == null) false
        else {
            stream.use { readBounded(it, clock, deadline) }
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun readBounded(input: InputStream, clock: Clock, deadline: Long): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            remainingNanos(clock, deadline)
            val n = input.read(buf)
            if (n < 0) break
            total += n
            require(total <= MAX_RESPONSE_BYTES) { "cloud tuning response exceeds 1 MiB" }
            out.write(buf, 0, n)
        }
        remainingNanos(clock, deadline)
        return out.toByteArray()
    }

    companion object {
        private const val MAX_RESPONSE_BYTES = 1_048_576

        private val SYSTEM_PROMPT = """
            You are a deterministic quantitative Rhai strategy editor running inside a fail-closed Rust sandbox.
            Allowed read-only market functions: ma(period), last_close(), bar_count().
            Allowed features: basic arithmetic, boolean logic, local variables, if/else, arrays.
            Forbidden: eval(), import, export, print(), debug(), open_file, std::, http://, https://, infinite loops.
            The script must evaluate to a bool or a finite number (true/positive means defend/hold, false/0 means flat).
            Return ONLY a JSON object with exact keys: {"candidateScript":"<full rhai script>","summary":"<brief Chinese summary>"}.
            Do not wrap with extra prose.
        """.trimIndent()

        private val deadlines = ScheduledThreadPoolExecutor(1) { r ->
            Thread(r, "quant-tuning-deadline").apply { isDaemon = true }
        }.apply { removeOnCancelPolicy = true }

        internal fun buildTuningUserPrompt(
            currentScript: String,
            userGoal: String,
            datasetId: String,
            previousFailureReason: String?,
            attempt: Int,
        ): String = buildString {
            append("DATASET_ID: ").append(datasetId).append('\n')
            append("ATTEMPT: ").append(attempt).append('\n')
            append("USER_GOAL: ").append(userGoal).append('\n')
            if (!previousFailureReason.isNullOrBlank()) {
                append("PREVIOUS_FAILURE_TO_FIX: ").append(previousFailureReason).append('\n')
            }
            append("CURRENT_ACTIVE_SCRIPT:\n").append(currentScript)
        }

        internal fun buildChatPayload(
            model: String,
            userContent: String,
            reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
        ): String {
            val effortField = reasoningEffort.wireValue?.let {
                ",\"reasoning_effort\":${StrictJsonCodec.quote(it)}"
            }.orEmpty()
            val maxTokens = if (reasoningEffort == ReasoningEffort.MEDIUM || reasoningEffort == ReasoningEffort.HIGH) {
                1200
            } else {
                640
            }
            return "{\"model\":${StrictJsonCodec.quote(model)}$effortField,\"max_tokens\":$maxTokens,\"messages\":[" +
                "{\"role\":\"system\",\"content\":${StrictJsonCodec.quote(SYSTEM_PROMPT)}}," +
                "{\"role\":\"user\",\"content\":${StrictJsonCodec.quote(userContent)}}]}"
        }

        /** Parses OpenAI-compatible chat completion JSON into [GeneratedCandidate] with exact token billing. */
        private val jsonCodec = StrictJsonCodec()

        internal fun parseCandidateResponseJson(json: String): GeneratedCandidate {
            val root = jsonCodec.parse(json) as? Map<*, *>
                ?: throw IllegalArgumentException("response root must be a JSON object")
            val usageMap = root["usage"] as? Map<*, *>
                ?: throw IllegalArgumentException("usage is missing")
            val promptTokens = exactNonNegLong(usageMap, "prompt_tokens")
            val completionTokens = exactNonNegLong(usageMap, "completion_tokens")
            val tokenUsage = TokenUsage(promptTokens, completionTokens)
            val exactTotal = tokenUsage.totalTokens
                ?: throw IllegalArgumentException("usage total overflows")
            if ("total_tokens" in usageMap) {
                require(exactNonNegLong(usageMap, "total_tokens") == exactTotal) {
                    "usage.total_tokens mismatch"
                }
            }

            return try {
                val choices = root["choices"] as? List<*> ?: error("choices is missing")
                require(choices.size == 1) { "exactly one choice is required" }
                val first = choices.single() as? Map<*, *> ?: error("choice must be an object")
                if (first["finish_reason"] == "length") {
                    throw RefusedResponseWithUsageException(
                        usage = tokenUsage,
                        message = "cloud tuning response truncated (finish_reason=length)",
                    )
                }
                val message = first["message"] as? Map<*, *> ?: error("message is missing")
                val rawContent = message["content"] as? String ?: error("message.content must be a string")
                val cleaned = stripOptionalJsonFence(rawContent)
                val obj = jsonCodec.parse(cleaned) as? Map<*, *>
                    ?: error("candidate content must be a JSON object")
                val script = (obj["candidateScript"] as? String)?.trim()
                    ?: error("candidateScript string is missing")
                require(script.isNotEmpty()) { "candidateScript must not be empty" }
                val summary = (obj["summary"] as? String)?.trim().orEmpty()
                    .ifBlank { "AI 生成候选策略" }
                GeneratedCandidate(
                    candidateScript = stripOptionalRhaiFence(script),
                    summary = summary,
                    tokenUsage = tokenUsage,
                )
            } catch (e: RefusedResponseWithUsageException) {
                throw e
            } catch (e: IllegalArgumentException) {
                throw RefusedResponseWithUsageException(tokenUsage, e.message ?: "invalid candidate json", e)
            } catch (e: IllegalStateException) {
                throw RefusedResponseWithUsageException(tokenUsage, e.message ?: "invalid candidate payload", e)
            }
        }

        private fun stripOptionalJsonFence(raw: String): String {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("```")) return trimmed
            val nl = trimmed.indexOf('\n')
            if (nl <= 0 || !trimmed.endsWith("```")) return trimmed
            val close = trimmed.length - 3
            return if (close > nl) trimmed.substring(nl + 1, close).trim() else trimmed
        }

        private fun stripOptionalRhaiFence(raw: String): String {
            val trimmed = raw.trim()
            if (!trimmed.startsWith("```")) return trimmed
            val nl = trimmed.indexOf('\n')
            if (nl <= 0 || !trimmed.endsWith("```")) return trimmed
            val close = trimmed.length - 3
            return if (close > nl) trimmed.substring(nl + 1, close).trim() else trimmed
        }

        private fun exactNonNegLong(map: Map<*, *>, key: String): Long {
            val num = map[key] as? JsonNumber ?: throw IllegalArgumentException("usage.$key must be an integer")
            val parsed = num.asLongOrNull() ?: throw IllegalArgumentException("usage.$key must be an integer")
            require(parsed >= 0L) { "usage.$key must be non-negative" }
            return parsed
        }
    }
}
