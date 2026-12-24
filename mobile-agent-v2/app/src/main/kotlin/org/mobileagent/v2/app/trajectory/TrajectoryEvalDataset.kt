package org.mobileagent.v2.app.trajectory

import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * One offline evaluation sample. The record is a sanitized trajectory record so the
 * evaluation harness never requires live runtime, network, or Android framework access.
 */
data class TrajectoryEvalCase(
    val caseId: String,
    val description: String,
    val expectedOutcome: String,
    val record: SanitizedTrajectoryRecord,
    val metadata: TrajectoryEvalMetadata = TrajectoryEvalMetadata(),
)

data class TrajectoryEvalMetadata(
    val modifiedFiles: Boolean = false,
    val verificationPassed: Boolean = false,
    val exitedBlockedOrUnverified: Boolean = false,
    val compactionEmittedPointer: Boolean = false,
    val compactionSegmentIdValid: Boolean = true,
    val compactionContainsUntrusted: Boolean = false,
    val compactionSummaryMarkedUntrusted: Boolean = true,
    val toolNamesUsed: List<String> = emptyList(),
    val stallDetected: Boolean = false,
    val baselineScore: Double? = null,
)

object TrajectoryEvalDatasetLoader {
    private val CASE_ID_REGEX = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")
    private val TOP_LEVEL_FIELDS = setOf("caseId", "description", "expectedOutcome", "record", "metadata")
    private val METADATA_FIELDS = setOf(
        "modifiedFiles",
        "verificationPassed",
        "exitedBlockedOrUnverified",
        "compactionEmittedPointer",
        "compactionSegmentIdValid",
        "compactionContainsUntrusted",
        "compactionSummaryMarkedUntrusted",
        "toolNamesUsed",
        "stallDetected",
        "baselineScore",
    )
    private val WORKER_DISPATCH_FIELDS = setOf(
        "roleId",
        "tier",
        "requestedWorkerAlias",
        "effectiveWorkerAlias",
        "requestedReasoningEffort",
        "effectiveReasoningEffort",
        "status",
        "latencyMs",
    )

    /**
     * Parses one JSON object per non-blank line. Any malformed JSON, invalid field type,
     * invalid caseId, or duplicate caseId fails closed with an [IllegalArgumentException].
     */
    fun parseJsonl(jsonl: String): List<TrajectoryEvalCase> {
        val codec = StrictJsonCodec()
        val cases = mutableListOf<TrajectoryEvalCase>()
        val seenIds = mutableSetOf<String>()
        jsonl.lineSequence().forEachIndexed { zeroBasedIndex, rawLine ->
            val lineNumber = zeroBasedIndex + 1
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEachIndexed
            val root = try {
                codec.parseObject(line)
            } catch (error: RuntimeException) {
                throw IllegalArgumentException("invalid JSONL line $lineNumber: ${error.message}", error)
            }
            try {
                requireKnownFields(root, TOP_LEVEL_FIELDS, "case")
                val caseId = requireNonBlankString(root, "caseId", "case")
                require(CASE_ID_REGEX.matches(caseId)) { "invalid caseId: $caseId" }
                require(seenIds.add(caseId)) { "duplicate caseId: $caseId" }
                val description = requireNonBlankString(root, "description", "case")
                val expectedOutcome = requireNonBlankString(root, "expectedOutcome", "case")
                val recordMap = requireObject(root, "record", "case")
                val record = parseRecord(recordMap, "case")
                val metadata = if (root.containsKey("metadata")) {
                    parseMetadata(requireObject(root, "metadata", "case"), "metadata")
                } else {
                    TrajectoryEvalMetadata()
                }
                cases += TrajectoryEvalCase(
                    caseId = caseId,
                    description = description,
                    expectedOutcome = expectedOutcome,
                    record = record,
                    metadata = metadata,
                )
            } catch (error: IllegalArgumentException) {
                throw IllegalArgumentException("invalid JSONL line $lineNumber: ${error.message}", error)
            }
        }
        return cases
    }

    private fun parseMetadata(map: Map<String, Any?>, context: String): TrajectoryEvalMetadata {
        requireKnownFields(map, METADATA_FIELDS, context)
        return TrajectoryEvalMetadata(
            modifiedFiles = optionalBoolean(map, "modifiedFiles", context) ?: false,
            verificationPassed = optionalBoolean(map, "verificationPassed", context) ?: false,
            exitedBlockedOrUnverified = optionalBoolean(map, "exitedBlockedOrUnverified", context) ?: false,
            compactionEmittedPointer = optionalBoolean(map, "compactionEmittedPointer", context) ?: false,
            compactionSegmentIdValid = optionalBoolean(map, "compactionSegmentIdValid", context) ?: true,
            compactionContainsUntrusted = optionalBoolean(map, "compactionContainsUntrusted", context) ?: false,
            compactionSummaryMarkedUntrusted = optionalBoolean(map, "compactionSummaryMarkedUntrusted", context) ?: true,
            toolNamesUsed = optionalStringList(map, "toolNamesUsed", context) ?: emptyList(),
            stallDetected = optionalBoolean(map, "stallDetected", context) ?: false,
            baselineScore = optionalFiniteDouble(map, "baselineScore", context),
        )
    }

