package org.mobileagent.v2.app.video

import java.nio.charset.StandardCharsets

sealed interface HtmlSanitizeResult {
    data class Safe(val html: String) : HtmlSanitizeResult
    data class Rejected(val reason: String) : HtmlSanitizeResult
}

/**
 * Fail-closed, pure-Kotlin sanitizer for HTML_CANVAS scenes.
 * Runs on the JVM without Android dependencies so it can be unit-tested before any WebView exists.
 */
object HtmlSceneSanitizer {
    const val MAX_HTML_BYTES = 65_536

    const val CONTENT_SECURITY_POLICY =
        "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; img-src data:;"

    private const val CSP_META =
        """<meta http-equiv="Content-Security-Policy" content="$CONTENT_SECURITY_POLICY">"""
    private const val SCROLL_LOCK_STYLE =
        "<style>html,body{margin:0;padding:0;overflow:hidden;width:100%;height:100%;}</style>"
    private const val INJECTED_HEAD = "$CSP_META$SCROLL_LOCK_STYLE"

    private const val SVG_NS_HTTP = "http://www.w3.org/2000/svg"
    private const val SVG_NS_HTTPS = "https://www.w3.org/2000/svg"
    private const val SVG_NS_PLACEHOLDER = "__ABEL_ALLOWED_SVG_NS__"

    private val RENDER_ENTRY_REGEX =
        Regex("""(?:function\s+__renderAt\b|(?:window\s*\.\s*)?__renderAt\s*=)""")

    private val FORBIDDEN_PATTERNS: List<Pair<String, Regex>> = listOf(
        "fetch(" to Regex("""fetch\s*\(""", RegexOption.IGNORE_CASE),
        "XMLHttpRequest" to Regex("""XMLHttpRequest""", RegexOption.IGNORE_CASE),
        "WebSocket" to Regex("""WebSocket""", RegexOption.IGNORE_CASE),
        "EventSource" to Regex("""EventSource""", RegexOption.IGNORE_CASE),
        "navigator.sendBeacon" to Regex("""navigator\s*\.\s*sendBeacon""", RegexOption.IGNORE_CASE),
        "<script src>" to Regex("""<script[^>]+src""", RegexOption.IGNORE_CASE),
        "<link href>" to Regex("""<link[^>]+href""", RegexOption.IGNORE_CASE),
        "<iframe>" to Regex("""<iframe""", RegexOption.IGNORE_CASE),
        "<object>" to Regex("""<object""", RegexOption.IGNORE_CASE),
        "<embed>" to Regex("""<embed""", RegexOption.IGNORE_CASE),
        "window.open" to Regex("""window\s*\.\s*open""", RegexOption.IGNORE_CASE),
        "document.cookie" to Regex("""document\s*\.\s*cookie""", RegexOption.IGNORE_CASE),
        "localStorage" to Regex("""localStorage""", RegexOption.IGNORE_CASE),
        "sessionStorage" to Regex("""sessionStorage""", RegexOption.IGNORE_CASE),
        "eval(" to Regex("""\beval\s*\(""", RegexOption.IGNORE_CASE),
        "new Function" to Regex("""new\s+Function""", RegexOption.IGNORE_CASE),
        "Function(" to Regex("""\bFunction\s*\("""),
        "<meta refresh>" to Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?\s*refresh""", RegexOption.IGNORE_CASE),
        "<base>" to Regex("""<base\b""", RegexOption.IGNORE_CASE),
        "import(" to Regex("""\bimport\s*\(""", RegexOption.IGNORE_CASE),
        "Worker" to Regex("""\b(?:Shared|Service)?Worker\b""", RegexOption.IGNORE_CASE),
        "indexedDB" to Regex("""\bindexedDB\b""", RegexOption.IGNORE_CASE),
        "caches" to Regex("""\bcaches\s*\.""", RegexOption.IGNORE_CASE),
        "javascript:" to Regex("""javascript\s*:""", RegexOption.IGNORE_CASE),
        "blob:" to Regex("""blob\s*:""", RegexOption.IGNORE_CASE),
        "data:text/html" to Regex("""data\s*:\s*text/html""", RegexOption.IGNORE_CASE),
    )

    private val SCHEME_REGEX = Regex("""(?:https?|file|content)://""", RegexOption.IGNORE_CASE)

    fun sanitize(rawHtml: String): HtmlSanitizeResult {
        if (rawHtml.isBlank()) {
            return HtmlSanitizeResult.Rejected("empty_html")
        }
        val byteCount = rawHtml.toByteArray(StandardCharsets.UTF_8).size
        if (byteCount > MAX_HTML_BYTES) {
            return HtmlSanitizeResult.Rejected("html_too_large:$byteCount>$MAX_HTML_BYTES")
        }
        if (!RENDER_ENTRY_REGEX.containsMatchIn(rawHtml)) {
            return HtmlSanitizeResult.Rejected("missing_render_entry")
        }
        for ((label, pattern) in FORBIDDEN_PATTERNS) {
            if (pattern.containsMatchIn(rawHtml)) {
                return HtmlSanitizeResult.Rejected("forbidden_pattern:$label")
            }
        }
        // Only the two SVG namespace URLs are allowlisted; everything else with a URL scheme is rejected.
        val normalizedForSchemeCheck = rawHtml
            .replace(SVG_NS_HTTP, SVG_NS_PLACEHOLDER, ignoreCase = true)
            .replace(SVG_NS_HTTPS, SVG_NS_PLACEHOLDER, ignoreCase = true)
        if (SCHEME_REGEX.containsMatchIn(normalizedForSchemeCheck)) {
            return HtmlSanitizeResult.Rejected("forbidden_url_scheme")
        }
        return HtmlSanitizeResult.Safe(injectHead(rawHtml))
    }

    fun isSafe(rawHtml: String): Boolean = sanitize(rawHtml) is HtmlSanitizeResult.Safe

    private fun injectHead(html: String): String {
        val headOpen = findTagOutsideComments(html, "head")
        if (headOpen != null) {
            val insertAt = headOpen.range.last + 1
            return html.substring(0, insertAt) + INJECTED_HEAD + html.substring(insertAt)
        }
        val htmlOpen = findTagOutsideComments(html, "html")
        if (htmlOpen != null) {
            val insertAt = htmlOpen.range.last + 1
            return html.substring(0, insertAt) + "<head>" + INJECTED_HEAD + "</head>" + html.substring(insertAt)
        }
        return "<head>" + INJECTED_HEAD + "</head>" + html
    }

    private fun findTagOutsideComments(html: String, tagName: String): MatchResult? =
        Regex("""<!--[\s\S]*?-->|<$tagName\b[^>]*>""", RegexOption.IGNORE_CASE)
            .findAll(html)
            .firstOrNull { !it.value.startsWith("<!--") }
}