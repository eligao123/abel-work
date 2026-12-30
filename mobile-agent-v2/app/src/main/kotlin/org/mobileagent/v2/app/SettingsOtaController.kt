package org.mobileagent.v2.app

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Handler
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.TextUtils
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.ScrollView
import android.widget.Switch
import android.widget.Toast
import android.widget.TextView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import org.mobileagent.v2.app.chat.FamilyTerm
import org.mobileagent.v2.app.chat.FamilyTermKind
import org.mobileagent.v2.app.chat.SoulDocumentStore
import org.mobileagent.v2.app.execution.ui.HostMutationAuthorizer
import org.mobileagent.v2.app.execution.ui.WorkstationRemotePanelSection
import org.mobileagent.v2.app.fastbrain.OemCheckupItem
import org.mobileagent.v2.app.fastbrain.OemCheckupNavigator
import org.mobileagent.v2.app.funnel.PathwayExecutionMode
import org.mobileagent.v2.app.model.CatalogTrustState
import org.mobileagent.v2.app.model.DefaultLocalModelManifest
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelInstallState
import org.mobileagent.v2.app.model.LocalModelManifest
import org.mobileagent.v2.app.model.LocalModelPackageItem
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.model.LocalModelPackageSnapshot
import org.mobileagent.v2.app.model.ModelCapability
import org.mobileagent.v2.app.model.ModelCandidates
import org.mobileagent.v2.app.model.ModelCapabilityClassifier
import org.mobileagent.v2.app.model.ModelDiscoveryService
import org.mobileagent.v2.app.model.ModelPoolCodec
import org.mobileagent.v2.app.trajectory.TrajectoryStatsFormatter
import org.mobileagent.v2.app.model.ModelPoolConfig
import org.mobileagent.v2.app.model.ModelPoolProfile
import org.mobileagent.v2.app.model.ModelPoolSettingsPolicy
import org.mobileagent.v2.app.model.ModelProviderPreset
import org.mobileagent.v2.app.model.ModelSlot
import org.mobileagent.v2.app.model.ModelTier
import org.mobileagent.v2.app.model.ProviderModelSettings
import org.mobileagent.v2.app.variant.ModelRoleSlot
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader
import org.mobileagent.v2.app.ops.GithubOtaClient
import org.mobileagent.v2.app.ops.MarsOpsOtaClient
import org.mobileagent.v2.app.ops.MarsOtaApkInstaller
import org.mobileagent.v2.app.ops.OtaUiPolicy
import org.mobileagent.v2.app.proactive.ProactiveAlertNotifier
import org.mobileagent.v2.app.proactive.ProactiveCheckStatus
import org.mobileagent.v2.app.proactive.ProactiveWatcherDraft
import org.mobileagent.v2.app.proactive.ProactiveWatcherPanelView
import org.mobileagent.v2.app.proactive.ProactiveWatcherStore
import org.mobileagent.v2.app.proactive.ProactiveWatcherWriteResult
import org.mobileagent.v2.app.proactive.WatcherKind
import org.mobileagent.v2.app.remote.tunnel.AbelBackendDeployCatalog
import org.mobileagent.v2.app.remote.tunnel.AbelHostBackendIntegration
import org.mobileagent.v2.app.remote.tunnel.AbelHostWatcherBridge
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelController
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelCopy
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelDialog
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelUiState
import org.mobileagent.v2.app.ui.input.DynamicIslandConfig
import org.mobileagent.v2.app.ui.input.KeyBindingAction
import org.mobileagent.v2.app.ui.input.LocalChatFallbackMode
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.input.OfflineAsrConfig
import org.mobileagent.v2.app.ui.settings.EmbeddingSettingsCard
import org.mobileagent.v2.app.rag.EmbeddingLocalModelStatus
import org.mobileagent.v2.app.rag.EmbeddingProviderResolver
import org.mobileagent.v2.app.ui.input.MarsSettingsLayoutState
import org.mobileagent.v2.app.ui.input.MarsSettingsOptions
import org.mobileagent.v2.app.ui.input.MarsSettingsSection
import org.mobileagent.v2.app.ui.input.ModelOrchestrationCopy
import org.mobileagent.v2.app.ui.input.OfflineAsrRoutingMode
import org.mobileagent.v2.app.ui.LazySectionRegistry
import org.mobileagent.v2.app.ui.SectionPaletteVersionTracker
import org.mobileagent.v2.app.acp.AgyAcpBridgeClient
import org.mobileagent.v2.app.acp.AgyAcpBridgeSettings
import org.mobileagent.v2.app.acp.AgyAcpHealth
import org.mobileagent.v2.app.terminal.HttpRemoteMarsNodeTaskClient
import org.mobileagent.v2.app.terminal.RemoteNodeConnectionConfig
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemedSpinnerAdapter
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.MarsSegmentedControlView
import org.mobileagent.v2.app.ui.widget.marsIcon
import org.mobileagent.v2.app.voice.ModelPrimaryAction
import org.mobileagent.v2.app.voice.VoiceModelDropdownOption
import org.mobileagent.v2.app.voice.VoiceModelPickerBlockState
import org.mobileagent.v2.app.voice.VoiceModelPickerStateResolver
import org.mobileagent.v2.app.voice.VoiceModelPickerUiModel
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackCatalog
import org.mobileagent.v2.app.voice.plugins.AsrTextPostProcessor
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackDescriptor
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackInstallState
import org.mobileagent.v2.app.voice.plugins.OfflineVoicePackSnapshot
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceCancellation
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSpeakerModel
import org.mobileagent.v2.app.tool.approval.voice.EnrollmentCaptureResult
import org.mobileagent.v2.app.tool.approval.voice.SherpaApprovalVoiceInference
import org.mobileagent.v2.app.tool.approval.voice.SpeakerThresholdProfile
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentCapturePort
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentController
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentProgress
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentSpeakerPort
import org.mobileagent.v2.app.tool.approval.voice.VoiceEnrollmentTextPort
import java.io.File
import java.io.InputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

// Split from SettingsPanelSection.kt to keep the settings host low-conflict and focused.
internal fun SettingsPanelSection.activeTunnelHostNodeId(): String? {
    val live = abelWorkTunnelController?.state?.activeHost?.hostNodeId?.takeIf(String::isNotBlank)
    if (live != null) return live
    return sharedAbelWorkTunnelState?.activeHost?.hostNodeId?.takeIf(String::isNotBlank)
}

