package org.mobileagent.v2.app.remote.tunnel

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

internal enum class DesktopEyeMode(val wire: String) {
    SUMMARY("summary"),
    CAPTURE("capture");

    companion object {
        fun fromWire(raw: String?): DesktopEyeMode? {
            val normalized = raw?.trim()?.lowercase(java.util.Locale.ROOT) ?: return null
            return entries.firstOrNull { it.wire == normalized }
        }
    }
}

internal data class DesktopEyePendingPreview(
    val hostNodeId: String,
    val mode: DesktopEyeMode,
    val previewToken: String,
    val argsSha256: String,
    val expiresAtMs: Long,
    val riskNotice: String,
)

internal data class DesktopEyeUiState(
    val isLoading: Boolean = false,
    val pendingPreview: DesktopEyePendingPreview? = null,
    val lastObservation: DesktopEyeObservation? = null,
    val errorMessage: String? = null,
    val lastCaptureBytes: ByteArray? = null,
)

internal const val ABEL_DESKTOP_EYE_SUMMARY_RISK_NOTICE =
    "只读摘要会读取当前桌面活动窗口的应用名、标题与窗口计数，不截取屏幕图像。"
internal const val ABEL_DESKTOP_EYE_CAPTURE_RISK_NOTICE =
    "单窗截图可能包含屏幕上的敏感内容；请确认当前窗口不含隐私信息，本次预览票据仅可执行一次。"
internal const val ABEL_DESKTOP_EYE_SINGLE_USE_NOTICE =
    "预览票据为单次使用，确认、取消或关闭后均需重新发起预览。"

/**
 * Pure-Kotlin approval state machine for DesktopEye. `ext.preview` and `ext.invoke` always run
 * separately, preview tokens are consumed locally before submission, and any non-capture result
 * clears previously rendered screenshot bytes.
 */
