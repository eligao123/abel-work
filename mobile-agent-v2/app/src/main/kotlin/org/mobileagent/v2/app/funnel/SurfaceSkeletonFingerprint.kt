package org.mobileagent.v2.app.funnel

import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

data class SurfaceSkeleton(
    val skeletonFingerprint: String,
    val anchorTokens: Set<String>,
    val semanticAnchorHash: String = "",
    val gridDensity: Int = 0,
)

fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double = jaccard(a, b)

internal fun jaccard(a: Set<String>, b: Set<String>): Double {
    if (a.isEmpty() && b.isEmpty()) return 0.0
    val intersection = a.count { it in b }
    val union = a.size + b.size - intersection
    return if (union <= 0) 0.0 else intersection.toDouble() / union.toDouble()
}

/**
 * Extracts a layout skeleton fingerprint that stays stable across dynamic text / ad refresh on the
 * same page: nodes are bucketed onto a coarse 5x5 grid and labelled with sanitized static labels,
 * skipping sensitive nodes, ad/skip nodes and purely dynamic texts (time, price, percentage,
 * battery, unread counts, ...). The fingerprint is the SHA-256 of sorted anchor tokens.
 */
object SurfaceSkeletonFingerprint {
    private const val MAX_CORE_NODES = 24
    private const val MAX_LABEL_CHARS = 48
    private const val GRID = 5
    private const val SEMANTIC_ANCHOR_HASH_BYTES = 16
    private val WHITESPACE = Regex("\\s+")
    private val TRAILING_DYNAMIC_SUFFIX = Regex(
        "(?:[\\s\\-_#:/|]*)(?:[0-9a-f]{8,}|[0-9a-f]{4,}(?:-[0-9a-f]{4,})+|\\d{2,}|\\d)$",
    )
    private val AD_OR_SKIP = Regex(
        "(?i)(?:广告|推广|赞助|跳过(?:广告)?|sponsored|skip\\s*ad|^ad$|^skip$|立即下载|立即打开|打开\\s*app|下载\\s*app)",
    )
    private val ROLE_SANITIZER = Regex("[^a-z0-9_]+")

    private val DYNAMIC_PATTERNS = listOf(
        Regex("^\\d{1,2}[:：]\\d{2}(?:[:：]\\d{2})?$"),
        Regex("^\\d{4}[-/.年]\\d{1,2}[-/.月]\\d{1,2}日?$"),
        Regex("^\\d{1,2}月\\d{1,2}日$"),
        Regex("^[¥￥$€£]\\s*\\d[\\d,.]*$"),
        Regex("^\\d[\\d,.]*\\s*(?:元|块|万元|万)$"),
        Regex("^[+-]?\\d+(?:\\.\\d+)?\\s*(?:%|℃|°c|km|m|分钟|分|秒|小时|天|岁|次|步)$", RegexOption.IGNORE_CASE),
        Regex("^(?:电量|剩余电量|电量剩余|battery)\\s*[：:]?\\s*\\d{1,3}\\s*%?$", RegexOption.IGNORE_CASE),
        Regex("^\\d{1,3}\\s*%$"),
        Regex("^\\d{1,3}\\+?\\s*(?:条)?\\s*(?:未读|条消息|条新消息)$"),
        Regex("^(?:未读|unread)\\s*\\d{1,4}\\+?$", RegexOption.IGNORE_CASE),
        Regex("^\\(?\\d{1,4}\\+?\\)?$"),
        Regex("^99\\+$"),
        Regex("^\\d+(?:\\.\\d+)?[万wWkK]\\+?$"),
        Regex("^(?:刚刚|\\d+\\s*(?:秒|分钟|小时|天)前)$"),
    )
    private val DYNAMIC_CHARS = ".,:/-+%¥￥$€£()[]（）【】万wkKW元块分秒时天日号月年电量未读条新消息"
    private val HEX = "0123456789abcdef".toCharArray()

    fun extract(surface: ObservedSurface): SurfaceSkeleton {
        val candidates = surface.nodes.asSequence()
            .filter { !it.sensitive }
            .mapNotNull { node ->
                val label = primaryLabel(node)
                if (label != null && (isAdOrSkip(label) || isDynamicLabel(label))) {
                    null
                } else {
                    val staticLabel = label?.let { sanitizeLabel(it) }.orEmpty()
                    node to staticLabel
                }
            }
            .toList()
        val interactive = candidates.filter { (node, _) -> isInteractive(node) }
        val staticLabeled = candidates.filter { (node, label) -> !isInteractive(node) && label.isNotEmpty() }
        val selected = (interactive + staticLabeled).take(MAX_CORE_NODES)

        val width = surface.viewportWidthPx.takeIf { it > 0 }
            ?: surface.nodes.maxOfOrNull { it.bounds.right }?.coerceAtLeast(1) ?: 1
        val height = surface.viewportHeightPx.takeIf { it > 0 }
            ?: surface.nodes.maxOfOrNull { it.bounds.bottom }?.coerceAtLeast(1) ?: 1

        val tokens = selected.map { (node, label) -> tokenOf(node, label, width, height) }
            .distinct()
            .sorted()
        val fingerprint = sha256(tokens.joinToString("\n"))
        val gridDensity = selected.asSequence()
            .map { (node, _) -> bucketOf(node, width, height) }
            .distinct()
            .count()
            .coerceIn(0, GRID * GRID)
        val semanticAnchors = surface.nodes.asSequence()
            .filter { !it.sensitive && (it.clickable || it.editable) }
            .mapNotNull { semanticAnchorOf(it) }
            .distinct()
            .sorted()
            .toList()
        val semanticAnchorHash = if (semanticAnchors.isEmpty()) {
            ""
        } else {
            sha256Hex(semanticAnchors.joinToString("\n"), byteCount = SEMANTIC_ANCHOR_HASH_BYTES)
        }
        return SurfaceSkeleton(
            skeletonFingerprint = fingerprint,
            anchorTokens = tokens.toSet(),
            semanticAnchorHash = semanticAnchorHash,
            gridDensity = gridDensity,
        )
    }

