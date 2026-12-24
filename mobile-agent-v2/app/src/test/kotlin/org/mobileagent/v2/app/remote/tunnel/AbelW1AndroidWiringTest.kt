package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.shouldRouteComposerPlanToHost
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.nio.file.Files
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

private val W1_HOST_ID = "9f".repeat(32)
private val W1_CLIENT_ID = "7e".repeat(32)
private const val W1_FINGERPRINT = "a1b2c3d4"
private val W1_PAIR_TOKEN = "abcdef0123456789".repeat(4)
private const val W1_NOW_MS = 1_800_000_000_000L

private fun w1Capabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0-s2",
    os = "linux",
    arch = "x86_64",
    supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
)

private fun w1TicketJson(
    nowMs: Long = W1_NOW_MS,
    expiresAtMs: Long = nowMs + 120_000L,
): String = StrictJsonCodec.encode(
    linkedMapOf(
        "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
        "host_node_id" to W1_HOST_ID,
        "addr" to "127.0.0.1:4000",
        "pair_token" to W1_PAIR_TOKEN,
        "fingerprint" to W1_FINGERPRINT,
        "expires_at" to Instant.ofEpochMilli(expiresAtMs).toString(),
        "ttl_secs" to 120L,
    ),
)

private fun w1Artifact(
    planId: String = "plan-w1-1",
    expiresAtMs: Long = W1_NOW_MS + 600_000L,
    privacyMode: PlanPrivacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
): FrozenPlanArtifact = FrozenPlanArtifact(
    planId = planId,
    sessionId = "sess-w1-1",
    goal = "重构仓库代码并补充单测",
    workspaceRev = "rev-w1",
    packSha256 = "a".repeat(64),
    artifactSha256 = "b".repeat(64),
    approvalId = "appr-w1-1",
    nonce = "nonce-w1-1",
    expiresAtMs = expiresAtMs,
    ledgerSeqId = 42L,
    privacyMode = privacyMode,
    dataEgressScope = "cloud_byok",
    quorumDegraded = false,
    degradationReason = null,
    activeSeats = listOf("Architect", "RedTeam"),
    excludedCloudSeats = emptyList(),
    planSteps = listOf(
        HostPlanStep(
            stepId = "step-1",
            title = "更新 README",
            rationale = "grounded in evidence",
            touchedFiles = listOf("README.md"),
        ),
    ),
    touchedFiles = listOf("README.md"),
    risksAndObjections = listOf(HostPlanRisk("Architect", "medium", "verify before execution")),
    preservedDissent = listOf("保留分歧：先补测试"),
    unresolvedCaveats = listOf("未解缺口：性能回归"),
    createdMs = W1_NOW_MS - 1_000L,
)

private fun w1PlanEvent(
    planId: String = "plan-w1-1",
    sequence: Long,
    stage: PlanStage,
    privacyMode: PlanPrivacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
    artifact: FrozenPlanArtifact? = null,
    errorCode: String? = null,
): HostPlanStreamEvent = HostPlanStreamEvent(
    planId = planId,
    sequence = sequence,
    stage = stage,
    hop = if (stage == PlanStage.FROZEN) 1 else 0,
    privacyMode = privacyMode,
    quorumDegraded = false,
    seats = listOf(
        HostPlanSeatProgress(
            role = "Architect",
            modelId = "mock-model",
            status = if (stage == PlanStage.FROZEN) PlanSeatStatus.DONE else PlanSeatStatus.RUNNING,
            elapsedMs = if (stage == PlanStage.FROZEN) 450L else 120L,
        ),
    ),
    detail = "stage=${stage.wire}",
    packSha256 = artifact?.packSha256 ?: "a".repeat(64),
    workspaceRev = artifact?.workspaceRev ?: "rev-w1",
    frozenArtifact = artifact,
    errorCode = errorCode,
)

private class W1FakeTransport : AbelTunnelTransport {
    val pairRequests = CopyOnWriteArrayList<AbelPairRequest>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    val openRequests = CopyOnWriteArrayList<AbelRpcRequest>()
    val closedHandles = CopyOnWriteArrayList<Long>()
    val pollEvents = ConcurrentLinkedQueue<AbelStreamPollEvent>()
    @Volatile var nextHandle: Long = 88L

    @Volatile
    var onPair: (AbelPairRequest) -> AbelPairingResult = {
        AbelPairingResult.success(W1_HOST_ID, W1_CLIENT_ID, w1Capabilities())
    }

    @Volatile
    var onCall: (AbelRpcRequest) -> AbelRpcResponse = { request ->
        AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
    }

    override fun connect(endpoint: AbelTunnelEndpoint) = Unit

    override fun pair(request: AbelPairRequest): AbelPairingResult {
        pairRequests += request
        return onPair(request)
    }

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        return onCall(request)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected estop")

    override fun close() = Unit

    override fun openStream(request: AbelRpcRequest): AbelStreamOpenResult {
        openRequests += request
        return AbelStreamOpenResult.Opened(nextHandle)
    }

