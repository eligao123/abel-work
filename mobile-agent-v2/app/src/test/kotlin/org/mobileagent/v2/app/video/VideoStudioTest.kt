package org.mobileagent.v2.app.video

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.cognitive.CognitivePruningFlags
import org.mobileagent.v2.app.cognitive.ProgressiveSkillTools
import org.mobileagent.v2.app.ui.timeline.MarsChatTimelineAdapter
import org.mobileagent.v2.app.ui.timeline.TimelineCardKind
import org.mobileagent.v2.app.variant.DefaultVariantSessionController
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec

class VideoStudioTest {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    @Test
    fun storyboardPolicyEnforcesLimitsSecretsPathTraversalAndLocalOnlyCloudBlock(@TempDir tempDir: Path) {
        val allowedRoot = tempDir.resolve("allowed").toFile().apply { mkdirs() }
        val allowedImg = File(allowedRoot, "ok.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outsideImg = tempDir.resolve("secret.png").toFile().apply { writeBytes(byteArrayOf(4, 5, 6)) }

        val valid = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_ok_01").copy(
                slides = listOf(VideoSlideSpec(VideoSlideLayout.IMAGE_CAPTION, "图文页", imagePath = allowedImg.path)),
            ),
            allowedImageRoots = listOf(allowedRoot),
        )
        assertTrue(valid is VideoValidationResult.Valid)

