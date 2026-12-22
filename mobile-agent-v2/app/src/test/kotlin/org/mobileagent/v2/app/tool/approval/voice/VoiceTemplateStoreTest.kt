package org.mobileagent.v2.app.tool.approval.voice

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class VoiceTemplateStoreTest {
    @Test
    fun `encrypted template round trips and configuration defaults off`() {
        val fixture = Fixture()
        assertFalse(fixture.store.loadConfiguration()!!.enabled)
        val original = fixture.template(1)
        assertTrue(fixture.store.replace(original))
        assertEquals(original.model, fixture.store.load()!!.model)
        assertArrayEquals(original.centroid, fixture.store.load()!!.centroid)
        assertFalse(fixture.templateDisk.value!!.contentEquals(SpeakerTemplateCodec.encode(original)))
    }

    @Test
    fun `tampering truncation wrong key and aad fail closed`() {
        val fixture = Fixture()
        assertTrue(fixture.store.replace(fixture.template(1)))
        fixture.templateDisk.value!![15] = (fixture.templateDisk.value!![15].toInt() xor 1).toByte()
        assertNull(fixture.reloadStore().load())

        val second = Fixture()
        assertTrue(second.store.replace(second.template(1)))
        second.templateDisk.value = second.templateDisk.value!!.copyOf(5)
        assertNull(second.reloadStore().load())

        val third = Fixture()
        assertTrue(third.store.replace(third.template(1)))
        third.crypto.encrypt("wrong-key", byteArrayOf(1), byteArrayOf()).fill(0)
        third.crypto.forcedKey = "wrong-key"
        assertNull(third.reloadStore().load())

        val fourth = Fixture()
        assertTrue(fourth.store.replace(fourth.template(1)))
        fourth.crypto.forcedAad = "different-purpose".toByteArray()
        assertNull(fourth.reloadStore().load())
    }

    @Test
    fun `read never creates a missing key and unknown template schema is rejected`() {
        val fixture = Fixture()
        assertTrue(fixture.store.replace(fixture.template(1)))
        fixture.crypto.deleteKey(VoiceTemplateStore.TEMPLATE_KEY_ALIAS)
        val restarted = VoiceTemplateStore(fixture.templateDisk, fixture.configDisk, fixture.markerDisk, fixture.crypto)
        assertNull(restarted.load())
        assertFalse(fixture.crypto.createdOnDecrypt)
        val bytes = SpeakerTemplateCodec.encode(fixture.template(1)).also {
            java.nio.ByteBuffer.wrap(it).putInt(4, SpeakerTemplate.SCHEMA_VERSION + 1)
        }
        assertNull(SpeakerTemplateCodec.decode(bytes))
        fixture.templateDisk.value = fixture.crypto.encrypt(
            VoiceTemplateStore.TEMPLATE_KEY_ALIAS,
            bytes,
            "mars:approval-voice-template:schema=1".toByteArray(Charsets.US_ASCII),
        )
        val unknownSchemaStore = VoiceTemplateStore(fixture.templateDisk, fixture.configDisk, fixture.markerDisk, fixture.crypto)
        assertNull(unknownSchemaStore.load())
    }

    @Test
    fun `failed atomic replacement preserves old template and clear marker recovery keeps gate`() {
        val fixture = Fixture()
        fixture.store.verifiedModelProbe = {
            ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
        }
        val old = fixture.template(1)
        assertTrue(fixture.store.replace(old))
        fixture.templateDisk.failWrite = true
        assertFalse(fixture.store.replace(fixture.template(2)))
        fixture.templateDisk.failWrite = false
        assertEquals(1L, fixture.store.load()!!.templateRevision)

        assertTrue(fixture.store.setGate(true, SpeakerThresholdProfile.STANDARD))
        fixture.markerDisk.failWrite = true
        assertFalse(fixture.store.clear())
        assertTrue(fixture.store.isGateEnabled())
        fixture.markerDisk.failWrite = false
        assertTrue(fixture.store.clear())
        assertTrue(fixture.store.isGateEnabled())
        assertNull(fixture.store.load())
    }

    @Test
    fun `enrollment cancellation or partial failure leaves prior template intact`() {
        val fixture = Fixture()
        assertTrue(fixture.store.replace(fixture.template(1)))
        val before = fixture.store.load()!!.centroid
        val controller = VoiceEnrollmentController(
            capture = object : VoiceEnrollmentCapturePort {
                override fun capture(prompt: CharArray, cancellation: ApprovalVoiceCancellation): EnrollmentCaptureResult =
                    EnrollmentCaptureResult.Rejected(EnrollmentCaptureResult.Failed.CANCELLED)
            },
            text = VoiceEnrollmentTextPort { _, _ -> null },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel = ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? = null
            },
            templates = fixture.store,
        )
        assertEquals(VoiceEnrollmentController.Result.CANCELLED, controller.enroll())
        assertArrayEquals(before, fixture.store.load()!!.centroid)
    }

    @Test
    fun `inconsistent enrollment samples are rejected without replacing existing template`() {
        val fixture = Fixture()
        assertTrue(fixture.store.replace(fixture.template(1)))
        val prompts = listOf("第一句", "第二句", "第三句", "第四句")
        var captured = 0
        val controller = VoiceEnrollmentController(
            capture = object : VoiceEnrollmentCapturePort {
                override fun capture(prompt: CharArray, cancellation: ApprovalVoiceCancellation): EnrollmentCaptureResult =
                    EnrollmentCaptureResult.Captured(shortArrayOf(10, 20, 30))
            },
            text = VoiceEnrollmentTextPort { _, _ -> prompts[captured++].toCharArray() },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel = ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray = if (captured == 1) floatArrayOf(1f, 0f) else floatArrayOf(0f, 1f)
            },
            templates = fixture.store,
        )
        val previous = fixture.store.load()!!.centroid
        assertEquals(VoiceEnrollmentController.Result.SAMPLE_INCONSISTENT, controller.enroll(prompts.map(String::toCharArray)))
        assertArrayEquals(previous, fixture.store.load()!!.centroid)
    }

    @Test
    fun `enrollment exposes four distinct prompts in order and retries failed prompt`() {
        val fixture = Fixture()
        val prompts = mutableListOf<String>()
        val progress = mutableListOf<VoiceEnrollmentProgress>()
        var secondPromptFailedOnce = false
        var latestPrompt = ""
        val controller = VoiceEnrollmentController(
            capture = object : VoiceEnrollmentCapturePort {
                override fun capture(prompt: CharArray, cancellation: ApprovalVoiceCancellation): EnrollmentCaptureResult {
                    val value = prompt.concatToString()
                    prompts += value
                    latestPrompt = value
                    if (value == prompts.getOrNull(1) && !secondPromptFailedOnce) {
                        secondPromptFailedOnce = true
                        return EnrollmentCaptureResult.Rejected(EnrollmentCaptureResult.Failed.AUDIO_REJECTED)
                    }
                    return EnrollmentCaptureResult.Captured(shortArrayOf(100, 200, 300))
                }
            },
            text = VoiceEnrollmentTextPort { _, _ -> ("<|zh|><|NEUTRAL|><|Speech|>　" + latestPrompt.replace("。", " .！")).toCharArray() },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel = ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray = floatArrayOf(1f, 0f)
            },
            templates = fixture.store,
        )
        assertEquals(VoiceEnrollmentController.Result.SUCCESS, controller.enrollWithProgress(progress::add))
        val firstCaptureByStep = prompts.distinct()
        assertEquals(4, firstCaptureByStep.size)
        assertEquals(listOf(1, 2, 2, 3, 4), progress.filter {
            it.phase == VoiceEnrollmentProgress.Phase.CAPTURING
        }.map { it.step })
        assertTrue(progress.any { it.step == 2 && it.phase == VoiceEnrollmentProgress.Phase.RETRY })
        assertEquals((1..4).toList(), progress.filter {
            it.phase == VoiceEnrollmentProgress.Phase.COMPLETE
        }.map { it.step })
        assertTrue(progress.filter { it.phase == VoiceEnrollmentProgress.Phase.CAPTURING }
            .all { it.prompt.isNotBlank() && !it.prompt.contains("\\n") })
    }

    @Test
    fun `silence and wrong phrases preserve existing template and release enrollment for retry`() {
        val fixture = Fixture()
        assertTrue(fixture.store.replace(fixture.template(1)))
        var silent = true
        var wrongPhrase = true
        var expected = ""
        var captures = 0
        var extractions = 0
        val controller = VoiceEnrollmentController(
            capture = VoiceEnrollmentCapturePort { prompt, _ ->
                captures++
                expected = prompt.concatToString()
                if (silent) EnrollmentCaptureResult.Rejected(EnrollmentCaptureResult.Failed.NO_SPEECH)
                else EnrollmentCaptureResult.Captured(shortArrayOf(100, 200, 300))
            },
            text = VoiceEnrollmentTextPort { _, _ ->
                (if (wrongPhrase) "无关口令。" else expected.removeSuffix("。")).toCharArray()
            },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel() = ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray {
                    extractions++
                    return floatArrayOf(1f, 0f)
                }
            },
            templates = fixture.store,
        )
        val progress = mutableListOf<VoiceEnrollmentProgress>()
        assertEquals(VoiceEnrollmentController.Result.NO_SPEECH, controller.enrollWithProgress(progress::add))
        assertEquals(listOf(VoiceEnrollmentProgress.Phase.CAPTURING, VoiceEnrollmentProgress.Phase.RETRY,
            VoiceEnrollmentProgress.Phase.CAPTURING, VoiceEnrollmentProgress.Phase.FINISHED), progress.map { it.phase })
        assertEquals(2, captures)
        silent = false
        assertEquals(VoiceEnrollmentController.Result.TEXT_REJECTED, controller.enroll())
        assertEquals(0, extractions)
        assertEquals(1L, fixture.store.load()?.templateRevision)
        wrongPhrase = false
        assertEquals(VoiceEnrollmentController.Result.SUCCESS, controller.enroll())
        assertEquals(4, extractions)
        assertEquals(2L, fixture.store.load()?.templateRevision)
    }

    @Test
    fun `queued and running cancellation only affect their own enrollment`() {
        val fixture = Fixture()
        var captures = 0
        var expected = ""
        var duringCapture: (ApprovalVoiceCancellation) -> Unit = {}
        val controller = VoiceEnrollmentController(
            capture = VoiceEnrollmentCapturePort { prompt, cancellation ->
                captures++
                expected = prompt.concatToString()
                duringCapture(cancellation)
                EnrollmentCaptureResult.Captured(shortArrayOf(100, 200, 300))
            },
            text = VoiceEnrollmentTextPort { _, _ -> expected.toCharArray() },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel() = ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation) = floatArrayOf(1f, 0f)
            },
            templates = fixture.store,
        )
        val queued = requireNotNull(controller.beginEnrollment())
        assertNull(controller.beginEnrollment())
        queued.cancel()
        assertEquals(VoiceEnrollmentController.Result.CANCELLED, queued.run {})
        assertEquals(0, captures)
        val running = requireNotNull(controller.beginEnrollment())
        duringCapture = { cancellation ->
            queued.cancel()
            assertFalse(cancellation.isCancelled())
            running.cancel()
            assertTrue(cancellation.isCancelled())
            assertNull(controller.beginEnrollment())
        }
        assertEquals(VoiceEnrollmentController.Result.CANCELLED, running.run {})
        assertEquals(1, captures)
        assertNull(fixture.store.load())
        duringCapture = { cancellation ->
            running.cancel()
            assertFalse(cancellation.isCancelled())
        }
        assertEquals(VoiceEnrollmentController.Result.SUCCESS, controller.enroll())
        assertEquals(5, captures)
    }

    @Test
    fun `sensitive values stay out of model and result descriptions`() {
        val pcm = shortArrayOf(1234, -2345)
        val transcript = "敏感转写".toCharArray()
        val prompt = "私有注册提示"
        val embedding = floatArrayOf(0.123456f, 0.987654f)
        val similarity = 0.876543
        val model = SpeakerTemplate.enroll(7L, SpeakerThresholdPolicy.CAMPPLUS_V1, List(4) { embedding })!!
        val visible = listOf(model.toString(), VoiceEnrollmentController.Result.SUCCESS.name,
            EnrollmentCaptureResult.Rejected(EnrollmentCaptureResult.Failed.AUDIO_REJECTED).toString()).joinToString()
        listOf(prompt, transcript.concatToString(), embedding.contentToString(), similarity.toString(), pcm.contentToString())
            .forEach { assertFalse(visible.contains(it)) }
        assertFalse(model.toString().contains("["))
        val progressOutput = VoiceEnrollmentProgress(
            1, 4, prompt, VoiceEnrollmentProgress.Phase.CAPTURING,
        ).toString()
        assertFalse(progressOutput.contains(prompt))
        assertFalse(progressOutput.contains(transcript.concatToString()))
        assertFalse(progressOutput.contains(embedding[0].toString()))
        assertFalse(progressOutput.contains(similarity.toString()))
        assertFalse(progressOutput.contains(pcm[0].toString()))
    }

    @Test
    fun `capture lease rejects overlap and releases once`() {
        val coordinator = ApprovalAudioCaptureLeaseCoordinator()
        var releases = 0
        val lease = coordinator.tryAcquire()!!
        assertNull(coordinator.tryAcquire())
        val once = ApprovalAudioCaptureLease { releases++ }
        once.close()
        once.close()
        assertEquals(1, releases)
        assertTrue(coordinator.isHeld())
        lease.close()
        assertFalse(coordinator.isHeld())
    }

    @Test
    fun `clear deletion failure leaves marker for fail closed recovery and gate on`() {
        val fixture = Fixture()
        fixture.store.verifiedModelProbe = { ApprovalVoiceSpeakerModel(SpeakerThresholdPolicy.CAMPPLUS_V1, 2) }
        assertTrue(fixture.store.replace(fixture.template(1)))
        assertTrue(fixture.store.setGate(true, SpeakerThresholdProfile.STRICT))
        fixture.templateDisk.failDelete = true
        assertFalse(fixture.store.clear())
        assertNotNull(fixture.templateDisk.value)
        val recovered = VoiceTemplateStore(fixture.templateDisk, fixture.configDisk, fixture.markerDisk, fixture.crypto)
        assertNull(recovered.load())
        assertTrue(recovered.loadConfiguration()!!.enabled)
        assertNull(recovered.load())
    }

    private class Fixture {
        val templateDisk: MemoryStorage = MemoryStorage()
        val configDisk: MemoryStorage = MemoryStorage()
        val markerDisk: MemoryStorage = MemoryStorage()
        val crypto: TestCrypto = TestCrypto()
        val store: VoiceTemplateStore = VoiceTemplateStore(templateDisk, configDisk, markerDisk, crypto)
        fun reloadStore(): VoiceTemplateStore = VoiceTemplateStore(templateDisk, configDisk, markerDisk, crypto)
        fun template(revision: Long): SpeakerTemplate = requireNotNull(
            SpeakerTemplate.enroll(revision, SpeakerThresholdPolicy.CAMPPLUS_V1, List(4) { floatArrayOf(1f, 0f) }),
        )
    }

    private class MemoryStorage : VoiceTemplateStorage {
        var value: ByteArray? = null
        var failWrite: Boolean = false
        var failDelete: Boolean = false
        override fun read(): ByteArray? = value?.copyOf()
        override fun write(bytes: ByteArray) {
            if (failWrite) throw IOException("write failed")
            value = bytes.copyOf()
        }
        override fun delete() { if (failDelete) throw IOException("delete failed"); value = null }
    }

    private class TestCrypto : VoiceTemplateCrypto {
        private val keys: MutableMap<String, ByteArray> = mutableMapOf()
        var forcedKey: String? = null
        var forcedAad: ByteArray? = null
        var createdOnDecrypt: Boolean = false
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
            val active = forcedKey ?: alias
            val key = keys[active] ?: throw IllegalStateException("missing")
            require(ciphertext.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ciphertext.copyOfRange(0, 12)))
            cipher.updateAAD(forcedAad ?: aad)
            return cipher.doFinal(ciphertext.copyOfRange(12, ciphertext.size))
        }
        override fun deleteKey(alias: String) { keys.remove(alias)?.fill(0) }
    }
}
