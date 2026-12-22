package org.mobileagent.v2.app.ui.timeline

import org.mobileagent.v2.app.AccessibilityTreePruner
import org.mobileagent.v2.app.Mode1InterventionNotificationRouter
import org.mobileagent.v2.kernel.StrictJsonCodec

enum class ExecutionTraceEngine { MODE1, WORKSTATION }

enum class ExecutionTraceKind(val label: String) {
    OBSERVE("观察"), PLAN("计划"), THINK("分析"), TOOL("工具"), ACTION("操作"),
    DIFF("变化"), SUBAGENT("子任务"), WAIT("等待"), GATE("检查"), DONE("结果"), WARN("提示"),
}

enum class ExecutionTraceStatus(val icon: String) {
    RUNNING("●"), OK("✓"), WARN("▲"), BLOCKED("✕"),
}

@ConsistentCopyVisibility
data class ExecutionTraceEvent internal constructor(
    val runId: String,
    val seq: Long,
    val engine: ExecutionTraceEngine,
    val kind: ExecutionTraceKind,
    val status: ExecutionTraceStatus,
    val title: String,
    val detail: String?,
    val elapsedMs: Long?,
    val subagentId: String?,
    val timestampMs: Long,
)

internal enum class TraceLabel(val title: String) {
    PREPARING("正在准备任务"), OBSERVED("观察画面"), RESAMPLED("重新观察画面"), RECHECKED("再次观察画面"),
    PLAN("正在制定计划"), PLAN_READY("计划已更新"), THINK("正在分析"), THOUGHT("分析结束"),
    USAGE("累计用量"), LAUNCH("正在打开应用"), ACTION("执行操作"), TAP("点击"), SWIPE("滑动"),
    INPUT("输入内容"), BACK("返回上一页"), GATE_OK("页面检查通过"), GATE_BLOCKED("安全检查已拦截"),
    BANNER("已略过页面扰动"), DRIFT("页面已更新，重新规划"), DIFF("页面已更新"),
    LOOP("页面重复，等待选择"), REPLY("等待回复"), ANSWERED("已收到回复"), STEERED("已补充要求"),
    APPROVAL("等待本人确认"), APPROVED("本人确认完成"), NOT_APPROVED("确认未完成"),
    RESUMED("继续处理"), PAUSED("任务已暂停"), TOOL("运行工具"), TOOL_DONE("工具已结束"),
    BATCH("运行工具组"), BATCH_DONE("工具组已结束"), READ("读取结果已就绪"),
    PATCH("文件变更"), COMMAND("命令已结束"), TAINT("检测到不可信内容"),
    SUB_START("子任务已开始"), SUB_THINK("子任务正在分析"), SUB_TOOL("子任务使用工具"),
    SUB_WAIT("子任务需要本人确认"), SUB_ROUND("子任务本轮结束"), SUB_DONE("子任务已完成"),
    SUB_FAILED("子任务未完成"), SUB_CANCELLED("子任务已取消"),
    REVIEW("等待验收"), COMPLETED("任务已完成"), CANCELLED("任务已取消"),
    FAILED("任务未完成"), STOPPED("任务已急停"),
}

/** Public trace copy is assembled from allowlisted labels and bounded operational values. */
internal object ExecutionTraceCopy {
    private val tools = setOf(
        "list_tree", "glob_files", "read_file", "read_document", "rg_search", "git_inspect", "web_search",
        "read_url", "apply_patch", "export_document", "delete_file", "move_file", "run_command",
        "spawn_subagent", "ask_user", "update_todo", "tool_batch",
    )
    private val roles = mapOf("research" to "资料", "verifier" to "验证", "worker" to "执行")
    private val metric = Regex("(?:[0-9]{1,12} (?:个节点|步|项|tokens)|len=[0-9]{1,10}|[+][0-9]{1,10}/-[0-9]{1,10}|退出码 -?[0-9]{1,10})")
    private val roundMetric = Regex("(?:资料|验证|执行) · 第 [0-9]{1,4}/[0-9]{1,4} 轮(?: · [0-9]{1,12} tokens)?")
    private val subId = Regex("sub_[0-9a-f]{10}")
    private val titles = TraceLabel.entries.mapTo(hashSetOf(), TraceLabel::title)

