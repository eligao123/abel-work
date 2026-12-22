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
        if (sha256.isBlank()) return true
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
) {
    fun matchesDigest(actualSha256: String): Boolean {
        val normalized = actualSha256.trim().lowercase(Locale.ROOT)
        if (!SHA256_REGEX.matches(normalized)) return false
        if (sha256.isBlank()) return true
        return normalized == sha256.lowercase(Locale.ROOT) ||
            alternateSha256s.any { it.lowercase(Locale.ROOT) == normalized }
    }

    fun approxSizeMb(): Int {
        if (sizeBytes <= 0L) return 0
        return ((sizeBytes + BYTES_PER_MB / 2L) / BYTES_PER_MB).toInt().coerceAtLeast(1)
    }

    fun primaryOnnxFileName(): String? =
        entryFiles.firstOrNull { it.endsWith(".onnx", ignoreCase = true) } ?: entryFiles.firstOrNull()

    companion object {
        private const val BYTES_PER_MB = 1024L * 1024L
        private val SHA256_REGEX = Regex("^[0-9a-f]{64}$")

        fun defaultMarsOpsRelativePath(
            category: LocalModelCategory,
            modelId: String,
            entryFiles: List<String>,
        ): String {
            val single = entryFiles.singleOrNull()
            val leaf = if (single != null && single.endsWith(".onnx", ignoreCase = true)) {
                single.substringAfterLast('/')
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
) {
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
            return LocalModelManifest(schemaVersion = schemaVersion, models = parsed)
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
                    )
                }
            }
            return LocalModelManifest(
                schemaVersion = maxOf(base.schemaVersion, overlay.schemaVersion),
                models = merged.values.toList(),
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
    const val MODEL_CAMPP_ZH_LITE = "campp-zh-lite"
    const val MODEL_CAMPP_MULTI_STD = "campp-multi-std"
    const val MODEL_SENSEVOICE_SMALL_INT8 = OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL
    const val MODEL_PARAFORMER_ZH_EN_INT8 = OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER
    const val MODEL_ZIPFORMER_ZH_EN_INT8 = OfflineVoicePackCatalog.PACK_STREAMING_ZIPFORMER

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
        sizeBytes = 29_600_000L,
        sha256 = "",
        downloadUrls = listOf(
            "$DEFAULT_LOCAL_MARS_OPS_MODELS_BASE/voiceprint/$MODEL_CAMPP_MULTI_STD/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
            "https://gh-proxy.com/https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx",
        ),
        entryFiles = listOf("3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx"),
        version = "v1",
        summary = "中英混合 16kHz 高阶声纹提取模型，适配双语口令与跨语种说话人验证。",
        embeddingDim = 512,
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

    val VOICEPRINT_MODELS: List<LocalModelPackageItem> = listOf(
        CAMPP_ZH_LITE,
        CAMPP_MULTI_STD,
    )

    val ASR_MODELS: List<LocalModelPackageItem> = listOf(
        SENSEVOICE_SMALL_INT8,
        PARAFORMER_ZH_EN_INT8,
        ZIPFORMER_ZH_EN_INT8,
    )

    val MANIFEST = LocalModelManifest(
        schemaVersion = 1,
        models = VOICEPRINT_MODELS + ASR_MODELS,
    )
}
