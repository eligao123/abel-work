package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale

/** Abstract capability tier used by swarm planning and pool lease scheduling (decoupled from concrete Keys/URLs). */
enum class ModelTier(val wireValue: String, val labelZh: String) {
    FAST("fast", "极速"),
    BALANCED("balanced", "均衡"),
    DEEP_REASONING("deep_reasoning", "深度"),
    ;

    companion object {
        private val FAST_TIER_REGEX = Regex(
            """(?:^|[-_/.])(?:flash|turbo|mini|lite|haiku|nano|instant|fast)(?:[-_/.]|$)""",
            RegexOption.IGNORE_CASE,
        )

        fun fromWire(raw: String?): ModelTier? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull {
                it.wireValue == normalized || it.name.equals(raw.trim(), ignoreCase = true)
            }
        }

        fun inferFromModel(model: String): ModelTier {
            val clean = model.trim()
            if (clean.isEmpty()) return BALANCED
            return when {
                ModelCapabilityClassifier.isThinkingModel(clean) -> DEEP_REASONING
                FAST_TIER_REGEX.containsMatchIn(clean) -> FAST
                else -> BALANCED
            }
        }
    }
}

/** Capability tags indexed for multi-agent key-pool matching. */
enum class ModelCapability(val wireValue: String, val labelZh: String) {
    TOOLS("tools", "工具"),
    VISION("vision", "视觉"),
    CODE("code", "代码"),
    MULTILINGUAL("multilingual", "多语种"),
    LONG_CONTEXT("long_context", "长文本"),
    ;

    companion object {
        fun fromWire(raw: String?): ModelCapability? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull {
                it.wireValue == normalized || it.name.equals(raw.trim(), ignoreCase = true)
            }
        }

        fun deriveDefault(
            model: String,
            supportsTools: Boolean,
            supportsVision: Boolean,
        ): Set<ModelCapability> = buildSet {
            if (supportsTools) add(TOOLS)
            if (supportsVision) add(VISION)
            val lower = model.lowercase(Locale.ROOT)
            if ("coder" in lower || "code" in lower || "codex" in lower ||
                "claude" in lower || "gpt-4" in lower || "gpt-5" in lower || "deepseek" in lower
            ) {
                add(CODE)
            }
            if ("gemini" in lower || "qwen" in lower || "gpt" in lower ||
                "claude" in lower || "deepseek" in lower || "glm" in lower
            ) {
                add(MULTILINGUAL)
            }
            if ("128k" in lower || "200k" in lower || "1m" in lower ||
                "long" in lower || "gemini" in lower || "claude" in lower
            ) {
                add(LONG_CONTEXT)
            }
        }

        fun synchronize(
            capabilities: Set<ModelCapability>,
            supportsTools: Boolean,
            supportsVision: Boolean,
        ): Set<ModelCapability> = buildSet {
            addAll(capabilities)
            if (supportsTools) add(TOOLS) else remove(TOOLS)
            if (supportsVision) add(VISION) else remove(VISION)
        }
    }
}

/**
 * A single API endpoint + credential + capability profile in the multi-key model pool.
 * Never exposes [apiKey] in [toString].
 */
