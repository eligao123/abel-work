package org.mobileagent.v2.app.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutor
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.runtime.RuntimeExecutorOwner
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.Clock
import java.net.SocketTimeoutException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class RuntimeServiceRegistryTest {
    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val clock = object : Clock {
        override fun monotonicNanos(): Long = 1_000_000L
    }

    private class MemoryStorage : EncryptedConfigStore.Storage {
        private var bytes: ByteArray? = null
        override fun read(): ByteArray? = bytes?.copyOf()
        override fun write(bytes: ByteArray) {
            this.bytes = bytes.copyOf()
        }
        override fun delete() {
            bytes = null
        }
    }

    private fun config(): EncryptedConfigStore =
        EncryptedConfigStore(MemoryStorage()) { key }

    private fun registry(
        config: EncryptedConfigStore,
        owner: RuntimeExecutorOwner = RuntimeExecutorOwner(),
        auditProvider: (() -> AuditLogStore)? = null,
        storeOverride: org.mobileagent.v2.spi.SqliteStore? = null,
    ): RuntimeServiceRegistry = RuntimeServiceRegistry(
        appContext = null,
        executorOwner = owner,
        clock = clock,
        configOverride = config,
        storeOverride = storeOverride,
        auditProvider = auditProvider ?: { error("audit unavailable") },
    )

    @Test
    fun sharedAgentHookRegistryIsInjectedIntoChatToolsAndEmitsSanitizedAudit() {
        val production = registry(config())
        assertTrue(production.newChatToolRegistry().attachedHookRegistry() === production.agentHookRegistry)
        assertTrue(production.agentHookRegistry.list().any { it.id == org.mobileagent.v2.app.hook.BuiltInAgentHooks.AUDIT_CALLBACK_HOOK_ID })

        MarsDiagLog.clearBufferForTesting()
        MarsDiagLog.dedupeWindowMillis = 0L
        try {
            val secretArg = "fixture-argument-value-123456"
            var executed = false
            val toolRegistry = production.newChatToolRegistry()
            toolRegistry.register(
                spec = ChatToolSpec("fixture_tool", "fixture", mapOf("type" to "object"), readOnly = true),
                executor = ChatToolExecutor { _, _ ->
                    executed = true
                    ChatToolExecutionResult.Immediate(status = "ok", body = "ok")
                },
            )
            val result = toolRegistry.execute(
                ChatToolCall("call-1", "fixture_tool", "{\"query\":\"$secretArg\"}"),
                setOf("fixture_tool"),
                ChatToolExecutionContext(sessionId = "sess-hook"),
            )
            assertTrue(executed)
            assertEquals("ok", (result as ChatToolExecutionResult.Immediate).status)
            val messages = MarsDiagLog.recentEntries().map { it.message }
            assertTrue(messages.any {
                "event=AGENT_HOOK" in it && "hookEvent=BEFORE_TOOL_CALL" in it &&
                    "toolName=fixture_tool" in it && "scopeKey=chat:sess-hook" in it
            }, "before-tool hook audit missing: $messages")
            assertTrue(messages.any {
                "event=AGENT_HOOK" in it && "hookEvent=AFTER_TOOL_CALL" in it && "success=true" in it
            }, "after-tool hook audit missing: $messages")
            assertTrue(messages.none { secretArg in it }, "hook audit must never include tool arguments or secrets")
        } finally {
            MarsDiagLog.clearBufferForTesting()
            MarsDiagLog.dedupeWindowMillis = 60_000L
        }
    }

    @Test
    fun resolveModelKeyBackfillsOnlyForMatchingBaseUrl() {
        val config = config()
        val provider = ModelProviderPreset.CUSTOM
        val baseUrl = "https://custom.example.test/v1"
        config.save(
            EncryptedConfigStore.CloudSettings(
                provider = provider,
                baseUrl = baseUrl,
                model = "gpt-4o-mini",
                cascadeModel = "gpt-4o-mini",
                primaryModel = "gpt-4o-mini",
            ),
            newApiKey = "non-production-key-fixture",
        )
        val registry = registry(config)
        val missingKey = ProviderModelSettings(
            provider = provider,
            baseUrl = baseUrl,
            slowModel = "gpt-4o-mini",
            cascadeModel = "gpt-4o-mini",
            realtimeModel = "",
            apiKey = null,
            primaryModel = "gpt-4o-mini",
        )

        val resolved = registry.resolveModelKey(missingKey)
        assertEquals("non-production-key-fixture", resolved.apiKey)
        assertEquals(baseUrl, resolved.baseUrl)

        val differentHost = missingKey.copy(baseUrl = "https://other.example.test/v1")
        assertNull(registry.resolveModelKey(differentHost).apiKey)

        val explicit = missingKey.copy(apiKey = "explicit-user-key")
        assertEquals("explicit-user-key", registry.resolveModelKey(explicit).apiKey)
    }

    @Test
    fun saveModelPoolClearsRouterCooldowns() {
        val config = config()
        val registry = registry(config)
        val pool = config.loadModelPool()
        val profileId = ModelPoolProfile.DEFAULT_PROFILE_ID
        registry.modelPoolRouter.recordFailure(
            profileId,
            ModelRoleSlot.DEFAULT_CHAT,
            SocketTimeoutException("fixture network timeout"),
        )
        assertTrue(registry.modelPoolRouter.isInCooldown(profileId))

        val saved = registry.saveModelPool(pool)

        assertFalse(registry.modelPoolRouter.isInCooldown(profileId))
        assertEquals(profileId, saved.defaultPrimaryProfile()?.profileId)
        assertTrue(config.loadModelPool().profiles.isNotEmpty())
    }

    @Test
    fun agyAcpSettingsPersistReadReleaseAndResetFlow() {
        val config = config()
        val registry = registry(config)
        assertFalse(registry.loadAgyAcp().enabled)
        assertFalse(registry.stopCurrentAgyAcpTurn())

        val enabled = AgyAcpBridgeSettings.create(
            "https://bridge.example.test/",
            "fixture-acp-secret",
            enabled = true,
            model = "gemini-4-neon",
        )
        registry.saveAgyAcp(enabled)
        val loaded = registry.loadAgyAcp()
        assertTrue(loaded.enabled)
        assertTrue(loaded.configured)
        assertTrue(loaded.sameConfiguration(enabled))
        assertTrue(config.loadAgyAcp().sameConfiguration(enabled))

        registry.releaseAgyAcpChat()
        assertTrue(registry.loadAgyAcp().enabled, "releasing the chat client must not erase persisted settings")
        assertFalse(registry.submitManualAgyAcp("hello", "session-without-active-chat"))

        val disabled = AgyAcpBridgeSettings.create(
            "https://bridge.example.test/",
            "fixture-acp-secret",
            enabled = false,
            model = "gemini-4-neon",
        )
        assertTrue(RuntimeServiceRules.shouldReleaseAgyAcpChat(loaded, disabled))
        registry.saveAgyAcp(disabled)
        assertFalse(registry.loadAgyAcp().enabled)
        registry.releaseAgyAcpChat()

        registry.saveAgyAcp(AgyAcpBridgeSettings.DEFAULT)
        assertFalse(registry.loadAgyAcp().configured)
        assertFalse(RuntimeServiceRules.shouldReleaseAgyAcpChat(loaded, loaded))
    }

    @Test
    fun semanticRouterAuditRecordCoversSessionBoundaryAndTruncation() {
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        val longDetail = "session_id=$uuid " + "x".repeat(300)
        val cancelled = RuntimeServiceRules.semanticRouterErrorAudit(
            code = "SEMANTIC_ROUTER_CANCELLED",
            detail = longDetail,
            nowMs = 1_234L,
            packageName = "org.example.app",
        )
        assertEquals(uuid, cancelled.record.sessionId)
        assertEquals("CANCELLED", cancelled.sessionStatus)
        assertEquals("org.example.app", cancelled.record.packageName)
        assertEquals("SEMANTIC_ROUTER_ERROR", cancelled.record.gate1Status)
        assertTrue(cancelled.record.detail!!.startsWith("SEMANTIC_ROUTER_CANCELLED · "))
        assertEquals("SEMANTIC_ROUTER_CANCELLED".length + 3 + 160, cancelled.record.detail!!.length)

        val failed = RuntimeServiceRules.semanticRouterErrorAudit(
            code = "SEMANTIC_ROUTER_TIMEOUT",
            detail = "no session token here",
            nowMs = 2_000L,
            packageName = "org.example.app",
        )
        assertEquals("semantic-router-2000", failed.record.sessionId)
        assertEquals("FAILED", failed.sessionStatus)
        assertEquals(0, failed.record.rawBytes)
        assertTrue(failed.record.slowBrainCalled)
        assertEquals(1, failed.record.step)
    }

    @Test
    fun registrySchedulesSemanticRouterAuditWriteOnUiDbExecutor() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val audit = AuditLogStore(sqlite)
            val owner = RuntimeExecutorOwner()
            val registry = registry(
                config = config(),
                owner = owner,
                auditProvider = { audit },
                storeOverride = sqlite,
            )
            try {
                val uuid = "123e4567-e89b-12d3-a456-426614174001"
                registry.recordSemanticRouterErrorAudit("SEMANTIC_ROUTER_CANCELLED", "session_id=$uuid detail")
                val deadline = System.currentTimeMillis() + 2_000L
                var records = emptyList<AuditLogStore.Record>()
                while (System.currentTimeMillis() < deadline) {
                    records = audit.listRecent(10)
                    if (records.isNotEmpty()) break
                    Thread.sleep(10L)
                }
                assertEquals(1, records.size)
                assertEquals(uuid, records.single().sessionId)
                assertEquals("SEMANTIC_ROUTER_ERROR", records.single().gate1Status)
            } finally {
                owner.shutdownAllExecutorsIfCreated()
            }
        }
    }
}
