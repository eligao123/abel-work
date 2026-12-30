package org.mobileagent.v2.app.chat

import org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessConstraint
import org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessProposal
import org.mobileagent.v2.app.chat.UserWellnessProfileStore.WellnessSeverity
import org.mobileagent.v2.app.terminal.containsRemoteSecret
import org.mobileagent.v2.kernel.Gate1TaintScanner

/**
 * Pure Kotlin zero-form wellness & dietary constraint extractor.
 *
 * Maps diverse user situations (allergies, pregnancy, temporary recovery, chronic dietary goals,
 * caffeine sensitivity, vegetarian, custom restrictions) into concise, de-identified actionable
 * constraints for a single-tap `[记住]` pill — never stores raw disease names or writes silently.
 */
internal object WellnessHintExtractor {
    private const val MAX_INPUT_CHARS = 180
    private const val TEMPORARY_TTL_DAYS = 7

    private data class MappingRule(
        val pattern: Regex,
        val severity: WellnessSeverity,
        val constraint: String,
        val defaultTtlDays: Int? = null,
    )

    private val TEMPORARY_CUE = Regex(
        "(?:这周|这两周|最近|这几天|这两天|感冒|发烧|咳嗽|拔牙|拔智齿|术后|上火|胃不舒服|拉肚子|肠胃炎)",
    )
    private val ALLERGY_PATTERN = Regex("""对([^\s，。！？,.!?]{1,10})过敏""")
    private val AVOID_FOOD_PATTERN = Regex(
        """(?:不吃|戒|避开)(海鲜|花生|坚果|香菜|葱姜蒜|猪肉|牛肉|内脏|生食|冰饮|重辣|辛辣|辣|冰)""",
    )
    private val CUSTOM_CONSTRAINT_PATTERN = Regex(
        """(?:我|最近|以后)(?:不能吃|忌口|不喝|少吃|要吃)([^，。！？,.!?]{2,14})""",
    )
    private val HARD_CUSTOM_CUE = Regex("(?:不能吃|忌口|过敏)")
    private val DISEASE_TERM_GUARD = Regex("(?:病历|诊断|处方|用药|服药|胰岛素|剂量)")

    private val RULES = listOf(
        MappingRule(Regex("乳糖不耐|喝牛奶拉肚子"), WellnessSeverity.HARD_AVOID, "避开乳糖/优先植物奶"),
        MappingRule(Regex("麸质过敏|无麸质"), WellnessSeverity.HARD_AVOID, "无麸质"),
        MappingRule(Regex("蚕豆病"), WellnessSeverity.HARD_AVOID, "避开蚕豆及相关制品"),
        MappingRule(Regex("怀孕|孕期|备孕|哺乳期"), WellnessSeverity.HARD_AVOID, "避开酒精、生食与高咖啡因"),
        MappingRule(Regex("痛风|高尿酸|低嘌呤"), WellnessSeverity.HARD_AVOID, "低嘌呤/避开内脏、浓汤与海鲜"),
        MappingRule(Regex("素食|吃素"), WellnessSeverity.HARD_AVOID, "素食/不含肉类"),
        MappingRule(Regex("拔牙|拔智齿|牙痛"), WellnessSeverity.SOFT_PREFER, "温凉软食/避开硬烫辣", TEMPORARY_TTL_DAYS),
        MappingRule(Regex("控糖|高血糖|糖尿病|低\\s*GI|少糖|戒糖", RegexOption.IGNORE_CASE), WellnessSeverity.SOFT_PREFER, "控糖/优先无糖或低GI"),
        MappingRule(Regex("高血压|控盐|低钠|少盐"), WellnessSeverity.SOFT_PREFER, "少油少盐/低钠"),
        MappingRule(Regex("胃不好|胃痛|胃炎|护胃|反酸|胃不舒服"), WellnessSeverity.SOFT_PREFER, "清淡温热/避开重辣与冰饮"),
        MappingRule(Regex("减脂|减肥|控卡|低卡|轻断食"), WellnessSeverity.SOFT_PREFER, "低卡清淡/少油少糖"),
        MappingRule(Regex("增肌|高蛋白|健身"), WellnessSeverity.SOFT_PREFER, "优先高蛋白"),
        MappingRule(Regex("睡不着|失眠|晚.{0,4}咖啡因|不喝咖啡因|低因"), WellnessSeverity.SOFT_PREFER, "避开咖啡因（晚间优先无因）"),
    )

    fun extractProposal(
        userText: String,
        existingActive: List<WellnessConstraint>,
    ): WellnessProposal? {
        val text = userText.trim()
        if (text.length < 3 || text.length > MAX_INPUT_CHARS) return null
        if (Gate1TaintScanner.containsTaint(text) || containsRemoteSecret(text, null)) return null
        if (DISEASE_TERM_GUARD.containsMatchIn(text)) return null

        val isTemp = TEMPORARY_CUE.containsMatchIn(text)
        val rawProposal = ALLERGY_PATTERN.find(text)?.let { match ->
            val allergen = ChatHistoryStore.clean(match.groupValues[1]).trim()
            if (allergen.isNotEmpty() && allergen.length <= 10) {
                WellnessProposal(WellnessSeverity.HARD_AVOID, "避开${allergen}（过敏）", null)
            } else {
                null
            }
        } ?: RULES.firstOrNull { it.pattern.containsMatchIn(text) }?.let { rule ->
            val ttl = rule.defaultTtlDays ?: if (isTemp && rule.severity == WellnessSeverity.SOFT_PREFER) TEMPORARY_TTL_DAYS else null
            WellnessProposal(rule.severity, rule.constraint, ttl)
        } ?: AVOID_FOOD_PATTERN.find(text)?.let { match ->
            val item = match.groupValues[1]
            WellnessProposal(
                severity = if (item in setOf("海鲜", "花生", "坚果", "生食", "猪肉", "牛肉")) {
                    WellnessSeverity.HARD_AVOID
                } else {
                    WellnessSeverity.SOFT_PREFER
                },
                constraintText = "避开$item",
                ttlDays = if (isTemp) TEMPORARY_TTL_DAYS else null,
            )
        } ?: CUSTOM_CONSTRAINT_PATTERN.find(text)?.let { match ->
            val raw = ChatHistoryStore.clean(match.groupValues[1]).trim()
            if (raw.length in 2..14 && !Gate1TaintScanner.containsTaint(raw)) {
                val severity = if (HARD_CUSTOM_CUE.containsMatchIn(match.value)) {
                    WellnessSeverity.HARD_AVOID
                } else {
                    WellnessSeverity.SOFT_PREFER
                }
                val prefix = if (severity == WellnessSeverity.HARD_AVOID) "忌口：" else "偏好少/避："
                WellnessProposal(
                    severity = severity,
                    constraintText = "$prefix$raw".take(UserWellnessProfileStore.MAX_CONSTRAINT_CHARS),
                    ttlDays = if (isTemp) TEMPORARY_TTL_DAYS else null,
                )
            } else {
                null
            }
        } ?: return null

        val normalized = rawProposal.constraintText.trim().lowercase()
        if (existingActive.any { it.constraintText.trim().lowercase() == normalized }) {
            return null
        }
        return rawProposal
    }
}
