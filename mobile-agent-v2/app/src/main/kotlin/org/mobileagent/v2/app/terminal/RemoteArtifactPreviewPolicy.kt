package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.util.Locale

internal enum class ArtifactPreviewKind(val labelZh: String) {
    MARKDOWN("Markdown 文档"),
    DIFF("代码 Diff"),
    SVG_GRAPHIC("SVG 图卡"),
    TEXT_LOG("纯文本 / 配置"),
    METADATA_ONLY("仅元数据"),
}

internal data class RemoteArtifactPreviewModel(
    val displayPath: String,
    val kind: ArtifactPreviewKind,
    val sizeLabel: String,
    val shortSha256: String,
    val previewText: String?,
    val truncated: Boolean,
    val redacted: Boolean,
    val blockedReason: String?,
)

/**
 * Pure policy transforming remote node delivery artifacts (Markdown, Diff, sanitized SVG, logs)
 * into bounded, Gate-1 checked and secret-redacted preview models.
 */
internal object RemoteArtifactPreviewPolicy {
    const val MAX_PREVIEW_CHARS = 4_000
    private val UNSAFE_SVG_PATTERN = Regex(
        """<\s*script\b|javascript:|on[a-z]+\s*=|<\s*foreignObject\b""",
        RegexOption.IGNORE_CASE,
    )
    private val URL_PATTERN = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)
    private const val ALLOWED_SVG_NS = "http://www.w3.org/2000/svg"

    private val privateField = Regex("""(?i)\b(?:api[_-]?key|shared[_-]?key|authorization|base[_-]?url)\b""")

    fun safeText(text: String): String = text.lineSequence().joinToString("\n") { line ->
        if (privateField.containsMatchIn(line)) "[已隐藏]" else URL_PATTERN.replace(VariantSecretGuard.redact(line)) {
            if (it.value == ALLOWED_SVG_NS) it.value else "[链接已隐藏]"
        }
    }

    fun inferKind(path: String): ArtifactPreviewKind {
        val lower = path.trim().lowercase(Locale.ROOT)
        return when {
            lower.endsWith(".md") || lower.endsWith(".markdown") -> ArtifactPreviewKind.MARKDOWN
            lower.endsWith(".diff") || lower.endsWith(".patch") -> ArtifactPreviewKind.DIFF
            lower.endsWith(".svg") -> ArtifactPreviewKind.SVG_GRAPHIC
            lower.endsWith(".txt") || lower.endsWith(".log") || lower.endsWith(".json") ||
                lower.endsWith(".yml") || lower.endsWith(".yaml") || lower.endsWith(".kt") ||
                lower.endsWith(".rs") || lower.endsWith(".py") -> ArtifactPreviewKind.TEXT_LOG
            else -> ArtifactPreviewKind.METADATA_ONLY
        }
    }

    fun format(
        relativePath: String,
        sizeBytes: Long = 0L,
        sha256: String? = null,
        rawContent: String? = null,
        bearerToken: String? = null,
    ): RemoteArtifactPreviewModel {
        val safePath = safeText(relativePath).trim().ifEmpty { "未命名文件" }.take(256)
        val inferred = inferKind(safePath)
        val sizeLabel = formatBytes(sizeBytes)
        val shortSha = sha256?.trim()?.takeIf { it.matches(Regex("[0-9a-fA-F]{12,64}")) }?.take(12) ?: "--"

        if (rawContent == null || inferred == ArtifactPreviewKind.METADATA_ONLY) {
            return RemoteArtifactPreviewModel(
                displayPath = safePath,
                kind = if (rawContent == null) inferred else ArtifactPreviewKind.METADATA_ONLY,
                sizeLabel = sizeLabel,
                shortSha256 = shortSha,
                previewText = null,
                truncated = false,
                redacted = false,
                blockedReason = null,
            )
        }

        if (Gate1TaintScanner.containsTaint(rawContent)) {
            return RemoteArtifactPreviewModel(
                displayPath = safePath,
                kind = ArtifactPreviewKind.METADATA_ONLY,
                sizeLabel = sizeLabel,
                shortSha256 = shortSha,
                previewText = null,
                truncated = false,
                redacted = true,
                blockedReason = "内容触发 Gate 1 提示注入拦截，仅展示元数据。",
            )
        }

        if (inferred == ArtifactPreviewKind.SVG_GRAPHIC) {
            val hasUnsafeMarkup = UNSAFE_SVG_PATTERN.containsMatchIn(rawContent)
            val hasDisallowedUrl = URL_PATTERN.findAll(rawContent).any { match ->
                !match.value.equals(ALLOWED_SVG_NS, ignoreCase = true)
            }
            if (hasUnsafeMarkup || hasDisallowedUrl) {
                return RemoteArtifactPreviewModel(
                    displayPath = safePath,
                    kind = ArtifactPreviewKind.METADATA_ONLY,
                    sizeLabel = sizeLabel,
                    shortSha256 = shortSha,
                    previewText = null,
                    truncated = false,
                    redacted = true,
                    blockedReason = "SVG 包含脚本、事件属性或外部链接，已降级为仅元数据预览。",
                )
            }
        }

        var sanitized = safeText(rawContent)
        val token = bearerToken?.trim()?.takeIf { it.isNotEmpty() }
        if (token != null && token in sanitized) {
            sanitized = sanitized.replace(token, "[REDACTED]")
        }
        val wasRedacted = sanitized != rawContent || containsRemoteSecret(rawContent, bearerToken)
        if (containsRemoteSecret(sanitized, bearerToken)) {
            sanitized = sanitized.replace(Regex("""(?i)\b(?:authorization|shared[-_ ]key)\s*[:=]\s*\S+"""), "[REDACTED]")
        }
        val isTruncated = sanitized.length > MAX_PREVIEW_CHARS
        val clipped = if (isTruncated) sanitized.take(MAX_PREVIEW_CHARS) else sanitized
        return RemoteArtifactPreviewModel(
            displayPath = safePath,
            kind = inferred,
            sizeLabel = sizeLabel,
            shortSha256 = shortSha,
            previewText = clipped,
            truncated = isTruncated,
            redacted = wasRedacted,
            blockedReason = null,
        )
    }

    fun formatDeliveryEntry(
        entry: DeliveryFileEntry,
        rawContent: String? = entry.previewText,
        sha256: String? = entry.sha256,
        sizeBytes: Long = entry.sizeBytes ?: 0L,
        bearerToken: String? = null,
    ): RemoteArtifactPreviewModel = format(
        relativePath = entry.relativePath,
        sizeBytes = sizeBytes,
        sha256 = sha256,
        rawContent = rawContent,
        bearerToken = bearerToken,
    ).let { model ->
        val blocked = entry.previewBlocked || (model.kind == ArtifactPreviewKind.SVG_GRAPHIC &&
            (entry.previewTruncated || model.truncated || entry.previewRedacted || model.redacted))
        model.copy(
            kind = if (blocked) ArtifactPreviewKind.METADATA_ONLY else model.kind,
            sizeLabel = if (entry.sizeBytes == null && sizeBytes == 0L) "大小未知" else model.sizeLabel,
            previewText = model.previewText.takeUnless { blocked },
            blockedReason = if (blocked) "内容受限或图形不完整，仅展示元数据。" else model.blockedReason,
            redacted = model.redacted || entry.previewRedacted || model.displayPath != entry.relativePath,
            truncated = model.truncated || entry.previewTruncated,
        )
    }

    private fun formatBytes(sizeBytes: Long): String {
        val safe = sizeBytes.coerceAtLeast(0L)
        return when {
            safe < 1_024L -> "${safe} B"
            safe < 1_024L * 1_024L -> String.format(Locale.ROOT, "%.1f KB", safe / 1024.0)
            else -> String.format(Locale.ROOT, "%.1f MB", safe / (1024.0 * 1024.0))
        }
    }
}
