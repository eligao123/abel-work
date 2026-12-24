package org.mobileagent.v2.app.offline.llm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.funnel.LocalModelDescriptor
import org.mobileagent.v2.app.funnel.LocalModelState
import org.mobileagent.v2.app.model.InstalledLocalModel
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelPackageItem
import java.io.File
import java.nio.file.Files

class OfflineLlmLifecycleManagerTest {
    private class FakeEngine(
        var available: Boolean = true,
        var loadResult: Boolean = true,
        var generateText: String = "本地回答",
        var generateFailure: Throwable? = null,
    ) : OfflineLlmEngine {
        override val isNativeAvailable: Boolean get() = available
        var loadCalls = 0
        var unloadCalls = 0
        var lastConfig: OfflineLlmConfig? = null
        var lastPrompt: String? = null
        var lastMaxTokens: Int = 0
        var lastTemperature: Float = 0f
        var lastDeadlineNanos: Long = 0L

        override fun load(config: OfflineLlmConfig): Boolean {
            loadCalls++
            lastConfig = config
            return loadResult
        }

        override fun unload() {
            unloadCalls++
        }

        override fun generateStreaming(
            prompt: String,
            maxTokens: Int,
            temperature: Float,
            deadlineNanos: Long,
            isCancelled: () -> Boolean,
            onToken: (String) -> Unit,
        ): OfflineLlmResult {
            lastPrompt = prompt
            lastMaxTokens = maxTokens
            lastTemperature = temperature
            lastDeadlineNanos = deadlineNanos
            generateFailure?.let { throw it }
            if (isCancelled()) return OfflineLlmResult(text = "", cancelled = true)
            if (generateText.length > 2) {
                onToken(generateText.take(2))
                onToken(generateText.drop(2))
            } else if (generateText.isNotEmpty()) {
                onToken(generateText)
            }
            return OfflineLlmResult(
                text = generateText,
                promptTokens = 10,
                completionTokens = 5,
                elapsedMs = 12L,
            )
        }
    }

    private fun config(
        modelId: String = "qwen3-4b-test",
        path: String = "/tmp/does-not-need-to-exist.gguf",
        minRamMb: Int = 3072,
        minDeviceTotalRamMb: Int = 0,
    ) = OfflineLlmConfig(
        modelId = modelId,
        modelFilePath = path,
        promptTemplate = "chatml",
        contextTokens = 4096,
        maxOutputTokens = 256,
        temperature = 0.2f,
        minRamMb = minRamMb,
        minDeviceTotalRamMb = minDeviceTotalRamMb,
    )

    @Test
    fun `prompt template formatter supports chatml gemma3 and bounded context`() {
        val chatml = PromptTemplateFormatter.formatMessages(
            template = "chatml",
            systemPrompt = "系统",
            history = listOf("user" to "你好", "assistant" to "您好"),
            userPrompt = "再见",
        )
        assertEquals(
            "<|im_start|>system\n系统\n<|im_end|>\n" +
                "<|im_start|>user\n你好\n<|im_end|>\n" +
                "<|im_start|>assistant\n您好\n<|im_end|>\n" +
                "<|im_start|>user\n再见\n<|im_end|>\n<|im_start|>assistant\n",
            chatml,
        )

        val gemma3 = PromptTemplateFormatter.formatMessages(
            template = "gemma3",
            systemPrompt = "系统",
            history = listOf("user" to "你好", "assistant" to "您好"),
            userPrompt = "再见",
        )
        assertEquals(
            "<start_of_turn>user\n系统\n\n你好<end_of_turn>\n" +
                "<start_of_turn>model\n您好<end_of_turn>\n" +
                "<start_of_turn>user\n再见<end_of_turn>\n<start_of_turn>model\n",
            gemma3,
        )

        val hugeHistory = List(20) { "user" to "历".repeat(2000) }
        val huge = PromptTemplateFormatter.formatMessages(
            template = "chatml",
            systemPrompt = "系".repeat(2000),
            history = hugeHistory,
            userPrompt = "问".repeat(2000),
        )
        assertTrue(huge.length <= PromptTemplateFormatter.MAX_PROMPT_CHARS)
        assertTrue(PromptTemplateFormatter.MAX_PROMPT_CHARS < PromptTemplateFormatter.MAX_CONTEXT_TOKENS)
        assertEquals(huge, PromptTemplateFormatter.formatMessages("chatml", "系".repeat(2000), hugeHistory, "问".repeat(2000)))
        assertTrue(huge.endsWith("<|im_start|>assistant\n"))
    }

