package org.mobileagent.v2.app.world

import org.mobileagent.v2.app.Mode1Capture
import org.mobileagent.v2.app.PaymentAuthSurfaceDetector
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.WindowSecurityState
import java.text.Normalizer
import java.util.Locale

object WorldLedgerSanitizer {
    const val PROTECTED_AUTH_SURFACE = "[PROTECTED_AUTH_SURFACE]"
    const val TAINTED_DROPPED = "[TAINTED_DROPPED]"
    private const val UI_LIMIT = 2_048
    private val entryIdFormat =
        Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val standardUuidFormat =
        Regex("(?i)[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val fingerprintFormat = Regex("[0-9a-f]{32,128}")
    private val operationalCode = Regex("[A-Z][A-Z_0-9]{0,63}")
    private val packageFormat = Regex("[a-zA-Z_][a-zA-Z0-9_]*(?:\\.[a-zA-Z_][a-zA-Z0-9_]*)*")
    private val typeTargetFormat = Regex("TEXT\\(len=(0|[1-9][0-9]{0,9})\\)(?: role=([a-z_]+))?")
    private val invisible = Regex("\\p{Cf}")
    private val surfaceMarker = Regex("(?i)(?:<|&lt;)\\s*/?\\s*SURFACE_DATA_")
    private val privateKey =
        Regex("(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*?(?:-----END [A-Z0-9 ]*PRIVATE KEY-----|\\z)")
    private val bareApiKey = Regex("(?i)(?<![a-z0-9_])(?:sk-[a-z0-9_-]+|AIza[a-z0-9_-]{8,})")
    private val contextualSecret = Regex(
        """(?i)(?:(?:密码|密钥|安全码|口令)\s*(?:(?:是|为)\s*[:=]?|[:=])|(?<![A-Za-z0-9])(?:password|passcode|pin|secret|token|cvv|ssn|api[_ -]?key|access[_ -]?token)\s*(?:[:=]|\s+is\b\s*[:=]?))\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\r\n,;|]+)""",
    )
    private val spacedOtp = Regex(
        """(?i)(?:(?<![a-z0-9])(?:otp|verification\s*code|one[- ]time\s*(?:code|password|pin))|(?:短信)?验证码(?:是|为)?)\s*[:=]?\s*(?:\d[ -]?){4,8}(?!\d)""",
    )
    private val internationalPhoneOrCard = Regex(
        """(?<!\d)(?:\d[ .()-]*+){13,19}[Xx]?(?!\d)|(?<![A-Za-z0-9])(?:\+?\d[ .()-]*)?(?:\(\d{2,4}\)[ .-]*|\d{2,4}[ .-]*)\d{3,4}[ .-]*\d{3,5}(?!\d)""",
    )
    private val semanticRoles = setOf(
        "button", "checkbox", "edit_text", "editable", "input", "link", "list", "list_item", "menu",
        "radio_button", "scrollable", "search", "search_input", "switch", "tab", "text", "text_field", "toggle", "toolbar",
    )

    internal data class Observation(
        val packageName: String,
        val fingerprint: String?,
        val nodeCount: Int?,
        val rawBytes: Int?,
        val dehydratedBytes: Int?,
        val summary: String?,
        val tainted: Boolean,
    )

    internal fun observe(
        capture: Mode1Capture,
        gate1: Gate1TaintScanner,
        firewall: DehydrationFirewall,
        inPaymentFlow: Boolean,
    ): Observation {
        val surface = capture.surface
        val tainted = !gate1.scan(surface, capture.rawTextBytes).slowBrainInvocationsAllowed
        if (surface.effectiveWindowSecurityState == WindowSecurityState.SUSPECTED_PROTECTED ||
            PaymentAuthSurfaceDetector.detectAuthSurface(surface, inPaymentFlow) != null
        ) {
            return Observation(surface.packageName, null, null, null, null, PROTECTED_AUTH_SURFACE, tainted)
        }
        if (tainted) {
            return Observation(surface.packageName, surface.surfaceFingerprint, surface.nodes.size, null, null, null, true)
        }
        val dehydrated = firewall.dehydrate(surface)
        // The structure is sufficient to locate a target. Screen text can contain
        // input echoed outside the editable node, so it is omitted from the ledger.
        val structure = dehydrated.nodes.asSequence().take(48).joinToString(" | ") { node ->
            val role = safeRole(node) ?: "node"
            val flags = buildString {
                if (node.clickable) append(" clickable")
                if (node.editable) append(" editable")
                if (node.scrollable) append(" scrollable")
                if (node.selected) append(" selected")
            }
            with(node.bounds) { "$role$flags [$left,$top,$right,$bottom]" }
        }
        return Observation(
            surface.packageName, surface.surfaceFingerprint, surface.nodes.size,
            capture.rawTextBytes.size, dehydrated.payload.toByteArray(Charsets.UTF_8).size, structure, false,
        )
    }

    internal fun actionTarget(proposal: ActionProposal, surface: ObservedSurface?): String? {
        val node = proposal.nodeId?.let { surface?.nodeById(it) }
        val role = safeRole(node)
        if (proposal.actionKind == ActionKind.TYPE_TEXT) {
            return "TEXT(len=${proposal.text?.length ?: 0}) role=${role ?: "input"}"
        }
        if (proposal.actionKind == ActionKind.LAUNCH_APP) return launchTarget(proposal.metadata["packageName"])
        val x = proposal.xPx
        val y = proposal.yPx
        if (x != null && y != null) return "xy=($x,$y)"
        if (node == null) return null
        return with(node.bounds) { "${role ?: "node"} [$left,$top,$right,$bottom]" }
    }

    internal fun launchTarget(value: String?): String? = packageName(value)?.let { "pkg=$it" }

    private fun safeRole(node: PrunedNode?): String? =
        node?.semanticRole?.takeIf(semanticRoles::contains) ?: "input".takeIf { node?.editable == true }

    fun sanitize(record: WorldTransitionRecord): WorldTransitionRecord {
        require(entryIdFormat.matches(record.entryId)) { "invalid world transition entry identifier" }
        val plan = record.taskPlan
        val outcome = code(record.outcomeCode) ?: "UNKNOWN"
        val gate1 = code(record.gate1Status) ?: "NOT_RUN"
        val tainted = record.tainted || gate1 != "PASS" || outcome == "BLOCKED_PROMPT_INJECTION" ||
            listOfNotNull(
                record.beforeUiSummary, record.afterUiSummary, record.actionTargetSummary,
                plan.planGoalSummary, plan.activeStepTitle, plan.activeTargetApp,
            ).any(Gate1TaintScanner::containsTaint)
        val beforeProtected = outcome == "AUTH_REQUIRED" || record.beforeUiSummary == PROTECTED_AUTH_SURFACE
        val afterProtected = outcome == "AUTH_REQUIRED" || record.afterUiSummary == PROTECTED_AUTH_SURFACE
        val keepText = !tainted && !beforeProtected && !afterProtected
        val beforePackage = packageName(record.beforePackage)
        val afterPackage = packageName(record.afterPackage)
        val beforeFingerprint = fingerprint(record.beforeSurfaceFingerprint).takeUnless { beforeProtected }
        val afterFingerprint = fingerprint(record.afterSurfaceFingerprint).takeUnless { afterProtected }
        val beforeNodes = record.beforeNodeCount.takeUnless { beforeProtected }
        val afterNodes = record.afterNodeCount.takeUnless { afterProtected }
        val actionKind = code(record.actionKind)
        val packageChanged = beforePackage != null && afterPackage != null && beforePackage != afterPackage
        val surfaceChanged = packageChanged ||
            (beforeFingerprint != null && afterFingerprint != null && beforeFingerprint != afterFingerprint)
        val delta = buildList {
            if (packageChanged) add("pkg:$beforePackage->$afterPackage")
            if (beforeNodes != null && afterNodes != null && beforeNodes != afterNodes) {
                add("nodes:$beforeNodes->$afterNodes")
            }
            if (beforeFingerprint != null && afterFingerprint != null && beforeFingerprint != afterFingerprint) {
                add("fingerprint:changed")
            }
        }.joinToString(" | ")
        return record.copy(
            contentHash = "",
            prevEntryHash = "",
            sessionId = cleanIdentifier(record.sessionId, 120).orEmpty(),
            taskId = cleanIdentifier(record.taskId, 120).orEmpty(),
            taskPlan = plan.copy(
                planGoalSummary = clean(plan.planGoalSummary, 256).takeIf { keepText && actionKind != "TYPE_TEXT" },
                activeStepTitle = clean(plan.activeStepTitle, 128).takeIf { keepText && actionKind != "TYPE_TEXT" },
                activeStepStatus = code(plan.activeStepStatus),
                activeTargetApp = clean(plan.activeTargetApp, 120).takeIf { keepText && actionKind != "TYPE_TEXT" },
                lastRecoveryReason = code(plan.lastRecoveryReason),
            ),
            beforePackage = beforePackage,
            beforeSurfaceFingerprint = beforeFingerprint,
            beforeNodeCount = beforeNodes,
            beforeRawBytes = record.beforeRawBytes.takeUnless { beforeProtected },
            beforeDehydratedBytes = record.beforeDehydratedBytes.takeUnless { beforeProtected },
            beforeUiSummary = summary(record.beforeUiSummary, beforeProtected, tainted),
            actionId = cleanIdentifier(record.actionId, 120),
            actionKind = actionKind,
            actionTargetSummary = when {
                !keepText -> null
                actionKind == "TYPE_TEXT" -> typeTarget(record.actionTargetSummary)
                else -> clean(record.actionTargetSummary, 192)
            },
            gate1Status = gate1,
            gate2Status = code(record.gate2Status),
            riskLevel = code(record.riskLevel),
            afterPackage = afterPackage,
            afterSurfaceFingerprint = afterFingerprint,
            afterNodeCount = afterNodes,
            afterUiSummary = summary(record.afterUiSummary, afterProtected, tainted),
            outcomeCode = outcome,
            surfaceChanged = surfaceChanged,
            packageChanged = packageChanged,
            transitionDeltaSummary = delta,
            tainted = tainted,
        )
    }

    private fun summary(value: String?, protected: Boolean, tainted: Boolean): String? = when {
        tainted -> TAINTED_DROPPED
        protected -> PROTECTED_AUTH_SURFACE
        else -> clean(value, UI_LIMIT)
    }

    private fun typeTarget(value: String?): String? {
        val match = value?.let(typeTargetFormat::matchEntire) ?: return null
        val length = match.groupValues[1].toIntOrNull() ?: return null
        val role = match.groupValues[2].takeIf(semanticRoles::contains) ?: "input"
        return "TEXT(len=$length) role=$role"
    }

    private fun code(value: String?): String? = clean(value, 64)?.takeIf(operationalCode::matches)

    private fun packageName(value: String?): String? =
        value?.takeIf { it.length <= 120 && packageFormat.matches(it) && clean(it, 120) == it }

    private fun fingerprint(value: String?): String? =
        value?.takeIf(fingerprintFormat::matches) ?: clean(value, 120)

    /**
     * Identifiers such as session/task/action IDs are frequently standard UUIDs whose digit groups
     * look like phone/card numbers to [internationalPhoneOrCard]. A strict UUID is returned as-is
     * (lowercased); anything else still goes through the full [clean] redaction pipeline.
     */
    fun cleanIdentifier(value: String?, limit: Int): String? {
        if (value == null) return null
        val trimmed = Normalizer.normalize(value, Normalizer.Form.NFKC).replace(invisible, "").trim()
        if (standardUuidFormat.matches(trimmed)) return trimmed.lowercase(Locale.ROOT)
        return clean(value, limit)
    }

    private fun clean(value: String?, limit: Int): String? {
        if (value == null) return null
        val normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).replace(invisible, "")
        // A malformed or escaped surface wrapper can still contain a private page.
        if (surfaceMarker.containsMatchIn(normalized)) return "[REDACTED_SURFACE]"
        val plain = SensitiveTextRedactor.stripSurfaceMarkup(normalized)
        val redacted = SensitiveTextRedactor.redact(
            plain.replace(privateKey, "[REDACTED_KEY]")
                .replace(contextualSecret, "[REDACTED_SECRET]")
                .replace(spacedOtp, "[REDACTED_OTP]")
                .replace(bareApiKey, "[REDACTED_KEY]")
                .replace(internationalPhoneOrCard, "[REDACTED_NUMBER]"),
        )
        // Round-trip invalid UTF-16 before hashing or writing to SQLite.
        val text = redacted.toByteArray(Charsets.UTF_8).toString(Charsets.UTF_8)
        if (text.length <= limit) return text
        val end = if (text[limit - 1].isHighSurrogate()) limit - 1 else limit
        return text.substring(0, end)
    }
}
