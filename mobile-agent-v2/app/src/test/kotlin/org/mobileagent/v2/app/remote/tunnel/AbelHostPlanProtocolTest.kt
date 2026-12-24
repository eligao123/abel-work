package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale

private const val PLAN_TEST_NOW = 1_800_000_000_000L
private const val PLAN_TEST_EXPIRES = PLAN_TEST_NOW + 120_000L
private const val PLAN_TEST_PACK = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
private const val PLAN_TEST_ARTIFACT = "b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90a1"
private const val PLAN_TEST_REV = "0123456789abcdef0123456789abcdef01234567"
private const val PLAN_TEST_NONCE = "nonce-7f3c9a2b4d6e8f10"

private fun planSeat(
    role: String = "architect",
    modelId: String = "model-a",
    status: PlanSeatStatus = PlanSeatStatus.DONE,
    elapsedMs: Long = 1_250L,
) = HostPlanSeatProgress(role = role, modelId = modelId, status = status, elapsedMs = elapsedMs)

private fun frozenArtifact(
    planId: String = "plan-001",
    packSha256: String = PLAN_TEST_PACK,
    artifactSha256: String = PLAN_TEST_ARTIFACT,
    workspaceRev: String = PLAN_TEST_REV,
    privacyMode: PlanPrivacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
    expiresAtMs: Long = PLAN_TEST_EXPIRES,
    ledgerSeqId: Long = 42L,
) = FrozenPlanArtifact(
    planId = planId,
    sessionId = "session-001",
    goal = "检查 Mars 仓库的 Rust 与 Kotlin 模块架构并补齐测试",
    workspaceRev = workspaceRev,
    packSha256 = packSha256,
    artifactSha256 = artifactSha256,
    approvalId = "appr-plan-001",
    nonce = PLAN_TEST_NONCE,
    expiresAtMs = expiresAtMs,
    ledgerSeqId = ledgerSeqId,
    privacyMode = privacyMode,
    dataEgressScope = "local_only",
    quorumDegraded = privacyMode != PlanPrivacyMode.CLOUD_MULTI_SEAT,
    degradationReason = if (privacyMode == PlanPrivacyMode.LOCAL_DEGRADED_SINGLE) "云端席位不可用" else null,
    activeSeats = listOf("architect", "reviewer"),
    excludedCloudSeats = if (privacyMode == PlanPrivacyMode.LOCAL_DEGRADED_SINGLE) listOf("cloud-seat") else emptyList(),
    planSteps = listOf(
        HostPlanStep(
            stepId = "step-1",
            title = "审查协议层",
            rationale = "先确认跨端 JSON 契约与错误码不变",
            touchedFiles = listOf("AbelTunnelProtocol.kt"),
        ),
        HostPlanStep(
            stepId = "step-2",
            title = "补充离线单测",
            rationale = "覆盖往返与篡改验签失败",
            touchedFiles = listOf("AbelHostPlanProtocolTest.kt"),
        ),
    ),
    touchedFiles = listOf("AbelTunnelProtocol.kt", "AbelHostPlanCoordinator.kt"),
    risksAndObjections = listOf(
        HostPlanRisk(seat = "reviewer", severity = "medium", summary = "签名失败必须保持 fail-closed"),
    ),
    preservedDissent = listOf("有席位担心本地单模型缺少异构复核"),
    unresolvedCaveats = listOf("真机 Keystore 签名尚未在纯 JVM 单测中覆盖"),
    createdMs = PLAN_TEST_NOW,
)

private fun planEvent(
    planId: String = "plan-001",
    sequence: Long = 0L,
    stage: PlanStage = PlanStage.SCOUTING,
    hop: Int = 0,
    privacyMode: PlanPrivacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
    quorumDegraded: Boolean = false,
    seats: List<HostPlanSeatProgress> = listOf(planSeat()),
    detail: String = "正在侦察上下文",
    packSha256: String? = null,
    workspaceRev: String? = null,
    frozenArtifact: FrozenPlanArtifact? = null,
    errorCode: String? = null,
) = HostPlanStreamEvent(
    planId = planId,
    sequence = sequence,
    stage = stage,
    hop = hop,
    privacyMode = privacyMode,
    quorumDegraded = quorumDegraded,
    seats = seats,
    detail = detail,
    packSha256 = packSha256,
    workspaceRev = workspaceRev,
    frozenArtifact = frozenArtifact,
    errorCode = errorCode,
)

private fun ecKeyPair(): KeyPair {
    val generator = KeyPairGenerator.getInstance("EC")
    generator.initialize(ECGenParameterSpec("secp256r1"))
    return generator.generateKeyPair()
}

private fun signatureProvider(keyPair: KeyPair): ApprovalSignatureProvider =
    ApprovalSignatureProvider { payload ->
        val signer = Signature.getInstance("SHA256withECDSA")
        signer.initSign(keyPair.private)
        signer.update(payload)
        SignedApprovalTicket(
            signatureDerBase64 = Base64.getEncoder().encodeToString(signer.sign()),
            pubkeySpkiBase64 = Base64.getEncoder().encodeToString(keyPair.public.encoded),
            isStrongBoxBacked = false,
        )
    }

