package org.mobileagent.v2.app.tool.approval

import android.app.Activity
import java.lang.ref.WeakReference
import org.mobileagent.v2.app.AndroidBiometricTokenSigner
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.L2ApprovalActivity
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceActivityBridge
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceAttemptKey
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceEntry

/** Bridges background tool dispatch to the foreground Activity's StrongBox approval prompt. */
class AndroidHighRiskApprovalBroker(
    private val foregroundActivity: () -> Activity?,
    private val signerProvider: () -> AndroidBiometricTokenSigner,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val timeoutMillis: Long = 120_000L,
    private val approvalVoiceBridge: ApprovalVoiceActivityBridge? = null,
) : HighRiskApprovalBroker {
    override fun request(binding: HighRiskApprovalBinding): HighRiskApprovalCredential? {
        if (!binding.isValid() || emergencyStopBus.isKilled()) return null
        val activity = runCatching { foregroundActivity() }.getOrNull() ?: return null
        val activityReference = WeakReference(activity)
        val host = activityReference.get()?.takeUnless { it.isDestroyed || it.isFinishing } ?: return null
        val voiceBridge = approvalVoiceBridge ?: return null
        val remainingMillis = (binding.deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
        if (remainingMillis == 0L) return null
        val voiceAttempt = voiceBridge.begin(
            ApprovalVoiceAttemptKey(ApprovalVoiceEntry.HIGH_RISK_BINDING, binding.callId),
            binding.bindingDigestSha256(),
            android.os.SystemClock.elapsedRealtimeNanos() +
                java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(minOf(timeoutMillis, remainingMillis)),
        ) ?: return null
        val voiceGateAttempt = if (voiceAttempt.isVoiceGateEnabled()) {
            voiceAttempt
        } else {
            if (!voiceAttempt.legacyBiometricAllowed()) {
                voiceAttempt.cancel()
                return null
            }
            voiceAttempt.cancel()
            null
        }
        var approved = false
        return try {
            val signer = runCatching(signerProvider).getOrNull() ?: return null
            if (runCatching { signer.attestationTier != "STRONGBOX" }.getOrDefault(true)) return null
            val credential = L2ApprovalActivity.awaitHighRiskApproval(
                activity = host,
                signer = signer,
                binding = binding,
                timeoutMillis = timeoutMillis,
                launcher = host,
                voiceAttempt = voiceGateAttempt,
            ) ?: return null
            if (emergencyStopBus.isKilled() || credential.hardwareTier != ApprovalHardwareTier.STRONGBOX ||
                !credential.binding.canonicalPayload().contentEquals(binding.canonicalPayload()) ||
                !credential.token.payload.contentEquals(binding.canonicalPayload())
            ) return null
            approved = true
            credential
        } finally {
            voiceGateAttempt?.cancel()
            runCatching {
                org.mobileagent.v2.app.TaskRuntime.get(host).submitLatestTrajectoryFeedback(
                    if (approved) org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.L2_APPROVED
                    else org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.L2_REJECTED,
                )
            }
        }
    }
}
