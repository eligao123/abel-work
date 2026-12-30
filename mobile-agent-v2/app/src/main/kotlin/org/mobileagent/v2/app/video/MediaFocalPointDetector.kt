package org.mobileagent.v2.app.video

import android.graphics.Bitmap
import android.graphics.PointF
import android.media.FaceDetector
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Normalized focal point (0..1) for face-safe cover cropping. Values are clamped into
 * `[MIN_FOCAL..MAX_FOCAL]` by [clamped] and by every geometry consumer.
 */
data class FocalPoint(
    val x: Float = DEFAULT_X,
    val y: Float = DEFAULT_Y,
    val hasFace: Boolean = false,
) {
    fun clamped(): FocalPoint = FocalPoint(
        x = MediaFocalPointDetector.clampFocal(x),
        y = MediaFocalPointDetector.clampFocal(y),
        hasFace = hasFace,
    )

    companion object {
        const val DEFAULT_X = 0.5f
        const val DEFAULT_Y = 0.42f
        val CENTER = FocalPoint(DEFAULT_X, DEFAULT_Y, hasFace = false)
    }
}

/** Integer crop rectangle inside the source bitmap (`right` / `bottom` are exclusive). */
data class CropRectInt(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
}

/**
 * Face-aware focal point detection + pure-Kotlin cover crop geometry.
 * `computeCoverCropRect` has zero Android dependency and is verified by JVM unit tests;
 * [detectFromBitmap] runs Android's [FaceDetector] on a `<= 320px` RGB_565 copy and falls
 * back to an upper-third luminance saliency centroid (then to a safe default) on any failure.
 */
object MediaFocalPointDetector {
    const val MIN_FOCAL = 0.15f
    const val MAX_FOCAL = 0.85f
    private const val MAX_DETECT_EDGE_PX = 320
    private const val MAX_FACES = 4
    private const val FACE_HEADROOM_ANCHOR_Y = 0.56

    fun clampFocal(value: Float): Float =
        if (value.isFinite()) value.coerceIn(MIN_FOCAL, MAX_FOCAL) else FocalPoint.DEFAULT_X

    /**
     * Pure-Kotlin aspect-fill ("cover") crop window centered around [focal]. The crop keeps the
     * destination aspect ratio and clamps inside the source bounds. When a face is detected the
     * vertical anchor biases slightly upward so the top of the head is not cut off.
     */
    fun computeCoverCropRect(
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
        focal: FocalPoint,
    ): CropRectInt {
        if (srcW <= 0 || srcH <= 0 || dstW <= 0 || dstH <= 0) return CropRectInt(0, 0, 0, 0)
        val dstAspect = dstW.toDouble() / dstH.toDouble()
        val srcAspect = srcW.toDouble() / srcH.toDouble()
        val cropW: Int
        val cropH: Int
        if (srcAspect > dstAspect) {
            cropH = srcH
            cropW = (srcH * dstAspect).roundToInt().coerceIn(1, srcW)
        } else {
            cropW = srcW
            cropH = (srcW / dstAspect).roundToInt().coerceIn(1, srcH)
        }
        val focalX = clampFocal(focal.x) * srcW
        val focalY = clampFocal(focal.y) * srcH
        val anchorY = if (focal.hasFace) FACE_HEADROOM_ANCHOR_Y else 0.5
        val maxLeft = (srcW - cropW).coerceAtLeast(0)
        val maxTop = (srcH - cropH).coerceAtLeast(0)
        val left = (focalX - cropW / 2.0).roundToInt().coerceIn(0, maxLeft)
        val top = (focalY - cropH * anchorY).roundToInt().coerceIn(0, maxTop)
        return CropRectInt(left, top, left + cropW, top + cropH)
    }

