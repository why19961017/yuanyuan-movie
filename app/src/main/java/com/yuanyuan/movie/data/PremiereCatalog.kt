package com.yuanyuan.movie.data

import com.google.gson.JsonParser
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Calendar
import java.util.TimeZone

internal object PremiereCatalog {
    const val KEY = "premieres"
    const val TITLE = "平台上新"
    private const val DAY = 86_400_000L
    private const val MAX_RELEASE_AGE = 60 * DAY
    private const val CACHE_AGE = 7 * DAY
    private const val REFRESH_AGE = 30 * 60 * 1000L
    private const val RETRY_AGE = 10 * 60 * 1000L
    private const val CATALOG_VERSION = 3
    private val china = TimeZone.getTimeZone("Asia/Shanghai")

    data class Release(
        val name: String, val category: String?, val at: Long = 0L, val needsDate: Boolean = false,
        val year: Int? = null
    )
    data class Snapshot(
        val signature: String, val items: List<MovieGroup>, val at: Long, val loading: Boolean = false,
        val version: Int = CATALOG_VERSION, val checked: Int = 0, val total: Int = 0,
        val partial: Boolean = false, val failed: Boolean = false
    ) {
        private val stamp: String get() =
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(at))
        val subtitle: String get() = when {
            !loading && failed && items.isEmpty() -> "暂未获取到匹配结果"
            !loading && failed -> "本次未匹配 / 保留 $stamp 的结果"
            !loading && partial -> "部分未核实 / 未试播 / $stamp"
            loading && total > 0 && checked < total -> "已匹配 " + items.size + " 部 · 核对 $checked/$total"
            loading && total > 0 -> "已匹配 " + items.size + " 部 · 正在补查片源"
            items.isEmpty() && loading -> "正在核对各平台上新…"
            items.isEmpty() -> "暂无已匹配片源的平台新片"
            loading -> "已匹配 " + items.size + " 部 · 正在更新"
            else -> "匹配 " + items.size + " 部 / 未试播 / $stamp"
        }
        fun rail() = Rail(KEY, TITLE, subtitle, items)
    }

    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/130.0.0.0 Safari/537.36"

    private data class Feed(
        val url: String, val userAgent: String = CmsApi.UA, val parse: (String, Long) -> List<Release>
    )
    private val feeds = listOf(
        Feed("https://api.bilibili.com/pgc/web/timeline?types=1&before=6&after=0", parse = ::bilibili),
        Feed("https://api.bilibili.com/pgc/web/timeline?types=4&before=6&after=0", parse = ::bilibili),
        Feed("https://v.qq.com/channel/tv") { html, _ -> tencent(html, "剧集") },
        Feed("https://v.qq.com/movie/") { html, _ -> tencent(html, "电影") },
        Feed("https://www.iqiyi.com/newOnlinePCW", parse = ::iqiyi),
        Feed("https://www.youku.com/ku/webhome", DESKTOP_UA) { html, _ -> youku(html) },
        Feed("https://www.youku.com/ku/webmovie?isProgramTab=1", DESKTOP_UA) { html, _ -> youku(html, "电影") },
        Feed("https://www.youku.com/ku/webtv", DESKTOP_UA) { html, _ -> youku(html, "剧集") },
        Feed("https://pianku.api.mgtv.com/rider/list/pcweb/v3?allowedRC=1&platform=pcweb&channelId=2&pn=1&pc=30&sort=2") {
            json, now -> mango(json, "剧集", now)
        },
        Feed("https://pianku.api.mgtv.com/rider/list/pcweb/v3?allowedRC=1&platform=pcweb&channelId=3&pn=1&pc=30&sort=2") {
            json, now -> mango(json, "电影", now)
        }
    )
    internal data class Batch(val releases: List<Release>, val at: Long) {
        fun fresh(now: Long) = now - at in 0 until REFRESH_AGE
    }
    private val batches = java.util.concurrent.ConcurrentHashMap<String, Batch>()

    internal fun due(snapshot: Snapshot, now: Long): Boolean =
        snapshot.failed || snapshot.version != CATALOG_VERSION || snapshot.at <= 0L ||
            now - snapshot.at !in 0 until (if (snapshot.partial) RETRY_AGE else REFRESH_AGE)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val current = MutableStateFlow<Snapshot?>(null)
    val state = current.asStateFlow()
    private var refreshJob: Job? = null
    private var requestedSignature = ""
    private var requestedAt = 0L
    @Volatile private var revision = 0

    @Synchronized
    fun cached(): Snapshot {
        val signature = HomeCacheStore.currentSourceSignature()
        current.value?.takeIf { it.signature == signature && (it.loading || recent(it.at) || (it.failed && it.items.isEmpty())) }?.let { return it }
        return runCatching {
            Json.gson.fromJson(Prefs.premiereCatalog(), Snapshot::class.java)
        }.getOrNull()?.takeIf { it.signature == signature && recent(it.at) }?.also { current.value = it }
            ?: Snapshot(signature, emptyList(), 0L)
    }

    @Synchronized
    fun refresh(candidates: List<MovieGroup> = emptyList(), force: Boolean = false) {
        val old = cached()
        val now = System.currentTimeMillis()
        val sameSources = old.signature == requestedSignature
        if (!sameSources) batches.clear()
        if (sameSources && refreshJob?.isActive == true) return
        if (!force && !due(old, now)) return
        if (!force && sameSources && now - requestedAt in 0 until RETRY_AGE) return
        refreshJob?.cancel()
        val epoch = ++revision
        val sources = CmsApi.rankSearchSources()
        if (sources.isEmpty()) {
            current.value = old.copy(loading = false)
            return
        }
        requestedSignature = old.signature
        requestedAt = now
        current.value = old.copy(loading = true)
        refreshJob = scope.launch {
            try {
                val resultsByFeed = feeds.map { feed ->
                    async {
                        val previous = batches[feed.url]
                        if (!force && previous != null && previous.fresh(now)) return@async previous
                        val parsed = try {
                            CmsApi.fetchText(feed.url, 4_500L, feed.userAgent)?.let { body ->
                                feed.parse(body, now).distinctBy { it.name to it.category }.take(24)
                            }.orEmpty()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (parsed.isEmpty()) null else Batch(parsed, now)
                    }
                }.awaitAll()
                ensureActive()
                if (!recordBatches(epoch, old.signature, resultsByFeed)) return@launch
                if (resultsByFeed.all { it == null }) return@launch
                // A failed retry of missing feeds alone cannot re-date the previous match.
                if (old.items.isNotEmpty() && old.checked == old.total &&
                    resultsByFeed.none { it?.at == now }) {
                    publish(epoch, old.copy(loading = false, partial = true))
                    return@launch
                }
                val partialFeeds = resultsByFeed.any { it == null }
                val releases = resultsByFeed.filterNotNull().flatMap { it.releases.withIndex() }
                    .sortedWith(compareBy<IndexedValue<Release>> { it.value.needsDate }
                        .thenByDescending { it.value.at }.thenBy { it.index })
                    .map { it.value }
                    .distinctBy { Triple(titleKey(it.name), it.category, releaseYear(it, now)) }
                    .take(72)
                if (releases.isEmpty()) return@launch
                val home = HomeCacheStore.read(now)?.takeIf { it.sourceSignature == old.signature }
                val enabledApis = sources.associate { it.key to it.api }
                val ready = readyGroups(candidates + home?.feed?.items.orEmpty(), enabledApis)
                val matches = releases.map { match(it, ready, now) }.toTypedArray()
                val checked = releases.indices.filterTo(mutableSetOf()) { matches[it] != null }
                val incomplete = mutableSetOf<Int>()
                fun snapshot(loading: Boolean): Snapshot {
                    val items = matches.mapIndexedNotNull { index, group ->
                        group?.let {
                            val release = releases[index]
                            val at = if (release.at > 0L) release.at else
                                it.sources.maxOfOrNull { movie -> verifiedDate(movie, now) ?: 0L } ?: 0L
                            at to it
                        }
                    }.sortedByDescending { it.first }
                        .distinctBy { Triple(titleKey(it.second.name), it.second.movie.mediaKind, it.second.releaseYear) }
                        .mapIndexed { index, item -> item.second.copy(rank = index + 1) }
                    val displayed = if (loading && items.size < old.items.size) old.items else items
                    return Snapshot(old.signature, displayed, if (loading) old.at else System.currentTimeMillis(),
                        loading, checked = checked.size, total = releases.size,
                        partial = partialFeeds || checked.size < releases.size || incomplete.any { matches[it] == null })
                }
                if (!publish(epoch, snapshot(loading = true))) return@launch
                for (source in sources) {
                    val pending = releases.indices.filter { matches[it] == null }.sortedBy { it in checked }
                    if (pending.isEmpty()) break
                    val completed = scanSource(pending, lookup = { lookup(source, releases[it], now) }) { results ->
                        for ((index, result) in results) {
                            if (result.complete) checked += index else incomplete += index
                            matches[index] = result.group
                        }
                        publish(epoch, snapshot(loading = true))
                    }
                    incomplete += pending.filterNot { it in completed }
                    if (epoch != revision || old.signature != HomeCacheStore.currentSourceSignature()) return@launch
                }
                ensureActive()
                val updated = snapshot(loading = false)
                if (updated.items.isNotEmpty()) publish(epoch, updated, save = true)
            } finally {
                finish(epoch, old)
            }
        }
    }

    @Synchronized
    private fun recordBatches(epoch: Int, signature: String, results: List<Batch?>): Boolean {
        if (epoch != revision || signature != HomeCacheStore.currentSourceSignature()) return false
        feeds.zip(results).forEach { (feed, batch) ->
            if (batch != null) batches[feed.url] = batch else batches.remove(feed.url)
        }
        return true
    }

    @Synchronized
    private fun publish(epoch: Int, snapshot: Snapshot, save: Boolean = false): Boolean {
        if (epoch != revision || snapshot.signature != HomeCacheStore.currentSourceSignature()) return false
        if (save) Prefs.savePremiereCatalog(Json.gson.toJson(snapshot))
        current.value = snapshot
        return true
    }

    @Synchronized
    private fun finish(epoch: Int, old: Snapshot) {
        if (epoch == revision && current.value?.signature == old.signature && current.value?.loading == true) {
            current.value = old.copy(loading = false, failed = true)
        }
    }

    private fun recent(at: Long) = at > 0L && System.currentTimeMillis() - at in 0..CACHE_AGE
    private fun calendar(at: Long): Calendar = Calendar.getInstance(china).apply { timeInMillis = at }

    private fun releaseYear(release: Release, now: Long): Int? =
        release.year ?: when {
            release.at > 0L -> calendar(release.at).get(Calendar.YEAR)
            !release.needsDate -> calendar(now).get(Calendar.YEAR)
            else -> null
        }

    // Only explicit season notation is interchangeable. Never erase sequel or season numbers.
    private val seasonSuffix = Regex("第([一二三四五六七八九十]|10|[1-9])季$")
    private const val SEASONS = "一二三四五六七八九十"
    private fun compact(name: String) = PlatformRankStore.normalizeTitle(
        java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFKC)
    )
    private fun titleKey(name: String) = seasonSuffix.replace(compact(name)) {
        val value = it.groupValues[1]
        val number = value.toIntOrNull() ?: (SEASONS.indexOf(value) + 1)
        "第${number}季"
    }

    private fun sameTitle(release: Release, movie: Movie): Boolean {
        val key = titleKey(release.name)
        return key.isNotBlank() && !CmsApi.isAdult(release.name) && movie.clipKind == null &&
            movie.vodId.isNotBlank() &&
            (titleKey(movie.matchName) == key || titleKey(movie.identityName) == key)
    }

    private fun matchesRelease(release: Release, movie: Movie, now: Long): Boolean {
        if (!sameTitle(release, movie) ||
            (release.category != null && !CmsApi.matchesCategory(movie, release.category))) return false
        val date = movie.releaseDate?.let { dateFromLabel(it, now, absolute = true) }
        if (date != null && date > now) return false
        val verified = verifiedDate(movie, now)
        if (release.needsDate && verified == null) return false
        val year = movie.releaseYear ?: verified?.let { calendar(it).get(Calendar.YEAR) }
        val expected = releaseYear(release, now)
        return year != null && (expected == null || year == expected)
    }

    private fun List<PlayLine>?.hasEpisodes() =
        this?.any { line -> line.episodes.any { it.url.isNotBlank() } } == true

    internal fun readyGroups(groups: List<MovieGroup>, enabledApis: Map<String, String>) =
        groups.mapNotNull { group ->
            val rows = group.sources.filter { enabledApis[it.sourceKey] == it.sourceApi && it.directLines.hasEpisodes() }
            rows.firstOrNull()?.let { MovieGroup(it, rows) }
        }

    internal fun match(release: Release, items: List<MovieGroup>, now: Long): MovieGroup? =
        items.mapNotNull { group ->
            val rows = group.sources.filter { matchesRelease(release, it, now) }
            rows.firstOrNull()?.let { MovieGroup(it, rows) }
        }.distinctBy { it.catalogKey }.singleOrNull()

    internal data class Lookup(val complete: Boolean, val group: MovieGroup?, val responded: Boolean = complete)

    // A slow sibling may exhaust the source budget, but can't discard already returned hits.
    internal suspend fun scanSource(
        pending: List<Int>, budgetMs: Long = 12_000L,
        lookup: suspend (Int) -> Lookup, publish: (Map<Int, Lookup>) -> Boolean
    ): Set<Int> {
        val completed = java.util.concurrent.ConcurrentHashMap<Int, Lookup>()
        val delivered = mutableSetOf<Int>()
        fun flush(): Boolean {
            val delta = completed.filterKeys { it !in delivered }
            delivered += delta.keys
            return delta.isEmpty() || publish(delta)
        }
        withTimeoutOrNull(budgetMs) {
            for (indices in pending.chunked(6)) {
                coroutineScope {
                    indices.map { index -> async { completed[index] = lookup(index) } }.awaitAll()
                }
                if (!flush() || indices.none { completed[it]?.responded == true }) break
            }
        }
        kotlinx.coroutines.currentCoroutineContext().ensureActive()
        flush()
        return delivered
    }

    private suspend fun lookup(source: Source, release: Release, now: Long): Lookup =
        resolve(release, now, search = { keyword, page ->
            CmsApi.searchSourceBatch(source, keyword, pages = 1, timeoutMillis = 2_000L,
                attempts = 1, includeDirectLines = true, startPage = page)
        }, detail = { movie ->
            withTimeoutOrNull(1_800L) { CmsApi.detail(movie.copy(directLines = null), resolveShare = false) }
        })

    // Per source/title: one initial page, at most one targeted retry and three detail lookups.
    internal suspend fun resolve(
        release: Release, now: Long,
        search: suspend (String, Int) -> CmsApi.SearchBatch,
        detail: suspend (Movie) -> MovieDetail?
    ): Lookup {
        val year = releaseYear(release, now)
        fun eligible(rows: List<Movie>) = rows.filter { movie ->
            sameTitle(release, movie) && (year == null || movie.releaseYear == null || movie.releaseYear == year) &&
                (release.category == null || movie.mediaKind.isBlank() || CmsApi.matchesCategory(movie, release.category))
        }.distinctBy { it.uid }
        var batch = search(release.name, 1)
        if (!batch.responded) return Lookup(false, null)
        var candidates = eligible(batch.items)
        if (candidates.isEmpty()) {
            val compact = compact(release.name)
            val variant = seasonSuffix.replace(compact) {
                val n = it.groupValues[1].toIntOrNull()
                if (n != null) "第${SEASONS[n - 1]}季" else "第${SEASONS.indexOf(it.groupValues[1]) + 1}季"
            }
            batch = when {
                batch.nextPage == 2 -> search(release.name, 2)
                variant.isNotBlank() && variant != release.name -> search(variant, 1)
                else -> return Lookup(true, null)
            }
            if (!batch.responded) return Lookup(false, null, responded = true)
            candidates = eligible(batch.items)
        }
        if (candidates.size > 3) return Lookup(false, null, responded = true)
        var complete = true
        val verified = candidates.mapNotNull { movie ->
            if (movie.directLines.hasEpisodes() && matchesRelease(release, movie, now)) {
                return@mapNotNull movie.copy(directLines = null)
            }
            val record = detail(movie)
            if (record == null) complete = false
            record?.takeIf { it.lines.hasEpisodes() && matchesRelease(release, it.movie, now) }?.movie
        }
        val group = if (complete) verified.singleOrNull()?.let { MovieGroup(it, listOf(it)) } else null
        return Lookup(complete && (group != null || batch.nextPage == null), group, responded = true)
    }

    private fun verifiedDate(movie: Movie, now: Long): Long? {
        val at = movie.releaseDate?.let { dateFromLabel(it, now, absolute = true) } ?: return null
        return at.takeIf { now - at in 0..MAX_RELEASE_AGE &&
            (movie.releaseYear == null || movie.releaseYear == calendar(at).get(Calendar.YEAR)) }
    }

    private val firstEpisode = Regex("""(?:第\s*0?1\s*[话話集期]|正片|全\s*1\s*[话話集])""")
    internal fun bilibili(body: String, now: Long): List<Release> = runCatching {
        val response = JsonParser.parseString(body).asJsonObject
        if (response["code"].asInt != 0) return@runCatching emptyList()
        response.getAsJsonArray("result").flatMap { day ->
            day.asJsonObject.getAsJsonArray("episodes").mapNotNull { raw ->
                val episode = raw.asJsonObject
                val at = episode["pub_ts"].asLong * 1000L
                if (episode["published"].asInt == 1 && now - at in 0..MAX_RELEASE_AGE &&
                    firstEpisode.matches(episode["pub_index"].asString.trim())) {
                    Release(episode["title"].asString, "动漫", at)
                } else null
            }
        }
    }.getOrDefault(emptyList())

    private const val QUOTED = """"(?:\\.|[^"\\])*""""
    private const val VALUE = """(?:"(?:\\.|[^"\\])*"|void 0|[\w$-]+)"""
    private val script = Regex("""window\.__NUXT__\s*=\s*\(function\(([^)]*)\)\{(.*?)</script>""", RegexOption.DOT_MATCHES_ALL)
    private val literal = Regex(VALUE)
    // Android 的 ICU 要求转义作为文本匹配的右花括号。
    private val iqiyiVideo by lazy {
        Regex("""\{name:($VALUE),desc:$VALUE,cid:($VALUE),[^{}]{0,4500}?publishText:($VALUE),anchorId:$VALUE,id:$VALUE,btnType:$VALUE,sub:\{[^{}]*\},isOnline:($VALUE)""")
    }
    private val chinaDay = Regex("""(?:(\d{4})年)?(\d{1,2})月(\d{1,2})日""")
    private val isoDay = Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})(?!\d)""")

    internal fun iqiyi(html: String, now: Long): List<Release> {
        val payload = script.find(html) ?: return emptyList()
        val js = payload.groupValues[2]
        val end = js.lastIndexOf("}(")
        if (end < 0) return emptyList()
        val aliases = payload.groupValues[1].split(',').zip(
            literal.findAll(js.substring(end + 2)).map { it.value }.toList()
        ).toMap()
        fun read(token: String) = decodeLiteral(aliases[token] ?: token)
        return iqiyiVideo.findAll(js.substring(0, end)).mapNotNull { row ->
            val (name, channel, date, online) = row.destructured
            if (read(online) != "true") return@mapNotNull null
            val at = dateFromLabel(read(date), now) ?: return@mapNotNull null
            if (now - at !in 0..MAX_RELEASE_AGE) return@mapNotNull null
            val kind = when (read(channel)) {
                "1" -> "电影"
                "2" -> "剧集"
                "3" -> "纪录片"
                "4" -> "动漫"
                "6" -> "综艺"
                "35" -> "短剧"
                else -> null
            }
            Release(read(name), kind, at)
        }.toList()
    }

    private fun dateFromLabel(label: String, now: Long, absolute: Boolean = false): Long? {
        val today = calendar(now)
        if (!absolute && (label.contains("今日") || label.contains("今天"))) return now
        val (year, month, day) = (isoDay.find(label.trim()) ?: chinaDay.find(label))?.destructured ?: return null
        if (absolute && year.isBlank()) return null
        val date = Calendar.getInstance(china).apply {
            isLenient = false
            clear()
            val currentYear = today.get(Calendar.YEAR)
            val calendarMonth = month.toInt() - 1
            val inferredYear = if (today.get(Calendar.MONTH) == Calendar.JANUARY && calendarMonth == Calendar.DECEMBER)
                currentYear - 1 else currentYear
            set(year.toIntOrNull() ?: inferredYear, calendarMonth, day.toInt())
        }
        return runCatching { date.timeInMillis }.getOrNull()
    }

    private val tencentCard = Regex("""mzTitle:($QUOTED),sourceTitle:($QUOTED),[^{}]{0,800}?btnText:"立即播放"""")
    private val premiereWords = Regex("""首播|新上线|今日上线|今日开播|全网首映""")
    private val upcoming = Regex("""预告|预约|即将|敬请期待|定档""")
    internal fun tencent(html: String, category: String): List<Release> =
        tencentCard.findAll(html).mapNotNull { row ->
            val title = decodeLiteral(row.groupValues[1])
            val label = decodeLiteral(row.groupValues[2])
            title.takeIf { it.isNotBlank() && !upcoming.containsMatchIn(it) &&
                !upcoming.containsMatchIn(label) }?.let {
                Release(it, category, needsDate = !premiereWords.containsMatchIn(label))
            }
        }.toList()

    internal fun mango(body: String, category: String, now: Long): List<Release> = runCatching {
        val payload = JsonParser.parseString(body).asJsonObject
        if (payload["code"].asInt != 200) return@runCatching emptyList()
        val year = calendar(now).get(Calendar.YEAR)
        payload.getAsJsonObject("data").getAsJsonArray("hitDocs").mapNotNull { raw ->
            val entry = raw.asJsonObject
            val title = entry["title"]?.asString.orEmpty().trim()
            val yearOnSite = entry["year"]?.asString?.toIntOrNull()
            val badge = entry["rightCorner"]?.takeIf { it.isJsonObject }?.asJsonObject?.get("text")?.asString.orEmpty()
            if (title.isBlank() || upcoming.containsMatchIn(title) || upcoming.containsMatchIn(badge) ||
                (yearOnSite != year && yearOnSite != year - 1)) null
            else Release(title, category, needsDate = !premiereWords.containsMatchIn(badge), year = yearOnSite)
        }
    }.getOrDefault(emptyList())

    private val anchor = Regex("""<a\b([^>]*)>(.*?)</a>""", RegexOption.DOT_MATCHES_ALL)
    private val cardTitle = Regex("""class="pack_title[^"]*"[^>]*>([^<]+)<""")
    private val titleAttribute = Regex("""\btitle="([^"]{1,80})"""")
    private val youkuBadge = Regex(""">(?:新上线|首播|今日上线)<""")
    private val cardLabel = Regex("""\baria-label="([^"]{1,160})"""")
    private val cardMark = Regex("""class="pack_mark[^"]*"[^>]*>\s*(?:<span\b[^>]*>\s*)?([^<]+)<""")
    private val cardStatus = Regex("""class="lb_texts_[^"]*"[^>]*>([^<]+)<""")
    internal fun youku(html: String, category: String? = null): List<Release> =
        anchor.findAll(html).mapNotNull { card ->
            val (attrs, contents) = card.destructured
            if (!youkuBadge.containsMatchIn(contents)) return@mapNotNull null
            val mark = cardMark.find(contents)?.groupValues?.get(1).orEmpty().trim()
            val status = cardStatus.find(contents)?.groupValues?.get(1).orEmpty().trim()
            if (upcoming.containsMatchIn(mark) || upcoming.containsMatchIn(status)) return@mapNotNull null
            val rawTitle = cardTitle.find(contents)?.groupValues?.get(1)
                ?: titleAttribute.find(attrs)?.groupValues?.get(1)
                ?: cardLabel.find(attrs)?.groupValues?.get(1)
                    ?.removePrefix("$mark ")?.removePrefix("$status ") ?: return@mapNotNull null
            val title = rawTitle.replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'").trim()
            if (title.isBlank() || upcoming.containsMatchIn(title) || title.endsWith("深度推荐")) return@mapNotNull null
            val kind = when {
                status == "影" || "影・" in contents -> "电影"
                "剧・" in contents -> "剧集"
                "综・" in contents -> "综艺"
                "漫・" in contents -> "动漫"
                "纪・" in contents -> "纪录片"
                else -> category
            }
            // 限免轮换也会显示「新上线」，须另有近期首映日期。
            Release(title, kind, needsDate = "限免" in mark || "限免" in status)
        }.toList()

    private fun decodeLiteral(value: String): String = if (value.startsWith('"')) {
        runCatching { JsonParser.parseString(value).asString }.getOrDefault("")
    } else value
}
