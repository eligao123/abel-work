package org.mobileagent.v2.app.tool.approval.voice

import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

internal const val TEST_VOICE_PAYLOAD_SHA256: String = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"

internal class ScriptedApprovalVoiceRandom(vararg codes: Int) : ApprovalVoiceRandom {
    private val draws = ArrayDeque<Int>(codes.toList())
    private val identifiers = AtomicLong(100)

    @Synchronized
    override fun nextInt(bound: Int): Int {
        assertEquals(1_000_000, bound)
        return draws.pollFirst() ?: -1
    }

    override fun nextLong(): Long = identifiers.getAndIncrement()
}

class ApprovalVoiceChallengeTest {
    @Test
    fun preservesSixDigitsAtBothEndsAndBindsRequestFields() {
        val generator = generator(0, 999_999)
        val generation = Any()
        val requestId = generator.newRequestId()
        val first = issue(generator, requestId, generation = generation)!!
        val next = issue(generator, generator.newRequestId())!!

        assertTrue(first.displayDigits().contentEquals(charArrayOf('0', '0', '0', '0', '0', '0')))
        assertTrue(next.displayDigits().contentEquals(charArrayOf('9', '9', '9', '9', '9', '9')))
        assertEquals(requestId, first.binding.approvalRequestId)
        assertEquals(ApprovalVoiceRandomId(100L, 101L), requestId)
        assertEquals(ApprovalVoiceRandomId(102L, 103L), first.binding.nonce)
        assertNotEquals(first.binding.nonce, next.binding.nonce)
        assertEquals(TEST_VOICE_PAYLOAD_SHA256, first.binding.payloadSha256)
        assertSame(generation, first.binding.emergencyStopGeneration)
        assertEquals(3L, first.binding.templateRevision)
        assertEquals(0, first.binding.attemptIndex)
        assertEquals(7L, first.binding.issuedAtNanos)
        assertEquals(7L + ApprovalVoiceChallengeGenerator.WINDOW_NANOS, first.binding.deadlineNanos)
        assertFalse(first.toString().contains("000000"))
        first.displayDigits().fill('9')
        assertTrue(ApprovalVoiceText.matches(first, "000000"))
    }

    @Test
    fun deadlineUsesTheShorterWindowAndHandlesMonotonicWraparound() {
        val generator = generator(123456, 654321)
        val requestId = generator.newRequestId()
        assertNull(issue(generator, requestId, now = 10L, end = 10L))
        assertNull(issue(generator, requestId, now = 11L, end = 10L))
        assertEquals(12L, issue(generator, requestId, now = 11L, end = 12L)!!.binding.deadlineNanos)
        val wrapping = issue(generator, generator.newRequestId(), now = Long.MAX_VALUE, end = Long.MIN_VALUE + 1)!!
        assertEquals(Long.MIN_VALUE + 1, wrapping.binding.deadlineNanos)
    }

    @Test
    fun retryRejectsWrongBindingsAndAvoidsPreviousAndRecentCodes() {
        val registry = RecentApprovalVoiceCodes()
        val primary = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(12, 12, 13, 14), registry)
        val other = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(13), registry)
        val requestId = primary.newRequestId()
        val generation = Any()
        val first = issue(primary, requestId, generation = generation)!!
        issue(other, ApprovalVoiceRandomId(10L, 11L))!!

        assertNull(issue(primary, requestId, attempt = 1, previous = first))
        assertNull(issue(primary, primary.newRequestId(), generation, attempt = 1, previous = first))
        assertNull(issue(primary, requestId, generation, attempt = 1, previous = first, revision = 4L))
        assertNull(issue(primary, requestId, generation, attempt = 1, previous = first, payload = "f".repeat(64)))
        assertNull(issue(primary, requestId, generation, attempt = 1))
        assertNull(issue(primary, requestId, generation, attempt = 2, previous = first))

        val second = issue(primary, requestId, generation, attempt = 1, previous = first)!!
        assertEquals(1, second.binding.attemptIndex)
        assertNotEquals(first.binding.nonce, second.binding.nonce)
        assertTrue(ApprovalVoiceText.matches(second, "000014"))
    }

    @Test
    fun concurrentGeneratorsShareTheReservationAndCodesCanBeUsedAfterTheCooldown() {
        val registry = RecentApprovalVoiceCodes()
        val first = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(42), registry)
        val second = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(42), registry)
        val pool = Executors.newFixedThreadPool(2)
        val start = CountDownLatch(1)
        try {
            val outcomes = listOf(first, second).mapIndexed { index, generator ->
                pool.submit<Boolean> {
                    if (!start.await(5, TimeUnit.SECONDS)) return@submit false
                    issue(generator, ApprovalVoiceRandomId(index.toLong(), 0L), now = 0L) != null
                }
            }
            start.countDown()
            assertEquals(1, outcomes.count { it.get(5, TimeUnit.SECONDS) })
        } finally {
            pool.shutdownNow()
        }
        val cooldown = RecentApprovalVoiceCodes.REUSE_WINDOW_NANOS
        val later = ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(42), registry)
        assertNotNull(issue(later, later.newRequestId(), now = cooldown, end = cooldown + 1L))
    }

    @Test
    fun invalidMetadataOrDepletedRandomSourceFailsClosed() {
        val generator = generator(-1, 1_000_000)
        val id = generator.newRequestId()
        assertNull(issue(generator, id, revision = 0L))
        assertNull(issue(generator, id, payload = "x".repeat(64)))
        assertNull(issue(generator, id))

        val repeatedId = object : ApprovalVoiceRandom {
            override fun nextLong(): Long = 1L
            override fun nextInt(bound: Int): Int = 0
        }
        val colliding = ApprovalVoiceChallengeGenerator(repeatedId, RecentApprovalVoiceCodes())
        assertNull(issue(colliding, colliding.newRequestId()))
    }

    private fun generator(vararg codes: Int): ApprovalVoiceChallengeGenerator =
        ApprovalVoiceChallengeGenerator(ScriptedApprovalVoiceRandom(*codes), RecentApprovalVoiceCodes())

    private fun issue(
        generator: ApprovalVoiceChallengeGenerator,
        id: ApprovalVoiceRandomId,
        generation: Any = Any(),
        attempt: Int = 0,
        previous: ApprovalVoiceChallenge? = null,
        now: Long = 7L,
        end: Long = 60_000_000_000L,
        revision: Long = 3L,
        payload: String = TEST_VOICE_PAYLOAD_SHA256,
    ): ApprovalVoiceChallenge? = generator.issue(id, payload, generation, revision, attempt, now, end, previous)
}
