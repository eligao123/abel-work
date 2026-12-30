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
import org.mobileagent.v2.app.model.LocalModelErrorCode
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
import org.mobileagent.v2.app.video.SherpaNeuralTtsSynthesizer
import org.mobileagent.v2.app.video.SherpaTtsModelFamily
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
internal fun SettingsPanelSection.buildLocalModelPickerCard(): LinearLayout = card("本机语音与声纹模型").apply {
        addView(text("下拉选型后可直接下载并检查文件完整性（优先本地 Mars Ops 托管源，失败自动回退上游）。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT))

        // Block 1: Voiceprint model (CAM++)
        addView(text("本机声纹模型（CAM++）", MarsType.CAPTION_SP, Role.SECONDARY_TEXT), spaced(10))
        voiceprintSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (syncingVoiceprintSpinner) return
                    val option = currentVoiceModelUi?.voiceprint?.options?.getOrNull(position) ?: return
                    if (selectedVoiceprintModelId == option.modelId) return
                    selectedVoiceprintModelId = option.modelId
                    justUnlockedVoiceprintModelId = null
                    if (localModelPackageManager.installedModel(LocalModelCategory.VOICEPRINT, option.modelId) != null) {
                        localModelPackageManager.setActiveModel(LocalModelCategory.VOICEPRINT, option.modelId)
                        runtime.voiceTemplateStore.onActiveVoiceprintModelChanged(option.modelId)
                        Toast.makeText(activity, "已切换声纹模型：${option.displayName}", Toast.LENGTH_SHORT).show()
                    }
                    renderLocalModelPicker()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        addView(voiceprintSpinner, spaced(4))
        voiceprintStatusText = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(voiceprintStatusText, spaced(4))
        voiceprintProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        addView(voiceprintProgressBar, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })

        val vpActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        voiceprintPrimaryButton = action("下载并启用", Role.PRIMARY_ACTION) {
            onLocalModelPrimaryClick(LocalModelCategory.VOICEPRINT)
        }
        voiceprintUninstallButton = action("卸载", Role.SECONDARY_ACTION) {
            val targetId = selectedVoiceprintModelId ?: return@action
            val removed = localModelPackageManager.uninstall(LocalModelCategory.VOICEPRINT, targetId)
            runtime.voiceTemplateStore.onActiveVoiceprintModelChanged(
                localModelPackageManager.snapshot().activeVoiceprintModelId,
            )
            Toast.makeText(activity, if (removed) "已卸载声纹模型" else "未找到可卸载模型", Toast.LENGTH_SHORT).show()
            renderLocalModelPicker()
        }.apply {
            visibility = View.GONE
        }
        vpActions.addView(voiceprintPrimaryButton, LinearLayout.LayoutParams(0, -2, 1f))
        vpActions.addView(voiceprintUninstallButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) })
        addView(vpActions, spaced(6))

        voiceprintEnrollmentBanner = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        }
        addView(voiceprintEnrollmentBanner, spaced(8))

        voiceprintGateSwitch = Switch(activity).apply {
            text = "本机声纹审批门禁"
            textSize = 14f
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            setOnCheckedChangeListener { button, enabled ->
                if (syncingVoiceprintSpinner) return@setOnCheckedChangeListener
                val ui = currentVoiceModelUi
                if (enabled && ui?.enrollment?.canEnableApprovalGate != true) {
                    button.isChecked = false
                    val reason = if (ui?.enrollment?.canEnroll != true) {
                        "请先下载并启用本机声纹模型后再开启审批门禁。"
                    } else if (ui.enrollment.needsReenrollmentForSwitchedModel || !runtime.voiceTemplateStore.isRegistered()) {
                        "请先为当前声纹模型完成「注册 / 重录声纹」。"
                    } else {
                        "开启声纹审批门禁还需安装至少一款本机语音识别模型（ASR）。"
                    }
                    Toast.makeText(activity, reason, Toast.LENGTH_LONG).show()
                    return@setOnCheckedChangeListener
                }
                button.isChecked = !enabled
                authorizeVoiceSettings(if (enabled) "启用声纹门禁" else "关闭声纹门禁") {
                    runtime.runIo {
                        val saved = runtime.voiceTemplateStore.setGate(enabled, SpeakerThresholdProfile.STANDARD)
                        mainHandler.post {
                            if (activity.isDestroyed || activity.isFinishing) return@post
                            button.isChecked = if (saved) enabled else !enabled
                            if (!saved && enabled) {
                                Toast.makeText(activity, "未能启用声纹门禁，请确认模型与声纹模板匹配。", Toast.LENGTH_LONG).show()
                            }
                            renderLocalModelPicker()
                        }
                    }
                }
            }
        }
        addView(voiceprintGateSwitch, spaced(6))

        voiceprintEnrollButton = action("注册 / 重录声纹", Role.PRIMARY_ACTION) {
            val ui = currentVoiceModelUi
            if (ui?.enrollment?.canEnroll != true) {
                Toast.makeText(activity, "请先下载并启用上方本机声纹模型，校验通过后即可开始录制。", Toast.LENGTH_LONG).show()
                return@action
            }
            if (!ensureMicReleasedFromVoiceCall()) return@action
            authorizeVoiceSettings("注册本机声纹") {
                if (activity.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    requestEnrollmentMicPermission()
                } else runVoiceEnrollment()
            }
        }
        addView(voiceprintEnrollButton, spaced(6))

        addView(action("清除本机声纹", Role.DANGER_TEXT) {
            authorizeVoiceSettings("清除本机声纹") {
                runtime.runIo {
                    val cleared = runtime.voiceTemplateStore.clear()
                    mainHandler.post {
                        if (activity.isDestroyed || activity.isFinishing) return@post
                        Toast.makeText(activity, if (cleared) "已清除本机声纹" else "清除失败", Toast.LENGTH_SHORT).show()
                        renderLocalModelPicker()
                    }
                }
            }
        }, spaced(2))

        addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)).apply {
            topMargin = activity.dp(10)
            bottomMargin = activity.dp(10)
        })

        // Block 2: Local ASR model
        addView(text("本机语音识别模型（ASR）", MarsType.CAPTION_SP, Role.SECONDARY_TEXT))
        asrSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (syncingAsrSpinner) return
                    val option = currentVoiceModelUi?.asr?.options?.getOrNull(position) ?: return
                    if (selectedAsrModelId == option.modelId) return
                    selectedAsrModelId = option.modelId
                    if (localModelPackageManager.installedModel(LocalModelCategory.ASR, option.modelId) != null) {
                        localModelPackageManager.setActiveModel(LocalModelCategory.ASR, option.modelId)
                        Toast.makeText(activity, "已切换语音识别模型：${option.displayName}", Toast.LENGTH_SHORT).show()
                    }
                    renderLocalModelPicker()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        addView(asrSpinner, spaced(4))
        asrStatusText = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(asrStatusText, spaced(4))
        asrProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        addView(asrProgressBar, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })

        val asrActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        asrPrimaryButton = action("下载并启用", Role.PRIMARY_ACTION) {
            onLocalModelPrimaryClick(LocalModelCategory.ASR)
        }
        asrUninstallButton = action("卸载", Role.SECONDARY_ACTION) {
            val targetId = selectedAsrModelId ?: return@action
            val removed = localModelPackageManager.uninstall(LocalModelCategory.ASR, targetId)
            Toast.makeText(activity, if (removed) "已卸载语音识别模型" else "未找到可卸载模型", Toast.LENGTH_SHORT).show()
            renderLocalModelPicker()
        }.apply {
            visibility = View.GONE
        }
        asrActions.addView(asrPrimaryButton, LinearLayout.LayoutParams(0, -2, 1f))
        asrActions.addView(asrUninstallButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) })
        addView(asrActions, spaced(6))

        addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)).apply {
            topMargin = activity.dp(10)
            bottomMargin = activity.dp(6)
        })

        // Block 3: Secondary offline .zip fallback & mirror fold
        val offlineFoldContent = column().apply {
            addView(action("导入 CAM++ 声纹模型 .zip（离线兜底）", Role.SECONDARY_ACTION) { openCamPlusZip() })
            addView(action("导入当前所选 ASR 模型 .zip（离线兜底）", Role.SECONDARY_ACTION) {
                val targetAsrId = selectedAsrModelId ?: OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL
                openOfflineAsrZip(targetAsrId)
            }, spaced(6))
            addView(action("配置模型镜像前缀（可选）", Role.SECONDARY_ACTION) { showModelMirrorDialog() }, spaced(6))
        }
        addSettingsAdvancedFold("离线导入与镜像设置", offlineFoldContent)

        bindLocalModelListeners()
    }

internal fun localLlmPlainDisplayName(item: LocalModelPackageItem): String =
    item.displayName
        .substringBefore('（')
        .substringBefore('(')
        .trim()
        .ifBlank { "离线大模型" }
        .take(18)

internal fun formatLocalLlmStatusText(
    item: LocalModelPackageItem?,
    state: LocalModelInstallState,
    isActive: Boolean,
    developerMode: Boolean,
): String = when {
    item == null -> "还没有可用的离线大模型"
    state == LocalModelInstallState.NotInstalled -> "未安装，断网时自动改用本机小模型"
    state is LocalModelInstallState.Downloading -> "正在获取离线大模型（${state.percent.coerceIn(0, 100)}%）"
    state == LocalModelInstallState.Verifying -> "正在检查文件完整性…"
    state is LocalModelInstallState.Installed -> {
        val name = localLlmPlainDisplayName(item)
        if (isActive) "已就绪 · $name" else "已安装 · $name"
    }
    state is LocalModelInstallState.Error -> {
        val base = "暂时下载不了，可以先从文件导入"
        if (developerMode && state.message.isNotBlank()) "$base（${state.message}）" else base
    }
    else -> "未安装，断网时自动改用本机小模型"
}

