package org.mobileagent.v2.app

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class MarsDiagLocalStoreTest {
    @AfterEach
    fun clearHooks() {
        MarsDiagLog.localFileHook = null
        MarsDiagLog.autoReportHook = null
        MarsDiagLog.clearBufferForTesting()
    }

    @Test
    fun writesEscapedJsonlThatCanBeParsed(@TempDir dir: Path) {
        val store = MarsDiagLocalStore(dir.resolve("mars_diag/recent_diag.jsonl").toFile())
        val entry = entry(message = "quote=\" slash=\\ newline=\nnext")

        store.appendSynchronouslyForTesting(entry)

        val lines = storeFile(dir).readLines()
        assertEquals(1, lines.size)
        assertEquals(mapOf(
            "ts" to entry.ts,
            "level" to entry.level,
            "tag" to entry.tag,
            "event" to entry.event,
            "message" to entry.message,
        ), parseStringObject(lines.single()))
    }

    @Test
    fun rotationKeepsNewestTwoHundredFiftyEntries(@TempDir dir: Path) {
        val store = MarsDiagLocalStore(storeFile(dir))

        (1..401).forEach { index ->
            store.appendSynchronouslyForTesting(entry(message = "entry-$index"))
        }

        val lines = storeFile(dir).readLines()
        assertEquals(250, lines.size)
        assertEquals("entry-152", parseStringObject(lines.first())["message"])
        assertEquals("entry-401", parseStringObject(lines.last())["message"])
    }

    @Test
    fun logHookWritesLocallyAndAutoUploadEventDoesNotReenterHooks(@TempDir dir: Path) {
        val store = MarsDiagLocalStore(storeFile(dir))
        var autoReportCalls = 0
        MarsDiagLog.localFileHook = store::append
        MarsDiagLog.autoReportHook = {
            autoReportCalls++
            MarsDiagLog.autoDiagnosticsUpload("test", ok = true)
        }

        MarsDiagLog.toolExecution("browser", "WEB", false, "NETWORK", 4, false)
        store.flushForTesting()

        val lines = storeFile(dir).readLines()
        assertEquals(1, lines.size)
        assertTrue(lines.single().contains("\"event\":\"TOOL_EXEC\""))
        assertEquals(1, autoReportCalls)
    }

    private fun storeFile(dir: Path) = dir.resolve("mars_diag/recent_diag.jsonl").toFile()

    private fun entry(message: String) = MarsDiagLog.DiagEntry(
        ts = "12-09 12:00:00.000",
        level = "W",
        tag = "CloudProtocol",
        event = "PROTOCOL_ERROR",
        message = message,
    )

    private fun parseStringObject(json: String): Map<String, String> {
        var index = 0
        fun expect(char: Char) {
            require(index < json.length && json[index] == char) { "Expected $char at $index" }
            index++
        }
        fun readString(): String {
            expect('"')
            val value = StringBuilder()
            while (index < json.length) {
                val char = json[index++]
                when {
                    char == '"' -> return value.toString()
                    char == '\\' -> {
                        require(index < json.length)
                        when (val escaped = json[index++]) {
                            '"', '\\', '/' -> value.append(escaped)
                            'b' -> value.append('\b')
                            'f' -> value.append('\u000C')
                            'n' -> value.append('\n')
                            'r' -> value.append('\r')
                            't' -> value.append('\t')
                            'u' -> {
                                require(index + 4 <= json.length)
                                value.append(json.substring(index, index + 4).toInt(16).toChar())
                                index += 4
                            }
                            else -> error("Invalid JSON escape")
                        }
                    }
                    char < ' ' -> error("Unescaped JSON control character")
                    else -> value.append(char)
                }
            }
            error("Unterminated JSON string")
        }

        val values = linkedMapOf<String, String>()
        expect('{')
        while (index < json.length && json[index] != '}') {
            if (values.isNotEmpty()) expect(',')
            val key = readString()
            expect(':')
            values[key] = readString()
        }
        expect('}')
        require(index == json.length) { "Trailing JSON data" }
        return values
    }
}
