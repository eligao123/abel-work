package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Path

class MkbStreamImporterTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun `streams multi-chunk payload over 64KB into tmp file and calls verifyAndRegister`() {
        val vaultDir = tempDir.resolve("quant_vault").toFile()
        val payload = ByteArray(150 * 1024) { idx -> ((idx * 31 + 7) and 0xFF).toByte() }
        var capturedBytes: ByteArray? = null
        var capturedTempName: String? = null
        var capturedDatasetId: String? = null

        val fakeGateway = object : StubQuantGateway() {
            override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta {
                capturedTempName = tempFileName
                capturedDatasetId = datasetId
                val staged = File(vaultDir, tempFileName)
                assertTrue(staged.isFile, "staged tmp file must exist during verifyAndRegister")
                capturedBytes = staged.readBytes()
                val target = File(vaultDir, "$datasetId.mkb")
                assertTrue(staged.renameTo(target))
                return sampleMeta(datasetId, payload.size.toLong())
            }
        }

        val importer = MkbStreamImporter(vaultDir, fakeGateway)
        val meta = importer.importStream(ByteArrayInputStream(payload), "etf_multi_chunk")

        assertEquals("etf_multi_chunk.mkb.tmp", capturedTempName)
        assertEquals("etf_multi_chunk", capturedDatasetId)
        assertArrayEquals(payload, capturedBytes)
        assertEquals("etf_multi_chunk", meta.datasetId)
        assertEquals(payload.size.toLong(), meta.fileBytes)
        assertFalse(File(vaultDir, "etf_multi_chunk.mkb.tmp").exists())
        assertTrue(File(vaultDir, "etf_multi_chunk.mkb").isFile)
    }

    @Test
    fun `rejects invalid dataset ids before touching disk or gateway`() {
        val vaultDir = tempDir.resolve("quant_vault_invalid").toFile()
        var gatewayCalls = 0
        val fakeGateway = object : StubQuantGateway() {
            override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta {
                gatewayCalls++
                return sampleMeta(datasetId, 16)
            }
        }
        val importer = MkbStreamImporter(vaultDir, fakeGateway)

        val invalidIds = listOf(
            "",
            "../escape",
            "..\\escape",
            "sub/file",
            "golden.mkb",
            "has space",
            "a".repeat(65),
        )
        for (badId in invalidIds) {
            val err = assertThrows(QuantGatewayException::class.java) {
                importer.importStream(ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)), badId)
            }
            assertEquals(QuantErrorCode.INVALID_DATASET_ID, err.code, "badId=$badId")
        }
        assertEquals(0, gatewayCalls)
        assertFalse(vaultDir.exists())
    }

    @Test
    fun `aborts streaming when exceeding maxFileBytes and removes partial tmp file`() {
        val vaultDir = tempDir.resolve("quant_vault_limit").toFile()
        var gatewayCalls = 0
        val fakeGateway = object : StubQuantGateway() {
            override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta {
                gatewayCalls++
                return sampleMeta(datasetId, 0)
            }
        }

        val maxLimit = 128L * 1024L
        val oversized = ByteArray(200 * 1024) { 0x5A }
        val importer = MkbStreamImporter(vaultDir, fakeGateway, maxFileBytes = maxLimit)

        val err = assertThrows(QuantGatewayException::class.java) {
            importer.importStream(ByteArrayInputStream(oversized), "too_big_etf")
        }
        assertEquals(QuantErrorCode.FILE_TOO_LARGE, err.code)
        assertEquals(0, gatewayCalls)
        assertFalse(File(vaultDir, "too_big_etf.mkb.tmp").exists())
        assertTrue(vaultDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `cleans up leftover tmp file when verifyAndRegister rejects corrupted CRC32`() {
        val vaultDir = tempDir.resolve("quant_vault_crc").toFile()
        val fakeGateway = object : StubQuantGateway() {
            override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta {
                assertTrue(File(vaultDir, tempFileName).isFile)
                throw QuantGatewayException(QuantErrorCode.CRC32_MISMATCH, "CRC32 校验失败")
            }
        }

        val importer = MkbStreamImporter(vaultDir, fakeGateway)
        val err = assertThrows(QuantGatewayException::class.java) {
            importer.importStream(ByteArrayInputStream(ByteArray(4096) { 0x11 }), "corrupt_etf")
        }
        assertEquals(QuantErrorCode.CRC32_MISMATCH, err.code)
        assertFalse(File(vaultDir, "corrupt_etf.mkb.tmp").exists())
        assertFalse(File(vaultDir, "corrupt_etf.mkb").exists())
    }

    @Test
    fun `rejects empty zero-byte input and leaves no tmp file`() {
        val vaultDir = tempDir.resolve("quant_vault_empty").toFile()
        val importer = MkbStreamImporter(vaultDir, StubQuantGateway())
        val err = assertThrows(QuantGatewayException::class.java) {
            importer.importStream(ByteArrayInputStream(ByteArray(0)), "empty_etf")
        }
        assertEquals(QuantErrorCode.CORRUPT_MKB_HEADER, err.code)
        assertFalse(File(vaultDir, "empty_etf.mkb.tmp").exists())
    }
}

internal open class StubQuantGateway : QuantEngineGateway {
    override fun verifyAndRegister(tempFileName: String, datasetId: String): DatasetMeta =
        sampleMeta(datasetId, 13117)

    override fun registerExisting(datasetId: String): DatasetMeta = sampleMeta(datasetId, 13117)

    override fun runMa60Backtest(
        datasetId: String,
        symbol: String,
        params: Ma60BacktestParams,
    ): QuantBacktestResult = sampleBacktestResult(GoldenParityExpected.EXPECTED_BACKTEST_SHA256)

    override fun runRhaiOnDataset(
        datasetId: String,
        symbol: String,
        script: String,
        maxOps: Long,
    ): QuantSandboxResult = sampleSandboxResult(GoldenParityExpected.EXPECTED_SANDBOX_SHA256)

    override fun evictCache() = Unit

    override fun close() = Unit
}

internal fun sampleMeta(datasetId: String, fileBytes: Long = 13_117L) = DatasetMeta(
    datasetId = datasetId,
    freq = "Daily",
    layout = "SymbolMajor",
    numSymbols = 2,
    numBars = 180,
    payloadCrc32 = 2461707543L,
    fileBytes = fileBytes,
    symbols = listOf("510300.SH", "510500.SH"),
)

internal fun sampleBacktestResult(paritySha256: String) = QuantBacktestResult(
    symbol = GoldenParityExpected.SYMBOL,
    barsEvaluated = 177,
    skippedInvalidBars = 3,
    initialCashHao = 1_000_000_000L,
    finalCashHao = 1_770_466L,
    finalShares = 26_600L,
    finalEquityHao = 1_147_166_466L,
    finalEquityYuan = 114_716.6466,
    totalCommissionHao = 791_534L,
    totalCommissionYuan = 79.1534,
    totalReturnPct = 14.7166466,
    maxDrawdownPct = 6.8313697,
    sharpeRatio = 4.5121739,
    winRatePct = 100.0,
    tradeCount = 3,
    trades = emptyList(),
    equityCurve = emptyList(),
    paritySha256 = paritySha256,
)

internal fun sampleSandboxResult(paritySha256: String) = QuantSandboxResult(
    signal = 1.0,
    signalActive = true,
    opsUsed = 11L,
    elapsedMicros = 220L,
    paritySha256 = paritySha256,
)
