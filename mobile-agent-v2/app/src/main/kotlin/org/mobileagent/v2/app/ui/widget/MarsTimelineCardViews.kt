package org.mobileagent.v2.app.ui.widget

import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.Context
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.mobileagent.v2.app.R
import org.mobileagent.v2.app.chat.ChatAttachmentPreview
import org.mobileagent.v2.app.chat.ChatCopySanitizer
import org.mobileagent.v2.app.swarm.SwarmRunSummary
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMotion
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.chat.UserWellnessProfileStore
import org.mobileagent.v2.app.model.TokenUsageFormatter
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import org.mobileagent.v2.app.progress.TaskProgressTracker
import org.mobileagent.v2.app.progress.statusText
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceDisclosure
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.ui.input.MessageActionOverflowPolicy

internal fun TextView.clearHiddenText() {
    if (text.isNotEmpty()) text = null
    contentDescription = null
}

internal fun TextView.bindOptionalText(copy: String?) {
    if (copy == null) {
        visibility = View.GONE
        clearHiddenText()
    } else {
        if (text.toString() != copy) text = copy
        visibility = View.VISIBLE
    }
}

/**
 * Standard inline card views for the unified conversation timeline (Section 3.2).
 * Together with [MarsPriceTableCardView], this covers all six timeline card families plus safety blocks.
 */

