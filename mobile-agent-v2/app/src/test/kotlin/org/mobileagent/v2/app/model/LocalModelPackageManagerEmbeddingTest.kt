package org.mobileagent.v2.app.model

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

class LocalModelPackageManagerEmbeddingTest {
    private val modelId = DefaultLocalModelManifest.MODEL_BGE_SMALL_ZH_V1_5_INT8
    private val modelBytes = "onnx-embedding-fixture-bytes".toByteArray()
    private val vocabBytes = "[PAD]\n[UNK]\n[CLS]\n[SEP]\n中\n文\n".toByteArray()

    @Test
    fun `embedding category is registered and default descriptor avoids fabricated checksums`() {
        assertEquals(LocalModelCategory.EMBEDDING, LocalModelCategory.fromWire("EMBEDDING"))
        assertEquals("embedding", LocalModelCategory.EMBEDDING.dirName)
        val descriptor = requireNotNull(DefaultLocalModelManifest.MANIFEST.find(LocalModelCategory.EMBEDDING, modelId))
        assertNotNull(descriptor)
        assertEquals(512, descriptor.embeddingDim)
        assertEquals(512, descriptor.maxSequenceLength)
        assertEquals("cls", descriptor.poolingMode)
        assertEquals(
            listOf(DefaultLocalModelManifest.EMBEDDING_MODEL_FILE, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE),
            descriptor.entryFiles,
        )
        assertEquals("", descriptor.sha256)
        assertEquals(0L, descriptor.sizeBytes)
        assertEquals(
            setOf(DefaultLocalModelManifest.EMBEDDING_MODEL_FILE, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE),
            descriptor.fileArtifacts.map { it.fileName }.toSet(),
        )
        assertTrue(descriptor.fileArtifacts.all { it.sha256.isBlank() })
        assertTrue(DefaultLocalModelManifest.EMBEDDING_MODELS.contains(descriptor))

        val parsed = LocalModelManifest.parseJson(
            """{"schemaVersion":1,"models":[{"modelId":"custom-embed","category":"EMBEDDING","displayName":"Custom","quantization":"INT8","sizeBytes":0,"sha256":"","downloadUrls":[],"entryFiles":["model_quantized.onnx","vocab.txt"],"embeddingDim":384,"maxSequenceLength":256,"poolingMode":"mean"}]}""",
        )
        val custom = parsed.find(LocalModelCategory.EMBEDDING, "custom-embed")!!
        assertEquals(384, custom.embeddingDim)
        assertEquals(256, custom.maxSequenceLength)
        assertEquals("mean", custom.poolingMode)
    }

    @Test
    fun `valid sha256 local stream installs atomically and resolves ready embedding files`(@TempDir tempDir: File) {
        val zipBytes = buildZip(
            mapOf(
                "nested/${DefaultLocalModelManifest.EMBEDDING_MODEL_FILE}" to modelBytes,
                "nested/${DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE}" to vocabBytes,
            ),
        )
        val item = embeddingItem(sha256 = sha256(zipBytes), sizeBytes = zipBytes.size.toLong())
        var activeIds = ActiveLocalModelIds(voiceprintModelId = "campp-zh-lite", asrModelId = "sensevoice-small-int8")
        var remoteCalls = 0
        val manager = manager(tempDir, item, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            zipBytes
        }

        val installed = manager.downloadAndInstallBlocking(item, autoActivate = true)
        assertEquals(File(tempDir, "models/embedding/$modelId"), installed.directory)
        assertEquals(1, remoteCalls)
        assertEquals("campp-zh-lite", activeIds.voiceprintModelId)
        assertEquals("sensevoice-small-int8", activeIds.asrModelId)
        assertTrue(File(installed.directory, LocalModelPackageManager.METADATA_FILE).isFile)
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
        assertFalse(File(tempDir, "models/embedding/.staging-$modelId").exists())

        val resolvedReady = manager.resolveInstalledEmbeddingModelFiles(modelId)
        assertNotNull(resolvedReady)
        val ready = requireNotNull(resolvedReady)
        assertEquals(modelId, ready.modelId)
        assertEquals(File(installed.directory, DefaultLocalModelManifest.EMBEDDING_MODEL_FILE).canonicalFile, ready.modelFile.canonicalFile)
        assertEquals(File(installed.directory, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE).canonicalFile, ready.vocabFile.canonicalFile)
        assertEquals(512, ready.dimension)
        assertEquals(512, ready.maxSequenceLength)
        assertEquals(InstalledEmbeddingModelFiles.POOLING_CLS, ready.poolingMode)
        assertEquals((modelBytes.size + vocabBytes.size).toLong(), ready.totalBytes)

        val resolvedStatic = LocalModelPackageManager.resolveInstalledEmbeddingModelFiles(File(tempDir, "models"), modelId)
        assertNotNull(resolvedStatic)
        val staticReady = requireNotNull(resolvedStatic)
        assertEquals(ready.modelFile.canonicalFile, staticReady.modelFile.canonicalFile)
        assertNotNull(manager.installedModel(LocalModelCategory.EMBEDDING, modelId))
        assertTrue(manager.setActiveModel(LocalModelCategory.EMBEDDING, modelId))
        assertNull(manager.snapshot().activeIdFor(LocalModelCategory.EMBEDDING))
        assertEquals("campp-zh-lite", activeIds.voiceprintModelId)
        assertEquals("sensevoice-small-int8", activeIds.asrModelId)
    }

