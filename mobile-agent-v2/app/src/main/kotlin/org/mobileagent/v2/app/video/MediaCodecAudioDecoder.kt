package org.mobileagent.v2.app.video

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Android MediaExtractor + MediaCodec compressed audio decoder (MP3 / M4A / AAC / OGG / MP4 audio
 * tracks) producing 44.1 kHz mono PCM16. The WAV fast path is pure Kotlin so JVM unit tests can
 * exercise decoding/trimming without a device. Every failure path returns null and never throws.
 */
object MediaCodecAudioDecoder {
    const val MAX_DECODE_BYTES = 16 * 1024 * 1024
    const val MAX_DECODE_DURATION_MS = 65_000L
    private const val DEQUEUE_TIMEOUT_US = 10_000L
    private const val MAX_STALL_LOOPS = 400

    /**
     * Decodes compressed audio bytes (or WAV via [WavPcmParser]) into 44.1 kHz mono PCM16.
     * Fast-paths RIFF/WAVE bytes in pure Kotlin, otherwise stages to [tempDir] and runs
     * MediaExtractor + MediaCodec. Returns null on any invalid/oversized/unsupported input.
     */
    fun decodeBytes(
        bytes: ByteArray,
        tempDir: File? = null,
        mimeHint: String? = null,
    ): ShortArray? = decodeBytes(
        bytes = bytes,
        tempDir = tempDir,
        mimeHint = mimeHint,
        trimStartMs = 0L,
        trimEndMs = MAX_DECODE_DURATION_MS,
    )

    /** Same as [decodeBytes] with an optional `[trimStartMs, trimEndMs]` slice on the output timeline. */
    fun decodeBytes(
        bytes: ByteArray,
        tempDir: File?,
        mimeHint: String?,
        trimStartMs: Long,
        trimEndMs: Long,
    ): ShortArray? {
        if (bytes.isEmpty() || bytes.size > MAX_DECODE_BYTES) return null
        // Fast path: pure-Kotlin WAV parser (JVM unit-testable, zero Android media dependency).
        val wav = runCatching { WavPcmParser.parseToMonoPcm16(bytes) }.getOrNull()
        if (wav != null) return trimPcm16(wav, WavPcmParser.TARGET_SAMPLE_RATE, trimStartMs, trimEndMs)

        val normalizedHint = mimeHint?.substringBefore(';')?.trim()?.lowercase()
        if (normalizedHint == "audio/wav" || normalizedHint == "audio/x-wav" || normalizedHint == "audio/wave") {
            return null
        }
        val dir = resolveTempDir(tempDir) ?: return null
        val tmp = File(dir, "audio_decode_${System.nanoTime()}.bin")
        return try {
            FileOutputStream(tmp).use { it.write(bytes) }
            decodeFileInternal(tmp, trimStartMs, trimEndMs)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { if (tmp.exists()) tmp.delete() }
        }
    }

    /** Decodes an audio/video file's first audio track to 44.1 kHz mono PCM16 (trimmed). */
    fun decodeFile(
        file: File,
        trimStartMs: Long = 0L,
        trimEndMs: Long = MAX_DECODE_DURATION_MS,
    ): ShortArray? {
        if (!file.isFile || file.length() <= 0L || file.length() > MAX_DECODE_BYTES) return null
        return runCatching { decodeFileInternal(file, trimStartMs, trimEndMs) }.getOrNull()
    }

    /** Slices a mono PCM16 track to `[trimStartMs, trimEndMs]` clamped to [MAX_DECODE_DURATION_MS]. */
    fun trimPcm16(
        pcm: ShortArray,
        sampleRateHz: Int = WavPcmParser.TARGET_SAMPLE_RATE,
        trimStartMs: Long = 0L,
        trimEndMs: Long = MAX_DECODE_DURATION_MS,
    ): ShortArray? {
        if (pcm.isEmpty() || sampleRateHz <= 0) return null
        val safeStart = trimStartMs.coerceAtLeast(0L)
        val safeEnd = (if (trimEndMs <= 0L) MAX_DECODE_DURATION_MS else trimEndMs)
            .coerceAtMost(MAX_DECODE_DURATION_MS)
        if (safeEnd <= safeStart) return null
        val startIndex = ((safeStart * sampleRateHz) / 1_000L).toInt().coerceIn(0, pcm.size)
        val endIndex = ((safeEnd * sampleRateHz) / 1_000L).toInt().coerceIn(startIndex, pcm.size)
        val maxSlice = ((MAX_DECODE_DURATION_MS * sampleRateHz) / 1_000L).toInt().coerceAtLeast(1)
        val cappedEnd = minOf(endIndex, startIndex + maxSlice)
        if (cappedEnd <= startIndex) return null
        return pcm.copyOfRange(startIndex, cappedEnd)
    }

