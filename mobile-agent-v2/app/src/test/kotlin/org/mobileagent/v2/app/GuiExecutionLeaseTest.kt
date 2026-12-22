package org.mobileagent.v2.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.GuiExecutionLease.Owner

class GuiExecutionLeaseTest {
    @Test
    fun `mode 1 and price comparison racing to acquire have exactly one winner`() {
        val lease = GuiExecutionLease()
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val attempts = listOf(Owner.MODE1_TASK, Owner.PRICE_COMPARE).map { owner ->
                pool.submit<GuiExecutionLease.Token?> {
                    check(start.await(2, TimeUnit.SECONDS))
                    lease.tryAcquire(owner, owner.name)
                }
            }
            start.countDown()
            val winner = attempts.mapNotNull { it.get(2, TimeUnit.SECONDS) }.single()
            assertEquals(winner.owner, lease.currentOwner())
            assertNull(lease.tryAcquire(winner.owner, winner.sessionId))
            assertTrue(lease.release(winner))
            assertNull(lease.currentOwner())
            val next = checkNotNull(lease.tryAcquire(Owner.SANDBOX_DEMO, "demo"))
            assertFalse(lease.release(winner))
            assertSame(next, lease.forceRelease())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `emergency stop revokes the owner until reset and stale cleanup cannot release a new run`() {
        val bus = EmergencyStopBus()
        val lease = GuiExecutionLease(bus)
        val first = checkNotNull(lease.tryAcquire(Owner.MODE1_TASK, "mode"))
        lease.withToken(first) {
            assertSame(bus.dispatchGeneration(), lease.dispatchGeneration())
            bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
            assertFalse(lease.isHeld(first))
            assertNull(lease.currentOwner())
            assertNull(lease.tryAcquire(Owner.PRICE_COMPARE, "killed"))

            bus.reset()
            val next = checkNotNull(lease.tryAcquire(Owner.PRICE_COMPARE, "new"))
            assertNull(lease.dispatchGeneration())
            assertFalse(lease.release(first))
            assertTrue(lease.isHeld(next))
            assertTrue(lease.release(next))
        }
    }

    @Test
    fun `exception clears the worker dispatch scope and a finally release allows the next owner`() {
        val lease = GuiExecutionLease(EmergencyStopBus())
        val first = checkNotNull(lease.tryAcquire(Owner.PRICE_COMPARE, "failing"))
        assertThrows(IllegalStateException::class.java) {
            try {
                lease.withToken(first) {
                    assertNotNull(lease.dispatchGeneration())
                    error("comparison failed")
                }
            } finally {
                assertNull(lease.dispatchGeneration())
                lease.release(first)
            }
        }
        assertNotNull(lease.tryAcquire(Owner.MODE1_TASK, "next"))
    }
}
