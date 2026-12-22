package org.mobileagent.v2.kernel

import java.text.Normalizer

/** Local financial commit labels. Model risk annotations never grant execution authority. */
object FinancialActionRisk {
    fun requiresApproval(label: String): Boolean {
        val text = normalize(label)
        return FINAL_PAYMENT.containsMatchIn(text) || ENGLISH_PAYMENT.containsMatchIn(text) ||
            PAYMENT_BUTTON.matches(text)
    }

    internal fun isPaymentContext(label: String): Boolean {
        val text = normalize(label)
        return PAYMENT_CONTEXT.containsMatchIn(text) || PAYMENT_CREDENTIAL.containsMatchIn(text)
    }

    internal fun isConfirmationControl(label: String): Boolean = CONFIRMATION_CONTROL.matches(normalize(label))

    internal fun isPaymentCredentialPrompt(label: String): Boolean = PAYMENT_CREDENTIAL.containsMatchIn(normalize(label))

    internal fun isKeypadDigit(label: String): Boolean =
        normalize(label).let { it.length == 1 && it[0] in '0'..'9' }

    private fun normalize(label: String): String = Normalizer.normalize(label, Normalizer.Form.NFKC)
        .replace(FORMAT_CONTROLS, "").trim()

    private val FINAL_PAYMENT = Regex(
        "(?:确认|立即|继续|马上|完成|同意|点击|授权|滑动)\\s*(?:并|以|后)?[\\s：:]*" +
            "(?:付款|支付|扣款|付费|购买|结算|转[账帳]|充值|续费|续订|提现|汇款|下单)|" +
            "去支付|一键支付|提交\\s*(?:订单|付费交易|转[账帳]|充值)|" +
            "(?:付款|支付|充值|续费|订阅)\\s*[¥$€£]\\s*\\d|" +
            "[¥$€£]\\s*\\d+(?:\\.\\d+)?(?:\\s*[/／]\\s*[月年])?\\s*(?:付款|支付|订阅|购买)|" +
            "(?:开通|开启|启用|同意|授权|确认|签约).*(?:免密|自动扣款|代扣|自动续费|付费续费|付费订阅|连续包月|连续包年|先用后付)|" +
            "(?:免密|自动扣款|代扣|自动续费|付费续费|付费订阅|先用后付).*签约",
    )
    private val ENGLISH_PAYMENT = Regex(
        "(?i)(?<![a-z0-9])(?:pay(?:\\s+now)?(?!\\s+(?:later|settings|methods?|history))|" +
            "confirm\\s+(?:payment|charge|purchase|transfer|top[ -]?up|recharge|order|withdrawal)|" +
            "complete\\s+(?:purchase|checkout)|" +
            "place\\s+(?:your\\s+)?order|(?:buy|purchase|subscribe|recharge|renew)\\s+now|" +
            "transfer\\s+(?:money|funds)|send\\s+money|" +
            "(?:enable|authorize|activate)\\s+(?:auto[ -]?renewal|auto[ -]?pay|password[ -]?free\\s+payment|recurring\\s+billing))(?![a-z0-9])",
    )
    private val PAYMENT_BUTTON = Regex(
        "(?i)(?:支付|付款|扣款|转[账帳]|汇款|充值|续费|提现|免密支付|自动续费|付费订阅|" +
            "pay|payment|withdraw|purchase|transfer|recharge|top[ -]?up)[ !！。]*",
    )
    private val PAYMENT_CONTEXT = Regex(
        "(?i)应付(?:金额)?\\s*[:：¥$€£]|应付金额|实付金额|待支付金额|付款金额|支付金额|转[账帳]金额|汇款金额|充值金额|提现金额|" +
            "免密支付|代扣协议|自动续费|付费续费|连续包月|连续包年|先用后付|total due|amount due|payment amount|" +
            "transfer amount|recharge amount|auto[ -]?renewal|recurring (?:payment|billing)",
    )
    private val PAYMENT_CREDENTIAL = Regex(
        "(?i)(?:交易|支付|付款|转[账帳])(?:密码|验证码)|(?:payment|transaction|transfer)\\s+(?:pin|password|verification code)",
    )
    private val CONFIRMATION_CONTROL = Regex(
        "(?i)(?:确定|确认|提交|同意|完成|发送|授权|开通|立即开通|同意并开通|确认并继续|" +
            "confirm|ok|submit|agree|continue|authorize|done|send)[ !！。]*",
    )
    private val FORMAT_CONTROLS = Regex("[\\u200B-\\u200F\\uFEFF\\u202A-\\u202E\\u2066-\\u2069]")
}
