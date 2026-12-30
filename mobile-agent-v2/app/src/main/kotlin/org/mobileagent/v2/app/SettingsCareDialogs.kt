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
internal fun SettingsPanelSection.showChildSettings() {
        val brand = AccessibilityKeepAliveGuide.brand(Build.MANUFACTURER, Build.BRAND)
        val settings = column().apply { setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(12)) }
        lateinit var dialog: AlertDialog
        settings.addView(switchRow("自动听说话（无手模式）", runtime.experience.handsFreeAutoListen) {
            runtime.experience.handsFreeAutoListen = it
        }.apply {
            textSize = 20f
            isSingleLine = false
        })
        settings.addView(text("打开关怀主页后自动开启麦克风；确认指令时可直接说「对」或「不对」。", 17f))
        settings.addView(switchRow("方言增强（音频直连）", runtime.experience.dialectAudio) {
            runtime.experience.dialectAudio = it
        }.apply {
            textSize = 20f
            isSingleLine = false
        })
        settings.addView(text("下次通话生效。已配置实时端点时，使用该端点处理语音。", 17f))
        settings.addView(careAction("修改家庭字典") {
            authorizeCareSettings("修改家庭字典", ::editFamilyDictionary)
        }, spaced())
        settings.addView(heading(brand.label + "保活核对清单").apply { textSize = 22f }, spaced(14))
        settings.addView(careAction(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY.label) {
            openCareSettingsPage(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY)
        }, spaced())
        for (step in AccessibilityKeepAliveGuide.steps(brand)) {
            settings.addView(heading(step.title).apply { textSize = 20f }, spaced(14))
            settings.addView(text(step.message, 18f), spaced())
            settings.addView(careAction(step.page.label) { openCareSettingsPage(step.page) }, spaced())
        }
        settings.addView(careAction("退出关怀模式") {
            authorizeCareSettings("退出关怀模式") {
                dialog.dismiss()
                onExperienceChanged(MarsExperienceMode.STANDARD)
            }
        }, spaced(22))
        dialog = showCareSettingsDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("子女配置")
                .setView(ScrollView(activity).apply {
                    clipToPadding = false
                    setPadding(0, 0, 0, activity.dp(16))
                    addView(settings)
                })
                .setNegativeButton("关闭", null),
        )
    }

internal fun SettingsPanelSection.editFamilyDictionary() {
        runtime.runIo {
            val stored = runCatching(runtime.soulDocument::familyDictionary)
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing || !runtime.elderCare) return@post
                val entries = stored.getOrElse {
                    Toast.makeText(activity, "暂时无法读取家庭字典。", Toast.LENGTH_SHORT).show()
                    return@post
                }
                showFamilyDictionaryEditor(entries)
            }
        }
    }

internal fun SettingsPanelSection.showFamilyDictionaryEditor(entries: List<FamilyTerm>) {
        val editor = column().apply { setPadding(activity.dp(16), 0, activity.dp(16), activity.dp(12)) }
        editor.addView(text("每行填一个简称，每类最多 " + SoulDocumentStore.MAX_TERMS_PER_KIND + " 条。", 18f))
        editor.addView(text("请填写公开地点或昵称。手机号、证件号和密码请留在原应用。", 17f), spaced())
        val fields = FamilyTermKind.entries.associateWith { kind ->
            editor.addView(heading(kind.label), spaced(10))
            EditText(activity).apply {
                textSize = 20f
                isSingleLine = false
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                minHeight = activity.dp(52)
                imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
                isSaveEnabled = false
                filters = arrayOf(InputFilter.LengthFilter(400))
                contentDescription = kind.label
                setText(entries.filter { it.kind == kind }.joinToString("\n") { it.text })
                editor.addView(this, spaced())
            }
        }
        val status = text("", 18f, Role.DANGER_TEXT)
        editor.addView(status, spaced(8))
        val dialog = showCareSettingsDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("家庭字典")
                .setView(ScrollView(activity).apply {
                    clipToPadding = false
                    setPadding(0, 0, 0, activity.dp(16))
                    addView(editor)
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null),
        )
        val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        save.setOnClickListener {
            val next = fields.flatMap { (kind, field) ->
                field.text.lineSequence().filter(String::isNotBlank).map { FamilyTerm(kind, it) }.toList()
            }
            save.isEnabled = false
            runtime.runIo {
                val result = runCatching {
                    check(runtime.elderCare)
                    runtime.soulDocument.replaceFamilyDictionary(next)
                }
                mainHandler.post {
                    if (!dialog.isShowing || activity.isDestroyed) return@post
                    result.onSuccess { dialog.dismiss() }.onFailure { error ->
                        status.text = if (error is IllegalArgumentException) error.message else "保存失败，请重试。"
                        save.isEnabled = true
                    }
                }
            }
        }
    }

