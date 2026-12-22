package org.mobileagent.v2.app.screen

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.graphics.Rect
import android.os.Build
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.chat.ChatAttachmentCodec
import java.io.ByteArrayOutputStream
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.roundToInt

enum class AnalysisTrack { JSX_ONLY, MULTIMODAL }

enum class ScreenCaptureMode { AUTO, VISUAL }

data class ScreenBounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val area: Long get() = width.toLong() * height.toLong()

    fun clampedTo(viewportWidthPx: Int, viewportHeightPx: Int): ScreenBounds {
        val l = left.coerceIn(0, viewportWidthPx)
        val r = if (right <= left) l else right.coerceIn(l, viewportWidthPx)
        val t = top.coerceIn(0, viewportHeightPx)
        val b = if (bottom <= top) t else bottom.coerceIn(t, viewportHeightPx)
        return ScreenBounds(l, t, r, b)
    }
}

data class ScreenNode(
    val packageName: String? = null,
    val className: String? = null,
    val viewIdResourceName: String? = null,
    val text: String? = null,
    val contentDescription: String? = null,
    val hintText: String? = null,
    val visibleToUser: Boolean = true,
    val bounds: ScreenBounds = ScreenBounds(0, 0, 0, 0),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val password: Boolean = false,
    val enabled: Boolean = true,
    val selected: Boolean = false,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val scrollable: Boolean = false,
    val sensitiveData: Boolean = false,
    val children: List<ScreenNode> = emptyList(),
)

data class ScreenVisualStats(
    val totalVisibleNodes: Int,
    val meaningfulTextNodes: Int,
    val totalTextChars: Int,
    val visualWidgetCount: Int,
    val visualAreaRatio: Float,
    val hasLargeVisualSurface: Boolean,
)

data class ScreenRepresentation(
    val packageName: String,
    val pseudoJsx: String,
    val truncated: Boolean,
    val passwordRedactedCount: Int,
    val stats: ScreenVisualStats,
    val suggestedTrack: AnalysisTrack,
    val routingReason: String,
)

sealed interface ScreenshotOutcome {
    data class Captured(
        val jpegBytes: ByteArray,
        val widthPx: Int,
        val heightPx: Int,
    ) : ScreenshotOutcome

    data class SecureWindowBlocked(
        val userMessage: String = ScreenRepresentationEngine.SECURE_WINDOW_MESSAGE,
    ) : ScreenshotOutcome

    data class Unavailable(
        val reason: String,
        val userMessage: String,
    ) : ScreenshotOutcome
}

/**
 * Pure-Kotlin screen abstraction engine:
 * 1) Converts a read-only accessibility tree into compact pseudo-JSX capped around 4,000 chars.
 * 2) Strips own package windows, invisible branches, and sensitive/password values.
 * 3) Estimates visual dominance to route structured pages to text-only JSX and visual/sparse pages to multimodal.
 */
object ScreenRepresentationEngine {
    const val DEFAULT_MAX_JSX_CHARS = 4_000
    const val REDACTED_PLACEHOLDER = "[REDACTED]"
    const val SECURE_WINDOW_MESSAGE = "当前页面受隐私保护，已跳过画面采集"
    const val MAX_SCREENSHOT_LONG_EDGE_PX = 1_200
    const val DEFAULT_JPEG_QUALITY = 78
    val DEFAULT_OWN_PACKAGES: Set<String> = setOf(BuildConfig.APPLICATION_ID)

    private const val GRID_COLS = 16
    private const val GRID_ROWS = 32
    private const val TRUNCATION_TAIL = "\n<!-- truncated -->\n</Screen>"
    private const val ERROR_SECURE_WINDOW = 3
    private const val ERROR_INTERVAL_TOO_SHORT = 4

    private val COLLAPSIBLE_CONTAINER_SIMPLE_NAMES = setOf(
        "FrameLayout",
        "LinearLayout",
        "RelativeLayout",
        "ConstraintLayout",
        "ViewGroup",
        "View",
        "ComposeView",
        "AndroidComposeView",
        "CoordinatorLayout",
    )

    private val VISUAL_WIDGET_MARKERS = listOf(
        "ImageView",
        "ImageButton",
        "WebView",
        "SurfaceView",
        "TextureView",
        "GLSurfaceView",
        "VideoView",
        "PlayerView",
        "MapView",
        "DraweeView",
    )

