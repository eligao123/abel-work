package org.mobileagent.v2.app.video

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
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
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec

/**
 * VIDEO-PHYSICS-CRITIQUE contract tests:
 * 1) PHYSICS_WORLD_RULES covers 5 physics dimensions and is exposed in the director guide JSON,
 * 2) offline pixel health analysis differentiates blank / flat / real frames,
 * 3) localOnly strictly skips the vision critic while blank-frame detection still blocks blind render,
 * 4) MAX_CRITIQUE_SLIDES caps sampling at 2 HTML_CANVAS slides,
 * 5) fenced multimodal JSON is parsed and merged into preview_check issues / visual_critique,
 * 6) HTTP 400/415/422 is cached as SKIPPED_UNSUPPORTED without throwing or re-hitting the network,
 * 7) non-HTTPS / blank key / cancelled / emergency-stop gates fail closed with zero network calls,
 * 8) every new/modified file stays free of pure black/white literals.
 */
class VideoSingleFrameCriticTest {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    @Test
    fun physicsWorldRulesCoverFiveDimensionsAndAppearInGuideJson() {
        val rules = VideoDirectorPrompt.PHYSICS_WORLD_RULES
        assertEquals(5, rules.size, "PHYSICS_WORLD_RULES must contain exactly 5 hard rules")
        val joined = rules.joinToString("\n")
        for (dimension in listOf("support_contact", "z_order_occlusion", "ground_anchoring", "anatomy_joints", "motion_consistency")) {
            assertTrue(joined.contains(dimension), "physics rules missing dimension tag: $dimension")
        }
        for (keyword in listOf(
            "坐垫",
            "坐杆",
            "车把",
            "踏板",
            "悬空",
            "脱把",
            "5 层",
            "远侧",
            "车架",
            "接触阴影",
            "contact shadow",
            "陆地",
            "海面",
            "喉囊",
            "围巾",
            "流线",
            "wheelR * omega * tSec",
            "零打滑",
            "同源",
        )) {
            assertTrue(joined.contains(keyword), "physics rules missing keyword: $keyword")
        }

        val guide = VideoDirectorPrompt.buildGuideJson()
        @Suppress("UNCHECKED_CAST")
        val exported = guide["physics_world_rules"] as List<String>
        assertEquals(rules, exported)
        @Suppress("UNCHECKED_CAST")
        val buildGuideExport = VideoDirectorPrompt.buildGuide()["physics_world_rules"] as List<String>
        assertEquals(rules, buildGuideExport)

        val directorRules = VideoDirectorPrompt.DIRECTOR_RULES.joinToString("\n")
        val htmlSpec = guide["html_canvas_spec"] as String
        val workflow = VideoDirectorPrompt.WORKFLOW_STEPS.joinToString("\n")
        for (text in listOf(directorRules, htmlSpec, workflow)) {
            assertTrue(text.contains("visual_critique"), "prompt text missing visual_critique guidance")
            assertTrue(text.contains("BLANK_OR_FLAT"), "prompt text missing BLANK_OR_FLAT guidance")
            assertTrue(text.contains("video_studio_preview_check"), "prompt text missing preview_check guidance")
            assertTrue(text.contains("video_studio_render"), "prompt text missing render guidance")
        }
        assertTrue(htmlSpec.contains("physics_world_rules"))
        assertTrue(workflow.contains("physics_world_rules") || workflow.contains("physics"))
        val encodedGuide = StrictJsonCodec.encode(guide)
        assertTrue(encodedGuide.contains("physics_world_rules"))
        assertTrue(encodedGuide.contains("support_contact"))
        assertFalse(Regex("0x(?:FF000000|FFFFFFFF)|#(?:000000|FFFFFF)", RegexOption.IGNORE_CASE).containsMatchIn(encodedGuide))
    }

