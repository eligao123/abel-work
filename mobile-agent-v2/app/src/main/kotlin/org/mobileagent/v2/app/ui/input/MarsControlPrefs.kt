package org.mobileagent.v2.app.ui.input

import android.content.Context
import android.content.SharedPreferences
import org.mobileagent.v2.app.FullAccessDuration
import org.mobileagent.v2.app.MarsAutonomyLevel
import org.mobileagent.v2.app.MarsAutonomyResolver
import org.mobileagent.v2.app.funnel.PathwayExecutionMode
import org.mobileagent.v2.app.ui.edge.EdgePanelConfig
import org.mobileagent.v2.app.ui.widget.VoiceprintMorph
import java.util.concurrent.CopyOnWriteArraySet

/** Pure-Kotlin configuration model for Dynamic Island capsule geometry and One UI notification routing. */
data class DynamicIslandConfig(
    val topOffsetDp: Int = DEFAULT_TOP_OFFSET_DP,
    val widthDp: Int = DEFAULT_WIDTH_DP,
    val heightDp: Int = DEFAULT_HEIGHT_DP,
    val notificationsEnabled: Boolean = false,
    val hideSensitiveBody: Boolean = true,
    val autoDismissSec: Int = DEFAULT_AUTO_DISMISS_SEC,
    val preferIslandForMarsAlerts: Boolean = false,
    val expandedWidthDp: Int = DEFAULT_EXPANDED_WIDTH_DP,
    val expandedMaxHeightDp: Int = DEFAULT_EXPANDED_MAX_HEIGHT_DP,
) {
    fun clamped(): DynamicIslandConfig = copy(
        topOffsetDp = topOffsetDp.coerceIn(MIN_TOP_OFFSET_DP, MAX_TOP_OFFSET_DP),
        widthDp = widthDp.coerceIn(MIN_WIDTH_DP, MAX_WIDTH_DP),
        heightDp = heightDp.coerceIn(MIN_HEIGHT_DP, MAX_HEIGHT_DP),
        autoDismissSec = autoDismissSec.coerceIn(MIN_AUTO_DISMISS_SEC, MAX_AUTO_DISMISS_SEC),
        expandedWidthDp = expandedWidthDp.coerceIn(MIN_EXPANDED_WIDTH_DP, MAX_EXPANDED_WIDTH_DP),
        expandedMaxHeightDp = expandedMaxHeightDp.coerceIn(MIN_EXPANDED_MAX_HEIGHT_DP, MAX_EXPANDED_MAX_HEIGHT_DP),
    )

    companion object {
        const val DEFAULT_TOP_OFFSET_DP = 3
        const val DEFAULT_WIDTH_DP = 252
        const val DEFAULT_HEIGHT_DP = 36
        const val DEFAULT_AUTO_DISMISS_SEC = 5
        const val DEFAULT_EXPANDED_WIDTH_DP = 336
        const val DEFAULT_EXPANDED_MAX_HEIGHT_DP = 240
        const val MIN_TOP_OFFSET_DP = -4
        const val MAX_TOP_OFFSET_DP = 24
        const val MIN_WIDTH_DP = 180
        const val MAX_WIDTH_DP = 344
        const val MIN_HEIGHT_DP = 30
        const val MAX_HEIGHT_DP = 56
        const val MIN_AUTO_DISMISS_SEC = 3
        const val MAX_AUTO_DISMISS_SEC = 10
        const val MIN_EXPANDED_WIDTH_DP = 240
        const val MAX_EXPANDED_WIDTH_DP = 360
        const val MIN_EXPANDED_MAX_HEIGHT_DP = 140
        const val MAX_EXPANDED_MAX_HEIGHT_DP = 360
    }
}

/** Routing policy when a local sherpa-onnx offline ASR model is installed and active. */
enum class OfflineAsrRoutingMode {
    /** Default: use system online ASR first, seamlessly fall back to local model when offline or on ASR error 1/2/12/13. */
    AUTO_FALLBACK,
    /** Prefer the active local sherpa-onnx model directly without waiting for Google Speech Services. */
    LOCAL_FIRST,
}

/** Local chat routing policy: cloud first with offline fallback, privacy-first local only, or cloud only. */
enum class LocalChatFallbackMode(val wireName: String, val labelZh: String) {
    CLOUD_FIRST_LOCAL_FALLBACK("cloud_first_local_fallback", "优先云端，断网自动切本地"),
    LOCAL_ONLY_PRIVACY("local_only_privacy", "全程仅本机（最隐私）"),
    CLOUD_ONLY("cloud_only", "仅用云端"),
}