internal fun formatLocalLlmPrimaryAction(
    state: LocalModelInstallState,
    isActive: Boolean,
    recommended: Boolean = true,
): String = when (state) {
    LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error ->
        if (recommended) "获取推荐模型" else "获取模型"
    is LocalModelInstallState.Downloading -> "取消（${state.percent.coerceIn(0, 100)}%）"
    LocalModelInstallState.Verifying -> "检查中…"
    is LocalModelInstallState.Installed -> if (isActive) "使用中 ✓" else "启用"
}

private fun localLlmStateSemantic(state: LocalModelInstallState): MarsSemantic = when (state) {
    LocalModelInstallState.NotInstalled -> MarsSemantic.NEUTRAL
    is LocalModelInstallState.Downloading -> MarsSemantic.ACCENT
    LocalModelInstallState.Verifying -> MarsSemantic.ACCENT
    is LocalModelInstallState.Installed -> MarsSemantic.SUCCESS
    is LocalModelInstallState.Error -> MarsSemantic.DANGER
}

internal fun SettingsPanelSection.buildLocalLlmCatalogCard(): LinearLayout = card("本机离线大模型").apply {
        addView(text("断网或纯本机模式时自动接管，全程不上传云端。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT))

        val statusLine = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        llmCatalogStatusText = statusLine
        addView(statusLine, spaced(8))

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        llmProgressBar = progressBar
        addView(progressBar, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })

        val actionRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val primary = action("获取推荐模型", Role.PRIMARY_ACTION) {
            onLocalLlmPrimaryClick()
        }
        llmDownloadButton = primary
        actionRow.addView(primary, LinearLayout.LayoutParams(0, -2, 1f))
        val overflowButton = action("⋯", Role.SECONDARY_ACTION) {
            showLocalLlmOverflowMenu()
        }.apply {
            minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            minimumWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            contentDescription = "更多模型操作"
        }
        actionRow.addView(overflowButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) })
        addView(actionRow, spaced(8))

        bindLocalModelListeners()
        renderLocalLlmCatalog()
    }

private data class LocalLlmOverflowEntry(
    val label: String,
    val onClick: () -> Unit,
)

private fun SettingsPanelSection.localLlmOverflowEntries(
    snapshot: LocalModelPackageSnapshot,
): List<LocalLlmOverflowEntry> {
    val item = selectedOfflineLlmItem(snapshot)
    val entries = mutableListOf<LocalLlmOverflowEntry>()
    entries += LocalLlmOverflowEntry("切换模型") { showLocalLlmSwitchDialog() }
    entries += LocalLlmOverflowEntry("从文件导入 (.gguf)") {
        val callback = onImportLocalGguf
        if (callback != null) {
            callback()
        } else {
            Toast.makeText(activity, "当前入口不可导入本地 .gguf 文件", Toast.LENGTH_SHORT).show()
        }
    }
    entries += LocalLlmOverflowEntry("检查模型更新") { refreshLocalLlmCatalog() }
    entries += LocalLlmOverflowEntry("断网与隐私策略") { showLocalLlmPrivacyPolicyDialog() }
    entries += LocalLlmOverflowEntry("高级：自定义模型源与版本") { showLocalLlmAdvancedSourceDialog() }
    if (item != null) {
        val state = snapshot.stateOf(item.modelId)
        val installed = state is LocalModelInstallState.Installed ||
            localModelPackageManager.installedModel(LocalModelCategory.OFFLINE_LLM, item.modelId) != null
        val busy = state is LocalModelInstallState.Downloading || state is LocalModelInstallState.Verifying
        if (installed && !busy) {
            entries += LocalLlmOverflowEntry("重新下载") {
                selectedOfflineLlmModelId = item.modelId
                startOfflineLlmDownload()
            }
            entries += LocalLlmOverflowEntry("卸载当前模型") {
                val removed = localModelPackageManager.uninstall(LocalModelCategory.OFFLINE_LLM, item.modelId)
                Toast.makeText(activity, if (removed) "已卸载离线模型" else "未找到可卸载模型", Toast.LENGTH_SHORT).show()
                renderLocalLlmCatalog()
            }
        }
    }
    return entries
}

internal fun SettingsPanelSection.showLocalLlmOverflowMenu() {
    val entries = localLlmOverflowEntries(localModelPackageManager.snapshot())
    if (entries.isEmpty()) return
    val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
        .setTitle("更多模型操作")
    MarsLegacyPanelStyler.setMenuItems(builder, palette, entries.map { it.label }) { index ->
        entries.getOrNull(index)?.onClick?.invoke()
    }
    MarsLegacyPanelStyler.showDialog(builder, palette)
}

internal fun SettingsPanelSection.showLocalLlmSwitchDialog() {
    val snapshot = localModelPackageManager.snapshot()
    val items = snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
    if (items.size <= 1) return
    val selectedId = selectedOfflineLlmItem(snapshot)?.modelId
    val selectedIndex = items.indexOfFirst { it.modelId == selectedId }.coerceAtLeast(0)
    MarsLegacyPanelStyler.showSingleChoice(
        context = activity,
        palette = palette,
        title = "切换模型",
        options = items.map { item ->
            val name = localLlmPlainDisplayName(item)
            if (item.recommended) "$name（推荐）" else name
        },
        selected = selectedIndex,
    ) { index ->
        val chosen = items.getOrNull(index) ?: return@showSingleChoice
        selectedOfflineLlmModelId = chosen.modelId
        renderLocalLlmCatalog()
    }
}

internal fun SettingsPanelSection.showLocalLlmPrivacyPolicyDialog() {
    val prefs = MarsControlPrefsStore.load(activity).offlineAsr
    val fallbackModes = LocalChatFallbackMode.entries
    val content = column()
    content.addView(
        text("选好断网时怎么切换，平时不用再管。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT),
    )
    val fallbackSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
        minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
    }
    syncingFallbackModeSpinner = true
    fallbackSpinner.adapter = MarsThemedSpinnerAdapter(
        activity,
        fallbackModes.map { it.labelZh },
        palette = palette,
        selectedIndex = { fallbackSpinner.selectedItemPosition },
    )
    fallbackSpinner.setSelection(
        fallbackModes.indexOf(prefs.localChatFallbackMode).coerceAtLeast(0),
        false,
    )
    fallbackSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            if (syncingFallbackModeSpinner) return
            val mode = fallbackModes.getOrNull(position) ?: return
            updateOfflineAsrPrefs { it.copy(localChatFallbackMode = mode) }
        }

        override fun onNothingSelected(parent: AdapterView<*>?) = Unit
    }
    syncingFallbackModeSpinner = false
    content.addView(fallbackSpinner, spaced(6))
    MarsLegacyPanelStyler.showDialog(
        MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("断网与隐私策略")
            .setView(scrollFieldsForDialog(content))
            .setPositiveButton("完成", null),
        palette,
    )
}

internal fun SettingsPanelSection.showLocalLlmAdvancedSourceDialog() {
    val prefs = MarsControlPrefsStore.load(activity).offlineAsr
    val snapshot = localModelPackageManager.snapshot()
    val content = column()
    val revisionText = text(
        "目录版本 revision ${snapshot.manifest.catalogRevision} · 目录总模型 ${snapshot.manifest.models.size} 个 · 离线 LLM ${snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM).size} 个",
        MarsType.CAPTION_SP,
        Role.SECONDARY_TEXT,
    ).apply {
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    llmCatalogRevisionText = revisionText
    content.addView(revisionText)
    content.addView(
        text("模型目录地址（HTTPS；局域网 Mars Ops 允许 http://127.0.0.1 或 http://10.0.2.2）", MarsType.CAPTION_SP, Role.SECONDARY_TEXT),
        spaced(10),
    )
    val urlInput = EditText(activity).apply {
        setSingleLine(true)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        hint = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL
        setText(prefs.remoteCatalogUrl.ifBlank { DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL })
        minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textHint)
        fontFeatureSettings = MarsType.TABULAR_NUMS
    }
    llmCatalogUrlInput = urlInput
    content.addView(urlInput, spaced(4))
    val unsignedSwitch = Switch(activity).apply {
        text = "允许未签名自定义源（仅限你信任的镜像）"
        textSize = 14f
        minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        setTextColor(palette.textPrimary)
        isChecked = prefs.allowUnsignedCustomCatalog
    }
    llmAllowUnsignedSwitch = unsignedSwitch
    content.addView(unsignedSwitch, spaced(4))
    val dialog = MarsLegacyPanelStyler.showDialog(
        MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("高级：自定义模型源与版本")
            .setView(scrollFieldsForDialog(content))
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null),
        palette,
    )
    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
        val url = urlInput.text.toString().trim()
            .ifEmpty { DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }
        val allowUnsigned = unsignedSwitch.isChecked
        updateOfflineAsrPrefs {
            it.copy(
                remoteCatalogUrl = url.takeUnless { value -> value == DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }.orEmpty(),
                allowUnsignedCustomCatalog = allowUnsigned,
            )
        }
        dialog.dismiss()
        Toast.makeText(activity, "自定义模型源已保存", Toast.LENGTH_SHORT).show()
    }
    dialog.setOnDismissListener {
        if (llmCatalogUrlInput === urlInput) llmCatalogUrlInput = null
        if (llmAllowUnsignedSwitch === unsignedSwitch) llmAllowUnsignedSwitch = null
        if (llmCatalogRevisionText === revisionText) llmCatalogRevisionText = null
    }
}

