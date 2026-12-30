package org.mobileagent.v2.app.quant

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.widget.AdapterView
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.mobileagent.v2.app.ui.widget.Ma60WatchlistCardView
import org.mobileagent.v2.app.ui.widget.Ma60WatchlistEntry
import org.mobileagent.v2.app.ui.widget.MarsCopyFeedback
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.app.ui.theme.MarsThemedSpinnerAdapter
import java.util.Locale

/** Lightweight on-device Quant, Golden Parity, and AI Strategy Diff -> Rhai Sandbox tab view. */
class QuantPanelView(
    private val activity: Activity,
    private val onRunGoldenParity: () -> Unit,
    private val onPickLocalMkb: (datasetId: String) -> Unit,
    private val onRunLocalDualParity: (datasetId: String, symbol: String, script: String) -> Unit,
    private val onRunRhaiSandbox: (datasetId: String, symbol: String, script: String) -> Unit,
    private val onEvictCache: () -> Unit,
    private val onStartAiTuning: (goal: String, datasetId: String, symbol: String) -> Unit = { _, _, _ -> },
    private val onPromoteCandidate: () -> Unit = {},
    private val onDiscardCandidate: () -> Unit = {},
    private val onRollbackStrategy: () -> Unit = {},
    private val onTuningGoalDraftChanged: (String) -> Unit = {},
    private val onRhaiDraftChanged: (String) -> Unit = {},
    private val onLocalDatasetIdDraftChanged: (String) -> Unit = {},
    private val onLocalSymbolDraftChanged: (String) -> Unit = {},
    private val onSelectedTuningDatasetChanged: (String) -> Unit = {},
) {
    private var palette: MarsPalette = MarsThemeController(activity).palette(activity.resources.configuration)
    private var host: FrameLayout? = null
    private var built = false
    private var lastState: QuantPanelState? = null
    private val actionButtons = mutableListOf<Pair<Button, Role>>()

    // Card 1: Golden Parity Gate
    private lateinit var parityButton: Button
    private lateinit var parityBadge: TextView
    private lateinit var parityMetrics: TextView
    private lateinit var parityHashes: TextView

    // Card 2: Local .mkb Streaming Import & Dual Parity
    private lateinit var datasetIdInput: EditText
    private lateinit var symbolInput: EditText
    private lateinit var importButton: Button
    private lateinit var datasetMetaView: TextView
    private lateinit var rhaiInput: EditText
    private lateinit var runDualButton: Button
    private lateinit var runRhaiButton: Button
    private lateinit var rhaiOutput: TextView
    private lateinit var cacheStatusView: TextView

    // Card 3: AI Strategy Tuning & Sandbox Verification
    private lateinit var activeVersionView: TextView
    private lateinit var tuningGoalInput: EditText
    private lateinit var tuningDatasetSpinner: Spinner
    private lateinit var startTuningButton: Button
    private lateinit var tuningStatusView: TextView
    private lateinit var tuningDiffView: TextView
    private lateinit var reviewActionRow: LinearLayout
    private lateinit var promoteButton: Button
    private lateinit var discardButton: Button
    private lateinit var failedActionRow: LinearLayout
    private lateinit var retryTuningButton: Button
    private lateinit var abandonTuningButton: Button
    private lateinit var rollbackButton: Button
    private lateinit var tuningNoticeView: TextView

    private var renderedDatasets: List<String> = emptyList()
    private var restoringViews = false
    private var pendingSpinnerSelection: Int? = null

    fun build(): View {
        val container = FrameLayout(activity)
        host = container
        built = true
        container.addView(buildContent())
        lastState?.let(::render)
        return container
    }

    fun applyPalette(next: MarsPalette) {
        if (next == palette && built) return
        palette = next
        if (!built) return
        val container = host ?: return
        container.removeAllViews()
        container.addView(buildContent())
        lastState?.let(::render)
    }

    private fun buildContent(): View {
        renderedDatasets = emptyList()
        pendingSpinnerSelection = null
        restoringViews = false
        actionButtons.clear()
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(16))
        }

        // Card 1: Golden Parity Gate
        val parityCard = card()
        parityCard.addView(heading("黄金零漂移自检 · Golden Parity Gate"))
        parityCard.addView(
            label(
                "使用内置 assets/quant/golden_ma60.mkb + ma60.rhai 执行 510300.SH MA60 回测与 Rhai 沙盒，逐字符核对 Ubuntu 双端 SHA-256。",
                12f,
            ).apply { setTextColor(palette.textSecondary) },
        )
        parityButton = button("运行端侧黄金零漂移自检", Role.PRIMARY_ACTION) { onRunGoldenParity() }
        parityCard.addView(parityButton)
        parityBadge = label("尚未运行自检", 14f).apply {
            setTypeface(null, Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        parityCard.addView(parityBadge)
        parityMetrics = selectableBox("等待执行…")
        parityCard.addView(parityMetrics)
        parityHashes = selectableBox(
            "预期 Backtest SHA-256:\n${GoldenParityExpected.EXPECTED_BACKTEST_SHA256}\n" +
                "预期 Sandbox SHA-256:\n${GoldenParityExpected.EXPECTED_SANDBOX_SHA256}",
            12f,
        ).apply { typeface = Typeface.MONOSPACE }
        parityCard.addView(parityHashes)
        val copyHashesBtn = label("复制", 12f).apply {
            setPadding(dp(MarsDimens.SPACE_SM), dp(MarsDimens.SPACE_XXS), dp(MarsDimens.SPACE_SM), dp(MarsDimens.SPACE_XXS))
            minimumHeight = dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            gravity = android.view.Gravity.CENTER
            background = MarsDrawables.roundedRect(activity, palette.bgSurfaceAlt, palette.borderSubtle, MarsShape.CAPSULE_RADIUS_DP)
        }
        MarsCopyFeedback.bind(copyHashesBtn, "Golden Parity SHA-256", { parityHashes.text.toString() }, palette, idleLabel = "复制哈希")
        parityCard.addView(copyHashesBtn, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(MarsDimens.SPACE_XXS) })
        body.addView(parityCard)

        val watchlistCard = Ma60WatchlistCardView(activity).apply {
            applyPalette(palette)
            submitEntries(
                listOf(
                    Ma60WatchlistEntry("510300.SH", "沪深300ETF", 3.942, 2.38, "多头排列"),
                    Ma60WatchlistEntry("510500.SH", "中证500ETF", 5.716, -1.14, "回踩 MA60"),
                    Ma60WatchlistEntry("159915.SZ", "创业板ETF", 2.185, 4.82, "强势偏离"),
                ),
                animate = false,
            )
            onSymbolClicked = { entry -> symbolInput.setText(entry.symbol) }
        }
        body.addView(watchlistCard, LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(MarsDimens.SPACE_SM)
        })

        // Card 2: Local .mkb Streaming Import & Dual Parity / Rhai Sandbox
        val localCard = card()
        localCard.addView(heading("本地 .mkb 流式导入与双对账试跑"))
        localCard.addView(label("数据集 ID（仅允许 [a-zA-Z0-9_-]{1,64}）", 13f))
        datasetIdInput = styleInput(EditText(activity).apply {
            setText("etf_daily_ma60")
            hint = "例如 etf_daily_ma60"
            setSingleLine(true)
            watchDraft(onLocalDatasetIdDraftChanged)
        })
        localCard.addView(datasetIdInput)

        importButton = button("导入本地 .mkb（64KB 流式）", Role.SECONDARY_ACTION) {
            val id = datasetIdInput.text.toString().trim()
            if (!DatasetIdValidator.isValid(id)) {
                datasetIdInput.error = "仅允许 1-64 位字母、数字、_ 或 -"
            } else {
                onPickLocalMkb(id)
            }
        }
        localCard.addView(importButton)
        datasetMetaView = selectableBox("尚未导入本地数据集（运行黄金自检后可直接试跑 golden_ma60）")
        localCard.addView(datasetMetaView)

        localCard.addView(label("试跑标的代码", 13f))
        symbolInput = styleInput(EditText(activity).apply {
            setText(GoldenParityExpected.SYMBOL)
            hint = "例如 510300.SH"
            setSingleLine(true)
            watchDraft(onLocalSymbolDraftChanged)
        })
        localCard.addView(symbolInput)

        localCard.addView(label("Rhai 策略表达式（默认与 ma60.rhai 一致，上限 50,000 ops）", 13f))
        rhaiInput = styleInput(EditText(activity).apply {
            setText(QuantPanelState.DEFAULT_RHAI_SCRIPT)
            hint = "例如 last_close() > ma(60)"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            maxLines = 6
            typeface = Typeface.MONOSPACE
            watchDraft(onRhaiDraftChanged)
        })
        localCard.addView(rhaiInput)

        runDualButton = button("MA60 回测 + 沙盒双对账", Role.PRIMARY_ACTION) {
            val id = datasetMetaView.tag as? String ?: datasetIdInput.text.toString().trim()
            val sym = symbolInput.text.toString().trim()
            val script = rhaiInput.text.toString()
            onRunLocalDualParity(id, sym, script)
        }
        localCard.addView(runDualButton)

        val actionRow = LinearLayout(activity)
        runRhaiButton = button("仅沙盒试跑", Role.SECONDARY_ACTION) {
            val id = datasetMetaView.tag as? String ?: GoldenParityExpected.DATASET_ID
            val sym = symbolInput.text.toString().trim()
            val script = rhaiInput.text.toString()
            onRunRhaiSandbox(id, sym, script)
        }
        val evictButton = button("释放原生内存缓存", Role.SECONDARY_ACTION) { onEvictCache() }
        actionRow.addView(runRhaiButton, share())
        actionRow.addView(evictButton, share())
        localCard.addView(actionRow)

        rhaiOutput = selectableBox("等待对账或沙盒执行…", 12f).apply {
            typeface = Typeface.MONOSPACE
        }
        localCard.addView(rhaiOutput)
        cacheStatusView = label("", 12f).apply { setTextColor(palette.textSecondary) }
        localCard.addView(cacheStatusView)
        body.addView(localCard)

        // Card 3: AI Strategy Tuning & Automated Rhai Sandbox Verification
        val tuningCard = card()
        tuningCard.addView(heading("AI 策略调优与沙盒验测"))
        tuningCard.addView(
            label(
                "仅在 Rust Rhai 沙盒内生成与验测候选策略，绝不触碰无障碍执行或 L2 签名；最多自动重试 3 轮，通过后需人工确认才晋级。",
                12f,
            ).apply { setTextColor(palette.textSecondary) },
        )
        activeVersionView = selectableBox("当前激活版本: v1_baseline · 正在读取快照…", 12f)
        tuningCard.addView(activeVersionView)

        val chipsRow = LinearLayout(activity)
        PRESET_GOALS.forEach { (chipLabel, promptText) ->
            chipsRow.addView(
                chipButton(chipLabel) { tuningGoalInput.setText(promptText) },
                share(),
            )
        }
        tuningCard.addView(chipsRow)

        tuningCard.addView(label("调优目标", 13f))
        tuningGoalInput = styleInput(EditText(activity).apply {
            hint = "例如：增加 MA20 与 MA60 趋势过滤，收紧震荡期假突破"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
            maxLines = 4
            watchDraft(onTuningGoalDraftChanged)
        })
        tuningCard.addView(tuningGoalInput)

        tuningCard.addView(label("验测目标数据集", 13f))
        tuningDatasetSpinner = Spinner(activity, Spinner.MODE_DROPDOWN).apply {
            minimumHeight = dp(48)
            contentDescription = "验测目标数据集"
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (restoringViews) return
                    val expected = pendingSpinnerSelection
                    if (expected != null) {
                        if (position != expected) return
                        pendingSpinnerSelection = null
                    }
                    val chosen = renderedDatasets.getOrNull(position) ?: return
                    onSelectedTuningDatasetChanged(chosen)
                }

                override fun onNothingSelected(parent: AdapterView<*>?) = Unit
            }
        }
        updateDatasetSpinner(listOf(GoldenParityExpected.DATASET_ID), GoldenParityExpected.DATASET_ID)
        tuningCard.addView(tuningDatasetSpinner)

        startTuningButton = button("发起 AI 调优并沙盒验测", Role.PRIMARY_ACTION) {
            triggerAiTuning()
        }
        tuningCard.addView(startTuningButton)

        tuningStatusView = selectableBox("尚未发起 AI 调优", 13f).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        tuningCard.addView(tuningStatusView)

        tuningDiffView = selectableBox("", 12f).apply {
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
        }
        tuningCard.addView(tuningDiffView)

        reviewActionRow = LinearLayout(activity).apply { visibility = View.GONE }
        promoteButton = button("采用此版本", Role.PRIMARY_ACTION) { onPromoteCandidate() }
        discardButton = button("丢弃", Role.DANGER_ACTION) { onDiscardCandidate() }
        reviewActionRow.addView(promoteButton, share())
        reviewActionRow.addView(discardButton, share())
        tuningCard.addView(reviewActionRow)

        failedActionRow = LinearLayout(activity).apply { visibility = View.GONE }
        retryTuningButton = button("重新调优", Role.SECONDARY_ACTION) { triggerAiTuning() }
        abandonTuningButton = button("放弃", Role.DANGER_ACTION) { onDiscardCandidate() }
        failedActionRow.addView(retryTuningButton, share())
        failedActionRow.addView(abandonTuningButton, share())
        tuningCard.addView(failedActionRow)

        rollbackButton = button("回退上一版本", Role.SECONDARY_ACTION) { onRollbackStrategy() }.apply {
            isEnabled = false
            styleActionButton(this, Role.SECONDARY_ACTION)
        }
        tuningCard.addView(rollbackButton)

        tuningNoticeView = label("", 12f).apply { setTextColor(palette.inkPrimary) }
        tuningCard.addView(tuningNoticeView)
        body.addView(tuningCard)

        return ScrollView(activity).apply { addView(body) }
    }

    private fun triggerAiTuning() {
        val goal = tuningGoalInput.text.toString().trim()
        if (goal.isEmpty()) {
            tuningGoalInput.error = "请输入调优目标或点击上方快捷建议"
            return
        }
        val selectedDataset = (tuningDatasetSpinner.selectedItem as? String)
            ?.takeIf { it.isNotBlank() }
            ?: GoldenParityExpected.DATASET_ID
        val sym = symbolInput.text.toString().trim().ifEmpty { GoldenParityExpected.SYMBOL }
        onStartAiTuning(goal, selectedDataset, sym)
    }

    private fun updateDatasetSpinner(datasets: List<String>, selectedDatasetId: String) {
        val dropdown = palette.dropdownColors()
        tuningDatasetSpinner.backgroundTintList = ColorStateList.valueOf(dropdown.itemText)
        tuningDatasetSpinner.setPopupBackgroundDrawable(MarsLegacyPanelStyler.dropdownPopupBackground(activity, palette))
        val targetIndex = datasets.indexOf(selectedDatasetId).takeIf { it >= 0 } ?: 0
        restoringViews = true
        try {
            if (datasets != renderedDatasets) {
                renderedDatasets = datasets
                tuningDatasetSpinner.adapter = MarsThemedSpinnerAdapter(
                    activity,
                    datasets,
                    palette = palette,
                    selectedIndex = { tuningDatasetSpinner.selectedItemPosition },
                )
                pendingSpinnerSelection = targetIndex
                tuningDatasetSpinner.setSelection(targetIndex, false)
            } else if (tuningDatasetSpinner.selectedItemPosition != targetIndex) {
                pendingSpinnerSelection = targetIndex
                tuningDatasetSpinner.setSelection(targetIndex, false)
            }
        } finally {
            restoringViews = false
        }
    }

    private fun EditText.watchDraft(onChanged: (String) -> Unit) {
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (restoringViews) return
                onChanged(s?.toString().orEmpty())
            }
        })
    }

    private fun restoreTextIfDifferent(editText: EditText, value: String) {
        if (editText.text?.toString() == value) return
        restoringViews = true
        try {
            editText.setText(value)
            editText.setSelection(value.length)
        } finally {
            restoringViews = false
        }
    }

    fun render(state: QuantPanelState) {
        lastState = state
        parityButton.isEnabled = !state.parityRunning
        importButton.isEnabled = !state.importRunning
        runDualButton.isEnabled = !state.sandboxRunning
        runRhaiButton.isEnabled = !state.sandboxRunning
        refreshActionButtons()

        // Card 1
        when {
            state.parityRunning -> styleBadge(MarsSemantic.ACCENT, "正在执行流式导入与比特级对账…")
            state.parityError != null -> {
                styleBadge(MarsSemantic.DANGER, "FAIL · 执行异常")
                parityMetrics.text = state.parityError
            }
            state.parityReport != null -> {
                val report = state.parityReport
                if (report.passed) {
                    styleBadge(MarsSemantic.SUCCESS, "PASS · 与 Ubuntu 比特级零漂移")
                } else {
                    styleBadge(MarsSemantic.DANGER, "FAIL · 哈希不匹配 (${report.mismatchDetail})")
                }
                val bt = report.backtest
                parityMetrics.text = String.format(
                    Locale.US,
                    "标的: %s  ·  有效 K 线: %d  ·  停牌跳过: %d\n" +
                        "总收益: %.4f%%  ·  最大回撤: %.4f%%  ·  夏普: %.4f\n" +
                        "成交笔数: %d  ·  胜率: %.1f%%  ·  终值净值: %.4f 元\n" +
                        "沙盒信号: %s (%.2f, ops=%d)  ·  耗时: %d ms",
                    bt.symbol,
                    bt.barsEvaluated,
                    bt.skippedInvalidBars,
                    bt.totalReturnPct,
                    bt.maxDrawdownPct,
                    bt.sharpeRatio,
                    bt.tradeCount,
                    bt.winRatePct,
                    bt.finalEquityYuan,
                    if (report.sandbox.signalActive) "ACTIVE" else "INACTIVE",
                    report.sandbox.signal,
                    report.sandbox.opsUsed,
                    report.elapsedMs,
                )
                parityHashes.text = buildString {
                    append("Backtest [").append(if (report.backtestMatched) "MATCH" else "DIFF").append("]\n")
                    append("  实测: ").append(report.actualBacktestSha256).append('\n')
                    append("  预期: ").append(report.expectedBacktestSha256).append('\n')
                    append("Sandbox  [").append(if (report.sandboxMatched) "MATCH" else "DIFF").append("]\n")
                    append("  实测: ").append(report.actualSandboxSha256).append('\n')
                    append("  预期: ").append(report.expectedSandboxSha256)
                }
            }
        }

        // Card 2
        datasetMetaView.tag = state.activeDatasetId
        when {
            state.importRunning -> datasetMetaView.text = "正在以 64KB 恒定缓冲流式导入并校验 CRC32…"
            state.importError != null -> datasetMetaView.text = "导入失败 · ${state.importError}"
            state.datasetMeta != null -> {
                val m = state.datasetMeta
                datasetMetaView.text =
                    "已验证注册: ${m.datasetId} (${m.freq}/${m.layout})\n" +
                    "标的数: ${m.numSymbols} [${m.symbols.joinToString(", ")}]  ·  K 线数: ${m.numBars}\n" +
                    "大小: ${m.fileBytes} B  ·  CRC32: 0x${m.payloadCrc32.toString(16).padStart(8, '0')}"
                if (symbolInput.text.isNullOrBlank() && m.symbols.isNotEmpty()) {
                    symbolInput.setText(m.symbols.first())
                }
            }
        }

        when {
            state.sandboxRunning -> rhaiOutput.text = "正在执行本地 MA60 回测与 Rhai 沙盒…"
            state.sandboxError != null -> rhaiOutput.text = "执行拦截/失败 · ${state.sandboxError}"
            state.localBacktestResult != null && state.sandboxResult != null -> {
                val bt = state.localBacktestResult
                val sb = state.sandboxResult
                rhaiOutput.text = String.format(
                    Locale.US,
                    "标的: %s · 有效K线: %d · 停牌跳过: %d · 耗时: %d ms\n" +
                        "收益: %.4f%% · 回撤: %.4f%% · 笔数: %d · 终值: %.4f 元\n" +
                        "信号: %.1f (%s) · ops_used: %d\n" +
                        "backtest_parity_sha256:\n%s\n" +
                        "sandbox_parity_sha256:\n%s",
                    bt.symbol,
                    bt.barsEvaluated,
                    bt.skippedInvalidBars,
                    state.localElapsedMs ?: 0L,
                    bt.totalReturnPct,
                    bt.maxDrawdownPct,
                    bt.tradeCount,
                    bt.finalEquityYuan,
                    sb.signal,
                    if (sb.signalActive) "BUY/DEFEND" else "FLAT",
                    sb.opsUsed,
                    bt.paritySha256,
                    sb.paritySha256,
                )
            }
            state.sandboxResult != null -> {
                val sb = state.sandboxResult
                rhaiOutput.text = String.format(
                    Locale.US,
                    "信号输出: %.4f (%s)  ·  ops_used: %d  ·  耗时: %d us\nsandbox_parity_sha256:\n%s",
                    sb.signal,
                    if (sb.signalActive) "BUY/DEFEND" else "FLAT",
                    sb.opsUsed,
                    sb.elapsedMicros,
                    sb.paritySha256,
                )
            }
        }
        cacheStatusView.text = state.cacheStatus.orEmpty()

        // Restore user-edited drafts with re-entrancy protection (no cursor jump when unchanged).
        restoreTextIfDifferent(datasetIdInput, state.localDatasetIdDraft)
        restoreTextIfDifferent(symbolInput, state.localSymbolDraft)
        restoreTextIfDifferent(rhaiInput, state.rhaiDraft)
        restoreTextIfDifferent(tuningGoalInput, state.tuningGoalDraft)

        // Card 3: AI Strategy Tuning & Sandbox Verification
        updateDatasetSpinner(state.availableDatasets, state.selectedTuningDatasetId)
        activeVersionView.text = "当前激活版本: ${state.activeVersionId}  ·  历史快照: ${state.snapshotCount}"

        val tuning = state.tuningState
        val isTuningRunning = tuning is TuningState.Running
        startTuningButton.isEnabled = !isTuningRunning
        rollbackButton.isEnabled = !isTuningRunning && state.previousVersionId != null
        rollbackButton.text = state.previousVersionId?.let { "回退上一版本 ($it)" } ?: "回退上一版本（暂无历史）"
        refreshActionButtons()

        when (tuning) {
            TuningState.Idle -> {
                tuningStatusView.text = "就绪：输入调优目标后点击发起，AI 生成候选脚本将自动进入 Rust 沙盒验测。"
                tuningStatusView.setTextColor(palette.textPrimary)
                tuningDiffView.visibility = View.GONE
                reviewActionRow.visibility = View.GONE
                failedActionRow.visibility = View.GONE
            }
            is TuningState.Running -> {
                tuningStatusView.text = buildString {
                    append(tuning.phase)
                    tuning.lastFailureReason?.let {
                        append("\n上一轮拦截/重试原因: ").append(it)
                    }
                }
                tuningStatusView.setTextColor(palette.inkPrimary)
                tuningDiffView.visibility = View.GONE
                reviewActionRow.visibility = View.GONE
                failedActionRow.visibility = View.GONE
            }
            is TuningState.ReadyForReview -> {
                val oldSig = tuning.baselineSandbox?.let {
                    "${if (it.signalActive) "DEFEND" else "FLAT"} (ops=${it.opsUsed})"
                } ?: "—"
                val newSig = "${if (tuning.candidateSandbox.signalActive) "DEFEND" else "FLAT"} (ops=${tuning.candidateSandbox.opsUsed})"
                tuningStatusView.text = buildString {
                    append("验测通过（第 ${tuning.attempt} 轮）· 等待人工采用\n")
                    append("变更说明: ").append(tuning.summary).append('\n')
                    append("数据集: ").append(tuning.datasetId).append(" / ").append(tuning.symbol).append('\n')
                    append("沙盒信号对比: ").append(oldSig).append(" → ").append(newSig).append('\n')
                    append("变更行数: +").append(tuning.diff.addedLines).append(" / -").append(tuning.diff.removedLines)
                    if (tuning.totalTokensUsed > 0L) {
                        append("  ·  Token: ").append(tuning.totalTokensUsed)
                    }
                    tuning.backtestResult?.let { bt ->
                        append(
                            String.format(
                                Locale.US,
                                "\n基准回测参考: 收益 %.2f%% · 回撤 %.2f%% · 笔数 %d",
                                bt.totalReturnPct,
                                bt.maxDrawdownPct,
                                bt.tradeCount,
                            ),
                        )
                    }
                    append("\n新 sandboxParitySha256:\n").append(tuning.candidateSandbox.paritySha256)
                }
                tuningStatusView.setTextColor(palette.inkSuccess)
                tuningDiffView.text = tuning.diff.unifiedText
                tuningDiffView.visibility = View.VISIBLE
                reviewActionRow.visibility = View.VISIBLE
                failedActionRow.visibility = View.GONE
            }
            is TuningState.Failed -> {
                tuningStatusView.text = buildString {
                    if (tuning.budgetExhausted) {
                        append("已触发预算熔断（第 ${tuning.attemptsTried}/${tuning.maxAttempts} 轮）\n")
                    } else {
                        append("调优未通过（共尝试 ${tuning.attemptsTried}/${tuning.maxAttempts} 轮）\n")
                    }
                    append("最终原因: ").append(tuning.lastFailureReason)
                    if (tuning.history.isNotEmpty()) {
                        append("\n尝试记录:\n").append(tuning.history.joinToString("\n"))
                    }
                }
                tuningStatusView.setTextColor(palette.inkDanger)
                tuningDiffView.visibility = View.GONE
                reviewActionRow.visibility = View.GONE
                failedActionRow.visibility = View.VISIBLE
            }
        }
        tuningNoticeView.text = state.tuningNotice.orEmpty()
    }

    private fun styleBadge(semantic: MarsSemantic, text: String) {
        parityBadge.text = text
        parityBadge.setTextColor(palette.ink(semantic))
        parityBadge.background = MarsDrawables.roundedRect(
            activity, palette.badgeContainer(semantic), palette.accent(semantic), 6,
        )
    }

    private fun styleInput(input: EditText): EditText = input.apply {
        setTextColor(palette.textPrimary)
        setHintTextColor(palette.textHint)
        background = MarsLegacyPanelStyler.inputBackground(activity, palette)
    }

    private fun refreshActionButtons() {
        actionButtons.forEach { (button, role) -> styleActionButton(button, role) }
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
            palette, MarsLegacyPanelStyler.rounded(activity, fill, stroke, 6),
        )
        button.setTextColor(ink)
    }

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP), dp(MarsDimens.CARD_PADDING_H_DP), dp(MarsDimens.CARD_PADDING_V_DP))
        background = MarsDrawables.roundedRect(activity, palette.surfaceElevated, palette.borderSubtle, MarsShape.CARD_RADIUS_DP)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(MarsDimens.SPACE_SM) }
    }

    private fun heading(text: String) = label(text, 16f).apply {
        setTypeface(null, Typeface.BOLD)
        setPadding(0, dp(2), 0, dp(6))
    }

    private fun label(text: String, size: Float = 14f) = TextView(activity).apply {
        this.text = text
        textSize = size
        setTextColor(palette.textPrimary)
    }

    private fun selectableBox(text: String, size: Float = 13f) = label(text, size).apply {
        setPadding(dp(8), dp(6), dp(8), dp(6))
        setTextIsSelectable(true)
        background = MarsDrawables.roundedRect(activity, palette.bgSurfaceAlt, palette.borderSubtle, 5)
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(6)
            bottomMargin = dp(4)
        }
    }

    private fun button(title: String, role: Role, onClick: () -> Unit) = Button(activity).apply {
        text = title
        isAllCaps = false
        MarsLegacyPanelStyler.mark(this, role)
        actionButtons += this to role
        styleActionButton(this, role)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(6)
            bottomMargin = dp(4)
        }
    }

    private fun chipButton(title: String, onClick: () -> Unit) = Button(activity).apply {
        text = title
        textSize = 11f
        isAllCaps = false
        minHeight = 0
        minimumHeight = 0
        minWidth = 0
        minimumWidth = 0
        setTextColor(palette.inkPrimary)
        background = MarsDrawables.roundedRect(activity, palette.surfaceContainer, palette.borderSubtle, 14)
        setPadding(dp(6), dp(5), dp(6), dp(5))
        setOnClickListener { onClick() }
    }

    private fun share() = LinearLayout.LayoutParams(0, -2, 1f).apply {
        marginStart = dp(2)
        marginEnd = dp(2)
        topMargin = dp(6)
    }

    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()

    private companion object {
        val PRESET_GOALS = listOf(
            "收紧回撤过滤" to "收紧回撤过滤：要求最新收盘价同时高于 MA20 与 MA60，且 MA20 高于 MA60 才维持防守持仓",
            "调整均线周期" to "调整均线周期对比：增加 MA20 与 MA60 双均线趋势确认，避免单均线反复锯齿",
            "防假突破阈值" to "增加防假突破过滤：要求最新收盘价高于 MA60 至少 1% 且 bar_count() >= 60",
        )
    }
}
