package org.mobileagent.v2.app.chat

import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.SAXParserFactory
import kotlin.math.min
import kotlin.math.sqrt
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

/** Shared fence rules for streaming Markdown and graphic extraction. */
internal data class ChatCodeFence(val marker: Char, val length: Int, val language: String) {
    fun closes(line: String): Boolean {
        val trimmed = eligibleLine(line) ?: return false
        val count = trimmed.takeWhile { it == marker }.length
        return count >= length && trimmed.substring(count).all { it == ' ' || it == '\t' }
    }

    companion object {
        private fun eligibleLine(line: String): String? {
            val indent = line.takeWhile { it == ' ' }.length
            return if (indent <= 3) line.substring(indent) else null
        }

        fun open(line: String): ChatCodeFence? {
            val trimmed = eligibleLine(line) ?: return null
            val marker = trimmed.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
            val count = trimmed.takeWhile { it == marker }.length
            if (count < 3) return null
            val info = trimmed.substring(count).trim()
            if (marker == '`' && '`' in info) return null
            return ChatCodeFence(marker, count, info.take(24))
        }
    }
}

internal enum class GraphicKind { SVG, HTML }

internal enum class GraphicFailure(val message: String) {
    TOO_LARGE("图卡源码超过 64 KiB"),
    UNSAFE("包含外部资源或不安全的代码"),
    UNSUPPORTED("含有暂不支持的图形语法"),
    EMPTY("没有可显示的图形，请查看源码"),
    TIMEOUT("成图超时，已保留源码"),
    RENDER_ERROR("成图失败，已保留源码"),
    BUSY("成图请求过多，已保留源码"),
}

internal data class GraphicSize(val width: Int, val height: Int) {
    companion object {
        const val MAX_EDGE = 1_536
        const val MAX_PIXELS = 1_048_576
        const val MAX_COORDINATE = 1_000_000.0

        fun fit(width: Double, height: Double): GraphicSize? {
            if (!width.isFinite() || !height.isFinite() || width < 0.001 || height < 0.001 ||
                width > MAX_COORDINATE || height > MAX_COORDINATE
            ) return null
            val scale = min(1.0, min(MAX_EDGE / maxOf(width, height), sqrt(MAX_PIXELS / (width * height))))
            // Ceil would exceed the pixel budget near the limit. Keep subpixel dimensions drawable.
            return GraphicSize((width * scale).toInt().coerceAtLeast(1), (height * scale).toInt().coerceAtLeast(1))
        }
    }
}

internal sealed interface GraphicDrawing {
    val size: GraphicSize

    data class Svg(
        val viewportWidth: Double,
        val viewportHeight: Double,
        val root: SvgShape,
        override val size: GraphicSize,
    ) : GraphicDrawing

    data class Canvas(
        val width: Double,
        val height: Double,
        val commands: List<CanvasCommand>,
        override val size: GraphicSize,
    ) : GraphicDrawing
}

internal data class SvgShape(
    val name: String,
    val attributes: Map<String, String>,
    val text: String,
    val children: List<SvgShape>,
)

internal sealed interface GraphicValidation {
    data object OrdinaryCode : GraphicValidation
    data class Accepted(val drawing: GraphicDrawing) : GraphicValidation
    data class Rejected(val reason: GraphicFailure) : GraphicValidation
}

internal class InvalidGraphic(val reason: GraphicFailure) : IllegalArgumentException()

