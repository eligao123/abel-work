package org.mobileagent.v2.app.video

import android.content.Context
import android.graphics.Bitmap
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.sqrt

/** Offline pixel-health verdict for a single preview frame (zero network / zero AI dependency). */
enum class PreviewPixelHealth {
    HEALTHY,
    BLANK_OR_FLAT,
}

data class PreviewPixelStats(
    val health: PreviewPixelHealth,
    val dominantRatio: Double,
    val lumaStdDev: Double,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "health" to health.name,
        "dominant_ratio" to dominantRatio,
        "luma_std_dev" to lumaStdDev,
    )
}

/**
 * Pure-Kotlin pixel health analyzer shared by unit tests and the on-device sampler.
 *
 * - Luma uses Rec.601 (0.299 R + 0.587 G + 0.114 B), std-dev computed over the whole frame.
 * - Dominant color ratio quantizes each channel to its top 5 bits (32 levels) so subtle JPEG
 *   noise cannot masquerade as real visual content.
 * - Blank / flat when dominant ratio >= 0.96 OR luma std-dev < 3.5.
 */
object PreviewPixelAnalyzer {
    const val DOMINANT_RATIO_BLANK_THRESHOLD = 0.96
    const val LUMA_STDDEV_FLAT_THRESHOLD = 3.5
    private const val QUANT_MASK = 0xF8
    private const val LEVELS = 32

    fun analyze(argb: IntArray, width: Int, height: Int): PreviewPixelStats {
        if (width <= 0 || height <= 0 || argb.isEmpty()) {
            return PreviewPixelStats(PreviewPixelHealth.BLANK_OR_FLAT, 1.0, 0.0)
        }
        val framePixels = width.toLong() * height.toLong()
        if (framePixels <= 0L) {
            return PreviewPixelStats(PreviewPixelHealth.BLANK_OR_FLAT, 1.0, 0.0)
        }
        val total = minOf(argb.size.toLong(), framePixels).toInt()
        if (total <= 0) {
            return PreviewPixelStats(PreviewPixelHealth.BLANK_OR_FLAT, 1.0, 0.0)
        }

        val buckets = IntArray(LEVELS * LEVELS * LEVELS)
        var lumaSum = 0.0
        var lumaSquareSum = 0.0
        for (i in 0 until total) {
            val pixel = argb[i]
            val r = (pixel shr 16) and 0xFF
            val g = (pixel shr 8) and 0xFF
            val b = pixel and 0xFF
            val luma = 0.299 * r + 0.587 * g + 0.114 * b
            lumaSum += luma
            lumaSquareSum += luma * luma
            val key = (((r and QUANT_MASK) ushr 3) shl 10) or (((g and QUANT_MASK) ushr 3) shl 5) or ((b and QUANT_MASK) ushr 3)
            buckets[key]++
        }
        val count = total.toDouble()
        val mean = lumaSum / count
        val variance = (lumaSquareSum / count - mean * mean).coerceAtLeast(0.0)
        val stdDev = sqrt(variance)
        var maxBucket = 0
        for (bucket in buckets) {
            if (bucket > maxBucket) maxBucket = bucket
        }
        val dominantRatio = maxBucket / count
        val health = if (dominantRatio >= DOMINANT_RATIO_BLANK_THRESHOLD || stdDev < LUMA_STDDEV_FLAT_THRESHOLD) {
            PreviewPixelHealth.BLANK_OR_FLAT
        } else {
            PreviewPixelHealth.HEALTHY
        }
        return PreviewPixelStats(
            health = health,
            dominantRatio = round4(dominantRatio),
            lumaStdDev = round4(stdDev),
        )
    }

    private fun round4(value: Double): Double = kotlin.math.round(value * 10_000.0) / 10_000.0
}

/** Pure-Kotlin pixel health entry point (see [PreviewPixelAnalyzer]). */
fun analyzePreviewPixels(argb: IntArray, width: Int, height: Int): PreviewPixelStats =
    PreviewPixelAnalyzer.analyze(argb, width, height)

/** Result of rendering exactly ONE preview frame for one slide. */
data class PreviewFrameSample(
    val slideIndex: Int,
    val widthPx: Int,
    val heightPx: Int,
    val jpegBytes: ByteArray?,
    val pixelStats: PreviewPixelStats,
    val errorReason: String? = null,
)

