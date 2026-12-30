package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.formatLocalLlmPrimaryAction
import org.mobileagent.v2.app.formatLocalLlmStatusText
import org.mobileagent.v2.app.localLlmPlainDisplayName
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelErrorCode
import org.mobileagent.v2.app.model.LocalModelInstallState
import org.mobileagent.v2.app.model.LocalModelPackageItem
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentBackend
import org.mobileagent.v2.app.remote.tunnel.AbelHostManifestSnapshot
import org.mobileagent.v2.app.remote.tunnel.supportedAgentBackendsFromManifest
import org.mobileagent.v2.app.ui.input.MarsSettingsPresentation
import org.mobileagent.v2.app.ui.input.ModelOrchestrationCopy
import java.io.File

/** UI-SUBTRACTION-UNIFY: source and pure-function contracts for the five slimmed/unified surfaces. */
class UiSubtractionUnifyContractTest {
    private val touchedSourceFiles = listOf(
        "SettingsLocalModelSection.kt",
        "model/LocalModelPackageContract.kt",
        "SettingsOtaController.kt",
        "remote/tunnel/AbelWorkTunnelDialog.kt",
        "ui/memory/MemoryHubWorkstreamPane.kt",
        "ui/memory/MemoryRagSearchSection.kt",
        "ui/memory/MemoryHubUiController.kt",
        "ui/widget/MarsSoulArchiveView.kt",
        "ui/input/MarsSettingsContract.kt",
        "ui/input/ModelOrchestrationCopy.kt",
    )

