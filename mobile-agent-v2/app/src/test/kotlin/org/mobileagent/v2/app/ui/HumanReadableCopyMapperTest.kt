package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.research.WebFetchFailure
import org.mobileagent.v2.app.research.WebFetchResult
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper.formatFailureReason
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper.formatPaymentApproval
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper.formatTraceStep
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper.formatWebResearchNote
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper.webResearchFailureNote
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase

class HumanReadableCopyMapperTest {
    @Test
    fun everydayFailureReasonsUsePlainChinese() {
        val cases = mapOf(
            "ACTION_EXECUTION_REFUSED" to "安全拦截：这一步未放行，已暂停",
            "任务已中止 · ACTION_EXECUTION_REFUSED" to "安全拦截：这一步未放行，已暂停",
            "NEEDS_GATE2" to "需要安全确认，本次操作已暂停",
            "L2_APPROVAL_REFUSED · AUTH_TIMEOUT" to "这一步需要你亲自确认，我先替你把关。",
            "硬件审批拒签" to "需要安全确认，本次操作已暂停",
            "GATE2_REJECTED · L2_REVERIFY_REJECTED" to "需要安全确认，本次操作已暂停",
            "NETWORK_ERROR" to "操作超时或页面没响应，请重试",
            "LLM_TIMEOUT" to "操作超时或页面没响应，请重试",
            "GATE2_REJECTED · step=第3步 | action=TAP | node=abc | subReason=NODE_NOT_FOUND" to
                "操作超时或页面没响应，请重试",
            "GATE2_REJECTED · step=第3步 | action=TAP | node=abc | subReason=FLAG_SECURE_PROTECTED" to
                "安全拦截：这一步未放行，已暂停",
            "设备任务已失败。" to "设备任务已失败。",
        )
        for ((raw, expected) in cases) {
            assertEquals(expected, formatFailureReason(raw, developerMode = false), raw)
        }
    }

    @Test
    fun paymentApprovalCopyUsesTheCurrentDeveloperMode() {
        val raw = "资金操作需要 L2 审批与硬件签名，任务未派发。"
        val banner = "[快脑拦截 · 需 L2 审批] $raw (L2_PAYMENT_APP_FOLLOWUP_FORBIDDEN)"
        val expected = "涉及付款操作，需要你确认一下才能继续"

        for (message in listOf(raw, banner, "资金确认需要 L2 审批与硬件签名")) {
            assertEquals(expected, formatPaymentApproval(message, developerMode = false))
            assertEquals(expected, formatFailureReason(message, developerMode = false))
            assertEquals(expected, formatTraceStep(message, developerMode = false))
            assertEquals(message, formatPaymentApproval(message, developerMode = true))
            assertEquals(message, formatFailureReason(message, developerMode = true))
            assertEquals(message, formatTraceStep(message, developerMode = true))
        }
        val unrelated = "[快脑拦截 · 已拒止] 任务暂不可执行 (ACTION_EXECUTION_REFUSED)"
        assertEquals(unrelated, formatPaymentApproval(unrelated, developerMode = false))
        val quoted = "技术说明中提到：$raw"
        assertEquals(quoted, formatPaymentApproval(quoted, developerMode = false))
    }

    @Test
    fun webResearchFailuresUsePlainChineseAndKeepDiagnosticsInDeveloperMode() {
        val expected = mapOf(
            WebFetchFailure.NON_PUBLIC_IP to "当前网络拦截了网页查询，若使用代理，可切换直连后重试。",
            WebFetchFailure.DNS_FAILURE to "暂时找不到网页地址，请稍后重试。",
            WebFetchFailure.TIMEOUT to "网页响应太慢，暂时无法读取。",
            WebFetchFailure.HTTP_REJECTED to "网站拒绝了访问，暂时无法读取。",
            WebFetchFailure.TAINT_BLOCKED to "出于安全考虑，已跳过该网页。",
        )
        for ((failure, everyday) in expected) {
            val raw = webResearchFailureNote(WebFetchResult.Rejected(failure, httpStatus = 403))
            assertEquals(everyday, formatWebResearchNote(raw, developerMode = false))
            assertEquals(raw, formatWebResearchNote(raw, developerMode = true))
            assertTrue(failure.name in raw)
        }
        val fakeIp = "目标解析到非公网 IP，可能是代理 Fake-IP 触发拦截（NON_PUBLIC_IP）。"
        assertEquals(expected[WebFetchFailure.NON_PUBLIC_IP], formatWebResearchNote(fakeIp, developerMode = false))
        assertEquals(fakeIp, formatWebResearchNote(fakeIp, developerMode = true))
        val legacyHttp = "公开来源拒绝访问（HTTP 403）。"
        assertEquals(expected[WebFetchFailure.HTTP_REJECTED], formatWebResearchNote(legacyHttp, developerMode = false))
        assertEquals(legacyHttp, formatWebResearchNote(legacyHttp, developerMode = true))
        assertEquals("公开来源暂无足够证据支持结论。",
            formatWebResearchNote("公开来源暂无足够证据支持结论。", developerMode = false))
    }

