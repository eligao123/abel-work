package org.mobileagent.v2.app.managed

import java.util.Locale

/** Fail-closed target package classes that can never be automated by managed mode. */
enum class ManagedPackageClass {
    NORMAL,
    FINANCIAL,
    AUTHENTICATOR,
    SYSTEM_CONTROL,
}

/**
 * Deterministic, local-only package classifier. Unknown or malformed names are never
 * treated as safe: malformed packages are rejected by [ManagedPhoneGate] with
 * INVALID_TARGET_PACKAGE, and sensitive package families are permanently prohibited.
 */
object ManagedPackageClassifier {
    private val PACKAGE_NAME = Regex("""^[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+$""")
    private const val MAX_PACKAGE_LENGTH = 128

    // WeChat hosts WeChat Pay (微信支付) inside com.tencent.mm, so it is classified as
    // financial fail-closed: payment red lines win even if a user tries to whitelist it.
    private val FINANCIAL_EXACT = setOf(
        "com.tencent.mm",
        "com.tencent.xin",
    )

    private val FINANCIAL_DISTINCTIVE = listOf(
        "alipay", "unionpay", "tenpay", "wechatpay", "wxpay", "paypal", "wallet",
        "icbc", "psbc", "spdb", "citic", "pingan", "chinamworld", "bocom", "cmbc", "bankcomm",
    )

    private val FINANCIAL_TOKENS = Regex("""(?:^|[._])(?:bank|banks|cmb|ccb|abc|boc|pay|payment)(?:[._]|$)""")

    private val AUTHENTICATOR_EXACT = setOf(
        "com.google.android.apps.authenticator2",
        "com.microsoft.authenticator",
        "com.authy.authy",
        "com.azure.authenticator",
        "org.fedorahosted.freeotp",
    )

    private val AUTHENTICATOR_TOKENS = Regex("""(?:^|[._])(?:authenticator|authy|totp|otp|2fa|mfa|steamguard)(?:[._0-9]|$)""")

    private val SYSTEM_CONTROL_EXACT = setOf(
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.settings",
        "com.android.vending",
    )

    private val SYSTEM_CONTROL_TOKENS = Regex(
        """(?:^|[._])(?:packageinstaller|permissioncontroller|installer|uninstaller|securitycenter|privacysettings|settings)(?:[._]|$)""",
    )

    fun normalizePackageName(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_PACKAGE_LENGTH) return null
        if (!PACKAGE_NAME.matches(trimmed)) return null
        return trimmed
    }

    fun isValidPackageName(raw: String): Boolean = normalizePackageName(raw) != null

    fun classify(packageName: String): ManagedPackageClass {
        val normalized = normalizePackageName(packageName) ?: return ManagedPackageClass.SYSTEM_CONTROL
        val lower = normalized.lowercase(Locale.ROOT)
        if (lower in FINANCIAL_EXACT ||
            FINANCIAL_DISTINCTIVE.any { lower.contains(it) } ||
            FINANCIAL_TOKENS.containsMatchIn(lower)
        ) {
            return ManagedPackageClass.FINANCIAL
        }
        if (lower in AUTHENTICATOR_EXACT || AUTHENTICATOR_TOKENS.containsMatchIn(lower)) {
            return ManagedPackageClass.AUTHENTICATOR
        }
        if (lower in SYSTEM_CONTROL_EXACT || SYSTEM_CONTROL_TOKENS.containsMatchIn(lower)) {
            return ManagedPackageClass.SYSTEM_CONTROL
        }
        return ManagedPackageClass.NORMAL
    }
}

/** Immutable policy inputs for one gate evaluation. */
data class ManagedPhoneGateState(
    val tier: ManagedPhoneTier = ManagedPhoneTier.OFF,
    val allowedPackages: Set<String> = emptySet(),
    val allowedActions: Set<ManagedActionKind> = emptySet(),
    val enabledReadOnlyActions: Set<ManagedActionKind> = ManagedActionKind.readOnlyKinds,
    val elderCare: Boolean = false,
    val emergencyStopKilled: Boolean = false,
    val nowMs: Long = 0L,
    val expiresAtMs: Long = 0L,
    val consecutiveFailures: Int = 0,
    val maxConsecutiveFailures: Int = ManagedPhoneGate.DEFAULT_MAX_CONSECUTIVE_FAILURES,
    val sessionTaintLocked: Boolean = false,
)

