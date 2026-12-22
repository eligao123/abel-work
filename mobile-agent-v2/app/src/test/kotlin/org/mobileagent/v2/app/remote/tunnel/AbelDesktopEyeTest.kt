package org.mobileagent.v2.app.remote.tunnel

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private val B3_TEST_HOST: String = "d".repeat(64)
private const val B3_TEST_FINGERPRINT = "3c4d5e6f"
private const val B3_TEST_NOW = 1_800_000_200_000L

private val B3_PNG_BYTES: ByteArray = Base64.getDecoder().decode(
    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl2nJ8AAAAASUVORK5CYII=",
)

private class B3FakeTransport(
    @Volatile var responder: (AbelRpcRequest) -> AbelRpcResponse,
) : AbelTunnelTransport {
    val connectedEndpoints = CopyOnWriteArrayList<AbelTunnelEndpoint>()
    val callRequests = CopyOnWriteArrayList<AbelRpcRequest>()

    override fun connect(endpoint: AbelTunnelEndpoint) {
        connectedEndpoints += endpoint
    }

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair request")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        callRequests += request
        return responder(request)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

    override fun estop(): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected estop")

    override fun close() = Unit
}

private class B3TestEnv : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-desktop-eye-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-desktop-eye-test").apply { isDaemon = true }
    }
    private val closeables = mutableListOf<AutoCloseable>()

    init {
        pairedStore.recordPairedHost(
            hostNodeId = B3_TEST_HOST,
            displayLabel = "桌面测试主机",
            fingerprint = B3_TEST_FINGERPRINT,
            pairedAtEpochMs = B3_TEST_NOW,
            capabilities = HostCapabilities(
                version = "0.1.0-e1",
                os = "linux",
                arch = "x86_64",
                supportedTiers = AbelTunnelProtocol.SUPPORTED_TIERS.toList(),
            ),
        )
    }

    fun newClient(transport: AbelTunnelTransport): AbelTunnelClient {
        val client = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { B3_TEST_NOW },
            delayMs = { },
            developerMode = { false },
        )
        closeables += client
        client.connectPairedHost(B3_TEST_HOST)
        return client
    }

    fun newExtensionClient(client: AbelTunnelClient): AbelHostExtensionClient =
        AbelHostExtensionClient(
            tunnelClient = client,
            nowMs = { B3_TEST_NOW },
            requestIdPrefix = "b3-ext",
        )

    fun track(closeable: AutoCloseable) {
        closeables += closeable
    }

    override fun close() {
        closeables.reversed().forEach { closeable -> runCatching { closeable.close() } }
        executor.shutdownNow()
        dir.deleteRecursively()
    }
}

private fun b3Sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte ->
        (byte.toInt() and 0xFF).toString(16).padStart(2, '0')
    }

private fun b3SummaryOutput(sensitive: Boolean = false): Map<String, Any?> = linkedMapOf(
    "status" to "ok",
    "mode" to "summary",
    "backend" to "x11",
    "active_window" to linkedMapOf(
        "app_name" to "Terminal",
        "app_class" to "org.gnome.Terminal",
        "title" to if (sensitive) ABEL_DESKTOP_EYE_REDACTED_TITLE else "user@host: ~",
        "sensitive" to sensitive,
        "capture_allowed" to !sensitive,
        "redacted_reason" to if (sensitive) "banking_window" else null,
    ),
    "window_count" to 3,
    "sensitive_window_count" to if (sensitive) 1 else 0,
)

private fun b3CaptureOutput(
    bytes: ByteArray = B3_PNG_BYTES,
    sha256: String = b3Sha256Hex(bytes),
    mimeType: String = "image/png",
    byteLen: Int = bytes.size,
): Map<String, Any?> = linkedMapOf(
    "status" to "ok",
    "mode" to "capture",
    "backend" to "x11",
    "mime_type" to mimeType,
    "width" to 1,
    "height" to 1,
    "byte_len" to byteLen,
    "sha256" to sha256,
    "image_base64" to Base64.getEncoder().encodeToString(bytes),
    "window" to linkedMapOf("title" to "Terminal - 单窗截图"),
)

