package org.mobileagent.v2.app.cloud

import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

private const val JSON_WHITESPACE = " \t\r\n"
private const val FENCE = "```"
private const val THINK_OPEN = "<think>"
private const val THINK_CLOSE = "</think>"

/** Attempts a single bounded repair before passing the candidate back to the strict codec. */
internal fun StrictJsonCodec.recoverActionObject(raw: String, allowProse: Boolean): Map<String, Any?> {
    val input = raw.trim { it in JSON_WHITESPACE }.removePrefix("\uFEFF").trimStart { it in JSON_WHITESPACE }
    val text = if (allowProse && input.startsWith(THINK_OPEN, ignoreCase = true)) {
        val end = input.indexOf(THINK_CLOSE, startIndex = THINK_OPEN.length, ignoreCase = true)
        require(end >= 0) { "unclosed action reasoning block" }
        val reasoning = input.substring(THINK_OPEN.length, end)
        require(!reasoning.contains(THINK_OPEN, ignoreCase = true)) { "nested action reasoning block" }
        require(reasoning.none { it < ' ' && it !in JSON_WHITESPACE } && !Gate1TaintScanner.containsTaint(reasoning)) {
            "invalid action reasoning wrapper"
        }
        input.substring(end + THINK_CLOSE.length).trimStart { it in JSON_WHITESPACE }
    } else input
    val start = text.indexOf('{')
    require(start >= 0) { "action JSON object is missing" }
    val prefix = text.substring(0, start)
    val fence = prefix.indexOf(FENCE)
    val before = if (fence >= 0) {
        val language = prefix.substring(fence + FENCE.length).trim { it in JSON_WHITESPACE }
        require(language.isEmpty() || language.equals("json", ignoreCase = true)) { "unsupported action JSON fence" }
        prefix.substring(0, fence)
    } else prefix
    checkActionWrapper(before, allowProse)

    val (json, end) = scanActionObject(text, start)
    val tail = text.substring(end)
    val after = if (fence >= 0) {
        val closing = tail.trimStart { it in JSON_WHITESPACE }
        require(closing.startsWith(FENCE)) { "unclosed action JSON fence" }
        closing.removePrefix(FENCE)
    } else tail
    checkActionWrapper(after, allowProse)
    return parseObject(json)
}

private fun checkActionWrapper(text: String, allowProse: Boolean) {
    if (text.all { it in JSON_WHITESPACE }) return
    val trimmed = text.trim { it in JSON_WHITESPACE }
    require(allowProse && trimmed.any(Char::isLetter) && trimmed.first() != '"' &&
        trimmed !in setOf("null", "true", "false") &&
        text.none { it in "{}[]`<>\uFEFF" || (it < ' ' && it !in JSON_WHITESPACE) } &&
        !Gate1TaintScanner.containsTaint(text)) { "ambiguous action JSON wrapper" }
}

private fun scanActionObject(text: String, start: Int): Pair<String, Int> {
    val stack = ArrayDeque<Char>()
    val json = StringBuilder()
    var quoted = false
    var escaped = false
    var lastToken = -1
    var beforeComma = -1
    for (index in start until text.length) {
        val ch = text[index]
        if (quoted) {
            when {
                escaped -> {
                    require(ch >= ' ') { "invalid control in JSON escape" }
                    json.append(ch)
                    escaped = false
                }
                ch == '\\' -> {
                    json.append(ch)
                    escaped = true
                }
                ch == '"' -> {
                    json.append(ch)
                    quoted = false
                    lastToken = json.lastIndex
                }
                ch == '\n' -> json.append("\\n")
                ch == '\r' -> json.append("\\r")
                ch == '\t' -> json.append("\\t")
                else -> {
                    require(ch >= ' ') { "invalid control in action JSON" }
                    json.append(ch)
                }
            }
            continue
        }

        when (ch) {
            '"' -> quoted = true
            '{', '[' -> {
                // The kernel accepts containers through depth 32, including the root.
                require(stack.size < 33) { "action JSON nesting exceeds limit" }
                stack.addLast(if (ch == '{') '}' else ']')
            }
            '}', ']' -> {
                require(stack.removeLastOrNull() == ch) { "mismatched action JSON brackets" }
                if (beforeComma >= 0 && lastToken >= 0 && json[lastToken] == ',' &&
                    json[beforeComma] in "\"}]0123456789el") {
                    json.deleteCharAt(lastToken)
                }
                if (stack.isEmpty()) return json.append(ch).toString() to index + 1
            }
        }
        if (ch !in JSON_WHITESPACE) {
            if (ch == ',') beforeComma = lastToken
            lastToken = json.length
        }
        json.append(ch)
    }
    throw IllegalArgumentException("incomplete action JSON object")
}
