package org.mobileagent.v2.app.tool.approval.voice

import java.nio.ByteBuffer
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SpeakerTemplateTest {
    private val model = SpeakerThresholdPolicy.CAMPPLUS_V1

    @Test
    fun normalizesSamplesBeforeAveragingAndExposesOnlyDefensiveCopies() {
        val samples = listOf(floatArrayOf(100f, 0f), floatArrayOf(3f, 4f), floatArrayOf(5f, 0f), floatArrayOf(6f, 8f))
        val template = SpeakerTemplate.enroll(5L, model, samples, minPairwiseCosine = 0.59)!!
        assertArrayEquals(floatArrayOf(0.8944272f, 0.4472136f), template.centroid, 1e-6f)
        assertEquals(4, template.sampleCount)
        assertEquals(2, template.embeddingDim)
        assertEquals(5L, template.templateRevision)
        assertEquals(model, template.model)
        template.centroid.fill(0f)
        samples.forEach { it.fill(0f) }
        assertTrue(template.accepts(floatArrayOf(2f, 1f), 0.99999))
        assertEquals("SpeakerTemplate", template.toString())
    }

    @Test
    fun enrollmentRejectsInconsistentAndInvalidSamples() {
        val valid = floatArrayOf(1f, 0f)
        for (invalid in listOf(
            floatArrayOf(), floatArrayOf(1f), floatArrayOf(0f, 0f), floatArrayOf(Float.NaN, 1f),
            floatArrayOf(Float.POSITIVE_INFINITY, 1f), floatArrayOf(-1f, 0f), floatArrayOf(0f, 1f),
        )) {
            assertNull(SpeakerTemplate.enroll(1L, model, listOf(valid, valid, valid, invalid)))
        }
        assertNull(SpeakerTemplate.enroll(1L, model, listOf(valid)))
        assertNull(SpeakerTemplate.enroll(0L, model, List(4) { valid }))
        assertNull(SpeakerTemplate.enroll(1L, model.copy(modelSha256 = "bad"), List(4) { valid }))
        assertNull(SpeakerTemplate.enroll(1L, model, List(4) { valid }, minPairwiseCosine = Double.NaN))
        assertNull(SpeakerTemplate.enroll(1L, model, List(4) { FloatArray(2_049) { 1f } }))
    }

    @Test
    fun comparesCosineAtTheInclusiveBoundaryAndRejectsBadEmbeddings() {
        val template = template()
        val same = floatArrayOf(1f, 0f)
        val orthogonal = floatArrayOf(0f, 1f)
        assertTrue(template.accepts(same, 1.0))
        assertTrue(template.accepts(orthogonal, 0.0))
        assertFalse(template.accepts(orthogonal, Math.nextUp(0.0)))
        assertFalse(template.accepts(floatArrayOf(-1f, 0f), 0.0))
        assertTrue(template.accepts(floatArrayOf(3f, 4f), 0.5999))
        assertFalse(template.accepts(floatArrayOf(3f, 4f), 0.6001))
        assertTrue(template.accepts(floatArrayOf(Float.MAX_VALUE, 0f), 1.0))
        assertTrue(template.accepts(floatArrayOf(Float.MIN_VALUE, 0f), 1.0))
        assertFalse(template.accepts(same, Double.NaN))
        for (invalid in listOf(
            floatArrayOf(), floatArrayOf(1f), floatArrayOf(0f, 0f),
            floatArrayOf(Float.NaN, 0f), floatArrayOf(Float.NEGATIVE_INFINITY, 0f),
        )) assertFalse(template.accepts(invalid, 0.0))
    }

    @Test
    fun thresholdPolicyIsVersionedAndBoundToTheExactArtifact() {
        val policy = SpeakerThresholdPolicy()
        assertEquals(1, policy.policyVersion)
        assertEquals(0.58, policy.thresholdFor(model, SpeakerThresholdProfile.STANDARD)!!, 0.0)
        assertEquals(0.65, policy.thresholdFor(model, SpeakerThresholdProfile.STRICT)!!, 0.0)
        assertNull(policy.thresholdFor(model.copy(modelId = "another"), SpeakerThresholdProfile.STANDARD))
        assertNull(policy.thresholdFor(model.copy(modelVersion = "v2"), SpeakerThresholdProfile.STRICT))
        assertNull(policy.thresholdFor(model.copy(modelSha256 = "f".repeat(64)), SpeakerThresholdProfile.STANDARD))
        val calibrated = SpeakerThresholdPolicy(policyVersion = 2, standard = 0.61, strict = 0.72)
        assertEquals(0.61, calibrated.thresholdFor(model, SpeakerThresholdProfile.STANDARD)!!, 0.0)
        assertEquals(0.72, calibrated.thresholdFor(model, SpeakerThresholdProfile.STRICT)!!, 0.0)
        assertNull(SpeakerThresholdPolicy(policyVersion = 0).thresholdFor(model, SpeakerThresholdProfile.STANDARD))
        assertNull(SpeakerThresholdPolicy(standard = Double.NaN).thresholdFor(model, SpeakerThresholdProfile.STANDARD))
        assertNull(SpeakerThresholdPolicy(standard = 0.9).thresholdFor(model, SpeakerThresholdProfile.STRICT))
    }

    @Test
    fun binaryCodecRoundTripsAndRejectsTruncationOrOversize() {
        val template = template()
        val encoded = SpeakerTemplateCodec.encode(template)
        val decoded = SpeakerTemplateCodec.decode(encoded)!!
        assertEquals(SpeakerTemplate.SCHEMA_VERSION, decoded.schemaVersion)
        assertEquals(template.templateRevision, decoded.templateRevision)
        assertEquals(template.model, decoded.model)
        assertEquals(template.sampleCount, decoded.sampleCount)
        assertEquals(template.embeddingDim, decoded.embeddingDim)
        assertTrue(template.centroid.contentEquals(decoded.centroid))
        for (size in 0 until encoded.size) assertNull(SpeakerTemplateCodec.decode(encoded.copyOf(size)))
        assertNull(SpeakerTemplateCodec.decode(encoded + 0.toByte()))
        assertNull(SpeakerTemplateCodec.decode(ByteArray(SpeakerTemplateCodec.MAX_ENCODED_BYTES + 1)))

        val maximum = SpeakerTemplate.enroll(
            Long.MAX_VALUE,
            model.copy(modelId = "m".repeat(96), modelVersion = "v".repeat(96)),
            List(16) { FloatArray(2_048) { 1f } },
            expectedSampleCount = 16,
        )!!
        val largest = SpeakerTemplateCodec.encode(maximum)
        assertEquals(SpeakerTemplateCodec.MAX_ENCODED_BYTES, largest.size)
        assertEquals(2_048, SpeakerTemplateCodec.decode(largest)!!.embeddingDim)
    }

    @Test
    fun binaryCodecRejectsTamperedHeaderBoundsMetadataAndInvalidFloats() {
        val encoded = SpeakerTemplateCodec.encode(template())
        fun corruptInt(offset: Int, value: Int): ByteArray =
            encoded.copyOf().also { ByteBuffer.wrap(it).putInt(offset, value) }

        assertNull(SpeakerTemplateCodec.decode(corruptInt(0, 0)))
        assertNull(SpeakerTemplateCodec.decode(corruptInt(4, 2)))
        assertNull(SpeakerTemplateCodec.decode(encoded.copyOf().also { ByteBuffer.wrap(it).putLong(8, 0L) }))
        for (dimension in listOf(-1, 0, Int.MAX_VALUE)) {
            assertNull(SpeakerTemplateCodec.decode(corruptInt(16, dimension)))
        }
        for (samples in listOf(0, 1, 17)) assertNull(SpeakerTemplateCodec.decode(corruptInt(20, samples)))
        for (length in listOf(-1, 0, 97, Int.MAX_VALUE)) {
            assertNull(SpeakerTemplateCodec.decode(corruptInt(24, length)))
        }
        assertNull(SpeakerTemplateCodec.decode(encoded.copyOf().also { it[28] = 0 }))
        val floats = encoded.size - 2 * Float.SIZE_BYTES
        assertNull(SpeakerTemplateCodec.decode(encoded.copyOf().also { it[floats - 1] = 'z'.code.toByte() }))
        for (value in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, 2f)) {
            assertNull(SpeakerTemplateCodec.decode(encoded.copyOf().also { ByteBuffer.wrap(it).putFloat(floats, value) }))
        }
    }

    private fun template(): SpeakerTemplate =
        requireNotNull(SpeakerTemplate.enroll(11L, model, List(4) { floatArrayOf(1f, 0f) }))
}
