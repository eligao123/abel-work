package org.mobileagent.v2.app.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AndroidUiControlPortTest {
    private val nanos = AtomicLong(10_000_000_000L)
    private val clock = object : Clock { override fun monotonicNanos() = nanos.get() }
    private val editable = PrunedNode("field", bounds = RectPx(10, 10, 90, 50), editable = true)
    private val secret = editable.copy(nodeId = "secret", sensitive = true)
    private fun surface(fingerprint: String = "fp", nodes: List<PrunedNode> = listOf(editable)) = ObservedSurface(
        captureId = "capture", monotonicNanos = nanos.get(), mode = ExecutionMode.MODE_1_ACCESSIBILITY,
        packageName = "example.app", viewportWidthPx = 100, viewportHeightPx = 100,
        isSecureFlagSuspected = false, nodes = nodes, surfaceFingerprint = fingerprint,
    )

    private fun port(
        observed: () -> ObservedSurface? = { surface() },
        connected: () -> Boolean = { true },
        mainThread: () -> Boolean = { false },
        timeoutMs: Long = 300,
        allowed: Set<String> = emptySet(),
        launch: (String) -> Boolean = { true },
        authorizePackage: (String) -> Boolean = { false },
        execute: (org.mobileagent.v2.spi.ActionProposal) -> ActionExecutionResult = { ActionExecutionResult(true) },
    ) = AndroidUiControlPort(observed, connected, GuiExecutionLease(), EmergencyStopBus(), clock,
        Gate2ActionVerifier(clock), execute, allowed, launch, mainThread, timeoutMs, authorizePackage)

    @Test fun successfulActionReturnsAndRetainsCurrentFingerprint() {
        val p = port()
        try {
            assertEquals("Action executed", p.tap("field", 20, 20))
            assertEquals("fp", p.currentSurface()?.surfaceFingerprint)
        } finally { p.close() }
    }

    @Test fun offlineAndStaleSurfaceAreMappedPrecisely() {
        val offline = port(connected = { false })
        try { assertError(ToolErrorCode.TRANSIENT_FAILURE) { offline.tap(null, 20, 20) } } finally { offline.close() }
        val registry = ToolRegistry()
        val stale = port(observed = { surface("new") })
        UiControlTools.register(registry, stale)
        val result = ToolPipeline(registry).execute("ui_tap", mapOf("x" to 20, "y" to 20), ToolCallContext(expectedFingerprint = "old"))
        assertEquals(ToolErrorCode.STALE_STATE, result.errorCode)
        stale.close()
    }

    @Test fun expiredDeadlineIsRejectedBeforeDispatch() {
        val steppingClock = object : Clock {
            private val value = AtomicLong(10_000_000_000L)
            override fun monotonicNanos() = value.getAndAdd(TimeUnit.MILLISECONDS.toNanos(2))
        }
        val p = AndroidUiControlPort({ surface() }, { true }, GuiExecutionLease(), EmergencyStopBus(),
            steppingClock, Gate2ActionVerifier(steppingClock), { error("must not execute") },
            isMainThread = { false }, timeoutMs = 1)
        try { assertError(ToolErrorCode.TIMEOUT) { p.tap(null, 20, 20) } } finally { p.close() }
    }

    @Test fun inputRequiresEditableNonSensitiveCurrentNode() {
        val p = port(observed = { surface(nodes = listOf(secret)) })
        try { assertError(ToolErrorCode.BLOCKED_POLICY) { p.inputText("secret", "hello") } } finally { p.close() }
    }

    @Test fun launchAppUsesDynamicAuthorizationCallback() {
        val allowed = port(authorizePackage = { it == "com.example.reviewed" })
        try {
            assertEquals("Application launched", allowed.launchApp("com.example.reviewed"))
            assertError(ToolErrorCode.BLOCKED_POLICY) { allowed.launchApp("com.example.blocked") }
        } finally { allowed.close() }
    }

    @Test fun mainThreadAndBusyLeaseAreRejected() {
        val main = port(mainThread = { true })
        try { assertError(ToolErrorCode.BLOCKED_POLICY) { main.tap(null, 20, 20) } } finally { main.close() }
        val lease = GuiExecutionLease()
        val held = lease.tryAcquire(GuiExecutionLease.Owner.MODE1_TASK, "busy")!!
        val busy = AndroidUiControlPort({ surface() }, { true }, lease, EmergencyStopBus(), clock,
            Gate2ActionVerifier(clock), { ActionExecutionResult(true) }, isMainThread = { false })
        try { assertError(ToolErrorCode.BLOCKED_POLICY) { busy.tap(null, 20, 20) } }
        finally { busy.close(); lease.release(held) }
    }

    @Test fun timeoutCancelsQueuedActionAndNeverReportsSuccess() {
        val started = CountDownLatch(1)
        val p = port(timeoutMs = 40, execute = {
            started.countDown()
            try { Thread.sleep(2_000) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            ActionExecutionResult(true)
        })
        try {
            assertError(ToolErrorCode.TIMEOUT) { p.tap(null, 20, 20) }
            assertTrue(started.await(1, TimeUnit.SECONDS))
        } finally { p.close() }
    }

    @Test fun executorRefusalIsNotSuccessAndNavigationIsAllowlisted() {
        val denied = port(execute = { ActionExecutionResult(false, "risk denied") })
        try {
            assertError(ToolErrorCode.BLOCKED_POLICY) { denied.tap(null, 20, 20) }
            assertError(ToolErrorCode.BLOCKED_POLICY) { denied.navigate("PAY") }
        } finally { denied.close() }
        var mappedKind: org.mobileagent.v2.spi.ActionKind? = null
        val mapped = port(execute = { mappedKind = it.actionKind; ActionExecutionResult(true) })
        try {
            assertEquals("Action executed", mapped.navigate("BACK"))
            assertEquals(org.mobileagent.v2.spi.ActionKind.BACK, mappedKind)
        } finally { mapped.close() }
    }

    @Test fun emergencyStopDuringActionCannotBeReportedAsSuccess() {
        val bus = EmergencyStopBus()
        val p = AndroidUiControlPort({ surface() }, { true }, GuiExecutionLease(), bus, clock,
            Gate2ActionVerifier(clock), {
                bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
                ActionExecutionResult(true)
            }, isMainThread = { false })
        try { assertError(ToolErrorCode.CANCELLED) { p.tap(null, 20, 20) } } finally { p.close() }
    }

    @Test fun callerCancellationCancelsInFlightAction() {
        val started = CountDownLatch(1)
        val outcome = AtomicReference<ToolErrorCode?>()
        val p = port(timeoutMs = 2_000, execute = {
            started.countDown()
            try { CountDownLatch(1).await() } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            ActionExecutionResult(true)
        })
        val caller = Thread {
            try { p.tap(null, 20, 20) }
            catch (e: UiControlExecutionException) { outcome.set(e.errorCode) }
        }
        try {
            caller.start()
            assertTrue(started.await(1, TimeUnit.SECONDS))
            caller.interrupt()
            caller.join(1_000)
            assertEquals(ToolErrorCode.CANCELLED, outcome.get())
        } finally { p.close() }
    }

    @Test fun launchRequiresAllowlistAndLaunchability() {
        val denied = port(allowed = setOf("safe.pkg"), launch = { false })
        try {
            assertError(ToolErrorCode.BLOCKED_POLICY) { denied.launchApp("other.pkg") }
            assertError(ToolErrorCode.BLOCKED_POLICY) { denied.launchApp("safe.pkg") }
        } finally { denied.close() }
    }

    @Test fun finishConvertsTypedRejectionToFailedToolResult() {
        val registry = ToolRegistry()
        val p = port(execute = { ActionExecutionResult(false, "denied") })
        try {
            UiControlTools.register(registry, p)
            val result = ToolPipeline(registry).execute("ui_tap", mapOf("x" to 20, "y" to 20))
            assertFalse(result.ok)
            assertEquals(ToolErrorCode.BLOCKED_POLICY, result.errorCode)
        } finally { p.close() }
    }

    private fun assertError(code: ToolErrorCode, action: () -> Unit) {
        try { action(); throw AssertionError("Expected $code") }
        catch (e: UiControlExecutionException) { assertEquals(code, e.errorCode) }
    }
}
