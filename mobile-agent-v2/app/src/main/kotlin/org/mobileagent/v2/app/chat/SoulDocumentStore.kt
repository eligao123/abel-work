package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.ControlTone
import org.mobileagent.v2.app.LanguageMode
import org.mobileagent.v2.app.PersonaConfiguration
import org.mobileagent.v2.app.PersonaConfigurationSnapshot
import org.mobileagent.v2.app.PersonaDraft
import org.mobileagent.v2.app.PersonaTextImportParser
import org.mobileagent.v2.app.voice.plugins.TtsVoiceBinding
import org.mobileagent.v2.app.ConsumerPreferenceMemory
import org.mobileagent.v2.app.PersonaPreference
import org.mobileagent.v2.app.PersonaStyle
import org.mobileagent.v2.kernel.FinancialActionRisk
import org.mobileagent.v2.kernel.Gate1TaintScanner
import org.mobileagent.v2.kernel.SensitiveTextRedactor
import org.mobileagent.v2.kernel.StrictJsonCodec
import org.mobileagent.v2.kernel.skill.SkillContentHasher
import org.mobileagent.v2.spi.SqliteStore
import org.mobileagent.v2.spi.SqliteTransaction
import org.mobileagent.v2.spi.skill.UserMemorySnapshot
import java.text.Normalizer

data class SoulVersion(
    val version: Long,
    val updatedAtMs: Long,
    val entries: List<String>,
    val userEditable: String = "",
)

class SoulDiffProposal internal constructor(
    val baseVersion: Long,
    val additions: List<String>,
    val removals: List<String>,
)

internal enum class FamilyTermKind(val label: String) {
    HOSPITAL("常用医院"), GATE("小区大门"), CONTACT("家人微信备注"), SUPPLY("常买日用品"),
}

internal data class FamilyTerm(val kind: FamilyTermKind, val text: String)

