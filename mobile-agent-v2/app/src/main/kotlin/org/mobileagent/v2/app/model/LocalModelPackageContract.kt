package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.voice.plugins.ApprovalVoicePackContract
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackFile
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.net.URI
import java.util.Locale

enum class LocalModelCategory(
    val dirName: String,
    val wireName: String,
    val labelZh: String,
) {
    VOICEPRINT("voiceprint", "VOICEPRINT", "声纹模型"),
    ASR("asr", "ASR", "语音识别模型"),
    EMBEDDING("embedding", "EMBEDDING", "端侧向量模型"),
    OFFLINE_LLM("llm", "OFFLINE_LLM", "离线百科大模型"),
    KNOWLEDGE_BASE("kb", "KNOWLEDGE_BASE", "离线百科知识库"),
    TTS("tts", "TTS", "离线神经配音"),
    ;

    companion object {
        fun fromWire(raw: String?): LocalModelCategory? {
            val clean = raw?.trim()?.uppercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireName == clean || it.dirName.equals(clean, ignoreCase = true) }
        }
    }
}

data class LocalModelFileArtifact(
    val fileName: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrls: List<String> = emptyList(),
    val alternateSha256s: Set<String> = emptySet(),
) {
    fun matchesDigest(actualSha256: String): Boolean {
        val normalized = actualSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_REGEX.matches(normalized)) return false
        // Fail-closed: an unverifiable blank digest must never match.
        if (sha256.isBlank()) return false
        return normalized == sha256.lowercase(Locale.ROOT) ||
            alternateSha256s.any { it.lowercase(Locale.ROOT) == normalized }
    }

    private companion object {
        val SHA256_REGEX = Regex("^[0-9a-f]{64}$")
    }
}

data class LocalModelPackageItem(
    val modelId: String,
    val category: LocalModelCategory,
    val displayName: String,
    val quantization: String,
    val sizeBytes: Long,
    val sha256: String,
    val downloadUrls: List<String>,
    val entryFiles: List<String>,
    val version: String = "v1",
    val summary: String = "",
    val embeddingDim: Int = 512,
    val fileArtifacts: List<LocalModelFileArtifact> = emptyList(),
    val marsOpsRelativePath: String = defaultMarsOpsRelativePath(category, modelId, entryFiles),
    val alternateSha256s: Set<String> = emptySet(),
    val maxSequenceLength: Int = 512,
    val poolingMode: String = "cls",
    val contextLength: Int = 4096,
    val minRamGb: Int = 0,
    val parameterBillions: Double = 0.0,
    val promptTemplate: String = "",
    val recommended: Boolean = false,
    val releasedAt: String = "",
    val tags: List<String> = emptyList(),
) {
    fun matchesDigest(actualSha256: String): Boolean {
        val normalized = actualSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_REGEX.matches(normalized)) return false
        // Fail-closed: an unverifiable blank digest must never match.
        if (sha256.isBlank()) return false
        return normalized == sha256.lowercase(Locale.ROOT) ||
            alternateSha256s.any { it.lowercase(Locale.ROOT) == normalized }
    }

    fun approxSizeMb(): Int {
        if (sizeBytes <= 0L) return 0
        return ((sizeBytes + BYTES_PER_MB / 2L) / BYTES_PER_MB).toInt().coerceAtLeast(1)
    }

    fun primaryOnnxFileName(): String? =
        entryFiles.firstOrNull { it.endsWith(".onnx", ignoreCase = true) } ?: entryFiles.firstOrNull()

    fun primaryGgufFileName(): String? =
        entryFiles.firstOrNull { it.endsWith(".gguf", ignoreCase = true) }

    fun primaryAssetFileName(): String? =
        entryFiles.firstOrNull { it.endsWith(".onnx", ignoreCase = true) }
            ?: entryFiles.firstOrNull { it.endsWith(".gguf", ignoreCase = true) }
            ?: entryFiles.firstOrNull { it.endsWith(".db", ignoreCase = true) }
            ?: entryFiles.firstOrNull()

    companion object {
        private const val BYTES_PER_MB = 1024L * 1024L
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun defaultMarsOpsRelativePath(
            category: LocalModelCategory,
            modelId: String,
            entryFiles: List<String>,
        ): String {
            val single = entryFiles.singleOrNull()
            val singleAsset = single != null && (
                single.endsWith(".onnx", ignoreCase = true) ||
                    single.endsWith(".gguf", ignoreCase = true) ||
                    single.endsWith(".db", ignoreCase = true)
                )
            val leaf = if (singleAsset) {
                single!!.substringAfterLast('/')
            } else {
                "$modelId.zip"
            }
            return "${category.dirName}/$modelId/$leaf"
        }
    }
}

