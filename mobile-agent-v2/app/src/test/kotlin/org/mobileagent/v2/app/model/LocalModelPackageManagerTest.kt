package org.mobileagent.v2.app.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class LocalModelPackageManagerTest {
    @Test
    fun `manifest parser validates schema and resolves Mars Ops priority before upstream fallback`() {
        val sampleJson = """
            {
              "schemaVersion": 1,
              "models": [
                {
                  "modelId": "campp-zh-lite",
                  "category": "VOICEPRINT",
                  "displayName": "CAM++ 中文轻量（16k）",
                  "quantization": "FP32 · 中文 16k",
                  "sizeBytes": 28281139,
                  "sha256": "${ApprovalVoicePackContract.MODEL_SHA256}",
                  "downloadUrls": [
                    "http://127.0.0.1:9100/models/voiceprint/campp-zh-lite/${ApprovalVoicePackContract.MODEL_FILE}",
                    "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/${ApprovalVoicePackContract.MODEL_FILE}"
                  ],
                  "entryFiles": ["${ApprovalVoicePackContract.MODEL_FILE}"]
                },
                {
                  "modelId": "sensevoice-small-int8",
                  "category": "ASR",
                  "displayName": "SenseVoice-Small",
                  "quantization": "INT8",
                  "sizeBytes": 241877259,
                  "sha256": "",
                  "downloadUrls": ["http://127.0.0.1:9100/models/asr/sensevoice-small-int8/sensevoice-small-int8.zip"],
                  "entryFiles": ["model.int8.onnx", "tokens.txt", "silero_vad.onnx"]
                }
              ]
            }
        """.trimIndent()

        val parsed = LocalModelManifest.parseJson(sampleJson)
        assertEquals(2, parsed.models.size)
        val vp = parsed.find(LocalModelCategory.VOICEPRINT, "campp-zh-lite")!!
        val urls = LocalModelManifest.resolveDownloadUrls(
            item = vp,
            marsOpsBaseUrl = "http://10.0.2.2:9100",
            customMirrorPrefix = "https://mirror.example.com/mars",
        )
        assertEquals(
            listOf(
                "https://mirror.example.com/mars/voiceprint/campp-zh-lite/${ApprovalVoicePackContract.MODEL_FILE}",
                "http://10.0.2.2:9100/models/voiceprint/campp-zh-lite/${ApprovalVoicePackContract.MODEL_FILE}",
                "http://127.0.0.1:9100/models/voiceprint/campp-zh-lite/${ApprovalVoicePackContract.MODEL_FILE}",
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/${ApprovalVoicePackContract.MODEL_FILE}",
            ),
            urls,
        )

        // Default manifest includes campp-zh-lite, campp-multi-std, and sensevoice-small-int8.
        assertNotNull(DefaultLocalModelManifest.MANIFEST.find(LocalModelCategory.VOICEPRINT, DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE))
        val multilingual = requireNotNull(DefaultLocalModelManifest.MANIFEST.find(
            LocalModelCategory.VOICEPRINT, DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD,
        ))
        assertEquals(192, multilingual.embeddingDim)
        assertEquals(28_281_165L, multilingual.sizeBytes)
        assertNotNull(DefaultLocalModelManifest.MANIFEST.find(LocalModelCategory.ASR, OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL))

        // Invalid SHA-256 or unsafe entry path fails closed.
        assertThrows(IllegalArgumentException::class.java) {
            LocalModelManifest.parseJson("""{"models":[{"modelId":"bad","category":"VOICEPRINT","displayName":"Bad","sizeBytes":1,"sha256":"xyz","downloadUrls":[],"entryFiles":["a.onnx"]}]}""")
        }
        assertThrows(IllegalArgumentException::class.java) {
            LocalModelManifest.parseJson("""{"models":[{"modelId":"bad","category":"VOICEPRINT","displayName":"Bad","sizeBytes":1,"sha256":"","downloadUrls":[],"entryFiles":["../a.onnx"]}]}""")
        }
    }

    @Test
    fun `sha256 mismatch deletes temp payload and preserves existing installed model`(@TempDir tempDir: File) {
        val validBytes = "valid-campp-onnx-binary".toByteArray()
        val item = LocalModelPackageItem(
            modelId = "campp-zh-lite",
            category = LocalModelCategory.VOICEPRINT,
            displayName = "CAM++ Test",
            quantization = "FP32",
            sizeBytes = validBytes.size.toLong(),
            sha256 = sha256(validBytes),
            downloadUrls = listOf("http://127.0.0.1:9100/models/voiceprint/campp-zh-lite/model.onnx"),
            entryFiles = listOf("model.onnx"),
        )
        var activeIds = ActiveLocalModelIds()
        var failDownload = false
        val mgr = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            remoteStreamOpener = {
                val payload = if (failDownload) "tampered-onnx-payload".toByteArray() else validBytes
                RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong())
            },
            executor = Executor { it.run() },
        )

        // First install valid package.
        val installed = mgr.downloadAndInstallBlocking(item)
        assertEquals(File(tempDir, "models/voiceprint/campp-zh-lite"), installed.directory)
        assertEquals("campp-zh-lite", activeIds.voiceprintModelId)

        // Tampered download must fail with SHA256_MISMATCH, clean temp/staging, and keep prior valid model intact!
        failDownload = true
        val ex = assertThrows(LocalModelPackageException::class.java) {
            mgr.downloadAndInstallBlocking(item)
        }
        assertEquals(LocalModelErrorCode.SHA256_MISMATCH, ex.code)
        assertEquals(validBytes.size.toLong(), mgr.installedModel(LocalModelCategory.VOICEPRINT, "campp-zh-lite")?.totalBytes)
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())
        assertFalse(File(tempDir, "models/voiceprint/.staging-campp-zh-lite").exists())
    }

    @Test
    fun `zip slip traversal and missing onnx entry files are rejected while valid zip installs atomically by modelId`(@TempDir tempDir: File) {
        val onnxBytes = "onnx-weights-data".toByteArray()
        val tokensBytes = "tokens-data".toByteArray()
        val asrItem = LocalModelPackageItem(
            modelId = "sensevoice-small-int8",
            category = LocalModelCategory.ASR,
            displayName = "SenseVoice Test",
            quantization = "INT8",
            sizeBytes = (onnxBytes.size + tokensBytes.size).toLong(),
            sha256 = "",
            downloadUrls = listOf("http://127.0.0.1:9100/models/asr/sensevoice-small-int8/sensevoice-small-int8.zip"),
            entryFiles = listOf("model.int8.onnx", "tokens.txt"),
        )
        var activeIds = ActiveLocalModelIds()
        val mgr = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(asrItem)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            executor = Executor { it.run() },
        )

        for (evilEntry in listOf("../evil.onnx", "/etc/evil.onnx", "sub/../../evil.onnx", "..\\evil.onnx")) {
            val evilZip = buildZip(mapOf(evilEntry to onnxBytes))
            val ex = assertThrows(LocalModelPackageException::class.java) {
                mgr.importZipBlocking(asrItem, ByteArrayInputStream(evilZip))
            }
            assertEquals(LocalModelErrorCode.ZIP_SLIP_REJECTED, ex.code)
        }
        assertNull(mgr.installedModel(LocalModelCategory.ASR, asrItem.modelId))

        // Missing entry file fails closed.
        val incompleteZip = buildZip(mapOf("tokens.txt" to tokensBytes))
        val missingEx = assertThrows(LocalModelPackageException::class.java) {
            mgr.importZipBlocking(asrItem, ByteArrayInputStream(incompleteZip))
        }
        assertEquals(LocalModelErrorCode.MISSING_ENTRY_FILES, missingEx.code)

        // Valid zip installs cleanly into isolated models/asr/sensevoice-small-int8/.
        val goodZip = buildZip(mapOf("nested/model.int8.onnx" to onnxBytes, "nested/tokens.txt" to tokensBytes))
        val installed = mgr.importZipBlocking(asrItem, ByteArrayInputStream(goodZip), autoActivate = true)
        assertEquals(File(tempDir, "models/asr/sensevoice-small-int8"), installed.directory)
        assertTrue(installed.file("model.int8.onnx").isFile)
        assertTrue(installed.file("tokens.txt").isFile)
        assertEquals(sha256(onnxBytes), installed.primaryEntrySha256)
        assertEquals("sensevoice-small-int8", activeIds.asrModelId)
    }

    @Test
    fun `download supports progress callbacks and cancellation without leaving artifacts`(@TempDir tempDir: File) {
        val payload = ByteArray(256 * 1024) { 0x41 }
        val item = LocalModelPackageItem(
            modelId = "campp-multi-std",
            category = LocalModelCategory.VOICEPRINT,
            displayName = "CAM++ Multi",
            quantization = "FP32",
            sizeBytes = payload.size.toLong(),
            sha256 = sha256(payload),
            downloadUrls = listOf("http://127.0.0.1:9100/models/voiceprint/campp-multi-std/model.onnx"),
            entryFiles = listOf("model.onnx"),
        )
        var activeIds = ActiveLocalModelIds()
        val cancelFlag = AtomicBoolean(false)
        val mgr = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            remoteStreamOpener = {
                val slow = object : FilterInputStream(ByteArrayInputStream(payload)) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, minOf(len, 64 * 1024))
                        if (n > 0) cancelFlag.set(true)
                        return n
                    }
                }
                RemoteStreamResponse(slow, payload.size.toLong())
            },
            executor = Executor { it.run() },
        )

        val cancelledEx = assertThrows(LocalModelPackageException::class.java) {
            mgr.downloadAndInstallBlocking(item, cancelFlag = cancelFlag)
        }
        assertEquals(LocalModelErrorCode.CANCELLED, cancelledEx.code)
        assertNull(mgr.installedModel(LocalModelCategory.VOICEPRINT, "campp-multi-std"))
        assertTrue(File(tempDir, "models/.tmp").listFiles().orEmpty().isEmpty())

        // Now complete cleanly with progress callbacks.
        val progressEvents = mutableListOf<Int>()
        val okMgr = LocalModelPackageManager(
            storageRoot = File(tempDir, "models"),
            initialManifest = LocalModelManifest(models = listOf(item)),
            loadActiveIds = { activeIds },
            saveActiveIds = { activeIds = it },
            remoteStreamOpener = { RemoteStreamResponse(ByteArrayInputStream(payload), payload.size.toLong()) },
            executor = Executor { it.run() },
        )
        val installed = okMgr.downloadAndInstallBlocking(item) { _, _, pct -> progressEvents += pct }
        assertTrue(progressEvents.isNotEmpty())
        assertEquals(100, progressEvents.last())
        assertEquals("campp-multi-std", activeIds.voiceprintModelId)
        assertTrue(installed.file("model.onnx").isFile)
    }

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