    override fun pollStream(streamHandle: Long, timeoutMs: Long): AbelStreamPollEvent =
        pollEvents.poll() ?: AbelStreamPollEvent.Timeout

    override fun closeStream(streamHandle: Long) {
        closedHandles += streamHandle
    }
}

private class JcaTestApprovalSigner : ApprovalSignatureProvider {
    private val keyPair = KeyPairGenerator.getInstance("EC").apply {
        initialize(ECGenParameterSpec("secp256r1"))
    }.generateKeyPair()
    val spkiB64: String = Base64.getEncoder().encodeToString(keyPair.public.encoded)
    val signedPayloads = CopyOnWriteArrayList<ByteArray>()

    override fun sign(payload: ByteArray): SignedApprovalTicket {
        signedPayloads += payload.copyOf()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(keyPair.private)
            update(payload)
            sign()
        }
        return SignedApprovalTicket(
            signatureDerBase64 = Base64.getEncoder().encodeToString(signature),
            pubkeySpkiBase64 = spkiB64,
            isStrongBoxBacked = false,
        )
    }

    fun approvalPayloads(): List<ByteArray> = signedPayloads.filter {
        String(it, Charsets.UTF_8).startsWith(APPROVAL_CANONICAL_PREFIX + "\n")
    }

    fun verify(payload: ByteArray, signatureDerBase64: String): Boolean {
        val publicKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64)),
        )
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(publicKey)
            update(payload)
            verify(Base64.getDecoder().decode(signatureDerBase64))
        }
    }
}

private class W1ControllerFixture : AutoCloseable {
    val root: File = Files.createTempDirectory("abel-w1-android-").toFile()
    val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
    val now = AtomicLong(W1_NOW_MS)
    val transport = W1FakeTransport()
    val signer = JcaTestApprovalSigner()
    val diagnostics = CopyOnWriteArrayList<String>()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-w1-controller-test").apply { isDaemon = true }
    }
    val controller: AbelWorkTunnelController = AbelWorkTunnelController(
        pairedHostStore = PairedHostStore.inDirectory(stateDir),
        transport = transport,
        nowMs = { now.get() },
        delayMs = { },
        developerMode = { false },
        executor = executor,
        dispatch = { block -> block() },
        nativeBackendProbe = { true },
        deviceLabelDefault = "Abel Android",
        diagnosticSink = { diagnostics += it },
        approvalSigner = signer,
    )

    override fun close() {
        controller.close()
        executor.shutdownNow()
        root.deleteRecursively()
    }
}

private fun awaitTunnelState(
    controller: AbelWorkTunnelController,
    description: String,
    predicate: (AbelWorkTunnelUiState) -> Boolean,
): AbelWorkTunnelUiState {
    controller.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val ref = AtomicReference<AbelWorkTunnelUiState?>()
    val listener: (AbelWorkTunnelUiState) -> Unit = { state ->
        if (predicate(state)) {
            ref.set(state)
            latch.countDown()
        }
    }
    controller.addListener(listener)
    try {
        controller.state.takeIf(predicate)?.let { return it }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for $description; state=${controller.state}")
        return ref.get() ?: controller.state
    } finally {
        controller.removeListener(listener)
    }
}

private fun awaitPlanState(
    controller: AbelWorkTunnelController,
    description: String,
    predicate: (HostPlanProgressUiState) -> Boolean,
): HostPlanProgressUiState {
    controller.hostPlanState.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val ref = AtomicReference<HostPlanProgressUiState?>()
    val listener: (HostPlanProgressUiState) -> Unit = { state ->
        if (predicate(state)) {
            ref.set(state)
            latch.countDown()
        }
    }
    controller.addHostPlanListener(listener)
    try {
        controller.hostPlanState.takeIf(predicate)?.let { return it }
        assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for $description; state=${controller.hostPlanState}")
        return ref.get() ?: controller.hostPlanState
    } finally {
        controller.removeHostPlanListener(listener)
    }
}

private fun waitUntil(description: String, predicate: () -> Boolean) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (System.nanoTime() < deadline) {
        if (predicate()) return
        Thread.sleep(10)
    }
    assertTrue(predicate(), "timed out waiting for $description")
}


private fun w1Ok(requestId: String, payload: Map<String, Any?>): AbelRpcResponse =
    AbelRpcResponse.ok(
        requestId,
        StrictJsonCodec().parseObject(StrictJsonCodec.encode(payload)),
    )

private fun w1EventFrame(event: HostPlanStreamEvent): AbelStreamPollEvent.Frame =
    AbelStreamPollEvent.Frame(JobTailResult.parse(event.toJson()))

private fun w1RawFrame(raw: Map<String, Any?>): AbelStreamPollEvent.Frame =
    AbelStreamPollEvent.Frame(JobTailResult.parse(StrictJsonCodec.encode(raw)))