internal fun SettingsPanelSection.updateOfflineAsrPrefs(transform: (OfflineAsrConfig) -> OfflineAsrConfig) {
        val current = MarsControlPrefsStore.load(activity)
        MarsControlPrefsStore.save(
            activity,
            current.copy(offlineAsr = transform(current.offlineAsr).normalized()),
        )
    }

internal fun SettingsPanelSection.refreshLocalLlmCatalog() {
        val prefs = MarsControlPrefsStore.load(activity).offlineAsr
        val urlInput = llmCatalogUrlInput?.text?.toString()?.trim().orEmpty()
        val url = urlInput.ifEmpty {
            prefs.remoteCatalogUrl.ifBlank { DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }
        }
        val allowUnsigned = llmAllowUnsignedSwitch?.isChecked ?: prefs.allowUnsignedCustomCatalog
        updateOfflineAsrPrefs {
            it.copy(
                remoteCatalogUrl = url.takeUnless { value -> value == DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }.orEmpty(),
                allowUnsignedCustomCatalog = allowUnsigned,
            )
        }
        llmCatalogStatusText?.text = "正在刷新模型列表…"
        localModelPackageManager.refreshManifestFromRemoteAsync(
            catalogUrl = url,
            allowUnsignedCustom = allowUnsigned,
        ) { result ->
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                result.onSuccess {
                    Toast.makeText(activity, "模型目录已更新", Toast.LENGTH_SHORT).show()
                    renderLocalLlmCatalog()
                }.onFailure {
                    Toast.makeText(activity, "刷新失败，已保留当前模型列表", Toast.LENGTH_LONG).show()
                    renderLocalLlmCatalog()
                }
            }
        }
    }

internal fun SettingsPanelSection.selectedOfflineLlmItem(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()): LocalModelPackageItem? {
        val items = snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
        return items.firstOrNull { it.modelId == selectedOfflineLlmModelId }
            ?: items.firstOrNull { it.recommended }
            ?: items.firstOrNull()
    }

internal fun SettingsPanelSection.startOfflineLlmDownload() {
        val item = selectedOfflineLlmItem() ?: run {
            Toast.makeText(activity, "模型目录中没有可下载的离线 4B 模型", Toast.LENGTH_SHORT).show()
            return
        }
        selectedOfflineLlmModelId = item.modelId
        localModelPackageManager.startDownload(LocalModelCategory.OFFLINE_LLM, item.modelId, autoActivate = true) { result ->
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                result.onSuccess { installed ->
                    Toast.makeText(activity, "「${installed.item.displayName}」已校验并设为当前离线模型", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(activity, err.message ?: "下载或校验失败，可稍后继续下载", Toast.LENGTH_LONG).show()
                }
                renderLocalLlmCatalog()
            }
        }
    }

internal fun SettingsPanelSection.importLocalGgufFile(uri: Uri) {
        val snapshot = localModelPackageManager.snapshot()
        val item = selectedOfflineLlmItem(snapshot) ?: run {
            Toast.makeText(activity, "模型目录中没有可导入的离线 4B 模型", Toast.LENGTH_SHORT).show()
            return
        }
        selectedOfflineLlmModelId = item.modelId
        Toast.makeText(activity, "正在检查并导入本地模型…", Toast.LENGTH_SHORT).show()
        localModelPackageManager.importSingleFileAsync(
            category = LocalModelCategory.OFFLINE_LLM,
            modelId = item.modelId,
            openFileStream = { activity.contentResolver.openInputStream(uri) },
            autoActivate = true,
        ) { result ->
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                result.onSuccess { installed ->
                    Toast.makeText(activity, "已导入并激活：${installed.item.displayName}", Toast.LENGTH_LONG).show()
                }.onFailure { err ->
                    Toast.makeText(activity, "导入失败：${err.message ?: "请检查所选模型文件"}", Toast.LENGTH_LONG).show()
                }
                renderLocalLlmCatalog()
            }
        }
    }

internal fun SettingsPanelSection.renderLocalLlmCatalog(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()) {
        val statusLine = llmCatalogStatusText ?: return
        val primary = llmDownloadButton ?: return
        val progress = llmProgressBar
        val items = snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
        val activeId = snapshot.activeOfflineLlmModelId
        if (selectedOfflineLlmModelId == null || items.none { it.modelId == selectedOfflineLlmModelId }) {
            selectedOfflineLlmModelId = items.firstOrNull { it.recommended }?.modelId
                ?: items.firstOrNull { it.modelId == activeId }?.modelId
                ?: items.firstOrNull()?.modelId
        }
        val selectedItem = items.firstOrNull { it.modelId == selectedOfflineLlmModelId } ?: items.firstOrNull()
        if (selectedItem == null) {
            statusLine.text = formatLocalLlmStatusText(null, LocalModelInstallState.NotInstalled, false, isDeveloperModeEnabled())
            MarsLegacyPanelStyler.mark(statusLine, Role.SECONDARY_TEXT)
            MarsLegacyPanelStyler.apply(statusLine, palette)
            primary.text = "获取推荐模型"
            primary.isEnabled = false
            primary.isSelected = false
            MarsLegacyPanelStyler.mark(primary, Role.PRIMARY_ACTION)
            MarsLegacyPanelStyler.apply(primary, palette)
            progress?.visibility = View.GONE
            progress?.isIndeterminate = false
            return
        }

        val modelId = selectedItem.modelId
        val state = snapshot.stateOf(modelId)
        val installed = state is LocalModelInstallState.Installed ||
            localModelPackageManager.installedModel(LocalModelCategory.OFFLINE_LLM, modelId) != null
        val isActive = installed && activeId == modelId
        val semantic = localLlmStateSemantic(state)

        statusLine.text = formatLocalLlmStatusText(selectedItem, state, isActive, isDeveloperModeEnabled())
        MarsLegacyPanelStyler.mark(
            statusLine,
            when (semantic) {
                MarsSemantic.DANGER -> Role.DANGER_TEXT
                MarsSemantic.SUCCESS -> Role.SUCCESS_TEXT
                else -> Role.SECONDARY_TEXT
            },
        )
        MarsLegacyPanelStyler.apply(statusLine, palette)

        when (state) {
            is LocalModelInstallState.Downloading -> {
                progress?.visibility = View.VISIBLE
                progress?.isIndeterminate = false
                progress?.progress = state.percent.coerceIn(0, 100)
            }
            LocalModelInstallState.Verifying -> {
                progress?.visibility = View.VISIBLE
                progress?.isIndeterminate = true
            }
            else -> {
                progress?.visibility = View.GONE
                progress?.isIndeterminate = false
            }
        }
        progress?.progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
        progress?.indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
        progress?.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.bgSurfaceAlt)

        applyLocalLlmPrimaryButton(primary, state, isActive, selectedItem.recommended)
    }

private fun SettingsPanelSection.applyLocalLlmPrimaryButton(
    button: TextView,
    state: LocalModelInstallState,
    isActive: Boolean,
    recommended: Boolean,
) {
    button.text = formatLocalLlmPrimaryAction(state, isActive, recommended)
    when (state) {
        LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error -> {
            button.isEnabled = true
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.PRIMARY_ACTION)
        }
        is LocalModelInstallState.Downloading -> {
            button.isEnabled = true
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.DANGER_ACTION)
        }
        LocalModelInstallState.Verifying -> {
            button.isEnabled = false
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.SECONDARY_ACTION)
        }
        is LocalModelInstallState.Installed -> {
            button.isEnabled = !isActive
            button.isSelected = isActive
            MarsLegacyPanelStyler.mark(button, Role.PRIMARY_ACTION)
        }
    }
    MarsLegacyPanelStyler.apply(button, palette)
}

internal fun SettingsPanelSection.onLocalLlmPrimaryClick() {
    val snapshot = localModelPackageManager.snapshot()
    val item = selectedOfflineLlmItem(snapshot) ?: return
    val state = snapshot.stateOf(item.modelId)
    val installed = state is LocalModelInstallState.Installed ||
        localModelPackageManager.installedModel(LocalModelCategory.OFFLINE_LLM, item.modelId) != null
    val isActive = installed && snapshot.activeOfflineLlmModelId == item.modelId
    when (state) {
        LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error -> {
            selectedOfflineLlmModelId = item.modelId
            startOfflineLlmDownload()
        }
        is LocalModelInstallState.Downloading -> {
            localModelPackageManager.cancelDownload(item.modelId)
            renderLocalLlmCatalog()
        }
        LocalModelInstallState.Verifying -> Unit
        is LocalModelInstallState.Installed -> {
            if (isActive) return
            val ok = localModelPackageManager.setActiveModel(LocalModelCategory.OFFLINE_LLM, item.modelId)
            Toast.makeText(
                activity,
                if (ok) "已切换离线模型：${localLlmPlainDisplayName(item)}" else "请先下载或导入该模型",
                Toast.LENGTH_SHORT,
            ).show()
            renderLocalLlmCatalog()
        }
    }
}

