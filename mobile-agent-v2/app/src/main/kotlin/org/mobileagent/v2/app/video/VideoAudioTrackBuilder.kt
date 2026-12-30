package org.mobileagent.v2.app.video

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Cloud endpoint credentials for optional BYOK natural TTS and per-slide image generation. */
data class VideoCloudEndpointConfig(
    val baseUrl: String,
    val apiKey: String,
    val ttsModel: String = "tts-1",
    val imageModel: String = "gpt-image-1",
)

data class AlignedAudioTrack(
    val slideDurationsMs: List<Long>,
    val pcmSamples: ShortArray,
    val sampleRateHz: Int,
    val hasAudio: Boolean,
) {
    val totalDurationMs: Long
        get() = slideDurationsMs.sum()
}

/**
 * Pure-Kotlin RIFF/WAVE 16-bit PCM parser & linear resampler (no external codecs).
 */
object WavPcmParser {
    const val TARGET_SAMPLE_RATE = 44_100

    fun parseToMonoPcm16(wavBytes: ByteArray, targetSampleRate: Int = TARGET_SAMPLE_RATE): ShortArray? {
        if (wavBytes.size < 44) return null
        val buf = ByteBuffer.wrap(wavBytes).order(ByteOrder.LITTLE_ENDIAN)
        if (!asciiEquals(wavBytes, 0, "RIFF") || !asciiEquals(wavBytes, 8, "WAVE")) return null

        var audioFormat = -1
        var channels = -1
        var sampleRate = -1
        var bitsPerSample = -1
        var dataOffset = -1
        var dataSize = -1

        var pos = 12
        while (pos + 8 <= wavBytes.size) {
            val id0 = wavBytes[pos]
            val id1 = wavBytes[pos + 1]
            val id2 = wavBytes[pos + 2]
            val id3 = wavBytes[pos + 3]
            val chunkSize = buf.getInt(pos + 4)
            val payloadStart = pos + 8
            if (chunkSize < 0 || payloadStart + chunkSize > wavBytes.size) break

            when {
                id0 == 'f'.code.toByte() && id1 == 'm'.code.toByte() && id2 == 't'.code.toByte() && id3 == ' '.code.toByte() -> {
                    if (chunkSize >= 16) {
                        audioFormat = buf.getShort(payloadStart).toInt() and 0xFFFF
                        channels = buf.getShort(payloadStart + 2).toInt() and 0xFFFF
                        sampleRate = buf.getInt(payloadStart + 4)
                        bitsPerSample = buf.getShort(payloadStart + 14).toInt() and 0xFFFF
                    }
                }
                id0 == 'd'.code.toByte() && id1 == 'a'.code.toByte() && id2 == 't'.code.toByte() && id3 == 'a'.code.toByte() -> {
                    dataOffset = payloadStart
                    dataSize = chunkSize
                }
            }
            pos = payloadStart + chunkSize + (chunkSize and 1)
        }

        if (audioFormat != 1 || bitsPerSample != 16 || channels !in 1..2 || sampleRate <= 0) return null
        if (dataOffset < 0 || dataSize <= 0) return null
        val bytesPerFrame = channels * 2
        val frameCount = dataSize / bytesPerFrame
        if (frameCount <= 0) return null

        val mono = ShortArray(frameCount)
        for (i in 0 until frameCount) {
            val base = dataOffset + i * bytesPerFrame
            mono[i] = if (channels == 1) {
                buf.getShort(base)
            } else {
                val left = buf.getShort(base).toInt()
                val right = buf.getShort(base + 2).toInt()
                ((left + right) / 2).toShort()
            }
        }
        return if (sampleRate == targetSampleRate) mono else resampleLinear(mono, sampleRate, targetSampleRate)
    }

    internal fun resampleLinear(input: ShortArray, srcRate: Int, dstRate: Int): ShortArray {
        if (input.isEmpty() || srcRate <= 0 || dstRate <= 0) return ShortArray(0)
        if (srcRate == dstRate) return input
        val ratio = srcRate.toDouble() / dstRate.toDouble()
        val outLen = ((input.size.toLong() * dstRate.toLong()) / srcRate.toLong()).toInt().coerceAtLeast(1)
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            val srcPos = i * ratio
            val i0 = srcPos.toInt().coerceIn(0, input.lastIndex)
            val i1 = (i0 + 1).coerceIn(0, input.lastIndex)
            val frac = srcPos - i0
            val sample = input[i0] * (1.0 - frac) + input[i1] * frac
            out[i] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
        return out
    }

