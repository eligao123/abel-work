package org.mobileagent.v2.app

import org.mobileagent.v2.kernel.ReasoningRouteDecision
import org.mobileagent.v2.kernel.ReasoningTier

enum class ReasoningEffort(val wireValue: String?) {
    DEFAULT(null),
    NONE("none"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    MINIMAL("minimal"),
    AUTO(null);

    val displayLabel: String
        get() = when (this) {
            DEFAULT, NONE -> "关闭"
            MINIMAL -> "极简"
            LOW -> "低"
            MEDIUM -> "中"
            HIGH -> "高"
            AUTO -> "自动"
        }

    val diagnosticLabel: String
        get() = wireValue ?: name.lowercase()

    fun toPolicyTierOrNull(): ReasoningTier? = when (this) {
        MINIMAL -> ReasoningTier.MINIMAL
        LOW -> ReasoningTier.LOW
        MEDIUM -> ReasoningTier.MEDIUM
        HIGH -> ReasoningTier.HIGH
        DEFAULT, NONE, AUTO -> null
    }

    companion object {
        fun fromPolicyTier(tier: ReasoningTier): ReasoningEffort = when (tier) {
            ReasoningTier.MINIMAL -> MINIMAL
            ReasoningTier.LOW -> LOW
            ReasoningTier.MEDIUM -> MEDIUM
            ReasoningTier.HIGH -> HIGH
        }

        /**
         * Resolves the final outbound ReasoningEffort from PolicyEngine's decision (which already
         * incorporates explicit overrides, the 75% soft-warning cap, and the single-task HIGH cap).
         *
         * DEFAULT omits the `reasoning_effort` field completely so standard non-reasoning models
         * (such as gpt-4o-mini or OpenAI-compatible gateways) never fail with HTTP 400.
         * AUTO delegates per-step tiering to PolicyEngine.
         */
        fun resolveOutbound(
            userLocked: ReasoningEffort,
            decision: ReasoningRouteDecision,
        ): ReasoningEffort = when (userLocked) {
            DEFAULT -> DEFAULT
            NONE -> NONE
            AUTO, MINIMAL, LOW, MEDIUM, HIGH -> fromPolicyTier(decision.tier)
        }

        /**
         * Resolves AUTO for non-Mode1 background work where PolicyEngine per-step routing is not
         * available. Explicit user choices are never reinterpreted. DEFAULT remains an explicit
         * legacy "omit the field" value so older saved configurations keep their prior behavior.
         */
        fun resolveForBackgroundTask(
            configured: ReasoningEffort,
            mode: BackgroundReasoningMode,
        ): ReasoningEffort = when (configured) {
            AUTO -> mode.autoEffort
            DEFAULT, NONE, MINIMAL, LOW, MEDIUM, HIGH -> configured
        }
    }
}

enum class BackgroundReasoningMode(val autoEffort: ReasoningEffort) {
    FAST(ReasoningEffort.LOW),
    STANDARD(ReasoningEffort.MEDIUM),
    DEEP(ReasoningEffort.HIGH),
    WEB_RESEARCH(ReasoningEffort.MEDIUM),
    SYNTHESIS(ReasoningEffort.MEDIUM),
}
