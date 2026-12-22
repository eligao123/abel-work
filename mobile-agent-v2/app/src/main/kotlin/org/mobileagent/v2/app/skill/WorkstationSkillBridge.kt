package org.mobileagent.v2.app.skill

import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.kernel.skill.ApplyProposalResult
import org.mobileagent.v2.kernel.skill.CuratorOperationResult
import org.mobileagent.v2.kernel.skill.CuratorSweepReport
import org.mobileagent.v2.kernel.skill.FrozenSkillPromptSnapshot
import org.mobileagent.v2.kernel.skill.HostUiPrivileged
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.kernel.skill.SkillCurator
import org.mobileagent.v2.kernel.skill.SkillDistiller
import org.mobileagent.v2.kernel.skill.SkillMatcherAndRunner
import org.mobileagent.v2.kernel.skill.SkillPromptFreezeBuilder
import org.mobileagent.v2.kernel.skill.SkillValidationResult
import org.mobileagent.v2.kernel.skill.SkillValidator
import org.mobileagent.v2.kernel.skill.Tier1DisclosureResult
import org.mobileagent.v2.kernel.skill.Tier2AttachmentResult
import org.mobileagent.v2.kernel.skill.TraceIngestResult
import org.mobileagent.v2.spi.skill.CapabilityCall
import org.mobileagent.v2.spi.skill.CapabilityDriver
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGateDecision
import org.mobileagent.v2.spi.skill.SkillGateVerdict
import org.mobileagent.v2.spi.skill.SkillNudgeState
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillRiskGatePort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import org.mobileagent.v2.spi.skill.UserIntervention
import org.mobileagent.v2.spi.skill.UserMemorySnapshot

/** Registered domain capability driver with its paired [SkillRiskGatePort] and live availability check. */
data class RegisteredSkillDomain(
    val domainKey: String,
    val driver: CapabilityDriver,
    val riskGate: SkillRiskGatePort? = null,
    val isAvailable: () -> Boolean = { true },
    val taintStatusProvider: () -> Boolean = { false },
    val taintDetailProvider: () -> String? = { null },
    val resetTaint: () -> Unit = {},
)

/**
 * Thread-safe multi-domain runtime registry coordinating `workstation`, `memory`, and `gui`
 * [CapabilityDriver] instances alongside a fail-closed composite [SkillRiskGatePort].
 */
class SkillRuntimeRegistry(
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
) {
    private val lock = Any()
    private val entries = linkedMapOf<String, RegisteredSkillDomain>()

    fun register(entry: RegisteredSkillDomain) {
        synchronized(lock) {
            entries[entry.domainKey] = entry
        }
    }

    fun unregister(domainKey: String) {
        synchronized(lock) {
            entries.remove(domainKey)
        }
    }

    fun hasDomain(domainKey: String): Boolean = synchronized(lock) { domainKey in entries }

    fun registeredDomainKeys(): Set<String> = synchronized(lock) { entries.keys.toSet() }

    fun allDrivers(): List<CapabilityDriver> = synchronized(lock) {
        entries.values.map { it.driver }
    }

    fun activeDrivers(): List<CapabilityDriver> = synchronized(lock) {
        entries.values.filter { runCatching { it.isAvailable() }.getOrDefault(false) }.map { it.driver }
    }

    /** Returns the union of capabilities from all currently available registered drivers. */
    fun availableCapabilities(): Set<String> = synchronized(lock) {
        val result = linkedSetOf<String>()
        for (entry in entries.values) {
            if (runCatching { entry.isAvailable() }.getOrDefault(false)) {
                result += entry.driver.supportedCapabilities
            }
        }
        result
    }

    fun isDomainTainted(domain: SkillDomain): Boolean = synchronized(lock) {
        entries.values.any { it.driver.domain == domain && it.taintStatusProvider() }
    }

    fun domainTaintDetail(domain: SkillDomain): String? = synchronized(lock) {
        entries.values
            .firstOrNull { it.driver.domain == domain && it.taintStatusProvider() }
            ?.taintDetailProvider()
    }

    fun resetAllTaintFlags() {
        val snapshot = synchronized(lock) { entries.values.toList() }
        snapshot.forEach { it.resetTaint() }
    }

    /**
     * Composite fail-closed [SkillRiskGatePort] routing each [CapabilityCall] to the matching
     * domain gate. Unregistered domains are denied fail-closed.
     */
    fun compositeRiskGate(): SkillRiskGatePort = object : SkillRiskGatePort {
        override fun check(call: CapabilityCall): SkillGateDecision {
            if (emergencyStopBus.isKilled()) {
                return SkillGateDecision(
                    verdict = SkillGateVerdict.DENY,
                    effectiveRisk = SkillRiskTier.L2_HIGH,
                    reasonCode = "HALTED_USER_KILL",
                    detail = "Emergency stop is active",
                )
            }
            val matchedGate = synchronized(lock) {
                entries.values.firstOrNull { entry ->
                    entry.driver.domain == call.domain &&
                        call.capability in entry.driver.supportedCapabilities &&
                        entry.riskGate != null
                }?.riskGate ?: entries.values.firstOrNull { entry ->
                    entry.driver.domain == call.domain && entry.riskGate != null
                }?.riskGate
            }
            if (matchedGate != null) {
                return matchedGate.check(call)
            }
            if (call.domain == SkillDomain.GENERAL && call.capability.startsWith("memory.")) {
                val risk = if (call.capability == MemoryBlackboardDriver.CAP_READ ||
                    call.capability == MemoryBlackboardDriver.CAP_READ_USER_NOTE ||
                    call.capability.startsWith("memory.view_")
                ) {
                    SkillRiskTier.L0_READ_ONLY
                } else {
                    SkillRiskTier.L1_LOW
                }
                return SkillGateDecision(
                    verdict = SkillGateVerdict.ALLOW,
                    effectiveRisk = risk,
                    reasonCode = "MEMORY_BLACKBOARD_ALLOWED",
                    detail = "Memory blackboard capability allowed",
                )
            }
            return SkillGateDecision(
                verdict = SkillGateVerdict.DENY,
                effectiveRisk = SkillRiskTier.L2_HIGH,
                reasonCode = "NO_RISK_GATE_FOR_DOMAIN",
                detail = "No SkillRiskGatePort registered for domain ${call.domain.name}",
            )
        }
    }
}