/** Offscreen one-frame sampler abstraction so the orchestrator can be unit-tested on the JVM. */
interface HtmlSlideFrameSampler {
    fun sampleSlide(
        slideIndex: Int,
        htmlContent: String,
        aspectRatio: VideoAspectRatio,
        durationMs: Long,
        progress: Float = 0.5f,
        isCancelled: () -> Boolean,
    ): PreviewFrameSample
}

/**
 * 1-frame offscreen WebView preview sampler.
 *
 * Uses a fast preview resolution (landscape 640x360 / portrait 360x640 / square 480x480),
 * renders only ONE frame at `progress = 0.5f`, extracts ARGB for offline pixel health analysis,
 * and compresses a JPEG at quality 78 capped at 128 KB. The temporary bitmap copy is always
 * recycled and the renderer always closed in `finally` (zero bitmap/WebView leak).
 */
class AndroidOffscreenSlideFrameSampler(
    context: Context,
    private val emergencyStopBus: EmergencyStopBus,
) : HtmlSlideFrameSampler {
    private val appContext: Context = context.applicationContext ?: context

    override fun sampleSlide(
        slideIndex: Int,
        htmlContent: String,
        aspectRatio: VideoAspectRatio,
        durationMs: Long,
        progress: Float,
        isCancelled: () -> Boolean,
    ): PreviewFrameSample {
        val (widthPx, heightPx) = previewResolution(aspectRatio)
        if (isCancelled() || emergencyStopBus.isKilled()) {
            return failureSample(slideIndex, widthPx, heightPx, ERROR_CANCELLED)
        }
        if (htmlContent.isBlank()) {
            return failureSample(slideIndex, widthPx, heightPx, ERROR_EMPTY_HTML)
        }
        var renderer: OffscreenWebViewFrameRenderer? = null
        var pixelCopy: Bitmap? = null
        try {
            renderer = OffscreenWebViewFrameRenderer(
                context = appContext,
                widthPx = widthPx,
                heightPx = heightPx,
                emergencyStopBus = emergencyStopBus,
            )
            val safeProgress = if (progress.isFinite()) progress.coerceIn(0f, 1f) else 0.5f
            val localTimeSec = safeProgress * durationMs.coerceAtLeast(0L) / 1000.0
            val frame = renderer.renderSlideFrame(slideIndex, htmlContent, localTimeSec, safeProgress)
                ?: return failureSample(slideIndex, widthPx, heightPx, ERROR_RENDER_FAILED)
            if (isCancelled() || emergencyStopBus.isKilled()) {
                return failureSample(slideIndex, widthPx, heightPx, ERROR_CANCELLED)
            }
            val copy = runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
                ?: return failureSample(slideIndex, widthPx, heightPx, ERROR_COPY_FAILED)
            pixelCopy = copy
            val copyW = copy.width
            val copyH = copy.height
            if (copyW <= 0 || copyH <= 0 || copy.isRecycled) {
                return failureSample(slideIndex, widthPx, heightPx, ERROR_INVALID_BITMAP)
            }
            val pixels = IntArray(copyW * copyH)
            copy.getPixels(pixels, 0, copyW, 0, 0, copyW, copyH)
            val stats = analyzePreviewPixels(pixels, copyW, copyH)
            val jpeg = encodeJpegWithinBudget(copy)
            val error = if (jpeg == null && stats.health == PreviewPixelHealth.HEALTHY) ERROR_JPEG_BUDGET else null
            return PreviewFrameSample(
                slideIndex = slideIndex,
                widthPx = copyW,
                heightPx = copyH,
                jpegBytes = jpeg,
                pixelStats = stats,
                errorReason = error,
            )
        } catch (t: Throwable) {
            return failureSample(slideIndex, widthPx, heightPx, "$ERROR_SAMPLER_EXCEPTION:${t.javaClass.simpleName}")
        } finally {
            runCatching {
                if (pixelCopy != null && !pixelCopy!!.isRecycled) pixelCopy!!.recycle()
            }
            runCatching { renderer?.close() }
        }
    }

    private fun encodeJpegWithinBudget(bitmap: Bitmap): ByteArray? {
        var quality = JPEG_QUALITY
        while (quality >= MIN_JPEG_QUALITY) {
            val out = ByteArrayOutputStream()
            val ok = runCatching { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) }.getOrDefault(false)
            if (!ok) return null
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) return null
            if (bytes.size <= MAX_PREVIEW_JPEG_BYTES) return bytes
            quality -= JPEG_QUALITY_STEP
        }
        return null
    }

    private fun failureSample(slideIndex: Int, widthPx: Int, heightPx: Int, reason: String): PreviewFrameSample =
        PreviewFrameSample(
            slideIndex = slideIndex,
            widthPx = widthPx,
            heightPx = heightPx,
            jpegBytes = null,
            pixelStats = PreviewPixelStats(PreviewPixelHealth.BLANK_OR_FLAT, 1.0, 0.0),
            errorReason = reason,
        )

    companion object {
        const val JPEG_QUALITY = 78
        const val MIN_JPEG_QUALITY = 30
        const val JPEG_QUALITY_STEP = 12
        const val MAX_PREVIEW_JPEG_BYTES = 128 * 1024

        const val ERROR_CANCELLED = "cancelled"
        const val ERROR_EMPTY_HTML = "empty_html"
        const val ERROR_RENDER_FAILED = "render_failed"
        const val ERROR_COPY_FAILED = "bitmap_copy_failed"
        const val ERROR_INVALID_BITMAP = "invalid_bitmap"
        const val ERROR_JPEG_BUDGET = "jpeg_budget_exceeded"
        const val ERROR_SAMPLER_EXCEPTION = "sampler_exception"

        fun previewResolution(aspectRatio: VideoAspectRatio): Pair<Int, Int> = when (aspectRatio) {
            VideoAspectRatio.LANDSCAPE_16_9 -> 640 to 360
            VideoAspectRatio.PORTRAIT_9_16 -> 360 to 640
            VideoAspectRatio.SQUARE_1_1 -> 480 to 480
        }
    }
}