data class ModelPoolProfile(
    val profileId: String,
    val displayName: String,
    val baseUrl: String,
    val model: String,
    val apiKey: String? = null,
    val supportsTools: Boolean = true,
    val supportsVision: Boolean = false,
    val timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    val enabled: Boolean = true,
    val tier: ModelTier = ModelTier.inferFromModel(model),
    val capabilities: Set<ModelCapability> = ModelCapability.deriveDefault(model, supportsTools, supportsVision),
    val maxConcurrency: Int = DEFAULT_MAX_CONCURRENCY,
    val workerAlias: String = ModelPoolCodec.deriveWorkerAlias(displayName, profileId),
    val supportsReasoningEffort: Boolean = ModelPoolCodec.inferSupportsReasoningEffort(model),
) {
    val isDefaultPrimary: Boolean get() = profileId == DEFAULT_PROFILE_ID

    val hasApiKey: Boolean get() = !apiKey.isNullOrBlank()

    val clampedMaxConcurrency: Int
        get() = maxConcurrency.coerceIn(MIN_MAX_CONCURRENCY, MAX_MAX_CONCURRENCY)

    fun hasCapability(capability: ModelCapability): Boolean = when (capability) {
        ModelCapability.TOOLS -> supportsTools && (ModelCapability.TOOLS in capabilities || capabilities.isEmpty())
        ModelCapability.VISION -> supportsVision && (ModelCapability.VISION in capabilities || capabilities.isEmpty())
        else -> capability in capabilities
    }

    fun maskedApiKey(): String {
        val raw = apiKey?.trim().orEmpty()
        if (raw.isEmpty()) return "未配置"
        return if (raw.length >= 10) "已配置 ••••${raw.takeLast(4)}" else "已配置 ••••"
    }

    override fun toString(): String =
        "ModelPoolProfile(profileId=$profileId, workerAlias=$workerAlias, displayName=$displayName, model=$model, " +
            "tier=${tier.wireValue}, maxConcurrency=$clampedMaxConcurrency, " +
            "supportsReasoningEffort=$supportsReasoningEffort, tools=$supportsTools, vision=$supportsVision, " +
            "timeoutSeconds=$timeoutSeconds, enabled=$enabled, keyPresent=$hasApiKey)"

    companion object {
        const val DEFAULT_PROFILE_ID = "default-primary"
        const val DEFAULT_DISPLAY_NAME = "默认主档案"
        const val DEFAULT_TIMEOUT_SECONDS = 90
        const val MIN_TIMEOUT_SECONDS = 4
        const val MAX_TIMEOUT_SECONDS = 120
        const val DEFAULT_MAX_CONCURRENCY = 2
        const val MIN_MAX_CONCURRENCY = 1
        const val MAX_MAX_CONCURRENCY = 4
        const val MAX_WORKER_ALIAS_CHARS = 48
    }
}

/**
 * Multi-key model pool configuration with per-[ModelRoleSlot] ordered primary/backup profile bindings.
 * Unconfigured slots automatically fall back to [ModelPoolProfile.DEFAULT_PROFILE_ID].
 */
data class ModelPoolConfig(
    val profiles: List<ModelPoolProfile> = emptyList(),
    val slotBindings: Map<ModelRoleSlot, List<String>> = emptyMap(),
) {
    fun profileById(profileId: String): ModelPoolProfile? =
        profiles.firstOrNull { it.profileId == profileId }

    fun defaultPrimaryProfile(): ModelPoolProfile? =
        profileById(ModelPoolProfile.DEFAULT_PROFILE_ID) ?: profiles.firstOrNull()

    /**
     * Returns ordered candidate profiles configured for [slot].
     * When [slot] has no valid binding, falls back automatically to the default primary profile.
     */
    fun effectiveSlotProfiles(slot: ModelRoleSlot): List<ModelPoolProfile> {
        val boundIds = slotBindings[slot].orEmpty()
        val resolved = boundIds.mapNotNull(::profileById).distinctBy { it.profileId }
        if (resolved.isNotEmpty()) return resolved
        return listOfNotNull(defaultPrimaryProfile())
    }

    fun isSlotExplicitlyBound(slot: ModelRoleSlot): Boolean =
        slotBindings[slot].orEmpty().any { id -> profileById(id) != null }

    fun backupProfiles(): List<ModelPoolProfile> =
        profiles.filterNot { it.isDefaultPrimary }

    override fun toString(): String =
        "ModelPoolConfig(profiles=${profiles.size}, boundSlots=${slotBindings.keys.map { it.wireValue }})"
}

object ModelPoolCodec {
    private val jsonCodec = StrictJsonCodec(
        maxDepth = 12,
        rejectDuplicateKeys = true,
        rejectUnescapedControls = true,
    )
    private val PROFILE_ID_REGEX = Regex("""^[a-z0-9][a-z0-9_-]{1,47}$""")
    val WORKER_ALIAS_REGEX = Regex("""^[a-zA-Z0-9][a-zA-Z0-9._-]{0,47}$""")
    private val LEGACY_NON_REASONING_REGEX = Regex(
        """(?:^|[-_/.])(?:gpt-3\.5|text-davinci|babbage|ada|curie|llama-?2)(?:[-_/.]|$)""",
        RegexOption.IGNORE_CASE,
    )
    private const val MAX_DISPLAY_NAME_CHARS = 48
    private const val MAX_MODEL_CHARS = 128
    private const val MAX_PROFILES = 24

    fun inferSupportsReasoningEffort(model: String): Boolean {
        val clean = model.trim()
        if (clean.isEmpty()) return true
        return !LEGACY_NON_REASONING_REGEX.containsMatchIn(clean)
    }

