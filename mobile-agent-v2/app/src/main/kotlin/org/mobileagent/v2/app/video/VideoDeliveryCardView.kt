package org.mobileagent.v2.app.video

import android.app.AlertDialog
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.net.Uri
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.proactive.ProactiveUrlPolicy
import org.mobileagent.v2.app.ui.theme.MarsDimens
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.theme.MarsSemantic
import org.mobileagent.v2.app.ui.theme.MarsShape
import org.mobileagent.v2.app.ui.theme.MarsType
import org.mobileagent.v2.app.ui.timeline.MarsTimelineCardSpec
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.ui.widget.MarsDrawables
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

private fun Context.dp(value: Int): Int =
    (value * resources.displayMetrics.density).roundToInt()

/**
 * Builds the deduplicated title for a one-tap reframed render: strips any previous
 * 「横屏版」/「竖屏版」/「方屏版」 suffix (even if stacked) before appending the new target suffix,
 * and keeps the result within [VideoStoryboardPolicy.MAX_TITLE_CHARS].
 */
internal fun buildReframedTitle(title: String, targetAspect: VideoAspectRatio): String {
    var base = title.trim()
    while (true) {
        val stripped = base
            .removeSuffix("（横屏版）")
            .removeSuffix("（竖屏版）")
            .removeSuffix("（方屏版）")
            .trimEnd()
        if (stripped == base) break
        base = stripped
    }
    if (base.isEmpty()) base = "未命名视频"
    val suffix = when (targetAspect) {
        VideoAspectRatio.PORTRAIT_9_16 -> "（竖屏版）"
        VideoAspectRatio.LANDSCAPE_16_9 -> "（横屏版）"
        VideoAspectRatio.SQUARE_1_1 -> "（方屏版）"
    }
    val maxBase = (VideoStoryboardPolicy.MAX_TITLE_CHARS - suffix.length).coerceAtLeast(1)
    return base.take(maxBase) + suffix
}

/** Snapshot of the encrypted cloud-video settings rendered by the collapsible advanced panel. */
data class VideoStudioCloudSettings(
    val preset: CloudVideoPreset = CloudVideoPreset.LOCAL_ONLY,
    val baseUrl: String = "",
    val model: String = "",
    val reuseMainApiKey: Boolean = true,
    val hasDedicatedKey: Boolean = false,
    val hasMainApiKey: Boolean = false,
    val defaultLook: String = VideoCloudProviderConfig.DEFAULT_LOOK,
    val defaultOverlayFx: String = VideoCloudProviderConfig.DEFAULT_OVERLAY_FX,
)

/** Save request emitted by the collapsible advanced cloud panel ("保存设置"). */
data class VideoStudioCloudSaveRequest(
    val preset: CloudVideoPreset,
    val baseUrl: String,
    val model: String,
    val apiKeyInput: String?,
    val clearKey: Boolean,
    val reuseMainApiKey: Boolean,
    val defaultLook: String,
    val defaultOverlayFx: String,
)

/**
 * Matte eye-care timeline delivery card for generated videos (spec §§1, 6):
 * max 2-layer nesting, `tnum` metrics, >= 48dp touch targets, `accentPrimary`+`onFill` CTA,
 * plus a one-tap share button next to play / save-to-gallery.
 */
class VideoDeliveryCardView(
    context: Context,
    private val payload: VideoDeliveryCardPayload,
    private var palette: MarsPalette,
    private val elderCare: Boolean = false,
    private val onPlay: (File) -> Unit,
    private val onSaveGallery: (File, String) -> Unit,
    private val onShare: ((File, String) -> Unit)? = null,
) : LinearLayout(context) {
    private val titleView: TextView
    private val metaView: TextView
    private val statusView: TextView
    private val thumbView: ImageView
    private val playButton: TextView
    private val saveButton: TextView
    private val shareButton: TextView

    init {
        orientation = VERTICAL
        val padH = context.dp(MarsDimens.CARD_PADDING_H_DP)
        val padV = context.dp(MarsDimens.CARD_PADDING_V_DP)
        setPadding(padH + context.dp(MarsDimens.STATUS_BAR_WIDTH_DP), padV, padH, padV)

        titleView = TextView(context).apply {
            text = payload.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (elderCare) 20f else MarsType.TITLE_SP)
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        statusView = TextView(context).apply {
            text = "${payload.engineMode.labelZh} · ${payload.status.labelZh}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
            includeFontPadding = false
        }
        metaView = TextView(context).apply {
            text = VideoGalleryExporter.displayMeta(payload)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            includeFontPadding = false
        }
        thumbView = ImageView(context).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            contentDescription = "视频封面预览"
            visibility = View.GONE
        }

        val headerRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val textCol = LinearLayout(context).apply {
                orientation = VERTICAL
                addView(titleView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
                addView(statusView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(4)
                })
                addView(metaView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = context.dp(4)
                })
            }
            addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(
                thumbView,
                LayoutParams(context.dp(64), context.dp(92)).apply { marginStart = context.dp(12) },
            )
        }
        addView(headerRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val thumbFile = payload.thumbnailPath?.let(::File)
        if (thumbFile != null && thumbFile.isFile) {
            runCatching { BitmapFactory.decodeFile(thumbFile.path) }.getOrNull()?.let { bmp ->
                thumbView.setImageBitmap(bmp)
                thumbView.visibility = View.VISIBLE
            }
        }

        val mp4File = payload.mp4Path?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
        if (payload.status == VideoJobStatus.READY && mp4File != null) {
            val actions = LinearLayout(context).apply { orientation = HORIZONTAL }
            playButton = actionButton("播放", "播放视频") { onPlay(mp4File) }
            saveButton = actionButton("存相册", "保存到相册") { onSaveGallery(mp4File, payload.title) }
            shareButton = actionButton("分享", "一键分享视频") {
                val handler = onShare
                if (handler != null) {
                    handler(mp4File, payload.title)
                } else if (!VideoGalleryExporter.shareVideo(context, mp4File, payload.title)) {
                    Toast.makeText(context, "未能调起分享，请稍后再试", Toast.LENGTH_SHORT).show()
                }
            }
            actions.addView(playButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
            actions.addView(saveButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = context.dp(8) })
            actions.addView(shareButton, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(actions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(12)
            })
        } else {
            playButton = actionButton("暂不可播", "暂不可播放") {}
            saveButton = actionButton("", "") {}
            shareButton = actionButton("", "") {}
            val detail = payload.errorMessage?.takeIf { it.isNotBlank() } ?: "视频还在准备中，请稍后再看"
            addView(
                TextView(context).apply {
                    text = detail
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
                    setTextColor(palette.textSecondary)
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(8) },
            )
        }
        applyPalette(palette)
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        val spec = MarsTimelineCardSpec.forKind(TimelineCardKind.VIDEO_DELIVERY_CARD)
        val semantic = when (payload.status) {
            VideoJobStatus.READY -> MarsSemantic.SUCCESS
            VideoJobStatus.FAILED, VideoJobStatus.CANCELLED_ESTOP -> MarsSemantic.DANGER
            VideoJobStatus.CLOUD_PROPOSED -> MarsSemantic.WARNING
            else -> MarsSemantic.ACCENT
        }
        background = MarsDrawables.matteCard(context, palette, spec.copy(semantic = semantic))
        titleView.setTextColor(palette.textPrimary)
        statusView.setTextColor(palette.ink(semantic))
        metaView.setTextColor(palette.textSecondary)
        if (payload.status == VideoJobStatus.READY) {
            playButton.setTextColor(palette.onFill)
            playButton.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.accentPrimary),
            )
            val secondaryFill = MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle)
            saveButton.setTextColor(palette.textPrimary)
            saveButton.background = MarsLegacyPanelStyler.ripple(palette, secondaryFill)
            shareButton.setTextColor(palette.textPrimary)
            shareButton.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle),
            )
        }
    }

    private fun actionButton(label: String, description: String, onClick: () -> Unit): TextView = TextView(context).apply {
        text = label
        contentDescription = description
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
        includeFontPadding = false
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }
}

