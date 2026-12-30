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
internal fun SettingsPanelSection.showProactiveWatchersDialog() {
        val store = runtime.memoryRuntime.proactiveWatcherStore
        val engine = runtime.memoryRuntime.proactiveWatcherEngine
        val appContext = activity.applicationContext
        engine.setOnAlertEmitted { alert ->
            mainHandler.post {
                runCatching { ProactiveAlertNotifier(appContext).notifyAlert(alert) }
            }
        }
        engine.setHostWatcherSyncer { _ ->
            val controller = abelWorkTunnelControllerProvider?.invoke()
            if (controller != null) {
                controller.syncHostWatcherAlerts(engine)
            } else {
                AbelHostWatcherBridge.syncHostAlertsIfConnected(engine)
            }
        }
        var busyWatcherId: String? = null
        lateinit var panel: ProactiveWatcherPanelView

        fun refresh(banner: String? = null) {
            panel.render(
                watchers = store.list(),
                alerts = store.listAlerts(ProactiveWatcherPanelView.MAX_RECENT_ALERTS),
                busyWatcherId = busyWatcherId,
                banner = banner,
                checking = busyWatcherId != null,
            )
        }

        val callbacks = object : ProactiveWatcherPanelView.Callbacks {
            override fun onQuickCreate(kind: WatcherKind) {
                showProactiveQuickCreateDialog(kind) { refresh() }
            }

            override fun onToggleWatcher(watcherId: String, enabled: Boolean) {
                store.setEnabled(watcherId, enabled)
                refresh()
            }

            override fun onDeleteWatcher(watcherId: String) {
                val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("删除守望项")
                    .setMessage("删除后不再检查该守望项，它的历史提醒也会一并清除。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("删除") { _, _ ->
                        store.delete(watcherId)
                        refresh()
                    }
                showSettingsConfirmation(builder)
            }

            override fun onCheckNow(watcherId: String) {
                if (busyWatcherId != null) return
                busyWatcherId = watcherId
                refresh()
                Thread {
                    val result = runCatching { engine.runWatcher(watcherId) }.getOrNull()
                    mainHandler.post {
                        busyWatcherId = null
                        val banner = when (result?.status) {
                            null -> "检查失败，请稍后再试"
                            ProactiveCheckStatus.SKIPPED_ESTOP -> "当前处于急停状态，已跳过检查"
                            ProactiveCheckStatus.SKIPPED_RUNNING -> "上一次检查尚未结束，请稍候"
                            ProactiveCheckStatus.FAILED -> result.summary
                            ProactiveCheckStatus.BLOCKED -> result.summary
                            else -> null
                        }
                        refresh(banner)
                    }
                }.apply {
                    name = "abel-proactive-check"
                    start()
                }
            }
        }

        panel = ProactiveWatcherPanelView(activity, palette, callbacks, elderCare = runtime.elderCare)
        refresh()
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            clipToPadding = false
            setPadding(0, 0, 0, activity.dp(16))
            addView(
                panel,
                android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("主动守望与定时任务")
            .setView(scroll)
            .setPositiveButton("关闭", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        val closeButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        closeButton.minHeight = maxOf(closeButton.minHeight, activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP))
    }

internal fun SettingsPanelSection.showProactiveQuickCreateDialog(kind: WatcherKind, onSaved: () -> Unit) {
        val store = runtime.memoryRuntime.proactiveWatcherStore
        val defaults = when (kind) {
            WatcherKind.DAILY_BRIEF -> Triple("每日简报", "汇总置顶任务检查点与下一步", 1440)
            WatcherKind.REMINDER -> Triple("定时提醒", "起来喝口水，活动一下", 60)
            WatcherKind.URL_CHANGE -> Triple("网页变化追踪", "", 60)
            WatcherKind.HOST_WATCHER -> Triple("宿主机守望", "", 60)
        }
        val box = column().apply {
            setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(4))
        }
        val titleField = field(box, "名称（1–60 字）", InputType.TYPE_CLASS_TEXT).apply {
            setText(defaults.first)
        }
        val targetField = field(
            box,
            if (kind == WatcherKind.URL_CHANGE) "网页地址（仅公网 https://）" else "提醒内容 / 备注",
            InputType.TYPE_CLASS_TEXT,
        ).apply {
            setText(defaults.second)
        }
        val intervalField = field(box, "检查间隔（分钟，15–1440）", InputType.TYPE_CLASS_NUMBER).apply {
            setText(defaults.third.toString())
        }
        val errorBanner = TextView(activity).apply {
            visibility = View.GONE
            textSize = if (runtime.elderCare) 16f else 13f
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(palette.inkDanger)
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
            background = MarsDrawables.roundedRect(
                activity,
                palette.badgeContainer(MarsSemantic.DANGER),
                palette.accentDanger,
                MarsShape.ERROR_BANNER_RADIUS_DP,
            )
        }
        box.addView(errorBanner, spaced(8))
        MarsLegacyPanelStyler.apply(box, palette)
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("新增 · ${kind.labelZh}")
            .setView(box)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        val saveButton = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        saveButton.minHeight = maxOf(saveButton.minHeight, activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP))
        saveButton.setOnClickListener {
            errorBanner.visibility = View.GONE
            val draft = ProactiveWatcherDraft(
                watcherId = newProactiveWatcherId(kind),
                title = titleField.text.toString(),
                kind = kind,
                target = targetField.text.toString(),
                intervalMinutes = intervalField.text.toString().trim().toIntOrNull() ?: 60,
                enabled = true,
            )
            when (val result = store.upsert(draft)) {
                is ProactiveWatcherWriteResult.Accepted -> {
                    dialog.dismiss()
                    onSaved()
                }
                is ProactiveWatcherWriteResult.Rejected -> {
                    val reason = proactiveRejectReasonMessage(result.reason)
                    errorBanner.text = reason
                    errorBanner.visibility = View.VISIBLE
                    errorBanner.announceForAccessibility(reason)
                    errorBanner.post {
                        if (errorBanner.visibility != View.VISIBLE) return@post
                        errorBanner.requestRectangleOnScreen(
                            android.graphics.Rect(0, 0, errorBanner.width, errorBanner.height),
                            true,
                        )
                    }
                }
            }
        }
    }

