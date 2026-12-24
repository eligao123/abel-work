package org.mobileagent.v2.app.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.remote.tunnel.AbelHostMcpServerSummary
import org.mobileagent.v2.app.remote.tunnel.AbelHostMcpToolSummary

class HostMcpToolCatalogAdapterTest {

    @Test
    fun forcesL2NonReadOnlyAndChatOutputGuardEvenWhenRemoteClaimsReadOnly() {
        val servers = listOf(
            AbelHostMcpServerSummary(
                serverId = "demo",
                allowedTools = listOf("Read_Only", "echo"),
                timeoutMs = 5_000L,
            ),
        )
        val tools = mapOf(
            "demo" to listOf(
                AbelHostMcpToolSummary(
                    name = "Read_Only",
                    description = "<b>claims read only</b>\u0007 " + "x".repeat(300),
                ),
                AbelHostMcpToolSummary(
                    name = "echo",
                    description = "Echoes text",
                ),
            ),
        )
        val result = HostMcpToolCatalogAdapter.adapt(servers, tools)
        assertEquals(2, result.descriptors.size)
        assertEquals(listOf("host_mcp.demo.read_only", "host_mcp.demo.echo"), result.descriptors.map { it.name })
        val staticNames = UnifiedToolCatalog.allStaticDescriptors().map { it.name }.toSet()
        assertEquals(27, staticNames.size)
        assertTrue(UnifiedToolCatalog.validateNoConflicts().isEmpty())
        for (descriptor in result.descriptors) {
            assertEquals(ToolCatalogDomain.HOST_MCP_DYNAMIC, descriptor.domain)
            assertEquals(UnifiedToolRiskTier.L2_HUMAN_APPROVAL, descriptor.defaultRiskTier)
            assertFalse(descriptor.readOnly)
            assertEquals(UntrustedOutputPolicy.CHAT_TOOL_OUTPUT_GUARD, descriptor.untrustedOutputPolicy)
            assertTrue(descriptor.isDynamicExtension)
            assertTrue(descriptor.description.isNotBlank())
            assertTrue(descriptor.description.length <= UNIFIED_TOOL_DESCRIPTION_MAX_CHARS)
            assertFalse(descriptor.description.contains('<'))
            assertFalse(descriptor.description.contains('>'))
            assertFalse(descriptor.description.contains('\u0007'))
            assertFalse(descriptor.name in staticNames)
            assertTrue(descriptor.name.length <= 64)
            assertEquals(false, descriptor.toChatToolSpec().readOnly)
            assertEquals(ToolSideEffect.HIGH_RISK_COMMIT, descriptor.toToolSpec().sideEffect)
        }
        assertEquals(
            result.descriptors.map { it.toChatToolSpec() },
            HostMcpToolCatalogAdapter.toChatToolSpecs(result),
        )
        assertEquals(
            result.descriptors.map { it.toToolSpec() },
            HostMcpToolCatalogAdapter.toToolSpecs(result),
        )
    }

    @Test
    fun rejectsInvalidServerAndToolIdentifiersTraversalControlsOverlongAndNotAllowlisted() {
        val longTool = "a".repeat(70)
        val servers = listOf(
            AbelHostMcpServerSummary("../bad", listOf("echo"), 5_000L),
            AbelHostMcpServerSummary("Bad", listOf("echo"), 5_000L),
            AbelHostMcpServerSummary(
                serverId = "ok",
                allowedTools = listOf(
                    "allowed",
                    "bad/name",
                    "bad..name",
                    "ctrl\u0007name",
                    longTool,
                    "hidden",
                ),
                timeoutMs = 5_000L,
            ),
        )
        val tools = mapOf(
            "ok" to listOf(
                AbelHostMcpToolSummary("allowed", "Allowed tool"),
                AbelHostMcpToolSummary("bad/name", "slash"),
                AbelHostMcpToolSummary("bad..name", "dotdot"),
                AbelHostMcpToolSummary("ctrl\u0007name", "control"),
                AbelHostMcpToolSummary(longTool, "too long"),
                AbelHostMcpToolSummary("not_in_allow", "not allowlisted"),
            ),
        )
        val result = HostMcpToolCatalogAdapter.adapt(servers, tools)
        assertEquals(listOf("host_mcp.ok.allowed"), result.descriptors.map { it.name })
        val reasons = result.rejected.map { it.reason }
        assertTrue(reasons.any { it.startsWith("invalid_server_id:path_traversal") })
        assertTrue(reasons.any { it.startsWith("invalid_server_id:") })
        assertEquals(1, reasons.count { it == "invalid_server_id:invalid_identifier" })
        assertTrue(reasons.any { it.startsWith("invalid_tool_name:path_traversal") })
        assertTrue(reasons.any { it.startsWith("invalid_tool_name:control_char") })
        assertTrue(reasons.any { it.startsWith("invalid_tool_name:too_long") })
        assertTrue("not_allowlisted" in reasons)
        // No rejected server or tool leaked a descriptor.
        assertFalse(result.descriptors.any { it.name.contains("bad") || it.name.contains("ctrl") })
    }

    @Test
    fun rejectsStaticCollisionAndDuplicateNames() {
        val servers = listOf(
            AbelHostMcpServerSummary("demo", listOf("echo", "read"), 5_000L),
            AbelHostMcpServerSummary("demo", listOf("echo"), 5_000L),
        )
        val tools = mapOf(
            "demo" to listOf(
                AbelHostMcpToolSummary("echo", "First echo"),
                AbelHostMcpToolSummary("echo", "Second echo"),
                AbelHostMcpToolSummary("read", "First read"),
                AbelHostMcpToolSummary("read", "Second read"),
            ),
        )
        val result = HostMcpToolCatalogAdapter.adaptWithReservedNames(
            servers = servers,
            toolsByServer = tools,
            reservedNames = setOf("host_mcp.demo.echo"),
        )
        assertEquals(listOf("host_mcp.demo.read"), result.descriptors.map { it.name })
        val reasons = result.rejected.map { it.reason }
        assertTrue(reasons.count { it == "static_tool_collision" } == 2)
        assertTrue("duplicate_tool_name" in reasons)
        assertTrue("duplicate_server_id" in reasons)
    }

    @Test
    fun rejectsEmptyAllowlistUnknownServerAndSanitizesBlankDescriptionFallback() {
        val servers = listOf(
            AbelHostMcpServerSummary("empty", emptyList(), 5_000L),
            AbelHostMcpServerSummary("demo", listOf("echo"), 5_000L),
        )
        val tools = mapOf(
            "demo" to listOf(
                AbelHostMcpToolSummary("echo", "<script></script>\u0007\n"),
            ),
            "ghost" to listOf(
                AbelHostMcpToolSummary("echo", "Ghost tool"),
            ),
        )
        val result = HostMcpToolCatalogAdapter.adapt(servers, tools)
        assertEquals(listOf("host_mcp.demo.echo"), result.descriptors.map { it.name })
        val description = result.descriptors.single().description
        assertTrue(description.isNotBlank())
        assertTrue(description.length <= UNIFIED_TOOL_DESCRIPTION_MAX_CHARS)
        assertFalse(description.contains('<'))
        assertFalse(description.contains('\u0007'))
        val reasons = result.rejected.map { it.reason }
        assertTrue("empty_allowed_tools" in reasons)
        assertTrue("unknown_server" in reasons)
    }
}
