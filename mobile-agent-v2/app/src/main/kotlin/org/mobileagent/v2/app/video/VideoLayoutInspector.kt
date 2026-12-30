package org.mobileagent.v2.app.video

import kotlin.math.ceil
import kotlin.math.roundToInt

enum class LayoutIssueSeverity {
    ERROR,
    WARNING,
}

data class VideoLayoutIssue(
    val slideIndex: Int?,
    val severity: LayoutIssueSeverity,
    val code: String,
    val message: String,
    val suggestion: String,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "slide_index" to slideIndex,
        "severity" to severity.name,
        "code" to code,
        "message" to message,
        "suggestion" to suggestion,
    )
}

data class SlideTelemetry(
    val slideIndex: Int,
    val layout: String,
    val titleWidthUnits: Int,
    val bodyChars: Int,
    val bulletCount: Int,
    val estimatedSpeechMs: Long,
    val requestedDurationMs: Long,
    val subtitleChunkCount: Int,
    val visualDensityScore: Double,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "slide_index" to slideIndex,
        "layout" to layout,
        "title_width_units" to titleWidthUnits,
        "body_chars" to bodyChars,
        "bullet_count" to bulletCount,
        "estimated_speech_ms" to estimatedSpeechMs,
        "requested_duration_ms" to requestedDurationMs,
        "subtitle_chunk_count" to subtitleChunkCount,
        "visual_density_score" to ((visualDensityScore * 100.0).roundToInt() / 100.0),
    )
}

data class VideoLayoutReport(
    val readyToRender: Boolean,
    val qualityScore: Int,
    val estimatedTotalDurationMs: Long,
    val slideTelemetry: List<SlideTelemetry>,
    val issues: List<VideoLayoutIssue>,
    val summary: String,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "ok" to true,
        "ready_to_render" to readyToRender,
        "quality_score" to qualityScore,
        "estimated_total_duration_ms" to estimatedTotalDurationMs,
        "slide_count" to slideTelemetry.size,
        "error_count" to issues.count { it.severity == LayoutIssueSeverity.ERROR },
        "warning_count" to issues.count { it.severity == LayoutIssueSeverity.WARNING },
        "summary" to summary,
        "slides" to slideTelemetry.map(SlideTelemetry::toJsonMap),
        "issues" to issues.map(VideoLayoutIssue::toJsonMap),
    )
}

/**
 * Pure-Kotlin deterministic subtitle chunker shared by both layout inspection telemetry
 * and Canvas rendering so short-phrase scrolling subtitles match the pre-check preview.
 */
object VideoSubtitleChunker {
    private val SPLIT_PUNCTUATION = setOf('，', '。', '！', '？', '；', '：', '、', ',', '.', '!', '?', ';', ':', '\n')

    fun splitIntoChunks(narration: String, maxChunkUnits: Int = 16): List<String> {
        val normalized = narration.replace(Regex("\\s+"), " ").trim()
        if (normalized.isEmpty()) return emptyList()

        val rawSegments = mutableListOf<String>()
        val current = StringBuilder()
        for (ch in normalized) {
            if (ch in SPLIT_PUNCTUATION) {
                val seg = current.toString().trim()
                if (seg.isNotEmpty()) rawSegments += seg
                current.setLength(0)
            } else {
                current.append(ch)
            }
        }
        val tail = current.toString().trim()
        if (tail.isNotEmpty()) rawSegments += tail

        val wrapped = mutableListOf<String>()
        val safeMax = maxChunkUnits.coerceAtLeast(6)
        for (segment in rawSegments) {
            if (VideoLayoutInspector.cjkWidthUnits(segment) <= safeMax) {
                wrapped += segment
            } else {
                wrapped += splitOverlongSegment(segment, safeMax)
            }
        }

        // Merge tiny trailing/leading fragments (<= 3 CJK units) so subtitles never flicker on 1–2 chars.
        val merged = mutableListOf<String>()
        for (chunk in wrapped) {
            val prev = merged.lastOrNull()
            val chunkUnits = VideoLayoutInspector.cjkWidthUnits(chunk)
            val prevUnits = prev?.let(VideoLayoutInspector::cjkWidthUnits) ?: 0
            if (prev != null && (prevUnits <= 3 || chunkUnits <= 3) && prevUnits + chunkUnits <= safeMax + 2) {
                val sep = if (prev.last().code < 128 && chunk.first().code < 128) " " else " · "
                merged[merged.lastIndex] = prev + sep + chunk
            } else {
                merged += chunk
            }
        }
        return merged.filter { it.isNotBlank() }
    }

