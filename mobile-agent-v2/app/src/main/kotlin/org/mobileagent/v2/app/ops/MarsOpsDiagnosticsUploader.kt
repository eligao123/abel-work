package org.mobileagent.v2.app.ops

import android.os.Build
import android.util.Log
import org.mobileagent.v2.app.AuditLogStore
import org.mobileagent.v2.app.BuildConfig
import org.mobileagent.v2.app.EncryptedConfigStore
import org.mobileagent.v2.app.MarsDiagLog
import org.mobileagent.v2.app.world.WorldTransitionCasStore
import org.mobileagent.v2.app.world.WorldTransitionRecorder
import org.mobileagent.v2.app.world.WorldTransitionRecord
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.StrictJsonCodec.JsonNumber
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

/** Call from a background thread. */
internal class MarsOpsDiagnosticsUploader(
    private val auditLog: AuditLogStore,
    private val transitions: WorldTransitionCasStore,
    private val metadata: AppMetadata = AppMetadata(
        Build.MODEL, BuildConfig.APPLICATION_ID, BuildConfig.FLAVOR, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
    ),
    private val maxSessions: Int = 30,
    private val maxPayloadBytes: Int = MAX_PAYLOAD_BYTES,
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val flushPending: (Long) -> Boolean = { timeoutMs -> WorldTransitionRecorder.flushPending(timeoutMs) },
) {
    init {
        require(maxSessions in 1..100)
        require(maxPayloadBytes in 1..MAX_PAYLOAD_BYTES)
    }

    data class AppMetadata(
        val deviceModel: String,
        val packageName: String,
        val appFlavor: String,
        val versionCode: Int,
        val versionName: String,
    )

    sealed interface Result {
        data class Success(
            val reportId: Long,
            val sessionCount: Int,
            val stepCount: Int,
            val transitionCount: Int,
            val diagLineCount: Int,
        ) : Result

        data class Failure(val kind: ErrorKind, val httpStatus: Int? = null) : Result {
            val message: String get() = kind.message
        }
    }

    enum class ErrorKind(val message: String) {
        INVALID_URL("Mars Ops 服务地址无效。"),
        INVALID_TOKEN("请配置有效的 Mars Ops 令牌。"),
        COLLECTION_FAILED("无法读取或编码本机诊断数据。"),
        PAYLOAD_TOO_LARGE("诊断数据超过本机上传大小限制。"),
        UNAUTHORIZED("Mars Ops 鉴权失败，请检查令牌。"),
        SERVER_PAYLOAD_TOO_LARGE("Mars Ops 拒绝接收超限的诊断数据。"),
        REDIRECT_REJECTED("Mars Ops 返回重定向，上传已停止。"),
        HTTP_ERROR("Mars Ops 返回了意外的 HTTP 状态。"),
        TIMEOUT("连接 Mars Ops 或读取响应超时。"),
        NETWORK_ERROR("无法完成与 Mars Ops 的网络通信。"),
        INVALID_RESPONSE("Mars Ops 返回的诊断报告响应无效或超限。"),
    }

    /** Builds a redacted snapshot map sized to fit inside the 256 KiB Iroh tunnel frame budget. */
    internal fun buildTunnelSnapshot(userNote: String? = null): Map<String, Any?>? {
        val payload = try {
            snapshot(userNote, token = "")
        } catch (_: RuntimeException) {
            return null
        }
        val encodedSize = try {
            StrictJsonCodec.encode(payload).toByteArray(Charsets.UTF_8).size
        } catch (_: RuntimeException) {
            return null
        }
        return if (encodedSize <= MAX_TUNNEL_PAYLOAD_BYTES) payload else null
    }

    fun upload(baseUrl: String, token: String?, userNote: String? = null): Result {
        val authToken = token?.trim()?.takeIf { it.isNotEmpty() && it.none(Char::isISOControl) }
            ?: return Result.Failure(ErrorKind.INVALID_TOKEN)
        val normalized = try {
            EncryptedConfigStore.normalizeMarsOpsBaseUrl(baseUrl)
        } catch (_: IllegalArgumentException) {
            return Result.Failure(ErrorKind.INVALID_URL)
        }
        val body = try {
            StrictJsonCodec.encode(snapshot(userNote, authToken)).toByteArray(Charsets.UTF_8)
        } catch (_: RuntimeException) {
            return Result.Failure(ErrorKind.COLLECTION_FAILED)
        }
        if (body.size > maxPayloadBytes) return Result.Failure(ErrorKind.PAYLOAD_TOO_LARGE)

        return try {
            val endpoint = URI.create("$normalized/api/v1/diagnostics/upload").toURL()
            val connection = endpoint.openConnection() as HttpURLConnection
            try {
                connection.requestMethod = "POST"
                connection.doOutput = true
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.connectTimeout = 10_000
                connection.readTimeout = 30_000
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.setRequestProperty("X-Mars-Ops-Token", authToken)
                connection.setFixedLengthStreamingMode(body.size)
                connection.outputStream.use { it.write(body) }
                when (val status = connection.responseCode) {
                    HttpURLConnection.HTTP_CREATED -> readReport(connection)
                    HttpURLConnection.HTTP_UNAUTHORIZED -> Result.Failure(ErrorKind.UNAUTHORIZED, status)
                    HttpURLConnection.HTTP_ENTITY_TOO_LARGE -> Result.Failure(ErrorKind.SERVER_PAYLOAD_TOO_LARGE, status)
                    in 300..399 -> Result.Failure(ErrorKind.REDIRECT_REJECTED, status)
                    else -> Result.Failure(ErrorKind.HTTP_ERROR, status)
                }
            } finally {
                connection.disconnect()
            }
        } catch (_: SocketTimeoutException) {
            Result.Failure(ErrorKind.TIMEOUT)
        } catch (_: IOException) {
            Result.Failure(ErrorKind.NETWORK_ERROR)
        }
    }

    private fun readReport(connection: HttpURLConnection): Result {
        val invalidResponse = Result.Failure(ErrorKind.INVALID_RESPONSE, HttpURLConnection.HTTP_CREATED)
        val response = ByteArrayOutputStream()
        connection.inputStream.use { input ->
            val chunk = ByteArray(8192)
            while (true) {
                val count = input.read(chunk, 0, minOf(chunk.size, MAX_RESPONSE_BYTES + 1 - response.size()))
                if (count < 0) break
                if (response.size() + count > MAX_RESPONSE_BYTES) return invalidResponse
                response.write(chunk, 0, count)
            }
        }
        val root = try {
            val json = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(response.toByteArray())).toString()
            StrictJsonCodec().parseObject(json)
        } catch (_: CharacterCodingException) {
            return invalidResponse
        } catch (_: IllegalArgumentException) {
            return invalidResponse
        }
        if (root["ok"] != true) return invalidResponse
        val report = root["report"] as? Map<*, *> ?: return invalidResponse
        val id = (report["id"] as? JsonNumber)?.asLongOrNull()?.takeIf { it > 0 } ?: return invalidResponse
        return Result.Success(
            reportId = id,
            sessionCount = report.countField("session_count") ?: return invalidResponse,
            stepCount = report.countField("step_count") ?: return invalidResponse,
            transitionCount = report.countField("transition_count") ?: return invalidResponse,
            diagLineCount = report.countField("diag_line_count") ?: return invalidResponse,
        )
    }

    private fun snapshot(userNote: String?, token: String): Map<String, Any?> {
        val flushed = runCatching { flushPending(500) }.getOrDefault(false)
        val sessions = auditLog.sessions(maxSessions)
        val ids = sessions.map { it.sessionId }
        val steps = auditLog.exportStepsForSessions(ids)
        val worldTransitions = transitions.listForSessions(ids)
        val maxSeq = worldTransitions.maxOfOrNull { it.seq } ?: 0L
        runCatching {
            Log.i(
                "MarsOpsDiagnostics",
                "event=diagnostics_snapshot flushed=$flushed sessionCount=${sessions.size} " +
                    "stepCount=${steps.size} transitionCount=${worldTransitions.size} maxSeq=$maxSeq",
            )
        }
        val logs = MarsDiagLog.recentEntries()
        val failedSessions = sessions.count { it.status.uppercase() !in NON_ERROR_STATUSES }
        val summary = buildString {
            append("${sessions.size} sessions, ${steps.size} steps, ")
            append("${worldTransitions.size} transitions, ${logs.size} diag lines")
            userNote?.trim()?.takeIf(String::isNotEmpty)?.let { append("\n").append(it) }
        }.withoutToken(token)
        return mapOf(
            "created_at_ms" to nowMillis(),
            "source" to "app_upload",
            "device_serial" to "",
            "device_model" to metadata.deviceModel,
            "package_name" to metadata.packageName,
            "app_flavor" to metadata.appFlavor,
            "version_code" to metadata.versionCode,
            "version_name" to metadata.versionName,
            "git_sha" to "",
            "summary" to summary,
            "error_summary" to "$failedSessions failed sessions".withoutToken(token),
            "sessions" to sessions.map { it.toPayload(token) },
            "steps" to steps.map { it.toPayload(token) },
            "transitions" to worldTransitions.map { it.toPayload(token) },
            "diag_lines" to logs.map { it.toPayload(token) },
        )
    }

    private fun AuditLogStore.Session.toPayload(token: String) = mapOf(
        "session_id" to sessionId,
        "timestamp_ms" to timestampMs,
        "package_name" to packageName,
        "steps" to steps,
        "executed_actions" to executedActions,
        "status" to status,
        "summary" to summary.withoutToken(token),
        "started_at_ms" to startedAtMs,
        "ended_at_ms" to endedAtMs,
    )

    private fun AuditLogStore.ExportedStep.toPayload(token: String) = with(record) {
        mapOf(
            "session_id" to sessionId,
            "step" to step,
            "timestamp_ms" to timestampMs,
            "package_name" to packageName,
            "raw_bytes" to rawBytes,
            "dehydrated_bytes" to dehydratedBytes,
            "gate1_status" to gate1Status,
            "gate1_ms" to gate1Ms,
            "slow_brain_called" to slowBrainCalled.asInt(),
            "prompt_tokens" to promptTokens,
            "completion_tokens" to completionTokens,
            "gate2_status" to gate2Status,
            "risk_level" to riskLevel?.name,
            "action_id" to actionId,
            "ledger_state" to ledgerState?.name,
            "detail" to detail.withoutToken(token),
            "executed" to executed.asInt(),
            "action_summary" to actionSummary.withoutToken(token),
        )
    }

    private fun WorldTransitionRecord.toPayload(token: String) = mapOf(
        "seq" to seq,
        "session_id" to sessionId,
        "task_id" to taskId,
        "step_index" to stepIndex,
        "recorded_at_ms" to recordedAtMs,
        "plan_goal_summary" to taskPlan.planGoalSummary.withoutToken(token),
        "active_step_title" to taskPlan.activeStepTitle.withoutToken(token),
        "before_package" to beforePackage,
        "before_node_count" to beforeNodeCount,
        "before_ui_summary" to beforeUiSummary.withoutToken(token),
        "action_kind" to actionKind,
        "action_target_summary" to actionTargetSummary.withoutToken(token),
        "gate1_status" to gate1Status,
        "gate2_status" to gate2Status,
        "risk_level" to riskLevel,
        "prompt_tokens" to promptTokens,
        "completion_tokens" to completionTokens,
        "after_package" to afterPackage,
        "after_node_count" to afterNodeCount,
        "after_ui_summary" to afterUiSummary.withoutToken(token),
        "outcome_code" to outcomeCode,
        "surface_changed" to surfaceChanged.asInt(),
        "package_changed" to packageChanged.asInt(),
        "transition_delta_summary" to transitionDeltaSummary.withoutToken(token),
        "tainted" to tainted.asInt(),
    )

    private fun MarsDiagLog.DiagEntry.toPayload(token: String) = mapOf(
        "ts" to ts,
        "level" to level,
        "tag" to tag,
        "event" to event.withoutToken(token),
        "message" to message.withoutToken(token),
    )

    private fun Map<*, *>.countField(name: String): Int? =
        (get(name) as? JsonNumber)?.asIntOrNull()?.takeIf { it >= 0 }

    private fun Boolean.asInt(): Int = if (this) 1 else 0

    private fun String?.withoutToken(token: String): String? =
        if (token.isEmpty()) this else this?.replace(token, "[已脱敏]")

    private companion object {
        const val MAX_PAYLOAD_BYTES = 8 * 1024 * 1024
        const val MAX_TUNNEL_PAYLOAD_BYTES = 180 * 1024
        const val MAX_RESPONSE_BYTES = 1024 * 1024
        val NON_ERROR_STATUSES = setOf("SUCCEEDED", "DONE", "COMPLETED", "RUNNING")
    }
}
