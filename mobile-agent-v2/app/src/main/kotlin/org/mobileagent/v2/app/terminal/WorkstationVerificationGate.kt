package org.mobileagent.v2.app.terminal

import java.io.File
import java.util.Locale
import java.util.TreeMap
import java.util.zip.CRC32

/** Terminal status declared by the model in the optional `status` field of a `final` action. */
enum class FinalAnswerStatus {
    COMPLETED,
    BLOCKED,
    UNVERIFIED;

    companion object {
        fun parse(raw: String?): FinalAnswerStatus = when (raw?.trim()?.lowercase(Locale.ROOT)) {
            "blocked", "failed", "fail", "error" -> BLOCKED
            "unverified" -> UNVERIFIED
            else -> COMPLETED
        }
    }
}

/** Last observed verification status for the run's declared verification command. */
enum class VerificationStatus { NONE, PASS, FAIL }

/** Verification state reported in gate correction messages and downgraded final notes. */
enum class VerificationObservedState { NONE, PASS, FAIL, STALE_AFTER_EDIT }

/** Deterministic gate decision when the model attempts to finish a run. */
enum class VerificationGateDecision {
    ALLOW,
    REJECT_AND_CONTINUE,
    ALLOW_AS_BLOCKED_UNVERIFIED,
    ALLOW_DOWNGRADED_UNVERIFIED,
}

/** Immutable decision outcome returned by [WorkstationVerificationGate.decideOnFinal]. */
data class VerificationGateOutcome(
    val decision: VerificationGateDecision,
    val observedState: VerificationObservedState,
    val verificationCommand: String? = null,
    val rejectionCount: Int = 0,
    val maxRejections: Int = WorkstationVerificationGate.DEFAULT_MAX_REJECTIONS,
    val bypassedAfterCap: Boolean = false,
    val correctionMessage: String? = null,
    val reportNote: String? = null,
    val summaryBanner: String? = null,
) {
    /** True when the run ends without a valid PASS and must be reported as UNVERIFIED. */
    val downgraded: Boolean
        get() = decision == VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED ||
            decision == VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED
}

/**
 * Pure-Kotlin deterministic verification gate for a single workstation run (no Android Framework dependencies).
 *
 * Invariants:
 * 1. Any workspace file modification (patch/delete/move/export tool or a shell command that changed files)
 *    marks the run dirty and immediately invalidates a previously observed PASS.
 * 2. `final` is allowed directly only when no files were modified, no verification command is declared,
 *    or the declared verification command is in a valid (non-stale) PASS state.
 * 3. A `final` that explicitly declares a blocked/unverified exit ends the run as
 *    [VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED] with a deterministic UNVERIFIED note.
 * 4. A success-shaped `final` without a valid PASS is rejected up to [maxRejections] times; once the cap
 *    is reached the next `final` is downgraded via [VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED]
 *    and flagged with `verificationGateBypassedAfterCap = true`.
 */
