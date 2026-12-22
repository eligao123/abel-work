package org.mobileagent.v2.app.quant

/** Strict allowlist validator matching Rust `quant_core::validate_dataset_id`. */
object DatasetIdValidator {
    private val PATTERN = Regex("^[a-zA-Z0-9_-]{1,64}$")

    fun isValid(datasetId: String): Boolean = PATTERN.matches(datasetId)

    fun requireValid(datasetId: String): String {
        if (!isValid(datasetId)) {
            throw QuantGatewayException(
                code = QuantErrorCode.INVALID_DATASET_ID,
                userMessage = "数据集 ID 非法，仅允许 1-64 位字母、数字、下划线或连字符",
            )
        }
        return datasetId
    }
}

enum class QuantErrorCode {
    INVALID_ARGUMENT,
    INVALID_DATASET_ID,
    PATH_TRAVERSAL_DENIED,
    IO_ERROR,
    FILE_TOO_LARGE,
    CORRUPT_MKB_HEADER,
    CRC32_MISMATCH,
    SYMBOL_NOT_FOUND,
    INSUFFICIENT_DATA,
    OP_LIMIT_EXCEEDED,
    SANDBOX_SYNTAX_ERROR,
    SANDBOX_RESOURCE_LIMIT,
    SANDBOX_RUNTIME_ERROR,
    NUMERIC_OVERFLOW,
    NATIVE_LIBRARY_UNAVAILABLE,
    INTERNAL_ERROR,
}

class QuantGatewayException(
    val code: QuantErrorCode,
    val userMessage: String,
    cause: Throwable? = null,
) : RuntimeException("${code.name}: $userMessage", cause)

data class DatasetMeta(
    val datasetId: String,
    val freq: String,
    val layout: String,
    val numSymbols: Int,
    val numBars: Int,
    val payloadCrc32: Long,
    val fileBytes: Long,
    val symbols: List<String>,
)

data class Ma60BacktestParams(
    val initialCashYuan: Double = GoldenParityExpected.INITIAL_CASH_YUAN,
    val commissionRate: Double = GoldenParityExpected.COMMISSION_RATE,
    val minFeeYuan: Double = GoldenParityExpected.MIN_FEE_YUAN,
    val lotSize: Int = GoldenParityExpected.LOT_SIZE,
)

data class QuantTradeRecord(
    val barIndex: Int,
    val timestamp: Long,
    val side: String,
    val shares: Long,
    val priceHao: Long,
    val notionalHao: Long,
    val commissionHao: Long,
)

data class QuantEquityPoint(
    val barIndex: Int,
    val timestamp: Long,
    val equityHao: Long,
    val equityYuan: Double,
)

data class QuantBacktestResult(
    val symbol: String,
    val barsEvaluated: Int,
    val skippedInvalidBars: Int,
    val initialCashHao: Long,
    val finalCashHao: Long,
    val finalShares: Long,
    val finalEquityHao: Long,
    val finalEquityYuan: Double,
    val totalCommissionHao: Long,
    val totalCommissionYuan: Double,
    val totalReturnPct: Double,
    val maxDrawdownPct: Double,
    val sharpeRatio: Double,
    val winRatePct: Double,
    val tradeCount: Int,
    val trades: List<QuantTradeRecord>,
    val equityCurve: List<QuantEquityPoint>,
    val paritySha256: String,
)

data class QuantSandboxResult(
    val signal: Double,
    val signalActive: Boolean,
    val opsUsed: Long,
    val elapsedMicros: Long,
    val paritySha256: String,
)

/**
 * Pure Kotlin abstraction over the Rust `quant-core` UniFFI engine so all JVM unit tests
 * can run without loading Android or JNA native libraries.
 */
interface QuantEngineGateway : AutoCloseable {
    /**
     * Verifies a staged `.mkb.tmp` file inside the vault via Rust (magic, header bounds, CRC32)
     * and atomically registers it under [datasetId].
     */
    fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta

    /** Verifies and registers an already-present `<datasetId>.mkb` inside the vault. */
    fun registerExisting(datasetId: String): DatasetMeta

    fun runMa60Backtest(
        datasetId: String,
        symbol: String,
        params: Ma60BacktestParams = Ma60BacktestParams(),
    ): QuantBacktestResult

