package org.mobileagent.v2.kernel.skill

import org.mobileagent.v2.spi.skill.CuratorEventKind
import org.mobileagent.v2.spi.skill.CuratorLedgerEntry
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillSpec

/**
 * Marks privileged host-UI-only governance operations (`pin` / `lock`) that MUST NEVER be
 * exposed to agent tools or agent-generated skill proposals.
 */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
annotation class HostUiPrivileged

/** Summary emitted by a single deterministic zero-token curator sweep. */
data class CuratorSweepReport(
    val inspectedCount: Int,
    val skippedPinnedOrLocked: Int,
    val transitions: List<CuratorLedgerEntry>,
)

/** Outcome of an explicit curator recovery, rollback, or host-UI privilege action. */
sealed class CuratorOperationResult {
    data class Success(
        val spec: SkillSpec,
        val ledgerEntry: CuratorLedgerEntry,
    ) : CuratorOperationResult()

    data class Rejected(
        val code: String,
        val reason: String,
    ) : CuratorOperationResult()
}

/**
 * Phase 1 zero-token deterministic Skill Curator:
 * - Sweeps only `origin == AGENT_DISTILLED` skills.
 * - Strictly exempts `pinned == true` and `locked == true` skills from aging.
 * - Transitions idle skills at 30 days (`ACTIVE -> STALE`) and 90 days (`-> ARCHIVED`, zero deletion).
 * - Flags degraded skills (`consecutiveMismatches >= 2` or last-5 success rate `< 60%`) to `NEEDS_REVIEW`.
 * - Supports lossless `restoreArchived` and CAS-verified `rollbackToVersion`.
 */
