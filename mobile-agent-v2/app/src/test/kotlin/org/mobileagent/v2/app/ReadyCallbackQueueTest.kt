package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ReadyCallbackQueueTest {
    @Test
    fun `drainAll returns callbacks in fifo order exactly once`() {
        val queue = ReadyCallbackQueue<String>()
        queue.add("first")
        queue.add("second")
        queue.add("third")

        assertEquals(listOf("first", "second", "third"), queue.drainAll())
        assertTrue(queue.drainAll().isEmpty())
    }

    @Test
    fun `clear removes pending callbacks without leaving residue`() {
        val queue = ReadyCallbackQueue<Int>()
        queue.add(1)
        queue.add(2)

        queue.clear()

        assertTrue(queue.drainAll().isEmpty())
        queue.add(3)
        assertEquals(listOf(3), queue.drainAll())
    }
}
