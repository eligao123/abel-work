package org.mobileagent.v2.app.video

import java.io.File
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import java.sql.DriverManager

class VideoCinemaEndToEndIntegrationTest {

    private class InMemorySqliteStore : SqliteStore {
        private val conn = DriverManager.getConnection("jdbc:sqlite::memory:")
        override fun <T> transaction(block: SqliteTransaction.() -> T): T {
            conn.autoCommit = false
            val tx = object : SqliteTransaction {
                override fun execute(sql: String, params: List<Any?>): Int =
                    conn.prepareStatement(sql).use { stmt ->
                        params.forEachIndexed { idx, v -> stmt.setObject(idx + 1, v) }
                        stmt.executeUpdate()
                    }
                override fun query(sql: String, params: List<Any?>): List<Map<String, Any?>> =
                    conn.prepareStatement(sql).use { stmt ->
                        params.forEachIndexed { idx, v -> stmt.setObject(idx + 1, v) }
                        stmt.executeQuery().use { rs ->
                            val meta = rs.metaData
                            val out = ArrayList<Map<String, Any?>>()
                            while (rs.next()) {
                                val row = LinkedHashMap<String, Any?>()
                                for (c in 1..meta.columnCount) row[meta.getColumnName(c)] = rs.getObject(c)
                                out += row
                            }
                            out
                        }
                    }
            }
            return try {
                val res = tx.block()
                conn.commit()
                res
            } catch (t: Throwable) {
                conn.rollback()
                throw t
            } finally {
                conn.autoCommit = true
            }
        }
        fun close() = conn.close()
    }

    @Test
    fun canonicalAndLegacyCinemaWireAliasesMatch() {
        assertEquals(CinematicLookPreset.TEAL_AMBER_CINEMA, CinematicLookPreset.parse("abel_teal_orange"))
        assertEquals(CinematicLookPreset.GOLDEN_HOUR, CinematicLookPreset.parse("abel_golden_sunset"))
        assertEquals(CinematicLookPreset.NOIR_SILVER, CinematicLookPreset.parse("abel_silver_mono"))
        assertEquals(CinematicLookPreset.ABEL_WARM_FILM, CinematicLookPreset.parse("abel_warm_film"))
        assertEquals(VideoOverlayFx.BASS_PULSE, VideoOverlayFx.parse("beat_rhythm"))
        assertEquals(VideoOverlayFx.FILM_GRAIN_8MM, VideoOverlayFx.parse("film_grain"))
        assertEquals(VideoOverlayFx.FILM_GRAIN_8MM, VideoOverlayFx.parse("film_grain_8mm"))
        assertEquals(VideoSlideLayout.VIDEO_CLIP, VideoSlideLayout.parse("VIDEO_CLIP"))
        assertEquals(VideoSlideLayout.VIDEO_CLIP, VideoSlideLayout.parse("b_roll"))
    }

    @Test
    fun chatToolSchemasExposeCinemaFieldsAndNineTransitions() {
        for (spec in listOf(VideoStudioChatTools.RENDER_SPEC, VideoStudioChatTools.PREVIEW_CHECK_SPEC)) {
            @Suppress("UNCHECKED_CAST")
            val props = spec.parametersSchema["properties"] as Map<String, Any?>
            assertTrue(props.containsKey("look_preset"))
            assertTrue(props.containsKey("light_rig"))
            assertTrue(props.containsKey("overlay_fx"))
            assertTrue(props.containsKey("letterbox_enabled"))
            assertTrue(props.containsKey("j_cut_enabled"))
            @Suppress("UNCHECKED_CAST")
            val slideProps = ((props["slides"] as Map<String, Any?>)["items"] as Map<String, Any?>)["properties"] as Map<String, Any?>
            @Suppress("UNCHECKED_CAST")
            val layouts = (slideProps["layout"] as Map<String, Any?>)["enum"] as List<String>
            @Suppress("UNCHECKED_CAST")
            val transitions = (slideProps["transition"] as Map<String, Any?>)["enum"] as List<String>
            assertTrue(layouts.containsAll(listOf("HTML_CANVAS", "VIDEO_CLIP")))
            assertEquals(9, transitions.size)
            assertTrue(transitions.containsAll(listOf("WARM_FLASH", "WHIP_ZOOM", "LIGHT_LEAK_CUT", "SHUTTER_WIPE")))
            assertTrue(slideProps.containsKey("video_prompt"))
            assertTrue(slideProps.containsKey("html_template_id"))
            assertTrue(slideProps.containsKey("light_rig"))
            assertTrue(slideProps.containsKey("title_fx"))
        }
    }

