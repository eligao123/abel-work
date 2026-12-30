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
import org.mobileagent.v2.app.managed.ManagedPhoneCopy
import org.mobileagent.v2.app.managed.ManagedPhonePrefsStore
import org.mobileagent.v2.app.video.VideoGalleryExporter
import org.mobileagent.v2.app.video.VideoStudioManagerDialog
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
import org.mobileagent.v2.app.ui.widget.ButtonState
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.MarsSegmentedControlView
import org.mobileagent.v2.app.ui.widget.SpringStateButton
import org.mobileagent.v2.app.ui.widget.marsIcon
import org.mobileagent.v2.app.ui.motion.MarsMotionKit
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

internal const val SETTINGS_MIN_TOUCH_TARGET_DP = 48

internal fun isPasswordInputType(type: Int): Boolean = when (type and InputType.TYPE_MASK_CLASS) {
    InputType.TYPE_CLASS_TEXT -> when (type and InputType.TYPE_MASK_VARIATION) {
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        -> true
        else -> false
    }
    InputType.TYPE_CLASS_NUMBER -> (type and InputType.TYPE_MASK_VARIATION) == InputType.TYPE_NUMBER_VARIATION_PASSWORD
    else -> false
}

internal fun formatModelPoolRowSummary(profile: ModelPoolProfile): String {
    val full = ModelPoolSettingsPolicy.formatProfileSummary(profile)
    val trimmed = full.removePrefix("主配置 · ")
    val masked = profile.maskedApiKey()
    val compactMask = masked.removePrefix("已配置 ").trim().ifEmpty { masked }
    return if (compactMask == masked) trimmed else trimmed.replaceFirst(masked, compactMask)
}

internal data class SettingsAdvancedFoldState(val expanded: Boolean = false) {
    fun toggle() = copy(expanded = !expanded)
}

internal fun LinearLayout.addSettingsAdvancedFold(title: String, content: View) {
    var state = SettingsAdvancedFoldState()
    val toggle = Button(context).apply {
        textSize = 14f
        minHeight = context.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        gravity = Gravity.START or Gravity.CENTER_VERTICAL
        setPaddingRelative(context.dp(12), context.dp(6), context.dp(12), context.dp(6))
        MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
    }
    fun render() {
        val action = if (state.expanded) "收起" else "展开"
        toggle.text = "$title（$action）"
        content.visibility = if (state.expanded) View.VISIBLE else View.GONE
    }
    toggle.setOnClickListener {
        state = state.toggle()
        render()
    }
    render()
    addView(toggle)
    addView(content, LinearLayout.LayoutParams(-1, -2).apply { topMargin = context.dp(6) })
}

