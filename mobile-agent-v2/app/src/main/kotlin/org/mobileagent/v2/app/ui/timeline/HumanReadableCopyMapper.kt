package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.MarsLocalizedCopy
import org.mobileagent.v2.app.MarsLocalizedCopy.Line
import org.mobileagent.v2.app.fastbrain.DeviceEnvironmentAppCatalog
import java.util.Locale
import org.mobileagent.v2.app.isSecurityBlockReason
import org.mobileagent.v2.app.research.WebFetchFailure
import org.mobileagent.v2.app.research.WebFetchResult

/** Display copy for device-control receipts, traces, and web research. */
object HumanReadableCopyMapper {
    internal fun formatPaymentApproval(raw: String, developerMode: Boolean, locale: Locale = Locale.CHINA): String =
        if (!developerMode && isPaymentApproval(raw)) MarsLocalizedCopy.text(Line.PAYMENT, locale) else raw

    internal fun webResearchFailureNote(failure: WebFetchResult.Rejected): String {
        val detail = when (failure.reason) {
            WebFetchFailure.UNSAFE_DESTINATION -> "公开来源网址未通过安全校验"
            WebFetchFailure.NON_PUBLIC_IP -> "目标解析到非公网 IP，可能是代理 Fake-IP 触发拦截"
            WebFetchFailure.DNS_FAILURE -> "公开来源域名解析失败"
            WebFetchFailure.TIMEOUT -> "访问公开来源超时"
            WebFetchFailure.HTTP_REJECTED -> "公开来源拒绝访问（HTTP ${failure.httpStatus ?: "错误"}）"
            WebFetchFailure.REDIRECT_LIMIT -> "公开来源跳转次数超限"
            WebFetchFailure.UNSUPPORTED_RESPONSE -> "公开来源返回无法读取的内容"
            WebFetchFailure.TOO_LARGE -> "公开网页超过抓取大小上限"
            WebFetchFailure.IO_ERROR -> "公开来源网络或 TLS 连接失败"
            WebFetchFailure.TAINT_BLOCKED -> "网页内容被 Gate 1 拦截"
            WebFetchFailure.CANCELLED -> "网页研究任务已停止"
        }
        return "$detail（${failure.reason.name}）。"
    }

    internal fun webResearchFailureCode(note: String): WebFetchFailure? {
        val detail = note.trim().removeSuffix("。")
        val code = detail.substringAfterLast('（').removeSuffix("）")
        return WEB_FETCH_FAILURES[code]
            ?: WebFetchFailure.HTTP_REJECTED.takeIf { LEGACY_HTTP_REJECTION.matches(detail) }
    }

    internal fun formatWebResearchNote(raw: String, developerMode: Boolean, locale: Locale = Locale.CHINA): String {
        if (developerMode) return raw
        val blocked = WEB_RESEARCH_BLOCK_COUNT.matchEntire(raw)
        if (blocked != null) {
            val count = blocked.groupValues[1].ifEmpty { blocked.groupValues[2] }
            return "已跳过 $count 个不安全来源"
        }
        return when (webResearchFailureCode(raw)) {
            WebFetchFailure.UNSAFE_DESTINATION -> "出于安全考虑，无法打开这个网址。"
            WebFetchFailure.NON_PUBLIC_IP -> MarsLocalizedCopy.text(Line.NON_PUBLIC_IP, locale)
            WebFetchFailure.DNS_FAILURE -> "暂时找不到网页地址，请稍后重试。"
            WebFetchFailure.TIMEOUT -> "网页响应太慢，暂时无法读取。"
            WebFetchFailure.HTTP_REJECTED -> "网站拒绝了访问，暂时无法读取。"
            WebFetchFailure.REDIRECT_LIMIT -> "网站反复跳转，暂时无法打开。"
            WebFetchFailure.UNSUPPORTED_RESPONSE -> "这个网页的内容暂时无法读取。"
            WebFetchFailure.TOO_LARGE -> "网页内容太多，暂时无法读取。"
            WebFetchFailure.IO_ERROR -> "暂时连不上这个网站，请稍后重试。"
            WebFetchFailure.TAINT_BLOCKED -> "出于安全考虑，已跳过该网页。"
            WebFetchFailure.CANCELLED -> "网页研究任务已停止。"
            null -> raw
        }
    }

    fun formatFailureReason(rawReason: String, developerMode: Boolean, locale: Locale = Locale.CHINA): String {
        if (developerMode) return rawReason

        val reason = rawReason.trim().removePrefix("任务已中止 · ")
        val code = tag(reason)
        return when {
            isPaymentApproval(reason) -> MarsLocalizedCopy.text(Line.PAYMENT, locale)
            code == "ACTION_EXECUTION_REFUSED" -> SAFETY_BLOCK
            "HALTED_USER_KILL" in reason -> "已触发急停，操作已停止"
            code in setOf("L2_APPROVAL_REFUSED", "L2_TOKEN_REJECTED", "L1_APPROVAL_REQUIRED") ->
                if (locale.language == "zh") "这一步需要你亲自确认，我先替你把关。"
                else MarsLocalizedCopy.text(Line.PAUSED, locale)
            APPROVAL_FAILURE.containsMatchIn(reason) ->
                if (locale.language == "zh") "需要安全确认，本次操作已暂停" else MarsLocalizedCopy.text(Line.PAUSED, locale)
            UNRESPONSIVE.containsMatchIn(reason.substringAfter("subReason=", reason)) ->
                "操作超时或页面没响应，请重试"
            isSecurityBlockReason(code) -> SAFETY_BLOCK
            INTERNAL_CODE.containsMatchIn(reason) -> FAILURE_FALLBACK
            else -> readableText(reason).ifBlank { FAILURE_FALLBACK }
        }
    }

