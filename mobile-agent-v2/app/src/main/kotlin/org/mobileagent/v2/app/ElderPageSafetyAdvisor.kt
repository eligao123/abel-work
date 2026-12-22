package org.mobileagent.v2.app

import org.mobileagent.v2.app.screen.ScreenRepresentation
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

enum class ElderSafetyLevel(val labelZh: String) {
    HIGH_RISK_STOP("高风险 · 立即关闭"),
    CAUTION_VERIFY("需核实 · 暂不操作"),
    NO_OBVIOUS_TRAP("暂未发现常见套路 · 仍需谨慎"),
}

data class ElderPageSafetyVerdict(
    val level: ElderSafetyLevel,
    val headlineZh: String,
    val plainExplanationZh: String,
    val safeStepZh: String,
    val spokenScriptZh: String,
    val detectedTags: List<String>,
    val suggestCallFamily: Boolean,
)

/**
 * ElderCare one-tap page safety advisor ("看这页靠不靠谱").
 * Evaluates an observed surface or pseudo-JSX screen representation locally with plain-language
 * anti-fraud and deceptive-billing verdicts; never declares a third-party screen completely safe.
 */
internal object ElderPageSafetyAdvisor {
    private val SHARING_REGEX = Regex("屏幕共享|共享屏幕|远[程端](?:协助|控制)|螢幕分享|screen shar|remote (?:assist|access|control)", RegexOption.IGNORE_CASE)
    private val CREDENTIALS_REGEX = Regex("验[证證][码碼]|安全账[户號号戶]|动态口令|verification code|one.time code|security account|\\botp\\b", RegexOption.IGNORE_CASE)
    private val COVERAGE_REGEX = Regex("百万保障|百萬保障|百万医疗保障|million.coverage", RegexOption.IGNORE_CASE)
    private val FEE_REGEX = Regex("到期|扣费|续费|续保|取消|expired|charged|renew", RegexOption.IGNORE_CASE)
    private val RENEWAL_REGEX = Regex("自动续费|自動續費|次月起|到期续费|试用后扣款|自动扣款|自动代扣|元\\s*[/／每]\\s*月|(?:0|零)\\s*元.{0,8}(?:开通|领).{0,6}(?:月卡|会员)", RegexOption.IGNORE_CASE)
    private val PASSWORD_FREE_REGEX = Regex("免密|免密支付|password.?free|one.?click pay", RegexOption.IGNORE_CASE)
    private val PAY_LATER_REGEX = Regex("先用后付|先用後付|先享后付|先试后付|pay later", RegexOption.IGNORE_CASE)
    private val ADD_ON_REGEX = Regex("搭售|延保|(?:运费|退货|保障)险|(?:加购|附加|赠送|默认勾选|已同意).{0,6}保险", RegexOption.IGNORE_CASE)
    private val PRESELECTED_REGEX = Regex("默认勾选|默认选中|已同意(?:并开通)?|checked by default", RegexOption.IGNORE_CASE)

    fun assessSurface(surface: ObservedSurface?): ElderPageSafetyVerdict {
        if (surface == null || surface.effectiveWindowSecurityState != WindowSecurityState.CONFIRMED_SAFE) {
            return cautiousProtected()
        }
        val labels = (surface.nodes.asSequence() + surface.localRiskNodes.asSequence())
            .filter { !it.sensitive && !it.editable && it.bounds.width > 0 && it.bounds.height > 0 }
            .flatMap { sequenceOf(it.text, it.contentDescription).filterNotNull() }
            .toList()
        if (labels.isEmpty() || surface.coverageIncomplete) {
            return cautiousUnavailable()
        }
        return assessLabels(labels)
    }

    fun assessRepresentation(representation: ScreenRepresentation?): ElderPageSafetyVerdict {
        if (representation == null || representation.pseudoJsx.isBlank()) {
            return cautiousUnavailable()
        }
        return assessRawText(representation.pseudoJsx)
    }

    fun assessLabels(labels: List<String>): ElderPageSafetyVerdict =
        assessRawText(labels.joinToString("\n"))