    fun activeChunk(chunks: List<String>, slideProgress: Float): String {
        val index = activeChunkIndex(chunks, slideProgress)
        return chunks.getOrNull(index).orEmpty()
    }

    fun activeChunkIndex(chunks: List<String>, slideProgress: Float): Int {
        if (chunks.isEmpty()) return -1
        if (chunks.size == 1) return 0
        val p = slideProgress.coerceIn(0f, 1f)
        val weights = chunks.map { VideoLayoutInspector.cjkWidthUnits(it).coerceAtLeast(1) }
        val total = weights.sum().toFloat()
        var acc = 0f
        for (i in weights.indices) {
            acc += weights[i] / total
            if (p <= acc || i == weights.lastIndex) return i
        }
        return chunks.lastIndex
    }

    /** Normalized 0..1 progress within the currently displayed subtitle chunk (for smooth fade-in). */
    fun activeChunkLocalProgress(chunks: List<String>, slideProgress: Float): Float {
        if (chunks.size <= 1) return 1f
        val p = slideProgress.coerceIn(0f, 1f)
        val weights = chunks.map { VideoLayoutInspector.cjkWidthUnits(it).coerceAtLeast(1) }
        val total = weights.sum().toFloat()
        var start = 0f
        for (i in weights.indices) {
            val span = (weights[i] / total).coerceAtLeast(0.001f)
            val end = start + span
            if (p <= end || i == weights.lastIndex) {
                return ((p - start) / span).coerceIn(0f, 1f)
            }
            start = end
        }
        return 1f
    }

    private fun splitOverlongSegment(segment: String, maxUnits: Int): List<String> {
        val out = mutableListOf<String>()
        val buf = StringBuilder()
        var units = 0.0
        for (ch in segment) {
            val w = if (ch.code > 127) 1.0 else 0.5
            if (buf.isNotEmpty() && units + w > maxUnits) {
                out += buf.toString().trim()
                buf.setLength(0)
                units = 0.0
            }
            buf.append(ch)
            units += w
        }
        val rem = buf.toString().trim()
        if (rem.isNotEmpty()) out += rem
        return out
    }
}

/**
 * Deterministic, zero-Android-dependency pre-render inspector giving text models instant
 * typography, pacing, opening-hook, and layout-variety feedback before committing to MP4 encoding.
 */
object VideoLayoutInspector {
    const val ERR_TITLE_OVERFLOW = "TITLE_TOO_LONG"
    const val ERR_BODY_OVERFLOW = "BODY_TOO_DENSE"
    const val WARN_TOO_MANY_BULLETS = "TOO_MANY_BULLETS"
    const val WARN_BULLET_TOO_LONG = "BULLET_TOO_LONG"
    const val WARN_CONSECUTIVE_SAME_LAYOUT = "CONSECUTIVE_SAME_LAYOUT"
    const val WARN_AI_CLICHE_OPENING = "AI_CLICHE_OPENING"
    const val WARN_SUBTITLE_UNPUNCTUATED = "SUBTITLE_UNPUNCTUATED"
    const val WARN_NARRATION_DURATION_MISMATCH = "NARRATION_DURATION_MISMATCH"
    const val ERR_TOTAL_DURATION_EXCEEDS_LIMIT = "TOTAL_DURATION_EXCEEDS_LIMIT"
    const val WARN_SINGLE_SLIDE_THIN = "SINGLE_SLIDE_THIN"
    const val ERR_INVALID_HTML_CANVAS = "INVALID_HTML_CANVAS"
    const val WARN_EMPTY_HTML_CANVAS = "EMPTY_HTML_CANVAS"
    const val WARN_EMPTY_VIDEO_CLIP = "EMPTY_VIDEO_CLIP"

