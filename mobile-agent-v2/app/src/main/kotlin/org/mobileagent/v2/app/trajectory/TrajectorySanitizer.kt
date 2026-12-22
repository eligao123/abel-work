package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec

object TrajectoryPiiScrubber {
    private val rules = listOf(
        "PHONE" to Regex("(?<!\\d)(?:\\+?1[ .-]?)?(?:\\(?\\d{3}\\)?[ .-]?)\\d{3}[ .-]?\\d{4}(?!\\d)"),
        "EMAIL" to Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
        "ID_OR_CARD" to Regex("(?<!\\d)(?:\\d[ -]?){15,18}(?!\\d)"),
        "IP" to Regex("\\b(?:\\d{1,3}\\.){3}\\d{1,3}\\b"),
        "HOME_PATH" to Regex("/(?:home|Users)/[^/\\s]+"),
        "URL" to Regex("(?i)\\bhttps?://[^\\s\"<>]+"),
    )
    fun scrub(input: String, max: Int, flags: MutableSet<String>): String {
        var out = input
        rules.forEach { (name, regex) -> out = regex.replace(out) { flags += name; "[REDACTED_$name]" } }
        if (out.length > max) { out = out.take(max); flags += "TRUNCATED" }
        return out
    }
}


/** Defense in depth at persistence and export boundaries, independent of runtime secret injection. */
internal object TrajectoryPersistability {
    private val forbidden = listOf(
        Regex("(?i)\\bAuthorization\\s*[:=]\\s*[^\\s,;]+"),
        Regex("(?i)\\b(?:api[_-]?key|shared[_-]?key)\\s*[:=]\\s*[^\\s,;]+"),
        Regex("(?i)\\bBearer\\s+[^\\s,;]+"),
        Regex("(?i)\\bsk-[A-Za-z0-9_-]{8,}"),
        Regex("(?i)\\b(?:https?|wss?)://[^\\s\"<>]+"),
        Regex("(?i)\\b(?:baseUrl|endpointUrl)\\s*[:=]\\s*[^\\s,;]+"),
    )

    fun isSafe(record: SanitizedTrajectoryRecord, runtimeSecrets: List<String> = emptyList()): Boolean {
        val values = listOfNotNull(
            record.userInput, record.assistantReply, record.screenJsx, record.toolTraceJson, record.compactIrJson,
            record.requestedWorkerAlias, record.effectiveWorkerAlias, record.requestedReasoningEffort,
            record.reasoningEffort, record.workerDispatchJson, record.correctedVariantId,
        )
        val secrets = runtimeSecrets.filter(String::isNotBlank)
        return values.none { value ->
            secrets.any { secret -> value.contains(secret, ignoreCase = false) } ||
                forbidden.any { it.containsMatchIn(value) } ||
                org.mobileagent.v2.app.variant.VariantSecretGuard.containsSecret(value)
        }
    }

    fun isSafeExportRow(row: Map<String, Any?>, runtimeSecrets: List<String> = emptyList()): Boolean {
        val values = row.values.filterNotNull().map(Any?::toString)
        val secrets = runtimeSecrets.filter(String::isNotBlank)
        return values.none { value -> secrets.any(value::contains) || forbidden.any { it.containsMatchIn(value) } ||
            org.mobileagent.v2.app.variant.VariantSecretGuard.containsSecret(value) }
    }
}

