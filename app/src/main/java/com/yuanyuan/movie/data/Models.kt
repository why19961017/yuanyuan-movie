package com.yuanyuan.movie.data

import com.google.gson.Gson
import java.text.Normalizer

private val titlePunctuation = Regex("[\\s·:：!！?？,，.。\\-—_\\[\\]（）()【】]")
private val versionSuffix = Regex("(普通话版|国语版|粤语版|英语版|中字版|高清版|完整版|tc版|hd版)$")
private val bracketYear = Regex("""[(\[【]\s*((?:18|19|20|21)\d{2})\s*年?\s*[)\]】]$""")
private val numberedEpisodes = Regex("""(?:第|更新至|全)\s*0*(\d{1,4})\s*[集话話期]""")
private const val UPDATE_CLOCK_TOLERANCE_MS = 24 * 60 * 60 * 1000L

/** 一个 Apple CMS 采集源 */
data class Source(
    val key: String = "",
    val name: String = "",
    val api: String = "",
    val enabled: Boolean = true,
    val sports: Boolean = false
)

/** 单条影片记录（来源于某一个采集源） */
data class Movie(
    val name: String = "",
    val pic: String = "",
    val type: String = "",
    val year: String = "",
    val area: String = "",
    val remarks: String = "",
    val vodId: String = "",
    val sourceKey: String = "",
    val sourceName: String = "",
    val sourceApi: String = "",
    val time: Long = 0L,
    val doubanScore: Double? = null,
    val parentType: String = "",
    val directLines: List<PlayLine>? = null,
    val doubanId: Long? = null,
    val director: String = "",
    val actors: String = "",
    val episodeTotal: Int? = null,
    val coverFingerprint: CoverFingerprint? = null,
    val language: String = "",
    val genres: String = "",
    val releaseDate: String? = null
) {
    val uid: String get() = "$sourceKey:$vodId"
    val normName: String
        get() = name.replace(titlePunctuation, "").lowercase()

    /** 合并“同片不同版本”时使用的标题：去掉普通话/国语/粤语/高清等版本后缀。 */
    val matchName: String
        get() = normName.replace(versionSuffix, "")

    internal val releaseYear: Int?
        get() = year.orEmpty().trim().removeSuffix("年").trimEnd().toIntOrNull()?.takeIf { it in 1800..2199 }

    internal val mediaKind: String
        get() = mediaKindOf(type).ifBlank {
            parentType.split('/').firstNotNullOfOrNull { mediaKindOf(it).takeIf(String::isNotBlank) }.orEmpty()
        }

    internal val clipKind: String? get() = clipKinds.firstOrNull {
        type.contains(it) || parentType.contains(it) || remarks.trimStart().startsWith(it)
    }
    internal val canonicalName: String get() {
        val title = Normalizer.normalize(name.trim(), Normalizer.Form.NFKC)
        val suffix = bracketYear.find(title) ?: return title
        val year = releaseYear ?: return title
        return if (suffix.groupValues[1].toIntOrNull() == year)
            title.substring(0, suffix.range.first).trimEnd().ifBlank { title } else title
    }
    internal val identityName: String get() = canonicalName.replace(titlePunctuation, "").lowercase()
        .replace(versionSuffix, "")
    internal val identityTitle: String get() {
        val title = identityName
        val year = releaseYear ?: return title
        // 紧贴的数字可能是片名的一部分，仍需同年和其他身份依据。
        val yearText = year.toString()
        val withoutYear = if (title.endsWith(yearText + "年")) title.dropLast(5) else title.removeSuffix(yearText)
        return withoutYear.takeIf { it.length >= 2 } ?: title
    }
    internal val episodic: Boolean? get() =
        if (numberedEpisodes.findAll(remarks).any { (it.groupValues[1].toIntOrNull() ?: 0) > 1 }) true
        else episodeTotal?.let { it > 1 }
    internal val titleBucket: String get() = identityTitle.ifBlank { uid }
    internal val recordKey: String get() =
        "$titleBucket|${releaseYear ?: ""}|${doubanId ?: ""}|$mediaKind|${sourceKey.ifBlank { sourceApi }}:$vodId" +
            "|${director.hashCode()}|${episodic ?: ""}"

    internal fun sameRecord(other: Movie): Boolean =
        vodId.isNotBlank() && uid == other.uid && sourceApi == other.sourceApi

    internal fun matchesDetail(returned: Movie): Boolean = MovieIdentity.compatibleDetail(this, returned)
}

private val clipKinds = listOf("预告", "解说", "花絮", "片花", "片段")

private fun mediaKindOf(type: String): String =
    clipKinds.firstOrNull { type.contains(it) } ?: CmsApi.categoryOf(type).takeUnless { it == "其他" }.orEmpty()

