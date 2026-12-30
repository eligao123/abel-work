package org.mobileagent.v2.app.remote.tunnel

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AbelBackendDeployCatalogTest {

    @Test
    fun selectionGeneratesExactDeployAndHostdPlanCommands() {
        val minimal = AbelBackendSelection()
        assertEquals(listOf(AbelBackendModule.CORE), minimal.selectedModules())
        assertEquals("./scripts/deploy_abel_backend.sh --modules core --pair", minimal.deployCommand())
        assertEquals("abel-hostd deploy plan --profile minimal", minimal.hostdPlanCommand())
        assertTrue(minimal.summaryBadge().contains("仅核心直连"))

        val withRag = AbelBackendSelection(enableRag = true, enableOps = false)
        assertEquals(
            listOf(AbelBackendModule.CORE, AbelBackendModule.LOCAL_RAG),
            withRag.selectedModules(),
        )
        assertEquals("./scripts/deploy_abel_backend.sh --modules core,rag --pair", withRag.deployCommand())
        assertEquals("abel-hostd deploy plan --profile standard", withRag.hostdPlanCommand())

        val withOps = AbelBackendSelection(enableRag = false, enableOps = true)
        assertEquals("./scripts/deploy_abel_backend.sh --modules core,ops --pair", withOps.deployCommand())
        assertEquals("abel-hostd deploy plan --profile minimal --with-ops", withOps.hostdPlanCommand())

        val full = AbelBackendSelection(enableRag = true, enableOps = true)
        assertEquals("./scripts/deploy_abel_backend.sh --modules core,rag,ops --pair", full.deployCommand())
        assertEquals("abel-hostd deploy plan --profile full", full.hostdPlanCommand())

        listOf(minimal, withRag, withOps, full).forEach { sel ->
            val combined = "${sel.deployCommand()} ${sel.hostdPlanCommand()} ${sel.summaryBadge()}"
            assertFalse(combined.contains("token", ignoreCase = true))
            assertFalse(combined.contains("sk-"))
            assertFalse(combined.contains("pair_"))
        }
    }

    @Test
    fun unifiedEntrySummaryReflectsOptionalBackendsCleanly() {
        assertEquals(
            "未配对电脑",
            AbelBackendDeployCatalog.unifiedEntrySummary("未配对电脑", marsOpsConfigured = false, auditedNodeEnabled = false),
        )
        assertEquals(
            "已配对 1 台 · 书房主机 · 已配运维后台",
            AbelBackendDeployCatalog.unifiedEntrySummary("已配对 1 台 · 书房主机", marsOpsConfigured = true, auditedNodeEnabled = false),
        )
        assertEquals(
            "已配对 1 台 · 书房主机 · 已配运维后台 · 另启远端主机",
            AbelBackendDeployCatalog.unifiedEntrySummary("已配对 1 台 · 书房主机", marsOpsConfigured = true, auditedNodeEnabled = true),
        )
    }

    @Test
    fun dialogAndCatalogRespectEyeCareAndPlainLanguageRules() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        val catalog = File(root, "remote/tunnel/AbelBackendDeployCatalog.kt").readText()
        val dialog = File(root, "remote/tunnel/AbelWorkTunnelDialog.kt").readText()

        val forbidden = listOf(
            "Color." + "BLACK",
            "Color." + "WHITE",
            "Color." + "parseColor",
            "Web" + "View",
        )
        val pureHex = Regex("(?i)(?:#|0x[0-9a-f]{2})(?:0{6}|f{6})(?![0-9a-f])")
        for ((name, src) in listOf("catalog" to catalog, "dialog" to dialog)) {
            forbidden.forEach { tok ->
                assertFalse(src.contains(tok), "$name must not contain $tok")
            }
            assertFalse(pureHex.containsMatchIn(src), "$name must not contain pure endpoint hex literals")
        }
        assertTrue(dialog.contains("backendHubCard = buildBackendHubCard()"))
        assertTrue(dialog.contains("listOf(statusCard, workHubCard, hostsCard, pairingCard, backendHubCard)"))
        assertTrue(dialog.contains("MarsMatteSurfacePolicy.resolve(palette)"))
        assertTrue(dialog.contains("renderBackendHubCard()"))
        assertFalse(dialog.contains("托管外部 CLI"))
        assertFalse(dialog.contains("隔离沙箱"))
    }
}