    @Test
    fun pixelHealthAnalyzerSeparatesBlankFlatAndRealFrames() {
        val empty = analyzePreviewPixels(IntArray(0), 0, 0)
        assertEquals(PreviewPixelHealth.BLANK_OR_FLAT, empty.health)
        assertEquals(1.0, empty.dominantRatio)
        assertEquals(0.0, empty.lumaStdDev)

        val zeroWidth = analyzePreviewPixels(IntArray(16) { 0xFF336699.toInt() }, 0, 4)
        assertEquals(PreviewPixelHealth.BLANK_OR_FLAT, zeroWidth.health)

        val solid = IntArray(64 * 64) { 0xFF8C5A3C.toInt() }
        val solidStats = analyzePreviewPixels(solid, 64, 64)
        assertEquals(PreviewPixelHealth.BLANK_OR_FLAT, solidStats.health)
        assertTrue(solidStats.dominantRatio >= 0.96)
        assertTrue(solidStats.lumaStdDev < 3.5)

        val lowContrast = IntArray(64 * 64) { idx ->
            if (idx % 2 == 0) 0xFF6E5A4A.toInt() else 0xFF705C4B.toInt()
        }
        val lowStats = analyzePreviewPixels(lowContrast, 64, 64)
        assertEquals(PreviewPixelHealth.BLANK_OR_FLAT, lowStats.health)
        assertTrue(lowStats.lumaStdDev < 3.5, "low contrast stddev=${lowStats.lumaStdDev}")

        val width = 96
        val height = 64
        val gradient = IntArray(width * height) { idx ->
            val x = idx % width
            val y = idx / width
            val r = (40 + x * 200 / width).coerceIn(0, 255)
            val g = (70 + y * 160 / height).coerceIn(0, 255)
            val b = (90 + ((x + y) * 140 / (width + height))).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        val gradientStats = analyzePreviewPixels(gradient, width, height)
        assertEquals(PreviewPixelHealth.HEALTHY, gradientStats.health, "gradient stats=$gradientStats")
        assertTrue(gradientStats.dominantRatio < 0.96)
        assertTrue(gradientStats.lumaStdDev >= 3.5)

        val complex = IntArray(80 * 60) { idx ->
            val x = idx % 80
            val y = idx / 80
            val warm = (x * 37 + y * 53) % 7
            val r = (60 + warm * 24).coerceIn(0, 255)
            val g = (50 + ((x * y) % 11) * 12).coerceIn(0, 255)
            val b = (40 + ((x + y * 3) % 9) * 10).coerceIn(0, 255)
            (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        assertEquals(PreviewPixelHealth.HEALTHY, analyzePreviewPixels(complex, 80, 60).health)
    }

    @Test
    fun localOnlySkipsVisionCriticButStillBlocksBlankFrame(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("local_only").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            val bus = EmergencyStopBus()
            val critic = CountingVisionCritic()
            val blankSampler = FakeFrameSampler { idx ->
                PreviewFrameSample(
                    slideIndex = idx,
                    widthPx = 640,
                    heightPx = 360,
                    jpegBytes = byteArrayOf(0x11, 0x22),
                    pixelStats = PreviewPixelStats(PreviewPixelHealth.BLANK_OR_FLAT, 1.0, 0.0),
                )
            }
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = noopRenderer,
                emergencyStopBus = bus,
                frameSampler = blankSampler,
                visionCritic = critic,
            )
            val args = previewCheckArgs(localOnly = true, htmlSlides = 1)
            val res = registry.execute(
                ChatToolCall("p_blank", VideoStudioChatTools.TOOL_PREVIEW_CHECK, args),
                VariantToolPolicy.VIDEO_STUDIO_TOOLS,
                ChatToolExecutionContext("s_preview"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", res.status)
            val map = json.parseObject(res.body)
            assertEquals(0, critic.calls.size, "local_only must never call visionCritic")
            assertEquals(1L, num(map["error_count"]))
            assertEquals(0L, num(map["warning_count"]))
            assertEquals(false, map["passed"])
            assertEquals(false, map["ready_to_render"])
            @Suppress("UNCHECKED_CAST")
            val issues = map["issues"] as List<Map<String, Any?>>
            assertTrue(issues.any { it["code"] == VideoPreviewCritiqueOrchestrator.CODE_BLANK_OR_FLAT && it["severity"] == "ERROR" })
            @Suppress("UNCHECKED_CAST")
            val visualCritique = map["visual_critique"] as Map<String, Any?>
            assertEquals(true, visualCritique["enabled"])
            assertEquals(true, visualCritique["local_only"])
            assertEquals(listOf(1L), longList(visualCritique["sampled_slides"]))
            assertEquals(1L, num(visualCritique["extra_issue_count"]))
            @Suppress("UNCHECKED_CAST")
            val reports = visualCritique["reports"] as List<Map<String, Any?>>
            assertEquals(1, reports.size)
            assertEquals("ERROR_BLANK_FRAME", reports[0]["status"])
            assertEquals("BLANK_OR_FLAT", reports[0]["pixel_health"])
            assertEquals(1, blankSampler.calls.first().first)
            assertEquals(0.5f, blankSampler.calls.first().third)
        }
    }

    @Test
    fun localOnlyHealthyFrameSkipsVisionCriticAndRecordsSkippedLocalOnly(@TempDir tempDir: Path) {
        val outDir = tempDir.resolve("local_only_healthy").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            val critic = CountingVisionCritic()
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = noopRenderer,
                emergencyStopBus = EmergencyStopBus(),
                frameSampler = FakeFrameSampler { idx -> healthySample(idx) },
                visionCritic = critic,
            )
            val res = registry.execute(
                ChatToolCall("p_local_ok", VideoStudioChatTools.TOOL_PREVIEW_CHECK, previewCheckArgs(localOnly = true, htmlSlides = 1)),
                VariantToolPolicy.VIDEO_STUDIO_TOOLS,
                ChatToolExecutionContext("s_preview"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", res.status)
            val map = json.parseObject(res.body)
            assertEquals(0, critic.calls.size)
            assertEquals(true, map["passed"])
            assertEquals(0L, num(map["error_count"]))
            @Suppress("UNCHECKED_CAST")
            val visualCritique = map["visual_critique"] as Map<String, Any?>
            assertEquals(0L, num(visualCritique["extra_issue_count"]))
            @Suppress("UNCHECKED_CAST")
            val reports = visualCritique["reports"] as List<Map<String, Any?>>
            assertEquals("SKIPPED_LOCAL_ONLY", reports[0]["status"])
        }
    }

    @Test
    fun maxCritiqueSlidesCapsSamplingAtTwoHtmlSlides() {
        assertEquals(2, VideoPreviewCritiqueOrchestrator.MAX_CRITIQUE_SLIDES)
        val html = sampleHtml("上限")
        val request = VideoStoryboardRequest(
            videoId = "vid_cap_test",
            title = "上限测试",
            aspectRatio = VideoAspectRatio.LANDSCAPE_16_9,
            theme = VideoVisualTheme.WARM_DARK,
            fps = 24,
            enableNarration = false,
            engineMode = VideoEngineMode.LOCAL_NATIVE,
            localOnly = true,
            slides = listOf(
                VideoSlideSpec(layout = VideoSlideLayout.TITLE, title = "开场", durationMs = 2000L),
                VideoSlideSpec(layout = VideoSlideLayout.HTML_CANVAS, title = "画布一", htmlContent = html, durationMs = 4000L),
                VideoSlideSpec(layout = VideoSlideLayout.HTML_CANVAS, title = "画布二", htmlContent = sampleHtml("二"), durationMs = 4000L),
                VideoSlideSpec(layout = VideoSlideLayout.HTML_CANVAS, title = "画布三", htmlContent = sampleHtml("三"), durationMs = 4000L),
                VideoSlideSpec(layout = VideoSlideLayout.HTML_CANVAS, title = "画布四", htmlContent = sampleHtml("四"), durationMs = 4000L),
            ),
        )
        val sampler = FakeFrameSampler { idx -> healthySample(idx) }
        val summary = VideoPreviewCritiqueOrchestrator.run(
            request = request,
            frameSampler = sampler,
            visionCritic = null,
            isCancelled = { false },
        )
        assertEquals(2, sampler.calls.size, "sampler must be capped at MAX_CRITIQUE_SLIDES")
        assertEquals(listOf(1, 2), sampler.calls.map { it.first })
        assertEquals(listOf(1, 2), summary.sampledSlides)
        assertTrue(summary.enabled)
        assertEquals(2, summary.reports.size)
        assertTrue(summary.extraIssues.isEmpty())
        assertEquals(0.5f, sampler.calls.first().third)
        val summaryMap = summary.toJsonMap()
        for (key in listOf("enabled", "sampled_slides", "local_only", "reports", "extra_issue_count")) {
            assertTrue(summaryMap.containsKey(key), "toJsonMap missing key: $key")
        }
        assertEquals(true, summaryMap["enabled"])
        assertEquals(true, summaryMap["local_only"])
        assertEquals(listOf(1, 2), summaryMap["sampled_slides"])
        assertEquals(2, (summaryMap["reports"] as List<*>).size)
        assertEquals(0, summaryMap["extra_issue_count"])
    }

    @Test
    fun visionCritiqueParsesFencedJsonAndMergesPhysicalIssuesIntoPreviewCheck(@TempDir tempDir: Path) {
        val fencedContent = "```json\n" + StrictJsonCodec.encode(
            linkedMapOf(
                "summary" to "发现 2 处物理缺陷",
                "issues" to listOf(
                    linkedMapOf(
                        "dimension" to "support_contact",
                        "severity" to "ERROR",
                        "message" to "鹈鹕翼尖离开车把，坐垫悬空",
                        "suggestion" to "画齐坐垫与坐杆，并让翼尖握住把套",
                    ),
                    linkedMapOf(
                        "dimension" to "z_order_occlusion",
                        "severity" to "WARNING",
                        "message" to "远侧腿穿模画在车架前方",
                        "suggestion" to "把远侧腿移动到车架层后面绘制",
                    ),
                ),
            ),
        ) + "\n```"
        val transport = FakeTransport(responseCode = 200, responseBody = chatCompletionBody(fencedContent))
        var config: VideoCloudEndpointConfig? = VideoCloudEndpointConfig(
            baseUrl = "https://api.example.com/v1",
            apiKey = "sk-test-vision-key-0001",
            imageModel = "gpt-4o-mini",
        )
        val critic = ByokHttpVisionPhysicsCritic(
            configProvider = { config },
            connectionFactory = transport.factory,
        )

        val outDir = tempDir.resolve("vision").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = noopRenderer,
                emergencyStopBus = EmergencyStopBus(),
                frameSampler = FakeFrameSampler { idx -> healthySample(idx) },
                visionCritic = critic,
            )
            val res = registry.execute(
                ChatToolCall("p_vision", VideoStudioChatTools.TOOL_PREVIEW_CHECK, previewCheckArgs(localOnly = false, htmlSlides = 1)),
                VariantToolPolicy.VIDEO_STUDIO_TOOLS,
                ChatToolExecutionContext("s_preview"),
            ) as ChatToolExecutionResult.Immediate
            assertEquals("ok", res.status)
            val map = json.parseObject(res.body)
            assertEquals(1L, num(map["error_count"]))
            assertEquals(1L, num(map["warning_count"]))
            assertEquals(false, map["passed"])
            assertEquals(false, map["ready_to_render"])
            assertEquals(65L, num(map["quality_score"]))
            @Suppress("UNCHECKED_CAST")
            val issues = map["issues"] as List<Map<String, Any?>>
            val codes = issues.map { it["code"] }
            assertTrue(codes.contains("VISION_PHYSICS_SUPPORT_CONTACT"), "codes=$codes")
            assertTrue(codes.contains("VISION_PHYSICS_Z_ORDER_OCCLUSION"), "codes=$codes")
            assertTrue(issues.any { it["code"] == "VISION_PHYSICS_SUPPORT_CONTACT" && it["severity"] == "ERROR" })
            assertTrue(issues.any { it["code"] == "VISION_PHYSICS_Z_ORDER_OCCLUSION" && it["severity"] == "WARNING" })
            @Suppress("UNCHECKED_CAST")
            val visualCritique = map["visual_critique"] as Map<String, Any?>
            assertEquals(true, visualCritique["enabled"])
            assertEquals(false, visualCritique["local_only"])
            assertEquals(listOf(1L), longList(visualCritique["sampled_slides"]))
            assertEquals(2L, num(visualCritique["extra_issue_count"]))
            @Suppress("UNCHECKED_CAST")
            val reports = visualCritique["reports"] as List<Map<String, Any?>>
            assertEquals("ISSUES_FOUND", reports[0]["status"])
            assertEquals("HEALTHY", reports[0]["pixel_health"])
            assertEquals(2L, num(reports[0]["issue_count"]))
        }

        assertEquals(1, transport.connections.size)
        val conn = transport.connections[0]
        assertTrue(conn.url.toString().endsWith("/v1/chat/completions"), "url=${conn.url}")
        assertEquals("POST", conn.method)
        assertEquals("Bearer sk-test-vision-key-0001", conn.requestHeaders["authorization"])
        assertEquals(VideoPreviewCritiqueOrchestrator.PREVIEW_PROGRESS, 0.5f)
        val payload = json.parseObject(conn.output.toString(Charsets.UTF_8.name()))
        assertEquals("gpt-4o-mini", payload["model"])
        assertEquals(0.1, (payload["temperature"] as StrictJsonCodec.JsonNumber).asDoubleOrNull())
        assertEquals(320L, (payload["max_tokens"] as StrictJsonCodec.JsonNumber).asLongOrNull())
        val payloadText = conn.output.toString(Charsets.UTF_8.name())
        assertTrue(payloadText.contains("data:image/jpeg;base64,"))
        for (dimension in VISUAL_CRITIQUE_DIMENSIONS) {
            assertTrue(payloadText.contains(dimension), "vision prompt missing dimension: $dimension")
        }
        assertEquals(12_000, conn.connectTimeout)
        assertEquals(12_000, conn.readTimeout)
        assertTrue(conn.disconnected)

        // Direct parser: fenced JSON + unparseable content degrade without throwing.
        val parsed = parseVisualCritiqueContent(7, fencedContent)
        assertEquals(7, parsed.slideIndex)
        assertEquals(VisualCritiqueStatus.ISSUES_FOUND, parsed.status)
        assertEquals(2, parsed.issues.size)
        assertEquals("support_contact", parsed.issues[0].dimension)
        assertEquals("ERROR", parsed.issues[0].severity)
        assertEquals("z_order_occlusion", parsed.issues[1].dimension)
        assertEquals("WARNING", parsed.issues[1].severity)

        val degraded = parseVisualCritiqueContent(3, "not a json response at all")
        assertEquals(VisualCritiqueStatus.PASSED, degraded.status)
        assertTrue(degraded.issues.isEmpty())
        assertTrue(degraded.summary.contains("降级"))
    }

    @Test
    fun unsupportedVisionEndpointIsCachedAndNeverThrows() {
        for (code in listOf(400, 415, 422)) {
            val transport = FakeTransport(responseCode = code, responseBody = """{"error":{"message":"image input not supported"}}""")
            var model = "text-only-model"
            val critic = ByokHttpVisionPhysicsCritic(
                configProvider = {
                    VideoCloudEndpointConfig(
                        baseUrl = "https://api.example.com/v1",
                        apiKey = "sk-test-vision-key-0002",
                        imageModel = model,
                    )
                },
                connectionFactory = transport.factory,
            )
            val first = critic.critique(1, "黄金海岸", byteArrayOf(1, 2, 3), localOnly = false) { false }
            assertNotNull(first)
            assertEquals(VisualCritiqueStatus.SKIPPED_UNSUPPORTED, first!!.status)
            assertEquals(1, transport.connections.size)

            val second = critic.critique(2, "加速冲刺", byteArrayOf(4, 5, 6), localOnly = false) { false }
            assertNotNull(second)
            assertEquals(VisualCritiqueStatus.SKIPPED_UNSUPPORTED, second!!.status)
            assertEquals(1, transport.connections.size, "cached unsupported endpoint must not hit network again (code=$code)")

            // Different model on the same baseUrl is a different endpoint key -> one fresh attempt.
            transport.responseCode = 200
            transport.responseBody = chatCompletionBody("""{"summary":"OK","issues":[]}""")
            model = "vision-capable-model"
            val third = critic.critique(3, "收束", byteArrayOf(7, 8, 9), localOnly = false) { false }
            assertNotNull(third)
            assertEquals(VisualCritiqueStatus.PASSED, third!!.status)
            assertEquals(2, transport.connections.size)
        }

        // Network exception must be swallowed into a graceful null, never crash.
        val failing = ByokHttpVisionPhysicsCritic(
            configProvider = {
                VideoCloudEndpointConfig(
                    baseUrl = "https://api.example.com/v1",
                    apiKey = "sk-test-vision-key-0003",
                    imageModel = "gpt-4o-mini",
                )
            },
            connectionFactory = { throw IllegalStateException("boom") },
        )
        assertNull(failing.critique(0, "标题", byteArrayOf(1), localOnly = false) { false })
    }

    @Test
    fun visionCriticFailClosedBlocksNonHttpsBlankKeyCancelLocalOnlyAndEstop(@TempDir tempDir: Path) {
        val transport = FakeTransport(responseCode = 200, responseBody = chatCompletionBody("""{"summary":"OK","issues":[]}"""))
        val validConfig = VideoCloudEndpointConfig(
            baseUrl = "https://api.example.com/v1",
            apiKey = "sk-test-vision-key-0004",
            imageModel = "gpt-4o-mini",
        )
        val gateCases = listOf<Pair<String, VideoCloudEndpointConfig?>>(
            "non_https" to validConfig.copy(baseUrl = "http://api.example.com/v1"),
            "private_ip" to validConfig.copy(baseUrl = "https://192.168.1.20/v1"),
            "blank_key" to validConfig.copy(apiKey = "   "),
            "no_config" to null,
        )
        for ((label, cfg) in gateCases) {
            val critic = ByokHttpVisionPhysicsCritic(configProvider = { cfg }, connectionFactory = transport.factory)
            val report = critic.critique(0, "标题", byteArrayOf(1, 2, 3), localOnly = false) { false }
            assertNull(report, "$label must fail closed with null")
        }
        val direct = ByokHttpVisionPhysicsCritic(configProvider = { validConfig }, connectionFactory = transport.factory)
        assertNull(direct.critique(0, "标题", byteArrayOf(1), localOnly = true) { false }, "localOnly must never call")
        assertNull(direct.critique(0, "标题", byteArrayOf(1), localOnly = false) { true }, "cancelled must never call")
        assertEquals(0, transport.connections.size, "fail-closed gates must never open a connection")

        // Orchestrator + emergency stop: cancelled sampler and killed bus both block without any vision call.
        val request = VideoStoryboardRequest(
            videoId = "vid_estop_test",
            title = "急停测试",
            aspectRatio = VideoAspectRatio.LANDSCAPE_16_9,
            theme = VideoVisualTheme.WARM_DARK,
            fps = 24,
            enableNarration = false,
            engineMode = VideoEngineMode.LOCAL_NATIVE,
            localOnly = false,
            slides = listOf(
                VideoSlideSpec(layout = VideoSlideLayout.TITLE, title = "开场", durationMs = 2000L),
                VideoSlideSpec(layout = VideoSlideLayout.HTML_CANVAS, title = "画布", htmlContent = sampleHtml("急停"), durationMs = 4000L),
                VideoSlideSpec(layout = VideoSlideLayout.QUOTE, title = "收束", durationMs = 2000L),
            ),
        )
        val counting = CountingVisionCritic()
        val sampler = FakeFrameSampler { idx -> healthySample(idx) }
        val cancelledSummary = VideoPreviewCritiqueOrchestrator.run(
            request = request,
            frameSampler = sampler,
            visionCritic = counting,
            isCancelled = { true },
        )
        assertEquals(0, counting.calls.size)
        assertEquals(0, sampler.calls.size)
        assertEquals(VisualCritiqueStatus.SKIPPED_CANCELLED, cancelledSummary.reports.first().status)

        val outDir = tempDir.resolve("estop").toFile().apply { mkdirs() }
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = VideoStudioStore(sqlite, managedDir = outDir)
            val registry = ChatToolRegistry()
            val bus = EmergencyStopBus()
            VideoStudioChatTools.registerAll(
                registry = registry,
                store = store,
                outputDir = outDir,
                renderer = noopRenderer,
                emergencyStopBus = bus,
                frameSampler = sampler,
                visionCritic = counting,
            )
            bus.triggerKill(EmergencyStopSource.VOICE_ESTOP)
            val res = registry.execute(
                ChatToolCall("p_estop", VideoStudioChatTools.TOOL_PREVIEW_CHECK, previewCheckArgs(localOnly = false, htmlSlides = 1)),
                VariantToolPolicy.VIDEO_STUDIO_TOOLS,
                ChatToolExecutionContext("s_preview"),
            ) as ChatToolExecutionResult.Immediate
            assertTrue(res.status in setOf("tool_unavailable", "blocked_estop"), "status=${res.status}")
            assertEquals(0, counting.calls.size, "emergency stop must never invoke vision critic")
            bus.reset()
        }
        assertEquals(0, transport.connections.size)
    }

