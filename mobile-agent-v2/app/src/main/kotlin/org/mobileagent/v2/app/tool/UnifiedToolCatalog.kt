package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.chat.tool.CoreChatTools
import org.mobileagent.v2.app.compaction.CompactedSegmentTool
import org.mobileagent.v2.app.rag.HostRagToolHandler
import org.mobileagent.v2.app.rag.MemorySearchToolHandler
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.WorkstationPolicyGate

/** Domains covered by the unified Kotlin tool catalog. */
enum class ToolCatalogDomain {
    WORKSTATION,
    CHAT,
    CORE_RUNTIME,
    HOST_EXTENSION_DYNAMIC,
    HOST_MCP_DYNAMIC,
}

/** Coarse risk tiers shared by workstation execution and catalog metadata. */
enum class UnifiedToolRiskTier {
    L0_READ_ONLY,
    L1_SANDBOX_AUTO,
    L2_HUMAN_APPROVAL,
}

/** Policy applied to untrusted tool output before it is fed back to a model. */
enum class UntrustedOutputPolicy {
    NONE,
    NONCE_FENCE,
    CHAT_TOOL_OUTPUT_GUARD,
    COMMAND_OUTPUT_GUARD,
}

private val UNIFIED_TOOL_NAME_REGEX = Regex("^[a-z][a-z0-9_.-]{1,63}$")
internal const val UNIFIED_TOOL_DESCRIPTION_MAX_CHARS = 140
private const val DEFAULT_WORKSTATION_MAX_OUTPUT_CHARS = 16_384

internal fun requiredParametersOf(parametersSchema: Map<String, Any?>): List<String> =
    (parametersSchema["required"] as? List<*>)
        .orEmpty()
        .mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }
        .distinct()

private fun schemaPropertiesOf(parametersSchema: Map<String, Any?>): Map<*, *> =
    parametersSchema["properties"] as? Map<*, *> ?: emptyMap<Any?, Any?>()

private fun toolSchemaFromParametersMap(
    parametersSchema: Map<String, Any?>,
    requiredParams: List<String>,
): ToolSchema {
    val requiredNames = requiredParams.toSet()
    val properties = schemaPropertiesOf(parametersSchema)
    val params = properties.entries.sortedBy { it.key.toString() }.map { (rawName, rawSpec) ->
        val paramName = rawName as String
        val spec = rawSpec as? Map<*, *> ?: emptyMap<Any?, Any?>()
        val enumValues = (spec["enum"] as? List<*>)
            .orEmpty()
            .mapNotNull { (it as? String)?.takeIf(String::isNotBlank) }
        val rawType = spec["type"] as? String
        val paramType = when {
            enumValues.isNotEmpty() -> ToolParamType.ENUM
            rawType == "integer" -> ToolParamType.INTEGER
            rawType == "number" -> ToolParamType.DOUBLE
            rawType == "boolean" -> ToolParamType.BOOLEAN
            else -> ToolParamType.STRING
        }
        ToolParamSpec(
            name = paramName,
            type = paramType,
            description = (spec["description"] as? String)?.takeIf(String::isNotBlank)
                ?: paramName.replace('_', ' '),
            required = paramName in requiredNames,
            allowedValues = enumValues,
            minNumber = (spec["minimum"] as? Number)?.toDouble(),
            maxNumber = (spec["maximum"] as? Number)?.toDouble(),
            minLength = (spec["minLength"] as? Number)?.toInt(),
            maxLength = (spec["maxLength"] as? Number)?.toInt(),
        )
    }
    return ToolSchema(
        params = params,
        allowAdditionalParams = (parametersSchema["additionalProperties"] as? Boolean) ?: false,
    )
}

private fun defaultRiskTierForSideEffect(sideEffect: ToolSideEffect): UnifiedToolRiskTier = when (sideEffect) {
    ToolSideEffect.READ_ONLY -> UnifiedToolRiskTier.L0_READ_ONLY
    ToolSideEffect.LOCAL_STATE_WRITE, ToolSideEffect.UI_MUTATION -> UnifiedToolRiskTier.L1_SANDBOX_AUTO
    ToolSideEffect.EXTERNAL_NETWORK, ToolSideEffect.HIGH_RISK_COMMIT -> UnifiedToolRiskTier.L2_HUMAN_APPROVAL
}

/**
 * Immutable, validated descriptor shared by workstation, chat, core runtime and dynamic host
 * extension catalogs. Dynamic extension descriptors are forced into the fail-closed L2 bucket.
 */
