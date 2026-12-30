package org.mobileagent.v2.app.remote.tunnel

import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.ops.MarsOpsDiagnosticsUploader
import org.mobileagent.v2.app.ops.MarsOpsOtaClient

private val OPS_TEST_HOST: String = "d".repeat(64)
private const val OPS_TEST_FINGERPRINT = "11223344"
private const val OPS_TEST_NOW = 1_800_000_900_000L

private class FakeOpsTransport(
    @Volatile var responder: (AbelRpcRequest) -> AbelRpcResponse,
) : AbelTunnelTransport {
    val requests = CopyOnWriteArrayList<AbelRpcRequest>()

    override fun connect(endpoint: AbelTunnelEndpoint) = Unit

    override fun pair(request: AbelPairRequest): AbelPairingResult =
        AbelPairingResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected pair")

    override fun call(request: AbelRpcRequest): AbelRpcResponse {
        requests += request
        return responder(request)
    }

    override fun cancel(requestId: String): AbelControlResult =
        AbelControlResult.error(AbelTunnelErrors.INVALID_REQUEST, "unexpected cancel", requestId)

    override fun estop(): AbelControlResult = AbelControlResult.estopTriggered(1)

    override fun close() = Unit
}

private class OpsRpcTestEnv : AutoCloseable {
    val dir: File = Files.createTempDirectory("abel-host-ops-rpc-").toFile()
    val pairedStore: PairedHostStore = PairedHostStore.inDirectory(dir)
    val transport = FakeOpsTransport {
        AbelRpcResponse.error(it.requestId, AbelTunnelErrors.INVALID_REQUEST, "unset responder")
    }
    val tunnelClient: AbelTunnelClient
    val opsClient: AbelHostOpsClient

    init {
        pairedStore.recordPairedHost(
            hostNodeId = OPS_TEST_HOST,
            displayLabel = "运维代理测试主机",
            fingerprint = OPS_TEST_FINGERPRINT,
            pairedAtEpochMs = OPS_TEST_NOW,
            capabilities = HostCapabilities(
                version = "0.1.0-ops",
                os = "linux",
                arch = "x86_64",
                supportedTiers = listOf("read_only", "dry_run", "gated"),
            ),
        )
        tunnelClient = AbelTunnelClient(
            transport = transport,
            pairedHostStore = pairedStore,
            nowMs = { OPS_TEST_NOW },
            delayMs = { },
        )
        opsClient = AbelHostOpsClient(
            tunnelClient = tunnelClient,
            nowMs = { OPS_TEST_NOW },
            requestIdPrefix = "ops-test",
        )
    }

    override fun close() {
        tunnelClient.close()
        dir.deleteRecursively()
    }
}

class AbelHostOpsClientTest {
    @Test
    fun checkHealthReturnsParsedSummary() {
        OpsRpcTestEnv().use { env ->
            env.transport.responder = { req ->
                assertEquals(AbelTunnelProtocol.TOOL_OPS_HEALTH, req.toolId)
                assertEquals(EffectTier.READ_ONLY, req.effectTier)
                AbelRpcResponse.ok(
                    req.requestId,
                    mapOf(
                        "ops_port" to 9100,
                        "healthy" to true,
                        "health" to mapOf(
                            "ok" to true,
                            "service" to "mars-ops",
                            "version" to "1.2.3",
                        ),
                    ),
                )
            }
            val health = env.opsClient.checkHealth(OPS_TEST_HOST)
            assertEquals(9100, health.opsPort)
            assertTrue(health.healthy)
            assertTrue(health.summary.contains("运行正常"))
            assertTrue(health.summary.contains("mars-ops"))
            assertTrue(health.summary.contains("9100"))
        }
    }

    @Test
    fun checkHealthThrowsFriendlyErrorWhenUnavailable() {
        OpsRpcTestEnv().use { env ->
            env.transport.responder = { req ->
                AbelRpcResponse.error(req.requestId, AbelOpsErrors.OPS_UNAVAILABLE, "offline")
            }
            val ex = assertThrows(AbelTunnelException::class.java) {
                env.opsClient.checkHealth(OPS_TEST_HOST)
            }
            assertEquals(AbelOpsErrors.OPS_UNAVAILABLE, ex.errorCode)
            assertTrue(ex.message!!.contains("Mars Ops"))
        }
    }