/** Pure-Kotlin configuration model for on-device sherpa-onnx offline ASR routing and active pack selection. */
data class OfflineAsrConfig(
    val routingMode: OfflineAsrRoutingMode = OfflineAsrRoutingMode.AUTO_FALLBACK,
    val activePackId: String? = null,
    val twoPassEnabled: Boolean = false,
    val noiseSuppressionEnabled: Boolean = true,
    val customCorrectionsRaw: String = "",
    val activeVoiceprintModelId: String? = null,
    val modelMirrorPrefix: String = "",
    val activeOfflineLlmModelId: String? = null,
    val remoteCatalogUrl: String = "",
    val allowUnsignedCustomCatalog: Boolean = false,
    val localChatFallbackMode: LocalChatFallbackMode = LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK,
    val activeTtsModelId: String? = null,
) {
    val activeAsrModelId: String? get() = activePackId

    fun normalized(): OfflineAsrConfig = copy(
        activePackId = activePackId?.trim()?.takeIf { it.isNotEmpty() },
        customCorrectionsRaw = customCorrectionsRaw.take(4096),
        activeVoiceprintModelId = activeVoiceprintModelId?.trim()?.takeIf { it.isNotEmpty() },
        modelMirrorPrefix = modelMirrorPrefix.trim().trimEnd('/').take(512),
        activeOfflineLlmModelId = activeOfflineLlmModelId?.trim()?.takeIf { it.isNotEmpty() },
        remoteCatalogUrl = remoteCatalogUrl.trim().take(1024),
        localChatFallbackMode = localChatFallbackMode,
        activeTtsModelId = activeTtsModelId?.trim()?.takeIf { it.isNotEmpty() },
    )

    companion object {
        fun parseRoutingMode(raw: String?): OfflineAsrRoutingMode =
            OfflineAsrRoutingMode.entries.firstOrNull { it.name == raw } ?: OfflineAsrRoutingMode.AUTO_FALLBACK

        fun routingModeLabel(mode: OfflineAsrRoutingMode): String = when (mode) {
            OfflineAsrRoutingMode.AUTO_FALLBACK -> "自动兜底（默认）"
            OfflineAsrRoutingMode.LOCAL_FIRST -> "优先本地离线"
        }

        fun parseLocalChatFallbackMode(raw: String?): LocalChatFallbackMode =
            LocalChatFallbackMode.entries.firstOrNull { it.name == raw || it.wireName == raw }
                ?: LocalChatFallbackMode.CLOUD_FIRST_LOCAL_FALLBACK

        fun localChatFallbackModeLabel(mode: LocalChatFallbackMode): String = mode.labelZh
    }
}

