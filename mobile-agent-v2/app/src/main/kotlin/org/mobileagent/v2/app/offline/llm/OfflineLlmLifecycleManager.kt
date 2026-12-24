package org.mobileagent.v2.app.offline.llm

import android.app.ActivityManager
import android.content.Context
import org.mobileagent.v2.app.funnel.LocalEmbeddedModelEngine
import org.mobileagent.v2.app.funnel.LocalModelDescriptor
import org.mobileagent.v2.app.funnel.LocalModelOutput
import org.mobileagent.v2.app.funnel.LocalModelState
import org.mobileagent.v2.app.model.InstalledLocalModel
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/** Converts an installed OFFLINE_LLM package into an [OfflineLlmConfig], or null when incomplete. */
fun InstalledLocalModel.toOfflineLlmConfig(): OfflineLlmConfig? {
    val ggufName = item.primaryGgufFileName() ?: return null
    val modelFile = file(ggufName)
    if (!modelFile.isFile) return null
    val minDeviceTotalRamMb = if (item.minRamGb > 0) item.minRamGb * 900 else 0
    val contextTokens = item.contextLength
        .takeIf { it in MIN_OFFLINE_CONTEXT_TOKENS..PromptTemplateFormatter.MAX_CONTEXT_TOKENS }
        ?: PromptTemplateFormatter.MAX_CONTEXT_TOKENS
    return OfflineLlmConfig(
        modelId = item.modelId,
        modelFilePath = modelFile.absolutePath,
        promptTemplate = item.promptTemplate.trim().ifEmpty { "chatml" },
        contextTokens = contextTokens,
        minRamMb = OfflineLlmLifecycleManager.MIN_USABLE_RAM_MB,
        minDeviceTotalRamMb = minDeviceTotalRamMb,
    )
}

private const val MIN_OFFLINE_CONTEXT_TOKENS = 512

/**
 * Single-resident, mutex-guarded lifecycle manager for the offline 4B GGUF model.
 * Only one model is ever loaded; cloud execution is never attempted here.
 */
