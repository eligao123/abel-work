package org.mobileagent.v2.app.video

import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale

/**
 * Durable JSON codec + conversational partial-rewrite helpers for [VideoStoryboardRequest].
 *
 * - [encode] / [decode] round-trip the full storyboard (slides, camera rig, metrics, compare
 *   sides, free-canvas motion layers, HTML canvas) on top of [StrictJsonCodec], bounded to
 *   [MAX_JSON_CHARS] so a corrupted or hostile persisted blob fails closed with `null`.
 * - [patchSlide] applies a single-slide conversational patch (title / body / bullets / voiceover /
 *   transition / duration / theme / layout ...) and returns `null` when the index is out of range,
 *   any value has the wrong type, the patched slide becomes empty, or the total duration would
 *   exceed [VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS].
 * - [reframe] switches the storyboard aspect ratio (portrait <-> landscape <-> square) and
 *   re-centers the virtual camera so existing clips keep their content in the new frame.
 */
object VideoStoryboardCodec {
    const val MAX_JSON_CHARS = 512 * 1024

    private val JSON = StrictJsonCodec(maxDepth = 40, rejectDuplicateKeys = true)

    // ---------------------------------------------------------------------------------------
    // Encode
    // ---------------------------------------------------------------------------------------

    fun encode(request: VideoStoryboardRequest): String = StrictJsonCodec.encode(requestToMap(request))

    private fun requestToMap(request: VideoStoryboardRequest): Map<String, Any?> = linkedMapOf(
        "video_id" to request.videoId,
        "title" to request.title,
        "aspect_ratio" to request.aspectRatio.name,
        "theme" to request.theme.name,
        "fps" to request.fps,
        "enable_narration" to request.enableNarration,
        "engine_mode" to request.engineMode.name,
        "local_only" to request.localOnly,
        "bgm_mood" to request.bgmMood.wireName,
        "bgm_asset_path" to request.bgmAssetPath,
        "voice_style" to request.voiceStyle.wireName,
        "look_preset" to request.lookPreset,
        "light_rig" to request.lightRig,
        "overlay_fx" to request.overlayFx,
        "letterbox_enabled" to request.letterboxEnabled,
        "j_cut_enabled" to request.jCutEnabled,
        "slides" to request.slides.map(::slideToMap),
    )

    private fun slideToMap(slide: VideoSlideSpec): Map<String, Any?> = linkedMapOf(
        "layout" to slide.layout.name,
        "title" to slide.title,
        "body" to slide.body,
        "bullets" to slide.bullets,
        "narration" to slide.narration,
        "image_path" to slide.imagePath,
        "duration_ms" to slide.durationMs,
        "asset_id" to slide.assetId,
        "visual_prompt" to slide.visualPrompt,
        "transition" to slide.transition.name,
        "camera" to cameraToMap(slide.camera),
        "hero_value" to slide.heroValue,
        "hero_number" to slide.heroNumber?.takeIf { it.isFinite() },
        "hero_unit" to slide.heroUnit,
        "metrics" to slide.metrics.map { metric ->
            linkedMapOf<String, Any?>(
                "label" to metric.label,
                "value" to (metric.value.takeIf { it.isFinite() } ?: 0.0),
                "display_text" to metric.displayText,
                "unit" to metric.unit,
            )
        },
        "compare_left" to slide.compareLeft?.let(::compareSideToMap),
        "compare_right" to slide.compareRight?.let(::compareSideToMap),
        "motion_layers" to slide.motionLayers.map(::motionLayerToMap),
        "html_content" to slide.htmlContent,
        "video_prompt" to slide.videoPrompt,
        "video_clip_path" to slide.videoClipPath,
        "trim_start_ms" to slide.trimStartMs,
        "trim_end_ms" to slide.trimEndMs,
        "light_rig" to slide.lightRig,
        "look_preset" to slide.lookPreset,
        "overlay_fx" to slide.overlayFx,
        "title_fx" to slide.titleFx,
        "letterbox" to slide.letterbox,
        "html_template_id" to slide.htmlTemplateId,
    )