/** Pure-Kotlin configuration model for hardware key cancel/e-stop bindings and idle edge-handle visibility. */
data class MarsControlConfig(
    val bindings: HardwareKeyBindings = HardwareKeyBindings(),
    val hideEdgeHandleWhenIdle: Boolean = false,
    /** Exposes diagnostic, sandbox, quant and workstation surfaces when explicitly enabled. */
    val developerToolsEnabled: Boolean = false,
    /** Keeps the legacy price-comparison route off until developer tools are enabled. */
    val priceComparisonEnabled: Boolean = false,
    /** Opt-in (default OFF): after one explicit Gate 2 biometric authorization, allow bounded continuation of immediate follow-up checkout steps. */
    val dynamicIsland: DynamicIslandConfig = DynamicIslandConfig(),
    val offlineAsr: OfflineAsrConfig = OfflineAsrConfig(),
    /** Enables L2 Fast Orchestrator (defaults to reusing primary model at low effort + cache prefix). */
    val fastOrchestratorEnabled: Boolean = true,
    /** Prefers an installed & loaded on-device embedded model for L2 when available. */
    val preferLocalEmbeddedModel: Boolean = false,
    /** L1 CAS Symbolic Pathway execution mode (OFF / SHADOW / ACTIVE). */
    val pathwayExecutionMode: PathwayExecutionMode = PathwayExecutionMode.ACTIVE,
    /** Three-tier autonomy policy across GUI (Mode 1) and Workstation flows. */
    val autonomyLevel: MarsAutonomyLevel = MarsAutonomyLevel.SUPERVISED,
    /** Epoch millis when timed FULL_ACCESS expires, or -1L for session-only. */
    val fullAccessExpiresAtMs: Long = 0L,
    /** Persisted active voiceprint morph preset (spectrum / wave / sphere). */
    val voiceprintMorph: VoiceprintMorph = VoiceprintMorph.SPECTRUM,
    /** Global degraded performance mode: zero blur, zero springs, static surfaces. */
    val performanceDegradedMode: Boolean = false,
) {
    val canUsePriceComparison: Boolean get() = developerToolsEnabled && priceComparisonEnabled

    fun effectiveAutonomyLevel(
        nowMs: Long = System.currentTimeMillis(),
        elderCare: Boolean = false,
        sessionFullAccessActive: Boolean = MarsControlPrefsStore.isSessionFullAccessActive(),
    ): MarsAutonomyLevel = MarsAutonomyResolver.resolveEffective(
        configured = autonomyLevel,
        fullAccessExpiresAtMs = fullAccessExpiresAtMs,
        sessionFullAccessActive = sessionFullAccessActive,
        nowMs = nowMs,
        developerToolsEnabled = developerToolsEnabled,
        elderCare = elderCare,
    )

    fun toEdgePanelConfig(): EdgePanelConfig = EdgePanelConfig(
        hideWhenIdle = hideEdgeHandleWhenIdle,
        hardwareKeyBindingActive = bindings.anyActive,
    )

    companion object {
        fun parseAction(raw: String?): KeyBindingAction =
            KeyBindingAction.entries.firstOrNull { it.name == raw } ?: KeyBindingAction.NONE

        fun actionLabel(action: KeyBindingAction): String = when (action) {
            KeyBindingAction.NONE -> "关闭（默认）"
            KeyBindingAction.CANCEL_TASK -> "取消当前任务"
            KeyBindingAction.EMERGENCY_STOP -> "全局物理急停"
        }
    }
}

/** Process-wide persisted store connecting Settings UI, [Mode1AccessibilityService], and [EmergencyStopCapsule]. */
object MarsControlPrefsStore {
    private const val PREFS_NAME = "mars_control_prefs"
    private const val KEY_VOL_DOWN_TRIPLE = "bind_vol_down_triple"
    private const val KEY_MEDIA_PLAY_PAUSE = "bind_media_play_pause"
    private const val KEY_HEADSET_HOOK = "bind_headset_hook"
    private const val KEY_HIDE_IDLE_EDGE = "hide_edge_handle_when_idle"
    private const val KEY_DEVELOPER_TOOLS = "developer_tools_enabled"
    private const val KEY_PRICE_COMPARISON = "price_comparison_enabled"
    private const val KEY_ISLAND_TOP_OFFSET_DP = "dynamic_island_top_offset_dp"
    private const val KEY_ISLAND_WIDTH_DP = "dynamic_island_width_dp"
    private const val KEY_ISLAND_HEIGHT_DP = "dynamic_island_height_dp"
    private const val KEY_ISLAND_NOTIFICATIONS_ENABLED = "dynamic_island_notifications_enabled"
    private const val KEY_ISLAND_HIDE_SENSITIVE = "dynamic_island_hide_sensitive_body"
    private const val KEY_ISLAND_AUTO_DISMISS_SEC = "dynamic_island_auto_dismiss_sec"
    private const val KEY_ISLAND_PREFER_MARS_ALERTS = "dynamic_island_prefer_mars_alerts"
    private const val KEY_ISLAND_EXPANDED_WIDTH_DP = "dynamic_island_expanded_width_dp"
    private const val KEY_ISLAND_EXPANDED_MAX_HEIGHT_DP = "dynamic_island_expanded_max_height_dp"
    private const val KEY_OFFLINE_ASR_ROUTING_MODE = "offline_asr_routing_mode"
    private const val KEY_OFFLINE_ASR_ACTIVE_PACK_ID = "offline_asr_active_pack_id"
    private const val KEY_OFFLINE_ASR_TWO_PASS_ENABLED = "offline_asr_two_pass_enabled"
    private const val KEY_OFFLINE_ASR_NOISE_SUPPRESSION_ENABLED = "offline_asr_noise_suppression_enabled"
    private const val KEY_OFFLINE_ASR_CUSTOM_CORRECTIONS = "offline_asr_custom_corrections"
    private const val KEY_ACTIVE_VOICEPRINT_MODEL_ID = "local_voiceprint_active_model_id"
    private const val KEY_MODEL_MIRROR_PREFIX = "local_model_mirror_prefix"
    private const val KEY_ACTIVE_OFFLINE_LLM_MODEL_ID = "local_offline_llm_active_model_id"
    private const val KEY_ACTIVE_TTS_MODEL_ID = "active_tts_model_id"
    private const val KEY_REMOTE_CATALOG_URL = "local_model_remote_catalog_url"
    private const val KEY_ALLOW_UNSIGNED_CUSTOM_CATALOG = "local_model_allow_unsigned_custom_catalog"
    private const val KEY_LOCAL_CHAT_FALLBACK_MODE = "local_chat_fallback_mode"
    private const val KEY_FAST_ORCHESTRATOR_ENABLED = "fast_orchestrator_enabled"
    private const val KEY_PREFER_LOCAL_EMBEDDED_MODEL = "prefer_local_embedded_model"
    private const val KEY_PATHWAY_EXECUTION_MODE = "pathway_execution_mode"
    private const val KEY_AUTONOMY_LEVEL = "autonomy_level"
    private const val KEY_FULL_ACCESS_EXPIRES_AT_MS = "full_access_expires_at_ms"
    private const val KEY_VOICEPRINT_MORPH = "voiceprint_morph"
    private const val KEY_PERFORMANCE_DEGRADED = "performance_degraded_mode"