    private fun resolveTempDir(preferred: File?): File? {
        val candidates = listOfNotNull(
            preferred,
            runCatching { File(System.getProperty("java.io.tmpdir") ?: "") }.getOrNull(),
            runCatching { File("/data/local/tmp") }.getOrNull(),
            runCatching { File("/tmp") }.getOrNull(),
        )
        for (candidate in candidates) {
            if (candidate.path.isBlank()) continue
            if (candidate.isDirectory && candidate.canWrite()) return candidate
            if (!candidate.exists()) {
                val created = runCatching { candidate.mkdirs() }.getOrDefault(false)
                if (created && candidate.isDirectory && candidate.canWrite()) return candidate
            }
        }
        return candidates.firstOrNull { it.path.isNotBlank() }
    }

    private fun decodeFileInternal(file: File, trimStartMs: Long, trimEndMs: Long): ShortArray? {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(file.absolutePath)
            var trackIndex = -1
            var inputFormat: MediaFormat? = null
            val trackCount = extractor.trackCount
            for (i in 0 until trackCount) {
                val format = runCatching { extractor.getTrackFormat(i) }.getOrNull() ?: continue
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    trackIndex = i
                    inputFormat = format
                    break
                }
            }
            val format = inputFormat ?: return null
            if (trackIndex < 0) return null
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
            val srcSampleRate = runCatching { format.getInteger(MediaFormat.KEY_SAMPLE_RATE) }.getOrDefault(0).coerceAtLeast(1)
            val srcChannels = runCatching { format.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }.getOrDefault(1).coerceAtLeast(1)

            val decoder = MediaCodec.createDecoderByType(mime)
            codec = decoder
            decoder.configure(format, null, null, 0)
            decoder.start()

            val info = MediaCodec.BufferInfo()
            var outputChannels = srcChannels.coerceAtMost(8)
            var outputSampleRate = srcSampleRate
            var pcmEncoding = AudioFormat.ENCODING_PCM_16BIT

            var mono = ShortArray(8_192)
            var monoSize = 0
            fun appendSamples(chunk: ShortArray) {
                if (chunk.isEmpty()) return
                if (monoSize + chunk.size > mono.size) {
                    var newCapacity = mono.size.coerceAtLeast(1)
                    while (newCapacity < monoSize + chunk.size) newCapacity *= 2
                    mono = mono.copyOf(newCapacity)
                }
                System.arraycopy(chunk, 0, mono, monoSize, chunk.size)
                monoSize += chunk.size
            }

            var inputDone = false
            var outputDone = false
            var stallLoops = 0
            val maxSourceSamples = ((MAX_DECODE_DURATION_MS * srcSampleRate * srcChannels) / 1_000L)
                .toInt()
                .coerceAtLeast(1)