private fun b3DeniedOutput(): Map<String, Any?> = linkedMapOf(
    "status" to "denied",
    "mode" to "capture",
    "error_code" to AbelExtensionErrors.SENSITIVE_WINDOW_DENIED,
    "denied_reason" to "banking_window",
    "window" to linkedMapOf(
        "app_name" to "Bank",
        "title" to ABEL_DESKTOP_EYE_REDACTED_TITLE,
    ),
)

private fun b3PreviewPayload(token: String = "preview-token-b3"): Map<String, Any?> = linkedMapOf(
    "preview_token" to token,
    "action" to AbelTunnelProtocol.TOOL_EXT_INVOKE,
    "args_sha256" to "e".repeat(64),
    "expires_at_ms" to B3_TEST_NOW + 120_000L,
)

private fun b3InvokePayload(output: Map<String, Any?>): Map<String, Any?> = linkedMapOf(
    "ok" to true,
    "ext_id" to AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
    "version" to "0.1.0",
    "output" to output,
    "stderr_truncated" to false,
    "exit_code" to 0,
)

private fun awaitEyeState(
    controller: AbelDesktopEyeController,
    description: String,
    predicate: (DesktopEyeUiState) -> Boolean,
): DesktopEyeUiState {
    controller.state.takeIf(predicate)?.let { return it }
    val latch = CountDownLatch(1)
    val match = AtomicReference<DesktopEyeUiState?>()
    val listener: (DesktopEyeUiState) -> Unit = { state ->
        if (predicate(state)) {
            match.set(state)
            latch.countDown()
        }
    }
    controller.addListener(listener)
    try {
        controller.state.takeIf(predicate)?.let { return it }
        assertTrue(
            latch.await(5, TimeUnit.SECONDS),
            "timed out waiting for $description; state=${controller.state}",
        )
        return match.get() ?: controller.state
    } finally {
        controller.removeListener(listener)
    }
}

class AbelDesktopEyeTest {
    @Test
    fun b3T1ManifestExtensionsParseAndLegacyManifestStaysCompatible() {
        val modern = AbelHostManifestSnapshot.parse(
            """
            {
              "schema": "abel-host-manifest.v1",
              "schema_version": 1,
              "hostd_version": "0.1.0-e1",
              "host_label": "书房主机",
              "os": "linux",
              "arch": "x86_64",
              "extensions": [
                {
                  "ext_id": "desktop-eye",
                  "version": "0.1.0",
                  "effect_tier": "gated",
                  "timeout_ms": 5000,
                  "package_sha256_prefix": "abc123",
                  "description": "只读桌面观测扩展",
                  "capabilities": ["desktop_read"]
                }
              ]
            }
            """.trimIndent(),
        )
        assertTrue(supportsDesktopEye(modern))
        assertEquals(1, modern.extensions.size)
        val ext = modern.extensions.single()
        assertEquals("desktop-eye", ext.extId)
        assertEquals("0.1.0", ext.version)
        assertEquals("gated", ext.effectTier)
        assertEquals(listOf("desktop_read"), ext.capabilities)
        assertEquals("只读桌面观测扩展", ext.description)

        val hostActiveVersion = AbelHostManifestSnapshot.parse(
            """
            {
              "schema": "abel-host-manifest.v1",
              "os": "linux",
              "arch": "x86_64",
              "extensions": [
                {
                  "ext_id": "desktop-eye",
                  "active_version": "0.2.0",
                  "effect_tier": "gated",
                  "capabilities": ["desktop_read"]
                }
              ]
            }
            """.trimIndent(),
        )
        assertTrue(supportsDesktopEye(hostActiveVersion))
        assertEquals("0.2.0", hostActiveVersion.extensions.single().version)

        val legacy = AbelHostManifestSnapshot.parse(
            """
            {
              "schema": "abel-host-manifest.v1",
              "os": "linux",
              "arch": "x86_64"
            }
            """.trimIndent(),
        )
        assertTrue(legacy.extensions.isEmpty())
        assertFalse(supportsDesktopEye(legacy))
        assertFalse(supportsDesktopEye(null))
    }