    private val SENSITIVE_FIELD_HINT_REGEX = Regex(
        "(?:password|passwd|pwd|passcode|pin|cvv|cvc|secret|api[_-]?key|shared[_-]?key|token|" +
            "密码|口令|验证码|安全码|交易密码|支付密码)",
        RegexOption.IGNORE_CASE,
    )

    private val WHITESPACE_REGEX = Regex("\\s+")

    fun buildRepresentation(
        root: ScreenNode?,
        packageName: String? = root?.packageName,
        viewportWidthPx: Int = 1080,
        viewportHeightPx: Int = 2340,
        ownPackages: Set<String> = DEFAULT_OWN_PACKAGES,
        maxChars: Int = DEFAULT_MAX_JSX_CHARS,
        captureMode: ScreenCaptureMode = ScreenCaptureMode.AUTO,
    ): ScreenRepresentation {
        require(viewportWidthPx > 0 && viewportHeightPx > 0) { "viewport must be positive" }
        require(maxChars >= 128) { "maxChars must be at least 128" }

        val effectiveOwnPackages = ownPackages + DEFAULT_OWN_PACKAGES
        val resolvedPackage = packageName?.takeIf { it.isNotBlank() && it !in effectiveOwnPackages }
            ?: root?.packageName?.takeIf { it.isNotBlank() && it !in effectiveOwnPackages }
            ?: "unknown"

        val grid = BooleanArray(GRID_COLS * GRID_ROWS)
        var totalVisibleNodes = 0
        var meaningfulTextNodes = 0
        var totalTextChars = 0
        var visualWidgetCount = 0
        var hasLargeVisualSurface = false
        var passwordRedactedCount = 0
        val viewportArea = viewportWidthPx.toLong() * viewportHeightPx.toLong()

        fun isSensitiveInput(node: ScreenNode): Boolean {
            if (node.password || node.sensitiveData) return true
            if (!node.editable) return false
            return sequenceOf(node.viewIdResourceName, node.hintText, node.contentDescription)
                .filterNotNull()
                .any { SENSITIVE_FIELD_HINT_REGEX.containsMatchIn(it) }
        }

        fun markVisualCoverage(bounds: ScreenBounds) {
            if (bounds.width <= 0 || bounds.height <= 0) return
            val cStart = ((bounds.left.toFloat() / viewportWidthPx) * GRID_COLS).toInt().coerceIn(0, GRID_COLS - 1)
            val cEnd = (((bounds.right.toFloat() - 0.01f) / viewportWidthPx) * GRID_COLS).toInt().coerceIn(cStart, GRID_COLS - 1)
            val rStart = ((bounds.top.toFloat() / viewportHeightPx) * GRID_ROWS).toInt().coerceIn(0, GRID_ROWS - 1)
            val rEnd = (((bounds.bottom.toFloat() - 0.01f) / viewportHeightPx) * GRID_ROWS).toInt().coerceIn(rStart, GRID_ROWS - 1)
            for (r in rStart..rEnd) {
                val rowOffset = r * GRID_COLS
                for (c in cStart..cEnd) {
                    grid[rowOffset + c] = true
                }
            }
        }

        fun normalizeLabel(raw: String?): String? =
            raw?.let { WHITESPACE_REGEX.replace(it, " ").trim() }?.takeIf { it.isNotEmpty() }

        data class CompactNode(
            val tag: String,
            val attrs: List<Pair<String, String>>,
            val textContent: String?,
            val children: List<CompactNode>,
        )

        fun collect(node: ScreenNode, isRoot: Boolean): List<CompactNode> {
            val nodePkg = node.packageName?.takeIf { it.isNotBlank() }
            if (nodePkg != null && nodePkg in effectiveOwnPackages) return emptyList()
            if (!node.visibleToUser && !isRoot) return emptyList()

            val clamped = node.bounds.clampedTo(viewportWidthPx, viewportHeightPx)
            val hasArea = clamped.width > 0 && clamped.height > 0
            val sensitive = isSensitiveInput(node)

            val childCompacts = node.children.flatMap { collect(it, isRoot = false) }
            if (!isRoot && !hasArea && childCompacts.isEmpty() && !sensitive) return emptyList()

            val rawText = if (sensitive) REDACTED_PLACEHOLDER else normalizeLabel(node.text)
            val rawDesc = if (sensitive) null else normalizeLabel(node.contentDescription)
            val rawHint = if (sensitive) null else normalizeLabel(node.hintText)
            val primaryLabel = rawText ?: rawDesc ?: rawHint

            if (sensitive) {
                passwordRedactedCount++
            }
            if (hasArea) {
                totalVisibleNodes++
                val textForStats = if (sensitive) null else (rawText ?: rawDesc)
                if (!textForStats.isNullOrBlank()) {
                    meaningfulTextNodes++
                    totalTextChars += textForStats.length
                }
            }

            val simpleClass = node.className?.substringAfterLast('.')?.takeIf { it.isNotBlank() }.orEmpty()
            val isVisualWidget = simpleClass.isNotEmpty() &&
                VISUAL_WIDGET_MARKERS.any { simpleClass.contains(it, ignoreCase = true) }
            if (isVisualWidget && hasArea) {
                visualWidgetCount++
                markVisualCoverage(clamped)
                val ratio = clamped.area.toFloat() / viewportArea.toFloat()
                if (ratio >= 0.22f || (simpleClass.contains("WebView", true) && ratio >= 0.15f)) {
                    hasLargeVisualSurface = true
                }
            }

            val hasInteractiveOrState = node.clickable ||
                node.editable ||
                node.scrollable ||
                node.checkable ||
                node.checked ||
                node.selected ||
                !node.enabled ||
                sensitive

            val collapsible = !isRoot &&
                primaryLabel == null &&
                !hasInteractiveOrState &&
                !isVisualWidget &&
                (simpleClass.isEmpty() || simpleClass in COLLAPSIBLE_CONTAINER_SIMPLE_NAMES)

            if (collapsible) {
                return childCompacts
            }

            val tag = resolveTag(simpleClass, node, primaryLabel, childCompacts.isNotEmpty(), sensitive)
            val attrs = buildList {
                if (!node.enabled) add("enabled" to "false")
                if (node.scrollable) add("scrollable" to "true")
                if (node.selected) add("selected" to "true")
                if (node.checkable || node.checked) add("checked" to node.checked.toString())
                if (node.editable) add("editable" to "true")
                if (sensitive) add("sensitive" to "true")
                if (node.clickable && tag != "Button" && tag != "Tab" && tag != "Toggle") {
                    add("clickable" to "true")
                }
                if (rawDesc != null && rawText != null && rawDesc != rawText && !sensitive) {
                    add("desc" to rawDesc.take(64))
                }
                if (rawHint != null && rawText == null && rawDesc == null && !sensitive) {
                    add("hint" to rawHint.take(48))
                }
            }
            val leafText = if (childCompacts.isEmpty()) {
                primaryLabel?.take(120)
            } else {
                // Keep container label as text attribute if it also wraps child nodes.
                null
            }
            val finalAttrs = if (childCompacts.isNotEmpty() && primaryLabel != null) {
                attrs + ("label" to primaryLabel.take(80))
            } else {
                attrs
            }

            return listOf(CompactNode(tag, finalAttrs, leafText, childCompacts))
        }

        val compactRoots = if (root != null) collect(root, isRoot = true) else emptyList()
        val coveredCells = grid.count { it }
        val visualRatio = (coveredCells.toFloat() / (GRID_COLS * GRID_ROWS).toFloat()).coerceIn(0f, 1f)
        val stats = ScreenVisualStats(
            totalVisibleNodes = totalVisibleNodes,
            meaningfulTextNodes = meaningfulTextNodes,
            totalTextChars = totalTextChars,
            visualWidgetCount = visualWidgetCount,
            visualAreaRatio = visualRatio,
            hasLargeVisualSurface = hasLargeVisualSurface,
        )

        val (track, reason) = decideTrack(stats, captureMode)
        val sb = StringBuilder()
        sb.append("<Screen app=\"").append(escapeAttr(resolvedPackage)).append("\">")

        var truncated = false
        val budget = maxChars - TRUNCATION_TAIL.length
        fun appendIndented(node: CompactNode, depth: Int) {
            if (truncated) return
            val indent = "  ".repeat(depth.coerceAtMost(8))
            val openTag = buildString {
                append('\n').append(indent).append('<').append(node.tag)
                for ((k, v) in node.attrs) {
                    append(' ').append(k).append("=\"").append(escapeAttr(v)).append('"')
                }
            }
            if (node.children.isEmpty() && node.textContent == null) {
                val line = "$openTag />"
                if (sb.length + line.length > budget) {
                    truncated = true
                    return
                }
                sb.append(line)
                return
            }
            if (node.children.isEmpty() && node.textContent != null) {
                val line = "$openTag>${escapeText(node.textContent)}</${node.tag}>"
                if (sb.length + line.length > budget) {
                    truncated = true
                    return
                }
                sb.append(line)
                return
            }
            val header = "$openTag>"
            val closeTag = "\n$indent</${node.tag}>"
            if (sb.length + header.length + closeTag.length > budget) {
                truncated = true
                return
            }
            sb.append(header)
            for (child in node.children) {
                if (truncated) break
                appendIndented(child, depth + 1)
            }
            if (sb.length + closeTag.length <= maxChars - "</Screen>".length) {
                sb.append(closeTag)
            } else {
                truncated = true
            }
        }

        val topNodes = if (compactRoots.size == 1 && compactRoots[0].tag == "Screen") {
            compactRoots[0].children
        } else {
            compactRoots
        }
        for (child in topNodes) {
            if (truncated) break
            appendIndented(child, 1)
        }
        if (truncated) {
            if (sb.length + TRUNCATION_TAIL.length <= maxChars) {
                sb.append(TRUNCATION_TAIL)
            } else {
                val cut = (maxChars - TRUNCATION_TAIL.length).coerceAtLeast(0)
                sb.setLength(cut)
                sb.append(TRUNCATION_TAIL)
            }
        } else {
            if (sb.length > 0 && sb.contains('\n')) sb.append('\n')
            sb.append("</Screen>")
        }

        return ScreenRepresentation(
            packageName = resolvedPackage,
            pseudoJsx = sb.toString(),
            truncated = truncated,
            passwordRedactedCount = passwordRedactedCount,
            stats = stats,
            suggestedTrack = track,
            routingReason = reason,
        )
    }

