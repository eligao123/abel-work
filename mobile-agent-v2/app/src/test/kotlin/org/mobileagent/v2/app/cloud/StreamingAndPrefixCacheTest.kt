package org.mobileagent.v2.app.cloud

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.CloudSlowBrainProtocol
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.HttpsCloudSlowBrain
import org.mobileagent.v2.app.ProtocolChannel
import org.mobileagent.v2.app.StreamingChatRequest
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.URL
import java.security.Principal
import java.net.SocketTimeoutException
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLPeerUnverifiedException

class StreamingAndPrefixCacheTest {
    @Test
    fun stablePrefixSurvivesChangingStepContextAndCorrection() {
        val governor = PromptPrefixCacheGovernor("session-1", "model-a")
        val prompts = listOf(
            "FAST_BRAIN_CAPABILITIES tap\nDEVICE_ENV locale=en\nINSTALLED_APPS\nMaps\nTASK_GOAL\nBuy tea\nTASK_PLAN\nstep one\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_a>one</SURFACE_DATA_a>",
            "FAST_BRAIN_CAPABILITIES tap\nDEVICE_ENV locale=en\nINSTALLED_APPS\nMaps\nTASK_GOAL\nBuy tea\nTASK_PLAN\nstep one\nRECENT_ACTION_HISTORY\nSURFACE_META package=other steps_left=2 tokens_used=90\n<SURFACE_DATA_b>two</SURFACE_DATA_b>",
            "FAST_BRAIN_CAPABILITIES tap\nDEVICE_ENV locale=en\nINSTALLED_APPS\nMaps\nTASK_GOAL\nBuy tea\nTASK_PLAN\nstep one\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_c>three</SURFACE_DATA_c>\nACTION_JSON_CORRECTION",
        )
        val prefixes = prompts.map { governor.splitMode1Prompt(it).stablePrefix }
        assertEquals(1, prefixes.distinct().size)
        assertTrue(governor.splitMode1Prompt(prompts.last()).dynamicTail.endsWith("ACTION_JSON_CORRECTION"))
        val embeddedHeader = PromptPrefixCacheGovernor("session-header", "model")
            .splitMode1Prompt("TASK_GOAL\nBuy tea\nRECENT_ACTION_HISTORY\n${org.mobileagent.v2.app.CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER}<SURFACE_DATA_x>screen</SURFACE_DATA_x>")
        assertFalse(embeddedHeader.stablePrefix.contains(org.mobileagent.v2.app.CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER))
        assertFalse(embeddedHeader.dynamicTail.contains(org.mobileagent.v2.app.CloudSlowBrainProtocol.ACTION_JSON_CORRECTION_HEADER))
        assertTrue(embeddedHeader.dynamicTail.endsWith(org.mobileagent.v2.app.CloudSlowBrainProtocol.ACTION_JSON_CORRECTION))
    }

    @Test
    fun lessonMemoryNeverEntersStablePrefix() {
        val governor = PromptPrefixCacheGovernor("session-lesson", "model-a")
        val withoutLesson = "FAST_BRAIN_CAPABILITIES tap\nDEVICE_ENV locale=zh-CN\nTASK_GOAL\nBuy coffee\nRECENT_ACTION_HISTORY\n(none)\n<SURFACE_DATA_a>one</SURFACE_DATA_a>"
        val withLesson = "FAST_BRAIN_CAPABILITIES tap\nDEVICE_ENV locale=zh-CN\nTASK_GOAL\nBuy coffee\nLESSON_MEMORY (trusted local recovery hints):\n- retry safely\nRECENT_ACTION_HISTORY\n(none)\n<SURFACE_DATA_b>two</SURFACE_DATA_b>"
        assertEquals(
            governor.splitMode1Prompt(withoutLesson).stablePrefix,
            governor.splitMode1Prompt(withLesson).stablePrefix,
        )
        assertFalse(governor.splitMode1Prompt(withLesson).stablePrefix.contains("LESSON_MEMORY"))
        assertTrue(governor.splitMode1Prompt(withLesson).dynamicTail.contains("LESSON_MEMORY"))
    }

    @Test
    fun canonicalEncodingSortsMapsAndKeepsListOrder() {
        val first = linkedMapOf<String, Any?>("z" to 1, "a" to linkedMapOf("y" to 2, "b" to 3), "tools" to listOf("second", "first"))
        val second = linkedMapOf<String, Any?>("tools" to listOf("second", "first"), "a" to linkedMapOf("b" to 3, "y" to 2), "z" to 1)
        assertEquals(CanonicalJsonSerializer.encode(first), CanonicalJsonSerializer.encode(second))
    }

    @Test
    fun historyCompactsOnceAtEpochBoundaryAndKeepsStaticPrefix() {
        val governor = PromptPrefixCacheGovernor("session-2", "model-b", epochCompactionThresholdTokens = 1, maxEpochTurns = 8)
        val prompt = "TASK_GOAL\nGoal\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_x>screen</SURFACE_DATA_x>"
        val initial = governor.buildMessages("static rules", prompt)[1]["content"]
        governor.recordCompletedTurn("brief result", "done")
        assertEquals(1, governor.epoch)
        val next = governor.buildMessages("static rules", prompt)
        assertEquals(initial, next[1]["content"])
        assertTrue(next.any { (it["content"] as? String)?.startsWith("EPOCH_CHECKPOINT epoch=1") == true })
        assertEquals(1, governor.epoch)
    }