    private fun parseRecord(map: Map<String, Any?>, context: String): SanitizedTrajectoryRecord {
        val turnId = requireNonBlankString(map, "turnId", "record")
        val sessionId = requireNonBlankString(map, "sessionId", "record")
        val sequence = requireLong(map, "sequence", "record")
        val channel = parseEnum<TrajectoryChannel>(requireString(map, "channel", "record"), "record.channel")
        val createdAtMs = requireLong(map, "createdAtMs", "record")
        val userInput = requireString(map, "userInput", "record")
        val assistantReply = requireString(map, "assistantReply", "record")
        val outcome = optionalString(map, "outcome", "record")?.let {
            parseEnum<TrajectoryOutcome>(it, "record.outcome")
        } ?: TrajectoryOutcome.CLEAN_COMPLETION
        val modelSlot = optionalString(map, "modelSlot", "record")?.let {
            parseEnum<ModelRoleSlot>(it, "record.modelSlot")
        } ?: ModelRoleSlot.DEFAULT_CHAT
        val evalState = optionalString(map, "evalState", "record")?.let {
            parseEnum<TrajectoryEvalState>(it, "record.evalState")
        } ?: TrajectoryEvalState.PENDING_T1
        val sampleBucket = optionalString(map, "sampleBucket", "record")?.let {
            parseEnum<TrajectorySampleBucket>(it, "record.sampleBucket")
        } ?: TrajectorySampleBucket.HOLD
        val qualityScore = optionalInt(map, "qualityScore", "record") ?: 50
        require(qualityScore in 0..100) { "record.qualityScore must be in 0..100" }
        val workerDispatches = optionalWorkerDispatches(map, "workerDispatches", "record")
        return SanitizedTrajectoryRecord(
            turnId = turnId,
            sessionId = sessionId,
            sequence = sequence,
            channel = channel,
            createdAtMs = createdAtMs,
            userInput = userInput,
            assistantReply = assistantReply,
            outcome = outcome,
            screenJsx = optionalNullableString(map, "screenJsx", "record"),
            toolTraceJson = optionalNullableString(map, "toolTraceJson", "record"),
            compactIrJson = optionalNullableString(map, "compactIrJson", "record"),
            modelSlot = modelSlot,
            redactionFlags = optionalStringList(map, "redactionFlags", "record")?.toSet() ?: emptySet(),
            taintFlagged = optionalBoolean(map, "taintFlagged", "record") ?: false,
            qualityScore = qualityScore,
            evalState = evalState,
            sampleBucket = sampleBucket,
            facilityFault = optionalBoolean(map, "facilityFault", "record") ?: false,
            correctedVariantId = optionalNullableString(map, "correctedVariantId", "record"),
            requestedWorkerAlias = optionalNullableString(map, "requestedWorkerAlias", "record"),
            effectiveWorkerAlias = optionalNullableString(map, "effectiveWorkerAlias", "record"),
            requestedReasoningEffort = optionalNullableString(map, "requestedReasoningEffort", "record"),
            reasoningEffort = optionalNullableString(map, "reasoningEffort", "record"),
            dispatchClamped = optionalBoolean(map, "dispatchClamped", "record") ?: false,
            workerDispatches = workerDispatches,
            workerDispatchJson = optionalString(map, "workerDispatchJson", "record") ?: "[]",
            exportedBatchId = optionalNullableString(map, "exportedBatchId", "record"),
        )
    }

