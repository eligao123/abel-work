package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.mobileagent.v2.spi.ActionKind
import org.mobileagent.v2.spi.ActionProposal
import org.mobileagent.v2.spi.ExecutionMode
import org.mobileagent.v2.spi.ObservedSurface
import org.mobileagent.v2.spi.PrunedNode
import org.mobileagent.v2.spi.RectPx

class TaskLoopDetectorTest {
    private val detector = TaskLoopDetector()

    @Test
    fun `three equivalent taps on an unchanged screen pause`() {
        val surface = ObservedSurface(
            "cap", 0, ExecutionMode.MODE_1_ACCESSIBILITY, "app", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, surfaceFingerprint = "A",
            nodes = listOf(PrunedNode("send", bounds = RectPx(10, 10, 50, 50), clickable = true)),
        )
        val tap = ActionProposal("action", "s", "cap", 100, ActionKind.TAP, nodeId = "send")
        val byNode = StepFingerprint.from(surface, tap)
        val byCoordinates = StepFingerprint.from(surface, tap.copy(nodeId = null, xPx = 24, yPx = 24))
        val asSend = StepFingerprint.from(surface, tap.copy(actionKind = ActionKind.SEND))
        assertEquals(byNode, byCoordinates)
        assertEquals(byNode, asSend)
        val after = StepFingerprint.from(surface)
        assertNull(detector.record(byNode, after))
        assertNull(detector.record(byCoordinates, after))
        assertEquals(TaskLoopReason.REPEATED_ACTION, detector.record(asSend, after))
    }

    @Test
    fun `two complete alternations require the same actions and outcomes`() {
        val a = fingerprint("A", "click")
        val b = fingerprint("B", "back")
        assertNull(detector.record(a, b))
        assertNull(detector.record(b, a))
        assertNull(detector.record(a, b))
        assertEquals(TaskLoopReason.OSCILLATION, detector.record(b, a))

        detector.reset()
        assertNull(detector.record(a, b))
        assertNull(detector.record(b, a))
        assertNull(detector.record(a, b))
        assertNull(detector.record(b.copy(targetKey = "other"), a))
    }

    @Test
    fun `four unchanged steps pause even if each action differs`() {
        repeat(3) { step -> assertNull(detector.record(fingerprint("A", "action-$step"), fingerprint("A"))) }
        assertEquals(TaskLoopReason.NO_PROGRESS, detector.record(fingerprint("A", "back"), fingerprint("A")))
    }

    @Test
    fun `normal screen progression does not pause`() {
        repeat(12) { step ->
            assertNull(detector.record(fingerprint("page-$step", "next"), fingerprint("page-${step + 1}")))
        }
    }

    @Test
    fun `continue discards the previous loop window`() {
        val before = fingerprint("A", "click")
        val after = fingerprint("A")
        repeat(3) { detector.record(before, after) }
        detector.reset()

        assertNull(detector.record(before, after))
        assertNull(detector.record(before, fingerprint("B")))
        assertNull(detector.record(fingerprint("B", "click"), fingerprint("C")))
    }

    @Test
    fun stateChangesWithTheSameLayoutCountAsProgress() {
        val controls = (1..4).map { index ->
            PrunedNode("switch-$index", bounds = RectPx(10, 10, 50, 50), clickable = true, checkable = true)
        }
        val surface = ObservedSurface(
            "cap", 0, ExecutionMode.MODE_1_ACCESSIBILITY, "app", viewportWidthPx = 100, viewportHeightPx = 100,
            isSecureFlagSuspected = false, surfaceFingerprint = "same-layout", nodes = controls,
        )
        for (step in controls.indices) {
            val before = surface.copy(nodes = controls.mapIndexed { index, node -> node.copy(checked = index < step) })
            val after = surface.copy(nodes = controls.mapIndexed { index, node -> node.copy(checked = index <= step) })
            val tap = ActionProposal("action", "s", "cap", 100, ActionKind.TAP, nodeId = controls[step].nodeId)
            assertNull(detector.record(StepFingerprint.from(before, tap), StepFingerprint.from(after)))
        }
    }

    @Test
    fun `one-shot control guard blocks repeat shutter or send even when screen hash changes`() {
        assertEquals(1, TaskLoopDetector.parseRequestedRepetitions("打开相机拍一张照片"))
        assertEquals(3, TaskLoopDetector.parseRequestedRepetitions("打开相机拍 3 张照片"))
        assertEquals(3, TaskLoopDetector.parseRequestedRepetitions("拍三张"))
        assertEquals(2, TaskLoopDetector.parseRequestedRepetitions("发两条消息"))
        assertEquals(4, TaskLoopDetector.parseRequestedRepetitions("take 4 photos"))

        val frame1 = ObservedSurface(
            "cap-1", 0, ExecutionMode.MODE_1_ACCESSIBILITY, "com.sec.android.app.camera",
            viewportWidthPx = 100, viewportHeightPx = 100, isSecureFlagSuspected = false,
            surfaceFingerprint = "viewfinder-1",
            nodes = listOf(PrunedNode("shutter-1", text = "拍照", bounds = RectPx(30, 70, 70, 95), clickable = true)),
        )
        val frame2 = frame1.copy(
            captureId = "cap-2",
            surfaceFingerprint = "viewfinder-2",
            nodes = listOf(PrunedNode("shutter-2", text = "拍照", bounds = RectPx(30, 70, 70, 95), clickable = true)),
        )
        val tap1 = ActionProposal("a1", "s", "cap-1", 100, ActionKind.TAP, nodeId = "shutter-1")
        val tap2 = ActionProposal("a2", "s", "cap-2", 200, ActionKind.TAP, nodeId = "shutter-2")

        assertNull(detector.checkBeforeOneShotExecution("打开相机拍一张照片", frame1, tap1))
        detector.recordExecutedAction(frame1, tap1)
        val blocked = detector.checkBeforeOneShotExecution("打开相机拍一张照片", frame2, tap2)
        assertEquals("拍照", blocked?.targetLabel)
        assertEquals(1, blocked?.completedCount)
        assertEquals(1, blocked?.allowedCount)

        // Multi-shot request allows up to N executions before blocking N+1.
        assertNull(detector.checkBeforeOneShotExecution("打开相机拍 2 张照片", frame2, tap2))
        detector.recordExecutedAction(frame2, tap2)
        val blockedThird = detector.checkBeforeOneShotExecution("打开相机拍 2 张照片", frame2, tap2)
        assertEquals(2, blockedThird?.allowedCount)
    }

    private fun fingerprint(screen: String, action: String = "", pkg: String = "app") =
        StepFingerprint(pkg, screen, action, "")
}
