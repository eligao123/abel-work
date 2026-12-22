package org.mobileagent.v2.app.terminal

import org.mobileagent.v2.app.ui.timeline.ExecutionTraceEvent
import org.mobileagent.v2.app.CrossModuleActivityBoard
import org.mobileagent.v2.app.CrossModuleActivityBoard.Module.WORKSTATION
import org.mobileagent.v2.app.CrossModuleActivityBoard.Status
import org.mobileagent.v2.app.EmergencyStopBus
import org.mobileagent.v2.app.EmergencyStopSource
import org.mobileagent.v2.app.skill.WorkstationSkillBridge
import org.mobileagent.v2.kernel.skill.ApplyProposalResult
import org.mobileagent.v2.kernel.skill.CuratorOperationResult
import org.mobileagent.v2.spi.skill.SkillDomain
import org.mobileagent.v2.spi.skill.SkillLifecycle
import org.mobileagent.v2.spi.skill.SkillProposal
import org.mobileagent.v2.spi.skill.SkillSpec
import org.mobileagent.v2.spi.skill.TraceStepRecord
import org.mobileagent.v2.spi.skill.UnifiedTraceEvent
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class WorkstationInputMode {
    AI,
    SHELL,
}

enum class DexRightTab {
    TERMINAL,
    DIFF,
}

sealed class WorkstationBootstrapUiState {
    data class NotInstalled(
        val isTermuxPackage: Boolean,
        val compatibilityHint: String?,
        val detail: String,
    ) : WorkstationBootstrapUiState()

    data class Installing(val detail: String = "Bootstrap 安装中...") : WorkstationBootstrapUiState()

    data class Ready(
        val prefixPath: String,
        val shellPath: String,
        val meta: BootstrapMeta,
        val isTermuxPackage: Boolean,
        val compatibilityHint: String?,
    ) : WorkstationBootstrapUiState()

    data class Failed(
        val detail: String,
        val isTermuxPackage: Boolean,
        val compatibilityHint: String?,
    ) : WorkstationBootstrapUiState()
}

sealed class TerminalRunState {
    data object Idle : TerminalRunState()

    data class Running(
        val sessionId: String,
        val shellLabel: String,
        val isSystemShellFallback: Boolean,
    ) : TerminalRunState()

    data class Exited(
        val code: Int?,
        val signal: Int?,
    ) : TerminalRunState()

    data object HaltedByEmergencyStop : TerminalRunState()
}

data class OneShotShellResult(
    val exitCode: Int?,
    val output: String,
    val elapsedMs: Long,
    val timedOut: Boolean = false,
    val environmentError: String? = null,
)

data class WorkstationUiState(
    val workstationMode: Boolean = false,
    val workspacePath: String = "",
    val bootstrapState: WorkstationBootstrapUiState = WorkstationBootstrapUiState.NotInstalled(
        isTermuxPackage = false,
        compatibilityHint = null,
        detail = "尚未检查工作站引导包状态",
    ),
    val notificationState: NotificationPermissionState = NotificationPermissionState.ENABLED,
    val terminalState: TerminalRunState = TerminalRunState.Idle,
    val agentState: AgentRunState = AgentRunState.Idle,
    val chatItems: List<WorkstationChatItem> = emptyList(),
    val inputMode: WorkstationInputMode = WorkstationInputMode.AI,
    val executionMode: WorkstationExecutionMode = WorkstationExecutionMode.STANDARD,
    val inputDraft: String = "",
    val rawTerminalInputEnabled: Boolean = false,
    val headerDetailsExpanded: Boolean = false,
    val skillPanelExpanded: Boolean = false,
    val pendingSkillProposals: List<SkillProposal> = emptyList(),
    val managedSkills: List<SkillSpec> = emptyList(),
    val skillVersionCounts: Map<String, Int> = emptyMap(),
    val skillStatusNote: String? = null,
    val terminalDrawerExpanded: Boolean = false,
    val recentShellCommands: List<String> = emptyList(),
    val dexRightTab: DexRightTab = DexRightTab.TERMINAL,
    val lastError: String? = null,
    val cols: Int = TerminalSessionConfig.DEFAULT_COLS,
    val rows: Int = TerminalSessionConfig.DEFAULT_ROWS,
    val scrollOffsetLines: Int = 0,
    val fontSizeSp: Float = DEFAULT_FONT_SIZE_SP,
) {
    companion object {
        const val DEFAULT_FONT_SIZE_SP: Float = 13f
        const val MIN_FONT_SIZE_SP: Float = 9f
        const val MAX_FONT_SIZE_SP: Float = 24f
        const val MIN_VIEWPORT_COLS: Int = 20
        const val MAX_VIEWPORT_COLS: Int = 240
        const val MIN_VIEWPORT_ROWS: Int = 8
        const val MAX_VIEWPORT_ROWS: Int = 120
        const val MAX_RECENT_SHELL_COMMANDS: Int = 8
    }
}

/**
 * Pure Kotlin state machine and async coordinator for the 6th Workstation tab.
 *
 * Lives inside `TaskRuntime` so active PTY sessions, Agent runs, L2 approval cards, red/green Diff
 * reviews, dual-mode input drafts, and drawer states survive Activity rotation and DeX resize via
 * [attachUi] / [detachUi].
 *
 * Strictly lazy: construction and [refreshStatusAsync] never touch native `.so` libraries;
 * native calls occur on [ioExecutor] only when the user imports a Bootstrap zip, starts a shell,
 * or triggers an Agent command.
 */