/** One of the five curated styles shown on the simplified video-studio first screen. */
internal data class VideoStyleChip(
    val id: String,
    val labelZh: String,
    val lookPreset: String,
    val overlayFx: String,
)

/** Five curated styles mapped onto the existing look preset + overlay effect storage protocol. */
internal val SIMPLIFIED_STYLES: List<VideoStyleChip> = listOf(
    VideoStyleChip("warm_doc", "暖调纪录", "abel_warm_film", "warm_bokeh"),
    VideoStyleChip("cinema", "电影感", "teal_amber_cinema", "light_leak"),
    VideoStyleChip("vintage_film", "复古胶片", "abel_warm_film", "film_grain_8mm"),
    VideoStyleChip("energetic", "活力节奏", "golden_hour", "bass_pulse"),
    VideoStyleChip("clean", "纯净", "abel_warm_film", "none"),
)

/**
 * Matches a stored look + overlay pair to a curated style chip: exact pair first,
 * then the first chip sharing the look preset, finally falling back to 「暖调纪录」.
 */
internal fun matchSimplifiedStyle(look: String, overlayFx: String): VideoStyleChip {
    val normalizedLook = look.trim().lowercase(Locale.ROOT)
    val normalizedFx = overlayFx.trim().lowercase(Locale.ROOT)
    return SIMPLIFIED_STYLES.firstOrNull { it.lookPreset == normalizedLook && it.overlayFx == normalizedFx }
        ?: SIMPLIFIED_STYLES.firstOrNull { it.lookPreset == normalizedLook }
        ?: SIMPLIFIED_STYLES.first()
}

/** Compact tnum-friendly gallery line: duration + orientation, e.g. "25s · 竖屏". */
internal fun simplifiedWorkMeta(durationMs: Long, widthPx: Int, heightPx: Int): String {
    val totalSeconds = (durationMs.coerceAtLeast(0L) + 500L) / 1_000L
    val duration = if (totalSeconds < 60L) "${totalSeconds}s" else VideoFormatters.formatDuration(durationMs)
    val orientation = when {
        widthPx > heightPx -> "横屏"
        heightPx > widthPx -> "竖屏"
        else -> "方屏"
    }
    return "$duration · $orientation"
}

/** In-app eye-care video player dialog backed by Android native VideoView + MediaController. */
object VideoPlayerDialog {
    fun show(
        context: Context,
        mp4File: File,
        title: String,
        palette: MarsPalette,
        onReframe: (() -> Unit)? = null,
        reframeLabel: String? = null,
        onDelete: (() -> Unit)? = null,
    ) {
        if (!mp4File.isFile || mp4File.length() <= 0L) {
            Toast.makeText(context, "视频文件不存在", Toast.LENGTH_SHORT).show()
            return
        }
        val stageHeight = context.dp(400)
        val stageFrame = FrameLayout(context).apply {
            background = MarsDrawables.roundedRect(
                context = context,
                fill = palette.bgCanvas,
                stroke = palette.borderSubtle,
                radiusDp = MarsShape.TABLE_RADIUS_DP,
            )
            clipChildren = true
            clipToPadding = true
        }
        val videoView = VideoView(context).apply {
            setVideoURI(Uri.fromFile(mp4File))
            val controller = MediaController(context)
            controller.setAnchorView(stageFrame)
            setMediaController(controller)
            setOnPreparedListener { mp ->
                mp.isLooping = true
                stageFrame.post {
                    val containerW = stageFrame.width.takeIf { it > 0 } ?: return@post
                    val containerH = stageFrame.height.takeIf { it > 0 } ?: return@post
                    val vw = mp.videoWidth
                    val vh = mp.videoHeight
                    if (vw > 0 && vh > 0) {
                        val scale = minOf(containerW.toFloat() / vw.toFloat(), containerH.toFloat() / vh.toFloat())
                        val targetW = (vw * scale).roundToInt().coerceAtLeast(1)
                        val targetH = (vh * scale).roundToInt().coerceAtLeast(1)
                        layoutParams = FrameLayout.LayoutParams(targetW, targetH, Gravity.CENTER)
                    }
                }
                start()
            }
            setOnErrorListener { _, _, _ ->
                Toast.makeText(context, "内置播放器暂时无法解码，可点「其他播放器」", Toast.LENGTH_SHORT).show()
                true
            }
        }
        stageFrame.addView(
            videoView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER),
        )

        var shownDialog: AlertDialog? = null
        val secondaryButtons = mutableListOf<TextView>()

        // Row 1: primary share + secondary save-to-gallery.
        val shareButton = playerActionButton(context, palette, "分享", "一键分享视频", primary = true) {
            if (!VideoGalleryExporter.shareVideo(context, mp4File, title)) {
                Toast.makeText(context, "未能调起分享，请稍后再试", Toast.LENGTH_SHORT).show()
            }
        }
        val saveButton = playerActionButton(context, palette, "存相册", "保存到相册", primary = false) {
            val result = VideoGalleryExporter.saveToGallery(context, mp4File, title)
            val msg = result.getOrElse { "保存失败：${it.message}" }
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
        secondaryButtons += saveButton
        val primaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(shareButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = context.dp(8)
            })
            addView(saveButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }

