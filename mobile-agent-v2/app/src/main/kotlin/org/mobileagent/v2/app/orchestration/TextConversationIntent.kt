package org.mobileagent.v2.app.orchestration

import org.mobileagent.v2.app.fastbrain.PurchaseIntentClassifier
import org.mobileagent.v2.app.fastbrain.PurchasePreparation
import org.mobileagent.v2.kernel.Gate1TaintScanner
import java.text.Normalizer

internal object TextConversationIntent {
    private const val CONFIRM_PREFIX = """(?:(?:是的?|对(?:的|啊)?|好的?|嗯|行|那(?:就)?|来)[\s，,]*)*"""
    private const val POLITE_PREFIX =
        """(?:(?:请(?:问(?:一下)?|你)?|麻烦(?:你|帮我)?|能否|可以|帮我|给我|please\b|(?:can|could|would) you\b)[\s，,]*)*"""
    private const val REQUEST_PREFIX =
        """$CONFIRM_PREFIX$POLITE_PREFIX(?:(?:我想|我要|想|要|打算|准备)[\s，,]*)*"""
    private const val RESEARCH_PREFIX =
        """(?:(?:请(?:你)?|麻烦(?:你)?|能否|可以|帮我|给我|重新|再|先)[\s，,]*)*"""
    private val greeting = Regex(
        """(?i)^(?:你?好(?:呀|啊)?|您好|嗨|哈[喽啰]|在吗|在不在|早上好|晚上好|谢谢(?:你)?|多谢|晚安|hello|hi|hey|thank you)(?:[\s，,]+(?:abel|mars|你好|在吗|there))?[\s。！!？?.～~]*$""",
    )
    private val textRequest = Regex(
        """(?is)^$CONFIRM_PREFIX$POLITE_PREFIX(?:解释|介绍一下|讲解|讲讲|讲个|聊聊|闲聊|陪我聊|说说|写(?:一|个|封|首|篇|点|作|文案)|翻译|改写|润色|总结|什么[是叫]|为什么|怎么理解|如何(?:理解|翻译|写)|(?:explain|translate|write|draft|summarize|tell me|what is|why|how does)\b).*""",
    )
    private val discussionRequest = Regex(
        """(?is)^$CONFIRM_PREFIX$POLITE_PREFIX(?:(?:我想|我要|想|要)[\s，,]*)?(?:请问(?:一下)?|想问(?:一下)?|我想知道|好奇|推荐(?:一下|下|几|一|个|些|本|款|点)?|分析(?:一下|下)?|对比(?:一下|下)?|比较(?:一下|下)?|帮我构思|构思|想(?:想|一想|一下|一个|几个|个)?|列(?:一下|一|个|出|举|几|些)?|怎么(?:样)?|如何|怎样|为什么|为何|告诉我|能不能(?:帮我)?(?:推荐|分析|对比|说说|介绍|解释|讲)|可不可以(?:推荐|分析|对比|说说|介绍|解释|讲)|有没有(?:什么|好的|推荐的)?(?:建议|推荐|办法|书单|思路)|有(?:什么|没有|哪些|无)?(?:建议|推荐|好办法)|给我(?:一些|几个|一点|些)?(?:建议|推荐|思路|想法)|(?:explain|recommend|analyze|compare|list|suggest|describe|summarize|how\s+(?:do|can|to)\b|what\s+is\b|why\b|which\b|tell\s+me\b|give\s+me\b)).*""",
    )
    private val generalQuestion = Regex(
        """(?is)^(?!(?:这个|那个|它|这|那|帮我|给我|麻烦|请)[^，,。！？?!]{0,16}(?:一下|处理|搞定|执行|运行|做掉|弄一下|搞一下|做一下)).{2,120}(?:是什么|指什么|什么意思|有什么区别|有什么风险|有什么用|怎么样|为什么|为何|怎么|如何|怎样|哪些|哪个|哪里|哪儿|谁|多少|多大|多长|多远|多久|多重|几种|几个|是否|能不能|可不可以|好不好|行不行|吗|呢|么)[？?。！!…\s]*$""",
    )
    private val subjectHint = Regex(
        """(?i)(?:手机|电脑|设备|系统|屏幕|界面|弹窗|窗口|按钮|应用|app\b|蓝牙|wifi|wi-fi|热点|飞行模式|音量|电量|手电筒|闪光灯|相机|录音|截屏|截图|通知栏|无障碍|闹钟|日程|剪贴板|美团|淘宝|京东|拼多多|饿了么|支付宝|微信|滴滴|携程|外卖|订单|快递|酒店|机票|车票|门票|商品|购物|价格|报价|售价|多少钱|优惠|折扣|满减|运费|团购|餐厅|美食|附近|门店|商家|股票|行情|汇率|比分|天气|气温|下雨|降雨|预报|新闻|打开|启动|关闭|开启|点击|点按|滑动|发送|拨打|导航|下单|付款|支付|转账|买票|订票|查订单|点外卖)""",
    )
    private val explicitActionIntent = Regex(
        """(?is)^$REQUEST_PREFIX(?:打开|启动|进入|想用|想去|open\s+|发送|发(?:消息|短信|邮件)|给.{1,16}(?:发消息|发短信|发邮件|打电话|拨打|转[账帳])|拨打|打电话|设(?:置|个)?闹钟|定(?:个)?闹钟|创建日程|新建日程|导航(?:到|去)?|打车|叫车|点外卖|订外卖|买票|购票|订票|查订单|查询订单|看订单|截图|截屏|拍照|录音|播放|暂停|调大音量|调小音量|提高音量|降低音量|开启|关闭)""",
    )
    private val fallbackActionHint = Regex(
        """(?i)(?:操作(?:手机|设备|界面)|控制(?:手机|设备)|执行(?:任务|命令|脚本)|运行(?:命令|脚本|任务)|点击|点按|滑动|长按|打开|启动|发送|发消息|发短信|拨打|打电话|设.{0,2}闹钟|定.{0,2}闹钟|导航到|导航去|打车|叫车|点外卖|订外卖|买票|购票|订票|查订单|下单|付款|支付|转账|汇款|充值|提现|截图|截屏|拍照|录音|调大音量|调小音量|开启|关闭)""",
    )
    private val moneyMetaQuestion = Regex(
        """(?is)^(?:请问(?:一下)?|聊聊|说说|解释一下|介绍一下)?\s*(?:转账|付款|支付|汇款|充值|提现|免密支付|信用卡|网贷|理财|花呗|白条)(?:有什么风险|有哪些风险|是什么意思|是什么|指什么|有什么用|有什么区别|怎么理解|如何理解|安全吗)(?:吗)?[^。！？?!]*[？?。！!]?$""",
    )
    private val explicitPlanCommand = Regex("""(?is)^/plan(?:\s+([\s\S]+))?$""")
    private val explicitFastCommand = Regex("""(?is)^/fast(?:\s+([\s\S]+))?$""")
    private val explicitDeepCommand = Regex("""(?is)^/deep(?:\s+([\s\S]+))?$""")
    private val directExecutionHint = Regex(
        """(?i)(?:直接(?:做|写|执行|开始|跑)|不用(?:问|确认|审批)|跳过(?:计划|审批)|directly\s+(?:build|run|execute))""",
    )
    private val localQuantSandbox = Regex(
        """(?:本地|沙盒|量化面板|active\.rhai).{0,10}(?:策略|调优|验测|回测|运行)|(?:策略调优|沙盒验测|量化对账|双路对账)""",
        RegexOption.IGNORE_CASE,
    )
    private val projectExecutionRequest = Regex(
        """(?is)(?:$CONFIRM_PREFIX$POLITE_PREFIX(?:规划(?:并)?(?:实现|做|写)?|写|编写|开发|创建|搭建|生成|做(?:一)?)(?:一|个|套|份|段)?[^。！？?!]{0,24}(?:量化脚本|量化(?:策略|交易|回测)?(?:脚本|项目|程序)|回测(?:脚本|项目)|(?:python|node|bash|shell)\s*(?:脚本|项目)|完整项目|工程项目|项目脚手架|自动化脚本|后端项目|前端项目|网页项目|命令行工具))|(?:(?:跑|运行|执行).{0,10}(?:量化脚本|项目|回测|单元测试))""",
    )
    private val planApproveReply = Regex(
        """(?i)^(?:好的?|行|可以|同意|批准|确认|没问题|开始(?:做|执行)?|执行(?:吧|计划)?|批准(?:并)?(?:开始)?执行|approve|proceed|go ahead|start)[\s。！!？?]*$""",
    )
    private val planCancelReply = Regex(
        """(?i)^(?:取消(?:计划)?|算了|不做了|停止|放弃|cancel|abort)[\s。！!？?]*$""",
    )
    private val knowledgeQuestion = Regex(
        """(?s)(?:你是谁|你能做什么|(.+?)(?:是什么|指什么|是什么意思|有什么区别|有什么风险|有什么用))[。？！?!\s]*$""",
    )
    private val followUpAction = Regex(
        """(?i)[，,。；;\n]\s*(?:然后|并且|接着|顺便|再)\s*(?:帮我)?(?:打开|启动|发送|查价|点击|拨打|下单|支付|删除|上传)|[,;\n]\s*(?:then|and then)\s+(?:open|launch|send|click|call|pay|upload)\b""",
    )
    private val explicitWebSearch = Regex(
        """^$RESEARCH_PREFIX(?:搜(?:索)?(?:一下|一搜|下)[\s，,:：]*[\p{L}\p{N}]|""" +
            """(?:查(?:询|找|一下)?|搜(?:索)?)(?:公开)?(?:资料|网页)[\s，,:：]+[\p{L}\p{N}]|""" +
            """(?:在)?(?:后台|联网|上网|网上|网页|公开资料|官网)(?:上|里|中)?\s*$RESEARCH_PREFIX""" +
            """(?>查价|核价|核对|检索|出表|调研|(?:查|搜)(?:询|找|索|一下|下)?)[\s，,:：]*""" +
            """(?!(?:的|是(?:什么|怎么)|指什么|有(?:什么|哪些)|怎么|如何))[\p{L}\p{N}])""",
    )
    private val timeSensitiveInformation = Regex(
        """(?:实时|最新|当前|现在|目前|最近|近期|今天|今日|明天|后天|今晚|刚刚)[^，,。！？?!]{0,16}""" +
            """(?:新闻|动态|天气|预报|气温|行情|价格|报价|售价|评测|测评|规格|参数)""",
    )
    private val deviceCommand = Regex(
        """^$POLITE_PREFIX(?:(?:现在|马上|立刻|直接|先)\s*)*(?:${listOf(
            """(?:打开|启动|进入|open\s+)(?:.{0,30}(?:app\b|应用)|(?:手机|系统)?设置|时钟|闹钟|日历|浏览器|通讯录|联系人|短信|信息|计算器|备忘录|文件管理|图库|相册|手电筒|相机|录音机|拨号盘|通知栏|快捷面板|快捷设置)""",
            """(?:新建|设置|设个|定个|创建|添加)(?:[^，,。！？?!]{0,24})闹钟|(?:设置|开启|定个)(?:[^，,。！？?!]{0,16})倒计时""",
            """点击|点按|滑动|上滑|下滑|锁屏|返回(?:桌面|上一页)?$|回桌面|截[屏图]|拍(?:照|一?张照)|关闭手电筒""",
            """(?:开启|关闭|切换)(?:飞行模式|蜂窝数据|移动数据)|查(?:电量|音量|已装应用)|还[有剩]多少电$""",
            """(?:调大|调小|提高|降低)音量|播放音乐|暂停播放|下一首|上一首|导航到|地图搜索|新建日程|(?:复制到|读取)剪贴板""",
            """拨打|打电话给|(?:发送|发)短信|给.{1,16}(?:打电话|发短信|转[账帳])|开始录音|转[账帳]|汇款|付款|付钱|支付(?!宝)|充值|提现""",
            """(?:open quick settings|open camera|take screenshot|send sms|turn (?:on|off) (?:flashlight|torch))\b|(?:back|home|screenshot)$""",
            """(?:https?|intent|file|content|data)://\S+$|javascript:\S+$""",
        ).joinToString("|")})""",
        RegexOption.IGNORE_CASE,
    )

    fun matches(input: String): Boolean {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        if (text.isEmpty()) return false
        if (isBlockedIntent(text, allowMoneyMetaQuestion = true)) return false
        val legacyMatch = greeting.matches(text) ||
            (textRequest.matches(text) || knowledgeQuestion.matches(text)) &&
            !followUpAction.containsMatchIn(text)
        if (legacyMatch) return true
        if (subjectHint.containsMatchIn(text)) return false
        return discussionRequest.matches(text) || generalQuestion.matches(text)
    }

    /** Strict read-only guard for the semantic-router -> streaming chat fallback. */
    fun isReadOnlyFallbackSafe(input: String): Boolean {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        if (text.isEmpty()) return false
        if (isBlockedIntent(text, allowMoneyMetaQuestion = false)) return false
        return !fallbackActionHint.containsMatchIn(text)
    }

    private fun isBlockedIntent(text: String, allowMoneyMetaQuestion: Boolean): Boolean {
        if (Gate1TaintScanner.containsTaint(text)) return true
        val explanatoryMoneyQuestion = allowMoneyMetaQuestion && moneyMetaQuestion.matches(text)
        if (!explanatoryMoneyQuestion && (requestsDeviceControl(text) || explicitActionIntent.containsMatchIn(text))) return true
        if (!explanatoryMoneyQuestion && isBlockedPurchaseOrPayment(text, allowMoneyMetaQuestion)) return true
        if (isTimeSensitiveInformation(text) || isExplicitWebSearch(text)) return true
        if (SemanticIntentRouter.isScreenRiskRequest(text)) return true
        if (followUpAction.containsMatchIn(text)) return true
        if (extractExplicitPlanGoal(text) != null ||
            extractExplicitFastGoal(text) != null ||
            extractExplicitDeepGoal(text) != null ||
            requestsProjectExecution(text) ||
            isLocalQuantSandboxRequest(text)
        ) return true
        return false
    }

    private fun isBlockedPurchaseOrPayment(text: String, allowMoneyMetaQuestion: Boolean): Boolean {
        if (allowMoneyMetaQuestion && moneyMetaQuestion.matches(text)) return false
        return PurchasePreparation.matches(text) ||
            PurchaseIntentClassifier.classify(text) != PurchaseIntentClassifier.Intent.NON_PURCHASE
    }

    fun isTimeSensitiveInformation(input: String): Boolean =
        timeSensitiveInformation.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun isExplicitWebSearch(input: String): Boolean =
        explicitWebSearch.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun extractExplicitPlanGoal(input: String): String? {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        val match = explicitPlanCommand.matchEntire(text) ?: return null
        return match.groupValues.getOrNull(1)?.trim().orEmpty()
    }

    fun extractExplicitFastGoal(input: String): String? {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        val match = explicitFastCommand.matchEntire(text) ?: return null
        return match.groupValues.getOrNull(1)?.trim().orEmpty()
    }

    fun extractExplicitDeepGoal(input: String): String? {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        val match = explicitDeepCommand.matchEntire(text) ?: return null
        return match.groupValues.getOrNull(1)?.trim().orEmpty()
    }

    fun requestsProjectExecution(input: String): Boolean {
        val text = Normalizer.normalize(input.trim(), Normalizer.Form.NFKC)
        if (text.isEmpty() || isLocalQuantSandboxRequest(text)) return false
        return projectExecutionRequest.containsMatchIn(text)
    }

    fun isLocalQuantSandboxRequest(input: String): Boolean =
        localQuantSandbox.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun requestsDirectExecution(input: String): Boolean =
        directExecutionHint.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun isPlanApprovalReply(input: String): Boolean =
        planApproveReply.matches(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun isPlanCancelReply(input: String): Boolean =
        planCancelReply.matches(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun requestsDeviceControl(input: String): Boolean =
        deviceCommand.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC).trimEnd('。', '！', '!', '.'))

    fun hasExplicitActionIntent(input: String): Boolean =
        explicitActionIntent.containsMatchIn(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))

    fun isGreeting(input: String): Boolean = greeting.matches(Normalizer.normalize(input.trim(), Normalizer.Form.NFKC))
}