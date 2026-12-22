package org.mobileagent.v2.app.tool.approval.voice

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

data class SpeakerModelIdentity(val modelId: String, val modelVersion: String, val modelSha256: String) {
    internal fun isValid(): Boolean = modelId.isVoiceModelLabel() &&
        modelVersion.isVoiceModelLabel() && modelSha256.isVoiceSha256()
}

class SpeakerTemplate private constructor(
    val templateRevision: Long,
    val model: SpeakerModelIdentity,
    val sampleCount: Int,
    private val vector: FloatArray,
) {
    val schemaVersion: Int get() = SCHEMA_VERSION
    val modelId: String get() = model.modelId
    val modelVersion: String get() = model.modelVersion
    val modelSha256: String get() = model.modelSha256
    val embeddingDim: Int get() = vector.size
    val centroid: FloatArray get() = vector.copyOf()

    fun accepts(embedding: FloatArray, threshold: Double): Boolean =
        evaluate(embedding, threshold) == SpeakerMatch.MATCH

    internal fun evaluate(embedding: FloatArray, threshold: Double): SpeakerMatch {
        if (threshold !in 0.0..1.0) return SpeakerMatch.INVALID
        val similarity = cosine(vector, embedding) ?: return SpeakerMatch.INVALID
        return if (similarity >= threshold) SpeakerMatch.MATCH else SpeakerMatch.MISMATCH
    }

    internal fun encodeVector(output: ByteBuffer) {
        vector.forEach { output.putFloat(it) }
    }

    override fun toString(): String = "SpeakerTemplate"

    companion object {
        const val SCHEMA_VERSION: Int = 1
        const val ENROLLMENT_SAMPLE_COUNT: Int = 4
        const val DEFAULT_MIN_PAIRWISE_COSINE: Double = 0.60
        internal const val MAX_DIM: Int = 2_048
        internal const val MAX_SAMPLE_COUNT: Int = 16
        private const val UNIT_NORM_TOLERANCE: Double = 1e-5

        fun enroll(
            templateRevision: Long,
            model: SpeakerModelIdentity,
            embeddings: List<FloatArray>,
            expectedSampleCount: Int = ENROLLMENT_SAMPLE_COUNT,
            minPairwiseCosine: Double = DEFAULT_MIN_PAIRWISE_COSINE,
        ): SpeakerTemplate? {
            if (templateRevision <= 0L || !model.isValid() || expectedSampleCount !in 2..MAX_SAMPLE_COUNT ||
                embeddings.size != expectedSampleCount || minPairwiseCosine !in 0.0..1.0
            ) return null
            val dimension = embeddings.first().size
            if (dimension !in 1..MAX_DIM) return null
            val normalized = ArrayList<FloatArray>(expectedSampleCount)
            val sum = DoubleArray(dimension)
            val mean = FloatArray(dimension)
            try {
                for (embedding in embeddings) {
                    if (embedding.size != dimension) return null
                    val current = normalize(embedding) ?: return null
                    normalized.add(current)
                    for (index in 0 until normalized.lastIndex) {
                        if ((cosine(normalized[index], current) ?: return null) < minPairwiseCosine) return null
                    }
                    for (index in current.indices) sum[index] += current[index].toDouble()
                }
                for (index in sum.indices) mean[index] = (sum[index] / expectedSampleCount).toFloat()
                val centroid = normalize(mean) ?: return null
                return SpeakerTemplate(templateRevision, model, expectedSampleCount, centroid)
            } finally {
                normalized.forEach { it.fill(0f) }
                sum.fill(0.0)
                mean.fill(0f)
            }
        }

        /** The codec transfers exclusive ownership of the decoded vector. */
        internal fun restore(
            revision: Long,
            model: SpeakerModelIdentity,
            samples: Int,
            centroid: FloatArray,
        ): SpeakerTemplate? {
            val norm = vectorNorm(centroid) ?: return null
            if (revision <= 0L || !model.isValid() || samples !in 2..MAX_SAMPLE_COUNT ||
                abs(norm - 1.0) > UNIT_NORM_TOLERANCE
            ) return null
            return SpeakerTemplate(revision, model, samples, centroid)
        }
    }
}

object SpeakerTemplateCodec {
    private const val MAGIC: Int = 0x53565450
    private const val HEADER_BYTES: Int = 24
    private const val SHA_BYTES: Int = 64
    const val MAX_ENCODED_BYTES: Int =
        HEADER_BYTES + SHA_BYTES + 2 * (Int.SIZE_BYTES + MAX_VOICE_MODEL_LABEL_BYTES) +
            Float.SIZE_BYTES * SpeakerTemplate.MAX_DIM

