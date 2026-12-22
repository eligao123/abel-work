package org.mobileagent.v2.app.feedback

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import org.mobileagent.v2.app.HapticDispatchPolicy
import org.mobileagent.v2.spi.feedback.EarconToneSpec
import org.mobileagent.v2.spi.feedback.FeedbackDecision
import org.mobileagent.v2.spi.feedback.FeedbackDispatchContext
import org.mobileagent.v2.spi.feedback.FeedbackEvent
import org.mobileagent.v2.spi.feedback.FeedbackProfile
import org.mobileagent.v2.spi.feedback.HapticPatternSpec
import org.mobileagent.v2.spi.feedback.MarsFeedbackDispatcher
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Dispatches vibration and synthesized UI sounds on a dedicated thread without audio focus. */
class AndroidMarsFeedbackEngine(
    context: Context,
    private val voiceAudioActiveProvider: () -> Boolean = { false },
) : MarsFeedbackDispatcher {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val executor = ScheduledThreadPoolExecutor(1) { runnable ->
        Thread(runnable, "v2-feedback").apply { isDaemon = true }
    }
    private val lastEmitMs = mutableMapOf<FeedbackEvent, Long>()
    private val lastCueMs = mutableMapOf<MarsFeedbackCue, Long>()
    private val playbackLock = Any()
    private var playingTrack: AudioTrack? = null

    @Volatile
    private var profile = runCatching {
        prefs.getString(KEY_PROFILE, null)?.let(FeedbackProfile::valueOf)
    }.getOrNull() ?: FeedbackProfile.STANDARD_LIGHT

    override fun currentProfile(): FeedbackProfile = profile

    override fun setProfile(profile: FeedbackProfile) {
        this.profile = profile
        executor.execute {
            runCatching { prefs.edit().putString(KEY_PROFILE, profile.name).apply() }
            if (this.profile == FeedbackProfile.OFF || this.profile == FeedbackProfile.HAPTIC_ONLY) {
                silenceForVoice()
            }
            if (this.profile == FeedbackProfile.OFF) runCatching { resolveVibrator()?.cancel() }
        }
    }

    override fun emit(event: FeedbackEvent, context: FeedbackDispatchContext): FeedbackDecision {
        val atDispatch = context.copy(isVoiceAudioActive = context.isVoiceAudioActive || voiceAudioActive())
        val decision = MarsFeedbackPolicyResolver.resolve(profile, event, atDispatch)
        if ((!decision.shouldVibrate && !decision.shouldPlaySound) || isThrottled(event)) return decision

        executor.execute {
            val liveContext = atDispatch.copy(
                isVoiceAudioActive = atDispatch.isVoiceAudioActive || voiceAudioActive(),
                isSystemMutedOrDnd = atDispatch.isSystemMutedOrDnd || isSystemMutedOrDndNow(),
            )
            val liveDecision = MarsFeedbackPolicyResolver.resolve(profile, event, liveContext)
            val critical = event == FeedbackEvent.EMERGENCY_STOP || event == FeedbackEvent.L2_BLOCKED
            liveDecision.hapticPattern?.let {
                vibrateSafely(it, critical, notification = event == FeedbackEvent.INTERVENTION_REQUIRED)
            }
            liveDecision.earconSpec?.let(::playEarconSafely)
        }
        return decision
    }

    /**
     * Seven-tier cue matrix (see [MarsFeedbackCue]). Any active voice audio — reported by the caller's
     * [micWindow] or by the engine's own provider — mutes earcons; provider failures fail closed as "capturing".
     */
    fun emitCue(cue: MarsFeedbackCue, micWindow: MicCaptureWindow = MicCaptureWindow.CLOSED): FeedbackDecision {
        val profileNow = profile
        fun context(systemMuted: Boolean): CueDispatchContext = CueDispatchContext(
            micWindow = if (micWindow.capturing || voiceAudioActive()) MicCaptureWindow.DUPLEX_ACTIVE else MicCaptureWindow.CLOSED,
            systemMutedOrDnd = systemMuted,
            enhanced = profileNow == FeedbackProfile.ACCESSIBLE_ENHANCED,
        )
        val mode = FeedbackOutputMode.fromProfile(profileNow)
        val decision = MarsFeedbackCueResolver.resolve(cue, mode, context(systemMuted = false))
        if ((!decision.shouldVibrate && !decision.shouldPlaySound) || isCueThrottled(cue)) return decision

        executor.execute {
            val live = MarsFeedbackCueResolver.resolve(cue, FeedbackOutputMode.fromProfile(profile), context(isSystemMutedOrDndNow()))
            live.hapticPattern?.let {
                vibrateSafely(it, critical = cue.safetyCritical, notification = cue == MarsFeedbackCue.ATTENTION_HANDOFF)
            }
            live.earconSpec?.let(::playEarconSafely)
        }
        return decision
    }

    /** Stops an existing earcon before the voice worker opens capture. */
    fun silenceForVoice() {
        synchronized(playbackLock) {
            pauseTrack(playingTrack)
        }
    }

    private fun voiceAudioActive(): Boolean = runCatching(voiceAudioActiveProvider).getOrDefault(true)

    private fun isThrottled(event: FeedbackEvent): Boolean {
        if (event == FeedbackEvent.EMERGENCY_STOP) return false
        val now = SystemClock.elapsedRealtime()
        return synchronized(lastEmitMs) {
            val previous = lastEmitMs[event]
            if (previous != null && now - previous < DEBOUNCE_MS) {
                true
            } else {
                lastEmitMs[event] = now
                false
            }
        }
    }

    private fun isCueThrottled(cue: MarsFeedbackCue): Boolean {
        if (cue.safetyCritical) return false
        val now = SystemClock.elapsedRealtime()
        return synchronized(lastCueMs) {
            val previous = lastCueMs[cue]
            if (previous != null && now - previous < DEBOUNCE_MS) {
                true
            } else {
                lastCueMs[cue] = now
                false
            }
        }
    }

    internal fun isSystemMutedOrDndNow(): Boolean = runCatching {
        val audio = appContext.getSystemService(AudioManager::class.java)
        val notifications = appContext.getSystemService(NotificationManager::class.java)
        val filter = notifications?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        val muted = audio != null && (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
            audio.isStreamMute(AudioManager.STREAM_SYSTEM))
        muted || filter in setOf(
            NotificationManager.INTERRUPTION_FILTER_PRIORITY,
            NotificationManager.INTERRUPTION_FILTER_NONE,
            NotificationManager.INTERRUPTION_FILTER_ALARMS,
        )
    }.getOrDefault(true)

    private fun resolveVibrator(): Vibrator? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            appContext.getSystemService(Vibrator::class.java)
        }

    private fun vibrateSafely(pattern: HapticPatternSpec, critical: Boolean, notification: Boolean) {
        runCatching {
            val vibrator = resolveVibrator()?.takeIf { it.hasVibrator() } ?: return
            val amplitudes = HapticDispatchPolicy.resolveAmplitudes(pattern.amplitudes, vibrator.hasAmplitudeControl())
            val effect = VibrationEffect.createWaveform(pattern.timingsMs, amplitudes, -1)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val usage = when {
                    critical -> VibrationAttributes.USAGE_ALARM
                    notification -> VibrationAttributes.USAGE_NOTIFICATION
                    else -> VibrationAttributes.USAGE_TOUCH
                }
                val attributes = VibrationAttributes.Builder().setUsage(usage).build()
                vibrator.vibrate(effect, attributes)
            } else {
                val usage = if (critical) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
                val attributes = AudioAttributes.Builder().setUsage(usage).build()
                @Suppress("DEPRECATION") // The VibrationAttributes overload starts at Android 13.
                vibrator.vibrate(effect, attributes)
            }
        }
    }

    private fun playEarconSafely(spec: EarconToneSpec) {
        runCatching {
            val pcm = PureKotlinEarconSynthesizer.synthesizeSamples(spec)
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(spec.sampleRateHz)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setBufferSizeInBytes(pcm.size * Short.SIZE_BYTES)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            var scheduled = false
            try {
                if (track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING) != pcm.size) return
                if (isSystemMutedOrDndNow()) return
                synchronized(playbackLock) {
                    if (voiceAudioActive() || profile == FeedbackProfile.OFF || profile == FeedbackProfile.HAPTIC_ONLY) return
                    pauseTrack(playingTrack)
                    track.play()
                    playingTrack = track
                }
                executor.schedule({ release(track) }, spec.totalDurationMs.toLong() + 30L, TimeUnit.MILLISECONDS)
                scheduled = true
            } finally {
                if (!scheduled) release(track)
            }
        }
    }

    private fun pauseTrack(track: AudioTrack?) {
        runCatching { track?.setVolume(0f) }
        runCatching { track?.pause() }
    }

    private fun release(track: AudioTrack) {
        synchronized(playbackLock) {
            if (playingTrack === track) playingTrack = null
        }
        runCatching { track.release() }
    }

    private companion object {
        const val PREFS_NAME = "mars_feedback_prefs"
        const val KEY_PROFILE = "feedback_profile"
        const val DEBOUNCE_MS = 80L
    }
}
