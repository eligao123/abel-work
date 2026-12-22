package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.ChatImageUnsupported
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.spi.RefusedResponseWithUsageException
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

enum class ModelPoolFailureKind {
    RATE_LIMIT_429,
    SERVER_ERROR_5XX,
    NETWORK_OR_TIMEOUT,
    AUTH_401_403,
    PROTOCOL_OR_CLIENT_ERROR,
    CANCELLED,
}

class ModelPoolExhaustedException(
    val slot: ModelRoleSlot,
    val lastFailureKind: ModelPoolFailureKind?,
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

data class PoolExecutionResult<T>(
    val value: T,
    val profile: ModelPoolProfile,
    val attempts: Int,
)

/**
 * Role-slot model pool router with per-profile cooldown circuit breaking.
 *
 * - Resolves ordered primary/backup candidates for [ModelRoleSlot] (auto-falling back to `default-primary` when unbound).
 * - Filters by runtime capability requirements (`requiresTools`, `requiresVision`), enabled state, and non-blank key.
 * - Trips transient cooldown (30-60s) on HTTP 429, 5xx, network unreachable, or timeout, and longer cooldown (300s) on 401/403.
 * - Never includes credentials or raw HTTP auth headers in diagnostics or thrown exception messages.
 */
class ModelPoolRouter(
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val rateLimitCooldownMs: Long = DEFAULT_RATE_LIMIT_COOLDOWN_MS,
    private val serverErrorCooldownMs: Long = DEFAULT_SERVER_ERROR_COOLDOWN_MS,
    private val networkTimeoutCooldownMs: Long = DEFAULT_NETWORK_TIMEOUT_COOLDOWN_MS,
    private val authCooldownMs: Long = DEFAULT_AUTH_COOLDOWN_MS,
) {
    private data class CooldownEntry(
        val untilMs: Long,
        val failureKind: ModelPoolFailureKind,
    )

    private val cooldowns = ConcurrentHashMap<String, CooldownEntry>()

    fun resolveCandidates(
        pool: ModelPoolConfig,
        slot: ModelRoleSlot,
        requiresTools: Boolean = false,
        requiresVision: Boolean = false,
    ): List<ModelPoolProfile> {
        val currentMs = nowMs()
        val ordered = pool.effectiveSlotProfiles(slot)
        return ordered.filter { profile ->
            profile.enabled &&
                profile.hasApiKey &&
                (!requiresTools || profile.supportsTools) &&
                (!requiresVision || profile.supportsVision) &&
                !isInCooldown(profile.profileId, currentMs)
        }
    }

    fun resolveCapableCandidatesIgnoringCooldown(
        pool: ModelPoolConfig,
        slot: ModelRoleSlot,
        requiresTools: Boolean = false,
        requiresVision: Boolean = false,
    ): List<ModelPoolProfile> = pool.effectiveSlotProfiles(slot).filter { profile ->
        profile.enabled &&
            profile.hasApiKey &&
            (!requiresTools || profile.supportsTools) &&
            (!requiresVision || profile.supportsVision)
    }

    fun isInCooldown(profileId: String, currentMs: Long = nowMs()): Boolean {
        val entry = cooldowns[profileId] ?: return false
        if (entry.untilMs <= currentMs) {
            cooldowns.remove(profileId, entry)
            return false
        }
        return true
    }

    fun cooldownRemainingMs(profileId: String, currentMs: Long = nowMs()): Long {
        val entry = cooldowns[profileId] ?: return 0L
        val remaining = entry.untilMs - currentMs
        if (remaining <= 0L) {
            cooldowns.remove(profileId, entry)
            return 0L
        }
        return remaining
    }

    fun recordSuccess(profileId: String) {
        cooldowns.remove(profileId)
    }

    fun clearCooldown(profileId: String) {
        cooldowns.remove(profileId)
    }

    fun clearAllCooldowns() {
        cooldowns.clear()
    }

    fun classifyFailure(error: Throwable, emergencyKilled: Boolean = false): Pair<ModelPoolFailureKind, Int?> {
        if (emergencyKilled || error is InterruptedException) {
            return ModelPoolFailureKind.CANCELLED to null
        }
        val status = extractHttpStatus(error)
        return when {
            status == 429 -> ModelPoolFailureKind.RATE_LIMIT_429 to status
            status != null && status in 500..599 -> ModelPoolFailureKind.SERVER_ERROR_5XX to status
            status == 401 || status == 403 -> ModelPoolFailureKind.AUTH_401_403 to status
            status != null && status in 400..499 -> ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR to status
            error is ChatImageUnsupported || error is IllegalArgumentException || error is RefusedResponseWithUsageException ->
                ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR to status
            hasCause<SocketTimeoutException>(error) ||
                hasCause<ConnectException>(error) ||
                hasCause<UnknownHostException>(error) ||
                hasCause<NoRouteToHostException>(error) ||
                hasCause<IOException>(error) -> ModelPoolFailureKind.NETWORK_OR_TIMEOUT to status
            else -> ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR to status
        }
    }

    fun recordFailure(
        profileId: String,
        slot: ModelRoleSlot,
        error: Throwable,
        emergencyKilled: Boolean = false,
    ): ModelPoolFailureKind {
        val (kind, status) = classifyFailure(error, emergencyKilled)
        val cooldownDuration = when (kind) {
            ModelPoolFailureKind.RATE_LIMIT_429 -> rateLimitCooldownMs
            ModelPoolFailureKind.SERVER_ERROR_5XX -> serverErrorCooldownMs
            ModelPoolFailureKind.NETWORK_OR_TIMEOUT -> networkTimeoutCooldownMs
            ModelPoolFailureKind.AUTH_401_403 -> authCooldownMs
            ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR,
            ModelPoolFailureKind.CANCELLED,
            -> 0L
        }
        if (cooldownDuration > 0L) {
            val currentMs = nowMs()
            cooldowns[profileId] = CooldownEntry(currentMs + cooldownDuration, kind)
            val event = if (kind == ModelPoolFailureKind.AUTH_401_403) "AUTH_COOLDOWN" else "PROFILE_COOLDOWN"
            MarsDiagLog.modelPoolEvent(
                event = event,
                slot = slot.wireValue,
                profileId = profileId,
                failureKind = kind.name,
                httpStatus = status,
                cooldownMs = cooldownDuration,
            )
        }
        return kind
    }

    fun <T> execute(
        pool: ModelPoolConfig,
        slot: ModelRoleSlot,
        requiresTools: Boolean = false,
        requiresVision: Boolean = false,
        emergencyKilled: () -> Boolean = { false },
        block: (ModelPoolProfile) -> T,
    ): PoolExecutionResult<T> {
        val resolved = resolveCandidates(pool, slot, requiresTools = requiresTools, requiresVision = requiresVision)
        val capable = if (resolved.isEmpty()) {
            resolveCapableCandidatesIgnoringCooldown(pool, slot, requiresTools, requiresVision)
        } else {
            emptyList()
        }
        // A single-profile pool must never be hard-locked by an auth/5xx cooldown: the user's
        // manual retry goes straight through instead of being rejected as "all in cooldown".
        val bypassKind = if (resolved.isEmpty() && capable.size == 1) {
            singleProfileRetryableKind(capable[0].profileId, nowMs())
        } else {
            null
        }
        val candidates = if (bypassKind != null) capable else resolved
        if (candidates.isEmpty()) {
            val reason = when {
                capable.isEmpty() -> "槽位 ${slot.labelZh} 暂无满足能力或已配置的可用模型档案。"
                capable.size <= 1 -> "槽位 ${slot.labelZh} 的模型档案暂时不可用，请稍后重试，或检查当前 API Key 与网络连接。"
                else -> "槽位 ${slot.labelZh} 的可用模型档案均处于冷却期，请稍后重试或切换备选 Key。"
            }
            MarsDiagLog.modelPoolEvent(
                event = "NO_CANDIDATE",
                slot = slot.wireValue,
                profileId = capable.firstOrNull()?.profileId ?: "none",
                failureKind = if (capable.isEmpty()) "UNCONFIGURED" else "ALL_IN_COOLDOWN",
            )
            throw ModelPoolExhaustedException(slot, null, reason)
        }
        if (bypassKind != null) {
            MarsDiagLog.modelPoolEvent(
                event = "SINGLE_PROFILE_BYPASS",
                slot = slot.wireValue,
                profileId = candidates[0].profileId,
                failureKind = bypassKind.name,
            )
        }

        var lastError: Throwable? = null
        var lastKind: ModelPoolFailureKind? = null
        for ((index, profile) in candidates.withIndex()) {
            if (emergencyKilled() || Thread.currentThread().isInterrupted) {
                throw InterruptedException()
            }
            try {
                val result = block(profile)
                recordSuccess(profile.profileId)
                return PoolExecutionResult(result, profile, attempts = index + 1)
            } catch (error: Throwable) {
                if (emergencyKilled() || error is InterruptedException) {
                    throw InterruptedException()
                }
                val kind = recordFailure(profile.profileId, slot, error, emergencyKilled())
                lastError = error
                lastKind = kind
                if (kind == ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR) {
                    throw error
                }
                if (index + 1 < candidates.size) {
                    MarsDiagLog.modelPoolEvent(
                        event = "FAILOVER",
                        slot = slot.wireValue,
                        profileId = candidates[index + 1].profileId,
                        failureKind = kind.name,
                    )
                }
            }
        }
        val terminal = lastError ?: ModelPoolExhaustedException(
            slot,
            lastKind,
            "槽位 ${slot.labelZh} 的所有候选模型档案均请求失败。",
        )
        throw terminal
    }

    private fun singleProfileRetryableKind(profileId: String, currentMs: Long): ModelPoolFailureKind? {
        val entry = cooldowns[profileId] ?: return null
        if (entry.untilMs <= currentMs) return null
        return entry.failureKind.takeIf {
            it == ModelPoolFailureKind.AUTH_401_403 || it == ModelPoolFailureKind.SERVER_ERROR_5XX
        }
    }

    private fun extractHttpStatus(error: Throwable): Int? =
        generateSequence(error) { it.cause }.take(8).firstNotNullOfOrNull { cause ->
            HTTP_STATUS_REGEX.find(cause.message.orEmpty())?.groupValues?.get(1)?.toIntOrNull()
        }

    private inline fun <reified T : Throwable> hasCause(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(8).any { it is T }

    companion object {
        const val DEFAULT_RATE_LIMIT_COOLDOWN_MS = 45_000L
        const val DEFAULT_SERVER_ERROR_COOLDOWN_MS = 45_000L
        const val DEFAULT_NETWORK_TIMEOUT_COOLDOWN_MS = 30_000L
        const val DEFAULT_AUTH_COOLDOWN_MS = 300_000L

        private val HTTP_STATUS_REGEX = Regex("""\bHTTP (\d{3})\b""")
    }
}