internal class AbelDesktopEyeController(
    private val extensionClient: AbelHostExtensionClient,
    private val nowMs: () -> Long = System::currentTimeMillis,
    executor: ExecutorService? = null,
    private val dispatch: (() -> Unit) -> Unit = { block -> block() },
) : AutoCloseable {
    private val ownsExecutor: Boolean = executor == null
    private val executor: ExecutorService = executor ?: Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "abel-desktop-eye").apply { isDaemon = true }
    }
    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(DesktopEyeUiState) -> Unit>()

    @Volatile
    private var stateValue: DesktopEyeUiState = DesktopEyeUiState()

    private var closed: Boolean = false
    private var lifecycleGeneration: Long = 0L
    private var previewGeneration: Long = 0L
    private var previewInFlight: Boolean = false
    private var confirmInFlight: Boolean = false

    val state: DesktopEyeUiState get() = stateValue

    fun addListener(listener: (DesktopEyeUiState) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: (DesktopEyeUiState) -> Unit) {
        listeners.remove(listener)
    }

    fun requestPreview(hostNodeId: String, mode: String): Boolean {
        val parsed = DesktopEyeMode.fromWire(mode)
        if (parsed == null) {
            val snapshot = synchronized(lock) {
                if (closed) return false
                stateValue = stateValue.copy(errorMessage = "不支持的桌面观测模式。")
                stateValue
            }
            deliver(snapshot)
            return false
        }
        return requestPreview(hostNodeId, parsed)
    }

    fun requestPreview(hostNodeId: String, mode: DesktopEyeMode): Boolean {
        val host = hostNodeId.trim()
        val lifecycle: Long
        val previewGenerationLocal: Long
        val snapshot: DesktopEyeUiState
        synchronized(lock) {
            if (closed || stateValue.isLoading) return false
            if (host.isEmpty()) {
                stateValue = stateValue.copy(errorMessage = "请先连接并选择已配对的电脑主机。")
                snapshot = stateValue
                lifecycle = -1L
                previewGenerationLocal = -1L
            } else {
                lifecycle = lifecycleGeneration
                previewGenerationLocal = ++previewGeneration
                previewInFlight = true
                stateValue = stateValue.copy(
                    isLoading = true,
                    pendingPreview = null,
                    errorMessage = null,
                )
                snapshot = stateValue
            }
        }
        deliver(snapshot)
        if (lifecycle < 0L) return false
        val accepted = submitExecutor {
            requestPreviewInternal(host, mode, lifecycle, previewGenerationLocal)
        }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed || lifecycle != lifecycleGeneration) return@synchronized null
                previewInFlight = false
                stateValue = stateValue.copy(
                    isLoading = confirmInFlight,
                    errorMessage = "无法提交桌面观测预览，请稍后重试。",
                )
                stateValue
            }
            if (reset != null) deliver(reset)
        }
        return accepted
    }

    fun cancelPendingPreview(): Boolean {
        val snapshot: DesktopEyeUiState
        synchronized(lock) {
            if (closed) return false
            val hadPending = stateValue.pendingPreview != null
            val hadPreviewInFlight = previewInFlight
            if (!hadPending && !hadPreviewInFlight) return false
            previewGeneration++
            previewInFlight = false
            stateValue = stateValue.copy(
                isLoading = confirmInFlight,
                pendingPreview = null,
                errorMessage = null,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
        return true
    }

    fun confirmPendingPreview(): Boolean {
        val pending: DesktopEyePendingPreview
        val lifecycle: Long
        val snapshot: DesktopEyeUiState
        synchronized(lock) {
            if (closed || stateValue.isLoading) return false
            pending = stateValue.pendingPreview ?: return false
            lifecycle = lifecycleGeneration
            confirmInFlight = true
            stateValue = stateValue.copy(
                isLoading = true,
                pendingPreview = null,
                errorMessage = null,
            )
            snapshot = stateValue
        }
        deliver(snapshot)
        val accepted = submitExecutor { confirmInternal(pending, lifecycle) }
        if (!accepted) {
            val reset = synchronized(lock) {
                if (closed || lifecycle != lifecycleGeneration) return@synchronized null
                confirmInFlight = false
                stateValue = stateValue.copy(
                    isLoading = previewInFlight,
                    errorMessage = "无法提交桌面观测执行，请稍后重试。",
                )
                stateValue
            }
            if (reset != null) deliver(reset)
        }
        return accepted
    }

    /**
     * Clears pending approval and rendered capture bytes, then advances the lifecycle generation so
     * any in-flight preview/invoke callback is ignored instead of repopulating the closed dialog.
     */
    fun clearAndClose() {
        val snapshot = synchronized(lock) {
            lifecycleGeneration++
            previewGeneration++
            previewInFlight = false
            confirmInFlight = false
            stateValue = DesktopEyeUiState()
            stateValue
        }
        deliver(snapshot)
    }

    override fun close() {
        val snapshot: DesktopEyeUiState
        synchronized(lock) {
            if (closed) return
            closed = true
            lifecycleGeneration++
            previewGeneration++
            previewInFlight = false
            confirmInFlight = false
            stateValue = DesktopEyeUiState()
            snapshot = stateValue
        }
        deliver(snapshot)
        listeners.clear()
        if (ownsExecutor) {
            try {
                executor.shutdownNow()
            } catch (_: Exception) {
                // Best-effort executor shutdown.
            }
        }
    }

    private fun requestPreviewInternal(
        hostNodeId: String,
        mode: DesktopEyeMode,
        lifecycle: Long,
        previewGenerationLocal: Long,
    ) {
        val input = linkedMapOf<String, Any?>("mode" to mode.wire)
        var previewError: String? = null
        val preview: AbelExtensionPreview? = try {
            extensionClient.previewExtensionInvoke(
                hostNodeId = hostNodeId,
                extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                input = input,
            )
        } catch (e: AbelTunnelException) {
            previewError = e.message?.takeIf { it.isNotBlank() } ?: extensionFriendlyMessage(e.errorCode)
            null
        } catch (_: Exception) {
            previewError = "桌面观测预览失败，请稍后重试。"
            null
        }
        val snapshot = synchronized(lock) {
            if (closed || lifecycle != lifecycleGeneration || previewGenerationLocal != previewGeneration) {
                return@synchronized null
            }
            previewInFlight = false
            if (preview == null) {
                stateValue = stateValue.copy(
                    isLoading = confirmInFlight,
                    pendingPreview = null,
                    errorMessage = previewError ?: "桌面观测预览失败，请稍后重试。",
                )
            } else if (preview.expiresAtMs <= nowMs()) {
                stateValue = stateValue.copy(
                    isLoading = confirmInFlight,
                    pendingPreview = null,
                    errorMessage = "预览票据已过期，请重新发起预览。",
                )
            } else {
                stateValue = stateValue.copy(
                    isLoading = confirmInFlight,
                    pendingPreview = DesktopEyePendingPreview(
                        hostNodeId = hostNodeId,
                        mode = mode,
                        previewToken = preview.previewToken,
                        argsSha256 = preview.argsSha256,
                        expiresAtMs = preview.expiresAtMs,
                        riskNotice = riskNoticeFor(mode),
                    ),
                    errorMessage = null,
                )
            }
            stateValue
        }
        if (snapshot != null) deliver(snapshot)
    }

    private fun confirmInternal(pending: DesktopEyePendingPreview, lifecycle: Long) {
        val input = linkedMapOf<String, Any?>("mode" to pending.mode.wire)
        val observation: DesktopEyeObservation = try {
            val result = extensionClient.invokeExtension(
                hostNodeId = pending.hostNodeId,
                extId = AbelTunnelProtocol.EXT_ID_DESKTOP_EYE,
                input = input,
                previewToken = pending.previewToken,
                effectTier = EffectTier.GATED,
            )
            parseDesktopEyeOutput(result.output)
        } catch (e: AbelTunnelException) {
            DesktopEyeObservation.Error(
                errorCode = e.errorCode,
                message = e.message?.takeIf { it.isNotBlank() } ?: extensionFriendlyMessage(e.errorCode),
            )
        } catch (_: Exception) {
            DesktopEyeObservation.Error(
                errorCode = AbelTunnelErrors.INVALID_REQUEST,
                message = "桌面观测执行失败，请稍后重试。",
            )
        }
        val snapshot = synchronized(lock) {
            if (closed || lifecycle != lifecycleGeneration) return@synchronized null
            confirmInFlight = false
            val captureBytes = (observation as? DesktopEyeObservation.Capture)?.imageBytes?.copyOf()
            stateValue = stateValue.copy(
                isLoading = previewInFlight,
                pendingPreview = null,
                lastObservation = observation,
                errorMessage = when (observation) {
                    is DesktopEyeObservation.Error -> observation.message
                    else -> null
                },
                lastCaptureBytes = captureBytes,
            )
            stateValue
        }
        if (snapshot != null) deliver(snapshot)
    }

    private fun riskNoticeFor(mode: DesktopEyeMode): String = when (mode) {
        DesktopEyeMode.SUMMARY -> ABEL_DESKTOP_EYE_SUMMARY_RISK_NOTICE
        DesktopEyeMode.CAPTURE -> ABEL_DESKTOP_EYE_CAPTURE_RISK_NOTICE
    }

    private fun submitExecutor(block: () -> Unit): Boolean = try {
        executor.execute(block)
        true
    } catch (_: RejectedExecutionException) {
        false
    } catch (_: Exception) {
        false
    }

    private fun deliver(snapshot: DesktopEyeUiState) {
        try {
            dispatch {
                listeners.forEach { listener ->
                    try {
                        listener(snapshot)
                    } catch (_: Exception) {
                        // A listener failure must not break controller state transitions.
                    }
                }
            }
        } catch (_: Exception) {
            // Dispatch failures are isolated from background execution.
        }
    }
}
