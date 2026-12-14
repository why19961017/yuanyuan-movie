package com.yuanyuan.movie.data

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 首页缓存，参考 TVBoxOS 的 cache-first + LRU 思路：
 * - 内存里保留最近一次 HomeFeed，避免同一进程内重复解析 JSON；
 * - 磁盘通过 FileCache 异步写入 filesDir/cache 文件，不再把大块 JSON 塞进 SharedPreferences；
 * - 快照记录保存时间与启用片源签名，片源变更后不会继续把旧源内容当成新首页。
 *
 * 图片另有 Posters 的内存 + cacheDir 两级缓存，不需要再引入 Coil/Glide。
 */
object HomeCacheStore {

    /** 首页快照最多保留 7 天；过期才完全走网络，避免长时间打开还是空白。 */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** 10 分钟内视为新鲜：直接复用，不请求网络；超过则先显示快照，再后台静默刷新。 */
    const val FRESH_AGE_MS = 10L * 60 * 1000

    data class CachedHome(
        val feed: HomeFeed,
        val savedAt: Long,
        val sourceSignature: String
    ) {
        fun ageMs(now: Long = System.currentTimeMillis()): Long = (now - savedAt).coerceAtLeast(0L)
    }

    @Volatile
    private var memory: CachedHome? = null

    internal data class MoviePreview(val signature: String, val items: List<MovieGroup>)
    private val moviePreview = MutableStateFlow<MoviePreview?>(null)
    internal val moviePreviews = moviePreview.asStateFlow()

    internal fun moviePreviewItems(signature: String = currentSourceSignature()): List<MovieGroup> =
        moviePreview.value?.takeIf { it.signature == signature }?.items.orEmpty()

    @Synchronized
    internal fun publishMoviePreview(signature: String, groups: Collection<MovieGroup>) {
        if (signature != currentSourceSignature()) return
        val movies = groups.filter { CmsApi.matchesCategory(it, "电影") && !CmsApi.isCommentaryOrClip(it) }
        if (movies.isEmpty()) return
        val merged = moviePreviewItems(signature).associateByTo(LinkedHashMap()) { it.catalogKey }
        CmsApi.mergeInto(merged, movies)
        moviePreview.value = MoviePreview(signature, CatalogOrder.RELEASE_YEAR.sort(merged.values).take(30))
    }

    @Synchronized
    fun read(now: Long = System.currentTimeMillis()): CachedHome? {
        val cached = memory
        if (cached != null && cached.ageMs(now) <= MAX_AGE_MS) return cached

        val savedAt = Prefs.homeCacheAt()
        if (savedAt <= 0L || now - savedAt > MAX_AGE_MS) return null
        val json = Prefs.homeCache()?.takeIf { it.isNotBlank() } ?: return null
        val feed = runCatching { Json.gson.fromJson(json, HomeFeed::class.java) }
            .getOrNull()
            ?.takeIf { it.items.isNotEmpty() }
            ?: return null
        return CachedHome(feed, savedAt, Prefs.homeCacheSignature()).also { memory = it }
    }

    /** 只有时间新鲜且片源配置没变，才跳过网络；否则先出缓存、再后台刷新。 */
    fun isFresh(cached: CachedHome, now: Long = System.currentTimeMillis()): Boolean =
        now - cached.savedAt in 0..FRESH_AGE_MS &&
            cached.sourceSignature == currentSourceSignature()

    /** 启动页用：不解析大 JSON，只判断是否存在可用快照。 */
    fun hasUsableCache(now: Long = System.currentTimeMillis()): Boolean {
        val savedAt = Prefs.homeCacheAt()
        return savedAt > 0L &&
            now - savedAt <= MAX_AGE_MS &&
            Prefs.hasHomeCache()
    }

    internal data class Request(val signature: String, val id: Long)
    private var requestId = 0L

    @Synchronized
    internal fun beginRequest() = Request(currentSourceSignature(), ++requestId)

    @Synchronized
    internal fun accepts(request: Request) =
        request.id == requestId && request.signature == currentSourceSignature()

    @Synchronized
    internal fun commit(request: Request, feed: HomeFeed, at: Long): Boolean {
        if (!accepts(request) || feed.items.isEmpty()) return false
        write(feed, at, request.signature)
        return true
    }

    @Synchronized
    fun save(feed: HomeFeed, now: Long = System.currentTimeMillis()) {
        requestId++
        write(feed, now, currentSourceSignature())
    }

    private fun write(feed: HomeFeed, now: Long, signature: String) {
        val compact = feed.copy(
            hero = feed.hero.take(6),
            rails = feed.rails.map { it.copy(items = it.items.take(20)) },
            items = feed.items
        )
        Prefs.saveHomeCache(Json.gson.toJson(compact), signature, now)
        memory = CachedHome(compact, now, signature)
    }

    @Synchronized
    fun clear() {
        requestId++
        memory = null
        moviePreview.value = null
        Prefs.clearHomeCache()
    }

    /** 启用片源的 key + api 参与签名，增删、启停、改地址都会使旧快照失效。 */
    fun currentSourceSignature(): String {
        val sources = Prefs.enabledSources()
            .sortedBy { it.key }
            .joinToString("|") { "${it.key}:${it.api.trim()}" }
        // 合并规则变更后，旧快照先展示并在后台重新生成。
        return "$sources|policy:work-v234"
    }
}