    @Test
    fun samplerContractUsesPreviewResolutionsJpegBudgetAndDefaultProgress() {
        assertEquals(640 to 360, AndroidOffscreenSlideFrameSampler.previewResolution(VideoAspectRatio.LANDSCAPE_16_9))
        assertEquals(360 to 640, AndroidOffscreenSlideFrameSampler.previewResolution(VideoAspectRatio.PORTRAIT_9_16))
        assertEquals(480 to 480, AndroidOffscreenSlideFrameSampler.previewResolution(VideoAspectRatio.SQUARE_1_1))
        assertEquals(78, AndroidOffscreenSlideFrameSampler.JPEG_QUALITY)
        assertEquals(128 * 1024, AndroidOffscreenSlideFrameSampler.MAX_PREVIEW_JPEG_BYTES)
        assertEquals(0.5f, VideoPreviewCritiqueOrchestrator.PREVIEW_PROGRESS)
        assertEquals(8, VisualCritiqueStatus.entries.size, "VisualCritiqueStatus exposes 8 states")
        assertEquals(
            listOf(
                "PASSED",
                "ISSUES_FOUND",
                "SKIPPED_LOCAL_ONLY",
                "SKIPPED_NO_CONFIG",
                "SKIPPED_UNSUPPORTED",
                "ERROR_BLANK_FRAME",
                "ERROR_RENDER_FAILED",
                "SKIPPED_CANCELLED",
            ),
            VisualCritiqueStatus.entries.map { it.name },
        )

        val sampler = FakeFrameSampler { idx -> healthySample(idx) }
        val sample = sampler.sampleSlide(1, sampleHtml("默认进度"), VideoAspectRatio.LANDSCAPE_16_9, 5_000L) { false }
        assertEquals(PreviewPixelHealth.HEALTHY, sample.pixelStats.health)
        assertEquals(0.5f, sampler.calls.single().third, "interface default progress must be 0.5f")
    }

