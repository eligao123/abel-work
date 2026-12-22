package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.TokenUsage
import java.io.File

/** Metadata descriptor for an on-device quantized model (e.g. GGUF 1.7B Q4_K_M). */
data class LocalModelDescriptor(
    val modelId: String,
    val fileName: String,
    val quantization: String = "Q4_K_M",
    val contextTokens: Int = 4096,
    val sha256: String? = null,
    val minRamMb: Int = 2048,
)

sealed interface LocalModelState {
    val label: String

    data object NotInstalled : LocalModelState {
        override val label: String = "未安装"
    }

    data class ReadyUnloaded(val modelFileName: String, val bytes: Long) : LocalModelState {
        override val label: String = "已就绪未加载 ($modelFileName)"
    }

    data class Loading(val modelId: String) : LocalModelState {
        override val label: String = "加载中 ($modelId)"
    }

    data class Loaded(val descriptor: LocalModelDescriptor) : LocalModelState {
        override val label: String = "已加载 (${descriptor.modelId})"
    }

    data class Unavailable(val reason: String) : LocalModelState {
        override val label: String = "不可用 ($reason)"
    }
}

data class LocalModelOutput(
    val rawText: String,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val elapsedMs: Long = 0L,
)

/**
 * Reserved on-device embedded model engine contract (for future llama.cpp / ONNX / MediaPipe drop-in).
 * Implementing this single interface plugs a local model directly into Mars L2 without touching
 * routing, safety guards, CAS pathway distillation, or UI layers.
 */
interface LocalEmbeddedModelEngine {
    fun inspectState(): LocalModelState
    fun loadModel(modelFile: File, descriptor: LocalModelDescriptor): Boolean
    fun unloadModel()
    fun generateJson(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
    ): LocalModelOutput
}

/**
 * Default placeholder engine scanning `filesDir/local_models/` so storage inspection & status queries
 * detect installed GGUF files cleanly before a native runtime library is bundled.
 */
class NoOpLocalEmbeddedModelEngine(
    private val modelsDir: File,
) : LocalEmbeddedModelEngine {
    override fun inspectState(): LocalModelState {
        val modelFile = modelsDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".gguf", ignoreCase = true) || f.name.endsWith(".onnx", ignoreCase = true))
        }?.maxByOrNull { it.length() }
        return if (modelFile != null) {
            LocalModelState.ReadyUnloaded(modelFile.name, modelFile.length())
        } else {
            LocalModelState.NotInstalled
        }
    }

    override fun loadModel(modelFile: File, descriptor: LocalModelDescriptor): Boolean = false

    override fun unloadModel() = Unit

    override fun generateJson(
        systemPrompt: String,
        userPrompt: String,
        maxTokens: Int,
        deadlineNanos: Long,
        isCancelled: () -> Boolean,
    ): LocalModelOutput = throw UnsupportedOperationException("local embedded model runtime not bundled yet")
}

/**
 * Adapts any [LocalEmbeddedModelEngine] into the L2 [OrchestratorBackend] contract.
 * Reports 0 cloud tokens (`TokenUsage(0, 0)`) and always fails closed to `ESCALATE_SLOW_BRAIN`
 * if unloaded, cancelled, timed out, or malformed.
 */
class LocalModelOrchestratorBackend(
    private val engine: LocalEmbeddedModelEngine,
    private val emergencyKilled: () -> Boolean = { false },
    private val maxOutputTokens: Int = 256,
) : OrchestratorBackend {
    override val backendTag: String = BACKEND_TAG

    override fun decide(input: OrchestratorCompactInput, deadlineNanos: Long): OrchestratorDecisionOutput {
        val zeroUsage = TokenUsage(0L, 0L)
        val zeroSnapshot = TokenUsageSnapshot.fromExact(zeroUsage)
        fun escalate(reason: String) = OrchestratorDecisionOutput(
            decision = OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN,
            escalationReason = reason,
            usage = zeroUsage,
            displayUsage = zeroSnapshot,
            backendTag = backendTag,
        )

        if (emergencyKilled() || Thread.currentThread().isInterrupted) return escalate("LOCAL_CANCELLED")
        if (engine.inspectState() !is LocalModelState.Loaded) return escalate("LOCAL_MODEL_NOT_LOADED")

        val output = try {
            engine.generateJson(
                systemPrompt = OrchestratorPromptCodec.STATIC_CACHE_PREFIX,
                userPrompt = OrchestratorPromptCodec.buildDynamicUserPrompt(input),
                maxTokens = maxOutputTokens,
                deadlineNanos = deadlineNanos,
                isCancelled = { emergencyKilled() || Thread.currentThread().isInterrupted },
            )
        } catch (_: Exception) {
            return escalate("LOCAL_INFERENCE_FAILED")
        }
        return OrchestratorPromptCodec.parseDecisionJson(
            rawContent = output.rawText,
            usage = zeroUsage,
            displayUsage = zeroSnapshot,
            backendTag = backendTag,
            allowedPathwayIds = input.candidatePathways.mapTo(hashSetOf()) { it.pathwayId },
            allowedTools = input.availableTools.toSet(),
        )
    }

    companion object {
        const val BACKEND_TAG = "LOCAL_EMBEDDED_MODEL"
    }
}

/**
 * Priority resolver selecting the active L2 OrchestratorBackend:
 * 1) Embedded local model (when enabled & [LocalModelState.Loaded])
 * 2) Cloud Flash / main-model-low-effort backend (when enabled & API key available)
 * 3) null (100% lossless fallback to single slow-brain baseline)
 */
object OrchestratorBackendResolver {
    fun resolve(
        fastOrchestratorEnabled: Boolean,
        preferLocalModel: Boolean,
        localEngine: LocalEmbeddedModelEngine?,
        cloudFlashFactory: () -> CloudFlashBackend?,
        emergencyKilled: () -> Boolean = { false },
    ): OrchestratorBackend? {
        if (!fastOrchestratorEnabled) return null
        if (preferLocalModel && localEngine != null && localEngine.inspectState() is LocalModelState.Loaded) {
            return LocalModelOrchestratorBackend(localEngine, emergencyKilled)
        }
        return cloudFlashFactory()
    }
}
