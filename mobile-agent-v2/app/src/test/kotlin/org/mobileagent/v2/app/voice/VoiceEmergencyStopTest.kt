package org.mobileagent.v2.app.voice

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.order.OrderAuditLedger
import org.mobileagent.v2.app.order.ControlledOrderFsm
import org.mobileagent.v2.app.order.MemoryOrderAppRegistryStore
import org.mobileagent.v2.app.order.OrderAppRegistry
import org.mobileagent.v2.app.order.OrderSession
import org.mobileagent.v2.app.order.OrderState

class VoiceEmergencyStopTest {
    @Test
    fun streamingPhrasesAndPhoneticVariantsMatchImmediately() {
        val matcher = VoiceEmergencyStopMatcher()
        listOf("急停", "别动", "停下", "停止", "停一下", "别点了", "几停", "别懂", "听下", "听一下", "别垫了").forEach {
            assertNotNull(matcher.match(it), it)
            matcher.reset()
        }
    }

    @Test
    fun casualAndExcludedTextDoesNotMatch() {
        val matcher = VoiceEmergencyStopMatcher()
        listOf("附近停车场", "暂停营业", "帮我听一下这首歌", "美团点杯生椰拿铁", "不停", "停电", "我想听一下", "听一下这首歌").forEach {
            assertNull(matcher.match(it), it)
        }
    }

