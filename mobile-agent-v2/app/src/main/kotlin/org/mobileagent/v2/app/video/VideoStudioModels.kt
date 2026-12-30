package org.mobileagent.v2.app.video

import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.util.Locale

enum class VideoAspectRatio(
    val widthPx: Int,
    val heightPx: Int,
    val labelZh: String,
) {
    PORTRAIT_9_16(720, 1280, "竖屏 9:16"),
    LANDSCAPE_16_9(1280, 720, "横屏 16:9"),
    SQUARE_1_1(720, 720, "方形 1:1");

    companion object {
        fun parse(raw: String?): VideoAspectRatio? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "PORTRAIT_9_16", "9:16", "PORTRAIT", "VERTICAL" -> PORTRAIT_9_16
            "LANDSCAPE_16_9", "16:9", "LANDSCAPE", "HORIZONTAL" -> LANDSCAPE_16_9
            "SQUARE_1_1", "1:1", "SQUARE" -> SQUARE_1_1
            else -> null
        }
    }
}

enum class VideoVisualTheme(val labelZh: String) {
    WARM_DARK("暖炭黑"),
    WARM_PAPER("暖纸米"),
    AMBER_STUDIO("暖琥珀");

    companion object {
        fun parse(raw: String?): VideoVisualTheme? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "WARM_DARK", "DARK" -> WARM_DARK
            "WARM_PAPER", "LIGHT", "PAPER" -> WARM_PAPER
            "AMBER_STUDIO", "AMBER" -> AMBER_STUDIO
            else -> null
        }
    }
}

enum class VideoSlideLayout {
    TITLE,
    BULLETS,
    QUOTE,
    IMAGE_CAPTION,
    KPI_HERO,
    BAR_CHART,
    COMPARE_SPLIT,
    TIMELINE_STEPS,
    VECTOR_CANVAS,
    HTML_CANVAS,
    VIDEO_CLIP;

    companion object {
        fun parse(raw: String?): VideoSlideLayout? = when (raw?.trim()?.uppercase(Locale.ROOT)) {
            "TITLE", "COVER" -> TITLE
            "BULLETS", "LIST" -> BULLETS
            "QUOTE", "HIGHLIGHT" -> QUOTE
            "IMAGE_CAPTION", "IMAGE" -> IMAGE_CAPTION
            "KPI_HERO", "KPI", "HERO", "METRIC" -> KPI_HERO
            "BAR_CHART", "CHART", "BARS" -> BAR_CHART
            "COMPARE_SPLIT", "COMPARE", "SPLIT" -> COMPARE_SPLIT
            "TIMELINE_STEPS", "TIMELINE", "STEPS" -> TIMELINE_STEPS
            "VECTOR_CANVAS", "VECTOR", "CANVAS", "MOTION" -> VECTOR_CANVAS
            "HTML_CANVAS", "HTML", "WEBVIEW", "WEB_CANVAS" -> HTML_CANVAS
            "VIDEO_CLIP", "CLIP", "VIDEO", "B_ROLL", "BROLL" -> VIDEO_CLIP
            else -> null
        }
    }
}

enum class VideoEngineMode(val wireName: String, val labelZh: String) {
    LOCAL_NATIVE("local_native", "端侧原生渲染"),
    CLOUD_BYOK("cloud_byok", "云端 AI 视频");

    companion object {
        fun parse(raw: String?): VideoEngineMode? = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "local_native", "local", "native", null, "" -> LOCAL_NATIVE
            "cloud_byok", "cloud", "byok" -> CLOUD_BYOK
            else -> null
        }
    }
}

enum class VideoJobStatus(val labelZh: String) {
    QUEUED("排队中"),
    RENDERING("渲染中"),
    READY("已完成"),
    FAILED("失败"),
    CANCELLED_ESTOP("已急停中止"),
    CLOUD_PROPOSED("待云端配置");

    val isTerminal: Boolean
        get() = this == READY || this == FAILED || this == CANCELLED_ESTOP || this == CLOUD_PROPOSED
}

