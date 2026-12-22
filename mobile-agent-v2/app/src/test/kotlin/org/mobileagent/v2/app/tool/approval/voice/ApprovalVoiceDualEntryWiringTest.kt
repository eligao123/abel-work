package org.mobileagent.v2.app.tool.approval.voice

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.mobileagent.v2.app.L2ApprovalActivity
import org.mobileagent.v2.app.L2ApprovalResult
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalWaitGate

class ApprovalVoiceDualEntryWiringTest {
    @Test
    fun invalidationCancelsEveryRegisteredEntryOnceAndRejectsLateRegistration() {
        val registry = ApprovalVoiceSessionRegistry()
        val highRiskCancellations = AtomicInteger()
        val ledgerCancellations = AtomicInteger()
        val generation = registry.currentGeneration()

        assertNotNull(registry.track(generation) { _: ApprovalVoiceRejection -> highRiskCancellations.incrementAndGet() })
        assertNotNull(registry.track(generation) { _: ApprovalVoiceRejection -> ledgerCancellations.incrementAndGet() })
        assertEquals(2, registry.activeCount())

        registry.cancelAll()
        registry.cancelAll()

        assertEquals(1, highRiskCancellations.get())
        assertEquals(1, ledgerCancellations.get())
        assertEquals(0, registry.activeCount())
        assertNull(registry.track(generation) { _: ApprovalVoiceRejection -> fail<Unit>("stale approval must not register") })
    }

    @Test
    fun closingRegistrationRemovesOnlyItsOwnCancellation() {
        val registry = ApprovalVoiceSessionRegistry()
        val firstCancellation = AtomicInteger()
        val secondCancellation = AtomicInteger()
        val first = registry.track(registry.currentGeneration()) { _: ApprovalVoiceRejection -> firstCancellation.incrementAndGet() }!!
        registry.track(registry.currentGeneration()) { _: ApprovalVoiceRejection -> secondCancellation.incrementAndGet() }

        first.close()
        first.close()
        registry.cancelAll()

        assertEquals(0, firstCancellation.get())
        assertEquals(1, secondCancellation.get())
    }

    @Test
    fun oneTimeSystemPermitIsBoundToItsEntryRequestAndConsumedOnlyOnce() {
        val registry = ApprovalVoiceSessionRegistry()
        val emergencyStopBus = EmergencyStopBus()
        val generation = emergencyStopBus.dispatchGeneration()!!
        val registryGeneration = registry.currentGeneration()
        val sessionId = ApprovalVoiceRandomId(10L, 11L)
        val highRiskKey = ApprovalVoiceAttemptKey(ApprovalVoiceEntry.HIGH_RISK_BINDING, "call-1")
        val ledgerKey = ApprovalVoiceAttemptKey(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER, "action-1")
        val permit = ApprovalVoiceSystemAuthPermit(
            highRiskKey,
            sessionId,
            generation,
            registryGeneration,
            emergencyStopBus,
            registry,
        )

        assertFalse(permit.consumeBeforeSigning(highRiskKey, ApprovalVoiceRandomId(12L, 13L)))
        assertFalse(permit.consumeBeforeSigning(ledgerKey, sessionId))
        assertTrue(permit.consumeBeforeSigning(highRiskKey, sessionId))
        assertFalse(permit.consumeBeforeSigning(highRiskKey, sessionId))
    }

    @Test
    fun emergencyStopAndRegistryRevocationInvalidateUnconsumedPermit() {
        val emergencyStopBus = EmergencyStopBus()
        val registry = ApprovalVoiceSessionRegistry()
        val requestKey = ApprovalVoiceAttemptKey(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER, "action-2")
        val sessionId = ApprovalVoiceRandomId(14L, 15L)
        val permit = ApprovalVoiceSystemAuthPermit(
            requestKey,
            sessionId,
            emergencyStopBus.dispatchGeneration()!!,
            registry.currentGeneration(),
            emergencyStopBus,
            registry,
        )

        emergencyStopBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)

