package org.mobileagent.v2.app.video

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.io.File
import kotlin.math.roundToInt

/**
 * JVM contract tests for the OPT-VIDEO-POLISH wave:
 * 1) VideoAssetRepository idempotent PRAGMA table_info migration (no duplicate-column noise),
 * 2) CinematicLightingEngine `intensityScale` softening + HTML_CANVAS generalized transition cache,
 * 3) one-tap reframe title dedupe + neural TTS management slot + eye-care/touch contracts.
 */
class VideoWaveAPolishTest {

    private class RecordingSqliteStore(private val delegate: SqliteStore) : SqliteStore {
        val executed = mutableListOf<String>()
        val queried = mutableListOf<String>()

        override fun <T> transaction(block: SqliteTransaction.() -> T): T = delegate.transaction {
            val outer = this
            val recorder = object : SqliteTransaction {
                override fun execute(sql: String, args: List<Any?>): Int {
                    executed += sql
                    return outer.execute(sql, args)
                }

                override fun query(sql: String, args: List<Any?>): List<Map<String, Any?>> {
                    queried += sql
                    return outer.query(sql, args)
                }
            }
            recorder.block()
        }
    }

    @Test
    fun assetRepositoryRepeatedInitUsesPragmaTableInfoWithoutAlterNoise() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val recorder = RecordingSqliteStore(sqlite)
            val first = VideoAssetRepository(recorder)
            assertNotNull(first)
            assertTrue(
                recorder.queried.any { it.contains("PRAGMA table_info(video_studio_assets)") },
                "init must inspect existing columns via PRAGMA table_info",
            )
            assertEquals(
                0,
                recorder.executed.count { it.startsWith("ALTER TABLE", ignoreCase = true) },
                "fresh schema must not execute blind ALTER TABLE statements",
            )

