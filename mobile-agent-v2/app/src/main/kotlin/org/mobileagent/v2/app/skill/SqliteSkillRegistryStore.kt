package org.mobileagent.v2.app.skill

import java.nio.charset.StandardCharsets
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.Companion.quote
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.kernel.skill.SkillDistiller
import org.mobileagent.v2.kernel.skill.SkillValidator
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import org.mobileagent.v2.spi.skill.CuratorEventKind
import org.mobileagent.v2.spi.skill.CuratorLedgerEntry
import org.mobileagent.v2.spi.skill.DistillSourcePolicy
import org.mobileagent.v2.spi.skill.MismatchAction
import org.mobileagent.v2.spi.skill.SafetyInvariants
import org.mobileagent.v2.spi.skill.SkillAttachment
import org.mobileagent.v2.spi.skill.SkillAttachmentMeta
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillGovernance
import org.mobileagent.v2.spi.skill.SkillLevel
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillNudgeState
import org.mobileagent.v2.spi.skill.SkillOrigin
import org.mobileagent.v2.spi.skill.SkillPreference
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillProposalKind
import org.mobileagent.v2.spi.skill.SkillProposalStatus
import org.mobileagent.v2.spi.skill.SkillRegistryPort
import org.mobileagent.v2.spi.skill.SkillRiskTier
import org.mobileagent.v2.spi.skill.SkillSkeletonStep
import org.mobileagent.v2.spi.skill.SkillSlotSpec
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.SkillStepAssertion
import org.mobileagent.v2.spi.skill.SkillTelemetry
import org.mobileagent.v2.spi.skill.SkillTrustState
import org.mobileagent.v2.spi.skill.SkillVersionSnapshot
import org.mobileagent.v2.spi.skill.Tier0Index
import org.mobileagent.v2.spi.skill.Tier1Body
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import org.mobileagent.v2.spi.skill.UserIntervention
import org.mobileagent.v2.spi.skill.UserMemorySnapshot

/**
 * Durable SQLite implementation of [SkillRegistryPort] backed by the kernel's [SqliteStore]
 * boundary (compatible with both Android API 28+ SQLite 3.22 and pure-JVM `JdbcSqliteStore`).
 *
 * Manages exactly 6 tables:
 * 1. `skills`
 * 2. `skill_versions`
 * 3. `skill_attachments`
 * 4. `skill_pending_proposals`
 * 5. `skill_curator_ledger`
 * 6. `skill_nudge_state`
 */
