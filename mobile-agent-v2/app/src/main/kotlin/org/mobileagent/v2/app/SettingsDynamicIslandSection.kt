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
internal fun SettingsPanelSection.buildAppearanceIslandSection(): LinearLayout = column().apply {
        val displayCard = card("护眼主题与触觉反馈").apply {
            addView(text("护眼主题", 13f, Role.SECONDARY_TEXT))
            themeControl = MarsSegmentedControlView(activity).apply {
                val options = MarsSettingsOptions.themes
                setOptions(options.map { it.second }, options.indexOfFirst { it.first == theme.mode }) { index ->
                    theme.setMode(options[index].first)
                    refreshHomeSummaries()
                }
            }
            addView(themeControl, spaced())
            warmSwitch = switchRow("暖夜阅读档", theme.warmNightText) { enabled ->
                theme.setWarmNightText(enabled)
                refreshHomeSummaries()
            }
            addView(warmSwitch, spaced(4))
            addView(text("触觉反馈", 13f, Role.SECONDARY_TEXT), spaced(10))
            val options = MarsSettingsOptions.feedback
            val selected = options.indexOfFirst { it.first == runtime.feedbackEngine.currentProfile() }.coerceAtLeast(0)
            addView(MarsSegmentedControlView(activity).apply {
                setOptions(options.map { it.second }, selected) { index ->
                    runtime.feedbackEngine.setProfile(options[index].first)
                    refreshHomeSummaries()
                }
            }, spaced())
            hideIdleSwitch = switchRow("空闲时隐藏侧边栏", false) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                MarsControlPrefsStore.save(activity, current.copy(hideEdgeHandleWhenIdle = enabled))
            }
            addView(hideIdleSwitch, spaced(4))
            val degradedSwitch = switchRow(
                "性能降级模式（零模糊 · 零弹簧 · 省电）",
                MarsControlPrefsStore.load(activity).performanceDegradedMode,
            ) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                MarsControlPrefsStore.save(activity, current.copy(performanceDegradedMode = enabled))
            }
            addView(degradedSwitch, spaced(4))
        }
        addView(displayCard, cardLayout())

        val islandCard = card("灵动岛外观与通知").apply {
            islandTuneRow = row("灵动岛位置与尺寸微调", ::showDynamicIslandTunerDialog)
            addView(islandTuneRow)
            islandNotifSwitch = switchRow("系统通知走灵动岛", false) { enabled ->
                updateDynamicIsland { it.copy(notificationsEnabled = enabled) }
                if (enabled && !DynamicIslandNotificationListenerService.isNotificationAccessEnabled(activity)) {
                    Toast.makeText(activity, "请点击下方「开启通知使用权」授权 Abel 灵动岛通知。", Toast.LENGTH_LONG).show()
                }
                renderDynamicIslandPreferences()
                refreshHomeSummaries()
            }
            addView(islandNotifSwitch)
            islandMarsAlertsSwitch = switchRow("Abel 自身提醒优先走灵动岛（减少重复横幅）", false) { enabled ->
                updateDynamicIsland { it.copy(preferIslandForMarsAlerts = enabled) }
            }
            addView(islandMarsAlertsSwitch)
            addView(text(
                "灵动岛就绪时优先展示工作站完工、审批提醒和普通看屏结果。灵动岛不可用、锁屏、高风险看屏或控机占用时使用系统通知。",
                12f, Role.HINT,
            ), spaced(4))
            islandSensitiveSwitch = switchRow("敏感通知/锁屏隐藏正文", true) { enabled ->
                updateDynamicIsland { it.copy(hideSensitiveBody = enabled) }
            }
            addView(islandSensitiveSwitch)
            islandNotifAccessStatus = text("", 12f, Role.HINT)
            addView(islandNotifAccessStatus, spaced(4))
            islandAccessibilityStatus = text("", 12f, Role.HINT)
            addView(islandAccessibilityStatus, spaced(4))
            islandAccessibilityAction = action("开启无障碍服务（系统设置）", Role.SECONDARY_ACTION) {
                openCareSettingsPage(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY)
            }
            addView(islandAccessibilityAction, spaced(6))
            addView(action("开启通知使用权（系统设置）", Role.SECONDARY_ACTION) {
                runCatching {
                    activity.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                }.onFailure {
                    Toast.makeText(activity, "请前往系统设置 -> 通知使用权开启「Abel 灵动岛通知」。", Toast.LENGTH_LONG).show()
                }
            }, spaced(6))
            addView(text("通知态隐藏急停键（连按音量下键随时急停）；控机进行中保持控机与急停最高优先级。", 12f, Role.HINT), spaced(4))
        }
        addView(islandCard, cardLayout())
    }

