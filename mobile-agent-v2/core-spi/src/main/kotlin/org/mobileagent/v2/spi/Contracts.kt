package org.mobileagent.v2.spi

/** Execution modes exposed by the V2 control plane. */
enum class ExecutionMode {
    MODE_1_ACCESSIBILITY,
    MODE_2_STEALTH_HID,
}

enum class RiskLevel {
    L1_LOW,
    L2_HIGH,
}

/** Explicit window FLAG_SECURE confidence reported by the surface observer. */
enum class WindowSecurityState {
    CONFIRMED_SAFE,
    SUSPECTED_PROTECTED,
    UNKNOWN,
}

enum class TerminalHaltReason {
    HALTED_USER_KILL,
    HALTED_ACCESSORY_DISCONNECTED,
    BLOCKED_PROMPT_INJECTION,
    USAGE_MISSING_REFUSED,
    BUDGET_EXHAUSTED,
    PREFLIGHT_REJECTED,
    SURFACE_BLOCKED_FLAG_SECURE,
    RECOVERED_UNCERTAIN_HALTED,
}

enum class ActionKind {
    TAP,
    LONG_PRESS,
    SWIPE,
    TYPE_TEXT,
    BACK,
    HOME,
    OPEN_QUICK_SETTINGS,
    LAUNCH_APP,
    SUBMIT,
    SEND,
    DELETE,
    PAY,
    UNKNOWN,
}

data class RectPx(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    init {
        require(right >= left) { "right must be >= left" }
        require(bottom >= top) { "bottom must be >= top" }
    }

    val width: Int get() = right - left
    val height: Int get() = bottom - top

    fun contains(xPx: Int, yPx: Int): Boolean =
        xPx >= left && xPx < right && yPx >= top && yPx < bottom
}

typealias BoundsPx = RectPx

/** The only node information that may leave Gate 1. */
data class PrunedNode(
    val nodeId: String,
    val text: String? = null,
    val contentDescription: String? = null,
    val className: String? = null,
    val bounds: RectPx,
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val sensitive: Boolean = false,
    val semanticRole: String? = null,
    val enabled: Boolean = true,
    val checkable: Boolean = false,
    val checked: Boolean = false,
    val selected: Boolean = false,
    val scrollable: Boolean = false,
)

data class ObservedSurface(
    val captureId: String,
    val monotonicNanos: Long,
    val mode: ExecutionMode,
    val packageName: String,
    val activityHint: String? = null,
    val viewportWidthPx: Int,
    val viewportHeightPx: Int,
    val isSecureFlagSuspected: Boolean,
    val nodes: List<PrunedNode> = emptyList(),
    val rawTextByteCount: Int = 0,
    val surfaceFingerprint: String,
    val windowSecurityState: WindowSecurityState =
        if (isSecureFlagSuspected) WindowSecurityState.SUSPECTED_PROTECTED else WindowSecurityState.UNKNOWN,
    /** Pre-pruning hidden zero-area / inverted-bounds text detection detail for Gate 1. */
    val hiddenNodeBlockDetail: String? = null,
    /** True when visible nodes were omitted by maxNodes or maxDepth pruning. */
    val treeTruncated: Boolean = false,
    /** Local-only pruned visible nodes kept for Gate 2 coordinate risk checks; never sent to slow brain. */
    val localRiskNodes: List<PrunedNode> = emptyList(),
    /** True when local full-tree coverage is incomplete (e.g., capture node cap exceeded). */
    val coverageIncomplete: Boolean = false,
) {
    init {
        require(viewportWidthPx >= 0) { "viewportWidthPx must be non-negative" }
        require(viewportHeightPx >= 0) { "viewportHeightPx must be non-negative" }
        require(rawTextByteCount >= 0) { "rawTextByteCount must be non-negative" }
    }

    val effectiveWindowSecurityState: WindowSecurityState
        get() = if (isSecureFlagSuspected) WindowSecurityState.SUSPECTED_PROTECTED else windowSecurityState

    fun nodeById(nodeId: String): PrunedNode? = nodes.singleOrNull { it.nodeId == nodeId }
}