    /**
     * Detects a face on [bitmap] (scaled to <= 320px, RGB_565) and returns a clamped focal point.
     * Without a face, uses the brightness-saliency centroid of the upper third. Never throws.
     */
    fun detectFromBitmap(bitmap: Bitmap): FocalPoint {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return FocalPoint.CENTER
        var scaled: Bitmap? = null
        var rgb565: Bitmap? = null
        try {
            val longest = max(bitmap.width, bitmap.height)
            val scale = if (longest > MAX_DETECT_EDGE_PX) MAX_DETECT_EDGE_PX.toFloat() / longest.toFloat() else 1f
            val w = (bitmap.width * scale).roundToInt().coerceAtLeast(1)
            val h = (bitmap.height * scale).roundToInt().coerceAtLeast(1)
            val scaledLocal: Bitmap = if (w == bitmap.width && h == bitmap.height) {
                bitmap
            } else {
                Bitmap.createScaledBitmap(bitmap, w, h, true)
            }
            scaled = scaledLocal
            val rgbLocal: Bitmap = if (scaledLocal.config == Bitmap.Config.RGB_565) {
                scaledLocal
            } else {
                scaledLocal.copy(Bitmap.Config.RGB_565, false) ?: return FocalPoint.CENTER
            }
            rgb565 = rgbLocal

            val face = detectLargestFace(rgbLocal)
            if (face != null) {
                val fx = (face.first / rgbLocal.width.toFloat()).coerceIn(MIN_FOCAL, MAX_FOCAL)
                val fy = (face.second / rgbLocal.height.toFloat()).coerceIn(MIN_FOCAL, MAX_FOCAL)
                return FocalPoint(fx, fy, hasFace = true)
            }
            return detectUpperThirdSaliency(rgbLocal) ?: FocalPoint.CENTER
        } catch (_: Throwable) {
            return FocalPoint.CENTER
        } finally {
            val rgb = rgb565
            val scaledLocalRef = scaled
            runCatching { if (rgb != null && rgb !== scaledLocalRef && !rgb.isRecycled) rgb.recycle() }
            runCatching { if (scaledLocalRef != null && scaledLocalRef !== bitmap && !scaledLocalRef.isRecycled) scaledLocalRef.recycle() }
        }
    }

    /** Returns (centerX, centerY, eyesDistance) of the largest detected face, or null. */
    private fun detectLargestFace(bitmap: Bitmap): Triple<Float, Float, Float>? {
        val detector = FaceDetector(bitmap.width, bitmap.height, MAX_FACES)
        val faces = arrayOfNulls<FaceDetector.Face>(MAX_FACES)
        val found = runCatching { detector.findFaces(bitmap, faces) }.getOrDefault(0)
        if (found <= 0) return null
        val mid = PointF()
        var best: Triple<Float, Float, Float>? = null
        for (i in 0 until found.coerceAtMost(faces.size)) {
            val candidate = faces[i] ?: continue
            val parsed = runCatching {
                candidate.getMidPoint(mid)
                Triple(mid.x, mid.y, candidate.eyesDistance())
            }.getOrNull() ?: continue
            if (parsed.third > (best?.third ?: -1f)) best = parsed
        }
        return best
    }

    /** Brightness-saliency centroid restricted to the upper third of the frame. */
    private fun detectUpperThirdSaliency(bitmap: Bitmap): FocalPoint? {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val rowLimit = max(1, h / 3)
        var weightSum = 0.0
        var xSum = 0.0
        var ySum = 0.0
        var minLum = 255.0
        var maxLum = 0.0
        for (y in 0 until rowLimit) {
            val rowBase = y * w
            for (x in 0 until w) {
                val pixel = pixels[rowBase + x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val lum = 0.299 * r + 0.587 * g + 0.114 * b
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                val weight = lum * lum
                weightSum += weight
                xSum += weight * x
                ySum += weight * y
            }
        }
        if (weightSum <= 1e-6 || (maxLum - minLum) < 12.0) return null
        val cx = (xSum / weightSum) / w.toDouble()
        val cy = (ySum / weightSum) / h.toDouble()
        return FocalPoint(
            x = cx.toFloat().coerceIn(MIN_FOCAL, MAX_FOCAL),
            y = cy.toFloat().coerceIn(MIN_FOCAL, MAX_FOCAL),
            hasFace = false,
        )
    }
}