class WorkstationVerificationGate(
    val maxRejections: Int = DEFAULT_MAX_REJECTIONS,
) {
    init {
        require(maxRejections >= 0) { "maxRejections must be >= 0" }
    }

    var hasModifiedFiles: Boolean = false
        private set

    var lastVerificationStatus: VerificationStatus = VerificationStatus.NONE
        private set

    var verificationDirtySinceLastPass: Boolean = false
        private set

    var rejectionCount: Int = 0
        private set

    var verificationGateBypassedAfterCap: Boolean = false
        private set

    val observedState: VerificationObservedState
        get() = when {
            lastVerificationStatus == VerificationStatus.PASS && !verificationDirtySinceLastPass ->
                VerificationObservedState.PASS
            verificationDirtySinceLastPass -> VerificationObservedState.STALE_AFTER_EDIT
            lastVerificationStatus == VerificationStatus.FAIL -> VerificationObservedState.FAIL
            else -> VerificationObservedState.NONE
        }

    /**
     * Marks workspace file content as modified. Any previous PASS is cleared immediately so a stale PASS
     * can never satisfy the gate.
     */
    fun recordFileModification() {
        hasModifiedFiles = true
        if (lastVerificationStatus == VerificationStatus.PASS) {
            lastVerificationStatus = VerificationStatus.NONE
            verificationDirtySinceLastPass = true
        }
    }

    /**
     * Records the outcome of a shell command. PASS/FAIL is tracked only when [executedCommand] equals the
     * plan's [verificationCommand] after trimming; unrelated commands never satisfy or fail the gate.
     */
    fun recordVerificationResult(
        executedCommand: String,
        verificationCommand: String?,
        exitCode: Int,
    ): VerificationStatus {
        val expected = verificationCommand?.trim().orEmpty()
        val actual = executedCommand.trim()
        if (expected.isEmpty() || actual != expected) return lastVerificationStatus
        if (exitCode == 0) {
            lastVerificationStatus = VerificationStatus.PASS
            verificationDirtySinceLastPass = false
        } else {
            lastVerificationStatus = VerificationStatus.FAIL
            verificationDirtySinceLastPass = false
        }
        return lastVerificationStatus
    }

    fun decideOnFinal(
        verificationCommand: String?,
        finalStatus: FinalAnswerStatus = FinalAnswerStatus.COMPLETED,
    ): VerificationGateOutcome {
        val cmd = verificationCommand?.trim()?.takeIf { it.isNotEmpty() }
        if (!hasModifiedFiles) {
            return VerificationGateOutcome(
                decision = VerificationGateDecision.ALLOW,
                observedState = observedState,
                verificationCommand = cmd,
            )
        }
        if (cmd == null) {
            return VerificationGateOutcome(
                decision = VerificationGateDecision.ALLOW,
                observedState = observedState,
            )
        }
        if (lastVerificationStatus == VerificationStatus.PASS && !verificationDirtySinceLastPass) {
            return VerificationGateOutcome(
                decision = VerificationGateDecision.ALLOW,
                observedState = observedState,
                verificationCommand = cmd,
            )
        }
        if (finalStatus == FinalAnswerStatus.BLOCKED || finalStatus == FinalAnswerStatus.UNVERIFIED) {
            val label = if (finalStatus == FinalAnswerStatus.BLOCKED) "BLOCKED" else "UNVERIFIED"
            return VerificationGateOutcome(
                decision = VerificationGateDecision.ALLOW_AS_BLOCKED_UNVERIFIED,
                observedState = observedState,
                verificationCommand = cmd,
                rejectionCount = rejectionCount,
                maxRejections = maxRejections,
                reportNote = buildReportNote(label, cmd, bypassedAfterCap = false),
                summaryBanner = "【未验证 UNVERIFIED · $label】",
            )
        }
        if (rejectionCount < maxRejections) {
            rejectionCount += 1
            return VerificationGateOutcome(
                decision = VerificationGateDecision.REJECT_AND_CONTINUE,
                observedState = observedState,
                verificationCommand = cmd,
                rejectionCount = rejectionCount,
                maxRejections = maxRejections,
                correctionMessage = buildCorrectionMessage(cmd),
            )
        }
        verificationGateBypassedAfterCap = true
        return VerificationGateOutcome(
            decision = VerificationGateDecision.ALLOW_DOWNGRADED_UNVERIFIED,
            observedState = observedState,
            verificationCommand = cmd,
            rejectionCount = rejectionCount,
            maxRejections = maxRejections,
            bypassedAfterCap = true,
            reportNote = buildReportNote("BYPASSED_AFTER_CAP", cmd, bypassedAfterCap = true),
            summaryBanner = "【未验证 UNVERIFIED · 拦截达上限后降级放行】",
        )
    }

    private fun buildCorrectionMessage(expectedCommand: String): String {
        return "VERIFICATION_REQUIRED: Workspace files were modified but the plan's verification command has not passed " +
            "(verificationState=${observedState.name}, rejection=$rejectionCount/$maxRejections). " +
            "Execute the exact command `$expectedCommand` via run_command, fix any failure, and re-run it before finishing. " +
            "Only after that command exits 0 may you return {\"type\":\"final\",\"summary\":\"...\",\"verification\":\"...\"}. " +
            "If the environment blocks verification and you cannot run it, exit explicitly as blocked instead of claiming success: " +
            "{\"type\":\"final\",\"status\":\"blocked\",\"summary\":\"<completed work and blocking reason>\"} — " +
            "the run will then be reported as BLOCKED/UNVERIFIED, never as verified completion."
    }

    private fun buildReportNote(label: String, expectedCommand: String, bypassedAfterCap: Boolean): String {
        val capFlag = if (bypassedAfterCap) ", verificationGateBypassedAfterCap=true" else ""
        return "UNVERIFIED [$label]: 验证命令未通过 (verificationCommand=`$expectedCommand`, " +
            "verificationState=${observedState.name}, rejections=$rejectionCount/$maxRejections$capFlag)"
    }

    companion object {
        const val DEFAULT_MAX_REJECTIONS = 2
    }
}

/**
 * Deterministic, pure-JVM workspace fingerprint used to detect file modifications performed by shell commands
 * (`run_command`), where no structured snapshot hook exists. Build outputs and caches are ignored.
 */
object WorkstationWorkspaceFingerprint {
    private val IGNORED_DIR_NAMES = setOf(
        ".git", ".mars_logs", ".gradle", ".idea", ".pytest_cache", ".mypy_cache", ".ruff_cache",
        "node_modules", "build", "target", "__pycache__", ".venv", "venv",
    )
    private const val MAX_ENTRIES = 20_000
    private const val MAX_HASHED_FILE_BYTES = 512L * 1024L
    private const val MAX_TOTAL_HASHED_BYTES = 8L * 1024L * 1024L

    fun capture(root: File): Map<String, String> {
        val canonicalRoot = runCatching { root.canonicalFile }.getOrDefault(root)
        if (!canonicalRoot.isDirectory) return emptyMap()
        val entries = TreeMap<String, String>()
        var remainingHashBudget = MAX_TOTAL_HASHED_BYTES
        fun walk(dir: File, prefix: String) {
            if (entries.size >= MAX_ENTRIES) return
            val children = dir.listFiles()?.sortedBy { it.name } ?: return
            for (child in children) {
                if (entries.size >= MAX_ENTRIES) return
                val relative = if (prefix.isEmpty()) child.name else "$prefix/${child.name}"
                if (child.isDirectory) {
                    if (child.name in IGNORED_DIR_NAMES) continue
                    walk(child, relative)
                } else if (child.isFile) {
                    val size = child.length()
                    val digest = if (size in 0..MAX_HASHED_FILE_BYTES && remainingHashBudget >= size) {
                        remainingHashBudget -= size
                        crc32Hex(child)
                    } else {
                        ""
                    }
                    entries[relative] = "$size:${child.lastModified()}:$digest"
                }
            }
        }
        walk(canonicalRoot, "")
        return entries
    }

    fun changed(before: Map<String, String>, root: File): Boolean = before != capture(root)

    private fun crc32Hex(file: File): String = runCatching {
        val crc = CRC32()
        file.inputStream().use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                crc.update(buffer, 0, read)
            }
        }
        crc.value.toString(16)
    }.getOrDefault("")
}
