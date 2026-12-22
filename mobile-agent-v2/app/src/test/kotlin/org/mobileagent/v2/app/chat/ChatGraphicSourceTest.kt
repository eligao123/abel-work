package org.mobileagent.v2.app.chat

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.widget.MarkdownBlock
import org.mobileagent.v2.app.ui.widget.MarsMarkdownParser

class ChatGraphicSourceTest {
    private val svg = """<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 320 180"><rect width="100" height="50" fill="#ce775c"/></svg>"""

    @Test
    fun streamingRequiresAnUnambiguousMatchingClosingLine() {
        fun block(text: String, streaming: Boolean = true) =
            MarsMarkdownParser.parse(text, streaming).filterIsInstance<MarkdownBlock.CodeBlock>().single()
        fun kind(block: MarkdownBlock.CodeBlock) = ChatGraphicSource.kind(block.language, block.code, block.closed)

        val open = "````svg\n$svg\n"
        for (tail in listOf("", "```\n", "~~~~\n", "```` more\n", "    ````\n", "````")) {
            assertFalse(block(open + tail).closed, tail)
            assertNull(kind(block(open + tail)), tail)
        }
        assertEquals(GraphicKind.SVG, kind(block(open + "```` \n后续内容")))
        assertEquals(GraphicKind.SVG, kind(block(open + "````", streaming = false)))
        val tildes = "  ~~~SVG\r\n$svg\r\n  ~~~~\r\n"
        assertEquals(svg, block(tildes).code)
        assertEquals(GraphicKind.SVG, kind(block(tildes)))
        assertNull(kind(block("```kotlin\n$svg\n```\n")))
    }

    @Test
    fun svgAndHtmlCanProduceTypedDrawings() {
        val image = accepted(GraphicKind.SVG, svg)
        assertInstanceOf(GraphicDrawing.Svg::class.java, image)
        assertEquals(GraphicSize(320, 180), image.size)
        assertInstanceOf(GraphicDrawing.Svg::class.java, accepted(GraphicKind.HTML, "<div>$svg</div>"))
        val canvas = accepted(GraphicKind.HTML, """
            <!doctype html>
            <html lang="zh"><head><meta charset="utf-8"></head><body>
            <canvas width="640" height="320" id="chart"></canvas>
            <script>
              // drawing only
              const canvas = document.getElementById('chart');
              const ctx = canvas.getContext('2d');
              ctx.fillStyle = '#ce775c';
              ctx.fillRect(12, 15, 80, 52);
              ctx.beginPath(); ctx.arc(55, 55, 9, 0, Math.PI * 2); ctx.fill();
              ctx.fillText('收入; < 100', 10, 30);
            </script>
            </body></html>
        """.trimIndent()) as GraphicDrawing.Canvas
        assertEquals(GraphicSize(640, 320), canvas.size)
        assertEquals(CanvasArgument.Text("收入; < 100"), (canvas.commands.last() as CanvasCommand.Call).args.first())
        assertInstanceOf(GraphicDrawing.Canvas::class.java, accepted(GraphicKind.HTML, canvas("ctx.fillRect(0,0,100,100)")))
    }

    @Test
    fun ordinaryCodeStaysOrdinary() {
        assertNull(ChatGraphicSource.kind("html", "<p>普通 HTML</p>", true))
        assertNull(ChatGraphicSource.kind("html", "<p>&lt;canvas&gt;</p>", true))
        assertNull(ChatGraphicSource.kind("text", svg, true))
        for (snippet in listOf(
            "<!-- $svg -->", "<script>const text = '<svg>';</script>", "<textarea>$svg</textarea>",
            "<div data-example='<canvas>'>普通 HTML</div>",
        )) {
            assertEquals(GraphicValidation.OrdinaryCode, ChatGraphicSource.validate(GraphicKind.HTML, snippet))
        }
    }

