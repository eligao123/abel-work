package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class LocalModelPackageDigestFailClosedTest {
    private val digest = "a".repeat(64)

    @Test
    fun `blank file artifact digest never matches`() {
        val artifact = LocalModelFileArtifact(
            fileName = "model.onnx",
            sizeBytes = 1L,
            sha256 = "",
        )
        assertFalse(artifact.matchesDigest(digest))
        assertTrue(artifact.copy(sha256 = digest).matchesDigest(digest.uppercase()))
    }

    @Test
    fun `blank package digest never matches`() {
        val item = LocalModelPackageItem(
            modelId = "bge-small-zh-v1.5-int8",
            category = LocalModelCategory.EMBEDDING,
            displayName = "BGE Small ZH v1.5 INT8",
            quantization = "INT8",
            sizeBytes = 0L,
            sha256 = "",
            downloadUrls = emptyList(),
            entryFiles = listOf("model_quantized.onnx", "vocab.txt"),
        )
        assertFalse(item.matchesDigest(digest))
        assertTrue(item.copy(sha256 = digest).matchesDigest(digest))
    }
}
