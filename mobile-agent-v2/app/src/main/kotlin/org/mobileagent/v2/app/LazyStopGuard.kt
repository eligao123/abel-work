package org.mobileagent.v2.app

/**
 * Best-effort stop helper for lazily constructed resources.
 *
 * Teardown and emergency-stop callbacks must never initialize a lazy Android resource just
 * to stop it: doing so can allocate AudioManager handles, audio focus, or callbacks while the
 * app is already halting. Only an already-initialized delegate is stopped.
 */
internal object LazyStopGuard {
    fun <T> stopIfInitialized(delegate: Lazy<T>, stop: (T) -> Unit): Boolean {
        if (!delegate.isInitialized()) return false
        return runCatching { stop(delegate.value) }.isSuccess
    }
}