enum class VisualCritiqueStatus {
    PASSED,
    ISSUES_FOUND,
    SKIPPED_LOCAL_ONLY,
    SKIPPED_NO_CONFIG,
    SKIPPED_UNSUPPORTED,
    ERROR_BLANK_FRAME,
    ERROR_RENDER_FAILED,
    SKIPPED_CANCELLED,
}

data class VisualCritiqueIssue(
    val slideIndex: Int,
    val dimension: String,
    val severity: String,
    val message: String,
    val suggestion: String,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "slide_index" to slideIndex,
        "dimension" to dimension,
        "severity" to severity,
        "message" to message,
        "suggestion" to suggestion,
    )
}

data class VisualCritiqueReport(
    val slideIndex: Int,
    val status: VisualCritiqueStatus,
    val pixelHealth: PreviewPixelHealth,
    val summary: String,
    val issues: List<VisualCritiqueIssue> = emptyList(),
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "slide_index" to slideIndex,
        "status" to status.name,
        "pixel_health" to pixelHealth.name,
        "summary" to summary,
        "issue_count" to issues.size,
        "issues" to issues.map(VisualCritiqueIssue::toJsonMap),
    )
}

/** Multimodal vision physics critic. Returning `null` means "not called / skipped fail-closed". */
interface VisionPhysicsCriticClient {
    fun critique(
        slideIndex: Int,
        slideTitle: String,
        jpegBytes: ByteArray,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): VisualCritiqueReport?
}

/** Dimensions checked by the multimodal vision critic. */
val VISUAL_CRITIQUE_DIMENSIONS: List<String> = listOf(
    "support_contact",
    "z_order_occlusion",
    "ground_anchoring",
    "anatomy_joints",
    "composition_readability",
)

internal fun normalizeCritiqueDimension(raw: String?): String {
    val clean = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (clean in VISUAL_CRITIQUE_DIMENSIONS) return clean
    return when {
        clean.contains("support") || clean.contains("contact") || clean.contains("支撑") -> "support_contact"
        clean.contains("z_order") || clean.contains("zorder") || clean.contains("occlu") ||
            clean.contains("occlusion") || clean.contains("遮挡") -> "z_order_occlusion"
        clean.contains("ground") || clean.contains("anchor") || clean.contains("地景") -> "ground_anchoring"
        clean.contains("anatomy") || clean.contains("joint") || clean.contains("解剖") -> "anatomy_joints"
        else -> "composition_readability"
    }
}

