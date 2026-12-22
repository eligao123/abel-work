package org.mobileagent.v2.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.AccessibilityHealthChecker.State
import org.mobileagent.v2.app.chat.ChatHistoryStore
import org.mobileagent.v2.app.chat.ChatMessageKind
import org.mobileagent.v2.app.chat.ChatRole
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceArchive
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceBuffer
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEngine
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceKind
import org.mobileagent.v2.app.ui.timeline.ExecutionTraceStatus
import org.mobileagent.v2.app.ui.timeline.TaskCardPhase
import org.mobileagent.v2.app.ui.timeline.TraceLabel
import org.mobileagent.v2.kernel.JdbcSqliteStore
import org.mobileagent.v2.kernel.StrictJsonCodec
import java.io.File
import java.nio.file.Path

class Mode1OwnUiAndRecoveryRegressionTest {
    @Test fun compactAccessibilityPromptPreservesRecoveryDetailsAndCriticalWarnings() {
        val bar = AccessibilityRecoveryBarState()
        val disabled = requireNotNull(bar.banner(State.DISABLED, true, false, batteryOptimizationIgnored = false))
        assertTrue(disabled.compactText.contains("无障碍") && disabled.compactText.contains("设置"))
        assertTrue(disabled.compactText.length < disabled.text.length)
        assertTrue(disabled.text.contains("电池"))
        assertEquals(AccessibilityRecoveryBarState.RecoveryAction.ACCESSIBILITY_SETTINGS, disabled.action)
        val stopped = requireNotNull(bar.banner(State.DISABLED, true, false, lastForceStopSuspected = true, previouslyEnabled = true))
        assertEquals(stopped.text, stopped.compactText)
        val disconnected = requireNotNull(bar.banner(State.ZOMBIE_UNBOUND, true, false))
        assertEquals(disconnected.text, disconnected.compactText)
    }

    @TempDir
    lateinit var tempDir: Path

    @Test fun acceptedTaskPersistsLaunchAndPromotionFailuresOrCancellationExactlyOnce() {
        val disconnection = SlowBrainLaunchGuard.evaluate(
            SlowBrainLaunchCheckInput(
                emergencyStopped = false, isActivityForeground = true, isFastBrainHandoff = false,
                preLaunchedPackage = null, accessibilityConnected = false,
            ),
        )
        val failures = listOf(
            Mode1LaunchFailure.accessibility() to TaskCardPhase.FAILED,
            Mode1LaunchFailure.fromPromotion(disconnection, fromVoice = false) to TaskCardPhase.FAILED,
            Mode1LaunchFailure.cancelled() to TaskCardPhase.CANCELLED,
            Mode1LaunchFailure.stopped() to TaskCardPhase.EMERGENCY_STOPPED,
        )
        val dbPath = tempDir.resolve("launch-receipts.db").toString()
        val sessionIds = JdbcSqliteStore.open(dbPath).use { db ->
            val history = ChatHistoryStore(db)
            failures.mapIndexed { index, (failure, _) ->
                val session = history.createSession("任务 $index")
                history.appendMessage(session.sessionId, ChatRole.ASSISTANT, ChatMessageKind.TEXT, "已接单")
                val receipt = Mode1LaunchReceipt("run-$index", session.sessionId) { sessionId, kind, id, summary, cardJson ->
                    history.appendMessage(sessionId, ChatRole.ASSISTANT, kind, summary, cardJson, messageId = id)
                }
                receipt.finish(failure)
                receipt.finish(Mode1LaunchFailure.cancelled())
                session.sessionId
            }
        }
        JdbcSqliteStore.open(dbPath).use { db ->
            val history = ChatHistoryStore(db)
            sessionIds.forEachIndexed { index, sessionId ->
                val (failure, expectedPhase) = failures[index]
                val messages = history.loadMessages(sessionId)
                assertEquals(2, messages.size)
                assertEquals("已接单", messages.first().content)
                assertEquals(ChatMessageKind.TEXT, messages.first().kind)
                val card = messages.last()
                assertEquals(ChatMessageKind.TASK_CARD, card.kind)
                assertEquals("run-$index", card.messageId)
                assertEquals(failure.summary, card.content)
                assertEquals(expectedPhase.name, StrictJsonCodec().parseObject(card.cardJson.orEmpty())["phase"])
            }
        }
        assertTrue(failures[0].first.summary.contains("无障碍设置"))
        assertTrue(failures[1].first.accessibilityRecovery)
    }

