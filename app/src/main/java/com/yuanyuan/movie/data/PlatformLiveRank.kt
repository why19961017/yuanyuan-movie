package com.yuanyuan.movie.data

import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 三平台公开页面片名采集。
 *
 * 设计边界：
 * - 只解析 B 站电影页、爱奇艺风云榜电影榜、腾讯视频电影频道公开页面上的片名；
 * - 不登录、不绕过验证码/风控，不抓平台播放地址和封面；
 * - 结果只作为 [PlatformRankStore] 的片名来源，最终展示仍匹配现有 CMS 影片；
 * - 平台改版或反爬导致解析失败时保留上一次缓存/内置快照，首页不会因此变空。
 */
object PlatformLiveRank {

    /** 三平台热榜 10 分钟内复用缓存，避免每次进首页都重复请求平台页面。 */
    const val FRESH_MS = 10 * 60 * 1000L

    /** B 站电影榜用户要求一天同步一次，打开页面时先展示上次完整记录。 */
    const val BILI_FRESH_MS = 24L * 60 * 60 * 1000
    private const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    private const val BILI_RANK_API =
        "https://api.bilibili.com/pgc/season/rank/list?season_type=2&type=1&page=1&pagesize=100"
    private const val IQIYI_URL =
        "https://www.iqiyi.com/ranks1PCW/1/0?vfrm=rank_list&vfrmblk=channel.1&vfrmrst=rank.more"
    private const val TENCENT_URL = "https://v.qq.com/movie/"

    data class Snapshot(
        val entries: List<PlatformRankStore.Entry>,
        val updatedAt: Long
    )

    private val refreshLock = Mutex()
    private val biliLock = Mutex()
    @Volatile private var biliFailureAt = 0L

    @Volatile
    private var memory: Snapshot? = null

    @Volatile
    private var biliMemory: Snapshot? = null

    fun cachedEntries(): List<PlatformRankStore.Entry>? = snapshot()?.entries

    fun cachedAt(): Long = snapshot()?.updatedAt ?: 0L

    /**
     * 缓存过期才请求；force=true 用于首页手动下拉刷新。
     * 所有请求都失败时返回旧缓存，不抛出异常。
     */
    suspend fun refreshIfStale(force: Boolean = false): List<PlatformRankStore.Entry>? {
        val before = snapshot()
        if (!force && before != null && System.currentTimeMillis() - before.updatedAt <= FRESH_MS) {
            return before.entries
        }
        return refreshLock.withLock {
            val current = snapshot()
            if (!force && current != null &&
                System.currentTimeMillis() - current.updatedAt <= FRESH_MS
            ) {
                return@withLock current.entries
            }
            val fetched = fetchAll()
            if (fetched.isEmpty()) return@withLock current?.entries
            val now = System.currentTimeMillis()
            val snapshot = Snapshot(fetched, now)
            memory = snapshot
            runCatching {
                Prefs.savePlatformRank(
                    Json.gson.toJson(fetched),
                    now
                )
            }
            snapshot.entries
        }
    }

    fun cachedBilibiliEntries(): List<PlatformRankStore.Entry>? = biliSnapshot()?.entries

    fun cachedBilibiliAt(): Long = biliSnapshot()?.updatedAt ?: 0L

    internal fun clearBilibiliMemory() {
        biliMemory = null
        biliFailureAt = 0L
    }

    /**
     * 只同步 B 站电影排行榜，24 小时内复用缓存。
     * 这里只保存公开页面上的片名和排名，不抓 B 站封面、评分或播放地址。
     */
    suspend fun refreshBilibiliIfStale(force: Boolean = false): List<PlatformRankStore.Entry>? {
        val before = biliSnapshot()
        if (!force && before != null &&
            System.currentTimeMillis() - before.updatedAt <= BILI_FRESH_MS
        ) {
            return before.entries
        }
        return biliLock.withLock {
            val current = biliSnapshot()
            if (!force && current != null &&
                System.currentTimeMillis() - current.updatedAt <= BILI_FRESH_MS
            ) {
                return@withLock current.entries
            }
            if (!force && biliFailureAt > 0L && System.currentTimeMillis() - biliFailureAt < 30_000L) {
                return@withLock current?.entries
            }
            val names = try { fetchBilibili() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() }
            if (names.isEmpty()) {
                biliFailureAt = System.currentTimeMillis()
                return@withLock current?.entries
            }
            biliFailureAt = 0L
            val entries = merge("bilibili" to names)
            if (entries.isEmpty()) return@withLock current?.entries
            val now = System.currentTimeMillis()
            val snapshot = Snapshot(entries, now)
            biliMemory = snapshot
            runCatching { Prefs.saveBiliRank(Json.gson.toJson(entries), now) }
            entries
        }
    }

