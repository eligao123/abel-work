package org.mobileagent.v2.app.core

import android.content.Context
import java.io.File
import java.util.concurrent.ScheduledExecutorService
import org.mobileagent.v2.app.AndroidBiometricTokenSigner
import org.mobileagent.v2.app.AppLaunchOutcome
import org.mobileagent.v2.app.AppResolveResult
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.InstalledAppResolver
import org.mobileagent.v2.app.taskBudgetGuard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.Mode1AccessibilityService
import org.mobileagent.v2.app.order.ControlledOrderFsm
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderAuthorizationPolicy
import org.mobileagent.v2.app.order.SharedPreferencesOrderAppRegistryStore
import org.mobileagent.v2.app.terminal.WorkstationLlmClient
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceActivityBridge
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.TokenSignatureVerifier

/**
 * Thread-safe signer cache with fail-closed verification and atomic rotation.
 * The factory and verifier adapters are injected so the cache is verifiable without Android Keystore.
 */
internal class SignerCache<T : Any>(
    private val create: () -> T,
    private val rotateFactory: () -> T,
    private val attestationTier: (T) -> String,
    private val verifier: (T) -> TokenSignatureVerifier,
) {
    private val lock = Any()
    @Volatile
    private var cached: T? = null

    fun get(): T = cached ?: synchronized(lock) {
        cached ?: create().also { cached = it }
    }

    fun rotate(): T = synchronized(lock) {
        rotateFactory().also { cached = it }
    }

    fun verifyFailClosed(payload: ByteArray, signature: ByteArray): Boolean =
        runCatching { verifier(get()).verify(payload, signature) }.getOrDefault(false)

    fun verifyStrongBoxOnly(payload: ByteArray, signature: ByteArray): Boolean = runCatching {
        val active = get()
        RuntimeSecurityRules.strongBoxOnly(attestationTier(active), payload, signature, verifier(active))
    }.getOrDefault(false)
}

/** Pure security policy helpers extracted for fake verifier/clock unit tests. */
internal object RuntimeSecurityRules {
    fun createBudgetGuard(
        store: SqliteStore,
        settings: EncryptedConfigStore.CloudSettings,
        clock: Clock,
    ) = taskBudgetGuard(store, settings, clock)

    fun strongBoxOnly(
        attestationTier: String,
        payload: ByteArray,
        signature: ByteArray,
        verifier: TokenSignatureVerifier,
    ): Boolean = runCatching {
        attestationTier == "STRONGBOX" && verifier.verify(payload, signature)
    }.getOrDefault(false)
}

/**
 * Owns signing, durable action ledger, high-risk approval verification/brokering, the tool
 * runtime, workstation remote control bridge, engineering decomposition, and order FSM.
 *
 * No Android Keystore is touched until signer-backed values are actually requested.
 */