class WorkstationController(
    private val gatewayProvider: () -> TerminalEngineGateway,
    private val bootstrapManager: WorkstationBootstrapManager,
    private val ioExecutor: Executor,
    private val workstationMode: Boolean,
    private val notificationStateProvider: () -> NotificationPermissionState = {
        NotificationPermissionState.ENABLED
    },
    private val emergencyStopBus: EmergencyStopBus = EmergencyStopBus.GLOBAL,
    private val systemFallbackShellPath: String = DEFAULT_SYSTEM_SHELL_PATH,
    private val enableBackgroundPoller: Boolean = true,
    private val workspaceRootProvider: () -> File = { bootstrapManager.homeDir.takeIf { it.isDirectory } ?: bootstrapManager.filesDir },
    private val orchestratorFactory: ((WorkstationOrchestratorCallbacks) -> WorkstationAgentOrchestrator)? = null,
    private val externalAgentCallbacks: WorkstationOrchestratorCallbacks = WorkstationOrchestratorCallbacks.NO_OP,
    private val skillBridge: WorkstationSkillBridge? = null,
    dispatchUi: (() -> Unit) -> Unit = { it() },
    onStateChanged: (WorkstationUiState) -> Unit = {},
    private val activityBoard: CrossModuleActivityBoard? = null,
    private val activitySessionId: () -> String? = { null },
    private val bundledBootstrapProvider: (() -> InputStream)? = null,
) {
    private data class UiBinding(
        val token: Long,
        val dispatchUi: (() -> Unit) -> Unit,
        val listener: (WorkstationUiState) -> Unit,
    )

    private val stateLock = Any()
    private val sessionLock = Any()
    private val orchestratorLock = Any()
    private val bindingTokens = AtomicLong(1L)
    private val pollSchedulerLock = Any()
    private var shellCommand: ShellCommand? = null
    private val oneShotSession = AtomicReference<TerminalSessionHandle?>(null)
    private val oneShotRunning = AtomicBoolean(false)
    private val bootstrapInstallInFlight = AtomicBoolean(false)
    private val bundledBootstrapAttempted = AtomicBoolean(false)

    private class ShellCommand(val goal: String, val chatSessionId: String?) {
        val id = UUID.randomUUID().toString().replace("-", "").take(10)
        val startMarker = Regex("(?m)^@M\\+$id$")
        val endMarker = Regex("(?m)^@M-$id:([0-9]{1,3})$")
        private val escaped = goal.replace("'", "'\"'\"'")
        var started = false

        // Keep the command in the interactive shell so changes to cwd and environment persist.
        // The split marker never appears verbatim in the echoed input.
        fun input(): ByteArray = (
            "__mars_status=$?; command printf '\\n%s%s\\n' '@M+' '$id'; " +
                "(exit \"\$__mars_status\"); eval '$escaped'; __mars_status=$?; " +
                "command printf '\\n%s%s:%s\\n' '@M-' '$id' \"\$__mars_status\"; (exit \"\$__mars_status\")\n"
            ).toByteArray(StandardCharsets.UTF_8)
    }

    @Volatile
    private var uiBinding: UiBinding? = UiBinding(1L, dispatchUi, onStateChanged)

    @Volatile
    private var current = WorkstationUiState(
        workstationMode = workstationMode,
        workspacePath = runCatching { workspaceRootProvider().absolutePath }.getOrDefault(""),
    )

    @Volatile
    private var activeSession: TerminalSessionHandle? = null

    @Volatile
    private var latestSnapshot: TerminalScreenSnapshot? = null

    @Volatile
    private var latestDirtyVersion: Long = NO_DIRTY_VERSION

    @Volatile
    private var orchestratorInstance: WorkstationAgentOrchestrator? = null

    @Volatile
    private var lastSubmittedAiPrompt: String = ""

    @Volatile
    private var lastDistilledRunId: String? = null

    @Volatile
    private var lastActiveProjectDir: String? = null

    private val uiVisible = AtomicBoolean(false)
    private var pollScheduler: ScheduledExecutorService? = null
    private var pollFuture: ScheduledFuture<*>? = null

    private val emergencyKillHook: (EmergencyStopSource) -> Unit = { _ ->
        oneShotSession.getAndSet(null)?.let { session ->
            runCatching { session.killProcessGroup() }
            runCatching { session.close() }
        }
        synchronized(sessionLock) {
            activeSession = null
            finishShellCommand(Status.BLOCKED, "急停已触发，命令已中止。")
        }
        stopSnapshotPoller()
        updateState { state ->
            state.copy(
                terminalState = TerminalRunState.HaltedByEmergencyStop,
                lastError = "已触发全局急停，活动终端进程组已中止",
            )
        }
    }

    init {
        emergencyStopBus.addKillHook(emergencyKillHook)
    }

    fun state(): WorkstationUiState = current

    fun latestDirtyVersion(): Long = latestDirtyVersion

    fun hasActiveSession(): Boolean = activeSession != null

    /** Attaches a UI listener on Activity creation and immediately replays the latest state. */
    fun attachUi(
        dispatchUi: (() -> Unit) -> Unit,
        listener: (WorkstationUiState) -> Unit,
    ): Long {
        val token = bindingTokens.incrementAndGet()
        uiBinding = UiBinding(token, dispatchUi, listener)
        val snapshot = current
        dispatchUi { listener(snapshot) }
        return token
    }

    /** Detaches a UI listener on Activity destruction without killing active shell/agent runs. */
    fun detachUi(token: Long) {
        val binding = uiBinding
        if (binding != null && binding.token == token) {
            uiBinding = null
            uiVisible.set(false)
            stopSnapshotPollerIfIdle()
        }
    }

    fun setViewportVisible(visible: Boolean) {
        uiVisible.set(visible)
        if (visible && activeSession != null) {
            startSnapshotPollerIfNeeded()
        } else stopSnapshotPollerIfIdle()
    }

    fun updateFontSizeSp(fontSizeSp: Float) {
        val clamped = fontSizeSp.coerceIn(
            WorkstationUiState.MIN_FONT_SIZE_SP,
            WorkstationUiState.MAX_FONT_SIZE_SP,
        )
        synchronized(stateLock) {
            current = current.copy(fontSizeSp = clamped)
        }
    }

    fun updateScrollOffsetLines(offsetLines: Int) {
        val clamped = offsetLines.coerceAtLeast(0)
        synchronized(stateLock) {
            current = current.copy(scrollOffsetLines = clamped)
        }
    }

    fun updateInputDraft(draft: String) {
        synchronized(stateLock) {
            if (current.inputDraft != draft) {
                current = current.copy(inputDraft = draft)
            }
        }
    }

    fun setInputMode(mode: WorkstationInputMode) {
        updateState { state ->
            if (state.inputMode == mode) state else state.copy(inputMode = mode)
        }
    }

    fun currentExecutionMode(): WorkstationExecutionMode = state().executionMode

    fun setExecutionMode(mode: WorkstationExecutionMode) {
        updateState { state ->
            if (state.executionMode == mode) state else state.copy(executionMode = mode)
        }
    }

    fun toggleRawTerminalInput() {
        updateState { state ->
            state.copy(rawTerminalInputEnabled = !state.rawTerminalInputEnabled)
        }
    }

    fun toggleHeaderDetails() {
        updateState { state ->
            state.copy(headerDetailsExpanded = !state.headerDetailsExpanded)
        }
    }

    fun toggleSkillPanel() {
        var expandedNow = false
        updateState { state ->
            expandedNow = !state.skillPanelExpanded
            state.copy(skillPanelExpanded = expandedNow)
        }
        if (expandedNow) {
            refreshSkillsAsync()
        }
    }

    fun refreshSkillsAsync(statusNote: String? = null) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            runCatching { bridge.buildUiSummary() }.onSuccess { summary ->
                updateState { state ->
                    state.copy(
                        pendingSkillProposals = summary.pendingProposals,
                        managedSkills = summary.skills,
                        skillVersionCounts = summary.versionCounts,
                        skillStatusNote = statusNote ?: state.skillStatusNote,
                    )
                }
            }
        }
    }

    fun approveSkillProposalAsync(proposalId: String) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            val note = when (val res = bridge.approveProposalByHostUi(proposalId)) {
                is ApplyProposalResult.Applied -> "已采纳提案：${res.spec.skillId} v${res.spec.governance.version}"
                is ApplyProposalResult.Rejected -> "提案采纳被拒：${res.code} (${res.reason})"
            }
            refreshSkillsNow(bridge, note)
        }
    }

    fun rejectSkillProposalAsync(proposalId: String) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            val rejected = bridge.rejectProposalByHostUi(proposalId)
            val note = if (rejected) "已拒绝提案 $proposalId" else "提案状态已变更"
            refreshSkillsNow(bridge, note)
        }
    }

    fun toggleSkillPinnedAsync(skillId: String) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            val currentSkill = current.managedSkills.firstOrNull { it.skillId == skillId }
            val targetPinned = !(currentSkill?.governance?.pinned ?: false)
            val note = when (val res = bridge.setPinnedByHostUi(skillId, targetPinned)) {
                is CuratorOperationResult.Success ->
                    if (res.spec.governance.pinned) "已置顶 $skillId（免老化）" else "已取消置顶 $skillId"
                is CuratorOperationResult.Rejected -> "置顶操作失败：${res.code}"
            }
            refreshSkillsNow(bridge, note)
        }
    }

    fun toggleSkillLockedAsync(skillId: String) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            val currentSkill = current.managedSkills.firstOrNull { it.skillId == skillId }
            val targetLocked = !(currentSkill?.governance?.locked ?: false)
            val note = when (val res = bridge.setLockedByHostUi(skillId, targetLocked)) {
                is CuratorOperationResult.Success ->
                    if (res.spec.governance.locked) "已锁定 $skillId（禁止提案覆写）" else "已解锁 $skillId"
                is CuratorOperationResult.Rejected -> "锁定操作失败：${res.code}"
            }
            refreshSkillsNow(bridge, note)
        }
    }

    fun rollbackOrRestoreSkillAsync(skillId: String) {
        val bridge = skillBridge ?: return
        ioExecutor.execute {
            val skill = current.managedSkills.firstOrNull { it.skillId == skillId }
            val note = if (skill?.governance?.lifecycle == SkillLifecycle.ARCHIVED) {
                when (val res = bridge.restoreArchivedByHostUi(skillId)) {
                    is CuratorOperationResult.Success -> "已恢复归档技能 $skillId"
                    is CuratorOperationResult.Rejected -> "恢复失败：${res.code}"
                }
            } else {
                val currentVer = skill?.governance?.version ?: 1
                val previousVer = bridge.listVersionNumbers(skillId).filter { it < currentVer }.maxOrNull()
                if (previousVer == null) {
                    "无更早版本可回滚：$skillId"
                } else {
                    when (val res = bridge.rollbackToVersionByHostUi(skillId, previousVer)) {
                        is CuratorOperationResult.Success -> "已回滚 $skillId 至 v$previousVer"
                        is CuratorOperationResult.Rejected -> "回滚失败：${res.code}"
                    }
                }
            }
            refreshSkillsNow(bridge, note)
        }
    }

    private fun refreshSkillsNow(bridge: WorkstationSkillBridge, statusNote: String?) {
        runCatching { bridge.buildUiSummary() }.onSuccess { summary ->
            updateState { state ->
                state.copy(
                    pendingSkillProposals = summary.pendingProposals,
                    managedSkills = summary.skills,
                    skillVersionCounts = summary.versionCounts,
                    skillStatusNote = statusNote,
                )
            }
        }
    }

    fun toggleTerminalDrawer() {
        updateState { state ->
            state.copy(terminalDrawerExpanded = !state.terminalDrawerExpanded)
        }
    }

    fun setDexRightTab(tab: DexRightTab) {
        updateState { state ->
            if (state.dexRightTab == tab) state else state.copy(dexRightTab = tab)
        }
    }

    fun applyRecentShellCommand(command: String) {
        updateState { state ->
            state.copy(
                inputMode = WorkstationInputMode.SHELL,
                inputDraft = command,
            )
        }
    }

    /** Submits the native dual-mode input bar in either AI Agent mode or Shell PTY mode. */
    fun submitDualModeInput(rawText: String = current.inputDraft) {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty()) return

        when (current.inputMode) {
            WorkstationInputMode.AI -> submitAiTask(trimmed)
            WorkstationInputMode.SHELL -> {
                val nextHistory = buildList {
                    add(trimmed)
                    current.recentShellCommands.filterNot { it == trimmed }
                        .take(WorkstationUiState.MAX_RECENT_SHELL_COMMANDS - 1)
                        .forEach(::add)
                }
                updateState {
                    it.copy(
                        inputDraft = "",
                        recentShellCommands = nextHistory,
                        terminalDrawerExpanded = true,
                        lastError = null,
                    )
                }
                startOrRestartShellInternal(current.cols, current.rows, ShellCommand(trimmed, activitySessionId()))
            }
        }
    }

    internal fun startVoiceTask(goal: String, canStart: () -> Boolean, sessionId: String? = null): Boolean =
        startProjectTask(goal, canStart, sessionId, requirePlanApproval = true, activeProjectDir = null)

    fun startProjectTask(
        goal: String,
        canStart: () -> Boolean = { true },
        sessionId: String? = activitySessionId(),
        requirePlanApproval: Boolean = true,
        activeProjectDir: String? = null,
        executionMode: WorkstationExecutionMode? = null,
    ): Boolean {
        if (!canStart()) return false
        lastSubmittedAiPrompt = goal
        skillBridge?.let { bridge ->
            if (bridge.currentFrozenSnapshot() == null) {
                ioExecutor.execute { runCatching { bridge.startSessionPrefix() } }
            }
        }
        val orchestrator = getOrCreateOrchestrator()
        if (orchestrator == null) {
            updateState { it.copy(lastError = "工作站 AI 编排器尚未配置") }
            activityBoard?.record(WORKSTATION, Status.FAILED, goal, "工作区任务暂时无法启动。", sessionId)
            return false
        }
        val effectiveMode = executionMode ?: state().executionMode
        val bootstrapReady = runCatching(bootstrapManager::inspectStatus).getOrNull() is BootstrapStatus.Installed
        val notice = if (bootstrapReady) {
            probeInstalledToolchainNotice()
        } else {
            "当前尚未导入 Termux 引导包：可正常生成与修改项目文件，导入 bootstrap-aarch64.zip 后可解锁 Python/Node/Git 自动运行与测试。"
        }
        return orchestrator.startProjectTask(
            userPrompt = goal,
            canStart = canStart,
            preservePendingReview = false,
            chatSessionId = sessionId,
            requirePlanApproval = requirePlanApproval,
            activeProjectDir = activeProjectDir ?: lastActiveProjectDir,
            runtimeNotice = notice,
            executionMode = effectiveMode,
        )
    }

    fun pendingPlanRunId(sessionId: String? = null): String? =
        orchestratorInstance?.pendingPlanRunId(sessionId)

    fun approvePlan(runId: String): Boolean =
        getOrCreateOrchestrator()?.approvePlan(runId) == true

    fun revisePlan(runId: String, feedback: String): Boolean =
        getOrCreateOrchestrator()?.revisePlan(runId, feedback) == true

    fun cancelPlan(runId: String): Boolean =
        getOrCreateOrchestrator()?.cancelPlan(runId) == true

    /** Stops snapshot polling, active agent runs, and all PTY sessions during explicit app exit. */
    fun shutdownForAppExit() {
        stopSnapshotPoller()
        runCatching { orchestratorInstance?.cancelForAppExit() }
        runCatching { gatewayProvider().killAllActiveSessions() }
    }

    /** Exports a generated project directory from POSIX workspace to a destination (e.g. MarsWorkspace). */
    fun exportProjectFiles(projectRelDir: String, writeRelative: (String, ByteArray) -> String): List<String> {
        val root = workspaceRootProvider().canonicalFile
        val cleanRel = projectRelDir.trim().replace('\\', '/').trim('/')
        require(cleanRel.isNotEmpty() && !cleanRel.contains("..")) { "非法项目目录路径" }
        val source = File(root, cleanRel).canonicalFile
        require(source.path == root.path || source.path.startsWith("${root.path}${File.separator}")) {
            "项目目录越出工作区边界"
        }
        require(source.isDirectory) { "项目目录不存在：$cleanRel" }
        val exported = mutableListOf<String>()
        fun walk(dir: File) {
            for (child in dir.listFiles().orEmpty().sortedBy { it.name }) {
                if (child.name in setOf(".git", "__pycache__", ".venv", "venv", "node_modules")) continue
                val rel = child.canonicalPath.removePrefix(root.path).trimStart(File.separatorChar)
                    .replace(File.separatorChar, '/')
                if (WorkstationPolicyGate.isSensitivePath(rel)) continue
                if (child.isDirectory) {
                    walk(child)
                } else if (child.isFile && child.length() <= 512L * 1024L) {
                    exported += writeRelative(rel, child.readBytes())
                }
            }
        }
        walk(source)
        return exported
    }

    private fun submitAiTask(
        goal: String, voiceAdmission: (() -> Boolean)? = null, sessionId: String? = activitySessionId(),
    ): Boolean {
        if (voiceAdmission?.invoke() == false) return false
        lastSubmittedAiPrompt = goal
        if (voiceAdmission == null) updateState { it.copy(inputDraft = "", lastError = null) }
        skillBridge?.let { bridge ->
            if (bridge.currentFrozenSnapshot() == null) {
                ioExecutor.execute { runCatching { bridge.startSessionPrefix() } }
            }
        }
        val orchestrator = getOrCreateOrchestrator()
        if (orchestrator == null) {
            updateState { it.copy(lastError = "工作站 AI 编排器尚未配置") }
            activityBoard?.record(WORKSTATION, Status.FAILED, goal, "工作区任务暂时无法启动。", sessionId)
            return false
        }
        if (voiceAdmission != null) {
            return orchestrator.tryStartTask(goal, voiceAdmission, preservePendingReview = true, chatSessionId = sessionId)
        }
        orchestrator.startTask(goal, sessionId)
        return true
    }

    fun approvePendingL2(approvalId: String) {
        getOrCreateOrchestrator()?.approvePendingL2(approvalId)
    }

    fun rejectPendingL2(approvalId: String, reason: String = "用户拒绝执行此高危操作") {
        getOrCreateOrchestrator()?.rejectPendingL2(approvalId, reason)
    }

    fun confirmFinalReview(runId: String) {
        getOrCreateOrchestrator()?.confirmFinalReview(runId)
    }

    fun rollbackFinalReview(runId: String) {
        getOrCreateOrchestrator()?.rollbackFinalReview(runId)
    }

    fun toggleReadOnlyGroup(cardId: String) {
        getOrCreateOrchestrator()?.toggleReadOnlyGroup(cardId)
    }

    /** Resolves current shell program and environment map for controlled PTY tool calls. */
    fun resolveShellProgramAndEnv(): Pair<String, Map<String, String>> {
        val status = bootstrapManager.inspectStatus()
        if (status is BootstrapStatus.Installed) {
            val bash = File(bootstrapManager.prefixDir, "bin/bash")
            val program = if (bash.isFile && bash.canExecute()) bash.absolutePath else status.shellPath
            val env = LinkedHashMap(bootstrapManager.buildTermuxEnvironment())
            val androidJar = File(bootstrapManager.prefixDir, "share/android/android.jar")
            if (androidJar.isFile) {
                env["ANDROID_JAR"] = androidJar.absolutePath
            }
            return program to env
        }
        val home = bootstrapManager.filesDir.absolutePath
        return systemFallbackShellPath to linkedMapOf("TERM" to "xterm-256color", "HOME" to home)
    }

    /** Runs one user supplied command in an isolated PTY and returns bounded terminal output. */
    fun executeOneShotShellCommand(
        command: String,
        timeoutMillis: Long = 30_000L,
        callback: (OneShotShellResult) -> Unit,
    ) {
        ioExecutor.execute {
            val startedAt = System.nanoTime()
            fun result(
                exitCode: Int?,
                output: String,
                timedOut: Boolean = false,
                environmentError: String? = null,
            ) = OneShotShellResult(
                exitCode,
                output,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt).coerceAtLeast(0L),
                timedOut,
                environmentError,
            )

            val generation = emergencyStopBus.dispatchGeneration()
            if (generation == null) {
                callback(result(null, "全局急停已触发，命令未执行。", environmentError = "EMERGENCY_STOP"))
                return@execute
            }
            val bootstrap = runCatching { bootstrapManager.inspectStatus() }.getOrNull()
            if (bootstrap !is BootstrapStatus.Installed) {
                callback(result(null, "工作站引导包未就绪，请前往「终端工作站」导入引导包。", environmentError = "BOOTSTRAP_NOT_READY"))
                return@execute
            }
            if (!oneShotRunning.compareAndSet(false, true)) {
                callback(result(null, "工作站已有本地 Shell 命令运行，本次命令未执行。", environmentError = "BUSY_OR_STOPPED"))
                return@execute
            }
            if (emergencyStopBus.dispatchGeneration() !== generation) {
                oneShotRunning.set(false)
                callback(result(null, "全局急停已触发，命令未执行。", environmentError = "EMERGENCY_STOP"))
                return@execute
            }
            val session = try {
                val (program, env) = resolveShellProgramAndEnv()
                gatewayProvider().spawnSession(
                    TerminalSessionConfig(
                        program = program,
                        args = listOf("-c", command),
                        env = env,
                        inheritEnv = true,
                        workingDir = workspaceRootProvider().absolutePath,
                        cols = 120,
                        rows = 40,
                        scrollbackLimit = TerminalSessionConfig.MAX_SCROLLBACK_LIMIT,
                    ),
                )
            } catch (error: Throwable) {
                val nativeMissing = error is TerminalGatewayException &&
                    error.code == TerminalErrorCode.NATIVE_LIBRARY_UNAVAILABLE
                val message = if (nativeMissing) {
                    "原生终端库 libmars_native.so 不可用，请安装包含 arm64-v8a 原生库的工作站版本后重试。"
                } else {
                    "工作站终端环境暂不可用，请前往「终端工作站」检查引导包状态。"
                }
                callback(result(null, message, environmentError = if (nativeMissing) "NATIVE_LIBRARY_UNAVAILABLE" else "PTY_START_FAILED"))
                oneShotRunning.set(false)
                return@execute
            }

            if (!oneShotSession.compareAndSet(null, session) || emergencyStopBus.dispatchGeneration() !== generation) {
                runCatching { session.killProcessGroup() }
                runCatching { session.close() }
                callback(result(null, "工作站命令正在运行或急停已触发，本次命令未执行。", environmentError = "BUSY_OR_STOPPED"))
                oneShotRunning.set(false)
                return@execute
            }

            try {
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis.coerceIn(1L, 30_000L))
                while (System.nanoTime() < deadline && emergencyStopBus.dispatchGeneration() === generation) {
                    val status = try {
                        session.tryWait()
                    } catch (_: Throwable) {
                        val stopped = emergencyStopBus.dispatchGeneration() !== generation
                        callback(
                            result(
                                null,
                                if (stopped) "全局急停已触发，命令已中止。" else "工作站终端执行失败。",
                                environmentError = if (stopped) "EMERGENCY_STOP" else "PTY_START_FAILED",
                            ),
                        )
                        return@execute
                    }
                    if (status != null) {
                        val code = status.code ?: status.signal?.let { 128 + it } ?: -1
                        callback(result(code, runCatching { session.plainTextSnapshot(2_000) }.getOrDefault("")))
                        return@execute
                    }
                    try {
                        Thread.sleep(20L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        runCatching { session.killProcessGroup() }
                        callback(result(null, "命令已中断。", environmentError = "INTERRUPTED"))
                        return@execute
                    }
                }
                if (emergencyStopBus.dispatchGeneration() !== generation) {
                    callback(result(null, "全局急停已触发，命令已中止。", environmentError = "EMERGENCY_STOP"))
                } else {
                    runCatching { session.killProcessGroup() }
                    val output = runCatching { session.plainTextSnapshot(2_000) }.getOrDefault("")
                    callback(result(124, "$output\n[COMMAND_TIMEOUT]", timedOut = true))
                }
            } finally {
                oneShotSession.compareAndSet(session, null)
                runCatching { session.close() }
                oneShotRunning.set(false)
            }
        }
    }

    private fun probeInstalledToolchainNotice(): String {
        val binDir = File(bootstrapManager.prefixDir, "bin")
        val probed = listOf("bash", "python3", "node", "git", "clang", "make", "javac", "aapt2", "d8", "apksigner", "zipalign", "gradle")
        val available = probed.filter { File(binDir, it).exists() }
        val missing = probed.filterNot { it in available }
        val androidJar = File(bootstrapManager.prefixDir, "share/android/android.jar")
        val canBuildLocalApk = listOf("javac", "aapt2", "d8", "apksigner").all { it in available } && androidJar.isFile
        return buildString {
            append("LOCAL_TOOLCHAIN_AVAILABLE: ").append(available.joinToString(", ").ifEmpty { "none" }).append(". ")
            append("NOT_INSTALLED: ").append(missing.joinToString(", ").ifEmpty { "none" }).append(". ")
            append("STRICT: ONLY use installed tools in verificationCommand and run_command (never invoke missing tools like node or gradle if NOT_INSTALLED). ")
            if (canBuildLocalApk) {
                append("LOCAL_APK_BUILD_READY: To build a standalone original Android Debug APK without Gradle, write a Python build script (projects/my-app/build_apk.py) invoking aapt2 + javac (classpath \$ANDROID_JAR=${androidJar.absolutePath}) + d8 + zipalign + apksigner, then run `python3 projects/my-app/build_apk.py`.")
            } else {
                append("LOCAL_APK_BUILD_UNAVAILABLE: Android APK compilers (javac/aapt2/d8/apksigner/android.jar) are not all installed; for Android app requests, either generate a standalone HTML5/Python runnable prototype or generate source files and clearly note APK build requires host SDK or Termux APK toolchain.")
            }
        }
    }

    /** Asynchronously refreshes Bootstrap installation status and notification state without loading `.so`. */
    fun refreshStatusAsync() {
        ioExecutor.execute {
            val bootstrapStatus = runCatching { bootstrapManager.inspectStatus() }.getOrElse { error ->
                BootstrapStatus.NotInstalled(
                    isTermuxPackage = false,
                    compatibilityHint = null,
                    detail = formatSanitizedError(error),
                )
            }
            val notifState = runCatching { notificationStateProvider() }
                .getOrDefault(NotificationPermissionState.ENABLED)
            val workspacePath = runCatching { workspaceRootProvider().absolutePath }.getOrDefault("")

            if (bootstrapStatus is BootstrapStatus.Installed) {
                bootstrapInstallInFlight.set(false)
                updateState { state ->
                    if (state.bootstrapState is WorkstationBootstrapUiState.Installing) state.copy(
                        workspacePath = workspacePath,
                        bootstrapState = bootstrapStatus.toUiState(),
                        notificationState = notifState,
                    ) else state
                }
            }
            val bundledProvider = bundledBootstrapProvider
            if (bootstrapStatus is BootstrapStatus.NotInstalled && bundledProvider != null &&
                bundledBootstrapAttempted.compareAndSet(false, true) && bootstrapInstallInFlight.compareAndSet(false, true)
            ) {
                val bundledStream = runCatching { bundledProvider.invoke() }.getOrNull()
                if (bundledStream != null) {
                    importBootstrapZipAsync(
                        openStream = { bundledStream },
                        installingLabel = "正在初始化内置工作站环境...",
                        alreadyClaimed = true,
                    )
                    return@execute
                }
                bootstrapInstallInFlight.set(false)
            }

            updateState { state ->
                val nextBootstrap = if (state.bootstrapState is WorkstationBootstrapUiState.Installing) {
                    state.bootstrapState
                } else {
                    bootstrapStatus.toUiState()
                }
                val nextTerminal = if (emergencyStopBus.isKilled()) {
                    TerminalRunState.HaltedByEmergencyStop
                } else {
                    state.terminalState
                }
                state.copy(
                    workspacePath = workspacePath,
                    bootstrapState = nextBootstrap,
                    notificationState = notifState,
                    terminalState = nextTerminal,
                )
            }
        }
    }

    /** Streams a SAF or local Bootstrap zip via 64 KB buffer + 256 MB cap into Rust atomic extractor. */
    fun importBootstrapZipAsync(openStream: () -> InputStream) {
        bundledBootstrapAttempted.set(true)
        importBootstrapZipAsync(openStream, "Bootstrap 安装中...", alreadyClaimed = false)
    }

    private fun importBootstrapZipAsync(
        openStream: () -> InputStream,
        installingLabel: String,
        alreadyClaimed: Boolean,
    ) {
        if (!alreadyClaimed && !bootstrapInstallInFlight.compareAndSet(false, true)) return
        updateState { state ->
            state.copy(
                bootstrapState = WorkstationBootstrapUiState.Installing(installingLabel),
                lastError = null,
            )
        }
        ioExecutor.execute {
            try {
                bootstrapManager.installFromInputStream(openStream)
                val status = bootstrapManager.inspectStatus()
                val uiBootstrap = status.toUiState()
                val workspacePath = runCatching { workspaceRootProvider().absolutePath }.getOrDefault("")
                updateState { state ->
                    state.copy(
                        workspacePath = workspacePath,
                        bootstrapState = uiBootstrap,
                        lastError = if (uiBootstrap is WorkstationBootstrapUiState.Ready) {
                            null
                        } else {
                            "引导包已解压，但未检测到可执行的 usr/bin/sh"
                        },
                    )
                }
            } catch (t: Throwable) {
                val fallbackStatus = runCatching { bootstrapManager.inspectStatus() }.getOrNull()
                val detail = formatSanitizedError(t)
                updateState { state ->
                    state.copy(
                        bootstrapState = WorkstationBootstrapUiState.Failed(
                            detail = detail,
                            isTermuxPackage = fallbackStatus?.isTermuxPackage ?: false,
                            compatibilityHint = fallbackStatus?.compatibilityHint,
                        ),
                        lastError = detail,
                    )
                }
            } finally {
                bootstrapInstallInFlight.set(false)
            }
        }
    }

    /**
     * Starts or restarts the workstation PTY shell on [ioExecutor].
     * Uses `$PREFIX/bin/bash` (or `$PREFIX/bin/sh`) with Termux env when Bootstrap is installed,
     * and falls back to `/system/bin/sh` smoke mode when Bootstrap is not yet installed.
     */
    fun startOrRestartShellAsync(
        cols: Int = current.cols,
        rows: Int = current.rows,
    ) {
        startOrRestartShellInternal(cols, rows, initialInput = null)
    }

    private fun startOrRestartShellInternal(
        cols: Int,
        rows: Int,
        initialInput: ShellCommand?,
    ) {
        val safeCols = cols.coerceIn(WorkstationUiState.MIN_VIEWPORT_COLS, WorkstationUiState.MAX_VIEWPORT_COLS)
        val safeRows = rows.coerceIn(WorkstationUiState.MIN_VIEWPORT_ROWS, WorkstationUiState.MAX_VIEWPORT_ROWS)
        val generation = emergencyStopBus.dispatchGeneration()
        if (generation == null) {
            initialInput?.let { recordShellCommand(it, Status.BLOCKED, "急停已触发，命令未执行。") }
            updateState { state ->
                state.copy(
                    terminalState = TerminalRunState.HaltedByEmergencyStop,
                    lastError = "全局急停处于激活状态，请先重置急停后再启动终端",
                )
            }
            return
        }

        ioExecutor.execute {
            if (emergencyStopBus.dispatchGeneration() !== generation) {
                initialInput?.let { recordShellCommand(it, Status.BLOCKED, "急停已触发，命令未执行。") }
                updateState { state ->
                    state.copy(
                        terminalState = TerminalRunState.HaltedByEmergencyStop,
                        lastError = "全局急停处于激活状态，请先重置急停后再启动终端",
                    )
                }
                return@execute
            }

            val existing = activeSession
            if (initialInput != null && existing != null) {
                sendShellCommand(existing, initialInput, generation)
                return@execute
            }
            val previous = synchronized(sessionLock) {
                activeSession.also {
                    if (it != null) finishShellCommand(Status.BLOCKED, "终端已重启，命令已中止。")
                    activeSession = null
                }
            }
            if (previous != null) {
                runCatching { previous.killProcessGroup() }
                runCatching { previous.close() }
            }

            try {
                val bootstrapStatus = bootstrapManager.inspectStatus()
                val (config, shellLabel, isFallback) = buildShellConfig(bootstrapStatus, safeCols, safeRows)
                val session = gatewayProvider().spawnSession(config)

                val installed = synchronized(sessionLock) {
                    (emergencyStopBus.dispatchGeneration() === generation).also { if (it) activeSession = session }
                }
                if (!installed) {
                    runCatching { session.killProcessGroup() }
                    runCatching { session.close() }
                    initialInput?.let { recordShellCommand(it, Status.BLOCKED, "急停已触发，命令未执行。") }
                    updateState { state ->
                        state.copy(
                            terminalState = TerminalRunState.HaltedByEmergencyStop,
                            lastError = "已触发全局急停，新会话已中止",
                        )
                    }
                    return@execute
                }

                if (initialInput != null) sendShellCommand(session, initialInput, generation)
                refreshSnapshotFromSession(session)
                if (uiVisible.get()) {
                    startSnapshotPollerIfNeeded()
                }
                updateState { state ->
                    state.copy(
                        bootstrapState = bootstrapStatus.toUiState(),
                        terminalState = TerminalRunState.Running(
                            sessionId = session.sessionId,
                            shellLabel = shellLabel,
                            isSystemShellFallback = isFallback,
                        ),
                        cols = safeCols,
                        rows = safeRows,
                        scrollOffsetLines = 0,
                        lastError = null,
                    )
                }
            } catch (t: Throwable) {
                initialInput?.let { recordShellCommand(it, Status.FAILED, "终端未能启动。") }
                val detail = formatSanitizedError(t)
                updateState { state ->
                    state.copy(
                        terminalState = TerminalRunState.Idle,
                        lastError = detail,
                    )
                }
            }
        }
    }

    private fun sendShellCommand(session: TerminalSessionHandle, command: ShellCommand, generation: Any) {
        try {
            pollShellCommand(session)
            val tracked = synchronized(sessionLock) {
                if (activeSession !== session || emergencyStopBus.dispatchGeneration() !== generation) {
                    recordShellCommand(command, Status.BLOCKED, "终端已停止，命令未执行。")
                    return
                }
                (activityBoard != null && shellCommand == null).also { idle ->
                    if (idle) {
                        shellCommand = command
                        recordShellCommand(command, Status.RUNNING, "终端正在处理命令。")
                    }
                }
            }
            // Text sent while a command is active may be input to a foreground process.
            val bytes = if (tracked) command.input() else "${command.goal}\n".toByteArray(StandardCharsets.UTF_8)
            val write = emergencyStopBus.withSyncDispatchGuard(generation) { session.writeInput(bytes) }
            synchronized(sessionLock) {
                val blocked = !write.admitted || write.interruptedByStop || emergencyStopBus.dispatchGeneration() !== generation
                if (shellCommand === command && (blocked || write.value != bytes.size.toLong())) {
                    finishShellCommand(
                        if (blocked) Status.BLOCKED else Status.FAILED,
                        if (blocked) "急停已触发，命令已中止。" else "命令未能完整送达终端。",
                    )
                }
                if (shellCommand === command) startSnapshotPollerIfNeeded()
            }
            if (activeSession === session) refreshSnapshotFromSession(session)
        } catch (error: Exception) {
            synchronized(sessionLock) {
                if (shellCommand === command) {
                    val blocked = emergencyStopBus.dispatchGeneration() !== generation
                    finishShellCommand(
                        if (blocked) Status.BLOCKED else Status.FAILED,
                        if (blocked) "急停已触发，命令已中止。" else "命令未能在终端完成。",
                    )
                }
            }
            handleSessionError(session, error)
        }
    }

    private fun recordShellCommand(command: ShellCommand, status: Status, message: String) {
        activityBoard?.record(WORKSTATION, status, command.goal, message, command.chatSessionId, command.id)
    }

    private fun finishShellCommand(status: Status, message: String) {
        shellCommand?.let { recordShellCommand(it, status, message) }
        shellCommand = null
    }

    private fun pollShellCommand(session: TerminalSessionHandle) {
        val command = synchronized(sessionLock) { shellCommand?.takeIf { activeSession === session } } ?: return
        val output = session.plainTextSnapshot()
        val start = command.startMarker.find(output)
        val end = command.endMarker.find(output, start?.range?.last ?: 0)
        synchronized(sessionLock) {
            if (activeSession !== session || shellCommand !== command || emergencyStopBus.isKilled()) return
            if (start != null) command.started = true
            if (end != null) {
                val result = if (start == null) "" else output.substring(start.range.last + 1, end.range.first)
                val (status, message) = when (end.groupValues[1]) {
                    "0" -> Status.SUCCEEDED to "命令已完成。"
                    "130" -> Status.BLOCKED to "命令已中止。"
                    else -> Status.FAILED to "命令执行失败。"
                }
                finishShellCommand(status, "$message\n$result")
            }
        }
        stopSnapshotPollerIfIdle()
    }

    fun sendInputAsync(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        val generation = emergencyStopBus.dispatchGeneration() ?: return
        val copy = bytes.copyOf()
        ioExecutor.execute {
            val session = activeSession ?: return@execute
            try {
                val interrupt = copy.size == 1 && copy[0] == 3.toByte()
                if (interrupt) pollShellCommand(session)
                val write = emergencyStopBus.withSyncDispatchGuard(generation) { session.writeInput(copy) }
                if (interrupt && write.value == 1L) {
                    synchronized(sessionLock) {
                        if (activeSession === session && shellCommand?.started == true) {
                            finishShellCommand(Status.BLOCKED, "已发送中断，命令结果未确认。")
                        }
                    }
                    stopSnapshotPollerIfIdle()
                }
                if (write.admitted && activeSession === session) refreshSnapshotFromSession(session)
            } catch (t: Throwable) {
                handleSessionError(session, t)
            }
        }
    }

    fun resizeAsync(cols: Int, rows: Int) {
        val safeCols = cols.coerceIn(WorkstationUiState.MIN_VIEWPORT_COLS, WorkstationUiState.MAX_VIEWPORT_COLS)
        val safeRows = rows.coerceIn(WorkstationUiState.MIN_VIEWPORT_ROWS, WorkstationUiState.MAX_VIEWPORT_ROWS)
        synchronized(stateLock) {
            current = current.copy(cols = safeCols, rows = safeRows)
        }
        ioExecutor.execute {
            val session = activeSession ?: return@execute
            try {
                session.resize(safeCols, safeRows)
                refreshSnapshotFromSession(session)
            } catch (t: Throwable) {
                handleSessionError(session, t)
            }
        }
    }

    fun triggerEmergencyStop() {
        emergencyStopBus.triggerKill(EmergencyStopSource.ACTIVITY_BUTTON)
    }

    /**
     * Reads the latest cached terminal screen snapshot with `dirty_version` short-circuiting.
     * Returns `null` when no snapshot exists or when `dirtyVersion == lastSeenDirtyVersion`.
     */
    fun pollScreenSnapshot(lastSeenDirtyVersion: Long = NO_DIRTY_VERSION): TerminalScreenSnapshot? {
        val snap = latestSnapshot ?: return null
        if (lastSeenDirtyVersion != NO_DIRTY_VERSION && snap.dirtyVersion == lastSeenDirtyVersion) {
            return null
        }
        return snap
    }

    internal fun pollSessionTickOnce() {
        val session = activeSession ?: return
        try {
            refreshSnapshotFromSession(session)
            pollShellCommand(session)
            val exitStatus = session.tryWait()
            if (exitStatus != null) {
                runCatching {
                    refreshSnapshotFromSession(session)
                    pollShellCommand(session)
                }
                val removed = synchronized(sessionLock) {
                    if (activeSession === session) {
                        when {
                            emergencyStopBus.isKilled() -> finishShellCommand(Status.BLOCKED, "急停已触发，命令已中止。")
                            shellCommand?.started == true && exitStatus.code == 0 ->
                                finishShellCommand(Status.SUCCEEDED, "命令已完成，终端已退出。")
                            else -> finishShellCommand(Status.FAILED, "终端已退出，命令未完成。")
                        }
                        activeSession = null
                        true
                    } else {
                        false
                    }
                }
                if (removed) {
                    runCatching { session.close() }
                    stopSnapshotPoller()
                    updateState { state ->
                        if (state.terminalState == TerminalRunState.HaltedByEmergencyStop) {
                            state
                        } else {
                            state.copy(
                                terminalState = TerminalRunState.Exited(
                                    code = exitStatus.code,
                                    signal = exitStatus.signal,
                                ),
                            )
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            handleSessionError(session, t)
        }
    }

    private fun getOrCreateOrchestrator(): WorkstationAgentOrchestrator? {
        orchestratorInstance?.let { return it }
        val factory = orchestratorFactory ?: return null
        return synchronized(orchestratorLock) {
            orchestratorInstance ?: factory(bridgedAgentCallbacks()).also { orchestratorInstance = it }
        }
    }

    private fun bridgedAgentCallbacks(): WorkstationOrchestratorCallbacks =
        object : WorkstationOrchestratorCallbacks {
            override fun onStateChanged(state: AgentRunState, chatItems: List<WorkstationChatItem>) {
                updateState { ui ->
                    val resolvedDir = when (state) {
                        is AgentRunState.PendingFinalReview -> state.projectDir
                        is AgentRunState.Completed -> state.projectDir
                        is AgentRunState.AwaitingPlanApproval -> state.plan.projectDir
                        else -> null
                    }
                    if (!resolvedDir.isNullOrBlank()) lastActiveProjectDir = resolvedDir
                    val autoDexTab = if (state is AgentRunState.PendingFinalReview && state.diffs.isNotEmpty()) {
                        DexRightTab.DIFF
                    } else {
                        ui.dexRightTab
                    }
                    ui.copy(
                        agentState = state,
                        chatItems = chatItems,
                        dexRightTab = autoDexTab,
                    )
                }
                maybeRecordSkillTraceFromAgentState(state, chatItems)
                externalAgentCallbacks.onStateChanged(state, chatItems)
            }

            override fun onRunningProgress(
                runId: String,
                round: Int,
                maxRounds: Int,
                activeTool: String,
                totalTokens: Long,
            ) {
                externalAgentCallbacks.onRunningProgress(runId, round, maxRounds, activeTool, totalTokens)
            }

            override fun onLeavingRunningState(reason: String) {
                externalAgentCallbacks.onLeavingRunningState(reason)
            }

            override fun onL2ApprovalNeeded(runId: String, pending: PendingL2Request) {
                externalAgentCallbacks.onL2ApprovalNeeded(runId, pending)
            }

            override fun onFinalReviewReady(
                runId: String,
                summary: String,
                fileCount: Int,
                elapsedMs: Long,
                isFailure: Boolean,
            ) {
                externalAgentCallbacks.onFinalReviewReady(runId, summary, fileCount, elapsedMs, isFailure)
            }

            override fun onAuditEvent(eventTag: String, detail: String) {
                externalAgentCallbacks.onAuditEvent(eventTag, detail)
            }

            override fun onExecutionTrace(chatSessionId: String?, event: ExecutionTraceEvent) {
                externalAgentCallbacks.onExecutionTrace(chatSessionId, event)
            }

            override fun onPlanStateChanged(runId: String, chatSessionId: String?, payload: WorkstationPlanCardPayload) {
                externalAgentCallbacks.onPlanStateChanged(runId, chatSessionId, payload)
            }

            override fun onChatL2ApprovalChanged(runId: String, chatSessionId: String?, payload: WorkstationChatL2CardPayload) {
                externalAgentCallbacks.onChatL2ApprovalChanged(runId, chatSessionId, payload)
            }

            override fun onChatDeliveryReady(runId: String, chatSessionId: String?, payload: WorkstationDeliveryCardPayload) {
                externalAgentCallbacks.onChatDeliveryReady(runId, chatSessionId, payload)
            }
        }

    private fun maybeRecordSkillTraceFromAgentState(
        state: AgentRunState,
        chatItems: List<WorkstationChatItem>,
    ) {
        val bridge = skillBridge ?: return
        val (runId, summary, taintLocked) = when (state) {
            is AgentRunState.PendingFinalReview -> Triple(state.runId, state.summary, state.taintLockedToL2)
            is AgentRunState.Completed -> Triple(state.runId, state.summary, false)
            else -> return
        }
        if (lastDistilledRunId == runId) return
        lastDistilledRunId = runId

        val anyTaintAlert = taintLocked || chatItems.any { it is WorkstationChatItem.TaintAlertCard }
        val steps = chatItems.filterIsInstance<WorkstationChatItem.ActionEventCard>().map { card ->
            TraceStepRecord(
                domain = SkillDomain.WORKSTATION,
                capability = "workstation.${card.toolName}",
                success = card.success,
            )
        }
        val cluster = lastSubmittedAiPrompt.ifBlank { summary }.take(48)
        val trace = UnifiedTraceEvent(
            traceId = "ws_$runId",
            sessionId = runId,
            domain = SkillDomain.WORKSTATION,
            intentCluster = cluster,
            intentSummary = summary.take(80),
            steps = steps,
            succeeded = true,
            tainted = anyTaintAlert,
            taintDetail = if (anyTaintAlert) "GATE1_TAINT_LOCKED" else null,
            timestampEpochMs = System.currentTimeMillis(),
        )
        ioExecutor.execute {
            runCatching {
                bridge.recordCompletedRun(trace)
                refreshSkillsNow(bridge, current.skillStatusNote)
            }
        }
    }

    private fun refreshSnapshotFromSession(session: TerminalSessionHandle) {
        val snap = session.screenSnapshot()
        latestSnapshot = snap
        latestDirtyVersion = snap.dirtyVersion
    }

    private fun handleSessionError(session: TerminalSessionHandle, error: Throwable) {
        if (emergencyStopBus.isKilled()) {
            synchronized(sessionLock) {
                if (activeSession === session) {
                    finishShellCommand(Status.BLOCKED, "急停已触发，命令已中止。")
                    activeSession = null
                }
            }
            stopSnapshotPoller()
            updateState { it.copy(terminalState = TerminalRunState.HaltedByEmergencyStop) }
            return
        }
        val exited = runCatching { session.tryWait() }.getOrNull()
        if (exited != null) {
            synchronized(sessionLock) {
                if (activeSession === session) {
                    finishShellCommand(Status.FAILED, "终端已退出，命令未完成。")
                    activeSession = null
                }
            }
            runCatching { session.close() }
            stopSnapshotPoller()
            updateState {
                it.copy(
                    terminalState = TerminalRunState.Exited(exited.code, exited.signal),
                )
            }
            return
        }
        updateState { it.copy(lastError = formatSanitizedError(error)) }
    }

    private fun buildShellConfig(
        status: BootstrapStatus,
        cols: Int,
        rows: Int,
    ): Triple<TerminalSessionConfig, String, Boolean> {
        if (status is BootstrapStatus.Installed) {
            val bashFile = File(bootstrapManager.prefixDir, "bin/bash")
            val program = if (bashFile.isFile && bashFile.canExecute()) {
                bashFile.absolutePath
            } else {
                status.shellPath
            }
            val env = bootstrapManager.buildTermuxEnvironment()
            val workDir = bootstrapManager.homeDir.takeIf { it.isDirectory }?.absolutePath
            val config = TerminalSessionConfig(
                program = program,
                args = emptyList(),
                env = env,
                inheritEnv = true,
                workingDir = workDir,
                cols = cols,
                rows = rows,
            )
            return Triple(config, "Termux (${File(program).name})", false)
        }

        val fallbackWorkDir = bootstrapManager.filesDir.takeIf { it.isDirectory }?.absolutePath
        val config = TerminalSessionConfig(
            program = systemFallbackShellPath,
            args = emptyList(),
            env = linkedMapOf(
                "TERM" to "xterm-256color",
                "HOME" to (fallbackWorkDir ?: "/"),
            ),
            inheritEnv = true,
            workingDir = fallbackWorkDir,
            cols = cols,
            rows = rows,
        )
        return Triple(config, "系统 Shell 冒烟模式 ($systemFallbackShellPath)", true)
    }

    private fun startSnapshotPollerIfNeeded() {
        if (!enableBackgroundPoller) return
        synchronized(pollSchedulerLock) {
            if (pollFuture != null) return
            val scheduler = pollScheduler ?: Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "v2-terminal-poll").apply { isDaemon = true }
            }.also { pollScheduler = it }
            pollFuture = scheduler.scheduleAtFixedRate(
                { runCatching { pollSessionTickOnce() } },
                0L,
                POLL_INTERVAL_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    private fun stopSnapshotPoller() {
        synchronized(pollSchedulerLock) {
            pollFuture?.cancel(false)
            pollFuture = null
        }
    }

    private fun stopSnapshotPollerIfIdle() {
        if (!uiVisible.get()) synchronized(sessionLock) {
            if (shellCommand == null) stopSnapshotPoller()
        }
    }

    private fun updateState(transform: (WorkstationUiState) -> WorkstationUiState) {
        val next = synchronized(stateLock) {
            transform(current).also { current = it }
        }
        val binding = uiBinding ?: return
        binding.dispatchUi { binding.listener(next) }
    }

    private fun BootstrapStatus.toUiState(): WorkstationBootstrapUiState = when (this) {
        is BootstrapStatus.NotInstalled -> WorkstationBootstrapUiState.NotInstalled(
            isTermuxPackage = isTermuxPackage,
            compatibilityHint = compatibilityHint,
            detail = detail,
        )
        is BootstrapStatus.Installed -> WorkstationBootstrapUiState.Ready(
            prefixPath = prefixPath,
            shellPath = shellPath,
            meta = meta,
            isTermuxPackage = isTermuxPackage,
            compatibilityHint = compatibilityHint,
        )
    }

    private fun formatSanitizedError(error: Throwable): String {
        val raw = when (error) {
            is TerminalGatewayException -> "${error.code.name} · ${error.userMessage}"
            else -> error.message ?: error::class.simpleName ?: "未知错误"
        }
        return raw.replace(Regex("[\\r\\n\\t]+"), " ").trim().take(180)
    }

    companion object {
        const val DEFAULT_SYSTEM_SHELL_PATH: String = "/system/bin/sh"
        const val NO_DIRTY_VERSION: Long = -1L
        private const val POLL_INTERVAL_MS: Long = 16L
    }
}
