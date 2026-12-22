package org.mobileagent.v2.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber

class StrictJsonCodecTest {
    private val codec = StrictJsonCodec()

    @Test
    fun parsesNestedObjectsArraysAndUnicodeEscapes() {
        val parsed = codec.parseObject("""{"rows":[{"name":"\u4f60\u597d\uD83D\uDE80", "ok":true}, null, -1.25e+2]}""")
        assertEquals(
            mapOf("rows" to listOf(mapOf("name" to "你好🚀", "ok" to true), null, JsonNumber("-1.25e+2"))),
            parsed,
        )
        assertEquals(-125.0, JsonNumber("-1.25e+2").asDoubleOrNull())
        assertThrows(IllegalArgumentException::class.java) { codec.parse(""""\u+001"""") }
    }

    @Test
    fun rejectsDuplicateKeysEvenWhenFirstValueIsNullOrKeysUseEscapes() {
        val json = """{"data":{"a":null,"\u0061":true}}"""
        assertThrows(IllegalArgumentException::class.java) { codec.parse(json) }
        assertEquals(mapOf("data" to mapOf("a" to true)), StrictJsonCodec(rejectDuplicateKeys = false).parse(json))
    }

    @Test
    fun rejectsUnescapedControlsAndAllowsEscapedControls() {
        val rawControl = "\"line\nnext\u0000\""
        assertThrows(IllegalArgumentException::class.java) { codec.parse(rawControl) }
        assertEquals("line\nnext\u0000", codec.parse(""""line\nnext\u0000""""))
        assertEquals("line\nnext\u0000", StrictJsonCodec(rejectUnescapedControls = false).parse(rawControl))
    }

    @Test
    fun enforcesDefaultAndConfiguredDepth() {
        fun nested(depth: Int) = "[".repeat(depth) + "null" + "]".repeat(depth)
        codec.parse(nested(32))
        assertThrows(IllegalArgumentException::class.java) { codec.parse(nested(33)) }
        val deeper = StrictJsonCodec(maxDepth = 48)
        deeper.parse(nested(48))
        assertThrows(IllegalArgumentException::class.java) { deeper.parse(nested(49)) }
    }

    @Test
    fun preservesIntegersBeyondDoublePrecisionAndRejectsOverflow() {
        val parsed = codec.parseObject(
            """{"exact":9007199254740993,"intOverflow":2147483648,"overflow":9223372036854775808,"min":-9223372036854775808,"decimal":7.0,"exponent":7e0}""",
        )
        fun number(key: String) = parsed[key] as JsonNumber

        assertEquals(9_007_199_254_740_993L, number("exact").asLongOrNull())
        assertNull(number("intOverflow").asIntOrNull())
        assertEquals("9223372036854775808", number("overflow").raw)
        assertNull(number("overflow").asLongOrNull())
        assertEquals(Long.MIN_VALUE, number("min").asLongOrNull())
        assertNull(number("decimal").asLongOrNull())
        assertNull(number("exponent").asIntOrNull())
        assertNull(JsonNumber("1e999").asDoubleOrNull())
    }

    @Test
    fun rejectsMalformedNumbersAndTrailingContent() {
        for (json in listOf("01", "1.", "1e+", "{} additional")) {
            assertThrows(IllegalArgumentException::class.java) { codec.parse(json) }
        }
        assertThrows(IllegalArgumentException::class.java) { StrictJsonCodec.encode(Double.NaN) }
    }

    @Test
    fun encodingRoundTripPreservesNumberLiteralsAndStringEscapes() {
        val text = "\"\\\b\u000C\n\r\t\u0001\u001F 汉字"
        val value = linkedMapOf("text" to text, "values" to listOf(JsonNumber("9223372036854775809"), JsonNumber("1.00e-2"), false, null))
        val encoded = StrictJsonCodec.encode(value)
        assertEquals(value, codec.parse(encoded))
        assertEquals(encoded, StrictJsonCodec.encode(codec.parse(encoded)))
        assertEquals(text, codec.parse(StrictJsonCodec.quote(text)))
    }
}
