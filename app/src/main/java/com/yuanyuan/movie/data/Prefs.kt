package com.yuanyuan.movie.data

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.reflect.TypeToken

object Prefs {
    private const val NAME = "yuanyuan_prefs"
    private const val KEY_SOURCES = "sources"
    private const val KEY_AUTONEXT = "auto_next"
    private const val KEY_WIFI = "wifi_images"
    private const val KEY_HISTORY = "search_history"
    private const val KEY_HOME_CACHE = "home_cache_json"
    private const val KEY_HOME_CACHE_AT = "home_cache_at"
    private const val KEY_HOME_CACHE_SIG = "home_cache_sig"
    private const val KEY_SPEED = "play_speed"
    private const val KEY_SEED = "source_seed"
    private const val KEY_PLATFORM_RANK = "platform_rank_json"
    private const val KEY_PLATFORM_RANK_AT = "platform_rank_at"
    private const val KEY_BILI_RANK = "bili_rank_json"
    private const val KEY_BILI_RANK_AT = "bili_rank_at"
    private const val KEY_BILI_RANK_API = "bili_rank_api_verified_v3"
    private const val KEY_BILI_PAGE = "bili_page_json"
    private const val KEY_BILI_PAGE_AT = "bili_page_at"
    private const val KEY_BILI_PAGE_TOTAL = "bili_page_total"
    private const val KEY_BILI_PAGE_MISSING = "bili_page_missing"
    private const val KEY_BILI_PAGE_MISSING_AT = "bili_page_missing_at"
    private const val KEY_BILI_PROGRESS = "bili_page_progress_json"
    private const val KEY_BILI_PROGRESS_AT = "bili_page_progress_at"
    private const val KEY_BILI_PROGRESS_TOTAL = "bili_page_progress_total"
    private const val KEY_SOURCE_CACHE = "detail_source_cache_json"
    private const val KEY_FULLSCREEN_SCALE = "fullscreen_scale"
    private const val KEY_SOURCE_LATENCIES = "source_latencies_json"
    private const val KEY_PREMIERE_CATALOG = "premiere_catalog"

    private const val FILE_HOME_CACHE = "home_cache.json"
    private const val FILE_SOURCE_CACHE = "detail_source_cache.json"
    private const val FILE_PLATFORM_RANK = "platform_rank.json"
    private const val FILE_BILI_RANK = "bili_rank.json"
    private const val FILE_BILI_PAGE = "bili_page.json"
    private const val FILE_BILI_PROGRESS = "bili_page_progress.json"
    private const val FILE_BILI_MISSING = "bili_page_missing.json"
    private const val FILE_PREMIERE_CATALOG = "premiere_catalog.json"

    private val legacyCacheFiles = listOf(
        KEY_HOME_CACHE to FILE_HOME_CACHE,
        KEY_SOURCE_CACHE to FILE_SOURCE_CACHE,
        KEY_PLATFORM_RANK to FILE_PLATFORM_RANK,
        KEY_BILI_RANK to FILE_BILI_RANK,
        KEY_BILI_PAGE to FILE_BILI_PAGE,
        KEY_BILI_PROGRESS to FILE_BILI_PROGRESS,
        KEY_BILI_PAGE_MISSING to FILE_BILI_MISSING,
        KEY_PREMIERE_CATALOG to FILE_PREMIERE_CATALOG
    )

    private lateinit var sp: SharedPreferences

    /** 内置片源：均为实测「最新页 / 搜索 / 详情 m3u8 / 封面」可用的独立采集站 */
    val defaultSources = listOf(
        Source("ffzy", "非凡资源", "https://cj.ffzyapi.com/api.php/provide/vod"),
        Source("hnzy", "红牛资源", "https://www.hongniuzy2.com/api.php/provide/vod"),
        Source("xlzy", "新浪资源", "https://api.xinlangapi.com/xinlangapi.php/provide/vod"),
        Source("jszy", "极速资源", "https://jszyapi.com/api.php/provide/vod"),
        Source("ukuzy", "优质资源", "https://api.ukuapi88.com/api.php/provide/vod"),
        Source("dyttzy", "电影天堂", "https://caiji.dyttzyapi.com/api.php/provide/vod"),
        Source("360zy", "360资源", "https://360zyzz.com/api.php/provide/vod"),
        Source("lzzy", "量子资源", "https://cj.lziapi.com/api.php/provide/vod"),
        Source("bfzy", "暴风资源", "https://bfzyapi.com/api.php/provide/vod"),
        Source("wjzy", "无尽资源", "https://api.wujinapi.com/api.php/provide/vod"),
        Source("gszy", "光速资源", "https://api.guangsuapi.com/api.php/provide/vod"),
        Source("sbzy", "速播资源", "https://subocaiji.com/api.php/provide/vod")
    )