/** 多源合并后的同一部影片 */
data class MovieGroup(
    val movie: Movie = Movie(),
    val sources: List<Movie> = emptyList(),
    /** B 站等外部榜单的原始名次；为空时列表按展示位置编号。 */
    val rank: Int? = null
) {
    val name: String get() = movie.name
    val sourceCount: Int get() = sources.size
    internal val releaseYear: Int? get() = movie.releaseYear ?: sources.firstNotNullOfOrNull { it.releaseYear }
    /** 多源取最新的有效更新时间，容许片源时区或时钟有一天的偏差。 */
    val latestTime: Long get() = latestTimeBefore(System.currentTimeMillis() + UPDATE_CLOCK_TOLERANCE_MS)

    internal fun latestTimeBefore(cutoff: Long): Long {
        var latest = movie.time.takeIf { it in 1L..cutoff } ?: 0L
        for (source in sources) {
            if (source.time > latest && source.time <= cutoff) latest = source.time
        }
        return latest
    }
    internal val primarySource: Movie get() = sources.firstOrNull { it.sameRecord(movie) } ?: movie
    internal val titleBucket: String get() = primarySource.titleBucket
    val catalogKey: String get() = sources.minOfOrNull { it.recordKey } ?: movie.recordKey
    val doubanScore: Double? get() =
        sources.asSequence().filter { it.doubanScore != null }.maxByOrNull { it.time }?.doubanScore ?: movie.doubanScore

    internal fun withMatchingSources(extra: List<Movie> = emptyList()): MovieGroup {
        val primary = primarySource
        val refreshed = extra.asSequence().filter { it.sameRecord(primary) && primary.matchesDetail(it) }
            .maxWithOrNull(compareBy<Movie> { it.doubanId != null }.thenBy { it.releaseYear != null }
                .thenBy { it.director.isNotBlank() }.thenBy { it.time })
        val anchor = if (refreshed == null) primary else primary.copy(
            year = primary.year.takeIf { primary.releaseYear != null } ?: refreshed.year,
            type = primary.type.ifBlank { refreshed.type },
            area = primary.area.ifBlank { refreshed.area },
            language = primary.language.orEmpty().ifBlank { refreshed.language.orEmpty() },
            genres = primary.genres.orEmpty().ifBlank { refreshed.genres.orEmpty() },
            parentType = primary.parentType.ifBlank { refreshed.parentType },
            pic = primary.pic.ifBlank { refreshed.pic },
            coverFingerprint = primary.coverFingerprint ?: refreshed.coverFingerprint.takeIf {
                primary.pic.isBlank() || primary.pic == refreshed.pic
            },
            doubanId = primary.doubanId ?: refreshed.doubanId,
            director = primary.director.ifBlank { refreshed.director },
            actors = primary.actors.ifBlank { refreshed.actors },
            episodeTotal = primary.episodeTotal ?: refreshed.episodeTotal
        )
        val records = (sources + extra).filterNot { it.sameRecord(anchor) && anchor.matchesDetail(it) }
        val matching = MovieIdentity.partition((records + anchor).distinct())
            .first { anchor in it }
            .groupBy { it.sourceKey.ifBlank { it.uid } }.values
            .map { versions ->
                versions.firstOrNull { it == anchor }
                    ?: versions.maxWith(compareBy<Movie> { it.doubanId != null }
                        .thenBy { it.normName == anchor.normName }.thenBy { it.time })
            }
        return copy(sources = listOf(anchor) + matching.filterNot { it == anchor })
    }

    internal fun acceptsDetail(candidate: Movie): Boolean =
        sources.any { it.sameRecord(candidate) && it.matchesDetail(candidate) }
}

enum class CatalogOrder(val label: String) {
    RANK("榜单顺序"), UPDATED("片源更新时间"), RELEASE_YEAR("上映年份"), DOUBAN("豆瓣评分");

    fun sort(items: Collection<MovieGroup>): List<MovieGroup> {
        val cutoff = System.currentTimeMillis() + UPDATE_CLOCK_TOLERANCE_MS
        val recent = compareByDescending<MovieGroup> { it.latestTimeBefore(cutoff) }.thenBy { it.name }
        return when (this) {
            UPDATED -> items.sortedWith(recent)
            RELEASE_YEAR -> items.sortedWith(compareByDescending<MovieGroup> { it.releaseYear }.then(recent))
            DOUBAN -> items.sortedWith(compareByDescending<MovieGroup> { it.doubanScore }.then(recent))
            RANK -> items.sortedBy { it.rank ?: Int.MAX_VALUE }
        }
    }
}

data class Episode(val name: String = "", val url: String = "", val mimeType: String? = null)
data class PlayLine(val name: String = "", val episodes: List<Episode> = emptyList())

data class MovieDetail(
    val movie: Movie = Movie(),
    val lines: List<PlayLine> = emptyList(),
    val desc: String = "",
    val director: String = "",
    val actors: String = ""
) {
    val defaultLine: PlayLine?
        get() = lines.firstOrNull { line -> line.episodes.any { it.url.contains(".m3u8") } }
            ?: lines.firstOrNull()
}

internal fun Movie.directDetail(): MovieDetail? =
    directLines?.takeIf { it.isNotEmpty() }?.let { MovieDetail(this, it) }

data class Rail(val key: String, val title: String, val subtitle: String, val items: List<MovieGroup>)

data class HomeFeed(
    val hero: List<MovieGroup> = emptyList(),
    val rails: List<Rail> = emptyList(),
    val total: Int = 0,
    /** 首页“最新资源”网格的当前页数据；loadMore 只回填这一项 */
    val items: List<MovieGroup> = emptyList(),
    /** 根据源返回的 type_name 动态生成的分类，首页 chip 与网格共用 */
    val categories: List<String> = emptyList(),
    val page: Int = 1,
    val hasMore: Boolean = false,
    /** 已成功读取首页的片源及其下一页标记。旧缓存缺少此字段时从第一页补齐。 */
    val firstPages: Map<String, Boolean> = emptyMap()
)

data class HistoryEntry(
    val movie: Movie,
    val episodeIndex: Int,
    val position: Long,
    val duration: Long,
    val updatedAt: Long,
    val episodeName: String = "",
    val lineName: String = ""
) {
    /**
     * 播到 95% 即算看完，避免剩一点片尾还要"继续观看"再播一遍。
     * 只按比例判定：绝对秒数下限会把短片（几十秒的预告、短剧）误判为已看完。
     */
    val finished: Boolean get() = duration > 0 && position >= duration * 95 / 100
    val progress: Float
        get() = if (duration <= 0L) 0f else (position.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
}

object Json {
    val gson: Gson = Gson()
}