/** Strips an optional markdown code fence (```json ... ```) around a model response. */
internal fun stripMarkdownCodeFence(raw: String): String {
    var text = raw.trim()
    if (!text.startsWith("```")) return text
    val firstNewline = text.indexOf('\n')
    text = if (firstNewline >= 0) text.substring(firstNewline + 1) else text.removePrefix("```")
    text = text.trimEnd()
    if (text.endsWith("```")) text = text.removeSuffix("```")
    return text.trim()
}

/**
 * Parses the vision model's compact JSON into a [VisualCritiqueReport]. Never throws:
 * invalid JSON / malformed fields degrade smoothly to a PASSED report with zero issues.
 */
private val CRITIQUE_JSON = StrictJsonCodec(maxDepth = 10, rejectDuplicateKeys = true)

internal fun parseVisualCritiqueContent(slideIndex: Int, rawContent: String): VisualCritiqueReport {
    val fenced = stripMarkdownCodeFence(rawContent)
    val jsonText = extractJsonObject(fenced)
    val obj = jsonText?.let { runCatching { CRITIQUE_JSON.parseObject(it) }.getOrNull() }
        ?: return VisualCritiqueReport(
            slideIndex = slideIndex,
            status = VisualCritiqueStatus.PASSED,
            pixelHealth = PreviewPixelHealth.HEALTHY,
            summary = "视觉审校返回非结构化内容，已平滑降级跳过。",
            issues = emptyList(),
        )
    val summary = (obj["summary"] as? String)?.trim()?.take(MAX_SUMMARY_CHARS)?.takeIf { it.isNotEmpty() }
        ?: "视觉物理审校完成。"
    val rawIssues = obj["issues"] as? List<*> ?: emptyList<Any?>()
    val issues = rawIssues.mapNotNull { entry ->
        val map = entry as? Map<*, *> ?: return@mapNotNull null
        val dimension = normalizeCritiqueDimension(map["dimension"] as? String)
        val rawSeverity = (map["severity"] as? String)?.trim()?.uppercase(Locale.ROOT).orEmpty()
        val severity = when (rawSeverity) {
            "ERROR", "CRITICAL", "HIGH", "BLOCKER", "FATAL" -> "ERROR"
            else -> "WARNING"
        }
        val message = (map["message"] as? String)?.trim()?.take(MAX_MESSAGE_CHARS)?.takeIf { it.isNotEmpty() }
            ?: "视觉审校发现潜在物理或构图缺陷。"
        val suggestion = (map["suggestion"] as? String)?.trim()?.take(MAX_SUGGESTION_CHARS)?.takeIf { it.isNotEmpty() }
            ?: "请按 physics_world_rules 修订该幕分镜或 HTML_CANVAS。"
        VisualCritiqueIssue(
            slideIndex = slideIndex,
            dimension = dimension,
            severity = severity,
            message = message,
            suggestion = suggestion,
        )
    }
    val status = if (issues.isEmpty()) VisualCritiqueStatus.PASSED else VisualCritiqueStatus.ISSUES_FOUND
    return VisualCritiqueReport(
        slideIndex = slideIndex,
        status = status,
        pixelHealth = PreviewPixelHealth.HEALTHY,
        summary = summary,
        issues = issues,
    )
}

private fun extractJsonObject(text: String): String? {
    val trimmed = text.trim()
    if (trimmed.startsWith("{")) {
        val lastBrace = trimmed.lastIndexOf('}')
        if (lastBrace > 0) return trimmed.substring(0, lastBrace + 1)
        return trimmed
    }
    val first = trimmed.indexOf('{')
    val last = trimmed.lastIndexOf('}')
    if (first < 0 || last <= first) return null
    return trimmed.substring(first, last + 1)
}

/**
 * Fail-Closed BYOK OpenAI-compatible vision critic (`POST /chat/completions` with a
 * `data:image/jpeg;base64,...` image part).
 *
 * Hard privacy/security gates — NO network request is ever made when:
 * - `localOnly == true` (private memory / local-only storyboards),
 * - `isCancelled()` (emergency stop / cancellation),
 * - config is missing, `apiKey` is blank, or `baseUrl` fails [ProactiveUrlPolicy.isAllowedHttpsUrl].
 *
 * Unsupported multimodal models returning HTTP 400 / 415 / 422 are cached in memory per
 * `(baseUrl, model)` so subsequent slides never waste another request; no exception escapes.
 */
