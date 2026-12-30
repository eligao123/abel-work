package org.mobileagent.v2.app.video

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID
import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec

/** Optional per-slide AI illustration generator used only when `!request.localOnly`. */
interface SlideImageGenerator {
    fun generateSlideImage(
        prompt: String,
        aspectRatio: VideoAspectRatio,
        cacheDir: File,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): String?
}

/** Result of a chat image generation or reference-photo editing call. */
data class ChatGeneratedImage(
    val name: String,
    val jpegBytes: ByteArray,
    val thumbnailBytes: ByteArray,
    val savedPath: String?,
    val usedReferencePhoto: Boolean,
)

/** Outcome distinguishing unavailable configuration from upstream refusal. */
sealed interface ChatImageGenerationOutcome {
    data class Success(val image: ChatGeneratedImage) : ChatImageGenerationOutcome
    data class Failed(val reason: String, val message: String) : ChatImageGenerationOutcome
}

/** Pure-Kotlin chat image generation/editing interface supporting optional reference photos. */
interface ChatImageGenerator {
    fun generateChatImage(
        prompt: String,
        referenceImageJpeg: ByteArray?,
        aspectRatio: VideoAspectRatio,
        outputDir: File,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
        thumbnailEncoder: (ByteArray) -> ByteArray = { ByteArray(0) },
    ): ChatImageGenerationOutcome
}

/**
 * BYOK OpenAI-compatible `/v1/images/generations` and `/v1/images/edits` client with
 * disk caching, EXIF stripping, `localOnly` hard blocking, and graceful fallback.
 */
