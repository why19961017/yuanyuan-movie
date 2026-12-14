package com.yuanyuan.movie

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.CatalogFacet
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.SourceActivity
import com.yuanyuan.movie.ui.dp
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
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h740dp-xhdpi")
class SearchRecoveryTest {
    private val source = Source("recovery", "合成片库", "https://recovery.invalid/catalog")
    private val query = "微光"
    private val requests = CopyOnWriteArrayList<String>()
    private val noHits = """{"pagecount":1,"list":[]}"""
    private val hits = """{"pagecount":1,"list":[
        {"vod_id":1,"vod_name":"微光山谷","type_name":"电影","vod_year":"2024","vod_area":"法国"},
        {"vod_id":2,"vod_name":"微光旅途","type_name":"电影","vod_year":"2025","vod_area":"日本"}]}"""
    @Volatile private var reply = hits
    private lateinit var controller: ActivityController<MainActivity>
    private val main get() = controller.get()
    private val input get() = main.findViewById<EditText>(R.id.searchInput)
    private val list get() = main.findViewById<RecyclerView>(R.id.resultList)
    private val results get() = list.adapter as PosterAdapter
    private val primary get() = main.findViewById<TextView>(R.id.btnEmptyOpenSources)
    private val secondary get() = main.findViewById<TextView>(R.id.btnEmptyBackHot)
    private val empty get() = main.findViewById<View>(R.id.resultEmpty).visibility == View.VISIBLE
    private val title get() = main.findViewById<TextView>(R.id.resultEmptyTitle).text.toString()

