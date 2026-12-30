package org.mobileagent.v2.app.video

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Five BYOK cloud-video presets. `LOCAL_ONLY` is the fail-closed default: no third-party
 * endpoint, no API key, zero network I/O. The four remote presets cover the mainstream
 * async video dialects (OpenAI-compatible Sora / relays, Volcengine Ark Seedance,
 * Alibaba DashScope Wan, Kling + custom third-party async protocol).
 */
enum class CloudVideoPreset(
    val wireName: String,
    val labelZh: String,
    val defaultBaseUrl: String,
    val defaultModel: String,
) {
    LOCAL_ONLY("local_only", "仅本机离线（免费）", "", ""),
    OPENAI_COMPAT("openai_compat", "OpenAI 兼容接口（含第三方中转）", "https://api.openai.com/v1", "sora-2"),
    VOLCENGINE_SEEDANCE(
        "volcengine_seedance",
        "火山方舟 · 即梦 Seedance",
        "https://ark.cn-beijing.volces.com/api/v3",
        "doubao-seedance-1-0-pro-250528",
    ),
    DASHSCOPE_WAN(
        "dashscope_wan",
        "阿里云百炼 · 通义万相 Wan",
        "https://dashscope.aliyuncs.com/api/v1",
        "wan2.1-t2v-turbo",
    ),
    KLING_COMPAT("kling_compat", "可灵 / 自定义第三方异步协议", "https://api.klingai.com/v1", "kling-v2-master"),
    ;

    companion object {
        /** Lenient parse with fail-closed fallback to [LOCAL_ONLY] for null / unknown / legacy values. */
        fun parse(raw: String?): CloudVideoPreset {
            val value = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            if (value.isEmpty()) return LOCAL_ONLY
            entries.firstOrNull { it.wireName == value || it.name.lowercase(Locale.ROOT) == value }?.let { return it }
            return when (value) {
                "openai", "sora", "sora2", "relay", "third_party", "custom_openai" -> OPENAI_COMPAT
                "volcengine", "ark", "seedance", "doubao", "doubao_seedance" -> VOLCENGINE_SEEDANCE
                "dashscope", "wan", "qwen", "aliyun", "bailian", "tongyi" -> DASHSCOPE_WAN
                "kling", "keling", "custom", "custom_async" -> KLING_COMPAT
                else -> LOCAL_ONLY
            }
        }
    }
}

/** Runtime BYOK cloud video endpoint configuration resolved from the encrypted local store. */
data class VideoCloudProviderConfig(
    val preset: CloudVideoPreset = CloudVideoPreset.LOCAL_ONLY,
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val reuseMainApiKey: Boolean = true,
) {
    fun resolvedBaseUrl(): String = baseUrl.trim().ifEmpty { preset.defaultBaseUrl }.trim().trimEnd('/')

    fun resolvedModel(): String = model.trim().ifEmpty { preset.defaultModel }.trim()

    companion object {
        const val DEFAULT_LOOK = "abel_warm_film"
        const val DEFAULT_OVERLAY_FX = "none"

        /**
         * Builds a config from decrypted settings fields. Blank service URL / model names fall back
         * to the chosen preset's defaults; the key is either the dedicated video key or the main
         * model key when "复用主模型密钥" is on.
         */
        fun fromSettings(
            presetRaw: String?,
            baseUrl: String?,
            model: String?,
            mainApiKey: String?,
            videoApiKey: String?,
            reuseMainApiKey: Boolean,
        ): VideoCloudProviderConfig {
            val preset = CloudVideoPreset.parse(presetRaw)
            val chosenKey = if (reuseMainApiKey) {
                mainApiKey.orEmpty().trim()
            } else {
                videoApiKey.orEmpty().trim()
            }
            return VideoCloudProviderConfig(
                preset = preset,
                baseUrl = baseUrl.orEmpty().trim(),
                apiKey = chosenKey,
                model = model.orEmpty().trim(),
                reuseMainApiKey = reuseMainApiKey,
            )
        }
    }
}

