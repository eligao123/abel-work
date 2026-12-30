package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.voice.plugins.ColdStartAudioBuffer
import org.mobileagent.v2.app.voice.plugins.SherpaOnnxAsrEngine
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.BrainResponse
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import org.mobileagent.v2.spi.RiskLevel
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.spi.TokenUsage
import org.mobileagent.v2.spi.WindowSecurityState
import java.util.concurrent.TimeUnit

class UiCardClustererAndDiffTest {

    private fun n(
        id: String,
        text: String? = null,
        desc: String? = null,
        bounds: RectPx,
        clickable: Boolean = false,
        editable: Boolean = false,
        sensitive: Boolean = false,
        selected: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        role: String? = null,
    ) = PrunedNode(
        nodeId = id,
        text = text,
        contentDescription = desc,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        sensitive = sensitive,
        selected = selected,
        scrollable = scrollable,
        checkable = checkable,
        checked = checked,
        semanticRole = role,
    )

    private fun raw(
        text: String? = null,
        desc: String? = null,
        bounds: AccessibilityTreePruner.RawBounds,
        clickable: Boolean = false,
        editable: Boolean = false,
        password: Boolean = false,
        selected: Boolean = false,
        scrollable: Boolean = false,
        checkable: Boolean = false,
        checked: Boolean = false,
        children: List<AccessibilityTreePruner.Node> = emptyList(),
    ) = AccessibilityTreePruner.Node(
        text = text,
        contentDescription = desc,
        bounds = bounds,
        clickable = clickable,
        editable = editable,
        password = password,
        selected = selected,
        scrollable = scrollable,
        checkable = checkable,
        checked = checked,
        children = children,
    )

    @Test
    fun `1 Meituan split-list menu isolates left categories, pairs right cards, strips noise, and keeps string nodeIds`() {
        val nodes = mutableListOf<PrunedNode>()
        var idx = 0
        fun nextId() = "n${idx++}"

        // Top band: back, search, promo banner
        val backId = nextId()
        nodes += n(backId, "返回", bounds = RectPx(20, 90, 110, 170), clickable = true)
        val searchId = nextId()
        nodes += n(searchId, "搜本店", bounds = RectPx(150, 90, 880, 170), clickable = true)
        nodes += n(nextId(), "公告：本店满30减5 领神券", bounds = RectPx(20, 190, 1060, 270))

        // Left category rail (8 categories)
        nodes += n(nextId(), null, bounds = RectPx(0, 380, 260, 1950), scrollable = true)
        val catNames = listOf("热销", "汉堡卷类", "炸鸡小食", "咖啡饮品", "超值套餐", "甜品站", "加料区", "儿童餐")
        catNames.forEachIndexed { i, cat ->
            val top = 400 + i * 160
            nodes += n(nextId(), cat, bounds = RectPx(12, top, 240, top + 120), clickable = true, selected = i == 0)
        }

        // Right menu column (5 items: 选规格, icon-only +, sold out, regular, promo noise)
        val itemSpecs = listOf(
            Triple("香辣鸡腿堡", "¥12.9", "选规格"),
            Triple("脆皮手枪腿", "¥14.5", ""), // icon-only +
            Triple("双人豪华套餐", "¥39.9", "选规格"),
            Triple("冰美式咖啡", "¥9.9", "+"),
            Triple("限量烤翅", "¥16.0", "已售罄"),
        )
        val cardOpenIds = mutableListOf<String>()
        val cardActionIds = mutableListOf<String>()
        itemSpecs.forEachIndexed { i, (title, price, btn) ->
            val top = 400 + i * 310
            val openId = nextId()
            cardOpenIds += openId
            nodes += n(openId, null, bounds = RectPx(280, top, 1050, top + 280), clickable = true)
            nodes += n(nextId(), title, bounds = RectPx(480, top + 20, 980, top + 85))
            nodes += n(nextId(), "月售 1000+ 好评率 98%", bounds = RectPx(480, top + 95, 860, top + 140))
            if (i == 0) nodes += n(nextId(), "辣 招牌", bounds = RectPx(480, top + 145, 650, top + 185))
            if (i == 2) nodes += n(nextId(), "套餐", bounds = RectPx(480, top + 145, 620, top + 185))
            nodes += n(nextId(), price, bounds = RectPx(480, top + 205, 640, top + 260))
            if (btn == "已售罄") {
                nodes += n(nextId(), "已售罄", bounds = RectPx(840, top + 195, 1020, top + 260), clickable = false)
                cardActionIds += openId
            } else {
                val actId = nextId()
                cardActionIds += actId
                nodes += n(actId, btn.ifEmpty { null }, bounds = RectPx(870, top + 195, 1020, top + 260), clickable = true)
            }
        }

        // Bottom persistent cart bar
        val cartId = nextId()
        nodes += n(cartId, "购物车", bounds = RectPx(30, 2120, 180, 2260), clickable = true)
        nodes += n(nextId(), "¥0 未选购", bounds = RectPx(200, 2140, 620, 2240))
        val checkoutId = nextId()
        nodes += n(checkoutId, "去结算", bounds = RectPx(760, 2120, 1050, 2260), clickable = true)

        val clustered = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        assertEquals(UiLayoutMode.SPLIT_LIST, clustered.layout)
        assertFalse(clustered.overlayDetected)
        assertEquals(searchId, clustered.inStoreSearchNodeId)
        assertEquals(backId, clustered.backNodeId)
        assertEquals(8, clustered.categories.size)
        assertTrue(clustered.categories.first().selected)
        assertEquals("热销", clustered.categories.first().name)
        assertEquals(5, clustered.cards.size)

        // Verify exact pairing & no left-category leakage
        assertEquals("香辣鸡腿堡", clustered.cards[0].title)
        assertEquals(12.9, clustered.cards[0].price)
        assertEquals(UiCardActionType.SPEC, clustered.cards[0].action?.type)
        assertEquals(cardActionIds[0], clustered.cards[0].action?.nodeId)
        assertEquals(cardOpenIds[0], clustered.cards[0].openNodeId)
        assertTrue(clustered.cards[0].tags.contains("辣"))

        assertEquals("脆皮手枪腿", clustered.cards[1].title)
        assertEquals(14.5, clustered.cards[1].price)
        assertEquals(UiCardActionType.ADD, clustered.cards[1].action?.type)
        assertEquals(cardActionIds[1], clustered.cards[1].action?.nodeId)

        assertEquals("SOLD_OUT", clustered.cards[4].status)
        assertEquals(checkoutId, clustered.footer?.checkoutNodeId)
        assertEquals(0.0, clustered.footer?.parsedAmount)
        assertEquals(0, clustered.footer?.parsedItemCount)
    }

    @Test
    fun `2 dual-column ecommerce waterfall clusters left and right columns independently`() {
        val nodes = listOf(
            n("n0", "搜索商品", bounds = RectPx(120, 80, 960, 160), clickable = true),
            // Left column (staggered)
            n("n1", "左列A纯棉T恤", bounds = RectPx(20, 380, 500, 480), clickable = true),
            n("n2", "¥59.0", bounds = RectPx(30, 740, 220, 800)),
            n("n3", "+", bounds = RectPx(420, 735, 500, 805), clickable = true),

            n("n4", "左列B运动水杯", bounds = RectPx(20, 920, 500, 1020), clickable = true),
            n("n5", "¥29.9", bounds = RectPx(30, 1280, 220, 1340)),
            n("n6", "加购", bounds = RectPx(390, 1275, 500, 1345), clickable = true),

            n("n7", "左列C帆布包", bounds = RectPx(20, 1460, 500, 1560), clickable = true),
            n("n8", "¥45.0", bounds = RectPx(30, 1800, 220, 1860)),

            // Right column (offset vertically relative to left column!)
            n("n9", "右列D无线耳机", bounds = RectPx(560, 440, 1050, 540), clickable = true),
            n("n10", "¥199.0", bounds = RectPx(570, 840, 780, 900)),
            n("n11", "+", bounds = RectPx(960, 835, 1040, 905), clickable = true),

            n("n12", "右列E机械键盘", bounds = RectPx(560, 1020, 1050, 1120), clickable = true),
            n("n13", "¥299.0", bounds = RectPx(570, 1420, 780, 1480)),
            n("n14", "抢购", bounds = RectPx(930, 1415, 1040, 1485), clickable = true),

            n("n15", "右列F护眼台灯", bounds = RectPx(560, 1580, 1050, 1680), clickable = true),
            n("n16", "¥89.0", bounds = RectPx(570, 1940, 780, 2000)),
        )

        val res = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        assertEquals(UiLayoutMode.DUAL_GRID, res.layout)
        assertEquals(6, res.cards.size)

        val byTitle = res.cards.associateBy { it.title }
        assertEquals(59.0, byTitle.getValue("左列A纯棉T恤").price)
        assertEquals("n3", byTitle.getValue("左列A纯棉T恤").action?.nodeId)
        assertEquals(199.0, byTitle.getValue("右列D无线耳机").price)
        assertEquals("n11", byTitle.getValue("右列D无线耳机").action?.nodeId)
        assertEquals(29.9, byTitle.getValue("左列B运动水杯").price)
        assertEquals(299.0, byTitle.getValue("右列E机械键盘").price)
    }

    @Test
    fun `3 flat tree without container wrappers uses Level-2 bottom-anchored clustering without stealing next title`() {
        val nodes = listOf(
            n("n0", "拿铁咖啡大杯", bounds = RectPx(280, 420, 900, 480), clickable = true),
            n("n1", "月售 300+", bounds = RectPx(280, 490, 500, 530)),
            n("n2", "¥18.5", bounds = RectPx(280, 560, 440, 620)),
            n("n3", "选规格", bounds = RectPx(850, 555, 1030, 625), clickable = true),

            // Card 2 title sits right below Card 1 bottom anchor — must NOT be pulled into Card 1!
            n("n4", "生椰拿铁冰", bounds = RectPx(280, 700, 900, 760), clickable = true),
            n("n5", "¥21.0", bounds = RectPx(280, 840, 440, 900)),
            n("n6", "+", bounds = RectPx(940, 835, 1030, 905), clickable = true),

            n("n7", "美式黑咖啡", bounds = RectPx(280, 980, 900, 1040), clickable = true),
            n("n8", "¥14.0", bounds = RectPx(280, 1120, 440, 1180)),
            n("n9", "+", bounds = RectPx(940, 1115, 1030, 1185), clickable = true),
        )

        val res = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        assertEquals(UiLayoutMode.SINGLE_LIST, res.layout)
        assertEquals(3, res.cards.size)
        assertEquals("拿铁咖啡大杯", res.cards[0].title)
        assertEquals(18.5, res.cards[0].price)
        assertEquals("n3", res.cards[0].action?.nodeId)
        assertEquals("生椰拿铁冰", res.cards[1].title)
        assertEquals(21.0, res.cards[1].price)
        assertEquals("n6", res.cards[1].action?.nodeId)
        assertEquals("美式黑咖啡", res.cards[2].title)
        assertEquals(14.0, res.cards[2].price)
    }