    /** Plaintext in memory. The caller encrypts this buffer and clears it after use. */
    fun encode(template: SpeakerTemplate): ByteArray {
        val modelId = template.modelId.toByteArray(Charsets.US_ASCII)
        val modelVersion = template.modelVersion.toByteArray(Charsets.US_ASCII)
        val size = HEADER_BYTES + SHA_BYTES + 2 * Int.SIZE_BYTES + modelId.size + modelVersion.size +
            template.embeddingDim * Float.SIZE_BYTES
        val output = ByteBuffer.allocate(size)
        output.putInt(MAGIC)
        output.putInt(template.schemaVersion)
        output.putLong(template.templateRevision)
        output.putInt(template.embeddingDim)
        output.putInt(template.sampleCount)
        output.putInt(modelId.size).put(modelId)
        output.putInt(modelVersion.size).put(modelVersion)
        output.put(template.modelSha256.toByteArray(Charsets.US_ASCII))
        template.encodeVector(output)
        return output.array()
    }

    fun decode(encoded: ByteArray): SpeakerTemplate? {
        if (encoded.size !in HEADER_BYTES..MAX_ENCODED_BYTES) return null
        val input = ByteBuffer.wrap(encoded)
        if (input.int != MAGIC || input.int != SpeakerTemplate.SCHEMA_VERSION) return null
        val revision = input.long
        val dimension = input.int
        val samples = input.int
        if (revision <= 0L || dimension !in 1..SpeakerTemplate.MAX_DIM ||
            samples !in 2..SpeakerTemplate.MAX_SAMPLE_COUNT
        ) return null
        val modelId = readLabel(input) ?: return null
        val modelVersion = readLabel(input) ?: return null
        if (input.remaining() != SHA_BYTES + dimension * Float.SIZE_BYTES) return null
        val shaBytes = ByteArray(SHA_BYTES).also { input.get(it) }
        val model = SpeakerModelIdentity(modelId, modelVersion, shaBytes.toString(Charsets.US_ASCII))
        if (!model.isValid()) return null
        val centroid = FloatArray(dimension) { input.float }
        return SpeakerTemplate.restore(revision, model, samples, centroid) ?: run {
            centroid.fill(0f)
            null
        }
    }

    private fun readLabel(input: ByteBuffer): String? {
        if (input.remaining() < Int.SIZE_BYTES) return null
        val length = input.int
        if (length !in 1..MAX_VOICE_MODEL_LABEL_BYTES || length > input.remaining()) return null
        val bytes = ByteArray(length).also { input.get(it) }
        return bytes.toString(Charsets.US_ASCII).takeIf { it.isVoiceModelLabel() }
    }
}

enum class SpeakerThresholdProfile { STANDARD, STRICT }

internal enum class SpeakerMatch { MATCH, MISMATCH, INVALID }

class SpeakerThresholdPolicy(
    private val model: SpeakerModelIdentity = CAMPPLUS_V1,
    val policyVersion: Int = 1,
    private val standard: Double = 0.58,
    private val strict: Double = 0.65,
) {
    fun thresholdFor(candidate: SpeakerModelIdentity, profile: SpeakerThresholdProfile): Double? {
        if (policyVersion <= 0 || !model.isValid() || candidate != model ||
            standard !in 0.0..1.0 || strict !in standard..1.0
        ) return null
        return when (profile) {
            SpeakerThresholdProfile.STANDARD -> standard
            SpeakerThresholdProfile.STRICT -> strict
        }
    }

    companion object {
        val CAMPPLUS_V1: SpeakerModelIdentity = SpeakerModelIdentity(
            modelId = "campplus-zh-16k-v1",
            modelVersion = "v1",
            modelSha256 = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
        )

        val CAMPPLUS_ZH_LITE: SpeakerModelIdentity = SpeakerModelIdentity(
            modelId = "campp-zh-lite",
            modelVersion = "v1",
            modelSha256 = "e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25",
        )

        fun forModel(identity: SpeakerModelIdentity): SpeakerThresholdPolicy = SpeakerThresholdPolicy(
            model = identity,
            policyVersion = 1,
            standard = 0.58,
            strict = 0.65,
        )
    }
}

private const val MAX_VOICE_MODEL_LABEL_BYTES: Int = 96

private fun String.isVoiceModelLabel(): Boolean = length in 1..MAX_VOICE_MODEL_LABEL_BYTES &&
    all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' || it == '.' }

private fun vectorNorm(vector: FloatArray): Double? {
    if (vector.size !in 1..SpeakerTemplate.MAX_DIM) return null
    var sum = 0.0
    for (element in vector) {
        if (!element.isFinite()) return null
        val value = element.toDouble()
        sum += value * value
    }
    return if (sum > 0.0) sqrt(sum) else null
}

private fun normalize(vector: FloatArray): FloatArray? {
    val norm = vectorNorm(vector) ?: return null
    return FloatArray(vector.size) { (vector[it] / norm).toFloat() }
}

private fun cosine(left: FloatArray, right: FloatArray): Double? {
    if (left.size != right.size) return null
    val leftNorm = vectorNorm(left) ?: return null
    val rightNorm = vectorNorm(right) ?: return null
    var dot = 0.0
    for (index in left.indices) dot += left[index].toDouble() * right[index].toDouble()
    return (dot / (leftNorm * rightNorm)).coerceIn(-1.0, 1.0)
}