    fun assembleAlignedPcmTrack(
        requestedDurationsMs: List<Long>,
        slideAudioPcm: List<ShortArray?>,
        sampleRateHz: Int = TARGET_SAMPLE_RATE,
        tailPadMs: Long = 250L,
        maxTotalMs: Long = VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS,
        jCutLeadMs: Long = 0L,
    ): AlignedAudioTrack {
        require(requestedDurationsMs.size == slideAudioPcm.size) { "slide duration/audio count mismatch" }
        val anyAudio = slideAudioPcm.any { it != null && it.isNotEmpty() }
        if (!anyAudio) {
            return AlignedAudioTrack(
                slideDurationsMs = requestedDurationsMs,
                pcmSamples = ShortArray(0),
                sampleRateHz = sampleRateHz,
                hasAudio = false,
            )
        }

        val adjustedDurations = ArrayList<Long>(requestedDurationsMs.size)
        val segments = ArrayList<ShortArray>(requestedDurationsMs.size)
        var totalMs = 0L

        for (i in requestedDurationsMs.indices) {
            val remainingMs = (maxTotalMs - totalMs).coerceAtLeast(0L)
            if (remainingMs <= 0L) {
                adjustedDurations += 0L
                segments += ShortArray(0)
                continue
            }
            val pcm = slideAudioPcm[i]
            val audioMs = if (pcm != null && pcm.isNotEmpty()) {
                (pcm.size.toLong() * 1_000L) / sampleRateHz.toLong() + tailPadMs
            } else {
                0L
            }
            val desiredMs = maxOf(requestedDurationsMs[i], audioMs)
            val finalMs = desiredMs.coerceAtMost(remainingMs)
            val sampleCount = ((finalMs * sampleRateHz.toLong()) / 1_000L).toInt().coerceAtLeast(0)
            val seg = ShortArray(sampleCount)
            if (pcm != null && pcm.isNotEmpty()) {
                val copyLen = minOf(pcm.size, seg.size)
                System.arraycopy(pcm, 0, seg, 0, copyLen)
            }
            adjustedDurations += finalMs
            segments += seg
            totalMs += finalMs
        }

        val totalSamples = segments.sumOf { it.size }
        val combined = ShortArray(totalSamples)
        if (jCutLeadMs <= 0L || segments.size <= 1) {
            var offset = 0
            for (seg in segments) {
                System.arraycopy(seg, 0, combined, offset, seg.size)
                offset += seg.size
            }
        } else {
            // Movie J-Cut: pull each slide's narration earlier by `jCutLeadMs` so it overlaps the
            // tail of the previous slide (audio leads picture), mixing softly to avoid clipping.
            val leadSamples = ((jCutLeadMs.coerceAtLeast(0L) * sampleRateHz.toLong()) / 1_000L).toInt()
            var slideStart = 0
            for (i in segments.indices) {
                val seg = segments[i]
                val pcm = slideAudioPcm[i]
                if (pcm == null || pcm.isEmpty()) {
                    slideStart += seg.size
                    continue
                }
                val prevStart = if (i > 0) slideStart - segments[i - 1].size else 0
                val shiftedStart = if (i == 0) 0 else (slideStart - leadSamples).coerceAtLeast(prevStart)
                val maxCopy = minOf(pcm.size, seg.size, combined.size - shiftedStart)
                for (k in 0 until maxCopy.coerceAtLeast(0)) {
                    val pos = shiftedStart + k
                    combined[pos] = mixSoftSample(combined[pos], pcm[k])
                }
                slideStart += seg.size
            }
        }
        return AlignedAudioTrack(
            slideDurationsMs = adjustedDurations,
            pcmSamples = combined,
            sampleRateHz = sampleRateHz,
            hasAudio = combined.isNotEmpty(),
        )
    }

