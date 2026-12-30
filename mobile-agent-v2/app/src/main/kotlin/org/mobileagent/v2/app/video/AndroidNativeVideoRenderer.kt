package org.mobileagent.v2.app.video

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.view.Surface
import org.mobileagent.v2.app.EmergencyStopBus
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.Locale

sealed interface VideoRenderOutcome {
    data class Success(val artifact: VideoRenderArtifact) : VideoRenderOutcome
    data class Failure(
        val status: VideoJobStatus,
        val errorCode: String,
        val message: String,
    ) : VideoRenderOutcome
}

interface VideoStoryboardRenderer {
    fun render(
        request: VideoStoryboardRequest,
        sessionId: String?,
        outputDir: File,
        isCancelled: () -> Boolean,
    ): VideoRenderOutcome

    fun render(
        request: VideoStoryboardRequest,
        sessionId: String?,
        outputDir: File,
        isCancelled: () -> Boolean,
        onProgress: (VideoRenderProgress) -> Unit,
    ): VideoRenderOutcome = render(request, sessionId, outputDir, isCancelled)
}

/**
 * Zero-dependency Android native H.264 + AAC MP4 motion composer:
 * - Resolves sandboxed user assets (`assetId`) and optional BYOK editorial illustrations (`!localOnly`)
 * - Three-tier narration routing (BYOK `/v1/audio/speech` -> prosody-tuned local Chinese TTS)
 * - Procedural warm BGM + transition accents + RMS voice-activity ducking (`ProceduralAudioSynth`)
 * - Double-buffered 0.38s inter-slide transitions & 2.5D virtual camera motion
 * - `MediaCodec.createInputSurface()` hardware direct-draw primary path with graceful software YUV fallback
 */
