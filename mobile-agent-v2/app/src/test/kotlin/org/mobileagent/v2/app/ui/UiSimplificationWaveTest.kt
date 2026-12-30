package org.mobileagent.v2.app.ui

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ui.input.LocalChatFallbackMode
import java.io.File

/** Wave UI-SIMPLIFY-A: source-level contracts for the 4-page UI simplification and RAM guard wiring. */
class UiSimplificationWaveTest {
    private val touchedKotlinFiles = listOf(
        "offline/llm/OfflineLlmEngine.kt",
        "offline/llm/OfflineLlmLifecycleManager.kt",
        "offline/EmergencyPanelView.kt",
        "SettingsPanelSection.kt",
        "ui/input/MarsControlPrefs.kt",
        "remote/tunnel/AbelWorkTunnelDialog.kt",
        "remote/tunnel/AbelQrScannerActivity.kt",
        "MainActivity.kt",
    )

    @Test
    fun `emergency panel puts encyclopedia first and folds outdoor navigation by default`() {
        val emergency = source("offline/EmergencyPanelView.kt")
        val kbIndex = emergency.indexOf("val kbCard =")
        val navIndex = emergency.indexOf("val navCard =")
        assertTrue(kbIndex >= 0, "kbCard must be declared")
        assertTrue(navIndex > kbIndex, "kbCard must be added before navCard")
        assertTrue(emergency.contains("private var navExpanded = false"))
        val navBodyInit = emergency.substringAfter("navBody = LinearLayout(context).apply {")
            .substringBefore("navCard.addView(navBody")
        assertTrue(navBodyInit.contains("visibility = View.GONE"), "nav body must default to GONE")
        val navToggle = emergency.substringAfter("private fun toggleNavSection()")
            .substringBefore("private fun updateNavHeader()")
        assertTrue(navToggle.contains("navExpanded = !navExpanded"))
        assertTrue(navToggle.contains("navBody.visibility = if (navExpanded) View.VISIBLE else View.GONE"))

        val navHeaderInit = emergency.substringAfter("navHeader = TextView(context).apply {")
            .substringBefore("navCard.addView(navHeader")
        assertTrue(navHeaderInit.contains("minHeight = dp(48)"))
        assertTrue(navHeaderInit.contains("isClickable = true"))
        assertTrue(emergency.contains("户外定位与路书（坐标 / GPX）"))

        assertTrue(emergency.contains("text = \"离线急救百科\""))
        assertTrue(emergency.contains("急救库已就绪（内置 + 扩展）"))
        assertTrue(emergency.contains("内置急救库已就绪"))
        assertTrue(emergency.contains("尚未安装急救百科库"))
        assertFalse(emergency.contains("offline/kb_zh.db"), "raw seed path must not be shown in status line")
        assertFalse(emergency.contains("offline/updates/kb_zh.db"), "raw update path must not be shown in status line")
        assertTrue(emergency.contains("搜急救词，如：止血、CPR"))
        assertTrue(emergency.contains("row(kbCard, \"搜索百科\", Role.PRIMARY_ACTION)"))

        val kbCardBuild = emergency.substringAfter("val kbCard = LinearLayout(context)")
            .substringBefore("val navCard = LinearLayout(context)")
        assertTrue(kbCardBuild.indexOf("resultsContainer") < kbCardBuild.indexOf("导入本地百科库 (.db)"),
            "import .db button must sit below results/LLM section")
        assertTrue(kbCardBuild.contains("buildLlmSection(kbCard)"))
        assertTrue(emergency.contains("localModelManager.activeInstalledModel(LocalModelCategory.OFFLINE_LLM)?.item?.displayName"))
        assertTrue(emergency.contains("设置 → 模型与智能编排 → 本机离线大模型"))
        assertFalse(emergency.contains("设置 → 本地模型"))

        val activity = source("MainActivity.kt")
        val emergencyDialog = activity.substringAfter("onOpenEmergencyTools = {")
            .substringBefore("onRequestFullExit =")
        val beforeConstruction = emergencyDialog.substringBefore("EmergencyPanelView(")
        assertFalse(beforeConstruction.contains("requestCoarseLocation(null)"),
            "opening emergency tools must not eagerly request location")
        assertTrue(emergencyDialog.contains("requestLocation = { requestCoarseLocation(null) }"))
    }

