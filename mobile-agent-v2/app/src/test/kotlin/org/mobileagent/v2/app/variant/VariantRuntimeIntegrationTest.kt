package org.mobileagent.v2.app.variant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.CoreChatTools
import org.mobileagent.v2.app.chat.tool.SqliteLanguageNoteStore
import org.mobileagent.v2.app.fastbrain.FastBrainActionExecutor
import org.mobileagent.v2.app.fastbrain.FastBrainActionKind
import org.mobileagent.v2.app.fastbrain.FastBrainPrimitiveRouter
import org.mobileagent.v2.app.fastbrain.Mode1FastBrainFirstHopCoordinator
import org.mobileagent.v2.app.fastbrain.SqliteFastBrainCatalogStore
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolRouter
import org.mobileagent.v2.app.orchestration.MarsRootOrchestrator
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationRequest
import org.mobileagent.v2.app.orchestration.OrchestrationRoute
import org.mobileagent.v2.app.orchestration.SemanticRouteResult
import org.mobileagent.v2.app.orchestration.SemanticRoutingOutcome
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.voice.CascadeTextConversation
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.TokenUsage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.security.Principal
import java.security.cert.Certificate
import javax.crypto.KeyGenerator
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

class VariantRuntimeIntegrationTest {

    @TempDir
    lateinit var tempDir: Path

    private val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val json = StrictJsonCodec()

    @Test
    fun fastRouterClientSilentlyDegradesToGeneralOnTimeoutExceptionAndMalformedJson() {
        val secretKey = "sk-fast-router-secret-9999"
        val pool = ModelPoolConfig(
            profiles = listOf(
                ModelPoolProfile(
                    profileId = "fast-slot",
                    displayName = "Fast",
                    baseUrl = "https://fast.example.test/v1",
                    model = "fast-router",
                    apiKey = secretKey,
                ),
            ),
            slotBindings = mapOf(ModelRoleSlot.FAST_ROUTER to listOf("fast-slot")),
        )
        val clock = object : Clock { override fun monotonicNanos() = 1_000_000_000L }

        val scenarios = listOf<(ModelPoolProfile, String, String, Long) -> String>(
            { _, _, _, _ -> throw SocketTimeoutException("timed out Authorization: Bearer $secretKey") },
            { _, _, _, _ -> "not-json-at-all {broken" },
            { _, _, _, _ -> """{"variantId":"french-tutor","displayBadge":"覆盖内置","origin":"ad_hoc"}""" },
            { _, _, _, _ -> """{"variantId":"bad-secret","displayBadge":"泄露","origin":"ad_hoc","promptOverlay":"Bearer $secretKey"}""" },
        )

        MarsDiagLog.clearBufferForTesting()
        for (handler in scenarios) {
            val router = ModelPoolRouter()
            val client = ModelPoolVariantFastRouterClient(
                poolProvider = { pool },
                modelPoolRouter = router,
                clock = clock,
                invokeProfile = handler,
            )
            val orchestrator = MarsVariantOrchestrator(fastRouterClient = client)
            val output = orchestrator.resolve("帮我设计一个短视频口播脚本", VariantRoutingContext(sessionId = "s1", isNewSession = true))
            assertTrue(output.fastRouterInvoked)
            assertTrue(output.resolved.isGeneral)
            assertEquals(VariantResolutionReason.AD_HOC_FALLBACK_GENERAL, output.resolved.resolutionReason)
        }

        val logs = MarsDiagLog.recentEntries().joinToString("\n") { it.message }
        assertFalse(logs.contains(secretKey))
    }

