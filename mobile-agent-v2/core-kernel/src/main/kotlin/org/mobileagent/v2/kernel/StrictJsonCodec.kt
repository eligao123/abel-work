package org.mobileagent.v2.kernel

/** Parses JSON without converting number literals to floating point. */
class StrictJsonCodec(
    private val maxDepth: Int = 32,
    private val rejectDuplicateKeys: Boolean = true,
    private val rejectUnescapedControls: Boolean = true,
) {
    init {
        require(maxDepth >= 0) { "maxDepth must be non-negative" }
    }

    data class JsonNumber(val raw: String) {
        init {
            require(JSON_NUMBER.matches(raw)) { "invalid JSON number" }
        }

        fun asLongOrNull(): Long? = raw.toLongOrNull()
        fun asIntOrNull(): Int? = raw.toIntOrNull()
        fun asDoubleOrNull(): Double? = raw.toDoubleOrNull()?.takeIf { it.isFinite() }

        override fun toString(): String = raw
    }

    fun parse(input: String): Any? = Parser(input).parse()

    fun parseObject(input: String): Map<String, Any?> {
        val root = parse(input)
        require(root is Map<*, *>) { "JSON root must be an object" }
        // Parser constructs every object's keys with parseString().
        @Suppress("UNCHECKED_CAST")
        return root as Map<String, Any?>
    }

    private inner class Parser(private val input: String) {
        private var index = 0

        fun parse(): Any? {
            val value = parseValue(0)
            skipWhitespace()
            require(index == input.length) { "trailing JSON content" }
            return value
        }

        private fun parseValue(depth: Int): Any? {
            require(depth <= maxDepth) { "JSON nesting exceeds limit" }
            skipWhitespace()
            require(index < input.length) { "unexpected end of JSON" }
            return when (input[index]) {
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> fail("invalid JSON value")
            }
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            expect('{')
            val fields = linkedMapOf<String, Any?>()
            if (consume('}')) return fields
            do {
                val key = parseString()
                require(!rejectDuplicateKeys || key !in fields) { "duplicate JSON object key" }
                expect(':')
                fields[key] = parseValue(depth + 1)
            } while (consume(','))
            expect('}')
            return fields
        }

        private fun parseArray(depth: Int): List<Any?> {
            expect('[')
            val values = mutableListOf<Any?>()
            if (consume(']')) return values
            do {
                values.add(parseValue(depth + 1))
            } while (consume(','))
            expect(']')
            return values
        }

        private fun parseString(): String {
            expect('"')
            val text = StringBuilder()
            while (index < input.length) {
                when (val ch = input[index++]) {
                    '"' -> return text.toString()
                    '\\' -> text.append(escapedCharacter())
                    else -> {
                        require(!rejectUnescapedControls || ch.code >= 0x20) { "control character in string" }
                        text.append(ch)
                    }
                }
            }
            fail("unterminated string")
        }

        private fun escapedCharacter(): Char {
            require(index < input.length) { "truncated escape" }
            return when (val ch = input[index++]) {
                '"', '\\', '/' -> ch
                'b' -> '\b'
                'f' -> '\u000C'
                'n' -> '\n'
                'r' -> '\r'
                't' -> '\t'
                'u' -> {
                    require(index + 4 <= input.length) { "truncated unicode escape" }
                    val digits = input.substring(index, index + 4)
                    require(digits.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' }) { "invalid unicode escape" }
                    index += 4
                    digits.toInt(16).toChar()
                }
                else -> fail("invalid string escape")
            }
        }

        private fun parseNumber(): JsonNumber {
            val start = index
            while (index < input.length && input[index] in "0123456789eE+-.") index++
            return JsonNumber(input.substring(start, index))
        }

        private fun parseLiteral(literal: String, value: Any?): Any? {
            require(input.startsWith(literal, index)) { "invalid JSON literal" }
            index += literal.length
            return value
        }

        private fun skipWhitespace() {
            while (index < input.length && input[index] in " \t\r\n") index++
        }

        private fun expect(ch: Char) {
            require(consume(ch)) { "expected $ch" }
        }

        private fun consume(ch: Char): Boolean {
            skipWhitespace()
            if (index >= input.length || input[index] != ch) return false
            index++
            return true
        }
    }

    companion object {
        private val JSON_NUMBER = Regex("-?(?:0|[1-9][0-9]*)(?:\\.[0-9]+)?(?:[eE][+-]?[0-9]+)?")

        fun quote(value: String): String = buildString(value.length + 2) { appendQuoted(value) }

        fun encode(value: Any?): String = buildString { appendJson(value) }

        private fun StringBuilder.appendQuoted(value: String) {
            append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\b' -> append("\\b")
                    '\u000C' -> append("\\f")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> if (ch.code < 0x20) {
                        append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                    } else {
                        append(ch)
                    }
                }
            }
            append('"')
        }

        private fun StringBuilder.appendJson(value: Any?) {
            when (value) {
                null -> append("null")
                is Boolean -> append(value)
                is String -> appendQuoted(value)
                is JsonNumber -> append(value.raw)
                is Number -> appendNumber(value.toString())
                is Map<*, *> -> {
                    append('{')
                    for ((index, entry) in value.entries.withIndex()) {
                        val (key, item) = entry
                        require(key is String) { "JSON object keys must be strings" }
                        if (index > 0) append(',')
                        appendQuoted(key)
                        append(':')
                        appendJson(item)
                    }
                    append('}')
                }
                is Iterable<*> -> {
                    append('[')
                    for ((index, item) in value.withIndex()) {
                        if (index > 0) append(',')
                        appendJson(item)
                    }
                    append(']')
                }
                is Array<*> -> appendJson(value.asList())
                else -> fail("unsupported JSON value type")
            }
        }

        private fun StringBuilder.appendNumber(raw: String) {
            require(JSON_NUMBER.matches(raw)) { "invalid JSON number" }
            append(raw)
        }

        private fun fail(message: String): Nothing = throw IllegalArgumentException(message)
    }
}
