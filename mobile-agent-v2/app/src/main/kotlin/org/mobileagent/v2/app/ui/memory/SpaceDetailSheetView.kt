package org.mobileagent.v2.app.ui.memory

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import org.mobileagent.v2.app.memory.SpaceCard
import org.mobileagent.v2.app.memory.SpaceCardKind
import org.mobileagent.v2.app.memory.SpaceChecklistItem
import org.mobileagent.v2.app.memory.SpaceProgress
import org.mobileagent.v2.app.memory.WorkstreamState
import org.mobileagent.v2.app.memory.WorkstreamStatus
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.widget.MarsDrawables

/**
 * Native eye-care space board sheet: header progress, checklist, key information cards and
 * a primary continue-in-chat action. Uses only MarsPalette semantic slots, resolved matte
 * surfaces and MarsDrawables, with >= 48dp touch targets and two-level container nesting.
 */
class SpaceDetailSheetView(
    context: Context,
    private val palette: MarsPalette,
    private val elderCare: Boolean = false,
    private val callbacks: Callbacks,
) : LinearLayout(context) {

    interface Callbacks {
        fun onToggleChecklistItem(itemId: String, checked: Boolean)
        fun onAddChecklistItem(text: String)
        fun onDeleteChecklistItem(itemId: String)
        fun onAddCard(kind: SpaceCardKind, title: String, detail: String)
        fun onDeleteCard(cardId: String)
        fun onContinueInChat()
        fun onCreateSpaceWatcher() = Unit
    }

    private val staticInteractive = mutableListOf<View>()
    private val dynamicInteractive = mutableListOf<View>()
    private val kindButtons = linkedMapOf<SpaceCardKind, TextView>()
    private var saving = false
    private var selectedCardKind = SpaceCardKind.FACT
    private var pendingChecklistText: String? = null
    private var pendingCardTitle: String? = null
    private var pendingCardDetail: String? = null

    private val titleView: TextView
    private val statusView: TextView
    private val progressBadge: TextView
    private val watcherSummary: TextView
    private val spaceWatcherButton: TextView
    private val errorBanner: TextView
    private val loadingRow: LinearLayout
    private val loadingLabel: TextView
    private val savingRow: LinearLayout
    private val headerCard: LinearLayout
    private val checklistCard: LinearLayout
    private val checklistInput: EditText
    private val cardsCard: LinearLayout
    private val cardTitleInput: EditText
    private val cardDetailInput: EditText
    private val continueButton: TextView
    private val cardStaticChildCount: Int

    init {
        orientation = VERTICAL
        setPadding(dp(4), dp(4), dp(4), dp(16))
        clipToPadding = false

        titleView = TextView(context).apply {
            textSize = if (elderCare) 18f else MarsType.TITLE_SP
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isAccessibilityHeading = true
        }
        statusView = TextView(context).apply {
            textSize = if (elderCare) 14f else MarsType.CAPTION_SP
            setTextColor(palette.textSecondary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        progressBadge = TextView(context).apply {
            textSize = if (elderCare) 14f else MarsType.CAPTION_SP
            setTextColor(palette.textSecondary)
            includeFontPadding = false
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = MarsDrawables.matteCapsule(
                context,
                palette.badgeContainer(MarsSemantic.NEUTRAL),
                palette.border,
            )
        }
        watcherSummary = TextView(context).apply {
            textSize = if (elderCare) 14f else MarsType.CAPTION_SP
            setTextColor(palette.textSecondary)
            includeFontPadding = false
            fontFeatureSettings = MarsType.TABULAR_NUMS
            visibility = View.GONE
            setPadding(dp(8), dp(4), 0, dp(4))
        }
        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                titleView,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                statusView,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        val metricsRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                progressBadge,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(8) },
            )
            addView(
                watcherSummary,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        spaceWatcherButton = actionButton(
            label = "为此空间新建守望",
            filled = true,
        ) { callbacks.onCreateSpaceWatcher() }
        headerCard = matteCard()
        headerCard.addView(headerRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        headerCard.addView(metricsRow, topMargin(8))
        headerCard.addView(spaceWatcherButton, topMargin(8))
        addView(headerCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        errorBanner = TextView(context).apply {
            textSize = if (elderCare) 14f else MarsType.CAPTION_SP
            setTextColor(palette.inkDanger)
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = MarsDrawables.roundedRect(
                context,
                palette.badgeContainer(MarsSemantic.DANGER),
                palette.accentDanger,
                MarsShape.ERROR_BANNER_RADIUS_DP,
            )
        }
        addView(errorBanner, topMargin(8))

        savingRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(
                ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                    isIndeterminate = true
                    indeterminateTintList = ColorStateList.valueOf(palette.textSecondary)
                },
                LinearLayout.LayoutParams(dp(16), dp(16)),
            )
            addView(
                TextView(context).apply {
                    text = "正在保存…"
                    textSize = if (elderCare) 14f else MarsType.CAPTION_SP
                    setTextColor(palette.textSecondary)
                    fontFeatureSettings = MarsType.TABULAR_NUMS
                    includeFontPadding = false
                    setPadding(dp(8), 0, 0, 0)
                },
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(savingRow, topMargin(6))

        loadingLabel = TextView(context).apply {
            text = "正在读取空间看板…"
            textSize = if (elderCare) 14f else MarsType.CAPTION_SP
            setTextColor(palette.textSecondary)
            includeFontPadding = false
            setPadding(dp(8), 0, 0, 0)
        }
        loadingRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            addView(
                ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
                    isIndeterminate = true
                    indeterminateTintList = ColorStateList.valueOf(palette.textSecondary)
                },
                LinearLayout.LayoutParams(dp(16), dp(16)),
            )
            addView(
                loadingLabel,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        addView(loadingRow, topMargin(6))

        checklistCard = matteCard()
        checklistCard.addView(
            sectionLabel("空间清单"),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        checklistInput = editText("添加一条清单…", multiline = false)
        staticInteractive += checklistInput
        val addChecklistButton = actionButton("添加清单") { submitChecklist() }
        val checklistInputRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                checklistInput,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(8)
                },
            )
            addView(
                addChecklistButton,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ),
            )
        }
        checklistCard.addView(checklistInputRow, topMargin(6))
        addView(checklistCard, topMargin(10))

        cardsCard = matteCard()
        cardsCard.addView(
            sectionLabel("关键信息卡片"),
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
        )
        val kindRow = LinearLayout(context).apply { orientation = HORIZONTAL }
        SpaceCardKind.values().forEach { kind ->
            val button = actionButton(SpaceBoardPolicy.cardKindLabel(kind)) {
                if (!saving) {
                    selectedCardKind = kind
                    updateKindButtons()
                }
            }.apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
            kindButtons[kind] = button
            kindRow.addView(
                button,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) },
            )
        }
        cardsCard.addView(
            HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = false
                addView(kindRow)
            },
            topMargin(6),
        )
        cardTitleInput = editText("卡片标题（必填）", multiline = false)
        cardDetailInput = editText("卡片详情（LINK 仅支持 https:// 链接）", multiline = true)
        staticInteractive += cardTitleInput
        staticInteractive += cardDetailInput
        cardsCard.addView(cardTitleInput, topMargin(6))
        cardsCard.addView(cardDetailInput, topMargin(6))
        val addCardButton = actionButton("添加卡片") { submitCard() }
        cardsCard.addView(addCardButton, topMargin(6))
        cardStaticChildCount = cardsCard.childCount
        addView(cardsCard, topMargin(10))

        continueButton = actionButton("在对话中继续此空间", filled = true) {
            if (!saving) beginWrite { callbacks.onContinueInChat() }
        }
        addView(continueButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(12)
        })

        updateKindButtons()
        renderLoading()
    }

    fun render(
        state: WorkstreamState,
        checklist: List<SpaceChecklistItem>,
        cards: List<SpaceCard>,
        linkedWatcherCount: Int = 0,
        saving: Boolean = false,
        error: String? = null,
    ) {
        this.saving = saving
        loadingRow.visibility = View.GONE
        headerCard.visibility = View.VISIBLE
        checklistCard.visibility = View.VISIBLE
        cardsCard.visibility = View.VISIBLE
        continueButton.visibility = View.VISIBLE

        titleView.text = state.title.trim().ifBlank { "未命名空间" }
        statusView.text = statusLabel(state.status)
        val progress = SpaceProgress(
            completed = checklist.count { it.checked },
            total = checklist.size,
        )
        progressBadge.text = SpaceBoardPolicy.formatProgressLabel(progress)
        watcherSummary.text = "关联守望 $linkedWatcherCount 条"
        watcherSummary.visibility = if (linkedWatcherCount > 0) View.VISIBLE else View.GONE

        errorBanner.text = error?.trim().orEmpty()
        errorBanner.visibility = if (errorBanner.text.isNullOrBlank()) View.GONE else View.VISIBLE
        if (error == null) {
            if (pendingChecklistText != null) {
                if (checklistInput.text?.toString()?.trim() == pendingChecklistText) {
                    checklistInput.setText("")
                }
                pendingChecklistText = null
            }
            if (pendingCardTitle != null) {
                if (cardTitleInput.text?.toString()?.trim() == pendingCardTitle &&
                    cardDetailInput.text?.toString()?.trim() == pendingCardDetail
                ) {
                    cardTitleInput.setText("")
                    cardDetailInput.setText("")
                }
                pendingCardTitle = null
                pendingCardDetail = null
            }
        } else {
            // Keep the submitted text in place so the user can fix a validation failure.
            pendingChecklistText = null
            pendingCardTitle = null
            pendingCardDetail = null
        }

        dynamicInteractive.clear()
        rebuildChecklist(checklist)
        rebuildCards(cards)
        updateKindButtons()
        updateControlState()
    }

    fun renderLoading(message: String = "正在读取空间看板…") {
        saving = false
        errorBanner.visibility = View.GONE
        headerCard.visibility = View.GONE
        checklistCard.visibility = View.GONE
        cardsCard.visibility = View.GONE
        continueButton.visibility = View.GONE
        loadingLabel.text = message
        loadingRow.visibility = View.VISIBLE
        savingRow.visibility = View.GONE
        updateControlState()
    }

    fun renderError(message: String) {
        saving = false
        loadingRow.visibility = View.GONE
        headerCard.visibility = View.GONE
        checklistCard.visibility = View.GONE
        cardsCard.visibility = View.GONE
        continueButton.visibility = View.GONE
        errorBanner.text = message.trim().ifBlank { "暂时无法读取空间看板，请稍后重试。" }
        errorBanner.visibility = View.VISIBLE
        updateControlState()
    }

    fun setSaving(value: Boolean) {
        saving = value
        updateControlState()
    }

    fun showValidationError(message: String) {
        val text = message.trim().ifBlank { "操作未通过校验，请修改后重试。" }
        errorBanner.text = text
        errorBanner.visibility = View.VISIBLE
        saving = false
        updateControlState()
        errorBanner.announceForAccessibility(text)
        errorBanner.post {
            if (errorBanner.visibility != View.VISIBLE) return@post
            errorBanner.requestRectangleOnScreen(Rect(0, 0, errorBanner.width, errorBanner.height), true)
        }
    }

    private fun rebuildChecklist(items: List<SpaceChecklistItem>) {
        if (checklistCard.childCount > CHECKLIST_STATIC_CHILD_COUNT) {
            checklistCard.removeViews(1, checklistCard.childCount - CHECKLIST_STATIC_CHILD_COUNT)
        }
        val ordered = items.sortedWith(
            compareBy<SpaceChecklistItem> { it.sortOrder }
                .thenBy { it.updatedAtMs }
                .thenBy { it.itemId },
        )
        if (ordered.isEmpty()) {
            val hint = TextView(context).apply {
                text = "还没有清单项。输入待办后点「添加清单」，或从模板创建空间。"
                textSize = if (elderCare) 15f else 13f
                setTextColor(palette.textSecondary)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(6), 0, dp(6))
            }
            checklistCard.addView(
                hint,
                1,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
            return
        }
        ordered.forEachIndexed { index, item ->
            checklistCard.addView(
                buildChecklistRow(item),
                1 + index,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun rebuildCards(cards: List<SpaceCard>) {
        if (cardsCard.childCount > cardStaticChildCount) {
            cardsCard.removeViews(cardStaticChildCount, cardsCard.childCount - cardStaticChildCount)
        }
        val ordered = cards.sortedWith(
            compareByDescending<SpaceCard> { it.updatedAtMs }.thenBy { it.cardId },
        )
        if (ordered.isEmpty()) {
            val hint = TextView(context).apply {
                text = "还没有关键信息卡片。选好类型，填写标题和详情后点「添加卡片」。"
                textSize = if (elderCare) 15f else 13f
                setTextColor(palette.textSecondary)
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(6), 0, dp(6))
            }
            cardsCard.addView(
                hint,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(4)
                },
            )
            return
        }
        ordered.forEach { card ->
            cardsCard.addView(
                buildCardRow(card),
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                },
            )
        }
    }

    private fun buildChecklistRow(item: SpaceChecklistItem): View {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(2))
        }
        val check = CheckBox(context).apply {
            text = item.text
            textSize = if (elderCare) 16f else 14f
            setTextColor(palette.textPrimary)
            maxLines = if (elderCare) 4 else 3
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            isChecked = item.checked
            buttonTintList = ColorStateList.valueOf(palette.textSecondary)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            setOnCheckedChangeListener { _, checked ->
                if (!saving) beginWrite { callbacks.onToggleChecklistItem(item.itemId, checked) }
            }
        }
        touchTarget(check)
        dynamicInteractive += check
        row.addView(
            check,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            },
        )
        val delete = textAction("删除", textColor = palette.inkDanger) {
            if (!saving) beginWrite { callbacks.onDeleteChecklistItem(item.itemId) }
        }
        row.addView(
            delete,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        return row
    }

    private fun buildCardRow(card: SpaceCard): View {
        val row = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val cardTitle = TextView(context).apply {
            text = "【${SpaceBoardPolicy.cardKindLabel(card.kind)}】${card.title}"
            textSize = if (elderCare) 16f else 14f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(palette.textPrimary)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        row.addView(cardTitle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        if (card.detail.isNotBlank()) {
            val detail = TextView(context).apply {
                text = card.detail
                textSize = if (elderCare) 15f else 13f
                setTextColor(palette.textSecondary)
                maxLines = if (elderCare) 6 else 4
                ellipsize = TextUtils.TruncateAt.END
                includeFontPadding = false
                setPadding(0, dp(3), 0, 0)
            }
            row.addView(detail, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        val delete = textAction("删除", textColor = palette.inkDanger) {
            if (!saving) beginWrite { callbacks.onDeleteCard(card.cardId) }
        }
        row.addView(
            delete,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(4)
                gravity = Gravity.END
            },
        )
        return row
    }

    private fun submitChecklist() {
        if (saving) return
        val text = checklistInput.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) {
            showValidationError("请输入清单内容后再添加。")
            return
        }
        pendingChecklistText = text
        beginWrite { callbacks.onAddChecklistItem(text) }
    }

    private fun submitCard() {
        if (saving) return
        val title = cardTitleInput.text?.toString()?.trim().orEmpty()
        val detail = cardDetailInput.text?.toString()?.trim().orEmpty()
        if (title.isEmpty()) {
            showValidationError("请输入卡片标题。")
            return
        }
        if (selectedCardKind == SpaceCardKind.LINK && !detail.startsWith("https://", ignoreCase = true)) {
            showValidationError("链接卡片仅接受 https:// 开头的链接。")
            return
        }
        pendingCardTitle = title
        pendingCardDetail = detail
        beginWrite { callbacks.onAddCard(selectedCardKind, title, detail) }
    }

    private fun beginWrite(action: () -> Unit) {
        if (saving) return
        saving = true
        errorBanner.visibility = View.GONE
        updateControlState()
        action()
    }

    private fun updateKindButtons() {
        kindButtons.forEach { (kind, button) ->
            val selected = kind == selectedCardKind
            button.setTextColor(if (selected) palette.inkPrimary else palette.textPrimary)
            button.background = MarsDrawables.matteCapsule(
                context,
                if (selected) palette.primaryActionFill else palette.surfaceContainer,
                palette.border,
                0.85f,
            )
        }
    }

    private fun updateControlState() {
        val enabled = !saving
        (staticInteractive + dynamicInteractive).forEach { view ->
            view.isEnabled = enabled
            view.alpha = if (enabled) 1f else 0.6f
        }
        savingRow.visibility = if (saving) View.VISIBLE else View.GONE
    }

    private fun actionButton(
        label: String,
        filled: Boolean = false,
        textColor: Int = palette.textPrimary,
        dynamic: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val view = TextView(context).apply {
            text = label
            textSize = if (elderCare) 16f else 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            isSingleLine = false
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setTextColor(if (filled) palette.inkPrimary else textColor)
            background = MarsDrawables.matteCapsule(
                context,
                if (filled) palette.primaryActionFill else palette.surfaceContainer,
                palette.border,
            )
            setOnClickListener { if (!saving && isEnabled) onClick() }
        }
        touchTarget(view)
        if (dynamic) dynamicInteractive += view else staticInteractive += view
        return view
    }

    /** Flat row-end text action: 48dp hit target with no bordered pill inside cards (P2-12). */
    private fun textAction(label: String, textColor: Int, onClick: () -> Unit): TextView {
        val view = TextView(context).apply {
            text = label
            textSize = if (elderCare) 17f else 15f
            gravity = Gravity.CENTER
            includeFontPadding = false
            maxLines = 1
            setPadding(dp(12), dp(8), dp(12), dp(8))
            setTextColor(textColor)
            background = null
            isClickable = true
            isFocusable = true
            setOnClickListener { if (!saving && isEnabled) onClick() }
        }
        touchTarget(view)
        dynamicInteractive += view
        return view
    }

    private fun editText(hintText: String, multiline: Boolean): EditText = EditText(context).apply {
        hint = hintText
        textSize = if (elderCare) 16f else 15f
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textHint)
        if (multiline) {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
        } else {
            setSingleLine(true)
        }
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = MarsDrawables.roundedRect(
            context,
            palette.surfaceInput,
            palette.border,
            MarsShape.TABLE_RADIUS_DP,
        )
        val minPx = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minHeight = minPx
        minimumWidth = minPx
        touchTarget(this)
    }

    private fun sectionLabel(value: String): TextView = TextView(context).apply {
        text = value
        textSize = if (elderCare) 17f else 15f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(palette.textPrimary)
        includeFontPadding = false
        isAccessibilityHeading = true
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun matteCard(): LinearLayout = LinearLayout(context).apply {
        orientation = VERTICAL
        setPadding(
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
            dp(MarsDimens.CARD_PADDING_H_DP),
            dp(MarsDimens.CARD_PADDING_V_DP),
        )
        background = matteCardBackground()
    }

    private fun matteCardBackground(): GradientDrawable {
        val spec = MarsMatteSurfacePolicy.resolve(
            palette,
            reducedMotion = !ValueAnimator.areAnimatorsEnabled(),
            elderCare = elderCare,
        )
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = MarsShape.CARD_RADIUS_DP * density
            setColor(spec.surfaceColor)
            setStroke((spec.strokeWidthDp * density).toInt().coerceAtLeast(1), spec.borderColor)
        }
    }

    private fun <T : View> touchTarget(view: T): T {
        val minPx = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        view.minimumWidth = maxOf(view.minimumWidth, minPx)
        view.minimumHeight = maxOf(view.minimumHeight, minPx)
        return view
    }

    private fun statusLabel(status: WorkstreamStatus): String = when (status) {
        WorkstreamStatus.ACTIVE -> "进行中"
        WorkstreamStatus.PAUSED -> "已暂停"
        WorkstreamStatus.DONE -> "已完成"
        WorkstreamStatus.ARCHIVED -> "已归档"
    }

    private fun topMargin(topDp: Int): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(topDp)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val CHECKLIST_STATIC_CHILD_COUNT = 2
    }
}