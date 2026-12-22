package org.mobileagent.v2.app.tool

import org.mobileagent.v2.app.DeceptiveBillingGuard
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.GuiExecutionLease
import org.mobileagent.v2.kernel.Gate2ActionVerifier
import org.mobileagent.v2.spi.ActionExecutionResult
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.Clock
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.RiskLevel
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Future
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

class UiControlExecutionException(
    val errorCode: ToolErrorCode,
    override val message: String,
    val retryable: Boolean = false,
) : RuntimeException(message)

/** Serial, fail-closed bridge from generic UI tools to the app's guarded action path. */
class AndroidUiControlPort(
    private val currentSurfaceProvider: () -> ObservedSurface?,
    private val accessibilityConnected: () -> Boolean,
    private val lease: GuiExecutionLease,
    private val emergencyStopBus: EmergencyStopBus,
    private val clock: Clock,
    private val verifier: Gate2ActionVerifier,
    private val executeProposal: (ActionProposal) -> ActionExecutionResult,
    private val allowedLaunchPackages: Set<String> = emptySet(),
    private val launchInstalledPackage: (String) -> Boolean = { false },
    private val isMainThread: () -> Boolean,
    private val timeoutMs: Long = 5_000L,
    private val isLaunchPackageAllowed: (String) -> Boolean = { false },
) : UiControlPort, AutoCloseable {
    private val worker = ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
        ArrayBlockingQueue(1), { runnable -> Thread(runnable, "mars-ui-control").apply { isDaemon = true } },
        ThreadPoolExecutor.AbortPolicy())
    private val expectedFingerprint = ThreadLocal<String?>()

    override fun currentSurface(): ObservedSurface? = currentSurfaceProvider()

    override fun withExpectedFingerprint(expectedFingerprint: String?, action: () -> String): String {
        this.expectedFingerprint.set(expectedFingerprint)
        return try { action() } finally { this.expectedFingerprint.remove() }
    }

    override fun tap(nodeId: String?, x: Int, y: Int): String = perform(ActionKind.TAP, nodeId, x, y)

    override fun swipe(startX: Int, startY: Int, endX: Int, endY: Int, durationMs: Long): String =
        perform(ActionKind.SWIPE, x = startX, y = startY, endX = endX, endY = endY, durationMs = durationMs)

    override fun inputText(nodeId: String?, text: String): String {
        val surface = checkedSurface()
        val node = nodeId?.let(surface::nodeById)
        if (node == null || !node.editable || node.sensitive) refuse("Text input requires a current, non-sensitive editable node")
        return perform(ActionKind.TYPE_TEXT, nodeId, text = text)
    }

    override fun isEditable(nodeId: String?): Boolean = nodeId?.let { id ->
        currentSurface()?.nodeById(id)?.let { it.editable && !it.sensitive }
    } == true

    override fun navigate(destination: String): String {
        val action = when (destination.trim().uppercase()) {
            "BACK" -> ActionKind.BACK
            "HOME" -> ActionKind.HOME
            "QUICK_SETTINGS" -> ActionKind.OPEN_QUICK_SETTINGS
            else -> refuse("Unsupported navigation destination")
        }
        return perform(action)
    }

    override fun launchApp(packageName: String): String {
        if (packageName !in allowedLaunchPackages && !runCatching { isLaunchPackageAllowed(packageName) }.getOrDefault(false)) {
            refuse("Package is not allowlisted")
        }
        val expected = expectedFingerprint.get()
        return runSerialized { generation, token ->
            val surface = checkedSurface(generation, token, expected)
            val proposal = proposal(surface, ActionKind.LAUNCH_APP, metadata = mapOf("packageName" to packageName))
            validate(surface, proposal)
            if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
            if (!launchInstalledPackage(packageName)) refuse("Package is not installed or launchable")
            if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
            "Application launched"
        }
    }

    private fun perform(
        kind: ActionKind,
        nodeId: String? = null,
        x: Int? = null,
        y: Int? = null,
        endX: Int? = null,
        endY: Int? = null,
        durationMs: Long = 300L,
        text: String? = null,
    ): String {
        val expected = expectedFingerprint.get()
        return runSerialized { generation, token ->
            val surface = checkedSurface(generation, token, expected)
            if (nodeId != null) {
                val node = surface.nodeById(nodeId) ?: stale("Target node is no longer in the current capture")
                if (kind == ActionKind.TYPE_TEXT && (!node.editable || node.sensitive)) refuse("Target is not a safe editable node")
                if (x != null && y != null && !node.bounds.contains(x, y)) stale("Coordinates do not match the target node")
            }
            if (kind == ActionKind.TYPE_TEXT && nodeId == null) refuse("Text input requires a target node")
            val proposal = proposal(surface, kind, nodeId, x, y, text,
                metadata = if (kind == ActionKind.SWIPE) mapOf(
                    "endXPx" to endX.toString(), "endYPx" to endY.toString(), "durationMs" to durationMs.toString(),
                ) else emptyMap())
            validate(surface, proposal)
            if (DeceptiveBillingGuard.evaluate(surface, proposal, strictPolicy = true) != null) {
                refuse("Action was rejected by billing risk policy")
            }
            if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
            val result = executeProposal(proposal)
            if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
            if (!result.executed) {
                val detail = result.detail.orEmpty()
                if (detail.contains("no longer matches", ignoreCase = true) ||
                    detail.contains("window changed", ignoreCase = true)
                ) stale(detail)
                if (detail.contains("emergency stop", ignoreCase = true) || detail.contains("halted", ignoreCase = true)) cancelled()
                refuse(detail.ifBlank { "Action was refused" })
            }
            "Action executed"
        }
    }

    private fun validate(surface: ObservedSurface, proposal: ActionProposal) {
        val verdict = verifier.verify(surface, proposal)
        if (!verdict.accepted) {
            if (verdict.reason == "deadline expired") fail(ToolErrorCode.TIMEOUT, "UI action deadline expired", true)
            if (verdict.reason == "observed surface expired") stale("Observed surface expired")
            if (proposal.captureId != currentSurface()?.captureId || proposal.expectedSurfaceFingerprint != currentSurface()?.surfaceFingerprint)
                stale(verdict.reason ?: "Surface changed")
            refuse(verdict.reason ?: "Action failed Gate 2 verification")
        }
        if (verdict.effectiveRiskLevel != RiskLevel.L1_LOW) refuse("Action requires a separate approval path")
    }

    private fun proposal(
        surface: ObservedSurface,
        kind: ActionKind,
        nodeId: String? = null,
        x: Int? = null,
        y: Int? = null,
        text: String? = null,
        metadata: Map<String, String> = emptyMap(),
    ) = ActionProposal(UUID.randomUUID().toString(), "ui-control", surface.captureId,
        clock.monotonicNanos() + TimeUnit.MILLISECONDS.toNanos(timeoutMs), kind, nodeId, x, y, text,
        RiskLevel.L1_LOW, surface.surfaceFingerprint, metadata)

    private fun checkedSurface(
        generation: Any? = emergencyStopBus.dispatchGeneration(),
        token: GuiExecutionLease.Token? = null,
        expectedFingerprint: String? = null,
    ): ObservedSurface {
        if (generation == null || emergencyStopBus.dispatchGeneration() !== generation) cancelled()
        if (!accessibilityConnected()) fail(ToolErrorCode.TRANSIENT_FAILURE, "Accessibility service is offline", true)
        if (token != null && !lease.isHeld(token)) cancelled()
        val surface = currentSurface() ?: stale("No current observed surface")
        if (surface.surfaceFingerprint.isBlank() || surface.captureId.isBlank()) stale("Observed surface is incomplete")
        if (expectedFingerprint != null && surface.surfaceFingerprint != expectedFingerprint) stale("Surface fingerprint changed")
        return surface
    }

    private fun <T> runSerialized(action: (Any, GuiExecutionLease.Token) -> T): T {
        if (isMainThread()) refuse("UI control cannot block the main thread")
        val generation = emergencyStopBus.dispatchGeneration() ?: cancelled()
        val token = lease.tryAcquire(GuiExecutionLease.Owner.SANDBOX_DEMO, "ui-control")
            ?: fail(ToolErrorCode.BLOCKED_POLICY, GuiExecutionLease.BUSY_MESSAGE)
        val started = AtomicBoolean(false)
        val released = AtomicBoolean(false)
        fun releaseLease() {
            if (released.compareAndSet(false, true)) lease.release(token)
        }
        val future: Future<T> = try {
            worker.submit<T> {
                started.set(true)
                if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
                lease.withToken(token) { action(generation, token) }
            }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            releaseLease()
            fail(ToolErrorCode.BLOCKED_POLICY, "Another UI action is already queued")
        }
        val expiresAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun awaitResult(): T {
            while (true) {
                if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) {
                    if (future.cancel(true) && !started.get()) releaseLease()
                    cancelled()
                }
                val remaining = expiresAt - System.nanoTime()
                if (remaining <= 0L) {
                    if (future.cancel(true) && !started.get()) releaseLease()
                    fail(ToolErrorCode.TIMEOUT, "UI action timed out", true)
                }
                try {
                    val result = future.get(minOf(remaining, TimeUnit.MILLISECONDS.toNanos(50)), TimeUnit.NANOSECONDS)
                    if (emergencyStopBus.dispatchGeneration() !== generation || !lease.isHeld(token)) cancelled()
                    return result
                } catch (_: TimeoutException) {
                    // Recheck the lease and emergency-stop generation while the action is pending.
                }
            }
        }
        return try {
            awaitResult()
        } catch (_: InterruptedException) {
            if (future.cancel(true) && !started.get()) releaseLease()
            Thread.currentThread().interrupt()
            cancelled()
        } catch (e: ExecutionException) {
            val cause = e.cause
            if (cause is UiControlExecutionException) throw cause
            if (cause is CancellationException || cause is InterruptedException) cancelled()
            fail(ToolErrorCode.TRANSIENT_FAILURE, "UI action failed", true)
        } catch (_: CancellationException) {
            cancelled()
        } finally {
            releaseLease()
            if (future.cancel(false) && !started.get()) releaseLease()
        }
    }

    override fun close() { worker.shutdownNow() }

    private fun refuse(message: String): Nothing = fail(ToolErrorCode.BLOCKED_POLICY, message)
    private fun stale(message: String): Nothing = fail(ToolErrorCode.STALE_STATE, message, true)
    private fun cancelled(): Nothing = fail(ToolErrorCode.CANCELLED, "UI action was cancelled")
    private fun fail(code: ToolErrorCode, message: String, retryable: Boolean = false): Nothing =
        throw UiControlExecutionException(code, message, retryable)
}