class AndroidNativeVideoRenderer(
    private val context: Context,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val narrationSynthesizer: NarrationSynthesizer = AndroidTtsNarrationSynthesizer(context, emergencyStopBus),
    private val assetResolver: (String) -> String? = { null },
    private val slideImageGenerator: SlideImageGenerator? = null,
    private val preferHardwareSurface: Boolean = false,
    private val assetMetadataResolver: (String) -> VideoMediaAsset? = { null },
    private val cloudVideoClient: MultiDialectCloudVideoClient? = null,
    private val preferEglHardwareSurface: Boolean = false,
) : VideoStoryboardRenderer {

    override fun render(
        request: VideoStoryboardRequest,
        sessionId: String?,
        outputDir: File,
        isCancelled: () -> Boolean,
    ): VideoRenderOutcome = render(request, sessionId, outputDir, isCancelled) {}

    override fun render(
        request: VideoStoryboardRequest,
        sessionId: String?,
        outputDir: File,
        isCancelled: () -> Boolean,
        onProgress: (VideoRenderProgress) -> Unit,
    ): VideoRenderOutcome {
        val startedAtMs = System.currentTimeMillis()
        var lastEmitMs = 0L
        val totalSlides = request.slides.size.coerceAtLeast(1)
        fun emit(
            stage: VideoRenderStage,
            fraction: Float,
            currentSlide: Int,
            detail: String,
            force: Boolean = false,
        ) {
            val now = System.currentTimeMillis()
            if (!force && now - lastEmitMs < 180L) return
            lastEmitMs = now
            runCatching {
                onProgress(
                    VideoRenderProgress(
                        videoId = request.videoId,
                        title = request.title,
                        aspectRatio = request.aspectRatio,
                        stage = stage,
                        progress = fraction.coerceIn(0f, 1f),
                        currentSlide = currentSlide,
                        totalSlides = totalSlides,
                        detail = detail,
                        startedAtMs = startedAtMs,
                        updatedAtMs = now,
                    ),
                )
            }
        }
        emit(VideoRenderStage.ASSETS, 0.05f, 1, "正在准备分镜素材…", force = true)
        if (isCancelled() || emergencyStopBus.isKilled()) {
            return VideoRenderOutcome.Failure(VideoJobStatus.CANCELLED_ESTOP, VideoStoryboardPolicy.ERR_ESTOP, "已急停，取消渲染。")
        }
        outputDir.mkdirs()
        val assetsCacheDir = VideoAssetRepository.managedAssetsDir(outputDir)
        val tempFile = File(outputDir, "${request.videoId}.tmp.mp4")
        val finalFile = File(outputDir, "${request.videoId}.mp4")
        val thumbFile = File(outputDir, "${request.videoId}.png")

        try {
            val filmStyleBible = FilmStyleBible(
                look = CinematicLookPreset.parse(request.lookPreset),
                lightRig = CinematicLightRig.parse(request.lightRig),
                letterboxEnabled = request.letterboxEnabled,
                animatedGrain = true,
            )
            val dpFragment = filmStyleBible.dpPromptFragment()
            val resolvedAssetMetas = HashMap<Int, VideoMediaAsset?>()
            // 1. Resolve imported assets, real video clips & optional BYOK illustrations / B-Roll (strictly gated by !localOnly).
            val enrichedSlides = request.slides.mapIndexed { idx, slide ->
                val assetMeta = slide.assetId?.let(assetMetadataResolver)
                resolvedAssetMetas[idx] = assetMeta
                val resolvedAssetPath = if (slide.imagePath.isNullOrBlank() && !slide.assetId.isNullOrBlank()) {
                    if (assetMeta?.mediaKind == AssetMediaKind.VIDEO_CLIP) null else assetResolver(slide.assetId)
                } else {
                    slide.imagePath
                }
                val resolvedClipPath = when {
                    !slide.videoClipPath.isNullOrBlank() -> slide.videoClipPath
                    assetMeta?.mediaKind == AssetMediaKind.VIDEO_CLIP -> assetMeta.filePath
                    !request.localOnly && !slide.videoPrompt.isNullOrBlank() && cloudVideoClient != null -> {
                        val brollPrompt = "${slide.videoPrompt}. $dpFragment".take(MultiDialectCloudVideoClient.MAX_PROMPT_CHARS)
                        val durSec = (slide.durationMs / 1_000L).toInt().coerceIn(2, 10)
                        runCatching {
                            cloudVideoClient?.generateSlideClip(
                                prompt = brollPrompt,
                                aspectRatio = request.aspectRatio,
                                durationSec = durSec,
                                cacheDir = assetsCacheDir,
                                localOnly = request.localOnly,
                                isCancelled = { isCancelled() || emergencyStopBus.isKilled() },
                            )
                        }.getOrNull()
                    }
                    else -> null
                }
                val resolvedImage = if (resolvedClipPath.isNullOrBlank() &&
                    resolvedAssetPath.isNullOrBlank() &&
                    !request.localOnly &&
                    !slide.visualPrompt.isNullOrBlank()
                ) {
                    val styledPrompt = "${slide.visualPrompt}. $dpFragment".take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)
                    runCatching {
                        slideImageGenerator?.generateSlideImage(
                            prompt = styledPrompt,
                            aspectRatio = request.aspectRatio,
                            cacheDir = assetsCacheDir,
                            localOnly = request.localOnly,
                            isCancelled = { isCancelled() || emergencyStopBus.isKilled() },
                        )
                    }.getOrNull()
                } else {
                    resolvedAssetPath
                }
                val resolvedHtml = if (slide.htmlContent.isNullOrBlank() && !slide.htmlTemplateId.isNullOrBlank()) {
                    HtmlSceneTemplates.templateById(slide.htmlTemplateId)
                } else {
                    slide.htmlContent
                }
                slide.copy(
                    imagePath = resolvedImage,
                    videoClipPath = resolvedClipPath,
                    htmlContent = resolvedHtml,
                )
            }
            val effectiveRequest = request.copy(slides = enrichedSlides)

            // 2. Synthesize narration (cloud BYOK when allowed -> prosody-tuned local TTS fallback).
            val shouldSpeak = effectiveRequest.enableNarration &&
                effectiveRequest.voiceStyle != VideoVoiceStyle.SILENT &&
                effectiveRequest.slides.any { it.narration.isNotBlank() }
            emit(VideoRenderStage.AUDIO, 0.30f, 0, if (shouldSpeak) "正在合成旁白配音…" else "正在准备背景音轨…", force = true)
            val slideAudioPcm = if (shouldSpeak) {
                runCatching {
                    narrationSynthesizer.synthesizeSlides(
                        narrations = effectiveRequest.slides.map { it.narration },
                        voiceStyle = effectiveRequest.voiceStyle,
                        localOnly = effectiveRequest.localOnly,
                        isCancelled = { isCancelled() || emergencyStopBus.isKilled() },
                    )
                }.getOrElse { effectiveRequest.slides.map { null } }
            } else {
                effectiveRequest.slides.map { null }
            }
            if (isCancelled() || emergencyStopBus.isKilled()) {
                return VideoRenderOutcome.Failure(VideoJobStatus.CANCELLED_ESTOP, VideoStoryboardPolicy.ERR_ESTOP, "已急停，取消渲染。")
            }

            val jCutLead = if (effectiveRequest.jCutEnabled && effectiveRequest.slides.size > 1) 260L else 0L
            val aligned = WavPcmParser.assembleAlignedPcmTrack(
                requestedDurationsMs = effectiveRequest.slides.map { it.durationMs },
                slideAudioPcm = slideAudioPcm,
                jCutLeadMs = jCutLead,
            )

            // 3. Build warm 4-act procedural (or imported WAV) BGM + transition accents + optional clip ambient mix.
            val totalDurationMs = aligned.totalDurationMs.coerceAtLeast(1_000L)
            val boundariesMs = ArrayList<Long>(aligned.slideDurationsMs.size)
            var runningMs = 0L
            for (i in aligned.slideDurationsMs.indices) {
                if (i > 0) boundariesMs += runningMs
                runningMs += aligned.slideDurationsMs[i]
            }
            val targetSamples = ((totalDurationMs * WavPcmParser.TARGET_SAMPLE_RATE.toLong()) / 1_000L).toInt().coerceAtLeast(1)
            val clipAmbientPcm = buildClipAmbientTrack(effectiveRequest.slides, aligned.slideDurationsMs, targetSamples)
            val bgmPcm = resolveBgmTrack(effectiveRequest, targetSamples, totalDurationMs)
            val finalAudioPcm = when {
                clipAmbientPcm != null -> ProceduralAudioSynth.mixVoiceBgmAndClipAudio(
                    voicePcm = if (aligned.hasAudio) aligned.pcmSamples else ShortArray(0),
                    bgmPcm = bgmPcm,
                    clipAmbientPcm = clipAmbientPcm,
                    boundaryMsList = boundariesMs,
                )
                aligned.hasAudio && bgmPcm.isNotEmpty() -> ProceduralAudioSynth.mixVoiceAndBgm(
                    voicePcm = aligned.pcmSamples,
                    bgmPcm = bgmPcm,
                    boundaryMsList = boundariesMs,
                )
                bgmPcm.isNotEmpty() -> ProceduralAudioSynth.mixVoiceAndBgm(
                    voicePcm = ShortArray(0),
                    bgmPcm = bgmPcm,
                    boundaryMsList = boundariesMs,
                )
                aligned.hasAudio -> aligned.pcmSamples
                else -> ShortArray(0)
            }

            // 4. Pre-encode AAC packets so muxer never stalls waiting for dual track formats.
            emit(VideoRenderStage.AUDIO, 0.42f, 0, "正在混音并编码音轨…", force = true)
            val aacTrack = if (finalAudioPcm.isNotEmpty()) {
                runCatching { encodeAacPackets(finalAudioPcm, WavPcmParser.TARGET_SAMPLE_RATE, isCancelled) }.getOrNull()
            } else {
                null
            }
            if (isCancelled() || emergencyStopBus.isKilled()) {
                return VideoRenderOutcome.Failure(VideoJobStatus.CANCELLED_ESTOP, VideoStoryboardPolicy.ERR_ESTOP, "已急停，取消渲染。")
            }

            // 5. Render video frames (try hardware InputSurface direct-draw first, else graceful YUV420 fallback).
            emit(VideoRenderStage.RENDERING, 0.48f, 1, "正在初始化画布与编码器…", force = true)
            val width = effectiveRequest.aspectRatio.widthPx
            val height = effectiveRequest.aspectRatio.heightPx
            val fps = effectiveRequest.fps
            val totalFrames = ((totalDurationMs * fps.toLong()) / 1_000L).toInt().coerceAtLeast(1)

            val slideStartFrames = IntArray(aligned.slideDurationsMs.size)
            val slideFrameCounts = IntArray(aligned.slideDurationsMs.size)
            var cursor = 0
            for (i in aligned.slideDurationsMs.indices) {
                slideStartFrames[i] = cursor
                val count = if (i == aligned.slideDurationsMs.lastIndex) {
                    (totalFrames - cursor).coerceAtLeast(1)
                } else {
                    ((aligned.slideDurationsMs[i] * fps.toLong()) / 1_000L).toInt().coerceAtLeast(0)
                }
                slideFrameCounts[i] = count
                cursor += count
            }
            val transitionFrames = ((MotionSceneLimits.TRANSITION_WINDOW_MS * fps.toLong()) / 1_000L).toInt().coerceAtLeast(4)

            if (tempFile.exists()) tempFile.delete()
            val needsHtmlProvider = effectiveRequest.slides.any {
                it.layout == VideoSlideLayout.HTML_CANVAS && !it.htmlContent.isNullOrBlank()
            }
            val htmlFrameProvider = if (needsHtmlProvider) {
                runCatching {
                    OffscreenWebViewFrameRenderer(
                        context = context.applicationContext ?: context,
                        widthPx = width,
                        heightPx = height,
                        emergencyStopBus = emergencyStopBus,
                    )
                }.getOrNull()
            } else {
                null
            }
            val frameRms = if (finalAudioPcm.isNotEmpty()) {
                WavPcmParser.computeFrameRmsEnvelope(finalAudioPcm, totalFrames)
            } else {
                FloatArray(0)
            }
            val clipSources = HashMap<Int, VideoClipFrameSource>()
            val slideCinemaSpecs = HashMap<Int, SlideCinemaSpec>()
            effectiveRequest.slides.forEachIndexed { idx, slide ->
                val meta = resolvedAssetMetas[idx]
                val focal = FocalPoint(
                    x = meta?.focalX ?: 0.5f,
                    y = meta?.focalY ?: 0.42f,
                    hasFace = false,
                )
                slide.videoClipPath?.takeIf { it.isNotBlank() }?.let { clipPath ->
                    val f = File(clipPath)
                    if (f.isFile && f.length() > 0L) {
                        val endMs = if (slide.trimEndMs > slide.trimStartMs) slide.trimEndMs else slide.trimStartMs + slide.durationMs
                        clipSources[idx] = VideoClipFrameSource(
                            file = f,
                            trimStartMs = slide.trimStartMs,
                            trimEndMs = endMs,
                            targetWidth = width,
                            targetHeight = height,
                            focal = focal,
                        )
                    }
                }
                slideCinemaSpecs[idx] = SlideCinemaSpec(
                    lightRig = slide.lightRig?.let(CinematicLightRig::parse),
                    look = slide.lookPreset?.let(CinematicLookPreset::parse),
                    shotPreset = slide.camera.shotPreset?.let(CameraShotPreset::parse),
                    overlayFx = VideoOverlayFx.parse(slide.overlayFx ?: effectiveRequest.overlayFx),
                    titleFx = VideoTitleFx.parse(slide.titleFx),
                    focalX = focal.x,
                    focalY = focal.y,
                    letterbox = slide.letterbox,
                )
            }
            val audioRmsProvider: (Int, Float) -> Float = { slideIdx, slideP ->
                if (frameRms.isEmpty()) 0f
                else {
                    val fIdx = (slideStartFrames.getOrElse(slideIdx) { 0 } +
                        (slideFrameCounts.getOrElse(slideIdx) { 1 } * slideP.coerceIn(0f, 1f)).toInt())
                        .coerceIn(0, frameRms.lastIndex)
                    frameRms[fIdx]
                }
            }
            val slideRenderer = VideoSlideCanvasRenderer(
                widthPx = width,
                heightPx = height,
                theme = effectiveRequest.theme,
                slides = effectiveRequest.slides,
                htmlFrameProvider = htmlFrameProvider,
                filmStyleBible = filmStyleBible,
                slideCinemaSpecs = slideCinemaSpecs,
                audioRmsProvider = audioRmsProvider,
                videoClipFrameProvider = { idx, p -> clipSources[idx]?.frameAt(p) },
            )
            val posterFile = File(outputDir, "${request.videoId}_poster.png")
            var hasAudioInOutput = false
            try {
                slideRenderer.saveThumbnailPng(thumbFile)
                runCatching { slideRenderer.savePosterCoverPng(posterFile) }
                val eglResult = if (preferEglHardwareSurface) {
                    runCatching {
                        encodeWithEglInputSurface(
                            tempFile = tempFile,
                            width = width,
                            height = height,
                            fps = fps,
                            totalFrames = totalFrames,
                            slideStartFrames = slideStartFrames,
                            slideFrameCounts = slideFrameCounts,
                            transitionFrames = transitionFrames,
                            slides = effectiveRequest.slides,
                            slideRenderer = slideRenderer,
                            aacTrack = aacTrack,
                            isCancelled = isCancelled,
                            onFrameProgress = { frameIdx, slideIdx ->
                                val f = 0.48f + 0.44f * (frameIdx.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                                emit(VideoRenderStage.RENDERING, f, slideIdx + 1, "正在逐帧渲染编码 (${frameIdx + 1}/$totalFrames)")
                            },
                        )
                    }.getOrNull()
                } else {
                    null
                }
                val surfaceResult = eglResult ?: if (preferHardwareSurface) {
                    runCatching {
                        encodeWithInputSurface(
                            tempFile = tempFile,
                            width = width,
                            height = height,
                            fps = fps,
                            totalFrames = totalFrames,
                            slideStartFrames = slideStartFrames,
                            slideFrameCounts = slideFrameCounts,
                            transitionFrames = transitionFrames,
                            slides = effectiveRequest.slides,
                            slideRenderer = slideRenderer,
                            aacTrack = aacTrack,
                            isCancelled = isCancelled,
                            onFrameProgress = { frameIdx, slideIdx ->
                                val f = 0.48f + 0.44f * (frameIdx.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                                emit(VideoRenderStage.RENDERING, f, slideIdx + 1, "正在逐帧渲染编码 (${frameIdx + 1}/$totalFrames)")
                            },
                        )
                    }.getOrNull()
                } else {
                    null
                }
                hasAudioInOutput = if (surfaceResult != null) {
                    surfaceResult
                } else {
                    if (tempFile.exists()) tempFile.delete()
                    encodeWithSoftwareYuv(
                        tempFile = tempFile,
                        width = width,
                        height = height,
                        fps = fps,
                        totalFrames = totalFrames,
                        slideStartFrames = slideStartFrames,
                        slideFrameCounts = slideFrameCounts,
                        transitionFrames = transitionFrames,
                        slides = effectiveRequest.slides,
                        slideRenderer = slideRenderer,
                        aacTrack = aacTrack,
                        isCancelled = isCancelled,
                        onFrameProgress = { frameIdx, slideIdx ->
                            val f = 0.48f + 0.44f * (frameIdx.toFloat() / totalFrames.toFloat()).coerceIn(0f, 1f)
                            emit(VideoRenderStage.RENDERING, f, slideIdx + 1, "正在逐帧渲染编码 (${frameIdx + 1}/$totalFrames)")
                        },
                    )
                }
            } finally {
                clipSources.values.forEach { runCatching { it.close() } }
                slideRenderer.close()
                htmlFrameProvider?.close()
            }

            if (isCancelled() || emergencyStopBus.isKilled()) {
                tempFile.delete()
                return VideoRenderOutcome.Failure(VideoJobStatus.CANCELLED_ESTOP, VideoStoryboardPolicy.ERR_ESTOP, "已急停，已清理临时文件。")
            }
            emit(VideoRenderStage.MUXING, 0.95f, totalSlides, "正在封装 MP4 并校验完整性…", force = true)
            val length = tempFile.length()
            if (length <= 0L || length > VideoStoryboardPolicy.MAX_OUTPUT_BYTES || !hasMp4FtypHeader(tempFile)) {
                tempFile.delete()
                return VideoRenderOutcome.Failure(VideoJobStatus.FAILED, "INVALID_MP4_OUTPUT", "生成的 MP4 文件校验未通过。")
            }
            if (finalFile.exists()) finalFile.delete()
            if (!tempFile.renameTo(finalFile)) {
                tempFile.copyTo(finalFile, overwrite = true)
                tempFile.delete()
            }

            val sha256 = computeSha256Hex(finalFile)
            val now = System.currentTimeMillis()
            return VideoRenderOutcome.Success(
                VideoRenderArtifact(
                    videoId = effectiveRequest.videoId,
                    sessionId = sessionId,
                    title = effectiveRequest.title,
                    status = VideoJobStatus.READY,
                    engineMode = VideoEngineMode.LOCAL_NATIVE,
                    aspectRatio = effectiveRequest.aspectRatio,
                    theme = effectiveRequest.theme,
                    widthPx = width,
                    heightPx = height,
                    fps = fps,
                    durationMs = totalDurationMs,
                    hasAudio = hasAudioInOutput,
                    fileSizeBytes = finalFile.length(),
                    mp4Path = finalFile.path,
                    thumbnailPath = thumbFile.takeIf { it.isFile }?.path,
                    sha256 = sha256,
                    createdAtMs = startedAtMs,
                    updatedAtMs = now,
                ),
            )
        } catch (err: Exception) {
            runCatching { tempFile.delete() }
            return VideoRenderOutcome.Failure(
                VideoJobStatus.FAILED,
                "RENDER_EXCEPTION",
                "端侧视频渲染失败：${err.message?.take(120) ?: err.javaClass.simpleName}",
            )
        }
    }

    private fun buildClipAmbientTrack(
        slides: List<VideoSlideSpec>,
        slideDurationsMs: List<Long>,
        targetSamples: Int,
    ): ShortArray? {
        if (slides.none { !it.videoClipPath.isNullOrBlank() }) return null
        val out = ShortArray(targetSamples)
        var hasAny = false
        var sampleCursor = 0
        slides.forEachIndexed { idx, slide ->
            val durMs = slideDurationsMs.getOrElse(idx) { slide.durationMs }.coerceAtLeast(0L)
            val segLen = ((durMs * WavPcmParser.TARGET_SAMPLE_RATE.toLong()) / 1_000L).toInt().coerceAtLeast(0)
            val clipPath = slide.videoClipPath
            if (!clipPath.isNullOrBlank()) {
                val f = File(clipPath)
                if (f.isFile && f.length() > 0L) {
                    val endMs = if (slide.trimEndMs > slide.trimStartMs) slide.trimEndMs else slide.trimStartMs + durMs
                    val clipPcm = runCatching { VideoClipFrameSource.extractClipAudioPcm(f, slide.trimStartMs, endMs) }.getOrNull()
                    if (clipPcm != null && clipPcm.isNotEmpty()) {
                        val copyLen = minOf(clipPcm.size, segLen, (targetSamples - sampleCursor).coerceAtLeast(0))
                        if (copyLen > 0) {
                            System.arraycopy(clipPcm, 0, out, sampleCursor, copyLen)
                            hasAny = true
                        }
                    }
                }
            }
            sampleCursor = (sampleCursor + segLen).coerceAtMost(targetSamples)
        }
        return if (hasAny) out else null
    }

    private fun encodeWithEglInputSurface(
        tempFile: File,
        width: Int,
        height: Int,
        fps: Int,
        totalFrames: Int,
        slideStartFrames: IntArray,
        slideFrameCounts: IntArray,
        transitionFrames: Int,
        slides: List<VideoSlideSpec>,
        slideRenderer: VideoSlideCanvasRenderer,
        aacTrack: EncodedAacTrack?,
        isCancelled: () -> Boolean,
        onFrameProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (width * height >= 1280 * 720) 2_800_000 else 1_800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(tempFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var inputSurface: Surface? = null
        var pusher: EglBitmapSurfacePusher? = null
        var frameBmp: android.graphics.Bitmap? = null
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var hasAudioInOutput = false
        val bufferInfo = MediaCodec.BufferInfo()
        try {
            videoCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = videoCodec.createInputSurface()
            pusher = EglBitmapSurfacePusher(inputSurface, width, height)
            val bmp = android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888)
            frameBmp = bmp
            val bmpCanvas = android.graphics.Canvas(bmp)
            videoCodec.start()

            var currentSlideIdx = 0
            for (frameIdx in 0 until totalFrames) {
                if (isCancelled() || emergencyStopBus.isKilled()) break
                while (currentSlideIdx < slideStartFrames.lastIndex &&
                    frameIdx >= slideStartFrames[currentSlideIdx] + slideFrameCounts[currentSlideIdx]
                ) {
                    currentSlideIdx++
                }
                val slideFrames = slideFrameCounts[currentSlideIdx].coerceAtLeast(1)
                val localFrame = (frameIdx - slideStartFrames[currentSlideIdx]).coerceAtLeast(0)
                onFrameProgress(frameIdx, currentSlideIdx)
                val slideProgress = (localFrame.toFloat() / slideFrames.toFloat()).coerceIn(0f, 1f)
                val globalProgress = (frameIdx.toFloat() / (totalFrames - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                val prevIdx = if (currentSlideIdx > 0 && localFrame < transitionFrames) currentSlideIdx - 1 else null
                val transP = if (prevIdx != null) (localFrame.toFloat() / transitionFrames.toFloat()).coerceIn(0f, 1f) else 1f
                val transKind = slides[currentSlideIdx].transition

                slideRenderer.drawCompositeFrame(
                    target = bmpCanvas,
                    slideIndex = currentSlideIdx,
                    slideProgress = slideProgress,
                    globalProgress = globalProgress,
                    prevSlideIndex = prevIdx,
                    transitionProgress = transP,
                    transitionKind = transKind,
                )
                val ptsUs = (frameIdx.toLong() * 1_000_000L) / fps.toLong()
                check(pusher.drawBitmapAndSwap(bmp, ptsUs)) { "EGL frame swap failed" }
                onFrameProgress(frameIdx, currentSlideIdx)
                drainVideoEncoder(
                    videoCodec,
                    bufferInfo,
                    muxer,
                    endOfStream = false,
                    onFormatChanged = { fmt ->
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(fmt)
                            if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                                audioTrackIndex = muxer.addTrack(aacTrack.format)
                                hasAudioInOutput = true
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    },
                    videoTrackIndexProvider = { videoTrackIndex },
                )
            }
            videoCodec.signalEndOfInputStream()
            drainVideoEncoder(
                videoCodec,
                bufferInfo,
                muxer,
                endOfStream = true,
                onFormatChanged = { fmt ->
                    if (!muxerStarted) {
                        videoTrackIndex = muxer.addTrack(fmt)
                        if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                            audioTrackIndex = muxer.addTrack(aacTrack.format)
                            hasAudioInOutput = true
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                },
                videoTrackIndexProvider = { videoTrackIndex },
            )
            writeAacTrackIfReady(muxerStarted, hasAudioInOutput, audioTrackIndex, aacTrack, muxer, isCancelled)
            check(muxerStarted && tempFile.length() > 128L) { "EGL surface produced empty MP4" }
            return hasAudioInOutput
        } finally {
            runCatching { frameBmp?.takeIf { !it.isRecycled }?.recycle() }
            runCatching { pusher?.close() }
            runCatching { inputSurface?.release() }
            runCatching { videoCodec.stop() }
            runCatching { videoCodec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun resolveBgmTrack(
        request: VideoStoryboardRequest,
        targetSamples: Int,
        totalDurationMs: Long,
    ): ShortArray {
        val importedPath = request.bgmAssetPath
        if (!importedPath.isNullOrBlank()) {
            val imported = runCatching {
                val f = File(importedPath)
                if (f.isFile && f.length() in 44L..(16L * 1024L * 1024L)) {
                    WavPcmParser.parseToMonoPcm16(f.readBytes())
                } else null
            }.getOrNull()
            if (imported != null && imported.isNotEmpty()) {
                return ProceduralAudioSynth.fitBgmToLength(imported, targetSamples)
            }
        }
        return ProceduralAudioSynth.synthesizeBgm(request.bgmMood, totalDurationMs)
    }

    private fun encodeWithInputSurface(
        tempFile: File,
        width: Int,
        height: Int,
        fps: Int,
        totalFrames: Int,
        slideStartFrames: IntArray,
        slideFrameCounts: IntArray,
        transitionFrames: Int,
        slides: List<VideoSlideSpec>,
        slideRenderer: VideoSlideCanvasRenderer,
        aacTrack: EncodedAacTrack?,
        isCancelled: () -> Boolean,
        onFrameProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, if (width * height >= 1280 * 720) 2_800_000 else 1_800_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val videoCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(tempFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var inputSurface: Surface? = null
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var hasAudioInOutput = false
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            videoCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = videoCodec.createInputSurface()
            videoCodec.start()

            var currentSlideIdx = 0
            for (frameIdx in 0 until totalFrames) {
                if (isCancelled() || emergencyStopBus.isKilled()) break
                while (currentSlideIdx < slideStartFrames.lastIndex &&
                    frameIdx >= slideStartFrames[currentSlideIdx] + slideFrameCounts[currentSlideIdx]
                ) {
                    currentSlideIdx++
                }
                val slideFrames = slideFrameCounts[currentSlideIdx].coerceAtLeast(1)
                val localFrame = (frameIdx - slideStartFrames[currentSlideIdx]).coerceAtLeast(0)
                onFrameProgress(frameIdx, currentSlideIdx)
                val slideProgress = (localFrame.toFloat() / slideFrames.toFloat()).coerceIn(0f, 1f)
                val globalProgress = (frameIdx.toFloat() / (totalFrames - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                val prevIdx = if (currentSlideIdx > 0 && localFrame < transitionFrames) currentSlideIdx - 1 else null
                val transP = if (prevIdx != null) (localFrame.toFloat() / transitionFrames.toFloat()).coerceIn(0f, 1f) else 1f
                val transKind = slides[currentSlideIdx].transition

                val canvas = inputSurface.lockCanvas(null)
                try {
                    slideRenderer.drawCompositeFrame(
                        target = canvas,
                        slideIndex = currentSlideIdx,
                        slideProgress = slideProgress,
                        globalProgress = globalProgress,
                        prevSlideIndex = prevIdx,
                        transitionProgress = transP,
                        transitionKind = transKind,
                    )
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas)
                }
                onFrameProgress(frameIdx, currentSlideIdx)

                drainVideoEncoder(
                    videoCodec,
                    bufferInfo,
                    muxer,
                    endOfStream = false,
                    onFormatChanged = { fmt ->
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(fmt)
                            if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                                audioTrackIndex = muxer.addTrack(aacTrack.format)
                                hasAudioInOutput = true
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    },
                    videoTrackIndexProvider = { videoTrackIndex },
                )
            }

            videoCodec.signalEndOfInputStream()
            drainVideoEncoder(
                videoCodec,
                bufferInfo,
                muxer,
                endOfStream = true,
                onFormatChanged = { fmt ->
                    if (!muxerStarted) {
                        videoTrackIndex = muxer.addTrack(fmt)
                        if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                            audioTrackIndex = muxer.addTrack(aacTrack.format)
                            hasAudioInOutput = true
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                },
                videoTrackIndexProvider = { videoTrackIndex },
            )
            writeAacTrackIfReady(muxerStarted, hasAudioInOutput, audioTrackIndex, aacTrack, muxer, isCancelled)
            check(muxerStarted && tempFile.length() > 128L) { "InputSurface produced empty MP4" }
            return hasAudioInOutput
        } finally {
            runCatching { inputSurface?.release() }
            runCatching { videoCodec.stop() }
            runCatching { videoCodec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun encodeWithSoftwareYuv(
        tempFile: File,
        width: Int,
        height: Int,
        fps: Int,
        totalFrames: Int,
        slideStartFrames: IntArray,
        slideFrameCounts: IntArray,
        transitionFrames: Int,
        slides: List<VideoSlideSpec>,
        slideRenderer: VideoSlideCanvasRenderer,
        aacTrack: EncodedAacTrack?,
        isCancelled: () -> Boolean,
        onFrameProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Boolean {
        val yPlane = ByteArray(width * height)
        val uPlane = ByteArray((width / 2) * (height / 2))
        val vPlane = ByteArray((width / 2) * (height / 2))
        val videoCodec = createAvcEncoder(width, height, fps)
        val muxer = MediaMuxer(tempFile.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1
        var hasAudioInOutput = false
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            videoCodec.start()
            var currentSlideIdx = 0
            for (frameIdx in 0 until totalFrames) {
                if (isCancelled() || emergencyStopBus.isKilled()) break
                while (currentSlideIdx < slideStartFrames.lastIndex &&
                    frameIdx >= slideStartFrames[currentSlideIdx] + slideFrameCounts[currentSlideIdx]
                ) {
                    currentSlideIdx++
                }
                val slideFrames = slideFrameCounts[currentSlideIdx].coerceAtLeast(1)
                val localFrame = (frameIdx - slideStartFrames[currentSlideIdx]).coerceAtLeast(0)
                onFrameProgress(frameIdx, currentSlideIdx)
                val slideProgress = (localFrame.toFloat() / slideFrames.toFloat()).coerceIn(0f, 1f)
                val globalProgress = (frameIdx.toFloat() / (totalFrames - 1).coerceAtLeast(1).toFloat()).coerceIn(0f, 1f)
                val prevIdx = if (currentSlideIdx > 0 && localFrame < transitionFrames) currentSlideIdx - 1 else null
                val transP = if (prevIdx != null) (localFrame.toFloat() / transitionFrames.toFloat()).coerceIn(0f, 1f) else 1f
                val transKind = slides[currentSlideIdx].transition

                val argb = slideRenderer.renderFrame(
                    slideIndex = currentSlideIdx,
                    slideProgress = slideProgress,
                    globalProgress = globalProgress,
                    prevSlideIndex = prevIdx,
                    transitionProgress = transP,
                    transitionKind = transKind,
                )
                Yuv420Converter.argbToYuv420(argb, width, height, yPlane, uPlane, vPlane)

                val inputIndex = videoCodec.dequeueInputBuffer(TIMEOUT_US)
                if (inputIndex >= 0) {
                    val ptsUs = (frameIdx.toLong() * 1_000_000L) / fps.toLong()
                    val size = fillVideoInputBuffer(videoCodec, inputIndex, width, height, yPlane, uPlane, vPlane)
                    videoCodec.queueInputBuffer(inputIndex, 0, size, ptsUs, 0)
                }
                drainVideoEncoder(
                    videoCodec,
                    bufferInfo,
                    muxer,
                    endOfStream = false,
                    onFormatChanged = { format ->
                        if (!muxerStarted) {
                            videoTrackIndex = muxer.addTrack(format)
                            if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                                audioTrackIndex = muxer.addTrack(aacTrack.format)
                                hasAudioInOutput = true
                            }
                            muxer.start()
                            muxerStarted = true
                        }
                    },
                    videoTrackIndexProvider = { videoTrackIndex },
                )
            }

            val eosIndex = videoCodec.dequeueInputBuffer(TIMEOUT_US)
            if (eosIndex >= 0) {
                val eosPtsUs = (totalFrames.toLong() * 1_000_000L) / fps.toLong()
                videoCodec.queueInputBuffer(eosIndex, 0, 0, eosPtsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            }
            drainVideoEncoder(
                videoCodec,
                bufferInfo,
                muxer,
                endOfStream = true,
                onFormatChanged = { format ->
                    if (!muxerStarted) {
                        videoTrackIndex = muxer.addTrack(format)
                        if (aacTrack != null && aacTrack.packets.isNotEmpty()) {
                            audioTrackIndex = muxer.addTrack(aacTrack.format)
                            hasAudioInOutput = true
                        }
                        muxer.start()
                        muxerStarted = true
                    }
                },
                videoTrackIndexProvider = { videoTrackIndex },
            )
            writeAacTrackIfReady(muxerStarted, hasAudioInOutput, audioTrackIndex, aacTrack, muxer, isCancelled)
            return hasAudioInOutput
        } finally {
            runCatching { videoCodec.stop() }
            runCatching { videoCodec.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
    }

    private fun writeAacTrackIfReady(
        muxerStarted: Boolean,
        hasAudioInOutput: Boolean,
        audioTrackIndex: Int,
        aacTrack: EncodedAacTrack?,
        muxer: MediaMuxer,
        isCancelled: () -> Boolean,
    ) {
        if (muxerStarted && hasAudioInOutput && audioTrackIndex >= 0 && aacTrack != null) {
            val packetInfo = MediaCodec.BufferInfo()
            for (packet in aacTrack.packets) {
                if (isCancelled() || emergencyStopBus.isKilled()) break
                packetInfo.set(0, packet.bytes.size, packet.presentationTimeUs, packet.flags)
                muxer.writeSampleData(audioTrackIndex, ByteBuffer.wrap(packet.bytes), packetInfo)
            }
        }
    }

    private fun createAvcEncoder(width: Int, height: Int, fps: Int): MediaCodec {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, if (width * height >= 1280 * 720) 2_600_000 else 1_700_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        return MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
    }

    private fun fillVideoInputBuffer(
        codec: MediaCodec,
        inputIndex: Int,
        width: Int,
        height: Int,
        yPlane: ByteArray,
        uPlane: ByteArray,
        vPlane: ByteArray,
    ): Int {
        val image: Image? = runCatching { codec.getInputImage(inputIndex) }.getOrNull()
        if (image != null && image.planes.size >= 3) {
            copyPlane(yPlane, width, height, image.planes[0])
            copyPlane(uPlane, width / 2, height / 2, image.planes[1])
            copyPlane(vPlane, width / 2, height / 2, image.planes[2])
            return width * height * 3 / 2
        }
        val buf = codec.getInputBuffer(inputIndex) ?: return 0
        buf.clear()
        buf.put(yPlane, 0, minOf(yPlane.size, buf.remaining()))
        val chromaLen = minOf(uPlane.size, vPlane.size, buf.remaining() / 2)
        for (i in 0 until chromaLen) {
            buf.put(uPlane[i])
            buf.put(vPlane[i])
        }
        return width * height + chromaLen * 2
    }

    private fun copyPlane(src: ByteArray, width: Int, height: Int, plane: Image.Plane) {
        val dst = plane.buffer
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride == 1 && rowStride == width) {
            dst.position(0)
            dst.put(src, 0, minOf(src.size, dst.remaining()))
            return
        }
        var srcOffset = 0
        for (row in 0 until height) {
            val rowStart = row * rowStride
            for (col in 0 until width) {
                val dstPos = rowStart + col * pixelStride
                if (dstPos < dst.limit()) dst.put(dstPos, src[srcOffset])
                srcOffset++
            }
        }
    }

    private fun drainVideoEncoder(
        codec: MediaCodec,
        info: MediaCodec.BufferInfo,
        muxer: MediaMuxer,
        endOfStream: Boolean,
        onFormatChanged: (MediaFormat) -> Unit,
        videoTrackIndexProvider: () -> Int,
    ): Boolean {
        var idleRetries = 0
        while (true) {
            val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
            when {
                outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return true
                    idleRetries++
                    if (idleRetries > 120) return true
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    onFormatChanged(codec.outputFormat)
                }
                outIndex >= 0 -> {
                    idleRetries = 0
                    val encoded = codec.getOutputBuffer(outIndex) ?: return false
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0
                    val trackIdx = videoTrackIndexProvider()
                    if (info.size > 0 && trackIdx >= 0) {
                        encoded.position(info.offset)
                        encoded.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIdx, encoded, info)
                    }
                    codec.releaseOutputBuffer(outIndex, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return true
                }
            }
        }
    }

    private data class EncodedPacket(val bytes: ByteArray, val presentationTimeUs: Long, val flags: Int)
    private data class EncodedAacTrack(val format: MediaFormat, val packets: List<EncodedPacket>)

    private fun encodeAacPackets(
        pcm: ShortArray,
        sampleRateHz: Int,
        isCancelled: () -> Boolean,
    ): EncodedAacTrack? {
        if (pcm.isEmpty()) return null
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRateHz, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val packets = ArrayList<EncodedPacket>()
        var outputFormat: MediaFormat? = null
        val info = MediaCodec.BufferInfo()
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()

            val pcmBytes = ByteArray(pcm.size * 2)
            ByteBuffer.wrap(pcmBytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
            var offset = 0
            var samplesQueued = 0L
            var inputDone = false
            var outputDone = false
            var retries = 0

            while (!outputDone && !isCancelled() && !emergencyStopBus.isKilled()) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        buf.clear()
                        if (offset >= pcmBytes.size) {
                            val ptsUs = (samplesQueued * 1_000_000L) / sampleRateHz.toLong()
                            codec.queueInputBuffer(inIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val chunk = minOf(buf.remaining(), pcmBytes.size - offset) and 1.inv()
                            buf.put(pcmBytes, offset, chunk)
                            val ptsUs = (samplesQueued * 1_000_000L) / sampleRateHz.toLong()
                            codec.queueInputBuffer(inIdx, 0, chunk, ptsUs, 0)
                            offset += chunk
                            samplesQueued += chunk / 2
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codec.outputFormat
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        retries++
                        if (inputDone && retries > 80) break
                    }
                    outIdx >= 0 -> {
                        retries = 0
                        val encoded = codec.getOutputBuffer(outIdx)
                        if (encoded != null && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0) {
                            encoded.position(info.offset)
                            encoded.limit(info.offset + info.size)
                            val copy = ByteArray(info.size)
                            encoded.get(copy)
                            packets += EncodedPacket(copy, info.presentationTimeUs, info.flags)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outputDone = true
                    }
                }
            }
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
        }
        val finalFormat = outputFormat ?: return null
        return if (packets.isEmpty()) null else EncodedAacTrack(finalFormat, packets)
    }

    private fun hasMp4FtypHeader(file: File): Boolean = runCatching {
        if (file.length() < 12L) return false
        val header = ByteArray(12)
        file.inputStream().use { input ->
            if (input.read(header) < 12) return false
        }
        header[4] == 'f'.code.toByte() &&
            header[5] == 't'.code.toByte() &&
            header[6] == 'y'.code.toByte() &&
            header[7] == 'p'.code.toByte()
    }.getOrDefault(false)

    private fun computeSha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
    }
}