    /**
     * Pure-Kotlin per-frame normalized `[0f..1f]` RMS audio energy envelope (for FX / lighting /
     * HTML canvas beat-linking). Splits [pcm] into [totalFrames] equal buckets and normalizes by
     * the loudest frame; returns all-zero for silence/empty input.
     */
    fun computeFrameRmsEnvelope(pcm: ShortArray, totalFrames: Int): FloatArray {
        if (totalFrames <= 0) return FloatArray(0)
        val out = FloatArray(totalFrames)
        if (pcm.isEmpty()) return out
        val n = pcm.size.toLong()
        val frames = totalFrames.toLong()
        var maxRms = 0.0
        for (f in 0 until totalFrames) {
            val start = ((f.toLong() * n) / frames).toInt().coerceIn(0, pcm.size)
            val end = (((f + 1).toLong() * n) / frames).toInt().coerceIn(start, pcm.size)
            if (end <= start) continue
            var sum = 0.0
            for (i in start until end) {
                val v = pcm[i].toDouble() / 32_768.0
                sum += v * v
            }
            val rms = sqrt(sum / (end - start).coerceAtLeast(1).toDouble())
            out[f] = rms.toFloat()
            if (rms > maxRms) maxRms = rms
        }
        if (maxRms <= 1e-6) return FloatArray(totalFrames)
        for (f in out.indices) {
            out[f] = (out[f].toDouble() / maxRms).toFloat().coerceIn(0f, 1f)
        }
        return out
    }

    private fun mixSoftSample(existing: Short, incoming: Short): Short {
        val sum = existing.toInt() + incoming.toInt()
        if (sum in -24_000..24_000) return sum.toShort()
        val x = sum / 32_768.0
        val limited = kotlin.math.tanh(x) * 30_000.0
        return limited.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
    }

    private fun asciiEquals(bytes: ByteArray, offset: Int, text: String): Boolean {
        if (offset + text.length > bytes.size) return false
        for (i in text.indices) {
            if (bytes[offset + i] != text[i].code.toByte()) return false
        }
        return true
    }
}

interface NarrationSynthesizer {
    fun synthesizeSlides(
        narrations: List<String>,
        isCancelled: () -> Boolean,
    ): List<ShortArray?>

