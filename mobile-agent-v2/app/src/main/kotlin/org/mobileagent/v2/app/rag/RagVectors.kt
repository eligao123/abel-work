package org.mobileagent.v2.app.rag

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

const val RRF_DEFAULT_K = 60
const val RRF_DEFAULT_TOP_K = 10

data class RrfItem(
    val chunkKey: String,
    val score: Double,
    val engine: RagEngine,
)

fun l2Normalize(v: FloatArray): FloatArray = RagVectors.l2Normalize(v)

fun encodeFloat32LE(v: FloatArray): ByteArray = RagVectors.encodeFloat32LE(v)

fun decodeFloat32LE(bytes: ByteArray, dim: Int): FloatArray? = RagVectors.decodeFloat32LE(bytes, dim)

fun dotProduct(a: FloatArray, b: FloatArray): Float = RagVectors.dotProduct(a, b)

fun rrfFuse(
    bm25Ranked: List<String>,
    vecRanked: List<String>,
    k: Int = RRF_DEFAULT_K,
    topK: Int = RRF_DEFAULT_TOP_K,
    lexicalEngine: RagEngine = RagEngine.FTS5,
): List<RrfItem> = RagVectors.rrfFuse(bm25Ranked, vecRanked, k, topK, lexicalEngine)

object RagVectors {
    fun l2Normalize(v: FloatArray): FloatArray {
        var sumSquares = 0.0
        for (value in v) {
            require(value.isFinite()) { "vector contains non-finite value" }
            sumSquares += value.toDouble() * value.toDouble()
        }
        if (sumSquares == 0.0) return FloatArray(v.size)
        val norm = sqrt(sumSquares)
        if (!norm.isFinite() || norm == 0.0) return FloatArray(v.size)
        return FloatArray(v.size) { index -> (v[index] / norm).toFloat() }
    }

    fun encodeFloat32LE(v: FloatArray): ByteArray {
        for (value in v) require(value.isFinite()) { "vector contains non-finite value" }
        val buffer = ByteBuffer.allocate(v.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (value in v) buffer.putFloat(value)
        return buffer.array()
    }

    /**
     * Returns null when dim is invalid, blob length does not equal dim * 4,
     * or the blob decodes to non-finite floats; callers can safely skip it.
     */
    fun decodeFloat32LE(bytes: ByteArray, dim: Int): FloatArray? {
        if (dim <= 0 || bytes.size != dim * 4) return null
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val result = FloatArray(dim)
        for (i in 0 until dim) {
            val value = buffer.float
            if (!value.isFinite()) return null
            result[i] = value
        }
        return result
    }

    fun dotProduct(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var sum = 0.0
        for (i in a.indices) {
            val left = a[i]
            val right = b[i]
            if (!left.isFinite() || !right.isFinite()) return 0f
            sum += left.toDouble() * right.toDouble()
            if (!sum.isFinite()) return 0f
        }
        val result = sum.toFloat()
        return if (result.isFinite()) result else 0f
    }

    fun rrfFuse(
        bm25Ranked: List<String>,
        vecRanked: List<String>,
        k: Int = RRF_DEFAULT_K,
        topK: Int = RRF_DEFAULT_TOP_K,
        lexicalEngine: RagEngine = RagEngine.FTS5,
    ): List<RrfItem> {
        if (topK <= 0) return emptyList()
        val effectiveK = k.coerceAtLeast(0)
        val scores = LinkedHashMap<String, Double>()
        val lexicalKeys = HashSet<String>()
        val vectorKeys = HashSet<String>()
        bm25Ranked.forEachIndexed { index, key ->
            if (key.isBlank() || !lexicalKeys.add(key)) return@forEachIndexed
            val delta = 1.0 / (effectiveK + index + 1).toDouble()
            scores[key] = (scores[key] ?: 0.0) + delta
        }
        vecRanked.forEachIndexed { index, key ->
            if (key.isBlank() || !vectorKeys.add(key)) return@forEachIndexed
            val delta = 1.0 / (effectiveK + index + 1).toDouble()
            scores[key] = (scores[key] ?: 0.0) + delta
        }
        val items = scores.map { (key, score) ->
            val engine = when {
                key in lexicalKeys && key in vectorKeys -> RagEngine.HYBRID
                key in vectorKeys -> RagEngine.VECTOR
                else -> lexicalEngine
            }
            RrfItem(chunkKey = key, score = score, engine = engine)
        }
        return items
            .sortedWith(compareByDescending<RrfItem> { it.score }.thenBy { it.chunkKey })
            .take(topK)
    }
}
