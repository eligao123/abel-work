package org.mobileagent.v2.app.ui.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Typeface
import androidx.core.graphics.PathParser
import org.mobileagent.v2.app.chat.CanvasArgument
import org.mobileagent.v2.app.chat.CanvasCommand
import org.mobileagent.v2.app.chat.GraphicDrawing
import org.mobileagent.v2.app.chat.GraphicFailure
import org.mobileagent.v2.app.chat.InvalidGraphic
import org.mobileagent.v2.app.chat.SvgShape
import org.mobileagent.v2.app.chat.graphicNumber
import org.mobileagent.v2.app.chat.graphicNumbers
import org.mobileagent.v2.app.chat.unsupported
import kotlin.math.abs

/** Native rasterization of validated data only. Runs on the renderer's bounded worker. */
internal object MarsGraphicDrawing {
    private val pathCharacters = Regex("""[MmZzLlHhVvCcSsQqTtAaEe\d+,\.\s-]+""")
    private val transform = Regex("""([a-zA-Z]+)\s*\(([^()]*)\)""")
    private val font = Regex("""(?:(italic|oblique)\s+)?(?:(bold|[1-9]00)\s+)?([\d.]+)px\s+(.+)""")
    private val functionalColor = Regex("""(rgba?)\(([^()]*)\)""")
    private val fallbackColors = mapOf(
        "steelblue" to 0xFF767676.toInt(), "royalblue" to 0xFF6B6B6B.toInt(), "tomato" to 0xFF8E8E8E.toInt(),
        "orange" to 0xFFADADAD.toInt(), "purple" to 0xFF353535.toInt(), "navy" to 0xFF101010.toInt(),
        "green" to 0xFF4B4B4B.toInt(), "teal" to 0xFF5A5A5A.toInt(),
    )

    fun render(drawing: GraphicDrawing, defaultInk: Int, checkpoint: () -> Unit): Bitmap {
        checkpoint()
        val bitmap = Bitmap.createBitmap(drawing.size.width, drawing.size.height, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            when (drawing) {
                is GraphicDrawing.Svg -> drawSvg(canvas, drawing, defaultInk, checkpoint)
                is GraphicDrawing.Canvas -> drawCanvas(canvas, drawing, defaultInk, checkpoint)
            }
            val row = IntArray(bitmap.width)
            val hasInk = (0 until bitmap.height).any { y ->
                checkpoint()
                bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
                row.any { Color.alpha(it) != 0 }
            }
            if (!hasInk) throw InvalidGraphic(GraphicFailure.EMPTY)
            return bitmap
        } catch (error: Throwable) {
            bitmap.recycle()
            throw error
        }
    }

    private fun drawSvg(canvas: Canvas, drawing: GraphicDrawing.Svg, defaultInk: Int, checkpoint: () -> Unit) {
        canvas.scale(canvas.width / drawing.viewportWidth.toFloat(), canvas.height / drawing.viewportHeight.toFloat())
        val attributes = drawing.root.attributes
        val viewport = attributes["viewBox"]?.let { graphicNumbers(it, 4) }
        if (viewport != null) {
            val (x, y, width, height) = viewport.map(Double::toFloat)
            if (width < 0.001f || height < 0.001f) unsupported()
            val sx = drawing.viewportWidth.toFloat() / width
            val sy = drawing.viewportHeight.toFloat() / height
            val aspect = attributes["preserveAspectRatio"]?.trim()?.split(Regex("\\s+")) ?: listOf("xMidYMid", "meet")
            if (aspect == listOf("none")) canvas.scale(sx, sy)
            else {
                val align = aspect.first()
                if (!Regex("x(?:Min|Mid|Max)Y(?:Min|Mid|Max)").matches(align) ||
                    aspect.size > 2 || (aspect.size == 2 && aspect[1] !in setOf("meet", "slice"))
                ) unsupported()
                val scale = if (aspect.getOrNull(1) == "slice") maxOf(sx, sy) else minOf(sx, sy)
                val dx = (drawing.viewportWidth.toFloat() - width * scale) * alignment(align.substring(1, 4))
                val dy = (drawing.viewportHeight.toFloat() - height * scale) * alignment(align.substring(5, 8))
                canvas.translate(dx, dy)
                canvas.scale(scale, scale)
            }
            canvas.translate(-x, -y)
        }
        drawShape(canvas, drawing.root, emptyMap(), 1f, defaultInk, checkpoint)
    }