class SkillCurator(
    private val registry: SkillRegistryPort,
) {

    fun runDeterministicSweep(nowEpochMs: Long): CuratorSweepReport {
        val transitions = mutableListOf<CuratorLedgerEntry>()
        var inspected = 0
        var skippedProtected = 0

        for (spec in registry.listSkills().sortedBy { it.skillId }) {
            if (spec.governance.origin != SkillOrigin.AGENT_DISTILLED) continue
            val currentLifecycle = spec.governance.lifecycle
            if (currentLifecycle == SkillLifecycle.CANDIDATE || currentLifecycle == SkillLifecycle.ARCHIVED) {
                continue
            }
            inspected += 1

            if (spec.governance.pinned || spec.governance.locked) {
                skippedProtected += 1
                continue
            }

            val idleMs = (nowEpochMs - spec.governance.lastUsedEpochMs).coerceAtLeast(0L)
            val transition: Pair<SkillLifecycle, Pair<CuratorEventKind, String>>? = when {
                idleMs >= ARCHIVE_AFTER_MS -> {
                    SkillLifecycle.ARCHIVED to (
                        CuratorEventKind.AGING_TO_ARCHIVED to
                            "Idle ${idleMs / DAY_MS} days (>= 90 days); archived without physical deletion"
                        )
                }
                currentLifecycle != SkillLifecycle.NEEDS_REVIEW &&
                    spec.telemetry.consecutiveMismatches >= CONSECUTIVE_MISMATCH_THRESHOLD -> {
                    SkillLifecycle.NEEDS_REVIEW to (
                        CuratorEventKind.MISMATCH_TO_NEEDS_REVIEW to
                            "Consecutive mismatches (${spec.telemetry.consecutiveMismatches}) reached threshold $CONSECUTIVE_MISMATCH_THRESHOLD"
                        )
                }
                currentLifecycle != SkillLifecycle.NEEDS_REVIEW &&
                    isRecentSuccessRateBelowThreshold(spec.telemetry.recentOutcomes) -> {
                    val lastWindow = spec.telemetry.recentOutcomes.takeLast(RECENT_WINDOW_SIZE)
                    val passCount = lastWindow.count { it }
                    SkillLifecycle.NEEDS_REVIEW to (
                        CuratorEventKind.SUCCESS_RATE_TO_NEEDS_REVIEW to
                            "Recent ${lastWindow.size}-run success rate $passCount/${lastWindow.size} is below 60%"
                        )
                }
                currentLifecycle == SkillLifecycle.ACTIVE && idleMs >= STALE_AFTER_MS -> {
                    SkillLifecycle.STALE to (
                        CuratorEventKind.AGING_TO_STALE to
                            "Idle ${idleMs / DAY_MS} days (>= 30 days); transitioned ACTIVE -> STALE"
                        )
                }
                else -> null
            }

            if (transition != null) {
                val (targetLifecycle, eventMeta) = transition
                val (eventKind, reason) = eventMeta
                val updated = spec.copy(
                    governance = spec.governance.copy(
                        lifecycle = targetLifecycle,
                        updatedAtEpochMs = nowEpochMs,
                    ),
                )
                registry.putSkill(updated)
                val entry = CuratorLedgerEntry(
                    entryId = "cur_${spec.skillId}_${eventKind.name}_$nowEpochMs",
                    skillId = spec.skillId,
                    eventKind = eventKind,
                    fromLifecycle = currentLifecycle,
                    toLifecycle = targetLifecycle,
                    fromVersion = spec.governance.version,
                    toVersion = spec.governance.version,
                    reason = reason,
                    timestampEpochMs = nowEpochMs,
                )
                registry.appendLedgerEntry(entry)
                transitions += entry
            }
        }

        return CuratorSweepReport(
            inspectedCount = inspected,
            skippedPinnedOrLocked = skippedProtected,
            transitions = transitions,
        )
    }

    /** Restores a soft-archived skill back to [SkillLifecycle.ACTIVE] with full ledger audit. */
    fun restoreArchived(
        skillId: String,
        nowEpochMs: Long,
        reason: String = "用户从归档无损恢复技能",
    ): CuratorOperationResult {
        val current = registry.getSkill(skillId)
            ?: return CuratorOperationResult.Rejected(CODE_SKILL_NOT_FOUND, "Skill '$skillId' not found")
        if (current.governance.lifecycle != SkillLifecycle.ARCHIVED) {
            return CuratorOperationResult.Rejected(
                CODE_NOT_ARCHIVED,
                "Skill '$skillId' is in lifecycle ${current.governance.lifecycle.name}, not ARCHIVED",
            )
        }
        val restored = current.copy(
            governance = current.governance.copy(
                lifecycle = SkillLifecycle.ACTIVE,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = nowEpochMs,
            ),
            telemetry = current.telemetry.copy(consecutiveMismatches = 0),
        )
        registry.putSkill(restored)
        val entry = CuratorLedgerEntry(
            entryId = "cur_${skillId}_RESTORE_$nowEpochMs",
            skillId = skillId,
            eventKind = CuratorEventKind.RESTORED_FROM_ARCHIVE,
            fromLifecycle = SkillLifecycle.ARCHIVED,
            toLifecycle = SkillLifecycle.ACTIVE,
            fromVersion = current.governance.version,
            toVersion = restored.governance.version,
            reason = reason,
            timestampEpochMs = nowEpochMs,
        )
        registry.appendLedgerEntry(entry)
        return CuratorOperationResult.Success(restored, entry)
    }

    /**
     * Rolls a skill back to an immutable CAS [org.mobileagent.v2.spi.skill.SkillVersionSnapshot],
     * verifying SHA-256 content integrity before restoring every specification field verbatim.
     */
    fun rollbackToVersion(
        skillId: String,
        targetVersion: Int,
        nowEpochMs: Long,
        reason: String = "用户回滚至历史快照 v$targetVersion",
    ): CuratorOperationResult {
        val current = registry.getSkill(skillId)
            ?: return CuratorOperationResult.Rejected(CODE_SKILL_NOT_FOUND, "Skill '$skillId' not found")
        val snapshot = registry.getVersionSnapshot(skillId, targetVersion)
            ?: return CuratorOperationResult.Rejected(
                CODE_SNAPSHOT_NOT_FOUND,
                "Version snapshot v$targetVersion for skill '$skillId' not found",
            )

        val recomputedSha = SkillContentHasher.hashSkillSpec(snapshot.spec)
        if (!recomputedSha.equals(snapshot.contentSha256, ignoreCase = true)) {
            return CuratorOperationResult.Rejected(
                CODE_CAS_INTEGRITY_MISMATCH,
                "Snapshot v$targetVersion failed CAS SHA-256 verification",
            )
        }

        val restored = snapshot.spec.copy(
            governance = snapshot.spec.governance.copy(
                lifecycle = SkillLifecycle.ACTIVE,
                pinned = current.governance.pinned,
                locked = current.governance.locked,
                version = snapshot.version,
                contentSha256 = snapshot.contentSha256,
                updatedAtEpochMs = nowEpochMs,
                lastUsedEpochMs = nowEpochMs,
            ),
            telemetry = current.telemetry.copy(consecutiveMismatches = 0),
        )
        registry.putSkill(restored)
        val entry = CuratorLedgerEntry(
            entryId = "cur_${skillId}_ROLLBACK_v${targetVersion}_$nowEpochMs",
            skillId = skillId,
            eventKind = CuratorEventKind.ROLLED_BACK_TO_VERSION,
            fromLifecycle = current.governance.lifecycle,
            toLifecycle = SkillLifecycle.ACTIVE,
            fromVersion = current.governance.version,
            toVersion = targetVersion,
            reason = reason,
            timestampEpochMs = nowEpochMs,
        )
        registry.appendLedgerEntry(entry)
        return CuratorOperationResult.Success(restored, entry)
    }

    /** Host-UI-only privileged toggle for `pinned`. Never exposed to agent proposals. */
    @HostUiPrivileged
    fun setPinnedByHostUi(
        skillId: String,
        pinned: Boolean,
        nowEpochMs: Long,
    ): CuratorOperationResult {
        val current = registry.getSkill(skillId)
            ?: return CuratorOperationResult.Rejected(CODE_SKILL_NOT_FOUND, "Skill '$skillId' not found")
        val updated = current.copy(
            governance = current.governance.copy(
                pinned = pinned,
                updatedAtEpochMs = nowEpochMs,
            ),
        )
        registry.putSkill(updated)
        val entry = CuratorLedgerEntry(
            entryId = "cur_${skillId}_PIN_${pinned}_$nowEpochMs",
            skillId = skillId,
            eventKind = CuratorEventKind.HOST_PIN_CHANGED,
            fromLifecycle = current.governance.lifecycle,
            toLifecycle = current.governance.lifecycle,
            fromVersion = current.governance.version,
            toVersion = current.governance.version,
            reason = "Host UI set pinned=$pinned",
            timestampEpochMs = nowEpochMs,
        )
        registry.appendLedgerEntry(entry)
        return CuratorOperationResult.Success(updated, entry)
    }

    /** Host-UI-only privileged toggle for `locked`. Never exposed to agent proposals. */
    @HostUiPrivileged
    fun setLockedByHostUi(
        skillId: String,
        locked: Boolean,
        nowEpochMs: Long,
    ): CuratorOperationResult {
        val current = registry.getSkill(skillId)
            ?: return CuratorOperationResult.Rejected(CODE_SKILL_NOT_FOUND, "Skill '$skillId' not found")
        val updated = current.copy(
            governance = current.governance.copy(
                locked = locked,
                updatedAtEpochMs = nowEpochMs,
            ),
        )
        registry.putSkill(updated)
        val entry = CuratorLedgerEntry(
            entryId = "cur_${skillId}_LOCK_${locked}_$nowEpochMs",
            skillId = skillId,
            eventKind = CuratorEventKind.HOST_LOCK_CHANGED,
            fromLifecycle = current.governance.lifecycle,
            toLifecycle = current.governance.lifecycle,
            fromVersion = current.governance.version,
            toVersion = current.governance.version,
            reason = "Host UI set locked=$locked",
            timestampEpochMs = nowEpochMs,
        )
        registry.appendLedgerEntry(entry)
        return CuratorOperationResult.Success(updated, entry)
    }

    private fun isRecentSuccessRateBelowThreshold(recentOutcomes: List<Boolean>): Boolean {
        if (recentOutcomes.size < RECENT_WINDOW_SIZE) return false
        val window = recentOutcomes.takeLast(RECENT_WINDOW_SIZE)
        val successes = window.count { it }
        // Exact integer comparison: successes / 5 < 60%  <=>  successes * 100 < 5 * 60
        return successes * 100 < window.size * MIN_SUCCESS_RATE_PERCENT
    }

    companion object {
        const val DAY_MS: Long = 24L * 60L * 60L * 1000L
        const val STALE_AFTER_MS: Long = 30L * DAY_MS
        const val ARCHIVE_AFTER_MS: Long = 90L * DAY_MS
        const val CONSECUTIVE_MISMATCH_THRESHOLD: Int = 2
        const val RECENT_WINDOW_SIZE: Int = 5
        const val MIN_SUCCESS_RATE_PERCENT: Int = 60

        const val CODE_SKILL_NOT_FOUND: String = "SKILL_NOT_FOUND"
        const val CODE_NOT_ARCHIVED: String = "SKILL_NOT_ARCHIVED"
        const val CODE_SNAPSHOT_NOT_FOUND: String = "SNAPSHOT_NOT_FOUND"
        const val CODE_CAS_INTEGRITY_MISMATCH: String = "CAS_INTEGRITY_MISMATCH"
    }
}