        // Row 2 (optional): one-tap reframe + delete, rendered only when callbacks are supplied.
        val trimmedReframeLabel = reframeLabel?.trim().orEmpty()
        val reframeButton = if (onReframe != null && trimmedReframeLabel.isNotEmpty()) {
            playerActionButton(context, palette, trimmedReframeLabel, "一键切换画幅重渲", primary = false) {
                shownDialog?.dismiss()
                onReframe.invoke()
            }.also { secondaryButtons += it }
        } else {
            null
        }
        val deleteButton = if (onDelete != null) {
            playerActionButton(context, palette, "删除", "删除视频", primary = false) {
                confirmDelete(context, palette, title) {
                    shownDialog?.dismiss()
                    onDelete.invoke()
                }
            }.also { secondaryButtons += it }
        } else {
            null
        }
        val secondaryRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        if (reframeButton != null) {
            secondaryRow.addView(
                reframeButton,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (deleteButton != null) marginEnd = context.dp(8)
                },
            )
        }
        if (deleteButton != null) {
            secondaryRow.addView(deleteButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        }
        secondaryRow.visibility = if (reframeButton != null || deleteButton != null) View.VISIBLE else View.GONE

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            addView(stageFrame, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, stageHeight))
            addView(primaryRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(10)
            })
            addView(secondaryRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            })
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette)
            .setTitle(title)
            .setView(container)
            .setNeutralButton("其他播放器") { _, _ -> VideoGalleryExporter.openInSystemPlayer(context, mp4File) }
            .setPositiveButton("关闭", null)
        val shown = MarsLegacyPanelStyler.showDialog(builder, palette)
        shownDialog = shown
        // Re-apply primary capsule styling AFTER showDialog so MarsLegacyPanelStyler cannot overwrite onFill text.
        shareButton.setTextColor(palette.onFill)
        shareButton.background = MarsLegacyPanelStyler.ripple(
            palette,
            MarsDrawables.capsule(context, palette.accentPrimary),
        )
        for (button in secondaryButtons) {
            button.setTextColor(palette.textPrimary)
            button.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle),
            )
        }
        shown.setOnDismissListener { runCatching { videoView.stopPlayback() } }
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
            shown.getButton(which)?.let { btn ->
                btn.minHeight = maxOf(btn.minHeight, context.dp(MarsDimens.MIN_TOUCH_TARGET_DP))
            }
        }
    }

    private fun playerActionButton(
        context: Context,
        palette: MarsPalette,
        label: String,
        description: String,
        primary: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        contentDescription = description
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
        includeFontPadding = false
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(8), context.dp(8), context.dp(8), context.dp(8))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setTextColor(if (primary) palette.onFill else palette.textPrimary)
        background = MarsLegacyPanelStyler.ripple(
            palette,
            if (primary) MarsDrawables.capsule(context, palette.accentPrimary)
            else MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle),
        )
        setOnClickListener { onClick() }
    }

    private fun confirmDelete(context: Context, palette: MarsPalette, title: String, onConfirmed: () -> Unit) {
        val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette)
            .setTitle("删除作品？")
            .setMessage("删除「$title」后，本机上的视频文件也会一起移除，无法恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> onConfirmed() }
        val dialog = MarsLegacyPanelStyler.showDialog(builder, palette)
        for (which in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE)) {
            dialog.getButton(which)?.let { btn ->
                btn.minHeight = maxOf(btn.minHeight, context.dp(MarsDimens.MIN_TOUCH_TARGET_DP))
            }
        }
    }
}

/**
 * Simplified settings dialog ("AI 视频工坊"): one prompt field, one primary "试做示例" button,
 * one horizontally scrollable row of five curated style chips, a 2-column "我的作品" poster grid
 * whose cards carry zero buttons (tap a card to open the player dialog with share / save / reframe /
 * delete), and a collapsed-by-default 「进阶设置（可选）」 area holding asset import, the 5 cloud-video
 * presets, cloud/neural voice controls and the one-line offline neural TTS status.
 */
