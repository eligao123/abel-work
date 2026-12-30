package org.mobileagent.v2.app.offline

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.location.LocationManager
import android.location.LocationListener
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.*
import org.mobileagent.v2.app.model.LocalModelCategory
import org.mobileagent.v2.app.model.LocalModelPackageManager
import org.mobileagent.v2.app.offline.llm.OfflineLlmConfig
import org.mobileagent.v2.app.offline.llm.OfflineLlmLifecycleManager
import org.mobileagent.v2.app.offline.llm.OfflineLlmRuntimeState
import org.mobileagent.v2.app.offline.llm.toOfflineLlmConfig
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.marsnative.CoordinateDto
import org.mobileagent.v2.marsnative.KbHitDto
import org.mobileagent.v2.marsnative.OfflineNativeException
import org.mobileagent.v2.marsnative.RescueCategoryDto
import java.io.File
import java.util.concurrent.Executors

/** Compact offline-first emergency toolkit usable in both app flavors. */
class EmergencyPanelView(
    context: Context,
    private val palette: MarsPalette = MarsThemeTokens.EYE_CARE_DARK,
    private val requestLocation: () -> Unit = {},
    private val onImportKnowledgeDb: (() -> Unit)? = null,
) : ScrollView(context) {
    private val input = EditText(context)
    private val bearingInput = EditText(context)
    private val distanceInput = EditText(context)
    private val gpxInput = EditText(context)
    private val output = TextView(context)
    private val kbStatusLine = TextView(context)
    private val kbQuery = EditText(context)
    private val kbFeedback = TextView(context)
    private val resultsContainer = LinearLayout(context)
    private val llmHeader = TextView(context)
    private val llmPanel = LinearLayout(context)
    private val llmStatusDetail = TextView(context)
    private val llmLoadButton = Button(context)
    private val llmAnswerSwitch = Switch(context)
    private val llmGenerateButton = Button(context)
    private val llmStopButton = Button(context)
    private val llmAnswerHeader = TextView(context)
    private val llmWarningBanner = TextView(context)
    private val llmAnswerView = TextView(context)
    private val llmCitationsContainer = LinearLayout(context)
    private val llmManager: OfflineLlmLifecycleManager by lazy {
        OfflineLlmLifecycleManager.shared(context.applicationContext ?: context)
    }
    private val localModelManager: LocalModelPackageManager by lazy {
        LocalModelPackageManager(context.applicationContext ?: context)
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "mars-emergency-io").apply { isDaemon = true }
    }
    @Volatile private var closed = false
    @Volatile private var searchGeneration = 0
    @Volatile private var llmCancelled = false
    @Volatile private var llmGeneration = 0
    private var nav: OfflineRescueController? = null
    private var kb: OfflineKbFacade? = null
    private var position: CoordinateDto? = null
    private var hasSearched = false
    private var lastKbNotice: String? = null
    private var llmExpanded = false
    private var llmAnswerWithKb = true
    private var navExpanded = false
    private lateinit var navBody: LinearLayout
    private lateinit var navHeader: TextView
    private var lastLlmState: OfflineLlmRuntimeState = OfflineLlmRuntimeState.NotInstalled
    private var lastLlmConfig: OfflineLlmConfig? = null

    init {
        isFillViewport = true
        val column = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(12), dp(16), dp(20)); setBackgroundColor(palette.bgCanvas) }
        addView(column)
        column.addView(TextView(context).apply { text = "离线应急工具"; textSize = 22f; setTextColor(palette.textPrimary); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        val reducedMotion = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        val matte = MarsMatteSurfacePolicy.resolve(palette, reducedMotion = reducedMotion)
        val strokePx = (matte.strokeWidthDp * resources.displayMetrics.density).toInt().coerceAtLeast(1)
        val cardRadiusPx = dp(MarsShape.CARD_RADIUS_DP).toFloat()
        val kbCard = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = GradientDrawable().apply { setColor(matte.surfaceColor); setStroke(strokePx, matte.borderColor); cornerRadius = cardRadiusPx } }
        column.addView(kbCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        kbCard.addView(TextView(context).apply { text = "离线急救百科"; textSize = 17f; setTextColor(palette.textPrimary); setTypeface(typeface, android.graphics.Typeface.BOLD) })
        kbStatusLine.apply {
            text = "正在检查急救百科库…"
            textSize = 12f
            setTextColor(palette.textSecondary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(0, dp(4), 0, 0)
        }
        kbCard.addView(kbStatusLine, LinearLayout.LayoutParams(-1, -2))
        kbCard.addView(buildTopicChips(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        kbQuery.apply {
            hint = "搜急救词，如：止血、CPR"
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            minHeight = dp(48)
        }
        kbCard.addView(kbQuery, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(kbCard, "搜索百科", Role.PRIMARY_ACTION) { searchKnowledge(kbQuery.text.toString()) }
        kbFeedback.apply {
            textSize = 14f
            setTextColor(palette.textSecondary)
            setPadding(0, dp(8), 0, 0)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
        }
        kbCard.addView(kbFeedback, LinearLayout.LayoutParams(-1, -2))
        resultsContainer.orientation = LinearLayout.VERTICAL
        kbCard.addView(resultsContainer, LinearLayout.LayoutParams(-1, -2))
        buildLlmSection(kbCard)
        if (onImportKnowledgeDb != null) {
            row(kbCard, "导入本地百科库 (.db)", Role.SECONDARY_ACTION) { onImportKnowledgeDb.invoke() }
        }
        showKbFeedback("正在检查离线资源…", palette.textSecondary)

        val navCard = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)); background = GradientDrawable().apply { setColor(matte.surfaceColor); setStroke(strokePx, matte.borderColor); cornerRadius = cardRadiusPx } }
        column.addView(navCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        navHeader = TextView(context).apply {
            textSize = 16f
            setTextColor(palette.textPrimary)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleNavSection() }
        }
        navCard.addView(navHeader, LinearLayout.LayoutParams(-1, -2))
        navBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        navCard.addView(navBody, LinearLayout.LayoutParams(-1, -2))
        updateNavHeader()
        input.hint = "粘贴 DD / DM / DMS 坐标串"
        input.setSingleLine(false); input.minHeight = dp(52); input.setTextColor(palette.textPrimary); input.setHintTextColor(palette.textHint); input.fontFeatureSettings = MarsType.TABULAR_NUMS
        navBody.addView(input, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(navBody, "获取当前位置") { acquirePosition() }
        row(navBody, "解析并添加航点") {
            runAction {
                val point = requireNotNull(nav) { "原生离线导航暂不可用" }.parseCoordinate(input.text.toString())
                nav!!.appendWaypoint(point, "航点 ${nav!!.route.size + 1}")
                status("已添加 ${nav!!.route.size} 个航点：${OfflineRescueController.formatCoordinate(point)}")
            }
        }
        bearingInput.hint = "方位角（度，北为 0，顺时针）"
        bearingInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL or android.text.InputType.TYPE_NUMBER_FLAG_SIGNED
        bearingInput.minHeight = dp(48); bearingInput.setTextColor(palette.textPrimary); bearingInput.setHintTextColor(palette.textHint); bearingInput.fontFeatureSettings = MarsType.TABULAR_NUMS
        bearingInput.setText("90")
        distanceInput.hint = "距离（米）"
        distanceInput.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        distanceInput.minHeight = dp(48); distanceInput.setTextColor(palette.textPrimary); distanceInput.setHintTextColor(palette.textHint); distanceInput.fontFeatureSettings = MarsType.TABULAR_NUMS
        distanceInput.setText("1000")
        navBody.addView(bearingInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        navBody.addView(distanceInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(navBody, "按输入方位与距离生成航点") { runAction {
            val origin = position ?: nav!!.parseCoordinate(input.text.toString())
            val bearing = bearingInput.text.toString().toDoubleOrNull() ?: throw IllegalArgumentException("请输入有效方位角")
            val meters = distanceInput.text.toString().toDoubleOrNull() ?: throw IllegalArgumentException("请输入有效距离")
            nav!!.generateWaypoint(origin, bearing, meters, "推算航点")
            status("已生成航点：${OfflineRescueController.formatCoordinate(CoordinateDto(nav!!.route.last().lat, nav!!.route.last().lon))}")
        } }
        row(navBody, "反向返程路书") { runAction { nav!!.reverseRoute(); status("返程路书已反向：${nav!!.route.size} 个航点") } }
        row(navBody, "离线引导 / 最近救援点") { runAction {
            val here = position ?: nav!!.parseCoordinate(input.text.toString())
            val guidance = nav!!.guidance(here)
            val target = nav!!.route[guidance.targetWaypointIndex.toInt()]
            val pois = nav!!.nearbyRescue(here, RescueCategoryDto.ALL, 3)
            status(OfflineRescueController.guidanceMessage(guidance, target) + if (pois.isEmpty()) "\n本地暂无救援 POI 数据" else "\n附近：" + pois.joinToString("、") { "${it.name}（${it.distanceM.toInt()}米）" })
        } }
        gpxInput.hint = "粘贴 GPX XML 导入已有路书"
        gpxInput.minHeight = dp(72)
        gpxInput.setTextColor(palette.textPrimary)
        gpxInput.setHintTextColor(palette.textHint)
        navBody.addView(gpxInput, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        row(navBody, "导入 GPX") { runAction { nav!!.importGpx(gpxInput.text.toString()); status("已导入 ${nav!!.route.size} 个航点") } }
        row(navBody, "导出 GPX 到结果区") { runAction { status(nav!!.exportGpx()) } }

        output.apply { text = "正在检查离线资源…"; textSize = 14f; fontFeatureSettings = MarsType.TABULAR_NUMS; setTextColor(palette.textSecondary); setPadding(0, dp(12), 0, 0); setTextIsSelectable(true) }
        column.addView(output, LinearLayout.LayoutParams(-1, -2))
        MarsLegacyPanelStyler.apply(this, palette)
        refreshResources()
        refreshLlmStatus()
    }

    private fun buildTopicChips(): HorizontalScrollView {
        val strip = HorizontalScrollView(context).apply {
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(20))
            isScrollbarFadingEnabled = true
            clipToPadding = false
            setPadding(0, 0, dp(16), 0)
        }
        val chips = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            clipToPadding = false
            setPadding(0, 0, dp(16), 0)
        }
        listOf("止血", "CPR", "失温", "净水", "地震", "烧烫伤").forEachIndexed { index, topic ->
            val chip = Button(context).apply {
                text = topic
                minWidth = dp(48)
                minHeight = dp(48)
                isAllCaps = false
                textSize = 14f
                maxLines = 1
                setTextColor(palette.textPrimary)
                fontFeatureSettings = MarsType.TABULAR_NUMS
                MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
                setOnClickListener {
                    kbQuery.setText(topic)
                    kbQuery.setSelection(kbQuery.text.length)
                    searchKnowledge(topic)
                }
            }
            chips.addView(
                chip,
                LinearLayout.LayoutParams(-2, -2).apply {
                    if (index < 5) marginEnd = dp(8) else marginEnd = dp(16)
                    topMargin = dp(4)
                    bottomMargin = dp(4)
                },
            )
        }
        strip.addView(chips, FrameLayout.LayoutParams(-2, -2))
        return strip
    }

    private fun searchKnowledge(rawQuery: String) {
        if (closed) return
        val query = rawQuery.trim()
        val generation = ++searchGeneration
        if (query.isEmpty()) {
            hasSearched = false
            resultsContainer.removeAllViews()
            showKbFeedback("请输入关键词，或点选上方快捷主题开始检索离线百科。", palette.textSecondary)
            return
        }
        hasSearched = true
        lastKbNotice = null
        resultsContainer.removeAllViews()
        showKbFeedback("正在检索离线百科…", palette.textSecondary)
        ioExecutor.execute {
            val outcome = runCatching {
                val store = kb ?: throw IllegalStateException("kb_missing")
                store.search(query, 10)
            }
            mainHandler.post {
                if (closed || generation != searchGeneration) return@post
                outcome.onSuccess { hits ->
                    if (hits.isEmpty()) {
                        resultsContainer.removeAllViews()
                        showKbFeedback("本地百科没有匹配结果，请尝试更短关键词或导入更新的百科库。", palette.textSecondary)
                    } else {
                        kbFeedback.visibility = View.GONE
                        renderKbHits(hits)
                    }
                }.onFailure { error ->
                    resultsContainer.removeAllViews()
                    showKbFeedback(kbErrorMessage(error), palette.inkDanger)
                }
            }
        }
    }

    private fun buildLlmSection(parent: LinearLayout) {
        llmHeader.apply {
            textSize = 14f
            setTextColor(palette.textPrimary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(8), dp(4), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleLlmSection() }
        }
        parent.addView(llmHeader, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        llmPanel.orientation = LinearLayout.VERTICAL
        llmPanel.visibility = View.GONE
        parent.addView(llmPanel, LinearLayout.LayoutParams(-1, -2))

        llmStatusDetail.apply {
            textSize = 12f
            setTextColor(palette.textSecondary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(0, dp(4), 0, dp(4))
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
        }
        llmPanel.addView(llmStatusDetail, LinearLayout.LayoutParams(-1, -2))

        llmLoadButton.apply {
            text = "加载本地模型"
            minWidth = dp(48)
            minHeight = dp(48)
            isAllCaps = false
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { toggleLlmLoad() }
        }
        llmPanel.addView(llmLoadButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        llmAnswerSwitch.apply {
            text = "结合本地百科归纳（仅本机）"
            textSize = 14f
            setTextColor(palette.textPrimary)
            minHeight = dp(48)
            isChecked = true
            setOnCheckedChangeListener { _, checked -> llmAnswerWithKb = checked }
        }
        llmPanel.addView(llmAnswerSwitch, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        llmGenerateButton.apply {
            text = "生成离线归纳"
            minWidth = dp(48)
            minHeight = dp(48)
            isAllCaps = false
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { startEncyclopediaAnswer() }
        }
        llmPanel.addView(llmGenerateButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        llmStopButton.apply {
            text = "停止生成"
            minWidth = dp(48)
            minHeight = dp(48)
            isAllCaps = false
            isEnabled = false
            MarsLegacyPanelStyler.mark(this, Role.SECONDARY_ACTION)
            setOnClickListener { stopEncyclopediaAnswer() }
        }
        llmPanel.addView(llmStopButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })

        llmAnswerHeader.apply {
            text = "等待生成：输入关键词后点击「生成离线归纳」"
            textSize = 12f
            setTextColor(palette.textSecondary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setPadding(0, dp(6), 0, 0)
        }
        llmPanel.addView(llmAnswerHeader, LinearLayout.LayoutParams(-1, -2))

        llmWarningBanner.apply {
            textSize = 13f
            setTextColor(palette.inkWarning)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            minHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(palette.bgSurfaceAlt)
                setStroke(dp(1).coerceAtLeast(1), palette.inkWarning)
                cornerRadius = dp(8).toFloat()
            }
        }
        llmPanel.addView(llmWarningBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        llmAnswerView.apply {
            textSize = 14f
            setTextColor(palette.textPrimary)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextIsSelectable(true)
            minHeight = dp(48)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(palette.bgSurfaceAlt)
                setStroke(dp(1).coerceAtLeast(1), palette.borderSubtle)
                cornerRadius = dp(8).toFloat()
            }
        }
        llmPanel.addView(llmAnswerView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })

        llmCitationsContainer.orientation = LinearLayout.VERTICAL
        llmPanel.addView(llmCitationsContainer, LinearLayout.LayoutParams(-1, -2))
        updateLlmHeader(OfflineLlmRuntimeState.NotInstalled)
    }

    private fun toggleLlmSection() {
        llmExpanded = !llmExpanded
        llmPanel.visibility = if (llmExpanded) View.VISIBLE else View.GONE
        updateLlmHeader(lastLlmState)
    }

    private fun toggleNavSection() {
        navExpanded = !navExpanded
        navBody.visibility = if (navExpanded) View.VISIBLE else View.GONE
        updateNavHeader()
    }

    private fun updateNavHeader() {
        val arrow = if (navExpanded) "▾" else "▸"
        navHeader.text = "户外定位与路书（坐标 / GPX）  $arrow"
        navHeader.contentDescription = "户外定位与路书，${if (navExpanded) "已展开" else "已收起"}"
    }

    private fun updateLlmHeader(state: OfflineLlmRuntimeState) {
        val arrow = if (llmExpanded) "▾" else "▸"
        llmHeader.text = "离线 AI 解答  ·  ${state.label}  $arrow"
        llmHeader.contentDescription = "离线 AI 解答，${state.label}，${if (llmExpanded) "已展开" else "已收起"}"
    }

    private fun friendlyModelName(modelId: String): String {
        val displayName = runCatching {
            localModelManager.activeInstalledModel(LocalModelCategory.OFFLINE_LLM)?.item?.displayName
        }.getOrNull()?.trim().orEmpty()
        return displayName.ifBlank { modelId }
    }

    private fun activeOfflineLlmConfig(): OfflineLlmConfig? = runCatching {
        localModelManager.activeInstalledModel(LocalModelCategory.OFFLINE_LLM)?.toOfflineLlmConfig()
    }.getOrNull()

    private fun applyLlmState(state: OfflineLlmRuntimeState, config: OfflineLlmConfig?) {
        lastLlmState = state
        lastLlmConfig = config
        updateLlmHeader(state)
        llmStatusDetail.text = when (state) {
            is OfflineLlmRuntimeState.InsufficientRam ->
                "${state.label}：需要 ${state.requiredMb} MB，当前可用 ${state.availableMb} MB。"
            is OfflineLlmRuntimeState.NativeUnavailable ->
                "${state.label}（可先使用本地知识库原文检索）。"
            is OfflineLlmRuntimeState.LoadFailed ->
                "${state.label}：${state.reason}（请重新导入有效 .gguf 或先使用本地急救百科）。"
            is OfflineLlmRuntimeState.Loaded ->
                "当前模型：${friendlyModelName(state.modelId)} · 预计占用 ${state.estimatedRamMb} MB 内存。"
            is OfflineLlmRuntimeState.Unloaded ->
                "当前模型：${friendlyModelName(state.modelId)} · 文件 ${state.fileSizeBytes / (1024L * 1024L)} MB · 仅在本机推理。"
            is OfflineLlmRuntimeState.Loading -> "正在加载 ${friendlyModelName(state.modelId)}…"
            OfflineLlmRuntimeState.NotInstalled ->
                "未安装本地 4B 模型。请在「设置 → 模型与智能编排 → 本机离线大模型」下载或导入 .gguf 并激活。"
        }
        llmLoadButton.text = when (state) {
            is OfflineLlmRuntimeState.Loaded -> "卸载本地模型"
            is OfflineLlmRuntimeState.Loading -> "加载中…"
            else -> "加载本地模型"
        }
        llmLoadButton.isEnabled = state !is OfflineLlmRuntimeState.Loading
    }

    private fun refreshLlmStatus() {
        if (closed || ioExecutor.isShutdown) return
        ioExecutor.execute {
            val config = activeOfflineLlmConfig()
            val state = runCatching {
                if (config == null) {
                    llmManager.inspectState(null, 0L)
                } else {
                    llmManager.inspectState(config.modelId, File(config.modelFilePath).length().coerceAtLeast(0L))
                }
            }.getOrDefault(OfflineLlmRuntimeState.NotInstalled)
            mainHandler.post { if (!closed) applyLlmState(state, config) }
        }
    }

    private fun toggleLlmLoad() {
        if (closed) return
        when (lastLlmState) {
            is OfflineLlmRuntimeState.Loaded -> {
                llmLoadButton.isEnabled = false
                ioExecutor.execute {
                    runCatching { llmManager.unload("ui_unload") }
                    mainHandler.post { if (!closed) refreshLlmStatus() }
                }
            }
            is OfflineLlmRuntimeState.Loading -> Unit
            else -> {
                val config = activeOfflineLlmConfig()
                if (config == null) {
                    llmStatusDetail.text = "未安装本地 4B 模型。请在「设置 → 模型与智能编排 → 本机离线大模型」下载或导入 .gguf 并激活。"
                    return
                }
                llmLoadButton.isEnabled = false
                llmLoadButton.text = "加载中…"
                ioExecutor.execute {
                    val state = runCatching { llmManager.ensureLoaded(config) }
                        .getOrNull()?.getOrNull() ?: llmManager.currentState()
                    mainHandler.post { if (!closed) applyLlmState(state, config) }
                }
            }
        }
    }

    private fun startEncyclopediaAnswer() {
        if (closed) return
        val query = kbQuery.text.toString().trim()
        if (query.isEmpty()) {
            llmAnswerHeader.text = "请先在上方输入要查询的问题关键词。"
            return
        }
        val generation = ++llmGeneration
        llmCancelled = false
        llmGenerateButton.isEnabled = false
        llmStopButton.isEnabled = true
        llmWarningBanner.visibility = View.GONE
        llmAnswerHeader.text = "正在离线归纳…"
        llmAnswerView.text = ""
        llmCitationsContainer.removeAllViews()
        val useLlm = llmAnswerWithKb
        val deadline = System.nanoTime() + 60_000_000_000L
        ioExecutor.execute {
            val config = lastLlmConfig ?: activeOfflineLlmConfig()
            val response = runCatching {
                EmergencyEncyclopediaOrchestrator.answer(
                    query = query,
                    kb = kb,
                    activeLlmConfig = if (useLlm) config else null,
                    llmManager = if (useLlm) llmManager else null,
                    useLlm = useLlm,
                    deadlineNanos = deadline,
                    isCancelled = { closed || llmCancelled || generation != llmGeneration },
                    onDelta = { delta ->
                        mainHandler.post {
                            if (closed || generation != llmGeneration) return@post
                            llmAnswerView.append(delta)
                        }
                    },
                )
            }.getOrNull()
            mainHandler.post {
                if (closed || generation != llmGeneration) return@post
                llmGenerateButton.isEnabled = true
                llmStopButton.isEnabled = false
                if (response == null) {
                    llmAnswerHeader.text = "离线归纳失败，请稍后重试。"
                    return@post
                }
                val modelPart = response.modelId?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                llmAnswerHeader.text = "${response.mode.badgeZh}$modelPart · ${response.elapsedMs} ms"
                llmAnswerView.text = response.answer
                val warning = response.warningNote
                if (response.mode == EncyclopediaMode.LLM_UNVERIFIED_MEMORY && !warning.isNullOrBlank()) {
                    llmWarningBanner.text = warning
                    llmWarningBanner.visibility = View.VISIBLE
                } else {
                    llmWarningBanner.visibility = View.GONE
                }
                renderLlmCitations(response.citations)
                refreshLlmStatus()
            }
        }
    }

    private fun stopEncyclopediaAnswer() {
        llmCancelled = true
        llmGeneration++
        llmStopButton.isEnabled = false
        llmGenerateButton.isEnabled = true
        llmAnswerHeader.text = "已停止生成。"
    }

    private fun renderLlmCitations(hits: List<KbHitDto>) {
        llmCitationsContainer.removeAllViews()
        if (hits.isEmpty()) return
        llmCitationsContainer.addView(TextView(context).apply {
            text = "引用来源（本地百科）"
            textSize = 12f
            setTextColor(palette.textSecondary)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(2))
        }, LinearLayout.LayoutParams(-1, -2))
        hits.forEachIndexed { index, hit ->
            val citation = TextView(context).apply {
                text = "[${index + 1}] 《${hit.title}》 ${hit.source} / ${hit.section}\n${hit.snippet.take(180)}"
                textSize = 12f
                setTextColor(palette.textSecondary)
                fontFeatureSettings = MarsType.TABULAR_NUMS
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(4), 0, dp(2))
            }
            llmCitationsContainer.addView(citation, LinearLayout.LayoutParams(-1, -2))
        }
    }

    private fun renderKbHits(hits: List<KbHitDto>) {
        resultsContainer.removeAllViews()
        hits.forEach { hit ->
            val resultCard = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(palette.bgSurfaceAlt)
                    setStroke(dp(1).coerceAtLeast(1), palette.borderSubtle)
                    cornerRadius = dp(MarsShape.CARD_RADIUS_DP).toFloat()
                }
                isClickable = true
                contentDescription = "百科结果：${hit.title}"
            }
            val titleView = TextView(context).apply {
                text = hit.title
                textSize = 16f
                setTextColor(palette.textPrimary)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val metaView = TextView(context).apply {
                text = "${hit.section} · ${hit.source}"
                textSize = 12f
                setTextColor(palette.textSecondary)
                fontFeatureSettings = MarsType.TABULAR_NUMS
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val snippetView = TextView(context).apply {
                text = hit.snippet
                textSize = 14f
                setTextColor(palette.textPrimary)
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
            }
            resultCard.addView(titleView, LinearLayout.LayoutParams(-1, -2))
            resultCard.addView(metaView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            resultCard.addView(snippetView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
            var expanded = false
            resultCard.setOnClickListener {
                expanded = !expanded
                snippetView.maxLines = if (expanded) Int.MAX_VALUE else 4
                snippetView.ellipsize = if (expanded) null else TextUtils.TruncateAt.END
                resultCard.contentDescription = if (expanded) "百科结果（已展开）：${hit.title}" else "百科结果：${hit.title}"
            }
            resultsContainer.addView(resultCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    private fun showKbFeedback(message: String, color: Int) {
        kbFeedback.text = message
        kbFeedback.setTextColor(color)
        kbFeedback.visibility = View.VISIBLE
    }

    private fun kbErrorMessage(error: Throwable): String = when {
        error is IllegalArgumentException -> "查询过长或格式无效，请缩短关键词后重试。"
        error is IllegalStateException && error.message == "kb_missing" -> "未找到百科库，无法检索。请检查离线种子或导入本地 .db 百科库。"
        error is OfflineNativeException -> OfflineNativeErrorMapper.message(error)
        else -> "离线百科检索失败，请稍后重试或导入本地百科库。"
    }

    override fun onDetachedFromWindow() {
        closeResources()
        super.onDetachedFromWindow()
    }

    fun closeResources() {
        closed = true
        llmCancelled = true
        llmGeneration++
        mainHandler.removeCallbacksAndMessages(null)
        if (!ioExecutor.isShutdown) {
            ioExecutor.execute {
                runCatching { llmManager.unload("emergency_panel_closed") }
                runCatching { nav?.close() }; nav = null
                runCatching { kb?.close() }; kb = null
            }
            ioExecutor.shutdown()
        }
    }

    fun notifyKnowledgeDbUpdated(message: String) {
        if (closed) return
        lastKbNotice = message
        status(message)
        showKbFeedback(message, kbNoticeColor(message))
        refreshResources()
    }

    private fun kbNoticeColor(message: String): Int =
        if (message.contains("失败") || message.contains("错误")) palette.inkDanger else palette.textSecondary

    fun refreshResources() {
        if (closed || ioExecutor.isShutdown) return
        val appContext = context.applicationContext
        ioExecutor.execute {
            runCatching { nav?.close() }
            runCatching { kb?.close() }
            val nextNav = OfflineDbPaths.openRescue(appContext)?.let(::OfflineRescueController)
            val nextKb = OfflineDbPaths.openKnowledge(appContext)
            if (closed) {
                runCatching { nextNav?.close() }
                runCatching { nextKb?.close() }
                return@execute
            }
            nav = nextNav
            kb = nextKb
            val kbLabel = when {
                nextKb == null -> "尚未安装急救百科库"
                nextKb.loadedDbCount >= 2 -> "急救库已就绪（内置 + 扩展）"
                else -> "内置急救库已就绪"
            }
            val summary = "离线资源检查完成：导航${if (nextNav == null) "暂不可用" else "已就绪"}，百科${if (nextKb == null) "尚未安装" else "已就绪"}。坐标、航点及百科查询保留在本机。"
            mainHandler.post {
                if (closed) return@post
                kbStatusLine.text = kbLabel
                status(summary)
                if (!hasSearched && lastKbNotice != null) {
                    showKbFeedback(lastKbNotice!!, kbNoticeColor(lastKbNotice!!))
                } else if (!hasSearched && resultsContainer.childCount == 0) {
                    showKbFeedback("输入关键词或点选快捷主题开始检索离线百科。", palette.textSecondary)
                }
            }
        }
    }

    private fun acquirePosition() {
        requestLocation()
        val mgr = context.getSystemService(LocationManager::class.java)
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) { status("需要允许 Abel 使用大致位置后获取定位。可先使用手动坐标串。"); return }
        val found = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .mapNotNull { provider -> runCatching { mgr?.getLastKnownLocation(provider) }.getOrNull() }
            .filter { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 }
            .maxByOrNull { it.time }
        if (found == null) status("正在请求网络定位；无网时请使用系统缓存位置或手动粘贴坐标串。") else {
            position = CoordinateDto(found.latitude, found.longitude)
            input.setText(OfflineRescueController.formatCoordinate(position!!))
            status("缓存位置：${input.text}（${if (found.provider == LocationManager.GPS_PROVIDER) "GPS" else "系统定位"}）；正在尝试更新")
        }
        // Coarse permission supports the network provider. Fresh GNSS requires ACCESS_FINE_LOCATION,
        // which is intentionally not requested by this feature because the app manifest is frozen.
        runCatching {
            if (mgr?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true) {
                @Suppress("DEPRECATION")
                mgr.requestSingleUpdate(LocationManager.NETWORK_PROVIDER, object : LocationListener {
                    override fun onLocationChanged(location: android.location.Location) {
                        if (location.latitude !in -90.0..90.0 || location.longitude !in -180.0..180.0) return
                        position = CoordinateDto(location.latitude, location.longitude)
                        input.setText(OfflineRescueController.formatCoordinate(position!!))
                        status("当前位置：${input.text}（网络定位）")
                    }
                    @Deprecated("Deprecated in Android") override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) = Unit
                }, Looper.getMainLooper())
            }
        }.onFailure { status(if (position == null) "当前无法定位：请开启定位/网络后重试，或手动输入坐标串。" else "保留缓存位置：${input.text}；无法获取新的网络位置。") }
    }

    private fun row(parent: LinearLayout, label: String, role: Role = Role.SECONDARY_ACTION, action: () -> Unit) {
        parent.addView(Button(context).apply {
            text = label
            minWidth = dp(48)
            minHeight = dp(48)
            MarsLegacyPanelStyler.mark(this, role)
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
    }
    private fun runAction(block: () -> Unit) { try { block() } catch (e: Throwable) { status(OfflineNativeErrorMapper.message(e)) } }
    private fun status(value: String) { output.text = value.take(12_000) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
