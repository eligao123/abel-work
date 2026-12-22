package org.mobileagent.v2.app.research

import org.mobileagent.v2.app.ActiveTaskSteering
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module.WEB_RESEARCH
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.SanitizedStreamRelay
import org.mobileagent.v2.app.TaskSteeringInbox
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.model.TaskTokenLedger
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.node.EmbeddedNodeClient
import org.mobileagent.v2.app.node.EmbeddedResearchResult
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.kernel.BudgetAndUsageGuard
import org.mobileagent.v2.kernel.DehydrationFirewall
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.SlowBrainBackend
import java.net.URI
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

data class PriceComparisonTable(
    val title: String,
    val columns: List<String>,
    val rows: List<List<String?>>,
    val sources: List<String>,
    val notes: List<String>,
    val taintedSourcesBlocked: Int,
    val appLookupQuery: String? = null,
    private val productPrice: Boolean? = null,
) {
    internal fun toJson(): String = StrictJsonCodec.encode(mapOf(
        "title" to title, "columns" to columns, "rows" to rows,
        "sources" to sources, "notes" to notes, "taintedSourcesBlocked" to taintedSourcesBlocked,
    ) + (appLookupQuery?.let { mapOf("appLookupQuery" to it) } ?: emptyMap())
        + (productPrice?.let { mapOf("productPrice" to it) } ?: emptyMap()))

    internal val hasResult: Boolean
        get() = sources.isNotEmpty() && rows.any { row -> row.drop(1).any { !it.isNullOrBlank() } }

    internal fun asProductPrice() = copy(productPrice = true)

    internal val isProductPrice: Boolean
        get() = productPrice ?: when {
            appLookupQuery != null -> WebResearchPlan.isProductPriceQuery(appLookupQuery)
            WebResearchPlan.isTechnicalResearch(title) || columns.any(WebResearchPlan::isTechnicalResearch) -> false
            else -> WebResearchPlan.isProductPriceQuery(title) || columns.any(PRICE_COLUMN::containsMatchIn) ||
                rows.any { row -> row.drop(1).any { it != null && CURRENCY_PRICE.containsMatchIn(it) } }
        }

    internal fun asLegacyReport(): WebResearchReport = asReport(excludeShoppingDimensions = true)

    internal fun asReport(excludeShoppingDimensions: Boolean): WebResearchReport = WebResearchReport(
        title,
        rows.flatMap { row ->
            columns.drop(1).mapIndexedNotNull { index, dimension ->
                val finding = row.getOrNull(index + 1)
                if (finding.isNullOrBlank() ||
                    (excludeShoppingDimensions && WebResearchReport.isShoppingDimension(dimension))
                ) null
                else WebResearchFinding(row.firstOrNull().orEmpty(), dimension, finding)
            }
        },
        sources, notes, taintedSourcesBlocked,
    )

    companion object {
        private val PRICE_COLUMN = Regex("""价格|报价|售价|到手价|京东|天猫|淘宝|拼多多|(?i:\b(?:price|amazon|ebay)\b)""")
        private val CURRENCY_PRICE = Regex("""[¥￥$]\s*\d|\d\s*(?:元|人民币|CNY|USD)""")

        internal fun fromJson(json: String): PriceComparisonTable {
            val fields = StrictJsonCodec().parseObject(json)
            fun strings(key: String) = (fields.getValue(key) as List<*>).map { it as String }
            return PriceComparisonTable(
                fields.getValue("title") as String, strings("columns"),
                (fields.getValue("rows") as List<*>).map { row -> (row as List<*>).map { it as String? } },
                strings("sources"), strings("notes"),
                checkNotNull((fields.getValue("taintedSourcesBlocked") as StrictJsonCodec.JsonNumber).asIntOrNull()),
                (fields["appLookupQuery"] as? String)?.takeUnless(String::isBlank),
                fields["productPrice"] as? Boolean,
            )
        }
    }
}

internal data class WebResearchEvidence(val source: String, val fencedText: String)

