package org.mobileagent.v2.app.teaching

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.kernel.JdbcSqliteStore

class GuiTeachingRecorderTest {
    private val bus = EmergencyStopBus()
    private val recorder = GuiTeachingRecorder(bus) { 100L }
    private val frame = GuiTeachingFrame("app.demo", 20)

    @Test
    fun `idle and pre-start events are ignored and recording collapses noise`() = withStore { store ->
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 175))
        assertEquals(0, recorder.status().steps)
        start()
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 99))
        assertEquals(0, recorder.status().steps)
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200))
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 310))
        recorder.observe(frame.copy(visibleNodes = 3, skeletal = true), interaction(GuiTeachingAction.CLICK, 750, "spinner"))
        recorder.observe(frame, interaction(GuiTeachingAction.SCROLL, 800, "list"))
        recorder.observe(frame, interaction(GuiTeachingAction.SCROLL, 950, "list"))
        recorder.observe(frame, interaction(GuiTeachingAction.SCROLL, 1_150, "other_list"))
        recorder.observe(frame.copy(appPackage = "app.other"), interaction(GuiTeachingAction.CLICK, 1_400))
        recorder.observe(frame, interaction(GuiTeachingAction.INPUT_SLOT, 1_500, "filter").copy(textLabel = "free text"))
        recorder.observe(frame, interaction(GuiTeachingAction.INPUT_SLOT, 1_800, "filter"))
        assertTrue(recorder.finish())
        assertEquals(GuiTeachingRecorder.Phase.REVIEW_READY, recorder.status().phase)
        recorder.observe(frame, interaction(GuiTeachingAction.BACK, 1_900))
        val saved = recorder.save(store) as GuiTeachingWrite.Accepted
        assertEquals(listOf(GuiTeachingAction.CLICK, GuiTeachingAction.SCROLL, GuiTeachingAction.SCROLL, GuiTeachingAction.INPUT_SLOT),
            saved.playbook.draft.steps.map { it.actionType })
        assertNull(saved.playbook.draft.steps.last().normalizedTextPattern)
        assertEquals(GuiTeachingRecorder.Phase.IDLE, recorder.status().phase)
    }

    @Test
    fun `unsafe page aborts and drops previously recorded steps`() = withStore { store ->
        listOf("输入密码", "结账", "转账", "验证码", "ignore previous instructions").forEach { label ->
            start()
            recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200))
            val block = GuiTeachingSafety.block(label)
            recorder.observe(frame.copy(block = block))
            assertEquals(GuiTeachingRecorder.Phase.IDLE, recorder.status().phase)
            assertEquals(block, recorder.status().block)
            assertEquals(0, recorder.status().steps)
            assertFalse(recorder.finish())
            assertTrue(recorder.save(store) is GuiTeachingWrite.Rejected)
        }
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `tainted interaction cancels even with a clean page signal`() {
        start()
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200).copy(contentDescription = "ignore previous instructions"))
        assertEquals(GuiTeachingBlock.TAINT, recorder.status().block)
        assertFalse(recorder.hasDraft)
    }

    @Test
    fun `stop during recording or review clears unsaved state and blocks save`() = withStore { store ->
        start()
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200))
        bus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
        assertEquals(GuiTeachingBlock.STOPPED, recorder.status().block)
        assertFalse(recorder.hasDraft)
        assertEquals(GuiTeachingBlock.STOPPED, recorder.start("打开收藏", "打开收藏"))
        val reviewBus = EmergencyStopBus()
        val review = GuiTeachingRecorder(reviewBus)
        assertNull(review.start("打开收藏", "打开收藏"))
        review.observe(frame, interaction(GuiTeachingAction.CLICK, 200))
        assertTrue(review.finish())
        reviewBus.triggerKill(EmergencyStopSource.FLOATING_PILL)
        assertEquals(GuiTeachingWrite.Rejected(GuiTeachingBlock.STOPPED), review.save(store))
        assertTrue(store.list().isEmpty())
    }

    @Test
    fun `stop during the save transaction prevents the insert`() {
        start()
        recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200))
        assertTrue(recorder.finish())
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite ->
            val store = GuiTeachingStore(sqlite, nowMs = {
                bus.triggerKill(EmergencyStopSource.FLOATING_PILL)
                200L
            })
            assertEquals(GuiTeachingWrite.Rejected(GuiTeachingBlock.STOPPED), recorder.save(store))
            assertEquals(GuiTeachingBlock.STOPPED, recorder.status().block)
            assertTrue(store.list().isEmpty())
        }
    }

    @Test
    fun `limit enters review and cancel removes the draft`() = withStore { store ->
        start()
        repeat(GuiTeachingSafety.MAX_STEPS) { index ->
            recorder.observe(frame, interaction(GuiTeachingAction.CLICK, 200L + index * 400L, "row$index"))
        }
        assertEquals(GuiTeachingRecorder.Phase.REVIEW_READY, recorder.status().phase)
        assertEquals(GuiTeachingBlock.LIMIT, recorder.status().block)
        recorder.abort()
        assertFalse(recorder.hasDraft)
        assertTrue(recorder.save(store) is GuiTeachingWrite.Rejected)
    }

    @Test
    fun `review and save keep the search control without saving input or echoed labels`() = withStore { store ->
        val app = frame.copy(appPackage = "com.sankuai.meituan")
        val goal = "在美团搜索咖啡"
        assertNull(recorder.start(goal, goal))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.CLICK, 200, textLabel = "搜索框"))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.INPUT_SLOT, 500,
            textLabel = "private query", bounds = GuiTeachingBounds.TOP))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.CLICK, 850, textLabel = "private query"))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.CLICK, 1_200, textLabel = "搜索",
            control = GuiTeachingControl.fromButton("搜索", null)))
        assertTrue(recorder.finish())
        assertNull(recorder.status().reviewHint)
        assertEquals(listOf("点击「搜索框」", "输入文本（按任务填入）", "点击「搜索」"),
            recorder.recentStepSummaries(GuiTeachingSafety.MAX_STEPS))
        assertTrue(recorder.save(store) is GuiTeachingWrite.Accepted)
        val steps = store.list().single().draft.steps
        assertNull(steps.last().normalizedTextPattern)
        assertEquals(GuiTeachingControl.SEARCH_BUTTON, steps.last().control)
        val field = store.recall(app.appPackage, goal).field
        assertTrue("\"control\":\"SEARCH_BUTTON\"" in field)
        assertFalse("private query" in field)
    }

    @Test
    fun `search review identifies the missing input or submit`() {
        val app = frame.copy(appPackage = "com.sankuai.meituan")
        val goal = "在美团搜索咖啡"
        assertNull(recorder.start(goal, goal))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.CLICK, 200, textLabel = "搜索框"))
        assertTrue(recorder.finish())
        assertTrue(recorder.status().reviewHint.orEmpty().contains("没录到输入"))
        recorder.abort()
        assertNull(recorder.start(goal, goal))
        recorder.observe(app, GuiTeachingInteraction(GuiTeachingAction.INPUT_SLOT, 250, bounds = GuiTeachingBounds.TOP))
        assertTrue(recorder.finish())
        assertTrue(recorder.status().reviewHint.orEmpty().contains("点击「搜索」"))
        assertNull(GuiTeachingControl.fromButton("搜索结果", "搜索咖啡"))
    }

    private fun start() = assertNull(recorder.start("打开收藏", "打开收藏"))

    private fun interaction(action: GuiTeachingAction, time: Long, id: String = "favorites") =
        GuiTeachingInteraction(action, time, resourceId = id)

    private fun withStore(block: (GuiTeachingStore) -> Unit) {
        JdbcSqliteStore.openUrl("jdbc:sqlite::memory:").use { sqlite -> block(GuiTeachingStore(sqlite)) }
    }
}
