package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.voice.VoicePromptPolicy
import org.mobileagent.v2.app.voice.VoicePromptPolicy.Kind

class TaskMilestoneHeartbeatTest {
    private var time = 0L
    private val heartbeat = TaskMilestoneHeartbeat(consumerGoal = true) { time }
    private val canSpeak = { true }
    private val appEntered = Mode1TaskEvent.TargetAppEntered(1, "example.shopping")

    @Test
    fun appSearchAndPreparationAreShortAndSpeakOnceInOrder() {
        assertNull(heartbeat.onTaskEvent(Mode1TaskEvent.PlanCreated(plan("打开购物应用")), canSpeak))
        assertSpeech("已打开应用", heartbeat.onTaskEvent(appEntered, canSpeak))

        time = 7_999
        assertNull(heartbeat.onTaskEvent(update("搜索商品和比价"), canSpeak))
        time = 8_000
        assertSpeech("正在选品比价", heartbeat.onTaskEvent(update("搜索商品和比价"), canSpeak))

        time = 16_000
        assertNull(heartbeat.onTaskEvent(update("继续挑选商品"), canSpeak))
        assertNull(heartbeat.onTaskEvent(Mode1TaskEvent.TargetAppEntered(3, "example.other"), canSpeak))
        assertSpeech("正在看优惠", heartbeat.onTaskEvent(update("查看优惠并领券"), canSpeak))
        time = 24_000
        assertNull(heartbeat.onTaskEvent(update("加购"), canSpeak))
        assertNull(heartbeat.onTaskEvent(update("核对订单"), canSpeak))
    }

    @Test
    fun cartAndOrderReviewCanEachBeTheFirstPreparationMilestone() {
        for ((title, phrase) in listOf("加入购物车" to "正在加购", "核对订单" to "正在核对订单")) {
            time = 0
            val task = TaskMilestoneHeartbeat(consumerGoal = true) { time }
            task.onTaskEvent(appEntered, canSpeak)
            time = 8_000
            assertSpeech(phrase, task.onTaskEvent(update(title), canSpeak))
        }
    }

    @Test
    fun pausedMutedOrStoppedTasksDoNotConsumeASpeechSlot() {
        var paused = true
        var muted = false
        var stopped = false
        val allowed = { !paused && !muted && !stopped }
        assertNull(heartbeat.onTaskEvent(appEntered, allowed))
        paused = false
        muted = true
        assertNull(heartbeat.onTaskEvent(appEntered, allowed))
        muted = false
        stopped = true
        assertNull(heartbeat.onTaskEvent(appEntered, allowed))
        time = 20_000
        assertNull(heartbeat.onTick(allowed))
        stopped = false
        assertSpeech("已打开应用", heartbeat.onTaskEvent(appEntered, allowed))

        time = 28_000
        assertNull(heartbeat.onTaskEvent(Mode1TaskEvent.PaymentAuthRequired(2, "shop", "review"), allowed))
        assertNull(heartbeat.onTaskEvent(Mode1TaskEvent.Completed(3, "completed"), allowed))
    }

    @Test
    fun quietFallbackFiresOnceByStepsOrTimeAndNeverRepeatsAnAnnouncedStage() {
        repeat(3) { assertNull(heartbeat.onStepExecuted(canSpeak)) }
        assertSpeech("还在处理，稍等", heartbeat.onStepExecuted(canSpeak))
        time = 30_000
        assertNull(heartbeat.onTick(canSpeak))
        assertSpeech("已打开应用", heartbeat.onTaskEvent(appEntered, canSpeak))
        time = 60_000
        assertNull(heartbeat.onTick(canSpeak))

        val otherTask = TaskMilestoneHeartbeat(consumerGoal = false) { time }
        time += 19_999
        assertNull(otherTask.onTick(canSpeak))
        time++
        assertSpeech("还在处理，稍等", otherTask.onTick(canSpeak))
        time += 20_000
        assertNull(otherTask.onTick(canSpeak))
    }

    private fun update(title: String) = Mode1TaskEvent.PlanUpdated(plan(title))

    private fun plan(title: String) =
        Mode1TaskPlan("买点东西", listOf(Mode1PlanStep(1, title, status = Mode1PlanStepStatus.IN_PROGRESS)))

    private fun assertSpeech(expected: String, line: String?) {
        assertEquals(expected, line)
        assertTrue(expected.length <= 12 && expected.none { it in 'a'..'z' || it in 'A'..'Z' })
        assertEquals(expected, VoicePromptPolicy.text(Kind.MILESTONE, expected))
    }
}
