package org.mobileagent.v2.app.video

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import javax.crypto.KeyGenerator
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.chat.tool.ChatToolCall
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionContext
import org.mobileagent.v2.app.chat.tool.ChatToolExecutionResult
import org.mobileagent.v2.app.chat.tool.ChatToolRegistry
import org.mobileagent.v2.app.cognitive.CognitivePruningFlags
import org.mobileagent.v2.app.cognitive.ProgressiveSkillTools
import org.mobileagent.v2.app.variant.DefaultVariantSessionController
import org.mobileagent.v2.app.variant.MarsVariantOrchestrator
import org.mobileagent.v2.app.variant.RuntimeCapabilitySnapshot
import org.mobileagent.v2.app.variant.VariantCapabilityProvider
import org.mobileagent.v2.app.variant.VariantToolPolicy
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec

class VideoCloudAndUxFlowTest {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)

    // ---------------------------------------------------------------------------------------
    // 1) 5 presets + config resolution
    // ---------------------------------------------------------------------------------------

    @Test
    fun cloudVideoPresetsOfferFiveTiersAndFailClosedToLocalOnly() {
        assertEquals(5, CloudVideoPreset.entries.size)
        val remote = CloudVideoPreset.entries.filter { it != CloudVideoPreset.LOCAL_ONLY }
        assertEquals(4, remote.size)
        for (preset in remote) {
            assertTrue(preset.defaultBaseUrl.startsWith("https://"), "base=${preset.defaultBaseUrl}")
            assertTrue(preset.defaultModel.isNotBlank(), "model for $preset")
            assertTrue(preset.labelZh.isNotBlank())
            assertEquals(preset, CloudVideoPreset.parse(preset.wireName))
            assertEquals(preset, CloudVideoPreset.parse(preset.name))
        }
        assertEquals("", CloudVideoPreset.LOCAL_ONLY.defaultBaseUrl)
        assertEquals("", CloudVideoPreset.LOCAL_ONLY.defaultModel)
        assertEquals(CloudVideoPreset.LOCAL_ONLY, CloudVideoPreset.parse(null))
        assertEquals(CloudVideoPreset.LOCAL_ONLY, CloudVideoPreset.parse("  "))
        assertEquals(CloudVideoPreset.LOCAL_ONLY, CloudVideoPreset.parse("totally-unknown-vendor"))
        assertEquals(CloudVideoPreset.OPENAI_COMPAT, CloudVideoPreset.parse("sora"))
        assertEquals(CloudVideoPreset.VOLCENGINE_SEEDANCE, CloudVideoPreset.parse("seedance"))
        assertEquals(CloudVideoPreset.DASHSCOPE_WAN, CloudVideoPreset.parse("wan"))
        assertEquals(CloudVideoPreset.KLING_COMPAT, CloudVideoPreset.parse("kling"))

        val reuseMain = VideoCloudProviderConfig.fromSettings(
            presetRaw = "volcengine_seedance",
            baseUrl = "",
            model = "",
            mainApiKey = "main-key-123",
            videoApiKey = "video-key-456",
            reuseMainApiKey = true,
        )
        assertEquals(CloudVideoPreset.VOLCENGINE_SEEDANCE, reuseMain.preset)
        assertEquals("main-key-123", reuseMain.apiKey)
        assertEquals(CloudVideoPreset.VOLCENGINE_SEEDANCE.defaultBaseUrl, reuseMain.resolvedBaseUrl())
        assertEquals(CloudVideoPreset.VOLCENGINE_SEEDANCE.defaultModel, reuseMain.resolvedModel())

        val dedicated = VideoCloudProviderConfig.fromSettings(
            presetRaw = "openai",
            baseUrl = "https://relay.my-vendor.example.com/custom/v2/",
            model = "my-custom-video-model",
            mainApiKey = "main-key-123",
            videoApiKey = "video-key-456",
            reuseMainApiKey = false,
        )
        assertEquals(CloudVideoPreset.OPENAI_COMPAT, dedicated.preset)
        assertEquals("video-key-456", dedicated.apiKey)
        assertEquals("https://relay.my-vendor.example.com/custom/v2", dedicated.resolvedBaseUrl())
        assertEquals("my-custom-video-model", dedicated.resolvedModel())
    }

    // ---------------------------------------------------------------------------------------
    // 2) Multi-dialect client: submit -> poll -> download with SHA-256 cache
    // ---------------------------------------------------------------------------------------

    @Test
    fun multiDialectCloudClientRunsAllFourProtocolsAndCachesClipsByContentHash(@TempDir tempDir: Path) {
        val downloadBytes = ByteArray(512) { i -> (i % 251).toByte() }
        for (preset in CloudVideoPreset.entries.filter { it != CloudVideoPreset.LOCAL_ONLY }) {
            val state = PollState()
            val transport = FakeTransport(scriptedCloudResponder(preset, state, downloadBytes))
            val host = "gw." + preset.wireName.replace('_', '-') + ".example.com"
            val baseUrl = "https://$host/v1"
            val model = "custom-model-" + preset.wireName
            val apiKey = "sk-video-fixture-0001"
            val cfg = VideoCloudProviderConfig(
                preset = preset,
                baseUrl = baseUrl,
                apiKey = "video-$apiKey",
                model = model,
                reuseMainApiKey = false,
            )
            val client = MultiDialectCloudVideoClient(
                configProvider = { cfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                maxPolls = 5,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            assertEquals(preset.wireName, client.providerId)
            assertEquals(baseUrl, client.endpointBaseUrl)

            val cacheDir = tempDir.resolve("cache-" + preset.wireName).toFile()
            val prompt = "暖光书桌前的咖啡：清晨七点的安静仪式"
            val first = client.generateSlideClip(
                prompt = prompt,
                aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
                durationSec = 5,
                cacheDir = cacheDir,
                localOnly = false,
                isCancelled = { false },
            )
            assertNotNull(first, "clip path expected for $preset")
            val clipFile = File(first!!)
            assertTrue(clipFile.isFile, "clip file must exist for $preset")
            assertEquals(512L, clipFile.length())
            assertTrue(clipFile.name.startsWith("clip_") && clipFile.name.endsWith(".mp4"), "name=${clipFile.name}")
            assertEquals(16, clipFile.nameWithoutExtension.removePrefix("clip_").length)
            assertEquals(cacheDir.canonicalPath, clipFile.parentFile?.canonicalPath)

            // 1 submit (POST) + 2 polls (pending then ready) + 1 download (GET).
            assertEquals(4, transport.requests.size, "requests=${transport.requests.map { it.method + " " + it.url }}")
            val submit = transport.requests[0]
            assertEquals("POST", submit.method)
            assertTrue(submit.headers["Authorization"] == "Bearer video-$apiKey", "auth header missing for $preset")
            assertTrue(submit.body.contains(model), "model not forwarded for $preset: ${submit.body}")
            assertTrue(submit.body.contains("清晨七点的安静仪式"), "prompt not forwarded for $preset")
            assertTrue(submit.url.startsWith(baseUrl), "custom base url not honored: ${submit.url}")
            when (preset) {
                CloudVideoPreset.OPENAI_COMPAT -> {
                    assertEquals("$baseUrl/videos", submit.url)
                    assertTrue(submit.body.contains("\"size\":\"720x1280\""), submit.body)
                    assertTrue(submit.body.contains("\"seconds\":\"5\""), submit.body)
                }
                CloudVideoPreset.VOLCENGINE_SEEDANCE -> {
                    assertEquals("$baseUrl/contents/generations/tasks", submit.url)
                    assertTrue(submit.body.contains("\"ratio\":\"9:16\""), submit.body)
                    assertTrue(submit.body.contains("\"duration\":5"), submit.body)
                }
                CloudVideoPreset.DASHSCOPE_WAN -> {
                    assertEquals("$baseUrl/services/aigc/video-generation/video-synthesis", submit.url)
                    assertEquals("enable", submit.headers["X-DashScope-Async"])
                    assertTrue(submit.body.contains("\"size\":\"720*1280\""), submit.body)
                }
                CloudVideoPreset.KLING_COMPAT -> {
                    assertEquals("$baseUrl/videos/text2video", submit.url)
                    assertTrue(submit.body.contains("\"model_name\":\"$model\""), submit.body)
                    assertTrue(submit.body.contains("\"aspect_ratio\":\"9:16\""), submit.body)
                }
                CloudVideoPreset.LOCAL_ONLY -> error("unreachable")
            }
            assertEquals("GET", transport.requests[1].method)
            assertEquals("GET", transport.requests[2].method)
            assertTrue(transport.requests[2].url.contains("job_"), "poll url=${transport.requests[2].url}")
            val download = transport.requests[3]
            assertEquals("GET", download.method)
            if (preset == CloudVideoPreset.OPENAI_COMPAT) {
                assertEquals("$baseUrl/videos/vid_job_1/content", download.url)
                assertEquals("Bearer video-$apiKey", download.headers["Authorization"])
            } else {
                assertTrue(download.url.startsWith("https://cdn.video-cdn.example.com/clips/"), download.url)
                assertNull(download.headers["Authorization"], "cross-host download must not leak key for $preset")
            }

            // Second identical call: pure cache hit, zero extra HTTP, identical path.
            val second = client.generateSlideClip(
                prompt = prompt,
                aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
                durationSec = 5,
                cacheDir = cacheDir,
                localOnly = false,
            )
            assertEquals(first, second)
            assertEquals(4, transport.requests.size, "cache hit must not hit network for $preset")

            // Different prompt => different SHA-256 cache key => new job is submitted.
            val third = client.generateSlideClip(
                prompt = prompt + "（改稿版）",
                aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
                durationSec = 5,
                cacheDir = cacheDir,
                localOnly = false,
            )
            assertNotNull(third)
            assertTrue(third != first)
            assertEquals(8, transport.requests.size, "cache miss must issue a new job for $preset")
        }
    }

    @Test
    fun multiDialectCloudClientHardBlocksLocalOnlyEStopUnsafeEndpointsAndBadDownloadUrls(@TempDir tempDir: Path) {
        val downloadBytes = ByteArray(256) { 7 }
        val validCfg = VideoCloudProviderConfig(
            preset = CloudVideoPreset.OPENAI_COMPAT,
            baseUrl = "https://gw.openai-compat.example.com/v1",
            apiKey = "sk-video-fixture-0002",
            model = "sora-2",
            reuseMainApiKey = false,
        )
        val cacheDir = tempDir.resolve("guard-cache").toFile()

        // localOnly is a hard block: config never read, socket never opened.
        run {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            var configReads = 0
            val client = MultiDialectCloudVideoClient(
                configProvider = { configReads++; validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            val path = client.generateSlideClip("海边日落", VideoAspectRatio.LANDSCAPE_16_9, 4, cacheDir, localOnly = true)
            assertNull(path)
            assertEquals(0, configReads, "localOnly must short-circuit before reading any cloud config")
            assertTrue(transport.requests.isEmpty())
        }

        // Emergency stop and caller cancellation stop before any network.
        run {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { true },
            )
            assertNull(client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false))
            assertTrue(transport.requests.isEmpty(), "e-stop must block before submit")
        }
        run {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            assertNull(
                client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false, isCancelled = { true }),
            )
            assertTrue(transport.requests.isEmpty())
        }

        // Unsafe / SSRF / non-HTTPS endpoints are rejected without any connection attempt.
        val blockedUrls = listOf(
            "http://gw.openai-compat.example.com/v1",
            "https://127.0.0.1/v1",
            "https://192.168.1.20/v1",
            "https://localhost/v1",
            "https://10.0.0.8/v1",
            "https://user:pass@gw.openai-compat.example.com/v1",
        )
        for (badUrl in blockedUrls) {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg.copy(baseUrl = badUrl) },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            assertNull(
                client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false),
                "unsafe endpoint must be blocked: $badUrl",
            )
            assertTrue(transport.requests.isEmpty(), "no socket for $badUrl")
            val submit = client.submit(cloudRequest(localOnly = false))
            assertTrue(submit is CloudVideoSubmission.Rejected, "submit must be rejected for $badUrl")
            assertEquals(MultiDialectCloudVideoClient.ERR_ENDPOINT_BLOCKED, (submit as CloudVideoSubmission.Rejected).errorCode)
            assertTrue(transport.requests.isEmpty())
        }

        // Missing key / LOCAL_ONLY preset / blank prompt => null, zero network.
        for (cfg in listOf(
            validCfg.copy(apiKey = ""),
            validCfg.copy(preset = CloudVideoPreset.LOCAL_ONLY),
            null,
        )) {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { cfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            assertNull(client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false))
            assertNull(client.generateSlideClip("   ", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false))
            assertTrue(transport.requests.isEmpty())
        }

        // Poll hands back a non-HTTPS / loopback download URL => rejected, never downloaded.
        for (badDownload in listOf("http://cdn.video-cdn.example.com/out.mp4", "https://127.0.0.1/out.mp4")) {
            val transport = FakeTransport { req ->
                val path = URL(req.url).path
                when {
                    req.method == "POST" -> FakeResponse(200, """{"id":"vid_job_bad","status":"queued"}""".toByteArray())
                    path == "/v1/videos/vid_job_bad" -> FakeResponse(200, """{"status":"completed","video_url":"$badDownload"}""".toByteArray())
                    else -> FakeResponse(404, ByteArray(0))
                }
            }
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            assertNull(client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cacheDir, localOnly = false))
            assertTrue(transport.requests.none { it.url.contains("out.mp4") }, "unsafe download must never be fetched")
            assertEquals(2, transport.requests.size, "requests=${transport.requests.map { it.url }}")
        }

        // 30MB-style hard download cap (scaled down here): oversized clip is discarded, no cache left behind.
        run {
            val bigBytes = ByteArray(600) { 3 }
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), bigBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                downloadLimitBytes = 256L,
                emergencyStopCheck = { false },
            )
            val cappedDir = tempDir.resolve("cap-cache").toFile()
            assertNull(client.generateSlideClip("海边日落", VideoAspectRatio.PORTRAIT_9_16, 4, cappedDir, localOnly = false))
            assertEquals(0, (cappedDir.listFiles() ?: emptyArray()).size, "oversized clip must not be cached")
        }

        // Storyboard-level CloudVideoProvider contract: localOnly rejected, bad id rejected.
        run {
            val transport = FakeTransport(scriptedCloudResponder(CloudVideoPreset.OPENAI_COMPAT, PollState(), downloadBytes))
            val client = MultiDialectCloudVideoClient(
                configProvider = { validCfg },
                connectionFactory = transport.factory,
                pollIntervalMs = 0L,
                sleeper = {},
                emergencyStopCheck = { false },
            )
            val blocked = client.submit(cloudRequest(localOnly = true))
            assertTrue(blocked is CloudVideoSubmission.Rejected)
            assertEquals(VideoStoryboardPolicy.ERR_CLOUD_BLOCKED_LOCAL_ONLY, (blocked as CloudVideoSubmission.Rejected).errorCode)
            assertTrue(transport.requests.isEmpty())

            val accepted = client.submit(cloudRequest(localOnly = false))
            assertTrue(accepted is CloudVideoSubmission.Accepted, "accepted=$accepted")
            assertEquals("vid_job_1", (accepted as CloudVideoSubmission.Accepted).remoteJobId)

            val badId = client.poll("job/../../etc")
            assertTrue(badId is CloudVideoPollResult.Failed)
            assertEquals(MultiDialectCloudVideoClient.ERR_INVALID_REMOTE_ID, (badId as CloudVideoPollResult.Failed).errorCode)

            val pendingOrReady = client.poll("vid_job_1")
            assertTrue(pendingOrReady is CloudVideoPollResult.Pending || pendingOrReady is CloudVideoPollResult.Ready)
        }
    }

    // ---------------------------------------------------------------------------------------
    // 3) Storyboard codec: persistence round-trip, single-slide patch, reframe
    // ---------------------------------------------------------------------------------------

    @Test
    fun storyboardCodecRoundTripsPersistedJsonAndRejectsCorruption() {
        val original = richStoryboard()
        val encoded = VideoStoryboardCodec.encode(original)
        assertTrue(encoded.contains("\"video_id\":\"vid_codec_01\""))
        assertTrue(encoded.contains("\"motion_layers\""))
        assertTrue(encoded.contains("\"camera\""))
        assertTrue(encoded.contains("\"hero_number\":120.0"), encoded)
        val decoded = VideoStoryboardCodec.decode(encoded)
        assertEquals(original, decoded, "encoded=$encoded")
        assertEquals(encoded, VideoStoryboardCodec.encode(decoded!!), "re-encode must be stable")

        assertNull(VideoStoryboardCodec.decode(null))
        assertNull(VideoStoryboardCodec.decode(""))
        assertNull(VideoStoryboardCodec.decode("{not-json"))
        assertNull(VideoStoryboardCodec.decode("""{"video_id":"x"}"""))
        assertNull(VideoStoryboardCodec.decode("""{"video_id":"x","title":"t","slides":[]}"""))
        assertNull(VideoStoryboardCodec.decode("""{"title":"t","slides":[{"title":"a"}]}"""))
        assertNull(VideoStoryboardCodec.decode("x".repeat(VideoStoryboardCodec.MAX_JSON_CHARS + 1)))
    }

    @Test
    fun storyboardPatchSlideOnlyTouchesTargetSlideAndFailsClosed() {
        val original = richStoryboard()
        val patched = VideoStoryboardCodec.patchSlide(
            original,
            0,
            mapOf(
                "title" to "新的开场标题",
                "bullets" to listOf("第一点", "第二点"),
                "narration" to "改后的口播文案",
                "transition" to "SLIDE_UP",
                "duration" to 5,
            ),
        )
        assertNotNull(patched)
        patched!!
        assertEquals("新的开场标题", patched.slides[0].title)
        assertEquals(listOf("第一点", "第二点"), patched.slides[0].bullets)
        assertEquals("改后的口播文案", patched.slides[0].narration)
        assertEquals(VideoTransitionKind.SLIDE_UP, patched.slides[0].transition)
        assertEquals(5_000L, patched.slides[0].durationMs)
        assertEquals(original.slides[1], patched.slides[1], "other slides must stay untouched")
        assertEquals(original.slides[2], patched.slides[2])
        assertEquals(original.title, patched.title)
        assertEquals(original.theme, patched.theme)

        val recolored = VideoStoryboardCodec.patchSlide(
            original,
            1,
            mapOf("theme" to "AMBER_STUDIO", "duration_ms" to 2_000, "hero_value" to "240", "hero_unit" to "秒"),
        )
        assertNotNull(recolored)
        assertEquals(VideoVisualTheme.AMBER_STUDIO, recolored!!.theme)
        assertEquals(2_000L, recolored.slides[1].durationMs)
        assertEquals("240", recolored.slides[1].heroValue)
        assertEquals("秒", recolored.slides[1].heroUnit)
        assertEquals(original.slides[0], recolored.slides[0])

        val splitBullets = VideoStoryboardCodec.patchSlide(original, 0, mapOf("bullets" to "甲；乙\n丙"))
        assertEquals(listOf("甲", "乙", "丙"), splitBullets!!.slides[0].bullets)

        // Out of range / empty / unknown / wrong type / bad enum / empty content / tainted / over-limit.
        assertNull(VideoStoryboardCodec.patchSlide(original, -1, mapOf("title" to "x")))
        assertNull(VideoStoryboardCodec.patchSlide(original, 3, mapOf("title" to "x")))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, emptyMap()))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("not_a_field" to "x")))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("title" to 42)))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("theme" to "rainbow")))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("transition" to "teleport")))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("bullets" to 7)))
        assertNull(VideoStoryboardCodec.patchSlide(original, 0, mapOf("title" to "sk-" + "123456789012345678901234567890123456")))
        val singleTitleOnly = original.copy(slides = listOf(VideoSlideSpec(layout = VideoSlideLayout.TITLE, title = "只有标题")))
        assertNull(VideoStoryboardCodec.patchSlide(singleTitleOnly, 0, mapOf("title" to " ")))
        val tooLong = original.copy(slides = List(6) { original.slides[1].copy(durationMs = 11_000L) })
        assertNull(VideoStoryboardCodec.patchSlide(tooLong, 0, mapOf("title" to "总时长超限")))
    }

    @Test
    fun storyboardReframeSwitchesAspectRatioKeepsContentAndIsIdempotent() {
        val original = richStoryboard()
        assertEquals(VideoAspectRatio.PORTRAIT_9_16, original.aspectRatio)
        val landscape = VideoStoryboardCodec.reframe(original, VideoAspectRatio.LANDSCAPE_16_9)
        assertEquals(VideoAspectRatio.LANDSCAPE_16_9, landscape.aspectRatio)
        assertEquals(original.slides.size, landscape.slides.size)
        for (i in original.slides.indices) {
            assertEquals(original.slides[i].title, landscape.slides[i].title)
            assertEquals(original.slides[i].durationMs, landscape.slides[i].durationMs)
            assertEquals(original.slides[i].camera.zoomFrom, landscape.slides[i].camera.zoomFrom)
            assertEquals(original.slides[i].camera.zoomTo, landscape.slides[i].camera.zoomTo)
            assertEquals(0f, landscape.slides[i].camera.panXFrom)
            assertEquals(0f, landscape.slides[i].camera.panXTo)
            assertEquals(0f, landscape.slides[i].camera.panYFrom)
            assertEquals(0f, landscape.slides[i].camera.panYTo)
        }
        // Pans were reset (original slide 0 had a pan).
        assertTrue(original.slides[0].camera.panXFrom != 0f)
        val again = VideoStoryboardCodec.reframe(landscape, VideoAspectRatio.LANDSCAPE_16_9)
        assertSame(landscape, again)
        assertEquals(landscape, VideoStoryboardCodec.reframe(landscape, VideoAspectRatio.LANDSCAPE_16_9))
        val square = VideoStoryboardCodec.reframe(landscape, VideoAspectRatio.SQUARE_1_1)
        assertEquals(VideoAspectRatio.SQUARE_1_1, square.aspectRatio)
        // Reframed storyboard still round-trips through the codec.
        assertEquals(square, VideoStoryboardCodec.decode(VideoStoryboardCodec.encode(square)))
    }

    // ---------------------------------------------------------------------------------------
    // 4) VideoStudioStore migration + storyboard/poster persistence
    // ---------------------------------------------------------------------------------------

    @Test
    fun videoStudioStoreMigratesLegacyTableAndPersistsStoryboardJsonAndPosterPath(@TempDir tempDir: Path) {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val outDir = tempDir.resolve("store-out").toFile().apply { mkdirs() }
            // Simulate a pre-upgrade database with the original 20-column schema only.
            sqlite.transaction {
                execute(
                    """CREATE TABLE video_studio_jobs (
                        video_id TEXT PRIMARY KEY NOT NULL, session_id TEXT, title TEXT NOT NULL,
                        status TEXT NOT NULL, engine_mode TEXT NOT NULL, aspect_ratio TEXT NOT NULL,
                        theme TEXT NOT NULL, width_px INTEGER NOT NULL, height_px INTEGER NOT NULL,
                        fps INTEGER NOT NULL, duration_ms INTEGER NOT NULL,
                        has_audio INTEGER NOT NULL DEFAULT 0, file_size_bytes INTEGER NOT NULL DEFAULT 0,
                        mp4_path TEXT, thumbnail_path TEXT, sha256 TEXT, error_code TEXT, error_message TEXT,
                        created_at_ms INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL
                    )""",
                )
                execute(
                    """INSERT INTO video_studio_jobs(video_id, session_id, title, status, engine_mode, aspect_ratio,
                        theme, width_px, height_px, fps, duration_ms, has_audio, file_size_bytes, mp4_path,
                        thumbnail_path, sha256, error_code, error_message, created_at_ms, updated_at_ms)
                       VALUES ('vid_legacy_1', NULL, '旧版视频', 'READY', 'LOCAL_NATIVE', 'PORTRAIT_9_16',
                        'WARM_DARK', 720, 1280, 24, 6000, 1, 1234, NULL, NULL, NULL, NULL, NULL, 100, 100)""",
                )
            }

            val store = VideoStudioStore(sqlite, managedDir = outDir, nowMs = { 5_000L })
            // Second construction must be idempotent (columns already exist).
            val reopened = VideoStudioStore(sqlite, managedDir = outDir, nowMs = { 6_000L })
            val legacy = reopened.get("vid_legacy_1")
            assertNotNull(legacy)
            assertEquals("旧版视频", legacy!!.title)
            assertEquals(VideoJobStatus.READY, legacy.status)
            assertNull(store.getStoryboardJson("vid_legacy_1"))

            val storyboardJson = VideoStoryboardCodec.encode(richStoryboard())
            assertTrue(store.saveStoryboardJson("vid_legacy_1", storyboardJson))
            assertEquals(storyboardJson, reopened.getStoryboardJson("vid_legacy_1"))
            assertEquals(richStoryboard(), VideoStoryboardCodec.decode(reopened.getStoryboardJson("vid_legacy_1")))

            assertTrue(store.saveStoryboardJson("vid_legacy_1", "  "))
            assertNull(reopened.getStoryboardJson("vid_legacy_1"))
            assertTrue(store.saveStoryboardJson("vid_legacy_1", storyboardJson))

            val posterFile = File(outDir, "poster_legacy.png").apply { writeBytes(ByteArray(32) { 9 }) }
            assertTrue(store.updatePosterPath("vid_legacy_1", posterFile.path))
            fun posterColumn(): String? = sqlite.transaction {
                query("SELECT poster_path FROM video_studio_jobs WHERE video_id = ?", listOf("vid_legacy_1"))
                    .firstOrNull()?.get("poster_path")?.toString()
            }
            assertEquals(posterFile.path, posterColumn())

            // Upsert of the same video must preserve the storyboard sidecar and poster path.
            val mp4File = File(outDir, "vid_legacy_1.mp4").apply { writeBytes(ByteArray(128) { 1 }) }
            val saved = store.upsert(
                VideoRenderArtifact(
                    videoId = "vid_legacy_1",
                    sessionId = null,
                    title = "旧版视频（重新渲染）",
                    status = VideoJobStatus.READY,
                    engineMode = VideoEngineMode.LOCAL_NATIVE,
                    aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
                    theme = VideoVisualTheme.WARM_DARK,
                    widthPx = 720,
                    heightPx = 1280,
                    fps = 24,
                    durationMs = 6000,
                    hasAudio = true,
                    fileSizeBytes = 128,
                    mp4Path = mp4File.path,
                    thumbnailPath = null,
                    sha256 = null,
                    createdAtMs = 100,
                    updatedAtMs = 100,
                ),
            )
            assertEquals("旧版视频（重新渲染）", saved.title)
            assertEquals(storyboardJson, reopened.getStoryboardJson("vid_legacy_1"), "upsert must not wipe storyboard")
            assertEquals(posterFile.path, posterColumn(), "upsert must not wipe poster path")

            assertFalse(store.saveStoryboardJson("missing_id", storyboardJson))
            assertFalse(store.updatePosterPath("missing_id", "/tmp/nowhere.png"))
            assertNull(store.getStoryboardJson("missing_id"))
            assertFalse(store.saveStoryboardJson("  ", storyboardJson))

            assertTrue(store.updatePosterPath("vid_legacy_1", null))
            assertNull(posterColumn())

            // Deleting the row removes artifacts inside the managed dir (mp4 + poster).
            assertTrue(store.updatePosterPath("vid_legacy_1", posterFile.path))
            assertTrue(store.delete("vid_legacy_1"))
            assertFalse(mp4File.exists(), "managed mp4 should be deleted")
            assertFalse(posterFile.exists(), "managed poster should be deleted")
            assertNull(reopened.get("vid_legacy_1"))
        }
    }

    // ---------------------------------------------------------------------------------------
    // 5) ProgressiveSkillTools recall: video_studio_edit_slide + multi-select boundary
    // ---------------------------------------------------------------------------------------

    @Test
    fun progressiveSkillRecallSurfacesEditSlideForNaturalLanguageVideoRequestsOnly(@TempDir tempDir: Path) {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val registry = ChatToolRegistry()
            val outDir = tempDir.resolve("recall").toFile().apply { mkdirs() }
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
            var elderCare = false
            val flagsProvider = {
                CognitivePruningFlags(elderCare = elderCare, developerToolsEnabled = false, priceComparisonEnabled = true)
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

            fun discover(query: String): ChatToolExecutionResult.Immediate {
                val call = ChatToolCall(
                    "d_$query",
                    VariantToolPolicy.TOOL_DISCOVER_TOOLS,
                    StrictJsonCodec.encode(mapOf("query" to query)),
                )
                val res = registry.execute(call, ProgressiveSkillTools.META_TOOL_NAMES, ChatToolExecutionContext("s1"))
                return res as ChatToolExecutionResult.Immediate
            }

            // Policy surface: edit_slide is a known safe-write video tool, never read-only.
            val editSlide = VariantToolPolicy.TOOL_VIDEO_STUDIO_EDIT_SLIDE
            assertEquals("video_studio_edit_slide", editSlide)
            assertTrue(editSlide in VariantToolPolicy.VIDEO_STUDIO_SAFE_WRITE_TOOLS)
            assertTrue(editSlide in VariantToolPolicy.VIDEO_STUDIO_TOOLS)
            assertFalse(VariantToolPolicy.isReadOnlyTool(editSlide))
            assertTrue(VariantToolPolicy.isKnownTool(editSlide))

            val videoQueries = listOf(
                "帮我改第 2 幕的标题",
                "换画幅：竖转横",
                "把这段改某幕口播",
                "做成电影感短片",
                "把这篇口播转成视频",
                "生成一条 vlog 片头",
                "局部改稿，改这一幕",
                "帮我做一个竖屏短视频",
                "剪辑我导入的照片素材",
                "转横屏重剪一遍",
                "给这条短片配音",
            )
            for (query in videoQueries) {
                val res = discover(query)
                assertEquals("ok", res.status, "query=$query body=${res.body}")
                assertTrue(editSlide in res.unlockedTools, "query=$query unlocked=${res.unlockedTools}")
                val parsed = json.parseObject(res.body)
                val matches = parsed["matches"] as List<*>
                assertTrue(
                    matches.any { (it as Map<*, *>)["name"] == editSlide },
                    "query=$query matches=$matches",
                )
                assertTrue(res.unlockedTools.any { it.startsWith("video_studio_") }, "query=$query unlocked=${res.unlockedTools}")
            }

            // Non-video requests must never surface any video tool.
            for (query in listOf("帮我订机票", "帮我查一下明天天气", "写一份季度总结报告", "讲个笑话")) {
                val res = discover(query)
                assertEquals("ok", res.status, "query=$query")
                assertTrue(
                    res.unlockedTools.none { it.startsWith("video_studio_") },
                    "query=$query unlocked=${res.unlockedTools}",
                )
                assertFalse(res.body.contains("video_studio"), "query=$query body=${res.body}")
            }

            // Elder-care mode keeps video writes (incl. edit_slide) locked.
            elderCare = true
            val elderRes = discover("帮我改第 2 幕的标题")
            assertEquals("ok", elderRes.status)
            assertFalse(editSlide in elderRes.unlockedTools, "elderCare unlocked=${elderRes.unlockedTools}")
            assertFalse(VariantToolPolicy.TOOL_VIDEO_STUDIO_RENDER in elderRes.unlockedTools)
            elderCare = false
        }
    }

    // ---------------------------------------------------------------------------------------
    // 6) EncryptedConfigStore: new cloud-video fields round-trip encrypted
    // ---------------------------------------------------------------------------------------

    @Test
    fun encryptedConfigStoreRoundTripsVideoCloudSettingsAndKeepsSafeDefaults(@TempDir directory: Path) {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val file = directory.resolve("video-cloud-config")
        fun store() = EncryptedConfigStore(object : EncryptedConfigStore.Storage {
            override fun read(): ByteArray? = if (Files.exists(file)) Files.readAllBytes(file) else null
            override fun write(bytes: ByteArray) {
                Files.write(file, bytes)
            }
            override fun delete() {
                Files.deleteIfExists(file)
            }
        }) { key }

        val fresh = store().load()
        assertEquals("local_only", fresh.videoCloudPreset)
        assertEquals("", fresh.videoCloudBaseUrl)
        assertNull(fresh.videoCloudApiKey)
        assertEquals("", fresh.videoCloudModel)
        assertTrue(fresh.videoCloudReuseMainKey)
        assertEquals("abel_warm_film", fresh.videoDefaultLook)
        assertEquals("none", fresh.videoDefaultOverlayFx)

        val config = store()
        config.save(
            fresh.copy(
                videoCloudPreset = "volcengine_seedance",
                videoCloudBaseUrl = "https://ark.cn-beijing.volces.com/api/v3",
                videoCloudApiKey = "volc-fixture-video-key-0001",
                videoCloudModel = "doubao-seedance-1-0-pro-250528",
                videoCloudReuseMainKey = false,
                videoDefaultLook = "amber_cinema",
                videoDefaultOverlayFx = "light_leak",
            ),
            newApiKey = "non-production-key-fixture",
        )
        val reloaded = store().load()
        assertEquals("volcengine_seedance", reloaded.videoCloudPreset)
        assertEquals("https://ark.cn-beijing.volces.com/api/v3", reloaded.videoCloudBaseUrl)
        assertEquals("volc-fixture-video-key-0001", reloaded.videoCloudApiKey)
        assertEquals("doubao-seedance-1-0-pro-250528", reloaded.videoCloudModel)
        assertFalse(reloaded.videoCloudReuseMainKey)
        assertEquals("amber_cinema", reloaded.videoDefaultLook)
        assertEquals("light_leak", reloaded.videoDefaultOverlayFx)
        assertTrue(reloaded.toString().contains("videoCloudKeyPresent=true"))
        assertFalse(reloaded.toString().contains("volc-fixture-video-key-0001"))
        val rawFile = Base64.getDecoder().decode(Files.readAllBytes(file)).decodeToString()
        assertFalse(rawFile.contains("volc-fixture-video-key-0001"))

        // Keeping the same preset/baseUrl with apiKey=null preserves the stored dedicated key.
        config.save(reloaded.copy(videoCloudApiKey = null, videoCloudReuseMainKey = true))
        assertEquals("volc-fixture-video-key-0001", store().load().videoCloudApiKey)
        assertTrue(store().load().videoCloudReuseMainKey)

        // Explicit empty string clears the dedicated key.
        config.save(store().load().copy(videoCloudApiKey = ""))
        assertNull(store().load().videoCloudApiKey)

        // Switching preset without re-entering a key must not carry the old vendor's key over.
        config.save(store().load().copy(videoCloudApiKey = "volc-fixture-video-key-0002"))
        assertEquals("volc-fixture-video-key-0002", store().load().videoCloudApiKey)
        config.save(
            store().load().copy(
                videoCloudPreset = "openai_compat",
                videoCloudBaseUrl = "https://relay.my-vendor.example.com/v1",
                videoCloudApiKey = null,
            ),
        )
        assertNull(store().load().videoCloudApiKey, "switching vendor must drop the old vendor key")

        // Derived runtime config honors reuse-main-key vs dedicated key.
        val cloud = store().load()
        val cfgReuse = VideoCloudProviderConfig.fromSettings(
            cloud.videoCloudPreset, cloud.videoCloudBaseUrl, cloud.videoCloudModel, cloud.apiKey, cloud.videoCloudApiKey, true,
        )
        assertEquals(cloud.apiKey.orEmpty().trim(), cfgReuse.apiKey)
    }

    // ---------------------------------------------------------------------------------------
    // 7) Source contracts: plain-language UI, collapsible advanced cloud config, share, EGL
    // ---------------------------------------------------------------------------------------

    @Test
    fun videoUiSourceKeepsPlainLanguageEyeCareContractAndCollapsibleCloudPanel() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        val view = File(root, "video/VideoDeliveryCardView.kt").readText()

        // Eye-care / palette contract (also enforced by VideoStudioTest).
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

        // One-tap share + plain-language copy (zero jargon).
        assertTrue(view.contains("VideoGalleryExporter.shareVideo"))
        assertTrue(view.contains("一键分享"))
        assertTrue(view.contains("分享"))
        assertTrue(view.contains("已自动清除定位与设备信息"))
        for (jargon in listOf("WebView", "DSL", "Dialect", "PTS", "FFmpeg", "JSON", "EXIF", "API", "MP4", "base64", "SHA-256")) {
            assertFalse(view.contains(jargon), "jargon '$jargon' must not appear in VideoDeliveryCardView.kt")
        }

        // Collapsible advanced cloud-video panel: 5 presets, custom URL/model, key reuse, save hook.
        assertTrue(view.contains("videoCloudConfigProvider"))
        assertTrue(view.contains("settingsProvider"))
        assertTrue(view.contains("onSaveVideoCloudConfig"))
        assertTrue(view.contains("onSavePreferences"))
        assertTrue(view.contains("VideoStudioCloudSettings"))
        assertTrue(view.contains("VideoStudioCloudSaveRequest"))
        assertTrue(view.contains("CloudVideoPreset.entries"))
        assertTrue(view.contains("进阶设置（可选）"))
        assertTrue(view.contains("收起进阶设置"))
        assertTrue(view.contains("仅本机离线"))
        assertTrue(view.contains("服务密钥"))
        assertTrue(view.contains("服务地址"))
        assertTrue(view.contains("模型名称"))
        assertTrue(view.contains("复用主模型的服务密钥"))
        assertTrue(view.contains("保存设置"))
        assertTrue(view.contains("我的作品"))
        assertTrue(view.contains("试做示例") && view.contains("想做什么视频？"))
        assertTrue(view.contains("暖调纪录") && view.contains("电影感") && view.contains("复古胶片"))
        assertTrue(view.contains("活力节奏") && view.contains("纯净"))
        assertFalse(view.contains("电影影调") || view.contains("画面氛围"))
        assertFalse(view.contains("暖调胶片") || view.contains("青橙电影") || view.contains("黄金落日"))
        assertFalse(view.contains("银盐黑白") || view.contains("自然纯净") || view.contains("电影漏光"))
        assertTrue(view.contains("导入照片或视频"))
        assertTrue(view.contains("云端配音开关"))
        assertTrue(view.contains("visibility = View.GONE"))

        // SettingsPanelSection wires the new callbacks from the encrypted store.
        val settings = File(root, "SettingsPanelSection.kt").readText()
        assertTrue(settings.contains("saveVideoCloudConfigAsync"))
        assertTrue(settings.contains("videoCloudConfigProvider"))
        assertTrue(settings.contains("settingsProvider"))
        assertTrue(settings.contains("onSaveVideoCloudConfig"))
        assertTrue(settings.contains("onSavePreferences"))
        assertTrue(settings.contains("defaultLook ="))
        assertTrue(settings.contains("defaultOverlayFx ="))
        assertTrue(settings.contains("VideoCloudProviderConfig.fromSettings"))
        assertTrue(settings.contains("VideoStudioCloudSettings("))

        // VideoGalleryExporter exposes one-tap share + poster export.
        val exporter = File(root, "video/VideoGalleryExporter.kt").readText()
        assertTrue(exporter.contains("fun shareVideo("))
        assertTrue(exporter.contains("Intent.ACTION_SEND"))
        assertTrue(exporter.contains("fun savePosterToGallery("))
        assertTrue(exporter.contains("MediaStore.Images"))
    }

    @Test
    fun eglHardwareSurfaceEncoderSourcePushesExactPresentationTimestampsAndCleansUp() {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        val source = File(root, "video/EglHardwareSurfaceEncoder.kt").readText()
        assertTrue(source.contains("class EglBitmapSurfacePusher("))
        assertTrue(source.contains("AutoCloseable"))
        assertTrue(source.contains("drawBitmapAndSwap(bitmap: Bitmap, ptsUs: Long)"))
        assertTrue(source.contains("EGLExt.eglPresentationTimeANDROID"))
        assertTrue(source.contains("EGL14.eglSwapBuffers"))
        assertTrue(source.contains("GLUtils.texImage2D"))
        assertTrue(source.contains("glDeleteTextures"))
        assertTrue(source.contains("glDeleteProgram"))
        assertTrue(source.contains("eglDestroySurface"))
        assertTrue(source.contains("eglDestroyContext"))
        assertTrue(source.contains("eglTerminate"))
        assertTrue(source.contains("eglReleaseThread"))
        val closeIdx = source.indexOf("override fun close()")
        assertTrue(closeIdx > 0)
        assertTrue(source.indexOf("eglDestroyContext", closeIdx) > closeIdx)
    }

    // ---------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------

    private data class FakeRequest(
        val method: String,
        val url: String,
        val headers: Map<String, String>,
        val body: String,
    )

    private data class FakeResponse(val code: Int, val body: ByteArray)

    private class FakeTransport(private val responder: (FakeRequest) -> FakeResponse) {
        val requests = mutableListOf<FakeRequest>()

        val factory: (URL) -> HttpURLConnection = { url ->
            object : HttpURLConnection(url) {
                private val reqHeaders = linkedMapOf<String, String>()
                private var currentMethod = "GET"
                private var outBuffer: ByteArrayOutputStream? = null
                private var response: FakeResponse? = null

                private fun execute(): FakeResponse {
                    response?.let { return it }
                    val request = FakeRequest(
                        method = currentMethod,
                        url = url.toString(),
                        headers = HashMap(reqHeaders),
                        body = outBuffer?.toByteArray()?.toString(Charsets.UTF_8).orEmpty(),
                    )
                    requests += request
                    val resp = responder(request)
                    response = resp
                    return resp
                }

                override fun connect() = Unit
                override fun disconnect() = Unit
                override fun usingProxy(): Boolean = false
                override fun setRequestProperty(key: String?, value: String?) {
                    if (key != null) reqHeaders[key] = value ?: ""
                }

                override fun setRequestMethod(method: String?) {
                    if (!method.isNullOrEmpty()) currentMethod = method
                }

                override fun getRequestMethod(): String = currentMethod
                override fun getOutputStream(): OutputStream {
                    val buffer = ByteArrayOutputStream()
                    outBuffer = buffer
                    return buffer
                }

                override fun getResponseCode(): Int = execute().code
                override fun getInputStream(): InputStream = ByteArrayInputStream(execute().body)
                override fun getContentLengthLong(): Long = execute().body.size.toLong()
                override fun getErrorStream(): InputStream? = null
            }
        }
    }

    private class PollState(var polls: Int = 0)

    private fun scriptedCloudResponder(
        preset: CloudVideoPreset,
        state: PollState,
        downloadBytes: ByteArray,
    ): (FakeRequest) -> FakeResponse = { req ->
        val path = URL(req.url).path
        val (submitBody, pendingBody, successBody) = when (preset) {
            CloudVideoPreset.OPENAI_COMPAT -> Triple(
                """{"id":"vid_job_1","status":"queued"}""",
                """{"id":"vid_job_1","status":"in_progress","progress":40}""",
                """{"id":"vid_job_1","status":"completed"}""",
            )
            CloudVideoPreset.VOLCENGINE_SEEDANCE -> Triple(
                """{"id":"cgt_job_1"}""",
                """{"id":"cgt_job_1","status":"running","progress":35}""",
                """{"id":"cgt_job_1","status":"succeeded","content":{"video_url":"https://cdn.video-cdn.example.com/clips/seedance.mp4"}}""",
            )
            CloudVideoPreset.DASHSCOPE_WAN -> Triple(
                """{"request_id":"req_1","output":{"task_id":"wan_job_1","task_status":"PENDING"}}""",
                """{"output":{"task_id":"wan_job_1","task_status":"RUNNING","progress":30}}""",
                """{"output":{"task_id":"wan_job_1","task_status":"SUCCEEDED","progress":100,"video_url":"https://cdn.video-cdn.example.com/clips/wan.mp4"}}""",
            )
            CloudVideoPreset.KLING_COMPAT -> Triple(
                """{"code":0,"data":{"task_id":"kl_job_1","task_status":"submitted"}}""",
                """{"code":0,"data":{"task_id":"kl_job_1","task_status":"processing"}}""",
                """{"code":0,"data":{"task_id":"kl_job_1","task_status":"succeed","task_result":{"videos":[{"url":"https://cdn.video-cdn.example.com/clips/kling.mp4"}]}}}""",
            )
            CloudVideoPreset.LOCAL_ONLY -> Triple("""{"id":"nope"}""", """{}""", """{}""")
        }
        when {
            req.method == "POST" -> {
                state.polls = 0
                FakeResponse(200, submitBody.toByteArray())
            }
            req.method == "GET" && path.endsWith("/content") -> FakeResponse(200, downloadBytes)
            req.method == "GET" && req.url.startsWith("https://cdn.video-cdn.example.com/") -> FakeResponse(200, downloadBytes)
            req.method == "GET" && (path.contains("/videos/") || path.contains("/tasks/")) -> {
                state.polls += 1
                FakeResponse(200, (if (state.polls == 1) pendingBody else successBody).toByteArray())
            }
            else -> FakeResponse(404, ByteArray(0))
        }
    }

    private fun cloudRequest(localOnly: Boolean): VideoStoryboardRequest = VideoStoryboardRequest(
        videoId = "vid_cloud_01",
        title = "海边日落",
        aspectRatio = VideoAspectRatio.LANDSCAPE_16_9,
        theme = VideoVisualTheme.WARM_DARK,
        fps = 24,
        enableNarration = false,
        engineMode = VideoEngineMode.CLOUD_BYOK,
        localOnly = localOnly,
        slides = listOf(
            VideoSlideSpec(
                layout = VideoSlideLayout.TITLE,
                title = "海边日落",
                body = "晚风与晚霞",
                durationMs = 4_000L,
                visualPrompt = "warm sunset over the sea",
            ),
        ),
    )

    private fun richStoryboard(): VideoStoryboardRequest = VideoStoryboardRequest(
        videoId = "vid_codec_01",
        title = "暖光书桌的清晨",
        aspectRatio = VideoAspectRatio.PORTRAIT_9_16,
        theme = VideoVisualTheme.WARM_PAPER,
        fps = 30,
        enableNarration = false,
        engineMode = VideoEngineMode.LOCAL_NATIVE,
        localOnly = true,
        bgmMood = VideoBgmMood.WARM_PIANO,
        bgmAssetPath = null,
        voiceStyle = VideoVoiceStyle.CRISP_HOST,
        slides = listOf(
            VideoSlideSpec(
                layout = VideoSlideLayout.TITLE,
                title = "开场",
                body = "清晨的书桌",
                bullets = listOf("暖光", "咖啡"),
                narration = "清晨的第一缕光",
                durationMs = 4_000L,
                visualPrompt = "warm desk at dawn",
                transition = VideoTransitionKind.WIPE_UP,
                camera = SceneCameraRig(1.02f, 1.08f, -6f, 8f, 2f, -4f),
            ),
            VideoSlideSpec(
                layout = VideoSlideLayout.KPI_HERO,
                title = "数据一页",
                body = "专注时长统计",
                heroValue = "120",
                heroNumber = 120.0,
                heroUnit = "分钟",
                durationMs = 5_000L,
                transition = VideoTransitionKind.ZOOM_DISSOLVE,
                metrics = listOf(
                    VideoMetricItem("专注时长", 95.5, "95.5", "分"),
                    VideoMetricItem("完成率", 0.8, "80", "%"),
                ),
                compareLeft = VideoCompareSide("旧方式", listOf("慢", "贵"), highlight = false, imagePath = null),
                compareRight = VideoCompareSide("新方式", listOf("快", "省"), highlight = true, imagePath = "/tmp/right.png"),
                motionLayers = listOf(
                    MotionLayer(
                        kind = MotionLayerKind.SVG_PATH,
                        pathData = "M 100 100 L 500 500",
                        strokeWidth = 8f,
                        easing = MotionEasing.SPRING,
                    ),
                    MotionLayer(
                        kind = MotionLayerKind.RING_PROGRESS,
                        fromX = 300f,
                        toX = 300f,
                        toY = 300f,
                        progressTo = 0.72f,
                        colorRole = MotionColorRole.TEXT_PRIMARY,
                        countFrom = 0.0,
                        countTo = 72.0,
                        countSuffix = "%",
                        loopFloatAmp = 4f,
                    ),
                ),
            ),
            VideoSlideSpec(
                layout = VideoSlideLayout.HTML_CANVAS,
                title = "网页画布",
                durationMs = 3_000L,
                htmlContent = "<div class=\"card\">你好</div>",
            ),
        ),
    )
}