enum class VideoRenderStage(val stepIndex: Int, val labelZh: String) {
    ASSETS(0, "素材"),
    AUDIO(1, "配音"),
    RENDERING(2, "渲染"),
    MUXING(3, "封装"),
}

data class VideoRenderProgress(
    val videoId: String,
    val title: String,
    val aspectRatio: VideoAspectRatio,
    val stage: VideoRenderStage,
    val progress: Float,
    val currentSlide: Int,
    val totalSlides: Int,
    val detail: String,
    val startedAtMs: Long,
    val updatedAtMs: Long = System.currentTimeMillis(),
) {
    val percent: Int
        get() = (progress.coerceIn(0f, 1f) * 100f).toInt()
}

/** Eye-care warm ARGB palettes used by the video frame renderer (never pure black/white). */
data class VideoThemeColors(
    val canvas: Int,
    val surface: Int,
    val surfaceAlt: Int,
    val border: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val accent: Int,
    val subtitleBg: Int,
    val subtitleText: Int,
)

object VideoThemePalette {
    val WARM_DARK = VideoThemeColors(
        canvas = 0xFF141413.toInt(),
        surface = 0xFF1E1E1C.toInt(),
        surfaceAlt = 0xFF292927.toInt(),
        border = 0xFF3E3E3A.toInt(),
        textPrimary = 0xFFF2F2EF.toInt(),
        textSecondary = 0xFFB8B8B2.toInt(),
        accent = 0xFFD88A72.toInt(),
        subtitleBg = 0xCC1E1E1C.toInt(),
        subtitleText = 0xFFF2F2EF.toInt(),
    )

    val WARM_PAPER = VideoThemeColors(
        canvas = 0xFFFAF6F0.toInt(),
        surface = 0xFFF1EAE0.toInt(),
        surfaceAlt = 0xFFE7DDD0.toInt(),
        border = 0xFFD3C7B8.toInt(),
        textPrimary = 0xFF1F1A17.toInt(),
        textSecondary = 0xFF5C5148.toInt(),
        accent = 0xFFA8553E.toInt(),
        subtitleBg = 0xE6F1EAE0.toInt(),
        subtitleText = 0xFF1F1A17.toInt(),
    )

    val AMBER_STUDIO = VideoThemeColors(
        canvas = 0xFF1A1614.toInt(),
        surface = 0xFF26201C.toInt(),
        surfaceAlt = 0xFF332B25.toInt(),
        border = 0xFF4F4238.toInt(),
        textPrimary = 0xFFF4EDE4.toInt(),
        textSecondary = 0xFFC7B8A8.toInt(),
        accent = 0xFFE2B085.toInt(),
        subtitleBg = 0xD926201C.toInt(),
        subtitleText = 0xFFF4EDE4.toInt(),
    )

    fun colorsFor(theme: VideoVisualTheme): VideoThemeColors = when (theme) {
        VideoVisualTheme.WARM_DARK -> WARM_DARK
        VideoVisualTheme.WARM_PAPER -> WARM_PAPER
        VideoVisualTheme.AMBER_STUDIO -> AMBER_STUDIO
    }
}

data class VideoSlideSpec(
    val layout: VideoSlideLayout = VideoSlideLayout.TITLE,
    val title: String,
    val body: String = "",
    val bullets: List<String> = emptyList(),
    val narration: String = "",
    val imagePath: String? = null,
    val durationMs: Long = VideoStoryboardPolicy.DEFAULT_SLIDE_DURATION_MS,
    val assetId: String? = null,
    val visualPrompt: String? = null,
    val transition: VideoTransitionKind = VideoTransitionKind.CROSSFADE,
    val camera: SceneCameraRig = SceneCameraRig(),
    val heroValue: String = "",
    val heroNumber: Double? = null,
    val heroUnit: String = "",
    val metrics: List<VideoMetricItem> = emptyList(),
    val compareLeft: VideoCompareSide? = null,
    val compareRight: VideoCompareSide? = null,
    val motionLayers: List<MotionLayer> = emptyList(),
    val htmlContent: String? = null,
    val videoPrompt: String? = null,
    val videoClipPath: String? = null,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = 0L,
    val lightRig: String? = null,
    val lookPreset: String? = null,
    val overlayFx: String? = null,
    val titleFx: String? = null,
    val letterbox: Boolean? = null,
    val htmlTemplateId: String? = null,
)

