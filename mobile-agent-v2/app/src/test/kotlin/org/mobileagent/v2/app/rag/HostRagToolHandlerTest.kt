package org.mobileagent.v2.app.rag

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.variant.VariantToolPolicy

class HostRagToolHandlerTest {
    private val testSecret = "unit-test-secret-value-42"

    private fun immediate(result: ChatToolExecutionResult): ChatToolExecutionResult.Immediate =
        result as ChatToolExecutionResult.Immediate

    private fun hit(
        docId: String = "doc-1",
        title: String = "notes/plan.md:10-20",
        snippet: String = "混合检索设计要点与验收清单",
        score: Any = 0.92,
        engine: String = "HYBRID",
    ): Map<String, Any?> = linkedMapOf(
        "source" to "host_local_rag",
        "source_type" to "HOST_FILE",
        "doc_id" to docId,
        "title_or_path" to title,
        "snippet" to snippet,
        "score" to score,
        "engine" to engine,
    )

    private fun output(
        engine: String = "HYBRID",
        hits: List<Any?> = listOf(hit()),
        truncated: Boolean = false,
        degradedReason: String? = null,
        degraded: Boolean = false,
        status: String = "ok",
    ): Map<String, Any?> = linkedMapOf(
        "status" to status,
        "mode" to "search",
        "effect_tier" to "read_only",
        "engine" to engine,
        "degraded_reason" to degradedReason,
        "degraded" to degraded,
        "truncated" to truncated,
        "hit_count" to hits.size,
        "hits" to hits,
    )

    @Test
    fun successfulSearchSendsOnlyWhitelistedPayloadAndWrapsHitsWithNonceFence() {
        var captured: Map<String, Any?>? = null
        val handler = HostRagToolHandler { input ->
            captured = input
            HostRagE1Result.Success(output = output())
        }
        val result = immediate(
            handler.execute(
                """{"query":" 混合 检索 ","top_k":3,"roots":["docs"],"path_prefix":"notes/","api_key":"$testSecret"}""",
                listOf(testSecret),
            ),
        )

        val payload = requireNotNull(captured)
        assertEquals(setOf("mode", "query", "top_k", "roots", "path_prefix"), payload.keys)
        assertEquals("search", payload["mode"])
        assertEquals("混合 检索", payload["query"])
        assertEquals(3, payload["top_k"])
        assertEquals(listOf("docs"), payload["roots"])
        assertEquals("notes/", payload["path_prefix"])
        assertFalse(payload.keys.any { it.contains("key", ignoreCase = true) })
        assertFalse(payload.values.any { it.toString().contains(testSecret) })

        assertEquals("ok", result.status)
        val body = result.body
        assertTrue(body.startsWith("<untrusted_tool_output tool=\"host_rag_search\""))
        assertTrue(body.contains("\"engine\":\"HYBRID\""))
        assertTrue(body.contains("\"hit_count\":1"))
        assertTrue(body.contains("\"truncated\":false"))
        assertTrue(body.contains("source=host_local_rag"))
        assertTrue(body.contains("source_type=HOST_FILE"))
        assertTrue(body.contains("sourceType=HOST_FILE"))
        assertTrue(body.contains("notes/plan.md:10-20"))
        assertTrue(body.contains("混合检索设计要点与验收清单"))
        assertTrue(body.contains("score=0.92"))
        assertFalse(body.contains(testSecret))
        val marker = Regex("<SURFACE_DATA_([0-9a-f]{32})>").find(body)
        assertTrue(marker != null, body)
        val nonce = marker!!.groupValues[1]
        assertTrue(body.contains("</SURFACE_DATA_$nonce>"))
        assertTrue(body.length <= HostRagToolHandler.MAX_OUTPUT_CHARS, "body length=${body.length}")
    }

