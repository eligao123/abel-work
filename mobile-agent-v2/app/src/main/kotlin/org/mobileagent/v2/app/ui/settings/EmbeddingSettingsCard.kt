package org.mobileagent.v2.app.ui.settings

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import org.mobileagent.v2.app.rag.EmbeddingConfig
import org.mobileagent.v2.app.rag.EmbeddingLocalModelStatus
import org.mobileagent.v2.app.rag.EmbeddingProviderMode
import org.mobileagent.v2.app.rag.EmbeddingProviderResolver
import org.mobileagent.v2.app.rag.EmbeddingSettingsCopy
import org.mobileagent.v2.app.rag.EmbeddingSettingsUiState
import org.mobileagent.v2.app.rag.EmbeddingSettingsValidation
import org.mobileagent.v2.app.rag.EmbeddingSettingsValidator
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables

/**
 * Three-state embedding settings card (DISABLED / LOCAL_OFFLINE / REMOTE_BYOK) mounted beside the
 * model configuration group. All disk reads/writes happen through injected background/main
 * dispatchers; the API key input is always masked and is never written into hints, status copy,
 * error messages or state.toString().
 */
internal class EmbeddingSettingsCard(
    context: Context,
    private val palette: MarsPalette,
    private val runBackground: (() -> Unit) -> Unit,
    private val postMain: (() -> Unit) -> Unit,
    private val isUiAlive: () -> Boolean,
    private val loadConfig: () -> EmbeddingConfig,
    private val saveConfig: (EmbeddingConfig) -> Boolean,
    private val loadLocalModelStatus: () -> EmbeddingLocalModelStatus = { EmbeddingLocalModelStatus() },
    private val removeLocalModel: () -> Boolean = { false },
) : LinearLayout(context) {
    private val matteSpec = MarsMatteSurfacePolicy.resolve(palette)
    private var state = EmbeddingSettingsUiState()
    private var syncingViews = false
    private var loadedTimeoutMs = EmbeddingConfig.DEFAULT_TIMEOUT_MS
    private var loadedMaxBatchSize = EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE
    private var localStatusRequestId = 0
    private lateinit var baseUrlLabel: TextView
    private lateinit var apiKeyLabel: TextView

    private val titleView = styledText(EmbeddingSettingsCopy.TITLE, 16f, Role.PRIMARY_TEXT).apply {
        typeface = Typeface.DEFAULT_BOLD
        isAccessibilityHeading = true
        isSingleLine = true
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(0, 0, 0, dp(6))
    }
    private val disabledOption = buildModeRow(EmbeddingProviderMode.DISABLED)
    private val localOption = buildModeRow(EmbeddingProviderMode.LOCAL_OFFLINE)
    private val remoteOption = buildModeRow(EmbeddingProviderMode.REMOTE_BYOK)
    private val modeEntries = listOf(
        EmbeddingProviderMode.DISABLED to disabledOption,
        EmbeddingProviderMode.LOCAL_OFFLINE to localOption,
        EmbeddingProviderMode.REMOTE_BYOK to remoteOption,
    )

    private val disabledNoticeText = styledText(
        EmbeddingSettingsCopy.DISABLED_NOTICE,
        13f,
        Role.SECONDARY_TEXT,
    ).apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }

    private val localSection = LinearLayout(context).apply { orientation = VERTICAL }
    private val localStatusText = styledText("", 14f, Role.PRIMARY_TEXT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = MarsType.TABULAR_NUMS
    }
    private val localSizeText = styledText("", 12f, Role.SECONDARY_TEXT).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = MarsType.TABULAR_NUMS
    }
    private val localMissingText = styledText(EmbeddingSettingsCopy.LOCAL_FALLBACK_GUARD, 12f, Role.HINT).apply {
        maxLines = 3
        ellipsize = TextUtils.TruncateAt.END
    }
    private val localInstallHintText = styledText(EmbeddingSettingsCopy.LOCAL_INSTALL_HINT, 12f, Role.HINT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val localChecksumText = styledText(EmbeddingSettingsCopy.LOCAL_CHECKSUM_DISABLED, 12f, Role.HINT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val localErrorText = styledText("", 12f, Role.DANGER_TEXT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val removeModelButton = action("移除模型", Role.DANGER_ACTION) { confirmRemoveLocalModel() }.apply {
        contentDescription = "移除端侧 Embedding 模型"
    }

    private val byokSection = LinearLayout(context).apply { orientation = VERTICAL }
    private val reuseSwitch = Switch(context).apply {
        text = "复用主文本模型接口与 API Key"
        textSize = 14f
        minHeight = dp(52)
        isChecked = false
        setTextColor(palette.textPrimary)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(palette.accentPrimary, palette.textHint))
        trackTintList = ColorStateList(states, intArrayOf(palette.accentPrimary, palette.borderSubtle))
    }
    private val primaryHostText = styledText("", 12f, Role.HINT).apply {
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    private val baseUrlInput = EditText(context)
    private val modelInput = EditText(context)
    private val apiKeyInput = EditText(context)
    private val byokHintText = styledText(EmbeddingSettingsCopy.BYOK_HINT, 12f, Role.HINT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }
    private val privacyNoticeText = styledText(EmbeddingSettingsCopy.PRIVACY_NOTICE, 12f, Role.HINT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
    }

    private val progressText = styledText("", 12f, Role.HINT).apply {
        visibility = View.GONE
    }
    private val savedText = styledText("", 13f, Role.SUCCESS_TEXT).apply {
        visibility = View.GONE
    }
    private val errorText = styledText("", 13f, Role.DANGER_TEXT).apply {
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        visibility = View.GONE
    }
    private val clearKeyButton = action("清空已存 Key", Role.SECONDARY_ACTION) { clearStoredKey() }.apply {
        contentDescription = "清空已存储的 Embedding API Key"
        visibility = View.GONE
    }
    private val saveButton = action("保存", Role.PRIMARY_ACTION) { submit() }.apply {
        contentDescription = "保存 Embedding 配置"
    }

    init {
        orientation = VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(14))
        accessibilityPaneTitle = EmbeddingSettingsCopy.TITLE
        background = matteBackground(matteSpec.surfaceColor, matteSpec.borderColor, 16, matteSpec.strokeWidthDp)
        elevation = matteSpec.elevationDp * resources.displayMetrics.density

        setupInput(
            baseUrlInput,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            "https://api.openai.com/v1 或 http://127.0.0.1:11434/v1",
        )
        setupInput(
            modelInput,
            InputType.TYPE_CLASS_TEXT,
            "例如 text-embedding-3-small",
        )
        setupInput(
            apiKeyInput,
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            "输入 Embedding API Key",
        ).apply {
            transformationMethod = PasswordTransformationMethod.getInstance()
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
        }
        saveButton.isSaveEnabled = false
        clearKeyButton.isSaveEnabled = false

        localSection.background = matteBackground(palette.bgSurfaceAlt, palette.borderSubtle, 12)
        localSection.setPadding(dp(12), dp(10), dp(12), dp(10))
        localSection.addView(
            styledText(
                "端侧离线模型（${EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID}）",
                13f,
                Role.SECONDARY_TEXT,
            ).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
            LayoutParams(-1, -2),
        )
        localSection.addView(localStatusText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        localSection.addView(localSizeText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        localSection.addView(localMissingText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        localSection.addView(localInstallHintText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        localSection.addView(localChecksumText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        localSection.addView(localErrorText, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        localSection.addView(removeModelButton, LayoutParams(-1, -2).apply { topMargin = dp(6) })

        byokSection.addView(reuseSwitch, LayoutParams(-1, -2))
        byokSection.addView(primaryHostText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        baseUrlLabel = addField(byokSection, "Base URL", baseUrlInput)
        addField(byokSection, "Model", modelInput)
        apiKeyLabel = addField(byokSection, "API Key", apiKeyInput)
        byokSection.addView(byokHintText, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        byokSection.addView(privacyNoticeText, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        addView(titleView, LayoutParams(-1, -2))
        addView(disabledOption, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        addView(localOption, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(remoteOption, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(disabledNoticeText, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(localSection, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(byokSection, LayoutParams(-1, -2).apply { topMargin = dp(8) })
        addView(progressText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(savedText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(errorText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(saveButton, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(clearKeyButton, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        reuseSwitch.setOnCheckedChangeListener { _, checked ->
            if (!syncingViews && !state.isBusy) {
                state = state.copy(reusePrimaryAuth = checked, errorMessage = null, savedNotice = null)
                baseUrlInput.error = null
                apiKeyInput.error = null
                modelInput.error = null
                renderControls()
            }
        }
        baseUrlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingViews) return
                val value = s?.toString().orEmpty()
                val urlError = if (state.mode == EmbeddingProviderMode.REMOTE_BYOK && !state.reusePrimaryAuth) {
                    EmbeddingSettingsValidator.baseUrlError(value)
                } else {
                    null
                }
                baseUrlInput.error = urlError
                state = state.copy(
                    baseUrl = value,
                    savedNotice = null,
                    errorMessage = urlError,
                )
                renderControls()
            }
        })
        modelInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingViews) return
                modelInput.error = null
                state = state.copy(
                    model = s?.toString().orEmpty(),
                    savedNotice = null,
                    errorMessage = null,
                )
                renderControls()
            }
        })
        apiKeyInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (syncingViews) return
                apiKeyInput.error = null
                state = state.copy(
                    apiKeyInput = s?.toString().orEmpty(),
                    savedNotice = null,
                    errorMessage = null,
                )
                renderControls()
            }
        })

        renderControls()
        loadConfiguration()
    }

    private fun loadConfiguration() {
        state = state.copy(
            isLoading = true,
            isSaving = false,
            progressMessage = EmbeddingSettingsCopy.LOADING_CONFIG,
            errorMessage = null,
            loadError = null,
            savedNotice = null,
        )
        renderControls()
        val launched = runCatching {
            runBackground {
                val result = runCatching { loadConfig() }
                postMain {
                    if (!isUiAlive()) return@postMain
                    result.onSuccess { config ->
                        loadedTimeoutMs = config.effectiveTimeoutMs
                        loadedMaxBatchSize = config.effectiveMaxBatchSize
                        val loaded = EmbeddingSettingsUiState().withLoadedConfig(config)
                        state = loaded
                        clearFieldErrors()
                        syncingViews = true
                        try {
                            baseUrlInput.setText(config.baseUrl)
                            modelInput.setText(config.model)
                            apiKeyInput.text.clear()
                        } finally {
                            syncingViews = false
                        }
                        renderControls()
                        if (loaded.mode == EmbeddingProviderMode.LOCAL_OFFLINE) {
                            refreshLocalModelStatus()
                        }
                    }.onFailure {
                        state = state.copy(
                            isLoading = false,
                            isSaving = false,
                            progressMessage = null,
                            loadError = EmbeddingSettingsCopy.LOAD_FAILED,
                        )
                        renderControls()
                    }
                }
            }
        }
        if (launched.isFailure) {
            state = state.copy(
                isLoading = false,
                isSaving = false,
                progressMessage = null,
                loadError = EmbeddingSettingsCopy.LOAD_FAILED,
            )
            renderControls()
        }
    }

    private fun selectMode(nextMode: EmbeddingProviderMode) {
        if (state.isBusy || state.mode == nextMode) return
        state = state.withSelectedMode(nextMode)
        clearFieldErrors()
        renderControls()
        if (nextMode == EmbeddingProviderMode.LOCAL_OFFLINE) {
            refreshLocalModelStatus()
        }
    }

    private fun refreshLocalModelStatus() {
        val requestId = ++localStatusRequestId
        state = state.copy(localModel = state.localModel.copy(loading = true, errorMessage = null))
        renderControls()
        val launched = runCatching {
            runBackground {
                val result = runCatching { loadLocalModelStatus() }
                postMain {
                    if (!isUiAlive() || requestId != localStatusRequestId) return@postMain
                    val next = result.getOrElse {
                        EmbeddingLocalModelStatus(
                            modelId = EmbeddingProviderResolver.LOCAL_EMBEDDING_MODEL_ID,
                            loading = false,
                            errorMessage = EmbeddingSettingsCopy.LOCAL_LOAD_FAILED,
                        )
                    }.copy(loading = false)
                    state = state.copy(localModel = next)
                    renderControls()
                }
            }
        }
        if (launched.isFailure) {
            state = state.copy(
                localModel = state.localModel.copy(
                    loading = false,
                    errorMessage = EmbeddingSettingsCopy.LOCAL_LOAD_FAILED,
                ),
            )
            renderControls()
        }
    }

    private fun submit() {
        if (state.isBusy) return
        val current = state.copy(
            baseUrl = baseUrlInput.text?.toString().orEmpty().trim(),
            model = modelInput.text?.toString().orEmpty().trim(),
            apiKeyInput = apiKeyInput.text?.toString().orEmpty().trim(),
            savedNotice = null,
        )
        state = current
        val validation = current.validation
        applyFieldErrors(validation)
        if (!validation.isValid) {
            state = current.copy(errorMessage = validation.firstError ?: "请检查 Embedding 配置")
            renderControls()
            return
        }
        clearFieldErrors()
        val configToSave = current.toEmbeddingConfig(loadedTimeoutMs, loadedMaxBatchSize)
        state = current.copy(
            isLoading = false,
            isSaving = true,
            progressMessage = EmbeddingSettingsCopy.SAVING_CONFIG,
            errorMessage = null,
            savedNotice = null,
        )
        renderControls()
        val launched = runCatching {
            runBackground {
                val result = runCatching { saveConfig(configToSave) }
                postMain {
                    if (!isUiAlive()) return@postMain
                    result.onSuccess { savedKeyPresent ->
                        state = state.withSaved(savedKeyPresent, EmbeddingSettingsCopy.SAVED)
                        syncingViews = true
                        try {
                            apiKeyInput.text.clear()
                        } finally {
                            syncingViews = false
                        }
                        renderControls()
                    }.onFailure {
                        state = state.copy(
                            isSaving = false,
                            progressMessage = null,
                            errorMessage = state.sanitizeMessage(EmbeddingSettingsCopy.SAVE_FAILED),
                        )
                        renderControls()
                    }
                }
            }
        }
        if (launched.isFailure) {
            state = state.copy(
                isSaving = false,
                progressMessage = null,
                errorMessage = state.sanitizeMessage(EmbeddingSettingsCopy.SAVE_FAILED),
            )
            renderControls()
        }
    }

    private fun clearStoredKey() {
        if (state.isBusy || state.mode != EmbeddingProviderMode.REMOTE_BYOK || state.reusePrimaryAuth) return
        val current = state.copy(
            baseUrl = baseUrlInput.text?.toString().orEmpty().trim(),
            model = modelInput.text?.toString().orEmpty().trim(),
            apiKeyInput = "",
            savedNotice = null,
        )
        val clearConfig = current.toEmbeddingConfig(loadedTimeoutMs, loadedMaxBatchSize).copy(apiKey = "").apply {
            clearStoredApiKey = true
        }
        state = current.copy(
            isSaving = true,
            progressMessage = "正在清空已存 Key…",
            errorMessage = null,
            savedNotice = null,
        )
        renderControls()
        val launched = runCatching {
            runBackground {
                val result = runCatching { saveConfig(clearConfig) }
                postMain {
                    if (!isUiAlive()) return@postMain
                    result.onSuccess { savedKeyPresent ->
                        state = state.withSaved(savedKeyPresent, EmbeddingSettingsCopy.CLEARED_KEY)
                        syncingViews = true
                        try {
                            apiKeyInput.text.clear()
                        } finally {
                            syncingViews = false
                        }
                        renderControls()
                    }.onFailure {
                        state = state.copy(
                            isSaving = false,
                            progressMessage = null,
                            errorMessage = state.sanitizeMessage(EmbeddingSettingsCopy.CLEAR_KEY_FAILED),
                        )
                        renderControls()
                    }
                }
            }
        }
        if (launched.isFailure) {
            state = state.copy(
                isSaving = false,
                progressMessage = null,
                errorMessage = state.sanitizeMessage(EmbeddingSettingsCopy.CLEAR_KEY_FAILED),
            )
            renderControls()
        }
    }

    private fun confirmRemoveLocalModel() {
        if (state.isBusy || !state.localModel.canRemove) return
        val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette)
        builder.setTitle("移除端侧向量模型")
            .setMessage("移除后语义检索将自动降级本地 FTS5，绝不回退云端 BYOK。")
            .setPositiveButton("移除") { _, _ -> removeLocalModelNow() }
            .setNegativeButton("取消", null)
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun removeLocalModelNow() {
        if (state.isBusy) return
        state = state.copy(
            isSaving = true,
            progressMessage = EmbeddingSettingsCopy.REMOVING_LOCAL_MODEL,
            errorMessage = null,
            savedNotice = null,
        )
        renderControls()
        val launched = runCatching {
            runBackground {
                val result = runCatching { removeLocalModel() }
                postMain {
                    if (!isUiAlive()) return@postMain
                    result.onSuccess { removed ->
                        if (removed) {
                            state = state.copy(
                                isSaving = false,
                                progressMessage = null,
                                savedNotice = EmbeddingSettingsCopy.REMOVED_LOCAL_MODEL,
                                errorMessage = null,
                            )
                            renderControls()
                            refreshLocalModelStatus()
                        } else {
                            state = state.copy(
                                isSaving = false,
                                progressMessage = null,
                                errorMessage = EmbeddingSettingsCopy.REMOVE_LOCAL_FAILED,
                            )
                            renderControls()
                        }
                    }.onFailure {
                        state = state.copy(
                            isSaving = false,
                            progressMessage = null,
                            errorMessage = EmbeddingSettingsCopy.REMOVE_LOCAL_FAILED,
                        )
                        renderControls()
                    }
                }
            }
        }
        if (launched.isFailure) {
            state = state.copy(
                isSaving = false,
                progressMessage = null,
                errorMessage = EmbeddingSettingsCopy.REMOVE_LOCAL_FAILED,
            )
            renderControls()
        }
    }

    private fun renderControls() {
        val snapshot = state
        val busy = snapshot.isBusy
        renderModeRows(snapshot, busy)

        disabledNoticeText.visibility = if (snapshot.showDisabledNotice) View.VISIBLE else View.GONE
        disabledNoticeText.text = EmbeddingSettingsCopy.DISABLED_NOTICE

        localSection.visibility = if (snapshot.showLocalSection) View.VISIBLE else View.GONE
        if (snapshot.showLocalSection) renderLocalModel(snapshot.localModel, busy)

        byokSection.visibility = if (snapshot.showByokForm) View.VISIBLE else View.GONE
        renderByokForm(snapshot)

        val progress = snapshot.progressText
        progressText.text = progress.orEmpty()
        progressText.visibility = if (progress.isNullOrBlank()) View.GONE else View.VISIBLE

        val saved = snapshot.savedNotice
        savedText.text = saved.orEmpty()
        savedText.visibility = if (saved.isNullOrBlank()) View.GONE else View.VISIBLE

        val error = snapshot.errorDisplay
        errorText.text = error.orEmpty()
        errorText.visibility = if (error.isNullOrBlank()) View.GONE else View.VISIBLE

        saveButton.isEnabled = !busy
        saveButton.alpha = if (!busy) 1f else 0.55f

        clearKeyButton.visibility = if (snapshot.clearKeyVisible) View.VISIBLE else View.GONE
        clearKeyButton.isEnabled = snapshot.canClearStoredKey
        clearKeyButton.alpha = if (snapshot.canClearStoredKey) 1f else 0.55f
    }

    private fun renderModeRows(snapshot: EmbeddingSettingsUiState, busy: Boolean) {
        for ((mode, row) in modeEntries) {
            val selected = snapshot.mode == mode
            row.isSelected = selected
            row.isEnabled = !busy
            row.alpha = if (busy) 0.6f else 1f
            row.background = matteBackground(
                fill = if (selected) palette.bgSurfaceAlt else palette.surfaceInput,
                stroke = if (selected) palette.accentPrimary else palette.borderSubtle,
                radiusDp = 12,
            )
            val stateCopy = if (selected) "，已选中" else "，未选中"
            row.contentDescription = "${EmbeddingSettingsCopy.modeTitle(mode)}：${EmbeddingSettingsCopy.modeSubtitle(mode)}$stateCopy"
        }
    }

    private fun renderLocalModel(model: EmbeddingLocalModelStatus, busy: Boolean) {
        val hasError = model.detailErrorLine != null
        val ready = model.installed && !model.loading && !hasError
        localStatusText.text = model.statusTitle
        localStatusText.setTextColor(
            when {
                model.loading -> palette.textSecondary
                hasError -> palette.inkDanger
                ready -> palette.inkSuccess
                else -> palette.textPrimary
            },
        )
        localStatusText.typeface = if (ready) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

        val sizeLine = model.sizeLine
        localSizeText.text = sizeLine.orEmpty()
        localSizeText.visibility = if (sizeLine != null) View.VISIBLE else View.GONE

        val missingLine = model.missingLine
        localMissingText.text = missingLine.orEmpty()
        localMissingText.visibility = if (missingLine != null) View.VISIBLE else View.GONE

        val installHint = model.installHint
        localInstallHintText.text = installHint.orEmpty()
        localInstallHintText.visibility =
            if (!model.loading && installHint != null) View.VISIBLE else View.GONE

        val checksumLine = model.checksumDisabledLine
        localChecksumText.text = checksumLine.orEmpty()
        localChecksumText.visibility = if (checksumLine != null) View.VISIBLE else View.GONE

        val detailError = model.detailErrorLine
        localErrorText.text = detailError.orEmpty()
        localErrorText.visibility = if (detailError != null) View.VISIBLE else View.GONE

        removeModelButton.visibility = if (model.installed) View.VISIBLE else View.GONE
        val canRemove = model.canRemove && !busy
        removeModelButton.isEnabled = canRemove
        removeModelButton.alpha = if (canRemove) 1f else 0.55f
    }

    private fun renderByokForm(snapshot: EmbeddingSettingsUiState) {
        syncingViews = true
        try {
            if (reuseSwitch.isChecked != snapshot.reusePrimaryAuth) {
                reuseSwitch.isChecked = snapshot.reusePrimaryAuth
            }
        } finally {
            syncingViews = false
        }
        reuseSwitch.isEnabled = snapshot.reuseEnabled
        reuseSwitch.alpha = if (snapshot.reuseEnabled) 1f else 0.55f
        primaryHostText.text = snapshot.primaryHostDisplay
        primaryHostText.visibility = if (snapshot.reusePrimaryAuth) View.VISIBLE else View.GONE

        val customVisibility = if (snapshot.reusePrimaryAuth) View.GONE else View.VISIBLE
        baseUrlLabel.visibility = customVisibility
        baseUrlInput.visibility = customVisibility
        apiKeyLabel.visibility = customVisibility
        apiKeyInput.visibility = customVisibility

        modelInput.isEnabled = snapshot.modelEnabled
        modelInput.alpha = if (snapshot.modelEnabled) 1f else 0.55f
        baseUrlInput.isEnabled = snapshot.baseUrlEnabled
        baseUrlInput.alpha = if (snapshot.baseUrlEnabled) 1f else 0.55f
        apiKeyInput.isEnabled = snapshot.apiKeyEnabled
        apiKeyInput.alpha = if (snapshot.apiKeyEnabled) 1f else 0.55f
        apiKeyInput.hint = snapshot.keyHint
    }

    private fun applyFieldErrors(validation: EmbeddingSettingsValidation) {
        baseUrlInput.error = validation.baseUrlError
        modelInput.error = validation.modelError
        apiKeyInput.error = validation.apiKeyError
    }

    private fun clearFieldErrors() {
        baseUrlInput.error = null
        modelInput.error = null
        apiKeyInput.error = null
    }

    private fun setupInput(input: EditText, type: Int, hintText: String): EditText = input.apply {
        id = View.generateViewId()
        inputType = type
        setSingleLine(true)
        maxLines = 1
        setHorizontallyScrolling(true)
        textSize = 15f
        hint = hintText
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textHint)
        background = MarsLegacyPanelStyler.inputBackground(context, palette)
        setPaddingRelative(dp(12), dp(10), dp(12), dp(10))
        minimumHeight = dp(52)
    }

    private fun addField(parent: LinearLayout, label: String, input: EditText): TextView {
        val fieldLabel = styledText(label, 13f, Role.SECONDARY_TEXT).apply {
            labelFor = input.id
            isSingleLine = true
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }
        parent.addView(fieldLabel, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        parent.addView(input, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        return fieldLabel
    }

    private fun buildModeRow(mode: EmbeddingProviderMode): LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(56)
        setPaddingRelative(dp(14), dp(10), dp(14), dp(10))
        isClickable = true
        isFocusable = true
        val rowTitle = TextView(context).apply {
            text = EmbeddingSettingsCopy.modeTitle(mode)
            textSize = 14f
            setTextColor(palette.textPrimary)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val rowSubtitle = TextView(context).apply {
            text = EmbeddingSettingsCopy.modeSubtitle(mode)
            textSize = 12f
            setTextColor(palette.textSecondary)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        addView(rowTitle, LayoutParams(-1, -2))
        addView(rowSubtitle, LayoutParams(-1, -2).apply { topMargin = dp(2) })
        setOnClickListener { selectMode(mode) }
    }

    private fun styledText(label: String, sizeSp: Float, role: Role): TextView = TextView(context).apply {
        text = label
        textSize = sizeSp
        setTextColor(colorFor(role))
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun colorFor(role: Role): Int = when (role) {
        Role.SECONDARY_TEXT -> palette.textSecondary
        Role.HINT -> palette.textHint
        Role.SUCCESS_TEXT -> palette.inkSuccess
        Role.DANGER_TEXT -> palette.inkDanger
        else -> palette.textPrimary
    }

    private fun action(label: String, role: Role, click: () -> Unit): TextView {
        val fill = when (role) {
            Role.PRIMARY_ACTION -> palette.primaryActionFill
            Role.DANGER_ACTION -> palette.badgeContainer(MarsSemantic.DANGER)
            else -> palette.surfaceContainer
        }
        val stroke = if (role == Role.DANGER_ACTION) palette.accentDanger else palette.borderSubtle
        val ink = if (role == Role.DANGER_ACTION) palette.inkDanger else palette.textPrimary
        return TextView(context).apply {
            text = label
            textSize = 14f
            gravity = Gravity.CENTER
            minHeight = dp(52)
            setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
            setTextColor(ink)
            if (role == Role.PRIMARY_ACTION || role == Role.DANGER_ACTION) {
                setTypeface(typeface, Typeface.BOLD)
            }
            background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.roundedRect(context, fill, stroke, 12),
            )
            isClickable = true
            isFocusable = true
            setOnClickListener { click() }
        }
    }

    private fun matteBackground(
        fill: Int,
        stroke: Int,
        radiusDp: Int,
        strokeWidthDp: Float = matteSpec.strokeWidthDp,
    ) = MarsDrawables.roundedRect(context, fill, stroke, radiusDp).apply {
        setStroke((strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
