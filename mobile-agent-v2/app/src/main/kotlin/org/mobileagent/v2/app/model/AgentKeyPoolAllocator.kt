package org.mobileagent.v2.app.model

import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.variant.VariantSecretGuard
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.abs

enum class SanitizedWorkerStatus(val wireValue: String) {
    IDLE("IDLE"),
    BUSY("BUSY"),
    COOLDOWN("COOLDOWN"),
}

/**
 * Strictly sanitized worker capability snapshot exposed to the planner.
 * Never carries `profileId`, `model`, `baseUrl`, `apiKey`, or `Authorization`.
 */
data class SanitizedWorkerRosterEntry(
    val workerAlias: String,
    val tier: ModelTier,
    val capabilities: Set<ModelCapability>,
    val supportsReasoningEffort: Boolean,
    val status: SanitizedWorkerStatus,
    val availableConcurrency: Int = 0,
    val maxConcurrency: Int = ModelPoolProfile.DEFAULT_MAX_CONCURRENCY,
) {
    override fun toString(): String =
        "SanitizedWorkerRosterEntry(alias=$workerAlias, tier=${tier.wireValue}, " +
            "caps=${capabilities.map { it.wireValue }.sorted()}, " +
            "reasoning=$supportsReasoningEffort, status=${status.wireValue})"
}

/**
 * Thread-safe multi-key lease handle returned by [AgentKeyPoolAllocator.acquireLease].
 * Callers must release via [AgentKeyPoolAllocator.releaseLease] in a `try/finally` block.
 * Never exposes raw credentials in [toString].
 */
class KeyPoolLease internal constructor(
    val leaseId: String,
    val profile: ModelPoolProfile,
    val slot: ModelRoleSlot,
    val requestedTier: ModelTier,
    val acquiredAtMs: Long,
    val waitMs: Long,
    val requestedWorkerAlias: String? = null,
    val effectiveWorkerAlias: String = profile.workerAlias,
    val aliasFallback: Boolean = false,
) {
    private val released = AtomicBoolean(false)

    val isReleased: Boolean get() = released.get()

    internal fun markReleased(): Boolean = released.compareAndSet(false, true)

    override fun toString(): String =
        "KeyPoolLease(leaseId=$leaseId, alias=$effectiveWorkerAlias, requestedAlias=$requestedWorkerAlias, " +
            "aliasFallback=$aliasFallback, tier=${profile.tier.wireValue}, slot=${slot.wireValue}, " +
            "waitMs=$waitMs, released=${released.get()})"
}

/**
 * Capability-indexed concurrent lease allocator backed by [ModelPoolConfig] and sharing
 * [ModelPoolRouter]'s per-profile cooldown circuit-breaking state.
 *
 * Scheduling order:
 * 1. Enabled profile with non-blank API key (excluding [excludeProfileIds]);
 * 2. Not in cooldown in [router];
 * 3. Satisfies [requiredCapabilities] (and enforces `supportsTools == true` when tools are requested);
 * 4. Honors [preferredWorkerAlias] soft preference when matched, healthy, capable, and under `maxConcurrency`;
 *    otherwise falls back smoothly to the best matching healthy profile and sets [KeyPoolLease.aliasFallback] = `true`;
 * 5. Prefers exact [preferredTier], falling back smoothly to adjacent tiers;
 * 6. Disperses load across different `profileId`s with the fewest active leases;
 * 7. Respects each profile's `maxConcurrency` (`1..4`), performing bounded waiting / serialization
 *    when all matching healthy profiles are temporarily saturated (e.g. single-key pool).
 */