class AbelW1AndroidWiringTest {
    @Test
    fun `pair request serialization carries optional strongbox pubkey and omits it when absent`() {
        val without = AbelPairRequest(
            protocolVersion = AbelTunnelProtocol.PROTOCOL_VERSION,
            pairToken = W1_PAIR_TOKEN,
            deviceLabel = "手机",
        )
        val jsonWithout = without.toJson()
        val parsedWithout = StrictJsonCodec().parseObject(jsonWithout)
        assertFalse(parsedWithout.containsKey("strongbox_pubkey_spki_b64"))
        assertFalse(jsonWithout.contains("strongbox_pubkey_spki_b64"))
        assertNull(AbelPairRequest.parse(jsonWithout).strongboxPubkeySpkiB64)

        val with = AbelPairRequest(
            protocolVersion = AbelTunnelProtocol.PROTOCOL_VERSION,
            pairToken = W1_PAIR_TOKEN,
            deviceLabel = "手机",
            strongboxPubkeySpkiB64 = "  MDEyMzQ1Njc4OQ==  ",
        )
        val jsonWith = with.toJson()
        val parsedWith = StrictJsonCodec().parseObject(jsonWith)
        assertEquals("MDEyMzQ1Njc4OQ==", parsedWith["strongbox_pubkey_spki_b64"])
        assertEquals("MDEyMzQ1Njc4OQ==", AbelPairRequest.parse(jsonWith).strongboxPubkeySpkiB64)
        assertFalse(with.toString().contains("MDEyMzQ1Njc4OQ=="))
        assertTrue(with.toString().contains("strongboxPubkeyPresent=true"))
    }

