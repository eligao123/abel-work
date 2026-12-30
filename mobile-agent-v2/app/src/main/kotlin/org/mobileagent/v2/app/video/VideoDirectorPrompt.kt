package org.mobileagent.v2.app.video

import java.util.Locale

/**
 * Editorial styles for Abel's warm eye-care magazine storyboard videos.
 * All styles stay strictly inside Abel's warm palette family (WARM_DARK / WARM_PAPER / AMBER_STUDIO).
 */
enum class VideoDirectorStyle(
    val wireName: String,
    val labelZh: String,
    val recommendedTheme: VideoVisualTheme,
) {
    EXPLAINER("explainer", "知识科普", VideoVisualTheme.WARM_PAPER),
    DATA_RECAP("data_recap", "数据复盘", VideoVisualTheme.WARM_DARK),
    COMPARISON("comparison", "方案对比", VideoVisualTheme.WARM_DARK),
    STORY("story", "温暖叙事", VideoVisualTheme.AMBER_STUDIO),
    TUTORIAL("tutorial", "操作教程", VideoVisualTheme.WARM_PAPER);

    companion object {
        fun parse(raw: String?): VideoDirectorStyle = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "explainer", "科普", "讲解", "knowledge" -> EXPLAINER
            "data_recap", "recap", "report", "数据", "复盘", "总结", "周报" -> DATA_RECAP
            "comparison", "compare", "对比", "评测", "选择" -> COMPARISON
            "story", "narrative", "故事", "叙事", "情感" -> STORY
            "tutorial", "howto", "guide", "教程", "步骤", "教学" -> TUTORIAL
            else -> EXPLAINER
        }
    }
}

/**
 * On-demand pre-prompt director guide for text models.
 * Keeps the main chat system prompt prefix completely untouched (0% KV prefix-cache regression)
 * while equipping the model with concise, high-signal magazine storyboard rules and a verified
 * few-shot JSON example before it drafts and inspects a video.
 */
object VideoDirectorPrompt {
    const val MAX_TITLE_CJK = 10
    const val MAX_BODY_CJK = 24
    const val MAX_BULLETS = 3
    const val MAX_BULLET_CJK = 14
    const val TARGET_CHARS_PER_SEC = 4.5
    const val SUBTITLE_CHUNK_RANGE = "8..14"

    /**
     * 5 hard real-world physics & spatial constraints for any depicted scene (especially
     * HTML_CANVAS illustration). Also consumed verbatim by the single-frame vision critic prompt.
     */
    val PHYSICS_WORLD_RULES: List<String> = listOf(
        "① 支撑与接触（support_contact）：骑乘、坐立、手持物体必须画齐真实支撑件——立管上方画出坐垫（saddle）与坐杆（seatpost）金属夹头，手或翼尖牢牢握住车把（handlebar）把套，脚掌贴合踏板；严禁悬空、严禁高速骑行时脱把。",
        "② 严格前后遮挡（z_order_occlusion）：严格按 5 层顺序分层绘制——层1 背景（天空/大气雾层/海岬/海面/岛屿）→ 层2 远侧肢体/曲柄/踏板（色阶稍暗表现景深）→ 层3 完整车架/牙盘/链条/坐垫坐杆/前叉车把/车轮 → 层4 近侧曲柄/踏板/肢体 → 层5 贴地接触阴影；严禁远侧肢体穿模画在车架前方。",
        "③ 地景锚定与接触阴影（ground_anchoring）：树木、灯塔、建筑根部必须落在陆地或岛屿轮廓内，严禁长在海面或悬空；着地车轮与脚底必须带柔和贴地接触阴影（contact shadow）紧贴轮胎触地点正下方，严禁漂浮错位圆影。",
        "④ 解剖与机械连接连续性（anatomy_joints）：头、颈、喙、喉囊、围巾与四肢必须自然衔接在躯干与下颌骨上，围巾随风从颈后飘出不穿体、不横穿翅膀；冲刺态收拢下颌与喉囊保持流线空气动力姿态，关节弯折柔和自然。",
        "⑤ 运动与力学一致（motion_consistency）：车轮角速度、踏板相位、路面滚动位移（wheelR * omega * tSec）与风向飘动必须同源驱动，踏频与轮速匹配、零打滑。",
    )

