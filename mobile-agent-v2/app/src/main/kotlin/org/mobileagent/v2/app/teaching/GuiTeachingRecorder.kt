package org.mobileagent.v2.app.teaching

import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.MeituanSearchVerification

/** Contains metadata only. In particular there is no event text, beforeText, or input value field. */
internal data class GuiTeachingInteraction(
    val action: GuiTeachingAction,
    val atMs: Long,
    val resourceId: String? = null,
    val contentDescription: String? = null,
    val textLabel: String? = null,
    val bounds: GuiTeachingBounds? = null,
    val control: GuiTeachingControl? = null,
)

internal data class GuiTeachingFrame(
    val appPackage: String,
    val visibleNodes: Int,
    val skeletal: Boolean = false,
    val block: GuiTeachingBlock? = null,
    val windowId: Int? = null,
)

internal class GuiTeachingRecorder(
    private val stopBus: EmergencyStopBus,
    private val eventClockMs: () -> Long = { 0L },
) {
    enum class Phase { IDLE, RECORDING, REVIEW_READY }
    data class Status(
        val phase: Phase,
        val appPackage: String? = null,
        val steps: Int = 0,
        val block: GuiTeachingBlock? = null,
        val reviewHint: String? = null,
    )

    private sealed interface State {
        data class Idle(val block: GuiTeachingBlock? = null) : State
        class Recording(val title: String, val intent: String, val generation: Any, val startedAtMs: Long) : State {
            var appPackage: String? = null
            var visibleNodes = 0
            var lastAtMs: Long? = null
            var lastActionWindow: Int? = null
            var sawInput = false
            val steps = mutableListOf<GuiTeachingStep>()
        }
        data class Review(val draft: GuiTeachingDraft, val generation: Any, val block: GuiTeachingBlock?) : State
    }

    @Volatile private var state: State = State.Idle()
    private var saveInProgress = false
    val isRecording: Boolean get() = state is State.Recording
    val hasDraft: Boolean get() = state !is State.Idle

    fun acceptsEvent(atMs: Long): Boolean = (state as? State.Recording)?.let { atMs >= it.startedAtMs } == true

    init {
        stopBus.addKillHook { abort(GuiTeachingBlock.STOPPED) }
    }

    @Synchronized
    fun status(): Status = when (val current = state) {
        is State.Idle -> Status(Phase.IDLE, block = current.block)
        is State.Recording -> Status(Phase.RECORDING, current.appPackage, current.steps.size)
        is State.Review -> Status(
            Phase.REVIEW_READY, current.draft.appPackage, current.draft.steps.size, current.block,
            searchReviewHint(current.draft),
        )
    }

    @Synchronized
    fun start(title: String, intentPattern: String): GuiTeachingBlock? {
        if (state !is State.Idle || saveInProgress) return GuiTeachingBlock.BUSY
        val generation = stopBus.dispatchGeneration() ?: return GuiTeachingBlock.STOPPED
        if (title.length !in 1..GuiTeachingSafety.META_CHARS || intentPattern.length !in 1..GuiTeachingSafety.META_CHARS) {
            return GuiTeachingBlock.INVALID
        }
        val block = GuiTeachingSafety.block(title) ?: GuiTeachingSafety.block(intentPattern)
        if (block != null) return block
        val cleanTitle = GuiTeachingSafety.compact(title)
        val cleanIntent = GuiTeachingSafety.compact(intentPattern)
        if (cleanTitle.isBlank() || cleanIntent.isBlank()) return GuiTeachingBlock.INVALID
        state = State.Recording(cleanTitle, cleanIntent, generation, eventClockMs())
        return null
    }

    @Synchronized
    fun observe(frame: GuiTeachingFrame, interaction: GuiTeachingInteraction? = null) {
        val current = state as? State.Recording ?: return
        if (stopBus.dispatchGeneration() !== current.generation) return abort(GuiTeachingBlock.STOPPED)
        frame.block?.let { return abort(it) }
        if (!GuiTeachingSafety.isPackage(frame.appPackage)) return
        if (current.appPackage != null && current.appPackage != frame.appPackage) return
        val previousCount = current.visibleNodes
        if (frame.skeletal && previousCount >= maxOf(8, frame.visibleNodes + 4)) return
        if (frame.visibleNodes >= 1) current.visibleNodes = frame.visibleNodes
        val sameWindow = current.lastActionWindow == frame.windowId
        if (!sameWindow && frame.windowId != null && current.lastActionWindow != null && current.steps.isNotEmpty()) {
            val last = current.steps.last()
            if (last.actionType != GuiTeachingAction.INPUT_SLOT) {
                current.steps[current.steps.lastIndex] = last.copy(expectedStateHint = "window changed")
            }
        }
        if (interaction == null || interaction.atMs < current.startedAtMs) return

        val draft = GuiTeachingStep(
            actionType = interaction.action,
            resourceIdPattern = interaction.resourceId,
            contentDescPattern = interaction.contentDescription,
            normalizedTextPattern = interaction.textLabel,
            relativeBoundsHint = interaction.bounds,
            control = interaction.control,
        )
        GuiTeachingSafety.block(draft)?.let { return abort(it) }
        val step = GuiTeachingSafety.cleanStep(draft, current.steps.size + 1, current.sawInput)
        current.sawInput = current.sawInput || interaction.action == GuiTeachingAction.INPUT_SLOT
        if (step.actionType != GuiTeachingAction.BACK && step.resourceIdPattern == null &&
            step.normalizedTextPattern == null && step.contentDescPattern == null && step.control == null &&
            (step.actionType != GuiTeachingAction.INPUT_SLOT || step.relativeBoundsHint == null)
        ) return
        current.appPackage = frame.appPackage
        val previous = current.steps.lastOrNull()
        val elapsed = current.lastAtMs?.let { interaction.atMs - it }
        if (previous != null && elapsed != null && sameWindow && sameTarget(previous, step) && elapsed in 0..mergeWindow(step.actionType)) {
            current.lastAtMs = interaction.atMs
            return
        }
        current.lastActionWindow = frame.windowId
        current.steps.add(step.copy(waitHintMs = elapsed?.takeIf { it in 150..3_000 }))
        current.lastAtMs = interaction.atMs
        if (current.steps.size >= GuiTeachingSafety.MAX_STEPS) finish(current, GuiTeachingBlock.LIMIT)
    }

    @Synchronized
    fun finish(): Boolean {
        val current = state as? State.Recording ?: return state is State.Review
        return finish(current, null)
    }

    private fun finish(current: State.Recording, block: GuiTeachingBlock?): Boolean {
        if (stopBus.dispatchGeneration() !== current.generation) {
            abort(GuiTeachingBlock.STOPPED)
            return false
        }
        val app = current.appPackage
        if (app == null || current.steps.isEmpty()) {
            abort(GuiTeachingBlock.INVALID)
            return false
        }
        state = State.Review(GuiTeachingDraft(current.title, app, current.intent, current.steps.toList()), current.generation, block)
        return true
    }

    /** The disk transaction runs outside the recorder lock so a stopped or hung write cannot delay kill. */
    fun save(store: GuiTeachingStore): GuiTeachingWrite {
        val review = synchronized(this) {
            val current = state as? State.Review
                ?: return GuiTeachingWrite.Rejected((state as? State.Idle)?.block ?: GuiTeachingBlock.INVALID)
            if (saveInProgress) return GuiTeachingWrite.Rejected(GuiTeachingBlock.BUSY)
            saveInProgress = true
            current
        }
        try {
            val result = store.write(review.draft) { state === review && stopBus.dispatchGeneration() === review.generation }
            synchronized(this) {
                if (state === review) state = State.Idle((result as? GuiTeachingWrite.Rejected)?.reason)
            }
            return result
        } finally {
            synchronized(this) { saveInProgress = false }
        }
    }

    @Synchronized
    fun abort(block: GuiTeachingBlock? = null) {
        if (state !is State.Idle || block == null) state = State.Idle(block)
    }

    private fun searchReviewHint(draft: GuiTeachingDraft): String? {
        if (!MeituanSearchVerification.isMeituan(draft.appPackage) || "搜索" !in draft.intentPattern) return null
        val input = draft.steps.indexOfLast { it.actionType == GuiTeachingAction.INPUT_SLOT }
        if (input < 0) return "没录到输入关键词。可取消后重新录制。"
        if (draft.steps.drop(input + 1).none { it.control == GuiTeachingControl.SEARCH_BUTTON }) {
            return "没录到输入后点击「搜索」。可取消后重新录制。"
        }
        return null
    }

    /** Undoes the most recent recorded interaction step during active recording. */
    @Synchronized
    fun undoLastStep(): Boolean {
        val current = state as? State.Recording ?: return false
        if (current.steps.isEmpty()) return false
        current.steps.removeAt(current.steps.lastIndex)
        current.sawInput = current.steps.any { it.actionType == GuiTeachingAction.INPUT_SLOT }
        if (current.steps.isEmpty()) {
            current.appPackage = null
            current.lastAtMs = null
            current.lastActionWindow = null
        }
        return true
    }

    /** Returns redacted, human-readable labels for the most recent recorded or staged steps. */
    @Synchronized
    fun recentStepSummaries(limit: Int = 3): List<String> {
        val safeLimit = limit.coerceIn(1, GuiTeachingSafety.MAX_STEPS)
        val steps = when (val current = state) {
            is State.Recording -> current.steps
            is State.Review -> current.draft.steps
            is State.Idle -> return emptyList()
        }
        return steps.takeLast(safeLimit).map { step ->
            val target = "搜索".takeIf { step.control == GuiTeachingControl.SEARCH_BUTTON }
                ?: step.normalizedTextPattern
                ?: step.contentDescPattern
                ?: step.resourceIdPattern?.substringAfter(":id/")
            when (step.actionType) {
                GuiTeachingAction.CLICK -> if (target != null) "点击「$target」" else "点击目标"
                GuiTeachingAction.LONG_CLICK -> if (target != null) "长按「$target」" else "长按目标"
                GuiTeachingAction.SCROLL -> "页面滚动"
                GuiTeachingAction.BACK -> "系统返回"
                GuiTeachingAction.INPUT_SLOT -> "输入文本（按任务填入）"
            }
        }
    }

    private fun mergeWindow(action: GuiTeachingAction): Long = when (action) {
        GuiTeachingAction.CLICK, GuiTeachingAction.LONG_CLICK -> 250
        GuiTeachingAction.SCROLL -> 700
        GuiTeachingAction.INPUT_SLOT -> 1_500
        GuiTeachingAction.BACK -> -1
    }

    private fun sameTarget(a: GuiTeachingStep, b: GuiTeachingStep): Boolean {
        if (a.actionType != b.actionType) return false
        if (a.resourceIdPattern != b.resourceIdPattern || a.normalizedTextPattern != b.normalizedTextPattern ||
            a.contentDescPattern != b.contentDescPattern || a.control != b.control
        ) return false
        return a.resourceIdPattern != null || a.relativeBoundsHint == b.relativeBoundsHint
    }
}
