package org.mobileagent.v2.app

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.View
import android.view.MotionEvent
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.mobileagent.v2.app.tool.approval.ApprovalHardwareTier
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalBinding
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalCredential
import org.mobileagent.v2.app.tool.approval.HighRiskApprovalWaitGate
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceActivityState
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceAttempt
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceAttemptKey
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceChallengeBinding
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceEntry
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoicePhase
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceRejection
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSubscription
import org.mobileagent.v2.app.tool.approval.voice.ApprovalVoiceSystemAuthPermit
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsThemeController
import org.mobileagent.v2.spi.ActionProposal

/** The approval task is separate from the app and returns to whichever task was in front. */
class L2ApprovalActivity : Activity() {
    private var request: PendingRequest? = null
    private var cancellation: CancellationSignal? = null
    private var approvalResult: L2ApprovalResult? = null
    private var highRiskRequest: PendingHighRiskRequest? = null
    private var highRiskResult: HighRiskApprovalCredential? = null
    private var closing = false
    private var biometricInFlight: Boolean = false
    private var voiceAttempt: ApprovalVoiceAttempt? = null
    private var voiceStateSubscription: ApprovalVoiceSubscription? = null
    private var voicePermit: ApprovalVoiceSystemAuthPermit? = null
    private var voiceViews: VoiceGateViews? = null
    private var voiceEmergencyListener: (() -> Unit)? = null
    private val voiceWorker: ExecutorService = Executors.newSingleThreadExecutor()
    private val voiceHandler: Handler = Handler(Looper.getMainLooper())
    private var voiceTick: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val current = pending.get()
        val highRisk = pendingHighRisk.get()
        if (highRisk != null && highRisk.binding.callId == intent.getStringExtra(EXTRA_CALL_ID) &&
            highRisk.isLive() && highRisk.owner == null
        ) {
            highRiskRequest = highRisk
            highRisk.owner = this
            renderHighRisk(highRisk)
            return
        }
        if (current == null || current.proposal.actionId != intent.getStringExtra(EXTRA_ACTION_ID) ||
            !current.isLive() || current.owner != null) {
            finishAndRemoveTask()
            return
        }
        request = current
        current.owner = this
        render(current)
    }

    private data class VoiceGateViews(
        val code: TextView,
        val status: TextView,
        val remaining: TextView,
        val record: Button,
        val biometric: Button,
    )

    private fun renderVoiceGate(
        attempt: ApprovalVoiceAttempt,
        title: String,
        onBiometric: () -> Unit,
    ) {
        voiceAttempt = attempt
        val emergencyListener: () -> Unit = { voiceHandler.post { closeVoiceApproval() } }
        voiceEmergencyListener = emergencyListener
        EmergencyStopBus.GLOBAL.addListener(emergencyListener)
        val palette = MarsThemeController(this).palette(resources.configuration)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(20)
            setPadding(padding, padding, padding, padding)
        }
        layout.addView(TextView(this).apply {
            text = title
            textSize = 22f
            setTextColor(palette.textPrimary)
        }, LinearLayout.LayoutParams(-1, -2))
        val code = TextView(this).apply {
            textSize = 36f
            typeface = Typeface.MONOSPACE
            setTextColor(palette.textPrimary)
            setTextIsSelectable(false)
            isLongClickable = false
            isFocusable = false
            contentDescription = null
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_NONE
        }
        layout.addView(code, LinearLayout.LayoutParams(-1, -2))
        val remaining = TextView(this).apply {
            textSize = 16f
            setTextColor(palette.textSecondary)
        }
        layout.addView(remaining, LinearLayout.LayoutParams(-1, -2))
        val status = TextView(this).apply {
            textSize = 16f
            setTextColor(palette.textSecondary)
        }
        layout.addView(status, LinearLayout.LayoutParams(-1, -2))
        val record = Button(this).apply {
            text = "开始录音"
            minHeight = dp(52)
            setOnClickListener { recordVoiceChallenge(attempt) }
        }
        layout.addView(record, LinearLayout.LayoutParams(-1, -2))
        val biometric = Button(this).apply {
            text = "继续系统认证"
            minHeight = dp(52)
            isEnabled = false
            setOnClickListener { onBiometric() }
        }
        layout.addView(biometric, LinearLayout.LayoutParams(-1, -2))
        layout.addView(Button(this).apply {
            text = "取消"
            minHeight = dp(52)
            setOnClickListener { closeVoiceApproval() }
        }, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(palette.bgCanvas)
            addView(layout)
        })
        voiceViews = VoiceGateViews(code, status, remaining, record, biometric)
        voiceStateSubscription = attempt.observeState { state ->
            voiceHandler.post { updateVoiceGate(attempt, state) }
        }
        startVoiceCountdown(attempt)
    }

    private fun updateVoiceGate(attempt: ApprovalVoiceAttempt, state: ApprovalVoiceActivityState) {
        if (closing || voiceAttempt !== attempt) return
        val views = voiceViews ?: return
        val digits = if (state.phase == ApprovalVoicePhase.LISTENING) attempt.challengeDigits() else null
        views.code.text = digits?.concatToString() ?: "••••••"
        digits?.fill('\u0000')
        views.remaining.text = "剩余 ${state.remainingMillis / 1_000} 秒"
        views.status.text = voicePhaseText(state.phase, state.rejection)
        views.record.isEnabled = state.phase == ApprovalVoicePhase.LISTENING && attempt.isLive()
        views.record.text = if (state.attemptIndex == 1) "换码后重试录音" else "开始录音"
        views.biometric.isEnabled = state.phase == ApprovalVoicePhase.READY && attempt.isLive()
        if (state.phase == ApprovalVoicePhase.REJECTED) {
            cancellation?.cancel()
            highRiskRequest?.waitGate?.cancel()
            request?.closed?.countDown()
        }
        if (state.phase != ApprovalVoicePhase.REJECTED && !attempt.isLive()) closeVoiceApproval()
    }

    private fun voicePhaseText(phase: ApprovalVoicePhase, rejection: ApprovalVoiceRejection?): String = when {
        phase == ApprovalVoicePhase.REJECTED -> "前置核验拒绝 · ${rejection?.name ?: ApprovalVoiceRejection.DEPENDENCY_FAILURE.name}"
        phase == ApprovalVoicePhase.PREPARING -> "正在准备离线核验"
        phase == ApprovalVoicePhase.LISTENING -> "等待采集口令语音"
        phase == ApprovalVoicePhase.VERIFYING -> "正在离线核验"
        phase == ApprovalVoicePhase.READY -> "前置核验通过"
        phase == ApprovalVoicePhase.AUTH_STARTED -> "正在进入系统认证"
        else -> "等待前置核验"
    }

    private fun recordVoiceChallenge(attempt: ApprovalVoiceAttempt) {
        val binding: ApprovalVoiceChallengeBinding = attempt.challengeBinding() ?: return
        val views = voiceViews ?: return
        views.record.isEnabled = false
        voiceWorker.execute {
            val accepted = runCatching { attempt.record(binding) }.getOrDefault(false)
            voiceHandler.post {
                if (voiceAttempt === attempt && !closing && !accepted && attempt.isLive()) {
                    views.status.text = "采集未完成 · ${ApprovalVoiceRejection.MICROPHONE_UNAVAILABLE.name}"
                    views.record.isEnabled = attempt.state().phase == ApprovalVoicePhase.LISTENING
                }
            }
        }
    }

    private fun startVoiceCountdown(attempt: ApprovalVoiceAttempt) {
        val tick = object : Runnable {
            override fun run() {
                if (closing || voiceAttempt !== attempt) return
                updateVoiceGate(attempt, attempt.state())
                if (attempt.isLive()) voiceHandler.postDelayed(this, 250L)
            }
        }
        voiceTick = tick
        voiceHandler.post(tick)
    }

    private fun closeVoiceApproval() {
        biometricInFlight = false
        voiceAttempt?.cancel()
        voiceTick?.let(voiceHandler::removeCallbacks)
        voiceTick = null
        voiceStateSubscription?.close()
        voiceStateSubscription = null
        voiceEmergencyListener?.let(EmergencyStopBus.GLOBAL::removeListener)
        voiceEmergencyListener = null
        voicePermit = null
        voiceViews?.code?.text = ""
        voiceViews = null
        cancellation?.cancel()
        highRiskRequest?.waitGate?.cancel()
        request?.let { if (pending.get() === it) close(null) }
        if (highRiskRequest != null) closeHighRisk(null)
    }

    private fun renderHighRisk(current: PendingHighRiskRequest) {
        current.voiceAttempt?.let { attempt ->
            renderVoiceGate(attempt, "高危操作语音前置核验") { startHighRiskBiometric(current) }
            return
        }
        val palette = MarsThemeController(this).palette(resources.configuration)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(16)
            setPadding(padding, padding, padding, padding)
        }
        val detail = TextView(this).apply {
            text = "确认高危工具操作\n工具：${current.binding.toolName}\n目标摘要：${current.targetSummary}\n调用摘要：${current.binding.argsSha256.take(16)}"
            textSize = 18f
            setTextColor(palette.textPrimary)
        }
        layout.addView(detail, LinearLayout.LayoutParams(-1, -2))
        layout.addView(Button(this).apply {
            text = "指纹/锁屏密码确认签发"
            minHeight = dp(52)
            filterTouchesWhenObscured = true
            var touchDown = false
            setOnTouchListener { view, event ->
                val obscured = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
                val tool = event.getToolType(0)
                val local = event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                    event.device?.isVirtual == false && event.flags and obscured == 0 &&
                    (tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS)
                val inside = event.x >= 0 && event.x < view.width && event.y >= 0 && event.y < view.height
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> touchDown = local && inside && hasWindowFocus()
                    MotionEvent.ACTION_MOVE -> if (!local || !inside) touchDown = false
                    MotionEvent.ACTION_UP -> {
                        val confirmed = touchDown && local && inside && hasWindowFocus()
                        touchDown = false
                        if (confirmed) startHighRiskBiometric(current)
                    }
                    else -> touchDown = false
                }
                view.isPressed = touchDown
                true
            }
        }, LinearLayout.LayoutParams(-1, -2))
        layout.addView(Button(this).apply {
            text = "拒绝"
            minHeight = dp(52)
            setOnClickListener { closeHighRisk(null) }
        }, LinearLayout.LayoutParams(-1, -2))
        setContentView(ScrollView(this).apply { setBackgroundColor(palette.bgCanvas); addView(layout) })
    }

    private fun startHighRiskBiometric(current: PendingHighRiskRequest) {
        if (closing) return
        if (biometricInFlight || cancellation != null) return
        if (!current.isLive()) return closeHighRisk(null)
        if (!authorizeVoicePrompt(current.voiceAttempt, current.voiceRequestKey)) return closeHighRisk(null)
        val signal = CancellationSignal()
        cancellation = signal
        try {
            val crypto = current.signer.newCryptoObject()
            val promptBuilder = BiometricPrompt.Builder(this)
                .setTitle("签发本次高危工具操作")
                .setSubtitle("请使用指纹/强生物识别或系统锁屏密码确认")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                promptBuilder.setAllowedAuthenticators(L2PromptPolicy.ALLOWED_AUTHENTICATORS)
                    .setConfirmationRequired(L2PromptPolicy.CONFIRMATION_REQUIRED)
            } else {
                @Suppress("DEPRECATION")
                promptBuilder.setDeviceCredentialAllowed(true)
            }
            if (!current.isLive() || !voicePermitIsLive(current.voiceAttempt)) return closeHighRisk(null)
            biometricInFlight = true
            promptBuilder.build().authenticate(crypto, signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    biometricInFlight = false
                    if (closing || !current.isLive() || !voicePermitIsLive(current.voiceAttempt)) return closeHighRisk(null)
                    val credential = runCatching {
                        runVoiceSigning(current.voiceAttempt, current.voiceRequestKey) {
                            val token = current.signer.signHighRiskAuthenticated(result, crypto, current.binding)
                            current.signatureAuthorized = true
                            HighRiskApprovalCredential(
                                binding = current.binding,
                                token = token,
                                hardwareTier = ApprovalHardwareTier.STRONGBOX,
                                hardwareMetadata = mapOf("attestation_tier" to current.signer.attestationTier),
                            )
                        }
                    }.getOrNull()
                    closeHighRisk(credential)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    biometricInFlight = false
                    closeHighRisk(null)
                }
            })
        } catch (_: Exception) {
            closeHighRisk(null)
        }
    }

    private fun closeHighRisk(result: HighRiskApprovalCredential?) {
        if (closing) return
        closing = true
        biometricInFlight = false
        highRiskResult = result
        cancellation?.cancel()
        highRiskRequest?.waitGate?.complete(result)
        finishAndRemoveTask()
    }

    private fun render(current: PendingRequest) {
        current.voiceAttempt?.let { attempt ->
            renderVoiceGate(attempt, "操作语音前置核验") { startBiometric(current) }
            return
        }
        val palette = MarsThemeController(this).palette(resources.configuration)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val padding = dp(16)
            setPadding(padding, padding, padding, padding)
        }
        val details = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = MarsLegacyPanelStyler.rounded(this@L2ApprovalActivity, palette.bgSurface, palette.dropdownColors().fieldBorder, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        layout.addView(details, LinearLayout.LayoutParams(-1, -2))
        fun detail(label: String, value: String) {
            details.addView(TextView(this).apply {
                text = "$label\n$value"
                textSize = 17f
                setTextColor(palette.textSecondary)
                setPadding(0, dp(8), 0, 0)
            })
        }
        details.addView(TextView(this).apply {
            text = if (current.checkoutSummary == null) "确认高危操作" else "核对订单"
            contentDescription = APPROVAL_WINDOW_MARKER
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(palette.textPrimary)
        })
        current.checkoutSummary?.let { summary ->
            details.addView(TextView(this).apply {
                text = highlightedCheckoutText(summary, palette)
                textSize = 20f
                setTextColor(palette.textPrimary)
                background = MarsLegacyPanelStyler.rounded(this@L2ApprovalActivity, palette.surfaceElevated, palette.accentWarning, 14, 1.25f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
            }, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(10)
            })
        }
        current.gate2Reason?.takeUnless { it == current.checkoutSummary }?.let { detail("审批原因", it) }
        detail("目标包名", current.packageName)
        detail("动作类型", current.proposal.actionKind.name)
        detail("目标控件", current.targetText.ifBlank { "（无原文）" })
        current.proposal.text?.let { detail("文本载荷", it) }
        detail("actionId", current.proposal.actionId)
        detail("actionSpecHash", current.actionSpecHash.take(16))
        detail("密钥等级", current.signer.attestationTier)
        layout.addView(Button(this).apply {
            text = if (current.checkoutSummary == null) "指纹/锁屏密码确认签发" else "$ALLOW_ORDER（指纹/锁屏密码）"
            backgroundTintList = null
            background = MarsLegacyPanelStyler.ripple(
                palette, MarsLegacyPanelStyler.rounded(this@L2ApprovalActivity, palette.accentPrimary, palette.accentPrimary, 14),
            )
            setTextColor(palette.onFill)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(52)
            // Only a local touchscreen release can open the system prompt. ACTION_CLICK,
            // keyboard actions and injected virtual gestures have no signing callback.
            filterTouchesWhenObscured = true
            var touchDown = false
            setOnTouchListener { view, event ->
                val flags = MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
                val tool = event.getToolType(0)
                val local = event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                    event.device?.isVirtual == false && event.flags and flags == 0 &&
                    (tool == MotionEvent.TOOL_TYPE_FINGER || tool == MotionEvent.TOOL_TYPE_STYLUS)
                val inside = event.x >= 0 && event.x < view.width && event.y >= 0 && event.y < view.height
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> touchDown = local && inside && hasWindowFocus()
                    MotionEvent.ACTION_MOVE -> if (!local || !inside) touchDown = false
                    MotionEvent.ACTION_UP -> {
                        val confirmed = touchDown && local && inside && hasWindowFocus()
                        touchDown = false
                        if (confirmed) startBiometric(current)
                    }
                    else -> touchDown = false
                }
                view.isPressed = touchDown
                true
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        layout.addView(Button(this).apply {
            text = if (current.checkoutSummary == null) "拒绝" else "取消"
            backgroundTintList = null
            background = MarsLegacyPanelStyler.ripple(
                palette, MarsLegacyPanelStyler.rounded(this@L2ApprovalActivity, palette.dangerFill, palette.dangerFill, 14),
            )
            setTextColor(palette.onFill)
            typeface = Typeface.DEFAULT_BOLD
            minHeight = dp(52)
            setOnClickListener { close(null) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        setContentView(ScrollView(this).apply {
            setBackgroundColor(palette.bgCanvas)
            setOnApplyWindowInsetsListener { view, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    view.setPadding(
                        insets.systemWindowInsetLeft,
                        insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight,
                        insets.systemWindowInsetBottom,
                    )
                }
                insets
            }
            addView(layout)
        })
    }

    private fun startBiometric(current: PendingRequest) {
        if (closing || biometricInFlight || cancellation != null) return
        if (!current.isLive()) return close(null)
        if (!authorizeVoicePrompt(current.voiceAttempt, current.voiceRequestKey)) return close(null)
        val signal = CancellationSignal()
        cancellation = signal
        try {
            val unavailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                getSystemService(BiometricManager::class.java)?.let {
                    L2PromptPolicy.unavailableReason(it.canAuthenticate(L2PromptPolicy.ALLOWED_AUTHENTICATORS))
                }
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                getSystemService(BiometricManager::class.java)?.let {
                    L2PromptPolicy.unavailableReason(it.canAuthenticate())
                }
            } else {
                null
            }
            if (unavailable != null) {
                Toast.makeText(this, L2SigningFailureClassifier.userFacingMessage(unavailable), Toast.LENGTH_LONG).show()
                close(L2ApprovalResult.refused(unavailable))
                return
            }
            val crypto = current.signer.newCryptoObject()
            val promptBuilder = BiometricPrompt.Builder(this)
                .setTitle("签发本次操作")
                .setSubtitle("请使用指纹/强生物识别或系统锁屏密码确认")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                promptBuilder
                    .setAllowedAuthenticators(L2PromptPolicy.ALLOWED_AUTHENTICATORS)
                    .setConfirmationRequired(L2PromptPolicy.CONFIRMATION_REQUIRED)
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                @Suppress("DEPRECATION")
                promptBuilder
                    .setConfirmationRequired(L2PromptPolicy.CONFIRMATION_REQUIRED)
                    .setDeviceCredentialAllowed(true)
            } else {
                promptBuilder.setNegativeButton("拒绝", mainExecutor) { _, _ ->
                    close(L2ApprovalResult.refused(L2SigningFailureClassifier.CODE_USER_CANCELED))
                }
            }
            if (!current.isLive() || !voicePermitIsLive(current.voiceAttempt)) return close(null)
            val prompt = promptBuilder.build()
            biometricInFlight = true
            prompt.authenticate(crypto, signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    biometricInFlight = false
                    if (closing || !current.isLive() || !voicePermitIsLive(current.voiceAttempt)) return close(null)
                    val outcome = try {
                        runVoiceSigning(current.voiceAttempt, current.voiceRequestKey) {
                            current.signer.signAuthenticated(result, crypto, current.proposal, current.actionSpecHash)
                                .also { current.signatureAuthorized = true }
                        }
                    } catch (error: Exception) {
                        val reason = L2SigningFailureClassifier.sanitize(error)
                        if (reason == L2SigningFailureClassifier.CODE_KEY_INVALIDATED ||
                            reason == L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET
                        ) {
                            Toast.makeText(
                                this@L2ApprovalActivity,
                                L2SigningFailureClassifier.userFacingMessage(reason),
                                Toast.LENGTH_LONG,
                            ).show()
                        }
                        L2ApprovalResult.refused(reason)
                    }
                    close(outcome)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                    biometricInFlight = false
                    val reason = L2PromptPolicy.authErrorReason(errorCode)
                    if (reason == L2SigningFailureClassifier.CODE_DEVICE_CREDENTIAL_NOT_SET) {
                        Toast.makeText(
                            this@L2ApprovalActivity,
                            L2SigningFailureClassifier.userFacingMessage(reason),
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    close(L2ApprovalResult.refused(reason))
                }
            })
        } catch (error: InvalidatedL2SigningKey) {
            val reason = L2SigningFailureClassifier.sanitize(error)
            Toast.makeText(this, L2SigningFailureClassifier.userFacingMessage(reason), Toast.LENGTH_LONG).show()
            close(L2ApprovalResult.refused(reason))
        } catch (error: MissingDeviceCredentialException) {
            val reason = L2SigningFailureClassifier.sanitize(error)
            Toast.makeText(this, L2SigningFailureClassifier.userFacingMessage(reason), Toast.LENGTH_LONG).show()
            close(L2ApprovalResult.refused(reason))
        } catch (error: StrongBoxRequiredException) {
            val reason = L2SigningFailureClassifier.sanitize(error)
            Toast.makeText(this, L2SigningFailureClassifier.userFacingMessage(reason), Toast.LENGTH_LONG).show()
            close(L2ApprovalResult.refused(reason))
        } catch (error: Exception) {
            close(L2ApprovalResult.refused(L2SigningFailureClassifier.sanitize(error)))
        }
    }

    private fun authorizeVoicePrompt(attempt: ApprovalVoiceAttempt?, requestKey: ApprovalVoiceAttemptKey?): Boolean {
        if (attempt == null) return requestKey == null
        if (!attempt.isVoiceGateEnabled() || requestKey == null || !attempt.isLive()) return false
        val issued = attempt.authorizeSystemPrompt() ?: return false
        voicePermit = issued
        return attempt.isLive() && voicePermit === issued
    }

    private fun voicePermitIsLive(attempt: ApprovalVoiceAttempt?): Boolean =
        attempt == null || (attempt.isLive() && voicePermit != null)

    private fun <T : Any> runVoiceSigning(
        attempt: ApprovalVoiceAttempt?,
        requestKey: ApprovalVoiceAttemptKey?,
        signing: () -> T,
    ): T? {
        if (attempt == null) return if (requestKey == null) signing() else null
        val key = requestKey ?: return null
        val sessionId = attempt.sessionId() ?: return null
        val permit = voicePermit ?: return null
        return permit.consumeAndRunBeforeSigning(key, sessionId, signing)
    }

    private fun close(result: L2ApprovalResult?) {
        if (closing) return
        closing = true
        biometricInFlight = false
        approvalResult = result
        cancellation?.cancel()
        finishAndRemoveTask()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        if (voiceAttempt != null) closeVoiceApproval() else close(null)
    }

    override fun onUserLeaveHint() {
        if (voiceAttempt != null && !closing) closeVoiceApproval()
        super.onUserLeaveHint()
    }

    override fun onStop() {
        if (voiceAttempt != null && !closing) closeVoiceApproval()
        super.onStop()
    }

    override fun onDestroy() {
        closing = true
        biometricInFlight = false
        val requestWasLive: Boolean = request?.isLive() == true
        val highRiskWasLive: Boolean = highRiskRequest?.isLive() == true
        cancellation?.cancel()
        voiceTick?.let(voiceHandler::removeCallbacks)
        voiceTick = null
        voiceStateSubscription?.close()
        voiceStateSubscription = null
        voiceEmergencyListener?.let(EmergencyStopBus.GLOBAL::removeListener)
        voiceEmergencyListener = null
        voiceAttempt?.cancel()
        voiceAttempt = null
        voicePermit = null
        voiceViews?.code?.text = ""
        voiceViews = null
        voiceWorker.shutdownNow()
        super.onDestroy()
        request?.let { current ->
            current.owner = null
            if (requestWasLive) current.result = approvalResult
            // The worker may now recapture the task restored under the approval window.
            current.closed.countDown()
        }
        highRiskRequest?.let { current ->
            current.owner = null
            if (highRiskWasLive) current.waitGate.complete(highRiskResult) else current.waitGate.cancel()
        }
    }

    private class PendingRequest(
        val signer: AndroidBiometricTokenSigner,
        val proposal: ActionProposal,
        val packageName: String,
        val targetText: String,
        val actionSpecHash: String,
        val deadlineNanos: Long,
        val checkoutSummary: String?,
        val gate2Reason: String?,
        val voiceAttempt: ApprovalVoiceAttempt?,
        val voiceRequestKey: ApprovalVoiceAttemptKey?,
    ) {
        @Volatile
        var signatureAuthorized: Boolean = false
        val closed = CountDownLatch(1)
        var owner: L2ApprovalActivity? = null // Main thread only.
        var result: L2ApprovalResult? = null // Published by closed.countDown().
        fun isLive() = pending.get() === this && SystemClock.elapsedRealtimeNanos() < deadlineNanos &&
            !EmergencyStopBus.GLOBAL.isKilled() &&
            (voiceAttempt == null || voiceAttempt.isLive() || signatureAuthorized)
    }

    private class PendingHighRiskRequest(
        val signer: AndroidBiometricTokenSigner,
        val binding: HighRiskApprovalBinding,
        val targetSummary: String,
        val deadlineNanos: Long,
        val voiceAttempt: ApprovalVoiceAttempt?,
        val voiceRequestKey: ApprovalVoiceAttemptKey?,
    ) {
        @Volatile
        var signatureAuthorized: Boolean = false
        val waitGate = HighRiskApprovalWaitGate()
        var owner: L2ApprovalActivity? = null
        fun isLive(): Boolean = pendingHighRisk.get() === this &&
            SystemClock.elapsedRealtimeNanos() < deadlineNanos && !EmergencyStopBus.GLOBAL.isKilled() &&
            (voiceAttempt == null || voiceAttempt.isLive() || signatureAuthorized)
    }

    companion object {
        internal const val APPROVAL_WINDOW_MARKER = "v2-local-l2-approval"
        private const val EXTRA_ACTION_ID = "action_id"
        private const val EXTRA_CALL_ID = "call_id"
        private val pending = AtomicReference<PendingRequest?>()
        private val pendingHighRisk = AtomicReference<PendingHighRiskRequest?>()

        /** Only opaque request identifiers cross the Activity boundary. */
        internal fun safeLaunchExtras(actionId: String? = null, callId: String? = null): Map<String, String> =
            when {
                actionId != null && callId == null -> mapOf(EXTRA_ACTION_ID to actionId)
                callId != null && actionId == null -> mapOf(EXTRA_CALL_ID to callId)
                else -> emptyMap()
            }

        /** A null or token-less result instructs the orchestrator to abort this action's pending ledger row. */
        fun await(
            activity: Activity,
            signer: AndroidBiometricTokenSigner,
            proposal: ActionProposal,
            packageName: String,
            targetText: String,
            actionSpecHash: String,
            timeoutMillis: Long = 120_000L,
            launcher: Context = Mode1AccessibilityService.current ?: activity,
            checkoutSummary: String? = null,
            gate2Reason: String? = null,
            voiceAttempt: ApprovalVoiceAttempt? = null,
        ): L2ApprovalResult? {
            check(Looper.myLooper() !== Looper.getMainLooper())
            require(timeoutMillis in 1..120_000)
            val now = SystemClock.elapsedRealtimeNanos()
            val deadline = minOf(proposal.monotonicDeadlineNanos, now + TimeUnit.MILLISECONDS.toNanos(timeoutMillis))
            val current = PendingRequest(
                signer, proposal, packageName, targetText, actionSpecHash, deadline, checkoutSummary, gate2Reason,
                voiceAttempt,
                voiceAttempt?.let { ApprovalVoiceAttemptKey(ApprovalVoiceEntry.DURABLE_ACTION_LEDGER, proposal.actionId) },
            )
            if (!pending.compareAndSet(null, current)) return null
            val mainHandler = Handler(Looper.getMainLooper())
            val emergencyListener: () -> Unit = {
                current.closed.countDown()
                mainHandler.post { current.owner?.close(null) }
            }
            EmergencyStopBus.GLOBAL.addListener(emergencyListener)
            try {
                if (!current.isLive()) return null
                mainHandler.post {
                    val activityUnavailable = launcher === activity && (activity.isDestroyed || activity.isFinishing)
                    if (!current.isLive() || activityUnavailable) {
                        current.closed.countDown()
                    } else {
                        try {
                            launcher.startActivity(Intent(launcher, L2ApprovalActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                safeLaunchExtras(actionId = proposal.actionId).forEach { (key, value) -> putExtra(key, value) }
                            })
                        } catch (_: RuntimeException) {
                            current.closed.countDown()
                        }
                    }
                }
                val remaining = deadline - SystemClock.elapsedRealtimeNanos()
                return if (current.closed.await(remaining, TimeUnit.NANOSECONDS) && current.isLive()) current.result else null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } finally {
                EmergencyStopBus.GLOBAL.removeListener(emergencyListener)
                pending.compareAndSet(current, null)
                mainHandler.post { current.owner?.close(null) }
            }
        }

        fun awaitHighRiskApproval(
            activity: Activity,
            signer: AndroidBiometricTokenSigner,
            binding: HighRiskApprovalBinding,
            timeoutMillis: Long = 120_000L,
            launcher: Context = activity,
            voiceAttempt: ApprovalVoiceAttempt? = null,
        ): HighRiskApprovalCredential? {
            check(Looper.myLooper() !== Looper.getMainLooper())
            require(timeoutMillis in 1..120_000)
            val bus = EmergencyStopBus.GLOBAL
            if (!binding.isValid() || bus.isKilled()) return null
            val remainingMs = (binding.deadlineMs - System.currentTimeMillis()).coerceAtLeast(0L)
            if (remainingMs == 0L) return null
            val deadline = SystemClock.elapsedRealtimeNanos() + TimeUnit.MILLISECONDS.toNanos(minOf(timeoutMillis, remainingMs))
            val current = PendingHighRiskRequest(
                signer,
                binding,
                "参数摘要 ${binding.argsSha256.take(16)}",
                deadline,
                voiceAttempt,
                voiceAttempt?.let { ApprovalVoiceAttemptKey(ApprovalVoiceEntry.HIGH_RISK_BINDING, binding.callId) },
            )
            if (!pendingHighRisk.compareAndSet(null, current)) return null
            val mainHandler = Handler(Looper.getMainLooper())
            val emergencyListener: () -> Unit = {
                current.waitGate.cancel()
                mainHandler.post {
                    current.owner?.closeHighRisk(null)
                }
            }
            bus.addListener(emergencyListener)
            try {
                if (!current.isLive() || activity.isDestroyed || activity.isFinishing) return null
                mainHandler.post {
                    if (!current.isLive() || activity.isDestroyed || activity.isFinishing) {
                        current.waitGate.cancel()
                    } else {
                        try {
                            launcher.startActivity(Intent(launcher, L2ApprovalActivity::class.java).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
                                safeLaunchExtras(callId = binding.callId).forEach { (key, value) -> putExtra(key, value) }
                            })
                        } catch (_: RuntimeException) {
                            current.waitGate.cancel()
                        }
                    }
                }
                val waitDeadline = System.nanoTime() + (deadline - SystemClock.elapsedRealtimeNanos()).coerceAtLeast(0L)
                val result = current.waitGate.await(waitDeadline) {
                    activity.isDestroyed || activity.isFinishing || bus.isKilled() || !current.isLive()
                }
                if (result == null || !current.isLive()) return null
                return result
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } finally {
                bus.removeListener(emergencyListener)
                pendingHighRisk.compareAndSet(current, null)
                mainHandler.post { current.owner?.closeHighRisk(null) }
            }
        }
    }
}
