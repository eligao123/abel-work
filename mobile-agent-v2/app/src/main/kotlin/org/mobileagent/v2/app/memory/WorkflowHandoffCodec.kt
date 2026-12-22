package org.mobileagent.v2.app.memory
import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.app.chat.SoulDocumentPartitioner
import org.mobileagent.v2.app.chat.tool.ChatToolOutputGuard
import org.mobileagent.v2.app.variant.VariantSecretGuard
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
enum class HandoffTargetProfile(val charBudget: Int) {
    TARGET_CODING_AGENT(2_400),
    TARGET_GENERAL_AGENT(1_400),
}
data class HandoffLessonInput(val trigger: String, val pitfall: String, val resolution: String)
sealed class HandoffCompileResult {
    data class Accepted(val markdown: String, val redactionCount: Int) : HandoffCompileResult()
    data class Blocked(val reason: String, val redactionCount: Int) : HandoffCompileResult()
}
/** Deterministic HANDOFF.md compiler with mandatory identity-less slicing and secret redaction. */
class WorkflowHandoffCompiler {
    internal fun compile(
        workstream: WorkstreamState,
        soulDocument: SoulDocumentPartitioner.Document,
        lessons: List<AgentLesson> = emptyList(),
        targetProfile: HandoffTargetProfile = HandoffTargetProfile.TARGET_CODING_AGENT,
        runtimeSecrets: List<String> = emptyList(),
    ): HandoffCompileResult = compileInputs(
        workstream, soulDocument.userEditable,
        lessons.map { HandoffLessonInput(it.triggerPattern, it.pitfallSummary, it.resolutionAdvice) },
        targetProfile, runtimeSecrets,
    )
    fun compile(
        workstream: WorkstreamState,
        soulSlice: String,
        lessons: List<HandoffLessonInput> = emptyList(),
        targetProfile: HandoffTargetProfile = HandoffTargetProfile.TARGET_CODING_AGENT,
        runtimeSecrets: List<String> = emptyList(),
    ): HandoffCompileResult = compileInputs(workstream, soulSlice, lessons, targetProfile, runtimeSecrets)
    private fun compileInputs(
        workstream: WorkstreamState,
        soulSlice: String,
        lessons: List<HandoffLessonInput>,
        profile: HandoffTargetProfile,
        runtimeSecrets: List<String>,
    ): HandoffCompileResult {
        var redactions = 0
        fun prepare(raw: String, stripEngineering: Boolean): String {
            val filtered = raw.replace("\r\n", "\n").replace('\r', '\n').lineSequence().mapNotNull { line ->
                val clean = line.trim()
                when {
                    clean.isEmpty() -> null
                    isBlockedLine(clean) -> { redactions++; null }
                    else -> {
                        var text = oneLine(clean)
                        if (stripEngineering) {
                            val stripped = stripEngineeringDetails(text)
                            if (stripped != text) redactions++
                            text = stripped
                        }
                        text
                    }
                }
            }.joinToString("\n").trim()
            return filtered
        }
        val strip = profile == HandoffTargetProfile.TARGET_GENERAL_AGENT
        val soul = prepare(soulSlice, strip).take(MAX_SOUL_SLICE_CHARS).ifBlank { "（无用户可编辑身份切片）" }
        val title = prepare(workstream.title, strip).ifBlank { workstream.workstreamId }
        val goal = prepare(workstream.goalSummary, strip).ifBlank { "无" }
        val checkpoint = prepare(workstream.currentCheckpoint, strip).ifBlank { "无" }
        val nextAction = prepare(workstream.nextAction, strip).ifBlank { "无" }
        val constraints = prepare(workstream.hardConstraints, strip).ifBlank { "无" }
        val lessonLines = lessons.asSequence().mapNotNull { lesson ->
            val trigger = prepare(lesson.trigger, strip)
            val pitfall = prepare(lesson.pitfall, strip)
            val resolution = prepare(lesson.resolution, strip)
            if (pitfall.isBlank() && resolution.isBlank()) null
            else "- ${trigger.ifBlank { "经验" }}：${pitfall.ifBlank { "避免同类问题" }} → ${resolution.ifBlank { "复核后继续" }}"
        }.take(5).toList()
        val returnBlock = buildReturnBlock(workstream, checkpoint, nextAction)
        val body = buildString {
            appendLine("# HANDOFF.md")
            appendLine("mars-handoff/v1")
            appendLine("workstream_id: ${workstream.workstreamId}")
            appendLine("target_profile: ${profile.name}")
            appendLine()
            appendLine("## 1. SOUL.md 工作切片")
            appendLine(soul)
            appendLine()
            appendLine("## 2. 任务目标与当前坐标")
            appendLine("- 标题：$title")
            appendLine("- 目标：$goal")
            appendLine("- 当前坐标：$checkpoint")
            appendLine("- 下一步：$nextAction")
            appendLine()
            appendLine("## 3. 硬红线")
            appendLine(constraints)
            appendLine()
            appendLine("## 4. 同领域 Top-5 避坑经验")
            if (lessonLines.isEmpty()) appendLine("无") else lessonLines.forEach(::appendLine)
            appendLine()
            appendLine("## 5. 回传约定")
            appendLine(RETURN_INSTRUCTION)
            appendLine(returnBlock)
        }.trimEnd()
        val bounded = fitWithReturnBlock(body, profile.charBudget, returnBlock)
        fun stage(input: String, transform: (String) -> String): String {
            val output = transform(input)
            if (output != input) redactions++
            return output
        }
        var clean = stage(bounded) { SensitiveTextRedactor.redact(it) }
        clean = stage(clean) { ChatToolOutputGuard.redactAll(it, runtimeSecrets) }
        if (VariantSecretGuard.containsSecret(clean)) {
            clean = stage(clean) { VariantSecretGuard.redact(it) }
        }
        if (VariantSecretGuard.containsSecret(clean)) {
            return HandoffCompileResult.Blocked("SECRET_RESIDUAL", redactions)
        }
        if (SensitiveTextRedactor.redact(clean) != clean) {
            clean = stage(clean) { SensitiveTextRedactor.redact(it) }
        }
        if (clean.length > profile.charBudget) clean = clean.take(profile.charBudget)
        return HandoffCompileResult.Accepted(clean, redactions)
    }
    private fun buildReturnBlock(
        workstream: WorkstreamState,
        checkpoint: String,
        nextAction: String,
    ): String {
        val template = linkedMapOf<String, Any?>(
            "workstream_id" to workstream.workstreamId,
            "status" to workstream.status.name,
            "checkpoint" to checkpoint,
            "next_action" to nextAction,
            "new_constraints" to "",
            "lessons" to emptyList<Any?>(),
        )
        return "$RETURN_START\n${StrictJsonCodec.encode(template)}\n$RETURN_END"
    }
    private fun fitWithReturnBlock(full: String, budget: Int, returnBlock: String): String {
        if (full.length <= budget) return full
        val available = budget - returnBlock.length - 1
        if (available <= 0) return full.take(budget)
        return full.take(available).trimEnd() + "\n" + returnBlock
    }
    private fun isBlockedLine(line: String): Boolean =
        Gate1TaintScanner.containsTaint(line) ||
            ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(line) ||
            line.contains(FAMILY_DICTIONARY_TOKEN, ignoreCase = true) ||
            FAMILY_LABELS.any { line.contains(it) }
    private fun stripEngineeringDetails(text: String): String {
        var clean = PRIVATE_PATH.replace(text, "")
        clean = BRANCH_NAME.replace(clean, "")
        clean = clean.replace(Regex("\\s{2,}"), " ").trim()
        return clean
    }
    private fun oneLine(text: String): String = text
        .filter { it == '\n' || it == '\t' || (!it.isISOControl() && it.category != CharCategory.FORMAT) }
        .replace(Regex("[\\r\\n\\t]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()
    companion object {
        const val RETURN_START = "=== MARS_HANDOFF_RETURN_V1 ==="
        const val RETURN_END = "=== END_MARS_HANDOFF_RETURN ==="
        const val MAX_SOUL_SLICE_CHARS = 300
        private const val RETURN_INSTRUCTION =
            "请在下一次回传时保留 $RETURN_START 与 $RETURN_END 定界符，并在其中填写单行 JSON：" +
                "workstream_id/status/checkpoint/next_action/new_constraints/lessons[]。"
        private const val FAMILY_DICTIONARY_TOKEN = "soul_family_dictionary"
        private val FAMILY_LABELS = listOf("常用医院", "小区大门", "家人微信备注", "常买日用品")
        private val PRIVATE_PATH = Regex(
            "(?i)(?:[A-Za-z]:\\\\[^\\s，。；;）)]+|/(?:home|Users|root|mnt|opt|var|tmp|usr)/[^\\s，。；;）)]+)",
        )
        private val BRANCH_NAME = Regex("(?i)\\b(?:feat|fix|chore|release|hotfix)/[A-Za-z0-9._/-]+")
    }
}
data class HandoffReturnDraft(val workstreamId: String, val status: WorkstreamStatus?, val checkpoint: String, val nextAction: String, val newConstraints: String, val lessons: List<HandoffLessonInput>, val fallbackMode: Boolean = false)
sealed class HandoffParseResult {
    data class Parsed(val draft: HandoffReturnDraft) : HandoffParseResult()
    data class Rejected(val reason: String) : HandoffParseResult()
}
data class HandoffLessonPreview(val index: Int, val lesson: HandoffLessonInput, val accepted: Boolean, val rejectionReason: String?)
data class HandoffPreview(val workstreamId: String, val targetExists: Boolean, val fallbackMode: Boolean, val status: WorkstreamStatus?, val checkpoint: String, val nextAction: String, val newConstraints: String, val existingCheckpoint: String?, val existingNextAction: String?, val lessons: List<HandoffLessonPreview>, val parseRejectedReason: String? = null)
sealed class HandoffApplyResult {
    data class Applied(
        val workstream: WorkstreamState,
        val writtenLessons: Int,
        val rejectedLessons: Int,
    ) : HandoffApplyResult()
    data class Rejected(val reason: String) : HandoffApplyResult()
}
/** Parses MARS_HANDOFF_RETURN_V1 (or Chinese four-line fallback), previews diffs and applies safely. */
class WorkflowHandoffImporter(
    private val workstreamStore: WorkstreamStateStore,
    private val lessonDistiller: AgentLessonDistiller,
    private val lessonStore: AgentLessonStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private val json = StrictJsonCodec(maxDepth = 16, rejectDuplicateKeys = true)
    fun parse(rawText: String, fallbackWorkstreamId: String? = null): HandoffParseResult {
        val start = rawText.lastIndexOf(WorkflowHandoffCompiler.RETURN_START)
        val end = if (start >= 0) rawText.indexOf(WorkflowHandoffCompiler.RETURN_END, start + WorkflowHandoffCompiler.RETURN_START.length) else -1
        if (start >= 0 && end > start) {
            val payload = rawText.substring(start + WorkflowHandoffCompiler.RETURN_START.length, end).trim()
            val root = runCatching { json.parseObject(payload) }.getOrNull()
                ?: return HandoffParseResult.Rejected("INVALID_JSON")
            val id = (root["workstream_id"] as? String)?.trim().orEmpty()
                .ifBlank { fallbackWorkstreamId?.trim().orEmpty() }
            val statusText = (root["status"] as? String)?.trim()?.uppercase().orEmpty()
            val status = if (statusText.isEmpty()) null else {
                WorkstreamStatus.values().firstOrNull { it.name == statusText }
                    ?: return HandoffParseResult.Rejected("INVALID_STATUS")
            }
            val constraints = when (val raw = root["new_constraints"]) {
                null -> ""
                is String -> raw.trim()
                is List<*> -> raw.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }.joinToString("；")
                else -> return HandoffParseResult.Rejected("INVALID_NEW_CONSTRAINTS")
            }
            val lessons = parseLessons(root["lessons"])
                ?: return HandoffParseResult.Rejected("INVALID_LESSONS")
            return HandoffParseResult.Parsed(
                HandoffReturnDraft(
                    workstreamId = id,
                    status = status,
                    checkpoint = (root["checkpoint"] as? String)?.trim().orEmpty(),
                    nextAction = (root["next_action"] as? String)?.trim().orEmpty(),
                    newConstraints = constraints,
                    lessons = lessons,
                    fallbackMode = false,
                ),
            )
        }
        val lines = rawText.replace("\r\n", "\n").replace('\r', '\n').lineSequence()
            .map { it.trim() }.filter(String::isNotEmpty).toList()
        var checkpoint = ""
        var nextAction = ""
        var constraints = ""
        var experience = ""
        var found = false
        for (line in lines) {
            val match = FALLBACK_LINE.matchEntire(line) ?: continue
            found = true
            val value = match.groupValues[2].trim()
            when (match.groupValues[1]) {
                "当前进度" -> checkpoint = value
                "下一步" -> nextAction = value
                "新增约束" -> constraints = value
                "避坑经验" -> experience = (if (experience.isEmpty()) value else "$experience；$value")
            }
        }
        if (!found) return HandoffParseResult.Rejected("NO_HANDOFF_RETURN")
        val fallbackLessons = if (experience.isBlank()) emptyList() else listOf(
            HandoffLessonInput("回传经验", experience, "按回传经验规避并复核"),
        )
        return HandoffParseResult.Parsed(
            HandoffReturnDraft(
                workstreamId = fallbackWorkstreamId?.trim().orEmpty(),
                status = null,
                checkpoint = checkpoint,
                nextAction = nextAction,
                newConstraints = constraints,
                lessons = fallbackLessons,
                fallbackMode = true,
            ),
        )
    }
    fun preview(rawText: String, targetWorkstreamId: String? = null): HandoffPreview =
        when (val parsed = parse(rawText, targetWorkstreamId)) {
            is HandoffParseResult.Rejected -> HandoffPreview(
                workstreamId = targetWorkstreamId.orEmpty(), targetExists = false,
                fallbackMode = false, status = null, checkpoint = "", nextAction = "",
                newConstraints = "", existingCheckpoint = null, existingNextAction = null,
                lessons = emptyList(), parseRejectedReason = parsed.reason,
            )
            is HandoffParseResult.Parsed -> preview(parsed.draft, targetWorkstreamId)
        }
    fun preview(draft: HandoffReturnDraft, targetWorkstreamId: String? = null): HandoffPreview {
        val id = draft.workstreamId.ifBlank { targetWorkstreamId?.trim().orEmpty() }
        val existing = id.takeIf { it.isNotBlank() }?.let(workstreamStore::get)
        val lessonPreviews = draft.lessons.mapIndexed { index, lesson ->
            val observation = observationFor(lesson)
            when (val result = lessonDistiller.distill(observation)) {
                is LessonDistillResult.Accepted -> HandoffLessonPreview(index, lesson, true, null)
                is LessonDistillResult.Rejected -> HandoffLessonPreview(index, lesson, false, result.reason)
            }
        }
        return HandoffPreview(
            workstreamId = id, targetExists = existing != null, fallbackMode = draft.fallbackMode,
            status = draft.status, checkpoint = draft.checkpoint, nextAction = draft.nextAction,
            newConstraints = draft.newConstraints, existingCheckpoint = existing?.currentCheckpoint,
            existingNextAction = existing?.nextAction, lessons = lessonPreviews,
        )
    }
    fun apply(rawText: String, targetWorkstreamId: String? = null): HandoffApplyResult =
        when (val parsed = parse(rawText, targetWorkstreamId)) {
            is HandoffParseResult.Rejected -> HandoffApplyResult.Rejected(parsed.reason)
            is HandoffParseResult.Parsed -> apply(preview(parsed.draft, targetWorkstreamId))
        }
    fun apply(preview: HandoffPreview): HandoffApplyResult {
        if (preview.parseRejectedReason != null) return HandoffApplyResult.Rejected(preview.parseRejectedReason)
        val existing = preview.workstreamId.takeIf { it.isNotBlank() }?.let(workstreamStore::get)
            ?: return HandoffApplyResult.Rejected("UNKNOWN_WORKSTREAM")
        val mergedConstraints = mergeConstraints(existing.hardConstraints, preview.newConstraints)
        val updated = workstreamStore.upsert(
            WorkstreamDraft(
                workstreamId = existing.workstreamId,
                title = existing.title,
                status = preview.status ?: existing.status,
                pinned = existing.pinned,
                goalSummary = existing.goalSummary,
                currentCheckpoint = preview.checkpoint.ifBlank { existing.currentCheckpoint },
                nextAction = preview.nextAction.ifBlank { existing.nextAction },
                hardConstraints = mergedConstraints,
                memoryNamespace = existing.memoryNamespace,
            ),
        )
        if (updated is WorkstreamWriteResult.Rejected) return HandoffApplyResult.Rejected(updated.reason)
        val acceptedState = (updated as WorkstreamWriteResult.Accepted).state
        var written = 0
        var rejected = 0
        preview.lessons.forEach { lesson ->
            if (!lesson.accepted) {
                rejected++
            } else {
                when (lessonDistiller.distillAndWrite(observationFor(lesson.lesson), lessonStore)) {
                    is LessonDistillResult.Accepted -> written++
                    is LessonDistillResult.Rejected -> rejected++
                }
            }
        }
        return HandoffApplyResult.Applied(acceptedState, written, rejected)
    }
    private fun observationFor(lesson: HandoffLessonInput): LessonObservation = LessonObservation(
        scope = LessonScope.CHAT,
        appPackage = "",
        triggerText = lesson.trigger,
        pitfallText = lesson.pitfall,
        resolutionText = lesson.resolution,
        source = LessonSource.USER_CORRECTION,
        confidenceScore = LESSON_CONFIDENCE,
    )
    private fun parseLessons(raw: Any?): List<HandoffLessonInput>? {
        if (raw == null) return emptyList()
        val list = raw as? List<*> ?: return null
        return list.take(MAX_IMPORT_LESSONS).map { item ->
            when (item) {
                is Map<*, *> -> HandoffLessonInput(
                    trigger = (item["trigger"] ?: item["trigger_pattern"])?.toString()?.trim().orEmpty().ifBlank { "回传经验" },
                    pitfall = (item["pitfall"] ?: item["pitfall_summary"])?.toString()?.trim().orEmpty(),
                    resolution = (item["resolution"] ?: item["resolution_advice"])?.toString()?.trim().orEmpty(),
                )
                is String -> HandoffLessonInput("回传经验", item.trim(), "按回传经验规避并复核")
                else -> HandoffLessonInput("回传经验", "", "")
            }
        }
    }
    private fun mergeConstraints(existing: String, incoming: String): String {
        if (incoming.isBlank()) return existing
        if (existing.isBlank()) return incoming.take(WorkstreamStateStore.MAX_CONSTRAINTS_CHARS)
        if (existing.contains(incoming)) return existing
        return "$existing；$incoming".take(WorkstreamStateStore.MAX_CONSTRAINTS_CHARS)
    }
    companion object {
        const val LESSON_CONFIDENCE = 0.60
        private const val MAX_IMPORT_LESSONS = 20
        private val FALLBACK_LINE = Regex("^(当前进度|下一步|新增约束|避坑经验)\\s*[:：]\\s*(.*)$")
    }
}