    @Test
    fun `artifact checksums alone allow verified embedding archive installation`(@TempDir tempDir: File) {
        val zipBytes = buildZip(
            mapOf(
                DefaultLocalModelManifest.EMBEDDING_MODEL_FILE to modelBytes,
                DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE to vocabBytes,
            ),
        )
        val item = embeddingItem(
            sha256 = "",
            sizeBytes = zipBytes.size.toLong(),
            artifacts = listOf(
                LocalModelFileArtifact(DefaultLocalModelManifest.EMBEDDING_MODEL_FILE, modelBytes.size.toLong(), sha256(modelBytes)),
                LocalModelFileArtifact(DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE, vocabBytes.size.toLong(), sha256(vocabBytes)),
            ),
        )
        var remoteCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = manager(tempDir, item, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            zipBytes
        }
        val installed = manager.downloadAndInstallBlocking(item)
        assertEquals(1, remoteCalls)
        assertTrue(File(installed.directory, DefaultLocalModelManifest.EMBEDDING_MODEL_FILE).isFile)
        assertTrue(File(installed.directory, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE).isFile)
        assertNotNull(manager.resolveInstalledEmbeddingModelFiles(modelId))
    }

    @Test
    fun `sha256 mismatch rejects embedding install and leaves no dirty files`(@TempDir tempDir: File) {
        val zipBytes = buildZip(
            mapOf(
                DefaultLocalModelManifest.EMBEDDING_MODEL_FILE to modelBytes,
                DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE to vocabBytes,
            ),
        )
        val item = embeddingItem(
            sha256 = sha256("tampered-expected-payload".toByteArray()),
            sizeBytes = zipBytes.size.toLong(),
        )
        var activeIds = ActiveLocalModelIds(voiceprintModelId = "campp-zh-lite")
        var remoteCalls = 0
        val manager = manager(tempDir, item, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            zipBytes
        }
        val error = assertThrows(LocalModelPackageException::class.java) {
            manager.downloadAndInstallBlocking(item)
        }
        assertEquals(LocalModelErrorCode.SHA256_MISMATCH, error.code)
        assertEquals(1, remoteCalls)
        assertNull(manager.installedModel(LocalModelCategory.EMBEDDING, modelId))
        assertNull(manager.resolveInstalledEmbeddingModelFiles(modelId))
        assertFalse(File(tempDir, "models/embedding/$modelId").exists())
        assertFalse(File(tempDir, "models/embedding/.staging-$modelId").exists())
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
        assertEquals("campp-zh-lite", activeIds.voiceprintModelId)
    }

    @Test
    fun `missing checksum refuses remote embedding install before opening any stream`(@TempDir tempDir: File) {
        val defaultItem = DefaultLocalModelManifest.MANIFEST.find(LocalModelCategory.EMBEDDING, modelId)!!
        var remoteCalls = 0
        var activeIds = ActiveLocalModelIds()
        val manager = manager(tempDir, defaultItem, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            ByteArray(0)
        }
        val defaultError = assertThrows(LocalModelPackageException::class.java) {
            manager.downloadAndInstallBlocking(defaultItem)
        }
        assertEquals(LocalModelErrorCode.SHA256_MISMATCH, defaultError.code)
        assertEquals(0, remoteCalls)

        val blankItem = embeddingItem(sha256 = "", sizeBytes = 128L, artifacts = emptyList())
        val blankError = assertThrows(LocalModelPackageException::class.java) {
            manager.downloadAndInstallBlocking(blankItem)
        }
        assertEquals(LocalModelErrorCode.SHA256_MISMATCH, blankError.code)
        assertEquals(0, remoteCalls)
        assertNull(manager.resolveInstalledEmbeddingModelFiles(modelId))
    }

