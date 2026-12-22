package org.mobileagent.v2.app.ui.widget

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioManager
import android.os.Build
import android.provider.Settings
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.HapticFeedbackConstants
import android.view.View
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Optional, non-exclusive micro feedback. Audio synthesis and AudioTrack work stay off the UI thread. */
internal class HorizonTactileAudioEngine(context: Context) {
    private val appContext = context.applicationContext
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "horizon-feedback").apply { isDaemon = true }
    }
    private val released = AtomicBoolean(false)
    private val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= 31)
        appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
    else @Suppress("DEPRECATION") appContext.getSystemService(Vibrator::class.java)

    fun emit(
        cue: HorizonFeedbackSpec.HorizonCue,
        view: View,
        reducedMotion: Boolean = false,
        elderCare: Boolean = false,
        soundEnabled: Boolean = true,
        vibrationEnabled: Boolean = true,
        micOrTtsActive: Boolean = false,
    ) {
        if (released.get()) return
        val policy = HorizonFeedbackSpec.policy(cue, reducedMotion, elderCare)
        if (vibrationEnabled && policy.haptic) vibrate(cue, view)
        if (!soundEnabled || micOrTtsActive || !policy.audio || released.get() || !systemAudioAllowed()) return
        worker.execute {
            if (released.get()) return@execute
            val samples = HorizonFeedbackSpec.synthesizePcm16(cue)
            if (samples.isEmpty()) return@execute
            var track: AudioTrack? = null
            try {
                val minBuffer = AudioTrack.getMinBufferSize(24_000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (minBuffer <= 0) return@execute
                track = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(24_000).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                    .setBufferSizeInBytes(maxOf(minBuffer, samples.size * 2))
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build()
                track.write(samples, 0, samples.size)
                if (!released.get()) {
                    track.play()
                    Thread.sleep(samples.size * 1_000L / 24_000L)
                }
            } catch (_: RuntimeException) {
                // Audio is optional and must never interrupt the interaction.
            } finally {
                runCatching { track?.stop() }
                runCatching { track?.release() }
            }
        }
    }

    private fun systemAudioAllowed(): Boolean {
        val audio = appContext.getSystemService(AudioManager::class.java) ?: return false
        if (audio.ringerMode != AudioManager.RINGER_MODE_NORMAL) return false
        return runCatching { Settings.System.getInt(appContext.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) == 1 }
            .getOrDefault(false)
    }

    private fun vibrate(cue: HorizonFeedbackSpec.HorizonCue, view: View) {
        val target = vibrator
        if (target == null || !target.hasVibrator()) {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            return
        }
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val primitive = when (cue) {
                    HorizonFeedbackSpec.HorizonCue.EMERGENCY_STOP -> VibrationEffect.Composition.PRIMITIVE_THUD
                    HorizonFeedbackSpec.HorizonCue.WAIT_HUMAN -> VibrationEffect.Composition.PRIMITIVE_CLICK
                    else -> VibrationEffect.Composition.PRIMITIVE_TICK
                }
                if (target.areAllPrimitivesSupported(primitive)) {
                    target.vibrate(VibrationEffect.startComposition().addPrimitive(primitive, if (cue == HorizonFeedbackSpec.HorizonCue.EMERGENCY_STOP) 1f else .45f).compose())
                    return
                }
            }
            val duration = HorizonFeedbackSpec.policy(cue).durationMs.toLong().coerceIn(1L, 160L)
            val amplitude = if (cue == HorizonFeedbackSpec.HorizonCue.EMERGENCY_STOP) 220 else 110
            target.vibrate(VibrationEffect.createOneShot(duration, amplitude))
        } catch (_: RuntimeException) {
            view.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
        }
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        worker.shutdownNow()
    }
}