    val DIRECTOR_RULES: List<String> = listOf(
        "三轨美学混排：科技景深（KPI_HERO 右侧破版大字水印 + 紧凑字距大数字、BAR_CHART 等宽序号 + 发光渐变柱、VECTOR_CANVAS 暗底柔光矢量）、瑞士杂志（暖典藏纸/深曜石高反差伴生色板自动落在 QUOTE 与奇数位 TIMELINE_STEPS，多幕≥3 且无全屏照片时触发）、电影感镜头（IMAGE_CAPTION 满画幅 Ken Burns + 无框下三分之一字幕）。",
        "去模板化自由构图：优先交错使用 KPI_HERO、TIMELINE_STEPS、BAR_CHART、COMPARE_SPLIT、VECTOR_CANVAS 与 QUOTE，告别连续固定方框 PPT；第 1 幕直接抛核心数字或结论，末幕用衬线大引号 QUOTE 收束。",
        "脆爽切镜节奏：优先用 WIPE_UP（幕布拉升）与 PUSH_LEFT（杂志翻页）制造明暗反差切镜；SLIDE_UP / ZOOM_DISSOLVE 为辅，CROSSFADE 仅用于同色系过渡，避免全片只用柔和淡化。",
        "禁用套话开场：禁止使用“大家好”“今天我来介绍”“欢迎来到”“hello everyone”等寒暄式开头。",
        "视听分离少字红线：画面只放视觉锚点（标题≤10字、正文≤24字、要点≤3条且每条≤14字），完整解释放进 narration 口播。",
        "短句口播断句：narration 按 8–14 字加逗号/句号（约 4.5 字/秒），禁读 URL、Markdown 或代码符号，搭配 bgm_mood 与 voice_style 营造自然讲述感。",
        "真数据与素材优先：涉及个人记忆、看板或量化数据时先调只读工具拿真实数字并设 local_only=true；用户已导入照片时先调 video_studio_list_assets 用 asset_id 编排 Ken Burns 运镜，在线非私有场景可填 visual_prompt 按需生图。",
        "V4 网页画布：需要纯 Kotlin 固定版式做不出的程序化自由动效时，可使用 HTML_CANVAS + html_content（≤64KB、零网络外链、无纯黑白），必须确定性实现 window.__renderAt(tSec, progress, w, h) 且禁止依赖 requestAnimationFrame 时钟；也可传 html_template_id 复用内置模板。自带场景光影的 HTML_CANVAS 幕须优先使用多层大气透视天空渐变、平滑有机三次/二次贝塞尔曲线（cubic-bezier / quadratic）塑造远山、海岸线、云层与浪花，并叠加柔和景深雾层与自然倒影；严禁尖锐等腰三角形简笔山峰、规则直线假水波与生硬贴片太阳。自发光 HTML_CANVAS 默认不叠加全局 light_rig / overlay_fx / letterbox，如需叠加请在单幕显式声明。",
        "电影级统一影调、布光与实拍混剪：用 look_preset / light_rig / overlay_fx / letterbox_enabled 锁定全片电影感；已导入的实拍短视频或在线非私有场景可用 VIDEO_CLIP（asset_id 或 video_prompt，严禁含凭证），用户微调单幕或改画幅时调用 video_studio_edit_slide。",
        "先体检再出片：起草分镜后必须先调用 video_studio_preview_check；调用后必须逐条阅读返回的 visual_critique 字段（sampled_slides / reports / issues / pixel_health），若发现 BLANK_OR_FLAT 空白帧、物理穿模、缺支撑（坐垫/坐杆/握把/踏板）、地景悬空或遮挡错位，先按 suggestion 修订分镜或 HTML_CANVAS 并重新 preview_check，确认无 ERROR 后再调用 video_studio_render。",
    )

    val WORKFLOW_STEPS: List<String> = listOf(
        "1. 若涉及个人/实时数据，先调用对应只读工具获取真实数字与结论",
        "2. 按 director_rules 与 physics_world_rules 起草 3–6 页三轨美学分镜 JSON（科技景深 + 瑞士杂志反差 + 电影感无框字幕）",
        "3. 调用 video_studio_preview_check 做排版与节奏体检；必须阅读返回的 visual_critique 字段，出现 BLANK_OR_FLAT / 物理穿模 / 缺支撑 / 遮挡错位时先修订分镜或 HTML_CANVAS 再重新体检",
        "4. 自审通过（ready_to_render=true 且 visual_critique 无 ERROR）后调用 video_studio_render 输出 MP4 视频卡片",
    )