    @Test
    fun fastRouterSynthesizesAdHocAndClampsToReadOnly() {
        val pool = ModelPoolConfig(
            profiles = listOf(
                ModelPoolProfile("fast-slot", "Fast", "https://fast.example.test/v1", "fast-router", "sk-fast-123456"),
            ),
            slotBindings = mapOf(ModelRoleSlot.FAST_ROUTER to listOf("fast-slot")),
        )
        val client = ModelPoolVariantFastRouterClient(
            poolProvider = { pool },
            modelPoolRouter = ModelPoolRouter(),
            clock = object : Clock { override fun monotonicNanos() = 0L },
            invokeProfile = { _, _, _, timeoutMs ->
                assertTrue(timeoutMs in 4_000L..6_000L)
                """
                {
                  "variantId": "podcast-host",
                  "displayBadge": "口播撰稿",
                  "origin": "promoted",
                  "modelSlot": "long_writing",
                  "allowedTools": ["run_audited_node_command", "record_language_note"],
                  "maxRiskCap": "audited_external",
                  "memoryNamespace": "ns_podcast",
                  "promptOverlay": "输出结构化口播脚本"
                }
                """.trimIndent()
            },
        )
        val orchestrator = MarsVariantOrchestrator(fastRouterClient = client)
        val output = orchestrator.resolve("帮我写一个口播脚本", VariantRoutingContext(sessionId = "s1", isNewSession = true))
        assertEquals("podcast-host", output.resolved.variantId)
        assertEquals(VariantOrigin.AD_HOC, output.resolved.origin)
        assertEquals(VariantRiskCap.READ_ONLY, output.resolved.maxRiskCap)
        assertEquals(setOf(VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE), output.resolved.effectiveTools)
    }