internal fun SettingsPanelSection.bindLocalModelListeners() {
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        if (localModelListener == null) {
            val l: (LocalModelPackageSnapshot) -> Unit = { snap ->
                mainHandler.post {
                    if (!activity.isDestroyed && !activity.isFinishing) {
                        renderLocalModelPicker(snap)
                        renderLocalLlmCatalog(snap)
                        renderLocalTtsCatalog(snap)
                        renderOfflineAsrRow()
                    }
                }
            }
            localModelListener = l
            localModelPackageManager.addListener(l)
        }
        if (offlinePackListener == null) {
            val l: (OfflineVoicePackSnapshot) -> Unit = { snap ->
                mainHandler.post {
                    if (!activity.isDestroyed && !activity.isFinishing) {
                        renderOfflineAsrRow(snap)
                        renderLocalModelPicker()
                    }
                }
            }
            offlinePackListener = l
            runtime.offlineVoicePackManager.addListener(l)
        }
        lifecycle?.addObserver(LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                localModelListener?.let(localModelPackageManager::removeListener)
                offlinePackListener?.let(runtime.offlineVoicePackManager::removeListener)
            }
        })
    }

internal fun SettingsPanelSection.onLocalModelPrimaryClick(category: LocalModelCategory) {
        val ui = currentVoiceModelUi ?: return
        val block = if (category == LocalModelCategory.VOICEPRINT) ui.voiceprint else ui.asr
        when (val action = block.primaryAction) {
            is ModelPrimaryAction.DownloadAndActivate, is ModelPrimaryAction.RetryDownload -> {
                val modelId = block.selectedModelId ?: return
                localModelPackageManager.startDownload(category, modelId, autoActivate = true) { result ->
                    mainHandler.post {
                        if (activity.isDestroyed || activity.isFinishing) return@post
                        result.onSuccess { installed ->
                            if (category == LocalModelCategory.VOICEPRINT) {
                                justUnlockedVoiceprintModelId = installed.item.modelId
                                runtime.voiceTemplateStore.onActiveVoiceprintModelChanged(installed.item.modelId)
                                Toast.makeText(
                                    activity,
                                    "「${installed.item.displayName}」校验通过，现可录制声纹",
                                    Toast.LENGTH_LONG,
                                ).show()
                            } else {
                                Toast.makeText(
                                    activity,
                                    "「${installed.item.displayName}」已就绪并设为当前模型",
                                    Toast.LENGTH_SHORT,
                                ).show()
                            }
                            renderLocalModelPicker()
                            renderOfflineAsrRow()
                        }.onFailure { err ->
                            val msg = err.message ?: "下载或校验失败"
                            Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
                            renderLocalModelPicker()
                        }
                    }
                }
            }
            is ModelPrimaryAction.Downloading -> localModelPackageManager.cancelDownload(action.modelId)
            is ModelPrimaryAction.ActivateInstalled -> {
                localModelPackageManager.setActiveModel(category, action.modelId)
                if (category == LocalModelCategory.VOICEPRINT) {
                    runtime.voiceTemplateStore.onActiveVoiceprintModelChanged(action.modelId)
                }
                renderLocalModelPicker()
            }
            is ModelPrimaryAction.Verifying, is ModelPrimaryAction.ActiveReady -> Unit
        }
    }

internal fun SettingsPanelSection.showModelMirrorDialog() {
        val currentPrefix = MarsControlPrefsStore.load(activity).offlineAsr.modelMirrorPrefix
        val content = marsOpsDialogContent()
        content.addView(
            text("可选自定义镜像前缀（如 https://mirror.example.com/mars-models），留空则按 Mars Ops 地址与默认镜像依次下载。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT),
        )
        val input = field(content, "自定义模型镜像前缀", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(currentPrefix)
            hint = "https://your-mirror.example.com/models"
        }
        val dialog = MarsLegacyPanelStyler.showDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("配置模型镜像前缀")
                .setView(content)
                .setNegativeButton("取消", null)
                .setNeutralButton("清空", null)
                .setPositiveButton("保存", null),
            palette,
        )
        fun savePrefix(raw: String) {
            val clean = raw.trim().trimEnd('/')
            if (clean.isNotEmpty() && LocalModelManifest.normalizeMirrorPrefix(clean) == null) {
                input.error = "请输入有效的 HTTP/HTTPS 地址"
                return
            }
            val cfg = MarsControlPrefsStore.load(activity)
            MarsControlPrefsStore.save(
                activity,
                cfg.copy(offlineAsr = cfg.offlineAsr.copy(modelMirrorPrefix = clean).normalized()),
            )
            dialog.dismiss()
            Toast.makeText(activity, if (clean.isEmpty()) "已恢复默认模型下载源" else "模型镜像前缀已保存", Toast.LENGTH_SHORT).show()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { savePrefix(input.text.toString()) }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { savePrefix("") }
    }

internal fun SettingsPanelSection.renderLocalModelPicker(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()) {
        if (!isInitializedOf_voiceprintSpinner() || !isInitializedOf_asrSpinner() ||
            !isInitializedOf_voiceprintStatusText() || !isInitializedOf_voiceprintProgressBar() ||
            !isInitializedOf_voiceprintPrimaryButton() || !isInitializedOf_voiceprintUninstallButton() ||
            !isInitializedOf_asrStatusText() || !isInitializedOf_asrProgressBar() ||
            !isInitializedOf_asrPrimaryButton() || !isInitializedOf_asrUninstallButton() ||
            !isInitializedOf_voiceprintEnrollmentBanner() || !isInitializedOf_voiceprintGateSwitch() ||
            !isInitializedOf_voiceprintEnrollButton()
        ) return
        val activeVpId = snapshot.activeVoiceprintModelId
        val activeVpItem = activeVpId?.let { snapshot.manifest.find(LocalModelCategory.VOICEPRINT, it) }
        val installedVp = activeVpId?.let { localModelPackageManager.installedModel(LocalModelCategory.VOICEPRINT, it) }
        val templateStatus = activeVpId?.let { id ->
            runtime.voiceTemplateStore.enrollmentStatusFor(
                modelId = id,
                expectedModelSha256 = installedVp?.primaryEntrySha256 ?: activeVpItem?.sha256,
            )
        }
        val ui = VoiceModelPickerStateResolver.resolve(
            snapshot = snapshot,
            selectedVoiceprintId = selectedVoiceprintModelId,
            selectedAsrId = selectedAsrModelId,
            voiceprintTemplateStatus = templateStatus,
            justUnlockedModelId = justUnlockedVoiceprintModelId,
        )
        currentVoiceModelUi = ui
        selectedVoiceprintModelId = ui.voiceprint.selectedModelId
        selectedAsrModelId = ui.asr.selectedModelId

        renderModelBlock(
            block = ui.voiceprint,
            spinner = voiceprintSpinner,
            lastOptionKeys = lastVoiceprintOptionKeys,
            updateOptionKeys = { lastVoiceprintOptionKeys = it },
            setSyncing = { syncingVoiceprintSpinner = it },
            statusText = voiceprintStatusText,
            progressBar = voiceprintProgressBar,
            primaryButton = voiceprintPrimaryButton,
            uninstallButton = voiceprintUninstallButton,
        )
        renderModelBlock(
            block = ui.asr,
            spinner = asrSpinner,
            lastOptionKeys = lastAsrOptionKeys,
            updateOptionKeys = { lastAsrOptionKeys = it },
            setSyncing = { syncingAsrSpinner = it },
            statusText = asrStatusText,
            progressBar = asrProgressBar,
            primaryButton = asrPrimaryButton,
            uninstallButton = asrUninstallButton,
        )

        val enrollment = ui.enrollment
        voiceprintEnrollmentBanner.text = enrollment.statusBanner
        styleEnrollmentBanner(enrollment.bannerSemantic)

        syncingVoiceprintSpinner = true
        try {
            voiceprintGateSwitch.isChecked = runtime.voiceTemplateStore.isGateEnabled()
            voiceprintGateSwitch.isEnabled = runtime.voiceTemplateStore.loadConfiguration() != null
        } finally {
            syncingVoiceprintSpinner = false
        }

        voiceprintEnrollButton.text = enrollment.enrollButtonLabel
        voiceprintEnrollButton.alpha = if (enrollment.canEnroll) 1.0f else 0.72f
        renderLocalLlmCatalog(snapshot)
        renderLocalTtsCatalog(snapshot)
    }

internal fun SettingsPanelSection.renderModelBlock(
        block: VoiceModelPickerBlockState,
        spinner: Spinner,
        lastOptionKeys: List<Pair<String, String>>,
        updateOptionKeys: (List<Pair<String, String>>) -> Unit,
        setSyncing: (Boolean) -> Unit,
        statusText: TextView,
        progressBar: ProgressBar,
        primaryButton: TextView,
        uninstallButton: TextView,
    ) {
        val nextKeys = block.options.map { it.modelId to it.dropdownLabel }
        setSyncing(true)
        try {
            if (nextKeys != lastOptionKeys) {
                updateOptionKeys(nextKeys)
                val labels = block.options.map(VoiceModelDropdownOption::dropdownLabel)
                spinner.adapter = MarsThemedSpinnerAdapter(
                    activity,
                    labels,
                    palette = palette,
                    selectedIndex = { spinner.selectedItemPosition },
                )
            }
            if (block.selectedIndex in 0 until block.options.size && spinner.selectedItemPosition != block.selectedIndex) {
                spinner.setSelection(block.selectedIndex)
            }
        } finally {
            setSyncing(false)
        }

        statusText.text = block.statusLine
        val statusRole = when (block.statusSemantic) {
            MarsSemantic.DANGER -> Role.DANGER_TEXT
            MarsSemantic.SUCCESS -> Role.SUCCESS_TEXT
            else -> Role.SECONDARY_TEXT
        }
        MarsLegacyPanelStyler.mark(statusText, statusRole)
        MarsLegacyPanelStyler.apply(statusText, palette)

        when (val pct = block.progressPercent) {
            null -> {
                if (block.primaryAction is ModelPrimaryAction.Verifying) {
                    progressBar.visibility = View.VISIBLE
                    val animEnabled = android.animation.ValueAnimator.areAnimatorsEnabled()
                    progressBar.isIndeterminate = animEnabled
                    if (!animEnabled) progressBar.progress = 100
                } else {
                    progressBar.visibility = View.GONE
                    progressBar.isIndeterminate = false
                }
            }
            else -> {
                progressBar.visibility = View.VISIBLE
                progressBar.isIndeterminate = false
                progressBar.progress = pct.coerceIn(0, 100)
            }
        }
        progressBar.progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
        progressBar.indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
        progressBar.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.bgSurfaceAlt)

        when (val act = block.primaryAction) {
            is ModelPrimaryAction.DownloadAndActivate -> {
                primaryButton.text = act.label
                primaryButton.isEnabled = block.selectedModelId != null
                primaryButton.isSelected = false
                MarsLegacyPanelStyler.mark(primaryButton, Role.PRIMARY_ACTION)
            }
            is ModelPrimaryAction.RetryDownload -> {
                primaryButton.text = act.label
                primaryButton.isEnabled = true
                primaryButton.isSelected = false
                MarsLegacyPanelStyler.mark(primaryButton, Role.PRIMARY_ACTION)
            }
            is ModelPrimaryAction.Downloading -> {
                primaryButton.text = "取消"
                primaryButton.isEnabled = true
                primaryButton.isSelected = false
                MarsLegacyPanelStyler.mark(primaryButton, Role.DANGER_ACTION)
            }
            is ModelPrimaryAction.Verifying -> {
                primaryButton.text = "正在检查文件完整性…"
                primaryButton.isEnabled = false
                primaryButton.isSelected = false
                MarsLegacyPanelStyler.mark(primaryButton, Role.SECONDARY_ACTION)
            }
            is ModelPrimaryAction.ActivateInstalled -> {
                primaryButton.text = act.label
                primaryButton.isEnabled = true
                primaryButton.isSelected = false
                MarsLegacyPanelStyler.mark(primaryButton, Role.PRIMARY_ACTION)
            }
            is ModelPrimaryAction.ActiveReady -> {
                primaryButton.text = act.label
                primaryButton.isEnabled = false
                primaryButton.isSelected = true
                MarsLegacyPanelStyler.mark(primaryButton, Role.PRIMARY_ACTION)
            }
        }
        MarsLegacyPanelStyler.apply(primaryButton, palette)

        uninstallButton.visibility = if (block.canUninstall && !block.isDownloading) View.VISIBLE else View.GONE
        if (uninstallButton.visibility == View.VISIBLE) {
            MarsLegacyPanelStyler.apply(uninstallButton, palette)
        }
    }

