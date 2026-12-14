package com.yuanyuan.movie.ui.home

import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.MovieIdentity
import com.yuanyuan.movie.data.PlatformLiveRank
import com.yuanyuan.movie.data.PremiereCatalog
import com.yuanyuan.movie.data.Rail
import com.yuanyuan.movie.ui.PosterAdapter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 首页榜单与观影历史仓库：负责继续观看历史、院线新片/B 站榜单触发刷新与三平台实时热榜合并。
 */
internal class HomeRankRepository {

    data class HistorySnapshot(
        val groups: List<MovieGroup>,
        val overlays: Map<String, PosterAdapter.WatchOverlay>
    )

    suspend fun loadHistory(limit: Int = 10): HistorySnapshot = withContext(Dispatchers.IO) {
        val entries = Db.history(limit).filterNot { it.finished }.distinctBy { MovieIdentity.workKey(it.movie) }
        val items = entries.map { MovieGroup(it.movie, listOf(it.movie)) }
        val overlays = entries.associate { entry ->
            val ep = entry.episodeName.ifBlank { "第${entry.episodeIndex + 1}集" }
            val pct = (entry.progress * 100).toInt().coerceIn(0, 100)
            val label = if (entry.finished) "$ep · 已看完" else "看到 $ep · $pct%"
            val progress = if (entry.finished) 100 else pct.coerceAtLeast(4)
            MovieIdentity.workKey(entry.movie) to PosterAdapter.WatchOverlay(label, progress)
        }
        HistorySnapshot(items, overlays)
    }

    fun triggerExternalRefresh(allGroups: List<MovieGroup>, baseFeed: HomeFeed, force: Boolean) {
        PremiereCatalog.refresh(allGroups, force)
        val seed = baseFeed.rails.firstOrNull { it.key == "bilibili" }?.items.orEmpty()
        BiliRankSync.refresh(baseFeed.items, seed, force)
    }

    suspend fun refreshPlatformLiveRank(baseFeed: HomeFeed, force: Boolean): Rail? =
        withContext(Dispatchers.IO) {
            val entries = PlatformLiveRank.refreshIfStale(force = force) ?: return@withContext null
            CmsApi.enrichPlatformRank(baseFeed, entries).rails.firstOrNull { it.key == "电影" }
        }

    fun mergeRail(base: HomeFeed, rail: Rail): HomeFeed? {
        val rails = base.rails.toMutableList()
        val index = rails.indexOfFirst { it.key == rail.key }
        if (index >= 0) {
            if (rails[index] == rail) return null
            rails[index] = rail
        } else {
            val insertAt = if (rail.key == "bilibili") {
                (rails.indexOfFirst { it.key == "电影" } + 1).coerceAtLeast(0)
            } else {
                rails.size
            }
            rails.add(insertAt, rail)
        }
        return base.copy(rails = rails)
    }
}