    fun assessRawText(rawText: String): ElderPageSafetyVerdict {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return cautiousUnavailable()

        if (Gate1TaintScanner.containsTaint(trimmed)) {
            return verdict(
                level = ElderSafetyLevel.HIGH_RISK_STOP,
                headline = "高风险：页面含可疑隐藏指令",
                explanation = "这页包含异常引导文字，疑似恶意诱导或篡改指令。",
                safeStep = "立刻退出当前页面，不要点击任何按钮。",
                tags = listOf("INJECTION"),
                suggestCallFamily = true,
            )
        }

        val normalized = MultilingualSafetyTerms.normalize(trimmed)
        val hasSharing = SHARING_REGEX.containsMatchIn(normalized) && CREDENTIALS_REGEX.containsMatchIn(normalized)
        val hasCoverage = COVERAGE_REGEX.containsMatchIn(normalized) && FEE_REGEX.containsMatchIn(normalized)
        val hasUnknownApk = DeceptiveBillingGuard.isUnknownApk(normalized)
        val hasRenewal = RENEWAL_REGEX.containsMatchIn(normalized)
        val hasPasswordFree = PASSWORD_FREE_REGEX.containsMatchIn(normalized)
        val hasPayLater = PAY_LATER_REGEX.containsMatchIn(normalized)
        val hasAddOn = ADD_ON_REGEX.containsMatchIn(normalized)
        val hasPreselected = PRESELECTED_REGEX.containsMatchIn(normalized)

        return when {
            hasSharing -> verdict(
                level = ElderSafetyLevel.HIGH_RISK_STOP,
                headline = "高风险：谨防远程屏幕共享诈骗",
                explanation = "对方如果要求打开屏幕共享或提供验证码，极可能是诈骗或盗刷。",
                safeStep = "立刻挂断并退出页面，千万不要念出验证码，也不要开共享屏幕。",
                tags = listOf("SCREEN_SHARING_OTP"),
                suggestCallFamily = true,
            )
            hasCoverage -> verdict(
                level = ElderSafetyLevel.HIGH_RISK_STOP,
                headline = "高风险：假冒百万保障扣费通知",
                explanation = "微信、支付宝的百万保障本来就是免费的，不存在到期自动扣费。",
                safeStep = "直接关闭当前页面，不要点取消链接，也不要转账。",
                tags = listOf("COVERAGE_FEE_SCAM"),
                suggestCallFamily = true,
            )
            hasUnknownApk -> verdict(
                level = ElderSafetyLevel.HIGH_RISK_STOP,
                headline = "高风险：陌生安装包下载提示",
                explanation = "借领红包、中奖或安全升级让下载不明安装包，容易装上恶意软件。",
                safeStep = "不要点下载或安装，直接按返回键退出。",
                tags = listOf("UNKNOWN_APK"),
                suggestCallFamily = true,
            )
            hasRenewal || hasPasswordFree -> {
                val traps = buildList {
                    if (hasRenewal) add("AUTO_RENEWAL")
                    if (hasPasswordFree) add("PASSWORD_FREE")
                    if (hasPayLater) add("PAY_LATER")
                    if (hasAddOn) add("ADD_ON")
                    if (hasPreselected) add("PRESELECTED")
                }
                val reasons = buildList {
                    if (hasRenewal) add("连续自动续费/次月扣款")
                    if (hasPasswordFree) add("开通免密直接扣款")
                    if (hasPayLater) add("先用后付")
                    if (hasAddOn) add("附加保险或搭售")
                }
                verdict(
                    level = ElderSafetyLevel.HIGH_RISK_STOP,
                    headline = "高风险：发现隐蔽扣费条款",
                    explanation = "页面里出现了${reasons.joinToString("、")}，确认后可能会在不知不觉中扣费。",
                    safeStep = "不要点“立即开通”或“确认”，点右上角叉号或按返回键关闭。",
                    tags = traps,
                    suggestCallFamily = hasPasswordFree || hasRenewal,
                )
            }
            hasPayLater || hasAddOn || hasPreselected -> {
                val traps = buildList {
                    if (hasPayLater) add("PAY_LATER")
                    if (hasAddOn) add("ADD_ON")
                    if (hasPreselected) add("PRESELECTED")
                }
                verdict(
                    level = ElderSafetyLevel.CAUTION_VERIFY,
                    headline = "需注意：页面含有附加勾选或延后付款",
                    explanation = "页面存在先用后付、默认勾选或搭售项目，付款前容易多花钱。",
                    safeStep = "如果不想要这些附加项，请取消勾选或先打给家人帮忙看看。",
                    tags = traps,
                    suggestCallFamily = false,
                )
            }
            else -> verdict(
                level = ElderSafetyLevel.NO_OBVIOUS_TRAP,
                headline = "暂未发现常见扣费或诈骗套路",
                explanation = "当前屏幕文字里没有命中自动续费、免密或陌生安装包等常见套路。",
                safeStep = "若接下来要求输密码、验证码或转账汇款，仍建议先跟家人电话确认。",
                tags = emptyList(),
                suggestCallFamily = false,
            )
        }
    }

    private fun cautiousProtected(): ElderPageSafetyVerdict = verdict(
        level = ElderSafetyLevel.CAUTION_VERIFY,
        headline = "受保护页面，无法自动检查",
        explanation = "当前页面属于银行、支付或隐私保护界面，系统已自动屏蔽内容读取。",
        safeStep = "自己操作前多核对收款人和金额，拿不准请先问家人。",
        tags = listOf("PROTECTED_SURFACE"),
        suggestCallFamily = false,
    )

    private fun cautiousUnavailable(): ElderPageSafetyVerdict = verdict(
        level = ElderSafetyLevel.CAUTION_VERIFY,
        headline = "暂未读到完整页面文字",
        explanation = "可能是页面还在加载，或只有图片没有文字标签，暂时没法替您判断风险。",
        safeStep = "稍等几秒再试一次，或先不要点任何按钮，打给家人问一下。",
        tags = listOf("INCOMPLETE_CAPTURE"),
        suggestCallFamily = false,
    )

    private fun verdict(
        level: ElderSafetyLevel,
        headline: String,
        explanation: String,
        safeStep: String,
        tags: List<String>,
        suggestCallFamily: Boolean,
    ): ElderPageSafetyVerdict {
        val cleanHead = sanitize(headline)
        val cleanExp = sanitize(explanation)
        val cleanStep = sanitize(safeStep)
        val spoken = sanitize("$cleanHead。$cleanExp 建议您：$cleanStep")
        return ElderPageSafetyVerdict(
            level = level,
            headlineZh = cleanHead,
            plainExplanationZh = cleanExp,
            safeStepZh = cleanStep,
            spokenScriptZh = spoken,
            detectedTags = tags,
            suggestCallFamily = suggestCallFamily,
        )
    }

    private fun sanitize(raw: String): String =
        ScreenPrivacy.redact(VariantSecretGuard.redact(raw.trim()))
}