    @Test
    fun `tunnel client roundtrips planStart planSubscribe planApprove and approval wrappers`() {
        val root = Files.createTempDirectory("abel-w1-client-").toFile()
        try {
            val store = PairedHostStore.inDirectory(File(root, "state").apply { mkdirs() })
            store.recordPairedHost(
                hostNodeId = W1_HOST_ID,
                displayLabel = "书房主机",
                fingerprint = W1_FINGERPRINT,
                pairedAtEpochMs = W1_NOW_MS,
                capabilities = w1Capabilities(),
            )
            val transport = W1FakeTransport()
            val client = AbelTunnelClient(
                transport = transport,
                pairedHostStore = store,
                nowMs = { W1_NOW_MS },
                delayMs = { },
                developerMode = { false },
                maxRetries = 0,
            )
            client.connectPairedHost(W1_HOST_ID)
            try {
                val artifact = w1Artifact("plan-c1")
                transport.onCall = { request ->
                    when (request.toolId) {
                        AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                            request.requestId,
                            mapOf(
                                "plan_id" to "plan-c1",
                                "session_id" to "sess-c1",
                                "workspace_rev" to "rev-w1",
                                "state" to "SCOUTING",
                            ),
                        )
                        AbelTunnelProtocol.TOOL_PLAN_APPROVE -> w1Ok(
                            request.requestId,
                            mapOf(
                                "plan_id" to "plan-c1",
                                "approval_id" to "appr-w1-1",
                                "state" to "EXECUTING",
                                "ledger_seq_id" to 42L,
                            ),
                        )
                        AbelTunnelProtocol.TOOL_APPROVAL_DECIDE -> w1Ok(
                            request.requestId,
                            mapOf(
                                "approval_id" to "appr-c1",
                                "state" to "EXECUTING",
                                "ledger_seq_id" to 9L,
                            ),
                        )
                        else -> AbelRpcResponse.error(
                            request.requestId,
                            AbelTunnelErrors.TOOL_NOT_FOUND,
                        )
                    }
                }
                val started = client.planStart(
                    HostPlanStartRequest(goal = "重构仓库代码并补充单测", mode = "standard"),
                )
                assertEquals("plan-c1", started.planId)
                assertEquals("sess-c1", started.sessionId)
                assertEquals("rev-w1", started.workspaceRev)
                assertEquals("SCOUTING", started.state)
                val startCall = transport.callRequests.single()
                assertEquals(AbelTunnelProtocol.TOOL_PLAN_START, startCall.toolId)
                assertEquals(EffectTier.GATED, startCall.effectTier)
                assertNull(startCall.previewToken)
                assertEquals("重构仓库代码并补充单测", startCall.args["goal"])

                val polled = listOf(
                    w1EventFrame(
                        w1PlanEvent(
                            planId = "plan-c1",
                            sequence = 1L,
                            stage = PlanStage.SCOUTING,
                        ),
                    ),
                    w1EventFrame(
                        w1PlanEvent(
                            planId = "plan-c1",
                            sequence = 2L,
                            stage = PlanStage.FROZEN,
                            artifact = artifact,
                        ),
                    ),
                )
                transport.pollEvents.addAll(polled)
                val observed = mutableListOf<HostPlanStreamEvent>()
                val terminal = client.planSubscribe(
                    planId = "plan-c1",
                    onEvent = { observed += it },
                    isCancelled = { false },
                )
                assertTrue(terminal)
                assertEquals(listOf(PlanStage.SCOUTING, PlanStage.FROZEN), observed.map { it.stage })
                assertEquals("plan-c1", observed.last().frozenArtifact?.planId)
                assertEquals("README.md", observed.last().frozenArtifact?.touchedFiles?.single())
                val subscribeOpen = transport.openRequests.single()
                assertEquals(AbelTunnelProtocol.TOOL_PLAN_SUBSCRIBE, subscribeOpen.toolId)
                assertEquals(EffectTier.READ_ONLY, subscribeOpen.effectTier)
                assertEquals("plan-c1", subscribeOpen.args["plan_id"])
                assertTrue(transport.closedHandles.contains(88L))
                assertTrue(transport.callRequests.none { it.toolId == AbelTunnelProtocol.TOOL_PLAN_SUBSCRIBE })

                val approved = client.planApprove(
                    HostPlanApproveRequest(
                        planId = "plan-c1",
                        approvalId = "appr-w1-1",
                        decision = "approve",
                        nonce = "nonce-w1-1",
                        expiresAtMs = W1_NOW_MS + 600_000L,
                        signatureDerB64 = "AAAA",
                        pubkeySpkiB64 = "MDEyMzQ1Njc4OQ==",
                        isStrongBoxBacked = false,
                    ),
                )
                assertEquals("EXECUTING", approved.state)
                assertEquals(42L, approved.ledgerSeqId)
                val approveCall = transport.callRequests.last()
                assertEquals(AbelTunnelProtocol.TOOL_PLAN_APPROVE, approveCall.toolId)
                assertEquals(EffectTier.GATED, approveCall.effectTier)
                assertNull(approveCall.previewToken)
                assertEquals("approve", approveCall.args["decision"])
                assertEquals("plan-c1", approveCall.args["plan_id"])

                val pendingRaw = mapOf(
                    "event" to AbelTunnelProtocol.EVENT_APPROVAL_PENDING,
                    "approval_id" to "appr-c1",
                    "session_id" to "sess-c1",
                    "backend_kind" to "sandbox",
                    "tool_name" to "job.start",
                    "summary" to "测试审批",
                    "intent_hash" to "c".repeat(64),
                    "workspace_base_rev" to "rev-w1",
                    "data_egress_scope" to "cloud_byok",
                    "nonce" to "nonce-c1",
                    "expires_at_ms" to W1_NOW_MS + 60_000L,
                    "ledger_seq_id" to 9L,
                )
                val resolvedRaw = mapOf(
                    "event" to AbelTunnelProtocol.EVENT_APPROVAL_RESOLVED,
                    "approval_id" to "appr-c1",
                    "state" to "EXECUTING",
                    "updated_ms" to W1_NOW_MS + 1_000L,
                )
                transport.nextHandle = 89L
                transport.pollEvents.addAll(
                    listOf(w1RawFrame(pendingRaw), w1RawFrame(resolvedRaw)),
                )
                val approvalEvents = mutableListOf<HostApprovalStreamEvent>()
                val stopped = client.approvalSubscribe(
                    onEvent = { approvalEvents += it },
                    approvalId = "appr-c1",
                    isCancelled = { approvalEvents.size >= 2 },
                )
                assertFalse(stopped)
                assertEquals(2, approvalEvents.size)
                assertTrue(approvalEvents[0] is HostApprovalStreamEvent.Pending)
                assertTrue(approvalEvents[1] is HostApprovalStreamEvent.Resolved)
                assertEquals(
                    AbelTunnelProtocol.TOOL_APPROVAL_SUBSCRIBE,
                    transport.openRequests.last().toolId,
                )
                assertTrue(transport.closedHandles.contains(89L))

                val decided = client.approvalDecide(
                    HostApprovalDecideRequest(
                        approvalId = "appr-c1",
                        decision = "approve",
                        nonce = "nonce-c1",
                        expiresAtMs = W1_NOW_MS + 60_000L,
                        signatureDerB64 = "AAAA",
                        pubkeySpkiB64 = "MDEyMzQ1Njc4OQ==",
                        isStrongBoxBacked = false,
                    ),
                )
                assertEquals("EXECUTING", decided.state)
                assertEquals(9L, decided.ledgerSeqId)
                val decideCall = transport.callRequests.last()
                assertEquals(AbelTunnelProtocol.TOOL_APPROVAL_DECIDE, decideCall.toolId)
                assertEquals(EffectTier.GATED, decideCall.effectTier)
                assertNull(decideCall.previewToken)
            } finally {
                client.close()
            }
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `controller reports strongbox pubkey on pair and signs approved frozen plan`() {
        val fixture = W1ControllerFixture()
        try {
            assertTrue(fixture.controller.pairWithTicketJson(w1TicketJson(), "测试手机"))
            awaitTunnelState(fixture.controller, "paired host") { state ->
                state.pairedHosts.size == 1 && state.busyAction == AbelWorkTunnelBusyAction.IDLE
            }
            val pairRequest = fixture.transport.pairRequests.single()
            assertEquals(fixture.signer.spkiB64, pairRequest.strongboxPubkeySpkiB64)
            assertTrue(fixture.controller.hasPairedHostForPlanning())

            val artifact = w1Artifact()
            fixture.transport.onCall = { request ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                        request.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "session_id" to artifact.sessionId,
                            "workspace_rev" to artifact.workspaceRev,
                            "state" to "SCOUTING",
                        ),
                    )
                    AbelTunnelProtocol.TOOL_PLAN_APPROVE -> w1Ok(
                        request.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "approval_id" to artifact.approvalId,
                            "state" to "EXECUTING",
                            "ledger_seq_id" to artifact.ledgerSeqId,
                        ),
                    )
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
                }
            }
            fixture.transport.pollEvents.addAll(
                listOf(
                    w1EventFrame(w1PlanEvent(sequence = 1L, stage = PlanStage.SCOUTING)),
                    w1EventFrame(
                        w1PlanEvent(
                            sequence = 2L,
                            stage = PlanStage.FROZEN,
                            artifact = artifact,
                        ),
                    ),
                ),
            )
            assertTrue(fixture.controller.startHostPlan("重构仓库代码并补充单测", "standard", false))
            val frozen = awaitPlanState(fixture.controller, "frozen plan state") { state ->
                state.stage == PlanStage.FROZEN && state.frozenArtifact != null
            }
            assertTrue(fixture.controller.hostPlanVisible)
            assertEquals(artifact.planId, frozen.planId)
            assertEquals(2L, frozen.lastSequence)
            assertEquals(PlanPrivacyMode.CLOUD_MULTI_SEAT, frozen.privacyMode)
            assertEquals(artifact, frozen.frozenArtifact)
            assertEquals("stage=FROZEN", frozen.detail)
            waitUntil("plan.stream closed") { fixture.transport.closedHandles.contains(88L) }

            val signingBefore = fixture.signer.approvalPayloads().size
            assertTrue(fixture.controller.decideHostPlan("approve"))
            waitUntil("plan.approve request") {
                fixture.transport.callRequests.any { it.toolId == AbelTunnelProtocol.TOOL_PLAN_APPROVE }
            }
            awaitPlanState(fixture.controller, "approved detail") { state ->
                state.detail == "计划已批准，正在交由电脑执行。"
            }
            val approveCall = fixture.transport.callRequests.first {
                it.toolId == AbelTunnelProtocol.TOOL_PLAN_APPROVE
            }
            assertEquals(EffectTier.GATED, approveCall.effectTier)
            assertNull(approveCall.previewToken)
            val parsed = HostPlanApproveRequest.parse(StrictJsonCodec.encode(approveCall.args))
            assertEquals(artifact.planId, parsed.planId)
            assertEquals(artifact.approvalId, parsed.approvalId)
            assertEquals("approve", parsed.decision)
            assertEquals(artifact.nonce, parsed.nonce)
            assertEquals(artifact.expiresAtMs, parsed.expiresAtMs)
            assertEquals(fixture.signer.spkiB64, parsed.pubkeySpkiB64)
            assertEquals(false, parsed.isStrongBoxBacked)
            assertEquals(signingBefore + 1, fixture.signer.approvalPayloads().size)
            val canonical = AbelApprovalSigner.buildCanonicalApprovalPayload(
                approvalId = artifact.approvalId,
                intentHash = computePlanIntentHash(artifact),
                workspaceBaseRev = artifact.workspaceRev,
                dataEgressScope = artifact.dataEgressScope,
                nonce = artifact.nonce,
                expiresAtMs = artifact.expiresAtMs,
                ledgerSeqId = artifact.ledgerSeqId,
                decision = "approve",
            )
            assertTrue(fixture.signer.verify(canonical, parsed.signatureDerB64))
            assertFalse(fixture.signer.verify("tampered".toByteArray(), parsed.signatureDerB64))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `controller blocks approval signing in LOCAL_BLOCKED_NO_BACKEND state`() {
        // Fixture constructs the controller with a pre-existing paired host.
        val fixture = W1ControllerFixtureWithPreloadedHost()
        try {
            fixture.transport.onCall = { request ->
                when (request.toolId) {
                    AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                        request.requestId,
                        mapOf(
                            "plan_id" to "plan-blocked-1",
                            "session_id" to "sess-blocked-1",
                            "workspace_rev" to "rev-w1",
                            "state" to "SCOUTING",
                        ),
                    )
                    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
                }
            }
            fixture.transport.pollEvents += w1EventFrame(
                w1PlanEvent(
                    planId = "plan-blocked-1",
                    sequence = 1L,
                    stage = PlanStage.BLOCKED,
                    privacyMode = PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND,
                    artifact = null,
                    errorCode = "ABEL_LOCAL_BACKEND_UNAVAILABLE",
                ),
            )
            assertTrue(fixture.controller.startHostPlan("本地保密仓库重构", "standard", true))
            val blocked = awaitPlanState(fixture.controller, "blocked plan") {
                it.stage == PlanStage.BLOCKED
            }
            assertEquals(PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND, blocked.privacyMode)
            assertEquals("ABEL_LOCAL_BACKEND_UNAVAILABLE", blocked.errorCode)
            assertNull(blocked.frozenArtifact)
            val before = fixture.signer.approvalPayloads().size
            assertFalse(fixture.controller.decideHostPlan("approve"))
            assertFalse(fixture.controller.decideHostPlan("deny"))
            Thread.sleep(120)
            assertEquals(before, fixture.signer.approvalPayloads().size)
            assertTrue(fixture.transport.callRequests.none {
                it.toolId == AbelTunnelProtocol.TOOL_PLAN_APPROVE
            })
            val card = buildHostPlanCardModel(blocked)
            assertEquals(HostPlanCardStatus.BLOCKED, card.status)
            assertFalse(card.canApprove)
            assertTrue(card.actions.none { it.kind == HostPlanActionKind.APPROVE_PLAN })
            assertTrue(card.actions.any { it.kind == HostPlanActionKind.RETRY_WITH_LOCAL_MODEL })
            assertTrue(card.actions.any { it.kind == HostPlanActionKind.START_CLEAN_SESSION })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `composer plan routing uses host only for paired code goals with callback`() {
        assertTrue(shouldRouteComposerPlanToHost("重构仓库的 Kotlin 模块并补单测", true, true))
        assertTrue(shouldRouteComposerPlanToHost("Plan the Rust worktree refactor and PR", true, true))
        assertFalse(shouldRouteComposerPlanToHost("重构仓库的 Kotlin 模块并补单测", false, true))
        assertFalse(shouldRouteComposerPlanToHost("重构仓库的 Kotlin 模块并补单测", true, false))
        assertFalse(shouldRouteComposerPlanToHost("提醒我明天下午买牛奶并查一下价格", true, true))
        assertFalse(shouldRouteComposerPlanToHost("帮我整理明天的日程和闹钟", true, true))

        val source = appSource("ChatComposerController.kt")
        assertTrue(source.contains("shouldRouteComposerPlanToHost("))
        assertTrue(source.contains("val hostPlanCallback = onHostPlanRequested"))
        assertTrue(source.contains("hostPlanCallback(engineeringGoal)"))
        assertTrue(
            source.indexOf("hostPlanCallback(engineeringGoal)") <
                source.indexOf("engineeringGoal != null -> startEngineeringTask(engineeringGoal, submittedSession)"),
            "host /plan dispatch must happen before the local EngineeringDecomposer branch",
        )
    }

    @Test
    fun `MainActivity is a thin host plan glue layer`() {
        val source = appSource("MainActivity.kt")
        assertTrue(source.contains("AbelHostPlanCardView"))
        val jobCardIndex = source.indexOf("abelChatHostJobCardView = AbelChatHostJobCardView")
        val planCardIndex = source.indexOf("abelHostPlanCardView = AbelHostPlanCardView")
        assertTrue(jobCardIndex >= 0 && planCardIndex > jobCardIndex, "plan card must mount near job card")
        assertTrue(source.contains("abelHostPlanListener"))
        assertTrue(source.contains("hasPairedHostProvider = { abelWorkTunnelController?.hasPairedHostForPlanning() == true }"))
        assertTrue(source.contains("onHostPlanRequested = { goal -> ensureAbelWorkTunnelController().startHostPlan(goal) }"))
        assertTrue(source.contains("override fun onApprovePlan(artifact: FrozenPlanArtifact) { abelWorkTunnelController?.decideHostPlan(\"approve\") }"))
        assertTrue(source.contains("override fun onDenyPlan(artifact: FrozenPlanArtifact) { abelWorkTunnelController?.decideHostPlan(\"deny\") }"))
        assertTrue(source.contains("abelWorkTunnelController?.cancelHostPlan()"))
        assertTrue(source.contains("ensureAbelWorkTunnelController().retryLocalHostPlan()"))
        assertTrue(source.contains("ensureAbelWorkTunnelController().startCleanHostPlan()"))
        assertTrue(source.contains("abelWorkTunnelController?.dismissHostPlan()"))
        assertTrue(source.contains("tunnelController.removeHostPlanListener(abelHostPlanListener)"))
        assertFalse(source.contains("buildHostPlanCardModel"))
        assertFalse(source.contains("reduceHostPlanProgress"))
        assertFalse(source.contains("openStream("))
        assertFalse(source.contains("/ho" + "me/"))
    }

    @Test
    fun `decideHostPlan surfaces error detail when response includes errorCode`() {
        val fixture = W1ControllerFixture()
        try {
            assertTrue(fixture.controller.pairWithTicketJson(w1TicketJson(), "测试手机"))
            awaitTunnelState(fixture.controller, "paired host before error decision") { state ->
                state.pairedHosts.size == 1 && state.busyAction == AbelWorkTunnelBusyAction.IDLE
            }
            val artifact = w1Artifact(planId = "plan-err-1")
            fixture.transport.pollEvents.add(
                w1EventFrame(
                    w1PlanEvent(
                        planId = "plan-err-1",
                        sequence = 1L,
                        stage = PlanStage.FROZEN,
                        privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
                        artifact = artifact,
                    ),
                ),
            )
            fixture.transport.onCall = { req ->
                when (req.toolId) {
                    AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                        req.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "session_id" to artifact.sessionId,
                            "workspace_rev" to artifact.workspaceRev,
                            "state" to "SCOUTING",
                        ),
                    )
                    AbelTunnelProtocol.TOOL_PLAN_APPROVE -> w1Ok(
                        req.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "approval_id" to artifact.approvalId,
                            "state" to "BLOCKED",
                            "ledger_seq_id" to artifact.ledgerSeqId,
                            "error_code" to AbelTunnelErrors.ERR_WORKSPACE_REV_DRIFT,
                        ),
                    )
                    else -> AbelRpcResponse.error(req.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
                }
            }
            assertTrue(fixture.controller.startHostPlan("重构模块"))
            awaitPlanState(fixture.controller, "frozen plan before error decision") { it.stage == PlanStage.FROZEN }
            assertTrue(fixture.controller.decideHostPlan("approve"))
            val settled = awaitPlanState(fixture.controller, "plan decision error code") {
                it.errorCode == AbelTunnelErrors.ERR_WORKSPACE_REV_DRIFT
            }
            assertFalse(settled.detail.contains("计划已批准"))
            assertEquals(
                AbelTunnelErrorPolicy.describe(AbelTunnelErrors.ERR_WORKSPACE_REV_DRIFT, false),
                settled.detail,
            )
            assertEquals(HostPlanApprovalState.PENDING, settled.approvalState)
            val cardAfterRetryable = buildHostPlanCardModel(settled)
            assertTrue(cardAfterRetryable.canApprove)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `decideHostPlan locks buttons while submitting and after executing and rejects replay`() {
        val fixture = W1ControllerFixture()
        val approveEntered = java.util.concurrent.CountDownLatch(1)
        val allowApproveReturn = java.util.concurrent.CountDownLatch(1)
        val approveCalls = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            assertTrue(fixture.controller.pairWithTicketJson(w1TicketJson(), "测试手机"))
            awaitTunnelState(fixture.controller, "paired host for lock test") { state ->
                state.pairedHosts.size == 1 && state.busyAction == AbelWorkTunnelBusyAction.IDLE
            }
            val artifact = w1Artifact(planId = "plan-lock-1")
            fixture.transport.pollEvents.add(
                w1EventFrame(
                    w1PlanEvent(
                        planId = "plan-lock-1",
                        sequence = 1L,
                        stage = PlanStage.FROZEN,
                        privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
                        artifact = artifact,
                    ),
                ),
            )
            fixture.transport.onCall = { req ->
                when (req.toolId) {
                    AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                        req.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "session_id" to artifact.sessionId,
                            "workspace_rev" to artifact.workspaceRev,
                            "state" to "SCOUTING",
                        ),
                    )
                    AbelTunnelProtocol.TOOL_PLAN_APPROVE -> {
                        approveCalls.incrementAndGet()
                        approveEntered.countDown()
                        allowApproveReturn.await(5, java.util.concurrent.TimeUnit.SECONDS)
                        w1Ok(
                            req.requestId,
                            mapOf(
                                "plan_id" to artifact.planId,
                                "approval_id" to artifact.approvalId,
                                "state" to "EXECUTING",
                                "ledger_seq_id" to artifact.ledgerSeqId,
                            ),
                        )
                    }
                    else -> AbelRpcResponse.error(req.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
                }
            }
            assertTrue(fixture.controller.startHostPlan("重构模块并补测"))
            awaitPlanState(fixture.controller, "frozen plan before lock") { it.stage == PlanStage.FROZEN }

            assertTrue(fixture.controller.decideHostPlan("approve"))
            assertTrue(approveEntered.await(5, java.util.concurrent.TimeUnit.SECONDS))

            val submitting = fixture.controller.hostPlanState
            assertEquals(HostPlanApprovalState.SUBMITTING, submitting.approvalState)
            val submittingCard = buildHostPlanCardModel(submitting)
            assertFalse(submittingCard.canApprove)
            assertFalse(submittingCard.canDeny)
            assertTrue(submittingCard.actions.all { !it.enabled })
            assertFalse(fixture.controller.decideHostPlan("approve"))
            assertFalse(fixture.controller.decideHostPlan("deny"))

            allowApproveReturn.countDown()
            val executed = awaitPlanState(fixture.controller, "approved executing lock") {
                it.approvalState == HostPlanApprovalState.APPROVED_EXECUTING
            }
            val executedCard = buildHostPlanCardModel(executed)
            assertFalse(executedCard.canApprove)
            assertFalse(executedCard.canDeny)
            assertEquals(AbelHostPlanCardCopy.APPROVED_EXECUTING_ACTION, executedCard.actions[0].label)
            assertFalse(executedCard.actions[0].enabled)
            assertEquals(HostPlanActionKind.DISMISS, executedCard.actions[1].kind)
            assertTrue(executedCard.actions[1].enabled)
            assertFalse(fixture.controller.decideHostPlan("approve"))
            assertEquals(1, approveCalls.get())
        } finally {
            allowApproveReturn.countDown()
            fixture.close()
        }
    }

    @Test
    fun `decideHostPlan restores pending state after transient error and allows retry`() {
        val fixture = W1ControllerFixture()
        val approveCalls = java.util.concurrent.atomic.AtomicInteger(0)
        try {
            assertTrue(fixture.controller.pairWithTicketJson(w1TicketJson(), "测试手机"))
            awaitTunnelState(fixture.controller, "paired host for retry test") { state ->
                state.pairedHosts.size == 1 && state.busyAction == AbelWorkTunnelBusyAction.IDLE
            }
            val artifact = w1Artifact(planId = "plan-retry-1")
            fixture.transport.pollEvents.add(
                w1EventFrame(
                    w1PlanEvent(
                        planId = "plan-retry-1",
                        sequence = 1L,
                        stage = PlanStage.FROZEN,
                        privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
                        artifact = artifact,
                    ),
                ),
            )
            fixture.transport.onCall = { req ->
                when (req.toolId) {
                    AbelTunnelProtocol.TOOL_PLAN_START -> w1Ok(
                        req.requestId,
                        mapOf(
                            "plan_id" to artifact.planId,
                            "session_id" to artifact.sessionId,
                            "workspace_rev" to artifact.workspaceRev,
                            "state" to "SCOUTING",
                        ),
                    )
                    AbelTunnelProtocol.TOOL_PLAN_APPROVE -> {
                        if (approveCalls.incrementAndGet() == 1) {
                            throw AbelTunnelException(
                                AbelTunnelErrors.TRANSPORT_UNAVAILABLE,
                                "temporary network drop",
                            )
                        }
                        w1Ok(
                            req.requestId,
                            mapOf(
                                "plan_id" to artifact.planId,
                                "approval_id" to artifact.approvalId,
                                "state" to "EXECUTING",
                                "ledger_seq_id" to artifact.ledgerSeqId,
                            ),
                        )
                    }
                    else -> AbelRpcResponse.error(req.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
                }
            }
            assertTrue(fixture.controller.startHostPlan("重构模块并重试"))
            awaitPlanState(fixture.controller, "frozen plan before retry") { it.stage == PlanStage.FROZEN }

            assertTrue(fixture.controller.decideHostPlan("approve"))
            val failed = awaitPlanState(fixture.controller, "retryable approval error") {
                it.errorCode == AbelTunnelErrors.TRANSPORT_UNAVAILABLE
            }
            assertEquals(HostPlanApprovalState.PENDING, failed.approvalState)
            assertTrue(buildHostPlanCardModel(failed).canApprove)

            assertTrue(fixture.controller.decideHostPlan("approve"))
            val executed = awaitPlanState(fixture.controller, "retried approval executed") {
                it.approvalState == HostPlanApprovalState.APPROVED_EXECUTING
            }
            assertFalse(buildHostPlanCardModel(executed).canApprove)
            assertEquals(2, approveCalls.get())
        } finally {
            fixture.close()
        }
    }

    private fun appSource(name: String): String =
        sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin"))
            .first(File::isDirectory)
            .resolve("org/mobileagent/v2/app")
            .resolve(name)
            .readText()
}