    @Test
    fun emptyQueryAndInvalidArgumentsDoNotInvokeHost() {
        var calls = 0
        val handler = HostRagToolHandler { _ ->
            calls += 1
            HostRagE1Result.Success(output = output())
        }
        val empty = immediate(handler.execute("""{"query":"   ","top_k":99}""", listOf(testSecret)))
        assertEquals("ok", empty.status)
        assertTrue(empty.body.contains("\"status\":\"empty_query\""))
        assertTrue(empty.body.contains("\"hit_count\":0"))
        assertEquals(0, calls)

        val badJson = immediate(handler.execute("not-json", listOf(testSecret)))
        val badTopK = immediate(handler.execute("""{"query":"abc","top_k":"many"}""", listOf(testSecret)))
        val badRoots = immediate(handler.execute("""{"query":"abc","roots":"docs"}""", listOf(testSecret)))
        val badPrefix = immediate(handler.execute("""{"query":"abc","path_prefix":123}""", listOf(testSecret)))
        listOf(badJson, badTopK, badRoots, badPrefix).forEach { result ->
            assertEquals("invalid_arguments", result.status)
            assertFalse(result.body.contains(testSecret))
        }
        assertEquals(0, calls)
    }

    @Test
    fun topKIsClampedAndOptionalFieldsAreOmittedWhenAbsent() {
        val payloads = mutableListOf<Map<String, Any?>>()
        val handler = HostRagToolHandler { input ->
            payloads += input
            HostRagE1Result.Success(output = output(hits = emptyList()))
        }
        handler.execute("""{"query":"alpha","top_k":99}""", emptyList())
        handler.execute("""{"query":"beta","top_k":0}""", emptyList())
        handler.execute("""{"query":"gamma"}""", emptyList())

        assertEquals(8, payloads[0]["top_k"])
        assertEquals(setOf("mode", "query", "top_k"), payloads[0].keys)
        assertEquals(1, payloads[1]["top_k"])
        assertEquals(5, payloads[2]["top_k"])
    }

    @Test
    fun degradedEnginesShowSafeFts5AndFallbackLabels() {
        val ftsHandler = HostRagToolHandler {
            HostRagE1Result.Success(
                output = output(
                    engine = "FTS5",
                    hits = emptyList(),
                    degraded = true,
                    degradedReason = "embedding_not_configured",
                ),
            )
        }
        val fts = immediate(ftsHandler.execute("""{"query":"设计"}""", listOf(testSecret)))
        assertEquals("ok", fts.status)
        assertTrue(fts.body.contains("\"engine\":\"FTS5\""))
        assertTrue(fts.body.contains("\"status\":\"empty\""))
        assertTrue(fts.body.contains("\"degraded\":true"))
        assertTrue(fts.body.contains("\"degraded_reason\":\"embedding_not_configured\""))
        assertTrue(fts.body.contains("当前使用本地 FTS5 全文检索"))
        assertFalse(fts.body.contains("HYBRID"))
        assertTrue(fts.body.length <= HostRagToolHandler.MAX_OUTPUT_CHARS)

        val fallbackHandler = HostRagToolHandler {
            HostRagE1Result.Success(
                output = output(
                    engine = "FALLBACK_LIKE",
                    hits = listOf(hit(engine = "FALLBACK_LIKE")),
                    degradedReason = "fts5_unavailable",
                ),
            )
        }
        val fallback = immediate(fallbackHandler.execute("""{"query":"设计"}""", emptyList()))
        assertTrue(fallback.body.contains("\"engine\":\"FALLBACK_LIKE\""))
        assertTrue(fallback.body.contains("当前使用本地兼容关键词检索"))
    }

    @Test
    fun secretsInHostHitAreReRedactedBeforeOutput() {
        val handler = HostRagToolHandler {
            HostRagE1Result.Success(
                output = output(
                    hits = listOf(
                        hit(
                            docId = "doc-$testSecret",
                            title = "secret-$testSecret.md:1-2",
                            snippet = "凭据=$testSecret 以及账号信息",
                        ),
                    ),
                ),
            )
        }
        val result = immediate(handler.execute("""{"query":"凭据"}""", listOf(testSecret)))
        assertEquals("ok", result.status)
        assertFalse(result.body.contains(testSecret), result.body)
        assertTrue(result.body.contains("HOST_FILE"))
    }

