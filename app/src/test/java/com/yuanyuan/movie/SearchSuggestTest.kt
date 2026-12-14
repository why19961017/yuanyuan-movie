package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.EditText
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.search.SearchSuggestAdapter
import okhttp3.OkHttpClient
import okhttp3.Protocol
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
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class SearchSuggestTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun prepare() {
        Prefs.init(context)
        Db.init(context)
        Db.clearHistory()
        Db.clearFavorites()
        Prefs.clearSearchHistory()
        Prefs.saveSources(emptyList())
        HomeCacheStore.clear()
        BiliRankCache.clear()
        PlatformLiveRank.clearBilibiliMemory()
        SourceCache.clear()
        SearchSuggester.clearCache()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("offline").body("""{"list":[]}""".toResponseBody()).build()
        }.build()
    }

    @After fun tearDown() {
        SearchSuggester.clearCache()
        BiliRankSync.clear()
        PlatformLiveRank.clearBilibiliMemory()
        CmsApi.testClient = null
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(25))
            if (check()) return
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("联想状态未按预期完成", check())
    }

    @Test fun singleAndPartialLocalSuggestionsRankByMatchAndOrigin() {
        Prefs.addSearchHistory("流浪地球2")
        Db.saveFavorite(Movie(name = "流浪者", type = "电影", year = "2024", vodId = "f1", sourceKey = "s1"))
        val cachedMovie = Movie(
            name = "太空流浪记", type = "科幻片", year = "2026", vodId = "h1",
            sourceKey = "s1", actors = "吴京, 刘德华"
        )
        val adultMovie = Movie(
            name = "流浪伦理片", type = "伦理片", year = "2026", vodId = "bad",
            sourceKey = "s1", actors = "泄露演员, 未知, 暂无, 内详"
        )
        val placeholderActors = Movie(
            name = "普通电影", type = "电影", year = "2026", vodId = "p1",
            sourceKey = "s1", actors = "未知, 暂无, 内详"
        )
        HomeCacheStore.save(
            HomeFeed(
                items = listOf(
                    MovieGroup(cachedMovie, listOf(cachedMovie)),
                    MovieGroup(adultMovie, listOf(adultMovie)),
                    MovieGroup(placeholderActors, listOf(placeholderActors))
                )
            )
        )

        val singleChar = SearchSuggester.localSuggestions("流")
        assertTrue(singleChar.none { it.title == "流浪伦理片" })
        assertTrue("成人片演员不应泄漏进联想", SearchSuggester.localSuggestions("泄露").isEmpty())
        assertTrue("占位词不应作为演员联想", SearchSuggester.localSuggestions("未知").none { it.origin == SuggestionOrigin.ACTOR })
        assertTrue("占位词不应作为演员联想", SearchSuggester.localSuggestions("暂无").none { it.origin == SuggestionOrigin.ACTOR })
        assertTrue("占位词不应作为演员联想", SearchSuggester.localSuggestions("内详").none { it.origin == SuggestionOrigin.ACTOR })
        val idxHistory = singleChar.indexOfFirst { it.title == "流浪地球2" && it.origin == SuggestionOrigin.HISTORY }
        val idxFav = singleChar.indexOfFirst { it.title == "流浪者" && it.origin == SuggestionOrigin.FAVORITE }
        val idxSub = singleChar.indexOfFirst { it.title == "太空流浪记" && it.origin == SuggestionOrigin.LIBRARY }
        assertTrue("应包含历史/收藏/片库匹配", idxHistory >= 0 && idxFav >= 0 && idxSub >= 0)
        assertTrue("历史前缀匹配应排在收藏前缀之前", idxHistory < idxFav)
        assertTrue("前缀匹配应排在中间子串之前", idxFav < idxSub)

        // 忽略标点模糊匹配内置热榜 + 高亮跨标点字符
        val fuzzy = SearchSuggester.localSuggestions("哈利波特")
        val harry = fuzzy.firstOrNull { it.title == "哈利·波特与魔法石" }
        assertNotNull("应忽略标点匹配热榜片名", harry)
        val highlighted = SearchSuggestAdapter.highlight("哈利·波特与魔法石", "哈利波特", 0xFFFFA563.toInt()) as Spanned
        val spans = highlighted.getSpans(0, highlighted.length, ForegroundColorSpan::class.java)
        assertEquals("应分别高亮『哈利』与『波特』", 2, spans.size)

        // 单字演员联想
        val actorHits = SearchSuggester.localSuggestions("吴")
        val wu = actorHits.firstOrNull { it.title == "吴京" && it.origin == SuggestionOrigin.ACTOR }
        assertNotNull("应支持单字演员联想", wu)
        assertTrue(wu!!.meta.contains("太空流浪记"))
    }

    @Test fun highlightHandlesExpandingUnicodeCaseWithoutOverflowOrDuplicateSpans() {
        val cases = listOf(
            "İstanbul" to "İ STANBUL",
            "İstanbul" to "İ.stanbul",
            "KİTAP" to "kİ tap",
            "İİİ" to "İ İ"
        )
        for ((title, query) in cases) {
            val spanned = SearchSuggestAdapter.highlight(title, query, 0xFFFFA563.toInt()) as Spanned
            val spans = spanned.getSpans(0, spanned.length, ForegroundColorSpan::class.java)
            assertEquals("连续高亮应合并为单个 span: $title / $query", 1, spans.size)
            assertEquals(0, spanned.getSpanStart(spans.single()))
            assertTrue(spanned.getSpanEnd(spans.single()) in 1..title.length)
        }
    }

    @Test fun typingShowsSuggestionsFillUpdatesInputAndSelectSubmitsSearch() {
        Prefs.addSearchHistory("哪吒之魔童降世")
        val cached = Movie(name = "哪吒之魔童闹海", type = "动画片", year = "2025", vodId = "nz2", sourceKey = "s1")
        HomeCacheStore.save(HomeFeed(items = listOf(MovieGroup(cached, listOf(cached)))))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()

            val input = activity.findViewById<EditText>(R.id.searchInput)
            val discover = activity.findViewById<View>(R.id.discoverPanel)
            val suggestPanel = activity.findViewById<View>(R.id.suggestPanel)
            val resultPanel = activity.findViewById<View>(R.id.resultPanel)
            val suggestList = activity.findViewById<RecyclerView>(R.id.suggestList)
            val adapter = suggestList.adapter as SearchSuggestAdapter

            input.setText("哪")
            assertEquals(View.VISIBLE, suggestPanel.visibility)
            assertEquals(View.GONE, discover.visibility)
            assertEquals(View.GONE, resultPanel.visibility)
            await { adapter.currentList.any { it.title == "哪吒之魔童降世" } && adapter.currentList.any { it.title == "哪吒之魔童闹海" } }

            // 验证高亮渲染与右侧填入按钮
            val targetIdx = adapter.currentList.indexOfFirst { it.title == "哪吒之魔童闹海" }
            val holder = adapter.onCreateViewHolder(suggestList, 0)
            adapter.onBindViewHolder(holder, targetIdx)
            val spanned = holder.title.text as Spanned
            assertTrue(spanned.getSpans(0, spanned.length, ForegroundColorSpan::class.java).isNotEmpty())

            holder.fill.performClick()
            assertEquals("哪吒之魔童闹海", input.text.toString())
            assertEquals(View.VISIBLE, suggestPanel.visibility)
            assertEquals(View.GONE, resultPanel.visibility)

            // 点击联想条目应立即执行搜索并关闭联想面板
            holder.itemView.performClick()
            assertEquals(View.GONE, suggestPanel.visibility)
            assertEquals(View.VISIBLE, resultPanel.visibility)

            // 在结果页修改关键词应重新进入联想面板
            input.setText("哪吒")
            assertEquals(View.GONE, resultPanel.visibility)
            assertEquals(View.VISIBLE, suggestPanel.visibility)

            // 按返回键收起联想面板回到发现页（仍在搜索 Tab）
            activity.onBackPressedDispatcher.onBackPressed()
            activity.supportFragmentManager.executePendingTransactions()
            assertFalse(activity.supportFragmentManager.findFragmentByTag("tab_1")!!.isHidden)
            assertEquals(View.GONE, suggestPanel.visibility)
            assertEquals(View.VISIBLE, discover.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun remoteAutocompleteMergesAfterDebounceCachesAndCancelsOnSubmit() {
        Prefs.saveSources(listOf(Source("s1", "测速源", "https://suggest.invalid/api")))
        val listQueries = CopyOnWriteArrayList<String>()
        val searchQueries = CopyOnWriteArrayList<String>()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val ac = url.queryParameter("ac")
            val wd = url.queryParameter("wd").orEmpty()
            val body = when {
                url.host == "suggest.invalid" && ac == "list" -> {
                    listQueries.add(wd)
                    when (wd) {
                        "狂" -> """{"list":[{"vod_id":10,"vod_name":"狂飙","type_name":"国产剧","vod_year":"2023"}]}"""
                        else -> """{"list":[]}"""
                    }
                }
                url.host == "suggest.invalid" && ac == "videolist" -> {
                    searchQueries.add(wd)
                    """{"pagecount":1,"list":[{"vod_id":20,"vod_name":"新片样片","type_name":"电影"}]}"""
                }
                else -> """{"list":[]}"""
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(body.toResponseBody()).build()
        }.build()

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()

            val input = activity.findViewById<EditText>(R.id.searchInput)
            val suggestList = activity.findViewById<RecyclerView>(R.id.suggestList)
            val adapter = suggestList.adapter as SearchSuggestAdapter

            input.setText("狂")
            await { adapter.currentList.any { it.title == "狂飙" && it.origin == SuggestionOrigin.REMOTE } }
            val hit = adapter.currentList.first { it.title == "狂飙" }
            assertEquals("2023 · 国产剧", hit.meta)
            assertEquals(1, listQueries.count { it == "狂" })

            // 清空后再次输入同一关键词应命中内存缓存，不重复请求 ac=list
            input.setText("")
            input.setText("狂")
            await { adapter.currentList.any { it.title == "狂飙" } }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
            assertEquals(1, listQueries.count { it == "狂" })

            // 输入后立即提交搜索应取消防抖中的 ac=list，仅触发 videolist 正式搜索
            input.setText("新")
            activity.findViewById<View>(R.id.btnSubmitSearch).performClick()
            await { searchQueries.contains("新") }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(350))
            assertFalse("直接提交后不应再触发防抖联想请求", listQueries.contains("新"))
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
