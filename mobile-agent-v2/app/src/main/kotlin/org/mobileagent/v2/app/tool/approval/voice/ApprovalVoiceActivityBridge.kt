package org.mobileagent.v2.app.tool.approval.voice

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

enum class ApprovalVoiceEntry { HIGH_RISK_BINDING, DURABLE_ACTION_LEDGER }

/** Opaque in-memory key. It is never serialized into an Intent, Bundle, log, or audit record. */
data class ApprovalVoiceAttemptKey(val entry: ApprovalVoiceEntry, internal val value: String) {
    override fun toString(): String = "ApprovalVoiceAttemptKey(${entry.name})"
}

/** Safe state exposed to an Activity. It deliberately contains no transcript or score. */
data class ApprovalVoiceActivityState(
    val phase: ApprovalVoicePhase,
    val rejection: ApprovalVoiceRejection?,
    val remainingMillis: Long,
    val attemptIndex: Int?,
)

/**
 * In-memory bridge for the approval Activity. Challenge digits are returned only to the
 * foreground callback as a mutable char array. The caller must clear its copy after display.
 */
class ApprovalVoiceActivityBridge(
    private val models: ApprovalVoiceModels,
    private val capture: AndroidApprovalAudioCapture,
    private val templates: VoiceTemplateStore,
    private val registry: ApprovalVoiceSessionRegistry,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val onApprovalCaptureRequested: () -> Unit = {},
) {
    private val attempts: MutableMap<ApprovalVoiceAttemptKey, Attempt> = ConcurrentHashMap()

    fun begin(
        key: ApprovalVoiceAttemptKey,
        payloadSha256: String,
        deadlineNanos: Long,
        onStateChanged: (ApprovalVoiceActivityState) -> Unit = {},
    ): ApprovalVoiceAttempt? {
        if (emergencyStopBus.isKilled() || key.value.isBlank()) return null
        val configuration = runCatching { templates.loadConfiguration() }.getOrNull()
        val enabled = configuration?.enabled ?: return null
        val generation = emergencyStopBus.dispatchGeneration() ?: return null
        val registryGeneration = registry.currentGeneration()
        val inferenceLock = ReentrantLock()
        var inference: SherpaApprovalVoiceInference? = null
        var activeInferenceCalls: Int = 0
        var inferenceCloseRequested: Boolean = false
        val cancelled = AtomicBoolean(false)
        val attemptRef = AtomicReference<Attempt?>(null)

        fun inferenceOrNull(): SherpaApprovalVoiceInference? = inferenceLock.withLock {
            if (inferenceCloseRequested || cancelled.get() || emergencyStopBus.dispatchGeneration() !== generation) return null
            inference?.takeIf(SherpaApprovalVoiceInference::isReady)?.let { return it }
            val verified = models.acquire {
                registry.cancelAll()
            } ?: return null
            SherpaApprovalVoiceInference(verified).also { inference = it }
        }

        fun closeInference() {
            inferenceLock.withLock {
                inferenceCloseRequested = true
                if (activeInferenceCalls == 0) {
                    inference?.close()
                    inference = null
                }
            }
        }

        fun <T> useInference(operation: (SherpaApprovalVoiceInference) -> T): T? {
            val active = inferenceLock.withLock {
                val resolved = inferenceOrNull() ?: return null
                activeInferenceCalls += 1
                resolved
            }
            return try {
                operation(active)
            } catch (_: Exception) {
                null
            } finally {
                inferenceLock.withLock {
                    activeInferenceCalls -= 1
                    if (inferenceCloseRequested && activeInferenceCalls == 0) {
                        inference?.close()
                        inference = null
                    }
                }
            }
        }

        val clock = object : ApprovalVoiceClock {
            private val handler: Handler = Handler(Looper.getMainLooper())
            override fun nowNanos(): Long = SystemClock.elapsedRealtimeNanos()
            override fun schedule(deadlineNanos: Long, onDeadline: () -> Unit): ApprovalVoiceSubscription {
                val active = AtomicBoolean(true)
                val runnable = Runnable { if (active.compareAndSet(true, false)) onDeadline() }
                val delayNanos = (deadlineNanos - nowNanos()).coerceAtLeast(0L)
                handler.postDelayed(runnable, (delayNanos / 1_000_000L).coerceAtLeast(0L))
                return ApprovalVoiceSubscription {
                    if (active.compareAndSet(true, false)) handler.removeCallbacks(runnable)
                }
            }
        }
        val emergency = object : ApprovalVoiceEmergencyStop {
            override fun generation(): Any? = emergencyStopBus.dispatchGeneration()
            override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription {
                emergencyStopBus.addListener(onChange)
                return ApprovalVoiceSubscription { emergencyStopBus.removeListener(onChange) }
            }
        }
        val configurationPort = object : ApprovalVoiceConfigurationPort {
            override fun load(): ApprovalVoiceConfiguration? {
                val base = templates.configurationPort.load() ?: return null
                val activeIdentity = useInference(SherpaApprovalVoiceInference::verifiedModel)?.identity
                    ?: return base
                val knownModelIds = DefaultLocalModelManifest.VOICEPRINT_MODELS.map { it.modelId }.toSet() +
                    SpeakerThresholdPolicy.CAMPPLUS_V1.modelId
                if (activeIdentity.modelId !in knownModelIds) return base
                val currentPolicy = base.thresholdPolicy
                return if (currentPolicy?.thresholdFor(activeIdentity, base.profile) == null) {
                    base.copy(thresholdPolicy = SpeakerThresholdPolicy.forModel(activeIdentity))
                } else {
                    base
                }
            }

            override fun currentRevision(): Long? = templates.configurationPort.currentRevision()

            override fun observeChanges(onChange: () -> Unit): ApprovalVoiceSubscription =
                templates.configurationPort.observeChanges(onChange)
        }
        val session = ApprovalVoiceSession(
            payloadSha256 = payloadSha256,
            expectedGeneration = generation,
            approvalDeadlineNanos = deadlineNanos,
            clock = clock,
            recording = ApprovalVoiceRecordingPort {
                if (cancelled.get() || emergencyStopBus.dispatchGeneration() !== generation) return@ApprovalVoiceRecordingPort null
                onApprovalCaptureRequested()
                val lease = capture.tryAcquireApprovalLease() ?: return@ApprovalVoiceRecordingPort null
                cancelled.set(false)
                ApprovalVoiceSubscription {
                    cancelled.set(true)
                    lease.close()
                }
            },
            asr = object : ApprovalVoiceAsrPort {
                override fun isReady(): Boolean = useInference(SherpaApprovalVoiceInference::isReady) == true
                override fun transcribe(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): CharSequence? =
                    useInference { it.transcribe(pcm, cancellation) }
            },
            speaker = object : ApprovalVoiceSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel? = useInference(SherpaApprovalVoiceInference::verifiedModel)
                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? =
                    useInference { it.extract(pcm, cancellation) }
            },
            templates = templates,
            configuration = configurationPort,
            emergencyStop = emergency,
            onStateChanged = {
                val active = attemptRef.get()
                active?.publishState()
                when (active?.session?.status()?.phase) {
                    ApprovalVoicePhase.READY, ApprovalVoicePhase.REJECTED -> closeInference()
                    else -> Unit
                }
                if (active?.session?.status()?.phase == ApprovalVoicePhase.REJECTED) active.finishRejected()
            },
        )
        val attempt = Attempt(
            key, session, enabled, generation, registryGeneration, deadlineNanos, cancelled, ::closeInference, onStateChanged,
        )
        attemptRef.set(attempt)
        val registration = registry.track(registryGeneration) { reason -> attempt.cancel(reason) }
            ?: return null
        attempt.registration.set(registration)
        if (attempts.putIfAbsent(key, attempt) != null) {
            attempt.cancel(ApprovalVoiceRejection.DEPENDENCY_FAILURE)
            return null
        }
        if (emergencyStopBus.isKilled() || emergencyStopBus.dispatchGeneration() !== generation) {
            attempts.remove(key, attempt)
            attempt.cancel(ApprovalVoiceRejection.EMERGENCY_STOP)
            return null
        }
        attempt.observeEmergencyStop()
        session.start()
        attempt.publishState()
        return attempt.takeIf { it.isLive() }
    }

    fun find(key: ApprovalVoiceAttemptKey): ApprovalVoiceAttempt? = attempts[key]?.takeIf(Attempt::isLive)

    fun findHighRiskAttempt(callId: String): ApprovalVoiceAttempt? =
        find(ApprovalVoiceAttemptKey(ApprovalVoiceEntry.HIGH_RISK_BINDING, callId))

    fun findLedgerAttempt(actionId: String): ApprovalVoiceAttempt? =
        find(ApprovalVoiceAttemptKey(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER, actionId))

    private inner class Attempt(
        val key: ApprovalVoiceAttemptKey,
        val session: ApprovalVoiceSession,
        val voiceRequired: Boolean,
        private val emergencyGeneration: Any,
        private val registryGeneration: Long,
        private val deadlineNanos: Long,
        private val cancelled: AtomicBoolean,
        private val closeInference: () -> Unit,
        initialStateListener: (ApprovalVoiceActivityState) -> Unit,
    ) : ApprovalVoiceAttempt {
        val registration: AtomicReference<ApprovalVoiceSubscription?> = AtomicReference(null)
        private val emergencyRegistration: AtomicReference<ApprovalVoiceSubscription?> = AtomicReference(null)
        private val permit: AtomicReference<ApprovalVoiceSystemAuthPermit?> = AtomicReference(null)
        private val ended: AtomicBoolean = AtomicBoolean(false)
        private val cancellationReason: AtomicReference<ApprovalVoiceRejection?> = AtomicReference(null)
        private val stateListeners: CopyOnWriteArrayList<(ApprovalVoiceActivityState) -> Unit> =
            CopyOnWriteArrayList<(ApprovalVoiceActivityState) -> Unit>().apply { add(initialStateListener) }

        override fun state(): ApprovalVoiceActivityState = activityState()

        override fun sessionId(): ApprovalVoiceRandomId? = session.requestId()

        override fun observeState(listener: (ApprovalVoiceActivityState) -> Unit): ApprovalVoiceSubscription {
            stateListeners.add(listener)
            runCatching { listener(activityState()) }
            return ApprovalVoiceSubscription { stateListeners.remove(listener) }
        }

        override fun isVoiceGateEnabled(): Boolean = voiceRequired

        override fun challengeBinding(): ApprovalVoiceChallengeBinding? = session.challenge()?.binding

        override fun challengeDigits(): CharArray? = session.challenge()?.displayDigits()

        override fun record(binding: ApprovalVoiceChallengeBinding): Boolean {
            if (!voiceRequired || !isLive()) return false
            val challenge = session.challenge()?.takeIf { it.binding == binding } ?: return false
            val prompt = challenge.displayDigits()
            val result = try {
                capture.captureApproval(prompt, cancelled::get)
            } finally {
                prompt.fill('\u0000')
            }
            return when (result) {
                is EnrollmentCaptureResult.Captured -> session.submitRecording(binding, result.pcm)
                    .also { accepted -> if (!accepted) result.pcm.fill(0) }
                is EnrollmentCaptureResult.Rejected -> {
                    if (result.reason == EnrollmentCaptureResult.Failed.CANCELLED) false
                    else {
                        session.recordingFailed(binding)
                        false
                    }
                }
            }
        }

        override fun retry(): Boolean = voiceRequired && isLive() && session.challenge()?.binding?.attemptIndex == 1

        override fun cancel() = cancel(ApprovalVoiceRejection.CANCELLED)

        override fun authorizeSystemPrompt(): ApprovalVoiceSystemAuthPermit? {
            if (!isLive()) return null
            if (!voiceRequired) return null
            val next = ApprovalVoiceSystemAuthPermitIssuer(emergencyStopBus, registry).issue(
                key,
                session,
                emergencyGeneration,
                registryGeneration,
            ) ?: return null
            if (!permit.compareAndSet(null, next) || !isLive()) {
                next.invalidate()
                return null
            }
            return next
        }

        override fun legacyBiometricAllowed(): Boolean = !voiceRequired && isLive()

        override fun isLive(): Boolean = !ended.get() && !emergencyStopBus.isKilled() &&
            emergencyStopBus.dispatchGeneration() === emergencyGeneration &&
            registry.currentGeneration() == registryGeneration && SystemClock.elapsedRealtimeNanos() < deadlineNanos

        fun activityState(): ApprovalVoiceActivityState {
            val status = session.status()
            val challenge = session.challenge()
            val cancelled = cancellationReason.get()
            val remaining = session.challengeRemainingNanos(SystemClock.elapsedRealtimeNanos())
                ?: deadlineNanos - SystemClock.elapsedRealtimeNanos()
            return ApprovalVoiceActivityState(
                if (cancelled == null) status.phase else ApprovalVoicePhase.REJECTED,
                cancelled ?: status.rejection,
                (remaining / 1_000_000L).coerceAtLeast(0L),
                session.currentChallengeAttemptIndex() ?: challenge?.binding?.attemptIndex,
            )
        }

        fun publishState() {
            val current = activityState()
            stateListeners.forEach { listener -> runCatching { listener(current) } }
        }

        fun finishRejected() {
            if (!ended.compareAndSet(false, true)) return
            cancelled.set(true)
            permit.getAndSet(null)?.invalidate()
            registration.getAndSet(null)?.close()
            emergencyRegistration.getAndSet(null)?.close()
            closeInference()
            attempts.remove(key, this)
            stateListeners.clear()
        }

        fun cancel(reason: ApprovalVoiceRejection) {
            if (!ended.compareAndSet(false, true)) return
            cancellationReason.set(reason)
            cancelled.set(true)
            permit.getAndSet(null)?.invalidate()
            registration.getAndSet(null)?.close()
            emergencyRegistration.getAndSet(null)?.close()
            session.revoke(reason)
            publishState()
            closeInference()
            attempts.remove(key, this)
            stateListeners.clear()
        }

        fun observeEmergencyStop() {
            val listener: () -> Unit = { cancel(ApprovalVoiceRejection.EMERGENCY_STOP) }
            emergencyStopBus.addListener(listener)
            val subscription = ApprovalVoiceSubscription { emergencyStopBus.removeListener(listener) }
            if (!emergencyRegistration.compareAndSet(null, subscription) || !isLive()) {
                subscription.close()
                cancel(ApprovalVoiceRejection.EMERGENCY_STOP)
            }
        }
    }
}