    fun deriveWorkerAlias(displayName: String, fallbackProfileId: String): String {
        val trimmedName = displayName.trim()
        if (trimmedName.isNotEmpty() &&
            !trimmedName.contains("://") &&
            !org.mobileagent.v2.app.variant.VariantSecretGuard.containsSecret(trimmedName)
        ) {
            val normalizedName = trimmedName
                .replace(Regex("""[^a-zA-Z0-9._-]+"""), "-")
                .trim('.', '_', '-')
                .take(ModelPoolProfile.MAX_WORKER_ALIAS_CHARS)
            if (WORKER_ALIAS_REGEX.matches(normalizedName)) {
                return normalizedName
            }
        }
        val normalizedId = fallbackProfileId.trim()
            .replace(Regex("""[^a-zA-Z0-9._-]+"""), "-")
            .trim('.', '_', '-')
            .take(ModelPoolProfile.MAX_WORKER_ALIAS_CHARS)
        return if (WORKER_ALIAS_REGEX.matches(normalizedId)) normalizedId else "worker-default"
    }

    fun normalizeProfileId(raw: String): String {
        val candidate = raw.trim().lowercase(Locale.ROOT)
            .replace(Regex("""[^a-z0-9_-]+"""), "-")
            .trim('-', '_')
            .take(48)
        return if (PROFILE_ID_REGEX.matches(candidate)) candidate else "pool-${candidate.ifEmpty { "profile" }}".take(48)
    }

    fun validateProfile(profile: ModelPoolProfile, requireApiKey: Boolean = false): ModelPoolProfile {
        val cleanId = profile.profileId.trim().lowercase(Locale.ROOT)
        require(PROFILE_ID_REGEX.matches(cleanId)) { "档案 ID 格式无效" }
        val cleanName = profile.displayName.trim()
        require(cleanName.isNotEmpty() && cleanName.length <= MAX_DISPLAY_NAME_CHARS) {
            "档案名称不能为空且不超过 $MAX_DISPLAY_NAME_CHARS 字"
        }
        val cleanBaseUrl = profile.baseUrl.trim()
        val endpoint = EncryptedConfigStore.requireHttpsEndpoint(cleanBaseUrl)
        val cleanModel = profile.model.trim()
        require(cleanModel.isNotEmpty() && cleanModel.length <= MAX_MODEL_CHARS) { "模型 ID 不能为空且不超过 $MAX_MODEL_CHARS 字" }
        require(profile.timeoutSeconds in ModelPoolProfile.MIN_TIMEOUT_SECONDS..ModelPoolProfile.MAX_TIMEOUT_SECONDS) {
            "超时时间须在 ${ModelPoolProfile.MIN_TIMEOUT_SECONDS}..${ModelPoolProfile.MAX_TIMEOUT_SECONDS} 秒之间"
        }
        val cleanKey = profile.apiKey?.trim()?.takeIf { it.isNotEmpty() }
        if (requireApiKey) {
            require(cleanKey != null) { "请填写 API Key" }
        }
        if (cleanKey != null) {
            require(ModelDiscoveryService.isValidKey(cleanKey)) { "API Key 格式无效" }
            ModelDiscoveryService.requireNoKeyInEndpoint(endpoint, cleanKey)
            require(!cleanModel.contains(cleanKey)) { "模型 ID 不可包含凭据" }
        }
        val rawAlias = profile.workerAlias.trim()
        val cleanAlias = if (rawAlias.isEmpty()) {
            deriveWorkerAlias(cleanName, cleanId)
        } else {
            require(WORKER_ALIAS_REGEX.matches(rawAlias)) {
                "安全别名仅支持字母、数字及 ._- 且不超过 ${ModelPoolProfile.MAX_WORKER_ALIAS_CHARS} 字符"
            }
            require(!rawAlias.contains("://") && !org.mobileagent.v2.app.variant.VariantSecretGuard.containsSecret(rawAlias)) {
                "安全别名不可包含 URL 或凭据特征"
            }
            require(cleanKey == null || !rawAlias.contains(cleanKey)) { "安全别名不可包含凭据" }
            rawAlias
        }
        val syncedCapabilities = ModelCapability.synchronize(
            capabilities = profile.capabilities,
            supportsTools = profile.supportsTools,
            supportsVision = profile.supportsVision,
        )
        val clampedConcurrency = profile.maxConcurrency.coerceIn(
            ModelPoolProfile.MIN_MAX_CONCURRENCY,
            ModelPoolProfile.MAX_MAX_CONCURRENCY,
        )
        return profile.copy(
            profileId = cleanId,
            displayName = cleanName,
            baseUrl = cleanBaseUrl,
            model = cleanModel,
            apiKey = cleanKey,
            capabilities = syncedCapabilities,
            maxConcurrency = clampedConcurrency,
            workerAlias = cleanAlias,
        )
    }

