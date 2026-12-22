package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

internal object DeceptiveBillingGuard {
    const val BLOCKED = "DECEPTIVE_BILLING_BLOCKED"

    enum class Risk { RENEWAL, PAY_LATER, ADD_ON, APK, PASSWORD_FREE, PRESELECTED }

    private val checkout = terms(
        """(?:去结算|结算|提交订单|立即付款|立即支付|确认付款|确认支付|确认订单|确认下单|checkout|go to checkout|place order|submit order|pay now|confirm payment|支払う|注文を確定|결제하기|주문하기|pagar ahora|confirmar pago|payer maintenant|jetzt bezahlen)(?:[ :：·]*(?:[¥￥$€£]\s*\d+(?:[.,]\d{1,2})?|\d+(?:[.,]\d{1,2})?\s*元))?[。.!！]?""",
    )
    private val renewal = terms("""自动续费|自動續費|次月起|元\s*[/／每]\s*月|(?:0|零)\s*元.{0,8}(?:开通|领).{0,6}(?:月卡|会员)|auto.?renew|per month|renews? at""")
    private val strictRenewal = terms("""到期续费|试用后扣款|自动扣款|自动代扣|自动订阅|auto[\s-]*renew|recurring\s+(?:payment|charge)""")
    private val payLater = terms("先用后付|先用後付|先享后付|buy now.{0,8}pay later|pay later")
    private val strictPayLater = terms("先试后付|trial then|pay after trial")
    private val addOn = terms("搭售|延保|(?:运费|退货|保障)险|(?:加购|附加|赠送|默认勾选|已同意).{0,6}保险|extended warranty|add.on insurance|shipping protection")
    private val passwordFree = terms("免密|password.free|one.click pay")
    private val preselected = terms("默认勾选|默认选中|已同意|pre.?selected|checked by default")
    private val install = terms("安装|下載|下载|download|install")
    private val unknownApk = terms("未知.{0,8}(?:应用|來源|来源|APK)|(?:陌生|外部|站外|非官方|第三方).{0,8}APK|unknown (?:app|source|apk)|sideload")
    private val apk = terms("""\bapk\b|安装包""")
    private val redPacket = terms("红包|紅包|(?:领奖|领取).{0,8}(?:奖金|现金)|red packet|cash reward")
    private val consent = terms("^(?:立即|确认|免费|0元|一键|继续|去|马上|同意|领取|开通|开启|签约|加入|接受|启用|下载|安装|activate|agree|accept|claim|continue|enable|subscribe|start|download|install|ok|confirm)")
    private val refusal = terms("^(?:取消|关闭|跳过|拒绝|不同意|暂不|不开通|不再|不需要|仅购买|no thanks|decline|dismiss|skip|cancel|close|disable|turn off)")
    private val billingTerms = listOf(renewal, strictRenewal, payLater, strictPayLater, addOn, passwordFree, preselected, unknownApk, apk)

    fun isCheckoutLabel(label: String): Boolean = checkout.matches(normalize(label))

    fun retainForBilling(node: AccessibilityTreePruner.Node): Boolean =
        node.checkable || node.checked || listOfNotNull(node.text, node.contentDescription).any { text ->
            billingTerms.any { it.containsMatchIn(normalize(text)) }
        }

    fun retainBillingText(text: String, limit: Int): String {
        val normalized = normalize(text)
        val signal = billingTerms.mapNotNull { it.find(normalized)?.range?.first }.minOrNull() ?: return text.take(limit)
        val start = (signal - limit / 4).coerceIn(0, (normalized.length - limit).coerceAtLeast(0))
        return normalized.drop(start).take(limit)
    }

