package org.mobileagent.v2.app.video

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.util.UUID

/**
 * Autonomous text-model chat tools for Abel Motion Composer V2-C:
 * - `video_studio_director_guide`: on-demand pre-prompt guide & verified warm-magazine examples
 * - `video_studio_preview_check`: instant deterministic layout & pacing inspection
 * - `video_studio_list_assets`: read-only list of user-importedEXIF-stripped photo assets
 * - `video_studio_render`: validates storyboard/MotionScene DSL JSON, renders H.264+AAC MP4
 * - `video_studio_list` / `video_studio_status`: read-only job ledger queries
 */
internal object VideoStudioChatTools {
    const val TOOL_DIRECTOR_GUIDE = VariantToolPolicy.TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE
    const val TOOL_PREVIEW_CHECK = VariantToolPolicy.TOOL_VIDEO_STUDIO_PREVIEW_CHECK
    const val TOOL_LIST_ASSETS = VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST_ASSETS
    const val TOOL_RENDER = VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER
    const val TOOL_LIST = VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST
    const val TOOL_STATUS = VariantToolPolicy.TOOL_VIDEO_STUDIO_STATUS
    const val TOOL_EDIT_SLIDE = VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE

    private val JSON = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    private val SLIDE_LAYOUT_ENUM = listOf(
        "KPI_HERO", "VECTOR_CANVAS", "BAR_CHART", "COMPARE_SPLIT", "TIMELINE_STEPS",
        "IMAGE_CAPTION", "TITLE", "BULLETS", "QUOTE", "HTML_CANVAS", "VIDEO_CLIP",
    )

    private fun storyboardSchemaProperties(): Map<String, Any?> = mapOf(
        "title" to mapOf("type" to "string", "description" to "视频标题（1–80 字）", "maxLength" to 80),
        "aspect_ratio" to mapOf(
            "type" to "string",
            "enum" to listOf("PORTRAIT_9_16", "LANDSCAPE_16_9", "SQUARE_1_1"),
        ),
        "theme" to mapOf(
            "type" to "string",
            "enum" to listOf("WARM_DARK", "WARM_PAPER", "AMBER_STUDIO"),
        ),
        "fps" to mapOf("type" to "integer", "enum" to listOf(15, 24, 30)),
        "enable_narration" to mapOf("type" to "boolean"),
        "bgm_mood" to mapOf("type" to "string", "enum" to listOf("lofi_rhodes", "warm_piano", "tech_pulse", "none")),
        "voice_style" to mapOf("type" to "string", "enum" to listOf("warm_narrator", "crisp_host", "calm_story", "energetic", "silent")),
        "look_preset" to mapOf("type" to "string", "enum" to CinematicLookPreset.entries.map { it.wireName }),
        "light_rig" to mapOf("type" to "string", "enum" to CinematicLightRig.entries.map { it.wireName }),
        "overlay_fx" to mapOf("type" to "string", "enum" to VideoOverlayFx.entries.map { it.wireName }),
        "letterbox_enabled" to mapOf("type" to "boolean", "description" to "是否开启 2.39:1 暖曜石电影宽银幕遮幅"),
        "j_cut_enabled" to mapOf("type" to "boolean", "description" to "是否开启 J-Cut 声画交错提前入声"),
        "engine_mode" to mapOf("type" to "string", "enum" to listOf("local_native", "cloud_byok")),
        "local_only" to mapOf("type" to "boolean", "description" to "含个人私有记忆时必须设 true，硬禁止任何云端 TTS 或生图"),
        "slides" to mapOf(
            "type" to "array",
            "minItems" to 1,
            "maxItems" to VideoStoryboardPolicy.MAX_SLIDES,
            "items" to mapOf(
                "type" to "object",
                "properties" to mapOf(
                    "layout" to mapOf("type" to "string", "enum" to SLIDE_LAYOUT_ENUM),
                    "title" to mapOf("type" to "string", "maxLength" to 80),
                    "body" to mapOf("type" to "string", "maxLength" to 320),
                    "bullets" to mapOf("type" to "array", "items" to mapOf("type" to "string", "maxLength" to 90)),
                    "narration" to mapOf("type" to "string", "maxLength" to 260),
                    "image_path" to mapOf("type" to "string", "maxLength" to 512),
                    "asset_id" to mapOf("type" to "string", "maxLength" to 48),
                    "visual_prompt" to mapOf("type" to "string", "maxLength" to 240),
                    "transition" to mapOf("type" to "string", "enum" to listOf("WIPE_UP", "PUSH_LEFT", "WARM_FLASH", "WHIP_ZOOM", "LIGHT_LEAK_CUT", "SHUTTER_WIPE", "CROSSFADE", "SLIDE_UP", "ZOOM_DISSOLVE")),
                    "video_prompt" to mapOf("type" to "string", "maxLength" to 240, "description" to "仅非 local_only 且配置了 BYOK 云端视频服务时用于生成单幕写实 B-Roll"),
                    "trim_start_ms" to mapOf("type" to "integer", "minimum" to 0),
                    "trim_end_ms" to mapOf("type" to "integer", "minimum" to 0),
                    "light_rig" to mapOf("type" to "string", "enum" to CinematicLightRig.entries.map { it.wireName }),
                    "look_preset" to mapOf("type" to "string", "enum" to CinematicLookPreset.entries.map { it.wireName }),
                    "overlay_fx" to mapOf("type" to "string", "enum" to VideoOverlayFx.entries.map { it.wireName }),
                    "title_fx" to mapOf("type" to "string", "enum" to VideoTitleFx.entries.map { it.wireName }),
                    "letterbox" to mapOf("type" to "boolean"),
                    "html_template_id" to mapOf("type" to "string", "enum" to HtmlSceneTemplates.ALL_TEMPLATE_IDS),
                    "hero_value" to mapOf("type" to "string", "maxLength" to 32),
                    "hero_number" to mapOf("type" to "number"),
                    "hero_unit" to mapOf("type" to "string", "maxLength" to 16),
                    "metrics" to mapOf(
                        "type" to "array",
                        "maxItems" to MotionSceneLimits.MAX_METRICS,
                        "items" to mapOf(
                            "type" to "object",
                            "properties" to mapOf(
                                "label" to mapOf("type" to "string"),
                                "value" to mapOf("type" to "number"),
                                "display_text" to mapOf("type" to "string"),
                                "unit" to mapOf("type" to "string"),
                            ),
                        ),
                    ),
                    "compare_left" to mapOf("type" to "object"),
                    "compare_right" to mapOf("type" to "object"),
                    "camera" to mapOf("type" to "object"),
                    "motion_layers" to mapOf(
                        "type" to "array",
                        "maxItems" to MotionSceneLimits.MAX_MOTION_LAYERS,
                        "description" to "0–1000 归一化自由动效图层（SVG_PATH 手绘、TEXT 滚动数字、RING_PROGRESS、CIRCLE、ROUND_RECT、LINE、BADGE）",
                        "items" to mapOf("type" to "object"),
                    ),
                    "html_content" to mapOf(
                        "type" to "string",
                        "maxLength" to HtmlSceneSanitizer.MAX_HTML_BYTES,
                        "description" to "仅 layout=HTML_CANVAS 时使用：零外链内联 HTML/Canvas/SVG（UTF-8 ≤64KB），必须定义确定性 window.__renderAt(tSec, progress, w, h)",
                    ),
                    "duration_ms" to mapOf("type" to "integer", "minimum" to 1500, "maximum" to 12000),
                ),
                "required" to listOf("title"),
            ),
        ),
    )

