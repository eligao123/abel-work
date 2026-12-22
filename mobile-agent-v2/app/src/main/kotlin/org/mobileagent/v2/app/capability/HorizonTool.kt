package org.mobileagent.v2.app.capability

/** Navigation IDs only. Opening a tool never grants an execution permission. */
internal enum class HorizonTool(val group: String, val title: String, val detail: String) {
    SCREEN("阅读与创作", "读懂当前页面", "回到目标页面，点按分析"),
    LIBRARY("阅读与创作", "知识库", "导入和管理本地资料"),
    REPORT("阅读与创作", "深度研报", "分头查资料，汇总成一份报告"),
    SAFETY("日常生活", "防诈体检", "看看这页靠不靠谱"),
    PRICES("日常生活", "商品比价", "比较不同平台的价格"),
    NOTES("日常生活", "会议纪要", "随身录音与转写"),
    REMOTE("工作空间", "远端工作站", "用对话查询工作区的改动"),
    FILES("工作空间", "我的文件", "浏览工作区"),
    TEACH("工作空间", "示教技能", "查看或录制手机操作"),
    SEARCH("更多操作", "联网搜索", "从公开资料中查找答案"),
    PLAN("更多操作", "先出计划", "拆解目标和步骤"),
    SHORTCUTS("更多操作", "快捷指令", "周报、行情、偏好与其他操作"),
    SETTINGS("更多操作", "设置", "模型、语音、外观和权限"),
    AUDIT("开发者工具", "审计回放", "查看本地操作记录"),
    QUANT("开发者工具", "量化对账", "查看对账面板"),
    WORKSTATION("开发者工具", "终端工作站", "打开本地终端面板"),
    SANDBOX("开发者工具", "本地安全靶场", "打开本地面板");

    fun permitted(elder: Boolean, prices: Boolean, developer: Boolean): Boolean = !elder && when (this) {
        PRICES -> prices
        AUDIT, QUANT, WORKSTATION, SANDBOX -> developer
        else -> true
    }

    companion object {
        val favorites = listOf(SCREEN, REPORT, REMOTE)
        // Only an explicit user navigation request, never a model completion or an embedded phrase.
        fun navigation(input: String): HorizonTool? {
            val line = input.trim().removeSuffix("。")
            if (!line.startsWith("打开")) return null
            return entries.firstOrNull { it.title == line.drop(2).trim() }
        }

        fun modelGuide(elder: Boolean, prices: Boolean, developer: Boolean): String {
            if (elder) return ""
            val titles = available("", elder, prices, developer).joinToString("、") { it.title }
            return "手机可导航入口有 $titles。需要用户操作界面时，可提示用户在文字输入框发送「打开」加入口全名，例如「打开知识库」。" +
                "入口只供用户导航，不是工具授权。没有执行回执时不得声称已打开或执行。"
        }

        fun available(query: String, elder: Boolean, prices: Boolean, developer: Boolean): List<HorizonTool> {
            if (elder) return emptyList() // Care has its own home, actions and confirmation policy.
            val key = query.trim().take(80)
            return entries.filter { it.permitted(elder, prices, developer) &&
                listOf(it.title, it.group, it.detail).any { text -> text.contains(key, ignoreCase = true) } }
        }
    }
}
