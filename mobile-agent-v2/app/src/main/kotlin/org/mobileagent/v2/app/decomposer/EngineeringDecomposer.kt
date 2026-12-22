package org.mobileagent.v2.app.decomposer

import org.mobileagent.v2.app.model.ModelPoolExhaustedException
import org.mobileagent.v2.app.model.ModelPoolFailureKind
import org.mobileagent.v2.app.terminal.TerminalErrorCode
import org.mobileagent.v2.app.terminal.TerminalGatewayException
import org.mobileagent.v2.app.terminal.WorkstationActionResponseException
import org.mobileagent.v2.app.terminal.WorkstationBudgetExhaustedException
import org.mobileagent.v2.app.terminal.WorkstationProtocolException
import org.mobileagent.v2.app.terminal.WorkstationResponseError
import org.mobileagent.v2.app.terminal.WorkstationTimeoutException
import java.io.IOException
import java.util.concurrent.CancellationException

/**
 * Failure taxonomy for workstation model calls made from engineering subtasks.
 *
 * Transient transport/5xx/timeout failures may be retried a bounded number of times inside the
 * current step without consuming logical replan budget. Auth/config/cancel/logical failures stay
 * strictly fail-closed and are never retried.
 */
enum class WorkstationTransientFailureKind {
    RETRYABLE,
    AUTH,
    CONFIG_MISSING,
    CANCELLED,
    LOGICAL,
}

object WorkstationTransientRetryPolicy {
    const val MAX_STEP_RETRIES: Int = 2
    val BACKOFF_DELAYS_MS: List<Long> = listOf(400L, 900L)
    private val HTTP_STATUS_PATTERN = Regex("""(?i)\bHTTP[\s_:-]*(\d{3})\b""")

    fun classify(error: Throwable, cancelled: Boolean = false): WorkstationTransientFailureKind {
        if (cancelled || error is CancellationException || error is InterruptedException) {
            return WorkstationTransientFailureKind.CANCELLED
        }
        val status = httpStatusOf(error)
        if (status != null) {
            if (status == 401 || status == 403) return WorkstationTransientFailureKind.AUTH
            if (status == 408 || status == 429 || status in 500..599) return WorkstationTransientFailureKind.RETRYABLE
            return WorkstationTransientFailureKind.LOGICAL
        }
        if (error is ModelPoolExhaustedException) {
            return when (error.lastFailureKind) {
                ModelPoolFailureKind.RATE_LIMIT_429,
                ModelPoolFailureKind.SERVER_ERROR_5XX,
                ModelPoolFailureKind.NETWORK_OR_TIMEOUT -> WorkstationTransientFailureKind.RETRYABLE
                ModelPoolFailureKind.AUTH_401_403 -> WorkstationTransientFailureKind.AUTH
                ModelPoolFailureKind.CANCELLED -> WorkstationTransientFailureKind.CANCELLED
                ModelPoolFailureKind.PROTOCOL_OR_CLIENT_ERROR, null -> WorkstationTransientFailureKind.LOGICAL
            }
        }
        if (error is WorkstationTimeoutException || error is java.net.SocketTimeoutException) {
            return WorkstationTransientFailureKind.RETRYABLE
        }
        if (error is WorkstationProtocolException) {
            return when (error.layer) {
                WorkstationResponseError.TRANSPORT -> {
                    if (isCancellationMessage(error.message)) WorkstationTransientFailureKind.CANCELLED
                    else WorkstationTransientFailureKind.RETRYABLE
                }
                WorkstationResponseError.HTTP -> WorkstationTransientFailureKind.LOGICAL
                else -> WorkstationTransientFailureKind.LOGICAL
            }
        }
        if (error is WorkstationActionResponseException || error is WorkstationBudgetExhaustedException) {
            return WorkstationTransientFailureKind.LOGICAL
        }
        if (error is TerminalGatewayException) {
            return if (error.code == TerminalErrorCode.INVALID_CONFIG) WorkstationTransientFailureKind.CONFIG_MISSING
            else WorkstationTransientFailureKind.LOGICAL
        }
        if (error is IOException) {
            return if (isCancellationMessage(error.message)) WorkstationTransientFailureKind.CANCELLED
            else WorkstationTransientFailureKind.RETRYABLE
        }
        if (error is IllegalArgumentException || error is IllegalStateException) {
            return WorkstationTransientFailureKind.LOGICAL
        }
        return WorkstationTransientFailureKind.LOGICAL
    }

    fun httpStatusOf(error: Throwable): Int? {
        var current: Throwable? = error
        val seen = HashSet<Throwable>()
        while (current != null && seen.add(current)) {
            if (current is WorkstationProtocolException && current.httpStatus != null) {
                return current.httpStatus
            }
            val parsed = current.message?.let { message ->
                HTTP_STATUS_PATTERN.find(message)?.groupValues?.getOrNull(1)?.toIntOrNull()
            }
            if (parsed != null) return parsed
            current = current.cause
        }
        return null
    }

    fun failureClassLabel(error: Throwable): String = error::class.simpleName?.takeIf { it.isNotBlank() } ?: "ModelCallError"

    private fun isCancellationMessage(message: String?): Boolean =
        message?.contains("cancel", ignoreCase = true) == true
}