    fun buildGuide(
        style: VideoDirectorStyle = VideoDirectorStyle.EXPLAINER,
        aspectRatio: VideoAspectRatio = VideoAspectRatio.PORTRAIT_9_16,
    ): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "style" to style.wireName,
        "style_label" to style.labelZh,
        "aspect_ratio" to aspectRatio.name,
        "recommended_theme" to style.recommendedTheme.name,
        "aesthetic_direction" to "Abel 三轨美学：科技景深 + 瑞士杂志明暗反差 + 电影感无框字幕（WARM_DARK / WARM_PAPER / AMBER_STUDIO；深色用暖曜石，浅色用暖典藏纸，亮字用暖象牙白，禁用纯黑纯白）",
        "recommended_fps" to VideoStoryboardPolicy.DEFAULT_FPS,
        "recommended_bgm_mood" to when (style) {
            VideoDirectorStyle.DATA_RECAP, VideoDirectorStyle.COMPARISON -> VideoBgmMood.TECH_PULSE.wireName
            VideoDirectorStyle.STORY -> VideoBgmMood.WARM_PIANO.wireName
            else -> VideoBgmMood.LOFI_RHODES.wireName
        },
        "available_layouts" to listOf("KPI_HERO", "VECTOR_CANVAS", "BAR_CHART", "COMPARE_SPLIT", "TIMELINE_STEPS", "IMAGE_CAPTION", "TITLE", "BULLETS", "QUOTE", "HTML_CANVAS", "VIDEO_CLIP"),
        "available_transitions" to listOf("WIPE_UP", "PUSH_LEFT", "WARM_FLASH", "WHIP_ZOOM", "LIGHT_LEAK_CUT", "SHUTTER_WIPE", "CROSSFADE", "SLIDE_UP", "ZOOM_DISSOLVE"),
        "available_light_rigs" to CinematicLightRig.all.map { it.wireName },
        "available_looks" to CinematicLookPreset.entries.map { it.wireName },
        "available_camera_shots" to CameraShotPreset.entries.map { it.wireName },
        "available_overlay_fx" to VideoOverlayFx.entries.map { it.wireName },
        "available_title_fx" to VideoTitleFx.entries.map { it.wireName },
        "available_html_templates" to HtmlSceneTemplates.ALL_TEMPLATE_IDS,
        "available_bgm_moods" to VideoBgmMood.entries.map { it.wireName },
        "available_voice_styles" to VideoVoiceStyle.entries.map { it.wireName },
        "motion_layer_canvas_spec" to "0..1000 归一化坐标系；kind 支持 SVG_PATH(PathMeasure手绘描边,M/L/C/Q/Z≤64指令), TEXT(支持 count_from/count_to 滚动数字), RING_PROGRESS, CIRCLE, ROUND_RECT, LINE, BADGE；color_role 仅限 ACCENT/TEXT_PRIMARY/TEXT_SECONDARY/SURFACE/SURFACE_ALT/BORDER。",
        "html_canvas_spec" to "layout=HTML_CANVAS 时可传 html_content（UTF-8 ≤ 65536 字节）；必须定义确定性入口 window.__renderAt(tSec, progress, w, h)，仅用传入参数计算每一帧，禁止依赖 requestAnimationFrame 时钟或随机时间；严禁网络请求、外链脚本/样式/图片、iframe/object、storage/eval；画面满画幅输出（暖曜石 #0E0D0C / 暖陶土 #E48462 / 象牙 #F8F4EE），禁止纯黑纯白。自带场景光影的 HTML_CANVAS 幕优先使用多层大气透视天空渐变、平滑有机三次/二次贝塞尔曲线（cubic-bezier / quadratic）塑造远山、海岸线、云层与浪花，配合柔和景深雾层与自然倒影；严禁尖锐等腰三角形简笔山峰、规则直线假水波与生硬贴片太阳。自发光 HTML_CANVAS 默认不叠加全局 light_rig / overlay_fx / letterbox，仅单幕显式声明时生效。同时必须遵守 physics_world_rules：画齐坐垫+坐杆、握把、踏板等真实支撑件；按「背景 → 远侧肢体/曲柄/踏板 → 完整车架/牙盘/链条 → 近侧曲柄/踏板/肢体 → 贴地接触阴影」5 层 Z-Order 绘制；树/灯塔/建筑根部锚定陆地；角色关节与喉囊围巾自然衔接；运动同源零打滑。调用 video_studio_preview_check 后必须阅读返回的 visual_critique 字段：发现 BLANK_OR_FLAT、物理穿模、缺支撑或遮挡错位时先修订 HTML 再调用 video_studio_render。",
        "physics_world_rules" to PHYSICS_WORLD_RULES,
        "director_rules" to DIRECTOR_RULES,
        "typography_budgets" to linkedMapOf(
            "max_title_cjk" to MAX_TITLE_CJK,
            "max_body_cjk" to MAX_BODY_CJK,
            "max_bullets" to MAX_BULLETS,
            "max_bullet_cjk" to MAX_BULLET_CJK,
            "target_chars_per_sec" to TARGET_CHARS_PER_SEC,
            "subtitle_chunk_chars" to SUBTITLE_CHUNK_RANGE,
        ),
        "workflow_steps" to WORKFLOW_STEPS,
        "example_storyboard" to exampleStoryboardMap(style, aspectRatio),
    )

    /** JSON-ready alias kept alongside [buildGuide] for callers that read the guide as a JSON payload. */
    fun buildGuideJson(
        style: VideoDirectorStyle = VideoDirectorStyle.EXPLAINER,
        aspectRatio: VideoAspectRatio = VideoAspectRatio.PORTRAIT_9_16,
    ): Map<String, Any?> = buildGuide(style, aspectRatio)

    fun exampleStoryboardRequest(
        style: VideoDirectorStyle,
        aspectRatio: VideoAspectRatio,
        videoId: String = "vid_example_${style.wireName}",
    ): VideoStoryboardRequest {
        val slides = when (style) {
            VideoDirectorStyle.EXPLAINER -> listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.KPI_HERO,
                    title = "缓存省成本",
                    heroNumber = 80.0,
                    heroUnit = "%",
                    body = "为什么前缀稳定比换模型更关键",
                    narration = "同样任务差五倍费用，关键不在模型，而在前缀有没有对齐。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.CROSSFADE,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.TIMELINE_STEPS,
                    title = "三个关键习惯",
                    bullets = listOf(
                        "固定系统规则放最前",
                        "动态时间挪到最末",
                        "工具指南按需懒加载",
                    ),
                    narration = "固定规则放最前，时间信息放最末，低频指南按需再拉取。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.WIPE_UP,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.QUOTE,
                    title = "前缀架构原则",
                    body = "稳定前缀，是长对话最便宜的提速器。",
                    narration = "记住这一句，稳定前缀，是长对话最便宜的提速器。",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.PUSH_LEFT,
                ),
            )
            VideoDirectorStyle.DATA_RECAP -> listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.KPI_HERO,
                    title = "本周效率跃升",
                    heroNumber = 36.0,
                    heroUnit = "%",
                    body = "三项真实指标 · 暖暗杂志周报",
                    narration = "本周三项核心指标同时达标，先看最关键的一组变化。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.CROSSFADE,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.BAR_CHART,
                    title = "核心产出明细",
                    body = "测试通过率与响应效率",
                    metrics = listOf(
                        VideoMetricItem("测试通过率", 100.0, "100", "%"),
                        VideoMetricItem("响应提速", 30.0, "30", "%"),
                        VideoMetricItem("离线兜底", 92.0, "92", "%"),
                    ),
                    narration = "单测全绿零失败，响应更快三成，断网也能稳住基础问答。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.WIPE_UP,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.QUOTE,
                    title = "下周重点",
                    body = "把稳态流程自动化，腾出时间打磨质感。",
                    narration = "下周把稳态流程自动化，腾出精力继续打磨体验质感。",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.PUSH_LEFT,
                ),
            )
            VideoDirectorStyle.COMPARISON -> listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.KPI_HERO,
                    title = "端侧还是云端",
                    heroNumber = 90.0,
                    heroUnit = "%",
                    body = "九成讲解用端侧 · 离线零花费",
                    narration = "同样做一条短视频，端侧和云端到底该怎么选？",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.CROSSFADE,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.COMPARE_SPLIT,
                    title = "核心维度对比",
                    compareLeft = VideoCompareSide(
                        heading = "云端方案",
                        points = listOf("隐私需出机", "按次计费"),
                    ),
                    compareRight = VideoCompareSide(
                        heading = "端侧方案",
                        points = listOf("数据绝不出机", "离线零花费"),
                        highlight = true,
                    ),
                    narration = "隐私优先选端侧，中文绝不乱码，日常讲解几乎零花费。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.WIPE_UP,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.QUOTE,
                    title = "选型建议",
                    body = "九成讲解用端侧，写实镜头按需接云端。",
                    narration = "九成讲解用端侧，只有写实镜头，才按需接入云端。",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.PUSH_LEFT,
                ),
            )
            VideoDirectorStyle.STORY -> listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.TITLE,
                    title = "留住今天的光",
                    body = "把零散想法折成温暖的三十秒",
                    narration = "每天最容易溜走的，不是时间，而是刚刚闪过的那个念头。",
                    durationMs = 5_800L,
                    transition = VideoTransitionKind.CROSSFADE,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.TIMELINE_STEPS,
                    title = "今晚记下三件事",
                    bullets = listOf(
                        "一个让你微笑的瞬间",
                        "一件刚啃下的硬骨头",
                        "明天最想先做的事",
                    ),
                    narration = "睡前记下三件事，一个小瞬间，一个突破，和一个明天的起点。",
                    durationMs = 6_000L,
                    transition = VideoTransitionKind.WIPE_UP,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.QUOTE,
                    title = "晚安札记",
                    body = "慢一点记录，生活会更有轮廓。",
                    narration = "慢一点记录，普通的日子，也会渐渐长出清晰的轮廓。",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.PUSH_LEFT,
                ),
            )
            VideoDirectorStyle.TUTORIAL -> listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.KPI_HERO,
                    title = "三步做好视频",
                    heroNumber = 3.0,
                    heroUnit = "步",
                    body = "暖色护眼杂志风 · 离线原生直出",
                    narration = "只要三步，就能在手机上离线做好一条干净的讲解视频。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.CROSSFADE,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.TIMELINE_STEPS,
                    title = "标准操作流程",
                    bullets = listOf(
                        "确定主题与比例",
                        "体检压缩每页文字",
                        "合成并保存相册",
                    ),
                    narration = "先定主题和比例，再体检压缩文字，最后一键合成存相册。",
                    durationMs = 5_600L,
                    transition = VideoTransitionKind.WIPE_UP,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.QUOTE,
                    title = "小贴士",
                    body = "先少字后配音，节奏自然翻倍。",
                    narration = "记住先少字后配音，整条视频的节奏感，会立刻翻倍。",
                    durationMs = 5_200L,
                    transition = VideoTransitionKind.PUSH_LEFT,
                ),
            )
        }
        val title = when (style) {
            VideoDirectorStyle.EXPLAINER -> "缓存省成本指南"
            VideoDirectorStyle.DATA_RECAP -> "本周效率复盘"
            VideoDirectorStyle.COMPARISON -> "端侧云端对比"
            VideoDirectorStyle.STORY -> "暖光晚安札记"
            VideoDirectorStyle.TUTORIAL -> "三步做短视频"
        }
        return VideoStoryboardRequest(
            videoId = videoId,
            title = title,
            aspectRatio = aspectRatio,
            theme = style.recommendedTheme,
            fps = VideoStoryboardPolicy.DEFAULT_FPS,
            enableNarration = true,
            engineMode = VideoEngineMode.LOCAL_NATIVE,
            localOnly = true,
            slides = slides,
        )
    }

    private fun exampleStoryboardMap(
        style: VideoDirectorStyle,
        aspectRatio: VideoAspectRatio,
    ): Map<String, Any?> {
        val req = exampleStoryboardRequest(style, aspectRatio)
        return linkedMapOf(
            "title" to req.title,
            "aspect_ratio" to req.aspectRatio.name,
            "theme" to req.theme.name,
            "fps" to req.fps,
            "enable_narration" to req.enableNarration,
            "engine_mode" to req.engineMode.wireName,
            "local_only" to req.localOnly,
            "slides" to req.slides.map { slide ->
                linkedMapOf<String, Any?>().apply {
                    put("layout", slide.layout.name)
                    put("title", slide.title)
                    slide.htmlContent?.let { put("html_content", it) }
                    if (slide.body.isNotEmpty()) put("body", slide.body)
                    if (slide.bullets.isNotEmpty()) put("bullets", slide.bullets)
                    if (slide.heroNumber != null) put("hero_number", slide.heroNumber)
                    if (slide.heroValue.isNotEmpty()) put("hero_value", slide.heroValue)
                    if (slide.heroUnit.isNotEmpty()) put("hero_unit", slide.heroUnit)
                    if (slide.metrics.isNotEmpty()) {
                        put("metrics", slide.metrics.map { metric ->
                            linkedMapOf(
                                "label" to metric.label,
                                "value" to metric.value,
                                "display_text" to metric.displayText,
                                "unit" to metric.unit,
                            )
                        })
                    }
                    slide.compareLeft?.let { side ->
                        put("compare_left", compareSideMap(side))
                    }
                    slide.compareRight?.let { side ->
                        put("compare_right", compareSideMap(side))
                    }
                    if (slide.narration.isNotEmpty()) put("narration", slide.narration)
                    put("transition", slide.transition.name)
                    put("duration_ms", slide.durationMs)
                }
            },
        )
    }

    private fun compareSideMap(side: VideoCompareSide): Map<String, Any?> = linkedMapOf(
        "heading" to side.heading,
        "points" to side.points,
        "highlight" to side.highlight,
    )
}
