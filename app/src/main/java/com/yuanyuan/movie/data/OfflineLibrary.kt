package com.yuanyuan.movie.data

import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import com.yuanyuan.movie.ui.PlaybackFallback

@UnstableApi
internal object OfflineLibrary {
    data class EpisodeEntry(
        val label: OfflineDownloads.Label, val at: Long, val download: Download? = null,
        val preparation: OfflinePreparations.Entry? = null
    ) {
        val id: String get() = download?.request?.id ?: "prep:" + checkNotNull(preparation).id
        val completed: Boolean get() = download?.state == Download.STATE_COMPLETED
        val deletable: Boolean get() = download?.state != Download.STATE_REMOVING
    }

    data class Work(val key: String, val title: String, val episodes: List<EpisodeEntry>, val series: Boolean)

    fun preparationKey(label: OfflineDownloads.Label): String =
        archiveKey(label, label.episode) + "|" + episodeKey(label.episode)

    fun episodeKey(name: String): String =
        PlaybackFallback.episodeNumber(name)?.toString() ?: name.trim().lowercase()

    fun works(
        downloads: List<Download>, pending: List<OfflinePreparations.Entry>,
        resolvedSizes: Map<String, Pair<Int, Int>> = emptyMap()
    ): List<Work> {
        val entries = downloads.map {
            val label = OfflineDownloads.label(it.request)
            val size = resolvedSizes[it.request.id]
            EpisodeEntry(
                if (label.width <= 0 && size != null) label.copy(width = size.first, height = size.second) else label,
                it.startTimeMs, download = it
            )
        } + pending.map { EpisodeEntry(it.label, it.at, preparation = it) }
        return entries.groupBy { archiveKey(it.label, it.id) }
            .map { (key, items) -> work(key, items) }
            .sortedByDescending { it.episodes.maxOf(EpisodeEntry::at) }
    }

    private fun work(key: String, items: List<EpisodeEntry>): Work {
        val latest = items.maxBy { it.at }.label
        val title = Movie(name = latest.title, year = latest.year).canonicalName
        val ordered = items.sortedWith(compareBy<EpisodeEntry> {
            PlaybackFallback.episodeNumber(it.label.episode) ?: Int.MAX_VALUE
        }.thenBy { it.label.episode }.thenByDescending { it.completed }.thenByDescending { it.label.pixels })
        return Work(key, title, ordered, isSeries(latest))
    }

    /**
     * 新记录直接使用保存下来的作品身份。旧记录只有在豆瓣号可核对时才允许跨集合并；
     * 仅有“同名 + 同年 + 剧集”时每个请求独立成卡，宁可不合也不能把两部作品串在一起删除。
     */
    private fun archiveKey(label: OfflineDownloads.Label, fallbackId: String): String {
        label.workKey?.takeIf { it.isNotBlank() }?.let { return it }
        if (label.doubanId != null) return MovieIdentity.workKey(
            Movie(name = label.title, year = label.year, type = label.type, doubanId = label.doubanId)
        )
        return "legacy:" + fallbackId
    }

    private fun isSeries(label: OfflineDownloads.Label): Boolean {
        label.series?.let { return it }
        val category = CmsApi.categoryOf(label.type)
        if (category == "电影" || label.type.contains("电影")) return false
        return category in setOf("剧集", "短剧", "综艺") ||
            PlaybackFallback.episodeNumber(label.episode) != null
    }

}
