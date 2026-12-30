package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.cloud.PromptPrefixCacheGovernor
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.WindowSecurityState

class Mode1VisualFallbackPolicyTest {

    private fun node(
        id: String,
        text: String? = null,
        desc: String? = null,
        bounds: RectPx = RectPx(40, 400, 320, 480),
        clickable: Boolean = false,
        sensitive: Boolean = false,
    ) = PrunedNode(
        nodeId = id,
        text = text,
        contentDescription = desc,
        className = "android.widget.TextView",
        bounds = bounds,
        clickable = clickable,
        editable = false,
        sensitive = sensitive,
        semanticRole = null,
    )

    private fun surface(
        nodes: List<PrunedNode>,
        packageName: String = "com.sankuai.meituan",
        isSecureFlagSuspected: Boolean = false,
        windowSecurityState: WindowSecurityState = WindowSecurityState.UNKNOWN,
        localRiskNodes: List<PrunedNode> = emptyList(),
    ) = ObservedSurface(
        captureId = "cap-1",
        monotonicNanos = 1L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = packageName,
        viewportWidthPx = 1080,
        viewportHeightPx = 2340,
        isSecureFlagSuspected = isSecureFlagSuspected,
        nodes = nodes,
        surfaceFingerprint = "fp-vis",
        localRiskNodes = localRiskNodes,
        windowSecurityState = windowSecurityState,
    )

    @Test
    fun `triggers MODAL_OVERLAY on SKU sheet and cart drawer`() {
        val sku = surface(
            listOf(
                node("n0", "冰美式", bounds = RectPx(48, 534, 1032, 684)),
                node("n1", "份量", bounds = RectPx(96, 720, 176, 780)),
                node("n2", "糖度", bounds = RectPx(96, 987, 176, 1047)),
                node("n3", "已选规格：标杯、不另外加糖", bounds = RectPx(96, 1414, 538, 1463)),
                node("n4", "加入购物车", bounds = RectPx(718, 1533, 984, 1623), clickable = true),
            ),
        )
        assertEquals(Mode1VisualFallbackPolicy.Trigger.MODAL_OVERLAY, Mode1VisualFallbackPolicy.evaluate(sku, "task"))

        val cart = surface(
            listOf(
                node("c0", "已加购商品", bounds = RectPx(42, 1201, 297, 1274)),
                node("c1", "清空", bounds = RectPx(925, 1213, 1038, 1262), clickable = true),
                node("c2", "七喜冰美式", bounds = RectPx(246, 1766, 446, 1823)),
                node("c3", "去结算", bounds = RectPx(764, 2177, 1043, 2297), clickable = true),
            ),
        )
        assertEquals(Mode1VisualFallbackPolicy.Trigger.MODAL_OVERLAY, Mode1VisualFallbackPolicy.evaluate(cart, "task"))
    }

