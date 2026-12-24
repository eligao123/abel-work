package org.mobileagent.v2.app.offline.llm

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.ui.input.LocalChatFallbackMode
import org.mobileagent.v2.app.voice.CascadeTextConversation
import org.mobileagent.v2.app.voice.VoiceMemoryTurn
import org.mobileagent.v2.spi.Clock
import javax.crypto.KeyGenerator

class LocalChatFallbackPolicyTest {
    private class FakeFallback(
        var available: Boolean = true,
        var modelId: String? = "qwen3-4b-offline",
        var result: Result<String> = Result.success("本地回答"),
    ) : LocalChatLlmFallback {
        var generateCalls = 0
        var lastSystemPrompt: String? = null
        var lastHistory: List<VoiceMemoryTurn> = emptyList()
        var lastUtterance: String? = null
        var lastOnTextDelta: ((String) -> Unit)? = null
        var lastIsCancelled: (() -> Boolean)? = null

        override fun isAvailable(): Boolean = available
        override fun activeModelId(): String? = modelId

        override fun generate(
            systemPrompt: String,
            history: List<VoiceMemoryTurn>,
            utterance: String,
            isCancelled: () -> Boolean,
            onTextDelta: ((String) -> Unit)?,
        ): Result<String> {
            generateCalls++
            lastSystemPrompt = systemPrompt
            lastHistory = history
            lastUtterance = utterance
            lastIsCancelled = isCancelled
            lastOnTextDelta = onTextDelta
            onTextDelta?.invoke("本地")
            return result
        }
    }

    private fun assertLocalFallback(decision: FallbackDecision) {
        assertEquals(ChatExecutionRoute.LOCAL_FALLBACK, decision.route)
        assertTrue(decision.disableWebSearch)
        assertTrue(decision.disableRemoteTools)
        assertTrue(decision.disableSwarm)
        assertTrue(decision.reasonZh?.isNotBlank() == true)
    }

    @Test
    fun `pre cloud policy routes cloud when key exists and local fallback on missing key`() {
        val cloud = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasCloudKey = true,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = true,
        )
        assertEquals(ChatExecutionRoute.CLOUD, cloud.route)
        assertFalse(cloud.disableWebSearch)
        assertFalse(cloud.disableRemoteTools)
        assertFalse(cloud.disableSwarm)

        val fallback = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasCloudKey = false,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertLocalFallback(fallback)
        assertEquals(LocalChatFallbackPolicy.REASON_NO_KEY_LOCAL, fallback.reasonZh)

