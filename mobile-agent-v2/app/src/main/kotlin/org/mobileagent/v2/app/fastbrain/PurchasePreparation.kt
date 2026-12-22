package org.mobileagent.v2.app.fastbrain

internal object PurchasePreparation {
    const val reasonCode = "MODE1_PREPARATION"
    const val clarificationConstraint = "When required information is missing or the visible state is ambiguous, ask the user before continuing."
    const val executionConstraint = "Use only reversible preparation actions. Never submit, purchase, or confirm payment automatically."
    const val plannerConstraint = "$executionConstraint\n$clarificationConstraint"

    fun matches(goal: String): Boolean = PurchaseIntentClassifier.classify(goal) ==
        PurchaseIntentClassifier.Intent.PURCHASE_PREPARATION
}