/** 1a. Harness-style full-width document turn (quiet neutral prompt card for user; open Markdown stream for Mars). */
class MarsMessageBubbleView(context: Context) : FrameLayout(context) {
    private val density = resources.displayMetrics.density
    private val bubbleBox = LinearLayout(context)
    private val voiceBadge = TextView(context)
    private val bodyText = TextView(context)
    private val streamingRail = StreamingRailView(context)
    private val markdownContainer = LinearLayout(context)
    private val timestampText = TextView(context)
    private val copyButton = bodyActionButton(context)
    internal val retryButton = bodyActionButton(context).apply {
        setPadding(dp(6), 0, dp(6), 0)
        visibility = View.GONE
    }
    private val refillButton = bodyActionButton(context).apply { visibility = View.GONE }
    private val moreActionsButton = bodyActionButton(context).apply { visibility = View.GONE }
    private val workspaceButton = bodyActionButton(context).apply {
        setPadding(dp(6), 0, dp(6), 0)
        visibility = View.GONE
    }
    private val exportButton = bodyActionButton(context).apply {
        setPadding(dp(6), 0, dp(6), 0)
        visibility = View.GONE
    }
    private val rewriteButton = bodyActionButton(context).apply {
        setPadding(dp(6), 0, dp(6), 0)
        visibility = View.GONE
    }
    internal val readAloudButton = bodyActionButton(context).apply { visibility = View.GONE }
    private val attachmentBadge = MarsAttachmentBadge(context, large = true)
    private val swarmTraceCard = MarsSwarmTraceCardView(context)
    private val metadataRow = LinearLayout(context)
    private val actionRow = LinearLayout(context)
    private val actionScroll = HorizontalScrollView(context)
    private val wellnessPromptRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
    }
    private val wellnessLabel = TextView(context).apply {
        textSize = 12f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
    }
    private val wellnessActionWrap = FrameLayout(context).apply {
        minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        visibility = View.GONE
    }
    private val wellnessActionPill = TextView(context).apply {
        textSize = 12.5f
        gravity = Gravity.CENTER
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setPadding(dp(12), dp(6), dp(12), dp(6))
    }
    private val followUpRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val followUpScroll = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        visibility = View.GONE
    }
    private var lastSuggestionsKey: Pair<List<String>, MarsPalette>? = null
    private var lastWellnessKey: Pair<UserWellnessProfileStore.WellnessProposal?, MarsPalette>? = null
    private var actionButtonsInScroll: Boolean? = null
    internal var onCopyFeedback: (() -> Unit)? = null
    private var lastElderCare = false
    private var availableWidthDp = 400f
    private var saveAction: (() -> Unit)? = null
    private var exportAction: (() -> Unit)? = null
    private var rewriteAction: (() -> Unit)? = null
    private var lastPalette: MarsPalette? = null
    private data class MarkdownKey(val text: String, val palette: MarsPalette, val streaming: Boolean, val elderCare: Boolean)
    private var lastMarkdownKey: MarkdownKey? = null
    private var isUserTurn = false

    init {
        bubbleBox.apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(8))
        }
        voiceBadge.apply {
            textSize = MarsType.BADGE_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = View.GONE
        }
        bubbleBox.addView(voiceBadge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(4)
        })
        bodyText.apply {
            textSize = MarsType.BODY_SP
            setLineSpacing(0f, 1.32f)
            setTextIsSelectable(true)
        }
        markdownContainer.apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        bubbleBox.addView(attachmentBadge, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bubbleBox.addView(swarmTraceCard, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        })
        streamingRail.visibility = View.GONE
        bubbleBox.addView(streamingRail, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(3)).apply {
            bottomMargin = dp(6)
        })
        bubbleBox.addView(bodyText, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bubbleBox.addView(markdownContainer, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        timestampText.apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            fontFeatureSettings = MarsType.TABULAR_NUMS
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            visibility = View.GONE
        }
        actionRow.apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(copyButton)
            addView(retryButton)
            addView(refillButton)
            addView(readAloudButton)
            addView(moreActionsButton)
            addView(rewriteButton)
            addView(exportButton)
            addView(workspaceButton)
        }
        actionScroll.apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = true
            addView(actionRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        metadataRow.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            addView(timestampText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            addView(actionScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            actionButtonsInScroll = true
        }
        bubbleBox.addView(metadataRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        wellnessActionWrap.addView(
            wellnessActionPill,
            FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
        )
        wellnessPromptRow.addView(
            wellnessLabel,
            LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
        )
        wellnessPromptRow.addView(
            wellnessActionWrap,
            LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
        bubbleBox.addView(wellnessPromptRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        followUpScroll.addView(followUpRow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        bubbleBox.addView(followUpScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(2)
        })
        addView(bubbleBox, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private fun arrangeMetadataChildren(inScroll: Boolean) {
        if (actionButtonsInScroll == inScroll) return
        metadataRow.removeAllViews()
        if (inScroll) {
            actionScroll.removeAllViews()
            actionScroll.addView(actionRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            metadataRow.addView(timestampText, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            metadataRow.addView(actionScroll, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        } else {
            actionScroll.removeAllViews()
            metadataRow.addView(timestampText, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            metadataRow.addView(actionRow, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        }
        actionButtonsInScroll = inScroll
    }

    fun bind(
        text: String,
        fromUser: Boolean,
        palette: MarsPalette,
        voiceDurationSeconds: Int? = null,
        timestamp: String? = null,
        usage: TokenUsageSnapshot? = null,
        isStreaming: Boolean = false,
        elderCare: Boolean = false,
    ) {
        isUserTurn = fromUser
        val bubbleLp = bubbleBox.layoutParams as LayoutParams
        val bodyLp = bodyText.layoutParams as LinearLayout.LayoutParams
        val metaLp = metadataRow.layoutParams as LinearLayout.LayoutParams
        val tsLp = timestampText.layoutParams as LinearLayout.LayoutParams
        if (fromUser) {
            bubbleBox.background = MarsDrawables.chatUserBubble(context, palette, layoutDirection == View.LAYOUT_DIRECTION_RTL)
            bubbleBox.setPadding(dp(14), dp(10), dp(14), dp(8))
            bubbleLp.width = LayoutParams.WRAP_CONTENT
            bubbleLp.gravity = Gravity.END
            // Keep WRAP_CONTENT on user bubble children so visible voiceBadge never squeezes bodyText via forceUniformWidth.
            bodyLp.width = LayoutParams.WRAP_CONTENT
            metaLp.width = LayoutParams.WRAP_CONTENT
            tsLp.width = LayoutParams.WRAP_CONTENT
            tsLp.weight = 0f
            tsLp.marginEnd = dp(6)
            metadataRow.orientation = LinearLayout.HORIZONTAL
            metadataRow.gravity = Gravity.CENTER_VERTICAL
            arrangeMetadataChildren(inScroll = false)
        } else {
            // Open full-width document stream directly on bgCanvas (Codex / Antigravity style).
            bubbleBox.background = null
            bubbleBox.setPadding(dp(4), dp(4), dp(4), dp(4))
            bubbleLp.width = LayoutParams.MATCH_PARENT
            bubbleLp.gravity = Gravity.START
            bodyLp.width = LayoutParams.MATCH_PARENT
            metaLp.width = LayoutParams.MATCH_PARENT
            tsLp.width = LayoutParams.MATCH_PARENT
            tsLp.weight = 0f
            tsLp.marginEnd = 0
            metadataRow.orientation = LinearLayout.VERTICAL
            metadataRow.gravity = Gravity.START
            arrangeMetadataChildren(inScroll = true)
        }
        bubbleBox.layoutParams = bubbleLp
        bodyText.layoutParams = bodyLp
        metadataRow.layoutParams = metaLp
        timestampText.layoutParams = tsLp

        val useRichMarkdown = !fromUser && if (isStreaming) {
            MarsMarkdownParser.hasCodeFence(text) || MarsMarkdownParser.containsTable(text)
        } else MarsMarkdownParser.hasRichMarkdown(text)
        if (useRichMarkdown) {
            bodyText.bindOptionalText(null)
            markdownContainer.visibility = View.VISIBLE
            val key = MarkdownKey(text, palette, isStreaming, elderCare)
            if (lastMarkdownKey != key) {
                lastMarkdownKey = key
                MarsMarkdownRenderer.renderInto(markdownContainer, text, palette, isStreaming, elderCare)
            }
        } else {
            markdownContainer.visibility = View.GONE
            if (lastMarkdownKey != null) {
                markdownContainer.contentDescription = null
                markdownContainer.removeAllViews()
                lastMarkdownKey = null
            }
            bodyText.bindOptionalText(text.takeIf(String::isNotBlank))
            bodyText.setTextColor(palette.textPrimary)
        }
        lastPalette = palette
        copyButton.bindCopyBody(text.takeUnless { isStreaming }, palette) { onCopyFeedback?.invoke() }

        if (voiceDurationSeconds != null && voiceDurationSeconds >= 0) {
            val mins = voiceDurationSeconds / 60
            val secs = voiceDurationSeconds % 60
            voiceBadge.text = "语音 %02d:%02d".format(mins, secs)
            voiceBadge.setTextColor(palette.inkSecondary)
            voiceBadge.background = MarsDrawables.secondaryInfoBadge(context, palette)
            voiceBadge.visibility = View.VISIBLE
        } else {
            voiceBadge.bindOptionalText(null)
        }

        val metadata = listOfNotNull(usage?.let(TokenUsageFormatter::format), timestamp?.takeIf(String::isNotBlank))
        timestampText.bindOptionalText(metadata.joinToString(" · ").takeIf(String::isNotBlank))
        timestampText.setTextColor(palette.textHint)
        bodyText.alpha = 1f
        streamingRail.bind(isStreaming && !fromUser && !elderCare, palette.accentPrimary)
        markdownContainer.alpha = 1f
        requestLayout()
    }

    internal fun bindAttachment(preview: ChatAttachmentPreview?, palette: MarsPalette) =
        attachmentBadge.bind(preview, palette)

    internal fun bindSwarmTrace(
        summary: SwarmRunSummary?, progress: org.mobileagent.v2.app.swarm.SwarmLiveProgress?,
        palette: MarsPalette, elderCare: Boolean,
    ) {
        when {
            isUserTurn -> swarmTraceCard.hide()
            summary != null -> swarmTraceCard.bind(summary, palette, elderCare)
            progress != null -> swarmTraceCard.bindLiveProgress(progress, palette, elderCare)
            else -> swarmTraceCard.hide()
        }
    }

    internal fun bindWorkspaceSave(palette: MarsPalette, save: (() -> Unit)?) {
        saveAction = save
        workspaceButton.setTextColor(palette.textSecondary)
        workspaceButton.bindOptionalText("保存到工作区".takeIf { save != null })
        workspaceButton.setOnClickListener(save?.let { action -> OnClickListener { action() } })
    }

    internal fun bindOfficeActions(
        palette: MarsPalette,
        onExport: (() -> Unit)?,
        onRewrite: (() -> Unit)?,
    ) {
        exportAction = onExport
        rewriteAction = onRewrite
        exportButton.setTextColor(palette.textSecondary)
        exportButton.bindOptionalText("导出".takeIf { onExport != null })
        exportButton.setOnClickListener(onExport?.let { action -> OnClickListener { action() } })

        rewriteButton.setTextColor(palette.textSecondary)
        rewriteButton.bindOptionalText("润色".takeIf { onRewrite != null })
        rewriteButton.setOnClickListener(onRewrite?.let { action -> OnClickListener { action() } })
        updateAssistantActionOverflow()
    }

    internal fun bindRetryAction(palette: MarsPalette, onRetry: (() -> Unit)?) {
        retryButton.setTextColor(palette.accentPrimary)
        retryButton.bindOptionalText("重试".takeIf { onRetry != null })
        retryButton.setOnClickListener(onRetry?.let { action -> OnClickListener { action() } })
    }

    internal fun bindUserRefill(palette: MarsPalette, onRefill: (() -> Unit)?) {
        refillButton.text = "重填"
        refillButton.setTextColor(palette.textSecondary)
        refillButton.bindOptionalText("重填".takeIf { onRefill != null })
        refillButton.setOnClickListener(onRefill?.let { action -> OnClickListener { action() } })
    }

    internal fun bindWellnessProposal(
        proposal: UserWellnessProfileStore.WellnessProposal?,
        palette: MarsPalette,
        elderCare: Boolean,
        onAccept: ((UserWellnessProfileStore.WellnessProposal) -> Unit)?,
    ) {
        val key = proposal to palette
        if (lastWellnessKey == key && proposal != null) {
            wellnessActionWrap.setOnClickListener(
                if (!proposal.accepted && onAccept != null) OnClickListener { onAccept(proposal) } else null,
            )
            return
        }
        lastWellnessKey = key
        if (isUserTurn || proposal == null) {
            wellnessPromptRow.visibility = View.GONE
            wellnessActionWrap.setOnClickListener(null)
            return
        }
        val reducedMotion = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reducedMotion, elderCare = elderCare)
        wellnessPromptRow.visibility = View.VISIBLE
        if (proposal.accepted) {
            wellnessLabel.text = "已记住「${proposal.constraintText}」"
            wellnessLabel.setTextColor(palette.textSecondary)
            wellnessActionWrap.visibility = View.GONE
            wellnessActionWrap.setOnClickListener(null)
        } else {
            val ttlHint = proposal.ttlDays?.let { "（${it}天）" }.orEmpty()
            wellnessLabel.text = "记住「${proposal.constraintText}」$ttlHint？"
            wellnessLabel.setTextColor(palette.textSecondary)
            wellnessActionPill.text = "记住"
            wellnessActionPill.textSize = if (elderCare) 14f else 12.5f
            wellnessActionPill.setTextColor(palette.inkPrimary)
            wellnessActionPill.background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(MarsShape.CHIP_RADIUS_DP).toFloat()
                setColor(MarsColorMath.compositeOver(MarsColorMath.withAlpha(palette.bgSurfaceAlt, 255), matte.surfaceColor))
                setStroke(maxOf(1, dp(matte.strokeWidthDp.toInt().coerceAtLeast(1))), matte.borderColor)
            }
            wellnessActionWrap.visibility = if (onAccept != null) View.VISIBLE else View.GONE
            wellnessActionWrap.setOnClickListener(onAccept?.let { cb -> OnClickListener { cb(proposal) } })
        }
    }

    internal fun bindFollowUpSuggestions(
        suggestions: List<String>,
        palette: MarsPalette,
        elderCare: Boolean,
        onSelect: ((String) -> Unit)?,
    ) {
        if (isUserTurn || suggestions.isEmpty() || onSelect == null) {
            lastSuggestionsKey = null
            followUpScroll.animate().cancel()
            followUpScroll.alpha = 1f
            followUpScroll.visibility = View.GONE
            if (followUpRow.childCount > 0) followUpRow.removeAllViews()
            return
        }
        val key = suggestions to palette
        if (lastSuggestionsKey == key && followUpScroll.visibility == View.VISIBLE && followUpRow.childCount == suggestions.size) {
            return
        }
        val wasHidden = followUpScroll.visibility != View.VISIBLE
        lastSuggestionsKey = key
        val reducedMotion = Settings.Global.getFloat(
            context.contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            1f,
        ) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reducedMotion, elderCare = elderCare)
        val strokePx = maxOf(1, dp(1))
        followUpRow.removeAllViews()
        suggestions.take(3).forEachIndexed { idx, label ->
            val touchWrap = FrameLayout(context).apply {
                minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                isClickable = true
                isFocusable = true
                contentDescription = label
                setOnClickListener { onSelect(label) }
            }
            val pill = TextView(context).apply {
                text = label
                textSize = if (elderCare) 15f else 13.5f
                setTextColor(palette.textPrimary)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                maxWidth = dp(240)
                minHeight = dp(34)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(MarsShape.CHIP_RADIUS_DP).toFloat()
                    setColor(MarsColorMath.withAlpha(palette.bgSurfaceAlt, 255))
                    setStroke(strokePx, matte.borderColor)
                }
            }
            touchWrap.addView(
                pill,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL),
            )
            followUpRow.addView(
                touchWrap,
                LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    if (idx < suggestions.lastIndex) marginEnd = dp(8)
                },
            )
        }
        followUpScroll.visibility = View.VISIBLE
        if (wasHidden && !reducedMotion) {
            followUpScroll.alpha = 0f
            followUpScroll.animate()
                .alpha(1f)
                .setDuration(160L)
                .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.70f, 0.10f, 1.00f))
                .start()
        } else {
            followUpScroll.alpha = 1f
        }
    }

    internal fun bindActionOverflow(palette: MarsPalette, elderCare: Boolean) {
        lastPalette = palette
        lastElderCare = elderCare
        updateAssistantActionOverflow()
    }

    private fun updateAssistantActionOverflow() {
        val palette = lastPalette ?: return
        val actions = listOfNotNull(
            rewriteAction?.let { "润色" to it },
            exportAction?.let { "导出" to it },
            saveAction?.let { "保存到工作区" to it },
        )
        val folded = actions.isNotEmpty() &&
            MessageActionOverflowPolicy.foldSecondaryActions(availableWidthDp, lastElderCare)
        if (folded) {
            rewriteButton.visibility = View.GONE
            exportButton.visibility = View.GONE
            workspaceButton.visibility = View.GONE
            moreActionsButton.text = "更多 ⋯"
            moreActionsButton.setTextColor(palette.textSecondary)
            moreActionsButton.visibility = View.VISIBLE
            moreActionsButton.setOnClickListener {
                val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette).setTitle("更多操作")
                MarsLegacyPanelStyler.setMenuItems(builder, palette, actions.map { it.first }) { index ->
                    actions.getOrNull(index)?.second?.invoke()
                }
                MarsLegacyPanelStyler.showDialog(builder, palette)
            }
        } else {
            moreActionsButton.visibility = View.GONE
            rewriteButton.visibility = if (rewriteAction != null) View.VISIBLE else View.GONE
            exportButton.visibility = if (exportAction != null) View.VISIBLE else View.GONE
            workspaceButton.visibility = if (saveAction != null) View.VISIBLE else View.GONE
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentW = MeasureSpec.getSize(widthMeasureSpec)
        if (parentW > 0) availableWidthDp = parentW / density
        updateAssistantActionOverflow()
        if (parentW > 0 && MeasureSpec.getMode(widthMeasureSpec) != MeasureSpec.UNSPECIFIED) {
            val fraction = if (isUserTurn) 0.92f else 1.0f
            val capped = (parentW * fraction).toInt().coerceAtLeast(1)
            val childWSpec = MeasureSpec.makeMeasureSpec(capped, if (isUserTurn) MeasureSpec.AT_MOST else MeasureSpec.EXACTLY)
            bubbleBox.measure(childWSpec, heightMeasureSpec)
            setMeasuredDimension(parentW, bubbleBox.measuredHeight + paddingTop + paddingBottom)
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

internal fun tokenMetadataView(context: Context) = TextView(context).apply {
    textSize = 10.5f
    typeface = Typeface.MONOSPACE
    visibility = View.GONE
}

internal fun TextView.bindTokenMetadata(label: String?, palette: MarsPalette) {
    bindOptionalText(label?.takeIf(String::isNotBlank))
    setTextColor(palette.textHint)
}

private fun bodyActionButton(context: Context) = TextView(context).apply {
    textSize = MarsType.BADGE_SP
    gravity = Gravity.CENTER
    val density = resources.displayMetrics.density
    minWidth = (48 * density).toInt()
    minHeight = (48 * density).toInt()
}

private fun TextView.bindCopyBody(body: String?, palette: MarsPalette, onCopy: () -> Unit = {}) {
    val plain = body?.let(ChatCopySanitizer::plainText).orEmpty()
    setTextColor(palette.textSecondary)
    if (plain.isBlank()) {
        bindOptionalText(null)
        tag = null
        setOnClickListener(null)
        return
    }
    if (tag == plain) return
    tag = plain
    bindOptionalText("复制")
    setOnClickListener {
        val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return@setOnClickListener
        clipboard.setPrimaryClip(ClipData.newPlainText("Abel 对话", plain))
        onCopy()
        text = "已复制"
        postDelayed({ if (tag == plain) text = "复制" }, 1_400L)
    }
}

/** Thin orbital progress cue for streaming text. Reduced motion keeps a clear static marker. */
private class StreamingRailView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 1f * density }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeWidth = 2.4f * density }
    private var active = false
    private var tint = 0
    private var phase = 0f
    private var previousFrame = 0L

    fun bind(active: Boolean, tint: Int) {
        if (this.active == active && this.tint == tint) return
        this.active = active
        this.tint = tint
        if (!active) {
            phase = 0f
            previousFrame = 0L
        }
        visibility = if (active) View.VISIBLE else View.GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!active || width <= 0) return
        track.color = HorizonParticleField.safeAlpha(tint, 72)
        marker.color = tint
        val centerY = height / 2f
        canvas.drawLine(0f, centerY, width.toFloat(), centerY, track)
        val span = minOf(width * 0.18f, 28f * density)
        val reducedMotion = !android.animation.ValueAnimator.areAnimatorsEnabled()
        val center = if (reducedMotion) width * 0.5f else width * (0.18f + 0.64f * phase)
        canvas.drawLine(maxOf(0f, center - span / 2f), centerY, minOf(width.toFloat(), center + span / 2f), centerY, marker)
        if (!reducedMotion && isAttachedToWindow && isShown && hasWindowFocus()) {
            val now = android.os.SystemClock.uptimeMillis()
            if (previousFrame != 0L) {
                phase = (phase + (now - previousFrame).coerceAtLeast(0L) / 1_600f).let { if (it > 1f) it - 1f else it }
            }
            previousFrame = now
            postInvalidateOnAnimation()
        }
    }
}

/** 1b. `VOICE_CALL_SUMMARY` folded summary card inserted when a realtime call concludes. */
class MarsVoiceCallSummaryCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val headerRow = LinearLayout(context)
    private val titleView = TextView(context)
    private val durationBadge = TextView(context)
    private val usageView = tokenMetadataView(context)
    private val summaryView = TextView(context)
    private val copyButton = bodyActionButton(context)
    internal val readAloudButton = bodyActionButton(context).apply { visibility = View.GONE }
    private var expanded = false

    init {
        orientation = VERTICAL
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        headerRow.orientation = HORIZONTAL
        headerRow.gravity = Gravity.CENTER_VERTICAL
        titleView.apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        durationBadge.apply {
            textSize = MarsType.BADGE_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        headerRow.addView(durationBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        summaryView.apply {
            textSize = MarsType.CAPTION_SP
            setLineSpacing(0f, 1.2f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setTextIsSelectable(true)
        }
        addView(summaryView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        usageView.maxLines = 1
        usageView.ellipsize = TextUtils.TruncateAt.END
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(usageView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(copyButton)
            addView(readAloudButton)
        }, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        headerRow.setOnClickListener {
            expanded = !expanded
            summaryView.maxLines = if (expanded) Int.MAX_VALUE else 2
        }
    }

    fun bind(durationSeconds: Int?, turnCount: Int, summary: String, palette: MarsPalette, usage: TokenUsageSnapshot? = null) {
        background = MarsDrawables.matteCard(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.VOICE_CALL_SUMMARY))
        elevation = dp(1).toFloat()
        titleView.text = "实时通话小结（${turnCount.coerceAtLeast(0)} 轮）"
        titleView.setTextColor(palette.textPrimary)
        titleView.setCompoundDrawablesRelative(context.marsIcon(R.drawable.horizon_phone_wave, palette.inkSecondary, 18), null, null, null)
        titleView.compoundDrawablePadding = dp(6)
        val seconds = durationSeconds?.coerceAtLeast(0)
        durationBadge.text = seconds?.let { "%02d:%02d".format(it / 60, it % 60) }
        durationBadge.visibility = if (seconds == null) View.GONE else View.VISIBLE
        usageView.bindTokenMetadata(usage?.let(TokenUsageFormatter::formatTotal), palette)
        durationBadge.setTextColor(palette.inkPrimary)
        durationBadge.background = MarsDrawables.badge(context, palette, MarsSemantic.ACCENT)
        summaryView.text = summary
        summaryView.setTextColor(palette.textSecondary)
        copyButton.bindCopyBody(summary, palette)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

/**
 * A foreground control card with progress, steering, self-healing feedback, and trace controls.
 */
class MarsTaskCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val headerRow = LinearLayout(context)
    private val titleView = TextView(context)
    private val detailView = TextView(context)
    private val steeringBadge = TextView(context)
    private val progressBar = ShimmerProgressBarView(context)
    private val statusRow = LinearLayout(context)
    private val statusView = TextView(context)
    private val selfHealHint = TextView(context)
    private val usageView = tokenMetadataView(context)
    private val actionsRow = LinearLayout(context)
    private val traceButton = pillButton()
    private val pauseButton = pillButton()

    private var cardDrawable: MarsCardDrawable? = null
    private var breathing = false
    private var breathStartMs = 0L
    private var reducedMotion = false

    var onToggleTrace: (() -> Unit)? = null
    var onPauseOrResume: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        setWillNotDraw(false)
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        headerRow.orientation = HORIZONTAL
        headerRow.gravity = Gravity.CENTER_VERTICAL
        titleView.apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        headerRow.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        steeringBadge.apply {
            textSize = MarsType.BADGE_SP
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(dp(8), dp(2), dp(8), dp(2))
            visibility = View.GONE
        }
        headerRow.addView(steeringBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        detailView.textSize = MarsType.CAPTION_SP
        addView(detailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(progressBar, LayoutParams(LayoutParams.MATCH_PARENT, dp(4)).apply { topMargin = dp(8) })

        statusRow.orientation = HORIZONTAL
        statusRow.gravity = Gravity.CENTER_VERTICAL
        statusView.apply {
            textSize = MarsType.CAPTION_SP
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        statusRow.addView(statusView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        selfHealHint.apply {
            textSize = MarsType.BADGE_SP
            visibility = View.GONE
        }
        statusRow.addView(selfHealHint, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        addView(statusRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })
        addView(usageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        actionsRow.orientation = HORIZONTAL
        actionsRow.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        traceButton.setOnClickListener { onToggleTrace?.invoke() }
        pauseButton.setOnClickListener { onPauseOrResume?.invoke() }
        actionsRow.addView(traceButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)))
        actionsRow.addView(pauseButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(48)).apply { marginStart = dp(8) })
        addView(actionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }

    fun bind(
        title: String,
        currentStep: Int,
        totalSteps: Int,
        phase: TaskCardPhase,
        statusDetail: String,
        palette: MarsPalette,
        steeringCount: Int = 0,
        usage: TokenUsageSnapshot? = null,
        description: String = "",
        progress: TaskProgressTracker.Snapshot? = null,
    ) {
        val spec = MarsTimelineCardSpec.forTask(phase)
        cardDrawable = MarsDrawables.matteCard(context, palette, spec).also { background = it }
        elevation = dp(1).toFloat()
        breathing = spec.breathing
        if (breathing && breathStartMs == 0L) breathStartMs = SystemClock.uptimeMillis()

        titleView.text = title
        titleView.setTextColor(palette.textPrimary)
        val stepText = if (totalSteps > 0 && !phase.isTerminal) "第 ${currentStep.coerceAtLeast(0)}/$totalSteps 步" else ""
        detailView.text = listOfNotNull(description, progress?.statusText() ?: stepText).filter(String::isNotBlank).joinToString(" · ")
        detailView.setTextColor(palette.textSecondary)
        detailView.visibility = if (detailView.text.isBlank()) View.GONE else View.VISIBLE

        if (steeringCount > 0) {
            steeringBadge.text = "补充×$steeringCount"
            steeringBadge.setTextColor(palette.inkPrimary)
            steeringBadge.setCompoundDrawablesRelative(context.marsIcon(R.drawable.horizon_plus, palette.inkPrimary, 14), null, null, null)
            steeringBadge.compoundDrawablePadding = dp(3)
            steeringBadge.background = MarsDrawables.badge(context, palette, MarsSemantic.ACCENT)
            steeringBadge.visibility = View.VISIBLE
        } else {
            steeringBadge.bindOptionalText(null)
        }

        val fraction = if (progress != null) progress.progressPercent / 100f
            else if (totalSteps > 0) (currentStep.toFloat() / totalSteps.toFloat()).coerceIn(0f, 1f) else 0f
        progressBar.configure(palette.bgSurfaceAlt, palette.accent(spec.semantic), fraction)
        progressBar.visibility = if ((progress != null || totalSteps > 0) && !phase.isTerminal) View.VISIBLE else View.GONE

        statusRow.visibility = if (statusDetail.isBlank()) View.GONE else View.VISIBLE
        statusView.visibility = View.VISIBLE
        if (statusRow.visibility == View.GONE) {
            statusRow.contentDescription = null
            statusView.clearHiddenText()
            selfHealHint.bindOptionalText(null)
        } else {
            statusView.text = statusDetail
        }
        usageView.bindTokenMetadata(usage?.let { formatTaskUsageMetadata(currentStep, it) }, palette)
        statusView.setTextColor(palette.textSecondary)
        selfHealHint.setTextColor(palette.textSecondary)

        stylePill(traceButton, palette, MarsSemantic.NEUTRAL)
        traceButton.bindOptionalText("展开轨迹".takeIf { onToggleTrace != null })
        val pauseAction = MarsTimelineCardSpec.pauseAction(phase, onPauseOrResume != null)
        pauseButton.bindOptionalText(pauseAction)
        stylePill(pauseButton, palette, MarsSemantic.NEUTRAL)
        actionsRow.visibility = if (onToggleTrace != null || pauseAction != null) View.VISIBLE else View.GONE
        if (actionsRow.visibility == View.GONE) actionsRow.contentDescription = null
        invalidate()
    }

    internal fun clearHiddenCopy() {
        contentDescription = null
        titleView.clearHiddenText()
        listOf(detailView, steeringBadge, statusView, selfHealHint, usageView, traceButton, pauseButton)
            .forEach { it.bindOptionalText(null) }
        statusRow.visibility = View.GONE
        statusRow.contentDescription = null
        actionsRow.visibility = View.GONE
        actionsRow.contentDescription = null
    }

    /** Silent visual-only corner flash for ad-jitter self-healing (`MarsFeedbackCue.SILENT_SELF_HEAL`). */
    fun flashSilentSelfHeal(note: String = "已跳过滚动扰动") {
        selfHealHint.text = note
        selfHealHint.visibility = View.VISIBLE
        if (reducedMotion) return
        selfHealHint.alpha = 0f
        ValueAnimator.ofFloat(0f, 1f, 1f, 0f).apply {
            duration = 1_400L
            addUpdateListener { anim ->
                val a = anim.animatedValue as Float
                selfHealHint.alpha = a
                if (a <= 0.01f && anim.animatedFraction > 0.9f) selfHealHint.bindOptionalText(null)
            }
            start()
        }
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (breathing) {
            val alpha = MarsMotion.breathingAlpha(
                SystemClock.uptimeMillis() - breathStartMs,
                MarsMotion.WARNING_BREATHING_PERIOD_MS,
                reducedMotion,
            )
            cardDrawable?.setRailAlpha(alpha)
            if (!reducedMotion) postInvalidateOnAnimation()
        } else {
            cardDrawable?.setRailAlpha(1f)
        }
        super.dispatchDraw(canvas)
    }

    private fun pillButton(): TextView = TextView(context).apply {
        visibility = View.GONE
        textSize = MarsType.CAPTION_SP
        gravity = Gravity.CENTER
        minWidth = dp(64)
        minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(dp(12), dp(4), dp(12), dp(4))
    }

    private fun stylePill(btn: TextView, palette: MarsPalette, semantic: MarsSemantic) {
        btn.setTextColor(palette.ink(semantic))
        btn.background = MarsDrawables.badge(context, palette, semantic)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()

    private class CompactProgressBar(context: Context) : View(context) {
        private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private var fraction = 0f

        fun configure(trackColor: Int, fillColor: Int, progress: Float) {
            trackPaint.color = trackColor
            fillPaint.color = fillColor
            fraction = progress.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            val r = height / 2f
            canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, trackPaint)
            val fillW = width * fraction
            if (fillW > 0f) canvas.drawRoundRect(0f, 0f, fillW, height.toFloat(), r, r, fillPaint)
        }
    }
}

/** 3. `L2_APPROVAL_CARD` inline hardware biometric confirmation card (StrongBox Keystore). */
class MarsL2ApprovalCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val headerRow = LinearLayout(context)
    private val titleView = TextView(context)
    private val riskBadge = TextView(context)
    private val detailView = TextView(context)
    private val buttonRow = LinearLayout(context)
    private val rejectButton = TextView(context)
    private val approveButton = TextView(context)

    var onApproveWithBiometric: (() -> Unit)? = null
    var onReject: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        headerRow.orientation = HORIZONTAL
        headerRow.gravity = Gravity.CENTER_VERTICAL
        titleView.apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        headerRow.addView(titleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        riskBadge.apply {
            text = "安全确认 · 硬件加密"
            contentDescription = "L2 · StrongBox"
            textSize = MarsType.BADGE_SP
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(2), dp(8), dp(2))
        }
        headerRow.addView(riskBadge, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        detailView.apply {
            textSize = MarsType.CAPTION_SP
            setLineSpacing(0f, 1.2f)
        }
        addView(detailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

        buttonRow.orientation = HORIZONTAL
        buttonRow.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        rejectButton.apply {
            text = "不允许"
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            pressFeedback()
            setOnClickListener { onReject?.invoke() }
        }
        approveButton.apply {
            text = "指纹/面容确认"
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            pressFeedback()
            setOnClickListener { onApproveWithBiometric?.invoke() }
        }
        buttonRow.addView(rejectButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        buttonRow.addView(approveButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        addView(buttonRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
    }

    fun bind(actionSummary: String, packageName: String, palette: MarsPalette) {
        background = MarsDrawables.matteCard(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.L2_APPROVAL_CARD))
        elevation = dp(1).toFloat()
        titleView.text = "需要你确认这一步"
        titleView.setTextColor(palette.textPrimary)
        titleView.setCompoundDrawablesRelative(context.marsIcon(R.drawable.horizon_shield, palette.inkWarning, 18), null, null, null)
        titleView.compoundDrawablePadding = dp(6)
        approveButton.setCompoundDrawablesRelative(context.marsIcon(R.drawable.horizon_fingerprint, palette.onFill, 18), null, null, null)
        approveButton.compoundDrawablePadding = dp(6)
        riskBadge.setTextColor(palette.inkWarning)
        riskBadge.background = MarsDrawables.badge(context, palette, MarsSemantic.WARNING)
        detailView.text = "要做的事：$actionSummary\n相关应用：$packageName"
        detailView.setTextColor(palette.textSecondary)
        rejectButton.setTextColor(palette.inkDanger)
        rejectButton.background = MarsDrawables.badge(context, palette, MarsSemantic.DANGER)
        approveButton.setTextColor(palette.onFill)
        approveButton.background = MarsDrawables.capsule(context, palette.accentPrimary)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

/** 5. `STEERING_NOTE_CHIP` compact inline chip inserted when the user steers a running task. */
class MarsSteeringNoteChipView(context: Context) : TextView(context) {
    private val density = resources.displayMetrics.density

    init {
        textSize = MarsType.CAPTION_SP
        maxLines = 2
        ellipsize = TextUtils.TruncateAt.END
        minHeight = dp(MarsDimens.CHIP_HEIGHT_DP)
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(5), dp(12), dp(5))
    }

    fun bind(noteSummary: String, palette: MarsPalette) {
        background = MarsDrawables.forSpec(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.STEERING_NOTE_CHIP))
        bindOptionalText(if (noteSummary.isBlank()) {
            "已补充指令（下一步生效）"
        } else {
            "已补充指令（下一步生效）：$noteSummary"
        })
        setCompoundDrawablesRelative(context.marsIcon(R.drawable.horizon_pin, palette.inkPrimary, 16), null, null, null)
        compoundDrawablePadding = dp(6)
        setTextColor(palette.inkPrimary)
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

/** 6. `SOUL_DIFF_CARD` lightweight diff proposal card for long-term preference evolution. */
class MarsSoulDiffCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val titleView = TextView(context)
    private val removedLine = TextView(context)
    private val addedLine = TextView(context)
    private val actionsRow = LinearLayout(context)
    private val ignoreButton = TextView(context)
    private val adoptButton = TextView(context)

    var onAdopt: (() -> Unit)? = null
    var onIgnore: (() -> Unit)? = null

    init {
        orientation = VERTICAL
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        titleView.apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        removedLine.apply {
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            visibility = View.GONE
        }
        addView(removedLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        addedLine.apply {
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        addView(addedLine, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })

        actionsRow.orientation = HORIZONTAL
        actionsRow.gravity = Gravity.END or Gravity.CENTER_VERTICAL
        ignoreButton.apply {
            textSize = MarsType.CAPTION_SP
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { onIgnore?.invoke() }
        }
        adoptButton.apply {
            textSize = MarsType.CAPTION_SP
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(dp(16), dp(6), dp(16), dp(6))
            setOnClickListener { onAdopt?.invoke() }
        }
        actionsRow.addView(ignoreButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        actionsRow.addView(adoptButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) })
        addView(actionsRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
    }

    fun bind(previousRule: String?, proposedRule: String, palette: MarsPalette) {
        background = MarsDrawables.matteCard(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.SOUL_DIFF_CARD))
        elevation = dp(1).toFloat()
        titleView.text = "记住这条新偏好？"
        ignoreButton.text = "忽略"
        adoptButton.text = "记好了"
        titleView.setTextColor(palette.textPrimary)
        if (!previousRule.isNullOrBlank()) {
            removedLine.text = "- $previousRule"
            removedLine.setTextColor(palette.inkDanger)
            removedLine.setBackgroundColor(MarsColorMath.compositeOver(MarsColorMath.withAlpha(palette.accentDanger, 28), palette.bgSurface))
            removedLine.visibility = View.VISIBLE
        } else {
            removedLine.bindOptionalText(null)
        }
        addedLine.text = "+ $proposedRule"
        addedLine.setTextColor(palette.inkSuccess)
        addedLine.setBackgroundColor(MarsColorMath.compositeOver(MarsColorMath.withAlpha(palette.accentSuccess, 28), palette.bgSurface))

        ignoreButton.setTextColor(palette.textSecondary)
        ignoreButton.background = MarsDrawables.badge(context, palette, MarsSemantic.NEUTRAL)
        adoptButton.setTextColor(palette.onFill)
        adoptButton.background = MarsDrawables.capsule(context, palette.accentPrimary)
        visibility = View.VISIBLE
    }

    internal fun hide() {
        visibility = View.GONE
        contentDescription = null
        listOf(titleView, removedLine, addedLine, ignoreButton, adoptButton).forEach { it.clearHiddenText() }
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

/** Safety block card (`GATE_BLOCK_CARD`): Gate 1 taint interception or physical/hardware-key emergency stop. */
class MarsGateBlockCardView(context: Context) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val titleView = TextView(context)
    private val detailView = TextView(context)

    init {
        orientation = VERTICAL
        val padH = dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        titleView.apply {
            textSize = MarsType.TITLE_SP
            typeface = Typeface.DEFAULT_BOLD
        }
        addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        detailView.apply {
            textSize = MarsType.CAPTION_SP
            setLineSpacing(0f, 1.2f)
        }
        addView(detailView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(4) })
    }

    fun bind(headline: String, reason: String, palette: MarsPalette) {
        background = MarsDrawables.matteCard(context, palette, MarsTimelineCardSpec.forKind(TimelineCardKind.GATE_BLOCK_CARD))
        elevation = dp(1).toFloat()
        titleView.text = headline
        titleView.setTextColor(palette.inkDanger)
        detailView.text = reason
        detailView.setTextColor(palette.textPrimary)
    }

    internal fun hide() {
        visibility = View.GONE
        contentDescription = null
        titleView.clearHiddenText()
        detailView.clearHiddenText()
    }

    private fun dp(value: Int): Int = (value * density + 0.5f).toInt()
}

internal fun formatTaskUsageMetadata(stepCount: Int, usage: TokenUsageSnapshot): String {
    val total = TokenUsageFormatter.formatTotal(usage)
    return if (stepCount > 0) "$stepCount 步 · $total" else total
}

internal class MarsExecutionTraceView(
    context: Context,
    private val disclosure: ExecutionTraceDisclosure = ExecutionTraceDisclosure(),
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val toggle = TextView(context).apply {
        minHeight = (MarsDimens.MIN_TOUCH_TARGET_DP * density).toInt()
        gravity = Gravity.CENTER_VERTICAL
        textSize = MarsType.BADGE_SP
        fontFeatureSettings = MarsType.TABULAR_NUMS
        isFocusable = true
    }
    private val traceBody = OrbitTraceBody(context).apply {
        orientation = VERTICAL
        // The visible toggle carries the summary. Detailed rows are visual progress only.
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private var events = emptyList<ExecutionTraceEvent>()
    private var rendered = emptyList<ExecutionTraceEvent>()
    private var hostVisible = false
    private var terminal = false
    private var usage: Long? = null
    private var palette: MarsPalette? = null

    init {
        orientation = VERTICAL
        addView(toggle, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        addView(traceBody, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        toggle.setOnClickListener {
            disclosure.toggle()
            render()
        }
        clearDisplay()
    }

    fun bind(
        events: List<ExecutionTraceEvent>,
        terminal: Boolean,
        hostVisible: Boolean,
        palette: MarsPalette,
        usage: Long?,
    ) {
        this.events = events
        this.terminal = terminal
        this.hostVisible = hostVisible
        this.usage = usage
        disclosure.bind(terminal)
        if (this.palette != palette) {
            this.palette = palette
            toggle.setTextColor(palette.textPrimary)
            traceBody.invalidate()
            rendered = emptyList()
        }
        render()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == View.VISIBLE) render() else clearDisplay()
    }

    fun clearDisplay() {
        visibility = View.GONE
        contentDescription = null
        toggle.visibility = View.GONE
        toggle.clearHiddenText()
        clearTraceBody()
    }

    private fun clearTraceBody() {
        traceBody.visibility = View.GONE
        traceBody.contentDescription = null
        for (index in 0 until traceBody.childCount) {
            (traceBody.getChildAt(index) as TextView).clearHiddenText()
        }
        traceBody.removeAllViews()
        rendered = emptyList()
    }

    private fun render() {
        if (!hostVisible || events.isEmpty() || (isAttachedToWindow && windowVisibility != View.VISIBLE)) {
            clearDisplay()
            return
        }
        visibility = View.VISIBLE
        toggle.visibility = View.VISIBLE
        val expanded = disclosure.isExpanded
        val accessibilityLabel = if (expanded) "收起执行详情" else "展开执行详情"
        if (toggle.contentDescription != accessibilityLabel) toggle.contentDescription = accessibilityLabel
        val label = if (terminal && !expanded) {
            val elapsed = events.lastOrNull { it.kind == ExecutionTraceKind.DONE }?.elapsedMs
            buildList {
                add("查看执行详情")
                add("共 ${events.size} 条")
                elapsed?.let { add(if (it < 1000) "耗时 ${it}ms" else "耗时 ${it / 1000} 秒") }
                usage?.let { add("$it tokens") }
            }.joinToString(" · ")
        } else accessibilityLabel
        if (toggle.text != label) toggle.text = label

        val visible = disclosure.visibleEvents(events, hostVisible)
        if (visible.isEmpty()) {
            clearTraceBody()
        } else if (rendered != visible) {
            clearTraceBody()
            for (event in visible) {
                val row = TextView(context).apply {
                    text = buildList {
                        add(event.kind.label)
                        add(event.title)
                        event.subagentId?.let { add("#${it.takeLast(6)}") }
                        event.detail?.let(::add)
                        event.elapsedMs?.let { add("${it}ms") }
                    }.joinToString(" · ")
                    textSize = MarsType.BADGE_SP
                    fontFeatureSettings = MarsType.TABULAR_NUMS
                    setTextColor(requireNotNull(palette).textSecondary)
                    val inset = (8 * density).toInt()
                    minHeight = (48 * density + 0.5f).toInt()
                    gravity = Gravity.CENTER_VERTICAL
                    setPaddingRelative(inset + (16 * density).toInt(), inset / 2, inset, inset / 2)
                }
                traceBody.addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
            rendered = visible
            traceBody.visibility = View.VISIBLE
        }
    }

    private inner class OrbitTraceBody(context: Context) : LinearLayout(context) {
        private val railPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = density }
        private val nodePaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val diamond = android.graphics.Path()

        init { setWillNotDraw(false) }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (childCount == 0) return
            val colors = palette ?: return
            val x = if (layoutDirection == View.LAYOUT_DIRECTION_RTL) width - 9f * density else 9f * density
            val first = getChildAt(0)
            val last = getChildAt(childCount - 1)
            val top = first.top + first.height / 2f
            val bottom = last.top + last.height / 2f
            railPaint.color = colors.borderSubtle
            canvas.drawLine(x, top, x, bottom, railPaint)
            for (index in 0 until childCount) {
                val child = getChildAt(index)
                val y = child.top + child.height / 2f
                val status = rendered[index].status
                nodePaint.color = when (status) {
                    ExecutionTraceStatus.RUNNING -> colors.accentPrimary
                    ExecutionTraceStatus.OK -> colors.accentSuccess
                    ExecutionTraceStatus.WARN -> colors.accentWarning
                    ExecutionTraceStatus.BLOCKED -> colors.accentDanger
                }
                if (status == ExecutionTraceStatus.WARN || status == ExecutionTraceStatus.BLOCKED) {
                    val radius = 4f * density
                    diamond.rewind()
                    diamond.moveTo(x, y - radius)
                    diamond.lineTo(x + radius, y)
                    diamond.lineTo(x, y + radius)
                    diamond.lineTo(x - radius, y)
                    diamond.close()
                    nodePaint.style = Paint.Style.FILL
                    canvas.drawPath(diamond, nodePaint)
                } else {
                    nodePaint.style = Paint.Style.FILL
                    canvas.drawCircle(x, y, 2.5f * density, nodePaint)
                    if (status == ExecutionTraceStatus.RUNNING) {
                        nodePaint.style = Paint.Style.STROKE
                        nodePaint.strokeWidth = density
                        canvas.drawCircle(x, y, 4.5f * density, nodePaint)
                    }
                }
            }
        }
    }
}