    fun formatTraceStep(rawStep: String, developerMode: Boolean, locale: Locale = Locale.CHINA): String {
        if (developerMode) return rawStep

        val step = rawStep.trim().removePrefix("已执行 · ").removePrefix("EXECUTED · ")
        if (isPaymentApproval(step)) return MarsLocalizedCopy.text(Line.PAYMENT, locale)
        val code = tag(step)
        return when (code) {
            "PLANNED_LAUNCH", "FAST_PATH_LAUNCH" -> {
                val target = step.substringAfter('·', "").substringBefore('·').trim()
                openApp(target)
            }
            "LAUNCH_APP" -> openApp(step.substringAfter('(', "").substringBefore(')').trim())
            "L1_DYNAMIC_BANNER_TOLERATED" -> "页面有弹窗或广告，已自动等待刷新"
            "CLICK", "TAP", "FOCUS_TAP" -> "点击屏幕目标位置"
            "INPUT", "TYPE", "TEXT", "TYPE_TEXT" -> "输入内容"
            "SCROLL", "SWIPE" -> "滑动页面"
            "LONG_PRESS" -> "长按屏幕目标位置"
            "BACK" -> "返回上一页"
            "HOME" -> "返回桌面"
            "OPEN_QUICK_SETTINGS" -> "打开快捷设置"
            "ACTION_EXECUTION_REFUSED" -> "这一步触发安全拦截，已停止"
            "HALTED_USER_KILL" -> "已触发急停，操作已停止"
            else -> when {
                isSecurityBlockReason(code) || APPROVAL_FAILURE.matches(code) ->
                    formatFailureReason(step, developerMode = false, locale = locale)
                else -> readableText(step).ifBlank { "已记录这一步" }
            }
        }
    }

    internal fun hasLeadingStatusCode(receipt: String): Boolean = INTERNAL_CODE.matches(tag(receipt))

    private fun isPaymentApproval(raw: String): Boolean =
        raw.trim().removePrefix("任务已中止 · ").let {
            L2_PAYMENT_HARDWARE_SIGNING.matches(it) || tag(it) in PAYMENT_CODES
        }

    private fun tag(text: String): String =
        text.substringBefore('·').substringBefore('(').substringBefore('（')
            .substringBefore(':').substringBefore('：').trim()

    private fun openApp(packageName: String): String = "打开" + (APP_NAMES[packageName] ?: "应用")

    private fun readableText(text: String): String = text.split('·')
        .map(String::trim)
        .filter { HAN.containsMatchIn(it) && !INTERNAL_CODE.containsMatchIn(it) }
        .joinToString(" · ")

    private const val SAFETY_BLOCK = "安全拦截：这一步未放行，已暂停"
    private val PAYMENT_CODES = setOf("L2_PAYMENT_APP_FOLLOWUP_FORBIDDEN", "L2_PAYMENT_CONFIRMATION_REQUIRED")
    private const val FAILURE_FALLBACK = "这一步没能自动完成，请手动操作一下"
    private val WEB_FETCH_FAILURES = WebFetchFailure.entries.associateBy { it.name }
    private val LEGACY_HTTP_REJECTION = Regex("""公开来源拒绝访问（HTTP (?:\d{3}|错误)）""")
    private val WEB_RESEARCH_BLOCK_COUNT = Regex("""Gate 1 已拦截(?: (\d+) 个污染来源|污染源 (\d+) 个)""")
    private val APP_NAMES = DeviceEnvironmentAppCatalog.candidateLabels("CN")
    private val HAN = Regex("""[\u3400-\u9FFF]""")
    private val INTERNAL_CODE = Regex("""[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+""")
    private val APPROVAL_FAILURE = Regex(
        """\b(?:NEEDS_GATE2|L[12]_APPROVAL_(?:REQUIRED|REFUSED)|L2_(?:TOKEN_REJECTED|SIGNING_UNAVAILABLE|REVERIFY_REJECTED)|""" +
            """STRONGBOX_UNAVAILABLE|HARDWARE_(?:APPROVAL|SIGNING)_(?:DENIED|REJECTED|REFUSED|FAILED))\b|""" +
            """硬件[^。·\r\n]{0,20}(?:拒签|拒绝|失败|不可用)|(?:审批|认证)[^。·\r\n]{0,12}拒签""",
        RegexOption.IGNORE_CASE,
    )
    private val L2_PAYMENT_HARDWARE_SIGNING = Regex(
        """(?:\[快脑拦截 · 需 L2 审批\] )?资金(?:操作|确认)需要\s*L2\s*审批与硬件签名""" +
            """(?:，任务未派发)?。?(?: \(L2_PAYMENT_APP_FOLLOWUP_FORBIDDEN\))?""",
    )
    private val UNRESPONSIVE = Regex(
        """超时|没响应|无响应|未响应|网络|节点|timed?[ _-]?out|deadline[ _]expired|unknown host|no response|not responding|""" +
            """(?<![a-z])(?:network|net|node|socket|connection)(?![a-z=])""",
        RegexOption.IGNORE_CASE,
    )
}
