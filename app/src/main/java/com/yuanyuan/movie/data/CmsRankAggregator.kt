package com.yuanyuan.movie.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit

/**
 * 全网平台热榜与 B 站电影榜的片源补搜与排序聚合。
 */
internal object CmsRankAggregator {

    private val rankGate = Semaphore(4)
    /** 首页和榜单页可能同时请求；用同一个锁把补搜串行化，避免两边重复扇出网络。 */
    private val biliSearchMutex = Mutex()
    private val biliSearchGate = Semaphore(6)

    fun biliSearchTitle(name: String): String =
        name.split('：', ':', '·', limit = 2).first()
            .trim().trimEnd('！', '!', '？', '?').ifBlank { name }

    /**
     * 平台榜只给片名，首页最新页不一定收录。对缺失片名做小范围补搜：
     * 先查量子/暴风/无尽等覆盖面大的源，命中一条即可上榜；详情页再按需补全多源。
     * 这是一个异步增强步骤，不阻塞首页首屏。
     */
    suspend fun enrichPlatformRank(
        feed: HomeFeed,
        sourceEntries: List<PlatformRankStore.Entry>,
        limit: Int = 30
    ): HomeFeed {
        if (feed.items.isEmpty() || sourceEntries.isEmpty()) return feed
        val basePicks = PlatformRankStore.pick(feed.items, sourceEntries)
        val covered = basePicks.map { PlatformRankStore.normalizeTitle(it.name) }.toSet()
        val missing = sourceEntries
            .filter { PlatformRankStore.normalizeTitle(it.name) !in covered }
        if (missing.isEmpty()) return applyPlatformRank(feed, sourceEntries, limit = limit)

        val allSources = rankSearchSources()
        if (allSources.isEmpty()) return applyPlatformRank(feed, sourceEntries, limit = limit)

        // 第一轮：量子/暴风/无尽这三个覆盖面最大的源，先快速补齐大部分条目。
        val found = searchRankMissing(missing, allSources.take(3))
        val stillMissing = missing.filter { entry ->
            val entryKey = PlatformRankStore.normalizeTitle(entry.name)
            found.none { group ->
                val groupKey = PlatformRankStore.normalizeTitle(group.name)
                groupKey == entryKey ||
                    (groupKey.length >= 4 && entryKey.length >= 4 &&
                        groupKey.startsWith(entryKey) &&
                        groupKey.removePrefix(entryKey).all { it.isDigit() })
            }
        }
        // 第二轮：第一轮没找到的，再逐个查剩余启用源；只有全部源都查不到才放弃。
        val foundMore = if (stillMissing.isEmpty()) {
            emptyList()
        } else {
            searchRankMissing(stillMissing, allSources.drop(3))
        }
        val allFound = (found + foundMore).distinctBy { it.catalogKey }
        if (allFound.isEmpty()) return applyPlatformRank(feed, sourceEntries, limit = limit)
        val mergedItems = (feed.items + allFound).distinctBy { it.catalogKey }
        return applyPlatformRank(feed.copy(items = mergedItems), sourceEntries, limit = limit)
    }

