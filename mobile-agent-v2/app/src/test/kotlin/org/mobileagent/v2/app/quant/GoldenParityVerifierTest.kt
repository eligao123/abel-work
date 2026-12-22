package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GoldenParityVerifierTest {
    @Test
    fun `returns PASSED when both backtest and sandbox hashes match Ubuntu golden reference`() {
        var seenParams: Ma60BacktestParams? = null
        var seenMaxOps: Long? = null
        var clockNanos = 1_000_000_000L

        val gateway = object : StubQuantGateway() {
            override fun runMa60Backtest(
                datasetId: String,
                symbol: String,
                params: Ma60BacktestParams,
            ): QuantBacktestResult {
                assertEquals(GoldenParityExpected.DATASET_ID, datasetId)
                assertEquals(GoldenParityExpected.SYMBOL, symbol)
                seenParams = params
                clockNanos += 12_000_000L
                return sampleBacktestResult(GoldenParityExpected.EXPECTED_BACKTEST_SHA256)
            }

            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult {
                seenMaxOps = maxOps
                clockNanos += 3_000_000L
                return sampleSandboxResult(GoldenParityExpected.EXPECTED_SANDBOX_SHA256)
            }
        }

        val verifier = GoldenParityVerifier(gateway) { clockNanos }
        val report = verifier.verify("last_close() > ma(60)")

        assertEquals(ParityStatus.PASSED, report.status)
        assertTrue(report.passed)
        assertTrue(report.backtestMatched)
        assertTrue(report.sandboxMatched)
        assertNull(report.mismatchDetail)
        assertEquals(15L, report.elapsedMs)
        assertEquals(GoldenParityExpected.STANDARD_PARAMS, seenParams)
        assertEquals(GoldenParityExpected.MAX_OPS, seenMaxOps)
    }

    @Test
    fun `returns FAILED and identifies backtest drift on single-character mismatch`() {
        val driftedBacktest = GoldenParityExpected.EXPECTED_BACKTEST_SHA256.dropLast(1) + "0"
        val gateway = object : StubQuantGateway() {
            override fun runMa60Backtest(
                datasetId: String,
                symbol: String,
                params: Ma60BacktestParams,
            ): QuantBacktestResult = sampleBacktestResult(driftedBacktest)
        }

        val report = GoldenParityVerifier(gateway).verify("last_close() > ma(60)")

        assertEquals(ParityStatus.FAILED, report.status)
        assertFalse(report.passed)
        assertFalse(report.backtestMatched)
        assertTrue(report.sandboxMatched)
        assertEquals("BACKTEST_SHA256_MISMATCH", report.mismatchDetail)
        assertEquals(driftedBacktest, report.actualBacktestSha256)
    }

    @Test
    fun `returns FAILED and identifies sandbox drift on single-character mismatch`() {
        val driftedSandbox = "a" + GoldenParityExpected.EXPECTED_SANDBOX_SHA256.drop(1)
        val gateway = object : StubQuantGateway() {
            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult = sampleSandboxResult(driftedSandbox)
        }

        val report = GoldenParityVerifier(gateway).verify("last_close() > ma(60)")

        assertEquals(ParityStatus.FAILED, report.status)
        assertFalse(report.passed)
        assertTrue(report.backtestMatched)
        assertFalse(report.sandboxMatched)
        assertEquals("SANDBOX_SHA256_MISMATCH", report.mismatchDetail)
    }

    @Test
    fun `reports both mismatches when backtest and sandbox hashes both drift`() {
        val gateway = object : StubQuantGateway() {
            override fun runMa60Backtest(
                datasetId: String,
                symbol: String,
                params: Ma60BacktestParams,
            ): QuantBacktestResult = sampleBacktestResult("0".repeat(64))

            override fun runRhaiOnDataset(
                datasetId: String,
                symbol: String,
                script: String,
                maxOps: Long,
            ): QuantSandboxResult = sampleSandboxResult("f".repeat(64))
        }

        val report = GoldenParityVerifier(gateway).verify("last_close() > ma(60)")
        assertEquals(ParityStatus.FAILED, report.status)
        assertEquals("BACKTEST_SHA256_MISMATCH + SANDBOX_SHA256_MISMATCH", report.mismatchDetail)
    }
}