class ByokHttpSlideImageGenerator(
    private val configProvider: () -> VideoCloudEndpointConfig?,
    private val connectionFactory: (URL) -> HttpURLConnection = { it.openConnection() as HttpURLConnection },
    private val imageSanitizer: (ByteArray) -> ByteArray? = { raw ->
        VideoAssetRepository.reencodeStripExifJpeg(raw)?.bytes ?: raw
    },
) : SlideImageGenerator, ChatImageGenerator {

    override fun generateSlideImage(
        prompt: String,
        aspectRatio: VideoAspectRatio,
        cacheDir: File,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
    ): String? {
        if (localOnly || isCancelled()) return null
        val cleanPrompt = prompt.trim().take(MotionSceneLimits.MAX_VISUAL_PROMPT_CHARS)
        if (cleanPrompt.isEmpty()) return null
        val cfg = configProvider() ?: return null
        if (cfg.apiKey.isBlank() || !ProactiveUrlPolicy.isAllowedHttpsUrl(cfg.baseUrl)) return null

        cacheDir.mkdirs()
        val key = sha16("$cleanPrompt|${aspectRatio.name}|${cfg.imageModel}")
        val cached = File(cacheDir, "gen_$key.jpg")
        if (cached.isFile && cached.length() > 128L) return cached.path

        val styledPrompt = "$cleanPrompt, warm editorial magazine illustration, muted terracotta and warm paper tones, minimal clean composition, no text, no watermark"
        val cleanBytes = requestTextToImage(cfg, styledPrompt, sizeFor(aspectRatio), isCancelled) ?: return null
        return try {
            FileOutputStream(cached).use { it.write(cleanBytes) }
            if (cached.isFile && cached.length() > 0L) cached.path else null
        } catch (_: Exception) {
            runCatching { cached.delete() }
            null
        }
    }

    override fun generateChatImage(
        prompt: String,
        referenceImageJpeg: ByteArray?,
        aspectRatio: VideoAspectRatio,
        outputDir: File,
        localOnly: Boolean,
        isCancelled: () -> Boolean,
        thumbnailEncoder: (ByteArray) -> ByteArray,
    ): ChatImageGenerationOutcome {
        if (localOnly) {
            return ChatImageGenerationOutcome.Failed("LOCAL_ONLY", "已启用仅本地模式，无法调用云端生图。")
        }
        if (isCancelled()) {
            return ChatImageGenerationOutcome.Failed("CANCELLED", "生图请求已取消。")
        }
        val cleanPrompt = prompt.trim().take(MAX_CHAT_PROMPT_CHARS)
        if (cleanPrompt.isEmpty()) {
            return ChatImageGenerationOutcome.Failed("EMPTY_PROMPT", "请先描述你想生成或修改的画面内容。")
        }
        val cfg = configProvider()
            ?: return ChatImageGenerationOutcome.Failed("NO_CONFIG", "尚未配置云端 API Key 或地址，无法生成图片。")
        if (cfg.apiKey.isBlank()) {
            return ChatImageGenerationOutcome.Failed("MISSING_API_KEY", "缺少云端 API Key，请先在设置中配置。")
        }
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(cfg.baseUrl)) {
            return ChatImageGenerationOutcome.Failed("INSECURE_URL", "生图接口地址必须为合法 HTTPS 地址。")
        }

        val size = sizeFor(aspectRatio)
        var usedReference = false
        var cleanBytes: ByteArray? = null
        var lastErrorCode: Int? = null
        if (referenceImageJpeg != null && referenceImageJpeg.isNotEmpty() && referenceImageJpeg.size <= MAX_IMAGE_BYTES) {
            val editResult = requestImageEdit(cfg, cleanPrompt, referenceImageJpeg, size, isCancelled)
            if (editResult.bytes != null) {
                cleanBytes = editResult.bytes
                usedReference = true
            } else {
                lastErrorCode = editResult.statusCode
                if (editResult.statusCode !in FALLBACK_TO_GENERATE_CODES) {
                    val detail = editResult.statusCode?.let { "（HTTP $it）" }.orEmpty()
                    return ChatImageGenerationOutcome.Failed("UPSTREAM_REFUSED", "参考图生成失败$detail，请确认上游模型支持 /images/edits。")
                }
            }
        }
        if (cleanBytes == null && !isCancelled()) {
            val genResult = requestTextToImageWithStatus(cfg, cleanPrompt, size, isCancelled)
            cleanBytes = genResult.bytes
            if (cleanBytes == null) {
                val code = genResult.statusCode ?: lastErrorCode
                val detail = code?.let { "（HTTP $it）" }.orEmpty()
                val hint = if (code == 404 || code == 405) {
                    "当前中转地址未开放 /images/edits 或 /images/generations 接口（模型 ${cfg.imageModel}）。"
                } else {
                    "请确认当前服务支持 ${cfg.imageModel}。"
                }
                return ChatImageGenerationOutcome.Failed("UPSTREAM_ERROR", "云端生图接口未返回有效图片$detail，$hint")
            }
        }
        if (cleanBytes == null || isCancelled()) {
            return ChatImageGenerationOutcome.Failed("CANCELLED", "生图请求已取消。")
        }

        outputDir.mkdirs()
        val key = sha16("$cleanPrompt|${aspectRatio.name}|${System.nanoTime()}|$usedReference")
        val fileName = "abel-gen-$key.jpg"
        val outFile = File(outputDir, fileName)
        val savedPath = runCatching {
            FileOutputStream(outFile).use { it.write(cleanBytes) }
            outFile.path.takeIf { outFile.isFile && outFile.length() > 0L }
        }.getOrNull()
        val thumb = runCatching { thumbnailEncoder(cleanBytes) }.getOrDefault(ByteArray(0))
        return ChatImageGenerationOutcome.Success(
            ChatGeneratedImage(
                name = fileName,
                jpegBytes = cleanBytes,
                thumbnailBytes = thumb,
                savedPath = savedPath,
                usedReferencePhoto = usedReference,
            ),
        )
    }

    private data class ImageHttpResult(
        val bytes: ByteArray?,
        val statusCode: Int? = null,
    )

    private fun requestTextToImage(
        cfg: VideoCloudEndpointConfig,
        prompt: String,
        size: String,
        isCancelled: () -> Boolean,
    ): ByteArray? = requestTextToImageWithStatus(cfg, prompt, size, isCancelled).bytes

    private fun requestTextToImageWithStatus(
        cfg: VideoCloudEndpointConfig,
        prompt: String,
        size: String,
        isCancelled: () -> Boolean,
    ): ImageHttpResult {
        val payload = StrictJsonCodec.encode(
            linkedMapOf(
                "model" to cfg.imageModel,
                "prompt" to prompt,
                "size" to size,
                "response_format" to "b64_json",
            ),
        )
        var lastResult = ImageHttpResult(null, null)
        for (base in candidateBaseUrls(cfg.baseUrl)) {
            if (isCancelled()) return ImageHttpResult(null, lastResult.statusCode)
            val endpoint = "$base/images/generations"
            var conn: HttpURLConnection? = null
            lastResult = try {
                conn = connectionFactory(URL(endpoint)).apply {
                    requestMethod = "POST"
                    connectTimeout = 10_000
                    readTimeout = 35_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
                }
                conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299 || isCancelled()) {
                    ImageHttpResult(null, code)
                } else {
                    ImageHttpResult(parseAndSanitizeImageResponse(conn, isCancelled), code)
                }
            } catch (_: Exception) {
                ImageHttpResult(null, null)
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (lastResult.bytes != null) return lastResult
            if (lastResult.statusCode != 404 && lastResult.statusCode != 405) return lastResult
        }
        return lastResult
    }

    private fun requestImageEdit(
        cfg: VideoCloudEndpointConfig,
        prompt: String,
        referenceJpeg: ByteArray,
        size: String,
        isCancelled: () -> Boolean,
    ): ImageHttpResult {
        val boundary = "----MarsImgEdit${UUID.randomUUID().toString().replace("-", "")}"
        var lastResult = ImageHttpResult(null, null)
        for (base in candidateBaseUrls(cfg.baseUrl)) {
            if (isCancelled()) return ImageHttpResult(null, lastResult.statusCode)
            val endpoint = "$base/images/edits"
            var conn: HttpURLConnection? = null
            lastResult = try {
                conn = connectionFactory(URL(endpoint)).apply {
                    requestMethod = "POST"
                    connectTimeout = 10_000
                    readTimeout = 45_000
                    doOutput = true
                    setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                    setRequestProperty("Authorization", "Bearer ${cfg.apiKey}")
                }
                conn.outputStream.use { out ->
                    fun writeField(name: String, value: String) {
                        out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                        out.write("Content-Disposition: form-data; name=\"$name\"\r\n\r\n".toByteArray(Charsets.UTF_8))
                        out.write(value.toByteArray(Charsets.UTF_8))
                        out.write("\r\n".toByteArray(Charsets.UTF_8))
                    }
                    writeField("model", cfg.imageModel)
                    writeField("prompt", prompt)
                    writeField("size", size)
                    writeField("response_format", "b64_json")
                    out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                    out.write("Content-Disposition: form-data; name=\"image\"; filename=\"reference.jpg\"\r\n".toByteArray(Charsets.UTF_8))
                    out.write("Content-Type: image/jpeg\r\n\r\n".toByteArray(Charsets.UTF_8))
                    out.write(referenceJpeg)
                    out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                if (code !in 200..299 || isCancelled()) {
                    ImageHttpResult(null, code)
                } else {
                    ImageHttpResult(parseAndSanitizeImageResponse(conn, isCancelled), code)
                }
            } catch (_: Exception) {
                ImageHttpResult(null, null)
            } finally {
                runCatching { conn?.disconnect() }
            }
            if (lastResult.bytes != null) return lastResult
            if (lastResult.statusCode != 404 && lastResult.statusCode != 405) return lastResult
        }
        return lastResult
    }

    private fun parseAndSanitizeImageResponse(
        conn: HttpURLConnection,
        isCancelled: () -> Boolean,
    ): ByteArray? {
        val bodyBytes = readBounded(conn, MAX_RESPONSE_BYTES) ?: return null
        if (isCancelled()) return null
        val obj = JSON.parseObject(bodyBytes.toString(Charsets.UTF_8))
        val data = obj["data"] as? List<*> ?: return null
        val first = data.firstOrNull() as? Map<*, *> ?: return null
        val b64 = (first["b64_json"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        val rawImage = if (b64 != null) {
            runCatching { Base64.getMimeDecoder().decode(b64) }.getOrNull()
        } else {
            val imageUrl = (first["url"] as? String)?.trim()?.takeIf { ProactiveUrlPolicy.isAllowedHttpsUrl(it) }
                ?: return null
            downloadBoundedImage(imageUrl, isCancelled)
        } ?: return null
        if (rawImage.isEmpty() || rawImage.size > MAX_IMAGE_BYTES) return null
        return imageSanitizer(rawImage)
    }

    private fun downloadBoundedImage(url: String, isCancelled: () -> Boolean): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = connectionFactory(URL(url)).apply {
                requestMethod = "GET"
                connectTimeout = 8_000
                readTimeout = 20_000
                instanceFollowRedirects = false
            }
            if (conn.responseCode !in 200..299 || isCancelled()) return null
            readBounded(conn, MAX_IMAGE_BYTES)
        } catch (_: Exception) {
            null
        } finally {
            runCatching { conn?.disconnect() }
        }
    }

    private fun sizeFor(aspectRatio: VideoAspectRatio): String = when (aspectRatio) {
        VideoAspectRatio.PORTRAIT_9_16 -> "1024x1536"
        VideoAspectRatio.LANDSCAPE_16_9 -> "1536x1024"
        VideoAspectRatio.SQUARE_1_1 -> "1024x1024"
    }

    private fun readBounded(conn: HttpURLConnection, limit: Int): ByteArray? = conn.inputStream.use { input ->
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            total += read
            if (total > limit) return null
            out.write(buf, 0, read)
        }
        out.toByteArray()
    }

    private fun candidateBaseUrls(raw: String): List<String> {
        val trimmed = raw.trim().trimEnd('/')
        return if (trimmed.endsWith("/v1")) listOf(trimmed) else listOf("$trimmed/v1", trimmed)
    }

    private fun sha16(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xFF) }
            .take(16)

    companion object {
        private val JSON = StrictJsonCodec(maxDepth = 12, rejectDuplicateKeys = true)
        const val MAX_CHAT_PROMPT_CHARS = 600
        const val MAX_IMAGE_BYTES = 6 * 1024 * 1024
        const val MAX_RESPONSE_BYTES = 9 * 1024 * 1024
        private val FALLBACK_TO_GENERATE_CODES = setOf(400, 404, 405, 501)
    }
}
