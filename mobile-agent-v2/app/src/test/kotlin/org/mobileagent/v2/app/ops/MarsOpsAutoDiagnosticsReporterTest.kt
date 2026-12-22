package org.mobileagent.v2.app.ops

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.ProtocolChannel
import org.mobileagent.v2.app.ProtocolFault
import org.mobileagent.v2.app.ProtocolIssue
import org.mobileagent.v2.app.ProtocolLayer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class MarsOpsAutoDiagnosticsReporterTest {
    @AfterEach
    fun cleanupHook() {
        MarsDiagLog.autoReportHook = null
        MarsDiagLog.clearBufferForTesting()
    }

    @Test
    fun respectsOptInFlagTokenAndUserCancellations() {
        val uploads = mutableListOf<String>()
        var enabled = false
        var token: String? = "valid-token"
        val reporter = MarsOpsAutoDiagnosticsReporter(
            loadConfig = { MarsOpsAutoDiagnosticsReporter.ConfigSnapshot("https://ops.example.test", token, enabled) },
            upload = { _, _, note ->
                uploads += note
                MarsOpsDiagnosticsUploader.Result.Success(1L, 1, 1, 1, 1)
            },
            dispatch = { task -> task() },
        )

        assertFalse(reporter.reportGuiFailure("EXECUTION_FAILED"))
        assertTrue(uploads.isEmpty())

        enabled = true
        token = "   "
        assertFalse(reporter.reportGuiFailure("EXECUTION_FAILED"))
        assertTrue(uploads.isEmpty())

        token = "valid-token"
        assertFalse(reporter.reportGuiFailure("HALTED_USER_KILL"))
        assertFalse(reporter.reportGuiFailure("ENDED"))
        assertFalse(reporter.reportGuiFailure("CANCELLED_BY_USER"))
        assertTrue(uploads.isEmpty())

        assertTrue(reporter.reportGuiFailure("STEP_BUDGET_EXHAUSTED"))
        assertEquals(listOf("auto:gui_failure:STEP_BUDGET_EXHAUSTED"), uploads)
    }

    @Test
    fun enforcesCooldownAndRollingAsrThresholdAndInFlightDedup() {
        val clock = AtomicLong(1_000_000L)
        val uploads = mutableListOf<String>()
        val inFlightGate = CountDownLatch(1)
        val enteredUpload = CountDownLatch(1)
        val reporter = MarsOpsAutoDiagnosticsReporter(
            loadConfig = { MarsOpsAutoDiagnosticsReporter.ConfigSnapshot("https://ops.example.test", "tok", true) },
            upload = { _, _, note ->
                uploads += note
                enteredUpload.countDown()
                assertTrue(inFlightGate.await(2, TimeUnit.SECONDS))
                MarsOpsDiagnosticsUploader.Result.Success(7L, 1, 2, 3, 4)
            },
            dispatch = { task -> Thread(task, "test-auto-upload").start() },
            nowMillis = clock::get,
            cooldownMs = 15 * 60 * 1000L,
            anomalyWindowMs = 10 * 60 * 1000L,
            asrThreshold = 2,
        )

        // Threshold requires 2 ASR anomalies within 10 minutes
        assertFalse(reporter.reportAsrAnomaly("ASR_DEGRADED"))
        assertEquals(0, uploads.size)
        clock.addAndGet(5_000L)
        assertTrue(reporter.reportAsrAnomaly("LOW_CONFIDENCE_GUARD"))
        assertTrue(enteredUpload.await(2, TimeUnit.SECONDS))

        // In-flight dedup + cooldown block immediate follow-ups
        assertFalse(reporter.reportGuiFailure("ACTION_PROTOCOL_INVALID"))
        inFlightGate.countDown()
        Thread.sleep(50)

        clock.addAndGet(5 * 60 * 1000L)
        assertFalse(reporter.reportGuiFailure("ACTION_PROTOCOL_INVALID"))

        clock.addAndGet(11 * 60 * 1000L)
        assertTrue(reporter.reportGuiFailure("ACTION_PROTOCOL_INVALID"))
        Thread.sleep(50)
        assertEquals(
            listOf("auto:asr_anomaly:LOW_CONFIDENCE_GUARD", "auto:gui_failure:ACTION_PROTOCOL_INVALID"),
            uploads,
        )
    }

    @Test
    fun marsDiagLogHookRoutesAnomaliesWithoutRecursingOnAutoUploadEvent() {
        val clock = AtomicLong(5_000_000L)
        val uploads = mutableListOf<String>()
        val reporter = MarsOpsAutoDiagnosticsReporter(
            loadConfig = { MarsOpsAutoDiagnosticsReporter.ConfigSnapshot("https://ops.example.test", "tok", true) },
            upload = { _, _, note ->
                uploads += note
                MarsOpsDiagnosticsUploader.Result.Success(9L, 1, 1, 1, 1)
            },
            dispatch = { task -> task() },
            nowMillis = clock::get,
            cooldownMs = 1_000L,
            protocolThreshold = 2,
            asrThreshold = 2,
        )
        MarsDiagLog.autoReportHook = { entry -> reporter.observeDiagEntry(entry) }

        // CANCELLED CloudProtocol issue must not count toward anomaly threshold
        MarsDiagLog.protocolFailure(
            ProtocolChannel.MODE1,
            attempt = 1,
            fault = ProtocolFault(ProtocolLayer.TRANSPORT, ProtocolIssue.CANCELLED),
        )
        MarsDiagLog.protocolFailure(
            ProtocolChannel.MODE1,
            attempt = 2,
            fault = ProtocolFault(ProtocolLayer.INNER_JSON, ProtocolIssue.INVALID_JSON),
        )
        assertTrue(uploads.isEmpty())

        MarsDiagLog.protocolFailure(
            ProtocolChannel.MODE1,
            attempt = 3,
            fault = ProtocolFault(ProtocolLayer.INNER_JSON, ProtocolIssue.INVALID_JSON),
        )
        assertEquals(listOf("auto:cloud_protocol:INVALID_JSON"), uploads)

        clock.addAndGet(5_000L)
        MarsDiagLog.analystBatch(
            outcome = "PARTIAL",
            requested = 3,
            fetchFailed = 1,
            stale = 0,
            insufficient = 0,
            valid = 2,
            slowBrain = "USED",
        )
        assertEquals(
            listOf("auto:cloud_protocol:INVALID_JSON", "auto:analyst_batch:PARTIAL"),
            uploads,
        )
    }
}