class SqliteSkillRegistryStore(
    private val store: SqliteStore,
    private val validator: SkillValidator = SkillValidator(),
) : SkillRegistryPort {

    init {
        store.transaction { initializeTables(this) }
    }

    /** Returns the set of existing skill tables (for diagnostics and schema verification). */
    fun listSkillTableNames(): Set<String> = store.transaction {
        query(
            "SELECT name FROM sqlite_master WHERE type='table' AND name IN (?,?,?,?,?,?)",
            ALL_TABLES.toList(),
        ).map { it.str("name") }.toSet()
    }

    override fun getSkill(skillId: String): SkillSpec? = store.transaction {
        query("SELECT spec_json FROM $TABLE_SKILLS WHERE skill_id = ?", listOf(skillId))
            .singleOrNull()
            ?.let { SkillSpecJsonCodec.decodeSkillSpec(it.str("spec_json")) }
    }

    override fun listSkills(): List<SkillSpec> = store.transaction {
        query("SELECT spec_json FROM $TABLE_SKILLS ORDER BY skill_id ASC")
            .map { SkillSpecJsonCodec.decodeSkillSpec(it.str("spec_json")) }
    }

    override fun putSkill(spec: SkillSpec) {
        val validation = validator.validateSkill(spec, requireActiveEligible = false)
        require(validation.isValid) {
            "Skill validation failed: ${validation.errors.joinToString("; ") { "${it.code}:${it.message}" }}"
        }
        val computedHash = SkillContentHasher.hashSkillSpec(spec)
        val normalized = spec.copy(
            governance = spec.governance.copy(contentSha256 = computedHash),
        )
        val encoded = SkillSpecJsonCodec.encodeSkillSpec(normalized)

        store.transaction {
            val existingRow = query(
                "SELECT locked, version, content_sha256 FROM $TABLE_SKILLS WHERE skill_id = ?",
                listOf(normalized.skillId),
            ).singleOrNull()

            if (existingRow != null && existingRow.num("locked") != 0L) {
                val existingVersion = existingRow.num("version").toInt()
                val existingHash = existingRow.str("content_sha256")
                val contentChanged = !existingHash.equals(computedHash, ignoreCase = true)
                val versionChanged = existingVersion != normalized.governance.version
                if (contentChanged || versionChanged) {
                    throw IllegalStateException(
                        "${SkillDistiller.CODE_LOCKED_BY_USER}: Skill '${normalized.skillId}' is locked and refuses overwrite",
                    )
                }
            }

            if (existingRow == null) {
                execute(
                    """INSERT INTO $TABLE_SKILLS (
                        skill_id, schema_version, domain, level, origin, trust_state, lifecycle,
                        pinned, locked, version, content_sha256, created_at_ms, updated_at_ms, last_used_ms, spec_json
                    ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""".trimIndent(),
                    listOf(
                        normalized.skillId,
                        normalized.schemaVersion,
                        normalized.tier0.domain.name,
                        normalized.tier0.level.name,
                        normalized.governance.origin.name,
                        normalized.governance.trustState.name,
                        normalized.governance.lifecycle.name,
                        if (normalized.governance.pinned) 1 else 0,
                        if (normalized.governance.locked) 1 else 0,
                        normalized.governance.version,
                        computedHash,
                        normalized.governance.createdAtEpochMs,
                        normalized.governance.updatedAtEpochMs,
                        normalized.governance.lastUsedEpochMs,
                        encoded,
                    ),
                )
            } else {
                execute(
                    """UPDATE $TABLE_SKILLS SET
                        schema_version = ?, domain = ?, level = ?, origin = ?, trust_state = ?, lifecycle = ?,
                        pinned = ?, locked = ?, version = ?, content_sha256 = ?,
                        created_at_ms = ?, updated_at_ms = ?, last_used_ms = ?, spec_json = ?
                    WHERE skill_id = ?""".trimIndent(),
                    listOf(
                        normalized.schemaVersion,
                        normalized.tier0.domain.name,
                        normalized.tier0.level.name,
                        normalized.governance.origin.name,
                        normalized.governance.trustState.name,
                        normalized.governance.lifecycle.name,
                        if (normalized.governance.pinned) 1 else 0,
                        if (normalized.governance.locked) 1 else 0,
                        normalized.governance.version,
                        computedHash,
                        normalized.governance.createdAtEpochMs,
                        normalized.governance.updatedAtEpochMs,
                        normalized.governance.lastUsedEpochMs,
                        encoded,
                        normalized.skillId,
                    ),
                )
            }
        }
    }

    override fun saveVersionSnapshot(snapshot: SkillVersionSnapshot) {
        val computedHash = SkillContentHasher.hashSkillSpec(snapshot.spec)
        if (snapshot.contentSha256.isNotBlank()) {
            require(computedHash.equals(snapshot.contentSha256, ignoreCase = true)) {
                "CAS snapshot SHA-256 mismatch for ${snapshot.skillId} v${snapshot.version}"
            }
        }
        val normalizedSpec = snapshot.spec.copy(
            governance = snapshot.spec.governance.copy(
                version = snapshot.version,
                contentSha256 = computedHash,
            ),
        )
        val encoded = SkillSpecJsonCodec.encodeSkillSpec(normalizedSpec)

        store.transaction {
            val existing = query(
                "SELECT content_sha256 FROM $TABLE_SKILL_VERSIONS WHERE skill_id = ? AND version = ?",
                listOf(snapshot.skillId, snapshot.version),
            ).singleOrNull()
            if (existing == null) {
                execute(
                    """INSERT INTO $TABLE_SKILL_VERSIONS (
                        skill_id, version, content_sha256, recorded_at_ms, spec_json
                    ) VALUES (?,?,?,?,?)""".trimIndent(),
                    listOf(snapshot.skillId, snapshot.version, computedHash, snapshot.recordedAtEpochMs, encoded),
                )
            } else {
                // CAS snapshots are immutable; reject conflicting rewrites of an existing version number.
                val existingHash = existing.str("content_sha256")
                require(existingHash.equals(computedHash, ignoreCase = true)) {
                    "Immutable version snapshot conflict for ${snapshot.skillId} v${snapshot.version}"
                }
            }
        }
    }

    override fun getVersionSnapshot(skillId: String, version: Int): SkillVersionSnapshot? = store.transaction {
        query(
            """SELECT skill_id, version, content_sha256, recorded_at_ms, spec_json
               FROM $TABLE_SKILL_VERSIONS WHERE skill_id = ? AND version = ?""".trimIndent(),
            listOf(skillId, version),
        ).singleOrNull()?.let(::decodeSnapshot)
    }

    override fun listVersionSnapshots(skillId: String): List<SkillVersionSnapshot> = store.transaction {
        query(
            """SELECT skill_id, version, content_sha256, recorded_at_ms, spec_json
               FROM $TABLE_SKILL_VERSIONS WHERE skill_id = ? ORDER BY version ASC""".trimIndent(),
            listOf(skillId),
        ).map(::decodeSnapshot)
    }

    override fun getAttachment(skillId: String, refId: String): SkillAttachment? = store.transaction {
        query(
            """SELECT ref_id, title, media_type, size_bytes, content_sha256, content_blob
               FROM $TABLE_SKILL_ATTACHMENTS WHERE skill_id = ? AND ref_id = ?""".trimIndent(),
            listOf(skillId, refId),
        ).singleOrNull()?.let(::decodeAttachment)
    }

    override fun putAttachment(skillId: String, attachment: SkillAttachment) {
        val check = validator.validateAttachment(attachment)
        require(check.isValid) {
            "Attachment validation failed: ${check.errors.joinToString("; ") { "${it.code}:${it.message}" }}"
        }
        val sha = SkillContentHasher.sha256Hex(attachment.content)
        store.transaction {
            val existing = query(
                "SELECT ref_id FROM $TABLE_SKILL_ATTACHMENTS WHERE skill_id = ? AND ref_id = ?",
                listOf(skillId, attachment.meta.refId),
            ).singleOrNull()
            if (existing == null) {
                execute(
                    """INSERT INTO $TABLE_SKILL_ATTACHMENTS (
                        skill_id, ref_id, title, media_type, size_bytes, content_sha256, content_blob
                    ) VALUES (?,?,?,?,?,?,?)""".trimIndent(),
                    listOf(
                        skillId,
                        attachment.meta.refId,
                        attachment.meta.title,
                        attachment.meta.mediaType,
                        attachment.content.size,
                        sha,
                        attachment.content,
                    ),
                )
            } else {
                execute(
                    """UPDATE $TABLE_SKILL_ATTACHMENTS SET
                        title = ?, media_type = ?, size_bytes = ?, content_sha256 = ?, content_blob = ?
                    WHERE skill_id = ? AND ref_id = ?""".trimIndent(),
                    listOf(
                        attachment.meta.title,
                        attachment.meta.mediaType,
                        attachment.content.size,
                        sha,
                        attachment.content,
                        skillId,
                        attachment.meta.refId,
                    ),
                )
            }
        }
    }

    override fun listAttachments(skillId: String): List<SkillAttachment> = store.transaction {
        query(
            """SELECT ref_id, title, media_type, size_bytes, content_sha256, content_blob
               FROM $TABLE_SKILL_ATTACHMENTS WHERE skill_id = ? ORDER BY ref_id ASC""".trimIndent(),
            listOf(skillId),
        ).map(::decodeAttachment)
    }

    override fun getUserMemory(): UserMemorySnapshot? = store.transaction {
        val row = query(
            """SELECT user_memory_content, user_memory_updated_at_ms, user_memory_sha256
               FROM $TABLE_NUDGE_STATE WHERE state_key = ?""".trimIndent(),
            listOf(NUDGE_SINGLETON_KEY),
        ).singleOrNull() ?: return@transaction null
        val content = row.optStr("user_memory_content") ?: return@transaction null
        UserMemorySnapshot(
            content = content,
            updatedAtEpochMs = row.optNum("user_memory_updated_at_ms") ?: 0L,
            contentSha256 = row.optStr("user_memory_sha256").orEmpty(),
        )
    }

    override fun putUserMemory(snapshot: UserMemorySnapshot) = store.transaction {
        writeUserMemory(this, snapshot)
    }

    internal fun writeUserMemory(transaction: SqliteTransaction, snapshot: UserMemorySnapshot) {
        val check = validator.validateUserMemory(snapshot)
        require(check.isValid) {
            check.errors.joinToString("; ") { "${it.code}: ${it.message}" }
        }
        val sha = SkillContentHasher.hashUserMemory(snapshot.content)
        with(transaction) {
            ensureNudgeRowLocked(this)
            execute(
                """UPDATE $TABLE_NUDGE_STATE
                   SET user_memory_content = ?, user_memory_updated_at_ms = ?, user_memory_sha256 = ?
                   WHERE state_key = ?""".trimIndent(),
                listOf(snapshot.content, snapshot.updatedAtEpochMs, sha, NUDGE_SINGLETON_KEY),
            )
        }
    }

    override fun getProposal(proposalId: String): SkillProposal? = store.transaction {
        query(
            """SELECT proposal_id, kind, target_skill_id, status, rationale, created_at_ms,
                      decided_at_ms, decision_reason, source_trace_ids_json, proposed_spec_json
               FROM $TABLE_PENDING_PROPOSALS WHERE proposal_id = ?""".trimIndent(),
            listOf(proposalId),
        ).singleOrNull()?.let(::decodeProposal)
    }

    override fun listProposals(status: SkillProposalStatus?): List<SkillProposal> = store.transaction {
        val rows = if (status == null) {
            query(
                """SELECT proposal_id, kind, target_skill_id, status, rationale, created_at_ms,
                          decided_at_ms, decision_reason, source_trace_ids_json, proposed_spec_json
                   FROM $TABLE_PENDING_PROPOSALS ORDER BY created_at_ms ASC, proposal_id ASC""".trimIndent(),
            )
        } else {
            query(
                """SELECT proposal_id, kind, target_skill_id, status, rationale, created_at_ms,
                          decided_at_ms, decision_reason, source_trace_ids_json, proposed_spec_json
                   FROM $TABLE_PENDING_PROPOSALS WHERE status = ? ORDER BY created_at_ms ASC, proposal_id ASC""".trimIndent(),
                listOf(status.name),
            )
        }
        rows.map(::decodeProposal)
    }

    override fun putProposal(proposal: SkillProposal) {
        val traceIdsJson = SkillSpecJsonCodec.encodeStringList(proposal.sourceTraceIds)
        val specJson = SkillSpecJsonCodec.encodeSkillSpec(proposal.proposedSpec)
        store.transaction {
            val existing = query(
                "SELECT proposal_id FROM $TABLE_PENDING_PROPOSALS WHERE proposal_id = ?",
                listOf(proposal.proposalId),
            ).singleOrNull()
            if (existing == null) {
                execute(
                    """INSERT INTO $TABLE_PENDING_PROPOSALS (
                        proposal_id, kind, target_skill_id, status, rationale, created_at_ms,
                        decided_at_ms, decision_reason, source_trace_ids_json, proposed_spec_json
                    ) VALUES (?,?,?,?,?,?,?,?,?,?)""".trimIndent(),
                    listOf(
                        proposal.proposalId,
                        proposal.kind.name,
                        proposal.targetSkillId,
                        proposal.status.name,
                        proposal.rationale,
                        proposal.createdAtEpochMs,
                        proposal.decidedAtEpochMs,
                        proposal.decisionReason,
                        traceIdsJson,
                        specJson,
                    ),
                )
            } else {
                execute(
                    """UPDATE $TABLE_PENDING_PROPOSALS SET
                        kind = ?, target_skill_id = ?, status = ?, rationale = ?, created_at_ms = ?,
                        decided_at_ms = ?, decision_reason = ?, source_trace_ids_json = ?, proposed_spec_json = ?
                    WHERE proposal_id = ?""".trimIndent(),
                    listOf(
                        proposal.kind.name,
                        proposal.targetSkillId,
                        proposal.status.name,
                        proposal.rationale,
                        proposal.createdAtEpochMs,
                        proposal.decidedAtEpochMs,
                        proposal.decisionReason,
                        traceIdsJson,
                        specJson,
                        proposal.proposalId,
                    ),
                )
            }
        }
    }

    override fun appendLedgerEntry(entry: CuratorLedgerEntry) {
        store.transaction {
            val existing = query(
                "SELECT entry_id FROM $TABLE_CURATOR_LEDGER WHERE entry_id = ?",
                listOf(entry.entryId),
            ).singleOrNull()
            if (existing != null) return@transaction
            execute(
                """INSERT INTO $TABLE_CURATOR_LEDGER (
                    entry_id, skill_id, event_kind, from_lifecycle, to_lifecycle,
                    from_version, to_version, reason, timestamp_ms
                ) VALUES (?,?,?,?,?,?,?,?,?)""".trimIndent(),
                listOf(
                    entry.entryId,
                    entry.skillId,
                    entry.eventKind.name,
                    entry.fromLifecycle?.name,
                    entry.toLifecycle?.name,
                    entry.fromVersion,
                    entry.toVersion,
                    entry.reason,
                    entry.timestampEpochMs,
                ),
            )
        }
    }

    override fun listLedgerEntries(skillId: String?): List<CuratorLedgerEntry> = store.transaction {
        val rows = if (skillId == null) {
            query(
                """SELECT entry_id, skill_id, event_kind, from_lifecycle, to_lifecycle,
                          from_version, to_version, reason, timestamp_ms
                   FROM $TABLE_CURATOR_LEDGER ORDER BY id ASC""".trimIndent(),
            )
        } else {
            query(
                """SELECT entry_id, skill_id, event_kind, from_lifecycle, to_lifecycle,
                          from_version, to_version, reason, timestamp_ms
                   FROM $TABLE_CURATOR_LEDGER WHERE skill_id = ? ORDER BY id ASC""".trimIndent(),
                listOf(skillId),
            )
        }
        rows.map { row ->
            CuratorLedgerEntry(
                entryId = row.str("entry_id"),
                skillId = row.str("skill_id"),
                eventKind = CuratorEventKind.valueOf(row.str("event_kind")),
                fromLifecycle = row.optStr("from_lifecycle")?.let(SkillLifecycle::valueOf),
                toLifecycle = row.optStr("to_lifecycle")?.let(SkillLifecycle::valueOf),
                fromVersion = row.optNum("from_version")?.toInt(),
                toVersion = row.optNum("to_version")?.toInt(),
                reason = row.str("reason"),
                timestampEpochMs = row.num("timestamp_ms"),
            )
        }
    }

    override fun getNudgeState(): SkillNudgeState = store.transaction {
        val row = query(
            """SELECT clean_tool_calls_acc, pending_corrections_acc, intent_success_counts_json, last_updated_ms
               FROM $TABLE_NUDGE_STATE WHERE state_key = ?""".trimIndent(),
            listOf(NUDGE_SINGLETON_KEY),
        ).singleOrNull() ?: return@transaction SkillNudgeState()
        SkillNudgeState(
            cleanToolCallsAcc = row.num("clean_tool_calls_acc").toInt(),
            pendingCorrectionsAcc = row.num("pending_corrections_acc").toInt(),
            intentSuccessCounts = SkillSpecJsonCodec.decodeIntMap(row.str("intent_success_counts_json")),
            lastUpdatedEpochMs = row.num("last_updated_ms"),
        )
    }

    override fun putNudgeState(state: SkillNudgeState) {
        val countsJson = SkillSpecJsonCodec.encodeIntMap(state.intentSuccessCounts)
        store.transaction {
            ensureNudgeRowLocked(this)
            execute(
                """UPDATE $TABLE_NUDGE_STATE SET
                    clean_tool_calls_acc = ?, pending_corrections_acc = ?,
                    intent_success_counts_json = ?, last_updated_ms = ?
                WHERE state_key = ?""".trimIndent(),
                listOf(
                    state.cleanToolCallsAcc,
                    state.pendingCorrectionsAcc,
                    countsJson,
                    state.lastUpdatedEpochMs,
                    NUDGE_SINGLETON_KEY,
                ),
            )
        }
    }

    override fun recordCleanTrace(trace: UnifiedTraceEvent) {
        require(!trace.tainted) { "Tainted traces must never be persisted to the clean trace buffer" }
        store.transaction {
            ensureNudgeRowLocked(this)
            val currentJson = query(
                "SELECT clean_traces_json FROM $TABLE_NUDGE_STATE WHERE state_key = ?",
                listOf(NUDGE_SINGLETON_KEY),
            ).singleOrNull()?.optStr("clean_traces_json").orEmpty()
            val all = if (currentJson.isBlank()) mutableListOf()
            else SkillSpecJsonCodec.decodeTraceList(currentJson).toMutableList()
            all.add(trace)
            val bounded = all.takeLast(MAX_STORED_CLEAN_TRACES)
            val encoded = SkillSpecJsonCodec.encodeTraceList(bounded)
            execute(
                "UPDATE $TABLE_NUDGE_STATE SET clean_traces_json = ? WHERE state_key = ?",
                listOf(encoded, NUDGE_SINGLETON_KEY),
            )
        }
    }

    override fun listCleanTraces(intentCluster: String): List<UnifiedTraceEvent> = store.transaction {
        val json = query(
            "SELECT clean_traces_json FROM $TABLE_NUDGE_STATE WHERE state_key = ?",
            listOf(NUDGE_SINGLETON_KEY),
        ).singleOrNull()?.optStr("clean_traces_json").orEmpty()
        if (json.isBlank()) emptyList()
        else SkillSpecJsonCodec.decodeTraceList(json).filter { it.intentCluster == intentCluster }
    }

    private fun ensureNudgeRowLocked(tx: SqliteTransaction) {
        val exists = tx.query(
            "SELECT state_key FROM $TABLE_NUDGE_STATE WHERE state_key = ?",
            listOf(NUDGE_SINGLETON_KEY),
        ).isNotEmpty()
        if (!exists) {
            tx.execute(
                """INSERT INTO $TABLE_NUDGE_STATE (
                    state_key, clean_tool_calls_acc, pending_corrections_acc,
                    intent_success_counts_json, user_memory_content, user_memory_updated_at_ms,
                    user_memory_sha256, clean_traces_json, last_updated_ms
                ) VALUES (?, 0, 0, '{}', NULL, NULL, NULL, '[]', 0)""".trimIndent(),
                listOf(NUDGE_SINGLETON_KEY),
            )
        }
    }

    private fun initializeTables(tx: SqliteTransaction) {
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_SKILLS (
                skill_id TEXT PRIMARY KEY,
                schema_version TEXT NOT NULL,
                domain TEXT NOT NULL,
                level TEXT NOT NULL,
                origin TEXT NOT NULL,
                trust_state TEXT NOT NULL,
                lifecycle TEXT NOT NULL,
                pinned INTEGER NOT NULL,
                locked INTEGER NOT NULL,
                version INTEGER NOT NULL,
                content_sha256 TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                last_used_ms INTEGER NOT NULL,
                spec_json TEXT NOT NULL
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_SKILL_VERSIONS (
                skill_id TEXT NOT NULL,
                version INTEGER NOT NULL,
                content_sha256 TEXT NOT NULL,
                recorded_at_ms INTEGER NOT NULL,
                spec_json TEXT NOT NULL,
                PRIMARY KEY(skill_id, version)
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_SKILL_ATTACHMENTS (
                skill_id TEXT NOT NULL,
                ref_id TEXT NOT NULL,
                title TEXT NOT NULL,
                media_type TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                content_sha256 TEXT NOT NULL,
                content_blob BLOB NOT NULL,
                PRIMARY KEY(skill_id, ref_id)
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_PENDING_PROPOSALS (
                proposal_id TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                target_skill_id TEXT NOT NULL,
                status TEXT NOT NULL,
                rationale TEXT NOT NULL,
                created_at_ms INTEGER NOT NULL,
                decided_at_ms INTEGER,
                decision_reason TEXT,
                source_trace_ids_json TEXT NOT NULL,
                proposed_spec_json TEXT NOT NULL
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_CURATOR_LEDGER (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                entry_id TEXT NOT NULL UNIQUE,
                skill_id TEXT NOT NULL,
                event_kind TEXT NOT NULL,
                from_lifecycle TEXT,
                to_lifecycle TEXT,
                from_version INTEGER,
                to_version INTEGER,
                reason TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL
            )""".trimIndent(),
        )
        tx.execute(
            """CREATE TABLE IF NOT EXISTS $TABLE_NUDGE_STATE (
                state_key TEXT PRIMARY KEY,
                clean_tool_calls_acc INTEGER NOT NULL,
                pending_corrections_acc INTEGER NOT NULL,
                intent_success_counts_json TEXT NOT NULL,
                user_memory_content TEXT,
                user_memory_updated_at_ms INTEGER,
                user_memory_sha256 TEXT,
                clean_traces_json TEXT,
                last_updated_ms INTEGER NOT NULL
            )""".trimIndent(),
        )
        tx.execute("CREATE INDEX IF NOT EXISTS idx_skills_lifecycle ON $TABLE_SKILLS(lifecycle, trust_state)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_skill_proposals_status ON $TABLE_PENDING_PROPOSALS(status, created_at_ms)")
        tx.execute("CREATE INDEX IF NOT EXISTS idx_skill_ledger_skill ON $TABLE_CURATOR_LEDGER(skill_id, id)")
    }

    private fun decodeSnapshot(row: Map<String, Any?>): SkillVersionSnapshot = SkillVersionSnapshot(
        skillId = row.str("skill_id"),
        version = row.num("version").toInt(),
        contentSha256 = row.str("content_sha256"),
        spec = SkillSpecJsonCodec.decodeSkillSpec(row.str("spec_json")),
        recordedAtEpochMs = row.num("recorded_at_ms"),
    )

    private fun decodeAttachment(row: Map<String, Any?>): SkillAttachment {
        val blob = when (val raw = row["content_blob"]) {
            is ByteArray -> raw
            is String -> raw.toByteArray(StandardCharsets.UTF_8)
            else -> ByteArray(0)
        }
        return SkillAttachment(
            meta = SkillAttachmentMeta(
                refId = row.str("ref_id"),
                title = row.str("title"),
                mediaType = row.str("media_type"),
                sizeBytes = row.num("size_bytes").toInt(),
                contentSha256 = row.str("content_sha256"),
            ),
            content = blob,
        )
    }

    private fun decodeProposal(row: Map<String, Any?>): SkillProposal = SkillProposal(
        proposalId = row.str("proposal_id"),
        kind = SkillProposalKind.valueOf(row.str("kind")),
        targetSkillId = row.str("target_skill_id"),
        proposedSpec = SkillSpecJsonCodec.decodeSkillSpec(row.str("proposed_spec_json")),
        sourceTraceIds = SkillSpecJsonCodec.decodeStringList(row.str("source_trace_ids_json")),
        rationale = row.str("rationale"),
        status = SkillProposalStatus.valueOf(row.str("status")),
        createdAtEpochMs = row.num("created_at_ms"),
        decidedAtEpochMs = row.optNum("decided_at_ms"),
        decisionReason = row.optStr("decision_reason"),
    )

    private fun Map<String, Any?>.str(key: String): String = get(key)?.toString() ?: ""
    private fun Map<String, Any?>.optStr(key: String): String? = get(key)?.toString()
    private fun Map<String, Any?>.num(key: String): Long =
        (get(key) as? Number)?.toLong() ?: get(key)?.toString()?.toLongOrNull() ?: 0L
    private fun Map<String, Any?>.optNum(key: String): Long? =
        get(key)?.let { (it as? Number)?.toLong() ?: it.toString().toLongOrNull() }

    companion object {
        const val TABLE_SKILLS: String = "skills"
        const val TABLE_SKILL_VERSIONS: String = "skill_versions"
        const val TABLE_SKILL_ATTACHMENTS: String = "skill_attachments"
        const val TABLE_PENDING_PROPOSALS: String = "skill_pending_proposals"
        const val TABLE_CURATOR_LEDGER: String = "skill_curator_ledger"
        const val TABLE_NUDGE_STATE: String = "skill_nudge_state"

        val ALL_TABLES: Set<String> = setOf(
            TABLE_SKILLS,
            TABLE_SKILL_VERSIONS,
            TABLE_SKILL_ATTACHMENTS,
            TABLE_PENDING_PROPOSALS,
            TABLE_CURATOR_LEDGER,
            TABLE_NUDGE_STATE,
        )

        private const val NUDGE_SINGLETON_KEY = "singleton"
        private const val MAX_STORED_CLEAN_TRACES = 64
    }
}

/** Pure-Kotlin deterministic JSON serializer/parser (zero Android `org.json` dependency). */
internal object SkillSpecJsonCodec {
    private val jsonCodec = StrictJsonCodec(maxDepth = 48)

    fun encodeStringList(items: List<String>): String =
        items.joinToString(prefix = "[", postfix = "]") { quote(it) }

    fun decodeStringList(json: String): List<String> {
        val list = jsonCodec.parse(json) as? List<*> ?: return emptyList()
        return list.mapNotNull { it as? String }
    }

    fun encodeIntMap(map: Map<String, Int>): String =
        map.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { (k, v) ->
            "${quote(k)}:$v"
        }

    fun decodeIntMap(json: String): Map<String, Int> {
        val obj = jsonCodec.parse(json) as? Map<*, *> ?: return emptyMap()
        val out = linkedMapOf<String, Int>()
        for ((k, v) in obj) {
            val key = k as? String ?: continue
            val num = asInt(v) ?: continue
            out[key] = num
        }
        return out
    }

    fun encodeSkillSpec(spec: SkillSpec): String = buildString {
        append('{')
        appendField("schemaVersion", quote(spec.schemaVersion)); append(',')
        appendField("tier0", encodeTier0(spec.tier0)); append(',')
        appendField("tier1", encodeTier1(spec.tier1)); append(',')
        appendField("governance", encodeGovernance(spec.governance)); append(',')
        appendField("safetyInvariants", encodeSafety(spec.safetyInvariants)); append(',')
        appendField("telemetry", encodeTelemetry(spec.telemetry))
        append('}')
    }

    fun decodeSkillSpec(json: String): SkillSpec {
        val root = requireObj(jsonCodec.parse(json), "SkillSpec")
        val t0 = requireObj(root["tier0"], "tier0")
        val t1 = requireObj(root["tier1"], "tier1")
        val gov = requireObj(root["governance"], "governance")
        val inv = requireObj(root["safetyInvariants"], "safetyInvariants")
        val tel = requireObj(root["telemetry"], "telemetry")

        return SkillSpec(
            schemaVersion = asStr(root["schemaVersion"]) ?: SkillSpec.SCHEMA_VERSION_1_1,
            tier0 = Tier0Index(
                skillId = asStr(t0["skillId"]).orEmpty(),
                title = asStr(t0["title"]).orEmpty(),
                domain = SkillDomain.valueOf(asStr(t0["domain"]) ?: SkillDomain.WORKSTATION.name),
                level = SkillLevel.valueOf(asStr(t0["level"]) ?: SkillLevel.L2_SKELETON.name),
                summary = asStr(t0["summary"]).orEmpty(),
                triggerKeywords = asStringList(t0["triggerKeywords"]),
                contextHints = asStringList(t0["contextHints"]),
                requiresCapabilities = asStringList(t0["requiresCapabilities"]).toSet(),
                fallbackFor = asStringList(t0["fallbackFor"]).toSet(),
            ),
            tier1 = Tier1Body(
                instructions = asStr(t1["instructions"]).orEmpty(),
                slots = asObjList(t1["slots"]).map { s ->
                    SkillSlotSpec(
                        name = asStr(s["name"]).orEmpty(),
                        description = asStr(s["description"]).orEmpty(),
                        required = (s["required"] as? Boolean) ?: true,
                        sensitive = (s["sensitive"] as? Boolean) ?: false,
                        defaultValue = asStr(s["defaultValue"]),
                    )
                },
                preferences = asObjList(t1["preferences"]).map { p ->
                    SkillPreference(
                        key = asStr(p["key"]).orEmpty(),
                        rule = asStr(p["rule"]).orEmpty(),
                        rationale = asStr(p["rationale"]).orEmpty(),
                    )
                },
                skeleton = asObjList(t1["skeleton"]).map { st ->
                    val assertionObj = st["assertion"] as? Map<*, *>
                    SkillSkeletonStep(
                        stepId = asStr(st["stepId"]).orEmpty(),
                        domain = SkillDomain.valueOf(asStr(st["domain"]) ?: SkillDomain.WORKSTATION.name),
                        capability = asStr(st["capability"]).orEmpty(),
                        arguments = asStringMap(st["arguments"]),
                        declaredRisk = SkillRiskTier.valueOf(asStr(st["declaredRisk"]) ?: SkillRiskTier.L1_LOW.name),
                        assertion = assertionObj?.let { a ->
                            SkillStepAssertion(
                                assertionType = asStr(a["assertionType"]).orEmpty(),
                                expected = asStr(a["expected"]).orEmpty(),
                                params = asStringMap(a["params"]),
                            )
                        },
                        onMismatch = MismatchAction.valueOf(asStr(st["onMismatch"]) ?: MismatchAction.DEGRADE_TO_PLANNER.name),
                    )
                },
                attachments = asObjList(t1["attachments"]).map { att ->
                    SkillAttachmentMeta(
                        refId = asStr(att["refId"]).orEmpty(),
                        title = asStr(att["title"]).orEmpty(),
                        mediaType = asStr(att["mediaType"]) ?: "text/plain",
                        sizeBytes = asInt(att["sizeBytes"]) ?: 0,
                        contentSha256 = asStr(att["contentSha256"]).orEmpty(),
                    )
                },
            ),
            governance = SkillGovernance(
                origin = SkillOrigin.valueOf(asStr(gov["origin"]) ?: SkillOrigin.AGENT_DISTILLED.name),
                trustState = SkillTrustState.valueOf(asStr(gov["trustState"]) ?: SkillTrustState.TRUSTED.name),
                lifecycle = SkillLifecycle.valueOf(asStr(gov["lifecycle"]) ?: SkillLifecycle.ACTIVE.name),
                pinned = (gov["pinned"] as? Boolean) ?: false,
                locked = (gov["locked"] as? Boolean) ?: false,
                version = asInt(gov["version"]) ?: 1,
                contentSha256 = asStr(gov["contentSha256"]).orEmpty(),
                createdAtEpochMs = asLong(gov["createdAtEpochMs"]) ?: 0L,
                updatedAtEpochMs = asLong(gov["updatedAtEpochMs"]) ?: 0L,
                lastUsedEpochMs = asLong(gov["lastUsedEpochMs"]) ?: 0L,
            ),
            safetyInvariants = SafetyInvariants(
                neverBypassGate = (inv["neverBypassGate"] as? Boolean) ?: true,
                maxAutoRisk = SkillRiskTier.valueOf(asStr(inv["maxAutoRisk"]) ?: SkillRiskTier.L1_LOW.name),
                distillSourcePolicy = DistillSourcePolicy.valueOf(
                    asStr(inv["distillSourcePolicy"]) ?: DistillSourcePolicy.CLEAN_TRACES_ONLY.name,
                ),
            ),
            telemetry = SkillTelemetry(
                totalRuns = asInt(tel["totalRuns"]) ?: 0,
                consecutiveMismatches = asInt(tel["consecutiveMismatches"]) ?: 0,
                recentOutcomes = (tel["recentOutcomes"] as? List<*>)?.mapNotNull { it as? Boolean }.orEmpty(),
            ),
        )
    }

    fun encodeTraceList(traces: List<UnifiedTraceEvent>): String =
        traces.joinToString(prefix = "[", postfix = "]") { encodeTrace(it) }

    fun decodeTraceList(json: String): List<UnifiedTraceEvent> =
        asObjList(jsonCodec.parse(json)).map { tr ->
            val interv = tr["userIntervention"] as? Map<*, *>
            UnifiedTraceEvent(
                traceId = asStr(tr["traceId"]).orEmpty(),
                sessionId = asStr(tr["sessionId"]).orEmpty(),
                domain = SkillDomain.valueOf(asStr(tr["domain"]) ?: SkillDomain.WORKSTATION.name),
                intentCluster = asStr(tr["intentCluster"]).orEmpty(),
                intentSummary = asStr(tr["intentSummary"]).orEmpty(),
                keywords = asStringList(tr["keywords"]),
                steps = asObjList(tr["steps"]).map { st ->
                    val assertObj = st["assertion"] as? Map<*, *>
                    TraceStepRecord(
                        domain = SkillDomain.valueOf(asStr(st["domain"]) ?: SkillDomain.WORKSTATION.name),
                        capability = asStr(st["capability"]).orEmpty(),
                        arguments = asStringMap(st["arguments"]),
                        sensitiveKeys = asStringList(st["sensitiveKeys"]).toSet(),
                        declaredRisk = SkillRiskTier.valueOf(asStr(st["declaredRisk"]) ?: SkillRiskTier.L1_LOW.name),
                        success = (st["success"] as? Boolean) ?: true,
                        assertion = assertObj?.let { a ->
                            SkillStepAssertion(
                                assertionType = asStr(a["assertionType"]).orEmpty(),
                                expected = asStr(a["expected"]).orEmpty(),
                                params = asStringMap(a["params"]),
                            )
                        },
                    )
                },
                succeeded = (tr["succeeded"] as? Boolean) ?: true,
                tainted = (tr["tainted"] as? Boolean) ?: false,
                taintDetail = asStr(tr["taintDetail"]),
                userIntervention = interv?.let { u ->
                    UserIntervention(
                        correctionText = asStr(u["correctionText"]).orEmpty(),
                        preferenceKey = asStr(u["preferenceKey"]),
                        correctedCapability = asStr(u["correctedCapability"]),
                        correctedArguments = asStringMap(u["correctedArguments"]),
                    )
                },
                timestampEpochMs = asLong(tr["timestampEpochMs"]) ?: 0L,
            )
        }

    private fun encodeTrace(trace: UnifiedTraceEvent): String = buildString {
        append('{')
        appendField("traceId", quote(trace.traceId)); append(',')
        appendField("sessionId", quote(trace.sessionId)); append(',')
        appendField("domain", quote(trace.domain.name)); append(',')
        appendField("intentCluster", quote(trace.intentCluster)); append(',')
        appendField("intentSummary", quote(trace.intentSummary)); append(',')
        appendField("keywords", encodeStringList(trace.keywords)); append(',')
        appendField(
            "steps",
            trace.steps.joinToString(prefix = "[", postfix = "]") { st ->
                buildString {
                    append('{')
                    appendField("domain", quote(st.domain.name)); append(',')
                    appendField("capability", quote(st.capability)); append(',')
                    appendField("arguments", encodeStringMap(st.arguments)); append(',')
                    appendField("sensitiveKeys", encodeStringList(st.sensitiveKeys.sorted())); append(',')
                    appendField("declaredRisk", quote(st.declaredRisk.name)); append(',')
                    appendField("success", st.success.toString()); append(',')
                    appendField("assertion", st.assertion?.let(::encodeAssertion) ?: "null")
                    append('}')
                }
            },
        ); append(',')
        appendField("succeeded", trace.succeeded.toString()); append(',')
        appendField("tainted", trace.tainted.toString()); append(',')
        appendField("taintDetail", trace.taintDetail?.let(::quote) ?: "null"); append(',')
        appendField(
            "userIntervention",
            trace.userIntervention?.let { u ->
                buildString {
                    append('{')
                    appendField("correctionText", quote(u.correctionText)); append(',')
                    appendField("preferenceKey", u.preferenceKey?.let(::quote) ?: "null"); append(',')
                    appendField("correctedCapability", u.correctedCapability?.let(::quote) ?: "null"); append(',')
                    appendField("correctedArguments", encodeStringMap(u.correctedArguments))
                    append('}')
                }
            } ?: "null",
        ); append(',')
        appendField("timestampEpochMs", trace.timestampEpochMs.toString())
        append('}')
    }

    private fun encodeTier0(t0: Tier0Index): String = buildString {
        append('{')
        appendField("skillId", quote(t0.skillId)); append(',')
        appendField("title", quote(t0.title)); append(',')
        appendField("domain", quote(t0.domain.name)); append(',')
        appendField("level", quote(t0.level.name)); append(',')
        appendField("summary", quote(t0.summary)); append(',')
        appendField("triggerKeywords", encodeStringList(t0.triggerKeywords)); append(',')
        appendField("contextHints", encodeStringList(t0.contextHints)); append(',')
        appendField("requiresCapabilities", encodeStringList(t0.requiresCapabilities.sorted())); append(',')
        appendField("fallbackFor", encodeStringList(t0.fallbackFor.sorted()))
        append('}')
    }

    private fun encodeTier1(t1: Tier1Body): String = buildString {
        append('{')
        appendField("instructions", quote(t1.instructions)); append(',')
        appendField(
            "slots",
            t1.slots.joinToString(prefix = "[", postfix = "]") { s ->
                buildString {
                    append('{')
                    appendField("name", quote(s.name)); append(',')
                    appendField("description", quote(s.description)); append(',')
                    appendField("required", s.required.toString()); append(',')
                    appendField("sensitive", s.sensitive.toString()); append(',')
                    appendField("defaultValue", s.defaultValue?.let(::quote) ?: "null")
                    append('}')
                }
            },
        ); append(',')
        appendField(
            "preferences",
            t1.preferences.joinToString(prefix = "[", postfix = "]") { p ->
                buildString {
                    append('{')
                    appendField("key", quote(p.key)); append(',')
                    appendField("rule", quote(p.rule)); append(',')
                    appendField("rationale", quote(p.rationale))
                    append('}')
                }
            },
        ); append(',')
        appendField(
            "skeleton",
            t1.skeleton.joinToString(prefix = "[", postfix = "]") { st ->
                buildString {
                    append('{')
                    appendField("stepId", quote(st.stepId)); append(',')
                    appendField("domain", quote(st.domain.name)); append(',')
                    appendField("capability", quote(st.capability)); append(',')
                    appendField("arguments", encodeStringMap(st.arguments)); append(',')
                    appendField("declaredRisk", quote(st.declaredRisk.name)); append(',')
                    appendField("assertion", st.assertion?.let(::encodeAssertion) ?: "null"); append(',')
                    appendField("onMismatch", quote(st.onMismatch.name))
                    append('}')
                }
            },
        ); append(',')
        appendField(
            "attachments",
            t1.attachments.joinToString(prefix = "[", postfix = "]") { a ->
                buildString {
                    append('{')
                    appendField("refId", quote(a.refId)); append(',')
                    appendField("title", quote(a.title)); append(',')
                    appendField("mediaType", quote(a.mediaType)); append(',')
                    appendField("sizeBytes", a.sizeBytes.toString()); append(',')
                    appendField("contentSha256", quote(a.contentSha256))
                    append('}')
                }
            },
        )
        append('}')
    }

    private fun encodeAssertion(a: SkillStepAssertion): String = buildString {
        append('{')
        appendField("assertionType", quote(a.assertionType)); append(',')
        appendField("expected", quote(a.expected)); append(',')
        appendField("params", encodeStringMap(a.params))
        append('}')
    }

    private fun encodeGovernance(g: SkillGovernance): String = buildString {
        append('{')
        appendField("origin", quote(g.origin.name)); append(',')
        appendField("trustState", quote(g.trustState.name)); append(',')
        appendField("lifecycle", quote(g.lifecycle.name)); append(',')
        appendField("pinned", g.pinned.toString()); append(',')
        appendField("locked", g.locked.toString()); append(',')
        appendField("version", g.version.toString()); append(',')
        appendField("contentSha256", quote(g.contentSha256)); append(',')
        appendField("createdAtEpochMs", g.createdAtEpochMs.toString()); append(',')
        appendField("updatedAtEpochMs", g.updatedAtEpochMs.toString()); append(',')
        appendField("lastUsedEpochMs", g.lastUsedEpochMs.toString())
        append('}')
    }

    private fun encodeSafety(inv: SafetyInvariants): String = buildString {
        append('{')
        appendField("neverBypassGate", inv.neverBypassGate.toString()); append(',')
        appendField("maxAutoRisk", quote(inv.maxAutoRisk.name)); append(',')
        appendField("distillSourcePolicy", quote(inv.distillSourcePolicy.name))
        append('}')
    }

    private fun encodeTelemetry(t: SkillTelemetry): String = buildString {
        append('{')
        appendField("totalRuns", t.totalRuns.toString()); append(',')
        appendField("consecutiveMismatches", t.consecutiveMismatches.toString()); append(',')
        appendField("recentOutcomes", t.recentOutcomes.joinToString(prefix = "[", postfix = "]") { it.toString() })
        append('}')
    }

    private fun encodeStringMap(map: Map<String, String>): String =
        map.entries.sortedBy { it.key }.joinToString(prefix = "{", postfix = "}") { (k, v) ->
            "${quote(k)}:${quote(v)}"
        }

    private fun StringBuilder.appendField(name: String, rawJsonValue: String) {
        append(quote(name)).append(':').append(rawJsonValue)
    }

    private fun requireObj(raw: Any?, label: String): Map<*, *> =
        raw as? Map<*, *> ?: throw IllegalArgumentException("Expected JSON object for $label")

    private fun asStr(raw: Any?): String? = raw as? String

    private fun asLong(raw: Any?): Long? = when (raw) {
        is JsonNumber -> raw.asLongOrNull()
        is String -> raw.toLongOrNull()
        else -> null
    }

    private fun asInt(raw: Any?): Int? = when (raw) {
        is JsonNumber -> raw.asIntOrNull()
        is String -> raw.toIntOrNull()
        else -> null
    }

    private fun asStringList(raw: Any?): List<String> =
        (raw as? List<*>)?.mapNotNull { it as? String }.orEmpty()

    private fun asObjList(raw: Any?): List<Map<*, *>> =
        (raw as? List<*>)?.mapNotNull { it as? Map<*, *> }.orEmpty()

    private fun asStringMap(raw: Any?): Map<String, String> {
        val obj = raw as? Map<*, *> ?: return emptyMap()
        val out = linkedMapOf<String, String>()
        for ((k, v) in obj) {
            val key = k as? String ?: continue
            val value = v as? String ?: continue
            out[key] = value
        }
        return out
    }
}
