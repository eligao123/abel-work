package org.mobileagent.v2.app

import android.graphics.Typeface
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mobileagent.v2.app.model.ModelSlot
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.ButtonState
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.widget.SpringStateButton
import org.mobileagent.v2.app.ui.widget.pressFeedback

internal fun buildQuickModelChoices(
    current: String,
    defaultModel: String,
    discoveredIds: List<String>,
): List<String> = (listOf(current.trim(), defaultModel.trim()) + discoveredIds.map { it.trim() })
    .filter { it.isNotBlank() }
    .distinct()

internal fun formatChatModelSummary(
    providerLabel: String,
    primaryModel: String,
    hasApiKey: Boolean,
): Pair<String, Boolean> {
    if (!hasApiKey) return "未配置模型 · 点此连接" to false
    val label = listOf(providerLabel.trim(), primaryModel.trim())
        .filter { it.isNotBlank() }
        .joinToString(" · ")
        .ifBlank { "未选择主力模型" }
    return label to true
}

internal fun SettingsPanelSection.currentChatModelSummary(): Pair<String, Boolean> =
    formatChatModelSummary(
        providerLabel = cloud.provider.label,
        primaryModel = cloud.primaryModel,
        hasApiKey = !cloud.apiKey.isNullOrBlank(),
    )