private fun verifyDerBase64(payload: ByteArray, signatureB64: String, keyPair: KeyPair): Boolean {
    val verifier = Signature.getInstance("SHA256withECDSA")
    verifier.initVerify(keyPair.public)
    verifier.update(payload)
    return verifier.verify(Base64.getDecoder().decode(signatureB64))
}

class AbelHostPlanProtocolTest {
    @Test
    fun `plan protocol constants keep existing error alphabet intact`() {
        assertEquals("plan.start", AbelTunnelProtocol.TOOL_PLAN_START)
        assertEquals("plan.subscribe", AbelTunnelProtocol.TOOL_PLAN_SUBSCRIBE)
        assertEquals("plan.approve", AbelTunnelProtocol.TOOL_PLAN_APPROVE)
        assertEquals("plan.event", AbelTunnelProtocol.EVENT_PLAN_EVENT)
        assertEquals(20, AbelTunnelErrors.PROTOCOL_ERROR_CODES.size)
        assertEquals(25, AbelTunnelErrors.ALL_ERROR_CODES.toSet().size)
    }

    @Test
    fun `plan start subscribe and response roundtrip and fail closed`() {
        val request = HostPlanStartRequest(
            goal = "分析仓库架构并补测试",
            workspaceRoot = "/home/dev/project",
            mode = "deep",
            includeLocalOnly = false,
            sessionId = "session-001",
        )
        assertEquals(request, HostPlanStartRequest.parse(request.toJson()))
        val minimal = HostPlanStartRequest(goal = "提醒我明早八点开会")
        assertEquals(minimal, HostPlanStartRequest.parse(minimal.toJson()))
        assertNull(HostPlanStartRequest.parse(minimal.toJson()).workspaceRoot)
        assertNull(HostPlanStartRequest.parse(minimal.toJson()).mode)
        assertNull(HostPlanStartRequest.parse(minimal.toJson()).includeLocalOnly)

        val response = HostPlanStartResponse(
            planId = "plan-001",
            sessionId = "session-001",
            workspaceRev = PLAN_TEST_REV,
            state = "SCOUTING",
        )
        assertEquals(response, HostPlanStartResponse.parse(response.toJson()))
        assertEquals(HostPlanSubscribeRequest("plan-001"), HostPlanSubscribeRequest.parse(HostPlanSubscribeRequest("plan-001").toJson()))

        val startMap = request.toJsonObject().toMutableMap()
        for (key in listOf("goal")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStartRequest.parse(StrictJsonCodec.encode(startMap.toMutableMap().also { it.remove(key) }))
            }
        }
        for (badMode in listOf("fast", "STANDARD", "", "deep ")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStartRequest.parse(
                    StrictJsonCodec.encode(startMap.toMutableMap().also { it["mode"] = badMode }),
                )
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStartRequest.parse(
                StrictJsonCodec.encode(startMap.toMutableMap().also { it["include_local_only"] = "true" }),
            )
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStartRequest.parse(
                StrictJsonCodec.encode(startMap.toMutableMap().also { it["workspace_root"] = " " }),
            )
        }
        for (key in listOf("plan_id", "session_id", "workspace_rev", "state")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStartResponse.parse(
                    StrictJsonCodec.encode(response.toJsonObject().toMutableMap().also { it.remove(key) }),
                )
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanSubscribeRequest.parse(StrictJsonCodec.encode(mapOf("plan_id" to " ")))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanSubscribeRequest.parse("""{"plan_id":1}""")
        }
    }

    @Test
    fun `plan stream event and seat progress roundtrip and fail closed`() {
        val artifact = frozenArtifact()
        val event = planEvent(
            sequence = 4L,
            stage = PlanStage.FROZEN,
            hop = 1,
            privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
            seats = listOf(planSeat(status = PlanSeatStatus.DONE), planSeat(role = "reviewer", status = PlanSeatStatus.RUNNING)),
            detail = "冻结产物已生成",
            packSha256 = PLAN_TEST_PACK,
            workspaceRev = PLAN_TEST_REV,
            frozenArtifact = artifact,
        )
        assertEquals(event, HostPlanStreamEvent.parse(event.toJson()))
        val minimal = planEvent()
        assertEquals(minimal, HostPlanStreamEvent.parse(minimal.toJson()))
        assertNull(HostPlanStreamEvent.parse(minimal.toJson()).frozenArtifact)

        val seat = planSeat(status = PlanSeatStatus.TIMED_OUT, elapsedMs = 9_999L)
        assertEquals(seat, HostPlanSeatProgress.parse(seat.toJson()))

        val map = event.toJsonObject().toMutableMap()
        for (key in listOf(
            "type", "plan_id", "sequence", "stage", "hop", "privacy_mode",
            "quorum_degraded", "seats", "detail",
        )) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it.remove(key) }))
            }
        }
        for (badStage in listOf("DONE", "scouting", "", "UNKNOWN")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["stage"] = badStage }))
            }
        }
        for (badMode in listOf("LOCAL", "CLOUD_MULTI_SEAT ", "cloud_multi_seat")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["privacy_mode"] = badMode }))
            }
        }
        for (badHop in listOf(2, -1, 3)) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["hop"] = badHop }))
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["hop"] = "0" }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["sequence"] = -1L }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["type"] = "plan.other" }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["quorum_degraded"] = "false" }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["seats"] = "not-array" }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(
                StrictJsonCodec.encode(
                    map.toMutableMap().also {
                        it["seats"] = listOf(mapOf("role" to "a", "model_id" to "b", "status" to "DONE", "elapsed_ms" to -1L))
                    },
                ),
            )
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanStreamEvent.parse(
                StrictJsonCodec.encode(
                    map.toMutableMap().also {
                        it["seats"] = listOf(mapOf("role" to "a", "model_id" to "b", "status" to "BAD", "elapsed_ms" to 1L))
                    },
                ),
            )
        }
        val seatMap = seat.toJsonObject().toMutableMap()
        for (key in listOf("role", "model_id", "status", "elapsed_ms")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanSeatProgress.parse(StrictJsonCodec.encode(seatMap.toMutableMap().also { it.remove(key) }))
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanSeatProgress.parse(StrictJsonCodec.encode(seatMap.toMutableMap().also { it["elapsed_ms"] = -1L }))
        }
    }

    @Test
    fun `frozen plan artifact and nested steps and risks roundtrip and fail closed`() {
        val artifact = frozenArtifact()
        assertEquals(artifact, FrozenPlanArtifact.parse(artifact.toJson()))
        val step = artifact.planSteps.first()
        assertEquals(step, HostPlanStep.parse(step.toJson()))
        val risk = artifact.risksAndObjections.first()
        assertEquals(risk, HostPlanRisk.parse(risk.toJson()))

        val map = artifact.toJsonObject().toMutableMap()
        for (key in listOf(
            "plan_id", "session_id", "goal", "workspace_rev", "pack_sha256", "artifact_sha256",
            "approval_id", "nonce", "expires_at_ms", "ledger_seq_id", "privacy_mode",
            "data_egress_scope", "quorum_degraded", "active_seats", "excluded_cloud_seats",
            "plan_steps", "touched_files", "risks_and_objections", "preserved_dissent",
            "unresolved_caveats", "created_ms",
        )) {
            assertThrows(AbelTunnelException::class.java) {
                FrozenPlanArtifact.parse(StrictJsonCodec.encode(map.toMutableMap().also { it.remove(key) }))
            }
        }
        for (badMode in listOf("CLOUD", "local_degraded_single", "")) {
            assertThrows(AbelTunnelException::class.java) {
                FrozenPlanArtifact.parse(StrictJsonCodec.encode(map.toMutableMap().also { it["privacy_mode"] = badMode }))
            }
        }
        for (key in listOf("expires_at_ms", "ledger_seq_id", "created_ms")) {
            assertThrows(AbelTunnelException::class.java) {
                FrozenPlanArtifact.parse(StrictJsonCodec.encode(map.toMutableMap().also { it[key] = -1L }))
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            FrozenPlanArtifact.parse(
                StrictJsonCodec.encode(map.toMutableMap().also { it["active_seats"] = listOf(1, 2) }),
            )
        }
        assertThrows(AbelTunnelException::class.java) {
            FrozenPlanArtifact.parse(
                StrictJsonCodec.encode(map.toMutableMap().also { it["plan_steps"] = listOf("bad-step") }),
            )
        }
        assertThrows(AbelTunnelException::class.java) {
            FrozenPlanArtifact.parse(
                StrictJsonCodec.encode(map.toMutableMap().also { it["risks_and_objections"] = listOf("bad-risk") }),
            )
        }
        assertThrows(AbelTunnelException::class.java) {
            FrozenPlanArtifact.parse(
                StrictJsonCodec.encode(map.toMutableMap().also { it["risks_and_objections"] = listOf(mapOf("seat" to "a")) }),
            )
        }
        val stepMap = step.toJsonObject().toMutableMap()
        for (key in listOf("step_id", "title", "rationale", "touched_files")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanStep.parse(StrictJsonCodec.encode(stepMap.toMutableMap().also { it.remove(key) }))
            }
        }
        val riskMap = risk.toJsonObject().toMutableMap()
        for (key in listOf("seat", "severity", "summary")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanRisk.parse(StrictJsonCodec.encode(riskMap.toMutableMap().also { it.remove(key) }))
            }
        }
    }

    @Test
    fun `plan approve request and response roundtrip and fail closed`() {
        val request = HostPlanApproveRequest(
            planId = "plan-001",
            approvalId = "appr-plan-001",
            decision = "approve",
            nonce = PLAN_TEST_NONCE,
            expiresAtMs = PLAN_TEST_EXPIRES,
            signatureDerB64 = "MEUCIQTestSignature==",
            pubkeySpkiB64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEtest==",
            isStrongBoxBacked = false,
        )
        assertEquals(request, HostPlanApproveRequest.parse(request.toJson()))
        val minimal = request.copy(pubkeySpkiB64 = null, isStrongBoxBacked = null)
        assertEquals(minimal, HostPlanApproveRequest.parse(minimal.toJson()))
        assertEquals(false, request.isStrongboxBacked)

        val response = HostPlanApproveResponse(
            planId = "plan-001",
            approvalId = "appr-plan-001",
            state = "APPROVED",
            ledgerSeqId = 42L,
            errorCode = null,
        )
        assertEquals(response, HostPlanApproveResponse.parse(response.toJson()))
        val responseWithError = response.copy(state = "REJECTED", errorCode = "APPROVAL_REPLAY")
        assertEquals(responseWithError, HostPlanApproveResponse.parse(responseWithError.toJson()))

        val reqMap = request.toJsonObject().toMutableMap()
        for (key in listOf("plan_id", "approval_id", "decision", "nonce", "expires_at_ms", "signature_der_b64")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanApproveRequest.parse(StrictJsonCodec.encode(reqMap.toMutableMap().also { it.remove(key) }))
            }
        }
        for (bad in listOf("allow", "APPROVE", "deny ")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanApproveRequest.parse(StrictJsonCodec.encode(reqMap.toMutableMap().also { it["decision"] = bad }))
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanApproveRequest.parse(StrictJsonCodec.encode(reqMap.toMutableMap().also { it["expires_at_ms"] = -1L }))
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanApproveRequest.parse(StrictJsonCodec.encode(reqMap.toMutableMap().also { it["signature_der_b64"] = " " }))
        }
        val resMap = response.toJsonObject().toMutableMap()
        for (key in listOf("plan_id", "approval_id", "state", "ledger_seq_id")) {
            assertThrows(AbelTunnelException::class.java) {
                HostPlanApproveResponse.parse(StrictJsonCodec.encode(resMap.toMutableMap().also { it.remove(key) }))
            }
        }
        assertThrows(AbelTunnelException::class.java) {
            HostPlanApproveResponse.parse(StrictJsonCodec.encode(resMap.toMutableMap().also { it["ledger_seq_id"] = -3L }))
        }
    }

    @Test
    fun `plan intent hash matches exact sha256 formula and rejects blank fields`() {
        val artifact = frozenArtifact()
        val material = "plan-v1|${artifact.planId}|${artifact.packSha256}|${artifact.artifactSha256}|${artifact.workspaceRev}"
        val expected = MessageDigest.getInstance("SHA-256")
            .digest(material.toByteArray(Charsets.UTF_8))
            .joinToString("") { String.format(Locale.ROOT, "%02x", it.toInt() and 0xFF) }
        val actual = computePlanIntentHash(artifact)
        assertEquals(expected, actual)
        assertEquals(64, actual.length)
        assertEquals(actual.lowercase(Locale.ROOT), actual)
        assertTrue(actual.all { it in "0123456789abcdef" })

        for (bad in listOf(
            artifact.copy(planId = " "),
            artifact.copy(packSha256 = ""),
            artifact.copy(artifactSha256 = "line\nbreak"),
            artifact.copy(workspaceRev = " "),
        )) {
            assertThrows(AbelTunnelException::class.java) { computePlanIntentHash(bad) }
        }
    }

    @Test
    fun `signed plan approve request verifies end to end and rejects tampering expiry and blocked approve`() {
        val keyPair = ecKeyPair()
        val artifact = frozenArtifact()
        val request = buildSignedPlanApproveRequest(artifact, "approve", PLAN_TEST_NOW, signatureProvider(keyPair))
        assertEquals(artifact.planId, request.planId)
        assertEquals(artifact.approvalId, request.approvalId)
        assertEquals("approve", request.decision)
        assertEquals(artifact.nonce, request.nonce)
        assertEquals(artifact.expiresAtMs, request.expiresAtMs)
        assertNotNull(request.pubkeySpkiB64)
        assertEquals(false, request.isStrongBoxBacked)

        val intentHash = computePlanIntentHash(artifact)
        val payload = buildCanonicalApprovalPayload(
            approvalId = request.approvalId,
            intentHash = intentHash,
            workspaceBaseRev = artifact.workspaceRev,
            dataEgressScope = artifact.dataEgressScope,
            nonce = request.nonce,
            expiresAtMs = request.expiresAtMs,
            ledgerSeqId = artifact.ledgerSeqId,
            decision = request.decision,
        )
        assertTrue(verifyDerBase64(payload, request.signatureDerB64, keyPair))
        val exportedKey = KeyFactory.getInstance("EC").generatePublic(
            X509EncodedKeySpec(Base64.getDecoder().decode(request.pubkeySpkiB64!!)),
        )
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(exportedKey)
        verifier.update(payload)
        assertTrue(verifier.verify(Base64.getDecoder().decode(request.signatureDerB64)))

        val tamperedArtifacts = listOf(
            artifact.copy(packSha256 = "f".repeat(64)),
            artifact.copy(workspaceRev = "f".repeat(40)),
            artifact.copy(artifactSha256 = "f".repeat(64)),
        )
        for (tampered in tamperedArtifacts) {
            assertFalse(computePlanIntentHash(tampered) == intentHash)
            val tamperedPayload = buildCanonicalApprovalPayload(
                approvalId = request.approvalId,
                intentHash = computePlanIntentHash(tampered),
                workspaceBaseRev = tampered.workspaceRev,
                dataEgressScope = tampered.dataEgressScope,
                nonce = request.nonce,
                expiresAtMs = request.expiresAtMs,
                ledgerSeqId = tampered.ledgerSeqId,
                decision = request.decision,
            )
            assertFalse(verifyDerBase64(tamperedPayload, request.signatureDerB64, keyPair))
        }

        val expired = assertThrows(AbelTunnelException::class.java) {
            buildSignedPlanApproveRequest(artifact, "approve", PLAN_TEST_EXPIRES, signatureProvider(keyPair))
        }
        assertEquals(AbelTunnelErrors.ERR_APPROVAL_EXPIRED, expired.errorCode)
        val expiredAfter = assertThrows(AbelTunnelException::class.java) {
            buildSignedPlanApproveRequest(artifact, "approve", PLAN_TEST_EXPIRES + 1L, signatureProvider(keyPair))
        }
        assertEquals(AbelTunnelErrors.ERR_APPROVAL_EXPIRED, expiredAfter.errorCode)

        val blocked = artifact.copy(privacyMode = PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND)
        val blockedApprove = assertThrows(AbelTunnelException::class.java) {
            buildSignedPlanApproveRequest(blocked, "approve", PLAN_TEST_NOW, signatureProvider(keyPair))
        }
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, blockedApprove.errorCode)
        val blockedDeny = buildSignedPlanApproveRequest(blocked, "deny", PLAN_TEST_NOW, signatureProvider(keyPair))
        assertEquals("deny", blockedDeny.decision)

        assertThrows(AbelTunnelException::class.java) {
            buildSignedPlanApproveRequest(artifact, "maybe", PLAN_TEST_NOW, signatureProvider(keyPair))
        }
        val failingSigner = ApprovalSignatureProvider {
            throw IllegalStateException("keystore unavailable")
        }
        val signFailure = assertThrows(AbelTunnelException::class.java) {
            buildSignedPlanApproveRequest(artifact, "approve", PLAN_TEST_NOW, failingSigner)
        }
        assertEquals(AbelTunnelErrors.ERR_SIGNATURE_INVALID, signFailure.errorCode)
    }

    @Test
    fun `dispatch policy routes chinese and english code tasks to paired host and keeps personal tasks local`() {
        val hostGoals = listOf(
            "请检查仓库里 Rust 和 Kotlin 模块的架构，修复构建测试",
            "梳理这个项目的文件依赖并重构接口，补单元测试",
            "Review this PR and run unit tests in the worktree",
            "Inspect the repository architecture and fix the build script",
            "帮我看看这个模块的代码并提一个 PR",
        )
        for (goal in hostGoals) {
            assertEquals(
                PlanDispatchTarget.HOST_GATHER_BROADCAST,
                AbelPlanDispatchPolicy.resolve(goal, hasPairedHost = true),
                goal,
            )
            assertEquals(
                PlanDispatchTarget.LOCAL_DECOMPOSER,
                AbelPlanDispatchPolicy.resolve(goal, hasPairedHost = false),
                goal,
            )
        }
        val personalGoals = listOf(
            "提醒我晚上八点吃药，然后设一个闹钟",
            "帮我查一下这个耳机的价格，再发消息告诉妈妈",
            "整理明天的日程，顺便把会议提醒加上",
            "Compare the prices of two headphones and send a message to my friend",
            "Remind me at 8pm and add a calendar alarm",
            "帮我整理购物清单并提醒我买牛奶",
            "   ",
        )
        for (goal in personalGoals) {
            assertEquals(
                PlanDispatchTarget.LOCAL_DECOMPOSER,
                AbelPlanDispatchPolicy.resolve(goal, hasPairedHost = true),
                goal,
            )
        }
        assertEquals(
            PlanDispatchTarget.LOCAL_DECOMPOSER,
            AbelPlanDispatchPolicy.resolve("帮我查一下 price 和 spring 价格", hasPairedHost = true),
        )
    }

    @Test
    fun `progress reducer is monotonic isolates plans preserves frozen artifact and redacts detail`() {
        var state = HostPlanProgressUiState()
        val first = planEvent(sequence = 0L, detail = "开始侦察")
        state = reduceHostPlanProgress(state, first)
        assertEquals("plan-001", state.planId)
        assertEquals(0L, state.lastSequence)
        assertEquals(PlanStage.SCOUTING, state.stage)
        assertEquals("开始侦察", state.detail)

        val duplicate = planEvent(sequence = 0L, detail = "重复帧")
        assertEquals(state, reduceHostPlanProgress(state, duplicate))
        val outOfOrder = planEvent(sequence = -1L, detail = "乱序")
        assertEquals(state, reduceHostPlanProgress(state, outOfOrder))
        val otherPlan = planEvent(planId = "plan-999", sequence = 5L, detail = "串台")
        assertEquals(state, reduceHostPlanProgress(state, otherPlan))

        val secretField = "pair_" + "token"
        val secretValue = "abc123xyz987"
        val secretDetail = "阶段推进 $secretField=$secretValue"
        val second = planEvent(sequence = 1L, stage = PlanStage.BROADCASTING, detail = secretDetail)
        state = state.reduce(second)
        assertEquals(1L, state.lastSequence)
        assertEquals(PlanStage.BROADCASTING, state.stage)
        assertFalse(state.detail.contains(secretValue))
        assertTrue(state.detail.contains("[已隐藏]"))

        val older = planEvent(sequence = 0L, stage = PlanStage.FROZEN)
        assertEquals(state, HostPlanProgressReducer.reduce(state, older))

        val artifact = frozenArtifact()
        val frozenEvent = planEvent(
            sequence = 2L,
            stage = PlanStage.FROZEN,
            packSha256 = PLAN_TEST_PACK,
            workspaceRev = PLAN_TEST_REV,
            frozenArtifact = artifact,
        )
        state = state.apply(frozenEvent)
        assertEquals(2L, state.lastSequence)
        assertEquals(artifact, state.frozenArtifact)
        assertEquals(PLAN_TEST_PACK, state.packSha256)
        assertEquals(PLAN_TEST_REV, state.workspaceRev)

        val laterWithoutArtifact = planEvent(
            sequence = 3L,
            stage = PlanStage.FROZEN,
            detail = "等待用户确认",
            packSha256 = null,
            workspaceRev = null,
            frozenArtifact = null,
        )
        state = reduceHostPlanProgress(state, laterWithoutArtifact)
        assertEquals(3L, state.lastSequence)
        assertEquals(artifact, state.frozenArtifact)
        assertEquals(PLAN_TEST_PACK, state.packSha256)
        assertEquals(PLAN_TEST_REV, state.workspaceRev)
        assertEquals("等待用户确认", state.detail)

        val wrongArtifact = frozenArtifact(planId = "plan-other")
        val invalidArtifactEvent = planEvent(
            sequence = 4L,
            stage = PlanStage.FROZEN,
            frozenArtifact = wrongArtifact,
        )
        state = HostPlanProgressReducer.reduce(state, invalidArtifactEvent)
        assertEquals(4L, state.lastSequence)
        assertEquals(artifact, state.frozenArtifact)
    }

    @Test
    fun `card model distinguishes all three privacy modes and blocked mode has only safe actions`() {
        val artifact = frozenArtifact()
        val cloudSeats = listOf(
            planSeat(role = "architect", status = PlanSeatStatus.DONE),
            planSeat(role = "reviewer", status = PlanSeatStatus.DONE),
            planSeat(role = "tester", status = PlanSeatStatus.RUNNING),
        )
        val cloudState = HostPlanProgressUiState(
            planId = "plan-001",
            lastSequence = 3L,
            stage = PlanStage.FROZEN,
            privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
            seats = cloudSeats,
            frozenArtifact = artifact,
            packSha256 = PLAN_TEST_PACK,
            workspaceRev = PLAN_TEST_REV,
        )
        val cloud = buildHostPlanCardModel(cloudState)
        assertEquals(HostPlanCardStatus.APPROVAL, cloud.status)
        assertEquals("多席盲审 · 2/3 席完成", cloud.privacyBadgeText)
        assertEquals(MarsSemantic.NEUTRAL, cloud.privacySemantic)
        assertEquals(HostPlanPrivacyInk.SECONDARY, cloud.privacyInk)
        assertTrue(cloud.isFrozen)
        assertTrue(cloud.canApprove)
        assertTrue(cloud.canDeny)
        assertEquals(6, cloud.stages.size)
        assertEquals(listOf(AbelHostPlanCardCopy.APPROVE_ACTION, AbelHostPlanCardCopy.DENY_ACTION), cloud.actions.map { it.label })
        assertEquals(PLAN_TEST_PACK.take(12), cloud.packSha256Short)
        assertEquals(PLAN_TEST_REV.take(8), cloud.workspaceRevShort)
        assertEquals("#42", cloud.ledgerSeqText)
        assertTrue(cloud.metadataText.contains(PLAN_TEST_PACK.take(12)))
        assertTrue(cloud.metadataText.contains(PLAN_TEST_REV.take(8)))
        assertTrue(cloud.metadataText.contains("#42"))
        assertEquals("1.3s", cloud.seats.first().elapsedText)
        assertEquals("待命", buildHostPlanCardModel(
            cloudState.copy(seats = listOf(planSeat(status = PlanSeatStatus.PENDING, elapsedMs = 0L))),
        ).seats.first().statusLabel)

        val degradedArtifact = frozenArtifact(privacyMode = PlanPrivacyMode.LOCAL_DEGRADED_SINGLE)
        val degraded = buildHostPlanCardModel(
            cloudState.copy(
                privacyMode = PlanPrivacyMode.LOCAL_DEGRADED_SINGLE,
                frozenArtifact = degradedArtifact,
            ),
        )
        assertEquals("本地私有隔离 · 已停用云端，仅由本机单模型规划（无异构红队复核）", degraded.privacyBadgeText)
        assertEquals(MarsSemantic.WARNING, degraded.privacySemantic)
        assertEquals(HostPlanPrivacyInk.WARNING, degraded.privacyInk)
        assertTrue(degraded.canApprove)
        assertEquals("云端席位不可用", degraded.degradationReason)

        val blockedArtifact = frozenArtifact(privacyMode = PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND)
        val blocked = buildHostPlanCardModel(
            cloudState.copy(
                stage = PlanStage.BLOCKED,
                privacyMode = PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND,
                frozenArtifact = blockedArtifact,
            ),
        )
        assertEquals(HostPlanCardStatus.BLOCKED, blocked.status)
        assertEquals("已阻断云端外发 · 未检测到可用本地模型", blocked.privacyBadgeText)
        assertEquals(MarsSemantic.DANGER, blocked.privacySemantic)
        assertEquals(HostPlanPrivacyInk.DANGER, blocked.privacyInk)
        assertTrue(blocked.isBlocked)
        assertFalse(blocked.canApprove)
        assertFalse(blocked.canDeny)
        assertEquals(
            listOf("启动本机模型后重试", "另开干净会话"),
            blocked.actions.map { it.label },
        )
        assertEquals(
            listOf(HostPlanActionKind.RETRY_WITH_LOCAL_MODEL, HostPlanActionKind.START_CLEAN_SESSION),
            blocked.actions.map { it.kind },
        )
        assertTrue(blocked.actions.none { it.kind == HostPlanActionKind.APPROVE_PLAN })
        assertEquals("启动本机模型后重试", blocked.primaryActionLabel)
        assertEquals("另开干净会话", blocked.secondaryActionLabel)
    }

    @Test
    fun `card model covers empty loading error and extreme data states`() {
        val empty = buildHostPlanCardModel(HostPlanProgressUiState())
        assertEquals(HostPlanCardStatus.EMPTY, empty.status)
        assertTrue(empty.isEmpty)
        assertEquals(6, empty.stages.size)
        assertEquals(listOf(HostPlanActionKind.START_PLAN), empty.actions.map { it.kind })
        assertEquals(AbelHostPlanCardCopy.EMPTY_ACTION, empty.primaryActionLabel)
        assertNull(empty.secondaryActionLabel)

        val loading = buildHostPlanCardModel(
            HostPlanProgressUiState(
                planId = "plan-001",
                lastSequence = 1L,
                stage = PlanStage.BROADCASTING,
                privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
                seats = listOf(
                    planSeat(role = "architect", status = PlanSeatStatus.RUNNING, elapsedMs = 2_400L),
                    planSeat(role = "reviewer", status = PlanSeatStatus.PENDING, elapsedMs = 0L),
                ),
                detail = "正在等待各席返回",
            ),
        )
        assertEquals(HostPlanCardStatus.LOADING, loading.status)
        assertTrue(loading.isLoading)
        assertTrue(loading.title.contains("多席广播"))
        assertTrue(loading.detail.contains("等待各席返回"))
        assertEquals("多席盲审 · 0/2 席完成", loading.privacyBadgeText)
        assertEquals(listOf(HostPlanActionKind.CANCEL_PLAN), loading.actions.map { it.kind })
        assertEquals(HostPlanStageState.CURRENT, loading.stages[2].state)
        assertEquals(HostPlanStageState.DONE, loading.stages[0].state)

        val error = buildHostPlanCardModel(
            HostPlanProgressUiState(
                planId = "plan-001",
                lastSequence = 5L,
                stage = PlanStage.FAILED,
                privacyMode = PlanPrivacyMode.CLOUD_MULTI_SEAT,
                detail = "上游暂时不可用",
                errorCode = "PLAN_TIMEOUT",
            ),
        )
        assertEquals(HostPlanCardStatus.ERROR, error.status)
        assertTrue(error.isError)
        assertEquals("PLAN_TIMEOUT", error.errorCode)
        assertEquals("上游暂时不可用", error.detail)
        assertEquals(listOf(HostPlanActionKind.RETRY_PLAN, HostPlanActionKind.DISMISS), error.actions.map { it.kind })

        val extremeArtifact = frozenArtifact(
            privacyMode = PlanPrivacyMode.LOCAL_DEGRADED_SINGLE,
            expiresAtMs = Long.MAX_VALUE,
            ledgerSeqId = Long.MAX_VALUE,
        ).copy(
            goal = "超长目标".repeat(2000) + "\n\t尾",
            touchedFiles = (1..80).map { "非常长的文件名_${"x".repeat(200)}_$it.kt" },
            planSteps = (1..20).map {
                HostPlanStep(
                    stepId = "step-$it",
                    title = "超长步骤_${"标".repeat(300)}_$it",
                    rationale = "很长的理由_${"由".repeat(300)}",
                    touchedFiles = listOf("f$it.kt"),
                )
            },
            preservedDissent = (1..20).map { "分歧_${"争".repeat(300)}_$it" },
            unresolvedCaveats = (1..20).map { "缺口_${"缺".repeat(300)}_$it" },
            risksAndObjections = (1..20).map {
                HostPlanRisk(seat = "reviewer", severity = "high", summary = "风险_${"险".repeat(300)}_$it")
            },
        )
        val extremeState = HostPlanProgressUiState(
            planId = "plan-extreme-" + "p".repeat(500),
            lastSequence = 99L,
            stage = PlanStage.FROZEN,
            privacyMode = PlanPrivacyMode.LOCAL_DEGRADED_SINGLE,
            seats = (1..30).map { planSeat(role = "席位_${"角".repeat(80)}_$it", modelId = "model_$it", elapsedMs = Long.MAX_VALUE) },
            detail = "细节_${"细".repeat(500)}\n" + "尾",
            frozenArtifact = extremeArtifact,
        )
        val extreme = buildHostPlanCardModel(extremeState)
        assertEquals(HostPlanCardStatus.APPROVAL, extreme.status)
        assertTrue(extreme.dataTruncated)
        assertTrue(extreme.detail.length <= 161)
        assertTrue(extreme.seats.size <= 8)
        assertTrue(extreme.steps.size <= 8)
        assertTrue(extreme.touchedFiles.size <= 12)
        assertTrue(extreme.risks.size <= 8)
        assertTrue(extreme.preservedDissent.size <= 8)
        assertTrue(extreme.unresolvedCaveats.size <= 8)
        assertTrue(extreme.touchedFiles.all { it.length <= 97 })
        assertTrue(extreme.preservedDissent.all { it.length <= 97 })
        assertTrue(extreme.risks.all { it.length <= 140 })
        assertFalse(extreme.detail.contains("\n"))
        assertFalse(extreme.touchedFiles.any { it.contains("\n") || it.contains("\t") })
        assertEquals("#${Long.MAX_VALUE}", extreme.ledgerSeqText)
        assertEquals(PLAN_TEST_PACK.take(12), extreme.packSha256Short)
        assertEquals(PLAN_TEST_REV.take(8), extreme.workspaceRevShort)
        assertTrue(extreme.canApprove)
        assertTrue(extreme.actions.isNotEmpty())
    }

    @Test
    fun `card view source enforces palette tokens tabular numerals touch targets and no pure black or white`() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/remote/tunnel"),
        ).first(File::isDirectory)
        val source = File(root, "AbelHostPlanCardView.kt").readText()
        assertTrue(source.contains("MarsPalette"))
        assertTrue(source.contains("MarsSemantic"))
        assertTrue(source.contains("MarsDimens"))
        assertTrue(source.contains("MarsLegacyPanelStyler.rounded"))
        assertTrue(source.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(source.contains("palette.inkSecondary"))
        assertTrue(source.contains("palette.inkWarning"))
        assertTrue(source.contains("palette.inkDanger"))
        assertTrue(source.contains("palette.badgeContainer"))
        assertTrue(source.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(source.contains("minimumWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(source.contains("minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(source.contains("已阻断云端外发 · 未检测到可用本地模型"))
        assertTrue(source.contains("本地私有隔离 · 已停用云端，仅由本机单模型规划（无异构红队复核）"))
        assertTrue(source.contains("启动本机模型后重试"))
        assertTrue(source.contains("另开干净会话"))
        assertFalse(source.contains("放行云端"))
        assertFalse(source.contains("允许云端"))
        assertFalse(source.contains("#" + "000000", ignoreCase = true))
        assertFalse(source.contains("#" + "FFFFFF", ignoreCase = true))
        assertFalse(source.contains("Color." + "BLACK"))
        assertFalse(source.contains("Color." + "WHITE"))
        assertFalse(source.contains("0xFF" + "000000", ignoreCase = true))
        assertFalse(source.contains("0xFF" + "FFFFFF", ignoreCase = true))
        val hexColor = Regex("""#[0-9a-fA-F]{6}""")
        assertNull(hexColor.find(source))
    }
}
