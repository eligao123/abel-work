package org.mobileagent.v2.app.tool.approval.voice

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ApprovalVoiceSessionTest {
    @Test
    fun offPermitsSystemAuthenticationOnceWithoutAccessingVoicePorts() {
        val fixture = Fixture(enabled = false)
        val session = fixture.session
        assertFalse(session.takeSystemAuthPermit())
        session.start()
        session.start()
        assertEquals(ApprovalVoicePhase.READY, session.status().phase)
        assertNull(session.challenge())
        assertTrue(session.takeSystemAuthPermit())
        assertFalse(session.takeSystemAuthPermit())
        assertEquals(ApprovalVoicePhase.AUTH_STARTED, session.status().phase)
        assertEquals(0, fixture.templateLoads.get())
        assertEquals(0, fixture.modelReads.get())
        assertEquals(0, fixture.asrChecks.get())
        assertEquals(0, fixture.recordingAcquires.get())
        assertEquals(0, fixture.asrCalls.get())
        assertEquals(0, fixture.speakerCalls.get())
        assertEquals(0, fixture.stopObservers.size)
        assertEquals(0, fixture.configObservers.size)
    }

    @Test
    fun onRejectsEveryMissingOrIncompatiblePreflightDependency() {
        val scenarios: List<Pair<ApprovalVoiceRejection, (Fixture) -> Unit>> = listOf(
            ApprovalVoiceRejection.CONFIGURATION_UNAVAILABLE to { it.settings = null },
            ApprovalVoiceRejection.CONFIGURATION_UNAVAILABLE to { it.settings = it.settings!!.copy(revision = -1L) },
            ApprovalVoiceRejection.TEMPLATE_UNAVAILABLE to { it.template = null },
            ApprovalVoiceRejection.TEMPLATE_UNAVAILABLE to { it.onLoadTemplate = { error("test") } },
            ApprovalVoiceRejection.MODEL_UNAVAILABLE to { it.speakerModel = null },
            ApprovalVoiceRejection.MODEL_UNAVAILABLE to { it.asrReady = false },
            ApprovalVoiceRejection.MODEL_MISMATCH to {
                it.speakerModel = it.speakerModel!!.copy(embeddingDim = 3)
            },
            ApprovalVoiceRejection.MODEL_MISMATCH to {
                it.speakerModel = it.speakerModel!!.copy(identity = Fixture.MODEL.copy(modelVersion = "v2"))
            },
            ApprovalVoiceRejection.MODEL_MISMATCH to {
                it.speakerModel = it.speakerModel!!.copy(identity = Fixture.MODEL.copy(modelSha256 = "f".repeat(64)))
            },
            ApprovalVoiceRejection.THRESHOLD_UNAVAILABLE to { it.settings = it.settings!!.copy(thresholdPolicy = null) },
            ApprovalVoiceRejection.THRESHOLD_UNAVAILABLE to {
                it.settings = it.settings!!.copy(thresholdPolicy = SpeakerThresholdPolicy(model = Fixture.MODEL.copy(modelVersion = "v2")))
            },
            ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE to { it.microphoneAvailable = false },
        )
        for ((reason, prepare) in scenarios) {
            val fixture = Fixture()
            prepare(fixture)
            fixture.session.start()
            assertRejected(fixture, reason)
            assertEquals(0, fixture.asrCalls.get())
            assertEquals(0, fixture.speakerCalls.get())
            assertEquals(if (reason == ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE) 1 else 0, fixture.recordingAcquires.get())
        }
    }

    @Test
    fun verifiesSequentiallyOnTheSamePcmAndClearsOwnedBuffers() {
        val fixture = Fixture()
        val pcm = shortArrayOf(123, -3, 5)
        val embedding = floatArrayOf(1f, 0f)
        fixture.transcribe = { audio, _ ->
            assertSame(pcm, audio)
            assertEquals(1, fixture.recordingCloses.get())
            assertEquals(0, fixture.speakerCalls.get())
            "<|zh|><|Speech|>零一二三四五。"
        }
        fixture.extract = { audio, _ ->
            assertSame(pcm, audio)
            assertTrue(audio.contentEquals(shortArrayOf(123, -3, 5)))
            assertEquals(1, fixture.asrCalls.get())
            embedding
        }
        val challenge = fixture.startListening()
        assertTrue(fixture.session.submitRecording(challenge.binding, pcm))
        assertTrue(pcm.all { it == 0.toShort() })
        assertTrue(embedding.all { it == 0f })
        assertEquals(ApprovalVoicePhase.READY, fixture.session.status().phase)
        assertNull(fixture.session.challenge())

        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val permits = List(2) {
                pool.submit<Boolean> {
                    start.await(5, TimeUnit.SECONDS) && fixture.session.takeSystemAuthPermit()
                }
            }
            start.countDown()
            assertEquals(1, permits.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
        assertEquals(1, fixture.recordingCloses.get())
    }

    @Test
    fun retriesTextOrSpeakerMismatchOnceAndRejectsLateCallbacks() {
        val fixture = Fixture()
        fixture.transcribe = { _, _ -> if (fixture.asrCalls.get() == 1) "012346" else "654321" }
        fixture.extract = { _, _ -> floatArrayOf(0f, 1f) }
        val first = fixture.startListening()
        val firstTimer = fixture.clock.timers.last()
        assertTrue(fixture.session.submitRecording(first.binding, shortArrayOf(1)))
        assertEquals(0, fixture.speakerCalls.get())
        val second = fixture.session.challenge()!!
        assertEquals(first.binding.approvalRequestId, second.binding.approvalRequestId)
        assertEquals(1, second.binding.attemptIndex)
        assertNotEquals(first.binding.nonce, second.binding.nonce)
        assertFalse(first.displayDigits().contentEquals(second.displayDigits()))

        firstTimer.callback()
        fixture.session.recordingFailed(first.binding)
        val latePcm = shortArrayOf(9)
        assertFalse(fixture.session.submitRecording(first.binding, latePcm))
        assertTrue(latePcm.contentEquals(shortArrayOf(9)))
        assertSame(second, fixture.session.challenge())
        assertTrue(fixture.session.submitRecording(second.binding, shortArrayOf(1)))
        assertRejected(fixture, ApprovalVoiceRejection.ATTEMPTS_EXHAUSTED)
        assertEquals(2, fixture.recordingAcquires.get())
        assertEquals(2, fixture.recordingCloses.get())
    }

    @Test
    fun firstSpeakerMismatchCanBeFollowedByASuccessfulNewChallenge() {
        val fixture = Fixture()
        fixture.transcribe = { _, _ -> if (fixture.asrCalls.get() == 1) "012345" else "654321" }
        fixture.extract = { _, _ -> if (fixture.speakerCalls.get() == 1) floatArrayOf(0f, 1f) else floatArrayOf(1f, 0f) }
        val first = fixture.startListening()
        assertTrue(fixture.session.submitRecording(first.binding, shortArrayOf(1)))
        val second = fixture.session.challenge()!!
        assertEquals(1, second.binding.attemptIndex)
        assertTrue(fixture.session.submitRecording(second.binding, shortArrayOf(1)))
        assertTrue(fixture.session.takeSystemAuthPermit())
    }

    @Test
    fun stricterProfileUsesItsOwnThreshold() {
        val standard = Fixture()
        standard.extract = { _, _ -> floatArrayOf(3f, 4f) }
        assertTrue(standard.session.submitRecording(standard.startListening().binding, shortArrayOf(1)))
        assertTrue(standard.session.takeSystemAuthPermit())

        val strict = Fixture()
        strict.settings = strict.settings!!.copy(profile = SpeakerThresholdProfile.STRICT)
        strict.extract = { _, _ -> floatArrayOf(3f, 4f) }
        assertTrue(strict.session.submitRecording(strict.startListening().binding, shortArrayOf(1)))
        assertEquals(1, strict.session.challenge()!!.binding.attemptIndex)
        assertFalse(strict.session.takeSystemAuthPermit())
        strict.session.cancel()
    }

    @Test
    fun rejectsEveryAlteredBindingWithoutConsumingTheLiveChallenge() {
        val fixture = Fixture()
        val challenge = fixture.startListening()
        val binding = challenge.binding
        for (invalid in listOf(
            binding.copy(approvalRequestId = ApprovalVoiceRandomId(0L, 0L)),
            binding.copy(payloadSha256 = "f".repeat(64)),
            binding.copy(emergencyStopGeneration = Any()),
            binding.copy(templateRevision = binding.templateRevision + 1L),
            binding.copy(attemptIndex = binding.attemptIndex + 1),
            binding.copy(nonce = ApprovalVoiceRandomId(0L, 0L)),
            binding.copy(issuedAtNanos = binding.issuedAtNanos + 1L),
            binding.copy(deadlineNanos = binding.deadlineNanos + 1L),
        )) {
            assertFalse(fixture.session.submitRecording(invalid, shortArrayOf(1)))
        }
        assertEquals(0, fixture.asrCalls.get())
        assertEquals(0, fixture.recordingCloses.get())
        assertTrue(fixture.session.submitRecording(binding, shortArrayOf(1)))
        assertTrue(fixture.session.takeSystemAuthPermit())
    }

    @Test
    fun duplicateSubmissionCannotClearOrVerifyTheAlreadyClaimedBuffer() {
        val fixture = Fixture()
        val asrEntered = CountDownLatch(1)
        val resumeAsr = CountDownLatch(1)
        fixture.transcribe = { _, _ ->
            asrEntered.countDown()
            check(resumeAsr.await(5, TimeUnit.SECONDS))
            "012345"
        }
        val binding = fixture.startListening().binding
        val worker = Executors.newSingleThreadExecutor()
        val pcm = shortArrayOf(1)
        try {
            val result = worker.submit<Boolean> { fixture.session.submitRecording(binding, pcm) }
            assertTrue(asrEntered.await(5, TimeUnit.SECONDS))
            assertEquals(ApprovalVoicePhase.VERIFYING, fixture.session.status().phase)
            assertFalse(fixture.session.submitRecording(binding, pcm))
            assertTrue(pcm.contentEquals(shortArrayOf(1)))
            assertFalse(fixture.session.takeSystemAuthPermit())
            resumeAsr.countDown()
            assertTrue(result.get(5, TimeUnit.SECONDS))
            assertTrue(fixture.session.takeSystemAuthPermit())
            assertEquals(1, fixture.asrCalls.get())
            assertEquals(1, fixture.speakerCalls.get())
            assertEquals(1, fixture.recordingCloses.get())
        } finally {
            resumeAsr.countDown()
            worker.shutdownNow()
        }
    }

    @Test
    fun enforcesInclusiveTimeoutBoundaryEvenIfTimerDeliveryIsDelayed() {
        val fixture = Fixture()
        val binding = fixture.startListening().binding
        fixture.clock.advanceTo(binding.deadlineNanos, deliver = false)
        assertFalse(fixture.session.submitRecording(binding, shortArrayOf(1)))
        assertRejected(fixture, ApprovalVoiceRejection.TIMED_OUT)
        assertEquals(0, fixture.asrCalls.get())
        assertEquals(1, fixture.recordingCloses.get())

        val before = Fixture(deadline = 10L)
        val short = before.startListening().binding
        assertEquals(10L, short.deadlineNanos)
        before.clock.advanceTo(9L)
        assertTrue(before.session.submitRecording(short, shortArrayOf(1)))
        assertTrue(before.session.takeSystemAuthPermit())
    }

    @Test
    fun deadlinesCancelListeningOrAnUnclaimedPermitWithoutANewHostCall() {
        val listening = Fixture()
        val binding = listening.startListening().binding
        listening.clock.advanceTo(binding.deadlineNanos)
        assertRejected(listening, ApprovalVoiceRejection.TIMED_OUT)
        assertEquals(1, listening.recordingCloses.get())

        val ready = Fixture(enabled = false, deadline = 10L)
        ready.session.start()
        ready.clock.advanceTo(10L)
        assertRejected(ready, ApprovalVoiceRejection.TIMED_OUT)
    }

    @Test
    fun cancellationReleasesCaptureOnceAcrossRepeatedEventsAndCaptureFailures() {
        for ((source, rejection) in listOf(
            ApprovalVoiceCancelSource.USER to ApprovalVoiceRejection.CANCELLED,
            ApprovalVoiceCancelSource.HOST to ApprovalVoiceRejection.HOST_DESTROYED,
            ApprovalVoiceCancelSource.WORKER to ApprovalVoiceRejection.INTERRUPTED,
        )) {
            val fixture = Fixture()
            val binding = fixture.startListening().binding
            fixture.session.cancel(source)
            fixture.session.cancel(source)
            fixture.session.recordingFailed(binding)
            fixture.changeGeneration(null)
            assertRejected(fixture, rejection)
            assertEquals(1, fixture.recordingCloses.get())
        }
        val failed = Fixture()
        val binding = failed.startListening().binding
        failed.session.recordingFailed(binding)
        assertRejected(failed, ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE)
        assertEquals(1, failed.recordingCloses.get())
    }

    @Test
    fun rejectsInvalidAudioNativeErrorsAndMalformedEmbeddingsWithoutRetry() {
        for (audio in listOf(shortArrayOf(), shortArrayOf(0, 0), ShortArray(288_001) { 1 })) {
            val fixture = Fixture()
            assertTrue(fixture.session.submitRecording(fixture.startListening().binding, audio))
            assertRejected(fixture, ApprovalVoiceRejection.AUDIO_INVALID)
            assertEquals(0, fixture.asrCalls.get())
            assertTrue(audio.all { it == 0.toShort() })
        }
        val asrFailure = Fixture()
        asrFailure.transcribe = { _, _ -> throw UnsatisfiedLinkError("test") }
        assertTrue(asrFailure.session.submitRecording(asrFailure.startListening().binding, shortArrayOf(1)))
        assertRejected(asrFailure, ApprovalVoiceRejection.INFERENCE_FAILED)
        assertEquals(0, asrFailure.speakerCalls.get())

        for (embedding in listOf(null, floatArrayOf(0f, 0f), floatArrayOf(Float.NaN, 1f), floatArrayOf(1f))) {
            val fixture = Fixture()
            fixture.extract = { _, _ -> embedding }
            assertTrue(fixture.session.submitRecording(fixture.startListening().binding, shortArrayOf(1)))
            assertRejected(fixture, ApprovalVoiceRejection.INFERENCE_FAILED)
            assertEquals(1, fixture.recordingAcquires.get())
            if (embedding != null) assertTrue(embedding.all { it == 0f })
        }
    }

    @Test
    fun emergencyStopWhileAsrOrSpeakerIsRunningInvalidatesResultsImmediately() {
        for (inSpeaker in listOf(false, true)) {
            val fixture = Fixture()
            val inferenceEntered = CountDownLatch(1)
            val finishInference = CountDownLatch(1)
            val produced = floatArrayOf(1f, 0f)
            val pause: (ApprovalVoiceCancellation) -> Unit = { cancellation ->
                inferenceEntered.countDown()
                assertTrue(finishInference.await(5, TimeUnit.SECONDS))
                assertTrue(cancellation.isCancelled())
            }
            if (inSpeaker) {
                fixture.extract = { _, cancellation ->
                    pause(cancellation)
                    produced
                }
            } else {
                fixture.transcribe = { _, cancellation ->
                    pause(cancellation)
                    "012345"
                }
            }
            val binding = fixture.startListening().binding
            val pcm = shortArrayOf(1)
            val worker = Executors.newSingleThreadExecutor()
            try {
                val submitted = worker.submit<Boolean> { fixture.session.submitRecording(binding, pcm) }
                assertTrue(inferenceEntered.await(5, TimeUnit.SECONDS))
                fixture.changeGeneration(null)
                assertFalse(submitted.isDone)
                assertRejected(fixture, ApprovalVoiceRejection.EMERGENCY_STOP)
                assertEquals(1, fixture.recordingCloses.get())
                fixture.changeGeneration(Any())
                finishInference.countDown()
                assertTrue(submitted.get(5, TimeUnit.SECONDS))
                assertRejected(fixture, ApprovalVoiceRejection.EMERGENCY_STOP)
                assertTrue(pcm.all { it == 0.toShort() })
                if (inSpeaker) assertTrue(produced.all { it == 0f }) else assertEquals(0, fixture.speakerCalls.get())
            } finally {
                finishInference.countDown()
                worker.shutdownNow()
            }
        }
    }

    @Test
    fun deadlineDuringVerificationWinsOverAnOtherwiseSuccessfulAsrResult() {
        val fixture = Fixture(deadline = 30L)
        val binding = fixture.startListening().binding
        fixture.transcribe = { _, cancellation ->
            fixture.clock.advanceTo(binding.deadlineNanos)
            assertTrue(cancellation.isCancelled())
            "012345"
        }
        assertTrue(fixture.session.submitRecording(binding, shortArrayOf(1)))
        assertRejected(fixture, ApprovalVoiceRejection.TIMED_OUT)
        assertEquals(0, fixture.speakerCalls.get())
        assertEquals(1, fixture.recordingCloses.get())
    }

    @Test
    fun workerInterruptionRevokesTheRequestAndPreservesTheInterruptFlag() {
        val fixture = Fixture()
        val binding = fixture.startListening().binding
        fixture.transcribe = { _, _ -> throw InterruptedException() }
        val worker = Executors.newSingleThreadExecutor()
        try {
            val interrupted = worker.submit<Boolean> {
                fixture.session.submitRecording(binding, shortArrayOf(1)) && Thread.currentThread().isInterrupted
            }
            assertTrue(interrupted.get(5, TimeUnit.SECONDS))
            assertRejected(fixture, ApprovalVoiceRejection.INTERRUPTED)
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun cancellationDuringPreflightDisposesLateLeaseAndSkipsSubsequentPorts() {
        val readingTemplate = Fixture()
        readingTemplate.onLoadTemplate = { readingTemplate.session.cancel(ApprovalVoiceCancelSource.HOST) }
        readingTemplate.session.start()
        assertRejected(readingTemplate, ApprovalVoiceRejection.HOST_DESTROYED)
        assertEquals(0, readingTemplate.modelReads.get())
        assertEquals(0, readingTemplate.recordingAcquires.get())

        val acquiring = Fixture()
        acquiring.onAcquire = { acquiring.changeGeneration(null) }
        acquiring.session.start()
        assertRejected(acquiring, ApprovalVoiceRejection.EMERGENCY_STOP)
        assertEquals(1, acquiring.recordingAcquires.get())
        assertEquals(1, acquiring.recordingCloses.get())
    }

    @Test
    fun invalidatesOnSettingsTemplateAndEmergencyGenerationChangesBeforePermitClaim() {
        val config = Fixture(enabled = false)
        config.session.start()
        config.settings = config.settings!!.copy(revision = 2L)
        config.configObservers.forEach { it() }
        assertRejected(config, ApprovalVoiceRejection.CONFIGURATION_CHANGED)

        val template = Fixture()
        val binding = template.startListening().binding
        assertTrue(template.session.submitRecording(binding, shortArrayOf(1)))
        template.templateRevision++
        assertFalse(template.session.takeSystemAuthPermit())
        assertRejected(template, ApprovalVoiceRejection.TEMPLATE_CHANGED)

        val reset = Fixture(enabled = false)
        reset.session.start()
        reset.generation = Any()
        assertFalse(reset.session.takeSystemAuthPermit())
        assertRejected(reset, ApprovalVoiceRejection.EMERGENCY_STOP)

        val alreadyStopped = Fixture(enabled = false)
        alreadyStopped.changeGeneration(null)
        alreadyStopped.session.start()
        assertRejected(alreadyStopped, ApprovalVoiceRejection.EMERGENCY_STOP)
    }

    @Test
    fun failsClosedIfSetupHasExpiredOrObserverRegistrationFails() {
        val expired = Fixture(deadline = 0L)
        expired.session.start()
        assertRejected(expired, ApprovalVoiceRejection.TIMED_OUT)
        val badRequest = Fixture(payload = "invalid")
        badRequest.session.start()
        assertRejected(badRequest, ApprovalVoiceRejection.INVALID_REQUEST)
        val scheduler = Fixture()
        scheduler.clock.failSchedule = true
        scheduler.session.start()
        assertRejected(scheduler, ApprovalVoiceRejection.DEPENDENCY_FAILURE)
    }

    private fun assertRejected(fixture: Fixture, reason: ApprovalVoiceRejection) {
        assertEquals(ApprovalVoiceStatus(ApprovalVoicePhase.REJECTED, reason), fixture.session.status())
        assertFalse(fixture.session.takeSystemAuthPermit())
        assertNull(fixture.session.challenge())
        assertEquals(0, fixture.stopObservers.size)
        assertEquals(0, fixture.configObservers.size)
    }

    private class ManualClock : ApprovalVoiceClock {
        data class Timer(val deadline: Long, val callback: () -> Unit)

        val timers: CopyOnWriteArrayList<Timer> = CopyOnWriteArrayList()
        var failSchedule: Boolean = false
        @Volatile private var now = 0L

        override fun nowNanos(): Long = now

        override fun schedule(deadlineNanos: Long, onDeadline: () -> Unit): ApprovalVoiceSubscription {
            check(!failSchedule)
            val timer = Timer(deadlineNanos, onDeadline)
            timers.add(timer)
            return ApprovalVoiceSubscription { timers.remove(timer) }
        }

        fun advanceTo(instant: Long, deliver: Boolean = true) {
            now = instant
            if (deliver) timers.filter { it.deadline - instant <= 0L }.forEach { it.callback() }
        }
    }

    private class Fixture(
        enabled: Boolean = true,
        deadline: Long = 120_000_000_000L,
        payload: String = TEST_VOICE_PAYLOAD_SHA256,
    ) {
        val clock: ManualClock = ManualClock()
        private val initialGeneration = Any()
        @Volatile var generation: Any? = initialGeneration
        val stopObservers: CopyOnWriteArrayList<() -> Unit> = CopyOnWriteArrayList()
        val configObservers: CopyOnWriteArrayList<() -> Unit> = CopyOnWriteArrayList()
        var settings: ApprovalVoiceConfiguration? = ApprovalVoiceConfiguration(enabled, 1L, SpeakerThresholdPolicy())
        var templateRevision: Long = 1L
        var template: SpeakerTemplate? = SpeakerTemplate.enroll(templateRevision, MODEL, List(4) { floatArrayOf(1f, 0f) })
        var speakerModel: ApprovalVoiceSpeakerModel? = ApprovalVoiceSpeakerModel(MODEL, 2)
        var asrReady: Boolean = true
        var microphoneAvailable: Boolean = true
        var onAcquire: () -> Unit = {}
        var onLoadTemplate: () -> Unit = {}
        var transcribe: (ShortArray, ApprovalVoiceCancellation) -> CharSequence? = { _, _ -> "012345" }
        var extract: (ShortArray, ApprovalVoiceCancellation) -> FloatArray? = { _, _ -> floatArrayOf(1f, 0f) }
        val recordingAcquires: AtomicInteger = AtomicInteger()
        val recordingCloses: AtomicInteger = AtomicInteger()
        val templateLoads: AtomicInteger = AtomicInteger()
        val modelReads: AtomicInteger = AtomicInteger()
        val asrChecks: AtomicInteger = AtomicInteger()
        val asrCalls: AtomicInteger = AtomicInteger()
        val speakerCalls: AtomicInteger = AtomicInteger()

        val session: ApprovalVoiceSession = ApprovalVoiceSession(
            payloadSha256 = payload,
            expectedGeneration = initialGeneration,
            approvalDeadlineNanos = deadline,
            clock = clock,
            recording = ApprovalVoiceRecordingPort {
                recordingAcquires.incrementAndGet()
                onAcquire()
                if (microphoneAvailable) ApprovalVoiceSubscription { recordingCloses.incrementAndGet() } else null
            },
            asr = object : ApprovalVoiceAsrPort {
                override fun isReady(): Boolean {
                    asrChecks.incrementAndGet()
                    return asrReady
                }

                override fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharSequence? {
                    asrCalls.incrementAndGet()
                    return this@Fixture.transcribe(pcm, cancellation)
                }
            },
            speaker = object : ApprovalVoiceSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel? {
                    modelReads.incrementAndGet()
                    return speakerModel
                }

                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? {
                    speakerCalls.incrementAndGet()
                    return this@Fixture.extract(pcm, cancellation)
                }
            },
            templates = object : ApprovalVoiceTemplatePort {
                override fun load(): SpeakerTemplate? {
                    templateLoads.incrementAndGet()
                    onLoadTemplate()
                    return template
                }

                override fun currentRevision(): Long = templateRevision
            },
            configuration = object : ApprovalVoiceConfigurationPort {
                override fun load(): ApprovalVoiceConfiguration? = settings
                override fun currentRevision(): Long? = settings?.revision
                override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription {
                    configObservers.add(onChange)
                    return ApprovalVoiceSubscription { configObservers.remove(onChange) }
                }
            },
            emergencyStop = object : ApprovalVoiceEmergencyStop {
                override fun generation(): Any? = this@Fixture.generation
                override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription {
                    stopObservers.add(onChange)
                    return ApprovalVoiceSubscription { stopObservers.remove(onChange) }
                }
            },
            challenges = ApprovalVoiceChallengeGenerator(
                ScriptedApprovalVoiceRandom(12_345, 654_321), RecentApprovalVoiceCodes(),
            ),
        )

        fun startListening(): ApprovalVoiceChallenge {
            session.start()
            return requireNotNull(session.challenge())
        }

        fun changeGeneration(next: Any?) {
            generation = next
            stopObservers.forEach { it() }
        }

        companion object {
            val MODEL: SpeakerModelIdentity = SpeakerThresholdPolicy.CAMPPLUS_V1
        }
    }
}