    /** 历史内置但已失效的接口，迁移时清理，避免每次请求白等超时 */
    private val retiredApis = listOf(
        "https://api.zuidapi.com/api.php/provide/vod",
        "https://hhzyapi.com/api.php/provide/vod",
        "https://caiji.moduapi.cc/api.php/provide/vod",
        "https://www.huyaapi.com/api.php/provide/vod",
        "https://suoniapi.com/api.php/provide/vod"
    )

    const val SEED_VERSION = 6

    fun init(context: Context) {
        val app = context.applicationContext
        sp = app.getSharedPreferences(NAME, Context.MODE_PRIVATE)
        sourcesCache = null
        latenciesCache = null
        FileCache.init(app)
        migrateLegacyCaches()
        if (!sp.contains(KEY_SOURCES)) {
            saveSources(defaultSources + SportsCatalog.builtInSources)
            sp.edit().putInt(KEY_SEED, SEED_VERSION).apply()
            return
        }
        val previous = sp.getInt(KEY_SEED, 1)
        if (previous < SEED_VERSION) seedMissing(previous)
    }

    private fun migrateLegacyCaches() {
        for ((legacyKey, fileName) in legacyCacheFiles) {
            FileCache.migrateFromPrefs(sp, legacyKey, fileName)
        }
    }

    private fun readCachedJson(legacyKey: String, fileName: String): String? {
        FileCache.read(fileName)?.let { return it }
        if (sp.contains(legacyKey)) {
            FileCache.migrateFromPrefs(sp, legacyKey, fileName)
            return FileCache.read(fileName)
        }
        return null
    }

    /** 老版本只内置 2 个源，升级时补齐新源、清掉已下线的源，用户自建的源原样保留 */
    private fun seedMissing(previous: Int) {
        val existing = sources().filterNot { it.api.trimEnd('/') in retiredApis }
        val keys = existing.map { it.key }.toSet()
        val added = if (previous < 5) defaultSources + SportsCatalog.builtInSources else SportsCatalog.builtInSources
        val merged = existing + added.filterNot { it.key in keys }
        saveSources(merged)
        sp.edit().putInt(KEY_SEED, SEED_VERSION).apply()
    }

    /** 片源列表内存缓存：首页/详情/搜索每次都要读，避免反复 Gson 解析。 */
    @Volatile
    private var sourcesCache: List<Source>? = null

    fun sources(): List<Source> {
        sourcesCache?.let { return it }
        val raw = sp.getString(KEY_SOURCES, null) ?: return defaultSources
        val parsed = try {
            val type = object : TypeToken<List<Source>>() {}.type
            Json.gson.fromJson<List<Source>>(raw, type).filter { it.api.startsWith("http") }
        } catch (e: Exception) {
            defaultSources
        }
        sourcesCache = parsed
        return parsed
    }

    fun enabledSources(): List<Source> = sources().filter { it.enabled && !it.sports && it.api.isNotBlank() }

    fun enabledSportsSources(): List<Source> = sources().filter { it.enabled && it.sports && it.api.isNotBlank() }

    fun saveSources(list: List<Source>) {
        sourcesCache = null
        sp.edit().putString(KEY_SOURCES, Json.gson.toJson(list)).apply()
    }

    fun addSource(source: Source): Boolean {
        val list = sources().filterNot { it.key == source.key || it.api == source.api }
        saveSources(list + source)
        return true
    }

    fun removeSource(key: String) {
        saveSources(sources().filterNot { it.key == key })
    }

    fun toggleSource(key: String, enabled: Boolean) {
        saveSources(sources().map { if (it.key == key) it.copy(enabled = enabled) else it })
    }

    /** 持久化片源一键测速延迟（ms），供片源排序与详情页切换片源展示。 */
    @Volatile
    private var latenciesCache: Map<String, Long>? = null

