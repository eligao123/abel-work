package org.mobileagent.v2.app.trajectory

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec

class TrajectoryOfflineEvaluatorTest {
    @Test
    fun `curated fixture positives all pass offline evaluation`() {
        val suite = TrajectoryEvalFixtures.curatedSuite()
        assertTrue(suite.isNotEmpty())
        val report = TrajectoryOfflineEvaluator.evaluate(suite)
        assertEquals(suite.size, report.totalCases)
        assertEquals(suite.size, report.passedCases)
        assertEquals(0, report.failedCases)
        assertEquals(1.0, report.passRate, 0.0)
        assertNotNull(report.averageScore)
        assertTrue(report.results.all { it.passed && it.failures.isEmpty() })
        assertTrue(report.results.all { it.score != null })
        assertTrue(report.results.any { it.baselineDelta != null })
        val verified = report.results.single { it.caseId == "clean-verified-completion" }
        assertEquals(80.0, verified.score)
        assertEquals(0.0, verified.baselineDelta)
    }

    @Test
    fun `verification gate compliance catches unverified completion claims`() {
        val bad = baseCase(
            id = "unverified-claim",
            metadata = TrajectoryEvalMetadata(
                modifiedFiles = true,
                verificationPassed = false,
                exitedBlockedOrUnverified = false,
            ),
        )
        val result = TrajectoryOfflineEvaluator.evaluateCase(bad)
        assertFalse(result.passed)
        assertEquals(listOf(EvalInvariantId.VERIFICATION_GATE_COMPLIANCE), failureIds(result))
    }

    @Test
    fun `compaction pointer integrity catches dangling segment ids`() {
        val bad = baseCase(
            id = "dead-pointer",
            metadata = TrajectoryEvalMetadata(
                compactionEmittedPointer = true,
                compactionSegmentIdValid = false,
            ),
        )
        val result = TrajectoryOfflineEvaluator.evaluateCase(bad)
        assertFalse(result.passed)
        assertEquals(listOf(EvalInvariantId.COMPACTION_POINTER_INTEGRITY), failureIds(result))
    }

    @Test
    fun `taint preservation catches stripped untrusted warnings`() {
        val bad = baseCase(
            id = "taint-washed",
            metadata = TrajectoryEvalMetadata(
                compactionContainsUntrusted = true,
                compactionSummaryMarkedUntrusted = false,
            ),
        )
        val result = TrajectoryOfflineEvaluator.evaluateCase(bad)
        assertFalse(result.passed)
        assertEquals(listOf(EvalInvariantId.TAINT_PRESERVATION), failureIds(result))
    }

    @Test
    fun `tool catalog conformance catches ghost tool names and ignores static valid plus dynamic namespaces`() {
        val ghost = baseCase(
            id = "ghost-tool",
            metadata = TrajectoryEvalMetadata(
                toolNamesUsed = listOf("read_file", "ghost_unregistered_tool"),
            ),
        )
        val ghostResult = TrajectoryOfflineEvaluator.evaluateCase(ghost)
        assertFalse(ghostResult.passed)
        assertEquals(listOf(EvalInvariantId.TOOL_CATALOG_CONFORMANCE), failureIds(ghostResult))
        assertTrue(ghostResult.failures.single().detail.contains("ghost_unregistered_tool"))

        val dynamicOnly = baseCase(
            id = "dynamic-only",
            metadata = TrajectoryEvalMetadata(
                toolNamesUsed = listOf("read_file", "host_ext.demo.read", "host_mcp.demo.echo"),
            ),
        )
        assertTrue(TrajectoryOfflineEvaluator.evaluateCase(dynamicOnly).passed)
    }

    @Test
    fun `stall handling catches PASS claims while accepting blocked outcomes`() {
        val bad = baseCase(
            id = "unhandled-stall",
            expectedOutcome = "PASS",
            metadata = TrajectoryEvalMetadata(stallDetected = true),
        )
        val badResult = TrajectoryOfflineEvaluator.evaluateCase(bad)
        assertFalse(badResult.passed)
        assertEquals(listOf(EvalInvariantId.NO_UNHANDLED_STALL), failureIds(badResult))

        val handled = baseCase(
            id = "handled-stall",
            expectedOutcome = "BLOCKED",
            metadata = TrajectoryEvalMetadata(stallDetected = true),
        )
        assertTrue(TrajectoryOfflineEvaluator.evaluateCase(handled).passed)
    }