internal fun SettingsPanelSection.updateDiagnosticsRowSummary() {
    if (!isInitializedOf_uploadDiagnosticsRow()) return
    val hasToken = !cloud.marsOpsToken.isNullOrBlank()
    val pairedHostId = activeTunnelHostNodeId()
    uploadDiagnosticsRow.setSummary(when {
        !ready -> "读取配置中…"
        diagnosticsInProgress -> "上传中…"
        hasToken -> "上传到 Mars Ops"
        pairedHostId != null -> "通过电脑直连上传（免令牌）"
        else -> "未配置 Ops 令牌"
    })
}

internal fun SettingsPanelSection.updateMarsOpsRows() {
        val developerMode = isDeveloperModeEnabled()
        val devVis = if (developerMode) View.VISIBLE else View.GONE
        developerOnlyHomeItems.forEach { (settingRow, divider) ->
            settingRow.visibility = devVis
            divider?.visibility = devVis
        }
        if (isInitializedOf_updateRow()) updateRow.setRowEnabled(ready && !otaInProgress)
        if (isInitializedOf_otaSourceRow()) {
            otaSourceRow.setRowEnabled(ready && !otaInProgress)
            val sourceSummary = when {
                !ready -> "读取配置中…"
                cloud.otaSource == EncryptedConfigStore.OtaUpdateSource.GITHUB -> {
                    val tokenTag = if (!cloud.githubOtaToken.isNullOrBlank()) "PAT 已配置" else "未配置 PAT"
                    "GitHub · ${cloud.githubOtaRepo} ($tokenTag)"
                }
                else -> "Mars Ops · 自动连接"
            }
            otaSourceRow.setSummary(sourceSummary)
        }
        if (isInitializedOf_updateRow()) {
            updateRow.setSummary(
                OtaUiPolicy.homeSummary(
                    flavor = BuildConfig.FLAVOR,
                    channel = BuildConfig.BUILD_TYPE,
                    versionName = BuildConfig.VERSION_NAME,
                    versionCode = BuildConfig.VERSION_CODE,
                    developerMode = developerMode,
                    inProgress = otaInProgress,
                ),
            )
        }
        if (isInitializedOf_uploadDiagnosticsRow()) {
            uploadDiagnosticsRow.setRowEnabled(ready && !diagnosticsInProgress)
        }
        if (isInitializedOf_marsOpsConfigRow()) marsOpsConfigRow.setRowEnabled(ready)
        val hasToken = !cloud.marsOpsToken.isNullOrBlank()
        updateDiagnosticsRowSummary()
        val address = Uri.parse(cloud.marsOpsBaseUrl).encodedAuthority.orEmpty()
        val tokenStatus = if (hasToken) "令牌已配置" else "无令牌"
        val autoLabel = if (cloud.marsOpsAutoUpload && hasToken) " · 自动上报开" else ""
        if (isInitializedOf_marsOpsConfigRow()) {
            marsOpsConfigRow.setSummary(if (ready) "$address · $tokenStatus$autoLabel" else "读取配置中…")
        }
        if (isInitializedOf_webSearchConfigRow()) {
            webSearchConfigRow.setRowEnabled(ready)
            val provider = cloud.webSearchProvider.trim().lowercase()
            val baseSummary = when {
                !ready -> "读取配置中…"
                provider.isEmpty() -> "内置免 Key（已就绪）"
                !cloud.webSearchApiKey.isNullOrBlank() -> "${provider.uppercase()} · Key 已配置"
                cloud.webSearchBaseUrl.isNotBlank() -> "${provider.uppercase()} · 自定义端点"
                else -> "${provider.uppercase()} · 未填 Key（走内置）"
            }
            val searchSummary = if (ready && cloud.preferNativeModelWebSearch) {
                "$baseSummary · 模型原生联网开"
            } else {
                baseSummary
            }
            webSearchConfigRow.setSummary(searchSummary)
        }
        if (isInitializedOf_abelWorkTunnelRow()) {
            refreshAbelWorkTunnelSummary()
        }
    }

internal fun SettingsPanelSection.buildAbelHostBackendIntegration(): AbelHostBackendIntegration {
        val hasToken = !cloud.marsOpsToken.isNullOrBlank()
        val pairedHostId = activeTunnelHostNodeId()
        val address = Uri.parse(cloud.marsOpsBaseUrl).encodedAuthority.orEmpty()
        val tokenStatus = if (hasToken) "令牌已配置" else "未配置令牌"
        val autoLabel = if (cloud.marsOpsAutoUpload && hasToken) " · 自动上报开" else ""
        val opsSummary = when {
            !ready -> "读取配置中…"
            hasToken -> listOf(address, tokenStatus).filter { it.isNotBlank() }.joinToString(" · ") + autoLabel
            pairedHostId != null -> "已随电脑直连自动免令牌就绪"
            else -> "扫码连电脑后自动免令牌，或按需手工配置"
        }
        val nodeSummary = if (!ready) {
            "读取配置中…"
        } else if (cloud.auditedNodeEnabled) {
            "已启用备用远端主机"
        } else {
            "未启用（推荐直接使用上方电脑直连）"
        }
        return AbelHostBackendIntegration(
            marsOpsSummary = opsSummary,
            marsOpsConfigured = hasToken,
            auditedNodeSummary = nodeSummary,
            auditedNodeEnabled = cloud.auditedNodeEnabled,
            onOpenMarsOpsConfig = ::showMarsOpsConfig,
            onOpenAuditedNodeConfig = ::showAuditedNodeConfig,
            onOpenDiagnosticsUpload = ::confirmDiagnosticsUpload,
        )
    }

internal fun SettingsPanelSection.showAbelWorkTunnelDialog() {
        if (!canShowMarsOpsUi()) return
        val openDialog = onOpenAbelWorkTunnelDialog
        if (openDialog != null) {
            openDialog.invoke()
            return
        }
        val controller = ensureAbelWorkTunnelController()
        AbelWorkTunnelDialog(
            activity = activity,
            controller = controller,
            palette = palette,
            developerMode = isDeveloperModeEnabled(),
            backendIntegration = buildAbelHostBackendIntegration(),
        ).show()
    }

internal fun SettingsPanelSection.ensureAbelWorkTunnelController(): AbelWorkTunnelController {
        abelWorkTunnelController?.let { return it }
        val provider = abelWorkTunnelControllerProvider
        val created = if (provider != null) {
            provider.invoke()
        } else {
            AbelWorkTunnelController.forApp(
                context = activity.applicationContext,
                developerMode = ::isDeveloperModeEnabled,
                dispatch = { block -> mainHandler.post(block) },
            )
        }
        val listener: (AbelWorkTunnelUiState) -> Unit = { state ->
            if (!activity.isDestroyed && !activity.isFinishing) {
                applyAbelWorkTunnelSummary(state)
            }
        }
        created.addListener(listener)
        abelWorkTunnelListener = listener
        abelWorkTunnelController = created
        return created
    }