    fun sourceLatencies(): Map<String, Long> {
        latenciesCache?.let { return it }
        val raw = sp.getString(KEY_SOURCE_LATENCIES, null) ?: return emptyMap()
        val parsed = runCatching {
            val type = object : TypeToken<Map<String, Long>>() {}.type
            Json.gson.fromJson<Map<String, Long>>(raw, type).orEmpty()
        }.getOrDefault(emptyMap())
        latenciesCache = parsed
        return parsed
    }

    fun sourceLatencyMs(key: String): Long? = sourceLatencies()[key]?.takeIf { it > 0L }

    fun saveSourceLatencies(map: Map<String, Long>) {
        val merged = sourceLatencies().toMutableMap()
        map.forEach { (k, v) -> if (v > 0L) merged[k] = v else merged.remove(k) }
        latenciesCache = merged
        sp.edit().putString(KEY_SOURCE_LATENCIES, Json.gson.toJson(merged)).apply()
    }

    var catalogOrder: CatalogOrder
        get() {
            val saved = sp.getString("catalog_order", null)
            return CatalogOrder.entries.firstOrNull { it != CatalogOrder.RANK && it.name == saved }
                ?: if (sp.getBoolean("catalog_douban_first", false)) CatalogOrder.DOUBAN else CatalogOrder.UPDATED
        }
        set(value) = sp.edit().putString("catalog_order", value.name).apply()

    var autoNext: Boolean
        get() = sp.getBoolean(KEY_AUTONEXT, true)
        set(value) = sp.edit().putBoolean(KEY_AUTONEXT, value).apply()

    enum class AppThemeMode(val key: String) {
        LIQUID_GLASS("liquid_glass"),
        CREAM("cream"),
        OBSIDIAN("obsidian");

        companion object {
            fun fromKey(raw: String?): AppThemeMode =
                entries.firstOrNull { it.key == raw } ?: LIQUID_GLASS
        }
    }

    /** 界面主题模式：全新默认浅色液态玻璃，保留奶油白与暗夜曜石。 */
    var themeMode: AppThemeMode
        get() = AppThemeMode.fromKey(sp.getString("theme_mode", null))
        set(value) {
            sp.edit()
                .putString("theme_mode", value.key)
                .putBoolean("theme_cream", value == AppThemeMode.CREAM)
                .apply()
        }

    var creamTheme: Boolean
        get() = themeMode == AppThemeMode.CREAM
        set(value) {
            themeMode = if (value) AppThemeMode.CREAM else AppThemeMode.OBSIDIAN
        }

    var wifiOnlyImages: Boolean
        get() = sp.getBoolean(KEY_WIFI, false)
        set(value) = sp.edit().putBoolean(KEY_WIFI, value).apply()

    var playSpeed: Float
        get() = sp.getFloat(KEY_SPEED, 1f)
        set(value) = sp.edit().putFloat(KEY_SPEED, value).apply()

    /** 新设置默认完整显示，旧版默认裁边不自动继承。 */
    var playerDisplayMode: String
        get() = sp.getString("player_display_mode_v2", "FIT") ?: "FIT"
        set(value) = sp.edit().putString("player_display_mode_v2", value).apply()

    fun skipTimes(movie: Movie): Pair<Int, Int> {
        val key = "skip2_" + MovieIdentity.workKey(movie)
        val introKey = "intro_$key"
        val outroKey = "outro_$key"
        return sp.getInt(introKey, 0).coerceIn(0, 600) to
            sp.getInt(outroKey, 0).coerceIn(0, 600)
    }

    /** 只有升级前存在的观看记录可为旧片名设置提供作品归属。 */
    internal fun migrateLegacySkipTimes(movie: Movie) {
        if (!::sp.isInitialized) return
        val key = "skip2_" + MovieIdentity.workKey(movie)
        val introKey = "intro_$key"
        val outroKey = "outro_$key"
        if (sp.contains(introKey) || sp.contains(outroKey)) return
        val legacy = movie.matchName.ifBlank { movie.name }
        val oldIntro = "intro_$legacy"
        val oldOutro = "outro_$legacy"
        if (!sp.contains(oldIntro) && !sp.contains(oldOutro)) return
        sp.edit()
            .putInt(introKey, sp.getInt(oldIntro, 0).coerceIn(0, 600))
            .putInt(outroKey, sp.getInt(oldOutro, 0).coerceIn(0, 600))
            .remove(oldIntro)
            .remove(oldOutro)
            .apply()
    }