    private fun cameraToMap(camera: SceneCameraRig): Map<String, Any?> = linkedMapOf(
        "zoom_from" to finite(camera.zoomFrom, 1.0f),
        "zoom_to" to finite(camera.zoomTo, 1.04f),
        "pan_x_from" to finite(camera.panXFrom, 0f),
        "pan_x_to" to finite(camera.panXTo, 0f),
        "pan_y_from" to finite(camera.panYFrom, 0f),
        "pan_y_to" to finite(camera.panYTo, 0f),
        "shot_preset" to camera.shotPreset,
    )

    private fun compareSideToMap(side: VideoCompareSide): Map<String, Any?> = linkedMapOf(
        "heading" to side.heading,
        "points" to side.points,
        "highlight" to side.highlight,
        "image_path" to side.imagePath,
    )

    private fun motionLayerToMap(layer: MotionLayer): Map<String, Any?> = linkedMapOf(
        "kind" to layer.kind.name,
        "path_data" to layer.pathData,
        "text" to layer.text,
        "from_x" to finite(layer.fromX, 500f),
        "to_x" to finite(layer.toX, 500f),
        "from_y" to finite(layer.fromY, 500f),
        "to_y" to finite(layer.toY, 500f),
        "w" to finite(layer.w, 240f),
        "h" to finite(layer.h, 120f),
        "font_size_sp" to finite(layer.fontSizeSp, 38f),
        "bold" to layer.bold,
        "stroke_width" to finite(layer.strokeWidth, 6f),
        "filled" to layer.filled,
        "color_role" to layer.colorRole.name,
        "enter_at" to finite(layer.enterAt, 0.05f),
        "duration" to finite(layer.duration, 0.45f),
        "from_scale" to finite(layer.fromScale, 0.92f),
        "to_scale" to finite(layer.toScale, 1.0f),
        "from_alpha" to finite(layer.fromAlpha, 0f),
        "to_alpha" to finite(layer.toAlpha, 1.0f),
        "from_rotation_deg" to finite(layer.fromRotationDeg, 0f),
        "to_rotation_deg" to finite(layer.toRotationDeg, 0f),
        "easing" to layer.easing.name,
        "animate_stroke" to layer.animateStroke,
        "progress_to" to finite(layer.progressTo, 0.85f),
        "count_from" to layer.countFrom?.takeIf { it.isFinite() },
        "count_to" to layer.countTo?.takeIf { it.isFinite() },
        "count_suffix" to layer.countSuffix,
        "loop_float_amp" to finite(layer.loopFloatAmp, 0f),
    )

    private fun finite(value: Float, fallback: Float): Float = if (value.isFinite()) value else fallback

    // ---------------------------------------------------------------------------------------
    // Decode
    // ---------------------------------------------------------------------------------------

    /** Decodes a persisted storyboard JSON blob; returns `null` for blank / oversized / corrupt input. */
    fun decode(rawJson: String?): VideoStoryboardRequest? {
        if (rawJson.isNullOrBlank() || rawJson.length > MAX_JSON_CHARS) return null
        return runCatching {
            val root = JSON.parseObject(rawJson)
            val videoId = str(root, "video_id")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val title = str(root, "title")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            val rawSlides = root["slides"] as? List<*> ?: return null
            if (rawSlides.isEmpty() || rawSlides.size > VideoStoryboardPolicy.MAX_SLIDES) return null
            val slides = rawSlides.map { raw ->
                val map = raw as? Map<*, *> ?: return null
                @Suppress("UNCHECKED_CAST")
                decodeSlide(map as Map<String, Any?>) ?: return null
            }
            VideoStoryboardRequest(
                videoId = videoId.take(48),
                title = title.take(VideoStoryboardPolicy.MAX_TITLE_CHARS),
                aspectRatio = VideoAspectRatio.parse(str(root, "aspect_ratio")) ?: VideoAspectRatio.PORTRAIT_9_16,
                theme = VideoVisualTheme.parse(str(root, "theme")) ?: VideoVisualTheme.WARM_DARK,
                fps = int(root, "fps", VideoStoryboardPolicy.DEFAULT_FPS).takeIf { it in VideoStoryboardPolicy.ALLOWED_FPS }
                    ?: VideoStoryboardPolicy.DEFAULT_FPS,
                enableNarration = bool(root, "enable_narration", true),
                engineMode = VideoEngineMode.parse(str(root, "engine_mode")) ?: VideoEngineMode.LOCAL_NATIVE,
                localOnly = bool(root, "local_only", false),
                slides = slides,
                bgmMood = VideoBgmMood.parse(str(root, "bgm_mood")),
                bgmAssetPath = str(root, "bgm_asset_path")?.trim()?.takeIf { it.isNotEmpty() },
                voiceStyle = VideoVoiceStyle.parse(str(root, "voice_style")),
                lookPreset = str(root, "look_preset")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: CinematicLookPreset.ABEL_WARM_FILM.wireName,
                lightRig = str(root, "light_rig")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: CinematicLightRig.STUDIO_RIM.wireName,
                overlayFx = str(root, "overlay_fx")?.trim()?.takeIf { it.isNotEmpty() }
                    ?: VideoOverlayFx.NONE.wireName,
                letterboxEnabled = bool(root, "letterbox_enabled", false),
                jCutEnabled = bool(root, "j_cut_enabled", true),
            )
        }.getOrNull()
    }