    /**
     * Stable semantic identity of interactive nodes (labels normalized to lowercase with
     * dynamic numeric / hex / random-id suffixes stripped). Never derived from coordinates,
     * so two 5x5-identical layouts (e.g. product A vs product B) yield distinct hashes.
     */
    internal fun semanticAnchorOf(node: PrunedNode): String? {
        if (node.sensitive) return null
        if (!(node.clickable || node.editable)) return null
        val rawLabels = listOfNotNull(
            node.contentDescription?.trim()?.takeIf { it.isNotEmpty() },
            node.text?.trim()?.takeIf { it.isNotEmpty() },
        )
        for (raw in rawLabels) {
            if (isAdOrSkip(raw) || isDynamicLabel(raw)) continue
            val static = sanitizeLabel(raw)
            if (static.isEmpty()) continue
            val normalized = normalizeSemanticAnchor(static)
            if (normalized.isNotEmpty()) return normalized
        }
        return null
    }

    internal fun normalizeSemanticAnchor(raw: String): String {
        var text = Normalizer.normalize(raw, Normalizer.Form.NFKC)
            .replace(WHITESPACE, " ")
            .trim()
            .lowercase(Locale.ROOT)
        while (text.isNotEmpty()) {
            val stripped = text.replace(TRAILING_DYNAMIC_SUFFIX, "")
            if (stripped == text) break
            text = stripped.trim('-', '_', '#', ':', '/', '.', '|', ' ').trim()
        }
        return text.trim()
    }

    fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double = jaccard(a, b)

    private fun primaryLabel(node: PrunedNode): String? =
        node.text?.takeIf { it.isNotBlank() } ?: node.contentDescription?.takeIf { it.isNotBlank() }

    private fun isInteractive(node: PrunedNode): Boolean =
        node.clickable || node.editable || node.scrollable

    private fun tokenOf(node: PrunedNode, label: String, width: Int, height: Int): String {
        val role = roleOf(node)
        val flags = buildString {
            if (node.clickable) append('c')
            if (node.editable) append('e')
            if (node.scrollable) append('s')
            if (isEmpty()) append('-')
        }
        val (bucketX, bucketY) = bucketOf(node, width, height)
        return "$role|$flags|$bucketX|$bucketY|$label"
    }

    internal fun bucketOf(node: PrunedNode, width: Int, height: Int): Pair<Int, Int> {
        val cx = (node.bounds.left + node.bounds.right) / 2
        val cy = (node.bounds.top + node.bounds.bottom) / 2
        val bucketX = ((cx.toLong() * GRID) / width.toLong().coerceAtLeast(1L)).toInt().coerceIn(0, GRID - 1)
        val bucketY = ((cy.toLong() * GRID) / height.toLong().coerceAtLeast(1L)).toInt().coerceIn(0, GRID - 1)
        return bucketX to bucketY
    }

    private fun roleOf(node: PrunedNode): String {
        val raw = node.semanticRole?.trim()?.takeIf { it.isNotEmpty() }
            ?: node.className?.substringAfterLast('.')?.trim()?.takeIf { it.isNotEmpty() }
            ?: "node"
        val normalized = raw.lowercase(Locale.ROOT).replace(ROLE_SANITIZER, "_").trim('_')
        return normalized.take(32).ifEmpty { "node" }
    }

    private fun isAdOrSkip(label: String): Boolean = AD_OR_SKIP.containsMatchIn(label)

    internal fun isDynamicLabel(label: String): Boolean {
        val text = Normalizer.normalize(label, Normalizer.Form.NFKC)
            .replace(WHITESPACE, " ").trim()
        if (text.isEmpty()) return false
        if (DYNAMIC_PATTERNS.any { it.matches(text) }) return true
        return text.any(Char::isDigit) && text.all { ch ->
            ch.isDigit() || ch.isWhitespace() || ch in DYNAMIC_CHARS
        }
    }

    private fun sanitizeLabel(raw: String): String =
        PathwayAnchorSignature.sanitizeStaticLabel(raw)
            ?.take(MAX_LABEL_CHARS)
            ?.replace(WHITESPACE, " ")
            ?.trim()
            .orEmpty()

    private fun sha256(text: String): String = sha256Hex(text, byteCount = 32)

    internal fun sha256Hex(text: String, byteCount: Int = 32): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val bytes = byteCount.coerceIn(1, digest.size)
        val out = CharArray(bytes * 2)
        for (index in 0 until bytes) {
            val value = digest[index].toInt() and 0xFF
            out[index * 2] = HEX[value ushr 4]
            out[index * 2 + 1] = HEX[value and 0x0F]
        }
        return String(out)
    }
}