    @Test
    fun changedStablePrefixDropsHistoryAndCheckpointFromThePreviousPrefix() {
        val governor = PromptPrefixCacheGovernor("session-prefix-change", "model", epochCompactionThresholdTokens = 1)
        val first = "DEVICE_ENV locale=en\nTASK_GOAL\nGoal\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_a>screen</SURFACE_DATA_a>"
        governor.buildMessages("rules", first)
        governor.recordCompletedTurn("old prefix result", "completed")
        assertTrue(governor.buildMessages("rules", first).any { (it["content"] as? String)?.contains("old prefix result") == true })

        val changed = first.replace("locale=en", "locale=zh-CN")
        val messages = governor.buildMessages("rules", changed)
        assertEquals("DEVICE_ENV locale=zh-CN\nTASK_GOAL\nGoal\n", messages[1]["content"])
        assertFalse(messages.any { (it["content"] as? String)?.contains("old prefix result") == true })
        assertFalse(messages.any { (it["content"] as? String)?.startsWith("EPOCH_CHECKPOINT") == true })
    }

    @Test
    fun completedTurnHistorySkipsEmptySummariesAndRepeatedTurns() {
        val governor = PromptPrefixCacheGovernor("session-history-filter", "model")
        val prompt = "TASK_GOAL\nGoal\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_x>screen</SURFACE_DATA_x>"
        governor.buildMessages("rules", prompt)
        governor.recordCompletedTurn("  ", "completed")
        governor.recordCompletedTurn("useful result", "completed")
        governor.recordCompletedTurn("useful result", "completed")

        val messages = governor.buildMessages("rules", prompt)
        assertEquals(1, messages.count { it["role"] == "assistant" && it["content"] == "useful result" })
    }

    @Test
    fun sseAssemblesUtf8ToolCallsAndTrailingUsage() {
        val events = listOf(
            "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_\",\"type\":\"function\",\"function\":{\"name\":\"tap\",\"arguments\":\"{\\\"x\\\":\"}}]}}]}\n\n",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"1\",\"function\":{\"arguments\":\"1}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n",
            "data: {\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":3,\"prompt_tokens_details\":{\"cached_tokens\":7}}}\n\n",
            "data: [DONE]\n\n",
        ).joinToString("").toByteArray(Charsets.UTF_8)
        var callbacks = 0
        val stream = StreamingChatRequest("{}", onTextDelta = {}, onFirstDelta = { callbacks++ })
        val result = stream.readAutoDetect(ChunkedInputStream(events, 1), "text/event-stream", { 200L }, 100L) { error("fallback not expected") }
        val envelope = StrictJsonCodec().parseObject(result.rawJson)
        val message = ((envelope["choices"] as List<*>).first() as Map<*, *>)["message"] as Map<*, *>
        assertEquals("你", message["content"])
        assertEquals(1, callbacks)
        assertEquals(true, result.usedSse)
        assertEquals(7, TokenUsageSnapshot.fromProvider(envelope["usage"])?.cachedTokens)
        val alias = TokenUsageSnapshot.fromProvider(mapOf("prompt_tokens" to 10, "completion_tokens" to 1, "cache_read_input_tokens" to 4))
        assertEquals(4, alias?.cachedTokens)
        assertEquals("{\"x\":1}", (((message["tool_calls"] as List<*>).first() as Map<*, *>)["function"] as Map<*, *>)["arguments"])
    }

    @Test
    fun taskSessionKeepsSystemAndFrozenPrefixBytesStableAcrossMode1Steps() {
        EndpointCapabilityCache.clearForTesting()
        val requests = mutableListOf<FakeHttpsURLConnection>()
        val base = HttpsCloudSlowBrain("https://provider.test/v1", "model", "fixture", connectionFactory = { url ->
            FakeHttpsURLConnection(url, successResponse()).also(requests::add)
        })
        val brain = base.withTaskSession("session-stable", EmergencyStopBus())
        val prompts = listOf(
            mode1Prompt("one", "com.example.one", 3, 10),
            mode1Prompt("two", "com.example.two", 2, 120),
            mode1Prompt("three", "com.example.three", 1, 240),
        )
        prompts.forEachIndexed { index, prompt -> brain.invoke(surface(index, "com.example.$index"), prompt, System.nanoTime() + 10_000_000_000L) }
        assertEquals(3, requests.size)

        val stableMessages = requests.mapIndexed { index, connection ->
            val fields = StrictJsonCodec().parseObject(connection.requestBody.toString(Charsets.UTF_8))
            val messages = fields["messages"] as List<*>
            assertEquals(if (index == 0) 2 else 2 + index * 2, messages.size)
            assertEquals("system", (messages[0] as Map<*, *>)["role"])
            assertEquals("user", (messages[1] as Map<*, *>)["role"])
            assertTrue(fields["prompt_cache_key"] is String)
            val cacheKey = fields["prompt_cache_key"] as String
            assertTrue(cacheKey.startsWith("mars_"))
            assertFalse(listOf("com.example", "SURFACE_DATA", "packageName", "steps_left").any(cacheKey::contains))
            val userContent = (messages[1] as Map<*, *>)["content"] as String
            val prefixPart = if (index == 0) {
                val markerIdx = userContent.indexOf("TASK_PLAN\n")
                assertTrue(markerIdx > 0)
                userContent.substring(0, markerIdx).trimEnd('\n')
            } else {
                // Multi-turn mode keeps messages[1] strictly equal to the immutable stablePrefix.
                assertFalse("TASK_PLAN\n" in userContent)
                assertFalse("SURFACE_DATA" in userContent)
                userContent.trimEnd('\n')
            }
            listOf(
                CanonicalJsonSerializer.encode(messages[0]).encodeToByteArray(),
                prefixPart.encodeToByteArray(),
            )
        }
        assertArrayEquals(stableMessages[0][0], stableMessages[1][0])
        assertArrayEquals(stableMessages[1][0], stableMessages[2][0])
        assertArrayEquals(stableMessages[0][1], stableMessages[1][1])
        assertArrayEquals(stableMessages[1][1], stableMessages[2][1])
        val cacheKeys = requests.map { connection ->
            StrictJsonCodec().parseObject(connection.requestBody.toString(Charsets.UTF_8))["prompt_cache_key"]
        }
        assertEquals(1, cacheKeys.distinct().size)
        val lastMessages = StrictJsonCodec().parseObject(requests.last().requestBody.toString(Charsets.UTF_8))["messages"] as List<*>
        val system = (lastMessages.first() as Map<*, *>)["content"] as String
        val stable = (lastMessages[1] as Map<*, *>)["content"] as String
        val dynamic = (lastMessages.last() as Map<*, *>)["content"] as String
        assertTrue(system.contains(PromptPrefixCacheGovernor.STATIC_CACHE_ANCHOR))
        assertTrue(CloudSlowBrainProtocol.estimateInputTokens(system + "\n" + stable) >= 1024)
        assertFalse("steps_left" in system || "com.example" in system)
        assertFalse("steps_left" in stable || "com.example" in stable)
        assertTrue("steps_left" in dynamic && "SURFACE_DATA" in dynamic)
        assertEquals("assistant", (lastMessages[2] as Map<*, *>)["role"])
        assertTrue(((lastMessages[2] as Map<*, *>)["content"] as String).startsWith("step=1 "))
    }