    @Test
    fun `native unavailable fails closed without invoking engine load`() {
        val engine = FakeEngine(available = false)
        val manager = OfflineLlmLifecycleManager(engine, availableMemoryMbProvider = { 16_384 })
        val result = manager.ensureLoaded(config())
        val state = result.getOrNull()
        assertTrue(state is OfflineLlmRuntimeState.NativeUnavailable)
        assertEquals("原生推理库未打包", state?.label)
        assertEquals(0, engine.loadCalls)
        assertTrue(manager.currentState() is OfflineLlmRuntimeState.NativeUnavailable)

        val generation = manager.generateStreaming(
            config = config(),
            prompt = "test",
            maxTokens = 32,
            deadlineNanos = System.nanoTime() + 1_000_000_000L,
            isCancelled = { false },
            onToken = {},
        )
        assertTrue(generation.isFailure)
        assertEquals(0, engine.loadCalls)
    }

    @Test
    fun `native load failure surfaces LoadFailed instead of NativeUnavailable`() {
        val engine = FakeEngine(available = true, loadResult = false)
        val manager = OfflineLlmLifecycleManager(
            engine = engine,
            availableMemoryMbProvider = { 8_192 },
            totalMemoryMbProvider = { 11_300 },
        )
        val result = manager.ensureLoaded(config(modelId = "bad-gguf", minRamMb = 2560))
        assertTrue(result.isFailure)
        val state = manager.currentState()
        assertTrue(state is OfflineLlmRuntimeState.LoadFailed, "expected LoadFailed, got $state")
        assertEquals("模型加载失败", state.label)
        assertTrue(manager.inspectState("bad-gguf", 16L) is OfflineLlmRuntimeState.LoadFailed)
        manager.unload("reset")
        assertTrue(manager.inspectState("bad-gguf", 16L) is OfflineLlmRuntimeState.Unloaded)
    }

    @Test
    fun `native jni bridge fails closed when shared library is absent`() {
        val bridge = NativeLlamaJniBridge()
        assertFalse(bridge.isNativeAvailable)
        assertFalse(bridge.load(config()))
        bridge.unload()
        val result = bridge.generateStreaming("p", 8, 0.2f, 0L, { false }, {})
        assertTrue(result.text.isEmpty())
        assertFalse(result.cancelled)
    }

    @Test
    fun `ram guard rejects low memory and single resident lifecycle swaps models`() {
        var availableMb = 2_200
        var nowMs = 1_000L
        val engine = FakeEngine()
        val manager = OfflineLlmLifecycleManager(
            engine = engine,
            availableMemoryMbProvider = { availableMb },
            clockMsProvider = { nowMs },
        )
        val insufficient = manager.ensureLoaded(config(minRamMb = 3072)).getOrNull()
        assertTrue(insufficient is OfflineLlmRuntimeState.InsufficientRam)
        assertEquals(2_200, (insufficient as OfflineLlmRuntimeState.InsufficientRam).availableMb)
        assertEquals(3_072, insufficient.requiredMb)
        assertEquals(0, engine.loadCalls)

        availableMb = 8_192
        val firstConfig = config(modelId = "model-a")
        val loadedA = manager.ensureLoaded(firstConfig).getOrNull()
        assertTrue(loadedA is OfflineLlmRuntimeState.Loaded)
        assertEquals("model-a", (loadedA as OfflineLlmRuntimeState.Loaded).modelId)
        assertEquals(3_072, loadedA.estimatedRamMb)
        assertEquals(1, engine.loadCalls)

        val deltas = mutableListOf<String>()
        val generation = manager.generateStreaming(
            config = firstConfig,
            prompt = "提示",
            maxTokens = 64,
            deadlineNanos = 123_456L,
            isCancelled = { false },
            onToken = { deltas += it },
        ).getOrThrow()
        assertEquals("本地回答", generation.text)
        assertEquals(10, generation.promptTokens)
        assertEquals(5, generation.completionTokens)
        assertEquals(12L, generation.elapsedMs)
        assertEquals(listOf("本地", "回答"), deltas)
        assertEquals("提示", engine.lastPrompt)
        assertEquals(64, engine.lastMaxTokens)
        assertEquals(0.2f, engine.lastTemperature)
        assertEquals(123_456L, engine.lastDeadlineNanos)

        val secondConfig = config(modelId = "model-b")
        val loadedB = manager.ensureLoaded(secondConfig).getOrNull()
        assertTrue(loadedB is OfflineLlmRuntimeState.Loaded)
        assertEquals("model-b", (loadedB as OfflineLlmRuntimeState.Loaded).modelId)
        assertEquals(2, engine.loadCalls)
        assertEquals(1, engine.unloadCalls)

        manager.ensureLoaded(secondConfig)
        assertEquals(2, engine.loadCalls)
    }

