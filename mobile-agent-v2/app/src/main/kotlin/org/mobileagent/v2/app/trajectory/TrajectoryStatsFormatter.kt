package org.mobileagent.v2.app.trajectory

/** Pure copy for the settings trajectory card; never includes row content, only counters. */
object TrajectoryStatsFormatter {
    fun format(total: Int, exportable: Int, dropped: Long): String {
        val base = "本地 $total 条 · 可导出 $exportable 条（优质样本与纠偏对）"
        return if (dropped > 0L) "$base · 队列繁忙已跳过 $dropped 条" else base
    }

    const val UNAVAILABLE = "本地轨迹统计暂不可用"
}