    @Test
    fun modifiedFilesContainZeroPureBlackOrWhiteLiterals() {
        val banned = Regex(
            "Color" + "\\.(?:BLACK|WHITE)" + "|" + "0x(?:FF000000|FFFFFFFF)" + "|" + "#(?:000000|FFFFFF)",
            RegexOption.IGNORE_CASE,
        )
        val appRoot = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        val files = listOf(
            File(appRoot, "video/VideoDirectorPrompt.kt"),
            File(appRoot, "video/VideoSingleFrameCritic.kt"),
            File(appRoot, "video/VideoStudioChatTools.kt"),
            File(appRoot, "runtime/RuntimeCoreAssembler.kt"),
            sequenceOf(
                File("src/test/kotlin/org/mobileagent/v2/app/video/VideoSingleFrameCriticTest.kt"),
                File("app/src/test/kotlin/org/mobileagent/v2/app/video/VideoSingleFrameCriticTest.kt"),
            ).first(File::exists),
        )
        for (file in files) {
            assertTrue(file.isFile, "missing file: ${file.path}")
            val text = file.readText()
            assertFalse(banned.containsMatchIn(text), "Pure black/white literal found in ${file.name}")
        }
        // RuntimeCoreAssembler must wire both the 1-frame sampler and the BYOK vision critic.
        val assembler = File(appRoot, "runtime/RuntimeCoreAssembler.kt").readText()
        assertTrue(assembler.contains("AndroidOffscreenSlideFrameSampler("))
        assertTrue(assembler.contains("ByokHttpVisionPhysicsCritic("))
        assertTrue(assembler.contains("frameSampler = videoPreviewFrameSampler"))
        assertTrue(assembler.contains("visionCritic = videoVisionPhysicsCritic"))
        assertTrue(assembler.contains("loaded.primaryModel"))
    }

