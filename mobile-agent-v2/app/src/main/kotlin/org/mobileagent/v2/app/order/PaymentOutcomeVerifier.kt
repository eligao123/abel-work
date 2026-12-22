package org.mobileagent.v2.app.order

object PaymentOutcomeVerifier {
    fun classify(successCue: Boolean, failureCue: Boolean): PaymentOutcome = when {
        successCue && !failureCue -> PaymentOutcome.SUCCESS
        failureCue && !successCue -> PaymentOutcome.FAILED
        else -> PaymentOutcome.UNKNOWN
    }

    fun mayRetry(outcome: PaymentOutcome): Boolean = false
}