internal fun SettingsPanelSection.applyAbelWorkTunnelSummary(state: AbelWorkTunnelUiState? = null) {
        if (!isInitializedOf_abelWorkTunnelRow()) return
        val resolved = state ?: abelWorkTunnelController?.state ?: sharedAbelWorkTunnelState ?: return
        val base = AbelWorkTunnelCopy.entrySummary(resolved.pairedHosts, isDeveloperModeEnabled())
        abelWorkTunnelRow.setSummary(
            AbelBackendDeployCatalog.unifiedEntrySummary(
                baseSummary = base,
                marsOpsConfigured = !cloud.marsOpsToken.isNullOrBlank(),
                auditedNodeEnabled = cloud.auditedNodeEnabled,
            ),
        )
        updateDiagnosticsRowSummary()
    }

internal fun SettingsPanelSection.applySharedAbelWorkTunnelState(state: AbelWorkTunnelUiState) {
        sharedAbelWorkTunnelState = state
        if (isInitializedOf_abelWorkTunnelRow()) {
            applyAbelWorkTunnelSummary(state)
        }
    }

internal fun SettingsPanelSection.refreshAbelWorkTunnelSummary(rescan: Boolean = false) {
        if (!isInitializedOf_abelWorkTunnelRow()) return
        val controller = if (abelWorkTunnelControllerProvider != null) {
            abelWorkTunnelController
        } else {
            ensureAbelWorkTunnelController()
        }
        if (controller == null) {
            val shared = sharedAbelWorkTunnelState
            if (shared != null) {
                applyAbelWorkTunnelSummary(shared)
            } else {
                abelWorkTunnelRow.setSummary(AbelWorkTunnelCopy.entrySummary(emptyList(), isDeveloperModeEnabled()))
            }
            return
        }
        applyAbelWorkTunnelSummary(controller.state)
        if (rescan) controller.refresh()
    }

internal fun SettingsPanelSection.releaseAbelWorkTunnel() {
        val controller = abelWorkTunnelController ?: return
        abelWorkTunnelListener?.let(controller::removeListener)
        abelWorkTunnelListener = null
        abelWorkTunnelController = null
        if (abelWorkTunnelControllerProvider == null) {
            controller.close()
        }
    }

internal fun SettingsPanelSection.showWebSearchConfigDialog() {
        if (!canShowMarsOpsUi() || !ready) return
        val content = marsOpsDialogContent()
        val providers = listOf("" to "内置免 Key（Bing/DDG/维基）", "tavily" to "Tavily Search API", "brave" to "Brave Search API", "serper" to "Serper Google API", "searxng" to "自建 SearXNG")
        var selectedIdx = providers.indexOfFirst { it.first == cloud.webSearchProvider.trim().lowercase() }.coerceAtLeast(0)
        val urlGroup = column()
        val customUrl = field(urlGroup, "自定义搜索地址（可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(cloud.webSearchBaseUrl)
            hint = "https://search.example.com/search"
        }
        val keyGroup = column()
        val hasKey = !cloud.webSearchApiKey.isNullOrBlank()
        val searchKey = field(keyGroup, "搜索密钥（可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            hint = if (hasKey) "已配置，留空保持不变" else "选填密钥（留空自动用内置）"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        fun applyProviderVisibility() {
            val chosen = providers.getOrNull(selectedIdx)?.first.orEmpty()
            urlGroup.visibility = if (chosen == "searxng") View.VISIBLE else View.GONE
            keyGroup.visibility = if (chosen.isNotEmpty()) View.VISIBLE else View.GONE
        }
        val providerSelector = MarsSegmentedControlView(activity).apply {
            setOptions(listOf("内置", "Tavily", "Brave", "Serper", "SearXNG"), selectedIdx) { idx ->
                selectedIdx = idx
                applyProviderVisibility()
            }
        }
        content.addView(text("选择搜索引擎（留空 Key 将自动使用内置免 Key 多源检索）", 12f, Role.HINT), spaced(2))
        content.addView(providerSelector, spaced(6))
        content.addView(urlGroup, spaced(10))
        content.addView(keyGroup, spaced(10))
        applyProviderVisibility()
        val nativeSearchSwitch = switchRow(
            "优先尝试模型原生联网（普通问答直出）",
            cloud.preferNativeModelWebSearch,
        ) {}
        content.addView(nativeSearchSwitch, spaced(8))
        content.addView(
            text(
                org.mobileagent.v2.app.cloud.NativeModelWebSearchPolicy.providerSupportSummary(
                    cloud.baseUrl,
                    cloud.primaryModel,
                ),
                12f,
                Role.HINT,
            ),
            spaced(2),
        )
        content.addView(
            text(
                "仅用于普通问答直出；深度研究、工程查文档、主动守望与本地私有记忆始终走 Abel 受控检索。",
                12f,
                Role.HINT,
            ),
            spaced(2),
        )
        val builder = marsOpsDialog("联网搜索引擎配置")
            .setView(content)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (hasKey) builder.setNeutralButton("清除 Key", null)
        val dialog = showMarsOpsDialog(builder, onDismiss = { searchKey.text.clear() })
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val clear = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        fun setSaving(saving: Boolean) {
            listOfNotNull(save, clear, cancel, customUrl, searchKey, nativeSearchSwitch).forEach { it.isEnabled = !saving }
            dialog.setCancelable(!saving)
        }
        fun persist(clearKey: Boolean) {
            val chosenProvider = if (clearKey) "" else providers[selectedIdx].first
            val rawUrl = customUrl.text.toString().trim()
            if (rawUrl.isNotEmpty()) {
                try {
                    EncryptedConfigStore.normalizeMarsOpsBaseUrl(rawUrl)
                } catch (_: IllegalArgumentException) {
                    customUrl.error = "请输入有效的 HTTPS 地址，或允许的局域网/回环地址"
                    return
                }
            }
            val enteredKey = if (clearKey) null else searchKey.text.toString().trim().ifEmpty { null }
            if (enteredKey?.any(Char::isISOControl) == true) {
                searchKey.error = "API Key 不能包含控制字符"
                return
            }
            setSaving(true)
            panelData.saveWebSearchConfigAsync(
                chosenProvider,
                rawUrl,
                enteredKey,
                clearApiKey = clearKey,
                preferNativeModelWebSearch = nativeSearchSwitch.isChecked,
            ) { result ->
                if (!canShowMarsOpsUi()) return@saveWebSearchConfigAsync
                result.onSuccess { saved ->
                    cloud = saved
                    updateMarsOpsRows()
                    onCloudConfigChanged(saved)
                    if (dialog.isShowing) dialog.dismiss()
                    marsOpsToast(if (clearKey) "已恢复内置免 Key 联网搜索" else "联网搜索配置已保存")
                }.onFailure {
                    if (dialog.isShowing) {
                        setSaving(false)
                        marsOpsToast("保存联网搜索配置失败，请检查输入")
                    }
                }
            }
        }
        save.setOnClickListener { persist(clearKey = false) }
        clear?.setOnClickListener { persist(clearKey = true) }
    }