    fun runRhaiOnDataset(
        datasetId: String,
        symbol: String,
        script: String,
        maxOps: Long = GoldenParityExpected.MAX_OPS,
    ): QuantSandboxResult

    fun evictCache()

    override fun close()
}

/** Golden Wave-1 Ubuntu CLI / Python bit-exact reference digests for `golden_ma60.mkb`. */
object GoldenParityExpected {
    const val DATASET_ID = "golden_ma60"
    const val SYMBOL = "510300.SH"
    const val INITIAL_CASH_YUAN = 100_000.0
    const val COMMISSION_RATE = 0.00025
    const val MIN_FEE_YUAN = 5.0
    const val LOT_SIZE = 100
    const val MAX_OPS = 50_000L

    const val EXPECTED_BACKTEST_SHA256 =
        "b43d24bf656b5c79516f00b52342b0875e57ab1b527b9f0e88feee13da04fdc3"
    const val EXPECTED_SANDBOX_SHA256 =
        "b8b20ba41d07fff7a49c5ed7f4efcd4401156a41fbea17d9f222bab57543e5e0"

    val STANDARD_PARAMS = Ma60BacktestParams(
        initialCashYuan = INITIAL_CASH_YUAN,
        commissionRate = COMMISSION_RATE,
        minFeeYuan = MIN_FEE_YUAN,
        lotSize = LOT_SIZE,
    )
}

enum class ParityStatus {
    PASSED,
    FAILED,
}

data class GoldenParityReport(
    val status: ParityStatus,
    val backtestMatched: Boolean,
    val sandboxMatched: Boolean,
    val actualBacktestSha256: String,
    val expectedBacktestSha256: String,
    val actualSandboxSha256: String,
    val expectedSandboxSha256: String,
    val mismatchDetail: String?,
    val elapsedMs: Long,
    val backtest: QuantBacktestResult,
    val sandbox: QuantSandboxResult,
) {
    val passed: Boolean get() = status == ParityStatus.PASSED
}

/** Pure Kotlin character-by-character parity verifier against Ubuntu golden SHA-256 digests. */
class GoldenParityVerifier(
    private val gateway: QuantEngineGateway,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    fun verify(
        script: String,
        datasetId: String = GoldenParityExpected.DATASET_ID,
        symbol: String = GoldenParityExpected.SYMBOL,
    ): GoldenParityReport {
        val startedNanos = nowNanos()
        val backtest = gateway.runMa60Backtest(
            datasetId = datasetId,
            symbol = symbol,
            params = GoldenParityExpected.STANDARD_PARAMS,
        )
        val sandbox = gateway.runRhaiOnDataset(
            datasetId = datasetId,
            symbol = symbol,
            script = script,
            maxOps = GoldenParityExpected.MAX_OPS,
        )
        val elapsedMs = ((nowNanos() - startedNanos).coerceAtLeast(0L)) / 1_000_000L

        val backtestMatched =
            backtest.paritySha256 == GoldenParityExpected.EXPECTED_BACKTEST_SHA256
        val sandboxMatched =
            sandbox.paritySha256 == GoldenParityExpected.EXPECTED_SANDBOX_SHA256

        val mismatches = buildList {
            if (!backtestMatched) add("BACKTEST_SHA256_MISMATCH")
            if (!sandboxMatched) add("SANDBOX_SHA256_MISMATCH")
        }
        val status = if (mismatches.isEmpty()) ParityStatus.PASSED else ParityStatus.FAILED
        return GoldenParityReport(
            status = status,
            backtestMatched = backtestMatched,
            sandboxMatched = sandboxMatched,
            actualBacktestSha256 = backtest.paritySha256,
            expectedBacktestSha256 = GoldenParityExpected.EXPECTED_BACKTEST_SHA256,
            actualSandboxSha256 = sandbox.paritySha256,
            expectedSandboxSha256 = GoldenParityExpected.EXPECTED_SANDBOX_SHA256,
            mismatchDetail = mismatches.takeIf { it.isNotEmpty() }?.joinToString(" + "),
            elapsedMs = elapsedMs,
            backtest = backtest,
            sandbox = sandbox,
        )
    }
}