/** UI-facing snapshot of persisted skills, pending proposals, version counts, and frozen prefix state. */
data class WorkstationSkillUiSummary(
    val frozenPrefixSha256: String,
    val frozenSkillCount: Int,
    val pendingProposals: List<SkillProposal>,
    val skills: List<SkillSpec>,
    val versionCounts: Map<String, Int>,
    val nudgeState: SkillNudgeState,
)

/**
 * Multi-domain skill bridge wiring the Phase A pure-Kotlin skill kernel
 * ([SkillValidator], [SkillPromptFreezeBuilder], [SkillDistiller], [SkillCurator])
 * to durable SQLite storage ([SqliteSkillRegistryStore]), [MemoryBlackboardDriver],
 * [WorkstationCapabilityDriver], [GuiCapabilityDriver], and host UI controls.
 */
class WorkstationSkillBridge(
    private val registry: SkillRegistryPort,
    private val validator: SkillValidator = SkillValidator(),
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
) {
    val promptFreezeBuilder: SkillPromptFreezeBuilder = SkillPromptFreezeBuilder(registry, validator)
    val distiller: SkillDistiller = SkillDistiller(registry, validator)
    val curator: SkillCurator = SkillCurator(registry)
    val runtimeRegistry: SkillRuntimeRegistry = SkillRuntimeRegistry(emergencyStopBus)

    @Volatile
    private var activeFrozenSnapshot: FrozenSkillPromptSnapshot? = null

    val memoryDriver: MemoryBlackboardDriver = MemoryBlackboardDriver(
        promptFreezeBuilder = promptFreezeBuilder,
        frozenSessionUserNoteProvider = {
            ConsumerPreferenceMemory.generalProfile(activeFrozenSnapshot?.memoryContent.orEmpty())
        },
    )

    init {
        runtimeRegistry.register(
            RegisteredSkillDomain(
                domainKey = MemoryBlackboardDriver.DOMAIN_LABEL,
                driver = memoryDriver,
                riskGate = null,
                isAvailable = { true },
            ),
        )
    }

    /** Registers a Workstation capability driver and its paired [WorkstationSkillRiskGate]. */
    fun registerWorkstation(
        driver: WorkstationCapabilityDriver,
        riskGate: SkillRiskGatePort = driver.createRiskGate(),
        isAvailable: () -> Boolean = { true },
    ) {
        runtimeRegistry.register(
            RegisteredSkillDomain(
                domainKey = WorkstationCapabilityDriver.DOMAIN_LABEL,
                driver = driver,
                riskGate = riskGate,
                isAvailable = isAvailable,
                taintStatusProvider = driver::wasTainted,
                resetTaint = driver::resetTaintFlag,
            ),
        )
    }

    /** Registers a GUI capability driver and its paired [GuiSkillRiskGate]. */
    fun registerGui(
        driver: GuiCapabilityDriver,
        riskGate: SkillRiskGatePort = driver.createRiskGate(),
        isAvailable: () -> Boolean = driver::isAvailable,
    ) {
        runtimeRegistry.register(
            RegisteredSkillDomain(
                domainKey = GuiCapabilityDriver.DOMAIN_LABEL,
                driver = driver,
                riskGate = riskGate,
                isAvailable = isAvailable,
                taintStatusProvider = driver::wasTainted,
                taintDetailProvider = driver::lastTaintDetail,
                resetTaint = driver::resetTaintFlag,
            ),
        )
    }

    /** Registers any custom domain driver and paired [SkillRiskGatePort]. */
    fun registerDomain(entry: RegisteredSkillDomain) {
        runtimeRegistry.register(entry)
    }

    /**
     * Resolves active capabilities across registered domains (`memory`, `workstation`, `gui`).
     * Preserves default workstation capabilities when no explicit workstation driver is registered.
     */
    fun availableCapabilities(): Set<String> {
        val dynamic = runtimeRegistry.availableCapabilities()
        return if (runtimeRegistry.hasDomain(WorkstationCapabilityDriver.DOMAIN_LABEL)) {
            dynamic
        } else {
            dynamic + DEFAULT_WORKSTATION_CAPABILITIES
        }
    }

    /** Builds a [SkillMatcherAndRunner] wired to all registered domain drivers and the composite risk gate. */
    fun createSkillRunner(): SkillMatcherAndRunner = SkillMatcherAndRunner(
        registry = registry,
        drivers = runtimeRegistry.allDrivers(),
        riskGate = runtimeRegistry.compositeRiskGate(),
        promptFreezeBuilder = promptFreezeBuilder,
        validator = validator,
    )

    /**
     * Freezes an immutable KV-Prefix-Cache session snapshot at session start, filtering Tier 0
     * skills strictly by currently available domain capabilities (`requiresCapabilities` & `fallbackFor`).
     * Subsequent skill approvals, memory updates, or curator sweeps persist to SQLite
     * without mutating [activeFrozenSnapshot].
     */
    fun startSessionPrefix(
        availableCapabilities: Set<String> = availableCapabilities(),
        maxChars: Int = SkillPromptFreezeBuilder.DEFAULT_MAX_PREFIX_CHARS,
        timestampMs: Long = nowEpochMs(),
    ): FrozenSkillPromptSnapshot {
        memoryDriver.clearSessionBlackboard()
        runtimeRegistry.resetAllTaintFlags()
        val frozen = promptFreezeBuilder.buildFrozenSessionPrefixFromRegistry(
            availableCapabilities = availableCapabilities,
            maxChars = maxChars,
            nowEpochMs = timestampMs,
        )
        activeFrozenSnapshot = frozen
        return frozen
    }

    fun currentFrozenSnapshot(): FrozenSkillPromptSnapshot? = activeFrozenSnapshot

    /** Tail-only Tier 1 disclosure; never alters [activeFrozenSnapshot]. */
    fun discloseTier1(skillId: String): Tier1DisclosureResult =
        promptFreezeBuilder.viewSkillTier1(skillId)

    /** Tail-only Tier 2 attachment disclosure; never alters [activeFrozenSnapshot]. */
    fun discloseTier2(skillId: String, refId: String): Tier2AttachmentResult =
        promptFreezeBuilder.viewAttachmentTier2(skillId, refId)

    /** Validates and persists the bounded user memory snapshot (<= 1,800 chars) without touching the frozen prefix. */
    fun saveUserMemory(content: String, timestampMs: Long = nowEpochMs()): SkillValidationResult {
        val candidate = UserMemorySnapshot(
            content = content,
            updatedAtEpochMs = timestampMs,
            contentSha256 = SkillContentHasher.hashUserMemory(content),
        )
        val validation = validator.validateUserMemory(candidate)
        if (!validation.isValid) return validation
        registry.putUserMemory(candidate)
        return SkillValidationResult.OK
    }

    /**
     * Ingests a completed run trace into [SkillDistiller] (hard-dropping `tainted == true` traces
     * or traces whose registered domain driver observed taint) and runs a zero-token [SkillCurator]
     * aging/health sweep.
     */
    fun recordCompletedRun(
        trace: UnifiedTraceEvent,
        runCuratorSweep: Boolean = true,
    ): Pair<TraceIngestResult, CuratorSweepReport?> {
        val domainTainted = runtimeRegistry.isDomainTainted(trace.domain)
        val effectiveTrace = if (domainTainted && !trace.tainted) {
            trace.copy(
                tainted = true,
                taintDetail = trace.taintDetail ?: runtimeRegistry.domainTaintDetail(trace.domain) ?: "DRIVER_TAINT_DETECTED",
            )
        } else {
            trace
        }
        val ingest = distiller.ingestTrace(effectiveTrace)
        val sweep = if (runCuratorSweep) curator.runDeterministicSweep(effectiveTrace.timestampEpochMs.takeIf { it > 0L } ?: nowEpochMs()) else null
        return ingest to sweep
    }

    /** Convenience helper recording a clean (or tainted) user correction to seed an L1 candidate proposal. */
    fun recordUserCorrection(
        traceId: String,
        sessionId: String,
        intentCluster: String,
        intentSummary: String,
        correctionText: String,
        preferenceKey: String? = null,
        tainted: Boolean = false,
        steps: List<TraceStepRecord> = emptyList(),
        timestampMs: Long = nowEpochMs(),
    ): TraceIngestResult = distiller.ingestTrace(
        UnifiedTraceEvent(
            traceId = traceId,
            sessionId = sessionId,
            domain = SkillDomain.WORKSTATION,
            intentCluster = intentCluster,
            intentSummary = intentSummary,
            keywords = listOf(intentCluster),
            steps = steps,
            succeeded = true,
            tainted = tainted,
            userIntervention = UserIntervention(
                correctionText = correctionText,
                preferenceKey = preferenceKey,
            ),
            timestampEpochMs = timestampMs,
        ),
    )

    fun runCuratorSweep(timestampMs: Long = nowEpochMs()): CuratorSweepReport =
        curator.runDeterministicSweep(timestampMs)

    /** Host-UI-only explicit approval of a pending CANDIDATE skill proposal. */
    @HostUiPrivileged
    fun approveProposalByHostUi(
        proposalId: String,
        timestampMs: Long = nowEpochMs(),
    ): ApplyProposalResult = distiller.applyApprovedProposal(
        proposalId = proposalId,
        approvedByUser = true,
        nowEpochMs = timestampMs,
    )

    /** Host-UI-only rejection of a pending CANDIDATE skill proposal. */
    @HostUiPrivileged
    fun rejectProposalByHostUi(
        proposalId: String,
        timestampMs: Long = nowEpochMs(),
    ): Boolean = distiller.rejectProposal(proposalId = proposalId, nowEpochMs = timestampMs)

    /** Host-UI-only privileged `pinned` toggle (never exposed to agent tools or proposals). */
    @HostUiPrivileged
    fun setPinnedByHostUi(
        skillId: String,
        pinned: Boolean,
        timestampMs: Long = nowEpochMs(),
    ): CuratorOperationResult = curator.setPinnedByHostUi(skillId, pinned, timestampMs)

    /** Host-UI-only privileged `locked` toggle (never exposed to agent tools or proposals). */
    @HostUiPrivileged
    fun setLockedByHostUi(
        skillId: String,
        locked: Boolean,
        timestampMs: Long = nowEpochMs(),
    ): CuratorOperationResult = curator.setLockedByHostUi(skillId, locked, timestampMs)

    /** Host-UI-only lossless restore from `ARCHIVED` back to `ACTIVE`. */
    @HostUiPrivileged
    fun restoreArchivedByHostUi(
        skillId: String,
        timestampMs: Long = nowEpochMs(),
    ): CuratorOperationResult = curator.restoreArchived(skillId, timestampMs)

    /** Host-UI-only CAS-verified version rollback. */
    @HostUiPrivileged
    fun rollbackToVersionByHostUi(
        skillId: String,
        targetVersion: Int,
        timestampMs: Long = nowEpochMs(),
    ): CuratorOperationResult = curator.rollbackToVersion(skillId, targetVersion, timestampMs)

    fun listVersionNumbers(skillId: String): List<Int> =
        registry.listVersionSnapshots(skillId).map { it.version }

    fun buildUiSummary(): WorkstationSkillUiSummary {
        val skills = registry.listSkills()
        val versionCounts = skills.associate { skill ->
            skill.skillId to registry.listVersionSnapshots(skill.skillId).size
        }
        val pending = registry.listProposals(SkillProposalStatus.CANDIDATE)
        val frozen = activeFrozenSnapshot
        return WorkstationSkillUiSummary(
            frozenPrefixSha256 = frozen?.contentSha256.orEmpty(),
            frozenSkillCount = frozen?.entries?.size ?: 0,
            pendingProposals = pending,
            skills = skills,
            versionCounts = versionCounts,
            nudgeState = registry.getNudgeState(),
        )
    }

    companion object {
        val DEFAULT_WORKSTATION_CAPABILITIES: Set<String> =
            WorkstationCapabilityDriver.ALL_CAPABILITIES + MemoryBlackboardDriver.ALL_CAPABILITIES
    }
}