data class LocalModelManifest(
    val schemaVersion: Int = 1,
    val models: List<LocalModelPackageItem>,
    val catalogRevision: Long = 0L,
    val publishedAtMs: Long = 0L,
    val signatureB64: String = "",
    val trustSource: String = "BUILTIN",
) {
    fun toJson(): String = StrictJsonCodec.encode(
        linkedMapOf<String, Any?>(
            "schemaVersion" to schemaVersion,
            "catalogRevision" to catalogRevision,
            "publishedAtMs" to publishedAtMs,
            "signatureB64" to signatureB64,
            "trustSource" to trustSource,
            "models" to models.map { item ->
                linkedMapOf<String, Any?>(
                    "modelId" to item.modelId,
                    "category" to item.category.wireName,
                    "displayName" to item.displayName,
                    "quantization" to item.quantization,
                    "sizeBytes" to item.sizeBytes,
                    "sha256" to item.sha256,
                    "downloadUrls" to item.downloadUrls,
                    "entryFiles" to item.entryFiles,
                    "version" to item.version,
                    "summary" to item.summary,
                    "embeddingDim" to item.embeddingDim,
                    "fileArtifacts" to item.fileArtifacts.map { artifact ->
                        linkedMapOf<String, Any?>(
                            "fileName" to artifact.fileName,
                            "sizeBytes" to artifact.sizeBytes,
                            "sha256" to artifact.sha256,
                            "downloadUrls" to artifact.downloadUrls,
                        )
                    },
                    "marsOpsRelativePath" to item.marsOpsRelativePath,
                    "maxSequenceLength" to item.maxSequenceLength,
                    "poolingMode" to item.poolingMode,
                    "contextLength" to item.contextLength,
                    "minRamGb" to item.minRamGb,
                    "parameterBillions" to item.parameterBillions,
                    "promptTemplate" to item.promptTemplate,
                    "recommended" to item.recommended,
                    "releasedAt" to item.releasedAt,
                    "tags" to item.tags,
                )
            },
        ),
    )

    fun modelsFor(category: LocalModelCategory): List<LocalModelPackageItem> =
        models.filter { it.category == category }

    fun find(category: LocalModelCategory, modelId: String?): LocalModelPackageItem? {
        val clean = modelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return models.firstOrNull { it.category == category && it.modelId == clean }
    }

    fun findById(modelId: String?): LocalModelPackageItem? {
        val clean = modelId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return models.firstOrNull { it.modelId == clean }
    }

    companion object {
        private val MODEL_ID_REGEX = Regex("^[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}$")
        private val SHA256_REGEX = Regex("^[0-9a-fA-F]{64}$")

        fun parseJson(rawJson: String): LocalModelManifest {
            val root = StrictJsonCodec().parseObject(rawJson)
            val schemaVersion = (root["schemaVersion"] as? JsonNumber)?.asIntOrNull()
                ?: (root["schema_version"] as? JsonNumber)?.asIntOrNull()
                ?: 1
            require(schemaVersion >= 1) { "invalid schemaVersion" }
            val rawModels = root["models"] as? List<*> ?: throw IllegalArgumentException("models must be an array")
            val parsed = rawModels.map { entry ->
                val obj = entry as? Map<*, *> ?: throw IllegalArgumentException("model item must be an object")
                parseModelItem(obj)
            }
            val catalogRevision = ((root["catalogRevision"] ?: root["catalog_revision"]) as? JsonNumber)
                ?.asLongOrNull()
                ?.takeIf { it >= 0L }
                ?: 0L
            val publishedAtMs = ((root["publishedAtMs"] ?: root["published_at_ms"]) as? JsonNumber)
                ?.asLongOrNull()
                ?.takeIf { it >= 0L }
                ?: 0L
            val signatureB64 = ((root["signatureB64"] ?: root["signature_b64"]) as? String)
                ?.trim()
                ?.take(16384)
                .orEmpty()
            val trustSource = ((root["trustSource"] ?: root["trust_source"]) as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: "BUILTIN"
            return LocalModelManifest(
                schemaVersion = schemaVersion,
                models = parsed,
                catalogRevision = catalogRevision,
                publishedAtMs = publishedAtMs,
                signatureB64 = signatureB64,
                trustSource = trustSource,
            )
        }

        private fun parseModelItem(obj: Map<*, *>): LocalModelPackageItem {
            val modelId = (obj["modelId"] ?: obj["model_id"]) as? String
                ?: throw IllegalArgumentException("missing modelId")
            require(MODEL_ID_REGEX.matches(modelId)) { "invalid modelId: $modelId" }

            val categoryRaw = obj["category"] as? String
                ?: throw IllegalArgumentException("missing category for $modelId")
            val category = LocalModelCategory.fromWire(categoryRaw)
                ?: throw IllegalArgumentException("unsupported category: $categoryRaw")

            val displayName = ((obj["displayName"] ?: obj["display_name"]) as? String)?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: throw IllegalArgumentException("missing displayName for $modelId")

            val quantization = ((obj["quantization"] ?: obj["spec"]) as? String)?.trim().orEmpty()
            val sizeBytes = ((obj["sizeBytes"] ?: obj["size_bytes"]) as? JsonNumber)?.asLongOrNull()
                ?: throw IllegalArgumentException("missing sizeBytes for $modelId")
            require(sizeBytes >= 0L) { "negative sizeBytes for $modelId" }

            val sha256 = (obj["sha256"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
            require(sha256.isEmpty() || SHA256_REGEX.matches(sha256)) { "invalid sha256 for $modelId" }

            val rawUrls = (obj["downloadUrls"] ?: obj["download_urls"]) as? List<*>
                ?: throw IllegalArgumentException("missing downloadUrls for $modelId")
            val downloadUrls = rawUrls.mapNotNull { raw ->
                val url = (raw as? String)?.trim() ?: return@mapNotNull null
                require(isSafeHttpUrl(url)) { "unsafe download URL for $modelId" }
                url
            }

            val rawEntries = (obj["entryFiles"] ?: obj["entry_files"]) as? List<*>
                ?: throw IllegalArgumentException("missing entryFiles for $modelId")
            val entryFiles = rawEntries.map { raw ->
                val rel = (raw as? String)?.trim() ?: throw IllegalArgumentException("invalid entryFile for $modelId")
                require(isSafeRelativeEntry(rel)) { "unsafe entryFile for $modelId" }
                rel.replace('\\', '/')
            }
            require(entryFiles.isNotEmpty()) { "entryFiles must not be empty for $modelId" }

            val version = (obj["version"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: "v1"
            val summary = (obj["summary"] as? String)?.trim().orEmpty()
            val embeddingDim = ((obj["embeddingDim"] ?: obj["embedding_dim"]) as? JsonNumber)?.asIntOrNull()
                ?.takeIf { it in 1..2048 }
                ?: 512
            val maxSequenceLength = ((obj["maxSequenceLength"] ?: obj["max_sequence_length"]) as? JsonNumber)
                ?.asIntOrNull()
                ?.takeIf { it in 2..512 }
                ?: 512
            val rawPooling = ((obj["poolingMode"] ?: obj["pooling_mode"]) as? String)
                ?.trim()
                ?.lowercase(Locale.ROOT)
            val poolingMode = if (rawPooling == "mean") "mean" else "cls"
            val contextLength = ((obj["contextLength"] ?: obj["context_length"]) as? JsonNumber)
                ?.asIntOrNull()
                ?.takeIf { it in 1..1_048_576 }
                ?: 4096
            val minRamGb = ((obj["minRamGb"] ?: obj["min_ram_gb"]) as? JsonNumber)
                ?.asIntOrNull()
                ?.takeIf { it >= 0 }
                ?: 0
            val parameterBillions = ((obj["parameterBillions"] ?: obj["parameter_billions"]) as? JsonNumber)
                ?.asDoubleOrNull()
                ?.takeIf { it.isFinite() && it >= 0.0 }
                ?: 0.0
            val promptTemplate = ((obj["promptTemplate"] ?: obj["prompt_template"]) as? String)
                ?.trim()
                .orEmpty()
            val recommended = (obj["recommended"] as? Boolean) ?: false
            val releasedAt = ((obj["releasedAt"] ?: obj["released_at"]) as? String)
                ?.trim()
                .orEmpty()
            val tags = (obj["tags"] as? List<*>)
                ?.mapNotNull { raw ->
                    (raw as? String)?.trim()?.takeIf { it.isNotEmpty() }
                }
                .orEmpty()
            val marsOpsRel = ((obj["marsOpsRelativePath"] ?: obj["mars_ops_relative_path"]) as? String)
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.also { require(isSafeRelativeEntry(it)) { "unsafe marsOpsRelativePath for $modelId" } }
                ?: LocalModelPackageItem.defaultMarsOpsRelativePath(category, modelId, entryFiles)

            val artifacts = ((obj["fileArtifacts"] ?: obj["file_artifacts"]) as? List<*>)?.mapNotNull { raw ->
                val map = raw as? Map<*, *> ?: return@mapNotNull null
                val name = ((map["fileName"] ?: map["file_name"]) as? String)?.trim()
                    ?.takeIf { isSafeRelativeEntry(it) } ?: return@mapNotNull null
                val bytes = ((map["sizeBytes"] ?: map["size_bytes"]) as? JsonNumber)?.asLongOrNull() ?: 0L
                val fileSha = (map["sha256"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
                require(fileSha.isEmpty() || SHA256_REGEX.matches(fileSha)) { "invalid artifact sha256 for $name" }
                val urls = ((map["downloadUrls"] ?: map["download_urls"]) as? List<*>)
                    ?.mapNotNull { (it as? String)?.trim()?.takeIf(::isSafeHttpUrl) }
                    .orEmpty()
                LocalModelFileArtifact(name, bytes.coerceAtLeast(0L), fileSha, urls)
            }.orEmpty()

            return LocalModelPackageItem(
                modelId = modelId,
                category = category,
                displayName = displayName,
                quantization = quantization,
                sizeBytes = sizeBytes,
                sha256 = sha256,
                downloadUrls = downloadUrls,
                entryFiles = entryFiles,
                version = version,
                summary = summary,
                embeddingDim = embeddingDim,
                fileArtifacts = artifacts,
                marsOpsRelativePath = marsOpsRel,
                maxSequenceLength = maxSequenceLength,
                poolingMode = poolingMode,
                contextLength = contextLength,
                minRamGb = minRamGb,
                parameterBillions = parameterBillions,
                promptTemplate = promptTemplate,
                recommended = recommended,
                releasedAt = releasedAt,
                tags = tags,
            )
        }

        fun merge(base: LocalModelManifest, overlay: LocalModelManifest): LocalModelManifest {
            val merged = LinkedHashMap<Pair<LocalModelCategory, String>, LocalModelPackageItem>()
            base.models.forEach { merged[it.category to it.modelId] = it }
            overlay.models.forEach { incoming ->
                val key = incoming.category to incoming.modelId
                val existing = merged[key]
                merged[key] = if (existing == null) {
                    incoming
                } else {
                    existing.copy(
                        displayName = incoming.displayName,
                        quantization = incoming.quantization.ifBlank { existing.quantization },
                        sizeBytes = if (incoming.sizeBytes > 0L) incoming.sizeBytes else existing.sizeBytes,
                        sha256 = incoming.sha256.ifBlank { existing.sha256 },
                        downloadUrls = incoming.downloadUrls.ifEmpty { existing.downloadUrls },
                        entryFiles = incoming.entryFiles.ifEmpty { existing.entryFiles },
                        version = incoming.version.ifBlank { existing.version },
                        summary = incoming.summary.ifBlank { existing.summary },
                        embeddingDim = incoming.embeddingDim,
                        fileArtifacts = incoming.fileArtifacts.ifEmpty { existing.fileArtifacts },
                        marsOpsRelativePath = incoming.marsOpsRelativePath.ifBlank { existing.marsOpsRelativePath },
                        maxSequenceLength = incoming.maxSequenceLength,
                        poolingMode = incoming.poolingMode,
                        contextLength = incoming.contextLength,
                        minRamGb = incoming.minRamGb.takeIf { it > 0 } ?: existing.minRamGb,
                        parameterBillions = incoming.parameterBillions.takeIf { it > 0.0 } ?: existing.parameterBillions,
                        promptTemplate = incoming.promptTemplate.ifBlank { existing.promptTemplate },
                        recommended = incoming.recommended || existing.recommended,
                        releasedAt = incoming.releasedAt.ifBlank { existing.releasedAt },
                        tags = incoming.tags.ifEmpty { existing.tags },
                    )
                }
            }
            return LocalModelManifest(
                schemaVersion = maxOf(base.schemaVersion, overlay.schemaVersion),
                models = merged.values.toList(),
                catalogRevision = maxOf(base.catalogRevision, overlay.catalogRevision),
                publishedAtMs = if (overlay.publishedAtMs > 0L) overlay.publishedAtMs else base.publishedAtMs,
                signatureB64 = overlay.signatureB64.ifBlank { base.signatureB64 },
                trustSource = overlay.trustSource.ifBlank { base.trustSource },
            )
        }

        fun resolveDownloadUrls(
            item: LocalModelPackageItem,
            marsOpsBaseUrl: String? = null,
            customMirrorPrefix: String? = null,
        ): List<String> {
            val ordered = LinkedHashSet<String>()
            val relPath = item.marsOpsRelativePath.trimStart('/')
            normalizeMirrorPrefix(customMirrorPrefix)?.let { prefix ->
                ordered += "$prefix/$relPath"
            }
            normalizeMirrorPrefix(marsOpsBaseUrl)?.let { opsBase ->
                val suffix = if (opsBase.endsWith("/models")) relPath else "models/$relPath"
                ordered += "$opsBase/$suffix"
            }
            item.downloadUrls.filter(::isSafeHttpUrl).forEach { ordered += it }
            return ordered.toList()
        }

        fun resolveArtifactUrls(
            item: LocalModelPackageItem,
            artifact: LocalModelFileArtifact,
            marsOpsBaseUrl: String? = null,
            customMirrorPrefix: String? = null,
        ): List<String> {
            val ordered = LinkedHashSet<String>()
            val relPath = "${item.category.dirName}/${item.modelId}/${artifact.fileName.trimStart('/')}"
            normalizeMirrorPrefix(customMirrorPrefix)?.let { prefix ->
                ordered += "$prefix/$relPath"
            }
            normalizeMirrorPrefix(marsOpsBaseUrl)?.let { opsBase ->
                val suffix = if (opsBase.endsWith("/models")) relPath else "models/$relPath"
                ordered += "$opsBase/$suffix"
            }
            artifact.downloadUrls.filter(::isSafeHttpUrl).forEach { ordered += it }
            return ordered.toList()
        }

        fun normalizeMirrorPrefix(raw: String?): String? {
            val trimmed = raw?.trim()?.trimEnd('/') ?: return null
            if (trimmed.isEmpty() || !isSafeHttpUrl(trimmed)) return null
            return trimmed
        }

        internal fun isSafeHttpUrl(raw: String): Boolean {
            if (raw.isBlank() || raw.any(Char::isISOControl)) return false
            val uri = runCatching { URI(raw) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
            if (scheme != "http" && scheme != "https") return false
            if (uri.host.isNullOrBlank()) return false
            if (!uri.rawUserInfo.isNullOrEmpty()) return false
            return true
        }

        internal fun isSafeRelativeEntry(raw: String): Boolean {
            val normalized = raw.replace('\\', '/').trim()
            if (normalized.isEmpty() || normalized.startsWith('/')) return false
            if (normalized.contains(':')) return false
            val segments = normalized.split('/')
            return segments.none { it.isEmpty() || it == "." || it == ".." }
        }
    }
}

object DefaultLocalModelManifest {
    const val DEFAULT_LOCAL_MARS_OPS_MODELS_BASE = "http://127.0.0.1:9100/models"
    const val DEFAULT_REMOTE_CATALOG_URL =
        "https://raw.githubusercontent.com/eligao123/abel-work/main/catalog/models-manifest.json"
    const val MODEL_CAMPP_ZH_LITE = "campp-zh-lite"
    const val MODEL_CAMPP_MULTI_STD = "campp-multi-std"
    const val MODEL_SENSEVOICE_SMALL_INT8 = OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL
    const val MODEL_PARAFORMER_ZH_EN_INT8 = OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER
    const val MODEL_ZIPFORMER_ZH_EN_INT8 = OfflineVoicePackCatalog.PACK_STREAMING_ZIPFORMER
    const val MODEL_BGE_SMALL_ZH_V1_5_INT8 = "bge-small-zh-v1.5-int8"
    const val MODEL_QWEN3_4B_Q4_K_M = "qwen3-4b-instruct-q4_k_m"
    const val MODEL_GEMMA3_4B_Q4_K_M = "gemma-3-4b-it-q4_k_m"
    const val MODEL_KB_ZH_EMERGENCY_FULL = "kb-zh-emergency-full"
    const val MODEL_TTS_MATCHA_ZH_BAKER = "matcha-zh-baker"
    const val MODEL_TTS_VITS_MELO_ZH_EN = "vits-melo-zh-en"
    const val QWEN3_4B_GGUF_FILE = "qwen3-4b-instruct-q4_k_m.gguf"
    const val GEMMA3_4B_GGUF_FILE = "gemma-3-4b-it-q4_k_m.gguf"
    const val KNOWLEDGE_BASE_DB_FILE = "kb_zh.db"
    const val EMBEDDING_MODEL_FILE = "model_quantized.onnx"
    const val EMBEDDING_VOCAB_FILE = "vocab.txt"
    const val DEFAULT_EMBEDDING_MAX_SEQUENCE_LENGTH = 512
    const val DEFAULT_EMBEDDING_POOLING_MODE = "cls"

    val CAMPP_ZH_LITE = LocalModelPackageItem(
        modelId = MODEL_CAMPP_ZH_LITE,
        category = LocalModelCategory.VOICEPRINT,
        displayName = "CAM++ 中文轻量（16k）",
        quantization = "FP32 · 中文 16k",
        sizeBytes = ApprovalVoicePackContract.MODEL_BYTES,
        sha256 = ApprovalVoicePackContract.MODEL_SHA256,
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/voiceprint/$MODEL_CAMPP_ZH_LITE/${ApprovalVoicePackContract.MODEL_FILE}",
            "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/${ApprovalVoicePackContract.MODEL_FILE}",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/${ApprovalVoicePackContract.MODEL_FILE}",
        ),
        entryFiles = listOf(ApprovalVoicePackContract.MODEL_FILE),
        version = "v1",
        summary = "中文 16kHz 说话人声纹提取模型，体积轻巧、审批响应快。",
        embeddingDim = 512,
        marsOpsRelativePath = "voiceprint/$MODEL_CAMPP_ZH_LITE/${ApprovalVoicePackContract.MODEL_FILE}",
    )

    val CAMPP_MULTI_STD = LocalModelPackageItem(
        modelId = MODEL_CAMPP_MULTI_STD,
        category = LocalModelCategory.VOICEPRINT,
        displayName = "CAM++ 中英多语标准（16k）",
        quantization = "FP32 · 中英混合 16k",
        sizeBytes = 28_281_165L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/voiceprint/$MODEL_CAMPP_MULTI_STD/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
            "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
        ),
        entryFiles = listOf("3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"),
        version = "v1",
        summary = "中英混合 16kHz 高阶声纹提取模型，适配双语口令与跨语种说话人验证。",
        embeddingDim = 192,
        marsOpsRelativePath = "voiceprint/$MODEL_CAMPP_MULTI_STD/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
    )

    private fun fromVoicePack(
        packId: String,
        quantization: String,
    ): LocalModelPackageItem {
        val pack = requireNotNull(OfflineVoicePackCatalog.byId(packId)) { "missing voice pack $packId" }
        val relPath = "asr/$packId/$packId.zip"
        return LocalModelPackageItem(
            modelId = pack.id,
            category = LocalModelCategory.ASR,
            displayName = pack.displayName,
            quantization = quantization,
            sizeBytes = pack.totalExpectedBytes,
            sha256 = "",
            downloadUrls = listOf("$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/$relPath"),
            entryFiles = pack.files.map(OfflineVoicePackFile::fileName),
            version = "v1",
            summary = pack.summary,
            fileArtifacts = pack.files.map { file ->
                LocalModelFileArtifact(
                    fileName = file.fileName,
                    sizeBytes = file.expectedBytes,
                    sha256 = file.sha256,
                    downloadUrls = file.urls,
                    alternateSha256s = file.alternateSha256s,
                )
            },
            marsOpsRelativePath = relPath,
        )
    }

    val SENSEVOICE_SMALL_INT8 = fromVoicePack(
        packId = MODEL_SENSEVOICE_SMALL_INT8,
        quantization = "INT8 · 中英粤日韩",
    )

    val PARAFORMER_ZH_EN_INT8 = fromVoicePack(
        packId = MODEL_PARAFORMER_ZH_EN_INT8,
        quantization = "INT8 · 真流式中英",
    )

    val ZIPFORMER_ZH_EN_INT8 = fromVoicePack(
        packId = MODEL_ZIPFORMER_ZH_EN_INT8,
        quantization = "INT8 · 流式热词标点",
    )

    val BGE_SMALL_ZH_V1_5_INT8 = LocalModelPackageItem(
        modelId = MODEL_BGE_SMALL_ZH_V1_5_INT8,
        category = LocalModelCategory.EMBEDDING,
        displayName = "BGE Small 中文 INT8（512 维）",
        quantization = "INT8 · 中文 · 校验和待签发",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/embedding/$MODEL_BGE_SMALL_ZH_V1_5_INT8/$EMBEDDING_MODEL_FILE",
        ),
        entryFiles = listOf(EMBEDDING_MODEL_FILE, EMBEDDING_VOCAB_FILE),
        version = "v1",
        summary = "端侧中文记忆向量模型，离线搜索更懂你的意思。",
        embeddingDim = 512,
        fileArtifacts = listOf(
            LocalModelFileArtifact(EMBEDDING_MODEL_FILE, 0L, ""),
            LocalModelFileArtifact(EMBEDDING_VOCAB_FILE, 0L, ""),
        ),
        marsOpsRelativePath = "embedding/$MODEL_BGE_SMALL_ZH_V1_5_INT8/$MODEL_BGE_SMALL_ZH_V1_5_INT8.zip",
        maxSequenceLength = DEFAULT_EMBEDDING_MAX_SEQUENCE_LENGTH,
        poolingMode = DEFAULT_EMBEDDING_POOLING_MODE,
    )

    val QWEN3_4B_Q4_K_M = LocalModelPackageItem(
        modelId = MODEL_QWEN3_4B_Q4_K_M,
        category = LocalModelCategory.OFFLINE_LLM,
        displayName = "Qwen3 4B Instruct（Q4_K_M · 中文推荐）",
        quantization = "Q4_K_M · 中文推荐",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/llm/$MODEL_QWEN3_4B_Q4_K_M/$QWEN3_4B_GGUF_FILE",
        ),
        entryFiles = listOf(QWEN3_4B_GGUF_FILE),
        version = "v1",
        summary = "中文推荐离线大模型，断网也能问答，可下载或从文件导入。",
        contextLength = 4096,
        minRamGb = 6,
        parameterBillions = 4.0,
        promptTemplate = "chatml",
        recommended = true,
        tags = listOf("4B", "中文推荐", "百科", "离线"),
    )

    val GEMMA3_4B_Q4_K_M = LocalModelPackageItem(
        modelId = MODEL_GEMMA3_4B_Q4_K_M,
        category = LocalModelCategory.OFFLINE_LLM,
        displayName = "Gemma 3 4B IT（Q4_K_M · 多语备选）",
        quantization = "Q4_K_M · 多语备选",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/llm/$MODEL_GEMMA3_4B_Q4_K_M/$GEMMA3_4B_GGUF_FILE",
        ),
        entryFiles = listOf(GEMMA3_4B_GGUF_FILE),
        version = "v1",
        summary = "多语种离线大模型，断网也能问答，可下载或从文件导入。",
        contextLength = 4096,
        minRamGb = 6,
        parameterBillions = 4.0,
        promptTemplate = "gemma3",
        recommended = false,
        tags = listOf("4B", "多语备选", "百科", "离线"),
    )

    val KB_ZH_EMERGENCY_FULL = LocalModelPackageItem(
        modelId = MODEL_KB_ZH_EMERGENCY_FULL,
        category = LocalModelCategory.KNOWLEDGE_BASE,
        displayName = "离线百科知识库（应急完整版）",
        quantization = "SQLite FTS5 · 中文应急",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/kb/$MODEL_KB_ZH_EMERGENCY_FULL/$KNOWLEDGE_BASE_DB_FILE",
        ),
        entryFiles = listOf(KNOWLEDGE_BASE_DB_FILE),
        version = "v1",
        summary = "断网应急百科知识库，可下载或从文件导入。",
        tags = listOf("百科", "离线", "应急"),
    )

    val TTS_MATCHA_ZH_BAKER = LocalModelPackageItem(
        modelId = MODEL_TTS_MATCHA_ZH_BAKER,
        category = LocalModelCategory.TTS,
        displayName = "Matcha 中文女声（推荐）",
        quantization = "中文自然女声",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/tts/$MODEL_TTS_MATCHA_ZH_BAKER/$MODEL_TTS_MATCHA_ZH_BAKER.zip",
        ),
        entryFiles = listOf("model-steps-3.onnx", "vocos-22khz-univ.onnx", "tokens.txt", "lexicon.txt"),
        version = "v1",
        summary = "断网也能给视频配出自然中文女声，可下载或从文件导入。",
        marsOpsRelativePath = "tts/$MODEL_TTS_MATCHA_ZH_BAKER/$MODEL_TTS_MATCHA_ZH_BAKER.zip",
        recommended = true,
        tags = listOf("配音", "中文", "离线", "自然"),
    )

    val TTS_VITS_MELO_ZH_EN = LocalModelPackageItem(
        modelId = MODEL_TTS_VITS_MELO_ZH_EN,
        category = LocalModelCategory.TTS,
        displayName = "MeloTTS 中英双语",
        quantization = "中英双语 · 轻量",
        sizeBytes = 0L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/tts/$MODEL_TTS_VITS_MELO_ZH_EN/$MODEL_TTS_VITS_MELO_ZH_EN.zip",
        ),
        entryFiles = listOf("model.int8.onnx", "tokens.txt", "lexicon.txt"),
        version = "v1",
        summary = "中英混读轻量本地配音包，可下载或从文件导入。",
        marsOpsRelativePath = "tts/$MODEL_TTS_VITS_MELO_ZH_EN/$MODEL_TTS_VITS_MELO_ZH_EN.zip",
        recommended = false,
        tags = listOf("配音", "中英", "离线", "INT8"),
    )

    val OFFLINE_LLM_MODELS: List<LocalModelPackageItem> = listOf(
        QWEN3_4B_Q4_K_M,
        GEMMA3_4B_Q4_K_M,
    )

    val KNOWLEDGE_BASE_MODELS: List<LocalModelPackageItem> = listOf(
        KB_ZH_EMERGENCY_FULL,
    )

    val VOICEPRINT_MODELS: List<LocalModelPackageItem> = listOf(
        CAMPP_ZH_LITE,
        CAMPP_MULTI_STD,
    )

    val ASR_MODELS: List<LocalModelPackageItem> = listOf(
        SENSEVOICE_SMALL_INT8,
        PARAFORMER_ZH_EN_INT8,
        ZIPFORMER_ZH_EN_INT8,
    )

    val EMBEDDING_MODELS: List<LocalModelPackageItem> = listOf(BGE_SMALL_ZH_V1_5_INT8)

    val TTS_MODELS: List<LocalModelPackageItem> = listOf(TTS_MATCHA_ZH_BAKER, TTS_VITS_MELO_ZH_EN)

    val MANIFEST = LocalModelManifest(
        schemaVersion = 1,
        models = VOICEPRINT_MODELS + ASR_MODELS + EMBEDDING_MODELS + OFFLINE_LLM_MODELS + KNOWLEDGE_BASE_MODELS + TTS_MODELS,
    )
}
