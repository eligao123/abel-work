package org.mobileagent.v2.app.offline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.offline.llm.OfflineLlmConfig
import org.mobileagent.v2.app.offline.llm.OfflineLlmEngine
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.offline.llm.OfflineLlmResult
import org.mobileagent.v2.marsnative.KbHitDto

class EmergencyEncyclopediaOrchestratorTest {
    private class FakeKb(
        private val hits: List<KbHitDto>,
        private val throwOnSearch: Boolean = false,
    ) : OfflineKbFacade {
        override val engineName: String = "FakeKb"
        override val loadedDbCount: Int = 1
        var lastQuery: String? = null
        var lastLimit: Int = 0

        override fun search(query: String, limit: Int): List<KbHitDto> {
            lastQuery = query
            lastLimit = limit
            if (throwOnSearch) throw IllegalStateException("kb failure")
            return hits.take(limit)
        }

        override fun close() = Unit
    }

    private class FakeEngine(
        var available: Boolean = true,
        var responseText: String = "根据本地百科，应先直接压迫止血并拨打急救电话 [1]。",
        var failure: Throwable? = null,
    ) : OfflineLlmEngine {
        override val isNativeAvailable: Boolean get() = available
        var lastPrompt: String? = null
        var lastMaxTokens: Int = 0
        var loadCalls = 0

        override fun load(config: OfflineLlmConfig): Boolean {
            loadCalls++
            return true
        }

        override fun unload() = Unit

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
            failure?.let { throw it }
            if (isCancelled()) return OfflineLlmResult(text = "", cancelled = true)
            val first = responseText.take(4)
            val rest = responseText.drop(4)
            if (first.isNotEmpty()) onToken(first)
            if (rest.isNotEmpty()) onToken(rest)
            return OfflineLlmResult(
                text = responseText,
                promptTokens = 20,
                completionTokens = 12,
                elapsedMs = 34L,
            )
        }
    }

    private fun hit(id: Long = 1L) = KbHitDto(
        id = id,
        source = "急救手册",
        title = "止血",
        section = "外伤出血",
        snippet = "直接压迫伤口并使用干净敷料，必要时拨打急救电话。",
        score = 1.5,
    )

    private fun config() = OfflineLlmConfig(
        modelId = "qwen3-4b-offline",
        modelFilePath = "/tmp/test.gguf",
        promptTemplate = "chatml",
        contextTokens = 4096,
        minRamMb = 3072,
    )

    private fun manager(
        engine: FakeEngine,
        availableMb: Int = 8_192,
        clock: () -> Long = { 1_000L },
    ) = OfflineLlmLifecycleManager(
        engine = engine,
        availableMemoryMbProvider = { availableMb },
        clockMsProvider = clock,
    )

    @Test
    fun `kb hits with offline llm produce grounded answer and citations`() {
        val kb = FakeKb(listOf(hit()))
        val engine = FakeEngine()
        val deltas = mutableListOf<String>()
        val response = EmergencyEncyclopediaOrchestrator.answer(
            query = "  止血  ",
            kb = kb,
            activeLlmConfig = config(),
            llmManager = manager(engine),
            useLlm = true,
            deadlineNanos = System.nanoTime() + 5_000_000_000L,
            isCancelled = { false },
            onDelta = { deltas += it },
        )

        assertEquals(EncyclopediaMode.KB_GROUNDED, response.mode)
        assertEquals("权威百科 · 离线模型归纳", response.mode.badgeZh)
        assertEquals(engine.responseText, response.answer)
        assertEquals(listOf(hit()), response.citations)
        assertEquals("qwen3-4b-offline", response.modelId)
        assertNull(response.warningNote)
        assertEquals("止血", kb.lastQuery)
        assertTrue(kb.lastLimit in 1..10)
        assertTrue(deltas.isNotEmpty())
        assertEquals(engine.responseText, deltas.joinToString(""))
        assertNotNull(engine.lastPrompt)
        assertTrue(engine.lastPrompt!!.contains("止血"))
        assertTrue(engine.lastPrompt!!.contains("直接压迫伤口"))
        assertTrue(engine.lastPrompt!!.contains("[1]"))
        assertTrue(engine.lastPrompt!!.contains("<|im_start|>system"))
    }

    @Test
    fun `kb hits degrade to kb only when llm disabled or failing`() {
        val hits = listOf(hit(1L), hit(2L))
        val disabled = EmergencyEncyclopediaOrchestrator.answer(
            query = "止血",
            kb = FakeKb(hits),
            activeLlmConfig = config(),
            llmManager = manager(FakeEngine()),
            useLlm = false,
            isCancelled = { false },
        )
        assertEquals(EncyclopediaMode.KB_ONLY, disabled.mode)
        assertEquals("仅权威百科（离线原文）", disabled.mode.badgeZh)
        assertEquals(hits, disabled.citations)
        assertNull(disabled.modelId)
        assertNull(disabled.warningNote)
        assertTrue(disabled.answer.contains("止血"))
        assertTrue(disabled.answer.contains("直接压迫伤口"))
        assertTrue(disabled.answer.contains("1."))

        val failedEngine = FakeEngine(failure = IllegalStateException("native crash"))
        val failed = EmergencyEncyclopediaOrchestrator.answer(
            query = "止血",
            kb = FakeKb(listOf(hit())),
            activeLlmConfig = config(),
            llmManager = manager(failedEngine),
            useLlm = true,
        )
        assertEquals(EncyclopediaMode.KB_ONLY, failed.mode)
        assertEquals(listOf(hit()), failed.citations)
        assertTrue(failed.answer.contains("止血"))

        val unavailable = EmergencyEncyclopediaOrchestrator.answer(
            query = "止血",
            kb = FakeKb(listOf(hit())),
            activeLlmConfig = config(),
            llmManager = manager(FakeEngine(available = false)),
            useLlm = true,
        )
        assertEquals(EncyclopediaMode.KB_ONLY, unavailable.mode)
        assertEquals(listOf(hit()), unavailable.citations)
    }

    @Test
    fun `no kb hit with llm produces unverified memory warning`() {
        val engine = FakeEngine(responseText = "可尝试保持呼吸道通畅并呼叫急救。")
        val response = EmergencyEncyclopediaOrchestrator.answer(
            query = "异物窒息",
            kb = FakeKb(emptyList()),
            activeLlmConfig = config(),
            llmManager = manager(engine),
            useLlm = true,
        )
        assertEquals(EncyclopediaMode.LLM_UNVERIFIED_MEMORY, response.mode)
        assertEquals("离线模型记忆 · 未经本地百科核验", response.mode.badgeZh)
        assertEquals(engine.responseText, response.answer)
        assertTrue(response.citations.isEmpty())
        assertEquals("qwen3-4b-offline", response.modelId)
        assertEquals(EmergencyEncyclopediaOrchestrator.WARNING_UNVERIFIED_MEMORY, response.warningNote)
        assertTrue(response.warningNote!!.contains("未在本地权威百科命中"))
        assertTrue(response.warningNote!!.contains("专业人员"))
        assertNotNull(engine.lastPrompt)
        assertTrue(engine.lastPrompt!!.contains("不要编造"))
    }

    @Test
    fun `no kb hit and llm unavailable returns offline unavailable guidance without throwing`() {
        val noLlm = EmergencyEncyclopediaOrchestrator.answer(
            query = "窒息",
            kb = FakeKb(emptyList()),
            activeLlmConfig = null,
            llmManager = null,
            useLlm = true,
        )
        assertEquals(EncyclopediaMode.OFFLINE_UNAVAILABLE, noLlm.mode)
        assertEquals("离线百科不可用", noLlm.mode.badgeZh)
        assertTrue(noLlm.citations.isEmpty())
        assertNull(noLlm.modelId)
        assertNull(noLlm.warningNote)
        assertTrue(noLlm.answer.contains("关键词"))
        assertTrue(noLlm.answer.contains(".db"))
        assertTrue(noLlm.answer.contains("GGUF"))

        val kbFailure = EmergencyEncyclopediaOrchestrator.answer(
            query = "窒息",
            kb = FakeKb(emptyList(), throwOnSearch = true),
            activeLlmConfig = config(),
            llmManager = manager(FakeEngine(available = false)),
            useLlm = true,
        )
        assertEquals(EncyclopediaMode.OFFLINE_UNAVAILABLE, kbFailure.mode)
        assertTrue(kbFailure.citations.isEmpty())

        val blank = EmergencyEncyclopediaOrchestrator.answer(
            query = "   ",
            kb = FakeKb(listOf(hit())),
            activeLlmConfig = config(),
            llmManager = manager(FakeEngine()),
        )
        assertEquals(EncyclopediaMode.OFFLINE_UNAVAILABLE, blank.mode)
        assertTrue(blank.answer.contains("请输入"))
    }

    @Test
    fun `cancelled request does not invoke llm`() {
        val engine = FakeEngine()
        val response = EmergencyEncyclopediaOrchestrator.answer(
            query = "止血",
            kb = FakeKb(emptyList()),
            activeLlmConfig = config(),
            llmManager = manager(engine),
            useLlm = true,
            isCancelled = { true },
        )
        assertEquals(EncyclopediaMode.OFFLINE_UNAVAILABLE, response.mode)
        assertNull(engine.lastPrompt)
    }
}