    @Test
    fun progressivePartialsDebounceOneTriggerAndAudit() {
        var now = 1000L
        val bus = EmergencyStopBus { now * 1_000_000 }
        val ledger = OrderAuditLedger()
        val controller = TaskVoiceEstopController(
            matcher = VoiceEmergencyStopMatcher(nowMs = { now }), bus = bus, ledger = ledger,
            nowNanos = { now * 1_000_000 },
        )
        controller.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "session")
        controller.onPartialImmediate("别动", 1_000_000_000)
        now += 100
        controller.onPartialImmediate("别动啊", 1_100_000_000)
        controller.onPartialImmediate("别动停下", 1_100_000_000)
        assertEquals(EmergencyStopSource.VOICE_ESTOP, bus.snapshot().source)
        assertEquals(1, ledger.readAll().size)
        assertEquals("别动", ledger.readAll().single().fields["matched_phrase"])
    }

    @Test
    fun lifecycleArmsOnlyInAutomaticStatesAndS8ForbidsApproval() {
        var badge = VoiceEstopBadgeState.DISARMED
        val controller = TaskVoiceEstopController(
            ledger = OrderAuditLedger(), setBadge = { badge = it },
        )
        controller.onMode1ActiveChanged(true, OrderState.S0_SELECT_APP, "s")
        assertEquals(VoiceEstopBadgeState.ARMED_READY, badge)
        controller.onOrderStateChanged(OrderState.S8_APPROVAL_STOP, "s")
        assertEquals(VoiceEstopBadgeState.DISARMED, badge)
        listOf("确认支付", "同意", "好的", "付款", "买吧", "确认").forEach {
            assertEquals(S8VoiceDecision.FORBIDDEN_APPROVAL, S8VoiceActionPolicy.decide(it))
        }
        listOf("取消", "拒绝", "急停").forEach {
            assertEquals(S8VoiceDecision.CANCEL_OR_ESTOP, S8VoiceActionPolicy.decide(it))
        }
    }

    @Test
    fun deadSilenceFramesDegradeWithoutThrowing() {
        val monitor = VoiceEstopAudioHealthMonitor(deadFrameLimit = 2)
        assertNull(monitor.onPcmFrame(shortArrayOf(0, 0)))
        assertEquals("AUDIO_SILENCE", monitor.onPcmFrame(shortArrayOf(0)))
        assertFalse(EmergencyStopBus().isKilled())
    }

    @Test
    fun missingPermissionAndCaptureDegradationLeaveOrderAndOtherStopsAvailable() {
        val bus = EmergencyStopBus()
        val ledger = OrderAuditLedger()
        var badge = VoiceEstopBadgeState.DISARMED
        val controller = TaskVoiceEstopController(
            bus = bus,
            ledger = ledger,
            startGuard = { _, _, degraded -> degraded("RECORD_AUDIO_PERMISSION"); false },
            setBadge = { badge = it },
        )
        controller.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "session")
        assertEquals(VoiceEstopBadgeState.DEGRADED_OFFLINE, badge)
        assertFalse(bus.isKilled())
        val fsm = ControlledOrderFsm(OrderAppRegistry(MemoryOrderAppRegistryStore()))
        val order = OrderSession(id = "order", state = OrderState.S2_SEARCH_AND_BROWSE)
        assertEquals(OrderState.S3_CART_AND_VERIFY, fsm.searchResult(order, true, false, "item").session.state)

        bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
        assertEquals(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP, bus.snapshot().source)

        val healthyBus = EmergencyStopBus()
        var healthyBadge = VoiceEstopBadgeState.DISARMED
        val healthyController = TaskVoiceEstopController(
            bus = healthyBus,
            ledger = OrderAuditLedger(),
            startGuard = { _, _, _ -> true },
            setBadge = { healthyBadge = it },
        )
        healthyController.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "healthy-session")
        healthyController.onDegraded("AUDIO_FOCUS_LOST")
        healthyController.onDegraded("CLIENT_SILENCED")
        assertEquals(VoiceEstopBadgeState.DEGRADED_OFFLINE, healthyBadge)
        assertFalse(healthyBus.isKilled())
        healthyBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertEquals(EmergencyStopSource.ACTIVITY_BUTTON, healthyBus.snapshot().source)
    }

    @Test
    fun allStopSourcesWriteAuditableMetadataWithoutAudio() {
        val bus = EmergencyStopBus()
        val ledger = OrderAuditLedger()
        val controller = TaskVoiceEstopController(bus = bus, ledger = ledger)
        controller.onMode1ActiveChanged(true, OrderState.S3_CART_AND_VERIFY, "session")
        controller.onPartialImmediate("别动", 10L)
        val voice = ledger.readAll().single()
        assertEquals("VOICE_ESTOP", voice.fields["trigger_source"])
        assertEquals("别动", voice.fields["matched_phrase"])
        assertEquals("S3_CART_AND_VERIFY", voice.fields["fsm_state"])
        assertTrue("response_latency_ms" in voice.fields)
        assertFalse(voice.fields.keys.any { it.contains("audio", true) || it.contains("pcm", true) })

        bus.reset()
        controller.onMode1ActiveChanged(true, OrderState.S3_CART_AND_VERIFY, "session")
        bus.triggerKill(EmergencyStopSource.VOLUME_DOWN_DOUBLE_TAP)
        bus.reset()
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        val otherTriggers = ledger.readAll().drop(1)
        assertEquals(listOf("VOLUME_KEY_ESTOP", "UI_ESTOP"), otherTriggers.map { it.fields["trigger_source"] })
        assertTrue(otherTriggers.all { "matched_phrase" in it.fields && "fsm_state" in it.fields && "response_latency_ms" in it.fields })
        assertFalse(otherTriggers.any { event -> event.fields.keys.any { it.contains("audio", true) || it.contains("pcm", true) } })
    }

    @Test
    fun voiceEstopPreventsFurtherControlledOrderTransitions() {
        val bus = EmergencyStopBus()
        val fsm = ControlledOrderFsm(
            OrderAppRegistry(MemoryOrderAppRegistryStore()),
            transitionAllowed = { !bus.isKilled() },
        )
        val order = OrderSession(id = "order", state = OrderState.S2_SEARCH_AND_BROWSE)
        val controller = TaskVoiceEstopController(bus = bus, ledger = OrderAuditLedger())
        controller.onMode1ActiveChanged(true, order.state, "session")
        controller.onPartialImmediate("急停", 10L)
        val halted = fsm.searchResult(order, true, false, "item")
        assertFalse(halted.advanced)
        assertEquals(OrderState.S2_SEARCH_AND_BROWSE, halted.session.state)
    }

    @Test
    fun interactiveVoiceYieldsMicAndRearmsGuard() {
        val bus = EmergencyStopBus()
        var starts = 0
        var stops = 0
        val controller = TaskVoiceEstopController(
            bus = bus,
            ledger = OrderAuditLedger(),
            startGuard = { _, _, _ -> starts++; true },
            stopGuard = { stops++ },
        )
        controller.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "session")
        assertEquals(1, starts)
        controller.onInteractiveVoiceChanged(true)
        assertEquals(1, stops)
        controller.onInteractiveVoiceChanged(false)
        assertEquals(2, starts)
    }

    @Test
    fun interactiveVoiceSourcesMustAllBecomeInactiveBeforeGuardRearms() {
        var starts = 0
        var stops = 0
        val controller = TaskVoiceEstopController(
            ledger = OrderAuditLedger(),
            startGuard = { _, _, _ -> starts++; true },
            stopGuard = { stops++ },
        )
        controller.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "session")
        assertEquals(1, starts)

        controller.onInteractiveVoiceChanged("overlay", true)
        assertEquals(1, stops)
        controller.onInteractiveVoiceChanged("session", true)
        controller.onInteractiveVoiceChanged("overlay", false)
        assertEquals(1, starts)
        assertEquals(1, stops)

        controller.onInteractiveVoiceChanged("session", false)
        assertEquals(2, starts)
        assertEquals(1, stops)
    }

    @Test
    fun automaticStateChangesDoNotRestartGuardAndApprovalDisarmsUntilVerification() {
        var starts = 0
        var stops = 0
        val controller = TaskVoiceEstopController(
            ledger = OrderAuditLedger(),
            startGuard = { _, _, _ -> starts++; true },
            stopGuard = { stops++ },
        )
        controller.onMode1ActiveChanged(true, OrderState.S0_SELECT_APP, "session")
        controller.onOrderStateChanged(OrderState.S2_SEARCH_AND_BROWSE, "session")
        controller.onOrderStateChanged(OrderState.S5_SELECT_BEST_COUPON, "session")
        controller.onOrderStateChanged(OrderState.S9_VERIFY_PAYMENT_RESULT, "session")
        assertEquals(1, starts)
        assertEquals(0, stops)

        controller.onOrderStateChanged(OrderState.S8_APPROVAL_STOP, "session")
        assertEquals(1, stops)
        controller.onOrderStateChanged(OrderState.S9_VERIFY_PAYMENT_RESULT, "session")
        assertEquals(2, starts)
        assertEquals(1, stops)
    }

    @Test
    fun handoffDisarmsGuardUntilAutomaticControlResumes() {
        var starts = 0
        var stops = 0
        val controller = TaskVoiceEstopController(
            ledger = OrderAuditLedger(),
            startGuard = { _, _, _ -> starts++; true },
            stopGuard = { stops++ },
        )
        controller.onMode1ActiveChanged(true, OrderState.S2_SEARCH_AND_BROWSE, "session")
        controller.onOrderStateChanged(OrderState.HANDOFF_TO_USER, "session")
        assertEquals(1, stops)
        controller.onOrderStateChanged(OrderState.S2_SEARCH_AND_BROWSE, "session")
        assertEquals(2, starts)
        assertEquals(1, stops)
    }
}