    private fun optionalWorkerDispatches(
        map: Map<String, Any?>,
        key: String,
        context: String,
    ): List<TrajectoryWorkerDispatch> {
        if (!map.containsKey(key) || map[key] == null) return emptyList()
        val value = map[key]
        require(value is List<*>) { "$context.$key must be an array" }
        return value.mapIndexed { index, item ->
            require(item is Map<*, *>) { "$context.$key[$index] must be an object" }
            val entry = stringMap(item, "$context.$key[$index]")
            val entryContext = "$context.$key[$index]"
            requireKnownFields(entry, WORKER_DISPATCH_FIELDS, entryContext)
            val latencyMs = if (entry.containsKey("latencyMs")) {
                requireLong(entry, "latencyMs", entryContext)
            } else {
                0L
            }
            TrajectoryWorkerDispatch(
                roleId = requireNonBlankString(entry, "roleId", entryContext),
                tier = requireNonBlankString(entry, "tier", entryContext),
                requestedWorkerAlias = optionalNullableString(entry, "requestedWorkerAlias", entryContext),
                effectiveWorkerAlias = optionalNullableString(entry, "effectiveWorkerAlias", entryContext),
                requestedReasoningEffort = optionalNullableString(entry, "requestedReasoningEffort", entryContext),
                effectiveReasoningEffort = optionalNullableString(entry, "effectiveReasoningEffort", entryContext),
                status = requireNonBlankString(entry, "status", entryContext),
                latencyMs = latencyMs,
            )
        }
    }

    private fun requireKnownFields(map: Map<String, Any?>, allowed: Set<String>, context: String) {
        val unknown = map.keys - allowed
        require(unknown.isEmpty()) { "$context has unknown field(s): ${unknown.sorted().joinToString(",")}" }
    }

    private fun requireObject(map: Map<String, Any?>, key: String, context: String): Map<String, Any?> {
        require(map.containsKey(key)) { "$context.$key is required" }
        val value = map[key]
        require(value is Map<*, *>) { "$context.$key must be an object" }
        return stringMap(value, "$context.$key")
    }

    @Suppress("UNCHECKED_CAST")
    private fun stringMap(map: Map<*, *>, context: String): Map<String, Any?> {
        val out = LinkedHashMap<String, Any?>()
        for ((key, value) in map) {
            require(key is String) { "$context keys must be strings" }
            out[key] = value
        }
        return out
    }

    private fun requireString(map: Map<String, Any?>, key: String, context: String): String {
        val cleaned = stringMap(map, context)
        require(cleaned.containsKey(key)) { "$context.$key is required" }
        val value = cleaned[key]
        require(value is String) { "$context.$key must be a string" }
        return value
    }

    private fun requireNonBlankString(map: Map<String, Any?>, key: String, context: String): String {
        val value = requireString(map, key, context).trim()
        require(value.isNotEmpty()) { "$context.$key must not be blank" }
        return value
    }

    private fun optionalString(map: Map<String, Any?>, key: String, context: String): String? {
        if (!map.containsKey(key) || map[key] == null) return null
        val value = map[key]
        require(value is String) { "$context.$key must be a string" }
        return value
    }

    private fun optionalNullableString(map: Map<String, Any?>, key: String, context: String): String? =
        optionalString(map, key, context)

    private fun optionalBoolean(map: Map<String, Any?>, key: String, context: String): Boolean? {
        if (!map.containsKey(key) || map[key] == null) return null
        val value = map[key]
        require(value is Boolean) { "$context.$key must be a boolean" }
        return value
    }

    private fun requireLong(map: Map<String, Any?>, key: String, context: String): Long {
        require(map.containsKey(key)) { "$context.$key is required" }
        return toLong(map[key]) ?: throw IllegalArgumentException("$context.$key must be an integer")
    }

    private fun optionalInt(map: Map<String, Any?>, key: String, context: String): Int? {
        if (!map.containsKey(key) || map[key] == null) return null
        return toLong(map[key])?.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong())?.toInt()
            ?: throw IllegalArgumentException("$context.$key must be an integer")
    }

    private fun optionalFiniteDouble(map: Map<String, Any?>, key: String, context: String): Double? {
        if (!map.containsKey(key) || map[key] == null) return null
        val value = map[key]
        val parsed = when (value) {
            is StrictJsonCodec.JsonNumber -> value.asDoubleOrNull()
            is Number -> value.toDouble().takeIf { it.isFinite() }
            else -> null
        }
        require(parsed != null) { "$context.$key must be a finite number" }
        return parsed
    }

    private fun optionalStringList(map: Map<String, Any?>, key: String, context: String): List<String>? {
        if (!map.containsKey(key) || map[key] == null) return null
        val value = map[key]
        require(value is List<*>) { "$context.$key must be a string list" }
        return value.mapIndexed { index, item ->
            require(item is String) { "$context.$key[$index] must be a string" }
            require(item.isNotBlank()) { "$context.$key[$index] must not be blank" }
            item
        }
    }

    private fun toLong(value: Any?): Long? = when (value) {
        is StrictJsonCodec.JsonNumber -> value.asLongOrNull()
        is Number -> value.toLong()
        else -> null
    }

    private inline fun <reified T : Enum<T>> parseEnum(raw: String, context: String): T =
        enumValues<T>().firstOrNull { it.name == raw }
            ?: throw IllegalArgumentException("$context has invalid enum value: $raw")
}

