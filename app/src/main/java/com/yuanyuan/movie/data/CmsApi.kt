package com.yuanyuan.movie.data

import okhttp3.HttpUrl
import okhttp3.OkHttpClient

/**
 * Apple CMS（苹果CMS）采集站协议对外门面。
 * 具体实现按职责拆分在 [CmsHttpClient]、[CmsParser]、[CmsMediaProbe]、[CmsCatalogApi]、[CmsRankAggregator]。
 */
object CmsApi {

    const val UA = Http.UA

    /** 仅测试使用：注入一个放行本机网关证书的客户端，生产环境为 null */
    internal var testClient: OkHttpClient?
        get() = CmsHttpClient.testClient
        set(value) { CmsHttpClient.testClient = value }

    val broadCategories: List<String> get() = CmsParser.broadCategories

    enum class ProbeOutcome {
        /** HTTP 2xx 且（HLS 时）确认包含合法清单标记，明确可播。 */
        PLAYABLE,
        /** 非法地址、HTTP 404/410 或返回非清单错误页，明确死链，不应交给播放器轮流试错。 */
        DEFINITELY_DEAD,
        /** CDN 403/5xx 或网络超时等不确定状态，仅当当前源彻底报错无路可走时允许少量兜底尝试。 */
        REJECTED_OR_TIMEOUT
    }

    internal data class SourcePage(
        val items: List<Movie>,
        val hasMore: Boolean,
        val pageIds: List<String>,
        val observedTypes: Collection<CatalogType>
    )

    internal data class SearchBatch(
        val items: List<Movie>,
        val responded: Boolean,
        val nextPage: Int? = null
    )

    internal data class SuggestHit(
        val name: String,
        val type: String = "",
        val year: String = "",
        val remarks: String = ""
    )

    // ---------------- 解析与过滤 ----------------

    fun isAdult(vararg fields: String?): Boolean = CmsParser.isAdult(*fields)
    fun isCommentaryOrClip(group: MovieGroup): Boolean = CmsParser.isCommentaryOrClip(group)
    fun isLowQualityHero(group: MovieGroup): Boolean = CmsParser.isLowQualityHero(group)
    fun categoriesOf(groups: List<MovieGroup>): List<String> = CmsParser.categoriesOf(groups)
    fun categoryOf(type: String): String = CmsParser.categoryOf(type)
    fun bucketOf(type: String): String = CmsParser.bucketOf(type)
    internal fun matchesType(type: String, category: String): Boolean = CmsParser.matchesType(type, category)
    fun matchesCategory(movie: Movie, category: String): Boolean = CmsParser.matchesCategory(movie, category)
    fun matchesCategory(group: MovieGroup, category: String): Boolean = CmsParser.matchesCategory(group, category)
    fun posterPriority(url: String): Int = CmsParser.posterPriority(url)
    fun pickBestPoster(movies: List<Movie>, fallback: String = ""): String = CmsParser.pickBestPoster(movies, fallback)
    fun posterCandidates(group: MovieGroup): List<String> = CmsParser.posterCandidates(group)
    fun groupMovies(list: List<Movie>, preferHighResSource: Boolean = false): List<MovieGroup> =
        CmsParser.groupMovies(list, preferHighResSource)
    internal fun mergeInto(target: MutableMap<String, MovieGroup>, groups: Collection<MovieGroup>) =
        CmsParser.mergeInto(target, groups)
    fun isPlayableUrl(url: String): Boolean = CmsParser.isPlayableUrl(url)

    // ---------------- 首页、分类、搜索与详情 ----------------

    suspend fun loadHome(page: Int = 1, onProgress: (suspend (HomeFeed) -> Unit)? = null): HomeFeed =
        CmsCatalogApi.loadHome(page, onProgress)

    suspend fun loadMore(page: Int): HomeFeed = CmsCatalogApi.loadMore(page)
    suspend fun latest(source: Source, pages: Int = 1): List<Movie> = CmsCatalogApi.latest(source, pages)
    internal suspend fun catalogTypes(source: Source): CatalogTypes = CmsCatalogApi.catalogTypes(source)
    internal suspend fun catalogPage(source: Source, page: Int, type: Int?, types: CatalogTypes): SourcePage? =
        CmsCatalogApi.catalogPage(source, page, type, types)

    suspend fun searchSource(
        source: Source,
        keyword: String,
        pages: Int = 2,
        timeoutMillis: Long = 0L,
        attempts: Int = 2,
        trackRankHealth: Boolean = false,
        includeDirectLines: Boolean = false
    ): List<Movie> = CmsCatalogApi.searchSource(
        source, keyword, pages, timeoutMillis, attempts, trackRankHealth, includeDirectLines
    )

