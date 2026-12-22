package org.mobileagent.v2.app.orchestration

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.ProtocolAttempts
import org.mobileagent.v2.app.SemanticCloudBackend
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolFailureKind
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class Wave3SemanticRoutingTest {
    private class FixedClock(var now: Long = 1_000_000_000L) : Clock {
        override fun monotonicNanos(): Long = now
    }

    private fun settings(reasoningEffort: org.mobileagent.v2.app.ReasoningEffort = org.mobileagent.v2.app.ReasoningEffort.HIGH) =
        EncryptedConfigStore.CloudSettings(
            baseUrl = "https://router.test/v1",
            model = "primary-model",
            cascadeModel = "router-model",
            apiKey = "sk-router-secret-key-123456",
            reasoningEffort = reasoningEffort,
        )

    private fun routeFailure(
        backend: SlowBrainBackend,
        pool: ModelPoolConfig? = null,
        captured: AtomicReference<Pair<String, String>?> = AtomicReference(null),
        utterance: String = "不要把这段用户原文写进诊断",
    ): SemanticRoutingOutcome.Refused {
        val router = CloudSemanticIntentRouter(
            taskId = "wave3-route",
            clock = FixedClock(),
            settingsProvider = { settings() },
            contextProvider = { SemanticRouteContext() },
            modelPoolProvider = pool?.let { { it } },
            transientRetryDelayMs = 1L,
            onRouterError = { code, detail -> captured.set(code to detail) },
            backendFactory = { _, _, _ -> backend },
        )
        return router.route(utterance) { true } as SemanticRoutingOutcome.Refused
    }

    @Test
    fun `conversation model call accepts outer timeout budget and caps it at sixty seconds`() {
        val clock = FixedClock(100_000L)
        var seenDeadline = 0L
        val backend = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenDeadline = deadlineNanos
                throw RefusedResponseWithUsageException(TokenUsage(1, 1), "PROTOCOL_ERROR: INVALID_JSON")
            }
        }

        assertThrows(RefusedResponseWithUsageException::class.java) {
            invokeConversationModel("turn", clock, "你好", backend)
        }
        assertEquals(clock.now + TimeUnit.SECONDS.toNanos(30), seenDeadline)

        assertThrows(RefusedResponseWithUsageException::class.java) {
            invokeConversationModel("turn", clock, "你好", backend, timeoutSeconds = 45)
        }
        assertEquals(clock.now + TimeUnit.SECONDS.toNanos(45), seenDeadline)

        assertThrows(RefusedResponseWithUsageException::class.java) {
            invokeConversationModel("turn", clock, "你好", backend, timeoutSeconds = 120)
        }
        assertEquals(clock.now + TimeUnit.SECONDS.toNanos(60), seenDeadline)
    }

    @Test
    fun `semantic router aligns outer deadline with fast router slot timeout budget`() {
        for ((slotTimeout, expectedSeconds) in listOf(45 to 45L, 120 to 60L, 10 to 10L)) {
            val clock = FixedClock(5_000_000L)
            val profile = ModelPoolProfile(
                profileId = "fast-router-profile",
                displayName = "极速路由",
                baseUrl = "https://router.test/v1",
                model = "fast-model",
                apiKey = "sk-fast-router-key",
                timeoutSeconds = slotTimeout,
            )
            val pool = ModelPoolConfig(
                profiles = listOf(profile),
                slotBindings = mapOf(ModelRoleSlot.FAST_ROUTER to listOf(profile.profileId)),
            )
            var seenDeadline = 0L
            val router = CloudSemanticIntentRouter(
                taskId = "slot-timeout",
                clock = clock,
                settingsProvider = { settings() },
                contextProvider = { SemanticRouteContext() },
                modelPoolProvider = { pool },
                backendFactory = { _, _, _ ->
                    object : SlowBrainBackend {
                        override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                            seenDeadline = deadlineNanos
                            return SemanticRouteResponse.encode(
                                SemanticRouteResult(OrchestrationRoute.CHAT, "好的", usage = TokenUsage(1, 1)),
                                surface,
                                deadlineNanos,
                            )
                        }
                    }
                },
            )
            // backendFactory bypasses the pool, but the outer conversation deadline still follows FAST_ROUTER timeout.
            val outcome = router.route("你好") { true }
            assertTrue(outcome is SemanticRoutingOutcome.Routed)
            assertEquals(clock.now + TimeUnit.SECONDS.toNanos(expectedSeconds), seenDeadline, "timeout=$slotTimeout")
        }
    }

    @Test
    fun `semantic router classifies failures precisely without leaking secrets or user text`() {
        data class Case(val error: Throwable, val code: String, val message: String)

        val userUtterance = "这是我的私密提问 SECRET-USER-TEXT"
        val cases = listOf(
            Case(ConnectException("connect failed"), "SEMANTIC_ROUTER_NETWORK", "无法连接云端模型服务，请检查网络或服务地址。"),
            Case(UnknownHostException("unknown host"), "SEMANTIC_ROUTER_NETWORK", "无法连接云端模型服务，请检查网络或服务地址。"),
            Case(NoRouteToHostException("no route"), "SEMANTIC_ROUTER_NETWORK", "无法连接云端模型服务，请检查网络或服务地址。"),
            Case(IllegalStateException("cloud request failed with HTTP 401"), "SEMANTIC_ROUTER_AUTH", "云端模型鉴权失败，请检查 API Key 或服务商配置。"),
            Case(IllegalStateException("cloud request failed with HTTP 403"), "SEMANTIC_ROUTER_AUTH", "云端模型鉴权失败，请检查 API Key 或服务商配置。"),
            Case(IllegalStateException("cloud request failed with HTTP 429"), "SEMANTIC_ROUTER_RATE_LIMIT", "云端服务请求过于频繁，请稍后重试。"),
            Case(IllegalStateException("cloud request failed with HTTP 502"), "SEMANTIC_ROUTER_UPSTREAM", "云端模型服务暂时波动，请稍后重试。"),
            Case(IllegalStateException("cloud request failed with HTTP 503"), "SEMANTIC_ROUTER_UPSTREAM", "云端模型服务暂时波动，请稍后重试。"),
            Case(
                ModelPoolExhaustedException(ModelRoleSlot.FAST_ROUTER, ModelPoolFailureKind.SERVER_ERROR_5XX, "冷却期"),
                "SEMANTIC_ROUTER_UPSTREAM",
                "云端模型服务暂时波动，请稍后重试。",
            ),
            Case(IOException("Proxy unreachable"), "SEMANTIC_ROUTER_UNAVAILABLE", "语义路由暂不可用，请稍后再试。"),
        )
        for (case in cases) {
            val captured = AtomicReference<Pair<String, String>?>(null)
            val backend = object : SlowBrainBackend {
                override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse =
                    throw case.error
            }
            val refused = routeFailure(backend, captured = captured, utterance = userUtterance)
            assertEquals(case.code, refused.reasonCode, case.error.toString())
            assertEquals(case.message, refused.message, case.error.toString())
            assertEquals(case.code, captured.get()?.first)
            assertFalse(userUtterance in captured.get()?.second.orEmpty())
        }
    }

    @Test
    fun `wire semantic backend failure diagnostic keeps sanitized error class and http status`() {
        val secret = "sk-wire-secret-DO-NOT-LOG-123456"
        val userUtterance = "这是一段不应出现在诊断里的用户原文"
        val captured = AtomicReference<Pair<String, String>?>(null)
        val backend = object : SemanticCloudBackend {
            override fun invokeSemantic(
                surface: ObservedSurface,
                prompt: String,
                deadlineNanos: Long,
                attempts: ProtocolAttempts,
                correctionField: String?,
                diagnosticSessionId: UUID?,
            ): BrainResponse {
                throw IllegalStateException("cloud request failed with HTTP 503 Authorization: Bearer $secret")
            }
        }
        val refused = routeFailure(backend, captured = captured, utterance = userUtterance)
        assertEquals("SEMANTIC_ROUTER_UPSTREAM", refused.reasonCode)
        assertEquals("云端模型服务暂时波动，请稍后重试。", refused.message)
        val detail = captured.get()?.second.orEmpty()
        assertTrue("errorClass=IllegalStateException" in detail, detail)
        assertTrue("httpStatus=503" in detail, detail)
        assertFalse(secret in detail)
        assertFalse(userUtterance in detail)
        assertFalse("Authorization" in detail)
    }

    @Test
    fun `plain text conversation intent covers common questions and rejects actions purchases and live data`() {
        val positives = listOf(
            "推荐三本硬科幻小说并简述理由",
            "分析一下这个方案的优缺点",
            "对比一下 TCP 和 UDP",
            "帮我想一个周报标题",
            "列一个学习计划",
            "怎么提高睡眠质量",
            "如何学习 Rust",
            "请问光合作用是什么",
            "有没有建议的入门书单",
            "这个方案可行吗",
            "给我翻译一下：打开相机",
            "转账有什么风险？",
        )
        for (input in positives) {
            assertTrue(TextConversationIntent.matches(input), input)
        }

        val negatives = listOf(
            "帮我打开美团",
            "打开微信",
            "帮我发消息给妈妈",
            "拨打张三电话",
            "设个闹钟",
            "导航到公司",
            "帮我点外卖",
            "帮我买票",
            "查订单",
            "北京今天天气怎么样",
            "帮我搜一下北京天气",
            "这弹窗能点吗",
            "帮我写一个量化脚本",
            "本地量化策略调优",
            "/plan 做一个项目",
            "这个能处理一下吗",
            "帮我比较一下美团和淘宝谁更便宜",
            "帮我付款",
        )
        for (input in negatives) {
            assertFalse(TextConversationIntent.matches(input), input)
        }
    }

    @Test
    fun `strict read-only fallback guard accepts pure chat and rejects action cues`() {
        assertTrue(TextConversationIntent.isReadOnlyFallbackSafe("这个能处理一下吗"))
        assertTrue(TextConversationIntent.isReadOnlyFallbackSafe("帮我比较一下美团和淘宝谁更便宜"))
        assertFalse(TextConversationIntent.isReadOnlyFallbackSafe("帮我打开美团"))
        assertFalse(TextConversationIntent.isReadOnlyFallbackSafe("帮我点外卖"))
        assertFalse(TextConversationIntent.isReadOnlyFallbackSafe("帮我搜一下北京天气"))
        assertFalse(TextConversationIntent.isReadOnlyFallbackSafe("我想把这个打开"))
        assertFalse(TextConversationIntent.isReadOnlyFallbackSafe("帮我付款"))
    }
}