    @Test
    fun staticCacheAnchorGuidesMinOrderAndInStoreSearchWithStableTwoMessagePrefix() {
        val anchor = PromptPrefixCacheGovernor.STATIC_CACHE_ANCHOR
        assertTrue("skip stores whose min_order exceeds the target item price" in anchor)
        assertTrue("do not add a single item priced below the store footer min_order" in anchor)
        assertTrue("use in-store search instead of browsing multiple categories" in anchor)

        val governor = PromptPrefixCacheGovernor("session-min-order", "gpt-6.2-sol", CacheProtocolDialect.OPENAI_COMPATIBLE)
        val p1 = mode1Prompt("ui-1", "com.sankuai.meituan", 30, 100)
        val p2 = mode1Prompt("ui-2", "com.sankuai.meituan", 29, 250)
        val w1 = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(mapOf("model" to "gpt-6.2-sol", "messages" to governor.buildMessages("rules", p1)), EndpointCacheCapabilities(), true),
        )["messages"] as List<*>
        val w2 = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(mapOf("model" to "gpt-6.2-sol", "messages" to governor.buildMessages("rules", p2)), EndpointCacheCapabilities(), true),
        )["messages"] as List<*>
        assertEquals(2, w1.size)
        assertEquals(2, w2.size)
        assertEquals((w1[0] as Map<*, *>)["content"], (w2[0] as Map<*, *>)["content"])
        val u1 = ((w1[1] as Map<*, *>)["content"] as String).substringBefore("TASK_PLAN\n")
        val u2 = ((w2[1] as Map<*, *>)["content"] as String).substringBefore("TASK_PLAN\n")
        assertEquals(u1, u2)
    }

    @Test
    fun alwaysOnScreenshotsKeepTwoMessageTextPrefixIdenticalAndIncludeGuidance() {
        assertTrue("When a screenshot is attached, use it together with SURFACE_DATA" in PromptPrefixCacheGovernor.STATIC_CACHE_ANCHOR)
        val governor = PromptPrefixCacheGovernor("session-mm", "gpt-6.2-sol", CacheProtocolDialect.OPENAI_COMPATIBLE)
        val img1 = org.mobileagent.v2.app.chat.ChatAttachment.Image("s1.jpg", byteArrayOf(1, 2, 3), byteArrayOf())
        val img2 = org.mobileagent.v2.app.chat.ChatAttachment.Image("s2.jpg", byteArrayOf(4, 5, 6, 7), byteArrayOf())
        val w1 = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(
                mapOf("model" to "gpt-6.2-sol", "messages" to governor.buildMessages("rules", mode1Prompt("ui-1", "com.sankuai.meituan", 30, 100), img1)),
                EndpointCacheCapabilities(),
                true,
            ),
        )["messages"] as List<*>
        val w2 = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(
                mapOf("model" to "gpt-6.2-sol", "messages" to governor.buildMessages("rules", mode1Prompt("ui-2", "com.sankuai.meituan", 29, 250), img2)),
                EndpointCacheCapabilities(),
                true,
            ),
        )["messages"] as List<*>
        assertEquals(2, w1.size)
        assertEquals(2, w2.size)
        assertEquals((w1[0] as Map<*, *>)["content"], (w2[0] as Map<*, *>)["content"])
        val t1 = (((w1[1] as Map<*, *>)["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        val t2 = (((w2[1] as Map<*, *>)["content"] as List<*>)[0] as Map<*, *>)["text"] as String
        assertEquals(t1.substringBefore("TASK_PLAN\n"), t2.substringBefore("TASK_PLAN\n"))
        assertTrue(t1.substringBefore("TASK_PLAN\n").isNotBlank())
    }

    @Test
    fun mode1StreamMetricsIncludeStableZeroPiiCacheDiagnostics() {
        EndpointCapabilityCache.clearForTesting()
        val capturedLogs = mutableListOf<String>()
        val prevSink = MarsDiagLog.sinkForTesting
        MarsDiagLog.sinkForTesting = { _, line -> if ("event=LLM_STREAM_METRICS" in line) capturedLogs += line }
        try {
            val base = HttpsCloudSlowBrain("https://provider.test/v1", "model", "fixture", connectionFactory = { url ->
                FakeHttpsURLConnection(url, successResponse())
            })
            val brain = base.withTaskSession("session-diag", EmergencyStopBus())
            brain.invoke(surface(1, "com.example.one"), mode1Prompt("secret_alpha", "com.example.one", 3, 10), System.nanoTime() + 10_000_000_000L)
            brain.invoke(surface(2, "com.example.two"), mode1Prompt("secret_beta", "com.example.two", 2, 120), System.nanoTime() + 10_000_000_000L)
        } finally {
            MarsDiagLog.sinkForTesting = prevSink
        }
        assertEquals(2, capturedLogs.size)
        val first = capturedLogs[0]
        val second = capturedLogs[1]
        assertTrue("msg_cnt=2" in first && "msg_cnt=4" in second)
        assertTrue("ck=1" in first && "ck=1" in second)
        assertTrue("usage_keys=" in first && "usage_keys=" in second)
        val sysSha1 = Regex("""sys_sha=([0-9a-f]{8})""").find(first)?.groupValues?.get(1)
        val sysSha2 = Regex("""sys_sha=([0-9a-f]{8})""").find(second)?.groupValues?.get(1)
        val preSha1 = Regex("""pre_sha=([0-9a-f]{8})""").find(first)?.groupValues?.get(1)
        val preSha2 = Regex("""pre_sha=([0-9a-f]{8})""").find(second)?.groupValues?.get(1)
        assertNotNull(sysSha1)
        assertNotNull(preSha1)
        assertEquals(sysSha1, sysSha2)
        assertEquals(preSha1, preSha2)
        assertFalse("secret_alpha" in first || "secret_beta" in second || "fixture" in first)
    }

    @Test
    fun mode1KeepsMaxTokensConstantAcrossHighToLowEffortOnNonThinkingModel() {
        EndpointCapabilityCache.clearForTesting()
        val requests = mutableListOf<FakeHttpsURLConnection>()
        val capturedLogs = mutableListOf<String>()
        val prevSink = MarsDiagLog.sinkForTesting
        MarsDiagLog.sinkForTesting = { _, line -> if ("event=LLM_STREAM_METRICS" in line) capturedLogs += line }
        try {
            val base = HttpsCloudSlowBrain("https://provider.test/v1", "gpt-6.2-sol", "fixture", connectionFactory = { url ->
                FakeHttpsURLConnection(url, successResponse()).also(requests::add)
            }).withTaskSession("session-mt", EmergencyStopBus())
            base.withReasoningEffort(org.mobileagent.v2.app.ReasoningEffort.HIGH)
                .invoke(surface(1, "com.example.one"), mode1Prompt("a", "com.example.one", 10, 0), System.nanoTime() + 10_000_000_000L)
            base.withReasoningEffort(org.mobileagent.v2.app.ReasoningEffort.LOW)
                .invoke(surface(2, "com.example.two"), mode1Prompt("b", "com.example.two", 9, 100), System.nanoTime() + 10_000_000_000L)
        } finally {
            MarsDiagLog.sinkForTesting = prevSink
        }
        assertEquals(2, requests.size)
        val mt1 = StrictJsonCodec().parseObject(requests[0].requestBody.toString(Charsets.UTF_8))["max_tokens"].toString()
        val mt2 = StrictJsonCodec().parseObject(requests[1].requestBody.toString(Charsets.UTF_8))["max_tokens"].toString()
        assertEquals("2048", mt1)
        assertEquals("2048", mt2)
        assertTrue(capturedLogs.all { "max_tok=2048" in it })
        val sysSha = capturedLogs.map { Regex("""sys_sha=([0-9a-f]{8})""").find(it)?.groupValues?.get(1) }
        val preSha = capturedLogs.map { Regex("""pre_sha=([0-9a-f]{8})""").find(it)?.groupValues?.get(1) }
        assertEquals(1, sysSha.distinct().size)
        assertEquals(1, preSha.distinct().size)
    }

    @Test
    fun openAiCoalescesAdjacentUserMessagesWithImageAttachment() {
        val governor = PromptPrefixCacheGovernor("session-img", "gpt-6.2-sol", CacheProtocolDialect.OPENAI_COMPATIBLE)
        val image = org.mobileagent.v2.app.chat.ChatAttachment.Image("snap.jpg", byteArrayOf(1, 2, 3), byteArrayOf())
        val prompt = "DEVICE_ENV locale=zh-CN\nTASK_GOAL\nOrder coffee\nTASK_PLAN\n[>] Search\n<SURFACE_DATA_x>ui</SURFACE_DATA_x>"
        val messages = governor.buildMessages("rules", prompt, image)
        assertEquals(3, messages.size)
        val encoded = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(mapOf("model" to "gpt-6.2-sol", "messages" to messages), EndpointCacheCapabilities(), true),
        )
        val wireMessages = encoded["messages"] as List<*>
        assertEquals(2, wireMessages.size)
        val roles = wireMessages.map { (it as Map<*, *>)["role"] }
        assertEquals(listOf("system", "user"), roles)
        val parts = (wireMessages[1] as Map<*, *>)["content"] as List<*>
        assertEquals(2, parts.size)
        val textPart = (parts[0] as Map<*, *>)["text"] as String
        assertTrue(textPart.startsWith("DEVICE_ENV locale=zh-CN\nTASK_GOAL\nOrder coffee\n"))
        assertTrue("TASK_PLAN\n[>] Search" in textPart)
        assertTrue("<SURFACE_DATA_x>ui</SURFACE_DATA_x>" in textPart)
        assertEquals("image_url", (parts[1] as Map<*, *>)["type"])
    }

    @Test
    fun installedAppsPrefixStaysIdenticalAcrossBudgetAndGuardrailChanges() {
        val apps = (1..120).map { "应用名称$it" }
        val dehydrated = org.mobileagent.v2.kernel.DehydrationFirewall.DehydratedSurface(
            nonce = "n1",
            payload = "<SURFACE_DATA_n1>ok</SURFACE_DATA_n1>",
            nodes = emptyList(),
        )
        val step1 = CloudSlowBrainProtocol.prompt(
            taskGoal = "买美式咖啡",
            actionHistory = emptyList(),
            dehydrated = dehydrated,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            fastBrainCapabilitySummary = "tap",
            deviceEnvironmentSummary = "locale=zh-CN region=CN",
            deviceInstalledApps = apps,
            guardrailHint = "steps_left=40 tokens_used=0/100000",
            remainingTokenBudget = 100_000L,
        )
        val step2 = CloudSlowBrainProtocol.prompt(
            taskGoal = "买美式咖啡",
            actionHistory = listOf("TAP n1"),
            dehydrated = dehydrated.copy(nonce = "n2", payload = "<SURFACE_DATA_n2>ok2</SURFACE_DATA_n2>"),
            packageName = "com.android.launcher",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            fastBrainCapabilitySummary = "tap",
            deviceEnvironmentSummary = "locale=zh-CN region=CN",
            deviceInstalledApps = apps,
            guardrailHint = "steps_left=2 tokens_used=95000/100000",
            remainingTokenBudget = 5_000L,
        )
        val gov = PromptPrefixCacheGovernor("s-apps", "gpt-6.2-sol")
        val p1 = gov.splitMode1Prompt(step1).stablePrefix
        val p2 = gov.splitMode1Prompt(step2).stablePrefix
        assertEquals(p1, p2)
    }

    @Test
    fun plainChatWithoutDeltaCallbackUsesSseAndFallsBackWhenStreamIsRejected() {
        EndpointCapabilityCache.clearForTesting()
        val sse = FakeHttpsURLConnection(
            URL("https://provider.test/v1/chat/completions"),
            "data: {\"choices\":[{\"delta\":{\"content\":\"流式回复\"},\"finish_reason\":\"stop\"}]}\n\n" +
                "data: {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15}}\n\n" +
                "data: [DONE]\n\n",
            mime = "text/event-stream; charset=utf-8",
        )
        val streamed = HttpsCloudSlowBrain(
            "https://provider.test/v1", "model", "fixture", connectionFactory = { sse },
        ).voiceConversationBackend().invoke(surface(1), "你好", System.nanoTime() + 10_000_000_000L)
        assertEquals("流式回复", streamed.summary)
        assertTrue("\"stream\":true" in sse.requestBody.toString(Charsets.UTF_8))
        assertTrue("\"stream_options\":{\"include_usage\":true}" in sse.requestBody.toString(Charsets.UTF_8))
        val streamMetric = MarsDiagLog.recentEntries().last { it.event == "LLM_STREAM_METRICS" }.message
        assertTrue("channel=chat" in streamMetric)
        assertTrue("streamed=true" in streamMetric && "fallback_non_stream=false" in streamMetric)
        assertFalse("ttft_ms=-1" in streamMetric)

        EndpointCapabilityCache.clearForTesting()
        val rejected = FakeHttpsURLConnection(
            URL("https://provider.test/v1/chat/completions"),
            """{"error":{"message":"Unsupported parameter: stream"}}""",
            status = 400,
        )
        val fallback = FakeHttpsURLConnection(
            URL("https://provider.test/v1/chat/completions"),
            """{"choices":[{"finish_reason":"stop","message":{"content":"非流式回退"}}],"usage":{"prompt_tokens":9,"completion_tokens":4,"total_tokens":13}}""",
        )
        val attempts = ArrayDeque(listOf(rejected, fallback))
        val plain = HttpsCloudSlowBrain(
            "https://provider.test/v1", "model", "fixture", connectionFactory = { attempts.removeFirst() },
        ).voiceConversationBackend().invoke(surface(2), "你好", System.nanoTime() + 10_000_000_000L)
        assertEquals("非流式回退", plain.summary)
        assertTrue(attempts.isEmpty())
        assertTrue("\"stream\":true" in rejected.requestBody.toString(Charsets.UTF_8))
        val fallbackBody = fallback.requestBody.toString(Charsets.UTF_8)
        assertFalse("\"stream\":true" in fallbackBody)
        assertFalse("stream_options" in fallbackBody)
        val fallbackMetric = MarsDiagLog.recentEntries().last { it.event == "LLM_STREAM_METRICS" }.message
        assertTrue("channel=chat" in fallbackMetric)
        assertTrue("streamed=false" in fallbackMetric && "fallback_non_stream=true" in fallbackMetric)
    }

    @Test
    fun anthropicBreakpointStaysOnFrozenPrefixAfterHistoryGrows() {
        val governor = PromptPrefixCacheGovernor("anthropic-breakpoint", "model", CacheProtocolDialect.ANTHROPIC_COMPATIBLE)
        val prompt = "DEVICE_ENV locale=en\nTASK_GOAL\nGoal\nRECENT_ACTION_HISTORY\n<SURFACE_DATA_a>screen</SURFACE_DATA_a>"
        val first = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(mapOf("model" to "m", "messages" to governor.buildMessages("rules", prompt)), EndpointCacheCapabilities(), true),
        )
        governor.recordCompletedTurn("turn result", "completed")
        val second = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(mapOf("model" to "m", "messages" to governor.buildMessages("rules", prompt)), EndpointCacheCapabilities(), true),
        )
        val firstMessages = second["messages"] as List<*>
        assertTrue("cache_control" in CanonicalJsonSerializer.encode(firstMessages[0]))
        assertFalse("cache_control" in CanonicalJsonSerializer.encode(firstMessages.last()))
        assertTrue(first["system"] is List<*>)
    }

    @Test
    fun unsupportedCacheExtensionsAreDowngradedAndRememberedPerEndpoint() {
        EndpointCapabilityCache.clearForTesting()
        val requests = mutableListOf<FakeHttpsURLConnection>()
        val base = HttpsCloudSlowBrain("https://provider.test/v1", "model", "fixture", connectionFactory = { url ->
            FakeHttpsURLConnection(url, if (requests.isEmpty()) "unsupported prompt_cache_key" else successResponse(), if (requests.isEmpty()) 400 else 200,
                if (requests.isEmpty()) "application/json" else "application/json").also(requests::add)
        })
        val brain = base.withTaskSession("cache-downgrade", EmergencyStopBus())
        brain.invoke(surface(1), mode1Prompt("a", "pkg.a", 3, 1), System.nanoTime() + 10_000_000_000L)
        brain.invoke(surface(2), mode1Prompt("b", "pkg.b", 2, 2), System.nanoTime() + 10_000_000_000L)
        assertEquals(3, requests.size)
        assertTrue("prompt_cache_key" in StrictJsonCodec().parseObject(requests[0].requestBody.toString(Charsets.UTF_8)))
        assertFalse("prompt_cache_key" in StrictJsonCodec().parseObject(requests[1].requestBody.toString(Charsets.UTF_8)))
        assertFalse("prompt_cache_key" in StrictJsonCodec().parseObject(requests[2].requestBody.toString(Charsets.UTF_8)))

        EndpointCapabilityCache.clearForTesting()
        val anthropicRequests = mutableListOf<FakeHttpsURLConnection>()
        val anthropic = HttpsCloudSlowBrain("https://anthropic.test/v1/messages", "model", "fixture", connectionFactory = { url ->
            FakeHttpsURLConnection(url, if (anthropicRequests.isEmpty()) "unsupported cache_control" else successResponse(), if (anthropicRequests.isEmpty()) 400 else 200)
                .also(anthropicRequests::add)
        }).withTaskSession("anthropic-downgrade", EmergencyStopBus(), dialect = CacheProtocolDialect.ANTHROPIC_COMPATIBLE)
        anthropic.invoke(surface(1), mode1Prompt("a", "pkg.a", 3, 1), System.nanoTime() + 10_000_000_000L)
        val firstAnthropic = StrictJsonCodec().parseObject(anthropicRequests[0].requestBody.toString(Charsets.UTF_8))
        assertTrue("cache_control" in CanonicalJsonSerializer.encode(firstAnthropic))
        assertEquals(true, firstAnthropic["stream"])
        val stableAndDynamicMessages = firstAnthropic["messages"] as List<*>
        assertTrue("cache_control" in CanonicalJsonSerializer.encode(stableAndDynamicMessages[0]))
        assertFalse("cache_control" in CanonicalJsonSerializer.encode(stableAndDynamicMessages.last()))
        val anthropicRetry = StrictJsonCodec().parseObject(anthropicRequests[1].requestBody.toString(Charsets.UTF_8))
        assertFalse("cache_control" in CanonicalJsonSerializer.encode(anthropicRetry))
        assertEquals(true, anthropicRetry["stream"])
        anthropic.invoke(surface(2), mode1Prompt("b", "pkg.b", 2, 2), System.nanoTime() + 10_000_000_000L)
        val downgraded = StrictJsonCodec().parseObject(anthropicRequests[2].requestBody.toString(Charsets.UTF_8))
        assertFalse("cache_control" in CanonicalJsonSerializer.encode(downgraded))
        assertEquals(true, downgraded["stream"])
    }

    @Test
    fun emergencyStopDuringHttpsSseDisconnectsAndThrowsTimeout() {
        val bus = EmergencyStopBus()
        var firstDelta = false
        lateinit var connection: FakeHttpsURLConnection
        val brain = HttpsCloudSlowBrain("https://provider.test/v1", "model", "fixture", connectionFactory = { url ->
            FakeHttpsURLConnection(url, "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n", mime = "text/event-stream")
                .also { connection = it }
        }).withTaskSession("estop-stream", bus, onFirstStreamDelta = {
            firstDelta = true
            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
        })
        try {
            assertThrows(SocketTimeoutException::class.java) {
                brain.invoke(surface(1), mode1Prompt("a", "pkg.a", 1, 1), System.nanoTime() + 10_000_000_000L)
            }
        } finally {
            Thread.interrupted()
        }
        assertTrue(connection.disconnectCount > 0)
        assertTrue(firstDelta)
    }

    private fun mode1Prompt(nonce: String, packageName: String, stepsLeft: Int, tokensUsed: Int): String =
        """FAST_BRAIN_CAPABILITIES tap
           DEVICE_ENV locale=en
           INSTALLED_APPS
           Maps
           TASK_GOAL
           Buy tea
           TASK_PLAN
           step one
           SURFACE_META package=$packageName steps_left=$stepsLeft tokens_used=$tokensUsed
           RECENT_ACTION_HISTORY
           <SURFACE_DATA_$nonce>screen $nonce</SURFACE_DATA_$nonce>""".trimIndent()

    private fun surface(index: Int, packageName: String = "pkg.test") = ObservedSurface(
        captureId = "capture-$index",
        monotonicNanos = index.toLong(),
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = packageName,
        viewportWidthPx = 100,
        viewportHeightPx = 100,
        isSecureFlagSuspected = false,
        surfaceFingerprint = "fingerprint-$index",
    )

    private fun successResponse() = """{"choices":[{"finish_reason":"stop","message":{"content":"{\"actionKind\":\"TAP\",\"nodeId\":null,\"xPx\":1,\"yPx\":1,\"endXPx\":null,\"endYPx\":null,\"text\":null,\"done\":false,\"summary\":null}"}}],"usage":{"prompt_tokens":1,"completion_tokens":1,"total_tokens":2}}"""

    private class FakeHttpsURLConnection(
        url: URL,
        private val response: String,
        private val status: Int = 200,
        private val mime: String = "application/json",
    ) : HttpsURLConnection(url) {
        var disconnectCount = 0
        val requestBody = ByteArrayOutputStream()
        override fun connect() = Unit
        override fun disconnect() { disconnectCount++ }
        override fun usingProxy() = false
        override fun getOutputStream() = requestBody
        override fun getInputStream(): InputStream = ByteArrayInputStream(response.toByteArray())
        override fun getErrorStream(): InputStream? = if (status >= 400) ByteArrayInputStream(response.toByteArray()) else null
        override fun getResponseCode() = status
        override fun getContentType() = mime
        override fun getCipherSuite() = "TLS_FAKE"
        override fun getLocalCertificates(): Array<Certificate>? = null
        override fun getServerCertificates(): Array<Certificate> = throw SSLPeerUnverifiedException("fake")
        override fun getPeerPrincipal(): Principal = Principal { "fake" }
        override fun getLocalPrincipal(): Principal = Principal { "fake" }
    }

    @Test
    fun truncatedSseIsMarkedIncompleteAndJsonFallbackIsSmooth() {
        val stream = StreamingChatRequest("{}", onTextDelta = {})
        val truncated = stream.read(ByteArrayInputStream("data: {\"choices\":[{\"delta\":{\"content\":\"{\\\"action\\\":\\\"tap\\\"\"}}]}\n\n".toByteArray()))
        val choice = (StrictJsonCodec().parseObject(truncated)["choices"] as List<*>).first() as Map<*, *>
        assertEquals("incomplete", choice["finish_reason"])
        var fallbackCalled = false
        val jsonResult = stream.readAutoDetect(ByteArrayInputStream(" {\"ok\":true}".toByteArray()), "application/json", { 1L }, 0L) {
            fallbackCalled = true
            it.readBytes().toString(Charsets.UTF_8)
        }
        assertTrue(fallbackCalled)
        assertFalse(jsonResult.usedSse)
        assertEquals(" {\"ok\":true}", jsonResult.rawJson)
    }

    @Test
    fun explicitExtensionRejectionsDowngradeEndpointAndMetricsContainNoPrompt() {
        val governor = PromptPrefixCacheGovernor("s", "m")
        val fields = listOf(
            "reasoning_effort", "prompt_cache_key", "stream_options include_usage", "cache_control", "response_format",
        )
        val expected = listOf(
            CacheExtensionField.REASONING_EFFORT,
            CacheExtensionField.PROMPT_CACHE_KEY,
            CacheExtensionField.STREAM_OPTIONS,
            CacheExtensionField.CACHE_CONTROL,
            CacheExtensionField.RESPONSE_FORMAT,
        )
        fields.zip(expected).forEach { (field, type) -> assertEquals(type, governor.detectUnsupportedExtension(400, "unsupported $field")) }
        assertNull(governor.detectUnsupportedExtension(500, "unsupported prompt_cache_key"))
        val key = Triple("example", 443, "/v1/chat/completions")
        EndpointCapabilityCache.clearForTesting()
        EndpointCapabilityCache.markUnsupported(key, CacheExtensionField.PROMPT_CACHE_KEY)
        assertFalse(EndpointCapabilityCache.get(key).supportsPromptCacheKey)
        EndpointCapabilityCache.markUnsupported(key, CacheExtensionField.REASONING_EFFORT)
        assertFalse(EndpointCapabilityCache.get(key).supportsReasoningEffort)
        var logged = ""
        MarsDiagLog.sinkForTesting = { _, line -> logged = line }
        MarsDiagLog.llmStreamMetrics(ProtocolChannel.MODE1, 5, 20, 10, 4, 3, true, false)
        MarsDiagLog.sinkForTesting = null
        assertTrue("event=LLM_STREAM_METRICS" in logged)
        assertFalse("screen plaintext" in logged)
    }

    @Test
    fun cancellationAtFirstDeltaStopsBeforeReturningAnyActionEnvelope() {
        val data = "data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n".toByteArray()
        var cancelled = false
        var firstDelta = false
        val request = StreamingChatRequest("{}", onTextDelta = {}, onFirstDelta = { firstDelta = true; cancelled = true }, isCancelled = { cancelled })
        assertThrows(SocketTimeoutException::class.java) {
            request.readAutoDetect(ByteArrayInputStream(data), "text/event-stream", { 2L }, 1L) { error("unexpected fallback") }
        }
        assertTrue(firstDelta)
    }

    @Test
    fun mode1WithImageKeepsPureTextStablePrefixIsolatedFromDynamicImageAfterStep1() {
        val governor = PromptPrefixCacheGovernor("session-mm-isolated", "gpt-6.2-sol", CacheProtocolDialect.OPENAI_COMPATIBLE)
        val img1 = org.mobileagent.v2.app.chat.ChatAttachment.Image("s1.jpg", byteArrayOf(1, 2, 3), byteArrayOf())
        val img2 = org.mobileagent.v2.app.chat.ChatAttachment.Image("s2.jpg", byteArrayOf(4, 5, 6), byteArrayOf())
        governor.buildMessages("rules", mode1Prompt("ui-1", "com.sankuai.meituan", 30, 100), img1)
        governor.recordCompletedTurn("step=1 TAP n0", "ok")
        val step2 = StrictJsonCodec().parseObject(
            governor.applyCacheProtocol(
                mapOf("model" to "gpt-6.2-sol", "messages" to governor.buildMessages("rules", mode1Prompt("ui-2", "com.sankuai.meituan", 29, 250), img2)),
                EndpointCacheCapabilities(),
                true,
            ),
        )["messages"] as List<*>
        assertEquals(4, step2.size)
        assertTrue((step2[1] as Map<*, *>)["content"] is String)
        assertFalse("image_url" in (step2[1] as Map<*, *>)["content"].toString())
        assertEquals("assistant", (step2[2] as Map<*, *>)["role"])
        val tailContent = (step2[3] as Map<*, *>)["content"] as List<*>
        assertTrue(tailContent.any { (it as? Map<*, *>)?.get("type") == "image_url" })
    }

    @Test
    fun mode1PreservesLocalTeachingPlaybookInStreamingPrefixMode() {
        EndpointCapabilityCache.clearForTesting()
        val requests = mutableListOf<FakeHttpsURLConnection>()
        val playbook = "${org.mobileagent.v2.app.teaching.GuiTeachingRecall.GUIDANCE}\n参考步骤：点外卖 -> 搜咖啡"
        val brain = HttpsCloudSlowBrain(
            "https://provider.test/v1",
            "gpt-6.2-sol",
            "fixture",
            connectionFactory = { url -> FakeHttpsURLConnection(url, successResponse()).also(requests::add) },
        ).withTaskSession("session-teaching-keep", EmergencyStopBus(), localTeachingContext = { playbook })
        brain.invoke(surface(1, "com.sankuai.meituan"), mode1Prompt("ui-1", "com.sankuai.meituan", 10, 0), System.nanoTime() + 10_000_000_000L)
        brain.invoke(surface(2, "com.sankuai.meituan"), mode1Prompt("ui-2", "com.sankuai.meituan", 9, 100), System.nanoTime() + 10_000_000_000L)
        val req2 = requests[1].requestBody.toString(Charsets.UTF_8)
        assertTrue("参考步骤：点外卖 -> 搜咖啡" in req2)
        val msgs2 = StrictJsonCodec().parseObject(req2)["messages"] as List<*>
        assertFalse("参考步骤" in (msgs2[1] as Map<*, *>)["content"].toString())
    }

    @Test
    fun tokenUsageSnapshotParsesInputTokensDetailsAndDeepSeekCacheHitTokens() {
        val plural = TokenUsageSnapshot.fromProvider(
            mapOf(
                "input_tokens" to 200,
                "output_tokens" to 30,
                "input_tokens_details" to mapOf("cached_tokens" to 150),
            ),
        )
        assertEquals(TokenUsageSnapshot(200, 30, 150), plural)
        val deepSeek = TokenUsageSnapshot.fromProvider(
            mapOf(
                "prompt_tokens" to 180,
                "completion_tokens" to 25,
                "prompt_cache_hit_tokens" to 120,
            ),
        )
        assertEquals(TokenUsageSnapshot(180, 25, 120), deepSeek)
    }

    @Test
    fun streamingChatRequestDrainsTrailingEofAfterDone() {
        val payload = "data: {\"choices\":[{\"delta\":{\"content\":\"hi\"},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n" +
            "\n\n"
        val stream = ByteArrayInputStream(payload.toByteArray(Charsets.UTF_8))
        val parsed = StreamingChatRequest("{}").read(stream)
        assertTrue("\"content\":\"hi\"" in parsed)
        assertEquals(0, stream.available())
    }

    private class ChunkedInputStream(private val bytes: ByteArray, private val chunkSize: Int) : InputStream() {
        private var offset = 0
        override fun read(): Int = if (offset >= bytes.size) -1 else bytes[offset++].toInt() and 0xff
        override fun read(buffer: ByteArray, start: Int, length: Int): Int {
            if (offset >= bytes.size) return -1
            val count = minOf(length, chunkSize, bytes.size - offset)
            bytes.copyInto(buffer, start, offset, offset + count)
            offset += count
            return count
        }
    }
}