    @Test
    fun blocksExternalResourcesEntitiesAndNonDrawingScripts() {
        val svgContent = listOf(
            """<rect style="fill:url(https://example.invalid/a)"/>""",
            """<image href="file:///tmp/image.png"/>""",
            """<rect id="h&#x74;tp://example.invalid"/>""",
            """<rect id="&#x66;ile:///tmp/a"/>""",
            """<rect id="content://provider/a"/>""",
            """<rect id="ftp://example.invalid/a"/>""",
            """<rect id="//example.invalid/a"/>""",
            """<rect onload="alert(1)"/>""",
            """<foreignObject><div>HTML</div></foreignObject>""",
            """<script>alert(1)</script>""",
            """<svg href="javascript:alert(1)"/>""",
        )
        svgContent.forEach { assertRejected(GraphicKind.SVG, "<svg>$it</svg>", GraphicFailure.UNSAFE) }
        assertRejected(GraphicKind.SVG, """<!DOCTYPE svg [<!ENTITY x SYSTEM "file:///tmp/a">]><svg><text>&x;</text></svg>""", GraphicFailure.UNSAFE)
        assertRejected(GraphicKind.HTML, """<!DOCTYPE html SYSTEM "https://example.invalid/a">$svg""", GraphicFailure.UNSAFE)
        assertRejected(GraphicKind.SVG, """<?xml-stylesheet href="file:///tmp/x"?>$svg""", GraphicFailure.UNSAFE)
        assertRejected(GraphicKind.HTML, "<iframe src='https://example.invalid'></iframe>$svg", GraphicFailure.UNSAFE)
        assertRejected(GraphicKind.HTML, "<canvas/><script src='//example.invalid/a.js'></script>", GraphicFailure.UNSAFE)
        for (script in listOf(
            "fetch('https://example.invalid')", "while (true) {}", "ctx.canvas.width = 99999",
            "ctx['fillRect'](0,0,1,1)", "ctx.fillRect(0,0,1,1); window.location = 'file:///tmp/a'",
            "ctx.fillText(String.fromCharCode(10), 0, 0)", "ctx.drawImage(new Image(), 0, 0)",
        )) assertRejected(GraphicKind.HTML, canvas(script), GraphicFailure.UNSAFE)
    }

    @Test
    fun limitsUtf8SourceComplexityAndBitmapDimensions() {
        assertRejected(GraphicKind.SVG, "a".repeat(65_537), GraphicFailure.TOO_LARGE)
        assertRejected(GraphicKind.SVG, "图".repeat(22_000), GraphicFailure.TOO_LARGE)
        assertRejected(GraphicKind.SVG, "<svg>" + "<g>".repeat(50) + "</g>".repeat(50) + "</svg>", GraphicFailure.UNSUPPORTED)
        assertRejected(GraphicKind.SVG, "<svg><title>暂无图形</title></svg>", GraphicFailure.EMPTY)
        assertRejected(GraphicKind.HTML, canvas("ctx.fillStyle = 'red'"), GraphicFailure.EMPTY)
        assertRejected(GraphicKind.SVG, "<svg viewBox='0 0 0 20'><rect/></svg>", GraphicFailure.UNSUPPORTED)
        assertRejected(GraphicKind.HTML, canvas("ctx.fillRect(0,0,1,1)").replace("<canvas", "<canvas width='1e12'"), GraphicFailure.UNSUPPORTED)
        assertNull(GraphicSize.fit(Double.NaN, 20.0))
        assertNull(GraphicSize.fit(20.0, Double.POSITIVE_INFINITY))
        assertNull(GraphicSize.fit(-1.0, 20.0))
        assertNull(GraphicSize.fit(0.0, 20.0))
        assertEquals(GraphicSize(1_536, 1), GraphicSize.fit(100_000.0, 1.0))
        assertEquals(GraphicSize(1_024, 1_024), GraphicSize.fit(100_000.0, 100_000.0))
        for ((width, height) in listOf(8192.0 to 4096.0, 1.0 to 999999.0, 2000.0 to 800.0, 320.0 to 180.0)) {
            val size = requireNotNull(GraphicSize.fit(width, height))
            assertTrue(size.width in 1..GraphicSize.MAX_EDGE && size.height in 1..GraphicSize.MAX_EDGE)
            assertTrue(size.width * size.height <= GraphicSize.MAX_PIXELS)
        }
    }

    @Test
    fun fallbackIsTerminalAndSuccessfulPreviewTogglesWithoutRerender() {
        val loading: ChatGraphicState<String> = ChatGraphicState.Loading
        val preview = ChatGraphicState.Preview("bitmap")
        assertEquals(preview, loading.finish(preview))
        assertEquals(ChatGraphicState.Source("bitmap"), preview.toggle())
        assertEquals(preview, preview.toggle().toggle())
        assertEquals(loading, loading.toggle())
        assertEquals(ChatGraphicState.OrdinaryCode, loading.finish(ChatGraphicState.OrdinaryCode))
        for (reason in GraphicFailure.entries) {
            val failed = ChatGraphicState.Failed(reason)
            val state = loading.finish(failed)
            assertEquals(failed, state)
            assertEquals(failed, state.toggle())
            assertEquals(failed, state.finish(preview))
        }
    }

    private fun canvas(commands: String) =
        """<canvas id="chart"></canvas><script>const ctx = document.querySelector('canvas').getContext('2d'); $commands</script>"""

    private fun accepted(kind: GraphicKind, source: String): GraphicDrawing =
        assertInstanceOf(GraphicValidation.Accepted::class.java, ChatGraphicSource.validate(kind, source)).drawing

    private fun assertRejected(kind: GraphicKind, source: String, reason: GraphicFailure) {
        assertEquals(GraphicValidation.Rejected(reason), ChatGraphicSource.validate(kind, source), source.take(300))
    }
}