    @Test
    fun b3T2RpcWireFormatAndGatedGuard() {
        val transport = B3FakeTransport { request ->
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_EXT_LIST -> AbelRpcResponse.ok(
                    request.requestId,
                    linkedMapOf(
                        "extensions" to listOf(
                            linkedMapOf(
                                "ext_id" to "desktop-eye",
                                "active_version" to "0.1.0",
                                "effect_tier" to "gated",
                                "package_sha256_prefix" to "abc123",
                                "description" to "只读桌面观测扩展",
                                "capabilities" to listOf("desktop_read"),
                            ),
                        ),
                    ),
                )
                AbelTunnelProtocol.TOOL_EXT_PREVIEW -> AbelRpcResponse.ok(
                    request.requestId,
                    b3PreviewPayload(),
                )
                AbelTunnelProtocol.TOOL_EXT_INVOKE -> AbelRpcResponse.ok(
                    request.requestId,
                    b3InvokePayload(b3SummaryOutput()),
                )
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST)
            }
        }
        val env = B3TestEnv()
        try {
            val client = env.newClient(transport)
            val ext = env.newExtensionClient(client)

            val listed = ext.listExtensions(B3_TEST_HOST)
            assertEquals(1, listed.size)
            assertEquals("desktop-eye", listed.single().extId)
            assertEquals("0.1.0", listed.single().version)
            assertEquals(listOf("desktop_read"), listed.single().capabilities)
            val listRequest = transport.callRequests.single()
            assertEquals(AbelTunnelProtocol.TOOL_EXT_LIST, listRequest.toolId)
            assertEquals(EffectTier.READ_ONLY, listRequest.effectTier)

            val inputSummary = linkedMapOf<String, Any?>("mode" to "summary")
            val preview = ext.previewExtensionInvoke(
                hostNodeId = B3_TEST_HOST,
                extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                input = inputSummary,
            )
            assertEquals("preview-token-b3", preview.previewToken)
            assertEquals(AbelTunnelProtocol.TOOL_EXT_INVOKE, preview.action)
            assertEquals(B3_TEST_NOW + 120_000L, preview.expiresAtMs)
            val previewRequest = transport.callRequests.last()
            assertEquals(AbelTunnelProtocol.TOOL_EXT_PREVIEW, previewRequest.toolId)
            assertEquals(EffectTier.DRY_RUN, previewRequest.effectTier)
            assertEquals(AbelTunnelProtocol.TOOL_EXT_INVOKE, previewRequest.args["action"])
            assertEquals(AbelTunnelProtocol.EXT_ID_DESKTOP_EYE, previewRequest.args["ext_id"])
            assertEquals(inputSummary, previewRequest.args["input"])
            assertNull(previewRequest.previewToken)

            val callsBeforeBlank = transport.callRequests.size
            val inputCapture = linkedMapOf<String, Any?>("mode" to "capture")
            val blankFailure = assertThrows(AbelTunnelException::class.java) {
                ext.invokeExtension(
                    hostNodeId = B3_TEST_HOST,
                    extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                    input = inputCapture,
                    previewToken = "   ",
                    effectTier = EffectTier.GATED,
                )
            }
            assertEquals(AbelTunnelErrors.PREVIEW_TOKEN_REQUIRED, blankFailure.errorCode)
            assertEquals(callsBeforeBlank, transport.callRequests.size)

            val result = ext.invokeExtension(
                hostNodeId = B3_TEST_HOST,
                extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                input = inputCapture,
                previewToken = "preview-token-b3",
                effectTier = EffectTier.GATED,
            )
            assertTrue(result.ok)
            assertEquals(AbelTunnelProtocol.EXT_ID_DESKTOP_EYE, result.extId)
            assertEquals("0.1.0", result.version)
            val invokeRequest = transport.callRequests.last()
            assertEquals(AbelTunnelProtocol.TOOL_EXT_INVOKE, invokeRequest.toolId)
            assertEquals(EffectTier.GATED, invokeRequest.effectTier)
            assertEquals("preview-token-b3", invokeRequest.previewToken)
            assertEquals(setOf("ext_id", "input"), invokeRequest.args.keys)
            assertEquals(AbelTunnelProtocol.EXT_ID_DESKTOP_EYE, invokeRequest.args["ext_id"])
            assertEquals(inputCapture, invokeRequest.args["input"])
        } finally {
            env.close()
        }
    }

    @Test
    fun b3T3FiveStateParsingAndIntegrityFailClosed() {
        val summary = parseDesktopEyeOutput(b3SummaryOutput())
        assertTrue(summary is DesktopEyeObservation.Summary)
        val summaryCast = summary as DesktopEyeObservation.Summary
        assertEquals("x11", summaryCast.backend)
        assertEquals("Terminal", summaryCast.activeWindow.appName)
        assertEquals("user@host: ~", summaryCast.activeWindow.title)
        assertFalse(summaryCast.activeWindow.sensitive)
        assertTrue(summaryCast.activeWindow.captureAllowed)
        assertEquals(3, summaryCast.windowCount)

        val sensitiveSummary = parseDesktopEyeOutput(b3SummaryOutput(sensitive = true))
        assertTrue(sensitiveSummary is DesktopEyeObservation.Summary)
        val sensitiveCast = sensitiveSummary as DesktopEyeObservation.Summary
        assertTrue(sensitiveCast.activeWindow.sensitive)
        assertFalse(sensitiveCast.activeWindow.captureAllowed)
        assertEquals(ABEL_DESKTOP_EYE_REDACTED_TITLE, sensitiveCast.activeWindow.title)
        assertEquals("banking_window", sensitiveCast.activeWindow.redactedReason)

        val capture = parseDesktopEyeOutput(b3CaptureOutput())
        assertTrue(capture is DesktopEyeObservation.Capture)
        val captureCast = capture as DesktopEyeObservation.Capture
        assertEquals(B3_PNG_BYTES.size, captureCast.byteLen)
        assertEquals(b3Sha256Hex(B3_PNG_BYTES), captureCast.sha256)
        assertArrayEquals(B3_PNG_BYTES, captureCast.imageBytes)
        assertEquals("Terminal - 单窗截图", captureCast.windowTitle)

        val tampered = parseDesktopEyeOutput(
            b3CaptureOutput(sha256 = "0".repeat(64)),
        )
        assertTrue(tampered is DesktopEyeObservation.Error)
        assertEquals(AbelExtensionErrors.CAPTURE_INTEGRITY_FAILED, (tampered as DesktopEyeObservation.Error).errorCode)

        val oversizedBytes = ByteArray(ABEL_DESKTOP_EYE_MAX_RAW_IMAGE_BYTES + 1) { 0x5A }
        val oversized = parseDesktopEyeOutput(b3CaptureOutput(bytes = oversizedBytes))
        assertTrue(oversized is DesktopEyeObservation.Error)
        assertEquals(AbelExtensionErrors.CAPTURE_INTEGRITY_FAILED, (oversized as DesktopEyeObservation.Error).errorCode)

        val denied = parseDesktopEyeOutput(b3DeniedOutput())
        assertTrue(denied is DesktopEyeObservation.Denied)
        val deniedCast = denied as DesktopEyeObservation.Denied
        assertEquals(AbelExtensionErrors.SENSITIVE_WINDOW_DENIED, deniedCast.errorCode)
        assertEquals("banking_window", deniedCast.deniedReason)
        assertEquals("Bank", deniedCast.appName)
        assertEquals(ABEL_DESKTOP_EYE_REDACTED_TITLE, deniedCast.redactedTitle)

        val unavailable = parseDesktopEyeOutput(
            linkedMapOf(
                "status" to "unavailable",
                "error_code" to AbelExtensionErrors.DESKTOP_BACKEND_UNAVAILABLE,
                "message" to "未检测到图形会话",
                "detected_session" to "none",
            ),
        )
        assertTrue(unavailable is DesktopEyeObservation.Unavailable)
        val unavailableCast = unavailable as DesktopEyeObservation.Unavailable
        assertEquals(AbelExtensionErrors.DESKTOP_BACKEND_UNAVAILABLE, unavailableCast.errorCode)
        assertEquals("none", unavailableCast.detectedSession)

        val error = parseDesktopEyeOutput(
            linkedMapOf(
                "status" to "error",
                "error_code" to AbelExtensionErrors.CAPTURE_TOO_LARGE,
                "message" to "截图超过 42 KiB",
            ),
        )
        assertTrue(error is DesktopEyeObservation.Error)
        val errorCast = error as DesktopEyeObservation.Error
        assertEquals(AbelExtensionErrors.CAPTURE_TOO_LARGE, errorCast.errorCode)
        assertEquals("截图超过 42 KiB", errorCast.message)

        val malformed = parseDesktopEyeOutput(linkedMapOf("status" to "mystery"))
        assertTrue(malformed is DesktopEyeObservation.Error)
        assertEquals(AbelTunnelErrors.INVALID_REQUEST, (malformed as DesktopEyeObservation.Error).errorCode)

        val transport = B3FakeTransport { request ->
            AbelRpcResponse.error(
                requestId = request.requestId,
                errorCode = AbelExtensionErrors.EXT_INTEGRITY_FAILED,
                message = "package_sha256 mismatch",
            )
        }
        val env = B3TestEnv()
        try {
            val client = env.newClient(transport)
            val ext = env.newExtensionClient(client)
            val failure = assertThrows(AbelTunnelException::class.java) {
                ext.invokeExtension(
                    hostNodeId = B3_TEST_HOST,
                    extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                    input = mapOf("mode" to "capture"),
                    previewToken = "preview-token-b3",
                    effectTier = EffectTier.GATED,
                )
            }
            assertEquals(AbelExtensionErrors.EXT_INTEGRITY_FAILED, failure.errorCode)
            assertEquals(1, transport.callRequests.size)
        } finally {
            env.close()
        }
    }

    @Test
    fun b3T4ControllerApprovalStateMachineAndLateCallbackIsolation() {
        val nextInvokeOutput = AtomicReference<Map<String, Any?>>(b3CaptureOutput())
        val blockNextCall = AtomicBoolean(false)
        val blockCallEntered = AtomicReference<CountDownLatch?>()
        val releaseBlockedCall = AtomicReference<CountDownLatch?>()
        val transport = B3FakeTransport { request ->
            val entered = blockCallEntered.get()
            val release = releaseBlockedCall.get()
            if (blockNextCall.compareAndSet(true, false) && entered != null && release != null) {
                entered.countDown()
                assertTrue(release.await(5, TimeUnit.SECONDS), "blocked call latch timeout")
            }
            when (request.toolId) {
                AbelTunnelProtocol.TOOL_EXT_PREVIEW -> AbelRpcResponse.ok(
                    request.requestId,
                    b3PreviewPayload(),
                )
                AbelTunnelProtocol.TOOL_EXT_INVOKE -> AbelRpcResponse.ok(
                    request.requestId,
                    b3InvokePayload(nextInvokeOutput.get()),
                )
                else -> AbelRpcResponse.error(request.requestId, AbelTunnelErrors.INVALID_REQUEST)
            }
        }
        val env = B3TestEnv()
        try {
            val client = env.newClient(transport)
            val ext = env.newExtensionClient(client)
            val controller = AbelDesktopEyeController(
                extensionClient = ext,
                nowMs = { B3_TEST_NOW },
                executor = env.executor,
                dispatch = { block -> block() },
            )
            env.track(controller)

            assertTrue(controller.requestPreview(B3_TEST_HOST, DesktopEyeMode.CAPTURE))
            val pendingState = awaitEyeState(controller, "capture pending preview") {
                !it.isLoading && it.pendingPreview != null
            }
            val pending = pendingState.pendingPreview!!
            assertEquals(DesktopEyeMode.CAPTURE, pending.mode)
            assertEquals(B3_TEST_HOST, pending.hostNodeId)
            assertEquals("preview-token-b3", pending.previewToken)
            assertEquals(ABEL_DESKTOP_EYE_CAPTURE_RISK_NOTICE, pending.riskNotice)
            assertEquals(1, transport.callRequests.size)
            assertEquals(AbelTunnelProtocol.TOOL_EXT_PREVIEW, transport.callRequests.single().toolId)
            assertNull(controller.state.lastCaptureBytes)

            assertTrue(controller.cancelPendingPreview())
            assertNull(controller.state.pendingPreview)
            assertEquals(1, transport.callRequests.size)

            assertTrue(controller.requestPreview(B3_TEST_HOST, DesktopEyeMode.CAPTURE))
            awaitEyeState(controller, "second capture pending preview") {
                !it.isLoading && it.pendingPreview != null
            }
            assertEquals(2, transport.callRequests.size)
            assertTrue(controller.confirmPendingPreview())
            awaitEyeState(controller, "capture observation delivered") {
                !it.isLoading && it.lastObservation is DesktopEyeObservation.Capture
            }
            assertArrayEquals(B3_PNG_BYTES, controller.state.lastCaptureBytes)
            assertEquals(3, transport.callRequests.size)
            val invokeRequest = transport.callRequests.last()
            assertEquals(AbelTunnelProtocol.TOOL_EXT_INVOKE, invokeRequest.toolId)
            assertEquals(EffectTier.GATED, invokeRequest.effectTier)
            assertEquals("preview-token-b3", invokeRequest.previewToken)
            assertEquals(setOf("ext_id", "input"), invokeRequest.args.keys)

            nextInvokeOutput.set(b3DeniedOutput())
            assertTrue(controller.requestPreview(B3_TEST_HOST, DesktopEyeMode.CAPTURE))
            awaitEyeState(controller, "denied preview pending") {
                !it.isLoading && it.pendingPreview != null
            }
            assertTrue(controller.confirmPendingPreview())
            val deniedState = awaitEyeState(controller, "denied observation delivered") {
                !it.isLoading && it.lastObservation is DesktopEyeObservation.Denied
            }
            assertNull(deniedState.lastCaptureBytes)
            assertEquals(
                AbelExtensionErrors.SENSITIVE_WINDOW_DENIED,
                (deniedState.lastObservation as DesktopEyeObservation.Denied).errorCode,
            )

            nextInvokeOutput.set(b3CaptureOutput())
            assertTrue(controller.requestPreview(B3_TEST_HOST, DesktopEyeMode.CAPTURE))
            awaitEyeState(controller, "blocked preview pending") {
                !it.isLoading && it.pendingPreview != null
            }
            val invokeEntered = CountDownLatch(1)
            val releaseInvoke = CountDownLatch(1)
            blockCallEntered.set(invokeEntered)
            releaseBlockedCall.set(releaseInvoke)
            blockNextCall.set(true)
            assertTrue(controller.confirmPendingPreview())
            assertTrue(invokeEntered.await(5, TimeUnit.SECONDS), "invoke did not enter transport")
            controller.clearAndClose()
            assertEquals(DesktopEyeUiState(), controller.state)
            releaseInvoke.countDown()
            env.executor.submit { }.get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEyeUiState(), controller.state)
            assertNull(controller.state.pendingPreview)
            assertNull(controller.state.lastObservation)
            assertNull(controller.state.lastCaptureBytes)

            val previewEntered = CountDownLatch(1)
            val releasePreview = CountDownLatch(1)
            blockCallEntered.set(previewEntered)
            releaseBlockedCall.set(releasePreview)
            blockNextCall.set(true)
            assertTrue(controller.requestPreview(B3_TEST_HOST, DesktopEyeMode.SUMMARY))
            assertTrue(previewEntered.await(5, TimeUnit.SECONDS), "preview did not enter transport")
            controller.clearAndClose()
            assertEquals(DesktopEyeUiState(), controller.state)
            releasePreview.countDown()
            env.executor.submit { }.get(5, TimeUnit.SECONDS)
            assertEquals(DesktopEyeUiState(), controller.state)
            assertNull(controller.state.pendingPreview)
            assertNull(controller.state.lastObservation)
            assertNull(controller.state.lastCaptureBytes)
            assertNull(controller.state.errorMessage)
        } finally {
            env.close()
        }
    }
}
