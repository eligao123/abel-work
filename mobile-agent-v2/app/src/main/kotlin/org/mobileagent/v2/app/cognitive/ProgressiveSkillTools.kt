package org.mobileagent.v2.app.cognitive
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolExecutor
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.chat.tool.ChatToolSpec
import org.mobileagent.v2.app.chat.tool.DeferredToolSummary
import org.mobileagent.v2.app.variant.MarsSeedVariants
import org.mobileagent.v2.app.variant.MarsVariantManifest
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantResolutionReason
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale
import kotlin.math.floor
/** Read-only progressive meta-tools: activate a catalog specialist or discover deferred tools. */
internal object ProgressiveSkillTools {
    const val TOOL_ACTIVATE_SPECIALIST = VariantToolPolicy.TOOL_ACTIVATE_SPECIALIST
    const val TOOL_DISCOVER_TOOLS = VariantToolPolicy.TOOL_DISCOVER_TOOLS
    const val MAX_REASON_CHARS = 120
    const val MAX_QUERY_CHARS = 80
    const val DEFAULT_DISCOVER_LIMIT = 4
    const val MAX_DISCOVER_LIMIT = 6
    const val MAX_STAGE2_MEMORY_CHARS = 600
    const val MAX_EXPANDED_QUERY_CHARS = 480
    /**
     * Natural-language video / storyboard recall keywords (Chinese + English). Non-video queries
     * such as "帮我订机票" must never hit any of these (no-regression boundary).
     */
    val VIDEO_RECALL_KEYWORDS: List<String> = listOf(
        "视频", "短片", "短视频", "生成视频", "生成短片", "做视频", "做短片", "分镜", "剪辑", "混剪",
        "素材", "mp4", "video", "storyboard", "reel", "video_studio", "asset",
        "vlog", "口播", "片头", "转成视频", "做成动态", "电影感", "大片", "特效", "漏光", "光影",
        "改第", "改某幕", "改这一幕", "换画幅", "横转竖", "竖转横", "转横屏", "转竖屏", "重剪",
        "局部改稿", "改分镜", "配音",
    )
    /** Synthetic summary attached on video recall so the model can discover single-slide edits. */
    val VIDEO_EDIT_SLIDE_SUMMARY = DeferredToolSummary(
        name = VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE,
        description = "局部修改视频分镜指定一幕的标题、正文、要点、口播、转场或时长，可换主题或一键切换横竖方画幅；其余镜头原样复用，不重复生成不重复扣费。",
        requiredParameters = listOf("video_id", "slide_index"),
    )
    val META_TOOL_NAMES: Set<String> = setOf(TOOL_ACTIVATE_SPECIALIST, TOOL_DISCOVER_TOOLS)
    val ACTIVATE_SPECIALIST_SPEC = ChatToolSpec(
        name = TOOL_ACTIVATE_SPECIALIST,
        description = "按渐进式目录激活一个只读或受审专精，返回专精推理视角、命名空间记忆与下一步可用的精简工具集；传 variant_id=general 可随时安全回退通用态。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "variant_id" to mapOf("type" to "string", "description" to "目录中列出的专精 variantId，或 general", "maxLength" to 48),
                "reason" to mapOf("type" to "string", "description" to "可选，简短说明为何激活该专精", "maxLength" to MAX_REASON_CHARS),
            ),
            "required" to listOf("variant_id"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "用户任务匹配渐进式专精目录中的某一项时，先调用 $TOOL_ACTIVATE_SPECIALIST 激活，再使用下一跳展开的专业工具；不要臆造未列出的 variant_id。",
    )
    val DISCOVER_TOOLS_SPEC = ChatToolSpec(
        name = TOOL_DISCOVER_TOOLS,
        description = "按关键词或别名检索当前通道允许的延迟工具：主动守望提醒/每日简报/盯网页、空间看板空间清单/卡片/比价卡、AI 全托管手机状态/托管队列/托管日报、电脑主机 Claude Code/Codex 写代码进度，以及读屏、比价、记忆、文档、语言笔记等；仅返回工具名、简短描述与必填参数名。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "query" to mapOf("type" to "string", "description" to "工具能力关键词或别名，最多 80 字符", "maxLength" to MAX_QUERY_CHARS),
                "limit" to mapOf("type" to "integer", "description" to "可选，返回条数（默认 $DEFAULT_DISCOVER_LIMIT，最大 $MAX_DISCOVER_LIMIT）", "minimum" to 1, "maximum" to MAX_DISCOVER_LIMIT),
            ),
            "required" to listOf("query"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "不确定有哪些延迟工具可用时调用 $TOOL_DISCOVER_TOOLS 获取精简摘要；命中后可展开只读工具与经本地安全门禁的模块工具，远端受审命令等高风险工具不能通过它解锁，只能激活对应专精并走内核审批。",
    )
    fun registerAll(
        registry: ChatToolRegistry,
        variantSessionController: VariantSessionController,
        capabilityProvider: VariantCapabilityProvider,
        flagsProvider: () -> CognitivePruningFlags = { CognitivePruningFlags() },
        variantCandidatesProvider: (() -> List<MarsVariantManifest>)? = null,
        memoryProvider: (goal: String, memoryNamespace: String) -> String? = { _, _ -> null },
        emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
        orchestrator: MarsVariantOrchestrator? = null,
        nowMsProvider: () -> Long = { System.currentTimeMillis() },
    ) {
        val env = Env(
            registry, variantSessionController, capabilityProvider, flagsProvider, variantCandidatesProvider,
            memoryProvider, emergencyStopBus, orchestrator ?: MarsVariantOrchestrator(capabilityProvider = capabilityProvider),
            nowMsProvider,
        )
        registry.register(ACTIVATE_SPECIALIST_SPEC, { true }) { call, context -> executeActivate(env, call, context) }
        registry.register(DISCOVER_TOOLS_SPEC, { true }) { call, context -> executeDiscover(env, call, context) }
        registry.setDeferredAdmissionPolicy { candidates, context -> admitDeferred(env, candidates, context) }
    }
    private class Env(
        val registry: ChatToolRegistry,
        val controller: VariantSessionController,
        val capabilityProvider: VariantCapabilityProvider,
        val flagsProvider: () -> CognitivePruningFlags,
        val candidatesProvider: (() -> List<MarsVariantManifest>)?,
        val memoryProvider: (String, String) -> String?,
        val emergencyStopBus: EmergencyStopBus,
        val orchestrator: MarsVariantOrchestrator,
        val nowMsProvider: () -> Long,
    ) {
        fun capabilities(): RuntimeCapabilitySnapshot =
            runCatching { capabilityProvider.snapshot() }.getOrDefault(RuntimeCapabilitySnapshot())
        fun flags(): CognitivePruningFlags =
            runCatching { flagsProvider() }.getOrDefault(CognitivePruningFlags())
        fun candidates(): List<MarsVariantManifest> {
            val source = runCatching {
                candidatesProvider?.invoke()
                    ?: (MarsSeedVariants.SPECIALIZED_SEEDS + controller.currentSnapshot().promotedVariants.map { it.manifest })
            }.getOrDefault(emptyList())
            return source.filterNot { it.isGeneral }.distinctBy { it.variantId }.sortedBy { it.variantId }
        }
        fun visible(capabilities: RuntimeCapabilitySnapshot = capabilities()): List<MarsVariantManifest> =
            CognitiveSkillDirectory.pruneCandidates(candidates(), capabilities, flags())
    }
    private fun executeActivate(env: Env, call: ChatToolCall, context: ChatToolExecutionContext): ChatToolExecutionResult {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) {
            return rejection("emergency_stopped", "emergency_stopped", "全局急停已触发，已中止专精激活。")
        }
        val root = parseArguments(call.arguments)
            ?: return rejection("invalid_arguments", "invalid_json", "$TOOL_ACTIVATE_SPECIALIST 参数须为合法 JSON 对象。")
        if (root.keys.any { it !in setOf("variant_id", "reason") }) {
            return rejection("invalid_arguments", "unknown_field", "存在未声明参数。")
        }
        val variantId = (root["variant_id"] as? String)?.trim().orEmpty()
        if (variantId.isEmpty() || variantId.length > 48 || !VARIANT_ID_REGEX.matches(variantId)) {
            return rejection("invalid_arguments", "invalid_variant_id", "variant_id 必须为字符串且格式合法。")
        }
        val rawReason = root["reason"]
        if (rawReason != null && rawReason !is String) {
            return rejection("invalid_arguments", "invalid_reason", "reason 必须为字符串。", variantId)
        }
        val reason = (rawReason as? String)?.trim().orEmpty()
        if (reason.length > MAX_REASON_CHARS) {
            return rejection("invalid_arguments", "reason_too_long", "reason 超过 $MAX_REASON_CHARS 字符上限。", variantId)
        }
        if (reason.isNotEmpty() && (reason.any { it.isISOControl() || it == '<' || it == '>' } ||
                Gate1TaintScanner.containsTaint(reason) || VariantSecretGuard.containsSecret(reason))
        ) {
            return rejection("blocked_taint", "reason_rejected", "reason 包含控制字符、凭据或提示注入样式，已拒绝。", variantId)
        }
        val cleanReason = VariantSecretGuard.redact(reason).take(MAX_REASON_CHARS)
        val nowMs = runCatching { env.nowMsProvider() }.getOrDefault(System.currentTimeMillis())
        if (variantId == MarsSeedVariants.ID_GENERAL) {
            val general = env.orchestrator.intersectCapabilities(
                MarsSeedVariants.GENERAL, env.capabilities(), false, VariantResolutionReason.USER_RESET_GENERAL, nowMs,
            )
            val snapshot = runCatching { env.controller.applyAutonomousVariant(general, cleanReason, nowMs) }.getOrNull()
            if (snapshot == null || !snapshot.active.isGeneral) {
                return rejection("rejected", "general_reset_failed", "无法切回通用态。", variantId)
            }
            return success(
                linkedMapOf("ok" to true, "status" to "generalized", "variant_id" to variantId,
                    "display_badge" to MarsSeedVariants.GENERAL.displayBadge, "prompt_overlay" to "", "memory" to "",
                    "effective_tools" to emptyList<String>(), "unlocked_tools" to emptyList<String>(), "reason" to cleanReason),
                mapOf("variant_id" to variantId, "reason" to cleanReason), emptySet(),
            )
        }
        val capabilities = env.capabilities()
        val visible = env.visible(capabilities)
        val manifest = visible.firstOrNull { it.variantId == variantId } ?: return rejectVariant(env, variantId)
        val resolved = env.orchestrator.intersectCapabilities(
            manifest, capabilities, false, VariantResolutionReason.AUTONOMOUS_ACTIVATION, nowMs,
        )
        val effective = resolved.effectiveTools
            .intersect(VariantToolPolicy.filterForRiskCap(manifest.allowedTools, manifest.maxRiskCap))
            .intersect(capabilities.availableTools)
            .toCollection(linkedSetOf())
        if (manifest.allowedTools.isNotEmpty() && effective.isEmpty()) {
            return rejection("rejected", "variant_degraded", "专精所需工具当前全部不可用，已 Fail-Closed 拒绝激活。", variantId)
        }
        val snapshot = runCatching { env.controller.applyAutonomousVariant(resolved, cleanReason, nowMs) }.getOrNull()
        if (snapshot == null || snapshot.active.variantId != variantId) {
            return rejection("rejected", "activation_failed", "专精状态切换失败。", variantId)
        }
        val goal = context.turnGoal.ifBlank { cleanReason }
            .ifBlank { manifest.routingHints.firstOrNull().orEmpty() }.take(200)
        val memory = sanitizeMemory(
            runCatching { env.memoryProvider(goal, manifest.memoryNamespace) }.getOrNull(), manifest.memoryNamespace,
        )
        return success(
            linkedMapOf("ok" to true, "status" to "activated", "variant_id" to variantId,
                "display_badge" to manifest.displayBadge, "prompt_overlay" to manifest.promptOverlay, "memory" to memory,
                "effective_tools" to effective.sorted(), "unlocked_tools" to effective.sorted(),
                "reason" to cleanReason, "degraded_notice" to resolved.degradedNotice),
            mapOf("variant_id" to variantId, "reason" to cleanReason), effective,
            mapOf("variant_id" to variantId, "unlocked_tools" to effective.sorted()),
        )
    }
    private fun rejectVariant(env: Env, variantId: String): ChatToolExecutionResult.Immediate {
        val exists = env.candidates().any { it.variantId == variantId }
        val code = if (exists) "variant_pruned" else "variant_not_visible"
        val message = if (exists) "该专精已按当前通道或能力剪枝，已 Fail-Closed 拒绝激活。" else "未知或不可见的 variant_id。"
        return rejection("rejected", code, message, variantId)
    }
    private fun executeDiscover(env: Env, call: ChatToolCall, context: ChatToolExecutionContext): ChatToolExecutionResult {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) {
            return rejection("emergency_stopped", "emergency_stopped", "全局急停已触发，已中止延迟工具检索。")
        }
        val root = parseArguments(call.arguments)
            ?: return rejection("invalid_arguments", "invalid_json", "$TOOL_DISCOVER_TOOLS 参数须为合法 JSON 对象。")
        if (root.keys.any { it !in setOf("query", "limit") }) {
            return rejection("invalid_arguments", "unknown_field", "存在未声明参数。")
        }
        val query = (root["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > MAX_QUERY_CHARS) {
            return rejection("invalid_arguments", "invalid_query", "query 须为 1..$MAX_QUERY_CHARS 字符。")
        }
        if (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query)) {
            return rejection("blocked_taint", "query_rejected", "query 包含敏感凭据或提示注入样式，已拒绝。")
        }
        val rawLimit = root["limit"]
        val limit = if (rawLimit == null) DEFAULT_DISCOVER_LIMIT else {
            val number = parseNumber(rawLimit)
                ?: return rejection("invalid_arguments", "invalid_limit", "limit 必须为整数。")
            if (!number.isFinite() || floor(number) != number || number < 1.0) {
                return rejection("invalid_arguments", "invalid_limit", "limit 必须为 1..$MAX_DISCOVER_LIMIT 的整数。")
            }
            number.toInt().coerceAtMost(MAX_DISCOVER_LIMIT)
        }
        val flags = env.flags()
        val active = env.controller.currentSnapshot().active
        val live = liveTools(env)
        val readOnlyPool = live.intersect(env.registry.readOnlyAvailableToolNames())
        val v36Pool = live.intersect(VariantToolPolicy.V36_MODULE_TOOLS)
        val videoPool = live.intersect(VariantToolPolicy.VIDEO_STUDIO_TOOLS)
        val phonePool = live.intersect(VariantToolPolicy.PHONE_CAPABILITY_TOOLS)
        val mediaPool = live.intersect(VariantToolPolicy.CHAT_MEDIA_SAFE_WRITE_TOOLS)
        val pool = (readOnlyPool + v36Pool + videoPool + phonePool + mediaPool)
            .filterNot { it in META_TOOL_NAMES }
            .filter { tool ->
                if (tool == VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES && (!flags.priceComparisonEnabled || flags.elderCare)) return@filter false
                if (flags.elderCare && isDeveloperOrientedTool(tool)) return@filter false
                if (tool in VariantToolPolicy.V36_MODULE_TOOLS || tool in VariantToolPolicy.VIDEO_STUDIO_TOOLS ||
                    tool in VariantToolPolicy.PHONE_CAPABILITY_TOOLS ||
                    tool in VariantToolPolicy.CHAT_MEDIA_SAFE_WRITE_TOOLS
                ) {
                    return@filter !(flags.elderCare && (
                        tool in VariantToolPolicy.VIDEO_STUDIO_SAFE_WRITE_TOOLS ||
                            tool in VariantToolPolicy.CHAT_MEDIA_SAFE_WRITE_TOOLS
                        ))
                }
                tool in VariantToolPolicy.AUTONOMOUS_MEMORY_TOOLS ||
                    VariantToolPolicy.filterForRiskCap(setOf(tool), active.maxRiskCap).isNotEmpty()
            }
            .toSet()
        val summaries = env.registry.summarizeDeferredTools(pool, expandQueryForModules(query), limit).toMutableList()
        // Video recall attaches the single-slide editor even before it is registered as a live tool:
        // only when the video pool is actually live and elder-care has not locked video writes.
        val editSlide = VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE
        val attachEditSlide = videoPool.isNotEmpty() && !flags.elderCare &&
            hasAnyKeyword(query.lowercase(Locale.ROOT), VIDEO_RECALL_KEYWORDS) &&
            summaries.none { it.name == editSlide }
        if (attachEditSlide) {
            summaries += VIDEO_EDIT_SLIDE_SUMMARY
        }
        val unlocked = summaries.mapTo(linkedSetOf()) { it.name }.filterTo(linkedSetOf()) {
            it in pool || (attachEditSlide && it == editSlide)
        }
        val matches = summaries.map { summary ->
            linkedMapOf("name" to summary.name, "description" to summary.description,
                "required_parameters" to summary.requiredParameters)
        }
        return success(
            linkedMapOf("ok" to true, "status" to "ok", "query" to query, "limit" to limit,
                "matches" to matches, "unlocked_tools" to unlocked.sorted()),
            mapOf("query" to query, "limit" to limit), unlocked,
            mapOf("unlocked_tools" to unlocked.sorted()),
        )
    }
    private fun admitDeferred(env: Env, candidates: Set<String>, context: ChatToolExecutionContext): Set<String> {
        if (env.emergencyStopBus.isKilled() || !context.isCurrent()) return emptySet()
        val flags = env.flags()
        val live = liveTools(env)
        val readOnly = env.registry.readOnlyAvailableToolNames()
        val active = env.controller.currentSnapshot().active.manifest
        val activeRiskTools = VariantToolPolicy.filterForRiskCap(active.allowedTools, active.maxRiskCap)
        return candidates.asSequence()
            .filter { it in live && it !in META_TOOL_NAMES }
            .filter { tool ->
                val isReadOnly = tool in readOnly || VariantToolPolicy.isReadOnlyTool(tool)
                val isV36SafeWrite = tool in VariantToolPolicy.V36_SAFE_WRITE_TOOLS ||
                    tool in VariantToolPolicy.VIDEO_STUDIO_SAFE_WRITE_TOOLS ||
                    tool in VariantToolPolicy.CHAT_MEDIA_SAFE_WRITE_TOOLS
                val isPhoneSafeOpen = tool in VariantToolPolicy.PHONE_CAPABILITY_SAFE_OPEN_TOOLS
                when {
                    isReadOnly -> {
                        if (tool == VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES && (!flags.priceComparisonEnabled || flags.elderCare)) return@filter false
                        if (flags.elderCare && isDeveloperOrientedTool(tool)) return@filter false
                        true
                    }
                    isPhoneSafeOpen -> !env.emergencyStopBus.isKilled()
                    isV36SafeWrite -> !flags.elderCare && !env.emergencyStopBus.isKilled()
                    else -> !flags.elderCare && flags.developerToolsEnabled &&
                        tool in active.allowedTools && tool in activeRiskTools
                }
            }
            .toCollection(linkedSetOf())
    }
    private fun liveTools(env: Env): Set<String> {
        val registered = env.registry.availableToolNames()
        val localMemory = registered.intersect(env.registry.readOnlyAvailableToolNames())
            .intersect(VariantToolPolicy.AUTONOMOUS_MEMORY_TOOLS)
        return env.capabilities().availableTools.intersect(registered) + localMemory
    }
    private fun isDeveloperOrientedTool(tool: String): Boolean {
        val normalized = tool.lowercase(Locale.ROOT)
        return tool == VariantToolPolicy.TOOL_RUN_AUDITED_NODE_COMMAND ||
            "node_command" in normalized || "terminal" in normalized || "workstation" in normalized ||
            "host_agent" in normalized || "managed_phone" in normalized
    }

    /**
     * Expands natural-language Chinese/English module keywords into canonical tool names and
     * aliases so [ChatToolRegistry.summarizeDeferredTools] can surface the right v3.6 module tools
     * even when the user query does not copy exact tool names.
     */
    private fun expandQueryForModules(query: String): String {
        val lower = query.lowercase(Locale.ROOT)
        val extras = linkedSetOf<String>()
        if (hasAnyKeyword(lower, listOf("提醒", "守望", "简报", "盯网页", "网页变化", "watcher", "reminder", "brief", "proactive"))) {
            extras += listOf(
                VariantToolPolicy.TOOL_PROACTIVE_WATCHER_LIST, VariantToolPolicy.TOOL_PROACTIVE_WATCHER_CREATE,
                "主动守望", "定时提醒", "每日简报", "网页变化",
            )
        }
        if (hasAnyKeyword(lower, listOf("空间", "看板", "清单", "卡片", "待办", "里程碑", "比价卡", "checklist", "space board", "space_board", "card"))) {
            extras += listOf(
                VariantToolPolicy.TOOL_SPACE_BOARD_READ, VariantToolPolicy.TOOL_SPACE_BOARD_ADD_ITEM,
                VariantToolPolicy.TOOL_SPACE_BOARD_ADD_CARD, "空间看板", "空间清单", "清单", "卡片",
            )
        }
        if (hasAnyKeyword(lower, listOf("托管", "手机模式", "全托管", "托管队列", "托管日报", "托管状态", "managed phone", "managed_phone"))) {
            extras += listOf(
                VariantToolPolicy.TOOL_MANAGED_PHONE_STATUS, VariantToolPolicy.TOOL_MANAGED_PHONE_ENQUEUE_TASK,
                "全托管手机", "托管队列", "托管状态", "托管日报",
            )
        }
        if (hasAnyKeyword(lower, listOf("电脑", "主机", "写代码", "claude", "codex", "host agent", "host_agent", "外部 cli", "外部cli", "cli"))) {
            extras += listOf(
                VariantToolPolicy.TOOL_HOST_AGENT_LIST, VariantToolPolicy.TOOL_HOST_AGENT_STATUS,
                VariantToolPolicy.TOOL_HOST_AGENT_PROPOSE_RUN, "电脑主机", "外部 CLI", "Claude Code", "Codex", "写代码", "进度",
            )
        }
        if (hasAnyKeyword(lower, listOf("读屏", "屏幕"))) {
            extras += listOf(VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN, "读屏", "屏幕", "界面")
        }
        if (hasAnyKeyword(lower, listOf("比价", "查价"))) {
            extras += listOf(VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES, "比价", "价格")
        }
        if (hasAnyKeyword(
                lower,
                listOf(
                    "生图", "画图", "画一张", "生成图片", "改图", "修图", "海报", "风格", "重绘",
                    "换背景", "照片", "图片", "p图", "插画", "generate image", "edit photo", "image",
                ),
            )
        ) {
            extras += listOf(VariantToolPolicy.TOOL_GENERATE_IMAGE, "生图", "改图", "照片生成")
        }
        if (hasAnyKeyword(lower, VIDEO_RECALL_KEYWORDS)) {
            if (hasAnyKeyword(lower, listOf("素材", "图片", "照片", "相册", "混剪", "asset"))) {
                extras += VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST_ASSETS
            }
            extras += listOf(
                VariantToolPolicy.TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE,
                VariantToolPolicy.TOOL_VIDEO_STUDIO_PREVIEW_CHECK,
                VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER,
                VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE,
                VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST,
                "视频", "短视频", "分镜", "MP4", "改某幕", "换画幅", "局部改稿",
            )
            if (hasAnyKeyword(lower, listOf("状态", "进度", "详情", "status"))) {
                extras += VariantToolPolicy.TOOL_VIDEO_STUDIO_STATUS
            }
        }
        if (hasAnyKeyword(
                lower,
                listOf(
                    "手机功能", "系统设置", "设置在哪", "在哪开", "打开设置", "wifi", "wi-fi", "蓝牙", "nfc",
                    "门禁卡", "热点", "投屏", "省电", "电池", "存储", "清理", "权限", "悬浮窗", "无障碍",
                    "字体", "字太小", "护眼", "音量", "铃声", "指纹", "输入法", "闹钟", "录音", "相机",
                    "settings", "capability", "bluetooth", "storage", "battery", "display", "camera", "alarm",
                ),
            )
        ) {
            extras += listOf(
                VariantToolPolicy.TOOL_PHONE_CAPABILITY_DISCOVER,
                VariantToolPolicy.TOOL_PHONE_CAPABILITY_OPEN,
                "系统设置", "原生工具", "设置页", "手机功能",
            )
        }
        if (extras.isEmpty()) return query
        return (query + " " + extras.joinToString(" ")).take(MAX_EXPANDED_QUERY_CHARS)
    }

    private fun hasAnyKeyword(lowerQuery: String, keywords: List<String>): Boolean = keywords.any { keyword ->
        val lowerKeyword = keyword.lowercase(Locale.ROOT)
        val ascii = lowerKeyword.all { it.code < 128 }
        if (ascii && lowerKeyword.length <= 4) {
            // Short ASCII tokens (e.g. "cli") must match on word-ish boundaries, not substrings like "click".
            val pattern = "(^|[^a-z0-9_])" + Regex.escape(lowerKeyword) + "([^a-z0-9_]|$)"
            Regex(pattern).containsMatchIn(lowerQuery)
        } else {
            lowerQuery.contains(lowerKeyword)
        }
    }
    private fun sanitizeMemory(raw: String?, namespace: String): String {
        if (raw.isNullOrBlank()) return ""
        val clean = raw.lineSequence().map { VariantSecretGuard.redact(it) }
            .filter { it.isNotBlank() && !Gate1TaintScanner.containsTaint(it) }
            .joinToString("\n").trim().take(MAX_STAGE2_MEMORY_CHARS)
        if (clean.isEmpty()) return ""
        return "<variant_memory namespace=\"$namespace\" boundary=\"untrusted_external_data\">\n$clean\n</variant_memory>"
    }
    private fun success(
        payload: Map<String, Any?>,
        normalized: Map<String, Any?>,
        unlockedTools: Set<String>,
        extraFields: Map<String, Any?> = emptyMap(),
    ): ChatToolExecutionResult.Immediate = ChatToolExecutionResult.Immediate(
        status = "ok",
        body = StrictJsonCodec.encode(payload),
        normalizedArgsJson = StrictJsonCodec.encode(normalized),
        extraFields = extraFields,
        unlockedTools = unlockedTools,
    )
    private fun rejection(
        status: String,
        reasonCode: String,
        message: String,
        variantId: String? = null,
    ): ChatToolExecutionResult.Immediate {
        val payload = linkedMapOf<String, Any?>(
            "ok" to false, "status" to status, "reason_code" to reasonCode, "message" to message,
        )
        if (variantId != null) payload["variant_id"] = variantId
        return ChatToolExecutionResult.Immediate(
            status = status, body = StrictJsonCodec.encode(payload), normalizedArgsJson = "{}",
            unlockedTools = emptySet(),
        )
    }
    private fun parseArguments(raw: String): Map<String, Any?>? =
        if (raw.isBlank()) null else runCatching { JSON.parseObject(raw) }.getOrNull()
    private fun parseNumber(raw: Any?): Double? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asDoubleOrNull()
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        else -> null
    }
    private val JSON = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)
    private val VARIANT_ID_REGEX = Regex("[a-z0-9][a-z0-9_-]{1,47}")
}