    @Test
    fun `half installed directory without ready metadata is rejected and uninstall cleans files`(@TempDir tempDir: File) {
        val descriptor = DefaultLocalModelManifest.BGE_SMALL_ZH_V1_5_INT8
        var activeIds = ActiveLocalModelIds(voiceprintModelId = "campp-zh-lite", asrModelId = "sensevoice-small-int8")
        var remoteCalls = 0
        val manager = manager(tempDir, descriptor, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            throw IllegalStateException("remote should not be used")
        }
        val halfDir = File(tempDir, "models/embedding/$modelId").apply { mkdirs() }
        File(halfDir, DefaultLocalModelManifest.EMBEDDING_MODEL_FILE).writeBytes(modelBytes)
        File(halfDir, DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE).writeBytes(vocabBytes)
        assertNull(manager.resolveInstalledEmbeddingModelFiles(modelId))
        assertNull(manager.installedModel(LocalModelCategory.EMBEDDING, modelId))
        assertNull(LocalModelPackageManager.resolveInstalledEmbeddingModelFiles(File(tempDir, "models"), modelId))

        val zipBytes = buildZip(
            mapOf(
                DefaultLocalModelManifest.EMBEDDING_MODEL_FILE to modelBytes,
                DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE to vocabBytes,
            ),
        )
        val item = embeddingItem(sha256 = sha256(zipBytes), sizeBytes = zipBytes.size.toLong())
        val goodManager = manager(tempDir, item, { activeIds }, { activeIds = it }) {
            remoteCalls += 1
            zipBytes
        }
        goodManager.downloadAndInstallBlocking(item)
        assertNotNull(goodManager.resolveInstalledEmbeddingModelFiles(modelId))
        assertTrue(goodManager.uninstall(LocalModelCategory.EMBEDDING, modelId))
        assertNull(goodManager.resolveInstalledEmbeddingModelFiles(modelId))
        assertFalse(File(tempDir, "models/embedding/$modelId").exists())
        assertFalse(File(tempDir, "models/embedding/.staging-$modelId").exists())
        assertEquals("campp-zh-lite", activeIds.voiceprintModelId)
        assertEquals("sensevoice-small-int8", activeIds.asrModelId)
    }

    private fun embeddingItem(
        sha256: String,
        sizeBytes: Long,
        artifacts: List<LocalModelFileArtifact> = emptyList(),
    ): LocalModelPackageItem = LocalModelPackageItem(
        modelId = modelId,
        category = LocalModelCategory.EMBEDDING,
        displayName = "BGE Small Test",
        quantization = "INT8",
        sizeBytes = sizeBytes,
        sha256 = sha256,
        downloadUrls = listOf("http://127.0.0.1:9100/models/embedding/$modelId/$modelId.zip"),
        entryFiles = listOf(
            DefaultLocalModelManifest.EMBEDDING_MODEL_FILE,
            DefaultLocalModelManifest.EMBEDDING_VOCAB_FILE,
        ),
        fileArtifacts = artifacts,
        embeddingDim = 512,
        maxSequenceLength = 512,
        poolingMode = "cls",
    )

    private fun manager(
        tempDir: File,
        item: LocalModelPackageItem,
        loadActive: () -> ActiveLocalModelIds,
        saveActive: (ActiveLocalModelIds) -> Unit,
        opener: () -> ByteArray,
    ): LocalModelPackageManager = LocalModelPackageManager(
        storageRoot = File(tempDir, "models"),
        initialManifest = LocalModelManifest(models = listOf(item)),
        loadActiveIds = loadActive,
        saveActiveIds = saveActive,
        remoteStreamOpener = {
            val payload = opener()
            RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong())
        },
        executor = Executor { it.run() },
    )

    private fun buildZip(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((name, data) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(data)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