internal fun SettingsPanelSection.styleEnrollmentBanner(semantic: MarsSemantic) {
        if (!isInitializedOf_voiceprintEnrollmentBanner()) return
        val bg = palette.badgeContainer(semantic)
        val stroke = if (semantic == MarsSemantic.NEUTRAL) palette.borderSubtle else palette.accent(semantic)
        val textColor = if (semantic == MarsSemantic.NEUTRAL) palette.textSecondary else palette.ink(semantic)
        voiceprintEnrollmentBanner.background = MarsLegacyPanelStyler.rounded(activity, bg, stroke, 12)
        voiceprintEnrollmentBanner.setTextColor(textColor)
    }

internal fun SettingsPanelSection.importOfflineAsrZip(packId: String, openStream: () -> InputStream?) {
        Toast.makeText(activity, "正在校验并导入离线语音模型…", Toast.LENGTH_SHORT).show()
        runtime.offlineVoicePackManager.importZipAsync(packId, openStream) { result ->
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                renderOfflineAsrRow()
                renderLocalModelPicker()
                val msg = result.fold(
                    onSuccess = { pack -> "已导入离线模型：${pack.descriptor.displayName}" },
                    onFailure = { err -> "导入失败：${err.message ?: "请检查压缩包内容"}" },
                )
                Toast.makeText(activity, msg, Toast.LENGTH_LONG).show()
            }
        }
    }

internal fun SettingsPanelSection.renderOfflineAsrRow(snapshot: OfflineVoicePackSnapshot = runtime.offlineVoicePackManager.snapshot()) {
        if (!isInitializedOf_offlineAsrRow()) return
        val downloading = snapshot.packStates.values.filterIsInstance<OfflineVoicePackInstallState.Downloading>().firstOrNull()
        val verifying = snapshot.packStates.values.any { it is OfflineVoicePackInstallState.Verifying }
        val active = snapshot.activeInstalledPack
        val valueText = when {
            downloading != null -> "正在下载模型… ${downloading.percent}%"
            verifying -> "正在校验模型完整性…"
            active != null -> {
                val installedMb = ((snapshot.packStates[active.id] as? OfflineVoicePackInstallState.Installed)
                    ?.installedBytes ?: 0L) / (1024L * 1024L)
                val shortName = when (active.id) {
                    OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER -> "Paraformer"
                    OfflineVoicePackCatalog.PACK_STREAMING_ZIPFORMER -> "Zipformer+标点"
                    else -> "SenseVoice"
                }
                val modeLabel = if (snapshot.routingMode == OfflineAsrRoutingMode.LOCAL_FIRST) "本地优先" else "自动兜底"
                val refinement = if (snapshot.twoPassEnabled && snapshot.isTwoPassReady) " · 二遍精修" else ""
                "$modeLabel · $shortName（${installedMb.coerceAtLeast(1)} MB）$refinement"
            }
            else -> "未安装（0 MB）· 仅在线"
        }
        offlineAsrRow.setValue(valueText)
    }

internal fun SettingsPanelSection.showOfflineAsrManagerDialog() {
        val manager = runtime.offlineVoicePackManager
        val container = column()
        container.addView(
            text("默认走「自动兜底」：联网正常时用系统语音，断网或遇到系统错误时自动切入已选的本地模型；也可手动改为「优先本地离线」。", 12f, Role.SECONDARY_TEXT),
            spaced(4),
        )
        val routingModes = listOf(OfflineAsrRoutingMode.AUTO_FALLBACK, OfflineAsrRoutingMode.LOCAL_FIRST)
        val routingControl = MarsSegmentedControlView(activity).apply {
            applyPalette(palette)
            val snap = manager.snapshot()
            setOptions(
                listOf("自动兜底（默认）", "优先本地离线"),
                routingModes.indexOf(snap.routingMode).coerceAtLeast(0),
            ) { index ->
                val chosen = routingModes[index]
                manager.setRoutingMode(chosen)
                renderOfflineAsrRow()
            }
        }
        container.addView(routingControl, spaced(8))

        val initialSnapshot = manager.snapshot()
        container.addView(switchRow("二遍识别（Paraformer 流式上屏 + SenseVoice 标点精修）", initialSnapshot.twoPassEnabled) { enabled ->
            manager.setTwoPassEnabled(enabled)
        }, spaced(4))
        container.addView(text("双模型同驻峰值内存约 600–850 MB。启用后需同时安装 Paraformer 流式模型与 SenseVoice 小模型。", 12f, Role.HINT), spaced(2))
        container.addView(switchRow("系统麦克风降噪（NoiseSuppressor）", initialSnapshot.noiseSuppressionEnabled) { enabled ->
            manager.setNoiseSuppressionEnabled(enabled)
        }, spaced(4))
        val correctionButtonRef = arrayOfNulls<TextView>(1)
        val correctionButton = action(
            "本地专有名词纠错词表（已配置 ${AsrTextPostProcessor.parseCorrectionRules(initialSnapshot.customCorrectionsRaw).size} 条）",
            Role.SECONDARY_ACTION,
        ) {
            val editor = EditText(activity).apply {
                setText(manager.currentConfig().customCorrectionsRaw)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                minLines = 6
                maxLines = 12
                gravity = Gravity.TOP or Gravity.START
                hint = "错词=正词，每行一条；最多 100 条，# 开头为注释"
            }
            val editorContainer = column().apply {
                setPadding(activity.dp(20), activity.dp(8), activity.dp(20), activity.dp(4))
                addView(text("格式为 错词=正词，每行一条，最多 100 条，支持 # 注释；右侧正词也会参与模糊拼音纠错和 Zipformer 原生热词。", 12f, Role.HINT))
                addView(editor, spaced(8))
            }
            showMarsOpsDialog(
                marsOpsDialog("本地专有名词纠错词表")
                    .setView(editorContainer)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("保存") { _, _ ->
                        manager.setCustomCorrectionsRaw(editor.text.toString())
                        correctionButtonRef[0]?.text = "本地专有名词纠错词表（已配置 ${AsrTextPostProcessor.parseCorrectionRules(editor.text.toString()).size} 条）"
                    },
            )
        }
        correctionButtonRef[0] = correctionButton
        container.addView(correctionButton, spaced(4))
        val twoPassStatus = text("", 12f, Role.HINT)
        fun updateTwoPassStatus(snap: OfflineVoicePackSnapshot) {
            val missing = buildList {
                if (snap.packStates[OfflineVoicePackCatalog.PACK_STREAMING_PARAFORMER] !is OfflineVoicePackInstallState.Installed) add("Paraformer 流式模型")
                if (snap.packStates[OfflineVoicePackCatalog.PACK_SENSE_VOICE_SMALL] !is OfflineVoicePackInstallState.Installed) add("SenseVoice 小模型")
            }
            twoPassStatus.text = if (missing.isEmpty()) "双遍识别所需的两个模型均已安装。" else "二遍识别还缺少：${missing.joinToString("、")}。"
        }
        updateTwoPassStatus(initialSnapshot)
        container.addView(twoPassStatus, spaced(2))

        val cardsContainer = column()
        container.addView(cardsContainer, spaced(10))

        fun renderPackCards(snap: OfflineVoicePackSnapshot) {
            cardsContainer.removeAllViews()
            renderOfflineAsrRow(snap)
            updateTwoPassStatus(snap)
            for (pack in manager.catalog()) {
                cardsContainer.addView(buildOfflinePackCard(pack, snap), spaced(8))
            }
        }

        renderPackCards(manager.snapshot())
        val listener: (OfflineVoicePackSnapshot) -> Unit = { snap ->
            mainHandler.post {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    renderPackCards(snap)
                }
            }
        }
        manager.addListener(listener)

        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("离线语音模型（sherpa-onnx）")
            .setView(scrollFieldsForDialog(container))
            .setPositiveButton("完成", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog.setOnDismissListener {
            manager.removeListener(listener)
            renderOfflineAsrRow()
        }
    }