    fun decideTrack(stats: ScreenVisualStats, captureMode: ScreenCaptureMode): Pair<AnalysisTrack, String> {
        if (captureMode == ScreenCaptureMode.VISUAL) {
            return AnalysisTrack.MULTIMODAL to "user_visual_mode"
        }
        if (stats.meaningfulTextNodes <= 4 && stats.totalTextChars <= 40) {
            return AnalysisTrack.MULTIMODAL to "sparse_text"
        }
        if (stats.hasLargeVisualSurface && (stats.visualAreaRatio >= 0.35f || stats.meaningfulTextNodes <= 8)) {
            return AnalysisTrack.MULTIMODAL to "large_visual_surface"
        }
        if (stats.visualAreaRatio >= 0.35f && stats.meaningfulTextNodes < 12) {
            return AnalysisTrack.MULTIMODAL to "high_visual_ratio"
        }
        return AnalysisTrack.JSX_ONLY to "structured_text"
    }

    fun mapScreenshotErrorCode(errorCode: Int): ScreenshotOutcome = when (errorCode) {
        ERROR_SECURE_WINDOW -> ScreenshotOutcome.SecureWindowBlocked(SECURE_WINDOW_MESSAGE)
        ERROR_INTERVAL_TOO_SHORT -> ScreenshotOutcome.Unavailable(
            reason = "interval_too_short",
            userMessage = "截屏过于频繁，已仅用界面文本分析",
        )
        else -> ScreenshotOutcome.Unavailable(
            reason = "error_code_$errorCode",
            userMessage = "当前未能获取屏幕画面，已尝试界面文本分析",
        )
    }