    @Test
    fun policyBlocksSecretVideoPromptAndOutsideClipPath(@TempDir tempDir: File) {
        val secretReq = VideoStoryboardRequest(
            videoId = "vid_broll_secret",
            title = "镜头校验",
            slides = listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.VIDEO_CLIP,
                    title = "云端镜头",
                    videoPrompt = "cinematic street sk-proj-1234567890abcdef1234567890",
                ),
            ),
        )
        val secretRes = VideoStoryboardPolicy.validate(secretReq, listOf(tempDir))
        assertTrue(secretRes is VideoValidationResult.Rejected)
        assertEquals(VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET, (secretRes as VideoValidationResult.Rejected).errorCode)

        val outsideFile = File.createTempFile("outside_clip", ".mp4")
        outsideFile.deleteOnExit()
        outsideFile.writeBytes(ByteArray(128))
        val badPathReq = VideoStoryboardRequest(
            videoId = "vid_clip_escape",
            title = "路径越界",
            slides = listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.VIDEO_CLIP,
                    title = "越界片段",
                    videoClipPath = outsideFile.absolutePath,
                ),
            ),
        )
        val pathRes = VideoStoryboardPolicy.validate(badPathReq, listOf(tempDir))
        assertTrue(pathRes is VideoValidationResult.Rejected)
        assertEquals(VideoStoryboardPolicy.ERR_IMAGE_PATH_BLOCKED, (pathRes as VideoValidationResult.Rejected).errorCode)
    }

    @Test
    fun renderPersistsStoryboardAndEditSlidePatchesAndReframes(@TempDir tempDir: File) {
        val db = InMemorySqliteStore()
        try {
            val store = VideoStudioStore(db, managedDir = tempDir)
            val registry = ChatToolRegistry()
            val delivered = mutableListOf<VideoDeliveryCardPayload>()
            var lastRendered: VideoStoryboardRequest? = null
            val fakeRenderer = object : VideoStoryboardRenderer {
                override fun render(
                    request: VideoStoryboardRequest,
                    sessionId: String?,
                    outputDir: File,
                    isCancelled: () -> Boolean,
                ): VideoRenderOutcome {
                    lastRendered = request
                    val mp4 = File(outputDir, "${request.videoId}.mp4").apply { writeBytes(ByteArray(256)) }
                    return VideoRenderOutcome.Success(
                        VideoRenderArtifact(
                            videoId = request.videoId,
                            sessionId = sessionId,
                            title = request.title,
                            status = VideoJobStatus.READY,
                            engineMode = request.engineMode,
                            aspectRatio = request.aspectRatio,
                            theme = request.theme,
                            widthPx = request.aspectRatio.widthPx,
                            heightPx = request.aspectRatio.heightPx,
                            fps = request.fps,
                            durationMs = request.slides.sumOf { it.durationMs },
                            hasAudio = true,
                            fileSizeBytes = mp4.length(),
                            mp4Path = mp4.path,
                            thumbnailPath = null,
                            sha256 = "abc123",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    )
                }
            }
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = tempDir,
                renderer = fakeRenderer,
                allowedImageRoots = listOf(tempDir),
                emergencyStopBus = EmergencyStopBus(),
                onVideoDelivered = { _, payload -> delivered += payload },
            )
            val allowed = setOf(VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER, VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE)
            val renderArgs = StrictJsonCodec.encode(
                linkedMapOf(
                    "title" to "电影测试片",
                    "look_preset" to "teal_amber_cinema",
                    "light_rig" to "god_rays",
                    "letterbox_enabled" to true,
                    "slides" to listOf(
                        linkedMapOf("layout" to "KPI_HERO", "title" to "开场", "hero_number" to 3.6, "hero_unit" to "×"),
                        linkedMapOf("layout" to "QUOTE", "title" to "收尾", "body" to "原始金句"),
                    ),
                ),
            )
            val renderRes = registry.execute(
                ChatToolCall("r1", VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER, renderArgs),
                allowed,
                ChatToolExecutionContext("sess_1"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", renderRes.status, renderRes.body)
            val firstId = delivered.first().videoId
            assertNotNull(store.getStoryboardJson(firstId))

            val editArgs = StrictJsonCodec.encode(
                linkedMapOf(
                    "video_id" to firstId,
                    "slide_number" to 2,
                    "target_aspect_ratio" to "LANDSCAPE_16_9",
                    "overlay_fx" to "light_leak",
                    "patch" to linkedMapOf("body" to "精修后的电影金句", "light_rig" to "window_gobo"),
                ),
            )
            val editRes = registry.execute(
                ChatToolCall("e1", VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE, editArgs),
                allowed,
                ChatToolExecutionContext("sess_1"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", editRes.status, editRes.body)
            val edited = lastRendered!!
            assertEquals(VideoAspectRatio.LANDSCAPE_16_9, edited.aspectRatio)
            assertEquals("light_leak", edited.overlayFx)
            assertEquals(true, edited.letterboxEnabled)
            assertEquals("精修后的电影金句", edited.slides[1].body)
            assertEquals("window_gobo", edited.slides[1].lightRig)
            assertEquals(2, delivered.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun dialogReappliesSaveCloudButtonPaletteAfterShowDialog() {
        val src = File("src/main/kotlin/org/mobileagent/v2/app/video/VideoDeliveryCardView.kt").readText()
        val paletteBlock = src.substringAfter("fun applyCustomPalette()").substringBefore("fun refreshList()")
        assertTrue(
            paletteBlock.contains("saveCloudBtn.setTextColor(palette.onFill)"),
            "saveCloudBtn must restore onFill text color inside applyCustomPalette() after showDialog()",
        )
        assertTrue(
            paletteBlock.contains("MarsDrawables.capsule(context, palette.accentPrimary)"),
            "saveCloudBtn must restore accentPrimary capsule background inside applyCustomPalette()",
        )
        assertTrue(
            paletteBlock.contains("clearKeyBtn.setTextColor(palette.textPrimary)") &&
                paletteBlock.contains("importAssetsBtn.setTextColor(palette.textPrimary)") &&
                paletteBlock.contains("clearAssetsBtn.setTextColor(palette.textPrimary)"),
            "Secondary dialog buttons should also restore palette colors inside applyCustomPalette()",
        )
        val playerBlock = src.substringAfter("object VideoPlayerDialog").substringAfter("MarsLegacyPanelStyler.showDialog(builder, palette)")
            .substringBefore("object VideoStudioManagerDialog")
        assertTrue(
            playerBlock.contains("shareButton.setTextColor(palette.onFill)"),
            "VideoPlayerDialog must restore shareButton onFill text color after showDialog()",
        )
    }

    @Test
    fun offscreenWebViewSetsWarmObsidianBackgroundAndWarmupDraw() {
        val src = File("src/main/kotlin/org/mobileagent/v2/app/video/OffscreenWebViewFrameRenderer.kt").readText()
        assertTrue(
            src.contains("view.setBackgroundColor(WARM_OBSIDIAN)"),
            "Offscreen WebView must set WARM_OBSIDIAN background instead of default white",
        )
        assertTrue(
            src.contains("slideNeedsWarmupDraw") && src.contains("fun isUniformFrame(bitmap: Bitmap): Boolean"),
            "Offscreen WebView must guard first frame after load with warmup draw check",
        )
        assertTrue(
            src.contains("if (!deferred) latch.countDown()"),
            "Deferred warmup draw must skip finally latch.countDown() on return@ValueCallback",
        )
    }
}