    @Test
    fun `settings moves local llm card into model section and folds catalog source controls`() {
        val settings = source("SettingsPanelSection.kt")
        val localModel = source("SettingsLocalModelSection.kt")
        val modelSection = settings.substringAfter("private fun buildModelOrchestrationSection()")
            .substringBefore("private fun buildVoicePersonaSection(")
        assertTrue(modelSection.contains("addView(buildLocalLlmCatalogCard(), cardLayout())"))
        assertTrue(
            modelSection.indexOf("buildLocalLlmCatalogCard()") <
                modelSection.indexOf("addSettingsAdvancedFold(\"高级模型与预算参数\""),
            "offline model card must sit before advanced model/budget fold",
        )
        val voiceSection = settings.substringAfter("private fun buildVoicePersonaSection(")
            .substringBefore("internal fun authorizeVoiceSettings(")
        assertFalse(voiceSection.contains("addView(buildLocalLlmCatalogCard()"))

        val card = localModel.substringAfter("fun SettingsPanelSection.buildLocalLlmCatalogCard()")
            .substringBefore("private data class LocalLlmOverflowEntry(")
        assertTrue(card.contains("card(\"本机离线大模型\")"))
        assertTrue(card.contains("断网或纯本机模式时自动接管，全程不上传云端。"))
        assertTrue(card.contains("获取推荐模型"))
        assertTrue(card.contains("contentDescription = \"更多模型操作\""))
        assertTrue(card.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertTrue(card.contains("maxLines = 1"))
        assertTrue(card.contains("minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertTrue(card.contains("minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)"))
        assertFalse(card.contains("llmSpinner"), "model switcher must move into overflow dialog")
        assertFalse(card.contains("llmTrustBadge"), "trust badge must not be flat on the slim card")
        assertFalse(card.contains("llmCatalogUrlInput"))
        assertFalse(card.contains("llmAllowUnsignedSwitch"))
        assertFalse(card.contains("检查模型更新"))
        assertFalse(card.contains("高级：自定义模型源与版本"))

        val overflow = localModel.substringAfter("private fun SettingsPanelSection.localLlmOverflowEntries(")
            .substringBefore("internal fun SettingsPanelSection.showLocalLlmOverflowMenu()")
        for (label in listOf("切换模型", "从文件导入 (.gguf)", "检查模型更新", "断网与隐私策略", "高级：自定义模型源与版本")) {
            assertTrue(overflow.contains("\"$label\""), "overflow must keep $label reachable")
        }
        assertTrue(overflow.contains("showLocalLlmSwitchDialog()"))
        assertTrue(overflow.contains("refreshLocalLlmCatalog()"))
        assertTrue(overflow.contains("showLocalLlmPrivacyPolicyDialog()"))
        assertTrue(overflow.contains("showLocalLlmAdvancedSourceDialog()"))
        val privacy = localModel.substringAfter("fun SettingsPanelSection.showLocalLlmPrivacyPolicyDialog()")
            .substringBefore("fun SettingsPanelSection.showLocalLlmAdvancedSourceDialog()")
        assertTrue(privacy.contains("LocalChatFallbackMode.entries"))
        assertTrue(privacy.contains("localChatFallbackMode"))
        val advanced = localModel.substringAfter("fun SettingsPanelSection.showLocalLlmAdvancedSourceDialog()")
            .substringBefore("internal fun SettingsPanelSection.updateOfflineAsrPrefs(")
        assertTrue(advanced.contains("llmCatalogRevisionText"))
        assertTrue(advanced.contains("llmCatalogUrlInput"))
        assertTrue(advanced.contains("llmAllowUnsignedSwitch"))
        assertTrue(advanced.contains("模型目录地址（HTTPS；局域网 Mars Ops 允许 http://127.0.0.1 或 http://10.0.2.2）"))
        assertTrue(advanced.contains("允许未签名自定义源（仅限你信任的镜像）"))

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
        assertFalse(render.contains("revision"))
        assertFalse(render.contains("SHA-256"))
        assertFalse(render.contains("GGUF"))
        assertFalse(render.contains("Q4_K_M"))

        assertEquals("优先云端，断网自动切本地", LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK.labelZh)
        assertEquals("全程仅本机（最隐私）", LocalChatFallbackMode.LOCAL_ONLY_PRIVACY.labelZh)
        assertEquals("仅用云端", LocalChatFallbackMode.CLOUD_ONLY.labelZh)
    }

    @Test
    fun `qr scanner hides action bar and applies real window insets`() {
        val scanner = source("remote/tunnel/AbelQrScannerActivity.kt")
        assertTrue(scanner.contains("actionBar?.hide()"))
        assertTrue(scanner.contains("requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)"))
        val create = scanner.substringAfter("override fun onCreate(savedInstanceState: Bundle?)")
            .substringBefore("val currentPalette")
        val featureIdx = create.indexOf("requestWindowFeature")
        val actionBarIdx = create.indexOf("actionBar?.hide()")
        assertTrue(featureIdx >= 0 && actionBarIdx > featureIdx,
            "requestWindowFeature must run before actionBar?.hide() (featureIdx=$featureIdx, actionBarIdx=$actionBarIdx)")
        assertTrue(scanner.contains("root.setOnApplyWindowInsetsListener"))
        assertTrue(scanner.contains("root.requestApplyInsets()"))
        val insets = scanner.substringAfter("root.setOnApplyWindowInsetsListener")
            .substringBefore("MarsLegacyPanelStyler.apply(root")
        assertTrue(insets.contains("WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()"))
        assertTrue(insets.contains("insets.systemWindowInsetTop"))
        assertTrue(insets.contains("insets.systemWindowInsetBottom"))
        assertTrue(insets.contains("topInset + dp(20)"))
        assertTrue(insets.contains("bottomInset + dp(24)"))
        assertTrue(insets.contains("root.requestLayout()"))
    }

    @Test
    fun `pair dialog promotes scan, folds manual pairing and hides desktop eye when unpaired`() {
        val dialog = source("remote/tunnel/AbelWorkTunnelDialog.kt")
        val pairing = dialog.substringAfter("private fun buildPairingCard()")
            .substringBefore("private fun toggleManualPairSection()")
        assertTrue(pairing.contains("scanButton = actionButton(\"扫码连接电脑\", Role.PRIMARY_ACTION)"))
        assertTrue(pairing.indexOf("scanButton = actionButton") < pairing.indexOf("manualPairToggle = TextView"))
        assertTrue(pairing.contains("1. 在电脑终端运行 abel-hostd up"))
        assertTrue(pairing.contains("2. 点击上方按钮扫码配对"))
        val toggleInit = pairing.substringAfter("manualPairToggle = TextView(activity).apply {")
            .substringBefore("addView(manualPairToggle")
        assertTrue(toggleInit.contains("minHeight = activity.dp(48)"))
        assertTrue(toggleInit.contains("isClickable = true"))
        val manualBodyInit = pairing.substringAfter("manualPairBody = column().apply {")
            .substringBefore("addView(manualPairBody")
        assertTrue(manualBodyInit.contains("visibility = View.GONE"))
        assertTrue(pairing.contains("manualPairBody.addView(ticketInput"))
        assertTrue(pairing.contains("manualPairBody.addView(deviceNameInput"))
        assertTrue(pairing.contains("manualPairBody.addView(pairButton"))
        assertTrue(pairing.contains("pairButton = actionButton(AbelWorkTunnelCopy.PAIR_ACTION, Role.SECONDARY_ACTION)"))
        assertTrue(dialog.contains("手动粘贴配对码  \$arrow"))

        val render = dialog.substringAfter("private fun render(state: AbelWorkTunnelUiState)")
            .substringBefore("private fun applyStaticCardSurfaces()")
        assertTrue(render.contains("val desktopEyeVisible = hosts.isNotEmpty() && state.nativeBackendReady && desktopEyeHostId != null"))
        assertTrue(render.contains("desktopEyeButton.visibility = if (desktopEyeVisible) View.VISIBLE else View.GONE"))
        assertTrue(render.contains("desktopEyeButton.isEnabled = desktopEyeVisible && idle"))
        assertTrue(render.contains("desktopEyeHintText.visibility = if (desktopEyeVisible && desktopEyeHint.isNotBlank()) View.VISIBLE else View.GONE"))
        assertTrue(render.contains("bottomGuideText.visibility = if (hosts.isEmpty()) View.GONE else View.VISIBLE"))
        assertTrue(dialog.contains("AbelWorkTunnelCopy.PAIRING_GUIDE"))
    }

    @Test
    fun `home recovery and dictation copy strip duplicate actions and point to voice settings`() {
        val activity = source("MainActivity.kt")
        val recovery = activity.substringAfter("private fun refreshAccessibilityRecovery(")
            .substringBefore("internal fun canShowCareConfirmation(")
        assertTrue(recovery.contains(".removeSuffix(\"　去设置 ›\")"))
        assertTrue(recovery.contains(".removeSuffix(\"去设置 ›\")"))
        assertTrue(recovery.contains(".removeSuffix(\"打开无障碍设置\")"))
        assertTrue(recovery.contains("val message = if (elderUi) {"))
        val dictation = activity.substringAfter("internal fun showChatDictationError(")
            .substringBefore("internal fun appendChatDictation(")
        assertTrue(dictation.contains("\"ASR_LOCAL_UNAVAILABLE\" -> \"请先在「设置 → 语音与交互」安装本机语音模型\""))
    }

    @Test
    fun `touched kotlin files avoid pure black and pure white literals or system constants`() {
        val forbidden = Regex(
            """(?:Color\.(?:BLACK|WHITE)|#(?:000000|ffffff|000|fff)(?![0-9a-fA-F])|0x(?:FF000000|FFFFFFFF))""",
            RegexOption.IGNORE_CASE,
        )
        for (file in touchedKotlinFiles) {
            val content = source(file)
            val match = forbidden.find(content)
            assertFalse(match != null, "$file must not use pure black/white: ${match?.value}")
        }
    }

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }
}