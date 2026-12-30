package org.mobileagent.v2.app.ui

import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.memory.AgentLesson
import org.mobileagent.v2.app.memory.LessonScope
import org.mobileagent.v2.app.memory.LessonSource
import org.mobileagent.v2.app.remote.tunnel.AbelControlResult
import org.mobileagent.v2.app.remote.tunnel.AbelPairRequest
import org.mobileagent.v2.app.remote.tunnel.AbelPairingResult
import org.mobileagent.v2.app.remote.tunnel.AbelRpcRequest
import org.mobileagent.v2.app.remote.tunnel.AbelRpcResponse
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelEndpoint
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelErrors
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelProtocol
import org.mobileagent.v2.app.remote.tunnel.AbelTunnelTransport
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelBusyAction
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelController
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelCopy
import org.mobileagent.v2.app.remote.tunnel.AbelWorkTunnelUiState
import org.mobileagent.v2.app.remote.tunnel.HostCapabilities
import org.mobileagent.v2.app.remote.tunnel.PairedHostRecord
import org.mobileagent.v2.app.remote.tunnel.PairedHostStore
import org.mobileagent.v2.app.ui.memory.formatLessonCardMeta
import org.mobileagent.v2.app.ui.memory.formatLessonDatePrefix
import org.mobileagent.v2.app.ui.theme.MarsColorMath
import org.mobileagent.v2.app.ui.theme.MarsThemeTokens

/** Wave A polish contracts: public-beta UX-01 date tag, search hint, a11y contrast, multi-host switch. */
class WaveAPolishContractTest {

    private fun source(path: String): String {
        val root = sequenceOf(
            File("src/main/kotlin/org/mobileagent/v2/app"),
            File("app/src/main/kotlin/org/mobileagent/v2/app"),
        ).first(File::isDirectory)
        return File(root, path).readText()
    }

    @Test
    fun `UX-01 lesson cards show plain date prefix and keep telemetry behind developer mode`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val updatedAtMs = ZonedDateTime.of(2026, 12, 26, 9, 30, 0, 0, zone)
            .toInstant()
            .toEpochMilli()
        val lesson = AgentLesson(
            lessonId = "lesson-ux-01",
            scope = LessonScope.CHAT,
            appPackage = "com.example.chat",
            triggerPattern = "点发送没反应",
            pitfallSummary = "按钮被键盘挡住",
            resolutionAdvice = "先收起键盘再点发送",
            source = LessonSource.AUTO_RECOVERY,
            confidenceScore = 0.76,
            hitCount = 3,
            failureCount = 1,
            createdAtMs = updatedAtMs,
            updatedAtMs = updatedAtMs,
        )
        assertEquals("12 月 26 日学到", formatLessonDatePrefix(updatedAtMs, zone))
        val normal = formatLessonCardMeta(lesson, developerMode = false, zoneId = zone)
        assertEquals("12 月 26 日学到", normal)
        assertFalse(normal.contains("命中"))
        assertFalse(normal.contains("置信度"))
        assertFalse(normal.contains("com.example.chat"))
        val developer = formatLessonCardMeta(lesson, developerMode = true, zoneId = zone)
        assertTrue(developer.contains("命中 3"))
        assertTrue(developer.contains("置信度 0.76"))
        assertTrue(developer.contains("com.example.chat"))