internal class WebPriceResearchRunner(
    private val fetcher: HeadlessWebFetcher,
    private val history: ChatHistoryStore,
    private val steering: ActiveTaskSteering,
    private val executor: Executor,
    private val clock: Clock,
    private val budgetGuard: BudgetAndUsageGuard,
    private val backendFactory: (WebResearchPlan, List<WebResearchEvidence>, Int, () -> Boolean) -> SlowBrainBackend,
    private val streamingBackendFactory: ((
        WebResearchPlan,
        List<WebResearchEvidence>,
        Int,
        () -> Boolean,
        (String) -> Unit,
        (String) -> Unit,
    ) -> SlowBrainBackend)? = null,
    private val reasoningEffortLabel: String = "自动",
    private val onStreamProgress: (String) -> Unit = {},
    private val budgetStopMessage: (String?, Long) -> String? = { _, _ -> null },
    private val firewall: DehydrationFirewall = DehydrationFirewall(),
    private val searchUrls: (String) -> List<String> = { query ->
        val encoded = URLEncoder.encode(query, Charsets.UTF_8.name())
        listOf("https://cn.bing.com/search?q=$encoded", "https://html.duckduckgo.com/html/?q=$encoded")
    },
    private val embeddedNode: EmbeddedNodeClient? = null,
    private val developerMode: () -> Boolean = { false },
    private val activityBoard: CrossModuleActivityBoard? = null,
    private val interactionLocale: (String, String) -> Locale = { _, _ -> Locale.CHINA },
    private val structuredSearch: ((String, Int, () -> Boolean) -> List<URI>)? = null,
) {
    private data class Outcome(val message: String, val status: Status, val boardSummary: String = message)

    fun start(
        sessionId: String,
        userQuery: String,
        canStart: () -> Boolean,
        canContinue: () -> Boolean,
        taskId: String = UUID.randomUUID().toString(),
        tokenLedger: TaskTokenLedger = TaskTokenLedger(),
        productPrice: Boolean = WebResearchPlan.isProductPriceQuery(userQuery),
        onFinished: (String) -> Unit = {},
    ): Boolean {
        val query = safeQuery(userQuery) ?: return false
        if (!canStart() || !canContinue()) return false
        val plan = WebResearchPlan(query, productPrice)
        val registration = steering.register(sessionId, taskId, canContinue)
        return try {
            executor.execute {
                var outcome = STOPPED
                try {
                    activityBoard?.record(WEB_RESEARCH, Status.RUNNING, userQuery, "正在查找公开资料。", sessionId, taskId)
                    outcome = runResearch(sessionId, taskId, plan, registration.inbox, tokenLedger, canContinue)
                } catch (_: Exception) {
                    if (canContinue()) {
                        try {
                            outcome = saveResult(
                                sessionId, taskId, plan, null, listOf("公开网页或模型响应暂不可用。"),
                                emptyList(), 0, tokenLedger,
                            )
                        } catch (_: Exception) {
                            outcome = Outcome("网页研究未完成，结果未能写入会话。", Status.FAILED)
                        }
                    }
                } finally {
                    try {
                        registration.close()
                    } finally {
                        activityBoard?.record(WEB_RESEARCH, outcome.status, userQuery, outcome.boardSummary, sessionId, taskId)
                        onFinished(outcome.message)
                    }
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            registration.close()
            false
        }
    }

    private fun runResearch(
        sessionId: String,
        taskId: String,
        plan: WebResearchPlan,
        inbox: TaskSteeringInbox,
        tokenLedger: TaskTokenLedger,
        canContinue: () -> Boolean,
    ): Outcome {
        if (!canContinue()) return STOPPED
        val constraints = mutableListOf<String>()
        fun collectConstraints(newConstraints: List<String> = inbox.drainSupplements()) {
            constraints += newConstraints
            while (constraints.size > TaskSteeringInbox.CAPACITY) constraints.removeAt(0)
        }
        collectConstraints()

        val evidence = mutableListOf<WebResearchEvidence>()
        val failures = linkedSetOf<WebFetchResult.Rejected>()
        var tainted = 0
        fun recordFailure(failure: WebFetchResult.Rejected) {
            failures += failure
            if (failure.reason == WebFetchFailure.TAINT_BLOCKED) tainted++
        }
        fun addEvidence(source: String, text: String) {
            if (text.isBlank() || evidence.any { it.source == source }) return
            val fenced = firewall.wrapUntrustedText(source + "\n" + text.take(MAX_SOURCE_CHARS))
            evidence += WebResearchEvidence(source, fenced.payload)
        }
        fun fetchSources(destinations: List<String>) {
            for (destination in destinations) {
                if (!canContinue()) return
                collectConstraints()
                when (val page = fetcher.fetch(destination, canContinue)) {
                    is WebFetchResult.Clean -> addEvidence(page.source, page.text)
                    is WebFetchResult.Rejected -> recordFailure(page)
                }
            }
        }
        val searchQuery = if (plan.directLinks.isEmpty()) plan.searchQuery(constraints) else null
        val directLinksAllowed = plan.directLinks.all { HeadlessWebFetcher.parseHttpUri(it) != null }
        val embeddedResult = if (directLinksAllowed && (plan.directLinks.isNotEmpty() || searchQuery != null)) {
            embeddedNode?.research(searchQuery.orEmpty(), plan.directLinks, WebResearchPlan.MAX_SOURCES)
        } else null
        if (!canContinue()) return STOPPED
        val embeddedPages = (embeddedResult as? EmbeddedResearchResult.Success)?.pages.orEmpty()
        if (embeddedPages.isNotEmpty()) {
            for (page in embeddedPages) {
                val uri = HeadlessWebFetcher.parseHttpUri(page.url)
                if (uri == null) {
                    recordFailure(WebFetchResult.Rejected(WebFetchFailure.UNSAFE_DESTINATION))
                    continue
                }
                val raw = "${page.title}\n${page.summary}"
                val clean = ChatHistoryStore.clean(raw)
                if (Gate1TaintScanner.containsTaint(raw) || Gate1TaintScanner.containsTaint(clean)) {
                    recordFailure(WebFetchResult.Rejected(WebFetchFailure.TAINT_BLOCKED))
                    continue
                }
                addEvidence(HeadlessWebFetcher.sourceLabel(uri), clean)
            }
        } else if (plan.directLinks.isNotEmpty()) {
            fetchSources(plan.directLinks)
        } else {
            collectConstraints()
            val visited = mutableSetOf<URI>()
            val structuredLinks = plan.searchQuery(constraints)?.let { query ->
                runCatching { structuredSearch?.invoke(query, WebResearchPlan.MAX_SOURCES, canContinue).orEmpty() }
                    .getOrDefault(emptyList())
            }.orEmpty()
            if (structuredLinks.isNotEmpty()) {
                fetchSources(structuredLinks.filter(visited::add).take(WebResearchPlan.MAX_SOURCES).map(URI::toASCIIString))
            }
            if (evidence.isEmpty()) {
                val urls = plan.searchQuery(constraints)?.let(searchUrls).orEmpty()
                for (url in urls) {
                    if (!canContinue()) return STOPPED
                    when (val search = fetcher.fetchTolerant(url, canContinue)) {
                        is WebFetchResult.Clean -> fetchSources(search.links.asSequence().filterNot(::isSearchLink)
                            .filter(visited::add).take(WebResearchPlan.MAX_SOURCES).map(URI::toASCIIString).toList())
                        is WebFetchResult.Rejected -> recordFailure(search)
                    }
                    if (evidence.isNotEmpty()) break
                }
            }
        }
        if (!canContinue()) return STOPPED
        collectConstraints(inbox.sealAndDrainSupplements())

        val notes = failures.mapTo(mutableListOf(), HumanReadableCopyMapper::webResearchFailureNote)
        var json: String? = null
        if (evidence.isNotEmpty()) {
            val surface = ObservedSurface(
                captureId = taskId,
                monotonicNanos = clock.monotonicNanos(),
                mode = ExecutionMode.MODE_1_ACCESSIBILITY,
                packageName = "org.mobileagent.v2.research",
                viewportWidthPx = 0,
                viewportHeightPx = 0,
                isSecureFlagSuspected = false,
                surfaceFingerprint = taskId,
            )
            val prompt = StrictJsonCodec.encode(mapOf("query" to plan.query, "supplementalConstraints" to constraints.toList()))
            val reasoningRelay = SanitizedStreamRelay(maxVisibleChars = 420) { snapshot ->
                if (canContinue()) onStreamProgress("思考中（$reasoningEffortLabel） · $snapshot")
            }
            val textRelay = SanitizedStreamRelay(maxVisibleChars = 420) { snapshot ->
                if (canContinue()) onStreamProgress("整理中（$reasoningEffortLabel） · $snapshot")
            }
            val backend = streamingBackendFactory?.invoke(
                plan, evidence, tainted, canContinue, textRelay::onDelta, reasoningRelay::onDelta,
            ) ?: backendFactory(plan, evidence, tainted, canContinue)
            if (!canContinue()) return STOPPED
            val result = try {
                budgetGuard.invokeOnce(taskId, surface, prompt, backend)
            } finally {
                reasoningRelay.flush()
                textRelay.flush()
            }
            if (!canContinue()) return STOPPED
            if (tokenLedger.snapshot() == null) TokenUsageSnapshot.fromExact(result.usage)?.let(tokenLedger::add)
            json = result.response?.summary?.takeIf { result.accepted }
            if (json == null) {
                val stop = result.haltReason?.let { budgetStopMessage(it.name, budgetGuard.snapshot(taskId).taskTokens) }
                notes += stop ?: "已抓取公开网页，预算不足或模型响应未通过校验。"
            }
        }
        if (!canContinue()) return STOPPED
        val securityBlock = failures.firstOrNull {
            it.reason in setOf(WebFetchFailure.NON_PUBLIC_IP, WebFetchFailure.TAINT_BLOCKED, WebFetchFailure.UNSAFE_DESTINATION)
        }?.takeIf { evidence.isEmpty() }
        return saveResult(
            sessionId, taskId, plan, json, notes, evidence.map(WebResearchEvidence::source), tainted, tokenLedger, securityBlock,
        )
    }

    private fun saveResult(
        sessionId: String,
        taskId: String,
        plan: WebResearchPlan,
        json: String?,
        notes: List<String>,
        sources: List<String>,
        tainted: Int,
        tokenLedger: TaskTokenLedger,
        securityBlock: WebFetchResult.Rejected? = null,
    ): Outcome = if (plan.productPrice) {
        val table = json?.let(PriceComparisonTable::fromJson)
            ?: PriceComparisonTable("网页核价", listOf("型号", "公开报价"), emptyList(), sources, emptyList(), tainted)
        val persisted = table.copy(
            appLookupQuery = plan.query.takeUnless { table.hasResult },
            notes = (notes + table.notes + listOfNotNull(NO_PUBLIC_PRICE.takeUnless { table.hasResult })).distinct(),
        )
        val saved = history.appendMessage(
            sessionId, ChatRole.ASSISTANT, ChatMessageKind.PRICE_TABLE_CARD, table.title, persisted.asProductPrice().toJson(),
            usage = tokenLedger.snapshot(), messageId = taskId,
        )
        when {
            saved == null -> Outcome("会话已删除，网页核价结果未保存。", Status.FAILED)
            !table.hasResult -> insufficientEvidence(persisted.notes, securityBlock, "缺少可核验的公开报价。", interactionLocale(plan.query, sessionId))
            else -> completed("网页核价结果已保存到当前会话。", table.asReport(false).findings)
        }
    } else {
        val report = json?.let(WebResearchReport::fromJson)
            ?: WebResearchReport("网页研究", emptyList(), sources, emptyList(), tainted)
        val reportNotes = notes + report.notes + when {
            report.findings.isNotEmpty() || plan.localOnly -> emptyList()
            else -> listOf(WebResearchReport.NO_PUBLIC_EVIDENCE)
        }
        val persisted = if (plan.usesMarsBaseline) {
            report.copy(
                title = MarsResearchBaseline.TITLE,
                findings = MarsResearchBaseline.findings + report.findings,
                notes = (reportNotes + MarsResearchBaseline.BENCHMARK_NOTE).distinct(),
            )
        } else report.copy(notes = reportNotes.distinct())
        val saved = history.appendMessage(
            sessionId, ChatRole.ASSISTANT, ChatMessageKind.WEB_RESEARCH_REPORT, persisted.title, persisted.toJson(),
            usage = tokenLedger.snapshot(), messageId = taskId,
        )
        when {
            saved == null -> Outcome("会话已删除，网页研究结果未保存。", Status.FAILED)
            report.findings.isEmpty() && !plan.localOnly ->
                insufficientEvidence(persisted.notes, securityBlock, WebResearchReport.NO_PUBLIC_EVIDENCE, interactionLocale(plan.query, sessionId))
            else -> completed("网页研究结果已保存到当前会话。", report.findings)
        }
    }

    private fun completed(message: String, findings: List<WebResearchFinding>): Outcome {
        val summary = findings.firstOrNull()?.let { "${it.subject} · ${it.dimension}：${it.finding}" }
        return Outcome(message, Status.SUCCEEDED, summary ?: "已整理资料。")
    }

    private fun insufficientEvidence(
        notes: List<String>,
        securityBlock: WebFetchResult.Rejected?,
        fallback: String,
        locale: Locale,
    ): Outcome {
        val reason = securityBlock?.let {
            HumanReadableCopyMapper.formatWebResearchNote(HumanReadableCopyMapper.webResearchFailureNote(it), developerMode = false, locale = locale)
        }
        return Outcome(displayNotes(notes, locale), if (reason == null) Status.FAILED else Status.BLOCKED, reason ?: fallback)
    }

    private fun displayNotes(notes: List<String>, locale: Locale): String {
        val showDiagnostics = developerMode()
        return notes.map { HumanReadableCopyMapper.formatWebResearchNote(it, showDiagnostics, locale) }
            .distinct().joinToString(" ")
    }

    private fun isSearchLink(uri: URI): Boolean = SEARCH_DOMAINS.any { domain ->
        uri.host == domain || uri.host.endsWith(".$domain")
    }

    companion object {
        private val SEARCH_DOMAINS = listOf("bing.com", "bing.net", "microsoft.com", "msn.com", "duckduckgo.com")
        private const val NO_PUBLIC_PRICE = "公开网页暂无可核验的实时门店价，可直接让我打开美团或麦当劳 App 现查。"
        private const val MAX_SOURCE_CHARS = 2_500
        private val STOPPED = Outcome("网页研究任务已停止。", Status.BLOCKED)

        private fun safeQuery(input: String): String? {
            val clean = ChatHistoryStore.clean(input)
            if (input.length > 2_048 || Gate1TaintScanner.containsTaint(input) || Gate1TaintScanner.containsTaint(clean) ||
                FinancialActionRisk.requiresApproval(clean)
            ) return null
            return clean.takeIf(String::isNotBlank)
        }
    }
}
