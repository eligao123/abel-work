package org.mobileagent.v2.app.execution

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.BuildConfig
import org.opentest4j.TestAbortedException
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.TimeUnit

class RemoteWorkerProtocolInteropTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun submitStatusResultIdempotencyCancelAndPathEscapeAgainstPythonWorker() {
        val workerScript = locateWorkerScript()
        val workspace = tempDir.resolve("workspace").also { Files.createDirectories(it.resolve("sub")) }
        val stateDir = tempDir.resolve("state").also { Files.createDirectories(it) }
        val jobStoreDir = tempDir.resolve("job-store").also { Files.createDirectories(it) }
        val scriptFile = workspace.resolve("sub").resolve("task.py")
        scriptFile.toFile().writeText(
            "import sys, time\n" +
                "mode = sys.argv[1] if len(sys.argv) > 1 else 'ok'\n" +
                "if mode == 'sleep':\n" +
                "    time.sleep(10)\n" +
                "else:\n" +
                "    print('interop-ok')\n",
            StandardCharsets.UTF_8,
        )
        val pythonExec = System.getenv("PYTHON3_BIN") ?: "/usr/bin/python3"
        val configFile = tempDir.resolve("worker.config.json")
        configFile.toFile().writeText(
            """
            {
              "runner": "subprocess",
              "state_dir": "${escapeJson(stateDir.toString())}",
              "max_timeout_seconds": 60,
              "workspaces": {
                "repo": "${escapeJson(workspace.toString())}"
              },
              "templates": {
                "SCRIPT_JOB": {
                  "kind": "SCRIPT_JOB",
                  "executable": "${escapeJson(pythonExec)}",
                  "allowed_arguments": ["${escapeJson(scriptFile.toString())}", "ok", "sleep"],
                  "max_runtime_seconds": 60
                }
              },
              "redact_literals": []
            }
            """.trimIndent(),
            StandardCharsets.UTF_8,
        )

        val host = ApprovedHostConfig(
            hostId = "local-worker",
            endpoint = "192.0.2.20",
            port = 2222,
            account = "worker",
            hostKeyPin = "SHA256:testpin",
            workspaces = listOf(WorkspaceRoot("repo", workspace.toString())),
            configVersion = 1L,
            maxTimeoutSeconds = 60L,
            sshKeyPath = "/data/ssh/id_ed25519",
        )
        val termuxPrefix = "/data/termux"
        val sshBuilder = SshTmuxCommandBuilder(termuxPrefix)
        val pty = TermuxPtyAdapter(
            processFactory = PtyProcessFactory { argv ->
                val remoteCommand = argv.last()
                val proc = ProcessBuilder(
                    pythonExec,
                    workerScript.toString(),
                    "--config",
                    configFile.toString(),
                    "--runner",
                    "subprocess",
                    "--original-command",
                    remoteCommand,
                ).start()
                object : PtyProcess {
                    override val stdout: InputStream = proc.inputStream
                    override val stderr: InputStream = proc.errorStream
                    override val stdin: OutputStream = proc.outputStream
                    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = proc.waitFor(timeout, unit)
                    override fun exitValue(): Int = proc.exitValue()
                    override fun destroy() { proc.destroy() }
                    override fun destroyForcibly() { proc.destroyForcibly() }
                    override fun close() {
                        proc.inputStream.close()
                        proc.errorStream.close()
                        proc.outputStream.close()
                    }
                }
            },
            approvedExecutables = setOf("$termuxPrefix/bin/ssh"),
        )
        val protocol = RemoteJobProtocol()
        val transport = TermuxSshTransport(
            pty = pty,
            builder = sshBuilder,
            protocol = protocol,
            hostFor = { host },
            pathFor = { intent -> workspace.resolve(intent.relativeWorkingDirectory).toString() },
        )
        val store = FileRemoteJobStore(jobStoreDir)
        val machine = RemoteJobStateMachine(
            store = store,
            clock = ExecutionClock { Instant.now() },
            scheduler = ExecutionScheduler { _, _ -> CancelHandle {} },
            transport = transport,
            protocol = protocol,
            commandFor = { intent ->
                transport.registerIntent(intent)
                sshBuilder.build(host, intent, workspace.resolve(intent.relativeWorkingDirectory).toString()).argv
            },
        )