internal object ChatGraphicSource {
    const val MAX_SOURCE_BYTES = 64 * 1024
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private const val HTML_NS = "http://www.w3.org/1999/xhtml"
    private const val XML_NS = "http://www.w3.org/XML/1998/namespace"
    private const val XMLNS_NS = "http://www.w3.org/2000/xmlns/"
    private const val MAX_ELEMENTS = 512
    private const val MAX_DEPTH = 24
    private val visualTag = Regex("""<(?:svg|canvas)(?=[\s/>])""", RegexOption.IGNORE_CASE)
    private val htmlMarkup = Regex(
        """<!--[\s\S]*?(?:-->|\z)|<(script|style|textarea|title|pre|code)\b(?:"[^"]*+"|'[^']*+'|[^'"<>])*+>[\s\S]*?(?:</\1\s*>|\z)|<([a-z][\w:-]*)(?=[\s/>])(?:"[^"]*+"|'[^']*+'|[^'"<>])*+>""",
        RegexOption.IGNORE_CASE,
    )
    private val htmlDoctype = Regex("""^\s*<!doctype\s+html\s*>""", RegexOption.IGNORE_CASE)
    private val xmlDeclaration = Regex("""^\s*<\?xml\s+[^?]*\?>""")
    private val forbiddenDeclaration = Regex("""<!\s*(?:DOCTYPE|ENTITY)\b|<\?""", RegexOption.IGNORE_CASE)
    private val external = Regex(
        """(?i)(?:\b(?:https?|file|content|ftp|data|javascript|vbscript|blob|intent|wss?|about)\s*:|\burl\s*\(|@import\b)""",
    )
    private val dangerousTags = setOf(
        "a", "animate", "animatemotion", "animatetransform", "audio", "base", "embed", "foreignobject",
        "form", "frame", "frameset", "iframe", "image", "img", "input", "link", "object", "set", "source",
        "track", "use", "video",
    )
    private val svgTags = setOf("svg", "g", "rect", "circle", "ellipse", "line", "polyline", "polygon", "path", "text")
    private val svgMetadata = setOf("title", "desc")
    private val svgStyle = setOf(
        "color", "fill", "fill-opacity", "fill-rule", "stroke", "stroke-opacity", "stroke-width", "stroke-linecap",
        "stroke-linejoin", "opacity", "font-family", "font-size", "font-weight", "font-style", "text-anchor",
        "dominant-baseline", "display", "visibility",
    )
    private val geometry = mapOf(
        "svg" to setOf("width", "height", "viewBox", "preserveAspectRatio"),
        "g" to emptySet(),
        "rect" to setOf("x", "y", "width", "height", "rx", "ry"),
        "circle" to setOf("cx", "cy", "r"),
        "ellipse" to setOf("cx", "cy", "rx", "ry"),
        "line" to setOf("x1", "x2", "y1", "y2"),
        "polyline" to setOf("points"),
        "polygon" to setOf("points"),
        "path" to setOf("d"),
        "text" to setOf("x", "y", "dx", "dy"),
    )
    private val htmlContainers = setOf("html", "head", "body", "main", "section", "figure", "div", "span", "title", "meta", "style")
    private val plainScript = Regex("""<script\s*>([\s\S]*?)</script\s*>""", RegexOption.IGNORE_CASE)
    private val voidMeta = Regex("""(<meta(?=[\s/>])(?:"[^"]*+"|'[^']*+'|[^'"<>])*+)(?<!/)>""", RegexOption.IGNORE_CASE)

    fun kind(language: String, code: String, closed: Boolean): GraphicKind? {
        if (!closed) return null
        return when (language.substringBefore(' ').substringBefore('\t').lowercase()) {
            "svg" -> GraphicKind.SVG
            "html" -> GraphicKind.HTML.takeIf { visualTag.containsMatchIn(code) }
            else -> null
        }
    }

    fun validate(kind: GraphicKind, code: String): GraphicValidation {
        if (code.length > MAX_SOURCE_BYTES || code.toByteArray(Charsets.UTF_8).size > MAX_SOURCE_BYTES) {
            return GraphicValidation.Rejected(GraphicFailure.TOO_LARGE)
        }
        if (kind == GraphicKind.HTML && htmlMarkup.findAll(code).none { it.groupValues[2].lowercase() in setOf("svg", "canvas") }) {
            return GraphicValidation.OrdinaryCode
        }
        if (code.isBlank()) return GraphicValidation.Rejected(GraphicFailure.EMPTY)
        return try {
            val input = code.trim().removePrefix("\uFEFF")
            val withoutHeader = if (kind == GraphicKind.HTML) htmlDoctype.replaceFirst(input, "")
            else xmlDeclaration.replaceFirst(input, "")
            if (forbiddenDeclaration.containsMatchIn(withoutHeader)) unsafe()
            val xml = if (kind == GraphicKind.HTML) {
                // Only a plain inline script can provide Canvas commands. Escape it for the XML parser.
                val escaped = plainScript.replace(withoutHeader) { match ->
                    "<script>" + match.groupValues[1].replace("&", "&amp;").replace("<", "&lt;")
                        .replace(">", "&gt;") + "</script>"
                }
                "<mars-root>${voidMeta.replace(escaped) { it.groupValues[1] + "/>" }}</mars-root>"
            } else withoutHeader
            checkXmlDepth(xml)
            val document = DocumentBuilderFactory.newInstance().apply {
                isNamespaceAware = true
                isValidating = false
                isExpandEntityReferences = false
            }.newDocumentBuilder().apply {
                setEntityResolver { _, _ -> throw SAXException("External entities disabled") }
                setErrorHandler(object : DefaultHandler() {
                    override fun error(e: org.xml.sax.SAXParseException) { throw e }
                    override fun fatalError(e: org.xml.sax.SAXParseException) { throw e }
                })
            }.parse(InputSource(StringReader(xml)))
            val root = document.documentElement
            val elements = inspect(root, kind)
            if (kind == GraphicKind.SVG) GraphicValidation.Accepted(svg(root))
            else validateHtml(elements)
        } catch (e: InvalidGraphic) {
            GraphicValidation.Rejected(e.reason)
        } catch (_: Exception) {
            GraphicValidation.Rejected(GraphicFailure.UNSUPPORTED)
        }
    }