class ByokHttpVisionPhysicsCritic(
    private val configProvider: () -> VideoCloudEndpointConfig?,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
) : VisionPhysicsCriticClient {

    /** In-memory cache of `normalizedBaseUrl|model` endpoints known to reject image input. */
    private val unsupportedEndpoints: MutableSet<String> = ConcurrentHashMap.newKeySet()

    override fun critique(
        slideIndex: Int,
        slideTitle: String,
        jpegBytes: ByteArray,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): VisualCritiqueReport? {
        if (localOnly || isCancelled()) return null
        if (jpegBytes.isEmpty()) return null
        val cfg = configProvider() ?: return null
        val baseUrl = cfg.baseUrl.trim()
        val apiKey = cfg.apiKey.trim()
        if (apiKey.isEmpty() || !ProactiveUrlPolicy.isAllowedHttpsUrl(baseUrl)) return null
        // `imageModel` carries the configured primary multimodal chat model for the critic.
        val model = cfg.imageModel.trim().ifEmpty { DEFAULT_VISION_MODEL }
        val normalizedBase = normalizeBaseUrl(baseUrl)
        val endpointKey = "$normalizedBase|$model"
        if (endpointKey in unsupportedEndpoints) {
            return unsupportedReport(slideIndex)
        }
        val endpoint = "$normalizedBase/chat/completions"
        val payload = buildRequestPayload(model, slideIndex, slideTitle, jpegBytes)

        var conn: HttpURLConnection? = null
        return try {
            conn = connectionFactory(URL(endpoint)).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            if (code in UNSUPPORTED_HTTP_CODES) {
                unsupportedEndpoints.add(endpointKey)
                runCatching { conn.errorStream?.close() }
                return unsupportedReport(slideIndex)
            }
            if (code !in 200..299 || isCancelled()) return null
            val bodyBytes = readBounded(conn, MAX_RESPONSE_BYTES) ?: return null
            val content = extractAssistantContent(bodyBytes.toString(Charsets.UTF_8)) ?: return null
            parseVisualCritiqueContent(slideIndex, content)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun buildRequestPayload(
        model: String,
        slideIndex: Int,
        slideTitle: String,
        jpegBytes: ByteArray,
    ): String {
        val dataUri = "data:image/jpeg;base64," + Base64.getEncoder().encodeToString(jpegBytes)
        val safeTitle = slideTitle.trim().take(40).ifEmpty { "未命名分镜" }
        return StrictJsonCodec.encode(
            linkedMapOf(
                "model" to model,
                "temperature" to TEMPERATURE,
                "max_tokens" to MAX_TOKENS,
                "messages" to listOf(
                    linkedMapOf(
                        "role" to "system",
                        "content" to SYSTEM_PROMPT,
                    ),
                    linkedMapOf(
                        "role" to "user",
                        "content" to listOf(
                            linkedMapOf(
                                "type" to "text",
                                "text" to "请审校第 ${slideIndex + 1} 幕《$safeTitle》的 1 帧试渲画面，围绕 5 个维度逐项检查，只输出精简 JSON。",
                            ),
                            linkedMapOf(
                                "type" to "image_url",
                                "image_url" to linkedMapOf("url" to dataUri),
                            ),
                        ),
                    ),
                ),
            ),
        )
    }

    private fun extractAssistantContent(rawBody: String): String? {
        val root = runCatching { CRITIQUE_JSON.parseObject(rawBody) }.getOrNull() ?: return null
        val choices = root["choices"] as? List<*> ?: return null
        val first = choices.firstOrNull() as? Map<*, *> ?: return null
        val message = first["message"] as? Map<*, *> ?: return null
        return when (val content = message["content"]) {
            is String -> content
            is List<*> -> content.mapNotNull { part ->
                when (part) {
                    is String -> part
                    is Map<*, *> -> (part["text"] as? String) ?: (part["content"] as? String)
                    else -> null
                }
            }.joinToString("\n").takeIf { it.isNotBlank() }
            else -> null
        }
    }

    private fun readBounded(conn: HttpURLConnection, limit: Int): ByteArray? = conn.inputStream.use { input ->
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            total += read
            if (total > limit) return null
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }

    private fun normalizeBaseUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) trimmed else "$trimmed/v1"
    }

    private fun unsupportedReport(slideIndex: Int): VisualCritiqueReport = VisualCritiqueReport(
        slideIndex = slideIndex,
        status = VisualCritiqueStatus.SKIPPED_UNSUPPORTED,
        pixelHealth = PreviewPixelHealth.HEALTHY,
        summary = "当前模型或接口不支持图像理解审校（HTTP 400/415/422），已记住该端点并跳过后续多模态请求。",
        issues = emptyList(),
    )

    companion object {
        const val DEFAULT_VISION_MODEL = "gpt-4o-mini"
        const val CONNECT_TIMEOUT_MS = 12_000
        const val READ_TIMEOUT_MS = 12_000
        const val MAX_RESPONSE_BYTES = 512 * 1024
        const val MAX_TOKENS = 320
        const val TEMPERATURE = 0.1
        val UNSUPPORTED_HTTP_CODES: Set<Int> = setOf(400, 415, 422)

        val SYSTEM_PROMPT: String = (
            "你是短视频分镜的视觉物理审校。只输出一个精简 JSON 对象，不要解释，不要 Markdown。" +
                "格式：{\"summary\":\"一句话结论\",\"issues\":[{\"dimension\":\"support_contact|z_order_occlusion|ground_anchoring|anatomy_joints|composition_readability\",\"severity\":\"ERROR|WARNING\",\"message\":\"具体缺陷\",\"suggestion\":\"可执行修法\"}]}。" +
                "必须逐项审校 5 个维度：" +
                "1) support_contact 支撑与接触：骑乘/坐立/手持是否画齐坐垫+坐杆、手或翼尖握住车把、脚掌贴合踏板，严禁悬空或脱把；" +
                "2) z_order_occlusion 严格前后遮挡：背景→远侧肢体/曲柄/踏板→完整车架/牙盘/链条→近侧曲柄/踏板/肢体→贴地接触阴影，严禁远侧肢体穿模到车架前方；" +
                "3) ground_anchoring 地景锚定与接触阴影：树木/灯塔/建筑根部必须落在陆地或岛屿轮廓内，严禁长在海面或悬空，着地车轮/脚底要有贴地接触阴影；" +
                "4) anatomy_joints 解剖与机械连接连续性：头/颈/喙/喉囊/围巾/四肢与躯干自然衔接，围巾不穿体，冲刺态下颌与喉囊收拢流线；" +
                "5) composition_readability 构图与可读性：主体完整清晰，文字/仪表避让安全区。" +
                "无问题时 issues 为空数组。"
            )
    }
}