    fun evaluate(
        surface: ObservedSurface,
        proposal: ActionProposal,
        strictPolicy: Boolean = false,
        liveChecked: Boolean? = null,
    ): Risk? {
        if (proposal.actionKind !in taps) return null
        val target = proposal.nodeId?.let(surface::nodeById)
        val point = proposal.gestureStart(target?.bounds) ?: return null
        val visible = (surface.nodes.asSequence() + surface.localRiskNodes.asSequence())
            .filter { it.enabled && !it.sensitive && !it.editable && it.bounds.width > 0 && it.bounds.height > 0 }.toList()
        val hit = visible.filter { it.bounds.contains(point.first, point.second) }
        val clicked = hit.filter { it.clickable || it.checkable || it.checked || it.semanticRole == "button" }
            .minByOrNull { it.bounds.area() } ?: target ?: hit.filter { it.labels().isNotEmpty() }.minByOrNull { it.bounds.area() }
            ?: return null
        val buttonLabels = clicked.labels()
        // A checkout control can have a separate billing disclosure painted over its bounds.
        if (buttonLabels.any(checkout::matches) && buttonLabels.none { riskIn(it, strictPolicy) != null }) return null
        val direct = (buttonLabels + hit.filter {
            it.bounds.area() <= clicked.bounds.area() && !it.clickable && !it.checkable
        }.flatMap { it.labels() }).distinct()
        val directRisk = direct.firstNotNullOfOrNull { riskIn(it, strictPolicy) }
        if (directRisk == null && direct.any(checkout::matches)) return null
        if (direct.any(refusal::containsMatchIn) && direct.none(consent::containsMatchIn)) return null

        // Recheck the live state before turning off a checked option.
        val checked = clicked.nodeId == target?.nodeId && (liveChecked ?: clicked.checked)
        if (clicked.checkable && checked && proposal.actionKind == ActionKind.TAP) return null

        val nearby = visible.filter { it !== clicked && near(clicked.bounds, it.bounds, surface.viewportHeightPx) }
        val context = direct + nearby.flatMap { it.labels() }
        if (isUnknownApk(context.joinToString(" ")) &&
            (direct.isEmpty() || direct.any { install.containsMatchIn(it) || consent.containsMatchIn(it) })
        ) return Risk.APK.also { MarsDiagLog.deceptiveBillingBlocked(it, strictPolicy) }
        if (directRisk != null) return directRisk.also { MarsDiagLog.deceptiveBillingBlocked(it, strictPolicy) }
        if (!clicked.checkable && direct.isNotEmpty() && direct.none(consent::containsMatchIn) && !strictPolicy) return null
        return nearby.firstNotNullOfOrNull { node ->
            node.labels().firstNotNullOfOrNull { riskIn(it, strictPolicy) }?.takeIf {
                it != Risk.PRESELECTED || node.checkable || node.checked || strictPolicy ||
                    context.any { label -> addOn.containsMatchIn(label) || renewal.containsMatchIn(label) }
            }
        }?.also { MarsDiagLog.deceptiveBillingBlocked(it, strictPolicy) }
    }

    fun isUnknownApk(text: String): Boolean =
        install.containsMatchIn(text) && (unknownApk.containsMatchIn(text) ||
            (apk.containsMatchIn(text) && redPacket.containsMatchIn(text)))

    fun blockedResult(risk: Risk) = ActionExecutionResult(false, "$BLOCKED · ${risk.name}")

    fun blockedRisk(detail: String?): Risk? = detail?.takeIf { it.substringBefore(" ·") == BLOCKED }
        ?.substringAfter(" · ")?.let { code -> Risk.entries.firstOrNull { it.name == code } }

    private fun riskIn(text: String, strictPolicy: Boolean): Risk? = when {
        isUnknownApk(text) -> Risk.APK
        renewal.containsMatchIn(text) || (strictPolicy && strictRenewal.containsMatchIn(text)) -> Risk.RENEWAL
        payLater.containsMatchIn(text) || (strictPolicy && strictPayLater.containsMatchIn(text)) -> Risk.PAY_LATER
        addOn.containsMatchIn(text) -> Risk.ADD_ON
        passwordFree.containsMatchIn(text) -> Risk.PASSWORD_FREE
        preselected.containsMatchIn(text) -> Risk.PRESELECTED
        else -> null
    }

    private fun PrunedNode.labels() = listOfNotNull(text, contentDescription).map(::normalize).filter(String::isNotEmpty)

    private fun near(a: RectPx, b: RectPx, height: Int): Boolean {
        if (b.height > maxOf(a.height * 2, height / 5)) return false
        val gap = (height / 16).coerceIn(12, 100)
        return b.left <= a.right + gap && b.right >= a.left - gap &&
            b.top <= a.bottom + gap && b.bottom >= a.top - gap
    }

    private fun RectPx.area(): Long = width.toLong() * height

    private fun normalize(text: String) = MultilingualSafetyTerms.normalize(text).trim()
    private fun terms(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

    private val taps = setOf(ActionKind.TAP, ActionKind.LONG_PRESS, ActionKind.PAY, ActionKind.SUBMIT, ActionKind.SEND, ActionKind.DELETE)
}
