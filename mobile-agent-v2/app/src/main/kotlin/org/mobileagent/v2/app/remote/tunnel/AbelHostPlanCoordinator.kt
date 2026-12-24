package org.mobileagent.v2.app.remote.tunnel

import java.security.MessageDigest
import java.util.Locale

internal enum class PlanDispatchTarget {
    HOST_GATHER_BROADCAST,
    LOCAL_DECOMPOSER,
}

/**
 * Context-aware plan routing. Only paired hosts may receive gather/broadcast planning, and even
 * then only when the goal touches host-side repository/code/build/test/PR work. Everyday phone
 * assistant multi-step tasks stay on the local decomposer.
 */
internal object AbelPlanDispatchPolicy {
    private val EN_HOST_SIGNAL = Regex(
        """(?i)(?<![A-Za-z0-9_])(?:repos?(?:itory)?|codebases?|source\s*code|architectures?|arch|files?|builds?|compile|gradle|cargo|unit\s*tests?|tests?|pr|pull\s*requests?|merge\s*requests?|modules?|worktrees?|rust|kotlin|java|python|typescript|javascript|android|ios|sdk|git|branches?|commits?|refactor|bugfix|apis?|endpoints?|functions?|classes|packages?|dependenc(?:y|ies)|lint|ci|pipelines?|schema|migrations?|manifests?|scripts?)(?![A-Za-z0-9_])""",
    )

    private val ZH_HOST_SIGNALS = listOf(
        "仓库", "代码", "源码", "源代码", "项目", "架构", "文件", "目录", "构建",
        "编译", "单测", "单元测试", "测试", "分支", "提交", "合并", "模块",
        "工作树", "工程", "依赖", "重构", "接口", "函数", "脚本", "打包",
        "版本库", "代码审查", "技术方案", "修 bug", "修复bug",
    )

    fun resolve(goal: String, hasPairedHost: Boolean): PlanDispatchTarget {
        if (!hasPairedHost) return PlanDispatchTarget.LOCAL_DECOMPOSER
        val normalized = goal.trim()
        if (normalized.isEmpty()) return PlanDispatchTarget.LOCAL_DECOMPOSER
        val hasHostSignal = ZH_HOST_SIGNALS.any { normalized.contains(it) } ||
            EN_HOST_SIGNAL.containsMatchIn(normalized)
        return if (hasHostSignal) {
            PlanDispatchTarget.HOST_GATHER_BROADCAST
        } else {
            PlanDispatchTarget.LOCAL_DECOMPOSER
        }
    }
}

internal enum class HostPlanApprovalState {
    PENDING,
    SUBMITTING,
    APPROVED_EXECUTING,
    DENIED,
}

/**
 * Monotonic UI state for `plan.event` frames. Frames from another plan or with a non-increasing
 * sequence are ignored; the last valid frozen artifact survives later frames without one, and
 * detail text is always redacted and sanitized before display.
 */
internal data class HostPlanProgressUiState(
    val planId: String? = null,
    val lastSequence: Long = -1L,
    val stage: PlanStage? = null,
    val hop: Int = 0,
    val privacyMode: PlanPrivacyMode? = null,
    val quorumDegraded: Boolean = false,
    val seats: List<HostPlanSeatProgress> = emptyList(),
    val detail: String = "",
    val packSha256: String? = null,
    val workspaceRev: String? = null,
    val frozenArtifact: FrozenPlanArtifact? = null,
    val errorCode: String? = null,
    val approvalState: HostPlanApprovalState = HostPlanApprovalState.PENDING,
) {
    fun reduce(event: HostPlanStreamEvent): HostPlanProgressUiState =
        reduceHostPlanProgress(this, event)

    fun apply(event: HostPlanStreamEvent): HostPlanProgressUiState = reduce(event)

    fun applyEvent(event: HostPlanStreamEvent): HostPlanProgressUiState = reduce(event)

    companion object {
        fun initial(planId: String? = null): HostPlanProgressUiState =
            HostPlanProgressUiState(planId = planId)
    }
}

internal object HostPlanProgressReducer {
    fun reduce(current: HostPlanProgressUiState, event: HostPlanStreamEvent): HostPlanProgressUiState =
        reduceHostPlanProgress(current, event)
}

internal fun reduceHostPlanProgress(
    current: HostPlanProgressUiState,
    event: HostPlanStreamEvent,
): HostPlanProgressUiState {
    val eventPlanId = event.planId.trim()
    if (eventPlanId.isEmpty()) return current
    if (current.planId != null && current.planId != eventPlanId) return current
    if (event.sequence < 0L || event.sequence <= current.lastSequence) return current
    if (event.hop != 0 && event.hop != 1) return current

    val validArtifact = sanitizeFrozenArtifact(event.frozenArtifact, eventPlanId)
    val safeDetail = AbelWorkTunnelCopy.sanitizeDisplayText(
        redactFeedbackText(event.detail),
        PLAN_DETAIL_MAX_CHARS,
    )
    val nextArtifact = validArtifact ?: current.frozenArtifact
    val nextApprovalState = if (validArtifact != null && validArtifact.approvalId != current.frozenArtifact?.approvalId) {
        HostPlanApprovalState.PENDING
    } else {
        current.approvalState
    }
    return current.copy(
        planId = eventPlanId,
        lastSequence = event.sequence,
        stage = event.stage,
        hop = event.hop,
        privacyMode = event.privacyMode,
        quorumDegraded = event.quorumDegraded,
        seats = event.seats.toList(),
        detail = safeDetail,
        packSha256 = event.packSha256?.takeIf { it.isNotBlank() } ?: current.packSha256,
        workspaceRev = event.workspaceRev?.takeIf { it.isNotBlank() } ?: current.workspaceRev,
        frozenArtifact = nextArtifact,
        errorCode = event.errorCode?.takeIf { it.isNotBlank() } ?: current.errorCode,
        approvalState = nextApprovalState,
    )
}

