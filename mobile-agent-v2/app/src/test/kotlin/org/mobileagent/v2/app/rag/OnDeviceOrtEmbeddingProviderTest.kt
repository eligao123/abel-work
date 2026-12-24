package org.mobileagent.v2.app.rag

import java.io.File
import java.nio.file.Path
import kotlin.math.sqrt
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.model.InstalledEmbeddingModelFiles

class OnDeviceOrtEmbeddingProviderTest {
    private val vocabTokens = listOf(
        "[PAD]", "[UNK]", "[CLS]", "[SEP]",
        "中", "文", "检", "索", "hello", "query", ":", ",", "!",
    )

    private fun writeVocab(dir: File, tokens: List<String> = vocabTokens): File =
        File(dir, "vocab.txt").apply { writeText(tokens.joinToString("\n") + "\n") }

    private fun writeModel(dir: File): File =
        File(dir, "model_quantized.onnx").apply { writeBytes("model-fixture".toByteArray()) }

    private fun files(dir: File, vocab: File = writeVocab(dir), model: File = writeModel(dir), dimension: Int = 512, maxSequenceLength: Int = 512, poolingMode: Int = 0): InstalledEmbeddingModelFiles =
        InstalledEmbeddingModelFiles(
            modelId = OnDeviceOrtEmbeddingProvider.DEFAULT_MODEL_ID,
            modelFile = model,
            vocabFile = vocab,
            dimension = dimension,
            maxSequenceLength = maxSequenceLength,
            poolingMode = poolingMode,
            totalBytes = model.length() + vocab.length(),
        )

    @Test
    fun `provider exposes offline metadata and initializes lazily on first non-empty batch`(@TempDir tempDir: Path) {
        val native = FakeNativeApi()
        val modelFiles = files(tempDir.toFile())
        var resolverCalls = 0
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { resolverCalls += 1; modelFiles },
            intraThreads = 2,
        )
        assertTrue(provider.isOffline)
        assertEquals("on_device_ort", provider.providerId)
        assertEquals("bge-small-zh-v1.5-int8", provider.modelId)
        assertEquals(512, provider.dim)
        assertEquals(8000, provider.maxChars)
        assertFalse(provider.isSessionInitialized)
        assertEquals(0, resolverCalls)

        val empty = provider.embedBatch(emptyList())
        assertTrue(empty is EmbeddingResult.Success)
        assertEquals(0, (empty as EmbeddingResult.Success).vectors.size)
        assertEquals(512, empty.dim)
        assertEquals(0, native.createCalls)
        assertFalse(provider.isSessionInitialized)

