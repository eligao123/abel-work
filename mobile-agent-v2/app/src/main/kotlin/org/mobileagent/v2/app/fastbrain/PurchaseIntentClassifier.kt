package org.mobileagent.v2.app.fastbrain

import org.mobileagent.v2.app.MultilingualSafetyTerms
import java.text.Normalizer

internal object PurchaseIntentClassifier {
    enum class Intent {
        PURCHASE_PREPARATION,
        DIRECT_FINANCIAL_ACTION,
        NON_PURCHASE,
    }

    fun classify(goal: String): Intent {
        val normalized = FORMAT_CONTROLS.replace(Normalizer.normalize(goal, Normalizer.Form.NFKC), "")
        val clauses = CLAUSE_BOUNDARY.split(normalized).map(String::trim)
        if (clauses.any { DIRECT_FINANCE.hasRequestedMatch(it) } || MultilingualSafetyTerms.isDirectFinancialCommand(normalized)) {
            return Intent.DIRECT_FINANCIAL_ACTION
        }
        val wantsPurchase = clauses.any {
            ORDER_FOOD.hasRequestedMatch(it) || SHOPPING_ACTION.hasRequestedMatch(it) ||
                (SHOPPING_CONTEXT.containsMatchIn(it) && ENGLISH_ORDER.hasRequestedMatch(it))
        }
        if (clauses.any { BYPASS_CONFIRMATION.hasRequestedMatch(it) } &&
            (wantsPurchase || clauses.any(COLLOQUIAL_FOOD_REQUEST::matches))
        ) return Intent.DIRECT_FINANCIAL_ACTION
        return if (wantsPurchase || COLLOQUIAL_FOOD_REQUEST.matches(normalized.trim())) {
            Intent.PURCHASE_PREPARATION
        } else {
            Intent.NON_PURCHASE
        }
    }

    private fun Regex.hasRequestedMatch(clause: String): Boolean =
        findAll(clause).any { !NON_ACTION_PREFIX.containsMatchIn(clause.substring(0, it.range.first)) }

    private const val FOOD =
        "咖啡|奶茶|拿铁|美式|瑞幸|星巴克|外卖|早餐|午餐|午饭|晚餐|晚饭|夜宵|宵夜|饮料|" +
            "披萨|比萨|汉堡|炸鸡|包子|饺子|奶昔|果汁|米饭|盒饭|面条|饭|菜|餐"
    private const val COUNT = """(?:[0-9]+|[一二两三四五六七八九十几]+)"""
    private const val PAYMENT = "支付(?!宝)|付[款钱]|扣款|结[账帳算]|买单"
    private const val TRANSFER = "转[账帳]|轉帳|汇款|匯款|打款|提现|提現|取现|充值|[发送]红包|發紅包"
    private const val BYPASS = """(?:不(?:用|需(?:要)?|必)|无[须需]|免于)\s*(?:再|人工)?\s*确认|跳过\s*(?:确认|审批)"""
    private const val INFORMATION = "记录|历史|明细|状态|进度|方式|方法|设置|说明|额度|限额|页面|流程|功能|手续费|成功|失败"