    fun title(raw: String): String = safe(raw, 24)?.takeIf { it in titles } ?: TraceLabel.ACTION.title

    fun detail(raw: String?): String? = raw?.let { safe(it, 60) }?.takeIf { value ->
        val core = if (value.substringAfterLast(" · ") in tools) value.substringBeforeLast(" · ") else value
        value in tools || metric.matches(core) || roundMetric.matches(core)
    }

    fun tool(name: String): String? = detail(name)?.takeIf { it in tools }
    fun subagentId(id: String?): String? = id?.takeIf(subId::matches)

    fun subagent(role: String, round: Int, maxRounds: Int, tool: String?, tokens: Long?): String =
        listOfNotNull(
            "${roles.getValue(role)} · 第 $round/$maxRounds 轮",
            tokens?.let { "${it.coerceIn(0, 999_999_999_999)} tokens" },
            tool?.let(::tool),
        ).joinToString(" · ")

    private fun safe(raw: String, maxChars: Int): String? =
        Mode1InterventionNotificationRouter.sanitize(raw, maxChars)
            .takeIf { it.isNotBlank() && !AccessibilityTreePruner.hasSuspiciousHiddenSemantics(it) }
}

/** One buffer owns a run's sequence and publishes in order even with concurrent tool workers. */
internal class ExecutionTraceBuffer(
    private val runId: String,
    private val engine: ExecutionTraceEngine,
    private val clockMs: () -> Long = System::currentTimeMillis,
) {
    private val events = ArrayDeque<ExecutionTraceEvent>()
    private var seq = 0L
    private var sealed = false

    @Synchronized
    fun record(
        kind: ExecutionTraceKind,
        status: ExecutionTraceStatus,
        label: TraceLabel,
        detail: String? = null,
        elapsedMs: Long? = null,
        subagentId: String? = null,
        terminal: Boolean = false,
        publish: (ExecutionTraceEvent) -> Unit = {},
    ) {
        if (sealed) return
        val event = ExecutionTraceEvent(
            runId, ++seq, engine, kind, status, ExecutionTraceCopy.title(label.title),
            ExecutionTraceCopy.detail(detail), elapsedMs?.coerceAtLeast(0),
            ExecutionTraceCopy.subagentId(subagentId), clockMs(),
        )
        if (events.size == LIVE_LIMIT) events.removeFirst()
        events.addLast(event)
        sealed = terminal
        publish(event)
    }

    @Synchronized
    fun isFinished(): Boolean = sealed

    @Synchronized
    fun snapshot(): List<ExecutionTraceEvent> = events.toList()

    companion object {
        const val LIVE_LIMIT = 60
    }
}

internal object ExecutionTraceArchive {
    const val KEY = "traceV1"
    const val LIMIT = 40
    const val MAX_BYTES = 8192
    private val codec = StrictJsonCodec()
    private const val NUMBER_BASE = 1_000_000L

    // Chat JSON applies its general PII redactor to numeric literals. Store typed
    // long counters in short decimal chunks so they survive the same storage path.
    private fun numberChunks(value: Long): List<Long> =
        generateSequence(value.coerceAtLeast(0L)) { (it / NUMBER_BASE).takeIf { quotient -> quotient != 0L } }
            .map { it % NUMBER_BASE }.toList()

    private fun readNumberChunks(raw: Any?): Long? {
        val chunks = raw as? List<*> ?: return null
        if (chunks.size !in 1..4) return null
        var value = 0L
        for (chunk in chunks.asReversed()) {
            val part = (chunk as? StrictJsonCodec.JsonNumber)?.asLongOrNull()
                ?.takeIf { it in 0 until NUMBER_BASE } ?: return null
            if (value > (Long.MAX_VALUE - part) / NUMBER_BASE) return null
            value = value * NUMBER_BASE + part
        }
        return value
    }