    fun computeScreenshotSize(
        widthPx: Int,
        heightPx: Int,
        maxLongEdgePx: Int = MAX_SCREENSHOT_LONG_EDGE_PX,
    ): Pair<Int, Int> {
        val scaled = ChatAttachmentCodec.scaledImageSize(widthPx, heightPx, maxLongEdgePx)
        return scaled.width to scaled.height
    }

    private fun resolveTag(
        simpleClass: String,
        node: ScreenNode,
        primaryLabel: String?,
        hasChildren: Boolean,
        sensitive: Boolean,
    ): String {
        if (node.editable || sensitive || simpleClass.endsWith("EditText") || simpleClass.endsWith("AutoCompleteTextView")) {
            return "Input"
        }
        if (node.checkable || simpleClass.endsWith("CheckBox") || simpleClass.endsWith("Switch") ||
            simpleClass.endsWith("ToggleButton") || simpleClass.endsWith("RadioButton")
        ) {
            return "Toggle"
        }
        if (simpleClass.contains("WebView", ignoreCase = true)) return "WebView"
        if (simpleClass.contains("SurfaceView", ignoreCase = true) ||
            simpleClass.contains("TextureView", ignoreCase = true) ||
            simpleClass.contains("VideoView", ignoreCase = true) ||
            simpleClass.contains("PlayerView", ignoreCase = true) ||
            simpleClass.contains("MapView", ignoreCase = true)
        ) {
            return "Canvas"
        }
        if (simpleClass.contains("ImageView", ignoreCase = true) ||
            simpleClass.contains("ImageButton", ignoreCase = true) ||
            simpleClass.contains("DraweeView", ignoreCase = true)
        ) {
            return if (node.clickable && primaryLabel != null) "Button" else "Image"
        }
        if (simpleClass.contains("Tab", ignoreCase = true) || (node.selected && node.clickable)) return "Tab"
        if (node.scrollable || simpleClass.endsWith("RecyclerView") || simpleClass.endsWith("ListView") ||
            simpleClass.endsWith("ScrollView") || simpleClass.endsWith("HorizontalScrollView") ||
            simpleClass.endsWith("NestedScrollView") || simpleClass.startsWith("ViewPager")
        ) {
            return "List"
        }
        if (simpleClass.endsWith("Button") || (node.clickable && !hasChildren && primaryLabel != null)) {
            return "Button"
        }
        if (hasChildren && (node.clickable || simpleClass.contains("Card", ignoreCase = true))) {
            return "Card"
        }
        if (!hasChildren && primaryLabel != null) return "Text"
        return if (hasChildren) "Box" else "Text"
    }

