package org.mobileagent.v2.app

import org.mobileagent.v2.app.managed.ManagedPhoneUiController
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import android.Manifest
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.media.AudioManager
import android.content.pm.PackageManager
import android.net.Uri
import android.content.res.Configuration
import android.os.Build
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.transition.ChangeBounds
import android.transition.Fade
import android.transition.TransitionManager
import android.transition.TransitionSet
import android.util.Log
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsAnimation
import android.view.WindowInsetsController
import android.view.animation.PathInterpolator
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.core.view.doOnPreDraw
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import java.io.File
import java.lang.ref.WeakReference
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.ChatAttachment
import org.mobileagent.v2.app.chat.ChatAttachmentPicker
import org.mobileagent.v2.app.chat.ChatSearchHit
import org.mobileagent.v2.app.chat.ChatSession
import org.mobileagent.v2.app.capability.MarsCapabilityCard
import org.mobileagent.v2.app.fastbrain.FastBrainRouteContext
import org.mobileagent.v2.app.fastbrain.FirstHopPlan
import org.mobileagent.v2.app.fastbrain.OemCheckupNavigator
import org.mobileagent.v2.app.fastbrain.SlowBrainHandoffRequest
import org.mobileagent.v2.app.feedback.MarsFeedbackCue
import org.mobileagent.v2.app.orchestration.OrchestrationDecision
import org.mobileagent.v2.app.orchestration.OrchestrationTask
import org.mobileagent.v2.app.quant.QuantErrorCode
import org.mobileagent.v2.app.orchestration.SemanticIntentRouter
import org.mobileagent.v2.app.quant.QuantGatewayException
import org.mobileagent.v2.app.analyst.AnalystCommand
import org.mobileagent.v2.app.quant.QuantPanelController
import org.mobileagent.v2.app.quant.QuantPanelView
import org.mobileagent.v2.app.runtime.DeviceTierPolicy
import org.mobileagent.v2.app.runtime.TrimAction
import org.mobileagent.v2.app.runtime.trimActionFor
import org.mobileagent.v2.app.research.WebResearchAppFallback
import org.mobileagent.v2.app.shopping.PriceCompareUiController
import org.mobileagent.v2.app.storage.WorkspacePanelSection
import org.mobileagent.v2.app.terminal.NotificationPermissionState
import org.mobileagent.v2.app.terminal.TerminalErrorCode
import org.mobileagent.v2.app.terminal.TerminalGatewayException
import org.mobileagent.v2.app.terminal.WorkstationController
import org.mobileagent.v2.app.terminal.WorkstationNotificationGuard
import org.mobileagent.v2.app.terminal.WorkstationNotificationPublisher
import org.mobileagent.v2.app.terminal.WorkstationPanelView
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostAgentCardHost
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostAgentCardState
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentBackend
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentRunSnapshot
import org.mobileagent.v2.app.remote.tunnel.validateAgentPrompt
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostAgentCardView
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostAgentCopy
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostJobCardHost
import org.mobileagent.v2.app.remote.tunnel.AbelHostAgentProposal
import org.mobileagent.v2.app.remote.tunnel.AbelHostCapabilityBridge
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostJobCardView
import org.mobileagent.v2.app.remote.tunnel.AbelHostPlanCardHost
import org.mobileagent.v2.app.remote.tunnel.AbelHostPlanCardView
import org.mobileagent.v2.app.remote.tunnel.FrozenPlanArtifact
import org.mobileagent.v2.app.remote.tunnel.HostAgentCardStatus
import org.mobileagent.v2.app.remote.tunnel.HostPlanProgressUiState
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostJobCardCopy
import org.mobileagent.v2.app.remote.tunnel.AbelChatHostJobNotice
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobCopy
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobCapsuleState
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobCapsuleView
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobLogDialog
import org.mobileagent.v2.app.remote.tunnel.AbelHostJobUiState
import org.mobileagent.v2.app.remote.tunnel.AbelJobState
import org.mobileagent.v2.app.remote.tunnel.AbelQrScannerActivity
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelController
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelDialog
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelUiState
import org.mobileagent.v2.app.remote.tunnel.HostJobApprovalCardState
import org.mobileagent.v2.app.remote.tunnel.HostJobApprovalStatus
import org.mobileagent.v2.app.remote.tunnel.HostJobCapsuleMode
import org.mobileagent.v2.app.remote.tunnel.HostJobRiskTier
import org.mobileagent.v2.app.remote.tunnel.PairedHostStore
import org.mobileagent.v2.app.decomposer.DecomposerProgressSnapshot
import org.mobileagent.v2.app.decomposer.SubtaskExecutionOutcome
import org.mobileagent.v2.app.decomposer.SubtaskExecutor
import org.mobileagent.v2.app.ui.ResponsiveContentLayoutPolicy
import org.mobileagent.v2.app.ui.composer.ComposerEvent
import org.mobileagent.v2.app.ui.composer.ComposerMode
import org.mobileagent.v2.app.ui.composer.VoiceDuplexLevelArbiter
import org.mobileagent.v2.app.ui.composer.VoiceLevelDirection
import org.mobileagent.v2.app.ui.composer.VoiceLevelSignal
import org.mobileagent.v2.app.ui.composer.VoiceprintPreviewOverrideState
import org.mobileagent.v2.app.ui.input.MarsControlConfig
import org.mobileagent.v2.app.ui.input.MarsControlPrefsStore
import org.mobileagent.v2.app.ui.input.BackNavigationStackPolicy
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.ui.memory.MemoryHubUiController
import org.mobileagent.v2.app.ui.memory.MemoryHubUiHost
import org.mobileagent.v2.app.ui.input.BackDismissTarget
import org.mobileagent.v2.app.ui.input.DrawerSwipeGesturePolicy
import org.mobileagent.v2.app.ui.input.SlashPrefixParser
import org.mobileagent.v2.app.ui.input.MarsSettingsSection
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsEasing
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsThemeMode
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.offline.EmergencyPanelView
import org.mobileagent.v2.app.offline.OfflineDbPaths
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.ui.timeline.HumanReadableCopyMapper
import org.mobileagent.v2.app.ui.timeline.MarsWorkbenchStateModel
import org.mobileagent.v2.app.ui.timeline.TopBarStatusInputs
import org.mobileagent.v2.app.ui.widget.ConversationInputGuidance
import org.mobileagent.v2.app.ui.widget.ConversationRetryHandoffs
import org.mobileagent.v2.app.ui.widget.ImmersiveVoiceUiLatch
import org.mobileagent.v2.app.ui.widget.MarsDualModeComposerView
import org.mobileagent.v2.app.ui.widget.VoiceprintMorph
import org.mobileagent.v2.app.ui.widget.VoiceprintStateFlags
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualState
import org.mobileagent.v2.app.ui.widget.VoiceprintVisualStateResolver
import org.mobileagent.v2.app.ui.widget.bindOptionalText
import org.mobileagent.v2.app.ui.widget.clearHiddenText
import org.mobileagent.v2.app.ui.widget.MarsTopBarView
import org.mobileagent.v2.app.ui.widget.MarsUnifiedTimelineSection
import org.mobileagent.v2.app.ui.widget.MarsVariantControlSheetView
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchDrawerView
import org.mobileagent.v2.app.ui.widget.MarsWorkbenchLayout
import org.mobileagent.v2.app.ui.widget.marsIcon
import org.mobileagent.v2.app.ui.widget.motionEnabled
import org.mobileagent.v2.app.variant.MarsVariantRuntime
import org.mobileagent.v2.app.variant.VariantSessionController
import org.mobileagent.v2.app.variant.VariantUiSnapshot
import org.mobileagent.v2.app.voice.VoiceDispatchAttempt
import org.mobileagent.v2.app.voice.VoiceUiState
import org.mobileagent.v2.app.terminal.ProjectExecutionTarget
import org.mobileagent.v2.app.terminal.WorkstationExecutionMode
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.SlowBrainBackend
import org.mobileagent.v2.app.ui.widget.HorizonChromePolicy
import org.mobileagent.v2.app.ui.widget.HorizonChromeState
import org.mobileagent.v2.app.ui.widget.HorizonDaypart
import org.mobileagent.v2.app.ui.widget.HorizonInteraction
import org.mobileagent.v2.app.capability.HorizonTool
import org.mobileagent.v2.app.ui.widget.HorizonPlusPanel
import org.mobileagent.v2.app.ui.widget.HorizonToolSheet
import org.mobileagent.v2.spi.voice.VoiceSessionState
import org.mobileagent.v2.spi.WindowSecurityState

internal class ConversationRetryViewModel : ViewModel() {
    val handoffs = ConversationRetryHandoffs()
}

internal fun showDeveloperEntries(developerModeEnabled: Boolean, elderCare: Boolean): Boolean =
    developerModeEnabled && !elderCare

internal enum class QuickSlashAction(val label: String, val developerOnly: Boolean = false) {
    PLAN("先出计划（/plan）"),
    DEEP("深度思考（/deep）"),
    SWARM("多角色协同 (/swarm)\n并行拆解与交叉审校（支持文本附件）"),
    FAST("快速处理（/fast）"),
    MEETING("随身会议纪要（静默转写）"),
    KNOWLEDGE_BASE("本地资料知识库（导入/管理）"),
    WEEKLY_REPORT("生成本周周报草稿"),
    RESEARCH("联网调研资料"),
    MARKET_ANALYST("只读行情与 MA60（/analyst）"),
    PREFERENCES("查看偏好档案"),
    NEW_CHAT("新开对话"),
    WORKSTATION_MODE("切换工作站执行模式"),
    WEBHOOK("配置飞书/钉钉/企微 Webhook", developerOnly = true);

    fun locked(elderCare: Boolean) = elderCare && this == SWARM
    fun displayLabel(elderCare: Boolean) = if (locked(elderCare)) "$label · 关怀模式已锁定" else label

    fun isAvailable(developerModeEnabled: Boolean, elderCare: Boolean): Boolean = when {
        this == WORKSTATION_MODE -> !elderCare
        developerOnly -> showDeveloperEntries(developerModeEnabled, elderCare)
        else -> true
    }
}

internal fun quickSlashActions(developerModeEnabled: Boolean, elderCare: Boolean): List<QuickSlashAction> =
    QuickSlashAction.entries.filter { it.isAvailable(developerModeEnabled, elderCare) }

