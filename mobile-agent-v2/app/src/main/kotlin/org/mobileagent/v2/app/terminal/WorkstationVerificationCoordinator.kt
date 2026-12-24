package org.mobileagent.v2.app.terminal

/** Result of recording one shell command against the active run's verification state. */
data class VerificationCommandOutcome(
    val workspaceModified: Boolean,
    val verificationStatus: VerificationStatus?,
    val recordedVerificationResult: Boolean,
)

/**
 * Coordinates the per-run [WorkstationVerificationGate] with the human-readable verification note.
 * Pure Kotlin, no Android Framework dependencies.
 */
class WorkstationVerificationCoordinator(
    val gate: WorkstationVerificationGate = WorkstationVerificationGate(),
) {
    var lastVerificationNote: String? = null

    fun markWorkspaceModified() {
        gate.recordFileModification()
        lastVerificationNote = null
    }

    fun recordCommandOutcome(
        command: String,
        verificationCommand: String?,
        tier: WorkstationRiskTier,
        exitCode: Int,
        workspaceChanged: Boolean,
    ): VerificationCommandOutcome {
        if (workspaceChanged) {
            markWorkspaceModified()
        }
        val normalizedVerificationCommand = verificationCommand?.trim().orEmpty()
        var verificationStatus: VerificationStatus? = null
        var recordedVerificationResult = false
        if (normalizedVerificationCommand.isNotEmpty()) {
            // A declared verification command is the sole writer of the verification note, regardless of
            // whether the policy gate classified it as L0 read-only, L1 sandbox, or L2 approved.
            if (command == normalizedVerificationCommand) {
                lastVerificationNote = if (exitCode == 0) {
                    "${command.take(64)} → PASS"
                } else {
                    "${command.take(64)} → FAIL"
                }
                verificationStatus = gate.recordVerificationResult(command, verificationCommand, exitCode)
                recordedVerificationResult = true
            }
        } else if (tier != WorkstationRiskTier.L0_READ_ONLY && exitCode == 0) {
            // Backward compatibility when the plan declares no verification command.
            lastVerificationNote = "${command.take(64)} → PASS"
        }
        return VerificationCommandOutcome(
            workspaceModified = workspaceChanged,
            verificationStatus = verificationStatus,
            recordedVerificationResult = recordedVerificationResult,
        )
    }

    fun evaluateFinalAction(
        action: WorkstationLlmAction.FinalAnswer,
        verificationCommand: String?,
    ): VerificationGateOutcome = gate.decideOnFinal(verificationCommand, action.status)

    /** Maps a verification gate decision to the deterministic verification note persisted with the run results. */
    fun mergeVerificationGateNote(
        outcome: VerificationGateOutcome,
        modelNote: String?,
    ): String {
        val gateNote = outcome.reportNote ?: "UNVERIFIED: 验证命令未通过"
        val cleanModelNote = modelNote?.takeIf { it.isNotBlank() }
        return (if (cleanModelNote == null) gateNote else "$gateNote · 模型说明: $cleanModelNote").take(400)
    }
}
