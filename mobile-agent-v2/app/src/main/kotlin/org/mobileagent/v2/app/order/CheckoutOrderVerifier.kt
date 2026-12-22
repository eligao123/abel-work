package org.mobileagent.v2.app.order

object CheckoutOrderVerifier {
    fun mayAdvance(snapshot: OrderSummarySnapshot?): Boolean = snapshot?.isComplete() == true

    fun parsePayableAmountCents(text: String?): Long? {
        val raw = text?.replace(",", "") ?: return null
        val match = Regex("(?:实付|应付|合计|¥|￥)?\\s*(\\d+(?:\\.\\d{1,2})?)").find(raw) ?: return null
        val amount = match.groupValues[1].toBigDecimalOrNull() ?: return null
        return runCatching { amount.movePointRight(2).longValueExact() }.getOrNull()
    }

    data class NodeText(val text: String?, val description: String?)
    fun summary(lines: List<String>, nodes: List<NodeText>): CheckoutSummary {
        val all = (lines + nodes.flatMap { listOfNotNull(it.text, it.description) }).map(String::trim).filter(String::isNotEmpty)
        val amount = all.firstOrNull { Regex("(?:¥|￥|实付|合计)\\s*\\d+(?:[.]\\d{1,2})?").containsMatchIn(it) }
        val item = all.firstOrNull { it.length in 2..40 && !it.contains(Regex("\\d{2,}")) }
        return CheckoutSummary(amount, item)
    }
}