        val first = provider.embedBatch(listOf("中文检索"))
        val success = first as EmbeddingResult.Success
        assertEquals(1, success.vectors.size)
        assertEquals(512, success.dim)
        assertEquals(1, native.createCalls)
        assertEquals(modelFiles.modelFile.absolutePath, native.createdPaths.single())
        assertEquals(2, native.createdThreads.single())
        assertTrue(provider.isSessionInitialized)
        assertEquals(1, resolverCalls)
    }

    @Test
    fun `end to end tokenizer and native embed returns normalized vectors and reuses session until close`(@TempDir tempDir: Path) {
        val native = FakeNativeApi()
        val modelFiles = files(tempDir.toFile())
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { modelFiles },
        )
        val result = provider.embedBatch(listOf("中文检索", "Hello, world!"))
        val success = result as EmbeddingResult.Success
        assertEquals(2, success.vectors.size)
        assertEquals(512, success.dim)
        for (vector in success.vectors) {
            assertEquals(512, vector.size)
            assertEquals(1.0, vectorNorm(vector), 1e-4)
        }
        assertEquals(0.6f, success.vectors[0][0], 1e-4f)
        assertEquals(0.8f, success.vectors[0][1], 1e-4f)
        assertEquals(1, native.createCalls)
        assertEquals(2, native.embedInputs.size)
        val firstCall = native.embedInputs[0]
        assertEquals(100L, firstCall.handle)
        assertEquals(
            listOf(2L, 4L, 5L, 6L, 7L, 3L),
            firstCall.inputIds.toList(),
        )
        assertTrue(firstCall.attentionMask.all { it == 1L })
        assertTrue(firstCall.tokenTypeIds!!.all { it == 0L })
        assertEquals(NativeOrtEmbedderSession.POOLING_CLS, firstCall.poolingMode)

        val second = provider.embedBatch(listOf("文")) as EmbeddingResult.Success
        assertEquals(1, second.vectors.size)
        assertEquals(1, native.createCalls)
        assertEquals(3, native.embedInputs.size)

        provider.close()
        assertFalse(provider.isSessionInitialized)
        assertEquals(1, native.closeCalls)
        assertEquals(listOf(100L), native.closedHandles)
        provider.close()
        assertEquals(1, native.closeCalls)

        val afterReopen = provider.embedBatch(listOf("中")) as EmbeddingResult.Success
        assertEquals(1, afterReopen.vectors.size)
        assertEquals(2, native.createCalls)
        assertEquals(101L, native.embedInputs.last().handle)
        provider.close()
        assertEquals(2, native.closeCalls)
    }

    @Test
    fun `query prefix produces same input ids as explicit prefixed text`(@TempDir tempDir: Path) {
        val native = FakeNativeApi()
        val modelFiles = files(tempDir.toFile())
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { modelFiles },
            queryInstruction = "query: ",
        )
        assertTrue(provider.embedQuery("hello") is EmbeddingResult.Success)
        assertTrue(provider.embedBatch(listOf("query: hello")) is EmbeddingResult.Success)
        assertEquals(2, native.embedInputs.size)
        assertEquals(native.embedInputs[0].inputIds.toList(), native.embedInputs[1].inputIds.toList())
        assertEquals(5, native.embedInputs[0].inputIds.size)
    }

    @Test
    fun `same length vocab and model overwritten with advanced lastModified reloads tokenizer and session`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val baseTs = 1_700_000_000_000L
        val originalTokens = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "中", "文", "hello")
        val vocab = writeVocab(dir, originalTokens)
        val model = writeModel(dir)
        assertTrue(vocab.setLastModified(baseTs))
        assertTrue(model.setLastModified(baseTs))
        val modelFiles = files(dir, vocab = vocab, model = model)
        val native = FakeNativeApi()
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { modelFiles },
        )

        assertTrue(provider.embedBatch(listOf("中")) is EmbeddingResult.Success)
        assertEquals(1, native.createCalls)
        assertEquals(listOf(2L, 4L, 3L), native.embedInputs[0].inputIds.toList())

        val originalBytes = vocab.readBytes()
        val swappedTokens = listOf("[PAD]", "[UNK]", "[CLS]", "[SEP]", "文", "中", "hello")
        val swappedBytes = (swappedTokens.joinToString("\n") + "\n").toByteArray()
        assertEquals(originalBytes.size, swappedBytes.size)
        vocab.writeBytes(swappedBytes)
        assertTrue(vocab.setLastModified(baseTs + 60_000L))
        assertEquals(swappedBytes.size.toLong(), vocab.length())

        assertTrue(provider.embedBatch(listOf("中")) is EmbeddingResult.Success)
        assertEquals(2, native.createCalls)
        assertEquals(1, native.closeCalls)
        assertEquals(listOf(100L), native.closedHandles)
        assertEquals(2, native.embedInputs.size)
        assertEquals(listOf(2L, 5L, 3L), native.embedInputs[1].inputIds.toList())

        val originalModelBytes = model.readBytes()
        val replacementModelBytes = "model-fixturX".toByteArray()
        assertEquals(originalModelBytes.size, replacementModelBytes.size)
        model.writeBytes(replacementModelBytes)
        assertTrue(model.setLastModified(baseTs + 120_000L))
        assertEquals(replacementModelBytes.size.toLong(), model.length())

        assertTrue(provider.embedBatch(listOf("中")) is EmbeddingResult.Success)
        assertEquals(3, native.createCalls)
        assertEquals(2, native.closeCalls)
        assertEquals(listOf(100L, 101L), native.closedHandles)
        assertEquals(listOf(2L, 5L, 3L), native.embedInputs[2].inputIds.toList())
        provider.close()
    }

    @Test
    fun `missing or deleted model files fail closed without creating session`(@TempDir tempDir: Path) {
        val native = FakeNativeApi()
        var modelFiles: InstalledEmbeddingModelFiles? = null
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { modelFiles },
        )
        val missing = provider.embedBatch(listOf("中文"))
        assertTrue(missing is EmbeddingResult.Unavailable)
        assertEquals("local_model_not_installed", (missing as EmbeddingResult.Unavailable).reason)
        assertEquals(0, native.createCalls)
        assertEquals(0, native.embedInputs.size)

        val dir = tempDir.toFile()
        val vocab = writeVocab(dir)
        val model = writeModel(dir)
        modelFiles = files(dir, vocab = vocab, model = model)
        assertTrue(provider.embedBatch(listOf("中")) is EmbeddingResult.Success)
        assertEquals(1, native.createCalls)
        assertTrue(vocab.delete())
        val deleted = provider.embedBatch(listOf("中"))
        assertTrue(deleted is EmbeddingResult.Unavailable)
        assertEquals("local_model_not_installed", (deleted as EmbeddingResult.Unavailable).reason)
        assertEquals(1, native.closeCalls)
        assertFalse(provider.isSessionInitialized)
    }

    @Test
    fun `corrupt vocab fails closed before native session creation`(@TempDir tempDir: Path) {
        val native = FakeNativeApi()
        val dir = tempDir.toFile()
        val badVocab = writeVocab(dir, vocabTokens.filterNot { it == "[SEP]" })
        val modelFiles = files(dir, vocab = badVocab)
        val provider = OnDeviceOrtEmbeddingProvider(
            nativeApi = native,
            modelFilesResolver = { modelFiles },
        )
        val result = provider.embedBatch(listOf("中文"))
        assertTrue(result is EmbeddingResult.Failed)
        assertEquals("invalid_vocab", (result as EmbeddingResult.Failed).reason)
        assertEquals(0, native.createCalls)
        assertFalse(provider.isSessionInitialized)
    }

    @Test
    fun `native library and session exceptions fail closed`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val modelFiles = files(dir)

        val linkNative = FakeNativeApi(createFailure = UnsatisfiedLinkError("missing onnxruntime"))
        val linkProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = linkNative,
            modelFilesResolver = { modelFiles },
        )
        val linkResult = linkProvider.embedBatch(listOf("中"))
        assertTrue(linkResult is EmbeddingResult.Unavailable)
        assertEquals("native_runtime_unavailable", (linkResult as EmbeddingResult.Unavailable).reason)

        val crashNative = FakeNativeApi(createFailure = RuntimeException("session boom"))
        val crashProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = crashNative,
            modelFilesResolver = { modelFiles },
        )
        val crashResult = crashProvider.embedBatch(listOf("中"))
        assertTrue(crashResult is EmbeddingResult.Failed)
        assertEquals("session_create_failed", (crashResult as EmbeddingResult.Failed).reason)

        val embedNative = FakeNativeApi(embedFailure = IllegalStateException("jni embed boom"))
        val embedProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = embedNative,
            modelFilesResolver = { modelFiles },
        )
        val embedResult = embedProvider.embedBatch(listOf("中"))
        assertTrue(embedResult is EmbeddingResult.Failed)
        assertEquals("local_inference_failed", (embedResult as EmbeddingResult.Failed).reason)
    }

    @Test
    fun `dimension mismatch and invalid vectors are rejected`(@TempDir tempDir: Path) {
        val dir = tempDir.toFile()
        val modelFiles = files(dir)

        val wrongDimNative = FakeNativeApi(vector = FloatArray(511) { 1f })
        val wrongDimProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = wrongDimNative,
            modelFilesResolver = { modelFiles },
        )
        val wrongDim = wrongDimProvider.embedBatch(listOf("中"))
        assertTrue(wrongDim is EmbeddingResult.Failed)
        assertEquals("dimension_mismatch", (wrongDim as EmbeddingResult.Failed).reason)

        val zeroNative = FakeNativeApi(vector = FloatArray(512) { 0f })
        val zeroProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = zeroNative,
            modelFilesResolver = { modelFiles },
        )
        val zero = zeroProvider.embedBatch(listOf("中"))
        assertTrue(zero is EmbeddingResult.Failed)
        assertEquals("invalid_vector", (zero as EmbeddingResult.Failed).reason)

        val nanNative = FakeNativeApi(vector = FloatArray(512).also { it[0] = Float.NaN })
        val nanProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = nanNative,
            modelFilesResolver = { modelFiles },
        )
        assertTrue(nanProvider.embedBatch(listOf("中")) is EmbeddingResult.Failed)

        val infNative = FakeNativeApi(vector = FloatArray(512).also { it[0] = Float.POSITIVE_INFINITY })
        val infProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = infNative,
            modelFilesResolver = { modelFiles },
        )
        assertTrue(infProvider.embedBatch(listOf("中")) is EmbeddingResult.Failed)

        val descriptorMismatch = files(dir, dimension = 768)
        val mismatchNative = FakeNativeApi()
        val mismatchProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = mismatchNative,
            modelFilesResolver = { descriptorMismatch },
            dim = 512,
        )
        val mismatch = mismatchProvider.embedBatch(listOf("中"))
        assertTrue(mismatch is EmbeddingResult.Failed)
        assertEquals("dimension_mismatch", (mismatch as EmbeddingResult.Failed).reason)
        assertEquals(0, mismatchNative.createCalls)

        val badConfig = files(dir, maxSequenceLength = 1)
        val configNative = FakeNativeApi()
        val configProvider = OnDeviceOrtEmbeddingProvider(
            nativeApi = configNative,
            modelFilesResolver = { badConfig },
        )
        val invalidConfig = configProvider.embedBatch(listOf("中"))
        assertTrue(invalidConfig is EmbeddingResult.Failed)
        assertEquals("invalid_model_config", (invalidConfig as EmbeddingResult.Failed).reason)
        assertEquals(0, configNative.createCalls)
    }

    private fun vectorNorm(vector: FloatArray): Double {
        var sum = 0.0
        for (value in vector) sum += value.toDouble() * value.toDouble()
        return sqrt(sum)
    }

    private data class EmbedCall(
        val handle: Long,
        val inputIds: LongArray,
        val attentionMask: LongArray,
        val tokenTypeIds: LongArray?,
        val poolingMode: Int,
    )

    private class FakeNativeApi(
        var vector: FloatArray = FloatArray(512) { index -> if (index == 0) 3f else if (index == 1) 4f else 0f },
        var createFailure: Throwable? = null,
        var embedFailure: Throwable? = null,
    ) : OrtEmbedderNativeApi {
        var probeCalls = 0
        var createCalls = 0
        var closeCalls = 0
        var nextHandle = 100L
        val createdPaths = mutableListOf<String>()
        val createdThreads = mutableListOf<Int>()
        val embedInputs = mutableListOf<EmbedCall>()
        val closedHandles = mutableListOf<Long>()

        override fun probeRuntime(): String {
            probeCalls += 1
            return "ok"
        }

        override fun createSession(modelPath: String, intraThreads: Int): Long {
            createCalls += 1
            createFailure?.let { throw it }
            createdPaths.add(modelPath)
            createdThreads.add(intraThreads)
            return nextHandle++
        }

        override fun embed(
            handle: Long,
            inputIds: LongArray,
            attentionMask: LongArray,
            tokenTypeIds: LongArray?,
            poolingMode: Int,
        ): FloatArray {
            embedInputs.add(
                EmbedCall(
                    handle = handle,
                    inputIds = inputIds.copyOf(),
                    attentionMask = attentionMask.copyOf(),
                    tokenTypeIds = tokenTypeIds?.copyOf(),
                    poolingMode = poolingMode,
                ),
            )
            embedFailure?.let { throw it }
            return vector.copyOf()
        }

        override fun closeSession(handle: Long) {
            closeCalls += 1
            closedHandles.add(handle)
        }
    }
}