    fun synthesizeDefaultPrimary(
        active: EncryptedConfigStore.CloudSettings,
        storedPrimary: ModelPoolProfile? = null,
    ): ModelPoolProfile {
        val resolvedModel = active.cascadeModel.ifBlank { active.model }
        val tools = storedPrimary?.supportsTools ?: true
        val vision = storedPrimary?.supportsVision ?: true
        val tier = storedPrimary?.tier ?: ModelTier.inferFromModel(resolvedModel)
        val caps = storedPrimary?.capabilities?.let {
            ModelCapability.synchronize(it, tools, vision)
        } ?: ModelCapability.deriveDefault(resolvedModel, tools, vision)
        val concurrency = (storedPrimary?.maxConcurrency ?: ModelPoolProfile.DEFAULT_MAX_CONCURRENCY)
            .coerceIn(ModelPoolProfile.MIN_MAX_CONCURRENCY, ModelPoolProfile.MAX_MAX_CONCURRENCY)
        val alias = storedPrimary?.workerAlias?.trim()?.takeIf {
            WORKER_ALIAS_REGEX.matches(it) &&
                !it.contains("://") &&
                !org.mobileagent.v2.app.variant.VariantSecretGuard.containsSecret(it)
        } ?: deriveWorkerAlias(ModelPoolProfile.DEFAULT_DISPLAY_NAME, ModelPoolProfile.DEFAULT_PROFILE_ID)
        val supportsEffort = storedPrimary?.supportsReasoningEffort ?: inferSupportsReasoningEffort(resolvedModel)
        return ModelPoolProfile(
            profileId = ModelPoolProfile.DEFAULT_PROFILE_ID,
            displayName = ModelPoolProfile.DEFAULT_DISPLAY_NAME,
            baseUrl = active.baseUrl,
            model = resolvedModel,
            apiKey = active.apiKey,
            supportsTools = tools,
            supportsVision = vision,
            timeoutSeconds = (storedPrimary?.timeoutSeconds ?: ModelPoolProfile.DEFAULT_TIMEOUT_SECONDS)
                .coerceIn(ModelPoolProfile.MIN_TIMEOUT_SECONDS, ModelPoolProfile.MAX_TIMEOUT_SECONDS),
            enabled = true,
            tier = tier,
            capabilities = caps,
            maxConcurrency = concurrency,
            workerAlias = alias,
            supportsReasoningEffort = supportsEffort,
        )
    }

    fun encode(pool: ModelPoolConfig): String {
        val profilesJson = pool.profiles.take(MAX_PROFILES).map { p ->
            linkedMapOf<String, Any?>(
                "profileId" to p.profileId,
                "displayName" to p.displayName,
                "baseUrl" to p.baseUrl,
                "model" to p.model,
                "apiKey" to p.apiKey,
                "supportsTools" to p.supportsTools,
                "supportsVision" to p.supportsVision,
                "timeoutSeconds" to p.timeoutSeconds,
                "enabled" to p.enabled,
                "tier" to p.tier.wireValue,
                "capabilities" to p.capabilities.map { it.wireValue }.sorted(),
                "maxConcurrency" to p.clampedMaxConcurrency,
                "workerAlias" to p.workerAlias,
                "supportsReasoningEffort" to p.supportsReasoningEffort,
            )
        }
        val bindingsJson = linkedMapOf<String, Any?>()
        for ((slot, ids) in pool.slotBindings) {
            val cleaned = ids.map { it.trim().lowercase(Locale.ROOT) }.filter { it.isNotEmpty() }.distinct()
            if (cleaned.isNotEmpty()) {
                bindingsJson[slot.wireValue] = cleaned
            }
        }
        return StrictJsonCodec.encode(
            linkedMapOf<String, Any?>(
                "version" to 1,
                "profiles" to profilesJson,
                "slotBindings" to bindingsJson,
            ),
        )
    }