data class VideoStoryboardRequest(
    val videoId: String,
    val title: String,
    val aspectRatio: VideoAspectRatio = VideoAspectRatio.PORTRAIT_9_16,
    val theme: VideoVisualTheme = VideoVisualTheme.WARM_DARK,
    val fps: Int = VideoStoryboardPolicy.DEFAULT_FPS,
    val enableNarration: Boolean = true,
    val engineMode: VideoEngineMode = VideoEngineMode.LOCAL_NATIVE,
    val localOnly: Boolean = false,
    val slides: List<VideoSlideSpec>,
    val bgmMood: VideoBgmMood = VideoBgmMood.LOFI_RHODES,
    val bgmAssetPath: String? = null,
    val voiceStyle: VideoVoiceStyle = VideoVoiceStyle.WARM_NARRATOR,
    val lookPreset: String = CinematicLookPreset.ABEL_WARM_FILM.wireName,
    val lightRig: String = CinematicLightRig.STUDIO_RIM.wireName,
    val overlayFx: String = VideoOverlayFx.NONE.wireName,
    val letterboxEnabled: Boolean = false,
    val jCutEnabled: Boolean = true,
)

data class VideoRenderArtifact(
    val videoId: String,
    val sessionId: String?,
    val title: String,
    val status: VideoJobStatus,
    val engineMode: VideoEngineMode,
    val aspectRatio: VideoAspectRatio,
    val theme: VideoVisualTheme,
    val widthPx: Int,
    val heightPx: Int,
    val fps: Int,
    val durationMs: Long,
    val hasAudio: Boolean,
    val fileSizeBytes: Long,
    val mp4Path: String?,
    val thumbnailPath: String?,
    val sha256: String?,
    val errorCode: String? = null,
    val errorMessage: String? = null,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

sealed interface VideoValidationResult {
    data class Valid(val request: VideoStoryboardRequest) : VideoValidationResult
    data class Rejected(val errorCode: String, val message: String) : VideoValidationResult
}

object VideoStoryboardPolicy {
    const val MAX_SLIDES = 12
    const val MAX_TITLE_CHARS = 80
    const val MAX_BODY_CHARS = 320
    const val MAX_BULLETS = 5
    const val MAX_BULLET_CHARS = 90
    const val MAX_NARRATION_CHARS = 260
    const val DEFAULT_SLIDE_DURATION_MS = 3_000L
    const val MIN_SLIDE_DURATION_MS = 1_500L
    const val MAX_SLIDE_DURATION_MS = 12_000L
    const val MAX_TOTAL_DURATION_MS = 60_000L
    const val DEFAULT_FPS = 24
    val ALLOWED_FPS: Set<Int> = setOf(15, 24, 30)
    const val MAX_OUTPUT_BYTES = 30L * 1024L * 1024L
    const val MAX_RETAINED_VIDEOS = 20

    const val ERR_INVALID_ID = "INVALID_VIDEO_ID"
    const val ERR_BLANK_TITLE = "BLANK_TITLE"
    const val ERR_INVALID_SLIDES = "INVALID_SLIDES"
    const val ERR_INVALID_FPS = "INVALID_FPS"
    const val ERR_DURATION_EXCEEDED = "DURATION_EXCEEDED"
    const val ERR_TAINTED_OR_SECRET = "TAINTED_OR_SECRET_CONTENT"
    const val ERR_IMAGE_PATH_BLOCKED = "IMAGE_PATH_BLOCKED"
    const val ERR_CLOUD_BLOCKED_LOCAL_ONLY = "CLOUD_BLOCKED_LOCAL_ONLY"
    const val ERR_CLOUD_UNCONFIGURED = "CLOUD_PROVIDER_UNCONFIGURED"
    const val ERR_INVALID_VECTOR_PATH = "INVALID_VECTOR_PATH"
    const val ERR_ESTOP = "EMERGENCY_STOPPED"
    const val ERR_ELDER_CARE = "ELDER_CARE_DISABLED"

    private val VIDEO_ID_REGEX = Regex("^[a-z0-9_-]{3,48}$")

    fun validate(
        request: VideoStoryboardRequest,
        allowedImageRoots: List<File> = emptyList(),
    ): VideoValidationResult {
        val cleanId = request.videoId.trim().lowercase(Locale.ROOT)
        if (!VIDEO_ID_REGEX.matches(cleanId)) {
            return VideoValidationResult.Rejected(ERR_INVALID_ID, "videoId 仅允许 3–48 位小写字母、数字、下划线或短横线。")
        }
        val cleanTitle = request.title.trim().take(MAX_TITLE_CHARS)
        if (cleanTitle.isEmpty()) {
            return VideoValidationResult.Rejected(ERR_BLANK_TITLE, "视频标题不能为空。")
        }
        if (request.fps !in ALLOWED_FPS) {
            return VideoValidationResult.Rejected(ERR_INVALID_FPS, "fps 仅支持 15 / 24 / 30。")
        }
        if (request.slides.isEmpty() || request.slides.size > MAX_SLIDES) {
            return VideoValidationResult.Rejected(ERR_INVALID_SLIDES, "分镜数量需在 1–$MAX_SLIDES 页之间。")
        }
        if (request.localOnly && request.engineMode == VideoEngineMode.CLOUD_BYOK) {
            return VideoValidationResult.Rejected(
                ERR_CLOUD_BLOCKED_LOCAL_ONLY,
                "当前内容包含本地私有记忆（localOnly），严禁回退或发送至云端视频服务。",
            )
        }
        if (containsUnsafeText(cleanTitle)) {
            return VideoValidationResult.Rejected(ERR_TAINTED_OR_SECRET, "视频标题包含敏感凭证或提示注入样式。")
        }

        val canonicalRoots = allowedImageRoots.mapNotNull { runCatching { it.canonicalFile }.getOrNull() }
        val safeBgmAssetPath = request.bgmAssetPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            resolveAllowedImagePath(path, canonicalRoots)
                ?: return VideoValidationResult.Rejected(
                    ERR_IMAGE_PATH_BLOCKED,
                    "背景音乐路径不在允许的本地目录内。",
                )
        }
        val normalizedSlides = ArrayList<VideoSlideSpec>(request.slides.size)
        var totalMs = 0L

        for ((index, raw) in request.slides.withIndex()) {
            val sTitle = raw.title.trim().take(MAX_TITLE_CHARS)
            val sBody = raw.body.trim().take(MAX_BODY_CHARS)
            val sBullets = raw.bullets.map { it.trim().take(MAX_BULLET_CHARS) }.filter { it.isNotEmpty() }.take(MAX_BULLETS)
            val sNarration = raw.narration.trim().take(MAX_NARRATION_CHARS)
            val sHeroValue = raw.heroValue.trim().take(32)
            val sHeroUnit = raw.heroUnit.trim().take(16)
            val sVisualPrompt = raw.visualPrompt?.trim()?.take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)?.takeIf { it.isNotEmpty() }
            val sAssetId = raw.assetId?.trim()?.take(48)?.takeIf { it.isNotEmpty() }
            val sMetrics = raw.metrics.take(MotionSceneLimits.MAX_METRICS).map { m ->
                m.copy(
                    label = m.label.trim().take(24),
                    displayText = m.displayText.trim().take(24),
                    unit = m.unit.trim().take(12),
                )
            }
            val sCompareLeft = raw.compareLeft?.let { side ->
                val img = side.imagePath?.trim()?.takeIf { it.isNotEmpty() }?.let { p ->
                    resolveAllowedImagePath(p, canonicalRoots)
                        ?: return VideoValidationResult.Rejected(ERR_IMAGE_PATH_BLOCKED, "第 ${index + 1} 页左侧对比图越界。")
                }
                side.copy(
                    heading = side.heading.trim().take(24),
                    points = side.points.map { it.trim().take(48) }.filter { it.isNotEmpty() }.take(MotionSceneLimits.MAX_COMPARE_POINTS),
                    imagePath = img,
                )
            }
            val sCompareRight = raw.compareRight?.let { side ->
                val img = side.imagePath?.trim()?.takeIf { it.isNotEmpty() }?.let { p ->
                    resolveAllowedImagePath(p, canonicalRoots)
                        ?: return VideoValidationResult.Rejected(ERR_IMAGE_PATH_BLOCKED, "第 ${index + 1} 页右侧对比图越界。")
                }
                side.copy(
                    heading = side.heading.trim().take(24),
                    points = side.points.map { it.trim().take(48) }.filter { it.isNotEmpty() }.take(MotionSceneLimits.MAX_COMPARE_POINTS),
                    imagePath = img,
                )
            }
            val sMotionLayers = raw.motionLayers.take(MotionSceneLimits.MAX_MOTION_LAYERS).map { layer ->
                if (layer.kind == MotionLayerKind.SVG_PATH) {
                    val path = layer.pathData.orEmpty()
                    if (SvgPathParser.parseNormalized(path) == null) {
                        return VideoValidationResult.Rejected(
                            ERR_INVALID_VECTOR_PATH,
                            "第 ${index + 1} 页 SVG 路径非法或超出 0..1000 安全范围。",
                        )
                    }
                }
                layer.copy(
                    text = layer.text?.trim()?.take(MotionSceneLimits.MAX_LAYER_TEXT_CHARS),
                    countSuffix = layer.countSuffix.trim().take(12),
                )
            }

            val sHtmlContent = raw.htmlContent?.trim()?.takeIf { it.isNotEmpty() }
            val sHtmlTemplateId = raw.htmlTemplateId?.trim()?.take(48)?.takeIf { it.isNotEmpty() }
            val sVideoPrompt = raw.videoPrompt?.trim()?.take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)?.takeIf { it.isNotEmpty() }
            val safeVideoClipPath = raw.videoClipPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
                resolveAllowedImagePath(path, canonicalRoots)
                    ?: return VideoValidationResult.Rejected(
                        ERR_IMAGE_PATH_BLOCKED,
                        "第 ${index + 1} 页视频片段路径不在允许的本地目录内。",
                    )
            }
            val sTrimStartMs = raw.trimStartMs.coerceAtLeast(0L)
            val sTrimEndMs = raw.trimEndMs.coerceAtLeast(0L)
            if (sHtmlContent != null) {
                if (sHtmlContent.toByteArray(Charsets.UTF_8).size > HtmlSceneSanitizer.MAX_HTML_BYTES) {
                    return VideoValidationResult.Rejected(
                        ERR_INVALID_SLIDES,
                        "第 ${index + 1} 页 HTML 画布超出 64KB 字节上限。",
                    )
                }
                if (Gate1TaintScanner.containsTaint(sHtmlContent) || VariantSecretGuard.containsSecret(sHtmlContent)) {
                    return VideoValidationResult.Rejected(
                        ERR_TAINTED_OR_SECRET,
                        "第 ${index + 1} 页 HTML 画布包含敏感凭证或提示注入样式。",
                    )
                }
            }

            val hasContent = sTitle.isNotEmpty() || sBody.isNotEmpty() || sBullets.isNotEmpty() ||
                sHeroValue.isNotEmpty() || raw.heroNumber != null || sMetrics.isNotEmpty() ||
                sCompareLeft != null || sCompareRight != null || sMotionLayers.isNotEmpty() ||
                sAssetId != null || sVisualPrompt != null || sHtmlContent != null ||
                sVideoPrompt != null || safeVideoClipPath != null || sHtmlTemplateId != null
            if (!hasContent) {
                return VideoValidationResult.Rejected(ERR_INVALID_SLIDES, "第 ${index + 1} 页分镜内容为空。")
            }
            val texts = buildList {
                if (sTitle.isNotEmpty()) add(sTitle)
                if (sBody.isNotEmpty()) add(sBody)
                addAll(sBullets)
                if (sNarration.isNotEmpty()) add(sNarration)
                if (sHeroValue.isNotEmpty()) add(sHeroValue)
                if (sHeroUnit.isNotEmpty()) add(sHeroUnit)
                if (sVisualPrompt != null) add(sVisualPrompt)
                if (sVideoPrompt != null) add(sVideoPrompt)
                sMetrics.forEach { add(it.label); add(it.displayText); add(it.unit) }
                sCompareLeft?.let { add(it.heading); addAll(it.points) }
                sCompareRight?.let { add(it.heading); addAll(it.points) }
                sMotionLayers.forEach { it.text?.let(::add); if (it.countSuffix.isNotEmpty()) add(it.countSuffix) }
            }
            if (texts.any(::containsUnsafeText)) {
                return VideoValidationResult.Rejected(
                    ERR_TAINTED_OR_SECRET,
                    "第 ${index + 1} 页分镜包含敏感凭证或提示注入样式。",
                )
            }
            val safeImagePath = raw.imagePath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
                val resolved = resolveAllowedImagePath(path, canonicalRoots)
                    ?: return VideoValidationResult.Rejected(
                        ERR_IMAGE_PATH_BLOCKED,
                        "第 ${index + 1} 页图片路径不在允许的本地目录内。",
                    )
                resolved
            }
            val durationMs = raw.durationMs.coerceIn(MIN_SLIDE_DURATION_MS, MAX_SLIDE_DURATION_MS)
            totalMs += durationMs
            normalizedSlides += raw.copy(
                title = sTitle,
                body = sBody,
                bullets = sBullets,
                narration = sNarration,
                imagePath = safeImagePath,
                durationMs = durationMs,
                assetId = sAssetId,
                visualPrompt = sVisualPrompt,
                camera = raw.camera.clamped(),
                heroValue = sHeroValue,
                heroUnit = sHeroUnit,
                metrics = sMetrics,
                compareLeft = sCompareLeft,
                compareRight = sCompareRight,
                motionLayers = sMotionLayers,
                htmlContent = sHtmlContent,
                videoPrompt = sVideoPrompt,
                videoClipPath = safeVideoClipPath,
                trimStartMs = sTrimStartMs,
                trimEndMs = sTrimEndMs,
                lightRig = raw.lightRig?.trim()?.takeIf { it.isNotEmpty() },
                lookPreset = raw.lookPreset?.trim()?.takeIf { it.isNotEmpty() },
                overlayFx = raw.overlayFx?.trim()?.takeIf { it.isNotEmpty() },
                titleFx = raw.titleFx?.trim()?.takeIf { it.isNotEmpty() },
                letterbox = raw.letterbox,
                htmlTemplateId = sHtmlTemplateId,
            )
        }

        if (totalMs > MAX_TOTAL_DURATION_MS) {
            return VideoValidationResult.Rejected(
                ERR_DURATION_EXCEEDED,
                "总时长 ${totalMs / 1000}s 超过上限 ${MAX_TOTAL_DURATION_MS / 1000}s。",
            )
        }

        return VideoValidationResult.Valid(
            request.copy(
                videoId = cleanId,
                title = cleanTitle,
                slides = normalizedSlides,
                bgmAssetPath = safeBgmAssetPath,
            ),
        )
    }

    internal fun containsUnsafeText(text: String): Boolean {
        if (text.isEmpty()) return false
        return Gate1TaintScanner.containsTaint(text) ||
            VariantSecretGuard.containsSecret(text) ||
            SensitiveTextRedactor.redact(text) != text
    }

    private fun resolveAllowedImagePath(rawPath: String, canonicalRoots: List<File>): String? {
        if (canonicalRoots.isEmpty()) return null
        if (rawPath.contains('\u0000')) return null
        val target = runCatching { File(rawPath).canonicalFile }.getOrNull() ?: return null
        val inside = canonicalRoots.any { root ->
            val rootPath = root.path.trimEnd(File.separatorChar) + File.separatorChar
            target.path.startsWith(rootPath)
        }
        return if (inside && target.isFile) target.path else null
    }
}

