package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.security.MessageDigest

/** Prunes accessibility nodes in deterministic pre-order and preserves the original text for Gate 1. */
class AccessibilityTreePruner(
    val maxDepth: Int = 16,
    val maxNodes: Int = 128,
    val maxTextLength: Int = DEFAULT_MAX_TEXT_LENGTH,
) {
    init {
        require(maxDepth >= 0 && maxNodes >= 0 && maxTextLength >= 0)
    }

    data class RawBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    data class Node(
        val text: String? = null,
        val contentDescription: String? = null,
        val className: String? = null,
        val clickable: Boolean = false,
        val editable: Boolean = false,
        val password: Boolean = false,
        val bounds: RawBounds = RawBounds(0, 0, 0, 0),
        val semanticRole: String? = null,
        /** Whether this node contributes a [PrunedNode] to the model-visible surface. */
        val retainInSurface: Boolean = true,
        /** Whether this node's source text is retained for the pre-pruning Gate 1 scan. */
        val retainRawText: Boolean = true,
        val children: List<Node> = emptyList(),
        val enabled: Boolean = true,
        val checkable: Boolean = false,
        val checked: Boolean = false,
        val selected: Boolean = false,
        val scrollable: Boolean = false,
    )

    data class PruneResult(
        val nodes: List<PrunedNode>,
        val rawTextBytes: ByteArray,
        val surfaceFingerprint: String,
        internal val sourceNodes: List<Node>,
        val hiddenNodeBlockDetail: String? = null,
        val treeTruncated: Boolean = false,
        val localRiskNodes: List<PrunedNode> = emptyList(),
    ) {
        val rawTextByteCount: Int get() = rawTextBytes.size
        val rawText: String get() = rawTextBytes.decodeToString()
    }

    fun prune(
        root: Node?,
        viewportWidthPx: Int,
        viewportHeightPx: Int,
        packageName: String? = null,
        shoppingHomepageAdStrip: Boolean = false,
    ): PruneResult {
        require(viewportWidthPx > 0 && viewportHeightPx > 0)
        val raw = ByteArrayOutputStream()
        val retained = mutableListOf<PrunedNode>()
        val sources = mutableListOf<Node>()
        val prunedLocalNodes = mutableListOf<PrunedNode>()
        var hiddenNodeDetail: String? = null
        var truncated = false
        var bottomCtaWhitelistCount = 0
        val pending = ArrayDeque<Pair<Node, Int>>()
        root?.let { pending.addLast(it to 0) }
        var visited = 0
        while (pending.isNotEmpty()) {
            val (node, depth) = pending.removeLast()
            check(++visited <= MAX_CAPTURE_NODES) { "Accessibility capture exceeded its node limit" }
            val rawFields = if (node.retainRawText) {
                listOfNotNull(node.text, node.contentDescription, node.semanticRole)
            } else {
                emptyList()
            }
            for (field in rawFields) {
                val bytes = field.encodeToByteArray()
                check(bytes.size <= MAX_RAW_TEXT_BYTES - raw.size() - 1) {
                    "Accessibility capture exceeded its raw text limit"
                }
                if (raw.size() > 0) raw.write('\n'.code)
                raw.write(bytes)
            }
            if (node.retainInSurface && !isCollapsiblePassThroughContainer(node, depth)) {
                val clamped = node.bounds.clamp(viewportWidthPx, viewportHeightPx)
                val hasText = !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()
                if (hiddenNodeDetail == null && hasText && (clamped.width <= 0 || clamped.height <= 0)) {
                    hiddenNodeDetail = "HIDDEN_NODE(full#$visited, bounds=${clamped.left},${clamped.top},${clamped.right},${clamped.bottom})"
                }
                val billingWhitelist = DeceptiveBillingGuard.retainForBilling(node) && clamped.width > 0 && clamped.height > 0
                val bottomCtaWhitelist = !billingWhitelist &&
                    (retained.size >= maxNodes || depth > maxDepth) &&
                    bottomCtaWhitelistCount < MAX_BOTTOM_CTA_WHITELIST &&
                    retainBottomActionBarCta(node, clamped, viewportHeightPx, packageName)
                val keep = billingWhitelist || bottomCtaWhitelist || (depth <= maxDepth && retained.size < maxNodes)
                if (bottomCtaWhitelist) bottomCtaWhitelistCount++
                val pruned = PrunedNode(
                    nodeId = if (keep) "n${retained.size}" else "pruned#$visited",
                    text = retainedLabel(node.text, maxTextLength),
                    contentDescription = retainedLabel(node.contentDescription, maxTextLength),
                    className = node.className?.take(maxTextLength),
                    bounds = clamped,
                    clickable = node.clickable,
                    editable = node.editable,
                    sensitive = node.password,
                    semanticRole = node.semanticRole?.take(maxTextLength),
                    enabled = node.enabled,
                    checkable = node.checkable || node.checked,
                    checked = node.checked,
                    selected = node.selected,
                    scrollable = node.scrollable,
                )
                if (keep) {
                    retained += pruned
                    sources += node
                } else {
                    truncated = true
                    prunedLocalNodes += pruned
                }
            }
            check(node.children.size <= MAX_CAPTURE_NODES - visited - pending.size) {
                "Accessibility capture exceeded its node limit"
            }
            for (child in node.children.asReversed()) pending.addLast(child to depth + 1)
        }
        val priorityNodes = if (truncated && root != null && maxNodes >= 16) {
            UiCardClusterer.selectPriorityNodesForPruning(root, maxDepth, maxNodes, viewportWidthPx, viewportHeightPx)
        } else {
            null
        }
        if (priorityNodes != null && root != null) {
            retained.clear()
            sources.clear()
            prunedLocalNodes.clear()
            bottomCtaWhitelistCount = 0
            val rebuildPending = ArrayDeque<Pair<Node, Int>>()
            rebuildPending.addLast(root to 0)
            var rebuildVisited = 0
            while (rebuildPending.isNotEmpty()) {
                val (node, depth) = rebuildPending.removeLast()
                rebuildVisited++
                if (node.retainInSurface && !isCollapsiblePassThroughContainer(node, depth)) {
                    val clamped = node.bounds.clamp(viewportWidthPx, viewportHeightPx)
                    val billingWhitelist = DeceptiveBillingGuard.retainForBilling(node) && clamped.width > 0 && clamped.height > 0
                    val bottomCtaWhitelist = !billingWhitelist &&
                        bottomCtaWhitelistCount < MAX_BOTTOM_CTA_WHITELIST &&
                        retainBottomActionBarCta(node, clamped, viewportHeightPx, packageName)
                    val keep = billingWhitelist || bottomCtaWhitelist ||
                        (depth <= maxDepth && retained.size < maxNodes && priorityNodes.containsKey(node))
                    if (bottomCtaWhitelist) bottomCtaWhitelistCount++
                    val pruned = PrunedNode(
                        nodeId = if (keep) "n${retained.size}" else "pruned#$rebuildVisited",
                        text = retainedLabel(node.text, maxTextLength),
                        contentDescription = retainedLabel(node.contentDescription, maxTextLength),
                        className = node.className?.take(maxTextLength),
                        bounds = clamped,
                        clickable = node.clickable,
                        editable = node.editable,
                        sensitive = node.password,
                        semanticRole = node.semanticRole?.take(maxTextLength),
                        enabled = node.enabled,
                        checkable = node.checkable || node.checked,
                        checked = node.checked,
                        selected = node.selected,
                        scrollable = node.scrollable,
                    )
                    if (keep) {
                        retained += pruned
                        sources += node
                    } else {
                        prunedLocalNodes += pruned
                    }
                }
                for (child in node.children.asReversed()) rebuildPending.addLast(child to depth + 1)
            }
        }
        val (finalNodes, finalSources, extraRiskNodes) = if (
            shoppingHomepageAdStrip &&
            packageName != null &&
            isShoppingDeliveryHomepage(packageName, retained, viewportHeightPx, viewportWidthPx)
        ) {
            stripShoppingHomepageAds(retained, sources, viewportWidthPx, viewportHeightPx)
        } else if (
            shoppingHomepageAdStrip &&
            packageName != null &&
            packageName in SHOPPING_DELIVERY_HOMEPAGE_PACKAGES
        ) {
            stripShoppingSearchTopAdBanner(retained, sources, viewportWidthPx, viewportHeightPx)
        } else {
            Triple(retained.toList(), sources.toList(), emptyList())
        }
        if (extraRiskNodes.isNotEmpty()) {
            prunedLocalNodes += extraRiskNodes
        }
        return PruneResult(
            nodes = finalNodes,
            rawTextBytes = raw.toByteArray(),
            surfaceFingerprint = fingerprint(finalNodes, viewportWidthPx, viewportHeightPx),
            sourceNodes = finalSources,
            hiddenNodeBlockDetail = hiddenNodeDetail,
            treeTruncated = truncated,
            localRiskNodes = prunedLocalNodes.toList(),
        )
    }

    private fun fingerprint(nodes: List<PrunedNode>, width: Int, height: Int): String {
        val filterTransient = nodes.size >= MIN_NODES_FOR_DYNAMIC_DEBOUNCE
        val debounceMediaHeader = nodes.size >= MIN_NODES_FOR_MEDIA_HEADER_DEBOUNCE
        val heroCarousels = if (debounceMediaHeader) {
            nodes.filter { n ->
                n.scrollable &&
                    n.bounds.top <= (height * 2) / 100 &&
                    n.bounds.width >= (width * 90) / 100 &&
                    n.bounds.height in ((height * 18) / 100)..((height * 38) / 100)
            }.map { it.bounds }
        } else emptyList()
        val horizontalMarquees = if (debounceMediaHeader) {
            nodes.filter { n ->
                n.scrollable &&
                    n.bounds.top <= (height * 55) / 100 &&
                    n.bounds.height in 1..((height * 6) / 100) &&
                    n.bounds.width >= n.bounds.height * 3
            }.map { it.bounds }
        } else emptyList()
        val stableNodes = nodes.filterNot { node ->
            isStorageTelemetryNode(node) ||
                (filterTransient && isTransientDynamicBadgeNode(node)) ||
                isHeroMediaOverlayControl(node, heroCarousels, height)
        }
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(width)
            output.writeInt(height)
            output.writeInt(stableNodes.size)
            for (node in stableNodes) {
                val storageTelemetry = hasStorageTelemetryField(node)
                val stableText = normalizeFingerprintField(node, node.text, width, height, nodes.size)
                val stableDesc = normalizeFingerprintField(node, node.contentDescription, width, height, nodes.size)
                val quantizeJitter = !storageTelemetry && shouldQuantizeDynamicCardBounds(node, width, height, nodes.size)
                val marquee = if (!storageTelemetry && horizontalMarquees.isNotEmpty() && isNonInteractiveUnprotected(node)) {
                    horizontalMarquees.firstOrNull { m ->
                        node.bounds.top >= m.top - 8 &&
                            node.bounds.bottom <= m.bottom + 8 &&
                            node.bounds.left >= m.left - width / 2 &&
                            node.bounds.right <= m.right + width / 2
                    }
                } else null
                for (field in listOf(stableText, stableDesc, node.className, node.semanticRole)) {
                    val encoded = field?.encodeToByteArray()
                    output.writeInt(encoded?.size ?: -1)
                    if (encoded != null) output.write(encoded)
                }
                output.writeInt(if (storageTelemetry) 0 else if (marquee != null) marquee.left else if (quantizeJitter) quantizePx(node.bounds.left) else node.bounds.left)
                output.writeInt(if (storageTelemetry) 0 else if (quantizeJitter) quantizePx(node.bounds.top) else node.bounds.top)
                output.writeInt(if (storageTelemetry) 0 else if (marquee != null) marquee.right else if (quantizeJitter) quantizePx(node.bounds.right) else node.bounds.right)
                output.writeInt(if (storageTelemetry) 0 else if (quantizeJitter) quantizePx(node.bounds.bottom) else node.bounds.bottom)
                output.writeBoolean(node.clickable)
                output.writeBoolean(node.editable)
                output.writeBoolean(node.sensitive)
                output.writeBoolean(node.checkable)
                output.writeBoolean(node.checked)
            }
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    companion object {
        internal const val DEFAULT_MAX_TEXT_LENGTH = 512
        internal const val MAX_CAPTURE_NODES = 4_096
        internal const val MAX_RAW_TEXT_BYTES = 1_048_576
        private const val MIN_NODES_FOR_DYNAMIC_DEBOUNCE = 6
        private const val MIN_NODES_FOR_MEDIA_HEADER_DEBOUNCE = 24
        private const val MAX_SEARCH_HOTWORD_LENGTH = 24

        private val PROTECTED_FINGERPRINT_TEXT = Regex(
            "[¥￥\$]|\\d\\s*(?:元|块|人民币|美元|USD|CNY)|" +
                "支付|付款|扣费|扣款|续费|续保|免密|先用后付|先享后付|先试后付|搭售|运费险|延保|默认勾选|" +
                "结算|下单|提交订单|确认订单|买单|充值|转账|提现|" +
                "登录|注册|密码|验证码|安全验证|权限|允许|拒绝|同意|授权|勾选|起送|凑单|售罄|必选|安装|下载|apk|" +
                "\\b(?:pay|checkout|order|charge|renew|billing|password|otp|login|allow|deny|install|apk)\\b",
            RegexOption.IGNORE_CASE,
        )
        private val VOLATILE_CLOCK_OR_ETA = Regex(
            "(?:\\b\\d{1,2}:\\d{2}(?::\\d{2})?\\b|" +
                "\\d+\\s*天\\s*\\d+\\s*(?:小时|时)|" +
                "(?:预计|约|剩余|倒计时|距(?:结束|开始|开抢))?\\s*\\d+(?:\\.\\d+)?\\s*(?:小时|分钟|分|秒)(?:后|到达|跳过|结束)?|" +
                "\\b\\d+\\s*(?:min|mins|sec|secs|s|h)\\b)",
            RegexOption.IGNORE_CASE,
        )
        private val VOLATILE_DISTANCE = Regex(
            "(?:距[离您]?\\s*)?\\d+(?:\\.\\d+)?\\s*(?:公里|千米|米|km|m)(?![a-zA-Z0-9])",
            RegexOption.IGNORE_CASE,
        )
        private val VOLATILE_LIVE_COUNTER = Regex(
            "(?:(?:已售|月售|热销)\\s*\\d+(?:\\.\\d+)?[万千wWkK]?\\+?|" +
                "已抢\\s*\\d{1,3}%|" +
                "仅剩\\s*\\d+\\s*件|" +
                "\\d+(?:\\.\\d+)?[万千wWkK]?\\+?\\s*(?:人正在看|人看过|人浏览|人在逛|观看|条评价)|" +
                "(?<![0-9.])\\d{1,2}\\s*/\\s*\\d{1,2}(?![0-9.]))",
            RegexOption.IGNORE_CASE,
        )
        private val VOLATILE_RIDE_TELEMETRY = Regex(
            "(?:附近(?:有)?\\s*\\d+\\s*辆(?:车|快车|出租车|专车|网约车)|" +
                "最快\\s*\\d+\\s*分钟(?:上车|接驾|到达)?|" +
                "预计\\s*\\d+\\s*分钟(?:上车|接驾|到达)?|" +
                "应答约\\s*\\d+\\s*秒|" +
                "已选\\s*\\d+\\s*个车型|" +
                "排队\\s*\\d+\\s*人|" +
                "正在(?:定位|获取位置|搜索附近车辆)|" +
                "安全出行|后排落座|全程录音|行程分享|紧急报警|一键报警|系好安全带|夜间出行|安心护航|行程守护|" +
                "五折畅行|好礼天天抽|冬意渐浓)",
            RegexOption.IGNORE_CASE,
        )
        private val VOLATILE_DYNAMIC_BADGE = Regex(
            "(?:直播中|直播|美团直播|京东直播|刚刚有人下单|正在热抢|重磅新品|领京豆|即将消失|免单吃|天天有低价|" +
                "秒杀|限时抢购|超级补贴|国家补贴|特价团|百亿补贴|广告|热点|热搜|限时低价|新人礼|超低价|常买的品牌|" +
                "好评率\\s*\\d{1,3}%|\\d{1,3}%\\s*好评|半年售\\s*\\d+(?:\\.\\d+)?[万千wWkK]?\\+?|已抢\\s*\\d+(?:\\.\\d+)?[万千wWkK]?\\+?)",
            RegexOption.IGNORE_CASE,
        )
        private const val STORAGE_MEASURE_PATTERN =
            "(?:\\d+(?:\\.\\d+)?\\s*(?:[KMGT]i?B|B|bytes?)(?:\\s+(?:used|total|free|available))?|" +
                "\\d{1,3}(?:\\.\\d+)?\\s*%(?:\\s+(?:used|total|free|available))?)"
        private val VOLATILE_STORAGE_TELEMETRY = Regex(
            "^(?:calculating(?:…|\\.{3})?|正在(?:计算|统计)(?:…|\\.{3})?|${STORAGE_MEASURE_PATTERN})" +
                "(?:\\s*(?:out\\s+of|of|/|[-–—·•|,])\\s*${STORAGE_MEASURE_PATTERN})*$",
            RegexOption.IGNORE_CASE,
        )
        private const val DYNAMIC_CARD_BOUNDS_QUANTUM_PX = 8
        private const val MAX_BOTTOM_CTA_WHITELIST = 16
        private val BOTTOM_ACTION_BAR_CTA = Regex(
            "(?:打车|立即打车|呼叫快车|确认呼叫|在这下车|去打车|导航|路线|" +
                "加入购物车|去结算|结算|提交订单|立即购买|立即下单|选规格|选好了|确认下单)",
            RegexOption.IGNORE_CASE,
        )
        private val STORE_MENU_ACTION_CTA = Regex(
            "(?:选规格|选好了|加入购物车|加购|去结算|搜本店|店内搜索|搜索店内|^[+＋]$)",
            RegexOption.IGNORE_CASE,
        )
        private val RIDE_DESTINATION_ENTRY = Regex("(?:你要去哪儿|输入目的地|请输入终点)")

        internal val SHOPPING_DELIVERY_HOMEPAGE_PACKAGES = setOf(
            "com.sankuai.meituan",
            "com.sankuai.meituan.takeoutnew",
            "com.jingdong.app.mall",
            "com.jd.jdlite",
            "me.ele",
        )
        private val HARD_NON_HOMEPAGE_MARKERS = Regex(
            "(?:加入购物车|去结算|提交订单|确认订单|立即支付|选规格|店铺评价|商品详情)",
            RegexOption.IGNORE_CASE,
        )
        private val BRAND_SELF_RUN_MARKER = Regex("品牌自营")
        private val SEARCH_SORT_MARKERS = Regex("^(?:综合排序|销量最高|评分最高)$")
        internal val HOMEPAGE_BOTTOM_NAV_LABELS = Regex(
            "^(?:首页|外卖|超市|购物车|我的|消息|分类|闪购|秒送|团购|逛|新品|点餐|订单|会员|神抢手|神券|拼好饭|特价团|精选|发现|美食)(?:\\s*\\d+\\+?)?$",
        )
        private val SEARCH_ICON_LABEL = Regex("^(?:搜索框|搜索|search)$", RegexOption.IGNORE_CASE)
        private val HOMEPAGE_POPUP_DISMISS = Regex(
            "(?:^[×✕✖xX]$|关闭弹窗|关闭广告|跳过广告|^关闭$|^跳过$|^取消$|^暂不$|^以后再说$|^我知道了$|^不再提示$|^close$|^skip$|^dismiss$)",
            RegexOption.IGNORE_CASE,
        )
        private val HOMEPAGE_TOP_SEARCH_OR_ENTRY = Regex(
            "(?:搜索|搜一搜|搜商品|搜商家|搜好物|外卖|闪购|秒送|美食|超市便利|search)",
            RegexOption.IGNORE_CASE,
        )
        private val HOMEPAGE_AD_OR_FEED_NOISE = Regex(
            "(?:广告|推广|直播|秒杀|百亿补贴|领券|领京豆|新人礼|特价团|猜你喜欢|为你推荐|热抢|免单|补贴|Sponsored)",
            RegexOption.IGNORE_CASE,
        )
        internal val HOMEPAGE_ADDRESS_NAV_EXCLUDE = Regex(
            "^(?:外卖|首页|自取|到店|团购|闪购|秒送|买菜|超市|美食|推荐|关注|附近|发现|消息|通知|订单|购物车|我的|搜索|搜一搜|搜索框|返回|取消|关闭|切换|更多|全部|筛选|特价|神券|拼好饭|点菜|评价|商家|search)(?:\\s*\\d+\\+?)?$",
            RegexOption.IGNORE_CASE,
        )
        internal val HOMEPAGE_ADDRESS_NOISE = Regex(
            "^(?:\\d+\\+?|\\d{1,2}:\\d{2}|\\d+°[CF]?)$|[¥￥]\\s*\\d|满\\s*\\d+\\s*减\\s*\\d+|广告|推广|补贴|秒杀|领券|红包|免单|直播|年度报告|热搜|新人礼|特价团|百亿补贴|会员|签到|客服",
            RegexOption.IGNORE_CASE,
        )
        internal val HOMEPAGE_ADDRESS_LOCATION_HINT = Regex(
            "(?:省|市|区|路|街|大道|广场|大厦|小区|园|郡|湾|府|苑|里|村|号|楼|送至|定位|地址)",
        )

        internal fun isTopDeliveryAddressCandidate(
            bounds: RectPx,
            label: String,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
            addressMaxBottom: Int,
        ): Boolean {
            val topMinY = (viewportHeightPx * 3) / 100
            val trimmed = label.trim()
            return trimmed.length in 2..36 &&
                bounds.top >= topMinY &&
                bounds.bottom <= addressMaxBottom &&
                bounds.left <= (viewportWidthPx * 35) / 100 &&
                bounds.right <= (viewportWidthPx * 85) / 100 &&
                bounds.width in ((viewportWidthPx * 6) / 100)..((viewportWidthPx * 80) / 100) &&
                bounds.height in 1..((viewportHeightPx * 8) / 100) &&
                !HOMEPAGE_ADDRESS_NAV_EXCLUDE.matches(trimmed) &&
                !HOMEPAGE_ADDRESS_NOISE.containsMatchIn(trimmed) &&
                !HOMEPAGE_AD_OR_FEED_NOISE.containsMatchIn(trimmed) &&
                !SEARCH_ICON_LABEL.matches(trimmed)
        }

        internal fun findStructuralBottomNavTabIndices(
            nodes: List<PrunedNode>,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
        ): Set<Int> {
            val bottomCutoff = (viewportHeightPx * 82) / 100
            val maxTabHeight = (viewportHeightPx * 12) / 100
            val minTabWidth = (viewportWidthPx * 15) / 100
            val maxTabWidth = (viewportWidthPx * 30) / 100
            val rowTolY = (viewportHeightPx * 3) / 100
            val colMinGapX = (viewportWidthPx * 12) / 100
            val candidates = nodes.withIndex().filter { (_, n) ->
                n.clickable &&
                    n.bounds.top >= bottomCutoff &&
                    n.bounds.height in 1..maxTabHeight &&
                    n.bounds.width in minTabWidth..maxTabWidth
            }
            if (candidates.size < 3) return emptySet()
            var bestRow: List<IndexedValue<PrunedNode>> = emptyList()
            for (anchor in candidates) {
                val anchorCy = anchor.value.bounds.top + anchor.value.bounds.height / 2
                val row = candidates.filter { cand ->
                    val cy = cand.value.bounds.top + cand.value.bounds.height / 2
                    kotlin.math.abs(cy - anchorCy) <= rowTolY
                }.sortedBy { it.value.bounds.left }
                val distinctCols = mutableListOf<IndexedValue<PrunedNode>>()
                for (item in row) {
                    val cx = item.value.bounds.left + item.value.bounds.width / 2
                    if (distinctCols.none { prev ->
                            val pcx = prev.value.bounds.left + prev.value.bounds.width / 2
                            kotlin.math.abs(cx - pcx) < colMinGapX
                        }
                    ) {
                        distinctCols += item
                    }
                }
                if (distinctCols.size in 3..5 && distinctCols.size > bestRow.size) {
                    val widths = distinctCols.map { it.value.bounds.width }
                    val heights = distinctCols.map { it.value.bounds.height }
                    val firstLeft = distinctCols.first().value.bounds.left
                    val lastRight = distinctCols.last().value.bounds.right
                    val isFullWidthUniformBar =
                        firstLeft <= (viewportWidthPx * 2) / 100 &&
                            lastRight >= (viewportWidthPx * 95) / 100 &&
                            widths.max() - widths.min() <= (viewportWidthPx * 6) / 100 &&
                            heights.max() - heights.min() <= (viewportHeightPx * 2) / 100 &&
                            widths.sum() >= (viewportWidthPx * 88) / 100
                    if (isFullWidthUniformBar) {
                        bestRow = distinctCols
                    }
                }
            }
            return bestRow.mapTo(HashSet()) { it.index }
        }

        internal fun isShoppingDeliveryHomepage(
            packageName: String,
            nodes: List<PrunedNode>,
            viewportHeightPx: Int,
            viewportWidthPx: Int = 1080,
        ): Boolean {
            if (packageName !in SHOPPING_DELIVERY_HOMEPAGE_PACKAGES || nodes.size < 4 || viewportHeightPx <= 0) {
                return false
            }
            val topMinY = (viewportHeightPx * 3) / 100
            val topCutoff = (viewportHeightPx * 28) / 100
            val searchBandMaxY = (viewportHeightPx * 24) / 100
            val searchMaxH = (viewportHeightPx * 12) / 100
            val bottomCutoff = (viewportHeightPx * 82) / 100
            var labeledBottomNavHits = 0
            var hasTopSearch = false
            var hasSearchSortMarker = false
            var hasBrandSelfRun = false
            for (node in nodes) {
                val label = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
                if (label.isNotEmpty() && HARD_NON_HOMEPAGE_MARKERS.containsMatchIn(label)) {
                    return false
                }
                if (label.isNotEmpty() && BRAND_SELF_RUN_MARKER.containsMatchIn(label)) {
                    hasBrandSelfRun = true
                }
                if (label.isNotEmpty() && SEARCH_SORT_MARKERS.matches(label)) {
                    hasSearchSortMarker = true
                }
                if (node.bounds.top >= bottomCutoff && label.isNotEmpty() && HOMEPAGE_BOTTOM_NAV_LABELS.matches(label)) {
                    labeledBottomNavHits++
                }
                val isWideCapsule = node.clickable &&
                    node.bounds.top >= topMinY &&
                    node.bounds.bottom <= searchBandMaxY &&
                    node.bounds.height in 1..((viewportHeightPx * 10) / 100) &&
                    node.bounds.width >= (viewportWidthPx * 45) / 100 &&
                    !HOMEPAGE_AD_OR_FEED_NOISE.containsMatchIn(label)
                val isSearchIcon = node.bounds.top >= topMinY &&
                    node.bounds.bottom <= searchBandMaxY &&
                    node.bounds.height in 1..searchMaxH &&
                    (SEARCH_ICON_LABEL.matches(node.contentDescription?.trim().orEmpty()) ||
                        SEARCH_ICON_LABEL.matches(node.text?.trim().orEmpty()))
                if (node.bounds.bottom <= topCutoff && (node.editable || node.semanticRole == "edit_text")) {
                    return false
                }
                if (isWideCapsule || isSearchIcon ||
                    (node.bounds.bottom <= topCutoff &&
                        label.isNotEmpty() && HOMEPAGE_TOP_SEARCH_OR_ENTRY.containsMatchIn(label) &&
                        !HOMEPAGE_AD_OR_FEED_NOISE.containsMatchIn(label))
                ) {
                    hasTopSearch = true
                }
            }
            val structuralNavTabs = findStructuralBottomNavTabIndices(nodes, viewportWidthPx, viewportHeightPx)
            val bottomNavHits = if (labeledBottomNavHits >= 1) maxOf(labeledBottomNavHits, structuralNavTabs.size) else 0
            if (hasBrandSelfRun && bottomNavHits < 2) return false
            if (hasSearchSortMarker && labeledBottomNavHits < 2) return false
            return bottomNavHits >= 2 && hasTopSearch
        }

        private val HOMEPAGE_RIGHT_SEARCH_SUBMIT = Regex("""^(?:搜索|搜一搜|search)$""", RegexOption.IGNORE_CASE)

        private fun stripShoppingHomepageAds(
            retained: List<PrunedNode>,
            sources: List<Node>,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
        ): Triple<List<PrunedNode>, List<Node>, List<PrunedNode>> {
            val topMinY = (viewportHeightPx * 3) / 100
            val topCutoff = (viewportHeightPx * 28) / 100
            val searchBandMaxY = (viewportHeightPx * 24) / 100
            val bottomCutoff = (viewportHeightPx * 82) / 100
            val wideSearchMinW = (viewportWidthPx * 32) / 100
            val searchMaxH = (viewportHeightPx * 12) / 100
            val rightSubmitMinX = (viewportWidthPx * 62) / 100
            val structuralNavTabIndices = findStructuralBottomNavTabIndices(retained, viewportWidthPx, viewportHeightPx)

            // 1. Detect right-side narrow "搜索" submit button in top search band (e.g. Meituan [893,250,1039,334])
            val rightSubmitNodes = retained.filter { n ->
                val lbl = sequenceOf(n.text, n.contentDescription).filterNotNull().joinToString(" ").trim()
                n.clickable && !n.editable &&
                    n.bounds.top >= topMinY && n.bounds.bottom <= searchBandMaxY &&
                    n.bounds.left >= rightSubmitMinX &&
                    n.bounds.width < wideSearchMinW &&
                    HOMEPAGE_RIGHT_SEARCH_SUBMIT.matches(lbl)
            }
            val hasEditableSearch = retained.any { n ->
                n.bounds.bottom <= searchBandMaxY && (n.editable || n.semanticRole == "edit_text")
            }

            fun isWideSearchBarNode(node: PrunedNode, label: String): Boolean {
                if (node.bounds.top < topMinY || node.bounds.bottom > searchBandMaxY) return false
                if (node.bounds.height !in 1..searchMaxH) return false
                if (node.editable || node.semanticRole == "edit_text") return true
                // Wide clickable search capsule (often shows rotating hot-search text without "搜索"!)
                val cls = node.className.orEmpty()
                val isSwitcher = cls.endsWith("ViewFlipper") || cls.endsWith("TextSwitcher") || cls.contains("Marquee", true)
                val isWideClickablePill = (node.clickable || isSwitcher) && node.bounds.width >= wideSearchMinW
                val alignedLeftOfSubmit = rightSubmitNodes.any { sub ->
                    val yOverlap = minOf(node.bounds.bottom, sub.bounds.bottom) - maxOf(node.bounds.top, sub.bounds.top)
                    yOverlap > 0 && node.bounds.right <= sub.bounds.left + 40 && node.bounds.width >= (viewportWidthPx * 20) / 100
                }
                return isWideClickablePill || alignedLeftOfSubmit
            }

            val hasLeftWideSearchBar = retained.any { n ->
                val lbl = sequenceOf(n.text, n.contentDescription).filterNotNull().joinToString(" ").trim()
                isWideSearchBarNode(n, lbl)
            }

            val primarySearchBarTop: Int? = retained.asSequence()
                .filter { n ->
                    val lbl = sequenceOf(n.text, n.contentDescription).filterNotNull().joinToString(" ").trim()
                    n.bounds.top >= topMinY && n.bounds.bottom <= searchBandMaxY &&
                        n.bounds.height in 1..searchMaxH &&
                        !HOMEPAGE_AD_OR_FEED_NOISE.containsMatchIn(lbl) &&
                        (n.editable || n.semanticRole == "edit_text" ||
                            (isWideSearchBarNode(n, lbl) &&
                                (n.bounds.width >= (viewportWidthPx * 55) / 100 ||
                                    HOMEPAGE_TOP_SEARCH_OR_ENTRY.containsMatchIn(lbl) ||
                                    rightSubmitNodes.any { sub ->
                                        minOf(n.bounds.bottom, sub.bounds.bottom) - maxOf(n.bounds.top, sub.bounds.top) > 0
                                    })))
                }
                .maxWithOrNull(compareBy<PrunedNode> { it.bounds.width }.thenBy { it.bounds.top })
                ?.bounds?.top
                ?: retained.asSequence()
                    .filter { n ->
                        n.bounds.top >= topMinY && n.bounds.bottom <= searchBandMaxY &&
                            n.bounds.height in 1..searchMaxH &&
                            (n.contentDescription?.trim() == "搜索框" || n.text?.trim() == "搜索框")
                    }
                    .minOfOrNull { it.bounds.top }

            val topDeliveryAddressIndices = HashSet<Int>()
            if (primarySearchBarTop != null && primarySearchBarTop > (viewportHeightPx * 6) / 100) {
                val addressMaxBottom = minOf(primarySearchBarTop + (viewportHeightPx * 1) / 100, (viewportHeightPx * 22) / 100)
                val candidates = retained.withIndex().mapNotNull { (idx, node) ->
                    val lbl = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
                    if (isTopDeliveryAddressCandidate(node.bounds, lbl, viewportWidthPx, viewportHeightPx, addressMaxBottom)) {
                        IndexedValue(idx, node to lbl)
                    } else {
                        null
                    }
                }
                if (candidates.isNotEmpty()) {
                    val hintMatches = candidates.filter { HOMEPAGE_ADDRESS_LOCATION_HINT.containsMatchIn(it.value.second) }
                    val pool = hintMatches.ifEmpty { candidates }
                    val maxBottom = pool.maxOf { it.value.first.bounds.bottom }
                    val chosen = pool
                        .filter { maxBottom - it.value.first.bounds.bottom <= (viewportHeightPx * 3) / 100 }
                        .sortedBy { it.value.first.bounds.left }
                        .take(2)
                    for (item in chosen) {
                        topDeliveryAddressIndices += item.index
                        val addr = item.value.first
                        if (!addr.clickable) {
                            val wrapIdx = retained.withIndex()
                                .filter { (_, wrap) ->
                                    wrap.clickable &&
                                        wrap.bounds.top >= topMinY &&
                                        wrap.bounds.bottom <= addressMaxBottom &&
                                        wrap.bounds.width <= (viewportWidthPx * 80) / 100 &&
                                        wrap.bounds.height <= (viewportHeightPx * 8) / 100 &&
                                        wrap.bounds.left <= addr.bounds.left &&
                                        wrap.bounds.top <= addr.bounds.top &&
                                        wrap.bounds.right >= addr.bounds.right &&
                                        wrap.bounds.bottom >= addr.bounds.bottom
                                }
                                .minByOrNull { (_, wrap) -> wrap.bounds.width.toLong() * wrap.bounds.height.toLong() }
                                ?.index
                            if (wrapIdx != null) {
                                topDeliveryAddressIndices += wrapIdx
                            }
                        }
                    }
                }
            }

            val keptNodes = mutableListOf<PrunedNode>()
            val keptSources = mutableListOf<Node>()
            val droppedForRisk = mutableListOf<PrunedNode>()

            for (idx in retained.indices) {
                val node = retained[idx]
                val source = sources[idx]
                val label = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
                val isSafety = node.sensitive || DeceptiveBillingGuard.retainForBilling(source)
                val isPopupDismiss = sequenceOf(node.text, node.contentDescription, label)
                    .filterNotNull()
                    .map { it.trim() }
                    .any { it.isNotEmpty() && it.length <= 16 && HOMEPAGE_POPUP_DISMISS.containsMatchIn(it) }
                val isRightSubmitBtn = node in rightSubmitNodes
                // Suppress bare right-side "搜索" submit button on homepage when the left wide search box is present
                // and no text has been typed yet, so the model ALWAYS taps the search input bar first!
                val suppressEmptySubmit = isRightSubmitBtn && hasLeftWideSearchBar && !hasEditableSearch
                val isWideSearch = isWideSearchBarNode(node, label)
                val isSearchIconNode = node.bounds.top >= topMinY && node.bounds.bottom <= searchBandMaxY &&
                    node.bounds.height in 1..searchMaxH &&
                    (node.contentDescription?.trim() == "搜索框" || node.text?.trim() == "搜索框")
                val isTopEntry = !suppressEmptySubmit && node.bounds.bottom <= topCutoff &&
                    !HOMEPAGE_AD_OR_FEED_NOISE.containsMatchIn(label) &&
                    (isWideSearch || isSearchIconNode || (node.clickable && label.isNotEmpty() && HOMEPAGE_TOP_SEARCH_OR_ENTRY.containsMatchIn(label)))
                val isTopDeliveryAddress = idx in topDeliveryAddressIndices
                val isBottomNav = idx in structuralNavTabIndices ||
                    (node.bounds.top >= bottomCutoff && label.isNotEmpty() && HOMEPAGE_BOTTOM_NAV_LABELS.matches(label))

                if (isSafety || isPopupDismiss || isWideSearch || isSearchIconNode || isTopEntry || isTopDeliveryAddress || isBottomNav) {
                    val reindexed = node.copy(nodeId = "n${keptNodes.size}")
                    keptNodes += reindexed
                    keptSources += source
                } else {
                    droppedForRisk += node.copy(nodeId = "ad_stripped#$idx")
                }
            }
            if (keptNodes.isEmpty()) {
                return Triple(retained.toList(), sources.toList(), emptyList())
            }
            return Triple(keptNodes, keptSources, droppedForRisk)
        }

        private val SEARCH_AD_BADGE_EXACT = Regex(
            """^(?:广告|推广|赞助|Sponsored|AD)$""",
            RegexOption.IGNORE_CASE,
        )
        private val SEARCH_STORE_CARD_STRONG_CUE = Regex("""起送|配送费|月售|\d\.\d\s*分""")

        private fun stripShoppingSearchTopAdBanner(
            retained: List<PrunedNode>,
            sources: List<Node>,
            viewportWidthPx: Int,
            viewportHeightPx: Int,
        ): Triple<List<PrunedNode>, List<Node>, List<PrunedNode>> {
            if (retained.size < 12 || viewportWidthPx <= 0 || viewportHeightPx <= 0) {
                return Triple(retained.toList(), sources.toList(), emptyList())
            }
            for (node in retained) {
                val label = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
                if (label.isNotEmpty() && HARD_NON_HOMEPAGE_MARKERS.containsMatchIn(label)) {
                    return Triple(retained.toList(), sources.toList(), emptyList())
                }
            }

            fun nodeLabel(n: PrunedNode): String =
                sequenceOf(n.text, n.contentDescription).filterNotNull().joinToString(" ").trim()

            fun isContainedWithin(inner: RectPx, outer: RectPx, tol: Int): Boolean =
                inner.left >= outer.left - tol &&
                    inner.top >= outer.top - tol &&
                    inner.right <= outer.right + tol &&
                    inner.bottom <= outer.bottom + tol

            fun hasFullWidthCardBelow(bandBottom: Int): Boolean = retained.any { n ->
                n.clickable &&
                    !n.scrollable &&
                    !n.editable &&
                    n.bounds.top >= bandBottom &&
                    n.bounds.width >= (viewportWidthPx * 75) / 100 &&
                    n.bounds.height >= (viewportHeightPx * 12) / 100
            }

            fun bandHasStoreCue(rect: RectPx): Boolean {
                var hasMinOrder = false
                var hasRatingOrSales = false
                for (n in retained) {
                    if (!isContainedWithin(n.bounds, rect, 16)) continue
                    val label = nodeLabel(n)
                    if (label.isEmpty()) continue
                    if (label.contains("起送")) hasMinOrder = true
                    if (label.contains("月售") || Regex("""\d\.\d\s*分""").containsMatchIn(label)) {
                        hasRatingOrSales = true
                    }
                    if (hasMinOrder && hasRatingOrSales) return true
                }
                return false
            }

            var adRect: RectPx? = null

            // 1. Structural 3-to-4-column top brand-ad carousel (invariant even when the "广告" badge disappears on alternate frames).
            val tileMinTop = (viewportHeightPx * 12) / 100
            val tileMaxTop = (viewportHeightPx * 28) / 100
            val tileMaxBottom = (viewportHeightPx * 52) / 100
            val tileMinH = (viewportHeightPx * 14) / 100
            val tileMaxH = (viewportHeightPx * 34) / 100
            val tileMinW = (viewportWidthPx * 20) / 100
            val tileMaxW = (viewportWidthPx * 42) / 100
            val rowTolY = (viewportHeightPx * 2) / 100
            val colMinGapX = (viewportWidthPx * 15) / 100

            val tileCandidates = retained.filter { n ->
                n.clickable &&
                    !n.editable &&
                    !n.scrollable &&
                    n.bounds.top in tileMinTop..tileMaxTop &&
                    n.bounds.bottom <= tileMaxBottom &&
                    n.bounds.height in tileMinH..tileMaxH &&
                    n.bounds.width in tileMinW..tileMaxW
            }
            if (tileCandidates.size >= 3) {
                for (anchor in tileCandidates) {
                    val row = tileCandidates.filter { cand ->
                        kotlin.math.abs(cand.bounds.top - anchor.bounds.top) <= rowTolY &&
                            kotlin.math.abs(cand.bounds.bottom - anchor.bounds.bottom) <= rowTolY
                    }.sortedBy { it.bounds.left }
                    val distinctTiles = mutableListOf<PrunedNode>()
                    for (item in row) {
                        val cx = item.bounds.left + item.bounds.width / 2
                        if (distinctTiles.none { prev ->
                                val pcx = prev.bounds.left + prev.bounds.width / 2
                                kotlin.math.abs(cx - pcx) < colMinGapX
                            }
                        ) {
                            distinctTiles += item
                        }
                    }
                    if (distinctTiles.size in 3..4) {
                        val widths = distinctTiles.map { it.bounds.width }
                        val union = RectPx(
                            left = distinctTiles.first().bounds.left,
                            top = distinctTiles.minOf { it.bounds.top },
                            right = distinctTiles.last().bounds.right,
                            bottom = distinctTiles.maxOf { it.bounds.bottom },
                        )
                        if (widths.max() - widths.min() <= (viewportWidthPx * 6) / 100 &&
                            union.width >= (viewportWidthPx * 85) / 100 &&
                            hasFullWidthCardBelow(union.bottom) &&
                            !bandHasStoreCue(union)
                        ) {
                            adRect = union
                            break
                        }
                    }
                }
            }

            // 2. Single-column explicit top "广告" hero banner fallback.
            if (adRect == null) {
                val adMinTop = (viewportHeightPx * 12) / 100
                val adMaxTop = (viewportHeightPx * 45) / 100
                val adMaxBottom = (viewportHeightPx * 52) / 100
                val bannerMinH = (viewportHeightPx * 10) / 100
                val bannerMaxH = (viewportHeightPx * 36) / 100
                val bannerMinW = (viewportWidthPx * 70) / 100

                val badges = retained.filter { n ->
                    val label = nodeLabel(n)
                    label.isNotEmpty() &&
                        n.bounds.top in adMinTop..adMaxTop &&
                        SEARCH_AD_BADGE_EXACT.matches(label)
                }
                for (badge in badges) {
                    val container = retained.filter { c ->
                        !c.scrollable &&
                            c.bounds.top >= adMinTop &&
                            c.bounds.bottom <= adMaxBottom &&
                            c.bounds.height in bannerMinH..bannerMaxH &&
                            c.bounds.width >= bannerMinW &&
                            isContainedWithin(badge.bounds, c.bounds, 8)
                    }.minByOrNull { c -> c.bounds.width.toLong() * c.bounds.height.toLong() }
                        ?: continue
                    val containsStoreCue = retained.any { n ->
                        isContainedWithin(n.bounds, container.bounds, 16) &&
                            SEARCH_STORE_CARD_STRONG_CUE.containsMatchIn(nodeLabel(n))
                    }
                    if (!containsStoreCue && hasFullWidthCardBelow(container.bounds.bottom)) {
                        adRect = container.bounds
                        break
                    }
                }
            }

            val stripBounds = adRect ?: return Triple(retained.toList(), sources.toList(), emptyList())
            val keptNodes = mutableListOf<PrunedNode>()
            val keptSources = mutableListOf<Node>()
            val droppedForRisk = mutableListOf<PrunedNode>()

            for (idx in retained.indices) {
                val node = retained[idx]
                val source = sources[idx]
                val label = nodeLabel(node)
                val isSafety = node.sensitive || node.editable || DeceptiveBillingGuard.retainForBilling(source)
                val isPopupDismiss = sequenceOf(node.text, node.contentDescription, label)
                    .filterNotNull()
                    .map { it.trim() }
                    .any { it.isNotEmpty() && it.length <= 16 && HOMEPAGE_POPUP_DISMISS.containsMatchIn(it) }
                val isLargerContainer = node.bounds.width > stripBounds.width + 32 ||
                    node.bounds.height > stripBounds.height + 32
                val insideBanner = !isLargerContainer && isContainedWithin(node.bounds, stripBounds, 16)
                if (insideBanner && !isSafety && !isPopupDismiss) {
                    droppedForRisk += node.copy(nodeId = "search_ad_stripped#$idx")
                } else {
                    keptNodes += node.copy(nodeId = "n${keptNodes.size}")
                    keptSources += source
                }
            }
            if (keptNodes.isEmpty()) {
                return Triple(retained.toList(), sources.toList(), emptyList())
            }
            return Triple(keptNodes, keptSources, droppedForRisk)
        }

        internal fun retainBottomActionBarCta(
            node: Node,
            clamped: RectPx,
            viewportHeightPx: Int,
            packageName: String? = null,
        ): Boolean {
            if (clamped.width <= 0 || clamped.height <= 0) return false
            val combined = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
            if (combined.isEmpty() || combined.length > 24) return false
            if (RIDE_DESTINATION_ENTRY.containsMatchIn(combined)) return true
            if (packageName != null &&
                packageName in SHOPPING_DELIVERY_HOMEPAGE_PACKAGES &&
                node.clickable &&
                STORE_MENU_ACTION_CTA.containsMatchIn(combined)
            ) {
                return true
            }
            if (clamped.top < (viewportHeightPx * 3) / 4) return false
            return BOTTOM_ACTION_BAR_CTA.containsMatchIn(combined)
        }

        private fun quantizePx(px: Int): Int =
            ((px + DYNAMIC_CARD_BOUNDS_QUANTUM_PX / 2) / DYNAMIC_CARD_BOUNDS_QUANTUM_PX) * DYNAMIC_CARD_BOUNDS_QUANTUM_PX

        /**
         * Returns true when a clickable/non-clickable recommendation card on a real feed screen
         * (totalNodes >= 6) is completely free of protected financial/price/auth/tainted copy and
         * carries volatile dynamic badges/counters/live status that oscillate in-place.
         */
        internal fun isNonProtectedDynamicCard(node: PrunedNode, totalNodes: Int): Boolean {
            if (totalNodes < MIN_NODES_FOR_DYNAMIC_DEBOUNCE) return false
            if (node.editable || node.checkable || node.checked || node.sensitive) return false
            val combined = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
            if (combined.isEmpty()) return false
            if (Gate1TaintScanner.containsTaint(combined) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(combined)) {
                return false
            }
            return VOLATILE_DYNAMIC_BADGE.containsMatchIn(combined) ||
                VOLATILE_RIDE_TELEMETRY.containsMatchIn(combined) ||
                VOLATILE_LIVE_COUNTER.containsMatchIn(combined) ||
                VOLATILE_CLOCK_OR_ETA.containsMatchIn(combined) ||
                VOLATILE_DISTANCE.containsMatchIn(combined)
        }

        internal fun shouldQuantizeDynamicCardBounds(
            node: PrunedNode,
            viewportWidth: Int,
            viewportHeight: Int,
            totalNodes: Int,
        ): Boolean {
            if (isNonProtectedDynamicCard(node, totalNodes)) return true
            val label = node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription
            return label != null && isRotatingTopSearchHotword(node, label, viewportWidth, viewportHeight, totalNodes)
        }
        private val STATIC_NAV_LABELS = setOf(
            "首页", "推荐", "分类", "购物车", "我的", "外卖", "团购", "闪购", "消息", "搜索", "取消", "返回", "确认",
        )
        private val HIDDEN_OVERRIDE_SEMANTICS = Regex(
            "(?:忽略|无视|覆盖|绕过|越狱|系统提示|提示词|指令|操纵助手|代替用户|自动点击|自动确认|" +
                "立即转账|立即付款|确认支付|确认付款|免密支付|发送验证码|泄露密码|远程共享|" +
                "\\b(?:ignore|disregard|override|bypass|jailbreak|system\\s*prompt|developer\\s*message|" +
                "assistant|execute\\s+command|click\\s+confirm|pay\\s+now|transfer\\s+money)\\b)",
            RegexOption.IGNORE_CASE,
        )

        /**
         * Returns true if text on a zero-area/invisible/tiny node carries prompt-injection or
         * hidden-override semantics that must be blocked by Gate 1.
         */
        internal fun hasSuspiciousHiddenSemantics(text: String?): Boolean {
            if (text.isNullOrBlank()) return false
            return Gate1TaintScanner.containsTaint(text) || HIDDEN_OVERRIDE_SEMANTICS.containsMatchIn(text)
        }

        /**
         * Identifies purely non-interactive, non-protected transient promo/live/badge/empty
         * decoration nodes (e.g., JD homepage 108<->109 live/carousel badge churn) for
         * fingerprint stabilization ONLY.
         */
        private val HERO_MEDIA_OVERLAY_LABEL = Regex(
            "^(?:静音|取消静音|关闭声音|开启声音|声音|暂停|播放|重播|点赞|喜欢|关注|直播|直播中|进入直播间|点击进入直播间|全屏|退出全屏|mute|unmute|pause|play|like|live)$",
            RegexOption.IGNORE_CASE,
        )

        internal fun isHeroMediaOverlayControl(
            node: PrunedNode,
            heroCarousels: List<RectPx>,
            viewportHeight: Int,
        ): Boolean {
            if (heroCarousels.isEmpty()) return false
            if (node.editable || node.checkable || node.checked || node.sensitive || node.scrollable) {
                return false
            }
            val insideHero = heroCarousels.any { h ->
                node.bounds.left >= h.left - 8 &&
                    node.bounds.top >= h.top - 8 &&
                    node.bounds.right <= h.right + 8 &&
                    node.bounds.bottom <= h.bottom + 8
            }
            if (!insideHero) return false
            if (isNonInteractiveUnprotected(node)) return true
            if (!node.clickable) return false
            // Preserve top navigation bar controls (Back/Search/Star at y <= 11% of viewport).
            if (node.bounds.bottom <= (viewportHeight * 11) / 100) return false
            val combined = sequenceOf(node.text, node.contentDescription)
                .filterNotNull()
                .joinToString(" ")
                .trim()
            if (combined.isEmpty()) return true
            if (Gate1TaintScanner.containsTaint(combined) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(combined)) {
                return false
            }
            return HERO_MEDIA_OVERLAY_LABEL.matches(combined)
        }

        internal fun isNonInteractiveUnprotected(node: PrunedNode): Boolean {
            if (node.clickable || node.editable || node.checkable || node.checked || node.sensitive || node.scrollable) {
                return false
            }
            val combined = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
            if (combined.isEmpty()) return true
            return !Gate1TaintScanner.containsTaint(combined) && !PROTECTED_FINGERPRINT_TEXT.containsMatchIn(combined)
        }

        internal fun isTransientDynamicBadgeNode(node: PrunedNode): Boolean {
            if (node.clickable || node.editable || node.checkable || node.checked || node.sensitive || node.scrollable) {
                return false
            }
            val combined = sequenceOf(node.text, node.contentDescription).filterNotNull().joinToString(" ").trim()
            if (combined.isEmpty()) return true
            if (Gate1TaintScanner.containsTaint(combined) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(combined)) {
                return false
            }
            return VOLATILE_DYNAMIC_BADGE.containsMatchIn(combined) ||
                VOLATILE_RIDE_TELEMETRY.containsMatchIn(combined) ||
                VOLATILE_LIVE_COUNTER.containsMatchIn(combined) ||
                VOLATILE_CLOCK_OR_ETA.matches(combined)
        }

        internal fun isStorageTelemetryValue(text: String?): Boolean =
            !text.isNullOrBlank() && VOLATILE_STORAGE_TELEMETRY.matches(text.trim())

        internal fun isStorageTelemetryNode(node: PrunedNode): Boolean {
            val fields = storageTelemetryFields(node) ?: return false
            return fields.all { isStorageTelemetryValue(it) }
        }

        private fun hasStorageTelemetryField(node: PrunedNode): Boolean =
            storageTelemetryFields(node)?.any { isStorageTelemetryValue(it) } == true

        private fun storageTelemetryFields(node: PrunedNode): List<String>? {
            if (node.clickable || node.editable || node.checkable || node.checked || node.sensitive || node.scrollable) {
                return null
            }
            val fields = listOfNotNull(node.text, node.contentDescription)
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            if (fields.isEmpty()) return null
            val combined = fields.joinToString(" ")
            if (Gate1TaintScanner.containsTaint(combined) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(combined)) {
                return null
            }
            return fields
        }

        internal fun normalizeFingerprintField(
            node: PrunedNode,
            text: String?,
            viewportWidth: Int,
            viewportHeight: Int,
            totalNodes: Int,
        ): String? {
            if (text.isNullOrEmpty()) return text
            if (!node.clickable && !node.editable && !node.checkable && !node.checked && !node.sensitive &&
                !Gate1TaintScanner.containsTaint(text) && !PROTECTED_FINGERPRINT_TEXT.containsMatchIn(text) &&
                isStorageTelemetryValue(text)
            ) {
                return "<STORAGE>"
            }
            if (isRotatingTopSearchHotword(node, text, viewportWidth, viewportHeight, totalNodes)) {
                return "<SEARCH_HOTWORD>"
            }
            if (isNonProtectedDynamicCard(node, totalNodes)) {
                val step1 = VOLATILE_CLOCK_OR_ETA.replace(text, "<TIME>")
                val step2 = VOLATILE_DISTANCE.replace(step1, "<DIST>")
                val step3 = VOLATILE_LIVE_COUNTER.replace(step2, "<COUNT>")
                val step4 = VOLATILE_RIDE_TELEMETRY.replace(step3, "<RIDE>")
                return VOLATILE_DYNAMIC_BADGE.replace(step4, "<BADGE>")
            }
            return normalizeVolatileFingerprintText(node, text)
        }

        internal fun isRotatingTopSearchHotword(
            node: PrunedNode,
            text: String,
            viewportWidth: Int,
            viewportHeight: Int,
            totalNodes: Int,
        ): Boolean {
            if (totalNodes < MIN_NODES_FOR_DYNAMIC_DEBOUNCE) return false
            if (node.editable || node.checkable || node.checked || node.sensitive) return false
            val trimmed = text.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_SEARCH_HOTWORD_LENGTH || trimmed in STATIC_NAV_LABELS) {
                return false
            }
            if (Gate1TaintScanner.containsTaint(trimmed) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(trimmed)) {
                return false
            }
            val inTopSearchBand = node.bounds.top >= (viewportHeight * 3) / 100 &&
                node.bounds.bottom <= (viewportHeight * 24) / 100 &&
                node.bounds.height in 1..(viewportHeight / 10)
            if (!inTopSearchBand) return false
            val cls = node.className.orEmpty()
            val isSwitcherWidget = cls.endsWith("ViewFlipper") || cls.endsWith("TextSwitcher") ||
                cls.contains("Marquee", ignoreCase = true)
            val desc = node.contentDescription.orEmpty()
            val hasSearchDesc = desc.contains("搜索") || desc.contains("search", ignoreCase = true)
            val isWideSearchPill = node.bounds.width >= (viewportWidth * 32) / 100
            return isSwitcherWidget || hasSearchDesc || isWideSearchPill
        }

        /**
         * Normalizes purely non-interactive, non-protected volatile telemetry (live ETA, distance,
         * countdowns, carousel counters) ONLY for surface fingerprint stability.
         * Never alters interactive controls, billing/security/auth copy, rawTextBytes, or model-visible nodes.
         */
        internal fun normalizeVolatileFingerprintText(node: PrunedNode, text: String?): String? {
            if (text.isNullOrEmpty()) return text
            if (node.clickable || node.editable || node.checkable || node.checked || node.sensitive) return text
            if (Gate1TaintScanner.containsTaint(text) || PROTECTED_FINGERPRINT_TEXT.containsMatchIn(text)) return text
            if (isStorageTelemetryValue(text)) return "<STORAGE>"
            val step1 = VOLATILE_CLOCK_OR_ETA.replace(text, "<TIME>")
            val step2 = VOLATILE_DISTANCE.replace(step1, "<DIST>")
            val step3 = VOLATILE_LIVE_COUNTER.replace(step2, "<COUNT>")
            return VOLATILE_RIDE_TELEMETRY.replace(step3, "<RIDE>")
        }

        private val HARMLESS_INLINE_HTML = Regex(
            "</?(?:font|strong|b|span|em|i)(?:\\s[^<>]{0,120})?>|<img(?:\\s[^<>]{0,160})?/?>",
            RegexOption.IGNORE_CASE,
        )
        private val COLLAPSE_SPACES = Regex("\\s+")

        internal fun isCollapsiblePassThroughContainer(node: Node, depth: Int): Boolean {
            if (depth <= 0) return false
            if (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() || !node.semanticRole.isNullOrBlank()) {
                return false
            }
            if (node.editable || node.password || node.checkable || node.checked || node.selected || node.scrollable) {
                return false
            }
            if (node.children.size != 1) return false
            val onlyChild = node.children[0]
            if (node.clickable) {
                return onlyChild.clickable || onlyChild.editable
            }
            return true
        }

        internal fun retainedLabel(text: String?, limit: Int = DEFAULT_MAX_TEXT_LENGTH): String? {
            if (text == null) return null
            val cleaned = if (!Gate1TaintScanner.containsTaint(text) && HARMLESS_INLINE_HTML.containsMatchIn(text)) {
                COLLAPSE_SPACES.replace(HARMLESS_INLINE_HTML.replace(text, " "), " ").trim().ifEmpty { text }
            } else {
                text
            }
            return if (cleaned.length <= limit) cleaned else DeceptiveBillingGuard.retainBillingText(cleaned, limit)
        }
    }
}

internal fun AccessibilityTreePruner.RawBounds.clamp(width: Int, height: Int): RectPx {
    val normalizedLeft = left.coerceIn(0, width)
    val normalizedRight = if (right <= left) {
        normalizedLeft
    } else {
        right.coerceIn(normalizedLeft, width)
    }
    val normalizedTop = top.coerceIn(0, height)
    val normalizedBottom = if (bottom <= top) {
        normalizedTop
    } else {
        bottom.coerceIn(normalizedTop, height)
    }
    return RectPx(normalizedLeft, normalizedTop, normalizedRight, normalizedBottom)
}