internal fun SettingsPanelSection.buildOfflinePackCard(
        pack: OfflineVoicePackDescriptor,
        snap: OfflineVoicePackSnapshot,
    ): LinearLayout {
        val manager = runtime.offlineVoicePackManager
        val state = snap.packStates[pack.id] ?: OfflineVoicePackInstallState.NotInstalled
        val isActive = snap.activePackId == pack.id && state is OfflineVoicePackInstallState.Installed
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(palette.bgSurface)
                setStroke(activity.dp(1), if (isActive) palette.accentPrimary else palette.border)
                cornerRadius = activity.dp(10).toFloat()
            }
        }
        card.addView(text(pack.displayName, 14f, Role.PRIMARY_TEXT).apply { setTypeface(typeface, Typeface.BOLD) })
        card.addView(text("${pack.badge} · 约 ${pack.approxDiskMb} MB · 内存 ${pack.approxRamMb}", 12f, Role.HINT), spaced(2))
        card.addView(text(pack.summary, 12f, Role.SECONDARY_TEXT), spaced(4))

        val statusLine = when (state) {
            OfflineVoicePackInstallState.NotInstalled -> "状态：未安装（0 MB）"
            is OfflineVoicePackInstallState.Downloading -> {
                val dlMb = state.downloadedBytes / (1024L * 1024L)
                val totMb = (state.totalBytes / (1024L * 1024L)).coerceAtLeast(1L)
                "状态：下载中（第 ${state.fileIndex}/${state.fileCount} 个文件 · ${state.percent}% · $dlMb/$totMb MB）"
            }
            OfflineVoicePackInstallState.Verifying -> "状态：正在检查文件完整性…"
            is OfflineVoicePackInstallState.Installed -> {
                val mb = (state.installedBytes / (1024L * 1024L)).coerceAtLeast(1L)
                if (isActive) "状态：已安装（$mb MB）· 当前本地模型 ✓" else "状态：已安装（$mb MB）"
            }
            is OfflineVoicePackInstallState.Error -> "状态：失败（${state.message}）"
        }
        card.addView(
            text(
                statusLine,
                12f,
                if (state is OfflineVoicePackInstallState.Error) Role.DANGER_TEXT else Role.PRIMARY_TEXT,
            ).apply {
                if (isActive) setTypeface(typeface, Typeface.BOLD)
            },
            spaced(6),
        )

        val btnRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        when (state) {
            OfflineVoicePackInstallState.NotInstalled, is OfflineVoicePackInstallState.Error -> {
                btnRow.addView(
                    action("下载模型", Role.PRIMARY_ACTION) {
                        manager.startDownload(pack.id)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                btnRow.addView(
                    action("导入 .zip", Role.SECONDARY_ACTION) {
                        openOfflineAsrZip(pack.id)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
                )
            }
            is OfflineVoicePackInstallState.Downloading -> {
                btnRow.addView(
                    action("取消下载", Role.SECONDARY_ACTION) {
                        manager.cancelDownload(pack.id)
                    },
                    LinearLayout.LayoutParams(-1, -2),
                )
            }
            OfflineVoicePackInstallState.Verifying -> {
                btnRow.addView(
                    action("正在校验…", Role.SECONDARY_ACTION) {}.apply { isEnabled = false },
                    LinearLayout.LayoutParams(-1, -2),
                )
            }
            is OfflineVoicePackInstallState.Installed -> {
                if (isActive) {
                    btnRow.addView(
                        action("当前使用中 ✓", Role.SECONDARY_ACTION) {}.apply { isEnabled = false },
                        LinearLayout.LayoutParams(0, -2, 1.2f),
                    )
                } else {
                    btnRow.addView(
                        action("设为本地模型", Role.PRIMARY_ACTION) {
                            manager.setActivePack(pack.id)
                            Toast.makeText(activity, "已切换本地离线模型：${pack.displayName}", Toast.LENGTH_SHORT).show()
                        },
                        LinearLayout.LayoutParams(0, -2, 1.2f),
                    )
                }
                btnRow.addView(
                    action("清理", Role.SECONDARY_ACTION) {
                        manager.deletePack(pack.id)
                        Toast.makeText(activity, "已清理：${pack.displayName}", Toast.LENGTH_SHORT).show()
                    },
                    LinearLayout.LayoutParams(0, -2, 0.8f).apply { marginStart = activity.dp(8) },
                )
            }
        }
        card.addView(btnRow, spaced(8))
        return card
    }

internal const val NEURAL_TTS_CARD_TITLE = "离线配音"
internal const val NEURAL_TTS_CARD_CAPTION = "给视频配自然人声，没装时自动用系统语音。"

internal fun formatNeuralTtsStatusText(
    item: LocalModelPackageItem,
    state: LocalModelInstallState,
    isActive: Boolean,
    developerMode: Boolean,
): String = when (state) {
    LocalModelInstallState.NotInstalled -> "离线配音：未安装，现在用的是系统语音"
    is LocalModelInstallState.Downloading -> "正在获取配音包（${state.percent.coerceIn(0, 100)}%）"
    LocalModelInstallState.Verifying -> "正在检查语音包…"
    is LocalModelInstallState.Installed -> {
        if (isActive) "已就绪 · ${item.displayName}" else "已安装 · ${item.displayName}"
    }
    is LocalModelInstallState.Error -> {
        val base = "暂时下载不了，可以先从文件导入"
        if (developerMode && state.message.isNotBlank()) "$base（${state.message}）" else base
    }
}

internal fun formatNeuralTtsPrimaryAction(
    state: LocalModelInstallState,
    isActive: Boolean,
): String = when (state) {
    LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error -> "获取"
    is LocalModelInstallState.Downloading -> "取消（${state.percent.coerceIn(0, 100)}%）"
    LocalModelInstallState.Verifying -> "检查中…"
    is LocalModelInstallState.Installed -> if (isActive) "使用中 ✓" else "启用"
}

private fun neuralTtsStateSemantic(state: LocalModelInstallState): MarsSemantic = when (state) {
    LocalModelInstallState.NotInstalled -> MarsSemantic.NEUTRAL
    is LocalModelInstallState.Downloading -> MarsSemantic.ACCENT
    LocalModelInstallState.Verifying -> MarsSemantic.ACCENT
    is LocalModelInstallState.Installed -> MarsSemantic.SUCCESS
    is LocalModelInstallState.Error -> MarsSemantic.DANGER
}

private fun neuralTtsFamilyDisplayName(family: SherpaTtsModelFamily): String = when (family) {
    SherpaTtsModelFamily.MATCHA -> DefaultLocalModelManifest.TTS_MATCHA_ZH_BAKER.displayName
    SherpaTtsModelFamily.VITS -> DefaultLocalModelManifest.TTS_VITS_MELO_ZH_EN.displayName
    SherpaTtsModelFamily.KOKORO -> "Kokoro 多音色"
}

private data class NeuralTtsOverflowEntry(
    val label: String,
    val onClick: () -> Unit,
)

internal fun SettingsPanelSection.buildLocalTtsCatalogCard(): LinearLayout = card(NEURAL_TTS_CARD_TITLE).apply {
    localTtsCard = this
    addView(
        text(
            NEURAL_TTS_CARD_CAPTION,
            MarsType.CAPTION_SP,
            Role.SECONDARY_TEXT,
        ),
    )

    ttsStatusLine = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    addView(ttsStatusLine, spaced(8))

    ttsProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = 100
        visibility = View.GONE
    }
    addView(ttsProgressBar, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })

    val actionRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    ttsPrimaryButton = action("获取", Role.PRIMARY_ACTION) { onNeuralTtsPrimaryClick() }
    actionRow.addView(ttsPrimaryButton, LinearLayout.LayoutParams(0, -2, 1f))
    ttsOverflowButton = action("⋯", Role.SECONDARY_ACTION) { showNeuralTtsOverflowMenu() }.apply {
        minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minimumWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        contentDescription = "更多配音操作"
    }
    actionRow.addView(ttsOverflowButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) })
    addView(actionRow, spaced(8))

    bindLocalModelListeners()
    renderLocalTtsCatalog()
}