    private fun escapeAttr(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\n', '\r', '\t' -> append(' ')
                else -> if (!ch.isISOControl()) append(ch)
            }
        }
    }

    private fun escapeText(raw: String): String = buildString(raw.length) {
        for (ch in raw) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '\n', '\r', '\t' -> append(' ')
                else -> if (!ch.isISOControl()) append(ch)
            }
        }
    }
}

/**
 * Strictly read-only Android bridge over AccessibilityService.
 * Never performs gestures, never focuses or switches away from the foreground app,
 * never reads plaintext from password nodes, and never writes screenshots to disk.
 */
object AndroidScreenCaptureBridge {
    private const val MAX_CAPTURE_NODES = 2_048
    private const val MAX_CAPTURE_DEPTH = 32
    private const val TREE_BUDGET_MS = 500L
    private const val MIN_JPEG_QUALITY = 60

    fun captureRepresentation(
        service: AccessibilityService,
        captureMode: ScreenCaptureMode = ScreenCaptureMode.AUTO,
        ownPackages: Set<String> = setOf(BuildConfig.APPLICATION_ID, service.packageName),
    ): ScreenRepresentation? {
        val root = selectForegroundApplicationRoot(service, ownPackages) ?: return null
        val pkg = root.packageName?.toString()?.takeIf { it.isNotBlank() && it !in ownPackages } ?: return null
        val (viewportW, viewportH) = readViewportSize(service)
        val rootNode = readNodeTree(root, ownPackages, viewportW, viewportH) ?: return null
        return ScreenRepresentationEngine.buildRepresentation(
            root = rootNode,
            packageName = pkg,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            ownPackages = ownPackages,
            captureMode = captureMode,
        )
    }

    fun captureSilentScreenshot(
        service: AccessibilityService,
        executor: Executor,
        maxLongEdgePx: Int = ScreenRepresentationEngine.MAX_SCREENSHOT_LONG_EDGE_PX,
        jpegQuality: Int = ScreenRepresentationEngine.DEFAULT_JPEG_QUALITY,
        timeoutMs: Long = 3_000L,
    ): ScreenshotOutcome {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return ScreenshotOutcome.Unavailable(
                reason = "api_below_30",
                userMessage = "当前系统版本不支持静默截屏，已尝试界面文本分析",
            )
        }
        val future = CompletableFuture<ScreenshotOutcome>()
        val callback = object : AccessibilityService.TakeScreenshotCallback {
            override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                future.complete(encodeScreenshotInMemory(screenshot, maxLongEdgePx, jpegQuality))
            }

