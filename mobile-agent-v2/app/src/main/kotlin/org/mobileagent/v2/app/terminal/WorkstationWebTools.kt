package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.research.HeadlessWebFetcher
import org.mobileagent.v2.app.research.RawWebResult
import org.mobileagent.v2.app.research.WebFetchFailure
import org.mobileagent.v2.app.research.WebFetchResult
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

data class SearchProviderConfig(
    val provider: String = "",
    val baseUrl: String = "",
    val apiKey: String? = null,
)

data class SearchHit(
    val title: String,
    val url: String,
    val snippet: String = "",
)

data class WebToolResult(
    val success: Boolean,
    val content: String,
    val tainted: Boolean = false,
    val errorCode: String? = null,
)

/**
 * Background headless web tools (`web_search` and `read_url`) for [WorkstationAgentOrchestrator].
 * Delegates all network fetching to [HeadlessWebFetcher] to inherit public-IP/VPN-FakeIP pinning,
 * bounded body size, redirect limits, gzip decompression, and Gate 1 indirect prompt-injection scanning.
 */
class WorkstationWebTools(
    private val fetcher: HeadlessWebFetcher = HeadlessWebFetcher(),
    private val searchConfigProvider: () -> SearchProviderConfig = { SearchProviderConfig() },
) {
    fun search(
        query: String,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        canContinue: () -> Boolean = { true },
    ): WebToolResult {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) {
            return WebToolResult(false, "INVALID_QUERY: 搜索关键词不能为空", errorCode = "INVALID_QUERY")
        }
        val limit = maxResults.coerceIn(1, 8)
        if (!canContinue()) {
            return WebToolResult(false, "WEB_SEARCH_CANCELLED", errorCode = "CANCELLED")
        }

        // 1. Optional configured structured search provider (Tavily / Brave / Serper / SearXNG).
        val cfg = runCatching { searchConfigProvider() }.getOrDefault(SearchProviderConfig())
        val structuredHits = searchStructuredHits(cleanQuery, limit, cfg, canContinue)
        if (!structuredHits.isNullOrEmpty()) {
            return formatStructuredResult(cleanQuery, cfg.provider.ifBlank { "structured" }, structuredHits)
        }

        // 2. Keyless multi-source HTML search fallback (tolerant SERP filtering).
        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val searchUrls = listOf(
            "https://cn.bing.com/search?q=$encoded&setlang=zh-CN",
            "https://www.bing.com/search?q=$encoded",
            "https://html.duckduckgo.com/html/?q=$encoded",
            "https://lite.duckduckgo.com/lite/?q=$encoded",
        )
        var lastFailure: WebFetchFailure? = null
        var sawTaintedOnly = false
        for (searchUrl in searchUrls) {
            if (!canContinue()) {
                return WebToolResult(false, "WEB_SEARCH_CANCELLED", errorCode = "CANCELLED")
            }
            when (val fetched = fetcher.fetchTolerant(searchUrl, canContinue)) {
                is WebFetchResult.Clean -> {
                    val links = filterResultLinks(fetched.links).take(limit)
                    val snippet = fetched.text.take(MAX_SEARCH_EXCERPT_CHARS)
                    if (links.isEmpty() && snippet.isBlank()) continue
                    val body = buildString {
                        append("WEB_SEARCH query=").append(cleanQuery).append('\n')
                        append("SOURCE: ").append(fetched.source).append('\n')
                        if (links.isNotEmpty()) {
                            append("TOP_LINKS:\n")
                            links.forEachIndexed { idx, uri ->
                                append(idx + 1).append(". ").append(uri.toASCIIString()).append('\n')
                            }
                        }
                        if (snippet.isNotBlank()) {
                            append("EXCERPT:\n").append(snippet)
                        }
                    }
                    return WebToolResult(success = true, content = body)
                }
                is WebFetchResult.Rejected -> {
                    if (fetched.reason == WebFetchFailure.TAINT_BLOCKED) {
                        sawTaintedOnly = true
                    }
                    lastFailure = fetched.reason
                }
            }
        }

        // 3. Keyless clean JSON API fallback (Wikipedia OpenSearch zh/en) for factual/technical lookups.
        val wikiUrls = listOf(
            "https://zh.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=$limit&format=json",
            "https://en.wikipedia.org/w/api.php?action=opensearch&search=$encoded&limit=$limit&format=json",
        )
        for (wikiUrl in wikiUrls) {
            if (!canContinue()) return WebToolResult(false, "WEB_SEARCH_CANCELLED", errorCode = "CANCELLED")
            when (val raw = fetcher.fetchJson(wikiUrl, canContinue = canContinue)) {
                is RawWebResult.Success -> {
                    val hits = parseWikipediaOpenSearch(raw.text, limit)
                    val safeHits = filterCleanHits(hits)
                    if (safeHits.isNotEmpty()) {
                        return formatStructuredResult(cleanQuery, "wikipedia", safeHits)
                    }
                }
                is RawWebResult.Rejected -> {
                    if (lastFailure == null) lastFailure = raw.reason
                }
            }
        }

        if (sawTaintedOnly && lastFailure == WebFetchFailure.TAINT_BLOCKED) {
            return WebToolResult(
                success = false,
                content = "TAINT_BLOCKED: 搜索结果全部命中 Gate 1 提示词注入检测，已拦截",
                tainted = true,
                errorCode = WebFetchFailure.TAINT_BLOCKED.name,
            )
        }
        val code = lastFailure?.name ?: "NO_RESULTS"
        return WebToolResult(false, "WEB_SEARCH_FAILED($code): 无法获取公开搜索结果", errorCode = code)
    }

    fun searchStructuredUris(
        query: String,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        canContinue: () -> Boolean = { true },
    ): List<URI> {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return emptyList()
        val cfg = runCatching { searchConfigProvider() }.getOrDefault(SearchProviderConfig())
        val hits = searchStructuredHits(cleanQuery, maxResults.coerceIn(1, 8), cfg, canContinue).orEmpty()
        return hits.mapNotNull { HeadlessWebFetcher.parseHttpUri(it.url) }.distinct()
    }

    internal fun searchStructuredHits(
        cleanQuery: String,
        limit: Int,
        cfg: SearchProviderConfig,
        canContinue: () -> Boolean,
    ): List<SearchHit>? {
        val provider = cfg.provider.trim().lowercase(Locale.ROOT)
        if (provider.isEmpty()) return null
        val key = cfg.apiKey?.trim().takeUnless { it.isNullOrEmpty() }
        val encoded = URLEncoder.encode(cleanQuery, StandardCharsets.UTF_8.name())
        val result: RawWebResult = when (provider) {
            "tavily" -> {
                val apiKey = key ?: return null
                val url = cfg.baseUrl.trim().ifBlank { "https://api.tavily.com/search" }
                val payload = StrictJsonCodec.encode(
                    mapOf("api_key" to apiKey, "query" to cleanQuery, "max_results" to limit),
                ).toByteArray(StandardCharsets.UTF_8)
                fetcher.fetchJson(
                    url = url,
                    method = "POST",
                    headers = mapOf("Content-Type" to "application/json"),
                    jsonBody = payload,
                    canContinue = canContinue,
                )
            }
            "serper" -> {
                val apiKey = key ?: return null
                val url = cfg.baseUrl.trim().ifBlank { "https://google.serper.dev/search" }
                val payload = StrictJsonCodec.encode(
                    mapOf("q" to cleanQuery, "num" to limit),
                ).toByteArray(StandardCharsets.UTF_8)
                fetcher.fetchJson(
                    url = url,
                    method = "POST",
                    headers = mapOf("Content-Type" to "application/json", "X-API-KEY" to apiKey),
                    jsonBody = payload,
                    canContinue = canContinue,
                )
            }
            "brave" -> {
                val apiKey = key ?: return null
                val base = cfg.baseUrl.trim().ifBlank { "https://api.search.brave.com/res/v1/web/search" }
                val url = "$base?q=$encoded&count=$limit"
                fetcher.fetchJson(
                    url = url,
                    headers = mapOf("X-Subscription-Token" to apiKey, "Accept" to "application/json"),
                    canContinue = canContinue,
                )
            }
            "searxng" -> {
                val base = cfg.baseUrl.trim().trimEnd('/')
                if (base.isEmpty()) return null
                val url = "$base/search?q=$encoded&format=json"
                val hdrs = if (key != null) mapOf("Authorization" to "Bearer $key") else emptyMap()
                fetcher.fetchJson(url = url, headers = hdrs, canContinue = canContinue)
            }
            else -> return null
        }
        if (result !is RawWebResult.Success) return null
        val parsed = parseStructuredProviderJson(provider, result.text, limit)
        return filterCleanHits(parsed)
    }

    internal fun parseStructuredProviderJson(provider: String, jsonText: String, limit: Int): List<SearchHit> {
        val root = runCatching { StrictJsonCodec().parseObject(jsonText) }.getOrNull() ?: return emptyList()
        val rawItems: List<*> = when (provider) {
            "tavily" -> root["results"] as? List<*>
            "serper" -> root["organic"] as? List<*>
            "brave" -> (root["web"] as? Map<*, *>)?.get("results") as? List<*>
            "searxng" -> root["results"] as? List<*>
            else -> null
        } ?: return emptyList()
        return rawItems.mapNotNull { entry ->
            val obj = entry as? Map<*, *> ?: return@mapNotNull null
            val url = (obj["url"] ?: obj["link"]) as? String ?: return@mapNotNull null
            if (HeadlessWebFetcher.parseHttpUri(url) == null) return@mapNotNull null
            val title = (obj["title"] as? String).orEmpty().trim()
            val snippet = ((obj["content"] ?: obj["snippet"] ?: obj["description"]) as? String).orEmpty().trim()
            SearchHit(title = title.take(160), url = url.trim(), snippet = snippet.take(400))
        }.take(limit)
    }

    internal fun parseWikipediaOpenSearch(jsonText: String, limit: Int): List<SearchHit> {
        val arr = runCatching { StrictJsonCodec().parse(jsonText) as? List<*> }.getOrNull() ?: return emptyList()
        if (arr.size < 4) return emptyList()
        val titles = arr[1] as? List<*> ?: return emptyList()
        val descs = arr[2] as? List<*> ?: emptyList<Any?>()
        val urls = arr[3] as? List<*> ?: return emptyList()
        val hits = mutableListOf<SearchHit>()
        val count = minOf(titles.size, urls.size, limit)
        for (i in 0 until count) {
            val url = urls[i] as? String ?: continue
            if (HeadlessWebFetcher.parseHttpUri(url) == null) continue
            val title = (titles[i] as? String).orEmpty().trim()
            val snippet = (descs.getOrNull(i) as? String).orEmpty().trim()
            hits += SearchHit(title = title, url = url, snippet = snippet)
        }
        return hits
    }

    private fun filterCleanHits(hits: List<SearchHit>): List<SearchHit> =
        hits.filter { hit ->
            val combined = "${hit.title}\n${hit.url}\n${hit.snippet}"
            !Gate1TaintScanner.containsTaint(combined)
        }.map { hit ->
            hit.copy(
                title = ChatHistoryStore.clean(hit.title),
                snippet = ChatHistoryStore.clean(hit.snippet),
            )
        }

    private fun formatStructuredResult(query: String, sourceTag: String, hits: List<SearchHit>): WebToolResult {
        val body = buildString {
            append("WEB_SEARCH query=").append(query).append('\n')
            append("SOURCE: ").append(sourceTag).append('\n')
            append("TOP_LINKS:\n")
            hits.forEachIndexed { idx, hit ->
                append(idx + 1).append(". ").append(hit.url)
                if (hit.title.isNotBlank()) append(" — ").append(hit.title)
                append('\n')
            }
            val excerpt = hits.joinToString("\n") { hit ->
                listOfNotNull(hit.title.takeIf { it.isNotBlank() }, hit.snippet.takeIf { it.isNotBlank() })
                    .joinToString(": ")
            }.take(MAX_SEARCH_EXCERPT_CHARS)
            if (excerpt.isNotBlank()) {
                append("EXCERPT:\n").append(excerpt)
            }
        }
        return WebToolResult(success = true, content = body)
    }

    fun readUrl(
        rawUrl: String,
        maxChars: Int = MAX_READ_URL_CHARS,
        canContinue: () -> Boolean = { true },
    ): WebToolResult {
        val trimmed = rawUrl.trim()
        if (HeadlessWebFetcher.parseHttpUri(trimmed) == null) {
            return WebToolResult(
                success = false,
                content = "UNSAFE_DESTINATION: 仅允许读取合法的公网 HTTP/HTTPS 页面",
                errorCode = WebFetchFailure.UNSAFE_DESTINATION.name,
            )
        }
        return when (val fetched = fetcher.fetch(trimmed, canContinue)) {
            is WebFetchResult.Clean -> {
                val bounded = maxChars.coerceIn(500, MAX_READ_URL_CHARS)
                val excerpt = if (fetched.text.length > bounded) {
                    fetched.text.take(bounded) + "\n... [已截断，原文共 ${fetched.text.length} 字符]"
                } else {
                    fetched.text
                }
                val body = buildString {
                    append("URL: ").append(fetched.source).append('\n')
                    append(excerpt)
                }
                WebToolResult(success = true, content = body)
            }
            is WebFetchResult.Rejected -> {
                val tainted = fetched.reason == WebFetchFailure.TAINT_BLOCKED
                val detail = when (fetched.reason) {
                    WebFetchFailure.NON_PUBLIC_IP -> "目标解析到私网/回环地址（如在 VPN 代理下请确认代理兼容性），已按 SSRF 策略拦截"
                    WebFetchFailure.UNSAFE_DESTINATION -> "目标 URL 不符合公网安全策略"
                    WebFetchFailure.TAINT_BLOCKED -> "页面命中 Gate 1 提示词注入检测，已拦截"
                    WebFetchFailure.HTTP_REJECTED -> "HTTP 请求返回状态码 ${fetched.httpStatus ?: "unknown"}"
                    else -> "网页抓取失败 (${fetched.reason.name})"
                }
                WebToolResult(
                    success = false,
                    content = "READ_URL_REJECTED(${fetched.reason.name}): $detail",
                    tainted = tainted,
                    errorCode = fetched.reason.name,
                )
            }
        }
    }

    private fun filterResultLinks(links: List<URI>): List<URI> =
        links.filter { uri ->
            val host = uri.host?.lowercase(Locale.ROOT).orEmpty()
            host.isNotEmpty() &&
                host !in SEARCH_ENGINE_HOSTS &&
                !host.endsWith(".bing.com") &&
                !host.endsWith(".microsoft.com") &&
                !host.endsWith(".duckduckgo.com")
        }.distinctBy { it.toASCIIString() }

    companion object {
        const val DEFAULT_MAX_RESULTS = 5
        const val MAX_SEARCH_EXCERPT_CHARS = 2_400
        const val MAX_READ_URL_CHARS = 3_600
        private val SEARCH_ENGINE_HOSTS = setOf(
            "bing.com", "cn.bing.com", "www.bing.com", "go.microsoft.com",
            "duckduckgo.com", "html.duckduckgo.com", "lite.duckduckgo.com",
        )
    }
}