    val DIRECTOR_GUIDE_SPEC = ChatToolSpec(
        name = TOOL_DIRECTOR_GUIDE,
        description = "只读获取短视频与分镜 MP4 的 Abel Motion Composer 暖色护眼杂志风预编剧导演指南（含自由矢量 SVG 图层规范、5 大去模板版式、配乐/音色选择、范例 JSON）。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "style" to mapOf("type" to "string", "enum" to listOf("explainer", "data_recap", "comparison", "story", "tutorial")),
                "aspect_ratio" to mapOf("type" to "string", "enum" to listOf("PORTRAIT_9_16", "LANDSCAPE_16_9", "SQUARE_1_1")),
            ),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "在起草任何短视频分镜前，先调用 $TOOL_DIRECTOR_GUIDE 获取自由动效与暖色杂志风导演规范。",
    )

    val PREVIEW_CHECK_SPEC = ChatToolSpec(
        name = TOOL_PREVIEW_CHECK,
        description = "只读执行短视频分镜与 MP4 动效排版预检（零视频编码耗时），检测标题溢出、文字过密、空图表/空矢量图层、重复版式、AI 套话开场、口播缺标点与时长失配。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to storyboardSchemaProperties(),
            "required" to listOf("title", "slides"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "调用 $TOOL_RENDER 前必须先调用 $TOOL_PREVIEW_CHECK 体检；有 ERROR 时先修稿。",
    )

    val LIST_ASSETS_SPEC = ChatToolSpec(
        name = TOOL_LIST_ASSETS,
        description = "只读列出用户导入的图片素材（已自动剥离 EXIF 隐私），返回 asset_id、宽高比与方向，方便编排多图运镜或双图对比。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 30),
            ),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "当用户提到用导入的照片、截图、相册素材做视频或混剪时，先调用 $TOOL_LIST_ASSETS 获取真实 asset_id。",
    )

    val RENDER_SPEC = ChatToolSpec(
        name = TOOL_RENDER,
        description = "使用 Abel Motion Composer V2-C 生成 MP4 短视频（支持无框 KPI/柱图/对比/时间轴/自由 SVG 手绘矢量图层、跨幕转场、Ken Burns 运镜、压声暖色 BGM 及三级自然配音）。急停或关怀模式拒绝。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to storyboardSchemaProperties(),
            "required" to listOf("title", "slides"),
            "additionalProperties" to false,
        ),
        readOnly = false,
        guidance = "推荐 3 步闭环：先调 $TOOL_DIRECTOR_GUIDE 拿规范（有导入素材时加调 $TOOL_LIST_ASSETS）→ 起草去模板自由动效分镜并调 $TOOL_PREVIEW_CHECK 体检修稿 → 确认通过后调 $TOOL_RENDER 出片；禁写密钥或敏感凭证。",
    )

    val LIST_SPEC = ChatToolSpec(
        name = TOOL_LIST,
        description = "只读列出已生成的 AI 视频工坊 MP4 作品列表（标题、时长、分辨率、体积与状态）。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("limit" to mapOf("type" to "integer", "minimum" to 1, "maximum" to 20)),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "用户询问之前生成过哪些视频、查看视频列表时调用 $TOOL_LIST。",
    )

    val STATUS_SPEC = ChatToolSpec(
        name = TOOL_STATUS,
        description = "只读查询指定 video_id 的渲染状态、时长、分辨率、是否含音频及 SHA-256。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf("video_id" to mapOf("type" to "string", "maxLength" to 48)),
            "required" to listOf("video_id"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "需要查询某个视频任务的渲染详情时调用 $TOOL_STATUS。",
    )

    val EDIT_SLIDE_SPEC = ChatToolSpec(
        name = TOOL_EDIT_SLIDE,
        description = "对话式局部修改已生成视频的某一幕（标题/正文/要点/口播/转场/布光/特效/时长）或一键切换横竖方画幅并重渲新版本。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "video_id" to mapOf("type" to "string", "maxLength" to 48, "description" to "留空则默认修改最近一条视频"),
                "slide_index" to mapOf("type" to "integer", "minimum" to 0, "description" to "0 起始幕索引"),
                "slide_number" to mapOf("type" to "integer", "minimum" to 1, "description" to "1 起始幕号（更符合口语）"),
                "patch" to mapOf("type" to "object", "description" to "局部修改字段：title/body/bullets/narration/transition/duration_ms/light_rig/look_preset/overlay_fx/title_fx/letterbox/video_prompt/html_template_id"),
                "target_aspect_ratio" to mapOf("type" to "string", "enum" to listOf("PORTRAIT_9_16", "LANDSCAPE_16_9", "SQUARE_1_1")),
                "look_preset" to mapOf("type" to "string", "enum" to CinematicLookPreset.entries.map { it.wireName }),
                "light_rig" to mapOf("type" to "string", "enum" to CinematicLightRig.entries.map { it.wireName }),
                "overlay_fx" to mapOf("type" to "string", "enum" to VideoOverlayFx.entries.map { it.wireName }),
                "letterbox_enabled" to mapOf("type" to "boolean"),
                "voice_style" to mapOf("type" to "string", "enum" to listOf("warm_narrator", "crisp_host", "calm_story", "energetic", "silent")),
                "bgm_mood" to mapOf("type" to "string", "enum" to listOf("lofi_rhodes", "warm_piano", "tech_pulse", "none")),
            ),
            "additionalProperties" to false,
        ),
        readOnly = false,
        guidance = "当用户说“改第几幕”“换个配音/影调/特效”“转成横屏/竖屏”时调用 $TOOL_EDIT_SLIDE，不必让用户重头再来。",
    )

    fun registerAll(
        registry: ChatToolRegistry,
        store: VideoStudioStore,
        outputDir: File,
        renderer: VideoStoryboardRenderer,
        assetRepository: VideoAssetRepository? = null,
        allowedImageRoots: List<File> = listOf(outputDir),
        cloudRegistry: CloudVideoProviderRegistry = CloudVideoProviderRegistry.NO_OP,
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        elderCareProvider: () -> Boolean = { false },
        onVideoDelivered: (sessionId: String?, payload: VideoDeliveryCardPayload) -> Unit = { _, _ -> },
        frameSampler: HtmlSlideFrameSampler? = null,
        visionCritic: VisionPhysicsCriticClient? = null,
        onVideoProgress: (sessionId: String?, progress: VideoRenderProgress?) -> Unit = { _, _ -> },
    ) {
        registry.register(DIRECTOR_GUIDE_SPEC, { true }) { call, _ -> executeDirectorGuide(call) }
        registry.register(PREVIEW_CHECK_SPEC, { !emergencyStopBus.isKilled() }) { call, _ ->
            executePreviewCheck(call, assetRepository, allowedImageRoots, emergencyStopBus, frameSampler, visionCritic)
        }
        registry.register(LIST_ASSETS_SPEC, { true }) { call, _ -> executeListAssets(call, assetRepository) }
        registry.register(LIST_SPEC, { true }) { call, _ -> executeList(call, store) }
        registry.register(STATUS_SPEC, { true }) { call, _ -> executeStatus(call, store) }
        registry.register(
            spec = RENDER_SPEC,
            availabilityCheck = { !emergencyStopBus.isKilled() && !elderCareProvider() },
            executor = { call, ctx ->
                executeRender(
                    call = call,
                    context = ctx,
                    store = store,
                    outputDir = outputDir,
                    renderer = renderer,
                    assetRepository = assetRepository,
                    allowedImageRoots = allowedImageRoots,
                    cloudRegistry = cloudRegistry,
                    emergencyStopBus = emergencyStopBus,
                    elderCareProvider = elderCareProvider,
                    onVideoDelivered = onVideoDelivered,
                    onVideoProgress = onVideoProgress,
                )
            },
        )
        registry.register(
            spec = EDIT_SLIDE_SPEC,
            availabilityCheck = { !emergencyStopBus.isKilled() && !elderCareProvider() },
            executor = { call, ctx ->
                executeEditSlide(
                    call = call,
                    context = ctx,
                    store = store,
                    outputDir = outputDir,
                    renderer = renderer,
                    allowedImageRoots = allowedImageRoots,
                    emergencyStopBus = emergencyStopBus,
                    elderCareProvider = elderCareProvider,
                    onVideoDelivered = onVideoDelivered,
                    onVideoProgress = onVideoProgress,
                )
            },
        )
    }

    /**
     * V3 + V4 showcase (4 scenes):
     * 1. KPI_HERO (dark tech stage: animated 3.6x oversized watermark + tight-tracked numeral)
     * 2. TIMELINE_STEPS (WIPE_UP into warm archival-paper Swiss contrast scene)
     * 3. HTML_CANVAS (PUSH_LEFT into offscreen WebView kinetic editorial canvas, V4 demo)
     * 4. QUOTE (WIPE_UP into warm paper serif giant-quote finale)
     */
    fun createSampleStoryboard(
        videoId: String = newVideoId(),
        title: String = "Abel 动效演示",
        aspectRatio: VideoAspectRatio = VideoAspectRatio.PORTRAIT_9_16,
        theme: VideoVisualTheme = VideoVisualTheme.WARM_DARK,
        enableNarration: Boolean = true,
        localOnly: Boolean = true,
        lookPreset: String = CinematicLookPreset.ABEL_WARM_FILM.wireName,
        lightRig: String = CinematicLightRig.GOD_RAYS.wireName,
        overlayFx: String = VideoOverlayFx.WARM_BOKEH.wireName,
        letterboxEnabled: Boolean = false,
    ): VideoStoryboardRequest = VideoStoryboardRequest(
        videoId = videoId,
        title = title,
        aspectRatio = aspectRatio,
        theme = theme,
        fps = 24,
        enableNarration = enableNarration,
        engineMode = VideoEngineMode.LOCAL_NATIVE,
        localOnly = localOnly,
        bgmMood = VideoBgmMood.LOFI_RHODES,
        voiceStyle = VideoVoiceStyle.WARM_NARRATOR,
        lookPreset = lookPreset,
        lightRig = lightRig,
        overlayFx = overlayFx,
        letterboxEnabled = letterboxEnabled,
        jCutEnabled = true,
        slides = listOf(
            VideoSlideSpec(
                layout = VideoSlideLayout.KPI_HERO,
                title = "表达密度跃升",
                heroNumber = 3.6,
                heroUnit = "×",
                body = "告别固定方框 · 自由矢量动效",
                narration = "同样讲一件事，换掉死板方框，视觉吸收效率提升三点六倍。",
                durationMs = 5_200L,
                transition = VideoTransitionKind.CROSSFADE,
                camera = SceneCameraRig(zoomFrom = 0.98f, zoomTo = 1.05f, shotPreset = CameraShotPreset.DOLLY_IN.wireName),
                lightRig = CinematicLightRig.GOD_RAYS.wireName,
                titleFx = VideoTitleFx.SHIMMER.wireName,
                motionLayers = listOf(
                    MotionLayer(
                        kind = MotionLayerKind.SVG_PATH,
                        pathData = "M 100 660 Q 500 540 900 640",
                        strokeWidth = 6f,
                        colorRole = MotionColorRole.ACCENT,
                        enterAt = 0.14f,
                        duration = 0.56f,
                        animateStroke = true,
                    ),
                ),
            ),
            VideoSlideSpec(
                layout = VideoSlideLayout.TIMELINE_STEPS,
                title = "三轨美学融合",
                bullets = listOf(
                    "科技景深破版大字",
                    "瑞士纸感高反差",
                    "电影无框字幕",
                ),
                narration = "科技景深、瑞士纸感与电影镜头，三轨美学混排，不再像模板。",
                durationMs = 5_400L,
                transition = VideoTransitionKind.WIPE_UP,
                camera = SceneCameraRig(zoomFrom = 1.0f, zoomTo = 1.03f, shotPreset = CameraShotPreset.HANDHELD_BREATHE.wireName),
                lightRig = CinematicLightRig.WINDOW_GOBO.wireName,
            ),
            VideoSlideSpec(
                layout = VideoSlideLayout.HTML_CANVAS,
                title = "自由画布动效",
                body = "端侧离屏 WebView · 逐帧确定渲染",
                htmlContent = HtmlSceneTemplates.buildKineticEditorialDemoHtml(),
                narration = "离屏网页画布，矢量粒子自由编排，每一帧都精准可复现。",
                durationMs = 5_200L,
                transition = VideoTransitionKind.PUSH_LEFT,
                lightRig = CinematicLightRig.ANAMORPHIC_FLARE.wireName,
            ),
            VideoSlideSpec(
                layout = VideoSlideLayout.QUOTE,
                title = "动效收束",
                body = "告别模板，让每个想法都像精剪短片。",
                narration = "告别固定方框和干念，让你的每个想法，都像精剪短片。",
                durationMs = 5_200L,
                transition = VideoTransitionKind.WIPE_UP,
                camera = SceneCameraRig(zoomFrom = 1.0f, zoomTo = 1.03f, shotPreset = CameraShotPreset.PULL_BACK_REVEAL.wireName),
                lightRig = CinematicLightRig.GOLDEN_BACKLIGHT.wireName,
                titleFx = VideoTitleFx.NEON_HALATION.wireName,
            ),
        ),
    )

    fun newVideoId(): String = "vid_${UUID.randomUUID().toString().replace("-", "").take(12)}"

    private fun executeDirectorGuide(call: ChatToolCall): ChatToolExecutionResult {
        val args = if (call.arguments.isBlank()) emptyMap() else (parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。"))
        val style = VideoDirectorStyle.parse(args["style"] as? String)
        val aspect = VideoAspectRatio.parse(args["aspect_ratio"] as? String) ?: VideoAspectRatio.PORTRAIT_9_16
        return ok(VideoDirectorPrompt.buildGuide(style = style, aspectRatio = aspect))
    }

    private fun executeListAssets(
        call: ChatToolCall,
        assetRepository: VideoAssetRepository?,
    ): ChatToolExecutionResult {
        val args = if (call.arguments.isBlank()) emptyMap() else (parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。"))
        val limit = jsonLong(args["limit"])?.toInt()?.coerceIn(1, 30) ?: 20
        val items = assetRepository?.list(limit).orEmpty().map { asset ->
            linkedMapOf(
                "asset_id" to asset.assetId,
                "label" to asset.label,
                "width_px" to asset.widthPx,
                "height_px" to asset.heightPx,
                "orientation" to asset.orientation.name,
                "media_kind" to asset.mediaKind.name,
                "duration_ms" to asset.durationMs,
                "focal_x" to asset.focalX,
                "focal_y" to asset.focalY,
                "file_size_bytes" to asset.fileSizeBytes,
            )
        }
        return ok(linkedMapOf("ok" to true, "count" to items.size, "assets" to items))
    }

    private fun executePreviewCheck(
        call: ChatToolCall,
        assetRepository: VideoAssetRepository?,
        allowedImageRoots: List<File>,
        emergencyStopBus: EmergencyStopBus,
        frameSampler: HtmlSlideFrameSampler? = null,
        visionCritic: VisionPhysicsCriticClient? = null,
    ): ChatToolExecutionResult {
        if (emergencyStopBus.isKilled()) {
            return error("blocked_estop", VideoStoryboardPolicy.ERR_ESTOP, "当前处于急停状态，已中止分镜预检。")
        }
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val parsed = parseStoryboardRequest(args, assetRepository)
            ?: return error("invalid_arguments", VideoStoryboardPolicy.ERR_INVALID_SLIDES, "分镜参数格式无效，需要 title 与非空 slides 数组。")
        val validated = when (val v = VideoStoryboardPolicy.validate(parsed, allowedImageRoots)) {
            is VideoValidationResult.Valid -> v.request
            is VideoValidationResult.Rejected -> {
                val status = if (v.errorCode == VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET ||
                    v.errorCode == VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY
                ) "blocked_policy" else "invalid_arguments"
                return error(status, v.errorCode, v.message)
            }
        }
        val layoutReport = VideoLayoutInspector.inspect(validated)
        if (frameSampler == null) {
            return ok(layoutReport.toJsonMap())
        }
        val critique = VideoPreviewCritiqueOrchestrator.run(
            request = validated,
            frameSampler = frameSampler,
            visionCritic = visionCritic,
            isCancelled = { emergencyStopBus.isKilled() },
        )
        return ok(mergePreviewCritique(layoutReport, critique))
    }

    /**
     * Merges the 1-frame preview critique into the deterministic layout report, recomputing
     * `error_count` / `warning_count` / `passed` / `ready_to_render` / `quality_score` and
     * attaching the structured `visual_critique` summary for the text model to read.
     */
    private fun mergePreviewCritique(
        report: VideoLayoutReport,
        critique: VideoPreviewCritiqueSummary,
    ): Map<String, Any?> {
        val mergedIssues = report.issues + critique.extraIssues
        val errors = mergedIssues.count { it.severity == LayoutIssueSeverity.ERROR }
        val warnings = mergedIssues.count { it.severity == LayoutIssueSeverity.WARNING }
        val passed = errors == 0 && warnings <= 2
        val score = (100 - errors * 25 - warnings * 10).coerceIn(0, 100)
        val merged = linkedMapOf<String, Any?>()
        merged.putAll(report.toJsonMap())
        merged["ready_to_render"] = passed
        merged["passed"] = passed
        merged["quality_score"] = score
        merged["error_count"] = errors
        merged["warning_count"] = warnings
        merged["issues"] = mergedIssues.map(VideoLayoutIssue::toJsonMap)
        merged["summary"] = when {
            critique.extraIssues.isEmpty() -> report.summary
            passed -> "预检通过（$score 分，视觉自审追加 ${critique.extraIssues.size} 条提示），可按建议微调后再渲。"
            else -> "视觉自审发现问题（$score 分，$errors 错误 / $warnings 警告），请先按 issues[].suggestion 修订分镜或 HTML 后重新 preview_check。"
        }
        merged["visual_critique"] = critique.toJsonMap()
        return merged
    }

    private fun executeList(call: ChatToolCall, store: VideoStudioStore): ChatToolExecutionResult {
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val limit = jsonLong(args["limit"])?.toInt()?.coerceIn(1, 20) ?: 10
        val items = store.list(limit).map(::artifactSummaryMap)
        return ok(linkedMapOf("ok" to true, "count" to items.size, "videos" to items))
    }

    private fun executeStatus(call: ChatToolCall, store: VideoStudioStore): ChatToolExecutionResult {
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val videoId = (args["video_id"] as? String)?.trim().orEmpty()
        if (videoId.isEmpty()) return error("invalid_arguments", "MISSING_VIDEO_ID", "video_id 不能为空。")
        val found = store.get(videoId)
            ?: return error("not_found", "VIDEO_NOT_FOUND", "未找到视频：$videoId")
        return ok(linkedMapOf("ok" to true, "video" to artifactSummaryMap(found)))
    }

    private fun executeRender(
        call: ChatToolCall,
        context: ChatToolExecutionContext,
        store: VideoStudioStore,
        outputDir: File,
        renderer: VideoStoryboardRenderer,
        assetRepository: VideoAssetRepository?,
        allowedImageRoots: List<File>,
        cloudRegistry: CloudVideoProviderRegistry,
        emergencyStopBus: EmergencyStopBus,
        elderCareProvider: () -> Boolean,
        onVideoDelivered: (sessionId: String?, payload: VideoDeliveryCardPayload) -> Unit,
        onVideoProgress: (sessionId: String?, progress: VideoRenderProgress?) -> Unit = { _, _ -> },
    ): ChatToolExecutionResult {
        if (emergencyStopBus.isKilled()) {
            return error("blocked_estop", VideoStoryboardPolicy.ERR_ESTOP, "当前处于急停状态，已禁止生成视频。")
        }
        if (elderCareProvider()) {
            return error("blocked_elder_care", VideoStoryboardPolicy.ERR_ELDER_CARE, "关怀模式下已锁定视频工坊。")
        }
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")

        val parsed = parseStoryboardRequest(args, assetRepository)
            ?: return error("invalid_arguments", VideoStoryboardPolicy.ERR_INVALID_SLIDES, "分镜参数格式无效，需要 title 与非空 slides 数组。")

        val validated = when (val v = VideoStoryboardPolicy.validate(parsed, allowedImageRoots)) {
            is VideoValidationResult.Valid -> v.request
            is VideoValidationResult.Rejected -> {
                val status = if (v.errorCode == VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET ||
                    v.errorCode == VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY
                ) "blocked_policy" else "invalid_arguments"
                return error(status, v.errorCode, v.message)
            }
        }

        if (validated.engineMode == VideoEngineMode.CLOUD_BYOK) {
            val provider = cloudRegistry.resolveDefault()
            if (provider == null || !CloudVideoProviderRegistry.isAllowedCloudEndpoint(provider.endpointBaseUrl)) {
                val now = System.currentTimeMillis()
                val proposed = VideoRenderArtifact(
                    videoId = validated.videoId,
                    sessionId = context.sessionId,
                    title = validated.title,
                    status = VideoJobStatus.CLOUD_PROPOSED,
                    engineMode = VideoEngineMode.CLOUD_BYOK,
                    aspectRatio = validated.aspectRatio,
                    theme = validated.theme,
                    widthPx = validated.aspectRatio.widthPx,
                    heightPx = validated.aspectRatio.heightPx,
                    fps = validated.fps,
                    durationMs = validated.slides.sumOf { it.durationMs },
                    hasAudio = false,
                    fileSizeBytes = 0L,
                    mp4Path = null,
                    thumbnailPath = null,
                    sha256 = null,
                    errorCode = VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED,
                    errorMessage = "尚未配置 BYOK 云端视频服务，可改用 engine_mode=\"local_native\" 在手机离线生成。",
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                store.upsert(proposed)
                onVideoDelivered(context.sessionId, VideoDeliveryCardPayload.fromArtifact(proposed))
                return error("cloud_unconfigured", VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, proposed.errorMessage.orEmpty())
            }
            return when (val submission = provider.submit(validated)) {
                is CloudVideoSubmission.Accepted -> ok(
                    linkedMapOf(
                        "ok" to true,
                        "status" to "cloud_submitted",
                        "video_id" to validated.videoId,
                        "provider_id" to submission.providerId,
                        "remote_job_id" to submission.remoteJobId,
                    ),
                )
                is CloudVideoSubmission.Rejected -> error("cloud_rejected", submission.errorCode, submission.message)
            }
        }

        onVideoProgress(
            context.sessionId,
            VideoRenderProgress(
                videoId = validated.videoId,
                title = validated.title,
                aspectRatio = validated.aspectRatio,
                stage = VideoRenderStage.ASSETS,
                progress = 0.04f,
                currentSlide = 1,
                totalSlides = validated.slides.size,
                detail = "已创建渲染任务，准备素材…",
                startedAtMs = System.currentTimeMillis(),
            ),
        )
        val outcome = try {
            renderer.render(
                request = validated,
                sessionId = context.sessionId,
                outputDir = outputDir,
                isCancelled = { emergencyStopBus.isKilled() || !context.isCurrent() },
                onProgress = { progress -> onVideoProgress(context.sessionId, progress) },
            )
        } finally {
            onVideoProgress(context.sessionId, null)
        }
        return when (outcome) {
            is VideoRenderOutcome.Success -> {
                val saved = store.upsert(outcome.artifact)
                store.saveStoryboardJson(saved.videoId, VideoStoryboardCodec.encode(validated))
                val posterFile = File(outputDir, "${validated.videoId}_poster.png")
                if (posterFile.isFile && posterFile.length() > 0L) {
                    store.updatePosterPath(saved.videoId, posterFile.path)
                }
                onVideoDelivered(context.sessionId, VideoDeliveryCardPayload.fromArtifact(saved))
                ok(
                    linkedMapOf(
                        "ok" to true,
                        "status" to "ready",
                        "video" to artifactSummaryMap(saved),
                        "message" to "视频已生成并发送到聊天卡片，用户可直接播放或保存到相册。",
                    ),
                )
            }
            is VideoRenderOutcome.Failure -> {
                val now = System.currentTimeMillis()
                val failed = VideoRenderArtifact(
                    videoId = validated.videoId,
                    sessionId = context.sessionId,
                    title = validated.title,
                    status = outcome.status,
                    engineMode = validated.engineMode,
                    aspectRatio = validated.aspectRatio,
                    theme = validated.theme,
                    widthPx = validated.aspectRatio.widthPx,
                    heightPx = validated.aspectRatio.heightPx,
                    fps = validated.fps,
                    durationMs = validated.slides.sumOf { it.durationMs },
                    hasAudio = false,
                    fileSizeBytes = 0L,
                    mp4Path = null,
                    thumbnailPath = null,
                    sha256 = null,
                    errorCode = outcome.errorCode,
                    errorMessage = outcome.message,
                    createdAtMs = now,
                    updatedAtMs = now,
                )
                store.upsert(failed)
                onVideoDelivered(context.sessionId, VideoDeliveryCardPayload.fromArtifact(failed))
                error(outcome.status.name.lowercase(), outcome.errorCode, outcome.message)
            }
        }
    }

    private fun executeEditSlide(
        call: ChatToolCall,
        context: ChatToolExecutionContext,
        store: VideoStudioStore,
        outputDir: File,
        renderer: VideoStoryboardRenderer,
        allowedImageRoots: List<File>,
        emergencyStopBus: EmergencyStopBus,
        elderCareProvider: () -> Boolean,
        onVideoDelivered: (sessionId: String?, payload: VideoDeliveryCardPayload) -> Unit,
        onVideoProgress: (sessionId: String?, progress: VideoRenderProgress?) -> Unit = { _, _ -> },
    ): ChatToolExecutionResult {
        if (emergencyStopBus.isKilled()) {
            return error("blocked_estop", VideoStoryboardPolicy.ERR_ESTOP, "当前处于急停状态，已禁止修改视频。")
        }
        if (elderCareProvider()) {
            return error("blocked_elder_care", VideoStoryboardPolicy.ERR_ELDER_CARE, "关怀模式下已锁定视频工坊。")
        }
        val args = parseObject(call.arguments)
            ?: return error("invalid_arguments", "INVALID_JSON", "参数不是有效 JSON 对象。")
        val targetId = (args["video_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: store.list(1).firstOrNull()?.videoId
            ?: return error("not_found", "VIDEO_NOT_FOUND", "当前没有可修改的视频作品。")
        val rawJson = store.getStoryboardJson(targetId)
            ?: return error("not_found", "STORYBOARD_NOT_FOUND", "该视频未保存分镜源稿，无法局部修改。")
        var working = VideoStoryboardCodec.decode(rawJson)
            ?: return error("invalid_arguments", "CORRUPT_STORYBOARD", "分镜源稿已损坏，无法修改。")

        @Suppress("UNCHECKED_CAST")
        val patch = args["patch"] as? Map<String, Any?>
        val slideIndex = jsonLong(args["slide_index"])?.toInt()
            ?: jsonLong(args["slide_number"])?.toInt()?.minus(1)
        if (patch != null && patch.isNotEmpty()) {
            if (slideIndex == null || slideIndex !in working.slides.indices) {
                return error("invalid_arguments", "INVALID_SLIDE_INDEX", "请提供有效的 slide_number（1..${working.slides.size}）或 slide_index。")
            }
            working = VideoStoryboardCodec.patchSlide(working, slideIndex, patch)
                ?: return error("invalid_arguments", "PATCH_REJECTED", "局部修改内容不合法或包含敏感信息。")
        }

        (args["target_aspect_ratio"] as? String)?.let(VideoAspectRatio::parse)?.let { targetAspect ->
            working = VideoStoryboardCodec.reframe(working, targetAspect)
        }
        working = working.copy(
            videoId = newVideoId(),
            lookPreset = (args["look_preset"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: working.lookPreset,
            lightRig = (args["light_rig"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: working.lightRig,
            overlayFx = (args["overlay_fx"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: working.overlayFx,
            letterboxEnabled = args["letterbox_enabled"] as? Boolean ?: working.letterboxEnabled,
            voiceStyle = (args["voice_style"] as? String)?.let(VideoVoiceStyle::parse) ?: working.voiceStyle,
            bgmMood = (args["bgm_mood"] as? String)?.let(VideoBgmMood::parse) ?: working.bgmMood,
        )

        val validated = when (val v = VideoStoryboardPolicy.validate(working, allowedImageRoots)) {
            is VideoValidationResult.Valid -> v.request
            is VideoValidationResult.Rejected -> {
                val status = if (v.errorCode == VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET ||
                    v.errorCode == VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY
                ) "blocked_policy" else "invalid_arguments"
                return error(status, v.errorCode, v.message)
            }
        }
        onVideoProgress(
            context.sessionId,
            VideoRenderProgress(
                videoId = validated.videoId,
                title = validated.title,
                aspectRatio = validated.aspectRatio,
                stage = VideoRenderStage.ASSETS,
                progress = 0.04f,
                currentSlide = 1,
                totalSlides = validated.slides.size,
                detail = "已创建渲染任务，准备素材…",
                startedAtMs = System.currentTimeMillis(),
            ),
        )
        val outcome = try {
            renderer.render(
                request = validated,
                sessionId = context.sessionId,
                outputDir = outputDir,
                isCancelled = { emergencyStopBus.isKilled() || !context.isCurrent() },
                onProgress = { progress -> onVideoProgress(context.sessionId, progress) },
            )
        } finally {
            onVideoProgress(context.sessionId, null)
        }
        return when (outcome) {
            is VideoRenderOutcome.Success -> {
                val saved = store.upsert(outcome.artifact)
                store.saveStoryboardJson(saved.videoId, VideoStoryboardCodec.encode(validated))
                val posterFile = File(outputDir, "${validated.videoId}_poster.png")
                if (posterFile.isFile && posterFile.length() > 0L) {
                    store.updatePosterPath(saved.videoId, posterFile.path)
                }
                onVideoDelivered(context.sessionId, VideoDeliveryCardPayload.fromArtifact(saved))
                ok(
                    linkedMapOf(
                        "ok" to true,
                        "status" to "ready",
                        "source_video_id" to targetId,
                        "video" to artifactSummaryMap(saved),
                        "message" to "已按要求局部修改并重新生成视频卡片。",
                    ),
                )
            }
            is VideoRenderOutcome.Failure -> error(outcome.status.name.lowercase(), outcome.errorCode, outcome.message)
        }
    }

    private fun parseStoryboardRequest(
        args: Map<String, Any?>,
        assetRepository: VideoAssetRepository?,
    ): VideoStoryboardRequest? {
        val title = (args["title"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val rawSlides = args["slides"] as? List<*> ?: return null
        val aspect = VideoAspectRatio.parse(args["aspect_ratio"] as? String) ?: VideoAspectRatio.PORTRAIT_9_16
        val theme = VideoVisualTheme.parse(args["theme"] as? String) ?: VideoVisualTheme.WARM_DARK
        val fps = jsonLong(args["fps"])?.toInt() ?: VideoStoryboardPolicy.DEFAULT_FPS
        val enableNarration = args["enable_narration"] as? Boolean ?: true
        val engineMode = VideoEngineMode.parse(args["engine_mode"] as? String) ?: return null
        val localOnly = args["local_only"] as? Boolean ?: false
        val bgmMood = VideoBgmMood.parse(args["bgm_mood"] as? String)
        val voiceStyle = VideoVoiceStyle.parse(args["voice_style"] as? String)
        val bgmAssetPath = (args["bgm_asset_path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val lookPreset = (args["look_preset"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: CinematicLookPreset.ABEL_WARM_FILM.wireName
        val lightRig = (args["light_rig"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: CinematicLightRig.STUDIO_RIM.wireName
        val overlayFx = (args["overlay_fx"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: VideoOverlayFx.NONE.wireName
        val letterboxEnabled = args["letterbox_enabled"] as? Boolean ?: false
        val jCutEnabled = args["j_cut_enabled"] as? Boolean ?: true

        val slides = rawSlides.mapNotNull { entry ->
            val map = entry as? Map<*, *> ?: return@mapNotNull null
            val sTitle = (map["title"] as? String)?.trim().orEmpty()
            val sBody = (map["body"] as? String)?.trim().orEmpty()
            val bullets = (map["bullets"] as? List<*>)?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
            val narration = (map["narration"] as? String)?.trim().orEmpty()
            val assetId = (map["asset_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val assetMeta = assetId?.let { assetRepository?.get(it) }
            val imagePath = (map["image_path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (assetMeta?.mediaKind == AssetMediaKind.VIDEO_CLIP) null else assetId?.let { assetRepository?.resolveAssetPath(it) }
            val videoClipPath = (map["video_clip_path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: if (assetMeta?.mediaKind == AssetMediaKind.VIDEO_CLIP) assetMeta.filePath else null
            val videoPrompt = (map["video_prompt"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val trimStartMs = jsonLong(map["trim_start_ms"])?.coerceAtLeast(0L) ?: 0L
            val trimEndMs = jsonLong(map["trim_end_ms"])?.coerceAtLeast(0L) ?: 0L
            val visualPrompt = (map["visual_prompt"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val transition = VideoTransitionKind.parse(map["transition"] as? String)
            val camera = parseCamera(map["camera"] as? Map<*, *>)
            val heroValue = (map["hero_value"] as? String)?.trim().orEmpty()
            val heroNumber = jsonDouble(map["hero_number"])
            val heroUnit = (map["hero_unit"] as? String)?.trim().orEmpty()
            val metrics = parseMetrics(map["metrics"] as? List<*>)
            val compareLeft = parseCompareSide(map["compare_left"] as? Map<*, *>, assetRepository)
            val compareRight = parseCompareSide(map["compare_right"] as? Map<*, *>, assetRepository)
            val motionLayers = parseMotionLayers(map["motion_layers"] as? List<*>)
            val htmlTemplateId = (map["html_template_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val htmlContent = (map["html_content"] as? String ?: map["html"] as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: htmlTemplateId?.let(HtmlSceneTemplates::templateById)
            val layout = VideoSlideLayout.parse(map["layout"] as? String)
                ?: when {
                    videoClipPath != null || videoPrompt != null -> VideoSlideLayout.VIDEO_CLIP
                    htmlContent != null -> VideoSlideLayout.HTML_CANVAS
                    motionLayers.isNotEmpty() && bullets.isEmpty() -> VideoSlideLayout.VECTOR_CANVAS
                    metrics.isNotEmpty() -> VideoSlideLayout.BAR_CHART
                    compareLeft != null || compareRight != null -> VideoSlideLayout.COMPARE_SPLIT
                    heroNumber != null || heroValue.isNotEmpty() -> VideoSlideLayout.KPI_HERO
                    bullets.isNotEmpty() -> VideoSlideLayout.BULLETS
                    else -> VideoSlideLayout.TITLE
                }
            val durationMs = jsonLong(map["duration_ms"]) ?: VideoStoryboardPolicy.DEFAULT_SLIDE_DURATION_MS
            VideoSlideSpec(
                layout = layout,
                title = sTitle,
                body = sBody,
                bullets = bullets,
                narration = narration,
                imagePath = imagePath,
                durationMs = durationMs,
                assetId = assetId,
                visualPrompt = visualPrompt,
                transition = transition,
                camera = camera,
                heroValue = heroValue,
                heroNumber = heroNumber,
                heroUnit = heroUnit,
                metrics = metrics,
                compareLeft = compareLeft,
                compareRight = compareRight,
                motionLayers = motionLayers,
                htmlContent = htmlContent,
                videoPrompt = videoPrompt,
                videoClipPath = videoClipPath,
                trimStartMs = trimStartMs,
                trimEndMs = trimEndMs,
                lightRig = (map["light_rig"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                lookPreset = (map["look_preset"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                overlayFx = (map["overlay_fx"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                titleFx = (map["title_fx"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                letterbox = map["letterbox"] as? Boolean,
                htmlTemplateId = htmlTemplateId,
            )
        }
        return VideoStoryboardRequest(
            videoId = newVideoId(),
            title = title,
            aspectRatio = aspect,
            theme = theme,
            fps = fps,
            enableNarration = enableNarration,
            engineMode = engineMode,
            localOnly = localOnly,
            slides = slides,
            bgmMood = bgmMood,
            bgmAssetPath = bgmAssetPath,
            voiceStyle = voiceStyle,
            lookPreset = lookPreset,
            lightRig = lightRig,
            overlayFx = overlayFx,
            letterboxEnabled = letterboxEnabled,
            jCutEnabled = jCutEnabled,
        )
    }

    private fun parseCamera(raw: Map<*, *>?): SceneCameraRig {
        if (raw == null) return SceneCameraRig()
        return SceneCameraRig(
            zoomFrom = jsonDouble(raw["zoom_from"])?.toFloat() ?: 1.0f,
            zoomTo = jsonDouble(raw["zoom_to"])?.toFloat() ?: 1.04f,
            panXFrom = jsonDouble(raw["pan_x_from"])?.toFloat() ?: 0f,
            panXTo = jsonDouble(raw["pan_x_to"])?.toFloat() ?: 0f,
            panYFrom = jsonDouble(raw["pan_y_from"])?.toFloat() ?: 0f,
            panYTo = jsonDouble(raw["pan_y_to"])?.toFloat() ?: 0f,
            shotPreset = (raw["shot_preset"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
        )
    }

    private fun parseMetrics(raw: List<*>?): List<VideoMetricItem> =
        raw.orEmpty().mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val label = (m["label"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val value = jsonDouble(m["value"]) ?: return@mapNotNull null
            VideoMetricItem(
                label = label,
                value = value,
                displayText = (m["display_text"] as? String)?.trim().orEmpty(),
                unit = (m["unit"] as? String)?.trim().orEmpty(),
            )
        }

    private fun parseCompareSide(raw: Map<*, *>?, assetRepository: VideoAssetRepository?): VideoCompareSide? {
        if (raw == null) return null
        val heading = (raw["heading"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val points = (raw["points"] as? List<*>)?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.orEmpty()
        val assetId = (raw["asset_id"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val img = (raw["image_path"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            ?: assetId?.let { assetRepository?.resolveAssetPath(it) }
        return VideoCompareSide(
            heading = heading,
            points = points,
            highlight = raw["highlight"] as? Boolean ?: false,
            imagePath = img,
        )
    }

    private fun parseMotionLayers(raw: List<*>?): List<MotionLayer> =
        raw.orEmpty().mapNotNull { entry ->
            val m = entry as? Map<*, *> ?: return@mapNotNull null
            val kind = MotionLayerKind.parse(m["kind"] as? String) ?: return@mapNotNull null
            val fx = jsonDouble(m["from_x"])?.toFloat() ?: jsonDouble(m["x"])?.toFloat() ?: 500f
            val tx = jsonDouble(m["to_x"])?.toFloat() ?: fx
            val fy = jsonDouble(m["from_y"])?.toFloat() ?: jsonDouble(m["y"])?.toFloat() ?: 500f
            val ty = jsonDouble(m["to_y"])?.toFloat() ?: fy
            MotionLayer(
                kind = kind,
                pathData = (m["path_data"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                text = (m["text"] as? String)?.trim()?.takeIf { it.isNotEmpty() },
                fromX = fx,
                toX = tx,
                fromY = fy,
                toY = ty,
                w = jsonDouble(m["w"])?.toFloat() ?: 240f,
                h = jsonDouble(m["h"])?.toFloat() ?: 120f,
                fontSizeSp = jsonDouble(m["font_size_sp"])?.toFloat() ?: 38f,
                bold = m["bold"] as? Boolean ?: true,
                strokeWidth = jsonDouble(m["stroke_width"])?.toFloat() ?: 6f,
                filled = m["filled"] as? Boolean ?: false,
                colorRole = MotionColorRole.parse(m["color_role"] as? String),
                enterAt = jsonDouble(m["enter_at"])?.toFloat() ?: 0.05f,
                duration = jsonDouble(m["duration"])?.toFloat() ?: 0.45f,
                fromScale = jsonDouble(m["from_scale"])?.toFloat() ?: 0.92f,
                toScale = jsonDouble(m["to_scale"])?.toFloat() ?: 1.0f,
                fromAlpha = jsonDouble(m["from_alpha"])?.toFloat() ?: 0f,
                toAlpha = jsonDouble(m["to_alpha"])?.toFloat() ?: 1.0f,
                fromRotationDeg = jsonDouble(m["from_rotation_deg"])?.toFloat() ?: 0f,
                toRotationDeg = jsonDouble(m["to_rotation_deg"])?.toFloat() ?: 0f,
                easing = MotionEasing.parse(m["easing"] as? String),
                animateStroke = m["animate_stroke"] as? Boolean ?: true,
                progressTo = jsonDouble(m["progress_to"])?.toFloat() ?: 0.85f,
                countFrom = jsonDouble(m["count_from"]),
                countTo = jsonDouble(m["count_to"]),
                countSuffix = (m["count_suffix"] as? String)?.trim().orEmpty(),
                loopFloatAmp = jsonDouble(m["loop_float_amp"])?.toFloat() ?: 0f,
            )
        }

    private fun artifactSummaryMap(a: VideoRenderArtifact): Map<String, Any?> = linkedMapOf(
        "video_id" to a.videoId,
        "title" to a.title,
        "status" to a.status.name,
        "engine_mode" to a.engineMode.wireName,
        "aspect_ratio" to a.aspectRatio.name,
        "resolution" to "${a.widthPx}x${a.heightPx}",
        "duration_ms" to a.durationMs,
        "duration_label" to VideoFormatters.formatDuration(a.durationMs),
        "has_audio" to a.hasAudio,
        "file_size_bytes" to a.fileSizeBytes,
        "sha256" to a.sha256,
        "mp4_path" to a.mp4Path,
        "error_code" to a.errorCode,
    )

    private fun parseObject(raw: String): Map<String, Any?>? = runCatching { JSON.parseObject(raw) }.getOrNull()

    private fun jsonLong(raw: Any?): Long? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asLongOrNull()
        is Number -> raw.toLong()
        else -> null
    }

    private fun jsonDouble(raw: Any?): Double? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asDoubleOrNull()
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        else -> null
    }

    private fun ok(body: Map<String, Any?>): ChatToolExecutionResult.Immediate =
        ChatToolExecutionResult.Immediate("ok", StrictJsonCodec.encode(body))

    private fun error(status: String, code: String, message: String): ChatToolExecutionResult.Immediate =
        ChatToolExecutionResult.Immediate(
            status,
            StrictJsonCodec.encode(linkedMapOf("ok" to false, "error_code" to code, "message" to message)),
        )
}
