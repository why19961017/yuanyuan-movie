package com.yuanyuan.movie.ui.home

import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.MovieGroup
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 首页主数据与缓存仓库：封装本地首页快照读写、首屏网络加载、B 站缓存拼接与同片源预热。
 */
internal class HomeFeedRepository {

    suspend fun readCached(): HomeCacheStore.CachedHome? = withContext(Dispatchers.IO) {
        HomeCacheStore.read()
    }

    fun isFresh(cached: HomeCacheStore.CachedHome): Boolean = HomeCacheStore.isFresh(cached)

    fun currentSourceSignature(): String = HomeCacheStore.currentSourceSignature()

    fun isStale(homeLoaded: Boolean, sourceSignature: String?, savedAt: Long): Boolean =
        !homeLoaded ||
            sourceSignature != HomeCacheStore.currentSourceSignature() ||
            System.currentTimeMillis() - savedAt !in 0..HomeCacheStore.FRESH_AGE_MS

    fun beginRequest() = HomeCacheStore.beginRequest()
    fun accepts(request: HomeCacheStore.Request) = HomeCacheStore.accepts(request)

    fun partial(feed: HomeFeed) = com.yuanyuan.movie.data.Prefs.enabledSources().any {
        !feed.firstPages.containsKey(it.key)
    }

    suspend fun save(request: HomeCacheStore.Request, feed: HomeFeed, at: Long) =
        withContext(Dispatchers.IO) { HomeCacheStore.commit(request, feed, at) }

    fun withCachedBili(base: HomeFeed, previous: List<MovieGroup> = emptyList()): HomeFeed {
        val existing = base.rails.firstOrNull { it.key == "bilibili" }?.items.orEmpty()
        val seed = if (existing.size >= previous.size) existing else previous
        return CmsApi.withBilibiliRail(base, BiliRankSync.cached(base.items, seed).rail())
    }

    fun applyLatestBiliRail(result: HomeFeed): HomeFeed {
        val latestBili = BiliRankSync.state.value?.takeIf { BiliRankSync.isCurrent(it) }
        val resultBiliSize = result.rails.firstOrNull { it.key == "bilibili" }?.items?.size ?: 0
        return if (latestBili != null && latestBili.items.size >= resultBiliSize) {
            CmsApi.withBilibiliRail(result, latestBili.rail())
        } else result
    }

    suspend fun loadFirstPage(onPartial: suspend (HomeFeed) -> Unit): HomeFeed =
        withContext(Dispatchers.IO) {
            CmsApi.loadHome(1) { partial ->
                onPartial(partial)
            }
        }

    suspend fun prewarmSources(seeds: List<MovieGroup>, limit: Int = 3) = withContext(Dispatchers.IO) {
        CmsApi.prewarmSources(seeds, limit = limit)
    }

    fun publishMoviePreview(sourceSignature: String, groups: Collection<MovieGroup>) {
        HomeCacheStore.publishMoviePreview(sourceSignature, groups)
    }

    fun moviePreviewItems(): List<MovieGroup> = HomeCacheStore.moviePreviewItems()
}
