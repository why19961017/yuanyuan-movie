package com.yuanyuan.movie.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 首页和榜单页共享更新，离开一个页面后仍可接着使用同一批结果。 */
internal object BiliRankSync {
    data class Snapshot(
        val signature: String,
        val items: List<MovieGroup>,
        val total: Int,
        val at: Long,
        val loading: Boolean
    ) {
        val subtitle: String get() {
            val count = if (total > 0) "可播 ${items.size}/$total 部" else "可播 ${items.size} 部"
            return when {
                loading && items.isEmpty() -> "正在加载榜单…"
                loading -> "$count · 正在更新"
                items.isEmpty() -> "暂未找到可播影片，下拉重试"
                at == 0L || System.currentTimeMillis() - at > PlatformLiveRank.BILI_FRESH_MS -> "$count · 缓存榜单"
                else -> count
            }
        }

        fun rail() = Rail("bilibili", "B站电影榜", subtitle, items)
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val updates = MutableStateFlow<Snapshot?>(null)
    val state = updates.asStateFlow()
    private var job: Job? = null
    private var signature: String? = null
    private var revision = 0
    private var startedAt = 0L

    fun isCurrent(snapshot: Snapshot): Boolean = snapshot.signature == HomeCacheStore.currentSourceSignature()

    fun cached(candidates: List<MovieGroup> = emptyList(), seed: List<MovieGroup> = emptyList()): Snapshot {
        val signature = HomeCacheStore.currentSourceSignature()
        val running = state.value?.takeIf { it.signature == signature }
        if (running != null && running.items.isNotEmpty() && running.items.size >= seed.size) return running
        val complete = BiliRankCache.items()
        val progress = if (complete.isEmpty()) BiliRankCache.progressItems() else emptyList()
        val entries = PlatformLiveRank.cachedBilibiliEntries() ?: PlatformLiveRank.fallbackBilibiliEntries
        val local = BiliRankCache.activeItems(candidates)
        val saved = listOf(complete, progress, BiliRankCache.activeItems(seed)).maxBy { it.size }
        val best = if (saved.isEmpty()) CmsApi.bilibiliPreview(entries, local) else {
            val savedEntries = saved.mapIndexed { index, item ->
                PlatformRankStore.Entry(item.name, listOf("bilibili"), item.rank ?: index + 1)
            }
            CmsApi.bilibiliPreview(savedEntries, saved + local)
        }
        val total = BiliRankCache.total().takeIf { complete.isNotEmpty() && it > 0 }
            ?: BiliRankCache.progressTotal().takeIf { progress.isNotEmpty() && it > 0 }
            ?: maxOf(best.size, entries.size)
        return Snapshot(signature, best, total, PlatformLiveRank.cachedBilibiliAt(), running?.loading ?: true)
    }

    @Synchronized fun refresh(
        candidates: List<MovieGroup> = emptyList(), seed: List<MovieGroup> = emptyList(), force: Boolean = false
    ) {
        val currentSignature = HomeCacheStore.currentSourceSignature()
        val sameSources = signature == currentSignature
        if (sameSources && job?.isActive == true) return
        val now = System.nanoTime()
        if (sameSources && !force && now - startedAt < 30_000_000_000L) return
        job?.cancel()
        signature = currentSignature
        startedAt = now
        val token = ++revision
        job = scope.launch {
            val local = candidates.ifEmpty { HomeCacheStore.read()?.feed?.items.orEmpty() }
            var shown = cached(local, seed).copy(loading = true)
            publish(token, shown)
            try {
                val savedAt = BiliRankCache.at()
                val rankAt = PlatformLiveRank.cachedBilibiliAt()
                val recent = rankAt > 0L && savedAt >= rankAt &&
                    System.currentTimeMillis() - rankAt <= PlatformLiveRank.BILI_FRESH_MS
                if (!force && recent && BiliRankCache.isComplete(shown.items, shown.total)) return@launch
                if (force) RankSourceHealth.reset()
                val live = PlatformLiveRank.refreshBilibiliIfStale(force)
                val entries = live ?: PlatformLiveRank.fallbackBilibiliEntries
                val at = if (live != null) PlatformLiveRank.cachedBilibiliAt() else 0L
                var partial = emptyList<MovieGroup>()
                var savedCount = 0
                val result = withTimeoutOrNull(75_000) {
                    CmsApi.bilibiliRankItems(HomeFeed(items = local), entries, shown.items) { matched ->
                        partial = matched
                        if (matched.size >= shown.items.size) {
                            shown = Snapshot(currentSignature, matched, entries.size, at, loading = true)
                            publish(token, shown)
                            if (matched.isNotEmpty() && (savedCount == 0 || matched.size >= savedCount + 8)) {
                                persistProgress(token, matched, entries.size)
                                savedCount = matched.size
                            }
                        }
                    }
                }
                if (result != null && at > 0L && result.isNotEmpty() && result.size >= shown.items.size &&
                    entries.size >= shown.total && BiliRankCache.isComplete(result, entries.size)
                ) {
                    shown = Snapshot(currentSignature, result, entries.size, at, loading = true)
                    synchronized(this@BiliRankSync) {
                        if (revision == token && isCurrent(shown)) BiliRankCache.save(result, entries.size, at)
                    }
                } else if (partial.isNotEmpty() && partial.size >= shown.items.size) {
                    persistProgress(token, partial, entries.size)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 首页和榜单页继续显示已经找到的影片。
            } finally {
                publish(token, shown.copy(loading = false))
            }
        }
    }

    @Synchronized fun clear() {
        revision++
        job?.cancel()
        job = null
        signature = null
        updates.value = null
    }

    @Synchronized private fun publish(token: Int, snapshot: Snapshot) {
        if (revision == token && isCurrent(snapshot)) updates.value = snapshot
    }

    @Synchronized private fun persistProgress(token: Int, items: List<MovieGroup>, total: Int) {
        if (revision == token && signature == HomeCacheStore.currentSourceSignature()) BiliRankCache.saveProgress(items, total)
    }
}