    private val CLICHE_OPENINGS = listOf(
        "大家好",
        "今天我来",
        "今天我们来",
        "欢迎来到",
        "欢迎收看",
        "hello everyone",
    )
    private val PUNCT_REGEX = Regex("[，。！？；：、,.!?;:]")

    /** Equivalent CJK width units: non-ASCII counts 1, ASCII counts 0.5 (rounded up). */
    fun cjkWidthUnits(text: String): Int {
        var total = 0.0
        for (ch in text) {
            total += if (ch.code > 127) 1.0 else 0.5
        }
        return ceil(total).toInt()
    }

    fun inspect(request: VideoStoryboardRequest): VideoLayoutReport {
        val issues = mutableListOf<VideoLayoutIssue>()
        val telemetry = mutableListOf<SlideTelemetry>()
        var estimatedTotalMs = 0L

        if (request.slides.size == 1) {
            issues += VideoLayoutIssue(
                slideIndex = 0,
                severity = LayoutIssueSeverity.WARNING,
                code = WARN_SINGLE_SLIDE_THIN,
                message = "分镜仅有 1 页，缺少开场与收尾层次。",
                suggestion = "建议扩展为 3 页：钩子开场（TITLE）→ 核心要点（BULLETS）→ 金句收尾（QUOTE）。",
            )
        }

        request.slides.forEachIndexed { idx, slide ->
            val titleUnits = cjkWidthUnits(slide.title.trim())
            val bodyLen = slide.body.trim().length
            val bulletCount = slide.bullets.size
            val narrationClean = slide.narration.trim()
            val speechUnits = spokenUnits(narrationClean)
            val estimatedSpeechMs = if (request.enableNarration && narrationClean.isNotEmpty()) {
                ((speechUnits / VideoDirectorPrompt.TARGET_CHARS_PER_SEC) * 1_000.0).toLong() + 300L
            } else {
                0L
            }
            val effectiveSlideMs = maxOf(slide.durationMs, estimatedSpeechMs)
            estimatedTotalMs += effectiveSlideMs

            val subtitleChunks = VideoSubtitleChunker.splitIntoChunks(narrationClean)
            val density = ((titleUnits * 1.4 + cjkWidthUnits(slide.body) + slide.bullets.sumOf { cjkWidthUnits(it) }) / 80.0)
                .coerceIn(0.0, 2.0)

            telemetry += SlideTelemetry(
                slideIndex = idx,
                layout = slide.layout.name,
                titleWidthUnits = titleUnits,
                bodyChars = bodyLen,
                bulletCount = bulletCount,
                estimatedSpeechMs = estimatedSpeechMs,
                requestedDurationMs = slide.durationMs,
                subtitleChunkCount = subtitleChunks.size,
                visualDensityScore = density,
            )

            // 1. Title length
            if (titleUnits > 26) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.ERROR,
                    code = ERR_TITLE_OVERFLOW,
                    message = "第 ${idx + 1} 页标题过长（等效 $titleUnits 字），易导致拥挤或折行过多。",
                    suggestion = "将标题压缩至 10 字以内，细节移入 narration 口播。",
                )
            } else if (titleUnits > 16) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = ERR_TITLE_OVERFLOW,
                    message = "第 ${idx + 1} 页标题偏长（等效 $titleUnits 字）。",
                    suggestion = "建议缩短到 10 字以内以增强杂志风标题冲击力。",
                )
            }

            // 2. Body density
            if (bodyLen > 110) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.ERROR,
                    code = ERR_BODY_OVERFLOW,
                    message = "第 ${idx + 1} 页正文过密（$bodyLen 字），画面会像大段 PPT。",
                    suggestion = "把解释性文字移入 narration 口播，屏幕仅保留 1 句 ≤24 字核心锚点。",
                )
            } else if (bodyLen > 48) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = ERR_BODY_OVERFLOW,
                    message = "第 ${idx + 1} 页正文偏长（$bodyLen 字）。",
                    suggestion = "建议精简至 24 字以内，保留最关键结论。",
                )
            }

            // 3. Bullets / metrics / motion-layer checks
            if (slide.layout == VideoSlideLayout.BAR_CHART && slide.metrics.isEmpty()) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = "EMPTY_CHART_METRICS",
                    message = "第 ${idx + 1} 页为 BAR_CHART 但未提供 metrics 数据。",
                    suggestion = "补充 2–5 条 metrics（label/value/unit），确保图表展现真实数值。",
                )
            }
            if (slide.layout == VideoSlideLayout.VECTOR_CANVAS && slide.motionLayers.isEmpty()) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = "EMPTY_VECTOR_LAYERS",
                    message = "第 ${idx + 1} 页为 VECTOR_CANVAS 但未提供 motion_layers 图层。",
                    suggestion = "添加 2–8 个 SVG_PATH / RING_PROGRESS / BADGE / TEXT 图层。",
                )
            }
            if (slide.layout == VideoSlideLayout.HTML_CANVAS) {
                val rawHtml = slide.htmlContent?.trim().orEmpty()
                    .ifEmpty { slide.htmlTemplateId?.let(HtmlSceneTemplates::templateById).orEmpty() }
                if (rawHtml.isEmpty()) {
                    issues += VideoLayoutIssue(
                        slideIndex = idx,
                        severity = LayoutIssueSeverity.WARNING,
                        code = WARN_EMPTY_HTML_CANVAS,
                        message = "第 ${idx + 1} 页为 HTML_CANVAS 但未提供 html_content，渲染时将退回标题版式。",
                        suggestion = "补充含 window.__renderAt(tSec, progress, w, h) 的零外链内联 HTML，或传 html_template_id。",
                    )
                } else {
                    val sanitizeResult = HtmlSceneSanitizer.sanitize(rawHtml)
                    if (sanitizeResult is HtmlSanitizeResult.Rejected) {
                        issues += VideoLayoutIssue(
                            slideIndex = idx,
                            severity = LayoutIssueSeverity.ERROR,
                            code = ERR_INVALID_HTML_CANVAS,
                            message = "第 ${idx + 1} 页 html_content 未通过安全沙盒校验（${sanitizeResult.reason}）。",
                            suggestion = "移除外链/网络/存储/跳转标签，确保 ≤64KB 并定义确定性 window.__renderAt(tSec, progress, w, h)。",
                        )
                    }
                }
            }
            if (slide.layout == VideoSlideLayout.VIDEO_CLIP &&
                slide.videoClipPath.isNullOrBlank() &&
                slide.assetId.isNullOrBlank() &&
                slide.videoPrompt.isNullOrBlank()
            ) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_EMPTY_VIDEO_CLIP,
                    message = "第 ${idx + 1} 页为 VIDEO_CLIP 但未指定实拍素材或云端镜头描述。",
                    suggestion = "先调 video_studio_list_assets 选短视频 asset_id，或填写 video_prompt。",
                )
            }
            if (bulletCount > VideoDirectorPrompt.MAX_BULLETS) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_TOO_MANY_BULLETS,
                    message = "第 ${idx + 1} 页要点达 $bulletCount 条，超过暖色杂志风单屏建议（≤3 条）。",
                    suggestion = "精选最关键的 3 条要点，或拆分为两页呈现。",
                )
            }
            val longestBulletUnits = slide.bullets.maxOfOrNull { cjkWidthUnits(it) } ?: 0
            if (longestBulletUnits > 18) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_BULLET_TOO_LONG,
                    message = "第 ${idx + 1} 页存在过长要点（等效 $longestBulletUnits 字）。",
                    suggestion = "每条要点控制在 14 字以内，便于观众扫读。",
                )
            }

            // 4. Consecutive same layout (for 3+ slides)
            if (request.slides.size >= 3 && idx > 0 && request.slides[idx - 1].layout == slide.layout) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_CONSECUTIVE_SAME_LAYOUT,
                    message = "第 $idx 页与第 ${idx + 1} 页连续使用相同版式（${slide.layout.name}）。",
                    suggestion = "建议交错使用 TITLE / BULLETS / QUOTE / IMAGE_CAPTION 保持视觉新鲜感。",
                )
            }

            // 5. AI cliché opening on slide 0
            if (idx == 0) {
                val openingCombined = listOf(slide.title.trim(), narrationClean)
                if (openingCombined.any { text ->
                        val lower = text.lowercase()
                        CLICHE_OPENINGS.any { lower.startsWith(it) }
                    }
                ) {
                    issues += VideoLayoutIssue(
                        slideIndex = 0,
                        severity = LayoutIssueSeverity.WARNING,
                        code = WARN_AI_CLICHE_OPENING,
                        message = "开场使用了寒暄式 AI 套话，前 3 秒留存偏弱。",
                        suggestion = "改为直接抛核心数字、结论或反常识痛点钩子。",
                    )
                }
            }

            // 6. Unpunctuated long narration
            if (narrationClean.length >= 22 && !PUNCT_REGEX.containsMatchIn(narrationClean)) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_SUBTITLE_UNPUNCTUATED,
                    message = "第 ${idx + 1} 页口播长句缺少标点断句（${narrationClean.length} 字）。",
                    suggestion = "按 8–14 字插入逗号或句号，方便底部滚动字幕自然换句。",
                )
            }

            // 7. Single-slide speech duration vs requested duration
            if (estimatedSpeechMs > (slide.durationMs * 1.6).toLong() && estimatedSpeechMs - slide.durationMs > 1_800L) {
                issues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.WARNING,
                    code = WARN_NARRATION_DURATION_MISMATCH,
                    message = "第 ${idx + 1} 页预估口播 ${estimatedSpeechMs}ms 明显长于设定时长 ${slide.durationMs}ms。",
                    suggestion = "可精简口播至更短句，或将 duration_ms 调至 ${estimatedSpeechMs.coerceAtMost(VideoStoryboardPolicy.MAX_SLIDE_DURATION_MS)}ms 左右。",
                )
            }
        }

        if (estimatedTotalMs > VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS) {
            issues += VideoLayoutIssue(
                slideIndex = null,
                severity = LayoutIssueSeverity.ERROR,
                code = ERR_TOTAL_DURATION_EXCEEDS_LIMIT,
                message = "预估总时长 ${estimatedTotalMs}ms 超过上限 ${VideoStoryboardPolicy.MAX_TOTAL_DURATION_MS}ms。",
                suggestion = "删减页数或缩短每页口播，使总时长控制在 60 秒内。",
            )
        }

        val errors = issues.count { it.severity == LayoutIssueSeverity.ERROR }
        val warnings = issues.count { it.severity == LayoutIssueSeverity.WARNING }
        val score = (100 - errors * 25 - warnings * 10).coerceIn(0, 100)
        val ready = errors == 0 && warnings <= 2
        val summary = when {
            issues.isEmpty() -> "排版与节奏优秀（$score 分），可直接调用 video_studio_render 出片。"
            ready -> "通过预检（$score 分，${warnings} 条轻量建议），可直接出片或微调后再渲。"
            else -> "建议先修稿（$score 分，${errors} 错误 / ${warnings} 警告），按 issues[].suggestion 精简后再出片。"
        }
        return VideoLayoutReport(
            readyToRender = ready,
            qualityScore = score,
            estimatedTotalDurationMs = estimatedTotalMs,
            slideTelemetry = telemetry,
            issues = issues,
            summary = summary,
        )
    }

    private fun spokenUnits(text: String): Int =
        cjkWidthUnits(text.replace(Regex("[\\s，。！？；：、,.!?;:“”\"'‘’（）()【】\\[\\]·—-]"), ""))
}