            while (!outputDone) {
                if (!inputDone) {
                    val inputIndex = runCatching { decoder.dequeueInputBuffer(DEQUEUE_TIMEOUT_US) }.getOrDefault(-1)
                    if (inputIndex >= 0) {
                        val inputBuffer = runCatching { decoder.getInputBuffer(inputIndex) }.getOrNull()
                        if (inputBuffer != null) {
                            inputBuffer.clear()
                            val sampleSize = runCatching { extractor.readSampleData(inputBuffer, 0) }.getOrDefault(-1)
                            val sampleTimeUs = runCatching { extractor.sampleTime }.getOrDefault(0L)
                            if (sampleSize < 0) {
                                runCatching {
                                    decoder.queueInputBuffer(inputIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                }
                                inputDone = true
                            } else {
                                runCatching {
                                    decoder.queueInputBuffer(inputIndex, 0, sampleSize, sampleTimeUs.coerceAtLeast(0L), 0)
                                }
                                runCatching { extractor.advance() }
                                stallLoops = 0
                            }
                        }
                    }
                }

                val outIndex = runCatching { decoder.dequeueOutputBuffer(info, DEQUEUE_TIMEOUT_US) }.getOrDefault(-1)
                when {
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val outFormat = runCatching { decoder.outputFormat }.getOrNull()
                        if (outFormat != null) {
                            outputChannels = runCatching { outFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT) }
                                .getOrDefault(outputChannels)
                                .coerceIn(1, 8)
                            outputSampleRate = runCatching { outFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE) }
                                .getOrDefault(outputSampleRate)
                                .coerceAtLeast(1)
                            pcmEncoding = runCatching { outFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) }
                                .getOrDefault(AudioFormat.ENCODING_PCM_16BIT)
                        }
                        stallLoops = 0
                    }
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        if (inputDone) {
                            stallLoops++
                            if (stallLoops > MAX_STALL_LOOPS) outputDone = true
                        }
                    }
                    outIndex >= 0 -> {
                        stallLoops = 0
                        val outBuffer = runCatching { decoder.getOutputBuffer(outIndex) }.getOrNull()
                        if (outBuffer != null && info.size > 0) {
                            val chunk = runCatching {
                                decodeBufferToMonoShort(outBuffer, info.offset, info.size, pcmEncoding, outputChannels)
                            }.getOrNull()
                            if (chunk != null && chunk.isNotEmpty()) appendSamples(chunk)
                        }
                        runCatching { decoder.releaseOutputBuffer(outIndex, false) }
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                        if (monoSize >= maxSourceSamples) outputDone = true
                    }
                }
            }

            if (monoSize <= 0) return null
            val srcMono = mono.copyOf(monoSize)
            val resampled = if (outputSampleRate == WavPcmParser.TARGET_SAMPLE_RATE) {
                srcMono
            } else {
                WavPcmParser.resampleLinear(srcMono, outputSampleRate, WavPcmParser.TARGET_SAMPLE_RATE)
            }
            return trimPcm16(resampled, WavPcmParser.TARGET_SAMPLE_RATE, trimStartMs, trimEndMs)
        } catch (_: Throwable) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor.release() }
        }
    }

    private fun decodeBufferToMonoShort(
        buffer: java.nio.ByteBuffer,
        offset: Int,
        size: Int,
        pcmEncoding: Int,
        channels: Int,
    ): ShortArray {
        if (size <= 0 || channels <= 0) return ShortArray(0)
        val safeOffset = offset.coerceAtLeast(0).coerceAtMost(buffer.limit())
        val safeSize = size.coerceAtMost(buffer.limit() - safeOffset)
        if (safeSize <= 0) return ShortArray(0)
        val view = buffer.duplicate().apply {
            position(safeOffset)
            limit(safeOffset + safeSize)
        }.slice().order(ByteOrder.LITTLE_ENDIAN)

        if (pcmEncoding == AudioFormat.ENCODING_PCM_FLOAT) {
            val floats = view.asFloatBuffer()
            val frameCount = floats.remaining() / channels
            if (frameCount <= 0) return ShortArray(0)
            val mono = ShortArray(frameCount)
            for (f in 0 until frameCount) {
                var sum = 0.0
                for (c in 0 until channels) {
                    val v = floats.get(f * channels + c)
                    if (v.isFinite()) sum += v.coerceIn(-1f, 1f)
                }
                val avg = (sum / channels).toFloat()
                mono[f] = (avg * 32_767f).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                    .toShort()
            }
            return mono
        }

        // Default: 16-bit signed little-endian PCM; downmix channels to mono by averaging.
        val shorts = view.asShortBuffer()
        val totalSamples = shorts.remaining()
        val frameCount = totalSamples / channels
        if (frameCount <= 0) return ShortArray(0)
        val mono = ShortArray(frameCount)
        for (f in 0 until frameCount) {
            var sum = 0
            for (c in 0 until channels) {
                sum += shorts.get(f * channels + c)
            }
            mono[f] = (sum / channels).toShort()
        }
        return mono
    }
}