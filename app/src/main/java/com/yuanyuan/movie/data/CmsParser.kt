package com.yuanyuan.movie.data

import com.google.gson.JsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Apple CMS 数据解析、内容过滤、分类归属、海报择优与多源聚合分组。
 */
internal object CmsParser {

    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).apply { isLenient = false }
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.CHINA).apply { isLenient = false }
    private val zonedFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSSXXX", Locale.ROOT).apply { isLenient = false }
    private val zoneSuffix = Regex("""(Z|[+-]\d{2}:?\d{2})$""")

    private val adultKeywords = listOf(
        "伦理", "福利", "里番", "无码", "有码", "擦边", "门事件", "制服", "萝莉", "自拍", "偷拍",
        "91视频", "传媒", "SWAG", "网红主播", "色情", "成人"
    )

    private val commentaryHints = listOf("电影解说", "[解说]", "【解说】", "解说版", "短片解说")
    private val sportsNoiseHints = listOf("足球", "篮球", "争霸赛", "锦标赛", "联赛", "NBA", "CBA", "欧冠")

    val broadCategories = listOf("电影", "剧集", "动漫", "综艺", "纪录片", "短剧", "儿童")
    private val filmGenres = listOf("动作", "喜剧", "爱情", "科幻", "恐怖", "剧情", "战争", "悬疑", "犯罪", "惊悚", "冒险", "奇幻", "武侠", "灾难")
    private val mediaExtensions = setOf("m3u8", "m3u", "mp4", "webm")
    private val CONTENT_RE = Regex("https?://[^\"'\\s]+?\\.(m3u8|mp4)", RegexOption.IGNORE_CASE)

    fun isAdult(vararg fields: String?): Boolean =
        fields.filterNotNull().any { text -> adultKeywords.any { text.contains(it, true) } }

    /** 识别电影解说或冷门零散赛事，避免霸占首页 Hero 轮播和电影正片前列。 */
    fun isCommentaryOrClip(group: MovieGroup): Boolean {
        val name = group.movie.name
        val type = group.movie.type
        return commentaryHints.any { name.contains(it, true) || type.contains(it, true) }
    }

    fun isLowQualityHero(group: MovieGroup): Boolean {
        if (isCommentaryOrClip(group)) return true
        val name = group.movie.name
        val type = group.movie.type
        if (group.sourceCount <= 1 && sportsNoiseHints.any { name.contains(it, true) || type.contains(it, true) }) {
            return true
        }
        return false
    }

    fun categoriesOf(groups: List<MovieGroup>): List<String> {
        val sub = filmGenres.take(7).map { it + "片" }.filter { category -> groups.any { matchesCategory(it, category) } }
        return listOf("全部") + broadCategories + sub
    }

    fun categoryOf(type: String): String = when {
        type.contains("纪录") || type.contains("记录") -> "纪录片"
        type.contains("短剧") || type.contains("微短") -> "短剧"
        listOf("儿童", "亲子", "少儿").any(type::contains) -> "儿童"
        listOf("动漫", "动画", "番剧", "卡通").any(type::contains) -> "动漫"
        listOf("综艺", "真人秀", "脱口秀", "晚会").any(type::contains) -> "综艺"
        type.contains("连续剧") || type.contains("电视剧") || type.endsWith("剧") && type !in filmGenres -> "剧集"
        type.contains("电影") || type.endsWith("片") || type in filmGenres -> "电影"
        type.contains("剧") || type == "连续" -> "剧集"
        else -> "其他"
    }

    fun bucketOf(type: String): String = when (val category = categoryOf(type)) {
        "短剧" -> "剧集"
        "纪录片" -> "电影"
        else -> category
    }

    fun matchesType(type: String, category: String): Boolean = when {
        type.isBlank() -> false
        category == "全部" -> true
        category in broadCategories -> categoryOf(type) == category || bucketOf(type) == category
        else -> bucketOf(type) == "电影" && type.contains(category.removeSuffix("片"), true)
    }

    fun matchesCategory(movie: Movie, category: String): Boolean = category == "全部" ||
        matchesType(movie.type, category) || (movie.parentType.isNotEmpty() &&
        movie.parentType.split('/').any { matchesType(it, category) }) ||
        (category == "短剧" && movie.name.contains("短剧"))

    fun matchesCategory(group: MovieGroup, category: String): Boolean = matchesCategory(group.movie, category) ||
        group.sources.any { matchesCategory(it, category) }

    fun subTitleOf(bucket: String): String = when (bucket) {
        "电影" -> "大银幕精选"
        "剧集" -> "一追到底"
        "动漫" -> "热血与治愈"
        "综艺" -> "快乐补给站"
        else -> ""
    }

    fun posterPriority(url: String): Int {
        val clean = url.trim().lowercase()
        if (clean.isBlank()) return 0
        return when {
            "ukuapi88" in clean -> 3
            "xltupian" in clean -> 2
            else -> 1
        }
    }

    fun pickBestPoster(movies: List<Movie>, fallback: String = ""): String {
        val best = movies.filter { it.pic.isNotBlank() }
            .maxWithOrNull(
                compareBy<Movie> { posterPriority(it.pic) }
                    .thenBy { it.pic.endsWith(".webp", ignoreCase = true) }
                    .thenBy { it.time }
            )?.pic
        return best?.ifBlank { fallback } ?: fallback
    }

    fun posterCandidates(group: MovieGroup): List<String> =
        (listOf(group.movie) + group.sources)
            .filter { it.pic.isNotBlank() }
            .sortedWith(
                compareByDescending<Movie> { posterPriority(it.pic) }
                    .thenByDescending { it.time }
            )
            .map { it.pic }
            .distinct()

    fun groupMovies(list: List<Movie>, preferHighResSource: Boolean = false): List<MovieGroup> =
        MovieIdentity.partition(list.distinct()).map { group(it, preferHighResSource) }

    fun group(items: List<Movie>, preferHighResSource: Boolean): MovieGroup {
        val unique = items.groupBy { it.sourceKey.ifBlank { it.uid } }.values.map { records ->
            records.maxWith(compareBy<Movie> { it.doubanId != null }
                .thenBy { it.releaseYear != null }
                .thenBy { it.director.isNotBlank() }
                .thenBy { if (preferHighResSource) posterPriority(it.pic) else 0 }
                .thenBy { it.time })
        }
        val withPic = unique.filter { it.pic.isNotBlank() }.ifEmpty { unique }
        val lead = withPic.maxWith(compareBy<Movie> { if (preferHighResSource) posterPriority(it.pic) else 0 }
            .thenBy { it.time })
        val bestPic = pickBestPoster(items, lead.pic)
        val bestScore = items.filter { it.doubanScore != null }.maxByOrNull { it.time }?.doubanScore
        return MovieGroup(lead.copy(pic = bestPic, doubanScore = bestScore ?: lead.doubanScore), unique)
    }

    fun mergeInto(target: MutableMap<String, MovieGroup>, groups: Collection<MovieGroup>) {
        if (groups.isEmpty()) return
        val incoming = groups.groupBy { it.titleBucket }
        val touched = target.values.filter { it.titleBucket in incoming }.groupBy { it.titleBucket }
        target.entries.removeAll { it.value.titleBucket in incoming }
        for ((title, updates) in incoming) {
            val records = (touched[title].orEmpty() + updates)
                .flatMap { it.sources.ifEmpty { listOf(it.primarySource) } }
            groupMovies(records).forEach { target[it.catalogKey] = it }
        }
    }

    /** 按地址路径识别直链，网页查询参数里出现媒体后缀不算播放地址。 */
    fun isPlayableUrl(url: String): Boolean =
        url.trim().toHttpUrlOrNull()?.encodedPath?.substringAfterLast('.')?.lowercase() in mediaExtensions

    fun parseLines(vod: JsonObject, fromDescription: Boolean = true): List<PlayLine> {
        val playUrl = vod.str("vod_play_url")
        val froms = vod.str("vod_play_from").split("$$$")
        val lines = ArrayList<PlayLine>()
        if (playUrl.isNotBlank()) {
            playUrl.split("$$$").forEachIndexed { index, group ->
                val episodes = group.split("#").mapNotNull { item ->
                    val parts = item.split('$', limit = 2)
                    val url = parts.last().trim()
                    val title = parts.firstOrNull()?.takeIf { parts.size == 2 }?.trim().orEmpty()
                    if (isPlayableUrl(url)) Episode(title.ifBlank { "播放" }, url) else null
                }
                if (episodes.isNotEmpty()) {
                    val name = froms.getOrNull(index)?.trim().orEmpty().ifBlank { "线路${index + 1}" }
                    lines.add(PlayLine(name, episodes))
                }
            }
        }
        if (lines.isEmpty() && fromDescription) {
            val matches = CONTENT_RE.findAll(vod.str("vod_content")).toList()
            if (matches.isNotEmpty()) {
                lines.add(PlayLine("默认", matches.mapIndexed { i, m -> Episode("第${i + 1}集", m.value) }))
            }
        }
        return lines
    }

    /** 整站都只给 /share/ 网页时，抓一次页面里的 m3u8 兜底；失败就返回空，详情页会提示无可用地址 */
    suspend fun resolveShareLines(vod: JsonObject): List<PlayLine> {
        val firstGroup = vod.str("vod_play_url").split("$$$").firstOrNull().orEmpty()
        val candidates = firstGroup.split("#").mapNotNull { item ->
            val parts = item.split('$', limit = 2)
            if (parts.size == 2 && parts[1].trim().startsWith("http")) Episode(parts[0].trim(), parts[1].trim()) else null
        }.distinctBy { it.url }.take(2)
        if (candidates.isEmpty()) return emptyList()

        val resolved = candidates.mapNotNull { ep ->
            CmsHttpClient.extractM3u8(ep.url)?.let { Episode(ep.name, it) }
        }
        return if (resolved.isNotEmpty()) listOf(PlayLine("解析线路", resolved)) else emptyList()
    }

    fun JsonObject.toMovie(source: Source): Movie {
        val pic = normalizePic(str("vod_pic"))
        return Movie(
            name = str("vod_name").trim(),
            pic = pic,
            type = str("type_name"),
            year = str("vod_year"),
            area = str("vod_area"),
            language = str("vod_lang"),
            genres = str("vod_class"),
            releaseDate = str("vod_pubdate").takeIf { it.isNotBlank() },
            remarks = str("vod_remarks"),
            vodId = str("vod_id"),
            sourceKey = source.key,
            sourceName = source.name,
            sourceApi = source.api,
            time = parseTime(str("vod_time")),
            doubanScore = readDoubanScore(),
            doubanId = readDoubanId(),
            director = str("vod_director"),
            actors = str("vod_actor"),
            episodeTotal = readEpisodeTotal()
        )
    }

    fun JsonObject.readDoubanScore(): Double? = sequenceOf("vod_douban_score", "douban_score")
        .mapNotNull { str(it).toDoubleOrNull() }.firstOrNull { it > 0 && it <= 10 }

    fun JsonObject.readDoubanId(): Long? = str("vod_douban_id").toLongOrNull()?.takeIf { it > 0 }
    fun JsonObject.readEpisodeTotal(): Int? = str("vod_total").toIntOrNull()?.takeIf { it > 0 }

    fun parseTime(raw: String): Long {
        raw.toLongOrNull()?.let { value ->
            return when (raw.length) {
                10 -> value * 1000L
                13 -> value
                else -> 0L
            }.coerceAtLeast(0L)
        }
        if (raw.isBlank()) return 0L
        val text = raw.replace('T', ' ')
        val zone = if (text.length > 19) zoneSuffix.find(text)?.value else null
        val format = when {
            zone != null -> zonedFormat
            text.length >= 19 -> timeFormat
            else -> dateFormat
        }
        val date = if (zone == null) text else {
            val seconds = text.removeSuffix(zone)
            val millis = seconds.substringAfter('.', "").take(3).padEnd(3, '0')
            val offset = if (zone.length == 5) zone.take(3) + ":" + zone.takeLast(2) else zone
            seconds.substringBefore('.') + "." + millis + offset
        }
        return synchronized(format) { runCatching { format.parse(date)?.time }.getOrNull() } ?: 0L
    }

    fun normalizePic(raw: String): String {
        var pic = raw.trim()
        if (pic.startsWith("//")) pic = "https:$pic"
        return pic
    }

    fun cleanHtml(raw: String): String {
        if (raw.isBlank()) return ""
        return raw.replace("<[^>]+>".toRegex(), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("\\s+".toRegex(), " ")
            .trim()
    }

    fun JsonObject.str(name: String): String {
        val element = get(name) ?: return ""
        if (element.isJsonNull) return ""
        return runCatching { element.asString }.getOrDefault("").trim()
    }
}
