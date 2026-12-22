package org.mobileagent.v2.app.execution

import java.nio.file.Paths

sealed interface PolicyDecision {
    data class Accepted(val risk: ExecutionRisk, val resolvedWorkingDirectory: String) : PolicyDecision
    data class Rejected(val code: String) : PolicyDecision
}

class ExecutionPolicy(
    private val hosts: Map<String, ApprovedHostConfig>,
    private val templates: Map<String, TaskTemplate>,
    private val pathInspector: WorkspacePathInspector,
    private val protectedPaths: Set<String> = DEFAULT_PROTECTED_PATHS,
    private val hostsProvider: () -> Map<String, ApprovedHostConfig> = { hosts },
    private val allowedTemplatesForHostProvider: (String) -> Set<String>? = { null },
) {
    fun validate(intent: ExecutionIntent): PolicyDecision {
        if (!intent.jobId.matches(Regex("[A-Za-z0-9_-]{1,64}")) || intent.principalId.isBlank() ||
            intent.idempotencyKey.isBlank() || intent.idempotencyKey.length > 256 ||
            intent.requestDigest.isBlank() || intent.requestDigest.length > 256) return PolicyDecision.Rejected("INVALID_INTENT_IDENTITY")
        val host = hostsProvider()[intent.hostId] ?: if (intent.surface == ExecutionSurface.LOCAL_TERMUX && intent.hostId == "local") {
            ApprovedHostConfig(
                hostId = "local",
                endpoint = "127.0.0.1",
                port = 22,
                account = "local",
                hostKeyPin = "local",
                workspaces = listOf(WorkspaceRoot(intent.workspaceId, intent.workspaceId)),
                configVersion = 1L,
                maxTimeoutSeconds = 1800L,
                sshKeyPath = "",
            )
        } else {
            return PolicyDecision.Rejected("UNKNOWN_HOST")
        }
        if (host.configVersion != intent.configVersion) return PolicyDecision.Rejected("CONFIG_VERSION_MISMATCH")
        if (host.endpoint != intent.endpoint || host.port != intent.port) return PolicyDecision.Rejected("HOST_ENDPOINT_MISMATCH")
        if (host.port !in 1..65535 || host.endpoint.isBlank()) {
            return PolicyDecision.Rejected("INVALID_HOST_CONFIG")
        }
        if (intent.surface == ExecutionSurface.REMOTE_HOST && (host.account.isBlank() || host.hostKeyPin.isBlank())) {
            return PolicyDecision.Rejected("INVALID_HOST_CONFIG")
        }
        val root = host.workspaceRoot(intent.workspaceId) ?: return PolicyDecision.Rejected("UNKNOWN_WORKSPACE")
        if (intent.timeoutSeconds <= 0 || intent.timeoutSeconds > host.maxTimeoutSeconds) {
            return PolicyDecision.Rejected("TIMEOUT_OUT_OF_RANGE")
        }
        val relative = validateRelativePath(intent.relativeWorkingDirectory) ?: return PolicyDecision.Rejected("INVALID_PATH")
        val resolved = pathInspector.resolveWithoutEscape(root, relative) ?: return PolicyDecision.Rejected("PATH_ESCAPE")
        if (!isWithinRoot(root, resolved)) return PolicyDecision.Rejected("PATH_ESCAPE")
        if (isProtected(resolved)) return PolicyDecision.Rejected("PROTECTED_PATH")
        val template = templates[intent.templateId] ?: return PolicyDecision.Rejected("UNKNOWN_TEMPLATE")
        if (intent.surface == ExecutionSurface.REMOTE_HOST) {
            val hostAllowedTemplates = allowedTemplatesForHostProvider(intent.hostId)
            if (hostAllowedTemplates != null && intent.templateId !in hostAllowedTemplates) {
                return PolicyDecision.Rejected("TEMPLATE_NOT_ALLOWED_FOR_HOST")
            }
        }
        if (intent.arguments.size > 64 || intent.arguments.any { it.length > 256 }) return PolicyDecision.Rejected("ARGUMENT_LIMIT_EXCEEDED")
        if (intent.arguments.any { !isSafeArgument(it) || it !in template.allowedArguments }) {
            return PolicyDecision.Rejected("ARGUMENT_NOT_ALLOWLISTED")
        }
        if (intent.timeoutSeconds > template.maxRuntimeSeconds) return PolicyDecision.Rejected("TEMPLATE_TIMEOUT_EXCEEDED")
        return PolicyDecision.Accepted(ExecutionRisk.REVIEWED_JOB, resolved)
    }

    fun classifyCommand(command: List<String>): ExecutionRisk {
        if (command.isEmpty() || command.any { !isSafeCommandToken(it) || it in setOf("|", "||", "&", "&&", "<") }) return ExecutionRisk.DENIED
        if (command.any { it in setOf(">", ">>", "2>") }) return ExecutionRisk.HIGH_RISK_COMMIT
        val joined = command.joinToString(" ").lowercase()
        if (joined.contains("git push") || joined.contains("git clean") || joined.contains("git reset --hard") ||
            joined.contains("rm ") || joined.contains("delete") || joined.contains("truncate") ||
            joined.contains(" > ") || joined.startsWith("cp ") || joined.startsWith("mv ") || joined.startsWith("tee ") ||
            joined.contains("find ") && joined.contains("-delete") || joined.startsWith("dd ")) {
            return ExecutionRisk.HIGH_RISK_COMMIT
        }
        if (joined.contains("sudo") || joined.contains("apt ") || joined.contains("pkg install") ||
            joined.contains(" install") && listOf("apt", "apt-get", "pkg", "pip", "pip3", "npm", "pnpm", "cargo", "gem", "brew", "dpkg").any { joined.startsWith("$it ") } ||
            joined.contains("systemctl") || joined.contains("service ") || joined.contains("launchctl") || joined.contains("git config") ||
            joined.contains("core.hooks") || joined.contains("hooksPath")) return ExecutionRisk.DENIED
        return if (joined.startsWith("git status") || joined.startsWith("git diff") || joined.startsWith("git log") ||
            joined.startsWith("pwd") || joined.startsWith("ls") || joined.startsWith("cat")) {
            ExecutionRisk.READ_ONLY
        } else ExecutionRisk.DENIED
    }

    private fun validateRelativePath(value: String): String? {
        if (value.isBlank() || value.startsWith('/') || value.startsWith('~') || value.contains('\\') ||
            value.any { it.code < 0x20 || it.code == 0x7f }) return null
        val segments = value.split('/')
        if (segments.any { it.isBlank() || it == "." || it == ".." }) return null
        return segments.joinToString("/")
    }

    private fun isProtected(candidate: String): Boolean {
        val c = normalized(candidate)
        if (c.endsWith("/AndroidManifest.xml") || c.endsWith("/build.gradle.kts") || c.endsWith("/AGENTS.md")) return true
        return protectedPaths.any { protected ->
            val p = normalized(protected)
            c == p || c.startsWith("$p/") || c.endsWith("/$p") || c.endsWith("/$p/") || c.contains("/$p/")
        }
    }

    private fun normalized(value: String): String = try {
        Paths.get(value).normalize().toString().trimEnd('/')
    } catch (_: Exception) { value.trimEnd('/') }

    private fun isWithinRoot(root: String, candidate: String): Boolean = try {
        val normalizedRoot = Paths.get(root).normalize().toAbsolutePath()
        val normalizedCandidate = Paths.get(candidate).normalize().toAbsolutePath()
        normalizedCandidate.startsWith(normalizedRoot)
    } catch (_: Exception) { false }

    companion object {
        val DEFAULT_PROTECTED_PATHS: Set<String> = setOf(
            "mobile-agent-v2/core-kernel", "mobile-agent-v2/core-spi",
            "mobile-agent-v2/app/src/main/AndroidManifest.xml", "mobile-agent-v2/app/build.gradle.kts",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/TaskRuntime.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/MainActivity.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/EmergencyStopBus.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/L2ApprovalActivity.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/Gate2RejectionClassifier.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/Mode1TaskOrchestrator.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/skill/GuiCapabilityDriver.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/skill/GuiSkillRiskGate.kt",
            "mobile-agent-v2/app/src/test/kotlin/org/mobileagent/v2/app/Gate2RejectionRecoveryTest.kt",
            "mobile-agent-v2/app/src/test/kotlin/org/mobileagent/v2/app/Mode1TaskOrchestratorTest.kt",
            "mobile-agent-v2/app/src/test/kotlin/org/mobileagent/v2/app/skill/GuiSkillDriverTest.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/voice/VoiceSessionOrchestrator.kt",
            "mobile-agent-v2/app/src/main/kotlin/org/mobileagent/v2/app/voice/VoiceSessionForegroundService.kt",
        )

        fun isSafeArgument(value: String): Boolean = value.isNotEmpty() && value.none {
            it.code < 0x20 || it.code == 0x7f || it == '`' || it == ';' || it == '$'
        } && !value.contains("\$()") && !value.startsWith("-")

        private fun isSafeCommandToken(value: String): Boolean = value.isNotEmpty() && value.none {
            it.code < 0x20 || it.code == 0x7f || it == '`' || it == ';' || it == '$' || it == '|'
        } && !value.contains("\$()")
    }
}
