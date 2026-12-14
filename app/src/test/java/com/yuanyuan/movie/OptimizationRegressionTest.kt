package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.CategoryActivity
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.home.HomeFragment
import com.yuanyuan.movie.ui.library.LibraryFragment
import com.yuanyuan.movie.ui.search.SearchFragment
import com.yuanyuan.movie.ui.PlayerActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 所有 HTTP 都由拦截器返回内存数据，不访问线上片源。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class OptimizationRegressionTest {
    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        Db.init(context)
        Db.clearHistory()
        Db.clearFavorites()
        Prefs.saveSources(emptyList())
        HomeCacheStore.clear()
        BiliRankCache.clear()
        PlatformLiveRank.clearBilibiliMemory()
        SourceCache.clear()
        stub { """{"code":1,"pagecount":1,"list":[]}""" }
    }

    @After fun finish() {
        BiliRankSync.clear()
        PlatformLiveRank.clearBilibiliMemory()
        CmsApi.testClient = null
    }

    private fun stub(body: (Request) -> String) {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("offline fixture").body(body(chain.request()).toResponseBody()).build()
        }.build()
    }

    private fun sample(count: Int): HomeFeed {
        val groups = (1..count).map {
            val movie = Movie(name = "分页影片" + it, type = "动作片", vodId = it.toString(), sourceKey = "fixture")
            MovieGroup(movie, listOf(movie))
        }
        return HomeFeed(items = groups, total = count, categories = listOf("全部", "动作片"), hasMore = true)
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!check() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("离线状态未按预期完成", check())
    }

    private fun home(activity: MainActivity): HomeFragment =
        activity.supportFragmentManager.findFragmentByTag("tab_0") as HomeFragment

    private class ReflectedField(private val owner: Any, private val f: java.lang.reflect.Field) {
        fun get(@Suppress("UNUSED_PARAMETER") unused: Any? = null): Any? = f.get(owner)
        fun set(@Suppress("UNUSED_PARAMETER") unused: Any?, value: Any?) = f.set(owner, value)
        fun getBoolean(@Suppress("UNUSED_PARAMETER") unused: Any? = null): Boolean = f.getBoolean(owner)
        fun getInt(@Suppress("UNUSED_PARAMETER") unused: Any? = null): Int = f.getInt(owner)
        fun setInt(@Suppress("UNUSED_PARAMETER") unused: Any?, value: Int) = f.setInt(owner, value)
    }

    private fun viewModelOf(fragment: androidx.fragment.app.Fragment): Any {
        val f = fragment.javaClass.getDeclaredField("viewModel\$delegate").apply { isAccessible = true }
        return (f.get(fragment) as Lazy<*>).value!!
    }

    private fun field(home: HomeFragment, name: String): ReflectedField {
        val direct = runCatching { HomeFragment::class.java.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        if (direct != null) return ReflectedField(home, direct)
        val vm = viewModelOf(home)
        val onVm = runCatching { vm.javaClass.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()
        if (onVm != null) return ReflectedField(vm, onVm)
        val storeField = vm.javaClass.getDeclaredField("categoryStore").apply { isAccessible = true }
        val store = storeField.get(vm)!!
        return ReflectedField(store, store.javaClass.getDeclaredField(name).apply { isAccessible = true })
    }

    @Test fun cacheKeepsTheWholeFirstPage() {
        HomeCacheStore.save(sample(180))
        assertEquals(180, HomeCacheStore.read()!!.feed.items.size)
    }

    @Test fun categoryContinuesAtNextUnfetchedPage() = runBlocking {
        val pages = CopyOnWriteArrayList<String>()
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://audit.invalid/api")))
        stub { request ->
            if (request.url.queryParameter("ac") == "list") return@stub """{"class":[]}"""
            val page = request.url.queryParameter("pg")!!
            pages.add(page)
            val rows = (1..36).joinToString { """{"vod_id":"$page-$it","vod_name":"动作$page 条$it","type_name":"动作片"}""" }
            """{"pagecount":2,"list":[$rows]}"""
        }
        val first = CategoryPager("动作片").load()
        assertEquals(listOf("1"), pages.toList())
        assertEquals(36, first.groups.size)
        assertTrue(first.next.hasMore)
        assertFalse(first.next.load(first.groups.map { it.catalogKey }.toSet()).next.hasMore)
        assertEquals(listOf("1", "2"), pages.toList())
    }

    @Test fun firstContentDoesNotWaitForMovieSupplement() = runBlocking {
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://audit.invalid/api")))
        val releaseMovies = CountDownLatch(1)
        val previewBeforeMovies = AtomicBoolean(false)
        val movieFinished = AtomicBoolean(false)
        stub { request ->
            if (request.url.queryParameter("ac") == "list") return@stub """{"class":[{"type_id":31,"type_name":"动作片"}]}"""
            if (request.url.queryParameter("t") != null) {
                releaseMovies.await(3, TimeUnit.SECONDS)
                movieFinished.set(true)
            }
            """{"pagecount":1,"list":[{"vod_id":"1","vod_name":"首批内容","type_name":"动作片"}]}"""
        }
        try {
            val feed = CmsApi.loadHome { partial ->
                if (partial.items.isNotEmpty() && !movieFinished.get()) previewBeforeMovies.set(true)
                releaseMovies.countDown()
            }
            assertTrue(previewBeforeMovies.get())
            assertTrue(feed.items.isNotEmpty())
        } finally { releaseMovies.countDown() }
    }

    @Test fun cachedGridKeepsAllItemsAndRankRefreshPreservesPagination() {
        HomeCacheStore.save(sample(180))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val fragment = home(activity)
            val list = activity.findViewById<RecyclerView>(R.id.discoverList)
            val adapter = (list.adapter as ConcatAdapter).adapters[1]
            await { adapter.itemCount == 180 }
            field(fragment, "currentPage").setInt(fragment, 4)
            val update = HomeFragment::class.java.getDeclaredMethod("updateRail", Rail::class.java).apply { isAccessible = true }
            update.invoke(fragment, Rail("bilibili", "B站电影榜", "离线更新", sample(3).items))
            assertEquals(4, field(fragment, "currentPage").getInt(fragment))
            assertEquals(180, adapter.itemCount)
            assertEquals(180, (field(fragment, "allGroups").get(fragment) as Map<*, *>).size)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun backgroundRankDoesNotBlockPaging() {
        HomeCacheStore.save(sample(180))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val pendingRank = Job()
        try {
            val fragment = home(controller.get())
            await { field(fragment, "initialized").getBoolean(fragment) }
            (field(fragment, "rankJob").get(fragment) as? Job)?.cancel()
            field(fragment, "rankJob").set(fragment, pendingRank)
            HomeFragment::class.java.getDeclaredMethod("loadMore").apply { isAccessible = true }.invoke(fragment)
            await { field(fragment, "currentPage").getInt(fragment) == 2 }
        } finally {
            pendingRank.cancel()
            controller.pause().stop().destroy()
        }
    }

    @Test fun emptyHomeEndsLoadingAndOffersRetry() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            await { activity.findViewById<View>(R.id.emptyState).visibility == View.VISIBLE }
            assertEquals(View.GONE, activity.findViewById<View>(R.id.loadingState).visibility)
            assertTrue(activity.findViewById<View>(R.id.btnRetryHome).isClickable)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun oldSearchCannotWriteIntoNewSearch() {
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://audit.invalid/api")))
        HomeCacheStore.save(sample(1))
        val oldStarted = AtomicBoolean(false)
        val releaseOld = CountDownLatch(1)
        stub { request ->
            val keyword = request.url.queryParameter("wd")
            if (keyword == "旧搜索") {
                oldStarted.set(true)
                releaseOld.await(3, TimeUnit.SECONDS)
            }
            val title = if (keyword == "新搜索") "新结果" else "旧结果"
            Json.gson.toJson(mapOf("pagecount" to 1, "list" to listOf(
                mapOf("vod_id" to "1", "vod_name" to title, "type_name" to "电影")
            )))
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            val search = activity.supportFragmentManager.findFragmentByTag("tab_1") as SearchFragment
            val submit = SearchFragment::class.java.getDeclaredMethod("doSearch", String::class.java).apply { isAccessible = true }
            val searchVm = viewModelOf(search)
            val groups = searchVm.javaClass.getDeclaredField("groups").apply { isAccessible = true }
            val completed = searchVm.javaClass.getDeclaredField("completed").apply { isAccessible = true }
            submit.invoke(search, "旧搜索")
            await { oldStarted.get() }
            submit.invoke(search, "新搜索")
            releaseOld.countDown()
            await { completed.getInt(searchVm) == 1 }
            @Suppress("UNCHECKED_CAST")
            val result = groups.get(searchVm) as List<MovieGroup>
            assertEquals(listOf("新结果"), result.map { it.name })
            assertEquals(androidx.lifecycle.Lifecycle.State.STARTED, home(activity).lifecycle.currentState)
        } finally {
            releaseOld.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test fun odysseySearchSeparatesOlderWorkButKeepsMatchedVersionsTogether() {
        Prefs.saveSources((1..3).map { Source("odyssey$it", "测试源$it", "https://odyssey$it.invalid/api") })
        HomeCacheStore.save(sample(1).copy(hasMore = false))
        stub { request ->
            if (request.url.queryParameter("wd") != "奥德赛") return@stub """{"list":[]}"""
            val version = request.url.host.startsWith("odyssey2")
            val year = if (request.url.host.startsWith("odyssey3")) "1997" else "2026"
            val title = if (version) "奥德赛国语版" else "奥德赛"
            """{"pagecount":1,"list":[{"vod_id":1,"vod_name":"$title","vod_year":"$year","type_name":"电影"}]}"""
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<EditText>(R.id.searchInput).apply {
                setText("奥德赛")
                onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val adapter = activity.findViewById<RecyclerView>(R.id.resultList).adapter as PosterAdapter
            await { adapter.itemCount == 2 && adapter.currentList.sumOf { it.sourceCount } == 3 }
            val editions = adapter.currentList.associateBy { it.movie.year }
            assertEquals(setOf("odyssey1", "odyssey2"), editions.getValue("2026").sources.map { it.sourceKey }.toSet())
            assertEquals("odyssey3", editions.getValue("1997").sources.single().sourceKey)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun continuingSearchKeepsResultsAndLoadsTheNextPage() {
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://search-pages.invalid/api")))
        val requestedPages = java.util.concurrent.ConcurrentLinkedQueue<String>()
        stub { request ->
            if (request.url.queryParameter("wd") != "云端") return@stub """{"list":[]}"""
            val page = request.url.queryParameter("pg").orEmpty()
            requestedPages.add(page)
            """{"pagecount":2,"list":[{"vod_id":"$page","vod_name":"云端$page","type_name":"电影"}]}"""
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<EditText>(R.id.searchInput).apply {
                setText("云端")
                onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val next = activity.findViewById<View>(R.id.btnSearchMore)
            val adapter = activity.findViewById<RecyclerView>(R.id.resultList).adapter as PosterAdapter
            await { next.visibility == View.VISIBLE && adapter.itemCount == 1 }
            assertEquals(listOf("1"), requestedPages.toList())
            assertTrue(next.performClick())
            await { adapter.itemCount == 2 && next.visibility == View.GONE }
            assertEquals(listOf("1", "2"), requestedPages.toList())
            assertEquals(setOf("云端1", "云端2"), adapter.currentList.map { it.name }.toSet())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun searchCombinesTheSameFilmAcrossClassificationsButSeparatesARemake() {
        Prefs.saveSources((1..3).map { Source("film$it", "测试源$it", "https://shared-cover$it.invalid/api") })
        HomeCacheStore.save(sample(1).copy(hasMore = false))
        stub { request ->
            if (request.url.queryParameter("wd") != "南城来信") return@stub """{"list":[]}"""
            val source = request.url.host.substringBefore(".invalid").last()
            val type = if (source == '2') "动漫" else "剧情片"
            val year = if (source == '3') "1985" else "2024"
            val id = if (source == '1') 5566 else 0
            """{"pagecount":1,"list":[{"vod_id":1,"vod_name":"南城来信","vod_year":"$year",
                "type_name":"$type","vod_douban_id":$id,"vod_pic":"http://127.0.0.1:1/south-letter.jpg"}]}"""
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<EditText>(R.id.searchInput).apply {
                setText("南城来信")
                onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val adapter = activity.findViewById<RecyclerView>(R.id.resultList).adapter as PosterAdapter
            await { adapter.itemCount == 2 && adapter.currentList.sumOf { it.sourceCount } == 3 }
            val works = adapter.currentList.associateBy { it.movie.year }
            assertEquals(setOf("film1", "film2"), works.getValue("2024").sources.map { it.sourceKey }.toSet())
            assertEquals("film3", works.getValue("1985").sources.single().sourceKey)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun rankedFilmUsesTheSearchTitleAndRecoversAllConfirmedSources() = runBlocking {
        val sources = (1..4).map { Source("rank$it", "离线源$it", "https://rank$it.invalid/api") }
        Prefs.saveSources(sources)
        val rawTitle = "归途来信2024"
        val title = "归途来信"
        val seed = Movie(rawTitle, type = "剧情片", sourceKey = "rank1", vodId = "1", sourceApi = sources.first().api)
        val ranked = MovieGroup(seed.copy(name = title), listOf(seed), rank = 9)
        val queries = CopyOnWriteArrayList<Pair<String, String>>()
        val poster = "https://fixture.invalid/poster-rank-letter.jpg"
        stub { request ->
            val host = request.url.host
            val wd = request.url.queryParameter("wd")
            if (wd != null) queries.add(host to wd)
            val row = when {
                host == "rank1.invalid" && request.url.queryParameter("ids") == "1" ->
                    mapOf("vod_id" to 1, "vod_name" to rawTitle, "vod_year" to 2024, "type_name" to "剧情片",
                        "vod_douban_id" to 3123, "vod_pic" to poster)
                host == "rank1.invalid" && wd == title ->
                    mapOf("vod_id" to 1, "vod_name" to rawTitle, "type_name" to "剧情片")
                wd == title -> mapOf("vod_id" to 2, "vod_name" to title, "type_name" to "剧情片",
                    "vod_year" to if (host == "rank4.invalid") 1987 else 2024,
                    "vod_douban_id" to if (host == "rank4.invalid") 913 else 3123, "vod_pic" to poster)
                else -> null
            }
            Json.gson.toJson(mapOf("pagecount" to 1, "list" to listOfNotNull(row)))
        }
        val enriched = CmsApi.enrichGroup(ranked)
        assertEquals(setOf("rank1", "rank2", "rank3"), enriched.sources.map { it.sourceKey }.toSet())
        assertEquals(9, enriched.rank)
        assertEquals(title, enriched.name)
        assertEquals("2024", enriched.primarySource.year)
        assertTrue(("rank2.invalid" to title) in queries)
        assertEquals(3, SourceCache.get(ranked)?.sourceCount)
    }

    @Test fun detailSelectsTheMatchingRowAndRejectsUnrelatedPayloads() = runBlocking {
        val movie = Movie(name = "奥德赛", type = "剧情片", year = "2026", vodId = "11",
            sourceKey = "fixture", sourceApi = "https://fixture.invalid/api")
        val invalid = listOf(
            """{"vod_id":12,"vod_name":"奥德赛","vod_year":"2026","vod_play_url":"https://fixture.invalid/unrelated.m3u8"}""",
            """{"vod_id":11,"vod_name":"另一部电影","vod_year":"2026","vod_play_url":"https://fixture.invalid/wrong.m3u8"}""",
            """{"vod_id":11,"vod_name":"奥德赛","vod_year":"1997","vod_play_url":"https://fixture.invalid/old.m3u8"}"""
        )
        val valid = """{"vod_id":11,"vod_name":"奥德赛国语版","vod_year":"2026","vod_play_url":"https://fixture.invalid/correct.m3u8"}"""
        stub { """{"list":[${(invalid + valid).joinToString()}]}""" }
        val detail = requireNotNull(CmsApi.detail(movie))
        assertEquals("https://fixture.invalid/correct.m3u8", detail.lines.single().episodes.single().url)
        stub { """{"list":[${invalid.joinToString()}]}""" }
        assertNull(CmsApi.detail(movie))
    }

    @Test fun championsLeagueSearchFindsAlternateSeasonNamesPastTheFirstPage() {
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://ucl-search.invalid/api")))
        HomeCacheStore.save(sample(1).copy(hasMore = false))
        val requests = CopyOnWriteArrayList<Pair<String, String>>()
        stub { request ->
            val keyword = request.url.queryParameter("wd").orEmpty()
            val page = request.url.queryParameter("pg").orEmpty()
            val detail = request.url.queryParameter("ids")
            if (keyword.isNotBlank()) requests.add(keyword to page)
            val titles = if (detail != null) detail.split(',') else when (keyword) {
                "欧冠" -> if (page == "2") listOf("26/27赛季欧冠第4轮 甲队VS乙队")
                    else listOf("2024-2025赛季欧冠第4轮", "2025/26赛季欧冠第4轮")
                "欧洲冠军联赛" -> listOf("欧洲冠军联赛 2026/27 丙队VS丁队", "欧洲冠军联赛 2026/27 网页回放")
                else -> emptyList()
            }
            Json.gson.toJson(mapOf("pagecount" to if (keyword == "欧冠") 2 else 1,
                "list" to titles.map {
                    val url = when {
                        it.contains("网页回放") -> "https://ucl-search.invalid/play?media=copy.m3u8"
                        detail != null || keyword == "欧冠" -> "https://ucl-search.invalid/game.m3u8"
                        else -> ""
                    }
                    mapOf("vod_id" to it, "vod_name" to it, "vod_play_url" to url)
                }))
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<EditText>(R.id.searchInput).apply {
                setText("欧冠2026-2027")
                onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val list = activity.findViewById<RecyclerView>(R.id.resultList)
            val adapter = list.adapter as PosterAdapter
            await { adapter.itemCount == 2 }
            assertEquals(setOf("26/27赛季欧冠第4轮 甲队VS乙队", "欧洲冠军联赛 2026/27 丙队VS丁队"),
                adapter.currentList.map { it.name }.toSet())
            assertTrue(("欧冠" to "2") in requests)
            val card = adapter.createViewHolder(list, 0)
            adapter.onBindViewHolder(card, 0)
            card.itemView.performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, intent.component?.className)
            val movie = Json.gson.fromJson(intent.getStringExtra(PlayerActivity.EXTRA_DETAIL), MovieDetail::class.java)
            assertEquals("https://ucl-search.invalid/game.m3u8", movie.lines.single().episodes.single().url)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun oldSeasonOnlyShowsAnEmptyResultAndRegularSearchStillWorks() {
        Prefs.saveSources(listOf(Source("fixture", "离线源", "https://ucl-empty.invalid/api")))
        HomeCacheStore.save(sample(1).copy(hasMore = false))
        stub { request ->
            val title = if (request.url.queryParameter("wd") == "离线电影") "离线电影" else "2024-2025赛季欧冠"
            Json.gson.toJson(mapOf("pagecount" to 1, "list" to listOf(mapOf("vod_id" to "1", "vod_name" to title))))
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            val input = activity.findViewById<EditText>(R.id.searchInput)
            input.setText("26/27 欧冠")
            input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            val empty = activity.findViewById<View>(R.id.resultEmpty)
            await { empty.visibility == View.VISIBLE }
            assertTrue(activity.findViewById<TextView>(R.id.resultEmptyTitle).text.contains("2026/27"))
            assertNull(shadowOf(activity).nextStartedActivity)
            input.setText("离线电影")
            input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            val adapter = activity.findViewById<RecyclerView>(R.id.resultList).adapter as PosterAdapter
            await { adapter.itemCount == 1 }
            assertEquals("离线电影", adapter.currentList.single().name)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun addedSportsPlaylistParticipatesInSearchAndDoesNotUseTheMovieApi() {
        Prefs.saveSources(listOf(Source("sport-test", "离线体育", "https://sports-fixture.invalid/list", sports = true)))
        val requests = CopyOnWriteArrayList<String>()
        stub { request ->
            requests.add(request.url.toString())
            """#EXTM3U
                #EXTINF:-1 group-title="足球",26/27赛季欧冠 甲队VS乙队
                games/round4.m3u8
                #EXTINF:120 group-title="足球",24/25赛季欧冠 甲队VS丙队
                games/old.mp4
            """.trimIndent()
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            activity.findViewById<EditText>(R.id.searchInput).apply {
                setText("26/27 欧冠")
                onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            }
            val list = activity.findViewById<RecyclerView>(R.id.resultList)
            val adapter = list.adapter as PosterAdapter
            await { adapter.itemCount == 1 }
            val card = adapter.createViewHolder(list, 0)
            adapter.onBindViewHolder(card, 0)
            card.itemView.performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, intent.component?.className)
            val movie = Json.gson.fromJson(intent.getStringExtra(PlayerActivity.EXTRA_DETAIL), MovieDetail::class.java)
            assertEquals("https://sports-fixture.invalid/games/round4.m3u8", movie.lines.single().episodes.single().url)
            assertEquals(listOf("https://sports-fixture.invalid/list"), requests.toList())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun staleHomeKeepsBiliCardsAndTheRankPageContinuesTheSameRefresh() {
        val source = Source("custom", "自定义离线源", "https://bili-transition.invalid/api")
        Prefs.saveSources(listOf(source))
        val titles = (1..20).map { "榜单样片第${it}部" }
        val oldRank = titles.take(18).mapIndexed { i, title ->
            val movie = Movie(name = title, type = "剧情片", vodId = (i + 1).toString(),
                sourceKey = source.key, sourceName = source.name, sourceApi = source.api)
            MovieGroup(movie, listOf(movie), rank = i + 1)
        }
        HomeCacheStore.save(sample(1).copy(
            rails = listOf(Rail("bilibili", "B站电影榜", "旧首页榜单", oldRank)), hasMore = false
        ), now = System.currentTimeMillis() - HomeCacheStore.FRESH_AGE_MS - 60_000L)
        val apiCalls = AtomicInteger()
        val release = CountDownLatch(1)
        stub { request ->
            when {
                request.url.host == "api.bilibili.com" && request.url.encodedPath == "/pgc/season/rank/list" -> {
                    apiCalls.incrementAndGet()
                    release.await(4, TimeUnit.SECONDS)
                    Json.gson.toJson(mapOf("code" to 0, "data" to mapOf("list" to titles.map { mapOf("title" to it) })))
                }
                request.url.host == "bili-transition.invalid" -> {
                    val keyword = request.url.queryParameter("wd")
                    val title = when {
                        keyword == null -> "刚刷新的首页电影"
                        keyword in titles -> keyword
                        else -> null
                    }
                    val rows = listOfNotNull(title).map { mapOf("vod_id" to it, "vod_name" to it, "type_name" to "剧情片") }
                    Json.gson.toJson(mapOf("pagecount" to 1, "list" to rows))
                }
                else -> "{}"
            }
        }
        val homeController = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = homeController.get()
            await { apiCalls.get() == 1 }
            val container = activity.findViewById<LinearLayout>(R.id.railContainer)
            val rail = (0 until container.childCount).map(container::getChildAt).single {
                it.findViewById<TextView>(R.id.railTitle).text == "B站电影榜"
            }
            assertEquals(18, rail.findViewById<RecyclerView>(R.id.railList).adapter!!.itemCount)
            rail.findViewById<View>(R.id.railMore).performClick()
            val intent = shadowOf(activity).nextStartedActivity
            assertEquals(CategoryActivity::class.java.name, intent.component?.className)
            homeController.pause()
            val categoryController = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
            try {
                val adapter = categoryController.get().findViewById<RecyclerView>(R.id.list).adapter as PosterAdapter
                assertEquals(18, adapter.itemCount)
                release.countDown()
                await { adapter.itemCount == 20 && BiliRankCache.items().size == 20 }
                assertEquals((1..20).toList(), adapter.currentList.map { it.rank })
                assertEquals(1, apiCalls.get())
            } finally { categoryController.pause().stop().destroy() }
            homeController.resume()
        } finally {
            release.countDown()
            homeController.pause().stop().destroy()
        }
    }

    @Test fun rankRefreshStartsEvenWhenSwipeIndicatorIsAlreadyActive() {
        val release = CountDownLatch(1)
        stub {
            release.await(3, TimeUnit.SECONDS)
            "{}"
        }
        val context = ApplicationProvider.getApplicationContext<Context>()
        val intent = android.content.Intent(context, CategoryActivity::class.java)
            .putExtra(CategoryActivity.EXTRA_TITLE, "全网热榜")
            .putExtra(CategoryActivity.EXTRA_ITEMS, "[]")
        val controller = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            val jobField = CategoryActivity::class.java.getDeclaredField("refreshJob").apply { isAccessible = true }
            (jobField.get(activity) as? Job)?.cancel()
            jobField.set(activity, null)
            activity.findViewById<androidx.swiperefreshlayout.widget.SwipeRefreshLayout>(R.id.swipeRefresh).isRefreshing = true
            CategoryActivity::class.java.getDeclaredMethod("refreshRank", Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType).apply { isAccessible = true }.invoke(activity, true, false)
            assertTrue("下拉控件已开始转圈时仍须启动请求", (jobField.get(activity) as? Job)?.isActive == true)
        } finally {
            release.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test fun libraryReloadsFavoritesAfterTabSwitch() {
        HomeCacheStore.save(sample(1))
        val movie = sample(1).items.first().movie
        Db.saveFavorite(movie)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openLibrary(LibraryFragment.Section.FAVORITES)
            activity.supportFragmentManager.executePendingTransactions()
            val list = activity.supportFragmentManager.findFragmentByTag("tab_2")!!.requireView()
                .findViewById<RecyclerView>(R.id.list)
            await { list.adapter!!.itemCount == 1 }
            activity.openTab(0)
            activity.supportFragmentManager.executePendingTransactions()
            Db.removeFavorite(movie)
            activity.openTab(2)
            activity.supportFragmentManager.executePendingTransactions()
            await { list.adapter!!.itemCount == 0 }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun historyLookupFindsEntriesBeyondRecentSixty() {
        val movies = sample(65).items.map { it.movie }
        movies.forEach { Db.saveHistory(it, 0, 12345L, 90000L) }
        assertEquals(60, Db.history().size)
        assertEquals(12345L, Db.historyOf(movies.first())!!.position)
    }

    @Test fun queuedProgressCannotRestoreClearedHistory() {
        val writer = Db::class.java.getDeclaredField("historyWriter").apply { isAccessible = true }
            .get(null) as java.util.concurrent.ExecutorService
        val release = CountDownLatch(1)
        writer.submit { release.await(3, TimeUnit.SECONDS) }
        val movie = sample(1).items.first().movie
        try {
            Db.saveHistoryAsync(movie, 0, 12345L, 90000L)
            Db.clearHistory()
        } finally { release.countDown() }
        writer.submit {}.get(3, TimeUnit.SECONDS)
        assertNull(Db.historyOf(movie))
    }

}