    @Before fun prepare() {
        Prefs.init(ApplicationProvider.getApplicationContext<Context>())
        Prefs.saveSources(emptyList())
        HomeCacheStore.clear()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val body = if (req.url.host == "recovery.invalid" && req.url.queryParameter("wd") == query) {
                requests.add(req.url.encodedPath)
                if (req.url.encodedPath == "/unresponsive") "{}" else reply
            } else noHits
            Response.Builder().protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .request(req).body(body.toResponseBody()).build()
        }.build()
        controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        main.openTab(1)
        main.supportFragmentManager.executePendingTransactions()
    }

    @After fun cleanUp() {
        if (::controller.isInitialized) controller.pause().stop().destroy()
        BiliRankSync.clear()
        CmsApi.testClient = null
    }

    private fun search(enabled: Boolean = true) {
        Prefs.saveSources(listOf(source.copy(enabled = enabled)))
        input.setText(query)
        assertTrue(main.findViewById<View>(R.id.btnSubmitSearch).performClick())
    }

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + 5_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(10)
        } while (System.nanoTime() < until)
        fail("requests=$requests, empty=$empty, title=$title, count=${results.itemCount}")
    }

    private fun roundTrip(change: () -> Unit = {}) {
        controller.pause().stop()
        change()
        controller.restart().start().resume()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun assertEmptyIcon(expected: Int) {
        val icon = main.findViewById<ImageView>(R.id.resultEmptyIcon)
        assertTrue(empty)
        assertEquals(View.VISIBLE, icon.visibility)
        assertEquals(expected, shadowOf(icon.drawable).createdFromResId)
        assertEquals(main.dp(42), icon.layoutParams.width)
        assertEquals(main.dp(42), icon.layoutParams.height)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, icon.importantForAccessibility)
        assertFalse(icon.isClickable || icon.isFocusable)
    }

    @Test fun retryReplacesPartialWarningWithOutageThenRecoversWithoutLeavingSearch() {
        val offline = Source("offline", "合成故障", "https://recovery.invalid/unresponsive")
        reply = noHits
        Prefs.saveSources(listOf(source, offline))
        input.setText(query)
        assertTrue(main.findViewById<View>(R.id.btnSubmitSearch).performClick())
        await { empty && title == "部分片源未响应" }
        assertEmptyIcon(R.drawable.ic_empty_partial)
        assertEquals("重新搜索", primary.text.toString())
        assertEquals("管理片源", secondary.text.toString())
        reply = "{}"
        assertTrue(primary.performClick())
        await { empty && title == "片源暂未响应" }
        assertEmptyIcon(R.drawable.ic_empty_unreachable)
        reply = hits
        assertTrue(primary.performClick())
        await { !empty && results.itemCount == 2 }
        assertEquals(query, input.text.toString())
        assertNull(shadowOf(main).peekNextStartedActivity())
    }

    private fun filterOutAll() {
        main.findViewById<View>(R.id.btnSearchFilter).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        fun spinners(v: View): List<Spinner> = when (v) {
            is Spinner -> listOf(v)
            is ViewGroup -> (0 until v.childCount).flatMap { spinners(v.getChildAt(it)) }
            else -> emptyList()
        }
        val fields = spinners(dialog.window!!.decorView)
        fun choose(facet: CatalogFacet, label: String) {
            val field = fields[facet.ordinal]
            field.setSelection((0 until field.count).single { field.getItemAtPosition(it) == label })
        }
        choose(CatalogFacet.AREA, "日本")
        choose(CatalogFacet.YEAR, "2024")
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        await { empty && results.itemCount == 0 }
    }

    @Test fun filteredEmptyRestoresLoadedResultsWithoutNewRequestsOrNavigation() {
        search()
        await { results.itemCount == 2 }
        val titles = results.currentList.map { it.name }
        filterOutAll()
        assertEmptyIcon(R.drawable.ic_empty_filter)
        assertEquals("清除筛选", primary.text.toString())
        primary.performClick()
        await { !empty && results.itemCount == 2 }
        assertEquals(titles, results.currentList.map { it.name })
        assertEquals(query, input.text.toString())
        assertFalse(main.findViewById<View>(R.id.btnSearchFilter).isSelected)
        assertNull(shadowOf(main).peekNextStartedActivity())
        assertEquals(listOf("/catalog"), requests.toList())
    }

    @Test fun enablingASourceRetriesTheSameQueryOnceAndNotOnOrdinaryResume() {
        search(enabled = false)
        await { empty && title == "没有启用片源" }
        assertEmptyIcon(R.drawable.ic_empty_sources)
        primary.performClick()
        assertEquals(SourceActivity::class.java.name, shadowOf(main).nextStartedActivity.component?.className)
        roundTrip { Prefs.toggleSource(source.key, true) }
        await { !empty && results.itemCount == 2 }
        roundTrip()
        assertEquals(query, input.text.toString())
        assertEquals(listOf("/catalog"), requests.toList())
    }

    @Test fun unresponsiveSourceOffersRetryInsteadOfLoadingAnotherPage() {
        reply = "{}"
        search()
        await { empty && title == "片源暂未响应" }
        assertEmptyIcon(R.drawable.ic_empty_unreachable)
        assertEquals("重新搜索", primary.text.toString())
        assertEquals(View.GONE, main.findViewById<View>(R.id.btnSearchMore).visibility)
        reply = hits
        primary.performClick()
        await { !empty && results.itemCount == 2 }
        assertEquals(listOf("/catalog", "/catalog"), requests.toList())
        assertNull(shadowOf(main).peekNextStartedActivity())
    }

    @Test fun noMatchEditsTheExistingQueryAndKeepsOrdinaryResumeQuiet() {
        reply = noHits
        search()
        await { empty && title == main.getString(R.string.search_no_matches) }
        assertEmptyIcon(R.drawable.ic_empty_no_match)
        roundTrip { Prefs.saveSources(listOf(source.copy(name = "仅改名"))) }
        assertTrue(empty)
        assertEquals("修改关键词", primary.text.toString())
        primary.performClick()
        assertEquals(query, input.text.toString())
        assertTrue(input.hasFocus())
        assertEquals(0, input.selectionStart)
        assertEquals(query.length, input.selectionEnd)
        assertNull(shadowOf(main).peekNextStartedActivity())
        assertEquals(listOf("/catalog"), requests.toList())
    }

    @Test fun unchangedSourcesDoNotRetryButChangedEndpointDoesWithoutCountChange() {
        reply = "{}"
        search()
        await { empty && title == "片源暂未响应" }
        secondary.performClick()
        assertEquals(SourceActivity::class.java.name, shadowOf(main).nextStartedActivity.component?.className)
        roundTrip { Prefs.saveSources(listOf(source.copy(name = "同一片库"))) }
        assertTrue(empty)
        assertEquals(listOf("/catalog"), requests.toList())
        secondary.performClick()
        assertEquals(SourceActivity::class.java.name, shadowOf(main).nextStartedActivity.component?.className)
        reply = hits
        roundTrip { Prefs.saveSources(listOf(source.copy(api = "https://recovery.invalid/changed"))) }
        await { !empty && results.itemCount == 2 }
        assertEquals(listOf("/catalog", "/changed"), requests.toList())
    }

    @Test fun normalPosterOpensDetailAndReturnsToSameListWithoutRequery() {
        search()
        await { results.itemCount == 2 }
        val titles = results.currentList.map { it.name }
        val card = results.onCreateViewHolder(list, results.getItemViewType(1))
        results.onBindViewHolder(card, 1)
        assertTrue(card.itemView.performClick())
        val intent = shadowOf(main).nextStartedActivity
        assertEquals(DetailActivity::class.java.name, intent.component?.className)
        assertTrue(intent.getStringExtra(DetailActivity.EXTRA_GROUP)!!.contains(titles[1]))
        roundTrip()
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.resultPanel).visibility)
        assertEquals(titles, results.currentList.map { it.name })
        assertEquals(query, input.text.toString())
        assertEquals(listOf("/catalog"), requests.toList())
    }

    @Test fun recreateKeepsSubmittedResultsInsteadOfReopeningSuggestions() {
        search()
        await { results.itemCount == 2 }
        val titles = results.currentList.map { it.name }
        controller.recreate()
        main.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(query, input.text.toString())
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.resultPanel).visibility)
        assertEquals(View.GONE, main.findViewById<View>(R.id.suggestPanel).visibility)
        await { results.itemCount == 2 }
        assertEquals(titles, results.currentList.map { it.name })
        assertEquals(listOf("/catalog"), requests.toList())
    }
}