class OfflineLlmLifecycleManager(
    private val engine: OfflineLlmEngine,
    private val availableMemoryMbProvider: () -> Int,
    private val clockMsProvider: () -> Long = System::currentTimeMillis,
    private val idleTimeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS,
    private val minUsableRamMb: Int = MIN_USABLE_RAM_MB,
    private val totalMemoryMbProvider: () -> Int = { Int.MAX_VALUE },
) {
    private val lock = Any()
    private var runtimeState: OfflineLlmRuntimeState = OfflineLlmRuntimeState.NotInstalled
    private var loadedConfig: OfflineLlmConfig? = null
    private var lastUsedAtMs: Long = 0L
    private var lastModelId: String? = null
    private var lastModelFileSizeBytes: Long = 0L

    fun currentState(): OfflineLlmRuntimeState = synchronized(lock) { runtimeState }

    fun inspectState(installedModelId: String?, fileSizeBytes: Long): OfflineLlmRuntimeState =
        synchronized(lock) { inspectStateLocked(installedModelId, fileSizeBytes) }

    /**
     * Loads [config] if needed. Preconditions fail closed to a visible state
     * ([OfflineLlmRuntimeState.NativeUnavailable] / [OfflineLlmRuntimeState.InsufficientRam])
     * and never attempt native inference.
     */
    fun ensureLoaded(config: OfflineLlmConfig): Result<OfflineLlmRuntimeState> {
        synchronized(lock) {
            if (!engine.isNativeAvailable) {
                val unavailable = OfflineLlmRuntimeState.NativeUnavailable("abel_llm_jni")
                runtimeState = unavailable
                lastModelId = config.modelId
                return Result.success(unavailable)
            }
            if (config.minDeviceTotalRamMb > 0) {
                val totalMb = runCatching { totalMemoryMbProvider() }.getOrDefault(0).coerceAtLeast(0)
                if (totalMb < config.minDeviceTotalRamMb) {
                    val insufficient = OfflineLlmRuntimeState.InsufficientRam(
                        availableMb = totalMb,
                        requiredMb = config.minDeviceTotalRamMb,
                    )
                    runtimeState = insufficient
                    lastModelId = config.modelId
                    return Result.success(insufficient)
                }
            }
            val availableMb = runCatching { availableMemoryMbProvider() }.getOrDefault(0).coerceAtLeast(0)
            val requiredMb = maxOf(config.minRamMb.coerceAtLeast(0), minUsableRamMb.coerceAtLeast(0))
            if (availableMb < requiredMb) {
                val insufficient = OfflineLlmRuntimeState.InsufficientRam(availableMb, requiredMb)
                runtimeState = insufficient
                lastModelId = config.modelId
                return Result.success(insufficient)
            }
            val currentLoaded = loadedConfig
            if (currentLoaded != null &&
                currentLoaded.modelId == config.modelId &&
                currentLoaded.modelFilePath == config.modelFilePath &&
                runtimeState is OfflineLlmRuntimeState.Loaded
            ) {
                lastUsedAtMs = nowMs()
                return Result.success(OfflineLlmRuntimeState.Loaded(config.modelId, estimatedRamMb(config)))
            }
            runtimeState = OfflineLlmRuntimeState.Loading(config.modelId)
            lastModelId = config.modelId
            if (currentLoaded != null) {
                runCatching { engine.unload() }
                loadedConfig = null
            }
            val loaded = runCatching { engine.load(config) }.getOrDefault(false)
            if (!loaded) {
                val failed = OfflineLlmRuntimeState.LoadFailed("模型文件无效或加载失败")
                runtimeState = failed
                return Result.failure(IllegalStateException("模型文件无效或加载失败"))
            }
            loadedConfig = config
            lastModelFileSizeBytes = runCatching { File(config.modelFilePath).length() }.getOrDefault(0L)
            lastUsedAtMs = nowMs()
            val state = OfflineLlmRuntimeState.Loaded(config.modelId, estimatedRamMb(config))
            runtimeState = state
            return Result.success(state)
        }
    }

    fun generateStreaming(
        config: OfflineLlmConfig,
        prompt: String,
        maxTokens: Int,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
        onToken: (String) -> Unit,
    ): Result<OfflineLlmResult> {
        val loaded = ensureLoaded(config)
        val state = loaded.getOrElse { return Result.failure(it) }
        if (state !is OfflineLlmRuntimeState.Loaded) {
            return Result.failure(IllegalStateException(state.label))
        }
        synchronized(lock) { lastUsedAtMs = nowMs() }
        val result = runCatching {
            engine.generateStreaming(
                prompt = prompt,
                maxTokens = maxTokens,
                temperature = config.temperature,
                deadlineNanos = deadlineNanos,
                isCancelled = isCancelled,
                onToken = onToken,
            )
        }
        synchronized(lock) { lastUsedAtMs = nowMs() }
        return result
    }

    fun unload(reason: String = "manual") {
        synchronized(lock) { unloadLocked(reason) }
    }

    fun unloadIfIdle(): Boolean = synchronized(lock) {
        val current = loadedConfig ?: return false
        val idleFor = nowMs() - lastUsedAtMs
        if (idleFor >= idleTimeoutMs) {
            unloadLocked("idle")
            true
        } else {
            false
        }
    }

    fun onTrimMemory(level: Int): Boolean {
        if (level < TRIM_MEMORY_UI_HIDDEN_LEVEL) return false
        val hadLoaded = synchronized(lock) { loadedConfig != null }
        unload("trim_memory")
        return hadLoaded
    }

    private fun unloadLocked(reason: String) {
        val current = loadedConfig
        if (current != null || runtimeState is OfflineLlmRuntimeState.Loaded || runtimeState is OfflineLlmRuntimeState.Loading) {
            runCatching { engine.unload() }
        }
        loadedConfig = null
        val modelId = lastModelId ?: current?.modelId
        runtimeState = if (modelId.isNullOrBlank()) {
            OfflineLlmRuntimeState.NotInstalled
        } else {
            OfflineLlmRuntimeState.Unloaded(modelId, lastModelFileSizeBytes)
        }
    }

    private fun inspectStateLocked(installedModelId: String?, fileSizeBytes: Long): OfflineLlmRuntimeState {
        val installedId = installedModelId?.trim().orEmpty()
        if (installedId.isEmpty()) {
            loadedConfig = null
            runtimeState = OfflineLlmRuntimeState.NotInstalled
            return runtimeState
        }
        lastModelId = installedId
        lastModelFileSizeBytes = fileSizeBytes.coerceAtLeast(0L)
        val current = runtimeState
        val currentLoaded = loadedConfig
        if (currentLoaded != null &&
            currentLoaded.modelId == installedId &&
            current is OfflineLlmRuntimeState.Loaded
        ) {
            return current
        }
        if (current is OfflineLlmRuntimeState.Loading && current.modelId == installedId) return current
        if (!engine.isNativeAvailable) {
            val unavailable = OfflineLlmRuntimeState.NativeUnavailable("abel_llm_jni")
            runtimeState = unavailable
            return unavailable
        }
        if (current is OfflineLlmRuntimeState.InsufficientRam) return current
        if (current is OfflineLlmRuntimeState.LoadFailed) return current
        val unloaded = OfflineLlmRuntimeState.Unloaded(installedId, lastModelFileSizeBytes)
        runtimeState = unloaded
        return unloaded
    }

    private fun estimatedRamMb(config: OfflineLlmConfig): Int =
        maxOf(config.minRamMb.coerceAtLeast(0), minUsableRamMb.coerceAtLeast(0))

    private fun nowMs(): Long = runCatching { clockMsProvider() }.getOrDefault(0L)

    companion object {
        const val MIN_USABLE_RAM_MB: Int = 2560
        const val DEFAULT_IDLE_TIMEOUT_MS: Long = 5L * 60L * 1000L
        const val TRIM_MEMORY_UI_HIDDEN_LEVEL: Int = 20

        private val sharedInstance = AtomicReference<OfflineLlmLifecycleManager?>(null)

        fun shared(context: Context): OfflineLlmLifecycleManager {
            val appContext = context.applicationContext ?: context
            sharedInstance.get()?.let { return it }
            val created = OfflineLlmLifecycleManager(
                engine = NativeLlamaJniBridge(),
                availableMemoryMbProvider = {
                    runCatching { availableMemoryMb(appContext) }.getOrDefault(0)
                },
                totalMemoryMbProvider = {
                    runCatching { totalMemoryMb(appContext) }.getOrDefault(0)
                },
            )
            return sharedInstance.compareAndSet(null, created).let {
                if (it) created else sharedInstance.get()!!
            }
        }

        private fun availableMemoryMb(context: Context): Int {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0
            val info = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(info)
            return (info.availMem / (1024L * 1024L)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }

        private fun totalMemoryMb(context: Context): Int {
            val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0
            val info = ActivityManager.MemoryInfo()
            activityManager.getMemoryInfo(info)
            return (info.totalMem / (1024L * 1024L)).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        }
    }
}

/**
 * Adapter connecting the L2 embedded model contract to the offline 4B lifecycle manager.
 * It never touches cloud APIs and reports structured state cleanly for UI/router callers.
 */
class OfflineLlmEmbeddedModelAdapter(
    private val manager: OfflineLlmLifecycleManager,
    private val modelsDir: File,
    private val activeConfigProvider: () -> OfflineLlmConfig? = { null },
) : LocalEmbeddedModelEngine {
    @Volatile
    private var loadedConfig: OfflineLlmConfig? = null

    @Volatile
    private var loadedDescriptor: LocalModelDescriptor? = null

    override fun inspectState(): LocalModelState {
        val activeConfig = activeConfigProvider() ?: loadedConfig
        if (activeConfig == null) {
            val modelFile = findLargestGguf(modelsDir)
            return if (modelFile != null) {
                LocalModelState.ReadyUnloaded(modelFile.name, modelFile.length())
            } else {
                LocalModelState.NotInstalled
            }
        }
        val modelFile = File(activeConfig.modelFilePath)
        if (!modelFile.isFile) return LocalModelState.NotInstalled
        val descriptor = descriptorFor(activeConfig, modelFile)
        return when (val state = manager.inspectState(activeConfig.modelId, modelFile.length())) {
            is OfflineLlmRuntimeState.Loaded -> LocalModelState.Loaded(descriptor)
            is OfflineLlmRuntimeState.Unloaded -> LocalModelState.ReadyUnloaded(modelFile.name, modelFile.length())
            is OfflineLlmRuntimeState.Loading -> LocalModelState.Loading(activeConfig.modelId)
            is OfflineLlmRuntimeState.NativeUnavailable -> LocalModelState.Unavailable(state.reason)
            is OfflineLlmRuntimeState.LoadFailed -> LocalModelState.Unavailable(state.reason)
            is OfflineLlmRuntimeState.InsufficientRam -> LocalModelState.Unavailable(state.label)
            OfflineLlmRuntimeState.NotInstalled -> LocalModelState.NotInstalled
        }
    }

    override fun loadModel(modelFile: File, descriptor: LocalModelDescriptor): Boolean {
        if (!modelFile.isFile) return false
        val config = OfflineLlmConfig(
            modelId = descriptor.modelId,
            modelFilePath = modelFile.absolutePath,
            contextTokens = descriptor.contextTokens
                .takeIf { it in MIN_OFFLINE_CONTEXT_TOKENS..PromptTemplateFormatter.MAX_CONTEXT_TOKENS }
                ?: PromptTemplateFormatter.MAX_CONTEXT_TOKENS,
            minRamMb = descriptor.minRamMb.coerceAtLeast(0),
        )
        val result = manager.ensureLoaded(config)
        val state = result.getOrNull()
        if (state is OfflineLlmRuntimeState.Loaded) {
            loadedConfig = config
            loadedDescriptor = descriptor
            return true
        }
        return false
    }

    override fun unloadModel() {
        manager.unload("embedded_engine")
        loadedConfig = null
        loadedDescriptor = null
    }

    override fun generateJson(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
    ): LocalModelOutput {
        val config = loadedConfig ?: activeConfigProvider()
            ?: throw UnsupportedOperationException("离线本地模型未加载")
        val prompt = PromptTemplateFormatter.formatMessages(
            template = config.promptTemplate,
            systemPrompt = systemPrompt,
            history = emptyList(),
            userPrompt = userPrompt,
        )
        val result = manager.generateStreaming(
            config = config,
            prompt = prompt,
            maxTokens = maxTokens,
            deadlineNanos = deadlineNanos,
            isCancelled = isCancelled,
            onToken = {},
        ).getOrElse { throw UnsupportedOperationException(it.message ?: "离线本地模型推理失败", it) }
        if (result.cancelled) throw UnsupportedOperationException("离线本地模型推理已取消")
        loadedConfig = config
        return LocalModelOutput(
            rawText = result.text,
            promptTokens = result.promptTokens,
            completionTokens = result.completionTokens,
            elapsedMs = result.elapsedMs,
        )
    }

    private fun descriptorFor(config: OfflineLlmConfig, modelFile: File): LocalModelDescriptor =
        loadedDescriptor?.takeIf { it.modelId == config.modelId }
            ?: LocalModelDescriptor(
                modelId = config.modelId,
                fileName = modelFile.name,
                quantization = "Q4_K_M",
                contextTokens = config.contextTokens,
                sha256 = null,
                minRamMb = maxOf(config.minRamMb, OfflineLlmLifecycleManager.MIN_USABLE_RAM_MB),
            )

    private fun findLargestGguf(dir: File): File? = runCatching {
        dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".gguf", ignoreCase = true) }
            .maxByOrNull { it.length() }
    }.getOrNull()
}