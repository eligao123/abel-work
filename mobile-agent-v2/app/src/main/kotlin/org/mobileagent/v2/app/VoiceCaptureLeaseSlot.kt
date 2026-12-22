package org.mobileagent.v2.app

/** Owns at most one ordinary voice lease and prevents stale async callbacks releasing a newer lease. */
internal class VoiceCaptureLeaseSlot<T : AutoCloseable> {
    private var lease: T? = null
    private var generation = 0L

    @Synchronized
    fun acquireIfIdle(sessionActive: Boolean, acquire: () -> T?): Long? {
        if (sessionActive) return null
        releaseCurrent()
        val acquired = acquire() ?: return null
        lease = acquired
        generation += 1L
        return generation
    }

    @Synchronized
    fun release(expectedGeneration: Long? = null) {
        if (expectedGeneration != null && expectedGeneration != generation) return
        releaseCurrent()
    }

    @Synchronized
    fun isHeld(): Boolean = lease != null

    private fun releaseCurrent() {
        val current = lease
        lease = null
        current?.close()
    }
}