internal fun SettingsPanelSection.showDynamicIslandTunerDialog() {
        val content = column().apply {
            setPadding(activity.dp(18), activity.dp(8), activity.dp(18), activity.dp(8))
        }
        val topRange = DynamicIslandConfig.MAX_TOP_OFFSET_DP - DynamicIslandConfig.MIN_TOP_OFFSET_DP
        val widthRange = DynamicIslandConfig.MAX_WIDTH_DP - DynamicIslandConfig.MIN_WIDTH_DP
        val heightRange = DynamicIslandConfig.MAX_HEIGHT_DP - DynamicIslandConfig.MIN_HEIGHT_DP
        val expandedWidthRange = DynamicIslandConfig.MAX_EXPANDED_WIDTH_DP - DynamicIslandConfig.MIN_EXPANDED_WIDTH_DP
        val expandedHeightRange = DynamicIslandConfig.MAX_EXPANDED_MAX_HEIGHT_DP - DynamicIslandConfig.MIN_EXPANDED_MAX_HEIGHT_DP

        var syncing = false
        var previewExpanded = false
        val previewSwitch = switchRow("实时预览灵动岛（拖动滑块即时生效）", false) { enabled ->
            val service = Mode1AccessibilityService.current
            if (enabled && service == null) {
                Toast.makeText(activity, "请先在系统无障碍中开启 Abel 服务。", Toast.LENGTH_SHORT).show()
            } else {
                service?.setIslandPreview(enabled, expanded = previewExpanded)
            }
        }
        val previewModeControl = MarsSegmentedControlView(activity).apply {
            setOptions(listOf("来消息胶囊", "展开消息卡"), 0) { index ->
                previewExpanded = index == 1
                val service = Mode1AccessibilityService.current
                if (service == null) {
                    Toast.makeText(activity, "请先在系统无障碍中开启 Abel 服务。", Toast.LENGTH_SHORT).show()
                } else {
                    if (!previewSwitch.isChecked) previewSwitch.isChecked = true
                    service.setIslandPreview(true, expanded = previewExpanded)
                }
            }
        }
        val topLabel = text("", 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS }
        val widthLabel = text("", 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS }
        val heightLabel = text("", 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS }
        val expandedWidthLabel = text("", 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS }
        val expandedHeightLabel = text("", 12f, Role.SECONDARY_TEXT).apply { fontFeatureSettings = MarsType.TABULAR_NUMS }

        fun updateLabels(cfg: DynamicIslandConfig) {
            val topSign = if (cfg.topOffsetDp >= 0) "+${cfg.topOffsetDp}" else "${cfg.topOffsetDp}"
            topLabel.text = "上下位置：$topSign dp（微调对齐挖孔）"
            widthLabel.text = "胶囊宽度：${cfg.widthDp} dp"
            heightLabel.text = "胶囊厚度：${cfg.heightDp} dp"
            expandedWidthLabel.text = "展开宽度：${cfg.expandedWidthDp} dp"
            expandedHeightLabel.text = "展开高度上限：${cfg.expandedMaxHeightDp} dp"
        }

        fun makeSlider(max: Int, targetExpanded: Boolean, onChange: (Int) -> Unit) = SeekBar(activity).apply {
            this.max = max
            minHeight = activity.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            progressTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            thumbTintList = android.content.res.ColorStateList.valueOf(palette.accentPrimary)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.borderSubtle)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser && !syncing) {
                        previewExpanded = targetExpanded
                        previewModeControl.select(if (targetExpanded) 1 else 0)
                        onChange(progress)
                        val service = Mode1AccessibilityService.current
                        if (service != null) {
                            if (!previewSwitch.isChecked) previewSwitch.isChecked = true
                            service.setIslandPreview(true, expanded = targetExpanded)
                        }
                        updateLabels(MarsControlPrefsStore.load(activity).dynamicIsland)
                        renderDynamicIslandPreferences()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        val topSeek = makeSlider(topRange, targetExpanded = false) { p ->
            updateDynamicIsland { it.copy(topOffsetDp = DynamicIslandConfig.MIN_TOP_OFFSET_DP + p) }
        }
        val widthSeek = makeSlider(widthRange, targetExpanded = false) { p ->
            updateDynamicIsland { it.copy(widthDp = DynamicIslandConfig.MIN_WIDTH_DP + p) }
        }
        val heightSeek = makeSlider(heightRange, targetExpanded = false) { p ->
            updateDynamicIsland { it.copy(heightDp = DynamicIslandConfig.MIN_HEIGHT_DP + p) }
        }
        val expandedWidthSeek = makeSlider(expandedWidthRange, targetExpanded = true) { p ->
            updateDynamicIsland { it.copy(expandedWidthDp = DynamicIslandConfig.MIN_EXPANDED_WIDTH_DP + p) }
        }
        val expandedHeightSeek = makeSlider(expandedHeightRange, targetExpanded = true) { p ->
            updateDynamicIsland { it.copy(expandedMaxHeightDp = DynamicIslandConfig.MIN_EXPANDED_MAX_HEIGHT_DP + p) }
        }

        fun syncFromStore() {
            val cfg = MarsControlPrefsStore.load(activity).dynamicIsland
            syncing = true
            topSeek.progress = (cfg.topOffsetDp - DynamicIslandConfig.MIN_TOP_OFFSET_DP).coerceAtLeast(0)
            widthSeek.progress = (cfg.widthDp - DynamicIslandConfig.MIN_WIDTH_DP).coerceAtLeast(0)
            heightSeek.progress = (cfg.heightDp - DynamicIslandConfig.MIN_HEIGHT_DP).coerceAtLeast(0)
            expandedWidthSeek.progress = (cfg.expandedWidthDp - DynamicIslandConfig.MIN_EXPANDED_WIDTH_DP).coerceAtLeast(0)
            expandedHeightSeek.progress = (cfg.expandedMaxHeightDp - DynamicIslandConfig.MIN_EXPANDED_MAX_HEIGHT_DP).coerceAtLeast(0)
            syncing = false
            updateLabels(cfg)
        }

        syncFromStore()
        content.addView(previewSwitch)
        content.addView(previewModeControl, spaced(8))
        content.addView(text("来消息胶囊（紧凑态）", 13f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }, spaced(12))
        content.addView(topLabel, spaced(6))
        content.addView(topSeek)
        content.addView(widthLabel, spaced(6))
        content.addView(widthSeek)
        content.addView(heightLabel, spaced(6))
        content.addView(heightSeek)
        content.addView(text("展开消息卡片（点开态）", 13f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }, spaced(12))
        content.addView(expandedWidthLabel, spaced(6))
        content.addView(expandedWidthSeek)
        content.addView(expandedHeightLabel, spaced(6))
        content.addView(expandedHeightSeek)

        val scroll = ScrollView(activity).apply {
            clipToPadding = false
            setPadding(0, 0, 0, activity.dp(16))
            addView(content, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
        }

        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("灵动岛位置与尺寸微调")
            .setView(scroll)
            .setNeutralButton("恢复默认", null)
            .setPositiveButton("完成", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        activeIslandPreviewDialog = dialog
        dialog.setOnDismissListener {
            Mode1AccessibilityService.current?.setIslandPreview(false)
            if (activeIslandPreviewDialog === dialog) activeIslandPreviewDialog = null
            renderDynamicIslandPreferences()
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            updateDynamicIsland {
                it.copy(
                    topOffsetDp = DynamicIslandConfig.DEFAULT_TOP_OFFSET_DP,
                    widthDp = DynamicIslandConfig.DEFAULT_WIDTH_DP,
                    heightDp = DynamicIslandConfig.DEFAULT_HEIGHT_DP,
                    expandedWidthDp = DynamicIslandConfig.DEFAULT_EXPANDED_WIDTH_DP,
                    expandedMaxHeightDp = DynamicIslandConfig.DEFAULT_EXPANDED_MAX_HEIGHT_DP,
                )
            }
            syncFromStore()
            renderDynamicIslandPreferences()
        }
    }

internal fun SettingsPanelSection.updateDynamicIsland(transform: (DynamicIslandConfig) -> DynamicIslandConfig) {
        val current = MarsControlPrefsStore.load(activity)
        val next = transform(current.dynamicIsland).clamped()
        if (next != current.dynamicIsland) {
            MarsControlPrefsStore.save(activity, current.copy(dynamicIsland = next))
        }
    }

internal fun SettingsPanelSection.renderDynamicIslandPreferences() {
        if (!isInitializedOf_islandTuneRow() || !isInitializedOf_islandNotifSwitch() ||
            !isInitializedOf_islandMarsAlertsSwitch() || !isInitializedOf_islandSensitiveSwitch() ||
            !isInitializedOf_islandNotifAccessStatus() || !isInitializedOf_islandAccessibilityStatus() ||
            !isInitializedOf_islandAccessibilityAction()
        ) return
        val island = MarsControlPrefsStore.load(activity).dynamicIsland
        islandTuneRow.setValue(
            "胶囊 ${island.widthDp}×${island.heightDp} · 展开 ${island.expandedWidthDp}×${island.expandedMaxHeightDp} dp",
        )
        islandNotifSwitch.isChecked = island.notificationsEnabled
        islandMarsAlertsSwitch.isChecked = island.preferIslandForMarsAlerts
        islandSensitiveSwitch.isChecked = island.hideSensitiveBody
        val granted = DynamicIslandNotificationListenerService.isNotificationAccessEnabled(activity)
        val accessibilityBound = Mode1AccessibilityService.current != null
        islandNotifAccessStatus.text = if (granted) {
            "通知使用权：已授权 · 建议在系统通知设置中关闭重复悬浮横幅"
        } else {
            "通知使用权：未授权（开启后可接管外卖/打车/微信等全系统通知与清除同步）"
        }
        islandAccessibilityStatus.text = when {
            accessibilityBound -> "无障碍服务：已开启（灵动岛转发就绪）"
            granted -> "无障碍服务：未开启 · 还需开启无障碍服务以展示灵动岛"
            else -> "无障碍服务：未开启（灵动岛转发依赖无障碍服务）"
        }
        islandAccessibilityAction.visibility = if (accessibilityBound) View.GONE else View.VISIBLE
    }

internal fun SettingsPanelSection.renderSpeechSettings() {
        val mode = runtime.speechPreferences.languageMode()
        if (isInitializedOf_languageRow()) {
            languageRow.setValue(when (mode) {
                LanguageMode.AUTO -> "自动跟随（全球语言）"
                is LanguageMode.Fixed -> mode.locale.getDisplayName(mode.locale).ifBlank { mode.storedValue() }
            })
        }
        val voice = activePersona.voice
        val label = when (voice.provider) {
            TtsVoiceBinding.Provider.SYSTEM_LOCAL -> voice.voiceId ?: "系统默认"
            TtsVoiceBinding.Provider.BYOK_EXTERNAL -> voice.voiceId?.let { "外部 · $it" } ?: "外部"
        }
        if (isInitializedOf_voiceRow()) voiceRow.setValue("${activePersona.tone.label} · $label")
        renderOfflineAsrRow()
        renderLocalModelPicker()
    }

