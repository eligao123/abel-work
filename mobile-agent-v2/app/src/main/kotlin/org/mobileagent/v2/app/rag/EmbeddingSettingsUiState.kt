package org.mobileagent.v2.app.rag

import java.util.Locale

/** User-facing copy for the three-state embedding settings card (kept Android-free for JVM tests). */
object EmbeddingSettingsCopy {
    const val TITLE = "语义向量检索"
    const val DISABLED_NOTICE = "已关闭向量检索，仅使用本地 FTS5 关键词检索"
    const val LOCAL_FALLBACK_GUARD = "端侧模型未安装，当前自动降级本地 FTS5，绝不回退云端 BYOK"
    const val LOCAL_INSTALL_HINT = "需通过已签发清单或本地导入安装"
    const val LOCAL_CHECKSUM_DISABLED = "当前清单描述符缺少有效 SHA-256，远端下载已禁用"
    const val PRIVACY_NOTICE = "含隐私或本地锁定的记忆不会外发至云端。"
    const val BYOK_HINT = "远程地址须 HTTPS，本机 Ollama/LM Studio 可用 loopback HTTP。"
    const val LOADING_CONFIG = "正在读取配置…"
    const val SAVING_CONFIG = "正在保存…"
    const val LOADING_LOCAL_MODEL = "正在读取端侧模型状态…"
    const val REMOVING_LOCAL_MODEL = "正在移除端侧模型…"
    const val SAVED = "已保存"
    const val CLEARED_KEY = "已清空已存 Key"
    const val REMOVED_LOCAL_MODEL = "已移除端侧模型"
    const val LOAD_FAILED = "无法读取 Embedding 配置，请稍后重试"
    const val SAVE_FAILED = "保存失败，请检查 Embedding 配置"
    const val CLEAR_KEY_FAILED = "清空已存 Key 失败，请稍后重试"
    const val REMOVE_LOCAL_FAILED = "移除端侧模型失败，请稍后重试"
    const val LOCAL_LOAD_FAILED = "读取端侧模型状态失败，请稍后重试"

    const val MODE_DISABLED_TITLE = "关闭"
    const val MODE_DISABLED_SUBTITLE = "仅使用本地 FTS5 关键词检索"
    const val MODE_LOCAL_TITLE = "端侧离线"
    const val MODE_LOCAL_SUBTITLE = "bge-small-zh-v1.5-int8 · 本地推理，不联网"
    const val MODE_REMOTE_TITLE = "云端 BYOK"
    const val MODE_REMOTE_SUBTITLE = "云端 /v1/embeddings 接口"

    fun modeTitle(mode: EmbeddingProviderMode): String = when (mode) {
        EmbeddingProviderMode.DISABLED -> MODE_DISABLED_TITLE
        EmbeddingProviderMode.LOCAL_OFFLINE -> MODE_LOCAL_TITLE
        EmbeddingProviderMode.REMOTE_BYOK -> MODE_REMOTE_TITLE
    }

    fun modeSubtitle(mode: EmbeddingProviderMode): String = when (mode) {
        EmbeddingProviderMode.DISABLED -> MODE_DISABLED_SUBTITLE
        EmbeddingProviderMode.LOCAL_OFFLINE -> MODE_LOCAL_SUBTITLE
        EmbeddingProviderMode.REMOTE_BYOK -> MODE_REMOTE_SUBTITLE
    }
}

/** Pure snapshot of the on-device embedding model status rendered in the settings card. */
data class EmbeddingLocalModelStatus(
    val modelId: String = EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID,
    val installed: Boolean = false,
    val dimension: Int = 512,
    val totalBytes: Long = 0L,
    val manifestHasValidChecksum: Boolean = false,
    val loading: Boolean = false,
    val errorMessage: String? = null,
) {
    val statusTitle: String
        get() = when {
            loading -> EmbeddingSettingsCopy.LOADING_LOCAL_MODEL
            errorMessage != null -> "端侧模型状态读取失败"
            installed -> "${dimension.coerceAtLeast(1)} 维 · 端侧离线就绪"
            else -> "端侧模型未安装"
        }

    /** File size line shown only when the installed model is ready. */
    val sizeLine: String?
        get() = if (installed && !loading && errorMessage == null) {
            "文件总大小：${formatEmbeddingFileSize(totalBytes)}"
        } else {
            null
        }

    /** Exact empty-state copy; LOCAL_OFFLINE must never fall back to cloud BYOK. */
    val missingLine: String?
        get() = if (!installed && !loading && errorMessage == null) {
            EmbeddingSettingsCopy.LOCAL_FALLBACK_GUARD
        } else {
            null
        }

    val installHint: String?
        get() = when {
            installed && !loading && errorMessage == null -> null
            loading -> EmbeddingSettingsCopy.LOADING_LOCAL_MODEL
            errorMessage != null -> "请稍后重试；端侧模型未安装时不会回退云端 BYOK"
            else -> EmbeddingSettingsCopy.LOCAL_INSTALL_HINT
        }

    val checksumDisabledLine: String?
        get() = if (!installed && !loading && errorMessage == null && !manifestHasValidChecksum) {
            EmbeddingSettingsCopy.LOCAL_CHECKSUM_DISABLED
        } else {
            null
        }

    val detailErrorLine: String?
        get() = errorMessage?.trim()?.takeIf { it.isNotEmpty() }

    val canRemove: Boolean
        get() = installed && !loading && errorMessage == null

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        fun isValidManifestSha256(raw: String): Boolean {
            val clean = raw.trim().lowercase(Locale.ROOT)
            if (!SHA256_HEX.matches(clean)) return false
            return clean.any { it != '0' }
        }
    }
}