            override fun onFailure(errorCode: Int) {
                future.complete(ScreenRepresentationEngine.mapScreenshotErrorCode(errorCode))
            }
        }
        return try {
            service.takeScreenshot(Display.DEFAULT_DISPLAY, executor, callback)
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
            ScreenshotOutcome.Unavailable("timeout", "截屏超时，已尝试界面文本分析")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            ScreenshotOutcome.Unavailable("interrupted", "画面采集已取消")
        } catch (_: RuntimeException) {
            ScreenshotOutcome.Unavailable("runtime_exception", "截屏不可用，已尝试界面文本分析")
        }
    }

    private fun encodeScreenshotInMemory(
        screenshot: AccessibilityService.ScreenshotResult,
        maxLongEdgePx: Int,
        jpegQuality: Int,
    ): ScreenshotOutcome {
        val buffer = screenshot.hardwareBuffer
        var hardwareBitmap: Bitmap? = null
        var softwareBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null
        try {
            val colorSpace: ColorSpace = screenshot.colorSpace ?: ColorSpace.get(ColorSpace.Named.SRGB)
            hardwareBitmap = Bitmap.wrapHardwareBuffer(buffer, colorSpace)
                ?: return ScreenshotOutcome.Unavailable("null_bitmap", "截屏解码失败，已尝试界面文本分析")
            softwareBitmap = hardwareBitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: return ScreenshotOutcome.Unavailable("copy_failed", "截屏转换失败，已尝试界面文本分析")
            val (targetW, targetH) = ScreenRepresentationEngine.computeScreenshotSize(
                softwareBitmap.width,
                softwareBitmap.height,
                maxLongEdgePx,
            )
            val bitmapForJpeg = if (targetW != softwareBitmap.width || targetH != softwareBitmap.height) {
                Bitmap.createScaledBitmap(softwareBitmap, targetW, targetH, true).also { scaledBitmap = it }
            } else {
                softwareBitmap
            }
            var quality = jpegQuality.coerceIn(MIN_JPEG_QUALITY, 90)
            var bytes = compressJpeg(bitmapForJpeg, quality)
            if (bytes.size > ChatAttachmentCodec.MAX_JPEG_BYTES && quality > MIN_JPEG_QUALITY) {
                quality = MIN_JPEG_QUALITY
                bytes = compressJpeg(bitmapForJpeg, quality)
            }
            if (bytes.isEmpty() || bytes.size > ChatAttachmentCodec.MAX_JPEG_BYTES) {
                return ScreenshotOutcome.Unavailable("jpeg_too_large", "画面体积过大，已尝试界面文本分析")
            }
            return ScreenshotOutcome.Captured(bytes, bitmapForJpeg.width, bitmapForJpeg.height)
        } catch (_: Throwable) {
            return ScreenshotOutcome.Unavailable("encode_failed", "画面处理失败，已尝试界面文本分析")
        } finally {
            scaledBitmap?.takeIf { !it.isRecycled }?.recycle()
            softwareBitmap?.takeIf { !it.isRecycled }?.recycle()
            hardwareBitmap?.takeIf { !it.isRecycled }?.recycle()
            runCatching { buffer.close() }
        }
    }

    private fun compressJpeg(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    private fun selectForegroundApplicationRoot(
        service: AccessibilityService,
        ownPackages: Set<String>,
    ): AccessibilityNodeInfo? {
        val active = runCatching { service.rootInActiveWindow }.getOrNull()
        if (active != null) {
            val pkg = runCatching { active.packageName?.toString() }.getOrNull()
            val windowType = runCatching { active.window?.type }.getOrNull()
            if (windowType != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY &&
                pkg != null && pkg !in ownPackages
            ) {
                return active
            }
        }
        val windows = runCatching { service.windows }.getOrNull().orEmpty()
            .asSequence()
            .filter { it.type == AccessibilityWindowInfo.TYPE_APPLICATION }
            .sortedByDescending { it.layer }
            .toList()
        val focusedCandidate = windows.filter { it.isActive || it.isFocused }
            .firstNotNullOfOrNull { win ->
                runCatching { win.root }.getOrNull()?.takeIf {
                    val pkg = it.packageName?.toString()
                    pkg != null && pkg !in ownPackages
                }
            }
        if (focusedCandidate != null) return focusedCandidate
        return windows.firstNotNullOfOrNull { win ->
            runCatching { win.root }.getOrNull()?.takeIf {
                val pkg = it.packageName?.toString()
                pkg != null && pkg !in ownPackages
            }
        }
    }

    private fun readViewportSize(service: AccessibilityService): Pair<Int, Int> {
        val wm = service.getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            return bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        }
        val dm = DisplayMetrics()
        @Suppress("DEPRECATION")
        wm.defaultDisplay.getMetrics(dm)
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun readNodeTree(
        root: AccessibilityNodeInfo,
        ownPackages: Set<String>,
        viewportW: Int,
        viewportH: Int,
    ): ScreenNode? {
        val visited = Collections.newSetFromMap(IdentityHashMap<AccessibilityNodeInfo, Boolean>())
        val deadline = SystemClock.elapsedRealtime() + TREE_BUDGET_MS
        var count = 0

        fun build(info: AccessibilityNodeInfo, depth: Int): ScreenNode? {
            if (depth > MAX_CAPTURE_DEPTH || count >= MAX_CAPTURE_NODES || SystemClock.elapsedRealtime() >= deadline) {
                return null
            }
            if (!visited.add(info)) return null
            count++

            val pkg = runCatching { info.packageName?.toString() }.getOrNull()
            if (pkg != null && pkg in ownPackages) return null

            val isPassword = runCatching { info.isPassword }.getOrDefault(false)
            val isSensitive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                runCatching { info.isAccessibilityDataSensitive }.getOrDefault(false)
            } else {
                false
            }
            val rect = Rect()
            runCatching { info.getBoundsInScreen(rect) }
            val bounds = ScreenBounds(rect.left, rect.top, rect.right, rect.bottom).clampedTo(viewportW, viewportH)

            // Never extract text or contentDescription from password nodes.
            val text = if (isPassword || isSensitive) null else runCatching { info.text?.toString() }.getOrNull()
            val desc = if (isPassword || isSensitive) null else runCatching { info.contentDescription?.toString() }.getOrNull()
            val hint = runCatching { info.hintText?.toString() }.getOrNull()
            val resId = runCatching { info.viewIdResourceName }.getOrNull()
            val className = runCatching { info.className?.toString() }.getOrNull()
            val visible = runCatching { info.isVisibleToUser }.getOrDefault(true)
            val clickable = runCatching { info.isClickable }.getOrDefault(false)
            val editable = runCatching { info.isEditable }.getOrDefault(false)
            val enabled = runCatching { info.isEnabled }.getOrDefault(true)
            val selected = runCatching { info.isSelected }.getOrDefault(false)
            val checkable = runCatching { info.isCheckable }.getOrDefault(false)
            @Suppress("DEPRECATION")
            val checked = runCatching { info.isChecked }.getOrDefault(false)
            val scrollable = runCatching { info.isScrollable }.getOrDefault(false)

            val childCount = runCatching { info.childCount }.getOrDefault(0).coerceAtLeast(0)
            val children = if (depth < MAX_CAPTURE_DEPTH && count < MAX_CAPTURE_NODES) {
                buildList {
                    for (i in 0 until childCount) {
                        if (count >= MAX_CAPTURE_NODES || SystemClock.elapsedRealtime() >= deadline) break
                        val child = runCatching { info.getChild(i) }.getOrNull() ?: continue
                        build(child, depth + 1)?.let(::add)
                    }
                }
            } else {
                emptyList()
            }

            return ScreenNode(
                packageName = pkg,
                className = className,
                viewIdResourceName = resId,
                text = text,
                contentDescription = desc,
                hintText = hint,
                visibleToUser = visible,
                bounds = bounds,
                clickable = clickable,
                editable = editable,
                password = isPassword,
                enabled = enabled,
                selected = selected,
                checkable = checkable,
                checked = checked,
                scrollable = scrollable,
                sensitiveData = isSensitive,
                children = children,
            )
        }

        return build(root, 0)
    }
}