data class ActionProposal(
    val actionId: String,
    val sessionId: String,
    val captureId: String,
    val monotonicDeadlineNanos: Long,
    val actionKind: ActionKind,
    val nodeId: String? = null,
    val xPx: Int? = null,
    val yPx: Int? = null,
    val text: String? = null,
    /** Model output is recorded for audit only. Gate 2 computes the effective level. */
    val modelRiskLevel: RiskLevel? = null,
    val expectedSurfaceFingerprint: String? = null,
    val metadata: Map<String, String> = emptyMap(),
) {
    init {
        require(actionId.isNotBlank()) { "actionId must not be blank" }
        require(sessionId.isNotBlank()) { "sessionId must not be blank" }
        require(captureId.isNotBlank()) { "captureId must not be blank" }
    }
}

data class TokenUsage(
    val promptTokens: Long?,
    val completionTokens: Long?,
) {
    val totalTokens: Long?
        get() = if (promptTokens != null && completionTokens != null) {
            val prompt = promptTokens
            val completion = completionTokens
            runCatching { Math.addExact(prompt, completion) }.getOrNull()
        } else {
            null
        }

    fun isExactAndNonNegative(): Boolean {
        val prompt = promptTokens ?: return false
        val completion = completionTokens ?: return false
        if (prompt < 0 || completion < 0) return false
        val exactTotal: Long = try { Math.addExact(prompt, completion) } catch (_: ArithmeticException) { return false }
        return totalTokens == exactTotal
    }
}

data class BrainResponse(
    val proposal: ActionProposal,
    val usage: TokenUsage,
    val done: Boolean = false,
    val summary: String? = null,
)

interface ScreenObserver {
    fun observe(): ObservedSurface
}

interface InputActuator {
    fun execute(proposal: ActionProposal): ActionExecutionResult
}

data class ActionExecutionResult(
    val executed: Boolean,
    val detail: String? = null,
    val outcomeUnknown: Boolean = false,
)

/**
 * Thrown when a SlowBrainBackend rejects a provider reply (for example finish_reason=length)
 * after exact, non-negative TokenUsage has been verified and must still be accounted for.
 */
open class RefusedResponseWithUsageException(
    val usage: TokenUsage,
    message: String,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

interface SlowBrainBackend {
    /** Implementations must perform exactly one provider invocation per call. */
    fun invoke(surface: ObservedSurface, prompt: String, deadlineNanos: Long): BrainResponse
}

interface BiometricTokenSigner {
    fun sign(payload: ByteArray): ByteArray
}

interface TokenSignatureVerifier {
    fun verify(payload: ByteArray, signature: ByteArray): Boolean
}

interface Clock {
    fun monotonicNanos(): Long
}

fun interface UtcDateProvider {
    fun dayUtc(): String

    companion object {
        fun system(): UtcDateProvider = UtcDateProvider {
            java.time.LocalDate.now(java.time.Clock.systemUTC()).toString()
        }
    }
}

/** Minimal database boundary. The kernel depends on this interface only. */
interface SqliteStore {
    fun <T> transaction(block: SqliteTransaction.() -> T): T
}

interface SqliteTransaction {
    fun execute(sql: String, args: List<Any?> = emptyList()): Int
    fun query(sql: String, args: List<Any?> = emptyList()): List<Map<String, Any?>>
}

data class PreFlightResult(
    val adbEnabled: Boolean,
    val accessibilityEnabled: Boolean,
    val accessoryReady: Boolean,
) {
    val accepted: Boolean get() = !adbEnabled && !accessibilityEnabled && accessoryReady
}

interface PreFlightCheck {
    fun check(): PreFlightResult
}

interface Mode2Accessory {
    fun isReady(): Boolean
    fun isConnected(): Boolean
    fun execute(proposal: ActionProposal): ActionExecutionResult =
        ActionExecutionResult(executed = false, detail = "HID execution is not provided by this accessory")
}

data class SignedActionToken(
    val payload: ByteArray,
    val signature: ByteArray,
)
