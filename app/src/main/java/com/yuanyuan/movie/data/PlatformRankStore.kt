package com.yuanyuan.movie.data

/**
 * 平台公开榜单片名配置。
 *
 * 设计边界：
 * - 这里只保存从 B 站 / 爱奇艺 / 腾讯视频公开页面看到的“片名”，不接平台接口、不抓平台封面、
 *   不搬运平台视频；运行时 App 不请求这三家平台。
 * - 首页仍然只展示现有 CMS 采集源里的影片；本配置只负责决定这些现有影片在“全网热榜”
 *   rail 里的优先顺序。
 * - platforms 只用于内部融合权重，不在卡片上伪造平台标签或平台评分。
 */
object PlatformRankStore {

    /** 快照日期：公开榜单会变，更新片名后同步改这里。 */
    const val UPDATED_AT = "2026-11-14"

    data class Entry(
        val name: String,
        /** bilibili / iqiyi / tencent；仅内部融合权重，不展示为卡片标签。 */
        val platforms: List<String>,
        /** 配置顺序；同一覆盖数下用它稳定排序。 */
        val order: Int
    )

    /**
     * 2026-11-14 公开页面片名快照：
     * - B 站电影页：八仙！、蜘蛛侠：崭新之日、极限逃生、敦煌英雄、玩具总动员5 等；
     * - 爱奇艺风云榜电影榜：八仙！、空枪、蜘蛛侠：崭新之日、捕风追影、老江湖、功夫女足 等；
     * - 腾讯视频电影页/公开检索：八仙！、空枪、老江湖、捕风追影、功夫女足、阿凡达3 等。
     *
     * 没有把平台热度数值写进来：采集源没有这些字段，不能伪造评分或热度。
     */
    val entries: List<Entry> = listOf(
        Entry("八仙！", listOf("bilibili", "iqiyi", "tencent"), 1),
        Entry("空枪", listOf("iqiyi", "tencent", "bilibili"), 2),
        Entry("老江湖", listOf("bilibili", "iqiyi", "tencent"), 3),
        Entry("蜘蛛侠：崭新之日", listOf("bilibili", "iqiyi"), 4),
        Entry("捕风追影", listOf("iqiyi", "tencent"), 5),
        Entry("极限逃生", listOf("bilibili", "iqiyi"), 6),
        Entry("敦煌英雄", listOf("bilibili", "iqiyi"), 7),
        Entry("功夫女足", listOf("iqiyi", "tencent"), 8),
        Entry("诡岭迷窟", listOf("iqiyi"), 9),
        Entry("玩具总动员5", listOf("bilibili"), 10),
        Entry("挽救计划", listOf("bilibili"), 11),
        Entry("寄生狂潮", listOf("bilibili"), 12),
        Entry("魔方小姐", listOf("bilibili"), 13),
        Entry("小黄人与大怪兽", listOf("bilibili"), 14),
        Entry("哈姆雷特", listOf("bilibili"), 15),
        Entry("一个部门的诞生", listOf("bilibili"), 16),
        Entry("阿凡达3", listOf("tencent"), 17),
        Entry("疾速保镖", listOf("iqiyi"), 18)
    )

    private val noise = Regex("[\\s·:：!！?？,，.。\\-—_\\[\\]（）()【】]")

    /** 只做片名匹配；返回的 group 仍然来自现有 CMS，封面/类型/播放地址全部保持原样。 */
    fun pick(
        groups: List<MovieGroup>,
        sourceEntries: List<Entry> = entries,
        limit: Int = 30
    ): List<MovieGroup> {
        if (groups.isEmpty()) return emptyList()
        val exact = sourceEntries.associateBy { normalize(it.name) }
        val hits = ArrayList<Pair<Entry, MovieGroup>>()
        for (group in groups) {
            val title = normalize(group.name)
            if (title.isBlank()) continue
            val entry = exact[title] ?: sourceEntries.firstOrNull { fuzzy(title, normalize(it.name)) }
            if (entry != null) hits.add(entry to group)
        }
        return hits
            .sortedWith(
                compareByDescending<Pair<Entry, MovieGroup>> { it.first.platforms.size }
                    .thenBy { it.first.order }
                    .thenByDescending { it.second.sourceCount }
                    .thenByDescending { it.second.latestTime }
            )
            .map { it.second }
            .distinctBy { it.movie.uid }
            .take(limit)
    }

    fun subtitle(at: Long = 0L, live: Boolean = false): String {
        val mode = if (live) "实时热榜" else "平台热榜"
        return "B站 / 爱奇艺 / 腾讯$mode"
    }

    internal fun normalizeTitle(title: String): String = normalize(title)

    fun bilibiliSubtitle(
        at: Long = 0L,
        total: Int = 0,
        shown: Int = 0
    ): String {
        val day = if (at > 0L) {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.CHINA)
                .format(java.util.Date(at))
        } else {
            UPDATED_AT
        }
        val scope = if (total > 0) {
            "B站榜 $total 部中 $shown 部有现有片源"
        } else {
            "仅保留现有片源可搜到的条目"
        }
        return "B站电影排行榜 · 每天同步 · $scope · $day"
    }

    private fun fuzzy(title: String, rankedTitle: String): Boolean {
        // 短标题只允许精确匹配，避免“八仙”误配“八仙过海”这类片名。
        if (rankedTitle.length < 4 || title.length < 4) return false
        return title.startsWith(rankedTitle) || rankedTitle.startsWith(title)
    }

    private fun normalize(title: String): String =
        title.replace(noise, "").trim().lowercase()
}
