package org.mobileagent.v2.app

import android.Manifest
import android.app.Activity
import android.content.res.ColorStateList
import org.mobileagent.v2.app.chat.ChatChannel
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Handler
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsThemedSpinnerAdapter
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import androidx.core.content.ContextCompat
import org.mobileagent.v2.app.model.usesProviderVoice
import org.mobileagent.v2.app.voice.JdkWssWebSocketClient
import org.mobileagent.v2.app.voice.VoiceSessionLedger
import org.mobileagent.v2.app.voice.VoiceUiState
import org.mobileagent.v2.app.voice.VoiceUserSettings
import org.mobileagent.v2.app.voice.plugins.OpenAiRealtimeVoicePlugin
import org.mobileagent.v2.spi.voice.VoiceEngineKind
import org.mobileagent.v2.spi.voice.VoiceSessionState

internal class VoicePanelSection(
    private val activity: Activity,
    private val runtime: TaskRuntime,
    private val mainHandler: Handler,
    private val requestAudioPermission: () -> Unit,
) {
    private val ordinaryVoiceLease = VoiceCaptureLeaseSlot<org.mobileagent.v2.app.tool.approval.voice.ApprovalAudioCaptureLease>()
    private val emergencyStopBus = EmergencyStopBus.GLOBAL
    private val voiceOrchestrator = runtime.voiceOrchestrator
    private var palette: MarsPalette = MarsThemeController(activity).palette(activity.resources.configuration)
    private var voiceCallCard: LinearLayout? = null
    private var voiceSettingsCard: LinearLayout? = null
    private val settingsEdits = mutableListOf<EditText>()
    private val settingsSpinners = mutableListOf<Spinner>()
    private val settingsButtons = mutableListOf<Pair<Button, Role>>()
    private lateinit var voiceCallToggleBtn: Button
    private lateinit var voiceMuteBtn: Button
    private lateinit var voiceStatusBadgeText: TextView
    private lateinit var voiceNoticeText: TextView
    private lateinit var voiceTranscriptText: TextView
    private lateinit var voiceUsageSummaryText: TextView
    private lateinit var voiceConfigFeedbackText: TextView
    private lateinit var voiceSettingsSourceText: TextView
    private var cachedVoiceSettings: VoiceUserSettings = VoiceUserSettings()
    private var sourceRefreshGeneration = 0L

    fun buildVoiceCallBar(): LinearLayout {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        voiceCallCard = card
        voiceStatusBadgeText = activity.label("实时语音 · 待机（未连接）", 13f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textPrimary)
        }
        card.addView(voiceStatusBadgeText)

        val btnRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        voiceCallToggleBtn = activity.button("开始实时通话") {
            if (voiceOrchestrator.currentUiState().isActive) {
                runtime.runVoiceIo { voiceOrchestrator.stopSession("user_hangup") }
            } else {
                requestMicAndStartVoiceCall()
            }
        }
        voiceMuteBtn = activity.button("静音") {
            voiceOrchestrator.toggleMute()
        }.apply {
            isEnabled = false
        }
        btnRow.addView(voiceCallToggleBtn, LinearLayout.LayoutParams(0, -2, 1.3f))
        btnRow.addView(voiceMuteBtn, LinearLayout.LayoutParams(0, -2, 0.9f).apply { leftMargin = activity.dp(6) })
        card.addView(btnRow)

        voiceNoticeText = activity.label("", 12f).apply {
            setTextColor(palette.textSecondary)
            setPadding(activity.dp(6), activity.dp(4), activity.dp(6), activity.dp(4))
            visibility = View.GONE
        }
        card.addView(voiceNoticeText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(4) })

        voiceTranscriptText = activity.label("", 12f).apply {
            setTextColor(palette.textPrimary)
            setPadding(activity.dp(6), activity.dp(5), activity.dp(6), activity.dp(5))
            maxLines = 5
            visibility = View.GONE
        }
        card.addView(voiceTranscriptText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(4) })
        applyPalette(palette)
        return card
    }

    internal fun requestMicAndStartVoiceCall(): Boolean {
        if (emergencyStopBus.isKilled()) {
            if (::voiceNoticeText.isInitialized) {
                voiceNoticeText.visibility = View.VISIBLE
                voiceNoticeText.text = "HALTED_USER_KILL · 请先重置急停后再开启实时语音"
            }
            return false
        }
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            requestAudioPermission()
            return false
        }
        startVoiceCallAsync()
        return true
    }

    fun startVoiceCallAsync() {
        val state = voiceOrchestrator.currentUiState()
        if (state.isActive || state.state == VoiceSessionState.CONNECTING) return
        val leaseGeneration = ordinaryVoiceLease.acquireIfIdle(sessionActive = false) {
            runtime.approvalAudioLeases.tryAcquire()
        }
        if (leaseGeneration == null) {
            Toast.makeText(activity, "本机审批或声纹注册正在使用麦克风", Toast.LENGTH_SHORT).show()
            return
        }
        runtime.warmUpLocalAsrIfPreferred(LocalAsrWarmupTrigger.VOICE_CALL)
        if (Mode1AccessibilityService.current != null || Settings.canDrawOverlays(activity)) {
            EmergencyStopForegroundService.ensureVisible(activity)
        }
        runtime.runChatIo {
            val sessionId = runCatching { runtime.chatSessionId(ChatChannel.VOICE) }.getOrNull()
            runtime.runVoiceIo {
                val voiceSettings = runCatching { runtime.voiceConfigStore.load() }.getOrDefault(VoiceUserSettings())
                val cloudSettings = runCatching { runtime.config.load() }.getOrNull()
                val started = runCatching {
                    voiceOrchestrator.startSession(runtime.effectiveVoiceSettings(voiceSettings, cloudSettings), sessionId)
                }.getOrDefault(false)
                if (!started) {
                    ordinaryVoiceLease.release(leaseGeneration)
                }
            }
        }
    }

    fun refreshVoiceSettingsSource() {
        if (!::voiceSettingsSourceText.isInitialized) return
        val generation = ++sourceRefreshGeneration
        runtime.runIo {
            val cloud = runCatching { runtime.config.load() }.getOrNull()
            mainHandler.post {
                if (activity.isDestroyed || generation != sourceRefreshGeneration) return@post
                voiceSettingsSourceText.text = if (cloud?.usesProviderVoice() == true) {
                    "生效来源 · 模型配置（${cloud.provider.label}）"
                } else {
                    "生效来源 · 实时语音三引擎配置"
                }
            }
        }
    }

    fun renderVoiceUiState(state: VoiceUiState) {
        if (!state.isActive && state.state != VoiceSessionState.CONNECTING) {
            ordinaryVoiceLease.release()
        }
        if (!::voiceStatusBadgeText.isInitialized) return
        voiceStatusBadgeText.text = "实时语音 · ${state.statusBadge} · 引擎：${state.engineBadge}"
        voiceCallToggleBtn.text = if (state.isActive) "挂断通话" else "开始实时通话"
        voiceMuteBtn.isEnabled = state.isActive
        voiceMuteBtn.text = if (state.isMuted) "取消静音" else "静音"
        styleVoiceButtons()
        if (state.noticeBanner.isNotBlank()) {
            voiceNoticeText.visibility = View.VISIBLE
            voiceNoticeText.text = state.noticeBanner
        } else {
            voiceNoticeText.visibility = View.GONE
        }
        if (state.transcriptLines.isNotEmpty()) {
            voiceTranscriptText.visibility = View.VISIBLE
            voiceTranscriptText.text = state.transcriptLines.takeLast(5).joinToString("\n")
        } else {
            voiceTranscriptText.visibility = View.GONE
        }
        if (::voiceUsageSummaryText.isInitialized && state.usageSummary.isNotBlank()) {
            voiceUsageSummaryText.text = state.usageSummary
        }
    }

    fun releaseAudioCaptureLease() {
        ordinaryVoiceLease.release()
    }

    fun buildVoiceSettingsCard(): LinearLayout {
        settingsEdits.clear()
        settingsSpinners.clear()
        settingsButtons.clear()
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
        }
        voiceSettingsCard = card
        val priorityOptions = listOf(
            listOf(VoiceEngineKind.OPENAI_REALTIME_COMPAT, VoiceEngineKind.GEMINI_LIVE, VoiceEngineKind.CASCADE_FALLBACK) to
                "百炼/OpenAI → Gemini Live → 级联 0 元（默认）",
            listOf(VoiceEngineKind.GEMINI_LIVE, VoiceEngineKind.OPENAI_REALTIME_COMPAT, VoiceEngineKind.CASCADE_FALLBACK) to
                "Gemini Live → 百炼/OpenAI → 级联 0 元",
            listOf(VoiceEngineKind.CASCADE_FALLBACK) to
                "仅级联 0 元本地兜底（零云端语音费用）",
        )
        val presetOptions = listOf(
            VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI to "阿里云百炼 Qwen-Omni-Realtime",
            VoiceUserSettings.PRESET_OPENAI_REALTIME to "OpenAI Realtime 兼容",
            VoiceUserSettings.PRESET_GEMINI_LIVE to "Gemini Live (BidiGenerateContent)",
            VoiceUserSettings.PRESET_CASCADE_FREE to "级联 0 元兜底（免 Key）",
        )

        card.addView(activity.label("自动降级优先级", 13f))
        val prioritySpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            adapter = MarsThemedSpinnerAdapter(
                activity,
                priorityOptions.map { it.second },
                palette = palette,
                selectedIndex = { selectedItemPosition },
            )
        }
        settingsSpinners += prioritySpinner
        card.addView(prioritySpinner)

        card.addView(activity.label("预设快捷填充", 13f))
        val presetSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            adapter = MarsThemedSpinnerAdapter(
                activity,
                presetOptions.map { it.second },
                palette = palette,
                selectedIndex = { selectedItemPosition },
            )
        }
        settingsSpinners += presetSpinner
        card.addView(presetSpinner)

        fun voiceEdit(hintText: String, inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT): EditText = EditText(activity).apply {
            hint = hintText
            setSingleLine(true)
            inputType = inputTypeFlags
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(activity, palette)
            settingsEdits += this
        }

        card.addView(activity.label("百炼 / OpenAI Realtime WSS URL & Model", 12f))
        val openAiUrlEdit = voiceEdit(VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val openAiModelEdit = voiceEdit(VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL)
        val openAiKeyEdit = voiceEdit("百炼 / OpenAI API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            isSaveEnabled = false
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        card.addView(openAiUrlEdit)
        card.addView(openAiModelEdit)
        card.addView(openAiKeyEdit)

        card.addView(activity.label("Gemini Live WSS URL & Model", 12f))
        val geminiUrlEdit = voiceEdit(VoiceUserSettings.GEMINI_LIVE_DEFAULT_URL, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        val geminiModelEdit = voiceEdit(VoiceUserSettings.GEMINI_LIVE_DEFAULT_MODEL)
        val geminiKeyEdit = voiceEdit("Gemini Live API Key", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {
            isSaveEnabled = false
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        }
        card.addView(geminiUrlEdit)
        card.addView(geminiModelEdit)
        card.addView(geminiKeyEdit)

        card.addView(activity.label("静音自动挂断超时（秒，默认 60）", 12f))
        val silenceTimeoutEdit = voiceEdit("60", InputType.TYPE_CLASS_NUMBER)
        card.addView(silenceTimeoutEdit)

        var appliedPresetPosition = presetSpinner.selectedItemPosition
        presetSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (position == appliedPresetPosition) return
                appliedPresetPosition = position
                when (presetOptions.getOrNull(position)?.first) {
                    VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI -> {
                        openAiUrlEdit.setText(VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL)
                        openAiModelEdit.setText(VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL)
                    }
                    VoiceUserSettings.PRESET_OPENAI_REALTIME -> {
                        openAiUrlEdit.setText(VoiceUserSettings.OPENAI_REALTIME_URL)
                        openAiModelEdit.setText(VoiceUserSettings.OPENAI_REALTIME_MODEL)
                    }
                    VoiceUserSettings.PRESET_GEMINI_LIVE -> {
                        geminiUrlEdit.setText(VoiceUserSettings.GEMINI_LIVE_DEFAULT_URL)
                        geminiModelEdit.setText(VoiceUserSettings.GEMINI_LIVE_DEFAULT_MODEL)
                    }
                    VoiceUserSettings.PRESET_CASCADE_FREE -> {
                        prioritySpinner.setSelection(2)
                    }
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        voiceConfigFeedbackText = activity.label("正在读取本地加密语音配置…", 12f).apply {
            setTextColor(palette.textSecondary)
            setPadding(activity.dp(2), activity.dp(4), activity.dp(2), activity.dp(4))
        }
        voiceSettingsSourceText = activity.label("正在读取生效来源…", 12f)
        voiceUsageSummaryText = activity.label(runtime.voiceLedger.formatCompactUsageReport(), 12f).apply {
            setTextColor(palette.textPrimary)
            setPadding(activity.dp(6), activity.dp(6), activity.dp(6), activity.dp(6))
        }

        val actionRow = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(
            settingsButton("保存语音配置", Role.PRIMARY_ACTION) {
                val selectedPriority = priorityOptions.getOrNull(prioritySpinner.selectedItemPosition)?.first
                    ?: VoiceUserSettings.DEFAULT_PRIORITY_ORDER
                val selectedPreset = presetOptions.getOrNull(presetSpinner.selectedItemPosition)?.first
                    ?: VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI
                val timeoutSec = silenceTimeoutEdit.text.toString().trim().toIntOrNull()?.coerceIn(10, 600)
                    ?: VoiceUserSettings.DEFAULT_SILENCE_TIMEOUT_SECONDS
                val typedOpenAiKey = openAiKeyEdit.text.toString().trim()
                val typedGeminiKey = geminiKeyEdit.text.toString().trim()
                val updated = VoiceUserSettings(
                    priorityOrder = selectedPriority,
                    openAiPresetId = selectedPreset,
                    openAiWsUrl = openAiUrlEdit.text.toString().trim().ifEmpty { VoiceUserSettings.DASHSCOPE_QWEN_OMNI_URL },
                    openAiModel = openAiModelEdit.text.toString().trim().ifEmpty { VoiceUserSettings.DASHSCOPE_QWEN_OMNI_MODEL },
                    openAiApiKey = typedOpenAiKey.ifEmpty { cachedVoiceSettings.openAiApiKey },
                    geminiWsUrl = geminiUrlEdit.text.toString().trim().ifEmpty { VoiceUserSettings.GEMINI_LIVE_DEFAULT_URL },
                    geminiModel = geminiModelEdit.text.toString().trim().ifEmpty { VoiceUserSettings.GEMINI_LIVE_DEFAULT_MODEL },
                    geminiApiKey = typedGeminiKey.ifEmpty { cachedVoiceSettings.geminiApiKey },
                    silenceTimeoutSeconds = timeoutSec,
                )
                voiceConfigFeedbackText.text = "正在加密保存语音配置…"
                runtime.runIo {
                    val saved = runCatching {
                        runtime.voiceConfigStore.save(updated)
                        val loaded = runtime.voiceConfigStore.load()
                        val sourceUpdated = runCatching { runtime.config.disableProviderVoice() }.isSuccess
                        loaded to sourceUpdated
                    }
                    mainHandler.post {
                        if (activity.isDestroyed) return@post
                        refreshVoiceSettingsSource()
                        saved.onSuccess { (loaded, sourceUpdated) ->
                            cachedVoiceSettings = loaded
                            openAiKeyEdit.text.clear()
                            geminiKeyEdit.text.clear()
                            openAiKeyEdit.hint = "百炼/OpenAI Key：${VoiceSessionLedger.maskApiKey(loaded.openAiApiKey)}"
                            geminiKeyEdit.hint = "Gemini Key：${VoiceSessionLedger.maskApiKey(loaded.geminiApiKey)}"
                            voiceConfigFeedbackText.text = if (sourceUpdated) {
                                "实时语音配置已加密保存（仅存本机）"
                            } else {
                                "实时语音配置已加密保存，切换生效来源失败"
                            }
                        }.onFailure {
                            voiceConfigFeedbackText.text = "保存失败，请检查本机 Keystore 状态"
                        }
                    }
                }
            },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        actionRow.addView(
            settingsButton("测试实时连接", Role.SECONDARY_ACTION) {
                val preset = presetOptions.getOrNull(presetSpinner.selectedItemPosition)?.first
                    ?: VoiceUserSettings.PRESET_DASHSCOPE_QWEN_OMNI
                if (preset == VoiceUserSettings.PRESET_CASCADE_FREE) {
                    voiceConfigFeedbackText.text = "级联 0 元兜底为本地引擎，无需网络握手，随时可用"
                } else {
                    val endpoint = if (preset == VoiceUserSettings.PRESET_GEMINI_LIVE) {
                        cachedVoiceSettings.copy(
                            geminiWsUrl = geminiUrlEdit.text.toString().trim(),
                            geminiApiKey = geminiKeyEdit.text.toString().trim().ifEmpty { cachedVoiceSettings.geminiApiKey },
                        ).endpointConfigFor(VoiceEngineKind.GEMINI_LIVE)
                    } else {
                        cachedVoiceSettings.copy(
                            openAiPresetId = preset,
                            openAiWsUrl = openAiUrlEdit.text.toString().trim(),
                            openAiModel = openAiModelEdit.text.toString().trim(),
                            openAiApiKey = openAiKeyEdit.text.toString().trim().ifEmpty { cachedVoiceSettings.openAiApiKey },
                        ).endpointConfigFor(VoiceEngineKind.OPENAI_REALTIME_COMPAT)
                    }
                    if (!endpoint.hasApiKey) {
                        voiceConfigFeedbackText.text = "请先填写对应引擎的 API Key 再测试实时连接"
                    } else {
                        val (testUrl, testHeaders) = if (endpoint.engineKind == VoiceEngineKind.GEMINI_LIVE) {
                            endpoint.wsUrl to mapOf("x-goog-api-key" to endpoint.apiKey)
                        } else {
                            OpenAiRealtimeVoicePlugin.resolveRealtimeWsUrl(endpoint.wsUrl, endpoint.model) to
                                OpenAiRealtimeVoicePlugin.buildConnectionHeaders(endpoint)
                        }
                        voiceConfigFeedbackText.text = "正在测试 WSS 握手…"
                        runtime.runVoiceIo {
                            val probe = JdkWssWebSocketClient.probeHandshake(url = testUrl, headers = testHeaders)
                            mainHandler.post {
                                if (activity.isDestroyed) return@post
                                voiceConfigFeedbackText.text = if (probe.ok) {
                                    "WSS 握手成功 (HTTP 101) · ${probe.latencyMs} ms"
                                } else {
                                    val status = probe.httpStatus?.let { " (HTTP $it)" }.orEmpty()
                                    "WSS 握手失败$status · ${probe.detail}"
                                }
                            }
                        }
                    }
                }
            },
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = activity.dp(6) },
        )
        card.addView(actionRow)
        card.addView(activity.label("仅测试 WSS 握手与鉴权 (HTTP 101)", 12f))

        card.addView(settingsButton("清除语音 API 密钥", Role.DANGER_ACTION) {
            runtime.runIo {
                runCatching { runtime.voiceConfigStore.clearApiKeys() }
                val reloaded = runCatching { runtime.voiceConfigStore.load() }.getOrDefault(VoiceUserSettings())
                mainHandler.post {
                    if (activity.isDestroyed) return@post
                    cachedVoiceSettings = reloaded
                    openAiKeyEdit.text.clear()
                    geminiKeyEdit.text.clear()
                    openAiKeyEdit.hint = "百炼/OpenAI Key：未配置"
                    geminiKeyEdit.hint = "Gemini Key：未配置"
                    voiceConfigFeedbackText.text = "已清除所有实时语音 API 密钥"
                }
            }
        })
        card.addView(voiceConfigFeedbackText)
        card.addView(voiceSettingsSourceText)
        card.addView(voiceUsageSummaryText)

        refreshVoiceSettingsSource()
        runtime.runIo {
            val loaded = runCatching { runtime.voiceConfigStore.load() }.getOrDefault(VoiceUserSettings())
            mainHandler.post {
                if (activity.isDestroyed) return@post
                cachedVoiceSettings = loaded
                val prioIdx = priorityOptions.indexOfFirst { it.first == loaded.priorityOrder }.coerceAtLeast(0)
                prioritySpinner.setSelection(prioIdx)
                val presetIdx = presetOptions.indexOfFirst { it.first == loaded.openAiPresetId }.coerceAtLeast(0)
                appliedPresetPosition = presetIdx
                presetSpinner.setSelection(presetIdx)
                openAiUrlEdit.setText(loaded.openAiWsUrl)
                openAiModelEdit.setText(loaded.openAiModel)
                openAiKeyEdit.hint = "百炼/OpenAI Key：${VoiceSessionLedger.maskApiKey(loaded.openAiApiKey)}"
                geminiUrlEdit.setText(loaded.geminiWsUrl)
                geminiModelEdit.setText(loaded.geminiModel)
                geminiKeyEdit.hint = "Gemini Key：${VoiceSessionLedger.maskApiKey(loaded.geminiApiKey)}"
                silenceTimeoutEdit.setText(loaded.silenceTimeoutSeconds.toString())
                voiceConfigFeedbackText.text = "语音配置已加载（API Key 加密存储，绝不打印明文）"
                voiceUsageSummaryText.text = runtime.voiceLedger.formatCompactUsageReport()
            }
        }
        applyPalette(palette)
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addSettingsAdvancedFold("实时语音高级连接配置", card)
        }
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        voiceCallCard?.background = MarsDrawables.roundedRect(activity, next.surfaceElevated, next.borderSubtle, 6)
        if (::voiceStatusBadgeText.isInitialized) voiceStatusBadgeText.setTextColor(next.textPrimary)
        if (::voiceNoticeText.isInitialized) {
            voiceNoticeText.setTextColor(next.textSecondary)
            voiceNoticeText.background = MarsDrawables.roundedRect(activity, next.bgSurfaceAlt, next.borderSubtle, 4)
        }
        if (::voiceTranscriptText.isInitialized) {
            voiceTranscriptText.setTextColor(next.textPrimary)
            voiceTranscriptText.background = MarsDrawables.roundedRect(activity, next.surfaceInput, next.borderSubtle, 4)
        }
        if (::voiceConfigFeedbackText.isInitialized) voiceConfigFeedbackText.setTextColor(next.textSecondary)
        if (::voiceSettingsSourceText.isInitialized) voiceSettingsSourceText.setTextColor(next.textPrimary)
        if (::voiceUsageSummaryText.isInitialized) {
            voiceUsageSummaryText.setTextColor(next.textPrimary)
            voiceUsageSummaryText.background = MarsDrawables.roundedRect(activity, next.bgSurfaceAlt, next.borderSubtle, 4)
        }
        voiceSettingsCard?.background = MarsDrawables.roundedRect(activity, next.surfaceElevated, next.borderSubtle, 6)
        settingsEdits.forEach { edit ->
            edit.setTextColor(next.textPrimary)
            edit.setHintTextColor(next.textHint)
            edit.background = MarsLegacyPanelStyler.inputBackground(activity, next)
        }
        val dropdown = next.dropdownColors()
        settingsSpinners.forEach { spinner ->
            (spinner.adapter as? MarsThemedSpinnerAdapter<*>)?.applyPalette(next)
            spinner.backgroundTintList = ColorStateList.valueOf(dropdown.itemText)
            spinner.setPopupBackgroundDrawable(MarsLegacyPanelStyler.dropdownPopupBackground(activity, next))
        }
        styleVoiceButtons()
        settingsButtons.forEach { (button, role) -> styleActionButton(button, role) }
    }

    private fun settingsButton(title: String, role: Role, action: () -> Unit): Button =
        activity.button(title, action).apply {
            MarsLegacyPanelStyler.mark(this, role)
            settingsButtons += this to role
            styleActionButton(this, role)
        }

    private fun styleVoiceButtons() {
        if (::voiceCallToggleBtn.isInitialized) styleActionButton(voiceCallToggleBtn, Role.PRIMARY_ACTION)
        if (::voiceMuteBtn.isInitialized) styleActionButton(voiceMuteBtn, Role.SECONDARY_ACTION)
    }

    private fun styleActionButton(button: Button, role: Role) {
        val fill: Int
        val stroke: Int
        val ink: Int
        if (!button.isEnabled) {
            fill = palette.disabledFill
            stroke = palette.disabledBorder
            ink = palette.disabledText
        } else if (role == Role.DANGER_ACTION) {
            fill = palette.badgeContainer(MarsSemantic.DANGER)
            stroke = palette.accentDanger
            ink = palette.inkDanger
        } else if (role == Role.PRIMARY_ACTION) {
            fill = palette.primaryActionFill
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        } else {
            fill = palette.surfaceContainer
            stroke = palette.borderSubtle
            ink = palette.textPrimary
        }
        button.alpha = 1f
        button.backgroundTintList = null
        button.background = MarsLegacyPanelStyler.ripple(
            palette, MarsLegacyPanelStyler.rounded(activity, fill, stroke, 12),
        )
        button.setTextColor(ink)
    }

    fun showMicPermissionDenied() {
        if (::voiceNoticeText.isInitialized) {
            voiceNoticeText.visibility = View.VISIBLE
            voiceNoticeText.text = "未授予麦克风权限（RECORD_AUDIO），无法开启实时语音通话"
        }
    }
}