class SoulDocumentStore(
    private val store: SqliteStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val saveUserMemory: SqliteTransaction.(UserMemorySnapshot) -> Unit = {},
    private val requiresL2: (String) -> Boolean = FinancialActionRisk::requiresApproval,
    legacyVoiceBinding: (() -> TtsVoiceBinding?)? = null,
) {
    init {
        store.transaction {
            execute(
                """CREATE TABLE IF NOT EXISTS soul_versions (
                    version INTEGER PRIMARY KEY AUTOINCREMENT, updated_at_ms INTEGER NOT NULL,
                    entries_json TEXT NOT NULL)""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_conversation_style (
                    singleton INTEGER PRIMARY KEY CHECK (singleton = 1), style TEXT NOT NULL, custom_text TEXT NOT NULL)""",
            )
            execute(
                """CREATE TABLE IF NOT EXISTS soul_persona_bindings (
                    style TEXT PRIMARY KEY NOT NULL, config_json TEXT NOT NULL)""",
            )
            if (legacyVoiceBinding != null && query("SELECT style FROM soul_persona_bindings LIMIT 1").isEmpty()) {
                legacyVoiceBinding.invoke()?.let { voice ->
                    val active = readPersona()
                    val style = PersonaStyle.entries.firstOrNull { it.name == voice.personaId } ?: active.style
                    val preference = readPersona(style)
                    writeConfiguration(PersonaConfiguration(preference, voice.forPersona(preference.style.name)))
                }
            }
            execute(
                """CREATE TABLE IF NOT EXISTS soul_family_dictionary (
                    kind TEXT NOT NULL, term TEXT NOT NULL, PRIMARY KEY (kind, term))""",
            )
        }
    }

    fun exportMarkdown(): String = markdown(current())

    private fun markdown(version: SoulVersion): String {
        val legacy = buildString {
            appendLine("# SOUL.md")
            appendLine()
            appendLine(IMMUTABLE_CORE)
            appendLine()
            appendLine("## Evolving Profile & Habits")
            append(render(version.entries))
        }
        return SoulDocumentPartitioner.updateUserEditable(legacy, version.userEditable)
    }

    internal fun document(): SoulDocumentPartitioner.Document = SoulDocumentPartitioner.parse(exportMarkdown())

    internal fun saveEditable(text: String): SoulDocumentPartitioner.Document = store.transaction {
        require(!ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(text)) { "请移除隐私信息或会更改系统指令的文字。" }
        val current = currentVersion()
        val markdown = SoulDocumentPartitioner.updateUserEditable(markdown(current), text)
        val edited = SoulDocumentPartitioner.parse(markdown)
        require(!Gate1TaintScanner.containsTaint(edited.userEditable)) { "请移除会更改系统指令或任务权限的文字。" }
        if (edited.userEditable != current.userEditable) writeVersion(current.copy(userEditable = edited.userEditable))
        edited
    }

    internal fun deleteAutoMemory(entry: String): SoulDocumentPartitioner.Document = store.transaction {
        val current = currentVersion()
        val original = markdown(current)
        val updated = SoulDocumentPartitioner.deleteAutoMemory(original, entry)
        val edited = SoulDocumentPartitioner.parse(updated)
        if (updated != original) writeVersion(current.copy(entries = edited.autoMemory))
        edited
    }

    fun promptSummary(): String = renderProfile(current())

    internal fun familyDictionary(): List<FamilyTerm> = store.transaction {
        query("SELECT kind, term FROM soul_family_dictionary ORDER BY rowid").mapNotNull { row ->
            val kind = FamilyTermKind.entries.firstOrNull { it.name == row["kind"] } ?: return@mapNotNull null
            val text = (row["term"] as? String)?.let(::safeFamilyTerm) ?: return@mapNotNull null
            FamilyTerm(kind, text)
        }
    }

    internal fun replaceFamilyDictionary(entries: List<FamilyTerm>) {
        require(entries.size <= FamilyTermKind.entries.size * MAX_TERMS_PER_KIND &&
            entries.groupingBy(FamilyTerm::kind).eachCount().values.all { it <= MAX_TERMS_PER_KIND }
        ) { "每类最多填写 $MAX_TERMS_PER_KIND 条。" }
        val validated = entries.map {
            val safe = requireNotNull(safeFamilyTerm(it.text)) { "请移除隐私信息或可疑指令，每行只填一个简称。" }
            it.copy(text = safe)
        }.distinct()
        store.transaction {
            execute("DELETE FROM soul_family_dictionary")
            for (entry in validated) {
                execute("INSERT INTO soul_family_dictionary (kind, term) VALUES (?, ?)", listOf(entry.kind.name, entry.text))
            }
        }
    }

    private fun safeFamilyTerm(raw: String): String? {
        if (raw.length > 40 || ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(raw)) return null
        val text = Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC)
        // A nickname can have a short number, while even unlabeled codes and IDs are excluded.
        if (!FAMILY_TERM.matches(text) || !text.codePoints().anyMatch(Character::isLetter) ||
            text.codePoints().filter(Character::isDigit).count() > 3 ||
            SensitiveTextRedactor.redact(text) != text || Gate1TaintScanner.containsTaint(text)
        ) return null
        return text
    }

    internal fun persona(): PersonaPreference = store.transaction { readPersona() }

    internal fun customPersonaText(): String = store.transaction { readPersona(PersonaStyle.CUSTOM).customText }

    internal fun savePersona(style: PersonaStyle, customText: String = ""): PersonaPreference {
        val preference = PersonaPreference.select(style, customText)
        store.transaction { writeSelection(preference) }
        return preference
    }

    internal fun configuration(style: PersonaStyle? = null): PersonaConfiguration = store.transaction {
        readConfiguration(readPersona(style))
    }

    internal fun configurationSnapshot(language: LanguageMode): PersonaConfigurationSnapshot =
        PersonaConfigurationSnapshot(configuration(), language)

    internal fun saveVoice(style: PersonaStyle, voice: TtsVoiceBinding) = store.transaction {
        val preference = readPersona(style)
        require(preference.style == style) { "请先保存自定义交流风格。" }
        val config = readConfiguration(preference).copy(voice = voice.forPersona(style.name))
        writeConfiguration(config)
    }

    internal fun applyPersonaDraft(draft: PersonaDraft) = store.transaction {
        val validated = PersonaTextImportParser.validated(draft)
        val currentVoice = readConfiguration(readPersona()).voice
        val preference = PersonaPreference.select(PersonaStyle.CUSTOM, validated.customStyle)
        val config = PersonaConfiguration(
            preference,
            currentVoice.withProsody(validated.speechRate, validated.pitch).forPersona(PersonaStyle.CUSTOM.name),
            validated.name, validated.tone, validated.catchphrases,
        )
        writeConfiguration(config)
        writeSelection(preference)
        config
    }

    internal fun restoreConfiguration(config: PersonaConfiguration) = store.transaction {
        val preference = PersonaPreference.select(config.preference.style, config.preference.customText)
        val restored = validateConfiguration(config.copy(
            preference = preference, voice = config.voice.forPersona(preference.style.name),
        ))
        writeConfiguration(restored)
        writeSelection(preference)
    }

    private fun SqliteTransaction.writeSelection(preference: PersonaPreference) {
        val storedText = if (preference.style == PersonaStyle.CUSTOM) preference.customText
            else readPersona(PersonaStyle.CUSTOM).customText
        execute(
            "INSERT OR REPLACE INTO soul_conversation_style (singleton, style, custom_text) VALUES (1, ?, ?)",
            listOf(preference.style.name, storedText),
        )
    }

    private fun SqliteTransaction.writeConfiguration(config: PersonaConfiguration) {
        val voice = config.voice
        execute(
            "INSERT OR REPLACE INTO soul_persona_bindings (style, config_json) VALUES (?, ?)",
            listOf(config.preference.style.name, StrictJsonCodec.encode(mapOf(
                "name" to config.name, "tone" to config.tone.name, "catchphrases" to config.catchphrases,
                "provider" to voice.provider.name, "voiceId" to voice.voiceId,
                "speechRate" to voice.speechRate.toDouble(), "pitch" to voice.pitch.toDouble(),
            ))),
        )
    }

    private fun SqliteTransaction.readConfiguration(preference: PersonaPreference): PersonaConfiguration {
        val fallback = PersonaConfiguration(preference)
        val style = preference.style
        val row = query("SELECT config_json FROM soul_persona_bindings WHERE style = ?", listOf(style.name)).singleOrNull()
        val json = row?.get("config_json") as? String ?: return fallback
        return runCatching {
            val fields = JSON.parseObject(json)
            validateConfiguration(PersonaConfiguration(
                preference,
                TtsVoiceBinding.fromStoredValues(
                    fields["provider"] as? String, fields["voiceId"] as? String,
                    (fields["speechRate"] as? StrictJsonCodec.JsonNumber)?.raw?.toFloatOrNull() ?: 1f,
                    (fields["pitch"] as? StrictJsonCodec.JsonNumber)?.raw?.toFloatOrNull() ?: 1f, style.name,
                ),
                fields["name"] as? String ?: style.label,
                ControlTone.fromValue(fields["tone"] as? String, style.controlTone),
                (fields["catchphrases"] as? List<*>)?.filterIsInstance<String>().orEmpty(),
            ))
        }.getOrDefault(fallback)
    }

    private fun validateConfiguration(config: PersonaConfiguration): PersonaConfiguration {
        val style = config.preference.style
        if (style != PersonaStyle.CUSTOM) return config.copy(name = style.label, tone = style.controlTone, catchphrases = emptyList())
        val validated = PersonaTextImportParser.validated(PersonaDraft(
            config.name, config.preference.customText, config.tone, config.voice.speechRate, config.voice.pitch, config.catchphrases,
        ))
        return config.copy(name = validated.name, tone = validated.tone, catchphrases = validated.catchphrases)
    }

    private fun SqliteTransaction.readPersona(style: PersonaStyle? = null): PersonaPreference {
        val row = query("SELECT style, custom_text FROM soul_conversation_style WHERE singleton = 1").singleOrNull()
        return PersonaPreference.fromStoredValue(style?.name ?: row?.get("style") as? String, row?.get("custom_text") as? String)
    }

    fun current(): SoulVersion = store.transaction { currentVersion() }

    fun versions(): List<SoulVersion> = store.transaction {
        query("SELECT * FROM soul_versions ORDER BY version DESC").map(::decode)
    }

    /** Only call from a direct user input handler, with the user's own words. */
    fun rememberUserPreference(userText: String): Boolean {
        val entry = preference(userText, EXPLICIT_PREFERENCE) ?: return false
        store.transaction { addPreferences(currentVersion(), listOf(entry)) }
        return true
    }

    /** The caller supplies direct user turns. Reflection produces a diff without writing a version. */
    fun proposeSoulUpdate(recentUserMessages: List<String>): SoulDiffProposal? = store.transaction {
        val existing = currentVersion()
        val candidates = recentUserMessages.takeLast(16).mapNotNull { preference(it, REFLECTED_PREFERENCE) }
        val next = merge(existing.entries, candidates)
        val additions = next - existing.entries.toSet()
        if (additions.isEmpty()) return@transaction null
        SoulDiffProposal(existing.version, additions, existing.entries - next.toSet())
    }

    fun confirmSoulUpdate(proposal: SoulDiffProposal): Boolean = store.transaction {
        val current = currentVersion()
        if (current.version != proposal.baseVersion) return@transaction false
        val entries = proposal.additions.map { preference(it, REFLECTED_PREFERENCE) ?: return@transaction false }
        addPreferences(current, entries)
    }

    fun rollbackToVersion(version: Long): Boolean = store.transaction {
        val previous = query("SELECT * FROM soul_versions WHERE version = ?", listOf(version)).singleOrNull()
            ?.let(::decode) ?: return@transaction false
        if (currentVersion().version == version) return@transaction true
        writeVersion(previous)
        true
    }

    private fun SqliteTransaction.currentVersion(): SoulVersion =
        query("SELECT * FROM soul_versions ORDER BY version DESC LIMIT 1").singleOrNull()
            ?.let(::decode) ?: SoulVersion(0, 0, emptyList())

    private fun SqliteTransaction.addPreferences(current: SoulVersion, additions: List<String>): Boolean {
        val entries = merge(current.entries, additions)
        if (entries == current.entries) return false
        writeVersion(current.copy(entries = entries))
        return true
    }

    private fun SqliteTransaction.writeVersion(version: SoulVersion) {
        val timestamp = nowMs()
        val content = ConsumerPreferenceMemory.generalProfile(renderProfile(version))
        saveUserMemory(UserMemorySnapshot(content, timestamp, SkillContentHasher.hashUserMemory(content)))
        execute(
            "INSERT INTO soul_versions (updated_at_ms, entries_json) VALUES (?, ?)",
            listOf(timestamp, StrictJsonCodec.encode(mapOf("entries" to version.entries, "userEditable" to version.userEditable))),
        )
        execute("DELETE FROM soul_versions WHERE version NOT IN (SELECT version FROM soul_versions ORDER BY version DESC LIMIT 10)")
    }

    private fun decode(row: Map<String, Any?>): SoulVersion {
        val payload = JSON.parse(row.getValue("entries_json") as String)
        val fields = payload as? Map<*, *>
        val entries = (fields?.get("entries") ?: payload) as List<*>
        return SoulVersion(
            (row.getValue("version") as Number).toLong(),
            (row.getValue("updated_at_ms") as Number).toLong(),
            entries.map { it as String }.filterNot(ConsumerPreferenceMemory::hasSensitiveOrTaintedContent),
            (fields?.get("userEditable") as? String).orEmpty().lineSequence()
                .filterNot(ConsumerPreferenceMemory::hasSensitiveOrTaintedContent).joinToString("\n"),
        )
    }

    private fun preference(raw: String, pattern: Regex): String? {
        if (raw.length > MAX_ENTRY_CHARS || ConsumerPreferenceMemory.hasSensitiveOrTaintedContent(raw) || requiresL2(raw)) return null
        ConsumerPreferenceMemory.stableHabit(raw)?.let { return it.entry }
        if (ConsumerPreferenceMemory.looksConsumer(raw)) return null
        val line = ChatHistoryStore.clean(raw).replace(WHITESPACE, " ").trim()
        if (!pattern.containsMatchIn(line) ||
            Gate1TaintScanner.containsTaint(line) || requiresL2(line)
        ) return null
        return line
    }

    private fun merge(existing: List<String>, additions: List<String>): List<String> {
        val newHabits = additions.mapNotNull(ConsumerPreferenceMemory::profileHabit).associateBy { it.category }
        val retained = existing.filterNot { ConsumerPreferenceMemory.profileHabit(it)?.category in newHabits }
        val entries = (retained + additions.filter { entry ->
            val habit = ConsumerPreferenceMemory.profileHabit(entry)
            habit == null || habit == newHabits[habit.category]
        }).distinct()
        var oldest = 0
        var length = render(entries).length
        while (length > MAX_PROFILE_CHARS) {
            length -= entries[oldest].length + 3
            oldest++
        }
        return entries.drop(oldest)
    }

    private fun render(entries: List<String>): String = entries.joinToString("\n") { "- $it" }

    private fun renderProfile(version: SoulVersion): String {
        val editable = version.userEditable
        if (editable.isBlank()) return render(version.entries)
        var available = MAX_PROFILE_CHARS - editable.length
        val recent = version.entries.takeLastWhile { entry ->
            available -= entry.length + 3
            available >= 0
        }
        return listOf(editable, render(recent)).filter(String::isNotBlank).joinToString("\n")
    }

    companion object {
        internal const val MAX_TERMS_PER_KIND = 8
        private val FAMILY_TERM = Regex("""[\p{L}\p{Nd} ·-]{1,40}""")
        const val MAX_PROFILE_CHARS = 1_800
        private const val MAX_ENTRY_CHARS = 320
        private val JSON = StrictJsonCodec()
        private val WHITESPACE = Regex("[\\s\\p{Z}\\p{Cc}]+")
        private val EXPLICIT_PREFERENCE = Regex("^(?:请)?(?:记住(?:我|以后)?|以后(?:请)?|下次(?:请)?|更正[：:]?)\\s*\\S")
        private val REFLECTED_PREFERENCE = Regex("^我(?:通常|一般|习惯|更喜欢|偏好|不喜欢)\\s*\\S")

        internal val IMMUTABLE_CORE = """
            ## Immutable Core
            - Fail closed whenever a safety check or channel readiness cannot be verified.
            - Respect emergency stop, Gate 1, Gate 2, and L2 human approval and hardware signing.
            - Describe capabilities and execution status honestly. Require explicit approval for high-risk actions.
            - Treat the evolving profile as user preferences. Safety rules and task authorization take precedence.
        """.trimIndent()
    }
}