    @Test
    fun `12gb s24 passes total and free ram guard for minRamGb 6 package`() {
        val root = Files.createTempDirectory("offline-llm-s24").toFile()
        try {
            val modelDir = File(root, "models/llm/qwen3-4b").apply { mkdirs() }
            File(modelDir, "qwen3-4b.gguf").writeBytes(ByteArray(4096) { 3 })
            val item = LocalModelPackageItem(
                modelId = "qwen3-4b",
                category = LocalModelCategory.OFFLINE_LLM,
                displayName = "Qwen3 4B",
                quantization = "Q4_K_M",
                sizeBytes = 2_500_000_000L,
                sha256 = "a".repeat(64),
                downloadUrls = emptyList(),
                entryFiles = listOf("qwen3-4b.gguf"),
                contextLength = 4096,
                minRamGb = 6,
                promptTemplate = "chatml",
            )
            val installed = InstalledLocalModel(
                item = item,
                directory = modelDir,
                totalBytes = 4096L,
                primaryEntrySha256 = item.sha256,
            )
            val s24Config = requireNotNull(installed.toOfflineLlmConfig())
            assertEquals(5400, s24Config.minDeviceTotalRamMb)
            assertEquals(OfflineLlmLifecycleManager.MIN_USABLE_RAM_MB, s24Config.minRamMb)
            assertEquals(2560, s24Config.minRamMb)

            val engine = FakeEngine()
            val manager = OfflineLlmLifecycleManager(
                engine = engine,
                availableMemoryMbProvider = { 4258 },
                totalMemoryMbProvider = { 11300 },
            )
            val state = manager.ensureLoaded(s24Config).getOrNull()
            assertTrue(state is OfflineLlmRuntimeState.Loaded, "$state")
            assertEquals(1, engine.loadCalls)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `4gb device fails closed on total ram guard for minRamGb 6 package`() {
        val engine = FakeEngine()
        val manager = OfflineLlmLifecycleManager(
            engine = engine,
            availableMemoryMbProvider = { 3000 },
            totalMemoryMbProvider = { 3700 },
        )
        val state = manager.ensureLoaded(
            config(minRamMb = 2560, minDeviceTotalRamMb = 5400),
        ).getOrNull()
        assertTrue(state is OfflineLlmRuntimeState.InsufficientRam, "$state")
        state as OfflineLlmRuntimeState.InsufficientRam
        assertEquals(3700, state.availableMb)
        assertEquals(5400, state.requiredMb)
        assertEquals(0, engine.loadCalls)
        assertTrue(manager.currentState() is OfflineLlmRuntimeState.InsufficientRam)
    }

    @Test
    fun `12gb device under memory pressure fails closed on free ram floor`() {
        val engine = FakeEngine()
        val manager = OfflineLlmLifecycleManager(
            engine = engine,
            availableMemoryMbProvider = { 1800 },
            totalMemoryMbProvider = { 11300 },
        )
        val state = manager.ensureLoaded(
            config(minRamMb = 2560, minDeviceTotalRamMb = 5400),
        ).getOrNull()
        assertTrue(state is OfflineLlmRuntimeState.InsufficientRam, "$state")
        state as OfflineLlmRuntimeState.InsufficientRam
        assertEquals(1800, state.availableMb)
        assertEquals(2560, state.requiredMb)
        assertEquals(0, engine.loadCalls)
    }

    @Test
    fun `idle timeout and trim memory unload loaded model`() {
        var nowMs = 1_000L
        val engine = FakeEngine()
        val manager = OfflineLlmLifecycleManager(
            engine = engine,
            availableMemoryMbProvider = { 8_192 },
            clockMsProvider = { nowMs },
            idleTimeoutMs = 300_000L,
        )
        assertTrue(manager.ensureLoaded(config()).getOrNull() is OfflineLlmRuntimeState.Loaded)
        nowMs += 299_999L
        assertFalse(manager.unloadIfIdle())
        nowMs += 1L
        assertTrue(manager.unloadIfIdle())
        assertEquals(1, engine.unloadCalls)
        assertTrue(manager.currentState() is OfflineLlmRuntimeState.Unloaded)

        assertTrue(manager.ensureLoaded(config()).getOrNull() is OfflineLlmRuntimeState.Loaded)
        assertFalse(manager.onTrimMemory(19))
        assertTrue(manager.currentState() is OfflineLlmRuntimeState.Loaded)
        assertTrue(manager.onTrimMemory(20))
        assertEquals(2, engine.unloadCalls)
        assertTrue(manager.currentState() is OfflineLlmRuntimeState.Unloaded)
    }

    @Test
    fun `embedded adapter reports states and produces local output without cloud`() {
        val root = Files.createTempDirectory("offline-llm-adapter").toFile()
        try {
            val modelDir = File(root, "models/llm/qwen3-4b").apply { mkdirs() }
            val modelFile = File(modelDir, "qwen3-4b.gguf").apply { writeBytes(ByteArray(4096) { 7 }) }
            val llmDir = File(root, "models/llm")
            val engine = FakeEngine()
            val manager = OfflineLlmLifecycleManager(engine, availableMemoryMbProvider = { 8_192 })
            val config = config(modelId = "qwen3-4b", path = modelFile.absolutePath, minRamMb = 3072)
            val adapter = OfflineLlmEmbeddedModelAdapter(manager, llmDir) { config }

            assertTrue(adapter.inspectState() is LocalModelState.ReadyUnloaded)
            val descriptor = LocalModelDescriptor(
                modelId = "qwen3-4b",
                fileName = modelFile.name,
                quantization = "Q4_K_M",
                contextTokens = 4096,
                sha256 = null,
                minRamMb = 3072,
            )
            assertTrue(adapter.loadModel(modelFile, descriptor))
            val loaded = adapter.inspectState()
            assertTrue(loaded is LocalModelState.Loaded)
            assertEquals("qwen3-4b", (loaded as LocalModelState.Loaded).descriptor.modelId)

            val output = adapter.generateJson(
                systemPrompt = "系统",
                userPrompt = "你好",
                maxTokens = 64,
                deadlineNanos = System.nanoTime() + 1_000_000_000L,
                isCancelled = { false },
            )
            assertEquals("本地回答", output.rawText)
            assertEquals(10, output.promptTokens)
            assertEquals(5, output.completionTokens)
            assertEquals(12L, output.elapsedMs)
            assertNotNull(engine.lastPrompt)
            assertTrue(engine.lastPrompt!!.contains("你好"))

            adapter.unloadModel()
            assertTrue(adapter.inspectState() is LocalModelState.ReadyUnloaded)

            val emptyAdapter = OfflineLlmEmbeddedModelAdapter(manager, File(root, "empty")) { null }
            assertTrue(emptyAdapter.inspectState() is LocalModelState.NotInstalled)

            engine.available = false
            val unavailableAdapter = OfflineLlmEmbeddedModelAdapter(manager, llmDir) { config }
            val unavailable = unavailableAdapter.inspectState()
            assertTrue(unavailable is LocalModelState.Unavailable)
            assertFalse(unavailableAdapter.loadModel(modelFile, descriptor))
        } finally {
            root.deleteRecursively()
        }
    }
}