    @Test
    fun checkLatestOtaHandlesUpToDateUpdateAvailableAndNoRelease() {
        val sha = "a".repeat(64)
        val otherSha = "b".repeat(64)
        OpsRpcTestEnv().use { env ->
            // UpToDate
            env.transport.responder = { req ->
                assertEquals(AbelTunnelProtocol.TOOL_OPS_OTA_LATEST, req.toolId)
                assertEquals(EffectTier.READ_ONLY, req.effectTier)
                AbelRpcResponse.ok(
                    req.requestId,
                    mapOf(
                        "found" to true,
                        "paired_download" to true,
                        "release" to mapOf(
                            "id" to 7L,
                            "flavor" to "standard",
                            "channel" to "debug",
                            "version_code" to 360,
                            "version_name" to "3.6.0",
                            "git_sha" to "abc1234",
                            "sha256" to sha,
                            "size_bytes" to 2048L,
                            "filename" to "mars.apk",
                            "changelog" to "fix",
                            "published_at_ms" to 1700000000000L,
                            "download_path" to "/api/v1/ota/releases/7/download",
                        ),
                    ),
                )
            }
            val upToDate = env.opsClient.checkLatestOta(OPS_TEST_HOST, "standard", "debug", sha, 360)
            assertTrue(upToDate is MarsOpsOtaClient.CheckResult.UpToDate)

            // UpdateAvailable
            val update = env.opsClient.checkLatestOta(OPS_TEST_HOST, "standard", "debug", otherSha, 350)
            assertTrue(update is MarsOpsOtaClient.CheckResult.UpdateAvailable)
            assertFalse((update as MarsOpsOtaClient.CheckResult.UpdateAvailable).isVersionCodeDowngrade)
            assertTrue(update.pairedDownload)
            assertEquals("3.6.0", update.release.versionName)

            // NoRelease
            env.transport.responder = { req ->
                AbelRpcResponse.ok(req.requestId, mapOf("found" to false, "release" to null))
            }
            val missing = env.opsClient.checkLatestOta(OPS_TEST_HOST, "standard", "debug", otherSha, 350)
            assertEquals(MarsOpsOtaClient.CheckResult.NoRelease, missing)

            // Reject invalid target locally
            val invalid = env.opsClient.checkLatestOta(OPS_TEST_HOST, "../etc", "debug", otherSha, 350)
            assertTrue(invalid is MarsOpsOtaClient.CheckResult.Failure)
            assertEquals(
                MarsOpsOtaClient.ErrorKind.INVALID_TARGET,
                (invalid as MarsOpsOtaClient.CheckResult.Failure).kind,
            )
        }
    }

    @Test
    fun downloadChecksOffsetsAndPublishesOnlyVerifiedBytes() = OpsRpcTestEnv().use { env ->
        val chunkSize = 180 * 1024
        val bytes = ByteArray(chunkSize + 19) { (it % 239).toByte() }
        val file = File(env.dir, "source.apk").apply { writeBytes(bytes) }
        val cache = File(env.dir, "ota")
        val sha = MarsOpsOtaClient.computeFileSha256(file)
        val release = MarsOpsOtaClient.OtaRelease(
            7, "standard", "debug", 360, "3.6.0", "abc", sha, bytes.size.toLong(),
            "mars.apk", "", null, "/api/v1/ota/releases/7/download",
        )
        env.transport.responder = { req ->
            assertEquals(AbelTunnelProtocol.TOOL_OPS_OTA_CHUNK, req.toolId)
            val offset = (req.args["offset"] as Long).toInt()
            val chunk = bytes.copyOfRange(offset, minOf(offset + chunkSize, bytes.size))
            AbelRpcResponse.ok(req.requestId, mapOf(
                "offset" to offset.toLong(),
                "data" to Base64.getUrlEncoder().withoutPadding().encodeToString(chunk),
            ))
        }
        val result = env.opsClient.downloadOtaRelease(OPS_TEST_HOST, release, cache, { false }) { _, _ -> }
            as MarsOpsOtaClient.DownloadResult.Success
        assertEquals(sha, MarsOpsOtaClient.computeFileSha256(result.file))
        assertEquals(listOf(0L, chunkSize.toLong()), env.transport.requests.map { it.args["offset"] })

        env.transport.responder = { req ->
            AbelRpcResponse.ok(req.requestId, mapOf("offset" to 1L, "data" to ""))
        }
        val invalid = env.opsClient.downloadOtaRelease(OPS_TEST_HOST, release.copy(sha256 = "0".repeat(64)),
            cache, { false }) { _, _ -> }
        assertEquals(MarsOpsOtaClient.DownloadResult.Failure(MarsOpsOtaClient.ErrorKind.NETWORK_ERROR), invalid)
        assertEquals(listOf(result.file), cache.listFiles()!!.toList())
    }

    @Test
    fun uploadDiagnosticsUsesGatedTierAndMapsSuccessAndFailure() {
        OpsRpcTestEnv().use { env ->
            env.transport.responder = { req ->
                assertEquals(AbelTunnelProtocol.TOOL_OPS_UPLOAD_DIAGNOSTICS, req.toolId)
                assertEquals(EffectTier.GATED, req.effectTier)
                assertTrue(req.args.containsKey("payload"))
                AbelRpcResponse.ok(
                    req.requestId,
                    mapOf(
                        "ok" to true,
                        "report" to mapOf(
                            "id" to 42L,
                            "report_id" to 42L,
                            "session_count" to 2,
                            "step_count" to 5,
                            "transition_count" to 3,
                            "diag_line_count" to 9,
                            "summary" to "ok",
                        ),
                    ),
                )
            }
            val success = env.opsClient.uploadDiagnostics(
                OPS_TEST_HOST,
                mapOf("source" to "app_upload", "summary" to "hello"),
            )
            assertEquals(
                MarsOpsDiagnosticsUploader.Result.Success(
                    reportId = 42L,
                    sessionCount = 2,
                    stepCount = 5,
                    transitionCount = 3,
                    diagLineCount = 9,
                ),
                success,
            )

            // OPS_UNAVAILABLE maps to NETWORK_ERROR
            env.transport.responder = { req ->
                AbelRpcResponse.error(req.requestId, AbelOpsErrors.OPS_UNAVAILABLE, "offline")
            }
            val failure = env.opsClient.uploadDiagnostics(
                OPS_TEST_HOST,
                mapOf("source" to "app_upload"),
            )
            assertTrue(failure is MarsOpsDiagnosticsUploader.Result.Failure)
            assertEquals(
                MarsOpsDiagnosticsUploader.ErrorKind.NETWORK_ERROR,
                (failure as MarsOpsDiagnosticsUploader.Result.Failure).kind,
            )
        }
    }
}
