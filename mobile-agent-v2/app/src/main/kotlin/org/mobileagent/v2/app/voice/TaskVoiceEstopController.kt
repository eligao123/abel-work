package org.mobileagent.v2.app.voice

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.auditTriggerSource
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.OrderState

/** Lifecycle owner for continuous voice E-stop. Platform capture is supplied by TaskRuntime. */
class TaskVoiceEstopController(
    private val matcher: VoiceEmergencyStopMatcher = VoiceEmergencyStopMatcher(),
    private val bus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val ledger: OrderAuditLedger,
    private val nowNanos: () -> Long = System::nanoTime,
    private val setSuppressProgressTts: (Boolean) -> Unit = {},
    private val setBadge: (VoiceEstopBadgeState) -> Unit = {},
    private val startGuard: ((String, (String, Long) -> Unit, (String) -> Unit) -> Boolean)? = null,
    private val stopGuard: () -> Unit = {},
    private val abortSession: (String?) -> Unit = {},
    private val onAudit: (Map<String, String>) -> Unit = {},
) {
    @Volatile private var state: OrderState? = null
    @Volatile private var sessionId: String? = null
    @Volatile private var active = false
    private val interactiveVoiceSources = mutableSetOf<String>()
    private val interactiveVoice: Boolean
        get() = synchronized(this) { interactiveVoiceSources.isNotEmpty() }
    @Volatile private var armed = false

    private val auditKillHook: (EmergencyStopSource) -> Unit = { source ->
            if (source != EmergencyStopSource.VOICE_ESTOP) {
                val snapshot = bus.snapshot()
                val audit = mapOf(
                    "trigger_source" to source.auditTriggerSource(),
                    "matched_phrase" to "",
                    "fsm_state" to (state?.name ?: "UNKNOWN"),
                    "response_latency_ms" to ((snapshot.latencyNanos ?: 0L) / 1_000_000L).toString(),
                )
                sessionId?.let { ledger.append(it, source.auditTriggerSource(), audit) }
                onAudit(audit)
            }
    }
    @Volatile private var auditHookRegistered = false

    @Synchronized
    fun onOrderStateChanged(state: OrderState?, sessionId: String?) {
        this.state = state
        this.sessionId = sessionId
        reconcile()
    }

    @Synchronized
    fun onMode1ActiveChanged(active: Boolean, state: OrderState?, sessionId: String?) {
        this.active = active
        this.state = state
        this.sessionId = sessionId
        if (active && !auditHookRegistered) {
            bus.addKillHook(auditKillHook)
            auditHookRegistered = true
        } else if (!active && auditHookRegistered) {
            bus.removeKillHook(auditKillHook)
            auditHookRegistered = false
        }
        reconcile()
    }

    @Synchronized
    fun onInteractiveVoiceChanged(source: String, active: Boolean) {
        if (active) interactiveVoiceSources += source else interactiveVoiceSources -= source
        reconcile()
    }

    @Synchronized
    fun onInteractiveVoiceChanged(active: Boolean) = onInteractiveVoiceChanged("default", active)

    fun onPartialImmediate(text: String, detectedAtNanos: Long = nowNanos()) {
        if ((!armed && !interactiveVoice) || bus.isKilled()) return
        val match = matcher.match(text) ?: return
        bus.triggerKill(EmergencyStopSource.VOICE_ESTOP, detectedAtNanos)
        val completion = nowNanos()
        val audit = mapOf(
            "trigger_source" to EmergencyStopSource.VOICE_ESTOP.auditTriggerSource(),
            "matched_phrase" to match.phrase,
            "fsm_state" to (state?.name ?: "UNKNOWN"),
            "response_latency_ms" to ((completion - detectedAtNanos).coerceAtLeast(0L) / 1_000_000L).toString(),
        )
        sessionId?.let { ledger.append(it, "VOICE_ESTOP", audit) }
        onAudit(audit)
        abortSession(sessionId)
        synchronized(this) { disarm(VoiceEstopBadgeState.DISARMED) }
    }

    @Synchronized
    fun onDegraded(reason: String) {
        if (armed) {
            stopGuard()
            armed = false
            setSuppressProgressTts(false)
            setBadge(VoiceEstopBadgeState.DEGRADED_OFFLINE)
        }
    }

    @Synchronized
    fun onInteractivePartial(text: String, detectedAtNanos: Long = nowNanos()) = onPartialImmediate(text, detectedAtNanos)

    private fun reconcile() {
        val isAutoControlState = state?.let(AUTO_CONTROL_STATES::contains) == true
        val shouldArm = active && isAutoControlState && !bus.isKilled()
        if (!shouldArm) {
            disarm(if (active && isAutoControlState) VoiceEstopBadgeState.DEGRADED_OFFLINE else VoiceEstopBadgeState.DISARMED)
        } else if (interactiveVoice) {
            if (armed) {
                stopGuard()
                armed = false
                setSuppressProgressTts(false)
            }
            setBadge(VoiceEstopBadgeState.ARMED_READY)
        } else if (!armed) {
            armed = startGuard?.invoke(sessionId.orEmpty(), ::onPartialImmediate, ::onDegraded) ?: true
            setSuppressProgressTts(armed)
            setBadge(if (armed) VoiceEstopBadgeState.ARMED_READY else VoiceEstopBadgeState.DEGRADED_OFFLINE)
        }
    }

    private fun disarm(badge: VoiceEstopBadgeState) {
        if (armed) stopGuard()
        armed = false
        setSuppressProgressTts(false)
        setBadge(badge)
    }

    companion object {
        private val AUTO_CONTROL_STATES = setOf(
            OrderState.S0_SELECT_APP, OrderState.S1_OPEN_APP_AND_STORE, OrderState.S2_SEARCH_AND_BROWSE,
            OrderState.S3_CART_AND_VERIFY, OrderState.S4_ENTER_CHECKOUT, OrderState.S5_SELECT_BEST_COUPON,
            OrderState.S6_VERIFY_ORDER_SUMMARY, OrderState.S7_CLICK_PAY_SEMANTIC_B, OrderState.S9_VERIFY_PAYMENT_RESULT,
        )
    }
}

enum class VoiceEstopBadgeState { DISARMED, ARMED_READY, DEGRADED_OFFLINE }
