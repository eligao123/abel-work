package org.mobileagent.v2.app

internal enum class Mode1PauseTrigger {
    OUTSIDE_TOUCH,
    TOUCH_INTERACTION,
    VIEW_CLICK,
    FOREGROUND_SWITCH,
    EXPLICIT,
}

internal enum class Mode1PausePackageCategory(val wireName: String) {
    MARS("mars"),
    TARGET("target"),
    EXTERNAL("external"),
    SYSTEM("system"),
}

/** A user pause invalidates the in-flight plan. The worker waits without releasing its GUI lease. */
internal class Mode1UserPause(
    val taskId: String,
    private val ownPackage: String,
    private val homePackages: Set<String>,
    initialTarget: String?,
    private val onChanged: () -> Unit = {},
) {
    enum class State { RUNNING, PAUSED_BY_USER, RESTORING, ENDED }

    data class Snapshot(
        val state: State = State.RUNNING,
        val epoch: Long = 0,
        val targetPackage: String? = null,
        val foreground: String? = null,
        val step: Int = 1,
        val delegated: Boolean = false,
        val message: String = MANUAL_PAUSE_MESSAGE,
        val interruptedPackage: String? = null,
        val handoffPackage: String? = null,
        val handoffType: HumanHandoffBlockerDetector.Type? = null,
    ) {
        val showCapsule: Boolean
            get() = state == State.PAUSED_BY_USER || state == State.RESTORING ||
                (state == State.RUNNING && targetPackage != null && !delegated)
    }

    private val lock = Object()
    @Volatile var snapshot = Snapshot(targetPackage = initialTarget)
        private set

    private var navigationUntil = -1L
    private var navigationTarget: String? = null
    private var activated = false

    fun isExternalPackage(pkg: String): Boolean = pkg != ownPackage && pkg !in homePackages

    fun activate(now: Long) = synchronized(lock) {
        activated = true
        navigationTarget = snapshot.targetPackage
        if (navigationTarget != null) navigationUntil = now + NAVIGATION_MILLIS
    }

    fun foreground(pkg: String, now: Long, synthetic: Boolean = false) = synchronized(lock) {
        val current = snapshot
        if (!activated || current.state != State.RUNNING || current.delegated) return@synchronized
        if (HumanHandoffBlockerDetector.isPermissionWindowPackage(pkg)) {
            // Permission windows can follow a synthetic tap but do not belong to the task app.
            pauseLocked(
                MANUAL_PAUSE_MESSAGE,
                interruptedPackage = pkg,
                trigger = Mode1PauseTrigger.FOREGROUND_SWITCH,
                packageName = pkg,
            )
            return@synchronized
        }
        val external = isExternalPackage(pkg)
        val expected = now <= navigationUntil && (navigationTarget == null || navigationTarget == pkg)
        if (current.foreground == null && !external && !expected && now <= navigationUntil) return@synchronized
        when {
            pkg == current.targetPackage || pkg == current.foreground -> {
                if (expected && pkg == navigationTarget) navigationUntil = -1L
                if (current.foreground != pkg) update(current.copy(foreground = pkg))
            }
            expected || (synthetic && external) || current.targetPackage == null -> {
                if (expected && pkg == navigationTarget) navigationUntil = -1L
                update(current.copy(foreground = pkg, targetPackage = if (external) pkg else current.targetPackage))
            }
            else -> pauseLocked(
                MANUAL_PAUSE_MESSAGE,
                interruptedPackage = pkg,
                trigger = Mode1PauseTrigger.FOREGROUND_SWITCH,
                packageName = pkg,
            )
        }
    }

    fun touch(
        synthetic: Boolean,
        trigger: Mode1PauseTrigger = Mode1PauseTrigger.TOUCH_INTERACTION,
        packageName: String? = null,
    ) = synchronized(lock) {
        if (activated && !synthetic && !snapshot.delegated &&
            (snapshot.targetPackage != null || snapshot.foreground != null)
        ) pauseLocked(MANUAL_PAUSE_MESSAGE, trigger = trigger, packageName = packageName)
    }

    fun pause(
        message: String = MANUAL_PAUSE_MESSAGE,
        packageName: String? = ownPackage,
        trigger: Mode1PauseTrigger = Mode1PauseTrigger.EXPLICIT,
    ) = synchronized(lock) {
        pauseLocked(message, trigger = trigger, packageName = packageName)
    }

    fun pauseForHumanHandoff(
        message: String,
        blockerPackage: String,
        epoch: Long,
        type: HumanHandoffBlockerDetector.Type? = null,
    ): Long? = synchronized(lock) {
        val current = snapshot
        if (current.epoch != epoch || current.delegated || current.state == State.ENDED ||
            (current.state != State.RUNNING && current.interruptedPackage != blockerPackage)
        ) return@synchronized null
        pauseLocked(message, handoffPackage = blockerPackage, handoffType = type)
        snapshot.epoch
    }

    private fun pauseLocked(
        message: String,
        interruptedPackage: String? = null,
        handoffPackage: String? = null,
        handoffType: HumanHandoffBlockerDetector.Type? = null,
        trigger: Mode1PauseTrigger = Mode1PauseTrigger.EXPLICIT,
        packageName: String? = null,
    ) {
        val current = snapshot
        if (current.state == State.ENDED || (current.state == State.PAUSED_BY_USER && handoffPackage == null)) return
        navigationUntil = -1L
        if (message == MANUAL_PAUSE_MESSAGE) {
            MarsDiagLog.mode1ManualPause(trigger, packageCategory(packageName))
        }
        update(current.copy(
            state = State.PAUSED_BY_USER, epoch = current.epoch + 1, message = message,
            interruptedPackage = interruptedPackage, handoffPackage = handoffPackage ?: current.handoffPackage,
            handoffType = handoffType ?: current.handoffType,
        ))
    }

    fun requestResume(epoch: Long) = synchronized(lock) {
        if (snapshot.state == State.PAUSED_BY_USER && snapshot.epoch == epoch) {
            update(snapshot.copy(state = State.RESTORING))
        }
    }

    fun end(epoch: Long? = null) = synchronized(lock) {
        if (snapshot.state != State.ENDED && (epoch == null || epoch == snapshot.epoch)) {
            update(snapshot.copy(state = State.ENDED))
        }
    }

    fun awaitUser(taskActive: () -> Boolean = { true }): Snapshot = synchronized(lock) {
        while (snapshot.state == State.PAUSED_BY_USER && taskActive()) {
            // A detached accessibility service may no longer deliver resume or end events.
            lock.wait(250L)
        }
        snapshot
    }

    fun restored(epoch: Long, pkg: String, permissionStillOpen: Boolean = false): Boolean = synchronized(lock) {
        val permissionWindow = permissionStillOpen && snapshot.handoffPackage == pkg
        val matchesTarget = snapshot.targetPackage?.let { it == pkg } ?: (pkg != ownPackage)
        if (snapshot.state != State.RESTORING || epoch != snapshot.epoch ||
            (!permissionWindow && !matchesTarget)
        ) return@synchronized false
        val target = if (permissionWindow) snapshot.targetPackage else pkg.takeIf(::isExternalPackage)
        update(snapshot.copy(
            state = State.RUNNING, foreground = pkg, targetPackage = target,
            interruptedPackage = null, handoffPackage = null, handoffType = null,
        ))
        true
    }

    fun setStep(step: Int) = synchronized(lock) {
        if (snapshot.state == State.RUNNING && step > 0 && step != snapshot.step) update(snapshot.copy(step = step))
    }

    fun delegateControl(enabled: Boolean, now: Long) = synchronized(lock) {
        if (snapshot.delegated != enabled) {
            if (!enabled) {
                navigationTarget = null
                navigationUntil = now + NAVIGATION_MILLIS
            }
            update(snapshot.copy(delegated = enabled))
        }
    }

    fun isCurrent(epoch: Long): Boolean = snapshot.let { it.epoch == epoch && it.state == State.RUNNING }

    fun checkpoint(epoch: Long) {
        if (!isCurrent(epoch)) {
            val reason = if (snapshot.state == State.ENDED) ENDED else PAUSED
            throw Mode1TaskOrchestrator.Halt(reason)
        }
    }

    fun isRestoring(epoch: Long): Boolean = snapshot.let { it.epoch == epoch && it.state == State.RESTORING }

    fun submitRestoration(epoch: Long, action: () -> Boolean): Boolean = synchronized(lock) {
        isRestoring(epoch) && action()
    }

    /** Fence the framework submission itself, with no lock held while awaiting gesture completion. */
    fun submit(epoch: Long, now: Long, navigation: Boolean, pkg: String?, action: () -> Boolean): Boolean =
        synchronized(lock) {
            if (!isCurrent(epoch)) return@synchronized false
            val previousUntil = navigationUntil
            val previousTarget = navigationTarget
            if (navigation) {
                navigationTarget = pkg
                navigationUntil = now + NAVIGATION_MILLIS
            }
            val sent = action()
            if (!sent && navigation) {
                navigationUntil = previousUntil
                navigationTarget = previousTarget
            }
            sent
        }

    private fun update(next: Snapshot) {
        snapshot = next
        lock.notifyAll()
        onChanged()
    }

    private fun packageCategory(pkg: String?): Mode1PausePackageCategory = when {
        pkg == ownPackage -> Mode1PausePackageCategory.MARS
        pkg != null && pkg == snapshot.targetPackage -> Mode1PausePackageCategory.TARGET
        pkg == null || pkg in homePackages || pkg.startsWith("android.") || pkg.startsWith("com.android.") ->
            Mode1PausePackageCategory.SYSTEM
        else -> Mode1PausePackageCategory.EXTERNAL
    }

    companion object {
        const val PAUSED = "PAUSED_BY_USER"
        const val ENDED = "ENDED_BY_USER"
        const val MANUAL_PAUSE_MESSAGE = "检测到手动操作，已暂停"
        const val RESTORE_FAILURE = "无法返回任务页面，请手动打开目标 App 后继续"
        internal const val NAVIGATION_MILLIS = 1_800L
    }
}