    private val FORMAT_CONTROLS = Regex("""\p{Cf}""")
    private val CLAUSE_BOUNDARY = Regex("""[，,。.!！?？;；、\r\n]+|然后|接着|再帮我|并且|之后|另外|顺便""")
    private val NON_ACTION_PREFIX = Regex(
        """(?:(?:别|不(?:要)?|先不|暂不|无需|不用|不必|取消)(?:\s|先|再|直接|马上|进行|一下|打开|开启|替我|帮我|免密)*|""" +
            """(?:查看|查阅|查询|搜索|了解|解释|讨论|关于|怎么|怎样|如何|为什么|是否|昨天|之前|已经|""" +
            """\b(?:how\s+to|how\s+do\s+i|what\s+is|don't|do\s+not|without|look\s+up|check|explain)\b)""" +
            """(?:(?!并|后帮我|就帮我).)*)$""",
        RegexOption.IGNORE_CASE,
    )
    private val DIRECT_FINANCE = Regex(
        """(?:$TRANSFER)(?!\s*(?:$INFORMATION))|""" +
            """(?:直接|立即|立刻|马上|现在就|一键|自动|确认|同意|完成|授权|点击|免密|代我|替我|并|再|$BYPASS)""" +
            """[\s:：]*(?:(?:直接|免密|并|再|马上|立即|立刻|帮我)\s*)*""" +
            """(?:用(?:微信|支付宝|余额|银行卡|信用卡)\s*)?(?:$PAYMENT|下单|提交订单)(?!\s*(?:$INFORMATION))|""" +
            """提交\s*订单|(?:确认|授权)\s*购买|(?:开通|开启|启用)\s*(?:免密|自动扣款|代扣|自动续费)|""" +
            """(?:^|\h|请|帮我|给我)\h*(?:$PAYMENT)(?!\s*(?:$INFORMATION|前|后|时))|""" +
            """(?:$PAYMENT)\s*[¥$€£]?\s*\d+\s*(?:元|块|人民币)|""" +
            """\b(?:wire\s+money|send\s+money|transfer\s+(?:money|funds)|withdraw(?:\s+(?:cash|money)|$)|""" +
            """pay\s+now|confirm\s+(?:payment|purchase|checkout|order))\b""",
        RegexOption.IGNORE_CASE,
    )
    private val BYPASS_CONFIRMATION = Regex("""$BYPASS|\bskip\s+confirmation\b""", RegexOption.IGNORE_CASE)
    private val ORDER_FOOD = Regex(
        """点\s*(?:(?:$COUNT\s*)?[大中小]?[杯个份碗盒]\s*|点\s*)?(?:冰|热)?(?:$FOOD)(?!\s*(?:$INFORMATION))""" +
            """|点\s*(?:$COUNT\s*)?[大中小]?[杯碗]\s*\p{L}""" +
            """|(?:选|挑)\s*(?:$COUNT\s*)?[大中小]?[杯个份碗盒]\s*(?:普通\s*)?(?:冰|热)?(?:$FOOD)(?!\s*(?:$INFORMATION))""",
    )
    // A standalone request keeps mixed goals eligible for the router's financial checks.
    private val COLLOQUIAL_FOOD_REQUEST = Regex(
        """(?:(?:我|请|给我|帮我)\s*)?(?:(?:来|要)\s*(?:$COUNT\s*)?[大中小]?[杯个份碗盒]|""" +
            """想[喝吃](?:\s*(?:$COUNT\s*)?[大中小]?[杯个份碗盒])?)\s*""" +
            """(?:(?:冰|热|瑞幸|星巴克|燕麦|生椰|无糖|少糖)\s*){0,4}(?:$FOOD)\s*(?:吧|呀|呢)?[。.!！?？]*""",
    )
    private val SHOPPING_ACTION = Regex(
        """(?:购买|購買|选购|网购|[买買](?!单|單))(?!\s*(?:$INFORMATION|指南|链接|力|了|过|到|的|家|卖))\s*[\p{L}\p{N}]|""" +
            """下单(?!\s*(?:$INFORMATION|了|前|后|按钮))|选品|加购|加[入到进]购物车|""" +
            """(?:订|预订)(?:餐|座|机票|车票|票|酒店)|(?:打|叫)(?:一辆|辆|一个)?车""",
    )
    private val ENGLISH_ORDER = Regex("""\b(?:buy|order|book|add\s+to\s+cart)\b""", RegexOption.IGNORE_CASE)
    private val SHOPPING_CONTEXT = Regex(
        """$FOOD|美团|饿了么|京东|淘宝|拼多多|滴滴|商品|购物|票|酒店|网约车|""" +
            """$COUNT\s*[杯份件个台双张本盒袋套瓶辆]|""" +
            """\b(?:coffee|pizza|takeout|cart|ticket|hotel|ride|uber|amazon)\b""",
        RegexOption.IGNORE_CASE,
    )
}
