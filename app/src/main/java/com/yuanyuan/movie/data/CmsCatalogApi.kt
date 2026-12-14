package com.yuanyuan.movie.data

import com.yuanyuan.movie.data.CmsParser.readDoubanId
import com.yuanyuan.movie.data.CmsParser.readDoubanScore
import com.yuanyuan.movie.data.CmsParser.readEpisodeTotal
import com.yuanyuan.movie.data.CmsParser.str
import com.yuanyuan.movie.data.CmsParser.toMovie
import com.yuanyuan.movie.ui.Posters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Apple CMS 首页聚合、分页目录、分类缓存、多源搜索联想与详情补全。
 */
internal object CmsCatalogApi {

    private data class CachedTypes(val types: CatalogTypes, val savedAt: Long)
    private val typeCache = ConcurrentHashMap<String, CachedTypes>()
    private val enrichLocks = Array(16) { Mutex() }

    suspend fun loadHome(page: Int = 1, onProgress: (suspend (HomeFeed) -> Unit)? = null): HomeFeed {
        if (page > 1) return loadMore(page)
        return coroutineScope {
            val sources = Prefs.enabledSources()
            if (sources.isEmpty()) return@coroutineScope HomeFeed()
            val partial = ArrayList<Movie>()
            val firstPages = ConcurrentHashMap<String, Boolean>()
            val progressLock = Mutex()
            var lastProgressAt = 0L
            suspend fun publish(items: List<Movie>) {
                if (onProgress == null || items.isEmpty()) return
                progressLock.withLock {
                    partial.addAll(items)
                    val now = System.nanoTime() / 1_000_000
                    if (lastProgressAt == 0L || now - lastProgressAt >= 250) {
                        lastProgressAt = now
                        onProgress(homeFeed(partial))
                    }
                }
            }
            val latestJob = async(Dispatchers.IO) {
                CmsHttpClient.awaitWithGrace(sources.map { source ->
                    async(Dispatchers.IO) {
                        val result = withTimeoutOrNull(5_500) { fetchPage(source, 1, timeoutMillis = 5_000) }
                        val items = result?.items.orEmpty()
                        publish(items)
                        if (result != null) firstPages[source.key] = result.hasMore
                        items
                    }
                })
            }
            val movieSource = sources.firstOrNull { it.key == "ffzy" || it.key == "dyttzy" } ?: sources.first()
            val movieJob = async(Dispatchers.IO) {
                val items = withTimeoutOrNull(5_500) { fetchMovieLatest(movieSource) }.orEmpty()
                publish(items)
                items
            }
            val finished = latestJob.await() + movieJob.await()
            progressLock.withLock {
                val home = homeFeed(partial + finished)
                home.copy(
                    firstPages = firstPages.toMap(),
                    hasMore = home.items.isNotEmpty() && sources.any { firstPages[it.key] != false }
                )
            }
        }
    }

    private fun homeFeed(rawMovies: List<Movie>): HomeFeed {
        val cleaned = rawMovies.filterNot { CmsParser.isAdult(it.name, it.type) }
        val groups = CmsParser.groupMovies(cleaned).sortedByDescending { it.latestTime }
        if (groups.isEmpty()) return HomeFeed()

        val rails = ArrayList<Rail>()
        val allMovies = groups.filter { CmsParser.matchesCategory(it, "电影") }
        val movies = allMovies.filterNot(CmsParser::isCommentaryOrClip).ifEmpty { allMovies }
        val cinema = CatalogOrder.RELEASE_YEAR.sort(movies).take(30)
        // 平台公开榜单片名只作为“现有片源”的排序配置；不请求平台接口、不使用平台封面。
        // 匹配到 3 个以上才替换 rail，避免片名对不上时把首页变成空榜。
        val liveEntries = runCatching { PlatformLiveRank.cachedEntries() }.getOrNull()
        val rankEntries = liveEntries ?: PlatformRankStore.entries
        val platformPicks = PlatformRankStore.pick(groups, rankEntries)
        val platformRail = platformPicks.size >= 3
        val railItems = if (platformRail) platformPicks else cinema
        if (railItems.isNotEmpty()) {
            rails.add(
                if (platformRail) {
                    Rail(
                        "电影",
                        "全网热榜",
                        PlatformRankStore.subtitle(
                            at = if (liveEntries != null) PlatformLiveRank.cachedAt() else 0L,
                            live = liveEntries != null
                        ),
                        railItems
                    )
                } else {
                    Rail("电影", "电影", "浏览电影片库", railItems)
                }
            )
        }

        listOf("剧集", "动漫", "综艺").forEach { bucket ->
            val items = groups.filter { CmsParser.matchesCategory(it, bucket) }
            if (items.size >= 3) {
                rails.add(Rail(bucket, bucket, CmsParser.subTitleOf(bucket), items.take(20)))
            }
        }

        // 首图优先用热榜/高多源院线正片，过滤单源「电影解说」与冷门赛事；
        // 若优质候选不足再从全量带图结果补足，避免首屏轮播退化。
        val heroMap = LinkedHashMap<String, MovieGroup>()
        val preferredCinema = cinema.filterNot(CmsParser::isLowQualityHero)
            .sortedWith(compareByDescending<MovieGroup> { it.sourceCount }.thenByDescending { it.releaseYear ?: 0 })
        val primaryPool = (if (platformRail) platformPicks + preferredCinema else preferredCinema + groups)
            .filterNot(CmsParser::isLowQualityHero)
        val fallbackPool = if (platformRail) platformPicks + cinema + groups else cinema + groups
        (primaryPool + fallbackPool).forEach { group ->
            if (group.movie.pic.isNotBlank()) {
                heroMap.putIfAbsent(group.catalogKey, group)
            }
        }
        val heroItems = heroMap.values.take(6)

        return HomeFeed(
            hero = heroItems,
            rails = rails,
            total = groups.size,
            items = groups,
            categories = CmsParser.categoriesOf(groups),
            page = 1,
            hasMore = rawMovies.isNotEmpty()
        )
    }