data class UnifiedToolDescriptor(
    val name: String,
    val domain: ToolCatalogDomain,
    val description: String,
    val parametersSchema: Map<String, Any?>,
    val defaultRiskTier: UnifiedToolRiskTier,
    val untrustedOutputPolicy: UntrustedOutputPolicy,
    val readOnly: Boolean,
    val guidance: String = "",
    val isDynamicExtension: Boolean = false,
    val requiredParams: List<String> = requiredParametersOf(parametersSchema),
) {
    init {
        require(UNIFIED_TOOL_NAME_REGEX.matches(name)) { "Invalid unified tool name: $name" }
        require(description.isNotBlank() && description.length <= UNIFIED_TOOL_DESCRIPTION_MAX_CHARS) {
            "Unified tool description must be non-blank and <= $UNIFIED_TOOL_DESCRIPTION_MAX_CHARS chars: $name"
        }
        require(parametersSchema["type"] == "object") { "Unified tool schema must be an object: $name" }
        val rawProperties = parametersSchema["properties"]
        require(rawProperties == null || rawProperties is Map<*, *>) {
            "Unified tool schema properties must be a map: $name"
        }
        val rawRequired = parametersSchema["required"]
        require(rawRequired == null || (rawRequired is List<*> && rawRequired.all { it is String && it.isNotBlank() })) {
            "Unified tool schema required must be a string list: $name"
        }
        val rawAdditional = parametersSchema["additionalProperties"]
        require(rawAdditional == null || rawAdditional is Boolean) {
            "Unified tool schema additionalProperties must be boolean: $name"
        }
        val schemaRequired = requiredParametersOf(parametersSchema)
        require(requiredParams.toSet() == schemaRequired.toSet()) {
            "requiredParams must match schema required list: $name"
        }
        val propertyNames = (rawProperties as? Map<*, *>).orEmpty().keys.mapNotNull { it as? String }.toSet()
        require(schemaRequired.all { it in propertyNames }) {
            "Unified tool schema required names must exist in properties: $name"
        }
        if (isDynamicExtension) {
            require(defaultRiskTier == UnifiedToolRiskTier.L2_HUMAN_APPROVAL) {
                "Dynamic host extension tools must require L2 human approval: $name"
            }
            require(!readOnly) { "Dynamic host extension tools must be non-read-only: $name" }
            require(untrustedOutputPolicy != UntrustedOutputPolicy.NONE) {
                "Dynamic host extension tools must declare an untrusted output policy: $name"
            }
        }
    }

    fun toToolSpec(
        category: ToolCategory = ToolCategory.EXTERNAL_DIAG,
        maxOutputChars: Int = DEFAULT_WORKSTATION_MAX_OUTPUT_CHARS,
    ): ToolSpec {
        val sideEffect = when {
            readOnly -> ToolSideEffect.READ_ONLY
            isDynamicExtension -> ToolSideEffect.HIGH_RISK_COMMIT
            else -> ToolSideEffect.LOCAL_STATE_WRITE
        }
        return ToolSpec(
            name = name,
            category = category,
            description = description,
            sideEffect = sideEffect,
            schema = toolSchemaFromParametersMap(parametersSchema, requiredParams),
            maxOutputChars = maxOutputChars,
        )
    }

    fun toChatToolSpec(): ChatToolSpec = ChatToolSpec(
        name = name,
        description = description,
        parametersSchema = parametersSchema,
        readOnly = readOnly,
        guidance = guidance,
    )

    fun toOpenAiFunctionMap(): Map<String, Any?> = toChatToolSpec().toOpenAiToolDefinition()
}

/** Projects an existing [ToolSpec] into the unified descriptor contract without losing schema fields. */
fun ToolSpec.toUnifiedDescriptor(
    domain: ToolCatalogDomain = ToolCatalogDomain.CORE_RUNTIME,
    defaultRiskTier: UnifiedToolRiskTier = defaultRiskTierForSideEffect(sideEffect),
    untrustedOutputPolicy: UntrustedOutputPolicy = UntrustedOutputPolicy.NONE,
    guidance: String = "",
    isDynamicExtension: Boolean = false,
): UnifiedToolDescriptor {
    val schemaMap = schema.toOpenAiParametersMap()
    return UnifiedToolDescriptor(
        name = name,
        domain = domain,
        description = description,
        parametersSchema = schemaMap,
        defaultRiskTier = defaultRiskTier,
        untrustedOutputPolicy = untrustedOutputPolicy,
        readOnly = sideEffect == ToolSideEffect.READ_ONLY,
        guidance = guidance,
        isDynamicExtension = isDynamicExtension,
        requiredParams = requiredParametersOf(schemaMap),
    )
}