/** Uses event uptime so queued touches from before a gesture retain their original classification. */
internal class Mode1SyntheticInput(private val debounceMillis: Long = 450L) {
    internal class Gesture(val startedAt: Long, val duration: Long, var until: Long) {
        var inFlight = true
        var deliveredUntil = startedAt + duration
    }

    private val gestures = ArrayDeque<Gesture>()

    @Synchronized
    fun begin(now: Long, duration: Long = 0): Gesture {
        while (gestures.size >= 16) gestures.removeFirst()
        return Gesture(now, duration, now + duration + debounceMillis).also(gestures::addLast)
    }

    @Synchronized
    fun finish(gesture: Gesture, now: Long, sent: Boolean = true) {
        gesture.inFlight = false
        if (sent) {
            gesture.until = maxOf(gesture.until, now + debounceMillis)
            gesture.deliveredUntil = maxOf(gesture.deliveredUntil, now)
        } else gestures.remove(gesture)
    }

    @Synchronized
    fun contains(eventTime: Long): Boolean =
        gestures.any { eventTime >= it.startedAt && (it.inFlight || eventTime <= it.until) }

    @Synchronized
    fun containsPointerDown(downTime: Long): Boolean =
        gestures.any { it.duration > 0L && downTime >= it.startedAt && (it.inFlight || downTime <= it.deliveredUntil) }
}
