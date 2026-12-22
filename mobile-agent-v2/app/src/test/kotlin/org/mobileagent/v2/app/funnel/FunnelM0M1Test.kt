package org.mobileagent.v2.app.funnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.TokenUsage
import java.io.File
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class FunnelM0M1Test {

    @TempDir
    lateinit var tempDir: File

    private val clock = object : Clock {
        override fun monotonicNanos(): Long = System.nanoTime()
    }

    private fun sampleStatus() = MarsSelfStatusSnapshot(
        accessibilityConnected = true,
        elderCareMode = false,
        developerToolsEnabled = true,
        emergencyStopped = false,
        mainModel = "gemini-2.5-pro",
        mainEffort = "MEDIUM",
        fastOrchestratorEnabled = true,
        fastModel = "gemini-2.5-pro",
        fastEffort = "LOW",
        localModelStateLabel = "未安装",
        pathwayModeLabel = "影子验证",
        activeTaskRunning = false,
    )

    @Test
    fun storageInspectorMeasuresBucketsSkipsSymlinksAndCleansOnlyCacheSafely() {
        val filesDir = File(tempDir, "files").apply { mkdirs() }
        val cacheDir = File(tempDir, "cache").apply { mkdirs() }
        val dbDir = File(tempDir, "databases").apply { mkdirs() }
        val prefsDir = File(tempDir, "shared_prefs").apply { mkdirs() }

        val usrBin = File(filesDir, "usr/bin").apply { mkdirs() }
        File(usrBin, "python3").writeBytes(ByteArray(4096))
        // Symlink inside usr must not be followed or double-counted
        runCatching { Files.createSymbolicLink(File(usrBin, "python").toPath(), File(usrBin, "python3").toPath()) }
        File(filesDir, "home/proj").apply { mkdirs() }.let { File(it, "main.py").writeText("print('ok')") }
        File(filesDir, "local_models").apply { mkdirs() }.let { File(it, "qwen-1.7b.gguf").writeBytes(ByteArray(2048)) }
        File(filesDir, "v2-cloud-config.enc").writeText("encrypted-secret")
        File(dbDir, "v2-kernel.db").writeBytes(ByteArray(1024))
        File(cacheDir, "tmp1.bin").writeBytes(ByteArray(8192))
        File(cacheDir, "nested").apply { mkdirs() }.let { File(it, "tmp2.bin").writeBytes(ByteArray(4096)) }

        val inspector = MarsSelfStorageInspector(
            filesDir = filesDir,
            cacheDir = cacheDir,
            databasesDir = dbDir,
            sharedPrefsDir = prefsDir,
        )
        val before = inspector.inspect()
        assertTrue(before.totalBytes >= 4096L + 2048L + 1024L + 8192L + 4096L)
        assertTrue(before.buckets.any { it.id == "termux_usr" && it.bytes == 4096L })
        assertTrue(before.buckets.any { it.id == "local_models" && it.bytes == 2048L })
        assertTrue(before.formatReport().contains("0 Token"))

        val cleaned = inspector.cleanupSafeStorage()
        assertEquals(2, cleaned.cacheFilesDeleted)
        assertTrue(cleaned.freedBytes >= 8192L + 4096L)
        // Critical user files must remain untouched
        assertTrue(File(usrBin, "python3").isFile)
        assertTrue(File(filesDir, "home/proj/main.py").isFile)
        assertTrue(File(filesDir, "local_models/qwen-1.7b.gguf").isFile)
        assertTrue(File(filesDir, "v2-cloud-config.enc").isFile)
        assertTrue(File(dbDir, "v2-kernel.db").isFile)
    }

    @Test
    fun localIntentSentinelHandlesSelfQueriesZeroTokenAndPassesThroughOtherGoals() {
        val filesDir = File(tempDir, "s_files").apply { mkdirs() }
        val cacheDir = File(tempDir, "s_cache").apply { mkdirs() }
        File(cacheDir, "junk.tmp").writeBytes(ByteArray(2048))
        val inspector = MarsSelfStorageInspector(filesDir, cacheDir)
        val sentinel = LocalIntentSentinel(inspector, ::sampleStatus)

        val storageReply = sentinel.tryHandle("800M 存储用在哪了")
        assertNotNull(storageReply)
        assertTrue(storageReply!!.zeroToken)
        assertTrue(storageReply.reply.contains("Abel 本机存储明细"))

        val statusReply = sentinel.tryHandle("快编排状态")
        assertNotNull(statusReply)
        assertTrue(statusReply!!.zeroToken)
        assertTrue(statusReply.reply.contains("L2 快编排"))
        assertTrue(statusReply.reply.contains("effort=LOW"))

        val cleanReply = sentinel.tryHandle("清理 Mars 缓存和旧账本")
        assertNotNull(cleanReply)
        assertTrue(cleanReply!!.zeroToken)
        assertTrue(cleanReply.reply.contains("安全清理已完成"))

        assertNull(sentinel.tryHandle("帮我在美团点一杯冰美式"))
        assertNull(sentinel.tryHandle("写一个双均线量化脚本"))
    }

    @Test
    fun cloudFlashBackendResolvesEffortAndParsesFourWayDecisionsAndCachedTokens() {
        // AUTO -> LOW for thinking models, DEFAULT (omitted) for non-thinking models
        assertEquals(ReasoningEffort.LOW, CloudFlashBackend.resolveEffectiveEffort("gemini-2.5-pro", ReasoningEffort.AUTO))
        assertEquals(ReasoningEffort.LOW, CloudFlashBackend.resolveEffectiveEffort("gpt-5", ReasoningEffort.AUTO))
        assertEquals(ReasoningEffort.DEFAULT, CloudFlashBackend.resolveEffectiveEffort("gpt-4o-mini", ReasoningEffort.AUTO))
        assertEquals(ReasoningEffort.MINIMAL, CloudFlashBackend.resolveEffectiveEffort("gpt-5", ReasoningEffort.MINIMAL))

        val reqLow = CloudFlashBackend.buildRequestJson(
            model = "gemini-2.5-pro",
            systemPrefix = OrchestratorPromptCodec.STATIC_CACHE_PREFIX,
            userPrompt = "GOAL: test",
            effort = ReasoningEffort.LOW,
            endpointHost = "generativelanguage.googleapis.com",
        )
        assertTrue(reqLow.contains("\"reasoning_effort\":\"low\""))

        val reqDefault = CloudFlashBackend.buildRequestJson(
            model = "gpt-4o-mini",
            systemPrefix = OrchestratorPromptCodec.STATIC_CACHE_PREFIX,
            userPrompt = "GOAL: test",
            effort = ReasoningEffort.DEFAULT,
            endpointHost = "api.openai.com",
        )
        assertFalse(reqDefault.contains("reasoning_effort"))

        var capturedUsage: TokenUsageSnapshot? = null
        val backend = CloudFlashBackend(
            endpointUrl = "https://api.openai.com/v1",
            model = "gpt-5",
            apiKey = "sk-test1234567890",
            clock = clock,
            effort = ReasoningEffort.AUTO,
            onUsageSnapshot = { capturedUsage = it },
        )

        val pathwayResp = """
            {
              "usage": {"prompt_tokens": 900, "completion_tokens": 40, "prompt_tokens_details": {"cached_tokens": 720}},
              "choices": [{
                "finish_reason": "stop",
                "message": {"content": "{\"decision\":\"EXECUTE_PATHWAY\",\"pathwayId\":\"pw_amap_1\",\"reason\":\"命中已验证搜索框通路\"}"}
              }]
            }
        """.trimIndent()
        val parsed = backend.parseCompletionResponse(pathwayResp, allowedPathwayIds = setOf("pw_amap_1"))
        assertEquals(OrchestratorDecisionKind.EXECUTE_PATHWAY, parsed.decision)
        assertEquals("pw_amap_1", parsed.pathwayId)
        assertEquals(720, capturedUsage?.cachedTokens)

        // Unlisted pathwayId must fail closed to ESCALATE_SLOW_BRAIN
        val rejected = backend.parseCompletionResponse(pathwayResp, allowedPathwayIds = setOf("pw_other"))
        assertEquals(OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN, rejected.decision)
        assertEquals("UNLISTED_PATHWAY_ID", rejected.escalationReason)

        // Truncated response must fail closed
        val truncated = """
            {"usage":{"prompt_tokens":100,"completion_tokens":50},"choices":[{"finish_reason":"length","message":{"content":"{\"decision\":\"DIRECT_REPLY\""}}]}
        """.trimIndent()
        assertEquals(OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN, backend.parseCompletionResponse(truncated).decision)
    }

    @Test
    fun localEmbeddedModelEnginePlugsIntoResolverAndReportsZeroCloudTokens() {
        val modelsDir = File(tempDir, "local_models").apply { mkdirs() }
        val noOp = NoOpLocalEmbeddedModelEngine(modelsDir)
        assertTrue(noOp.inspectState() is LocalModelState.NotInstalled)

        File(modelsDir, "mars-orchestrator-1.7b-q4.gguf").writeBytes(ByteArray(1024))
        assertTrue(noOp.inspectState() is LocalModelState.ReadyUnloaded)

        val loadedEngine = object : LocalEmbeddedModelEngine {
            private var loaded = true
            override fun inspectState(): LocalModelState =
                if (loaded) LocalModelState.Loaded(LocalModelDescriptor("mars-1.7b", "mars.gguf"))
                else LocalModelState.NotInstalled
            override fun loadModel(modelFile: File, descriptor: LocalModelDescriptor): Boolean = true.also { loaded = true }
            override fun unloadModel() { loaded = false }
            override fun generateJson(
                systemPrompt: String, userPrompt: String, maxTokens: Int, deadlineNanos: Long, isCancelled: () -> Boolean,
            ): LocalModelOutput = LocalModelOutput(
                rawText = """{"decision":"CALL_LOCAL_TOOL","toolName":"inspect_storage","toolArgs":{},"reason":"本地查存储"}""",
                promptTokens = 180,
                completionTokens = 24,
            )
        }

        val resolved = OrchestratorBackendResolver.resolve(
            fastOrchestratorEnabled = true,
            preferLocalModel = true,
            localEngine = loadedEngine,
            cloudFlashFactory = { error("cloud should not be constructed when loaded local engine is preferred") },
        )
        assertNotNull(resolved)
        assertEquals(LocalModelOrchestratorBackend.BACKEND_TAG, resolved!!.backendTag)

        val decision = resolved.decide(
            OrchestratorCompactInput(
                sessionId = "s1",
                packageName = "com.termux",
                surfaceFingerprint = "fp1",
                goal = "查一下存储占用",
                compactUiSummary = "pkg=com.termux",
                availableTools = listOf("inspect_storage"),
            ),
            deadlineNanos = clock.monotonicNanos() + 5_000_000_000L,
        )
        assertEquals(OrchestratorDecisionKind.CALL_LOCAL_TOOL, decision.decision)
        assertEquals("inspect_storage", decision.toolName)
        assertEquals(TokenUsage(0L, 0L), decision.usage)

        // When unloaded on low memory, Fail-Closed to ESCALATE_SLOW_BRAIN
        loadedEngine.unloadModel()
        val afterUnload = resolved.decide(
            OrchestratorCompactInput("s1", "com.termux", "fp1", "查存储", "pkg=com.termux"),
            deadlineNanos = clock.monotonicNanos() + 5_000_000_000L,
        )
        assertEquals(OrchestratorDecisionKind.ESCALATE_SLOW_BRAIN, afterUnload.decision)
        assertEquals("LOCAL_MODEL_NOT_LOADED", afterUnload.escalationReason)

        // Disabled flag gives 100% lossless fallback (null)
        assertNull(
            OrchestratorBackendResolver.resolve(
                fastOrchestratorEnabled = false,
                preferLocalModel = true,
                localEngine = loadedEngine,
                cloudFlashFactory = { null },
            ),
        )
    }

    @Test
    fun fastBrainToolRegistryExecutesSafeToolsAndRejectsUnknown() {
        val board = CrossModuleActivityBoard()
        board.record(CrossModuleActivityBoard.Module.WORKSTATION, CrossModuleActivityBoard.Status.SUCCEEDED, "量化项目", "已完成")
        val registry = FastBrainToolRegistry(
            storageInspector = MarsSelfStorageInspector(File(tempDir, "f").apply { mkdirs() }, File(tempDir, "c").apply { mkdirs() }),
            statusProvider = ::sampleStatus,
            activityBoard = board,
        )
        assertTrue(registry.invoke(FastBrainToolRegistry.TOOL_INSPECT_STORAGE).ok)
        assertTrue(registry.invoke(FastBrainToolRegistry.TOOL_CHECK_SELF_STATUS).output.contains("gemini-2.5-pro"))
        assertTrue(registry.invoke(FastBrainToolRegistry.TOOL_QUERY_ACTIVITY_BOARD).output.contains("量化项目"))
        assertFalse(registry.invoke("rm_rf_everything").ok)
    }

    @Test
    fun encryptedConfigStorePersistsIndependentFlashEffortAndReusesMainModelByDefault() {
        var persisted: ByteArray? = null
        val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val store = EncryptedConfigStore(
            storage = object : EncryptedConfigStore.Storage {
                override fun read(): ByteArray? = persisted
                override fun write(bytes: ByteArray) { persisted = bytes }
                override fun delete() { persisted = null }
            },
            secretKey = { key },
        )

        val mainOnly = EncryptedConfigStore.CloudSettings(
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-5",
            cascadeModel = "gpt-5",
            primaryModel = "gpt-5",
            reasoningEffort = ReasoningEffort.MEDIUM,
            flashReasoningEffort = ReasoningEffort.AUTO,
        )
        store.save(mainOnly, newApiKey = "sk-mainkey1234567890")
        val loadedMain = store.load()
        // Reuses primary model, endpoint, and key with L2 effort=LOW while L3 stays MEDIUM
        assertEquals("https://api.openai.com/v1", loadedMain.resolvedFlashBaseUrl())
        assertEquals("gpt-5", loadedMain.resolvedFlashModel())
        assertEquals("sk-mainkey1234567890", loadedMain.resolvedFlashApiKey())
        assertEquals(ReasoningEffort.MEDIUM, loadedMain.reasoningEffort)
        assertEquals(ReasoningEffort.LOW, loadedMain.resolvedFlashEffort())

        // Independent Flash override with custom effort
        store.save(
            loadedMain.copy(
                flashBaseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
                flashModel = "gemini-2.5-flash",
                flashApiKey = "AIzaSyFlashKey1234567890",
                flashReasoningEffort = ReasoningEffort.MINIMAL,
            ),
        )
        val loadedOverride = store.load()
        assertEquals("https://generativelanguage.googleapis.com/v1beta/openai", loadedOverride.resolvedFlashBaseUrl())
        assertEquals("gemini-2.5-flash", loadedOverride.resolvedFlashModel())
        assertEquals("AIzaSyFlashKey1234567890", loadedOverride.resolvedFlashApiKey())
        assertEquals(ReasoningEffort.MINIMAL, loadedOverride.resolvedFlashEffort())
    }
}