    @Test
    fun pendingDeniedUnavailableMalformedAndNonZeroExitAreStructuredWithoutLeaks() {
        var mode = "pending"
        val handler = HostRagToolHandler { _ ->
            when (mode) {
                "pending" -> HostRagE1Result.PendingApproval("awaiting approval $testSecret")
                "denied" -> HostRagE1Result.Denied("APPROVAL_DENIED", "denied $testSecret")
                "unpaired" -> HostRagE1Result.Unavailable("HOST_UNPAIRED", "unpaired $testSecret")
                "not_installed" -> HostRagE1Result.Unavailable("EXT_NOT_FOUND", "missing $testSecret")
                "offline" -> HostRagE1Result.Unavailable("TRANSPORT_UNAVAILABLE", "offline $testSecret")
                "malformed-json" -> HostRagE1Result.Success(rawOutput = "{not-json $testSecret")
                "malformed-hits" -> HostRagE1Result.Success(
                    output = linkedMapOf("status" to "ok", "engine" to "HYBRID", "hits" to "oops"),
                )
                "nonzero" -> HostRagE1Result.Success(
                    output = output(),
                    exitCode = 7,
                )
                "failed" -> HostRagE1Result.Failed("EXT_EXEC_FAILED", "failed $testSecret", exitCode = 9)
                "throws" -> throw IllegalStateException("boom $testSecret")
                else -> HostRagE1Result.Success(output = output())
            }
        }
        val cases = listOf(
            "pending" to "pending_approval",
            "denied" to "denied",
            "unpaired" to "unavailable",
            "not_installed" to "unavailable",
            "offline" to "unavailable",
            "malformed-json" to "error",
            "malformed-hits" to "error",
            "nonzero" to "error",
            "failed" to "error",
            "throws" to "error",
        )
        for ((name, expectedStatus) in cases) {
            mode = name
            val result = immediate(handler.execute("""{"query":"hello"}""", listOf(testSecret)))
            assertEquals(expectedStatus, result.status, "case=$name body=${result.body}")
            assertFalse(result.body.contains(testSecret), "case=$name body=${result.body}")
            assertFalse(result.body.contains("IllegalStateException"), "case=$name")
            assertFalse(result.body.contains("java.lang"), "case=$name")
            assertTrue(result.body.startsWith("<untrusted_tool_output tool=\"host_rag_search\""))
            assertTrue(result.body.length <= HostRagToolHandler.MAX_OUTPUT_CHARS)
        }
    }

    @Test
    fun outputIsBoundedTo2800CharsAndKeepsFenceBalancedForManyLongHits() {
        val hits = (1..8).map { index ->
            hit(
                docId = "doc-$index",
                title = "docs/very-long-file-name-$index.md:1-999",
                snippet = "长摘要".repeat(200),
                score = 0.5 + index.toDouble() / 100.0,
            )
        }
        val handler = HostRagToolHandler {
            HostRagE1Result.Success(output = output(hits = hits))
        }
        val result = immediate(handler.execute("""{"query":"长摘要","top_k":8}""", listOf(testSecret)))
        assertEquals("ok", result.status)
        assertTrue(result.body.length <= HostRagToolHandler.MAX_OUTPUT_CHARS, "length=${result.body.length}")
        assertTrue(result.body.contains("</untrusted_tool_output>"))
        val markers = Regex("<SURFACE_DATA_([0-9a-f]{32})>").findAll(result.body).toList()
        assertTrue(markers.isNotEmpty())
        markers.forEach { marker ->
            assertTrue(result.body.contains("</SURFACE_DATA_${marker.groupValues[1]}>"))
        }
        assertTrue(result.body.contains("\"truncated\":true"))
        assertFalse(result.body.contains(testSecret))
    }

    @Test
    fun specIsReadOnlyKnownToVariantPolicyAndUsesExpectedConstants() {
        assertEquals("host_rag_search", HostRagToolHandler.TOOL_NAME)
        assertEquals("local-rag", HostRagToolHandler.EXT_ID_LOCAL_RAG)
        assertEquals(2800, HostRagToolHandler.MAX_OUTPUT_CHARS)
        assertEquals(VariantToolPolicy.TOOL_HOST_RAG_SEARCH, HostRagToolHandler.SPEC.name)
        assertTrue(HostRagToolHandler.SPEC.readOnly)
        assertTrue(VariantToolPolicy.isKnownTool(HostRagToolHandler.TOOL_NAME))
        assertTrue(VariantToolPolicy.isReadOnlyTool(HostRagToolHandler.TOOL_NAME))
    }
}