    // ------------------------------------------------------------------------------------------
    // Test doubles & helpers
    // ------------------------------------------------------------------------------------------

    private val noopRenderer = object : VideoStoryboardRenderer {
        override fun render(
            request: VideoStoryboardRequest,
            sessionId: String?,
            outputDir: File,
            isCancelled: () -> Boolean,
        ): VideoRenderOutcome = VideoRenderOutcome.Failure(VideoJobStatus.FAILED, "NOOP", "noop")
    }

    private class FakeFrameSampler(
        private val responder: (Int) -> PreviewFrameSample,
    ) : HtmlSlideFrameSampler {
        val calls = mutableListOf<Triple<Int, String, Float>>()
        override fun sampleSlide(
            slideIndex: Int,
            htmlContent: String,
            aspectRatio: VideoAspectRatio,
            durationMs: Long,
            progress: Float,
            isCancelled: () -> Boolean,
        ): PreviewFrameSample {
            calls += Triple(slideIndex, htmlContent, progress)
            return responder(slideIndex)
        }
    }

    private class CountingVisionCritic : VisionPhysicsCriticClient {
        val calls = mutableListOf<Int>()
        override fun critique(
            slideIndex: Int,
            slideTitle: String,
            jpegBytes: ByteArray,
            localOnly: Boolean,
            isCancelled: () -> Boolean,
        ): VisualCritiqueReport {
            calls += slideIndex
            return VisualCritiqueReport(
                slideIndex = slideIndex,
                status = VisualCritiqueStatus.PASSED,
                pixelHealth = PreviewPixelHealth.HEALTHY,
                summary = "stub",
            )
        }
    }

