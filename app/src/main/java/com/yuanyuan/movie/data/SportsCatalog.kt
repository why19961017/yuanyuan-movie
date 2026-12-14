package com.yuanyuan.movie.data

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.encodeUtf8
import java.text.Normalizer

internal object SportsCatalog {
    val builtInSources = listOf(
        Source("sports_commons", "维基共享体育影像", "https://commons.wikimedia.org/", sports = true),
        Source("sports_dvids", "公开体育赛事档案", "https://www.dvidshub.net/", sports = true)
    )

    private val leagueTerms = Regex(
        """欧冠|歐冠|欧洲冠军联赛|欧联杯|英超|西甲|德甲|意甲|法甲|荷甲|亚冠|中超|欧国联|世界杯|欧洲杯|(?<![a-z])(?:nba|cba|wnba|ufc|f1|ucl)(?![a-z])""",
        RegexOption.IGNORE_CASE
    )
    private val disciplines = setOf("体育", "赛事", "足球", "篮球", "排球", "网球", "斯诺克", "乒乓球", "羽毛球", "棒球", "冰球", "橄榄球")
    private val eventTerms = Regex("""比赛|赛事|联赛|锦标赛|杯赛|直播|回放|全场""")
    private data class Cached(val savedAt: Long, val items: List<Movie>)
    private val cache = LinkedHashMap<Source, Cached>()
    private val groupTag = Regex("""group-title="([^"]*)"""")
    private val logoTag = Regex("""tvg-logo="([^"]*)"""")

    fun isSportsQuery(query: String): Boolean {
        val text = normalize(query).trim()
        return leagueTerms.containsMatchIn(text) || text.substringBefore(' ') in disciplines ||
            (eventTerms.containsMatchIn(text) && disciplines.any(text::contains))
    }

    fun matches(movie: Movie, query: String): Boolean {
        val input = normalize(query).trim()
        if (input in setOf("体育", "体育赛事", "赛事", "体育回放", "体育直播")) return true
        val title = normalize(movie.name + " " + movie.type)
        return input.split(Regex("""[\s、，,]+""")).all { title.contains(it, ignoreCase = true) }
    }

    fun isBuiltIn(source: Source): Boolean = builtInSources.any { it.key == source.key }

    fun credits(source: Source): String = when (source.key) {
        "sports_commons" -> """
            欧冠幕后由 Real Madrid 拍摄，荷甲现场节选由 FCUFAN 拍摄。视频及 480p 转码来自 Wikimedia Commons。

            CC BY 3.0
            https://creativecommons.org/licenses/by/3.0/
        """.trimIndent()
        "sports_dvids" -> """
            足球全场回放由 DVIDS / 2D Audiovisual Squadron 发布。篮球赛场实录由 Jonathan Anderson 拍摄。

            DVIDS 公共领域资料
            https://www.dvidshub.net/about/copyright
        """.trimIndent()
        else -> ""
    }

    fun looksLikeMedia(address: String): Boolean = CmsApi.isPlayableUrl(address)

    suspend fun entries(source: Source, refresh: Boolean = false): List<Movie> {
        if (isBuiltIn(source)) return publishedItems(source)
        val url = source.api.toHttpUrlOrNull() ?: return emptyList()
        if (url.encodedPath.endsWith(".mp4", true) || url.encodedPath.endsWith(".webm", true)) {
            return listOf(media(source, source.name, url.toString()))
        }
        val saved = synchronized(cache) { cache[source] }
        val age = saved?.let { System.currentTimeMillis() - it.savedAt }
        if (!refresh && saved != null && age != null && age in 0..300_000L) return saved.items

        val response = CmsApi.fetchPlaylist(url)
        if (response == null) {
            return if (!refresh && saved != null && age != null && age in 0..3_600_000L) saved.items else emptyList()
        }
        val (base, text) = response
        val items = parsePlaylist(source, base, text)
        synchronized(cache) {
            cache.remove(source)
            if (cache.size >= 12) cache.remove(cache.keys.first())
            cache[source] = Cached(System.currentTimeMillis(), items)
        }
        return items
    }

    internal fun parsePlaylist(source: Source, base: HttpUrl, body: String): List<Movie> {
        val lines = body.trimStart('\uFEFF', ' ', '\n', '\r', '\t').lineSequence().map(String::trim)
        if (lines.firstOrNull()?.substringBefore(' ') != "#EXTM3U") return emptyList()
        if (lines.any { it.startsWith("#EXT-X-") }) {
            return listOf(media(source, source.name, base.toString(), mimeType = "application/x-mpegURL"))
        }
        val items = LinkedHashMap<String, Movie>()
        var info = ""
        for (line in lines) {
            if (line.startsWith("#EXTINF:", true)) {
                info = line
            } else if (line.isNotEmpty() && !line.startsWith('#')) {
                val address = base.resolve(line)
                val url = address?.toString()
                val name = playlistTitle(info).ifBlank { address?.pathSegments?.lastOrNull().orEmpty() }
                val group = groupTag.find(info)?.groupValues?.get(1).orEmpty().trim()
                val logo = logoTag.find(info)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                    ?.let(base::resolve)?.toString().orEmpty()
                if (url != null && name.isNotBlank() && CmsApi.isPlayableUrl(url) && !CmsApi.isAdult(name, group)) {
                    items.putIfAbsent(url, media(source, name, url, group.ifBlank { "体育" }, pic = logo))
                    if (items.size >= 4_000) break
                }
                info = ""
            }
        }
        return items.values.toList()
    }

    private fun playlistTitle(info: String): String {
        var quoted = false
        for ((index, char) in info.withIndex()) {
            if (char == '"') quoted = !quoted
            if (char == ',' && !quoted) return info.substring(index + 1).trim()
        }
        return ""
    }

    private fun publishedItems(source: Source): List<Movie> = when (source.key) {
        "sports_commons" -> listOf(
            media(source, "2018/19 欧冠 阿贾克斯 vs 皇家马德里（幕后）",
                "https://upload.wikimedia.org/wikipedia/commons/c/ce/Ajax_v_Real_Madrid_2019.webm",
                "足球", "幕后 · 3分16秒", credit = "Real Madrid · CC BY 3.0"),
            media(source, "2024/25 荷甲 阿贾克斯 vs 乌德勒支（现场节选）",
                "https://upload.wikimedia.org/wikipedia/commons/transcoded/3/3e/Ajax_v_Utrecht_Dec_2024_edited.webm/Ajax_v_Utrecht_Dec_2024_edited.webm.480p.vp9.webm",
                "足球", "现场节选 · 21分36秒", credit = "FCUFAN · CC BY 3.0")
        )
        "sports_dvids" -> listOf(
            media(source, "2023 美国军体足球赛 陆军 vs 海军陆战队（全场回放）",
                "https://d34w7g4gy10iej.cloudfront.net/video/2304/DOD_109557192/DOD_109557192.mp4",
                "足球", "全场回放 · 116分钟", credit = "DVIDS / 2D Audiovisual Squadron"),
            media(source, "2026 美国军体篮球锦标赛（赛场实录）",
                "https://d34w7g4gy10iej.cloudfront.net/video/2605/DOD_111718653/DOD_111718653.mp4",
                "篮球", "赛场实录 · 9分24秒", credit = "DVIDS / Jonathan Anderson")
        )
        else -> emptyList()
    }

    private fun media(
        source: Source, name: String, url: String, type: String = "体育",
        label: String = "播放", pic: String = "", credit: String = source.name, mimeType: String? = null
    ): Movie = Movie(
        name = name, pic = pic, type = type, remarks = label,
        vodId = url.encodeUtf8().sha256().hex(), sourceKey = source.key, sourceName = source.name, sourceApi = source.api,
        directLines = listOf(PlayLine(credit, listOf(Episode(label, url, mimeType))))
    )

    private fun normalize(text: String): String = Normalizer.normalize(text, Normalizer.Form.NFKC)
}