/** Pure-Kotlin view state for the embedding settings card. API keys never appear in toString/errors. */
data class EmbeddingSettingsUiState(
    val mode: EmbeddingProviderMode = EmbeddingProviderMode.DISABLED,
    /** Preserved `embeddingEnabled` semantics when switching to LOCAL_OFFLINE (BYOK flag stays untouched). */
    val initialEmbeddingEnabled: Boolean = false,
    val isLoading: Boolean = false,
    val isSaving: Boolean = false,
    val progressMessage: String? = null,
    val reusePrimaryAuth: Boolean = true,
    val baseUrl: String = "",
    val model: String = "",
    val apiKeyInput: String = "",
    val hasStoredApiKey: Boolean = false,
    val primaryBaseUrl: String = "",
    val primaryHostLabel: String = "未配置",
    val localModel: EmbeddingLocalModelStatus = EmbeddingLocalModelStatus(),
    val loadError: String? = null,
    val errorMessage: String? = null,
    val savedNotice: String? = null,
) {
    val isBusy: Boolean get() = isLoading || isSaving

    val validation: EmbeddingSettingsValidation
        get() = EmbeddingSettingsValidator.validate(
            providerMode = mode,
            baseUrl = baseUrl,
            model = model,
            apiKey = apiKeyInput,
            reusePrimaryAuth = reusePrimaryAuth,
            primaryBaseUrl = primaryBaseUrl,
        )

    val canSave: Boolean get() = !isBusy && validation.isValid

    val showDisabledNotice: Boolean get() = mode == EmbeddingProviderMode.DISABLED
    val showLocalSection: Boolean get() = mode == EmbeddingProviderMode.LOCAL_OFFLINE
    val showByokForm: Boolean get() = mode == EmbeddingProviderMode.REMOTE_BYOK
    val showPrivacyNotice: Boolean get() = mode == EmbeddingProviderMode.REMOTE_BYOK

    val modeNotice: String?
        get() = when (mode) {
            EmbeddingProviderMode.DISABLED -> EmbeddingSettingsCopy.DISABLED_NOTICE
            EmbeddingProviderMode.LOCAL_OFFLINE -> localModel.missingLine
            EmbeddingProviderMode.REMOTE_BYOK -> null
        }

    val reuseEnabled: Boolean get() = showByokForm && !isBusy
    val modelEnabled: Boolean get() = showByokForm && !isBusy
    val baseUrlEnabled: Boolean get() = showByokForm && !reusePrimaryAuth && !isBusy
    val apiKeyEnabled: Boolean get() = baseUrlEnabled
    val clearKeyVisible: Boolean get() = showByokForm && !reusePrimaryAuth
    val canClearStoredKey: Boolean get() = clearKeyVisible && hasStoredApiKey && !isBusy
    val saveEnabled: Boolean get() = canSave

    val keyHint: String
        get() = if (hasStoredApiKey) "已配置，留空保持不变" else "输入 Embedding API Key"

    val primaryHostDisplay: String
        get() = "主模型：${primaryHostLabel.ifBlank { "未配置" }}（复用接口与 API Key，密钥不在此展示）"

    val baseUrlDisplay: String get() = ellipsizeSingleLine(baseUrl, MAX_DISPLAY_URL_CHARS)
    val modelDisplay: String get() = ellipsizeSingleLine(model, MAX_DISPLAY_MODEL_CHARS)

    val progressText: String?
        get() = when {
            isSaving -> progressMessage ?: EmbeddingSettingsCopy.SAVING_CONFIG
            isLoading -> progressMessage ?: EmbeddingSettingsCopy.LOADING_CONFIG
            else -> null
        }

    val errorDisplay: String?
        get() = sanitizeMessage(errorMessage) ?: sanitizeMessage(loadError)

    /** DISABLED/LOCAL_OFFLINE never require BYOK fields, but control characters are still rejected. */
    val embeddingEnabledForPersistence: Boolean
        get() = when (mode) {
            EmbeddingProviderMode.REMOTE_BYOK -> true
            EmbeddingProviderMode.DISABLED -> false
            EmbeddingProviderMode.LOCAL_OFFLINE -> initialEmbeddingEnabled
        }

    fun withLoadedConfig(config: EmbeddingConfig): EmbeddingSettingsUiState = copy(
        mode = config.providerMode,
        initialEmbeddingEnabled = config.enabled,
        isLoading = false,
        isSaving = false,
        progressMessage = null,
        reusePrimaryAuth = config.reusePrimaryAuth,
        baseUrl = config.baseUrl,
        model = config.model,
        apiKeyInput = "",
        hasStoredApiKey = config.apiKey.isNotBlank(),
        primaryBaseUrl = config.primaryBaseUrl,
        primaryHostLabel = config.primaryBaseUrlHost.ifBlank {
            EmbeddingConfigResolver.primaryHostLabel(config.primaryBaseUrl)
        },
        loadError = null,
        errorMessage = null,
        savedNotice = null,
    )

    /** Switching modes preserves every BYOK field (including a stored key) for later re-entry. */
    fun withSelectedMode(nextMode: EmbeddingProviderMode): EmbeddingSettingsUiState = copy(
        mode = nextMode,
        errorMessage = null,
        loadError = null,
        savedNotice = null,
    )

    fun withLocalModel(status: EmbeddingLocalModelStatus): EmbeddingSettingsUiState =
        copy(localModel = status)

    fun withError(message: String): EmbeddingSettingsUiState = copy(
        isLoading = false,
        isSaving = false,
        progressMessage = null,
        errorMessage = sanitizeMessage(message),
        savedNotice = null,
    )

    fun withSaved(keyPresent: Boolean, notice: String = EmbeddingSettingsCopy.SAVED): EmbeddingSettingsUiState {
        val persistedEnabled = embeddingEnabledForPersistence
        return copy(
            initialEmbeddingEnabled = persistedEnabled,
            isLoading = false,
            isSaving = false,
            progressMessage = null,
            hasStoredApiKey = keyPresent,
            apiKeyInput = "",
            errorMessage = null,
            loadError = null,
            savedNotice = notice,
        )
    }

    fun toEmbeddingConfig(
        timeoutMs: Int = EmbeddingConfig.DEFAULT_TIMEOUT_MS,
        maxBatchSize: Int = EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE,
    ): EmbeddingConfig {
        val remote = mode == EmbeddingProviderMode.REMOTE_BYOK
        return EmbeddingConfig(
            enabled = embeddingEnabledForPersistence,
            baseUrl = baseUrl.trim(),
            model = model.trim(),
            apiKey = if (remote) apiKeyInput.trim() else "",
            timeoutMs = timeoutMs,
            maxBatchSize = maxBatchSize,
            reusePrimaryAuth = reusePrimaryAuth,
            providerMode = mode,
        )
    }

    /** Removes a draft key or any secret-like text from errors before copying them to UI state. */
    fun sanitizeMessage(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        var clean = raw.trim()
        val secret = apiKeyInput.trim()
        if (secret.length >= 3 && clean.contains(secret)) {
            clean = clean.replace(secret, "***")
        }
        if (clean.length > MAX_ERROR_CHARS) clean = clean.take(MAX_ERROR_CHARS - 1) + "…"
        return clean
    }

    override fun toString(): String {
        val redactedKey = if (apiKeyInput.isEmpty()) "" else "***"
        return "EmbeddingSettingsUiState(mode=$mode, initialEmbeddingEnabled=$initialEmbeddingEnabled, " +
            "isLoading=$isLoading, isSaving=$isSaving, progressMessage=$progressMessage, " +
            "reusePrimaryAuth=$reusePrimaryAuth, baseUrl=$baseUrl, model=$model, apiKeyInput=$redactedKey, " +
            "hasStoredApiKey=$hasStoredApiKey, primaryBaseUrl=$primaryBaseUrl, primaryHostLabel=$primaryHostLabel, " +
            "localModel=$localModel, loadError=${sanitizeMessage(loadError)}, " +
            "errorMessage=${sanitizeMessage(errorMessage)}, savedNotice=$savedNotice)"
    }

    companion object {
        const val MAX_DISPLAY_URL_CHARS = 64
        const val MAX_DISPLAY_MODEL_CHARS = 48
        const val MAX_ERROR_CHARS = 240
    }
}

/** Formats a byte count for display with tabular-number friendly digits. */
fun formatEmbeddingFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb.toLong() -> String.format(Locale.ROOT, "%.2f GB", bytes / gb)
        bytes >= mb.toLong() -> String.format(Locale.ROOT, "%.1f MB", bytes / mb)
        bytes >= kb.toLong() -> String.format(Locale.ROOT, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}

/** Collapses whitespace and enforces a single-line ellipsis for extreme URLs/model names. */
fun ellipsizeSingleLine(raw: String, maxChars: Int): String {
    val clean = raw.replace(Regex("\\s+"), " ").trim()
    if (maxChars <= 0 || clean.length <= maxChars) return clean
    if (maxChars == 1) return "…"
    return clean.take(maxChars - 1) + "…"
}