        // 1. SUBMIT -> STATUS -> RESULT lifecycle + idempotent resubmit
        val okIntent = ExecutionIntent(
            jobId = "interop-ok-1",
            principalId = "p-1",
            idempotencyKey = "idem-ok-1",
            requestDigest = "digest-ok-1",
            surface = ExecutionSurface.REMOTE_HOST,
            hostId = host.hostId,
            configVersion = host.configVersion,
            endpoint = host.endpoint,
            port = host.port,
            workspaceId = "repo",
            relativeWorkingDirectory = "sub",
            templateId = "SCRIPT_JOB",
            arguments = listOf(scriptFile.toString(), "ok"),
            timeoutSeconds = 20L,
            createdAt = Instant.now(),
        )
        val submitted = machine.submit(okIntent)
        assertTrue(submitted.status in setOf(JobStatus.QUEUED, JobStatus.RUNNING, JobStatus.SUCCEEDED))

        val resubmitted = machine.submit(okIntent)
        assertEquals(submitted.jobId, resubmitted.jobId)

        var terminal = machine.query(okIntent.jobId)
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline && terminal?.status != JobStatus.SUCCEEDED) {
            Thread.sleep(50L)
            terminal = machine.fetchResult(okIntent.jobId)
        }
        assertEquals(JobStatus.SUCCEEDED, terminal?.status)

        // 2. CANCEL lifecycle
        val sleepIntent = okIntent.copy(
            jobId = "interop-cancel-1",
            idempotencyKey = "idem-cancel-1",
            requestDigest = "digest-cancel-1",
            arguments = listOf(scriptFile.toString(), "sleep"),
            createdAt = Instant.now(),
        )
        val sleepSubmitted = machine.submit(sleepIntent)
        assertTrue(sleepSubmitted.status in setOf(JobStatus.QUEUED, JobStatus.RUNNING))
        val cancelled = machine.cancel(sleepIntent.jobId)
        assertEquals(JobStatus.CANCELLED, cancelled?.status)

        // 3. Workspace escape rejected fail-closed by Python worker
        val escapeIntent = okIntent.copy(
            jobId = "interop-escape-1",
            idempotencyKey = "idem-escape-1",
            requestDigest = "digest-escape-1",
            relativeWorkingDirectory = "../../etc",
            createdAt = Instant.now(),
        )
        val escapeResult = machine.submit(escapeIntent)
        assertEquals(JobStatus.FAILED, escapeResult.status)
    }

    @Test
    fun resolveWorkerScriptSkipsWhenPublicBetaFlavorLacksWorker() {
        val missingRoot = tempDir.resolve("missing-worker-root").also { Files.createDirectories(it) }
        assertThrows(TestAbortedException::class.java) {
            resolveWorkerScriptOrSkip(missingRoot, isPublicBetaFlavor = true)
        }
    }

    @Test
    fun resolveWorkerScriptFailsWhenNonPublicBetaFlavorLacksWorker() {
        val missingRoot = tempDir.resolve("missing-worker-root").also { Files.createDirectories(it) }
        assertThrows(IllegalStateException::class.java) {
            resolveWorkerScriptOrSkip(missingRoot, isPublicBetaFlavor = false)
        }
    }

    internal fun resolveWorkerScriptOrSkip(startDir: Path, isPublicBetaFlavor: Boolean): Path {
        var dir = startDir.toAbsolutePath()
        repeat(6) {
            val candidate = dir.resolve("tools/mars-remote-worker/mars_remote_worker.py")
            if (Files.isRegularFile(candidate)) return candidate
            dir = dir.parent ?: return@repeat
        }
        if (isPublicBetaFlavor) {
            Assumptions.assumeTrue(
                false,
                "mars_remote_worker.py is not part of publicBeta export; skipping legacy Mars worker interop test",
            )
        }
        error("mars_remote_worker.py not found from $startDir")
    }

    private fun locateWorkerScript(): Path =
        resolveWorkerScriptOrSkip(
            Paths.get("").toAbsolutePath(),
            isPublicBetaFlavor = BuildConfig.FLAVOR == "publicBeta",
        )

    private fun escapeJson(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")
}