    // Bound depth before building the DOM, including on Android parsers that descend recursively.
    private fun checkXmlDepth(xml: String) {
        val reader = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
        }.newSAXParser().xmlReader
        reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("External entities disabled") }
        reader.contentHandler = object : DefaultHandler() {
            private var elements = 0
            private var depth = 0
            override fun startElement(uri: String?, localName: String?, qName: String?, attributes: Attributes?) {
                if (++depth > MAX_DEPTH + 1 || ++elements > MAX_ELEMENTS) unsupported()
            }
            override fun endElement(uri: String?, localName: String?, qName: String?) { depth-- }
        }
        reader.parse(InputSource(StringReader(xml)))
    }

    /** The native renderer receives only inspected shapes or Canvas commands. It never sees the source document. */
    private fun inspect(root: Element, kind: GraphicKind): List<Element> {
        val elements = mutableListOf<Element>()
        val pending = ArrayDeque<Pair<Element, Int>>()
        pending.add(root to 0)
        while (pending.isNotEmpty()) {
            val (element, depth) = pending.removeLast()
            if (depth > MAX_DEPTH || elements.size >= MAX_ELEMENTS) unsupported()
            elements += element
            val name = element.localName.lowercase()
            if (name in dangerousTags || element.prefix != null ||
                (name == "script" && (kind == GraphicKind.SVG || hasSvgAncestor(element)))
            ) unsafe()
            if (element.namespaceURI !in setOf(null, SVG_NS, HTML_NS)) unsafe()
            for (index in 0 until element.attributes.length) {
                val attr = element.attributes.item(index)
                if (attr.namespaceURI == XMLNS_NS && attr.nodeName == "xmlns" && attr.nodeValue in setOf(SVG_NS, HTML_NS)) continue
                if (attr.namespaceURI == XML_NS && attr.localName == "space" && attr.nodeValue in setOf("default", "preserve")) continue
                val name = attr.localName.lowercase()
                if (attr.namespaceURI != null || name.startsWith("on") ||
                    name in setOf("href", "src", "srcset", "poster", "action", "http-equiv") ||
                    (attr.nodeValue.trimStart().startsWith("//") || external.containsMatchIn(attr.nodeValue))
                ) unsafe()
            }
            for (index in element.childNodes.length - 1 downTo 0) {
                val child = element.childNodes.item(index)
                when (child.nodeType) {
                    Node.ELEMENT_NODE -> pending.add(child as Element to depth + 1)
                    Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> if (external.containsMatchIn(child.nodeValue)) unsafe()
                    Node.COMMENT_NODE -> Unit
                    else -> unsafe()
                }
            }
        }
        return elements
    }

    private fun validateHtml(elements: List<Element>): GraphicValidation {
        val outsideSvg = elements.drop(1).filterNot(::hasSvgAncestor)
        val visuals = outsideSvg.filter { it.localName.lowercase() in setOf("svg", "canvas") }
        if (visuals.isEmpty()) return GraphicValidation.OrdinaryCode
        if (visuals.size != 1) unsupported()
        val visual = visuals.single()
        val scripts = outsideSvg.filter { it.localName.equals("script", ignoreCase = true) }
        if (outsideSvg.any { it !== visual && it !in scripts && it.localName.lowercase() !in htmlContainers }) unsupported()
        if (visual.localName == "svg") {
            if (scripts.isNotEmpty()) unsafe()
            return GraphicValidation.Accepted(svg(visual))
        }
        if (scripts.size > 1 || scripts.any { it.attributes.length != 0 || it.hasElementChildren() }) unsafe()
        val script = scripts.singleOrNull()?.textContent ?: throw InvalidGraphic(GraphicFailure.EMPTY)
        val width = dimension(visual, "width", 300.0)
        val height = dimension(visual, "height", 150.0)
        val size = GraphicSize.fit(width, height) ?: unsupported()
        val commands = ChatCanvasCommands.parse(script, visual.getAttribute("id"))
        if (commands.none { it is CanvasCommand.Call && it.name in ChatCanvasCommands.DRAW_CALLS }) {
            throw InvalidGraphic(GraphicFailure.EMPTY)
        }
        return GraphicValidation.Accepted(GraphicDrawing.Canvas(width, height, commands, size))
    }

    private fun hasSvgAncestor(element: Element): Boolean {
        var parent = element.parentNode as? Element
        while (parent != null) {
            if (parent.localName == "svg") return true
            parent = parent.parentNode as? Element
        }
        return false
    }

    private fun svg(root: Element): GraphicDrawing.Svg {
        if (root.localName != "svg") unsupported()
        val viewBox = root.getAttribute("viewBox").takeIf(String::isNotEmpty)?.let { graphicNumbers(it, 4) }
        if (viewBox != null && (viewBox.size != 4 || viewBox[2] <= 0 || viewBox[3] <= 0)) unsupported()
        val width = dimension(root, "width", viewBox?.get(2) ?: 300.0)
        val height = dimension(root, "height", viewBox?.get(3) ?: 150.0)
        val size = GraphicSize.fit(width, height) ?: unsupported()
        val shape = svgShape(root, root)
        if (!containsShape(shape)) throw InvalidGraphic(GraphicFailure.EMPTY)
        return GraphicDrawing.Svg(width, height, shape, size)
    }

    private fun containsShape(shape: SvgShape): Boolean =
        shape.name !in setOf("svg", "g") || shape.children.any(::containsShape)

    private fun svgShape(element: Element, root: Element): SvgShape {
        val name = element.localName
        if (name !in svgTags || (name == "svg" && element !== root)) unsupported()
        val attributes = mutableMapOf<String, String>()
        for (index in 0 until element.attributes.length) {
            val attr = element.attributes.item(index)
            val key = attr.nodeName
            when {
                key in svgStyle || key in geometry.getValue(name) || key == "transform" -> attributes[key] = attr.nodeValue
                key == "style" || key in setOf("id", "class", "xmlns", "xml:space", "role", "version") || key.startsWith("aria-") -> Unit
                else -> unsupported()
            }
        }
        for (declaration in element.getAttribute("style").split(';')) {
            if (declaration.isBlank()) continue
            val separator = declaration.indexOf(':')
            if (separator <= 0) unsupported()
            val property = declaration.substring(0, separator).trim().lowercase()
            if (property !in svgStyle) unsupported()
            attributes[property] = declaration.substring(separator + 1).trim()
        }
        val children = mutableListOf<SvgShape>()
        for (index in 0 until element.childNodes.length) {
            val child = element.childNodes.item(index) as? Element ?: continue
            if (child.localName in svgMetadata && !child.hasElementChildren()) continue
            if (name != "g" && name != "svg") unsupported()
            children += svgShape(child, root)
        }
        val text = if (name == "text") element.textContent.trim().takeIf { it.length <= 1_024 } ?: unsupported() else ""
        return SvgShape(name, attributes, text, children)
    }

    private fun Element.hasElementChildren(): Boolean = (0 until childNodes.length).any { childNodes.item(it) is Element }

    private fun dimension(element: Element, name: String, fallback: Double): Double {
        val value = element.getAttribute(name).trim()
        if (value.isEmpty() || value == "100%") return fallback
        return graphicNumber(value.removeSuffix("px"))
    }
}

internal fun unsupported(): Nothing = throw InvalidGraphic(GraphicFailure.UNSUPPORTED)
internal fun unsafe(): Nothing = throw InvalidGraphic(GraphicFailure.UNSAFE)

internal val graphicNumberPattern = Regex("""[+-]?(?:\d+(?:\.\d*)?|\.\d+)(?:[eE][+-]?\d+)?""")

internal fun graphicNumber(value: String): Double = value.toDoubleOrNull()
    ?.takeIf { it.isFinite() && kotlin.math.abs(it) <= GraphicSize.MAX_COORDINATE }
    ?: unsupported()

internal fun graphicNumbers(value: String, limit: Int): List<Double> {
    val numbers = mutableListOf<Double>()
    var end = 0
    for (match in graphicNumberPattern.findAll(value)) {
        if (numbers.size >= limit || !value.substring(end, match.range.first).all { it == ',' || it.isWhitespace() }) unsupported()
        numbers += graphicNumber(match.value)
        end = match.range.last + 1
    }
    if (!value.substring(end).all { it.isWhitespace() }) unsupported()
    return numbers
}