private const val PLAN_DETAIL_MAX_CHARS = 240

private fun sanitizeFrozenArtifact(
    candidate: FrozenPlanArtifact?,
    eventPlanId: String,
): FrozenPlanArtifact? {
    if (candidate == null) return null
    if (candidate.planId != eventPlanId) return null
    if (
        candidate.sessionId.isBlank() || candidate.goal.isBlank() ||
        candidate.workspaceRev.isBlank() || candidate.packSha256.isBlank() ||
        candidate.artifactSha256.isBlank() || candidate.approvalId.isBlank() ||
        candidate.nonce.isBlank() || candidate.dataEgressScope.isBlank()
    ) {
        return null
    }
    if (candidate.expiresAtMs < 0L || candidate.ledgerSeqId < 0L || candidate.createdMs < 0L) {
        return null
    }
    return candidate
}

/**
 * `SHA256("plan-v1|" + plan_id + "|" + pack_sha256 + "|" + artifact_sha256 + "|" + workspace_rev)`
 * encoded as lowercase hex over UTF-8 bytes.
 */
internal fun computePlanIntentHash(artifact: FrozenPlanArtifact): String {
    validatePlanCanonicalField(artifact.planId, "plan_id")
    validatePlanCanonicalField(artifact.packSha256, "pack_sha256")
    validatePlanCanonicalField(artifact.artifactSha256, "artifact_sha256")
    validatePlanCanonicalField(artifact.workspaceRev, "workspace_rev")
    val material = buildString {
        append("plan-v1|")
        append(artifact.planId).append('|')
        append(artifact.packSha256).append('|')
        append(artifact.artifactSha256).append('|')
        append(artifact.workspaceRev)
    }
    val digest = MessageDigest.getInstance("SHA-256")
        .digest(material.toByteArray(Charsets.UTF_8))
    return digest.joinToString(separator = "") { byte ->
        String.format(Locale.ROOT, "%02x", byte.toInt() and 0xFF)
    }
}

internal fun buildSignedPlanApproveRequest(
    artifact: FrozenPlanArtifact,
    decision: String,
    nowMs: Long,
    signer: ApprovalSignatureProvider,
): HostPlanApproveRequest {
    if (decision !in PLAN_APPROVAL_DECISIONS) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划审批决定无效")
    }
    validatePlanCanonicalField(artifact.planId, "plan_id")
    validatePlanCanonicalField(artifact.approvalId, "approval_id")
    validatePlanCanonicalField(artifact.nonce, "nonce")
    validatePlanCanonicalField(artifact.workspaceRev, "workspace_rev")
    validatePlanCanonicalField(artifact.packSha256, "pack_sha256")
    validatePlanCanonicalField(artifact.artifactSha256, "artifact_sha256")
    validatePlanCanonicalField(artifact.dataEgressScope, "data_egress_scope")
    if (artifact.expiresAtMs < 0L || artifact.ledgerSeqId < 0L || nowMs < 0L) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划审批时间或序号无效")
    }
    if (artifact.privacyMode == PlanPrivacyMode.LOCAL_BLOCKED_NO_BACKEND && decision == "approve") {
        throw AbelTunnelException(
            AbelTunnelErrors.INVALID_REQUEST,
            "当前已阻断云端外发，禁止签署放行计划",
        )
    }
    if (nowMs >= artifact.expiresAtMs) {
        throw AbelTunnelException(AbelTunnelErrors.ERR_APPROVAL_EXPIRED, "本次计划审批已过期，请重新检查")
    }
    val intentHash = computePlanIntentHash(artifact)
    val payload = AbelApprovalSigner.buildCanonicalApprovalPayload(
        approvalId = artifact.approvalId,
        intentHash = intentHash,
        workspaceBaseRev = artifact.workspaceRev,
        dataEgressScope = artifact.dataEgressScope,
        nonce = artifact.nonce,
        expiresAtMs = artifact.expiresAtMs,
        ledgerSeqId = artifact.ledgerSeqId,
        decision = decision,
    )
    val signed = try {
        signer.sign(payload)
    } catch (e: AbelTunnelException) {
        throw e
    } catch (e: Exception) {
        throw AbelTunnelException(
            AbelTunnelErrors.ERR_SIGNATURE_INVALID,
            "计划审批签名失败，请重试",
            e,
        )
    }
    val signature = signed.signatureDerBase64.trim()
    if (signature.isEmpty()) {
        throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "计划审批签名结果无效")
    }
    val pubkey = signed.pubkeySpkiBase64?.trim()?.takeIf { it.isNotEmpty() }
    if (signed.pubkeySpkiBase64 != null && pubkey == null) {
        throw AbelTunnelException(AbelTunnelErrors.ERR_SIGNATURE_INVALID, "计划审批公钥结果无效")
    }
    return HostPlanApproveRequest(
        planId = artifact.planId,
        approvalId = artifact.approvalId,
        decision = decision,
        nonce = artifact.nonce,
        expiresAtMs = artifact.expiresAtMs,
        signatureDerB64 = signature,
        pubkeySpkiB64 = pubkey,
        isStrongBoxBacked = signed.isStrongBoxBacked,
    )
}

private val PLAN_APPROVAL_DECISIONS = setOf("approve", "deny")

private fun validatePlanCanonicalField(value: String, field: String) {
    if (value.isBlank()) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划审批字段 $field 不能为空")
    }
    if (value.any { ch -> ch.isISOControl() || ch == '\u2028' || ch == '\u2029' }) {
        throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "规划审批字段 $field 含非法字符")
    }
}