/** Structured summary returned by [VideoPreviewCritiqueOrchestrator] and mounted in preview_check JSON. */
data class VideoPreviewCritiqueSummary(
    val enabled: Boolean,
    val sampledSlides: List<Int>,
    val localOnly: Boolean,
    val reports: List<VisualCritiqueReport>,
    val extraIssues: List<VideoLayoutIssue>,
) {
    fun toJsonMap(): Map<String, Any?> = linkedMapOf(
        "enabled" to enabled,
        "sampled_slides" to sampledSlides,
        "local_only" to localOnly,
        "reports" to reports.map(VisualCritiqueReport::toJsonMap),
        "extra_issue_count" to extraIssues.size,
    )
}

/**
 * Orchestrates the 1-frame preview critique for `video_studio_preview_check`:
 * 1. Samples at most [MAX_CRITIQUE_SLIDES] `HTML_CANVAS` slides (offline pixel health always runs).
 * 2. Render failure / `BLANK_OR_FLAT` immediately emits an ERROR [VideoLayoutIssue] (blocks blind render).
 * 3. Only when `!request.localOnly && visionCritic != null && pixelStats.health == HEALTHY` is the
 *    multimodal critic invoked; its findings become WARNING/ERROR [VideoLayoutIssue]s.
 */
object VideoPreviewCritiqueOrchestrator {
    const val MAX_CRITIQUE_SLIDES = 2
    const val CODE_BLANK_OR_FLAT = "PREVIEW_BLANK_OR_FLAT"
    const val CODE_RENDER_FAILED = "PREVIEW_RENDER_FAILED"
    const val CODE_VISION_PHYSICS = "VISION_PHYSICS_"
    const val PREVIEW_PROGRESS = 0.5f