/** Card JSON payload persisted on [org.mobileagent.v2.app.chat.ChatMessageKind.VIDEO_DELIVERY_CARD]. */
data class VideoDeliveryCardPayload(
    val videoId: String,
    val title: String,
    val status: VideoJobStatus,
    val engineMode: VideoEngineMode,
    val aspectRatio: VideoAspectRatio,
    val widthPx: Int,
    val heightPx: Int,
    val durationMs: Long,
    val hasAudio: Boolean,
    val fileSizeBytes: Long,
    val mp4Path: String?,
    val thumbnailPath: String?,
    val sha256: String?,
    val errorMessage: String? = null,
) {
    fun encode(): String = StrictJsonCodec.encode(
        linkedMapOf(
            "videoId" to videoId,
            "title" to title,
            "status" to status.name,
            "engineMode" to engineMode.name,
            "aspectRatio" to aspectRatio.name,
            "widthPx" to widthPx,
            "heightPx" to heightPx,
            "durationMs" to durationMs,
            "hasAudio" to hasAudio,
            "fileSizeBytes" to fileSizeBytes,
            "mp4Path" to mp4Path,
            "thumbnailPath" to thumbnailPath,
            "sha256" to sha256,
            "errorMessage" to errorMessage,
        ),
    )

    companion object {
        private val CODEC = StrictJsonCodec(maxDepth = 8, rejectDuplicateKeys = true)

        fun fromArtifact(artifact: VideoRenderArtifact): VideoDeliveryCardPayload = VideoDeliveryCardPayload(
            videoId = artifact.videoId,
            title = artifact.title,
            status = artifact.status,
            engineMode = artifact.engineMode,
            aspectRatio = artifact.aspectRatio,
            widthPx = artifact.widthPx,
            heightPx = artifact.heightPx,
            durationMs = artifact.durationMs,
            hasAudio = artifact.hasAudio,
            fileSizeBytes = artifact.fileSizeBytes,
            mp4Path = artifact.mp4Path,
            thumbnailPath = artifact.thumbnailPath,
            sha256 = artifact.sha256,
            errorMessage = artifact.errorMessage,
        )

        fun decode(raw: String?): VideoDeliveryCardPayload? {
            if (raw.isNullOrBlank()) return null
            return runCatching {
                val map = CODEC.parseObject(raw)
                val videoId = (map["videoId"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val title = (map["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val status = runCatching { VideoJobStatus.valueOf(map["status"].toString()) }
                    .getOrDefault(VideoJobStatus.FAILED)
                val engineMode = runCatching { VideoEngineMode.valueOf(map["engineMode"].toString()) }
                    .getOrDefault(VideoEngineMode.LOCAL_NATIVE)
                val aspectRatio = runCatching { VideoAspectRatio.valueOf(map["aspectRatio"].toString()) }
                    .getOrDefault(VideoAspectRatio.PORTRAIT_9_16)
                VideoDeliveryCardPayload(
                    videoId = videoId,
                    title = title,
                    status = status,
                    engineMode = engineMode,
                    aspectRatio = aspectRatio,
                    widthPx = jsonLong(map["widthPx"])?.toInt() ?: aspectRatio.widthPx,
                    heightPx = jsonLong(map["heightPx"])?.toInt() ?: aspectRatio.heightPx,
                    durationMs = jsonLong(map["durationMs"]) ?: 0L,
                    hasAudio = map["hasAudio"] as? Boolean ?: false,
                    fileSizeBytes = jsonLong(map["fileSizeBytes"]) ?: 0L,
                    mp4Path = (map["mp4Path"] as? String)?.takeIf { it.isNotBlank() },
                    thumbnailPath = (map["thumbnailPath"] as? String)?.takeIf { it.isNotBlank() },
                    sha256 = (map["sha256"] as? String)?.takeIf { it.isNotBlank() },
                    errorMessage = (map["errorMessage"] as? String)?.takeIf { it.isNotBlank() },
                )
            }.getOrNull()
        }

        private fun jsonLong(raw: Any?): Long? = when (raw) {
            is StrictJsonCodec.JsonNumber -> raw.asLongOrNull()
            is Number -> raw.toLong()
            else -> null
        }
    }
}

/** Hybrid SPI reserved for BYOK cloud video providers (Seedance / Kling / async HTTPS APIs). */
sealed interface CloudVideoSubmission {
    data class Accepted(val remoteJobId: String, val providerId: String) : CloudVideoSubmission
    data class Rejected(val errorCode: String, val message: String) : CloudVideoSubmission
}

sealed interface CloudVideoPollResult {
    data class Pending(val progressPercent: Int) : CloudVideoPollResult
    data class Ready(val downloadHttpsUrl: String, val mimeType: String = "video/mp4") : CloudVideoPollResult
    data class Failed(val errorCode: String, val message: String) : CloudVideoPollResult
}

interface CloudVideoProvider {
    val providerId: String
    val endpointBaseUrl: String
    fun submit(request: VideoStoryboardRequest): CloudVideoSubmission
    fun poll(remoteJobId: String): CloudVideoPollResult
}

interface CloudVideoProviderRegistry {
    fun resolveDefault(): CloudVideoProvider?

    companion object {
        val NO_OP: CloudVideoProviderRegistry = object : CloudVideoProviderRegistry {
            override fun resolveDefault(): CloudVideoProvider? = null
        }

        fun isAllowedCloudEndpoint(url: String): Boolean = ProactiveUrlPolicy.isAllowedHttpsUrl(url)
    }
}

/** Pure-Kotlin BT.601 ARGB -> planar YUV420 converter (even width/height). */
object Yuv420Converter {
    fun argbToYuv420(
        argb: IntArray,
        width: Int,
        height: Int,
        yOut: ByteArray,
        uOut: ByteArray,
        vOut: ByteArray,
    ) {
        require(width > 0 && height > 0) { "dimensions must be positive" }
        require(width % 2 == 0 && height % 2 == 0) { "dimensions must be even" }
        require(argb.size >= width * height) { "argb buffer too small" }
        require(yOut.size >= width * height) { "Y buffer too small" }
        val chromaSize = (width / 2) * (height / 2)
        require(uOut.size >= chromaSize && vOut.size >= chromaSize) { "UV buffer too small" }

        var yIndex = 0
        var uvIndex = 0
        for (j in 0 until height) {
            for (i in 0 until width) {
                val pixel = argb[yIndex]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yOut[yIndex++] = y.coerceIn(16, 235).toByte()

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                    uOut[uvIndex] = u.coerceIn(16, 240).toByte()
                    vOut[uvIndex] = v.coerceIn(16, 240).toByte()
                    uvIndex++
                }
            }
        }
    }
}

object VideoFormatters {
    fun formatDuration(durationMs: Long): String {
        val totalSeconds = (durationMs.coerceAtLeast(0L) + 500L) / 1_000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
    }

    fun formatBytes(bytes: Long): String {
        val safe = bytes.coerceAtLeast(0L)
        return when {
            safe < 1024L -> "$safe B"
            safe < 1024L * 1024L -> String.format(Locale.ROOT, "%.0f KB", safe / 1024.0)
            else -> String.format(Locale.ROOT, "%.1f MB", safe / (1024.0 * 1024.0))
        }
    }
}