internal class RuntimeSecurityTooling(
    private val appContext: Context?,
    private val storeProvider: () -> SqliteStore,
    private val clock: Clock,
    private val orderAuditLedgerProvider: () -> OrderAuditLedger,
    private val currentAccessibilityService: () -> Mode1AccessibilityService? = { Mode1AccessibilityService.current },
    private val accessibilityConnected: () -> Boolean = { false },
    private val guiLease: GuiExecutionLease = GuiExecutionLease(EmergencyStopBus.GLOBAL),
    private val approvalVoiceActivityBridgeProvider: () -> ApprovalVoiceActivityBridge? = { null },
    private val trustedHostConfigStoreProvider: () -> org.mobileagent.v2.app.execution.TrustedHostConfigStore = {
        error("trustedHostConfigStore unavailable")
    },
    private val remoteJobStoreProvider: () -> org.mobileagent.v2.app.execution.FileRemoteJobStore = {
        error("remoteJobStore unavailable")
    },
    private val executionDeadlineExecutorProvider: () -> ScheduledExecutorService = {
        error("executionDeadlineExecutor unavailable")
    },
    private val bootstrapHomeDirProvider: () -> File = { error("bootstrap home unavailable") },
    private val workstationLlmClientProvider: () -> WorkstationLlmClient = {
        error("workstationLlmClient unavailable")
    },
    private val workstationFallbackLlmClientsProvider: () -> List<WorkstationLlmClient> = { emptyList() },
    private val activeChatSessionId: () -> String? = { null },
    private val isActivityUsable: () -> Boolean = { false },
    private val updateAssistantStream: (String, String, String) -> Unit = { _, _, _ -> },
    private val clearAssistantStream: (String, String) -> Unit = { _, _ -> },
    private val executionToolsSink: (org.mobileagent.v2.app.execution.ExecutionTools) -> Unit = {},
    private val executionToolsProvider: () -> org.mobileagent.v2.app.execution.ExecutionTools = {
        error("executionToolsInstance unavailable")
    },
    private val highRiskApprovalForegroundActivity: () -> android.app.Activity? = { null },
) {
    private val signerCache = SignerCache<AndroidBiometricTokenSigner>(
        create = { AndroidBiometricTokenSigner(appContext ?: error("appContext required")) },
        rotateFactory = { AndroidBiometricTokenSigner.rotateStrongBoxKey(appContext ?: error("appContext required")) },
        attestationTier = { it.attestationTier },
        verifier = { it.verifier },
    )

    val ledger: org.mobileagent.v2.kernel.DurableActionLedger by lazy {
        org.mobileagent.v2.kernel.DurableActionLedger(storeProvider(), clock, object : TokenSignatureVerifier {
            override fun verify(payload: ByteArray, signature: ByteArray): Boolean =
                signerCache.verifyFailClosed(payload, signature)
        })
    }
    val orderAuthorizationPolicy: OrderAuthorizationPolicy by lazy { OrderAuthorizationPolicy() }
    val taskStateStore by lazy { org.mobileagent.v2.app.tool.TaskStateStore() }
    val highRiskApprovalVerifier: org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier by lazy {
        org.mobileagent.v2.app.tool.approval.OneTimeHighRiskApprovalVerifier(
            signatureVerifier = object : TokenSignatureVerifier {
                override fun verify(payload: ByteArray, signature: ByteArray): Boolean =
                    signerCache.verifyStrongBoxOnly(payload, signature)
            },
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            nowMs = System::currentTimeMillis,
        )
    }
    val highRiskApprovalBroker: org.mobileagent.v2.app.tool.approval.HighRiskApprovalBroker by lazy {
        org.mobileagent.v2.app.tool.approval.AndroidHighRiskApprovalBroker(
            foregroundActivity = highRiskApprovalForegroundActivity,
            signerProvider = ::signer,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            approvalVoiceBridge = approvalVoiceActivityBridgeProvider(),
        )
    }
    val toolRuntime: org.mobileagent.v2.app.tool.MarsToolRuntime by lazy {
        val hostStore = trustedHostConfigStoreProvider()
        val executionStore = remoteJobStoreProvider()
        org.mobileagent.v2.app.tool.MarsToolRuntime.create(
            org.mobileagent.v2.app.tool.MarsToolPorts(
                ui = org.mobileagent.v2.app.tool.AndroidUiControlPort(
                    currentSurfaceProvider = {
                        currentAccessibilityService()?.screenObserver?.latestTargets?.surface
                    },
                    accessibilityConnected = accessibilityConnected,
                    lease = guiLease,
                    emergencyStopBus = EmergencyStopBus.GLOBAL,
                    clock = object : org.mobileagent.v2.spi.Clock {
                        override fun monotonicNanos() = android.os.SystemClock.elapsedRealtimeNanos()
                    },
                    verifier = org.mobileagent.v2.kernel.Gate2ActionVerifier(object : org.mobileagent.v2.spi.Clock {
                        override fun monotonicNanos() = android.os.SystemClock.elapsedRealtimeNanos()
                    }),
                    executeProposal = { proposal ->
                        val service = currentAccessibilityService()
                        if (service == null) org.mobileagent.v2.spi.ActionExecutionResult(false, "accessibility service is offline")
                        else org.mobileagent.v2.app.tool.Mode1ActuatorToolBridge(
                            toolRuntime.pipeline, service.inputActuator, EmergencyStopBus.GLOBAL,
                        ).execute(proposal)
                    },
                    allowedLaunchPackages = setOf("com.android.settings"),
                    isLaunchPackageAllowed = { packageName ->
                        val bus = EmergencyStopBus.GLOBAL
                        val generation = bus.dispatchGeneration()
                        if (generation == null) false else {
                            val resolver = InstalledAppResolver.forContext(appContext ?: error("appContext required"), bus, generation)
                            resolver.resolve(packageName, null) is AppResolveResult.Resolved
                        }
                    },
                    launchInstalledPackage = { packageName ->
                        val bus = EmergencyStopBus.GLOBAL
                        val generation = bus.dispatchGeneration()
                        generation != null && InstalledAppResolver.forContext(appContext ?: error("appContext required"), bus, generation)
                            .launch(packageName, null) is AppLaunchOutcome.Launched
                    },
                    isMainThread = { android.os.Looper.myLooper() == android.os.Looper.getMainLooper() },
                ),
                perception = object : org.mobileagent.v2.app.tool.PerceptionQueryPort {
                    override fun currentSurface(): org.mobileagent.v2.spi.ObservedSurface? =
                        currentAccessibilityService()?.screenObserver?.latestTargets?.surface
                    override fun accessibilityReady(): Boolean = accessibilityConnected()
                },
                externalDiag = org.mobileagent.v2.app.tool.DefaultExternalDiagPort(workspaceRoot = bootstrapHomeDirProvider()),
                taskState = taskStateStore,
                orderAuditLedger = orderAuditLedgerProvider(),
                orderOfflineReplay = org.mobileagent.v2.app.order.OrderOfflineReplay(),
                executionTools = run {
                    val hostsProvider: () -> Map<String, org.mobileagent.v2.app.execution.ApprovedHostConfig> = {
                        hostStore.currentHosts()
                    }
                    val configuredPrefix = System.getenv("PREFIX")?.takeIf { it.startsWith("/") }
                    val termuxPrefix = configuredPrefix ?: "/__termux_prefix_unconfigured__"
                    val sshExecutable = "$termuxPrefix/bin/ssh"
                    val reviewedTemplates: Map<String, org.mobileagent.v2.app.execution.TaskTemplate> = mapOf(
                        "GRADLE_BUILD" to org.mobileagent.v2.app.execution.TaskTemplate(
                            id = "GRADLE_BUILD",
                            kind = org.mobileagent.v2.app.execution.TaskTemplateKind.GRADLE_BUILD,
                            executable = "$termuxPrefix/bin/bash",
                            allowedArguments = setOf(":app:testStandardDebugUnitTest", ":core-kernel:test", ":core-spi:test", "assembleWorkstationDebug"),
                            maxRuntimeSeconds = 1800L,
                        ),
                        "SCRIPT_JOB" to org.mobileagent.v2.app.execution.TaskTemplate(
                            id = "SCRIPT_JOB",
                            kind = org.mobileagent.v2.app.execution.TaskTemplateKind.SCRIPT_JOB,
                            executable = "$termuxPrefix/bin/python3",
                            allowedArguments = setOf("tools/verify.py"),
                            maxRuntimeSeconds = 600L,
                        ),
                    )
                    val pty = org.mobileagent.v2.app.execution.TermuxPtyAdapter(
                        approvedExecutables = reviewedTemplates.values.map { it.executable }.toSet() + sshExecutable,
                    )
                    val pathInspector = org.mobileagent.v2.app.execution.WorkspacePathInspector { root, relative ->
                        val rootPath = java.nio.file.Paths.get(root).toAbsolutePath().normalize()
                        val candidate = rootPath.resolve(relative).normalize()
                        candidate.takeIf { it.startsWith(rootPath) }?.toString()
                    }
                    val policy = org.mobileagent.v2.app.execution.ExecutionPolicy(
                        emptyMap(),
                        reviewedTemplates,
                        pathInspector,
                        hostsProvider = hostsProvider,
                        allowedTemplatesForHostProvider = { hostId ->
                            hostStore.currentEntries()[hostId]?.allowedTemplateIds
                        },
                    )
                    val sshBuilder = org.mobileagent.v2.app.execution.SshTmuxCommandBuilder(termuxPrefix)
                    val remoteTransport = org.mobileagent.v2.app.execution.TermuxSshTransport(
                        pty,
                        sshBuilder,
                        hostFor = { intent -> hostsProvider()[intent.hostId] },
                        pathFor = { intent ->
                            val host = hostsProvider()[intent.hostId]
                            val root = host?.workspaceRoot(intent.workspaceId)
                            root?.let { pathInspector.resolveWithoutEscape(it, intent.relativeWorkingDirectory) }
                        },
                    )
                    val stateMachine = org.mobileagent.v2.app.execution.RemoteJobStateMachine(
                        executionStore,
                        org.mobileagent.v2.app.execution.ExecutionClock { java.time.Instant.now() },
                        org.mobileagent.v2.app.execution.ExecutionScheduler { delay, action ->
                            val future = executionDeadlineExecutorProvider().schedule(action, delay, java.util.concurrent.TimeUnit.MILLISECONDS)
                            org.mobileagent.v2.app.execution.CancelHandle { future.cancel(false) }
                        },
                        remoteTransport,
                        org.mobileagent.v2.app.execution.RemoteJobProtocol(),
                    ) { intent ->
                        remoteTransport.registerIntent(intent)
                        val host = hostsProvider()[intent.hostId]
                        val root = host?.workspaceRoot(intent.workspaceId)
                        val workingDirectory = root?.let { pathInspector.resolveWithoutEscape(it, intent.relativeWorkingDirectory) }
                        if (host == null || workingDirectory == null) emptyList()
                        else sshBuilder.build(host, intent, workingDirectory).argv
                    }
                    org.mobileagent.v2.app.execution.ExecutionTools(
                        policy,
                        stateMachine,
                        executionStore,
                        pty,
                        remoteTransport,
                        reviewedTemplates,
                        emptyMap(),
                        hostsProvider = hostsProvider,
                    ).also { tools ->
                        executionToolsSink(tools)
                        hostStore.observeChanges { tools.cancelInFlightRemoteJobs() }
                    }
                }
            ),
            highRiskApprovalVerifier = highRiskApprovalVerifier,
        )
    }

    fun createWorkstationRemoteController(
        authorizer: org.mobileagent.v2.app.execution.ui.HostMutationAuthorizer,
    ): org.mobileagent.v2.app.execution.ui.WorkstationRemoteController {
        toolRuntime
        return org.mobileagent.v2.app.execution.ui.WorkstationRemoteController(
            hostStore = trustedHostConfigStoreProvider(),
            jobStore = remoteJobStoreProvider(),
            executionTools = executionToolsProvider(),
            authorizer = authorizer,
        )
    }

    val subtaskCheckpointStore by lazy {
        org.mobileagent.v2.app.decomposer.SubtaskCheckpointStore(taskStateStore, orderAuditLedgerProvider())
    }
    val engineeringSubtaskExecutor: org.mobileagent.v2.app.decomposer.SubtaskExecutor by lazy {
        org.mobileagent.v2.app.decomposer.ToolPipelineSubtaskExecutor(
            workstationLlmClientProvider(),
            toolRuntime.pipeline.registry,
            EmergencyStopBus.GLOBAL,
            nowNanos = { clock.monotonicNanos() },
            onStreamProgress = { _, sessionId, subtaskId, effort, reasoningSnapshot, textSnapshot ->
                if (activeChatSessionId() == sessionId && isActivityUsable()) {
                    val visible = listOf(reasoningSnapshot, textSnapshot).filter { it.isNotBlank() }
                    if (visible.isNotEmpty()) {
                        val content = buildString {
                            append("工程子任务思考强度 ").append(effort.displayLabel)
                            visible.forEach { snapshot -> append("\n").append(snapshot.take(360)) }
                        }
                        updateAssistantStream("engineering-stream-$subtaskId", sessionId, content)
                    }
                }
            },
            onStreamFinished = { sessionId, subtaskId ->
                clearAssistantStream("engineering-stream-$subtaskId", sessionId)
            },
            fallbackClientsProvider = workstationFallbackLlmClientsProvider,
        )
    }
    val engineeringDecomposer: org.mobileagent.v2.app.decomposer.EngineeringDecomposerEngine by lazy {
        org.mobileagent.v2.app.decomposer.EngineeringDecomposerEngine(
            toolRuntime.pipeline,
            subtaskCheckpointStore,
            emergencyStopBus = EmergencyStopBus.GLOBAL,
            highRiskApprovalBroker = highRiskApprovalBroker,
        )
    }
    val orderFsm: ControlledOrderFsm by lazy {
        ControlledOrderFsm(
            org.mobileagent.v2.app.order.OrderAppRegistry(
                SharedPreferencesOrderAppRegistryStore(appContext ?: error("appContext required")),
            ),
            orderAuditLedgerProvider(),
            transitionAllowed = { !EmergencyStopBus.GLOBAL.isKilled() },
        )
    }
    val audit: AuditLogStore by lazy { AuditLogStore(storeProvider()) }

    fun signer(): AndroidBiometricTokenSigner = signerCache.get()

    fun rotateSigner(): AndroidBiometricTokenSigner = signerCache.rotate()

    fun budgetGuard(settings: EncryptedConfigStore.CloudSettings) =
        RuntimeSecurityRules.createBudgetGuard(storeProvider(), settings, clock)
}