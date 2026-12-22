package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class ExecutionPolicyTest {
    private val host = ApprovedHostConfig(
        "build-1", "build.example", 2222, "builder", "SHA256:abc", listOf(WorkspaceRoot("repo", "/srv/work/repo")),
        3, 3600, "/data/ssh/id_ed25519",
    )
    private val template = TaskTemplate("assemble", TaskTemplateKind.GRADLE_BUILD, "./gradlew", setOf(":app:test"), 1800)
    private val inspector = WorkspacePathInspector { root, relative -> "$root/$relative" }
    private val policy = ExecutionPolicy(mapOf(host.hostId to host), mapOf(template.id to template), inspector)

    @Test
    fun acceptsApprovedJobAndRejectsUnknownHostPortVersionAndTemplate() {
        assertTrue(policy.validate(intent()).isAccepted())
        assertEquals("UNKNOWN_HOST", policy.validate(intent(hostId = "other")).rejection())
        assertEquals("CONFIG_VERSION_MISMATCH", policy.validate(intent(configVersion = 2)).rejection())
        assertEquals("HOST_ENDPOINT_MISMATCH", policy.validate(intent(port = 22)).rejection())
        assertEquals("UNKNOWN_TEMPLATE", policy.validate(intent(templateId = "freeform")).rejection())
    }

    @Test
    fun rejectsTraversalAbsolutePrefixAndProtectedPaths() {
        listOf("../repo", "/srv/work/repo", "repo/../secret").forEach { path ->
            assertFalse(policy.validate(intent(path = path)).isAccepted(), path)
        }
        val prefixEscape = ExecutionPolicy(mapOf(host.hostId to host), mapOf(template.id to template),
            WorkspacePathInspector { root, _ -> "$root-evil" })
        assertEquals("PATH_ESCAPE", prefixEscape.validate(intent()).rejection())
        assertEquals("PROTECTED_PATH", policy.validate(intent(path = "mobile-agent-v2/core-kernel" )).rejection())
    }

    @Test
    fun rejectsSymlinkEscapeTimeoutAndUnapprovedArguments() {
        val symlinks = ExecutionPolicy(mapOf(host.hostId to host), mapOf(template.id to template), WorkspacePathInspector { _, _ -> null })
        assertEquals("PATH_ESCAPE", symlinks.validate(intent()).rejection())
        assertEquals("TIMEOUT_OUT_OF_RANGE", policy.validate(intent(timeout = 4000)).rejection())
        assertEquals("ARGUMENT_NOT_ALLOWLISTED", policy.validate(intent(arguments = listOf(":app:assemble"))).rejection())
    }

    @Test
    fun classifiesReadOnlyReviewedDangerousAndForbiddenActions() {
        assertEquals(ExecutionRisk.READ_ONLY, policy.classifyCommand(listOf("git", "status", "--short")))
        assertEquals(ExecutionRisk.HIGH_RISK_COMMIT, policy.classifyCommand(listOf("git", "push", "origin")))
        assertEquals(ExecutionRisk.HIGH_RISK_COMMIT, policy.classifyCommand(listOf("rm", "-rf", "build")))
        assertEquals(ExecutionRisk.DENIED, policy.classifyCommand(listOf("sudo", "anything")))
        assertEquals(ExecutionRisk.DENIED, policy.classifyCommand(listOf("apt", "install", "curl")))
        assertEquals(ExecutionRisk.DENIED, policy.classifyCommand(listOf("systemctl", "restart", "x")))
        assertEquals(ExecutionRisk.DENIED, policy.classifyCommand(listOf("git", "config", "core.hooksPath", "/tmp")))
        assertEquals(ExecutionRisk.DENIED, policy.classifyCommand(listOf("mystery")))
    }

    private fun intent(
        hostId: String = host.hostId,
        configVersion: Long = host.configVersion,
        path: String = "mobile-agent-v2/app",
        templateId: String = template.id,
        arguments: List<String> = listOf(":app:test"),
        timeout: Long = 120,
        port: Int = host.port,
    ): ExecutionIntent = ExecutionIntent("job-1", "principal-1", "idem-1", "digest-1", ExecutionSurface.REMOTE_HOST, hostId, configVersion, host.endpoint, port,
        "repo", path, templateId, arguments, timeout, java.time.Instant.EPOCH)

    private fun PolicyDecision.isAccepted(): Boolean = this is PolicyDecision.Accepted
    private fun PolicyDecision.rejection(): String = (this as PolicyDecision.Rejected).code
}