internal fun SettingsPanelSection.authorizeCareSettings(title: String, onVerified: () -> Unit) {
        fun canProceed() = runtime.elderCare && !activity.isDestroyed && !activity.isFinishing
        fun proceed() { if (canProceed()) onVerified() }
        fun showLongPress() {
            if (canProceed()) {
                val dialog = showCareSettingsDialog(
                    MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                        .setTitle(title)
                        .setMessage("请长按下方按钮确认。")
                        .setNegativeButton("取消", null)
                        .setPositiveButton("长按确认", null),
                )
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
                    textSize = 20f
                    setOnClickListener { Toast.makeText(activity, "请长按确认按钮。", Toast.LENGTH_SHORT).show() }
                    setOnLongClickListener {
                        dialog.dismiss()
                        proceed()
                        true
                    }
                }
            }
        }
        runCatching {
            val prompt = BiometricPrompt.Builder(activity).setTitle(title)
                .setNegativeButton("取消", activity.mainExecutor) { _, _ -> }
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
                    }
                }.build()
            prompt.authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = proceed()

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    when (errorCode) {
                        BiometricPrompt.BIOMETRIC_ERROR_HW_NOT_PRESENT,
                        BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS -> showLongPress()
                        BiometricPrompt.BIOMETRIC_ERROR_HW_UNAVAILABLE -> if (canProceed()) {
                            Toast.makeText(activity, "生物识别暂不可用，请稍后再试。", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            })
        }.onFailure {
            Toast.makeText(activity, "暂时无法启动生物识别，请稍后再试。", Toast.LENGTH_SHORT).show()
        }
    }

internal fun SettingsPanelSection.showCareSettingsDialog(builder: AlertDialog.Builder): AlertDialog =
        MarsLegacyPanelStyler.showDialog(builder, palette).also { dialog ->
            for (which in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
                dialog.getButton(which)?.apply {
                    isSingleLine = false
                    minHeight = activity.dp(52)
                }
            }
        }

internal fun SettingsPanelSection.careAction(label: String, click: () -> Unit): View =
        action(label, Role.PRIMARY_ACTION, click).apply {
            textSize = 20f
            isSingleLine = false
            minHeight = activity.dp(52)
        }

internal fun SettingsPanelSection.openBatteryKeepAliveSettings() {
        val profile = org.mobileagent.v2.app.fastbrain.OemCheckupProfile.forManufacturer(
            Build.MANUFACTURER.orEmpty(), Build.VERSION.SDK_INT,
        )
        val item = OemCheckupNavigator.batteryWhitelistItem(profile, activity.packageName)
        val outcome = OemCheckupNavigator.launchOnAndroid(activity, item)
        showCheckupFeedback(outcome.detail)
        if (!outcome.launched || outcome.fellBackToAppDetails) {
            Toast.makeText(activity, outcome.detail, Toast.LENGTH_LONG).show()
        }
    }

internal fun SettingsPanelSection.showKeepAliveCheckupDialog() {
        val profile = org.mobileagent.v2.app.fastbrain.OemCheckupProfile.forManufacturer(
            Build.MANUFACTURER.orEmpty(), Build.VERSION.SDK_INT,
        )
        val accState = runtime.accessibilityHealth.state()
        val batteryIgnored = runtime.accessibilityHealth.isIgnoringBatteryOptimizations()
        val recentForceStop = runtime.accessibilityHealth.recentForceStopDiagnosis()
        val latestExit = runtime.accessibilityHealth.latestExitDiagnosis()
        val container = column().apply {
            setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(12))
        }
        val statusSummary = buildString {
            appendLine("• 无障碍服务：${accState.label}")
            appendLine("• 电池优化白名单：${if (batteryIgnored) "不受限制（已放行）" else "受限制（切后台可能被杀）"}")
            val exitLine = recentForceStop?.let { "上次检测到系统强停 (${it.tag})" }
                ?: latestExit?.let { "${it.kind.label} (${it.tag})" }
                ?: "暂无强停记录"
            append("• 最近退出诊断：$exitLine")
        }
        container.addView(text(statusSummary, 13f, Role.PRIMARY_TEXT), spaced(4))
        if (recentForceStop != null || !batteryIgnored) {
            container.addView(
                text(
                    "检测到系统后台策略曾强停 Abel 或电池仍受限。请按下方顺序点选完成，系统不再强停后无障碍即可长期在线。",
                    12f, Role.DANGER_ACTION,
                ),
                spaced(6),
            )
        }
        val items = OemCheckupNavigator.buildChecklist(profile, activity.packageName)
        for (item in items) {
            container.addView(heading(item.title), spaced(10))
            container.addView(text(item.detail, 12f, Role.HINT), spaced(2))
            container.addView(
                action(item.buttonLabel, Role.SECONDARY_ACTION) {
                    val outcome = OemCheckupNavigator.launchOnAndroid(activity, item)
                    showCheckupFeedback(outcome.detail)
                },
                spaced(6),
            )
        }
        val scroll = ScrollView(activity).apply {
            clipToPadding = false
            setPadding(0, 0, 0, activity.dp(16))
            addView(container)
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("${OemCheckupNavigator.vendorDisplayName(profile.vendor)} 防断连保活体检")
            .setView(scroll)
            .setNegativeButton("关闭", null)
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