    private fun decodeSlide(map: Map<String, Any?>): VideoSlideSpec? {
        val camera = decodeCamera(map["camera"] as? Map<*, *>)
        val metrics = (map["metrics"] as? List<*>)?.mapNotNull { raw ->
            val item = raw as? Map<*, *> ?: return@mapNotNull null
            VideoMetricItem(
                label = (item["label"] as? String).orEmpty().take(24),
                value = numOf(item["value"]) ?: 0.0,
                displayText = (item["display_text"] as? String).orEmpty().take(24),
                unit = (item["unit"] as? String).orEmpty().take(12),
            )
        }.orEmpty().take(MotionSceneLimits.MAX_METRICS)
        val layers = (map["motion_layers"] as? List<*>)?.mapNotNull { raw ->
            (raw as? Map<*, *>)?.let(::decodeMotionLayer)
        }.orEmpty().take(MotionSceneLimits.MAX_MOTION_LAYERS)
        return VideoSlideSpec(
            layout = VideoSlideLayout.parse(str(map, "layout")) ?: VideoSlideLayout.TITLE,
            title = str(map, "title").orEmpty().take(VideoStoryboardPolicy.MAX_TITLE_CHARS),
            body = str(map, "body").orEmpty().take(VideoStoryboardPolicy.MAX_BODY_CHARS),
            bullets = (map["bullets"] as? List<*>)?.mapNotNull { it as? String }
                .orEmpty().map { it.take(VideoStoryboardPolicy.MAX_BULLET_CHARS) }
                .take(VideoStoryboardPolicy.MAX_BULLETS),
            narration = str(map, "narration").orEmpty().take(VideoStoryboardPolicy.MAX_NARRATION_CHARS),
            imagePath = str(map, "image_path")?.takeIf { it.isNotBlank() },
            durationMs = long(map, "duration_ms", VideoStoryboardPolicy.DEFAULT_SLIDE_DURATION_MS)
                .coerceIn(VideoStoryboardPolicy.MIN_SLIDE_DURATION_MS, VideoStoryboardPolicy.MAX_SLIDE_DURATION_MS),
            assetId = str(map, "asset_id")?.takeIf { it.isNotBlank() },
            visualPrompt = str(map, "visual_prompt")?.takeIf { it.isNotBlank() }?.take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS),
            transition = VideoTransitionKind.parse(str(map, "transition")),
            camera = camera,
            heroValue = str(map, "hero_value").orEmpty().take(32),
            heroNumber = numOf(map["hero_number"]),
            heroUnit = str(map, "hero_unit").orEmpty().take(16),
            metrics = metrics,
            compareLeft = decodeCompareSide(map["compare_left"] as? Map<*, *>),
            compareRight = decodeCompareSide(map["compare_right"] as? Map<*, *>),
            motionLayers = layers,
            htmlContent = str(map, "html_content")?.takeIf { it.isNotBlank() }?.take(MAX_HTML_CHARS),
            videoPrompt = str(map, "video_prompt")?.trim()?.takeIf { it.isNotEmpty() }?.take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS),
            videoClipPath = str(map, "video_clip_path")?.trim()?.takeIf { it.isNotEmpty() },
            trimStartMs = long(map, "trim_start_ms", 0L).coerceAtLeast(0L),
            trimEndMs = long(map, "trim_end_ms", 0L).coerceAtLeast(0L),
            lightRig = str(map, "light_rig")?.trim()?.takeIf { it.isNotEmpty() },
            lookPreset = str(map, "look_preset")?.trim()?.takeIf { it.isNotEmpty() },
            overlayFx = str(map, "overlay_fx")?.trim()?.takeIf { it.isNotEmpty() },
            titleFx = str(map, "title_fx")?.trim()?.takeIf { it.isNotEmpty() },
            letterbox = map["letterbox"] as? Boolean,
            htmlTemplateId = str(map, "html_template_id")?.trim()?.takeIf { it.isNotEmpty() }?.take(48),
        )
    }

    private fun decodeCamera(raw: Map<*, *>?): SceneCameraRig {
        val map = raw?.let { castMap(it) } ?: return SceneCameraRig()
        return SceneCameraRig(
            zoomFrom = flt(map, "zoom_from", 1.0f),
            zoomTo = flt(map, "zoom_to", 1.04f),
            panXFrom = flt(map, "pan_x_from", 0f),
            panXTo = flt(map, "pan_x_to", 0f),
            panYFrom = flt(map, "pan_y_from", 0f),
            panYTo = flt(map, "pan_y_to", 0f),
            shotPreset = str(map, "shot_preset")?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun decodeCompareSide(raw: Map<*, *>?): VideoCompareSide? {
        val map = raw?.let { castMap(it) } ?: return null
        return VideoCompareSide(
            heading = str(map, "heading").orEmpty().take(24),
            points = (map["points"] as? List<*>)?.mapNotNull { it as? String }
                .orEmpty().map { it.take(48) }.take(MotionSceneLimits.MAX_COMPARE_POINTS),
            highlight = bool(map, "highlight", false),
            imagePath = str(map, "image_path")?.takeIf { it.isNotBlank() },
        )
    }

    private fun decodeMotionLayer(raw: Map<*, *>): MotionLayer? {
        val map = castMap(raw)
        val kind = MotionLayerKind.parse(str(map, "kind")) ?: return null
        return MotionLayer(
            kind = kind,
            pathData = str(map, "path_data"),
            text = str(map, "text")?.take(MotionSceneLimits.MAX_LAYER_TEXT_CHARS),
            fromX = flt(map, "from_x", 500f),
            toX = flt(map, "to_x", 500f),
            fromY = flt(map, "from_y", 500f),
            toY = flt(map, "to_y", 500f),
            w = flt(map, "w", 240f),
            h = flt(map, "h", 120f),
            fontSizeSp = flt(map, "font_size_sp", 38f),
            bold = bool(map, "bold", true),
            strokeWidth = flt(map, "stroke_width", 6f),
            filled = bool(map, "filled", false),
            colorRole = MotionColorRole.parse(str(map, "color_role")),
            enterAt = flt(map, "enter_at", 0.05f),
            duration = flt(map, "duration", 0.45f),
            fromScale = flt(map, "from_scale", 0.92f),
            toScale = flt(map, "to_scale", 1.0f),
            fromAlpha = flt(map, "from_alpha", 0f),
            toAlpha = flt(map, "to_alpha", 1.0f),
            fromRotationDeg = flt(map, "from_rotation_deg", 0f),
            toRotationDeg = flt(map, "to_rotation_deg", 0f),
            easing = MotionEasing.parse(str(map, "easing")),
            animateStroke = bool(map, "animate_stroke", true),
            progressTo = flt(map, "progress_to", 0.85f),
            countFrom = numOf(map["count_from"]),
            countTo = numOf(map["count_to"]),
            countSuffix = str(map, "count_suffix").orEmpty().take(12),
            loopFloatAmp = flt(map, "loop_float_amp", 0f),
        )
    }

    // ---------------------------------------------------------------------------------------
    // Conversational single-slide patch ("改第 N 幕的标题/正文/要点/口播/转场/时长/主题")
    // ---------------------------------------------------------------------------------------

    /**
     * Applies [patch] to `request.slides[slideIndex]` only. Recognized keys (snake_case or camelCase,
     * plus a couple of Chinese aliases): `title`, `body`, `bullets`, `narration` / `voiceover` /
     * `口播`, `transition`, `duration` / `duration_ms` / `durationMs`, `theme` (request-level),
     * `layout`, `hero_value`, `hero_number`, `hero_unit`, `visual_prompt`.
     *
     * Returns `null` when the index is out of range, no recognized key is present, a value has an
     * invalid type / enum, the patched text trips the secret / taint scanner, the slide would lose
     * all content, or total duration exceeds the storyboard limit (fail-closed).
     */
    fun patchSlide(
        request: VideoStoryboardRequest,
        slideIndex: Int,
        patch: Map<String, Any?>,
    ): VideoStoryboardRequest? {
        if (patch.isEmpty() || slideIndex !in request.slides.indices) return null
        val slide = request.slides[slideIndex]
        var next = slide
        var nextTheme = request.theme
        var touched = false

        for ((rawKey, rawValue) in patch) {
            val key = rawKey.trim().lowercase(Locale.ROOT)
            when (key) {
                "title" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(title = value.trim().take(VideoStoryboardPolicy.MAX_TITLE_CHARS))
                    touched = true
                }
                "body" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(body = value.trim().take(VideoStoryboardPolicy.MAX_BODY_CHARS))
                    touched = true
                }
                "bullets", "points", "要点" -> {
                    val parsed = parseBullets(rawValue) ?: return null
                    next = next.copy(bullets = parsed)
                    touched = true
                }
                "narration", "voiceover", "口播" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(narration = value.trim().take(VideoStoryboardPolicy.MAX_NARRATION_CHARS))
                    touched = true
                }
                "transition", "转场" -> {
                    val value = rawValue as? String ?: return null
                    val normalized = value.trim().uppercase(Locale.ROOT)
                    if (normalized !in TRANSITION_ALIASES) return null
                    next = next.copy(transition = VideoTransitionKind.parse(normalized))
                    touched = true
                }
                "duration", "duration_sec", "durationsec", "duration_seconds", "时长" -> {
                    val ms = parseDurationMs(rawValue, milliseconds = false) ?: return null
                    next = next.copy(
                        durationMs = ms.coerceIn(
                            VideoStoryboardPolicy.MIN_SLIDE_DURATION_MS,
                            VideoStoryboardPolicy.MAX_SLIDE_DURATION_MS,
                        ),
                    )
                    touched = true
                }
                "duration_ms", "durationms" -> {
                    val ms = parseDurationMs(rawValue, milliseconds = true) ?: return null
                    next = next.copy(
                        durationMs = ms.coerceIn(
                            VideoStoryboardPolicy.MIN_SLIDE_DURATION_MS,
                            VideoStoryboardPolicy.MAX_SLIDE_DURATION_MS,
                        ),
                    )
                    touched = true
                }
                "theme", "主题" -> {
                    val value = rawValue as? String ?: return null
                    nextTheme = VideoVisualTheme.parse(value) ?: return null
                    touched = true
                }
                "layout", "版式" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(layout = VideoSlideLayout.parse(value) ?: return null)
                    touched = true
                }
                "hero_value", "herovalue" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(heroValue = value.trim().take(32))
                    touched = true
                }
                "hero_number", "heronumber" -> {
                    val value = numOf(rawValue) ?: return null
                    next = next.copy(heroNumber = value)
                    touched = true
                }
                "hero_unit", "herounit" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(heroUnit = value.trim().take(16))
                    touched = true
                }
                "visual_prompt", "visualprompt" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(
                        visualPrompt = value.trim().take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)
                            .takeIf { it.isNotEmpty() },
                    )
                    touched = true
                }
                "video_prompt", "videoprompt" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(
                        videoPrompt = value.trim().take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)
                            .takeIf { it.isNotEmpty() },
                    )
                    touched = true
                }
                "trim_start_ms", "trimstartms" -> {
                    val ms = parseDurationMs(rawValue, milliseconds = true) ?: return null
                    next = next.copy(trimStartMs = ms.coerceAtLeast(0L))
                    touched = true
                }
                "trim_end_ms", "trimendms" -> {
                    val ms = parseDurationMs(rawValue, milliseconds = true) ?: return null
                    next = next.copy(trimEndMs = ms.coerceAtLeast(0L))
                    touched = true
                }
                "light_rig", "lightrig", "布光" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(lightRig = value.trim().takeIf { it.isNotEmpty() })
                    touched = true
                }
                "look_preset", "lookpreset", "look", "影调" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(lookPreset = value.trim().takeIf { it.isNotEmpty() })
                    touched = true
                }
                "overlay_fx", "overlayfx", "fx", "特效" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(overlayFx = value.trim().takeIf { it.isNotEmpty() })
                    touched = true
                }
                "title_fx", "titlefx" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(titleFx = value.trim().takeIf { it.isNotEmpty() })
                    touched = true
                }
                "letterbox", "遮幅" -> {
                    val value = rawValue as? Boolean ?: return null
                    next = next.copy(letterbox = value)
                    touched = true
                }
                "html_template_id", "htmltemplateid" -> {
                    val value = rawValue as? String ?: return null
                    next = next.copy(htmlTemplateId = value.trim().take(48).takeIf { it.isNotEmpty() })
                    touched = true
                }
                else -> Unit // Unknown keys are ignored so newer callers stay forward-compatible.
            }
        }
        if (!touched) return null
        if (!hasSlideContent(next)) return null
        val patchedTexts = buildList {
            listOf(next.title, next.body, next.narration, next.heroValue, next.heroUnit).forEach(::add)
            addAll(next.bullets)
            next.visualPrompt?.let(::add)
            next.videoPrompt?.let(::add)
        }
        if (patchedTexts.any { VideoStoryboardPolicy.containsUnsafeText(it) }) return null
        val slides = request.slides.toMutableList().also { it[slideIndex] = next }
        val totalMs = slides.sumOf { it.durationMs }
        if (totalMs > VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS) return null
        return request.copy(theme = nextTheme, slides = slides)
    }

    private fun parseBullets(raw: Any?): List<String>? = when (raw) {
        is List<*> -> raw.mapNotNull { it as? String }
            .map { it.trim().take(VideoStoryboardPolicy.MAX_BULLET_CHARS) }
            .filter { it.isNotEmpty() }
            .take(VideoStoryboardPolicy.MAX_BULLETS)
        is String -> raw.split('\n', '、', '；', ';')
            .map { it.trim().take(VideoStoryboardPolicy.MAX_BULLET_CHARS) }
            .filter { it.isNotEmpty() }
            .take(VideoStoryboardPolicy.MAX_BULLETS)
        else -> null
    }

    private fun parseDurationMs(raw: Any?, milliseconds: Boolean): Long? {
        val numeric = numOf(raw)
        if (numeric != null) {
            if (!numeric.isFinite() || numeric < 0.0) return null
            return if (milliseconds) numeric.toLong() else (numeric * 1000.0).toLong()
        }
        val text = (raw as? String)?.trim()?.lowercase(Locale.ROOT) ?: return null
        if (text.isEmpty()) return null
        return when {
            text.endsWith("ms") -> text.dropLast(2).trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.toLong()
            text.endsWith("s") -> text.dropLast(1).trim().toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                ?.let { (it * 1000.0).toLong() }
            milliseconds -> text.toLongOrNull()?.takeIf { it >= 0L }
            else -> text.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0.0 }?.let { (it * 1000.0).toLong() }
        }
    }

    private fun hasSlideContent(slide: VideoSlideSpec): Boolean =
        slide.title.isNotEmpty() || slide.body.isNotEmpty() || slide.bullets.isNotEmpty() ||
            slide.heroValue.isNotEmpty() || slide.heroNumber != null || slide.metrics.isNotEmpty() ||
            slide.compareLeft != null || slide.compareRight != null || slide.motionLayers.isNotEmpty() ||
            slide.assetId != null || slide.visualPrompt != null || slide.htmlContent != null ||
            slide.videoPrompt != null || slide.videoClipPath != null || slide.htmlTemplateId != null

    // ---------------------------------------------------------------------------------------
    // Aspect-ratio reframe
    // ---------------------------------------------------------------------------------------

    /**
     * One-click reframe: switches [VideoStoryboardRequest.aspectRatio] to [targetAspectRatio] and
     * re-centers each slide's virtual camera (zoom is kept, pans are reset) so the layout engine
     * re-flows title/body/metrics for the new frame without cropping existing content.
     * Idempotent: reframing to the current aspect ratio returns the same request untouched.
     */
    fun reframe(request: VideoStoryboardRequest, targetAspectRatio: VideoAspectRatio): VideoStoryboardRequest {
        if (request.aspectRatio == targetAspectRatio) return request
        val reframedSlides = request.slides.map { slide ->
            val clamped = slide.camera.clamped()
            slide.copy(
                camera = SceneCameraRig(
                    zoomFrom = clamped.zoomFrom,
                    zoomTo = clamped.zoomTo,
                    panXFrom = 0f,
                    panXTo = 0f,
                    panYFrom = 0f,
                    panYTo = 0f,
                ),
            )
        }
        return request.copy(aspectRatio = targetAspectRatio, slides = reframedSlides)
    }

    // ---------------------------------------------------------------------------------------
    // Typed map readers
    // ---------------------------------------------------------------------------------------

    private fun castMap(raw: Map<*, *>): Map<String, Any?> {
        @Suppress("UNCHECKED_CAST")
        return raw as Map<String, Any?>
    }

    private fun str(map: Map<String, Any?>, key: String): String? = map[key] as? String

    private fun bool(map: Map<String, Any?>, key: String, default: Boolean): Boolean =
        map[key] as? Boolean ?: default

    private fun numOf(raw: Any?): Double? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asDoubleOrNull()
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        is String -> raw.trim().toDoubleOrNull()?.takeIf { it.isFinite() }
        else -> null
    }

    private fun long(map: Map<String, Any?>, key: String, default: Long): Long = when (val raw = map[key]) {
        is StrictJsonCodec.JsonNumber -> raw.asLongOrNull() ?: raw.asDoubleOrNull()?.toLong() ?: default
        is Number -> raw.toLong()
        else -> default
    }

    private fun int(map: Map<String, Any?>, key: String, default: Int): Int = when (val raw = map[key]) {
        is StrictJsonCodec.JsonNumber -> raw.asIntOrNull() ?: raw.asDoubleOrNull()?.toInt() ?: default
        is Number -> raw.toInt()
        else -> default
    }

    private fun flt(map: Map<String, Any?>, key: String, default: Float): Float =
        numOf(map[key])?.toFloat()?.takeIf { it.isFinite() } ?: default

    private const val MAX_HTML_CHARS = 65_536

    /** Known [VideoTransitionKind] aliases (parse() is lenient, so validate explicitly to fail closed). */
    private val TRANSITION_ALIASES = setOf(
        "CROSSFADE", "FADE", "SLIDE_UP", "SLIDE", "PUSH_UP", "ZOOM_DISSOLVE", "ZOOM", "DISSOLVE",
        "WIPE_UP", "WIPE", "CURTAIN", "PUSH_LEFT", "PUSH", "PAGE", "FLIP",
        "WARM_FLASH", "FLASH", "WARM_FLASH_CUT", "LIGHT_FLASH",
        "WHIP_ZOOM", "WHIP", "ZOOM_WHIP", "WHIP_PAN",
        "LIGHT_LEAK_CUT", "LIGHT_LEAK", "LEAK", "LEAK_CUT",
        "SHUTTER_WIPE", "SHUTTER", "IRIS", "APERTURE",
    )
}