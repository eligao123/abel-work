package org.mobileagent.v2.app.remote.tunnel

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.GlobalHistogramBinarizer
import com.google.zxing.common.HybridBinarizer
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** In-app pairing QR scanner backed by Camera2 and offline zxing core. */
class AbelQrScannerActivity : Activity() {
    private lateinit var textureView: TextureView
    private lateinit var guideText: TextView
    private lateinit var cancelButton: TextView
    private lateinit var messageCard: LinearLayout
    private lateinit var messageText: TextView
    private lateinit var returnButton: TextView

    private var cameraManager: CameraManager? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var selectedPreviewSize: Size? = null
    private var sensorOrientation: Int = 90

    private var decodeThread: HandlerThread? = null
    private var decodeHandler: Handler? = null
    private var mainHandler: Handler? = null

    @Volatile
    private var activityResumed = false
    private var surfaceReady = false
    private var cameraStarted = false
    @Volatile
    private var analysisActive = false
    @Volatile
    private var decoded = false
    private var messageVisible = false
    @Volatile
    private var lastDecodeMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        actionBar?.hide()
        val currentPalette = MarsThemeController(this).palette(resources.configuration)
        window.decorView.setBackgroundColor(currentPalette.bgCanvas)
        mainHandler = Handler(mainLooper)
        ensureDecodeThread()

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val overlayView = ViewfinderOverlayView(this, currentPalette).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        guideText = TextView(this).apply {
            text = AbelWorkTunnelCopy.SCAN_GUIDE
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        guideText.background = MarsLegacyPanelStyler.rounded(
            this, currentPalette.bgSurface, currentPalette.borderSubtle, 14,
        )
        cancelButton = TextView(this).apply {
            text = AbelWorkTunnelCopy.SCAN_CANCEL_ACTION
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = dp(48)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            isClickable = true
            isFocusable = true
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { finish() }
        }
        messageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = MarsLegacyPanelStyler.rounded(
                this@AbelQrScannerActivity, currentPalette.surfaceElevated, currentPalette.borderSubtle, 18,
            )
            visibility = View.GONE
        }
        messageText = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_TEXT)
        }
        returnButton = TextView(this).apply {
            text = AbelWorkTunnelCopy.SCAN_RETURN_ACTION
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            minHeight = dp(48)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            isClickable = true
            isFocusable = true
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_ACTION)
            setOnClickListener { finish() }
        }
        messageCard.addView(
            messageText,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        messageCard.addView(
            returnButton,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(14) },
        )

        val root = FrameLayout(this).apply {
            setBackgroundColor(currentPalette.bgCanvas)
        }
        root.addView(textureView)
        root.addView(overlayView)
        root.addView(
            guideText,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(40)
                marginStart = dp(20)
                marginEnd = dp(20)
            },
        )
        root.addView(
            cancelButton,
            FrameLayout.LayoutParams(
                dp(148),
                dp(48),
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(32) },
        )
        root.addView(
            messageCard,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ).apply {
                marginStart = dp(24)
                marginEnd = dp(24)
            },
        )
        root.setOnApplyWindowInsetsListener { _, insets ->
            val topInset: Int
            val bottomInset: Int
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sys = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                topInset = sys.top
                bottomInset = sys.bottom
            } else {
                @Suppress("DEPRECATION")
                val systemTop = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                val systemBottom = insets.systemWindowInsetBottom
                topInset = systemTop
                bottomInset = systemBottom
            }
            var changed = false
            val guideParams = guideText.layoutParams as FrameLayout.LayoutParams
            val wantedGuideTop = topInset + dp(20)
            if (guideParams.topMargin != wantedGuideTop) {
                guideParams.topMargin = wantedGuideTop
                guideText.layoutParams = guideParams
                changed = true
            }
            val cancelParams = cancelButton.layoutParams as FrameLayout.LayoutParams
            val wantedCancelBottom = bottomInset + dp(24)
            if (cancelParams.bottomMargin != wantedCancelBottom) {
                cancelParams.bottomMargin = wantedCancelBottom
                cancelButton.layoutParams = cancelParams
                changed = true
            }
            if (changed) root.requestLayout()
            insets
        }
        MarsLegacyPanelStyler.apply(root, currentPalette)
        setContentView(root)
        root.requestApplyInsets()

        cameraManager = getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                surfaceReady = true
                ensureCameraStarted()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                selectedPreviewSize?.let { previewSize ->
                    applyPreviewTransform(previewSize, sensorOrientation)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                surfaceReady = false
                releaseCamera()
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }

        if (hasCameraPermission()) {
            ensureCameraStarted()
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), REQUEST_CAMERA_PERMISSION)
        }
    }

    override fun onResume() {
        super.onResume()
        activityResumed = true
        if (hasCameraPermission() && !messageVisible) {
            ensureDecodeThread()
            ensureCameraStarted()
        }
    }

    override fun onPause() {
        activityResumed = false
        releaseCamera()
        stopDecodeThread()
        super.onPause()
    }

    override fun onDestroy() {
        activityResumed = false
        analysisActive = false
        releaseCamera()
        stopDecodeThread()
        mainHandler = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CAMERA_PERMISSION) return
        val granted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
        if (granted) {
            ensureDecodeThread()
            ensureCameraStarted()
        } else {
            showMessage(AbelWorkTunnelCopy.SCAN_PERMISSION_MESSAGE)
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun ensureDecodeThread() {
        if (decodeThread != null) return
        val thread = HandlerThread("AbelQrDecode")
        thread.start()
        decodeThread = thread
        decodeHandler = Handler(thread.looper)
    }

    private fun stopDecodeThread() {
        decodeHandler = null
        val thread = decodeThread
        decodeThread = null
        thread?.quitSafely()
    }

    private fun ensureCameraStarted() {
        if (!activityResumed || cameraStarted || isFinishing || isDestroyed || messageVisible || !surfaceReady) return
        if (!hasCameraPermission()) return
        val manager = cameraManager ?: return
        if (decodeHandler == null) return
        try {
            val cameraId = findBackCameraId(manager)
            if (cameraId == null) {
                showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                return
            }
            val characteristics = manager.getCameraCharacteristics(cameraId)
            val orientation = characteristics.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val map = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                return
            }
            val previewOutputs = map.getOutputSizes(SurfaceTexture::class.java)?.toList().orEmpty()
            val analysisOutputs = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList().orEmpty()
            val chosenPreview = pickSize(previewOutputs, 1280, 720)
            val chosenAnalysis = pickSize(analysisOutputs, 1920, 1080)
            if (chosenPreview == null || chosenAnalysis == null) {
                showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                return
            }
            selectedPreviewSize = chosenPreview
            sensorOrientation = orientation
            textureView.surfaceTexture?.setDefaultBufferSize(chosenPreview.width, chosenPreview.height)
            applyPreviewTransform(chosenPreview, orientation)
            cameraStarted = true
            manager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (!cameraStarted || !activityResumed || isFinishing || isDestroyed) {
                            runCatching { camera.close() }
                            return
                        }
                        cameraDevice = camera
                        startCaptureSession(camera, chosenAnalysis)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        if (cameraDevice === camera || cameraDevice == null) {
                            releaseCamera()
                            if (!isFinishing && !isDestroyed) {
                                showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                            }
                        }
                        runCatching { camera.close() }
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        if (cameraDevice === camera || cameraDevice == null) {
                            releaseCamera()
                            if (!isFinishing && !isDestroyed) {
                                showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                            }
                        }
                        runCatching { camera.close() }
                    }
                },
                mainHandler,
            )
        } catch (_: Exception) {
            releaseCamera()
            showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
        }
    }

    private fun findBackCameraId(manager: CameraManager): String? {
        val ids = runCatching { manager.cameraIdList.toList() }.getOrNull().orEmpty()
        return ids.firstOrNull { id ->
            runCatching {
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            }.getOrDefault(false)
        }
    }

    private fun startCaptureSession(camera: CameraDevice, size: Size) {
        if (!cameraStarted || !activityResumed || isFinishing || isDestroyed) return
        val texture = textureView.surfaceTexture
        if (texture == null) {
            releaseCamera()
            return
        }
        try {
            val surface = Surface(texture)
            previewSurface = surface
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 2)
            imageReader = reader
            val threadHandler = decodeHandler ?: return
            reader.setOnImageAvailableListener({ source ->
                if (!analysisActive || decoded || isFinishing || isDestroyed) {
                    runCatching { source.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                val now = System.currentTimeMillis()
                if (now - lastDecodeMs < DECODE_INTERVAL_MS) {
                    runCatching { source.acquireLatestImage()?.close() }
                    return@setOnImageAvailableListener
                }
                lastDecodeMs = now
                val image = runCatching { source.acquireLatestImage() }.getOrNull()
                    ?: return@setOnImageAvailableListener
                var rawText: String? = null
                try {
                    rawText = decodeImage(image)
                } catch (_: Exception) {
                    rawText = null
                } finally {
                    runCatching { image.close() }
                }
                val found = rawText
                if (!found.isNullOrBlank() && activityResumed && !isFinishing && !isDestroyed) {
                    analysisActive = false
                    decoded = true
                    val ticketForResult = if (found.length > AbelQrTicketExtractor.MAX_QR_TICKET_CHARS) {
                        ""
                    } else {
                        found
                    }
                    mainHandler?.post { completeWithTicket(ticketForResult) }
                }
            }, threadHandler)
            analysisActive = true
            camera.createCaptureSession(
                listOf(surface, reader.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isFinishing || isDestroyed || cameraDevice !== camera) {
                            runCatching { session.close() }
                            return
                        }
                        captureSession = session
                        try {
                            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            builder.addTarget(surface)
                            builder.addTarget(reader.surface)
                            builder.set(
                                CaptureRequest.CONTROL_AF_MODE,
                                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                            )
                            previewRequestBuilder = builder
                            session.setRepeatingRequest(builder.build(), null, mainHandler)
                        } catch (_: Exception) {
                            showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                        }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        analysisActive = false
                        if (!isFinishing && !isDestroyed) {
                            showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
                        }
                    }
                },
                mainHandler,
            )
        } catch (_: Exception) {
            showMessage(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
        }
    }

    private fun decodeImage(image: Image): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        if (width <= 0 || height <= 0) return null
        val buffer = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        val yBytes = ByteArray(width * height)
        val row = ByteArray(rowStride)
        buffer.rewind()
        for (y in 0 until height) {
            val remaining = buffer.remaining()
            if (remaining <= 0) break
            val toRead = min(rowStride, remaining)
            buffer.get(row, 0, toRead)
            val rowOffset = y * width
            if (pixelStride == 1 && toRead >= width) {
                System.arraycopy(row, 0, yBytes, rowOffset, width)
            } else {
                for (x in 0 until width) {
                    val index = x * pixelStride
                    yBytes[rowOffset + x] = if (index < toRead) row[index] else 0
                }
            }
        }
        return decodeQrLuminance(yBytes, width, height)
    }

    private fun completeWithTicket(rawTicket: String) {
        if (!activityResumed || isFinishing || isDestroyed) return
        releaseCamera()
        setResult(
            RESULT_OK,
            Intent().putExtra(EXTRA_RAW_TICKET, rawTicket),
        )
        finish()
    }

    private fun showMessage(message: String) {
        releaseCamera()
        messageVisible = true
        messageText.text = message
        messageCard.visibility = View.VISIBLE
        guideText.visibility = View.GONE
        cancelButton.visibility = View.GONE
    }

    private fun releaseCamera() {
        analysisActive = false
        captureSession?.let { session -> runCatching { session.close() } }
        captureSession = null
        previewRequestBuilder = null
        imageReader?.setOnImageAvailableListener(null, null)
        imageReader?.let { reader -> runCatching { reader.close() } }
        imageReader = null
        previewSurface?.let { surface -> runCatching { surface.release() } }
        previewSurface = null
        cameraDevice?.let { device -> runCatching { device.close() } }
        cameraDevice = null
        cameraStarted = false
        lastDecodeMs = 0L
    }

    private fun pickSize(sizes: List<Size>, targetWidth: Int, targetHeight: Int): Size? {
        if (sizes.isEmpty()) return null
        val targetRatio = targetWidth.toFloat() / targetHeight.toFloat()
        return sizes
            .filter { it.width > 0 && it.height > 0 }
            .minByOrNull { size ->
                val ratioDelta = abs(size.width.toFloat() / size.height.toFloat() - targetRatio)
                val area = size.width.toLong() * size.height.toLong()
                val areaPenalty = if (area in 640L * 480L..1920L * 1080L) 0f else 1f
                ratioDelta + areaPenalty + abs(size.width - targetWidth) / targetWidth.toFloat() * 0.1f
            }
    }

    private fun applyPreviewTransform(previewSize: Size, sensorOrientation: Int) {
        val viewWidth = textureView.width
        val viewHeight = textureView.height
        if (viewWidth <= 0 || viewHeight <= 0) return
        val contentWidth: Float
        val contentHeight: Float
        if (sensorOrientation == 90 || sensorOrientation == 270) {
            contentWidth = previewSize.height.toFloat()
            contentHeight = previewSize.width.toFloat()
        } else {
            contentWidth = previewSize.width.toFloat()
            contentHeight = previewSize.height.toFloat()
        }
        val targetScale = max(viewWidth / contentWidth, viewHeight / contentHeight)
        val sx = (contentWidth * targetScale) / viewWidth
        val sy = (contentHeight * targetScale) / viewHeight
        val matrix = Matrix()
        matrix.setScale(sx, sy, viewWidth / 2f, viewHeight / 2f)
        textureView.setTransform(matrix)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private class ViewfinderOverlayView(
        context: Activity,
        private val palette: MarsPalette,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val width = width.toFloat()
            val height = height.toFloat()
            if (width <= 0f || height <= 0f) return
            val boxSize = min(width, height) * 0.68f
            val left = (width - boxSize) / 2f
            val top = (height - boxSize) / 2f
            val right = left + boxSize
            val bottom = top + boxSize

            paint.style = Paint.Style.FILL
            paint.color = palette.scrim
            if (top > 0f) canvas.drawRect(0f, 0f, width, top, paint)
            if (bottom < height) canvas.drawRect(0f, bottom, width, height, paint)
            canvas.drawRect(0f, top, left, bottom, paint)
            canvas.drawRect(right, top, width, bottom, paint)

            paint.style = Paint.Style.STROKE
            paint.strokeWidth = context.dp(2).toFloat()
            paint.color = palette.accentPrimary
            canvas.drawRoundRect(
                RectF(left, top, right, bottom),
                context.dp(18).toFloat(),
                context.dp(18).toFloat(),
                paint,
            )

            paint.strokeWidth = context.dp(5).toFloat()
            val corner = context.dp(28).toFloat()
            val edge = context.dp(6).toFloat()
            canvas.drawLine(left, top + corner, left, top + edge, paint)
            canvas.drawLine(left + edge, top, left + corner, top, paint)
            canvas.drawLine(right, top + corner, right, top + edge, paint)
            canvas.drawLine(right - corner, top, right - edge, top, paint)
            canvas.drawLine(left, bottom - corner, left, bottom - edge, paint)
            canvas.drawLine(left + edge, bottom, left + corner, bottom, paint)
            canvas.drawLine(right, bottom - corner, right, bottom - edge, paint)
            canvas.drawLine(right - corner, bottom, right - edge, bottom, paint)
        }
    }

    companion object {
        const val EXTRA_RAW_TICKET = "raw_ticket"
        private const val REQUEST_CAMERA_PERMISSION = 4102
        private const val DECODE_INTERVAL_MS = 160L

        internal fun buildQrDecodeHints(): Map<DecodeHintType, Any> = mapOf(
            DecodeHintType.TRY_HARDER to true,
            DecodeHintType.ALSO_INVERTED to true,
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
        )

        internal fun decodeQrLuminance(yBytes: ByteArray, width: Int, height: Int): String? {
            if (width <= 0 || height <= 0) return null
            val expectedPixels = width.toLong() * height.toLong()
            if (expectedPixels <= 0L ||
                expectedPixels > Int.MAX_VALUE.toLong() ||
                yBytes.size.toLong() < expectedPixels
            ) {
                return null
            }
            val source = PlanarYUVLuminanceSource(yBytes, width, height, 0, 0, width, height, false)
            val reader = MultiFormatReader().apply { setHints(buildQrDecodeHints()) }
            return try {
                try {
                    reader.decodeWithState(BinaryBitmap(HybridBinarizer(source)))?.text
                } catch (_: Exception) {
                    null
                } ?: run {
                    reader.reset()
                    try {
                        reader.decodeWithState(BinaryBitmap(GlobalHistogramBinarizer(source)))?.text
                    } catch (_: Exception) {
                        null
                    }
                }
            } finally {
                reader.reset()
            }
        }
    }
}