    @Test
    fun endToEndVariantRoutingCoversOpsEngineerFrenchTutorWithIsolatedMemoryAndGeneralChitchat() {
        val dbPath = tempDir.resolve("e2e-variants.db").toString()
        val configFile = tempDir.resolve("e2e-cloud.enc")
        JdbcSqliteStore.open(dbPath).use { db ->
            val variantStore = SqliteVariantStore(db)
            val noteStore = SqliteLanguageNoteStore(db)
            noteStore.saveNote("ns_french_srs", "vocab", "bonjour", "你好")
            noteStore.saveNote("ns_other_subject", "vocab", "kanji", "汉字（不应泄露给法语）")

            val config = EncryptedConfigStore(
                object : EncryptedConfigStore.Storage {
                    override fun read(): ByteArray? = if (Files.exists(configFile)) Files.readAllBytes(configFile) else null
                    override fun write(bytes: ByteArray) { Files.write(configFile, bytes) }
                    override fun delete() { Files.deleteIfExists(configFile) }
                },
            ) { aesKey }
            config.save(EncryptedConfigStore.CloudSettings(baseUrl = "https://default.example.test/v1", model = "default-chat"), "sk-default-0001")
            val pool = config.loadModelPool()
            config.saveModelPool(
                pool.copy(
                    profiles = pool.profiles + listOf(
                        ModelPoolProfile("tool-prof", "工具模型", "https://tool.example.test/v1", "tool-model", "sk-tool-0002", supportsTools = true),
                        ModelPoolProfile("fr-prof", "多语种模型", "https://fr.example.test/v1", "fr-model", "sk-fr-0003", supportsTools = true),
                    ),
                    slotBindings = mapOf(
                        ModelRoleSlot.TOOL_RELIABLE to listOf("tool-prof"),
                        ModelRoleSlot.MULTILINGUAL_AUDIO to listOf("fr-prof"),
                    ),
                ),
            )

            val clock = object : Clock { override fun monotonicNanos() = 1_000_000_000L }
            val bus = EmergencyStopBus { clock.monotonicNanos() }
            var remoteOnline = true
            val registry = ChatToolRegistry().also {
                CoreChatTools.registerAll(
                    registry = it,
                    remoteNodeOnline = { remoteOnline },
                    accessibilityAlive = { false },
                    screenProvider = { null },
                    languageNoteStore = noteStore,
                )
            }

            var fastRouterCalls = 0
            val capabilityProvider = VariantCapabilityProvider {
                RuntimeCapabilitySnapshot(
                    remoteNodeOnline = remoteOnline,
                    accessibilityAlive = false,
                    registeredTools = registry.registeredToolNames(),
                )
            }
            val controller = DefaultVariantSessionController(
                orchestrator = MarsVariantOrchestrator(
                    variantStore = variantStore,
                    fastRouterClient = VariantFastRouterClient {
                        fastRouterCalls++
                        VariantFastRouterOutcome.StayGeneral
                    },
                    capabilityProvider = capabilityProvider,
                ),
                store = variantStore,
                capabilityProvider = capabilityProvider,
            )

            val capturedRequests = mutableListOf<Pair<String, String>>()
            val queuedReplies = ArrayDeque<String>()
            val conversation = CascadeTextConversation(
                clock = clock,
                config = config,
                emergencyStopBus = bus,
                userLocationProvider = UserLocationProvider { null },
                onHandoff = {},
                createBrain = { endpoint, model, key, brainClock, effort, killed, usage ->
                    HttpsCloudSlowBrain(
                        endpointUrl = endpoint,
                        model = model,
                        apiKey = key,
                        clock = brainClock,
                        reasoningEffort = effort,
                        emergencyKilled = killed,
                        onUsageSnapshot = usage,
                        connectionFactory = { url ->
                            RecordingFakeHttpsConnection(url, queuedReplies.removeFirst()) { body ->
                                capturedRequests += url.toString() to body
                            }
                        },
                    )
                },
                modelPoolRouter = ModelPoolRouter(),
                chatToolRegistry = registry,
            )

            val noopExecutor = object : FastBrainActionExecutor {
                override fun queryBatterySummary(): String = ""
                override fun queryVolumeSummary(): String = ""
                override fun queryStorageMemoryThermalSummary(): String = ""
                override fun launchApp(packageName: String, activityName: String?): Boolean = false
                override fun setTorchNative(cameraId: String, enabled: Boolean): Boolean = false
                override fun setVolume(directionOrPercent: String): Boolean = false
                override fun setRingerMode(mode: String): Boolean = false
                override fun dispatchMediaKey(command: String): Boolean = false
                override fun performGlobalAction(actionKind: FastBrainActionKind): Boolean = false
                override fun openCameraPreview(targetPackage: String?): Boolean = false
                override fun openRecorderUi(targetPackage: String?): Boolean = false
                override fun openDialerDraft(phoneNumber: String?): Boolean = false
                override fun openSmsDraft(recipient: String?, body: String?): Boolean = false
                override fun openCalendarDraft(title: String?): Boolean = false
                override fun openMapQuery(query: String): Boolean = false
                override fun openHttpsUrl(url: String): Boolean = false
                override fun writeClipboard(text: String): Boolean = false
                override fun openShareSheet(text: String): Boolean = false
                override fun addLocalNote(content: String): Boolean = false
            }
            val root = MarsRootOrchestrator(
                firstHopCoordinator = Mode1FastBrainFirstHopCoordinator(
                    FastBrainPrimitiveRouter(SqliteFastBrainCatalogStore(db), noopExecutor, bus),
                    bus,
                ),
                semanticRouter = { _, _ ->
                    SemanticRoutingOutcome.Routed(SemanticRouteResult(OrchestrationRoute.CHAT, "ok", usage = TokenUsage(1, 1)))
                },
                checkReadiness = { _, _ -> null },
                emergencyStopBus = bus,
                routeAsTextOnly = AuditedNodeChatTool::requestsRemote,
                variantSessionController = controller,
                variantChatConversation = { goal, resolvedVariant, isCurrent, onDelta, attachment ->
                    val nsMemory = if (resolvedVariant.memoryNamespace != MarsVariantManifest.DEFAULT_MEMORY_NAMESPACE) {
                        noteStore.recallPromptMemory(resolvedVariant.memoryNamespace)
                    } else {
                        null
                    }
                    val reply = conversation.reply(
                        taskId = "t1",
                        utterance = goal,
                        isCurrentTurn = isCurrent,
                        spokenReply = false,
                        onTextDelta = onDelta,
                        attachment = attachment,
                        lessonMemory = nsMemory,
                        resolvedVariant = resolvedVariant,
                        sessionId = "sess-e2e",
                    )
                    OrchestrationDecision.DirectReply(
                        reply.text,
                        usage = reply.usage,
                        displayUsage = reply.displayUsage,
                        turnFailed = reply.failed,
                        pausedForAudit = reply.pausedForAudit,
                    )
                },
            )

            // 1. Remote workspace query -> hits ops-engineer, routes to TOOL_RELIABLE ("tool-prof"), offers run_audited_node_command.
            queuedReplies += """{"choices":[{"message":{"content":"已准备好检查受审工作区。"},"finish_reason":"stop","usage":{"prompt_tokens":5,"completion_tokens":4}}]}"""
            val opsDecision = root.routeWorkbenchInput(OrchestrationRequest("请帮我看一下远端受审工作区的 git status", sessionId = "sess-ops"))
            assertTrue(opsDecision is OrchestrationDecision.DirectReply)
            assertEquals(MarsSeedVariants.ID_OPS_ENGINEER, controller.currentSnapshot().active.variantId)
            val (opsUrl, opsReqBody) = capturedRequests.last()
            assertTrue(opsUrl.startsWith("https://tool.example.test"))
            val opsJson = json.parseObject(opsReqBody)
            assertEquals("tool-model", opsJson["model"])
            assertTrue((opsJson["tools"] as List<*>).toString().contains(AuditedNodeChatTool.NAME))

            // 2. French tutoring -> hits french-tutor, routes to MULTILINGUAL_AUDIO ("fr-prof"), injects ns_french_srs only.
            controller.onNewSession("sess-fr")
            queuedReplies += """{"choices":[{"message":{"content":"好的，我们来看法语问候。"},"finish_reason":"stop","usage":{"prompt_tokens":8,"completion_tokens":6}}]}"""
            val frDecision = root.routeWorkbenchInput(OrchestrationRequest("教我法语动词变位", sessionId = "sess-fr"))
            assertTrue(frDecision is OrchestrationDecision.DirectReply)
            assertEquals(MarsSeedVariants.ID_FRENCH_TUTOR, controller.currentSnapshot().active.variantId)
            val (frUrl, frReqBody) = capturedRequests.last()
            assertTrue(frUrl.startsWith("https://fr.example.test"))
            assertTrue(frReqBody.contains("bonjour"))
            assertFalse(frReqBody.contains("kanji"))
            assertTrue((variantStore.getStats(MarsSeedVariants.ID_FRENCH_TUTOR)?.cleanCompletionCount ?: 0) >= 1)

            // 3. Ordinary chitchat -> resets/routes straight to general without invoking fast router.
            controller.onNewSession("sess-chat")
            queuedReplies += """{"choices":[{"message":{"content":"你好，我在这里。"},"finish_reason":"stop","usage":{"prompt_tokens":3,"completion_tokens":3}}]}"""
            val chatDecision = root.routeWorkbenchInput(OrchestrationRequest("你好", sessionId = "sess-chat"))
            assertTrue(chatDecision is OrchestrationDecision.DirectReply)
            assertTrue(controller.currentSnapshot().active.isGeneral)
            assertEquals(0, fastRouterCalls)
            assertTrue(capturedRequests.last().first.startsWith("https://default.example.test"))
        }
    }

    private class RecordingFakeHttpsConnection(
        url: URL,
        private val responseBody: String,
        private val onBodyClosed: (String) -> Unit,
    ) : HttpsURLConnection(url) {
        private val req = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                onBodyClosed(toString(Charsets.UTF_8))
            }
        }
        override fun connect() {}
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun setFixedLengthStreamingMode(contentLength: Int) {}
        override fun setRequestProperty(key: String, value: String) {}
        override fun getOutputStream(): ByteArrayOutputStream = req
        override fun getInputStream(): InputStream = ByteArrayInputStream(responseBody.encodeToByteArray())
        override fun getErrorStream(): InputStream? = null
        override fun getResponseCode(): Int = 200
        override fun getCipherSuite(): String = "TLS_FAKE"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = throw SSLPeerUnverifiedException("fake")
        override fun getPeerPrincipal(): Principal = Principal { "fake" }
        override fun getLocalPrincipal(): Principal = Principal { "fake" }
    }
}