            recorder.executed.clear()
            recorder.queried.clear()
            val second = VideoAssetRepository(recorder)
            assertNotNull(second)
            assertTrue(
                recorder.queried.any { it.contains("PRAGMA table_info(video_studio_assets)") },
                "repeated init must re-check PRAGMA table_info",
            )
            assertEquals(
                0,
                recorder.executed.count { it.startsWith("ALTER TABLE", ignoreCase = true) },
                "repeated init must not trigger duplicate-column ALTER TABLE noise",
            )
        }
    }

    @Test
    fun legacyAssetsTableMigratesOnlyMissingColumnsThenStaysSilent() {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            sqlite.transaction {
                execute(
                    """CREATE TABLE video_studio_assets (
                        asset_id TEXT PRIMARY KEY NOT NULL,
                        label TEXT NOT NULL,
                        file_path TEXT NOT NULL,
                        width_px INTEGER NOT NULL,
                        height_px INTEGER NOT NULL,
                        orientation TEXT NOT NULL,
                        file_size_bytes INTEGER NOT NULL,
                        sha256 TEXT NOT NULL,
                        created_at_ms INTEGER NOT NULL
                    )""",
                )
            }
            val recorder = RecordingSqliteStore(sqlite)
            val repo = VideoAssetRepository(recorder)
            val adds = recorder.executed.filter { it.startsWith("ALTER TABLE", ignoreCase = true) }
            assertEquals(5, adds.size, "legacy table must add exactly the 5 missing columns: $adds")
            for (column in listOf("media_kind", "duration_ms", "focal_x", "focal_y", "poster_path")) {
                assertTrue(adds.any { it.contains("ADD COLUMN $column") }, "missing ALTER for $column")
            }
            val columns = sqlite.transaction {
                query("PRAGMA table_info(video_studio_assets)").mapNotNull { it["name"]?.toString() }.toSet()
            }
            assertTrue(
                columns.containsAll(listOf("media_kind", "duration_ms", "focal_x", "focal_y", "poster_path")),
                "migrated columns missing: $columns",
            )
            assertTrue(repo.list(5).isEmpty())

            recorder.executed.clear()
            recorder.queried.clear()
            VideoAssetRepository(recorder)
            assertEquals(
                0,
                recorder.executed.count { it.startsWith("ALTER TABLE", ignoreCase = true) },
                "second init on migrated table must not re-run any ALTER TABLE",
            )
            assertTrue(recorder.queried.any { it.contains("PRAGMA table_info(video_studio_assets)") })
        }
    }

    @Test
    fun assetRepositorySourceHasNoBlindAlterCatch() {
        val src = source("VideoAssetRepository.kt")
        val migrate = src.substringAfter("private fun migrateLegacyColumns()")
            .substringBefore("fun storeSanitizedImageBytes")
        assertTrue(migrate.contains("store.transaction"))
        assertTrue(migrate.contains("PRAGMA table_info(video_studio_assets)"))
        assertTrue(migrate.contains(".mapNotNull { it[\"name\"]?.toString() }"))
        assertTrue(migrate.contains(".toSet()"))
        for (column in listOf("media_kind", "duration_ms", "focal_x", "focal_y", "poster_path")) {
            assertTrue(migrate.contains("\"$column\""), "migrate block missing column key $column")
        }
        assertEquals(5, Regex("ADD COLUMN").findAll(migrate).count(), "migrate block must keep exactly 5 column definitions")
        assertFalse(migrate.contains("try {"), "migrate block must not wrap ALTER TABLE in try/catch")
        assertFalse(migrate.contains("catch (_: Throwable)"))
        assertFalse(src.contains("catch (_: Throwable)"), "repository must not swallow Throwable for duplicate columns")
    }

    @Test
    fun cinematicForeLightingSupportsIntensityScaleWithSafeDefaultAndEarlyReturn() {
        val src = source("CinematicLightingEngine.kt")
        assertTrue(src.contains("intensityScale: Float = 1f"))
        assertTrue(src.contains("val intensity = if (intensityScale.isFinite()) intensityScale.coerceIn(0f, 1f) else 1f"))
        assertTrue(src.contains("if (intensity <= 0.005f) return"))
        val fore = src.substringAfter("fun drawForeLightingAndOptics(").substringBefore("fun drawLetterboxBars(")
        assertTrue(fore.contains("scaleAlpha("), "fore optics must scale alpha via scaleAlpha")
        assertTrue(
            Regex("scaleAlpha\\(").findAll(fore).count() >= 28,
            "every fore withAlpha call must route through scaleAlpha",
        )
        assertTrue(fore.contains("withAlpha(WARM_PEACH, scaleAlpha(0x9A, intensity))"))
        assertTrue(fore.contains("withAlpha(WARM_IVORY, scaleAlpha(0xE0, intensity))"))
        for (helper in listOf("drawHalation(", "drawBokehRings(", "drawDirectionalKey(", "drawGodRays(", "drawWindowGobo(", "drawRimEdgeGlow(")) {
            val callSite = fore.indexOf(helper)
            assertTrue(callSite >= 0, "fore must call $helper")
            val callLine = fore.substring(callSite, fore.indexOf(')', callSite) + 1)
            assertTrue(callLine.contains("intensity"), "$helper must receive intensity: $callLine")
        }
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        assertFalse(banned.containsMatchIn(src), "CinematicLightingEngine must not contain pure black/white")
    }

    @Test
    fun scaleAlphaKeepsDefaultIdentityAndScalesHtmlSoftening() {
        assertEquals(0xE0, CinematicLightingEngine.scaleAlpha(0xE0, 1f))
        assertEquals(0xE0, CinematicLightingEngine.scaleAlpha(0xE0, 1.5f), "out-of-range intensity clamps to 1f")
        assertEquals(0xE0, CinematicLightingEngine.scaleAlpha(0xE0, Float.NaN), "non-finite intensity falls back to 1f")
        assertEquals(0, CinematicLightingEngine.scaleAlpha(0xE0, 0f))
        assertEquals((0xE0 * 0.34f).roundToInt(), CinematicLightingEngine.scaleAlpha(0xE0, 0.34f))
        assertEquals((0xE0 * 0.72f).roundToInt(), CinematicLightingEngine.scaleAlpha(0xE0, 0.72f))
        assertTrue(CinematicLightingEngine.scaleAlpha(0xE0, 0.34f) < CinematicLightingEngine.scaleAlpha(0xE0, 0.72f))
        assertTrue(CinematicLightingEngine.scaleAlpha(0xE0, 0.72f) < CinematicLightingEngine.scaleAlpha(0xE0, 1f))
        assertEquals(255, CinematicLightingEngine.scaleAlpha(300, 1f))
        assertEquals(0, CinematicLightingEngine.scaleAlpha(-5, 1f))
        assertEquals(0xE0, CinematicLightingEngine.scaleAlpha(0xE0, 0.999f), "boundary 0.999 stays pixel-identical")
        assertEquals((0xE0 * 0.99f).roundToInt(), CinematicLightingEngine.scaleAlpha(0xE0, 0.99f))
    }

    @Test
    fun rendererGeneralizesHtmlCanvasCacheAndSoftensHtmlForeOptics() {
        val src = source("VideoSlideCanvasRenderer.kt")
        assertTrue(src.contains("if (prevIsHtmlCanvas && htmlFrameProvider != null)"))
        assertFalse(src.contains("currIsHtmlCanvas"), "cache condition must no longer require currIsHtmlCanvas")
        assertFalse(src.contains("prevIsHtmlCanvas && currIsHtmlCanvas"))
        assertTrue(src.contains("val drewHtmlCanvas = htmlFrame != null && !htmlFrame.isRecycled"))
        val foreIdx = src.indexOf("CinematicLightingEngine.drawForeLightingAndOptics(")
        assertTrue(foreIdx >= 0)
        val foreCall = src.substring(foreIdx, minOf(src.length, foreIdx + 700))
        assertTrue(foreCall.contains("intensityScale = if (drewHtmlCanvas)"))
        assertTrue(foreCall.contains("if (!explicitSlideLightRig)"))
        assertTrue(foreCall.contains("if (rig == CinematicLightRig.ANAMORPHIC_FLARE) 0.34f else 0.72f"))
        assertTrue(foreCall.contains("else {\n                1f"), "non-HTML slides must keep full 1f intensity")
        assertTrue(foreCall.contains("0f"), "HTML_CANVAS with only global-inherited rig must pass 0f")
    }

    @Test
    fun buildReframedTitleRoundTripsWithoutSuffixStacking() {
        assertEquals("春日散步（竖屏版）", buildReframedTitle("春日散步", VideoAspectRatio.PORTRAIT_9_16))
        assertEquals("春日散步（横屏版）", buildReframedTitle("春日散步", VideoAspectRatio.LANDSCAPE_16_9))
        val portrait = buildReframedTitle("春日散步", VideoAspectRatio.PORTRAIT_9_16)
        val backToLandscape = buildReframedTitle(portrait, VideoAspectRatio.LANDSCAPE_16_9)
        assertEquals("春日散步（横屏版）", backToLandscape)
        val backToPortrait = buildReframedTitle(backToLandscape, VideoAspectRatio.PORTRAIT_9_16)
        assertEquals("春日散步（竖屏版）", backToPortrait)
        assertEquals("春日散步（竖屏版）", buildReframedTitle("  春日散步（横屏版）  ", VideoAspectRatio.PORTRAIT_9_16))
        assertEquals("春日散步（横屏版）", buildReframedTitle("春日散步（横屏版）（竖屏版）", VideoAspectRatio.LANDSCAPE_16_9))
        assertFalse(buildReframedTitle("", VideoAspectRatio.PORTRAIT_9_16).isBlank())
        val bounded = buildReframedTitle("长".repeat(120), VideoAspectRatio.PORTRAIT_9_16)
        assertTrue(bounded.length <= VideoStoryboardPolicy.MAX_TITLE_CHARS)
        assertTrue(bounded.endsWith("（竖屏版）"))
        assertFalse(bounded.contains("（横屏版）"))
    }

    @Test
    fun deliveryCardSourceExposesReframeAndNeuralTtsSlotAndEyeCareContracts() {
        val src = source("VideoDeliveryCardView.kt")
        val playerBlock = src.substringAfter("object VideoPlayerDialog").substringBefore("object VideoStudioManagerDialog")
        val managerBlock = src.substringAfter("object VideoStudioManagerDialog")
        assertTrue(src.contains("neuralTtsStatusProvider: (() -> String)? = null"))
        assertTrue(src.contains("onOpenNeuralTtsManager: (() -> Unit)? = null"))
        assertTrue(src.contains("离线神经配音"))
        assertTrue(src.contains("管理离线神经配音"))
        assertTrue(
            managerBlock.contains("cloudAdvancedBox.addView(neuralTtsManagerBtn"),
            "neural TTS manager entry must be tucked into the collapsed advanced box",
        )
        assertTrue(managerBlock.contains("cloudAdvancedBox.addView(neuralTtsStatusView"))
        assertTrue(managerBlock.contains("cloudAdvancedBox.addView(assetsRow"))
        assertTrue(src.contains("discoverModelSpec(File(context.filesDir, \"models/tts\"))"))
        assertTrue(src.contains("转横屏"))
        assertTrue(src.contains("转竖屏"))
        assertTrue(playerBlock.contains("reframeLabel"), "reframeLabel must be routed into VideoPlayerDialog")
        assertTrue(playerBlock.contains("onReframe"), "onReframe must be routed into VideoPlayerDialog")
        assertTrue(playerBlock.contains("onDelete"), "onDelete must be routed into VideoPlayerDialog")
        assertTrue(playerBlock.contains("一键切换画幅重渲"))
        assertTrue(src.contains("store.getStoryboardJson(item.videoId)"))
        assertTrue(src.contains("VideoStoryboardCodec.decode(savedJson)"))
        assertTrue(src.contains("VideoStoryboardCodec.reframe(decoded, targetAspect)"))
        assertTrue(src.contains("abel-video-reframe"))
        assertTrue(src.contains("正在合成视频，请稍候…"))
        assertTrue(src.contains("EmergencyStopBus.GLOBAL.isKilled()"))
        assertTrue(src.contains("elderCare"))
        assertTrue(src.contains("buildReframedTitle(decoded.title, targetAspect)"))
        val paletteBlock = src.substringAfter("fun applyCustomPalette()").substringBefore("fun launchReframe(")
        assertTrue(paletteBlock.contains("neuralTtsStatusView.setTextColor(palette.textSecondary)"))
        assertTrue(paletteBlock.contains("neuralTtsManagerBtn.setTextColor(palette.textPrimary)"))
        assertTrue(paletteBlock.contains("neuralTtsManagerBtn.background"))
        assertTrue(src.contains("minHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        assertTrue(src.contains("minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        val banned = Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        assertFalse(banned.containsMatchIn(src), "VideoDeliveryCardView must not contain pure black/white")
        assertFalse(src.contains("Color." + "parseColor"))
        assertFalse(src.contains("addJavascript" + "Interface("))
        assertFalse(src.contains("MARS_ATMOSPHERE_GRADIENT"))
    }

    @Test
    fun simplifiedStylesProvideFiveCuratedMappings() {
        assertEquals(5, SIMPLIFIED_STYLES.size)
        assertEquals(listOf("warm_doc", "cinema", "vintage_film", "energetic", "clean"), SIMPLIFIED_STYLES.map { it.id })
        assertEquals(listOf("暖调纪录", "电影感", "复古胶片", "活力节奏", "纯净"), SIMPLIFIED_STYLES.map { it.labelZh })
        assertEquals(listOf("warm_bokeh", "light_leak", "film_grain_8mm", "bass_pulse", "none"), SIMPLIFIED_STYLES.map { it.overlayFx })
        assertEquals(
            listOf(
                VideoStyleChip("warm_doc", "暖调纪录", "abel_warm_film", "warm_bokeh"),
                VideoStyleChip("cinema", "电影感", "teal_amber_cinema", "light_leak"),
                VideoStyleChip("vintage_film", "复古胶片", "abel_warm_film", "film_grain_8mm"),
                VideoStyleChip("energetic", "活力节奏", "golden_hour", "bass_pulse"),
                VideoStyleChip("clean", "纯净", "abel_warm_film", "none"),
            ),
            SIMPLIFIED_STYLES,
        )
        val src = source("VideoDeliveryCardView.kt")
        for (chip in SIMPLIFIED_STYLES) {
            assertTrue(
                src.contains(
                    "VideoStyleChip(\"${chip.id}\", \"${chip.labelZh}\", \"${chip.lookPreset}\", \"${chip.overlayFx}\")",
                ),
                "source must declare curated style ${chip.id}",
            )
        }
        assertFalse(src.contains("电影影调"), "legacy two-row look grid must be removed")
        assertFalse(src.contains("画面氛围"), "legacy two-row atmosphere grid must be removed")
        assertFalse(src.contains("LOOK_OPTIONS"))
        assertFalse(src.contains("FX_OPTIONS"))
        assertTrue(
            src.contains("styleRowTop") && src.contains("styleRowBottom"),
            "five style chips must wrap into two tidy rows without right-edge clipping",
        )
        assertFalse(src.contains("HorizontalScrollView"), "style chips must not rely on a horizontally clipped scroll row")
    }

    @Test
    fun matchSimplifiedStyleMatchesExactThenLookThenFallsBack() {
        for (chip in SIMPLIFIED_STYLES) {
            assertEquals(chip, matchSimplifiedStyle(chip.lookPreset, chip.overlayFx))
        }
        assertEquals("warm_doc", matchSimplifiedStyle("abel_warm_film", "warm_bokeh").id)
        assertEquals("cinema", matchSimplifiedStyle("teal_amber_cinema", "light_leak").id)
        assertEquals("vintage_film", matchSimplifiedStyle("abel_warm_film", "film_grain_8mm").id)
        assertEquals("energetic", matchSimplifiedStyle("golden_hour", "bass_pulse").id)
        assertEquals("clean", matchSimplifiedStyle("abel_warm_film", "none").id)
        // Trim + case normalization.
        assertEquals("energetic", matchSimplifiedStyle("  Golden_Hour ", " BASS_PULSE ").id)
        // Look-only fallback when the overlay pair is not curated.
        assertEquals("cinema", matchSimplifiedStyle("teal_amber_cinema", "unknown_fx").id)
        assertEquals("energetic", matchSimplifiedStyle("golden_hour", "none").id)
        assertEquals("warm_doc", matchSimplifiedStyle("abel_warm_film", "unknown_fx").id)
        // Unknown look always falls back to warm_doc.
        assertEquals("warm_doc", matchSimplifiedStyle("noir_silver", "none").id)
        assertEquals("warm_doc", matchSimplifiedStyle("", "").id)
        assertEquals("warm_doc", matchSimplifiedStyle("unknown", "light_leak").id)
    }

    @Test
    fun simplifiedWorkMetaFormatsDurationAndOrientation() {
        assertEquals("25s · 竖屏", simplifiedWorkMeta(25_000L, 720, 1280))
        assertEquals("25s · 横屏", simplifiedWorkMeta(25_000L, 1280, 720))
        assertEquals("0s · 竖屏", simplifiedWorkMeta(0L, 720, 1280))
        assertEquals("5s · 方屏", simplifiedWorkMeta(5_000L, 1080, 1080))
        assertEquals("01:00 · 横屏", simplifiedWorkMeta(59_500L, 1280, 720))
        assertEquals("01:05 · 竖屏", simplifiedWorkMeta(65_000L, 720, 1280))
    }

    @Test
    fun studioFirstScreenSimplifiesToThreeElementsAndGridCardsHaveNoButtons() {
        val src = source("VideoDeliveryCardView.kt")
        val managerBlock = src.substringAfter("object VideoStudioManagerDialog")
        // Prompt input + primary sample button + five style chips.
        assertTrue(managerBlock.contains("onCreateFromPrompt: ((String) -> Unit)? = null"))
        assertTrue(managerBlock.contains("输入想法就能做短视频，本机免费合成。"))
        assertTrue(managerBlock.contains("想做什么视频？"))
        assertTrue(managerBlock.contains("可在聊天里直接说，或先点下方「试做示例」"))
        assertTrue(managerBlock.contains("text = \"试做示例\""))
        assertTrue(managerBlock.contains("contentDescription = \"试做示例视频\""))
        assertTrue(managerBlock.contains("EditorInfo.IME_ACTION_GO"))
        assertTrue(managerBlock.contains("styleRowTop") && managerBlock.contains("styleRowBottom"))
        assertTrue(managerBlock.contains("SIMPLIFIED_STYLES"))
        for (label in listOf("暖调纪录", "电影感", "复古胶片", "活力节奏", "纯净")) {
            assertTrue(src.contains(label), "first screen style chip $label must be declared in SIMPLIFIED_STYLES")
        }
        // 2-column "我的作品" poster grid.
        assertTrue(managerBlock.contains("还没有作品，点「试做示例」马上体验。"))
        assertTrue(managerBlock.contains("items.chunked(2)"))
        val listBlock = managerBlock.substringAfter("fun refreshList()").substringBefore("refreshListRef = { refreshList() }")
        assertTrue(listBlock.contains("VideoPlayerDialog.show("))
        assertTrue(listBlock.contains("item.title"))
        assertTrue(listBlock.contains("maxLines = 1"))
        assertTrue(listBlock.contains("TextUtils.TruncateAt.END"))
        assertTrue(listBlock.contains("MarsType.TABULAR_NUMS"))
        assertTrue(listBlock.contains("simplifiedWorkMeta("))
        assertTrue(listBlock.contains("thumbnailPath"))
        assertTrue(listBlock.contains("_poster.png"))
        assertTrue(listBlock.contains("store.getStoryboardJson(item.videoId)"))
        assertTrue(listBlock.contains("onReframe"))
        assertTrue(listBlock.contains("onDelete = {"))
        assertTrue(listBlock.contains("store.delete(item.videoId)"))
        assertTrue(listBlock.contains("chunk.size == 1"))
        assertTrue(listBlock.contains("LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)"))
        assertTrue(listBlock.contains("isClickable = true"))
        assertTrue(listBlock.contains("minimumHeight = context.dp(MarsDimens.MIN_TOUCH_TARGET_DP)"))
        // Gallery cards carry zero action buttons.
        assertFalse(listBlock.contains("miniButton"), "gallery cards must not carry any action buttons")
        assertFalse(listBlock.contains("分享"))
        assertFalse(listBlock.contains("存相册"))
        assertFalse(listBlock.contains("删除"))
        assertFalse(listBlock.contains("播放视频"))
        // Collapsed advanced area owns asset import + neural TTS manager slot.
        assertTrue(managerBlock.contains("cloudAdvancedBox.addView(assetsRow"))
        assertTrue(managerBlock.contains("cloudAdvancedBox.addView(neuralTtsStatusView"))
        assertTrue(managerBlock.contains("cloudAdvancedBox.addView(neuralTtsManagerBtn"))
        val firstScreen = managerBlock.substringAfter("root.addView(titleView)").substringBefore("root.addView(worksTitle)")
        assertFalse(firstScreen.contains("导入照片或视频"), "asset import must not sit on the first screen")
        assertFalse(firstScreen.contains("清空素材"))
        // Player dialog owns share / save / reframe / delete.
        val playerBlock = src.substringAfter("object VideoPlayerDialog").substringBefore("object VideoStudioManagerDialog")
        assertTrue(playerBlock.contains("onReframe: (() -> Unit)? = null"))
        assertTrue(playerBlock.contains("reframeLabel: String? = null"))
        assertTrue(playerBlock.contains("onDelete: (() -> Unit)? = null"))
        assertTrue(playerBlock.contains("\"分享\""))
        assertTrue(playerBlock.contains("\"存相册\""))
        assertTrue(playerBlock.contains("\"删除\""))
        assertTrue(playerBlock.contains("reframeLabel"))
        assertTrue(playerBlock.contains("其他播放器"))
        assertTrue(playerBlock.contains("\"关闭\""))
        assertTrue(playerBlock.contains("videoView.stopPlayback()"))
        assertTrue(playerBlock.contains("shareButton.setTextColor(palette.onFill)"))
    }

    private fun source(name: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app/video"),
            File("app/src/main/kotlin/org/mobileagent/v2/app/video"),
        ).first(File::isDirectory)
        return File(root, name).readText()
    }
}