class AgentKeyPoolAllocator(
    private val router: ModelPoolRouter = ModelPoolRouter(),
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val defaultWaitTimeoutMs: Long = DEFAULT_WAIT_TIMEOUT_MS,
) {
    private val lock = ReentrantLock()
    private val leaseReleased = lock.newCondition()
    private val activeLeases = HashMap<String, Int>()

    fun activeLeaseCount(profileId: String): Int = lock.withLock { activeLeases[profileId] ?: 0 }

    fun totalActiveLeases(): Int = lock.withLock { activeLeases.values.sum() }

    /**
     * Builds a zero-secret, zero-URL roster of enabled pool workers for planner selection.
     */
    fun buildSanitizedRoster(pool: ModelPoolConfig): List<SanitizedWorkerRosterEntry> = lock.withLock {
        val currentMs = nowMs()
        pool.profiles
            .filter { it.enabled && it.hasApiKey }
            .map { profile ->
                val active = activeLeases[profile.profileId] ?: 0
                val maxConc = profile.clampedMaxConcurrency
                val status = when {
                    router.isInCooldown(profile.profileId, currentMs) -> SanitizedWorkerStatus.COOLDOWN
                    active >= maxConc -> SanitizedWorkerStatus.BUSY
                    else -> SanitizedWorkerStatus.IDLE
                }
                val safeAlias = sanitizeAlias(profile.workerAlias, profile.profileId)
                SanitizedWorkerRosterEntry(
                    workerAlias = safeAlias,
                    tier = profile.tier,
                    capabilities = profile.capabilities,
                    supportsReasoningEffort = profile.supportsReasoningEffort,
                    status = status,
                    availableConcurrency = if (status == SanitizedWorkerStatus.IDLE) (maxConc - active).coerceAtLeast(0) else 0,
                    maxConcurrency = maxConc,
                )
            }
    }

    fun acquireLease(
        pool: ModelPoolConfig,
        preferredTier: ModelTier = ModelTier.BALANCED,
        requiredCapabilities: Set<ModelCapability> = emptySet(),
        requiresTools: Boolean = false,
        requiresVision: Boolean = false,
        slot: ModelRoleSlot? = null,
        excludeProfileIds: Set<String> = emptySet(),
        waitTimeoutMs: Long = defaultWaitTimeoutMs,
        emergencyKilled: () -> Boolean = { false },
        preferredWorkerAlias: String? = null,
    ): KeyPoolLease {
        val effectiveSlot = slot ?: ModelRoleSlot.DEFAULT_CHAT
        val cleanPreferredAlias = preferredWorkerAlias?.trim()?.takeIf { it.isNotEmpty() }
        val startMs = nowMs()
        val boundedWaitMs = waitTimeoutMs.coerceAtLeast(0L)
        val deadlineMs = if (Long.MAX_VALUE - startMs < boundedWaitMs) Long.MAX_VALUE else startMs + boundedWaitMs

        lock.withLock {
            while (true) {
                if (emergencyKilled() || Thread.currentThread().isInterrupted) {
                    throw InterruptedException()
                }
                val currentMs = nowMs()
                val capable = pool.profiles.filter { profile ->
                    profile.enabled &&
                        profile.hasApiKey &&
                        profile.profileId !in excludeProfileIds &&
                        matchesCapabilities(profile, requiredCapabilities, requiresTools, requiresVision)
                }
                if (capable.isEmpty()) {
                    MarsDiagLog.modelPoolEvent(
                        event = "LEASE_NO_CAPABLE",
                        slot = effectiveSlot.wireValue,
                        profileId = "none",
                        failureKind = "UNCONFIGURED",
                    )
                    throw ModelPoolExhaustedException(
                        effectiveSlot,
                        null,
                        "当前模型池暂无满足能力要求的可用档案。",
                    )
                }

                val healthy = capable.filterNot { router.isInCooldown(it.profileId, currentMs) }
                if (healthy.isEmpty()) {
                    MarsDiagLog.modelPoolEvent(
                        event = "LEASE_ALL_COOLDOWN",
                        slot = effectiveSlot.wireValue,
                        profileId = capable.first().profileId,
                        failureKind = "ALL_IN_COOLDOWN",
                    )
                    throw ModelPoolExhaustedException(
                        effectiveSlot,
                        null,
                        "匹配能力的模型档案均处于冷却期，请稍后重试。",
                    )
                }

                val available = healthy.filter { (activeLeases[it.profileId] ?: 0) < it.clampedMaxConcurrency }
                if (available.isNotEmpty()) {
                    val aliasMatch = cleanPreferredAlias?.let { target ->
                        available.firstOrNull { it.workerAlias.equals(target, ignoreCase = true) }
                    }
                    val chosen = aliasMatch ?: selectBestCandidate(available, pool, slot, preferredTier)
                    val aliasFallback = cleanPreferredAlias != null && aliasMatch == null
                    activeLeases[chosen.profileId] = (activeLeases[chosen.profileId] ?: 0) + 1
                    val waitedMs = (currentMs - startMs).coerceAtLeast(0L)
                    return KeyPoolLease(
                        leaseId = UUID.randomUUID().toString(),
                        profile = chosen,
                        slot = effectiveSlot,
                        requestedTier = preferredTier,
                        acquiredAtMs = currentMs,
                        waitMs = waitedMs,
                        requestedWorkerAlias = cleanPreferredAlias,
                        effectiveWorkerAlias = sanitizeAlias(chosen.workerAlias, chosen.profileId),
                        aliasFallback = aliasFallback,
                    )
                }

                val remainingMs = deadlineMs - currentMs
                if (remainingMs <= 0L) {
                    MarsDiagLog.modelPoolEvent(
                        event = "LEASE_SATURATED_TIMEOUT",
                        slot = effectiveSlot.wireValue,
                        profileId = healthy.first().profileId,
                        failureKind = "CONCURRENCY_SATURATED",
                    )
                    throw ModelPoolExhaustedException(
                        effectiveSlot,
                        null,
                        "匹配模型并发租约已满且等待超时。",
                    )
                }

                val sliceMs = minOf(remainingMs, POLL_INTERVAL_MS).coerceAtLeast(1L)
                leaseReleased.await(sliceMs, TimeUnit.MILLISECONDS)
            }
        }
    }

    fun releaseLease(lease: KeyPoolLease) {
        if (!lease.markReleased()) return
        lock.withLock {
            val current = activeLeases[lease.profile.profileId] ?: 0
            if (current <= 1) {
                activeLeases.remove(lease.profile.profileId)
            } else {
                activeLeases[lease.profile.profileId] = current - 1
            }
            leaseReleased.signalAll()
        }
    }

    fun reportLeaseFailure(
        lease: KeyPoolLease,
        error: Throwable,
        emergencyKilled: Boolean = false,
    ): ModelPoolFailureKind = router.recordFailure(
        profileId = lease.profile.profileId,
        slot = lease.slot,
        error = error,
        emergencyKilled = emergencyKilled,
    )

    fun recordLeaseSuccess(lease: KeyPoolLease) {
        router.recordSuccess(lease.profile.profileId)
    }

    fun classifyFailure(error: Throwable, emergencyKilled: Boolean = false): ModelPoolFailureKind =
        router.classifyFailure(error, emergencyKilled).first

    private fun matchesCapabilities(
        profile: ModelPoolProfile,
        requiredCapabilities: Set<ModelCapability>,
        requiresTools: Boolean,
        requiresVision: Boolean,
    ): Boolean {
        val needsTools = requiresTools || ModelCapability.TOOLS in requiredCapabilities
        if (needsTools && (!profile.supportsTools || !profile.hasCapability(ModelCapability.TOOLS))) {
            return false
        }
        val needsVision = requiresVision || ModelCapability.VISION in requiredCapabilities
        if (needsVision && (!profile.supportsVision || !profile.hasCapability(ModelCapability.VISION))) {
            return false
        }
        return requiredCapabilities.all { profile.hasCapability(it) }
    }

    private fun selectBestCandidate(
        available: List<ModelPoolProfile>,
        pool: ModelPoolConfig,
        slot: ModelRoleSlot?,
        preferredTier: ModelTier,
    ): ModelPoolProfile {
        val slotBoundOrder = if (slot != null && pool.isSlotExplicitlyBound(slot)) {
            pool.effectiveSlotProfiles(slot).mapIndexed { idx, p -> p.profileId to idx }.toMap()
        } else {
            emptyMap()
        }
        return available.minWith(
            compareBy<ModelPoolProfile>(
                { abs(it.tier.ordinal - preferredTier.ordinal) },
                { if (slotBoundOrder.isEmpty() || it.profileId in slotBoundOrder) 0 else 1 },
                { activeLeases[it.profileId] ?: 0 },
                { slotBoundOrder[it.profileId] ?: Int.MAX_VALUE },
            ),
        )
    }

    private fun sanitizeAlias(rawAlias: String, fallbackProfileId: String): String {
        val clean = VariantSecretGuard.redact(rawAlias).trim()
        return if (ModelPoolCodec.WORKER_ALIAS_REGEX.matches(clean) && !clean.contains("://")) {
            clean
        } else {
            ModelPoolCodec.deriveWorkerAlias("", fallbackProfileId)
        }
    }

    companion object {
        const val DEFAULT_WAIT_TIMEOUT_MS = 30_000L
        private const val POLL_INTERVAL_MS = 50L
    }
}