object VideoStudioManagerDialog {
    fun show(
        context: Context,
        store: VideoStudioStore,
        outputDir: File,
        palette: MarsPalette,
        elderCare: Boolean = false,
        assetRepository: VideoAssetRepository? = null,
        cloudConfigProvider: (() -> VideoCloudEndpointConfig?)? = null,
        onImportAssets: (() -> Unit)? = null,
        onSampleRendered: ((VideoDeliveryCardPayload) -> Unit)? = null,
        videoCloudConfigProvider: (() -> VideoCloudProviderConfig?)? = null,
        settingsProvider: (() -> VideoStudioCloudSettings?)? = null,
        defaultLook: String? = null,
        defaultOverlayFx: String? = null,
        onSavePreferences: ((String, String, (Boolean, String) -> Unit) -> Unit)? = null,
        onSaveVideoCloudConfig: ((VideoStudioCloudSaveRequest, (Boolean, String) -> Unit) -> Unit)? = null,
        neuralTtsStatusProvider: (() -> String)? = null,
        onOpenNeuralTtsManager: (() -> Unit)? = null,
        onCreateFromPrompt: ((String) -> Unit)? = null,
    ) {
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(16), context.dp(12), context.dp(16), context.dp(12))
        }
        val matte = MarsMatteSurfacePolicy.resolve(palette = palette, reducedMotion = true, elderCare = elderCare, elevated = true)
        val titleView = TextView(context).apply {
            text = "AI 视频工坊"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TITLE_SP)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
        }
        val subtitleView = TextView(context).apply {
            text = "输入想法就能做短视频，本机免费合成。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(palette.textSecondary)
        }
        var shownDialog: AlertDialog? = null
        val promptInput = EditText(context).apply {
            hint = "想做什么视频？"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BODY_SP)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(context, palette)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_GO
        }
        fun submitPrompt() {
            val prompt = promptInput.text?.toString()?.trim().orEmpty()
            if (prompt.isEmpty()) {
                Toast.makeText(context, "先说说想做什么视频", Toast.LENGTH_SHORT).show()
                return
            }
            val handler = onCreateFromPrompt
            if (handler != null) {
                handler(prompt)
                Toast.makeText(context, "已收到想法，正在为你制作…", Toast.LENGTH_SHORT).show()
                shownDialog?.dismiss()
            } else {
                Toast.makeText(context, "可在聊天里直接说，或先点下方「试做示例」", Toast.LENGTH_SHORT).show()
            }
        }
        promptInput.setOnEditorActionListener { _, actionId, event ->
            val hardwareEnter = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (hardwareEnter || actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE || actionId == EditorInfo.IME_ACTION_SEND) {
                submitPrompt()
                true
            } else {
                false
            }
        }
        val statusBanner = TextView(context).apply {
            visibility = View.GONE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setPadding(context.dp(12), context.dp(8), context.dp(12), context.dp(8))
        }
        val sampleButton = TextView(context).apply {
            text = "试做示例"
            contentDescription = "试做示例视频"
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            includeFontPadding = false
            isClickable = true
            isFocusable = true
        }
        val assetsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val assetCountView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
            fontFeatureSettings = MarsType.TABULAR_NUMS
            setTextColor(palette.textSecondary)
        }
        val importAssetsBtn = miniButton(context, palette, "导入照片或视频", primary = false) {
            onImportAssets?.invoke()
        }
        val clearAssetsBtn = miniButton(context, palette, "清空素材", primary = false) {
            val count = assetRepository?.clearAll() ?: 0
            assetCountView.text = "已导入素材：0 张"
            Toast.makeText(context, "已清空 $count 张素材", Toast.LENGTH_SHORT).show()
        }
        val hasCloudConfig = cloudConfigProvider?.invoke() != null
        val cloudVoiceSwitch = Switch(context).apply {
            text = if (hasCloudConfig) "云端配音开关（试试云端自然配音和配图）" else "云端配音开关（先在模型设置里填好密钥）"
            isChecked = false
            isEnabled = hasCloudConfig
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(if (hasCloudConfig) palette.textPrimary else palette.textSecondary)
        }
        fun resolveNeuralTtsStatusText(): String {
            val overrideText = runCatching { neuralTtsStatusProvider?.invoke() }.getOrNull()
            if (!overrideText.isNullOrBlank()) return overrideText.trim()
            val spec = runCatching {
                SherpaNeuralTtsSynthesizer.discoverModelSpec(File(context.filesDir, "models/tts"))
            }.getOrNull()
            return if (spec != null) {
                "离线神经配音：已安装（${spec.family.name}），优先本机合成"
            } else {
                "离线神经配音：未安装，默认使用系统语音"
            }
        }
        val neuralTtsStatusView = TextView(context).apply {
            text = resolveNeuralTtsStatusText()
            contentDescription = "离线神经配音当前状态"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(palette.textSecondary)
            includeFontPadding = false
        }
        val neuralTtsManagerBtn = miniButton(context, palette, "管理离线神经配音", primary = false) {
            onOpenNeuralTtsManager?.invoke()
        }.apply {
            contentDescription = "管理离线神经配音"
            visibility = if (onOpenNeuralTtsManager != null) View.VISIBLE else View.GONE
        }

        // ---- Five curated style chips（自适应两行换行布局，1080px 首屏内 5 个标签全部完整可见，每个热区 ≥ 48dp）----------
        var cloudSettings: VideoStudioCloudSettings = runCatching { settingsProvider?.invoke() }.getOrNull()
            ?: VideoStudioCloudSettings()
        val initialStyle = matchSimplifiedStyle(
            defaultLook ?: cloudSettings.defaultLook,
            defaultOverlayFx ?: cloudSettings.defaultOverlayFx,
        )
        var selectedLook = initialStyle.lookPreset
        var selectedFx = initialStyle.overlayFx
        val styleRows = linkedMapOf<String, TextView>()
        val styleRowTop = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val styleRowBottom = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val styleWrap = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(styleRowTop)
            addView(
                styleRowBottom,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = context.dp(6)
                },
            )
        }
        val worksTitle = TextView(context).apply {
            text = "我的作品"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TITLE_SP)
            typeface = Typeface.DEFAULT_BOLD
        }
        val listHost = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

        // ---- Collapsed 「进阶设置（可选）」 ---------------------------------------------------
        val cloudStatusView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            contentDescription = "云端出片当前状态"
        }
        val advancedToggle = TextView(context).apply {
            contentDescription = "展开或收起进阶设置"
            gravity = Gravity.CENTER
            typeface = Typeface.DEFAULT_BOLD
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            includeFontPadding = false
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            isClickable = true
            isFocusable = true
        }
        val cloudAdvancedBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(context.dp(12), context.dp(10), context.dp(12), context.dp(10))
        }
        var selectedPreset = cloudSettings.preset
        var pendingClearKey = false
        val presetRows = linkedMapOf<CloudVideoPreset, TextView>()

        val hintView = TextView(context).apply {
            text = "选「仅本机离线」不联网、不花钱；选云端服务需要你在对应平台申请的密钥，设置只加密保存在本机。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(palette.textSecondary)
        }
        val urlInput = EditText(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(context, palette)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            setText(cloudSettings.baseUrl)
        }
        val modelInput = EditText(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(context, palette)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setText(cloudSettings.model)
        }
        val reuseSwitch = Switch(context).apply {
            text = "复用主模型的服务密钥"
            isChecked = cloudSettings.reuseMainApiKey
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(palette.textPrimary)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        }
        val keyInput = EditText(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
            setTextColor(palette.textPrimary)
            setHintTextColor(palette.textHint)
            background = MarsLegacyPanelStyler.inputBackground(context, palette)
            minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            setPadding(context.dp(10), context.dp(8), context.dp(10), context.dp(8))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        val saveStatus = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
            setTextColor(palette.textSecondary)
            visibility = View.GONE
        }
        val saveCloudBtn = miniButton(context, palette, "保存设置", primary = true) {}
        val clearKeyBtn = miniButton(context, palette, "清除已存视频密钥", primary = false) {}
        val paletteHooks = mutableListOf<() -> Unit>()

        fun refreshStyleVisuals() {
            val activeId = matchSimplifiedStyle(selectedLook, selectedFx).id
            for ((id, row) in styleRows) {
                val chip = SIMPLIFIED_STYLES.first { it.id == id }
                val selected = chip.id == activeId
                row.text = (if (selected) "✓ " else "") + chip.labelZh
                row.setTextColor(if (selected) palette.onFill else palette.textSecondary)
                row.background = MarsDrawables.roundedRect(
                    context,
                    if (selected) palette.accentPrimary else palette.bgSurface,
                    if (selected) palette.accentPrimary else palette.borderSubtle,
                    MarsShape.TABLE_RADIUS_DP,
                )
            }
        }
        fun refreshKeyInputVisibility() {
            val remote = selectedPreset != CloudVideoPreset.LOCAL_ONLY
            val showKeyInput = remote && !reuseSwitch.isChecked
            keyInput.visibility = if (showKeyInput) View.VISIBLE else View.GONE
            keyInput.hint = when {
                pendingClearKey -> "保存后将清除本机已存视频密钥"
                cloudSettings.hasDedicatedKey -> "已保存视频服务密钥，留空不修改"
                else -> "视频服务密钥（只加密保存在本机）"
            }
            clearKeyBtn.visibility = if (showKeyInput && cloudSettings.hasDedicatedKey) View.VISIBLE else View.GONE
        }
        fun refreshPresetVisuals() {
            for ((preset, row) in presetRows) {
                val selected = preset == selectedPreset
                row.text = (if (selected) "✓ " else "○ ") + preset.labelZh
                row.setTextColor(if (selected) palette.textPrimary else palette.textSecondary)
                row.background = MarsDrawables.roundedRect(
                    context,
                    if (selected) palette.bgSurfaceAlt else palette.bgSurface,
                    if (selected) palette.accentPrimary else palette.borderSubtle,
                    MarsShape.TABLE_RADIUS_DP,
                )
            }
            val remote = selectedPreset != CloudVideoPreset.LOCAL_ONLY
            urlInput.visibility = if (remote) View.VISIBLE else View.GONE
            modelInput.visibility = if (remote) View.VISIBLE else View.GONE
            reuseSwitch.visibility = if (remote) View.VISIBLE else View.GONE
            if (remote) {
                urlInput.hint = "服务地址（留空用默认：${selectedPreset.defaultBaseUrl}）"
                modelInput.hint = "模型名称（留空用默认：${selectedPreset.defaultModel}）"
            }
            refreshKeyInputVisibility()
        }
        fun refreshCloudStatus() {
            cloudStatusView.text = describeCloudStatus(videoCloudConfigProvider?.invoke(), cloudSettings)
        }
        fun setAdvancedExpanded(expanded: Boolean) {
            cloudAdvancedBox.visibility = if (expanded) View.VISIBLE else View.GONE
            advancedToggle.text = if (expanded) "▴ 收起进阶设置（可选）" else "▾ 进阶设置（可选）"
        }
        fun savePreferences() {
            val saver = onSavePreferences ?: return
            saver(selectedLook, selectedFx) { ok, message ->
                root.post {
                    if (!ok && message.isNotBlank()) {
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        // Build two tidy wrapped rows of five curated style chips (3 + 2): each chip >= 48dp tall and
        // weights across its row so every label stays fully visible on a 1080px first screen.
        SIMPLIFIED_STYLES.forEachIndexed { index, chip ->
            val targetRow = if (index < 3) styleRowTop else styleRowBottom
            val cell = optionRow(context, palette, chip.labelZh).apply {
                contentDescription = "风格：${chip.labelZh}"
                setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
                minWidth = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
            }
            cell.setOnClickListener {
                selectedLook = chip.lookPreset
                selectedFx = chip.overlayFx
                refreshStyleVisuals()
                savePreferences()
            }
            styleRows[chip.id] = cell
            targetRow.addView(
                cell,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (targetRow.childCount > 0) marginStart = context.dp(6)
                },
            )
        }

        // Build the collapsed advanced panel (asset import + cloud video presets + voice controls).
        cloudAdvancedBox.addView(hintView)
        cloudAdvancedBox.addView(cloudStatusView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        for (preset in CloudVideoPreset.entries) {
            val row = optionRow(context, palette, preset.labelZh)
            row.contentDescription = "云端视频方案：${preset.labelZh}"
            row.setOnClickListener {
                selectedPreset = preset
                refreshPresetVisuals()
            }
            presetRows[preset] = row
            cloudAdvancedBox.addView(row, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6)
            })
        }
        cloudAdvancedBox.addView(urlInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })
        cloudAdvancedBox.addView(modelInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        cloudAdvancedBox.addView(reuseSwitch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(4)
        })
        cloudAdvancedBox.addView(keyInput, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        cloudAdvancedBox.addView(clearKeyBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        cloudAdvancedBox.addView(neuralTtsStatusView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })
        cloudAdvancedBox.addView(neuralTtsManagerBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        cloudAdvancedBox.addView(cloudVoiceSwitch, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(8)
        })
        cloudAdvancedBox.addView(saveCloudBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(10)
        })
        cloudAdvancedBox.addView(saveStatus, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = context.dp(6)
        })
        if (onImportAssets != null) {
            assetsRow.addView(importAssetsBtn, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            assetsRow.addView(clearAssetsBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                marginStart = context.dp(8)
            })
            cloudAdvancedBox.addView(assetsRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(10)
            })
            cloudAdvancedBox.addView(assetCountView, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(4)
            })
        }

        reuseSwitch.setOnCheckedChangeListener { _, _ -> refreshKeyInputVisibility() }
        clearKeyBtn.setOnClickListener {
            pendingClearKey = true
            keyInput.setText("")
            refreshKeyInputVisibility()
        }
        saveCloudBtn.setOnClickListener {
            val enteredKey = keyInput.text?.toString()?.trim().orEmpty()
            val reuse = reuseSwitch.isChecked
            val clear = pendingClearKey && enteredKey.isEmpty()
            val remote = selectedPreset != CloudVideoPreset.LOCAL_ONLY
            fun showSaveStatus(message: String) {
                saveStatus.text = message
                saveStatus.visibility = View.VISIBLE
            }
            if (remote && !reuse && enteredKey.isEmpty() && !cloudSettings.hasDedicatedKey && !clear) {
                showSaveStatus("请填写视频服务密钥，或打开「复用主模型的服务密钥」。")
                return@setOnClickListener
            }
            if (remote && reuse && !cloudSettings.hasMainApiKey) {
                showSaveStatus("主模型密钥还没填：请先到模型设置里填写，或关闭复用、单独填视频服务密钥。")
                return@setOnClickListener
            }
            val saver = onSaveVideoCloudConfig
            if (saver == null) {
                showSaveStatus("当前环境暂不支持保存云端设置。")
                return@setOnClickListener
            }
            val request = VideoStudioCloudSaveRequest(
                preset = selectedPreset,
                baseUrl = urlInput.text?.toString()?.trim().orEmpty(),
                model = modelInput.text?.toString()?.trim().orEmpty(),
                apiKeyInput = enteredKey.takeIf { it.isNotEmpty() && !reuse },
                clearKey = clear,
                reuseMainApiKey = reuse,
                defaultLook = selectedLook,
                defaultOverlayFx = selectedFx,
            )
            saveCloudBtn.isEnabled = false
            showSaveStatus("正在保存…")
            saver(request) { ok, message ->
                root.post {
                    saveCloudBtn.isEnabled = true
                    showSaveStatus(message)
                    if (ok) {
                        pendingClearKey = false
                        keyInput.setText("")
                        val refreshed = runCatching { settingsProvider?.invoke() }.getOrNull()
                        if (refreshed != null) {
                            cloudSettings = refreshed
                        }
                        refreshCloudStatus()
                        refreshKeyInputVisibility()
                    }
                }
            }
        }
        advancedToggle.setOnClickListener {
            setAdvancedExpanded(cloudAdvancedBox.visibility != View.VISIBLE)
        }

        fun refreshAssetCount() {
            val count = runCatching { assetRepository?.list(30)?.size ?: 0 }.getOrDefault(0)
            assetCountView.text = "已导入素材：$count 张（已自动清除定位与设备信息）"
            clearAssetsBtn.visibility = if (count > 0) View.VISIBLE else View.GONE
        }

        fun applyCustomPalette() {
            root.background = MarsDrawables.roundedRect(context, matte.surfaceColor, matte.borderColor, MarsShape.CARD_RADIUS_DP)
            titleView.setTextColor(palette.textPrimary)
            subtitleView.setTextColor(palette.textSecondary)
            promptInput.setTextColor(palette.textPrimary)
            promptInput.setHintTextColor(palette.textHint)
            promptInput.background = MarsLegacyPanelStyler.inputBackground(context, palette)
            assetCountView.setTextColor(palette.textSecondary)
            worksTitle.setTextColor(palette.textPrimary)
            cloudStatusView.setTextColor(palette.textSecondary)
            advancedToggle.setTextColor(palette.textPrimary)
            advancedToggle.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurfaceAlt, palette.borderSubtle),
            )
            cloudAdvancedBox.background = MarsDrawables.roundedRect(
                context,
                palette.bgSurface,
                palette.borderSubtle,
                MarsShape.TABLE_RADIUS_DP,
            )
            sampleButton.setTextColor(palette.onFill)
            sampleButton.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.accentPrimary),
            )
            statusBanner.setTextColor(palette.textPrimary)
            statusBanner.background = MarsDrawables.roundedRect(
                context,
                palette.bgSurfaceAlt,
                palette.borderSubtle,
                MarsShape.TABLE_RADIUS_DP,
            )
            saveCloudBtn.setTextColor(palette.onFill)
            saveCloudBtn.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.accentPrimary),
            )
            clearKeyBtn.setTextColor(palette.textPrimary)
            clearKeyBtn.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurface, palette.borderSubtle),
            )
            importAssetsBtn.setTextColor(palette.textPrimary)
            importAssetsBtn.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurface, palette.borderSubtle),
            )
            clearAssetsBtn.setTextColor(palette.textPrimary)
            clearAssetsBtn.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurface, palette.borderSubtle),
            )
            neuralTtsStatusView.setTextColor(palette.textSecondary)
            neuralTtsManagerBtn.setTextColor(palette.textPrimary)
            neuralTtsManagerBtn.background = MarsLegacyPanelStyler.ripple(
                palette,
                MarsDrawables.capsule(context, palette.bgSurface, palette.borderSubtle),
            )
            hintView.setTextColor(palette.textSecondary)
            saveStatus.setTextColor(palette.textSecondary)
            reuseSwitch.setTextColor(palette.textPrimary)
            cloudVoiceSwitch.setTextColor(if (hasCloudConfig) palette.textPrimary else palette.textSecondary)
            paletteHooks.forEach { hook -> runCatching { hook() } }
        }

        var rendering = false
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var refreshListRef: () -> Unit = {}

        fun launchReframe(savedJson: String, targetAspect: VideoAspectRatio) {
            rendering = true
            val targetLabel = if (targetAspect == VideoAspectRatio.PORTRAIT_9_16) "竖屏" else "横屏"
            statusBanner.text = "正在重新合成${targetLabel}版视频…"
            statusBanner.visibility = View.VISIBLE
            Thread {
                val decoded = VideoStoryboardCodec.decode(savedJson)
                if (decoded == null) {
                    mainHandler.post {
                        rendering = false
                        val message = "分镜内容读取失败，暂时不能切换画幅，请重新生成后再试。"
                        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                        statusBanner.text = message
                        statusBanner.visibility = View.VISIBLE
                        applyCustomPalette()
                    }
                } else {
                    val provider = cloudConfigProvider
                    val config = runCatching { provider?.invoke() }.getOrNull()
                    val canUseCloud = !decoded.localOnly && config != null
                    val reframed = VideoStoryboardCodec.reframe(decoded, targetAspect).copy(
                        videoId = "vid_reframe_${System.currentTimeMillis()}",
                        title = buildReframedTitle(decoded.title, targetAspect),
                        localOnly = !canUseCloud,
                    )
                    val synth = if (canUseCloud && provider != null) {
                        CompositeNarrationSynthesizer(
                            cloudTts = ByokCloudTtsSynthesizer(provider),
                            localTts = AndroidTtsNarrationSynthesizer(context.applicationContext),
                            neuralLocalTts = SherpaNeuralTtsSynthesizer(context.applicationContext),
                        )
                    } else {
                        CompositeNarrationSynthesizer(
                            cloudTts = ByokCloudTtsSynthesizer(configProvider = { null }),
                            localTts = AndroidTtsNarrationSynthesizer(context.applicationContext),
                            neuralLocalTts = SherpaNeuralTtsSynthesizer(context.applicationContext),
                        )
                    }
                    val imgGen = if (canUseCloud && provider != null) ByokHttpSlideImageGenerator(provider) else null
                    val outcome = AndroidNativeVideoRenderer(
                        context = context.applicationContext,
                        narrationSynthesizer = synth,
                        assetResolver = { id -> assetRepository?.resolveAssetPath(id) },
                        slideImageGenerator = imgGen,
                        assetMetadataResolver = { id -> assetRepository?.get(id) },
                    ).render(
                        request = reframed,
                        sessionId = null,
                        outputDir = outputDir,
                        isCancelled = { EmergencyStopBus.GLOBAL.isKilled() },
                    )
                    mainHandler.post {
                        rendering = false
                        when (outcome) {
                            is VideoRenderOutcome.Success -> {
                                val saved = store.upsert(outcome.artifact)
                                store.saveStoryboardJson(saved.videoId, VideoStoryboardCodec.encode(reframed))
                                val posterFile = File(outputDir, "${reframed.videoId}_poster.png")
                                if (posterFile.isFile && posterFile.length() > 0L) {
                                    store.updatePosterPath(saved.videoId, posterFile.path)
                                }
                                statusBanner.text = "已生成：${saved.title} · " + VideoGalleryExporter.displayMeta(
                                    saved.durationMs, saved.widthPx, saved.heightPx, saved.hasAudio, saved.fileSizeBytes,
                                )
                                onSampleRendered?.invoke(VideoDeliveryCardPayload.fromArtifact(saved))
                                refreshListRef()
                            }
                            is VideoRenderOutcome.Failure -> {
                                val message = outcome.message.ifBlank { "重新合成失败，请稍后再试。" }
                                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
                                statusBanner.text = message
                            }
                        }
                        applyCustomPalette()
                    }
                }
            }.apply {
                name = "abel-video-reframe"
                isDaemon = true
                start()
            }
        }

        fun refreshList() {
            listHost.removeAllViews()
            val items = store.list(20)
            if (items.isEmpty()) {
                listHost.addView(
                    TextView(context).apply {
                        text = "还没有作品，点「试做示例」马上体验。"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.CAPTION_SP)
                        setTextColor(palette.textSecondary)
                        setPadding(0, context.dp(8), 0, context.dp(4))
                    },
                )
                return
            }
            for (chunk in items.chunked(2)) {
                val gridRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (item in chunk) {
                    val card = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(context.dp(10), context.dp(10), context.dp(10), context.dp(10))
                        background = MarsDrawables.roundedRect(
                            context,
                            palette.bgSurfaceAlt,
                            palette.borderSubtle,
                            MarsShape.CARD_RADIUS_DP,
                        )
                        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
                        isClickable = true
                        isFocusable = true
                        contentDescription = "播放作品：${item.title}"
                    }
                    val cover = FrameLayout(context).apply {
                        background = MarsDrawables.roundedRect(
                            context,
                            palette.bgSurface,
                            palette.borderSubtle,
                            MarsShape.TABLE_RADIUS_DP,
                        )
                        clipChildren = true
                        clipToPadding = true
                    }
                    val coverFile = listOfNotNull(
                        item.thumbnailPath?.takeIf { it.isNotBlank() }?.let(::File),
                        File(outputDir, "${item.videoId}_poster.png"),
                    ).firstOrNull { it.isFile && it.length() > 0L }
                    val coverBitmap = coverFile?.let { file ->
                        runCatching { BitmapFactory.decodeFile(file.path) }.getOrNull()
                    }
                    if (coverBitmap != null) {
                        cover.addView(
                            ImageView(context).apply {
                                scaleType = ImageView.ScaleType.CENTER_CROP
                                contentDescription = "视频封面"
                                setImageBitmap(coverBitmap)
                            },
                            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
                        )
                    } else {
                        cover.addView(
                            TextView(context).apply {
                                text = "▶"
                                contentDescription = "视频封面占位"
                                gravity = Gravity.CENTER
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                                setTextColor(palette.textSecondary)
                                includeFontPadding = false
                            },
                            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT),
                        )
                    }
                    card.addView(cover, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, context.dp(132)))
                    card.addView(
                        TextView(context).apply {
                            text = item.title
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BODY_SP)
                            typeface = Typeface.DEFAULT_BOLD
                            includeFontPadding = false
                            setTextColor(palette.textPrimary)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = context.dp(8)
                        },
                    )
                    card.addView(
                        TextView(context).apply {
                            text = simplifiedWorkMeta(item.durationMs, item.widthPx, item.heightPx)
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.BADGE_SP)
                            fontFeatureSettings = MarsType.TABULAR_NUMS
                            includeFontPadding = false
                            setTextColor(palette.textSecondary)
                        },
                        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                            topMargin = context.dp(4)
                        },
                    )
                    card.setOnClickListener {
                        val mp4File = item.mp4Path?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
                        if (mp4File == null) {
                            Toast.makeText(context, "视频还在准备中，请稍后再看", Toast.LENGTH_SHORT).show()
                            return@setOnClickListener
                        }
                        val savedJson = store.getStoryboardJson(item.videoId).orEmpty()
                        val hasStoryboard = savedJson.isNotBlank()
                        val targetAspect = if (item.widthPx > item.heightPx) {
                            VideoAspectRatio.PORTRAIT_9_16
                        } else {
                            VideoAspectRatio.LANDSCAPE_16_9
                        }
                        val reframeLabel = if (targetAspect == VideoAspectRatio.PORTRAIT_9_16) "转竖屏" else "转横屏"
                        VideoPlayerDialog.show(
                            context = context,
                            mp4File = mp4File,
                            title = item.title,
                            palette = palette,
                            onReframe = if (hasStoryboard) {
                                {
                                    when {
                                        rendering -> Toast.makeText(context, "正在合成视频，请稍候…", Toast.LENGTH_SHORT).show()
                                        EmergencyStopBus.GLOBAL.isKilled() -> {
                                            statusBanner.text = "当前处于急停状态，已禁止渲染。"
                                            statusBanner.visibility = View.VISIBLE
                                        }
                                        elderCare -> {
                                            statusBanner.text = "关怀模式下已锁定视频工坊。"
                                            statusBanner.visibility = View.VISIBLE
                                        }
                                        else -> launchReframe(savedJson, targetAspect)
                                    }
                                }
                            } else {
                                null
                            },
                            reframeLabel = if (hasStoryboard) reframeLabel else null,
                            onDelete = {
                                store.delete(item.videoId)
                                refreshList()
                            },
                        )
                    }
                    gridRow.addView(card, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (gridRow.childCount > 0) marginStart = context.dp(8)
                    })
                }
                if (chunk.size == 1) {
                    gridRow.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f).apply { marginStart = context.dp(8) })
                }
                listHost.addView(gridRow, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    if (listHost.childCount > 0) topMargin = context.dp(8)
                })
            }
        }
        refreshListRef = { refreshList() }
        paletteHooks += { refreshStyleVisuals() }

        root.addView(titleView)
        root.addView(
            subtitleView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(4)
            },
        )
        root.addView(
            promptInput,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(12)
            },
        )
        root.addView(
            sampleButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )
        root.addView(
            statusBanner,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(8)
            },
        )
        root.addView(
            styleWrap,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(10)
            },
        )
        root.addView(
            worksTitle,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(14)
            },
        )
        root.addView(
            listHost,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(2)
            },
        )
        root.addView(
            advancedToggle,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(10)
            },
        )
        root.addView(
            cloudAdvancedBox,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = context.dp(6)
            },
        )

        sampleButton.setOnClickListener {
            if (rendering) return@setOnClickListener
            if (EmergencyStopBus.GLOBAL.isKilled()) {
                statusBanner.text = "当前处于急停状态，已禁止渲染。"
                statusBanner.visibility = View.VISIBLE
                return@setOnClickListener
            }
            if (elderCare) {
                statusBanner.text = "关怀模式下已锁定视频工坊。"
                statusBanner.visibility = View.VISIBLE
                return@setOnClickListener
            }
            rendering = true
            sampleButton.isEnabled = false
            sampleButton.text = "正在合成视频…"
            val useCloud = cloudVoiceSwitch.isChecked && hasCloudConfig
            statusBanner.text = if (useCloud) {
                "正在合成示例视频（含云端配音、配图与本机配乐）…"
            } else {
                "正在合成示例视频（本机离线完成，不联网）…"
            }
            statusBanner.visibility = View.VISIBLE
            Thread {
                val request = VideoStudioChatTools.createSampleStoryboard(
                    localOnly = !useCloud,
                    lookPreset = selectedLook,
                    overlayFx = selectedFx,
                )
                val synth = if (useCloud && cloudConfigProvider != null) {
                    CompositeNarrationSynthesizer(
                        cloudTts = ByokCloudTtsSynthesizer(cloudConfigProvider),
                        localTts = AndroidTtsNarrationSynthesizer(context.applicationContext),
                        neuralLocalTts = SherpaNeuralTtsSynthesizer(context.applicationContext),
                    )
                } else {
                    CompositeNarrationSynthesizer(
                        cloudTts = ByokCloudTtsSynthesizer(configProvider = { null }),
                        localTts = AndroidTtsNarrationSynthesizer(context.applicationContext),
                        neuralLocalTts = SherpaNeuralTtsSynthesizer(context.applicationContext),
                    )
                }
                val imgGen = if (useCloud && cloudConfigProvider != null) ByokHttpSlideImageGenerator(cloudConfigProvider) else null
                val outcome = AndroidNativeVideoRenderer(
                    context = context.applicationContext,
                    narrationSynthesizer = synth,
                    assetResolver = { id -> assetRepository?.resolveAssetPath(id) },
                    slideImageGenerator = imgGen,
                    assetMetadataResolver = { id -> assetRepository?.get(id) },
                ).render(
                    request = request,
                    sessionId = null,
                    outputDir = outputDir,
                    isCancelled = { EmergencyStopBus.GLOBAL.isKilled() },
                )
                mainHandler.post {
                    rendering = false
                    sampleButton.isEnabled = true
                    sampleButton.text = "试做示例"
                    when (outcome) {
                        is VideoRenderOutcome.Success -> {
                            val saved = store.upsert(outcome.artifact)
                            store.saveStoryboardJson(saved.videoId, VideoStoryboardCodec.encode(request))
                            val posterFile = File(outputDir, "${request.videoId}_poster.png")
                            if (posterFile.isFile && posterFile.length() > 0L) {
                                store.updatePosterPath(saved.videoId, posterFile.path)
                            }
                            statusBanner.text = "已生成：${saved.title} · " + VideoGalleryExporter.displayMeta(
                                saved.durationMs, saved.widthPx, saved.heightPx, saved.hasAudio, saved.fileSizeBytes,
                            )
                            onSampleRendered?.invoke(VideoDeliveryCardPayload.fromArtifact(saved))
                            refreshList()
                        }
                        is VideoRenderOutcome.Failure -> {
                            statusBanner.text = outcome.message
                        }
                    }
                    applyCustomPalette()
                }
            }.apply {
                name = "abel-video-sample"
                isDaemon = true
                start()
            }
        }

        val scroll = ScrollView(context).apply {
            isFillViewport = false
            addView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val builder = MarsLegacyPanelStyler.dialogBuilder(context, palette)
            .setView(scroll)
            .setPositiveButton("关闭", null)
        val shown = MarsLegacyPanelStyler.showDialog(builder, palette)
        shownDialog = shown
        // Re-apply palette AFTER showDialog so MarsLegacyPanelStyler cannot overwrite onFill text.
        applyCustomPalette()
        refreshAssetCount()
        refreshCloudStatus()
        refreshPresetVisuals()
        refreshStyleVisuals()
        refreshList()
        setAdvancedExpanded(false)
        shown.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        shown.getButton(AlertDialog.BUTTON_POSITIVE)?.let { btn ->
            btn.minHeight = maxOf(btn.minHeight, context.dp(MarsDimens.MIN_TOUCH_TARGET_DP))
        }
    }

    /** Plain-language one-line summary of the current cloud-video configuration. */
    private fun describeCloudStatus(cfg: VideoCloudProviderConfig?, settings: VideoStudioCloudSettings): String {
        val preset = cfg?.preset ?: settings.preset
        if (preset == CloudVideoPreset.LOCAL_ONLY) {
            return "云端出片：仅本机离线（免费、不联网）"
        }
        if (cfg == null || cfg.apiKey.isBlank()) {
            return "云端出片：${preset.labelZh} · 还没填好服务密钥"
        }
        if (!ProactiveUrlPolicy.isAllowedHttpsUrl(cfg.resolvedBaseUrl())) {
            return "云端出片：${preset.labelZh} · 服务地址不安全，已停用"
        }
        return "云端出片：${preset.labelZh} · 已就绪（改单幕会复用已生成镜头，不重复扣费）"
    }

    private fun optionRow(context: Context, palette: MarsPalette, label: String): TextView = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
        includeFontPadding = false
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(4), context.dp(6), context.dp(4), context.dp(6))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setTextColor(palette.textSecondary)
    }

    private fun miniButton(
        context: Context,
        palette: MarsPalette,
        label: String,
        primary: Boolean,
        onClick: () -> Unit,
    ): TextView = miniButtonWithDescription(context, palette, label, label, primary, onClick)

    private fun miniButtonWithDescription(
        context: Context,
        palette: MarsPalette,
        label: String,
        description: String,
        primary: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(context).apply {
        text = label
        contentDescription = description
        gravity = Gravity.CENTER
        typeface = Typeface.DEFAULT_BOLD
        setTextSize(TypedValue.COMPLEX_UNIT_SP, MarsType.TABLE_SP)
        includeFontPadding = false
        minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)
        setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        isClickable = true
        isFocusable = true
        setTextColor(if (primary) palette.onFill else palette.textPrimary)
        background = MarsLegacyPanelStyler.ripple(
            palette,
            if (primary) MarsDrawables.capsule(context, palette.accentPrimary)
            else MarsDrawables.capsule(context, palette.bgSurface, palette.borderSubtle),
        )
        setOnClickListener { onClick() }
    }
}