    @Volatile
    private var sessionFullAccessGranted: Boolean = false

    fun markSessionFullAccess(active: Boolean) {
        sessionFullAccessGranted = active
    }

    fun isSessionFullAccessActive(): Boolean = sessionFullAccessGranted

    private val listeners = CopyOnWriteArraySet<(MarsControlConfig) -> Unit>()

    fun load(context: Context): MarsControlConfig {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val bindings = HardwareKeyBindings(
            volumeDownTriple = MarsControlConfig.parseAction(prefs.getString(KEY_VOL_DOWN_TRIPLE, null)),
            mediaPlayPause = MarsControlConfig.parseAction(prefs.getString(KEY_MEDIA_PLAY_PAUSE, null)),
            headsetHook = MarsControlConfig.parseAction(prefs.getString(KEY_HEADSET_HOOK, null)),
        )
        val offlineAsr = OfflineAsrConfig(
            routingMode = OfflineAsrConfig.parseRoutingMode(prefs.getString(KEY_OFFLINE_ASR_ROUTING_MODE, null)),
            activePackId = prefs.getString(KEY_OFFLINE_ASR_ACTIVE_PACK_ID, null),
            twoPassEnabled = prefs.getBoolean(KEY_OFFLINE_ASR_TWO_PASS_ENABLED, false),
            noiseSuppressionEnabled = prefs.getBoolean(KEY_OFFLINE_ASR_NOISE_SUPPRESSION_ENABLED, true),
            customCorrectionsRaw = prefs.getString(KEY_OFFLINE_ASR_CUSTOM_CORRECTIONS, "").orEmpty(),
            activeVoiceprintModelId = prefs.getString(KEY_ACTIVE_VOICEPRINT_MODEL_ID, null),
            modelMirrorPrefix = prefs.getString(KEY_MODEL_MIRROR_PREFIX, "").orEmpty(),
            activeOfflineLlmModelId = prefs.getString(KEY_ACTIVE_OFFLINE_LLM_MODEL_ID, null),
            remoteCatalogUrl = prefs.getString(KEY_REMOTE_CATALOG_URL, "").orEmpty(),
            allowUnsignedCustomCatalog = prefs.getBoolean(KEY_ALLOW_UNSIGNED_CUSTOM_CATALOG, false),
            localChatFallbackMode = OfflineAsrConfig.parseLocalChatFallbackMode(
                prefs.getString(KEY_LOCAL_CHAT_FALLBACK_MODE, null),
            ),
            activeTtsModelId = prefs.getString(KEY_ACTIVE_TTS_MODEL_ID, null),
        ).normalized()
        return MarsControlConfig(
            bindings = bindings,
            hideEdgeHandleWhenIdle = prefs.getBoolean(KEY_HIDE_IDLE_EDGE, false),
            developerToolsEnabled = prefs.getBoolean(KEY_DEVELOPER_TOOLS, false),
            priceComparisonEnabled = prefs.getBoolean(KEY_PRICE_COMPARISON, false),
            dynamicIsland = readIslandConfig(prefs),
            offlineAsr = offlineAsr,
            fastOrchestratorEnabled = prefs.getBoolean(KEY_FAST_ORCHESTRATOR_ENABLED, true),
            preferLocalEmbeddedModel = prefs.getBoolean(KEY_PREFER_LOCAL_EMBEDDED_MODEL, false),
            pathwayExecutionMode = PathwayExecutionMode.fromNameOrDefault(
                prefs.getString(KEY_PATHWAY_EXECUTION_MODE, null),
                PathwayExecutionMode.ACTIVE,
            ),
            autonomyLevel = MarsAutonomyLevel.fromWire(prefs.getString(KEY_AUTONOMY_LEVEL, null)),
            fullAccessExpiresAtMs = prefs.getLong(KEY_FULL_ACCESS_EXPIRES_AT_MS, 0L),
            voiceprintMorph = VoiceprintMorph.fromWire(prefs.getString(KEY_VOICEPRINT_MORPH, null)),
            performanceDegradedMode = prefs.getBoolean(KEY_PERFORMANCE_DEGRADED, false),
        )
    }