    fun decode(raw: String): ModelPoolConfig {
        val root = jsonCodec.parseObject(raw)
        val rawProfiles = (root["profiles"] as? List<*>).orEmpty().take(MAX_PROFILES)
        val profiles = rawProfiles.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val profileId = (obj["profileId"] as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            val displayName = (obj["displayName"] as? String)?.trim()?.takeIf { it.isNotEmpty() } ?: profileId
            val baseUrl = (obj["baseUrl"] as? String)?.trim().orEmpty()
            val model = (obj["model"] as? String)?.trim().orEmpty()
            if (baseUrl.isEmpty() || model.isEmpty()) return@mapNotNull null
            val apiKey = (obj["apiKey"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
            val supportsTools = obj["supportsTools"] as? Boolean ?: true
            val supportsVision = obj["supportsVision"] as? Boolean ?: false
            val timeoutSeconds = parseInt(obj["timeoutSeconds"])
                ?.coerceIn(ModelPoolProfile.MIN_TIMEOUT_SECONDS, ModelPoolProfile.MAX_TIMEOUT_SECONDS)
                ?: ModelPoolProfile.DEFAULT_TIMEOUT_SECONDS
            val enabled = obj["enabled"] as? Boolean ?: true
            val tier = ModelTier.fromWire(obj["tier"] as? String) ?: ModelTier.inferFromModel(model)
            val rawCaps = (obj["capabilities"] as? List<*>)
                ?.mapNotNull { ModelCapability.fromWire(it as? String) }
                ?.toSet()
            val capabilities = if (rawCaps != null) {
                ModelCapability.synchronize(rawCaps, supportsTools, supportsVision)
            } else {
                ModelCapability.deriveDefault(model, supportsTools, supportsVision)
            }
            val maxConcurrency = parseInt(obj["maxConcurrency"])
                ?.coerceIn(ModelPoolProfile.MIN_MAX_CONCURRENCY, ModelPoolProfile.MAX_MAX_CONCURRENCY)
                ?: ModelPoolProfile.DEFAULT_MAX_CONCURRENCY
            val rawAlias = (obj["workerAlias"] as? String)?.trim()
            val workerAlias = if (!rawAlias.isNullOrEmpty() && WORKER_ALIAS_REGEX.matches(rawAlias)) {
                rawAlias
            } else {
                deriveWorkerAlias(displayName, profileId)
            }
            val supportsReasoningEffort = obj["supportsReasoningEffort"] as? Boolean
                ?: inferSupportsReasoningEffort(model)
            runCatching {
                validateProfile(
                    ModelPoolProfile(
                        profileId = profileId,
                        displayName = displayName,
                        baseUrl = baseUrl,
                        model = model,
                        apiKey = apiKey,
                        supportsTools = supportsTools,
                        supportsVision = supportsVision,
                        timeoutSeconds = timeoutSeconds,
                        enabled = enabled,
                        tier = tier,
                        capabilities = capabilities,
                        maxConcurrency = maxConcurrency,
                        workerAlias = workerAlias,
                        supportsReasoningEffort = supportsReasoningEffort,
                    ),
                )
            }.getOrNull()
        }.distinctBy { it.profileId }

        val rawBindings = (root["slotBindings"] as? Map<*, *>).orEmpty()
        val bindings = linkedMapOf<ModelRoleSlot, List<String>>()
        for ((k, v) in rawBindings) {
            val slot = ModelRoleSlot.fromWire(k as? String) ?: continue
            val ids = (v as? List<*>)?.mapNotNull { (it as? String)?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty) }
                ?.distinct()
                .orEmpty()
            if (ids.isNotEmpty()) bindings[slot] = ids
        }
        return ModelPoolConfig(profiles = profiles, slotBindings = bindings)
    }

    private fun parseInt(raw: Any?): Int? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asIntOrNull()
        is Number -> raw.toInt()
        else -> null
    }
}

/** Pure-Kotlin display formatter for Settings multi-key pool rows, ensuring zero secret leakage. */
object ModelPoolSettingsPolicy {
    fun formatProfileSummary(profile: ModelPoolProfile): String {
        val caps = buildList {
            add("@${profile.workerAlias}")
            add(profile.tier.labelZh)
            add("并发${profile.clampedMaxConcurrency}")
            if (profile.supportsReasoningEffort) add("思考参数")
            if (profile.supportsTools) add("Tools")
            if (profile.supportsVision) add("Vision")
            add("${profile.timeoutSeconds}s")
            if (!profile.enabled) add("已停用")
        }.joinToString(" · ")
        val prefix = if (profile.isDefaultPrimary) "主配置 · " else ""
        return "$prefix${profile.model} · ${profile.maskedApiKey()} · $caps"
    }

    fun formatSlotBindingSummary(pool: ModelPoolConfig, slot: ModelRoleSlot): String {
        val boundIds = pool.slotBindings[slot].orEmpty()
        val resolved = boundIds.mapNotNull(pool::profileById)
        if (resolved.isEmpty()) return "默认主档案（自动回退）"
        return resolved.joinToString(" → ") { it.displayName }
    }
}