    @Test
    fun `triggers SPARSE_TEXT_SURFACE on unlabeled clickable store menu`() {
        val nodes = List(24) { idx ->
            val top = 200 + idx * 70
            node("u$idx", text = if (idx < 3) "标题$idx" else null, bounds = RectPx(40, top, 980, top + 60), clickable = true)
        }
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.SPARSE_TEXT_SURFACE,
            Mode1VisualFallbackPolicy.evaluate(surface(nodes), "normal prompt"),
        )
    }

    @Test
    fun `triggers STALL_OR_RETRY when prompt carries loop or dead-tap marker`() {
        val dense = List(16) { idx -> node("d$idx", text = "商品 $idx", bounds = RectPx(40, 200 + idx * 90, 900, 270 + idx * 90)) }
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.STALL_OR_RETRY,
            Mode1VisualFallbackPolicy.evaluate(surface(dense), "GUARDRAIL_META DEAD_TAP_BLOCKED"),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.STALL_OR_RETRY,
            Mode1VisualFallbackPolicy.evaluate(surface(dense), "in_store_no_match_cycles=2"),
        )
    }

    @Test
    fun `returns NONE on normal dense product list`() {
        val dense = List(16) { idx -> node("d$idx", text = "咖啡 $idx", bounds = RectPx(40, 200 + idx * 90, 900, 270 + idx * 90)) }
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(surface(dense), "TASK_GOAL\n选美式"),
        )
    }

    @Test
    fun `fails closed on protected, sensitive, payment, auth, and own package screens`() {
        val skuNodes = listOf(
            node("n0", "已选规格：标杯", bounds = RectPx(96, 1414, 538, 1463)),
            node("n1", "加入购物车", bounds = RectPx(718, 1533, 984, 1623), clickable = true),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(surface(skuNodes, isSecureFlagSuspected = true), "DEAD_TAP_BLOCKED"),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(skuNodes, windowSecurityState = WindowSecurityState.SUSPECTED_PROTECTED),
                "DEAD_TAP_BLOCKED",
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(skuNodes + node("pw", "请输入密码", sensitive = true)),
                "DEAD_TAP_BLOCKED",
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(skuNodes, localRiskNodes = listOf(node("risk", "收银台"))),
                "DEAD_TAP_BLOCKED",
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(skuNodes + node("otp", "短信验证码")),
                "DEAD_TAP_BLOCKED",
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(skuNodes, packageName = "org.mobileagent.v2.app"),
                "DEAD_TAP_BLOCKED",
                ownPackageName = "org.mobileagent.v2.app",
            ),
        )
    }

    @Test
    fun `cloud request and prefix cache governor attach image_url only on final user message`() {
        val att = ChatAttachment.Image("mode1-visual-fallback.jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01), ByteArray(0))
        val prompt = "TASK_GOAL\n选美式\nRECENT_ACTION_HISTORY\n\n<SURFACE_DATA_abc>n0 | 冰美式 [0,0,100,100]</SURFACE_DATA_abc>"

        val reqJson = CloudSlowBrainProtocol.buildChatRequestJson(
            model = "gpt-5",
            userContent = prompt,
            reasoningEffort = ReasoningEffort.DEFAULT,
            endpointHost = "api.openai.com",
            maxTokensOverride = null,
            responseFormat = true,
            attachment = att,
        )
        assertTrue("\"type\":\"image_url\"" in reqJson)
        assertTrue("data:image/jpeg;base64," in reqJson)

        val gov = PromptPrefixCacheGovernor("sess-1", "gpt-5")
        val msgs = gov.buildMessages(CloudSlowBrainProtocol.stepSystemPrompt(prompt), prompt, att)
        assertTrue(msgs.first()["content"] is String)
        assertTrue(msgs[1]["content"] is String)
        val lastContent = msgs.last()["content"]
        assertTrue(lastContent is List<*>)
        val encodedLast = org.mobileagent.v2.kernel.StrictJsonCodec.encode(lastContent)
        assertTrue("\"type\":\"image_url\"" in encodedLast)
        assertTrue("data:image/jpeg;base64," in encodedLast)
        assertFalse("\"type\":\"image_url\"" in org.mobileagent.v2.kernel.StrictJsonCodec.encode(msgs[1]))
    }

    @Test
    fun `always-on mode captures normal dense surfaces while keeping all fail-closed blocks`() {
        val dense = List(16) { idx -> node("d$idx", text = "咖啡 $idx", bounds = RectPx(40, 200 + idx * 90, 900, 270 + idx * 90)) }
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(surface(dense), "TASK_GOAL\n选美式", mode = Mode1VisualFallbackPolicy.Mode.FALLBACK_ONLY),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.ALWAYS_ON,
            Mode1VisualFallbackPolicy.evaluate(surface(dense), "TASK_GOAL\n选美式", mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(dense, isSecureFlagSuspected = true),
                "TASK_GOAL\n选美式",
                mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(dense + node("pw", "请输入密码", sensitive = true)),
                "TASK_GOAL\n选美式",
                mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(dense + node("otp", "短信验证码")),
                "TASK_GOAL\n选美式",
                mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(dense, localRiskNodes = listOf(node("cashier", "收银台"))),
                "TASK_GOAL\n选美式",
                mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
            ),
        )
        assertEquals(
            Mode1VisualFallbackPolicy.Trigger.NONE,
            Mode1VisualFallbackPolicy.evaluate(
                surface(dense, packageName = "org.mobileagent.v2.app"),
                "TASK_GOAL\n选美式",
                ownPackageName = "org.mobileagent.v2.app",
                mode = Mode1VisualFallbackPolicy.Mode.ALWAYS_ON,
            ),
        )
    }

    @Test
    fun `visual capture session reuses same fingerprint, rate limits rapid steps, and handles failures safely`() {
        var now = 1_000L
        var calls = 0
        val session = Mode1VisualCaptureSession(nowMs = { now }, minIntervalMs = 1_050L, reuseTtlMs = 8_000L)
        val jpeg1 = byteArrayOf(1, 2, 3, 4)
        val jpeg2 = byteArrayOf(5, 6, 7, 8, 9)

        val first = session.captureOrReuse("fp-a") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Captured(jpeg1, 354, 768)
        }
        assertEquals("captured", first.status)
        assertEquals(4, first.jpegBytes)
        assertEquals(1, calls)

        // Same fingerprint within 8s reuses cached JPEG without hitting OS bridge.
        now += 300L
        val reused = session.captureOrReuse("fp-a") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Captured(jpeg2, 354, 768)
        }
        assertEquals("reused", reused.status)
        assertEquals(4, reused.jpegBytes)
        assertEquals(1, calls)

        // Different fingerprint within 1,050ms returns local rate-limit skip cleanly.
        now += 200L
        val limited = session.captureOrReuse("fp-b") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Captured(jpeg2, 354, 768)
        }
        assertEquals("rate_limited_local", limited.status)
        assertEquals(null, limited.image)
        assertEquals(1, calls)

        // After interval elapses, new capture succeeds.
        now += 600L
        val second = session.captureOrReuse("fp-b") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Captured(jpeg2, 354, 768)
        }
        assertEquals("captured", second.status)
        assertEquals(5, second.jpegBytes)
        assertEquals(2, calls)

        // Unavailable does not throw or corrupt cache.
        now += 1_200L
        val unavail = session.captureOrReuse("fp-c") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Unavailable("interval_too_short", "rate limited")
        }
        assertEquals("unavailable:interval_too_short", unavail.status)
        assertEquals(null, unavail.image)

        // SecureWindowBlocked clears cached pixels.
        now += 1_200L
        val blocked = session.captureOrReuse("fp-d") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.SecureWindowBlocked("FLAG_SECURE")
        }
        assertEquals("blocked_flag_secure", blocked.status)
        assertEquals(null, blocked.image)
        now += 200L
        val afterClear = session.captureOrReuse("fp-b") {
            calls++
            org.mobileagent.v2.app.screen.ScreenshotOutcome.Captured(jpeg2, 354, 768)
        }
        assertEquals("rate_limited_local", afterClear.status)
    }
}