    fun setVoiceprintMorph(context: Context, morph: VoiceprintMorph): MarsControlConfig {
        val updated = load(context).copy(voiceprintMorph = morph)
        save(context, updated)
        return updated
    }

    fun setAutonomyLevel(
        context: Context,
        level: MarsAutonomyLevel,
        duration: FullAccessDuration? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): MarsControlConfig {
        val current = load(context)
        val expiresAt = when (level) {
            MarsAutonomyLevel.FULL_ACCESS -> {
                val chosen = duration ?: FullAccessDuration.MINUTES_30
                if (chosen == FullAccessDuration.SESSION_ONLY) {
                    sessionFullAccessGranted = true
                    FullAccessDuration.SESSION_ONLY.durationMs
                } else {
                    sessionFullAccessGranted = false
                    nowMs + chosen.durationMs
                }
            }
            else -> {
                sessionFullAccessGranted = false
                0L
            }
        }
        val updated = current.copy(
            autonomyLevel = level,
            fullAccessExpiresAtMs = expiresAt,
        )
        save(context, updated)
        return updated
    }

    fun save(context: Context, config: MarsControlConfig) {
        val normalized = config.copy(
            dynamicIsland = config.dynamicIsland.clamped(),
            offlineAsr = config.offlineAsr.normalized(),
        )
        val offlineAsr = normalized.offlineAsr
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(KEY_VOL_DOWN_TRIPLE, normalized.bindings.volumeDownTriple.name)
            .putString(KEY_MEDIA_PLAY_PAUSE, normalized.bindings.mediaPlayPause.name)
            .putString(KEY_HEADSET_HOOK, normalized.bindings.headsetHook.name)
            .putBoolean(KEY_HIDE_IDLE_EDGE, normalized.hideEdgeHandleWhenIdle)
            .putBoolean(KEY_DEVELOPER_TOOLS, normalized.developerToolsEnabled)
            .putBoolean(KEY_PRICE_COMPARISON, normalized.priceComparisonEnabled)
            .let { writeIslandConfig(it, normalized.dynamicIsland) }
            .putString(KEY_OFFLINE_ASR_ROUTING_MODE, offlineAsr.routingMode.name)
            .putString(KEY_OFFLINE_ASR_ACTIVE_PACK_ID, offlineAsr.activePackId)
            .putBoolean(KEY_OFFLINE_ASR_TWO_PASS_ENABLED, offlineAsr.twoPassEnabled)
            .putBoolean(KEY_OFFLINE_ASR_NOISE_SUPPRESSION_ENABLED, offlineAsr.noiseSuppressionEnabled)
            .putString(KEY_OFFLINE_ASR_CUSTOM_CORRECTIONS, offlineAsr.customCorrectionsRaw)
            .putString(KEY_ACTIVE_VOICEPRINT_MODEL_ID, offlineAsr.activeVoiceprintModelId)
            .putString(KEY_MODEL_MIRROR_PREFIX, offlineAsr.modelMirrorPrefix)
            .putString(KEY_ACTIVE_OFFLINE_LLM_MODEL_ID, offlineAsr.activeOfflineLlmModelId)
            .putString(KEY_REMOTE_CATALOG_URL, offlineAsr.remoteCatalogUrl)
            .putBoolean(KEY_ALLOW_UNSIGNED_CUSTOM_CATALOG, offlineAsr.allowUnsignedCustomCatalog)
            .putString(KEY_LOCAL_CHAT_FALLBACK_MODE, offlineAsr.localChatFallbackMode.wireName)
            .putString(KEY_ACTIVE_TTS_MODEL_ID, offlineAsr.activeTtsModelId)
            .putBoolean(KEY_FAST_ORCHESTRATOR_ENABLED, normalized.fastOrchestratorEnabled)
            .putBoolean(KEY_PREFER_LOCAL_EMBEDDED_MODEL, normalized.preferLocalEmbeddedModel)
            .putString(KEY_PATHWAY_EXECUTION_MODE, normalized.pathwayExecutionMode.name)
            .putString(KEY_AUTONOMY_LEVEL, normalized.autonomyLevel.wireName)
            .putLong(KEY_FULL_ACCESS_EXPIRES_AT_MS, normalized.fullAccessExpiresAtMs)
            .putString(KEY_VOICEPRINT_MORPH, normalized.voiceprintMorph.wireName)
            .putBoolean(KEY_PERFORMANCE_DEGRADED, normalized.performanceDegradedMode)
            .apply()
        listeners.forEach { runCatching { it(normalized) } }
    }

