package org.mobileagent.v2.app.execution.ui

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Handler
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.mobileagent.v2.app.dp
import org.mobileagent.v2.app.execution.JobStatus
import org.mobileagent.v2.app.execution.TrustedHostStoreStatus
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler
import org.mobileagent.v2.app.ui.theme.MarsLegacyPanelStyler.Role
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfacePolicy
import org.mobileagent.v2.app.ui.theme.MarsMatteSurfaceSpec
import org.mobileagent.v2.app.ui.theme.MarsPalette
import org.mobileagent.v2.app.ui.widget.MarsDrawables

internal class WorkstationRemotePanelSection(
    private val activity: Activity,
    private val controller: WorkstationRemoteController,
    private val runIo: (() -> Unit) -> Unit,
    private val mainHandler: Handler,
    private val initialPalette: MarsPalette,
) {
    private var palette: MarsPalette = initialPalette
    private var lastState: WorkstationRemoteUiState? = null
    private var actionInFlight: Boolean = false

    private val root: LinearLayout = column()
    private val cards: MutableList<LinearLayout> = mutableListOf()

    private lateinit var hostStatusBadge: TextView
    private lateinit var hostNoticeText: TextView
    private lateinit var hostListContainer: LinearLayout
    private lateinit var addOrEditHostButton: TextView
    private lateinit var recoverStoreButton: TextView

    private lateinit var jobQueueSummaryText: TextView
    private lateinit var jobListContainer: LinearLayout
    private lateinit var refreshJobsButton: TextView

    fun build(): View {
        val hostsCard: LinearLayout = buildCard(title = "受审远端工作站主机").apply {
            hostStatusBadge = labelView("", 12f, Role.SECONDARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
            }
            addView(hostStatusBadge, spaced(2))

            hostNoticeText = labelView("", 12f, Role.HINT).apply {
                visibility = View.GONE
            }
            addView(hostNoticeText, spaced(4))

            hostListContainer = column()
            addView(hostListContainer, spaced(8))

            val btnRow: LinearLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            addOrEditHostButton = actionButton("新增受审主机", Role.PRIMARY_ACTION) {
                showHostEditorDialog(existingHost = null)
            }
            recoverStoreButton = actionButton("身份确认并清空恢复", Role.DANGER_ACTION) {
                confirmClearCorruptedStore()
            }.apply {
                visibility = View.GONE
            }
            btnRow.addView(addOrEditHostButton, LinearLayout.LayoutParams(0, -2, 1f))
            btnRow.addView(
                recoverStoreButton,
                LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
            )
            addView(btnRow, spaced(8))
        }
        root.addView(hostsCard, cardLayout())

        val jobsCard: LinearLayout = buildCard(title = "远端任务队列").apply {
            val headerRow: LinearLayout = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            jobQueueSummaryText = labelView("正在读取远端任务队列…", 12f, Role.SECONDARY_TEXT).apply {
                fontFeatureSettings = "tnum"
            }
            refreshJobsButton = actionButton("刷新队列", Role.SECONDARY_ACTION) {
                refreshAsync()
            }
            headerRow.addView(jobQueueSummaryText, LinearLayout.LayoutParams(0, -2, 1f))
            headerRow.addView(
                refreshJobsButton,
                LinearLayout.LayoutParams(-2, -2).apply { marginStart = activity.dp(8) },
            )
            addView(headerRow, spaced(2))

            jobListContainer = column()
            addView(jobListContainer, spaced(8))
        }
        root.addView(jobsCard, cardLayout())

        applyPalette(palette)
        refreshAsync()
        return root
    }

    fun applyPalette(next: MarsPalette) {
        palette = next
        if (cards.isEmpty()) return
        MarsLegacyPanelStyler.apply(root, next)
        val matte: MarsMatteSurfaceSpec = MarsMatteSurfacePolicy.resolve(palette = next)
        cards.forEach { cardView: LinearLayout ->
            cardView.background = MarsDrawables.roundedRect(
                activity,
                matte.surfaceColor,
                matte.borderColor,
                16,
            )
            cardView.elevation = activity.dp(matte.elevationDp.toInt().coerceAtLeast(1)).toFloat()
        }
        lastState?.let(::renderState)
    }

    fun refreshAsync(noticeOverride: String? = null) {
        runIo {
            val state: WorkstationRemoteUiState = controller.loadState(statusNotice = noticeOverride)
            mainHandler.post {
                if (isAlive()) {
                    renderState(state)
                }
            }
        }
    }

    private fun renderState(state: WorkstationRemoteUiState) {
        lastState = state
        val (badgeText: String, badgeRole: Role) = when (state.storeStatus) {
            TrustedHostStoreStatus.UNCONFIGURED ->
                "未配置（fail-closed：默认拒绝一切远端执行）" to Role.HINT
            TrustedHostStoreStatus.UNAVAILABLE ->
                "配置不可用或已损坏（fail-closed 锁定 · rev ${state.storeRevision}）" to Role.DANGER_TEXT
            TrustedHostStoreStatus.READY ->
                "已就绪 · ${state.hosts.size} 台受审主机（rev ${state.storeRevision}）" to Role.SUCCESS_TEXT
        }
        hostStatusBadge.text = badgeText
        hostStatusBadge.fontFeatureSettings = "tnum"
        MarsLegacyPanelStyler.mark(hostStatusBadge, badgeRole)

        val notice: String? = state.statusNotice?.takeIf { text: String -> text.isNotBlank() }
        if (notice != null) {
            hostNoticeText.text = notice
            hostNoticeText.visibility = View.VISIBLE
            MarsLegacyPanelStyler.mark(
                hostNoticeText,
                if (state.jobStoreCorrupt || state.storeStatus == TrustedHostStoreStatus.UNAVAILABLE) {
                    Role.DANGER_TEXT
                } else {
                    Role.SECONDARY_TEXT
                },
            )
        } else {
            hostNoticeText.visibility = View.GONE
        }

        val isUnavailable: Boolean = state.storeStatus == TrustedHostStoreStatus.UNAVAILABLE
        addOrEditHostButton.visibility = if (isUnavailable) View.GONE else View.VISIBLE
        recoverStoreButton.visibility = if (isUnavailable) View.VISIBLE else View.GONE

        hostListContainer.removeAllViews()
        when (state.storeStatus) {
            TrustedHostStoreStatus.UNCONFIGURED -> {
                hostListContainer.addView(
                    labelView(
                        "尚未配置任何受审远端工作站。点击下方「新增受审主机」并通过系统身份确认后方可启用远端执行。",
                        12f,
                        Role.HINT,
                    ),
                )
            }
            TrustedHostStoreStatus.UNAVAILABLE -> {
                hostListContainer.addView(
                    labelView(
                        "受审主机密文存储校验失败（密钥缺失、文件损坏或签名不匹配），系统已强制拒绝全部远端执行。" +
                            "请通过系统身份确认后执行清空恢复并重新录入。",
                        12f,
                        Role.DANGER_TEXT,
                    ),
                )
            }
            TrustedHostStoreStatus.READY -> {
                if (state.hosts.isEmpty()) {
                    hostListContainer.addView(
                        labelView("配置库已初始化，当前无受审主机条目。", 12f, Role.HINT),
                    )
                } else {
                    state.hosts.forEach { item: RedactedHostItem ->
                        hostListContainer.addView(buildHostRow(item), spaced(8))
                    }
                }
            }
        }

        renderJobs(state)
        MarsLegacyPanelStyler.apply(root, palette)
    }

    private fun buildHostRow(item: RedactedHostItem): View {
        val rowBox: LinearLayout = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            background = MarsDrawables.roundedRect(activity, palette.bgSurfaceAlt, palette.borderSubtle, 12)
        }
        val titleLine: TextView = labelView(
            "${item.hostId} · ${item.endpointSummary}:${item.port}",
            14f,
            Role.PRIMARY_TEXT,
        ).apply {
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val wsSummary: String = if (item.workspaces.isEmpty()) {
            "无工作区"
        } else {
            item.workspaces.joinToString(", ") { ws: RedactedWorkspaceSummary ->
                "${ws.workspaceId}=${ws.rootSummary}"
            }
        }
        val tplSummary: String = item.allowedTemplateIds.joinToString(", ").ifEmpty { "无" }
        val detailLine: TextView = labelView(
            "配置 v${item.configVersion} · 超时上限 ${item.maxTimeoutSeconds}s · 模板 [$tplSummary]\n" +
                "工作区：$wsSummary · 凭据：[已加密保存，不回显]",
            12f,
            Role.SECONDARY_TEXT,
        ).apply {
            fontFeatureSettings = "tnum"
        }
        val btnRow: LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val editBtn: TextView = actionButton("编辑", Role.SECONDARY_ACTION) {
            showHostEditorDialog(existingHost = item)
        }
        val deleteBtn: TextView = actionButton("删除", Role.DANGER_ACTION) {
            confirmDeleteHost(item.hostId)
        }
        btnRow.addView(editBtn, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(
            deleteBtn,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(8) },
        )

        rowBox.addView(titleLine)
        rowBox.addView(detailLine, spaced(4))
        rowBox.addView(btnRow, spaced(6))
        return rowBox
    }

    private fun renderJobs(state: WorkstationRemoteUiState) {
        jobListContainer.removeAllViews()
        if (state.jobStoreCorrupt) {
            jobQueueSummaryText.text = "远端任务账本校验失败（fail-closed）"
            jobListContainer.addView(
                labelView("检测到损坏的 .job 任务记录，已阻止不安全读取。", 12f, Role.DANGER_TEXT),
            )
            return
        }
        if (state.jobs.isEmpty()) {
            jobQueueSummaryText.text = "暂无近期远端或工作站任务"
            jobListContainer.addView(
                labelView("当发起工程任务后，可在此实时查看脱敏诊断摘要、刷新状态或执行取消。", 12f, Role.HINT),
            )
            return
        }
        jobQueueSummaryText.text = "近期任务 ${state.jobs.size} 条（按更新时间倒序）"
        state.jobs.forEach { job: RedactedRemoteJobItem ->
            jobListContainer.addView(buildJobRow(job), spaced(8))
        }
    }

    private fun buildJobRow(job: RedactedRemoteJobItem): View {
        val rowBox: LinearLayout = column().apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
            background = MarsDrawables.roundedRect(activity, palette.bgSurfaceAlt, palette.borderSubtle, 12)
        }
        val statusRole: Role = when (job.status) {
            JobStatus.SUCCEEDED -> Role.SUCCESS_TEXT
            JobStatus.FAILED, JobStatus.CANCELLED, JobStatus.LOST, JobStatus.CONFLICT -> Role.DANGER_TEXT
            else -> Role.PRIMARY_TEXT
        }
        val headerLine: TextView = labelView(
            "${job.jobId} · ${job.status.name} (v${job.stateVersion})",
            14f,
            statusRole,
        ).apply {
            typeface = Typeface.DEFAULT_BOLD
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val metaLine: TextView = labelView(
            "主机 ${job.hostId} · 模板 ${job.templateId} · ${job.updatedAt}",
            12f,
            Role.HINT,
        ).apply {
            fontFeatureSettings = "tnum"
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val summaryLine: TextView = labelView(
            job.diagnosticSummary,
            12f,
            Role.SECONDARY_TEXT,
        ).apply {
            maxLines = 3
            ellipsize = TextUtils.TruncateAt.END
        }
        val btnRow: LinearLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val statusBtn: TextView = actionButton("刷新状态", Role.SECONDARY_ACTION) {
            runJobAction { controller.refreshJobStatus(job.jobId) }
        }
        val resultBtn: TextView = actionButton("拉取结果", Role.SECONDARY_ACTION) {
            runJobAction { controller.fetchJobResult(job.jobId) }
        }
        btnRow.addView(statusBtn, LinearLayout.LayoutParams(0, -2, 1f))
        btnRow.addView(
            resultBtn,
            LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = activity.dp(6) },
        )
        if (job.canCancel) {
            val cancelBtn: TextView = actionButton("取消", Role.DANGER_ACTION) {
                runJobAction { controller.cancelJob(job.jobId) }
            }
            btnRow.addView(
                cancelBtn,
                LinearLayout.LayoutParams(0, -2, 0.9f).apply { marginStart = activity.dp(6) },
            )
        }

        rowBox.addView(headerLine)
        rowBox.addView(metaLine, spaced(2))
        rowBox.addView(summaryLine, spaced(4))
        rowBox.addView(btnRow, spaced(6))
        return rowBox
    }

    private fun runJobAction(block: () -> RemoteJobActionOutcome) {
        if (actionInFlight) return
        actionInFlight = true
        runIo {
            val outcome: RemoteJobActionOutcome = block()
            mainHandler.post {
                actionInFlight = false
                if (!isAlive()) return@post
                when (outcome) {
                    is RemoteJobActionOutcome.Completed -> {
                        renderState(outcome.state)
                        Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                    }
                    is RemoteJobActionOutcome.Failed -> {
                        renderState(outcome.state)
                        Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun confirmDeleteHost(hostId: String) {
        val builder: AlertDialog.Builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("删除受审主机")
            .setMessage("删除主机 $hostId 将递增配置版本并撤销在途远端任务，需通过系统身份确认。")
            .setNegativeButton("取消", null)
            .setPositiveButton("继续身份确认") { _, _ ->
                controller.removeHost(hostId) { outcome: HostMutationOutcome ->
                    handleMutationOutcome(outcome, dialogToDismiss = null)
                }
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun confirmClearCorruptedStore() {
        val builder: AlertDialog.Builder = MarsLegacyPanelStyler.dialogBuilder(activity, palette)
            .setTitle("清空损坏的受审主机配置")
            .setMessage("该操作将删除损坏的密文配置文件与密钥并恢复为未配置（fail-closed）状态，需通过系统身份确认。")
            .setNegativeButton("取消", null)
            .setPositiveButton("继续身份确认") { _, _ ->
                controller.clearCorruptedStore { outcome: HostMutationOutcome ->
                    handleMutationOutcome(outcome, dialogToDismiss = null)
                }
            }
        MarsLegacyPanelStyler.showDialog(builder, palette)
    }

    private fun showHostEditorDialog(existingHost: RedactedHostItem?) {
        val container: LinearLayout = column().apply {
            setPadding(activity.dp(18), activity.dp(8), activity.dp(18), activity.dp(8))
        }
        val hostIdField: EditText = inputField(container, "主机标识（hostId）", existingHost?.hostId.orEmpty()).apply {
            isEnabled = existingHost == null
        }
        val endpointField: EditText = inputField(container, "主机地址（endpoint / IP）", "")
        val portField: EditText = inputField(
            container,
            "SSH 端口",
            existingHost?.port?.toString() ?: "22",
            InputType.TYPE_CLASS_NUMBER,
        )
        val accountField: EditText = inputField(container, "远端登录账号（account）", "")
        val pinField: EditText = inputField(container, "主机指纹 Pin（hostKeyPin）", "")
        val firstWs = existingHost?.workspaces?.firstOrNull()
        val workspaceIdField: EditText = inputField(
            container,
            "工作区 ID（workspaceId）",
            firstWs?.workspaceId ?: "repo",
        )
        val workspaceRootField: EditText = inputField(
            container,
            "远端工作区绝对路径（root）",
            "",
        ).apply {
            hint = "例如 /home/dev/project"
        }
        val timeoutField: EditText = inputField(
            container,
            "最大超时秒数（maxTimeoutSeconds）",
            existingHost?.maxTimeoutSeconds?.toString() ?: "1800",
            InputType.TYPE_CLASS_NUMBER,
        )
        val sshKeyPathField: EditText = inputField(
            container,
            "本机 SSH 私钥绝对路径（sshKeyPath，保存后不回显）",
            "",
        ).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            isSaveEnabled = false
            hint = "例如 /data/data/.../id_ed25519"
        }

        container.addView(labelView("允许的任务模板（allowedTemplateIds）", 13f, Role.SECONDARY_TEXT), spaced(10))
        val existingTemplates: Set<String> = existingHost?.allowedTemplateIds ?: setOf("GRADLE_BUILD")
        val gradleCheck: CheckBox = CheckBox(activity).apply {
            text = "GRADLE_BUILD"
            isChecked = "GRADLE_BUILD" in existingTemplates
            minHeight = activity.dp(48)
        }
        val scriptCheck: CheckBox = CheckBox(activity).apply {
            text = "SCRIPT_JOB"
            isChecked = "SCRIPT_JOB" in existingTemplates
            minHeight = activity.dp(48)
        }
        container.addView(gradleCheck, spaced(4))
        container.addView(scriptCheck, spaced(2))

        val errorLabel: TextView = labelView("", 12f, Role.DANGER_TEXT).apply {
            visibility = View.GONE
        }
        container.addView(errorLabel, spaced(6))

        val scroll: ScrollView = ScrollView(activity).apply { addView(container) }
        val dialog: AlertDialog = MarsLegacyPanelStyler.showDialog(
            MarsLegacyPanelStyler.dialogBuilder(activity, palette)
                .setTitle(if (existingHost == null) "新增受审远端主机" else "编辑受审主机 · ${existingHost.hostId}")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton("身份确认并保存", null),
            palette,
        )
        MarsLegacyPanelStyler.apply(container, palette)

        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val templates: Set<String> = buildSet {
                if (gradleCheck.isChecked) add("GRADLE_BUILD")
                if (scriptCheck.isChecked) add("SCRIPT_JOB")
            }
            val draft = HostDraftInput(
                hostId = hostIdField.text.toString(),
                endpoint = endpointField.text.toString(),
                port = portField.text.toString(),
                account = accountField.text.toString(),
                hostKeyPin = pinField.text.toString(),
                workspaceId = workspaceIdField.text.toString(),
                workspaceRoot = workspaceRootField.text.toString(),
                maxTimeoutSeconds = timeoutField.text.toString(),
                sshKeyPath = sshKeyPathField.text.toString(),
                allowedTemplateIds = templates,
            )
            controller.upsertHost(draft) { outcome: HostMutationOutcome ->
                when (outcome) {
                    is HostMutationOutcome.ValidationFailed -> {
                        errorLabel.text = outcome.message
                        errorLabel.visibility = View.VISIBLE
                    }
                    else -> handleMutationOutcome(outcome, dialogToDismiss = dialog)
                }
            }
        }
    }

    private fun handleMutationOutcome(outcome: HostMutationOutcome, dialogToDismiss: AlertDialog?) {
        mainHandler.post {
            if (!isAlive()) return@post
            when (outcome) {
                is HostMutationOutcome.Applied -> {
                    dialogToDismiss?.dismiss()
                    renderState(outcome.state)
                    Toast.makeText(activity, outcome.state.statusNotice ?: "受审主机配置已更新", Toast.LENGTH_SHORT).show()
                }
                is HostMutationOutcome.ValidationFailed -> {
                    Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                }
                is HostMutationOutcome.Denied -> {
                    Toast.makeText(activity, outcome.message, Toast.LENGTH_SHORT).show()
                }
                is HostMutationOutcome.Failed -> {
                    renderState(outcome.state)
                    Toast.makeText(activity, outcome.message, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun buildCard(title: String): LinearLayout = column().apply {
        setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(14))
        accessibilityPaneTitle = title
        addView(
            labelView(title, 16f, Role.PRIMARY_TEXT).apply {
                typeface = Typeface.DEFAULT_BOLD
                isAccessibilityHeading = true
                setPadding(0, 0, 0, activity.dp(6))
            },
        )
        cards += this
    }

    private fun inputField(
        parent: LinearLayout,
        label: String,
        initialValue: String,
        type: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
    ): EditText {
        val field = EditText(activity).apply {
            inputType = type
            setSingleLine(true)
            setText(initialValue)
            id = View.generateViewId()
        }
        val fieldId: Int = field.id
        parent.addView(labelView(label, 13f, Role.SECONDARY_TEXT).apply { labelFor = fieldId }, spaced(8))
        parent.addView(field, spaced(4))
        return field
    }

    private fun labelView(textValue: String, sp: Float, role: Role): TextView = TextView(activity).apply {
        text = textValue
        textSize = sp
        MarsLegacyPanelStyler.mark(this, role)
    }

    private fun actionButton(label: String, role: Role, onClick: () -> Unit): TextView =
        labelView(label, 14f, role).apply {
            gravity = Gravity.CENTER
            minHeight = activity.dp(48)
            setPaddingRelative(activity.dp(12), activity.dp(6), activity.dp(12), activity.dp(6))
            setOnClickListener { onClick() }
        }

    private fun column(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun cardLayout(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = activity.dp(12) }

    private fun spaced(topDp: Int = 6): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(-1, -2).apply { topMargin = activity.dp(topDp) }

    private fun isAlive(): Boolean = !activity.isDestroyed && !activity.isFinishing
}