    @Test
    fun everydayTraceSummarizesActionsAndOmitsCoordinates() {
        val cases = mapOf(
            "PLANNED_LAUNCH · com.sankuai.meituan" to "打开美团",
            "PLANNED_LAUNCH · com.tencent.mm" to "打开微信",
            "PLANNED_LAUNCH · com.eg.android.AlipayGphone" to "打开支付宝",
            "PLANNED_LAUNCH · com.taobao.taobao" to "打开淘宝",
            "PLANNED_LAUNCH · com.xingin.xhs" to "打开小红书",
            "PLANNED_LAUNCH · com.ss.android.ugc.aweme" to "打开抖音",
            "FAST_PATH_LAUNCH · com.tencent.mm" to "打开微信",
            "LAUNCH_APP(com.tencent.mm)" to "打开微信",
            "L1_DYNAMIC_BANNER_TOLERATED" to "页面有弹窗或广告，已自动等待刷新",
            "L1_DYNAMIC_BANNER_TOLERATED · detail=internal" to "页面有弹窗或广告，已自动等待刷新",
            "CLICK(540,1383)" to "点击屏幕目标位置",
            "已执行 · CLICK(540,1383)" to "点击屏幕目标位置",
            "INPUT(文本)" to "输入内容",
            "TYPE(文本)" to "输入内容",
            "TEXT(len=3)" to "输入内容",
            "SCROLL(540,1383)" to "滑动页面",
            "SWIPE(540,1383->540,242)" to "滑动页面",
            "ACTION_EXECUTION_REFUSED" to "这一步触发安全拦截，已停止",
        )
        for ((raw, expected) in cases) {
            assertEquals(expected, formatTraceStep(raw, developerMode = false), raw)
        }
    }

    @Test
    fun developerModePreservesRawText() {
        val rawValues = listOf(
            "  ACTION_EXECUTION_REFUSED · internal detail  ",
            "PLANNED_LAUNCH · com.sankuai.meituan",
            "L1_DYNAMIC_BANNER_TOLERATED",
            "CLICK(540,1383)",
            "已执行 · CLICK(540,1383)",
        )
        for (raw in rawValues) {
            assertEquals(raw, formatFailureReason(raw, developerMode = true))
            assertEquals(raw, formatTraceStep(raw, developerMode = true))
        }
    }

    @Test
    fun unknownAndEmptyInputsHaveSafeFallbacks() {
        assertEquals("打开应用", formatTraceStep("PLANNED_LAUNCH · com.example.unknown", developerMode = false))
        assertEquals("打开应用", formatTraceStep("PLANNED_LAUNCH · ", developerMode = false))
        assertEquals("已记录这一步", formatTraceStep("UNKNOWN_INTERNAL_STEP(540,1383)", developerMode = false))
        assertEquals("已刷新页面", formatTraceStep("UNKNOWN_INTERNAL_STEP · 已刷新页面", developerMode = false))
        assertEquals("已记录这一步", formatTraceStep("", developerMode = false))
        for (raw in listOf("", "UNRECOGNIZED_ERROR", "任务已中止 · UNRECOGNIZED_ERROR", "Unexpected error")) {
            assertEquals("这一步没能自动完成，请手动操作一下", formatFailureReason(raw, developerMode = false))
        }
    }

    @Test
    fun legacyReceiptsWithFailureCodesUseTheFailedCard() {
        assertEquals(TaskCardPhase.FAILED, MarsTimelineCardSpec.receiptPhase(null, "ACTION_EXECUTION_REFUSED"))
        assertEquals(TaskCardPhase.FAILED, MarsTimelineCardSpec.receiptPhase(null, "UNRECOGNIZED_ERROR"))
        assertEquals(TaskCardPhase.COMPLETED, MarsTimelineCardSpec.receiptPhase(null, "已找到瑞幸咖啡"))
        assertEquals(TaskCardPhase.COMPLETED, MarsTimelineCardSpec.receiptPhase("COMPLETED", "USER_SELECTED_DRINK"))
    }
}
