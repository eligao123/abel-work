package org.mobileagent.v2.app.tool

import org.mobileagent.v2.kernel.SensitiveTextRedactor

object ToolOutputSanitizer {
    data class Sanitized(val result: ToolResult, val redacted: Boolean)

    private val phone = Regex("(?<!\\d)(?:\\+?\\d{1,3}[ -]?)?1[3-9]\\d(?:[ -]?\\d){8}(?!\\d)")
    private val addressKey = Regex("(?i)(收货地址|配送地址|详细地址|地址|shipping_address|delivery_address|address)(\\s*[:=：]\\s*)([^,，;；\\n]+)")
    private val orderKey = Regex("(?i)(订单号|订单编号|交易单号|order_id|order_no|trade_no)(\\s*[:=：]\\s*)([A-Za-z0-9_-]{5,})")
    private val longOrder = Regex("(?i)\\b(?:ORD|MT|TB)[A-Z0-9_-]{8,}\\b")
    private val secret = Regex("(?i)(password|passwd|secret|api[_ -]?key|token|cookie|authorization|private[_ -]?key)(\\s*[:=：]\\s*)([^\\s,，;；]+)")
    private val sensitiveDataKey = Regex("(?i)^(?:password|passwd|secret|api[_ -]?key|token|cookie|authorization|private[_ -]?key|otp|验证码|shipping_address|delivery_address|address|收货地址|配送地址|详细地址|地址|order_id|order_no|trade_no|订单号|订单编号|交易单号)$")
    private val otp = Regex("(?i)(otp|验证码)(\\s*[:=：]\\s*)(\\d{4,8})")

    fun sanitize(result: ToolResult): Sanitized {
        var changed = false
        lateinit var clean: (Any?) -> Any?
        fun cleanMap(map: Map<*, *>): Map<String, Any?> = map.entries.associate { (key, item) ->
            val safeKey = (clean(key) as? String) ?: key.toString()
            val safeItem = if (item != null && key is String && sensitiveDataKey.matches(key)) {
                changed = true
                "[REDACTED]"
            } else clean(item)
            safeKey to safeItem
        }
        clean = { value -> when (value) {
            is String -> redact(value).also { if (it != value) changed = true }
            is Map<*, *> -> cleanMap(value)
            is List<*> -> value.map { clean(it) }
            is Set<*> -> value.map { clean(it) }.toSet()
            is Array<*> -> value.map { clean(it) }
            else -> value
        } }
        val sanitized = result.copy(
            output = clean(result.output) as String,
            summary = result.summary?.let { clean(it) as String },
            errorDetail = result.errorDetail?.let { clean(it) as String },
            correctionHint = result.correctionHint?.let { clean(it) as String },
            data = cleanMap(result.data),
        )
        return Sanitized(sanitized.copy(redacted = sanitized.redacted || changed), changed)
    }

    fun redact(text: String): String {
        var value = SensitiveTextRedactor.redact(text)
        value = addressKey.replace(value) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED_ADDRESS]" }
        value = orderKey.replace(value) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED_ORDER_ID]" }
        value = longOrder.replace(value, "[REDACTED_ORDER_ID]")
        value = secret.replace(value) { match ->
            val replacement = if (match.groupValues[1].contains("api", true) || match.groupValues[1].contains("private", true)) "[REDACTED_KEY]" else "[REDACTED_SECRET]"
            "${match.groupValues[1]}${match.groupValues[2]}$replacement"
        }
        value = otp.replace(value) { "${it.groupValues[1]}${it.groupValues[2]}[REDACTED_OTP]" }
        value = phone.replace(value, "[REDACTED_PHONE]")
        return value
    }

    fun truncateOutput(text: String, maxChars: Int): Pair<String, Boolean> {
        require(maxChars >= 64)
        if (text.length <= maxChars) return text to false
        val marker = "\n... [TRUNCATED orig_chars=${text.length}] ...\n"
        val available = maxChars - marker.length
        val head = (available * 0.65).toInt().coerceAtLeast(0)
        val tail = (available - head).coerceAtMost((maxChars * 0.30).toInt()).coerceAtLeast(0)
        val adjustedHead = (available - tail).coerceAtLeast(0)
        val prefix = safeEnd(text, adjustedHead)
        val suffix = safeStart(text, tail)
        return (prefix + marker + suffix).take(maxChars) to true
    }

    fun distillSummary(output: String, existingSummary: String?, maxChars: Int = 180): String? {
        require(maxChars > 0)
        val source = existingSummary?.takeIf { it.isNotBlank() } ?: output.lineSequence().firstOrNull()?.trim().orEmpty()
        return source.take(maxChars).takeIf(String::isNotBlank)
    }

    private fun safeEnd(text: String, count: Int): String {
        var end = count.coerceIn(0, text.length)
        if (end > 0 && end < text.length && Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) end--
        return text.take(end)
    }

    private fun safeStart(text: String, count: Int): String {
        var start = (text.length - count).coerceIn(0, text.length)
        if (start > 0 && start < text.length && Character.isLowSurrogate(text[start]) && Character.isHighSurrogate(text[start - 1])) start++
        return text.substring(start)
    }
}
