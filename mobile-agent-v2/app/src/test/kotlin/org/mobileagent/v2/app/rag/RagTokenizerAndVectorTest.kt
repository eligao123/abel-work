package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RagTokenizerAndVectorTest {

    @Test
    fun cjkTokenizerEmitsUnigramsAndAdjacentBigramsWithAsciiLowercase() {
        assertEquals("混 合 检 索 混合 合检 检索", CjkTokenizer.tokenize("混合检索"))
        val tokens = CjkTokenizer.tokenizeTokens("APIv2 混合检索 2026")
        assertEquals(listOf("apiv2", "混", "合", "检", "索", "混合", "合检", "检索", "2026"), tokens)
        assertEquals("哈 哈哈", CjkTokenizer.tokenize("哈哈哈哈哈"))
        assertEquals(listOf("混", "合", "检"), CjkTokenizer.tokenizeTokens("混合检索", maxTokens = 3))
        assertTrue(CjkTokenizer.tokenizeTokens("，。！？").isEmpty())
    }

    @Test
    fun l2NormalizeHandlesZeroVectorAndRejectsNonFiniteValues() {
        val normalized = l2Normalize(floatArrayOf(3f, 4f))
        assertEquals(0.6f, normalized[0], 1e-6f)
        assertEquals(0.8f, normalized[1], 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 0f), l2Normalize(floatArrayOf(0f, 0f)), 0f)
        assertThrows(IllegalArgumentException::class.java) {
            l2Normalize(floatArrayOf(1f, Float.NaN))
        }
        assertThrows(IllegalArgumentException::class.java) {
            l2Normalize(floatArrayOf(Float.POSITIVE_INFINITY, 1f))
        }
    }

    @Test
    fun float32LittleEndianRoundTripAndCorruptedBlobRejection() {
        val vector = floatArrayOf(1.5f, -2.25f, 0f, 0.125f)
        val bytes = encodeFloat32LE(vector)
        assertEquals(16, bytes.size)
        assertEquals(0x3f, bytes[3].toInt() and 0xFF)
        assertEquals(0x00, bytes[4].toInt() and 0xFF)
        assertEquals(0xc0, bytes[7].toInt() and 0xFF)
        val decoded = decodeFloat32LE(bytes, 4)
        assertNotNull(decoded)
        assertArrayEquals(vector, decoded, 0f)

        assertNull(decodeFloat32LE(bytes, 3))
        assertNull(decodeFloat32LE(ByteArray(15), 4))
        assertNull(decodeFloat32LE(ByteArray(0), 0))
        assertNull(decodeFloat32LE(ByteArray(3), 1))

        val nanBlob = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .putFloat(Float.NaN)
            .putFloat(1f)
            .array()
        assertNull(decodeFloat32LE(nanBlob, 2))
    }

    @Test
    fun dotProductIsSafeForMismatchedAndNonFiniteInputs() {
        assertEquals(11f, dotProduct(floatArrayOf(1f, 2f), floatArrayOf(3f, 4f)), 1e-5f)
        assertEquals(0f, dotProduct(floatArrayOf(1f, 2f), floatArrayOf(3f)), 0f)
        assertEquals(0f, dotProduct(floatArrayOf(1f, Float.NaN), floatArrayOf(3f, 4f)), 0f)
        assertEquals(0f, dotProduct(floatArrayOf(1f, Float.POSITIVE_INFINITY), floatArrayOf(3f, 4f)), 0f)
    }

    @Test
    fun rrfFuseIsDeterministicWithChunkKeyTieBreakAndEngineAttribution() {
        val fused = rrfFuse(
            bm25Ranked = listOf("b", "a"),
            vecRanked = listOf("a", "b"),
            k = 60,
            topK = 10,
        )
        assertEquals(listOf("a", "b"), fused.map { it.chunkKey })
        assertEquals(1.0 / 61.0 + 1.0 / 62.0, fused[0].score, 1e-12)
        assertEquals(1.0 / 61.0 + 1.0 / 62.0, fused[1].score, 1e-12)
        assertTrue(fused.all { it.engine == RagEngine.HYBRID })

        val attributed = rrfFuse(
            bm25Ranked = listOf("y", "x"),
            vecRanked = listOf("z"),
            k = 60,
            topK = 3,
        )
        assertEquals(3, attributed.size)
        assertEquals(listOf("y", "z", "x"), attributed.map { it.chunkKey })
        assertEquals(RagEngine.FTS5, attributed[0].engine)
        assertEquals(RagEngine.VECTOR, attributed[1].engine)
        assertEquals(RagEngine.FTS5, attributed[2].engine)
        val full = rrfFuse(listOf("y", "x"), listOf("z"), k = 0, topK = 10)
        assertEquals(RagEngine.VECTOR, full.first { it.chunkKey == "z" }.engine)
        assertEquals(1.0, full.first { it.chunkKey == "z" }.score, 1e-12)

        val lexicalFallback = rrfFuse(
            bm25Ranked = listOf("k"),
            vecRanked = emptyList(),
            lexicalEngine = RagEngine.FALLBACK_LIKE,
        )
        assertEquals(RagEngine.FALLBACK_LIKE, lexicalFallback.single().engine)
        assertTrue(rrfFuse(listOf("a"), listOf("b"), topK = 0).isEmpty())
        assertEquals(listOf("a"), rrfFuse(listOf("a", "a", "a"), listOf("a")).map { it.chunkKey })
    }

    @Test
    fun embeddingConfigDefaultsAndClampingAreApplied() {
        val defaults = EmbeddingConfig(enabled = true, baseUrl = "https://example.invalid/v1", model = "m")
        assertEquals(8000, defaults.timeoutMs)
        assertEquals(16, defaults.maxBatchSize)
        assertEquals(8000, defaults.effectiveTimeoutMs)
        assertEquals(16, defaults.effectiveMaxBatchSize)

        val low = EmbeddingConfig(timeoutMs = 5, maxBatchSize = 0)
        assertEquals(1000, low.effectiveTimeoutMs)
        assertEquals(1, low.effectiveMaxBatchSize)
        val high = EmbeddingConfig(timeoutMs = 99_999, maxBatchSize = 999)
        assertEquals(30_000, high.effectiveTimeoutMs)
        assertEquals(64, high.effectiveMaxBatchSize)
        assertEquals(30_000, high.normalized().timeoutMs)
        assertEquals(64, high.normalized().maxBatchSize)

        val fakeKey = "local" + "-secret-" + "12345678"
        val config = EmbeddingConfig(apiKey = fakeKey)
        assertFalse(config.toString().contains(fakeKey))
        assertTrue(config.toString().contains("apiKey=***"))
    }
}