    fun fields(events: List<ExecutionTraceEvent>): List<Map<String, Any>> {
        val rows = ArrayDeque<Map<String, Any>>()
        var bytes = 2
        for (event in events.takeLast(LIMIT).asReversed()) {
            val row = buildMap {
                put("s", event.seq)
                put("k", event.kind.name)
                put("v", event.status.name)
                put("t", ExecutionTraceCopy.title(event.title))
                ExecutionTraceCopy.detail(event.detail)?.let { put("d", it) }
                event.elapsedMs?.let { put("m", numberChunks(it)) }
                ExecutionTraceCopy.subagentId(event.subagentId)?.let {
                    put("a", it.removePrefix("sub_").chunked(5).joinToString(":"))
                }
                put("ts", numberChunks(event.timestampMs))
            }
            val cost = StrictJsonCodec.encode(row).encodeToByteArray().size + if (rows.isEmpty()) 0 else 1
            if (bytes + cost > MAX_BYTES) break
            rows.addFirst(row)
            bytes += cost
        }
        return rows.toList()
    }

    fun readCard(json: String?, runId: String, engine: ExecutionTraceEngine): List<ExecutionTraceEvent>? =
        json?.let { runCatching { codec.parseObject(it)[KEY] }.getOrNull() }?.let { read(it, runId, engine) }

    fun read(value: Any?, runId: String, engine: ExecutionTraceEngine): List<ExecutionTraceEvent>? {
        val rows = value as? List<*> ?: return null
        return rows.takeLast(LIMIT).mapNotNull { item ->
            val row = item as? Map<*, *> ?: return@mapNotNull null
            fun number(key: String) = (row[key] as? StrictJsonCodec.JsonNumber)?.asLongOrNull()
            val seq = number("s")?.takeIf { it > 0 } ?: return@mapNotNull null
            val kind = ExecutionTraceKind.entries.firstOrNull { it.name == row["k"] } ?: return@mapNotNull null
            val status = ExecutionTraceStatus.entries.firstOrNull { it.name == row["v"] } ?: return@mapNotNull null
            val title = ExecutionTraceCopy.title(row["t"] as? String ?: return@mapNotNull null)
            val timestamp = readNumberChunks(row["ts"]) ?: 0L
            val childId = (row["a"] as? String)?.takeIf { it.length == 11 && it[5] == ':' }
                ?.let { ExecutionTraceCopy.subagentId("sub_" + it.removeRange(5, 6)) }
            ExecutionTraceEvent(
                runId, seq, engine, kind, status, title, ExecutionTraceCopy.detail(row["d"] as? String),
                readNumberChunks(row["m"]), childId, timestamp,
            )
        }.distinctBy(ExecutionTraceEvent::seq).sortedBy(ExecutionTraceEvent::seq)
    }
}

internal class ExecutionTraceDisclosure {
    private var expanded: Boolean? = null
    private var terminal = false

    fun bind(isTerminal: Boolean) {
        if (isTerminal != terminal) {
            terminal = isTerminal
            reset()
        }
    }

    val isExpanded: Boolean get() = expanded ?: !terminal

    fun toggle() { expanded = !isExpanded }

    fun reset() { expanded = null }

    fun visibleEvents(events: List<ExecutionTraceEvent>, hostVisible: Boolean): List<ExecutionTraceEvent> =
        if (!hostVisible || !isExpanded) emptyList() else if (terminal) events else events.takeLast(8)

    companion object {
        const val REFRESH_DELAY_MS = 120L
    }
}


/** Coalesces notifications from producers into one scheduled main-thread refresh. */
internal class ExecutionTraceRefresh(
    private val schedule: (Long, () -> Unit) -> Unit,
    private val refresh: () -> Unit,
) {
    private var queued = false

    @Synchronized
    fun request() {
        if (queued) return
        queued = true
        schedule(ExecutionTraceDisclosure.REFRESH_DELAY_MS) {
            synchronized(this) { queued = false }
            refresh()
        }
    }
}
