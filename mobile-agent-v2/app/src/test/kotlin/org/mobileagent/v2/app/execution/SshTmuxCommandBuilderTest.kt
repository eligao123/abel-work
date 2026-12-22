package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.time.Instant

class SshTmuxCommandBuilderTest {
    private val host = ApprovedHostConfig("host1", "build.example", 2222, "builder", "SHA256:pin", emptyList(), 1, 600,
        "/private/secret/id_ed25519")
    private val intent = ExecutionIntent("job_1", "principal", "idem", "digest", ExecutionSurface.REMOTE_HOST, "host1", 1, "build.example", 2222, "repo", "app", "gradle",
        listOf(":app:test"), 60, Instant.EPOCH)

    @Test
    fun createsIndependentStrictSshArgvAndFixedTmuxSession() {
        val built = SshTmuxCommandBuilder("/data/data/com.termux/files/usr").build(host, intent, "/srv/repo/app")
        assertEquals("/data/data/com.termux/files/usr/bin/ssh", built.argv.first())
        assertTrue(built.argv.contains("-T"))
        assertTrue(built.argv.contains("BatchMode=yes"))
        assertTrue(built.argv.contains("StrictHostKeyChecking=yes"))
        assertTrue(built.argv.contains("IdentitiesOnly=yes"))
        assertTrue(built.argv.last().contains("tmux new-session -A -s 'mars-job_1'"))
        assertFalse(built.printableSummary.contains("/private/secret"))
        assertFalse(built.printableSummary.contains("SHA256:pin"))
    }

    @Test
    fun rejectsOptionInjectionControlsAndShellMetacharacters() {
        assertThrows(IllegalArgumentException::class.java) {
            SshTmuxCommandBuilder("/prefix").build(host.copy(endpoint = "-oProxyCommand=evil"), intent, "/srv/repo")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SshTmuxCommandBuilder("/prefix").build(host, intent.copy(jobId = "x;touch /tmp/pwn"), "/srv/repo")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SshTmuxCommandBuilder("/prefix").build(host, intent, "/srv/repo\nattack")
        }
        assertThrows(IllegalArgumentException::class.java) {
            SshTmuxCommandBuilder("/prefix").build(host, intent.copy(arguments = listOf("$(id)")), "/srv/repo")
        }
    }
}
