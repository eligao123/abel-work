package org.mobileagent.v2.app

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.WindowSecurityState

internal class PaymentContextTracker {
    private var paymentContextPackage: String? = null
    private var lastOrdinaryStep: Int? = null

    val inPaymentContext: Boolean get() = paymentContextPackage != null

    fun enter(surface: ObservedSurface) {
        paymentContextPackage = surface.packageName
        lastOrdinaryStep = null
    }

    fun clear() {
        paymentContextPackage = null
        lastOrdinaryStep = null
    }

    fun observe(surface: ObservedSurface, step: Int) {
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED) return
        if (PaymentAuthSurfaceDetector.isPaymentFlowSurface(surface)) {
            enter(surface)
            return
        }
        val origin = paymentContextPackage ?: return
        if (surface.nodes.size <= 1 ||
            (surface.packageName != origin && surface.packageName.lowercase() in PAYMENT_CHANNELS) ||
            PaymentAuthSurfaceDetector.detectAuthSurface(surface, inPaymentFlow = false) != null
        ) return
        // The action recapture is part of the same step and cannot advance the streak.
        if (surface.packageName != origin || lastOrdinaryStep == step - 1) {
            clear()
        } else {
            lastOrdinaryStep = step
        }
    }

    private companion object {
        val PAYMENT_CHANNELS = setOf(
            "com.eg.android.alipaygphone",
            "com.tencent.mm",
            "com.unionpay",
            "com.google.android.apps.walletnfcrel",
            "com.paypal.android.p2pmobile",
        )
    }
}
