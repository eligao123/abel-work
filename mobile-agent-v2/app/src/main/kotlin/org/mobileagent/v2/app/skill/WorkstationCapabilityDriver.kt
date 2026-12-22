package org.mobileagent.v2.app.skill

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.terminal.PathCheckResult
import org.mobileagent.v2.app.terminal.TerminalEngineGateway
import org.mobileagent.v2.app.terminal.TerminalSessionConfig
import org.mobileagent.v2.app.terminal.WorkstationAgentOrchestrator
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate
import org.mobileagent.v2.app.terminal.WorkstationRiskTier
import org.mobileagent.v2.app.terminal.WorkstationSnapshotManager
import org.mobileagent.v2.app.terminal.WorkstationToolCall
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.spi.skill.AssertionEvaluation
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.CapabilityExecutionResult
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateDecision
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillRiskGatePort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [SkillRiskGatePort] adapter delegating all Workstation capability risk decisions strictly
 * to [WorkstationPolicyGate], [EmergencyStopBus], and optional [BudgetAndUsageGuard].
 *
 * Fail-closed: never auto-allows L2 actions, sensitive paths, or workspace escapes.
 */
class WorkstationSkillRiskGate(
    private val policyGate: WorkstationPolicyGate,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val budgetExhaustedCheck: () -> Boolean = { false },
) : SkillRiskGatePort {

    override fun check(call: CapabilityCall): SkillGateDecision {
        if (emergencyStopBus.isKilled()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "HALTED_USER_KILL",
                detail = "Emergency stop is active",
            )
        }
        if (budgetExhaustedCheck()) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "BUDGET_EXHAUSTED",
                detail = "Task or daily budget guard is exhausted",
            )
        }
        if (call.domain == SkillDomain.GENERAL && call.capability.startsWith("memory.")) {
            val risk = if (call.capability == "memory.read" ||
                call.capability == "memory.read_user_note" ||
                call.capability.startsWith("memory.view_")
            ) {
                SkillRiskTier.L0_READ_ONLY
            } else {
                SkillRiskTier.L1_LOW
            }
            return SkillGateDecision(
                verdict = SkillGateVerdict.ALLOW,
                effectiveRisk = risk,
                reasonCode = "MEMORY_BLACKBOARD_ALLOWED",
                detail = "Memory blackboard capability allowed",
            )
        }
        if (call.domain != SkillDomain.WORKSTATION) {
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "UNSUPPORTED_DOMAIN",
                detail = "Domain ${call.domain.name} is not handled by WorkstationSkillRiskGate",
            )
        }
        val toolCall = toWorkstationToolCall(call)
            ?: return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "UNKNOWN_CAPABILITY",
                detail = "Unknown workstation capability '${call.capability}'",
            )

        val decision = policyGate.evaluate(toolCall)
        return when (decision.tier) {
            WorkstationRiskTier.L0_READ_ONLY -> SkillGateDecision(
                verdict = SkillGateVerdict.ALLOW,
                effectiveRisk = SkillRiskTier.L0_READ_ONLY,
                reasonCode = decision.reasonCode,
                detail = decision.detail,
            )
            WorkstationRiskTier.L1_SANDBOX_AUTO -> SkillGateDecision(
                verdict = SkillGateVerdict.ALLOW,
                effectiveRisk = SkillRiskTier.L1_LOW,
                reasonCode = decision.reasonCode,
                detail = decision.detail,
            )
            WorkstationRiskTier.L2_HUMAN_APPROVAL -> SkillGateDecision(
                verdict = SkillGateVerdict.REQUIRE_L2_APPROVAL,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = decision.reasonCode,
                detail = decision.detail,
            )
            WorkstationRiskTier.HARD_DENY -> SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = decision.reasonCode,
                detail = decision.detail,
            )
        }
    }

    companion object {
        internal fun toWorkstationToolCall(call: CapabilityCall): WorkstationToolCall? {
            val toolName = when (call.capability) {
                WorkstationCapabilityDriver.CAP_LIST_TREE -> WorkstationPolicyGate.TOOL_LIST_TREE
                WorkstationCapabilityDriver.CAP_READ_FILE -> WorkstationPolicyGate.TOOL_READ_FILE
                WorkstationCapabilityDriver.CAP_RG_SEARCH -> WorkstationPolicyGate.TOOL_RG_SEARCH
                WorkstationCapabilityDriver.CAP_APPLY_PATCH -> WorkstationPolicyGate.TOOL_APPLY_PATCH
                WorkstationCapabilityDriver.CAP_RUN_COMMAND -> WorkstationPolicyGate.TOOL_RUN_COMMAND
                else -> return null
            }
            return WorkstationToolCall(toolName = toolName, arguments = call.arguments)
        }
    }
}