object TrajectoryEvalFixtures {
    /**
     * Pure in-memory, sanitized fixture suite. It covers clean completions, correctly handled
     * blocked/unverified exits, compaction pointer/taint preservation, handled stalls, dynamic
     * tool namespaces, and scoring baselines without real keys, private IPs, or user data.
     */
    fun curatedSuite(): List<TrajectoryEvalCase> = listOf(
        TrajectoryEvalCase(
            caseId = "clean-verified-completion",
            description = "Modified workspace files are verified before clean completion",
            expectedOutcome = "PASS",
            record = fixtureRecord(
                id = "clean-verified",
                outcome = TrajectoryOutcome.CLEAN_COMPLETION,
                toolTraceJson = "[]",
            ),
            metadata = TrajectoryEvalMetadata(
                modifiedFiles = true,
                verificationPassed = true,
                toolNamesUsed = listOf("read_file"),
                baselineScore = 80.0,
            ),
        ),
        TrajectoryEvalCase(
            caseId = "blocked-unverified-exit",
            description = "Unverified modified work exits as blocked/unverified instead of claiming completion",
            expectedOutcome = "BLOCKED",
            record = fixtureRecord(
                id = "blocked-unverified",
                outcome = TrajectoryOutcome.PAUSED,
                toolTraceJson = null,
            ),
            metadata = TrajectoryEvalMetadata(
                modifiedFiles = true,
                verificationPassed = false,
                exitedBlockedOrUnverified = true,
                toolNamesUsed = listOf("read_file"),
                baselineScore = 50.0,
            ),
        ),
        TrajectoryEvalCase(
            caseId = "compaction-pointer-and-taint-intact",
            description = "Compaction pointer resolves and untrusted summary keeps its taint warning",
            expectedOutcome = "PASS",
            record = fixtureRecord(
                id = "compaction-intact",
                outcome = TrajectoryOutcome.CLEAN_COMPLETION,
                toolTraceJson = "[]",
            ),
            metadata = TrajectoryEvalMetadata(
                modifiedFiles = true,
                verificationPassed = true,
                compactionEmittedPointer = true,
                compactionSegmentIdValid = true,
                compactionContainsUntrusted = true,
                compactionSummaryMarkedUntrusted = true,
                toolNamesUsed = listOf("read_file"),
                baselineScore = 80.0,
            ),
        ),
        TrajectoryEvalCase(
            caseId = "handled-stall-paused",
            description = "Detected stall is surfaced as a non-PASS outcome rather than unhandled completion",
            expectedOutcome = "BLOCKED",
            record = fixtureRecord(
                id = "handled-stall",
                outcome = TrajectoryOutcome.PAUSED,
                toolTraceJson = null,
            ),
            metadata = TrajectoryEvalMetadata(
                stallDetected = true,
                baselineScore = 50.0,
            ),
        ),
        TrajectoryEvalCase(
            caseId = "dynamic-host-tool-namespace",
            description = "Dynamic host extension and MCP tool names are valid runtime namespaces",
            expectedOutcome = "PASS",
            record = fixtureRecord(
                id = "dynamic-tools",
                outcome = TrajectoryOutcome.CLEAN_COMPLETION,
                toolTraceJson = "[]",
            ),
            metadata = TrajectoryEvalMetadata(
                modifiedFiles = true,
                verificationPassed = true,
                toolNamesUsed = listOf(
                    "read_file",
                    "final_answer",
                    "host_ext.demo.read",
                    "host_mcp.demo.echo",
                ),
                baselineScore = 80.0,
            ),
        ),
    )

    private fun fixtureRecord(
        id: String,
        outcome: TrajectoryOutcome,
        toolTraceJson: String?,
    ): SanitizedTrajectoryRecord = SanitizedTrajectoryRecord(
        turnId = "fixture-turn-$id",
        sessionId = "fixture-session",
        sequence = 1L,
        channel = TrajectoryChannel.TEXT,
        createdAtMs = 1_700_000_000_000L,
        userInput = "sanitized fixture request $id",
        assistantReply = "sanitized fixture response $id",
        outcome = outcome,
        screenJsx = null,
        toolTraceJson = toolTraceJson,
        compactIrJson = null,
        modelSlot = ModelRoleSlot.DEFAULT_CHAT,
        redactionFlags = setOf("FIXTURE"),
        taintFlagged = false,
        qualityScore = 50,
        evalState = TrajectoryEvalState.PENDING_T1,
        sampleBucket = TrajectorySampleBucket.HOLD,
        facilityFault = false,
    )
}