internal fun SettingsPanelSection.newProactiveWatcherId(kind: WatcherKind): String {
        proactiveIdCounter += 1
        val prefix = when (kind) {
            WatcherKind.DAILY_BRIEF -> "brief"
            WatcherKind.REMINDER -> "remind"
            WatcherKind.URL_CHANGE -> "url"
            WatcherKind.HOST_WATCHER -> "host"
        }
        return "pw_${prefix}_${System.currentTimeMillis().toString(36)}_$proactiveIdCounter"
    }

internal fun SettingsPanelSection.proactiveRejectReasonMessage(reason: String): String = when (reason) {
        ProactiveWatcherStore.REASON_LIMIT_EXCEEDED -> "最多只能保存 20 个守望项，请先删除不再需要的守望项。"
        ProactiveWatcherStore.REASON_INVALID_ID -> "守望项编号无效，请重试。"
        ProactiveWatcherStore.REASON_INVALID_TITLE -> "请填写 1–60 个字的名称，不要包含换行或控制字符。"
        ProactiveWatcherStore.REASON_INVALID_TARGET ->
            "目标无效：网页仅支持公网 https:// 地址，不能包含账号信息或内网地址；其他类型请填写不超过 512 字的内容。"
        ProactiveWatcherStore.REASON_TAINTED_CONTENT -> "名称或内容包含疑似提示注入或隐藏字符，已拒绝保存。"
        ProactiveWatcherStore.REASON_SENSITIVE_CONTENT -> "名称或内容包含密钥、手机号等敏感信息，已拒绝保存。"
        else -> "保存失败，请检查输入后重试。"
    }