class TrajectorySanitizer(private val enabled: () -> Boolean = { true }, private val scanner: Gate1TaintScanner = Gate1TaintScanner()) {
    fun sanitizeWorkerAlias(raw: String?, runtimeSecrets: List<String>, flags: MutableSet<String>): String? {
        val alias = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (VariantSecretGuard.containsSecret(alias) || runtimeSecrets.filter(String::isNotBlank).any(alias::contains) || alias.contains("://") || alias.contains("Bearer", true) || alias.contains("sk-", true) || alias.contains("apiKey", true) || alias.contains("shared_key", true) || alias.contains("authorization", true) || alias.contains("baseUrl", true) || '@' in alias || !Regex("^[a-zA-Z0-9._-]{1,48}$").matches(alias)) {
            flags += "INVALID_WORKER_ALIAS"
            return "REDACTED_ALIAS"
        }
        return alias
    }
    fun sanitize(raw: RawTurnTrajectory, runtimeSecrets: List<String> = emptyList()): TrajectorySanitizeResult {
        if (!enabled() || raw.secureWindowTouched || raw.containsPasswordField) return TrajectorySanitizeResult.Drop("PRIVACY_CONTEXT")
        val secrets = runtimeSecrets.filter(String::isNotBlank)
        fun hit(value: String?) = value != null && (VariantSecretGuard.containsSecret(value) || secrets.any(value::contains))
        if (hit(raw.userInput) || hit(raw.assistantReply)) return TrajectorySanitizeResult.Drop("SECRET_DETECTED")
        val flags = linkedSetOf<String>()
        fun redactThenCheck(value: String?): String? {
            if (value == null) return null
            var safe = VariantSecretGuard.redact(value)
            secrets.forEach { safe = safe.replace(it, "[REDACTED]") }
            if (safe != value) flags += "SECRET_REDACTED"
            return if (hit(safe)) null else safe
        }
        val screen = redactThenCheck(raw.screenJsx) ?: if (raw.screenJsx == null) null else return TrajectorySanitizeResult.Drop("SECRET_RESIDUE_AFTER_REDACT")
        val trace = redactThenCheck(raw.toolTraceJson) ?: if (raw.toolTraceJson == null) null else return TrajectorySanitizeResult.Drop("SECRET_RESIDUE_AFTER_REDACT")
        val tainted = listOf(raw.userInput, screen.orEmpty(), trace.orEmpty()).any { scanner.scanRawText(it).terminalReason != null }
        val user = TrajectoryPiiScrubber.scrub(raw.userInput, 1500, flags)
        val reply = TrajectoryPiiScrubber.scrub(raw.assistantReply, 2500, flags)
        val safeScreen = screen?.let { TrajectoryPiiScrubber.scrub(it, 2000, flags) }
        val safeTrace = trace?.let { TrajectoryPiiScrubber.scrub(it, 3000, flags) }
        fun effort(rawEffort: String?): String? = rawEffort?.trim()?.uppercase()?.takeIf { it in setOf("DEFAULT", "NONE", "LOW", "MEDIUM", "HIGH") } ?: run { if (rawEffort != null) flags += "INVALID_REASONING_EFFORT"; null }
        fun safeDispatchToken(value: String, max: Int): String = value.trim().take(max).takeIf { Regex("^[A-Za-z0-9._-]{1,${max}}$").matches(it) && !VariantSecretGuard.containsSecret(it) && secrets.none(it::contains) } ?: "REDACTED"
        val dispatches = raw.workerDispatches.map { it.copy(requestedWorkerAlias = sanitizeWorkerAlias(it.requestedWorkerAlias, secrets, flags), effectiveWorkerAlias = sanitizeWorkerAlias(it.effectiveWorkerAlias, secrets, flags), requestedReasoningEffort = effort(it.requestedReasoningEffort), effectiveReasoningEffort = effort(it.effectiveReasoningEffort), roleId = safeDispatchToken(it.roleId, 48), tier = safeDispatchToken(it.tier, 32), status = safeDispatchToken(it.status, 32), latencyMs = it.latencyMs.coerceAtLeast(0)) }
        fun dispatchValue(items: List<TrajectoryWorkerDispatch>) = items.map { mapOf("roleId" to it.roleId, "tier" to it.tier, "requestedWorkerAlias" to it.requestedWorkerAlias, "effectiveWorkerAlias" to it.effectiveWorkerAlias, "requestedReasoningEffort" to it.requestedReasoningEffort, "effectiveReasoningEffort" to it.effectiveReasoningEffort, "status" to it.status, "latencyMs" to it.latencyMs) }
        var retainedDispatches = dispatches
        var dispatchJson = StrictJsonCodec.encode(dispatchValue(retainedDispatches))
        while (dispatchJson.length > 1500 && retainedDispatches.isNotEmpty()) { retainedDispatches = retainedDispatches.dropLast(1); dispatchJson = StrictJsonCodec.encode(dispatchValue(retainedDispatches)); flags += "DISPATCH_TRUNCATED" }
        val compact = raw.compactIrJson?.let { source ->
            if (hit(source)) { flags += "COMPACT_IR_SECRET_REDACTED"; var safe = VariantSecretGuard.redact(source); secrets.forEach { safe = safe.replace(it, "[REDACTED]") }; TrajectoryPiiScrubber.scrub(safe, 1000, flags) }
            else TrajectoryPiiScrubber.scrub(source, 1000, flags)
        }
        val record = SanitizedTrajectoryRecord(raw.turnId, raw.sessionId, raw.sequence, raw.channel, raw.createdAtMs, user, reply, raw.outcome, safeScreen, safeTrace, compact, raw.modelSlot, flags, tainted, if (tainted) 0 else 50, facilityFault = raw.facilityFault, requestedWorkerAlias = sanitizeWorkerAlias(raw.requestedWorkerAlias, secrets, flags), effectiveWorkerAlias = sanitizeWorkerAlias(raw.effectiveWorkerAlias, secrets, flags), requestedReasoningEffort = effort(raw.requestedReasoningEffort), reasoningEffort = effort(raw.reasoningEffort), dispatchClamped = raw.dispatchClamped, workerDispatches = retainedDispatches, workerDispatchJson = dispatchJson)
        return TrajectorySanitizeResult.Keep(record.copy(dispatchClamped = record.dispatchWasClamped))
    }
}

private inline fun <T> Iterable<T>.takeWhileIndexed(predicate: (Int, T) -> Boolean): List<T> { val out = mutableListOf<T>(); forEachIndexed { i, v -> if (predicate(i, v)) out += v }; return out }
