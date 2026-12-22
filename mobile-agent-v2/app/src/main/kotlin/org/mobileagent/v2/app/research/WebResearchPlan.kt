package org.mobileagent.v2.app.research

import java.text.Normalizer
import java.util.Locale

/** Selects the research template and external search terms before any model call. */
internal class WebResearchPlan(val query: String, val productPrice: Boolean) {
    val usesMarsBaseline = !productPrice && isMarsComparison(query)
    val directLinks: List<String> = URL_PATTERN.findAll(query)
        .map { it.value.trimEnd('。', '，', ')', '）', '.', ',') }.distinct().take(MAX_SOURCES).toList()
    val localOnly: Boolean get() = usesMarsBaseline && directLinks.isEmpty() && searchQuery(emptyList()) == null
    val canReuseMarsEvidence: Boolean
        get() = usesMarsBaseline && directLinks.isEmpty() &&
            !NEW_RESEARCH.containsMatchIn(normalize(query)) &&
            (localOnly || PRIOR_RESEARCH.containsMatchIn(normalize(query)))

    fun searchQuery(constraints: List<String>): String? {
        val searchTerms = (listOf(query) + constraints).joinToString(" ")
        if (!usesMarsBaseline) return searchTerms

        val externalScope = MARS_NAME.replace(normalize(searchTerms), " ").trim()
        if (!PEER_COMPARISON.containsMatchIn(externalScope)) return null
        return "Android GUI 智能体 公开评测 $externalScope"
    }

    companion object {
        const val MAX_SOURCES = 5
        private val URL_PATTERN = Regex("""(?i)https?://[^\s<>"'，。]+""")
        private val MARS_NAME = Regex("""(?i)(?<![a-z0-9_])(?:abel|mars)(?:\s*v[12])?(?![a-z0-9_])|马尔斯""")
        private val SELF_REFERENCE = Regex("""(?:你|您)(?:们)?(?:自己|自身|的|在|和|与|跟|比|排|算|属于|表现)|\b(?:you|your|yourself)\b""")
        private val ASSISTANT_EVALUATION = Regex(
            """助手|控机|无障碍|同类|竞品|豆包|智谱|苹果智能|荣耀yoyo|评[测估分]|测评|排名|排第几|什么水平|""" +
                """\b(?:assistants?|agents?|competitors?|rank(?:ed|ing|s)?)\b""",
        )
        private val EVALUATION = Regex(
            """评[测估分]|测评|架构|同类|对比|相比|对标|横评|表现|水平|排行|排名|排在|排第|优势|短板|差距|优劣|得分|成功率|""" +
                """(?:和|与|跟).{1,36}比|\b(?:benchmarks?|evaluation|architecture|compar(?:e|ed|ison)|outperform|rank(?:ed|ing|s)?|vs|versus)\b""",
        )
        private val UNRELATED_MARS = Regex("""火星|地球|行星|天文|轨道|探测器|巧克力|\b(?:nasa|planet|orbit|rover|earth|chocolate|candy)\b""")
        private val PEER_COMPARISON = Regex(
            """同类|同行|竞品|其他(?:助手|方案|智能体)|业内|行业|主流|(?:和|与|跟).{1,36}(?:比|对照)|""" +
                """豆包|智谱|苹果智能|荣耀yoyo|""" +
                """\b(?:similar|peers?|alternatives|competitors|other agents|vs|versus|compared to|against|androidworld|osworld|ui-tars|appagent)\b""",
        )
        private val PRIOR_RESEARCH = Regex(
            """(?:刚才|刚刚|此前|之前|已|我们|上次).{0,8}(?:查|搜|检索|调研|研究)|(?:这些|上述|已有|那份|刚才的).{0,6}(?:资料|来源|证据|结果)|""" +
                """\b(?:prior|previous|earlier|existing) (?:research|sources|findings|results)\b""",
        )
        private val NEW_RESEARCH = Regex(
            """(?:重新|再|继续|联网|上网).{0,4}(?:查|搜|检索|调研)|\b(?:search the web|look up|find new sources)\b""",
        )
        private val STATUS_QUESTION = Regex(
            """(?:网页(?:研究|调研|查询)|后台(?:研究|核价|查价|查资料|检索)|公开资料检索)[^。！？!?，,]{0,20}""" +
                """(?:结果呢|(?:进度|进展)(?:呢|如何|怎么样)|怎么样了|还要多久|为什么(?:失败|被拦截)|""" +
                """(?:出结果|有结果|结果出来|查到|查完|结束|完成|失败|被拦截)了(?:吗|没(?:有)?))[。！？?!\s]*$""",
        )
        private val PRICE_QUERY = Regex(
            """比价|查价|核价|到手(?:差)?价|最低价|报价|售价|价格|多少钱|要花多少|""" +
                """(?:谁|哪(?:里|家|个平台))(?:买)?(?:更|最)?便宜|\b(?:compare (?:the )?prices|(?:lowest|best) price|how much does .+ cost)\b""",
        )
        private val TECHNICAL_RESEARCH = Regex(
            """架构|技术方案|同类方案|智能体|端[侧到]|源码|论文|算法|基准测试|榜单|评测(?:维度|指标|方法)|模型推理|""" +
                """\b(?:architectures?|benchmark(?:s|ing)?|(?:gui|mobile|android) agents?|androidworld|osworld|ui-tars|frameworks?)\b""",
        )

        fun isMarsComparison(query: String): Boolean {
            val text = normalize(query)
            val technical = TECHNICAL_RESEARCH.containsMatchIn(text)
            val referencesMars = MARS_NAME.containsMatchIn(text) ||
                (SELF_REFERENCE.containsMatchIn(text) && (technical || ASSISTANT_EVALUATION.containsMatchIn(text)))
            return referencesMars &&
                EVALUATION.containsMatchIn(text) && !UNRELATED_MARS.containsMatchIn(text) &&
                (!PRICE_QUERY.containsMatchIn(text) || technical)
        }

        fun isTechnicalResearch(query: String): Boolean = TECHNICAL_RESEARCH.containsMatchIn(normalize(query))

        fun isStatusQuestion(query: String): Boolean {
            val text = normalize(query)
            return STATUS_QUESTION.containsMatchIn(text) && !NEW_RESEARCH.containsMatchIn(text)
        }

        fun isProductPriceQuery(query: String): Boolean {
            val text = normalize(query)
            return PRICE_QUERY.containsMatchIn(text) && !TECHNICAL_RESEARCH.containsMatchIn(text)
        }

        private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
    }
}
