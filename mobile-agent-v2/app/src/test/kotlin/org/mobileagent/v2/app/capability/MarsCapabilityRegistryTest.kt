package org.mobileagent.v2.app.capability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mobileagent.v2.app.capability.MarsCapabilityRegistry.Policy

class MarsCapabilityRegistryTest {
    private val registry = MarsCapabilityRegistry

    @Test
    fun builtInsDeclareTheirPolicies() {
        assertEquals(
            mapOf(
                "quant_reconcile" to Policy.READ_ONLY,
                "hash_audit" to Policy.READ_ONLY,
                "workstation_terminal" to Policy.CONFIRM_ONLY,
                "security_range" to Policy.CONFIRM_ONLY,
                "mode1_gui" to Policy.POLICY_GATED,
                "web_research" to Policy.READ_ONLY,
                "soul_memory" to Policy.POLICY_GATED,
                "abel_host_inspect" to Policy.READ_ONLY,
                "abel_host_task" to Policy.CONFIRM_ONLY,
            ),
            registry.capabilities.associate { it.id to it.policy },
        )
    }

    @Test
    fun capability_registry_routes_abel_readonly_and_enforces_confirm_only() {
        val inspectQueries = listOf(
            "看看电脑状态", "检查主机环境", "检查宿主机工具", "电脑上装了哪些工具",
        )
        for (query in inspectQueries) {
            val match = registry.recall(query).first()
            assertEquals("abel_host_inspect", match.capability.id, query)
            assertEquals(Policy.READ_ONLY, match.capability.policy, query)
            assertTrue(match.promptFragment.contains("[READ_ONLY]"), query)
        }
        val taskQueries = listOf("远程执行命令", "在电脑上执行命令", "电脑上运行脚本")
        for (query in taskQueries) {
            val match = registry.recall(query).first()
            assertEquals("abel_host_task", match.capability.id, query)
            assertEquals(Policy.CONFIRM_ONLY, match.capability.policy, query)
            assertTrue(match.promptFragment.contains("[CONFIRM_ONLY]"), query)
        }
        assertEquals(Policy.CONFIRM_ONLY, registry.capabilities.first { it.id == "abel_host_task" }.policy)
        assertTrue(MarsCapabilityCard.isAbelCapabilityId("abel_host_inspect"))
        assertTrue(MarsCapabilityCard.isAbelCapabilityId("abel_host_task"))
        assertEquals(null, MarsCapabilityCard.fromId("abel_host_task"))
    }

    @Test
    fun computerExecutionAliasesAnchorHostTaskAndDoNotCaptureLocalIntents() {
        for (query in listOf("帮我在电脑上运行 echo hello", "在电脑上跑一下测试")) {
            val matches = registry.recall(query)
            assertTrue(matches.isNotEmpty(), query)
            val match = matches.first()
            assertEquals("abel_host_task", match.capability.id, query)
            assertEquals(Policy.CONFIRM_ONLY, match.capability.policy, query)
        }
        assertTrue(registry.recall("帮我运行一下闹钟").none { it.capability.id == "abel_host_task" })
    }

    @Test
    fun confirmationOnlyHintsDescribeTheActualBoundary() {
        val terminal = registry.recall("用工作站终端运行命令").single().promptFragment
        val range = registry.recall("在安全靶场核查").single().promptFragment

        assertTrue(terminal.contains("[CONFIRM_ONLY]"))
        assertTrue(terminal.contains("Shell 命令须经用户明确确认"))
        assertTrue(range.contains("[CONFIRM_ONLY]"))
        assertTrue(range.contains("授权靶场"))
        assertTrue(range.contains("防御核查"))
    }

    @Test
    fun explicitIdsRankFirstAndTopKLimitsUniqueMatches() {
        val query = "使用 HASH_AUDIT 校验和，记住偏好，然后网页检索"
        val matches = registry.recall(query, topK = 2)

        assertEquals(listOf("hash_audit", "web_research"), matches.map { it.capability.id })
        assertEquals("hash_audit", matches.first().matchedTerm)
        assertTrue(matches.first().score > matches.last().score)
        assertEquals(3, registry.recall(query, topK = 20).size)
        assertTrue(registry.recall(query, topK = 0).isEmpty())
        assertTrue(registry.recall(query, topK = -1).isEmpty())
    }

    @Test
    fun chineseEnglishAndFullWidthAliasesRecallLocally() {
        val cases = mapOf(
            "请做交易对账" to "quant_reconcile",
            "比对 ＳＨＡ－２５６" to "hash_audit",
            "用shell检查" to "workstation_terminal",
            "authorized CYBER RANGE" to "security_range",
            "帮我点外卖" to "mode1_gui",
            "could you WEB-search?" to "web_research",
            "please remember this" to "soul_memory",
        )

        for ((query, id) in cases) {
            assertEquals(id, registry.recall(query).single().capability.id, query)
        }
    }

    @Test
    fun greetingsAndEmbeddedEnglishSubstringsRecallNothing() {
        for (query in listOf("Hi", "你好", "你好！", "Hello Mars", "谢谢", "   ", "🌞", "seashell terminally", "checksummer")) {
            assertTrue(registry.recall(query).isEmpty(), query)
        }
    }

    @Test
    fun tiedMatchesHaveStableOrderAndCompactHints() {
        val matches = registry.recall("对账并记住")

        assertEquals(listOf("quant_reconcile", "soul_memory"), matches.map { it.capability.id })
        assertEquals(matches.first().score, matches.last().score)
        assertTrue(matches.all { it.promptFragment.length <= 70 && '\n' !in it.promptFragment })
    }

    @Test
    fun recognizesStandaloneIdentityAndCapabilityQuestions() {
        val queries = listOf(
            "你能做什么", "边界是什么", "有什么功能", "你好 Mars，请问你的能力边界是什么？",
            "请问您可以帮我做些什么呢", "你是谁？", "Hello, Mars, what can you do?", "What are your limits?",
        )
        for (query in queries) assertTrue(registry.isSelfKnowledgeQuery(query), query)
    }

    @Test
    fun normalCommandsAndQuotedQuestionsStayOutsideSelfKnowledge() {
        val queries = listOf(
            "Hi", "你好", "你能做什么菜", "把‘你能做什么’发给小李", "你能帮我搜索网页吗",
            "查一下 Mars 的边界是什么", "What can you do to solve this?",
        )
        for (query in queries) assertFalse(registry.isSelfKnowledgeQuery(query), query)
    }

    @Test
    fun identityAnchorUsesCurrentAccessibilityStateAndKeepsLimits() {
        val online = registry.buildIdentityAnchor(accessibilityConnected = true)
        val offline = registry.buildIdentityAnchor(accessibilityConnected = false)

        assertTrue(online.contains("无障碍在线，可控机"))
        assertTrue(offline.contains("无障碍离线，控机不可用"))
        assertFalse(offline.contains("无障碍在线"))
        for (anchor in listOf(online, offline)) {
            assertTrue(anchor.length <= 90)
            assertTrue(anchor.contains("Abel"))
            assertTrue(anchor.contains("量化对账和哈希审计只读"))
            assertTrue(anchor.contains("支付、Shell 和安全靶场须人工确认"))
        }
    }
}