interface ApprovalVoiceAttempt {
    fun state(): ApprovalVoiceActivityState
    fun sessionId(): ApprovalVoiceRandomId?
    /** Listener callbacks can arrive on any thread and contain only phase/reason enums and timing. */
    fun observeState(listener: (ApprovalVoiceActivityState) -> Unit): ApprovalVoiceSubscription
    fun isVoiceGateEnabled(): Boolean
    fun challengeBinding(): ApprovalVoiceChallengeBinding?
    /** Returns a mutable display copy. The Activity must clear it when display ends. */
    fun challengeDigits(): CharArray?
    /** Performs bounded, local capture and inference. Call from a worker and discard late results. */
    fun record(binding: ApprovalVoiceChallengeBinding): Boolean
    fun retry(): Boolean
    fun cancel()
    /** Claims the B-1 one-shot permit immediately before starting system authentication. */
    fun authorizeSystemPrompt(): ApprovalVoiceSystemAuthPermit?
    fun legacyBiometricAllowed(): Boolean
    fun isLive(): Boolean
}

class ApprovalVoiceSystemAuthPermit internal constructor(
    private val key: ApprovalVoiceAttemptKey,
    private val sessionId: ApprovalVoiceRandomId,
    private val emergencyGeneration: Any,
    private val registryGeneration: Long,
    private val emergencyStopBus: EmergencyStopBus,
    private val registry: ApprovalVoiceSessionRegistry,
) {
    private val invalidated: AtomicBoolean = AtomicBoolean(false)
    private val consumed: AtomicBoolean = AtomicBoolean(false)
    private val claimLock: Any = Any()

    /** Call immediately before StrongBox signing with both the external key and B-1 request id. */
    fun consumeBeforeSigning(requestKey: ApprovalVoiceAttemptKey, currentSessionId: ApprovalVoiceRandomId): Boolean =
        synchronized(claimLock) { claim(requestKey, currentSessionId) }

    /** Serializes the one-shot claim and signing operation against EmergencyStopBus.triggerKill. */
    fun <T : Any> consumeAndRunBeforeSigning(
        requestKey: ApprovalVoiceAttemptKey,
        currentSessionId: ApprovalVoiceRandomId,
        signing: () -> T,
    ): T? = emergencyStopBus.withDispatchGuard(emergencyGeneration) {
        registry.withGenerationGuard(registryGeneration) {
            synchronized(claimLock) {
                if (!claim(requestKey, currentSessionId)) null else signing()
            }
        }
    }

    internal fun invalidate() {
        synchronized(claimLock) { invalidated.set(true) }
    }

    private fun claim(requestKey: ApprovalVoiceAttemptKey, currentSessionId: ApprovalVoiceRandomId): Boolean =
        requestKey == key && currentSessionId == sessionId && !invalidated.get() && !emergencyStopBus.isKilled() &&
            emergencyStopBus.dispatchGeneration() === emergencyGeneration &&
            registry.currentGeneration() == registryGeneration && consumed.compareAndSet(false, true)
}

class ApprovalVoiceSystemAuthPermitIssuer(
    private val emergencyStopBus: EmergencyStopBus,
    private val registry: ApprovalVoiceSessionRegistry,
) {
    fun issue(
        requestKey: ApprovalVoiceAttemptKey,
        session: ApprovalVoiceSession,
        emergencyGeneration: Any,
        registryGeneration: Long,
    ): ApprovalVoiceSystemAuthPermit? {
        if (session.status().phase != ApprovalVoicePhase.READY || session.requiresVoicePreflight() != true ||
            emergencyStopBus.isKilled() || emergencyStopBus.dispatchGeneration() !== emergencyGeneration ||
            registry.currentGeneration() != registryGeneration
        ) return null
        if (!session.takeSystemAuthPermit()) return null
        if (emergencyStopBus.isKilled() || emergencyStopBus.dispatchGeneration() !== emergencyGeneration ||
            registry.currentGeneration() != registryGeneration
        ) return null
        val sessionId = session.requestId() ?: return null
        return ApprovalVoiceSystemAuthPermit(
            requestKey,
            sessionId,
            emergencyGeneration,
            registryGeneration,
            emergencyStopBus,
            registry,
        )
    }
}