internal fun SettingsPanelSection.showQuickModelSwitcherDialog(onOpenFullSettings: () -> Unit) {
    val hasKey = !cloud.apiKey.isNullOrBlank()
    val summary = currentChatModelSummary().first
    val minTouch = activity.dp(MarsDimens.MIN_TOUCH_TARGET_DP)

    val container = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(activity.dp(18), activity.dp(6), activity.dp(18), activity.dp(8))
    }

    val statusDot = View(activity).apply {
        val color = if (hasKey) palette.accentSuccess else palette.accentWarning
        background = MarsLegacyPanelStyler.rounded(activity, color, color, 4)
    }
    val statusText = TextView(activity).apply {
        text = if (hasKey) "$summary · 可直接切换" else "尚未配置 API Key，配置后可拉取全部模型"
        textSize = MarsType.CAPTION_SP
        setTextColor(palette.textSecondary)
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        fontFeatureSettings = MarsType.TABULAR_NUMS
    }
    container.addView(
        LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, activity.dp(8))
            addView(statusDot, LinearLayout.LayoutParams(activity.dp(8), activity.dp(8)).apply {
                marginEnd = activity.dp(8)
            })
            addView(statusText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )

    val listHost = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val scroll = object : ScrollView(activity) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            val cap = View.MeasureSpec.makeMeasureSpec(activity.dp(300), View.MeasureSpec.AT_MOST)
            super.onMeasure(widthMeasureSpec, cap)
        }
    }.apply {
        isVerticalScrollBarEnabled = true
        addView(listHost, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
    }
    container.addView(
        scroll,
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
    )

    val builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
        .setTitle("切换对话模型")
        .setView(container)
        .setNegativeButton("关闭", null)
    val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)

    fun renderChoices() {
        listHost.removeAllViews()
        val currentId = profile.primaryModel
        val items = buildQuickModelChoices(
            current = currentId,
            defaultModel = profile.provider.defaultModel,
            discoveredIds = candidates[ModelSlot.SLOW_BRAIN].map { it.id },
        )
        if (items.isEmpty()) {
            listHost.addView(TextView(activity).apply {
                text = "暂无可选模型，请点击下方「刷新模型列表」或「手动输入 ID」"
                textSize = MarsType.CAPTION_SP
                setTextColor(palette.textHint)
                setPadding(activity.dp(8), activity.dp(12), activity.dp(8), activity.dp(12))
            })
            return
        }
        items.forEachIndexed { index, id ->
            val selected = id == currentId
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = minTouch
                setPadding(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
                background = MarsDrawables.roundedRect(
                    activity,
                    if (selected) palette.bgSurfaceAlt else palette.bgSurface,
                    if (selected) palette.accentPrimary else palette.borderSubtle,
                    12,
                )
                pressFeedback()
                setOnClickListener {
                    setModel(ModelSlot.SLOW_BRAIN, id, primary = true)
                    Toast.makeText(activity, "已切换模型：$id", Toast.LENGTH_SHORT).show()
                    dialog.dismiss()
                }
            }
            val label = TextView(activity).apply {
                text = id
                textSize = MarsType.BODY_SP
                typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                setTextColor(if (selected) palette.inkPrimary else palette.textPrimary)
                isSingleLine = true
                ellipsize = TextUtils.TruncateAt.END
                fontFeatureSettings = MarsType.TABULAR_NUMS
            }
            row.addView(label, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (selected) {
                row.addView(TextView(activity).apply {
                    text = "✓"
                    textSize = MarsType.TITLE_SP
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(palette.inkSuccess)
                    setPadding(activity.dp(8), 0, 0, 0)
                })
            }
            listHost.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                if (index > 0) topMargin = activity.dp(6)
            })
        }
    }

    var refreshing = false
    lateinit var refreshBtn: TextView

    fun refreshModels() {
        if (refreshing || activity.isDestroyed || !dialog.isShowing) return
        if (!hasKey) {
            statusText.text = "请先前往「凭据与设置」填写 API Key"
            return
        }
        refreshing = true
        refreshBtn.isEnabled = false
        refreshBtn.alpha = 0.6f
        statusText.text = "正在拉取 ${profile.provider.label} 可用模型…"
        panelData.detectModels(currentProfile()) { result ->
            if (activity.isDestroyed || !dialog.isShowing) return@detectModels
            refreshing = false
            refreshBtn.isEnabled = true
            refreshBtn.alpha = 1f
            val detected = result.candidates
            if (detected != null) {
                candidates = detected
                val count = buildQuickModelChoices(
                    current = profile.primaryModel,
                    defaultModel = profile.provider.defaultModel,
                    discoveredIds = detected[ModelSlot.SLOW_BRAIN].map { it.id },
                ).size
                statusText.text = "已刷新 · 共 $count 个可选模型"
                renderChoices()
            } else {
                statusText.text = result.hint ?: "未拉取到模型列表，请检查地址与密钥"
            }
        }
    }

    fun actionChip(label: String, emphasized: Boolean = false, onClick: () -> Unit): TextView =
        TextView(activity).apply {
            text = label
            textSize = MarsType.CAPTION_SP
            typeface = if (emphasized) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            gravity = Gravity.CENTER
            minHeight = minTouch
            setPadding(activity.dp(10), activity.dp(6), activity.dp(10), activity.dp(6))
            setTextColor(if (emphasized) palette.inkPrimary else palette.textPrimary)
            background = MarsDrawables.roundedRect(
                activity,
                if (emphasized) palette.primaryActionFill else palette.bgSurfaceAlt,
                if (emphasized) palette.accentPrimary else palette.borderSubtle,
                12,
            )
            pressFeedback()
            setOnClickListener { onClick() }
        }

    val actionsRow1 = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        refreshBtn = actionChip("刷新模型列表", emphasized = hasKey) { refreshModels() }
        addView(refreshBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = activity.dp(6)
        })
        addView(
            actionChip("切换服务商") {
                dialog.dismiss()
                chooseProvider()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
    }
    val actionsRow2 = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        addView(
            actionChip("手动输入 ID") {
                dialog.dismiss()
                editModelId("主力模型", profile.primaryModel) { id ->
                    setModel(ModelSlot.SLOW_BRAIN, id, primary = true)
                    Toast.makeText(activity, "已切换模型：$id", Toast.LENGTH_SHORT).show()
                }
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = activity.dp(6)
            },
        )
        addView(
            actionChip("凭据与设置", emphasized = !hasKey) {
                dialog.dismiss()
                onOpenFullSettings()
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
        )
    }

    container.addView(actionsRow1, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = activity.dp(10) })
    container.addView(actionsRow2, LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT,
    ).apply { topMargin = activity.dp(6) })

    renderChoices()
    if (hasKey && candidates[ModelSlot.SLOW_BRAIN].isEmpty()) {
        refreshModels()
    }
}

// Split from SettingsPanelSection.kt to keep the settings host cohesive and under the line budget.
internal fun SettingsPanelSection.buildHomeStatusCard(): LinearLayout = card("连接状态", showTitle = false).apply {
    connectionDot = View(activity)
    connectionSummary = text("正在读取设置…", 13f, Role.SECONDARY_TEXT).apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        minHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        gravity = Gravity.CENTER_VERTICAL
        contentDescription = "打开模型与智能编排"
    }
    val chevron = text("›", 18f, Role.SECONDARY_TEXT).apply {
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    val statusRow = LinearLayout(activity).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = activity.dp(SETTINGS_MIN_TOUCH_TARGET_DP)
        isClickable = true
        isFocusable = true
        contentDescription = "打开模型与智能编排，配置凭据并检测连接"
        setOnClickListener { openSection(org.mobileagent.v2.app.ui.input.MarsSettingsSection.MODEL_ORCHESTRATION) }
        addView(connectionDot, LinearLayout.LayoutParams(activity.dp(8), activity.dp(8)).apply { marginEnd = activity.dp(8) })
        addView(connectionSummary, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = activity.dp(8) })
        addView(chevron, LinearLayout.LayoutParams(-2, -2))
    }
    addView(statusRow)
    connectionResult = text("", 12f, Role.HINT).apply {
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
        setPadding(0, activity.dp(4), 0, activity.dp(2))
    }
    addView(connectionResult)
    missingKeyBanner = action("尚未配置 API Key · 点此前往「模型与智能编排」配置", Role.PRIMARY_ACTION) {
        openModelSetup()
    }.apply {
        visibility = View.GONE
    }
    addView(missingKeyBanner, spaced(8))
}