/** Projects an existing [ChatToolSpec] into the unified descriptor contract. */
fun ChatToolSpec.toUnifiedDescriptor(
    domain: ToolCatalogDomain = ToolCatalogDomain.CHAT,
    defaultRiskTier: UnifiedToolRiskTier =
        if (readOnly) UnifiedToolRiskTier.L0_READ_ONLY else UnifiedToolRiskTier.L2_HUMAN_APPROVAL,
    untrustedOutputPolicy: UntrustedOutputPolicy =
        if (readOnly) UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD else UntrustedOutputPolicy.NONE,
    isDynamicExtension: Boolean = false,
): UnifiedToolDescriptor = UnifiedToolDescriptor(
    name = name,
    domain = domain,
    description = description,
    parametersSchema = parametersSchema,
    defaultRiskTier = defaultRiskTier,
    untrustedOutputPolicy = untrustedOutputPolicy,
    readOnly = readOnly,
    guidance = guidance,
    isDynamicExtension = isDynamicExtension,
)

/**
 * Single source of truth for Kotlin-side static tool metadata:
 * workstation (17 tools), main-chat static tools (9 tools), shared core-runtime tools
 * (1 unified read-only read_compacted_segment tool added by H4), plus ToolSpec compatibility queries.
 * Dynamic host extensions are intentionally NOT part of this static table.
 */
object UnifiedToolCatalog {
    const val TOOL_FINAL_ANSWER = "final_answer"

    private val staticDescriptors: List<UnifiedToolDescriptor> = run {
        val all = workstationDescriptors() + chatDescriptors() + coreRuntimeDescriptors()
        val conflicts = findConflicts(all)
        check(conflicts.isEmpty()) { "UnifiedToolCatalog static conflicts: $conflicts" }
        all
    }

    private val staticByName: Map<String, UnifiedToolDescriptor> =
        staticDescriptors.associateBy { it.name }

    private fun workstationSchema(fields: List<String>, required: Set<String>): Map<String, Any?> =
        ToolSchema(
            fields.map { field ->
                ToolParamSpec(
                    name = field,
                    type = ToolParamType.STRING,
                    description = field.replace('_', ' '),
                    required = field in required,
                )
            },
        ).toOpenAiParametersMap()

    private fun workstationDescriptor(
        name: String,
        description: String,
        fields: List<String>,
        required: Set<String> = emptySet(),
        riskTier: UnifiedToolRiskTier,
        readOnly: Boolean,
        untrustedOutputPolicy: UntrustedOutputPolicy,
    ): UnifiedToolDescriptor = UnifiedToolDescriptor(
        name = name,
        domain = ToolCatalogDomain.WORKSTATION,
        description = description,
        parametersSchema = workstationSchema(fields, required),
        defaultRiskTier = riskTier,
        untrustedOutputPolicy = untrustedOutputPolicy,
        readOnly = readOnly,
    )

