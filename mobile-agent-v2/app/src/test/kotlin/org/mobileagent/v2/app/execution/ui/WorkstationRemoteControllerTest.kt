package org.mobileagent.v2.app.execution.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.execution.ApprovedHostConfig
import org.mobileagent.v2.app.execution.CancelHandle
import org.mobileagent.v2.app.execution.ExecutionClock
import org.mobileagent.v2.app.execution.ExecutionIntent
import org.mobileagent.v2.app.execution.ExecutionPolicy
import org.mobileagent.v2.app.execution.ExecutionScheduler
import org.mobileagent.v2.app.execution.ExecutionSurface
import org.mobileagent.v2.app.execution.ExecutionTools
import org.mobileagent.v2.app.execution.FileRemoteJobStore
import org.mobileagent.v2.app.execution.JobStatus
import org.mobileagent.v2.app.execution.PtyProcess
import org.mobileagent.v2.app.execution.PtyProcessFactory
import org.mobileagent.v2.app.execution.RemoteJobMessage
import org.mobileagent.v2.app.execution.RemoteJobProtocol
import org.mobileagent.v2.app.execution.RemoteJobStateMachine
import org.mobileagent.v2.app.execution.RemoteMessageType
import org.mobileagent.v2.app.execution.SshTmuxCommandBuilder
import org.mobileagent.v2.app.execution.StructuredExecutionResult
import org.mobileagent.v2.app.execution.TaskTemplate
import org.mobileagent.v2.app.execution.TaskTemplateKind
import org.mobileagent.v2.app.execution.TermuxPtyAdapter
import org.mobileagent.v2.app.execution.TermuxSshTransport
import org.mobileagent.v2.app.execution.TrustedHostConfigStore
import org.mobileagent.v2.app.execution.TrustedHostCrypto
import org.mobileagent.v2.app.execution.TrustedHostStorage
import org.mobileagent.v2.app.execution.TrustedHostStoreStatus
import org.mobileagent.v2.app.execution.WorkspacePathInspector
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class WorkstationRemoteControllerTest {
    @TempDir
    lateinit var tempDir: Path

    @Test
    fun projectsUnconfiguredReadyAndUnavailableWithZeroCredentialLeak() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val hostStore = TrustedHostConfigStore(storage, crypto)
        val jobStore = FileRemoteJobStore(tempDir.resolve("jobs-1"))
        val tools = createExecutionTools(hostStore, jobStore).first

        val controller = WorkstationRemoteController(
            hostStore = hostStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = FixedAuthorizer(true),
        )

        val unconfigured: WorkstationRemoteUiState = controller.loadState()
        assertEquals(TrustedHostStoreStatus.UNCONFIGURED, unconfigured.storeStatus)
        assertTrue(unconfigured.hosts.isEmpty())

        val secretKeyPath = "/data/data/com.termux/files/home/.ssh/id_ed25519_super_secret"
        val secretAccount = "deploy-secret-user"
        val outcomeRef: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        controller.upsertHost(
            draft = sampleDraft(
                hostId = "ws-alpha",
                account = secretAccount,
                sshKeyPath = secretKeyPath,
            ),
            onResult = { outcome: HostMutationOutcome -> outcomeRef.set(outcome) },
        )
        val applied = outcomeRef.get() as HostMutationOutcome.Applied
        assertEquals(TrustedHostStoreStatus.READY, applied.state.storeStatus)
        assertEquals(1, applied.state.hosts.size)
        val hostItem = applied.state.hosts.single()
        assertEquals("ws-alpha", hostItem.hostId)
        assertEquals(setOf("GRADLE_BUILD"), hostItem.allowedTemplateIds)
        assertFalse(hostItem.toString().contains(secretKeyPath))
        assertFalse(hostItem.toString().contains(secretAccount))
        assertFalse(applied.state.toString().contains(secretKeyPath))
        assertFalse(applied.state.toString().contains(secretAccount))

        // Corrupt storage -> UNAVAILABLE fail-closed
        val sealed = requireNotNull(storage.read())
        val tampered = sealed.copyOf().also { bytes: ByteArray ->
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        }
        val corruptStore = TrustedHostConfigStore(InMemoryHostStorage(tampered), crypto)
        val corruptController = WorkstationRemoteController(
            hostStore = corruptStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = FixedAuthorizer(true),
        )
        val unavailable: WorkstationRemoteUiState = corruptController.loadState()
        assertEquals(TrustedHostStoreStatus.UNAVAILABLE, unavailable.storeStatus)
        assertTrue(unavailable.hosts.isEmpty())

        // Confirmed clear recovers to UNCONFIGURED
        val clearOutcome: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        corruptController.clearCorruptedStore { outcome: HostMutationOutcome -> clearOutcome.set(outcome) }
        val clearedState = (clearOutcome.get() as HostMutationOutcome.Applied).state
        assertEquals(TrustedHostStoreStatus.UNCONFIGURED, clearedState.storeStatus)
        assertTrue(clearedState.hosts.isEmpty())
    }

    @Test
    fun deniedAuthorizationBlocksUpsertRemoveAndClear() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val hostStore = TrustedHostConfigStore(storage, crypto)
        val jobStore = FileRemoteJobStore(tempDir.resolve("jobs-2"))
        val tools = createExecutionTools(hostStore, jobStore).first

        val allowAuthorizer = FixedAuthorizer(true)
        val denyAuthorizer = FixedAuthorizer(false)

        val denyController = WorkstationRemoteController(
            hostStore = hostStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = denyAuthorizer,
        )
        val upsertDenied: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        denyController.upsertHost(sampleDraft()) { outcome: HostMutationOutcome -> upsertDenied.set(outcome) }
        assertTrue(upsertDenied.get() is HostMutationOutcome.Denied)
        assertEquals(TrustedHostStoreStatus.UNCONFIGURED, hostStore.loadSnapshot().status)

        // Seed host via approved controller, then verify deny blocks remove & clear
        val allowController = WorkstationRemoteController(
            hostStore = hostStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = allowAuthorizer,
        )
        val seeded: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        allowController.upsertHost(sampleDraft()) { outcome: HostMutationOutcome -> seeded.set(outcome) }
        assertTrue(seeded.get() is HostMutationOutcome.Applied)

        val removeDenied: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        denyController.removeHost("ws-alpha") { outcome: HostMutationOutcome -> removeDenied.set(outcome) }
        assertTrue(removeDenied.get() is HostMutationOutcome.Denied)
        assertTrue(hostStore.currentEntries().containsKey("ws-alpha"))

        val clearDenied: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        denyController.clearCorruptedStore { outcome: HostMutationOutcome -> clearDenied.set(outcome) }
        assertTrue(clearDenied.get() is HostMutationOutcome.Denied)
        assertEquals(TrustedHostStoreStatus.READY, hostStore.loadSnapshot().status)
    }

    @Test
    fun authorizedHostMutationIncrementsConfigVersionAndCancelsInFlightRemoteJobs() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val hostStore = TrustedHostConfigStore(storage, crypto)
        val jobStore = FileRemoteJobStore(tempDir.resolve("jobs-3"))

        val protocol = RemoteJobProtocol()
        val sshStarted = CountDownLatch(1)
        val sshDestroyed = AtomicBoolean(false)
        val cancelFramesSeen = AtomicBoolean(false)

        val pty = TermuxPtyAdapter(
            processFactory = PtyProcessFactory { argv: List<String> ->
                object : PtyProcess {
                    private val stdinBuf = ByteArrayOutputStream()
                    override val stdout: InputStream
                        get() = ByteArrayInputStream(
                            protocol.encode(
                                RemoteJobMessage(
                                    version = RemoteJobProtocol.VERSION,
                                    type = RemoteMessageType.STATUS,
                                    jobId = "job-inflight",
                                    principalId = "app-principal",
                                    idempotencyKey = "idem-inflight",
                                    requestDigest = "digest-inflight",
                                    stateVersion = 2L,
                                    status = JobStatus.CANCELLED,
                                    leaseExpiresAtEpochMillis = 0L,
                                ),
                            ),
                        )
                    override val stderr: InputStream = ByteArrayInputStream(byteArrayOf())
                    override val stdin: OutputStream = object : OutputStream() {
                        override fun write(b: Int) {
                            stdinBuf.write(b)
                        }

                        override fun close() {
                            val bytes = stdinBuf.toByteArray()
                            if (bytes.size >= 4) {
                                val decoded = runCatching {
                                    protocol.decode(bytes, "job-inflight", "app-principal")
                                }.getOrNull()
                                if (decoded?.type == RemoteMessageType.SUBMIT) {
                                    sshStarted.countDown()
                                } else if (decoded?.type == RemoteMessageType.CANCEL) {
                                    cancelFramesSeen.set(true)
                                }
                            }
                        }
                    }

                    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
                        if (argv.contains("ssh") && !cancelFramesSeen.get()) {
                            Thread.sleep(minOf(25L, unit.toMillis(timeout).coerceAtLeast(1L)))
                            return sshDestroyed.get()
                        }
                        return true
                    }

                    override fun exitValue(): Int = if (sshDestroyed.get()) 143 else 0
                    override fun destroy() {
                        sshDestroyed.set(true)
                    }

                    override fun destroyForcibly() {
                        sshDestroyed.set(true)
                    }

                    override fun close() = Unit
                }
            },
            approvedExecutables = setOf("/opt/termux/bin/bash", "/opt/termux/bin/python3", "/opt/termux/bin/ssh"),
        )

        val (tools, transport) = createExecutionTools(hostStore, jobStore, ptyOverride = pty)
        // Wire the single observer exactly as TaskRuntime does
        hostStore.observeChanges { tools.cancelInFlightRemoteJobs() }

        val controller = WorkstationRemoteController(
            hostStore = hostStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = FixedAuthorizer(true),
        )

        val firstOutcome: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        controller.upsertHost(sampleDraft(hostId = "ws-alpha")) { outcome: HostMutationOutcome -> firstOutcome.set(outcome) }
        val v1 = (firstOutcome.get() as HostMutationOutcome.Applied).state.hosts.single().configVersion
        assertEquals(1L, v1)

        // Simulate an in-flight remote job tracked in ExecutionTools
        val intent = ExecutionIntent(
            jobId = "job-inflight",
            principalId = "app-principal",
            idempotencyKey = "idem-inflight",
            requestDigest = "digest-inflight",
            surface = ExecutionSurface.REMOTE_HOST,
            hostId = "ws-alpha",
            configVersion = v1,
            endpoint = "198.51.100.10",
            port = 2222,
            workspaceId = "repo",
            relativeWorkingDirectory = "project",
            templateId = "GRADLE_BUILD",
            arguments = listOf(":app:testStandardDebugUnitTest"),
            timeoutSeconds = 120L,
            createdAt = Instant.EPOCH,
        )
        assertTrue(jobStore.saveIntent(intent))
        assertTrue(
            jobStore.saveState(
                StructuredExecutionResult(
                    jobId = intent.jobId,
                    status = JobStatus.RUNNING,
                    stateVersion = 1L,
                    summary = "running with -i /data/ssh/private_key_123",
                    updatedAt = Instant.EPOCH.plusSeconds(10),
                ),
            ),
        )
        transport.registerIntent(intent)
        val inFlightField = ExecutionTools::class.java.getDeclaredField("inFlight").apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val inFlightSet = inFlightField.get(tools) as MutableSet<String>
        inFlightSet.add("job-inflight")

        val secondOutcome: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        controller.upsertHost(
            sampleDraft(hostId = "ws-alpha", sshKeyPath = "/data/ssh/private_key_123"),
        ) { outcome: HostMutationOutcome -> secondOutcome.set(outcome) }
        val v2 = (secondOutcome.get() as HostMutationOutcome.Applied).state.hosts.single().configVersion
        assertTrue(v2 > v1)

        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline && jobStore.load("job-inflight")?.result?.status != JobStatus.CANCELLED) {
            Thread.sleep(20L)
        }
        assertEquals(JobStatus.CANCELLED, jobStore.load("job-inflight")?.result?.status)
    }

    @Test
    fun jobQueueLoadsRecentExecutionsAndManualStatusResultCancelRedactSecrets() {
        val storage = InMemoryHostStorage()
        val crypto = JvmAesGcmHostCrypto()
        val hostStore = TrustedHostConfigStore(storage, crypto)
        val jobStore = FileRemoteJobStore(tempDir.resolve("jobs-4"))

        val secretKeyPath = "/data/data/com.termux/files/home/.ssh/id_ed25519_prod"
        val secretAccount = "ci-hidden-acct"
        val protocol = RemoteJobProtocol()
        val responseQueue: ArrayDeque<RemoteJobMessage> = ArrayDeque(
            listOf(
                RemoteJobMessage(
                    version = RemoteJobProtocol.VERSION,
                    type = RemoteMessageType.STATUS,
                    jobId = "job-1",
                    principalId = "app-principal",
                    idempotencyKey = "idem-1",
                    requestDigest = "digest-1",
                    stateVersion = 2L,
                    status = JobStatus.RUNNING,
                    leaseExpiresAtEpochMillis = 0L,
                ),
                RemoteJobMessage(
                    version = RemoteJobProtocol.VERSION,
                    type = RemoteMessageType.RESULT,
                    jobId = "job-1",
                    principalId = "app-principal",
                    idempotencyKey = "idem-1",
                    requestDigest = "digest-1",
                    stateVersion = 3L,
                    status = JobStatus.SUCCEEDED,
                    leaseExpiresAtEpochMillis = 0L,
                ),
            ),
        )
        val pty = TermuxPtyAdapter(
            processFactory = PtyProcessFactory {
                val reply = responseQueue.removeFirst()
                object : PtyProcess {
                    override val stdout: InputStream = ByteArrayInputStream(protocol.encode(reply))
                    override val stderr: InputStream = ByteArrayInputStream(byteArrayOf())
                    override val stdin: OutputStream = ByteArrayOutputStream()
                    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
                    override fun exitValue(): Int = 0
                    override fun destroy() = Unit
                    override fun destroyForcibly() = Unit
                    override fun close() = Unit
                }
            },
            approvedExecutables = setOf("/opt/termux/bin/bash", "/opt/termux/bin/python3", "/opt/termux/bin/ssh"),
        )
        val (tools, _) = createExecutionTools(hostStore, jobStore, ptyOverride = pty)
        val controller = WorkstationRemoteController(
            hostStore = hostStore,
            jobStore = jobStore,
            executionTools = tools,
            authorizer = FixedAuthorizer(true),
        )

        val savedRef: AtomicReference<HostMutationOutcome?> = AtomicReference(null)
        controller.upsertHost(
            sampleDraft(hostId = "ws-alpha", account = secretAccount, sshKeyPath = secretKeyPath),
        ) { outcome: HostMutationOutcome -> savedRef.set(outcome) }
        assertTrue(savedRef.get() is HostMutationOutcome.Applied)

        val intent = ExecutionIntent(
            jobId = "job-1",
            principalId = "app-principal",
            idempotencyKey = "idem-1",
            requestDigest = "digest-1",
            surface = ExecutionSurface.REMOTE_HOST,
            hostId = "ws-alpha",
            configVersion = 1L,
            endpoint = "198.51.100.10",
            port = 2222,
            workspaceId = "repo",
            relativeWorkingDirectory = "project",
            templateId = "GRADLE_BUILD",
            arguments = listOf(":app:testStandardDebugUnitTest"),
            timeoutSeconds = 120L,
            createdAt = Instant.EPOCH,
        )
        assertTrue(jobStore.saveIntent(intent))
        assertTrue(
            jobStore.saveState(
                StructuredExecutionResult(
                    jobId = "job-1",
                    status = JobStatus.QUEUED,
                    stateVersion = 1L,
                    summary = "ssh -i $secretKeyPath $secretAccount@198.51.100.10 token=topsecret999",
                    updatedAt = Instant.EPOCH.plusSeconds(5),
                ),
            ),
        )

        val initial = controller.loadState()
        assertEquals(1, initial.jobs.size)
        val jobItem = initial.jobs.single()
        assertFalse(jobItem.diagnosticSummary.contains(secretKeyPath))
        assertFalse(jobItem.diagnosticSummary.contains(secretAccount))
        assertFalse(jobItem.diagnosticSummary.contains("topsecret999"))
        assertTrue(jobItem.diagnosticSummary.contains("[REDACTED_CREDENTIAL]"))

        val refreshed = controller.refreshJobStatus("job-1") as RemoteJobActionOutcome.Completed
        assertEquals(JobStatus.RUNNING, refreshed.state.jobs.single().status)

        val fetched = controller.fetchJobResult("job-1") as RemoteJobActionOutcome.Completed
        assertEquals(JobStatus.SUCCEEDED, fetched.state.jobs.single().status)
        assertFalse(fetched.state.jobs.single().canCancel)

        // Corrupt job file fails closed cleanly without throwing uncaught exceptions
        Files.write(tempDir.resolve("jobs-4").resolve("corrupt.job"), byteArrayOf(1, 2, 3))
        val corruptState = controller.loadState()
        assertTrue(corruptState.jobStoreCorrupt)
        assertTrue(corruptState.jobs.isEmpty())
    }

    private fun createExecutionTools(
        hostStore: TrustedHostConfigStore,
        jobStore: FileRemoteJobStore,
        ptyOverride: TermuxPtyAdapter? = null,
    ): Pair<ExecutionTools, TermuxSshTransport> {
        val hostsProvider: () -> Map<String, ApprovedHostConfig> = { hostStore.currentHosts() }
        val templates = mapOf(
            "GRADLE_BUILD" to TaskTemplate(
                id = "GRADLE_BUILD",
                kind = TaskTemplateKind.GRADLE_BUILD,
                executable = "/opt/termux/bin/bash",
                allowedArguments = setOf(":app:testStandardDebugUnitTest"),
                maxRuntimeSeconds = 1800L,
            ),
            "SCRIPT_JOB" to TaskTemplate(
                id = "SCRIPT_JOB",
                kind = TaskTemplateKind.SCRIPT_JOB,
                executable = "/opt/termux/bin/python3",
                allowedArguments = setOf("tools/verify.py"),
                maxRuntimeSeconds = 600L,
            ),
        )
        val pty = ptyOverride ?: TermuxPtyAdapter(
            processFactory = PtyProcessFactory {
                object : PtyProcess {
                    override val stdout: InputStream = ByteArrayInputStream(byteArrayOf())
                    override val stderr: InputStream = ByteArrayInputStream(byteArrayOf())
                    override val stdin: OutputStream = ByteArrayOutputStream()
                    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = true
                    override fun exitValue(): Int = 0
                    override fun destroy() = Unit
                    override fun destroyForcibly() = Unit
                    override fun close() = Unit
                }
            },
            approvedExecutables = setOf("/opt/termux/bin/bash", "/opt/termux/bin/python3", "/opt/termux/bin/ssh"),
        )
        val pathInspector = WorkspacePathInspector { root: String, relative: String ->
            val rootPath = Path.of(root).toAbsolutePath().normalize()
            val candidate = rootPath.resolve(relative).normalize()
            candidate.takeIf { it.startsWith(rootPath) }?.toString()
        }
        val policy = ExecutionPolicy(
            hosts = emptyMap(),
            templates = templates,
            pathInspector = pathInspector,
            hostsProvider = hostsProvider,
            allowedTemplatesForHostProvider = { hostId: String -> hostStore.currentEntries()[hostId]?.allowedTemplateIds },
        )
        val builder = SshTmuxCommandBuilder("/opt/termux")
        val transport = TermuxSshTransport(
            pty = pty,
            builder = builder,
            hostFor = { intent: ExecutionIntent -> hostsProvider()[intent.hostId] },
            pathFor = { intent: ExecutionIntent ->
                val host = hostsProvider()[intent.hostId]
                val root = host?.workspaceRoot(intent.workspaceId)
                root?.let { pathInspector.resolveWithoutEscape(it, intent.relativeWorkingDirectory) }
            },
        )
        val stateMachine = RemoteJobStateMachine(
            store = jobStore,
            clock = ExecutionClock { Instant.EPOCH.plusSeconds(100) },
            scheduler = ExecutionScheduler { _, _ -> CancelHandle {} },
            transport = transport,
            protocol = RemoteJobProtocol(),
        ) { intent: ExecutionIntent ->
            transport.registerIntent(intent)
            val host = hostsProvider()[intent.hostId] ?: return@RemoteJobStateMachine emptyList()
            val root = host.workspaceRoot(intent.workspaceId) ?: return@RemoteJobStateMachine emptyList()
            val cwd = pathInspector.resolveWithoutEscape(root, intent.relativeWorkingDirectory)
                ?: return@RemoteJobStateMachine emptyList()
            builder.build(host, intent, cwd).argv
        }
        val tools = ExecutionTools(
            policy = policy,
            stateMachine = stateMachine,
            store = jobStore,
            pty = pty,
            transport = transport,
            templates = templates,
            hosts = emptyMap(),
            emergencyStopBus = EmergencyStopBus(),
            hostsProvider = hostsProvider,
        )
        return tools to transport
    }

    private fun sampleDraft(
        hostId: String = "ws-alpha",
        account: String = "builder",
        sshKeyPath: String = "/data/data/com.termux/files/home/.ssh/id_ed25519",
    ): HostDraftInput = HostDraftInput(
        hostId = hostId,
        endpoint = "198.51.100.10",
        port = "2222",
        account = account,
        hostKeyPin = "SHA256:testpin123456",
        workspaceId = "repo",
        workspaceRoot = "/srv/work/mars",
        maxTimeoutSeconds = "1800",
        sshKeyPath = sshKeyPath,
        allowedTemplateIds = setOf("GRADLE_BUILD"),
    )

    private class FixedAuthorizer(private val decision: Boolean) : HostMutationAuthorizer {
        override fun authorize(actionTitle: String, onDecision: (Boolean) -> Unit) = onDecision(decision)
    }

    private class InMemoryHostStorage(initial: ByteArray? = null) : TrustedHostStorage {
        private var data: ByteArray? = initial?.copyOf()

        override fun read(): ByteArray? = data?.copyOf()

        override fun write(bytes: ByteArray) {
            data = bytes.copyOf()
        }

        override fun delete() {
            data = null
        }
    }

    private class JvmAesGcmHostCrypto : TrustedHostCrypto {
        private val keys = mutableMapOf<String, SecretKey>()
        private val random = SecureRandom()

        override fun encrypt(alias: String, plaintext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys.getOrPut(alias) {
                KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            }
            val iv = ByteArray(12).also(random::nextBytes)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return iv + cipher.doFinal(plaintext)
        }

        override fun decrypt(alias: String, ciphertext: ByteArray, aad: ByteArray): ByteArray {
            val key = keys[alias] ?: throw IllegalStateException("missing key")
            val iv = ciphertext.copyOfRange(0, 12)
            val body = ciphertext.copyOfRange(12, ciphertext.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(body)
        }

        override fun deleteKey(alias: String) {
            keys.remove(alias)
        }
    }
}