    @Test fun launchFailurePersistsItsSanitizedArchiveInTheExistingCard() {
        val mode1 = ExecutionTraceEngine.MODE1
        val trace = ExecutionTraceBuffer("run", mode1)
        trace.record(ExecutionTraceKind.ACTION, ExecutionTraceStatus.OK, TraceLabel.INPUT, "len=17")
        trace.record(ExecutionTraceKind.DONE, ExecutionTraceStatus.BLOCKED, TraceLabel.FAILED, terminal = true)
        val dbPath = tempDir.resolve("launch-trace.db").toString()
        JdbcSqliteStore.open(dbPath).use { db ->
            val history = ChatHistoryStore(db)
            val chat = history.createSession("控机")
            val receipt = Mode1LaunchReceipt("run", chat.sessionId) { sessionId, kind, id, summary, cardJson ->
                history.appendMessage(sessionId, ChatRole.ASSISTANT, kind, summary, cardJson, messageId = id)
            }
            receipt.finish(Mode1LaunchFailure.failed("启动失败"), trace.snapshot())
            val saved = history.loadMessages(chat.sessionId).single()
            assertEquals(ChatMessageKind.TASK_CARD, saved.kind)
            assertEquals(trace.snapshot(), ExecutionTraceArchive.readCard(saved.cardJson, saved.messageId, mode1))
        }
    }

    @Test fun traceDisclosureRemovesHiddenSemanticsFromTheViewTree() {
        val root = sequenceOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first(File::isDirectory)
        val widgets = File(root, "org/mobileagent/v2/app/ui/widget")
        val cardViews = File(widgets, "MarsTimelineCardViews.kt").readText()
        val traceView = cardViews.substringAfter("class MarsExecutionTraceView(")
        val bodyClear = traceView.substringAfter("private fun clearTraceBody()").substringBefore("private fun render()")
        assertTrue("addView(toggle," in traceView)
        assertTrue("addView(traceBody," in traceView)
        assertTrue("IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS" in traceView)
        assertTrue("traceBody.visibility = View.GONE" in bodyClear)
        assertTrue("traceBody.contentDescription = null" in bodyClear)
        assertTrue(".clearHiddenText()" in bodyClear)
        assertTrue("traceBody.removeAllViews()" in bodyClear)
        val clearText = cardViews.substringAfter("fun TextView.clearHiddenText()").substringBefore("}")
        assertTrue("text = " in clearText && "contentDescription = null" in clearText)
        val timeline = File(widgets, "MarsUnifiedTimelineSection.kt").readText()
        val sessionSwitch = timeline.substringAfter("private fun selectSession(").substringBefore("fun startLiveTask")
        assertTrue("liveExecutionTrace.clearDisplay()" in sessionSwitch)
        assertTrue("clearExecutionTrace(it.second)" in sessionSwitch)
    }

    @Test fun theWorkerOwnsItsReceiptAfterStarting() {
        var writes = 0
        val receipt = Mode1LaunchReceipt("run", "chat") { _, _, _, _, _ -> writes++ }
        receipt.handoff()
        receipt.finish(Mode1LaunchFailure.cancelled())
        assertEquals(0, writes)
    }

    @Test fun disconnectedHealthShowsSettingsAndConnectedClearsTheBar() {
        val bar = AccessibilityRecoveryBarState()
        for (state in listOf(State.DISABLED, State.ZOMBIE_UNBOUND)) {
            assertEquals(
                "${state.recoveryMessage}\n打开无障碍设置",
                bar.text(state, foreground = true, connectionChanged = false),
            )
            assertNull(bar.text(State.CONNECTED, foreground = true, connectionChanged = true))
        }
        assertNull(bar.text(State.CONNECTED, foreground = true, connectionChanged = false))
        bar.text(State.ZOMBIE_UNBOUND, foreground = false, connectionChanged = true)
        bar.noteInitialCaptureFailure()
        assertNull(bar.text(State.CONNECTED, foreground = true, connectionChanged = false))
    }

    @Test fun workerCaptureFailureShowsRecoveryAtNextForegroundProbe() {
        val bar = AccessibilityRecoveryBarState()
        bar.noteInitialCaptureFailure()
        assertNull(bar.text(State.CONNECTED, foreground = false, connectionChanged = false))
        assertEquals(
            "$MODE1_INITIAL_CAPTURE_GUIDANCE\n打开无障碍设置",
            bar.text(State.CONNECTED, foreground = true, connectionChanged = false),
        )
        assertNull(bar.text(State.CONNECTED, foreground = true, connectionChanged = false))
        bar.noteInitialCaptureFailure()
        assertNull(bar.text(State.CONNECTED, foreground = true, connectionChanged = true))

        for (reason in listOf(MODE1_ACCESSIBILITY_DISCONNECTED, MODE1_INITIAL_CAPTURE_UNAVAILABLE)) {
            val failure = classifyUncaughtMode1Failure(
                Mode1TaskOrchestrator.Halt(reason), stopped = false, cancelled = false,
            )
            assertEquals(reason, failure.auditStatus)
            assertTrue(failure.userSummary.contains("无障碍设置"))
        }
    }
}