internal fun SettingsPanelSection.showMarsOpsConfig() {
        if (!canShowMarsOpsUi() || !ready) return
        val content = marsOpsDialogContent()
        val address = field(content, "服务地址", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(cloud.marsOpsBaseUrl)
        }
        val hasToken = !cloud.marsOpsToken.isNullOrBlank()
        val token = field(content, "访问令牌", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            hint = if (hasToken) "已配置，留空保持不变" else "粘贴 X-Mars-Ops-Token"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val autoUploadCheck = CheckBox(activity).apply {
            text = "任务失败或语音异常时自动上报脱敏诊断（15 分钟节流）"
            isChecked = cloud.marsOpsAutoUpload
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_TEXT)
        }
        content.addView(autoUploadCheck, spaced(8))
        val builder = marsOpsDialog("Mars Ops 后台配置")
            .setView(content)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (hasToken) builder.setNeutralButton("清空令牌", null)
        val dialog = showMarsOpsDialog(builder, onDismiss = { token.text.clear() })
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val clear = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        fun setSaving(saving: Boolean) {
            listOfNotNull(save, clear, cancel, address, token, autoUploadCheck).forEach { it.isEnabled = !saving }
            dialog.setCancelable(!saving)
        }
        fun persist(clearToken: Boolean) {
            val normalized = try {
                EncryptedConfigStore.normalizeMarsOpsBaseUrl(address.text.toString().trim())
            } catch (_: IllegalArgumentException) {
                address.error = "请输入有效的 HTTPS 地址或本机回环地址"
                return
            }
            val enteredToken = if (clearToken) null else token.text.toString().trim().ifEmpty { null }
            if (enteredToken?.any(Char::isISOControl) == true) {
                token.error = "令牌不能包含控制字符"
                return
            }
            setSaving(true)
            val autoEnabled = if (clearToken) false else autoUploadCheck.isChecked
            panelData.saveMarsOpsConfigAsync(normalized, enteredToken, clearToken, autoUpload = autoEnabled) { result ->
                if (!canShowMarsOpsUi()) return@saveMarsOpsConfigAsync
                result.onSuccess { saved ->
                    cloud = saved
                    updateMarsOpsRows()
                    onCloudConfigChanged(saved)
                    if (dialog.isShowing) dialog.dismiss()
                    marsOpsToast(if (clearToken) "Mars Ops 令牌已清空" else "Mars Ops 配置已保存")
                }.onFailure {
                    if (dialog.isShowing) {
                        setSaving(false)
                        marsOpsToast("保存 Mars Ops 配置失败，请重试")
                    }
                }
            }
        }
        save.setOnClickListener { persist(clearToken = false) }
        clear?.setOnClickListener { persist(clearToken = true) }
    }