    private class FakeTransport(
        var responseCode: Int,
        var responseBody: String,
    ) {
        val connections = mutableListOf<FakeHttpConnection>()
        val factory: (URL) -> HttpURLConnection = { url ->
            FakeHttpConnection(url, responseCode, responseBody).also { connections += it }
        }
    }

    private class FakeHttpConnection(
        url: URL,
        private val code: Int,
        private val body: String,
    ) : HttpURLConnection(url) {
        var method: String = "GET"
        val requestHeaders = mutableMapOf<String, String>()
        val output = ByteArrayOutputStream()
        var disconnected: Boolean = false

        override fun connect() {
            connected = true
        }

        override fun disconnect() {
            disconnected = true
        }

        override fun usingProxy(): Boolean = false

        override fun setRequestMethod(method: String) {
            this.method = method
        }

        override fun getRequestMethod(): String = method

        override fun setRequestProperty(key: String, value: String) {
            requestHeaders[key.lowercase()] = value
        }

        override fun getRequestProperty(key: String): String? = requestHeaders[key.lowercase()]

        override fun getResponseCode(): Int = code

        override fun getOutputStream(): OutputStream = output

        override fun getInputStream(): InputStream = ByteArrayInputStream(body.toByteArray(Charsets.UTF_8))

        override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    }

