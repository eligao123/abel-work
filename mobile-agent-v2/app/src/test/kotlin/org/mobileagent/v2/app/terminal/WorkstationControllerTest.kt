package org.mobileagent.v2.app.terminal

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.TerminalEmergencyStopBinder
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Path
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class WorkstationControllerTest {

    private val inlineExecutor = Executor { runnable -> runnable.run() }

    @Test
    fun constructionAndRefreshStatusNeverTouchNativeGateway(@TempDir tempDir: Path) {
        val gatewayInitCount = AtomicInteger(0)
        val fakeGateway = FakeTerminalGateway()
        val bootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = fakeGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val bus = EmergencyStopBus { 100L }

        val controller = WorkstationController(
            gatewayProvider = {
                gatewayInitCount.incrementAndGet()
                fakeGateway
            },
            bootstrapManager = bootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            notificationStateProvider = { NotificationPermissionState.DISABLED_OPEN_SETTINGS },
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )

        controller.refreshStatusAsync()

        assertEquals(0, gatewayInitCount.get())
        assertEquals(0, fakeGateway.spawnCalls)
        assertEquals(0, fakeGateway.extractCalls)
        assertTrue(controller.state().bootstrapState is WorkstationBootstrapUiState.NotInstalled)
        assertEquals(
            NotificationPermissionState.DISABLED_OPEN_SETTINGS,
            controller.state().notificationState,
        )
        assertEquals(TerminalRunState.Idle, controller.state().terminalState)
    }

    @Test
    fun bundledBootstrapIsImportedOnceOnlyWhenStatusIsNotInstalled(@TempDir tempDir: Path) {
        val gateway = FakeTerminalGateway(onExtract = { _, targetUsrDir ->
            File(targetUsrDir, "bin/sh").apply {
                parentFile?.mkdirs()
                writeText("#!/bin/sh\n")
                setExecutable(true, true)
            }
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        })
        val manager = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("bundled").toFile(),
            gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val opens = AtomicInteger()
        val controller = WorkstationController(
            gatewayProvider = { gateway },
            bootstrapManager = manager,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = EmergencyStopBus { 100L },
            enableBackgroundPoller = false,
            bundledBootstrapProvider = {
                opens.incrementAndGet()
                ByteArrayInputStream(byteArrayOf(1))
            },
        )

        controller.refreshStatusAsync()
        controller.refreshStatusAsync()

        assertEquals(1, opens.get())
        assertEquals(1, gateway.extractCalls)
        assertTrue(controller.state().bootstrapState is WorkstationBootstrapUiState.Ready)
    }

    @Test
    fun bundledBootstrapIsSkippedForInstalledOrMissingAsset(@TempDir tempDir: Path) {
        val installedGateway = FakeTerminalGateway(onExtract = { _, targetUsrDir ->
            File(targetUsrDir, "bin/sh").apply {
                parentFile?.mkdirs()
                writeText("#!/bin/sh\n")
                setExecutable(true, true)
            }
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        })
        val installedManager = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("installed").toFile(), gateway = installedGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
        )
        installedManager.installFromInputStream { ByteArrayInputStream(byteArrayOf(1)) }
        val installedOpens = AtomicInteger()
        val installedController = WorkstationController(
            gatewayProvider = { installedGateway }, bootstrapManager = installedManager,
            ioExecutor = inlineExecutor, workstationMode = true,
            emergencyStopBus = EmergencyStopBus { 100L }, enableBackgroundPoller = false,
            bundledBootstrapProvider = { installedOpens.incrementAndGet(); ByteArrayInputStream(byteArrayOf(1)) },
        )
        installedController.refreshStatusAsync()
        assertEquals(0, installedOpens.get())
        assertEquals(1, installedGateway.extractCalls)

        val missingGateway = FakeTerminalGateway()
        val missingManager = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("missing-asset").toFile(), gateway = missingGateway,
            currentPackageName = "org.mobileagent.v2.app",
        )
        val missingOpens = AtomicInteger()
        val missingController = WorkstationController(
            gatewayProvider = { missingGateway }, bootstrapManager = missingManager,
            ioExecutor = inlineExecutor, workstationMode = false,
            emergencyStopBus = EmergencyStopBus { 100L }, enableBackgroundPoller = false,
            bundledBootstrapProvider = { missingOpens.incrementAndGet(); throw java.io.FileNotFoundException() },
        )
        missingController.refreshStatusAsync()
        missingController.refreshStatusAsync()
        assertEquals(1, missingOpens.get())
        assertEquals(0, missingGateway.extractCalls)
        assertTrue(missingController.state().bootstrapState is WorkstationBootstrapUiState.NotInstalled)
    }

    @Test
    fun oneShotShellCommandReturnsExitOutputTimeoutAndEnvironmentStatus(@TempDir tempDir: Path) {
        val bus = EmergencyStopBus { 150L }
        val gateway = FakeTerminalGateway(
            onExtract = { _, targetUsrDir ->
                val bin = File(targetUsrDir, "bin").apply { mkdirs() }
                File(bin, "sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, true) }
                BootstrapExtractSummary(1L, 0L, 0L, 1L)
            },
            onSpawn = { session ->
                session.output = "command output"
                session.exitStatus = TerminalExitStatus(0, null, false)
            },
        )
        val bootstrap = WorkstationBootstrapManager(
            tempDir.resolve("ready").toFile(), gateway, WorkstationBootstrapManager.TERMUX_PACKAGE_NAME, true,
        )
        val controller = WorkstationController(
            gatewayProvider = { gateway }, bootstrapManager = bootstrap, ioExecutor = inlineExecutor,
            workstationMode = true, emergencyStopBus = bus, enableBackgroundPoller = false,
        )
        controller.importBootstrapZipAsync { ByteArrayInputStream("valid".toByteArray()) }

        var result: OneShotShellResult? = null
        controller.executeOneShotShellCommand("printf hello") { result = it }
        assertEquals(0, result?.exitCode)
        assertEquals("command output", result?.output)
        assertEquals("printf hello", gateway.lastSpawnConfig?.args?.last())

        gateway.onSpawn = { session ->
            session.output = "failed"
            session.exitStatus = TerminalExitStatus(9, null, false)
        }
        controller.executeOneShotShellCommand("false") { result = it }
        assertEquals(9, result?.exitCode)

        gateway.onSpawn = { session -> session.output = "still running" }
        controller.executeOneShotShellCommand("sleep 60", timeoutMillis = 1L) { result = it }
        assertTrue(result?.timedOut == true)

        val missingGateway = FakeTerminalGateway()
        val missingController = WorkstationController(
            gatewayProvider = { missingGateway },
            bootstrapManager = WorkstationBootstrapManager(
                tempDir.resolve("missing").toFile(), missingGateway, "org.mobileagent.v2.app", false,
            ),
            ioExecutor = inlineExecutor,
            workstationMode = false,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        missingController.executeOneShotShellCommand("pwd") { result = it }
        assertEquals("BOOTSTRAP_NOT_READY", result?.environmentError)
        assertEquals(0, missingGateway.spawnCalls)

        val nativeMissingGateway = FakeTerminalGateway(
            onExtract = { _, targetUsrDir ->
                val bin = File(targetUsrDir, "bin").apply { mkdirs() }
                File(bin, "sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, true) }
                BootstrapExtractSummary(1L, 0L, 0L, 1L)
            },
            spawnError = TerminalGatewayException(
                TerminalErrorCode.NATIVE_LIBRARY_UNAVAILABLE,
                "原生终端库 libmars_native.so 不可用",
            ),
        )
        val nativeMissingBootstrap = WorkstationBootstrapManager(
            tempDir.resolve("native_missing").toFile(), nativeMissingGateway,
            WorkstationBootstrapManager.TERMUX_PACKAGE_NAME, true,
        )
        val nativeMissingController = WorkstationController(
            gatewayProvider = { nativeMissingGateway }, bootstrapManager = nativeMissingBootstrap,
            ioExecutor = inlineExecutor, workstationMode = true, emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        nativeMissingController.importBootstrapZipAsync { ByteArrayInputStream("valid".toByteArray()) }
        nativeMissingController.executeOneShotShellCommand("pwd") { result = it }
        assertEquals("NATIVE_LIBRARY_UNAVAILABLE", result?.environmentError)
        assertTrue(result?.output.orEmpty().contains("libmars_native.so"))
    }

    @Test
    fun importBootstrapTransitionsToReadyAndFailedStates(@TempDir tempDir: Path) {
        val bus = EmergencyStopBus { 200L }

        // 1. Failure path
        val failingGateway = FakeTerminalGateway(
            onExtract = { _, _ ->
                throw TerminalGatewayException(
                    code = TerminalErrorCode.SECURITY_VIOLATION,
                    userMessage = "zip-slip rejected",
                )
            },
        )
        val failingBootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("fail_case").toFile(),
            gateway = failingGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val failingController = WorkstationController(
            gatewayProvider = { failingGateway },
            bootstrapManager = failingBootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        failingController.importBootstrapZipAsync { ByteArrayInputStream("bad".toByteArray()) }
        val failedState = failingController.state().bootstrapState
        assertTrue(failedState is WorkstationBootstrapUiState.Failed)
        assertTrue(failingController.state().lastError.orEmpty().contains("SECURITY_VIOLATION"))

        // 2. Success path
        val successGateway = FakeTerminalGateway(
            onExtract = { _, targetUsrDir ->
                val bin = File(targetUsrDir, "bin").apply { mkdirs() }
                File(bin, "sh").apply {
                    writeText("#!/bin/sh\n")
                    setExecutable(true, true)
                }
                BootstrapExtractSummary(10L, 2L, 3L, 4096L)
            },
        )
        val okBootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("ok_case").toFile(),
            gateway = successGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val okController = WorkstationController(
            gatewayProvider = { successGateway },
            bootstrapManager = okBootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        okController.importBootstrapZipAsync { ByteArrayInputStream("valid-zip".toByteArray()) }
        val readyState = okController.state().bootstrapState
        assertTrue(readyState is WorkstationBootstrapUiState.Ready)
        assertNull(okController.state().lastError)
    }

    @Test
    fun startShellUsesTermuxEnvWhenReadyAndFallsBackToSystemShellWhenNotInstalled(@TempDir tempDir: Path) {
        val bus = EmergencyStopBus { 300L }

        // Case A: Bootstrap NOT installed -> falls back to /system/bin/sh smoke mode.
        val fallbackGateway = FakeTerminalGateway()
        val uninitBootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.resolve("smoke").toFile(),
            gateway = fallbackGateway,
            currentPackageName = "org.mobileagent.v2.app",
            workstationMode = false,
        )
        val fallbackController = WorkstationController(
            gatewayProvider = { fallbackGateway },
            bootstrapManager = uninitBootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = false,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        fallbackController.startOrRestartShellAsync(cols = 90, rows = 30)

        val fallbackCfg = fallbackGateway.lastSpawnConfig
        assertNotNull(fallbackCfg)
        assertEquals(WorkstationController.DEFAULT_SYSTEM_SHELL_PATH, fallbackCfg!!.program)
        assertEquals(90, fallbackCfg.cols)
        assertEquals(30, fallbackCfg.rows)
        val fallbackRun = fallbackController.state().terminalState as TerminalRunState.Running
        assertTrue(fallbackRun.isSystemShellFallback)
        assertTrue(fallbackRun.shellLabel.contains("系统 Shell 冒烟模式"))

        // Case B: Bootstrap installed with bash -> launches $PREFIX/bin/bash with Termux environment.
        val termuxRoot = tempDir.resolve("termux").toFile()
        val termuxGateway = FakeTerminalGateway(
            onExtract = { _, targetUsrDir ->
                val bin = File(targetUsrDir, "bin").apply { mkdirs() }
                File(bin, "sh").apply {
                    writeText("#!/bin/sh\n")
                    setExecutable(true, true)
                }
                File(bin, "bash").apply {
                    writeText("#!/bin/bash\n")
                    setExecutable(true, true)
                }
                BootstrapExtractSummary(20L, 4L, 5L, 8192L)
            },
        )
        val termuxBootstrap = WorkstationBootstrapManager(
            filesDir = termuxRoot,
            gateway = termuxGateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        termuxBootstrap.installFromInputStream { ByteArrayInputStream("zip".toByteArray()) }

        val termuxController = WorkstationController(
            gatewayProvider = { termuxGateway },
            bootstrapManager = termuxBootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )
        termuxController.startOrRestartShellAsync(cols = 100, rows = 36)

        val termuxCfg = termuxGateway.lastSpawnConfig!!
        assertEquals(File(termuxBootstrap.prefixDir, "bin/bash").absolutePath, termuxCfg.program)
        assertEquals(termuxBootstrap.prefixDir.absolutePath, termuxCfg.env["PREFIX"])
        assertEquals(termuxBootstrap.homeDir.absolutePath, termuxCfg.env["HOME"])
        assertEquals("${termuxBootstrap.prefixDir.absolutePath}/bin", termuxCfg.env["PATH"])
        assertEquals("${termuxBootstrap.prefixDir.absolutePath}/lib", termuxCfg.env["LD_LIBRARY_PATH"])
        val termuxRun = termuxController.state().terminalState as TerminalRunState.Running
        assertFalse(termuxRun.isSystemShellFallback)
    }

    @Test
    fun detachAndReattachPreservesActiveSessionAndEmergencyStopHaltsTerminal(@TempDir tempDir: Path) {
        val bus = EmergencyStopBus { 400L }
        val gateway = FakeTerminalGateway()
        TerminalEmergencyStopBinder.bind(
            bus = bus,
            gatewayProvider = { gateway },
            executor = inlineExecutor,
        )
        val bootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val controller = WorkstationController(
            gatewayProvider = { gateway },
            bootstrapManager = bootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )

        val initialStates = mutableListOf<WorkstationUiState>()
        val token1 = controller.attachUi(dispatchUi = { it() }, listener = { initialStates.add(it) })
        controller.startOrRestartShellAsync(cols = 80, rows = 24)
        controller.updateFontSizeSp(16f)
        controller.updateScrollOffsetLines(12)

        assertTrue(controller.hasActiveSession())
        val firstSnap = controller.pollScreenSnapshot()
        assertNotNull(firstSnap)
        // dirty_version short-circuit returns null when unchanged.
        assertNull(controller.pollScreenSnapshot(firstSnap!!.dirtyVersion))

        // Simulate Activity rotation: detach old UI and attach new UI.
        controller.detachUi(token1)
        assertTrue(controller.hasActiveSession())
        assertEquals(0, gateway.killAllCalls)

        val reattachedStates = mutableListOf<WorkstationUiState>()
        val token2 = controller.attachUi(dispatchUi = { it() }, listener = { reattachedStates.add(it) })
        assertTrue(reattachedStates.isNotEmpty())
        val replayed = reattachedStates.last()
        assertTrue(replayed.terminalState is TerminalRunState.Running)
        assertEquals(16f, replayed.fontSizeSp)
        assertEquals(12, replayed.scrollOffsetLines)

        // Trigger emergency stop -> kills active sessions and transitions state to HaltedByEmergencyStop.
        controller.triggerEmergencyStop()
        assertTrue(bus.isKilled())
        assertEquals(1, gateway.killAllCalls)
        assertFalse(controller.hasActiveSession())
        assertEquals(TerminalRunState.HaltedByEmergencyStop, controller.state().terminalState)
        assertEquals(TerminalRunState.HaltedByEmergencyStop, reattachedStates.last().terminalState)

        controller.detachUi(token2)
    }

    @Test
    fun headerDetailsExpandedDefaultsCollapsedAndSurvivesDetachAndReattach(@TempDir tempDir: Path) {
        val bus = EmergencyStopBus { 500L }
        val gateway = FakeTerminalGateway()
        val bootstrap = WorkstationBootstrapManager(
            filesDir = tempDir.toFile(),
            gateway = gateway,
            currentPackageName = WorkstationBootstrapManager.TERMUX_PACKAGE_NAME,
            workstationMode = true,
        )
        val controller = WorkstationController(
            gatewayProvider = { gateway },
            bootstrapManager = bootstrap,
            ioExecutor = inlineExecutor,
            workstationMode = true,
            emergencyStopBus = bus,
            enableBackgroundPoller = false,
        )

        assertFalse(controller.state().headerDetailsExpanded)

        val states1 = mutableListOf<WorkstationUiState>()
        val token1 = controller.attachUi(dispatchUi = { it() }, listener = { states1.add(it) })
        assertFalse(states1.last().headerDetailsExpanded)

        controller.toggleHeaderDetails()
        assertTrue(controller.state().headerDetailsExpanded)
        assertTrue(states1.last().headerDetailsExpanded)

        // Simulate Activity rotation: detach and reattach must preserve expanded header state.
        controller.detachUi(token1)
        val states2 = mutableListOf<WorkstationUiState>()
        val token2 = controller.attachUi(dispatchUi = { it() }, listener = { states2.add(it) })
        assertTrue(states2.last().headerDetailsExpanded)

        // Toggle back to collapsed and verify persistence across another detach/attach.
        controller.toggleHeaderDetails()
        assertFalse(controller.state().headerDetailsExpanded)
        controller.detachUi(token2)

        val states3 = mutableListOf<WorkstationUiState>()
        val token3 = controller.attachUi(dispatchUi = { it() }, listener = { states3.add(it) })
        assertFalse(states3.last().headerDetailsExpanded)
        controller.detachUi(token3)
    }

    @Test
    fun shellReportsSanitizedCompletionFailureAndInterruptAfterLeavingThePanel(@TempDir tempDir: Path) {
        val gateway = FakeTerminalGateway()
        val board = CrossModuleActivityBoard()
        var chatSession = "before-switch"
        val controller = WorkstationController(
            gatewayProvider = { gateway },
            bootstrapManager = WorkstationBootstrapManager(
                filesDir = tempDir.toFile(), gateway = gateway,
                currentPackageName = "org.mobileagent.v2.app", workstationMode = false,
            ),
            ioExecutor = inlineExecutor,
            workstationMode = false,
            emergencyStopBus = EmergencyStopBus(),
            enableBackgroundPoller = false,
            activityBoard = board,
            activitySessionId = { chatSession },
        )
        val binding = controller.attachUi(dispatchUi = { it() }, listener = {})
        controller.setInputMode(WorkstationInputMode.SHELL)
        controller.submitDualModeInput("检查测试")
        val session = gateway.lastSession()
        val commandId = session.lastCommandId()
        assertEquals(Status.RUNNING, board.recent(chatSession).single().status)
        controller.detachUi(binding)
        chatSession = "after-switch"
        session.output = "${session.lastInput}\n@M+$commandId\n十二项通过。 token=fixture-secret\n@M-$commandId:0"
        controller.pollSessionTickOnce()

        assertEquals(Status.SUCCEEDED, board.recent("before-switch").single().status)
        val crossPanelData = checkNotNull(board.promptData(chatSession)).text
        assertTrue("十二项通过" in crossPanelData)
        assertFalse("fixture-secret" in crossPanelData)

        controller.submitDualModeInput("检查失败用例")
        val failedId = session.lastCommandId()
        session.output = "@M+$failedId\njava.lang.IllegalStateException: internal-detail\n@M-$failedId:1"
        controller.pollSessionTickOnce()
        assertEquals(Status.FAILED, board.recent(chatSession).first().status)
        assertFalse("internal-detail" in board.recent(chatSession).first().summary)

        controller.submitDualModeInput("等待终端输入")
        val waitingId = session.lastCommandId()
        session.output = "@M+$waitingId\n等待输入"
        controller.submitDualModeInput("用户的输入")
        assertEquals("用户的输入\n", session.lastInput)
        controller.sendInputAsync(byteArrayOf(3))
        assertEquals(Status.BLOCKED, board.recent(chatSession).first().status)
        assertTrue("已发送中断" in board.recent(chatSession).first().summary)
        session.output = "@M+$waitingId\n@M-$waitingId:0"
        controller.pollSessionTickOnce()
        assertEquals(Status.BLOCKED, board.recent(chatSession).first().status)
    }

    private class FakeTerminalGateway(
        private val onExtract: (String, String) -> BootstrapExtractSummary = { _, _ ->
            BootstrapExtractSummary(1L, 0L, 0L, 1L)
        },
        var onSpawn: (FakeSession) -> Unit = {},
        private val spawnError: Throwable? = null,
    ) : TerminalEngineGateway {
        var spawnCalls = 0
        var extractCalls = 0
        var killAllCalls = 0
        var lastSpawnConfig: TerminalSessionConfig? = null
        private val sessions = mutableListOf<FakeSession>()

        fun lastSession(): FakeSession = sessions.last()

        override fun spawnSession(config: TerminalSessionConfig): TerminalSessionHandle {
            spawnCalls += 1
            spawnError?.let { throw it }
            lastSpawnConfig = config
            val s = FakeSession("fake_term_$spawnCalls", config.cols, config.rows)
            sessions.add(s)
            onSpawn(s)
            return s
        }

        override fun extractBootstrapZip(zipPath: String, targetUsrDir: String): BootstrapExtractSummary {
            extractCalls += 1
            return onExtract(zipPath, targetUsrDir)
        }

        override fun activeSessionCount(): Int = sessions.size

        override fun killAllActiveSessions(): Int {
            killAllCalls += 1
            val count = sessions.size
            sessions.forEach { it.killProcessGroup() }
            sessions.clear()
            return count
        }

        override fun close() {
            killAllActiveSessions()
        }
    }

    private class FakeSession(
        override val sessionId: String,
        private var cols: Int,
        private var rows: Int,
    ) : TerminalSessionHandle {
        private var dirtyVersion = 1L
        private var killed = false
        var output = "fake_prompt$"
        var exitStatus: TerminalExitStatus? = null
        var lastInput = ""

        fun lastCommandId(): String = lastInput.substringAfter("'@M+' '", "").substringBefore("'")
            .also { check(it.length == 10) }

        override fun writeInput(data: ByteArray): Long {
            lastInput = data.toString(Charsets.UTF_8)
            dirtyVersion += 1L
            return data.size.toLong()
        }

        override fun resize(cols: Int, rows: Int) {
            this.cols = cols
            this.rows = rows
            dirtyVersion += 1L
        }

        override fun tryWait(): TerminalExitStatus? =
            if (killed) TerminalExitStatus(null, 9, false) else exitStatus

        override fun plainTextSnapshot(maxLines: Int): String = output

        override fun screenSnapshot(): TerminalScreenSnapshot = TerminalScreenSnapshot(
            dirtyVersion = dirtyVersion,
            cols = cols,
            rows = rows,
            lines = listOf(
                TerminalScreenLine(
                    row = 0,
                    text = "fake_prompt$",
                    spans = listOf(
                        TerminalScreenSpan(
                            text = "fake_prompt$",
                            fg = TerminalColorStyle.Default,
                            bg = TerminalColorStyle.Default,
                            bold = false,
                            italic = false,
                            underline = false,
                            inverse = false,
                        ),
                    ),
                ),
            ),
        )

        override fun killProcessGroup(): TerminalExitStatus {
            killed = true
            return TerminalExitStatus(null, 9, false)
        }

        override fun close() = Unit
    }
}
