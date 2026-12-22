package org.mobileagent.v2.app.chat

internal sealed interface CanvasCommand {
    data class Set(val name: String, val value: CanvasArgument) : CanvasCommand
    data class Call(val name: String, val args: List<CanvasArgument>) : CanvasCommand
}

internal sealed interface CanvasArgument {
    data class Number(val value: Double) : CanvasArgument
    data class Text(val value: String) : CanvasArgument
    data class Flag(val value: Boolean) : CanvasArgument
}

/** Recognizes a flat Canvas 2D subset. Identifiers only bind the one canvas and its drawing context. */
internal object ChatCanvasCommands {
    private const val MAX_COMMANDS = 512
    private val canvasName = Regex("""[A-Za-z_$][\w$]{0,39}""")
    private val canvasLookup = Regex(
        """(?:const|let|var)\s+($canvasName)\s*=\s*document\s*\.\s*(getElementById|querySelector)\s*\(""",
    )
    private val declaredContext = Regex("""(?:const|let|var)\s+($canvasName)\s*=\s*""")
    private val getContext = Regex("""\s*\.\s*getContext\s*\(""")
    private val literalPi = Regex("""[+-]?(?:Math\.PI(?:\s*\*\s*2(?:\.0)?)?|2(?:\.0)?\s*\*\s*Math\.PI)""")
    private val bindingStart = Regex("""(?:const|let|var)\b""")
    private val stringProperties = setOf("fillStyle", "strokeStyle", "font", "textAlign", "textBaseline", "lineCap", "lineJoin")
    private val numberProperties = setOf("lineWidth", "globalAlpha")
    private val numberCalls = mapOf(
        "beginPath" to 0, "closePath" to 0, "fill" to 0, "stroke" to 0, "save" to 0, "restore" to 0,
        "fillRect" to 4, "strokeRect" to 4, "clearRect" to 4, "rect" to 4, "moveTo" to 2, "lineTo" to 2,
        "quadraticCurveTo" to 4, "bezierCurveTo" to 6, "translate" to 2, "rotate" to 1, "scale" to 2,
    )
    val DRAW_CALLS = setOf("fill", "stroke", "fillRect", "strokeRect", "fillText", "strokeText")

    fun parse(source: String, canvasId: String): List<CanvasCommand> {
        val reader = Reader(source)
        reader.skipTrivia()
        val lookup = reader.take(canvasLookup) ?: unsafe()
        verifyLookup(lookup.groupValues[2], reader, canvasId)
        val firstBinding = lookup.groupValues[1]
        val context = if (reader.take(getContext) != null) {
            firstBinding
        } else {
            reader.endStatement()
            reader.skipTrivia()
            val secondBinding = reader.take(declaredContext)?.groupValues?.get(1) ?: unsafe()
            if (reader.take(canvasName)?.value != firstBinding || secondBinding == firstBinding ||
                reader.take(getContext) == null
            ) unsafe()
            secondBinding
        }
        if (reader.readString() != "2d") unsafe()
        reader.require(')')
        reader.endStatement()
        val commands = mutableListOf<CanvasCommand>()
        var depth = 0
        while (true) {
            reader.skipTrivia()
            if (reader.atEnd) break
            if (commands.size >= MAX_COMMANDS) unsupported()
            if (reader.take(bindingStart) != null || reader.take(canvasName)?.value != context) unsafe()
            reader.require('.')
            val name = reader.take(canvasName)?.value ?: unsafe()
            if (reader.consume('=')) {
                val value = when (name) {
                    in stringProperties -> CanvasArgument.Text(reader.readString())
                    in numberProperties -> CanvasArgument.Number(reader.readNumber())
                    else -> unsafe()
                }
                commands += CanvasCommand.Set(name, value)
            } else {
                reader.require('(')
                val args = mutableListOf<CanvasArgument>()
                when (name) {
                    "fillText", "strokeText" -> {
                        args += CanvasArgument.Text(reader.readString())
                        readNumbers(reader, args, 2)
                    }
                    "arc" -> {
                        readNumbers(reader, args, 5)
                        if (reader.consume(',')) {
                            val flag = when (reader.take(canvasName)?.value) {
                                "true" -> true
                                "false" -> false
                                else -> unsafe()
                            }
                            args += CanvasArgument.Flag(flag)
                        }
                    }
                    else -> readNumbers(reader, args, numberCalls[name] ?: unsafe())
                }
                reader.require(')')
                when (name) {
                    "save" -> if (++depth > 16) unsupported()
                    "restore" -> if (depth > 0) depth--
                }
                commands += CanvasCommand.Call(name, args)
            }
            reader.endStatement()
        }
        return commands
    }

    private fun readNumbers(reader: Reader, args: MutableList<CanvasArgument>, count: Int) {
        repeat(count) {
            if (args.isNotEmpty()) reader.require(',')
            args += CanvasArgument.Number(reader.readNumber())
        }
    }

    private fun verifyLookup(method: String, reader: Reader, canvasId: String) {
        val selector = reader.readString()
        val valid = when (method) {
            "getElementById" -> canvasId.isNotBlank() && selector == canvasId
            else -> selector == "canvas" || (canvasId.isNotBlank() && selector == "#$canvasId")
        }
        if (!valid) unsupported()
        reader.require(')')
    }

    private class Reader(private val source: String) {
        private var position = 0
        val atEnd: Boolean get() = position == source.length

        fun take(pattern: Regex): MatchResult? = pattern.matchAt(source, position)?.also { position = it.range.last + 1 }

        private fun skipSpaces() {
            while (source.getOrNull(position)?.isWhitespace() == true) position++
        }

        fun skipTrivia() {
            while (true) {
                skipSpaces()
                position = when {
                    source.startsWith("//", position) -> source.indexOf('\n', position).let { if (it < 0) source.length else it }
                    source.startsWith("/*", position) -> source.indexOf("*/", position + 2).let { if (it < 0) unsafe() else it + 2 }
                    else -> return
                }
            }
        }

        fun consume(char: Char): Boolean {
            val before = position
            skipSpaces()
            if (source.getOrNull(position) != char) {
                position = before
                return false
            }
            position++
            return true
        }

        fun require(char: Char) {
            if (!consume(char)) unsafe()
        }

        fun endStatement() {
            if (consume(';')) return
            val before = position
            skipSpaces()
            if (!atEnd && source.substring(before, position).none { it == '\n' || it == '\r' } &&
                !source.startsWith("//", position)
            ) unsafe()
        }

        fun readNumber(): Double {
            skipSpaces()
            take(literalPi)?.let { match ->
                val pi = if ('*' in match.value) Math.PI * 2 else Math.PI
                return if (match.value.startsWith('-')) -pi else pi
            }
            return graphicNumber(take(graphicNumberPattern)?.value ?: unsafe())
        }

        fun readString(): String {
            skipSpaces()
            val quote = source.getOrNull(position++)?.takeIf { it == '\'' || it == '"' } ?: unsafe()
            val result = StringBuilder()
            while (!atEnd) {
                val char = source[position++]
                if (char == quote) return result.toString()
                if (char == '\n' || char == '\r' || result.length >= 1_024) unsupported()
                if (char != '\\') result.append(char)
                else result.append(when (val escaped = source.getOrNull(position++)) {
                    '\'', '"', '\\' -> escaped
                    else -> unsafe()
                })
            }
            unsafe()
        }
    }
}