    fun run(
        request: VideoStoryboardRequest,
        frameSampler: HtmlSlideFrameSampler,
        visionCritic: VisionPhysicsCriticClient? = null,
        isCancelled: () -> Boolean = { false },
    ): VideoPreviewCritiqueSummary {
        val candidates = request.slides.mapIndexedNotNull { idx, slide ->
            if (slide.layout != VideoSlideLayout.HTML_CANVAS) return@mapIndexedNotNull null
            val html = resolveSlideHtml(slide) ?: return@mapIndexedNotNull null
            idx to html
        }.take(MAX_CRITIQUE_SLIDES)
        if (candidates.isEmpty()) {
            return VideoPreviewCritiqueSummary(
                enabled = false,
                sampledSlides = emptyList(),
                localOnly = request.localOnly,
                reports = emptyList(),
                extraIssues = emptyList(),
            )
        }

        val sampledSlides = mutableListOf<Int>()
        val reports = mutableListOf<VisualCritiqueReport>()
        val extraIssues = mutableListOf<VideoLayoutIssue>()

        for ((idx, html) in candidates) {
            if (isCancelled()) {
                reports += cancelledReport(idx)
                break
            }
            val slide = request.slides[idx]
            val sample = runCatching {
                frameSampler.sampleSlide(
                    slideIndex = idx,
                    htmlContent = html,
                    aspectRatio = request.aspectRatio,
                    durationMs = slide.durationMs,
                    progress = PREVIEW_PROGRESS,
                    isCancelled = isCancelled,
                )
            }.getOrNull()
            sampledSlides += idx
            if (sample == null) {
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.ERROR_RENDER_FAILED,
                    pixelHealth = PreviewPixelHealth.BLANK_OR_FLAT,
                    summary = "第 ${idx + 1} 页 1 帧试渲未返回采样结果，无法确认画面。",
                )
                extraIssues += renderFailedIssue(idx, "sampler_returned_null")
                continue
            }
            val errorReason = sample.errorReason
            if (errorReason != null) {
                if (errorReason == AndroidOffscreenSlideFrameSampler.ERROR_CANCELLED || isCancelled()) {
                    reports += cancelledReport(idx)
                    break
                }
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.ERROR_RENDER_FAILED,
                    pixelHealth = sample.pixelStats.health,
                    summary = "第 ${idx + 1} 页 1 帧试渲失败：$errorReason。",
                )
                extraIssues += renderFailedIssue(idx, errorReason)
                continue
            }
            if (sample.pixelStats.health == PreviewPixelHealth.BLANK_OR_FLAT) {
                val ratio = formatRatio(sample.pixelStats.dominantRatio)
                val stdDev = formatDecimal(sample.pixelStats.lumaStdDev)
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.ERROR_BLANK_FRAME,
                    pixelHealth = PreviewPixelHealth.BLANK_OR_FLAT,
                    summary = "第 ${idx + 1} 页试渲帧近乎纯色或低对比（主色占比 $ratio，亮度标准差 $stdDev），疑似白屏或未绘制。",
                )
                extraIssues += VideoLayoutIssue(
                    slideIndex = idx,
                    severity = LayoutIssueSeverity.ERROR,
                    code = CODE_BLANK_OR_FLAT,
                    message = "第 ${idx + 1} 页 HTML_CANVAS 试渲画面被判为 BLANK_OR_FLAT（主色占比 $ratio，亮度标准差 $stdDev）。",
                    suggestion = "检查 window.__renderAt 在 tSec=0.5×时长 时是否真正绘制内容，确认画布尺寸、渐变/图形对比度与脚本无异常后重新 preview_check。",
                )
                continue
            }
            val jpegBytes = sample.jpegBytes
            if (jpegBytes == null || jpegBytes.isEmpty()) {
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.ERROR_RENDER_FAILED,
                    pixelHealth = sample.pixelStats.health,
                    summary = "第 ${idx + 1} 页试渲帧缺少可用的 JPEG 预览数据。",
                )
                extraIssues += renderFailedIssue(idx, AndroidOffscreenSlideFrameSampler.ERROR_JPEG_BUDGET)
                continue
            }
            if (request.localOnly) {
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.SKIPPED_LOCAL_ONLY,
                    pixelHealth = PreviewPixelHealth.HEALTHY,
                    summary = "离线像素健康检查通过；local_only=true，严格不发送云端多模态审校。",
                )
                continue
            }
            if (visionCritic == null) {
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = VisualCritiqueStatus.SKIPPED_NO_CONFIG,
                    pixelHealth = PreviewPixelHealth.HEALTHY,
                    summary = "离线像素健康检查通过；未配置多模态视觉审校客户端。",
                )
                continue
            }
            val criticReport = runCatching {
                visionCritic.critique(
                    slideIndex = idx,
                    slideTitle = slide.title,
                    jpegBytes = jpegBytes,
                    localOnly = request.localOnly,
                    isCancelled = isCancelled,
                )
            }.getOrNull()
            if (criticReport == null) {
                val status = if (isCancelled()) {
                    VisualCritiqueStatus.SKIPPED_CANCELLED
                } else {
                    VisualCritiqueStatus.SKIPPED_NO_CONFIG
                }
                reports += VisualCritiqueReport(
                    slideIndex = idx,
                    status = status,
                    pixelHealth = PreviewPixelHealth.HEALTHY,
                    summary = if (status == VisualCritiqueStatus.SKIPPED_CANCELLED) {
                        "视觉物理审校已取消。"
                    } else {
                        "未配置可用的 BYOK 多模态视觉审校（或端点未通过 HTTPS 策略），已跳过云端审校。"
                    },
                )
                continue
            }
            val normalized = criticReport.copy(slideIndex = idx, pixelHealth = sample.pixelStats.health)
            reports += normalized
            for (issue in normalized.issues) {
                extraIssues += toLayoutIssue(idx, issue)
            }
        }
        return VideoPreviewCritiqueSummary(
            enabled = true,
            sampledSlides = sampledSlides,
            localOnly = request.localOnly,
            reports = reports,
            extraIssues = extraIssues,
        )
    }

    private fun resolveSlideHtml(slide: VideoSlideSpec): String? =
        slide.htmlContent?.takeIf { it.isNotBlank() }
            ?: slide.htmlTemplateId?.let { HtmlSceneTemplates.templateById(it) }?.takeIf { it.isNotBlank() }

    private fun cancelledReport(slideIndex: Int): VisualCritiqueReport = VisualCritiqueReport(
        slideIndex = slideIndex,
        status = VisualCritiqueStatus.SKIPPED_CANCELLED,
        pixelHealth = PreviewPixelHealth.HEALTHY,
        summary = "试渲/视觉审校已取消，未完成该幕检查。",
    )

    private fun renderFailedIssue(slideIndex: Int, reason: String): VideoLayoutIssue = VideoLayoutIssue(
        slideIndex = slideIndex,
        severity = LayoutIssueSeverity.ERROR,
        code = CODE_RENDER_FAILED,
        message = "第 ${slideIndex + 1} 页 HTML_CANVAS 1 帧试渲失败（$reason），无法确认画面是否正常，已阻断盲出片。",
        suggestion = "确认 HTML 含确定性 window.__renderAt(tSec, progress, w, h) 入口、体积 ≤64KB 且无外链/禁用脚本，修复后重新 preview_check。",
    )

    internal fun toLayoutIssue(slideIndex: Int, issue: VisualCritiqueIssue): VideoLayoutIssue {
        val severity = if (issue.severity.trim().equals("ERROR", ignoreCase = true)) {
            LayoutIssueSeverity.ERROR
        } else {
            LayoutIssueSeverity.WARNING
        }
        val dimension = normalizeCritiqueDimension(issue.dimension)
        return VideoLayoutIssue(
            slideIndex = slideIndex,
            severity = severity,
            code = CODE_VISION_PHYSICS + dimension.uppercase(Locale.ROOT),
            message = "第 ${slideIndex + 1} 页视觉物理审校[$dimension]：${issue.message}",
            suggestion = issue.suggestion.ifBlank { "按 physics_world_rules 修订该幕分镜或 HTML_CANVAS 后重新 preview_check。" },
        )
    }

    private fun formatRatio(value: Double): String = String.format(Locale.US, "%.3f", value)

    private fun formatDecimal(value: Double): String = String.format(Locale.US, "%.2f", value)
}

private const val MAX_SUMMARY_CHARS = 200
private const val MAX_MESSAGE_CHARS = 180
private const val MAX_SUGGESTION_CHARS = 180