    private fun alignment(alignment: String): Float = when (alignment) {
        "Mid" -> .5f
        "Max" -> 1f
        else -> 0f
    }

    private fun drawShape(
        canvas: Canvas,
        shape: SvgShape,
        inherited: Map<String, String>,
        opacity: Float,
        defaultInk: Int,
        checkpoint: () -> Unit,
    ) {
        checkpoint()
        val attrs = shape.attributes
        if (attrs["display"] == "none") return
        val style = inherited + attrs.filterKeys { it in INHERITED_STYLE }
        val alpha = opacity * attrs.unit("opacity", 1f)
        val save = canvas.save()
        try {
            attrs["transform"]?.let { applyTransform(canvas, it) }
            if (shape.name == "svg" || shape.name == "g") {
                shape.children.forEach { drawShape(canvas, it, style, alpha, defaultInk, checkpoint) }
                return
            }
            if (style["visibility"] in setOf("hidden", "collapse")) return
            val defaults = Paint(Paint.ANTI_ALIAS_FLAG)
            if (shape.name == "text") {
                defaults.textSize = style.number("font-size", 16f).positive()
                defaults.typeface = typeface(style["font-family"], style["font-weight"], style["font-style"])
                defaults.textAlign = when (style["text-anchor"]) {
                    "middle" -> Paint.Align.CENTER
                    "end" -> Paint.Align.RIGHT
                    else -> Paint.Align.LEFT
                }
            }
            val currentColor = style["color"]?.let(::color) ?: defaultInk
            val path = if (shape.name == "text") null else svgPath(shape)
            fun draw(property: String, mode: Paint.Style) {
                val value = style[property] ?: if (mode == Paint.Style.FILL) "currentColor" else "none"
                if (value == "none" || (mode == Paint.Style.FILL && shape.name == "line")) return
                val paint = Paint(defaults).apply {
                    color = if (value == "currentColor") currentColor else color(value)
                    this.alpha = (Color.alpha(color) * alpha * style.unit("$property-opacity", 1f)).toInt()
                    this.style = mode
                    if (mode == Paint.Style.STROKE) {
                        strokeWidth = style.number("stroke-width", 1f).positive()
                        strokeCap = cap(style["stroke-linecap"] ?: "butt")
                        strokeJoin = join(style["stroke-linejoin"] ?: "miter")
                    }
                }
                if (path != null) canvas.drawPath(path, paint)
                else {
                    val y = attrs.number("y") + attrs.number("dy")
                    val metrics = paint.fontMetrics
                    val offset = when (style["dominant-baseline"]) {
                        "middle", "central" -> -(metrics.ascent + metrics.descent) / 2f
                        "hanging", "text-before-edge" -> -metrics.ascent
                        else -> 0f
                    }
                    canvas.drawText(shape.text, attrs.number("x") + attrs.number("dx"), y + offset, paint)
                }
            }
            if (path != null && style["fill-rule"] == "evenodd") path.fillType = Path.FillType.EVEN_ODD
            draw("fill", Paint.Style.FILL)
            draw("stroke", Paint.Style.STROKE)
        } finally {
            canvas.restoreToCount(save)
        }
    }