        val traversal = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_bad_path").copy(
                slides = listOf(VideoSlideSpec(VideoSlideLayout.IMAGE_CAPTION, "越界", imagePath = outsideImg.path)),
            ),
            allowedImageRoots = listOf(allowedRoot),
        )
        assertEquals(VideoStoryboardPolicy.ERR_IMAGE_PATH_BLOCKED, (traversal as VideoValidationResult.Rejected).errorCode)

        val secret = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_bad_secret").copy(
                title = "演示 sk-1234567890abcdef",
            ),
        )
        assertEquals(VideoStoryboardPolicy.ERR_TAINTED_OR_SECRET, (secret as VideoValidationResult.Rejected).errorCode)

        val cloudBlocked = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_local_only").copy(
                engineMode = VideoEngineMode.CLOUD_BYOK,
                localOnly = true,
            ),
        )
        assertEquals(VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY, (cloudBlocked as VideoValidationResult.Rejected).errorCode)

        val tooLong = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_too_long").copy(
                slides = List(6) { VideoSlideSpec(title = "页 $it", durationMs = 12_000L) },
            ),
        )
        assertEquals(VideoStoryboardPolicy.ERR_DURATION_EXCEEDED, (tooLong as VideoValidationResult.Rejected).errorCode)

        val badFps = VideoStoryboardPolicy.validate(
            VideoStudioChatTools.createSampleStoryboard(videoId = "vid_bad_fps").copy(fps = 60),
        )
        assertEquals(VideoStoryboardPolicy.ERR_INVALID_FPS, (badFps as VideoValidationResult.Rejected).errorCode)
    }

    @Test
    fun wavParserResamplesAndAlignsNarrationDurations() {
        val wavMono22k = synthWav(sampleRate = 22_050, channels = 1, frames = 22_050, amplitude = 1200)
        val parsed = WavPcmParser.parseToMonoPcm16(wavMono22k, targetSampleRate = 44_100)
        assertNotNull(parsed)
        assertTrue(parsed!!.size in 43_800..44_400)

        val wavStereo = synthWav(sampleRate = 44_100, channels = 2, frames = 4_410, amplitude = 800)
        val parsedStereo = WavPcmParser.parseToMonoPcm16(wavStereo, targetSampleRate = 44_100)
        assertEquals(4_410, parsedStereo?.size)

        assertNull(WavPcmParser.parseToMonoPcm16("not-a-wav".toByteArray()))

        val silent = WavPcmParser.assembleAlignedPcmTrack(listOf(2_000L, 2_000L), listOf(null, null))
        assertFalse(silent.hasAudio)
        assertEquals(4_000L, silent.totalDurationMs)

        val aligned = WavPcmParser.assembleAlignedPcmTrack(
            requestedDurationsMs = listOf(1_500L, 2_000L),
            slideAudioPcm = listOf(ShortArray(44_100 * 3), null),
            sampleRateHz = 44_100,
            tailPadMs = 200L,
        )
        assertTrue(aligned.hasAudio)
        assertTrue(aligned.slideDurationsMs[0] >= 3_200L)
        assertEquals(2_000L, aligned.slideDurationsMs[1])
    }

    @Test
    fun yuv420ConverterProducesExpectedPlanes() {
        val argb = IntArray(4 * 4) { 0xFF141413.toInt() }
        val y = ByteArray(16)
        val u = ByteArray(4)
        val v = ByteArray(4)
        Yuv420Converter.argbToYuv420(argb, 4, 4, y, u, v)
        assertTrue(y.all { (it.toInt() and 0xFF) in 16..60 })
        assertTrue(u.all { (it.toInt() and 0xFF) in 115..140 })
        assertTrue(v.all { (it.toInt() and 0xFF) in 115..140 })
    }

    @Test
    fun storeEvictsOldestArtifactsAndCleansManagedFiles(@TempDir tempDir: Path) {
        val dir = tempDir.resolve("video_studio").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            var clock = 1_000L
            val store = VideoStudioStore(sqlite, managedDir = dir, maxRetained = 2, nowMs = { ++clock })
            val files = (1..3).map { idx ->
                val mp4 = File(dir, "v$idx.mp4").apply { writeBytes(byteArrayOf(idx.toByte())) }
                val png = File(dir, "v$idx.png").apply { writeBytes(byteArrayOf(idx.toByte())) }
                store.upsert(
                    VideoRenderArtifact(
                        videoId = "vid_$idx",
                        sessionId = "s1",
                        title = "视频 $idx",
                        status = VideoJobStatus.READY,
                        engineMode = VideoEngineMode.LOCAL_NATIVE,
                        aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
                        theme = VideoVisualTheme.WARM_DARK,
                        widthPx = 720,
                        heightPx = 1280,
                        fps = 24,
                        durationMs = 6_000L,
                        hasAudio = false,
                        fileSizeBytes = 1024L,
                        mp4Path = mp4.path,
                        thumbnailPath = png.path,
                        sha256 = "a".repeat(64),
                        createdAtMs = clock,
                        updatedAtMs = clock,
                    ),
                )
                mp4 to png
            }
            assertEquals(listOf("vid_3", "vid_2"), store.list().map { it.videoId })
            assertNull(store.get("vid_1"))
            assertFalse(files[0].first.exists(), "evicted mp4 should be removed")
            assertFalse(files[0].second.exists(), "evicted png should be removed")
            assertTrue(files[2].first.exists())
            assertTrue(store.delete("vid_3"))
            assertFalse(files[2].first.exists())
        }
    }

    @Test
    fun payloadRoundTripsAndChatToolsRespectGatesAndDeliverCard(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("out").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val bus = EmergencyStopBus()
            var elderCare = false
            val delivered = mutableListOf<Pair<String?, VideoDeliveryCardPayload>>()
            val registry = ChatToolRegistry()
            val fakeRenderer = object : VideoStoryboardRenderer {
                override fun render(
                    request: VideoStoryboardRequest,
                    sessionId: String?,
                    outputDir: File,
                    isCancelled: () -> Boolean,
                ): VideoRenderOutcome {
                    val f = File(outputDir, "${request.videoId}.mp4").apply { writeBytes(ByteArray(32)) }
                    return VideoRenderOutcome.Success(
                        VideoRenderArtifact(
                            videoId = request.videoId,
                            sessionId = sessionId,
                            title = request.title,
                            status = VideoJobStatus.READY,
                            engineMode = VideoEngineMode.LOCAL_NATIVE,
                            aspectRatio = request.aspectRatio,
                            theme = request.theme,
                            widthPx = request.aspectRatio.widthPx,
                            heightPx = request.aspectRatio.heightPx,
                            fps = request.fps,
                            durationMs = request.slides.sumOf { it.durationMs },
                            hasAudio = true,
                            fileSizeBytes = f.length(),
                            mp4Path = f.path,
                            thumbnailPath = null,
                            sha256 = "b".repeat(64),
                            createdAtMs = 100L,
                            updatedAtMs = 100L,
                        ),
                    )
                }
            }
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = fakeRenderer,
                emergencyStopBus = bus,
                elderCareProvider = { elderCare },
                onVideoDelivered = { sid, payload -> delivered += sid to payload },
            )
            val ctx = ChatToolExecutionContext(sessionId = "chat_1")
            val renderArgs = StrictJsonCodec.encode(
                linkedMapOf(
                    "title" to "测试短视频",
                    "aspect_ratio" to "PORTRAIT_9_16",
                    "slides" to listOf(
                        linkedMapOf("layout" to "TITLE", "title" to "开场", "duration_ms" to 2000),
                        linkedMapOf("layout" to "BULLETS", "title" to "要点", "bullets" to listOf("快", "离线"), "duration_ms" to 2000),
                    ),
                ),
            )

            // Normal render
            val allVideoTools = VariantToolPolicy.VIDEO_STUDIO_TOOLS
            val okRes = registry.execute(ChatToolCall("c1", VideoStudioChatTools.TOOL_RENDER, renderArgs), allVideoTools, ctx) as ChatToolExecutionResult.Immediate
            assertEquals("ok", okRes.status)
            assertEquals(1, delivered.size)
            val card = delivered.single().second
            assertEquals(card, VideoDeliveryCardPayload.decode(card.encode()))
            assertNull(VideoDeliveryCardPayload.decode("{bad"))

            // List & Status
            val listRes = registry.execute(ChatToolCall("c2", VideoStudioChatTools.TOOL_LIST, "{}"), allVideoTools, ctx) as ChatToolExecutionResult.Immediate
            assertTrue(listRes.body.contains(card.videoId))
            val statusRes = registry.execute(
                ChatToolCall("c3", VideoStudioChatTools.TOOL_STATUS, StrictJsonCodec.encode(mapOf("video_id" to card.videoId))),
                allVideoTools,
                ctx,
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", statusRes.status)

            // Cloud unconfigured fails closed
            val cloudArgs = StrictJsonCodec.encode(
                linkedMapOf(
                    "title" to "云端视频",
                    "engine_mode" to "cloud_byok",
                    "slides" to listOf(linkedMapOf("title" to "镜头一")),
                ),
            )
            val cloudRes = registry.execute(ChatToolCall("c4", VideoStudioChatTools.TOOL_RENDER, cloudArgs), allVideoTools, ctx) as ChatToolExecutionResult.Immediate
            assertEquals("cloud_unconfigured", cloudRes.status)

            // Elder care blocks render (registry availability gate fails closed)
            elderCare = true
            val elderRes = registry.execute(ChatToolCall("c5", VideoStudioChatTools.TOOL_RENDER, renderArgs), allVideoTools, ctx) as ChatToolExecutionResult.Immediate
            assertTrue(elderRes.status in setOf("tool_unavailable", "blocked_elder_care"), "status=${elderRes.status}")
            elderCare = false

            // E-Stop blocks render (registry availability gate fails closed)
            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
            val estopRes = registry.execute(ChatToolCall("c6", VideoStudioChatTools.TOOL_RENDER, renderArgs), allVideoTools, ctx) as ChatToolExecutionResult.Immediate
            assertTrue(estopRes.status in setOf("tool_unavailable", "blocked_estop"), "status=${estopRes.status}")
            bus.reset()

            // Timeline mapping contract
            val msg = ChatMessage("m1", "chat_1", ChatRole.ASSISTANT, ChatMessageKind.VIDEO_DELIVERY_CARD, card.title, card.encode(), 1L)
            assertEquals(TimelineCardKind.VIDEO_DELIVERY_CARD, MarsChatTimelineAdapter.cardKindFor(msg))
        }
    }

    @Test
    fun discoverToolsSurfacesVideoStudioByChineseAndEnglishKeywords(@TempDir tempDir: Path) {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val registry = ChatToolRegistry()
            val outDir = tempDir.resolve("vid").toFile().apply { mkdirs() }
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = object : VideoStoryboardRenderer {
                    override fun render(r: VideoStoryboardRequest, s: String?, d: File, c: () -> Boolean) =
                        VideoRenderOutcome.Failure(VideoJobStatus.FAILED, "NOOP", "noop")
                },
            )
            val bus = EmergencyStopBus()
            val capabilityProvider = VariantCapabilityProvider {
                RuntimeCapabilitySnapshot(
                    remoteNodeOnline = false,
                    accessibilityAlive = false,
                    registeredTools = registry.registeredToolNames(),
                )
            }
            val flagsProvider = {
                CognitivePruningFlags(elderCare = false, developerToolsEnabled = false, priceComparisonEnabled = true)
            }
            val controller = DefaultVariantSessionController(
                orchestrator = MarsVariantOrchestrator(capabilityProvider = capabilityProvider),
                store = null,
                capabilityProvider = capabilityProvider,
                cognitiveFlagsProvider = flagsProvider,
                cognitiveCandidateProvider = null,
            )
            ProgressiveSkillTools.registerAll(
                registry = registry,
                variantSessionController = controller,
                capabilityProvider = capabilityProvider,
                flagsProvider = flagsProvider,
                variantCandidatesProvider = null,
                memoryProvider = { _, _ -> null },
                emergencyStopBus = bus,
                nowMsProvider = { 1_000L },
            )
            val res = registry.execute(
                ChatToolCall("d1", VariantToolPolicy.TOOL_DISCOVER_TOOLS, """{"query":"帮我做一个竖屏短视频"}"""),
                ProgressiveSkillTools.META_TOOL_NAMES,
                ChatToolExecutionContext("s1"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", res.status)
            assertTrue(VariantToolPolicy.TOOL_VIDEO_STUDIO_DIRECTOR_GUIDE in res.unlockedTools, "unlocked=${res.unlockedTools}")
            assertTrue(VariantToolPolicy.TOOL_VIDEO_STUDIO_PREVIEW_CHECK in res.unlockedTools, "unlocked=${res.unlockedTools}")
            assertTrue(VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER in res.unlockedTools, "unlocked=${res.unlockedTools}")
            assertTrue(json.parseObject(res.body)["unlocked_tools"].toString().contains("video_studio_list"), "unlocked=${res.unlockedTools}")

            val assetRes = registry.execute(
                ChatToolCall("d2", VariantToolPolicy.TOOL_DISCOVER_TOOLS, """{"query":"用我导入的照片素材剪辑短视频"}"""),
                ProgressiveSkillTools.META_TOOL_NAMES,
                ChatToolExecutionContext("s1"),
            ) as ChatToolExecutionResult.Immediate
            assertTrue(VariantToolPolicy.TOOL_VIDEO_STUDIO_LIST_ASSETS in assetRes.unlockedTools, "assetUnlocked=${assetRes.unlockedTools}")
        }
    }

    @Test
    fun directorGuideCoversAllStylesWithValidWarmMagazineExamples() {
        val pureColors = Regex("""0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
        for (style in VideoDirectorStyle.entries) {
            for (aspect in VideoAspectRatio.entries) {
                val guide = VideoDirectorPrompt.buildGuide(style, aspect)
                val encoded = StrictJsonCodec.encode(guide)
                assertFalse(pureColors.containsMatchIn(encoded), "Pure black/white found in $style/$aspect")
                assertEquals(style.wireName, guide["style"])
                assertEquals(aspect.name, guide["aspect_ratio"])
                val req = VideoDirectorPrompt.exampleStoryboardRequest(style, aspect)
                val validation = VideoStoryboardPolicy.validate(req)
                assertTrue(validation is VideoValidationResult.Valid, "Invalid example for $style/$aspect: $validation")
                val report = VideoLayoutInspector.inspect(req)
                assertTrue(report.readyToRender, "Example not ready for $style/$aspect: ${report.issues}")
                assertTrue(report.issues.isEmpty(), "Expected 0 issues for $style/$aspect, got: ${report.issues}")
                assertEquals(100, report.qualityScore)
            }
        }
    }

    @Test
    fun layoutInspectorCatchesOverflowClicheSameLayoutAndDurationIssues() {
        val sampleReport = VideoLayoutInspector.inspect(VideoStudioChatTools.createSampleStoryboard())
        assertTrue(sampleReport.readyToRender)
        assertEquals(100, sampleReport.qualityScore)
        assertTrue(sampleReport.issues.isEmpty())

        val badReq = VideoStoryboardRequest(
            videoId = "vid_bad_layout",
            title = "问题分镜",
            aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
            theme = VideoVisualTheme.WARM_DARK,
            fps = 24,
            enableNarration = true,
            slides = listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.TITLE,
                    title = "这是一个非常非常非常非常非常非常非常非常非常非常非常长的标题",
                    body = "很长的正文".repeat(25),
                    narration = "大家好欢迎来到我的频道今天我来给大家介绍一个没有标点符号的长句子看看会不会被预检器成功捕获",
                    durationMs = 1_500L,
                ),
                VideoSlideSpec(
                    layout = VideoSlideLayout.TITLE,
                    title = "第二页重复版式",
                    bullets = listOf("要点一很长很长很长很长很长很长很长很长", "要点二", "要点三", "要点四"),
                    narration = "这里是第二页。",
                    durationMs = 2_000L,
                ),
            ),
        )
        val badReport = VideoLayoutInspector.inspect(badReq)
        assertFalse(badReport.readyToRender)
        val codes = badReport.issues.map { it.code }.toSet()
        assertTrue(VideoLayoutInspector.ERR_TITLE_OVERFLOW in codes)
        assertTrue(VideoLayoutInspector.ERR_BODY_OVERFLOW in codes)
        assertTrue(VideoLayoutInspector.WARN_TOO_MANY_BULLETS in codes)
        assertTrue(VideoLayoutInspector.WARN_BULLET_TOO_LONG in codes)
        assertTrue(VideoLayoutInspector.WARN_AI_CLICHE_OPENING in codes)
        assertTrue(VideoLayoutInspector.WARN_SUBTITLE_UNPUNCTUATED in codes)
        assertTrue(VideoLayoutInspector.WARN_NARRATION_DURATION_MISMATCH in codes)

        val sameLayoutReq = VideoStoryboardRequest(
            videoId = "vid_same_layout",
            title = "重复版式",
            slides = List(3) { VideoSlideSpec(layout = VideoSlideLayout.BULLETS, title = "第${it + 1}页") },
        )
        assertTrue(VideoLayoutInspector.inspect(sameLayoutReq).issues.any { it.code == VideoLayoutInspector.WARN_CONSECUTIVE_SAME_LAYOUT })
    }

    @Test
    fun subtitleChunkerSplitsLongNarrationAndAdvancesSmoothly() {
        val chunks = VideoSubtitleChunker.splitIntoChunks("先过排版预检，再用短句滚动字幕，配合护眼暖色杂志风。")
        assertEquals(3, chunks.size)
        assertEquals("先过排版预检", VideoSubtitleChunker.activeChunk(chunks, 0.05f))
        assertEquals("再用短句滚动字幕", VideoSubtitleChunker.activeChunk(chunks, 0.50f))
        assertEquals("配合护眼暖色杂志风", VideoSubtitleChunker.activeChunk(chunks, 0.95f))

        val unpunctuated = VideoSubtitleChunker.splitIntoChunks("这是一段没有任何标点符号而且长度超过三十个字的连续测试口播内容", maxChunkUnits = 12)
        assertTrue(unpunctuated.size >= 3)
        assertTrue(unpunctuated.all { VideoLayoutInspector.cjkWidthUnits(it) <= 14 })
        assertTrue(VideoSubtitleChunker.splitIntoChunks("   ").isEmpty())
    }

    @Test
    fun chatToolsExecuteDirectorGuideAndPreviewCheckWithSecretGate(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("out").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            val bus = EmergencyStopBus()
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = object : VideoStoryboardRenderer {
                    override fun render(r: VideoStoryboardRequest, s: String?, d: File, c: () -> Boolean) =
                        VideoRenderOutcome.Failure(VideoJobStatus.FAILED, "NOOP", "noop")
                },
                emergencyStopBus = bus,
            )
            val ctx = ChatToolExecutionContext(sessionId = "s_preview")
            val tools = VariantToolPolicy.VIDEO_STUDIO_TOOLS

            val guideRes = registry.execute(
                ChatToolCall("g1", VideoStudioChatTools.TOOL_DIRECTOR_GUIDE, """{"style":"data_recap","aspect_ratio":"LANDSCAPE_16_9"}"""),
                tools,
                ctx,
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", guideRes.status)
            val guideMap = json.parseObject(guideRes.body)
            assertEquals("WARM_DARK", guideMap["recommended_theme"])
            assertNotNull(guideMap["example_storyboard"])

            val checkArgs = StrictJsonCodec.encode(guideMap["example_storyboard"])
            val checkRes = registry.execute(
                ChatToolCall("p1", VideoStudioChatTools.TOOL_PREVIEW_CHECK, checkArgs),
                tools,
                ctx,
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", checkRes.status)
            val reportMap = json.parseObject(checkRes.body)
            assertEquals(true, reportMap["ready_to_render"])
            assertEquals(100L, (reportMap["quality_score"] as StrictJsonCodec.JsonNumber).asLongOrNull())

            val secretRes = registry.execute(
                ChatToolCall("p2", VideoStudioChatTools.TOOL_PREVIEW_CHECK, """{"title":"包含 sk-1234567890abcdef","slides":[{"title":"开场"}]}"""),
                tools,
                ctx,
            ) as ChatToolExecutionResult.Immediate
            assertEquals("blocked_policy", secretRes.status)

            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
            val estopRes = registry.execute(
                ChatToolCall("p3", VideoStudioChatTools.TOOL_PREVIEW_CHECK, checkArgs),
                tools,
                ctx,
            ) as ChatToolExecutionResult.Immediate
            assertTrue(estopRes.status in setOf("tool_unavailable", "blocked_estop"))
            bus.reset()
        }
    }

    @Test
    fun svgPathParserParsesValidPathsAndRejectsMalformedOrOutOfBounds() {
        val valid = SvgPathParser.parseNormalized("M 100 500 L 300 400 Q 500 200 700 400 C 750 450, 820 520, 900 500 Z")
        assertNotNull(valid)
        assertEquals(5, valid!!.size)
        assertTrue(valid.first() is SvgPathCommand.MoveTo)
        assertTrue(valid.last() is SvgPathCommand.Close)

        val relative = SvgPathParser.parseNormalized("m 100 100 l 50 50 h 50 v 50")
        assertNotNull(relative)
        assertEquals(4, relative!!.size)

        assertNull(SvgPathParser.parseNormalized(""))
        assertNull(SvgPathParser.parseNormalized("L 100 100")) // must start with MoveTo
        assertNull(SvgPathParser.parseNormalized("M 100 100 X 200 200")) // illegal cmd
        assertNull(SvgPathParser.parseNormalized("M 1500 500 L 200 200")) // out of bounds
        assertNull(SvgPathParser.parseNormalized("M 100 100" + " L 200 200".repeat(70))) // > 64 cmds
        assertNull(SvgPathParser.parseNormalized("M 0 0 " + "L 1 1 ".repeat(300))) // > 1200 chars
    }

    @Test
    fun proceduralAudioSynthGeneratesWarmBgmAndDucksUnderVoiceWithoutClipping() {
        val sr = 44_100
        for (mood in listOf(VideoBgmMood.LOFI_RHODES, VideoBgmMood.WARM_PIANO, VideoBgmMood.TECH_PULSE)) {
            val bgm = ProceduralAudioSynth.synthesizeBgm(mood, totalDurationMs = 2_000L, sampleRateHz = sr)
            assertEquals(sr * 2, bgm.size)
            assertTrue(bgm.any { kotlin.math.abs(it.toInt()) > 50 }, "BGM $mood should be non-silent")
        }
        assertTrue(ProceduralAudioSynth.synthesizeBgm(VideoBgmMood.NONE, 2_000L, sr).isEmpty())

        // Voice active only in second half [1s..2s]; BGM must duck noticeably compared to [0s..0.8s].
        val bgm = ShortArray(sr * 2) { 12_000 }
        val voice = ShortArray(sr * 2) { idx ->
            if (idx >= sr) (kotlin.math.sin(2.0 * Math.PI * 300.0 * idx / sr) * 9_000.0).toInt().toShort() else 0
        }
        val mixed = ProceduralAudioSynth.mixVoiceAndBgm(voice, bgm, boundaryMsList = listOf(1_000L), sampleRateHz = sr)
        assertEquals(sr * 2, mixed.size)
        // Verify soft limiting never hits hard Short.MIN/MAX clipping
        assertTrue(mixed.all { kotlin.math.abs(it.toInt()) < 32_767 })

        // Compare RMS of mixed minus voice during silence vs during speech (wait 250ms for attack settle)
        val idleResidualRms = kotlin.math.sqrt(
            (sr / 4 until sr * 3 / 4).map { i -> val d = mixed[i].toDouble(); d * d }.average(),
        )
        val duckedResidualRms = kotlin.math.sqrt(
            (sr + sr / 2 until sr * 2 - sr / 8).map { i ->
                val d = (mixed[i] - (voice[i] * 0.96)).toDouble(); d * d
            }.average(),
        )
        assertTrue(duckedResidualRms < idleResidualRms * 0.65, "Expected BGM ducking: idle=$idleResidualRms ducked=$duckedResidualRms")
    }

    @Test
    fun motionSceneDslAndPolicyValidateNewLayoutsVectorLayersAndSampleStoryboard() {
        assertEquals(0f, MotionEasing.EASE_OUT_CUBIC.evaluate(0f), 0.001f)
        assertEquals(1f, MotionEasing.EASE_OUT_CUBIC.evaluate(1f), 0.001f)
        assertTrue(MotionEasing.SPRING.evaluate(0.35f) > 0.5f)
        assertEquals(10, VariantToolPolicy.V36_MODULE_TOOLS.size, "V36_MODULE_TOOLS contract must remain 10")

        val sample = VideoStudioChatTools.createSampleStoryboard()
        assertEquals(4, sample.slides.size)
        assertTrue(VideoStoryboardPolicy.validate(sample) is VideoValidationResult.Valid)
        val report = VideoLayoutInspector.inspect(sample)
        assertTrue(report.readyToRender, "Sample V2-C should be ready: ${report.issues}")
        assertEquals(100, report.qualityScore, "Sample V2-C should score 100: ${report.issues}")

        val badSvg = sample.copy(
            slides = listOf(
                VideoSlideSpec(
                    layout = VideoSlideLayout.VECTOR_CANVAS,
                    title = "非法矢量",
                    motionLayers = listOf(MotionLayer(kind = MotionLayerKind.SVG_PATH, pathData = "M 9999 0 L 1 1")),
                ),
            ),
        )
        assertEquals(
            VideoStoryboardPolicy.ERR_INVALID_VECTOR_PATH,
            (VideoStoryboardPolicy.validate(badSvg) as VideoValidationResult.Rejected).errorCode,
        )
    }

    @Test
    fun assetRepositoryStoresEvictsAndListsViaChatTool(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("video_studio").toFile().apply { mkdirs() }
        val assetsDir = VideoAssetRepository.managedAssetsDir(outDir)
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            var clock = 100L
            val repo = VideoAssetRepository(sqlite, assetsDir = assetsDir, maxAssets = 2, nowMs = { ++clock })
            val a1 = repo.storeSanitizedImageBytes(byteArrayOf(1, 2, 3, 4), "图1", 1080, 1920)!!
            val a2 = repo.storeSanitizedImageBytes(byteArrayOf(5, 6, 7, 8), "图2", 1920, 1080)!!
            val a3 = repo.storeSanitizedImageBytes(byteArrayOf(9, 10, 11, 12), "图3", 1080, 1080)!!
            assertEquals(AssetOrientation.PORTRAIT, a1.orientation)
            assertEquals(AssetOrientation.LANDSCAPE, a2.orientation)
            assertEquals(AssetOrientation.SQUARE, a3.orientation)
            assertNull(repo.get(a1.assetId))
            assertFalse(File(a1.filePath).exists())
            assertEquals(listOf(a3.assetId, a2.assetId), repo.list().map { it.assetId })

            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = object : VideoStoryboardRenderer {
                    override fun render(r: VideoStoryboardRequest, s: String?, d: File, c: () -> Boolean) =
                        VideoRenderOutcome.Failure(VideoJobStatus.FAILED, "NOOP", "noop")
                },
                assetRepository = repo,
            )
            val res = registry.execute(
                ChatToolCall("la1", VideoStudioChatTools.TOOL_LIST_ASSETS, """{"limit":10}"""),
                VariantToolPolicy.VIDEO_STUDIO_TOOLS,
                ChatToolExecutionContext("s1"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", res.status)
            assertTrue(res.body.contains(a3.assetId))
        }
    }

    @Test
    fun byokCloudTtsAndImageGeneratorRespectLocalOnlyAndFallbackGracefully(@TempDir tempDir: Path) {
        val wav = synthWav(sampleRate = 22_050, channels = 1, frames = 2_205, amplitude = 900)
        var calls = 0
        val cfg = VideoCloudEndpointConfig(baseUrl = "https://api.example.com/v1", apiKey = "sk-test-fake-000000")

        val fakeTtsConn: (java.net.URL) -> java.net.HttpURLConnection = { url ->
            calls++
            object : java.net.HttpURLConnection(url) {
                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun getOutputStream() = ByteArrayOutputStream()
                override fun getResponseCode() = 200
                override fun getInputStream() = wav.inputStream()
            }
        }
        val cloudTts = ByokCloudTtsSynthesizer({ cfg }, connectionFactory = fakeTtsConn)
        // localOnly MUST perform zero HTTP calls
        val blocked = cloudTts.synthesizeSlides(listOf("你好"), VideoVoiceStyle.WARM_NARRATOR, localOnly = true) { false }
        assertNull(blocked.single())
        assertEquals(0, calls)

        // Online allowed fetches WAV and falls back to local for failed entries
        val ok = cloudTts.synthesizeSlides(listOf("你好"), VideoVoiceStyle.WARM_NARRATOR, localOnly = false) { false }
        assertNotNull(ok.single())
        assertEquals(1, calls)

        val localStub = object : NarrationSynthesizer {
            override fun synthesizeSlides(narrations: List<String>, isCancelled: () -> Boolean) =
                narrations.map { ShortArray(100) { 42 } }
        }
        val failingCloud = object : NarrationSynthesizer {
            override fun synthesizeSlides(narrations: List<String>, isCancelled: () -> Boolean) =
                narrations.map { null }
        }
        val composite = CompositeNarrationSynthesizer(failingCloud, localStub)
        val fellBack = composite.synthesizeSlides(listOf("句子"), VideoVoiceStyle.WARM_NARRATOR, localOnly = false) { false }
        assertEquals(100, fellBack.single()?.size)

        // Image generator blocks localOnly and caches online b64_json results
        var imgCalls = 0
        val imgBytes = byteArrayOf(1, 2, 3, 4, 5, 6)
        val imgB64 = java.util.Base64.getEncoder().encodeToString(imgBytes)
        val imgResp = """{"data":[{"b64_json":"$imgB64"}]}"""
        val imgGen = ByokHttpSlideImageGenerator(
            configProvider = { cfg },
            connectionFactory = { url ->
                imgCalls++
                object : java.net.HttpURLConnection(url) {
                    override fun connect() = Unit
                    override fun disconnect() = Unit
                    override fun usingProxy() = false
                    override fun getOutputStream() = ByteArrayOutputStream()
                    override fun getResponseCode() = 200
                    override fun getInputStream() = imgResp.toByteArray().inputStream()
                }
            },
            imageSanitizer = { raw -> ByteArray(256) { if (it < raw.size) raw[it] else 0 } },
        )
        val cacheDir = tempDir.resolve("img_cache").toFile()
        assertNull(imgGen.generateSlideImage("暖光书桌", VideoAspectRatio.PORTRAIT_9_16, cacheDir, localOnly = true) { false })
        assertEquals(0, imgCalls)
        val firstPath = imgGen.generateSlideImage("暖光书桌", VideoAspectRatio.PORTRAIT_9_16, cacheDir, localOnly = false) { false }
        val secondPath = imgGen.generateSlideImage("暖光书桌", VideoAspectRatio.PORTRAIT_9_16, cacheDir, localOnly = false) { false }
        assertNotNull(firstPath)
        assertEquals(firstPath, secondPath)
        assertEquals(1, imgCalls)
    }

    @Test
    fun videoUiSourceFollowsEyeCareMatteSpecAndPostShowDialogPaletteOrder() {
        val root = sequenceOf(File("src/main/kotlin/org/mobileagent/v2/app"), File("app/src/main/kotlin/org/mobileagent/v2/app"))
            .first(File::isDirectory)
        val view = File(root, "video/VideoDeliveryCardView.kt").readText()
        assertTrue(view.contains("MarsMatteSurfacePolicy.resolve"))
        assertTrue(view.contains("MarsType.TABULAR_NUMS"))
        assertTrue(view.contains("MIN_TOUCH_TARGET_DP"))
        assertTrue(view.contains("palette.accentPrimary"))
        assertTrue(view.contains("palette.onFill"))
        assertFalse(view.contains("palette.primaryActionFill"))
        assertFalse(view.contains("WebView"))
        assertFalse(view.contains("Color.parseColor"))
        assertFalse(
            Regex("""Color\.(?:BLACK|WHITE)|0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)""", RegexOption.IGNORE_CASE)
                .containsMatchIn(view),
        )
        val showIdx = view.indexOf("val shown = MarsLegacyPanelStyler.showDialog(builder, palette)")
        val postApplyIdx = view.indexOf("applyCustomPalette()", startIndex = showIdx.coerceAtLeast(0))
        assertTrue(showIdx >= 0 && postApplyIdx > showIdx)
    }

    private fun synthWav(sampleRate: Int, channels: Int, frames: Int, amplitude: Short): ByteArray {
        val dataSize = frames * channels * 2
        val out = ByteArrayOutputStream(44 + dataSize)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(36 + dataSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1)
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(sampleRate * channels * 2)
        header.putShort((channels * 2).toShort())
        header.putShort(16)
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(dataSize)
        out.write(header.array())
        val samples = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames * channels) { samples.putShort(amplitude) }
        out.write(samples.array())
        return out.toByteArray()
    }
}