        val noKeyNoLocal = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasCloudKey = false,
            hasLocalModelInstalled = false,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_NO_KEY_NO_LOCAL, noKeyNoLocal.route)
        assertEquals(LocalChatFallbackPolicy.MESSAGE_BLOCKED_NO_KEY_NO_LOCAL, noKeyNoLocal.reasonZh)

        val imageFallback = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasCloudKey = false,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = true,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE, imageFallback.route)
        assertEquals(LocalChatFallbackPolicy.MESSAGE_BLOCKED_IMAGE_OFFLINE, imageFallback.reasonZh)
    }

    @Test
    fun `privacy local only mode never routes cloud and fails closed without local model`() {
        val noLocal = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.LOCAL_ONLY_PRIVACY,
            hasCloudKey = true,
            hasLocalModelInstalled = false,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_PRIVACY_NO_LOCAL, noLocal.route)
        assertNotEquals(ChatExecutionRoute.CLOUD, noLocal.route)
        assertEquals(LocalChatFallbackPolicy.MESSAGE_BLOCKED_PRIVACY_NO_LOCAL, noLocal.reasonZh)

        val local = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.LOCAL_ONLY_PRIVACY,
            hasCloudKey = true,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertLocalFallback(local)
        assertEquals(LocalChatFallbackPolicy.REASON_PRIVACY_LOCAL, local.reasonZh)

        val includeLocalOverride = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasCloudKey = true,
            hasLocalModelInstalled = true,
            includeLocalOnly = true,
            hasImageAttachment = false,
        )
        assertLocalFallback(includeLocalOverride)

        val image = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.LOCAL_ONLY_PRIVACY,
            hasCloudKey = true,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = true,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE, image.route)
    }

    @Test
    fun `cloud only mode never falls back locally including on failure`() {
        val cloud = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_ONLY,
            hasCloudKey = true,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertEquals(ChatExecutionRoute.CLOUD, cloud.route)

        val blocked = LocalChatFallbackPolicy.decidePreCloud(
            mode = LocalChatFallbackMode.CLOUD_ONLY,
            hasCloudKey = false,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_NO_KEY_NO_LOCAL, blocked.route)

        val afterFailure = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.CLOUD_ONLY,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = false,
        )
        assertEquals(ChatExecutionRoute.CLOUD, afterFailure.route)
        assertFalse(afterFailure.disableWebSearch)
    }

    @Test
    fun `cloud failure policy falls back only to installed local model and handles image cancellation and privacy`() {
        val fallback = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = false,
        )
        assertLocalFallback(fallback)
        assertEquals(LocalChatFallbackPolicy.REASON_CLOUD_FALLBACK, fallback.reasonZh)

        val image = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = true,
            isCancelled = false,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_IMAGE_OFFLINE, image.route)

        val noLocal = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasLocalModelInstalled = false,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = false,
        )
        assertEquals(ChatExecutionRoute.CLOUD, noLocal.route)

        val cancelled = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = true,
        )
        assertEquals(ChatExecutionRoute.CLOUD, cancelled.route)
        assertFalse(cancelled.disableWebSearch)

        val privacyNoLocal = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.LOCAL_ONLY_PRIVACY,
            hasLocalModelInstalled = false,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = false,
        )
        assertEquals(ChatExecutionRoute.BLOCKED_PRIVACY_NO_LOCAL, privacyNoLocal.route)

        val privacyLocal = LocalChatFallbackPolicy.decideOnCloudFailure(
            mode = LocalChatFallbackMode.LOCAL_ONLY_PRIVACY,
            hasLocalModelInstalled = true,
            includeLocalOnly = false,
            hasImageAttachment = false,
            isCancelled = false,
        )
        assertLocalFallback(privacyLocal)
    }

    @Test
    fun `badge formatting produces one concise zero cloud token header`() {
        assertEquals(
            "离线本地模型 · qwen3-4b-offline · 0 Cloud Token",
            LocalChatFallbackPolicy.formatOfflineBadge("qwen3-4b-offline"),
        )
        val formatted = LocalChatFallbackPolicy.formatReplyWithBadge(
            body = "  这是本地回答。 ",
            modelId = "qwen3-4b-offline",
            fallbackReason = "云端不可达，已切至本地",
        )
        assertEquals(
            "离线本地模型 · qwen3-4b-offline · 0 Cloud Token · 云端不可达，已切至本地\n这是本地回答。",
            formatted,
        )
        assertEquals(2, formatted.lines().size)
        val noReason = LocalChatFallbackPolicy.formatReplyWithBadge("回答", "qwen3-4b-offline")
        assertEquals("离线本地模型 · qwen3-4b-offline · 0 Cloud Token\n回答", noReason)
    }

    @Test
    fun `offline local chat fallback formats history and streams deltas`() {
        var capturedPrompt: String? = null
        val engine = object : OfflineLlmEngine {
            override val isNativeAvailable: Boolean = true
            override fun load(config: OfflineLlmConfig): Boolean = true
            override fun unload() = Unit
            override fun generateStreaming(
                prompt: String,
                maxTokens: Int,
                temperature: Float,
                deadlineNanos: Long,
                isCancelled: () -> Boolean,
                onToken: (String) -> Unit,
            ): OfflineLlmResult {
                capturedPrompt = prompt
                onToken("本")
                onToken("地回答")
                return OfflineLlmResult("本地回答", promptTokens = 8, completionTokens = 4, elapsedMs = 5L)
            }
        }
        val manager = OfflineLlmLifecycleManager(engine, availableMemoryMbProvider = { 8_192 })
        val config = OfflineLlmConfig(
            modelId = "qwen3-4b-offline",
            modelFilePath = "/tmp/test.gguf",
            promptTemplate = "chatml",
            minRamMb = 3072,
        )
        val fallback = OfflineLocalChatFallback(manager, configProvider = { config })
        assertTrue(fallback.isAvailable())
        assertEquals("qwen3-4b-offline", fallback.activeModelId())
        val deltas = mutableListOf<String>()
        val result = fallback.generate(
            systemPrompt = "系统",
            history = listOf(
                VoiceMemoryTurn(VoiceMemoryTurn.ROLE_USER, "你好"),
                VoiceMemoryTurn(VoiceMemoryTurn.ROLE_ASSISTANT, "您好"),
            ),
            utterance = "再见",
            isCancelled = { false },
            onTextDelta = { deltas += it },
        )
        assertEquals("本地回答", result.getOrThrow())
        assertEquals(listOf("本", "地回答"), deltas)
        assertTrue(capturedPrompt!!.contains("<|im_start|>system\n系统\n<|im_end|>"))
        assertTrue(capturedPrompt!!.contains("<|im_start|>user\n你好\n<|im_end|>"))
        assertTrue(capturedPrompt!!.contains("<|im_start|>assistant\n您好\n<|im_end|>"))
        assertTrue(capturedPrompt!!.contains("<|im_start|>user\n再见\n<|im_end|>\n<|im_start|>assistant\n"))

        val unavailable = OfflineLocalChatFallback(manager, configProvider = { null })
        assertFalse(unavailable.isAvailable())
        assertTrue(unavailable.generate("s", emptyList(), "u", { false }, null).isFailure)
        assertTrue(unavailable.generate("s", emptyList(), "u", { true }, null).isFailure)
    }

    @Test
    fun `cascade text conversation uses local fallback without cloud key and privacy blocks without local`() {
        val storage = object : EncryptedConfigStore.Storage {
            private var bytes: ByteArray? = null
            override fun read(): ByteArray? = bytes?.copyOf()
            override fun write(bytes: ByteArray) {
                this.bytes = bytes.copyOf()
            }
            override fun delete() {
                bytes = null
            }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val config = EncryptedConfigStore(storage) { key }
        val clock = object : Clock {
            override fun monotonicNanos(): Long = 1_000_000L
        }
        val fallback = FakeFallback()
        val conversation = CascadeTextConversation(
            clock,
            config,
            EmergencyStopBus { clock.monotonicNanos() },
            userLocationProvider = UserLocationProvider { null },
            onHandoff = {},
            localLlmFallback = fallback,
            fallbackModeProvider = { LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK },
        )
        val reply = conversation.reply(taskId = "t1", utterance = "你好", isCurrentTurn = { true })
        assertFalse(reply.failed)
        assertEquals(1, fallback.generateCalls)
        assertEquals("你好", fallback.lastUtterance)
        assertTrue(reply.text.startsWith("离线本地模型 · qwen3-4b-offline · 0 Cloud Token"))
        assertTrue(reply.text.contains("本地回答"))
        assertEquals(0L, reply.usage?.totalTokens)

        val privacyConversation = CascadeTextConversation(
            clock,
            config,
            EmergencyStopBus { clock.monotonicNanos() },
            userLocationProvider = UserLocationProvider { null },
            onHandoff = {},
            localLlmFallback = null,
            fallbackModeProvider = { LocalChatFallbackMode.LOCAL_ONLY_PRIVACY },
        )
        val blocked = privacyConversation.reply(taskId = "t2", utterance = "你好", isCurrentTurn = { true })
        assertTrue(blocked.failed)
        assertTrue(blocked.text.contains("纯离线本地模式"))
        assertEquals(1, fallback.generateCalls)
    }
}