    @Test
    fun `local llm card is slim with one plain status line and overflow keeps every advanced entry`() {
        val localModel = source("SettingsLocalModelSection.kt")
        val card = localModel.substringAfter("fun SettingsPanelSection.buildLocalLlmCatalogCard()")
            .substringBefore("private data class LocalLlmOverflowEntry(")
        assertTrue(card.contains("card(\"本机离线大模型\")"))
        assertTrue(card.contains("断网或纯本机模式时自动接管，全程不上传云端。"))
        assertTrue(card.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(card.contains("maxLines = 1"))
        assertTrue(card.contains("获取推荐模型"))
        assertTrue(card.contains("contentDescription = \"更多模型操作\""))
        assertTrue(card.contains("minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertTrue(card.contains("minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertTrue(card.contains("bindLocalModelListeners()"))
        assertTrue(card.contains("renderLocalLlmCatalog()"))
        listOf(
            "llmSpinner",
            "llmTrustBadge",
            "llmMetaText",
            "llmRecommendedBadge",
            "llmCatalogUrlInput",
            "llmAllowUnsignedSwitch",
            "llmFallbackSpinner",
            "检查模型更新",
            "断网与隐私策略",
            "高级：自定义模型源与版本",
        ).forEach { flat ->
            assertFalse(card.contains(flat), "slim LLM card must not keep flat '$flat'")
        }

        val overflow = localModel.substringAfter("private fun SettingsPanelSection.localLlmOverflowEntries(")
            .substringBefore("internal fun SettingsPanelSection.showLocalLlmOverflowMenu()")
        listOf(
            "切换模型",
            "从文件导入 (.gguf)",
            "检查模型更新",
            "断网与隐私策略",
            "高级：自定义模型源与版本",
        ).forEach { entry ->
            assertTrue(overflow.contains("\"$entry\""), "overflow menu must keep $entry reachable")
        }
        assertTrue(overflow.contains("showLocalLlmSwitchDialog()"))
        assertTrue(overflow.contains("refreshLocalLlmCatalog()"))
        assertTrue(overflow.contains("showLocalLlmPrivacyPolicyDialog()"))
        assertTrue(overflow.contains("showLocalLlmAdvancedSourceDialog()"))
        assertTrue(localModel.contains(".setTitle(\"更多模型操作\")"))
        assertTrue(localModel.contains("title = \"切换模型\""))
        assertTrue(localModel.contains(".setTitle(\"断网与隐私策略\")"))
        assertTrue(localModel.contains(".setTitle(\"高级：自定义模型源与版本\")"))

        val status = localModel.substringAfter("internal fun formatLocalLlmStatusText(")
            .substringBefore("internal fun formatLocalLlmPrimaryAction(")
        assertTrue(status.contains("正在检查文件完整性…"))
        assertFalse(status.contains("SHA-256"))
        assertFalse(status.contains("GGUF"))
        assertFalse(status.contains("Q4_K_M"))
        assertFalse(status.contains("revision"))
        val primary = localModel.substringAfter("internal fun formatLocalLlmPrimaryAction(")
            .substringBefore("private fun localLlmStateSemantic(")
        assertTrue(primary.contains("获取推荐模型"))
        assertTrue(primary.contains("取消（"))
        assertTrue(primary.contains("使用中 ✓"))

        val render = localModel.substringAfter("fun SettingsPanelSection.renderLocalLlmCatalog(")
            .substringBefore("private fun SettingsPanelSection.applyLocalLlmPrimaryButton(")
        assertTrue(render.contains("formatLocalLlmStatusText("))
        assertTrue(render.contains("applyLocalLlmPrimaryButton("))
        listOf("SHA-256", "GGUF", "Q4_K_M", "revision").forEach { jargon ->
            assertFalse(render.contains(jargon), "normal LLM render must not expose $jargon")
        }
        assertTrue(localModel.contains("正在检查文件完整性…"))
        assertFalse(localModel.contains("正在校验 SHA-256…"))
        assertFalse(localModel.contains("校验 SHA-256"))
    }

    @Test
    fun `local llm status and primary copy stay short plain and free of engineering words`() {
        val item = sampleLlm()
        assertEquals("Qwen3 4B Instruct", localLlmPlainDisplayName(item))
        val installed = LocalModelInstallState.Installed(
            modelId = item.modelId,
            category = item.category,
            directory = File("models/llm/qwen3-4b-instruct-q4_k_m"),
            installedBytes = 2_500_000_000L,
            primaryEntrySha256 = "abc",
        )
        val error = LocalModelInstallState.Error(
            LocalModelErrorCode.NETWORK_ERROR,
            "SHA-256 GGUF Q4_K_M revision 7 failed",
        )
        val states = listOf(
            LocalModelInstallState.NotInstalled to false,
            LocalModelInstallState.Downloading(1_000L, 4_000L, 35) to false,
            LocalModelInstallState.Verifying to false,
            installed to true,
            installed to false,
            error to false,
        )
        val forbidden = listOf("SHA-256", "GGUF", "Q4_K_M", "描述符", "校验和", "签发", "revision")
        states.forEach { (state, active) ->
            val text = formatLocalLlmStatusText(item, state, isActive = active, developerMode = false)
            assertTrue(text.isNotBlank())
            assertTrue(text.length <= 40, "normal LLM status must fit one short line: $text (${text.length})")
            forbidden.forEach { word ->
                assertFalse(text.contains(word, ignoreCase = true), "normal status leaked '$word': $text")
            }
        }
        assertEquals(
            "暂时下载不了，可以先从文件导入",
            formatLocalLlmStatusText(item, error, isActive = false, developerMode = false),
        )
        assertEquals("正在检查文件完整性…", formatLocalLlmStatusText(item, LocalModelInstallState.Verifying, false, false))
        assertEquals("获取推荐模型", formatLocalLlmPrimaryAction(LocalModelInstallState.NotInstalled, false, true))
        assertEquals("取消（35%）", formatLocalLlmPrimaryAction(LocalModelInstallState.Downloading(1, 4, 35), false, true))
        assertEquals("检查中…", formatLocalLlmPrimaryAction(LocalModelInstallState.Verifying, false, true))
        assertEquals("使用中 ✓", formatLocalLlmPrimaryAction(installed, true, true))
        assertEquals("启用", formatLocalLlmPrimaryAction(installed, false, true))

        val manifest = DefaultLocalModelManifest.MANIFEST
        val simpleSummaries = manifest.models.filter {
            it.category == LocalModelCategory.EMBEDDING ||
                it.category == LocalModelCategory.OFFLINE_LLM ||
                it.category == LocalModelCategory.KNOWLEDGE_BASE
        }
        assertTrue(simpleSummaries.isNotEmpty())
        simpleSummaries.forEach { entry ->
            assertTrue(entry.summary.isNotBlank(), "${entry.modelId} summary must not be blank")
            assertTrue(entry.summary.length <= 40, "${entry.modelId} summary is too long: ${entry.summary}")
            forbidden.forEach { word ->
                assertFalse(
                    entry.summary.contains(word, ignoreCase = true),
                    "${entry.modelId} summary leaked '$word': ${entry.summary}",
                )
            }
            assertFalse(entry.summary.contains("Embedding", ignoreCase = true))
        }
    }

    @Test
    fun `abel work dialog uses matte capsule segments hides single backend and gates desktop eye on readiness`() {
        val dialog = source("remote/tunnel/AbelWorkTunnelDialog.kt")
        assertTrue(dialog.contains("private lateinit var agentBackendRow: LinearLayout"))
        assertTrue(dialog.contains("if (supportedAgentBackends.size <= 1)"))
        assertTrue(dialog.contains("agentBackendRow.visibility = if (supportedAgentBackends.size <= 1) View.GONE else View.VISIBLE"))
        assertTrue(dialog.contains("selectedAgentBackend = supportedAgentBackends.firstOrNull() ?: AbelHostAgentBackend.ABEL"))
        assertTrue(dialog.contains("AbelHostAgentBackend.entries.forEach"))
        assertTrue(dialog.contains("actionButton(backend.label, Role.SECONDARY_ACTION)"))
        assertTrue(dialog.contains("agentStartButton = actionButton(AbelHostAgentCopy.START_ACTION, Role.PRIMARY_ACTION)"))
        assertFalse(dialog.contains("actionButton(backend.label, Role.PRIMARY_ACTION)"))

        val segment = dialog.substringAfter("private fun applyMatteSegmentStyle(")
            .substringBefore("private fun label(")
        assertTrue(segment.contains("MarsDrawables.matteCapsule("))
        assertTrue(segment.contains("palette.primaryActionFill"))
        assertTrue(segment.contains("palette.surfaceInput"))
        assertTrue(segment.contains("palette.accentPrimary"))
        assertTrue(segment.contains("palette.borderSubtle"))
        assertTrue(segment.contains("0.85f"))
        assertFalse(segment.contains("Role.PRIMARY_ACTION"))

        val renderAgent = dialog.substringAfter("private fun renderAgentCard()")
            .substringBefore("private fun agentStateSemantic(")
        assertTrue(renderAgent.contains("applyMatteSegmentStyle(button, selectedAgentBackend == backend, idle)"))
        assertTrue(renderAgent.contains("agentRefreshButton.visibility = if (hasTask) View.VISIBLE else View.GONE"))
        assertTrue(renderAgent.contains("agentCancelButton.visibility = if (activeTask) View.VISIBLE else View.GONE"))
        assertFalse(renderAgent.contains("Role.PRIMARY_ACTION"))

        val hubTabs = dialog.substringAfter("private fun renderHubTabs(jobState: AbelHostJobUiState)")
            .substringBefore("private fun buildJobsSection()")
        assertTrue(hubTabs.contains("applyMatteSegmentStyle(hubCodingTabButton, codingActive, true)"))
        assertTrue(hubTabs.contains("applyMatteSegmentStyle(hubTasksTabButton, !codingActive, true)"))
        assertFalse(hubTabs.contains("Role.PRIMARY_ACTION"))

        val render = dialog.substringAfter("private fun render(state: AbelWorkTunnelUiState)")
            .substringBefore("private fun buildAgentSection()")
        assertTrue(render.contains("val desktopEyeVisible = hosts.isNotEmpty() && state.nativeBackendReady && desktopEyeHostId != null"))
        assertTrue(render.contains("desktopEyeButton.visibility = if (desktopEyeVisible) View.VISIBLE else View.GONE"))
        assertTrue(render.contains("desktopEyeButton.isEnabled = desktopEyeVisible && idle"))

        assertTrue(supportedAgentBackendsFromManifest(null).isEmpty())
        val withoutAgent = AbelHostManifestSnapshot.parse(
            """{"schema":"abel-hostd.manifest.v1","schema_version":1,"hostd_version":"1.0.0","host_label":"lab","os":"linux","arch":"x86_64","tools":{},"rpcs":[{"tool_id":"host.ping","effect_tier":"read_only"}]}""",
        )
        assertTrue(supportedAgentBackendsFromManifest(withoutAgent).isEmpty())
        val withAgent = AbelHostManifestSnapshot.parse(
            """{"schema":"abel-hostd.manifest.v1","schema_version":1,"hostd_version":"1.0.0","host_label":"lab","os":"linux","arch":"x86_64","tools":{},"rpcs":[{"tool_id":"agent.run","effect_tier":"gated"}]}""",
        )
        assertEquals(listOf(AbelHostAgentBackend.CLAUDE_CODE, AbelHostAgentBackend.CODEX), supportedAgentBackendsFromManifest(withAgent))
        assertEquals(
            listOf(AbelHostAgentBackend.ABEL),
            supportedAgentBackendsFromManifest(withAgent.copy(agentBackends = listOf("abel", "unknown"))),
        )
    }

    @Test
    fun `web search dialog uses plain labels and only reveals matching fields`() {
        val ota = source("SettingsOtaController.kt")
        val web = ota.substringAfter("internal fun SettingsPanelSection.showWebSearchConfigDialog()")
            .substringBefore("internal fun SettingsPanelSection.showMarsOpsConfig()")
        assertTrue(web.contains("val urlGroup = column()"))
        assertTrue(web.contains("val keyGroup = column()"))
        assertTrue(web.contains("\"自定义搜索地址（可选）\""))
        assertTrue(web.contains("\"搜索密钥（可选）\""))
        assertTrue(web.contains("选填密钥（留空自动用内置）"))
        assertFalse(web.contains("Endpoint URL"))
        assertFalse(web.contains("Search API Key"))
        assertFalse(web.contains("Tavily / Brave / Serper Key"))
        assertTrue(web.contains("urlGroup.visibility = if (chosen == \"searxng\") View.VISIBLE else View.GONE"))
        assertTrue(web.contains("keyGroup.visibility = if (chosen.isNotEmpty()) View.VISIBLE else View.GONE"))
        assertTrue(web.indexOf("urlGroup.visibility") < web.indexOf("val providerSelector"))
        assertTrue(Regex("applyProviderVisibility\\(\\)").findAll(web).count() >= 3,
            "visibility must apply on open and after each provider selection")
        assertTrue(web.contains("selectedIdx = idx"))
        assertTrue(web.contains("applyProviderVisibility()"))
    }

    @Test
    fun `memory lessons slim rows and rag search actions stay behind developer mode and empty state`() {
        val pane = source("ui/memory/MemoryHubWorkstreamPane.kt")
        assertTrue(pane.contains("\"清空经验\""))
        val renderStart = pane.indexOf("private fun renderLessons()")
        val renderEnd = pane.indexOf("private fun renderNotes()", renderStart)
        assertTrue(renderStart >= 0 && renderEnd > renderStart)
        val render = pane.substring(renderStart, renderEnd)
        assertTrue(render.contains("orientation = HORIZONTAL"))
        assertTrue(render.contains("val textColumn = LinearLayout(context).apply"))
        assertTrue(render.contains("row.addView(textColumn, LayoutParams(0, -2, 1f))"))
        assertTrue(render.contains("LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)"))
        assertTrue(render.contains("minWidth = MemoryHubWidgets.dp(context, 48)"))
        assertTrue(render.contains("minHeight = MemoryHubWidgets.dp(context, 48)"))
        assertEquals(1, Regex("MemoryHubWidgets\\.button\\(").findAll(render).count())

        val rag = source("ui/memory/MemoryRagSearchSection.kt")
        assertTrue(rag.contains("private val developerMode: Boolean = false,"))
        assertTrue(rag.contains("syncButton.visibility = if (developerMode) View.VISIBLE else View.GONE"))
        assertTrue(rag.contains("val showClear = !input.text.isNullOrBlank() || showResults"))
        assertTrue(rag.contains("clearButton.visibility = if (showClear) View.VISIBLE else View.GONE"))
        assertTrue(rag.contains("actionRow.visibility = if (showClear || developerMode) View.VISIBLE else View.GONE"))
        assertTrue(rag.contains("render(controller.currentState)"))

        val controller = source("ui/memory/MemoryHubUiController.kt")
        assertTrue(controller.contains("developerMode = view.developerModeEnabled"))
        val soul = source("ui/widget/MarsSoulArchiveView.kt")
        assertTrue(soul.contains("internal val developerModeEnabled: Boolean get() = developerMode"))
    }

    @Test
    fun `settings routing subtitle uses plain slow-fast thinking copy`() {
        assertEquals("自动匹配快慢思考", ModelOrchestrationCopy.pathwayModeLabel("SHADOW", "影子验证", false))
        val summary = MarsSettingsPresentation.modelOrchestrationSummary(
            modelShort = "gpt-5",
            l3Label = "自动策略",
            l2Label = "旧版默认（关闭）",
            fastOrchestratorEnabled = true,
            pathwayModeName = "SHADOW",
            pathwayLabel = "影子验证",
            developerMode = false,
        )
        assertTrue(summary.contains("自动匹配快慢思考"))
        assertFalse(summary.contains("智能辅助路由试运行"))
        assertFalse(summary.contains("影子"))

        val contract = source("ui/input/MarsSettingsContract.kt")
        assertTrue(contract.contains("\"SHADOW\" -> \"自动匹配快慢思考\""))
        assertFalse(contract.contains("智能辅助路由试运行"))
        val copy = source("ui/input/ModelOrchestrationCopy.kt")
        assertTrue(copy.contains("\"SHADOW\" -> \"自动匹配快慢思考\""))
        assertFalse(copy.contains("智能辅助路由试运行"))
    }

    @Test
    fun `touched source files avoid pure black and pure white literals`() {
        val forbidden = Regex(
            """(?:Color\.(?:BLACK|WHITE)|#(?:000000|ffffff|000|fff)(?![0-9a-fA-F])|0x(?:FF000000|FFFFFFFF))""",
            RegexOption.IGNORE_CASE,
        )
        for (file in touchedSourceFiles) {
            val content = source(file)
            val match = forbidden.find(content)
            assertFalse(match != null, "$file must not use pure black/white: ${match?.value}")
        }
    }

    private fun sampleLlm(): LocalModelPackageItem = LocalModelPackageItem(
        modelId = "qwen3-4b-instruct-q4_k_m",
        category = LocalModelCategory.OFFLINE_LLM,
        displayName = "Qwen3 4B Instruct（Q4_K_M · 中文推荐）",
        quantization = "Q4_K_M",
        sizeBytes = 2_500_000_000L,
        sha256 = "",
        downloadUrls = emptyList(),
        entryFiles = listOf("qwen3-4b-instruct-q4_k_m.gguf"),
        recommended = true,
    )

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }
}
