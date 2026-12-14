package com.yuanyuan.movie.ui

import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.HistoryEntry

/** 旧记录只有下标。新记录有集名，即使片源调整顺序，也只续播匹配的那一集。 */
internal fun HistoryEntry.episodeIn(line: PlayLine): Int? {
    if (episodeName.isBlank()) return episodeIndex.takeIf { it in line.episodes.indices }
    return PlaybackFallback.episodeIndex(line.episodes, episodeName, -1)
}

/** 播放失败时的候选选择，独立成纯函数便于回归测试 */
object PlaybackFallback {
    private val spaces = Regex("\\s+")
    private val episodeNumber = Regex("^(?:第|ep\\.?)?0*(\\d+)(?:集|话|話|期)?$")
    private val multipart = Regex("^(?:第?\\s*\\d+\\s*[集话話期部篇]|第\\s*\\d+|(?:ep\\.?|part|s\\d+e)\\s*\\d+|[上中下](?:集|部|篇)?$|\\d+$)", RegexOption.IGNORE_CASE)
    private val clips = listOf("预告", "花絮", "解说", "片段", "片花", "彩蛋")
    private val languageHints = listOf("国语", "粤语", "英语", "原声", "中字", "中英", "双语")
    private val highEditionHints = listOf("4k", "2160", "蓝光", "bd", "1080", "原画", "超清", "hd", "正片", "高清")
    private val lowEditionHints = listOf("枪版", "抢先", "tc", "ts", "cam", "hc")

    private fun normalized(name: String) = name.trim().replace(spaces, "").lowercase()

    internal fun episodeNumber(name: String): Int? =
        episodeNumber.matchEntire(normalized(name))?.groupValues?.get(1)?.toIntOrNull()

    fun matchingEpisode(movie: Movie, original: PlayLine, episode: Episode, other: PlayLine): Int? {
        if (clips.any { it in original.name || it in episode.name || it in other.name }) return null
        val matches = other.episodes.indices.filter { i ->
            clips.none(other.episodes[i].name::contains) &&
                episodeIndex(listOf(other.episodes[i]), episode.name, -1) == 0
        }
        if (matches.isNotEmpty()) return matches.singleOrNull()
        val epName = episode.name.trim()
        if (episodeNumber(epName) != null || multipart.containsMatchIn(epName)) return null
        if (movie.episodic == true) return null
        val originalNumbered = original.episodes.any {
            val n = it.name.trim()
            episodeNumber(n) != null || multipart.containsMatchIn(n)
        }
        if (originalNumbered) return null
        val feature = movie.mediaKind == "电影" ||
            movie.mediaKind == "纪录片" ||
            movie.type.contains("电影") ||
            (original.episodes.size == 1 && other.episodes.size == 1)
        if (!feature) return null
        val candidates = other.episodes.indices.filter { i ->
            val n = other.episodes[i].name.trim()
            n.isNotEmpty() &&
                clips.none(n::contains) &&
                episodeNumber(n) == null &&
                !multipart.containsMatchIn(n)
        }
        if (candidates.isEmpty()) return null
        if (candidates.size == 1) return candidates.single()
        return pickBestFeatureEdition(epName, other.episodes, candidates)
    }

    private fun pickBestFeatureEdition(
        wantedName: String,
        episodes: List<Episode>,
        candidates: List<Int>
    ): Int {
        val wantedLangs = languageHints.filter { wantedName.contains(it, ignoreCase = true) }
        return candidates.maxByOrNull { index ->
            val label = episodes[index].name.trim().lowercase()
            var score = 0
            if (wantedLangs.isNotEmpty() && wantedLangs.any { label.contains(it, ignoreCase = true) }) {
                score += 100
            }
            if (highEditionHints.any { label.contains(it) }) score += 20
            if (lowEditionHints.any { label.contains(it) }) score -= 30
            score
        } ?: candidates.first()
    }

    /** 先按集名/集号匹配；集数不足时跳过候选，不能偷偷改播另一集。 */
    fun episodeIndex(episodes: List<Episode>, name: String, previousIndex: Int): Int? {
        if (episodes.isEmpty()) return null
        val exact = episodes.indexOfFirst { name.isNotBlank() && normalized(it.name) == normalized(name) }
        if (exact >= 0) return exact
        val wanted = episodeNumber(name)
        if (wanted != null) {
            val numbered = episodes.indexOfFirst { episodeNumber(it.name) == wanted }
            if (numbered >= 0) return numbered
            if (episodes.any { episodeNumber(it.name) != null }) return null
        }
        return previousIndex.takeIf { it in episodes.indices }
    }

    fun nextLine(lines: List<PlayLine>, tried: Set<Int>): Int? =
        lines.indices.firstOrNull { it !in tried && lines[it].episodes.isNotEmpty() }

    fun sourcesToTry(
        sources: List<Movie>,
        currentKey: String,
        tried: Set<String>
    ): List<Movie> = sources
        .filter { it.sourceKey.isNotBlank() && it.sourceKey != currentKey }
        .filter { it.sourceKey !in tried }
        .distinctBy { it.sourceKey }

    /** HTTP 403/404/410/451 属于明确拒收或资源不存在，不应浪费时间反复退避重试。 */
    fun isPermanentHttpFailure(responseCode: Int): Boolean =
        responseCode == 403 || responseCode == 404 || responseCode == 410 || responseCode == 451

    private val rawProtocolLine = Regex("^[a-z0-9_-]{2,14}(?:m3u8|zy|yun|mp4|hls|vip)$", RegexOption.IGNORE_CASE)

    /** 过滤 ffm3u8 / lzm3u8 / dyttm3u8 / 360zy 等内部采集协议码，返回可读线路名。 */
    fun friendlyLineName(
        sourceName: String,
        lineName: String,
        lineIndex: Int = 0,
        totalLines: Int = 1
    ): String {
        val raw = lineName.trim()
        val src = sourceName.trim()
        val isRawCode = raw.isEmpty() || rawProtocolLine.matches(raw)
        if (!isRawCode) return raw
        return when {
            src.isNotBlank() && totalLines > 1 -> "$src · 线路 ${lineIndex + 1}"
            src.isNotBlank() -> src
            totalLines > 1 -> "线路 ${lineIndex + 1}"
            else -> "默认线路"
        }
    }
}