    fun saveSkipTimes(movie: Movie, intro: Int, outro: Int) {
        val key = "skip2_" + MovieIdentity.workKey(movie)
        sp.edit().putInt("intro_$key", intro.coerceIn(0, 600))
            .putInt("outro_$key", outro.coerceIn(0, 600)).apply()
    }

    fun searchHistory(): List<String> {
        val raw = sp.getString(KEY_HISTORY, null) ?: return emptyList()
        return try {
            val type = object : TypeToken<List<String>>() {}.type
            Json.gson.fromJson<List<String>>(raw, type)
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun addSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = (searchHistory().filterNot { it == kw } + kw).takeLast(12)
        sp.edit().putString(KEY_HISTORY, Json.gson.toJson(list)).apply()
    }

    fun clearSearchHistory() {
        sp.edit().remove(KEY_HISTORY).apply()
    }

    fun removeSearchHistory(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val remaining = searchHistory().filterNot { it == kw }
        if (remaining.isEmpty()) clearSearchHistory()
        else sp.edit().putString(KEY_HISTORY, Json.gson.toJson(remaining)).apply()
    }

    /** 上次成功加载的首页快照；HomeCacheStore 负责新鲜度与片源签名校验。 */
    fun homeCache(): String? = readCachedJson(KEY_HOME_CACHE, FILE_HOME_CACHE)

    fun hasHomeCache(): Boolean =
        FileCache.hasContent(FILE_HOME_CACHE) || !sp.getString(KEY_HOME_CACHE, null).isNullOrBlank()

    fun homeCacheBytes(): Long = FileCache.bytesOf(FILE_HOME_CACHE)

    fun homeCacheAt(): Long = sp.getLong(KEY_HOME_CACHE_AT, 0L)

    fun homeCacheSignature(): String = sp.getString(KEY_HOME_CACHE_SIG, "").orEmpty()

    fun saveHomeCache(json: String, sourceSignature: String = "", at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_HOME_CACHE, json)
        sp.edit()
            .remove(KEY_HOME_CACHE)
            .putLong(KEY_HOME_CACHE_AT, at)
            .putString(KEY_HOME_CACHE_SIG, sourceSignature)
            .apply()
    }

    fun clearHomeCache() {
        FileCache.removeAsync(FILE_HOME_CACHE)
        sp.edit()
            .remove(KEY_HOME_CACHE)
            .remove(KEY_HOME_CACHE_AT)
            .remove(KEY_HOME_CACHE_SIG)
            .apply()
    }

    /** 平台热榜片名快照：只存片名/平台覆盖数，不存平台封面或视频地址。 */
    fun platformRank(): String? = readCachedJson(KEY_PLATFORM_RANK, FILE_PLATFORM_RANK)

    fun platformRankAt(): Long = sp.getLong(KEY_PLATFORM_RANK_AT, 0L)

    fun premiereCatalog(): String? = readCachedJson(KEY_PREMIERE_CATALOG, FILE_PREMIERE_CATALOG)

    fun savePremiereCatalog(json: String) {
        FileCache.writeAsync(FILE_PREMIERE_CATALOG, json)
        sp.edit().remove(KEY_PREMIERE_CATALOG).apply()
    }