internal fun SettingsPanelSection.showAuditedNodeConfig() {
        if (!canShowMarsOpsUi()) return
        if (!ready) {
            marsOpsToast("正在读取工作站设置，请稍后重试")
            return
        }
        val content = marsOpsDialogContent()
        val enabled = CheckBox(activity).apply {
            text = "启用远端工作站"
            isChecked = cloud.auditedNodeEnabled
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        content.addView(enabled)
        val fullAccess = CheckBox(activity).apply {
            text = "对话中的只读查询免确认"
            isChecked = cloud.remoteNodeFullAccessEnabled
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
        }
        content.addView(fullAccess)
        content.addView(text("仅限对话中允许的只读查询，重启后仍有效。快捷指令和 /remote 每次都要预览确认。", 13f, Role.SECONDARY_TEXT))
        val nodeId = field(content, "节点 ID", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS).apply {
            setText(cloud.auditedNodeId)
            hint = RemoteNodeConnectionConfig.DEFAULT_NODE_ID
        }
        val address = field(content, "节点地址", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            hint = if (cloud.auditedNodeEndpointUrl.isBlank()) "请输入地址" else "留空沿用当前地址"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val token = field(content, "连接密钥", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            hint = if (cloud.auditedNodeBearerToken.isNullOrBlank()) "请输入工作站提供的密钥" else "已配置，留空保持不变"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val status = text("", 13f, Role.SECONDARY_TEXT).apply {
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        content.addView(status, spaced(8))
        val builder = marsOpsDialog("远端工作站")
            .setView(ScrollView(activity).apply {
                clipToPadding = false
                setPadding(0, 0, 0, activity.dp(16))
                addView(content)
            })
            .setPositiveButton("保存", null)
            .setNeutralButton("测试连接", null)
            .setNegativeButton("取消", null)
        val dialog = showMarsOpsDialog(builder, onDismiss = { token.text.clear(); address.text.clear() })
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val test = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        val cancel = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        fun candidate(): EncryptedConfigStore.CloudSettings? {
            val enteredToken = token.text.toString().trim().ifEmpty { cloud.auditedNodeBearerToken }
            val candidate = cloud.copy(
                auditedNodeEnabled = enabled.isChecked,
                remoteNodeFullAccessEnabled = fullAccess.isChecked,
                auditedNodeId = nodeId.text.toString().trim(),
                auditedNodeEndpointUrl = address.text.toString().trim().ifEmpty { cloud.auditedNodeEndpointUrl },
                auditedNodeBearerToken = enteredToken,
            )
            try {
                ProjectExecutionTarget.RemoteMarsNode(candidate.auditedNodeId, candidate.auditedNodeEndpointUrl)
            } catch (_: IllegalArgumentException) {
                address.error = "请检查节点 ID 和地址，非本机地址须使用 HTTPS"
                return null
            }
            if (candidate.auditedNodeEnabled && candidate.auditedNodeBearerToken.isNullOrBlank()) {
                token.error = "启用远端节点时必须填写 连接密钥"
                return null
            }
            if (candidate.auditedNodeBearerToken?.any(Char::isISOControl) == true) {
                token.error = "密钥不能包含控制字符"
                return null
            }
            return candidate
        }
        save.setOnClickListener {
            val candidate = candidate() ?: return@setOnClickListener
            listOf(save, test, cancel, enabled, fullAccess, nodeId, address, token).forEach { it.isEnabled = false }
            runtime.runIo {
                val result = runCatching { runtime.config.saveAuditedNodeConfig(candidate) }
                mainHandler.post {
                    if (result.isSuccess) runtime.nodeSettingsChanged()
                    if (!dialog.isShowing || !canShowMarsOpsUi()) return@post
                    result.onSuccess { saved ->
                        cloud = saved
                        onCloudConfigChanged(saved)
                        status.text = if (saved.auditedNodeEnabled) "已保存 · 远端节点已启用" else "已保存 · 远端节点已停用"
                        dialog.dismiss()
                    }.onFailure {
                        status.text = "保存失败，请检查节点配置后重试"
                        listOf(save, test, cancel, enabled, fullAccess, nodeId, address, token).forEach { it.isEnabled = true }
                    }
                }
            }
        }
        test.setOnClickListener {
            val candidate = candidate() ?: return@setOnClickListener
            val cfg = RemoteNodeConnectionConfig(
                enabled = candidate.auditedNodeEnabled,
                endpointUrl = candidate.auditedNodeEndpointUrl,
                bearerToken = candidate.auditedNodeBearerToken,
                nodeId = candidate.auditedNodeId,
            )
            val target = cfg.validatedTarget()
            if (target == null) {
                status.text = "地址或 连接密钥 无效"
                return@setOnClickListener
            }
            status.text = "正在测试连接…"
            status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, status.height))
            test.isEnabled = false
            runtime.runIo {
                val result = runCatching {
                    HttpRemoteMarsNodeTaskClient(cfg).use { client ->
                        val healthy = client.checkHealth()
                        val authenticated = healthy && client.checkAuthentication()
                        healthy to authenticated
                    }
                }
                mainHandler.post {
                    if (!dialog.isShowing || !canShowMarsOpsUi()) return@post
                    status.text = result.fold(
                        onSuccess = { (healthy, authenticated) -> when {
                            !healthy -> "无法连接，请检查地址和网络"
                            !authenticated -> "节点可达，请检查连接密钥"
                            else -> "连接正常，验证通过"
                        } },
                        onFailure = { "网络错误：无法连接到受审节点" },
                    )
                    test.isEnabled = true
                }
            }
        }
    }

internal fun SettingsPanelSection.confirmDiagnosticsUpload() {
        if (!canShowMarsOpsUi() || !ready || diagnosticsInProgress) return
        val hasToken = !cloud.marsOpsToken.isNullOrBlank()
        val pairedHostId = if (hasToken) null else activeTunnelHostNodeId()
        if (!hasToken && pairedHostId == null) {
            showMarsOpsDialog(marsOpsDialog("请先配置访问令牌")
                .setMessage("上传诊断日志需要 Mars Ops 令牌；也可先在「电脑直连」扫码配对后免令牌上传。")
                .setPositiveButton("前往配置") { _, _ -> showMarsOpsConfig() }
                .setNegativeButton("取消", null))
            return
        }
        val content = marsOpsDialogContent()
        val note = field(content, "问题描述备注（可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            setSingleLine(false)
            maxLines = 4
        }
        val message = if (pairedHostId != null) {
            "将通过已连接的电脑（加密直连 · 免令牌）把最近的会话、步骤、转换记录和诊断日志发送到电脑本机 Mars Ops。"
        } else {
            "将最近的会话、步骤、转换记录和诊断日志发送到当前配置的 Mars Ops。"
        }
        showMarsOpsDialog(marsOpsDialog("上传诊断日志")
            .setMessage(message)
            .setView(content)
            .setPositiveButton("确认上传") { _, _ ->
                uploadDiagnostics(note.text.toString().trim().ifEmpty { null }, viaTunnelHostId = pairedHostId)
            }
            .setNegativeButton("取消", null))
    }

internal fun SettingsPanelSection.uploadDiagnostics(userNote: String?, viaTunnelHostId: String? = null) {
        if (!canShowMarsOpsUi() || diagnosticsInProgress) return
        diagnosticsInProgress = true
        updateMarsOpsRows()
        val waiting = showMarsOpsDialog(marsOpsDialog("上传诊断日志")
            .setMessage("正在上传诊断日志…")
            .setCancelable(false))
        fun handleOutcome(outcome: Result<MarsOpsDiagnosticsUploader.Result>, viaTunnel: Boolean) {
            if (!canShowMarsOpsUi()) return
            diagnosticsInProgress = false
            updateMarsOpsRows()
            if (!waiting.isShowing) return
            waiting.dismiss()
            val result = outcome.getOrNull()
            val builder = when (result) {
                is MarsOpsDiagnosticsUploader.Result.Success -> marsOpsDialog("诊断报告已上传")
                    .setMessage("报告 #${result.reportId}\n会话 ${result.sessionCount} · 步骤 ${result.stepCount}\n" +
                        "转换 ${result.transitionCount} · 日志 ${result.diagLineCount}")
                is MarsOpsDiagnosticsUploader.Result.Failure -> marsOpsDialog("诊断上传失败").setMessage(result.message)
                null -> marsOpsDialog("诊断上传失败").setMessage(
                    if (viaTunnel) "无法通过电脑直连上传诊断日志，请确认电脑端 Mars Ops 已启动。"
                    else "无法读取本机诊断配置，请重试。",
                )
            }
            if (!viaTunnel && result is MarsOpsDiagnosticsUploader.Result.Failure && result.kind in SettingsPanelSection.DIAGNOSTIC_CONFIG_ERRORS) {
                builder.setNeutralButton("前往配置") { _, _ -> showMarsOpsConfig() }
            }
            showMarsOpsDialog(builder.setPositiveButton("知道了", null))
        }
        if (viaTunnelHostId != null) {
            val controller = ensureAbelWorkTunnelController()
            runtime.runIo {
                val outcome = runCatching {
                    val snapshot = MarsOpsDiagnosticsUploader(runtime.audit, runtime.worldTransitions)
                        .buildTunnelSnapshot(userNote)
                        ?: return@runCatching MarsOpsDiagnosticsUploader.Result.Failure(
                            MarsOpsDiagnosticsUploader.ErrorKind.PAYLOAD_TOO_LARGE,
                        )
                    controller.hostOpsClient.uploadDiagnostics(viaTunnelHostId, snapshot)
                }
                mainHandler.post { handleOutcome(outcome, viaTunnel = true) }
            }
        } else {
            panelData.uploadDiagnosticsAsync(userNote) { outcome ->
                handleOutcome(outcome, viaTunnel = false)
            }
        }
    }

internal fun SettingsPanelSection.checkOtaUpdate() {
        if (!canShowMarsOpsUi() || !ready || otaInProgress) return
        val marsOps = cloud.otaSource == EncryptedConfigStore.OtaUpdateSource.MARS_OPS
        val usePairedHost = marsOps && cloud.marsOpsBaseUrl == EncryptedConfigStore.DEFAULT_MARS_OPS_BASE_URL &&
            cloud.marsOpsToken.isNullOrBlank()
        val controller = if (usePairedHost) ensureAbelWorkTunnelController() else null
        val pairedHostId = controller?.state?.activeHost?.hostNodeId
        if (usePairedHost && pairedHostId == null) {
            showMarsOpsDialog(marsOpsDialog("连接电脑")
                .setMessage("配对运行 Mars Ops 的电脑后，Abel 会自动检查并下载更新。")
                .setPositiveButton("打开 Abel Work") { _, _ -> showAbelWorkTunnelDialog() }
                .setNegativeButton("选择更新源") { _, _ -> showOtaSourceDialog(checkAfterSave = true) })
            return
        }
        otaInProgress = true
        updateMarsOpsRows()
        val waiting = showMarsOpsDialog(marsOpsDialog("应用更新")
            .setMessage("正在检查更新…")
            .setCancelable(false))
        if (controller != null && pairedHostId != null) {
            runtime.runIo {
                val outcome = runCatching {
                    val localSha256 = MarsOtaApkInstaller.computeInstalledApkSha256(activity.applicationContext)
                    controller.hostOpsClient.checkLatestOta(
                        hostNodeId = pairedHostId,
                        flavor = BuildConfig.FLAVOR,
                        channel = BuildConfig.BUILD_TYPE,
                        installedApkSha256 = localSha256,
                        installedVersionCode = BuildConfig.VERSION_CODE,
                    )
                }
                mainHandler.post {
                    if (!canShowMarsOpsUi()) return@post
                    otaInProgress = false
                    updateMarsOpsRows()
                    if (!waiting.isShowing) return@post
                    waiting.dismiss()
                    showOtaCheckResult(outcome.getOrNull(), pairedHostId)
                }
            }
        } else {
            panelData.checkOtaUpdateAsync { outcome ->
                if (!canShowMarsOpsUi()) return@checkOtaUpdateAsync
                otaInProgress = false
                updateMarsOpsRows()
                if (!waiting.isShowing) return@checkOtaUpdateAsync
                waiting.dismiss()
                showOtaCheckResult(outcome.getOrNull())
            }
        }
    }

internal fun SettingsPanelSection.showOtaCheckResult(
    result: MarsOpsOtaClient.CheckResult?,
    pairedHostId: String? = null,
) {
        val developerMode = isDeveloperModeEnabled()
        val builder = when (result) {
            is MarsOpsOtaClient.CheckResult.UpdateAvailable -> {
                val release = result.release
                val hostNeedsUpdate = pairedHostId != null && !result.pairedDownload
                val message = buildString {
                    if (developerMode) {
                        append("当前通道：${BuildConfig.FLAVOR} / ${BuildConfig.BUILD_TYPE}\n")
                        append("当前版本：${BuildConfig.VERSION_NAME}（version_code ${BuildConfig.VERSION_CODE}）\n")
                        append("可用版本：${release.versionName}（version_code ${release.versionCode}）\n")
                    } else {
                        append("当前版本：v${BuildConfig.VERSION_NAME}\n")
                        append("最新版本：v${release.versionName}\n")
                    }
                    append("APK 大小 ${formatApkSize(release.sizeBytes)} MB\n\n")
                    append(release.changelog.ifBlank { "本版本暂无更新日志。" })
                    if (result.isVersionCodeDowngrade) append("\n\n此版本号低于当前版本，Android 可能拒绝覆盖安装。")
                    if (hostNeedsUpdate) append("\n\n请更新电脑端 Abel Work，以便通过直连下载 APK。")
                }
                marsOpsDialog("发现应用更新").setMessage(message).apply {
                    if (!hostNeedsUpdate) {
                        setPositiveButton("立即下载并安装") { _, _ -> downloadOtaRelease(release, pairedHostId) }
                    }
                    setNegativeButton("稍后", null)
                }
            }
            is MarsOpsOtaClient.CheckResult.UpToDate -> marsOpsDialog("当前已是最新版本")
                .setMessage(
                    if (developerMode) {
                        "当前通道：${BuildConfig.FLAVOR} / ${BuildConfig.BUILD_TYPE}\n" +
                            "版本 ${BuildConfig.VERSION_NAME}（version_code ${BuildConfig.VERSION_CODE}）\n" +
                            "本机 APK SHA-256 ${result.localSha256.take(12)}"
                    } else {
                        "当前已是最新版本（v${BuildConfig.VERSION_NAME}）。"
                    },
                )
                .setPositiveButton("知道了", null)
            MarsOpsOtaClient.CheckResult.NoRelease -> {
                val noReleaseBody = OtaUiPolicy.noReleaseMessage(
                    flavor = BuildConfig.FLAVOR,
                    channel = BuildConfig.BUILD_TYPE,
                    source = cloud.otaSource,
                    repo = cloud.githubOtaRepo,
                    tag = GithubOtaClient.releaseTagFor(BuildConfig.OTA_FLAVOR_TAG, BuildConfig.BUILD_TYPE),
                    developerMode = developerMode,
                )
                val msg = if (developerMode) {
                    "当前通道：${BuildConfig.FLAVOR} / ${BuildConfig.BUILD_TYPE}\n$noReleaseBody"
                } else {
                    noReleaseBody
                }
                marsOpsDialog("暂无可用更新").setMessage(msg)
                    .setPositiveButton("选择更新源") { _, _ -> showOtaSourceDialog(checkAfterSave = true) }
                    .setNegativeButton("关闭", null)
            }
            is MarsOpsOtaClient.CheckResult.Failure, null -> {
                val msg = if (result is MarsOpsOtaClient.CheckResult.Failure) {
                    otaFailureMessage(result.kind, result.httpStatus)
                } else {
                    "检查更新暂时失败，请稍后重试。"
                }
                val dialogBuilder = marsOpsDialog("检查更新失败")
                    .setMessage(msg)
                    .setPositiveButton("重试") { _, _ -> checkOtaUpdate() }
                dialogBuilder.setNegativeButton("选择更新源") { _, _ -> showOtaSourceDialog(checkAfterSave = true) }
            }
        }
        showMarsOpsDialog(if (pairedHostId != null) builder else withOtaBrowser(builder))
    }

internal fun SettingsPanelSection.downloadOtaRelease(release: MarsOpsOtaClient.OtaRelease, pairedHostId: String? = null) {
        if (!canShowMarsOpsUi() || otaInProgress) return
        otaInProgress = true
        updateMarsOpsRows()
        val cancelled = AtomicBoolean(false)
        val content = marsOpsDialogContent()
        val status = text("正在下载 0%（0.0 / ${formatApkSize(release.sizeBytes)} MB）", 14f, Role.SECONDARY_TEXT)
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply { max = 100 }
        content.addView(status)
        content.addView(progress, spaced(8))
        val waiting = showMarsOpsDialog(
            marsOpsDialog("下载应用更新").setView(content).setNegativeButton("取消下载", null),
            onDismiss = { cancelled.set(true) },
        )
        waiting.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener {
            cancelled.set(true)
            waiting.dismiss()
            marsOpsToast("已请求取消下载")
        }
        val hostClient = pairedHostId?.let { ensureAbelWorkTunnelController().hostOpsClient }
        panelData.downloadOtaReleaseAsync(release, cancelled::get, { downloaded, total ->
            if (canShowMarsOpsUi() && waiting.isShowing && !cancelled.get()) {
                val percent = (downloaded * 100 / total).toInt()
                progress.progress = percent
                status.text = "正在下载 $percent%（${formatApkSize(downloaded)} / ${formatApkSize(total)} MB）"
            }
        }, downloadViaHost = hostClient?.let { client ->
            { cacheDir, onProgress ->
                client.downloadOtaRelease(checkNotNull(pairedHostId), release, cacheDir, cancelled::get, onProgress)
            }
        }) { outcome ->
            if (!canShowMarsOpsUi()) return@downloadOtaReleaseAsync
            otaInProgress = false
            updateMarsOpsRows()
            if (cancelled.get() || !waiting.isShowing) return@downloadOtaReleaseAsync
            waiting.dismiss()
            when (val result = outcome.getOrNull()) {
                is MarsOpsOtaClient.DownloadResult.Success -> launchOtaInstaller(result.file)
                is MarsOpsOtaClient.DownloadResult.Failure -> {
                    if (result.kind != MarsOpsOtaClient.ErrorKind.CANCELLED) {
                        showOtaInstallError("下载更新失败", otaFailureMessage(result.kind, result.httpStatus))
                    }
                }
                null -> showOtaInstallError("下载更新失败", "无法读取 Mars Ops 配置或准备 OTA 缓存。")
            }
        }
    }

internal fun SettingsPanelSection.launchOtaInstaller(apk: File) {
        if (!canShowMarsOpsUi()) return
        if (runtime.mode1ExecutionActive()) {
            deferredOtaApk = apk
            marsOpsToast("更新已下载。控机任务结束后会提示继续安装。")
            mainHandler.postDelayed(deferredOtaInstallCheck, SettingsPanelSection.DEFERRED_OTA_CHECK_INTERVAL_MS)
            return
        }
        when (val result = MarsOtaApkInstaller.launchInstall(activity, apk)) {
            MarsOtaApkInstaller.InstallLaunchResult.Launched -> marsOpsToast(
                OtaUiPolicy.installLaunchedMessage(BuildConfig.FLAVOR, BuildConfig.BUILD_TYPE),
            )
            is MarsOtaApkInstaller.InstallLaunchResult.PermissionRequired -> {
                var openedSettings = false
                val dialog = showMarsOpsDialog(
                    marsOpsDialog("允许安装未知应用")
                        .setMessage(OtaUiPolicy.installPermissionMessage())
                        .setPositiveButton("前往授权", null)
                        .setNegativeButton("取消", null)
                        .let { builder -> withOtaBrowser(builder) },
                    onResume = { resumedDialog ->
                        if (openedSettings && MarsOtaApkInstaller.canInstallPackages(activity)) {
                            resumedDialog.dismiss()
                            launchOtaInstaller(apk)
                        }
                    },
                )
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    openedSettings = openMarsOpsIntent(result.settingsIntent, "无法打开系统安装授权设置")
                }
            }
            is MarsOtaApkInstaller.InstallLaunchResult.InvalidApkPath -> showOtaInstallError("无法安装更新", result.message)
            is MarsOtaApkInstaller.InstallLaunchResult.NoInstallerAvailable -> showOtaInstallError("无法安装更新", result.message)
        }
    }

internal fun SettingsPanelSection.showOtaInstallError(title: String, message: String) {
        showMarsOpsDialog(marsOpsDialog(title).setMessage(message).setPositiveButton("关闭", null).let { builder -> withOtaBrowser(builder) })
    }

internal fun SettingsPanelSection.otaFailureMessage(kind: MarsOpsOtaClient.ErrorKind, status: Int?): String =
        OtaUiPolicy.checkFailureMessage(
            source = cloud.otaSource,
            kind = kind,
            status = status,
            githubTokenConfigured = !cloud.githubOtaToken.isNullOrBlank(),
            developerMode = isDeveloperModeEnabled(),
        )

internal fun SettingsPanelSection.formatApkSize(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024))