internal fun SettingsPanelSection.buildModelConnectionStatusRow(): LinearLayout {
    modelConnectionDot = View(activity)
    modelConnectionResult = text("配置凭据后自动检测连接并拉取模型列表", 12f, Role.HINT).apply {
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
    }
    return LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, activity.dp(MarsDimens.SPACE_XS))
        addView(modelConnectionDot, LinearLayout.LayoutParams(activity.dp(8), activity.dp(8)).apply {
            marginEnd = activity.dp(MarsDimens.SPACE_XS)
        })
        addView(modelConnectionResult, LinearLayout.LayoutParams(0, -2, 1f))
    }
}

internal fun SettingsPanelSection.buildSaveAndCheckButton(onClick: () -> Unit): SpringStateButton =
    SpringStateButton(activity).apply {
        configure(
            idle = "保存并检测连接",
            loading = "正在保存…",
            success = "已保存并连通",
            palette = palette,
            primary = true,
        )
        setOnClickListener { onClick() }
    }.also { saveAndCheckButton = it }

internal fun SettingsPanelSection.buildModelCheckButton(onClick: () -> Unit): SpringStateButton =
    SpringStateButton(activity).apply {
        configure(
            idle = "检测连接并拉取模型",
            loading = "正在检测并拉取…",
            success = "连接正常",
            palette = palette,
            primary = false,
        )
        setOnClickListener { onClick() }
    }.also { modelCheckButton = it }

internal fun SettingsPanelSection.applyModelConnectionResult(
    message: String,
    state: SettingsPanelSection.Connection,
) {
    if (isInitializedOf_modelConnectionResult()) {
        modelConnectionResult.text = message.ifBlank { "配置凭据后自动检测连接并拉取模型列表" }
        modelConnectionResult.setTextColor(
            when (state) {
                SettingsPanelSection.Connection.CONNECTED -> palette.inkSuccess
                SettingsPanelSection.Connection.FAILED -> palette.inkDanger
                SettingsPanelSection.Connection.CHECKING -> palette.textPrimary
                SettingsPanelSection.Connection.UNCHECKED -> palette.textHint
            },
        )
    }
    if (isInitializedOf_modelConnectionDot()) {
        val color = when (state) {
            SettingsPanelSection.Connection.UNCHECKED -> palette.textHint
            SettingsPanelSection.Connection.CHECKING -> palette.accentPrimary
            SettingsPanelSection.Connection.CONNECTED -> palette.accentSuccess
            SettingsPanelSection.Connection.FAILED -> palette.accentDanger
        }
        modelConnectionDot.background = MarsLegacyPanelStyler.rounded(activity, color, color, 4)
    }
}

internal fun SettingsPanelSection.applyModelConnectionButtonsEnabled(
    ready: Boolean,
    busy: Boolean,
    inspecting: Boolean,
) {
    if (isInitializedOf_modelCheckButton()) {
        modelCheckButton.isEnabled = ready && !busy && !inspecting
        if (inspecting && modelCheckButton.currentState() != ButtonState.LOADING) {
            modelCheckButton.setState(ButtonState.LOADING)
        }
    }
    if (isInitializedOf_saveAndCheckButton()) {
        saveAndCheckButton.isEnabled = ready && !busy && !inspecting
    }
}

internal fun SettingsPanelSection.applyModelConnectionFinishedState(ok: Boolean, count: Int) {
    if (isInitializedOf_modelCheckButton()) {
        modelCheckButton.setState(
            if (ok) ButtonState.SUCCESS else ButtonState.IDLE,
            customLabel = if (ok && count > 0) "已连通 ($count 个模型)" else null,
            autoResetMs = if (ok) 2_200L else 0L,
        )
    }
    if (isInitializedOf_saveAndCheckButton()) {
        saveAndCheckButton.setState(
            if (ok) ButtonState.SUCCESS else ButtonState.IDLE,
            autoResetMs = if (ok) 2_200L else 0L,
        )
    }
}