        assertFalse(permit.consumeBeforeSigning(requestKey, sessionId))
    }

    @Test
    fun configurationOrTemplateRevocationFencesUnconsumedPermitGeneration() {
        val emergencyStopBus = EmergencyStopBus()
        val registry = ApprovalVoiceSessionRegistry()
        val requestKey = ApprovalVoiceAttemptKey(ApprovalVoiceEntry.HIGH_RISK_BINDING, "call-2")
        val sessionId = ApprovalVoiceRandomId(16L, 17L)
        val permit = ApprovalVoiceSystemAuthPermit(
            requestKey,
            sessionId,
            emergencyStopBus.dispatchGeneration()!!,
            registry.currentGeneration(),
            emergencyStopBus,
            registry,
        )

        registry.cancelAll()

        assertFalse(permit.consumeBeforeSigning(requestKey, sessionId))
        assertNull(permit.consumeAndRunBeforeSigning<String>(requestKey, sessionId) {
            fail<String>("revoked permit must not sign")
            "signed"
        })
    }

    @Test
    fun bothApprovalEntriesShareVoicePreflightAndRequestBoundSingleUsePermit() {
        for (entry in ApprovalVoiceEntry.values()) {
            val fixture = SessionFixture(enabled = true)
            fixture.session.start()
            val challenge = requireNotNull(fixture.session.challenge())
            fixture.transcriptDigits = challenge.displayDigits()
            assertTrue(fixture.session.submitRecording(challenge.binding, shortArrayOf(7)))
            assertEquals(ApprovalVoicePhase.READY, fixture.session.status().phase)
            assertTrue(requireNotNull(fixture.transcriptDigits).all { it == '\u0000' })
            assertTrue(requireNotNull(fixture.extractedEmbedding).all { it == 0f })

            val permit = requireNotNull(
                ApprovalVoiceSystemAuthPermitIssuer(fixture.bus, fixture.registry).issue(
                    fixture.key(entry),
                    fixture.session,
                    fixture.generation,
                    fixture.registry.currentGeneration(),
                ),
            )

            val sessionId = requireNotNull(fixture.session.requestId())
            assertTrue(permit.consumeBeforeSigning(fixture.key(entry), sessionId))
            assertFalse(permit.consumeBeforeSigning(fixture.key(entry), sessionId))
            assertFalse(permit.consumeBeforeSigning(fixture.otherKey(entry), sessionId))
        }
    }

    @Test
    fun bothEntriesConsumePermitAtomicallyWithSigningOnlyOnce() {
        for (entry in ApprovalVoiceEntry.values()) {
            val fixture = SessionFixture(enabled = true)
            fixture.session.start()
            val challenge = requireNotNull(fixture.session.challenge())
            fixture.transcriptDigits = challenge.displayDigits()
            assertTrue(fixture.session.submitRecording(challenge.binding, shortArrayOf(9)))
            val permit = requireNotNull(fixture.issuePermit(entry))
            val requestKey = fixture.key(entry)
            val sessionId = requireNotNull(fixture.session.requestId())
            val signatures = AtomicInteger()

            assertEquals(
                "signed",
                permit.consumeAndRunBeforeSigning<String>(requestKey, sessionId) {
                    signatures.incrementAndGet()
                    "signed"
                },
            )
            assertNull(permit.consumeAndRunBeforeSigning<String>(requestKey, sessionId) {
                signatures.incrementAndGet()
                "duplicate"
            })
            assertEquals(1, signatures.get())
        }
    }

    @Test
    fun emergencyStopBeforeSigningRejectsCallbackWithoutSigning() {
        val fixture = SessionFixture(enabled = true)
        fixture.session.start()
        val challenge = requireNotNull(fixture.session.challenge())
        fixture.transcriptDigits = challenge.displayDigits()
        assertTrue(fixture.session.submitRecording(challenge.binding, shortArrayOf(4)))
        val permit = requireNotNull(fixture.issuePermit(ApprovalVoiceEntry.HIGH_RISK_BINDING))
        val signatures = AtomicInteger()
        fixture.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)

        val result = permit.consumeAndRunBeforeSigning<String>(
            fixture.key(ApprovalVoiceEntry.HIGH_RISK_BINDING),
            requireNotNull(fixture.session.requestId()),
        ) {
            signatures.incrementAndGet()
            "signed"
        }

        assertNull(result)
        assertEquals(0, signatures.get())
    }

    @Test
    fun emergencyStopIsSerializedWithAtomicSigningCriticalSection() {
        val fixture = SessionFixture(enabled = true)
        fixture.session.start()
        val challenge = requireNotNull(fixture.session.challenge())
        fixture.transcriptDigits = challenge.displayDigits()
        assertTrue(fixture.session.submitRecording(challenge.binding, shortArrayOf(2)))
        val permit = requireNotNull(fixture.issuePermit(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER))
        val requestKey = fixture.key(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER)
        val sessionId = requireNotNull(fixture.session.requestId())
        val enteredSigning = CountDownLatch(1)
        val finishSigning = CountDownLatch(1)
        val killStarted = CountDownLatch(1)
        val killNotified = CountDownLatch(1)
        val signatures = AtomicInteger()
        val executor = Executors.newFixedThreadPool(2)
        fixture.bus.addListener { killNotified.countDown() }
        try {
            val signing = executor.submit<String?> {
                permit.consumeAndRunBeforeSigning<String>(requestKey, sessionId) {
                    enteredSigning.countDown()
                    check(finishSigning.await(5, TimeUnit.SECONDS))
                    signatures.incrementAndGet()
                    "signed"
                }
            }
            assertTrue(enteredSigning.await(5, TimeUnit.SECONDS))
            val stopping = executor.submit {
                killStarted.countDown()
                fixture.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            }
            assertTrue(killStarted.await(5, TimeUnit.SECONDS))
            assertFalse(killNotified.await(50, TimeUnit.MILLISECONDS))
            assertFalse(fixture.bus.isKilled())
            finishSigning.countDown()

            assertEquals("signed", signing.get(5, TimeUnit.SECONDS))
            stopping.get(5, TimeUnit.SECONDS)
            assertTrue(killNotified.await(1, TimeUnit.SECONDS))
            assertTrue(fixture.bus.isKilled())
            assertEquals(1, signatures.get())
        } finally {
            finishSigning.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun activityFacingStateContainsOnlyBoundedEnumsAndTiming() {
        val state = ApprovalVoiceActivityState(
            ApprovalVoicePhase.REJECTED,
            ApprovalVoiceRejection.INFERENCE_FAILED,
            0L,
            null,
        )
        val rendered = state.toString()

        assertTrue(rendered.contains(ApprovalVoicePhase.REJECTED.name))
        assertTrue(rendered.contains(ApprovalVoiceRejection.INFERENCE_FAILED.name))
        assertFalse(rendered.contains("246810"))
        assertFalse(rendered.contains("transcript"))
        assertFalse(rendered.contains("embedding"))
        assertFalse(rendered.contains("similarity"))
    }

    @Test
    fun approvalLaunchAndResultProjectionsExcludeVoiceSecretsForBothEntries() {
        val secretCode = "246810"
        val secretTranscript = secretCode
        val secretPcm = shortArrayOf(17, -19).contentToString()
        val secretEmbedding = floatArrayOf(1f, 0f).contentToString()
        val secretSimilarity = "1.0"

        for (entry in ApprovalVoiceEntry.values()) {
            val fixture = SessionFixture(enabled = true)
            fixture.session.start()
            val challenge = requireNotNull(fixture.session.challenge())
            fixture.transcriptDigits = challenge.displayDigits()
            val capture = shortArrayOf(17, -19)
            assertTrue(fixture.session.submitRecording(challenge.binding, capture))
            val permit = requireNotNull(fixture.issuePermit(entry))
            val launchExtras = when (entry) {
                ApprovalVoiceEntry.HIGH_RISK_BINDING -> L2ApprovalActivity.safeLaunchExtras(callId = "opaque-call")
                ApprovalVoiceEntry.DURABLE_ACTION_LEDGER -> L2ApprovalActivity.safeLaunchExtras(actionId = "opaque-action")
            }
            val activityState = ApprovalVoiceActivityState(
                ApprovalVoicePhase.READY,
                null,
                0L,
                null,
            )
            val refusalResult = L2ApprovalResult.refused(ApprovalVoiceRejection.INFERENCE_FAILED.name)
            val outwardValues = listOf(
                launchExtras.toString(),
                activityState.toString(),
                refusalResult.toString(),
                fixture.key(entry).toString(),
                challenge.toString(),
                challenge.binding.toString(),
                permit.toString(),
            )

            assertEquals(1, launchExtras.size)
            assertTrue(launchExtras.values.single().startsWith("opaque-"))
            assertTrue(outwardValues.none { it.contains(secretCode) })
            assertTrue(outwardValues.none { it.contains(secretTranscript) })
            assertTrue(outwardValues.none { it.contains(secretPcm) })
            assertTrue(outwardValues.none { it.contains(secretEmbedding) })
            assertTrue(outwardValues.none { it.contains(secretSimilarity) })
            assertEquals(ApprovalVoicePhase.READY, activityState.phase)
            assertEquals(ApprovalVoiceRejection.INFERENCE_FAILED.name, refusalResult.failureReason)
            assertTrue(capture.all { it == 0.toShort() })
            assertTrue(requireNotNull(fixture.extractedEmbedding).all { it == 0f })
        }
    }

    @Test
    fun offModeKeepsTheExistingOneShotSystemAuthenticationPathForBothEntries() {
        for (entry in ApprovalVoiceEntry.values()) {
            val fixture = SessionFixture(enabled = false)
            fixture.session.start()

            assertEquals(ApprovalVoicePhase.READY, fixture.session.status().phase)
            assertNull(fixture.session.challenge())
            assertNull(
                ApprovalVoiceSystemAuthPermitIssuer(fixture.bus, fixture.registry).issue(
                    fixture.key(entry),
                    fixture.session,
                    fixture.generation,
                    fixture.registry.currentGeneration(),
                ),
            )
            assertTrue(fixture.session.takeSystemAuthPermit())
            assertFalse(fixture.session.takeSystemAuthPermit())
            assertEquals(0, fixture.templateReads.get())
            assertEquals(0, fixture.modelReads.get())
            assertEquals(entry, fixture.key(entry).entry)
        }
    }

    @Test
    fun preflightFailureAndTemplateRemovalDenyPermitForBothEntries() {
        for (entry in ApprovalVoiceEntry.values()) {
            val failedInference = SessionFixture(enabled = true, asrAvailable = false)
            failedInference.session.start()
            assertEquals(ApprovalVoicePhase.REJECTED, failedInference.session.status().phase)
            assertNull(failedInference.issuePermit(entry))

            val missingModel = SessionFixture(enabled = true, speakerAvailable = false)
            missingModel.session.start()
            assertEquals(ApprovalVoicePhase.REJECTED, missingModel.session.status().phase)
            assertNull(missingModel.issuePermit(entry))

            val removedTemplate = SessionFixture(enabled = true)
            removedTemplate.session.start()
            val challenge = requireNotNull(removedTemplate.session.challenge())
            removedTemplate.transcriptDigits = challenge.displayDigits()
            assertTrue(removedTemplate.session.submitRecording(challenge.binding, shortArrayOf(3)))
            removedTemplate.templateRevision = null
            assertNull(removedTemplate.issuePermit(entry))
        }
    }

    @Test
    fun emergencyStopDuringRecordingRevokesSessionAndReleasesCaptureOnce() {
        val fixture = SessionFixture(enabled = true)
        fixture.registry.track(fixture.session)
        fixture.session.start()
        val challenge = requireNotNull(fixture.session.challenge())

        fixture.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)

        assertEquals(ApprovalVoiceRejection.EMERGENCY_STOP, fixture.session.status().rejection)
        assertEquals(1, fixture.recordingCloses.get())
        assertFalse(fixture.session.submitRecording(challenge.binding, shortArrayOf(8)))
        assertNull(fixture.issuePermit(ApprovalVoiceEntry.HIGH_RISK_BINDING))
    }

    @Test
    fun registryRevocationDuringSlowInferenceDropsLateResultAndClearsPcm() {
        val fixture = SessionFixture(enabled = true)
        fixture.registry.track(fixture.session)
        fixture.session.start()
        val challenge = requireNotNull(fixture.session.challenge())
        fixture.transcriptDigits = challenge.displayDigits()
        val inferenceEntered = CountDownLatch(1)
        val resumeInference = CountDownLatch(1)
        fixture.beforeTranscribe = {
            inferenceEntered.countDown()
            check(resumeInference.await(5, TimeUnit.SECONDS))
        }
        val pcm = shortArrayOf(6, 2)
        val executor = Executors.newSingleThreadExecutor()
        try {
            val submit = executor.submit<Boolean> { fixture.session.submitRecording(challenge.binding, pcm) }
            assertTrue(inferenceEntered.await(5, TimeUnit.SECONDS))
            fixture.registry.cancelAll(ApprovalVoiceRejection.MODEL_UNAVAILABLE)
            resumeInference.countDown()
            assertTrue(submit.get(5, TimeUnit.SECONDS))
            assertEquals(ApprovalVoiceRejection.MODEL_UNAVAILABLE, fixture.session.status().rejection)
            assertTrue(pcm.all { it == 0.toShort() })
            assertNull(fixture.issuePermit(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER))
        } finally {
            resumeInference.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun emergencyStopWakesApprovalWaitGateAndInvalidatesIssuedPermit() {
        val fixture = SessionFixture(enabled = true)
        fixture.session.start()
        val challenge = requireNotNull(fixture.session.challenge())
        fixture.transcriptDigits = challenge.displayDigits()
        assertTrue(fixture.session.submitRecording(challenge.binding, shortArrayOf(5)))
        val permit = requireNotNull(fixture.issuePermit(ApprovalVoiceEntry.HIGH_RISK_BINDING))
        val waitGate = HighRiskApprovalWaitGate()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val waiting = executor.submit<Any?> { waitGate.await(System.nanoTime() + TimeUnit.SECONDS.toNanos(10)) }
            waitGate.cancel()
            assertNull(waiting.get(1, TimeUnit.SECONDS))
            fixture.bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertFalse(
                permit.consumeBeforeSigning(
                    fixture.key(ApprovalVoiceEntry.HIGH_RISK_BINDING),
                    requireNotNull(fixture.session.requestId()),
                ),
            )
        } finally {
            executor.shutdownNow()
        }
    }

    private class SessionFixture(
        enabled: Boolean,
        asrAvailable: Boolean = true,
        speakerAvailable: Boolean = true,
    ) {
        val bus: EmergencyStopBus = EmergencyStopBus()
        val generation: Any = requireNotNull(bus.dispatchGeneration())
        val registry: ApprovalVoiceSessionRegistry = ApprovalVoiceSessionRegistry()
        val model: SpeakerModelIdentity = SpeakerThresholdPolicy.CAMPPLUS_V1
        val keySalt: String = "voice-test"
        val template: SpeakerTemplate = requireNotNull(
            SpeakerTemplate.enroll(1L, model, List(4) { floatArrayOf(1f, 0f) }),
        )
        var templateRevision: Long? = 1L
        val templateReads: AtomicInteger = AtomicInteger()
        val modelReads: AtomicInteger = AtomicInteger()
        val recordingCloses: AtomicInteger = AtomicInteger()
        var beforeTranscribe: () -> Unit = {}
        var transcriptDigits: CharArray? = null
        var extractedEmbedding: FloatArray? = null
        private val clock: ApprovalVoiceClock = object : ApprovalVoiceClock {
            override fun nowNanos(): Long = 0L
            override fun schedule(deadlineNanos: Long, onDeadline: () -> Unit): ApprovalVoiceSubscription =
                ApprovalVoiceSubscription { }
        }
        private val settings: ApprovalVoiceConfiguration = ApprovalVoiceConfiguration(
            enabled,
            1L,
            SpeakerThresholdPolicy(),
        )
        val session: ApprovalVoiceSession = ApprovalVoiceSession(
            payloadSha256 = "a".repeat(64),
            expectedGeneration = generation,
            approvalDeadlineNanos = 60_000_000_000L,
            clock = clock,
            recording = ApprovalVoiceRecordingPort { ApprovalVoiceSubscription { recordingCloses.incrementAndGet() } },
            asr = object : ApprovalVoiceAsrPort {
                override fun isReady(): Boolean = asrAvailable
                override fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharSequence? {
                    beforeTranscribe()
                    val digits = transcriptDigits ?: return null
                    return try { digits.concatToString() } finally { digits.fill('\u0000') }
                }
            },
            speaker = object : ApprovalVoiceSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel? {
                    modelReads.incrementAndGet()
                    return if (speakerAvailable) ApprovalVoiceSpeakerModel(model, 2) else null
                }
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray =
                    floatArrayOf(1f, 0f).also { extractedEmbedding = it }
            },
            templates = object : ApprovalVoiceTemplatePort {
                override fun load(): SpeakerTemplate? {
                    templateReads.incrementAndGet()
                    return template.takeIf { templateRevision != null }
                }
                override fun currentRevision(): Long? = templateRevision
            },
            configuration = object : ApprovalVoiceConfigurationPort {
                override fun load(): ApprovalVoiceConfiguration = settings
                override fun currentRevision(): Long = settings.revision
                override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription =
                    ApprovalVoiceSubscription { }
            },
            emergencyStop = object : ApprovalVoiceEmergencyStop {
                override fun generation(): Any? = bus.dispatchGeneration()
                override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription {
                    bus.addListener(onChange)
                    return ApprovalVoiceSubscription { bus.removeListener(onChange) }
                }
            },
            challenges = ApprovalVoiceChallengeGenerator(
                ScriptedApprovalVoiceRandom(246_810, 135_791),
                RecentApprovalVoiceCodes(),
            ),
        )

        fun key(entry: ApprovalVoiceEntry): ApprovalVoiceAttemptKey = when (entry) {
            ApprovalVoiceEntry.HIGH_RISK_BINDING -> ApprovalVoiceAttemptKey(entry, "$keySalt-call")
            ApprovalVoiceEntry.DURABLE_ACTION_LEDGER -> ApprovalVoiceAttemptKey(entry, "$keySalt-action")
        }

        fun otherKey(entry: ApprovalVoiceEntry): ApprovalVoiceAttemptKey = ApprovalVoiceAttemptKey(entry, "other")

        fun issuePermit(entry: ApprovalVoiceEntry): ApprovalVoiceSystemAuthPermit? =
            ApprovalVoiceSystemAuthPermitIssuer(bus, registry).issue(
                key(entry), session, generation, registry.currentGeneration(),
            )
    }
}