    internal fun readIslandConfig(prefs: SharedPreferences): DynamicIslandConfig =
        DynamicIslandConfig(
            topOffsetDp = prefs.getInt(KEY_ISLAND_TOP_OFFSET_DP, DynamicIslandConfig.DEFAULT_TOP_OFFSET_DP),
            widthDp = prefs.getInt(KEY_ISLAND_WIDTH_DP, DynamicIslandConfig.DEFAULT_WIDTH_DP),
            heightDp = prefs.getInt(KEY_ISLAND_HEIGHT_DP, DynamicIslandConfig.DEFAULT_HEIGHT_DP),
            notificationsEnabled = prefs.getBoolean(KEY_ISLAND_NOTIFICATIONS_ENABLED, false),
            hideSensitiveBody = prefs.getBoolean(KEY_ISLAND_HIDE_SENSITIVE, true),
            autoDismissSec = prefs.getInt(KEY_ISLAND_AUTO_DISMISS_SEC, DynamicIslandConfig.DEFAULT_AUTO_DISMISS_SEC),
            preferIslandForMarsAlerts = prefs.getBoolean(KEY_ISLAND_PREFER_MARS_ALERTS, false),
            expandedWidthDp = prefs.getInt(KEY_ISLAND_EXPANDED_WIDTH_DP, DynamicIslandConfig.DEFAULT_EXPANDED_WIDTH_DP),
            expandedMaxHeightDp = prefs.getInt(
                KEY_ISLAND_EXPANDED_MAX_HEIGHT_DP,
                DynamicIslandConfig.DEFAULT_EXPANDED_MAX_HEIGHT_DP,
            ),
        ).clamped()

    internal fun writeIslandConfig(editor: SharedPreferences.Editor, island: DynamicIslandConfig): SharedPreferences.Editor =
        editor
            .putInt(KEY_ISLAND_TOP_OFFSET_DP, island.topOffsetDp)
            .putInt(KEY_ISLAND_WIDTH_DP, island.widthDp)
            .putInt(KEY_ISLAND_HEIGHT_DP, island.heightDp)
            .putBoolean(KEY_ISLAND_NOTIFICATIONS_ENABLED, island.notificationsEnabled)
            .putBoolean(KEY_ISLAND_HIDE_SENSITIVE, island.hideSensitiveBody)
            .putInt(KEY_ISLAND_AUTO_DISMISS_SEC, island.autoDismissSec)
            .putBoolean(KEY_ISLAND_PREFER_MARS_ALERTS, island.preferIslandForMarsAlerts)
            .putInt(KEY_ISLAND_EXPANDED_WIDTH_DP, island.expandedWidthDp)
            .putInt(KEY_ISLAND_EXPANDED_MAX_HEIGHT_DP, island.expandedMaxHeightDp)

    fun addListener(listener: (MarsControlConfig) -> Unit) {
        listeners.add(listener)
    }

    fun removeListener(listener: (MarsControlConfig) -> Unit) {
        listeners.remove(listener)
    }
}