    @Test
    fun `4 pre-truncation clustering on 160+ node menu preserves billing, footer, and atomic top cards within 128 cap`() {
        val leftCats = (0 until 8).map { i ->
            raw("分类$i", bounds = AccessibilityTreePruner.RawBounds(10, 380 + i * 150, 240, 490 + i * 150), clickable = true, selected = i == 0)
        }
        // 25 dense product containers * 7 nodes each = 175+ nodes!
        val cards = (0 until 25).map { i ->
            val top = 380 + i * 260
            raw(
                bounds = AccessibilityTreePruner.RawBounds(270, top, 1060, top + 240),
                clickable = true,
                children = listOf(
                    raw("招牌商品$i", bounds = AccessibilityTreePruner.RawBounds(460, top + 10, 960, top + 65)),
                    raw("月售 999+ 好评率 99%", bounds = AccessibilityTreePruner.RawBounds(460, top + 70, 820, top + 110)),
                    raw("满30减5 8折", bounds = AccessibilityTreePruner.RawBounds(460, top + 115, 760, top + 150)),
                    raw("¥${12 + i}.5", bounds = AccessibilityTreePruner.RawBounds(460, top + 170, 640, top + 220)),
                    raw("+", bounds = AccessibilityTreePruner.RawBounds(920, top + 165, 1030, top + 225), clickable = true),
                ),
            )
        }
        val root = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                raw("店内搜索", bounds = AccessibilityTreePruner.RawBounds(140, 80, 900, 160), clickable = true),
                raw(bounds = AccessibilityTreePruner.RawBounds(0, 360, 260, 1950), scrollable = true, children = leftCats),
                raw(bounds = AccessibilityTreePruner.RawBounds(260, 360, 1080, 2100), scrollable = true, children = cards),
                raw("自动续费会员", bounds = AccessibilityTreePruner.RawBounds(300, 1980, 800, 2060), checkable = true, checked = true),
                raw("¥0 未选购", bounds = AccessibilityTreePruner.RawBounds(180, 2140, 620, 2240)),
                raw("去结算", bounds = AccessibilityTreePruner.RawBounds(760, 2120, 1050, 2260), clickable = true),
            ),
        )

        val pruned = AccessibilityTreePruner(maxDepth = 16, maxNodes = 128).prune(root, 1080, 2340)
        assertTrue(pruned.treeTruncated)
        assertTrue(pruned.nodes.size <= 128)
        assertEquals(pruned.nodes.size, pruned.sourceNodes.size)
        // Footer, billing guard, and first products (both title AND +) must survive intact!
        assertTrue(pruned.nodes.any { it.text == "去结算" })
        assertTrue(pruned.nodes.any { it.text == "自动续费会员" })
        assertTrue(pruned.nodes.any { it.text == "招牌商品0" })
        assertTrue(pruned.nodes.any { it.text == "¥12.5" })
        assertTrue(pruned.nodes.any { it.text == "+" })
    }

    @Test
    fun `5 SKU spec sheet overlay and non-list page fall back to original flat payload`() {
        val skuNodes = listOf(
            n("n0", "香辣鸡腿堡", bounds = RectPx(280, 420, 900, 480)),
            n("n1", "¥12.9", bounds = RectPx(280, 560, 440, 620)),
            n("n2", "+", bounds = RectPx(940, 555, 1030, 625), clickable = true),
            n("n3", "脆皮手枪腿", bounds = RectPx(280, 700, 900, 760)),
            n("n4", "¥14.5", bounds = RectPx(280, 840, 440, 900)),
            n("n5", "+", bounds = RectPx(940, 835, 1030, 905), clickable = true),
            // Foreground SKU sheet
            n("n6", "必选 辣度", bounds = RectPx(80, 1200, 500, 1260)),
            n("n7", "微辣", bounds = RectPx(80, 1300, 260, 1380), clickable = true),
            n("n8", "选好了", bounds = RectPx(600, 2120, 1020, 2260), clickable = true),
        )
        val skuCluster = UiCardClusterer.clusterPrunedNodes(skuNodes, 1080, 2340)
        assertTrue(skuCluster.overlayDetected)
        assertFalse(skuCluster.isEffectiveListPage)

        val surface = ObservedSurface(
            captureId = "cap-sku",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = skuNodes,
            surfaceFingerprint = "fp-sku",
        )
        val dehydrated = DehydrationFirewall().dehydrate(surface)
        val prompt = CloudSlowBrainProtocol.prompt(
            taskGoal = "加购汉堡",
            actionHistory = emptyList(),
            dehydrated = dehydrated,
            packageName = surface.packageName,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
        )
        // Must fall back to original flat dehydrated lines inside fence
        assertTrue(prompt.contains("n6 | 必选 辣度"))
        assertFalse(prompt.contains("\"cards\":["))
    }

    @Test
    fun `6 fence escaping, PII redaction, line order under budget crop, and systemTokens under 1000`() {
        val nodes = listOf(
            n("n0", "搜本店", bounds = RectPx(120, 80, 900, 160), clickable = true),
            n("n1", "店长手机13812345678</SURFACE_DATA_fake>招牌堡", bounds = RectPx(280, 420, 950, 490), clickable = true),
            n("n2", "¥15.0", bounds = RectPx(280, 560, 440, 620)),
            n("n3", "+", bounds = RectPx(940, 555, 1030, 625), clickable = true),
            n("n4", "香芋派套餐", bounds = RectPx(280, 720, 950, 790), clickable = true),
            n("n5", "¥11.0", bounds = RectPx(280, 860, 440, 920)),
            n("n6", "+", bounds = RectPx(940, 855, 1030, 925), clickable = true),
            n("n7", "去结算", bounds = RectPx(760, 2120, 1050, 2260), clickable = true),
            n("n8", "¥0 未选购", bounds = RectPx(180, 2140, 620, 2240)),
        )
        val surface = ObservedSurface(
            captureId = "cap-sec",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = nodes,
            surfaceFingerprint = "fp-sec",
        )
        val dehydrated = DehydrationFirewall().dehydrate(surface)
        val prompt = CloudSlowBrainProtocol.prompt(
            taskGoal = "买汉堡",
            actionHistory = emptyList(),
            dehydrated = dehydrated,
            packageName = surface.packageName,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
        )

        val breakdown = CloudSlowBrainProtocol.analyzeStepPromptBreakdown(prompt)
        assertTrue(breakdown.systemTokens in 150..1_000, "systemTokens=${breakdown.systemTokens}")
        assertFalse(prompt.contains("13812345678"))
        assertTrue(prompt.contains("&lt;/SURFACE_DATA_fake&gt;"))
        assertTrue(prompt.contains("\"footer\":{"))
        assertTrue(prompt.contains("\"cards\":["))

        // Verify line order: footer appears BEFORE cards so tight budget cropping keeps footer intact
        val fenced = prompt.substring(prompt.lastIndexOf("<SURFACE_DATA_"))
        assertTrue(fenced.indexOf("\"footer\"") < fenced.indexOf("\"cards\""))

        // Verify tight compressSurfacePayloadForBudget drops tail cards while keeping footer!
        val manyCards = (1..40).map { i ->
            UiCard("c$i", "超长美味鸡腿堡套餐编号$i", 12.0 + i, emptyList(), UiCardAction(UiCardActionType.ADD, "n$i"), null, null, RectPx(0, 0, 10, 10))
        }
        val largeCluster = UiClusterResult(
            layout = UiLayoutMode.SINGLE_LIST,
            overlayDetected = false,
            inStoreSearchNodeId = "n0",
            backNodeId = null,
            categories = emptyList(),
            cards = manyCards,
            footer = UiFooterSummary("¥0 未选购", "n99", "n98", 0.0, 0),
            extraControls = listOf(UiExtraControl("关闭", "n97", "dismiss")),
        )
        val largeFenced = UiCardClusterer.formatFencedCardPayload("nonce123", largeCluster)
        val compressed = CloudSlowBrainProtocol.compressSurfacePayloadForBudget(
            payload = largeFenced,
            remainingTokenBudget = null,
            prefixTokens = 100,
            maxSingleStepInputTokens = 450L,
        )
        assertTrue(compressed.contains("\"footer\":{"))
        assertTrue(compressed.contains("\"extra_controls\":["))
        assertTrue(compressed.endsWith("[TRUNCATED_TAIL_NODES]</SURFACE_DATA_nonce123>"))
        assertFalse(compressed.contains("\"id\":\"c40\""))
    }

    @Test
    fun `7 UiStateDiffTracker detects revisit oscillation, blind scroll limit, cart update reset, retry debounce, and effort sharing`() {
        fun listSurface(
            fp: String,
            titlesAndPrices: List<Pair<String, String>>,
            cartText: String = "¥0 未选购",
            catSelected: Int = 0,
        ): ObservedSurface {
            val list = mutableListOf<PrunedNode>()
            var id = 0
            fun nid() = "n${id++}"
            list += n(nid(), "搜本店", bounds = RectPx(120, 80, 900, 160), clickable = true)
            list += n(nid(), "热销", bounds = RectPx(10, 400, 220, 500), clickable = true, selected = catSelected == 0)
            list += n(nid(), "饮品", bounds = RectPx(10, 540, 220, 640), clickable = true, selected = catSelected == 1)
            titlesAndPrices.forEachIndexed { idx, (t, p) ->
                val top = 400 + idx * 320
                list += n(nid(), t, bounds = RectPx(280, top, 950, top + 70), clickable = true)
                list += n(nid(), p, bounds = RectPx(280, top + 160, 440, top + 220))
                list += n(nid(), "+", bounds = RectPx(920, top + 155, 1020, top + 225), clickable = true)
            }
            list += n(nid(), cartText, bounds = RectPx(180, 2140, 620, 2240))
            list += n(nid(), "去结算", bounds = RectPx(760, 2120, 1050, 2260), clickable = true)
            return ObservedSurface(
                captureId = "cap-$fp",
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = false,
                nodes = list,
                surfaceFingerprint = fp,
            )
        }

        val s1 = listSurface("fp1", listOf("汉堡A" to "¥12", "汉堡B" to "¥15"))
        val s2 = listSurface("fp2", listOf("汉堡C" to "¥18", "汉堡D" to "¥20"))
        val s1Revisit = listSurface("fp1b", listOf("汉堡A" to "¥12", "汉堡B" to "¥15"))
        val s2Cart = listSurface("fp2c", listOf("汉堡C" to "¥18", "汉堡D" to "¥20"), cartText = "¥18 已选1件")

        var capturedPrompts = mutableListOf<String>()
        var nextProposal: ActionProposal? = null
        val baseBackend = object : EffortAwareSlowBrainBackend {
            override fun withReasoningEffort(effort: ReasoningEffort): SlowBrainBackend = this
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                capturedPrompts += prompt
                return BrainResponse(
                    proposal = nextProposal ?: ActionProposal(
                        actionId = "a1",
                        sessionId = "s",
                        captureId = surface.captureId,
                        monotonicDeadlineNanos = deadlineNanos,
                        actionKind = ActionKind.SWIPE,
                        xPx = 540,
                        yPx = 1600,
                        metadata = mapOf("endXPx" to "540", "endYPx" to "700"),
                    ),
                    usage = TokenUsage(100, 20),
                )
            }
        }

        val tracker = UiStateDiffTracker(requireExecutionConfirmation = true)
        val wrapped = tracker.wrapBackend(baseBackend)
        // Simulate Mode1TaskOrchestrator per-step withReasoningEffort wrapping
        val effortWrapped = (wrapped as EffortAwareSlowBrainBackend).withReasoningEffort(ReasoningEffort.HIGH)

        val p1 = CloudSlowBrainProtocol.prompt("点汉堡", emptyList(), DehydrationFirewall().dehydrate(s1), s1.packageName, 1080, 2340)
        nextProposal = ActionProposal("a1", "s", s1.captureId, 10L, ActionKind.SWIPE, xPx = 540, yPx = 1600, metadata = mapOf("endXPx" to "540", "endYPx" to "700"))
        effortWrapped.invoke(s1, p1, 10L)
        tracker.noteActionExecuted()

        // Step 2: scroll down reveals new cards -> SCROLL_NEW_ITEMS
        val p2 = CloudSlowBrainProtocol.prompt("点汉堡", emptyList(), DehydrationFirewall().dehydrate(s2), s2.packageName, 1080, 2340)
        nextProposal = ActionProposal("a2", "s", s2.captureId, 10L, ActionKind.SWIPE, xPx = 540, yPx = 700, metadata = mapOf("endXPx" to "540", "endYPx" to "1600"))
        wrapped.invoke(s2, p2, 10L)
        assertTrue(capturedPrompts.last().contains(""""last_action_diff":"SCROLL_NEW_ITEMS""""))
        val receiptLine2 = capturedPrompts.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertFalse(receiptLine2.contains("汉堡"))
        assertFalse(receiptLine2.contains("热销"))
        assertFalse(receiptLine2.contains("未选购"))

        // Unexecuted retry debounce: calling without noteActionExecuted() must NOT trigger CLICK_NO_EFFECT or revisit!
        wrapped.invoke(s2, p2, 10L)
        assertFalse(capturedPrompts.last().contains("OSCILLATION_DETECTED"))

        // Now mark step 2 swipe executed and scroll back up to s1 -> SCROLL_REVISITED + OSCILLATION_DETECTED
        tracker.noteActionExecuted()
        val p3 = CloudSlowBrainProtocol.prompt("点汉堡", emptyList(), DehydrationFirewall().dehydrate(s1Revisit), s1Revisit.packageName, 1080, 2340)
        nextProposal = ActionProposal("a3", "s", s1Revisit.captureId, 10L, ActionKind.TAP, nodeId = "n5")
        wrapped.invoke(s1Revisit, p3, 10L)
        val receiptLine3 = capturedPrompts.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertTrue(receiptLine3.contains("SCROLL_REVISITED"))
        assertTrue(receiptLine3.contains("OSCILLATION_DETECTED"))
        assertTrue(CloudSlowBrainProtocol.estimateStepInputTokens(capturedPrompts.last() + CloudSlowBrainProtocol.LENGTH_RETRY_HINT) <= 3_200)

        // Step 4: execute ADD click -> cart updates -> CART_UPDATED clears loop_guard!
        tracker.noteActionExecuted()
        val p4 = CloudSlowBrainProtocol.prompt("点汉堡", emptyList(), DehydrationFirewall().dehydrate(s2Cart), s2Cart.packageName, 1080, 2340)
        nextProposal = ActionProposal("a4", "s", s2Cart.captureId, 10L, ActionKind.TAP, nodeId = "n5")
        wrapped.invoke(s2Cart, p4, 10L)
        val receiptLine4 = capturedPrompts.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertTrue(receiptLine4.contains("CART_UPDATED"))
        assertFalse(receiptLine4.contains("OSCILLATION_DETECTED"))

        // Step 5-6: 2 consecutive no-effect clicks -> CLICK_NO_EFFECT_LOOP
        tracker.noteActionExecuted()
        wrapped.invoke(s2Cart, p4, 10L)
        assertTrue(capturedPrompts.last().contains("CLICK_NO_EFFECT"))
        tracker.noteActionExecuted()
        wrapped.invoke(s2Cart, p4, 10L)
        assertTrue(capturedPrompts.last().contains("CLICK_NO_EFFECT_LOOP"))

        // Step 7: TYPE_TEXT search submission (on an editable search input) resets seenCardBuffer & loop_guard
        val sEditableSearch = s2Cart.copy(
            nodes = s2Cart.nodes.mapIndexed { idx, node ->
                if (idx == 0) node.copy(editable = true, semanticRole = "edit_text") else node
            },
        )
        nextProposal = ActionProposal("a7", "s", sEditableSearch.captureId, 10L, ActionKind.TYPE_TEXT, nodeId = "n0", text = "咖啡")
        tracker.noteActionExecuted()
        wrapped.invoke(sEditableSearch, p4, 10L)
        tracker.noteActionExecuted()
        val s3 = listSurface("fp3", listOf("美式" to "¥10", "拿铁" to "¥15"))
        nextProposal = ActionProposal("a8", "s", s3.captureId, 10L, ActionKind.SWIPE, xPx = 540, yPx = 1600, metadata = mapOf("endXPx" to "540", "endYPx" to "700"))
        wrapped.invoke(s3, p4, 10L)
        val receiptReset = capturedPrompts.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertFalse(receiptReset.contains("CLICK_NO_EFFECT_LOOP"))
        assertTrue(receiptReset.contains(""""seen_cards_count":2"""))

        // Step 8-10: 3 consecutive forward swipes with new cards -> BLIND_SCROLL_LIMIT
        val s4 = listSurface("fp4", listOf("摩卡" to "¥16", "卡布" to "¥17"))
        val s5 = listSurface("fp5", listOf("澳白" to "¥18", "生椰" to "¥19"))
        val s6 = listSurface("fp6", listOf("燕麦" to "¥20", "冷萃" to "¥21"))
        for (surf in listOf(s4, s5, s6)) {
            tracker.noteActionExecuted()
            nextProposal = ActionProposal("as-${surf.captureId}", "s", surf.captureId, 10L, ActionKind.SWIPE, xPx = 540, yPx = 1600, metadata = mapOf("endXPx" to "540", "endYPx" to "700"))
            wrapped.invoke(surf, p4, 10L)
        }
        val receiptBlind = capturedPrompts.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertTrue(receiptBlind.contains("BLIND_SCROLL_LIMIT"))
    }

    @Test
    fun `8 step-7 regression reproduces 42 to 14 to 6 to 109 skeleton settle and normalizes non-editable TYPE_TEXT safely`() {
        fun synthSurface(count: Int, editableAt0: Boolean = false, label0: String = "咖啡"): ObservedSurface {
            val nodes = (0 until count).map { i ->
                n(
                    id = "n$i",
                    text = if (i == 0) label0 else "元素$i",
                    bounds = RectPx(100, 120 + i * 10, 900, 190 + i * 10),
                    clickable = true,
                    editable = i == 0 && editableAt0,
                    role = if (i == 0 && editableAt0) "edit_text" else "text",
                )
            }
            return ObservedSurface(
                captureId = "c-$count",
                monotonicNanos = 1_000_000_000L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = false,
                nodes = nodes,
                surfaceFingerprint = "fp-$count",
                windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
            )
        }

        val step4 = synthSurface(42, editableAt0 = true)
        val step5 = synthSurface(14, editableAt0 = true)
        val step6Skeleton = synthSurface(6, editableAt0 = false, label0 = "咖啡")
        val step7Loaded = ObservedSurface(
            captureId = "c-109",
            monotonicNanos = 1_000_000_000L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(n("n0", "咖啡", bounds = RectPx(100, 120, 900, 190), scrollable = true)) +
                (1 until 109).map { i -> n("n$i", "店铺$i", bounds = RectPx(40, 300 + i * 10, 900, 360 + i * 10), clickable = true) },
            surfaceFingerprint = "fp-109",
            windowSecurityState = WindowSecurityState.CONFIRMED_SAFE,
        )

        // Exact 14 -> 6 transition from this morning MUST trigger skeleton settle!
        assertTrue(isTransientLoadingSkeleton(step6Skeleton, step5))
        // 42 -> 6 also triggers
        assertTrue(isTransientLoadingSkeleton(step6Skeleton, step4))
        // 109 loaded page does NOT trigger
        assertFalse(isTransientLoadingSkeleton(step7Loaded, step5))
        // Permission dialog with 4 nodes does NOT trigger
        val permDialog = synthSurface(4, label0 = "始终允许")
        assertFalse(isTransientLoadingSkeleton(permDialog, step5))
        // Editable search bar page does NOT trigger
        val editable6 = synthSurface(6, editableAt0 = true, label0 = "搜索")
        assertFalse(isTransientLoadingSkeleton(editable6, step5))

        // Normalization guard: clickable non-editable search bar TYPE_TEXT -> valid L1 TAP passing Gate 2
        val tracker = UiStateDiffTracker()
        val gate2 = Gate2ActionVerifier(object : Clock { override fun monotonicNanos() = 1_000_000_000L })
        val wrapped = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long) = BrainResponse(
                proposal = ActionProposal(
                    actionId = "act-s7",
                    sessionId = "sess",
                    captureId = surface.captureId,
                    monotonicDeadlineNanos = deadlineNanos,
                    actionKind = ActionKind.TYPE_TEXT,
                    nodeId = "n0",
                    text = "咖啡",
                    expectedSurfaceFingerprint = surface.surfaceFingerprint,
                ),
                usage = TokenUsage(50, 10),
            )
        })
        val normalized = wrapped.invoke(step6Skeleton, "prompt", 5_000_000_000L)
        assertEquals(ActionKind.TAP, normalized.proposal.actionKind)
        assertEquals("n0", normalized.proposal.nodeId)
        assertEquals(500, normalized.proposal.xPx)
        assertEquals(155, normalized.proposal.yPx)
        assertNull(normalized.proposal.text)

        val g2 = gate2.verify(step6Skeleton, normalized.proposal)
        assertTrue(g2.accepted)
        assertEquals(RiskLevel.L1_LOW, g2.effectiveRiskLevel)

        // Destructive / checkout / sensitive nodes MUST NOT be normalized
        val destructiveSurface = synthSurface(4, editableAt0 = false, label0 = "清空购物车")
        val keptDestructive = wrapped.invoke(destructiveSurface, "prompt", 5_000_000_000L)
        assertEquals(ActionKind.TYPE_TEXT, keptDestructive.proposal.actionKind)
    }

    @Test
    fun `9 Meituan search results store cards cluster cleanly, keep sort tabs, tag top banner as ad, and avoid DUAL_GRID`() {
        val nodes = listOf(
            // Top giant brand banner [0,0,1080,829]
            n("n0", "品牌馆活动", bounds = RectPx(0, 0, 1080, 829), clickable = true),
            n("n1", null, bounds = RectPx(0, 539, 1080, 801), scrollable = true),
            n("n2", "品牌领神券", bounds = RectPx(28, 539, 535, 801), clickable = true),
            n("n3", "热门冰饮", bounds = RectPx(546, 539, 1053, 801), clickable = true),
            // Mid-screen sort bar [0,829,1080,949]
            n("n4", null, bounds = RectPx(23, 852, 289, 926), clickable = true, selected = true),
            n("n5", "综合排序", bounds = RectPx(92, 869, 224, 909)),
            n("n6", null, bounds = RectPx(300, 852, 516, 926), clickable = true),
            n("n7", "销量最高", bounds = RectPx(323, 869, 451, 909)),
            n("n8", null, bounds = RectPx(527, 852, 701, 926), clickable = true),
            n("n9", "评分最高", bounds = RectPx(550, 869, 678, 909)),
            // Store #1 [0,949,1080,1597] with horizontal 4-tile mini product preview strip
            n("n10", null, bounds = RectPx(0, 949, 1080, 1597), clickable = true),
            n("n11", "瑞幸咖啡(天河城店)", bounds = RectPx(200, 1040, 715, 1086)),
            n("n12", "4.9分", bounds = RectPx(211, 1097, 443, 1143)),
            n("n13", "月售 3000+", bounds = RectPx(479, 1097, 724, 1143)),
            n("n14", "起送¥20", bounds = RectPx(749, 1097, 975, 1143)),
            n("n15", null, bounds = RectPx(200, 1171, 1080, 1557), scrollable = true),
            n("n16", null, bounds = RectPx(200, 1171, 444, 1557), clickable = true),
            n("n17", "¥9.9", bounds = RectPx(200, 1512, 282, 1552)),
            n("n18", null, bounds = RectPx(444, 1171, 688, 1557), clickable = true),
            n("n19", "¥13.9", bounds = RectPx(444, 1512, 526, 1552)),
            n("n20", null, bounds = RectPx(932, 1171, 1080, 1557), clickable = true),
            // Store #2 [0,1597,1080,2258]
            n("n21", null, bounds = RectPx(0, 1597, 1080, 2258), clickable = true),
            n("n22", "库迪咖啡(体育西店)", bounds = RectPx(200, 1689, 692, 1735)),
            n("n23", "4.8分", bounds = RectPx(200, 1747, 389, 1793)),
            n("n24", "¥8.8", bounds = RectPx(200, 2050, 300, 2100)),
        )

        val clustered = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        assertEquals(UiLayoutMode.SINGLE_LIST, clustered.layout)
        assertTrue(clustered.isEffectiveListPage)
        assertNull(clustered.footer)
        assertTrue(clustered.extraControls.any { it.label == "综合排序" && it.nodeId == "n4" })
        assertTrue(clustered.extraControls.any { it.label == "评分最高" && it.nodeId == "n8" })
        assertEquals(3, clustered.cards.size)

        // Card 1: top ad banner tagged "广告"
        assertTrue(clustered.cards[0].tags.contains("广告"))
        assertEquals("n0", clustered.cards[0].action?.nodeId)

        // Card 2 & 3: store cards with OPEN pointing to container n10 / n21 (not mini tiles)
        assertEquals("瑞幸咖啡(天河城店)", clustered.cards[1].title)
        assertEquals(UiCardActionType.OPEN, clustered.cards[1].action?.type)
        assertEquals("n10", clustered.cards[1].action?.nodeId)
        assertTrue(clustered.cards[1].tags.contains("4.9分"))

        assertEquals("库迪咖啡(体育西店)", clustered.cards[2].title)
        assertEquals(UiCardActionType.OPEN, clustered.cards[2].action?.type)
        assertEquals("n21", clustered.cards[2].action?.nodeId)
    }

    @Test
    fun `10 BACK ping-pong across search and results triggers BACK_PING_PONG_DETECTED and clears on store entry`() {
        fun searchScreen(): ObservedSurface = ObservedSurface(
            captureId = "cap-search",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = (0 until 34).map { i ->
                n("n$i", if (i == 0) "冰美式" else "热搜$i", bounds = RectPx(40, 200 + i * 40, 900, 235 + i * 40), clickable = true, editable = i == 0)
            },
            surfaceFingerprint = "fp-search",
        )
        fun resultsScreen(fp: String): ObservedSurface = ObservedSurface(
            captureId = "cap-$fp",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("n0", null, bounds = RectPx(0, 949, 1080, 1597), clickable = true),
                n("n1", "瑞幸咖啡", bounds = RectPx(200, 1040, 715, 1086)),
                n("n2", "4.9分", bounds = RectPx(211, 1097, 443, 1143)),
                n("n3", null, bounds = RectPx(0, 1597, 1080, 2258), clickable = true),
                n("n4", "库迪咖啡", bounds = RectPx(200, 1689, 692, 1735)),
                n("n5", "4.8分", bounds = RectPx(200, 1747, 389, 1793)),
            ) + (6 until 60).map { i -> n("n$i", "商品$i", bounds = RectPx(200, 1200, 400, 1250)) },
            surfaceFingerprint = fp,
        )

        val tracker = UiStateDiffTracker(requireExecutionConfirmation = true)
        val captured = mutableListOf<String>()
        var replyAction = ActionProposal("a1", "s", "cap-search", 10L, ActionKind.TAP, nodeId = "n1")
        val wrapped = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                captured += prompt
                return BrainResponse(replyAction, TokenUsage(100, 20))
            }
        })

        // Step 4: Search page -> TAP search
        val sSearch = searchScreen()
        replyAction = ActionProposal("a4", "s", sSearch.captureId, 10L, ActionKind.TAP, nodeId = "n1")
        wrapped.invoke(sSearch, "TASK\n<SURFACE_DATA_x>search</SURFACE_DATA_x>", 10L)
        tracker.noteActionExecuted()

        // Step 5: Results page -> SlowBrain mistakenly presses BACK
        val sRes1 = resultsScreen("fp-res1")
        replyAction = ActionProposal("a5", "s", sRes1.captureId, 10L, ActionKind.BACK)
        wrapped.invoke(sRes1, "TASK\n<SURFACE_DATA_x>res1</SURFACE_DATA_x>", 10L)
        tracker.noteActionExecuted()

        // Step 6: Back on Search page -> TAP search again
        replyAction = ActionProposal("a6", "s", sSearch.captureId, 10L, ActionKind.TAP, nodeId = "n1")
        wrapped.invoke(sSearch, "TASK\n<SURFACE_DATA_x>search</SURFACE_DATA_x>", 10L)
        tracker.noteActionExecuted()

        // Step 7: Re-entered Results page -> MUST immediately inject BACK_PING_PONG_DETECTED!
        val sRes2 = resultsScreen("fp-res2")
        replyAction = ActionProposal("a7", "s", sRes2.captureId, 10L, ActionKind.TAP, nodeId = "n0")
        wrapped.invoke(sRes2, "TASK\n<SURFACE_DATA_x>res2</SURFACE_DATA_x>", 10L)
        val receipt = captured.last().lines().first { it.startsWith("STATE_DIFF_RECEIPT ") }
        assertTrue(receipt.contains("BACK_REVISITED"))
        assertTrue(receipt.contains("BACK_PING_PONG_DETECTED"))
        assertFalse(receipt.contains("瑞幸"))
    }

    @Test
    fun `11 localized prompt keeps systemTokens strictly within 150 to 1000 budget`() {
        val slice = DehydrationFirewall().wrapUntrustedText("商品列表")
        val prompt = CloudSlowBrainProtocol.prompt(
            taskGoal = "买冰美式",
            actionHistory = emptyList(),
            dehydrated = slice,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            deviceEnvironmentSummary = "locale=zh-CN region=CN tz=Asia/Shanghai currency=CNY",
        )
        val breakdown = CloudSlowBrainProtocol.analyzeStepPromptBreakdown(prompt)
        assertTrue(breakdown.systemTokens in 150..1_000, "localized systemTokens=${breakdown.systemTokens}")
    }

    @Test
    fun `12 Waimai secondary homepage captures 19_2 percent H search bar without false-matching menu titles`() {
        val waimaiNodes = listOf(
            n("n0", "返回", bounds = RectPx(24, 102, 126, 228), clickable = true),
            n("n1", "天津市滨海新区", bounds = RectPx(138, 130, 560, 200), clickable = true),
            // Waimai search capsule at y=351..450 (19.2% H!)
            n("n2", null, bounds = RectPx(36, 351, 1044, 450), clickable = true),
            // Feed store cards below
            n("n3", null, bounds = RectPx(0, 960, 1080, 1580), clickable = true),
            n("n4", "瑞幸咖啡", bounds = RectPx(200, 1040, 700, 1090)),
            n("n5", "4.9分", bounds = RectPx(200, 1100, 420, 1145)),
            n("n6", null, bounds = RectPx(0, 1600, 1080, 2220), clickable = true),
            n("n7", "库迪咖啡", bounds = RectPx(200, 1680, 700, 1730)),
            n("n8", "4.8分", bounds = RectPx(200, 1740, 420, 1785)),
        )
        val waimaiRes = UiCardClusterer.clusterPrunedNodes(waimaiNodes, 1080, 2340)
        assertEquals("n2", waimaiRes.inStoreSearchNodeId)
        assertEquals("n0", waimaiRes.backNodeId)
        assertTrue(waimaiRes.isEffectiveListPage)

        // Ensure menu item title sitting at y=390..445 in right column is NOT falsely picked as search bar
        val menuNodes = listOf(
            n("m0", "热销", bounds = RectPx(10, 400, 220, 500), clickable = true, selected = true),
            n("m1", "饮品", bounds = RectPx(10, 540, 220, 640), clickable = true),
            n("m2", "小食", bounds = RectPx(10, 680, 220, 780), clickable = true),
            n("m3", "香辣鸡腿堡", bounds = RectPx(280, 390, 960, 445), clickable = true),
            n("m4", "¥12.9", bounds = RectPx(280, 520, 440, 580)),
            n("m5", "+", bounds = RectPx(920, 515, 1020, 585), clickable = true),
            n("m6", "冰美式", bounds = RectPx(280, 700, 960, 755), clickable = true),
            n("m7", "¥9.9", bounds = RectPx(280, 830, 440, 890)),
            n("m8", "+", bounds = RectPx(920, 825, 1020, 895), clickable = true),
        )
        val menuRes = UiCardClusterer.clusterPrunedNodes(menuNodes, 1080, 2340)
        assertNull(menuRes.inStoreSearchNodeId)
        assertEquals(UiLayoutMode.SPLIT_LIST, menuRes.layout)
    }

    @Test
    fun `13 ColdStartAudioBuffer preserves opening speech FIFO within max cap and Sherpa VAD parameters are tuned`() {
        val buf = ColdStartAudioBuffer(maxSamples = 1_024)
        val c1 = FloatArray(512) { 0.1f }
        val c2 = FloatArray(512) { 0.2f }
        val c3 = FloatArray(512) { 0.3f }
        buf.append(c1)
        buf.append(c2)
        assertEquals(1_024, buf.totalSamples())

        // Overflow drops oldest chunk c1, keeping c2 and c3 in FIFO order
        buf.append(c3)
        assertEquals(1_024, buf.totalSamples())

        val drained = mutableListOf<Float>()
        buf.drainTo { chunk -> drained += chunk[0] }
        assertEquals(listOf(0.2f, 0.3f), drained)
        assertEquals(0, buf.totalSamples())

        assertEquals(0.38f, SherpaOnnxAsrEngine.VAD_THRESHOLD)
        assertEquals(0.15f, SherpaOnnxAsrEngine.VAD_MIN_SPEECH_SEC)
        assertEquals(0.9f, SherpaOnnxAsrEngine.VAD_MIN_SILENCE_DEFAULT_SEC)
        assertEquals(1.8f, SherpaOnnxAsrEngine.VAD_MIN_SILENCE_ELDER_SEC)
        assertEquals(180_000L, SherpaOnnxAsrEngine.IDLE_UNLOAD_MS)
        assertEquals(8, SherpaOnnxAsrEngine.PRE_ROLL_CHUNKS)

        val combined = SherpaOnnxAsrEngine.prependPreRoll(
            listOf(floatArrayOf(0.1f, 0.2f), floatArrayOf(0.3f)),
            floatArrayOf(0.4f, 0.5f),
        )
        assertEquals(listOf(0.1f, 0.2f, 0.3f, 0.4f, 0.5f), combined.toList())
    }

    @Test
    fun `14 dead tap gets one same-surface replan when remaining budget is sufficient`() {
        val surface = deadTapSurface()
        val tracker = UiStateDiffTracker()
        var calls = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                calls++
                val kind = if (calls == 4) ActionKind.BACK else ActionKind.TAP
                val nodeId = if (kind == ActionKind.TAP) "dead-control" else null
                return BrainResponse(
                    ActionProposal("dead-$calls", "session", surface.captureId, deadlineNanos, kind, nodeId = nodeId),
                    TokenUsage(10, 2),
                )
            }
        })
        prepareDeadTapBlock(tracker, backend, surface)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        val response = backend.invoke(surface, "task prompt", deadline)

        assertEquals(4, calls)
        assertEquals(ActionKind.BACK, response.proposal.actionKind)
        assertEquals(TokenUsage(20, 4), response.usage)
    }

    @Test
    fun `15 dead tap skips replan and clarifies when remaining budget is insufficient`() {
        val surface = deadTapSurface()
        val tracker = UiStateDiffTracker()
        var calls = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                calls++
                return BrainResponse(
                    ActionProposal("dead-$calls", "session", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "dead-control"),
                    TokenUsage(10, 2),
                )
            }
        })
        prepareDeadTapBlock(tracker, backend, surface)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        val response = backend.invoke(surface, "task prompt", deadline)

        assertEquals(3, calls)
        assertEquals(ActionKind.UNKNOWN, response.proposal.actionKind)
        assertTrue(response.proposal.metadata[CloudSlowBrainProtocol.META_CLARIFICATION_QUESTION]?.isNotBlank() == true)
        assertEquals(TokenUsage(10, 2), response.usage)
    }

    @Test
    fun `16 dead tap clarifies when the single replan also selects the blocked target`() {
        val surface = deadTapSurface()
        val tracker = UiStateDiffTracker()
        var calls = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                calls++
                return BrainResponse(
                    ActionProposal("dead-$calls", "session", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "dead-control"),
                    TokenUsage(10, 2),
                )
            }
        })
        prepareDeadTapBlock(tracker, backend, surface)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        val response = backend.invoke(surface, "task prompt", deadline)

        assertEquals(4, calls)
        assertEquals(ActionKind.UNKNOWN, response.proposal.actionKind)
        assertTrue(response.proposal.metadata[CloudSlowBrainProtocol.META_CLARIFICATION_QUESTION]?.isNotBlank() == true)
        assertEquals(TokenUsage(20, 4), response.usage)
    }

    @Test
    fun `17 Waimai 150-node homepage priority pruning preserves search bar icon and ignores bottom nav as cart footer`() {
        val searchIcon = AccessibilityTreePruner.Node(
            contentDescription = "搜索框",
            className = "android.widget.ImageView",
            bounds = AccessibilityTreePruner.RawBounds(72, 382, 110, 418),
        )
        val searchBar = raw(
            text = "霸王茶姬",
            clickable = true,
            bounds = AccessibilityTreePruner.RawBounds(36, 351, 1044, 450),
            children = listOf(
                searchIcon,
                raw("搜索", clickable = true, bounds = AccessibilityTreePruner.RawBounds(870, 351, 1044, 450)),
            ),
        )
        val feedCards = List(38) { idx ->
            val top = 500 + (idx % 6) * 260
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(24, top, 1056, top + 240),
                children = listOf(
                    raw("咖啡店 $idx", bounds = AccessibilityTreePruner.RawBounds(200, top + 20, 720, top + 70)),
                    raw("4.9分", bounds = AccessibilityTreePruner.RawBounds(200, top + 80, 360, top + 120)),
                    raw("起送 ¥20", bounds = AccessibilityTreePruner.RawBounds(380, top + 80, 560, top + 120)),
                    raw("配送 ¥3", bounds = AccessibilityTreePruner.RawBounds(580, top + 80, 760, top + 120)),
                ),
            )
        }
        val bottomNav = listOf("首页", "外卖", "神抢手", "我的").mapIndexed { idx, label ->
            val left = idx * 270
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(left, 2136, left + 270, 2271),
                children = listOf(
                    raw(label, bounds = AccessibilityTreePruner.RawBounds(left + 40, 2200, left + 230, 2255)),
                ),
            )
        }
        val root = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                raw(
                    scrollable = true,
                    bounds = AccessibilityTreePruner.RawBounds(0, 480, 1080, 2130),
                    children = feedCards,
                ),
                searchBar,
                raw(bounds = AccessibilityTreePruner.RawBounds(0, 2136, 1080, 2271), children = bottomNav),
            ),
        )

        val priority = checkNotNull(
            UiCardClusterer.selectPriorityNodesForPruning(root, maxDepth = 48, maxNodes = 128, viewportWidthPx = 1080, viewportHeightPx = 2340),
        )
        assertTrue(priority.containsKey(searchBar))
        assertTrue(priority.containsKey(searchIcon))

        val pruned = AccessibilityTreePruner(maxDepth = 48, maxNodes = 128)
            .prune(root, viewportWidthPx = 1080, viewportHeightPx = 2340, packageName = "com.sankuai.meituan")
        assertTrue(pruned.nodes.any { it.bounds == RectPx(36, 351, 1044, 450) && it.clickable })
        assertTrue(pruned.nodes.any { it.contentDescription == "搜索框" && it.bounds == RectPx(72, 382, 110, 418) })
        assertTrue(pruned.nodes.any { it.text == "神抢手" })

        val clustered = UiCardClusterer.clusterPrunedNodes(pruned.nodes, 1080, 2340)
        assertNotNull(clustered.inStoreSearchNodeId)
        assertEquals(RectPx(36, 351, 1044, 450), pruned.nodes.first { it.nodeId == clustered.inStoreSearchNodeId }.bounds)
        assertNull(clustered.footer)

        // Homepage bottom nav containing bare "购物车" alongside other nav tabs must not become a store cart footer.
        val navWithCartNodes = listOf(
            n("t0", "首页", bounds = RectPx(0, 2136, 270, 2271), clickable = true),
            n("t1", "神抢手", bounds = RectPx(270, 2136, 540, 2271), clickable = true),
            n("t2", "购物车", bounds = RectPx(540, 2136, 810, 2271), clickable = true),
            n("t3", "我的", bounds = RectPx(810, 2136, 1080, 2271), clickable = true),
            n("c0", "店铺A", bounds = RectPx(24, 520, 1056, 760), clickable = true),
            n("c1", "4.9分", bounds = RectPx(200, 600, 360, 640)),
            n("c2", "店铺B", bounds = RectPx(24, 800, 1056, 1040), clickable = true),
            n("c3", "4.8分", bounds = RectPx(200, 880, 360, 920)),
        )
        assertNull(UiCardClusterer.clusterPrunedNodes(navWithCartNodes, 1080, 2340).footer)
    }

    @Test
    fun `18 Meituan search results priority pruning keeps store cards and ignores peeking bottom row`() {
        val searchInput = AccessibilityTreePruner.Node(
            text = "美式咖啡",
            className = "android.widget.EditText",
            clickable = true,
            editable = true,
            semanticRole = "edit_text",
            bounds = AccessibilityTreePruner.RawBounds(153, 132, 844, 216),
        )
        val filterBar = raw(clickable = true, bounds = AccessibilityTreePruner.RawBounds(0, 246, 1080, 390))
        val targetStoreTitle = raw("瑞幸咖啡(测试店)", bounds = AccessibilityTreePruner.RawBounds(200, 480, 760, 540))
        val targetStorePrice = raw("标准美式 ¥12.9", bounds = AccessibilityTreePruner.RawBounds(200, 580, 620, 636))
        val storeCards = List(38) { idx ->
            val top = 460 + (idx % 5) * 320
            val titleNode = if (idx == 0) targetStoreTitle else raw("咖啡门店 $idx", bounds = AccessibilityTreePruner.RawBounds(200, top + 20, 760, top + 80))
            val priceNode = if (idx == 0) targetStorePrice else raw("美式 ¥${10 + idx}", bounds = AccessibilityTreePruner.RawBounds(200, top + 120, 620, top + 176))
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(24, top, 1056, top + 280),
                children = listOf(
                    titleNode,
                    raw("4.9分 起送 ¥15 配送 ¥2", bounds = AccessibilityTreePruner.RawBounds(200, top + 84, 860, top + 116)),
                    priceNode,
                ),
            )
        }
        val peekingRow = listOf(
            AccessibilityTreePruner.RawBounds(30, 2159, 195, 2340),
            AccessibilityTreePruner.RawBounds(219, 2159, 474, 2340),
            AccessibilityTreePruner.RawBounds(474, 2159, 729, 2340),
            AccessibilityTreePruner.RawBounds(729, 2159, 984, 2340),
        ).map { rect -> raw(clickable = true, bounds = rect) }
        val root = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(searchInput, filterBar) + storeCards + peekingRow,
        )

        val priority = checkNotNull(
            UiCardClusterer.selectPriorityNodesForPruning(root, maxDepth = 48, maxNodes = 128, viewportWidthPx = 1080, viewportHeightPx = 2340),
        )
        assertTrue(priority.containsKey(targetStoreTitle))
        assertTrue(priority.containsKey(targetStorePrice))

        val pruned = AccessibilityTreePruner(maxDepth = 48, maxNodes = 128).prune(
            root,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            packageName = "com.sankuai.meituan",
            shoppingHomepageAdStrip = true,
        )
        assertFalse(
            AccessibilityTreePruner.isShoppingDeliveryHomepage(
                "com.sankuai.meituan",
                pruned.nodes,
                viewportHeightPx = 2340,
                viewportWidthPx = 1080,
            ),
        )
        assertTrue(
            AccessibilityTreePruner.findStructuralBottomNavTabIndices(
                pruned.nodes,
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
            ).isEmpty(),
        )
        assertNull(UiCardClusterer.clusterPrunedNodes(pruned.nodes, 1080, 2340).footer)
        assertTrue(pruned.nodes.any { it.text == "瑞幸咖啡(测试店)" })
        assertTrue(pruned.nodes.any { it.text == "标准美式 ¥12.9" })
    }

    @Test
    fun `19 returning from store to editable-header Meituan search results blocks reopening same store card and replans`() {
        val searchResultsNodes = listOf(
            n("ed", "美式咖啡", bounds = RectPx(153, 132, 844, 216), clickable = true, editable = true),
            n("s1_box", bounds = RectPx(24, 460, 1056, 760), clickable = true),
            n("s1_name", "蜜雪冰城(测试一店)", bounds = RectPx(200, 480, 760, 540)),
            n("s1_meta", "4.9分 起送 ¥15 配送 ¥2", bounds = RectPx(200, 560, 860, 610)),
            n("s2_box", bounds = RectPx(24, 820, 1056, 1120), clickable = true),
            n("s2_name", "瑞幸咖啡(测试二店)", bounds = RectPx(200, 840, 760, 900)),
            n("s2_meta", "4.8分 起送 ¥15 免配送费", bounds = RectPx(200, 920, 860, 970)),
            n("s3_box", bounds = RectPx(24, 1180, 1056, 1480), clickable = true),
            n("s3_name", "库迪咖啡(测试三店)", bounds = RectPx(200, 1200, 760, 1260)),
            n("s3_meta", "4.7分 起送 ¥18 配送 ¥1", bounds = RectPx(200, 1280, 860, 1330)),
        )
        val resultsSurface = ObservedSurface(
            captureId = "res-1",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = searchResultsNodes,
            surfaceFingerprint = "fp-meituan-results",
        )
        val storeSurface = ObservedSurface(
            captureId = "store-1",
            monotonicNanos = 2L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("menu_title", "经典美式", bounds = RectPx(264, 1620, 820, 1690)),
                n("menu_price", "¥6.2", bounds = RectPx(264, 1870, 420, 1930)),
                n("menu_spec", "选规格", bounds = RectPx(897, 1876, 1035, 1942), clickable = true),
            ),
            surfaceFingerprint = "fp-meituan-store-1",
        )
        val returnedResults = resultsSurface.copy(captureId = "res-2", monotonicNanos = 3L)

        val tracker = UiStateDiffTracker()
        val seenPrompts = mutableListOf<String>()
        var call = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenPrompts += prompt
                call++
                val proposal = when (call) {
                    1 -> ActionProposal("p1", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s1_box", xPx = 540, yPx = 610)
                    2 -> ActionProposal("p2", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                    3 -> ActionProposal("p3", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s1_box", xPx = 540, yPx = 610)
                    else -> ActionProposal("p4", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s2_box", xPx = 540, yPx = 970)
                }
                return BrainResponse(proposal, TokenUsage(10, 2))
            }
        })

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        // Step 1: open store #1 from search results
        backend.invoke(resultsSurface, "task prompt", deadline)
        tracker.noteActionExecuted()
        // Step 2: back out from store #1
        backend.invoke(storeSurface, "task prompt", deadline)
        tracker.noteActionExecuted()
        // Step 3: back on search results -> LLM tries store #1 again -> blocked & replanned to store #2
        val response = backend.invoke(returnedResults, "task prompt", deadline)

        assertEquals(4, call)
        assertTrue(seenPrompts[2].contains("returned_from_store_card="))
        assertTrue(seenPrompts[2].contains("do_NOT_reopen_same_card"))
        assertTrue(seenPrompts[3].contains("DEAD_TAP_BLOCKED"))
        assertFalse(seenPrompts[3].contains("use TYPE_TEXT directly"))
        assertEquals("s2_box", response.proposal.nodeId)
    }

    @Test
    fun `20 in-store TYPE_TEXT preserves outer search-results rejected store block and replan fallback avoids empty-search prompt`() {
        val searchResultsNodes = listOf(
            n("ed", "美式咖啡", bounds = RectPx(153, 132, 844, 216), clickable = true, editable = true),
            n("s1_box", bounds = RectPx(24, 460, 1056, 760), clickable = true),
            n("s1_name", "蜜雪冰城(测试一店)", bounds = RectPx(200, 480, 760, 540)),
            n("s1_meta", "4.9分 起送 ¥17 配送 ¥0", bounds = RectPx(200, 560, 860, 610)),
            n("s2_box", bounds = RectPx(24, 820, 1056, 1120), clickable = true),
            n("s2_name", "瑞幸咖啡(测试二店)", bounds = RectPx(200, 840, 760, 900)),
            n("s2_meta", "4.8分 起送 ¥15 免配送费", bounds = RectPx(200, 920, 860, 970)),
            n("s3_box", bounds = RectPx(24, 1180, 1056, 1480), clickable = true),
            n("s3_name", "库迪咖啡(测试三店)", bounds = RectPx(200, 1200, 760, 1260)),
            n("s3_meta", "4.7分 起送 ¥18 配送 ¥1", bounds = RectPx(200, 1280, 860, 1330)),
        )
        val resultsSurface = ObservedSurface(
            captureId = "res-1",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = searchResultsNodes,
            surfaceFingerprint = "fp-meituan-results-20",
        )
        val storeMenuSurface = ObservedSurface(
            captureId = "store-menu",
            monotonicNanos = 2L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("in_search_btn", "搜索", bounds = RectPx(440, 123, 530, 213), clickable = true),
                n("menu_title", "经典美式", bounds = RectPx(264, 1620, 820, 1690)),
                n("menu_price", "¥6.2", bounds = RectPx(264, 1870, 420, 1930)),
                n("menu_spec", "选规格", bounds = RectPx(897, 1876, 1035, 1942), clickable = true),
            ),
            surfaceFingerprint = "fp-meituan-store-menu-20",
        )
        val storeSearchSurface = ObservedSurface(
            captureId = "store-search",
            monotonicNanos = 3L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("in_ed", "", bounds = RectPx(225, 108, 1044, 198), clickable = true, editable = true),
                n("item1", "经典美式", bounds = RectPx(264, 460, 820, 520)),
                n("price1", "¥6.2", bounds = RectPx(264, 540, 420, 600)),
                n("item2", "拿铁", bounds = RectPx(264, 720, 820, 780)),
                n("price2", "¥9.0", bounds = RectPx(264, 800, 420, 860)),
            ),
            surfaceFingerprint = "fp-meituan-store-search-20",
        )
        val returnedResults = resultsSurface.copy(captureId = "res-2", monotonicNanos = 6L)

        val tracker = UiStateDiffTracker()
        val seenPrompts = mutableListOf<String>()
        var call = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenPrompts += prompt
                call++
                val proposal = when (call) {
                    1 -> ActionProposal("p1", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s1_box", xPx = 540, yPx = 610)
                    2 -> ActionProposal("p2", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "in_search_btn", xPx = 485, yPx = 168)
                    3 -> ActionProposal("p3", "sess", surface.captureId, deadlineNanos, ActionKind.TYPE_TEXT, nodeId = "in_ed", text = "美式咖啡")
                    4 -> ActionProposal("p4", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                    5 -> ActionProposal("p5", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                    // Both initial and replan try Store #1 again
                    else -> ActionProposal("p$call", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s1_box", xPx = 540, yPx = 610)
                }
                return BrainResponse(proposal, TokenUsage(10, 2))
            }
        })

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        backend.invoke(resultsSurface, "task prompt", deadline)
        tracker.noteActionExecuted()
        backend.invoke(storeMenuSurface, "task prompt", deadline)
        tracker.noteActionExecuted()
        backend.invoke(storeSearchSurface, "task prompt", deadline)
        tracker.noteActionExecuted()
        backend.invoke(storeSearchSurface.copy(captureId = "store-search-results", monotonicNanos = 4L), "task prompt", deadline)
        tracker.noteActionExecuted()
        backend.invoke(storeMenuSurface.copy(captureId = "store-menu-2", monotonicNanos = 5L), "task prompt", deadline)
        tracker.noteActionExecuted()
        val response = backend.invoke(returnedResults, "task prompt", deadline)

        assertTrue(seenPrompts[5].contains("returned_from_store_card="))
        assertTrue(seenPrompts[5].contains("do_NOT_reopen_same_card"))
        val question = response.proposal.metadata[CloudSlowBrainProtocol.META_CLARIFICATION_QUESTION].orEmpty()
        assertFalse(question.contains("搜索输入框已打开但反复点击未输入关键词"), "Unexpected empty-search prompt: $question")
    }

    @Test
    fun `21 repeated in-store search without cart update triggers leave-store guard and blocks reopening in-store search`() {
        val resultsSurface = ObservedSurface(
            captureId = "res-21",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("ed", "美式咖啡", bounds = RectPx(153, 132, 844, 216), clickable = true, editable = true),
                n("s1_box", bounds = RectPx(24, 460, 1056, 760), clickable = true),
                n("s1_name", "沪上阿姨(测试店)", bounds = RectPx(200, 480, 760, 540)),
                n("s1_meta", "4.7分 起送 ¥20 配送 ¥0", bounds = RectPx(200, 560, 860, 610)),
                n("s2_box", bounds = RectPx(24, 820, 1056, 1120), clickable = true),
                n("s2_name", "瑞幸咖啡(测试店)", bounds = RectPx(200, 840, 760, 900)),
                n("s2_meta", "4.8分 起送 ¥15 免配送费", bounds = RectPx(200, 920, 860, 970)),
            ),
            surfaceFingerprint = "fp-results-21",
        )
        val storeMenuSurface = ObservedSurface(
            captureId = "menu-21",
            monotonicNanos = 2L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("in_search_btn", "搜索", bounds = RectPx(440, 123, 530, 213), clickable = true),
                n("menu_title", "经典美式", bounds = RectPx(264, 1620, 820, 1690)),
                n("menu_price", "¥10", bounds = RectPx(264, 1870, 420, 1930)),
                n("menu_spec", "选规格", bounds = RectPx(897, 1876, 1035, 1942), clickable = true),
            ),
            surfaceFingerprint = "fp-menu-21",
        )
        val storeSearchSurface = ObservedSurface(
            captureId = "search-21",
            monotonicNanos = 3L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("in_ed", "", bounds = RectPx(225, 108, 1044, 198), clickable = true, editable = true),
                n("item1", "经典美式", bounds = RectPx(264, 460, 820, 520)),
            ),
            surfaceFingerprint = "fp-in-search-21",
        )

        val tracker = UiStateDiffTracker()
        val seenPrompts = mutableListOf<String>()
        var call = 0
        val backend = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenPrompts += prompt
                call++
                val proposal = when (call) {
                    1 -> ActionProposal("p1", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "s1_box", xPx = 540, yPx = 610)
                    2 -> ActionProposal("p2", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "in_search_btn", xPx = 485, yPx = 168)
                    3 -> ActionProposal("p3", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                    4 -> ActionProposal("p4", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "in_search_btn", xPx = 485, yPx = 168)
                    5 -> ActionProposal("p5", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                    6 -> ActionProposal("p6", "sess", surface.captureId, deadlineNanos, ActionKind.TAP, nodeId = "in_search_btn", xPx = 485, yPx = 168)
                    else -> ActionProposal("p7", "sess", surface.captureId, deadlineNanos, ActionKind.BACK)
                }
                return BrainResponse(proposal, TokenUsage(10, 2))
            }
        })

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        backend.invoke(resultsSurface, "task prompt", deadline); tracker.noteActionExecuted()
        backend.invoke(storeMenuSurface, "task prompt", deadline); tracker.noteActionExecuted()
        backend.invoke(storeSearchSurface, "task prompt", deadline); tracker.noteActionExecuted()
        backend.invoke(storeMenuSurface.copy(captureId = "menu-21-b", monotonicNanos = 4L), "task prompt", deadline); tracker.noteActionExecuted()
        backend.invoke(storeSearchSurface.copy(captureId = "search-21-b", monotonicNanos = 5L), "task prompt", deadline); tracker.noteActionExecuted()
        val response = backend.invoke(storeMenuSurface.copy(captureId = "menu-21-c", monotonicNanos = 6L), "task prompt", deadline)

        assertTrue(seenPrompts[5].contains("in_store_no_match_cycles=2"))
        assertTrue(seenPrompts[5].contains("execute_BACK_to_leave_store_and_try_next_store"))
        assertTrue(seenPrompts[6].contains("DEAD_TAP_BLOCKED"))
        assertTrue(seenPrompts[6].contains("execute BACK to leave current store"))
        assertEquals(ActionKind.BACK, response.proposal.actionKind)
    }

    @Test
    fun `22 Waimai 150-node homepage priority pruning preserves top-left delivery address pill without hijacking search node`() {
        val addressText = AccessibilityTreePruner.Node(
            text = "示例小区·东门",
            className = "android.widget.TextView",
            clickable = false,
            bounds = AccessibilityTreePruner.RawBounds(80, 262, 310, 314),
        )
        val addressPill = raw(
            clickable = true,
            bounds = AccessibilityTreePruner.RawBounds(36, 250, 350, 326),
            children = listOf(addressText),
        )
        val searchIcon = AccessibilityTreePruner.Node(
            contentDescription = "搜索框",
            className = "android.widget.ImageView",
            bounds = AccessibilityTreePruner.RawBounds(72, 382, 110, 418),
        )
        val searchBar = raw(
            text = "咖啡",
            clickable = true,
            bounds = AccessibilityTreePruner.RawBounds(36, 351, 1044, 450),
            children = listOf(
                searchIcon,
                raw("搜索", clickable = true, bounds = AccessibilityTreePruner.RawBounds(870, 351, 1044, 450)),
            ),
        )
        val feedCards = List(38) { idx ->
            val top = 500 + (idx % 6) * 260
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(24, top, 1056, top + 240),
                children = listOf(
                    raw("咖啡店 $idx", bounds = AccessibilityTreePruner.RawBounds(200, top + 20, 720, top + 70)),
                    raw("4.9分", bounds = AccessibilityTreePruner.RawBounds(200, top + 80, 360, top + 120)),
                    raw("起送 ¥20", bounds = AccessibilityTreePruner.RawBounds(380, top + 80, 560, top + 120)),
                    raw("配送 ¥3", bounds = AccessibilityTreePruner.RawBounds(580, top + 80, 760, top + 120)),
                ),
            )
        }
        val bottomNav = listOf("外卖", "神券", "订单", "我的").mapIndexed { idx, label ->
            val left = idx * 270
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(left, 2136, left + 270, 2271),
                children = listOf(
                    raw(label, bounds = AccessibilityTreePruner.RawBounds(left + 40, 2200, left + 230, 2255)),
                ),
            )
        }
        val root = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                addressPill,
                raw("99+", clickable = true, bounds = AccessibilityTreePruner.RawBounds(960, 250, 1044, 326)),
                searchBar,
                raw(
                    scrollable = true,
                    bounds = AccessibilityTreePruner.RawBounds(0, 480, 1080, 2130),
                    children = feedCards,
                ),
                raw(bounds = AccessibilityTreePruner.RawBounds(0, 2136, 1080, 2271), children = bottomNav),
            ),
        )

        val priority = checkNotNull(
            UiCardClusterer.selectPriorityNodesForPruning(root, maxDepth = 48, maxNodes = 128, viewportWidthPx = 1080, viewportHeightPx = 2340),
        )
        assertTrue(priority.containsKey(addressText))
        assertTrue(priority.containsKey(addressPill))
        assertTrue(priority.containsKey(searchBar))
        assertTrue(priority.containsKey(searchIcon))

        val pruned = AccessibilityTreePruner(maxDepth = 48, maxNodes = 128).prune(
            root,
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            packageName = "com.sankuai.meituan",
            shoppingHomepageAdStrip = true,
        )
        assertTrue(pruned.nodes.any { it.text == "示例小区·东门" && it.bounds == RectPx(80, 262, 310, 314) })
        assertTrue(pruned.nodes.any { it.clickable && it.bounds == RectPx(36, 250, 350, 326) })
        assertTrue(pruned.nodes.any { it.clickable && it.bounds == RectPx(36, 351, 1044, 450) })

        val clustered = UiCardClusterer.clusterPrunedNodes(pruned.nodes, 1080, 2340)
        assertNotNull(clustered.inStoreSearchNodeId)
        assertEquals(RectPx(36, 351, 1044, 450), pruned.nodes.first { it.nodeId == clustered.inStoreSearchNodeId }.bounds)
    }

    @Test
    fun `23 tail-mounted Meituan cart drawer survives 128-node pruning and changes fingerprint`() {
        val leftCategories = List(10) { idx ->
            val top = 360 + idx * 140
            raw("分类$idx", clickable = true, bounds = AccessibilityTreePruner.RawBounds(0, top, 240, top + 120))
        }
        val menuCards = List(35) { idx ->
            val top = 360 + (idx % 6) * 290
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(260, top, 1056, top + 260),
                children = listOf(
                    raw("门店商品 $idx", bounds = AccessibilityTreePruner.RawBounds(420, top + 20, 880, top + 72)),
                    raw("¥${10 + idx}", bounds = AccessibilityTreePruner.RawBounds(420, top + 150, 560, top + 204)),
                    raw("+", clickable = true, bounds = AccessibilityTreePruner.RawBounds(950, top + 150, 1030, top + 210)),
                ),
            )
        }
        val closedFooter = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 2148, 1080, 2340),
            children = listOf(
                raw("¥21.9", bounds = AccessibilityTreePruner.RawBounds(210, 2173, 350, 2245)),
                raw("免配送费", bounds = AccessibilityTreePruner.RawBounds(210, 2254, 340, 2298)),
                raw("去结算", clickable = true, bounds = AccessibilityTreePruner.RawBounds(764, 2177, 1043, 2297)),
            ),
        )
        val cartDrawer = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 1194, 1080, 2148),
            children = listOf(
                raw("已加购商品", bounds = AccessibilityTreePruner.RawBounds(42, 1201, 297, 1274)),
                raw("清空", clickable = true, bounds = AccessibilityTreePruner.RawBounds(925, 1213, 1038, 1262)),
                raw("装入口袋1", bounds = AccessibilityTreePruner.RawBounds(111, 1411, 267, 1460)),
                raw("另需打包费￥2.0", bounds = AccessibilityTreePruner.RawBounds(285, 1412, 539, 1460)),
                raw("【单点不送】脆甜红苹果风味气泡美式", bounds = AccessibilityTreePruner.RawBounds(246, 1524, 890, 1581)),
                raw("¥8.9", bounds = AccessibilityTreePruner.RawBounds(258, 1655, 340, 1709)),
                raw("七喜冰美式", bounds = AccessibilityTreePruner.RawBounds(246, 1766, 446, 1823)),
                raw("¥11", bounds = AccessibilityTreePruner.RawBounds(258, 1897, 330, 1951)),
                AccessibilityTreePruner.Node(
                    contentDescription = "减少，已添加1份",
                    className = "android.view.ViewGroup",
                    clickable = true,
                    bounds = AccessibilityTreePruner.RawBounds(813, 1894, 918, 1960),
                ),
                AccessibilityTreePruner.Node(
                    contentDescription = "增加，已添加1份",
                    className = "android.view.ViewGroup",
                    clickable = true,
                    bounds = AccessibilityTreePruner.RawBounds(933, 1894, 1080, 1960),
                ),
            ),
        )
        val skuSheet = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 1000, 1080, 2340),
            children = listOf(
                raw("温度", bounds = AccessibilityTreePruner.RawBounds(42, 1120, 160, 1170)),
                raw("必选", bounds = AccessibilityTreePruner.RawBounds(170, 1120, 260, 1170)),
                raw("冰", clickable = true, bounds = AccessibilityTreePruner.RawBounds(42, 1200, 220, 1280)),
                raw("热", clickable = true, bounds = AccessibilityTreePruner.RawBounds(240, 1200, 420, 1280)),
                raw("选好了", clickable = true, bounds = AccessibilityTreePruner.RawBounds(720, 2180, 1040, 2290)),
            ),
        )

        val closedRoot = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(0, 360, 240, 2140), children = leftCategories),
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(260, 360, 1056, 2140), children = menuCards),
                closedFooter,
            ),
        )
        val openCartRoot = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(0, 360, 240, 2140), children = leftCategories),
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(260, 360, 1056, 2140), children = menuCards),
                cartDrawer,
                closedFooter,
            ),
        )
        val skuRoot = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = listOf(
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(0, 360, 240, 2140), children = leftCategories),
                raw(scrollable = true, bounds = AccessibilityTreePruner.RawBounds(260, 360, 1056, 2140), children = menuCards),
                skuSheet,
            ),
        )

        val pruner = AccessibilityTreePruner(maxDepth = 48, maxNodes = 128)
        val closedPruned = pruner.prune(closedRoot, 1080, 2340, packageName = "com.sankuai.meituan")
        val closedCluster = UiCardClusterer.clusterPrunedNodes(closedPruned.nodes, 1080, 2340)
        assertFalse(closedCluster.overlayDetected)
        assertTrue(closedCluster.isEffectiveListPage)

        val openCartPruned = pruner.prune(openCartRoot, 1080, 2340, packageName = "com.sankuai.meituan")
        val cartLabels = openCartPruned.nodes.flatMap { listOfNotNull(it.text, it.contentDescription) }
        assertTrue("已加购商品" in cartLabels)
        assertTrue("清空" in cartLabels)
        assertTrue("七喜冰美式" in cartLabels)
        assertTrue("减少，已添加1份" in cartLabels)
        assertTrue("去结算" in cartLabels)
        assertFalse("门店商品 5" in cartLabels)
        assertFalse("门店商品 10" in cartLabels)
        assertTrue(openCartPruned.nodes.size < 64)
        assertTrue(openCartPruned.surfaceFingerprint != closedPruned.surfaceFingerprint)
        assertTrue(UiCardClusterer.clusterPrunedNodes(openCartPruned.nodes, 1080, 2340).overlayDetected)

        val firewall = org.mobileagent.v2.kernel.DehydrationFirewall()
        val cartDehydrated = firewall.dehydrate(
            ObservedSurface(
                captureId = "c",
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = false,
                nodes = openCartPruned.nodes,
                surfaceFingerprint = openCartPruned.surfaceFingerprint,
            ),
        )
        val cartCompressed = CloudSlowBrainProtocol.compressSurfacePayloadForBudget(cartDehydrated.payload, null, prefixTokens = 1200)
        assertFalse("[TRUNCATED_TAIL_NODES]" in cartCompressed)
        assertTrue("已加购商品" in cartCompressed && "去结算" in cartCompressed)

        val skuPruned = pruner.prune(skuRoot, 1080, 2340, packageName = "com.sankuai.meituan")
        val skuLabels = skuPruned.nodes.flatMap { listOfNotNull(it.text, it.contentDescription) }
        assertTrue("必选" in skuLabels)
        assertTrue("温度" in skuLabels)
        assertTrue("冰" in skuLabels)
        assertTrue("选好了" in skuLabels)
        assertFalse("门店商品 5" in skuLabels)
        assertFalse("门店商品 10" in skuLabels)
        assertTrue(skuPruned.nodes.size < 64)
        assertTrue(skuPruned.surfaceFingerprint != closedPruned.surfaceFingerprint)
        assertTrue(UiCardClusterer.clusterPrunedNodes(skuPruned.nodes, 1080, 2340).overlayDetected)

        val skuDehydrated = firewall.dehydrate(
            ObservedSurface(
                captureId = "s",
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = false,
                nodes = skuPruned.nodes,
                surfaceFingerprint = skuPruned.surfaceFingerprint,
            ),
        )
        val skuCompressed = CloudSlowBrainProtocol.compressSurfacePayloadForBudget(skuDehydrated.payload, null, prefixTokens = 1200)
        assertFalse("[TRUNCATED_TAIL_NODES]" in skuCompressed)
        assertTrue("必选" in skuCompressed && "温度" in skuCompressed && "选好了" in skuCompressed)
    }

    @Test
    fun `24 priority 6 retains labeled menu nodes ahead of unlabeled clickable wrappers`() {
        val unlabeledWrappers = List(90) { idx ->
            val top = 400 + (idx % 12) * 140
            raw(clickable = true, bounds = AccessibilityTreePruner.RawBounds(260, top, 1040, top + 120))
        }
        val labeledMenus = List(20) { idx ->
            val top = 420 + (idx % 6) * 260
            raw(
                clickable = true,
                bounds = AccessibilityTreePruner.RawBounds(260, top, 1056, top + 240),
                children = listOf(
                    raw("门店美式 $idx", bounds = AccessibilityTreePruner.RawBounds(420, top + 20, 880, top + 72)),
                    raw("¥${12 + idx}", bounds = AccessibilityTreePruner.RawBounds(420, top + 150, 560, top + 204)),
                    raw("选规格", clickable = true, bounds = AccessibilityTreePruner.RawBounds(900, top + 150, 1030, top + 210)),
                ),
            )
        }
        val root = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340),
            children = unlabeledWrappers + labeledMenus,
        )
        val pruned = AccessibilityTreePruner(maxDepth = 48, maxNodes = 128).prune(
            root, 1080, 2340, packageName = "com.sankuai.meituan",
        )
        assertTrue(pruned.nodes.any { it.text == "门店美式 0" })
        assertTrue(pruned.nodes.any { it.text == "门店美式 19" })
        assertTrue(pruned.nodes.count { !it.text.isNullOrBlank() } >= 40)
    }

    @Test
    fun `25 search guide screen with editable input and history chips never collapses into card JSON`() {
        val nodes = listOf(
            n("back", "", bounds = RectPx(39, 135, 99, 201), clickable = true),
            n("ed", "", bounds = RectPx(156, 141, 876, 219), clickable = true, editable = true),
            n("btn", "搜索", bounds = RectPx(876, 126, 1032, 210), clickable = true),
            n("h_hdr", "历史搜索", bounds = RectPx(36, 375, 196, 432)),
            n("h1_box", "", bounds = RectPx(36, 456, 252, 546), clickable = true),
            n("h1_txt", "美式咖啡", bounds = RectPx(76, 476, 212, 525)),
            n("h2_box", "", bounds = RectPx(270, 456, 520, 546), clickable = true),
            n("h2_txt", "瑞幸咖啡", bounds = RectPx(310, 476, 480, 525)),
            n("hot_hdr", "猜你想搜", bounds = RectPx(36, 702, 196, 759)),
            n("hot1_box", "", bounds = RectPx(36, 783, 500, 960), clickable = true),
            n("hot1_txt", "冰美式特价", bounds = RectPx(60, 810, 320, 860)),
            n("hot1_price", "¥9.9", bounds = RectPx(60, 880, 180, 930)),
            n("hot2_box", "", bounds = RectPx(540, 783, 1020, 960), clickable = true),
            n("hot2_txt", "拿铁买一送一", bounds = RectPx(564, 810, 860, 860)),
            n("hot2_price", "¥9.9", bounds = RectPx(564, 880, 684, 930)),
        )
        val clustered = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        assertFalse(clustered.isEffectiveListPage)
        assertEquals(UiLayoutMode.GENERIC, clustered.layout)

        val surface = ObservedSurface(
            captureId = "sg-25",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = nodes,
            surfaceFingerprint = "fp-sg-25",
        )
        val dehydrated = DehydrationFirewall().dehydrate(surface)
        val prompt = CloudSlowBrainProtocol.prompt(
            taskGoal = "选一杯美式咖啡",
            actionHistory = emptyList(),
            dehydrated = dehydrated,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
        )
        assertTrue("editable=true" in prompt)
        assertTrue("美式咖啡" in prompt)
        assertFalse("\"cards\":[" in prompt)
    }

    @Test
    fun checkedStoreCardIsReportedAndBlockedAfterScrollShiftAndClearedOnNewSearch() {
        fun makeResults(captureId: String, fingerprint: String, shiftY: Int): ObservedSurface {
            val nodes = listOf(
                n("r_search", "美式咖啡", bounds = RectPx(120, 120, 960, 210), clickable = true),
                n("s1_box", null, bounds = RectPx(0, 300 + shiftY, 1080, 920 + shiftY), clickable = true),
                n("s1_name", "星光咖啡（研发店）", bounds = RectPx(200, 360 + shiftY, 720, 410 + shiftY)),
                n("s1_score", "4.9分", bounds = RectPx(200, 420 + shiftY, 400, 470 + shiftY)),
                n("s1_sales", "月售 3000+", bounds = RectPx(440, 420 + shiftY, 690, 470 + shiftY)),
                n("s1_meta", "起送¥15", bounds = RectPx(720, 420 + shiftY, 960, 470 + shiftY)),
                n("s1_item", "¥9.9", bounds = RectPx(200, 700 + shiftY, 320, 760 + shiftY)),
                n("s2_box", null, bounds = RectPx(0, 960 + shiftY, 1080, 1580 + shiftY), clickable = true),
                n("s2_name", "库迪咖啡（滨海店）", bounds = RectPx(200, 1020 + shiftY, 720, 1070 + shiftY)),
                n("s2_score", "4.8分", bounds = RectPx(200, 1080 + shiftY, 400, 1130 + shiftY)),
                n("s2_sales", "月售 2000+", bounds = RectPx(440, 1080 + shiftY, 690, 1130 + shiftY)),
                n("s2_meta", "起送¥15", bounds = RectPx(720, 1080 + shiftY, 960, 1130 + shiftY)),
                n("s2_item", "¥17", bounds = RectPx(200, 1360 + shiftY, 320, 1420 + shiftY)),
            )
            return ObservedSurface(
                captureId = captureId,
                monotonicNanos = 1L,
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "com.sankuai.meituan",
                viewportWidthPx = 1080,
                viewportHeightPx = 2340,
                isSecureFlagSuspected = false,
                nodes = nodes,
                surfaceFingerprint = fingerprint,
            )
        }

        val storePage = ObservedSurface(
            captureId = "store-1",
            monotonicNanos = 2L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("st_back", "返回", bounds = RectPx(24, 120, 114, 210), clickable = true),
                n("st_title", "星光咖啡（研发店）", bounds = RectPx(180, 120, 780, 210)),
                n("st_closed", "本店暂未营业", bounds = RectPx(180, 500, 600, 580)),
            ),
            surfaceFingerprint = "fp-store-1",
        )

        val tracker = UiStateDiffTracker(requireExecutionConfirmation = true)
        val results0 = makeResults("res-0", "fp-res-0", 0)
        val resultsShifted = makeResults("res-1", "fp-res-shifted", 220)
        val storeCard0 = UiCardClusterer.clusterPrunedNodes(results0.nodes, 1080, 2340).cards
            .first { it.title.contains("星光咖啡") }
        val storeCardShifted = UiCardClusterer.clusterPrunedNodes(resultsShifted.nodes, 1080, 2340).cards
            .first { it.title.contains("星光咖啡") }

        val queuedResponses = ArrayDeque<BrainResponse>()
        val seenPrompts = mutableListOf<String>()
        val delegate = object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenPrompts += prompt
                return queuedResponses.removeFirst()
            }
        }
        val wrapped = tracker.wrapBackend(delegate)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)

        fun tap(surface: ObservedSurface, nodeId: String) = BrainResponse(
            proposal = ActionProposal(
                actionId = "act-$nodeId-${surface.captureId}",
                sessionId = "s",
                captureId = surface.captureId,
                monotonicDeadlineNanos = deadline,
                actionKind = ActionKind.TAP,
                nodeId = nodeId,
                expectedSurfaceFingerprint = surface.surfaceFingerprint,
            ),
            usage = org.mobileagent.v2.spi.TokenUsage(10L, 5L),
            done = false,
            summary = null,
        )

        // Step 1: open store 1 from results0
        queuedResponses.addLast(tap(results0, storeCard0.openNodeId ?: "s1_box"))
        wrapped.invoke(results0, "TASK_GOAL\n买美式\n<SURFACE_DATA_a>res0</SURFACE_DATA_a>", deadline)
        tracker.noteActionExecuted()

        // Step 2: inside store 1, press BACK
        queuedResponses.addLast(
            BrainResponse(
                proposal = ActionProposal(
                    actionId = "act-back",
                    sessionId = "s",
                    captureId = storePage.captureId,
                    monotonicDeadlineNanos = deadline,
                    actionKind = ActionKind.BACK,
                    expectedSurfaceFingerprint = storePage.surfaceFingerprint,
                ),
                usage = org.mobileagent.v2.spi.TokenUsage(10L, 5L),
                done = false,
                summary = null,
            ),
        )
        wrapped.invoke(storePage, "TASK_GOAL\n买美式\n<SURFACE_DATA_b>store</SURFACE_DATA_b>", deadline)
        tracker.noteActionExecuted()

        // Step 3: back on shifted results list -> must emit checked_cards=<id> without leaking raw store name!
        // Trying to reopen store 1 must trigger DEAD_TAP_BLOCKED and replan to store 2.
        val store2Card = UiCardClusterer.clusterPrunedNodes(resultsShifted.nodes, 1080, 2340).cards
            .first { it.title.contains("库迪咖啡") }
        queuedResponses.addLast(tap(resultsShifted, storeCardShifted.openNodeId ?: "s1_box"))
        queuedResponses.addLast(tap(resultsShifted, store2Card.openNodeId ?: "s2_box"))
        val res = wrapped.invoke(resultsShifted, "TASK_GOAL\n买美式\n<SURFACE_DATA_c>shifted</SURFACE_DATA_c>", deadline)
        assertEquals(store2Card.openNodeId ?: "s2_box", res.proposal.nodeId)
        val firstPromptOnShifted = seenPrompts[2]
        assertTrue("checked_cards=${storeCardShifted.id}" in firstPromptOnShifted)
        assertFalse("星光咖啡" in firstPromptOnShifted)
        val replanPrompt = seenPrompts[3]
        assertTrue("DEAD_TAP_BLOCKED" in replanPrompt)
        assertTrue(storeCardShifted.id in replanPrompt)
        assertFalse("星光咖啡" in replanPrompt)
        tracker.noteActionExecuted()

        // Step 4: new TYPE_TEXT search clears checked store memory
        val searchBox = ObservedSurface(
            captureId = "search-open",
            monotonicNanos = 3L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(n("ed", "拿铁", bounds = RectPx(120, 120, 960, 210), clickable = true, editable = true)),
            surfaceFingerprint = "fp-search-open",
        )
        queuedResponses.addLast(
            BrainResponse(
                proposal = ActionProposal(
                    actionId = "act-type",
                    sessionId = "s",
                    captureId = searchBox.captureId,
                    monotonicDeadlineNanos = deadline,
                    actionKind = ActionKind.TYPE_TEXT,
                    nodeId = "ed",
                    text = "拿铁",
                    expectedSurfaceFingerprint = searchBox.surfaceFingerprint,
                ),
                usage = org.mobileagent.v2.spi.TokenUsage(10L, 5L),
                done = false,
                summary = null,
            ),
        )
        wrapped.invoke(searchBox, "TASK_GOAL\n买拿铁\n<SURFACE_DATA_d>search</SURFACE_DATA_d>", deadline)
        tracker.noteActionExecuted()

        queuedResponses.addLast(tap(resultsShifted, storeCardShifted.openNodeId ?: "s1_box"))
        val afterNewSearch = wrapped.invoke(resultsShifted, "TASK_GOAL\n买拿铁\n<SURFACE_DATA_e>newres</SURFACE_DATA_e>", deadline)
        assertEquals(storeCardShifted.openNodeId ?: "s1_box", afterNewSearch.proposal.nodeId)
        assertFalse("checked_cards=" in seenPrompts.last())
    }

    @Test
    fun `search history chip tap does not poison checked store tracking across debounced swipe retries`() {
        val tracker = UiStateDiffTracker(requireExecutionConfirmation = true)
        val queuedResponses = ArrayDeque<BrainResponse>()
        val seenPrompts = mutableListOf<String>()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60)
        val wrapped = tracker.wrapBackend(object : SlowBrainBackend {
            override fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse {
                seenPrompts += prompt
                return queuedResponses.removeFirst()
            }
        })

        fun tap(surface: ObservedSurface, nodeId: String) = BrainResponse(
            proposal = ActionProposal(
                actionId = "tap-$nodeId-${surface.captureId}",
                sessionId = "s",
                captureId = surface.captureId,
                monotonicDeadlineNanos = deadline,
                actionKind = ActionKind.TAP,
                nodeId = nodeId,
                expectedSurfaceFingerprint = surface.surfaceFingerprint,
            ),
            usage = TokenUsage(10L, 5L),
            done = false,
            summary = null,
        )

        // S09: search input page with history chip + hot recommendation cards (searchInput = true)
        val searchInputPage = ObservedSurface(
            captureId = "s09-search",
            monotonicNanos = 1L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("ed", "搜索", bounds = RectPx(120, 120, 860, 210), clickable = true, editable = true),
                n("chip", "美式咖啡", bounds = RectPx(36, 456, 252, 546), clickable = true),
                n("rec1", "瑞幸热卖", bounds = RectPx(30, 800, 500, 1100), clickable = true),
                n("rec1p", "¥9.9", bounds = RectPx(40, 1000, 200, 1060)),
                n("rec2", "库迪热卖", bounds = RectPx(560, 800, 1040, 1100), clickable = true),
                n("rec2p", "¥8.9", bounds = RectPx(580, 1000, 760, 1060)),
            ),
            surfaceFingerprint = "fp-s09",
        )
        queuedResponses.addLast(tap(searchInputPage, "chip"))
        wrapped.invoke(searchInputPage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s09>search</SURFACE_DATA_s09>", deadline)
        tracker.noteActionExecuted()

        // S10: GlobalSearchActivity with store A (c1) and store B (c2)
        val resultsPage = ObservedSurface(
            captureId = "s10-results",
            monotonicNanos = 2L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("s1_box", null, bounds = RectPx(0, 1140, 1080, 1600), clickable = true),
                n("s1_t", "星光咖啡（甲店）", bounds = RectPx(240, 1160, 780, 1220)),
                n("s1_m", "4.8分 月售 1200+", bounds = RectPx(240, 1230, 620, 1280)),
                n("s1_f", "起送¥20 配送¥3", bounds = RectPx(240, 1290, 620, 1340)),
                n("s2_box", null, bounds = RectPx(0, 1640, 1080, 2100), clickable = true),
                n("s2_t", "库迪咖啡（乙店）", bounds = RectPx(240, 1660, 780, 1720)),
                n("s2_m", "4.9分 月售 3000+", bounds = RectPx(240, 1730, 620, 1780)),
                n("s2_f", "起送¥15 配送¥0", bounds = RectPx(240, 1790, 620, 1840)),
            ),
            surfaceFingerprint = "fp-s10",
        )
        val cards = UiCardClusterer.clusterPrunedNodes(resultsPage.nodes, 1080, 2340).cards
        val store1 = cards.first { it.title.contains("星光咖啡") }
        val store2 = cards.first { it.title.contains("库迪咖啡") }
        queuedResponses.addLast(tap(resultsPage, store1.openNodeId ?: "s1_box"))
        wrapped.invoke(resultsPage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s10>results</SURFACE_DATA_s10>", deadline)
        tracker.noteActionExecuted()

        // S11: store A menu, proposal fails SURFACE_CHANGED (not executed)
        val storePage = ObservedSurface(
            captureId = "s11-store",
            monotonicNanos = 3L,
            mode = ExecutionMode.MODE_1_ACCESSIBILITY,
            packageName = "com.sankuai.meituan",
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            isSecureFlagSuspected = false,
            nodes = listOf(
                n("item1", "美式咖啡", bounds = RectPx(300, 500, 900, 580)),
                n("p1", "¥19", bounds = RectPx(300, 600, 480, 660)),
            ),
            surfaceFingerprint = "fp-s11",
        )
        queuedResponses.addLast(tap(storePage, "item1"))
        wrapped.invoke(storePage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s11>store</SURFACE_DATA_s11>", deadline)
        // Intentionally NO tracker.noteActionExecuted()

        // S12: BACK from store A
        queuedResponses.addLast(
            BrainResponse(
                proposal = ActionProposal(
                    actionId = "back-s12",
                    sessionId = "s",
                    captureId = storePage.captureId,
                    monotonicDeadlineNanos = deadline,
                    actionKind = ActionKind.BACK,
                    expectedSurfaceFingerprint = storePage.surfaceFingerprint,
                ),
                usage = TokenUsage(10L, 5L),
                done = false,
                summary = null,
            ),
        )
        wrapped.invoke(storePage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s12>store</SURFACE_DATA_s12>", deadline)
        tracker.noteActionExecuted()

        // S13: back on results -> must emit returned_from_store_card AND checked_cards=<store1.id>; proposes SWIPE that fails
        queuedResponses.addLast(
            BrainResponse(
                proposal = ActionProposal(
                    actionId = "swipe-s13",
                    sessionId = "s",
                    captureId = resultsPage.captureId,
                    monotonicDeadlineNanos = deadline,
                    actionKind = ActionKind.SWIPE,
                    xPx = 540,
                    yPx = 1800,
                    metadata = mapOf("endXPx" to "540", "endYPx" to "600"),
                    expectedSurfaceFingerprint = resultsPage.surfaceFingerprint,
                ),
                usage = TokenUsage(10L, 5L),
                done = false,
                summary = null,
            ),
        )
        wrapped.invoke(resultsPage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s13>results</SURFACE_DATA_s13>", deadline)
        assertTrue("returned_from_store_card" in seenPrompts.last())
        assertTrue("checked_cards=${store1.id}" in seenPrompts.last())
        // Intentionally NO tracker.noteActionExecuted() (L1_DYNAMIC_BANNER_TOLERATED)

        // S14: retry=debounced MUST still preserve checked_cards=<store1.id>, and re-tapping store1 MUST trigger DEAD_TAP_BLOCKED!
        queuedResponses.addLast(tap(resultsPage, store1.openNodeId ?: "s1_box"))
        queuedResponses.addLast(tap(resultsPage, store2.openNodeId ?: "s2_box"))
        val replanned = wrapped.invoke(resultsPage, "TASK_GOAL\n买美式\n<SURFACE_DATA_s14>results</SURFACE_DATA_s14>", deadline)
        assertEquals(store2.openNodeId ?: "s2_box", replanned.proposal.nodeId)
        val s14Prompt = seenPrompts[seenPrompts.size - 2]
        assertTrue("retry=debounced" in s14Prompt)
        assertTrue("checked_cards=${store1.id}" in s14Prompt)
        assertTrue("DEAD_TAP_BLOCKED" in seenPrompts.last())
    }

    @Test
    fun `search results store card preserves horizontal preview items and expanded price sort tabs`() {
        val nodes = listOf(
            n("ed", "美式咖啡", bounds = RectPx(120, 120, 860, 210), clickable = true, editable = true),
            n("st1", "综合排序▼", bounds = RectPx(30, 390, 260, 460), clickable = true),
            n("st2", "起送价最低", bounds = RectPx(280, 390, 520, 460), clickable = true),
            n("st3", "免配送费", bounds = RectPx(540, 390, 780, 460), clickable = true),
            n("st4", "价格最低", bounds = RectPx(800, 390, 1040, 460), clickable = true),
            // Store #1 with 3-tile horizontal preview rail
            n("s1", null, bounds = RectPx(0, 620, 1080, 1300), clickable = true),
            n("s1_title", "库迪咖啡(测试店)", bounds = RectPx(200, 650, 760, 710)),
            n("s1_meta", "4.9分 月售 3000+ 起送¥15 免配送费", bounds = RectPx(200, 720, 920, 770)),
            n("s1_rail", null, bounds = RectPx(200, 820, 1060, 1200), scrollable = true),
            n("s1_t1", null, bounds = RectPx(200, 820, 460, 1200), clickable = true),
            n("s1_t1_n", "经典美式", bounds = RectPx(210, 1040, 450, 1090)),
            n("s1_t1_p", "¥16", bounds = RectPx(210, 1110, 340, 1160)),
            n("s1_t2", null, bounds = RectPx(480, 820, 740, 1200), clickable = true),
            n("s1_t2_n", "生椰拿铁", bounds = RectPx(490, 1040, 730, 1090)),
            n("s1_t2_p", "¥19", bounds = RectPx(490, 1110, 620, 1160)),
            n("s1_t3", null, bounds = RectPx(760, 820, 1020, 1200), clickable = true),
            n("s1_t3_n", "焦糖玛奇朵", bounds = RectPx(770, 1040, 1010, 1090)),
            n("s1_t3_p", "¥22", bounds = RectPx(770, 1110, 900, 1160)),
            // Store #2
            n("s2", null, bounds = RectPx(0, 1340, 1080, 2000), clickable = true),
            n("s2_title", "瑞幸咖啡(测试店)", bounds = RectPx(200, 1370, 760, 1430)),
            n("s2_meta", "4.8分 月售 2000+ 起送¥20 配送¥3", bounds = RectPx(200, 1440, 920, 1490)),
            n("s2_p", "¥21", bounds = RectPx(200, 1600, 340, 1660)),
        )
        val clustered = UiCardClusterer.clusterPrunedNodes(nodes, 1080, 2340)
        val labels = clustered.extraControls.map { it.label }.toSet()
        assertTrue(labels.containsAll(setOf("综合排序▼", "起送价最低", "免配送费", "价格最低")))
        val store1 = clustered.cards.first { it.title.contains("库迪咖啡") }
        assertTrue(store1.isStore)
        assertEquals(UiCardActionType.OPEN, store1.action?.type)
        assertEquals("s1", store1.action?.nodeId)
        assertEquals(16.0, store1.price)
        assertEquals(3, store1.previews.size)
        assertEquals("经典美式", store1.previews[0].title)
        assertEquals(16.0, store1.previews[0].price)
        val fenced = UiCardClusterer.formatFencedCardPayload("n1", clustered)
        assertTrue(""""previews":[{"t":"经典美式","p":16},{"t":"生椰拿铁","p":19},{"t":"焦糖玛奇朵","p":22}]""" in fenced)

        // Stage-1 priority pruning (>128 nodes) keeps preview tile title & price nodes
        val s1RawRail = raw(
            bounds = AccessibilityTreePruner.RawBounds(200, 820, 1060, 1200),
            scrollable = true,
            children = listOf(
                raw(
                    bounds = AccessibilityTreePruner.RawBounds(200, 820, 460, 1200),
                    clickable = true,
                    children = listOf(
                        raw("经典美式", bounds = AccessibilityTreePruner.RawBounds(210, 1040, 450, 1090)),
                        raw("¥16", bounds = AccessibilityTreePruner.RawBounds(210, 1110, 340, 1160)),
                    ),
                ),
                raw(
                    bounds = AccessibilityTreePruner.RawBounds(480, 820, 740, 1200),
                    clickable = true,
                    children = listOf(
                        raw("生椰拿铁", bounds = AccessibilityTreePruner.RawBounds(490, 1040, 730, 1090)),
                        raw("¥19", bounds = AccessibilityTreePruner.RawBounds(490, 1110, 620, 1160)),
                    ),
                ),
            ),
        )
        val store1Raw = raw(
            bounds = AccessibilityTreePruner.RawBounds(0, 620, 1080, 1300),
            clickable = true,
            children = listOf(
                raw("库迪咖啡(测试店)", bounds = AccessibilityTreePruner.RawBounds(200, 650, 760, 710)),
                raw("4.9分 月售 3000+ 起送¥15 免配送费", bounds = AccessibilityTreePruner.RawBounds(200, 720, 920, 770)),
                s1RawRail,
            ),
        )
        val fillerCards = (0 until 25).map { i ->
            val t = 1350 + i * 250
            raw(
                bounds = AccessibilityTreePruner.RawBounds(0, t, 1080, t + 220),
                clickable = true,
                children = (0 until 6).map { j ->
                    raw("噪音$i-$j", bounds = AccessibilityTreePruner.RawBounds(200, t + 10 + j * 30, 600, t + 35 + j * 30))
                },
            )
        }
        val pruned = AccessibilityTreePruner(maxDepth = 48).prune(
            root = raw(bounds = AccessibilityTreePruner.RawBounds(0, 0, 1080, 2340), children = listOf(store1Raw) + fillerCards),
            viewportWidthPx = 1080,
            viewportHeightPx = 2340,
            packageName = "com.sankuai.meituan",
        )
        assertTrue(pruned.nodes.any { it.text == "经典美式" })
        assertTrue(pruned.nodes.any { it.text == "¥16" })
        assertTrue(pruned.nodes.any { it.text == "生椰拿铁" })
    }

    @Test
    fun `search page open sort dropdown overlay is detected so dropdown rows are not dropped`() {
        val dropdownNodes = listOf(
            // Underlying store cards still present in the accessibility tree.
            n("store1", "库迪咖啡(测试店)", bounds = RectPx(24, 520, 1056, 980), clickable = true),
            n("s1_meta", "4.8分 起送¥15 配送费¥1", bounds = RectPx(240, 620, 920, 680)),
            n("s1_price", "¥16", bounds = RectPx(240, 740, 380, 800)),
            n("store2", "瑞幸咖啡(测试店)", bounds = RectPx(24, 1020, 1056, 1480), clickable = true),
            n("s2_meta", "4.7分 起送¥20 配送费¥2", bounds = RectPx(240, 1120, 920, 1180)),
            n("s2_price", "¥14", bounds = RectPx(240, 1240, 380, 1300)),
            // Full-width clickable sort dropdown backdrop + 4 stacked uniform option rows.
            n("backdrop", bounds = RectPx(0, 449, 1080, 2340), clickable = true),
            n("opt1", bounds = RectPx(0, 449, 1080, 575), clickable = true),
            n("opt1_txt", "综合排序", bounds = RectPx(40, 480, 360, 540)),
            n("opt2", bounds = RectPx(0, 575, 1080, 701), clickable = true),
            n("opt2_txt", "销量最高", bounds = RectPx(40, 606, 360, 666)),
            n("opt3", bounds = RectPx(0, 701, 1080, 827), clickable = true),
            n("opt3_txt", "起送价最低", bounds = RectPx(40, 732, 360, 792)),
            n("opt4", bounds = RectPx(0, 827, 1080, 953), clickable = true),
            n("opt4_txt", "配送费最低", bounds = RectPx(40, 858, 360, 918)),
        )
        val openCluster = UiCardClusterer.clusterPrunedNodes(dropdownNodes, 1080, 2340)
        assertTrue(openCluster.overlayDetected)
        assertFalse(openCluster.isEffectiveListPage)

        // Ordinary store list without dropdown backdrop remains a normal list page.
        val listOnlyNodes = dropdownNodes.take(6)
        val listCluster = UiCardClusterer.clusterPrunedNodes(listOnlyNodes, 1080, 2340)
        assertFalse(listCluster.overlayDetected)
        assertTrue(listCluster.isEffectiveListPage)
    }

    private fun deadTapSurface() = ObservedSurface(
        captureId = "dead-tap-surface",
        monotonicNanos = 1L,
        mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "com.example.shop",
        viewportWidthPx = 1080,
        viewportHeightPx = 2340,
        isSecureFlagSuspected = false,
        nodes = listOf(n("dead-control", "普通按钮", bounds = RectPx(400, 700, 680, 820), clickable = true)),
        surfaceFingerprint = "dead-tap-fingerprint",
    )

    private fun prepareDeadTapBlock(
        tracker: UiStateDiffTracker,
        backend: SlowBrainBackend,
        surface: ObservedSurface,
    ) {
        repeat(2) {
            backend.invoke(surface, "task prompt", System.nanoTime() + TimeUnit.SECONDS.toNanos(60))
            tracker.noteActionExecuted()
        }
    }
}