    fun synthesizeSlides(
        narrations: List<String>,
        voiceStyle: VideoVoiceStyle,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> = synthesizeSlides(narrations, isCancelled)
}

/**
 * BYOK OpenAI-compatible `/v1/audio/speech` natural-voice TTS synthesizer.
 * Respects `localOnly` strictly, caps response bytes, and returns `null` entries on any failure
 * so callers gracefully fall back to the tuned on-device TTS engine.
 */
class ByokCloudTtsSynthesizer(
    private val configProvider: () -> VideoCloudEndpointConfig?,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val audioDecodeTempDir: File? = null,
) : NarrationSynthesizer {
    override fun synthesizeSlides(
        narrations: List<String>,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> = synthesizeSlides(narrations, VideoVoiceStyle.WARM_NARRATOR, localOnly = false, isCancelled = isCancelled)

    override fun synthesizeSlides(
        narrations: List<String>,
        voiceStyle: VideoVoiceStyle,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> {
        if (localOnly || voiceStyle == VideoVoiceStyle.SILENT || isCancelled()) {
            return narrations.map { null }
        }
        val cfg = configProvider() ?: return narrations.map { null }
        if (cfg.apiKey.isBlank() || !ProactiveUrlPolicy.isAllowedHttpsUrl(cfg.baseUrl)) {
            return narrations.map { null }
        }
        val endpoint = normalizeBaseUrl(cfg.baseUrl) + "/audio/speech"
        return narrations.map { raw ->
            val clean = raw.trim()
            if (clean.isEmpty() || isCancelled()) null
            else synthesizeOne(endpoint, cfg, clean, voiceStyle)
        }
    }

    private fun synthesizeOne(
        endpoint: String,
        cfg: VideoCloudEndpointConfig,
        text: String,
        voiceStyle: VideoVoiceStyle,
    ): ShortArray? {
        val payload = StrictJsonCodec.encode(
            linkedMapOf(
                "model" to cfg.ttsModel,
                "voice" to voiceStyle.openAiVoice,
                "input" to text,
                "response_format" to "wav",
            ),
        )
        var conn: HttpURLConnection? = null
        return try {
            conn = connectionFactory(URL(endpoint)).apply {
                requestMethod = "POST"
                connectTimeout = 6_000
                readTimeout = 14_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                var total = 0
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_AUDIO_BYTES) return null
                    out.write(buf, 0, read)
                }
                out.toByteArray()
            }
            // Responses are not guaranteed to be WAV: OpenAI-compatible domestic endpoints often
            // return MP3/M4A. Parse WAV in pure Kotlin first, then fall back to MediaCodec decoding.
            WavPcmParser.parseToMonoPcm16(bytes)
                ?: MediaCodecAudioDecoder.decodeBytes(
                    bytes = bytes,
                    tempDir = audioDecodeTempDir,
                    mimeHint = runCatching { conn.contentType }.getOrNull(),
                )
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
    }

    companion object {
        const val MAX_AUDIO_BYTES = 8 * 1024 * 1024
    }
}

/**
 * Three-tier narration router:
 * 1. If `!localOnly` and cloud endpoint is configured, try BYOK natural TTS first.
 * 2. Missing slides fall back to the local offline neural voice ([neuralLocalTts]).
 * 3. Anything still missing falls back to the prosody-tuned on-device Chinese TTS engine.
 */
class CompositeNarrationSynthesizer(
    private val cloudTts: NarrationSynthesizer,
    private val localTts: NarrationSynthesizer,
    private val neuralLocalTts: NarrationSynthesizer? = null,
) : NarrationSynthesizer {
    override fun synthesizeSlides(
        narrations: List<String>,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> = synthesizeSlides(narrations, VideoVoiceStyle.WARM_NARRATOR, localOnly = true, isCancelled = isCancelled)

    override fun synthesizeSlides(
        narrations: List<String>,
        voiceStyle: VideoVoiceStyle,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> {
        if (voiceStyle == VideoVoiceStyle.SILENT || narrations.all { it.isBlank() } || isCancelled()) {
            return narrations.map { null }
        }
        val merged = MutableList<ShortArray?>(narrations.size) { null }
        if (!localOnly) {
            val primary = runCatching {
                cloudTts.synthesizeSlides(narrations, voiceStyle, localOnly = false, isCancelled = isCancelled)
            }.getOrElse { narrations.map { null } }
            for (i in narrations.indices) {
                merged[i] = primary.getOrNull(i)
            }
        }
        fillMissing(narrations, merged, neuralLocalTts, voiceStyle, isCancelled)
        if (!allFilled(narrations, merged)) {
            fillMissing(narrations, merged, localTts, voiceStyle, isCancelled)
        }
        return merged
    }

    private fun allFilled(narrations: List<String>, merged: List<ShortArray?>): Boolean =
        merged.indices.all { i -> narrations[i].isBlank() || (merged[i]?.isNotEmpty() == true) }

    private fun fillMissing(
        narrations: List<String>,
        merged: MutableList<ShortArray?>,
        synth: NarrationSynthesizer?,
        voiceStyle: VideoVoiceStyle,
        isCancelled: () -> Boolean,
    ) {
        if (synth == null) return
        val missingIndices = merged.indices.filter { i ->
            narrations[i].isNotBlank() && (merged[i] == null || merged[i]!!.isEmpty())
        }
        if (missingIndices.isEmpty()) return
        val inputs = missingIndices.map { narrations[it] }
        val results = runCatching {
            synth.synthesizeSlides(inputs, voiceStyle, localOnly = true, isCancelled = isCancelled)
        }.getOrElse { inputs.map { null } }
        missingIndices.forEachIndexed { idx, origIdx ->
            merged[origIdx] = results.getOrNull(idx)
        }
    }
}

/**
 * Synthesizes per-slide voice narration via Android's built-in [TextToSpeech], picking the highest-
 * quality offline Chinese voice available and inserting gentle 160ms breathing pauses between clauses.
 */
class AndroidTtsNarrationSynthesizer(
    context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val initTimeoutMs: Long = 3_500L,
    private val perSlideTimeoutMs: Long = 6_000L,
) : NarrationSynthesizer {
    private val appContext = context.applicationContext

    override fun synthesizeSlides(
        narrations: List<String>,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> = synthesizeSlides(narrations, VideoVoiceStyle.WARM_NARRATOR, localOnly = true, isCancelled = isCancelled)

    override fun synthesizeSlides(
        narrations: List<String>,
        voiceStyle: VideoVoiceStyle,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): List<ShortArray?> {
        if (voiceStyle == VideoVoiceStyle.SILENT || narrations.all { it.isBlank() } || isCancelled() || emergencyStopBus.isKilled()) {
            return narrations.map { null }
        }
        val initLatch = CountDownLatch(1)
        val ready = AtomicBoolean(false)
        var tts: TextToSpeech? = null
        try {
            tts = TextToSpeech(appContext) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ready.set(true)
                }
                initLatch.countDown()
            }
            if (!initLatch.await(initTimeoutMs, TimeUnit.MILLISECONDS) || !ready.get()) {
                return narrations.map { null }
            }
            runCatching {
                val res = tts.setLanguage(Locale.SIMPLIFIED_CHINESE)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.language = Locale.getDefault()
                }
                selectBestChineseVoice(tts)?.let { tts.voice = it }
                tts.setSpeechRate(voiceStyle.localSpeechRate)
                tts.setPitch(voiceStyle.localPitch)
            }
            val cacheDir = File(appContext.cacheDir, "video_tts").apply { mkdirs() }
            return narrations.map { text ->
                val clean = text.trim()
                if (clean.isEmpty() || isCancelled() || emergencyStopBus.isKilled()) {
                    null
                } else {
                    synthesizeWithBreathPauses(tts, clean, cacheDir, isCancelled)
                }
            }
        } catch (_: Exception) {
            return narrations.map { null }
        } finally {
            runCatching { tts?.stop() }
            runCatching { tts?.shutdown() }
        }
    }

    private fun selectBestChineseVoice(tts: TextToSpeech): Voice? = runCatching {
        tts.voices.orEmpty()
            .filter { it.locale?.language.equals("zh", ignoreCase = true) && !it.isNetworkConnectionRequired }
            .maxByOrNull { voice ->
                val zhCnBonus = if (voice.locale?.country.equals("CN", ignoreCase = true)) 100 else 0
                zhCnBonus + voice.quality
            }
    }.getOrNull()

    private fun synthesizeWithBreathPauses(
        tts: TextToSpeech,
        text: String,
        dir: File,
        isCancelled: () -> Boolean,
    ): ShortArray? {
        val clauses = VideoSubtitleChunker.splitIntoChunks(text, maxChunkUnits = 24)
            .takeIf { it.isNotEmpty() } ?: listOf(text)
        if (clauses.size == 1) return synthesizeOne(tts, clauses[0], dir)

        val pauseSamples = ((WavPcmParser.TARGET_SAMPLE_RATE * CLAUSE_PAUSE_MS) / 1_000L).toInt()
        val parts = ArrayList<ShortArray>()
        for ((idx, clause) in clauses.withIndex()) {
            if (isCancelled() || emergencyStopBus.isKilled()) return null
            val pcm = synthesizeOne(tts, clause, dir) ?: continue
            if (pcm.isNotEmpty()) {
                if (parts.isNotEmpty() && idx > 0) parts += ShortArray(pauseSamples)
                parts += pcm
            }
        }
        if (parts.isEmpty()) return null
        val total = parts.sumOf { it.size }
        val combined = ShortArray(total)
        var offset = 0
        for (p in parts) {
            System.arraycopy(p, 0, combined, offset, p.size)
            offset += p.size
        }
        return combined
    }

    private fun synthesizeOne(tts: TextToSpeech, text: String, dir: File): ShortArray? {
        val utteranceId = "vt_${UUID.randomUUID().toString().replace("-", "").take(12)}"
        val wavFile = File(dir, "$utteranceId.wav")
        val doneLatch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        return try {
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(id: String?) = Unit
                override fun onDone(id: String?) {
                    if (id == utteranceId) {
                        ok.set(true)
                        doneLatch.countDown()
                    }
                }
                @Deprecated("Deprecated in Java")
                override fun onError(id: String?) {
                    if (id == utteranceId) doneLatch.countDown()
                }
                override fun onError(id: String?, errorCode: Int) {
                    if (id == utteranceId) doneLatch.countDown()
                }
            })
            val params = Bundle()
            val queued = tts.synthesizeToFile(text, params, wavFile, utteranceId)
            if (queued != TextToSpeech.SUCCESS) return null
            if (!doneLatch.await(perSlideTimeoutMs, TimeUnit.MILLISECONDS) || !ok.get()) return null
            if (!wavFile.isFile || wavFile.length() < 44L) return null
            WavPcmParser.parseToMonoPcm16(wavFile.readBytes())
        } catch (_: Exception) {
            null
        } finally {
            runCatching { wavFile.delete() }
        }
    }

    private companion object {
        const val CLAUSE_PAUSE_MS = 160L
    }
}