    internal suspend fun suggestTitles(
        keyword: String,
        sources: List<Source> = Prefs.enabledSources(),
        limit: Int = 10
    ): List<SuggestHit> = CmsCatalogApi.suggestTitles(keyword, sources, limit)

    internal suspend fun searchSourceBatch(
        source: Source,
        keyword: String,
        pages: Int,
        timeoutMillis: Long,
        attempts: Int,
        trackRankHealth: Boolean = false,
        includeDirectLines: Boolean = false,
        startPage: Int = 1
    ): SearchBatch = CmsCatalogApi.searchSourceBatch(
        source, keyword, pages, timeoutMillis, attempts, trackRankHealth, includeDirectLines, startPage
    )

    internal suspend fun directSportsResults(source: Source, movies: List<Movie>): List<Movie> =
        CmsCatalogApi.directSportsResults(source, movies)

    suspend fun enrichGroup(group: MovieGroup, retry: Boolean = false): MovieGroup =
        CmsCatalogApi.enrichGroup(group, retry)

    suspend fun prewarmSources(groups: List<MovieGroup>, limit: Int = 6) =
        CmsCatalogApi.prewarmSources(groups, limit)

    suspend fun detail(movie: Movie, resolveShare: Boolean = true): MovieDetail? =
        CmsCatalogApi.detail(movie, resolveShare)

    // ---------------- 平台热榜与 B 站榜单 ----------------

    suspend fun enrichPlatformRank(
        feed: HomeFeed,
        sourceEntries: List<PlatformRankStore.Entry>,
        limit: Int = 30
    ): HomeFeed = CmsRankAggregator.enrichPlatformRank(feed, sourceEntries, limit)

    internal fun rankSearchSources(): List<Source> = CmsRankAggregator.rankSearchSources()

    fun applyPlatformRank(
        feed: HomeFeed,
        sourceEntries: List<PlatformRankStore.Entry>,
        subtitleAt: Long = System.currentTimeMillis(),
        limit: Int = 30
    ): HomeFeed = CmsRankAggregator.applyPlatformRank(feed, sourceEntries, subtitleAt, limit)

    suspend fun bilibiliRankItems(
        entries: List<PlatformRankStore.Entry>,
        cachedItems: List<MovieGroup> = emptyList(),
        onProgress: ((List<MovieGroup>) -> Unit)? = null
    ): List<MovieGroup> = CmsRankAggregator.bilibiliRankItems(entries, cachedItems, onProgress)

    suspend fun bilibiliRankItems(
        feed: HomeFeed,
        entries: List<PlatformRankStore.Entry>,
        cachedItems: List<MovieGroup> = emptyList(),
        onProgress: ((List<MovieGroup>) -> Unit)? = null
    ): List<MovieGroup> = CmsRankAggregator.bilibiliRankItems(feed, entries, cachedItems, onProgress)

    internal fun biliFeature(movie: Movie): Boolean = CmsRankAggregator.biliFeature(movie)

    fun bilibiliPreview(
        entries: List<PlatformRankStore.Entry>,
        candidates: List<MovieGroup>
    ): List<MovieGroup> = CmsRankAggregator.bilibiliPreview(entries, candidates)

    internal fun withBilibiliRail(feed: HomeFeed, rail: Rail): HomeFeed =
        CmsRankAggregator.withBilibiliRail(feed, rail)

    // ---------------- 探测与基础 HTTP ----------------

    suspend fun probePlayable(url: String): Boolean = CmsMediaProbe.probePlayable(url)
    suspend fun probePlayableOutcome(url: String): ProbeOutcome = CmsMediaProbe.probePlayableOutcome(url)

    internal suspend fun probeMenuOutcome(url: String): CmsMediaProbe.MenuEvidence = CmsMediaProbe.inspectMenu(url)
    suspend fun testSource(source: Source): Pair<Boolean, String> = CmsMediaProbe.testSource(source)
    internal suspend fun probeDownloadMime(url: HttpUrl): String? = CmsMediaProbe.probeDownloadMime(url)
    internal suspend fun probeDownloadPart(url: HttpUrl, position: Long, length: Long): Boolean =
        CmsMediaProbe.probeDownloadPart(url, position, length)

    fun buildUrl(api: String, params: String): String = CmsHttpClient.buildUrl(api, params)
    internal suspend fun fetchPlaylist(url: HttpUrl, maxBytes: Long = 2_097_152): Pair<HttpUrl, String>? =
        CmsHttpClient.fetchPlaylist(url, maxBytes)
    suspend fun fetchText(url: String, timeoutMillis: Long = 3_000L, userAgent: String = UA): String? =
        CmsHttpClient.fetchText(url, timeoutMillis, userAgent)
}