    private fun workstationDescriptors(): List<UnifiedToolDescriptor> = listOf(
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_LIST_TREE,
            description = "List files in workspace",
            fields = listOf("path", "max_depth", "max_entries"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_GLOB_FILES,
            description = "Find files matching glob",
            fields = listOf("pattern", "path", "max_results"),
            required = setOf("pattern"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_READ_FILE,
            description = "Read lines of a workspace text file",
            fields = listOf("path", "start_line", "end_line"),
            required = setOf("path"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_READ_DOCUMENT,
            description = "Extract structured text from a document",
            fields = listOf("path"),
            required = setOf("path"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_RG_SEARCH,
            description = "Search workspace text files",
            fields = listOf("query", "path", "max_matches"),
            required = setOf("query"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_GIT_INSPECT,
            description = "Run read-only git inspection",
            fields = listOf("subcommand", "args"),
            required = setOf("subcommand"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_WEB_SEARCH,
            description = "Search public web",
            fields = listOf("query", "max_results"),
            required = setOf("query"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_READ_URL,
            description = "Fetch public webpage text",
            fields = listOf("url"),
            required = setOf("url"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_UPDATE_TODO,
            description = "Update plan checklist progress",
            fields = listOf("todo_id", "status", "note"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_APPLY_PATCH,
            description = "Edit a file with snapshot",
            fields = listOf("path", "old_text", "new_text", "edits_json", "full_content"),
            required = setOf("path"),
            riskTier = UnifiedToolRiskTier.L1_SANDBOX_AUTO,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_EXPORT_DOCUMENT,
            description = "Export a document deliverable",
            fields = listOf("path", "title", "content"),
            required = setOf("path", "content"),
            riskTier = UnifiedToolRiskTier.L1_SANDBOX_AUTO,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_DELETE_FILE,
            description = "Delete a file with snapshot",
            fields = listOf("path"),
            required = setOf("path"),
            riskTier = UnifiedToolRiskTier.L1_SANDBOX_AUTO,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_MOVE_FILE,
            description = "Move or rename a file with snapshot",
            fields = listOf("source", "destination"),
            required = setOf("source", "destination"),
            riskTier = UnifiedToolRiskTier.L1_SANDBOX_AUTO,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_RUN_COMMAND,
            description = "Run an approved workspace command",
            fields = listOf("command", "cwd", "timeout_sec"),
            required = setOf("command"),
            riskTier = UnifiedToolRiskTier.L2_HUMAN_APPROVAL,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.COMMAND_OUTPUT_GUARD,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_ASK_USER,
            description = "Ask a concise clarification",
            fields = listOf("question", "options"),
            required = setOf("question"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
        workstationDescriptor(
            name = WorkstationPolicyGate.TOOL_SPAWN_SUBAGENT,
            description = "Delegate a focused subtask",
            fields = listOf("role", "name", "task", "scope"),
            required = setOf("role", "task"),
            riskTier = UnifiedToolRiskTier.L1_SANDBOX_AUTO,
            readOnly = false,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        workstationDescriptor(
            name = TOOL_FINAL_ANSWER,
            description = "Complete the task and present a concise summary",
            fields = listOf("summary", "verification", "status"),
            required = setOf("summary"),
            riskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            readOnly = true,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONE,
        ),
    )

    private fun chatDescriptors(): List<UnifiedToolDescriptor> = listOf(
        CoreChatTools.INSPECT_SCREEN_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        CoreChatTools.COMPARE_PRICES_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        CoreChatTools.RECORD_LANGUAGE_NOTE_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        CoreChatTools.SEARCH_KNOWLEDGE_BASE_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        CoreChatTools.READ_WORKSPACE_DOCUMENT_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        CoreChatTools.LIST_GUI_PLAYBOOKS_SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
        AuditedNodeChatTool.spec.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L2_HUMAN_APPROVAL,
            untrustedOutputPolicy = UntrustedOutputPolicy.COMMAND_OUTPUT_GUARD,
        ),
        // RAG handlers also wrap the outer body in ChatToolOutputGuard; their payloads carry
        // fresh random-nonce fences from RagPromptFormatter/DehydrationFirewall.
        MemorySearchToolHandler.SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
        HostRagToolHandler.SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CHAT,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.NONCE_FENCE,
        ),
    )

    // H4 shared read-only tool consumed by both Workstation and main chat catalogs.
    private fun coreRuntimeDescriptors(): List<UnifiedToolDescriptor> = listOf(
        CompactedSegmentTool.SPEC.toUnifiedDescriptor(
            domain = ToolCatalogDomain.CORE_RUNTIME,
            defaultRiskTier = UnifiedToolRiskTier.L0_READ_ONLY,
            untrustedOutputPolicy = UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD,
        ),
    )

    private fun findConflicts(descriptors: Iterable<UnifiedToolDescriptor>): List<String> {
        val names = descriptors.map { it.name }
        return names.groupingBy { it }.eachCount()
            .filterValues { it > 1 }
            .toSortedMap()
            .map { (name, count) -> "Duplicate unified tool name '$name' ($count definitions)" }
    }

    fun allStaticDescriptors(): List<UnifiedToolDescriptor> = staticDescriptors

    fun find(name: String): UnifiedToolDescriptor? = staticByName[name]

    fun listByDomain(domain: ToolCatalogDomain): List<UnifiedToolDescriptor> =
        staticDescriptors.filter { it.domain == domain }

    fun validateNoConflicts(descriptors: Iterable<UnifiedToolDescriptor> = allStaticDescriptors()): List<String> =
        findConflicts(descriptors)
}