    private fun svgPath(shape: SvgShape): Path {
        val a = shape.attributes
        fun n(key: String, fallback: Float = 0f) = a.number(key, fallback)
        return when (shape.name) {
            "rect" -> Path().apply {
                val x = n("x")
                val y = n("y")
                val width = n("width").nonNegative()
                val height = n("height").nonNegative()
                if (width == 0f || height == 0f) return@apply
                val rx = n("rx", n("ry")).nonNegative().coerceAtMost(width / 2)
                val ry = n("ry", rx).nonNegative().coerceAtMost(height / 2)
                addRoundRect(x, y, x + width, y + height, rx, ry, Path.Direction.CW)
            }
            "circle" -> Path().apply { addCircle(n("cx"), n("cy"), n("r").nonNegative(), Path.Direction.CW) }
            "ellipse" -> Path().apply {
                val x = n("cx")
                val y = n("cy")
                val rx = n("rx").nonNegative()
                val ry = n("ry").nonNegative()
                addOval(x - rx, y - ry, x + rx, y + ry, Path.Direction.CW)
            }
            "line" -> Path().apply { moveTo(n("x1"), n("y1")); lineTo(n("x2"), n("y2")) }
            "polygon", "polyline" -> Path().apply {
                val points = graphicNumbers(a["points"].orEmpty(), 2_048)
                if (points.size < 4 || points.size % 2 != 0) unsupported()
                moveTo(points[0].toFloat(), points[1].toFloat())
                for (i in 2 until points.size step 2) lineTo(points[i].toFloat(), points[i + 1].toFloat())
                if (shape.name == "polygon") close()
            }
            "path" -> {
                val data = a["d"].orEmpty().trim()
                if (data.length > 8_192 || data.firstOrNull() !in listOf('M', 'm') || !pathCharacters.matches(data) ||
                    graphicNumbers(data.replace(Regex("[MmZzLlHhVvCcSsQqTtAa]"), " "), 2_048).isEmpty()
                ) unsupported()
                PathParser.createPathFromPathData(data) ?: unsupported()
            }
            else -> unsupported()
        }
    }

    private fun applyTransform(canvas: Canvas, source: String) {
        var end = 0
        for ((index, match) in transform.findAll(source).withIndex()) {
            if (index >= 12 || !source.substring(end, match.range.first).all { it == ',' || it.isWhitespace() }) unsupported()
            val values = graphicNumbers(match.groupValues[2], 3).map(Double::toFloat)
            val x = values.firstOrNull() ?: unsupported()
            when (match.groupValues[1]) {
                "translate" -> if (values.size <= 2) canvas.translate(x, values.getOrElse(1) { 0f }) else unsupported()
                "scale" -> if (values.size <= 2) canvas.scale(x.boundedScale(), values.getOrElse(1) { x }.boundedScale()) else unsupported()
                "rotate" -> when (values.size) {
                    1 -> canvas.rotate(x)
                    3 -> canvas.rotate(x, values[1], values[2])
                    else -> unsupported()
                }
                else -> unsupported()
            }
            end = match.range.last + 1
        }
        if (!source.substring(end).isBlank()) unsupported()
    }

    private data class CanvasStyle(
        var fill: Int,
        var stroke: Int,
        var lineWidth: Float = 1f,
        var alpha: Float = 1f,
        var textSize: Float = 10f,
        var typeface: Typeface = Typeface.DEFAULT,
        var align: Paint.Align = Paint.Align.LEFT,
        var baseline: String = "alphabetic",
        var cap: Paint.Cap = Paint.Cap.BUTT,
        var join: Paint.Join = Paint.Join.MITER,
    ) {
        fun apply(name: String, value: CanvasArgument) {
            fun text() = (value as CanvasArgument.Text).value
            fun number() = (value as CanvasArgument.Number).value.toFloat()
            when (name) {
                "fillStyle" -> fill = color(text())
                "strokeStyle" -> stroke = color(text())
                "globalAlpha" -> alpha = number().takeIf { it in 0f..1f } ?: unsupported()
                "lineWidth" -> lineWidth = number().positive()
                "lineCap" -> cap = cap(text())
                "lineJoin" -> join = join(text())
                "font" -> {
                    val m = font.matchEntire(text()) ?: unsupported()
                    textSize = graphicNumber(m.groupValues[3]).toFloat().positive()
                    typeface = typeface(m.groupValues[4], m.groupValues[2], m.groupValues[1])
                }
                "textAlign" -> align = when (text()) {
                    "left", "start" -> Paint.Align.LEFT
                    "right", "end" -> Paint.Align.RIGHT
                    "center" -> Paint.Align.CENTER
                    else -> unsupported()
                }
                "textBaseline" -> baseline = text().takeIf { it in setOf("top", "hanging", "middle", "alphabetic", "ideographic", "bottom") }
                    ?: unsupported()
            }
        }

        fun paint(outline: Boolean) = Paint(Paint.ANTI_ALIAS_FLAG).also { paint ->
            paint.color = if (outline) stroke else fill
            paint.alpha = (Color.alpha(paint.color) * alpha).toInt()
            paint.style = if (outline) Paint.Style.STROKE else Paint.Style.FILL
            paint.strokeWidth = lineWidth
            paint.strokeCap = cap
            paint.strokeJoin = join
            paint.textSize = textSize
            paint.typeface = typeface
            paint.textAlign = align
        }
    }