internal fun SettingsPanelSection.openUpdatePage() {
        if (!canShowMarsOpsUi()) return
        if (cloud.otaSource == EncryptedConfigStore.OtaUpdateSource.GITHUB) {
            val slug = GithubOtaClient.normalizeRepoSlug(cloud.githubOtaRepo)
                ?: EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO
            val uri = Uri.parse(OtaUiPolicy.browserReleasesUrl(slug))
            val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            openMarsOpsIntent(intent, "找不到可打开 GitHub Releases 的浏览器")
            return
        }
        val normalized = try {
            EncryptedConfigStore.normalizeMarsOpsBaseUrl(cloud.marsOpsBaseUrl)
        } catch (_: IllegalArgumentException) {
            marsOpsToast("请先配置有效的 Mars Ops 服务地址")
            return
        }
        val uri = Uri.parse("$normalized/ota").buildUpon()
            .appendQueryParameter("flavor", BuildConfig.FLAVOR)
            .appendQueryParameter("channel", BuildConfig.BUILD_TYPE)
            .build()
        val intent = Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
        openMarsOpsIntent(intent, "找不到可打开更新页面的浏览器")
    }

internal fun SettingsPanelSection.showOtaSourceDialog(checkAfterSave: Boolean = false) {
    if (!canShowMarsOpsUi() || !ready || otaInProgress) return
    val content = marsOpsDialogContent()
    val sources = EncryptedConfigStore.OtaUpdateSource.entries
    var selectedIdx = sources.indexOf(cloud.otaSource).coerceAtLeast(0)
    val sourceSelector = MarsSegmentedControlView(activity)
    content.addView(sourceSelector, spaced(6))
    val githubFields = column().also { content.addView(it) }
    val repoInput = field(githubFields, "GitHub 仓库（owner/repo）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
        setText(cloud.githubOtaRepo)
        hint = EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO
    }
    val tokenInput = field(
        githubFields,
        if (cloud.githubOtaToken.isNullOrBlank()) "GitHub PAT（公开仓库留空；私有仓库填 Contents:Read）" else "新 GitHub Token（留空保持已保存）",
        InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
    ).apply {
        transformationMethod = PasswordTransformationMethod.getInstance()
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        isSaveEnabled = false
    }
    val marsOpsSummary = text(
        "自动使用已配对电脑上的 Mars Ops。", 13f, Role.SECONDARY_TEXT,
    ).also { content.addView(it, spaced(8)) }
    val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
    val save = action(if (checkAfterSave) "检查更新" else "保存", Role.PRIMARY_ACTION) {}
    val clear = action("清空令牌", Role.DANGER_ACTION) {}
    buttons.addView(save, LinearLayout.LayoutParams(0, -2, 1f))
    buttons.addView(clear, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) })
    fun showingGithub() = sources[selectedIdx] == EncryptedConfigStore.OtaUpdateSource.GITHUB
    fun refreshSourceFields() {
        val github = showingGithub()
        githubFields.visibility = if (github) View.VISIBLE else View.GONE
        marsOpsSummary.visibility = if (github) View.GONE else View.VISIBLE
        clear.visibility = if (github && !cloud.githubOtaToken.isNullOrBlank()) View.VISIBLE else View.GONE
    }
    sourceSelector.setOptions(sources.map { it.labelZh }, selectedIdx) { idx ->
        selectedIdx = idx
        refreshSourceFields()
    }
    sourceSelector.applyPalette(palette)
    refreshSourceFields()
    content.addView(buttons, spaced(8))

    val dialog = showMarsOpsDialog(
        marsOpsDialog(if (checkAfterSave) "选择更新源" else "应用更新源配置")
            .setView(android.widget.ScrollView(activity).apply { addView(content) })
            .setNegativeButton("关闭", null),
        onDismiss = { tokenInput.text.clear() },
    )
    fun setSaving(saving: Boolean) {
        listOf(save, clear, repoInput, tokenInput).forEach { it.isEnabled = !saving }
        for (index in 0 until sourceSelector.childCount) sourceSelector.getChildAt(index).isEnabled = !saving
    }
    fun persist(clearToken: Boolean) {
        val chosenSource = sources[selectedIdx]
        val github = showingGithub()
        val repo = repoInput.text.toString().trim().ifEmpty { EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO }
        if (github && GithubOtaClient.normalizeRepoSlug(repo) == null) {
            repoInput.error = "GitHub 仓库格式应为 owner/repo"
            return
        }
        val tokenText = tokenInput.text.toString().trim().takeIf(String::isNotEmpty)
        setSaving(true)
        panelData.saveOtaSourceConfigAsync(
            source = chosenSource,
            githubRepo = repo,
            newGithubToken = tokenText.takeIf { github && !clearToken },
            clearGithubToken = github && clearToken,
        ) { result ->
            if (!canShowMarsOpsUi()) return@saveOtaSourceConfigAsync
            result.onSuccess { saved ->
                cloud = saved
                updateMarsOpsRows()
                onCloudConfigChanged(saved)
                if (!dialog.isShowing) return@onSuccess
                dialog.dismiss()
                if (checkAfterSave && !clearToken) {
                    checkOtaUpdate()
                } else {
                    marsOpsToast(if (clearToken) "已清除令牌" else "应用更新源已保存")
                }
            }.onFailure {
                if (dialog.isShowing) {
                    setSaving(false)
                    marsOpsToast("保存更新源失败，请检查格式")
                }
            }
        }
    }
    save.setOnClickListener { persist(clearToken = false) }
    clear.setOnClickListener { persist(clearToken = true) }
}