    private fun healthySample(slideIndex: Int): PreviewFrameSample = PreviewFrameSample(
        slideIndex = slideIndex,
        widthPx = 640,
        heightPx = 360,
        jpegBytes = byteArrayOf(0x21, 0x42, 0x63, 0x7F.toByte()),
        pixelStats = PreviewPixelStats(PreviewPixelHealth.HEALTHY, 0.18, 42.0),
    )

    private fun sampleHtml(tag: String): String =
        "<html><body><canvas id=\"c\" width=\"640\" height=\"360\"></canvas><script>" +
            "window.__renderAt=function(tSec,progress,w,h){" +
            "var ctx=document.getElementById('c').getContext('2d');" +
            "ctx.fillStyle='#7A4B32';ctx.fillRect(0,0,w,h);" +
            "ctx.fillStyle='#E48462';ctx.fillRect(w*0.2,h*0.3,w*0.4,h*0.3);" +
            "};</script><!--$tag--></body></html>"

    private fun previewCheckArgs(localOnly: Boolean, htmlSlides: Int): String {
        val slides = mutableListOf<Map<String, Any?>>()
        slides += linkedMapOf("layout" to "TITLE", "title" to "物理自审", "duration_ms" to 2000)
        for (i in 0 until htmlSlides) {
            slides += linkedMapOf(
                "layout" to "HTML_CANVAS",
                "title" to "黄金海岸",
                "html_content" to sampleHtml("slide$i"),
                "duration_ms" to 4000,
            )
        }
        slides += linkedMapOf("layout" to "QUOTE", "title" to "收束", "duration_ms" to 2000)
        return StrictJsonCodec.encode(
            linkedMapOf(
                "title" to "物理自审测试",
                "aspect_ratio" to "LANDSCAPE_16_9",
                "theme" to "WARM_DARK",
                "fps" to 24,
                "enable_narration" to false,
                "local_only" to localOnly,
                "slides" to slides,
            ),
        )
    }

    private fun chatCompletionBody(content: String): String = StrictJsonCodec.encode(
        linkedMapOf(
            "id" to "chatcmpl-test",
            "object" to "chat.completion",
            "choices" to listOf(
                linkedMapOf(
                    "index" to 0,
                    "message" to linkedMapOf("role" to "assistant", "content" to content),
                    "finish_reason" to "stop",
                ),
            ),
        ),
    )

    private fun num(value: Any?): Long? = when (value) {
        is StrictJsonCodec.JsonNumber -> value.asLongOrNull()
        is Number -> value.toLong()
        else -> null
    }

    private fun longList(value: Any?): List<Long?> = (value as? List<*>)?.map { num(it) } ?: emptyList()
}