    /** 首页第 2 页起：只拉每个源的最新页，一次 11 个请求，返回可追加的实时增量。 */
    suspend fun loadMore(page: Int): HomeFeed = coroutineScope {
        val sources = Prefs.enabledSources()
        if (sources.isEmpty()) return@coroutineScope HomeFeed(page = page)
        val responses = sources.map { source ->
            async(Dispatchers.IO) {
                withTimeoutOrNull(8_000) { fetchPage(source, page, timeoutMillis = 7_000) }
            }
        }.awaitAll()
        if (responses.all { it == null }) throw IOException("片源连接失败，请重试")
        val groups = CmsParser.groupMovies(
            responses.filterNotNull().flatMap { it.items }
                .filterNot { CmsParser.isAdult(it.name, it.type) }
        ).sortedByDescending { it.latestTime }
        HomeFeed(
            total = groups.size,
            items = groups,
            categories = CmsParser.categoriesOf(groups),
            page = page,
            hasMore = responses.any { it == null || it.hasMore }
        )
    }

    suspend fun latest(source: Source, pages: Int = 1): List<Movie> =
        fetchLatest(source, pages).filterNot { CmsParser.isAdult(it.name, it.type) }

    suspend fun catalogTypes(source: Source): CatalogTypes {
        val now = System.nanoTime()
        typeCache[source.api]?.takeIf { now - it.savedAt < TimeUnit.MINUTES.toNanos(30) }?.let { return it.types }
        val json = withTimeoutOrNull(3_000) {
            CmsHttpClient.getJson(CmsHttpClient.buildUrl(source.api, "ac=list&pg=1"), 2_500, attempts = 1)
        }
        val entries = (json?.get("class")?.takeIf { it.isJsonArray }?.asJsonArray ?: com.google.gson.JsonArray()).mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val id = obj.str("type_id").toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
            val name = obj.str("type_name").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            CatalogType(id, obj.str("type_pid").toIntOrNull() ?: 0, name)
        }
        val types = CatalogTypes(entries)
        if (entries.isNotEmpty()) typeCache[source.api] = CachedTypes(types, now)
        return types
    }

    private suspend fun fetchMovieLatest(source: Source): List<Movie> = coroutineScope {
        val types = catalogTypes(source)
        types.matching("电影").take(4).map { type ->
            async { catalogPage(source, 1, type, types)?.items.orEmpty().filter { CmsParser.matchesCategory(it, "电影") } }
        }.awaitAll().flatten()
    }

    suspend fun catalogPage(source: Source, page: Int, type: Int?, types: CatalogTypes): CmsApi.SourcePage? =
        withTimeoutOrNull(5_500) { fetchPage(source, page, type, 4_500, types) }

    private suspend fun fetchPage(
        source: Source, page: Int, typeId: Int? = null, timeoutMillis: Long = 0L, types: CatalogTypes? = null
    ): CmsApi.SourcePage? {
        val params = "ac=videolist&pg=" + page + (typeId?.let { "&t=" + it } ?: "")
        val json = CmsHttpClient.getJson(
            CmsHttpClient.buildUrl(source.api, params),
            timeoutMillis,
            attempts = if (types != null) 1 else 2
        ) ?: return null
        val list = json.get("list")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val pageCount = json.str("pagecount").toIntOrNull()?.takeIf { it >= 0 }
        val ids = ArrayList<String>()
        val observed = HashMap<Int, CatalogType>()
        val items = list.mapNotNull { element ->
            if (!element.isJsonObject) return@mapNotNull null
            val row = element.asJsonObject
            var movie = row.toMovie(source)
            if (types != null) {
                if (pageCount == null) ids.add(movie.vodId.ifBlank { movie.name })
                val reportedId = row.str("type_id").toIntOrNull()
                val path = types.lineage(reportedId ?: typeId?.takeIf { movie.type.isBlank() || types.byId[it]?.name == movie.type })
                if (path.isNotEmpty()) movie = movie.copy(
                    type = movie.type.ifBlank { path.first().name },
                    parentType = path.joinToString("/") { it.name }
                )
                if (typeId == null && reportedId != null && reportedId > 0 && movie.type.isNotBlank() &&
                    !CmsParser.isAdult(movie.type, movie.parentType)
                ) {
                    observed[reportedId] = CatalogType(reportedId, row.str("type_id_1").toIntOrNull() ?: 0, movie.type)
                }
            }
            movie.takeIf { it.name.isNotBlank() && !CmsParser.isAdult(it.name, it.type, it.parentType) }
        }
        val returnedPage = json.str("page").toIntOrNull()
        val hasMore = (returnedPage == null || returnedPage >= page) && (pageCount?.let { page < it } ?: (list.size() > 0))
        return CmsApi.SourcePage(items, hasMore, ids, observed.values)
    }

    private suspend fun fetchLatest(source: Source, pages: Int): List<Movie> {
        val out = ArrayList<Movie>()
        for (page in 1..pages) {
            out.addAll(fetchLatestPage(source, page))
        }
        return out
    }

    private suspend fun fetchLatestPage(
        source: Source, page: Int, timeoutMillis: Long = 0L
    ): List<Movie> = fetchPage(source, page, timeoutMillis = timeoutMillis)?.items.orEmpty()

    suspend fun searchSource(
        source: Source,
        keyword: String,
        pages: Int = 2,
        timeoutMillis: Long = 0L,
        attempts: Int = 2,
        trackRankHealth: Boolean = false,
        includeDirectLines: Boolean = false
    ): List<Movie> = searchSourceBatch(
        source, keyword, pages, timeoutMillis, attempts, trackRankHealth, includeDirectLines
    ).items

    /** 轻量级片源搜索联想：走 ac=list 只取片名与基础元信息，低带宽、短超时、不重试。 */
    suspend fun suggestTitles(
        keyword: String,
        sources: List<Source> = Prefs.enabledSources(),
        limit: Int = 10
    ): List<CmsApi.SuggestHit> {
        val trimmed = keyword.trim()
        if (trimmed.isEmpty() || sources.isEmpty()) return emptyList()
        val wd = URLEncoder.encode(trimmed, "UTF-8")
        val picked = sources.take(3)
        val hits = coroutineScope {
            picked.map { source ->
                async(Dispatchers.IO) {
                    val json = try {
                        withTimeoutOrNull(2_500L) {
                            CmsHttpClient.getJson(
                                CmsHttpClient.buildUrl(source.api, "ac=list&wd=$wd&pg=1"),
                                timeoutMillis = 2_200L,
                                attempts = 1
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    } ?: return@async emptyList<CmsApi.SuggestHit>()
                    val list = json.get("list")?.takeIf { it.isJsonArray }?.asJsonArray ?: return@async emptyList()
                    list.mapNotNull { element ->
                        if (!element.isJsonObject) return@mapNotNull null
                        val row = element.asJsonObject
                        val name = row.str("vod_name")
                        val type = row.str("type_name")
                        if (name.isBlank() || CmsParser.isAdult(name, type)) return@mapNotNull null
                        CmsApi.SuggestHit(
                            name = name,
                            type = type,
                            year = row.str("vod_year"),
                            remarks = row.str("vod_remarks")
                        )
                    }
                }
            }.awaitAll().flatten()
        }
        val out = LinkedHashMap<String, CmsApi.SuggestHit>()
        for (hit in hits) {
            val key = PlatformRankStore.normalizeTitle(hit.name).ifBlank { hit.name.lowercase(Locale.ROOT) }
            val existing = out[key]
            if (existing == null) {
                out[key] = hit
            } else {
                out[key] = existing.copy(
                    type = existing.type.ifBlank { hit.type },
                    year = existing.year.ifBlank { hit.year },
                    remarks = existing.remarks.ifBlank { hit.remarks }
                )
            }
            if (out.size >= limit * 2) break
        }
        return out.values.toList()
    }

    suspend fun searchSourceBatch(
        source: Source, keyword: String, pages: Int, timeoutMillis: Long, attempts: Int,
        trackRankHealth: Boolean = false, includeDirectLines: Boolean = false, startPage: Int = 1
    ): CmsApi.SearchBatch {
        val wd = URLEncoder.encode(keyword, "UTF-8")
        val out = ArrayList<Movie>()
        var nextPage: Int? = startPage
        var responded = false
        for (request in 0 until pages) {
            val page = nextPage ?: break
            val json = CmsHttpClient.getJson(
                CmsHttpClient.buildUrl(source.api, "ac=videolist&wd=$wd&pg=$page"),
                timeoutMillis = timeoutMillis,
                attempts = attempts
            ) ?: break
            val list = json.get("list")?.takeIf { it.isJsonArray }?.asJsonArray ?: break
            responded = true
            val pageCount = json.get("pagecount")?.let { runCatching { it.asInt }.getOrDefault(1) } ?: 1
            nextPage = if (page < pageCount) page + 1 else null
            list.forEach { element ->
                runCatching {
                    val row = element.asJsonObject
                    val movie = row.toMovie(source)
                    if (includeDirectLines) {
                        movie.copy(directLines = CmsParser.parseLines(row, fromDescription = false).takeIf { it.isNotEmpty() })
                    } else movie
                }
                    .getOrNull()?.let { if (it.name.isNotBlank()) out.add(it) }
            }
        }
        if (trackRankHealth) {
            if (responded) RankSourceHealth.success(source.key) else RankSourceHealth.fail(source.key)
        }
        return CmsApi.SearchBatch(out.filterNot { CmsParser.isAdult(it.name, it.type) }, responded, nextPage)
    }

    /** 部分源的搜索接口只返回片名，按 ID 一次补齐这些条目的播放字段。 */
    suspend fun directSportsResults(source: Source, movies: List<Movie>): List<Movie> {
        val ids = movies.filter { it.directLines.isNullOrEmpty() && it.vodId.isNotBlank() }
            .map { it.vodId }.distinct().take(20)
        val rowsById = if (ids.isEmpty()) emptyMap() else {
            val query = URLEncoder.encode(ids.joinToString(","), "UTF-8")
            val result = CmsHttpClient.getJson(CmsHttpClient.buildUrl(source.api, "ac=videolist&ids=$query"), 2_500, attempts = 1)
            result?.get("list")?.takeIf { it.isJsonArray }?.asJsonArray?.mapNotNull { element ->
                if (!element.isJsonObject) return@mapNotNull null
                element.asJsonObject
            }?.groupBy { it.str("vod_id") }.orEmpty()
        }
        return movies.mapNotNull { movie ->
            val lines = movie.directLines ?: rowsById[movie.vodId]
                ?.firstOrNull { movie.matchesDetail(it.toMovie(source)) && !CmsParser.isAdult(it.str("vod_name"), it.str("type_name")) }
                ?.let { CmsParser.parseLines(it, fromDescription = false) }
            lines?.takeIf { it.isNotEmpty() }?.let { movie.copy(directLines = it) }
        }
    }

    /** 详情页按片名补搜，只合并确认属于同一部影片的片源。 */
    suspend fun enrichGroup(group: MovieGroup, retry: Boolean = false): MovieGroup {
        val safe = group.withMatchingSources()
        val primary = safe.primarySource
        if (primary.name.isBlank()) return safe
        val enabled = Prefs.enabledSources()
        if (enabled.size <= 1 || safe.sources.size >= enabled.size) {
            return safe
        }
        val lock = enrichLocks[(SourceCache.keyOf(safe).hashCode() and Int.MAX_VALUE) % enrichLocks.size]
        return lock.withLock {
            val local = SourceCache.get(safe)
            if (!retry && local != null && SourceCache.isFresh(safe)) return@withLock local
            val title = searchTitleOf(if (safe.rank != null) safe.name else primary.canonicalName)
            val rawTitle = searchTitleOf(primary.name).takeIf { it != title }
                ?: safe.name.takeIf { safe.rank != null }?.let(CmsRankAggregator::biliSearchTitle)?.takeIf { it != title }
            val results = coroutineScope {
                enabled.map { source ->
                    async(Dispatchers.IO) {
                        withTimeoutOrNull(12_000) {
                            val found = searchSource(source, title, pages = 1, timeoutMillis = 6_000, attempts = 1)
                            if (rawTitle != null && found.none { it.titleBucket == primary.titleBucket || it.sameRecord(primary) }) {
                                found + searchSource(source, rawTitle, pages = 1, timeoutMillis = 4_000, attempts = 1)
                            } else found
                        }.orEmpty()
                    }
                }.awaitAll().flatten()
            }
            val seed = local ?: safe
            val records = seed.sources + results
            val marks = if (retry) Posters.identifyDuplicateCovers(CmsParser.groupMovies(records)) else emptyMap()
            val evidence = records.map { row ->
                marks[row.pic]?.let { row.copy(coverFingerprint = it) } ?: row
            }
            var enriched = seed.withMatchingSources(evidence)
            if (safe.rank != null && enriched.sourceCount == 1 && results.isNotEmpty()) {
                val verified = withTimeoutOrNull(4_000) { detail(primary, resolveShare = false)?.movie }
                if (verified != null) enriched = seed.withMatchingSources(results + verified)
            }
            SourceCache.save(enriched)
            enriched
        }
    }

    /**
     * 后台预热：把已经加载到首页/搜索结果的影片逐步补全多源并写入本地缓存。
     * 串行处理，不跟首屏封面、B 站榜抢并发；只预热前几部，后续靠详情页自然补充。
     */
    suspend fun prewarmSources(groups: List<MovieGroup>, limit: Int = 6) {
        val enabled = Prefs.enabledSources()
        if (enabled.size <= 1) return
        val seeds = groups.asSequence()
            .filter { it.movie.name.isNotBlank() && it.sources.size < enabled.size }
            .distinctBy { it.catalogKey }
            .take(limit)
            .toList()
        for (group in seeds) {
            currentCoroutineContext().ensureActive()
            try { enrichGroup(group) } catch (e: CancellationException) { throw e } catch (_: Exception) { }
        }
    }

    private fun searchTitleOf(name: String): String =
        name.replace(Regex("(?i)(普通话版|国语版|粤语版|英语版|中字版|高清版|完整版|tc版|hd版)$"), "").trim()

    suspend fun detail(movie: Movie, resolveShare: Boolean = true): MovieDetail? {
        movie.directDetail()?.let { return it }
        if (movie.vodId.isBlank()) return null
        val json = CmsHttpClient.getJson(
            CmsHttpClient.buildUrl(movie.sourceApi, "ac=videolist&ids=${movie.vodId}"),
            timeoutMillis = 6_000,
            attempts = 1
        ) ?: return null
        val list = json.get("list")?.takeIf { it.isJsonArray }?.asJsonArray ?: return null
        val source = Source(movie.sourceKey, movie.sourceName, movie.sourceApi)
        val vod = list.firstOrNull { row ->
            if (!row.isJsonObject) return@firstOrNull false
            val record = row.asJsonObject
            record.str("vod_id") == movie.vodId &&
                !CmsParser.isAdult(record.str("vod_name"), record.str("type_name")) &&
                movie.matchesDetail(record.toMovie(source))
        }?.asJsonObject ?: return null
        var lines = CmsParser.parseLines(vod)
        if (lines.isEmpty() && resolveShare) lines = CmsParser.resolveShareLines(vod)
        val vodPic = CmsParser.normalizePic(vod.str("vod_pic"))
        val bestPic = if (CmsParser.posterPriority(movie.pic) > CmsParser.posterPriority(vodPic)) {
            movie.pic
        } else {
            vodPic.ifBlank { movie.pic }
        }
        return MovieDetail(
            movie = movie.copy(
                name = vod.str("vod_name").ifBlank { movie.name },
                pic = bestPic,
                type = vod.str("type_name").ifBlank { movie.type },
                year = vod.str("vod_year").ifBlank { movie.year },
                area = vod.str("vod_area").ifBlank { movie.area },
                language = vod.str("vod_lang").ifBlank { movie.language.orEmpty() },
                genres = vod.str("vod_class").ifBlank { movie.genres.orEmpty() },
                remarks = vod.str("vod_remarks").ifBlank { movie.remarks },
                doubanScore = vod.readDoubanScore() ?: movie.doubanScore,
                doubanId = vod.readDoubanId() ?: movie.doubanId,
                director = vod.str("vod_director").ifBlank { movie.director },
                actors = vod.str("vod_actor").ifBlank { movie.actors },
                episodeTotal = vod.readEpisodeTotal() ?: movie.episodeTotal,
                releaseDate = vod.str("vod_pubdate").takeIf { it.isNotBlank() } ?: movie.releaseDate
            ),
            lines = lines,
            desc = CmsParser.cleanHtml(vod.str("vod_content")),
            director = vod.str("vod_director"),
            actors = vod.str("vod_actor")
        )
    }
}