internal fun SettingsPanelSection.selectedNeuralTtsItem(
    snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot(),
): LocalModelPackageItem? {
    val items = snapshot.manifest.modelsFor(LocalModelCategory.TTS)
    return items.firstOrNull { it.modelId == selectedNeuralTtsModelId }
        ?: items.firstOrNull { it.modelId == snapshot.activeTtsModelId }
        ?: items.firstOrNull { it.recommended }
        ?: items.firstOrNull()
}

internal fun SettingsPanelSection.startNeuralTtsDownload() {
    val item = selectedNeuralTtsItem() ?: run {
        Toast.makeText(activity, "当前暂无离线配音包", Toast.LENGTH_SHORT).show()
        return
    }
    selectedNeuralTtsModelId = item.modelId
    val started = localModelPackageManager.startDownload(
        category = LocalModelCategory.TTS,
        modelId = item.modelId,
        autoActivate = true,
    ) { result ->
        mainHandler.post {
            if (activity.isDestroyed || activity.isFinishing) return@post
            result.onSuccess { installed ->
                Toast.makeText(activity, "「${installed.item.displayName}」已就绪并设为当前配音包", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(activity, err.message ?: "获取失败，可稍后再试", Toast.LENGTH_LONG).show()
            }
            renderLocalTtsCatalog()
        }
    }
    if (!started) {
        Toast.makeText(activity, "该语音包正在获取或检查中", Toast.LENGTH_SHORT).show()
    }
    renderLocalTtsCatalog()
}

internal fun SettingsPanelSection.importNeuralTtsZip(modelId: String, openStream: () -> InputStream?) {
    selectedNeuralTtsModelId = modelId
    Toast.makeText(activity, "正在检查并导入离线配音包…", Toast.LENGTH_SHORT).show()
    localModelPackageManager.importZipAsync(
        category = LocalModelCategory.TTS,
        modelId = modelId,
        openZipStream = openStream,
        autoActivate = true,
    ) { result ->
        mainHandler.post {
            if (activity.isDestroyed || activity.isFinishing) return@post
            result.onSuccess { installed ->
                Toast.makeText(activity, "已导入并启用配音包：${installed.item.displayName}", Toast.LENGTH_LONG).show()
            }.onFailure { err ->
                Toast.makeText(activity, "导入失败：${err.message ?: "请检查压缩包内容"}", Toast.LENGTH_LONG).show()
            }
            renderLocalTtsCatalog()
        }
    }
}

private fun SettingsPanelSection.pickNeuralTtsZip(modelId: String) {
    selectedNeuralTtsModelId = modelId
    val callback = onPickNeuralTtsZip
    if (callback != null) {
        callback(modelId)
    } else {
        Toast.makeText(activity, "当前入口不可导入配音包文件", Toast.LENGTH_SHORT).show()
    }
}

internal fun SettingsPanelSection.onNeuralTtsPrimaryClick() {
    val snapshot = localModelPackageManager.snapshot()
    val item = selectedNeuralTtsItem(snapshot) ?: return
    val state = snapshot.stateOf(item.modelId)
    val installed = state is LocalModelInstallState.Installed ||
        localModelPackageManager.installedModel(LocalModelCategory.TTS, item.modelId) != null
    val isActive = installed && snapshot.activeTtsModelId == item.modelId
    when (state) {
        LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error -> {
            selectedNeuralTtsModelId = item.modelId
            startNeuralTtsDownload()
        }
        is LocalModelInstallState.Downloading -> {
            localModelPackageManager.cancelDownload(item.modelId)
            renderLocalTtsCatalog()
        }
        LocalModelInstallState.Verifying -> Unit
        is LocalModelInstallState.Installed -> {
            if (isActive) return
            val ok = localModelPackageManager.setActiveModel(LocalModelCategory.TTS, item.modelId)
            Toast.makeText(activity, if (ok) "已切换配音包：${item.displayName}" else "请先导入或安装该配音包", Toast.LENGTH_SHORT).show()
            renderLocalTtsCatalog()
        }
    }
}

private fun SettingsPanelSection.applyNeuralTtsPrimaryButton(
    button: TextView,
    state: LocalModelInstallState,
    isActive: Boolean,
) {
    button.text = formatNeuralTtsPrimaryAction(state, isActive)
    when (state) {
        LocalModelInstallState.NotInstalled, is LocalModelInstallState.Error -> {
            button.isEnabled = true
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.PRIMARY_ACTION)
        }
        is LocalModelInstallState.Downloading -> {
            button.isEnabled = true
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.DANGER_ACTION)
        }
        LocalModelInstallState.Verifying -> {
            button.isEnabled = false
            button.isSelected = false
            MarsLegacyPanelStyler.mark(button, Role.SECONDARY_ACTION)
        }
        is LocalModelInstallState.Installed -> {
            button.isEnabled = !isActive
            button.isSelected = isActive
            MarsLegacyPanelStyler.mark(button, Role.PRIMARY_ACTION)
        }
    }
    MarsLegacyPanelStyler.apply(button, palette)
}

private fun SettingsPanelSection.neuralTtsOverflowEntries(
    item: LocalModelPackageItem,
    snapshot: LocalModelPackageSnapshot,
): List<NeuralTtsOverflowEntry> {
    val state = snapshot.stateOf(item.modelId)
    val installed = state is LocalModelInstallState.Installed ||
        localModelPackageManager.installedModel(LocalModelCategory.TTS, item.modelId) != null
    val isActive = installed && snapshot.activeTtsModelId == item.modelId
    val busy = state is LocalModelInstallState.Downloading || state is LocalModelInstallState.Verifying
    val allItems = snapshot.manifest.modelsFor(LocalModelCategory.TTS)
    val installedCount = allItems.count { snapshot.stateOf(it.modelId) is LocalModelInstallState.Installed }
    val entries = mutableListOf<NeuralTtsOverflowEntry>()
    if (!busy) {
        entries += NeuralTtsOverflowEntry("从文件导入（.zip）") { pickNeuralTtsZip(item.modelId) }
    }
    if (allItems.size > 1) {
        entries += NeuralTtsOverflowEntry("切换语音包") { showNeuralTtsSwitchDialog() }
    }
    if (installed && installedCount > 1 && !isActive) {
        entries += NeuralTtsOverflowEntry("设为当前") {
            val ok = localModelPackageManager.setActiveModel(LocalModelCategory.TTS, item.modelId)
            Toast.makeText(activity, if (ok) "已设为当前配音包" else "请先导入或安装该配音包", Toast.LENGTH_SHORT).show()
            renderLocalTtsCatalog()
        }
    }
    if (installed && !busy) {
        entries += NeuralTtsOverflowEntry("重新获取") {
            selectedNeuralTtsModelId = item.modelId
            startNeuralTtsDownload()
        }
        entries += NeuralTtsOverflowEntry("卸载") {
            selectedNeuralTtsModelId = item.modelId
            val removed = localModelPackageManager.uninstall(LocalModelCategory.TTS, item.modelId)
            Toast.makeText(activity, if (removed) "已卸载离线配音包" else "未找到可卸载的配音包", Toast.LENGTH_SHORT).show()
            renderLocalTtsCatalog()
        }
    }
    return entries
}

internal fun SettingsPanelSection.showNeuralTtsSwitchDialog() {
    val snapshot = localModelPackageManager.snapshot()
    val items = snapshot.manifest.modelsFor(LocalModelCategory.TTS)
    if (items.size <= 1) return
    val selectedId = selectedNeuralTtsItem(snapshot)?.modelId
    val selectedIndex = items.indexOfFirst { it.modelId == selectedId }.coerceAtLeast(0)
    MarsLegacyPanelStyler.showSingleChoice(
        context = activity,
        palette = palette,
        title = "切换语音包",
        options = items.map { it.displayName },
        selected = selectedIndex,
    ) { index ->
        val chosen = items.getOrNull(index) ?: return@showSingleChoice
        selectedNeuralTtsModelId = chosen.modelId
        renderLocalTtsCatalog()
    }
}

internal fun SettingsPanelSection.showNeuralTtsOverflowMenu(
    item: LocalModelPackageItem? = selectedNeuralTtsItem(),
) {
    val snapshot = localModelPackageManager.snapshot()
    val target = item ?: selectedNeuralTtsItem(snapshot) ?: return
    val entries = neuralTtsOverflowEntries(target, snapshot)
    if (entries.isEmpty()) return
    val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
        .setTitle("更多配音操作")
    MarsLegacyPanelStyler.setMenuItems(builder, palette, entries.map { it.label }) { index ->
        entries.getOrNull(index)?.onClick?.invoke()
    }
    MarsLegacyPanelStyler.showDialog(builder, palette)
}

