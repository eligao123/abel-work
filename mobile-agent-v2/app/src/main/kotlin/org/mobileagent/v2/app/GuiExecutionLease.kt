package org.mobileagent.v2.app

import java.util.concurrent.atomic.AtomicReference

/** Process-local ownership of the foreground GUI. Only the exact token can release a run. */
class GuiExecutionLease(private val emergencyStopBus: EmergencyStopBus? = null) {
    enum class Owner { MODE1_TASK, PRICE_COMPARE, SANDBOX_DEMO, SCREEN_STITCH }

    class Token internal constructor(val owner: Owner, val sessionId: String, internal val generation: Any?)

    private val active = AtomicReference<Token?>(null)
    private val executing = ThreadLocal<Token>()

    init {
        emergencyStopBus?.addKillHook {
            val token = active.get()
            if (token != null && emergencyStopBus.dispatchGeneration() !== token.generation) release(token)
        }
    }

    fun tryAcquire(owner: Owner, sessionId: String): Token? {
        val generation = emergencyStopBus?.dispatchGeneration()
        if (emergencyStopBus != null && generation == null) return null
        val token = Token(owner, sessionId, generation)
        if (!active.compareAndSet(null, token)) return null
        if (isHeld(token)) return token
        release(token)
        return null
    }

    fun isHeld(token: Token): Boolean =
        active.get() === token && emergencyStopBus?.dispatchGeneration() === token.generation

    fun release(token: Token): Boolean = active.compareAndSet(token, null)

    fun currentOwner(): Owner? = active.get()?.takeIf(::isHeld)?.owner

    fun forceRelease(): Token? = active.getAndSet(null)

    // Keep Android action submission on the generation originally admitted for this worker.
    internal fun dispatchGeneration(): Any? = executing.get()?.takeIf(::isHeld)?.generation

    internal fun <T> withToken(token: Token, action: () -> T): T {
        val previous = executing.get()
        executing.set(token)
        try {
            return action()
        } finally {
            if (previous == null) executing.remove() else executing.set(previous)
        }
    }

    companion object {
        internal const val BUSY_MESSAGE = "当前有控机或比价任务正在占用屏幕，请等待完成或停止当前任务"
    }
}