    private suspend fun searchRankMissing(
        entries: List<PlatformRankStore.Entry>, sources: List<Source>
    ): List<MovieGroup> = coroutineScope {
        if (sources.isEmpty()) return@coroutineScope emptyList()
        entries.map { entry ->
            async(Dispatchers.IO) {
                rankGate.withPermit {
                    val keyword = rankSearchTitle(entry.name)
                    for (source in sources) {
                        currentCoroutineContext().ensureActive()
                        val results = CmsCatalogApi.searchSource(
                            source, keyword, pages = 1,
                            timeoutMillis = 3_000, attempts = 1, trackRankHealth = true
                        )
                        val hit = results.firstOrNull { rankTitleMatches(it, entry.name) }
                        if (hit != null) return@withPermit MovieGroup(hit, listOf(hit))
                    }
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    /**
     * B 站榜补搜专用源顺序。实测电影天堂、量子、暴风的覆盖最高且响应快，
     * 先用这三个，仍没找到才用 360；不再把 12 个源全部串一遍，
     * 避免一个片名卡在多个 6 秒超时源上一分钟以上。
     */
    private fun biliRankSources(): List<Source> {
        val preferred = listOf("dyttzy", "lzzy", "bfzy", "360zy")
        return Prefs.enabledSources()
            .sortedBy { preferred.indexOf(it.key).takeIf { index -> index >= 0 } ?: preferred.size }
            .filter { RankSourceHealth.available(it.key) }
            .take(4)
    }

    fun rankSearchSources(): List<Source> {
        val enabled = Prefs.enabledSources()
        val preferredKeys = listOf("lzzy", "bfzy", "wjzy", "ffzy", "dyttzy")
        val preferred = preferredKeys.mapNotNull { key -> enabled.firstOrNull { it.key == key } }
        return (preferred + enabled.filter { it.key !in preferredKeys })
            .distinctBy { it.key }
    }

    private fun rankSearchTitle(name: String): String =
        name.replace(Regex("[\\s·:：!！?？,，.。\\-—_\\[\\]（）()【】]"), "").trim()

    private fun rankTitleMatches(movie: Movie, entryName: String): Boolean {
        val movieKey = PlatformRankStore.normalizeTitle(movie.name)
        val entryKey = PlatformRankStore.normalizeTitle(entryName)
        if (movieKey == entryKey) return true
        return PlatformRankStore.normalizeTitle(movie.identityTitle) == entryKey
    }

    fun applyPlatformRank(
        feed: HomeFeed,
        sourceEntries: List<PlatformRankStore.Entry>,
        subtitleAt: Long = System.currentTimeMillis(),
        limit: Int = 30
    ): HomeFeed {
        if (feed.items.isEmpty()) return feed
        val picks = PlatformRankStore.pick(feed.items, sourceEntries, limit = limit)
        if (picks.size < 3) return feed
        val rail = Rail("电影", "全网热榜", PlatformRankStore.subtitle(subtitleAt, live = true), picks)
        val rails = feed.rails.toMutableList()
        val index = rails.indexOfFirst { it.key == "电影" }
        if (index >= 0) rails[index] = rail else rails.add(0, rail)
        val hero = picks.filter { it.movie.pic.isNotBlank() }.ifEmpty {
            feed.hero.filter { it.movie.pic.isNotBlank() }
        }.take(6)
        return feed.copy(rails = rails, hero = hero)
    }

    /** 首页单独 B 站 rail 用：只拿 B 站榜片名，经补搜后仍只返回有 CMS 片源的影片。 */
    suspend fun bilibiliRankItems(
        entries: List<PlatformRankStore.Entry>,
        cachedItems: List<MovieGroup> = emptyList(),
        onProgress: ((List<MovieGroup>) -> Unit)? = null
    ): List<MovieGroup> {
        val feed = HomeCacheStore.read()?.feed ?: HomeFeed()
        return bilibiliRankItems(feed, entries, cachedItems, onProgress)
    }

    suspend fun bilibiliRankItems(
        feed: HomeFeed,
        entries: List<PlatformRankStore.Entry>,
        cachedItems: List<MovieGroup> = emptyList(),
        onProgress: ((List<MovieGroup>) -> Unit)? = null
    ): List<MovieGroup> = biliSearchMutex.withLock {
        bilibiliRankItemsLocked(feed, entries, cachedItems, onProgress)
    }

    private suspend fun bilibiliRankItemsLocked(
        feed: HomeFeed,
        entries: List<PlatformRankStore.Entry>,
        requestedCached: List<MovieGroup>,
        onProgress: ((List<MovieGroup>) -> Unit)?
    ): List<MovieGroup> = coroutineScope {
        val candidates = BiliRankCache.activeItems(requestedCached + feed.items) +
            BiliRankCache.items() + BiliRankCache.progressItems()
        val initial = bilibiliPreview(entries, candidates)
        onProgress?.invoke(initial)
        val known = initial.map { PlatformRankStore.normalizeTitle(it.name) }.toSet()
        val allTitles = entries.map { PlatformRankStore.normalizeTitle(it.name) }.toSet()
        val records = candidates.flatMap { it.sources }.distinct()
        val missing = entries.filter { entry ->
            PlatformRankStore.normalizeTitle(entry.name) !in known && biliWorks(entry, allTitles, records).isEmpty()
        }
        val sources = biliRankSources()
        if (missing.isEmpty() || sources.isEmpty()) return@coroutineScope initial
        val ready = initial.toMutableList()
        val publish = Mutex()
        missing.map { entry ->
            async {
                val group = biliSearchGate.withPermit { findBiliMovie(entry, sources, allTitles) } ?: return@async
                publish.withLock {
                    ready.add(group)
                    onProgress?.invoke(ready.sortedBy { it.rank })
                }
            }
        }.awaitAll()
        ready.sortedBy { it.rank }
    }

    private suspend fun findBiliMovie(
        entry: PlatformRankStore.Entry, sources: List<Source>, rankedTitles: Set<String>
    ): MovieGroup? {
        val keyword = biliSearchTitle(entry.name)
        for (source in sources) {
            if (!RankSourceHealth.available(source.key)) continue
            val items = CmsCatalogApi.searchSource(
                source, keyword, pages = 1, timeoutMillis = 2_000, attempts = 1, trackRankHealth = true
            )
            val works = biliWorks(entry, rankedTitles, items)
            if (works.isNotEmpty()) return works.singleOrNull()?.let { biliGroup(entry, it) }
        }
        return null
    }

    fun biliFeature(movie: Movie): Boolean = movie.episodic != true && movie.clipKind == null &&
        movie.mediaKind !in setOf("剧集", "短剧", "综艺")

    private fun biliWorks(entry: PlatformRankStore.Entry, rankedTitles: Set<String>, records: List<Movie>): List<List<Movie>> {
        val title = PlatformRankStore.normalizeTitle(entry.name)
        val matching = records.filter { movie ->
            biliFeature(movie) && (PlatformRankStore.normalizeTitle(movie.matchName) == title ||
                PlatformRankStore.normalizeTitle(movie.matchName) !in rankedTitles && rankTitleMatches(movie, entry.name))
        }
        return MovieIdentity.partition(matching.distinct())
    }

    private fun biliGroup(entry: PlatformRankStore.Entry, records: List<Movie>): MovieGroup =
        CmsParser.group(records, preferHighResSource = false).let { group ->
            group.copy(movie = group.movie.copy(name = entry.name), rank = entry.order)
        }

    /** 首屏只使用已取得的片源记录，无法区分的同名作品不进入电影榜。 */
    fun bilibiliPreview(
        entries: List<PlatformRankStore.Entry>,
        candidates: List<MovieGroup>
    ): List<MovieGroup> {
        val rankedTitles = entries.mapTo(HashSet()) { PlatformRankStore.normalizeTitle(it.name) }
        val records = candidates.flatMap { it.sources }.distinct()
        return entries.mapNotNull { entry ->
            biliWorks(entry, rankedTitles, records).singleOrNull()?.let { biliGroup(entry, it) }
        }.sortedBy { it.rank ?: Int.MAX_VALUE }
    }

    fun withBilibiliRail(feed: HomeFeed, rail: Rail): HomeFeed {
        val rails = feed.rails.toMutableList()
        val existing = rails.indexOfFirst { it.key == "bilibili" }
        if (existing >= 0) {
            rails[existing] = rail
        } else {
            val movieIndex = rails.indexOfFirst { it.key == "电影" }
            rails.add(if (movieIndex >= 0) movieIndex + 1 else 0, rail)
        }
        return feed.copy(rails = rails)
    }
}
