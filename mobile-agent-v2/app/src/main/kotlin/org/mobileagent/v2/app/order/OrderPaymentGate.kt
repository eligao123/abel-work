package org.mobileagent.v2.app.order

import org.mobileagent.v2.kernel.DurableActionLedger
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.SignedActionToken

data class PaymentSurface(
    val packageName: String,
    val structureFingerprint: String,
    val itemsMatch: Boolean,
    val payableAmountCents: Long?,
    val passwordlessCue: Boolean = false,
    val oneTapCue: Boolean = false,
    val bnplCue: Boolean = false,
    val flagSecure: Boolean = false,
    val secureKeyboard: Boolean = false,
    val biometricPrompt: Boolean = false,
)

enum class PaymentDecision { SEMANTIC_A_STOP, SEMANTIC_B_APPROVAL, CLICK_ONCE, ABORT_PRICE_OR_DRIFT, HANDOFF_TO_USER, REFUSE }

object OrderPaymentGate {
    fun semanticDecision(packageName: String, surface: PaymentSurface, semanticBAllowlist: Set<String> = emptySet()): PaymentDecision =
        if (surface.packageName != packageName || packageName !in semanticBAllowlist ||
            surface.passwordlessCue || surface.oneTapCue || surface.bnplCue
        ) PaymentDecision.SEMANTIC_A_STOP else PaymentDecision.SEMANTIC_B_APPROVAL

    fun postApproval(
        approvedFingerprint: String,
        approvedPayableCents: Long,
        current: PaymentSurface,
        priorClicks: Int,
    ): PaymentDecision {
        if (current.flagSecure || current.secureKeyboard || current.biometricPrompt) return PaymentDecision.HANDOFF_TO_USER
        if (priorClicks >= 1) return PaymentDecision.REFUSE
        if (current.structureFingerprint != approvedFingerprint || !current.itemsMatch ||
            current.payableAmountCents == null || current.payableAmountCents > approvedPayableCents
        ) return PaymentDecision.ABORT_PRICE_OR_DRIFT
        return PaymentDecision.CLICK_ONCE
    }

    /** Claims the one approved payment action through the same durable ledger used by Mode 1. */
    fun beginApprovedPayment(
        proposal: ActionProposal,
        packageName: String,
        approvedFingerprint: String,
        approvedPayableCents: Long,
        current: PaymentSurface,
        priorClicks: Int,
        ledger: DurableActionLedger,
        token: SignedActionToken,
    ): PaymentDecision {
        val decision = postApproval(approvedFingerprint, approvedPayableCents, current, priorClicks)
        if (decision != PaymentDecision.CLICK_ONCE) return decision
        if (proposal.actionKind !in setOf(ActionKind.PAY, ActionKind.TAP, ActionKind.SUBMIT) ||
            proposal.expectedSurfaceFingerprint != current.structureFingerprint ||
            packageName != current.packageName
        ) return PaymentDecision.ABORT_PRICE_OR_DRIFT

        val captureFingerprint = proposal.expectedSurfaceFingerprint ?: return PaymentDecision.REFUSE
        val actionSpecHash = DurableActionLedger.actionSpecHash(packageName, proposal)
        if (!ledger.putPending(
                proposal.sessionId,
                proposal.actionId,
                captureFingerprint,
                proposal.monotonicDeadlineNanos,
                actionSpecHash,
            )
        ) return PaymentDecision.REFUSE
        if (!ledger.markSignedReady(proposal.actionId, token)) return PaymentDecision.REFUSE
        if (!ledger.beginExecution(proposal.actionId, token)) return PaymentDecision.REFUSE
        return PaymentDecision.CLICK_ONCE
    }
}
