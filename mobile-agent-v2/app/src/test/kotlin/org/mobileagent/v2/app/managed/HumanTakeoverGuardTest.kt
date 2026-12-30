package org.mobileagent.v2.app.managed

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class HumanTakeoverGuardTest {
    @Test
    fun `touch yields for the default fifteen second grace and then resumes`() {
        var clock = 10_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        assertEquals(HumanTakeoverGuard.DEFAULT_IDLE_GRACE_MS, 15_000L)
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.state)
        assertTrue(guard.isReadyForAi)
        assertTrue(guard.canAiAct())
        assertEquals(0L, guard.remainingGraceMs())

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onUserTouch())
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.state)
        assertFalse(guard.isReadyForAi)
        assertFalse(guard.canAiAct())
        assertEquals(15_000L, guard.remainingGraceMs())

        clock += 14_999L
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())
        assertFalse(guard.canAiAct())
        assertEquals(1L, guard.remainingGraceMs())

        clock += 1L
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.tick())
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.state)
        assertTrue(guard.canAiAct())
        assertEquals(0L, guard.remainingGraceMs())
    }

    @Test
    fun `custom grace values are honoured and zero disables touch yielding`() {
        var clock = 0L
        val shortGuard = HumanTakeoverGuard(idleGraceMs = 5_000L, nowMs = { clock })
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, shortGuard.onUserTouch())
        assertEquals(5_000L, shortGuard.remainingGraceMs())
        clock = 4_999L
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, shortGuard.tick())
        clock = 5_000L
        assertEquals(HumanTakeoverState.READY_FOR_AI, shortGuard.tick())

        val zeroGuard = HumanTakeoverGuard(idleGraceMs = 0L, nowMs = { clock })
        assertEquals(HumanTakeoverState.READY_FOR_AI, zeroGuard.onUserTouch())
        assertEquals(0L, zeroGuard.remainingGraceMs())
        assertTrue(zeroGuard.canAiAct())

        assertThrows(IllegalArgumentException::class.java) {
            HumanTakeoverGuard(idleGraceMs = -1L)
        }
    }

    @Test
    fun `explicit handover clears only the touch yield and ignores other phrases`() {
        var clock = 1_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        guard.onUserTouch()
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.state)

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onExplicitHandover("还没想好"))
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())

        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.onExplicitHandover("交给你办"))
        assertTrue(guard.canAiAct())

        assertTrue(HumanTakeoverGuard.isExplicitHandoverPhrase("交给你办"))
        assertTrue(HumanTakeoverGuard.isExplicitHandoverPhrase("  交给你办！  "))
        assertTrue(HumanTakeoverGuard.isExplicitHandoverPhrase("好的，交给你办。"))
        assertTrue(HumanTakeoverGuard.isExplicitHandoverPhrase("交给你办～"))
        assertTrue(HumanTakeoverGuard.isExplicitHandoverPhrase(HumanTakeoverGuard.EXPLICIT_HANDOVER_PHRASE))
        assertFalse(HumanTakeoverGuard.isExplicitHandoverPhrase("交给你了"))
        assertFalse(HumanTakeoverGuard.isExplicitHandoverPhrase("随便"))
        assertFalse(HumanTakeoverGuard.isExplicitHandoverPhrase(""))
        assertFalse(HumanTakeoverGuard.isExplicitHandoverPhrase("   "))
        assertFalse(HumanTakeoverGuard.isExplicitHandoverPhrase(null))
    }

    @Test
    fun `phone call and secure window outrank touch and handover cannot bypass them`() {
        var clock = 2_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.onPhoneCallChanged(true))
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.onSecureWindowChanged(true))
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.onExplicitHandover("交给你办"))
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.tick())

        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, guard.onPhoneCallChanged(false))
        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, guard.onExplicitHandover("交给你办"))
        assertFalse(guard.canAiAct())
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.onSecureWindowChanged(false))

        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onUserTouch())
        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, guard.onSecureWindowChanged(true))
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onSecureWindowChanged(false))
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())

        clock += 15_000L
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.tick())
    }

    @Test
    fun `ending a call preserves an unexpired touch yield until grace elapses`() {
        var clock = 10_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        guard.onUserTouch()
        clock += 1_000L
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.onPhoneCallChanged(true))
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onPhoneCallChanged(false))
        assertEquals(14_000L, guard.remainingGraceMs())

        clock += 13_999L
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())
        clock += 1L
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.tick())
    }

    @Test
    fun `emergency stop has top priority and reset restores the next highest blocker`() {
        var clock = 30_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        guard.onUserTouch()
        guard.onPhoneCallChanged(true)
        guard.onSecureWindowChanged(true)
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.onEmergencyStop())
        assertFalse(guard.canAiAct())

        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.onUserTouch())
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.onPhoneCallChanged(true))
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.onSecureWindowChanged(true))
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.onExplicitHandover("交给你办"))
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.tick())

        clock = 60_000L
        assertEquals(HumanTakeoverState.YIELDED_PHONE_CALL, guard.onEmergencyReset())
        assertEquals(HumanTakeoverState.YIELDED_SECURE_WINDOW, guard.onPhoneCallChanged(false))
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.onSecureWindowChanged(false))
        assertTrue(guard.canAiAct())
        assertEquals(0L, guard.remainingGraceMs())
    }

    @Test
    fun `emergency reset clears touch yield when nothing else blocks`() {
        val guard = HumanTakeoverGuard(nowMs = { 500L })
        guard.onUserTouch()
        guard.onEmergencyStop()
        assertEquals(HumanTakeoverState.PAUSED_ESTOP, guard.state)
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.onEmergencyReset())
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.state)
        assertTrue(guard.isReadyForAi)
    }

    @Test
    fun `backwards clock jumps stay fail closed until the grace window has truly elapsed`() {
        var clock = 10_000L
        val guard = HumanTakeoverGuard(nowMs = { clock })

        guard.onUserTouch()
        clock = 5_000L
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())
        assertEquals(20_000L, guard.remainingGraceMs())
        assertFalse(guard.canAiAct())

        clock = 24_999L
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick())
        clock = 25_000L
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.tick())
    }

    @Test
    fun `explicit timestamps override the injected clock consistently`() {
        val guard = HumanTakeoverGuard(idleGraceMs = 10_000L, nowMs = { 999_999L })
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.onUserTouch(atMs = 1_000L))
        assertEquals(10_000L, guard.remainingGraceMs(atMs = 1_000L))
        assertEquals(HumanTakeoverState.YIELDED_USER_ACTIVE, guard.tick(atMs = 10_999L))
        assertEquals(HumanTakeoverState.READY_FOR_AI, guard.tick(atMs = 11_000L))
    }
}