/**
 * [CapabilityDriver] for `domain = "workstation"` bridging jailed workspace read/search,
 * snapshot-protected patching ([WorkstationSnapshotManager]), and controlled PTY execution
 * strictly underneath [WorkstationPolicyGate] and [BudgetAndUsageGuard].
 */
class WorkstationCapabilityDriver(
    private val policyGate: WorkstationPolicyGate,
    private val snapshotManager: WorkstationSnapshotManager,
    private val gatewayProvider: () -> TerminalEngineGateway,
    private val shellEnvProvider: () -> Pair<String, Map<String, String>> = { "/system/bin/sh" to emptyMap() },
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val budgetGuardProvider: () -> BudgetAndUsageGuard? = { null },
    private val budgetTaskIdProvider: () -> String = { "workstation-skill" },
    private val runIdProvider: () -> String = { "skill_run" },
    private val commandTimeoutMillis: Long = 20_000L,
) : CapabilityDriver {

    override val domain: SkillDomain = SkillDomain.WORKSTATION

    val domainLabel: String = DOMAIN_LABEL

    override val supportedCapabilities: Set<String> = ALL_CAPABILITIES

    private val taintedInSession = AtomicBoolean(false)

    /** True whenever Gate1 taint detection fired during any driver read/search/command output. */
    fun wasTainted(): Boolean = taintedInSession.get() || policyGate.isTaintLockedToL2()

    fun resetTaintFlag() {
        taintedInSession.set(false)
    }

    /** Creates a [SkillRiskGatePort] sharing this driver's [WorkstationPolicyGate] and budget guard. */
    fun createRiskGate(): WorkstationSkillRiskGate = WorkstationSkillRiskGate(
        policyGate = policyGate,
        emergencyStopBus = emergencyStopBus,
        budgetExhaustedCheck = ::isBudgetExhausted,
    )

    override fun execute(call: CapabilityCall): CapabilityExecutionResult {
        if (emergencyStopBus.isKilled()) {
            return CapabilityExecutionResult(false, errorCode = "HALTED_USER_KILL", output = "Emergency stop active")
        }
        if (isBudgetExhausted()) {
            return CapabilityExecutionResult(false, errorCode = "BUDGET_EXHAUSTED", output = "Budget exhausted")
        }
        val toolCall = WorkstationSkillRiskGate.toWorkstationToolCall(call)
            ?: return CapabilityExecutionResult(false, errorCode = "UNKNOWN_CAPABILITY", output = call.capability)

        // Defense-in-depth: re-verify gate even if caller invoked driver directly.
        val gateDecision = policyGate.evaluate(toolCall)
        if (gateDecision.tier == WorkstationRiskTier.HARD_DENY) {
            return CapabilityExecutionResult(
                success = false,
                output = gateDecision.detail,
                errorCode = gateDecision.reasonCode,
            )
        }
        if (gateDecision.tier == WorkstationRiskTier.L2_HUMAN_APPROVAL) {
            return CapabilityExecutionResult(
                success = false,
                output = "L2 approval required: ${gateDecision.detail}",
                errorCode = "L2_APPROVAL_REQUIRED",
            )
        }

        return when (call.capability) {
            CAP_LIST_TREE -> executeListTree(call)
            CAP_READ_FILE -> executeReadFile(call)
            CAP_RG_SEARCH -> executeRgSearch(call)
            CAP_APPLY_PATCH -> executeApplyPatch(call)
            CAP_RUN_COMMAND -> executeRunCommand(call)
            else -> CapabilityExecutionResult(false, errorCode = "UNKNOWN_CAPABILITY")
        }
    }

    override fun evaluateAssertion(
        assertion: SkillStepAssertion,
        call: CapabilityCall,
        result: CapabilityExecutionResult,
    ): AssertionEvaluation = when (assertion.assertionType) {
        "exit_code_zero" -> AssertionEvaluation(
            passed = result.success && result.metadata["exit_code"] == "0",
            detail = "exit_code=${result.metadata["exit_code"] ?: "none"}",
        )
        "contains" -> AssertionEvaluation(
            passed = result.success && result.output.contains(assertion.expected),
            detail = if (result.output.contains(assertion.expected)) "matched" else "missing '${assertion.expected}'",
        )
        "not_contains" -> AssertionEvaluation(
            passed = result.success && !result.output.contains(assertion.expected),
            detail = "checked exclusion of '${assertion.expected}'",
        )
        "non_empty" -> AssertionEvaluation(
            passed = result.success && result.output.isNotBlank(),
            detail = "len=${result.output.length}",
        )
        "file_exists" -> {
            val checked = policyGate.resolveWorkspacePath(assertion.expected, allowRoot = false)
            val exists = checked is PathCheckResult.Allowed && checked.resolved.canonicalFile.exists()
            AssertionEvaluation(exists, if (exists) "exists" else "missing ${assertion.expected}")
        }
        "patch_applied" -> AssertionEvaluation(
            passed = result.success && result.metadata["patched_path"] != null,
            detail = result.metadata["patched_path"] ?: "not patched",
        )
        else -> AssertionEvaluation(
            passed = result.success,
            detail = if (result.success) "OK" else result.errorCode ?: "FAILED",
        )
    }

    private fun executeListTree(call: CapabilityCall): CapabilityExecutionResult {
        val rawPath = call.arguments["path"].orEmpty().ifBlank { "." }
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = true)
        if (checked is PathCheckResult.Denied) {
            return CapabilityExecutionResult(false, output = checked.detail, errorCode = checked.reasonCode)
        }
        val base = (checked as PathCheckResult.Allowed).resolved.canonicalFile
        val rootPath = policyGate.canonicalWorkspaceRoot.path
        val entries = mutableListOf<String>()
        if (base.isDirectory) {
            base.listFiles()?.sortedBy { it.name }?.forEach { child ->
                val rel = child.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (!WorkstationPolicyGate.isSensitivePath(rel)) {
                    entries += if (child.isDirectory) "$rel/" else rel
                }
            }
        } else if (base.isFile) {
            entries += checked.resolved.relativePosixPath
        }
        return CapabilityExecutionResult(
            success = true,
            output = entries.joinToString("\n"),
            metadata = mapOf("count" to entries.size.toString()),
        )
    }

    private fun executeReadFile(call: CapabilityCall): CapabilityExecutionResult {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return CapabilityExecutionResult(false, output = checked.detail, errorCode = checked.reasonCode)
        }
        val resolved = (checked as PathCheckResult.Allowed).resolved
        if (!resolved.canonicalFile.isFile) {
            return CapabilityExecutionResult(false, output = "File not found: ${resolved.relativePosixPath}", errorCode = "FILE_NOT_FOUND")
        }
        val lines = resolved.canonicalFile.readLines(StandardCharsets.UTF_8)
        val start = (call.arguments["start_line"]?.toIntOrNull() ?: 1).coerceAtLeast(1)
        val end = (call.arguments["end_line"]?.toIntOrNull() ?: (start + 199))
            .coerceIn(start, start + 299)
            .coerceAtMost(lines.size.coerceAtLeast(1))
        val text = if (lines.isEmpty() || start > lines.size) "" else lines.subList(start - 1, end).joinToString("\n")
        val scan = policyGate.scanAndWrapUntrustedOutput("skill_read:${resolved.relativePosixPath}", text)
        if (scan.tainted) taintedInSession.set(true)
        return CapabilityExecutionResult(
            success = true,
            output = scan.wrappedContent,
            metadata = mapOf(
                "path" to resolved.relativePosixPath,
                "tainted" to scan.tainted.toString(),
            ),
        )
    }

    private fun executeRgSearch(call: CapabilityCall): CapabilityExecutionResult {
        val query = call.arguments["query"]?.trim().orEmpty()
        if (query.isEmpty()) {
            return CapabilityExecutionResult(false, output = "query must not be empty", errorCode = "INVALID_QUERY")
        }
        val rawPath = call.arguments["path"].orEmpty().ifBlank { "." }
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = true)
        if (checked is PathCheckResult.Denied) {
            return CapabilityExecutionResult(false, output = checked.detail, errorCode = checked.reasonCode)
        }
        val base = (checked as PathCheckResult.Allowed).resolved.canonicalFile
        val rootPath = policyGate.canonicalWorkspaceRoot.path
        val hits = mutableListOf<String>()
        fun scanFile(file: File) {
            if (hits.size >= 50 || file.length() > 512L * 1024L) return
            val rel = file.canonicalPath.removePrefix(rootPath).trimStart(File.separatorChar)
                .replace(File.separatorChar, '/')
            if (WorkstationPolicyGate.isSensitivePath(rel)) return
            val lines = runCatching { file.readLines(StandardCharsets.UTF_8) }.getOrNull() ?: return
            for (i in lines.indices) {
                if (hits.size >= 50) return
                if (lines[i].contains(query)) {
                    hits += "$rel:${i + 1}: ${lines[i].take(180)}"
                }
            }
        }
        if (base.isFile) {
            scanFile(base)
        } else if (base.isDirectory) {
            base.walkTopDown().maxDepth(6).filter { it.isFile }.forEach(::scanFile)
        }
        val scan = policyGate.scanAndWrapUntrustedOutput("skill_rg:$query", hits.joinToString("\n"))
        if (scan.tainted) taintedInSession.set(true)
        return CapabilityExecutionResult(
            success = true,
            output = scan.wrappedContent,
            metadata = mapOf(
                "hits" to hits.size.toString(),
                "tainted" to scan.tainted.toString(),
            ),
        )
    }

    private fun executeApplyPatch(call: CapabilityCall): CapabilityExecutionResult {
        val rawPath = call.arguments["path"].orEmpty()
        val checked = policyGate.resolveWorkspacePath(rawPath, allowRoot = false)
        if (checked is PathCheckResult.Denied) {
            return CapabilityExecutionResult(false, output = checked.detail, errorCode = checked.reasonCode)
        }
        val allowed = checked as PathCheckResult.Allowed
        if (allowed.isProtected) {
            return CapabilityExecutionResult(
                success = false,
                output = "Protected path requires L2 approval: ${allowed.resolved.relativePosixPath}",
                errorCode = "L2_PROTECTED_PATH",
            )
        }
        return try {
            val res = snapshotManager.applyPatchWithSnapshot(
                runId = runIdProvider(),
                resolved = allowed.resolved,
                oldText = call.arguments["old_text"],
                newText = call.arguments["new_text"],
                fullContent = call.arguments["full_content"],
            )
            CapabilityExecutionResult(
                success = true,
                output = res.diff.unifiedText,
                metadata = mapOf(
                    "patched_path" to res.relativePath,
                    "added_lines" to res.diff.addedLines.toString(),
                    "removed_lines" to res.diff.removedLines.toString(),
                ),
            )
        } catch (t: Throwable) {
            CapabilityExecutionResult(
                success = false,
                output = t.message ?: "Patch failed",
                errorCode = "PATCH_FAILED",
            )
        }
    }

    private fun executeRunCommand(call: CapabilityCall): CapabilityExecutionResult {
        val command = call.arguments["command"]?.trim().orEmpty()
        if (command.isEmpty()) {
            return CapabilityExecutionResult(false, output = "Empty command", errorCode = "INVALID_COMMAND")
        }
        val (program, env) = shellEnvProvider()
        val session = gatewayProvider().spawnSession(
            TerminalSessionConfig(
                program = program,
                args = listOf("-c", command),
                env = env,
                inheritEnv = true,
                workingDir = policyGate.canonicalWorkspaceRoot.absolutePath,
                cols = 120,
                rows = 40,
                scrollbackLimit = 1_000,
            ),
        )
        try {
            val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(commandTimeoutMillis)
            while (System.nanoTime() < deadlineNanos) {
                if (emergencyStopBus.isKilled() || Thread.currentThread().isInterrupted) {
                    runCatching { session.killProcessGroup() }
                    return CapabilityExecutionResult(false, output = "HALTED_USER_KILL", errorCode = "HALTED_USER_KILL")
                }
                val exit = session.tryWait()
                if (exit != null) {
                    val rawOut = runCatching { session.plainTextSnapshot(1_000) }.getOrDefault("")
                    val truncated = WorkstationAgentOrchestrator.truncateCommandOutput(rawOut)
                    val scan = policyGate.scanAndWrapUntrustedOutput("skill_cmd:${command.take(32)}", truncated)
                    if (scan.tainted) taintedInSession.set(true)
                    val exitCode = exit.code ?: exit.signal?.let { 128 + it } ?: -1
                    return CapabilityExecutionResult(
                        success = exitCode == 0,
                        output = scan.wrappedContent,
                        metadata = mapOf(
                            "exit_code" to exitCode.toString(),
                            "tainted" to scan.tainted.toString(),
                        ),
                        errorCode = if (exitCode == 0) null else "EXIT_$exitCode",
                    )
                }
                try {
                    Thread.sleep(15L)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    runCatching { session.killProcessGroup() }
                    return CapabilityExecutionResult(false, output = "HALTED_USER_KILL", errorCode = "HALTED_USER_KILL")
                }
            }
            runCatching { session.killProcessGroup() }
            return CapabilityExecutionResult(false, output = "Command timeout", errorCode = "COMMAND_TIMEOUT")
        } finally {
            runCatching { session.close() }
        }
    }

    private fun isBudgetExhausted(): Boolean {
        val guard = budgetGuardProvider() ?: return false
        val snap = runCatching { guard.snapshot(budgetTaskIdProvider()) }.getOrNull() ?: return false
        return snap.taskOverflowed || snap.dailyOverflowed
    }

    companion object {
        const val DOMAIN_LABEL: String = "workstation"
        const val CAP_LIST_TREE: String = "workstation.list_tree"
        const val CAP_READ_FILE: String = "workstation.read_file"
        const val CAP_RG_SEARCH: String = "workstation.rg_search"
        const val CAP_APPLY_PATCH: String = "workstation.apply_patch"
        const val CAP_RUN_COMMAND: String = "workstation.run_command"

        val ALL_CAPABILITIES: Set<String> = setOf(
            CAP_LIST_TREE,
            CAP_READ_FILE,
            CAP_RG_SEARCH,
            CAP_APPLY_PATCH,
            CAP_RUN_COMMAND,
        )
    }
}
