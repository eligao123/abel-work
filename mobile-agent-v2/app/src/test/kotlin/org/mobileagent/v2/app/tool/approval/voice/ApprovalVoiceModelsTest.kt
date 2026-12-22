package org.mobileagent.v2.app.tool.approval.voice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.ui.input.OfflineAsrConfig
import org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract
import org.mobileagent.v2.app.voice.plugins.OfflineAsrModelType
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackDescriptor
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackFile
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApprovalVoiceModelsTest {
    @Test
    fun `fixed digest accepts expected content and rejects same size tampering missing files and wrong length`(@TempDir tempDir: File) {
        val verifier = ApprovalVoiceModels(createManager(tempDir))
        val goodFile = File(tempDir, "good.bin").apply { writeBytes("abc".toByteArray()) }
        assertNotNull(verifier.verifyFile(goodFile, 3L, sha256("abc")))
        val modifiedFile = File(tempDir, "modified.bin").apply { writeBytes("abd".toByteArray()) }
        assertNull(verifier.verifyFile(modifiedFile, 3L, sha256("abc")))
        assertNull(verifier.verifyFile(goodFile, 4L, sha256("abc")))
        assertNull(verifier.verifyFile(File(tempDir, "missing.bin"), 3L, sha256("abc")))
    }

    @Test
    fun `fixed zip import rejects duplicate entries traversal and files above the fixed limit`(@TempDir tempDir: File) {
        val descriptor = tinyDescriptor()
        val manager = createManager(tempDir, listOf(descriptor))
        assertThrows(IOException::class.java) {
            manager.importFixedZipBlocking(descriptor, zip("model.onnx" to "abc", "model.onnx" to "abc"))
        }
        assertThrows(SecurityException::class.java) {
            manager.importFixedZipBlocking(descriptor, zip("../model.onnx" to "abc"))
        }
        assertThrows(IOException::class.java) {
            manager.importFixedZipBlocking(descriptor, zip("model.onnx" to "abcd"))
        }
    }

    @Test
    fun `failed staging import cleans staging and preserves installed version`(@TempDir tempDir: File) {
        val descriptor = tinyDescriptor()
        val manager = createManager(tempDir, listOf(descriptor))
        val installed = File(tempDir, descriptor.id).apply { mkdirs() }
        File(installed, "previous.txt").writeText("previous")
        assertThrows(IOException::class.java) {
            manager.importFixedZipBlocking(descriptor, zip("model.onnx" to "bad"))
        }
        assertEquals("previous", File(installed, "previous.txt").readText())
        assertFalse(File(tempDir, ".staging-${descriptor.id}").exists())
    }

    @Test
    fun `CAM++ is outside ASR selection lists and two pass combinations`(@TempDir tempDir: File) {
        val config = OfflineAsrConfig(activePackId = ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K, twoPassEnabled = true)
        val manager = createManager(tempDir, OfflineVoicePackCatalog.ALL, load = { config })
        assertNull(OfflineVoicePackCatalog.byId(ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K))
        assertFalse(OfflineVoicePackCatalog.ALL.any { it.id == ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K })
        assertNull(manager.activeInstalledPack())
        assertNull(manager.twoPassPacks())
    }

    @Test
    fun `replacing a leased pack revokes approval and waits for reader close`(@TempDir tempDir: File) {
        val sense = OfflineVoicePackCatalog.byId(OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL)!!
        val manager = createManager(tempDir, listOf(sense))
        sense.files.forEach { spec -> File(File(tempDir, sense.id).apply { mkdirs() }, spec.fileName).writeBytes(byteArrayOf(1)) }
        val camDir = File(tempDir, ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K).apply { mkdirs() }
        RandomAccessFile(File(camDir, ApprovalVoicePackContract.MODEL_FILE), "rw").use {
            it.setLength(ApprovalVoicePackContract.MODEL_BYTES)
        }
        val revoked = CountDownLatch(1)
        val lease = manager.acquireApprovalVoiceReadLease { revoked.countDown() }!!
        assertNotNull(lease)
        val deletionFinished = CountDownLatch(1)
        val mutation = Thread {
            manager.deletePack(sense.id)
            deletionFinished.countDown()
        }
        mutation.start()
        assertTrue(revoked.await(2, TimeUnit.SECONDS))
        assertFalse(lease.isValid())
        assertFalse(deletionFinished.await(50, TimeUnit.MILLISECONDS))
        lease.close()
        assertTrue(deletionFinished.await(2, TimeUnit.SECONDS))
    }

    private fun createManager(
        root: File,
        catalog: List<OfflineVoicePackDescriptor> = emptyList(),
        load: () -> OfflineAsrConfig = { OfflineAsrConfig() },
        save: (OfflineAsrConfig) -> Unit = {},
    ): OfflineVoicePackManager = OfflineVoicePackManager(
        storageRoot = root,
        catalog = catalog,
        loadConfig = load,
        saveConfig = save,
        systemOnDeviceProbe = { false },
        executor = Executor { command -> command.run() },
    )

    private fun tinyDescriptor(): OfflineVoicePackDescriptor = OfflineVoicePackDescriptor(
        id = "test-approval-pack",
        displayName = "test",
        badge = "test",
        summary = "test",
        modelType = OfflineAsrModelType.OFFLINE_SENSE_VOICE,
        approxDiskMb = 1,
        approxRamMb = "1",
        files = listOf(OfflineVoicePackFile("model.onnx", sha256("abc"), 3L, emptyList())),
    )

    private fun zip(vararg entries: Pair<String, String>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { output ->
            entries.forEach { (name, content) ->
                output.putNextEntry(ZipEntry(name))
                output.write(content.toByteArray())
                output.closeEntry()
            }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
}