/** Task console and offline acceptance surface for V2 mode 1. */
class MainActivity : ComponentActivity() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var workspacePanel: WorkspacePanelSection
    private lateinit var accessibilityRecoveryBar: LinearLayout
    private lateinit var accessibilityRecoveryMessage: TextView
    private lateinit var accessibilityRecoveryActionButton: TextView
    private lateinit var accessibilityRecoveryDismissButton: TextView
    private var lastAccessibilityState: AccessibilityHealthChecker.State? = null
    private var accessibilityRecoveryDismissed = false
    private var elderUi = false
    private var careConversationVisible = false
    private lateinit var careHome: ElderCareHomeView
    private lateinit var careConversationPage: View
    private var activeEmergencyPanelView: WeakReference<EmergencyPanelView>? = null
    private val accessibilityConnectionListener: () -> Unit = {
        mainHandler.post {
            refreshAccessibilityRecovery(connectionChanged = true)
            if (::settingsPanel.isInitialized) settingsPanel.refreshHealth()
        }
    }
    private val accessibilityBindingListener: () -> Unit = {
        mainHandler.post {
            if (!resumed || isDestroyed) return@post
            refreshAccessibilityRecovery(connectionChanged = true)
            if (::settingsPanel.isInitialized && settingsPanel.isVisible()) {
                settingsPanel.refreshAccessibilitySummary()
            }
        }
    }
    private val accessibilitySettingsObserver = object : android.database.ContentObserver(mainHandler) {
        override fun onChange(selfChange: Boolean) {
            if (!resumed || isDestroyed) return
            refreshAccessibilityRecovery()
            if (::settingsPanel.isInitialized && settingsPanel.isVisible()) settingsPanel.refreshAccessibilitySummary()
        }
    }
    private val emergencyStopBus = EmergencyStopBus.GLOBAL
    private val dispatchVoiceTask get() = taskDispatchCoordinator.voiceTaskDispatcher
    private val elapsedClock = object : Clock {
        override fun monotonicNanos(): Long = SystemClock.elapsedRealtimeNanos()
    }
    private val emergencyListener: () -> Unit = {
        runOnUiThread {
            if (isDestroyed) return@runOnUiThread
            val killed = emergencyStopBus.isKilled()
            if (killed) {
                val wasImmersiveOrVoice = !elderUi && (isImmersiveVoiceStageVisible() || voiceTimelineState.isActive)
                immersiveVoiceLatch.onEmergencyStop(wasImmersiveOrVoice)
                voiceDuplexArbiter.reset()
                mode1.pendingLoop?.decision?.complete(TaskLoopDecision.END)
                mode1.pendingIntervention?.decision?.complete(Mode1InterventionDecision.Cancel)
                taskPanels.clearLoopPause()
                taskPanels.clearIntervention()
                if (::timelineSection.isInitialized) {
                    timelineSection.clearLiveLoopPause()
                    timelineSection.clearLiveIntervention()
                    timelineSection.setEmergencyHalted(
                        true,
                        "来源 ${emergencyStopBus.snapshot().source ?: "USER"} · 所有控机与语音任务已中止。",
                    )
                }
                if (::composerView.isInitialized) composerView.dispatch(ComposerEvent.EmergencyStop)
                showKilledReceiptToast(applicationContext)
                Mode1InterventionNotifier.cancel(this)
                if (mode1RunController.taskScreenOn) mode1RunController.setTaskScreenOn(false)
            } else {
                immersiveVoiceLatch.onEmergencyReset()
                if (::timelineSection.isInitialized) {
                    timelineSection.setEmergencyHalted(false)
                }
            }
            refreshImmersiveVoiceStage(voiceTimelineState)
            refreshChatReadAloud()
            settingsPanel.refreshEmergencyStatus()
            refreshTopBarStatus()
        }
    }
    private val overlayStatusListener: () -> Unit = {
        mode1RunController.refreshTaskScreenOnFallback()
        settingsPanel.refreshEmergencyStatus()
    }
    private val overlayDiagnosticListener: (String) -> Unit = { code ->
        mainHandler.post {
            if (!isDestroyed && !elderUi) taskPanels.showEvent("悬浮胶囊未附着: ${code.take(96)}")
        }
    }
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        settingsPanel.refreshHealth()
    }
    private var pendingLocationGoal: String? = null
    private var requestingCoarseLocation = false
    private var careAutoListenAttemptedThisForeground = false
    private var careAutoListenSuppressedByUser = false
    private val coarseLocationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        requestingCoarseLocation = false
        val goal = pendingLocationGoal
        pendingLocationGoal = null
        if (goal != null && !isDestroyed) startCloudTask(goal, sandbox = false)
    }
    private var enrollmentPermissionPending: Boolean = false
    private var pendingDictationSession: String? = null
    private var grantedDictationSession: String? = null
    private var remoteControlsBindGeneration = 0L
    private val recordAudioPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (enrollmentPermissionPending) {
            enrollmentPermissionPending = false
            if (granted && ::settingsPanel.isInitialized) settingsPanel.startVoiceEnrollmentAfterPermission()
            return@registerForActivityResult
        }
        pendingDictationSession?.let { sessionId ->
            pendingDictationSession = null
            if (granted) {
                grantedDictationSession = sessionId
                if (resumed) resumeGrantedDictation()
            } else {
                showToast("未授予麦克风权限，无法开启语音听写")
            }
            return@registerForActivityResult
        }
        if (granted) {
            if (::composerView.isInitialized && composerView.currentState.mode == ComposerMode.VOICE_CONNECTING &&
                !emergencyStopBus.isKilled() && ::voicePanel.isInitialized
            ) {
                voicePanel.startVoiceCallAsync()
            }
            return@registerForActivityResult
        }
        val message = "未授予麦克风权限。请在系统设置中允许 Abel 使用麦克风，或继续打字。"
        if (::composerView.isInitialized) {
            when (composerView.currentState.mode) {
                ComposerMode.VOICE_CONNECTING -> composerView.dispatch(ComposerEvent.VoiceFailed(message))
                ComposerMode.VOICE_LIVE, ComposerMode.VOICE_LIVE_KEYPAD -> composerView.dispatch(ComposerEvent.VoiceEnded)
                ComposerMode.TYPING -> Unit
            }
        }
        resetVoiceUiToTyping(clearError = false)
        if (::careHome.isInitialized) careHome.showCaption(message)
    }
    private var pendingMkbDatasetId = "custom_etf"
    private val openMkbDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        if (runtime.elderCare) return@registerForActivityResult
        val datasetId = pendingMkbDatasetId
        quantController.importLocalDataset(datasetId) {
            contentResolver.openInputStream(selected)
                ?: throw QuantGatewayException(QuantErrorCode.IO_ERROR, "所选文档流不可读")
        }
    }
    private val openPersonaDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null && ::settingsPanel.isInitialized) {
            settingsPanel.importPersonaDocument {
                checkNotNull(contentResolver.openInputStream(uri)) { "无法读取所选文档。" }
            }
        }
    }
    private var pendingOfflineAsrPackId: String? = null
    private val openOfflineAsrZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        val packId = pendingOfflineAsrPackId ?: return@registerForActivityResult
        if (::settingsPanel.isInitialized) {
            settingsPanel.importOfflineAsrZip(packId) {
                contentResolver.openInputStream(selected)
            }
        }
    }
    private val openCamPlusZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        runtime.offlineVoicePackManager.importCamPlusZipAsync(
            openZipStream = {
                contentResolver.openInputStream(selected)
                    ?: throw java.io.IOException("所选 CAM++ 模型文档流不可读")
            },
        )
    }
    private var pendingNeuralTtsModelId: String? = null
    private val openNeuralTtsZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        val modelId = pendingNeuralTtsModelId ?: return@registerForActivityResult
        if (::settingsPanel.isInitialized) {
            settingsPanel.importNeuralTtsZip(modelId) {
                contentResolver.openInputStream(selected)
            }
        }
    }
    private val openBootstrapZip = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        if (runtime.elderCare) return@registerForActivityResult
        workstationController.importBootstrapZipAsync {
            contentResolver.openInputStream(selected)
                ?: throw TerminalGatewayException(TerminalErrorCode.IO_FAILED, "所选引导包文档流不可读")
        }
    }
    private var pendingCameraFile: File? = null
    private var pendingCameraUri: Uri? = null
    private val requestChatCameraPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            launchChatCamera()
        } else {
            Toast.makeText(this, "需要相机权限才能拍照发送给 Abel。", Toast.LENGTH_SHORT).show()
        }
    }
    private val takeChatPhoto = registerForActivityResult(ActivityResultContracts.TakePicture()) { saved ->
        val file = pendingCameraFile
        val uri = pendingCameraUri
        pendingCameraFile = null
        pendingCameraUri = null
        if (saved && uri != null && file != null && file.isFile && file.length() > 0L) {
            loadChatAttachment(ChatAttachmentPicker.CAMERA, uri, cleanupFile = file)
        } else {
            runCatching { file?.delete() }
        }
    }
    private val openChatImage = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) loadChatAttachment(ChatAttachmentPicker.IMAGE, result.data?.data)
    }
    private val openChatFile = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) loadChatAttachment(ChatAttachmentPicker.FILE, result.data?.data)
    }
    private val openVideoAssets = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val data = result.data ?: return@registerForActivityResult
        val uris = buildList {
            data.clipData?.let { clip -> for (i in 0 until clip.itemCount) add(clip.getItemAt(i).uri) }
            data.data?.let(::add)
        }.distinct().take(12)
        if (uris.isEmpty()) return@registerForActivityResult
        runtime.runIo {
            val outDir = org.mobileagent.v2.app.video.VideoGalleryExporter.managedOutputDir(this)
            val repo = runtime.memoryRuntime.videoAssetRepository.apply {
                configureAssetsDir(org.mobileagent.v2.app.video.VideoAssetRepository.managedAssetsDir(outDir))
            }
            var importedImages = 0
            var importedVideos = 0
            for (uri in uris) {
                val mime = runCatching { contentResolver.getType(uri) }.getOrNull().orEmpty().lowercase()
                if (mime.startsWith("video/")) {
                    if (repo.importVideoUri(this, uri) != null) importedVideos++
                } else {
                    if (repo.importImageUri(this, uri) != null) importedImages++
                }
            }
            val message = when {
                importedVideos > 0 && importedImages > 0 ->
                    "已导入 $importedImages 张照片、$importedVideos 段短视频（已自动清除定位与设备信息）"
                importedVideos > 0 ->
                    "已导入 $importedVideos 段短视频（已自动清除定位与设备信息）"
                else ->
                    "已导入 $importedImages 张图片素材（已自动清除定位与设备信息）"
            }
            mainHandler.post { Toast.makeText(this, message, Toast.LENGTH_SHORT).show() }
        }
    }
    private val openKnowledgeBaseFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        importDocumentToKnowledgeBaseAsync(selected)
    }
    private val openEmergencyKbDb = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        Thread {
            val message = try {
                val stream = contentResolver.openInputStream(selected) ?: throw java.io.IOException("unreadable")
                stream.use { OfflineDbPaths.installUpdatedKnowledgeDb(applicationContext, it) }
                "本地百科库已更新，正在重新加载。"
            } catch (_: Throwable) {
                "导入失败：请选择有效的离线百科库文件（.db，且不超过 256 MB）。"
            }
            mainHandler.post {
                if (!isDestroyed) activeEmergencyPanelView?.get()?.notifyKnowledgeDbUpdated(message)
            }
        }.apply { isDaemon = true; name = "mars-emergency-kb-import" }.start()
    }
    private val openLocalGgufFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val selected = uri ?: return@registerForActivityResult
        if (::settingsPanel.isInitialized) settingsPanel.importLocalGgufFile(selected)
    }
    private lateinit var settingsPanel: SettingsPanelSection
    private lateinit var panelData: TaskPanelData
    internal lateinit var sandboxSection: SandboxPanelSection
        private set
    internal lateinit var mode1RunController: Mode1RunController
        private set
    private lateinit var priceCompareController: PriceCompareUiController
    private lateinit var priceComparePage: FrameLayout
    private var priceCompareCard: PriceCompareCardSection? = null
    private var savedPriceDraft: String? = null
    private var savedPriceExpanded: Boolean? = null
    private var priceCompareUiToken: Long = 0L
    private lateinit var voicePanel: VoicePanelSection
    private val voiceOrchestrator get() = runtime.voiceOrchestrator
    private var voiceUiToken: Long = 0L
    private var voiceLevelSubscription: java.io.Closeable? = null
    private val voiceDuplexArbiter = VoiceDuplexLevelArbiter()
    private val immersiveVoiceLatch = ImmersiveVoiceUiLatch()
    private var voiceReturnPill: LinearLayout? = null
    private var voiceReturnMainLabel: TextView? = null
    private var voiceReturnActionLabel: TextView? = null
    private lateinit var abelHostJobCapsuleView: AbelHostJobCapsuleView
    private lateinit var abelChatHostJobCardView: AbelChatHostJobCardView
    private lateinit var abelChatHostAgentCardView: AbelChatHostAgentCardView
    private lateinit var abelHostPlanCardView: AbelHostPlanCardView
    private var abelWorkTunnelController: AbelWorkTunnelController? = null
    private var activeAbelWorkTunnelDialog: AbelWorkTunnelDialog? = null
    private val openAbelQrScanner = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val rawTicket = if (result.resultCode == RESULT_OK) {
            result.data?.getStringExtra(AbelQrScannerActivity.EXTRA_RAW_TICKET)
        } else {
            null
        }
        activeAbelWorkTunnelDialog?.onQrScanResult(rawTicket)
    }
    private var abelChatHostJobCard: HostJobApprovalCardState? = null
    private var abelChatHostAgentCard: AbelChatHostAgentCardState? = null
    private var abelHostAgentPollRunnable: Runnable? = null
    private var abelChatJobNotice: AbelChatHostJobNotice? = null
    private var abelChatJobBusy: Boolean = false
    private var lastShownAbelHostJobError: String? = null
    private val voiceOverrides = VoiceprintPreviewOverrideState()
    private var previewTimelineSeeded: Boolean = false
    private val voiceSpeakHoldRefresh = Runnable {
        if (!isDestroyed) refreshImmersiveVoiceStage(voiceTimelineState)
    }
    private lateinit var quantPage: FrameLayout
    private lateinit var quantPanelView: QuantPanelView
    private lateinit var quantController: QuantPanelController
    private var quantUiToken: Long = 0L
    private lateinit var workstationPage: FrameLayout
    private var savedWorkstationDraft: String? = null
    private lateinit var workstationPanelView: WorkstationPanelView
    private lateinit var workstationController: WorkstationController
    private var workstationUiToken: Long = 0L
    private lateinit var runtime: TaskRuntime
    private var managedPhoneUi: ManagedPhoneUiController? = null
    private var horizonTactileAudioEngine: org.mobileagent.v2.app.ui.widget.HorizonTactileAudioEngine? = null
    private val mode1 get() = runtime.mode1
    private lateinit var taskPanels: TaskPanels
    private lateinit var themeController: MarsThemeController
    private var accessibilityRecoveryAction = AccessibilityRecoveryBarState.RecoveryAction.ACCESSIBILITY_SETTINGS
    private lateinit var rootFrame: FrameLayout
    private lateinit var mainColumn: LinearLayout
    private lateinit var topBarView: MarsTopBarView
    private lateinit var subPageBanner: LinearLayout
    private lateinit var subPageTitle: TextView
    private lateinit var backToTimelineBtn: TextView
    private var modelConfigured = false
    private var readinessCard: org.mobileagent.v2.app.ui.widget.MarsReadinessCardView? = null
    private var control = MarsControlConfig()
    private lateinit var mainDialogHost: MainDialogHost
    internal lateinit var chatSessionUiController: ChatSessionUiController
        private set
    private lateinit var memoryHubUiController: MemoryHubUiController
    internal lateinit var taskDispatchCoordinator: MainTaskDispatchCoordinator
        private set
    private lateinit var officeToolsUiController: OfficeToolsUiController
    private lateinit var chatComposerController: ChatComposerController
    private lateinit var variantSessionController: VariantSessionController
    private var removeVariantListener: (() -> Unit)? = null
    private var activeVariantSheet: MarsVariantControlSheetView? = null
    private var sideQuestionCapsule: TextView? = null
    private var activeSideConversationDialog: AlertDialog? = null
    private var activeSideConversationView: org.mobileagent.v2.app.ui.widget.SideConversationSheetView? = null
    private var sideConversationController: org.mobileagent.v2.app.chat.SideConversationController? = null
    private var pendingMainFollowUpPrompt: String? = null
    private var plusPanelOverlay: View? = null
    private var plusPanelCard: HorizonPlusPanel? = null
    private var plusPanelAnchorListener: View.OnLayoutChangeListener? = null
    private val taskDispatchHost = object : MainTaskDispatchHost {
        override fun isUiAlive(): Boolean = !isDestroyed

        override fun isActivityResumed(): Boolean = resumed

        override fun isSandboxScanning(): Boolean = ::sandboxSection.isInitialized && sandboxSection.isScanning

        override fun currentMode1TaskDispatcher(): MainTaskDispatchCoordinator? {
            val ui = mode1.activity?.takeUnless { it.isDestroyed } ?: return null
            return ui.taskDispatchCoordinator
        }

        override fun showTaskEvent(message: String) {
            taskPanels.showEvent(message)
        }

        override fun showSandboxRunStatus(message: String) {
            sandboxSection.showRunStatus(message)
        }

        override fun appendTimelineEvent(message: String) {
            timelineSection.appendLiveEvent(message)
        }

        override fun clearTimeline() {
            taskPanels.clearTimeline()
        }

        override fun showAccessibilityRecoveryGuidance() {
            showAccessibilityRecovery()
        }

        override fun refreshDispatchHeader() {
            refreshTopBarStatus()
        }

        override fun refreshDispatchAuditIfVisible() {
            refreshAuditIfVisible()
        }

        override fun reloadChatTimeline() {
            chatSessionUiController.reloadChatTimelineAsync()
        }

        override fun completeTimelineRetryRouting(message: ChatMessage, routed: Boolean) {
            finishTimelineRetryRouting(message, routed)
        }

        override fun timelineRetryRouteAllowed(): Boolean = canRouteTimelineRetry()

        override fun moveTaskToBackForScreenRisk(generation: Any) {
            emergencyStopBus.withSyncDispatchGuard(generation) { moveTaskToBack(true) }
        }

        override fun canPromoteEmergencyService(): Boolean =
            runtime.accessibilityConnected() || Settings.canDrawOverlays(this@MainActivity)

        override fun ensureEmergencyStopForegroundService() {
            EmergencyStopForegroundService.ensureVisible(this@MainActivity)
        }

        override fun lastCloudSettings(): EncryptedConfigStore.CloudSettings = panelData.lastSettings

        override fun setLastCloudSettings(settings: EncryptedConfigStore.CloudSettings) {
            panelData.lastSettings = settings
        }

        override fun mode1Controller(): Mode1RunController = mode1RunController

        override fun developerToolsEnabled(): Boolean = control.developerToolsEnabled

        override fun auditFallbackPackageName(): String = packageName
    }
    private val officeToolsHost = object : OfficeToolsUiHost {
        override fun isDestroyed(): Boolean = this@MainActivity.isDestroyed

        override fun developerShortcutsEnabled(): Boolean = this@MainActivity.developerShortcutsEnabled()

        override fun launchKnowledgeBasePicker(mimeTypes: Array<String>) {
            openKnowledgeBaseFile.launch(mimeTypes)
        }

        override fun submitRewritePrompt(prompt: String) {
            submitComposerText(prompt, duringLiveCall = false, attachment = null)
        }

        override fun reloadChatTimelineAsync() {
            chatSessionUiController.reloadChatTimelineAsync()
        }

        override fun appendTimelineEvent(message: String) {
            timelineSection.appendLiveEvent(message)
        }
    }
    private val chatSessionHost = object : ChatSessionUiHost {
        override fun isUiAlive(): Boolean = this@MainActivity.isUiAlive()

        override fun isTimelineReady(): Boolean = this@MainActivity.isTimelineReady()

        override fun isDrawerReady(): Boolean = this@MainActivity.isDrawerReady()

        override fun isDrawerOpen(): Boolean = this@MainActivity.isDrawerOpen()

        override fun closeDrawer() = this@MainActivity.closeDrawer()

        override fun hasVisibleConversationContent(): Boolean =
            this@MainActivity.hasVisibleConversationContent()

        override fun isChatTabActive(): Boolean = this@MainActivity.isChatTabActive()

        override fun hasLiveTask(): Boolean = this@MainActivity.hasLiveTask()

        override fun isElderUi(): Boolean = this@MainActivity.isElderUi()

        override fun composerDraft(): String = this@MainActivity.composerDraft()

        override fun prefillComposerDraft(draft: String) = this@MainActivity.prefillComposerDraft(draft)

        override fun showToast(message: String) = this@MainActivity.showToast(message)

        override fun showChatPage() = this@MainActivity.showChatPage()

        override fun setTopicTitle(title: String?) = this@MainActivity.setTopicTitle(title)

        override fun refreshHeaderStatus() = this@MainActivity.refreshHeaderStatus()

        override fun renderTimeline(sessionId: String, messages: List<ChatMessage>) =
            this@MainActivity.renderTimeline(sessionId, messages)

        override fun renderLiveConversation(sessionId: String) =
            this@MainActivity.renderLiveConversation(sessionId)

        override fun renderDrawerSessions(activeSessionId: String, sessions: List<ChatSession>) =
            this@MainActivity.renderDrawerSessions(activeSessionId, sessions)

        override fun renderSearchResults(keyword: String, hits: List<ChatSearchHit>) =
            this@MainActivity.renderSearchResults(keyword, hits)

        override fun onSessionChanged(sessionId: String?) {
            if (::variantSessionController.isInitialized) variantSessionController.onNewSession(sessionId)
        }
    }
    private val memoryHubUiHost = object : MemoryHubUiHost {
        override fun isUiAlive(): Boolean = this@MainActivity.isUiAlive()

        override fun isElderUi(): Boolean = this@MainActivity.isElderUi()

        override fun showToast(message: String) = this@MainActivity.showToast(message)

        override fun onContinueWorkstream(sessionId: String, prompt: String) {
            if (::variantSessionController.isInitialized) {
                variantSessionController.onNewSession(sessionId)
            }
            chatSessionUiController.reloadChatTimelineAsync()
            showPage(MainTab.CHAT.index)
            prefillComposerDraft(prompt)
            if (::timelineSection.isInitialized) timelineSection.refreshPinnedWorkstreams()
        }

        override fun onPinnedWorkstreamsChanged(pinned: List<WorkstreamState>) {
            if (::timelineSection.isInitialized) timelineSection.updatePinnedWorkstreams(pinned)
        }

        override fun openGuiTeaching() {
            chatSessionUiController.openGuiTeachingDialog()
        }
    }

    private val chatComposerHost = object : ChatComposerUiHost {
        override fun isDestroyed(): Boolean = this@MainActivity.isDestroyed

        override fun activeTabIsChat(): Boolean = activeTab == MainTab.CHAT

        override fun voiceTimelineState(): VoiceUiState = this@MainActivity.voiceTimelineState

        override fun showToast(message: String) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_SHORT).show()
        }

        override fun reloadChatTimelineAsync() {
            chatSessionUiController.reloadChatTimelineAsync()
        }

        override fun requestCoarseLocation(goal: String?): Boolean = this@MainActivity.requestCoarseLocation(goal)

        override fun guiRejectionMessage(): String = this@MainActivity.guiRejectionMessage()

        override fun startCloudTask(
            goal: String,
            sandbox: Boolean,
            attachment: ChatAttachment?,
            retry: ChatMessage?,
        ) {
            this@MainActivity.startCloudTask(goal, sandbox, attachment, retry)
        }

        override fun workstationBootstrapReady(): Boolean? =
            when (runtime.workstationController.state().bootstrapState) {
                is org.mobileagent.v2.app.terminal.WorkstationBootstrapUiState.Ready -> true
                is org.mobileagent.v2.app.terminal.WorkstationBootstrapUiState.NotInstalled,
                is org.mobileagent.v2.app.terminal.WorkstationBootstrapUiState.Failed -> false
                else -> null
            }

        override fun workstationExecutionTarget(): ProjectExecutionTarget = runtime.projectExecutionBackend.target

        override fun currentWorkstationExecutionMode(): WorkstationExecutionMode =
            runtime.workstationController.currentExecutionMode()

        override fun startProjectTask(
            userText: String,
            goal: String,
            sessionId: String,
            executionMode: WorkstationExecutionMode,
        ): Boolean = runtime.startProjectTaskFromChat(userText, goal, sessionId, executionMode)

        override fun openWorkstationBootstrapPicker() {
            if (!isDestroyed && !runtime.elderCare) {
                openBootstrapZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            }
        }

        override fun isTimelineReady(): Boolean = ::timelineSection.isInitialized

        override fun inputGuidance(sessionId: String?, retryPending: Boolean): ConversationInputGuidance? =
            timelineSection.inputGuidance(sessionId, retryPending)

        override fun updateComposerGuidance(copy: String, visible: Boolean) {
            if (isDestroyed || !::composerGuidance.isInitialized) return
            if (composerGuidance.text.toString() != copy) composerGuidance.text = copy
            composerGuidance.visibility = if (visible) View.VISIBLE else View.GONE
        }

        override fun isComposerVisible(): Boolean = ::composerView.isInitialized && composerView.visibility == View.VISIBLE

        override fun updateThinkingMode(label: String, isDefault: Boolean) {
            if (!::composerView.isInitialized) return
            composerView.setThinkingModeLabel(label)
            composerView.setThinkingModeIsDefault(isDefault)
        }

        override fun setThinkingModeSaving(saving: Boolean) {
            if (::composerView.isInitialized) composerView.setThinkingModeSaving(saving)
        }

        override fun setAtmosphericGlowActive(streaming: Boolean, voiceActive: Boolean) {
            if (::composerView.isInitialized) composerView.setAtmosphericGlowActive(streaming, voiceActive)
        }

        override fun refreshRetryActions() {
            if (::timelineSection.isInitialized) timelineSection.refreshRetryActions()
        }

        override fun clearEndedTaskGuidance(sessionId: String?) {
            if (::timelineSection.isInitialized) timelineSection.clearEndedTaskGuidance(sessionId)
        }

        override fun setEmergencyHalted(detail: String) {
            timelineSection.setEmergencyHalted(true, detail)
        }

        override fun incrementSteeringCount() {
            timelineSection.incrementSteeringCount()
        }

        override fun appendTimelineEvent(message: String) {
            timelineSection.appendLiveEvent(message)
        }

        override fun showAbelHostJobNotice(title: String, message: String) {
            if (isDestroyed || isFinishing || elderUi) return
            abelChatJobNotice = AbelChatHostJobNotice(title, message)
            if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
            syncAbelChatHostJobCard()
        }

        override fun startEngineeringPlan(taskId: String, goal: String, sessionId: String) {
            timelineSection.startEngineeringPlan(taskId, goal, sessionId)
        }

        override fun updateEngineeringProgress(progress: DecomposerProgressSnapshot) {
            timelineSection.updateEngineeringProgress(progress)
        }

        override fun renderLiveMessages(sessionId: String, progress: List<ChatMessage>, conversation: List<ChatMessage>) {
            timelineSection.renderLiveMessages(sessionId, progress, conversation)
        }

        override fun dispatchTimelineRetryRouted(message: ChatMessage, routed: Boolean) {
            runtime.mode1.activity?.onTimelineRetryRouted(message, routed)
        }

        override fun openAbelHostJobTaskList() {
            abelChatJobNotice = null
            syncAbelChatHostJobCard()
            val controller = ensureAbelWorkTunnelController()
            controller.hostJobUiController.refreshJobs()
            openAbelWorkTunnelDialog()
        }

        override fun prepareAbelHostJob(label: String, argv: List<String>, cwd: String, maxRuntimeSec: Int) {
            prepareAbelHostJobFromChat(label, argv, cwd, maxRuntimeSec)
        }
    }
    private val controlListener: (MarsControlConfig) -> Unit = {
        runOnUiThread { if (!isDestroyed) applyControlPreferences(MarsControlPrefsStore.load(this)) }
    }
    internal lateinit var timelineSection: MarsUnifiedTimelineSection
        private set
    private lateinit var composerView: MarsDualModeComposerView
    private lateinit var composerGuidance: TextView
    private lateinit var fullAccessBadge: TextView
    private var fullAccessEnabled = false
    private var horizonHomeVisible = false
    private var horizonDaypart: HorizonDaypart = HorizonDaypart.at(java.time.LocalTime.now())
    private var horizonVoiceActive = false
    private var appliedChromeState: HorizonChromeState? = null
    private var rootImeVisible = false
    private var imeAnimating = false
    private var lastAppliedDark: Boolean? = null
    private var themeCrossfadeOverlay: ImageView? = null
    private var themeCrossfadeBitmap: android.graphics.Bitmap? = null
    private val insetBandsDrawable = InsetBandsDrawable(
        MarsThemeTokens.EYE_CARE_DARK.bgCanvas,
        MarsThemeTokens.EYE_CARE_DARK.bgCanvas,
    )
    private val retryHandoffs by lazy { ViewModelProvider(this)[ConversationRetryViewModel::class.java].handoffs }
    private lateinit var drawerView: MarsWorkbenchDrawerView
    private lateinit var pages: List<View>
    private var activeTab: MainTab = MainTab.CHAT
    private var settingsHomeScrollY = 0
    private var prevSettingsSection: MarsSettingsSection? = null
    private var chatGoalDraft: String = ""
    private var lastVoiceActive: Boolean = false
    private var composerVoiceHangupPending = false
    private var voiceTimelineState = VoiceUiState()
    private val themeListener: (MarsPalette) -> Unit = { palette ->
        if (!isDestroyed) applyThemePalette(palette)
    }
    private val abelHostJobCapsuleListener: (AbelHostJobCapsuleState) -> Unit = { state ->
        if (!isDestroyed && ::abelHostJobCapsuleView.isInitialized) {
            abelHostJobCapsuleView.render(state)
        }
    }
    private val abelHostJobUiListener: (AbelHostJobUiState) -> Unit = { state ->
        if (!isDestroyed) {
            val banner = state.bannerMessage
            if (banner.isNullOrBlank()) {
                lastShownAbelHostJobError = null
            } else if (state.bannerIsError && banner != lastShownAbelHostJobError && abelChatHostJobCard != null) {
                lastShownAbelHostJobError = banner
                Toast.makeText(this@MainActivity, banner, Toast.LENGTH_SHORT).show()
            }
            reconcileAbelChatHostJobCardFromUiState(state)
            syncAbelChatHostJobCard()
        }
    }
    private val abelWorkTunnelUiListener: (AbelWorkTunnelUiState) -> Unit = { state ->
        if (!isDestroyed && ::settingsPanel.isInitialized) {
            settingsPanel.applySharedAbelWorkTunnelState(state)
        }
    }
    private val abelChatHostJobListener: (HostJobApprovalCardState) -> Unit = { card ->
        if (!isDestroyed) {
            val current = abelChatHostJobCard
            if (current != null && current.proposalId == card.proposalId) {
                abelChatHostJobCard = card
                if (card.status == HostJobApprovalStatus.PENDING_RECONCILE) {
                    reconcileAbelChatHostJobCardFromUiState(
                        abelWorkTunnelController?.hostJobUiController?.state ?: AbelHostJobUiState(),
                    )
                }
                syncAbelChatHostJobCard()
            }
        }
    }
    private val abelHostPlanListener: (HostPlanProgressUiState) -> Unit = { state ->
        syncAbelHostPlanCard(state)
    }
    private val abelHostPlanCardHost = object : AbelHostPlanCardHost {
        override fun onStartPlan() { abelWorkTunnelController?.retryLocalHostPlan() }
        override fun onCancelPlan() { abelWorkTunnelController?.cancelHostPlan() }
        override fun onApprovePlan(artifact: FrozenPlanArtifact) { abelWorkTunnelController?.decideHostPlan("approve") }
        override fun onDenyPlan(artifact: FrozenPlanArtifact) { abelWorkTunnelController?.decideHostPlan("deny") }
        override fun onRetryWithLocalModel() { ensureAbelWorkTunnelController().retryLocalHostPlan() }
        override fun onStartCleanSession() { ensureAbelWorkTunnelController().startCleanHostPlan() }
        override fun onRetryPlan() { abelWorkTunnelController?.retryLocalHostPlan() }
        override fun onDismissPlan() { abelWorkTunnelController?.dismissHostPlan() }
    }
    private val abelChatHostJobCardHost = object : AbelChatHostJobCardHost {
        override fun onOpenWorkTunnel() {
            openAbelWorkTunnelDialog()
        }

        override fun onDismissNotice() {
            abelChatJobNotice = null
            syncAbelChatHostJobCard()
        }

        override fun onDismissCard(proposalId: String) {
            if (abelChatHostJobCard?.proposalId != proposalId) return
            abelChatHostJobCard = null
            abelChatJobBusy = false
            syncAbelChatHostJobCard()
        }

        override fun onConfirmCard(card: HostJobApprovalCardState) {
            confirmAbelChatHostJob(card)
        }

        override fun onCancelCard(proposalId: String) {
            val controller = abelWorkTunnelController
            if (controller != null) {
                runCatching { controller.chatHostJobCoordinator.cancelProposal(proposalId) }
            }
            if (abelChatHostJobCard?.proposalId == proposalId) {
                abelChatHostJobCard = null
            }
            abelChatJobBusy = false
            syncAbelChatHostJobCard()
        }

        override fun onRefreshExpired(proposalId: String) {
            refreshExpiredAbelChatHostJob(proposalId)
        }

        override fun onReconcilePending(proposalId: String) {
            val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
            controller.hostJobUiController.refreshJobs()
            controller.hostJobUiController.reconcilePendingStart()
            syncAbelChatHostJobCard()
        }

        override fun onIgnorePending(proposalId: String) {
            val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
            controller.hostJobUiController.dismissPendingStart()
            if (abelChatHostJobCard?.proposalId == proposalId) {
                abelChatHostJobCard = null
            }
            abelChatJobBusy = false
            syncAbelChatHostJobCard()
        }

        override fun onOpenJobLog(jobId: String) {
            openAbelHostJobLogDialog(jobId)
        }

        override fun onStopJob(jobId: String) {
            stopAbelHostJobFromChat(jobId)
        }

        override fun onSummarizeJob(card: HostJobApprovalCardState, jobState: AbelJobState?) {
            summarizeAbelHostJobFromCard(card, jobState)
        }

        override fun onProposalExpired(proposalId: String) {
            val current = abelChatHostJobCard
            if (current != null && current.proposalId == proposalId && current.status == HostJobApprovalStatus.PENDING) {
                runCatching { abelWorkTunnelController?.chatHostJobCoordinator?.isProposalExpired(proposalId) }
                abelChatHostJobCard = current.copy(
                    status = HostJobApprovalStatus.EXPIRED,
                    statusMessage = AbelChatHostJobCardCopy.EXPIRED_MESSAGE,
                )
                abelChatJobBusy = false
                syncAbelChatHostJobCard()
            }
        }
    }
    private val abelChatHostAgentCardHost = object : AbelChatHostAgentCardHost {
        override fun onConfirmAgentProposal(proposal: AbelHostAgentProposal) {
            if (isDestroyed || isFinishing || elderUi) return
            val current = abelChatHostAgentCard ?: return
            if (current.proposal.proposalId != proposal.proposalId || current.status != HostAgentCardStatus.PROPOSED) return
            if (EmergencyStopBus.GLOBAL.isKilled()) {
                stopAbelHostAgentPolling()
                abelChatHostAgentCard = current.markFailed(AbelChatHostAgentCopy.ESTOP_BLOCKED_HINT)
                syncAbelChatHostAgentCard()
                return
            }
            val controller = ensureAbelWorkTunnelController()
            abelChatHostAgentCard = current.markStarting()
            syncAbelChatHostAgentCard()
            controller.startHostAgentRun(proposal.toRunRequest(), expectedHostNodeId = proposal.hostNodeId) { result ->
                mainHandler.post {
                    if (isDestroyed || isFinishing) return@post
                    val latest = abelChatHostAgentCard ?: return@post
                    if (latest.proposal.proposalId != proposal.proposalId) return@post
                    result.onSuccess { snapshot ->
                        applyAbelHostAgentSnapshot(latest, snapshot)
                    }.onFailure { err ->
                        stopAbelHostAgentPolling()
                        abelChatHostAgentCard = latest.markFailed(
                            err.message ?: AbelChatHostAgentCopy.GENERIC_FAILED_HINT,
                        )
                    }
                    syncAbelChatHostAgentCard()
                }
            }
        }

        override fun onCancelAgentProposal(proposalId: String) {
            if (abelChatHostAgentCard?.proposal?.proposalId != proposalId) return
            stopAbelHostAgentPolling()
            abelChatHostAgentCard = null
            syncAbelChatHostAgentCard()
        }

        override fun onRefreshAgentRun(runId: String) {
            if (isDestroyed || isFinishing || elderUi) return
            val current = abelChatHostAgentCard ?: return
            if (current.runId != runId) return
            abelChatHostAgentCard = current.withBusy(true)
            syncAbelChatHostAgentCard()
            ensureAbelWorkTunnelController().fetchHostAgentStatus(runId, current.proposal.hostNodeId) { result ->
                mainHandler.post {
                    if (isDestroyed || isFinishing) return@post
                    val latest = abelChatHostAgentCard ?: return@post
                    if (latest.runId != runId) return@post
                    result.onSuccess { snapshot ->
                        applyAbelHostAgentSnapshot(latest, snapshot)
                    }.onFailure { err ->
                        abelChatHostAgentCard = latest.withBusy(false).copy(
                            errorMessage = err.message?.takeIf { it.isNotBlank() } ?: AbelChatHostAgentCopy.GENERIC_FAILED_HINT,
                        )
                    }
                    syncAbelChatHostAgentCard()
                }
            }
        }

        override fun onCancelAgentRun(runId: String) {
            if (isDestroyed || isFinishing || elderUi) return
            val current = abelChatHostAgentCard ?: return
            if (current.runId != runId) return
            stopAbelHostAgentPolling()
            abelChatHostAgentCard = current.withBusy(true)
            syncAbelChatHostAgentCard()
            ensureAbelWorkTunnelController().cancelHostAgentRun(runId, current.proposal.hostNodeId) { result ->
                mainHandler.post {
                    if (isDestroyed || isFinishing) return@post
                    val latest = abelChatHostAgentCard ?: return@post
                    if (latest.runId != runId) return@post
                    result.onSuccess { snapshot ->
                        applyAbelHostAgentSnapshot(latest, snapshot)
                    }.onFailure { err ->
                        abelChatHostAgentCard = latest.withBusy(false).copy(
                            errorMessage = err.message?.takeIf { it.isNotBlank() } ?: AbelChatHostAgentCopy.GENERIC_FAILED_HINT,
                        )
                        if (!latest.isTerminal) scheduleAbelHostAgentPoll(runId)
                    }
                    syncAbelChatHostAgentCard()
                }
            }
        }

        override fun onSummarizeAgentRun(state: AbelChatHostAgentCardState) {
            val snapshot = state.snapshot ?: return
            val prompt = AbelChatHostAgentCopy.summaryPrompt(state.proposal, snapshot)
            val sent = sendAbelHostJobSummaryToChat(prompt)
            if (!sent) {
                Toast.makeText(this@MainActivity, AbelChatHostJobCardCopy.SUMMARY_SEND_FAILED_MESSAGE, Toast.LENGTH_SHORT).show()
            }
        }

        override fun onOpenWorkTunnelForAgent(state: AbelChatHostAgentCardState) {
            openAbelWorkTunnelDialog(initialAgentState = state)
        }

        override fun onDismissAgentCard(proposalId: String) {
            if (abelChatHostAgentCard?.proposal?.proposalId != proposalId) return
            stopAbelHostAgentPolling()
            abelChatHostAgentCard = null
            syncAbelChatHostAgentCard()
        }
    }
    @Volatile private var resumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        horizonTactileAudioEngine = org.mobileagent.v2.app.ui.widget.HorizonTactileAudioEngine(this)
        pendingLocationGoal = savedInstanceState?.getString(KEY_PENDING_LOCATION_GOAL)
        requestingCoarseLocation = savedInstanceState?.getBoolean(KEY_REQUESTING_COARSE_LOCATION) ?: false
        actionBar?.hide()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // Handle system bars and IME insets ourselves so the composer dock clears
            // three-button navigation, gesture bars and foldable taskbars consistently.
            window.setDecorFitsSystemWindows(false)
        }
        themeController = MarsThemeController(this)
        themeController.applyNightOverride()
        themeController.addListener(themeListener)
        mainDialogHost = MainDialogHost(this) { themeController.palette(resources.configuration) }
        control = MarsControlPrefsStore.load(this)
        runtime = TaskRuntime.get(applicationContext)
        variantSessionController = MarsVariantRuntime.sessionController(applicationContext)
        elderUi = runtime.elderCare
        runtime.ensureInitializedAsync()
        val notificationRoute = if (elderUi) null else WorkstationNotificationPublisher.parseRouteFromIntent(intent)
        val interventionRoute = Mode1InterventionNotifier.parseRouteFromIntent(intent)
        activeTab = when {
            elderUi -> MainTab.CHAT
            notificationRoute?.openWorkstationTab == true -> MainTab.WORKSTATION
            interventionRoute.openChatTab -> MainTab.CHAT
            else -> MainTab.resolve(
                savedKey = savedInstanceState?.getString(KEY_ACTIVE_TAB),
                runtimeFallback = runtime.activeTab,
            )
        }
        val manageStartupSplash = savedInstanceState == null && notificationRoute == null &&
            !interventionRoute.openChatTab && activeTab == MainTab.CHAT
        val animateStartupSplash = manageStartupSplash && !elderUi &&
            android.animation.ValueAnimator.areAnimatorsEnabled() &&
            runCatching { Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f }
                .getOrDefault(false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manageStartupSplash) {
            splashScreen.setOnExitAnimationListener { splashView ->
                val reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled() ||
                    runCatching { Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) <= 0f }
                        .getOrDefault(true)
                if (reducedMotion || elderUi) {
                    splashView.remove()
                } else {
                    splashView.animate()
                        .scaleX(0.94f)
                        .scaleY(0.94f)
                        .alpha(0f)
                        .setDuration(200L)
                        .setListener(object : AnimatorListenerAdapter() {
                            private var removed = false
                            private fun removeOnce() {
                                if (removed) return
                                removed = true
                                splashView.remove()
                            }
                            override fun onAnimationEnd(animation: Animator) = removeOnce()
                            override fun onAnimationCancel(animation: Animator) = removeOnce()
                        })
                        .start()
                }
            }
        }
        chatGoalDraft = savedInstanceState?.getString(KEY_CHAT_GOAL_DRAFT) ?: runtime.chatGoalDraft
        savedWorkstationDraft = savedInstanceState?.getString(KEY_WORKSTATION_INPUT_DRAFT)
        savedPriceDraft = savedInstanceState?.getString(KEY_PRICE_COMPARE_DRAFT)
        savedPriceExpanded = savedInstanceState?.takeIf { it.containsKey(KEY_PRICE_COMPARE_EXPANDED) }
            ?.getBoolean(KEY_PRICE_COMPARE_EXPANDED)
        panelData = TaskPanelData(
            activity = this,
            runtime = runtime,
            mainHandler = mainHandler,
            refreshBudget = { settings, snapshot ->
                taskPanels.refreshBudget(settings, snapshot)
                updateModelStatus(settings)
            },
            setKeyStatus = { status -> settingsPanel.setKeyStatus(status) },
        )
        chatSessionUiController = ChatSessionUiController(
            this,
            runtime,
            mainHandler,
            mainDialogHost,
            chatSessionHost,
        )
        memoryHubUiController = MemoryHubUiController(
            this, runtime, mainHandler, mainDialogHost, memoryHubUiHost,
        )
        chatSessionUiController.attachMemoryHubOpener { memoryHubUiController.openMemoryHub() }
        taskDispatchCoordinator = MainTaskDispatchCoordinator(runtime, mainHandler, elapsedClock, taskDispatchHost)
        officeToolsUiController = OfficeToolsUiController(this, runtime, mainHandler, mainDialogHost, officeToolsHost)
        chatComposerController = ChatComposerController(
            this, runtime, mainHandler, retryHandoffsProvider = { retryHandoffs }, host = chatComposerHost,
            hasPairedHostProvider = { abelWorkTunnelController?.hasPairedHostForPlanning() == true },
            onHostPlanRequested = { goal -> ensureAbelWorkTunnelController().startHostPlan(goal) },
            onAbelCodingRequested = ::prepareAbelCodingTask,
        )
        workspacePanel = WorkspacePanelSection(this, themeController, runtime::runIo)
        settingsPanel = SettingsPanelSection(
            activity = this,
            runtime = runtime,
            mainHandler = mainHandler,
            panelData = panelData,
            theme = themeController,
            openSoulArchive = chatSessionUiController::openSoulArchiveDialog,
            openPersonaDocument = { openPersonaDocument.launch(arrayOf("text/plain", "text/markdown")) },
            openOfflineAsrZip = { packId ->
                pendingOfflineAsrPackId = packId
                openOfflineAsrZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            },
            openCamPlusZip = { openCamPlusZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
            requestEnrollmentMicPermission = {
                enrollmentPermissionPending = true
                recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
            },
            openOverlaySettings = ::openOverlaySettings,
            requestNotificationPermission = ::requestNotificationPermission,
            openLocationPermission = ::openLocationPermission,
            openWorkspace = workspacePanel::browse,
            onSandboxHalted = { sandboxSection.showRunStatus("HALTED_USER_KILL") },
            onExperienceChanged = { mode ->
                runtime.changeExperienceMode(mode)
                recreate()
            },
            onCloudConfigChanged = { settings ->
                bindRemoteControls(settings)
                updateModelStatus(settings)
                voicePanel.refreshVoiceSettingsSource()
            },
            authorizeTrustedHostChange = ::authorizeTrustedHostMutation,
            onRequestFullExit = ::confirmFullExit,
            abelWorkTunnelControllerProvider = { ensureAbelWorkTunnelController() },
            onOpenAbelWorkTunnelDialog = ::openAbelWorkTunnelDialog,
            onImportLocalGguf = { openLocalGgufFile.launch(arrayOf("application/octet-stream", "*/*")) },
            onPickNeuralTtsZip = { modelId ->
                pendingNeuralTtsModelId = modelId
                openNeuralTtsZip.launch(
                    arrayOf("application/zip", "application/x-zip-compressed", "application/octet-stream"),
                )
            },
            openManagedPhoneDialog = { managedPhoneUi?.openDialog() },
            onImportVideoAssets = {
                openVideoAssets.launch(
                    Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "*/*"
                        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
                        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                    },
                )
            },
            onCreateVideoFromPrompt = { prompt ->
                showPage(MainTab.CHAT.index)
                val request = "帮我制作短视频：$prompt"
                if (!submitComposerText(request, duringLiveCall = false, attachment = null)) {
                    prefillComposerDraft(request)
                }
            },
        )
        taskPanels = TaskPanels(
            activity = this,
            onStart = ::startCloudTask,
            onStop = ::triggerStop,
            onReset = { mode1RunController.resetEmergencyAndSession() },
            onReplayAsync = panelData::replayLatestL2Async,
            onLoadAuditSessionsAsync = { render ->
                panelData.loadAuditSessionsAsync { result ->
                    render(result)
                    if (!elderUi && activeTab == MainTab.AUDIT) styleLegacyPage(MainTab.AUDIT)
                }
            },
            onLoadAuditStepsAsync = { session, render ->
                panelData.loadAuditStepsAsync(session) { result ->
                    render(result)
                    if (activeTab == MainTab.AUDIT) styleLegacyPage(MainTab.AUDIT)
                }
            },
            initialGoalDraft = chatGoalDraft,
            onGoalDraftChanged = { draft ->
                chatGoalDraft = draft
                runtime.chatGoalDraft = draft
            },
        )
        voicePanel = VoicePanelSection(this, runtime, mainHandler) {
            requestVoiceMicPermissionOrGuide()
        }
        mode1RunController = Mode1RunController(
            activity = this,
            runtime = runtime,
            mainHandler = mainHandler,
            elapsedClock = elapsedClock,
            taskPanels = taskPanels,
            showSandboxPage = { showPage(MainTab.SANDBOX.index) },
            isForeground = { resumed },
            refreshEmergencyStatus = settingsPanel::refreshEmergencyStatus,
            refreshAuditIfVisible = ::refreshAuditIfVisible,
        )
        sandboxSection = SandboxPanelSection(
            activity = this,
            runtime = runtime,
            mainHandler = mainHandler,
            elapsedClock = elapsedClock,
            runController = mode1RunController,
            startLocalApproval = ::startLocalApproval,
            guiRejectionMessage = ::guiRejectionMessage,
        )
        timelineSection = MarsUnifiedTimelineSection(
            activity = this,
            developerModeEnabled = control.developerToolsEnabled,
            elderCare = elderUi,
            interactionLocale = { sessionId -> runtime.interactionLocale(sessionId = sessionId) },
            onPreviewArtifact = { entry ->
                if (!isDestroyed && !runtime.elderCare) {
                    org.mobileagent.v2.app.ui.widget.RemoteArtifactPreviewSheet.show(this, mainDialogHost, entry)
                }
            },
            onAdoptSoulCard = chatSessionUiController::adoptSoulCardAsync,
            onIgnoreSoulCard = chatSessionUiController::ignoreSoulCardAsync,
            onTriggerL2Biometric = { panelData.replayLatestL2Async { msg -> timelineSection.appendLiveEvent(msg) } },
            onPauseOrResumeLiveTask = {
                mode1.activeService?.taskPause?.let { pause ->
                    val state = pause.snapshot
                    when (state.state) {
                        Mode1UserPause.State.RUNNING -> if (!state.delegated) pause.pause()
                        Mode1UserPause.State.PAUSED_BY_USER -> pause.requestResume(state.epoch)
                        Mode1UserPause.State.RESTORING, Mode1UserPause.State.ENDED -> Unit
                    }
                }
            },
            onCancelLiveTask = {
                runtime.cancelActiveForegroundTask().also { requested ->
                    if (requested) {
                        timelineSection.appendLiveEvent("已请求停止当前前台任务")
                    }
                }
            },
            onLoadTaskTrace = panelData::loadAuditStepsAsync,
            onResetEmergency = { mode1RunController.resetEmergencyAndSession() },
            onWebResearchAppLookup = ::openWebResearchInApp,
            onOpenCapability = ::openCapabilityPage,
            onToggleReadAloud = runtime::toggleChatReadAloud,
            onStopReadAloud = runtime::stopChatReadAloud,
            onSaveToWorkspace = { message -> workspacePanel.saveReply(message.messageId, message.content) },
            onApproveProjectPlan = { runId -> runtime.projectExecutionBackend.approvePlan(runId) },
            onCancelProjectPlan = { runId -> runtime.projectExecutionBackend.cancelPlan(runId) },
            onApproveWorkstationL2 = { approvalId -> runtime.projectExecutionBackend.approveL2(approvalId) },
            onRejectWorkstationL2 = { approvalId -> runtime.projectExecutionBackend.rejectL2(approvalId) },
            onConfirmProjectDelivery = { runId -> runtime.projectExecutionBackend.confirmDelivery(runId) },
            onRollbackProjectDelivery = { runId -> runtime.projectExecutionBackend.rollbackDelivery(runId) },
            onExportProjectDelivery = { runId, projectDir ->
                runtime.exportProjectToMarsWorkspace(runId, projectDir, runtime.activeChatSessionId)
            },
            onOpenTool = ::openHorizonTool,
            onAllTools = ::showAllTools,
            onHomeChanged = { home ->
                horizonHomeVisible = home
                refreshReadinessCard()
                if (::mainColumn.isInitialized && mainColumn.isLaidOut && mainColumn.motionEnabled()) {
                    val easing = MarsEasing.EMPHASIZED_DECELERATE
                    val transition = TransitionSet()
                        .setOrdering(TransitionSet.ORDERING_TOGETHER)
                        .addTransition(ChangeBounds().excludeTarget(timelineSection.persistentCanvasHost(), true))
                        .addTransition(Fade().excludeTarget(timelineSection.persistentCanvasHost(), true))
                        .setDuration(MarsMotion.CARD_ENTER_MS)
                        .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2))
                    TransitionManager.beginDelayedTransition(mainColumn, transition)
                }
                if (::topBarView.isInitialized) topBarView.setHomeVisible(home)
                if (::composerView.isInitialized) composerView.setHomeVisible(home)
                applyHorizonChrome()
            },
            onTimelineScrolled = { scrolled ->
                if (::topBarView.isInitialized) topBarView.setTimelineScrolled(scrolled)
            },
            onHorizonChromeChanged = { daypart, voice ->
                horizonDaypart = daypart
                horizonVoiceActive = voice
                applyHorizonChrome()
            },
            onRetryPrompt = ::submitTimelineRetry,
            canSubmitFromTimeline = ::canSubmitConversation,
            onInputGuidanceChanged = ::refreshComposerGuidance,
            onExportOfficeReply = ::showOfficeExportDialog,
            onRewriteOfficeReply = ::showOfficeRewriteDialog,
            onPrefillPrompt = { prompt ->
                insertToolDraft(prompt)
            },
            onRefillUserPrompt = { prompt -> composerView.prefillDraft(prompt, requestFocus = true) },
            onFollowUpSuggestionClicked = { suggestion ->
                if (org.mobileagent.v2.app.chat.FollowUpSuggestionGenerator.isActionSuggestion(suggestion) || !canSubmitConversation()) {
                    composerView.prefillDraft(suggestion, requestFocus = true)
                } else {
                    chatComposerController.submitComposerText(suggestion, duringLiveCall = false, attachment = null, manualComposer = true)
                }
            },
            onAcceptWellnessProposal = { msg, proposal ->
                runtime.acceptWellnessProposal(msg.sessionId, msg.messageId, proposal)
            },
            onTimelineTapDismissKeyboard = ::hideSoftKeyboard,
            onHapticCue = runtime::emitFeedbackCue,
            pinnedWorkstreamsProvider = { memoryHubUiController.pinnedWorkstreamsSnapshot },
            onResumeWorkstream = { state -> memoryHubUiController.continueWorkstream(state) },
            onStopVideoRender = ::triggerStop,
            voiceDuplexArbiter = voiceDuplexArbiter,
        )
        timelineSection.voiceprintStageView()?.apply {
            setMorph(control.voiceprintMorph)
            onToggleMute = {
                voiceOverrides.onUserToggleMute()
                voiceOrchestrator.toggleMute()
            }
            onDismissToTyping = { dismissImmersiveVoiceToTyping() }
            onHangUp = {
                val voiceActive = voiceOrchestrator.currentUiState().isActive
                resetVoiceUiToTyping(clearError = true)
                if (voiceActive) stopComposerVoice()
            }
            onMorphSelected = { morph ->
                MarsControlPrefsStore.setVoiceprintMorph(this@MainActivity, morph)
            }
            onReleaseEmergencyStop = {
                if (emergencyStopBus.isKilled()) {
                    mode1RunController.resetEmergencyAndSession()
                } else {
                    voiceOverrides.clear()
                    immersiveVoiceLatch.onEmergencyReset()
                    refreshImmersiveVoiceStage(voiceTimelineState)
                    refreshTopBarStatus()
                }
            }
        }
        if (animateStartupSplash) rootFrame.alpha = 0f
        setContentView(buildContent(activeTab))
        runtime.addVideoProgressListener(videoProgressListener)
        rootFrame.post { if (!isDestroyed) rootFrame.requestApplyInsets() }
        if (animateStartupSplash) rootFrame.doOnPreDraw { rootFrame.alpha = 1f }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!elderUi && activeTab == MainTab.CHAT && isImmersiveVoiceStageVisible()) {
                    if (resolvedImmersiveVisualState(voiceTimelineState) == VoiceprintVisualState.ESTOP) {
                        return
                    }
                    dismissImmersiveVoiceToTyping()
                    return
                }
                when (BackNavigationStackPolicy.resolve(
                    plusPanelOpen = ::composerView.isInitialized && composerView.isPlusPanelOpen,
                    slashPanelOpen = ::composerView.isInitialized && composerView.isInlineSlashPanelOpen,
                    drawerOpen = ::drawerView.isInitialized && drawerView.isOpen,
                    inSettingsSubsection = activeTab == MainTab.SETTINGS &&
                        ::settingsPanel.isInitialized && settingsPanel.currentSection() != null,
                    activeTabIsChat = activeTab == MainTab.CHAT,
                )) {
                    BackDismissTarget.PLUS_PANEL -> composerView.closePlusPanel()
                    BackDismissTarget.SLASH_PANEL -> composerView.closeInlineSlashPanel()
                    BackDismissTarget.DRAWER -> drawerView.close()
                    BackDismissTarget.SETTINGS_SUBSECTION -> settingsPanel.handleBackPress()
                    BackDismissTarget.NON_CHAT_TAB -> showPage(MainTab.CHAT.index)
                    BackDismissTarget.SYSTEM_BACK -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })
        applyThemePalette(themeController.palette(resources.configuration))
        mode1.activity = this
        if (mode1.runningTask && !emergencyStopBus.isKilled()) {
            mode1.timelineTask?.let { task ->
                timelineSection.startLiveTask(task.id, task.goal, task.targetApp, task.sessionId)
                mode1.currentStep.takeIf { it > 0 }?.let(timelineSection::updateLiveTaskStep)
                mode1.progress?.snapshot()?.let { timelineSection.updateMode1Progress(task.id, it) }
            }
            val pendingLoop = mode1.pendingLoop
            val pendingIntervention = mode1.pendingIntervention
            when {
                pendingIntervention != null -> mode1RunController.renderIntervention(pendingIntervention)
                pendingLoop != null -> mode1RunController.renderLoopPause(pendingLoop)
                else -> {
                    val paused = mode1.activeService?.taskPause?.snapshot?.state == Mode1UserPause.State.PAUSED_BY_USER
                    mode1RunController.setTaskScreenOn(!paused)
                }
            }
        }
        runtime.voiceTaskDispatcher.set(dispatchVoiceTask)
        MarsControlPrefsStore.addListener(controlListener)
        voiceUiToken = voiceOrchestrator.attachUi(
            dispatchUi = { block -> mainHandler.post { if (!isDestroyed) block() } },
            listener = { onVoiceUiStateChanged(voiceOrchestrator.currentUiState()) },
        )
        voiceLevelSubscription = voiceOrchestrator.registerVoiceLevelListener { signal ->
            val nowMs = System.currentTimeMillis()
            val muted = voiceOrchestrator.currentUiState().isMuted
            voiceDuplexArbiter.onSignal(signal, nowMs, muted)
            mainHandler.post {
                if (isDestroyed) return@post
                timelineSection.voiceprintStageView()?.onVoiceLevelSignal(signal)
                if (!elderUi && signal.direction == VoiceLevelDirection.OUTPUT) {
                    mainHandler.removeCallbacks(voiceSpeakHoldRefresh)
                    refreshImmersiveVoiceStage(voiceTimelineState)
                    if (!signal.noPcmTtsActive && !signal.isTerminal && !signal.isBargeIn) {
                        mainHandler.postDelayed(voiceSpeakHoldRefresh, org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath.OUTPUT_HOLD_MS + 25L)
                    }
                }
                if ((elderUi || immersiveVoiceLatch.typingDismissed) && ::composerView.isInitialized) {
                    val resolved = voiceDuplexArbiter.resolve(System.currentTimeMillis(), voiceTimelineState.isMuted)
                    composerView.pushVoiceLevel(resolved.effectiveLevel)
                }
            }
        }
        VoiceprintDebugPreviewBridge.onCreate(this, intent)
        emergencyStopBus.addListener(emergencyListener)
        Mode1AccessibilityService.connectionListeners.add(accessibilityConnectionListener)
        EmergencyStopForegroundService.addRunningListener(overlayStatusListener)
        EmergencyStopForegroundService.addDiagnosticsListener(overlayDiagnosticListener)
        panelData.reloadBudgetSettings()
        settingsPanel.refreshHealth()
        settingsPanel.refreshEmergencyStatus()
        refreshAutonomyBadge()
        refreshTopBarStatus()
        removeVariantListener = variantSessionController.addListener { snapshot ->
            mainHandler.post {
                if (isDestroyed) return@post
                if (::topBarView.isInitialized) topBarView.setVariantSnapshot(snapshot)
                activeVariantSheet?.render(snapshot, themeController.palette(resources.configuration))
            }
        }
        chatSessionUiController.reloadChatTimelineAsync()
        memoryHubUiController.refreshPinnedWorkstreams()
        if (savedInstanceState == null && intent?.getBooleanExtra(EXTRA_TOGGLE_VOICE, false) == true) {
            toggleVoiceFromShortcut()
        }
        if (savedInstanceState == null) consumeEdgeTaskText(intent)
    }

    private fun ensureQuantPage() {
        if (::quantController.isInitialized) return
        quantController = runtime.quantController
        quantPanelView = QuantPanelView(
            activity = this,
            onRunGoldenParity = { quantController.runGoldenParityCheck() },
            onPickLocalMkb = { datasetId ->
                pendingMkbDatasetId = datasetId
                openMkbDocument.launch(arrayOf("application/octet-stream", "*/*"))
            },
            onRunLocalDualParity = { datasetId, symbol, script ->
                quantController.runLocalDualParity(datasetId, symbol, script)
            },
            onRunRhaiSandbox = { datasetId, symbol, script ->
                quantController.runRhaiSandbox(datasetId, symbol, script)
            },
            onEvictCache = { quantController.evictNativeCache() },
            onStartAiTuning = { goal, datasetId, symbol ->
                quantController.startAiTuning(goal, datasetId, symbol)
            },
            onPromoteCandidate = { quantController.promoteReviewedCandidate() },
            onDiscardCandidate = { quantController.discardReviewedCandidate() },
            onRollbackStrategy = { quantController.rollbackToPreviousVersion() },
            onTuningGoalDraftChanged = { quantController.updateTuningGoalDraft(it) },
            onRhaiDraftChanged = { quantController.updateRhaiDraft(it) },
            onLocalDatasetIdDraftChanged = { quantController.updateLocalDatasetIdDraft(it) },
            onLocalSymbolDraftChanged = { quantController.updateLocalSymbolDraft(it) },
            onSelectedTuningDatasetChanged = { quantController.updateSelectedTuningDataset(it) },
        )
        quantPage.addView(quantPanelView.build(), FrameLayout.LayoutParams(-1, -1))
        quantUiToken = quantController.attachUi(
            dispatchUi = { block -> mainHandler.post { if (!isDestroyed) block() } },
            listener = { state ->
                quantPanelView.render(state)
                if (activeTab == MainTab.QUANT) styleLegacyPage(activeTab)
            },
        )
        quantController.initializeStrategyStoreAsync()
    }

    private fun ensureWorkstationPage() {
        if (::workstationController.isInitialized) return
        workstationController = runtime.workstationController
        savedWorkstationDraft?.takeIf { workstationController.state().inputDraft.isEmpty() }
            ?.let(workstationController::updateInputDraft)
        savedWorkstationDraft = null
        workstationPanelView = WorkstationPanelView(
            activity = this,
            dirtyVersionProvider = { workstationController.latestDirtyVersion() },
            snapshotProvider = { lastVer -> workstationController.pollScreenSnapshot(lastVer) },
            onPickBootstrapZip = {
                openBootstrapZip.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
            },
            onStartOrRestartShell = { cols, rows ->
                workstationController.startOrRestartShellAsync(cols, rows)
            },
            onEmergencyStop = { workstationController.triggerEmergencyStop() },
            onOpenNotificationSettings = {
                runCatching {
                    startActivity(WorkstationNotificationGuard.buildAppNotificationSettingsIntent(this))
                }.onFailure {
                    OemCheckupNavigator.launchActionWithFallbackOnAndroid(
                        this,
                        OemCheckupNavigator.appDetailsSpec(packageName),
                    )
                }
            },
            onSendInput = { bytes -> workstationController.sendInputAsync(bytes) },
            onResize = { cols, rows -> workstationController.resizeAsync(cols, rows) },
            onFontSizeChanged = { sp -> workstationController.updateFontSizeSp(sp) },
            onViewportVisibilityChanged = { visible -> workstationController.setViewportVisible(visible) },
            onSubmitDualModeInput = { text -> workstationController.submitDualModeInput(text) },
            onInputModeChanged = { mode -> workstationController.setInputMode(mode) },
            onInputDraftChanged = { draft -> workstationController.updateInputDraft(draft) },
            onReuseShellCommand = { cmd -> workstationController.applyRecentShellCommand(cmd) },
            onToggleRawTerminalInput = { workstationController.toggleRawTerminalInput() },
            onToggleHeaderDetails = { workstationController.toggleHeaderDetails() },
            onToggleTerminalDrawer = { workstationController.toggleTerminalDrawer() },
            onDexRightTabChanged = { tab -> workstationController.setDexRightTab(tab) },
            onApproveL2 = { id -> workstationController.approvePendingL2(id) },
            onRejectL2 = { id -> workstationController.rejectPendingL2(id) },
            onConfirmFinalReview = { runId -> workstationController.confirmFinalReview(runId) },
            onRollbackFinalReview = { runId -> workstationController.rollbackFinalReview(runId) },
            onToggleReadOnlyGroup = { cardId -> workstationController.toggleReadOnlyGroup(cardId) },
            onToggleSkillPanel = { workstationController.toggleSkillPanel() },
            onApproveSkillProposal = { proposalId -> workstationController.approveSkillProposalAsync(proposalId) },
            onRejectSkillProposal = { proposalId -> workstationController.rejectSkillProposalAsync(proposalId) },
            onToggleSkillPinned = { skillId -> workstationController.toggleSkillPinnedAsync(skillId) },
            onToggleSkillLocked = { skillId -> workstationController.toggleSkillLockedAsync(skillId) },
            onRollbackOrRestoreSkill = { skillId -> workstationController.rollbackOrRestoreSkillAsync(skillId) },
        )
        workstationPage.addView(workstationPanelView.build(), FrameLayout.LayoutParams(-1, -1))
        workstationUiToken = workstationController.attachUi(
            dispatchUi = { block -> mainHandler.post { if (!isDestroyed) block() } },
            listener = { state ->
                workstationPanelView.render(state)
                if (activeTab == MainTab.WORKSTATION) styleLegacyPage(activeTab)
            },
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::themeController.isInitialized) themeController.onConfigurationChanged()
        if (::rootFrame.isInitialized) {
            applyResponsiveContentWidth()
            rootFrame.post { applyResponsiveContentWidth() }
            rootFrame.requestApplyInsets()
        }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        managedPhoneUi?.onUserTouch()
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        Mode1AccessibilityService.addBindingListener(accessibilityBindingListener)
        runCatching {
            for (setting in listOf(Settings.Secure.ACCESSIBILITY_ENABLED, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)) {
                contentResolver.registerContentObserver(Settings.Secure.getUriFor(setting), false, accessibilitySettingsObserver)
            }
        }.onFailure { MarsDiagLog.accessibilityLifecycleFailure("SETTINGS_OBSERVER", it.javaClass.simpleName) }
        managedPhoneUi?.onResume()
        if (::rootFrame.isInitialized) rootFrame.requestApplyInsets()
        refreshAccessibilityRecovery()
        refreshTopBarStatus()
        if (runtime.accessibilityConnected() || Settings.canDrawOverlays(this)) {
            EmergencyStopForegroundService.ensureVisible(this)
        }
        mode1RunController.refreshTaskScreenOnFallback()
        if (mode1.runningTask && !emergencyStopBus.isKilled()) {
            val pendingIntervention = mode1.pendingIntervention?.takeIf { !it.decision.isDone }
            val pendingLoop = mode1.pendingLoop?.takeIf { !it.decision.isDone }
            if (pendingIntervention != null) {
                if (!elderUi && ::pages.isInitialized && activeTab != MainTab.CHAT) {
                    showPage(MainTab.CHAT.index)
                }
                mode1RunController.ensurePendingInterventionRendered()
            } else if (pendingLoop != null) {
                mode1RunController.renderLoopPause(pendingLoop)
            }
        }
        settingsPanel.refreshHealth()
        settingsPanel.refreshEmergencyStatus()
        applyControlPreferences(MarsControlPrefsStore.load(this))
        if (activeTab == MainTab.SETTINGS) settingsPanel.refreshAdvanced()
        if (!elderUi && activeTab == MainTab.WORKSTATION) workstationController.refreshStatusAsync()
        bindRemoteControlsFromCacheOrAsync()
        refreshCareHandoff()
        if (elderUi && intent?.getBooleanExtra(ASK_ABOUT_SAFETY, false) == true) {
            intent.removeExtra(ASK_ABOUT_SAFETY)
            showCareConversation()
            composerView.prefillDraft("请帮我核实刚才遇到的情况。", requestFocus = true)
        }
        if (intent?.getBooleanExtra(TEACHING_REVIEW, false) == true) {
            intent.removeExtra(TEACHING_REVIEW)
            if (!elderUi && runtime.guiTeachingRecorder.hasDraft) chatSessionUiController.openGuiTeachingDialog()
        }
        resumeGrantedDictation()
        if (!elderUi && (abelWorkTunnelController != null || pairedHostsFileExists())) {
            val controller = ensureAbelWorkTunnelController()
            AbelHostCapabilityBridge.install(controller.chatHostJobCoordinator)
            controller.hostJobCapsuleController.onAppForegrounded()
            if (::abelHostJobCapsuleView.isInitialized) {
                abelHostJobCapsuleView.render(controller.hostJobCapsuleController.state)
            }
            syncAbelChatHostJobCard()
        }
        val activeAgent = abelChatHostAgentCard
        if (!elderUi && activeAgent?.status == HostAgentCardStatus.RUNNING) {
            activeAgent.runId?.let(::scheduleAbelHostAgentPoll)
        }
        maybeAutoStartCareVoice()
    }

    override fun onPause() {
        resumed = false
        Mode1AccessibilityService.removeBindingListener(accessibilityBindingListener)
        contentResolver.unregisterContentObserver(accessibilitySettingsObserver)
        if (::composerView.isInitialized && composerView.currentState.mode == ComposerMode.TYPING) {
            chatGoalDraft = composerDraft()
            runtime.chatGoalDraft = chatGoalDraft
        }
        if (::settingsPanel.isInitialized) settingsPanel.stopIslandPreview()
        if (elderUi) {
            runtime.pendingCareConfirmation?.cancel()
            runtime.stopCareQuickActionVoice()
        }
        if (mode1.activity === this) runtime.stopChatReadAloud()
        if (!mode1.runningTask && !mode1.firstHopInFlight) mode1RunController.stopLocalRun()
        managedPhoneUi?.onPause()
        super.onPause()
    }

    override fun onStop() {
        careAutoListenAttemptedThisForeground = false
        careAutoListenSuppressedByUser = false
        abelWorkTunnelController?.hostJobCapsuleController?.onAppBackgrounded()
        if (::abelChatHostJobCardView.isInitialized) abelChatHostJobCardView.pauseCountdown()
        stopAbelHostAgentPolling()
        super.onStop()
    }

    private val videoProgressListener: (String, org.mobileagent.v2.app.video.VideoRenderProgress?) -> Unit = { sid, progress ->
        if (!isDestroyed && sid == runtime.activeChatSessionId && ::timelineSection.isInitialized) {
            timelineSection.updateVideoRenderProgress(progress)
        }
    }

    override fun onDestroy() {
        runtime.removeVideoProgressListener(videoProgressListener)
        if (::voicePanel.isInitialized) voicePanel.releaseAudioCaptureLease()
        horizonTactileAudioEngine?.release()
        horizonTactileAudioEngine = null
        careSafety.clear()
        runCatching { pendingCameraFile?.delete() }
        pendingCameraFile = null
        pendingCameraUri = null
        clearThemeCrossfadeOverlay()
        removeVariantListener?.invoke()
        removeVariantListener = null
        activeVariantSheet = null
        if (::timelineSection.isInitialized) timelineSection.setPageVisible(false)
        if (::mainDialogHost.isInitialized) mainDialogHost.dismissAll()
        if (::abelChatHostJobCardView.isInitialized) abelChatHostJobCardView.release()
        if (::abelChatHostAgentCardView.isInitialized) abelChatHostAgentCardView.release()
        if (::abelHostPlanCardView.isInitialized) abelHostPlanCardView.release()
        if (::abelHostJobCapsuleView.isInitialized) abelHostJobCapsuleView.release()
        stopAbelHostAgentPolling()
        abelChatHostJobCard = null
        abelChatHostAgentCard = null
        abelChatJobNotice = null
        abelChatJobBusy = false
        activeAbelWorkTunnelDialog?.dismiss()
        activeAbelWorkTunnelDialog = null
        val tunnelController = abelWorkTunnelController
        abelWorkTunnelController = null
        if (tunnelController != null) {
            AbelHostCapabilityBridge.uninstall(tunnelController.chatHostJobCoordinator)
            tunnelController.hostJobCapsuleController.removeListener(abelHostJobCapsuleListener)
            tunnelController.hostJobUiController.removeListener(abelHostJobUiListener)
            tunnelController.chatHostJobCoordinator.removeListener(abelChatHostJobListener)
            tunnelController.removeHostPlanListener(abelHostPlanListener)
            tunnelController.removeListener(abelWorkTunnelUiListener)
            tunnelController.close()
        }
        if (::themeController.isInitialized) themeController.removeListener(themeListener)
        MarsControlPrefsStore.removeListener(controlListener)
        runtime.voiceTaskDispatcher.compareAndSet(dispatchVoiceTask, null)
        emergencyStopBus.removeListener(emergencyListener)
        Mode1AccessibilityService.connectionListeners.remove(accessibilityConnectionListener)
        EmergencyStopForegroundService.removeRunningListener(overlayStatusListener)
        EmergencyStopForegroundService.removeDiagnosticsListener(overlayDiagnosticListener)
        val ownsMode1Ui = mode1.activity === this
        if (ownsMode1Ui) {
            runtime.stopChatReadAloud()
            mode1.activity = null
            if (!isChangingConfigurations) {
                runtime.releaseAgyAcpChat()
                runtime.releaseEmbeddedNodeIfIdle()
            }
        }
        val preserveRunningTask = isChangingConfigurations && mode1.runningTask && mode1.runThread?.state != Thread.State.NEW
        if (ownsMode1Ui && !preserveRunningTask) {
            val hadRun = mode1.runThread != null
            mode1RunController.stopLocalRun()
            if (hadRun) mode1RunController.finishTaskCapsule(TaskCapsulePhase.Outcome.STOPPED)
        }
        if (::priceCompareController.isInitialized && priceCompareUiToken != 0L) {
            priceCompareController.detachUi(priceCompareUiToken)
            priceCompareUiToken = 0L
        }
        if (::voicePanel.isInitialized && voiceUiToken != 0L) {
            voiceOrchestrator.detachUi(voiceUiToken)
            voiceUiToken = 0L
        }
        voiceLevelSubscription?.close()
        voiceLevelSubscription = null
        mainHandler.removeCallbacks(voiceSpeakHoldRefresh)
        VoiceprintDebugPreviewBridge.onDestroy(this)
        if (::quantController.isInitialized && quantUiToken != 0L) {
            quantController.detachUi(quantUiToken)
            quantUiToken = 0L
        }
        if (::workstationPanelView.isInitialized) {
            workstationPanelView.release()
        }
        if (::workstationController.isInitialized && workstationUiToken != 0L) {
            workstationController.detachUi(workstationUiToken)
            workstationUiToken = 0L
        }
        sandboxSection.cancelScan()
        managedPhoneUi?.close()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val route = if (elderUi) null else WorkstationNotificationPublisher.parseRouteFromIntent(intent)
        if (route?.openWorkstationTab == true && ::pages.isInitialized) {
            showPage(MainTab.WORKSTATION.index)
            WorkstationNotificationPublisher.cancelAlerts(this)
        }
        val interventionRoute = Mode1InterventionNotifier.parseRouteFromIntent(intent)
        if (interventionRoute.openChatTab && ::pages.isInitialized) {
            showPage(MainTab.CHAT.index)
            Mode1InterventionNotifier.cancel(this)
            mode1RunController.ensurePendingInterventionRendered()
        }
        if (intent.getBooleanExtra(EXTRA_TOGGLE_VOICE, false)) {
            showPage(MainTab.CHAT.index)
            toggleVoiceFromShortcut()
        }
        VoiceprintDebugPreviewBridge.onNewIntent(this, intent)
        consumeEdgeTaskText(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_ACTIVE_TAB, activeTab.name)
        outState.putString(KEY_CHAT_GOAL_DRAFT, if (::composerView.isInitialized) composerDraft() else chatGoalDraft)
        outState.putString(KEY_PENDING_LOCATION_GOAL, pendingLocationGoal)
        outState.putBoolean(KEY_REQUESTING_COARSE_LOCATION, requestingCoarseLocation)
        val workstationDraft = if (::workstationController.isInitialized) workstationController.state().inputDraft
            else savedWorkstationDraft
        outState.putString(KEY_WORKSTATION_INPUT_DRAFT, workstationDraft)
        if (::priceCompareController.isInitialized) {
            val pcState = priceCompareController.currentState()
            outState.putString(KEY_PRICE_COMPARE_DRAFT, pcState.queryDraft)
            outState.putBoolean(KEY_PRICE_COMPARE_EXPANDED, pcState.isCardExpanded)
        }
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (::runtime.isInitialized) runtime.onTrimMemory(level)
        val deviceTier = DeviceTierPolicy.fromContext(applicationContext).tier
        when (trimActionFor(deviceTier, level)) {
            TrimAction.NONE -> Unit
            TrimAction.TRIM_UI_CACHES -> trimActivityUiCaches(level, aggressive = false)
            TrimAction.TRIM_AGGRESSIVE -> trimActivityUiCaches(level, aggressive = true)
        }
    }

    private fun trimActivityUiCaches(level: Int, aggressive: Boolean) {
        clearThemeCrossfadeOverlay()
        OfflineLlmLifecycleManager.shared(applicationContext).onTrimMemory(level)
        if (::settingsPanel.isInitialized) settingsPanel.onTrimMemory(aggressive)
        if (::quantController.isInitialized) quantController.onTrimMemory(level)
        if (aggressive) {
            savedPriceDraft = null
            savedPriceExpanded = null
            savedWorkstationDraft = null
            dismissPlusPanelOverlay()
        }
    }

    private fun isThreeButtonNavigationMode(): Boolean =
        runCatching { Settings.Secure.getInt(contentResolver, "navigation_mode", 0) == 0 }.getOrDefault(true)

    private fun resolvedNavBarBottomInset(insets: WindowInsets): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            val reported = insets.systemWindowInsetBottom
            return when {
                isThreeButtonNavigationMode() -> maxOf(reported, dp(48))
                reported > 0 -> reported
                else -> dp(16)
            }
        }
        val tappableBottom = insets.getInsets(WindowInsets.Type.tappableElement()).bottom
        val reported = maxOf(
            insets.getInsets(WindowInsets.Type.navigationBars()).bottom,
            insets.getInsets(WindowInsets.Type.systemBars()).bottom,
        )
        return when {
            // Tappable bottom proves a three-button navigation row or a foldable taskbar.
            tappableBottom > 0 -> maxOf(reported, tappableBottom, dp(48))
            // Gesture navigation reports its real gesture area; do not pad it to 48dp.
            reported > 0 -> reported
            // First frame before insets arrive: fall back to the configured navigation mode.
            isThreeButtonNavigationMode() -> dp(48)
            else -> dp(16)
        }
    }

    private fun applyContentWindowInsets(insets: WindowInsets) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            @Suppress("DEPRECATION")
            val top = insets.systemWindowInsetTop
            @Suppress("DEPRECATION")
            val bottom = insets.systemWindowInsetBottom
            val navBarBottomInset = if (bottom > 0) bottom else if (isThreeButtonNavigationMode()) dp(48) else dp(16)
            val spacing = maxOf(bottom, navBarBottomInset) + dp(8)
            insetBandsDrawable.setInsets(top, bottom)
            if (::rootFrame.isInitialized) {
                @Suppress("DEPRECATION")
                rootFrame.setPadding(insets.systemWindowInsetLeft, top, insets.systemWindowInsetRight, 0)
            }
            if (::mainColumn.isInitialized) {
                mainColumn.setPadding(0, 0, 0, spacing)
            }
            applyResponsiveContentWidth()
            return
        }
        val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val imeBottomInset = if (insets.isVisible(WindowInsets.Type.ime())) {
            insets.getInsets(WindowInsets.Type.ime()).bottom
        } else {
            0
        }
        val navBarBottomInset = resolvedNavBarBottomInset(insets)
        val safeBottomInset = maxOf(imeBottomInset, navBarBottomInset, bars.bottom)
        val composerBottomSpacing = safeBottomInset + dp(8)
        insetBandsDrawable.setInsets(bars.top, safeBottomInset)
        if (::rootFrame.isInitialized) {
            rootFrame.setPadding(bars.left, bars.top, bars.right, 0)
        }
        if (::mainColumn.isInitialized && mainColumn.paddingBottom != composerBottomSpacing) {
            mainColumn.setPadding(0, 0, 0, composerBottomSpacing)
        }
        applyResponsiveContentWidth()
    }

    private fun availableContentWidthPx(): Int {
        if (!::rootFrame.isInitialized) return resources.displayMetrics.widthPixels.coerceAtLeast(1)
        val width = rootFrame.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        return (width - rootFrame.paddingLeft - rootFrame.paddingRight).coerceAtLeast(1)
    }

    private fun applyResponsiveContentWidth() {
        if (!::mainColumn.isInitialized || !::rootFrame.isInitialized) return
        val density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f
        val targetWidth = ResponsiveContentLayoutPolicy.resolveContentColumnWidthPx(
            availableWidthPx = availableContentWidthPx(),
            density = density,
        )
        val params = mainColumn.layoutParams as? FrameLayout.LayoutParams
            ?: FrameLayout.LayoutParams(targetWidth, FrameLayout.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        if (params.width != targetWidth || params.gravity != Gravity.CENTER_HORIZONTAL) {
            params.width = targetWidth
            params.gravity = Gravity.CENTER_HORIZONTAL
            mainColumn.layoutParams = params
        }
    }

    private fun syncHomeRailAnchorGap() {
        if (elderUi || !::timelineSection.isInitialized || !::composerView.isInitialized) return
        val canvas = timelineSection.persistentCanvasHost()
        val canvasLocation = IntArray(2)
        val composerLocation = IntArray(2)
        canvas.getLocationInWindow(canvasLocation)
        composerView.getLocationInWindow(composerLocation)
        val gap = (composerLocation[1] - (canvasLocation[1] + canvas.height)).coerceAtLeast(0)
        timelineSection.setHomeRailAnchorGap(gap)
    }

    private fun buildContent(initialTab: MainTab): View {
        rootFrame = FrameLayout(this).apply {
            background = insetBandsDrawable
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val ime = insets.isVisible(WindowInsets.Type.ime())
                    if (rootImeVisible != ime) {
                        val wasImeVisible = rootImeVisible
                        rootImeVisible = ime
                        if (!elderUi && ::timelineSection.isInitialized) {
                            val imeBottomInset = if (ime) insets.getInsets(WindowInsets.Type.ime()).bottom else 0
                            timelineSection.setImeVisible(ime, imeBottomInset)
                            timelineSection.setHomeCramped(ime || emergencyStopBus.isKilled())
                        }
                        if (wasImeVisible && !ime && ::composerView.isInitialized && composerView.currentState.draft.isEmpty()) {
                            composerView.clearInputFocus()
                        }
                    }
                    if (!imeAnimating) {
                        applyContentWindowInsets(insets)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    val top = insets.systemWindowInsetTop
                    @Suppress("DEPRECATION")
                    val bottom = insets.systemWindowInsetBottom
                    insetBandsDrawable.setInsets(top, bottom)
                    val ime = bottom > dp(120)
                    if (rootImeVisible != ime) {
                        val wasImeVisible = rootImeVisible
                        rootImeVisible = ime
                        if (!elderUi && ::timelineSection.isInitialized) {
                            timelineSection.setImeVisible(ime, if (ime) bottom else 0)
                            timelineSection.setHomeCramped(ime || emergencyStopBus.isKilled())
                        }
                        if (wasImeVisible && !ime && ::composerView.isInitialized && composerView.currentState.draft.isEmpty()) {
                            composerView.clearInputFocus()
                        }
                    }
                    if (!imeAnimating) {
                        applyContentWindowInsets(insets)
                    }
                }
                insets
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                setWindowInsetsAnimationCallback(object : WindowInsetsAnimation.Callback(DISPATCH_MODE_CONTINUE_ON_SUBTREE) {
                    override fun onPrepare(animation: WindowInsetsAnimation) {
                        if ((animation.typeMask and WindowInsets.Type.ime()) != 0) {
                            imeAnimating = true
                        }
                    }

                    override fun onProgress(
                        insets: WindowInsets,
                        runningAnimations: MutableList<WindowInsetsAnimation>,
                    ): WindowInsets {
                        applyContentWindowInsets(insets)
                        return insets
                    }

                    override fun onEnd(animation: WindowInsetsAnimation) {
                        if ((animation.typeMask and WindowInsets.Type.ime()) != 0) {
                            imeAnimating = false
                            val imeVisible = rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
                            if (!imeVisible && ::composerView.isInitialized && composerView.currentState.draft.isEmpty()) {
                                composerView.clearInputFocus()
                            }
                            requestApplyInsets()
                        }
                    }
                })
            }
        }

        mainColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, if (isThreeButtonNavigationMode()) dp(56) else dp(24))
        }

        topBarView = MarsTopBarView(this).apply {
            setHomeVisible(horizonHomeVisible)
            onDrawerClick = {
                drawerView.open()
                chatSessionUiController.refreshDrawerSessionsAsync()
            }
            onStatusCapsuleClick = {
                if (control.developerToolsEnabled) showStatusHealthDialog()
                else showPage(MainTab.SETTINGS.index)
            }
            onVariantBadgeClick = ::showVariantControlSheet
            onNewSessionClick = {
                chatSessionUiController.createInstantNewChatSession()
            }
            onThemeQuickToggle = {
                themeController.toggleLightDark(resources.configuration)
                runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
            }
        }
        mainColumn.addView(topBarView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        managedPhoneUi = ManagedPhoneUiController.attach(this, mainColumn, topBarView, runtime, mainHandler, paletteProvider = { themeController.palette(resources.configuration) })
        if (!elderUi) {
            abelHostJobCapsuleView = AbelHostJobCapsuleView(
                context = this,
                palette = themeController.palette(resources.configuration),
                onPrimaryClick = ::onAbelHostJobCapsulePrimaryClick,
                onDismissClick = ::onAbelHostJobCapsuleDismissClick,
            )
            mainColumn.addView(
                abelHostJobCapsuleView,
                LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = dp(MarsDimens.SCREEN_GUTTER_DP)
                    marginEnd = dp(MarsDimens.SCREEN_GUTTER_DP)
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                },
            )
        }
        if (!elderUi) {
            val returnPill = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                setPadding(dp(14), dp(8), dp(14), dp(8))
                visibility = View.GONE
                setOnClickListener {
                    voiceOverrides.onReturnToVoice()
                    immersiveVoiceLatch.onReturnToVoice()
                    refreshImmersiveVoiceStage(voiceTimelineState)
                    refreshTopBarStatus()
                }
            }
            val leftLabel = TextView(this).apply {
                text = "通话中 · 已静音"
                textSize = 12f
            }
            val rightLabel = TextView(this).apply {
                text = "返回语音 →"
                textSize = 12f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
            }
            returnPill.addView(leftLabel, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            returnPill.addView(rightLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            voiceReturnPill = returnPill
            voiceReturnMainLabel = leftLabel
            voiceReturnActionLabel = rightLabel
            mainColumn.addView(
                returnPill,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    leftMargin = dp(16)
                    rightMargin = dp(16)
                    topMargin = dp(4)
                },
            )
        }
        accessibilityRecoveryBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            minimumHeight = maxOf(dp(MarsDimens.MIN_TOUCH_TARGET_DP), dp(MarsWorkbenchLayout.touchHeightDp(elderUi)))
            setPaddingRelative(
                dp(12),
                dp(AccessibilityRecoveryBarState.ELDER_BANNER_VERTICAL_PADDING_DP),
                dp(2),
                dp(AccessibilityRecoveryBarState.ELDER_BANNER_VERTICAL_PADDING_DP),
            )
            visibility = View.GONE
        }
        accessibilityRecoveryMessage = TextView(this).apply {
            textSize = if (elderUi) 18f else MarsType.TABLE_SP
            gravity = Gravity.CENTER_VERTICAL
            maxLines = if (elderUi) 3 else 2
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            ellipsize = TextUtils.TruncateAt.END
            setLineSpacing(
                if (elderUi) dp(AccessibilityRecoveryBarState.ELDER_BANNER_LINE_SPACING_EXTRA_DP).toFloat() else 0f,
                1.12f,
            )
            setPaddingRelative(0, dp(4), dp(4), dp(4))
            setOnClickListener { openAccessibilityRecoveryAction() }
        }
        accessibilityRecoveryActionButton = TextView(this).apply {
            textSize = if (elderUi) 16f else MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            maxLines = 1
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setOnClickListener { openAccessibilityRecoveryAction() }
        }
        accessibilityRecoveryDismissButton = TextView(this).apply {
            text = "×"
            textSize = 20f
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minWidth = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            contentDescription = "关闭本次无障碍提示"
            setOnClickListener {
                accessibilityRecoveryDismissed = true
                accessibilityRecoveryBar.visibility = View.GONE
                refreshReadinessCard()
            }
        }
        accessibilityRecoveryBar.addView(
            accessibilityRecoveryMessage,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
        accessibilityRecoveryBar.addView(
            accessibilityRecoveryActionButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        accessibilityRecoveryBar.addView(
            accessibilityRecoveryDismissButton,
            LinearLayout.LayoutParams(dp(MarsDimens.MIN_TOUCH_TARGET_DP), dp(MarsDimens.MIN_TOUCH_TARGET_DP)),
        )
        styleAccessibilityRecoveryBar(accessibilityRecoveryBar, themeController.palette(resources.configuration))
        mainColumn.addView(accessibilityRecoveryBar, LinearLayout.LayoutParams(-1, -2).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            bottomMargin = dp(AccessibilityRecoveryBarState.COMPACT_BANNER_BOTTOM_MARGIN_DP)
        })
        readinessCard = org.mobileagent.v2.app.ui.widget.MarsReadinessCardView(this).also { card ->
            card.onOpenModelSettings = { showPage(MainTab.SETTINGS.index); settingsPanel.openModelSetup() }
            card.onOpenAccessibilitySettings = { settingsPanel.openCareSettingsPage(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY) }
            mainColumn.addView(card, LinearLayout.LayoutParams(-1, -2).apply { leftMargin = dp(12); rightMargin = dp(12); bottomMargin = dp(8) })
        }
        val sidePalette = themeController.palette(resources.configuration)
        sideQuestionCapsule = TextView(this).apply {
            text = "顺便问"
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            minHeight = dp(48)
            minWidth = dp(48)
            setPadding(dp(14), 0, dp(14), 0)
            visibility = View.GONE
            setTextColor(sidePalette.inkPrimary)
            background = MarsDrawables.matteCapsule(this@MainActivity, sidePalette.bgSurfaceAlt, sidePalette.borderSubtle)
            setOnClickListener {
                if (hasRunningMainTask() && !elderUi && !EmergencyStopBus.GLOBAL.isKilled()) {
                    openSideConversationPanel()
                } else {
                    refreshSideQuestionCapsule()
                }
            }
        }
        mainColumn.addView(sideQuestionCapsule, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(12)
            rightMargin = dp(12)
            bottomMargin = dp(8)
        })

        // Compact return strip shown only when viewing a secondary drawer tool page
        subPageBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPaddingRelative(dp(8), 0, dp(8), 0)
            minimumHeight = dp(48)
            visibility = View.GONE
        }
        backToTimelineBtn = TextView(this).apply {
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER_VERTICAL
            minHeight = dp(48)
            compoundDrawablePadding = dp(4)
            setPaddingRelative(dp(4), 0, dp(8), 0)
            setOnClickListener {
                if (activeTab == MainTab.SETTINGS && ::settingsPanel.isInitialized && settingsPanel.handleBackPress()) {
                    return@setOnClickListener
                }
                showPage(MainTab.CHAT.index)
            }
        }
        subPageTitle = TextView(this).apply {
            textSize = MarsType.TITLE_SP
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            ellipsize = TextUtils.TruncateAt.END
            isSingleLine = true
            setPaddingRelative(dp(6), 0, dp(6), 0)
        }
        subPageBanner.addView(backToTimelineBtn, LinearLayout.LayoutParams(-2, -2))
        subPageBanner.addView(subPageTitle, LinearLayout.LayoutParams(0, -2, 1f))
        mainColumn.addView(subPageBanner, LinearLayout.LayoutParams(-1, -2))

        val sandbox = sandboxSection.buildSandbox()
        val chatPage = if (elderUi) {
            careHome = ElderCareHomeView(
                this, ::toggleVoiceFromShortcut, ::openCareQuickAction, ::inspectPreviousPage, settingsPanel::openChildSettings,
                { showCareConversation(!careConversationVisible) }, ::triggerStop,
                { mode1RunController.resetEmergencyAndSession() },
            )
            mainColumn.addView(careHome.header, 0)
            mainColumn.addView(careHome.confirmation, LinearLayout.LayoutParams(-1, -2))
            mainColumn.addView(careHome.quickPrompt, LinearLayout.LayoutParams(-1, -2))
            mainColumn.addView(careHome.handoff, LinearLayout.LayoutParams(-1, -2))
            careConversationPage = timelineSection.build()
            FrameLayout(this).apply {
                addView(careConversationPage, FrameLayout.LayoutParams(-1, -1))
                addView(careHome.home, FrameLayout.LayoutParams(-1, -1))
            }
        } else timelineSection.build()
        val settingsPage = ScrollView(this).apply {
            if (!elderUi) {
                addView(settingsPanel.build(voicePanel::buildVoiceSettingsCard))
                settingsPanel.onNavigationChanged = { section ->
                    val previous = prevSettingsSection
                    if (section != null && previous == null) settingsHomeScrollY = scrollY
                    if (section != null) scrollTo(0, 0) else post { scrollTo(0, settingsHomeScrollY) }
                    prevSettingsSection = section
                    if (activeTab == MainTab.SETTINGS) {
                        backToTimelineBtn.text = if (section == null) "返回对话" else "返回设置"
                        subPageTitle.text = section?.title ?: MainTab.SETTINGS.title
                    }
                }
            }
        }
        priceComparePage = FrameLayout(this)
        quantPage = FrameLayout(this)
        workstationPage = FrameLayout(this)
        // Initialize legacy TaskPanels chat views off-screen so existing controller bindings stay non-null.
        taskPanels.chat()
        pages = listOf(
            chatPage,
            if (elderUi) View(this) else taskPanels.auditPage(),
            settingsPage,
            if (elderUi) View(this) else sandbox,
            quantPage,
            workstationPage,
            priceComparePage,
        )
        val pageHost = DrawerSwipePageHost()
        pages.forEach { pageHost.addView(it, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)) }
        mainColumn.addView(pageHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))

        fullAccessBadge = TextView(this).apply {
            text = "远端对话 · 白名单只读免确认（快捷指令需确认）"
            contentDescription = "远端对话白名单只读免确认，快捷指令仍需确认，点按设置"
            textSize = MarsType.BADGE_SP
            gravity = Gravity.CENTER
            minHeight = dp(48)
            setPadding(dp(16), 0, dp(16), 0)
            visibility = View.GONE
            setOnClickListener { settingsPanel.showAuditedNodeConfig() }
        }
        mainColumn.addView(fullAccessBadge, LinearLayout.LayoutParams(-2, -2).apply {
            gravity = Gravity.CENTER_HORIZONTAL
        })
        composerGuidance = TextView(this).apply {
            visibility = View.GONE
            textSize = if (elderUi) 23f else MarsType.BODY_SP
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
            val gutter = dp(MarsDimens.SCREEN_GUTTER_DP)
            setPadding(gutter, dp(6), gutter, dp(6))
        }
        mainColumn.addView(composerGuidance, LinearLayout.LayoutParams(-1, -2))
        if (!elderUi) {
            abelChatHostJobCardView = AbelChatHostJobCardView(
                context = this,
                palette = themeController.palette(resources.configuration),
                host = abelChatHostJobCardHost,
            )
            mainColumn.addView(
                abelChatHostJobCardView,
                LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = dp(MarsDimens.SCREEN_GUTTER_DP)
                    marginEnd = dp(MarsDimens.SCREEN_GUTTER_DP)
                    bottomMargin = dp(6)
                },
            )
            abelChatHostAgentCardView = AbelChatHostAgentCardView(
                context = this,
                palette = themeController.palette(resources.configuration),
                host = abelChatHostAgentCardHost,
            )
            mainColumn.addView(
                abelChatHostAgentCardView,
                LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = dp(MarsDimens.SCREEN_GUTTER_DP)
                    marginEnd = dp(MarsDimens.SCREEN_GUTTER_DP)
                    bottomMargin = dp(6)
                },
            )
            abelHostPlanCardView = AbelHostPlanCardView(
                context = this,
                palette = themeController.palette(resources.configuration),
                host = abelHostPlanCardHost,
            )
            mainColumn.addView(
                abelHostPlanCardView,
                LinearLayout.LayoutParams(-1, -2).apply {
                    marginStart = dp(MarsDimens.SCREEN_GUTTER_DP)
                    marginEnd = dp(MarsDimens.SCREEN_GUTTER_DP)
                    bottomMargin = dp(6)
                },
            )
        }

        // Layer 3: 56dp Gemini Live in-place dual-mode thumb dock
        composerView = MarsDualModeComposerView(this, elderCare = elderUi).apply {
            setHomeVisible(horizonHomeVisible)
            onRemoteContextChanged = ::refreshFullAccessBadge
            if (chatGoalDraft.isNotEmpty()) dispatch(ComposerEvent.DraftChanged(chatGoalDraft))
            onPlusClick = {
                horizonTactileAudioEngine?.emit(
                    org.mobileagent.v2.app.ui.widget.HorizonFeedbackSpec.HorizonCue.PLUS_OPEN,
                    composerView,
                    elderCare = elderUi,
                    micOrTtsActive = voiceOrchestrator.currentUiState().isActive || runtime.isChatDictating,
                )
                showAttachmentPicker()
            }
            onQuickToolClick = ::openHorizonTool
            onQuickToolsRequested = ::plusQuickTools
            onPlusPanelRequested = ::setPlusPanelOverlay
            onDictateClick = ::toggleChatDictationFromComposer
            setAttachment(runtime.chatAttachmentDraft)
            setAttachmentLoading(runtime.pendingChatAttachment != null)
            onAttachmentChanged = {
                runtime.pendingChatAttachment = null
                runtime.chatAttachmentDraft = it
            }
            onSubmitText = sideSubmit@{ text, duringLiveCall, attachment ->
                if (routeSideQuestionIfNeeded(text, duringLiveCall, attachment)) {
                    chatGoalDraft = ""
                    runtime.chatGoalDraft = ""
                    hideSoftKeyboard()
                    return@sideSubmit
                }
                val navigation = if (!duringLiveCall && attachment == null && !runtime.elderCare && activeTab == MainTab.CHAT)
                    HorizonTool.navigation(text) else null
                val applyPlan = isPlanFirstEnabled && !duringLiveCall &&
                    text.isNotBlank() && !text.trimStart().startsWith("/")
                val effectiveText = if (applyPlan) "/plan ${text.trim()}" else text
                if (navigation != null) {
                    chatGoalDraft = ""
                    runtime.chatGoalDraft = ""
                    hideSoftKeyboard()
                    openHorizonTool(navigation)
                } else if (!duringLiveCall && attachment == null && HorizonInteraction.missingSubject(text)) {
                    prefillComposerDraft(text.trimEnd() + " ")
                    showToast("请先补充要处理的内容")
                } else if (chatComposerController.submitComposerText(effectiveText, duringLiveCall, attachment, manualComposer = true)) {
                    if (runtime.isChatDictating) runtime.stopChatReadAloud()
                    if (applyPlan) setPlanFirstEnabled(false)
                    chatGoalDraft = ""
                    runtime.chatGoalDraft = ""
                } else {
                    dispatch(ComposerEvent.DraftChanged(text))
                    if (attachment != null) setAttachment(attachment)
                    chatGoalDraft = text
                    runtime.chatGoalDraft = text
                }
            }
            setThinkingModeLabel(chatComposerController.thinkingModeLabelFor(
                chatComposerController.composerThinkingEffort ?: ReasoningEffort.DEFAULT,
            ))
            setThinkingModeIsDefault(ChatComposerPolicy.isDefaultThinkingMode(chatComposerController.composerThinkingEffort))
            onCycleThinkingMode = ::cycleThinkingModeFromComposer
            onSlashQuickClick = ::showQuickSlashDialog
            onAllToolsClick = ::showAllTools
            onAutonomyBadgeClick = ::showAutonomyQuickSwitchDialog
            onResetAutonomyToDefault = {
                MarsControlPrefsStore.setAutonomyLevel(this@MainActivity, MarsAutonomyLevel.SUPERVISED)
                Toast.makeText(this@MainActivity, "已切回稳健确认模式", Toast.LENGTH_SHORT).show()
            }
            onResetThinkingModeToDefault = ::resetThinkingModeFromComposer
            onSlashQueryChanged = { query ->
                if (query == null) {
                    hideInlineSlashSuggestions()
                } else {
                    val actions = SlashPrefixParser.filterActions(
                        query,
                        quickSlashActions(control.developerToolsEnabled, elderUi),
                    ) { "${it.name} ${it.label}" }
                    showInlineSlashSuggestions(actions.map { action ->
                        action.displayLabel(elderUi) to if (action.locked(elderUi)) null else { ->
                            hideInlineSlashSuggestions()
                            clearStandaloneSlashDraft()
                            runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
                            runQuickSlashAction(action)
                        }
                    })
                }
            }
            onStartVoiceSession = {
                immersiveVoiceLatch.onVoiceStarted()
                when {
                    composerVoiceHangupPending ->
                        dispatch(ComposerEvent.VoiceFailed("正在结束上一通语音，请稍后再试。"))
                    !voicePanel.requestMicAndStartVoiceCall() && emergencyStopBus.isKilled() ->
                        dispatch(ComposerEvent.VoiceFailed("已处于急停状态，请先解除急停"))
                    else -> if (!elderUi) {
                        refreshImmersiveVoiceStage(voiceTimelineState)
                        refreshTopBarStatus()
                    }
                }
            }
            onStopVoiceSession = ::stopComposerVoice
            onMuteChanged = { muted ->
                voiceOverrides.onUserToggleMute()
                if (voiceOrchestrator.currentUiState().isMuted != muted) voiceOrchestrator.toggleMute()
            }
            onEmergencyStopClick = ::triggerStop
            onStopGenerationClick = ::stopActiveTextGeneration
            onFeedbackCue = runtime::emitFeedbackCue
            if (voiceOrchestrator.currentUiState().isActive && !emergencyStopBus.isKilled()) {
                dispatch(ComposerEvent.VoiceConnecting)
            }
        }
        mainColumn.addView(composerView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        if (elderUi) mainColumn.addView(careHome.footer, LinearLayout.LayoutParams(-1, -2))
        rootFrame.addView(mainColumn, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        rootFrame.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyResponsiveContentWidth() }
        rootFrame.post { applyResponsiveContentWidth() }
        if (!elderUi) {
            val syncRailAnchor = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> syncHomeRailAnchorGap() }
            rootFrame.addOnLayoutChangeListener(syncRailAnchor)
            mainColumn.addOnLayoutChangeListener(syncRailAnchor)
            composerView.addOnLayoutChangeListener(syncRailAnchor)
            composerGuidance.addOnLayoutChangeListener(syncRailAnchor)
            fullAccessBadge.addOnLayoutChangeListener(syncRailAnchor)
            timelineSection.persistentCanvasHost().addOnLayoutChangeListener(syncRailAnchor)
            rootFrame.post { syncHomeRailAnchorGap() }
        }

        // Slide-in eye-care navigation drawer
        drawerView = MarsWorkbenchDrawerView(this).apply {
            onSlideOffset = timelineSection::setDrawerSlideOffset
            setControlPreferences(control)
            onSearchSubmit = chatSessionUiController::searchChatHistoryInDrawerAsync
            onCreateSession = chatSessionUiController::promptCreateChatSession
            onSelectSession = { session ->
                runtime.runChatIo {
                    runtime.selectChatSession(session.sessionId)
                    mainHandler.post {
                        if (!isDestroyed) {
                            if (::variantSessionController.isInitialized) {
                                variantSessionController.onNewSession(session.sessionId)
                            }
                            showPage(MainTab.CHAT.index)
                            chatSessionUiController.reloadChatTimelineAsync()
                        }
                    }
                }
            }
            onManageSession = chatSessionUiController::showManageSessionDialog
            onInheritSessionById = chatSessionUiController::promptInheritSessionById
            onOpenSearchHit = { hit ->
                runtime.runChatIo {
                    runtime.selectChatSession(hit.sessionId)
                    mainHandler.post {
                        if (!isDestroyed) {
                            if (::variantSessionController.isInitialized) {
                                variantSessionController.onNewSession(hit.sessionId)
                            }
                            showPage(MainTab.CHAT.index)
                            chatSessionUiController.reloadChatTimelineAsync()
                        }
                    }
                }
            }
            onOpenSoulArchive = chatSessionUiController::openSoulArchiveDialog
            onNavigateTab = { tab -> showPage(tab.index) }
            onOpenEmergencyTools = {
                val emergency = EmergencyPanelView(
                    this@MainActivity,
                    palette = themeController.palette(resources.configuration),
                    requestLocation = { requestCoarseLocation(null) },
                    onImportKnowledgeDb = { openEmergencyKbDb.launch(arrayOf("application/octet-stream", "application/x-sqlite3", "*/*")) },
                )
                activeEmergencyPanelView = WeakReference(emergency)
                panelDialog()
                    .setView(emergency)
                    .setPositiveButton("完成", null)
                    .showThemed(onDismiss = {
                        activeEmergencyPanelView?.get()?.let { if (it === emergency) activeEmergencyPanelView = null }
                        emergency.closeResources()
                    })
            }
            onRequestFullExit = ::confirmFullExit
            onCycleTheme = {
                themeController.cycle()
                runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
                drawerView.setThemeMode(themeController.mode)
            }
            onSelectThemeMode = { mode ->
                themeController.setMode(mode)
                runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
            }
            setThemeMode(themeController.mode)
        }
        rootFrame.addView(drawerView, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))

        showPage(initialTab.index)
        return rootFrame
    }

    private fun bindRemoteControlsFromCacheOrAsync() {
        val generation = ++remoteControlsBindGeneration
        val cached = runtime.config.peekCached()
        if (cached != null) {
            bindRemoteControls(cached)
            return
        }
        runtime.runIo {
            val loaded = runCatching { runtime.config.load() }
                .getOrElse { EncryptedConfigStore.CloudSettings() }
            mainHandler.post {
                if (isDestroyed || generation != remoteControlsBindGeneration) return@post
                bindRemoteControls(loaded)
            }
        }
    }

    private fun bindRemoteControls(settings: EncryptedConfigStore.CloudSettings) {
        if (!::composerView.isInitialized || elderUi) return
        val ready = runtime.remoteAuditedNodeRouteEnabled(settings)
        fullAccessEnabled = ready && runtime.fullAccessActive(settings)
        refreshFullAccessBadge()
        composerView.bindRemoteTemplates(ready) { template ->
            if (!isDestroyed && !runtime.elderCare) {
                runtime.previewRemoteTemplate(template)?.let { message ->
                    android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun refreshFullAccessBadge() {
        if (::fullAccessBadge.isInitialized) {
            val relevant = ::composerView.isInitialized && composerView.remoteContextVisible && !composerView.isPlusPanelOpen
            fullAccessBadge.visibility = if (activeTab == MainTab.CHAT && fullAccessEnabled && !elderUi && relevant) View.VISIBLE else View.GONE
        }
    }

    private fun setPlusPanelOverlay(open: Boolean) {
        if (open) showPlusPanelOverlay() else dismissPlusPanelOverlay()
    }

    private fun removePlusPanelOverlayView() {
        plusPanelAnchorListener?.let { listener ->
            plusPanelOverlay?.removeOnLayoutChangeListener(listener)
            if (::rootFrame.isInitialized) rootFrame.removeOnLayoutChangeListener(listener)
            if (::composerView.isInitialized) composerView.removeOnLayoutChangeListener(listener)
        }
        plusPanelAnchorListener = null
        plusPanelOverlay?.let { overlay ->
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        plusPanelOverlay = null
        plusPanelCard = null
    }

    private fun dismissPlusPanelOverlay() {
        if (plusPanelOverlay == null) return
        removePlusPanelOverlayView()
        if (!isDestroyed && ::timelineSection.isInitialized) timelineSection.setOverlayPanelOpen(false)
        refreshFullAccessBadge()
    }

    private fun showPlusPanelOverlay() {
        if (isDestroyed || isFinishing || !::rootFrame.isInitialized || !::composerView.isInitialized) return
        hideSoftKeyboard()
        removePlusPanelOverlayView()
        val palette = mainDialogHost.palette()
        val insets = rootFrame.rootWindowInsets
        val navBottomInset = when {
            insets != null -> resolvedNavBarBottomInset(insets)
            isThreeButtonNavigationMode() -> dp(48)
            else -> dp(16)
        }
        val composerClearance = if (composerView.isLaidOut && rootFrame.isLaidOut) {
            val composerLoc = IntArray(2)
            val rootLoc = IntArray(2)
            composerView.getLocationInWindow(composerLoc)
            rootFrame.getLocationInWindow(rootLoc)
            ((rootLoc[1] + rootFrame.height - composerLoc[1]).coerceAtLeast(0))
        } else {
            dp(96)
        }
        val panel = HorizonPlusPanel(
            activity = this,
            palette = palette,
            tools = plusQuickTools(),
            meetingRecording = runtime.meetingMinutes.snapshot().isActive,
            thinkingSummary = composerView.thinkingModePanelSummary,
            planFirstEnabled = composerView.isPlanFirstEnabled,
            autonomySummary = composerView.autonomyModePanelSummary,
            navBottomInsetPx = navBottomInset,
            composerClearancePx = composerClearance,
            onAttachment = {
                composerView.setPlusPanelOpen(false)
                composerView.requestAttachmentFromPanel()
            },
            onCycleThinking = { composerView.requestCycleThinkingModeFromPanel() },
            onTogglePlan = { composerView.togglePlanFirstFromPanel() },
            onAutonomy = {
                composerView.setPlusPanelOpen(false)
                composerView.requestAutonomyFromPanel()
            },
            onAllTools = {
                composerView.setPlusPanelOpen(false)
                showAllTools()
            },
            onTool = { tool ->
                composerView.setPlusPanelOpen(false)
                openHorizonTool(tool)
            },
            elderCare = elderUi,
            onHandoff = {
                composerView.setPlusPanelOpen(false)
                memoryHubUiController.openHandoffDialog()
            },
            onClose = { composerView.setPlusPanelOpen(false) },
            onCamera = {
                composerView.setPlusPanelOpen(false)
                launchChatAttachment(ChatAttachmentPicker.CAMERA)
            },
            onPickImage = {
                composerView.setPlusPanelOpen(false)
                launchChatAttachment(ChatAttachmentPicker.IMAGE)
            },
            onPickFile = {
                composerView.setPlusPanelOpen(false)
                launchChatAttachment(ChatAttachmentPicker.FILE)
            },
            modelSummary = if (::settingsPanel.isInitialized) settingsPanel.currentChatModelSummary().first else "未配置模型 · 点此连接",
            modelConfigured = ::settingsPanel.isInitialized && settingsPanel.currentChatModelSummary().second,
            onSwitchModel = {
                composerView.setPlusPanelOpen(false)
                if (::settingsPanel.isInitialized) {
                    settingsPanel.showQuickModelSwitcherDialog {
                        showPage(MainTab.SETTINGS.index)
                        settingsPanel.openModelSetup()
                    }
                }
            },
        )
        val overlay = FrameLayout(this).apply {
            isClickable = true
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setOnClickListener { if (::composerView.isInitialized) composerView.setPlusPanelOpen(false) }
        }
        val contentMargin = ResponsiveContentLayoutPolicy.horizontalMarginPx(
            availableWidthPx = availableContentWidthPx(),
            density = resources.displayMetrics.density.takeIf { it.isFinite() && it > 0f } ?: 1f,
        )
        overlay.addView(panel.view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
        ).apply {
            gravity = Gravity.BOTTOM
            leftMargin = dp(12) + contentMargin
            rightMargin = dp(12) + contentMargin
            bottomMargin = dp(6)
        })
        plusPanelOverlay = overlay
        plusPanelCard = panel
        rootFrame.addView(overlay, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        panel.view.alpha = 1f
        if (overlay.motionEnabled()) {
            panel.view.translationY = dp(14).toFloat()
            panel.view.post {
                if (plusPanelOverlay === overlay) {
                    val easing = MarsEasing.EMPHASIZED_DECELERATE
                    panel.view.animate()
                        .translationY(0f)
                        .setDuration(180L)
                        .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2))
                        .start()
                }
            }
        } else {
            panel.view.translationY = 0f
        }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updatePlusPanelAnchor() }
        plusPanelAnchorListener = listener
        rootFrame.addOnLayoutChangeListener(listener)
        overlay.addOnLayoutChangeListener(listener)
        composerView.addOnLayoutChangeListener(listener)
        overlay.post { updatePlusPanelAnchor() }
        timelineSection.setOverlayPanelOpen(true)
        refreshFullAccessBadge()
    }

    private fun updatePlusPanelAnchor() {
        if (isDestroyed || !::rootFrame.isInitialized || !::composerView.isInitialized) return
        val overlay = plusPanelOverlay as? FrameLayout ?: return
        val panel = plusPanelCard ?: return
        if (overlay.width <= 0 || overlay.height <= 0 || composerView.height <= 0) return
        val composerLoc = IntArray(2)
        val overlayLoc = IntArray(2)
        composerView.getLocationInWindow(composerLoc)
        overlay.getLocationInWindow(overlayLoc)
        val composerTop = (composerLoc[1] - overlayLoc[1]).coerceAtLeast(dp(48))
        val gap = dp(6)
        val bottomMargin = (overlay.height - composerTop + gap).coerceAtLeast(gap)
        val card = panel.view
        val lp = card.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.bottomMargin != bottomMargin) {
            lp.bottomMargin = bottomMargin
            card.layoutParams = lp
        }
        val maxCardHeight = (composerTop - gap - dp(10)).coerceAtLeast(dp(180))
        panel.setMaxCardHeight(maxCardHeight)
    }

    private fun showPage(page: Int) {
        val previousTab = activeTab
        val requested = if (runtime.elderCare) MainTab.CHAT else MainTab.fromIndex(page)
        val resolved = requested.takeIf { it.isAvailable(control) } ?: MainTab.CHAT
        activeTab = resolved
        runtime.activeTab = resolved
        refreshFullAccessBadge()
        if (resolved != MainTab.SANDBOX && !mode1.runningTask) mode1RunController.stopLocalRun()
        when (resolved) {
            MainTab.PRICE_COMPARISON -> ensurePriceComparisonPage()
            MainTab.QUANT -> ensureQuantPage()
            MainTab.WORKSTATION -> ensureWorkstationPage()
            else -> Unit
        }
        pages.forEachIndexed { index, view ->
            if (index == resolved.index) {
                view.animate().cancel()
                if (resolved != previousTab && ::mainColumn.isInitialized && mainColumn.isLaidOut && mainColumn.motionEnabled()) {
                    view.alpha = 0f
                    view.visibility = View.VISIBLE
                    val easing = MarsEasing.EMPHASIZED_DECELERATE
                    view.animate()
                        .alpha(1f)
                        .setDuration(MarsMotion.EDGE_EXPAND_MS)
                        .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2))
                        .start()
                } else {
                    view.alpha = 1f
                    view.visibility = View.VISIBLE
                }
            } else {
                view.animate().cancel()
                view.alpha = 1f
                view.visibility = View.GONE
            }
        }
        val isChat = resolved == MainTab.CHAT
        if (!isChat) runtime.stopChatReadAloud()
        topBarView.visibility = if (isChat && !elderUi) View.VISIBLE else View.GONE
        subPageBanner.visibility = if (isChat) View.GONE else View.VISIBLE
        if (resolved == MainTab.SETTINGS && ::settingsPanel.isInitialized) {
            settingsPanel.resetToHome()
        }
        if (isChat) {
            subPageBanner.contentDescription = null
            backToTimelineBtn.clearHiddenText()
            subPageTitle.clearHiddenText()
        } else {
            backToTimelineBtn.text = "返回对话"
            subPageTitle.text = resolved.title
        }
        if (!elderUi) timelineSection.setPageVisible(isChat)
        drawerView.setActiveTab(resolved)
        if (::workstationPanelView.isInitialized) workstationPanelView.setActive(resolved == MainTab.WORKSTATION)
        if (elderUi) showCareConversation(careConversationVisible)
        styleLegacyPage(resolved)
        applyHorizonChrome()
        refreshTopBarStatus()
        refreshAccessibilityRecovery()
        when (resolved) {
            MainTab.CHAT -> chatSessionUiController.reloadChatTimelineAsync()
            MainTab.SETTINGS -> settingsPanel.refreshAdvanced()
            MainTab.AUDIT -> refreshAuditIfVisible()
            MainTab.WORKSTATION -> {
                WorkstationNotificationPublisher.cancelAlerts(this)
                workstationController.refreshStatusAsync()
            }
            else -> Unit
        }
    }

    private inner class DrawerSwipePageHost : FrameLayout(this@MainActivity) {
        private var downX = 0f
        private var downY = 0f
        private var openedBySwipe = false

        override fun onInterceptTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    openedBySwipe = false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (activeTab == MainTab.CHAT && !elderUi &&
                        ::drawerView.isInitialized && !drawerView.isOpen &&
                        DrawerSwipeGesturePolicy.shouldOpenFromRightSwipe(
                            startX = downX,
                            dx = event.x - downX,
                            dy = event.y - downY,
                            edgeGuardPx = dp(DrawerSwipeGesturePolicy.SYSTEM_BACK_GUARD_DP).toFloat(),
                            maxStartXPx = dp(DrawerSwipeGesturePolicy.OPEN_MAX_START_X_DP).toFloat(),
                            triggerDxPx = dp(DrawerSwipeGesturePolicy.TRIGGER_DX_DP).toFloat(),
                        )
                    ) {
                        openedBySwipe = true
                        drawerView.open()
                        chatSessionUiController.refreshDrawerSessionsAsync()
                        runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
                        return true
                    }
                }
            }
            return openedBySwipe || super.onInterceptTouchEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (!openedBySwipe) return super.onTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                openedBySwipe = false
            }
            return true
        }
    }

    private fun openCapabilityPage(card: MarsCapabilityCard) {
        if (runtime.elderCare) return
        val tab = MainTab.forCapability(card)
        if (tab.isAvailable(control)) {
            showPage(tab.index)
        } else {
            panelDialog().setTitle(card.title)
                .setMessage("此页面需要开启开发者模式。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开启并进入") { _, _ ->
                    if (runtime.elderCare) return@setPositiveButton
                    val next = MarsControlPrefsStore.load(this).copy(developerToolsEnabled = true)
                    MarsControlPrefsStore.save(this, next)
                    applyControlPreferences(next)
                    showPage(tab.index)
                }.showThemed()
        }
    }

    private fun ensurePriceComparisonPage() {
        if (::priceCompareController.isInitialized) return
        priceCompareController = runtime.priceCompareUiController
        val card = PriceCompareCardSection(this, priceCompareController, runtime::priceComparisonEnabled)
        priceCompareCard = card
        priceComparePage.addView(ScrollView(this).apply { addView(card.buildPriceCompareCard()) })
        savedPriceDraft?.takeIf { priceCompareController.currentState().queryDraft.isEmpty() }
            ?.let(priceCompareController::updateQueryDraft)
        savedPriceExpanded?.let(priceCompareController::setCardExpanded)
        priceCompareUiToken = priceCompareController.attachUi(
            dispatchUi = { block -> mainHandler.post { if (!isDestroyed) block() } },
            listener = { state ->
                card.renderPriceCompareState(state)
                if (activeTab == MainTab.PRICE_COMPARISON) styleLegacyPage(activeTab)
                refreshTopBarStatus()
            },
        )
    }

    private fun applyControlPreferences(next: MarsControlConfig) {
        if (control == next) return
        if (control.developerToolsEnabled != next.developerToolsEnabled) mainDialogHost.dismissDeveloperSensitive()
        val stopPriceComparison = control.canUsePriceComparison && !next.canUsePriceComparison
        control = next
        drawerView.setControlPreferences(next)
        timelineSection.updateDeveloperMode(next.developerToolsEnabled)
        timelineSection.voiceprintStageView()?.setMorph(next.voiceprintMorph)
        if (stopPriceComparison) runtime.cancelPriceComparisonIfCreated()
        if (!activeTab.isAvailable(next)) showPage(MainTab.CHAT.index)
        refreshAutonomyBadge()
        refreshTopBarStatus()
    }

    private fun refreshAutonomyBadge() {
        if (!::composerView.isInitialized || isDestroyed) return
        val nowMs = System.currentTimeMillis()
        val effective = control.effectiveAutonomyLevel(nowMs = nowMs, elderCare = runtime.elderCare)
        composerView.setAutonomyModeSummary(effective.labelZh)
        if (elderUi) {
            composerView.setAutonomyBadge(null)
            return
        }
        when (effective) {
            MarsAutonomyLevel.SUPERVISED, MarsAutonomyLevel.AUTO -> composerView.setAutonomyBadge(null)
            MarsAutonomyLevel.FULL_ACCESS -> {
                val mins = MarsAutonomyResolver.remainingMinutes(control.fullAccessExpiresAtMs, nowMs)
                val label = if (mins != null) "⚠ Full · ${mins}m" else "⚠ Full"
                composerView.setAutonomyBadge(label, warningTone = true)
            }
        }
    }

    private fun confirmFullExit() {
        if (isFinishing || isDestroyed) return
        val palette = themeController.palette(resources.configuration)
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPaddingRelative(dp(20), dp(12), dp(20), dp(4))
        }
        val msg = TextView(this).apply {
            text = "将立即停止所有运行中的自动化任务、语音通话、工作站终端、悬浮急停窗及后台通知，并结束应用进程。"
            textSize = 14f
            setTextColor(palette.textSecondary)
        }
        body.addView(msg)
        val disableAccBox = if (Mode1AccessibilityService.current != null) {
            CheckBox(this).apply {
                text = "同时关闭无障碍服务（彻底不驻留后台；下次使用需重新开启）"
                isChecked = false
                setTextColor(palette.textPrimary)
                setPadding(0, dp(10), 0, 0)
            }.also { box -> body.addView(box) }
        } else {
            null
        }
        panelDialog()
            .setTitle("完全退出 Abel？")
            .setView(body)
            .setNegativeButton("取消", null)
            .setPositiveButton("完全退出") { _, _ ->
                val disableAccessibility = disableAccBox?.isChecked == true
                mode1RunController.stopLocalRun()
                runtime.shutdownAllForAppExit(
                    context = this,
                    disableAccessibility = disableAccessibility,
                    finishTask = { finishAndRemoveTask() },
                    terminateProcess = { android.os.Process.killProcess(android.os.Process.myPid()) },
                )
            }
            .showThemed()
    }

    private fun showAutonomyQuickSwitchDialog() {
        if (elderUi) return
        val current = MarsControlPrefsStore.load(this)
        val effective = current.effectiveAutonomyLevel(elderCare = runtime.elderCare)
        val items = buildList {
            add("立即退回稳健确认（默认安全）" to MarsAutonomyLevel.SUPERVISED)
            add("切换自主自动（Auto · 推荐）" to MarsAutonomyLevel.AUTO)
            if (current.developerToolsEnabled) {
                add("开启 / 续期 Full Access（30 分钟）" to MarsAutonomyLevel.FULL_ACCESS)
            }
        }
        panelDialog()
            .setTitle("当前权限：${effective.labelZh}")
            .setThemedItems(items.map { it.first }) { idx ->
                val target = items.getOrNull(idx)?.second ?: return@setThemedItems
                when (target) {
                    MarsAutonomyLevel.SUPERVISED -> {
                        MarsControlPrefsStore.setAutonomyLevel(this, MarsAutonomyLevel.SUPERVISED)
                        Toast.makeText(this, "已退回稳健确认模式", Toast.LENGTH_SHORT).show()
                    }
                    MarsAutonomyLevel.AUTO -> {
                        MarsControlPrefsStore.setAutonomyLevel(this, MarsAutonomyLevel.AUTO)
                        Toast.makeText(this, "⚡ 已切换至自主自动（Auto）模式", Toast.LENGTH_SHORT).show()
                    }
                    MarsAutonomyLevel.FULL_ACCESS -> {
                        MarsControlPrefsStore.setAutonomyLevel(this, MarsAutonomyLevel.FULL_ACCESS, FullAccessDuration.MINUTES_30)
                        Toast.makeText(this, "⚠ 已续期 Full Access（30 分钟）", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .showThemed(developerSensitive = true)
    }

    private fun authorizeTrustedHostMutation(actionTitle: String, onDecision: (Boolean) -> Unit) {
        if (isDestroyed || isFinishing) { onDecision(false); return }
        runCatching {
            val builder = BiometricPrompt.Builder(this).setTitle(actionTitle)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL)
            } else {
                builder.setNegativeButton("取消", mainExecutor) { _, _ -> onDecision(false) }
            }
            builder.build().authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onDecision(!isDestroyed && !isFinishing)
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = onDecision(false)
            })
        }.onFailure { onDecision(false) }
    }

    private fun isDeveloperModeEnabled(): Boolean =
        runCatching { MarsControlPrefsStore.load(applicationContext).developerToolsEnabled }.getOrDefault(false)

    private fun pairedHostsFileExists(): Boolean =
        runCatching { File(filesDir, "abel-tunnel/${PairedHostStore.FILE_NAME}").isFile }.getOrDefault(false)

    private fun ensureAbelWorkTunnelController(): AbelWorkTunnelController {
        abelWorkTunnelController?.let { existing ->
            AbelHostCapabilityBridge.install(existing.chatHostJobCoordinator)
            return existing
        }
        val created = AbelWorkTunnelController.forApp(
            context = applicationContext,
            developerMode = ::isDeveloperModeEnabled,
            dispatch = { block -> mainHandler.post(block) },
        )
        created.addListener(abelWorkTunnelUiListener)
        created.hostJobUiController.addListener(abelHostJobUiListener)
        created.hostJobCapsuleController.addListener(abelHostJobCapsuleListener)
        created.chatHostJobCoordinator.addListener(abelChatHostJobListener)
        created.addHostPlanListener(abelHostPlanListener)
        abelWorkTunnelController = created
        AbelHostCapabilityBridge.install(created.chatHostJobCoordinator)
        if (::settingsPanel.isInitialized) settingsPanel.applySharedAbelWorkTunnelState(created.state)
        if (::abelHostJobCapsuleView.isInitialized) {
            abelHostJobCapsuleView.render(created.hostJobCapsuleController.state)
        }
        if (abelChatHostJobCard?.status == HostJobApprovalStatus.PENDING_RECONCILE) {
            reconcileAbelChatHostJobCardFromUiState(created.hostJobUiController.state)
        }
        syncAbelChatHostJobCard()
        return created
    }

    private fun openAbelWorkTunnelDialog(initialAgentState: AbelChatHostAgentCardState? = null) {
        if (isDestroyed || isFinishing) return
        val controller = ensureAbelWorkTunnelController()
        val palette = themeController.palette(resources.configuration)
        var createdDialog: AbelWorkTunnelDialog? = null
        val backendIntegration = if (::settingsPanel.isInitialized) {
            settingsPanel.buildAbelHostBackendIntegration()
        } else {
            org.mobileagent.v2.app.remote.tunnel.AbelHostBackendIntegration()
        }
        val dialog = AbelWorkTunnelDialog(
            activity = this,
            controller = controller,
            palette = palette,
            developerMode = isDeveloperModeEnabled(),
            onScanRequested = {
                if (!isDestroyed && !isFinishing) {
                    openAbelQrScanner.launch(Intent(this, AbelQrScannerActivity::class.java))
                }
            },
            onDismissed = {
                if (activeAbelWorkTunnelDialog === createdDialog) {
                    activeAbelWorkTunnelDialog = null
                }
            },
            backendIntegration = backendIntegration,
            initialAgentState = initialAgentState,
        )
        createdDialog = dialog
        activeAbelWorkTunnelDialog = dialog
        dialog.show()
    }

    private fun openAbelHostJobLogDialog(jobId: String) {
        if (isDestroyed || isFinishing) return
        val controller = ensureAbelWorkTunnelController()
        val palette = themeController.palette(resources.configuration)
        AbelHostJobLogDialog(this, controller.hostJobUiController, jobId, palette).show()
    }

    private fun onAbelHostJobCapsulePrimaryClick(state: AbelHostJobCapsuleState) {
        if (isDestroyed || isFinishing) return
        val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
        when (state.mode) {
            HostJobCapsuleMode.PENDING_START -> {
                controller.hostJobUiController.refreshJobs()
                controller.hostJobUiController.reconcilePendingStart()
                openAbelWorkTunnelDialog()
            }
            HostJobCapsuleMode.RUNNING -> {
                val jobId = state.primaryJobId
                if (state.activeCount == 1 && jobId != null) {
                    openAbelHostJobLogDialog(jobId)
                } else {
                    openAbelWorkTunnelDialog()
                }
            }
            HostJobCapsuleMode.RECENT_TERMINAL -> {
                val jobId = state.unreadTerminalJobId
                if (jobId != null) {
                    controller.hostJobCapsuleController.markTerminalRead(jobId)
                    openAbelHostJobLogDialog(jobId)
                } else {
                    openAbelWorkTunnelDialog()
                }
            }
            HostJobCapsuleMode.HIDDEN -> Unit
        }
    }

    private fun onAbelHostJobCapsuleDismissClick() {
        abelWorkTunnelController?.hostJobCapsuleController?.dismissTerminalReminder()
    }

    private fun syncAbelChatHostJobCard() {
        if (elderUi || !::abelChatHostJobCardView.isInitialized || isDestroyed) return
        val card = abelChatHostJobCard
        val controller = abelWorkTunnelController
        val uiState = controller?.hostJobUiController?.state ?: AbelHostJobUiState()
        val job = card?.jobId?.let { jobId -> uiState.jobs.firstOrNull { it.jobId == jobId } }
        val visible = card != null && activeTab == MainTab.CHAT && !isImmersiveVoiceStageVisible()
        val notice = abelChatJobNotice?.takeIf {
            activeTab == MainTab.CHAT && !isImmersiveVoiceStageVisible()
        }
        abelChatHostJobCardView.render(
            card = if (visible) card else null,
            job = job,
            uiState = uiState,
            busy = abelChatJobBusy,
            notice = notice,
        )
        syncAbelChatHostAgentCard()
        syncAbelHostPlanCard()
    }

    private fun prepareAbelCodingTask(userText: String, goal: String) {
        val controller = ensureAbelWorkTunnelController()
        val host = controller.state.activeHost ?: run {
            showToast("请先在电脑工作台配对电脑。")
            return
        }
        val prompt = runCatching { validateAgentPrompt(goal) }.getOrElse {
            showToast(it.message ?: "电脑编程需求的格式无效。")
            return
        }
        val proposal = AbelHostAgentProposal(
            proposalId = UUID.randomUUID().toString(),
            hostNodeId = host.hostNodeId,
            backend = AbelHostAgentBackend.ABEL,
            prompt = prompt,
        )
        val originalSession = runtime.activeChatSessionId
        runtime.runIo {
            val sessionId = originalSession ?: runtime.chatSessionId()
            val saved = runtime.chatHistory.appendMessage(sessionId, ChatRole.USER, ChatMessageKind.TEXT, userText)
            if (saved != null) mainHandler.post {
                onTimelineChanged(sessionId)
                presentHostAgentProposalInChat(sessionId, proposal)
            }
        }
    }

    internal fun presentHostAgentProposalInChat(sessionId: String?, proposal: AbelHostAgentProposal) {
        if (isDestroyed || isFinishing || elderUi || EmergencyStopBus.GLOBAL.isKilled()) return
        val status = abelChatHostAgentCard?.status
        if (status == HostAgentCardStatus.STARTING || status == HostAgentCardStatus.RUNNING) {
            showToast("上一个电脑编程任务正在运行。")
            return
        }
        stopAbelHostAgentPolling()
        abelChatHostAgentCard = AbelChatHostAgentCardState.fromProposal(proposal, sessionId)
        if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
        syncAbelChatHostAgentCard()
    }

    private fun applyAbelHostAgentSnapshot(current: AbelChatHostAgentCardState, snapshot: AbelHostAgentRunSnapshot) {
        val next = current.applySnapshot(snapshot)
        abelChatHostAgentCard = next
        if (!next.isTerminal) {
            scheduleAbelHostAgentPoll(snapshot.runId)
            return
        }
        stopAbelHostAgentPolling()
        val sessionId = current.chatSessionId ?: return
        if (current.isTerminal || current.proposal.backend != AbelHostAgentBackend.ABEL) return
        runtime.runIo {
            val saved = runtime.chatHistory.upsertMessage(
                sessionId = sessionId,
                role = ChatRole.ASSISTANT,
                kind = ChatMessageKind.TEXT,
                content = AbelChatHostAgentCopy.nativeResult(snapshot),
                messageId = "abel-work-${current.proposal.proposalId}",
            )
            if (saved != null) mainHandler.post { onTimelineChanged(sessionId) }
        }
    }

    private fun syncAbelChatHostAgentCard() {
        if (elderUi || !::abelChatHostAgentCardView.isInitialized || isDestroyed) return
        val state = abelChatHostAgentCard
        val visible = state != null && activeTab == MainTab.CHAT && !isImmersiveVoiceStageVisible()
        abelChatHostAgentCardView.render(if (visible) state else null)
    }

    private fun scheduleAbelHostAgentPoll(runId: String) {
        stopAbelHostAgentPolling()
        val runnable = object : Runnable {
            override fun run() {
                if (isDestroyed || isFinishing || elderUi) return
                val current = abelChatHostAgentCard ?: return
                if (current.runId != runId || current.status != HostAgentCardStatus.RUNNING) return
                if (EmergencyStopBus.GLOBAL.isKilled()) {
                    abelChatHostAgentCard = current.markFailed(AbelChatHostAgentCopy.ESTOP_BLOCKED_HINT)
                    syncAbelChatHostAgentCard()
                    return
                }
                ensureAbelWorkTunnelController().fetchHostAgentStatus(runId, current.proposal.hostNodeId) { result ->
                    mainHandler.post {
                        if (isDestroyed || isFinishing) return@post
                        val latest = abelChatHostAgentCard ?: return@post
                        if (latest.runId != runId || latest.status != HostAgentCardStatus.RUNNING) return@post
                        result.onSuccess { snapshot ->
                            applyAbelHostAgentSnapshot(latest, snapshot)
                            syncAbelChatHostAgentCard()
                        }.onFailure {
                            scheduleAbelHostAgentPoll(runId)
                        }
                    }
                }
            }
        }
        abelHostAgentPollRunnable = runnable
        mainHandler.postDelayed(runnable, 3_000L)
    }

    private fun stopAbelHostAgentPolling() {
        abelHostAgentPollRunnable?.let { mainHandler.removeCallbacks(it) }
        abelHostAgentPollRunnable = null
    }

    private fun syncAbelHostPlanCard(
        state: HostPlanProgressUiState? = abelWorkTunnelController?.hostPlanState,
    ) {
        if (elderUi || !::abelHostPlanCardView.isInitialized || isDestroyed) return
        val controller = abelWorkTunnelController
        val visible = state != null && controller?.hostPlanVisible == true &&
            activeTab == MainTab.CHAT && !isImmersiveVoiceStageVisible()
        abelHostPlanCardView.render(if (visible) state else null)
    }

    private fun setAbelChatHostJobCard(next: HostJobApprovalCardState?) {
        abelChatHostJobCard = next
        if (next?.status == HostJobApprovalStatus.PENDING_RECONCILE) {
            reconcileAbelChatHostJobCardFromUiState(
                abelWorkTunnelController?.hostJobUiController?.state ?: AbelHostJobUiState(),
            )
        }
        syncAbelChatHostJobCard()
    }

    private fun reconcileAbelChatHostJobCardFromUiState(state: AbelHostJobUiState) {
        val card = abelChatHostJobCard ?: return
        if (card.status != HostJobApprovalStatus.PENDING_RECONCILE) return
        val key = card.clientJobKey ?: return
        val recovered = state.jobs.firstOrNull { it.clientJobKey == key }
        if (recovered != null) {
            abelChatHostJobCard = card.copy(
                status = HostJobApprovalStatus.STARTED,
                jobId = recovered.jobId,
                statusMessage = null,
            )
            abelChatJobBusy = false
            return
        }
        if (!state.isReconcilingPending && state.pendingStart == null) {
            abelChatHostJobCard = card.copy(
                status = HostJobApprovalStatus.FAILED,
                statusMessage = state.bannerMessage?.takeIf { it.isNotBlank() } ?: AbelHostJobCopy.NOT_CREATED_MESSAGE,
            )
            abelChatJobBusy = false
        }
    }

    private fun prepareAbelHostJobFromChat(label: String, argv: List<String>, cwd: String, maxRuntimeSec: Int) {
        if (isDestroyed || isFinishing) return
        if (abelChatJobNotice != null) {
            abelChatJobNotice = null
            syncAbelChatHostJobCard()
        }
        if (abelChatJobBusy) {
            Toast.makeText(this, "正在准备上一个电脑任务，请稍候再试", Toast.LENGTH_SHORT).show()
            return
        }
        val controller = ensureAbelWorkTunnelController()
        abelChatJobBusy = true
        syncAbelChatHostJobCard()
        runtime.runIo {
            val result = runCatching {
                controller.chatHostJobCoordinator.prepareProposal(label, argv, cwd, maxRuntimeSec)
            }.getOrNull()
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                abelChatJobBusy = false
                if (result != null) {
                    setAbelChatHostJobCard(result)
                    if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
                } else {
                    Toast.makeText(this, "暂时无法准备电脑任务，请稍后再试", Toast.LENGTH_SHORT).show()
                    syncAbelChatHostJobCard()
                }
            }
        }
    }

    private fun confirmAbelChatHostJob(card: HostJobApprovalCardState) {
        if (isDestroyed || isFinishing || abelChatJobBusy) return
        if (card.status != HostJobApprovalStatus.PENDING) return
        val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
        val highRisk = card.riskTier == HostJobRiskTier.HIGH_RISK
        abelChatJobBusy = true
        syncAbelChatHostJobCard()
        if (!highRisk) {
            submitAbelChatHostJobConfirm(controller, card, highRiskVerified = false)
            return
        }
        authorizeTrustedHostMutation("确认高危电脑任务") { verified ->
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                if (!verified) {
                    abelChatJobBusy = false
                    syncAbelChatHostJobCard()
                    Toast.makeText(this, "未通过身份验证，高危任务未启动", Toast.LENGTH_SHORT).show()
                    return@post
                }
                submitAbelChatHostJobConfirm(controller, card, highRiskVerified = true)
            }
        }
    }

    private fun submitAbelChatHostJobConfirm(
        controller: AbelWorkTunnelController,
        card: HostJobApprovalCardState,
        highRiskVerified: Boolean,
    ) {
        val proposalId = card.proposalId
        runtime.runIo {
            val result = runCatching {
                controller.chatHostJobCoordinator.confirmProposal(proposalId, highRiskVerified)
            }.getOrNull()
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                abelChatJobBusy = false
                if (result != null) {
                    if (abelChatHostJobCard?.proposalId == proposalId) {
                        setAbelChatHostJobCard(result)
                    } else {
                        syncAbelChatHostJobCard()
                    }
                } else {
                    Toast.makeText(this, "电脑任务未能启动，请稍后再试", Toast.LENGTH_SHORT).show()
                    syncAbelChatHostJobCard()
                }
            }
        }
    }

    private fun refreshExpiredAbelChatHostJob(proposalId: String) {
        if (isDestroyed || isFinishing || abelChatJobBusy) return
        val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
        abelChatJobBusy = true
        syncAbelChatHostJobCard()
        runtime.runIo {
            val result = runCatching {
                controller.chatHostJobCoordinator.refreshExpiredProposal(proposalId)
            }.getOrNull()
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                abelChatJobBusy = false
                if (result != null) {
                    if (abelChatHostJobCard?.proposalId == proposalId) {
                        setAbelChatHostJobCard(result)
                    } else {
                        syncAbelChatHostJobCard()
                    }
                } else {
                    Toast.makeText(this, "暂时无法重新检查，请稍后再试", Toast.LENGTH_SHORT).show()
                    syncAbelChatHostJobCard()
                }
            }
        }
    }

    private fun stopAbelHostJobFromChat(jobId: String) {
        if (isDestroyed || isFinishing) return
        val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
        val accepted = runCatching { controller.hostJobUiController.cancelJob(jobId) }.getOrDefault(false)
        if (!accepted) {
            Toast.makeText(this, AbelChatHostJobCardCopy.STOP_REQUEST_FAILED_MESSAGE, Toast.LENGTH_SHORT).show()
        }
        syncAbelChatHostJobCard()
    }

    private fun summarizeAbelHostJobFromCard(card: HostJobApprovalCardState, jobState: AbelJobState?) {
        if (isDestroyed || isFinishing || abelChatJobBusy) return
        val controller = abelWorkTunnelController ?: ensureAbelWorkTunnelController()
        val hostNodeId = card.hostNodeId
        val jobId = card.jobId
        if (hostNodeId.isBlank() || jobId.isNullOrBlank()) {
            Toast.makeText(this, AbelChatHostJobCardCopy.SUMMARY_FETCH_FAILED_MESSAGE, Toast.LENGTH_SHORT).show()
            return
        }
        val proposalId = card.proposalId
        abelChatJobBusy = true
        syncAbelChatHostJobCard()
        runtime.runIo {
            val tail = runCatching {
                controller.chatHostJobCoordinator.fetchTailSummaryForChat(
                    hostNodeId,
                    jobId,
                    AbelChatHostJobCardCopy.SUMMARY_MAX_BYTES,
                )
            }.getOrNull()
            mainHandler.post {
                if (isDestroyed || isFinishing) return@post
                abelChatJobBusy = false
                val currentCard = abelChatHostJobCard
                if (currentCard?.proposalId != proposalId) return@post
                if (tail == null) {
                    Toast.makeText(
                        this,
                        AbelChatHostJobCardCopy.SUMMARY_FETCH_FAILED_MESSAGE,
                        Toast.LENGTH_SHORT,
                    ).show()
                    syncAbelChatHostJobCard()
                    return@post
                }
                val job = abelWorkTunnelController?.hostJobUiController?.state?.jobs
                    ?.firstOrNull { it.jobId == jobId }
                val title = AbelHostJobCopy.jobTitle(job?.label ?: currentCard.label)
                val stateLabel = AbelHostJobCopy.stateLabel(jobState ?: job?.state ?: AbelJobState.SUCCEEDED)
                val prompt = AbelChatHostJobCardCopy.summaryPrompt(title, stateLabel, tail)
                val sent = sendAbelHostJobSummaryToChat(prompt)
                if (!sent) {
                    Toast.makeText(
                        this,
                        AbelChatHostJobCardCopy.SUMMARY_SEND_FAILED_MESSAGE,
                        Toast.LENGTH_SHORT,
                    ).show()
                }
                syncAbelChatHostJobCard()
            }
        }
    }

    private fun sendAbelHostJobSummaryToChat(prompt: String): Boolean {
        if (isDestroyed || isFinishing || runtime.elderCare) return false
        if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
        return chatComposerController.submitComposerText(
            prompt,
            duringLiveCall = false,
            attachment = null,
            manualComposer = true,
        )
    }

    private fun styleLegacyPage(page: MainTab) {
        if (page == MainTab.CHAT || page == MainTab.SETTINGS) return
        val palette = themeController.palette(resources.configuration)
        val view = pages[page.index]
        val selfStyled = page == MainTab.WORKSTATION || page == MainTab.QUANT || page == MainTab.PRICE_COMPARISON
        if (!selfStyled) MarsLegacyPanelStyler.apply(view, palette)
        view.setBackgroundColor(palette.bgCanvas)
        when (page) {
            MainTab.WORKSTATION -> if (::workstationPanelView.isInitialized) {
                workstationPanelView.applyPalette(palette)
            }
            MainTab.QUANT -> if (::quantPanelView.isInitialized) {
                quantPanelView.applyPalette(palette)
            }
            MainTab.PRICE_COMPARISON -> priceCompareCard?.applyPalette(palette)
            else -> Unit
        }
    }

    private fun clearThemeCrossfadeOverlay() {
        val overlay = themeCrossfadeOverlay
        themeCrossfadeOverlay = null
        if (overlay != null) {
            overlay.animate().cancel()
            overlay.setImageDrawable(null)
            if (::rootFrame.isInitialized) rootFrame.removeView(overlay)
        }
        themeCrossfadeBitmap?.let { bmp ->
            if (!bmp.isRecycled) bmp.recycle()
        }
        themeCrossfadeBitmap = null
    }

    private fun captureThemeCrossfadeSnapshot(): android.graphics.Bitmap? {
        if (!::rootFrame.isInitialized || !rootFrame.isLaidOut || rootFrame.width <= 0 || rootFrame.height <= 0) return null
        if (!rootFrame.motionEnabled()) return null
        clearThemeCrossfadeOverlay()
        val w = (rootFrame.width / 2).coerceAtLeast(1)
        val h = (rootFrame.height / 2).coerceAtLeast(1)
        return runCatching {
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.RGB_565)
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(0.5f, 0.5f)
            rootFrame.draw(canvas)
            bmp
        }.getOrNull()
    }

    private fun applyThemePalette(palette: MarsPalette) {
        val previousDark = lastAppliedDark
        lastAppliedDark = palette.isDark
        val snapshot = if (previousDark != null && previousDark != palette.isDark) {
            captureThemeCrossfadeSnapshot()
        } else null
        appliedChromeState = null
        insetBandsDrawable.setColors(palette.bgCanvas, palette.bgCanvas)
        if (::mainColumn.isInitialized) mainColumn.setBackgroundColor(palette.bgCanvas)
        if (::topBarView.isInitialized) topBarView.applyPalette(palette)
        managedPhoneUi?.applyPalette(palette)
        activeVariantSheet?.applyPalette(palette)
        if (::careHome.isInitialized) careHome.applyPalette(palette)
        if (::subPageBanner.isInitialized) {
            subPageBanner.setBackgroundColor(palette.bgSurface)
            subPageTitle.setTextColor(palette.textPrimary)
            backToTimelineBtn.setTextColor(palette.textPrimary)
            backToTimelineBtn.setCompoundDrawablesRelative(marsIcon(R.drawable.horizon_back, palette.textPrimary, 18), null, null, null)
        }
        if (::accessibilityRecoveryBar.isInitialized) {
            styleAccessibilityRecoveryBar(accessibilityRecoveryBar, palette)
        }
        if (::timelineSection.isInitialized) timelineSection.applyPalette(palette)
        taskPanels.applyInterventionPalette(palette)
        if (::composerView.isInitialized) composerView.applyPalette(palette)
        if (::fullAccessBadge.isInitialized) {
            fullAccessBadge.background = MarsDrawables.badge(this, palette, MarsSemantic.SUCCESS)
            fullAccessBadge.setTextColor(palette.inkSuccess)
        }
        if (::composerGuidance.isInitialized) {
            composerGuidance.setTextColor(palette.textPrimary)
            composerGuidance.setBackgroundColor(palette.bgSurfaceAlt)
        }
        if (::abelHostJobCapsuleView.isInitialized) abelHostJobCapsuleView.applyPalette(palette)
        if (::abelChatHostJobCardView.isInitialized) abelChatHostJobCardView.applyPalette(palette)
        if (::abelChatHostAgentCardView.isInitialized) abelChatHostAgentCardView.applyPalette(palette)
        if (::abelHostPlanCardView.isInitialized) abelHostPlanCardView.applyPalette(palette)
        voiceReturnPill?.let { pill ->
            val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = !pill.motionEnabled(), elderCare = false)
            pill.background = MarsDrawables.matteCapsule(this, matte.surfaceColor, matte.borderColor, matte.strokeWidthDp)
            voiceReturnMainLabel?.setTextColor(palette.textPrimary)
            voiceReturnActionLabel?.setTextColor(palette.textPrimary)
        }
        if (::drawerView.isInitialized) {
            drawerView.applyPalette(palette)
            drawerView.setThemeMode(themeController.mode)
        }
        if (::settingsPanel.isInitialized) settingsPanel.applyPalette(palette)
        if (::voicePanel.isInitialized) voicePanel.applyPalette(palette)
        if (::pages.isInitialized) styleLegacyPage(activeTab)
        mainDialogHost.applyPalette(palette)
        EmergencyStopCapsule.applyPalette(palette)
        applyHorizonChrome(palette, force = true)
        applySystemBarTheme(palette)
        if (snapshot != null && ::rootFrame.isInitialized) {
            val overlay = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_XY
                setImageBitmap(snapshot)
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            themeCrossfadeBitmap = snapshot
            themeCrossfadeOverlay = overlay
            rootFrame.addView(
                overlay,
                FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
            )
            val easing = MarsEasing.STANDARD
            overlay.animate()
                .alpha(0f)
                .setDuration(MarsMotion.THEME_CROSSFADE_MS)
                .setInterpolator(PathInterpolator(easing.x1, easing.y1, easing.x2, easing.y2))
                .withEndAction {
                    if (!isDestroyed) clearThemeCrossfadeOverlay()
                }
                .start()
        }
    }

    private fun styleAccessibilityRecoveryBar(bar: LinearLayout, chromePalette: MarsPalette) {
        val matte = org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy.resolve(chromePalette, elderCare = elderUi)
        val surface = org.mobileagent.v2.app.ui.theme.MarsColorMath.withAlpha(chromePalette.bgSurface, 255)
        bar.background = MarsDrawables.roundedRect(this, surface, matte.borderColor, radiusDp = 12)
        if (::accessibilityRecoveryMessage.isInitialized) {
            accessibilityRecoveryMessage.setTextColor(chromePalette.inkWarning)
        }
        if (::accessibilityRecoveryActionButton.isInitialized) {
            val actionFill = org.mobileagent.v2.app.ui.theme.MarsColorMath.withAlpha(chromePalette.bgSurfaceAlt, 255)
            accessibilityRecoveryActionButton.setTextColor(chromePalette.inkWarning)
            accessibilityRecoveryActionButton.background = MarsDrawables.roundedRect(
                this, actionFill, matte.borderColor, radiusDp = 10,
            )
        }
        if (::accessibilityRecoveryDismissButton.isInitialized) {
            accessibilityRecoveryDismissButton.setTextColor(chromePalette.textSecondary)
        }
    }

    private fun openAccessibilityRecoveryAction() {
        when (accessibilityRecoveryAction) {
            AccessibilityRecoveryBarState.RecoveryAction.BATTERY_KEEP_ALIVE ->
                settingsPanel.openBatteryKeepAliveSettings()
            AccessibilityRecoveryBarState.RecoveryAction.ACCESSIBILITY_SETTINGS ->
                settingsPanel.openCareSettingsPage(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY)
        }
    }

    private fun effectiveChromeState(base: MarsPalette = themeController.palette(resources.configuration)): HorizonChromeState =
        HorizonChromePolicy.resolveChrome(
            base = base,
            homeVisible = horizonHomeVisible && activeTab == MainTab.CHAT,
            daypart = horizonDaypart,
            voiceActive = if (!elderUi) false else horizonVoiceActive,
            elderCare = elderUi,
        )

    private fun applyHorizonChrome(
        base: MarsPalette = themeController.palette(resources.configuration),
        force: Boolean = false,
    ) {
        val chrome = effectiveChromeState(base)
        if (!force && appliedChromeState == chrome) return
        appliedChromeState = chrome
        if (::topBarView.isInitialized) topBarView.applyPalette(chrome.topPalette)
        if (::accessibilityRecoveryBar.isInitialized) {
            styleAccessibilityRecoveryBar(accessibilityRecoveryBar, chrome.topPalette)
        }
        if (::composerView.isInitialized) {
            composerView.applyPalette(chrome.bottomPalette)
            composerView.applyChromeCanvas(chrome.bottomPalette.bgCanvas)
        }
        refreshReadinessCard()
        applySystemBarTheme(base)
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarTheme(palette: MarsPalette) {
        val chrome = effectiveChromeState(palette)
        insetBandsDrawable.setColors(chrome.topPalette.bgCanvas, chrome.bottomPalette.bgCanvas)
        window.statusBarColor = chrome.topPalette.bgCanvas
        window.navigationBarColor = chrome.bottomPalette.bgCanvas
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or
                WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            var appearance = 0
            if (!chrome.topPalette.isDark) appearance = appearance or WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            if (!chrome.bottomPalette.isDark) appearance = appearance or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            window.insetsController?.setSystemBarsAppearance(appearance, mask)
        } else {
            val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            var flags = window.decorView.systemUiVisibility and mask.inv()
            if (!chrome.topPalette.isDark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            if (!chrome.bottomPalette.isDark) flags = flags or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            window.decorView.systemUiVisibility = flags
        }
    }

    private fun updateModelStatus(settings: EncryptedConfigStore.CloudSettings) {
        modelConfigured = !settings.apiKey.isNullOrBlank() && settings.primaryModel.isNotBlank()
        refreshReadinessCard()
        chatComposerController.syncThinkingModeFromSettings(settings)
        refreshTopBarStatus()
    }

    private fun refreshReadinessCard() {
        val recoveryVisible = ::accessibilityRecoveryBar.isInitialized && accessibilityRecoveryBar.visibility == View.VISIBLE
        readinessCard?.refresh(
            modelConfigured,
            runtime.accessibilityConnected() || recoveryVisible,
            elderUi,
            activeTab == MainTab.CHAT && horizonHomeVisible,
            themeController.palette(resources.configuration),
        )
        refreshSideQuestionCapsule()
    }

    internal fun refreshTopBarStatus() {
        if (isDestroyed || !::topBarView.isInitialized) return
        val inputs = TopBarStatusInputs(
            emergencyKilled = emergencyStopBus.isKilled(),
            backgroundResearchCount = runtime.activeWebResearchCount(),
            priceCompareRunning = runtime.isPriceComparisonRunning(),
            voiceActive = voiceOrchestrator.currentUiState().isActive,
            foregroundTaskRunning = mode1.runningTask || mode1.firstHopInFlight,
            modelConfigured = modelConfigured,
            assistantGenerating = runtime.isAssistantGenerating(),
            activeSubagentCount = runtime.subagentCoordinator.activeCount(),
        )
        val stop = MarsWorkbenchStateModel.emergencyStopControls(inputs)
        topBarView.setStatus(MarsWorkbenchStateModel.resolveEngineStatus(inputs))
        if (::careHome.isInitialized) careHome.renderEmergency(inputs.emergencyKilled)
        if (::composerView.isInitialized) {
            val sid = runtime.activeChatSessionId
            val streaming = sid != null &&
                (runtime.assistantProgress(sid).any { it.isStreaming } || runtime.isAssistantGenerating())
            composerView.setAtmosphericGlowActive(streaming, voiceOrchestrator.currentUiState().isActive)
        }
        if (::composerView.isInitialized && !elderUi) {
            composerView.setEmergencyStopVisible(stop.showComposer, stop.composerGapDp)
            composerView.setStopGenerationVisible(stop.showStopGeneration)
            val immersiveVisible = isImmersiveVoiceStageVisible()
            composerView.visibility = if (!immersiveVisible && (activeTab == MainTab.CHAT || stop.showComposer)) View.VISIBLE else View.GONE
            if (::timelineSection.isInitialized) {
                timelineSection.setHomeCramped(rootImeVisible || inputs.emergencyKilled)
            }
        }
        refreshVoiceReturnPill()
        refreshAutonomyBadge()
        refreshComposerGuidance()
        refreshSideQuestionCapsule()
        consumePendingMainFollowUpIfReady()
        syncAbelChatHostJobCard()
    }

    internal fun showAccessibilityRecovery() {
        accessibilityRecoveryDismissed = false
        refreshAccessibilityRecovery()
    }

    private fun refreshAccessibilityRecovery(connectionChanged: Boolean = false) {
        try {
            if (!::accessibilityRecoveryBar.isInitialized || isDestroyed) return
            val state = runtime.refreshAccessibilityBindingState()
            if (lastAccessibilityState != state) {
                lastAccessibilityState = state
                accessibilityRecoveryDismissed = false
            }
            if (isImmersiveVoiceStageVisible() || activeTab == MainTab.SETTINGS || accessibilityRecoveryDismissed) {
                accessibilityRecoveryBar.visibility = View.GONE
                return
            }
            val banner = runtime.accessibilityHealth.recoveryBanner(resumed, connectionChanged, state)
            if (banner == null) {
                accessibilityRecoveryBar.visibility = View.GONE
                return
            }
            accessibilityRecoveryAction = banner.action
            val rawMessage = (if (elderUi) banner.text else banner.compactText).replace('\n', ' ').trim()
            val message = if (elderUi) {
                rawMessage
            } else {
                rawMessage
                    .removeSuffix("　去设置 ›")
                    .removeSuffix("去设置 ›")
                    .removeSuffix("打开无障碍设置")
                    .trim()
            }
            accessibilityRecoveryMessage.text = message
            accessibilityRecoveryMessage.contentDescription = banner.text
            accessibilityRecoveryActionButton.text = when (banner.action) {
                AccessibilityRecoveryBarState.RecoveryAction.BATTERY_KEEP_ALIVE -> "去优化"
                AccessibilityRecoveryBarState.RecoveryAction.ACCESSIBILITY_SETTINGS -> "去设置"
            }
            accessibilityRecoveryActionButton.contentDescription = banner.text
            accessibilityRecoveryBar.contentDescription = banner.text
            accessibilityRecoveryBar.visibility = View.VISIBLE
        } finally {
            refreshReadinessCard()
        }
    }

    internal fun canShowCareConfirmation(): Boolean =
        resumed && !isDestroyed && ::careHome.isInitialized

    internal fun renderCareConfirmation(request: ElderCareConfirmation?, voiceStatus: String? = null) {
        if (::careHome.isInitialized && !isDestroyed) careHome.renderConfirmation(request, voiceStatus)
    }

    internal fun renderCareQuickActionPrompt(
        title: String?,
        question: String?,
        status: String?,
        onSwitchToText: () -> Unit,
        onCancel: () -> Unit,
    ) {
        if (::careHome.isInitialized && !isDestroyed) {
            careHome.renderQuickActionPrompt(title, question, status, onSwitchToText, onCancel)
        }
    }

    private fun maybeAutoStartCareVoice() {
        val voiceState = voiceOrchestrator.currentUiState()
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        val decision = ElderHandsFreeAutoListenGate.evaluate(
            elderCare = elderUi && runtime.elderCare,
            autoListenEnabled = runtime.experience.handsFreeAutoListen,
            emergencyStopped = emergencyStopBus.isKilled(),
            hasMicPermission = hasMic,
            voiceActiveOrConnecting = voiceState.isActive || voiceState.state == VoiceSessionState.CONNECTING,
            taskRunning = mode1.runningTask || mode1.firstHopInFlight,
            showingTextChat = careConversationVisible,
            confirmationOrQuickPromptActive = runtime.pendingCareConfirmation != null || runtime.isCareQuickActionVoiceActive(),
            alreadyAttemptedThisForeground = careAutoListenAttemptedThisForeground,
            suppressedByUserHangup = careAutoListenSuppressedByUser,
        )
        when (decision) {
            ElderHandsFreeAutoListenGate.Decision.AUTO_START -> {
                careAutoListenAttemptedThisForeground = true
                if (::composerView.isInitialized && composerView.currentState.mode == ComposerMode.TYPING) {
                    composerView.dispatch(ComposerEvent.VoiceConnecting)
                }
                voicePanel.startVoiceCallAsync()
            }
            ElderHandsFreeAutoListenGate.Decision.NEEDS_MIC_PERMISSION -> {
                if (::careHome.isInitialized && voiceState.noticeBanner.isBlank()) {
                    careHome.showCaption("先点「点我说话」允许麦克风，以后打开就能直接说。")
                }
            }
            ElderHandsFreeAutoListenGate.Decision.SKIP -> Unit
        }
    }

    internal fun showCareConversation(visible: Boolean = true) {
        if (!::careHome.isInitialized || !::composerView.isInitialized) return
        careConversationVisible = visible
        careHome.showingConversation(visible)
        timelineSection.setPageVisible(visible)
        composerView.visibility = careConversationPage.visibility
        refreshComposerGuidance()
    }

    internal fun refreshCareHandoff() {
        if (::careHome.isInitialized && !isDestroyed) careHome.renderHandoff(mode1.activeService?.taskPause)
    }

    private fun openCareQuickAction(action: ElderQuickAction) {
        val generation = emergencyStopBus.dispatchGeneration()
        if (generation == null) {
            careHome.showCaption("请先解除急停。")
            return
        }
        runtime.deviceControlRejection()?.let { rejection ->
            careHome.showCaption(rejection.message)
            return
        }
        val question = action.question ?: return
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            openCareQuickActionTextDialog(action)
            return
        }
        val current = { canShowCareConfirmation() && emergencyStopBus.dispatchGeneration() === generation }
        runtime.startCareQuickActionVoice(
            title = action.label,
            question = question,
            isCurrent = current,
            onSwitchToText = {
                if (current()) openCareQuickActionTextDialog(action)
            },
        ) { detail ->
            val goal = action.prefix + detail
            if (ElderCareConfirmation.reviewText(goal) == null) {
                careHome.showCaption("请说简称，不要包含手机号或密码。")
                return@startCareQuickActionVoice
            }
            runtime.confirmCareGoal(goal, current, requireAudio = true, enableVoiceReply = true).thenAccept { accepted ->
                if (accepted) mainHandler.post {
                    if (!current()) return@post
                    showCareConversation()
                    startCloudTask(goal, sandbox = false)
                }
            }
        }
    }

    private fun openCareQuickActionTextDialog(action: ElderQuickAction) {
        val generation = emergencyStopBus.dispatchGeneration()
        if (generation == null) {
            careHome.showCaption("请先解除急停。")
            return
        }
        if (runtime.deviceControlRejection() != null) return
        val question = action.question ?: return
        val input = EditText(this).apply {
            hint = question
            textSize = 23f
            setSingleLine()
            isSaveEnabled = false
            imeOptions = android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            filters = arrayOf(android.text.InputFilter.LengthFilter(80))
        }
        val dialog = panelDialog().setTitle(question)
            .setView(input)
            .setNegativeButton("取消", null)
            .setPositiveButton("继续", null)
            .showThemed()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val detail = input.text.toString().trim()
            if (detail.isEmpty()) {
                input.error = "请先填写。"
                return@setOnClickListener
            }
            val goal = action.prefix + detail
            if (ElderCareConfirmation.reviewText(goal) == null) {
                input.error = "请填写简称，去掉隐私信息。"
                return@setOnClickListener
            }
            dialog.dismiss()
            val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            val current = { canShowCareConfirmation() && emergencyStopBus.dispatchGeneration() === generation }
            runtime.confirmCareGoal(goal, current, requireAudio = false, enableVoiceReply = hasMic).thenAccept { accepted ->
                if (accepted) mainHandler.post {
                    if (!current()) return@post
                    showCareConversation()
                    startCloudTask(goal, sandbox = false)
                }
            }
        }
    }

    private val careSafety by lazy { ElderPageSafetyUi(this) { !isDestroyed && !isFinishing } }

    private fun inspectPreviousPage() {
        val generation = emergencyStopBus.dispatchGeneration()
        if (generation == null) {
            if (elderUi) careHome.showCaption("请先解除急停。") else showToast("请先解除急停")
            return
        }
        val service = Mode1AccessibilityService.current
        if (service?.isBound != true) {
            careSafety.showUnavailable()
            return
        }
        val departingWindowId = runtime.screenRiskWindowId()
        emergencyStopBus.withSyncDispatchGuard(generation) {
            if (moveTaskToBack(true)) service.pageSafety.inspect(departingWindowId)
            else careSafety.showUnavailable()
        }
    }

    private fun onVoiceUiStateChanged(state: VoiceUiState) {
        voiceTimelineState = state
        refreshChatReadAloud()
        runtime.activeChatSessionId?.let(::renderLiveConversation)
        if (::composerView.isInitialized) {
            val sid = runtime.activeChatSessionId
            val streaming = sid != null &&
                (runtime.assistantProgress(sid).any { it.isStreaming } || runtime.isAssistantGenerating())
            composerView.setAtmosphericGlowActive(streaming, state.isActive)
        }
        voicePanel.renderVoiceUiState(state)
        timelineSection.updateVoiceHorizon(
            HorizonInteraction.timelineVoiceLabel(state.state, state.isMuted, elderUi),
        )
        if (::careHome.isInitialized) {
            val notice = when {
                state.state == VoiceSessionState.CONNECTING -> "正在连接语音…"
                state.isActive -> ""
                state.noticeBanner.contains("离线语音包") && state.noticeBanner.contains("可联网") ->
                    "本机还没装离线语音包，连网时可以正常说话，之后可按需下载。"
                state.noticeBanner.contains("离线语音包") ->
                    "当前没连网，也没有离线语音包，请先连网或改用文字对话。"
                state.noticeBanner.contains("静音超过") ->
                    "好久没说话，已暂停听讲。想说时点蓝色大按钮就行。"
                state.noticeBanner.isNotBlank() -> "语音暂时无法连接，请稍后再试。"
                else -> ""
            }
            careHome.renderVoice(state.isActive, notice)
        }
        EmergencyStopCapsule.setVoiceActive(state.isActive)
        if (!state.isActive && lastVoiceActive) {
            voiceDuplexArbiter.reset()
            immersiveVoiceLatch.onVoiceSessionEnded()
        }
        refreshImmersiveVoiceStage(state)
        refreshTopBarStatus()
        if (::composerView.isInitialized) {
            val composerMode = composerView.currentState.mode
            if (state.isActive) {
                if (composerMode != ComposerMode.TYPING && !emergencyStopBus.isKilled() && !immersiveVoiceLatch.typingDismissed) {
                    if (state.state != VoiceSessionState.CONNECTING && state.state != VoiceSessionState.FAILOVER_SWITCHING) {
                        composerView.dispatch(ComposerEvent.VoiceConnected)
                    }
                    composerView.setLiveCaption(state.statusBadge)
                    if (elderUi) {
                        val resolved = voiceDuplexArbiter.resolve(System.currentTimeMillis(), state.isMuted)
                        composerView.pushVoiceLevel(resolved.effectiveLevel)
                        if (::timelineSection.isInitialized) timelineSection.pushHorizonVoiceLevel(resolved.effectiveLevel)
                    }
                }
            } else {
                if (!elderUi && ::timelineSection.isInitialized) timelineSection.pushHorizonVoiceLevel(0f)
                if (composerMode == ComposerMode.VOICE_CONNECTING && state.state == VoiceSessionState.ERROR) {
                    val message = if (state.noticeBanner.contains("离线语音包")) {
                        "暂时无法使用语音。请检查网络或离线语音包，也可以继续打字。"
                    } else {
                        "实时语音连接失败。请检查网络后重试，也可以继续打字。"
                    }
                    composerView.dispatch(ComposerEvent.VoiceFailed(message))
                } else if (lastVoiceActive) {
                    composerView.dispatch(ComposerEvent.VoiceEnded)
                }
                if (lastVoiceActive) chatSessionUiController.reloadChatTimelineAsync()
            }
        }
        lastVoiceActive = state.isActive
    }

    private fun isVoiceThinkingActive(state: VoiceUiState): Boolean {
        if (state.state == VoiceSessionState.THINKING) return true
        val sid = runtime.activeChatSessionId
        val awaitingFirstToken = sid != null && runtime.assistantProgress(sid).any { it.isStreaming && it.content.isBlank() }
        return runtime.isAssistantGenerating() || awaitingFirstToken || mode1.firstHopInFlight
    }

    private fun resolvedImmersiveVisualState(state: VoiceUiState): VoiceprintVisualState {
        voiceOverrides.visual?.let { return it }
        val isConnecting = state.state == VoiceSessionState.CONNECTING ||
            state.state == VoiceSessionState.FAILOVER_SWITCHING ||
            (!state.isActive && ::composerView.isInitialized && composerView.currentState.mode == ComposerMode.VOICE_CONNECTING)
        val speaking = state.state == VoiceSessionState.SPEAKING ||
            voiceDuplexArbiter.isSpeaking(System.currentTimeMillis())
        return VoiceprintVisualStateResolver.resolve(
            VoiceprintStateFlags(
                isEstopKilled = emergencyStopBus.isKilled(),
                isVoiceActive = state.isActive || isConnecting || voiceOverrides.forceConnecting,
                typingDismissed = immersiveVoiceLatch.typingDismissed,
                isConnecting = isConnecting,
                isSpeaking = speaking,
                isMuted = voiceOverrides.resolveMuted(state.isMuted),
                isThinking = isVoiceThinkingActive(state),
            ),
        )
    }

    private fun isImmersiveVoiceStageVisible(): Boolean {
        if (elderUi || !::timelineSection.isInitialized) return false
        val previewVisual = voiceOverrides.visual
        if (previewVisual != null && previewVisual != VoiceprintVisualState.CHAT) {
            return activeTab == MainTab.CHAT
        }
        val connecting = ::composerView.isInitialized && composerView.currentState.mode == ComposerMode.VOICE_CONNECTING
        return immersiveVoiceLatch.shouldShowImmersiveStage(
            elderCare = elderUi,
            activeTabIsChat = activeTab == MainTab.CHAT,
            voiceActive = voiceTimelineState.isActive || voiceOverrides.forceConnecting,
            connecting = connecting,
            emergencyKilled = emergencyStopBus.isKilled(),
        )
    }

    private fun refreshVoiceReturnPill() {
        val pill = voiceReturnPill ?: return
        val voiceOn = voiceTimelineState.isActive || voiceOverrides.forceConnecting
        val show = immersiveVoiceLatch.shouldShowReturnPill(
            elderCare = elderUi,
            activeTabIsChat = activeTab == MainTab.CHAT,
            voiceActive = voiceOn,
            emergencyKilled = emergencyStopBus.isKilled(),
        )
        pill.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun refreshImmersiveVoiceStage(state: VoiceUiState) {
        if (elderUi || !::timelineSection.isInitialized) return
        val show = isImmersiveVoiceStageVisible()
        if (::topBarView.isInitialized) topBarView.setImmersiveVoiceActive(show)
        timelineSection.setImmersiveVoiceVisible(show, preserveScroll = true)
        val stage = timelineSection.voiceprintStageView()
        if (show && stage != null) {
            val visual = resolvedImmersiveVisualState(state)
            val muted = voiceOverrides.resolveMuted(state.isMuted)
            val subtitleOverride = state.transcriptLines.lastOrNull()?.takeIf {
                visual == VoiceprintVisualState.LISTENING || visual == VoiceprintVisualState.SPEAKING
            }
            stage.bindVisualState(visual, muted, subtitleOverride)
        }
        refreshVoiceReturnPill()
        refreshAccessibilityRecovery()
    }

    private fun dismissImmersiveVoiceToTyping() {
        if (elderUi || !::timelineSection.isInitialized) return
        val scrollY = timelineSection.currentScrollY()
        if (voiceOrchestrator.currentUiState().isActive && !voiceOrchestrator.currentUiState().isMuted) {
            voiceOrchestrator.toggleMute()
        }
        voiceDuplexArbiter.onSignal(
            VoiceLevelSignal(0f, VoiceLevelDirection.INPUT, isTerminal = true),
            System.currentTimeMillis(),
            isMuted = true,
        )
        // Real dismiss-to-typing only mutes the session; mute truth stays in state.isMuted.
        voiceOverrides.onDismissToTyping()
        immersiveVoiceLatch.onDismissToTyping(scrollY)
        if (::composerView.isInitialized && composerView.currentState.mode != ComposerMode.TYPING) {
            composerView.dispatch(ComposerEvent.VoiceEnded)
        }
        refreshImmersiveVoiceStage(voiceTimelineState)
        refreshTopBarStatus()
    }

    internal fun asVoiceprintDebugHost(): VoiceprintDebugHost = object : VoiceprintDebugHost {
        override fun applyVoiceprintPreview(
            theme: String?,
            state: VoiceprintVisualState?,
            morph: VoiceprintMorph?,
            muted: Boolean?,
            rms: Double?,
            steps: Int?,
        ) {
            if (theme == "light") themeController.setMode(MarsThemeMode.EYE_CARE_LIGHT)
            else if (theme == "dark") themeController.setMode(MarsThemeMode.EYE_CARE_DARK)
            if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
            val stage = timelineSection.voiceprintStageView() ?: return
            stage.setForceFullDensity(true)
            morph?.let {
                stage.setMorph(it)
                MarsControlPrefsStore.setVoiceprintMorph(this@MainActivity, it)
            }
            voiceOverrides.applyPreview(state, muted)
            if (state != null && state != VoiceprintVisualState.CHAT) {
                immersiveVoiceLatch.onReturnToVoice()
                if (state == VoiceprintVisualState.ESTOP) immersiveVoiceLatch.onEmergencyStop(true)
                else immersiveVoiceLatch.onEmergencyReset()
            } else if (state == VoiceprintVisualState.CHAT) {
                immersiveVoiceLatch.onVoiceSessionEnded()
            }
            refreshImmersiveVoiceStage(voiceTimelineState)
            refreshTopBarStatus()
            val level = rms?.let { org.mobileagent.v2.app.ui.composer.VoiceAudioRmsMath.pcmRmsToLevel(it).toDouble() } ?: 0.0
            if (steps != null && steps > 0) {
                stage.stepFramesForPreview(steps, 1.0 / 60.0, level)
            } else {
                stage.snapForPreview()
                if (rms != null) stage.setPreviewAudioLevel(level.toFloat())
            }
        }

        override fun dismissVoiceprintPreviewToTyping() {
            voiceOverrides.setForceConnecting(true)
            voiceOverrides.applyPreview(visual = null, muted = true)
            dismissImmersiveVoiceToTyping()
        }

        override fun returnVoiceprintPreviewFromTyping() {
            immersiveVoiceLatch.onReturnToVoice()
            voiceOverrides.setForceConnecting(true)
            voiceOverrides.applyPreview(VoiceprintVisualState.MUTED, muted = true)
            refreshImmersiveVoiceStage(voiceTimelineState)
            refreshTopBarStatus()
        }

        override fun hangupVoiceprintPreview() {
            voiceOverrides.clear()
            immersiveVoiceLatch.onVoiceSessionEnded()
            refreshImmersiveVoiceStage(voiceTimelineState)
            refreshTopBarStatus()
        }

        override fun renderPreviewMessagesAndScroll(
            sessionId: String,
            messages: List<org.mobileagent.v2.app.chat.ChatMessage>,
            scrollY: Int,
        ) {
            previewTimelineSeeded = true
            if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
            timelineSection.renderMessages(sessionId, messages)
            timelineSection.scrollToYAfterLayout(scrollY)
        }

        override fun currentTimelineScrollYForPreview(): Int = timelineSection.currentScrollY()

        override fun clearVoiceprintPreview() {
            voiceOverrides.clear()
            previewTimelineSeeded = false
            immersiveVoiceLatch.onVoiceSessionEnded()
            timelineSection.voiceprintStageView()?.setForceFullDensity(false)
            timelineSection.voiceprintStageView()?.setPreviewAudioLevel(null)
            refreshImmersiveVoiceStage(voiceTimelineState)
            refreshTopBarStatus()
        }
    }

    /**
     * Unconditionally returns the voice stage and composer to the plain text-input state.
     * Used by hang-up and mic-permission-denied paths so a stale connecting stage can never linger.
     */
    private fun resetVoiceUiToTyping(clearError: Boolean) {
        voiceOverrides.clear()
        immersiveVoiceLatch.onVoiceSessionEnded()
        if (::composerView.isInitialized) {
            if (composerView.currentState.mode != ComposerMode.TYPING) {
                composerView.dispatch(ComposerEvent.VoiceEnded)
            }
            if (clearError && composerView.currentState.lastError != null) {
                composerView.dispatch(ComposerEvent.DismissVoiceError)
            }
        }
        if (::timelineSection.isInitialized) refreshImmersiveVoiceStage(voiceTimelineState)
        refreshTopBarStatus()
    }

    private fun requestVoiceMicPermissionOrGuide() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            if (::voicePanel.isInitialized) voicePanel.startVoiceCallAsync()
            return
        }
        val prefs = getSharedPreferences("abel_voice_permission_guide", MODE_PRIVATE)
        val requestedBefore = prefs.getBoolean("voice_mic_requested", false)
        if (requestedBefore && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
            resetVoiceUiToTyping(clearError = true)
            showVoiceMicPermissionSettingsDialog()
            return
        }
        prefs.edit().putBoolean("voice_mic_requested", true).apply()
        recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
    }

    private fun showVoiceMicPermissionSettingsDialog() {
        if (isDestroyed || isFinishing) return
        val palette = themeController.palette(resources.configuration)
        val dialog = MarsLegacyPanelStyler.showDialog(
            MarsLegacyPanelStyler.dialogBuilder(this, palette)
                .setTitle("需要麦克风权限")
                .setMessage("系统已关闭 Abel 的麦克风权限。请在系统设置中允许使用麦克风，或继续使用文字输入。")
                .setPositiveButton("去系统设置", null)
                .setNegativeButton("继续打字", null),
            palette,
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null),
                    ),
                )
            }.onFailure {
                showToast("请前往系统设置 -> 应用 -> Abel -> 权限中开启麦克风")
            }
        }
    }

    private fun stopComposerVoice() {
        if (composerVoiceHangupPending || emergencyStopBus.isKilled()) return
        composerVoiceHangupPending = true
        val owner = WeakReference(this)
        val handler = mainHandler
        val taskRuntime = runtime
        // VoicePanelSection enqueues startup through chat I/O before voice I/O.
        taskRuntime.runChatIo {
            taskRuntime.runVoiceIo {
                val result = runCatching { taskRuntime.voiceOrchestrator.stopSession("user_hangup") }
                handler.post {
                    val activity = owner.get()?.takeUnless { it.isDestroyed } ?: return@post
                    activity.composerVoiceHangupPending = false
                    if (result.isFailure) {
                        Toast.makeText(activity, "暂时无法挂断语音，请使用急停。", Toast.LENGTH_LONG).show()
                    } else {
                        activity.resetVoiceUiToTyping(clearError = true)
                    }
                }
            }
        }
    }

    internal fun refreshChatReadAloud() {
        if (::timelineSection.isInitialized && !isDestroyed) {
            timelineSection.renderReadAloud(runtime.playingChatItem, runtime.canReadChatAloud())
        }
        if (::composerView.isInitialized && !isDestroyed) {
            composerView.setDictationState(runtime.isChatDictating, runtime.chatDictationStatusHint)
        }
    }

    private fun toggleChatDictationFromComposer() {
        if (!canStartDirectDictation()) return
        val sessionId = runtime.chatSessionId()
        if (runtime.isChatDictating) {
            runtime.toggleChatDictation(sessionId)
            runtime.emitFeedbackCue(MarsFeedbackCue.MIC_CLOSE)
            return
        }
        if (emergencyStopBus.isKilled()) {
            showToast("已处于急停状态，请先解除急停")
            return
        }
        if (!runtime.isChatDictationModelReady()) {
            showChatDictationError("ASR_LOCAL_UNAVAILABLE")
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (pendingDictationSession != null) return
            pendingDictationSession = sessionId
            recordAudioPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        startDirectDictation(sessionId)
    }

    private fun resumeGrantedDictation() {
        val sessionId = grantedDictationSession ?: return
        grantedDictationSession = null
        startDirectDictation(sessionId)
    }

    private fun startDirectDictation(sessionId: String) {
        if (!canStartDirectDictation() || runtime.activeChatSessionId != sessionId || runtime.isChatDictating) return
        if (emergencyStopBus.isKilled()) return
        val audioManager = getSystemService(AudioManager::class.java)
        val microphoneBusy = DirectDictationConflictPolicy.microphoneInUse(
            meetingRecording = runtime.meetingMinutes.snapshot().isActive,
            liveVoiceSession = voiceOrchestrator.currentUiState().isActive,
            audioInCallMode = audioManager?.mode == AudioManager.MODE_IN_CALL,
            audioInCommunicationMode = audioManager?.mode == AudioManager.MODE_IN_COMMUNICATION,
        )
        if (microphoneBusy) {
            showToast("麦克风正在使用，请结束录音或通话后重试")
        } else if (!runtime.isChatDictationModelReady()) {
            showChatDictationError("ASR_LOCAL_UNAVAILABLE")
        } else {
            runtime.warmUpLocalAsrIfPreferred(LocalAsrWarmupTrigger.DIRECT_DICTATION)
            if (runtime.toggleChatDictation(sessionId)) {
                runtime.emitFeedbackCue(MarsFeedbackCue.MIC_OPEN)
            } else {
                showToast("当前无法开启语音听写，请稍后再试")
            }
        }
    }

    internal fun canDictateChat(): Boolean = resumed && !isDestroyed && activeTab == MainTab.CHAT

    internal fun canStartDirectDictation(): Boolean =
        canDictateChat() && !isFinishing && !elderUi && ::composerView.isInitialized &&
            composerView.currentState.mode == ComposerMode.TYPING

    internal fun showChatDictationError(error: String) {
        if (!canStartDirectDictation()) return
        val message = when (error) {
            "ASR_LOCAL_UNAVAILABLE" -> "请先在「设置 → 语音与交互」安装本机语音模型"
            "ASR_ERR_6", "ASR_ERR_7" -> return
            else -> "本地听写暂时不可用，请检查麦克风后重试"
        }
        showToast(message)
    }

    internal fun appendChatDictation(sessionId: String, text: String) {
        if (!canDictateChat() || runtime.activeChatSessionId != sessionId || !runtime.canReadChatAloud()) return
        val draft = composerView.currentState.draft
        composerView.dispatch(ComposerEvent.DraftChanged(if (draft.isBlank()) text else draft.trimEnd() + " " + text))
        chatGoalDraft = composerView.currentState.draft
        runtime.chatGoalDraft = chatGoalDraft
    }

    private fun toggleVoiceFromShortcut() {
        if (voiceOrchestrator.currentUiState().isActive) {
            if (elderUi) careAutoListenSuppressedByUser = true
            runtime.runVoiceIo { voiceOrchestrator.stopSession("edge_panel_toggle") }
        } else {
            if (elderUi && emergencyStopBus.isKilled()) {
                careHome.showCaption("请先解除急停。")
                return
            }
            if (elderUi) {
                careAutoListenSuppressedByUser = false
                runtime.stopCareQuickActionVoice()
            }
            if (::composerView.isInitialized && composerView.currentState.mode == ComposerMode.TYPING) {
                composerView.dispatch(ComposerEvent.VoiceConnecting)
            }
            if (!voicePanel.requestMicAndStartVoiceCall() && emergencyStopBus.isKilled()) {
                composerView.dispatch(ComposerEvent.VoiceFailed("已处于急停状态，请先解除急停"))
            }
        }
    }

    private fun refreshComposerGuidance() = chatComposerController.refreshComposerGuidance()

    private fun canSubmitConversation(): Boolean = chatComposerController.canSubmitConversation()

    private fun canRouteTimelineRetry(): Boolean = chatComposerController.canRouteTimelineRetry()

    private fun submitTimelineRetry(message: ChatMessage, prompt: String) =
        chatComposerController.submitTimelineRetry(message, prompt)

    private fun finishTimelineRetryRouting(message: ChatMessage, routed: Boolean) =
        chatComposerController.finishTimelineRetryRouting(message, routed)

    internal fun onTimelineRetryRouted(message: ChatMessage, routed: Boolean) =
        chatComposerController.onTimelineRetryRouted(message, routed)

    private fun submitComposerText(text: String, duringLiveCall: Boolean, attachment: ChatAttachment?): Boolean {
        if (!elderUi && attachment == null && !duringLiveCall) {
            val trimmed = text.trim()
            val pendingReview = workstationController.state().agentState as? org.mobileagent.v2.app.terminal.AgentRunState.PendingFinalReview
            if (pendingReview != null && Regex("(?:确认保留|保留变更|保留并继续|已经保留|保留了)").containsMatchIn(trimmed)) {
                workstationController.confirmFinalReview(pendingReview.runId)
                showToast("已确认保留工作站变更")
                if (!trimmed.contains("继续")) return true
            }
        }
        if (routeSideQuestionIfNeeded(text, duringLiveCall, attachment)) return true
        return chatComposerController.submitComposerText(text, duringLiveCall, attachment)
    }

    internal fun dispatchEdgeTaskText(text: String): Boolean {
        if (isDestroyed) return false
        showPage(MainTab.CHAT.index)
        return submitComposerText(text, duringLiveCall = false, attachment = null)
    }

    private fun consumeEdgeTaskText(intent: Intent?): Boolean {
        val raw = intent?.getStringExtra(EXTRA_EDGE_TASK_TEXT) ?: return false
        intent.removeExtra(EXTRA_EDGE_TASK_TEXT)
        val text = raw.trim().takeIf(String::isNotEmpty) ?: return false
        return dispatchEdgeTaskText(text)
    }

    internal fun renderLiveConversation(sessionId: String) {
        chatComposerController.renderLiveConversation(sessionId)
        if (::timelineSection.isInitialized) {
            timelineSection.updateVideoRenderProgress(runtime.currentVideoProgress(sessionId))
        }
    }

    private fun isUiAlive(): Boolean = !isDestroyed

    private fun isTimelineReady(): Boolean = ::timelineSection.isInitialized

    private fun isDrawerReady(): Boolean = ::drawerView.isInitialized

    private fun isDrawerOpen(): Boolean = ::drawerView.isInitialized && drawerView.isOpen

    private fun closeDrawer() {
        if (::drawerView.isInitialized && drawerView.isOpen) drawerView.close()
    }

    private fun hasVisibleConversationContent(): Boolean =
        ::timelineSection.isInitialized && timelineSection.hasVisibleConversationContent

    private fun isChatTabActive(): Boolean = activeTab == MainTab.CHAT

    private fun hasLiveTask(): Boolean = mode1.runningTask || mode1.firstHopInFlight

    /** 主线是否仍在运行：控机任务/首跳在途，或跨模块活动板存在进行中任务。 */
    private fun hasRunningMainTask(): Boolean =
        mode1.runningTask || mode1.firstHopInFlight ||
            runtime.activityBoard.recent().any { it.status == CrossModuleActivityBoard.Status.RUNNING }

    private fun runningMainTaskLabel(): String {
        val runningTitle = runtime.activityBoard.recent()
            .firstOrNull { it.status == CrossModuleActivityBoard.Status.RUNNING }?.title?.trim()
            ?.takeIf(String::isNotEmpty)
        val raw = mode1.timelineTask?.goal?.trim()?.takeIf(String::isNotEmpty) ?: runningTitle ?: "主线任务"
        return raw.take(18)
    }

    private fun runningMainTaskTitle(): String =
        mode1.timelineTask?.goal?.trim()?.takeIf(String::isNotEmpty)
            ?: runtime.activityBoard.recent()
                .firstOrNull { it.status == CrossModuleActivityBoard.Status.RUNNING }?.title?.trim()
            ?: ""

    private fun runningMainTaskStatus(): String {
        val step = mode1.currentStep
        if (mode1.runningTask || mode1.firstHopInFlight) return if (step > 0) "进行中 · 第 $step 步" else "进行中"
        val running = runtime.activityBoard.recent().firstOrNull { it.status == CrossModuleActivityBoard.Status.RUNNING }
        return running?.let { "${it.module.label} · ${it.status.label}" } ?: "空闲"
    }

    private fun refreshSideQuestionCapsule() {
        val capsule = sideQuestionCapsule ?: return
        val show = hasRunningMainTask() && !elderUi && !EmergencyStopBus.GLOBAL.isKilled()
        capsule.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun consumePendingMainFollowUpIfReady() {
        val pending = pendingMainFollowUpPrompt ?: return
        if (isDestroyed || elderUi || hasRunningMainTask()) return
        pendingMainFollowUpPrompt = null
        prefillComposerDraft(pending)
        showToast("主线已完成，刚才排队的问题已填好，点发送就行。")
    }

    /** 主线运行中命中「顺便问」显式前缀：直接分流到只读旁路面板，不打断主线任务。 */
    private fun routeSideQuestionIfNeeded(text: String, duringLiveCall: Boolean, attachment: ChatAttachment?): Boolean {
        if (duringLiveCall || attachment != null) return false
        if (!hasRunningMainTask() || elderUi || EmergencyStopBus.GLOBAL.isKilled()) return false
        if (!org.mobileagent.v2.app.chat.SideConversationPolicy.isSideQuestionTrigger(text)) return false
        openSideConversationPanel(autoQuestion = text.trim())
        return true
    }

    private fun openSideConversationPanel(autoQuestion: String? = null) {
        if (isDestroyed) return
        val parentId = runtime.activeChatSessionId
        if (parentId == null) {
            showToast("先打开一条主对话，再用顺便问。")
            return
        }
        closeSideConversationPanel()
        val controller = buildSideConversationController()
        sideConversationController = controller
        val palette = themeController.palette(resources.configuration)
        val sheet = org.mobileagent.v2.app.ui.widget.SideConversationSheetView(this).apply {
            onSend = { text -> controller.submitQuestion(text) }
            onChooseAction = { decision -> controller.chooseAction(decision) }
            onBringBackToMain = { controller.bringBackToMain() }
            onClose = { closeSideConversationPanel() }
        }
        activeSideConversationView = sheet
        sheet.render(controller.uiState, palette, control.developerToolsEnabled)
        var dialogRef: AlertDialog? = null
        dialogRef = mainDialogHost.showThemed(
            mainDialogHost.panelDialog().setView(sheet),
            onDismiss = {
                if (activeSideConversationDialog === dialogRef) {
                    activeSideConversationDialog = null
                    activeSideConversationView = null
                }
            },
        )
        activeSideConversationDialog = dialogRef
        dialogRef?.window?.apply {
            setGravity(Gravity.BOTTOM)
            val screenHeight = resources.displayMetrics.heightPixels
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, (screenHeight * 0.56f).toInt())
        }
        controller.open(parentId, runningMainTaskLabel())
        sheet.render(controller.uiState, palette, control.developerToolsEnabled)
        if (!autoQuestion.isNullOrBlank()) controller.submitQuestion(autoQuestion)
    }

    private fun closeSideConversationPanel() {
        val dialog = activeSideConversationDialog
        activeSideConversationDialog = null
        activeSideConversationView = null
        if (dialog != null) runCatching { dialog.dismiss() }
    }

    private fun pauseMainAndRunSidePrompt(prompt: String) {
        runCatching {
            mode1.activeService?.taskPause?.let { pause ->
                if (pause.snapshot.state == Mode1UserPause.State.RUNNING) pause.pause()
            }
        }
        runtime.cancelActiveForegroundTask()
        if (activeTab != MainTab.CHAT) showPage(MainTab.CHAT.index)
        val sent = chatComposerController.submitComposerText(prompt, duringLiveCall = false, attachment = null)
        if (!sent) {
            prefillComposerDraft(prompt)
            showToast("主线正在收尾，问题已放进输入框，稍后点发送即可。")
        }
    }

    private fun buildSideConversationController(): org.mobileagent.v2.app.chat.SideConversationController {
        val toolSpecs = org.mobileagent.v2.app.chat.SideConversationToolPolicy.filterSpecs(
            runtime.chatToolRegistry.specsFor(org.mobileagent.v2.app.chat.SideConversationToolPolicy.ALLOWED_READ_ONLY_TOOLS),
        )
        val allowedToolNames = toolSpecs.map { it.name }
        return org.mobileagent.v2.app.chat.SideConversationController(
            chatHistoryStore = runtime.chatHistory,
            snapshotProvider = org.mobileagent.v2.app.chat.SideConversationSnapshotProvider {
                val parentId = runtime.activeChatSessionId
                org.mobileagent.v2.app.chat.SideConversationSnapshot(
                    mainTaskLabel = runningMainTaskLabel(),
                    mainTaskTitle = runningMainTaskTitle(),
                    mainTaskStatus = runningMainTaskStatus(),
                    recentMainMessages = parentId?.let { runtime.chatHistory.loadMessages(it, limit = 8) }.orEmpty(),
                    activity = runtime.activityBoard.promptData(parentId),
                    allowedToolNames = allowedToolNames,
                )
            },
            replyExecutor = { request ->
                val settings = runtime.config.load()
                val key = settings.apiKey?.takeIf(String::isNotBlank)
                    ?: error("请先在设置里连接云端文本模型")
                val brain = HttpsCloudSlowBrain(
                    endpointUrl = settings.baseUrl,
                    model = settings.cascadeModel.ifBlank { settings.model },
                    apiKey = key,
                    emergencyKilled = { emergencyStopBus.isKilled() },
                    maxStreamDisconnectRetries = 0,
                    maxCallTimeoutNanos = TimeUnit.SECONDS.toNanos(16),
                )
                val toolsGuide = toolSpecs.joinToString("\n") { "· ${it.name}：${it.briefDescription()}" }
                val data = buildString {
                    if (request.contextText.isNotBlank()) append(request.contextText).append('\n')
                    if (toolsGuide.isNotBlank()) {
                        append("可用只读能力（只可查询/解读，不得执行任何操作）：\n").append(toolsGuide).append('\n')
                    }
                    append("用户问题：").append(request.question)
                }
                val completion = brain.completeStructuredReadOnly(request.systemPrompt, data)
                org.mobileagent.v2.app.chat.SideConversationReply(
                    text = completion.text,
                    usage = org.mobileagent.v2.app.model.TokenUsageSnapshot.fromExact(completion.usage),
                )
            },
            emergencyStopBus = emergencyStopBus,
            onQueueAfterMain = { _, prompt -> pendingMainFollowUpPrompt = prompt },
            onPauseMainAndRun = { _, prompt -> pauseMainAndRunSidePrompt(prompt) },
            onBroughtBackToMain = { _ ->
                showToast("已带回主线，下一轮就会参考这条结论。")
                refreshSideQuestionCapsule()
            },
            onDismissRequested = { closeSideConversationPanel() },
            onStateChanged = { state ->
                activeSideConversationView?.render(
                    state,
                    themeController.palette(resources.configuration),
                    control.developerToolsEnabled,
                )
            },
            runInBackground = { block -> runtime.runIo(block) },
            postToMain = { block -> mainHandler.post { if (!isDestroyed) block() } },
        )
    }

    private fun isElderUi(): Boolean = elderUi

    private fun composerDraft(): String = if (::composerView.isInitialized) composerView.currentState.draft else ""

    private fun prefillComposerDraft(draft: String) {
        if (::composerView.isInitialized) composerView.prefillDraft(draft, requestFocus = true)
    }

    private fun showToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showChatPage() {
        showPage(MainTab.CHAT.index)
    }

    private fun setTopicTitle(title: String?) {
        if (::topBarView.isInitialized) topBarView.setTopicTitle(title)
    }

    private fun refreshHeaderStatus() {
        refreshTopBarStatus()
    }

    private fun renderTimeline(sessionId: String, messages: List<ChatMessage>) {
        if (!::timelineSection.isInitialized || previewTimelineSeeded) return
        timelineSection.renderMessages(sessionId, messages)
    }

    private fun renderDrawerSessions(activeSessionId: String, sessions: List<ChatSession>) {
        if (!::drawerView.isInitialized) return
        drawerView.renderSessions(sessions, activeSessionId)
        if (::topBarView.isInitialized) {
            topBarView.setTopicTitle(sessions.firstOrNull { it.sessionId == activeSessionId }?.title)
        }
    }

    private fun renderSearchResults(keyword: String, hits: List<ChatSearchHit>) {
        if (::drawerView.isInitialized) drawerView.renderSearchResults(keyword, hits)
    }

    internal fun refreshExecutionTraces() {
        if (!isDestroyed && ::timelineSection.isInitialized) timelineSection.refreshExecutionTraces()
    }

    internal fun onTimelineChanged(sessionId: String) {
        if (isDestroyed) return
        refreshTopBarStatus()
        if (runtime.activeChatSessionId == sessionId) chatSessionUiController.reloadChatTimelineAsync()
    }

    internal fun hideSoftKeyboard() {
        val focused = currentFocus
        val token = focused?.windowToken ?: window.decorView.windowToken
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(token, 0)
        if (::composerView.isInitialized) composerView.clearInputFocus() else focused?.clearFocus()
    }

    private fun cycleThinkingModeFromComposer() = chatComposerController.cycleThinkingModeFromComposer()

    private fun resetThinkingModeFromComposer() = chatComposerController.resetThinkingModeFromComposer()

    private fun insertToolDraft(prefix: String) {
        val current = composerDraft()
        val next = HorizonInteraction.draft(current, prefix)
        if (current == next && !current.startsWith(prefix)) {
            showToast("输入框里还有内容，已保留草稿")
            return
        }
        prefillComposerDraft(next)
    }

    private fun showPageReader(safety: Boolean) {
        val title = if (safety) "防诈体检" else "读懂当前页面"
        if (!runtime.accessibilityConnected()) {
            panelDialog().setTitle(title).setMessage("需要 Abel 无障碍服务读取目标页。开启后，回到这里再试。")
                .setPositiveButton("去开启") { _, _ -> settingsPanel.openCareSettingsPage(AccessibilityKeepAliveGuide.Page.ACCESSIBILITY) }
                .setNegativeButton("取消", null).showThemed()
            return
        }
        val detail = if (safety) "将回到上一应用并检查页面上的风险提示。请先确认上一页是你要检查的页面。"
            else "回到上一应用后，先确认页面，再点侧边栏的「分析当前页」。分析时页面内容会发给所选模型。"
        panelDialog().setTitle(title).setMessage(detail)
            .setPositiveButton(if (safety) "回去检查" else "回到上一页") { _, _ ->
                val generation = emergencyStopBus.dispatchGeneration()
                when {
                    generation == null -> showToast("请先解除急停")
                    !runtime.accessibilityConnected() -> showToast("无障碍服务已断开，请重新开启")
                    runtime.guiTeachingRecorder.isRecording -> showToast("请先结束示教，再查看页面")
                    safety -> inspectPreviousPage()
                    !EmergencyStopCapsule.openReaderPanel() -> showToast("侧边栏不可用，请在设置中开启后重试")
                    else -> emergencyStopBus.withSyncDispatchGuard(generation) {
                        if (!moveTaskToBack(true)) {
                            EmergencyStopCapsule.resetPanel()
                            showToast("请先打开目标页面，再点侧边栏的「分析当前页」")
                        }
                    }
                }
            }.setNegativeButton("取消", null).showThemed()
    }

    private fun showAllTools() {
        if (isDestroyed || isFinishing || runtime.elderCare) return
        hideSoftKeyboard()
        HorizonToolSheet(this, mainDialogHost.palette()).show(
            host = mainDialogHost,
            prices = control.canUsePriceComparison,
            developer = control.developerToolsEnabled,
            meetingRecording = runtime.meetingMinutes.snapshot().isActive,
            choose = ::openHorizonTool,
        )
    }

    private fun openHorizonTool(tool: HorizonTool) {
        if (isDestroyed || isFinishing || runtime.elderCare || composerView.currentState.mode != ComposerMode.TYPING) return
        if (!tool.permitted(runtime.elderCare, control.canUsePriceComparison, control.developerToolsEnabled)) {
            showToast("当前模式未开放此工具")
            return
        }
        runtime.emitFeedbackCue(MarsFeedbackCue.MICRO_DETENT)
        when (tool) {
            HorizonTool.SCREEN -> showPageReader(false)
            HorizonTool.SAFETY -> showPageReader(true)
            HorizonTool.REPORT -> insertToolDraft(HorizonInteraction.REPORT)
            HorizonTool.LIBRARY -> showKnowledgeBaseDialog()
            HorizonTool.NOTES -> if (runtime.meetingMinutes.snapshot().isActive) {
                panelDialog().setTitle("会议录音进行中").setMessage("结束录音并生成会议纪要？")
                    .setPositiveButton("结束并生成") { _, _ ->
                        if (runtime.meetingMinutes.snapshot().isActive) toggleMeetingMinutesFromMenu()
                    }.setNegativeButton("继续录音", null).showThemed()
            } else toggleMeetingMinutesFromMenu()
            HorizonTool.PRICES -> if (control.canUsePriceComparison) showPage(MainTab.PRICE_COMPARISON.index)
            HorizonTool.REMOTE -> if (runtime.remoteAuditedNodeRouteEnabled()) {
                insertToolDraft(HorizonInteraction.REMOTE)
            } else settingsPanel.showAuditedNodeConfig()
            HorizonTool.FILES -> workspacePanel.browse()
            HorizonTool.TEACH -> chatSessionUiController.openGuiTeachingDialog()
            HorizonTool.SEARCH -> runQuickSlashAction(QuickSlashAction.RESEARCH)
            HorizonTool.PLAN -> runQuickSlashAction(QuickSlashAction.PLAN)
            HorizonTool.SHORTCUTS -> showQuickSlashDialog()
            HorizonTool.SETTINGS -> showPage(MainTab.SETTINGS.index)
            HorizonTool.AUDIT -> showPage(MainTab.AUDIT.index)
            HorizonTool.QUANT -> showPage(MainTab.QUANT.index)
            HorizonTool.SANDBOX -> showPage(MainTab.SANDBOX.index)
            HorizonTool.WORKSTATION -> showPage(MainTab.WORKSTATION.index)
        }
    }

    private fun showQuickSlashDialog() {
        val meetingActive = runtime.meetingMinutes.snapshot().isActive
        val actions = quickSlashActions(control.developerToolsEnabled, elderUi)
        val builder = panelDialog().setTitle("办公与快捷操作")
        val adapter = object : ArrayAdapter<QuickSlashAction>(builder.context, 0, actions) {
            override fun areAllItemsEnabled() = false
            override fun isEnabled(position: Int) = !actions[position].locked(elderUi)
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val action = actions[position]
                val palette = themeController.palette(resources.configuration)
                return (convertView as? TextView ?: TextView(context)).apply {
                    text = if (action == QuickSlashAction.MEETING && meetingActive) "结束会议录音并生成纪要" else action.displayLabel(elderUi)
                    isEnabled = !action.locked(elderUi)
                    alpha = if (isEnabled) 1f else 0.4f
                    textSize = if (elderUi) 23f else MarsType.BODY_SP
                    minHeight = dp(if (elderUi) 56 else MarsDimens.MIN_TOUCH_TARGET_DP)
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(dp(14), dp(8), dp(14), dp(8))
                    setTextColor(palette.textPrimary)
                    MarsLegacyPanelStyler.mark(this, MarsLegacyPanelStyler.Role.PRIMARY_TEXT)
                    background = MarsLegacyPanelStyler.ripple(
                        palette,
                        MarsLegacyPanelStyler.rounded(context, palette.surfaceElevated, palette.borderSubtle, 10),
                    )
                }
            }
        }
        builder.setAdapter(adapter) { _, index -> runQuickSlashAction(actions[index]) }
            .showThemed(developerSensitive = true)
    }

    private fun runQuickSlashAction(action: QuickSlashAction) {
        if (action.locked(runtime.elderCare)) return
        composerView.clearStandaloneSlashDraft()
        composerView.setPlusActionPanelVisible(false)
        if (!action.isAvailable(control.developerToolsEnabled, runtime.elderCare)) return
        when (action) {
            QuickSlashAction.SWARM -> insertToolDraft("/swarm ")
            QuickSlashAction.PLAN -> insertToolDraft("/plan ")
            QuickSlashAction.DEEP -> insertToolDraft("/deep ")
            QuickSlashAction.FAST -> insertToolDraft("/fast ")
            QuickSlashAction.MEETING -> toggleMeetingMinutesFromMenu()
            QuickSlashAction.KNOWLEDGE_BASE -> showKnowledgeBaseDialog()
            QuickSlashAction.WEEKLY_REPORT -> generateWeeklyReportAsync()
            QuickSlashAction.RESEARCH -> insertToolDraft(HorizonInteraction.SEARCH)
            QuickSlashAction.MARKET_ANALYST -> insertToolDraft(AnalystCommand.NAME)
            QuickSlashAction.PREFERENCES -> chatSessionUiController.openSoulArchiveDialog()
            QuickSlashAction.NEW_CHAT -> chatSessionUiController.createInstantNewChatSession()
            QuickSlashAction.WORKSTATION_MODE -> showWorkstationModeDialog()
            QuickSlashAction.WEBHOOK -> showWebhookConfigDialog()
        }
    }

    private fun developerShortcutsEnabled() =
        showDeveloperEntries(control.developerToolsEnabled, runtime.elderCare)

    private fun workstationModeSwitchEnabled() = !runtime.elderCare

    private fun showWorkstationModeDialog() {
        if (!workstationModeSwitchEnabled()) return
        val current = runtime.workstationController.currentExecutionMode()
        val modes = org.mobileagent.v2.app.terminal.WorkstationExecutionMode.entries
        val labels = modes.map { mode ->
            val mark = if (mode == current) "✓ " else ""
            "$mark${mode.labelZh} — ${mode.shortDescriptionZh}"
        }
        panelDialog()
            .setTitle("工作站执行模式")
            .setThemedItems(labels) { idx ->
                if (!workstationModeSwitchEnabled()) return@setThemedItems
                val chosen = modes.getOrNull(idx) ?: return@setThemedItems
                runtime.workstationController.setExecutionMode(chosen)
                Toast.makeText(this, "已切换至 ${chosen.labelZh}", Toast.LENGTH_SHORT).show()
            }
            .showThemed(developerSensitive = false)
    }

    private fun showOfficeRewriteDialog(message: ChatMessage) =
        officeToolsUiController.showOfficeRewriteDialog(message)

    private fun showOfficeExportDialog(message: ChatMessage) =
        officeToolsUiController.showOfficeExportDialog(message)

    private fun toggleMeetingMinutesFromMenu() = officeToolsUiController.toggleMeetingMinutesFromMenu()

    private fun showKnowledgeBaseDialog() = officeToolsUiController.showKnowledgeBaseDialog()

    private fun importDocumentToKnowledgeBaseAsync(uri: Uri) =
        officeToolsUiController.importDocumentToKnowledgeBaseAsync(uri)

    private fun generateWeeklyReportAsync() = officeToolsUiController.generateWeeklyReportAsync()

    private fun showWebhookConfigDialog() = officeToolsUiController.showWebhookConfigDialog()

    private fun showStatusHealthDialog() {
        runtime.runIo {
            val summary = runCatching {
                val settings = runtime.config.load()
                val snap = runtime.budgetGuard(settings).snapshot(mode1.lastTaskId.ifBlank { "today" })
                val a11y = runtime.accessibilityHealth.state().label
                val overlay = if (Settings.canDrawOverlays(this)) "已授权" else "未授权"
                buildString {
                    appendLine("无障碍控机服务：$a11y")
                    appendLine("悬浮窗权限：$overlay")
                    appendLine("后台网页研究任务：${runtime.activeWebResearchCount()} 个")
                    appendLine("今日 Token 消耗：${snap.dailyTokens} / ${settings.dailyTokenLimit}")
                    append("今日步数消耗：${snap.dailySteps} / ${settings.dailyStepLimit}")
                }
            }.getOrDefault("暂无法读取健康与预算快照。")
            mainHandler.post {
                if (isDestroyed) return@post
                panelDialog()
                    .setTitle("引擎健康与今日预算")
                    .setMessage(summary)
                    .setPositiveButton("确定", null)
                    .setNeutralButton("进入设置") { _, _ -> showPage(MainTab.SETTINGS.index) }
                    .showThemed()
            }
        }
    }

    private fun showVariantControlSheet() {
        if (isDestroyed || !::variantSessionController.isInitialized) return
        val sheet = MarsVariantControlSheetView(this).apply {
            onResetToGeneral = {
                runtime.submitLatestTrajectoryFeedback(org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE, "general")
                variantSessionController.resetToGeneral()
                Toast.makeText(this@MainActivity, "已切回通用模式", Toast.LENGTH_SHORT).show()
            }
            onToggleLock = { nextLocked ->
                variantSessionController.setLocked(nextLocked)
                Toast.makeText(
                    this@MainActivity,
                    if (nextLocked) "已锁定当前专精" else "已恢复自动专精切换",
                    Toast.LENGTH_SHORT,
                ).show()
            }
            onConfirmPromotion = { suggestion ->
                runtime.submitLatestTrajectoryFeedback(org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.PROMOTION_CONFIRMED, suggestion.candidateManifest.variantId)
                variantSessionController.confirmPromotion(suggestion)
                Toast.makeText(this@MainActivity, "已固化为常驻变体", Toast.LENGTH_SHORT).show()
            }
            onDismissPromotion = { variantId ->
                variantSessionController.dismissPromotion(variantId)
            }
            onSelectSeedVariant = { variantId ->
                runtime.submitLatestTrajectoryFeedback(org.mobileagent.v2.app.trajectory.TrajectoryFeedbackType.MANUAL_VARIANT_OVERRIDE, variantId)
                variantSessionController.selectVariant(variantId, lock = false)
            }
            onRollbackPromoted = { variantId ->
                variantSessionController.rollbackPromotedVariant(variantId)
            }
            onDeletePromoted = { variantId ->
                variantSessionController.deletePromotedVariant(variantId)
            }
            onRetryRefresh = {
                variantSessionController.refresh()
            }
        }
        activeVariantSheet = sheet
        sheet.render(variantSessionController.currentSnapshot(), themeController.palette(resources.configuration))
        panelDialog()
            .setView(ScrollView(this).apply { addView(sheet) })
            .setPositiveButton("关闭", null)
            .showThemed(onDismiss = { if (activeVariantSheet === sheet) activeVariantSheet = null })
    }

    private fun plusQuickTools(): List<HorizonTool> {
        if (runtime.elderCare) return emptyList()
        val core = listOf(
            HorizonTool.SCREEN, HorizonTool.NOTES, HorizonTool.REPORT, HorizonTool.TEACH,
        )
        val optional = buildList {
            if (control.developerToolsEnabled) addAll(listOf(HorizonTool.AUDIT, HorizonTool.QUANT, HorizonTool.WORKSTATION, HorizonTool.SANDBOX))
        }
        return (core + optional).filter {
            it.permitted(runtime.elderCare, control.canUsePriceComparison, control.developerToolsEnabled)
        }
    }

    private fun showAttachmentPicker() {
        panelDialog().setThemedItems(ChatAttachmentPicker.entries.map { it.label }) { index ->
            launchChatAttachment(ChatAttachmentPicker.entries[index])
        }.showThemed()
    }

    private fun launchChatAttachment(choice: ChatAttachmentPicker) {
        if (choice == ChatAttachmentPicker.CAMERA) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                launchChatCamera()
            } else {
                requestChatCameraPermission.launch(Manifest.permission.CAMERA)
            }
            return
        }
        val launcher = if (choice == ChatAttachmentPicker.IMAGE) openChatImage else openChatFile
        val intent = choice.intent()
        runCatching { launcher.launch(intent) }.recoverCatching { error ->
            if (choice == ChatAttachmentPicker.IMAGE && intent.action != Intent.ACTION_GET_CONTENT &&
                (error is ActivityNotFoundException || error is SecurityException)
            ) {
                launcher.launch(ChatAttachmentPicker.imageFallbackIntent())
            } else {
                throw error
            }
        }.onFailure {
            Toast.makeText(this, "无法打开系统文件选择器。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun launchChatCamera() {
        runCatching { pendingCameraFile?.delete() }
        pendingCameraFile = null
        pendingCameraUri = null
        val target = runCatching { ChatAttachmentPicker.createCameraCaptureTarget(this) }.getOrElse {
            Toast.makeText(this, "无法准备相机临时文件。", Toast.LENGTH_SHORT).show()
            return
        }
        val (file, uri) = target
        pendingCameraFile = file
        pendingCameraUri = uri
        runCatching { takeChatPhoto.launch(uri) }.onFailure {
            runCatching { file.delete() }
            pendingCameraFile = null
            pendingCameraUri = null
            Toast.makeText(this, "无法打开系统相机。", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadChatAttachment(picker: ChatAttachmentPicker, uri: Uri?, cleanupFile: File? = null) {
        if (uri == null) {
            runCatching { cleanupFile?.delete() }
            return
        }
        val context = applicationContext
        val selection = Any()
        runtime.pendingChatAttachment = selection
        composerView.setAttachmentLoading(true)
        runtime.runChatIo {
            val result = try {
                runCatching { picker.read(context, uri) }
            } finally {
                runCatching { cleanupFile?.delete() }
            }
            runtime.taskHandler.post {
                if (runtime.pendingChatAttachment !== selection) return@post
                runtime.pendingChatAttachment = null
                val foreground = runtime.mode1.activity?.takeUnless { it.isDestroyed }
                result.onSuccess { attachment ->
                    runtime.chatAttachmentDraft = attachment
                    foreground?.composerView?.setAttachment(attachment)
                }.onFailure {
                    if (foreground == null) return@onFailure
                    foreground.composerView.setAttachmentLoading(false)
                    val message = (it as? IllegalArgumentException)?.message ?: "无法读取附件，请重新选择。"
                    Toast.makeText(foreground, message, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun panelDialog(): AlertDialog.Builder = mainDialogHost.panelDialog()

    private fun AlertDialog.Builder.setThemedItems(labels: List<String>, onClick: (Int) -> Unit): AlertDialog.Builder =
        mainDialogHost.setThemedItems(this, labels, onClick)

    private fun AlertDialog.Builder.showThemed(
        developerSensitive: Boolean = false,
        onDismiss: (() -> Unit)? = null,
    ): AlertDialog = mainDialogHost.showThemed(this, developerSensitive, onDismiss)

    private fun startCloudTask(
        goal: String,
        sandbox: Boolean,
        attachment: ChatAttachment? = null,
        retry: ChatMessage? = null,
    ) = taskDispatchCoordinator.startCloudTask(goal, sandbox, attachment, retry)

    private fun openWebResearchInApp(query: String, sessionId: String) =
        taskDispatchCoordinator.openWebResearchInApp(query, sessionId)

    private fun guiRejectionMessage(): String = taskDispatchCoordinator.guiRejectionMessage()

    private fun startLocalApproval() = taskDispatchCoordinator.startLocalApproval()

    private fun refreshAuditIfVisible() {
        if (activeTab == MainTab.AUDIT) {
            taskPanels.refreshAudit()
            styleLegacyPage(MainTab.AUDIT)
        }
    }

    private fun triggerStop() {
        emergencyStopBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
    }

    private fun stopActiveTextGeneration() {
        val sessionId = runtime.activeChatSessionId ?: return
        val stopped = runtime.stopStreamingTextGeneration(sessionId)
        refreshTopBarStatus()
        if (stopped) chatSessionUiController.reloadChatTimelineAsync()
    }

    private fun openOverlaySettings() {
        val outcome = OemCheckupNavigator.launchActionWithFallbackOnAndroid(
            this,
            OemCheckupNavigator.overlayPermissionSpec(packageName),
        )
        settingsPanel.showCheckupFeedback(outcome.detail)
    }

    private fun requestNotificationPermission() {
        if (WorkstationNotificationGuard.inspect(this) == NotificationPermissionState.REQUESTABLE_RUNTIME &&
            Build.VERSION.SDK_INT >= WorkstationNotificationGuard.RUNTIME_NOTIFICATION_API
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            runCatching {
                startActivity(WorkstationNotificationGuard.buildAppNotificationSettingsIntent(this))
            }.onFailure {
                val outcome = OemCheckupNavigator.launchActionWithFallbackOnAndroid(
                    this,
                    OemCheckupNavigator.appDetailsSpec(packageName),
                )
                settingsPanel.showCheckupFeedback(outcome.detail)
            }
        }
    }

    private fun requestCoarseLocation(goal: String? = null): Boolean {
        if (!resumed || requestingCoarseLocation ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) return false
        val preferences = getSharedPreferences("mars_location", MODE_PRIVATE)
        if (preferences.getBoolean(KEY_COARSE_LOCATION_REQUESTED, false)) return false

        pendingLocationGoal = goal
        requestingCoarseLocation = true
        return try {
            coarseLocationPermission.launch(Manifest.permission.ACCESS_COARSE_LOCATION)
            preferences.edit().putBoolean(KEY_COARSE_LOCATION_REQUESTED, true).apply()
            true
        } catch (_: IllegalStateException) {
            pendingLocationGoal = null
            requestingCoarseLocation = false
            false
        }
    }

    private fun openLocationPermission() {
        if (!requestingCoarseLocation && !requestCoarseLocation()) {
            OemCheckupNavigator.launchActionWithFallbackOnAndroid(this, OemCheckupNavigator.appDetailsSpec(packageName))
        }
    }

    private class InsetBandsDrawable(
        private var topColor: Int,
        private var bottomColor: Int,
    ) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint()
        private var topInsetPx = 0
        private var bottomInsetPx = 0

        fun setColors(top: Int, bottom: Int) {
            if (topColor == top && bottomColor == bottom) return
            topColor = top
            bottomColor = bottom
            invalidateSelf()
        }

        fun setInsets(top: Int, bottom: Int) {
            if (topInsetPx == top && bottomInsetPx == bottom) return
            topInsetPx = top
            bottomInsetPx = bottom
            invalidateSelf()
        }

        override fun draw(canvas: android.graphics.Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0f || h <= 0f) return
            if (topInsetPx > 0) {
                paint.color = topColor
                canvas.drawRect(0f, 0f, w, topInsetPx.toFloat(), paint)
            }
            paint.color = bottomColor
            canvas.drawRect(0f, topInsetPx.toFloat(), w, h, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) { paint.colorFilter = cf }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = android.graphics.PixelFormat.OPAQUE
    }

    companion object {
        const val EXTRA_TOGGLE_VOICE = "v2_extra_toggle_voice"
        const val EXTRA_EDGE_TASK_TEXT = "v2_extra_edge_task_text"
        private const val KEY_ACTIVE_TAB = "v2_active_tab"
        private const val KEY_CHAT_GOAL_DRAFT = "v2_chat_goal_draft"
        private const val KEY_PENDING_LOCATION_GOAL = "v2_pending_location_goal"
        private const val KEY_REQUESTING_COARSE_LOCATION = "v2_requesting_coarse_location"
        private const val KEY_COARSE_LOCATION_REQUESTED = "coarse_location_requested"
        private const val KEY_WORKSTATION_INPUT_DRAFT = "v2_workstation_input_draft"
        private const val KEY_PRICE_COMPARE_DRAFT = "v2_price_compare_draft"
        private const val KEY_PRICE_COMPARE_EXPANDED = "v2_price_compare_expanded"
    }
}
