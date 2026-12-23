package org.mobileagent.v2.app.ui.settings

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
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
import org.mobileagent.v2.app.rag.EmbeddingConfigResolver
import org.mobileagent.v2.app.rag.EmbeddingSettingsValidation
import org.mobileagent.v2.app.rag.EmbeddingSettingsValidator
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette

/**
 * Standalone BYOK embedding settings card mounted beside the model configuration group.
 * All disk reads/writes happen through the injected background/main dispatchers; the api key
 * input is always masked and is never written into hints, status copy or errors.
 */
internal class EmbeddingSettingsCard(
    context: Context,
    private val palette: MarsPalette,
    private val runBackground: (() -> Unit) -> Unit,
    private val postMain: (() -> Unit) -> Unit,
    private val isUiAlive: () -> Boolean,
    private val loadConfig: () -> EmbeddingConfig,
    private val saveConfig: (EmbeddingConfig) -> Boolean,
) : LinearLayout(context) {
    private var busy = false
    private var loadedTimeoutMs = EmbeddingConfig.DEFAULT_TIMEOUT_MS
    private var loadedMaxBatchSize = EmbeddingConfig.DEFAULT_MAX_BATCH_SIZE
    private var loadedPrimaryBaseUrl = ""
    private var loadedPrimaryHost = "未配置"
    private var hasStoredKey = false
    private var lastAutoUrlError: String? = null
    private lateinit var baseUrlLabel: TextView
    private lateinit var apiKeyLabel: TextView

    private val titleView = styledText("语义向量检索（BYOK）", 16f, Role.PRIMARY_TEXT).apply {
        typeface = Typeface.DEFAULT_BOLD
        isAccessibilityHeading = true
        setPadding(0, 0, 0, dp(6))
    }
    private val enabledSwitch = Switch(context).apply {
        text = "启用语义向量检索（BYOK /v1/embeddings）"
        textSize = 14f
        minHeight = dp(52)
        isChecked = false
        setTextColor(palette.textPrimary)
    }
    private val reuseSwitch = Switch(context).apply {
        text = "复用主文本模型接口与 API Key"
        textSize = 14f
        minHeight = dp(52)
        isChecked = false
        setTextColor(palette.textPrimary)
    }
    private val primaryHostText = styledText("", 12f, Role.HINT).apply {
        visibility = View.GONE
    }
    private val baseUrlInput = EditText(context)
    private val modelInput = EditText(context)
    private val apiKeyInput = EditText(context)
    private val progressText = styledText("", 12f, Role.HINT).apply {
        visibility = View.GONE
    }
    private val savedText = styledText("已保存", 13f, Role.SUCCESS_TEXT).apply {
        visibility = View.GONE
    }
    private val errorText = styledText("", 13f, Role.DANGER_TEXT).apply {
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
        accessibilityPaneTitle = "语义向量检索（BYOK）"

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

        addView(titleView, LayoutParams(-1, -2))
        addView(enabledSwitch, LayoutParams(-1, -2))
        addView(reuseSwitch, LayoutParams(-1, -2))
        addView(primaryHostText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        baseUrlLabel = addField("Base URL", baseUrlInput)
        addField("Model", modelInput)
        apiKeyLabel = addField("API Key", apiKeyInput)
        addView(
            styledText(
                "关闭或留空时自动降级本地 FTS5 关键词检索；远程地址须 HTTPS，本机 Ollama/LM Studio 可用 loopback HTTP。",
                12f,
                Role.HINT,
            ).apply { maxLines = 2 },
            LayoutParams(-1, -2).apply { topMargin = dp(8) },
        )
        addView(
            styledText("含隐私或本地锁定的记忆不会外发至云端。", 12f, Role.HINT).apply { maxLines = 2 },
            LayoutParams(-1, -2).apply { topMargin = dp(2) },
        )
        addView(progressText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(savedText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(errorText, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(saveButton, LayoutParams(-1, -2).apply { topMargin = dp(6) })
        addView(clearKeyButton, LayoutParams(-1, -2).apply { topMargin = dp(2) })

        reuseSwitch.setOnCheckedChangeListener { _, checked ->
            if (!busy) {
                applyReuseUi(checked)
                clearFieldErrors()
                clearError()
            }
        }
        baseUrlInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (reuseSwitch.isChecked) {
                    baseUrlInput.error = null
                    return
                }
                val urlError = EmbeddingSettingsValidator.baseUrlError(s?.toString().orEmpty())
                baseUrlInput.error = urlError
                if (urlError != null) {
                    lastAutoUrlError = urlError
                    showError(urlError)
                } else if (lastAutoUrlError != null && errorText.text?.toString() == lastAutoUrlError) {
                    lastAutoUrlError = null
                    clearError()
                }
            }
        })

        MarsLegacyPanelStyler.apply(this, palette)
        background = MarsDrawables.roundedRect(context, palette.bgSurface, palette.borderSubtle, 16)
        elevation = dp(1).toFloat()
        loadConfiguration()
    }

    private fun loadConfiguration() {
        setBusy(true, "正在读取配置…")
        val launched = runCatching {
            runBackground {
                val result = runCatching { loadConfig() }
                postMain {
                    if (!isUiAlive()) return@postMain
                    setBusy(false, null)
                    result.onSuccess { config ->
                        loadedTimeoutMs = config.effectiveTimeoutMs
                        loadedMaxBatchSize = config.effectiveMaxBatchSize
                        loadedPrimaryBaseUrl = config.primaryBaseUrl
                        loadedPrimaryHost = config.primaryBaseUrlHost.ifBlank {
                            EmbeddingConfigResolver.primaryHostLabel(config.primaryBaseUrl)
                        }
                        hasStoredKey = config.apiKey.isNotBlank()
                        enabledSwitch.isChecked = config.enabled
                        reuseSwitch.isChecked = config.reusePrimaryAuth
                        baseUrlInput.setText(config.baseUrl)
                        modelInput.setText(config.model)
                        apiKeyInput.text.clear()
                        apiKeyInput.hint = if (hasStoredKey) KEY_STORED_HINT else KEY_EMPTY_HINT
                        applyReuseUi(config.reusePrimaryAuth)
                        savedText.visibility = View.GONE
                        clearError()
                        clearFieldErrors()
                    }.onFailure {
                        showError(LOAD_FAILED_MESSAGE)
                    }
                }
            }
        }
        if (launched.isFailure) {
            setBusy(false, null)
            showError(LOAD_FAILED_MESSAGE)
        }
    }

    private fun submit() {
        if (busy) return
        val enabled = enabledSwitch.isChecked
        val reusePrimaryAuth = reuseSwitch.isChecked
        val baseUrl = baseUrlInput.text?.toString().orEmpty().trim()
        val model = modelInput.text?.toString().orEmpty().trim()
        val apiKey = apiKeyInput.text?.toString().orEmpty().trim()
        val validation = EmbeddingSettingsValidator.validate(
            enabled = enabled,
            baseUrl = baseUrl,
            model = model,
            apiKey = apiKey,
            reusePrimaryAuth = reusePrimaryAuth,
            primaryBaseUrl = loadedPrimaryBaseUrl,
        )
        applyFieldErrors(validation)
        if (!validation.isValid) {
            showError(validation.firstError ?: "请检查 Embedding 配置")
            return
        }
        lastAutoUrlError = null
        clearError()
        clearFieldErrors()
        setBusy(true, "正在保存…")
        val launched = runCatching {
            runBackground {
                val result = runCatching {
                    saveConfig(
                        EmbeddingConfig(
                            enabled = enabled,
                            baseUrl = baseUrl,
                            model = model,
                            apiKey = apiKey,
                            timeoutMs = loadedTimeoutMs,
                            maxBatchSize = loadedMaxBatchSize,
                            reusePrimaryAuth = reusePrimaryAuth,
                        ),
                    )
                }
                postMain {
                    if (!isUiAlive()) return@postMain
                    setBusy(false, null)
                    result.onSuccess { savedKeyPresent ->
                        hasStoredKey = savedKeyPresent
                        apiKeyInput.text.clear()
                        apiKeyInput.hint = if (hasStoredKey) KEY_STORED_HINT else KEY_EMPTY_HINT
                        applyReuseUi(reuseSwitch.isChecked)
                        savedText.text = SAVED_TEXT
                        savedText.visibility = View.VISIBLE
                        clearError()
                        clearFieldErrors()
                    }.onFailure {
                        showError(SAVE_FAILED_MESSAGE)
                    }
                }
            }
        }
        if (launched.isFailure) {
            setBusy(false, null)
            showError(SAVE_FAILED_MESSAGE)
        }
    }

    private fun clearStoredKey() {
        if (busy || reuseSwitch.isChecked) return
        val clearConfig = EmbeddingConfig(
            enabled = enabledSwitch.isChecked,
            baseUrl = baseUrlInput.text?.toString().orEmpty().trim(),
            model = modelInput.text?.toString().orEmpty().trim(),
            apiKey = "",
            timeoutMs = loadedTimeoutMs,
            maxBatchSize = loadedMaxBatchSize,
            reusePrimaryAuth = false,
        ).apply { clearStoredApiKey = true }
        clearError()
        setBusy(true, "正在清空已存 Key…")
        val launched = runCatching {
            runBackground {
                val result = runCatching { saveConfig(clearConfig) }
                postMain {
                    if (!isUiAlive()) return@postMain
                    setBusy(false, null)
                    result.onSuccess { savedKeyPresent ->
                        hasStoredKey = savedKeyPresent
                        apiKeyInput.text.clear()
                        apiKeyInput.hint = if (hasStoredKey) KEY_STORED_HINT else KEY_EMPTY_HINT
                        applyReuseUi(reuseSwitch.isChecked)
                        savedText.text = CLEARED_TEXT
                        savedText.visibility = View.VISIBLE
                        clearError()
                        clearFieldErrors()
                    }.onFailure {
                        showError(CLEAR_KEY_FAILED_MESSAGE)
                    }
                }
            }
        }
        if (launched.isFailure) {
            setBusy(false, null)
            showError(CLEAR_KEY_FAILED_MESSAGE)
        }
    }

    private fun applyReuseUi(reuse: Boolean) {
        val hidden = if (reuse) View.GONE else View.VISIBLE
        baseUrlLabel.visibility = hidden
        baseUrlInput.visibility = hidden
        apiKeyLabel.visibility = hidden
        apiKeyInput.visibility = hidden
        primaryHostText.visibility = if (reuse) View.VISIBLE else View.GONE
        primaryHostText.text = "主模型：${loadedPrimaryHost.ifBlank { "未配置" }}（复用接口与 API Key，密钥不在此展示）"
        baseUrlInput.isEnabled = !busy && !reuse
        apiKeyInput.isEnabled = !busy && !reuse
        clearKeyButton.visibility = if (reuse) View.GONE else View.VISIBLE
        clearKeyButton.isEnabled = !busy && !reuse && hasStoredKey
        clearKeyButton.alpha = if (!busy && hasStoredKey) 1f else 0.55f
    }

    private fun setBusy(next: Boolean, progress: String?) {
        busy = next
        enabledSwitch.isEnabled = !next
        reuseSwitch.isEnabled = !next
        modelInput.isEnabled = !next
        baseUrlInput.isEnabled = !next && !reuseSwitch.isChecked
        apiKeyInput.isEnabled = !next && !reuseSwitch.isChecked
        clearKeyButton.isEnabled = !next && !reuseSwitch.isChecked && hasStoredKey
        clearKeyButton.alpha = if (!next && !reuseSwitch.isChecked && hasStoredKey) 1f else 0.55f
        saveButton.isEnabled = !next
        saveButton.alpha = if (next) 0.55f else 1f
        progressText.text = progress.orEmpty()
        progressText.visibility = if (progress.isNullOrBlank()) View.GONE else View.VISIBLE
        if (next) savedText.visibility = View.GONE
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

    private fun showError(message: String) {
        errorText.text = message
        errorText.visibility = View.VISIBLE
    }

    private fun clearError() {
        lastAutoUrlError = null
        errorText.text = ""
        errorText.visibility = View.GONE
    }

    private fun setupInput(input: EditText, type: Int, hintText: String): EditText = input.apply {
        id = View.generateViewId()
        inputType = type
        setSingleLine(true)
        textSize = 15f
        hint = hintText
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textHint)
    }

    private fun addField(label: String, input: EditText): TextView {
        val fieldLabel = styledText(label, 13f, Role.SECONDARY_TEXT).apply {
            labelFor = input.id
            setPadding(0, dp(6), 0, 0)
        }
        addView(fieldLabel, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        addView(input, LayoutParams(-1, -2).apply { topMargin = dp(4) })
        return fieldLabel
    }

    private fun styledText(label: String, sizeSp: Float, role: Role): TextView = TextView(context).apply {
        text = label
        textSize = sizeSp
        setTextColor(palette.textPrimary)
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun action(label: String, role: Role, click: () -> Unit): TextView = styledText(label, 14f, role).apply {
        gravity = Gravity.CENTER
        minHeight = dp(52)
        setPaddingRelative(dp(12), dp(6), dp(12), dp(6))
        setOnClickListener { click() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    private companion object {
        const val KEY_STORED_HINT = "已配置，留空保持不变"
        const val KEY_EMPTY_HINT = "输入 Embedding API Key"
        const val SAVED_TEXT = "已保存"
        const val CLEARED_TEXT = "已清空已存 Key"
        const val LOAD_FAILED_MESSAGE = "无法读取 Embedding 配置，请稍后重试"
        const val SAVE_FAILED_MESSAGE = "保存失败，请检查 Embedding 配置"
        const val CLEAR_KEY_FAILED_MESSAGE = "清空已存 Key 失败，请稍后重试"
    }
}
