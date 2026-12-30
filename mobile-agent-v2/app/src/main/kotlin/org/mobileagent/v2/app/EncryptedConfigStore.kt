package org.mobileagent.v2.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.funnel.CloudFlashBackend
import org.mobileagent.v2.app.model.ModelCapabilityClassifier
import org.mobileagent.v2.app.model.ModelDiscoveryService
import org.mobileagent.v2.app.model.ModelPoolCodec
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.rag.EmbeddingConfig
import org.mobileagent.v2.app.rag.EmbeddingConfigResolver
import org.mobileagent.v2.app.rag.EmbeddingEndpointCooldown
import org.mobileagent.v2.app.rag.EmbeddingProviderMode
import org.mobileagent.v2.app.variant.ModelRoleSlot
import java.io.FileNotFoundException
import java.net.URI
import java.net.URISyntaxException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** User-provided cloud configuration encrypted with an Android Keystore AES key. */
class EncryptedConfigStore internal constructor(
    private val storage: Storage,
    private val secretKey: (create: Boolean) -> SecretKey,
) {
    constructor(context: Context, fileName: String = CONFIG_FILE) : this(
        AndroidStorage(AtomicFile(context.getFileStreamPath(fileName))),
        Companion::androidSecretKey,
    )

    /** Process-local cache of the decrypted settings; all reads and writes happen under [lock]. */
    private var cachedStored: StoredSettings? = null

    internal interface Storage {
        fun read(): ByteArray?
        fun write(bytes: ByteArray)
        fun delete()
    }

    data class CloudSettings(
        val baseUrl: String = "https://api.openai.com/v1",
        val model: String = "gpt-4o-mini",
        val taskStepLimit: Long = DEFAULT_TASK_STEP_LIMIT,
        val dailyTokenLimit: Long = DEFAULT_DAILY_TOKEN_LIMIT,
        val dailyStepLimit: Long = DEFAULT_DAILY_STEP_LIMIT,
        val apiKey: String? = null,
        val reasoningEffort: ReasoningEffort = ReasoningEffort.AUTO,
        val taskTokenBudgetTier: TaskTokenBudgetTier = TaskTokenBudgetTier.EXTENDED_300K,
        val provider: ModelProviderPreset = runCatching { ModelProviderPreset.forLegacyBaseUrl(baseUrl) }
            .getOrDefault(ModelProviderPreset.CUSTOM),
        val cascadeModel: String = model,
        val realtimeModel: String = "",
        val useProviderVoice: Boolean = false,
        val primaryModel: String = model,
        /** Optional L2 Fast Orchestrator overrides (blank = reuse primary model/endpoint/key with low effort + cache prefix). */
        val flashBaseUrl: String = "",
        val flashModel: String = "",
        val flashApiKey: String? = null,
        /** Independent reasoning effort for L2 Fast Orchestrator (AUTO -> LOW on thinking models, omitted on non-thinking). */
        val flashReasoningEffort: ReasoningEffort = ReasoningEffort.AUTO,
        val marsOpsBaseUrl: String = DEFAULT_MARS_OPS_BASE_URL,
        val marsOpsToken: String? = null,
        val marsOpsAutoUpload: Boolean = false,
        val webSearchProvider: String = "",
        val webSearchBaseUrl: String = "",
        val webSearchApiKey: String? = null,
        val preferNativeModelWebSearch: Boolean = false,
        val remoteNodeBaseUrl: String = "",
        val remoteNodeToken: String? = null,
        val auditedNodeEnabled: Boolean = false,
        val remoteNodeFullAccessEnabled: Boolean = false,
        val auditedNodeId: String = RemoteNodeConnectionConfig.DEFAULT_NODE_ID,
        val auditedNodeEndpointUrl: String = RemoteNodeConnectionConfig.DEFAULT_ENDPOINT_URL,
        val auditedNodeBearerToken: String? = null,
        val otaSource: OtaUpdateSource = OtaUpdateSource.GITHUB,
        val githubOtaRepo: String = DEFAULT_GITHUB_OTA_REPO,
        val githubOtaToken: String? = null,
        val trajectoryCollectionEnabled: Boolean = true,
        /** Independent BYOK embedding settings for hybrid memory recall; reuse flag inherits primary chat auth when enabled. */
        val embeddingEnabled: Boolean = false,
        val embeddingBaseUrl: String = "",
        val embeddingModel: String = "",
        val embeddingApiKey: String = "",
        val embeddingTimeoutMs: Int = EmbeddingConfig.DEFAULT_TIMEOUT_MS,
        val embeddingMaxBatchSize: Int = EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE,
        val embeddingReusePrimaryAuth: Boolean = true,
        val embeddingProviderMode: EmbeddingProviderMode = if (embeddingEnabled) EmbeddingProviderMode.REMOTE_BYOK else EmbeddingProviderMode.DISABLED,
        /** BYOK cloud video studio settings; defaults stay strictly local-only with zero network I/O. */
        val videoCloudPreset: String = "local_only",
        val videoCloudBaseUrl: String = "",
        val videoCloudApiKey: String? = null,
        val videoCloudModel: String = "",
        val videoCloudReuseMainKey: Boolean = true,
        val videoDefaultLook: String = "abel_warm_film",
        val videoDefaultOverlayFx: String = "none",
    ) {
        val perTaskTokenBudget: Int get() = taskTokenBudgetTier.tokenLimit

        fun toEmbeddingConfig(): EmbeddingConfig = EmbeddingConfig(
            enabled = embeddingEnabled,
            baseUrl = embeddingBaseUrl.trim(),
            model = embeddingModel.trim(),
            apiKey = embeddingApiKey.trim(),
            timeoutMs = embeddingTimeoutMs,
            maxBatchSize = embeddingMaxBatchSize,
            reusePrimaryAuth = embeddingReusePrimaryAuth,
            providerMode = embeddingProviderMode,
        ).normalized().withPrimaryEndpoint(baseUrl, EmbeddingConfigResolver.primaryHostLabel(baseUrl))

        fun resolvedFlashBaseUrl(): String = flashBaseUrl.trim().ifEmpty { baseUrl }

        fun resolvedFlashModel(): String = flashModel.trim().ifEmpty { cascadeModel.ifBlank { model } }

        fun resolvedFlashApiKey(): String? = flashApiKey?.takeIf { it.isNotBlank() }
            ?: apiKey?.takeIf { flashBaseUrl.isBlank() || flashBaseUrl.trim() == baseUrl }

        fun resolvedFlashEffort(): ReasoningEffort =
            CloudFlashBackend.resolveEffectiveEffort(resolvedFlashModel(), flashReasoningEffort)

        fun providerSettings() = ProviderModelSettings(provider, baseUrl, model, cascadeModel, realtimeModel, apiKey, primaryModel)

        override fun toString() =
            "CloudSettings(keyPresent=${!apiKey.isNullOrEmpty()}, flashKeyPresent=${!flashApiKey.isNullOrEmpty()}, " +
                "searchKeyPresent=${!webSearchApiKey.isNullOrEmpty()}, remoteTokenPresent=${!remoteNodeToken.isNullOrEmpty()}, " +
                "embeddingKeyPresent=${embeddingApiKey.isNotBlank()}, videoCloudKeyPresent=${!videoCloudApiKey.isNullOrEmpty()}, " +
                "otaSource=${otaSource.wire}, githubTokenPresent=${!githubOtaToken.isNullOrEmpty()})"
    }

    enum class OtaUpdateSource(val wire: String, val labelZh: String) {
        GITHUB("github", "GitHub Releases"),
        MARS_OPS("mars_ops", "本地 Mars Ops"),
        ;

        companion object {
            fun fromWire(raw: String?): OtaUpdateSource =
                entries.firstOrNull { it.wire.equals(raw?.trim(), ignoreCase = true) } ?: GITHUB
        }
    }

    private data class StoredSettings(
        val active: CloudSettings = CloudSettings(),
        val profiles: Map<ModelProviderPreset, ProviderModelSettings> = emptyMap(),
        val agyAcp: AgyAcpBridgeSettings = AgyAcpBridgeSettings.DEFAULT,
        val modelPool: ModelPoolConfig = ModelPoolConfig(),
    ) {
        fun profile(provider: ModelProviderPreset): ProviderModelSettings = when (provider) {
            active.provider -> active.providerSettings()
            else -> profiles[provider] ?: ProviderModelSettings(provider)
        }
    }

    internal fun loadAgyAcp(): AgyAcpBridgeSettings = synchronized(lock) { loadStored().agyAcp }

    internal fun saveAgyAcp(settings: AgyAcpBridgeSettings) = synchronized(lock) {
        write(loadStored().copy(agyAcp = settings))
    }

    fun loadModelPool(): ModelPoolConfig = synchronized(lock) {
        mergeModelPool(loadStored())
    }

    fun saveModelPool(pool: ModelPoolConfig): ModelPoolConfig = synchronized(lock) {
        val existing = loadStored()
        val previousMap = existing.modelPool.profiles.associateBy { it.profileId }
        val sanitizedProfiles = pool.profiles.map { raw ->
            val cleanId = raw.profileId.trim().lowercase()
            val prev = previousMap[cleanId]
            val mergedKey = if (raw.isDefaultPrimary) {
                existing.active.apiKey
            } else {
                raw.apiKey?.trim()?.takeIf { it.isNotEmpty() }
                    ?: prev?.apiKey?.takeIf { raw.apiKey == null && raw.baseUrl.trim() == prev.baseUrl.trim() }
            }
            if (raw.isDefaultPrimary) {
                ModelPoolCodec.synthesizeDefaultPrimary(
                    active = existing.active,
                    storedPrimary = raw.copy(apiKey = existing.active.apiKey),
                )
            } else {
                ModelPoolCodec.validateProfile(raw.copy(apiKey = mergedKey))
            }
        }.distinctBy { it.profileId }

        val validIds = sanitizedProfiles.mapTo(mutableSetOf()) { it.profileId } + ModelPoolProfile.DEFAULT_PROFILE_ID
        val sanitizedBindings = linkedMapOf<ModelRoleSlot, List<String>>()
        for ((slot, ids) in pool.slotBindings) {
            val filtered = ids.map { it.trim().lowercase() }.filter { it in validIds }.distinct()
            if (filtered.isNotEmpty()) sanitizedBindings[slot] = filtered
        }
        val storedPrimaryMeta = sanitizedProfiles.firstOrNull { it.isDefaultPrimary }
            ?.copy(apiKey = null)
        val storedBackups = sanitizedProfiles.filterNot { it.isDefaultPrimary }
        val toPersist = ModelPoolConfig(
            profiles = listOfNotNull(storedPrimaryMeta) + storedBackups,
            slotBindings = sanitizedBindings,
        )
        val nextStored = existing.copy(modelPool = toPersist)
        write(nextStored)
        mergeModelPool(nextStored)
    }

    private fun mergeModelPool(stored: StoredSettings): ModelPoolConfig {
        val storedPrimary = stored.modelPool.profileById(ModelPoolProfile.DEFAULT_PROFILE_ID)
        val defaultPrimary = ModelPoolCodec.synthesizeDefaultPrimary(stored.active, storedPrimary)
        val backups = stored.modelPool.profiles.filterNot { it.isDefaultPrimary }
        val allProfiles = listOf(defaultPrimary) + backups
        val validIds = allProfiles.mapTo(mutableSetOf()) { it.profileId }
        val cleanedBindings = linkedMapOf<ModelRoleSlot, List<String>>()
        for ((slot, ids) in stored.modelPool.slotBindings) {
            val filtered = ids.filter { it in validIds }.distinct()
            if (filtered.isNotEmpty()) cleanedBindings[slot] = filtered
        }
        return ModelPoolConfig(profiles = allProfiles, slotBindings = cleanedBindings)
    }

    fun load(): CloudSettings = synchronized(lock) { loadStored().active }

    fun loadEmbeddingConfig(): EmbeddingConfig = synchronized(lock) { loadStored().active.toEmbeddingConfig() }

    /**
     * Persists the independent embedding configuration without touching conversation profiles.
     * A blank incoming key always keeps the previously stored key (even when the Base URL or
     * Model changes); pass [clearApiKey] or set [EmbeddingConfig.clearStoredApiKey] to remove it
     * explicitly. Secret values never appear in errors or logs.
     */
    fun updateEmbeddingConfig(config: EmbeddingConfig, clearApiKey: Boolean = false): CloudSettings = synchronized(lock) {
        val cleanBaseUrl = config.baseUrl.trim()
        val cleanModel = config.model.trim()
        val cleanIncomingKey = config.apiKey.trim()
        require(cleanBaseUrl.none(Char::isISOControl)) { "embedding base URL contains invalid control characters" }
        require(cleanModel.none(Char::isISOControl)) { "embedding model contains invalid control characters" }
        require(cleanIncomingKey.none(Char::isISOControl)) { "embedding API key contains invalid control characters" }
        val existing = loadStored()
        val resolvedKey = when {
            clearApiKey || config.clearStoredApiKey -> ""
            cleanIncomingKey.isNotEmpty() -> cleanIncomingKey
            else -> existing.active.embeddingApiKey
        }
        val normalized = config.normalized()
        val updated = existing.active.copy(
            embeddingEnabled = normalized.enabled,
            embeddingBaseUrl = cleanBaseUrl,
            embeddingModel = cleanModel,
            embeddingApiKey = resolvedKey,
            embeddingTimeoutMs = normalized.effectiveTimeoutMs,
            embeddingMaxBatchSize = normalized.effectiveMaxBatchSize,
            embeddingReusePrimaryAuth = normalized.reusePrimaryAuth,
            embeddingProviderMode = normalized.providerMode,
        )
        write(existing.copy(active = updated))
        EmbeddingEndpointCooldown.GLOBAL.clear()
        updated
    }

    /** Persists an explicit provider mode (disabled / local offline / remote BYOK). */
    fun updateEmbeddingProviderMode(mode: EmbeddingProviderMode): CloudSettings = synchronized(lock) {
        val existing = loadStored()
        val updated = when (mode) {
            EmbeddingProviderMode.REMOTE_BYOK -> existing.active.copy(
                embeddingProviderMode = mode,
                embeddingEnabled = true,
            )
            EmbeddingProviderMode.DISABLED -> existing.active.copy(
                embeddingProviderMode = mode,
                embeddingEnabled = false,
            )
            EmbeddingProviderMode.LOCAL_OFFLINE -> existing.active.copy(embeddingProviderMode = mode)
        }
        write(existing.copy(active = updated))
        EmbeddingEndpointCooldown.GLOBAL.clear()
        updated
    }

    fun peekCached(): CloudSettings? = synchronized(lock) { cachedStored?.active }

    fun cachedOrDefault(): CloudSettings = peekCached() ?: CloudSettings()

    fun setTrajectoryCollectionEnabled(enabled: Boolean): CloudSettings = synchronized(lock) {
        val stored = loadStored()
        val updated = stored.active.copy(trajectoryCollectionEnabled = enabled)
        write(stored.copy(active = updated))
        updated
    }

    fun saveAuditedNodeConfig(settings: CloudSettings): CloudSettings = synchronized(lock) {
        val existing = loadStored()
        val token = settings.auditedNodeBearerToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing.active.auditedNodeBearerToken?.takeIf { settings.auditedNodeBearerToken == null }
        require(token?.any(Char::isISOControl) != true) { "shared_key contains invalid control characters" }
        val updated = existing.active.copy(
            remoteNodeFullAccessEnabled = settings.remoteNodeFullAccessEnabled,
            auditedNodeEnabled = settings.auditedNodeEnabled,
            auditedNodeId = settings.auditedNodeId.trim().ifEmpty { RemoteNodeConnectionConfig.DEFAULT_NODE_ID },
            auditedNodeEndpointUrl = settings.auditedNodeEndpointUrl.trim(),
            auditedNodeBearerToken = token,
        )
        if (updated.auditedNodeEnabled) {
            ProjectExecutionTarget.RemoteMarsNode(updated.auditedNodeId, updated.auditedNodeEndpointUrl)
            require(!updated.auditedNodeBearerToken.isNullOrBlank()) { "shared_key is required" }
        }
        write(existing.copy(active = updated))
        updated
    }

    fun loadProvider(provider: ModelProviderPreset): ProviderModelSettings = synchronized(lock) {
        loadStored().profile(provider)
    }

    fun save(settings: CloudSettings, newApiKey: String? = null) = synchronized(lock) {
        val endpoint = requireHttpsEndpoint(settings.baseUrl)
        val marsOpsEndpoint = normalizeMarsOpsBaseUrl(settings.marsOpsBaseUrl)
        require(settings.model.isNotBlank() && settings.cascadeModel.isNotBlank()) { "model must not be blank" }
        require(settings.taskStepLimit >= 0)
        require(settings.dailyTokenLimit >= 0 && settings.dailyStepLimit >= 0)
        val existing = loadStored()
        val previous = existing.profile(settings.provider)
        val key = newApiKey?.takeIf { it.isNotBlank() } ?: previous.apiKey.takeIf {
            newApiKey == null && settings.baseUrl == previous.baseUrl
        }
        if (key != null) {
            require(ModelDiscoveryService.isValidKey(key)) { "invalid API Key" }
            ModelDiscoveryService.requireNoKeyInEndpoint(endpoint, key)
            require(listOf(settings.primaryModel, settings.model, settings.cascadeModel, settings.realtimeModel, settings.flashModel).none { it.contains(key) }) {
                "invalid model ID"
            }
        }
        val cleanFlashUrl = settings.flashBaseUrl.trim()
        val flashEndpoint = if (cleanFlashUrl.isNotEmpty()) requireHttpsEndpoint(cleanFlashUrl) else null
        val resolvedFlashKey = settings.flashApiKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing.active.flashApiKey?.takeIf {
                settings.flashApiKey == null && cleanFlashUrl == existing.active.flashBaseUrl.trim()
            }
        if (resolvedFlashKey != null) {
            require(ModelDiscoveryService.isValidKey(resolvedFlashKey)) { "invalid Flash API Key" }
            if (flashEndpoint != null) ModelDiscoveryService.requireNoKeyInEndpoint(flashEndpoint, resolvedFlashKey)
            require(!settings.flashModel.contains(resolvedFlashKey)) { "invalid Flash model ID" }
        }
        if (settings.useProviderVoice) {
            require(listOf(settings.model, settings.cascadeModel).all(ModelCapabilityClassifier::isModelId))
            require(settings.realtimeModel.isEmpty() || ModelCapabilityClassifier.isModelId(settings.realtimeModel))
        }
        val cleanSearchProvider = settings.webSearchProvider.trim().lowercase()
        val cleanSearchBaseUrl = settings.webSearchBaseUrl.trim()
        if (cleanSearchBaseUrl.isNotEmpty()) normalizeMarsOpsBaseUrl(cleanSearchBaseUrl)
        val resolvedSearchKey = settings.webSearchApiKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing.active.webSearchApiKey?.takeIf {
                settings.webSearchApiKey == null &&
                    cleanSearchProvider == existing.active.webSearchProvider.trim().lowercase() &&
                    cleanSearchBaseUrl == existing.active.webSearchBaseUrl.trim()
            }
        if (resolvedSearchKey != null) {
            require(ModelDiscoveryService.isValidKey(resolvedSearchKey)) { "invalid Web Search API Key" }
        }
        val cleanRemoteNodeUrl = settings.remoteNodeBaseUrl.trim()
        if (cleanRemoteNodeUrl.isNotEmpty()) normalizeMarsOpsBaseUrl(cleanRemoteNodeUrl)
        val resolvedRemoteNodeToken = settings.remoteNodeToken?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing.active.remoteNodeToken?.takeIf {
                settings.remoteNodeToken == null && cleanRemoteNodeUrl == existing.active.remoteNodeBaseUrl.trim()
            }
        val cleanVideoPreset = settings.videoCloudPreset.trim().lowercase().ifEmpty { "local_only" }
        val cleanVideoBaseUrl = settings.videoCloudBaseUrl.trim()
        val cleanVideoModel = settings.videoCloudModel.trim()
        require(cleanVideoPreset.length <= 40 && cleanVideoPreset.none(Char::isISOControl)) { "invalid video cloud preset" }
        require(cleanVideoBaseUrl.length <= 300 && cleanVideoBaseUrl.none(Char::isISOControl)) { "invalid video cloud endpoint" }
        require(cleanVideoModel.length <= 120 && cleanVideoModel.none(Char::isISOControl)) { "invalid video cloud model" }
        val resolvedVideoCloudKey = settings.videoCloudApiKey?.trim()?.takeIf { it.isNotEmpty() }
            ?: existing.active.videoCloudApiKey?.takeIf {
                settings.videoCloudApiKey == null &&
                    cleanVideoPreset == existing.active.videoCloudPreset.trim().lowercase() &&
                    cleanVideoBaseUrl == existing.active.videoCloudBaseUrl.trim()
            }
        if (resolvedVideoCloudKey != null) {
            require(resolvedVideoCloudKey.length <= 512 && resolvedVideoCloudKey.none { Character.isISOControl(it) || it.isWhitespace() }) {
                "invalid video cloud API Key"
            }
        }
        val cleanVideoLook = settings.videoDefaultLook.trim().lowercase().ifEmpty { "abel_warm_film" }
        val cleanVideoOverlayFx = settings.videoDefaultOverlayFx.trim().lowercase().ifEmpty { "none" }
        require(cleanVideoLook.length <= 40 && cleanVideoLook.none(Char::isISOControl)) { "invalid video look" }
        require(cleanVideoOverlayFx.length <= 40 && cleanVideoOverlayFx.none(Char::isISOControl)) { "invalid video overlay effect" }
        val normalized = settings.copy(
            apiKey = key,
            flashBaseUrl = cleanFlashUrl,
            flashModel = settings.flashModel.trim(),
            flashApiKey = resolvedFlashKey,
            marsOpsBaseUrl = marsOpsEndpoint,
            marsOpsToken = settings.marsOpsToken?.takeIf { it.isNotBlank() },
            marsOpsAutoUpload = settings.marsOpsAutoUpload,
            webSearchProvider = cleanSearchProvider,
            webSearchBaseUrl = cleanSearchBaseUrl,
            webSearchApiKey = resolvedSearchKey,
            preferNativeModelWebSearch = settings.preferNativeModelWebSearch,
            remoteNodeBaseUrl = cleanRemoteNodeUrl,
            remoteNodeToken = resolvedRemoteNodeToken,
            videoCloudPreset = cleanVideoPreset,
            videoCloudBaseUrl = cleanVideoBaseUrl,
            videoCloudApiKey = resolvedVideoCloudKey,
            videoCloudModel = cleanVideoModel,
            videoCloudReuseMainKey = settings.videoCloudReuseMainKey,
            videoDefaultLook = cleanVideoLook,
            videoDefaultOverlayFx = cleanVideoOverlayFx,
        )
        val profiles = existing.profiles + (existing.active.provider to existing.active.providerSettings()) +
            (settings.provider to normalized.providerSettings())
        write(existing.copy(active = normalized, profiles = profiles))
        EmbeddingEndpointCooldown.GLOBAL.clear()
    }

    internal fun saveTaskTokenBudgetTier(tier: TaskTokenBudgetTier): CloudSettings = synchronized(lock) {
        val current = loadStored()
        val updated = current.active.copy(
            taskTokenBudgetTier = tier,
            dailyTokenLimit = maxOf(current.active.dailyTokenLimit, tier.tokenLimit.toLong()),
        )
        write(current.copy(active = updated))
        updated
    }

    internal fun disableProviderVoice() = synchronized(lock) {
        val current = loadStored()
        if (current.active.useProviderVoice) {
            write(current.copy(active = current.active.copy(useProviderVoice = false)))
        }
    }

    private fun write(settings: StoredSettings) {
        try {
            val plaintext = encode(settings).toByteArray(StandardCharsets.UTF_8)
            val encrypted = encrypt(plaintext)
            storage.write(Base64.getEncoder().encode(encrypted))
            check(read()?.contentEquals(encrypted) == true) { "encrypted configuration write did not complete" }
            cachedStored = settings
        } catch (error: Throwable) {
            cachedStored = null
            throw error
        }
    }

    fun apiKey(): String? = load().apiKey

    fun hasApiKey(): Boolean = !apiKey().isNullOrBlank()

    fun clearApiKey(provider: ModelProviderPreset? = null) = synchronized(lock) {
        val current = try { loadStored() } catch (_: Exception) {
            // An unreadable authenticated file cannot contribute any settings or key.
            storage.delete()
            check(read() == null) { "encrypted configuration could not be cleared" }
            cachedStored = null
            return@synchronized
        }
        val target = provider ?: current.active.provider
        val active = if (target == current.active.provider) current.active.copy(apiKey = null) else current.active
        write(current.copy(active = active, profiles = current.profiles + (target to current.profile(target).copy(apiKey = null))))
        EmbeddingEndpointCooldown.GLOBAL.clear()
    }

    private fun loadStored(): StoredSettings {
        cachedStored?.let { return it }
        val loaded = read()?.let(::decode) ?: StoredSettings()
        cachedStored = loaded
        return loaded
    }

    private fun read(): ByteArray? = storage.read()?.let { Base64.getDecoder().decode(it) }

    private fun encrypt(plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, secretKey(true))
        val iv = cipher.iv
        val ciphertext = cipher.doFinal(plaintext)
        return byteArrayOf(iv.size.toByte()) + iv + ciphertext
    }

    private fun decrypt(encoded: ByteArray): String {
        require(encoded.isNotEmpty()) { "encrypted config is empty" }
        val ivSize = encoded[0].toInt() and 0xff
        require(ivSize in 12..16 && encoded.size > ivSize) { "encrypted config has invalid IV" }
        val iv = encoded.copyOfRange(1, ivSize + 1)
        val ciphertext = encoded.copyOfRange(ivSize + 1, encoded.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, secretKey(false), GCMParameterSpec(TAG_BITS, iv))
        return cipher.doFinal(ciphertext).toString(StandardCharsets.UTF_8)
    }

    private fun decode(encoded: ByteArray): StoredSettings {
        val values = decrypt(encoded).split('\n').associate {
            val index = it.indexOf('=')
            require(index > 0) { "encrypted config has malformed fields" }
            it.substring(0, index) to it.substring(index + 1)
        }
        val baseUrl = decodeField(values.getValue("baseUrl")).also(::requireHttpsEndpoint)
        val model = decodeField(values.getValue("model")).also { require(it.isNotBlank()) }
        val stepLimitVersion = values["stepLimitVersion"]?.toIntOrNull() ?: 1
        val rawTaskStepLimit = values.getValue("taskStepLimit").toLong().also { require(it >= 0) }
        val rawDailyStepLimit = values.getValue("dailyStepLimit").toLong().also { require(it >= 0) }
        val taskStepLimit = if (stepLimitVersion < STEP_LIMIT_SCHEMA_VERSION &&
            (rawTaskStepLimit == LEGACY_DEFAULT_TASK_STEP_LIMIT || rawTaskStepLimit == PREV_DEFAULT_TASK_STEP_LIMIT)
        ) {
            DEFAULT_TASK_STEP_LIMIT
        } else {
            rawTaskStepLimit
        }
        val dailyStepLimit = if (stepLimitVersion < STEP_LIMIT_SCHEMA_VERSION &&
            (rawDailyStepLimit == LEGACY_DEFAULT_DAILY_STEP_LIMIT || rawDailyStepLimit == PREV_DEFAULT_DAILY_STEP_LIMIT)
        ) {
            DEFAULT_DAILY_STEP_LIMIT
        } else {
            rawDailyStepLimit
        }
        val rawDailyTokenLimit = values.getValue("dailyTokenLimit").toLong().also { require(it >= 0) }
        val dailyTokenLimit = if (stepLimitVersion < STEP_LIMIT_SCHEMA_VERSION &&
            rawDailyTokenLimit == LEGACY_DEFAULT_DAILY_TOKEN_LIMIT
        ) {
            DEFAULT_DAILY_TOKEN_LIMIT
        } else {
            rawDailyTokenLimit
        }
        val decodedEmbeddingBaseUrl = values["embeddingBaseUrl"]?.takeIf { it.isNotEmpty() }?.let(::decodeField).orEmpty()
        val decodedEmbeddingApiKey = values["embeddingApiKey"]?.takeIf { it.isNotEmpty() }?.let(::decodeField).orEmpty()
        val decodedEmbeddingReusePrimaryAuth = values["embeddingReusePrimaryAuth"]?.let { it == "true" }
            ?: (decodedEmbeddingBaseUrl.isBlank() && decodedEmbeddingApiKey.isBlank())
        val decodedEmbeddingEnabled = values["embeddingEnabled"] == "true"
        val decodedEmbeddingProviderMode = values["embeddingProviderMode"]?.let(EmbeddingProviderMode::fromWire)
            ?: if (decodedEmbeddingEnabled) EmbeddingProviderMode.REMOTE_BYOK else EmbeddingProviderMode.DISABLED
        val active = CloudSettings(
            baseUrl = baseUrl,
            model = model,
            taskStepLimit = taskStepLimit,
            dailyTokenLimit = dailyTokenLimit,
            dailyStepLimit = dailyStepLimit,
            apiKey = values["apiKey"]?.takeIf { it.isNotEmpty() }?.let { decodeField(it) },
            reasoningEffort = values["reasoningEffort"]?.let { value ->
                runCatching { ReasoningEffort.valueOf(value) }.getOrDefault(ReasoningEffort.AUTO)
            } ?: ReasoningEffort.AUTO,
            taskTokenBudgetTier = TaskTokenBudgetTier.fromPersisted(
                values["taskTokenBudgetTier"], values["perTaskTokenBudget"] ?: values["taskTokenLimit"],
            ),
            provider = values["providerId"]?.let(::decodeField)?.let(ModelProviderPreset::fromId)
                ?: ModelProviderPreset.forLegacyBaseUrl(baseUrl),
            cascadeModel = values["cascadeModel"]?.let(::decodeField) ?: model,
            realtimeModel = values["realtimeModel"]?.let(::decodeField).orEmpty(),
            useProviderVoice = values["useProviderVoice"] == "true",
            primaryModel = values["primaryModel"]?.let(::decodeField) ?: model,
            flashBaseUrl = values["flashBaseUrl"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)?.also(::requireHttpsEndpoint).orEmpty(),
            flashModel = values["flashModel"]?.takeIf { it.isNotEmpty() }?.let(::decodeField).orEmpty(),
            flashApiKey = values["flashApiKey"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            flashReasoningEffort = values["flashReasoningEffort"]?.let { value ->
                runCatching { ReasoningEffort.valueOf(value) }.getOrDefault(ReasoningEffort.AUTO)
            } ?: ReasoningEffort.AUTO,
            marsOpsBaseUrl = values["marsOpsBaseUrl"]?.let(::decodeField)?.let(::normalizeMarsOpsBaseUrl)
                ?: DEFAULT_MARS_OPS_BASE_URL,
            marsOpsToken = values["marsOpsToken"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            marsOpsAutoUpload = values["marsOpsAutoUpload"] == "true",
            webSearchProvider = values["webSearchProvider"]?.takeIf { it.isNotEmpty() }?.let(::decodeField).orEmpty(),
            webSearchBaseUrl = values["webSearchBaseUrl"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)
                ?.let(::normalizeMarsOpsBaseUrl).orEmpty(),
            webSearchApiKey = values["webSearchApiKey"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            preferNativeModelWebSearch = values["preferNativeModelWebSearch"] == "true",
            remoteNodeBaseUrl = values["remoteNodeBaseUrl"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)
                ?.let(::normalizeMarsOpsBaseUrl).orEmpty(),
            remoteNodeToken = values["remoteNodeToken"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            auditedNodeEnabled = values["auditedNodeEnabled"] == "true",
            remoteNodeFullAccessEnabled = values["remoteNodeFullAccessEnabled"] == "true",
            auditedNodeId = values["auditedNodeId"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)
                ?: RemoteNodeConnectionConfig.DEFAULT_NODE_ID,
            auditedNodeEndpointUrl = values["auditedNodeEndpointUrl"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)
                ?: RemoteNodeConnectionConfig.DEFAULT_ENDPOINT_URL,
            auditedNodeBearerToken = values["auditedNodeBearerToken"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            otaSource = OtaUpdateSource.fromWire(values["otaSource"]),
            githubOtaRepo = values["githubOtaRepo"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)
                ?.takeIf { org.mobileagent.v2.app.ops.GithubOtaClient.normalizeRepoSlug(it) != null }
                ?: DEFAULT_GITHUB_OTA_REPO,
            githubOtaToken = values["githubOtaToken"]?.takeIf { it.isNotEmpty() }?.let(::decodeField),
            trajectoryCollectionEnabled = values["trajectoryCollectionEnabled"] != "false",
            embeddingEnabled = decodedEmbeddingEnabled,
            embeddingBaseUrl = decodedEmbeddingBaseUrl,
            embeddingModel = values["embeddingModel"]?.takeIf { it.isNotEmpty() }?.let(::decodeField).orEmpty(),
            embeddingApiKey = decodedEmbeddingApiKey,
            embeddingTimeoutMs = values["embeddingTimeoutMs"]?.toIntOrNull()
                ?.coerceIn(EmbeddingConfig.MIN_TIMEOUT_MS, EmbeddingConfig.MAX_TIMEOUT_MS)
                ?: EmbeddingConfig.DEFAULT_TIMEOUT_MS,
            embeddingMaxBatchSize = values["embeddingMaxBatchSize"]?.toIntOrNull()
                ?.coerceIn(EmbeddingConfig.MIN_BATCH_SIZE, EmbeddingConfig.MAX_BATCH_SIZE)
                ?: EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE,
            embeddingReusePrimaryAuth = decodedEmbeddingReusePrimaryAuth,
            embeddingProviderMode = decodedEmbeddingProviderMode,
            // Legacy encrypted files predate these keys: every field falls back to its safe default.
            videoCloudPreset = values["videoCloudPreset"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "local_only",
            videoCloudBaseUrl = values["videoCloudBaseUrl"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim().orEmpty(),
            videoCloudApiKey = values["videoCloudApiKey"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim()?.takeIf { it.isNotEmpty() },
            videoCloudModel = values["videoCloudModel"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim().orEmpty(),
            videoCloudReuseMainKey = values["videoCloudReuseMainKey"] != "false",
            videoDefaultLook = values["videoDefaultLook"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "abel_warm_film",
            videoDefaultOverlayFx = values["videoDefaultOverlayFx"]?.takeIf { it.isNotEmpty() }
                ?.let { runCatching { decodeField(it) }.getOrNull() }?.trim()?.lowercase()
                ?.takeIf { it.isNotEmpty() } ?: "none",
        )
        val profiles = ModelProviderPreset.entries.mapNotNull { provider ->
            val fields = values["profile.${provider.id}"]?.split(',') ?: return@mapNotNull null
            require(fields.size == 5) { "invalid encrypted provider profile" }
            val (url, slow, cascade, realtime, key) = fields.map(::decodeField)
            val primary = values["primaryModel.${provider.id}"]?.let(::decodeField) ?: slow
            provider to ProviderModelSettings(provider, url, slow, cascade, realtime, key.ifEmpty { null }, primary)
        }.toMap()
        val agyAcp = AgyAcpBridgeSettings.create(
            values["agyAcpBaseUrl"]?.let(::decodeField).orEmpty(),
            values["agyAcpToken"]?.let(::decodeField).orEmpty(),
            values["agyAcpEnabled"] == "true",
            values["agyAcpModel"]?.let(::decodeField).orEmpty(),
        )
        val modelPool = values["modelPoolJson"]?.takeIf { it.isNotEmpty() }?.let(::decodeField)?.let { raw ->
            runCatching { ModelPoolCodec.decode(raw) }.getOrNull()
        } ?: ModelPoolConfig()
        return StoredSettings(active, profiles, agyAcp, modelPool)
    }

    private fun encode(stored: StoredSettings): String = with(stored.active) { listOf(
        "baseUrl=${encodeField(baseUrl)}",
        "model=${encodeField(model)}",
        "primaryModel=${encodeField(primaryModel)}",
        "taskTokenBudgetTier=${taskTokenBudgetTier.name}",
        "taskStepLimit=$taskStepLimit",
        "dailyTokenLimit=$dailyTokenLimit",
        "dailyStepLimit=$dailyStepLimit",
        "stepLimitVersion=$STEP_LIMIT_SCHEMA_VERSION",
        "apiKey=${apiKey?.let(::encodeField).orEmpty()}",
        "reasoningEffort=${reasoningEffort.name}",
        "providerId=${encodeField(provider.id)}",
        "cascadeModel=${encodeField(cascadeModel)}",
        "realtimeModel=${encodeField(realtimeModel)}",
        "useProviderVoice=$useProviderVoice",
        "flashBaseUrl=${if (flashBaseUrl.isBlank()) "" else encodeField(flashBaseUrl)}",
        "flashModel=${if (flashModel.isBlank()) "" else encodeField(flashModel)}",
        "flashApiKey=${flashApiKey?.let(::encodeField).orEmpty()}",
        "flashReasoningEffort=${flashReasoningEffort.name}",
        "marsOpsBaseUrl=${encodeField(marsOpsBaseUrl)}",
        "marsOpsToken=${marsOpsToken?.let(::encodeField).orEmpty()}",
        "marsOpsAutoUpload=$marsOpsAutoUpload",
        "webSearchProvider=${if (webSearchProvider.isBlank()) "" else encodeField(webSearchProvider)}",
        "webSearchBaseUrl=${if (webSearchBaseUrl.isBlank()) "" else encodeField(webSearchBaseUrl)}",
        "webSearchApiKey=${webSearchApiKey?.let(::encodeField).orEmpty()}",
        "preferNativeModelWebSearch=$preferNativeModelWebSearch",
        "remoteNodeBaseUrl=${if (remoteNodeBaseUrl.isBlank()) "" else encodeField(remoteNodeBaseUrl)}",
        "remoteNodeToken=${remoteNodeToken?.let(::encodeField).orEmpty()}",
        "auditedNodeEnabled=$auditedNodeEnabled",
        "remoteNodeFullAccessEnabled=$remoteNodeFullAccessEnabled",
        "auditedNodeId=${encodeField(auditedNodeId)}",
        "auditedNodeEndpointUrl=${encodeField(auditedNodeEndpointUrl)}",
        "auditedNodeBearerToken=${auditedNodeBearerToken?.let(::encodeField).orEmpty()}",
        "otaSource=${otaSource.wire}",
        "githubOtaRepo=${encodeField(githubOtaRepo)}",
        "githubOtaToken=${githubOtaToken?.let(::encodeField).orEmpty()}",
        "trajectoryCollectionEnabled=$trajectoryCollectionEnabled",
        "embeddingEnabled=$embeddingEnabled",
        "embeddingProviderMode=${embeddingProviderMode.wire}",
        "embeddingReusePrimaryAuth=$embeddingReusePrimaryAuth",
        "embeddingBaseUrl=${encodeField(embeddingBaseUrl.trim())}",
        "embeddingModel=${encodeField(embeddingModel.trim())}",
        "embeddingApiKey=${encodeField(embeddingApiKey.trim())}",
        "embeddingTimeoutMs=${embeddingTimeoutMs.coerceIn(EmbeddingConfig.MIN_TIMEOUT_MS, EmbeddingConfig.MAX_TIMEOUT_MS)}",
        "embeddingMaxBatchSize=${embeddingMaxBatchSize.coerceIn(EmbeddingConfig.MIN_BATCH_SIZE, EmbeddingConfig.MAX_BATCH_SIZE)}",
        "videoCloudPreset=${encodeField(videoCloudPreset)}",
        "videoCloudBaseUrl=${if (videoCloudBaseUrl.isBlank()) "" else encodeField(videoCloudBaseUrl)}",
        "videoCloudApiKey=${videoCloudApiKey?.let(::encodeField).orEmpty()}",
        "videoCloudModel=${if (videoCloudModel.isBlank()) "" else encodeField(videoCloudModel)}",
        "videoCloudReuseMainKey=$videoCloudReuseMainKey",
        "videoDefaultLook=${encodeField(videoDefaultLook)}",
        "videoDefaultOverlayFx=${encodeField(videoDefaultOverlayFx)}",
        "agyAcpBaseUrl=${encodeField(stored.agyAcp.baseUrl)}",
        "agyAcpToken=${encodeField(stored.agyAcp.token)}",
        "agyAcpEnabled=${stored.agyAcp.enabled}",
        "agyAcpModel=${encodeField(stored.agyAcp.model)}",
        "modelPoolJson=${if (stored.modelPool.profiles.isEmpty() && stored.modelPool.slotBindings.isEmpty()) "" else encodeField(ModelPoolCodec.encode(stored.modelPool))}",
    ) }.plus(stored.profiles.filterKeys { it != stored.active.provider }.flatMap { (provider, profile) ->
        val values = listOf(profile.baseUrl, profile.slowModel, profile.cascadeModel, profile.realtimeModel, profile.apiKey.orEmpty())
        listOf(
            "profile.${provider.id}=" + values.joinToString(",", transform = ::encodeField),
            "primaryModel.${provider.id}=${encodeField(profile.primaryModel)}",
        )
    }).joinToString("\n")

    private fun encodeField(value: String): String =
        Base64.getEncoder().encodeToString(value.toByteArray(StandardCharsets.UTF_8))

    private fun decodeField(value: String): String =
        Base64.getDecoder().decode(value).toString(StandardCharsets.UTF_8)

    private class AndroidStorage(private val file: AtomicFile) : Storage {
        override fun read(): ByteArray? = try {
            file.readFully()
        } catch (missing: FileNotFoundException) {
            if (file.baseFile.exists()) throw missing
            null
        }

        override fun write(bytes: ByteArray) {
            val output = file.startWrite()
            try {
                output.write(bytes)
                file.finishWrite(output)
            } catch (error: Throwable) {
                file.failWrite(output)
                throw error
            }
        }

        override fun delete() = file.delete()
    }

    companion object {
        internal const val DEFAULT_TASK_STEP_LIMIT = 128L
        internal const val DEFAULT_DAILY_STEP_LIMIT = 1_024L
        internal const val DEFAULT_DAILY_TOKEN_LIMIT = 50_000_000L
        const val DEFAULT_MARS_OPS_BASE_URL = "http://127.0.0.1:9100"
        val DEFAULT_GITHUB_OTA_REPO: String = BuildConfig.DEFAULT_GITHUB_OTA_REPO
        private const val LEGACY_DEFAULT_TASK_STEP_LIMIT = 32L
        private const val PREV_DEFAULT_TASK_STEP_LIMIT = 64L
        private const val LEGACY_DEFAULT_DAILY_STEP_LIMIT = 128L
        private const val PREV_DEFAULT_DAILY_STEP_LIMIT = 512L
        private const val LEGACY_DEFAULT_DAILY_TOKEN_LIMIT = 2_000_000L
        private const val STEP_LIMIT_SCHEMA_VERSION = 3
        private const val CONFIG_FILE = "v2-cloud-config.enc"
        private const val KEY_ALIAS = "org.mobileagent.v2.app.cloud-config.aes"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128
        private val lock = Any()
        private val marsOpsCleartextHosts = setOf("10.0.2.2", "127.0.0.1", "localhost")

        private fun androidSecretKey(create: Boolean): SecretKey {
            val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
            keyStore.getKey(KEY_ALIAS, null)?.let { return it as SecretKey }
            check(create) { "encrypted configuration key is unavailable" }
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            generator.init(
                KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setKeySize(256)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .build(),
            )
            return generator.generateKey()
        }

        fun requireHttpsEndpoint(value: String): URI {
            val uri = CloudSlowBrainProtocol.requireHttpsEndpoint(value)
            require(uri.query == null) { "cloud endpoint must not contain a query" }
            return uri
        }

        fun normalizeMarsOpsBaseUrl(value: String): String {
            require(value.none { it.isISOControl() }) { "Mars Ops URL must not contain control characters" }
            val uri = try {
                URI(value).parseServerAuthority()
            } catch (_: URISyntaxException) {
                throw IllegalArgumentException("Malformed Mars Ops URL")
            }
            val host = requireNotNull(uri.host) { "Mars Ops URL must have a valid host" }
            val scheme = uri.scheme?.lowercase()
            require(scheme == "https" || scheme == "http") { "Mars Ops URL must use HTTP or HTTPS" }
            require(uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null) {
                "Mars Ops URL must not contain user info, a query, or a fragment"
            }
            require(uri.rawAuthority?.endsWith(':') != true && (uri.port == -1 || uri.port in 1..65535)) {
                "Mars Ops URL has an invalid port"
            }
            require(uri.path.orEmpty().none { it.isISOControl() }) { "Mars Ops URL must not contain control characters" }
            require(scheme == "https" || host.lowercase() in marsOpsCleartextHosts) {
                "Mars Ops HTTP host is not allowed"
            }
            return value.trimEnd('/')
        }
    }

}
