package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.CategoryActivity
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.dp
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowPopupMenu
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h740dp-xhdpi")
class CatalogBrowsingTest {
    @get:Rule val testName = TestName()
    private val main get() = Source("a", "片源甲", "https://catalog-a.invalid/${testName.methodName}")
    private val other get() = Source("b", "片源乙", "https://catalog-b.invalid/${testName.methodName}")
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun setUp() {
        Prefs.init(context)
        Prefs.saveSources(listOf(main))
        Prefs.catalogOrder = CatalogOrder.UPDATED
        HomeCacheStore.clear()
    }

    @After fun cleanUp() {
        BiliRankSync.clear()
        CmsApi.testClient = null
    }

    private fun stub(answer: (HttpUrl) -> String) {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().protocol(Protocol.HTTP_1_1).code(200).message("fixture").request(request)
                .body(answer(request.url).toResponseBody()).build()
        }.build()
    }

    private fun page(rows: List<Map<String, Any>>, count: Int = 1): String =
        Json.gson.toJson(mapOf("pagecount" to count, "list" to rows))

    private fun row(n: Int, type: String = "剧情片"): Map<String, Any> = mapOf(
        "vod_id" to n, "vod_name" to "样片$n", "type_name" to type,
        "vod_year" to "2023", "vod_time" to (1_700_000_000L + n)
    )

    private fun movieFixture(url: HttpUrl): String {
        if (url.host != "catalog-a.invalid" || url.queryParameter("wd") != null) return page(emptyList())
        if (url.queryParameter("ac") == "list") return """{"class":[{"type_id":87,"type_name":"电影"},
            {"type_id":104,"type_pid":87,"type_name":"剧情片"},{"type_id":53,"type_name":"电视剧"}]}"""
        if (url.queryParameter("t") != "104") return page(emptyList())
        val p = url.queryParameter("pg")!!.toInt()
        val range = when (p) { 1 -> 1..3; 2 -> 4..36; else -> 37..40 }
        return page(range.map { n ->
            row(n) + when (n) {
                2 -> mapOf("vod_douban_score" to "8.7")
                3 -> mapOf("douban_score" to 9.4)
                39 -> mapOf("vod_douban_score" to 9.8)
                40 -> mapOf("vod_score" to 9.9, "vod_douban_id" to 1234567)
                else -> emptyMap()
            }
        }, 3)
    }

    @Test fun threeTitlePreviewFillsWithDistinctPagesAndSortsAcrossPageBoundaries() = runBlocking {
        val requests = CopyOnWriteArrayList<String>()
        stub { url ->
            if (url.queryParameter("t") == "104") requests.add(url.queryParameter("pg")!!)
            movieFixture(url)
        }
        val first = CategoryPager("电影").load()
        assertEquals(36, first.groups.size)
        assertEquals(listOf("1", "2"), requests.toList())
        assertTrue(first.next.hasMore)
        val all = LinkedHashMap<String, MovieGroup>()
        CmsApi.mergeInto(all, first.groups)
        val rest = first.next.load(all.keys)
        CmsApi.mergeInto(all, rest.groups)
        assertFalse(rest.next.hasMore)
        assertEquals(40, all.size)
        assertEquals(listOf("样片39", "样片3", "样片2", "样片40"), CatalogOrder.DOUBAN.sort(all.values).take(4).map { it.name })
        assertEquals("样片40", CatalogOrder.UPDATED.sort(all.values).first().name)
        assertEquals(1_700_000_040_000L, all.values.single { it.name == "样片40" }.latestTime)
    }

    @Test fun separateTreesRespectParentsAndDoNotDropAnUnavailableSourcePage() = runBlocking {
        Prefs.saveSources(listOf(main, other))
        var attempts = 0
        stub { url ->
            if (url.host == "catalog-a.invalid") return@stub movieFixture(url)
            when {
                url.queryParameter("ac") == "list" -> """{"class":[{"type_id":72,"type_name":"电影"},
                    {"type_id":16,"type_pid":72,"type_name":"经典专区"},{"type_id":12,"type_pid":72,"type_name":"成人专区"}]}"""
                url.queryParameter("t") == "16" -> {
                    attempts++
                    if (attempts == 1) "{}" else page(listOf(row(92, "") + ("type_id" to 16),
                        row(2, "经典专区") + mapOf("type_id" to 16, "vod_douban_score" to 8.9, "vod_time" to 1_800_000_000),
                        row(97, "成人影片")))
                }
                url.queryParameter("t") == "12" -> throw AssertionError("不应请求被排除的子分类")
                else -> page(emptyList())
            }
        }
        val first = CategoryPager("电影").load()
        assertTrue(first.next.hasMore)
        val catalog = LinkedHashMap<String, MovieGroup>()
        CmsApi.mergeInto(catalog, first.groups)
        val second = first.next.load(catalog.keys)
        CmsApi.mergeInto(catalog, second.groups)
        assertEquals(2, attempts)
        assertTrue(CmsApi.matchesCategory(catalog.values.single { it.name == "样片92" }, "电影"))
        assertFalse(catalog.values.any { it.name == "样片97" })
        val shared = catalog.values.single { it.name == "样片2" }
        assertEquals(2, shared.sourceCount)
        assertEquals(8.9, shared.doubanScore!!, 0.001)
    }

    @Test fun fallbackSkipsEmptyAndDuplicatePagesAndRejectsInvalidRatings() = runBlocking {
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub "{}"
            val rows = when (url.queryParameter("pg")) {
                "1" -> listOf(row(1, "国产剧"))
                "2", "3" -> listOf(row(2, "喜剧") + ("vod_douban_score" to "NaN"))
                else -> listOf(row(3) + mapOf("vod_douban_score" to "0.0", "vod_time" to "2023-11-15T06:13:20.125+08:00"),
                    row(4) + ("vod_douban_score" to 12))
            }
            page(rows, 4)
        }
        val result = CategoryPager("电影").load()
        assertEquals(setOf("样片2","样片3","样片4"), result.groups.map { it.name }.toSet())
        assertFalse(result.next.hasMore)
        assertTrue(result.groups.all { it.doubanScore == null })
        assertEquals(1_700_000_000_125L, result.groups.single { it.name == "样片3" }.latestTime)
        assertFalse(CmsApi.matchesCategory(Movie(type = "剧情片"), "剧集"))
        assertFalse(CmsApi.matchesCategory(Movie(type = "国产剧", name = "科幻故事"), "科幻片"))
        assertNull(Json.gson.fromJson("""{"movie":{"name":"旧收藏"},"sources":[]}""", MovieGroup::class.java).doubanScore)
    }

    @Test fun sparseClassListFindsAdditionalGenreIdsInGeneralPages() = runBlocking {
        val requested = CopyOnWriteArrayList<String>()
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub """{"class":[{"type_id":77,"type_name":"电影"}]}"""
            val type = url.queryParameter("t") ?: "全部"
            requested.add(type)
            when (type) {
                "77" -> page((1..3).map { row(it) })
                "全部" -> page(listOf(row(4) + ("type_id" to 18)))
                "18" -> page((4..39).map { row(it) })
                else -> error("错误的分类编号")
            }
        }
        val result = CategoryPager("电影").load()
        assertEquals(listOf("77", "全部", "18"), requested.toList())
        assertEquals(39, result.groups.size)
        assertFalse(result.next.hasMore)
    }

    @Test fun fastSourceCanFillItsSecondPageWhileAnotherSourceIsWaiting() = runBlocking {
        Prefs.saveSources(listOf(main, other))
        val secondPage = CountDownLatch(1)
        val advanced = AtomicBoolean(false)
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub "{}"
            if (url.host == "catalog-b.invalid") {
                advanced.set(secondPage.await(2, TimeUnit.SECONDS))
                return@stub page(emptyList())
            }
            if (url.queryParameter("pg") == "1") page((1..3).map { row(it) }, 2) else {
                secondPage.countDown()
                page((4..36).map { row(it) }, 2)
            }
        }
        assertEquals(36, CategoryPager("电影").load().groups.size)
        assertTrue(advanced.get())
    }

    @Test fun categoryShowsAvailableFilmsBeforeItsOtherSubcategoryReturns() = runBlocking {
        val firstPublished = CountDownLatch(1)
        val publishedBeforeSlowResponse = AtomicBoolean(false)
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub """{"class":[
                {"type_id":71,"type_name":"剧情片"},{"type_id":72,"type_name":"动作片"}]}"""
            when (url.queryParameter("t")) {
                "71" -> page(listOf(row(1)))
                "72" -> {
                    publishedBeforeSlowResponse.set(firstPublished.await(2, TimeUnit.SECONDS))
                    page(listOf(row(2, "动作片")))
                }
                else -> page(emptyList())
            }
        }
        val batch = CategoryPager("电影").load { groups ->
            if (groups.any { it.name == "样片1" }) firstPublished.countDown()
        }
        assertTrue(publishedBeforeSlowResponse.get())
        assertEquals(setOf("样片1", "样片2"), batch.groups.map { it.name }.toSet())
    }

    @Test fun everyBroadModuleCanLoadItsOwnFullList() = runBlocking {
        val names = listOf("剧情片", "国产剧", "国产动漫", "大陆综艺", "纪录片", "短剧", "亲子节目", "动作片")
        val index = names.mapIndexed { n, type -> mapOf("type_id" to n + 51, "type_name" to type) }
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub Json.gson.toJson(mapOf("class" to index))
            val type = url.queryParameter("t")?.toInt() ?: return@stub page(emptyList())
            page((1..36).map { row(type * 100 + it, names[type - 51]) })
        }
        for (name in CmsApi.broadCategories + "动作片") {
            val batch = CategoryPager(name).load()
            assertTrue(name, batch.groups.size >= 36)
            assertTrue(name, batch.groups.all { CmsApi.matchesCategory(it, name) })
        }
    }

    @Test fun sourceWithoutPageCountStopsWhenItRepeatsTheSamePage() = runBlocking {
        val pages = CopyOnWriteArrayList<String>()
        stub { url ->
            if (url.queryParameter("ac") == "list") return@stub "{}"
            pages.add(url.queryParameter("pg")!!)
            Json.gson.toJson(mapOf("list" to listOf(row(5))))
        }
        val batch = CategoryPager("电影").load()
        assertEquals(listOf("1","2"), pages.toList())
        assertEquals(1, batch.groups.size)
        assertFalse(batch.next.hasMore)
    }

    private fun await(check: () -> Boolean) {
        val until = System.nanoTime() + 8_000_000_000L
        while (System.nanoTime() < until) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10)
        }
        assertTrue("界面状态未按预期完成", check())
    }

    private fun selectOrder(button: TextView, label: String) {
        button.performClick()
        val menu = ShadowPopupMenu.getLatestPopupMenu().menu
        val item = (0 until menu.size()).map(menu::getItem).single { it.title == label }
        assertTrue(menu.performIdentifierAction(item.itemId, 0))
    }

    @Test fun allTabFillsThreeResultsWithoutFetchingTheFirstPageAgain() {
        val requests = CopyOnWriteArrayList<String>()
        stub { url ->
            if (url.host != "catalog-a.invalid" || url.queryParameter("wd") != null ||
                url.queryParameter("ac") != "videolist") return@stub "{}"
            val p = url.queryParameter("pg") ?: return@stub "{}"
            requests.add(p)
            page((if (p == "1") 1..3 else 4..36).map { row(it) }, 2)
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val list = controller.get().findViewById<RecyclerView>(R.id.discoverList)
            val adapter = (list.adapter as ConcatAdapter).adapters[1] as PosterAdapter
            await { adapter.itemCount == 36 }
            assertEquals(listOf("1", "2"), requests.toList())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun homeSwitchesImmediatelyUsingFilmsLoadedOnLaterPages() {
        val releaseCategoryRequests = CountDownLatch(1)
        val moreRows = (4..39).map { n ->
            val type = when (n) {
                in 4..15 -> "剧情片"
                in 16..27 -> "国产剧"
                else -> "国产动漫"
            }
            row(n, type)
        }
        stub { url ->
            if (url.host != "catalog-a.invalid" || url.queryParameter("wd") != null ||
                url.queryParameter("ac") != "videolist") return@stub "{}"
            when (url.queryParameter("pg")) {
                "1" -> page((1..3).map { row(it) }, 2)
                "2" -> page(moreRows, 2)
                else -> page(emptyList())
            }
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val list = activity.findViewById<RecyclerView>(R.id.discoverList)
            val adapter = (list.adapter as ConcatAdapter).adapters[1] as PosterAdapter
            await { adapter.itemCount == 39 }
            stub {
                releaseCategoryRequests.await(3, TimeUnit.SECONDS)
                page(emptyList())
            }
            val chipRow = activity.findViewById<LinearLayout>(R.id.chipRow)
            fun tap(category: String) {
                val chip = (0 until chipRow.childCount).map { chipRow.getChildAt(it) as TextView }
                    .single { it.text == category }
                assertTrue(chip.performClick())
            }
            for ((category, count) in mapOf("电影" to 15, "剧集" to 12, "动漫" to 12)) {
                tap(category)
                assertEquals(category, count, adapter.itemCount)
                assertTrue(adapter.currentList.all { CmsApi.matchesCategory(it, category) })
            }
            tap("综艺")
            assertEquals(0, adapter.itemCount)
            assertEquals("正在加载 综艺…", activity.findViewById<TextView>(R.id.tvDiscoverSub).text)
            tap("片库更新")
            assertEquals(39, adapter.itemCount)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.railContainer).visibility)
            assertEquals(View.GONE, activity.findViewById<View>(R.id.btnCatalogSort).visibility)
            tap("精选")
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.railContainer).visibility)
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnCatalogSort).visibility)
            assertEquals(39, adapter.itemCount)
        } finally {
            releaseCategoryRequests.countDown()
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(qualifiers = "sw800dp-w1200dp-h800dp-land-xhdpi")
    fun tabletHomeReflowsPostersAndKeepsHeaderAndFooterFullWidth() {
        stub { url ->
            if (url.queryParameter("ac") == "videolist") page((1..36).map { row(it) }) else "{}"
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val list = controller.get().findViewById<RecyclerView>(R.id.discoverList)
            val adapter = list.adapter as ConcatAdapter
            val grid = list.layoutManager as GridLayoutManager
            await { adapter.adapters[1].itemCount >= 12 }
            for ((widthDp, columns) in listOf(1200 to 8, 410 to 3)) {
                val width = context.dp(widthDp)
                val height = context.dp(800)
                list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                list.layout(0, 0, width, height)
                assertEquals(columns, grid.spanCount)
                assertEquals(columns, grid.spanSizeLookup.getSpanSize(0))
                assertEquals(1, grid.spanSizeLookup.getSpanSize(1))
                assertEquals(columns, grid.spanSizeLookup.getSpanSize(adapter.itemCount - 1))
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun movieChipShowsCatalogAndSortButtonReordersIt() {
        stub(::movieFixture)
        val preview = (1..3).map { Movie(name = "样片$it", type = "剧情片", year = "2023", sourceKey = "a", vodId = it.toString()) }
        val groups = CmsApi.groupMovies(preview)
        HomeCacheStore.save(HomeFeed(items = groups, categories = CmsApi.categoriesOf(groups), hasMore = true))
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val list = activity.findViewById<RecyclerView>(R.id.discoverList)
            val adapter = (list.adapter as ConcatAdapter).adapters[1] as PosterAdapter
            await { adapter.itemCount == 3 }
            val row = activity.findViewById<LinearLayout>(R.id.chipRow)
            (0 until row.childCount).map { row.getChildAt(it) as TextView }.single { it.text == "电影" }.performClick()
            await { adapter.itemCount == 36 }
            assertEquals(View.GONE, activity.findViewById<View>(R.id.railContainer).visibility)
            assertEquals("样片36", adapter.currentList.first().name)
            selectOrder(activity.findViewById(R.id.btnCatalogSort), "豆瓣评分")
            await { adapter.currentList.first().name == "样片3" }
            assertEquals(CatalogOrder.DOUBAN, Prefs.catalogOrder)
            list.scrollToPosition(list.adapter!!.itemCount - 1)
            await { adapter.itemCount == 40 || activity.findViewById<View>(R.id.loadMoreTip) != null }
            activity.findViewById<TextView>(R.id.loadMoreTip)?.performClick()
            await { adapter.itemCount == 40 && adapter.currentList.first().name == "样片39" }
            list.scrollToPosition(0)
            await { activity.findViewById<View>(R.id.chipRow) != null }
            (0 until row.childCount).map { row.getChildAt(it) as TextView }.single { it.text == "剧集" }.performClick()
            await { adapter.itemCount == 0 }
            (0 until row.childCount).map { row.getChildAt(it) as TextView }.single { it.text == "电影" }.performClick()
            await { adapter.itemCount == 40 && adapter.currentList.first().name == "样片39" }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun homeMovieSortSeparatesReleaseYearsAndSourceUpdates() {
        val rows = listOf(
            row(1) + mapOf("vod_year" to "2002", "vod_time" to 1_700_000_020L),
            row(2) + mapOf("vod_year" to "2025年", "vod_time" to 1_699_999_999_000L),
            row(3) + mapOf("vod_year" to "2916", "vod_time" to "2916-01-01 08:00:00"),
            row(4) + mapOf("vod_year" to "", "vod_time" to "2023-11-99 00:00:00")
        )
        stub { url ->
            if (url.host == "catalog-a.invalid" && url.queryParameter("ac") == "videolist" &&
                url.queryParameter("wd") == null) page(rows) else "{}"
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val list = activity.findViewById<RecyclerView>(R.id.discoverList)
            val adapter = (list.adapter as ConcatAdapter).adapters[1] as PosterAdapter
            await { adapter.itemCount == rows.size }
            val chips = activity.findViewById<LinearLayout>(R.id.chipRow)
            (0 until chips.childCount).map { chips.getChildAt(it) as TextView }
                .single { it.text == "电影" }.performClick()
            assertEquals(listOf("样片1", "样片2", "样片3", "样片4"), adapter.currentList.map { it.name })
            assertTrue(adapter.currentList.takeLast(2).all { it.latestTime == 0L })

            val sort = activity.findViewById<TextView>(R.id.btnCatalogSort)
            selectOrder(sort, "上映年份")
            await { adapter.currentList.firstOrNull()?.name == "样片2" }
            assertEquals(listOf("样片2", "样片1", "样片3", "样片4"), adapter.currentList.map { it.name })
            assertEquals(CatalogOrder.RELEASE_YEAR, Prefs.catalogOrder)
            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(2))
            adapter.onBindViewHolder(holder, 2)
            assertEquals("剧情片", holder.sub.text.toString())

            selectOrder(sort, "片源更新时间")
            await { adapter.currentList.firstOrNull()?.name == "样片1" }
            assertEquals(CatalogOrder.UPDATED, Prefs.catalogOrder)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun previousDoubanSortPreferenceStillAppliesAfterUpgrade() {
        context.getSharedPreferences("yuanyuan_prefs", Context.MODE_PRIVATE).edit()
            .remove("catalog_order").putBoolean("catalog_douban_first", true).apply()
        assertEquals(CatalogOrder.DOUBAN, Prefs.catalogOrder)
    }

    @Test fun ordinaryRailMoreShowsWholeCatalogAndFetchesMoreWhileSorted() {
        stub(::movieFixture)
        val intent = Intent(context, CategoryActivity::class.java).putExtra(CategoryActivity.EXTRA_TITLE, "院线新片")
            .putExtra(CategoryActivity.EXTRA_CATEGORY, "电影")
        val controller = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            val adapter = activity.findViewById<RecyclerView>(R.id.list).adapter as PosterAdapter
            val more = activity.findViewById<TextView>(R.id.catalogMore)
            await { adapter.itemCount == 36 && more.visibility == View.VISIBLE && more.isEnabled && more.text == "加载更多" }
            selectOrder(activity.findViewById(R.id.btnSortLatest), "豆瓣评分")
            await { adapter.currentList.first().name == "样片3" }
            more.performClick()
            await { adapter.itemCount == 40 && adapter.currentList.first().name == "样片39" }
            await { more.visibility == View.GONE }
            activity.findViewById<TextView>(R.id.btnSortWeek).performClick()
            await { adapter.itemCount == 0 }
            activity.findViewById<TextView>(R.id.btnSortWeek).performClick()
            await { adapter.itemCount == 40 }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun categoryCombinesFourFiltersAndUsesThemOnLaterPages() {
        stub { url ->
            if (url.queryParameter("t") != "104") return@stub movieFixture(url)
            val range = when (url.queryParameter("pg")) {
                "1" -> 1..3
                "2" -> 4..36
                else -> 37..40
            }
            page(range.map { number ->
                row(number) + if (number == 2 || number == 39) mapOf(
                    "vod_class" to "剧情,悬疑", "vod_year" to "2024", "vod_area" to "香港", "vod_lang" to "国语"
                ) else emptyMap()
            }, 3)
        }
        val intent = Intent(context, CategoryActivity::class.java)
            .putExtra(CategoryActivity.EXTRA_CATEGORY, "电影")
            .putExtra(CategoryActivity.EXTRA_TITLE, "电影")
        val controller = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            val posters = activity.findViewById<RecyclerView>(R.id.list).adapter as PosterAdapter
            val more = activity.findViewById<TextView>(R.id.catalogMore)
            await { posters.itemCount == 36 && more.visibility == View.VISIBLE && more.isEnabled && more.text == "加载更多" }
            applyFilters(activity.findViewById(R.id.btnCatalogFilter),
                CatalogFacet.TYPE to "悬疑", CatalogFacet.AREA to "中国香港",
                CatalogFacet.LANGUAGE to "普通话", CatalogFacet.YEAR to "2024")
            await { posters.currentList.map { it.name } == listOf("样片2") }
            assertTrue(activity.findViewById<TextView>(R.id.tvCount).text.contains("已加载 36 部"))
            more.performClick()
            await { posters.currentList.map { it.name } == listOf("样片39", "样片2") }
            assertTrue(activity.findViewById<TextView>(R.id.tvCount).text.contains("已加载 40 部"))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun searchShowsPartialSourceFailureAndKeepsAvailableFilters() {
        Prefs.saveSources(listOf(main, other))
        stub { url ->
            when {
                url.queryParameter("wd") == null -> page(emptyList())
                url.host == "catalog-b.invalid" || url.queryParameter("wd") == "故障" -> "{}"
                else -> page(listOf(row(1) + mapOf("vod_area" to "美国", "vod_lang" to "英语"), row(2)))
            }
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()
            val input = activity.findViewById<EditText>(R.id.searchInput)
            input.setText("样片")
            input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            val status = activity.findViewById<TextView>(R.id.resultStatus)
            val results = activity.findViewById<RecyclerView>(R.id.resultList).adapter as PosterAdapter
            await { results.itemCount == 2 && status.text.contains("1 个片源未响应") }
            applyFilters(activity.findViewById(R.id.btnSearchFilter), CatalogFacet.LANGUAGE to "英语")
            await { results.currentList.map { it.name } == listOf("样片1") }
            assertTrue(status.text.contains("符合 1 / 2"))
            input.setText("故障")
            input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            await {
                activity.findViewById<View>(R.id.resultEmpty).visibility == View.VISIBLE &&
                    activity.findViewById<TextView>(R.id.resultEmptyTitle).text == "片源暂未响应"
            }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun homeMovieRailReceivesMoviesLoadedOnItsExpandedPage() {
        stub(::movieFixture)
        val first = Movie(name = "样片1", type = "剧情片", year = "2023", vodId = "1",
            sourceKey = main.key, sourceName = main.name, sourceApi = main.api)
        val seed = CmsApi.groupMovies(listOf(first))
        HomeCacheStore.save(HomeFeed(items = seed, categories = CmsApi.categoriesOf(seed),
            rails = listOf(Rail("电影", "电影", "浏览电影片库", seed))))
        val home = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = home.get()
            val rails = activity.findViewById<LinearLayout>(R.id.railContainer)
            fun movieRail(): View? = (0 until rails.childCount).map(rails::getChildAt)
                .firstOrNull { it.findViewById<TextView>(R.id.railTitle).text == "电影" }
            await { movieRail()?.findViewById<RecyclerView>(R.id.railList)?.adapter?.itemCount == 1 }
            val rail = checkNotNull(movieRail())
            rail.findViewById<View>(R.id.railMore).performClick()
            val intent = shadowOf(activity).nextStartedActivity
            home.pause()
            val page = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
            try {
                val grid = page.get().findViewById<RecyclerView>(R.id.list).adapter as PosterAdapter
                await { grid.currentList.any { it.name == "样片36" } }
            } finally { page.pause().stop().destroy() }
            home.resume()
            val posters = rail.findViewById<RecyclerView>(R.id.railList).adapter as PosterAdapter
            await { posters.itemCount == 30 && posters.currentList.any { it.name == "样片36" } }
        } finally { home.pause().stop().destroy() }
    }

    @Test fun premiereRailAndItsPageShowTheSameFilmAndSeries() {
        val year = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai")).year.toString()
        val cachedMovie = Movie(name = "新片甲", type = "剧情片", year = year, vodId = "1", sourceKey = main.key,
            sourceName = main.name, sourceApi = main.api,
            directLines = listOf(PlayLine("测试", listOf(Episode("正片", "https://media.invalid/one.mp4")))))
        val cached = CmsApi.groupMovies(listOf(cachedMovie))
        HomeCacheStore.save(HomeFeed(items = cached, categories = CmsApi.categoriesOf(cached),
            rails = listOf(Rail("电影", "院线新片", "旧缓存", cached))))
        stub { url ->
            when {
                url.host == "www.youku.com" ->
                    """<a title="新片甲"><span>新上线</span><span>影・正片</span></a>
                        <a title="新剧乙"><span>新上线</span><span>剧・更新至01集</span></a>"""
                url.host == "catalog-a.invalid" && url.queryParameter("wd") == "新剧乙" ->
                    page(listOf(row(2, "国产剧") + mapOf("vod_name" to "新剧乙", "vod_year" to year,
                        "vod_play_url" to "https://media.invalid/two.mp4")))
                else -> "{}"
            }
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val rails = activity.findViewById<LinearLayout>(R.id.railContainer)
            fun premiereRow(): View? = (0 until rails.childCount).map(rails::getChildAt)
                .firstOrNull { it.findViewById<TextView>(R.id.railTitle).text == "平台上新" }
            await { premiereRow()?.findViewById<RecyclerView>(R.id.railList)?.adapter?.itemCount == 2 }
            val rail = checkNotNull(premiereRow())
            val displayed = (rail.findViewById<RecyclerView>(R.id.railList).adapter as PosterAdapter)
                .currentList.map { it.name }
            assertEquals(listOf("新片甲", "新剧乙"), displayed)
            rail.findViewById<View>(R.id.railMore).performClick()
            val intent = shadowOf(activity).nextStartedActivity
            val page = Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
            try {
                val grid = page.get().findViewById<RecyclerView>(R.id.list).adapter as PosterAdapter
                await { grid.currentList.map { it.name } == displayed }
            } finally { page.pause().stop().destroy() }
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun premiereChecksLaterTitlesAndSourcesAndConfirmsIncompleteRecords() {
        val today = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Shanghai"))
        val sources = listOf(main) + (2..6).map {
            Source("test$it", "测试源$it", "https://source-$it.invalid/" + testName.methodName)
        }
        Prefs.saveSources(sources)
        Prefs.savePremiereCatalog(Json.gson.toJson(PremiereCatalog.Snapshot(
            HomeCacheStore.currentSourceSignature(), emptyList(), System.currentTimeMillis(), version = 1
        )))
        val titles = (1..18).map { "上新电影$it" }
        val channel = (titles + listOf("无直链影片", "同名电影", "日期未到")).joinToString("") { name ->
            """<a title="" aria-label="首播 $name"><div class="pack_mark_test">首播</div>
                <div class="newSummaryLeftText_test">新上线</div></a>"""
        }
        val detailRequests = CopyOnWriteArrayList<String>()
        val firstSourceTitles = CopyOnWriteArrayList<String>()
        fun film(n: Int, name: String, year: Int = today.year) = row(n) + mapOf(
            "vod_name" to name, "vod_year" to year, "vod_play_url" to "https://media.invalid/$n.mp4"
        )
        stub { url ->
            val keyword = url.queryParameter("wd")
            val id = url.queryParameter("ids")
            when {
                url.host == "www.youku.com" && url.encodedPath == "/ku/webmovie" -> channel
                url.host == "pianku.api.mgtv.com" && url.queryParameter("channelId") == "2" -> Json.gson.toJson(
                    mapOf("code" to 200, "data" to mapOf("hitDocs" to
                        listOf(mapOf("title" to "详情有上映日", "year" to today.year.toString()))))
                )
                url.host == "catalog-a.invalid" && keyword != null -> {
                    firstSourceTitles.add(keyword)
                    page(emptyList())
                }
                url.host != "source-6.invalid" -> page(emptyList())
                id != null -> {
                    detailRequests.add(id)
                    when (id) {
                        "30" -> page(listOf(film(30, "详情有上映日") + mapOf(
                            "type_name" to "国产剧", "vod_pubdate" to today.toString()
                        )))
                        "31" -> page(listOf(film(31, "无直链影片") + ("vod_play_url" to "https://platform.invalid/watch")))
                        else -> page(emptyList())
                    }
                }
                keyword == "日期未到" ->
                    page(listOf(film(32, keyword) + ("vod_pubdate" to today.plusDays(1).toString())))
                keyword == "同名电影" -> page(listOf(film(33, keyword), film(34, keyword)))
                keyword == "无直链影片" -> page(listOf(film(31, keyword) - "vod_play_url"))
                keyword == "详情有上映日" -> page(listOf(film(30, keyword) + ("type_name" to "国产剧")))
                keyword != null && keyword in titles -> page(listOf(film(titles.indexOf(keyword) + 1, keyword),
                    film(80, keyword, today.year - 5), film(81, keyword + "第2季")))
                else -> page(emptyList())
            }
        }

        PremiereCatalog.refresh()
        await { PremiereCatalog.cached().let { !it.loading && it.items.size == 19 } }
        val snapshot = PremiereCatalog.cached()
        assertEquals((titles + "详情有上映日").toSet(), snapshot.items.map { it.name }.toSet())
        assertTrue(snapshot.items.all { it.sources.single().sourceKey == sources.last().key })
        assertTrue(firstSourceTitles.containsAll(titles))
        assertTrue(detailRequests.containsAll(listOf("30", "31")))
        assertEquals(22, snapshot.checked)
    }

    @Test fun olderRecordsWithMissingMetadataCanBeFilteredAsUnknown() {
        val old = Json.gson.fromJson("""{"movie":{"name":"旧收藏","year":"0"},"sources":[]}""", MovieGroup::class.java)
        val newer = MovieGroup(Movie(name = "另一个片名", language = "English", year = "2025年"))
        val filter = CatalogFilter(mapOf(CatalogFacet.YEAR to "未知", CatalogFacet.LANGUAGE to "未知"))
        assertEquals(listOf(old), filter.apply(listOf(old, newer)))
        assertEquals(listOf("英语", "未知"), filter.choices(CatalogFacet.LANGUAGE, listOf(old, newer)))
    }

    private fun applyFilters(button: View, vararg options: Pair<CatalogFacet, String>) {
        button.performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        fun spinners(view: View): List<Spinner> = when (view) {
            is Spinner -> listOf(view)
            is ViewGroup -> (0 until view.childCount).flatMap { spinners(view.getChildAt(it)) }
            else -> emptyList()
        }
        val fields = spinners(dialog.window!!.decorView)
        assertEquals(CatalogFacet.entries.size, fields.size)
        for ((facet, label) in options) {
            val field = fields[facet.ordinal]
            val choices = (0 until field.count).map { field.getItemAtPosition(it) }
            val choice = choices.indexOf(label)
            assertTrue("${facet.label} 中应有 $label，实际为 $choices", choice >= 0)
            field.setSelection(choice)
        }
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
    }
}
