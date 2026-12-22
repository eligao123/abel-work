package org.mobileagent.v2.app.remote.tunnel

import android.content.Context
import android.content.ContextWrapper
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.Base64

private val TEST_HOST_ID = "a".repeat(64)
private val TEST_HOST_ID_2 = "c".repeat(64)
private val TEST_CLIENT_ID = "b".repeat(64)
private const val TEST_FINGERPRINT = "1a2b3c4d"
private val TEST_PAIR_TOKEN = "0123456789abcdef".repeat(4)
private const val TEST_NOW_MS = 1_800_000_000_000L

private val FORBIDDEN_TERMS = listOf(
    "ALPN", "QUIC", "iroh", "JNI", "RPC", "CAS", "L1", "L2", "L3",
    "daemon", "node_id", "nodeid", "preview_token",
)

class AbelWorkTunnelControllerTest {
    @Test
    fun `empty refresh and summaries stay natural outside developer mode`() {
        val fixture = TunnelFixture()
        try {
            val nonDev = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.nativeBackendReady && it.lastStatusMessage == "未配对电脑" }
            assertTrue(nonDev.pairedHosts.isEmpty())
            assertNull(nonDev.activeHost)
            assertEquals(AbelWorkTunnelBusyAction.IDLE, nonDev.busyAction)
            assertNull(nonDev.lastErrorMessage)
            assertEquals("未配对电脑", AbelWorkTunnelCopy.entrySummary(nonDev.pairedHosts, false))
            assertEquals("未配对电脑", AbelWorkTunnelCopy.entrySummary(nonDev.pairedHosts, true))

            fixture.store.recordPairedHost(
                hostNodeId = TEST_HOST_ID,
                displayLabel = "书房主机",
                fingerprint = TEST_FINGERPRINT,
                pairedAtEpochMs = TEST_NOW_MS,
                capabilities = hostCapabilities(),
            )
            fixture.developerModeFlag.set(true)
            val developer = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 1 && it.lastStatusMessage.startsWith("已配对 1 台") }
            assertEquals(TEST_HOST_ID, developer.activeHost?.hostNodeId)
            val naturalSummary = AbelWorkTunnelCopy.entrySummary(developer.pairedHosts, false)
            val developerSummary = AbelWorkTunnelCopy.entrySummary(developer.pairedHosts, true)
            assertEquals("已配对 1 台 · 书房主机", naturalSummary)
            assertTrue(developerSummary.contains(TEST_HOST_ID.take(8)))
            assertNoForbiddenTerms(naturalSummary)
            assertNoForbiddenTerms(AbelWorkTunnelCopy.dialogHeadline(developer.pairedHosts, false))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `cold start seeds paired host summary synchronously before any refresh`() {
        val fixture = TunnelFixture(
            preloadHosts = { store ->
                seedHost(store)
                store.recordPairedHost(
                    hostNodeId = TEST_HOST_ID_2,
                    displayLabel = "客厅电脑",
                    fingerprint = "2b3c4d5e",
                    pairedAtEpochMs = TEST_NOW_MS + 1L,
                    capabilities = hostCapabilities(),
                )
            },
        )
        try {
            val initial = fixture.controller.state
            assertEquals(listOf(TEST_HOST_ID, TEST_HOST_ID_2), initial.pairedHosts.map { it.hostNodeId })
            assertEquals(TEST_HOST_ID_2, initial.activeHost?.hostNodeId)
            assertEquals("已配对 2 台 · 书房主机 等", AbelWorkTunnelCopy.entrySummary(initial.pairedHosts, false))
            assertEquals("已配对 2 台 · 书房主机 等", initial.lastStatusMessage)
            assertTrue(initial.nativeBackendReady)
            assertEquals(AbelWorkTunnelBusyAction.IDLE, initial.busyAction)
            assertNull(initial.lastErrorMessage)
            assertTrue(fixture.transport.connectEndpoints.isEmpty())
            assertTrue(fixture.transport.callRequests.isEmpty())
            assertNoForbiddenTerms(AbelWorkTunnelCopy.entrySummary(initial.pairedHosts, false))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `newest paired host is default while explicit selection is preserved`() {
        val fixture = TunnelFixture(
            preloadHosts = { store ->
                store.recordPairedHost(
                    hostNodeId = TEST_HOST_ID,
                    displayLabel = "旧电脑",
                    fingerprint = TEST_FINGERPRINT,
                    pairedAtEpochMs = 1_000L,
                    capabilities = hostCapabilities(),
                )
                store.recordPairedHost(
                    hostNodeId = TEST_HOST_ID_2,
                    displayLabel = "新电脑",
                    fingerprint = "2b3c4d5e",
                    pairedAtEpochMs = 2_000L,
                    capabilities = hostCapabilities(),
                )
            },
        )
        try {
            assertEquals(TEST_HOST_ID_2, fixture.controller.state.activeHost?.hostNodeId)
            val refreshed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 2 && it.nativeBackendReady }
            assertEquals(TEST_HOST_ID_2, refreshed.activeHost?.hostNodeId)

            val explicit = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost(TEST_HOST_ID) },
            ) {
                it.busyAction == AbelWorkTunnelBusyAction.IDLE &&
                    it.lastProbe?.hostNodeId == TEST_HOST_ID
            }
            assertEquals(TEST_HOST_ID, explicit.activeHost?.hostNodeId)

            val afterRefresh = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.lastStatusMessage.startsWith("已配对 2 台") }
            assertEquals(TEST_HOST_ID, afterRefresh.activeHost?.hostNodeId)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `valid ticket pairs host without retaining pair token in state or stored roster`() {
        val fixture = TunnelFixture()
        try {
            val rawTicket = ticketJson()
            val observed = CopyOnWriteArrayList<AbelWorkTunnelUiState>()
            val listener: (AbelWorkTunnelUiState) -> Unit = { state -> observed += state }
            fixture.controller.addListener(listener)
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(rawTicket, "  我的手账手机  ") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            fixture.controller.removeListener(listener)

            assertEquals(TEST_HOST_ID, state.pairedHosts.single().hostNodeId)
            assertEquals("我的电脑 · 1a2b", state.pairedHosts.single().displayLabel)
            assertEquals(TEST_HOST_ID, state.activeHost?.hostNodeId)
            assertEquals("配对成功 · 我的电脑 · 1a2b", state.lastStatusMessage)
            assertNull(state.lastErrorMessage)
            assertEquals("已配对 1 台 · 我的电脑 · 1a2b", AbelWorkTunnelCopy.entrySummary(state.pairedHosts, false))
            assertEquals(1, fixture.transport.pairRequests.size)
            assertEquals(TEST_PAIR_TOKEN, fixture.transport.pairRequests.single().pairToken)

            val persisted = File(fixture.stateDir, PairedHostStore.FILE_NAME).readText(Charsets.UTF_8)
            assertFalse(persisted.contains(TEST_PAIR_TOKEN))
            assertFalse(persisted.contains("pair_token"))
            assertFalse(state.toString().contains(TEST_PAIR_TOKEN))
            assertFalse(state.lastStatusMessage.contains(TEST_PAIR_TOKEN))
            assertFalse(state.lastErrorMessage.orEmpty().contains(TEST_PAIR_TOKEN))
            observed.forEach { snapshot ->
                assertFalse(snapshot.toString().contains(TEST_PAIR_TOKEN))
                assertFalse(snapshot.lastStatusMessage.contains(TEST_PAIR_TOKEN))
                assertFalse(snapshot.lastErrorMessage.orEmpty().contains(TEST_PAIR_TOKEN))
            }
            assertNoForbiddenTerms(state.lastStatusMessage)
            assertNoForbiddenTerms(AbelWorkTunnelCopy.hostCapabilitySummary(state.pairedHosts.single(), false))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `short ticket link normalizes before parsing and pairs through transport`() {
        val fixture = TunnelFixture()
        try {
            val malformed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson("abel://p1/!!!", "链接测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertTrue(malformed.lastErrorMessage.orEmpty().contains("配对码"))
            assertNoForbiddenTerms(malformed.lastErrorMessage.orEmpty())
            assertEquals(0, fixture.transport.connectEndpoints.size)
            assertEquals(0, fixture.transport.pairRequests.size)

            val rawJson = ticketJson()
            val link = "abel://p1/" +
                Base64.getUrlEncoder().withoutPadding().encodeToString(rawJson.toByteArray(Charsets.UTF_8))
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson("  $link  ", "链接测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertEquals(TEST_HOST_ID, state.pairedHosts.single().hostNodeId)
            assertEquals("我的电脑 · 1a2b", state.pairedHosts.single().displayLabel)
            assertEquals("配对成功 · 我的电脑 · 1a2b", state.lastStatusMessage)
            assertEquals(1, fixture.transport.pairRequests.size)
            assertEquals(TEST_PAIR_TOKEN, fixture.transport.pairRequests.single().pairToken)
            assertEquals(2, fixture.transport.connectEndpoints.size)
            assertTrue(
                fixture.transport.connectEndpoints.all { endpoint ->
                    endpoint.hostNodeId == TEST_HOST_ID && endpoint.addr == "127.0.0.1:4000"
                },
            )
            assertNoForbiddenTerms(state.lastStatusMessage)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `host label from computer overrides phone model in stored roster and settings summary`() {
        val fixture = TunnelFixture()
        try {
            val rawTicket = ticketJson(hostLabel = "  批次4A直连主机\u0007\n ")
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(rawTicket, "sdk_gphone64_x86_64") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            val host = state.pairedHosts.single()
            assertEquals("批次4A直连主机", host.displayLabel)
            assertEquals("配对成功 · 批次4A直连主机", state.lastStatusMessage)
            assertEquals("已配对 1 台 · 批次4A直连主机", AbelWorkTunnelCopy.entrySummary(state.pairedHosts, false))
            assertEquals("sdk_gphone64_x86_64", fixture.transport.pairRequests.single().deviceLabel)
            val persisted = File(fixture.stateDir, PairedHostStore.FILE_NAME).readText(Charsets.UTF_8)
            assertTrue(persisted.contains("\"display_label\":\"批次4A直连主机\""))
            assertFalse(persisted.contains("sdk_gphone64_x86_64"))
            assertEquals("批次4A直连主机", PairedHostStore.inDirectory(fixture.stateDir).find(TEST_HOST_ID)?.displayLabel)
            assertNoForbiddenTerms(state.lastStatusMessage)
            assertNoForbiddenTerms(AbelWorkTunnelCopy.entrySummary(state.pairedHosts, false))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `legacy ticket without host label uses neutral computer name instead of phone model`() {
        val fixture = TunnelFixture()
        try {
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(ticketJson(), "sdk_gphone64_x86_64") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertEquals("我的电脑 · 1a2b", state.pairedHosts.single().displayLabel)
            assertEquals("配对成功 · 我的电脑 · 1a2b", state.lastStatusMessage)
            assertEquals("已配对 1 台 · 我的电脑 · 1a2b", AbelWorkTunnelCopy.entrySummary(state.pairedHosts, false))
            assertEquals("sdk_gphone64_x86_64", fixture.transport.pairRequests.single().deviceLabel)
            val persisted = File(fixture.stateDir, PairedHostStore.FILE_NAME).readText(Charsets.UTF_8)
            assertFalse(persisted.contains("sdk_gphone64_x86_64"))
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `blank control only and overlong host labels are sanitized with safe fallback`() {
        val blankFixture = TunnelFixture()
        try {
            val state = awaitStateAfter(
                blankFixture.controller,
                { blankFixture.controller.pairWithTicketJson(ticketJson(hostLabel = " \u0000\u0007\n\t "), "sdk_gphone64_x86_64") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertEquals("我的电脑 · 1a2b", state.pairedHosts.single().displayLabel)
        } finally {
            blankFixture.close()
        }

        val longFixture = TunnelFixture()
        try {
            val longHostLabel = "主".repeat(80)
            val state = awaitStateAfter(
                longFixture.controller,
                { longFixture.controller.pairWithTicketJson(ticketJson(hostLabel = longHostLabel), "sdk_gphone64_x86_64") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            val expected = "主".repeat(MAX_HOST_LABEL_CHARS)
            val host = state.pairedHosts.single()
            assertEquals(expected, host.displayLabel)
            assertEquals(expected, PairedHostStore.inDirectory(longFixture.stateDir).find(TEST_HOST_ID)?.displayLabel)
            assertEquals("配对成功 · ${AbelWorkTunnelCopy.displayName(host)}", state.lastStatusMessage)
            assertEquals("已配对 1 台 · ${AbelWorkTunnelCopy.displayName(host)}", AbelWorkTunnelCopy.entrySummary(state.pairedHosts, false))
            assertTrue(AbelWorkTunnelCopy.displayName(host).endsWith("…"))
        } finally {
            longFixture.close()
        }
    }

    @Test
    fun `pair transport failure is redacted and leaves store empty`() {
        val fixture = TunnelFixture()
        try {
            fixture.transport.onPair = {
                AbelPairingResult.error(AbelTunnelErrors.PEER_UNAUTHORIZED, "raw ${TEST_PAIR_TOKEN}")
            }
            val rawTicket = ticketJson()
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(rawTicket, "测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertEquals(AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PEER_UNAUTHORIZED), state.lastErrorMessage)
            assertFalse(state.lastErrorMessage.orEmpty().contains(TEST_PAIR_TOKEN))
            assertFalse(state.toString().contains(TEST_PAIR_TOKEN))
            assertTrue(state.pairedHosts.isEmpty())
            assertFalse(File(fixture.stateDir, PairedHostStore.FILE_NAME).exists())
            assertNoForbiddenTerms(state.lastErrorMessage.orEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `malformed and expired tickets are rejected locally before transport`() {
        val fixture = TunnelFixture()
        try {
            val malformed = "not-a-ticket-${TEST_PAIR_TOKEN}"
            val malformedState = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(malformed, "测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertTrue(malformedState.lastErrorMessage.orEmpty().contains("配对码无效"))
            assertFalse(malformedState.lastErrorMessage.orEmpty().contains(TEST_PAIR_TOKEN))
            assertFalse(malformedState.lastErrorMessage.orEmpty().contains(malformed))
            assertEquals(0, fixture.transport.connectEndpoints.size)
            assertEquals(0, fixture.transport.pairRequests.size)

            val expired = ticketJson(expiresAtMs = TEST_NOW_MS - 1_000L, ttlSecs = 1L)
            val expiredState = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(expired, "测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertTrue(expiredState.lastErrorMessage.orEmpty().contains("过期"))
            assertFalse(expiredState.lastErrorMessage.orEmpty().contains(TEST_PAIR_TOKEN))
            assertFalse(expiredState.lastErrorMessage.orEmpty().contains(expired))
            assertEquals(0, fixture.transport.connectEndpoints.size)
            assertEquals(0, fixture.transport.pairRequests.size)
            assertNoForbiddenTerms(malformedState.lastErrorMessage.orEmpty())
            assertNoForbiddenTerms(expiredState.lastErrorMessage.orEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `probe performs ping and doctor read only and reports latency and health`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            fixture.transport.onCall = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_PING) {
                    fixture.now.addAndGet(17L)
                }
                defaultResponse(request)
            }
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastProbe != null }
            val probe = state.lastProbe ?: error("missing probe result")
            assertTrue(probe.healthy)
            assertTrue(probe.doctorOk)
            assertEquals(17L, probe.latencyMs)
            assertEquals("0.1.0", probe.hostVersion)
            assertEquals("linux", probe.hostOs)
            assertEquals("x86_64", probe.hostArch)
            assertEquals(1, fixture.transport.connectEndpoints.size)
            assertEquals(
                listOf(AbelTunnelProtocol.TOOL_PING, AbelTunnelProtocol.TOOL_DOCTOR),
                fixture.transport.callRequests.map { it.toolId },
            )
            assertTrue(fixture.transport.callRequests.all { it.effectTier == EffectTier.READ_ONLY })
            assertTrue(state.lastStatusMessage.contains("连通正常"))
            assertTrue(state.lastStatusMessage.contains("17 ms"))
            assertNull(state.lastErrorMessage)
            assertNoForbiddenTerms(state.lastStatusMessage)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `probe retries transient read only failure and then succeeds`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            val pingAttempts = AtomicInteger(0)
            fixture.transport.onCall = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_PING && pingAttempts.incrementAndGet() == 1) {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.CONNECT_TIMEOUT, "timeout")
                } else {
                    defaultResponse(request)
                }
            }
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastProbe != null }
            assertTrue(state.lastProbe?.healthy == true)
            assertEquals(2, pingAttempts.get())
            assertEquals(3, fixture.transport.callRequests.size)
            assertEquals(listOf(400L), fixture.delays.toList())
            assertNull(state.lastErrorMessage)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `probe reconnects broken active connection after pair and reports health`() {
        val fixture = TunnelFixture()
        try {
            val paired = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(ticketJson(), "测试手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 && it.activeHost != null }
            assertEquals(TEST_HOST_ID, paired.activeHost?.hostNodeId)

            val pingAttempts = AtomicInteger(0)
            fixture.transport.onCall = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_PING && pingAttempts.incrementAndGet() == 1) {
                    AbelRpcResponse.error(request.requestId, AbelTunnelErrors.STREAM_RESET, "reset")
                } else {
                    if (request.toolId == AbelTunnelProtocol.TOOL_PING) {
                        fixture.now.addAndGet(23L)
                    }
                    defaultResponse(request)
                }
            }
            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastProbe != null }
            val probe = state.lastProbe ?: error("missing probe result")
            assertTrue(probe.healthy)
            assertTrue(probe.doctorOk)
            assertEquals(23L, probe.latencyMs)
            assertEquals("0.1.0", probe.hostVersion)
            assertEquals(2, pingAttempts.get())
            assertEquals(3, fixture.transport.connectEndpoints.size)
            assertEquals(AbelTunnelEndpoint(TEST_HOST_ID, "127.0.0.1:4000"), fixture.transport.connectEndpoints.last())
            assertEquals(0, fixture.transport.closeCalls.get())
            assertEquals(
                listOf(AbelTunnelProtocol.TOOL_PING, AbelTunnelProtocol.TOOL_PING, AbelTunnelProtocol.TOOL_DOCTOR),
                fixture.transport.callRequests.map { it.toolId },
            )
            assertEquals(listOf(400L), fixture.delays.toList())
            assertTrue(state.lastStatusMessage.contains("连通正常"))
            assertTrue(state.lastStatusMessage.contains("23 ms"))
            assertNull(state.lastErrorMessage)
            assertNoForbiddenTerms(state.lastStatusMessage)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `probe maps unauthorized and unlinked failures without retry`() {
        listOf(
            AbelTunnelErrors.PEER_UNAUTHORIZED to "授权",
            AbelTunnelErrors.BACKEND_NOT_LINKED to "组件",
        ).forEach { (code, expectedText) ->
            val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
            try {
                val pingAttempts = AtomicInteger(0)
                fixture.transport.onCall = { request ->
                    if (request.toolId == AbelTunnelProtocol.TOOL_PING) {
                        pingAttempts.incrementAndGet()
                        AbelRpcResponse.error(request.requestId, code, "raw transport detail")
                    } else {
                        defaultResponse(request)
                    }
                }
                val state = awaitStateAfter(
                    fixture.controller,
                    { fixture.controller.probeActiveHost() },
                ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
                assertEquals(1, pingAttempts.get(), code)
                assertEquals(1, fixture.transport.callRequests.size, code)
                assertTrue(fixture.delays.isEmpty(), code)
                val message = state.lastErrorMessage.orEmpty()
                assertEquals(AbelTunnelErrorPolicy.friendlyMessage(code), message)
                assertTrue(message.contains(expectedText), message)
                assertFalse(message.contains("raw transport detail"))
                assertNoForbiddenTerms(message)
            } finally {
                fixture.close()
            }
        }
    }

    @Test
    fun `probe diagnostic sink deduplicates repeated failures within 60 seconds`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            fixture.transport.onCall = { request ->
                AbelRpcResponse.error(request.requestId, AbelTunnelErrors.PEER_UNAUTHORIZED, "denied")
            }
            repeat(2) {
                val state = awaitStateAfter(
                    fixture.controller,
                    { fixture.controller.probeActiveHost() },
                ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
                assertEquals(
                    AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.PEER_UNAUTHORIZED),
                    state.lastErrorMessage,
                )
            }
            assertEquals(1, fixture.diagnostics.size)
            assertTrue(fixture.diagnostics.single().contains(AbelTunnelErrors.PEER_UNAUTHORIZED))
            fixture.now.addAndGet(60_001L)
            awaitStateAfter(
                fixture.controller,
                { fixture.controller.probeActiveHost() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertEquals(2, fixture.diagnostics.size)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `revoke single and all are idempotent and refresh summary back to unpaired`() {
        val fixture = TunnelFixture(
            preloadHosts = { store ->
                seedHost(store)
                store.recordPairedHost(
                    hostNodeId = TEST_HOST_ID_2,
                    displayLabel = "客厅电脑",
                    fingerprint = "2b3c4d5e",
                    pairedAtEpochMs = TEST_NOW_MS + 1L,
                    capabilities = hostCapabilities(),
                )
            },
        )
        try {
            val initial = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 2 && it.lastStatusMessage.startsWith("已配对 2 台") }
            assertEquals("已配对 2 台 · 书房主机 等", AbelWorkTunnelCopy.entrySummary(initial.pairedHosts, false))

            val afterSingle = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeHost(TEST_HOST_ID) },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertFalse(afterSingle.pairedHosts.any { it.hostNodeId == TEST_HOST_ID })
            assertTrue(afterSingle.pairedHosts.any { it.hostNodeId == TEST_HOST_ID_2 })
            assertEquals("已配对 1 台 · 客厅电脑", AbelWorkTunnelCopy.entrySummary(afterSingle.pairedHosts, false))
            assertTrue(afterSingle.lastStatusMessage.contains("已解除配对"))

            val repeatedSingle = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeHost(TEST_HOST_ID) },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE }
            assertEquals(1, repeatedSingle.pairedHosts.size)
            assertFalse(repeatedSingle.pairedHosts.any { it.hostNodeId == TEST_HOST_ID })

            val afterAll = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeAll() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.isEmpty() }
            assertNull(afterAll.activeHost)
            assertEquals("未配对电脑", AbelWorkTunnelCopy.entrySummary(afterAll.pairedHosts, false))
            assertEquals("已解除全部配对", afterAll.lastStatusMessage)

            val repeatedAll = awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeAll() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE }
            assertTrue(repeatedAll.pairedHosts.isEmpty())
            assertNull(repeatedAll.activeHost)
            assertEquals("未配对电脑", repeatedAll.lastStatusMessage)
            assertFalse(fixture.store.listAuthorized().any { !it.revoked })
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `estop cold start auto connects latest authorized host refreshes jobs and propagates control results`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            val jobListRefreshed = CountDownLatch(1)
            fixture.transport.onCall = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_JOB_LIST) {
                    jobListRefreshed.countDown()
                }
                defaultResponse(request)
            }
            fixture.transport.onEstop = { AbelControlResult.estopTriggered(3) }

            assertTrue(fixture.transport.connectEndpoints.isEmpty())
            val stopped = awaitStateAfter(
                fixture.controller,
                { fixture.controller.sendEstop() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastEstop?.ok == true }
            assertTrue(fixture.transport.connectEndpoints.isNotEmpty())
            assertEquals(1, fixture.transport.estopCalls.get())
            assertEquals(3, stopped.lastEstop?.cancelledCount)
            assertTrue(stopped.lastStatusMessage.contains("已触发急停"))
            assertTrue(stopped.lastStatusMessage.contains("3"))
            assertNull(stopped.lastErrorMessage)
            assertTrue(jobListRefreshed.await(5, TimeUnit.SECONDS), "estop should trigger job refresh")
            assertTrue(fixture.transport.callRequests.any { it.toolId == AbelTunnelProtocol.TOOL_JOB_LIST })

            val refreshed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastEstop?.ok == true }
            assertEquals(3, refreshed.lastEstop?.cancelledCount)

            fixture.transport.onEstop = {
                AbelControlResult.error(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, "network detail")
            }
            val failed = awaitStateAfter(
                fixture.controller,
                { fixture.controller.sendEstop() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastEstop?.ok == false && it.lastErrorMessage != null }
            assertEquals(2, fixture.transport.estopCalls.get())
            assertEquals(
                AbelTunnelErrorPolicy.friendlyMessage(AbelTunnelErrors.TRANSPORT_UNAVAILABLE),
                failed.lastErrorMessage,
            )
            assertEquals(AbelTunnelErrors.TRANSPORT_UNAVAILABLE, failed.lastEstop?.errorCode)
            assertNoForbiddenTerms(failed.lastErrorMessage.orEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `estop without any paired host reports unavailable`() {
        val fixture = TunnelFixture()
        try {
            val unavailable = awaitStateAfter(
                fixture.controller,
                { fixture.controller.sendEstop() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.lastErrorMessage != null }
            assertTrue(unavailable.lastErrorMessage.orEmpty().contains("先完成配对并连接"))
            assertEquals(0, fixture.transport.estopCalls.get())
            assertFalse(unavailable.lastEstop?.ok == true)
            assertTrue(fixture.transport.connectEndpoints.isEmpty())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `operations reject reentrant calls and close is idempotent`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            awaitStateAfter(
                fixture.controller,
                { fixture.controller.refresh() },
            ) { it.pairedHosts.size == 1 && it.nativeBackendReady }

            val callStarted = CountDownLatch(1)
            val releaseCall = CountDownLatch(1)
            val completed = CountDownLatch(1)
            val finalState = AtomicReference<AbelWorkTunnelUiState>()
            val waiter: (AbelWorkTunnelUiState) -> Unit = { state ->
                if (state.busyAction == AbelWorkTunnelBusyAction.IDLE && state.lastProbe != null) {
                    finalState.set(state)
                    completed.countDown()
                }
            }
            fixture.controller.addListener(waiter)
            fixture.transport.onCall = { request ->
                if (request.toolId == AbelTunnelProtocol.TOOL_PING) {
                    callStarted.countDown()
                    assertTrue(releaseCall.await(5, TimeUnit.SECONDS))
                }
                defaultResponse(request)
            }
            assertTrue(fixture.controller.probeActiveHost())
            assertTrue(callStarted.await(5, TimeUnit.SECONDS))
            val callsDuringProbe = fixture.transport.callRequests.size
            assertFalse(fixture.controller.probeActiveHost())
            assertFalse(fixture.controller.pairWithTicketJson(ticketJson(), "并发设备"))
            assertFalse(fixture.controller.revokeAll())
            assertEquals(callsDuringProbe, fixture.transport.callRequests.size)
            assertEquals(0, fixture.transport.pairRequests.size)
            releaseCall.countDown()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            fixture.controller.removeListener(waiter)
            assertEquals(TEST_HOST_ID, finalState.get()?.lastProbe?.hostNodeId)

            fixture.controller.close()
            fixture.controller.close()
            assertEquals(1, fixture.transport.closeCalls.get())
            assertFalse(fixture.controller.refresh())
            assertFalse(fixture.controller.probeActiveHost())
            assertFalse(fixture.controller.pairWithTicketJson(ticketJson(), "关闭后"))
            assertEquals(1, fixture.transport.closeCalls.get())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `forApp isolates corrupted pending store and keeps rebuilt disk store writable`() {
        val root = Files.createTempDirectory("abel-work-tunnel-forapp-").toFile()
        val stateDir = File(root, "abel-tunnel").apply { mkdirs() }
        val pendingFile = File(stateDir, PendingHostJobStartStore.FILE_NAME)
        pendingFile.writeText(
            """{"schema":"${PendingHostJobStartStore.SCHEMA}","pending":[{"client_job_key":"key-bad","host_node_id":"$TEST_HOST_ID","label":"坏记录","submitted_at_ms":100,"preview_token":"secret","argv":["id"]}]}""",
            Charsets.UTF_8,
        )
        val controller = AbelWorkTunnelController.forApp(
            allocateFilesDirContext(root),
            developerMode = { false },
        )
        try {
            assertFalse(pendingFile.exists())
            val quarantined = stateDir.listFiles()
                ?.filter { it.name.startsWith("${PendingHostJobStartStore.FILE_NAME}.corrupt-") }
                .orEmpty()
            assertEquals(1, quarantined.size)
            assertTrue(controller.hostJobUiController.state.pendingStarts.isEmpty())
            assertTrue(
                controller.state.lastStatusMessage.contains("待恢复任务记录异常，已自动隔离且未恢复任何任务。"),
            )
            assertNoForbiddenTerms(controller.state.lastStatusMessage)

            val pendingField = AbelWorkTunnelController::class.java
                .getDeclaredField("resolvedPendingJobStore")
            pendingField.isAccessible = true
            val pendingStore = pendingField.get(controller) as PendingHostJobStartStore
            val pending = PendingHostJobStart(
                clientJobKey = "key-rebuilt",
                hostNodeId = TEST_HOST_ID,
                label = "重建任务",
                submittedAtMs = TEST_NOW_MS,
            )
            pendingStore.save(pending)
            assertTrue(pendingFile.exists())
            val reloaded = PendingHostJobStartStore.inDirectory(stateDir)
            assertEquals(pending, reloaded.findByHost(TEST_HOST_ID))
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun `forApp pending store notice survives passive refresh until dismissed`() {
        val root = Files.createTempDirectory("abel-work-tunnel-p2-notice-").toFile()
        val stateDir = File(root, "abel-tunnel").apply { mkdirs() }
        val pendingFile = File(stateDir, PendingHostJobStartStore.FILE_NAME)
        pendingFile.writeText(
            """{"schema":"${PendingHostJobStartStore.SCHEMA}","pending":[{"client_job_key":"key-bad","host_node_id":"$TEST_HOST_ID","label":"坏记录","submitted_at_ms":100,"preview_token":"secret","argv":["id"]}]}""",
            Charsets.UTF_8,
        )
        val controller = AbelWorkTunnelController.forApp(
            allocateFilesDirContext(root),
            developerMode = { false },
        )
        val notice = "待恢复任务记录异常，已自动隔离且未恢复任何任务。"
        try {
            assertTrue(controller.state.lastStatusMessage.contains(notice))
            assertTrue(controller.state.hasPendingStoreNotice)
            val expected = "$notice 未配对电脑"
            val firstRefresh = awaitStateAfter(
                controller,
                { controller.refresh() },
            ) { it.lastStatusMessage.contains(notice) }
            assertEquals(expected, firstRefresh.lastStatusMessage)
            assertTrue(firstRefresh.hasPendingStoreNotice)
            val secondRefresh = awaitStateAfter(
                controller,
                { controller.refresh() },
            ) { it.lastStatusMessage.contains(notice) }
            assertEquals(expected, secondRefresh.lastStatusMessage)
            assertTrue(secondRefresh.hasPendingStoreNotice)

            val dismissed = awaitStateAfter(
                controller,
                { controller.dismissPendingStoreNotice() },
            ) { it.lastStatusMessage == "未配对电脑" }
            assertFalse(dismissed.lastStatusMessage.contains(notice))
            assertFalse(dismissed.hasPendingStoreNotice)
            val afterDismissRefresh = awaitStateAfter(
                controller,
                { controller.refresh() },
            ) { it.lastStatusMessage == "未配对电脑" }
            assertFalse(afterDismissRefresh.lastStatusMessage.contains(notice))
            assertFalse(afterDismissRefresh.hasPendingStoreNotice)
            assertNoForbiddenTerms(dismissed.lastStatusMessage)
        } finally {
            controller.close()
            root.deleteRecursively()
        }
    }

    @Test
    fun `non developer copy never exposes internal transport terms`() {
        val host = PairedHostRecord(
            hostNodeId = TEST_HOST_ID,
            displayLabel = "书房主机",
            fingerprint = TEST_FINGERPRINT,
            pairedAtEpochMs = TEST_NOW_MS,
            capabilities = hostCapabilities(),
        )
        val healthyProbe = AbelWorkTunnelProbeResult(
            hostNodeId = TEST_HOST_ID,
            healthy = true,
            latencyMs = 12L,
            hostVersion = "0.1.0",
            hostOs = "linux",
            hostArch = "x86_64",
            doctorOk = true,
            message = "",
        )
        val unhealthyProbe = healthyProbe.copy(
            healthy = false,
            doctorOk = false,
            errorCode = AbelTunnelErrors.DOCTOR_FAILED,
        )
        val texts = buildList {
            add(AbelWorkTunnelCopy.ENTRY_TITLE)
            add(AbelWorkTunnelCopy.DIALOG_TITLE)
            add(AbelWorkTunnelCopy.PAIRED_SECTION_TITLE)
            add(AbelWorkTunnelCopy.PAIRING_SECTION_TITLE)
            add(AbelWorkTunnelCopy.TICKET_LABEL)
            add(AbelWorkTunnelCopy.TICKET_HINT)
            add(AbelWorkTunnelCopy.DEVICE_LABEL)
            add(AbelWorkTunnelCopy.PAIR_ACTION)
            add(AbelWorkTunnelCopy.SCAN_ACTION)
            add(AbelWorkTunnelCopy.SCAN_GUIDE)
            add(AbelWorkTunnelCopy.SCAN_CANCEL_ACTION)
            add(AbelWorkTunnelCopy.SCAN_RETURN_ACTION)
            add(AbelWorkTunnelCopy.SCAN_PERMISSION_MESSAGE)
            add(AbelWorkTunnelCopy.SCAN_CAMERA_UNAVAILABLE_MESSAGE)
            add(AbelWorkTunnelCopy.SCAN_INVALID_MESSAGE)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_TITLE)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_HOST_PREFIX)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_FINGERPRINT_PREFIX)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_FINGERPRINT_HINT)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_POSITIVE)
            add(AbelWorkTunnelCopy.SCAN_CONFIRM_CANCEL)
            add(AbelWorkTunnelCopy.SCAN_UNKNOWN_HOST)
            add(AbelWorkTunnelCopy.ESTOP_ACTION)
            add(AbelWorkTunnelCopy.ESTOP_CONFIRM_TITLE)
            add(AbelWorkTunnelCopy.ESTOP_CONFIRM_MESSAGE)
            add(AbelWorkTunnelCopy.ESTOP_CONFIRM_POSITIVE)
            add(AbelWorkTunnelCopy.ESTOP_CONFIRM_CANCEL)
            add(AbelWorkTunnelCopy.PENDING_NOTICE_DISMISS_ACTION)
            add(AbelWorkTunnelCopy.PROBE_ACTION)
            add(AbelWorkTunnelCopy.REVOKE_ACTION)
            add(AbelWorkTunnelCopy.CLOSE_ACTION)
            add(AbelWorkTunnelCopy.PAIRING_GUIDE)
            add(AbelWorkTunnelCopy.EMPTY_HOST_HINT)
            add(AbelWorkTunnelCopy.entrySummary(emptyList(), false))
            add(AbelWorkTunnelCopy.entrySummary(listOf(host), false))
            add(AbelWorkTunnelCopy.dialogHeadline(listOf(host), false))
            add(AbelWorkTunnelCopy.hostTitle(host))
            add(AbelWorkTunnelCopy.hostCapabilitySummary(host, false))
            add(AbelWorkTunnelCopy.pairSuccessMessage(host, false))
            add(AbelWorkTunnelCopy.probeSummary(healthyProbe, false))
            add(AbelWorkTunnelCopy.probeSummary(unhealthyProbe, false))
            add(AbelWorkTunnelCopy.estopSuccessMessage(0))
            add(AbelWorkTunnelCopy.estopSuccessMessage(2))
            add(AbelWorkTunnelCopy.estopUnavailableMessage())
            add(AbelWorkTunnelCopy.nativeBackendNotice(true))
            add(AbelWorkTunnelCopy.nativeBackendNotice(false))
            AbelWorkTunnelBusyAction.entries.forEach { add(AbelWorkTunnelCopy.busyMessage(it)) }
            (AbelTunnelErrors.ALL_ERROR_CODES + AbelTunnelErrors.DOCTOR_FAILED + listOf("UNKNOWN_CUSTOM", null))
                .forEach { add(AbelWorkTunnelCopy.errorMessage(it, false)) }
        }
        texts.forEach { copy ->
            assertNoForbiddenTerms(copy)
            assertFalse(copy.contains(TEST_PAIR_TOKEN))
        }
        assertEquals("未配对电脑", AbelWorkTunnelCopy.entrySummary(emptyList(), false))
        assertEquals("已配对 1 台 · 书房主机", AbelWorkTunnelCopy.entrySummary(listOf(host), false))
        val developerSummary = AbelWorkTunnelCopy.entrySummary(listOf(host), true)
        assertTrue(developerSummary.contains(TEST_HOST_ID.take(8)))
        val developerHost = AbelWorkTunnelCopy.hostCapabilitySummary(host, true)
        assertTrue(developerHost.contains(TEST_HOST_ID.take(8)))
        assertTrue(developerHost.contains(TEST_FINGERPRINT))
        val developerError = AbelWorkTunnelCopy.errorMessage(AbelTunnelErrors.PEER_UNAUTHORIZED, true)
        assertTrue(developerError.contains(AbelTunnelErrors.PEER_UNAUTHORIZED))
        assertNoForbiddenTerms(AbelWorkTunnelCopy.probeSummary(healthyProbe, false))
    }

    @Test
    fun `first pair installs capability bridge without waiting for activity resume`() {
        val fixture = TunnelFixture()
        try {
            assertEquals(fixture.controller.chatHostJobCoordinator, AbelHostCapabilityBridge.current())
            assertNull(AbelHostCapabilityBridge.current()?.activeHostId())

            val state = awaitStateAfter(
                fixture.controller,
                { fixture.controller.pairWithTicketJson(ticketJson(), "首次配对手机") },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.size == 1 }
            assertEquals(TEST_HOST_ID, state.activeHost?.hostNodeId)

            val provider = AbelHostCapabilityBridge.current()
            assertNotNull(provider)
            assertEquals(fixture.controller.chatHostJobCoordinator, provider)
            assertEquals(TEST_HOST_ID, provider?.activeHostId())
            val inspection = provider?.inspectPairedHost()
            assertNotNull(inspection)
            assertEquals(TEST_HOST_ID, inspection?.hostNodeId)
            assertEquals("我的电脑", inspection?.hostLabel)
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `closing controller uninstalls capability bridge`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            assertEquals(fixture.controller.chatHostJobCoordinator, AbelHostCapabilityBridge.current())
            assertEquals(TEST_HOST_ID, AbelHostCapabilityBridge.current()?.activeHostId())

            fixture.controller.close()

            assertNull(AbelHostCapabilityBridge.current())
        } finally {
            fixture.close()
        }
    }

    @Test
    fun `revoking all hosts clears bridge active host and inspection`() {
        val fixture = TunnelFixture(preloadHosts = { store -> seedHost(store) })
        try {
            val provider = AbelHostCapabilityBridge.current()
            assertNotNull(provider)
            assertEquals(TEST_HOST_ID, provider?.activeHostId())
            assertNotNull(provider?.inspectPairedHost())

            awaitStateAfter(
                fixture.controller,
                { fixture.controller.revokeAll() },
            ) { it.busyAction == AbelWorkTunnelBusyAction.IDLE && it.pairedHosts.isEmpty() }

            val afterRevoke = AbelHostCapabilityBridge.current()
            assertNotNull(afterRevoke)
            assertNull(afterRevoke?.activeHostId())
            assertNull(afterRevoke?.inspectPairedHost())
        } finally {
            fixture.close()
        }
    }

    private fun seedHost(store: PairedHostStore) {
        store.recordPairedHost(
            hostNodeId = TEST_HOST_ID,
            displayLabel = "书房主机",
            fingerprint = TEST_FINGERPRINT,
            pairedAtEpochMs = TEST_NOW_MS,
            capabilities = hostCapabilities(),
        )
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

    private fun assertNoForbiddenTerms(text: String) {
        FORBIDDEN_TERMS.forEach { term ->
            assertFalse(text.contains(term, ignoreCase = true), "leaked $term in: $text")
        }
    }

    private fun ticketJson(
        hostNodeId: String = TEST_HOST_ID,
        pairToken: String = TEST_PAIR_TOKEN,
        fingerprint: String = TEST_FINGERPRINT,
        expiresAtMs: Long = TEST_NOW_MS + 120_000L,
        ttlSecs: Long = 120L,
        hostLabel: String? = null,
    ): String {
        val fields = linkedMapOf<String, Any?>(
            "schema" to AbelTunnelProtocol.PAIRING_SCHEMA,
            "host_node_id" to hostNodeId,
            "addr" to "127.0.0.1:4000",
            "pair_token" to pairToken,
            "fingerprint" to fingerprint,
            "expires_at" to Instant.ofEpochMilli(expiresAtMs).toString(),
            "ttl_secs" to ttlSecs,
        )
        if (hostLabel != null) fields["host_label"] = hostLabel
        return StrictJsonCodec.encode(fields)
    }

    private class TunnelFixture(
        initialDeveloperMode: Boolean = false,
        preloadHosts: (PairedHostStore) -> Unit = {},
    ) : AutoCloseable {
        val root: File = Files.createTempDirectory("abel-work-tunnel-controller-").toFile()
        val stateDir: File = File(root, "abel-tunnel").apply { mkdirs() }
        val now = AtomicLong(TEST_NOW_MS)
        val developerModeFlag = AtomicBoolean(initialDeveloperMode)
        val store: PairedHostStore = PairedHostStore.inDirectory(stateDir).also(preloadHosts)
        val transport = FakeTunnelTransport()
        val delays = CopyOnWriteArrayList<Long>()
        val diagnostics = CopyOnWriteArrayList<String>()
        val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "abel-work-tunnel-test").apply { isDaemon = true }
        }
        val controller: AbelWorkTunnelController = AbelWorkTunnelController(
            pairedHostStore = store,
            transport = transport,
            nowMs = { now.get() },
            delayMs = { delays += it },
            developerMode = { developerModeFlag.get() },
            executor = executor,
            dispatch = { block -> block() },
            nativeBackendProbe = { true },
            deviceLabelDefault = "Abel Android",
            diagnosticSink = { diagnostics += it },
        )

        override fun close() {
            controller.close()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    private class TestFilesDirContext : ContextWrapper(null) {
        override fun getFilesDir(): File = testFilesDir ?: File(".")

        companion object {
            @Volatile
            var testFilesDir: File? = null
        }
    }

    private fun allocateFilesDirContext(filesDir: File): Context {
        TestFilesDirContext.testFilesDir = filesDir
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val field = unsafeClass.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null)
        val allocator = unsafeClass.getMethod("allocateInstance", Class::class.java)
        return allocator.invoke(unsafe, TestFilesDirContext::class.java) as Context
    }

    private class FakeTunnelTransport : AbelTunnelTransport {
        val connectEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
        val pairRequests = CopyOnWriteArrayList<AbelPairRequest>()
        val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()
        val estopCalls = AtomicInteger(0)
        val closeCalls = AtomicInteger(0)

        @Volatile
        var onConnect: (AbelTunnelEndpoint) -> Unit = {}

        @Volatile
        var onPair: (AbelPairRequest) -> AbelPairingResult = {
            AbelPairingResult.success(TEST_HOST_ID, TEST_CLIENT_ID, hostCapabilities())
        }

        @Volatile
        var onCall: (AbelRpcRequest) -> AbelRpcResponse = { request -> defaultResponse(request) }

        @Volatile
        var onEstop: () -> AbelControlResult = { AbelControlResult.estopTriggered(2) }

        override fun connect(endpoint: AbelTunnelEndpoint) {
            connectEndpoints += endpoint
            onConnect(endpoint)
        }

        override fun pair(request: AbelPairRequest): AbelPairingResult {
            pairRequests += request
            return onPair(request)
        }

        override fun call(request: AbelRpcRequest): AbelRpcResponse {
            callRequests += request
            return onCall(request)
        }

        override fun cancel(requestId: String): AbelControlResult = AbelControlResult.cancelled(requestId, 0)

        override fun estop(): AbelControlResult {
            estopCalls.incrementAndGet()
            return onEstop()
        }

        override fun close() {
            closeCalls.incrementAndGet()
        }
    }
}

private fun hostCapabilities(): HostCapabilities = HostCapabilities(
    version = "0.1.0",
    os = "linux",
    arch = "x86_64",
    supportedTiers = listOf("read_only", "dry_run", "gated"),
)

private fun defaultResponse(request: AbelRpcRequest): AbelRpcResponse = when (request.toolId) {
    AbelTunnelProtocol.TOOL_PING -> AbelRpcResponse.ok(
        requestId = request.requestId,
        payload = linkedMapOf<String, Any?>(
            "pong" to true,
            "version" to "0.1.0",
            "os" to "linux",
            "arch" to "x86_64",
        ),
    )
    AbelTunnelProtocol.TOOL_DOCTOR -> AbelRpcResponse.ok(
        requestId = request.requestId,
        payload = linkedMapOf<String, Any?>(
            "ok" to true,
            "version" to "0.1.0",
            "os" to "linux",
            "arch" to "x86_64",
        ),
    )
    AbelTunnelProtocol.TOOL_JOB_LIST -> AbelRpcResponse.ok(
        requestId = request.requestId,
        payload = linkedMapOf<String, Any?>("jobs" to emptyList<Any>()),
    )
    AbelTunnelProtocol.TOOL_HOST_MANIFEST -> AbelRpcResponse.ok(
        requestId = request.requestId,
        payload = linkedMapOf<String, Any?>(
            "schema" to "abel-hostd.manifest.v1",
            "schema_version" to 1,
            "hostd_version" to "0.1.0",
            "host_label" to "我的电脑",
            "os" to "linux",
            "arch" to "x86_64",
            "tools" to linkedMapOf("git" to true),
        ),
    )
    else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.TOOL_NOT_FOUND)
}
