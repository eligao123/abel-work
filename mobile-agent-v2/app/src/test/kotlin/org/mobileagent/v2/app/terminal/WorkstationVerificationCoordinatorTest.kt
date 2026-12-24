package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class WorkstationVerificationCoordinatorTest {

    @Test
    fun markWorkspaceModifiedClearsPassNoteAndInvalidatesGate() {
        val coordinator = WorkstationVerificationCoordinator()
        val pass = coordinator.recordCommandOutcome(
            command = "check",
            verificationCommand = "check",
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 0,
            workspaceChanged = true,
        )
        assertEquals(VerificationStatus.PASS, pass.verificationStatus)
        assertEquals("check → PASS", coordinator.lastVerificationNote)
        assertEquals(VerificationObservedState.PASS, coordinator.gate.observedState)

        coordinator.markWorkspaceModified()

        assertNull(coordinator.lastVerificationNote)
        assertEquals(VerificationStatus.NONE, coordinator.gate.lastVerificationStatus)
        assertEquals(VerificationObservedState.STALE_AFTER_EDIT, coordinator.gate.observedState)
        assertTrue(coordinator.gate.hasModifiedFiles)
    }

    @Test
    fun declaredVerificationCommandMatchRecordsForAllTiers() {
        val tiers = listOf(
            WorkstationRiskTier.L0_READ_ONLY,
            WorkstationRiskTier.L1_SANDBOX_AUTO,
            WorkstationRiskTier.L2_HUMAN_APPROVAL,
        )
        for (tier in tiers) {
            val coordinator = WorkstationVerificationCoordinator()

            val result = coordinator.recordCommandOutcome(
                command = "gradlew test",
                verificationCommand = "  gradlew test  ",
                tier = tier,
                exitCode = 0,
                workspaceChanged = false,
            )

            assertTrue(result.recordedVerificationResult)
            assertEquals(VerificationStatus.PASS, result.verificationStatus)
            assertEquals("gradlew test → PASS", coordinator.lastVerificationNote)
            assertEquals(VerificationStatus.PASS, coordinator.gate.lastVerificationStatus)
            assertFalse(result.workspaceModified)
        }
    }

    @Test
    fun declaredVerificationCommandNonZeroExitRecordsFail() {
        val coordinator = WorkstationVerificationCoordinator()

        val result = coordinator.recordCommandOutcome(
            command = "gradlew test",
            verificationCommand = "gradlew test",
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 2,
            workspaceChanged = true,
        )

        assertTrue(result.workspaceModified)
        assertTrue(result.recordedVerificationResult)
        assertEquals(VerificationStatus.FAIL, result.verificationStatus)
        assertEquals("gradlew test → FAIL", coordinator.lastVerificationNote)
        assertEquals(VerificationStatus.FAIL, coordinator.gate.lastVerificationStatus)
    }

    @Test
    fun unrelatedCommandWithZeroExitDoesNotOverwriteDeclaredNoteOrGate() {
        val tiers = listOf(
            WorkstationRiskTier.L0_READ_ONLY,
            WorkstationRiskTier.L1_SANDBOX_AUTO,
            WorkstationRiskTier.L2_HUMAN_APPROVAL,
        )
        for (tier in tiers) {
            val coordinator = WorkstationVerificationCoordinator()
            coordinator.recordCommandOutcome(
                command = "check",
                verificationCommand = "check",
                tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
                exitCode = 0,
                workspaceChanged = true,
            )

            val unrelated = coordinator.recordCommandOutcome(
                command = "echo unrelated",
                verificationCommand = "check",
                tier = tier,
                exitCode = 0,
                workspaceChanged = false,
            )

            assertFalse(unrelated.recordedVerificationResult)
            assertNull(unrelated.verificationStatus)
            assertEquals("check → PASS", coordinator.lastVerificationNote)
            assertEquals(VerificationStatus.PASS, coordinator.gate.lastVerificationStatus)
            assertEquals(VerificationObservedState.PASS, coordinator.gate.observedState)
        }
    }

    @Test
    fun workspaceChangingUnrelatedCommandMarksModifiedAndClearsOldPass() {
        val coordinator = WorkstationVerificationCoordinator()
        coordinator.recordCommandOutcome(
            command = "check",
            verificationCommand = "check",
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 0,
            workspaceChanged = true,
        )

        val unrelated = coordinator.recordCommandOutcome(
            command = "touch file.txt",
            verificationCommand = "check",
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 0,
            workspaceChanged = true,
        )

        assertTrue(unrelated.workspaceModified)
        assertFalse(unrelated.recordedVerificationResult)
        assertNull(unrelated.verificationStatus)
        assertNull(coordinator.lastVerificationNote)
        assertEquals(VerificationObservedState.STALE_AFTER_EDIT, coordinator.gate.observedState)
    }

    @Test
    fun undeclaredVerificationCommandKeepsLegacyL1PassBehavior() {
        val coordinator = WorkstationVerificationCoordinator()

        val result = coordinator.recordCommandOutcome(
            command = "gradlew assemble",
            verificationCommand = null,
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 0,
            workspaceChanged = false,
        )

        assertFalse(result.recordedVerificationResult)
        assertNull(result.verificationStatus)
        assertEquals("gradlew assemble → PASS", coordinator.lastVerificationNote)
        assertEquals(VerificationStatus.NONE, coordinator.gate.lastVerificationStatus)
    }

    @Test
    fun undeclaredVerificationCommandTruncatesLegacyNoteAt64Chars() {
        val coordinator = WorkstationVerificationCoordinator()
        val longCommand = "x".repeat(80)

        coordinator.recordCommandOutcome(
            command = longCommand,
            verificationCommand = "   ",
            tier = WorkstationRiskTier.L2_HUMAN_APPROVAL,
            exitCode = 0,
            workspaceChanged = false,
        )

        assertEquals("${"x".repeat(64)} → PASS", coordinator.lastVerificationNote)
    }

    @Test
    fun undeclaredVerificationCommandDoesNotWriteForL0OrFailure() {
        val l0 = WorkstationVerificationCoordinator()
        val l0Result = l0.recordCommandOutcome(
            command = "gradlew test",
            verificationCommand = null,
            tier = WorkstationRiskTier.L0_READ_ONLY,
            exitCode = 0,
            workspaceChanged = false,
        )
        assertFalse(l0Result.recordedVerificationResult)
        assertNull(l0.lastVerificationNote)

        val failed = WorkstationVerificationCoordinator()
        val failedResult = failed.recordCommandOutcome(
            command = "gradlew test",
            verificationCommand = null,
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 1,
            workspaceChanged = false,
        )
        assertFalse(failedResult.recordedVerificationResult)
        assertNull(failed.lastVerificationNote)
    }

    @Test
    fun mergeVerificationGateNoteConcatenatesAndTruncatesAt400Chars() {
        val coordinator = WorkstationVerificationCoordinator()
        val outcome = VerificationGateOutcome(
            decision = VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED,
            observedState = VerificationObservedState.NONE,
            reportNote = "GATE_NOTE",
        )

        assertEquals("GATE_NOTE", coordinator.mergeVerificationGateNote(outcome, null))
        assertEquals("GATE_NOTE", coordinator.mergeVerificationGateNote(outcome, "   "))
        assertEquals("GATE_NOTE · 模型说明: model note", coordinator.mergeVerificationGateNote(outcome, "model note"))

        val longModelNote = "m".repeat(500)
        val merged = coordinator.mergeVerificationGateNote(outcome, longModelNote)
        assertEquals(400, merged.length)
        assertTrue(merged.startsWith("GATE_NOTE · 模型说明: mmm"))
    }

    @Test
    fun mergeVerificationGateNoteFallsBackWhenReportNoteMissing() {
        val coordinator = WorkstationVerificationCoordinator()
        val outcome = VerificationGateOutcome(
            decision = VerificationGateDecision.REJECT_AND_CONTINUE,
            observedState = VerificationObservedState.NONE,
            reportNote = null,
        )

        assertEquals("UNVERIFIED: 验证命令未通过", coordinator.mergeVerificationGateNote(outcome, null))
        assertEquals(
            "UNVERIFIED: 验证命令未通过 · 模型说明: tried",
            coordinator.mergeVerificationGateNote(outcome, "tried"),
        )
    }

    @Test
    fun evaluateFinalActionDelegatesAllowRejectAndDowngrade() {
        val clean = WorkstationVerificationCoordinator()
        val allowWithoutEdits = clean.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(summary = "done"),
            "check",
        )
        assertEquals(VerificationGateDecision.ALLOW, allowWithoutEdits.decision)
        assertFalse(allowWithoutEdits.downgraded)

        clean.markWorkspaceModified()
        val allowAfterPass = clean.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(summary = "done"),
            "check",
        )
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, allowAfterPass.decision)
        assertNotNull(allowAfterPass.correctionMessage)

        clean.recordCommandOutcome(
            command = "check",
            verificationCommand = "check",
            tier = WorkstationRiskTier.L1_SANDBOX_AUTO,
            exitCode = 0,
            workspaceChanged = false,
        )
        val allowWithPass = clean.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(summary = "done"),
            "check",
        )
        assertEquals(VerificationGateDecision.ALLOW, allowWithPass.decision)
        assertEquals(VerificationObservedState.PASS, allowWithPass.observedState)

        val capped = WorkstationVerificationCoordinator(WorkstationVerificationGate(maxRejections = 1))
        capped.markWorkspaceModified()
        val first = capped.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(summary = "done"),
            "check",
        )
        assertEquals(VerificationGateDecision.REJECT_AND_CONTINUE, first.decision)
        assertEquals(1, first.rejectionCount)
        val downgraded = capped.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(summary = "done"),
            "check",
        )
        assertEquals(VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED, downgraded.decision)
        assertTrue(downgraded.downgraded)
        assertTrue(downgraded.bypassedAfterCap)
        assertTrue(downgraded.reportNote?.contains("verificationGateBypassedAfterCap=true") == true)
    }

    @Test
    fun evaluateFinalActionUsesBlockedOrUnverifiedStatusForExplicitExit() {
        val blocked = WorkstationVerificationCoordinator()
        blocked.markWorkspaceModified()
        val blockedOutcome = blocked.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(
                summary = "blocked",
                status = FinalAnswerStatus.BLOCKED,
            ),
            "check",
        )
        assertEquals(VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED, blockedOutcome.decision)
        assertTrue(blockedOutcome.downgraded)
        assertTrue(blockedOutcome.summaryBanner?.contains("BLOCKED") == true)

        val unverified = WorkstationVerificationCoordinator()
        unverified.markWorkspaceModified()
        val unverifiedOutcome = unverified.evaluateFinalAction(
            WorkstationLlmAction.FinalAnswer(
                summary = "unverified",
                status = FinalAnswerStatus.UNVERIFIED,
            ),
            "check",
        )
        assertEquals(VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED, unverifiedOutcome.decision)
        assertTrue(unverifiedOutcome.summaryBanner?.contains("UNVERIFIED") == true)
    }
}