internal fun SettingsPanelSection.renderLocalTtsCatalog(
    snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot(),
) {
    val statusLine = ttsStatusLine ?: return
    val primary = ttsPrimaryButton ?: return
    val overflow = ttsOverflowButton
    val progress = ttsProgressBar

    val items = snapshot.manifest.modelsFor(LocalModelCategory.TTS)
    val activeId = snapshot.activeTtsModelId
    if (selectedNeuralTtsModelId == null || items.none { it.modelId == selectedNeuralTtsModelId }) {
        selectedNeuralTtsModelId = items.firstOrNull { it.modelId == activeId }?.modelId
            ?: items.firstOrNull { it.recommended }?.modelId
            ?: items.firstOrNull()?.modelId
    }
    val selectedItem = items.firstOrNull { it.modelId == selectedNeuralTtsModelId } ?: items.firstOrNull()
    if (selectedItem == null) {
        statusLine.text = "离线配音：未安装，现在用的是系统语音"
        MarsLegacyPanelStyler.mark(statusLine, Role.SECONDARY_TEXT)
        MarsLegacyPanelStyler.apply(statusLine, palette)
        primary.text = "获取"
        primary.isEnabled = false
        primary.isSelected = false
        MarsLegacyPanelStyler.mark(primary, Role.PRIMARY_ACTION)
        MarsLegacyPanelStyler.apply(primary, palette)
        overflow?.isEnabled = false
        overflow?.let { MarsLegacyPanelStyler.apply(it, palette) }
        progress?.visibility = View.GONE
        progress?.isIndeterminate = false
        return
    }

    val modelId = selectedItem.modelId
    val state = snapshot.stateOf(modelId)
    val installed = state is LocalModelInstallState.Installed ||
        localModelPackageManager.installedModel(LocalModelCategory.TTS, modelId) != null
    val isActive = installed && activeId == modelId
    val semantic = neuralTtsStateSemantic(state)

    statusLine.text = formatNeuralTtsStatusText(selectedItem, state, isActive, isDeveloperModeEnabled())
    MarsLegacyPanelStyler.mark(
        statusLine,
        when (semantic) {
            MarsSemantic.DANGER -> Role.DANGER_TEXT
            MarsSemantic.SUCCESS -> Role.SUCCESS_TEXT
            else -> Role.SECONDARY_TEXT
        },
    )
    MarsLegacyPanelStyler.apply(statusLine, palette)

    when (state) {
        is LocalModelInstallState.Downloading -> {
            progress?.visibility = View.VISIBLE
            progress?.isIndeterminate = false
            progress?.progress = state.percent.coerceIn(0, 100)
        }
        LocalModelInstallState.Verifying -> {
            progress?.visibility = View.VISIBLE
            progress?.isIndeterminate = true
        }
        else -> {
            progress?.visibility = View.GONE
            progress?.isIndeterminate = false
        }
    }
    progress?.progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
    progress?.indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
    progress?.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.bgSurfaceAlt)

    applyNeuralTtsPrimaryButton(primary, state, isActive)
    overflow?.isEnabled = true
    overflow?.let { MarsLegacyPanelStyler.apply(it, palette) }
}

internal fun SettingsPanelSection.describeNeuralTtsStatus(): String {
    val manager = localModelPackageManager
    val snapshot = runCatching { manager.snapshot() }.getOrNull()
    val manifestSnapshot = snapshot?.manifest ?: DefaultLocalModelManifest.MANIFEST
    val activeId = snapshot?.activeTtsModelId
        ?: runCatching { MarsControlPrefsStore.load(activity.applicationContext).offlineAsr.activeTtsModelId }.getOrNull()
    val directory = runCatching { manager.activeInstalledTtsDirectory() }.getOrNull()
    if (directory != null) {
        val spec = runCatching {
            SherpaNeuralTtsSynthesizer.discoverModelSpec(directory, activeId ?: directory.name)
        }.getOrNull()
            ?: return "离线配音：本地语音包不完整，默认使用系统语音"
        val item = manifestSnapshot.find(LocalModelCategory.TTS, directory.name)
            ?: activeId?.let { manifestSnapshot.find(LocalModelCategory.TTS, it) }
        val name = item?.displayName ?: neuralTtsFamilyDisplayName(spec.family)
        return "离线配音：${name}已就绪"
    }
    val manualRoot = File(activity.filesDir, "models/tts")
    val manualSpec = runCatching {
        SherpaNeuralTtsSynthesizer.discoverModelSpec(manualRoot)
    }.getOrNull() ?: return "离线配音：未安装，现在用的是系统语音"
    val manualDirName = File(manualSpec.modelPath).parentFile?.name
    val manualItem = manifestSnapshot.find(LocalModelCategory.TTS, manualDirName)
    val manualName = manualItem?.displayName ?: neuralTtsFamilyDisplayName(manualSpec.family)
    return "离线配音：${manualName}已就绪"
}

internal fun SettingsPanelSection.showNeuralTtsPackDialog() {
    val manager = localModelPackageManager
    val container = column()
    container.addView(
        text(
            "选一个离线配音包，没装时自动用系统语音。",
            12f,
            Role.SECONDARY_TEXT,
        ),
        spaced(4),
    )
    val statusLine = text("", 12f, Role.SECONDARY_TEXT).apply {
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    container.addView(statusLine, spaced(4))
    val cardsContainer = column()
    container.addView(cardsContainer, spaced(8))

    fun render(snap: LocalModelPackageSnapshot) {
        statusLine.text = describeNeuralTtsStatus()
        cardsContainer.removeAllViews()
        val items = snap.manifest.modelsFor(LocalModelCategory.TTS)
        if (items.isEmpty()) {
            cardsContainer.addView(text("当前暂无离线配音包。", 12f, Role.HINT))
            return
        }
        for (item in items) {
            cardsContainer.addView(buildNeuralTtsPackCard(item, snap), spaced(8))
        }
    }
    render(manager.snapshot())
    val listener: (LocalModelPackageSnapshot) -> Unit = { snap ->
        mainHandler.post {
            if (!activity.isDestroyed && !activity.isFinishing) render(snap)
        }
    }
    manager.addListener(listener)
    val dialog = MarsLegacyPanelStyler.showDialog(
        MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("离线配音")
            .setView(scrollFieldsForDialog(container))
            .setPositiveButton("完成", null),
        palette,
    )
    dialog.setOnDismissListener {
        manager.removeListener(listener)
        renderLocalTtsCatalog()
    }
}

internal fun SettingsPanelSection.buildNeuralTtsPackCard(
    item: LocalModelPackageItem,
    snap: LocalModelPackageSnapshot,
): LinearLayout {
    val manager = localModelPackageManager
    val state = snap.stateOf(item.modelId)
    val installed = state is LocalModelInstallState.Installed ||
        localModelPackageManager.installedModel(LocalModelCategory.TTS, item.modelId) != null
    val isActive = installed && snap.activeTtsModelId == item.modelId
    val semantic = neuralTtsStateSemantic(state)
    val packCard = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
        background = android.graphics.drawable.GradientDrawable().apply {
            setColor(palette.bgSurface)
            setStroke(activity.dp(1), if (isActive) palette.accentPrimary else palette.border)
            cornerRadius = activity.dp(10).toFloat()
        }
    }
    packCard.addView(text(item.displayName, 14f, Role.PRIMARY_TEXT).apply { setTypeface(typeface, Typeface.BOLD) })
    packCard.addView(text(item.quantization, 12f, Role.HINT), spaced(2))
    packCard.addView(text(item.summary, 12f, Role.SECONDARY_TEXT), spaced(4))
    val statusView = text(
        formatNeuralTtsStatusText(item, state, isActive, isDeveloperModeEnabled()),
        12f,
        if (state is LocalModelInstallState.Error) Role.DANGER_TEXT else Role.PRIMARY_TEXT,
    ).apply {
        fontFeatureSettings = MarsType.TABULAR_NUMS
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        if (isActive) setTypeface(typeface, Typeface.BOLD)
    }
    packCard.addView(statusView, spaced(6))

    if (state is LocalModelInstallState.Downloading || state is LocalModelInstallState.Verifying) {
        val progress = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            if (state is LocalModelInstallState.Downloading) {
                isIndeterminate = false
                progress = state.percent.coerceIn(0, 100)
            } else {
                isIndeterminate = true
            }
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            indeterminateTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.bgSurfaceAlt)
        }
        packCard.addView(progress, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })
    }

    val actionRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val primary = action(formatNeuralTtsPrimaryAction(state, isActive), Role.PRIMARY_ACTION) {
        selectedNeuralTtsModelId = item.modelId
        onNeuralTtsPrimaryClick()
    }
    applyNeuralTtsPrimaryButton(primary, state, isActive)
    actionRow.addView(primary, LinearLayout.LayoutParams(0, -2, 1f))
    val overflow = action("⋯", Role.SECONDARY_ACTION) {
        selectedNeuralTtsModelId = item.modelId
        showNeuralTtsOverflowMenu(item)
    }.apply {
        minWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minimumWidth = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        contentDescription = "更多配音操作"
    }
    actionRow.addView(overflow, LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) })
    packCard.addView(actionRow, spaced(8))
    MarsLegacyPanelStyler.mark(overflow, Role.SECONDARY_ACTION)
    MarsLegacyPanelStyler.apply(overflow, palette)

    MarsLegacyPanelStyler.apply(packCard, palette)
    packCard.background = android.graphics.drawable.GradientDrawable().apply {
        setColor(palette.bgSurface)
        setStroke(activity.dp(1), if (isActive) palette.accentPrimary else palette.border)
        cornerRadius = activity.dp(10).toFloat()
    }
    statusView.apply {
        val bg = palette.badgeContainer(semantic)
        val stroke = if (semantic == MarsSemantic.NEUTRAL) palette.borderSubtle else palette.accent(semantic)
        val ink = if (semantic == MarsSemantic.NEUTRAL) palette.textSecondary else palette.ink(semantic)
        background = MarsLegacyPanelStyler.rounded(activity, bg, stroke, 12)
        setTextColor(ink)
        val paddingH = activity.dp(10)
        val paddingV = activity.dp(6)
        setPadding(paddingH, paddingV, paddingH, paddingV)
    }
    return packCard
}
