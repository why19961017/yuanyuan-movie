package com.yuanyuan.movie.data

import java.util.Locale

enum class SuggestionOrigin(val tag: String, val priority: Int) {
    HISTORY("历史", 0),
    FAVORITE("收藏", 1),
    WATCHED("看过", 2),
    LIBRARY("片库", 3),
    HOT("热榜", 4),
    ACTOR("演员", 5),
    REMOTE("片源", 6),
    DIRECT("搜索", 7)
}

data class SearchSuggestion(
    val title: String,
    val origin: SuggestionOrigin,
    val meta: String = ""
)

/**
 * 搜索联想引擎：
 * 1. 本地即时联想（0ms 网络）：聚合搜索历史、收藏、观看历史、首页/热榜/新片缓存片名与演员；
 * 2. 防抖线上联想：轻量查询前 3 个启用片源的 ac=list 接口，并带 5 分钟内存 LRU 缓存。
 */
object SearchSuggester {

    private const val MAX_CACHE = 48
    private const val CACHE_TTL_MS = 5 * 60 * 1000L

    private val noise = Regex("[\\s·:：!！?？,，.。\\-—_\\[\\]（）()【】'\"‘’“”《》]+")
    private val actorSplit = Regex("[,，/、;；|]+")
    private val emptyActors = setOf("未知", "暂无", "暂无资料", "内详", "不详", "佚名", "无", "unknown", "none", "na", "n/a")

    private data class CachedRemote(val savedAt: Long, val items: List<SearchSuggestion>)

