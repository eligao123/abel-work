package org.mobileagent.v2.app.chat.tool

import org.mobileagent.v2.app.rag.MemorySearchToolHandler
import org.mobileagent.v2.app.rag.HostRagToolHandler
import org.mobileagent.v2.app.screen.ScreenRepresentation
import org.mobileagent.v2.app.terminal.AuditedNodeChatTool
import org.mobileagent.v2.app.terminal.AuditedNodeChatTurn
import org.mobileagent.v2.app.terminal.RemoteAuditedCommandPlanner
import org.mobileagent.v2.app.ui.timeline.PriceOffer
import org.mobileagent.v2.app.ui.timeline.PriceRow
import org.mobileagent.v2.app.ui.timeline.PriceTableFormatter
import org.mobileagent.v2.app.ui.timeline.PriceTableInput
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.util.Locale
import kotlin.math.roundToLong

internal data class KnowledgeBaseToolMatch(
    val docTitle: String,
    val sectionLabel: String,
    val excerpt: String,
    val score: Double,
)

internal data class GuiPlaybookToolItem(
    val playbookId: String,
    val title: String,
    val appPackage: String,
    val stepCount: Int,
    val usageCount: Int,
)

internal object CoreChatTools {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    val INSPECT_SCREEN_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN,
        description = "只读读取当前前台应用窗口的精简界面结构（伪 JSX），自动过滤 Mars 自身包名并将密码/敏感输入框脱敏为 [REDACTED]。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "max_chars" to mapOf("type" to "integer", "description" to "可选，最大字符数（默认 3600）", "minimum" to 256, "maximum" to 4000),
            ),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "仅在需要了解当前前台屏幕内容时调用 ${VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN}。",
    )

    val COMPARE_PRICES_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES,
        description = "只读工具：对多个平台/渠道的商品报价进行实付价（含优惠券/运费）与单价规格归一化比价，输出对齐核价表。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "items" to mapOf(
                    "type" to "array",
                    "minItems" to 1,
                    "maxItems" to 20,
                    "items" to mapOf(
                        "type" to "object",
                        "properties" to mapOf(
                            "title" to mapOf("type" to "string"),
                            "channel" to mapOf("type" to "string"),
                            "price" to mapOf("type" to "number", "description" to "标价（元）"),
                            "coupon_discount" to mapOf("type" to "number", "description" to "立减/优惠券金额（元，默认 0）"),
                            "shipping_fee" to mapOf("type" to "number", "description" to "运费（元，默认 0）"),
                            "quantity" to mapOf("type" to "number", "description" to "净含量或数量（如 500、1、24）"),
                            "unit" to mapOf("type" to "string", "description" to "规格单位（如 g, kg, ml, l, 个, 件）"),
                        ),
                        "required" to listOf("title", "channel", "price"),
                        "additionalProperties" to false,
                    ),
                ),
            ),
            "required" to listOf("items"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "比价时优先调用 ${VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES} 对规格与实付价进行整数分精度核算。",
    )

    val RECORD_LANGUAGE_NOTE_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE,
        description = "在本地隔离学习账本存取当前语种的生词、错题、语法点与待复习条目（严禁写入密钥或凭据）。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "action" to mapOf("type" to "string", "enum" to listOf("save", "list", "mark_reviewed")),
                "category" to mapOf("type" to "string", "enum" to listOf("vocab", "mistake", "grammar", "review")),
                "term" to mapOf("type" to "string", "description" to "词条或短语（save 时必填）"),
                "explanation" to mapOf("type" to "string", "description" to "释义/纠偏说明（save 时必填）"),
                "example" to mapOf("type" to "string", "description" to "可选例句"),
                "note_id" to mapOf("type" to "string", "description" to "mark_reviewed 时的笔记 ID"),
                "only_due" to mapOf("type" to "boolean", "description" to "list 时是否仅列待复习"),
            ),
            "required" to listOf("action"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "语言学习过程中需要记录生词、错题或检索待复习词条时调用 ${VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE}。",
    )

    val SEARCH_KNOWLEDGE_BASE_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE,
        description = "只读检索本地项目与话题知识库，返回经过 Gate 1 过滤的高相关文档摘录与来源段落。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "query" to mapOf("type" to "string", "description" to "检索关键词或短语"),
                "limit" to mapOf("type" to "integer", "description" to "可选，最多返回条数（1..8，默认 4）", "minimum" to 1, "maximum" to 8),
            ),
            "required" to listOf("query"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "涉及已导入资料、周报背景、会议记录或项目文档问答时，优先调用 ${VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE}。",
    )

    val READ_WORKSPACE_DOCUMENT_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT,
        description = "只读读取 MarsWorkspace 受审相对路径下的文本/Markdown/JSON 文件内容（拒绝路径穿越与敏感凭据）。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "relative_path" to mapOf("type" to "string", "description" to "MarsWorkspace 下的相对文件路径，如 notes/summary.md"),
                "max_chars" to mapOf("type" to "integer", "description" to "可选，最大读取字符数（256..4000，默认 2400）", "minimum" to 256, "maximum" to 4000),
            ),
            "required" to listOf("relative_path"),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "需要读取用户保存在工作区的草稿、纪要或导出的文本文件时，调用 ${VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT}。",
    )

    val LIST_GUI_PLAYBOOKS_SPEC = ChatToolSpec(
        name = VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS,
        description = "只读查询本机已保存的跨应用控机示教流程（仅返回脱敏标题、目标包名与步数统计）。",
        parametersSchema = mapOf(
            "type" to "object",
            "properties" to mapOf(
                "query" to mapOf("type" to "string", "description" to "可选，按流程标题或包名过滤"),
                "limit" to mapOf("type" to "integer", "description" to "可选，最多返回条数（1..12，默认 6）", "minimum" to 1, "maximum" to 12),
            ),
            "additionalProperties" to false,
        ),
        readOnly = true,
        guidance = "用户询问有哪些已录制控机流程或可复用示教 Playbook 时，调用 ${VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS}。",
    )

    fun registerAll(
        registry: ChatToolRegistry,
        remoteNodeOnline: () -> Boolean,
        accessibilityAlive: () -> Boolean,
        screenProvider: (maxChars: Int) -> ScreenRepresentation?,
        languageNoteStore: LanguageNoteStore,
        knowledgeBaseSearcher: ((query: String, limit: Int) -> List<KnowledgeBaseToolMatch>)? = null,
        workspaceReader: ((relativePath: String, maxChars: Int) -> String?)? = null,
        playbookLister: ((query: String?, limit: Int) -> List<GuiPlaybookToolItem>)? = null,
        memorySearchHandler: MemorySearchToolHandler? = null,
        hostRagSearchHandler: HostRagToolHandler? = null,
    ) {
        registry.register(
            spec = AuditedNodeChatTool.spec,
            availabilityCheck = remoteNodeOnline,
            executor = auditedNodeExecutor(),
        )
        registry.register(
            spec = INSPECT_SCREEN_SPEC,
            availabilityCheck = accessibilityAlive,
            executor = inspectScreenExecutor(screenProvider),
        )
        registry.register(
            spec = COMPARE_PRICES_SPEC,
            availabilityCheck = { true },
            executor = comparePricesExecutor(),
        )
        registry.register(
            spec = RECORD_LANGUAGE_NOTE_SPEC,
            availabilityCheck = { true },
            executor = languageNoteExecutor(languageNoteStore),
        )
        registry.register(
            spec = SEARCH_KNOWLEDGE_BASE_SPEC,
            availabilityCheck = { knowledgeBaseSearcher != null },
            executor = searchKnowledgeBaseExecutor(knowledgeBaseSearcher),
        )
        registry.register(
            spec = READ_WORKSPACE_DOCUMENT_SPEC,
            availabilityCheck = { workspaceReader != null },
            executor = readWorkspaceDocumentExecutor(workspaceReader),
        )
        registry.register(
            spec = LIST_GUI_PLAYBOOKS_SPEC,
            availabilityCheck = { playbookLister != null },
            executor = listGuiPlaybooksExecutor(playbookLister),
        )
        registry.register(
            spec = MemorySearchToolHandler.SPEC,
            availabilityCheck = { memorySearchHandler != null },
            executor = ChatToolExecutor { call, context ->
                val handler = memorySearchHandler
                if (handler == null) {
                    ChatToolExecutionResult.Immediate(
                        status = "unavailable",
                        body = "memory_search 当前不可用",
                        normalizedArgsJson = "{}",
                        extraFields = mapOf("reason" to "unavailable"),
                    )
                } else {
                    handler.execute(call.arguments, context.secrets)
                }
            },
        )
        registry.register(
            spec = HostRagToolHandler.SPEC,
            availabilityCheck = { hostRagSearchHandler != null },
            executor = ChatToolExecutor { call, context ->
                val handler = hostRagSearchHandler
                if (handler == null) {
                    ChatToolExecutionResult.Immediate(
                        status = "unavailable",
                        body = "host_rag_search 当前不可用",
                        normalizedArgsJson = "{}",
                        extraFields = mapOf("reason" to "unavailable"),
                    )
                } else {
                    handler.execute(call.arguments, context.secrets)
                }
            },
        )
    }

    private fun auditedNodeExecutor(): ChatToolExecutor = ChatToolExecutor { call, context ->
        val fakeCall = AuditedNodeChatTool.Call(call.id, call.name, call.arguments)
        when (val validated = AuditedNodeChatTool.validate(fakeCall, context.secrets)) {
            is RemoteAuditedCommandPlanner.Result.Rejected -> ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = validated.reason,
                normalizedArgsJson = "{}",
                extraFields = mapOf("reason" to validated.reason),
            )
            is RemoteAuditedCommandPlanner.Result.Ready -> {
                val pending = AuditedNodeChatTurn.Pending(validated.plan) { _, _ ->
                    AuditedNodeChatTurn.Outcome.Text("")
                }
                ChatToolExecutionResult.Paused(pending)
            }
        }
    }

    private fun inspectScreenExecutor(
        screenProvider: (maxChars: Int) -> ScreenRepresentation?,
    ): ChatToolExecutor = ChatToolExecutor { call, context ->
        val fields = if (call.arguments.isBlank()) emptyMap() else runCatching {
            json.parseObject(call.arguments)
        }.getOrNull() ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "invalid_arguments",
            body = "inspect_current_screen 参数须为合法 JSON 对象。",
        )
        val maxChars = parseNumber(fields["max_chars"])?.toInt()?.coerceIn(256, 4_000) ?: 3_600
        val rep = runCatching { screenProvider(maxChars) }.getOrNull()
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "unavailable",
                body = "当前无障碍窗口不可读取（可能停留在 Mars 自身页面或无障碍未连接）。",
            )
        val body = buildString {
            appendLine("package=${rep.packageName}")
            appendLine("suggested_track=${rep.suggestedTrack.name} reason=${rep.routingReason}")
            appendLine("password_redacted=${rep.passwordRedactedCount} truncated=${rep.truncated}")
            append(rep.pseudoJsx)
        }
        ChatToolExecutionResult.Immediate(
            status = "ok",
            body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_INSPECT_CURRENT_SCREEN, body, context.secrets),
            normalizedArgsJson = StrictJsonCodec.encode(mapOf("max_chars" to maxChars)),
        )
    }

    private data class ParsedItem(
        val model: String,
        val channel: String,
        val netCents: Long,
        val unitSummary: String?,
        val unitCentsPerBase: Double?,
    )

    private fun comparePricesExecutor(): ChatToolExecutor = ChatToolExecutor { call, context ->
        val root = runCatching { json.parseObject(call.arguments) }.getOrNull()
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "参数须为包含 items 数组的 JSON 对象。",
            )
        val rawItems = root["items"] as? List<*>
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "缺少 items 数组。",
            )
        if (rawItems.isEmpty() || rawItems.size > 20) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "items 数量须在 1 到 20 之间。",
            )
        }
        var blockedCount = 0
        val parsed = mutableListOf<ParsedItem>()
        for (raw in rawItems) {
            val item = raw as? Map<*, *> ?: continue
            val title = (item["title"] as? String)?.trim().orEmpty()
            val channel = (item["channel"] as? String)?.trim().orEmpty()
            val price = parseNumber(item["price"])
            if (title.isEmpty() || channel.isEmpty() || price == null || price < 0.0) continue
            if (Gate1TaintScanner.containsTaint(title) || Gate1TaintScanner.containsTaint(channel) ||
                VariantSecretGuard.containsSecret(title) || VariantSecretGuard.containsSecret(channel)
            ) {
                blockedCount++
                continue
            }
            val coupon = (parseNumber(item["coupon_discount"]) ?: 0.0).coerceAtLeast(0.0)
            val shipping = (parseNumber(item["shipping_fee"]) ?: 0.0).coerceAtLeast(0.0)
            val netYuan = (price - coupon + shipping).coerceAtLeast(0.0)
            val netCents = (netYuan * 100.0).roundToLong()
            val qty = parseNumber(item["quantity"])?.takeIf { it > 0.0 }
            val unitRaw = (item["unit"] as? String)?.trim()?.lowercase(Locale.ROOT)
            val normalizedUnit = normalizeUnitPrice(netCents, qty, unitRaw)
            parsed += ParsedItem(
                model = title.take(64),
                channel = channel.take(32),
                netCents = netCents,
                unitSummary = normalizedUnit?.first,
                unitCentsPerBase = normalizedUnit?.second,
            )
        }
        if (parsed.isEmpty()) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = if (blockedCount > 0) "blocked_taint" else "invalid_arguments",
                body = if (blockedCount > 0) {
                    "候选报价触发 Gate 1 风险拦截（已拦截 $blockedCount 条），未生成比价表。"
                } else {
                    "没有可比价的有效商品候选。"
                },
            )
        }

        val channels = parsed.map { it.channel }.distinct().take(PriceTableFormatter.MAX_CHANNELS)
        val rows = parsed.groupBy { it.model }.entries.take(PriceTableFormatter.MAX_ROWS).map { (model, offers) ->
            val offerList = offers.filter { it.channel in channels }.map { PriceOffer(it.channel, it.netCents) }
            PriceRow(model = model, offers = offerList)
        }
        val vm = PriceTableFormatter.format(
            PriceTableInput(
                channels = channels,
                rows = rows,
                sourceCount = parsed.size,
                gate1BlockedSources = blockedCount,
            ),
        )
        val bestUnit = parsed.filter { it.unitCentsPerBase != null }.minByOrNull { it.unitCentsPerBase!! }
        val summary = buildString {
            appendLine(vm.header.joinToString(" | "))
            for (row in vm.rows) {
                val cellText = row.cells.joinToString(" | ") { cell ->
                    if (cell.isGlobalLowest && !cell.missing) "${cell.text}(最低)" else cell.text
                }
                appendLine("${row.model} | $cellText | ${row.spreadText}")
            }
            val unitLines = parsed.mapNotNull { item ->
                item.unitSummary?.let { "${item.model} @ ${item.channel}: 折算单价 $it" }
            }
            if (unitLines.isNotEmpty()) {
                appendLine("单价归一化：")
                unitLines.forEach { appendLine("- $it") }
                if (bestUnit?.unitSummary != null) {
                    appendLine("最优折算单价：${bestUnit.model} @ ${bestUnit.channel} (${bestUnit.unitSummary})")
                }
            }
            append(vm.footer)
        }
        ChatToolExecutionResult.Immediate(
            status = "ok",
            body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_COMPARE_PRODUCT_PRICES, summary, context.secrets),
            normalizedArgsJson = StrictJsonCodec.encode(mapOf("items_count" to parsed.size)),
        )
    }

    private fun languageNoteExecutor(store: LanguageNoteStore): ChatToolExecutor = ChatToolExecutor { call, context ->
        val root = runCatching { json.parseObject(call.arguments) }.getOrNull()
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "record_language_note 参数须为合法 JSON 对象。",
            )
        val action = (root["action"] as? String)?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val namespace = context.memoryNamespace
        when (action) {
            "save" -> {
                val category = (root["category"] as? String)?.trim().orEmpty().ifEmpty { "vocab" }
                val term = (root["term"] as? String)?.trim().orEmpty()
                val explanation = (root["explanation"] as? String)?.trim().orEmpty()
                val example = (root["example"] as? String)?.trim().orEmpty()
                val saved = runCatching {
                    store.saveNote(namespace, category, term, explanation, example)
                }.getOrElse { err ->
                    return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                        status = "rejected",
                        body = err.message ?: "无法保存语言笔记",
                    )
                }
                ChatToolExecutionResult.Immediate(
                    status = "ok",
                    body = ChatToolOutputGuard.wrapUntrustedOutput(
                        VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE,
                        "已保存至 $namespace (note_id=${saved.noteId}): [${saved.category}] ${saved.term} -> ${saved.explanation}",
                        context.secrets,
                    ),
                    normalizedArgsJson = StrictJsonCodec.encode(mapOf("action" to "save", "category" to saved.category, "term" to saved.term)),
                )
            }
            "list" -> {
                val onlyDue = root["only_due"] as? Boolean ?: false
                val notes = store.listNotes(namespace, onlyDue = onlyDue, limit = 20)
                val body = if (notes.isEmpty()) {
                    "当前命名空间 $namespace 暂无记录。"
                } else {
                    notes.joinToString("\n") { n ->
                        val due = if (n.reviewDue) "待复习" else "已复习"
                        val ex = if (n.example.isNotBlank()) "｜例：${n.example}" else ""
                        "[${n.noteId}] (${n.category}·$due) ${n.term}: ${n.explanation}$ex"
                    }
                }
                ChatToolExecutionResult.Immediate(
                    status = "ok",
                    body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE, body, context.secrets),
                    normalizedArgsJson = StrictJsonCodec.encode(mapOf("action" to "list", "only_due" to onlyDue)),
                )
            }
            "mark_reviewed" -> {
                val noteId = (root["note_id"] as? String)?.trim().orEmpty()
                val ok = store.markReviewed(namespace, noteId)
                ChatToolExecutionResult.Immediate(
                    status = if (ok) "ok" else "not_found",
                    body = ChatToolOutputGuard.wrapUntrustedOutput(
                        VariantToolPolicy.TOOL_RECORD_LANGUAGE_NOTE,
                        if (ok) "已标记为已复习（note_id=$noteId）。" else "未找到对应笔记（note_id=$noteId）。",
                        context.secrets,
                    ),
                    normalizedArgsJson = StrictJsonCodec.encode(mapOf("action" to "mark_reviewed", "note_id" to noteId)),
                )
            }
            else -> ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "未知 action：$action，仅支持 save / list / mark_reviewed。",
            )
        }
    }

    private fun searchKnowledgeBaseExecutor(
        searcher: ((query: String, limit: Int) -> List<KnowledgeBaseToolMatch>)?,
    ): ChatToolExecutor = ChatToolExecutor { call, context ->
        val provider = searcher ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "unavailable",
            body = "本地知识库服务未装配。",
        )
        val root = runCatching { json.parseObject(call.arguments) }.getOrNull()
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "search_knowledge_base 参数须为合法 JSON 对象。",
            )
        val query = (root["query"] as? String)?.trim().orEmpty()
        if (query.isEmpty() || query.length > 240) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "query 须为 1..240 字符的非空检索词。",
            )
        }
        if (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query)) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "blocked_taint",
                body = "检索词包含敏感凭据或高风险指令，已拦截。",
            )
        }
        val limit = parseNumber(root["limit"])?.toInt()?.coerceIn(1, 8) ?: 4
        val hits = runCatching { provider(query, limit) }.getOrElse {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "unavailable",
                body = "本地知识库检索暂不可用。",
            )
        }.take(limit)
        val body = if (hits.isEmpty()) {
            "本地知识库暂无与「$query」匹配的段落。"
        } else {
            hits.joinToString("\n\n") { hit ->
                val cleanExcerpt = VariantSecretGuard.redact(hit.excerpt)
                    .lineSequence()
                    .filterNot { Gate1TaintScanner.containsTaint(it) }
                    .joinToString("\n")
                    .take(520)
                "[来源: ${VariantSecretGuard.redact(hit.docTitle)} · ${VariantSecretGuard.redact(hit.sectionLabel)} · 相关度 ${String.format(Locale.ROOT, "%.2f", hit.score)}]\n$cleanExcerpt"
            }
        }
        ChatToolExecutionResult.Immediate(
            status = "ok",
            body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_SEARCH_KNOWLEDGE_BASE, body, context.secrets),
            normalizedArgsJson = StrictJsonCodec.encode(mapOf("query" to query, "limit" to limit)),
        )
    }

    private fun readWorkspaceDocumentExecutor(
        reader: ((relativePath: String, maxChars: Int) -> String?)?,
    ): ChatToolExecutor = ChatToolExecutor { call, context ->
        val provider = reader ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "unavailable",
            body = "工作区文件只读工具未装配。",
        )
        val root = runCatching { json.parseObject(call.arguments) }.getOrNull()
            ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "read_workspace_document 参数须为合法 JSON 对象。",
            )
        val relPath = (root["relative_path"] as? String)?.trim().orEmpty()
        if (relPath.isEmpty() || relPath.length > 200 || relPath.startsWith("/") || relPath.contains("..") ||
            relPath.contains('\\') || VariantSecretGuard.containsSecret(relPath) || Gate1TaintScanner.containsTaint(relPath)
        ) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "invalid_arguments",
                body = "relative_path 须为合法安全的 MarsWorkspace 相对路径（禁止 .. 与绝对路径）。",
            )
        }
        val maxChars = parseNumber(root["max_chars"])?.toInt()?.coerceIn(256, 4_000) ?: 2_400
        val rawText = runCatching { provider(relPath, maxChars) }.getOrElse {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "unavailable",
                body = "读取工作区文件失败或文件不可访问。",
            )
        } ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "not_found",
            body = "未在工作区找到指定文件：$relPath",
        )
        if (Gate1TaintScanner.containsTaint(rawText)) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "blocked_taint",
                body = "文档内容触发 Gate 1 提示注入拦截，已拒绝读取。",
            )
        }
        val safeContent = VariantSecretGuard.redact(rawText).take(maxChars)
        val body = "path=$relPath\n$safeContent"
        ChatToolExecutionResult.Immediate(
            status = "ok",
            body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_READ_WORKSPACE_DOCUMENT, body, context.secrets),
            normalizedArgsJson = StrictJsonCodec.encode(mapOf("relative_path" to relPath, "max_chars" to maxChars)),
        )
    }

    private fun listGuiPlaybooksExecutor(
        lister: ((query: String?, limit: Int) -> List<GuiPlaybookToolItem>)?,
    ): ChatToolExecutor = ChatToolExecutor { call, context ->
        val provider = lister ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "unavailable",
            body = "控机示教流程库未装配。",
        )
        val root = if (call.arguments.isBlank()) emptyMap() else runCatching {
            json.parseObject(call.arguments)
        }.getOrNull() ?: return@ChatToolExecutor ChatToolExecutionResult.Immediate(
            status = "invalid_arguments",
            body = "list_gui_playbooks 参数须为合法 JSON 对象。",
        )
        val query = (root["query"] as? String)?.trim()?.takeIf { it.isNotEmpty() }
        if (query != null && (Gate1TaintScanner.containsTaint(query) || VariantSecretGuard.containsSecret(query))) {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "blocked_taint",
                body = "过滤词包含敏感凭据或高风险指令，已拦截。",
            )
        }
        val limit = parseNumber(root["limit"])?.toInt()?.coerceIn(1, 12) ?: 6
        val items = runCatching { provider(query, limit) }.getOrElse {
            return@ChatToolExecutor ChatToolExecutionResult.Immediate(
                status = "unavailable",
                body = "读取控机示教流程失败。",
            )
        }.take(limit)
        val body = if (items.isEmpty()) {
            if (query == null) "当前尚未保存任何控机示教流程。" else "未找到匹配「$query」的控机示教流程。"
        } else {
            items.joinToString("\n") { item ->
                "[${item.playbookId}] ${VariantSecretGuard.redact(item.title)} · 包名 ${item.appPackage} · ${item.stepCount} 步 · 已复用 ${item.usageCount} 次"
            }
        }
        ChatToolExecutionResult.Immediate(
            status = "ok",
            body = ChatToolOutputGuard.wrapUntrustedOutput(VariantToolPolicy.TOOL_LIST_GUI_PLAYBOOKS, body, context.secrets),
            normalizedArgsJson = StrictJsonCodec.encode(mapOf("query" to (query ?: ""), "limit" to limit)),
        )
    }

    private fun normalizeUnitPrice(netCents: Long, quantity: Double?, unit: String?): Pair<String, Double>? {
        if (quantity == null || quantity <= 0.0 || unit.isNullOrBlank()) return null
        return when (unit) {
            "g", "克" -> {
                val centsPer500g = netCents.toDouble() / (quantity / 500.0)
                "${PriceTableFormatter.yuan(centsPer500g.roundToLong())}/500g" to centsPer500g
            }
            "kg", "千克", "公斤" -> {
                val centsPer500g = netCents.toDouble() / (quantity * 2.0)
                "${PriceTableFormatter.yuan(centsPer500g.roundToLong())}/500g" to centsPer500g
            }
            "斤" -> {
                val centsPer500g = netCents.toDouble() / quantity
                "${PriceTableFormatter.yuan(centsPer500g.roundToLong())}/500g" to centsPer500g
            }
            "ml", "毫升" -> {
                val centsPer500ml = netCents.toDouble() / (quantity / 500.0)
                "${PriceTableFormatter.yuan(centsPer500ml.roundToLong())}/500ml" to centsPer500ml
            }
            "l", "升" -> {
                val centsPer500ml = netCents.toDouble() / (quantity * 2.0)
                "${PriceTableFormatter.yuan(centsPer500ml.roundToLong())}/500ml" to centsPer500ml
            }
            else -> {
                val centsPerUnit = netCents.toDouble() / quantity
                "${PriceTableFormatter.yuan(centsPerUnit.roundToLong())}/$unit" to centsPerUnit
            }
        }
    }

    private fun parseNumber(raw: Any?): Double? = when (raw) {
        is StrictJsonCodec.JsonNumber -> raw.asDoubleOrNull()
        is Number -> raw.toDouble().takeIf { it.isFinite() }
        else -> null
    }
}
