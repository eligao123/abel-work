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

internal const val SETTINGS_MIN_TOUCH_TARGET_DP = 48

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
    private val activity: Activity,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val panelData: TaskPanelData,
    private val theme: MarsThemeController,
    private val openSoulArchive: () -> Unit,
    private val openPersonaDocument: () -> Unit,
    private val openOfflineAsrZip: (String) -> Unit,
    private val openCamPlusZip: () -> Unit,
    private val requestEnrollmentMicPermission: () -> Unit,
    private val openOverlaySettings: () -> Unit,
    private val requestNotificationPermission: () -> Unit,
    private val openLocationPermission: () -> Unit,
    private val openWorkspace: () -> Unit,
    private val onSandboxHalted: () -> Unit,
    private val onExperienceChanged: (MarsExperienceMode) -> Unit,
    private val onCloudConfigChanged: (EncryptedConfigStore.CloudSettings) -> Unit,
    private val authorizeTrustedHostChange: (String, (Boolean) -> Unit) -> Unit = { _, onDecision -> onDecision(false) },
    private val onRequestFullExit: () -> Unit = {},
    private val abelWorkTunnelControllerProvider: (() -> AbelWorkTunnelController)? = null,
    private val onOpenAbelWorkTunnelDialog: (() -> Unit)? = null,
    private val onImportLocalGguf: (() -> Unit)? = null,
) {
    private var palette = theme.palette()
    private val root = column()
    private val cardsBySection = linkedMapOf<MarsSettingsSection?, MutableList<LinearLayout>>()
    private val rowsBySection = linkedMapOf<MarsSettingsSection?, MutableList<SettingRow>>()
    private var buildingSection: MarsSettingsSection? = null
    private val sectionRegistry = LazySectionRegistry<MarsSettingsSection, LinearLayout>()
    private val paletteTracker = SectionPaletteVersionTracker<MarsSettingsSection>()
    private var agyAcpCard: LinearLayout? = null
    private var localModelCard: LinearLayout? = null
    private var modelPoolCard: LinearLayout? = null
    private var modelPool = ModelPoolConfig()
    private var modelPoolLoaded = false
    private var modelPoolError: String? = null
    private lateinit var modelPoolStatusText: TextView
    private lateinit var modelPoolProfilesBox: LinearLayout
    private lateinit var modelPoolSlotsBox: LinearLayout
    private lateinit var addPoolProfileAction: TextView
    private val categoryRows = linkedMapOf<MarsSettingsSection, MenuCategoryRow>()
    private lateinit var homeView: LinearLayout
    private val modelActions = mutableListOf<View>()
    private var layout = MarsSettingsLayoutState(activeSection = null, apiCredentialsExpanded = false)
    var onNavigationChanged: ((MarsSettingsSection?) -> Unit)? = null
    private var cloud = EncryptedConfigStore.CloudSettings()
    private var profile = cloud.providerSettings()
    private var candidates = ModelCandidates()
    private var ready = false
    private var busy = false
    private var inspecting = false
    private var connectionRequest = 0L
    private var connection = Connection.UNCHECKED
    private var worldStatsRefresh = 0
    private var cachedStorageBrief: String = "点击体检 / 0-Token 清理"
    private var otaInProgress = false
    private var deferredOtaApk: File? = null
    private var deferredOtaPromptShowing = false
    private var diagnosticsInProgress = false
    private var trajectorySwitch: Switch? = null
    private var trajectoryStats: TextView? = null

    private lateinit var updateRow: MenuCategoryRow
    private lateinit var otaSourceRow: MenuCategoryRow
    private lateinit var uploadDiagnosticsRow: MenuCategoryRow
    private lateinit var marsOpsConfigRow: MenuCategoryRow
    private lateinit var auditedNodeConfigRow: MenuCategoryRow
    private lateinit var abelWorkTunnelRow: MenuCategoryRow
    private lateinit var webSearchConfigRow: MenuCategoryRow
    private val updateCategoryRows = mutableListOf<MenuCategoryRow>()
    private val developerOnlyHomeItems = mutableListOf<Pair<View, View?>>()
    private lateinit var providerRow: SettingRow
    private lateinit var primaryModelRow: SettingRow
    private lateinit var credentialsRow: SettingRow
    private lateinit var missingKeyBanner: TextView
    private lateinit var shortcutRow: SettingRow
    private lateinit var slowModelRow: SettingRow
    private lateinit var cascadeModelRow: SettingRow
    private lateinit var realtimeModelRow: SettingRow
    private lateinit var effortRow: SettingRow
    private lateinit var customBudgetRow: SettingRow
    private lateinit var credentials: LinearLayout
    private lateinit var developerDetails: LinearLayout
    private var workstationRemotePanel: WorkstationRemotePanelSection? = null
    private var abelWorkTunnelController: AbelWorkTunnelController? = null
    private var sharedAbelWorkTunnelState: AbelWorkTunnelUiState? = null
    private var abelWorkTunnelListener: ((AbelWorkTunnelUiState) -> Unit)? = null
    private lateinit var warmSwitch: Switch
    private lateinit var languageRow: SettingRow
    private lateinit var voiceRow: SettingRow
    private lateinit var offlineAsrRow: SettingRow
    private lateinit var voiceprintSpinner: Spinner
    private lateinit var voiceprintStatusText: TextView
    private lateinit var voiceprintProgressBar: ProgressBar
    private lateinit var voiceprintPrimaryButton: TextView
    private lateinit var voiceprintUninstallButton: TextView
    private lateinit var asrSpinner: Spinner
    private lateinit var asrStatusText: TextView
    private lateinit var asrProgressBar: ProgressBar
    private lateinit var asrPrimaryButton: TextView
    private lateinit var asrUninstallButton: TextView
    private lateinit var voiceprintEnrollmentBanner: TextView
    private lateinit var voiceprintGateSwitch: Switch
    private lateinit var voiceprintEnrollButton: TextView
    private var selectedVoiceprintModelId: String? = null
    private var selectedAsrModelId: String? = null
    private var justUnlockedVoiceprintModelId: String? = null
    private var lastVoiceprintOptionKeys: List<Pair<String, String>> = emptyList()
    private var lastAsrOptionKeys: List<Pair<String, String>> = emptyList()
    private var syncingVoiceprintSpinner = false
    private var syncingAsrSpinner = false
    private var currentVoiceModelUi: VoiceModelPickerUiModel? = null
    private var llmTrustBadge: TextView? = null
    private var llmCatalogStatusText: TextView? = null
    private var llmCatalogRevisionText: TextView? = null
    private var llmCatalogUrlInput: EditText? = null
    private var llmAllowUnsignedSwitch: Switch? = null
    private var llmSpinner: Spinner? = null
    private var llmRecommendedBadge: TextView? = null
    private var llmMetaText: TextView? = null
    private var llmProgressBar: ProgressBar? = null
    private var llmDownloadButton: TextView? = null
    private var llmCancelButton: TextView? = null
    private var llmUninstallButton: TextView? = null
    private var llmActivateButton: TextView? = null
    private var llmImportButton: TextView? = null
    private var llmFallbackSpinner: Spinner? = null
    private var selectedOfflineLlmModelId: String? = null
    private var lastOfflineLlmOptionKeys: List<Pair<String, String>> = emptyList()
    private var syncingOfflineLlmSpinner = false
    private var syncingFallbackModeSpinner = false
    private var localModelListener: ((LocalModelPackageSnapshot) -> Unit)? = null
    private var offlinePackListener: ((OfflineVoicePackSnapshot) -> Unit)? = null
    private val localModelPackageManager: LocalModelPackageManager by lazy {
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
    private val lastEnrollmentPromptRef = java.util.concurrent.atomic.AtomicReference<CharArray?>(null)
    private val modelAwareEnrollmentController: VoiceEnrollmentController by lazy {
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
    private lateinit var personaRow: SettingRow
    private lateinit var personaEditor: LinearLayout
    private lateinit var personaInput: EditText
    private lateinit var personaSave: TextView
    private var activePersona = PersonaConfiguration(PersonaPreference.DEFAULT)
    @Volatile private var importRequest = 0L
    private var selectedPersona = PersonaStyle.WARM_STEADY
    private lateinit var autonomyLevelRow: SettingRow
    private lateinit var hideIdleSwitch: Switch
    private lateinit var islandTuneRow: SettingRow
    private var activeIslandPreviewDialog: AlertDialog? = null
    private lateinit var islandNotifSwitch: Switch
    private lateinit var islandMarsAlertsSwitch: Switch
    private lateinit var islandSensitiveSwitch: Switch
    private lateinit var islandNotifAccessStatus: TextView
    private lateinit var islandAccessibilityStatus: TextView
    private lateinit var islandAccessibilityAction: TextView
    private lateinit var accessibilityPermRow: SettingRow
    private lateinit var batteryPermRow: SettingRow
    private lateinit var keepAliveCheckupRow: SettingRow
    private lateinit var overlayPermRow: SettingRow
    private lateinit var notificationPermRow: SettingRow
    private lateinit var locationPermRow: SettingRow
    private lateinit var storageInspectorRow: SettingRow
    private lateinit var developerSwitch: Switch
    private lateinit var priceSwitch: Switch
    private lateinit var fastOrchestratorSwitch: Switch
    private lateinit var localModelSwitch: Switch
    private lateinit var flashModelRow: SettingRow
    private lateinit var flashEffortRow: SettingRow
    private lateinit var pathwayModeRow: SettingRow
    private lateinit var pathwayStatsInlineText: TextView
    private lateinit var orchestrationHintText: TextView
    private lateinit var localModelStatusText: TextView
    private lateinit var themeControl: MarsSegmentedControlView
    private lateinit var taskTokenControl: MarsSegmentedControlView
    private lateinit var connectionDot: View
    private lateinit var connectionSummary: TextView
    private lateinit var connectionResult: TextView
    private lateinit var checkConnection: TextView
    private lateinit var realtimeEndpoint: TextView
    private lateinit var baseUrl: EditText
    private lateinit var apiKey: EditText
    private lateinit var healthText: TextView
    private lateinit var worldLedgerStatsText: TextView
    private lateinit var emergencyText: TextView
    private lateinit var keyStatus: TextView
    private lateinit var fastBrainSummaryText: TextView
    private lateinit var oemCheckupFeedbackText: TextView
    private lateinit var oemCheckupContainer: LinearLayout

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
        if (::homeView.isInitialized) {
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
                if (::themeControl.isInitialized) {
                    themeControl.select(MarsSettingsOptions.themes.indexOfFirst { it.first == theme.mode })
                }
                if (::warmSwitch.isInitialized) warmSwitch.isChecked = theme.warmNightText
                if (::hideIdleSwitch.isInitialized) hideIdleSwitch.isChecked = control.hideEdgeHandleWhenIdle
                renderDynamicIslandPreferences()
            }
            MarsSettingsSection.SECURITY_STORAGE -> {
                renderControlPreferences()
                refreshPermissionRows()
                refreshEmergencyStatus()
                if (::storageInspectorRow.isInitialized) storageInspectorRow.setValue(cachedStorageBrief)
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

    private fun showChildSettings() {
        val brand = AccessibilityKeepAliveGuide.brand(Build.MANUFACTURER, Build.BRAND)
        val settings = column().apply { setPadding(activity.dp(16), activity.dp(8), activity.dp(16), activity.dp(12)) }
        lateinit var dialog: AlertDialog
        settings.addView(switchRow("进入主页自动听说话（无手模式）", runtime.experience.handsFreeAutoListen) {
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
                .setView(ScrollView(activity).apply { addView(settings) })
                .setNegativeButton("关闭", null),
        )
    }

    private fun editFamilyDictionary() {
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

    private fun showFamilyDictionaryEditor(entries: List<FamilyTerm>) {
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
                .setView(ScrollView(activity).apply { addView(editor) })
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

    private fun authorizeCareSettings(title: String, onVerified: () -> Unit) {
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

    private fun showCareSettingsDialog(builder: AlertDialog.Builder): AlertDialog =
        MarsLegacyPanelStyler.showDialog(builder, palette).also { dialog ->
            for (which in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
                dialog.getButton(which)?.apply {
                    isSingleLine = false
                    minHeight = activity.dp(52)
                }
            }
        }

    private fun careAction(label: String, click: () -> Unit): View =
        action(label, Role.PRIMARY_ACTION, click).apply {
            textSize = 20f
            isSingleLine = false
            minHeight = activity.dp(52)
        }

    /** Level 1: One-screen scannable overview of the 5 top-level settings categories. */
    private fun buildHomeView(): LinearLayout = column().apply {
        val statusCard = card("连接状态", showTitle = false).apply {
            connectionDot = View(activity)
            connectionSummary = text("正在读取设置…", 13f, Role.SECONDARY_TEXT).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
            }
            checkConnection = action("检测连接", Role.PILL_ACTION, ::inspectConnection).apply {
                minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            }
            val statusRow = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(connectionDot, LinearLayout.LayoutParams(activity.dp(8), activity.dp(8)).apply { marginEnd = activity.dp(8) })
                addView(connectionSummary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) })
                addView(checkConnection, LinearLayout.LayoutParams(-2, -2))
            }
            addView(statusRow)
            connectionResult = text("", 12f, Role.HINT).apply {
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
                visibility = View.GONE
                setPadding(0, activity.dp(6), 0, activity.dp(2))
            }
            addView(connectionResult)
            missingKeyBanner = action("尚未配置 API Key · 点此前往「模型与智能编排」配置", Role.PRIMARY_ACTION) {
                layout = layout.copy(apiCredentialsExpanded = true)
                renderFolds()
                openSection(MarsSettingsSection.MODEL_ORCHESTRATION)
            }.apply {
                visibility = View.GONE
            }
            addView(missingKeyBanner, spaced(8))
        }
        addView(statusCard, cardLayout())

        val developerMode = isDeveloperModeEnabled()
        val menuCard = card("设置分类", showTitle = false).apply {
            MarsSettingsSection.entries.forEachIndexed { idx, section ->
                if (idx > 0) addView(dividerView(), LinearLayout.LayoutParams(-1, activity.dp(1)))
                val entry = MenuCategoryRow(
                    section.title,
                    org.mobileagent.v2.app.ui.input.MarsSettingsPresentation.sectionDescription(section, developerMode),
                ) {
                    openSection(section)
                }
                categoryRows[section] = entry
                addView(entry)
            }
        }
        addView(menuCard, cardLayout())

        val updateCard = card("应用更新", showTitle = false).apply {
            updateRow = updateCategoryRow("应用更新", "", ::checkOtaUpdate)
            webSearchConfigRow = updateCategoryRow("联网搜索引擎", "", ::showWebSearchConfigDialog)
            abelWorkTunnelRow = updateCategoryRow(AbelWorkTunnelCopy.ENTRY_TITLE, AbelWorkTunnelCopy.UNPAIRED_SUMMARY, ::showAbelWorkTunnelDialog)
            otaSourceRow = updateCategoryRow("应用更新源", "", ::showOtaSourceDialog)
            uploadDiagnosticsRow = updateCategoryRow("上传诊断日志", "", ::confirmDiagnosticsUpload)
            marsOpsConfigRow = updateCategoryRow("Mars Ops 后台配置", "", ::showMarsOpsConfig)
            auditedNodeConfigRow = updateCategoryRow("远程受审工作站", "", ::showAuditedNodeConfig)
            developerOnlyHomeItems.clear()
            val developerRows = setOf(otaSourceRow, uploadDiagnosticsRow, marsOpsConfigRow, auditedNodeConfigRow)
            listOf(
                updateRow,
                webSearchConfigRow,
                abelWorkTunnelRow,
                otaSourceRow,
                uploadDiagnosticsRow,
                marsOpsConfigRow,
                auditedNodeConfigRow,
            ).forEachIndexed { index, settingRow ->
                val divider = if (index > 0) dividerView().also { addView(it, LinearLayout.LayoutParams(-1, activity.dp(1))) } else null
                addView(settingRow)
                if (settingRow in developerRows) developerOnlyHomeItems.add(settingRow to divider)
            }
            updateMarsOpsRows()
        }
        addView(updateCard, cardLayout())

        val careCard = card("体验模式", showTitle = false).apply {
            addView(row("开启关怀模式") {
                val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                    .setTitle("开启关怀模式")
                    .setMessage("主页将显示大字和语音快捷操作。标准模式的语音和交流设置会保留。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("开启") { _, _ -> onExperienceChanged(MarsExperienceMode.ELDER_CARE) }
                showSettingsConfirmation(builder)
            })
        }
        addView(careCard, cardLayout())
    }

    private fun updateMarsOpsRows() {
        val developerMode = isDeveloperModeEnabled()
        val devVis = if (developerMode) View.VISIBLE else View.GONE
        developerOnlyHomeItems.forEach { (settingRow, divider) ->
            settingRow.visibility = devVis
            divider?.visibility = devVis
        }
        if (::updateRow.isInitialized) updateRow.setRowEnabled(ready && !otaInProgress)
        if (::otaSourceRow.isInitialized) {
            otaSourceRow.setRowEnabled(ready && !otaInProgress)
            val sourceSummary = when {
                !ready -> "读取配置中…"
                cloud.otaSource == EncryptedConfigStore.OtaUpdateSource.GITHUB -> {
                    val tokenTag = if (!cloud.githubOtaToken.isNullOrBlank()) "PAT 已配置" else "公开源 · 免令牌"
                    "GitHub · ${cloud.githubOtaRepo} ($tokenTag)"
                }
                else -> "本地 Mars Ops"
            }
            otaSourceRow.setSummary(sourceSummary)
        }
        if (::updateRow.isInitialized) {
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
        if (::uploadDiagnosticsRow.isInitialized) {
            uploadDiagnosticsRow.setRowEnabled(ready && !diagnosticsInProgress)
        }
        if (::marsOpsConfigRow.isInitialized) marsOpsConfigRow.setRowEnabled(ready)
        val hasToken = !cloud.marsOpsToken.isNullOrBlank()
        if (::uploadDiagnosticsRow.isInitialized) {
            uploadDiagnosticsRow.setSummary(when {
                !ready -> "读取配置中…"
                diagnosticsInProgress -> "上传中…"
                hasToken -> "上传到 Mars Ops"
                else -> "未配置 Ops 令牌"
            })
        }
        val address = Uri.parse(cloud.marsOpsBaseUrl).encodedAuthority.orEmpty()
        val tokenStatus = if (hasToken) "令牌已配置" else "无令牌"
        val autoLabel = if (cloud.marsOpsAutoUpload && hasToken) " · 自动上报开" else ""
        if (::marsOpsConfigRow.isInitialized) {
            marsOpsConfigRow.setSummary(if (ready) "$address · $tokenStatus$autoLabel" else "读取配置中…")
        }
        if (::webSearchConfigRow.isInitialized) {
            webSearchConfigRow.setRowEnabled(ready)
            val provider = cloud.webSearchProvider.trim().lowercase()
            val searchSummary = when {
                !ready -> "读取配置中…"
                provider.isEmpty() -> "内置免 Key（VPN 兼容）"
                !cloud.webSearchApiKey.isNullOrBlank() -> "${provider.uppercase()} · Key 已配置"
                cloud.webSearchBaseUrl.isNotBlank() -> "${provider.uppercase()} · 自定义端点"
                else -> "${provider.uppercase()} · 未填 Key（走内置）"
            }
            webSearchConfigRow.setSummary(searchSummary)
        }
        if (::abelWorkTunnelRow.isInitialized) {
            refreshAbelWorkTunnelSummary()
        }
    }

    private fun showAbelWorkTunnelDialog() {
        if (!canShowMarsOpsUi()) return
        val openDialog = onOpenAbelWorkTunnelDialog
        if (openDialog != null) {
            openDialog.invoke()
            return
        }
        val controller = ensureAbelWorkTunnelController()
        AbelWorkTunnelDialog(activity, controller, palette, isDeveloperModeEnabled()).show()
    }

    private fun ensureAbelWorkTunnelController(): AbelWorkTunnelController {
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

    private fun applyAbelWorkTunnelSummary(state: AbelWorkTunnelUiState? = null) {
        if (!::abelWorkTunnelRow.isInitialized) return
        val resolved = state ?: abelWorkTunnelController?.state ?: sharedAbelWorkTunnelState ?: return
        abelWorkTunnelRow.setSummary(AbelWorkTunnelCopy.entrySummary(resolved.pairedHosts, isDeveloperModeEnabled()))
    }

    /** MainActivity pushes shared-controller snapshots here so the settings row stays in sync. */
    fun applySharedAbelWorkTunnelState(state: AbelWorkTunnelUiState) {
        sharedAbelWorkTunnelState = state
        if (::abelWorkTunnelRow.isInitialized) {
            applyAbelWorkTunnelSummary(state)
        }
    }

    private fun refreshAbelWorkTunnelSummary(rescan: Boolean = false) {
        if (!::abelWorkTunnelRow.isInitialized) return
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

    private fun releaseAbelWorkTunnel() {
        val controller = abelWorkTunnelController ?: return
        abelWorkTunnelListener?.let(controller::removeListener)
        abelWorkTunnelListener = null
        abelWorkTunnelController = null
        if (abelWorkTunnelControllerProvider == null) {
            controller.close()
        }
    }

    private fun showWebSearchConfigDialog() {
        if (!canShowMarsOpsUi() || !ready) return
        val content = marsOpsDialogContent()
        val providers = listOf("" to "内置免 Key（Bing/DDG/维基）", "tavily" to "Tavily Search API", "brave" to "Brave Search API", "serper" to "Serper Google API", "searxng" to "自建 SearXNG")
        var selectedIdx = providers.indexOfFirst { it.first == cloud.webSearchProvider.trim().lowercase() }.coerceAtLeast(0)
        val providerSelector = MarsSegmentedControlView(activity).apply {
            setOptions(listOf("内置", "Tavily", "Brave", "Serper", "SearXNG"), selectedIdx) { idx ->
                selectedIdx = idx
            }
        }
        content.addView(text("选择搜索引擎（留空 Key 将自动使用内置免 Key 多源检索）", 12f, Role.HINT), spaced(2))
        content.addView(providerSelector, spaced(6))
        val customUrl = field(content, "自定义 Endpoint URL（SearXNG/中转可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(cloud.webSearchBaseUrl)
            hint = "https://search.example.com/search"
        }
        val hasKey = !cloud.webSearchApiKey.isNullOrBlank()
        val searchKey = field(content, "Search API Key（可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            hint = if (hasKey) "已配置，留空保持不变" else "输入 Tavily / Brave / Serper API Key"
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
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
            listOfNotNull(save, clear, cancel, customUrl, searchKey).forEach { it.isEnabled = !saving }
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
            panelData.saveWebSearchConfigAsync(chosenProvider, rawUrl, enteredKey, clearApiKey = clearKey) { result ->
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

    private fun showMarsOpsConfig() {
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
                address.error = "请输入有效的 HTTPS 地址，或使用允许的局域网/回环 HTTP 地址"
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

    internal fun showAuditedNodeConfig() {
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
            .setView(ScrollView(activity).apply { addView(content) })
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

    private fun confirmDiagnosticsUpload() {
        if (!canShowMarsOpsUi() || !ready || diagnosticsInProgress) return
        if (cloud.marsOpsToken.isNullOrBlank()) {
            showMarsOpsDialog(marsOpsDialog("请先配置访问令牌")
                .setMessage("上传诊断日志需要 Mars Ops 令牌。")
                .setPositiveButton("前往配置") { _, _ -> showMarsOpsConfig() }
                .setNegativeButton("取消", null))
            return
        }
        val content = marsOpsDialogContent()
        val note = field(content, "问题描述备注（可选）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE).apply {
            setSingleLine(false)
            maxLines = 4
        }
        showMarsOpsDialog(marsOpsDialog("上传诊断日志")
            .setMessage("将最近的会话、步骤、转换记录和诊断日志发送到当前配置的 Mars Ops。")
            .setView(content)
            .setPositiveButton("确认上传") { _, _ -> uploadDiagnostics(note.text.toString().trim().ifEmpty { null }) }
            .setNegativeButton("取消", null))
    }

    private fun uploadDiagnostics(userNote: String?) {
        if (!canShowMarsOpsUi() || diagnosticsInProgress) return
        diagnosticsInProgress = true
        updateMarsOpsRows()
        val waiting = showMarsOpsDialog(marsOpsDialog("上传诊断日志")
            .setMessage("正在上传诊断日志…")
            .setCancelable(false))
        panelData.uploadDiagnosticsAsync(userNote) { outcome ->
            if (!canShowMarsOpsUi()) return@uploadDiagnosticsAsync
            diagnosticsInProgress = false
            updateMarsOpsRows()
            if (!waiting.isShowing) return@uploadDiagnosticsAsync
            waiting.dismiss()
            val result = outcome.getOrNull()
            val builder = when (result) {
                is MarsOpsDiagnosticsUploader.Result.Success -> marsOpsDialog("诊断报告已上传")
                    .setMessage("报告 #${result.reportId}\n会话 ${result.sessionCount} · 步骤 ${result.stepCount}\n" +
                        "转换 ${result.transitionCount} · 日志 ${result.diagLineCount}")
                is MarsOpsDiagnosticsUploader.Result.Failure -> marsOpsDialog("诊断上传失败").setMessage(result.message)
                null -> marsOpsDialog("诊断上传失败").setMessage("无法读取本机诊断配置，请重试。")
            }
            if (result is MarsOpsDiagnosticsUploader.Result.Failure && result.kind in DIAGNOSTIC_CONFIG_ERRORS) {
                builder.setNeutralButton("前往配置") { _, _ -> showMarsOpsConfig() }
            }
            showMarsOpsDialog(builder.setPositiveButton("知道了", null))
        }
    }

    private fun checkOtaUpdate() {
        if (!canShowMarsOpsUi() || !ready || otaInProgress) return
        otaInProgress = true
        updateMarsOpsRows()
        val waiting = showMarsOpsDialog(marsOpsDialog("应用更新")
            .setMessage("正在检查更新…")
            .setCancelable(false))
        panelData.checkOtaUpdateAsync { outcome ->
            if (!canShowMarsOpsUi()) return@checkOtaUpdateAsync
            otaInProgress = false
            updateMarsOpsRows()
            if (!waiting.isShowing) return@checkOtaUpdateAsync
            waiting.dismiss()
            showOtaCheckResult(outcome.getOrNull())
        }
    }

    private fun showOtaCheckResult(result: MarsOpsOtaClient.CheckResult?) {
        val developerMode = isDeveloperModeEnabled()
        val builder = when (result) {
            is MarsOpsOtaClient.CheckResult.UpdateAvailable -> {
                val release = result.release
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
                }
                marsOpsDialog("发现应用更新").setMessage(message)
                    .setPositiveButton("立即下载并安装") { _, _ -> downloadOtaRelease(release) }
                    .setNegativeButton("稍后", null)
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
                val dialogBuilder = marsOpsDialog("暂无可用更新").setMessage(msg)
                if (developerMode) {
                    dialogBuilder.setPositiveButton("配置更新源") { _, _ -> showOtaSourceDialog() }
                        .setNegativeButton("关闭", null)
                } else {
                    dialogBuilder.setPositiveButton("关闭", null)
                }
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
                if (developerMode) {
                    dialogBuilder.setNegativeButton("配置更新源") { _, _ -> showOtaSourceDialog() }
                } else {
                    dialogBuilder.setNegativeButton("关闭", null)
                }
            }
        }
        showMarsOpsDialog(builder.withOtaBrowser())
    }

    private fun downloadOtaRelease(release: MarsOpsOtaClient.OtaRelease) {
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
        panelData.downloadOtaReleaseAsync(release, cancelled::get, { downloaded, total ->
            if (canShowMarsOpsUi() && waiting.isShowing && !cancelled.get()) {
                val percent = (downloaded * 100 / total).toInt()
                progress.progress = percent
                status.text = "正在下载 $percent%（${formatApkSize(downloaded)} / ${formatApkSize(total)} MB）"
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

    private fun launchOtaInstaller(apk: File) {
        if (!canShowMarsOpsUi()) return
        if (runtime.mode1ExecutionActive()) {
            deferredOtaApk = apk
            marsOpsToast("更新已下载。控机任务结束后会提示继续安装。")
            mainHandler.postDelayed(deferredOtaInstallCheck, DEFERRED_OTA_CHECK_INTERVAL_MS)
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
                        .withOtaBrowser(),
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

    private val deferredOtaInstallCheck = object : Runnable {
        override fun run() {
            if (deferredOtaApk == null || !canShowMarsOpsUi()) return
            if (runtime.mode1ExecutionActive()) {
                mainHandler.postDelayed(this, DEFERRED_OTA_CHECK_INTERVAL_MS)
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

    private fun showOtaInstallError(title: String, message: String) {
        showMarsOpsDialog(marsOpsDialog(title).setMessage(message).setPositiveButton("关闭", null).withOtaBrowser())
    }

    private fun otaFailureMessage(kind: MarsOpsOtaClient.ErrorKind, status: Int?): String =
        OtaUiPolicy.checkFailureMessage(
            source = cloud.otaSource,
            kind = kind,
            status = status,
            githubTokenConfigured = !cloud.githubOtaToken.isNullOrBlank(),
            developerMode = isDeveloperModeEnabled(),
        )

    private fun formatApkSize(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / (1024.0 * 1024))

    private fun AlertDialog.Builder.withOtaBrowser(): AlertDialog.Builder =
        setNeutralButton(if (isDeveloperModeEnabled()) "浏览器打开 OTA 页" else "浏览器打开下载页") { _, _ ->
            openUpdatePage()
        }

    private fun openUpdatePage() {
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

    private fun showOtaSourceDialog() {
        if (!canShowMarsOpsUi() || !ready) return
        val content = marsOpsDialogContent()
        val sources = EncryptedConfigStore.OtaUpdateSource.entries
        var selectedIdx = sources.indexOf(cloud.otaSource).coerceAtLeast(0)
        val sourceSelector = MarsSegmentedControlView(activity).apply {
            setOptions(sources.map { it.labelZh }, selectedIdx) { idx ->
                selectedIdx = idx
            }
        }
        content.addView(text("选择更新下载源（push 代码到 GitHub 后可直接在手机检出新版）", 12f, Role.HINT), spaced(2))
        content.addView(sourceSelector, spaced(6))
        val repoInput = field(content, "GitHub 仓库（owner/repo）", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI).apply {
            setText(cloud.githubOtaRepo)
            hint = EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO
        }
        val tokenInput = field(
            content,
            if (cloud.githubOtaToken.isNullOrBlank()) "GitHub PAT（公开仓库留空；私有仓库填 Contents:Read）" else "新 GitHub Token（留空保持已保存）",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        ).apply {
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        val buttons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val save = action("保存", Role.PRIMARY_ACTION) {}
        val clear = if (!cloud.githubOtaToken.isNullOrBlank()) {
            action("清空 Token", Role.DANGER_ACTION) {}
        } else null
        buttons.addView(save, LinearLayout.LayoutParams(0, -2, 1f))
        if (clear != null) {
            buttons.addView(clear, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) })
        }
        content.addView(buttons, spaced(8))

        val dialog = showMarsOpsDialog(
            marsOpsDialog("应用更新源配置")
                .setView(content)
                .setNegativeButton("关闭", null),
        )
        fun persist(clearToken: Boolean) {
            val chosenSource = sources.getOrElse(selectedIdx) { EncryptedConfigStore.OtaUpdateSource.GITHUB }
            val repo = repoInput.text.toString().trim().ifEmpty { EncryptedConfigStore.DEFAULT_GITHUB_OTA_REPO }
            if (GithubOtaClient.normalizeRepoSlug(repo) == null) {
                marsOpsToast("GitHub 仓库格式应为 owner/repo")
                return
            }
            val tokenText = tokenInput.text.toString().trim().takeIf { it.isNotEmpty() }
            save.isEnabled = false
            clear?.isEnabled = false
            panelData.saveOtaSourceConfigAsync(chosenSource, repo, tokenText, clearToken) { result ->
                if (!canShowMarsOpsUi()) return@saveOtaSourceConfigAsync
                result.onSuccess { saved ->
                    cloud = saved
                    updateMarsOpsRows()
                    onCloudConfigChanged(saved)
                    if (dialog.isShowing) dialog.dismiss()
                    marsOpsToast(if (clearToken) "已清除 GitHub Token" else "应用更新源已保存")
                }.onFailure {
                    if (dialog.isShowing) {
                        save.isEnabled = true
                        clear?.isEnabled = true
                        marsOpsToast("保存更新源失败，请检查格式")
                    }
                }
            }
        }
        save.setOnClickListener { persist(clearToken = false) }
        clear?.setOnClickListener { persist(clearToken = true) }
    }

    private fun openMarsOpsIntent(intent: Intent, error: String): Boolean {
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

    private fun marsOpsDialog(title: String): AlertDialog.Builder =
        MarsLegacyPanelStyler.dialogBuilder(activity, palette).setTitle(title)

    private fun marsOpsDialogContent(): LinearLayout = column().apply {
        setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(6))
    }

    private fun showMarsOpsDialog(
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

    private fun canShowMarsOpsUi(): Boolean = !activity.isFinishing && !activity.isDestroyed

    private fun marsOpsToast(message: String) {
        if (canShowMarsOpsUi()) Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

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
                if (::modelPoolProfilesBox.isInitialized) renderModelPoolCard()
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
        if (!::modelPoolStatusText.isInitialized || !::modelPoolProfilesBox.isInitialized ||
            !::modelPoolSlotsBox.isInitialized || !::addPoolProfileAction.isInitialized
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
                setValue(ModelPoolSettingsPolicy.formatProfileSummary(poolProfile))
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
                    importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
                    imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
                    isSaveEnabled = false
                }
                addView(action("保存凭据", Role.PRIMARY_ACTION) { saveProfile(validateInputs = true) }, spaced())
                addView(action("清除当前服务商 Key", Role.DANGER_ACTION, ::confirmClearKey), spaced())
            }
            modelActions += listOf(providerRow, primaryModelRow, credentials, baseUrl, apiKey)
            modelActions += List(credentials.childCount) { credentials.getChildAt(it) }
            addView(credentials)
            effortRow = row(ModelOrchestrationCopy.effortRowTitle(isDeveloperModeEnabled()), ::chooseEffort)
            addView(effortRow)
            modelActions += effortRow
        }
        addView(modelCard, cardLayout())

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
        addView(embeddingCard, cardLayout())
        cardsForBuildingSection() += embeddingCard

        val poolCard = buildModelPoolSection()
        modelPoolCard = poolCard
        addView(poolCard, cardLayout())

        addView(buildAgyAcpSection(), cardLayout())

        val advancedParameters = column()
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

    private fun buildLocalModelPickerCard(): LinearLayout = card("本机语音与声纹模型").apply {
        addView(text("下拉选型后可直接下载并校验 SHA-256（优先本地 Mars Ops 托管源，失败自动回退上游）。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT))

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

    private fun buildLocalLlmCatalogCard(): LinearLayout = card("本机离线大模型").apply {
        val prefs = MarsControlPrefsStore.load(activity).offlineAsr
        addView(text("断网或纯本机模式时自动接管，全程不上传云端。", MarsType.CAPTION_SP, Role.SECONDARY_TEXT))

        val statusRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        llmTrustBadge = text("内置默认目录", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(activity.dp(10), activity.dp(4), activity.dp(10), activity.dp(4))
            background = MarsLegacyPanelStyler.rounded(activity, palette.badgeContainer(MarsSemantic.NEUTRAL), palette.borderSubtle, 12)
        }
        statusRow.addView(llmTrustBadge, LinearLayout.LayoutParams(-2, -2))
        llmCatalogStatusText = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        statusRow.addView(
            llmCatalogStatusText,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )
        addView(statusRow, spaced(8))

        addView(action("检查模型更新", Role.SECONDARY_ACTION) { refreshLocalLlmCatalog() }, spaced(4))

        val spinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (syncingOfflineLlmSpinner) return
                    val items = localModelPackageManager.snapshot().manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
                    val item = items.getOrNull(position) ?: return
                    if (selectedOfflineLlmModelId == item.modelId) return
                    selectedOfflineLlmModelId = item.modelId
                    renderLocalLlmCatalog()
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        llmSpinner = spinner
        addView(spinner, spaced(8))

        val badgeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        llmRecommendedBadge = text("推荐", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            setPadding(activity.dp(8), activity.dp(3), activity.dp(8), activity.dp(3))
            background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.badgeContainer(MarsSemantic.SUCCESS),
                palette.accent(MarsSemantic.SUCCESS),
                10,
            )
            setTextColor(palette.ink(MarsSemantic.SUCCESS))
        }
        llmMetaText = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        badgeRow.addView(llmRecommendedBadge, LinearLayout.LayoutParams(-2, -2))
        badgeRow.addView(llmMetaText, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) })
        addView(badgeRow, spaced(4))

        llmProgressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            visibility = View.GONE
        }
        addView(llmProgressBar, LinearLayout.LayoutParams(-1, activity.dp(6)).apply { topMargin = activity.dp(4) })

        llmDownloadButton = action("下载", Role.PRIMARY_ACTION) {
            startOfflineLlmDownload()
        }
        addView(llmDownloadButton, spaced(4))
        llmCancelButton = action("取消下载", Role.DANGER_ACTION) {
            selectedOfflineLlmModelId?.let { localModelPackageManager.cancelDownload(it) }
            renderLocalLlmCatalog()
        }.apply { visibility = View.GONE }
        addView(llmCancelButton, spaced(4))
        llmUninstallButton = action("卸载", Role.SECONDARY_ACTION) {
            val targetId = selectedOfflineLlmModelId ?: return@action
            val removed = localModelPackageManager.uninstall(LocalModelCategory.OFFLINE_LLM, targetId)
            Toast.makeText(activity, if (removed) "已卸载离线模型" else "未找到可卸载模型", Toast.LENGTH_SHORT).show()
            renderLocalLlmCatalog()
        }.apply { visibility = View.GONE }
        addView(llmUninstallButton, spaced(4))
        llmActivateButton = action("设为当前", Role.PRIMARY_ACTION) {
            val targetId = selectedOfflineLlmModelId ?: return@action
            val ok = localModelPackageManager.setActiveModel(LocalModelCategory.OFFLINE_LLM, targetId)
            Toast.makeText(activity, if (ok) "已设为当前离线模型" else "请先下载或导入该模型", Toast.LENGTH_SHORT).show()
            renderLocalLlmCatalog()
        }.apply { visibility = View.GONE }
        addView(llmActivateButton, spaced(4))
        llmImportButton = action("导入本地 .gguf", Role.SECONDARY_ACTION) {
            val callback = onImportLocalGguf
            if (callback != null) {
                callback()
            } else {
                Toast.makeText(activity, "当前入口不可导入本地 .gguf 文件", Toast.LENGTH_SHORT).show()
            }
        }
        addView(llmImportButton, spaced(4))

        addView(text("断网与隐私策略", MarsType.CAPTION_SP, Role.SECONDARY_TEXT), spaced(10))
        val fallbackModes = LocalChatFallbackMode.entries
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
        fallbackSpinner.setSelection(fallbackModes.indexOf(prefs.localChatFallbackMode).coerceAtLeast(0), false)
        fallbackSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (syncingFallbackModeSpinner) return
                val mode = fallbackModes.getOrNull(position) ?: return
                updateOfflineAsrPrefs { it.copy(localChatFallbackMode = mode) }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        syncingFallbackModeSpinner = false
        llmFallbackSpinner = fallbackSpinner
        addView(fallbackSpinner, spaced(4))

        val advancedCatalogFold = column().apply {
            llmCatalogRevisionText = text("", MarsType.CAPTION_SP, Role.SECONDARY_TEXT).apply {
                fontFeatureSettings = MarsType.TABULAR_NUMS
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            addView(llmCatalogRevisionText)
            addView(
                text("模型目录地址（HTTPS；局域网 Mars Ops 允许 http://127.0.0.1 或 http://10.0.2.2）", MarsType.CAPTION_SP, Role.SECONDARY_TEXT),
                spaced(10),
            )
            llmCatalogUrlInput = EditText(activity).apply {
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                hint = DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL
                setText(prefs.remoteCatalogUrl.ifBlank { DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL })
                minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
                setTextColor(palette.textPrimary)
                setHintTextColor(palette.textHint)
                fontFeatureSettings = MarsType.TABULAR_NUMS
            }
            addView(llmCatalogUrlInput, spaced(4))
            llmAllowUnsignedSwitch = Switch(activity).apply {
                text = "允许未签名自定义源（仅限你信任的镜像）"
                textSize = 14f
                minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
                setTextColor(palette.textPrimary)
                isChecked = prefs.allowUnsignedCustomCatalog
                setOnCheckedChangeListener { _, checked ->
                    updateOfflineAsrPrefs { it.copy(allowUnsignedCustomCatalog = checked) }
                }
            }
            addView(llmAllowUnsignedSwitch, spaced(4))
        }
        addSettingsAdvancedFold("高级：自定义模型源与版本", advancedCatalogFold)

        renderLocalLlmCatalog()
    }

    private fun updateOfflineAsrPrefs(transform: (OfflineAsrConfig) -> OfflineAsrConfig) {
        val current = MarsControlPrefsStore.load(activity)
        MarsControlPrefsStore.save(
            activity,
            current.copy(offlineAsr = transform(current.offlineAsr).normalized()),
        )
    }

    private fun refreshLocalLlmCatalog() {
        val url = llmCatalogUrlInput?.text?.toString()?.trim().orEmpty()
            .ifEmpty { DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }
        val allowUnsigned = llmAllowUnsignedSwitch?.isChecked == true
        updateOfflineAsrPrefs {
            it.copy(
                remoteCatalogUrl = url.takeUnless { value -> value == DefaultLocalModelManifest.DEFAULT_REMOTE_CATALOG_URL }.orEmpty(),
                allowUnsignedCustomCatalog = allowUnsigned,
            )
        }
        llmCatalogStatusText?.text = "正在刷新模型目录…"
        localModelPackageManager.refreshManifestFromRemoteAsync(
            catalogUrl = url,
            allowUnsignedCustom = allowUnsigned,
        ) { result ->
            mainHandler.post {
                if (activity.isDestroyed || activity.isFinishing) return@post
                result.onSuccess { manifest ->
                    Toast.makeText(
                        activity,
                        "模型目录已更新：revision ${manifest.catalogRevision}",
                        Toast.LENGTH_SHORT,
                    ).show()
                    renderLocalLlmCatalog()
                }.onFailure { err ->
                    llmCatalogStatusText?.text = "刷新失败（已保留本地缓存）：${err.message ?: "请检查目录地址或签名"}"
                    Toast.makeText(
                        activity,
                        "模型目录刷新失败：${err.message ?: "请检查目录地址或签名"}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    private fun selectedOfflineLlmItem(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()): LocalModelPackageItem? {
        val items = snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
        return items.firstOrNull { it.modelId == selectedOfflineLlmModelId }
            ?: items.firstOrNull { it.recommended }
            ?: items.firstOrNull()
    }

    private fun startOfflineLlmDownload() {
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

    internal fun importLocalGgufFile(uri: Uri) {
        val snapshot = localModelPackageManager.snapshot()
        val item = selectedOfflineLlmItem(snapshot) ?: run {
            Toast.makeText(activity, "模型目录中没有可导入的离线 4B 模型", Toast.LENGTH_SHORT).show()
            return
        }
        selectedOfflineLlmModelId = item.modelId
        Toast.makeText(activity, "正在校验并导入本地 GGUF 模型…", Toast.LENGTH_SHORT).show()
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
                    Toast.makeText(activity, "导入失败：${err.message ?: "请检查 GGUF 文件"}", Toast.LENGTH_LONG).show()
                }
                renderLocalLlmCatalog()
            }
        }
    }

    private fun renderLocalLlmCatalog(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()) {
        val spinner = llmSpinner ?: return
        val meta = llmMetaText ?: return
        val items = snapshot.manifest.modelsFor(LocalModelCategory.OFFLINE_LLM)
        val activeId = snapshot.activeOfflineLlmModelId
        if (selectedOfflineLlmModelId == null || items.none { it.modelId == selectedOfflineLlmModelId }) {
            selectedOfflineLlmModelId = items.firstOrNull { it.recommended }?.modelId
                ?: items.firstOrNull { it.modelId == activeId }?.modelId
                ?: items.firstOrNull()?.modelId
        }
        val selectedItem = items.firstOrNull { it.modelId == selectedOfflineLlmModelId } ?: items.firstOrNull()
        val nextKeys = items.map { it.modelId to it.displayName }
        syncingOfflineLlmSpinner = true
        try {
            if (nextKeys != lastOfflineLlmOptionKeys) {
                lastOfflineLlmOptionKeys = nextKeys
                val labels = items.map { item ->
                    if (item.recommended) "${item.displayName}（推荐）" else item.displayName
                }
                spinner.adapter = MarsThemedSpinnerAdapter(
                    activity,
                    labels,
                    palette = palette,
                    selectedIndex = { spinner.selectedItemPosition },
                )
            }
            val selectedIndex = items.indexOfFirst { it.modelId == selectedOfflineLlmModelId }
            if (selectedIndex in items.indices && spinner.selectedItemPosition != selectedIndex) {
                spinner.setSelection(selectedIndex, false)
            }
        } finally {
            syncingOfflineLlmSpinner = false
        }

        val trust = runCatching {
            CatalogTrustState.valueOf(snapshot.manifest.trustSource.trim().uppercase(Locale.US))
        }.getOrDefault(CatalogTrustState.BUILTIN)
        llmTrustBadge?.apply {
            text = trust.labelZh
            val semantic = when (trust) {
                CatalogTrustState.OFFICIAL_SIGNED -> MarsSemantic.SUCCESS
                CatalogTrustState.MARS_OPS_LAN -> MarsSemantic.SUCCESS
                CatalogTrustState.CUSTOM_UNSIGNED_MIRROR -> MarsSemantic.WARNING
                CatalogTrustState.BUILTIN -> MarsSemantic.NEUTRAL
            }
            setTextColor(if (semantic == MarsSemantic.NEUTRAL) palette.textSecondary else palette.ink(semantic))
            background = MarsLegacyPanelStyler.rounded(
                activity,
                palette.badgeContainer(semantic),
                if (semantic == MarsSemantic.NEUTRAL) palette.borderSubtle else palette.accent(semantic),
                12,
            )
        }
        llmCatalogStatusText?.text = "已收录 ${items.size} 个离线模型"
        llmCatalogRevisionText?.text =
            "目录版本 revision ${snapshot.manifest.catalogRevision} · 目录总模型 ${snapshot.manifest.models.size} 个 · 离线 LLM ${items.size} 个"

        if (selectedItem == null) {
            llmRecommendedBadge?.visibility = View.GONE
            meta.text = "当前模型目录暂无离线 4B 模型。"
            llmDownloadButton?.isEnabled = false
            llmCancelButton?.visibility = View.GONE
            llmUninstallButton?.visibility = View.GONE
            llmActivateButton?.visibility = View.GONE
            llmProgressBar?.visibility = View.GONE
            return
        }

        val modelId = selectedItem.modelId
        val state = snapshot.stateOf(modelId)
        val installed = state is LocalModelInstallState.Installed ||
            localModelPackageManager.installedModel(LocalModelCategory.OFFLINE_LLM, modelId) != null
        llmRecommendedBadge?.visibility = if (selectedItem.recommended) View.VISIBLE else View.GONE
        val params = if (selectedItem.parameterBillions > 0.0) {
            String.format(Locale.US, "%.1fB", selectedItem.parameterBillions)
        } else {
            "4B"
        }
        val ram = if (selectedItem.minRamGb > 0) "建议 ${selectedItem.minRamGb} GB+ 内存机型" else "建议 6 GB+ 内存机型"
        val size = if (selectedItem.sizeBytes > 0L) "约 ${selectedItem.approxSizeMb()} MB" else "体积待更新"
        val summaryLine = selectedItem.summary.trim().lineSequence().firstOrNull().orEmpty().take(60)
        meta.text = "$params · $size · $ram" + if (summaryLine.isNotEmpty()) "\n$summaryLine" else ""

        val progress = llmProgressBar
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
        progress?.progressBackgroundTintList = android.content.res.ColorStateList.valueOf(palette.bgSurfaceAlt)

        val download = llmDownloadButton
        val cancel = llmCancelButton
        val uninstall = llmUninstallButton
        val activate = llmActivateButton
        when (state) {
            is LocalModelInstallState.Downloading -> {
                download?.text = "下载中… ${state.percent}%（支持续传）"
                download?.isEnabled = false
                download?.visibility = View.VISIBLE
                cancel?.visibility = View.VISIBLE
            }
            LocalModelInstallState.Verifying -> {
                download?.text = "正在校验 SHA-256…"
                download?.isEnabled = false
                download?.visibility = View.VISIBLE
                cancel?.visibility = View.GONE
            }
            is LocalModelInstallState.Error -> {
                download?.text = "继续下载（断点续传）"
                download?.isEnabled = true
                download?.visibility = View.VISIBLE
                cancel?.visibility = View.GONE
            }
            is LocalModelInstallState.Installed -> {
                download?.text = "重新下载"
                download?.isEnabled = true
                download?.visibility = View.VISIBLE
                cancel?.visibility = View.GONE
            }
            LocalModelInstallState.NotInstalled -> {
                download?.text = "下载 / 续传"
                download?.isEnabled = true
                download?.visibility = View.VISIBLE
                cancel?.visibility = View.GONE
            }
        }
        download?.let {
            MarsLegacyPanelStyler.mark(it, Role.PRIMARY_ACTION)
            MarsLegacyPanelStyler.apply(it, palette)
        }
        uninstall?.visibility = if (installed && state !is LocalModelInstallState.Downloading) View.VISIBLE else View.GONE
        uninstall?.let { MarsLegacyPanelStyler.apply(it, palette) }
        activate?.visibility = if (installed && activeId != modelId && state !is LocalModelInstallState.Downloading) View.VISIBLE else View.GONE
        activate?.let { MarsLegacyPanelStyler.apply(it, palette) }
        cancel?.let { MarsLegacyPanelStyler.apply(it, palette) }
        llmImportButton?.let { MarsLegacyPanelStyler.apply(it, palette) }
        llmImportButton?.visibility = View.VISIBLE
    }

    private fun bindLocalModelListeners() {
        val lifecycle = (activity as? LifecycleOwner)?.lifecycle
        if (localModelListener == null) {
            val l: (LocalModelPackageSnapshot) -> Unit = { snap ->
                mainHandler.post {
                    if (!activity.isDestroyed && !activity.isFinishing) {
                        renderLocalModelPicker(snap)
                        renderLocalLlmCatalog(snap)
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

    private fun onLocalModelPrimaryClick(category: LocalModelCategory) {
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

    private fun showModelMirrorDialog() {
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

    private fun authorizeVoiceSettings(title: String, onVerified: () -> Unit) {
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

    private fun ensureMicReleasedFromVoiceCall(): Boolean {
        val callActive = runCatching {
            val orchestrator = runtime.voiceOrchestrator
            orchestrator.currentUiState().isActive || orchestrator.isVoiceAudioActive()
        }.getOrDefault(false)
        if (!callActive) return true
        Toast.makeText(activity, "当前正在语音通话，请先挂断通话释放麦克风后再注册声纹。", Toast.LENGTH_LONG).show()
        return false
    }

    private fun runVoiceEnrollment() {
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
    private fun buildAppearanceIslandSection(): LinearLayout = column().apply {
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

    /** Level 3 dialog: Live-preview Dynamic Island position & dual-mode size tuner. */
    private fun showDynamicIslandTunerDialog() {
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

    private fun updateDynamicIsland(transform: (DynamicIslandConfig) -> DynamicIslandConfig) {
        val current = MarsControlPrefsStore.load(activity)
        val next = transform(current.dynamicIsland).clamped()
        if (next != current.dynamicIsland) {
            MarsControlPrefsStore.save(activity, current.copy(dynamicIsland = next))
        }
    }

    fun onTrimMemory(aggressive: Boolean) {
        cachedStorageBrief = "点击体检 / 0-Token 清理"
        if (aggressive) deferredOtaPromptShowing = false
        if (::storageInspectorRow.isInitialized) {
            storageInspectorRow.setValue(cachedStorageBrief)
        }
    }

    private fun renderDynamicIslandPreferences() {
        if (!::islandTuneRow.isInitialized || !::islandNotifSwitch.isInitialized ||
            !::islandMarsAlertsSwitch.isInitialized || !::islandSensitiveSwitch.isInitialized ||
            !::islandNotifAccessStatus.isInitialized || !::islandAccessibilityStatus.isInitialized ||
            !::islandAccessibilityAction.isInitialized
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

    private fun renderSpeechSettings() {
        val mode = runtime.speechPreferences.languageMode()
        if (::languageRow.isInitialized) {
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
        if (::voiceRow.isInitialized) voiceRow.setValue("${activePersona.tone.label} · $label")
        renderOfflineAsrRow()
        renderLocalModelPicker()
    }

    private fun renderLocalModelPicker(snapshot: LocalModelPackageSnapshot = localModelPackageManager.snapshot()) {
        if (!::voiceprintSpinner.isInitialized || !::asrSpinner.isInitialized ||
            !::voiceprintStatusText.isInitialized || !::voiceprintProgressBar.isInitialized ||
            !::voiceprintPrimaryButton.isInitialized || !::voiceprintUninstallButton.isInitialized ||
            !::asrStatusText.isInitialized || !::asrProgressBar.isInitialized ||
            !::asrPrimaryButton.isInitialized || !::asrUninstallButton.isInitialized ||
            !::voiceprintEnrollmentBanner.isInitialized || !::voiceprintGateSwitch.isInitialized ||
            !::voiceprintEnrollButton.isInitialized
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
    }

    private fun renderModelBlock(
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
                primaryButton.text = "正在校验 SHA-256…"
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

    private fun styleEnrollmentBanner(semantic: MarsSemantic) {
        if (!::voiceprintEnrollmentBanner.isInitialized) return
        val bg = palette.badgeContainer(semantic)
        val stroke = if (semantic == MarsSemantic.NEUTRAL) palette.borderSubtle else palette.accent(semantic)
        val textColor = if (semantic == MarsSemantic.NEUTRAL) palette.textSecondary else palette.ink(semantic)
        voiceprintEnrollmentBanner.background = MarsLegacyPanelStyler.rounded(activity, bg, stroke, 12)
        voiceprintEnrollmentBanner.setTextColor(textColor)
    }

    internal fun importOfflineAsrZip(packId: String, openStream: () -> InputStream?) {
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

    private fun renderOfflineAsrRow(snapshot: OfflineVoicePackSnapshot = runtime.offlineVoicePackManager.snapshot()) {
        if (!::offlineAsrRow.isInitialized) return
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

    private fun showOfflineAsrManagerDialog() {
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
            .setView(scrollFields(container))
            .setPositiveButton("完成", null)
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        dialog.setOnDismissListener {
            manager.removeListener(listener)
            renderOfflineAsrRow()
        }
    }

    private fun buildOfflinePackCard(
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
                setStroke(activity.dp(1), if (isActive) palette.accentPrimary else palette.borderSubtle)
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
            OfflineVoicePackInstallState.Verifying -> "状态：正在校验 SHA-256 摘要…"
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
        if (!::voiceRow.isInitialized) return
        val config = activePersona
        voiceRow.isEnabled = false
        runtime.listSystemVoices { voices ->
            if (activity.isDestroyed || activity.isFinishing) return@listSystemVoices
            if (::voiceRow.isInitialized) voiceRow.isEnabled = true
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

    private fun scrollFields(content: LinearLayout) = android.widget.ScrollView(activity).apply {
        val padding = (20 * resources.displayMetrics.density).toInt()
        setPadding(padding, 0, padding, 0)
        addView(content)
    }

    private fun personaNotice(message: String) = Toast.makeText(activity, message, Toast.LENGTH_SHORT).show()

    private fun renderPersona() {
        if (!::personaRow.isInitialized || !::personaEditor.isInitialized) return
        personaRow.setValue(if (selectedPersona == activePersona.preference.style) activePersona.name else selectedPersona.label)
        personaEditor.visibility = if (selectedPersona == PersonaStyle.CUSTOM) View.VISIBLE else View.GONE
    }

    private fun loadPersona() {
        if (!::personaRow.isInitialized) return
        personaRow.isEnabled = false
        runtime.runChatIo {
            val loaded = runCatching { runtime.soulDocument.configuration() to runtime.soulDocument.customPersonaText() }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                loaded.onSuccess { (config, customText) ->
                    activePersona = config
                    selectedPersona = config.preference.style
                    if (::personaInput.isInitialized) personaInput.setText(customText)
                    renderPersona()
                    renderSpeechSettings()
                }
                if (::personaRow.isInitialized) personaRow.isEnabled = true
            }
        }
    }

    private fun choosePersona() {
        val options = PersonaStyle.entries
        MarsLegacyPanelStyler.showSingleChoice(
            activity, palette, "交流风格", options.map(PersonaStyle::label), selectedPersona.ordinal,
        ) { index ->
            val style = options[index]
            if (style == PersonaStyle.CUSTOM && (!::personaInput.isInitialized || personaInput.text.isBlank())) {
                selectedPersona = style
                renderPersona()
            } else {
                savePersona(style)
            }
        }
    }

    private fun savePersona(style: PersonaStyle) {
        if (!::personaSave.isInitialized || !personaSave.isEnabled) return
        val customText = if (style == PersonaStyle.CUSTOM && ::personaInput.isInitialized) {
            personaInput.text.toString()
        } else ""
        if (style == PersonaStyle.CUSTOM) {
            selectedPersona = style
            renderPersona()
        }
        if (::personaRow.isInitialized) personaRow.isEnabled = false
        personaSave.isEnabled = false
        runtime.runChatIo {
            val saved = runCatching {
                runtime.soulDocument.savePersona(style, customText)
                runtime.soulDocument.configuration()
            }
            mainHandler.post {
                if (activity.isDestroyed) return@post
                if (::personaRow.isInitialized) personaRow.isEnabled = true
                if (::personaSave.isInitialized) personaSave.isEnabled = true
                saved.onSuccess {
                    activePersona = it
                    selectedPersona = it.preference.style
                    if (::personaInput.isInitialized) {
                        personaInput.error = null
                        if (selectedPersona == PersonaStyle.CUSTOM) personaInput.setText(it.preference.customText)
                    }
                    renderPersona()
                    renderSpeechSettings()
                }.onFailure {
                    val message = (it as? IllegalArgumentException)?.message ?: "交流风格暂时无法保存。"
                    if (style == PersonaStyle.CUSTOM) {
                        if (::personaInput.isInitialized) personaInput.error = message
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
        if (!::customBudgetRow.isInitialized) return
        customBudgetRow.setValue("单次 ${cloud.taskStepLimit}步 · 当日 ${cloud.dailyStepLimit}步")
    }

    private fun refreshPermissionRows() {
        if (!::accessibilityPermRow.isInitialized) return
        val accState = runtime.accessibilityHealth.state()
        val acc = accState.label
        val batteryIgnored = runtime.accessibilityHealth.isIgnoringBatteryOptimizations()
        val recentForceStop = runtime.accessibilityHealth.recentForceStopDiagnosis()
        val overlay = if (Settings.canDrawOverlays(activity)) "已授权" else "未授权"
        val notif = if (activity.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) "已授权" else "未授权"
        val loc = if (activity.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) "已授权" else "未授权"
        if (::accessibilityPermRow.isInitialized) accessibilityPermRow.setValue(acc)
        if (::batteryPermRow.isInitialized) {
            batteryPermRow.setValue(if (batteryIgnored) "不受限制（已放行）" else "受限制（易断无障碍）")
        }
        if (::keepAliveCheckupRow.isInitialized) {
            keepAliveCheckupRow.setValue(
                when {
                    !batteryIgnored && recentForceStop != null -> "上次被系统强停 · 待处理"
                    !batteryIgnored -> "建议设为不受限制"
                    accState != AccessibilityHealthChecker.State.CONNECTED -> "待开启无障碍"
                    else -> "已就绪"
                },
            )
        }
        if (::overlayPermRow.isInitialized) overlayPermRow.setValue(overlay)
        if (::notificationPermRow.isInitialized) notificationPermRow.setValue(notif)
        if (::locationPermRow.isInitialized) locationPermRow.setValue(loc)
    }

    fun openBatteryKeepAliveSettings() {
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

    fun showKeepAliveCheckupDialog() {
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
        val scroll = ScrollView(activity).apply { addView(container) }
        val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("${OemCheckupNavigator.vendorDisplayName(profile.vendor)} 防断连保活体检")
            .setView(scroll)
            .setNegativeButton("关闭", null)
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun refreshPathwayInlineStatsAsync() {
        if (!::pathwayStatsInlineText.isInitialized) return
        runtime.runIo {
            val summary = runCatching { runtime.semanticPathwayStore.stats().formatCompactLine() }.getOrNull()
            mainHandler.post {
                if (activity.isDestroyed || !::pathwayStatsInlineText.isInitialized) return@post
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
                    if (::storageInspectorRow.isInitialized) storageInspectorRow.setValue(cachedStorageBrief)
                    refreshHomeSummaries()
                }
            }
        }
    }

    private fun refreshHomeSummaries() {
        if (categoryRows.isEmpty()) return
        updateMarsOpsRows()
        if (::abelWorkTunnelRow.isInitialized) refreshAbelWorkTunnelSummary(rescan = true)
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
        if (::credentials.isInitialized) {
            credentials.visibility = if (layout.apiCredentialsExpanded) View.VISIBLE else View.GONE
        }
        val saved = !profile.apiKey.isNullOrBlank()
        if (::credentialsRow.isInitialized) {
            credentialsRow.setTitle(if (saved) "API 凭据 · 已加密保存" else "API 凭据")
            credentialsRow.setExpanded(layout.apiCredentialsExpanded)
        }
        if (::missingKeyBanner.isInitialized) {
            missingKeyBanner.visibility = if (ready && !saved) View.VISIBLE else View.GONE
        }
    }

    private fun isDeveloperModeEnabled(): Boolean =
        runCatching { MarsControlPrefsStore.load(activity).developerToolsEnabled }.getOrDefault(false)

    private fun applyModelOrchestrationCopy(developerMode: Boolean) {
        if (::effortRow.isInitialized) effortRow.setTitle(ModelOrchestrationCopy.effortRowTitle(developerMode))
        if (::flashEffortRow.isInitialized) flashEffortRow.setTitle(ModelOrchestrationCopy.flashEffortRowTitle(developerMode))
        if (::orchestrationHintText.isInitialized) orchestrationHintText.text = ModelOrchestrationCopy.orchestrationHint(developerMode)
        if (::fastOrchestratorSwitch.isInitialized) fastOrchestratorSwitch.text = ModelOrchestrationCopy.fastOrchestratorSwitchTitle(developerMode)
        if (::flashModelRow.isInitialized) flashModelRow.setTitle(ModelOrchestrationCopy.flashModelRowTitle(developerMode))
        if (::pathwayModeRow.isInitialized) pathwayModeRow.setTitle(ModelOrchestrationCopy.pathwayModeRowTitle(developerMode))
    }

    private fun renderControlPreferences() {
        val control = MarsControlPrefsStore.load(activity)
        applyModelOrchestrationCopy(control.developerToolsEnabled)
        updateMarsOpsRows()
        if (::shortcutRow.isInitialized) shortcutRow.setValue(EMERGENCY_SHORTCUTS[emergencyShortcutIndex()])
        if (::autonomyLevelRow.isInitialized) {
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
        if (::hideIdleSwitch.isInitialized) hideIdleSwitch.isChecked = control.hideEdgeHandleWhenIdle
        if (::developerSwitch.isInitialized) developerSwitch.isChecked = control.developerToolsEnabled
        if (::priceSwitch.isInitialized) {
            priceSwitch.isChecked = control.canUsePriceComparison
            priceSwitch.visibility = if (control.developerToolsEnabled) View.VISIBLE else View.GONE
        }
        if (::fastOrchestratorSwitch.isInitialized) fastOrchestratorSwitch.isChecked = control.fastOrchestratorEnabled
        if (::localModelSwitch.isInitialized) localModelSwitch.isChecked = control.preferLocalEmbeddedModel
        if (::pathwayModeRow.isInitialized) {
            pathwayModeRow.setValue(
                ModelOrchestrationCopy.pathwayModeLabel(
                    modeName = control.pathwayExecutionMode.name,
                    developerLabel = control.pathwayExecutionMode.label,
                    developerMode = control.developerToolsEnabled,
                ),
            )
        }
        if (::localModelStatusText.isInitialized) {
            localModelStatusText.text = "端侧本地模型：${runtime.localEmbeddedModelEngine.inspectState().label}"
        }
        if (::developerDetails.isInitialized) {
            developerDetails.visibility = if (control.developerToolsEnabled) View.VISIBLE else View.GONE
        }
        if (::storageInspectorRow.isInitialized) storageInspectorRow.setValue(cachedStorageBrief)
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

    private fun chooseProvider() {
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

    private fun editModelId(title: String, current: String, onSave: (String) -> Unit) {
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

    private fun setModel(slot: ModelSlot, id: String, primary: Boolean) {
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
        if (::baseUrl.isInitialized) baseUrl.setText(profile.baseUrl)
        if (::apiKey.isInitialized) {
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

    private fun currentProfile(): ProviderModelSettings = profile.copy(
        baseUrl = if (::baseUrl.isInitialized) baseUrl.text.toString().trim() else profile.baseUrl,
        apiKey = if (::apiKey.isInitialized) apiKey.text.toString().trim().ifBlank { null } else profile.apiKey,
    )

    private fun saveProfile(
        draft: ProviderModelSettings = currentProfile(),
        validateInputs: Boolean = false,
        base: EncryptedConfigStore.CloudSettings = cloud,
    ) {
        if (busy) return
        if (runCatching { EncryptedConfigStore.requireHttpsEndpoint(draft.baseUrl) }.isFailure) {
            if (validateInputs && ::baseUrl.isInitialized) baseUrl.error = "请输入有效的 HTTPS Base URL"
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
                    if (::apiKey.isInitialized) {
                        apiKey.text.clear()
                        apiKey.hint = if (saved.apiKey.isNullOrBlank()) "输入 API Key" else "留空以保留已保存的 Key"
                    }
                    if (validateInputs && saved.apiKey != null) layout = layout.copy(apiCredentialsExpanded = false)
                    renderFolds()
                    if (urlChanged) candidates = ModelCandidates()
                    updateModelRows()
                }
                onCloudConfigChanged(saved)
                showResult("设置已保存")
            }.onFailure { showResult("保存失败，当前使用 ${cloud.provider.label}", Connection.FAILED) }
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
                healthy && count > 0 -> "连接正常 · 找到 $count 个模型"
                healthy -> "模型连接正常"
                count > 0 -> "找到 $count 个模型 · 请核对所选模型"
                else -> discoveryHint ?: "连接需检查，请核对地址和凭据"
            }
            showResult(line, if (healthy || count > 0) Connection.CONNECTED else Connection.FAILED)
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
        if (::providerRow.isInitialized) providerRow.setValue(profile.provider.label)
        if (::primaryModelRow.isInitialized) primaryModelRow.setValue(profile.primaryModel.ifBlank { "请选择" })
        if (::slowModelRow.isInitialized) {
            slowModelRow.setValue(profile.slowModel.takeUnless { it == profile.primaryModel }.orEmpty().ifBlank { "跟随主力模型" })
        }
        if (::cascadeModelRow.isInitialized) {
            cascadeModelRow.setValue(profile.cascadeModel.takeUnless { it == profile.primaryModel }.orEmpty().ifBlank { "跟随主力模型" })
        }
        val ws = profile.provider.realtimeWsUrl
        val realtimeVisibility = if (ws != null) View.VISIBLE else View.GONE
        if (::realtimeModelRow.isInitialized) {
            realtimeModelRow.visibility = realtimeVisibility
            realtimeModelRow.setValue(profile.realtimeModel.ifBlank { "关闭" })
        }
        if (::realtimeEndpoint.isInitialized) {
            realtimeEndpoint.visibility = realtimeVisibility
            realtimeEndpoint.text = ws.orEmpty()
        }
        if (::effortRow.isInitialized) effortRow.setValue(EFFORT_OPTIONS.getValue(cloud.reasoningEffort))
        if (::flashModelRow.isInitialized) {
            flashModelRow.setValue(cloud.flashModel.ifBlank { "复用主模型 (${cloud.resolvedFlashModel()})" })
        }
        if (::flashEffortRow.isInitialized) {
            val resolvedLabel = EFFORT_OPTIONS[cloud.resolvedFlashEffort()] ?: cloud.resolvedFlashEffort().name
            val label = if (cloud.flashReasoningEffort == ReasoningEffort.AUTO) {
                "自动（当前=$resolvedLabel）"
            } else {
                EFFORT_OPTIONS[cloud.flashReasoningEffort] ?: cloud.flashReasoningEffort.name
            }
            flashEffortRow.setValue(label)
        }
        val host = runCatching { URI(cloud.baseUrl).host }.getOrNull()
        if (::connectionSummary.isInitialized) {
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
        if (::taskTokenControl.isInitialized) {
            taskTokenControl.select(cloud.taskTokenBudgetTier.ordinal)
        }
    }

    private fun updateConnectionButton() {
        if (!::checkConnection.isInitialized) return
        checkConnection.isEnabled = ready && !busy && !inspecting
    }

    private fun clearResult() {
        connectionRequest++
        inspecting = false
        updateConnectionButton()
        showResult("")
    }

    private fun showResult(message: String, state: Connection = Connection.UNCHECKED) {
        connection = state
        if (::connectionResult.isInitialized) {
            connectionResult.text = message
            connectionResult.visibility = if (message.isBlank()) View.GONE else View.VISIBLE
        }
        updateConnectionDot()
    }

    private fun updateConnectionDot() {
        if (!::connectionDot.isInitialized) return
        val color = when (connection) {
            Connection.UNCHECKED -> palette.textHint
            Connection.CHECKING -> palette.accentPrimary
            Connection.CONNECTED -> palette.accentSuccess
            Connection.FAILED -> palette.accentDanger
        }
        connectionDot.background = MarsLegacyPanelStyler.rounded(activity, color, color, 4)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        root.setBackgroundColor(next.bgCanvas)
        if (::homeView.isInitialized) {
            applySectionPalette(null, homeView, next)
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
            if (card === agyAcpCard || card === localModelCard || card === modelPoolCard) {
                val matte = MarsMatteSurfacePolicy.resolve(
                    next,
                    reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled(),
                    elderCare = runtime.elderCare,
                )
                card.background = MarsDrawables.roundedRect(activity, matte.surfaceColor, matte.borderColor, 14)
                card.elevation = 0f
            } else {
                card.background = MarsDrawables.roundedRect(activity, next.bgSurface, next.borderSubtle, 16)
                card.elevation = activity.dp(1).toFloat()
            }
        }
        rowsBySection[section].orEmpty().forEach { it.applyPalette() }
        when (section) {
            null -> {
                categoryRows.values.forEach { it.applyPalette() }
                updateCategoryRows.forEach { it.applyPalette() }
                if (::abelWorkTunnelRow.isInitialized) refreshAbelWorkTunnelSummary()
                updateConnectionDot()
            }
            MarsSettingsSection.MODEL_ORCHESTRATION -> {
                if (::taskTokenControl.isInitialized) taskTokenControl.applyPalette(next)
                if (::modelPoolProfilesBox.isInitialized) renderModelPoolCard()
            }
            MarsSettingsSection.VOICE_PERSONA -> {
                if (::voiceprintSpinner.isInitialized) {
                    lastVoiceprintOptionKeys = emptyList()
                    lastAsrOptionKeys = emptyList()
                    renderLocalModelPicker()
                }
            }
            MarsSettingsSection.APPEARANCE_ISLAND -> {
                if (::themeControl.isInitialized) {
                    themeControl.applyPalette(next)
                    themeControl.select(MarsSettingsOptions.themes.indexOfFirst { it.first == theme.mode })
                }
                if (::warmSwitch.isInitialized) warmSwitch.isChecked = theme.warmNightText
            }
            MarsSettingsSection.SECURITY_STORAGE -> Unit
            MarsSettingsSection.DEVELOPER_DIAGNOSTICS -> workstationRemotePanel?.applyPalette(next)
        }
    }

    fun showCheckupFeedback(detail: String) {
        if (::oemCheckupFeedbackText.isInitialized) oemCheckupFeedbackText.text = detail
    }

    fun setKeyStatus(status: String) {
        if (::keyStatus.isInitialized) keyStatus.text = status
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
        if (!::fastBrainSummaryText.isInitialized) return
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
                if (activity.isDestroyed || !::fastBrainSummaryText.isInitialized) return@post
                loaded.onSuccess { (summary, checklist) ->
                    fastBrainSummaryText.text = summary
                    if (forceRescan) showCheckupFeedback("已完成本机能力重新扫描")
                    renderOemCheckupList(checklist)
                }.onFailure { fastBrainSummaryText.text = "本机能力扫描失败" }
            }
        }
    }

    private fun renderOemCheckupList(items: List<OemCheckupItem>) {
        if (!::oemCheckupContainer.isInitialized) return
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

    fun refreshHealth() {
        runtime.refreshAccessibilityBindingState()
        if (deferredOtaApk != null && !runtime.mode1ExecutionActive()) {
            mainHandler.post(deferredOtaInstallCheck)
        }
        renderDynamicIslandPreferences()
        refreshPermissionRows()
        refreshHomeSummaries()
        if (layout.activeSection != MarsSettingsSection.DEVELOPER_DIAGNOSTICS ||
            !::developerDetails.isInitialized || developerDetails.visibility != View.VISIBLE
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
        if (::healthText.isInitialized) {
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
                if (!activity.isDestroyed && worldStatsRefresh == refresh && ::worldLedgerStatsText.isInitialized) {
                    worldLedgerStatsText.text = text
                }
            }
        }
    }

    fun refreshEmergencyStatus() {
        val snapshot = EmergencyStopBus.GLOBAL.snapshot()
        val mode1 = runtime.mode1
        if (snapshot.killed && !mode1.runningTask) onSandboxHalted()
        if (!::emergencyText.isInitialized) return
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

    private fun card(title: String, showTitle: Boolean = true) = column().apply {
        setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(14))
        accessibilityPaneTitle = title
        if (showTitle) addView(heading(title).apply { setPadding(0, 0, 0, activity.dp(8)) })
        cardsForBuildingSection() += this
    }

    private fun cardsForBuildingSection(): MutableList<LinearLayout> =
        cardsBySection.getOrPut(buildingSection) { mutableListOf() }

    private fun rowsForBuildingSection(): MutableList<SettingRow> =
        rowsBySection.getOrPut(buildingSection) { mutableListOf() }

    private fun showSettingsConfirmation(builder: AlertDialog.Builder) {
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        val minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        for (which in listOf(AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_POSITIVE)) {
            val button = dialog.getButton(which)
            button.minHeight = maxOf(button.minHeight, minHeight)
        }
    }

    private fun dividerView() = View(activity).apply {
        setBackgroundColor(palette.borderSubtle)
    }

    private fun cardLayout() = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(12) }
    private fun spaced(top: Int = 6) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(top) }
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    private fun row(title: String, onClick: () -> Unit) = SettingRow(title, onClick).also(rowsForBuildingSection()::add)

    private fun updateCategoryRow(title: String, summary: String, onClick: () -> Unit) =
        MenuCategoryRow(title, summary, onClick).also(updateCategoryRows::add)

    private fun text(label: String, sp: Float, role: Role = Role.SECONDARY_TEXT) = TextView(activity).apply {
        text = label
        textSize = sp
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun heading(label: String) = text(label, 16f, Role.PRIMARY_TEXT).apply {
        typeface = Typeface.DEFAULT_BOLD
        isAccessibilityHeading = true
        setPadding(0, activity.dp(12), 0, activity.dp(6))
    }

    private fun action(label: String, role: Role, click: () -> Unit) = text(label, 14f, role).apply {
        gravity = Gravity.CENTER
        minHeight = activity.dp(52)
        setPaddingRelative(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
        setOnClickListener { click() }
    }

    private fun switchRow(label: String, checked: Boolean, onChanged: (Boolean) -> Unit) = Switch(activity).apply {
        text = label
        textSize = 14f
        isChecked = checked
        minHeight = activity.dp(52)
        setOnCheckedChangeListener { _, enabled -> onChanged(enabled) }
    }

    private fun field(parent: LinearLayout, label: String, type: Int) = EditText(activity).apply {
        inputType = type
        setSingleLine(true)
        id = View.generateViewId()
        val fieldId = id
        parent.addView(text(label, 13f).apply { labelFor = fieldId }, spaced(8))
        parent.addView(this, spaced(4))
    }

    private inner class MenuCategoryRow(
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

    private inner class SettingRow(title: String, click: () -> Unit) : LinearLayout(activity) {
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
                maxLines = 1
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

    private enum class Connection { UNCHECKED, CHECKING, CONNECTED, FAILED }

    private companion object {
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