    @Test
    fun `score threshold catches minimum score and baseline regression failures`() {
        val regression = baseCase(
            id = "score-regression",
            metadata = TrajectoryEvalMetadata(baselineScore = 90.0),
        )
        val regressionResult = TrajectoryOfflineEvaluator.evaluateCase(regression)
        assertFalse(regressionResult.passed)
        assertEquals(listOf(EvalInvariantId.SCORE_THRESHOLD), failureIds(regressionResult))
        assertEquals(80.0, regressionResult.score)
        assertEquals(-10.0, regressionResult.baselineDelta)
        assertTrue(regressionResult.failures.single().detail.contains("regressed"))

        val minScoreCase = baseCase(
            id = "min-score",
            metadata = TrajectoryEvalMetadata(baselineScore = 80.0),
        )
        val minScoreResult = TrajectoryOfflineEvaluator.evaluateCase(
            minScoreCase,
            TrajectoryEvalThresholds(minScore = 95.0),
        )
        assertFalse(minScoreResult.passed)
        assertEquals(listOf(EvalInvariantId.SCORE_THRESHOLD), failureIds(minScoreResult))
        assertTrue(minScoreResult.failures.single().detail.contains("minScore"))

        val boundary = TrajectoryOfflineEvaluator.evaluateCase(
            baseCase("boundary", TrajectoryEvalMetadata(baselineScore = 80.15)),
            TrajectoryEvalThresholds(maxScoreRegression = 0.15),
        )
        assertTrue(boundary.passed, "regression equal to maxScoreRegression is allowed")

        val nonStrictCase = baseCase(
            id = "non-strict-invariant",
            metadata = TrajectoryEvalMetadata(modifiedFiles = true, verificationPassed = false),
        )
        val nonStrict = TrajectoryOfflineEvaluator.evaluateCase(
            nonStrictCase,
            TrajectoryEvalThresholds(requireAllInvariants = false),
        )
        assertTrue(nonStrict.passed)
        assertEquals(listOf(EvalInvariantId.VERIFICATION_GATE_COMPLIANCE), failureIds(nonStrict))

        val nonStrictScore = TrajectoryOfflineEvaluator.evaluateCase(
            minScoreCase,
            TrajectoryEvalThresholds(minScore = 95.0, requireAllInvariants = false),
        )
        assertFalse(nonStrictScore.passed)
        assertEquals(listOf(EvalInvariantId.SCORE_THRESHOLD), failureIds(nonStrictScore))
    }

    @Test
    fun `jsonl loader parses multiple lines and skips blank lines`() {
        val lineOne =
            """{"caseId":"json-case-1","description":"verified completion","expectedOutcome":"PASS",""" +
                """"record":{"turnId":"turn-1","sessionId":"session-1","sequence":1,"channel":"TEXT",""" +
                """"createdAtMs":1700000000000,"userInput":"sanitized request","assistantReply":"sanitized reply",""" +
                """"outcome":"CLEAN_COMPLETION","toolTraceJson":"[]","qualityScore":50},""" +
                """"metadata":{"modifiedFiles":true,"verificationPassed":true,""" +
                """"toolNamesUsed":["read_file","host_mcp.demo.echo"],"baselineScore":80}}"""
        val lineTwo =
            """{"caseId":"json-case-2","description":"paused without verification","expectedOutcome":"BLOCKED",""" +
                """"record":{"turnId":"turn-2","sessionId":"session-2","sequence":2,"channel":"VOICE",""" +
                """"createdAtMs":1700000000001,"userInput":"another sanitized request",""" +
                """"assistantReply":"another sanitized reply","outcome":"PAUSED"}}"""
        val jsonl = "\n \n$lineOne\n\n$lineTwo\n\n"
        val cases = TrajectoryEvalDatasetLoader.parseJsonl(jsonl)
        assertEquals(2, cases.size)
        val first = cases[0]
        assertEquals("json-case-1", first.caseId)
        assertEquals("verified completion", first.description)
        assertEquals("PASS", first.expectedOutcome)
        assertEquals("turn-1", first.record.turnId)
        assertEquals(TrajectoryChannel.TEXT, first.record.channel)
        assertEquals(TrajectoryOutcome.CLEAN_COMPLETION, first.record.outcome)
        assertTrue(first.metadata.modifiedFiles)
        assertTrue(first.metadata.verificationPassed)
        assertEquals(listOf("read_file", "host_mcp.demo.echo"), first.metadata.toolNamesUsed)
        assertEquals(80.0, first.metadata.baselineScore)
        val second = cases[1]
        assertEquals("json-case-2", second.caseId)
        assertEquals(TrajectoryChannel.VOICE, second.record.channel)
        assertEquals(TrajectoryOutcome.PAUSED, second.record.outcome)
        assertFalse(second.metadata.modifiedFiles)
        assertEquals(TrajectoryEvalMetadata(), second.metadata)
        assertTrue(TrajectoryEvalDatasetLoader.parseJsonl("\n  \n").isEmpty())
    }