    private fun drawCanvas(canvas: Canvas, drawing: GraphicDrawing.Canvas, defaultInk: Int, checkpoint: () -> Unit) {
        canvas.scale(canvas.width / drawing.width.toFloat(), canvas.height / drawing.height.toFloat())
        var style = CanvasStyle(defaultInk, defaultInk)
        val saved = ArrayDeque<CanvasStyle>()
        val path = Path()
        val clear = Paint().apply { xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR) }
        for (command in drawing.commands) {
            checkpoint()
            when (command) {
                is CanvasCommand.Set -> style.apply(command.name, command.value)
                is CanvasCommand.Call -> with(command) {
                    fun n(index: Int) = (args[index] as CanvasArgument.Number).value.toFloat()
                    when (name) {
                        "save" -> { canvas.save(); saved.addLast(style.copy()) }
                        "restore" -> if (saved.isNotEmpty()) { canvas.restore(); style = saved.removeLast() }
                        // Canvas paths capture the transform at each segment. Limit transform changes to between paths.
                        "translate", "rotate", "scale" -> {
                            if (!path.isEmpty) unsupported()
                            when (name) {
                                "translate" -> canvas.translate(n(0), n(1))
                                "rotate" -> canvas.rotate(Math.toDegrees(n(0).toDouble()).toFloat())
                                "scale" -> canvas.scale(n(0).boundedScale(), n(1).boundedScale())
                            }
                        }
                        "beginPath" -> path.reset()
                        "closePath" -> path.close()
                        "moveTo" -> path.moveTo(n(0), n(1))
                        "lineTo" -> path.lineTo(n(0), n(1))
                        "quadraticCurveTo" -> path.quadTo(n(0), n(1), n(2), n(3))
                        "bezierCurveTo" -> path.cubicTo(n(0), n(1), n(2), n(3), n(4), n(5))
                        "rect" -> {
                            val direction = if (n(2) * n(3) < 0) Path.Direction.CCW else Path.Direction.CW
                            path.addRect(rect(n(0), n(1), n(2), n(3)), direction)
                        }
                        "arc" -> {
                            val r = n(2).nonNegative()
                            val start = Math.toDegrees(n(3).toDouble()).toFloat()
                            val delta = Math.toDegrees((n(4) - n(3)).toDouble()).toFloat()
                            val ccw = (args.getOrNull(5) as? CanvasArgument.Flag)?.value == true
                            val sweep = if (ccw) {
                                if (delta <= -360f) -360f else -((-delta % 360f + 360f) % 360f)
                            } else if (delta >= 360f) 360f else (delta % 360f + 360f) % 360f
                            val bounds = RectF(n(0) - r, n(1) - r, n(0) + r, n(1) + r)
                            // Two half arcs preserve a complete circle on Android Path.
                            path.arcTo(bounds, start, sweep / 2f, false)
                            path.arcTo(bounds, start + sweep / 2f, sweep / 2f, false)
                        }
                        "fill", "stroke" -> canvas.drawPath(path, style.paint(name == "stroke"))
                        "fillRect", "strokeRect", "clearRect" -> canvas.drawRect(
                            rect(n(0), n(1), n(2), n(3)), if (name == "clearRect") clear else style.paint(name == "strokeRect"),
                        )
                        "fillText", "strokeText" -> {
                            val paint = style.paint(name == "strokeText")
                            val metrics = paint.fontMetrics
                            val offset = when (style.baseline) {
                                "top", "hanging" -> -metrics.ascent
                                "middle" -> -(metrics.ascent + metrics.descent) / 2
                                "bottom", "ideographic" -> -metrics.descent
                                else -> 0f
                            }
                            canvas.drawText((args[0] as CanvasArgument.Text).value, n(1), n(2) + offset, paint)
                        }
                    }
                }
            }
        }
    }

    private fun rect(x: Float, y: Float, width: Float, height: Float) =
        RectF(minOf(x, x + width), minOf(y, y + height), maxOf(x, x + width), maxOf(y, y + height))

    private fun Map<String, String>.number(key: String, fallback: Float = 0f): Float =
        this[key]?.let { graphicNumber(it.trim().removeSuffix("px")).toFloat() } ?: fallback

    private fun Map<String, String>.unit(key: String, fallback: Float): Float = number(key, fallback).coerceIn(0f, 1f)
    private fun Float.positive() = takeIf { it > 0f } ?: unsupported()
    private fun Float.nonNegative() = takeIf { it >= 0f } ?: unsupported()
    private fun Float.boundedScale() = takeIf { abs(it) in 0.001f..16f } ?: unsupported()

    private fun cap(value: String) = when (value) {
        "butt" -> Paint.Cap.BUTT
        "round" -> Paint.Cap.ROUND
        "square" -> Paint.Cap.SQUARE
        else -> unsupported()
    }

    private fun join(value: String) = when (value) {
        "miter" -> Paint.Join.MITER
        "round" -> Paint.Join.ROUND
        "bevel" -> Paint.Join.BEVEL
        else -> unsupported()
    }

    private fun typeface(family: String?, weight: String?, style: String?): Typeface {
        val bold = weight == "bold" || (weight?.toIntOrNull() ?: 0) >= 600
        val italic = style in setOf("italic", "oblique")
        val face = when (family?.substringBefore(',')?.trim()?.trim('\'', '"')?.lowercase()) {
            "monospace" -> Typeface.MONOSPACE
            "serif" -> Typeface.SERIF
            else -> Typeface.SANS_SERIF
        }
        return Typeface.create(face, (if (bold) Typeface.BOLD else 0) or (if (italic) Typeface.ITALIC else 0))
    }

    private fun color(raw: String): Int {
        val value = raw.trim().lowercase()
        if (value == "transparent") return Color.TRANSPARENT
        fallbackColors[value]?.let { return it }
        functionalColor.matchEntire(value)?.let { match ->
            val parts = match.groupValues[2].split(',').map(String::trim)
            val hasAlpha = match.groupValues[1] == "rgba"
            if (parts.size != if (hasAlpha) 4 else 3) unsupported()
            fun channel(index: Int): Int {
                val part = parts[index]
                val number = graphicNumber(part.removeSuffix("%"))
                return (number * if (part.endsWith('%')) 2.55 else 1.0).coerceIn(0.0, 255.0).toInt()
            }
            val alpha = if (hasAlpha) (graphicNumber(parts[3]).coerceIn(0.0, 1.0) * 255).toInt() else 255
            val level = ((channel(0) * 29 + channel(1) * 150 + channel(2) * 77) / 256).coerceIn(16, 242)
            return Color.argb(alpha, level, level, level)
        }
        val androidColor = when {
            value.startsWith('#') && value.length in 4..5 -> {
                val expanded = value.drop(1).map { "$it$it" }.joinToString("")
                if (expanded.length == 8) "#${expanded.takeLast(2)}${expanded.take(6)}" else "#$expanded"
            }
            value.startsWith('#') && value.length == 9 -> "#${value.takeLast(2)}${value.substring(1, 7)}"
            else -> value
        }
        return try {
            val parsed = Color.parseColor(androidColor)
            val level = ((Color.red(parsed) * 29 + Color.green(parsed) * 150 + Color.blue(parsed) * 77) / 256).coerceIn(16, 242)
            Color.argb(Color.alpha(parsed), level, level, level)
        } catch (_: IllegalArgumentException) { unsupported() }
    }

    private val INHERITED_STYLE = setOf(
        "color", "fill", "fill-opacity", "fill-rule", "stroke", "stroke-opacity", "stroke-width", "stroke-linecap",
        "stroke-linejoin", "font-family", "font-size", "font-weight", "font-style", "text-anchor", "dominant-baseline", "visibility",
    )
}
