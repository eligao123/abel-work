package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.fastbrain.AppAliasHint
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentClassifier
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentDecision
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentIds
import org.mobileagent.v2.spi.fastbrain.FastBrainIntentRequest
import org.mobileagent.v2.spi.fastbrain.IntentMatchKind
import java.util.Locale

/**
 * First-hop 0-Token deterministic rule & `local_app_catalog` alias intent classifier.
 *
 * Outputs pure structured [FastBrainIntentDecision] proposals (carrying no risk/approval bypass).
 * Supports compound-command decomposition into `intentId = fast.open_app` + `residualSlowBrainGoal`.
 */
class DeterministicRuleIntentClassifier(
    private val fallbackAppAliasesProvider: () -> List<AppAliasHint> = { emptyList() },
) : FastBrainIntentClassifier {

    override val engineId: String = ENGINE_ID
    override val supportsSemanticGeneralization: Boolean = false
    override fun isReady(): Boolean = true

    override fun classify(request: FastBrainIntentRequest): FastBrainIntentDecision {
        val startNs = System.nanoTime()
        val input = request.utterance.trim()
        if (request.tainted || Gate1TaintScanner.containsTaint(input)) {
            return FastBrainIntentDecision(
                schemaVersion = request.schemaVersion,
                matchKind = IntentMatchKind.REJECTED_TAINTED,
                confidence = 0f,
                surpriseScore = 1f,
                engineTag = engineId,
                latencyMs = elapsedMs(startNs),
            )
        }
        if (input.isEmpty()) {
            return noMatch(request.schemaVersion, startNs)
        }

        val lower = input.lowercase(Locale.ROOT)

        // Some direct device actions need a screen-based plan or a safe draft.
        classifyDirectAction(lower)?.let { intentId ->
            val slots = if (intentId == FastBrainIntentIds.PLACE_CALL) {
                PHONE_NUMBER.find(input)?.value?.let { mapOf("phone" to it) }.orEmpty()
            } else emptyMap()
            return ruleHit(request.schemaVersion, intentId, slots = slots, startNs = startNs)
        }

        // 2. Direct URL open (captures both https:// and unsafe schemes so router deterministically blocks unsafe schemes)
        UNSAFE_SCHEME_REGEX.find(input)?.let { match ->
            val scheme = match.groupValues[1].ifEmpty { match.groupValues[2] }.lowercase(Locale.ROOT)
            return ruleHit(
                schemaVersion = request.schemaVersion,
                intentId = FastBrainIntentIds.OPEN_HTTPS,
                slots = mapOf("url" to match.value, "unsafe_scheme" to scheme),
                startNs = startNs,
            )
        }
        HTTPS_URL_REGEX.find(input)?.let { match ->
            val url = match.value.trimEnd('。', '，', ',', '.', ')', '）', ';', '；')
            return ruleHit(
                schemaVersion = request.schemaVersion,
                intentId = FastBrainIntentIds.OPEN_HTTPS,
                slots = mapOf("url" to url),
                startNs = startNs,
            )
        }

        // 3. L0 device status queries
        classifyL0StatusQuery(input, lower)?.let { queryKind ->
            return ruleHit(
                schemaVersion = request.schemaVersion,
                intentId = FastBrainIntentIds.QUERY_DEVICE_STATUS,
                slots = mapOf("query_kind" to queryKind),
                startNs = startNs,
            )
        }

        // 4. L1 hardware / media / global action / preview / draft primitives
        classifyL1SystemPrimitive(input, lower)?.let { (intentId, slots) ->
            return ruleHit(
                schemaVersion = request.schemaVersion,
                intentId = intentId,
                slots = slots,
                startNs = startNs,
            )
        }

        // 5. Dynamic local app launch + compound residual goal extraction
        val appHints = if (request.availableAppAliases.isNotEmpty()) {
            request.availableAppAliases
        } else {
            fallbackAppAliasesProvider()
        }
        classifyAppLaunch(input, appHints)?.let { (slots, residual) ->
            return ruleHit(
                schemaVersion = request.schemaVersion,
                intentId = FastBrainIntentIds.OPEN_APP,
                slots = slots,
                residualGoal = residual,
                startNs = startNs,
            )
        }

        return noMatch(request.schemaVersion, startNs)
    }

    private fun classifyDirectAction(lower: String): String? = when {
        L2_SHUTTER_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.CAPTURE_PHOTO
        L2_DIRECT_RECORD_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.START_RECORDING
        DIRECT_CALL_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.PLACE_CALL
        L2_DIRECT_SMS_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.SEND_SMS
        L2_AIRPLANE_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.TOGGLE_AIRPLANE_MODE
        L2_MOBILE_DATA_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.TOGGLE_MOBILE_DATA
        L2_READ_CLIPBOARD_REGEX.containsMatchIn(lower) -> FastBrainIntentIds.READ_CLIPBOARD
        else -> null
    }

    private fun classifyL0StatusQuery(input: String, lower: String): String? {
        if (EXPLICIT_SETTINGS_OPEN_REGEX.containsMatchIn(input) ||
            DETAILED_INSPECTION_REGEX.containsMatchIn(input)
        ) return null
        return when {
            L0_QUERY_APPS_REGEX.containsMatchIn(lower) -> QUERY_KIND_INSTALLED_APPS
            L0_BATTERY_REGEX.containsMatchIn(lower) -> QUERY_KIND_BATTERY
            L0_VOLUME_QUERY_REGEX.containsMatchIn(lower) -> QUERY_KIND_VOLUME
            L0_STORAGE_MEM_THERMAL_REGEX.containsMatchIn(lower) -> QUERY_KIND_STORAGE_MEMORY_THERMAL
            else -> null
        }
    }

    private fun classifyL1SystemPrimitive(input: String, lower: String): Pair<String, Map<String, String>>? {
        if (L1_TORCH_ON_REGEX.containsMatchIn(lower) || L1_TORCH_OFF_REGEX.containsMatchIn(lower)) {
            val enable = L1_TORCH_ON_REGEX.containsMatchIn(lower) && !L1_TORCH_OFF_REGEX.containsMatchIn(lower)
            return FastBrainIntentIds.TOGGLE_TORCH to mapOf("enabled" to enable.toString())
        }
        if (L1_SCREENSHOT_REGEX.containsMatchIn(lower)) {
            return FastBrainIntentIds.TAKE_SCREENSHOT to emptyMap()
        }
        when {
            L1_QUICK_SETTINGS_REGEX.containsMatchIn(lower) -> return FastBrainIntentIds.OPEN_QUICK_SETTINGS to emptyMap()
            L1_LOCK_SCREEN_REGEX.containsMatchIn(lower) -> return FastBrainIntentIds.LOCK_SCREEN to emptyMap()
            L1_NOTIFICATIONS_REGEX.containsMatchIn(lower) -> return FastBrainIntentIds.OPEN_NOTIFICATIONS to emptyMap()
            L1_SPLIT_SCREEN_REGEX.containsMatchIn(lower) -> return FastBrainIntentIds.TOGGLE_SPLIT_SCREEN to emptyMap()
            L1_BACK_REGEX.matches(lower) -> return FastBrainIntentIds.NAVIGATE_BACK to emptyMap()
            L1_HOME_REGEX.matches(lower) -> return FastBrainIntentIds.NAVIGATE_HOME to emptyMap()
            L1_RECENTS_REGEX.containsMatchIn(lower) -> return FastBrainIntentIds.OPEN_RECENTS to emptyMap()
        }
        if (L1_VOLUME_SET_REGEX.containsMatchIn(lower)) {
            val arg = when {
                lower.contains("最大") || lower.contains("max") -> "MAX"
                lower.contains("调大") || lower.contains("增大") || lower.contains("提高") || lower.contains("up") -> "UP"
                lower.contains("调小") || lower.contains("减小") || lower.contains("降低") || lower.contains("down") -> "DOWN"
                lower.contains("静音") || lower.contains("mute") -> "MUTE"
                else -> Regex("(\\d{1,3})%?").find(lower)?.groupValues?.get(1) ?: "UP"
            }
            return FastBrainIntentIds.SET_VOLUME to mapOf("value" to arg)
        }
        if (L1_RINGER_REGEX.containsMatchIn(lower)) {
            val mode = when {
                lower.contains("震动") || lower.contains("振动") || lower.contains("vibrate") -> "VIBRATE"
                lower.contains("静音") || lower.contains("silent") -> "SILENT"
                else -> "NORMAL"
            }
            return FastBrainIntentIds.SET_RINGER to mapOf("mode" to mode)
        }
        if (L1_MEDIA_KEY_REGEX.containsMatchIn(lower)) {
            val cmd = when {
                lower.contains("下一") || lower.contains("next") -> "NEXT"
                lower.contains("上一") || lower.contains("prev") -> "PREVIOUS"
                lower.contains("暂停") || lower.contains("pause") -> "PAUSE"
                else -> "PLAY_PAUSE"
            }
            return FastBrainIntentIds.MEDIA_KEY to mapOf("command" to cmd)
        }
        if (L1_OPEN_CAMERA_REGEX.containsMatchIn(lower)) {
            return FastBrainIntentIds.OPEN_CAMERA to emptyMap()
        }
        if (L1_OPEN_RECORDER_REGEX.containsMatchIn(lower)) {
            return FastBrainIntentIds.OPEN_RECORDER to emptyMap()
        }
        if (L1_DRAFT_DIAL_REGEX.containsMatchIn(lower)) {
            val phone = Regex("\\d{3,15}").find(input)?.value
            return FastBrainIntentIds.DRAFT_DIAL to buildMap { phone?.let { put("phone", it) } }
        }
        if (L1_DRAFT_SMS_REGEX.containsMatchIn(lower)) {
            val body = input.replace(L1_DRAFT_SMS_REGEX, "").trim().takeIf { it.isNotEmpty() }
            return FastBrainIntentIds.DRAFT_SMS to buildMap { body?.let { put("body", it) } }
        }
        if (L1_DRAFT_EVENT_REGEX.containsMatchIn(lower)) {
            val title = input.replace(L1_DRAFT_EVENT_REGEX, "").trim().takeIf { it.isNotEmpty() }
            return FastBrainIntentIds.DRAFT_EVENT to buildMap { title?.let { put("title", it) } }
        }
        if (L1_OPEN_MAP_REGEX.containsMatchIn(lower)) {
            val dest = input.replace(L1_OPEN_MAP_REGEX, "").trim().ifEmpty { input }
            return FastBrainIntentIds.OPEN_MAP to mapOf("query" to dest)
        }
        if (L1_WRITE_CLIPBOARD_REGEX.containsMatchIn(lower)) {
            val content = input.replace(L1_WRITE_CLIPBOARD_REGEX, "").trim()
            if (content.isNotEmpty()) {
                return FastBrainIntentIds.WRITE_CLIPBOARD to mapOf("text" to content)
            }
        }
        if (L1_SHARE_SHEET_REGEX.containsMatchIn(lower)) {
            val text = input.replace(L1_SHARE_SHEET_REGEX, "").trim().ifEmpty { input }
            return FastBrainIntentIds.SHARE_SHEET to mapOf("text" to text)
        }
        if (L1_LOCAL_NOTE_REGEX.containsMatchIn(lower)) {
            val note = input.replace(L1_LOCAL_NOTE_REGEX, "").trim()
            if (note.isNotEmpty()) {
                return FastBrainIntentIds.ADD_LOCAL_NOTE to mapOf("content" to note)
            }
        }
        return null
    }

    private fun classifyAppLaunch(
        input: String,
        apps: List<AppAliasHint>,
    ): Pair<Map<String, String>, String?>? {
        val openMatch = OPEN_APP_PREFIX_REGEX.find(input)
        val compoundOnlyMatch = if (openMatch == null) COMPOUND_APP_PREFIX_REGEX.find(input) else null
        val prefixMatch = openMatch ?: compoundOnlyMatch ?: return null
        val remainder = input.substring(prefixMatch.range.last + 1).trimStart()
        if (remainder.isEmpty() || apps.isEmpty()) return null

        var bestApp: AppAliasHint? = null
        var bestMatchedText = ""
        for (app in apps) {
            val candidates = (listOf(app.displayLabel) + app.normalizedAliases).distinct()
            for (cand in candidates) {
                val trimmedCand = cand.trim()
                if (trimmedCand.isEmpty()) continue
                if (remainder.startsWith(trimmedCand, ignoreCase = true) && trimmedCand.length > bestMatchedText.length) {
                    bestApp = app
                    bestMatchedText = trimmedCand
                }
            }
        }
        val target = bestApp ?: return null
        val rawTrailing = remainder.substring(bestMatchedText.length)
            .trim()
            .trimStart(',', '，', '。', '、', ' ', '里', '中', '上')
        val trailing = rawTrailing
            .replace(LEADING_CONNECTOR_REGEX, "")
            .let { if (it.startsWith("去对比") || it.startsWith("去比较")) it else it.trimStart('去', ' ') }
            .trim()
            .takeIf { it.isNotEmpty() }

        // Prefixes like "用/去/到/在" require an explicit follow-up goal to avoid false-positive pure launches.
        if (compoundOnlyMatch != null && trailing == null) return null

        val slots = mapOf(
            "app_query" to bestMatchedText,
            "package_name" to target.packageName,
            "display_label" to target.displayLabel,
        )
        return slots to trailing
    }

    private fun ruleHit(
        schemaVersion: String,
        intentId: String,
        slots: Map<String, String> = emptyMap(),
        residualGoal: String? = null,
        startNs: Long,
    ): FastBrainIntentDecision = FastBrainIntentDecision(
        schemaVersion = schemaVersion,
        matchKind = IntentMatchKind.DETERMINISTIC_RULE,
        intentId = intentId,
        slots = slots,
        residualSlowBrainGoal = residualGoal,
        confidence = 1.0f,
        surpriseScore = 0.0f,
        engineTag = engineId,
        latencyMs = elapsedMs(startNs),
    )

    private fun noMatch(schemaVersion: String, startNs: Long): FastBrainIntentDecision =
        FastBrainIntentDecision(
            schemaVersion = schemaVersion,
            matchKind = IntentMatchKind.NO_MATCH,
            intentId = null,
            slots = emptyMap(),
            residualSlowBrainGoal = null,
            confidence = 0f,
            surpriseScore = 1f,
            engineTag = engineId,
            latencyMs = elapsedMs(startNs),
        )

    private fun elapsedMs(startNs: Long): Long =
        ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)

    companion object {
        const val ENGINE_ID: String = "deterministic-rule-v1"

        const val QUERY_KIND_INSTALLED_APPS: String = "installed_apps"
        const val QUERY_KIND_BATTERY: String = "battery"
        const val QUERY_KIND_VOLUME: String = "volume"
        const val QUERY_KIND_STORAGE_MEMORY_THERMAL: String = "storage_memory_thermal"

        // L2 sentinel matchers
        private val L2_SHUTTER_REGEX = Regex("(?:立刻|马上|直接|帮我|自动)?(?:拍张照|拍一张照|拍照|按快门|take\\s+a?\\s*photo|snap\\s+photo)")
        private val L2_DIRECT_RECORD_REGEX = Regex("(?:开始|直接|立刻|帮我|自动)(?:录音|录制音频)|(?:^|\\s)录音$|录制音频|start\\s+recording")
        private val DIRECT_CALL_REGEX = Regex("(?:直接|立刻|帮我)?(?:(?<!准备)拨打|打电话给|打给|\\bcall\\s+\\+?\\d+|\\bcall\\s+now)")
        private val PHONE_NUMBER = Regex("(?<![0-9])\\+?[0-9](?:[ ()-]?[0-9]){2,14}(?![0-9])")
        private val L2_DIRECT_SMS_REGEX = Regex("(?:直接|立刻|帮我)?(?:发短信|发送短信|send\\s+sms)")
        private val L2_AIRPLANE_REGEX = Regex("(?:打开|开启|关闭|切换)?(?:飞行模式|airplane\\s+mode)")
        private val L2_MOBILE_DATA_REGEX = Regex("(?:打开|开启|关闭|切换)?(?:移动数据|蜂窝数据|mobile\\s+data)")
        private val L2_READ_CLIPBOARD_REGEX = Regex("(?:读取|查看|获取|念出)(?:剪贴板|剪切板)|(?:read|get)\\s+clipboard")

        // URL matchers
        private val UNSAFE_SCHEME_REGEX = Regex("(?i)\\b(intent|file|javascript|content|data|http)://[^\\s]+|(?i)\\b(javascript):[^\\s]+")
        private val HTTPS_URL_REGEX = Regex("(?i)https://[^\\s]+")

        // L0 query matchers
        private val L0_QUERY_APPS_REGEX = Regex("(?:查已装应用|已安装应用|有哪些应用|安装的应用|installed\\s+apps)")
        private val L0_BATTERY_REGEX = Regex("(?:查电量|还有多少电|还剩多少电|电池状态|充电状态|battery\\s+status|check\\s+battery)")
        private val L0_VOLUME_QUERY_REGEX = Regex("(?:查音量|当前音量|现在音量|volume\\s+status)")
        private val L0_STORAGE_MEM_THERMAL_REGEX = Regex("(?:剩余存储|存储空间|内存状态|手机温度|温控状态|storage\\s+status|thermal\\s+status|还有多少(?:内存|存储|空间)|还剩多少(?:内存|存储|空间)|(?:内存|存储|空间)(?:还剩多少|还有多少|剩多少)|剩余内存|可用内存|可用存储|剩余空间)")
        private val EXPLICIT_SETTINGS_OPEN_REGEX = Regex("(?:打开|进入|前往|启动).{0,6}(?:手机|系统)?设置")
        private val DETAILED_INSPECTION_REGEX = Regex("逐项检查|电池使用情况|耗电排行|存储详情|详细查看|详细检查")

        // L1 system primitive matchers
        private val L1_TORCH_ON_REGEX = Regex("(?:打开|开启|开)(?:手电筒|闪光灯)|turn\\s+on\\s+(?:flashlight|torch)")
        private val L1_TORCH_OFF_REGEX = Regex("(?:关闭|关掉|关)(?:手电筒|闪光灯)|turn\\s+off\\s+(?:flashlight|torch)")
        private val L1_SCREENSHOT_REGEX = Regex("(?:截屏|截图|take\\s+screenshot|screenshot)")
        private val L1_QUICK_SETTINGS_REGEX = Regex("(?:打开|拉出|下拉)(?:快捷面板|快捷设置|控制中心)|open\\s+quick\\s+settings")
        private val L1_LOCK_SCREEN_REGEX = Regex("(?:^锁屏$|立刻锁屏|帮我锁屏|lock\\s+screen)")
        private val L1_NOTIFICATIONS_REGEX = Regex("(?:打开|展开|下拉)通知栏|open\\s+notifications")
        private val L1_SPLIT_SCREEN_REGEX = Regex("(?:开启|切换)分屏|split\\s+screen")
        private val L1_BACK_REGEX = Regex("^(?:返回|返回上一页|back)$")
        private val L1_HOME_REGEX = Regex("^(?:回桌面|返回桌面|回到主屏幕|home)$")
        private val L1_RECENTS_REGEX = Regex("(?:打开)?最近任务|recent\\s+apps")
        private val L1_VOLUME_SET_REGEX = Regex("(?:调大|增大|提高|调小|减小|降低|设置)音量|音量调到|媒体静音|volume\\s+(?:up|down|mute)")
        private val L1_RINGER_REGEX = Regex("(?:切换|设为|调为)(?:震动|振动|静音模式|响铃)|set\\s+ringer")
        private val L1_MEDIA_KEY_REGEX = Regex("(?:播放音乐|暂停播放|下一首|上一首|next\\s+track|previous\\s+track|pause\\s+music)")
        private val L1_OPEN_CAMERA_REGEX = Regex("^(?:请|帮我)?(?:打开|启动)(?:相机|照相机)(?:预览)?$|^open\\s+camera$")
        private val L1_OPEN_RECORDER_REGEX = Regex("^(?:请|帮我)?(?:打开|启动)(?:录音机|系统录音机)$|^open\\s+recorder$")
        private val L1_DRAFT_DIAL_REGEX = Regex("(?:打开拨号盘|填入号码|准备拨打|dial\\s+draft)")
        private val L1_DRAFT_SMS_REGEX = Regex("^(?:请|帮我)?(?:起草短信|新建短信草稿|打开短信草稿|sms\\s+draft)[:：\\s]*")
        private val L1_DRAFT_EVENT_REGEX = Regex("^(?:请|帮我)?(?:新建日程|创建日程草稿|添加日程|calendar\\s+draft)[:：\\s]*")
        private val L1_OPEN_MAP_REGEX = Regex("^(?:请|帮我)?(?:地图搜索|导航到|地图查看|open\\s+map)[:：\\s]*")
        private val L1_WRITE_CLIPBOARD_REGEX = Regex("^(?:请|帮我)?(?:复制到剪贴板|写入剪贴板|copy\\s+to\\s+clipboard)[:：\\s]*")
        private val L1_SHARE_SHEET_REGEX = Regex("^(?:请|帮我)?(?:系统分享|分享文本|share\\s+text)[:：\\s]*")
        private val L1_LOCAL_NOTE_REGEX = Regex("^(?:请|帮我)?(?:记一条本地备忘|本地备忘|添加备忘|local\\s+note)[:：\\s]*")
        private const val APP_COMMAND_FILLER =
            "现在|马上|立刻|直接|请你|请|帮我看看|帮我先|帮我|给我|麻烦帮我|麻烦你|麻烦|我想|我要|想去|想用|先|再"
        private val OPEN_APP_PREFIX_REGEX = Regex(
            "^(?:(?:$APP_COMMAND_FILLER)[\\s,，、]*)*(?:打开|启动|进入|open\\s+)",
            RegexOption.IGNORE_CASE,
        )
        private val COMPOUND_APP_PREFIX_REGEX = Regex(
            "^(?:(?:$APP_COMMAND_FILLER)[\\s,，、]*)*(?:想去|想用|帮我看看|用|去|到|在)",
        )
        private val LEADING_CONNECTOR_REGEX = Regex("^(?:然后|接着|再|并|帮我|给我)\\s*")
    }
}