internal class SettingsPanelSection(
    internal val activity: Activity,
    internal val runtime: TaskRuntime,
    internal val mainHandler: Handler,
    internal val panelData: TaskPanelData,
    internal val theme: MarsThemeController,
    internal val openSoulArchive: () -> Unit,
    internal val openPersonaDocument: () -> Unit,
    internal val openOfflineAsrZip: (String) -> Unit,
    internal val openCamPlusZip: () -> Unit,
    internal val requestEnrollmentMicPermission: () -> Unit,
    internal val openOverlaySettings: () -> Unit,
    internal val requestNotificationPermission: () -> Unit,
    internal val openLocationPermission: () -> Unit,
    internal val openWorkspace: () -> Unit,
    internal val onSandboxHalted: () -> Unit,
    internal val onExperienceChanged: (MarsExperienceMode) -> Unit,
    internal val onCloudConfigChanged: (EncryptedConfigStore.CloudSettings) -> Unit,
    internal val authorizeTrustedHostChange: (String, (Boolean) -> Unit) -> Unit = { _, onDecision -> onDecision(false) },
    internal val onRequestFullExit: () -> Unit = {},
    internal val abelWorkTunnelControllerProvider: (() -> AbelWorkTunnelController)? = null,
    internal val onOpenAbelWorkTunnelDialog: (() -> Unit)? = null,
    internal val onImportLocalGguf: (() -> Unit)? = null,
    internal val onPickNeuralTtsZip: ((String) -> Unit)? = null,
    internal val openManagedPhoneDialog: (() -> Unit)? = null,
    internal val onImportVideoAssets: (() -> Unit)? = null,
    internal val onCreateVideoFromPrompt: ((String) -> Unit)? = null,
) {
    internal var palette = theme.palette()
    internal val root = column()
    internal val cardsBySection = linkedMapOf<MarsSettingsSection?, MutableList<LinearLayout>>()
    internal val rowsBySection = linkedMapOf<MarsSettingsSection?, MutableList<SettingRow>>()
    internal var buildingSection: MarsSettingsSection? = null
    internal val sectionRegistry = LazySectionRegistry<MarsSettingsSection, LinearLayout>()
    internal val paletteTracker = SectionPaletteVersionTracker<MarsSettingsSection>()
    internal var agyAcpCard: LinearLayout? = null
    internal var localModelCard: LinearLayout? = null
    internal var modelPoolCard: LinearLayout? = null
    internal var modelPool = ModelPoolConfig()
    internal var modelPoolLoaded = false
    internal var modelPoolError: String? = null
    internal lateinit var modelPoolStatusText: TextView
    internal lateinit var modelPoolProfilesBox: LinearLayout
    internal lateinit var modelPoolSlotsBox: LinearLayout
    internal lateinit var addPoolProfileAction: TextView
    internal val categoryRows = linkedMapOf<MarsSettingsSection, MenuCategoryRow>()
    internal lateinit var homeView: LinearLayout
    internal val modelActions = mutableListOf<View>()
    internal var layout = MarsSettingsLayoutState(activeSection = null, apiCredentialsExpanded = false)
    internal var proactiveIdCounter = 0
    var onNavigationChanged: ((MarsSettingsSection?) -> Unit)? = null
    internal var cloud = EncryptedConfigStore.CloudSettings()
    internal var profile = cloud.providerSettings()
    internal var candidates = ModelCandidates()
    internal var ready = false
    internal var busy = false
    internal var inspecting = false
    internal var connectionRequest = 0L
    internal var connection = Connection.UNCHECKED
    internal var worldStatsRefresh = 0
    internal var cachedStorageBrief: String = "点击体检 / 0-Token 清理"
    internal var otaInProgress = false
    internal var deferredOtaApk: File? = null
    internal var deferredOtaPromptShowing = false
    internal var diagnosticsInProgress = false
    internal var trajectorySwitch: Switch? = null
    internal var trajectoryStats: TextView? = null

    internal lateinit var updateRow: MenuCategoryRow
    internal var managedPhoneRow: MenuCategoryRow? = null
    internal lateinit var otaSourceRow: MenuCategoryRow
    internal lateinit var uploadDiagnosticsRow: MenuCategoryRow
    internal lateinit var marsOpsConfigRow: MenuCategoryRow
    internal lateinit var auditedNodeConfigRow: MenuCategoryRow
    internal lateinit var abelWorkTunnelRow: MenuCategoryRow
    internal lateinit var webSearchConfigRow: MenuCategoryRow
    internal val updateCategoryRows = mutableListOf<MenuCategoryRow>()
    internal val developerOnlyHomeItems = mutableListOf<Pair<View, View?>>()
    internal lateinit var providerRow: SettingRow
    internal lateinit var primaryModelRow: SettingRow
    internal lateinit var credentialsRow: SettingRow
    internal lateinit var missingKeyBanner: TextView
    internal lateinit var shortcutRow: SettingRow
    internal lateinit var slowModelRow: SettingRow
    internal lateinit var cascadeModelRow: SettingRow
    internal lateinit var realtimeModelRow: SettingRow
    internal lateinit var effortRow: SettingRow
    internal lateinit var customBudgetRow: SettingRow
    internal lateinit var credentials: LinearLayout
    internal lateinit var developerDetails: LinearLayout
    internal var workstationRemotePanel: WorkstationRemotePanelSection? = null
    internal var abelWorkTunnelController: AbelWorkTunnelController? = null
    internal var sharedAbelWorkTunnelState: AbelWorkTunnelUiState? = null
    internal var abelWorkTunnelListener: ((AbelWorkTunnelUiState) -> Unit)? = null
    internal lateinit var warmSwitch: Switch
    internal lateinit var languageRow: SettingRow
    internal lateinit var voiceRow: SettingRow
    internal lateinit var offlineAsrRow: SettingRow
    internal lateinit var voiceprintSpinner: Spinner
    internal lateinit var voiceprintStatusText: TextView
    internal lateinit var voiceprintProgressBar: ProgressBar
    internal lateinit var voiceprintPrimaryButton: TextView
    internal lateinit var voiceprintUninstallButton: TextView
    internal lateinit var asrSpinner: Spinner
    internal lateinit var asrStatusText: TextView
    internal lateinit var asrProgressBar: ProgressBar
    internal lateinit var asrPrimaryButton: TextView
    internal lateinit var asrUninstallButton: TextView
    internal lateinit var voiceprintEnrollmentBanner: TextView
    internal lateinit var voiceprintGateSwitch: Switch
    internal lateinit var voiceprintEnrollButton: TextView
    internal var selectedVoiceprintModelId: String? = null
    internal var selectedAsrModelId: String? = null
    internal var justUnlockedVoiceprintModelId: String? = null
    internal var lastVoiceprintOptionKeys: List<Pair<String, String>> = emptyList()
    internal var lastAsrOptionKeys: List<Pair<String, String>> = emptyList()
    internal var syncingVoiceprintSpinner = false
    internal var syncingAsrSpinner = false
    internal var currentVoiceModelUi: VoiceModelPickerUiModel? = null
    internal var llmTrustBadge: TextView? = null
    internal var llmCatalogStatusText: TextView? = null
    internal var llmCatalogRevisionText: TextView? = null
    internal var llmCatalogUrlInput: EditText? = null
    internal var llmAllowUnsignedSwitch: Switch? = null
    internal var llmSpinner: Spinner? = null
    internal var llmRecommendedBadge: TextView? = null
    internal var llmMetaText: TextView? = null
    internal var llmProgressBar: ProgressBar? = null
    internal var llmDownloadButton: TextView? = null
    internal var llmCancelButton: TextView? = null
    internal var llmUninstallButton: TextView? = null
    internal var llmActivateButton: TextView? = null
    internal var llmImportButton: TextView? = null
    internal var llmFallbackSpinner: Spinner? = null
    internal var selectedOfflineLlmModelId: String? = null
    internal var lastOfflineLlmOptionKeys: List<Pair<String, String>> = emptyList()
    internal var syncingOfflineLlmSpinner = false
    internal var syncingFallbackModeSpinner = false
    internal var localModelListener: ((LocalModelPackageSnapshot) -> Unit)? = null
    internal var offlinePackListener: ((OfflineVoicePackSnapshot) -> Unit)? = null
    internal var localTtsCard: LinearLayout? = null
    internal var ttsStatusLine: TextView? = null
    internal var ttsProgressBar: ProgressBar? = null
    internal var ttsPrimaryButton: TextView? = null
    internal var ttsOverflowButton: TextView? = null
    internal var selectedNeuralTtsModelId: String? = null
    internal val localModelPackageManager: LocalModelPackageManager by lazy {
        LocalModelPackageManager(
            context = activity,
            marsOpsBaseUrlProvider = { cloud.marsOpsBaseUrl },
            customMirrorPrefixProvider = { MarsControlPrefsStore.load(activity).offlineAsr.modelMirrorPrefix },
            onBeforeModelMutated = { category, modelId ->
                runtime.offlineVoicePackManager.notifyModelPackageMutated(category, modelId)
                if (category == LocalModelCategory.EMBEDDING) {
                    runtime.memoryRuntime.invalidateLocalEmbeddingProvider()
                }
            },
        )
    }
    internal val lastEnrollmentPromptRef = java.util.concurrent.atomic.AtomicReference<CharArray?>(null)
    internal val modelAwareEnrollmentController: VoiceEnrollmentController by lazy {
        VoiceEnrollmentController(
            capture = VoiceEnrollmentCapturePort { prompt, cancellation ->
                lastEnrollmentPromptRef.getAndSet(null)?.fill('\u0000')
                val captured = runtime.approvalAudioCapture.capture(prompt, cancellation)
                if (captured is EnrollmentCaptureResult.Captured) {
                    lastEnrollmentPromptRef.set(prompt.copyOf())
                }
                captured
            },
            text = VoiceEnrollmentTextPort { pcm, cancellation ->
                val savedPrompt = lastEnrollmentPromptRef.getAndSet(null)
                val full = runtime.approvalVoiceModels.acquire { runtime.approvalVoiceSessionRegistry.cancelAll() }
                if (full != null) {
                    savedPrompt?.fill('\u0000')
                    SherpaApprovalVoiceInference(full).use { inference ->
                        val transcript = inference.transcribe(pcm, cancellation) ?: return@use null
                        CharArray(transcript.length) { transcript[it] }
                    }
                } else {
                    val speakerOnly = runtime.approvalVoiceModels.acquireSpeakerOnly {
                        runtime.approvalVoiceSessionRegistry.cancelAll()
                    }
                    if (speakerOnly != null) {
                        speakerOnly.close()
                        savedPrompt
                    } else {
                        savedPrompt?.fill('\u0000')
                        null
                    }
                }
            },
            speaker = object : VoiceEnrollmentSpeakerPort {
                override fun verifiedModel(): ApprovalVoiceSpeakerModel? {
                    val verified = runtime.approvalVoiceModels.acquire { runtime.approvalVoiceSessionRegistry.cancelAll() }
                        ?: runtime.approvalVoiceModels.acquireSpeakerOnly { runtime.approvalVoiceSessionRegistry.cancelAll() }
                        ?: return null
                    return try {
                        ApprovalVoiceSpeakerModel(verified.speakerIdentity, verified.speakerEmbeddingDim)
                    } finally {
                        verified.close()
                    }
                }

                override fun extract(pcm: ShortArray, cancellation: ApprovalVoiceCancellation): FloatArray? {
                    val verified = runtime.approvalVoiceModels.acquire { runtime.approvalVoiceSessionRegistry.cancelAll() }
                        ?: runtime.approvalVoiceModels.acquireSpeakerOnly { runtime.approvalVoiceSessionRegistry.cancelAll() }
                        ?: return null
                    return SherpaApprovalVoiceInference(verified).use { inference ->
                        inference.extract(pcm, cancellation)
                    }
                }
            },
            templates = runtime.voiceTemplateStore,
        )
    }
    internal lateinit var personaRow: SettingRow
    internal lateinit var personaEditor: LinearLayout
    internal lateinit var personaInput: EditText
    internal lateinit var personaSave: TextView
    internal var activePersona = PersonaConfiguration(PersonaPreference.DEFAULT)
    @Volatile private var importRequest = 0L
    internal var selectedPersona = PersonaStyle.WARM_STEADY
    internal lateinit var autonomyLevelRow: SettingRow
    internal lateinit var hideIdleSwitch: Switch
    internal lateinit var islandTuneRow: SettingRow
    internal var activeIslandPreviewDialog: AlertDialog? = null
    internal lateinit var islandNotifSwitch: Switch
    internal lateinit var islandMarsAlertsSwitch: Switch
    internal lateinit var islandSensitiveSwitch: Switch
    internal lateinit var islandNotifAccessStatus: TextView
    internal lateinit var islandAccessibilityStatus: TextView
    internal lateinit var islandAccessibilityAction: TextView
    internal lateinit var accessibilityPermRow: SettingRow
    internal lateinit var batteryPermRow: SettingRow
    internal lateinit var keepAliveCheckupRow: SettingRow
    internal lateinit var overlayPermRow: SettingRow
    internal lateinit var notificationPermRow: SettingRow
    internal lateinit var locationPermRow: SettingRow
    internal lateinit var storageInspectorRow: SettingRow
    internal lateinit var developerSwitch: Switch
    internal lateinit var priceSwitch: Switch
    internal lateinit var fastOrchestratorSwitch: Switch
    internal lateinit var localModelSwitch: Switch
    internal lateinit var flashModelRow: SettingRow
    internal lateinit var flashEffortRow: SettingRow
    internal lateinit var pathwayModeRow: SettingRow
    internal lateinit var pathwayStatsInlineText: TextView
    internal lateinit var orchestrationHintText: TextView
    internal lateinit var localModelStatusText: TextView
    internal lateinit var themeControl: MarsSegmentedControlView
    internal lateinit var taskTokenControl: MarsSegmentedControlView
    internal lateinit var connectionDot: View
    internal lateinit var connectionSummary: TextView
    internal lateinit var connectionResult: TextView
    internal lateinit var modelConnectionDot: View
    internal lateinit var modelConnectionResult: TextView
    internal lateinit var modelCheckButton: SpringStateButton
    internal lateinit var saveAndCheckButton: SpringStateButton
    internal lateinit var modelConfigCard: LinearLayout
    internal lateinit var checkConnection: TextView
    internal lateinit var realtimeEndpoint: TextView
    internal lateinit var baseUrl: EditText
    internal lateinit var apiKey: EditText
    internal lateinit var healthText: TextView
    internal lateinit var worldLedgerStatsText: TextView
    internal lateinit var emergencyText: TextView
    internal lateinit var keyStatus: TextView
    internal lateinit var fastBrainSummaryText: TextView
    internal lateinit var oemCheckupFeedbackText: TextView
    internal lateinit var oemCheckupContainer: LinearLayout

    private fun registerLazySection(section: MarsSettingsSection, builder: () -> LinearLayout) {
        sectionRegistry.register(section) {
            buildingSection = section
            try {
                builder()
            } finally {
                buildingSection = null
            }
        }
    }

    fun currentSection(): MarsSettingsSection? = layout.activeSection

    fun openSection(section: MarsSettingsSection) {
        layout = layout.openSection(section)
        renderActiveNavigation()
    }

    fun resetToHome() {
        if (layout.activeSection != null) {
            layout = layout.navigateUp()
            renderActiveNavigation()
        } else {
            refreshHomeSummaries()
        }
    }

    /** Returns true if a Level 2 section was closed back to Level 1 home. */
    fun handleBackPress(): Boolean {
        if (layout.activeSection == null) return false
        layout = layout.navigateUp()
        renderActiveNavigation()
        return true
    }

    private fun renderActiveNavigation() {
        val active = layout.activeSection
        if (isInitializedOf_homeView()) {
            homeView.visibility = if (active == null) View.VISIBLE else View.GONE
        }
        var createdNow = false
        if (active != null) {
            val (view, created) = sectionRegistry.getOrBuild(active)
            createdNow = created
            if (created) {
                view.visibility = View.GONE
                root.addView(view)
                applySectionPalette(active, view, palette)
                paletteTracker.markSynced(active)
                hydrateNewlyBuiltSection(active)
            } else if (paletteTracker.needsSync(active)) {
                applySectionPalette(active, view, palette)
                paletteTracker.markSynced(active)
            }
        }
        sectionRegistry.builtKeys().forEach { section ->
            sectionRegistry.getOrNull(section)?.visibility = if (section == active) View.VISIBLE else View.GONE
        }
        if (active != null) {
            if (!createdNow) refreshActiveSection(active)
        } else {
            refreshHomeSummaries()
        }
        onNavigationChanged?.invoke(active)
    }

    private fun refreshActiveSection(active: MarsSettingsSection) {
        when (active) {
            MarsSettingsSection.MODEL_ORCHESTRATION -> {
                applyModelOrchestrationCopy(isDeveloperModeEnabled())
                updateMarsOpsRows()
                refreshPathwayInlineStatsAsync()
            }
            MarsSettingsSection.APPEARANCE_ISLAND -> renderDynamicIslandPreferences()
            MarsSettingsSection.SECURITY_STORAGE -> {
                refreshPermissionRows()
                refreshEmergencyStatus()
                refreshStorageBriefAsync()
            }
            MarsSettingsSection.DEVELOPER_DIAGNOSTICS -> refreshAdvanced()
            MarsSettingsSection.VOICE_PERSONA -> {
                renderSpeechSettings()
                refreshVoiceManifestAsync()
            }
        }
    }

    private fun refreshVoiceManifestAsync() {
        localModelPackageManager.refreshManifestFromMarsOpsAsync {
            mainHandler.post {
                if (!activity.isDestroyed && !activity.isFinishing) {
                    renderLocalModelPicker()
                }
            }
        }
    }

    private fun hydrateNewlyBuiltSection(section: MarsSettingsSection) {
        when (section) {
            MarsSettingsSection.MODEL_ORCHESTRATION -> {
                renderControlPreferences()
                syncProfileInputs()
                updateModelRows()
                syncTaskTokenControl()
                updateCustomBudgetRowValue()
                updateMarsOpsRows()
                applyModelBusyState()
                refreshPathwayInlineStatsAsync()
                if (modelPoolLoaded) renderModelPoolCard() else refreshModelPoolAsync()
            }
            MarsSettingsSection.VOICE_PERSONA -> {
                renderPersona()
                renderSpeechSettings()
                refreshVoiceManifestAsync()
            }
            MarsSettingsSection.APPEARANCE_ISLAND -> {
                val control = MarsControlPrefsStore.load(activity)
                if (isInitializedOf_themeControl()) {
                    themeControl.select(MarsSettingsOptions.themes.indexOfFirst { it.first == theme.mode })
                }
                if (isInitializedOf_warmSwitch()) warmSwitch.isChecked = theme.warmNightText
                if (isInitializedOf_hideIdleSwitch()) hideIdleSwitch.isChecked = control.hideEdgeHandleWhenIdle
                renderDynamicIslandPreferences()
            }
            MarsSettingsSection.SECURITY_STORAGE -> {
                renderControlPreferences()
                refreshPermissionRows()
                refreshEmergencyStatus()
                if (isInitializedOf_storageInspectorRow()) storageInspectorRow.setValue(cachedStorageBrief)
                refreshStorageBriefAsync()
                refreshTrajectoryStats()
            }
            MarsSettingsSection.DEVELOPER_DIAGNOSTICS -> {
                renderControlPreferences()
                updateModelRows()
                applyModelBusyState()
                refreshHealth()
                panelData.refreshKeyStatus()
                refreshFastBrainCheckupAsync(forceRescan = false)
                workstationRemotePanel?.refreshAsync()
            }
        }
    }

    fun build(buildVoiceSettingsCard: () -> View): View {
        runtime.voiceTemplateStore.verifiedModelProbe = {
            val verified = runtime.approvalVoiceModels.acquire { runtime.approvalVoiceSessionRegistry.cancelAll() }
            if (verified == null) null else try {
                ApprovalVoiceSpeakerModel(verified.speakerIdentity, verified.speakerEmbeddingDim)
            } finally {
                verified.close()
            }
        }
        root.setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(24))
        buildingSection = null
        homeView = buildHomeView()
        root.addView(homeView)
        registerLazySection(MarsSettingsSection.MODEL_ORCHESTRATION) { buildModelOrchestrationSection() }
        registerLazySection(MarsSettingsSection.VOICE_PERSONA) { buildVoicePersonaSection(buildVoiceSettingsCard) }
        registerLazySection(MarsSettingsSection.APPEARANCE_ISLAND) { buildAppearanceIslandSection() }
        registerLazySection(MarsSettingsSection.SECURITY_STORAGE) { buildSecurityStorageSection() }
        registerLazySection(MarsSettingsSection.DEVELOPER_DIAGNOSTICS) { buildDeveloperDiagnosticsSection() }

        renderControlPreferences()
        updateModelRows()
        refreshPermissionRows()
        refreshHomeSummaries()
        setModelBusy(true)
        applyPalette(palette)
        root.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit

            override fun onViewDetachedFromWindow(v: View) {
                releaseAbelWorkTunnel()
            }
        })
        panelData.loadSettingsAsync { result ->
            if (!canShowMarsOpsUi()) return@loadSettingsAsync
            ready = true
            result.onSuccess { loaded ->
                cloud = loaded
                trajectorySwitch?.isChecked = loaded.trajectoryCollectionEnabled
                showProfile(loaded.providerSettings())
                onCloudConfigChanged(loaded)
            }.onFailure {
                showProfile(cloud.providerSettings())
                showResult("无法读取加密设置，可清除 Key 后重新配置")
            }
            syncTaskTokenControl()
            updateCustomBudgetRowValue()
            setModelBusy(false)
            refreshHomeSummaries()
            refreshPathwayInlineStatsAsync()
            refreshStorageBriefAsync()
            refreshModelPoolAsync()
        }
        return root
    }

    fun openChildSettings() = authorizeCareSettings("子女配置", ::showChildSettings)

    fun openCareSettingsPage(page: AccessibilityKeepAliveGuide.Page) {
        runCatching { activity.startActivity(page.intent(activity.packageName)) }.onFailure {
            Toast.makeText(activity, "请从手机的系统设置打开对应页面。", Toast.LENGTH_LONG).show()
        }
    }

    /** Level 1: One-screen scannable overview of the 5 top-level settings categories. */
    private fun buildHomeView(): LinearLayout = column().apply {
        addView(buildHomeStatusCard(), cardLayout())

        val developerMode = isDeveloperModeEnabled()
        fun addMenuItem(target: LinearLayout, item: View) {
            if (target.childCount > 0) target.addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)))
            target.addView(item)
        }
        fun categoryRow(section: MarsSettingsSection): MenuCategoryRow =
            MenuCategoryRow(
                section.title,
                org.mobileagent.v2.app.ui.input.MarsSettingsPresentation.sectionDescription(section, developerMode),
            ) { openSection(section) }.also { categoryRows[section] = it }

        updateRow = updateCategoryRow("应用更新", "") { showOtaSourceDialog(checkAfterSave = true) }
        abelWorkTunnelRow = updateCategoryRow(AbelWorkTunnelCopy.ENTRY_TITLE, AbelWorkTunnelCopy.UNPAIRED_SUMMARY, ::showAbelWorkTunnelDialog)
        otaSourceRow = updateCategoryRow("应用更新源", "") { showOtaSourceDialog() }
        uploadDiagnosticsRow = updateCategoryRow("上传诊断日志", "", ::confirmDiagnosticsUpload)
        marsOpsConfigRow = updateCategoryRow("Mars Ops 后台配置", "", ::showMarsOpsConfig)
        auditedNodeConfigRow = updateCategoryRow("远程受审工作站", "", ::showAuditedNodeConfig)

        val dailyCard = card("日常高频").apply {
            managedPhoneRow = MenuCategoryRow(
                ManagedPhoneCopy.ENTRY_TITLE,
                managedPhoneSummary(),
                ::openManagedPhoneSettings,
            ).also { addMenuItem(this, it) }
            addMenuItem(
                this,
                MenuCategoryRow(
                    "主动守望与定时任务",
                    "定时帮你留个心 · 有变化才提醒",
                    ::showProactiveWatchersDialog,
                ),
            )
            addMenuItem(
                this,
                MenuCategoryRow(
                    "AI 视频工坊",
                    "文本模型自动生成短视频 · 播放与保存",
                ) {
                    VideoStudioManagerDialog.show(
                        context = activity,
                        store = runtime.memoryRuntime.videoStudioStore,
                        outputDir = VideoGalleryExporter.managedOutputDir(activity),
                        palette = palette,
                        elderCare = runtime.elderCare,
                        assetRepository = runtime.memoryRuntime.videoAssetRepository,
                        cloudConfigProvider = {
                            val loaded = runCatching { runtime.config.load() }.getOrNull()
                            val key = loaded?.apiKey?.trim().orEmpty()
                            val url = loaded?.baseUrl?.trim().orEmpty()
                            if (loaded != null && key.isNotEmpty() && url.isNotEmpty()) {
                                org.mobileagent.v2.app.video.VideoCloudEndpointConfig(baseUrl = url, apiKey = key)
                            } else null
                        },
                        onImportAssets = onImportVideoAssets,
                        videoCloudConfigProvider = {
                            val loaded = runCatching { runtime.config.load() }.getOrNull()
                            loaded?.let {
                                org.mobileagent.v2.app.video.VideoCloudProviderConfig.fromSettings(
                                    presetRaw = it.videoCloudPreset,
                                    baseUrl = it.videoCloudBaseUrl,
                                    model = it.videoCloudModel,
                                    mainApiKey = it.apiKey,
                                    videoApiKey = it.videoCloudApiKey,
                                    reuseMainApiKey = it.videoCloudReuseMainKey,
                                )
                            }
                        },
                        settingsProvider = {
                            val loaded = runCatching { runtime.config.load() }.getOrNull()
                            loaded?.let {
                                org.mobileagent.v2.app.video.VideoStudioCloudSettings(
                                    preset = org.mobileagent.v2.app.video.CloudVideoPreset.parse(it.videoCloudPreset),
                                    baseUrl = it.videoCloudBaseUrl,
                                    model = it.videoCloudModel,
                                    reuseMainApiKey = it.videoCloudReuseMainKey,
                                    hasDedicatedKey = !it.videoCloudApiKey.isNullOrBlank(),
                                    hasMainApiKey = !it.apiKey.isNullOrBlank(),
                                    defaultLook = it.videoDefaultLook,
                                    defaultOverlayFx = it.videoDefaultOverlayFx,
                                )
                            }
                        },
                        defaultLook = runCatching { runtime.config.load() }.getOrNull()?.videoDefaultLook,
                        defaultOverlayFx = runCatching { runtime.config.load() }.getOrNull()?.videoDefaultOverlayFx,
                        onSavePreferences = { look, overlayFx, onDone ->
                            val current = runCatching { runtime.config.load() }.getOrNull()
                            if (current == null) onDone(false, "读取设置失败，请稍后再试") else panelData.saveVideoCloudConfigAsync(
                                preset = current.videoCloudPreset, baseUrl = current.videoCloudBaseUrl, model = current.videoCloudModel,
                                newApiKey = null, clearApiKey = false, reuseMainApiKey = current.videoCloudReuseMainKey,
                                defaultLook = look, defaultOverlayFx = overlayFx,
                            ) { r -> r.fold({ onDone(true, "偏好已保存。") }, { onDone(false, "保存失败：${it.message ?: "请稍后再试"}") }) }
                        },
                        onSaveVideoCloudConfig = { request, onDone ->
                            panelData.saveVideoCloudConfigAsync(
                                preset = request.preset.wireName, baseUrl = request.baseUrl, model = request.model,
                                newApiKey = request.apiKeyInput, clearApiKey = request.clearKey, reuseMainApiKey = request.reuseMainApiKey,
                                defaultLook = request.defaultLook, defaultOverlayFx = request.defaultOverlayFx,
                            ) { r -> r.fold({ onDone(true, "云端视频设置已保存并加密保存在本机。") }, { onDone(false, "保存失败：${it.message ?: "请检查填写内容"}") }) }
                        },
                        neuralTtsStatusProvider = ::describeNeuralTtsStatus,
                        onOpenNeuralTtsManager = ::showNeuralTtsPackDialog,
                        onCreateFromPrompt = onCreateVideoFromPrompt,
                    )
                },
            )
            addMenuItem(this, updateRow)
        }
        addView(dailyCard, cardLayout())

        val lookCard = card("外观与语音").apply {
            addMenuItem(this, categoryRow(MarsSettingsSection.VOICE_PERSONA))
            addMenuItem(this, categoryRow(MarsSettingsSection.APPEARANCE_ISLAND))
            addMenuItem(this, row("开启关怀模式") {
                val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("开启关怀模式")
                    .setMessage("主页将显示大字和语音快捷操作。标准模式的语音和交流设置会保留。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("开启") { _, _ -> onExperienceChanged(MarsExperienceMode.ELDER_CARE) }
                showSettingsConfirmation(builder)
            })
        }
        addView(lookCard, cardLayout())

        val safetyCard = card("安全与连接").apply {
            addMenuItem(this, categoryRow(MarsSettingsSection.MODEL_ORCHESTRATION))
            addMenuItem(this, categoryRow(MarsSettingsSection.SECURITY_STORAGE))
            addMenuItem(this, abelWorkTunnelRow)
            addMenuItem(this, categoryRow(MarsSettingsSection.DEVELOPER_DIAGNOSTICS))
            developerOnlyHomeItems.clear()
            // Mars Ops & legacy HTTPS audited host are now unified inside the Abel Work dialog.
            listOf(otaSourceRow, uploadDiagnosticsRow).forEach { settingRow ->
                val divider = dividerView().also { addView(it, LinearLayout.LayoutParams(-1, activity.dp(1))) }
                addView(settingRow)
                developerOnlyHomeItems.add(settingRow to divider)
            }
            updateMarsOpsRows()
        }
        addView(safetyCard, cardLayout())
    }

    private fun managedPhoneSummary(): String {
        if (runtime.elderCare) return ManagedPhoneCopy.ELDER_CARE_LOCK_SUMMARY
        val config = ManagedPhonePrefsStore.load(activity)
        return ManagedPhoneCopy.plainTierSummary(config.tier, config.expiresAtMs, System.currentTimeMillis())
    }

    internal fun openModelSetup() {
        layout = layout.copy(apiCredentialsExpanded = true)
        renderFolds()
        openSection(MarsSettingsSection.MODEL_ORCHESTRATION)
    }

    private fun openManagedPhoneSettings() {
        refreshManagedPhoneRow()
        if (runtime.elderCare) return
        val open = openManagedPhoneDialog ?: return
        open()
        refreshManagedPhoneRow()
    }

    internal fun refreshManagedPhoneRow() {
        val row = managedPhoneRow ?: return
        row.setSummary(managedPhoneSummary())
        row.setRowEnabled(!runtime.elderCare)
    }

    /** MainActivity pushes shared-controller snapshots here so the settings row stays in sync. */

    /** Level 2 - Section 1: Models, API credentials, L3/L2 Think Effort, L1 Pathway, Local Model & Budget. */
    private fun buildAgyAcpSection(): LinearLayout = card("Antigravity ACP 桥接").apply {
        agyAcpCard = this
        addView(text("启用后，聊天输入栏发送的普通文本将交给 ACP 只读聊天。", 13f))
        val address = field(this, "HTTPS 桥接地址", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            hint = "https://bridge.example.com"
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            filters = arrayOf(InputFilter.LengthFilter(2048))
            isSaveEnabled = false
        }
        val token = field(this, "Bearer Token", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            filters = arrayOf(InputFilter.LengthFilter(2048))
            transformationMethod = PasswordTransformationMethod.getInstance()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val enabled = switchRow("启用 ACP 只读聊天", false) {}.apply { isSaveEnabled = false }
        addView(enabled, spaced(8))
        val model = field(this, "ACP 模型（留空使用桥接端默认）", InputType.TYPE_CLASS_TEXT).apply {
            hint = "例如 gemini-4-neon"
            filters = arrayOf(InputFilter.LengthFilter(256))
            isSaveEnabled = false
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        val modelChoices = listOf("默认（桥接端）", "gemini-4-neon", "gemini-4-carbon", "gemini-4-hydrogen", "claude-opus-5-5", "自定义模型 ID…")
        val chooseModel = action("选择 ACP 模型", Role.SECONDARY_ACTION) {
            val current = model.text.toString().trim()
            val selected = when (current) {
                "" -> 0
                in modelChoices -> modelChoices.indexOf(current).coerceAtLeast(0)
                else -> modelChoices.lastIndex
            }
            MarsLegacyPanelStyler.showSingleChoice(activity, palette, "ACP 模型", modelChoices, selected) { index ->
                when (index) {
                    0 -> model.text.clear()
                    modelChoices.lastIndex -> editModelId("ACP 模型 ID", current) { model.setText(it) }
                    else -> model.setText(modelChoices[index])
                }
            }
        }
        addView(chooseModel, spaced(4))
        val status = text("正在加载桥接设置…", 13f, Role.SECONDARY_TEXT).apply {
            minLines = 2
            maxLines = 8
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        var saved = AgyAcpBridgeSettings.DEFAULT
        fun renderSaved() {
            address.setText(saved.baseUrl)
            enabled.isChecked = saved.enabled
            model.setText(saved.model)
            token.text?.clear()
            token.hint = if (saved.configured) "已保存，同一地址留空可保留" else "请输入 Bearer Token"
        }
        fun readFields(): AgyAcpBridgeSettings? = try {
            val endpoint = address.text.toString().trim().takeIf(String::isNotEmpty)
                ?.let(AgyAcpBridgeSettings::requireEndpoint).orEmpty()
            val credential = token.text.toString().ifBlank { saved.token.takeIf { saved.baseUrl == endpoint }.orEmpty() }
            AgyAcpBridgeSettings.create(endpoint, credential, enabled.isChecked, model.text.toString())
        } catch (error: IllegalArgumentException) {
            status.text = error.message ?: "桥接配置无效。"
            null
        }
        lateinit var controls: List<View>
        fun setBusy(busy: Boolean, message: String) {
            controls.forEach { it.isEnabled = !busy }
            status.text = message
        }
        val test = action("测试连接", Role.SECONDARY_ACTION) test@ {
            val proposed = readFields() ?: return@test
            if (!proposed.configured) {
                status.text = "请填写 HTTPS 地址和 Bearer Token。"
                return@test
            }
            setBusy(true, "正在测试 ACP 桥接…")
            runtime.runModelIo {
                val result = AgyAcpBridgeClient.health(proposed)
                mainHandler.post {
                    if (activity.isDestroyed) return@post
                    val message = when (result) {
                        is AgyAcpHealth.Connected -> "连接成功\n允许目录：" +
                            result.allowedDirectories.joinToString("\n").ifBlank { "桥接未报告目录" }
                        is AgyAcpHealth.Failed -> result.failure.message
                    }
                    setBusy(false, message)
                }
            }
        }
        val save = action("保存桥接设置", Role.PRIMARY_ACTION) save@ {
            val proposed = readFields() ?: return@save
            setBusy(true, "正在保存桥接设置…")
            runtime.runModelIo {
                val success = runCatching { runtime.saveAgyAcp(proposed) }.isSuccess
                mainHandler.post {
                    if (activity.isDestroyed) return@post
                    if (success) {
                        saved = proposed
                        renderSaved()
                    }
                    setBusy(false, if (success) "桥接设置已保存。" else "无法保存桥接设置，请稍后重试。")
                }
            }
        }
        addView(test, spaced(8))
        addView(save, spaced(4))
        addView(status, spaced(8))
        controls = listOf(address, token, enabled, model, chooseModel, test, save)
        setBusy(true, "正在加载桥接设置…")
        runtime.runModelIo {
            val loaded = runCatching { runtime.loadAgyAcp() }.getOrNull()
            mainHandler.post {
                if (activity.isDestroyed) return@post
                if (loaded != null) {
                    saved = loaded
                    renderSaved()
                }
                setBusy(false, when {
                    loaded == null -> "无法读取桥接设置。"
                    loaded.configured -> "可测试已保存的桥接。"
                    else -> "填写桥接地址和凭据后测试连接。"
                })
            }
        }
    }

    private fun buildModelPoolSection(): LinearLayout = card("多 Key 模型池与角色槽位").apply {
        addView(text("按角色槽位路由主备 Key，遇 429/5xx/超时自动冷却切换；未配置槽位自动回退默认主档案。", MarsType.CAPTION_SP, Role.HINT))
        modelPoolStatusText = text("正在读取模型池配置…", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        addView(modelPoolStatusText, spaced(6))
        modelPoolProfilesBox = column()
        addView(modelPoolProfilesBox, spaced(6))
        addPoolProfileAction = action("新增备选档案", Role.PRIMARY_ACTION) {
            showEditPoolProfileDialog(existing = null)
        }
        addView(addPoolProfileAction, spaced(8))
        addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)).apply {
            topMargin = activity.dp(10)
            bottomMargin = activity.dp(6)
        })
        addView(text("角色槽位映射", 13f, Role.SECONDARY_TEXT))
        modelPoolSlotsBox = column()
        addView(modelPoolSlotsBox, spaced(4))
        renderModelPoolCard()
    }

    private fun refreshModelPoolAsync() {
        runtime.runIo {
            val result = runCatching { runtime.loadModelPool() }
            mainHandler.post {
                if (!canShowMarsOpsUi()) return@post
                modelPoolLoaded = true
                result.onSuccess { loaded ->
                    modelPool = loaded
                    modelPoolError = null
                }.onFailure {
                    modelPoolError = "无法读取多 Key 模型池配置，请稍后重试。"
                }
                if (isInitializedOf_modelPoolProfilesBox()) renderModelPoolCard()
            }
        }
    }

    private fun saveModelPoolAsync(nextPool: ModelPoolConfig, onDone: ((Boolean, String?) -> Unit)? = null) {
        runtime.runIo {
            val result = runCatching { runtime.saveModelPool(nextPool) }
            mainHandler.post {
                if (!canShowMarsOpsUi()) return@post
                result.onSuccess { saved ->
                    modelPool = saved
                    modelPoolError = null
                    modelPoolLoaded = true
                    runtime.modelPoolRouter.clearAllCooldowns()
                    renderModelPoolCard()
                    onDone?.invoke(true, null)
                }.onFailure { err ->
                    val msg = org.mobileagent.v2.app.variant.VariantSecretGuard.redact(err.message ?: "保存模型池失败")
                    modelPoolError = msg
                    renderModelPoolCard()
                    onDone?.invoke(false, msg)
                }
            }
        }
    }

    private fun renderModelPoolCard() {
        if (!isInitializedOf_modelPoolStatusText() || !isInitializedOf_modelPoolProfilesBox() ||
            !isInitializedOf_modelPoolSlotsBox() || !isInitializedOf_addPoolProfileAction()
        ) return
        val error = modelPoolError
        when {
            !modelPoolLoaded -> {
                MarsLegacyPanelStyler.mark(modelPoolStatusText, Role.SECONDARY_TEXT)
                modelPoolStatusText.text = "正在读取模型池配置…"
            }
            error != null -> {
                MarsLegacyPanelStyler.mark(modelPoolStatusText, Role.DANGER_TEXT)
                modelPoolStatusText.text = error
            }
            modelPool.backupProfiles().isEmpty() -> {
                MarsLegacyPanelStyler.mark(modelPoolStatusText, Role.SECONDARY_TEXT)
                modelPoolStatusText.text = "当前仅默认主档案，可点击下方按钮添加备选 Key 或分配角色槽位。"
            }
            else -> {
                MarsLegacyPanelStyler.mark(modelPoolStatusText, Role.SECONDARY_TEXT)
                modelPoolStatusText.text = "共 ${modelPool.profiles.size} 个档案（默认主档案 + ${modelPool.backupProfiles().size} 个备选）"
            }
        }
        MarsLegacyPanelStyler.apply(modelPoolStatusText, palette)

        modelPoolProfilesBox.removeAllViews()
        modelPool.profiles.forEachIndexed { idx, poolProfile ->
            if (idx > 0) {
                modelPoolProfilesBox.addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)))
            }
            val row = SettingRow(poolProfile.displayName) {
                showEditPoolProfileDialog(poolProfile)
            }.apply {
                setValue(formatModelPoolRowSummary(poolProfile))
                applyPalette()
            }
            modelPoolProfilesBox.addView(row)
        }

        modelPoolSlotsBox.removeAllViews()
        ModelRoleSlot.entries.forEachIndexed { idx, slot ->
            if (idx > 0) {
                modelPoolSlotsBox.addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)))
            }
            val row = SettingRow(slot.labelZh) {
                showRoleSlotBindingDialog(slot)
            }.apply {
                setValue(ModelPoolSettingsPolicy.formatSlotBindingSummary(modelPool, slot))
                applyPalette()
            }
            modelPoolSlotsBox.addView(row)
        }
    }

    private fun showEditPoolProfileDialog(existing: ModelPoolProfile?) {
        if (!canShowMarsOpsUi()) return
        val isPrimary = existing?.isDefaultPrimary == true
        val content = marsOpsDialogContent()
        val nameInput = field(content, "档案名称", InputType.TYPE_CLASS_TEXT).apply {
            setText(existing?.displayName ?: "")
            hint = "如 极速路由备用"
            isEnabled = !isPrimary
            filters = arrayOf(InputFilter.LengthFilter(48))
        }
        val urlInput = field(content, "HTTPS Base URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(existing?.baseUrl ?: cloud.baseUrl)
            hint = "https://api.example.com/v1"
            isEnabled = !isPrimary
        }
        val modelInput = field(content, "模型 ID", InputType.TYPE_CLASS_TEXT).apply {
            setText(existing?.model ?: cloud.cascadeModel)
            hint = "如 gpt-4o-mini / qwen-turbo"
            isEnabled = !isPrimary
            filters = arrayOf(InputFilter.LengthFilter(128))
        }
        val keyInput = field(content, "API Key（掩码保存）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            isEnabled = !isPrimary
            hint = when {
                isPrimary -> "请在上方「云端模型与凭据」中修改主 Key"
                existing?.hasApiKey == true -> "已保存 ${existing.maskedApiKey()}，留空保持不变"
                else -> "输入备选 API Key"
            }
        }
        val aliasInput = field(
            content,
            "调度安全别名（仅 a-zA-Z0-9._-，留空自动生成）",
            InputType.TYPE_CLASS_TEXT,
        ).apply {
            setText(existing?.workerAlias ?: "")
            hint = "如 fast-coder"
            filters = arrayOf(InputFilter.LengthFilter(ModelPoolProfile.MAX_WORKER_ALIAS_CHARS))
        }
        val toolsSwitch = switchRow("支持工具调用（Tools / Function Calling）", existing?.supportsTools ?: true) {}
        val visionSwitch = switchRow("支持图片输入（Vision）", existing?.supportsVision ?: false) {}
        val reasoningEffortSwitch = switchRow(
            "支持思考深度参数（reasoningEffort）",
            existing?.supportsReasoningEffort ?: ModelPoolCodec.inferSupportsReasoningEffort(existing?.model ?: cloud.cascadeModel),
        ) {}
        val enabledSwitch = switchRow("启用该档案", existing?.enabled ?: true) {}.apply {
            isEnabled = !isPrimary
        }
        val initialTier = existing?.tier ?: ModelTier.inferFromModel(existing?.model ?: cloud.cascadeModel)
        val tierOptions = ModelTier.entries
        val tierLabels = tierOptions.map { "${it.labelZh}（${it.wireValue}）" }
        val tierId = View.generateViewId()
        content.addView(text("能力档位（用于编队与角色调度）", 13f).apply { labelFor = tierId }, spaced(8))
        val tierSpinner = content.addChoice(tierLabels, tierOptions.indexOf(initialTier).coerceAtLeast(0)).apply {
            id = tierId
            minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        }
        val concurrencyInput = field(
            content,
            "并发上限（${ModelPoolProfile.MIN_MAX_CONCURRENCY}–${ModelPoolProfile.MAX_MAX_CONCURRENCY}）",
            InputType.TYPE_CLASS_NUMBER,
        ).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setText((existing?.clampedMaxConcurrency ?: ModelPoolProfile.DEFAULT_MAX_CONCURRENCY).toString())
            filters = arrayOf(InputFilter.LengthFilter(1))
        }
        val timeoutInput = field(content, "超时秒数（4–120 秒）", InputType.TYPE_CLASS_NUMBER).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setText((existing?.timeoutSeconds ?: ModelPoolProfile.DEFAULT_TIMEOUT_SECONDS).toString())
            filters = arrayOf(InputFilter.LengthFilter(3))
        }
        content.addView(toolsSwitch, spaced(6))
        content.addView(visionSwitch, spaced(4))
        content.addView(reasoningEffortSwitch, spaced(4))
        if (!isPrimary) content.addView(enabledSwitch, spaced(4))
        val inlineErr = text("", MarsType.CAPTION_SP, Role.DANGER_TEXT).apply {
            visibility = View.GONE
        }
        content.addView(inlineErr, spaced(6))

        val title = when {
            isPrimary -> "默认主档案能力参数"
            existing != null -> "编辑备选档案"
            else -> "新增备选档案"
        }
        val builder = marsOpsDialog(title)
            .setView(content)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", null)
        if (existing != null && !isPrimary) {
            builder.setNeutralButton("删除档案", null)
        }
        val dialog = showMarsOpsDialog(builder, onDismiss = { keyInput.text.clear() })
        val saveBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val deleteBtn = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)

        saveBtn.setOnClickListener {
            val maxConcurrency = concurrencyInput.text.toString().trim().toIntOrNull()
            if (maxConcurrency == null ||
                maxConcurrency !in ModelPoolProfile.MIN_MAX_CONCURRENCY..ModelPoolProfile.MAX_MAX_CONCURRENCY
            ) {
                inlineErr.text = "并发上限须为 ${ModelPoolProfile.MIN_MAX_CONCURRENCY}–${ModelPoolProfile.MAX_MAX_CONCURRENCY} 整数"
                inlineErr.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val timeoutSec = timeoutInput.text.toString().trim().toIntOrNull()
            if (timeoutSec == null || timeoutSec !in ModelPoolProfile.MIN_TIMEOUT_SECONDS..ModelPoolProfile.MAX_TIMEOUT_SECONDS) {
                inlineErr.text = "超时秒数须为 ${ModelPoolProfile.MIN_TIMEOUT_SECONDS}–${ModelPoolProfile.MAX_TIMEOUT_SECONDS} 整数"
                inlineErr.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val selectedTier = tierOptions.getOrElse(tierSpinner.selectedItemPosition) { initialTier }
            val rawAlias = aliasInput.text.toString().trim()
            val candidate = if (isPrimary) {
                val syncedCaps = ModelCapability.synchronize(
                    existing.capabilities,
                    toolsSwitch.isChecked,
                    visionSwitch.isChecked,
                )
                existing.copy(
                    supportsTools = toolsSwitch.isChecked,
                    supportsVision = visionSwitch.isChecked,
                    timeoutSeconds = timeoutSec,
                    tier = selectedTier,
                    capabilities = syncedCaps,
                    maxConcurrency = maxConcurrency,
                    workerAlias = rawAlias.ifEmpty {
                        ModelPoolCodec.deriveWorkerAlias(existing.displayName, existing.profileId)
                    },
                    supportsReasoningEffort = reasoningEffortSwitch.isChecked,
                )
            } else {
                val displayName = nameInput.text.toString().trim()
                val rawKey = keyInput.text.toString().trim().ifEmpty { null }
                val profileId = existing?.profileId ?: generateUniquePoolProfileId(displayName)
                val targetModel = modelInput.text.toString().trim()
                val baseCaps = existing?.capabilities ?: ModelCapability.deriveDefault(
                    targetModel,
                    toolsSwitch.isChecked,
                    visionSwitch.isChecked,
                )
                ModelPoolProfile(
                    profileId = profileId,
                    displayName = displayName,
                    baseUrl = urlInput.text.toString().trim(),
                    model = targetModel,
                    apiKey = rawKey,
                    supportsTools = toolsSwitch.isChecked,
                    supportsVision = visionSwitch.isChecked,
                    timeoutSeconds = timeoutSec,
                    enabled = enabledSwitch.isChecked,
                    tier = selectedTier,
                    capabilities = ModelCapability.synchronize(baseCaps, toolsSwitch.isChecked, visionSwitch.isChecked),
                    maxConcurrency = maxConcurrency,
                    workerAlias = rawAlias.ifEmpty { ModelPoolCodec.deriveWorkerAlias(displayName, profileId) },
                    supportsReasoningEffort = reasoningEffortSwitch.isChecked,
                )
            }
            val validated = runCatching {
                ModelPoolCodec.validateProfile(candidate, requireApiKey = !isPrimary && existing == null)
            }.getOrElse { err ->
                inlineErr.text = org.mobileagent.v2.app.variant.VariantSecretGuard.redact(err.message ?: "输入无效")
                inlineErr.visibility = View.VISIBLE
                return@setOnClickListener
            }
            val nextProfiles = if (existing == null) {
                modelPool.profiles + validated
            } else {
                modelPool.profiles.map { if (it.profileId == validated.profileId) validated else it }
            }
            saveBtn.isEnabled = false
            deleteBtn?.isEnabled = false
            saveModelPoolAsync(modelPool.copy(profiles = nextProfiles)) { ok, msg ->
                if (!dialog.isShowing || activity.isDestroyed) return@saveModelPoolAsync
                if (ok) {
                    dialog.dismiss()
                } else {
                    inlineErr.text = msg ?: "保存失败"
                    inlineErr.visibility = View.VISIBLE
                    saveBtn.isEnabled = true
                    deleteBtn?.isEnabled = true
                }
            }
        }

        deleteBtn?.setOnClickListener {
            if (existing == null || isPrimary) return@setOnClickListener
            val remaining = modelPool.profiles.filterNot { it.profileId == existing.profileId }
            val nextBindings = modelPool.slotBindings.mapValues { (_, ids) ->
                ids.filterNot { it == existing.profileId }
            }.filterValues { it.isNotEmpty() }
            saveBtn.isEnabled = false
            deleteBtn.isEnabled = false
            saveModelPoolAsync(modelPool.copy(profiles = remaining, slotBindings = nextBindings)) { ok, msg ->
                if (!dialog.isShowing || activity.isDestroyed) return@saveModelPoolAsync
                if (ok) {
                    dialog.dismiss()
                } else {
                    inlineErr.text = msg ?: "删除失败"
                    inlineErr.visibility = View.VISIBLE
                    saveBtn.isEnabled = true
                    deleteBtn.isEnabled = true
                }
            }
        }
    }

    private fun generateUniquePoolProfileId(displayName: String): String {
        val base = ModelPoolCodec.normalizeProfileId(displayName)
        val existingIds = modelPool.profiles.mapTo(mutableSetOf()) { it.profileId }
        if (base !in existingIds && base != ModelPoolProfile.DEFAULT_PROFILE_ID) return base
        var idx = 2
        while (true) {
            val candidate = "${base.take(42)}-$idx"
            if (candidate !in existingIds && candidate != ModelPoolProfile.DEFAULT_PROFILE_ID) return candidate
            idx++
        }
    }

    private fun showRoleSlotBindingDialog(slot: ModelRoleSlot) {
        if (!canShowMarsOpsUi()) return
        val profiles = modelPool.profiles
        val currentlyBound = modelPool.slotBindings[slot].orEmpty().toMutableList()
        val content = marsOpsDialogContent()
        content.addView(text("勾选该槽位可用的主备档案（按选择先后顺位容灾；不选则自动回退默认主档案）。", MarsType.CAPTION_SP, Role.HINT))
        for (p in profiles) {
            val cb = CheckBox(activity).apply {
                text = "${p.displayName} (${p.model} · ${p.maskedApiKey()})"
                textSize = 14f
                minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
                isChecked = p.profileId in currentlyBound
                MarsLegacyPanelStyler.mark(this, Role.PRIMARY_TEXT)
                setOnCheckedChangeListener { _, checked ->
                    if (checked) {
                        if (p.profileId !in currentlyBound) currentlyBound.add(p.profileId)
                    } else {
                        currentlyBound.remove(p.profileId)
                    }
                }
            }
            content.addView(cb, spaced(4))
        }
        val builder = marsOpsDialog("角色槽位 · ${slot.labelZh}")
            .setView(content)
            .setPositiveButton("保存", null)
            .setNeutralButton("清空（回退默认）", null)
            .setNegativeButton("取消", null)
        val dialog = showMarsOpsDialog(builder)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val nextBindings = modelPool.slotBindings.toMutableMap()
            if (currentlyBound.isEmpty()) {
                nextBindings.remove(slot)
            } else {
                nextBindings[slot] = currentlyBound.distinct()
            }
            saveModelPoolAsync(modelPool.copy(slotBindings = nextBindings)) { ok, _ ->
                if (ok && dialog.isShowing && !activity.isDestroyed) dialog.dismiss()
            }
        }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val nextBindings = modelPool.slotBindings.toMutableMap().apply { remove(slot) }
            saveModelPoolAsync(modelPool.copy(slotBindings = nextBindings)) { ok, _ ->
                if (ok && dialog.isShowing && !activity.isDestroyed) dialog.dismiss()
            }
        }
    }

    private fun buildModelOrchestrationSection(): LinearLayout = column().apply {
        val modelCard = card("云端模型与凭据").apply {
            modelConfigCard = this
            addView(buildModelConnectionStatusRow())

            providerRow = row("服务商", ::chooseProvider)
            primaryModelRow = row("主力模型") { chooseModel(ModelSlot.SLOW_BRAIN, primary = true) }
            credentialsRow = row("API 凭据") {
                layout = layout.toggleCredentials()
                renderFolds()
            }
            addView(providerRow)
            addView(primaryModelRow)
            addView(credentialsRow)
            credentials = column().apply {
                baseUrl = field(this, "HTTPS Base URL", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
                baseUrl.hint = "https://服务器地址/v1"
                apiKey = field(this, "API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
                    transformationMethod = PasswordTransformationMethod.getInstance()
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                    imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    isSaveEnabled = false
                }
                addView(buildSaveAndCheckButton { saveProfile(validateInputs = true, autoCheckAfterSave = true) }, spaced(MarsDimens.SPACE_XS))
                addView(action("清除当前服务商 Key", Role.DANGER_ACTION, ::confirmClearKey), spaced(MarsDimens.SPACE_XS))
            }
            modelActions += listOf(providerRow, primaryModelRow, credentials, baseUrl, apiKey, saveAndCheckButton)
            modelActions += List(credentials.childCount) { credentials.getChildAt(it) }
            addView(credentials)
            addView(buildModelCheckButton(::inspectConnection), spaced(MarsDimens.SPACE_XS))
            checkConnection = TextView(activity).apply { visibility = View.GONE }

            effortRow = row(ModelOrchestrationCopy.effortRowTitle(isDeveloperModeEnabled()), ::chooseEffort)
            addView(effortRow)
            modelActions += effortRow
        }
        addView(modelCard, cardLayout())

        val advancedParameters = column()
        val embeddingCard = EmbeddingSettingsCard(
            context = activity,
            palette = palette,
            runBackground = runtime::runIo,
            postMain = { task -> mainHandler.post { task() } },
            isUiAlive = { !activity.isDestroyed && !activity.isFinishing },
            loadConfig = { runtime.config.loadEmbeddingConfig() },
            saveConfig = { config ->
                runtime.config.updateEmbeddingConfig(config).embeddingApiKey.isNotBlank()
            },
            loadLocalModelStatus = {
                val modelId = EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID
                val snapshot = localModelPackageManager.snapshot()
                val descriptor = snapshot.manifest.find(LocalModelCategory.EMBEDDING, modelId)
                val files = runCatching {
                    localModelPackageManager.resolveInstalledEmbeddingModelFiles(modelId)
                }.getOrNull()
                val usableFiles = files?.takeIf { candidate ->
                    candidate.modelFile.isFile &&
                        candidate.modelFile.length() > 0L &&
                        candidate.vocabFile.isFile &&
                        candidate.vocabFile.length() > 0L &&
                        candidate.dimension > 0
                }
                EmbeddingLocalModelStatus(
                    modelId = modelId,
                    installed = usableFiles != null,
                    dimension = usableFiles?.dimension ?: descriptor?.embeddingDim ?: 512,
                    totalBytes = usableFiles?.totalBytes ?: 0L,
                    manifestHasValidChecksum = EmbeddingLocalModelStatus.isValidManifestSha256(
                        descriptor?.sha256.orEmpty(),
                    ),
                    loading = false,
                    errorMessage = null,
                )
            },
            removeLocalModel = {
                localModelPackageManager.uninstall(
                    LocalModelCategory.EMBEDDING,
                    EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID,
                )
            },
        )
        cardsForBuildingSection() += embeddingCard
        val poolCard = buildModelPoolSection()
        modelPoolCard = poolCard
        val orchestrationCard = card("智能编排与端侧模型").apply {
            flashEffortRow = row(ModelOrchestrationCopy.flashEffortRowTitle(isDeveloperModeEnabled()), ::chooseFlashEffort)
            addView(flashEffortRow)
            orchestrationHintText = text(ModelOrchestrationCopy.orchestrationHint(isDeveloperModeEnabled()), 12f, Role.HINT)
            addView(orchestrationHintText, spaced(4))
            fastOrchestratorSwitch = switchRow(ModelOrchestrationCopy.fastOrchestratorSwitchTitle(isDeveloperModeEnabled()), true) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                if (current.fastOrchestratorEnabled != enabled) {
                    MarsControlPrefsStore.save(activity, current.copy(fastOrchestratorEnabled = enabled))
                    renderControlPreferences()
                }
            }
            addView(fastOrchestratorSwitch, spaced(6))
            flashModelRow = row(ModelOrchestrationCopy.flashModelRowTitle(isDeveloperModeEnabled()), ::editFlashModelOverride)
            pathwayModeRow = row(ModelOrchestrationCopy.pathwayModeRowTitle(isDeveloperModeEnabled()), ::choosePathwayMode)
            addView(flashModelRow)
            addView(pathwayModeRow)
            pathwayStatsInlineText = text("符号通路统计：加载中…", 12f, Role.HINT)
            addView(pathwayStatsInlineText, spaced(4))
            localModelSwitch = switchRow("优先使用端侧内嵌模型（files/local_models）", false) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                if (current.preferLocalEmbeddedModel != enabled) {
                    MarsControlPrefsStore.save(activity, current.copy(preferLocalEmbeddedModel = enabled))
                    renderControlPreferences()
                }
            }
            addView(localModelSwitch, spaced(6))
            localModelStatusText = text("端侧本地模型：检测中…", 12f, Role.HINT)
            addView(localModelStatusText, spaced(2))
            modelActions += listOf(flashModelRow, flashEffortRow)
        }
        advancedParameters.addView(orchestrationCard, cardLayout())

        val budgetCard = card("Token 预算与限额").apply {
            addView(text("任务 Token 档位", 13f, Role.SECONDARY_TEXT))
            taskTokenControl = MarsSegmentedControlView(activity).apply {
                setOptions(TaskTokenBudgetTier.entries.map { it.label }, cloud.taskTokenBudgetTier.ordinal) { index ->
                    saveTaskTokenTier(TaskTokenBudgetTier.entries[index])
                }
            }
            addView(taskTokenControl, spaced(6))
            addView(text("纯对话不限额；控机选「不限」时仍保留 200 万 Token 防死循环保护。", 12f, Role.HINT), spaced(4))
            customBudgetRow = row("自定义步数与当日限额", ::showCustomBudgetDialog)
            addView(customBudgetRow, spaced(4))
            modelActions += customBudgetRow
        }
        advancedParameters.addView(budgetCard, cardLayout())
        val webSearchCard = card("联网搜索（可选）").apply {
            webSearchConfigRow = updateCategoryRow("联网搜索引擎", "", ::showWebSearchConfigDialog)
            addView(webSearchConfigRow)
            addView(
                text(
                    "默认已内置免 Key 联网检索，普通用户无需配置；深度研究、工程查文档与主动守望始终走受控检索。",
                    12f,
                    Role.HINT,
                ),
                spaced(4),
            )
        }
        advancedParameters.addView(webSearchCard, cardLayout())
        advancedParameters.addView(embeddingCard, cardLayout())
        advancedParameters.addView(poolCard, cardLayout())
        advancedParameters.addView(buildAgyAcpSection(), cardLayout())
        advancedParameters.addView(buildLocalTtsCatalogCard(), cardLayout())
        addView(buildLocalLlmCatalogCard(), cardLayout())
        addSettingsAdvancedFold("高级模型与预算参数", advancedParameters)
    }

    /** Level 2 - Section 2: Persona, SOUL.md, Language, TTS, Offline ASR & Realtime Voice Engine. */
    private fun buildVoicePersonaSection(buildVoiceSettingsCard: () -> View): LinearLayout = column().apply {
        val personaCard = card("交流风格与人设").apply {
            personaRow = row("交流风格", ::choosePersona)
            addView(personaRow)
            personaEditor = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                personaInput = EditText(activity).apply {
                    hint = "称呼与语气偏好"
                    setSingleLine(true)
                    imeOptions = EditorInfo.IME_ACTION_DONE
                    filters = arrayOf(InputFilter.LengthFilter(PersonaPreference.MAX_CUSTOM_CHARS))
                    setOnEditorActionListener { _, action, _ ->
                        if (action == EditorInfo.IME_ACTION_DONE) {
                            savePersona(PersonaStyle.CUSTOM)
                            true
                        } else false
                    }
                }
                addView(personaInput, LinearLayout.LayoutParams(0, -2, 1f))
                personaSave = action("保存", Role.SECONDARY_ACTION) { savePersona(PersonaStyle.CUSTOM) }
                addView(personaSave)
            }
            addView(personaEditor)
            renderPersona()
            loadPersona()
            addView(row("从文本导入人设", ::showPersonaImport))
            addView(row("SOUL.md 偏好档案", openSoulArchive))
        }
        addView(personaCard, cardLayout())

        val speechCard = card("语音识别、音色与实时引擎").apply {
            languageRow = row("语音与交互语言", ::chooseLanguage)
            voiceRow = row("播报音色与试听", ::choosePersonaVoice)
            offlineAsrRow = row("离线语音策略与词表", ::showOfflineAsrManagerDialog)
            addView(languageRow)
            addView(voiceRow)
            addView(offlineAsrRow)
            addView(buildVoiceSettingsCard(), spaced(10))
        }
        addView(speechCard, cardLayout())

        val modelPickerCard = buildLocalModelPickerCard()
        localModelCard = modelPickerCard
        addView(modelPickerCard, cardLayout())
        renderSpeechSettings()
    }

    internal fun authorizeVoiceSettings(title: String, onVerified: () -> Unit) {
        if (activity.isDestroyed || activity.isFinishing) return
        runCatching {
            val builder = BiometricPrompt.Builder(activity).setTitle(title)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                builder.setAllowedAuthenticators(
                    BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
                )
            } else {
                builder.setNegativeButton("取消", activity.mainExecutor) { _, _ -> }
            }
            val prompt = builder.build()
            prompt.authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    if (!activity.isDestroyed && !activity.isFinishing) onVerified()
                }
                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    Toast.makeText(activity, "身份确认未完成", Toast.LENGTH_SHORT).show()
                }
            })
        }.onFailure { Toast.makeText(activity, "无法启动系统身份确认", Toast.LENGTH_SHORT).show() }
    }

    internal fun ensureMicReleasedFromVoiceCall(): Boolean {
        val callActive = runCatching {
            val orchestrator = runtime.voiceOrchestrator
            orchestrator.currentUiState().isActive || orchestrator.isVoiceAudioActive()
        }.getOrDefault(false)
        if (!callActive) return true
        Toast.makeText(activity, "当前正在语音通话，请先挂断通话释放麦克风后再注册声纹。", Toast.LENGTH_LONG).show()
        return false
    }

    internal fun runVoiceEnrollment() {
        if (activity.isDestroyed || activity.isFinishing) return
        if (!ensureMicReleasedFromVoiceCall()) return
        val attempt = modelAwareEnrollmentController.beginEnrollment() ?: run {
            val message = if (EmergencyStopBus.GLOBAL.isKilled()) "急停已开启，暂无法注册声纹" else "上一次声纹注册仍在处理，请稍后重试"
            Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()
            return
        }
        val progressText = TextView(activity).apply {
            textSize = 16f
            setTextColor(palette.textPrimary)
            setPadding(activity.dp(20), activity.dp(12), activity.dp(20), activity.dp(12))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            setTextIsSelectable(false)
            isLongClickable = false
            fontFeatureSettings = "tnum"
            text = "准备本机语音采集…"
        }
        val dialog = try {
            MarsLegacyPanelStyler.showDialog(
                MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("注册本机声纹")
                    .setView(progressText)
                    .setPositiveButton("重新注册", null)
                    .setNegativeButton("取消", null),
                palette,
            )
        } catch (_: RuntimeException) {
            attempt.cancel()
            return
        }
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_DESTROY) {
                attempt.cancel()
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            lifecycle?.removeObserver(observer)
            attempt.cancel()
        }
        dialog.setOnCancelListener { attempt.cancel() }
        lifecycle?.addObserver(observer)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).apply {
            minHeight = activity.dp(52)
            setOnClickListener {
                attempt.cancel()
                dialog.dismiss()
            }
        }
        val retry = dialog.getButton(AlertDialog.BUTTON_POSITIVE).apply {
            minHeight = activity.dp(52)
            isEnabled = false
            setOnClickListener {
                authorizeVoiceSettings("重新注册本机声纹") {
                    if (dialog.isShowing) {
                        dialog.dismiss()
                        runVoiceEnrollment()
                    }
                }
            }
        }
        fun isLive() = dialog.isShowing && !activity.isDestroyed && !activity.isFinishing
        fun showFailure(result: VoiceEnrollmentController.Result) {
            if (!isLive()) return
            progressText.text = "${voiceEnrollmentFailureMessage(result)}\n点击「重新注册」，从第一句开始。"
            retry.isEnabled = true
        }
        try {
            runtime.runIo {
                val result = runCatching {
                    attempt.run { progress ->
                        mainHandler.post {
                            if (!isLive()) return@post
                            val step = "${progress.step}/${progress.totalSteps}"
                            when (progress.phase) {
                                VoiceEnrollmentProgress.Phase.CAPTURING -> {
                                    val hint = progress.reason?.let { "${voiceEnrollmentFailureMessage(it)}\n" }.orEmpty()
                                    progressText.text = "$hint$step  请朗读下方句子：\n「${progress.prompt}」"
                                }
                                VoiceEnrollmentProgress.Phase.CHECKING -> progressText.text = "$step  正在本机校验"
                                VoiceEnrollmentProgress.Phase.COMPLETE -> progressText.text = "$step  已完成"
                                VoiceEnrollmentProgress.Phase.RETRY, VoiceEnrollmentProgress.Phase.FINISHED -> Unit
                            }
                        }
                    }
                }.getOrDefault(VoiceEnrollmentController.Result.CAPTURE_FAILED)
                mainHandler.post {
                    if (!isLive()) return@post
                    when (result) {
                        VoiceEnrollmentController.Result.SUCCESS -> {
                            dialog.dismiss()
                            justUnlockedVoiceprintModelId = null
                            renderLocalModelPicker()
                            Toast.makeText(activity, "声纹注册完成", Toast.LENGTH_LONG).show()
                        }
                        VoiceEnrollmentController.Result.CANCELLED -> dialog.dismiss()
                        else -> showFailure(result)
                    }
                }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            attempt.cancel()
            showFailure(VoiceEnrollmentController.Result.CAPTURE_FAILED)
        }
    }

    private fun voiceEnrollmentFailureMessage(result: VoiceEnrollmentController.Result): String = when (result) {
        VoiceEnrollmentController.Result.NO_SPEECH -> "未检测到开口，请在提示后开始朗读。"
        VoiceEnrollmentController.Result.AUDIO_REJECTED -> "录音过短或音质不佳，请完整朗读。"
        VoiceEnrollmentController.Result.TEXT_REJECTED -> "识别内容与口令不一致，请照屏幕朗读。"
        VoiceEnrollmentController.Result.MODEL_UNAVAILABLE -> "本机语音模型不可用，请检查模型是否已安装。"
        VoiceEnrollmentController.Result.CAPTURE_FAILED -> "录音失败，请检查麦克风权限、静音或占用状态。"
        VoiceEnrollmentController.Result.EMBEDDING_FAILED, VoiceEnrollmentController.Result.SAMPLE_INCONSISTENT ->
            "声纹样本校验失败，请在安静环境中以自然音量朗读。"
        VoiceEnrollmentController.Result.PERSISTENCE_FAILED -> "无法保存本机声纹，请重试。"
        else -> "本机声纹注册未完成。"
    }

    internal fun startVoiceEnrollmentAfterPermission() = runVoiceEnrollment()

    /** Level 2 - Section 3: Eye-care theme, haptics, sidebar & Dynamic Island. */

    /** Level 3 dialog: Live-preview Dynamic Island position & dual-mode size tuner. */

    fun onTrimMemory(aggressive: Boolean) {
        cachedStorageBrief = "点击体检 / 0-Token 清理"
        if (aggressive) deferredOtaPromptShowing = false
        if (isInitializedOf_storageInspectorRow()) {
            storageInspectorRow.setValue(cachedStorageBrief)
        }
    }

    private fun chooseLanguage() {
        val modes = listOf(LanguageMode.AUTO) + MarsLanguageSupport.quickTags.mapNotNull {
            MarsLanguageSupport.parseLocale(it)?.let { locale -> LanguageMode.Fixed(locale) }
        }
        val labels = modes.map {
            when (it) {
                LanguageMode.AUTO -> "自动跟随（全球语言）"
                is LanguageMode.Fixed -> it.locale.getDisplayName(it.locale)
            }
        } + "输入 BCP-47 标签"
        val current = runtime.speechPreferences.languageMode()
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, "语音与交互语言", labels,
            modes.indexOf(current).takeIf { it >= 0 } ?: modes.size,
        ) { index ->
            val mode = modes.getOrNull(index)
            if (mode == null) editLanguageTag(current) else saveLanguageMode(mode)
        }
    }

    private fun editLanguageTag(current: LanguageMode) {
        val input = EditText(activity).apply {
            hint = "例如 ca-ES 或 zh-Hant-TW"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setSingleLine(true)
            if (current is LanguageMode.Fixed) setText(current.storedValue())
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette).setTitle("语言标签")
            .setView(input).setNegativeButton("取消", null).setPositiveButton("保存", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val parsed = MarsLanguageSupport.parseLocale(input.text.toString())
            if (parsed == null) input.error = "请输入有效的 BCP-47 标签。"
            else {
                saveLanguageMode(LanguageMode.Fixed(parsed))
                dialog.dismiss()
            }
        }
    }

    private fun saveLanguageMode(mode: LanguageMode) {
        runtime.speechPreferences.setLanguageMode(mode)
        renderSpeechSettings()
    }

    private fun choosePersonaVoice() {
        if (!isInitializedOf_voiceRow()) return
        val config = activePersona
        voiceRow.isEnabled = false
        runtime.listSystemVoices { voices ->
            if (activity.isDestroyed || activity.isFinishing) return@listSystemVoices
            if (isInitializedOf_voiceRow()) voiceRow.isEnabled = true
            val draft = config.voice
            val content = column()
            val ids = (listOf(null) + voices.map { it.id } + listOfNotNull(
                draft.voiceId.takeIf { draft.provider == TtsVoiceBinding.Provider.SYSTEM_LOCAL },
            )).distinct()
            val providers = TtsVoiceBinding.Provider.entries
            content.addView(text("播报来源", 13f, Role.SECONDARY_TEXT), spaced(4))
            val provider = content.addChoice(listOf("本机系统音色", "BYOK 外部音色"), draft.provider.ordinal)
            content.addView(text("本机系统音色", 13f, Role.SECONDARY_TEXT), spaced(10))
            val systemVoice = content.addChoice(ids.map { it ?: "系统默认" }, ids.indexOf(draft.voiceId).coerceAtLeast(0))
            val externalId = content.addField("外部 voice_id", draft.voiceId.takeIf {
                draft.provider == TtsVoiceBinding.Provider.BYOK_EXTERNAL
            }.orEmpty(), 128)
            val rate = content.addNumber("语速 0.6–1.5", draft.speechRate)
            val pitch = content.addNumber("音调 0.7–1.3", draft.pitch)
            fun binding(): TtsVoiceBinding? {
                val kind = providers[provider.selectedItemPosition]
                val id = if (kind == TtsVoiceBinding.Provider.SYSTEM_LOCAL) ids[systemVoice.selectedItemPosition]
                    else externalId.text.toString().trim()
                if (kind == TtsVoiceBinding.Provider.BYOK_EXTERNAL && (id == null || !TtsVoiceBinding.isValidId(id))) {
                    externalId.error = "请输入有效的 voice_id。"
                    return null
                }
                val speed = rate.readNumber() ?: return null
                val tone = pitch.readNumber() ?: return null
                return TtsVoiceBinding(kind, id, speed, tone, config.preference.style.name)
            }
            val dialog = MarsLegacyPanelStyler.showDialog(
                MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("播报音色 · ${config.name}").setView(scrollFields(content))
                    .setNegativeButton("取消", null).setNeutralButton("试听", null).setPositiveButton("保存", null),
                palette,
            )
            dialog.setOnDismissListener { runtime.stopPersonaVoicePreview() }
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                binding()?.let { voice -> runtime.previewPersonaVoice(voice) { dialog.isShowing } }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val voice = binding() ?: return@setOnClickListener
                val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                save.isEnabled = false
                runtime.runChatIo {
                    val result = runCatching { runtime.soulDocument.saveVoice(config.preference.style, voice) }
                    mainHandler.post {
                        if (activity.isDestroyed || !dialog.isShowing) return@post
                        if (result.isSuccess) {
                            dialog.dismiss()
                            loadPersona()
                        } else {
                            save.isEnabled = true
                            personaNotice("播报音色暂时无法保存。")
                        }
                    }
                }
            }
        }
    }

    private fun showPersonaImport() {
        val content = column()
        val input = content.addField("粘贴人设文本", "", PersonaTextImportParser.MAX_BYTES + 1, multiline = true)
        val dialog = MarsLegacyPanelStyler.showDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("从文本导入人设").setView(scrollFields(content))
                .setNegativeButton("取消", null).setNeutralButton("选择 .txt / .md", null).setPositiveButton("提炼预览", null),
            palette,
        )
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            dialog.dismiss()
            openPersonaDocument()
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val source = PersonaTextImportParser.bound(input.text)
            if (source.text.isBlank()) {
                input.error = "请输入要提炼的文本。"
                return@setOnClickListener
            }
            dialog.dismiss()
            parsePersonaImport { source }
        }
    }

    internal fun importPersonaDocument(open: () -> InputStream) {
        parsePersonaImport { open().use(PersonaTextImportParser::read) }
    }

    private fun parsePersonaImport(read: () -> PersonaTextImportParser.Source) {
        val sequence = ++importRequest
        val isCurrent = { sequence == importRequest && !activity.isDestroyed && !activity.isFinishing }
        personaNotice("正在提炼人设…")
        runtime.runModelIo {
            val result = runCatching {
                val source = read()
                runtime.personaImportParser(isCurrent).parse(source, runtime.speechPreferences.languageMode())
            }
            mainHandler.post {
                if (!isCurrent()) return@post
                result.onSuccess(::showPersonaPreview).onFailure {
                    val message = it.message
                    personaNotice(when (message) {
                        PersonaTextImportParser.UNSAFE, "请选择有效的 UTF-8 纯文本。", "请先配置云端文本模型。" -> message
                        else -> "未能提炼人设，请检查文本与云端模型设置。"
                    })
                }
            }
        }
    }

    private fun showPersonaPreview(preview: PersonaTextImportParser.Preview) {
        val draft = preview.draft
        val content = column()
        if (preview.truncated) content.addView(text("仅提炼了文本前 20 KB。", 13f, Role.SECONDARY_TEXT))
        val name = content.addField("人格名称", draft.name, PersonaTextImportParser.MAX_NAME)
        val style = content.addField("交流风格描述", draft.customStyle, PersonaPreference.MAX_CUSTOM_CHARS, multiline = true)
        val tone = content.addChoice(ControlTone.entries.map(ControlTone::label), draft.tone.ordinal)
        val rate = content.addNumber("推荐语速 0.6–1.5", draft.speechRate)
        val pitch = content.addNumber("推荐音调 0.7–1.3", draft.pitch)
        val anchors = content.addField("可选口癖，每行一句", draft.catchphrases.joinToString("\n"),
            PersonaTextImportParser.MAX_CATCHPHRASES + 1, multiline = true)
        val dialog = MarsLegacyPanelStyler.showDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("人设配置预览").setView(scrollFields(content))
                .setNegativeButton("取消", null).setNeutralButton("试听当前音色", null).setPositiveButton("保存并应用", null),
            palette,
        )
        dialog.setOnDismissListener { runtime.stopPersonaVoicePreview() }
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
            val speed = rate.readNumber() ?: return@setOnClickListener
            val adjustedPitch = pitch.readNumber() ?: return@setOnClickListener
            runtime.previewPersonaVoice(activePersona.voice.withProsody(speed, adjustedPitch)) { dialog.isShowing }
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val speed = rate.readNumber() ?: return@setOnClickListener
            val adjustedPitch = pitch.readNumber() ?: return@setOnClickListener
            val edited = draft.copy(
                name = name.text.toString(), customStyle = style.text.toString(),
                tone = ControlTone.entries[tone.selectedItemPosition], speechRate = speed, pitch = adjustedPitch,
                catchphrases = anchors.text.lineSequence().filter(String::isNotBlank).take(2).toList(),
            )
            val save = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            save.isEnabled = false
            runtime.runChatIo {
                val result = runCatching { runtime.soulDocument.applyPersonaDraft(edited) }
                mainHandler.post {
                    if (activity.isDestroyed || !dialog.isShowing) return@post
                    result.onSuccess {
                        dialog.dismiss()
                        loadPersona()
                    }.onFailure {
                        save.isEnabled = true
                        style.error = (it as? IllegalArgumentException)?.message ?: "人设暂时无法保存。"
                    }
                }
            }
        }
    }

    private fun LinearLayout.addField(label: String, value: String, limit: Int, multiline: Boolean = false): EditText {
        addView(text(label, 13f, Role.SECONDARY_TEXT), spaced(10))
        return EditText(activity).apply {
            hint = label
            contentDescription = label
            inputType = InputType.TYPE_CLASS_TEXT or if (multiline) InputType.TYPE_TEXT_FLAG_MULTI_LINE else 0
            setSingleLine(!multiline)
            if (multiline) maxLines = 5
            filters = arrayOf(InputFilter.LengthFilter(limit))
            setText(value)
            this@addField.addView(this)
        }
    }

    private fun LinearLayout.addNumber(label: String, value: Float) = addField(label, value.toString(), 10).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
    }

    private fun EditText.readNumber(): Float? = text.toString().toFloatOrNull()?.takeIf(Float::isFinite)
        .also { if (it == null) error = "请输入数值。" }

    private fun LinearLayout.addChoice(labels: List<String>, index: Int) = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
        val spinner = this
        adapter = MarsThemedSpinnerAdapter(
            activity, labels, palette = palette, selectedIndex = { spinner.selectedItemPosition },
        )
        setSelection(index)
        this@addChoice.addView(this)
    }

    private fun scrollFields(content: LinearLayout) = scrollFieldsForDialog(content)

    internal fun scrollFieldsForDialog(content: LinearLayout) = android.widget.ScrollView(activity).apply {
        val padding = (20 * resources.displayMetrics.density).toInt()
        clipToPadding = false
        setPadding(padding, 0, padding, activity.dp(16))
        addView(content)
    }

    private fun personaNotice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private fun renderPersona() {
        if (!isInitializedOf_personaRow() || !isInitializedOf_personaEditor()) return
        personaRow.setValue(if (selectedPersona == activePersona.preference.style) activePersona.name else selectedPersona.label)
        personaEditor.visibility = if (selectedPersona == PersonaStyle.CUSTOM) View.VISIBLE else View.GONE
    }

    private fun loadPersona() {
        if (!isInitializedOf_personaRow()) return
        personaRow.isEnabled = false
        runtime.runChatIo {
            val loaded = runCatching { runtime.soulDocument.configuration() to runtime.soulDocument.customPersonaText() }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                loaded.onSuccess { (config, customText) ->
                    activePersona = config
                    selectedPersona = config.preference.style
                    if (isInitializedOf_personaInput()) personaInput.setText(customText)
                    renderPersona()
                    renderSpeechSettings()
                }
                if (isInitializedOf_personaRow()) personaRow.isEnabled = true
            }
        }
    }

    private fun choosePersona() {
        val options = PersonaStyle.entries
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, "交流风格", options.map(PersonaStyle::label), selectedPersona.ordinal,
        ) { index ->
            val style = options[index]
            if (style == PersonaStyle.CUSTOM && (!isInitializedOf_personaInput() || personaInput.text.isBlank())) {
                selectedPersona = style
                renderPersona()
            } else {
                savePersona(style)
            }
        }
    }

    private fun savePersona(style: PersonaStyle) {
        if (!isInitializedOf_personaSave() || !personaSave.isEnabled) return
        val customText = if (style == PersonaStyle.CUSTOM && isInitializedOf_personaInput()) {
            personaInput.text.toString()
        } else ""
        if (style == PersonaStyle.CUSTOM) {
            selectedPersona = style
            renderPersona()
        }
        if (isInitializedOf_personaRow()) personaRow.isEnabled = false
        personaSave.isEnabled = false
        runtime.runChatIo {
            val saved = runCatching {
                runtime.soulDocument.savePersona(style, customText)
                runtime.soulDocument.configuration()
            }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                if (isInitializedOf_personaRow()) personaRow.isEnabled = true
                if (isInitializedOf_personaSave()) personaSave.isEnabled = true
                saved.onSuccess {
                    activePersona = it
                    selectedPersona = it.preference.style
                    if (isInitializedOf_personaInput()) {
                        personaInput.error = null
                        if (selectedPersona == PersonaStyle.CUSTOM) personaInput.setText(it.preference.customText)
                    }
                    renderPersona()
                    renderSpeechSettings()
                }.onFailure {
                    val message = (it as? IllegalArgumentException)?.message ?: "交流风格暂时无法保存。"
                    if (style == PersonaStyle.CUSTOM) {
                        if (isInitializedOf_personaInput()) personaInput.error = message
                    } else {
                        android.widget.Toast.makeText(activity, message, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /** Level 2 - Section 4: System permissions, emergency stop, payment guard & 0-Token storage checkup. */
    private fun buildSecurityStorageSection(): LinearLayout = column().apply {
        val permCard = card("系统权限状态").apply {
            accessibilityPermRow = row("无障碍服务") {
                val outcome = OemCheckupNavigator.launchActionWithFallbackOnAndroid(activity, OemCheckupNavigator.accessibilitySpec())
                showCheckupFeedback(outcome.detail)
            }
            batteryPermRow = row("电池优化（后台保活）") { openBatteryKeepAliveSettings() }
            keepAliveCheckupRow = row("防断连保活体检") { showKeepAliveCheckupDialog() }
            overlayPermRow = row("悬浮窗权限", openOverlaySettings)
            notificationPermRow = row("通知权限", requestNotificationPermission)
            locationPermRow = row("附近推荐定位权限", openLocationPermission)
            addView(accessibilityPermRow)
            addView(batteryPermRow)
            addView(keepAliveCheckupRow)
            addView(overlayPermRow)
            addView(notificationPermRow)
            addView(locationPermRow)
            oemCheckupFeedbackText = text("", 12f, Role.HINT)
            addView(oemCheckupFeedbackText, spaced(4))
        }
        addView(permCard, cardLayout())

        val safetyCard = card("急停与支付安全").apply {
            shortcutRow = row("附加急停快捷键", ::chooseEmergencyShortcut)
            addView(shortcutRow)
            addView(text("音量下键 1200ms 内连按三次可随时急停。", 12f, Role.HINT), spaced(2))
            emergencyText = text("", 13f, Role.SECONDARY_TEXT)
            addView(emergencyText, spaced(8))
            val btnRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(
                    action("启动悬浮急停窗", Role.SECONDARY_ACTION) {
                        if (Mode1AccessibilityService.current == null && !Settings.canDrawOverlays(activity)) openOverlaySettings()
                        else EmergencyStopForegroundService.ensureVisible(activity)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f),
                )
                addView(
                    action("关闭悬浮急停窗", Role.SECONDARY_ACTION) {
                        EmergencyStopForegroundService.hide(activity, keepForeground = runtime.mode1.runThread != null)
                    },
                    LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
                )
            }
            addView(btnRow, spaced(6))
            autonomyLevelRow = row("自主执行权限模式", ::showAutonomyLevelDialog)
            addView(autonomyLevelRow)
            addView(
                text(
                    "Auto 自动读应用/按指令发消息/非支付填表及工作区本地开发；支付生物识别、验证码、Gate 1 注入降级与敏感黑名单永久保留。",
                    12f,
                    Role.HINT,
                ),
                spaced(4),
            )
            addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)).apply {
                topMargin = activity.dp(8)
                bottomMargin = activity.dp(8)
            })
            addView(action("完全退出 Abel", Role.DANGER_ACTION) { onRequestFullExit() }, spaced(4))
        }
        addView(safetyCard, cardLayout())

        val trajectoryCard = card("端侧轨迹采集与脱敏导出").apply {
            val collectionSwitch = switchRow("启用本地脱敏轨迹采集", cloud.trajectoryCollectionEnabled) { enabled ->
                // Encrypted config write + stats read must not run on the UI thread.
                runtime.runIo {
                    val updated = runCatching { runtime.config.setTrajectoryCollectionEnabled(enabled) }
                    mainHandler.post {
                        if (!canShowMarsOpsUi()) return@post
                        updated.onSuccess { saved ->
                            cloud = saved
                            onCloudConfigChanged(saved)
                        }.onFailure {
                            trajectorySwitch?.isChecked = cloud.trajectoryCollectionEnabled
                            marsOpsToast("轨迹采集开关保存失败")
                        }
                        refreshTrajectoryStats()
                    }
                }
            }
            trajectorySwitch = collectionSwitch
            addView(collectionSwitch)
            trajectoryStats = text("正在读取本地统计…", 12f, Role.HINT)
            addView(trajectoryStats, spaced(2))
            addView(action("导出脱敏 JSONL", Role.PRIMARY_ACTION, ::showTrajectoryExportPreview), spaced(4))
            addView(action("清空本地轨迹", Role.DANGER_ACTION, ::confirmClearTrajectory), spaced(2))
        }
        addView(trajectoryCard, cardLayout())
        refreshTrajectoryStats()

        val storageCard = card("本机存储与工作区").apply {
            storageInspectorRow = row("本机存储体检与清理（0 Token）", ::showStorageInspectorDialog)
            addView(storageInspectorRow)
            addView(row("Abel 工作区", openWorkspace))
        }
        addView(storageCard, cardLayout())
    }

    private fun refreshTrajectoryStats() {
        runtime.runIo {
            val text = runCatching {
                TrajectoryStatsFormatter.format(
                    runtime.trajectoryStore.count(),
                    runtime.trajectoryStore.exportableCount(),
                    runtime.trajectoryCollector.droppedCount,
                )
            }.getOrDefault(TrajectoryStatsFormatter.UNAVAILABLE)
            mainHandler.post { if (canShowMarsOpsUi()) trajectoryStats?.text = text }
        }
    }

    private fun showTrajectoryExportPreview() {
        runtime.runIo {
            val loaded = runCatching { runtime.trajectoryExporter.preview() to runtime.trajectoryStore.exportableCount() }
            mainHandler.post {
                if (!canShowMarsOpsUi()) return@post
                val (preview, exportable) = loaded.getOrElse {
                    marsOpsToast("无法生成轨迹导出预览")
                    return@post
                }
                val bucketSummary = preview.bucketCounts.entries.joinToString(" · ") { "${it.key.name} ${it.value}" }
                val formatter = java.text.DateFormat.getDateTimeInstance()
                val range = if (preview.fromMs == null || preview.toMs == null) "无日期范围" else "${formatter.format(java.util.Date(preview.fromMs))} 至 ${formatter.format(java.util.Date(preview.toMs))}"
                val samples = preview.samples.take(2).joinToString("\n\n").ifBlank { "暂无可导出预览样本" }
                val body = "待导出 $exportable 条\n$range\n$bucketSummary\n\n脱敏预览（最多 2 条）：\n$samples"
                showSettingsConfirmation(marsOpsDialog("确认导出脱敏 JSONL")
                    .setMessage(body)
                    .setNegativeButton("取消", null)
                    .setPositiveButton("导出") { _, _ -> exportTrajectoryAsync() })
            }
        }
    }

    private fun exportTrajectoryAsync() {
        runtime.runIo {
            // The file is written before rows are marked exported, so a failed write loses nothing.
            val result = runCatching {
                runtime.trajectoryExporter.export { batch ->
                    File(activity.filesDir, "trajectory-${batch.batchId}.jsonl").writeText(batch.jsonl, Charsets.UTF_8)
                }
            }
            mainHandler.post {
                if (!canShowMarsOpsUi()) return@post
                result.onSuccess { batch ->
                    if (batch.rowCount == 0) marsOpsToast("当前没有新的可导出轨迹")
                    else marsOpsToast("已导出 ${batch.rowCount} 条脱敏轨迹；SHA-256 已记录")
                    refreshTrajectoryStats()
                }.onFailure { marsOpsToast("轨迹导出未完成，样本仍保留在本地") }
            }
        }
    }

    private fun confirmClearTrajectory() {
        showSettingsConfirmation(marsOpsDialog("清空本地轨迹")
            .setMessage("此操作会删除本地轨迹与关联反馈，无法撤销。是否继续？")
            .setNegativeButton("取消", null)
            .setPositiveButton("继续") { _, _ ->
                showSettingsConfirmation(marsOpsDialog("再次确认清空")
                    .setMessage("将永久删除全部本地轨迹记录。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清空") { _, _ ->
                        runtime.runIo {
                            val result = runCatching { runtime.trajectoryStore.clearAll() }
                            mainHandler.post {
                                if (!canShowMarsOpsUi()) return@post
                                result.onSuccess { refreshTrajectoryStats(); marsOpsToast("本地轨迹已清空") }
                                    .onFailure { marsOpsToast("清空本地轨迹失败") }
                            }
                        }
                    })
            })
    }

    /** Level 2 - Section 5: Developer toggle, slot model overrides, OEM checkup, ledgers & StrongBox signing. */
    private fun buildDeveloperDiagnosticsSection(): LinearLayout = column().apply {
        val devSwitchCard = card("开发者与测试工具").apply {
            developerSwitch = switchRow("开启开发者与测试工具", false) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                if (enabled != current.developerToolsEnabled) {
                    MarsControlPrefsStore.save(activity, current.copy(
                        developerToolsEnabled = enabled,
                        priceComparisonEnabled = enabled && current.priceComparisonEnabled,
                    ))
                    renderControlPreferences()
                    if (enabled) refreshAdvanced()
                }
            }
            addView(developerSwitch)
            addView(text("开启后侧边抽屉显示沙盒、审计、量化与工程工作台，并展开下方高级诊断项。", 12f, Role.HINT), spaced(4))
            priceSwitch = switchRow("比价实验", false) { enabled ->
                val current = MarsControlPrefsStore.load(activity)
                if (current.developerToolsEnabled && current.priceComparisonEnabled != enabled) {
                    MarsControlPrefsStore.save(activity, current.copy(priceComparisonEnabled = enabled))
                }
            }
            addView(priceSwitch)
        }
        addView(devSwitchCard, cardLayout())

        developerDetails = column().apply {
            val slotCard = card("分槽位模型覆写").apply {
                slowModelRow = row("慢脑模型") { chooseModel(ModelSlot.SLOW_BRAIN) }
                cascadeModelRow = row("级联模型") { chooseModel(ModelSlot.CASCADE) }
                realtimeModelRow = row("实时语音模型") { chooseModel(ModelSlot.REALTIME) }
                addView(slowModelRow)
                addView(cascadeModelRow)
                addView(realtimeModelRow)
                realtimeEndpoint = text("", 12f, Role.HINT)
                addView(realtimeEndpoint)
                modelActions += listOf(slowModelRow, cascadeModelRow, realtimeModelRow)
            }
            addView(slotCard, cardLayout())

            val diagCard = card("本机能力与运行诊断").apply {
                fastBrainSummaryText = text("正在读取本机能力…", 13f)
                addView(fastBrainSummaryText)
                addView(action("重新扫描本机能力", Role.SECONDARY_ACTION) { refreshFastBrainCheckupAsync(forceRescan = true) }, spaced())
                oemCheckupContainer = column()
                addView(oemCheckupContainer)
                healthText = text("", 13f)
                worldLedgerStatsText = text("", 13f)
                listOf(healthText, worldLedgerStatsText).forEach { addView(it, spaced()) }
                addView(action("刷新诊断状态", Role.SECONDARY_ACTION, ::refreshAdvanced), spaced())
            }
            addView(diagCard, cardLayout())

            val keyCard = card("L2 硬件签发").apply {
                keyStatus = text("硬件签名密钥 · 检查中", 13f)
                addView(keyStatus)
                addView(action("轮换 StrongBox 密钥", Role.DANGER_ACTION) {
                    setKeyStatus("正在轮换 StrongBox 密钥…")
                    panelData.rotateSigningKeyAsync { result ->
                        val status = result.getOrElse { error ->
                            val code = L2SigningFailureClassifier.sanitize(error)
                            "轮换失败 · ${L2SigningFailureClassifier.userFacingMessage(code)}"
                        }
                        setKeyStatus(status)
                    }
                }, spaced())
            }
            addView(keyCard, cardLayout())

            val remotePanel = WorkstationRemotePanelSection(
                activity = activity,
                controller = runtime.createWorkstationRemoteController(
                    object : HostMutationAuthorizer {
                        override fun authorize(actionTitle: String, onDecision: (Boolean) -> Unit) =
                            authorizeTrustedHostChange(actionTitle, onDecision)
                    },
                ),
                runIo = runtime::runIo,
                mainHandler = mainHandler,
                initialPalette = palette,
            )
            workstationRemotePanel = remotePanel
            addView(remotePanel.build())
        }
        addView(developerDetails)
    }

    /** Level 3 dialog: Custom step & daily token limits. */
    private fun showCustomBudgetDialog() {
        val container = column().apply {
            setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
        }
        val fields = listOf(
            "单任务最大步数" to cloud.taskStepLimit.toString(),
            "当日 Token 上限" to cloud.dailyTokenLimit.toString(),
            "当日最大步数" to cloud.dailyStepLimit.toString(),
        ).map { (label, value) ->
            field(container, label, InputType.TYPE_CLASS_NUMBER).apply { setText(value) }
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("自定义步数与当日限额")
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val values = fields.map { f ->
                f.text.toString().toLongOrNull()?.takeIf { it >= 0 } ?: run {
                    f.error = "请输入非负整数"
                    return@setOnClickListener
                }
            }
            dialog.dismiss()
            saveProfile(base = cloud.copy(
                taskStepLimit = values[0],
                dailyTokenLimit = values[1],
                dailyStepLimit = values[2],
            ))
        }
    }

    private fun updateCustomBudgetRowValue() {
        if (!isInitializedOf_customBudgetRow()) return
        customBudgetRow.setValue("单次 ${cloud.taskStepLimit}步 · 当日 ${cloud.dailyStepLimit}步")
    }

    private fun refreshPermissionRows() {
        if (!isInitializedOf_accessibilityPermRow()) return
        val accState = runtime.accessibilityHealth.state()
        val acc = accState.label
        val batteryIgnored = runtime.accessibilityHealth.isIgnoringBatteryOptimizations()
        val recentForceStop = runtime.accessibilityHealth.recentForceStopDiagnosis()
        val overlay = if (Settings.canDrawOverlays(activity)) "已授权" else "未授权"
        val notif = if (activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) "已授权" else "未授权"
        val loc = if (activity.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) "已授权" else "未授权"
        if (isInitializedOf_accessibilityPermRow()) accessibilityPermRow.setValue(acc)
        if (isInitializedOf_batteryPermRow()) {
            batteryPermRow.setValue(if (batteryIgnored) "不受限制（已放行）" else "受限制（易断无障碍）")
        }
        if (isInitializedOf_keepAliveCheckupRow()) {
            keepAliveCheckupRow.setValue(
                when {
                    !batteryIgnored && recentForceStop != null -> "上次被系统强停 · 待处理"
                    !batteryIgnored -> "建议设为不受限制"
                    accState != AccessibilityHealthChecker.State.CONNECTED -> "待开启无障碍"
                    else -> "已就绪"
                },
            )
        }
        if (isInitializedOf_overlayPermRow()) overlayPermRow.setValue(overlay)
        if (isInitializedOf_notificationPermRow()) notificationPermRow.setValue(notif)
        if (isInitializedOf_locationPermRow()) locationPermRow.setValue(loc)
    }

    private fun refreshPathwayInlineStatsAsync() {
        if (!isInitializedOf_pathwayStatsInlineText()) return
        runtime.runIo {
            val summary = runCatching { runtime.semanticPathwayStore.stats().formatCompactLine() }.getOrNull()
            mainHandler.post {
                if (activity.isDestroyed || !isInitializedOf_pathwayStatsInlineText()) return@post
                pathwayStatsInlineText.text = ModelOrchestrationCopy.pathwayStatsText(
                    compactLine = summary,
                    developerMode = isDeveloperModeEnabled(),
                )
            }
        }
    }

    private fun refreshStorageBriefAsync() {
        runtime.runIo {
            val brief = runCatching {
                val snap = runtime.selfStorageInspector.inspect()
                val cacheBucket = snap.buckets.firstOrNull { it.id == "cache" }
                val totalStr = org.mobileagent.v2.app.funnel.MarsSelfStorageInspector.formatBytes(snap.totalBytes)
                val cacheStr = cacheBucket?.takeIf { it.bytes > 0L }?.let {
                    " · 缓存 ${org.mobileagent.v2.app.funnel.MarsSelfStorageInspector.formatBytes(it.bytes)}"
                }.orEmpty()
                "$totalStr$cacheStr"
            }.getOrNull()
            if (brief != null) {
                cachedStorageBrief = brief
                mainHandler.post {
                    if (activity.isDestroyed) return@post
                    if (isInitializedOf_storageInspectorRow()) storageInspectorRow.setValue(cachedStorageBrief)
                    refreshHomeSummaries()
                }
            }
        }
    }

    internal fun refreshHomeSummaries() {
        if (categoryRows.isEmpty()) return
        refreshManagedPhoneRow()
        updateMarsOpsRows()
        if (isInitializedOf_abelWorkTunnelRow()) refreshAbelWorkTunnelSummary(rescan = true)
        val control = MarsControlPrefsStore.load(activity)
        val l3Label = EFFORT_OPTIONS[cloud.reasoningEffort] ?: cloud.reasoningEffort.name
        val l2Resolved = EFFORT_OPTIONS[cloud.resolvedFlashEffort()] ?: cloud.resolvedFlashEffort().name
        val l2Label = if (control.fastOrchestratorEnabled) "L2$l2Resolved" else "L2关"
        val modelShort = profile.primaryModel.ifBlank { "未选模型" }
        categoryRows[MarsSettingsSection.MODEL_ORCHESTRATION]?.setSummary(
            org.mobileagent.v2.app.ui.input.MarsSettingsPresentation.modelOrchestrationSummary(
                modelShort = modelShort,
                l3Label = l3Label,
                l2Label = l2Label,
                fastOrchestratorEnabled = control.fastOrchestratorEnabled,
                pathwayModeName = control.pathwayExecutionMode.name,
                pathwayLabel = control.pathwayExecutionMode.label,
                developerMode = control.developerToolsEnabled,
            ),
        )

        val langMode = runtime.speechPreferences.languageMode()
        val langLabel = when (langMode) {
            LanguageMode.AUTO -> "自动语言"
            is LanguageMode.Fixed -> langMode.locale.getDisplayName(langMode.locale).ifBlank { langMode.storedValue() }
        }
        val personaLabel = if (selectedPersona == activePersona.preference.style) activePersona.name else selectedPersona.label
        categoryRows[MarsSettingsSection.VOICE_PERSONA]?.setSummary("$langLabel · $personaLabel")

        val themeLabel = MarsSettingsOptions.themes.firstOrNull { it.first == theme.mode }?.second ?: "深色"
        val islandLabel = if (control.dynamicIsland.notificationsEnabled) "灵动岛通知开" else "灵动岛通知关"
        val feedbackLabel = MarsSettingsOptions.feedback.firstOrNull {
            it.first == runtime.feedbackEngine.currentProfile()
        }?.second ?: "标准"
        categoryRows[MarsSettingsSection.APPEARANCE_ISLAND]?.setSummary("$themeLabel · $islandLabel · ${feedbackLabel}反馈")

        val accLabel = runtime.accessibilityHealth.state().label
        categoryRows[MarsSettingsSection.SECURITY_STORAGE]?.setSummary("无障碍$accLabel · $cachedStorageBrief")

        val devLabel = if (control.developerToolsEnabled) "已开启 · 沙盒/审计/量化/工作台与诊断" else "已关闭（点击开启开发者工具）"
        categoryRows[MarsSettingsSection.DEVELOPER_DIAGNOSTICS]?.setSummary(devLabel)
    }

    private fun renderFolds() {
        if (isInitializedOf_modelConfigCard()) {
            MarsMotionKit.beginSpringTransition(modelConfigCard)
        }
        if (isInitializedOf_credentials()) {
            credentials.visibility = if (layout.apiCredentialsExpanded) View.VISIBLE else View.GONE
        }
        val saved = !profile.apiKey.isNullOrBlank()
        if (isInitializedOf_credentialsRow()) {
            credentialsRow.setTitle(if (saved) "API 凭据 · 已加密保存" else "API 凭据")
            credentialsRow.setExpanded(layout.apiCredentialsExpanded)
        }
        if (isInitializedOf_missingKeyBanner()) {
            missingKeyBanner.visibility = if (ready && !saved) View.VISIBLE else View.GONE
        }
    }

    internal fun isDeveloperModeEnabled(): Boolean =
        runCatching { MarsControlPrefsStore.load(activity).developerToolsEnabled }.getOrDefault(false)

    private fun applyModelOrchestrationCopy(developerMode: Boolean) {
        if (isInitializedOf_effortRow()) effortRow.setTitle(ModelOrchestrationCopy.effortRowTitle(developerMode))
        if (isInitializedOf_flashEffortRow()) flashEffortRow.setTitle(ModelOrchestrationCopy.flashEffortRowTitle(developerMode))
        if (isInitializedOf_orchestrationHintText()) orchestrationHintText.text = ModelOrchestrationCopy.orchestrationHint(developerMode)
        if (isInitializedOf_fastOrchestratorSwitch()) fastOrchestratorSwitch.text = ModelOrchestrationCopy.fastOrchestratorSwitchTitle(developerMode)
        if (isInitializedOf_flashModelRow()) flashModelRow.setTitle(ModelOrchestrationCopy.flashModelRowTitle(developerMode))
        if (isInitializedOf_pathwayModeRow()) pathwayModeRow.setTitle(ModelOrchestrationCopy.pathwayModeRowTitle(developerMode))
    }

    private fun renderControlPreferences() {
        val control = MarsControlPrefsStore.load(activity)
        applyModelOrchestrationCopy(control.developerToolsEnabled)
        updateMarsOpsRows()
        if (isInitializedOf_shortcutRow()) shortcutRow.setValue(EMERGENCY_SHORTCUTS[emergencyShortcutIndex()])
        if (isInitializedOf_autonomyLevelRow()) {
            val nowMs = System.currentTimeMillis()
            val effective = control.effectiveAutonomyLevel(nowMs = nowMs, elderCare = runtime.elderCare)
            val summary = when {
                runtime.elderCare -> "稳健确认（关怀模式锁定）"
                effective == MarsAutonomyLevel.FULL_ACCESS -> {
                    val mins = MarsAutonomyResolver.remainingMinutes(control.fullAccessExpiresAtMs, nowMs)
                    if (mins != null) "全权限实验（剩 ${mins}m）" else "全权限实验（本次启动）"
                }
                else -> effective.labelZh
            }
            autonomyLevelRow.setValue(summary)
        }
        if (isInitializedOf_hideIdleSwitch()) hideIdleSwitch.isChecked = control.hideEdgeHandleWhenIdle
        if (isInitializedOf_developerSwitch()) developerSwitch.isChecked = control.developerToolsEnabled
        if (isInitializedOf_priceSwitch()) {
            priceSwitch.isChecked = control.canUsePriceComparison
            priceSwitch.visibility = if (control.developerToolsEnabled) View.VISIBLE else View.GONE
        }
        if (isInitializedOf_fastOrchestratorSwitch()) fastOrchestratorSwitch.isChecked = control.fastOrchestratorEnabled
        if (isInitializedOf_localModelSwitch()) localModelSwitch.isChecked = control.preferLocalEmbeddedModel
        if (isInitializedOf_pathwayModeRow()) {
            pathwayModeRow.setValue(
                ModelOrchestrationCopy.pathwayModeLabel(
                    modeName = control.pathwayExecutionMode.name,
                    developerLabel = control.pathwayExecutionMode.label,
                    developerMode = control.developerToolsEnabled,
                ),
            )
        }
        if (isInitializedOf_localModelStatusText()) {
            localModelStatusText.text = "端侧本地模型：${runtime.localEmbeddedModelEngine.inspectState().label}"
        }
        if (isInitializedOf_developerDetails()) {
            developerDetails.visibility = if (control.developerToolsEnabled) View.VISIBLE else View.GONE
        }
        if (isInitializedOf_storageInspectorRow()) storageInspectorRow.setValue(cachedStorageBrief)
        renderDynamicIslandPreferences()
        refreshHomeSummaries()
    }

    private fun showAutonomyLevelDialog() {
        if (runtime.elderCare) {
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle("关怀模式已锁定稳健确认")
                .setMessage("长辈/关怀模式下始终保留全部确认保护，不可切换至 Auto 或 Full Access。")
                .setPositiveButton("知道了", null)
                .let(::showSettingsConfirmation)
            return
        }
        val control = MarsControlPrefsStore.load(activity)
        val effective = control.effectiveAutonomyLevel(elderCare = false)
        val options = buildList {
            add(MarsAutonomyLevel.SUPERVISED to "稳健确认（默认） — 保留计划与步骤人工确认")
            add(MarsAutonomyLevel.AUTO to "自主自动（Auto · 推荐） — 免多余弹窗，自动工作区开发/发消息/非支付填表")
            if (control.developerToolsEnabled) {
                add(MarsAutonomyLevel.FULL_ACCESS to "全权限实验（Full Access · 限时） — 除硬安全底线外自动放行")
            }
        }
        val currentIdx = options.indexOfFirst { it.first == effective }.coerceAtLeast(0)
        MarsLegacyPanelStyler.showSingleChoice(
            activity,
            palette,
            "自主执行权限模式",
            options.map { it.second },
            currentIdx,
        ) { idx ->
            val chosen = options.getOrNull(idx)?.first ?: return@showSingleChoice
            when (chosen) {
                MarsAutonomyLevel.SUPERVISED -> {
                    MarsControlPrefsStore.setAutonomyLevel(activity, MarsAutonomyLevel.SUPERVISED)
                    renderControlPreferences()
                    marsOpsToast("已切换回稳健确认模式")
                }
                MarsAutonomyLevel.AUTO -> {
                    val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                        .setTitle("开启自主自动（Auto）模式？")
                        .setMessage(
                            "开启后：\n" +
                                "• GUI 将跳过选店/偏好前置打断，按指令自动读取应用、发消息与提交非支付表单；\n" +
                                "• 工作站默认免计划审批、免轮次停顿，并自动放行工作区内本地开发命令（含管道/串联与 git 提交）；\n" +
                                "• 仍保留：支付生物识别 (L2)、CAPTCHA/FLAG_SECURE、Gate 1 注入强制降级、.env/.ssh 黑名单与急停键。",
                        )
                        .setNegativeButton("取消", null)
                        .setPositiveButton("确认开启 Auto") { _, _ ->
                            MarsControlPrefsStore.setAutonomyLevel(activity, MarsAutonomyLevel.AUTO)
                            renderControlPreferences()
                            marsOpsToast("⚡ 已开启自主自动（Auto）模式")
                        }
                    showSettingsConfirmation(builder)
                }
                MarsAutonomyLevel.FULL_ACCESS -> {
                    val durations = FullAccessDuration.entries
                    MarsLegacyPanelStyler.showSingleChoice(
                        activity,
                        palette,
                        "选择 Full Access 限时时长（防忘关）",
                        durations.map { "限时 ${it.labelZh}" },
                        0,
                    ) { dIdx ->
                        val duration = durations.getOrNull(dIdx) ?: FullAccessDuration.MINUTES_30
                        val warnBuilder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                            .setTitle("开启全权限实验（Full Access）？")
                            .setMessage(
                                "将限时（${duration.labelZh}）放行工作区内除提权/毁灭命令与受保护内核外的所有 L2 操作，并减少 GUI 非必填询问。\n\n" +
                                    "永久不变底线：金融支付生物识别、验证码/隐私窗口、Gate 1 污点触发自动降级、.env/.ssh 黑名单及物理急停。\n\n" +
                                    "到期后将自动回落，主界面顶部/输入条会显示醒目提醒徽标，可随时一键降级。",
                            )
                            .setNegativeButton("取消", null)
                            .setPositiveButton("确认开启") { _, _ ->
                                MarsControlPrefsStore.setAutonomyLevel(activity, MarsAutonomyLevel.FULL_ACCESS, duration)
                                renderControlPreferences()
                                marsOpsToast("⚠ 已开启 Full Access（${duration.labelZh}）")
                            }
                        showSettingsConfirmation(warnBuilder)
                    }
                }
            }
        }
    }

    private fun chooseEmergencyShortcut() {
        MarsLegacyPanelStyler.showSingleChoice(activity, palette, "附加急停快捷键", EMERGENCY_SHORTCUTS, emergencyShortcutIndex()) { index ->
            val current = MarsControlPrefsStore.load(activity)
            fun bind(position: Int, previous: KeyBindingAction) = when {
                index == position -> KeyBindingAction.EMERGENCY_STOP
                previous == KeyBindingAction.EMERGENCY_STOP -> KeyBindingAction.NONE
                else -> previous
            }
            val bindings = current.bindings
            MarsControlPrefsStore.save(activity, current.copy(bindings = bindings.copy(
                mediaPlayPause = bind(1, bindings.mediaPlayPause),
                headsetHook = bind(2, bindings.headsetHook),
            )))
            renderControlPreferences()
        }
    }

    private fun emergencyShortcutIndex(): Int {
        val bindings = MarsControlPrefsStore.load(activity).bindings
        return listOf(bindings.mediaPlayPause, bindings.headsetHook)
            .indexOf(KeyBindingAction.EMERGENCY_STOP) + 1
    }

    internal fun chooseProvider() {
        val providers = ModelProviderPreset.entries
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, "服务商", providers.map { it.label }, profile.provider.ordinal,
        ) { index ->
            val provider = providers[index]
            if (provider != profile.provider) {
                setModelBusy(true)
                panelData.loadProviderSettingsAsync(provider) { result ->
                    setModelBusy(false)
                    result.onSuccess { next ->
                        if (next.baseUrl.isBlank() || next.primaryModel.isBlank()) {
                            showProfile(next)
                            showResult("填写地址并选择主力模型后启用")
                        } else {
                            saveProfile(next)
                        }
                    }.onFailure { showResult("无法读取该服务商的加密配置") }
                }
            }
        }
    }

    private fun chooseModel(slot: ModelSlot, primary: Boolean = false) {
        val title = if (primary) "主力模型" else "${slot.label}模型"
        val current = when {
            primary -> profile.primaryModel
            slot == ModelSlot.SLOW_BRAIN -> profile.slowModel
            slot == ModelSlot.CASCADE -> profile.cascadeModel
            else -> profile.realtimeModel
        }
        val default = if (slot == ModelSlot.REALTIME) profile.provider.defaultRealtimeModel else profile.provider.defaultModel
        val choices = (listOf(current, default) + candidates[slot].map { it.id }).filter(String::isNotBlank).distinct()
        val reset = !primary
        val labels = choices + listOfNotNull(
            if (reset) (if (slot == ModelSlot.REALTIME) "关闭服务商实时语音" else "跟随主力模型") else null,
            "手动输入模型 ID",
        )
        val selected = if (reset && (current.isBlank() || slot != ModelSlot.REALTIME && current == profile.primaryModel)) {
            choices.size
        } else choices.indexOf(current)
        MarsLegacyPanelStyler.showSingleChoice(activity, palette, title, labels, selected) { index ->
            when {
                index == labels.lastIndex -> editModelId(title, current) { setModel(slot, it, primary) }
                index == choices.size -> setModel(slot, if (slot == ModelSlot.REALTIME) "" else profile.primaryModel, primary)
                else -> setModel(slot, choices[index], primary)
            }
        }
    }

    internal fun editModelId(title: String, current: String, onSave: (String) -> Unit) {
        val input = EditText(activity).apply {
            setSingleLine(true)
            hint = "模型 ID"
            setText(current)
            setSelection(text.length)
        }
        val container = column().apply {
            setPadding(activity.dp(20), activity.dp(8), activity.dp(20), activity.dp(8))
            addView(input)
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(title)
            .setView(container)
            .setNegativeButton("取消", null)
            .setPositiveButton("确定", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val value = input.text.toString().trim()
            if (ModelCapabilityClassifier.isModelId(value)) {
                dialog.dismiss()
                onSave(value)
            } else {
                input.error = "请输入有效的模型 ID"
            }
        }
    }

    internal fun setModel(slot: ModelSlot, id: String, primary: Boolean) {
        val current = currentProfile()
        val next = when {
            primary -> current.withPrimaryModel(id)
            slot == ModelSlot.SLOW_BRAIN -> current.copy(slowModel = id)
            slot == ModelSlot.CASCADE -> current.copy(cascadeModel = id)
            else -> current.copy(realtimeModel = id)
        }
        if (current.baseUrl.isBlank() && primary) {
            profile = profile.withPrimaryModel(id)
            updateModelRows()
            showResult("填写 HTTPS Base URL 后保存凭据")
        } else {
            saveProfile(next)
        }
    }

    private fun syncProfileInputs() {
        if (isInitializedOf_baseUrl()) baseUrl.setText(profile.baseUrl)
        if (isInitializedOf_apiKey()) {
            apiKey.text.clear()
            apiKey.hint = if (profile.apiKey.isNullOrBlank()) "输入 API Key" else "留空以保留已保存的 Key"
        }
        renderFolds()
    }

    private fun showProfile(next: ProviderModelSettings) {
        profile = next
        candidates = ModelCandidates()
        layout = layout.copy(apiCredentialsExpanded = MarsSettingsLayoutState.initial(!next.apiKey.isNullOrBlank()).apiCredentialsExpanded)
        syncProfileInputs()
        clearResult()
        updateModelRows()
    }

    internal fun currentProfile(): ProviderModelSettings = profile.copy(
        baseUrl = if (isInitializedOf_baseUrl()) baseUrl.text.toString().trim() else profile.baseUrl,
        apiKey = if (isInitializedOf_apiKey()) apiKey.text.toString().trim().ifBlank { null } else profile.apiKey,
    )

    internal fun saveProfile(
        draft: ProviderModelSettings = currentProfile(),
        validateInputs: Boolean = false,
        base: EncryptedConfigStore.CloudSettings = cloud,
        autoCheckAfterSave: Boolean = false,
    ) {
        if (busy) return
        if (runCatching { EncryptedConfigStore.requireHttpsEndpoint(draft.baseUrl) }.isFailure) {
            if (validateInputs && isInitializedOf_baseUrl()) baseUrl.error = "请输入有效的 HTTPS Base URL"
            showResult("请填写 HTTPS Base URL")
            return
        }
        if (listOf(draft.primaryModel, draft.slowModel, draft.cascadeModel).any { !ModelCapabilityClassifier.isModelId(it) }) {
            showResult("请选择主力模型后保存")
            return
        }
        val profileChanged = draft.provider != profile.provider
        val urlChanged = draft.baseUrl != profile.baseUrl
        val settings = base.copy(
            baseUrl = draft.baseUrl,
            model = draft.slowModel,
            cascadeModel = draft.cascadeModel,
            primaryModel = draft.primaryModel,
            realtimeModel = draft.realtimeModel,
            provider = draft.provider,
        )
        setModelBusy(true)
        showResult("正在保存设置…")
        // A provider switch reuses the saved Key through the store's endpoint check.
        panelData.saveSettingsAsync(settings, draft.apiKey.takeUnless { profileChanged }) { result ->
            setModelBusy(false)
            result.onSuccess { saved ->
                cloud = saved
                val savedProfile = saved.providerSettings()
                // Fresh credentials/model choice must lift any persisted cooldown for the default profile immediately.
                runtime.modelPoolRouter.clearCooldown(ModelPoolProfile.DEFAULT_PROFILE_ID)
                refreshModelPoolAsync()
                if (profileChanged) {
                    showProfile(savedProfile)
                } else {
                    profile = savedProfile
                    if (isInitializedOf_apiKey()) {
                        apiKey.text.clear()
                        apiKey.hint = if (saved.apiKey.isNullOrBlank()) "输入 API Key" else "留空以保留已保存的 Key"
                    }
                    if (validateInputs && saved.apiKey != null) layout = layout.copy(apiCredentialsExpanded = false)
                    renderFolds()
                    if (urlChanged) candidates = ModelCandidates()
                    updateModelRows()
                }
                onCloudConfigChanged(saved)
                val shouldAutoCheck = autoCheckAfterSave && !saved.apiKey.isNullOrBlank()
                if (shouldAutoCheck) {
                    showResult("已保存，正在自动检测连接并拉取模型…", Connection.CHECKING)
                    inspectConnection()
                } else {
                    showResult("设置已保存")
                }
            }.onFailure {
                if (isInitializedOf_saveAndCheckButton()) saveAndCheckButton.setState(ButtonState.IDLE)
                showResult("保存失败，当前使用 ${cloud.provider.label}", Connection.FAILED)
            }
        }
    }

    private fun confirmClearKey() {
        val provider = profile.provider
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("清除 API Key")
            .setMessage("清除 ${provider.label} 的已保存凭据？")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除 Key") { _, _ ->
                setModelBusy(true)
                panelData.clearApiKeyAsync(provider) { result ->
                    setModelBusy(false)
                    result.onSuccess { saved ->
                        cloud = saved
                        showProfile(profile.copy(apiKey = null))
                        runtime.modelPoolRouter.clearCooldown(ModelPoolProfile.DEFAULT_PROFILE_ID)
                        onCloudConfigChanged(saved)
                        refreshModelPoolAsync()
                        showResult("已清除 API Key")
                    }.onFailure { showResult("清除失败，请检查 Keystore") }
                }
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun inspectConnection() {
        if (busy || inspecting) return
        val checkedProfile = currentProfile()
        val request = ++connectionRequest
        inspecting = true
        updateConnectionButton()
        showResult("正在检测连接…", Connection.CHECKING)
        var modelCount: Int? = null
        var discoveryHint: String? = null
        var textModelsHealthy: Boolean? = null

        fun update() {
            if (request != connectionRequest) return
            val count = modelCount
            val healthy = textModelsHealthy
            if (count == null || healthy == null) return
            inspecting = false
            if (healthy) runtime.modelPoolRouter.clearCooldown(ModelPoolProfile.DEFAULT_PROFILE_ID)
            updateConnectionButton()
            candidates = candidates.takeIf { currentProfile() == checkedProfile } ?: ModelCandidates()
            if (currentProfile() != checkedProfile) {
                clearResult()
                return
            }
            val line = when {
                healthy && count > 0 -> "连接正常 · 找到 $count 个模型 · 点「主力模型」直接选择"
                healthy -> "模型连接正常"
                count > 0 -> "找到 $count 个模型 · 请核对「主力模型」"
                else -> discoveryHint ?: "连接需检查，请核对地址和凭据"
            }
            val ok = healthy || count > 0
            showResult(line, if (ok) Connection.CONNECTED else Connection.FAILED)
            applyModelConnectionFinishedState(ok, count)
        }

        panelData.checkModels(checkedProfile) { results ->
            val textResults = results.filter { it.slot != ModelSlot.REALTIME }
            textModelsHealthy = textResults.isNotEmpty() && textResults.all { it.validContent == true && it.validUsage == true }
            update()
        }
        panelData.detectModels(checkedProfile) { result ->
            if (request != connectionRequest) return@detectModels
            candidates = result.candidates ?: ModelCandidates()
            modelCount = (candidates.slowBrain + candidates.cascade + candidates.realtime).distinctBy { it.id }.size
            discoveryHint = result.hint
            update()
        }
    }

    private fun updateModelRows() {
        if (isInitializedOf_providerRow()) providerRow.setValue(profile.provider.label)
        if (isInitializedOf_primaryModelRow()) primaryModelRow.setValue(profile.primaryModel.ifBlank { "请选择" })
        if (isInitializedOf_slowModelRow()) {
            slowModelRow.setValue(profile.slowModel.takeUnless { it == profile.primaryModel }.orEmpty().ifBlank { "跟随主力模型" })
        }
        if (isInitializedOf_cascadeModelRow()) {
            cascadeModelRow.setValue(profile.cascadeModel.takeUnless { it == profile.primaryModel }.orEmpty().ifBlank { "跟随主力模型" })
        }
        val ws = profile.provider.realtimeWsUrl
        val realtimeVisibility = if (ws != null) View.VISIBLE else View.GONE
        if (isInitializedOf_realtimeModelRow()) {
            realtimeModelRow.visibility = realtimeVisibility
            realtimeModelRow.setValue(profile.realtimeModel.ifBlank { "关闭" })
        }
        if (isInitializedOf_realtimeEndpoint()) {
            realtimeEndpoint.visibility = realtimeVisibility
            realtimeEndpoint.text = ws.orEmpty()
        }
        if (isInitializedOf_effortRow()) effortRow.setValue(EFFORT_OPTIONS.getValue(cloud.reasoningEffort))
        if (isInitializedOf_flashModelRow()) {
            flashModelRow.setValue(cloud.flashModel.ifBlank { "复用主模型 (${cloud.resolvedFlashModel()})" })
        }
        if (isInitializedOf_flashEffortRow()) {
            val resolvedLabel = EFFORT_OPTIONS[cloud.resolvedFlashEffort()] ?: cloud.resolvedFlashEffort().name
            val label = if (cloud.flashReasoningEffort == ReasoningEffort.AUTO) {
                "自动（当前=$resolvedLabel）"
            } else {
                EFFORT_OPTIONS[cloud.flashReasoningEffort] ?: cloud.flashReasoningEffort.name
            }
            flashEffortRow.setValue(label)
        }
        val host = runCatching { URI(cloud.baseUrl).host }.getOrNull()
        if (isInitializedOf_connectionSummary()) {
            connectionSummary.text = if (!ready) "正在读取设置…" else listOfNotNull(cloud.provider.label, host).joinToString(" · ")
        }
        updateCustomBudgetRowValue()
        updateConnectionDot()
        refreshHomeSummaries()
    }

    private fun chooseEffort() {
        val efforts = EFFORT_OPTIONS.keys.toList()
        val developerMode = isDeveloperModeEnabled()
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, ModelOrchestrationCopy.chooseEffortDialogTitle(developerMode), EFFORT_OPTIONS.values.toList(), efforts.indexOf(cloud.reasoningEffort),
        ) { index -> saveProfile(base = cloud.copy(reasoningEffort = efforts[index])) }
    }

    private fun chooseFlashEffort() {
        val efforts = EFFORT_OPTIONS.keys.toList()
        val developerMode = isDeveloperModeEnabled()
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, ModelOrchestrationCopy.chooseFlashEffortDialogTitle(developerMode), EFFORT_OPTIONS.values.toList(), efforts.indexOf(cloud.flashReasoningEffort),
        ) { index -> saveProfile(base = cloud.copy(flashReasoningEffort = efforts[index])) }
    }

    private fun editFlashModelOverride() {
        val container = column()
        val modelInput = EditText(activity).apply {
            hint = "留空则直接复用主模型（如 gemini-2.5-flash / gpt-4o-mini）"
            setText(cloud.flashModel)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
        }
        val urlInput = EditText(activity).apply {
            hint = "可选独立 Base URL（留空复用主模型地址）"
            setText(cloud.flashBaseUrl)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
        }
        container.addView(text("不填写任何项即默认走主模型 + effort=low + 缓存前缀。", 12f, Role.SECONDARY_TEXT), spaced(4))
        container.addView(modelInput, spaced(6))
        container.addView(urlInput, spaced(6))
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle(ModelOrchestrationCopy.flashModelDialogTitle(isDeveloperModeEnabled()))
            .setView(container)
            .setNegativeButton("取消", null)
            .setNeutralButton("恢复复用主模型") { _, _ ->
                saveProfile(base = cloud.copy(flashModel = "", flashBaseUrl = "", flashApiKey = ""))
            }
            .setPositiveButton("保存") { _, _ ->
                saveProfile(
                    base = cloud.copy(
                        flashModel = modelInput.text.toString().trim(),
                        flashBaseUrl = urlInput.text.toString().trim(),
                    ),
                )
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun choosePathwayMode() {
        val modes = PathwayExecutionMode.entries
        val current = MarsControlPrefsStore.load(activity)
        val developerMode = isDeveloperModeEnabled()
        val labels = modes.map {
            ModelOrchestrationCopy.pathwayModeLabel(
                modeName = it.name,
                developerLabel = it.label,
                developerMode = developerMode,
            )
        }
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, ModelOrchestrationCopy.pathwayModeDialogTitle(developerMode), labels, modes.indexOf(current.pathwayExecutionMode),
        ) { index ->
            MarsControlPrefsStore.save(activity, current.copy(pathwayExecutionMode = modes[index]))
            renderControlPreferences()
        }
    }

    private fun showStorageInspectorDialog() {
        runtime.runIo {
            val report = runtime.selfStorageInspector.inspect().formatReport()
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                val inspectBuilder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("Abel 本机存储体检（0 Token）")
                    .setMessage(report)
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("安全清理缓存与旧账本") { _, _ ->
                        runtime.runIo {
                            val cleanupReport = runtime.selfStorageInspector.cleanupSafeStorage().formatReport()
                            mainHandler.post {
                                if (activity.isDestroyed || activity.isFinishing) return@post
                                val doneBuilder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                                    .setTitle("安全清理结果")
                                    .setMessage(cleanupReport)
                                    .setPositiveButton("确定", null)
                                MarsLegacyPanelStyler.showDialog(doneBuilder, palette)
                                refreshStorageBriefAsync()
                            }
                        }
                    }
                MarsLegacyPanelStyler.showDialog(inspectBuilder, palette)
            }
        }
    }

    private fun saveTaskTokenTier(tier: TaskTokenBudgetTier) {
        if (!ready || busy) {
            syncTaskTokenControl()
            return
        }
        setModelBusy(true)
        panelData.saveTaskTokenTierAsync(tier) { result ->
            result.onSuccess { saved ->
                cloud = saved
                onCloudConfigChanged(saved)
            }.onFailure { showResult("任务 Token 档位保存失败", Connection.FAILED) }
            syncTaskTokenControl()
            setModelBusy(false)
        }
    }

    private fun setModelBusy(next: Boolean) {
        if (next) clearResult()
        busy = next
        applyModelBusyState()
    }

    private fun applyModelBusyState() {
        modelActions.forEach { it.isEnabled = !busy }
        updateConnectionButton()
    }

    private fun syncTaskTokenControl() {
        if (isInitializedOf_taskTokenControl()) {
            taskTokenControl.select(cloud.taskTokenBudgetTier.ordinal)
        }
    }

    private fun updateConnectionButton() {
        if (isInitializedOf_checkConnection()) checkConnection.isEnabled = ready && !busy && !inspecting
        applyModelConnectionButtonsEnabled(ready, busy, inspecting)
    }

    private fun clearResult() {
        connectionRequest++
        inspecting = false
        if (isInitializedOf_modelCheckButton() && modelCheckButton.currentState() == ButtonState.LOADING) {
            modelCheckButton.setState(ButtonState.IDLE)
        }
        updateConnectionButton()
        showResult("")
    }

    private fun showResult(message: String, state: Connection = Connection.UNCHECKED) {
        connection = state
        if (isInitializedOf_connectionResult()) {
            connectionResult.text = message
            connectionResult.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        }
        applyModelConnectionResult(message, state)
        updateConnectionDot()
    }

    private fun updateConnectionDot() {
        val color = when (connection) {
            Connection.UNCHECKED -> palette.textHint
            Connection.CHECKING -> palette.accentPrimary
            Connection.CONNECTED -> palette.accentSuccess
            Connection.FAILED -> palette.accentDanger
        }
        if (isInitializedOf_connectionDot()) {
            connectionDot.background = MarsLegacyPanelStyler.rounded(activity, color, color, 4)
        }
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        root.setBackgroundColor(next.bgCanvas)
        if (isInitializedOf_homeView()) {
            applySectionPalette(null, homeView, next)
        }
        if (isInitializedOf_modelCheckButton()) modelCheckButton.applyPalette(next)
        if (isInitializedOf_saveAndCheckButton()) saveAndCheckButton.applyPalette(next)
        if (isInitializedOf_modelConnectionDot()) {
            applyModelConnectionResult(
                if (isInitializedOf_connectionResult()) connectionResult.text.toString() else "",
                connection,
            )
        }
        val targets = paletteTracker.onPaletteChanged(layout.activeSection, sectionRegistry.builtKeys())
        targets.forEach { section ->
            val view = sectionRegistry.getOrNull(section) ?: return@forEach
            applySectionPalette(section, view, next)
            paletteTracker.markSynced(section)
        }
    }

    private fun applySectionPalette(section: MarsSettingsSection?, view: View, next: MarsPalette) {
        MarsLegacyPanelStyler.apply(view, next)
        cardsBySection[section].orEmpty().forEach { card ->
            if (card === agyAcpCard || card === localModelCard || card === modelPoolCard || card === localTtsCard) {
                val matte = MarsMatteSurfacePolicy.resolve(
                    next,
                    reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled(),
                    elderCare = runtime.elderCare,
                )
                card.background = MarsDrawables.roundedRect(activity, matte.surfaceColor, matte.borderColor, 14)
                card.elevation = 0f
            } else {
                card.background = MarsDrawables.roundedRect(activity, next.bgSurface, next.border, 16)
                card.elevation = activity.dp(1).toFloat()
            }
        }
        rowsBySection[section].orEmpty().forEach { it.applyPalette() }
        when (section) {
            null -> {
                categoryRows.values.forEach { it.applyPalette() }
                updateCategoryRows.forEach { it.applyPalette() }
                if (isInitializedOf_abelWorkTunnelRow()) refreshAbelWorkTunnelSummary()
                updateConnectionDot()
            }
            MarsSettingsSection.MODEL_ORCHESTRATION -> {
                if (isInitializedOf_taskTokenControl()) taskTokenControl.applyPalette(next)
                if (isInitializedOf_modelPoolProfilesBox()) renderModelPoolCard()
                renderLocalTtsCatalog()
            }
            MarsSettingsSection.VOICE_PERSONA -> {
                if (isInitializedOf_voiceprintSpinner()) {
                    lastVoiceprintOptionKeys = emptyList()
                    lastAsrOptionKeys = emptyList()
                    renderLocalModelPicker()
                }
                renderLocalTtsCatalog()
            }
            MarsSettingsSection.APPEARANCE_ISLAND -> {
                if (isInitializedOf_themeControl()) {
                    themeControl.applyPalette(next)
                    themeControl.select(MarsSettingsOptions.themes.indexOfFirst { it.first == theme.mode })
                }
                if (isInitializedOf_warmSwitch()) warmSwitch.isChecked = theme.warmNightText
            }
            MarsSettingsSection.SECURITY_STORAGE -> Unit
            MarsSettingsSection.DEVELOPER_DIAGNOSTICS -> workstationRemotePanel?.applyPalette(next)
        }
    }

    fun showCheckupFeedback(detail: String) {
        if (isInitializedOf_oemCheckupFeedbackText()) oemCheckupFeedbackText.text = detail
    }

    fun setKeyStatus(status: String) {
        if (isInitializedOf_keyStatus()) keyStatus.text = status
    }

    fun refreshAdvanced() {
        refreshPermissionRows()
        refreshEmergencyStatus()
        refreshHomeSummaries()
        if (layout.activeSection == MarsSettingsSection.MODEL_ORCHESTRATION) {
            refreshPathwayInlineStatsAsync()
        }
        if (layout.activeSection == MarsSettingsSection.SECURITY_STORAGE) {
            refreshStorageBriefAsync()
        }
        if (layout.activeSection != MarsSettingsSection.DEVELOPER_DIAGNOSTICS ||
            !MarsControlPrefsStore.load(activity).developerToolsEnabled
        ) return
        refreshHealth()
        panelData.refreshKeyStatus()
        refreshFastBrainCheckupAsync(forceRescan = false)
        workstationRemotePanel?.refreshAsync()
    }

    private fun refreshFastBrainCheckupAsync(forceRescan: Boolean) {
        if (!isInitializedOf_fastBrainSummaryText()) return
        if (forceRescan) fastBrainSummaryText.text = "正在后台重新扫描本机能力…"
        runtime.runIo {
            val loaded = runCatching {
                val snapshot = if (forceRescan) {
                    runtime.fastBrainBootstrapScanner.bootstrapIfNeeded(forceRescan = true)
                } else {
                    runtime.fastBrainCatalogStore.loadCapabilitySnapshot()
                        ?: runtime.fastBrainBootstrapScanner.bootstrapIfNeeded(forceRescan = false)
                }
                val appCount = runtime.fastBrainCatalogStore.countApps()
                val tier0Line = runtime.fastBrainPrimitiveRouter.buildTier0SummaryLine()
                val summary = OemCheckupNavigator.formatFastBrainStatusSummary(snapshot, appCount, tier0Line)
                summary to OemCheckupNavigator.buildChecklist(snapshot.oemProfile, activity.packageName)
            }
            mainHandler.post {
                if (activity.isDestroyed || !isInitializedOf_fastBrainSummaryText()) return@post
                loaded.onSuccess { (summary, checklist) ->
                    fastBrainSummaryText.text = summary
                    if (forceRescan) showCheckupFeedback("已完成本机能力重新扫描")
                    renderOemCheckupList(checklist)
                }.onFailure { fastBrainSummaryText.text = "本机能力扫描失败" }
            }
        }
    }

    private fun renderOemCheckupList(items: List<OemCheckupItem>) {
        if (!isInitializedOf_oemCheckupContainer()) return
        oemCheckupContainer.removeAllViews()
        for (item in items) {
            oemCheckupContainer.addView(heading(item.title))
            oemCheckupContainer.addView(text(item.detail, 12f, Role.HINT))
            oemCheckupContainer.addView(action(item.buttonLabel, Role.SECONDARY_ACTION) {
                showCheckupFeedback(OemCheckupNavigator.launchOnAndroid(activity, item).detail)
            }, spaced())
        }
        MarsLegacyPanelStyler.apply(oemCheckupContainer, palette)
    }

    fun stopIslandPreview() {
        activeIslandPreviewDialog?.dismiss()
        activeIslandPreviewDialog = null
        Mode1AccessibilityService.current?.setIslandPreview(false)
    }

    fun isVisible(): Boolean = root.isShown

    fun refreshAccessibilitySummary() {
        runtime.refreshAccessibilityBindingState()
        refreshPermissionRows()
        refreshHomeSummaries()
    }

    fun refreshHealth() {
        runtime.refreshAccessibilityBindingState()
        if (deferredOtaApk != null && !runtime.mode1ExecutionActive()) {
            mainHandler.post(deferredOtaInstallCheck)
        }
        renderDynamicIslandPreferences()
        refreshPermissionRows()
        refreshHomeSummaries()
        if (layout.activeSection != MarsSettingsSection.DEVELOPER_DIAGNOSTICS ||
            !isInitializedOf_developerDetails() || developerDetails.visibility != View.VISIBLE
        ) return
        val accessibility = runtime.refreshAccessibilityBindingState().label
        val overlay = Settings.canDrawOverlays(activity)
        val notifications = activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()
        val adb = runCatching { Settings.Global.getInt(activity.contentResolver, Settings.Global.ADB_ENABLED) }.getOrNull()
        val adbStatus = when (adb) {
            0 -> "关闭"
            1 -> "开启"
            else -> "读取失败"
        }
        if (isInitializedOf_healthText()) {
            healthText.text = "无障碍服务 $accessibility\n" +
                "悬浮窗权限 ${if (overlay) "已授权" else "未授权"}\n" +
                "通知 ${if (notifications) "已授权" else "未授权"}\nADB $adbStatus"
        }
        val refresh = ++worldStatsRefresh
        runtime.runIo {
            val text = runCatching {
                val clean = runtime.worldTransitions.countCleanTriplets()
                val chain = if (runtime.worldTransitions.verifyChainIntegrity().valid) "正常" else "异常"
                val funnelStats = runCatching { runtime.semanticPathwayStore.stats().formatCompactLine() }.getOrNull()
                if (funnelStats != null) {
                    "世界模型账本 · 干净三元组 $clean 条 · 哈希链$chain\n符号通路漏斗 · $funnelStats"
                } else {
                    "世界模型账本 · 干净三元组 $clean 条 · 哈希链$chain"
                }
            }.getOrDefault("世界模型账本 · 样本数不可用")
            mainHandler.post {
                if (!activity.isDestroyed && worldStatsRefresh == refresh && isInitializedOf_worldLedgerStatsText()) {
                    worldLedgerStatsText.text = text
                }
            }
        }
    }

    fun refreshEmergencyStatus() {
        val snapshot = EmergencyStopBus.GLOBAL.snapshot()
        val mode1 = runtime.mode1
        if (snapshot.killed && !mode1.runningTask) onSandboxHalted()
        if (!isInitializedOf_emergencyText()) return
        emergencyText.text = if (snapshot.killed) {
            val delay = snapshot.latencyNanos?.let { "%.2f ms".format(it / 1_000_000.0) } ?: "测量中"
            "急停来源 ${snapshot.source}\n最近急停延迟 $delay"
        } else {
            val overlay = when (EmergencyStopForegroundService.overlayStatus().state) {
                OverlayReadyState.STARTING -> "启动中"
                OverlayReadyState.ATTACHED -> "已附着"
                OverlayReadyState.UNAVAILABLE -> "未附着"
                OverlayReadyState.STOPPED -> "未启动"
            }
            "急停悬浮窗 · $overlay"
        }
    }

    internal fun card(title: String, showTitle: Boolean = true) = column().apply {
        setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(14))
        accessibilityPaneTitle = title
        if (showTitle) addView(heading(title).apply { setPadding(0, 0, 0, activity.dp(8)) })
        cardsForBuildingSection() += this
    }

    private fun cardsForBuildingSection(): MutableList<LinearLayout> =
        cardsBySection.getOrPut(buildingSection) { mutableListOf() }

    private fun rowsForBuildingSection(): MutableList<SettingRow> =
        rowsBySection.getOrPut(buildingSection) { mutableListOf() }

    internal fun showSettingsConfirmation(builder: AlertDialog.Builder) {
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        val minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        for (which in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            val button = dialog.getButton(which)
            button.minHeight = maxOf(button.minHeight, minHeight)
        }
    }

    internal fun dividerView() = View(activity).apply {
        setBackgroundColor(palette.borderSubtle)
    }

    internal fun cardLayout() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(12) }
    internal fun spaced(top: Int = 6) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(top) }
    internal fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    internal fun row(title: String, onClick: () -> Unit) = SettingRow(title, onClick).also(rowsForBuildingSection()::add)

    private fun updateCategoryRow(title: String, summary: String, onClick: () -> Unit) =
        MenuCategoryRow(title, summary, onClick).also(updateCategoryRows::add)

    internal fun text(label: String, sp: Float, role: Role = Role.SECONDARY_TEXT) = TextView(activity).apply {
        text = label
        textSize = sp
        MarsLegacyPanelStyler.mark(this, role)
    }

    internal fun heading(label: String) = text(label, 16f, Role.PRIMARY_TEXT).apply {
        typeface = Typeface.DEFAULT_BOLD
        isAccessibilityHeading = true
        setPadding(0, activity.dp(12), 0, activity.dp(6))
    }

    internal fun action(label: String, role: Role, click: () -> Unit) = text(label, 14f, role).apply {
        gravity = Gravity.CENTER
        minHeight = activity.dp(52)
        setPaddingRelative(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
        setOnClickListener { click() }
    }

    internal fun switchRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) = Switch(activity).apply {
        text = label
        textSize = 14f
        isChecked = checked
        minHeight = activity.dp(52)
        setOnCheckedChangeListener { _, enabled -> onChanged(enabled) }
    }

    internal fun field(parent: LinearLayout, label: String, type: Int) = EditText(activity).apply {
        setSingleLine(true)
        inputType = type
        if (isPasswordInputType(type)) {
            transformationMethod = PasswordTransformationMethod.getInstance()
        }
        val minPx = activity.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minHeight = minPx
        minimumHeight = minPx
        minimumWidth = minPx
        id = View.generateViewId()
        val fieldId = id
        parent.addView(text(label, 13f).apply { labelFor = fieldId }, spaced(8))
        parent.addView(this, spaced(4))
    }

    internal inner class MenuCategoryRow(
        title: String,
        initialSummary: String,
        click: () -> Unit,
    ) : LinearLayout(activity) {
        private val titleLabel = text(title, 15f, Role.PRIMARY_TEXT).apply {
            typeface = Typeface.DEFAULT_BOLD
        }
        private val summaryLabel = text(initialSummary, 12f, Role.SECONDARY_TEXT).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val arrow = ImageView(activity)

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(64)
            setPaddingRelative(0, activity.dp(10), 0, activity.dp(10))
            setOnClickListener { click() }
            val textCol = column().apply {
                addView(titleLabel)
                addView(summaryLabel, spaced(2))
            }
            addView(textCol, LayoutParams(0, -2, 1f))
            arrow.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(arrow, LayoutParams(activity.dp(18), activity.dp(18)).apply { marginStart = activity.dp(10) })
            applyPalette()
        }

        fun setSummary(summary: String) {
            summaryLabel.text = summary
        }

        fun setRowEnabled(enabled: Boolean) {
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
        }

        fun applyPalette() {
            background = MarsLegacyPanelStyler.ripple(palette)
            arrow.setImageDrawable(activity.marsIcon(R.drawable.ic_mars_chevron_right, palette.textSecondary, 18))
        }
    }

    internal inner class SettingRow(title: String, click: () -> Unit) : LinearLayout(activity) {
        private val label = text(title, 14f, Role.PRIMARY_TEXT)
        private val value = text("", 13f, Role.SECONDARY_TEXT)
        private val arrow = ImageView(activity)
        private var expanded = false

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = activity.dp(52)
            setPaddingRelative(0, activity.dp(4), 0, activity.dp(4))
            setOnClickListener { click() }
            addView(label, LayoutParams(0, -2, 1f))
            value.apply {
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                visibility = View.GONE
            }
            addView(value, LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) })
            arrow.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            addView(arrow, LayoutParams(activity.dp(18), activity.dp(18)).apply { marginStart = activity.dp(8) })
            applyPalette()
        }

        fun setTitle(title: String) { label.text = title }
        fun setValue(summary: String) {
            value.text = summary
            value.visibility = if (summary.isBlank()) View.GONE else View.VISIBLE
        }
        fun setExpanded(isExpanded: Boolean) {
            expanded = isExpanded
            tintChevron()
        }
        fun applyPalette() {
            background = MarsLegacyPanelStyler.ripple(palette)
            tintChevron()
        }
        private fun tintChevron() {
            val icon = if (expanded) R.drawable.ic_mars_chevron_down else R.drawable.ic_mars_chevron_right
            arrow.setImageDrawable(activity.marsIcon(icon, palette.textSecondary, 18))
        }
    }

    internal val deferredOtaInstallCheck = object : Runnable {
        override fun run() {
            if (deferredOtaApk == null || !canShowMarsOpsUi()) return
            if (runtime.mode1ExecutionActive()) {
                mainHandler.postDelayed(this, SettingsPanelSection.DEFERRED_OTA_CHECK_INTERVAL_MS)
                return
            }
            if (deferredOtaPromptShowing) return
            val apk = deferredOtaApk ?: return
            deferredOtaPromptShowing = true
            showMarsOpsDialog(
                marsOpsDialog("控机任务已结束")
                    .setMessage("更新已下载。安装会重启 Abel 并暂时断开无障碍服务。")
                    .setPositiveButton("继续安装") { _, _ ->
                        deferredOtaPromptShowing = false
                        deferredOtaApk = null
                        launchOtaInstaller(apk)
                    }
                    .setNegativeButton("稍后") { _, _ ->
                        deferredOtaPromptShowing = false
                        deferredOtaApk = null
                    }
                    .setCancelable(false),
            )
        }
    }

    internal enum class Connection { UNCHECKED, CHECKING, CONNECTED, FAILED }

    internal fun isInitializedOf_abelWorkTunnelRow(): Boolean = ::abelWorkTunnelRow.isInitialized
    internal fun isInitializedOf_accessibilityPermRow(): Boolean = ::accessibilityPermRow.isInitialized
    internal fun isInitializedOf_addPoolProfileAction(): Boolean = ::addPoolProfileAction.isInitialized
    internal fun isInitializedOf_apiKey(): Boolean = ::apiKey.isInitialized
    internal fun isInitializedOf_asrPrimaryButton(): Boolean = ::asrPrimaryButton.isInitialized
    internal fun isInitializedOf_asrProgressBar(): Boolean = ::asrProgressBar.isInitialized
    internal fun isInitializedOf_asrSpinner(): Boolean = ::asrSpinner.isInitialized
    internal fun isInitializedOf_asrStatusText(): Boolean = ::asrStatusText.isInitialized
    internal fun isInitializedOf_asrUninstallButton(): Boolean = ::asrUninstallButton.isInitialized
    internal fun isInitializedOf_autonomyLevelRow(): Boolean = ::autonomyLevelRow.isInitialized
    internal fun isInitializedOf_baseUrl(): Boolean = ::baseUrl.isInitialized
    internal fun isInitializedOf_batteryPermRow(): Boolean = ::batteryPermRow.isInitialized
    internal fun isInitializedOf_cascadeModelRow(): Boolean = ::cascadeModelRow.isInitialized
    internal fun isInitializedOf_checkConnection(): Boolean = ::checkConnection.isInitialized

    internal fun isInitializedOf_modelConnectionDot(): Boolean = ::modelConnectionDot.isInitialized

    internal fun isInitializedOf_modelConnectionResult(): Boolean = ::modelConnectionResult.isInitialized

    internal fun isInitializedOf_modelCheckButton(): Boolean = ::modelCheckButton.isInitialized

    internal fun isInitializedOf_saveAndCheckButton(): Boolean = ::saveAndCheckButton.isInitialized

    internal fun isInitializedOf_modelConfigCard(): Boolean = ::modelConfigCard.isInitialized
    internal fun isInitializedOf_connectionDot(): Boolean = ::connectionDot.isInitialized
    internal fun isInitializedOf_connectionResult(): Boolean = ::connectionResult.isInitialized
    internal fun isInitializedOf_connectionSummary(): Boolean = ::connectionSummary.isInitialized
    internal fun isInitializedOf_credentials(): Boolean = ::credentials.isInitialized
    internal fun isInitializedOf_credentialsRow(): Boolean = ::credentialsRow.isInitialized
    internal fun isInitializedOf_customBudgetRow(): Boolean = ::customBudgetRow.isInitialized
    internal fun isInitializedOf_developerDetails(): Boolean = ::developerDetails.isInitialized
    internal fun isInitializedOf_developerSwitch(): Boolean = ::developerSwitch.isInitialized
    internal fun isInitializedOf_effortRow(): Boolean = ::effortRow.isInitialized
    internal fun isInitializedOf_emergencyText(): Boolean = ::emergencyText.isInitialized
    internal fun isInitializedOf_fastBrainSummaryText(): Boolean = ::fastBrainSummaryText.isInitialized
    internal fun isInitializedOf_fastOrchestratorSwitch(): Boolean = ::fastOrchestratorSwitch.isInitialized
    internal fun isInitializedOf_flashEffortRow(): Boolean = ::flashEffortRow.isInitialized
    internal fun isInitializedOf_flashModelRow(): Boolean = ::flashModelRow.isInitialized
    internal fun isInitializedOf_healthText(): Boolean = ::healthText.isInitialized
    internal fun isInitializedOf_hideIdleSwitch(): Boolean = ::hideIdleSwitch.isInitialized
    internal fun isInitializedOf_homeView(): Boolean = ::homeView.isInitialized
    internal fun isInitializedOf_islandAccessibilityAction(): Boolean = ::islandAccessibilityAction.isInitialized
    internal fun isInitializedOf_islandAccessibilityStatus(): Boolean = ::islandAccessibilityStatus.isInitialized
    internal fun isInitializedOf_islandMarsAlertsSwitch(): Boolean = ::islandMarsAlertsSwitch.isInitialized
    internal fun isInitializedOf_islandNotifAccessStatus(): Boolean = ::islandNotifAccessStatus.isInitialized
    internal fun isInitializedOf_islandNotifSwitch(): Boolean = ::islandNotifSwitch.isInitialized
    internal fun isInitializedOf_islandSensitiveSwitch(): Boolean = ::islandSensitiveSwitch.isInitialized
    internal fun isInitializedOf_islandTuneRow(): Boolean = ::islandTuneRow.isInitialized
    internal fun isInitializedOf_keepAliveCheckupRow(): Boolean = ::keepAliveCheckupRow.isInitialized
    internal fun isInitializedOf_keyStatus(): Boolean = ::keyStatus.isInitialized
    internal fun isInitializedOf_languageRow(): Boolean = ::languageRow.isInitialized
    internal fun isInitializedOf_localModelStatusText(): Boolean = ::localModelStatusText.isInitialized
    internal fun isInitializedOf_localModelSwitch(): Boolean = ::localModelSwitch.isInitialized
    internal fun isInitializedOf_locationPermRow(): Boolean = ::locationPermRow.isInitialized
    internal fun isInitializedOf_marsOpsConfigRow(): Boolean = ::marsOpsConfigRow.isInitialized
    internal fun isInitializedOf_missingKeyBanner(): Boolean = ::missingKeyBanner.isInitialized
    internal fun isInitializedOf_modelPoolProfilesBox(): Boolean = ::modelPoolProfilesBox.isInitialized
    internal fun isInitializedOf_modelPoolSlotsBox(): Boolean = ::modelPoolSlotsBox.isInitialized
    internal fun isInitializedOf_modelPoolStatusText(): Boolean = ::modelPoolStatusText.isInitialized
    internal fun isInitializedOf_notificationPermRow(): Boolean = ::notificationPermRow.isInitialized
    internal fun isInitializedOf_oemCheckupContainer(): Boolean = ::oemCheckupContainer.isInitialized
    internal fun isInitializedOf_oemCheckupFeedbackText(): Boolean = ::oemCheckupFeedbackText.isInitialized
    internal fun isInitializedOf_offlineAsrRow(): Boolean = ::offlineAsrRow.isInitialized
    internal fun isInitializedOf_orchestrationHintText(): Boolean = ::orchestrationHintText.isInitialized
    internal fun isInitializedOf_otaSourceRow(): Boolean = ::otaSourceRow.isInitialized
    internal fun isInitializedOf_overlayPermRow(): Boolean = ::overlayPermRow.isInitialized
    internal fun isInitializedOf_pathwayModeRow(): Boolean = ::pathwayModeRow.isInitialized
    internal fun isInitializedOf_pathwayStatsInlineText(): Boolean = ::pathwayStatsInlineText.isInitialized
    internal fun isInitializedOf_personaEditor(): Boolean = ::personaEditor.isInitialized
    internal fun isInitializedOf_personaInput(): Boolean = ::personaInput.isInitialized
    internal fun isInitializedOf_personaRow(): Boolean = ::personaRow.isInitialized
    internal fun isInitializedOf_personaSave(): Boolean = ::personaSave.isInitialized
    internal fun isInitializedOf_priceSwitch(): Boolean = ::priceSwitch.isInitialized
    internal fun isInitializedOf_primaryModelRow(): Boolean = ::primaryModelRow.isInitialized
    internal fun isInitializedOf_providerRow(): Boolean = ::providerRow.isInitialized
    internal fun isInitializedOf_realtimeEndpoint(): Boolean = ::realtimeEndpoint.isInitialized
    internal fun isInitializedOf_realtimeModelRow(): Boolean = ::realtimeModelRow.isInitialized
    internal fun isInitializedOf_shortcutRow(): Boolean = ::shortcutRow.isInitialized
    internal fun isInitializedOf_slowModelRow(): Boolean = ::slowModelRow.isInitialized
    internal fun isInitializedOf_storageInspectorRow(): Boolean = ::storageInspectorRow.isInitialized
    internal fun isInitializedOf_taskTokenControl(): Boolean = ::taskTokenControl.isInitialized
    internal fun isInitializedOf_themeControl(): Boolean = ::themeControl.isInitialized
    internal fun isInitializedOf_updateRow(): Boolean = ::updateRow.isInitialized
    internal fun isInitializedOf_uploadDiagnosticsRow(): Boolean = ::uploadDiagnosticsRow.isInitialized
    internal fun isInitializedOf_voiceRow(): Boolean = ::voiceRow.isInitialized
    internal fun isInitializedOf_voiceprintEnrollButton(): Boolean = ::voiceprintEnrollButton.isInitialized
    internal fun isInitializedOf_voiceprintEnrollmentBanner(): Boolean = ::voiceprintEnrollmentBanner.isInitialized
    internal fun isInitializedOf_voiceprintGateSwitch(): Boolean = ::voiceprintGateSwitch.isInitialized
    internal fun isInitializedOf_voiceprintPrimaryButton(): Boolean = ::voiceprintPrimaryButton.isInitialized
    internal fun isInitializedOf_voiceprintProgressBar(): Boolean = ::voiceprintProgressBar.isInitialized
    internal fun isInitializedOf_voiceprintSpinner(): Boolean = ::voiceprintSpinner.isInitialized
    internal fun isInitializedOf_voiceprintStatusText(): Boolean = ::voiceprintStatusText.isInitialized
    internal fun isInitializedOf_voiceprintUninstallButton(): Boolean = ::voiceprintUninstallButton.isInitialized
    internal fun isInitializedOf_warmSwitch(): Boolean = ::warmSwitch.isInitialized
    internal fun isInitializedOf_webSearchConfigRow(): Boolean = ::webSearchConfigRow.isInitialized
    internal fun isInitializedOf_worldLedgerStatsText(): Boolean = ::worldLedgerStatsText.isInitialized

    internal companion object {
        const val DEFERRED_OTA_CHECK_INTERVAL_MS = 1_000L
        val DIAGNOSTIC_CONFIG_ERRORS = setOf(
            MarsOpsDiagnosticsUploader.ErrorKind.INVALID_TOKEN,
            MarsOpsDiagnosticsUploader.ErrorKind.INVALID_URL,
            MarsOpsDiagnosticsUploader.ErrorKind.UNAUTHORIZED,
        )
        val EMERGENCY_SHORTCUTS = listOf("关闭", "蓝牙媒体键", "耳机线控")
        val EFFORT_OPTIONS = mapOf(
            ReasoningEffort.DEFAULT to "旧版默认（关闭）",
            ReasoningEffort.AUTO to "自动策略",
            ReasoningEffort.NONE to "关闭",
            ReasoningEffort.MINIMAL to "极简",
            ReasoningEffort.LOW to "低",
            ReasoningEffort.MEDIUM to "中",
            ReasoningEffort.HIGH to "高",
        )
    }
}