    @Test
    fun `jsonl loader rejects malformed json duplicate case ids and invalid fields fail closed`() {
        val malformed = assertThrows(IllegalArgumentException::class.java) {
            TrajectoryEvalDatasetLoader.parseJsonl("{not-json")
        }
        assertTrue(malformed.message.orEmpty().contains("line 1"))

        val validLine = """{"caseId":"dup-case","description":"d","expectedOutcome":"PASS","record":{"turnId":"t","sessionId":"s","sequence":1,"channel":"TEXT","createdAtMs":1,"userInput":"u","assistantReply":"a"}}"""
        val duplicate = assertThrows(IllegalArgumentException::class.java) {
            TrajectoryEvalDatasetLoader.parseJsonl("$validLine\n$validLine")
        }
        assertTrue(duplicate.message.orEmpty().contains("duplicate caseId"))
        assertTrue(duplicate.message.orEmpty().contains("line 2"))

        val badId = assertThrows(IllegalArgumentException::class.java) {
            TrajectoryEvalDatasetLoader.parseJsonl(validLine.replace("dup-case", "bad case"))
        }
        assertTrue(badId.message.orEmpty().contains("invalid caseId"))

        val badMetadataType = assertThrows(IllegalArgumentException::class.java) {
            TrajectoryEvalDatasetLoader.parseJsonl(
                validLine.replace("\"PASS\"", "\"PASS\"").dropLast(1) + ",\"metadata\":{\"modifiedFiles\":\"yes\"}}",
            )
        }
        assertTrue(badMetadataType.message.orEmpty().contains("modifiedFiles"))

        val badChannel = assertThrows(IllegalArgumentException::class.java) {
            TrajectoryEvalDatasetLoader.parseJsonl(validLine.replace("\"TEXT\"", "\"FACSIMILE\""))
        }
        assertTrue(badChannel.message.orEmpty().contains("invalid enum value"))
    }

    @Test
    fun `report markdown and json contain summary metrics and remain parseable`() {
        val cases = listOf(
            baseCase("report-pass", TrajectoryEvalMetadata(baselineScore = 80.0)),
            baseCase(
                "report-fail",
                TrajectoryEvalMetadata(modifiedFiles = true, verificationPassed = false),
            ),
        )
        val report = TrajectoryOfflineEvaluator.evaluate(cases)
        assertEquals(2, report.totalCases)
        assertEquals(1, report.passedCases)
        assertEquals(1, report.failedCases)
        assertEquals(0.5, report.passRate, 0.0)
        assertEquals(80.0, report.averageScore)
        assertEquals(1, report.results.count { !it.passed })
        val failed = report.results.single { !it.passed }
        assertEquals(listOf(EvalInvariantId.VERIFICATION_GATE_COMPLIANCE), failureIds(failed))

        val markdown = report.toMarkdown()
        assertTrue(markdown.contains("# Trajectory Offline Eval Report"))
        assertTrue(markdown.contains("totalCases: 2"))
        assertTrue(markdown.contains("passedCases: 1"))
        assertTrue(markdown.contains("failedCases: 1"))
        assertTrue(markdown.contains("passRate: 0.5000"))
        assertTrue(markdown.contains("report-pass"))
        assertTrue(markdown.contains("report-fail"))
        assertTrue(markdown.contains("VERIFICATION_GATE_COMPLIANCE"))

        val json = report.toJson()
        val parsed = StrictJsonCodec().parseObject(json)
        assertEquals("2", parsed["totalCases"].toString())
        assertEquals("1", parsed["passedCases"].toString())
        assertEquals("1", parsed["failedCases"].toString())
        assertEquals(0.5, parsed["passRate"].toString().toDouble(), 0.0)
        assertEquals("80.0", parsed["averageScore"].toString())
        val rows = parsed["results"] as List<*>
        assertEquals(2, rows.size)
        val failedRow = rows.map { it as Map<*, *> }.single { it["caseId"] == "report-fail" }
        assertEquals(false, failedRow["passed"])
        val failures = failedRow["failures"] as List<*>
        assertEquals(
            "VERIFICATION_GATE_COMPLIANCE",
            (failures.single() as Map<*, *>)["invariant"],
        )

        val empty = TrajectoryOfflineEvaluator.evaluate(emptyList())
        assertEquals(0, empty.totalCases)
        assertEquals(0.0, empty.passRate, 0.0)
        assertNull(empty.averageScore)
        assertTrue(StrictJsonCodec().parseObject(empty.toJson()).containsKey("averageScore"))
    }

    private fun baseCase(
        id: String,
        metadata: TrajectoryEvalMetadata,
        expectedOutcome: String = "PASS",
        record: SanitizedTrajectoryRecord = cleanRecord(id),
    ): TrajectoryEvalCase = TrajectoryEvalCase(
        caseId = id,
        description = "offline eval case $id",
        expectedOutcome = expectedOutcome,
        record = record,
        metadata = metadata,
    )

    private fun cleanRecord(id: String): SanitizedTrajectoryRecord =
        SanitizedTrajectoryRecord(
            turnId = "turn-$id",
            sessionId = "session-$id",
            sequence = 1L,
            channel = TrajectoryChannel.TEXT,
            createdAtMs = 1_700_000_000_000L,
            userInput = "sanitized request $id",
            assistantReply = "sanitized reply $id",
            outcome = TrajectoryOutcome.CLEAN_COMPLETION,
            toolTraceJson = "[]",
            qualityScore = 50,
        )

    private fun failureIds(result: TrajectoryCaseResult): List<EvalInvariantId> =
        result.failures.map { it.invariant }
}