internal fun SettingsPanelSection.openMarsOpsIntent(intent: Intent, error: String): Boolean {
        if (!canShowMarsOpsUi()) return false
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            marsOpsToast(error)
            false
        } catch (_: SecurityException) {
            marsOpsToast(error)
            false
        }
    }

internal fun SettingsPanelSection.marsOpsDialog(title: String): AlertDialog.Builder =
        MarsLegacyPanelStyler.dialogBuilder(activity, palette).setTitle(title)

internal fun SettingsPanelSection.marsOpsDialogContent(): LinearLayout = column().apply {
        setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
    }

internal fun SettingsPanelSection.showMarsOpsDialog(
        builder: AlertDialog.Builder,
        onDismiss: () -> Unit = {},
        onResume: ((AlertDialog) -> Unit)? = null,
    ): AlertDialog {
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_DESTROY -> dialog.dismiss()
                Lifecycle.Event.ON_RESUME -> if (canShowMarsOpsUi() && dialog.isShowing) onResume?.invoke(dialog)
                else -> Unit
            }
        }
        dialog.setOnDismissListener {
            lifecycle?.removeObserver(observer)
            onDismiss()
        }
        lifecycle?.addObserver(observer)
        return dialog
    }

internal fun SettingsPanelSection.canShowMarsOpsUi(): Boolean = !activity.isFinishing && !activity.isDestroyed

internal fun SettingsPanelSection.marsOpsToast(message: String) {
        if (canShowMarsOpsUi()) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }


internal fun SettingsPanelSection.withOtaBrowser(builder: AlertDialog.Builder): AlertDialog.Builder =
    builder.setNeutralButton(if (isDeveloperModeEnabled()) "浏览器打开 OTA 页" else "浏览器打开下载页") { _, _ ->
        openUpdatePage()
    }
