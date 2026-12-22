package org.mobileagent.v2.app.quant

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class RhaiCandidateGuardTest {
    @Test
    fun `precheck accepts clean rhai strategy and blocks forbidden patterns`() {
        val valid = """
            if bar_count() < 60 {
                false
            } else {
                last_close() > ma(20) && ma(20) > ma(60)
            }
        """.trimIndent()
        assertTrue(RhaiCandidateGuard.precheck(valid).accepted)

        val forbiddenSamples = listOf(
            "eval(\"1 + 1\")" to "FORBIDDEN_EVAL",
            "import \"os\" as os; true" to "FORBIDDEN_IMPORT",
            "export const X = 1; true" to "FORBIDDEN_EXPORT",
            "open_file(\"/etc/passwd\")" to "FORBIDDEN_OPEN_FILE",
            "std::fs::read(\"a\")" to "FORBIDDEN_STD_NAMESPACE",
            "let u = \"http://evil.example\"; true" to "FORBIDDEN_HTTP_SCHEME",
            "let u = \"https://evil.example\"; true" to "FORBIDDEN_HTTP_SCHEME",
            "print(\"leak\"); true" to "FORBIDDEN_PRINT",
            "debug(last_close()); true" to "FORBIDDEN_PRINT",
        )
        for ((script, expectedCode) in forbiddenSamples) {
            val res = RhaiCandidateGuard.precheck(script)
            assertFalse(res.accepted, "expected rejection for $script")
            assertEquals(expectedCode, res.reasonCode, "script=$script")
        }
    }

    @Test
    fun `precheck rejects empty scripts, null bytes, and payloads exceeding 32KB`() {
        assertEquals("EMPTY_SCRIPT", RhaiCandidateGuard.precheck("   \n\t ").reasonCode)
        assertEquals("NULL_BYTE_DETECTED", RhaiCandidateGuard.precheck("true\u0000").reasonCode)

        val exactLimit = "a".repeat(RhaiCandidateGuard.DEFAULT_MAX_BYTES)
        assertTrue(RhaiCandidateGuard.precheck(exactLimit).accepted)

        val overLimit = "a".repeat(RhaiCandidateGuard.DEFAULT_MAX_BYTES + 1)
        val overRes = RhaiCandidateGuard.precheck(overLimit)
        assertFalse(overRes.accepted)
        assertEquals("SCRIPT_TOO_LARGE", overRes.reasonCode)
    }

    @Test
    fun `validateSandboxMetrics rejects NaN, Infinite, and out-of-range metrics`() {
        val goodSandbox = sampleSandboxResult(GoldenParityExpected.EXPECTED_SANDBOX_SHA256)
        val goodBacktest = sampleBacktestResult(GoldenParityExpected.EXPECTED_BACKTEST_SHA256)
        assertTrue(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox, goodBacktest).accepted)

        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(signal = Double.NaN)).accepted)
        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(signal = Double.POSITIVE_INFINITY)).accepted)
        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(signal = Double.NEGATIVE_INFINITY)).accepted)
        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(opsUsed = 0L)).accepted)
        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(opsUsed = 500_001L)).accepted)
        assertFalse(RhaiCandidateGuard.validateSandboxMetrics(goodSandbox.copy(paritySha256 = "not-a-sha256")).accepted)

        assertFalse(
            RhaiCandidateGuard.validateSandboxMetrics(
                goodSandbox,
                goodBacktest.copy(sharpeRatio = Double.NaN),
            ).accepted,
        )
        assertFalse(
            RhaiCandidateGuard.validateSandboxMetrics(
                goodSandbox,
                goodBacktest.copy(totalReturnPct = Double.POSITIVE_INFINITY),
            ).accepted,
        )
        assertFalse(
            RhaiCandidateGuard.validateSandboxMetrics(
                goodSandbox,
                goodBacktest.copy(maxDrawdownPct = 105.0),
            ).accepted,
        )
    }

    @Test
    fun `line diff formatter produces deterministic unified diff with added and removed counts`() {
        val before = """
            if bar_count() < 60 {
                false
            } else {
                last_close() > ma(60)
            }
        """.trimIndent()
        val after = """
            if bar_count() < 60 {
                false
            } else {
                let fast = ma(20);
                last_close() > fast && fast > ma(60)
            }
        """.trimIndent()

        val diff = LineDiffFormatter.diff(before, after, "v1_baseline.rhai", "candidate.rhai")
        assertTrue(diff.hasChanges)
        assertEquals(2, diff.addedLines)
        assertEquals(1, diff.removedLines)
        assertEquals(4, diff.unchangedLines)
        assertTrue(diff.unifiedText.contains("--- v1_baseline.rhai"))
        assertTrue(diff.unifiedText.contains("+++ candidate.rhai"))
        assertTrue(diff.unifiedText.contains("-    last_close() > ma(60)"))
        assertTrue(diff.unifiedText.contains("+    let fast = ma(20);"))
        assertTrue(diff.unifiedText.contains("+    last_close() > fast && fast > ma(60)"))

        val same = LineDiffFormatter.diff(before, before)
        assertFalse(same.hasChanges)
        assertEquals(0, same.addedLines)
        assertEquals(0, same.removedLines)
    }
}
