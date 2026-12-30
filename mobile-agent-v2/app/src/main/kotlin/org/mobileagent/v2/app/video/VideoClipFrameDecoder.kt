package org.mobileagent.v2.app.video

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import java.io.File

/**
 * Random-access frame source for real-shot video clips (`VIDEO_CLIP` assets).
 * Extracts frames from `[trimStartMs, trimEndMs]` according to normalized [slideProgress],
 * crops them face-safely via [MediaFocalPointDetector.computeCoverCropRect] and draws into a
 * single reused target-size bitmap to avoid per-frame allocations/OOM. [close] releases both the
 * [MediaMetadataRetriever] and the reusable [Bitmap].
 */
class VideoClipFrameSource(
    private val file: File,
    private val trimStartMs: Long,
    private val trimEndMs: Long,
    private val targetWidth: Int,
    private val targetHeight: Int,
    private val focal: FocalPoint,
) : AutoCloseable {

    private val lock = Any()
    private val retriever: MediaMetadataRetriever? = runCatching {
        MediaMetadataRetriever().also { it.setDataSource(file.absolutePath) }
    }.getOrNull()

    val durationMs: Long = runCatching {
        retriever?.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
    }.getOrDefault(0L)

    private var frameBuffer: Bitmap? = null
    private var paint: Paint? = null
    private var lastFrameTimeMs: Long = Long.MIN_VALUE
    private var closed = false

    /**
     * Returns the reused target-size frame bitmap for [slideProgress] in `[0..1]`, or null when the
     * source is closed / unreadable. Callers must not recycle the returned bitmap.
     */
    fun frameAt(slideProgress: Float): Bitmap? {
        synchronized(lock) {
            if (closed) return null
            val r = retriever ?: return null
            val tw = targetWidth.coerceAtLeast(1)
            val th = targetHeight.coerceAtLeast(1)
            val startMs = trimStartMs.coerceAtLeast(0L)
            val rawEnd = if (trimEndMs > startMs) trimEndMs else startMs + 1L
            val boundedEnd = if (durationMs > 0L) minOf(rawEnd, durationMs) else rawEnd
            val endMs = if (boundedEnd > startMs) boundedEnd else startMs + 1L
            val progress = if (slideProgress.isFinite()) slideProgress.coerceIn(0f, 1f) else 0f
            val timeMs = (startMs + ((endMs - startMs) * progress.toDouble()).toLong()).coerceAtLeast(0L)

            var buffer = frameBuffer
            if (buffer == null || buffer.isRecycled) {
                buffer = runCatching { Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888) }.getOrNull() ?: return null
                frameBuffer = buffer
            }
            val target = buffer ?: return null
            if (timeMs == lastFrameTimeMs) return target

            val src = runCatching {
                r.getFrameAtTime(timeMs * 1_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull() ?: return null
            try {
                val crop = MediaFocalPointDetector.computeCoverCropRect(src.width, src.height, tw, th, focal)
                if (crop.width <= 0 || crop.height <= 0) return null
                val canvas = Canvas(target)
                val drawPaint = paint ?: Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).also { paint = it }
                canvas.drawBitmap(
                    src,
                    Rect(crop.left, crop.top, crop.right, crop.bottom),
                    Rect(0, 0, tw, th),
                    drawPaint,
                )
                lastFrameTimeMs = timeMs
                return target
            } catch (_: Throwable) {
                return null
            } finally {
                runCatching { if (!src.isRecycled) src.recycle() }
            }
        }
    }

    fun renderFrame(slideProgress: Float): Bitmap? = frameAt(slideProgress)

    fun decodeFrame(slideProgress: Float): Bitmap? = frameAt(slideProgress)

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching {
                frameBuffer?.let { if (!it.isRecycled) it.recycle() }
            }
            frameBuffer = null
            paint = null
            lastFrameTimeMs = Long.MIN_VALUE
            runCatching { retriever?.release() }
        }
    }

    companion object {
        /** Extracts the clip's trimmed audio track as 44.1 kHz mono PCM16 via [MediaCodecAudioDecoder]. */
        fun extractClipAudioPcm(file: File, trimStartMs: Long, trimEndMs: Long): ShortArray? =
            MediaCodecAudioDecoder.decodeFile(file, trimStartMs, trimEndMs)
    }
}

/** Top-level alias for [VideoClipFrameSource.extractClipAudioPcm]. */
fun extractClipAudioPcm(file: File, trimStartMs: Long, trimEndMs: Long): ShortArray? =
    MediaCodecAudioDecoder.decodeFile(file, trimStartMs, trimEndMs)