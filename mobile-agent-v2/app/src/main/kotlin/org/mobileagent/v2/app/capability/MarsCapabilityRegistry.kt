package org.mobileagent.v2.app.capability

import java.text.Normalizer
import java.util.Collections
import java.util.Locale

/** Built-in capability descriptions and deterministic, local recall. */
object MarsCapabilityRegistry {
    enum class Policy { READ_ONLY, POLICY_GATED, CONFIRM_ONLY }

    data class Capability(
        val id: String,
        val policy: Policy,
        val description: String,
        val aliases: List<String>,
    ) {
        val promptFragment: String get() = "$id [$policy] $description"
    }

    data class Match(
        val capability: Capability,
        val matchedTerm: String,
        val score: Int,
    ) {
        val promptFragment: String get() = capability.promptFragment
    }

    private val separators = Regex("""[^\p{L}\p{N}_]+""")
    private val chineseMetaQuery = Regex(
        "(?:你好|您好|嗨)?(?:abel|mars|马尔斯)?(?:请问|想知道)?(?:你(?:的)?|您(?:的)?)?" +
            "(?:(?:能|可以|会)(?:帮我)?做(?:些)?什么|能帮我什么|有(?:哪些|什么)(?:功能|能力|限制)|" +
            "(?:能力|权限|安全)?边界(?:是)?什么|能力范围是什么|是谁|是什么助手|介绍一下自己)" +
            "(?:吗|呢|呀|啊)?",
    )
    private val englishMetaQuery = Regex(
        "(?:(?:hi|hello) )?(?:abel |mars )?(?:please )?" +
            "(?:what can you do|what (?:features|capabilities) do you have|what are your limits|" +
            "what are your boundaries|who are you|introduce yourself)(?: please)?",
    )

    val capabilities: List<Capability> = Collections.unmodifiableList(
        listOf(
            capability(
                "quant_reconcile", Policy.READ_ONLY, "只读核对量化数据与账目。",
                "量化对账", "交易对账", "对账", "quant reconcile", "quant reconciliation", "reconcile trades",
            ),
            capability(
                "hash_audit", Policy.READ_ONLY, "只读比对文件哈希与完整性。",
                "哈希审计", "哈希校验", "哈希", "文件校验", "校验和", "hash audit", "checksum", "sha256", "sha-256",
            ),
            capability(
                "workstation_terminal", Policy.CONFIRM_ONLY, "Shell 命令须经用户明确确认。",
                "工作站终端", "终端", "命令行", "运行命令", "workstation terminal", "terminal", "shell", "bash", "powershell",
            ),
            capability(
                "security_range", Policy.CONFIRM_ONLY, "经用户确认后，在授权靶场内做防御核查。",
                "安全靶场", "靶场核查", "靶场", "security range", "cyber range",
            ),
            capability(
                "mode1_gui", Policy.POLICY_GATED, "无障碍在线时可控机，敏感动作须确认。",
                "无障碍", "控机", "操作手机", "打开应用", "点外卖", "外卖下单", "device control", "gui automation", "mode1",
            ),
            capability(
                "web_research", Policy.READ_ONLY, "检索公开网页并汇总来源。",
                "网页检索", "网页搜索", "搜索网页", "联网搜索", "上网查", "查资料", "web research", "web search",
            ),
            capability(
                "soul_memory", Policy.POLICY_GATED, "按用户请求记录或清除偏好。",
                "偏好记忆", "记住", "记忆", "忘掉", "偏好", "remember", "forget", "soul memory",
            ),
            capability(
                "abel_host_inspect", Policy.READ_ONLY, "只读查看已配对电脑的状态、系统和已安装工具，不会执行任何命令。",
                "看看电脑状态", "查看电脑状态", "电脑状态", "检查主机环境", "检查宿主机", "检查宿主机工具",
                "宿主机工具", "电脑上装了哪些工具", "电脑装了哪些工具", "查看电脑工具", "主机只读体检",
                "computer status", "host inspect", "abel host inspect",
            ),
            capability(
                "abel_host_task", Policy.CONFIRM_ONLY, "在电脑上执行命令前必须由你确认，不会直接运行。",
                "远程执行", "远程执行命令", "在电脑上执行", "电脑上执行命令", "电脑上运行脚本",
                "远程运行脚本", "宿主机执行", "给电脑派任务", "电脑任务", "远程脚本任务",
                "在电脑上运行", "电脑上运行", "在电脑运行", "在电脑上跑", "电脑上跑",
                "主机上运行", "远程运行", "在电脑执行", "宿主机运行",
                "host task", "run on computer",
            ),
        ),
    )

    private data class Term(val source: String, val normalized: String, val pattern: Regex, val isId: Boolean)

    private val termsByCapability = capabilities.associateWith { capability ->
        listOf(term(capability.id, isId = true)) + capability.aliases.map { term(it, isId = false) }
    }

    /** Exact names rank first. Within a rank, longer phrases take precedence. */
    fun recall(query: String, topK: Int = 3): List<Match> {
        if (topK <= 0) return emptyList()
        val normalized = normalize(query)
        if (normalized.isEmpty()) return emptyList()

        return capabilities.mapNotNull { capability ->
            termsByCapability.getValue(capability)
                .filter { it.pattern.containsMatchIn(normalized) }
                .map { term ->
                    val priority = when {
                        term.isId && term.normalized == normalized -> 300
                        term.isId -> 200
                        term.normalized == normalized -> 100
                        else -> 0
                    }
                    Match(capability, term.source, priority + term.normalized.length)
                }
                .maxByOrNull(Match::score)
        }.sortedByDescending(Match::score).take(topK)
    }

    fun isSelfKnowledgeQuery(query: String): Boolean {
        val normalized = normalize(query)
        return chineseMetaQuery.matches(normalized.replace(" ", "")) || englishMetaQuery.matches(normalized)
    }

    fun buildIdentityAnchor(accessibilityConnected: Boolean): String {
        val control = if (accessibilityConnected) "无障碍在线，可控机" else "无障碍离线，控机不可用"
        return "我是 Abel 设备助手。$control。" +
            "可查网页、记偏好。量化对账和哈希审计只读。" +
            "支付、Shell 和安全靶场须人工确认，靶场限防御核查。"
    }

    private fun capability(id: String, policy: Policy, description: String, vararg aliases: String): Capability =
        Capability(id, policy, description, Collections.unmodifiableList(aliases.toList()))

    private fun term(source: String, isId: Boolean): Term {
        val normalized = normalize(source)
        val left = if (normalized.first().isAsciiWordChar()) "(?<![a-z0-9_])" else ""
        val right = if (normalized.last().isAsciiWordChar()) "(?![a-z0-9_])" else ""
        return Term(source, normalized, Regex(left + Regex.escape(normalized) + right), isId)
    }

    private fun Char.isAsciiWordChar(): Boolean = this in 'a'..'z' || this in '0'..'9' || this == '_'

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
        .lowercase(Locale.ROOT)
        .replace(separators, " ")
        .trim()
}