    private fun biliSnapshot(): Snapshot? {
        biliMemory?.let {
            if (System.currentTimeMillis() - it.updatedAt <= MAX_AGE_MS) return it
        }
        val raw = runCatching { Prefs.biliRank() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return null
        val at = runCatching { Prefs.biliRankAt() }.getOrDefault(0L)
        if (at <= 0L || System.currentTimeMillis() - at > MAX_AGE_MS) return null
        val type = object : com.google.gson.reflect.TypeToken<List<PlatformRankStore.Entry>>() {}.type
        val entries = runCatching {
            Json.gson.fromJson<List<PlatformRankStore.Entry>>(raw, type)
        }.getOrNull()?.filter { it.name.isNotBlank() } ?: return null
        if (entries.isEmpty()) return null
        return Snapshot(entries, at).also { biliMemory = it }
    }

    private suspend fun fetchAll(): List<PlatformRankStore.Entry> = withContext(Dispatchers.IO) {
        coroutineScope {
            val iqiyi = async { try { fetchIqiyi() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() } }
            val tencent = async { try { fetchTencent() } catch (e: CancellationException) { throw e } catch (_: Exception) { emptyList() } }
            val iqiyiTitles = iqiyi.await()
            val tencentTitles = tencent.await()
            merge(
                "bilibili" to (cachedBilibiliEntries() ?: fallbackBilibiliEntries).map { it.name },
                "iqiyi" to iqiyiTitles,
                "tencent" to tencentTitles
            )
        }
    }

    /**
     * 2026-11-14 抓取的 B 站电影榜完整 100 条离线兜底。
     * 只在官方接口和已缓存的榜单都不可用时使用；
     * 不包含 B 站封面、评分、视频地址，也不改变“只展示 CMS 有源影片”的规则。
     */
    private val BILI_FALLBACK_TITLES: List<String> = listOf(
        "八仙！",
        "蜘蛛侠：崭新之日",
        "空枪",
        "罗小黑战记2",
        "罗小黑战记",
        "痴迷",
        "老江湖",
        "功夫女足",
        "给阿嬷的情书",
        "玩具总动员5",
        "食神",
        "捕风追影",
        "挽救计划",
        "飞驰人生3",
        "小黄人与大怪兽",
        "哈利·波特与魔法石",
        "浪浪山小妖怪",
        "喜剧之王",
        "年会不能停！2",
        "哪吒之魔童闹海",
        "环太平洋",
        "长安的荔枝",
        "绿皮书",
        "正义联盟：扎克·施奈德版",
        "肖申克的救赎",
        "震耳欲聋",
        "哈利·波特与密室",
        "流浪地球2",
        "星际穿越",
        "南京照相馆",
        "得闲谨制",
        "一战成名",
        "终结者2：审判日",
        "坚如磐石",
        "功夫熊猫",
        "哈利·波特与火焰杯",
        "哈利·波特与阿兹卡班的囚徒",
        "教父",
        "疯狂愚蠢的爱",
        "功夫",
        "沙丘",
        "哈利·波特与凤凰社",
        "傲慢与偏见",
        "疯狂动物城2",
        "冰刀双人组",
        "新神榜：杨戬",
        "指环王1：护戒使者",
        "哈利·波特与混血王子",
        "王牌特工2：黄金圈",
        "楚门的世界",
        "火遮眼",
        "镖人：风起大漠",
        "神奇动物：邓布利多之谜",
        "西游降魔篇",
        "龙与地下城：侠盗荣耀",
        "志愿军：浴血和平",
        "神奇动物在哪里",
        "扬名立万",
        "爱乐之城",
        "乾隆下江南",
        "哈利·波特与死亡圣器(上)",
        "哈利·波特与死亡圣器(下)",
        "你行！你上！",
        "飞驰人生2",
        "河狸变身计划",
        "抓娃娃",
        "闪灵",
        "暮光之城",
        "史密斯夫妇",
        "寄生狂潮",
        "惊天魔盗团2",
        "周处除三害",
        "叶问",
        "聊斋：兰若寺",
        "坏蛋联盟",
        "天气之子",
        "头号玩家",
        "功夫熊猫2",
        "盗梦空间",
        "复仇者联盟4：终局之战",
        "哈尔的移动城堡",
        "熊出没·年年有熊",
        "指环王3：王者归来",
        "寻秦记",
        "中国乒乓之绝地反击",
        "沙丘2",
        "神奇动物：格林德沃之罪",
        "将错就错",
        "疯狂的赛车",
        "敦煌英雄",
        "揭秘日",
        "金刚狼",
        "指环王2：双塔奇兵",
        "孤注一掷",
        "精灵旅社4：变身大冒险",
        "门徒",
        "寒战1994",
        "夏洛特烦恼",
        "唐顿庄园",
        "唐探1900",
    )

    private suspend fun fetchBilibili(): List<String> {
        // 电影页推荐位没有真实榜单名次，不能覆盖榜单快照。
        val json = withTimeoutOrNull(6_000) {
            CmsApi.fetchText(BILI_RANK_API, 5_000)
        }
        return json?.let(::parseBilibiliRankJson).orEmpty()
    }

    internal val fallbackBilibiliEntries by lazy { merge("bilibili" to BILI_FALLBACK_TITLES) }

    internal fun parseBilibiliRankJson(json: String): List<String> = runCatching {
        val response = JsonParser.parseString(json).asJsonObject
        if (response.get("code")?.asInt != 0) return@runCatching emptyList()
        val list = response.getAsJsonObject("data")?.getAsJsonArray("list") ?: return@runCatching emptyList()
        list.asSequence().mapNotNull { item ->
            if (!item.isJsonObject) return@mapNotNull null
            val title = item.asJsonObject.get("title")
            title?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                ?.asString?.trim()?.takeIf { it.isNotBlank() }
        }.take(100).toList()
    }.getOrDefault(emptyList())

    private suspend fun fetchIqiyi(): List<String> {
        val html = withTimeoutOrNull(3_500) { CmsApi.fetchText(IQIYI_URL, 3_000) } ?: return emptyList()
        return parseIqiyi(html)
    }

    private suspend fun fetchTencent(): List<String> {
        val html = withTimeoutOrNull(3_500) { CmsApi.fetchText(TENCENT_URL, 3_000) } ?: return emptyList()
        return parseTencent(html)
    }

    internal fun parseBilibili(html: String): List<String> =
        Regex("""<div class="title">《([^<]{1,60})》</div>""")
            .findAll(html)
            .map { decode(it.groupValues[1]).trim() }
            .filter { it.isNotBlank() }
            .take(40)
            .toList()

    internal fun parseIqiyi(html: String): List<String> =
        Regex("""<div title="([^"]{1,60})" class="rvi__tit1""")
            .findAll(html)
            .map { decode(it.groupValues[1]).trim() }
            .filter { it.isNotBlank() }
            .take(40)
            .toList()

    internal fun parseTencent(html: String): List<String> =
        Regex("mzTitle:\"([^\"]{1,60})\"")
            .findAll(html)
            .map { decode(it.groupValues[1]).trim() }
            .filter { it.isNotBlank() }
            .take(40)
            .toList()

    /** 同名合并成一个 Entry，platforms 只做内部融合权重。 */
    private fun merge(
        vararg parts: Pair<String, List<String>>
    ): List<PlatformRankStore.Entry> {
        data class Live(val name: String, val platforms: MutableSet<String>, var order: Int)
        val map = LinkedHashMap<String, Live>()
        for ((platform, names) in parts) {
            names.forEachIndexed { index, raw ->
                val name = raw.trim()
                if (name.isBlank() || CmsApi.isAdult(name)) return@forEachIndexed
                val key = PlatformRankStore.normalizeTitle(name)
                if (key.isBlank()) return@forEachIndexed
                val old = map[key]
                if (old == null) {
                    map[key] = Live(name, mutableSetOf(platform), index + 1)
                } else {
                    old.platforms.add(platform)
                    old.order = minOf(old.order, index + 1)
                }
            }
        }
        return map.values
            .sortedWith(
                compareByDescending<Live> { it.platforms.size }
                    .thenBy { it.order }
            )
            .mapIndexed { index, live ->
                PlatformRankStore.Entry(
                    name = live.name,
                    platforms = live.platforms.toList(),
                    order = index + 1
                )
            }
    }

    private fun snapshot(): Snapshot? {
        memory?.let { if (System.currentTimeMillis() - it.updatedAt <= MAX_AGE_MS) return it }
        val raw = runCatching { Prefs.platformRank() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val at = runCatching { Prefs.platformRankAt() }.getOrDefault(0L)
        if (at <= 0L || System.currentTimeMillis() - at > MAX_AGE_MS) return null
        val type = object : com.google.gson.reflect.TypeToken<List<PlatformRankStore.Entry>>() {}.type
        val entries = runCatching {
            Json.gson.fromJson<List<PlatformRankStore.Entry>>(raw, type)
        }.getOrNull()?.filter { it.name.isNotBlank() } ?: return null
        if (entries.isEmpty()) return null
        return Snapshot(entries, at).also { memory = it }
    }

    private fun decode(text: String): String = text
        .replace("&amp;", "&")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
}
