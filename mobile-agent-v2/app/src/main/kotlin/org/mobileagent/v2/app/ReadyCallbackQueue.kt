package org.mobileagent.v2.app

/** FIFO queue for one-shot overlay readiness callbacks. */
internal class ReadyCallbackQueue<T> {
    private val callbacks = ArrayDeque<T>()

    @Synchronized
    fun add(callback: T) {
        callbacks.addLast(callback)
    }

    @Synchronized
    fun drainAll(): List<T> {
        if (callbacks.isEmpty()) return emptyList()
        val drained = callbacks.toList()
        callbacks.clear()
        return drained
    }

    @Synchronized
    fun clear() {
        callbacks.clear()
    }
}