        val memory = source("ui/memory/MemoryHubWorkstreamPane.kt")
        assertTrue(memory.contains("internal fun formatLessonDatePrefix("))
        assertTrue(memory.contains("internal fun formatLessonCardMeta("))
        assertTrue(memory.contains("formatLessonCardMeta(lesson, developerMode = true)"))
        assertTrue(memory.contains("formatLessonDatePrefix(lesson.updatedAtMs)"))
        assertTrue(memory.contains("fontFeatureSettings = MarsType.TABULAR_NUMS"))
        assertFalse(memory.contains("PromptTimelineFormatter"))
    }

    @Test
    fun `web search api key hint is shortened without truncation`() {
        val settings = source("SettingsOtaController.kt")
        assertTrue(settings.contains("选填密钥（留空自动用内置）"))
        assertTrue(settings.contains("自定义搜索地址（可选）"))
        assertTrue(settings.contains("搜索密钥（可选）"))
        assertFalse(settings.contains("输入 Tavily / Brave / Serper API Key"))
        assertFalse(settings.contains("自定义 Endpoint URL"))
        assertFalse(settings.contains("Search API Key（可选）"))
    }

    @Test
    fun `A11Y-01 dark disabledText rises above five to one and stays below textSecondary`() {
        val dark = MarsThemeTokens.EYE_CARE_DARK
        val contrast = MarsColorMath.contrastRatio(dark.disabledText, dark.disabledFill)
        assertTrue(contrast >= 5.0, "disabledText on disabledFill contrast was $contrast")
        assertTrue(
            MarsColorMath.relativeLuminance(dark.disabledText) <
                MarsColorMath.relativeLuminance(dark.textSecondary),
            "disabledText must stay dimmer than textSecondary",
        )
        val rgb = dark.disabledText and 0xFFFFFF
        assertNotEquals(0x000000, rgb)
        assertNotEquals(0xFFFFFF, rgb)
    }

    @Test
    fun `multi host copy and dialog contracts stay wired`() {
        assertEquals("设为当前", AbelWorkTunnelCopy.SET_ACTIVE_ACTION)
        assertEquals("当前默认", AbelWorkTunnelCopy.ACTIVE_HOST_BADGE)
        val host = PairedHostRecord(
            hostNodeId = OLD_HOST,
            displayLabel = "书房主机",
            fingerprint = "1a2b3c4d",
            pairedAtEpochMs = 1_000L,
            capabilities = hostCaps(),
        )
        assertEquals("已切换当前电脑：已配对 · 书房主机", AbelWorkTunnelCopy.hostSelectedMessage(host))

        val dialog = source("remote/tunnel/AbelWorkTunnelDialog.kt")
        assertTrue(dialog.contains("AbelWorkTunnelCopy.SET_ACTIVE_ACTION"))
        assertTrue(dialog.contains("AbelWorkTunnelCopy.ACTIVE_HOST_BADGE"))
        assertTrue(dialog.contains("controller.selectActiveHost(host.hostNodeId)"))
        assertTrue(dialog.contains("palette.accentPrimary"))
        assertTrue(dialog.contains("state.pairedHosts.count { !it.revoked } > 1"))
        assertTrue(dialog.contains("activity.dp(48)"))
        assertTrue(dialog.contains("MarsLegacyPanelStyler.apply(row, palette)"))

        val controller = source("remote/tunnel/AbelWorkTunnelController.kt")
        assertTrue(controller.contains("fun selectActiveHost(hostNodeId: String): Boolean"))
        assertTrue(controller.contains("preferredActiveHostId"))
    }

    @Test
    fun `selectActiveHost switches to older host and survives refresh`() {
        val fixture = WaveTunnelFixture { store ->
            recordHost(store, OLD_HOST, "旧电脑", 1_000L, "1a2b3c4d")
            recordHost(store, NEW_HOST, "新电脑", 2_000L, "2b3c4d5e")
        }
        try {
            assertEquals(NEW_HOST, fixture.controller.state.activeHost?.hostNodeId)

            val observed = CopyOnWriteArrayList<AbelWorkTunnelUiState>()
            val listener: (AbelWorkTunnelUiState) -> Unit = { state -> observed += state }
            fixture.controller.addListener(listener)
            assertTrue(fixture.controller.selectActiveHost(OLD_HOST))
            fixture.controller.removeListener(listener)

            val switched = fixture.controller.state
            assertEquals(OLD_HOST, switched.activeHost?.hostNodeId)
            assertEquals("已切换当前电脑：已配对 · 旧电脑", switched.lastStatusMessage)
            assertNull(switched.lastErrorMessage)
            assertTrue(
                observed.any { snapshot ->
                    snapshot.activeHost?.hostNodeId == OLD_HOST &&
                        snapshot.lastStatusMessage == "已切换当前电脑：已配对 · 旧电脑"
                },
            )

            val refreshed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 2 && it.activeHost?.hostNodeId == OLD_HOST }
            assertEquals(OLD_HOST, refreshed.activeHost?.hostNodeId)

            assertFalse(fixture.controller.selectActiveHost("unknown-host"))
            assertFalse(fixture.controller.selectActiveHost("   "))
            assertEquals(OLD_HOST, fixture.controller.state.activeHost?.hostNodeId)
            assertNull(fixture.controller.state.lastErrorMessage)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `explicit probe promotes target host to preferred active host`() {
        val fixture = WaveTunnelFixture { store ->
            recordHost(store, OLD_HOST, "旧电脑", 1_000L, "1a2b3c4d")
            recordHost(store, NEW_HOST, "新电脑", 2_000L, "2b3c4d5e")
        }
        try {
            val probed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost(OLD_HOST) },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == OLD_HOST
            }
            assertEquals(OLD_HOST, probed.activeHost?.hostNodeId)
            assertTrue(probed.lastProbe?.healthy == true)
            assertEquals(OLD_HOST, fixture.transport.connectEndpoints.last().hostNodeId)

            val refreshed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 2 && it.activeHost?.hostNodeId == OLD_HOST }
            assertEquals(OLD_HOST, refreshed.activeHost?.hostNodeId)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `selectActiveHost dispatches reconnect on background executor without blocking caller`() {
        val fixture = WaveTunnelFixture { store ->
            recordHost(store, OLD_HOST, "旧电脑", 1_000L, "1a2b3c4d")
            recordHost(store, NEW_HOST, "新电脑", 2_000L, "2b3c4d5e")
        }
        val caller = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wave-a-ui-select-caller").apply { isDaemon = true }
        }
        try {
            awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost(NEW_HOST) },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == NEW_HOST
            }
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            fixture.transport.gatedHostId = OLD_HOST
            fixture.transport.connectEntered = entered
            fixture.transport.connectRelease = release

            val call = caller.submit<Boolean> { fixture.controller.selectActiveHost(OLD_HOST) }
            assertTrue(call.get(2, TimeUnit.SECONDS), "selectActiveHost must return promptly")
            assertTrue(
                entered.await(2, TimeUnit.SECONDS),
                "background reconnect should start on the controller executor",
            )
            assertEquals(1, release.count, "caller returned while the reconnect is still blocked")

            val switched = fixture.controller.state
            assertEquals(OLD_HOST, switched.activeHost?.hostNodeId)
            assertEquals("已切换当前电脑：已配对 · 旧电脑", switched.lastStatusMessage)

            release.countDown()
            val probed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == OLD_HOST
            }
            assertEquals(OLD_HOST, probed.activeHost?.hostNodeId)
        } finally {
            caller.shutdownNow()
            fixture.close()
        }
    }

    @Test
    fun `probeActiveHost without explicit id prefers preferredActiveHostId over stale connected host`() {
        val fixture = WaveTunnelFixture { store ->
            recordHost(store, OLD_HOST, "旧电脑", 1_000L, "1a2b3c4d")
            recordHost(store, NEW_HOST, "新电脑", 2_000L, "2b3c4d5e")
        }
        try {
            awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost(NEW_HOST) },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == NEW_HOST
            }
            assertEquals(NEW_HOST, fixture.transport.connectEndpoints.last().hostNodeId)

            val failed = CountDownLatch(1)
            fixture.transport.failNextConnectForHostId = OLD_HOST
            fixture.transport.failAttemptLatch = failed
            assertTrue(fixture.controller.selectActiveHost(OLD_HOST))
            assertTrue(
                failed.await(2, TimeUnit.SECONDS),
                "async reconnect attempt should run and fail on the background executor",
            )
            val attemptsBeforeProbe = fixture.transport.connectEndpoints.size

            val probed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == OLD_HOST
            }
            assertEquals(OLD_HOST, probed.activeHost?.hostNodeId)
            assertTrue(probed.lastProbe?.healthy == true)
            assertTrue(
                fixture.transport.connectEndpoints.size > attemptsBeforeProbe,
                "probe must reconnect the preferred host instead of reusing the stale connected host",
            )
            assertEquals(OLD_HOST, fixture.transport.connectEndpoints.last().hostNodeId)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `revoking active host falls back to remaining authorized host`() {
        val fixture = WaveTunnelFixture { store ->
            recordHost(store, OLD_HOST, "旧电脑", 1_000L, "1a2b3c4d")
            recordHost(store, NEW_HOST, "新电脑", 2_000L, "2b3c4d5e")
        }
        try {
            assertTrue(fixture.controller.selectActiveHost(OLD_HOST))
            assertEquals(OLD_HOST, fixture.controller.state.activeHost?.hostNodeId)

            val afterRevoke = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeHost(OLD_HOST) },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertEquals(NEW_HOST, afterRevoke.pairedHosts.single().hostNodeId)
            assertEquals(NEW_HOST, afterRevoke.activeHost?.hostNodeId)
            assertEquals("已解除配对 · 旧电脑", afterRevoke.lastStatusMessage)

            val afterRefresh = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 1 && it.activeHost?.hostNodeId == NEW_HOST }
            assertEquals(NEW_HOST, afterRefresh.activeHost?.hostNodeId)

            val afterRevokeAll = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeAll() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.isEmpty() }
            assertNull(afterRevokeAll.activeHost)
            assertEquals("已解除全部配对", afterRevokeAll.lastStatusMessage)
        } finally {
            fixture.close()
        }
    }

    private fun awaitStateAfter(
        controller: AbelWorkTunnelController,
        action: () -> Boolean,
        predicate: (AbelWorkTunnelUiState) -> Boolean,
    ): AbelWorkTunnelUiState {
        val latch = CountDownLatch(1)
        val result = AtomicReference<AbelWorkTunnelUiState>()
        val listener: (AbelWorkTunnelUiState) -> Unit = { state ->
            if (predicate(state)) {
                result.set(state)
                latch.countDown()
            }
        }
        controller.addListener(listener)
        try {
            assertTrue(action(), "controller rejected operation")
            assertTrue(latch.await(5, TimeUnit.SECONDS), "timed out waiting for controller state")
            return result.get()
        } finally {
            controller.removeListener(listener)
        }
    }

    private fun recordHost(
        store: PairedHostStore,
        hostNodeId: String,
        label: String,
        pairedAtMs: Long,
        fingerprint: String,
    ) {
        store.recordPairedHost(
            hostNodeId = hostNodeId,
            displayLabel = label,
            fingerprint = fingerprint,
            pairedAtEpochMs = pairedAtMs,
            capabilities = hostCaps(),
        )
    }

    private class WaveTunnelFixture(
        preload: (PairedHostStore) -> Unit,
    ) : AutoCloseable {
        private val root: File = Files.createTempDirectory("wave-a-ui-tunnel-").toFile()
        private val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
        val store: PairedHostStore = PairedHostStore.inDirectory(stateDir).also(preload)
        val transport = RecordingTransport()
        private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "wave-a-ui-test").apply { isDaemon = true }
        }
        val controller: AbelWorkTunnelController = AbelWorkTunnelController(
            pairedHostStore = store,
            transport = transport,
            nowMs = { 1_800_000_000_000L },
            delayMs = {},
            developerMode = { false },
            executor = executor,
            dispatch = { block -> block() },
            nativeBackendProbe = { true },
            deviceLabelDefault = "Abel Android",
        )

        override fun close() {
            controller.close()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    private class RecordingTransport : AbelTunnelTransport {
        val connectEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()

        @Volatile
        var gatedHostId: String? = null

        @Volatile
        var connectEntered: CountDownLatch? = null

        @Volatile
        var connectRelease: CountDownLatch? = null

        @Volatile
        var failNextConnectForHostId: String? = null

        @Volatile
        var failAttemptLatch: CountDownLatch? = null

        override fun connect(endpoint: AbelTunnelEndpoint) {
            connectEndpoints += endpoint
            if (endpoint.hostNodeId == failNextConnectForHostId) {
                failNextConnectForHostId = null
                failAttemptLatch?.countDown()
                throw IllegalStateException("simulated connect failure")
            }
            if (endpoint.hostNodeId == gatedHostId) {
                connectEntered?.countDown()
                connectRelease?.await(5, TimeUnit.SECONDS)
            }
        }

        override fun pair(request: AbelPairRequest): AbelPairingResult =
            AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST)

        override fun call(request: AbelRpcRequest): AbelRpcResponse = when (request.toolId) {
            AbelTunnelProtocol.TOOL_PING -> AbelRpcResponse.ok(
                requestId = request.requestId,
                payload = linkedMapOf(
                    "pong" to true,
                    "version" to "0.1.0",
                    "os" to "linux",
                    "arch" to "x86_64",
                ),
            )
            AbelTunnelProtocol.TOOL_DOCTOR -> AbelRpcResponse.ok(
                requestId = request.requestId,
                payload = linkedMapOf(
                    "ok" to true,
                    "version" to "0.1.0",
                    "os" to "linux",
                    "arch" to "x86_64",
                ),
            )
            AbelTunnelProtocol.TOOL_JOB_LIST -> AbelRpcResponse.ok(
                requestId = request.requestId,
                payload = linkedMapOf("jobs" to emptyList<Any>()),
            )
            else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
        }

        override fun cancel(requestId: String): AbelControlResult =
            AbelControlResult.cancelled(requestId, 0)

        override fun estop(): AbelControlResult = AbelControlResult.estopTriggered(0)

        override fun close() = Unit
    }

    private companion object {
        const val OLD_HOST = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val NEW_HOST = "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"

        fun hostCaps(): HostCapabilities = HostCapabilities(
            version = "0.1.0",
            os = "linux",
            arch = "x86_64",
            supportedTiers = listOf("read_only", "dry_run", "gated"),
        )
    }
}