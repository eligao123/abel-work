package org.mobileagent.v2.app.video

import android.graphics.Path
import java.util.Locale

/**
 * Pure-Kotlin bounded subset SVG path command AST in normalized [0..1000] canvas space.
 * Zero external deps; rejects oversized paths, NaN/Inf, out-of-bounds coords, and unknown commands.
 */
sealed interface SvgPathCommand {
    data class MoveTo(val x: Float, val y: Float) : SvgPathCommand
    data class LineTo(val x: Float, val y: Float) : SvgPathCommand
    data class CubicTo(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val x: Float,
        val y: Float,
    ) : SvgPathCommand

    data class QuadTo(
        val x1: Float,
        val y1: Float,
        val x: Float,
        val y: Float,
    ) : SvgPathCommand

    data object Close : SvgPathCommand
}

object SvgPathParser {
    const val MAX_PATH_CHARS = 1_200
    const val MAX_COMMANDS = 64
    const val MIN_COORD = -200f
    const val MAX_COORD = 1_200f

    private val TOKEN_REGEX = Regex("""[MmLlHhVvCcQqZz]|[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?""")

    /**
     * Parses a normalized SVG path string (`M/m/L/l/H/h/V/v/C/c/Q/q/Z/z`) into absolute commands.
     * Returns `null` if invalid, empty, over limits, or containing out-of-range coordinates.
     */
    fun parseNormalized(d: String): List<SvgPathCommand>? {
        val raw = d.trim()
        if (raw.isEmpty() || raw.length > MAX_PATH_CHARS) return null

        // Reject any unexpected characters outside commands, numbers, signs, dot, comma, whitespace, e/E.
        for (ch in raw) {
            val allowed = ch.isDigit() || ch.isWhitespace() || ch == ',' || ch == '.' ||
                ch == '-' || ch == '+' || ch == 'e' || ch == 'E' ||
                ch in "MmLlHhVvCcQqZz"
            if (!allowed) return null
        }

        val tokens = TOKEN_REGEX.findAll(raw).map { it.value }.toList()
        if (tokens.isEmpty()) return null

        val out = ArrayList<SvgPathCommand>()
        var idx = 0
        var activeCmd: Char? = null
        var curX = 0f
        var curY = 0f
        var startX = 0f
        var startY = 0f

        fun nextFloat(): Float? {
            if (idx >= tokens.size) return null
            val t = tokens[idx]
            if (t.length == 1 && t[0] in "MmLlHhVvCcQqZz") return null
            val v = t.toFloatOrNull() ?: return null
            if (!v.isFinite() || v !in MIN_COORD..MAX_COORD) return null
            idx++
            return v
        }

        fun checkBounds(x: Float, y: Float): Boolean =
            x.isFinite() && y.isFinite() && x in MIN_COORD..MAX_COORD && y in MIN_COORD..MAX_COORD

        fun nextRawDelta(): Float? {
            if (idx >= tokens.size) return null
            val t = tokens[idx]
            if (t.length == 1 && t[0] in "MmLlHhVvCcQqZz") return null
            val v = t.toFloatOrNull() ?: return null
            if (!v.isFinite()) return null
            idx++
            return v
        }

        while (idx < tokens.size) {
            val token = tokens[idx]
            if (token.length == 1 && token[0] in "MmLlHhVvCcQqZz") {
                activeCmd = token[0]
                idx++
            } else if (activeCmd == null) {
                return null
            }

            if (out.size >= MAX_COMMANDS) return null
            val cmd = activeCmd ?: return null
            when (cmd) {
                'M', 'm' -> {
                    val xVal = if (cmd == 'M') nextFloat() else nextRawDelta()
                    val yVal = if (cmd == 'M') nextFloat() else nextRawDelta()
                    if (xVal == null || yVal == null) return null
                    val nx = if (cmd == 'M') xVal else curX + xVal
                    val ny = if (cmd == 'M') yVal else curY + yVal
                    if (!checkBounds(nx, ny)) return null
                    out += SvgPathCommand.MoveTo(nx, ny)
                    curX = nx
                    curY = ny
                    startX = nx
                    startY = ny
                    // Implicit subsequent coordinate pairs become LineTo per SVG spec.
                    activeCmd = if (cmd == 'M') 'L' else 'l'
                }
                'L', 'l' -> {
                    val xVal = if (cmd == 'L') nextFloat() else nextRawDelta()
                    val yVal = if (cmd == 'L') nextFloat() else nextRawDelta()
                    if (xVal == null || yVal == null) return null
                    val nx = if (cmd == 'L') xVal else curX + xVal
                    val ny = if (cmd == 'L') yVal else curY + yVal
                    if (!checkBounds(nx, ny)) return null
                    out += SvgPathCommand.LineTo(nx, ny)
                    curX = nx
                    curY = ny
                }
                'H', 'h' -> {
                    val xVal = if (cmd == 'H') nextFloat() else nextRawDelta()
                    if (xVal == null) return null
                    val nx = if (cmd == 'H') xVal else curX + xVal
                    if (!checkBounds(nx, curY)) return null
                    out += SvgPathCommand.LineTo(nx, curY)
                    curX = nx
                }
                'V', 'v' -> {
                    val yVal = if (cmd == 'V') nextFloat() else nextRawDelta()
                    if (yVal == null) return null
                    val ny = if (cmd == 'V') yVal else curY + yVal
                    if (!checkBounds(curX, ny)) return null
                    out += SvgPathCommand.LineTo(curX, ny)
                    curY = ny
                }
                'C', 'c' -> {
                    val x1v = if (cmd == 'C') nextFloat() else nextRawDelta()
                    val y1v = if (cmd == 'C') nextFloat() else nextRawDelta()
                    val x2v = if (cmd == 'C') nextFloat() else nextRawDelta()
                    val y2v = if (cmd == 'C') nextFloat() else nextRawDelta()
                    val xv = if (cmd == 'C') nextFloat() else nextRawDelta()
                    val yv = if (cmd == 'C') nextFloat() else nextRawDelta()
                    if (x1v == null || y1v == null || x2v == null || y2v == null || xv == null || yv == null) return null
                    val x1 = if (cmd == 'C') x1v else curX + x1v
                    val y1 = if (cmd == 'C') y1v else curY + y1v
                    val x2 = if (cmd == 'C') x2v else curX + x2v
                    val y2 = if (cmd == 'C') y2v else curY + y2v
                    val nx = if (cmd == 'C') xv else curX + xv
                    val ny = if (cmd == 'C') yv else curY + yv
                    if (!checkBounds(x1, y1) || !checkBounds(x2, y2) || !checkBounds(nx, ny)) return null
                    out += SvgPathCommand.CubicTo(x1, y1, x2, y2, nx, ny)
                    curX = nx
                    curY = ny
                }
                'Q', 'q' -> {
                    val x1v = if (cmd == 'Q') nextFloat() else nextRawDelta()
                    val y1v = if (cmd == 'Q') nextFloat() else nextRawDelta()
                    val xv = if (cmd == 'Q') nextFloat() else nextRawDelta()
                    val yv = if (cmd == 'Q') nextFloat() else nextRawDelta()
                    if (x1v == null || y1v == null || xv == null || yv == null) return null
                    val x1 = if (cmd == 'Q') x1v else curX + x1v
                    val y1 = if (cmd == 'Q') y1v else curY + y1v
                    val nx = if (cmd == 'Q') xv else curX + xv
                    val ny = if (cmd == 'Q') yv else curY + yv
                    if (!checkBounds(x1, y1) || !checkBounds(nx, ny)) return null
                    out += SvgPathCommand.QuadTo(x1, y1, nx, ny)
                    curX = nx
                    curY = ny
                }
                'Z', 'z' -> {
                    out += SvgPathCommand.Close
                    curX = startX
                    curY = startY
                    activeCmd = null
                }
                else -> return null
            }
        }
        return if (out.isEmpty() || out.first() !is SvgPathCommand.MoveTo) null else out
    }

    fun toAndroidPath(commands: List<SvgPathCommand>, widthPx: Float, heightPx: Float): Path {
        val sx = widthPx / 1_000f
        val sy = heightPx / 1_000f
        val path = Path()
        for (cmd in commands) {
            when (cmd) {
                is SvgPathCommand.MoveTo -> path.moveTo(cmd.x * sx, cmd.y * sy)
                is SvgPathCommand.LineTo -> path.lineTo(cmd.x * sx, cmd.y * sy)
                is SvgPathCommand.CubicTo -> path.cubicTo(
                    cmd.x1 * sx,
                    cmd.y1 * sy,
                    cmd.x2 * sx,
                    cmd.y2 * sy,
                    cmd.x * sx,
                    cmd.y * sy,
                )
                is SvgPathCommand.QuadTo -> path.quadTo(cmd.x1 * sx, cmd.y1 * sy, cmd.x * sx, cmd.y * sy)
                SvgPathCommand.Close -> path.close()
            }
        }
        return path
    }

    fun normalizeCommandCountLabel(commands: List<SvgPathCommand>): String =
        String.format(Locale.ROOT, "%d cmds", commands.size)
}