    private val remoteCache = object : LinkedHashMap<String, CachedRemote>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedRemote>?): Boolean =
            size > MAX_CACHE
    }

    private data class Scored(
        val suggestion: SearchSuggestion,
        val tier: Int,
        val boost: Int
    )

    internal fun normalize(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(noise, "")

    internal fun matchTier(title: String, rawQuery: String, normQuery: String): Int? {
        val raw = title.trim()
        if (raw.isEmpty() || rawQuery.isEmpty()) return null
        val normTitle = normalize(raw)
        if (raw.equals(rawQuery, ignoreCase = true) || (normQuery.isNotEmpty() && normTitle == normQuery)) return 0
        if (raw.startsWith(rawQuery, ignoreCase = true)) return 1
        if (normQuery.isNotEmpty() && normTitle.startsWith(normQuery)) return 2
        if (raw.contains(rawQuery, ignoreCase = true)) return 3
        if (normQuery.isNotEmpty() && normTitle.contains(normQuery)) return 4
        return null
    }

    fun localSuggestions(query: String, limit: Int = 12): List<SearchSuggestion> {
        val rawQuery = query.trim()
        if (rawQuery.isEmpty()) return emptyList()
        val normQuery = normalize(rawQuery)
        val best = LinkedHashMap<String, Scored>()

        fun offer(title: String, origin: SuggestionOrigin, meta: String = "", boost: Int = 0, type: String = "") {
            val clean = title.trim()
            if (clean.isEmpty() || CmsApi.isAdult(clean, type)) return
            val tier = matchTier(clean, rawQuery, normQuery) ?: return
            val key = normalize(clean).ifBlank { clean.lowercase(Locale.ROOT) }
            val current = best[key]
            val candidate = Scored(SearchSuggestion(clean, origin, meta), tier, boost)
            if (current == null) {
                best[key] = candidate
            } else {
                best[key] = pickBetter(current, candidate)
            }
        }

        // 1. 搜索历史（最近优先）
        val history = runCatching { Prefs.searchHistory().reversed() }.getOrDefault(emptyList())
        history.forEachIndexed { index, keyword ->
            offer(keyword, SuggestionOrigin.HISTORY, boost = (history.size - index).coerceAtLeast(1))
        }

        // 2. 我的收藏
        val favorites = runCatching { Db.favorites() }.getOrDefault(emptyList())
        favorites.forEachIndexed { index, movie ->
            val meta = listOf(movie.year, movie.type).filter { it.isNotBlank() }.joinToString(" · ")
            offer(movie.name, SuggestionOrigin.FAVORITE, meta = meta, boost = (favorites.size - index), type = movie.type)
        }

        // 3. 观看历史
        val watched = runCatching { Db.history(60) }.getOrDefault(emptyList())
        watched.forEachIndexed { index, entry ->
            val ep = entry.episodeName.ifBlank { "第${entry.episodeIndex + 1}集" }
            val meta = listOf(ep, entry.movie.type).filter { it.isNotBlank() }.joinToString(" · ")
            offer(
                entry.movie.name,
                SuggestionOrigin.WATCHED,
                meta = meta,
                boost = (watched.size - index),
                type = entry.movie.type
            )
        }

        // 4. 本地缓存片库（首页缓存、电影预览、B站榜、院线新片）+ 演员联想
        val cachedFeed = runCatching { HomeCacheStore.read()?.feed }.getOrNull()
        val groups = ArrayList<MovieGroup>()
        if (cachedFeed != null) {
            groups.addAll(cachedFeed.items)
            cachedFeed.rails.forEach { groups.addAll(it.items) }
        }
        runCatching { HomeCacheStore.moviePreviewItems() }.getOrNull()?.let(groups::addAll)
        runCatching { BiliRankCache.items() }.getOrNull()?.let(groups::addAll)
        runCatching { BiliRankCache.progressItems() }.getOrNull()?.let(groups::addAll)
        runCatching { PremiereCatalog.cached().items }.getOrNull()?.let(groups::addAll)

        val seenActors = HashSet<String>()
        for (group in groups) {
            val movie = group.movie
            if (CmsApi.isAdult(group.name, movie.type)) continue
            val meta = listOfNotNull(
                movie.year.takeIf { it.isNotBlank() },
                movie.type.takeIf { it.isNotBlank() },
                group.sourceCount.takeIf { it > 1 }?.let { "${it}源" }
            ).joinToString(" · ")
            val boost = group.sourceCount * 10 + (movie.year.toIntOrNull()?.coerceIn(1900, 2100) ?: 0) / 100
            offer(group.name, SuggestionOrigin.LIBRARY, meta = meta, boost = boost, type = movie.type)

            if (movie.actors.isNotBlank()) {
                movie.actors.split(actorSplit).forEach { rawActor ->
                    val actor = rawActor.trim()
                    val key = actor.lowercase(Locale.ROOT)
                    if (actor.length in 2..20 && key !in emptyActors && seenActors.add(key)) {
                        offer(actor, SuggestionOrigin.ACTOR, meta = "参演《${group.name}》", boost = group.sourceCount)
                    }
                }
            }
        }

        // 5. 公开热榜片名池（零网络，冷启动也能立刻联想）
        val hotEntries = ArrayList<PlatformRankStore.Entry>()
        runCatching { PlatformLiveRank.cachedEntries() }.getOrNull()?.let(hotEntries::addAll)
        hotEntries.addAll(PlatformRankStore.entries)
        runCatching { PlatformLiveRank.cachedBilibiliEntries() }.getOrNull()?.let(hotEntries::addAll)
        hotEntries.addAll(PlatformLiveRank.fallbackBilibiliEntries)
        hotEntries.forEachIndexed { index, entry ->
            val rankBoost = (300 - entry.order).coerceAtLeast(1) + entry.platforms.size * 20 - index / 10
            offer(entry.name, SuggestionOrigin.HOT, meta = "热榜推荐", boost = rankBoost)
        }

        return rank(best.values, limit)
    }

    suspend fun remoteSuggestions(query: String, limit: Int = 10): List<SearchSuggestion> {
        val rawQuery = query.trim()
        if (rawQuery.isEmpty()) return emptyList()
        val sources = runCatching { Prefs.enabledSources() }.getOrDefault(emptyList())
        if (sources.isEmpty()) return emptyList()

        val cacheKey = "${HomeCacheStore.currentSourceSignature()}|${rawQuery.lowercase(Locale.ROOT)}"
        val now = System.currentTimeMillis()
        synchronized(remoteCache) {
            remoteCache[cacheKey]?.takeIf { now - it.savedAt <= CACHE_TTL_MS }?.let { return it.items }
        }

        val hits = CmsApi.suggestTitles(rawQuery, sources = sources, limit = limit)
        val normQuery = normalize(rawQuery)
        val mapped = hits.mapNotNull { hit ->
            val title = hit.name.trim()
            if (title.isEmpty() || CmsApi.isAdult(title, hit.type)) return@mapNotNull null
            val meta = listOf(hit.year, hit.type, hit.remarks)
                .filter { it.isNotBlank() }
                .take(2)
                .joinToString(" · ")
            val tier = matchTier(title, rawQuery, normQuery) ?: 5
            Scored(SearchSuggestion(title, SuggestionOrigin.REMOTE, meta), tier, boost = 0)
        }
        val ranked = rank(mapped, limit)
        if (ranked.isNotEmpty()) {
            synchronized(remoteCache) {
                remoteCache[cacheKey] = CachedRemote(now, ranked)
            }
        }
        return ranked
    }

    fun merge(
        query: String,
        local: List<SearchSuggestion>,
        remote: List<SearchSuggestion>,
        limit: Int = 12
    ): List<SearchSuggestion> {
        val rawQuery = query.trim()
        if (rawQuery.isEmpty()) return emptyList()
        val normQuery = normalize(rawQuery)
        val merged = LinkedHashMap<String, Scored>()

        fun addAll(items: List<SearchSuggestion>, baseBoost: Int) {
            items.forEachIndexed { index, item ->
                val key = normalize(item.title).ifBlank { item.title.lowercase(Locale.ROOT) }
                val tier = matchTier(item.title, rawQuery, normQuery) ?: 5
                val candidate = Scored(item, tier, boost = baseBoost + (items.size - index))
                val existing = merged[key]
                merged[key] = if (existing == null) candidate else pickBetter(existing, candidate)
            }
        }

        addAll(local, baseBoost = 100)
        addAll(remote, baseBoost = 0)
        return rank(merged.values, limit)
    }

    internal fun clearCache() {
        synchronized(remoteCache) {
            remoteCache.clear()
        }
    }

    private fun pickBetter(a: Scored, b: Scored): Scored {
        val aWins = when {
            a.tier != b.tier -> a.tier < b.tier
            a.suggestion.origin.priority != b.suggestion.origin.priority ->
                a.suggestion.origin.priority < b.suggestion.origin.priority
            else -> a.boost >= b.boost
        }
        val winner = if (aWins) a else b
        val loser = if (aWins) b else a
        return if (winner.suggestion.meta.isBlank() && loser.suggestion.meta.isNotBlank()) {
            winner.copy(suggestion = winner.suggestion.copy(meta = loser.suggestion.meta))
        } else winner
    }

    private fun rank(items: Collection<Scored>, limit: Int): List<SearchSuggestion> =
        items.sortedWith(
            compareBy<Scored> { it.tier }
                .thenBy { it.suggestion.origin.priority }
                .thenByDescending { it.boost }
                .thenBy { it.suggestion.title.length }
        ).take(limit).map { it.suggestion }
}