/** Fresh fixture that preloads a paired host before controller construction. */
private class W1ControllerFixtureWithPreloadedHost : AutoCloseable {
    val root: File = Files.createTempDirectory("abel-w1-android-blocked-").toFile()
    val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
    val now = AtomicLong(W1_NOW_MS)
    val transport = W1FakeTransport()
    val signer = JcaTestApprovalSigner()
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-w1-blocked-test").apply { isDaemon = true }
    }
    val controller: AbelWorkTunnelController

    init {
        PairedHostStore.inDirectory(stateDir).recordPairedHost(
            hostNodeId = W1_HOST_ID,
            displayLabel = "书房主机",
            fingerprint = W1_FINGERPRINT,
            pairedAtEpochMs = W1_NOW_MS,
            capabilities = w1Capabilities(),
        )
        controller = AbelWorkTunnelController(
            pairedHostStore = PairedHostStore.inDirectory(stateDir),
            transport = transport,
            nowMs = { now.get() },
            delayMs = { },
            developerMode = { false },
            executor = executor,
            dispatch = { block -> block() },
            nativeBackendProbe = { true },
            deviceLabelDefault = "Abel Android",
            approvalSigner = signer,
        )
    }

    override fun close() {
        controller.close()
        executor.shutdownNow()
        root.deleteRecursively()
    }
}