/**
 * Multi-dialect BYOK cloud video client shared by the video studio manager and the chat tools.
 *
 * Safety / cost guardrails (all fail-closed):
 * - `localOnly = true` short-circuits before any config read or HTTP call (hard block).
 * - Every endpoint (submit / poll / download) must pass [ProactiveUrlPolicy.isAllowedHttpsUrl]
 *   (HTTPS only, no localhost / private / link-local hosts, no embedded credentials).
 * - Global emergency stop and the caller's `isCancelled` predicate are checked before submit and
 *   before every poll / download step.
 * - Generated clips are cached under `cacheDir/clip_<sha256[:16]>.mp4` keyed by preset + base URL +
 *   model + aspect ratio + duration + prompt + optional reference image, so re-editing one slide
 *   reuses every already-generated clip and never pays for a duplicate job.
 * - Downloads are streamed to a temp file with a 30 MB hard cap and atomically moved into place.
 */
class MultiDialectCloudVideoClient(
    private val configProvider: () -> VideoCloudProviderConfig?,
    private val connectionFactory: (URL) -> HttpURLConnection = { url ->
        (url.openConnection() as HttpURLConnection)
    },
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val maxPolls: Int = DEFAULT_MAX_POLLS,
    private val sleeper: (Long) -> Unit = { ms -> if (ms > 0L) Thread.sleep(ms) },
    private val downloadLimitBytes: Long = MAX_CLIP_BYTES,
    private val emergencyStopCheck: () -> Boolean = { EmergencyStopBus.GLOBAL.isKilled() },
) : CloudVideoProvider {

    private val pollPathMemory = ConcurrentHashMap<String, String>()

    override val providerId: String
        get() = configProvider()?.preset?.wireName ?: PROVIDER_ID

    override val endpointBaseUrl: String
        get() = configProvider()?.resolvedBaseUrl().orEmpty()

    // ---------------------------------------------------------------------------------------
    // CloudVideoProvider (storyboard-level async job)
    // ---------------------------------------------------------------------------------------

    override fun submit(request: VideoStoryboardRequest): CloudVideoSubmission {
        if (request.localOnly) {
            return CloudVideoSubmission.Rejected(
                VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY,
                "当前内容仅限本地处理，严禁发送到云端视频服务。",
            )
        }
        if (emergencyStopCheck()) {
            return CloudVideoSubmission.Rejected(
                VideoStoryboardPolicy.ERR_ESTOP,
                "全局急停已触发，已中止云端视频提交。",
            )
        }
        val cfg = configProvider()
            ?: return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "尚未配置云端视频服务。")
        val dialect = dialectOf(cfg.preset)
            ?: return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "当前为仅本机离线模式，未启用云端视频。")
        val baseUrl = cfg.resolvedBaseUrl()
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(baseUrl)) {
            return CloudVideoSubmission.Rejected(ERR_ENDPOINT_BLOCKED, "云端服务地址不安全或不可用，已拒绝连接。")
        }
        val apiKey = cfg.apiKey.trim()
        if (apiKey.isEmpty() || apiKey.any(Char::isISOControl)) {
            return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "缺少云端视频服务密钥。")
        }
        val model = cfg.resolvedModel()
        if (model.isEmpty()) {
            return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "缺少云端视频模型名称。")
        }
        val prompt = storyboardToPrompt(request)
        if (prompt.isEmpty()) {
            return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_INVALID_SLIDES, "分镜内容为空，无法生成云端视频。")
        }
        if (VideoStoryboardPolicy.containsUnsafeText(prompt)) {
            return CloudVideoSubmission.Rejected(VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET, "分镜文案包含敏感信息，已拒绝发送云端。")
        }
        val durationSec = ((request.slides.firstOrNull()?.durationMs ?: DEFAULT_DURATION_SEC * 1_000L) / 1_000L)
            .toInt()
            .coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
        val submitted = submitJob(dialect, baseUrl, apiKey, model, prompt, request.aspectRatio, durationSec, null)
            ?: return CloudVideoSubmission.Rejected(ERR_SUBMIT_FAILED, "云端视频任务提交失败，请检查服务地址、密钥与模型名称。")
        submitted.pollPath?.let { pollPathMemory[submitted.remoteJobId] = it }
        return CloudVideoSubmission.Accepted(submitted.remoteJobId, providerId)
    }

    override fun poll(remoteJobId: String): CloudVideoPollResult {
        val cleanId = remoteJobId.trim()
        if (cleanId.isEmpty() || cleanId.length > MAX_REMOTE_JOB_ID_CHARS ||
            cleanId.any { it.isWhitespace() || it == '/' || it == '?' || it == '#' || it == '&' || Character.isISOControl(it) }
        ) {
            return CloudVideoPollResult.Failed(ERR_INVALID_REMOTE_ID, "云端任务编号不合法。")
        }
        if (emergencyStopCheck()) {
            return CloudVideoPollResult.Failed(VideoStoryboardPolicy.ERR_ESTOP, "全局急停已触发，已中止云端视频查询。")
        }
        val cfg = configProvider()
            ?: return CloudVideoPollResult.Failed(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "尚未配置云端视频服务。")
        val dialect = dialectOf(cfg.preset)
            ?: return CloudVideoPollResult.Failed(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "当前为仅本机离线模式，未启用云端视频。")
        val baseUrl = cfg.resolvedBaseUrl()
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(baseUrl)) {
            return CloudVideoPollResult.Failed(ERR_ENDPOINT_BLOCKED, "云端服务地址不安全或不可用，已拒绝连接。")
        }
        val apiKey = cfg.apiKey.trim()
        if (apiKey.isEmpty() || apiKey.any(Char::isISOControl)) {
            return CloudVideoPollResult.Failed(VideoStoryboardPolicy.ERR_CLOUD_UNCONFIGURED, "缺少云端视频服务密钥。")
        }
        return when (val outcome = pollJob(dialect, baseUrl, apiKey, cleanId, pollPathMemory[cleanId])) {
            is PollOutcome.Pending -> CloudVideoPollResult.Pending(outcome.progressPercent)
            is PollOutcome.Ready -> CloudVideoPollResult.Ready(outcome.downloadHttpsUrl)
            is PollOutcome.Failed -> CloudVideoPollResult.Failed(
                outcome.errorCode.ifEmpty { ERR_POLL_FAILED },
                "云端视频任务尚未就绪或已失败，请稍后重试。",
            )
        }
    }

    // ---------------------------------------------------------------------------------------
    // Slide clip generation (submit -> poll -> download) with SHA-256 content-hash cache
    // ---------------------------------------------------------------------------------------

    /**
     * Generates (or reuses from cache) one cloud-rendered slide clip.
     *
     * @return absolute path of `cacheDir/clip_<sha16>.mp4`, or `null` on any block / failure.
     */
    fun generateSlideClip(
        prompt: String,
        aspectRatio: VideoAspectRatio,
        durationSec: Int,
        cacheDir: File,
        localOnly: Boolean,
        refImageBase64: String? = null,
        isCancelled: () -> Boolean = { false },
    ): String? {
        // Hard block: never read config, never open a socket when localOnly is set.
        if (localOnly) return null
        if (isStopped(isCancelled)) return null
        val cfg = configProvider() ?: return null
        val dialect = dialectOf(cfg.preset) ?: return null
        val baseUrl = cfg.resolvedBaseUrl()
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(baseUrl)) return null
        val apiKey = cfg.apiKey.trim()
        if (apiKey.isEmpty() || apiKey.any(Char::isISOControl)) return null
        val model = cfg.resolvedModel()
        if (model.isEmpty()) return null
        val cleanPrompt = prompt.trim().take(MAX_PROMPT_CHARS)
        if (cleanPrompt.isEmpty()) return null
        if (VideoStoryboardPolicy.containsUnsafeText(cleanPrompt)) return null
        val safeDuration = durationSec.coerceIn(MIN_DURATION_SEC, MAX_DURATION_SEC)
        val cleanRef = refImageBase64?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_REF_B64_CHARS)

        val cacheKey = sha256Hex(
            listOf(
                cfg.preset.wireName,
                baseUrl,
                model,
                aspectRatio.name,
                safeDuration.toString(),
                cleanPrompt,
                cleanRef.orEmpty(),
            ).joinToString("\u0001"),
        ).take(CACHE_HASH_PREFIX_CHARS)
        return try {
            if (!cacheDir.isDirectory && !cacheDir.mkdirs()) return null
            val cacheFile = File(cacheDir, "clip_$cacheKey.mp4")
            if (isUsableClipFile(cacheFile)) return cacheFile.path
            if (isStopped(isCancelled)) return null

            val submitted = submitJob(dialect, baseUrl, apiKey, model, cleanPrompt, aspectRatio, safeDuration, cleanRef)
                ?: return null
            val remoteJobId = submitted.remoteJobId
            val pollPath = submitted.pollPath
            var polls = 0
            while (polls < maxPolls) {
                if (isStopped(isCancelled)) return null
                when (val outcome = pollJob(dialect, baseUrl, apiKey, remoteJobId, pollPath)) {
                    is PollOutcome.Ready -> {
                        val downloadUrl = outcome.downloadHttpsUrl
                        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(downloadUrl)) return null
                        if (isStopped(isCancelled)) return null
                        val tempFile = File(cacheDir, "clip_$cacheKey.part")
                        val downloaded = downloadClip(downloadUrl, apiKey, baseUrl, tempFile, cacheFile)
                        return if (downloaded && isUsableClipFile(cacheFile)) cacheFile.path else null
                    }
                    is PollOutcome.Failed -> return null
                    is PollOutcome.Pending -> {
                        polls++
                        if (polls >= maxPolls) break
                        if (pollIntervalMs > 0L) runCatching { sleeper(pollIntervalMs) }
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isStopped(isCancelled: () -> Boolean): Boolean =
        runCatching { isCancelled() }.getOrDefault(true) || runCatching { emergencyStopCheck() }.getOrDefault(true)

    private fun isUsableClipFile(file: File): Boolean =
        file.isFile && file.length() > MIN_CLIP_BYTES

    // ---------------------------------------------------------------------------------------
    // Dialect request builders
    // ---------------------------------------------------------------------------------------

    private fun buildSubmitRequest(
        dialect: Dialect,
        baseUrl: String,
        model: String,
        prompt: String,
        aspectRatio: VideoAspectRatio,
        durationSec: Int,
        refImageBase64: String?,
    ): SubmitRequest = when (dialect) {
        Dialect.OPENAI_COMPAT -> {
            val payload = linkedMapOf<String, Any?>(
                "model" to model,
                "prompt" to prompt,
                "size" to openAiSize(aspectRatio),
                "seconds" to durationSec.toString(),
            ).apply {
                if (refImageBase64 != null) put("input_reference", "data:image/jpeg;base64,$refImageBase64")
            }
            SubmitRequest(endpoint(baseUrl, "videos"), StrictJsonCodec.encode(payload), emptyMap())
        }
        Dialect.VOLCENGINE_SEEDANCE -> {
            val content = mutableListOf<Any?>(
                linkedMapOf<String, Any?>("type" to "text", "text" to prompt),
            )
            if (refImageBase64 != null) {
                content += linkedMapOf<String, Any?>(
                    "type" to "image_url",
                    "image_url" to linkedMapOf<String, Any?>("url" to "data:image/jpeg;base64,$refImageBase64"),
                )
            }
            val payload = linkedMapOf<String, Any?>(
                "model" to model,
                "content" to content,
                "ratio" to aspectLabel(aspectRatio),
                "duration" to durationSec,
            )
            SubmitRequest(endpoint(baseUrl, "contents/generations/tasks"), StrictJsonCodec.encode(payload), emptyMap())
        }
        Dialect.DASHSCOPE_WAN -> {
            val input = linkedMapOf<String, Any?>("prompt" to prompt)
            if (refImageBase64 != null) input["img_url"] = "data:image/jpeg;base64,$refImageBase64"
            val payload = linkedMapOf<String, Any?>(
                "model" to model,
                "input" to input,
                "parameters" to linkedMapOf<String, Any?>(
                    "size" to dashScopeSize(aspectRatio),
                    "duration" to durationSec,
                ),
            )
            SubmitRequest(
                endpoint(baseUrl, "services/aigc/video-generation/video-synthesis"),
                StrictJsonCodec.encode(payload),
                mapOf("X-DashScope-Async" to "enable"),
            )
        }
        Dialect.KLING_COMPAT -> {
            val pathKind = if (refImageBase64 != null) "image2video" else "text2video"
            val payload = linkedMapOf<String, Any?>(
                "model_name" to model,
                "prompt" to prompt,
                "aspect_ratio" to aspectLabel(aspectRatio),
                "duration" to durationSec,
            ).apply {
                if (refImageBase64 != null) put("image", refImageBase64)
            }
            SubmitRequest(endpoint(baseUrl, "videos/$pathKind"), StrictJsonCodec.encode(payload), emptyMap())
        }
    }

    private fun submitJob(
        dialect: Dialect,
        baseUrl: String,
        apiKey: String,
        model: String,
        prompt: String,
        aspectRatio: VideoAspectRatio,
        durationSec: Int,
        refImageBase64: String?,
    ): PollPathAwareSubmit? {
        val request = buildSubmitRequest(dialect, baseUrl, model, prompt, aspectRatio, durationSec, refImageBase64)
        val response = sendText(request.url, "POST", request.payload, apiKey, request.headers) ?: return null
        if (response.code !in 200..299) return null
        val map = parseJsonObject(response.body) ?: return null
        return when (dialect) {
            Dialect.OPENAI_COMPAT -> {
                val id = firstString(map, "id", "task_id", "request_id") ?: return null
                PollPathAwareSubmit(id, null)
            }
            Dialect.VOLCENGINE_SEEDANCE -> {
                val id = firstString(map, "id", "task_id") ?: return null
                PollPathAwareSubmit(id, null)
            }
            Dialect.DASHSCOPE_WAN -> {
                val output = asMap(map["output"]) ?: return null
                val id = firstString(output, "task_id", "taskId") ?: return null
                PollPathAwareSubmit(id, null)
            }
            Dialect.KLING_COMPAT -> {
                val data = asMap(map["data"]) ?: map
                val id = firstString(data, "task_id", "job_id", "id") ?: return null
                PollPathAwareSubmit(id, if (refImageBase64 != null) "image2video" else "text2video")
            }
        }
    }

    // ---------------------------------------------------------------------------------------
    // Dialect polling
    // ---------------------------------------------------------------------------------------

    private fun pollJob(
        dialect: Dialect,
        baseUrl: String,
        apiKey: String,
        remoteJobId: String,
        pollPath: String?,
    ): PollOutcome {
        val url = when (dialect) {
            Dialect.OPENAI_COMPAT -> endpoint(baseUrl, "videos/$remoteJobId")
            Dialect.VOLCENGINE_SEEDANCE -> endpoint(baseUrl, "contents/generations/tasks/$remoteJobId")
            Dialect.DASHSCOPE_WAN -> endpoint(baseUrl, "tasks/$remoteJobId")
            Dialect.KLING_COMPAT -> endpoint(baseUrl, "videos/${pollPath ?: "text2video"}/$remoteJobId")
        }
        val response = sendText(url, "GET", null, apiKey)
            ?: return PollOutcome.Failed(ERR_POLL_FAILED)
        if (response.code !in 200..299) {
            return when (response.code) {
                400, 401, 403, 404, 410 -> PollOutcome.Failed("http_${response.code}")
                else -> PollOutcome.Pending(0)
            }
        }
        val map = parseJsonObject(response.body) ?: return PollOutcome.Failed(ERR_BAD_RESPONSE)
        return when (dialect) {
            Dialect.OPENAI_COMPAT -> parseOpenAiPoll(map, baseUrl, remoteJobId)
            Dialect.VOLCENGINE_SEEDANCE -> parseSeedancePoll(map)
            Dialect.DASHSCOPE_WAN -> parseDashScopePoll(map)
            Dialect.KLING_COMPAT -> parseKlingPoll(map)
        }
    }

    private fun parseOpenAiPoll(map: Map<String, Any?>, baseUrl: String, remoteJobId: String): PollOutcome {
        val status = firstString(map, "status")?.lowercase(Locale.ROOT).orEmpty()
        val progress = intOf(map["progress"])?.coerceIn(0, 100) ?: 0
        return when (status) {
            "completed", "succeeded", "success", "ready", "done" -> {
                val output = asMap(map["output"])
                val declared = firstString(map, "video_url", "url")
                    ?: output?.let { firstString(it, "video_url", "url") }
                val downloadUrl = if (declared != null) {
                    if (!ProactiveUrlPolicy.isAllowedHttpsUrl(declared)) return PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                    declared
                } else {
                    endpoint(baseUrl, "videos/$remoteJobId/content")
                }
                if (!ProactiveUrlPolicy.isAllowedHttpsUrl(downloadUrl)) {
                    PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                } else {
                    PollOutcome.Ready(downloadUrl)
                }
            }
            "failed", "error", "cancelled", "canceled", "expired" -> PollOutcome.Failed(ERR_REMOTE_FAILED)
            else -> PollOutcome.Pending(progress)
        }
    }

    private fun parseSeedancePoll(map: Map<String, Any?>): PollOutcome {
        val status = firstString(map, "status")?.lowercase(Locale.ROOT).orEmpty()
        return when (status) {
            "succeeded", "success", "completed" -> {
                val content = asMap(map["content"])
                val url = firstString(content, "video_url") ?: firstString(map, "video_url")
                    ?: return PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) {
                    PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                } else {
                    PollOutcome.Ready(url)
                }
            }
            "failed", "cancelled", "canceled", "expired" -> PollOutcome.Failed(ERR_REMOTE_FAILED)
            else -> PollOutcome.Pending(intOf(map["progress"])?.coerceIn(0, 100) ?: 0)
        }
    }

    private fun parseDashScopePoll(map: Map<String, Any?>): PollOutcome {
        val output = asMap(map["output"]) ?: return PollOutcome.Failed(ERR_BAD_RESPONSE)
        val status = firstString(output, "task_status")?.uppercase(Locale.ROOT).orEmpty()
        return when (status) {
            "SUCCEEDED" -> {
                val results = asMap(output["results"])
                val url = firstString(output, "video_url")
                    ?: results?.let { firstString(it, "video_url", "url") }
                    ?: return PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) {
                    PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                } else {
                    PollOutcome.Ready(url)
                }
            }
            "FAILED", "CANCELED", "CANCELLED", "UNKNOWN" -> PollOutcome.Failed(ERR_REMOTE_FAILED)
            else -> PollOutcome.Pending(intOf(output["progress"])?.coerceIn(0, 100) ?: 0)
        }
    }

    private fun parseKlingPoll(map: Map<String, Any?>): PollOutcome {
        val data = asMap(map["data"]) ?: map
        val status = firstString(data, "task_status")?.lowercase(Locale.ROOT).orEmpty()
        return when (status) {
            "succeed", "succeeded", "completed", "success" -> {
                val result = asMap(data["task_result"])
                val videos = result?.get("videos") as? List<*>
                val first = asMap(videos?.firstOrNull())
                val url = firstString(first, "url")
                    ?: firstString(data, "video_url", "url")
                    ?: return PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) {
                    PollOutcome.Failed(ERR_DOWNLOAD_BLOCKED)
                } else {
                    PollOutcome.Ready(url)
                }
            }
            "failed", "fail", "cancelled", "canceled", "error" -> PollOutcome.Failed(ERR_REMOTE_FAILED)
            else -> PollOutcome.Pending(0)
        }
    }

    // ---------------------------------------------------------------------------------------
    // HTTP plumbing (bounded, HTTPS-only, no redirects)
    // ---------------------------------------------------------------------------------------

    private fun sendText(
        url: String,
        method: String,
        body: String?,
        apiKey: String,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpTextResult? {
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) return null
        return try {
            val conn = connectionFactory(URL(url))
            try {
                conn.requestMethod = method
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = READ_TIMEOUT_MS
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept", "application/json")
                if (apiKey.isNotBlank()) conn.setRequestProperty("Authorization", "Bearer $apiKey")
                for ((name, value) in extraHeaders) conn.setRequestProperty(name, value)
                if (body != null) {
                    val bytes = body.toByteArray(Charsets.UTF_8)
                    conn.doOutput = true
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    runCatching { conn.setFixedLengthStreamingMode(bytes.size) }
                    conn.outputStream.use { it.write(bytes) }
                }
                val code = conn.responseCode
                val stream: InputStream? = if (code in 200..299) {
                    runCatching { conn.inputStream }.getOrNull()
                } else {
                    runCatching { conn.errorStream }.getOrNull() ?: runCatching { conn.inputStream }.getOrNull()
                }
                val text = stream?.use { boundedReadText(it, MAX_JSON_RESPONSE_BYTES) }.orEmpty()
                HttpTextResult(code, text)
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun boundedReadText(stream: InputStream, limitBytes: Long): String {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val read = stream.read(buffer)
            if (read < 0) break
            total += read
            if (total > limitBytes) break
            out.write(buffer, 0, read)
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun downloadClip(
        url: String,
        apiKey: String,
        baseUrl: String,
        tempFile: File,
        targetFile: File,
    ): Boolean {
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(url)) return false
        var ok = false
        try {
            val conn = connectionFactory(URL(url))
            try {
                conn.requestMethod = "GET"
                conn.connectTimeout = CONNECT_TIMEOUT_MS
                conn.readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                conn.useCaches = false
                conn.instanceFollowRedirects = false
                conn.setRequestProperty("Accept", "video/mp4,video/*;q=0.9,*/*;q=0.5")
                if (apiKey.isNotBlank() && sameHost(url, baseUrl)) {
                    conn.setRequestProperty("Authorization", "Bearer $apiKey")
                }
                val code = conn.responseCode
                if (code !in 200..299) return false
                val declared = runCatching { conn.contentLengthLong }.getOrDefault(-1L)
                if (declared > downloadLimitBytes) return false
                var total = 0L
                var exceeded = false
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { output ->
                        val buffer = ByteArray(16 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            total += read
                            if (total > downloadLimitBytes) {
                                exceeded = true
                                break
                            }
                            output.write(buffer, 0, read)
                        }
                    }
                }
                ok = !exceeded && total > MIN_CLIP_BYTES
            } finally {
                runCatching { conn.disconnect() }
            }
        } catch (_: Throwable) {
            ok = false
        }
        if (!ok) {
            runCatching { tempFile.delete() }
            return false
        }
        val moved = runCatching {
            if (targetFile.exists()) targetFile.delete()
            tempFile.renameTo(targetFile)
        }.getOrDefault(false)
        if (moved) return true
        val copied = runCatching {
            tempFile.copyTo(targetFile, overwrite = true)
            tempFile.delete()
            targetFile.isFile && targetFile.length() > MIN_CLIP_BYTES
        }.getOrDefault(false)
        if (!copied) runCatching { tempFile.delete() }
        return copied
    }

    // ---------------------------------------------------------------------------------------
    // Small helpers
    // ---------------------------------------------------------------------------------------

    private fun dialectOf(preset: CloudVideoPreset): Dialect? = when (preset) {
        CloudVideoPreset.LOCAL_ONLY -> null
        CloudVideoPreset.OPENAI_COMPAT -> Dialect.OPENAI_COMPAT
        CloudVideoPreset.VOLCENGINE_SEEDANCE -> Dialect.VOLCENGINE_SEEDANCE
        CloudVideoPreset.DASHSCOPE_WAN -> Dialect.DASHSCOPE_WAN
        CloudVideoPreset.KLING_COMPAT -> Dialect.KLING_COMPAT
    }

    private fun endpoint(baseUrl: String, path: String): String =
        baseUrl.trimEnd('/') + "/" + path.trimStart('/')

    private fun storyboardToPrompt(request: VideoStoryboardRequest): String = buildString {
        append(request.title.trim().take(VideoStoryboardPolicy.MAX_TITLE_CHARS))
        request.slides.take(MAX_PROMPT_SLIDES).forEachIndexed { index, slide ->
            val visual = slide.visualPrompt?.trim()?.takeIf { it.isNotEmpty() }
                ?: slide.title.trim().take(VideoStoryboardPolicy.MAX_TITLE_CHARS)
            if (visual.isNotEmpty()) {
                append('\n')
                append(index + 1)
                append(". ")
                append(visual)
                if (slide.body.isNotBlank()) {
                    append(" — ")
                    append(slide.body.trim().take(120))
                }
            }
        }
    }.trim().take(MAX_PROMPT_CHARS)

    private fun aspectLabel(aspect: VideoAspectRatio): String = when (aspect) {
        VideoAspectRatio.PORTRAIT_9_16 -> "9:16"
        VideoAspectRatio.LANDSCAPE_16_9 -> "16:9"
        VideoAspectRatio.SQUARE_1_1 -> "1:1"
    }

    private fun openAiSize(aspect: VideoAspectRatio): String = when (aspect) {
        VideoAspectRatio.PORTRAIT_9_16 -> "720x1280"
        VideoAspectRatio.LANDSCAPE_16_9 -> "1280x720"
        VideoAspectRatio.SQUARE_1_1 -> "1024x1024"
    }

    private fun dashScopeSize(aspect: VideoAspectRatio): String = when (aspect) {
        VideoAspectRatio.PORTRAIT_9_16 -> "720*1280"
        VideoAspectRatio.LANDSCAPE_16_9 -> "1280*720"
        VideoAspectRatio.SQUARE_1_1 -> "1024*1024"
    }

    private fun sameHost(a: String, b: String): Boolean {
        val hostA = runCatching { URL(a).host?.lowercase(Locale.ROOT) }.getOrNull()
        val hostB = runCatching { URL(b).host?.lowercase(Locale.ROOT) }.getOrNull()
        return !hostA.isNullOrEmpty() && hostA == hostB
    }

    private fun parseJsonObject(raw: String): Map<String, Any?>? =
        runCatching { JSON.parseObject(raw) }.getOrNull()

    private fun asMap(raw: Any?): Map<String, Any?>? {
        @Suppress("UNCHECKED_CAST")
        return raw as? Map<String, Any?>
    }

    private fun firstString(map: Map<String, Any?>?, vararg keys: String): String? {
        if (map == null) return null
        for (key in keys) {
            val value = (map[key] as? String)?.trim()
            if (!value.isNullOrEmpty()) return value
        }
        return null
    }

    private fun intOf(raw: Any?): Int? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asIntOrNull() ?: raw.asDoubleOrNull()?.toInt()
        is Number -> raw.toInt()
        is String -> raw.trim().toIntOrNull()
        else -> null
    }

    private fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            builder.append(String.format(Locale.ROOT, "%02x", byte.toInt() and 0xFF))
        }
        return builder.toString()
    }

    private enum class Dialect { OPENAI_COMPAT, VOLCENGINE_SEEDANCE, DASHSCOPE_WAN, KLING_COMPAT }

    private data class SubmitRequest(
        val url: String,
        val payload: String,
        val headers: Map<String, String>,
    )

    private data class PollPathAwareSubmit(val remoteJobId: String, val pollPath: String?)

    private data class HttpTextResult(val code: Int, val body: String)

    private sealed interface PollOutcome {
        data class Pending(val progressPercent: Int) : PollOutcome
        data class Ready(val downloadHttpsUrl: String) : PollOutcome
        data class Failed(val errorCode: String) : PollOutcome
    }

    companion object {
        const val PROVIDER_ID = "multi_dialect_cloud_video"
        const val DEFAULT_POLL_INTERVAL_MS = 2_500L
        const val DEFAULT_MAX_POLLS = 120
        const val MAX_CLIP_BYTES = 30L * 1024L * 1024L
        const val MAX_PROMPT_CHARS = 1_200
        const val MAX_REF_B64_CHARS = 2_000_000
        const val MAX_JSON_RESPONSE_BYTES = 512L * 1024L
        const val MAX_REMOTE_JOB_ID_CHARS = 128
        const val MIN_DURATION_SEC = 2
        const val MAX_DURATION_SEC = 12
        const val DEFAULT_DURATION_SEC = 5
        const val CACHE_HASH_PREFIX_CHARS = 16
        const val MIN_CLIP_BYTES = 64L
        const val MAX_PROMPT_SLIDES = 3
        const val ERR_ENDPOINT_BLOCKED = "CLOUD_ENDPOINT_BLOCKED"
        const val ERR_SUBMIT_FAILED = "CLOUD_SUBMIT_FAILED"
        const val ERR_POLL_FAILED = "CLOUD_POLL_FAILED"
        const val ERR_BAD_RESPONSE = "CLOUD_BAD_RESPONSE"
        const val ERR_REMOTE_FAILED = "CLOUD_REMOTE_FAILED"
        const val ERR_DOWNLOAD_BLOCKED = "CLOUD_DOWNLOAD_BLOCKED"
        const val ERR_INVALID_REMOTE_ID = "INVALID_REMOTE_JOB_ID"
        private const val CONNECT_TIMEOUT_MS = 20_000
        private const val READ_TIMEOUT_MS = 60_000
        private const val DOWNLOAD_READ_TIMEOUT_MS = 120_000
        private val JSON = StrictJsonCodec(maxDepth = 24, rejectDuplicateKeys = false)
    }
}