package org.mobileagent.v2.kernel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SensitiveTextRedactorTest {
    @Test
    fun redactsKeyAssignmentsIncludingQuotedValuesAndAuthorizationHeaders() {
        val labels = listOf("api_key", "authorization", "x-goog-api-key", "password", "passcode", "token", "secret", "cvv", "ssn")
        for (label in labels) {
            assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("$label: opaque-value"))
        }
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("Authorization: Bearer opaque-value"))
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("Bearer opaque-value"))
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("Authorization: Basic fixture-base64"))
        assertEquals("{[REDACTED]}", SensitiveTextRedactor.redactSecrets("""{"api_key":"quoted \"secret\" value"}"""))
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("password=private[opaque]"))
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("access_token=fixture-token"))
        assertEquals("[REDACTED]", SensitiveTextRedactor.redactSecrets("password=\"unterminated fixture value\\"))
        assertEquals("Unexpected[REDACTED]", SensitiveTextRedactor.redactSecrets("UnexpectedBearer fixture-token"))
    }

    @Test
    fun redactsBareProviderKeysAndQueryValues() {
        val keys = listOf(
            "sk-fixture_abcdef",
            "AIza" + "fixture_abcdef12",
            "ghp_fixtureabcdef12",
            "gho_fixtureabcdef12",
            "ghu_fixtureabcdef12",
            "ghs_fixtureabcdef12",
            "ghr_fixtureabcdef12",
            "github_pat_fixtureabcdef12",
            "glpat-fixtureabcdef12",
        )
        for (key in keys) {
            assertEquals("detail [REDACTED]", SensitiveTextRedactor.redact("detail $key"))
        }
        val policy = SensitiveTextRedactor.Policy(
            credentialLabel = SensitiveTextRedactor.CredentialLabel.PRESERVE,
        )
        assertEquals(
            "wss://example.invalid/v1?key=[REDACTED]&model=demo",
            SensitiveTextRedactor.redact("wss://example.invalid/v1?key=private-value&model=demo", policy),
        )
        assertEquals("Bearer [REDACTED]", SensitiveTextRedactor.redact("Bearer opaque-value", policy))
    }

    @Test
    fun redactsPiiWithLegacyPlaceholdersAndPreservesDatesAndVersions() {
        val text = "OTP=234567｜验证码 123456｜旧身份证 130503670401001｜身份证 11010519491231002X｜" +
            "银行卡 4111 1111 1111 1111｜手机 13800138000｜日期 2026-11-28｜版本 1.2.3｜构建 12.34.56"
        assertEquals(
            "[REDACTED_OTP]｜[REDACTED_OTP]｜旧身份证 [REDACTED_ID]｜身份证 [REDACTED_ID]｜银行卡 [REDACTED_CARD]｜" +
                "手机 [REDACTED_PHONE]｜日期 2026-11-28｜版本 1.2.3｜构建 12.34.56",
            SensitiveTextRedactor.redactPii(text),
        )
    }

    @Test
    fun stripsSurfaceContentsAndXmlTagsWhenRequested() {
        val text = """before <SURFACE_DATA_nonce>private
            |screen</SURFACE_DATA_other_nonce> more private data</SURFACE_DATA_nonce> <hierarchy><node text="hidden > label">visible</node></hierarchy> after""".trimMargin()
        val policy = SensitiveTextRedactor.Policy(surfaceReplacement = "[SCREEN]")
        val redacted = SensitiveTextRedactor.redact(text, policy)
        assertTrue("before" in redacted && "[SCREEN]" in redacted && "visible" in redacted && "after" in redacted)
        assertFalse(listOf("private", "screen", "SURFACE_DATA", "hidden", "<").any { it in redacted })
        assertEquals(text, SensitiveTextRedactor.redact(text))
    }

    @Test
    fun removesAnUnclosedSurfaceBeforeCallerTruncation() {
        val text = "status <SURFACE_DATA_nonce>surface content " + "private".repeat(60)
        val redacted = SensitiveTextRedactor.redact(
            text,
            SensitiveTextRedactor.Policy(surfaceReplacement = "[SCREEN]"),
        ).trim().take(10)
        assertEquals("status  [S", redacted)
    }
}
