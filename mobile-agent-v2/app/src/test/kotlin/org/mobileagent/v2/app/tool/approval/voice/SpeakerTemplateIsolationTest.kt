package org.mobileagent.v2.app.tool.approval.voice

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.ui.input.OfflineAsrConfig
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackManager
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.Executor
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SpeakerTemplateIsolationTest {
    @Test
    fun `switching voiceprint modelId isolates templates and flags re-enrollment before enabling gate`() {
        var activeModelId: String? = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE
        val scopedStorage = mutableMapOf<String, Pair<MemoryStorage, MemoryStorage>>()
        val crypto = TestCrypto()
        val configDisk = MemoryStorage()
        val legacyDisk = MemoryStorage()
        val legacyMarker = MemoryStorage()

        fun createStore(): VoiceTemplateStore = VoiceTemplateStore(
            templateFile = legacyDisk,
            configFile = configDisk,
            clearMarker = legacyMarker,
            crypto = crypto,
            activeModelIdProvider = { activeModelId },
            scopedStorageFactory = { id ->
                scopedStorage.getOrPut(id) { MemoryStorage() to MemoryStorage() }
            },
            listScopedModelIds = {
                scopedStorage.filterValues { it.first.value != null }.keys
            },
        ).also { store ->
            store.verifiedModelProbe = {
                val id = activeModelId ?: SpeakerThresholdPolicy.CAMPPLUS_V1.modelId
                val sha = if (id == DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD) "b".repeat(64) else SpeakerThresholdPolicy.CAMPPLUS_ZH_LITE.modelSha256
                ApprovalVoiceSpeakerModel(SpeakerModelIdentity(id, "v1", sha), 2)
            }
        }

        val store = createStore()
        val liteIdentity = SpeakerThresholdPolicy.CAMPPLUS_ZH_LITE
        val liteTemplate = SpeakerTemplate.enroll(1L, liteIdentity, List(4) { floatArrayOf(1f, 0f) })!!
        assertTrue(store.replace(liteTemplate))
        assertEquals(VoiceprintTemplateState.ENROLLED_READY, store.enrollmentStatusFor(DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE).state)
        assertTrue(store.setGate(true, SpeakerThresholdProfile.STANDARD))

        // Switch to campp-multi-std (not enrolled yet): load() must fail closed (null) and warn re-enrollment.
        activeModelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD
        store.onActiveVoiceprintModelChanged(activeModelId)
        assertNull(store.load())
        assertFalse(store.isRegistered())
        val switchedStatus = store.enrollmentStatusFor(DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD)
        assertEquals(VoiceprintTemplateState.NEEDS_REENROLL_SWITCHED, switchedStatus.state)
        assertTrue(DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE in switchedStatus.enrolledModelIds)
        assertFalse(store.setGate(true, SpeakerThresholdProfile.STANDARD))

        // Enroll campp-multi-std independently; verify both templates remain isolated per modelId.
        val multiIdentity = SpeakerModelIdentity(DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD, "v1", "b".repeat(64))
        val multiTemplate = SpeakerTemplate.enroll(2L, multiIdentity, List(4) { floatArrayOf(0f, 1f) })!!
        assertTrue(store.replace(multiTemplate))
        assertEquals(VoiceprintTemplateState.ENROLLED_READY, store.enrollmentStatusFor(DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD).state)
        assertArrayEquals(floatArrayOf(0f, 1f), store.load()!!.centroid)

        // Switching back to campp-zh-lite restores its original template intact.
        activeModelId = DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE
        store.onActiveVoiceprintModelChanged(activeModelId)
        assertArrayEquals(floatArrayOf(1f, 0f), store.load()!!.centroid)
        assertEquals(VoiceprintTemplateState.ENROLLED_READY, store.enrollmentStatusFor(DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE).state)

        // Reloading store from storage preserves both isolated templates.
        val reloaded = createStore()
        assertArrayEquals(floatArrayOf(1f, 0f), reloaded.loadForModel(DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE)!!.centroid)
        assertArrayEquals(floatArrayOf(0f, 1f), reloaded.loadForModel(DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD)!!.centroid)
    }

    @Test
    fun `approval voice models resolve active voiceprint from models directory and speaker-only enrollment lease`(@TempDir tempDir: File) {
        val offlineRoot = File(tempDir, "offline-asr").apply { mkdirs() }
        val modelsRoot = File(tempDir, "models").apply { mkdirs() }
        val multiDir = File(modelsRoot, "voiceprint/${DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD}").apply { mkdirs() }
        val multiOnnx = File(multiDir, DefaultLocalModelManifest.CAMPP_MULTI_STD.entryFiles.single()).apply {
            writeBytes("multi-model-onnx-bytes".toByteArray())
        }
        val expectedSha = sha256(multiOnnx.readBytes())

        var config = OfflineAsrConfig(activeVoiceprintModelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD)
        val manager = OfflineVoicePackManager(
            storageRoot = offlineRoot,
            catalog = OfflineVoicePackCatalog.ALL,
            loadConfig = { config },
            saveConfig = { config = it },
            systemOnDeviceProbe = { false },
            executor = Executor { it.run() },
            modelsRoot = modelsRoot,
        )
        val models = ApprovalVoiceModels(manager)

        // Even with 0 ASR models installed, speaker-only lease succeeds so user can enroll immediately after downloading CAM++.
        assertNull(models.acquire())
        val speakerOnly = models.acquireSpeakerOnly()
        assertNotNull(speakerOnly)
        assertFalse(speakerOnly!!.hasLocalAsr)
        assertEquals(DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD, speakerOnly.speakerIdentity.modelId)
        assertEquals(192, speakerOnly.speakerEmbeddingDim)
        assertEquals(expectedSha, speakerOnly.speakerIdentity.modelSha256)
        assertEquals(multiOnnx.absolutePath, speakerOnly.camPlusModel.absolutePath)
        speakerOnly.close()
    }

    @Test
    fun `explicit activeVoiceprintModelId missing on disk never falls back to legacy CAM++ and zip import fallback stays intact`(@TempDir tempDir: File) {
        val offlineRoot = File(tempDir, "offline-asr").apply { mkdirs() }
        val modelsRoot = File(tempDir, "models").apply { mkdirs() }
        // Legacy campplus-zh-16k-v1 exists on disk, while user selected campp-multi-std which is NOT installed.
        val legacyDir = File(offlineRoot, org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract.PACK_CAMPLUS_ZH_16K).apply { mkdirs() }
        File(legacyDir, org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract.MODEL_FILE).writeBytes("legacy-bytes".toByteArray())

        var config = OfflineAsrConfig(activeVoiceprintModelId = DefaultLocalModelManifest.MODEL_CAMPP_MULTI_STD)
        val manager = OfflineVoicePackManager(
            storageRoot = offlineRoot,
            catalog = OfflineVoicePackCatalog.ALL,
            loadConfig = { config },
            saveConfig = { config = it },
            systemOnDeviceProbe = { false },
            executor = Executor { it.run() },
            modelsRoot = modelsRoot,
        )
        val models = ApprovalVoiceModels(manager)
        assertNull(models.acquireSpeakerOnly())
        assertNull(models.acquire())

        // Legacy importCamPlusZipAsync fails closed on invalid zip without polluting modelsRoot.
        var importResult: Result<*>? = null
        val invalidZip = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipOutputStream(out).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("wrong.onnx"))
                zos.write("bad".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()
        manager.importCamPlusZipAsync({ java.io.ByteArrayInputStream(invalidZip) }) { importResult = it }
        assertTrue(importResult?.isFailure == true)
        assertFalse(File(modelsRoot, "voiceprint/${DefaultLocalModelManifest.MODEL_CAMPP_ZH_LITE}").exists())
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private class MemoryStorage : VoiceTemplateStorage {
        var value: ByteArray? = null
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) { value = bytes.copyOf() }
        override fun delete() { value = null }
    }

    private class TestCrypto : VoiceTemplateCrypto {
        private val keys: MutableMap<String, ByteArray> = mutableMapOf()
        override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys.getOrPut(alias) {
                MessageDigest.getInstance("SHA-256").digest(alias.toByteArray(Charsets.UTF_8))
            }
            val iv = ByteArray(12).also(SecureRandom()::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return iv + cipher.doFinal(plaintext)
        }
        override fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys[alias] ?: throw IOException("missing key")
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ciphertext.copyOfRange(0, 12)))
            cipher.updateAAD(aad)
            return cipher.doFinal(ciphertext.copyOfRange(12, ciphertext.size))
        }
        override fun deleteKey(alias: String) { keys.remove(alias)?.fill(0) }
    }
}
