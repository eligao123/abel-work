package org.mobileagent.v2.app.variant

import org.mobileagent.v2.app.ReasoningEffort
import org.mobileagent.v2.app.screen.ScreenAnalysisPreset
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale

/** Origin classification for an active or persisted task variant. */
enum class VariantOrigin(val wireValue: String, val labelZh: String) {
    GENERAL("general", "通用"),
    SEED("seed", "内置种子"),
    AD_HOC("ad_hoc", "瞬时专精"),
    PROMOTED("promoted", "常驻专精"),
    ;

    companion object {
        fun fromWire(raw: String?): VariantOrigin? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireValue == normalized || it.name.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

/** Logical model routing slot decoupled from concrete provider/key pools (implemented by line 4A). */
enum class ModelRoleSlot(val wireValue: String, val labelZh: String) {
    DEFAULT_CHAT("default_chat", "默认对话"),
    FAST_ROUTER("fast_router", "极速路由"),
    TOOL_RELIABLE("tool_reliable", "工具可靠"),
    LONG_WRITING("long_writing", "长文写作"),
    MULTILINGUAL_AUDIO("multilingual_audio", "多语种音频"),
    ;

    companion object {
        fun fromWire(raw: String?): ModelRoleSlot? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireValue == normalized || it.name.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

/**
 * Fail-closed risk ceiling for a variant.
 * Strictly capped to read-only or audited-external execution; no bypass/unrestricted tier exists.
 */
enum class VariantRiskCap(val wireValue: String, val labelZh: String) {
    READ_ONLY("read_only", "只读安全"),
    AUDITED_EXTERNAL("audited_external", "受审外部"),
    ;

    companion object {
        fun fromWire(raw: String?): VariantRiskCap? {
            val normalized = raw?.trim()?.lowercase(Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wireValue == normalized || it.name.equals(raw.trim(), ignoreCase = true) }
        }
    }
}

/** Why the orchestrator selected or retained the resolved variant. */
enum class VariantResolutionReason(val code: String, val labelZh: String) {
    GENERAL_DEFAULT("GENERAL_DEFAULT", "默认通用态"),
    USER_LOCKED("USER_LOCKED", "已手动锁定专精"),
    USER_RESET_GENERAL("USER_RESET_GENERAL", "已切回通用态"),
    IDLE_RESET_GENERAL("IDLE_RESET_GENERAL", "空闲超时自动复位"),
    NEW_SESSION_RESET("NEW_SESSION_RESET", "新会话自动复位"),
    SEED_MATCH("SEED_MATCH", "命中内置种子专精"),
    PROMOTED_MATCH("PROMOTED_MATCH", "命中常驻专精"),
    STICKY_FOLLOW_UP("STICKY_FOLLOW_UP", "同域追问保持专精"),
    DOMAIN_DRIFT_SWITCH("DOMAIN_DRIFT_SWITCH", "话题切换自动重装配"),
    AD_HOC_SYNTHESIZED("AD_HOC_SYNTHESIZED", "瞬时合成专精"),
    AD_HOC_FALLBACK_GENERAL("AD_HOC_FALLBACK_GENERAL", "瞬时合成降级通用态"),
    AUTONOMOUS_ACTIVATION("AUTONOMOUS_ACTIVATION", "模型自主激活专精"),
}

/** Central allowlist separating read-only tools from audited external tools. */
object VariantToolPolicy {
    const val TOOL_RUN_AUDITED_NODE_COMMAND = "run_audited_node_command"
    const val TOOL_INSPECT_CURRENT_SCREEN = "inspect_current_screen"
    const val TOOL_COMPARE_PRODUCT_PRICES = "compare_product_prices"
    const val TOOL_RECORD_LANGUAGE_NOTE = "record_language_note"
    const val TOOL_SEARCH_KNOWLEDGE_BASE = "search_knowledge_base"
    const val TOOL_READ_WORKSPACE_DOCUMENT = "read_workspace_document"
    const val TOOL_LIST_GUI_PLAYBOOKS = "list_gui_playbooks"
    const val TOOL_MEMORY_SEARCH = "memory_search"
    const val TOOL_HOST_RAG_SEARCH = "host_rag_search"
    const val TOOL_ACTIVATE_SPECIALIST = "activate_specialist"
    const val TOOL_DISCOVER_TOOLS = "discover_tools"
    const val TOOL_RECALL_MEMORY = "recall_memory"
    const val TOOL_UPSERT_WORKSTREAM = "upsert_workstream"
    const val TOOL_RECORD_TACTICAL_LESSON = "record_tactical_lesson"

    // v3.6 module tools: autonomous but Fail-Closed (read-only / proposal / locally gated safe writes).
    const val TOOL_PROACTIVE_WATCHER_LIST = "proactive_watcher_list"
    const val TOOL_PROACTIVE_WATCHER_CREATE = "proactive_watcher_create"
    const val TOOL_SPACE_BOARD_READ = "space_board_read"
    const val TOOL_SPACE_BOARD_ADD_ITEM = "space_board_add_item"
    const val TOOL_SPACE_BOARD_ADD_CARD = "space_board_add_card"
    const val TOOL_MANAGED_PHONE_STATUS = "managed_phone_status"
    const val TOOL_MANAGED_PHONE_ENQUEUE_TASK = "managed_phone_enqueue_task"
    const val TOOL_HOST_AGENT_LIST = "host_agent_list"
    const val TOOL_HOST_AGENT_STATUS = "host_agent_status"
    const val TOOL_HOST_AGENT_PROPOSE_RUN = "host_agent_propose_run"

    // Hybrid text-model Video Studio tools (kept separate from V36_MODULE_TOOLS).
    const val TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE = "video_studio_director_guide"
    const val TOOL_VIDEO_STUDIO_PREVIEW_CHECK = "video_studio_preview_check"
    const val TOOL_VIDEO_STUDIO_LIST_ASSETS = "video_studio_list_assets"
    const val TOOL_VIDEO_STUDIO_RENDER = "video_studio_render"
    /** Partial rewrite of one storyboard slide / one-click reframe; safe-write like render. */
    const val TOOL_VIDEO_STUDIO_EDIT_SLIDE = "video_studio_edit_slide"
    const val TOOL_VIDEO_STUDIO_LIST = "video_studio_list"
    const val TOOL_VIDEO_STUDIO_STATUS = "video_studio_status"

    // Native phone capability discovery & safe direct-open tools (kept separate from V36_MODULE_TOOLS).
    const val TOOL_PHONE_CAPABILITY_DISCOVER = "phone_capability_discover"
    const val TOOL_PHONE_CAPABILITY_OPEN = "phone_capability_open"

    // Chat media generation / photo editing (kept separate from ALL_KNOWN_TOOLS).
    const val TOOL_GENERATE_IMAGE = "generate_image"

    val AUTONOMOUS_MEMORY_TOOLS: Set<String> = setOf(
        TOOL_RECALL_MEMORY,
        TOOL_UPSERT_WORKSTREAM,
        TOOL_RECORD_TACTICAL_LESSON,
    )

    val READ_ONLY_TOOLS: Set<String> = setOf(
        TOOL_INSPECT_CURRENT_SCREEN,
        TOOL_COMPARE_PRODUCT_PRICES,
        TOOL_RECORD_LANGUAGE_NOTE,
        TOOL_SEARCH_KNOWLEDGE_BASE,
        TOOL_READ_WORKSPACE_DOCUMENT,
        TOOL_LIST_GUI_PLAYBOOKS,
        TOOL_MEMORY_SEARCH,
        TOOL_HOST_RAG_SEARCH,
    )

    val AUDITED_EXTERNAL_TOOLS: Set<String> = setOf(
        TOOL_RUN_AUDITED_NODE_COMMAND,
    )

    /**
     * Explicit safe set for the 4 v3.6 modules. Kept separate from [ALL_KNOWN_TOOLS] so the
     * existing static catalog/contract tests stay exact while these tools remain discoverable
     * via discover_tools and dispatchable after admission.
     */
    val V36_READ_ONLY_TOOLS: Set<String> = setOf(
        TOOL_PROACTIVE_WATCHER_LIST,
        TOOL_SPACE_BOARD_READ,
        TOOL_MANAGED_PHONE_STATUS,
        TOOL_HOST_AGENT_LIST,
        TOOL_HOST_AGENT_STATUS,
    )

    /** Proposal-only tool: validates and returns a human-confirmation proposal, never executes. */
    val V36_PROPOSAL_TOOLS: Set<String> = setOf(
        TOOL_HOST_AGENT_PROPOSE_RUN,
    )

    /** Safe local writes that stay behind EmergencyStopBus / elder-care / ManagedPhoneGate checks. */
    val V36_SAFE_WRITE_TOOLS: Set<String> = setOf(
        TOOL_PROACTIVE_WATCHER_CREATE,
        TOOL_SPACE_BOARD_ADD_ITEM,
        TOOL_SPACE_BOARD_ADD_CARD,
        TOOL_MANAGED_PHONE_ENQUEUE_TASK,
    )

    val V36_READ_ONLY_OR_PROPOSAL_TOOLS: Set<String> = V36_READ_ONLY_TOOLS + V36_PROPOSAL_TOOLS

    val V36_MODULE_TOOLS: Set<String> =
        V36_READ_ONLY_OR_PROPOSAL_TOOLS + V36_SAFE_WRITE_TOOLS

    val VIDEO_STUDIO_READ_ONLY_TOOLS: Set<String> = setOf(
        TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE,
        TOOL_VIDEO_STUDIO_PREVIEW_CHECK,
        TOOL_VIDEO_STUDIO_LIST_ASSETS,
        TOOL_VIDEO_STUDIO_LIST,
        TOOL_VIDEO_STUDIO_STATUS,
    )

    val VIDEO_STUDIO_SAFE_WRITE_TOOLS: Set<String> = setOf(
        TOOL_VIDEO_STUDIO_RENDER,
        TOOL_VIDEO_STUDIO_EDIT_SLIDE,
    )

    val VIDEO_STUDIO_TOOLS: Set<String> =
        VIDEO_STUDIO_READ_ONLY_TOOLS + VIDEO_STUDIO_SAFE_WRITE_TOOLS

    val PHONE_CAPABILITY_READ_ONLY_TOOLS: Set<String> = setOf(
        TOOL_PHONE_CAPABILITY_DISCOVER,
    )

    val PHONE_CAPABILITY_SAFE_OPEN_TOOLS: Set<String> = setOf(
        TOOL_PHONE_CAPABILITY_OPEN,
    )

    val PHONE_CAPABILITY_TOOLS: Set<String> =
        PHONE_CAPABILITY_READ_ONLY_TOOLS + PHONE_CAPABILITY_SAFE_OPEN_TOOLS

    val CHAT_MEDIA_SAFE_WRITE_TOOLS: Set<String> = setOf(
        TOOL_GENERATE_IMAGE,
    )

    val ALL_KNOWN_TOOLS: Set<String> = READ_ONLY_TOOLS + AUDITED_EXTERNAL_TOOLS

    fun isReadOnlyTool(toolName: String): Boolean =
        toolName in READ_ONLY_TOOLS || toolName in V36_READ_ONLY_OR_PROPOSAL_TOOLS ||
            toolName in VIDEO_STUDIO_READ_ONLY_TOOLS || toolName in PHONE_CAPABILITY_READ_ONLY_TOOLS

    fun isKnownTool(toolName: String): Boolean =
        toolName in ALL_KNOWN_TOOLS || toolName in V36_MODULE_TOOLS ||
            toolName in VIDEO_STUDIO_TOOLS || toolName in PHONE_CAPABILITY_TOOLS ||
            toolName in CHAT_MEDIA_SAFE_WRITE_TOOLS

    fun isV36ModuleTool(toolName: String): Boolean = toolName in V36_MODULE_TOOLS

    fun filterForRiskCap(tools: Set<String>, cap: VariantRiskCap): Set<String> = when (cap) {
        VariantRiskCap.READ_ONLY -> tools.intersect(
            READ_ONLY_TOOLS + V36_READ_ONLY_OR_PROPOSAL_TOOLS +
                VIDEO_STUDIO_READ_ONLY_TOOLS + PHONE_CAPABILITY_READ_ONLY_TOOLS,
        )
        VariantRiskCap.AUDITED_EXTERNAL -> tools.intersect(
            ALL_KNOWN_TOOLS + V36_MODULE_TOOLS + VIDEO_STUDIO_TOOLS + PHONE_CAPABILITY_TOOLS +
                CHAT_MEDIA_SAFE_WRITE_TOOLS,
        )
    }
}

/** Rejects and redacts secret-bearing payloads so keys/headers never enter manifests, logs, or UI. */
object VariantSecretGuard {
    private val SECRET_PATTERNS = listOf(
        Regex("""\bBearer\s+[A-Za-z0-9._\-+/=]{6,}""", RegexOption.IGNORE_CASE),
        Regex("""\bAuthorization\s*[:=]\s*\S+""", RegexOption.IGNORE_CASE),
        Regex("""\bshared[_-]?key\b\s*[:=]?""", RegexOption.IGNORE_CASE),
        Regex("""\bapi[_-]?key\b\s*[:=]?\s*[A-Za-z0-9._\-+/=]{6,}""", RegexOption.IGNORE_CASE),
        Regex("""\bsk-[A-Za-z0-9_-]{10,}\b"""),
        Regex("""\bAIza[0-9A-Za-z_-]{16,}\b"""),
        Regex("""\bgh[pousr]_[A-Za-z0-9]{16,}\b"""),
        Regex("""\bxox[baprs]-[A-Za-z0-9-]{10,}\b"""),
    )

    fun containsSecret(text: String): Boolean =
        text.isNotEmpty() && SECRET_PATTERNS.any { it.containsMatchIn(text) }

    fun redact(text: String): String {
        var cleaned = text
        for (pattern in SECRET_PATTERNS) {
            cleaned = pattern.replace(cleaned, "[REDACTED]")
        }
        return cleaned
    }
}

class VariantSchemaException(
    val code: String,
    message: String,
) : IllegalArgumentException(message)

/**
 * Declarative task variant manifest.
 * Enforces schema, length, allowlist, and non-secret invariants on construction.
 */
data class MarsVariantManifest(
    val variantId: String,
    val displayBadge: String,
    val origin: VariantOrigin,
    val routingHints: List<String> = emptyList(),
    val modelSlot: ModelRoleSlot = ModelRoleSlot.DEFAULT_CHAT,
    val reasoningEffort: ReasoningEffort = ReasoningEffort.DEFAULT,
    val allowedTools: Set<String> = emptySet(),
    val maxRiskCap: VariantRiskCap = VariantRiskCap.READ_ONLY,
    val memoryNamespace: String = DEFAULT_MEMORY_NAMESPACE,
    val edgePreset: ScreenAnalysisPreset? = null,
    val promptOverlay: String = "",
    val preferredCardType: TimelineCardKind? = null,
) {
    init {
        MarsVariantManifestCodec.validate(this)
    }

    val isGeneral: Boolean get() = variantId == MarsSeedVariants.ID_GENERAL

    companion object {
        const val DEFAULT_MEMORY_NAMESPACE = "ns_general"
        const val MAX_DISPLAY_BADGE_CHARS = 24
        const val MAX_ROUTING_HINTS = 16
        const val MAX_ROUTING_HINT_CHARS = 40
        const val MAX_ALLOWED_TOOLS = 8
        const val MAX_PROMPT_OVERLAY_CHARS = 1_200
    }
}

/** Runtime readiness snapshot used by Stage 2 fail-closed capability intersection. */
data class RuntimeCapabilitySnapshot(
    val remoteNodeOnline: Boolean = false,
    val accessibilityAlive: Boolean = false,
    val registeredTools: Set<String> = emptySet(),
) {
    /** Only registered tools whose underlying runtime transport/service is alive. */
    val availableTools: Set<String>
        get() = registeredTools.filterTo(linkedSetOf()) { tool ->
            when (tool) {
                VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND -> remoteNodeOnline
                VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN -> accessibilityAlive
                else -> VariantToolPolicy.isKnownTool(tool)
            }
        }
}

/** Runtime-resolved variant after Stage 2 Fail-Closed capability intersection. */
data class ResolvedVariant(
    val manifest: MarsVariantManifest,
    val effectiveTools: Set<String>,
    val prunedTools: Set<String> = emptySet(),
    val locked: Boolean = false,
    val resolutionReason: VariantResolutionReason = VariantResolutionReason.GENERAL_DEFAULT,
    val resolvedAtMs: Long = 0L,
    val degradedNotice: String? = null,
) {
    val variantId: String get() = manifest.variantId
    val displayBadge: String get() = manifest.displayBadge
    val origin: VariantOrigin get() = manifest.origin
    val routingHints: List<String> get() = manifest.routingHints
    val modelSlot: ModelRoleSlot get() = manifest.modelSlot
    val reasoningEffort: ReasoningEffort get() = manifest.reasoningEffort
    val allowedTools: Set<String> get() = manifest.allowedTools
    val maxRiskCap: VariantRiskCap get() = manifest.maxRiskCap
    val memoryNamespace: String get() = manifest.memoryNamespace
    val edgePreset: ScreenAnalysisPreset? get() = manifest.edgePreset
    val promptOverlay: String get() = manifest.promptOverlay
    val preferredCardType: TimelineCardKind? get() = manifest.preferredCardType
    val isGeneral: Boolean get() = manifest.isGeneral
}

/**
 * Strict JSON codec & validator backed by [StrictJsonCodec].
 * Rejects unknown keys, duplicate keys, unescaped control characters, overlong text,
 * unknown tools/risk caps, and secret-bearing payloads.
 */
object MarsVariantManifestCodec {
    private val jsonCodec = StrictJsonCodec(
        maxDepth = 12,
        rejectDuplicateKeys = true,
        rejectUnescapedControls = true,
    )

    private val VARIANT_ID_REGEX = Regex("""^[a-z0-9][a-z0-9_-]{1,47}$""")
    private val NAMESPACE_REGEX = Regex("""^[a-z0-9][a-z0-9_]{1,47}$""")

    private const val F_VARIANT_ID = "variantId"
    private const val F_DISPLAY_BADGE = "displayBadge"
    private const val F_ORIGIN = "origin"
    private const val F_ROUTING_HINTS = "routingHints"
    private const val F_MODEL_SLOT = "modelSlot"
    private const val F_REASONING_EFFORT = "reasoningEffort"
    private const val F_ALLOWED_TOOLS = "allowedTools"
    private const val F_MAX_RISK_CAP = "maxRiskCap"
    private const val F_MEMORY_NAMESPACE = "memoryNamespace"
    private const val F_EDGE_PRESET = "edgePreset"
    private const val F_PROMPT_OVERLAY = "promptOverlay"
    private const val F_PREFERRED_CARD_TYPE = "preferredCardType"

    private val KNOWN_FIELDS: Set<String> = setOf(
        F_VARIANT_ID,
        F_DISPLAY_BADGE,
        F_ORIGIN,
        F_ROUTING_HINTS,
        F_MODEL_SLOT,
        F_REASONING_EFFORT,
        F_ALLOWED_TOOLS,
        F_MAX_RISK_CAP,
        F_MEMORY_NAMESPACE,
        F_EDGE_PRESET,
        F_PROMPT_OVERLAY,
        F_PREFERRED_CARD_TYPE,
    )

    fun validate(manifest: MarsVariantManifest) {
        if (!VARIANT_ID_REGEX.matches(manifest.variantId)) {
            throw VariantSchemaException("INVALID_VARIANT_ID", "variantId 格式非法")
        }
        val badge = manifest.displayBadge.trim()
        if (badge.isEmpty() || badge.length > MarsVariantManifest.MAX_DISPLAY_BADGE_CHARS) {
            throw VariantSchemaException("INVALID_DISPLAY_BADGE", "displayBadge 不能为空且不得超过 ${MarsVariantManifest.MAX_DISPLAY_BADGE_CHARS} 字符")
        }
        if (manifest.routingHints.size > MarsVariantManifest.MAX_ROUTING_HINTS) {
            throw VariantSchemaException("TOO_MANY_HINTS", "routingHints 数量超过上限")
        }
        for (hint in manifest.routingHints) {
            val h = hint.trim()
            if (h.isEmpty() || h.length > MarsVariantManifest.MAX_ROUTING_HINT_CHARS) {
                throw VariantSchemaException("INVALID_HINT", "routingHints 存在空值或超长项")
            }
            if (VariantSecretGuard.containsSecret(h)) {
                throw VariantSchemaException("SECRET_REJECTED", "routingHints 不可包含凭据或密钥")
            }
        }
        if (manifest.allowedTools.size > MarsVariantManifest.MAX_ALLOWED_TOOLS) {
            throw VariantSchemaException("TOO_MANY_TOOLS", "allowedTools 数量超过上限")
        }
        for (tool in manifest.allowedTools) {
            if (!VariantToolPolicy.isKnownTool(tool)) {
                throw VariantSchemaException("UNKNOWN_TOOL", "禁止未登记工具：$tool")
            }
        }
        if (!NAMESPACE_REGEX.matches(manifest.memoryNamespace)) {
            throw VariantSchemaException("INVALID_NAMESPACE", "memoryNamespace 格式非法")
        }
        if (manifest.promptOverlay.length > MarsVariantManifest.MAX_PROMPT_OVERLAY_CHARS) {
            throw VariantSchemaException("OVERLONG_PROMPT_OVERLAY", "promptOverlay 超出长度限制")
        }
        if (VariantSecretGuard.containsSecret(manifest.variantId) ||
            VariantSecretGuard.containsSecret(badge) ||
            VariantSecretGuard.containsSecret(manifest.memoryNamespace) ||
            VariantSecretGuard.containsSecret(manifest.promptOverlay)
        ) {
            throw VariantSchemaException("SECRET_REJECTED", "变种档案禁止包含密钥或鉴权明文")
        }
        if (manifest.maxRiskCap == VariantRiskCap.READ_ONLY &&
            manifest.allowedTools.any { !VariantToolPolicy.isReadOnlyTool(it) }
        ) {
            throw VariantSchemaException("RISK_CAP_MISMATCH", "READ_ONLY 变种不允许声明非只读工具")
        }
        if (manifest.origin == VariantOrigin.AD_HOC) {
            if (manifest.maxRiskCap != VariantRiskCap.READ_ONLY) {
                throw VariantSchemaException("AD_HOC_RISK_FORBIDDEN", "AD_HOC 瞬时变种强制封顶 READ_ONLY")
            }
            if (manifest.allowedTools.any { !VariantToolPolicy.isReadOnlyTool(it) }) {
                throw VariantSchemaException("AD_HOC_TOOL_FORBIDDEN", "AD_HOC 瞬时变种不允许声明非只读工具")
            }
        }
    }

    fun encode(manifest: MarsVariantManifest): String {
        validate(manifest)
        val payload = linkedMapOf<String, Any?>(
            F_VARIANT_ID to manifest.variantId,
            F_DISPLAY_BADGE to manifest.displayBadge,
            F_ORIGIN to manifest.origin.wireValue,
            F_ROUTING_HINTS to manifest.routingHints,
            F_MODEL_SLOT to manifest.modelSlot.wireValue,
            F_REASONING_EFFORT to manifest.reasoningEffort.name,
            F_ALLOWED_TOOLS to manifest.allowedTools.sorted(),
            F_MAX_RISK_CAP to manifest.maxRiskCap.wireValue,
            F_MEMORY_NAMESPACE to manifest.memoryNamespace,
            F_EDGE_PRESET to manifest.edgePreset?.name,
            F_PROMPT_OVERLAY to manifest.promptOverlay,
            F_PREFERRED_CARD_TYPE to manifest.preferredCardType?.name,
        )
        return StrictJsonCodec.encode(payload)
    }

    fun decodeStrict(json: String): MarsVariantManifest {
        val root = parseObjectChecked(json)
        return parseManifestFields(root, clampAdHocToReadOnly = false)
    }

    /**
     * Parses a fast-router synthesized candidate with strict schema/length/secret validation,
     * forcibly clamping origin to [VariantOrigin.AD_HOC], risk cap to [VariantRiskCap.READ_ONLY],
     * and stripping any non-read-only tools such as `run_audited_node_command`.
     */
    fun decodeAdHocSafe(
        json: String,
        reservedVariantIds: Set<String> = emptySet(),
    ): MarsVariantManifest {
        val root = parseObjectChecked(json)
        val manifest = parseManifestFields(root, clampAdHocToReadOnly = true)
        if (manifest.variantId in reservedVariantIds || manifest.variantId in MarsSeedVariants.RESERVED_IDS) {
            throw VariantSchemaException("RESERVED_VARIANT_ID", "AD_HOC 变种不可覆盖内置 ID")
        }
        return manifest
    }

    private fun parseObjectChecked(json: String): Map<String, Any?> {
        if (json.length > MAX_JSON_CHARS) {
            throw VariantSchemaException("JSON_TOO_LARGE", "变种 JSON 超过大小限制")
        }
        val root = try {
            jsonCodec.parseObject(json)
        } catch (error: IllegalArgumentException) {
            throw VariantSchemaException("MALFORMED_JSON", error.message ?: "JSON 格式非法")
        }
        for (key in root.keys) {
            if (key !in KNOWN_FIELDS) {
                throw VariantSchemaException("UNKNOWN_FIELD", "存在未声明字段：$key")
            }
        }
        return root
    }

    private fun parseManifestFields(
        root: Map<String, Any?>,
        clampAdHocToReadOnly: Boolean,
    ): MarsVariantManifest {
        val variantId = requireNonBlankString(root, F_VARIANT_ID, 48).lowercase(Locale.ROOT)
        val displayBadge = requireNonBlankString(root, F_DISPLAY_BADGE, MarsVariantManifest.MAX_DISPLAY_BADGE_CHARS)

        val originRaw = optionalString(root, F_ORIGIN)
        val origin = if (clampAdHocToReadOnly) {
            if (originRaw != null && VariantOrigin.fromWire(originRaw) == null) {
                throw VariantSchemaException("INVALID_ORIGIN", "未知 origin：$originRaw")
            }
            VariantOrigin.AD_HOC
        } else {
            VariantOrigin.fromWire(originRaw)
                ?: throw VariantSchemaException("INVALID_ORIGIN", "非法或缺失 origin")
        }

        val routingHints = parseStringList(root, F_ROUTING_HINTS, MarsVariantManifest.MAX_ROUTING_HINTS, MarsVariantManifest.MAX_ROUTING_HINT_CHARS)
        val modelSlot = parseModelSlot(root[F_MODEL_SLOT])
        val reasoningEffort = parseReasoningEffort(root[F_REASONING_EFFORT])
        val parsedTools = parseStringSet(root, F_ALLOWED_TOOLS, MarsVariantManifest.MAX_ALLOWED_TOOLS)
        for (tool in parsedTools) {
            if (!VariantToolPolicy.isKnownTool(tool)) {
                throw VariantSchemaException("UNKNOWN_TOOL", "拒绝未知工具权限：$tool")
            }
        }

        val riskRaw = optionalString(root, F_MAX_RISK_CAP)
        val parsedRisk = if (riskRaw == null) {
            VariantRiskCap.READ_ONLY
        } else {
            VariantRiskCap.fromWire(riskRaw)
                ?: throw VariantSchemaException("INVALID_RISK_CAP", "拒绝未知高危权限等级：$riskRaw")
        }

        val effectiveRisk = if (clampAdHocToReadOnly) VariantRiskCap.READ_ONLY else parsedRisk
        val effectiveTools = if (clampAdHocToReadOnly) {
            VariantToolPolicy.filterForRiskCap(parsedTools, VariantRiskCap.READ_ONLY)
        } else {
            parsedTools
        }

        val memoryNamespace = optionalString(root, F_MEMORY_NAMESPACE)
            ?: if (clampAdHocToReadOnly) "ns_${variantId.replace('-', '_')}" else MarsVariantManifest.DEFAULT_MEMORY_NAMESPACE
        val edgePreset = parseEdgePreset(root[F_EDGE_PRESET])
        val promptOverlay = optionalString(root, F_PROMPT_OVERLAY, maxChars = MarsVariantManifest.MAX_PROMPT_OVERLAY_CHARS) ?: ""
        val preferredCardType = parseCardKind(root[F_PREFERRED_CARD_TYPE])

        return MarsVariantManifest(
            variantId = variantId,
            displayBadge = displayBadge,
            origin = origin,
            routingHints = routingHints,
            modelSlot = modelSlot,
            reasoningEffort = reasoningEffort,
            allowedTools = effectiveTools,
            maxRiskCap = effectiveRisk,
            memoryNamespace = memoryNamespace,
            edgePreset = edgePreset,
            promptOverlay = promptOverlay,
            preferredCardType = preferredCardType,
        )
    }

    private fun requireNonBlankString(root: Map<String, Any?>, key: String, maxChars: Int): String {
        val raw = root[key] as? String
            ?: throw VariantSchemaException("MISSING_OR_INVALID_$key", "字段 $key 必须为字符串")
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > maxChars) {
            throw VariantSchemaException("INVALID_$key", "字段 $key 为空或超长")
        }
        return trimmed
    }

    private fun optionalString(root: Map<String, Any?>, key: String, maxChars: Int = 128): String? {
        if (!root.containsKey(key) || root[key] == null) return null
        val raw = root[key] as? String
            ?: throw VariantSchemaException("INVALID_$key", "字段 $key 类型必须为字符串")
        val trimmed = raw.trim()
        if (trimmed.length > maxChars) {
            throw VariantSchemaException("OVERLONG_$key", "字段 $key 超过长度上限")
        }
        return trimmed
    }

    private fun parseStringList(root: Map<String, Any?>, key: String, maxItems: Int, maxItemChars: Int): List<String> {
        val raw = root[key] ?: return emptyList()
        val list = raw as? List<*>
            ?: throw VariantSchemaException("INVALID_$key", "字段 $key 必须为数组")
        if (list.size > maxItems) {
            throw VariantSchemaException("TOO_MANY_$key", "字段 $key 元素数量超限")
        }
        return list.map { elem ->
            val str = (elem as? String)?.trim()
                ?: throw VariantSchemaException("INVALID_$key", "字段 $key 元素必须为字符串")
            if (str.isEmpty() || str.length > maxItemChars) {
                throw VariantSchemaException("INVALID_$key", "字段 $key 元素为空或超长")
            }
            str
        }
    }

    private fun parseStringSet(root: Map<String, Any?>, key: String, maxItems: Int): Set<String> {
        val raw = root[key] ?: return emptySet()
        val list = raw as? List<*>
            ?: throw VariantSchemaException("INVALID_$key", "字段 $key 必须为数组")
        if (list.size > maxItems) {
            throw VariantSchemaException("TOO_MANY_$key", "字段 $key 元素数量超限")
        }
        return list.mapTo(linkedSetOf()) { elem ->
            val str = (elem as? String)?.trim()
                ?: throw VariantSchemaException("INVALID_$key", "字段 $key 元素必须为字符串")
            if (str.isEmpty() || str.length > 64) {
                throw VariantSchemaException("INVALID_$key", "字段 $key 元素为空或超长")
            }
            str
        }
    }

    private fun parseModelSlot(raw: Any?): ModelRoleSlot {
        if (raw == null) return ModelRoleSlot.DEFAULT_CHAT
        val str = raw as? String ?: throw VariantSchemaException("INVALID_MODEL_SLOT", "modelSlot 必须为字符串")
        return ModelRoleSlot.fromWire(str) ?: throw VariantSchemaException("UNKNOWN_MODEL_SLOT", "未知 modelSlot：$str")
    }

    private fun parseReasoningEffort(raw: Any?): ReasoningEffort {
        if (raw == null) return ReasoningEffort.DEFAULT
        val str = (raw as? String)?.trim()
            ?: throw VariantSchemaException("INVALID_REASONING_EFFORT", "reasoningEffort 必须为字符串")
        return ReasoningEffort.entries.firstOrNull {
            it.name.equals(str, ignoreCase = true) || (it.wireValue != null && it.wireValue.equals(str, ignoreCase = true))
        } ?: throw VariantSchemaException("UNKNOWN_REASONING_EFFORT", "未知 reasoningEffort：$str")
    }

    private fun parseEdgePreset(raw: Any?): ScreenAnalysisPreset? {
        if (raw == null) return null
        val str = (raw as? String)?.trim()
            ?: throw VariantSchemaException("INVALID_EDGE_PRESET", "edgePreset 必须为字符串")
        return ScreenAnalysisPreset.entries.firstOrNull {
            it.name.equals(str, ignoreCase = true) || it.id.equals(str, ignoreCase = true)
        } ?: throw VariantSchemaException("UNKNOWN_EDGE_PRESET", "未知 edgePreset：$str")
    }

    private fun parseCardKind(raw: Any?): TimelineCardKind? {
        if (raw == null) return null
        val str = (raw as? String)?.trim()
            ?: throw VariantSchemaException("INVALID_CARD_TYPE", "preferredCardType 必须为字符串")
        return TimelineCardKind.entries.firstOrNull { it.name.equals(str, ignoreCase = true) }
            ?: throw VariantSchemaException("UNKNOWN_CARD_TYPE", "未知 preferredCardType：$str")
    }

    private const val MAX_JSON_CHARS = 8_192
}
