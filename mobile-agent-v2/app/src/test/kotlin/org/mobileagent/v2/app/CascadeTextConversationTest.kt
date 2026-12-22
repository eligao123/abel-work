package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.location.UserLocationProvider
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import org.mobileagent.v2.app.terminal.RemoteMarsNodeHttpException
import org.mobileagent.v2.app.voice.CascadeTextConversation
import org.mobileagent.v2.spi.Clock
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.crypto.KeyGenerator

class CascadeTextConversationTest {
    @Test
    fun auditedTimeoutReturnsSpecificMessageAndDiagnosticsDoNotExposeCredentials() {
        val apiKey = "fixture-api-key-secret"
        val sharedKey = "fixture-shared-key-secret"
        val authorization = "fixture-authorization-secret"
        val config = configStore().apply {
            save(EncryptedConfigStore.CloudSettings(), newApiKey = apiKey)
            saveAuditedNodeConfig(load().copy(auditedNodeBearerToken = sharedKey))
        }
        val clock = object : Clock { override fun monotonicNanos() = 1_000_000_000L }
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        MarsDiagLog.clearBufferForTesting()
        val conversation = CascadeTextConversation(
            clock, config, bus, userLocationProvider = UserLocationProvider { null }, onHandoff = {},
            createBrain = { endpoint, model, key, brainClock, effort, killed, usage ->
                HttpsCloudSlowBrain(endpoint, model, key, brainClock,
                    connectionFactory = { throw SocketTimeoutException("apiKey=$apiKey shared_key=$sharedKey Authorization: Bearer $authorization") },
                    reasoningEffort = effort, emergencyKilled = killed, onUsageSnapshot = usage)
            },
        )
        val reply = conversation.reply(
            taskId = "test", utterance = "查一下", isCurrentTurn = { true },
            auditedTurn = AuditedNodeChatTurn(listOf(sharedKey), { true }) { false },
        )

        assertEquals("云端文本回复超时，请重试。", reply.text)
        val log = MarsDiagLog.recentEntries().last { it.tag == "CascadeConversation" }.message
        assertTrue("stage=AUDITED_TURN" in log)
        assertTrue("errorType=SocketTimeoutException" in log)
        assertTrue("durationMs=0" in log)
        assertFalse(listOf(apiKey, sharedKey, authorization, "Authorization: Bearer").any { it in reply.text || it in log })
    }

    @Test
    fun connectFailureShowsCloudServiceUnreachableMessageInsteadOfAuditedNodeCopy() {
        assertEquals(
            "无法连接云端模型服务，请检查网络或服务地址。",
            failureMessageFor { throw ConnectException("Connection refused") },
        )
        assertEquals(
            "无法连接云端模型服务，请检查网络或服务地址。",
            failureMessageFor { throw UnknownHostException("api.example.test") },
        )
    }

    @Test
    fun remoteAuditedNodeFailureKeepsAuditedNodeMessage() {
        val config = configStore().apply {
            save(EncryptedConfigStore.CloudSettings(), newApiKey = "fixture-api-key")
            saveAuditedNodeConfig(load().copy(auditedNodeBearerToken = "fixture-shared-key"))
        }
        val clock = object : Clock { override fun monotonicNanos() = 1_000_000_000L }
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        val conversation = CascadeTextConversation(
            clock, config, bus, userLocationProvider = UserLocationProvider { null }, onHandoff = {},
            createBrain = { _, _, _, _, _, _, _ -> throw RemoteMarsNodeHttpException("node down") },
        )
        val reply = conversation.reply(
            taskId = "test", utterance = "查一下", isCurrentTurn = { true },
            auditedTurn = AuditedNodeChatTurn(listOf("fixture-shared-key"), { true }) { false },
        )
        assertTrue(reply.failed)
        assertEquals("远端受审节点暂不可达，请检查宿主机服务与连接状态。", reply.text)
    }

    private fun failureMessageFor(failure: () -> Nothing): String {
        val config = configStore().apply { save(EncryptedConfigStore.CloudSettings(), newApiKey = "fixture-api-key") }
        val clock = object : Clock { override fun monotonicNanos() = 1_000_000_000L }
        val bus = EmergencyStopBus { clock.monotonicNanos() }
        val conversation = CascadeTextConversation(
            clock, config, bus, userLocationProvider = UserLocationProvider { null }, onHandoff = {},
            createBrain = { _, _, _, _, _, _, _ -> failure() },
        )
        val reply = conversation.reply(taskId = "test", utterance = "你好", isCurrentTurn = { true })
        assertTrue(reply.failed)
        return reply.text
    }

    private fun configStore(): EncryptedConfigStore {
        var storedBytes: ByteArray? = null
        val storage = object : EncryptedConfigStore.Storage {
            override fun read(): ByteArray? = storedBytes?.copyOf()
            override fun write(bytes: ByteArray) { storedBytes = bytes.copyOf() }
            override fun delete() { storedBytes = null }
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        return EncryptedConfigStore(storage) { key }
    }
}