/**
 * Pure-Kotlin fail-closed gate for every managed action.
 *
 * Evaluation order: permanent red lines first (Elder Care mutual exclusion, emergency stop,
 * Gate 1 taint lock, circuit breaker, session TTL), then tier / package / action whitelists.
 * L0 only ever allows read-only actions; L1 allows mutating actions only when both the target
 * package and the action kind are whitelisted; every other case escalates to a human.
 */
object ManagedPhoneGate {
    const val DEFAULT_MAX_CONSECUTIVE_FAILURES = 3

    fun evaluate(state: ManagedPhoneGateState, request: ManagedActionRequest): ManagedGateResult {
        checkEnvironment(state)?.let { return it }

        if (request.actionKind.permanentlyProhibited) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_ACTION_KIND)
        }
        if (!ManagedPackageClassifier.isValidPackageName(request.targetPackage)) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.INVALID_TARGET_PACKAGE)
        }
        if (request.secureWindowActive) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_SECURE_WINDOW)
        }
        if (request.humanCheckRequired) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_HUMAN_CHECK)
        }
        if (request.otpOrAuthenticatorContext) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_OTP_CONTEXT)
        }
        when (ManagedPackageClassifier.classify(request.targetPackage)) {
            ManagedPackageClass.FINANCIAL ->
                return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_FINANCIAL_APP)
            ManagedPackageClass.AUTHENTICATOR ->
                return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_AUTHENTICATOR_APP)
            ManagedPackageClass.SYSTEM_CONTROL ->
                return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.PROHIBITED_SYSTEM_CONTROL_APP)
            ManagedPackageClass.NORMAL -> Unit
        }
        if (request.actionKind.mutating && request.unknownContactOutbound) {
            return ManagedGateResult(ManagedGateDecision.DENY, ManagedGateReason.UNKNOWN_CONTACT_OUTBOUND)
        }
        if (request.actionKind.readOnly) {
            return if (request.actionKind in state.enabledReadOnlyActions) {
                ManagedGateResult(ManagedGateDecision.ALLOW, ManagedGateReason.ALLOWED_READ_ONLY)
            } else {
                ManagedGateResult(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, ManagedGateReason.ACTION_NOT_IN_WHITELIST)
            }
        }
        if (state.tier == ManagedPhoneTier.L0_READ_ONLY_BUTLER) {
            return ManagedGateResult(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, ManagedGateReason.L0_MUTATING_REQUIRES_HUMAN)
        }
        val targetPackage = request.targetPackage.trim()
        if (targetPackage !in state.allowedPackages) {
            return ManagedGateResult(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, ManagedGateReason.PACKAGE_NOT_IN_WHITELIST)
        }
        if (request.actionKind !in state.allowedActions) {
            return ManagedGateResult(ManagedGateDecision.REQUIRE_HUMAN_APPROVAL, ManagedGateReason.ACTION_NOT_IN_WHITELIST)
        }
        return ManagedGateResult(ManagedGateDecision.ALLOW, ManagedGateReason.ALLOWED_WHITELISTED)
    }

    /** Environment-only red lines (used before dequeuing work and before each orchestrated step). */
    fun environmentDecision(state: ManagedPhoneGateState): ManagedGateResult =
        checkEnvironment(state) ?: ManagedGateResult(ManagedGateDecision.ALLOW, ManagedGateReason.ALLOWED_READ_ONLY)

    private fun checkEnvironment(state: ManagedPhoneGateState): ManagedGateResult? {
        if (state.elderCare) return deny(ManagedGateReason.ELDER_CARE_LOCKED)
        if (state.emergencyStopKilled) return deny(ManagedGateReason.ESTOP_KILLED)
        if (state.sessionTaintLocked) return deny(ManagedGateReason.GATE1_TAINT_LOCKED)
        val maxFailures = state.maxConsecutiveFailures.coerceAtLeast(1)
        if (state.consecutiveFailures >= maxFailures) return deny(ManagedGateReason.CIRCUIT_BREAKER_OPEN)
        if (state.tier == ManagedPhoneTier.OFF) return deny(ManagedGateReason.TIER_OFF)
        if (isExpired(state.expiresAtMs, state.nowMs)) return deny(ManagedGateReason.SESSION_EXPIRED)
        return null
    }

    fun isExpired(expiresAtMs: Long, nowMs: Long): Boolean = expiresAtMs <= 0L || nowMs >= expiresAtMs

    private fun deny(reason: ManagedGateReason) = ManagedGateResult(ManagedGateDecision.DENY, reason)
}