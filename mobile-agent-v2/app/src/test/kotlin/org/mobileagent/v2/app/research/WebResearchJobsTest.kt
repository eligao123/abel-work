package org.mobileagent.v2.app.research

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.chat.ChatMessage
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.model.TokenUsageSnapshot
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class WebResearchJobsTest {
    private fun progress(id: String, sessionId: String = "s1") = ChatMessage(
        id, sessionId, ChatRole.ASSISTANT, ChatMessageKind.WEB_RESEARCH_PROGRESS, "研究中", null, 0,
    )

    @Test
    fun `concurrent registration of distinct tasks tracks updates and idle cleanup`() {
        val changed = ConcurrentLinkedQueue<String>()
        val idle = AtomicInteger()
        val jobs = WebResearchJobs(onChanged = { changed += it }, onIdle = { idle.incrementAndGet() })
        val pool = Executors.newFixedThreadPool(6)
        val finishes = ConcurrentHashMap<String, () -> Unit>()
        try {
            val ready = CountDownLatch(6)
            val go = CountDownLatch(1)
            val futures = (0 until 6).map { index ->
                pool.submit<Boolean> {
                    val id = "task-$index"
                    val item = progress(id, if (index % 2 == 0) "s1" else "s2")
                    ready.countDown()
                    go.await(2, TimeUnit.SECONDS)
                    jobs.track(item) { finish ->
                        finishes[id] = finish
                        true
                    }
                }
            }
            assertTrue(ready.await(2, TimeUnit.SECONDS))
            go.countDown()
            assertTrue(futures.all { it.get(2, TimeUnit.SECONDS) })
            assertEquals(6, jobs.count)
            assertEquals(3, jobs.progressFor("s1").size)
            assertEquals(3, jobs.progressFor("s2").size)
            assertEquals(6, changed.size)
            assertEquals(0, idle.get())

            val updated = ConcurrentHashMap<String, () -> Unit>()
            finishes.forEach { (id, finish) -> pool.submit { updated[id] = finish }.get(2, TimeUnit.SECONDS) }
            finishes.values.forEach { it() }
            assertEquals(0, jobs.count)
            assertEquals(1, idle.get())
            assertEquals(12, changed.size)
            assertTrue(jobs.progressFor("s1").isEmpty())
            assertTrue(jobs.progressFor("s2").isEmpty())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `progress and usage updates mutate only existing jobs and ignore blank text`() {
        var changes = 0
        val jobs = WebResearchJobs(onChanged = { changes += 1 }, onIdle = {})
        var finish: () -> Unit = {}
        assertTrue(jobs.track(progress("task-a"), { f -> finish = f; true }))
        val usage = TokenUsageSnapshot(promptTokens = 120, completionTokens = 30, cachedTokens = 10)
        jobs.updateUsage("task-a", usage)
        assertEquals(usage, jobs.progressFor("s1").single().usage)
        assertEquals(2, changes)

        jobs.updateProgress("task-a", "  阶段进展  ")
        val updated = jobs.progressFor("s1").single()
        assertEquals("阶段进展", updated.content)
        assertTrue(updated.isStreaming)
        assertEquals(3, changes)

        jobs.updateProgress("task-a", "   ")
        assertEquals("阶段进展", jobs.progressFor("s1").single().content)
        assertEquals(3, changes)

        jobs.updateProgress("missing", "ignored")
        jobs.updateUsage("missing", usage)
        assertEquals(3, changes)
        assertEquals(1, jobs.count)
        finish()
        finish()
        assertEquals(0, jobs.count)
        assertEquals(4, changes)
    }

    @Test
    fun `duplicate task key is rejected without replacing the original job`() {
        val events = CopyOnWriteArrayList<String>()
        var idle = 0
        val jobs = WebResearchJobs(onChanged = { events += it }, onIdle = { idle += 1 })
        var finishOriginal: () -> Unit = {}
        assertTrue(jobs.track(progress("dup", "s1"), { f -> finishOriginal = f; true }))

        assertThrows(IllegalStateException::class.java) {
            jobs.track(progress("dup", "s2")) { error("duplicate launch must not execute") }
        }
        assertEquals(1, jobs.count)
        assertEquals("s1", jobs.progressFor("s1").single().sessionId)
        assertTrue(jobs.progressFor("s2").isEmpty())
        finishOriginal()
        assertEquals(0, jobs.count)
        assertEquals(1, idle)
        // Only the accepted job emitted registration and completion notifications.
        assertEquals(listOf("s1", "s1"), events)
    }

    @Test
    fun `failed or cancelled launch immediately cleans up and is idempotent`() {
        val events = mutableListOf<String>()
        var idle = 0
        val jobs = WebResearchJobs(onChanged = { events += it }, onIdle = { idle += 1 })
        var cancelledFinish: () -> Unit = {}
        assertFalse(jobs.track(progress("cancelled", "s1"), { f -> cancelledFinish = f; false }))
        assertEquals(0, jobs.count)
        assertEquals(1, idle)
        assertEquals(listOf("s1", "s1"), events)
        cancelledFinish()
        assertEquals(1, idle)

        events.clear()
        var throwingFinish: () -> Unit = {}
        assertThrows(IllegalStateException::class.java) {
            jobs.track(progress("crash", "s3")) { f -> throwingFinish = f; throw IllegalStateException("dispatch failed") }
        }
        assertEquals(0, jobs.count)
        assertEquals(2, idle)
        assertEquals(listOf("s3", "s3"), events)
        throwingFinish()
        assertEquals(2, idle)
    }
}