    fun savePlatformRank(json: String, at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_PLATFORM_RANK, json)
        sp.edit().remove(KEY_PLATFORM_RANK).putLong(KEY_PLATFORM_RANK_AT, at).apply()
    }

    fun clearPlatformRank() {
        FileCache.removeAsync(FILE_PLATFORM_RANK)
        sp.edit().remove(KEY_PLATFORM_RANK).remove(KEY_PLATFORM_RANK_AT).apply()
    }

    /** B 站电影排行榜单独缓存；每天刷新一次，不和三平台热榜互相覆盖。 */
    fun biliRank(): String? =
        if (sp.getBoolean(KEY_BILI_RANK_API, false)) readCachedJson(KEY_BILI_RANK, FILE_BILI_RANK)
        else null

    fun biliRankAt(): Long = sp.getLong(KEY_BILI_RANK_AT, 0L)

    fun saveBiliRank(json: String, at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_BILI_RANK, json)
        sp.edit()
            .remove(KEY_BILI_RANK)
            .putLong(KEY_BILI_RANK_AT, at)
            .putBoolean(KEY_BILI_RANK_API, true)
            .apply()
    }

    fun clearBiliRank() {
        FileCache.removeAsync(FILE_BILI_RANK)
        sp.edit()
            .remove(KEY_BILI_RANK)
            .remove(KEY_BILI_RANK_AT)
            .remove(KEY_BILI_RANK_API)
            .apply()
    }

    /** B 站榜已匹配到的 CMS 片单缓存：打开页面先渲染它，不再每次等全量补搜。 */
    fun biliPage(): String? = readCachedJson(KEY_BILI_PAGE, FILE_BILI_PAGE)

    fun biliPageAt(): Long = sp.getLong(KEY_BILI_PAGE_AT, 0L)

    fun biliPageTotal(): Int = sp.getInt(KEY_BILI_PAGE_TOTAL, 0)

    fun saveBiliPage(json: String, total: Int, at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_BILI_PAGE, json)
        FileCache.removeAsync(FILE_BILI_PROGRESS)
        sp.edit()
            .remove(KEY_BILI_PAGE)
            .putLong(KEY_BILI_PAGE_AT, at)
            .putInt(KEY_BILI_PAGE_TOTAL, total)
            .remove(KEY_BILI_PROGRESS)
            .remove(KEY_BILI_PROGRESS_AT)
            .remove(KEY_BILI_PROGRESS_TOTAL)
            .apply()
    }

    /** 分批补搜的中间进度；完整榜写入后会清掉。 */
    fun biliPageProgress(): String? = readCachedJson(KEY_BILI_PROGRESS, FILE_BILI_PROGRESS)
    fun biliPageProgressAt(): Long = sp.getLong(KEY_BILI_PROGRESS_AT, 0L)
    fun biliPageProgressTotal(): Int = sp.getInt(KEY_BILI_PROGRESS_TOTAL, 0)

    fun saveBiliPageProgress(json: String, total: Int, at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_BILI_PROGRESS, json)
        sp.edit()
            .remove(KEY_BILI_PROGRESS)
            .putLong(KEY_BILI_PROGRESS_AT, at)
            .putInt(KEY_BILI_PROGRESS_TOTAL, total)
            .apply()
    }

    fun biliPageMissing(): String? = readCachedJson(KEY_BILI_PAGE_MISSING, FILE_BILI_MISSING)

    fun biliPageMissingAt(): Long = sp.getLong(KEY_BILI_PAGE_MISSING_AT, 0L)

    fun saveBiliPageMissing(json: String, at: Long = System.currentTimeMillis()) {
        FileCache.writeAsync(FILE_BILI_MISSING, json)
        sp.edit()
            .remove(KEY_BILI_PAGE_MISSING)
            .putLong(KEY_BILI_PAGE_MISSING_AT, at)
            .apply()
    }

    fun clearBiliPage() {
        FileCache.removeAsync(FILE_BILI_PAGE)
        FileCache.removeAsync(FILE_BILI_PROGRESS)
        FileCache.removeAsync(FILE_BILI_MISSING)
        sp.edit()
            .remove(KEY_BILI_PAGE)
            .remove(KEY_BILI_PAGE_AT)
            .remove(KEY_BILI_PAGE_TOTAL)
            .remove(KEY_BILI_PAGE_MISSING)
            .remove(KEY_BILI_PAGE_MISSING_AT)
            .remove(KEY_BILI_PROGRESS)
            .remove(KEY_BILI_PROGRESS_AT)
            .remove(KEY_BILI_PROGRESS_TOTAL)
            .apply()
    }

    /** 详情页已补全的多源片单缓存；按片名 + 当前片源配置存，避免每次重新补搜。 */
    fun sourceCache(): String? = readCachedJson(KEY_SOURCE_CACHE, FILE_SOURCE_CACHE)

    fun saveSourceCache(json: String) {
        FileCache.writeAsync(FILE_SOURCE_CACHE, json)
        sp.edit().remove(KEY_SOURCE_CACHE).apply()
    }

    fun clearSourceCache() {
        FileCache.removeAsync(FILE_SOURCE_CACHE)
        sp.edit().remove(KEY_SOURCE_CACHE).apply()
    }
}
