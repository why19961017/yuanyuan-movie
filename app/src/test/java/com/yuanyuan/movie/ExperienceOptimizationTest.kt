package com.yuanyuan.movie

import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.flexbox.FlexboxLayout
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.SourceActivity
import com.yuanyuan.movie.ui.library.LibraryFragment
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
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowPopupMenu
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class ExperienceOptimizationTest {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Before fun prepare() {
        Prefs.init(context)
        Db.init(context)
        Db.clearHistory()
        Db.clearFavorites()
        Prefs.saveSources(emptyList())
        Prefs.clearSearchHistory()
        HomeCacheStore.clear()
        BiliRankCache.clear()
        SourceCache.clear()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("offline").body("""{"list":[]}""".toResponseBody()).build()
        }.build()
    }

    @After fun cleanUp() {
        CmsApi.testClient = null
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(15L)
        }
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue("异步界面状态未按预期完成", check())
    }

    @Test fun detailChunksLongSeriesAndPreservesOriginalEpisodeIndicesOnReverse() {
        val episodes = (1..120).map { Episode("第${it}集", "http://127.0.0.1/$it.mp4") }
        val movie = Movie(
            name = "百集长剧", type = "国产剧", year = "2026", vodId = "120",
            sourceKey = "fixture", sourceName = "Mock",
            directLines = listOf(PlayLine("主线", episodes))
        )
        Db.saveHistory(movie, 72, 15_000L, 100_000L, "第73集", "主线")

        val intent = Intent(context, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(MovieGroup(movie, listOf(movie))))
        val controller = Robolectric.buildActivity(DetailActivity::class.java, intent).setup()
        try {
            val activity = controller.get()
            val rangeScroll = activity.findViewById<View>(R.id.episodeRangeScroll)
            val rangeRow = activity.findViewById<LinearLayout>(R.id.episodeRangeRow)
            val episodeBox = activity.findViewById<FlexboxLayout>(R.id.episodeBox)
            val orderBtn = activity.findViewById<TextView>(R.id.btnEpisodeOrder)

            await { rangeRow.childCount == 3 && episodeBox.childCount == 50 }
            assertEquals(View.VISIBLE, rangeScroll.visibility)
            assertEquals(View.VISIBLE, orderBtn.visibility)
            assertEquals(
                listOf("1-50", "51-100", "101-120"),
                (0 until rangeRow.childCount).map { (rangeRow.getChildAt(it) as TextView).text.toString() }
            )
            // 观看至第73集应自动打开 51-100 分段
            assertEquals("第51集", (episodeBox.getChildAt(0) as TextView).text.toString())

            // 切换到 1-50 分段
            rangeRow.getChildAt(0).performClick()
            assertEquals("第1集", (episodeBox.getChildAt(0) as TextView).text.toString())

            // 切换为倒序，第120集置顶，点击仍传入原始索引 119
            orderBtn.performClick()
            assertEquals("倒序 ⇅", orderBtn.text.toString())
            assertEquals("120-71", (rangeRow.getChildAt(0) as TextView).text.toString())
            assertEquals("第120集", (episodeBox.getChildAt(0) as TextView).text.toString())

            episodeBox.getChildAt(0).performClick()
            val started = shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, started.component?.className)
            assertEquals(119, started.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun homeContinueWatchingCardShowsEpisodeLabelAndProgressBar() {
        val movie = Movie(
            name = "进度条测试剧", type = "国产剧", year = "2026", vodId = "9",
            sourceKey = "fixture", remarks = "更新至10集"
        )
        Db.saveHistory(movie, 2, 45_000L, 100_000L, "第3集", "主线")

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val rails = activity.findViewById<ViewGroup>(R.id.railContainer)
            fun historyRail() = (0 until rails.childCount).map(rails::getChildAt).firstOrNull {
                it.findViewById<TextView>(R.id.railTitle)?.text == "继续观看"
            }
            await { historyRail() != null }
            val list = historyRail()!!.findViewById<RecyclerView>(R.id.railList)
            val adapter = list.adapter as PosterAdapter
            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(0))
            adapter.onBindViewHolder(holder, 0)
            assertEquals("看到 第3集 · 45%", holder.remarks.text.toString())
            assertEquals(View.VISIBLE, holder.remarks.visibility)
            assertEquals(View.VISIBLE, holder.posterProgress?.visibility)
            assertEquals(45, holder.posterProgress?.progress)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun searchResultsSortByDoubanAndLongPressDeletesSingleHistory() {
        Prefs.addSearchHistory("词条甲")
        Prefs.addSearchHistory("词条乙")
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            val body = if (url.queryParameter("wd") == "评分排序") {
                """{"pagecount":1,"list":[
                    {"vod_id":1,"vod_name":"普通样片","type_name":"电影","vod_douban_score":"7.2"},
                    {"vod_id":2,"vod_name":"高分样片","type_name":"电影","vod_douban_score":"9.3"}
                ]}"""
            } else """{"list":[]}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(body.toResponseBody()).build()
        }.build()
        Prefs.saveSources(listOf(Source("s1", "测试源", "https://search-sort.invalid/api")))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openTab(1)
            activity.supportFragmentManager.executePendingTransactions()

            val historyBox = activity.findViewById<FlexboxLayout>(R.id.historyBox)
            await { historyBox.childCount == 2 }
            val targetChip = (0 until historyBox.childCount)
                .map { historyBox.getChildAt(it) as TextView }
                .single { it.text.toString() == "词条甲" }
            assertTrue(targetChip.performLongClick())
            assertEquals(listOf("词条乙"), Prefs.searchHistory())

            val input = activity.findViewById<EditText>(R.id.searchInput)
            input.setText("评分排序")
            input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)
            val resultList = activity.findViewById<RecyclerView>(R.id.resultList)
            val adapter = resultList.adapter as PosterAdapter
            await { adapter.itemCount == 2 }

            val sortBtn = activity.findViewById<TextView>(R.id.btnSearchSort)
            assertEquals(View.VISIBLE, sortBtn.visibility)
            sortBtn.performClick()
            val menu = ShadowPopupMenu.getLatestPopupMenu().menu
            val doubanItem = (0 until menu.size()).map(menu::getItem).single { it.title == "豆瓣评分" }
            assertTrue(menu.performIdentifierAction(doubanItem.itemId, 0))
            await { adapter.currentList.first().name == "高分样片" }
            val holder = adapter.onCreateViewHolder(resultList, adapter.getItemViewType(0))
            adapter.onBindViewHolder(holder, 0)
            assertEquals("豆瓣 9.3", holder.sub.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun sourceManagerProbesLatencyConcurrentlyAndDisablesBrokenSources() {
        Prefs.saveSources(
            listOf(
                Source("ok", "健康源", "https://ok.invalid/api", enabled = true),
                Source("bad", "失效源", "https://bad.invalid/api", enabled = true)
            )
        )
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val host = chain.request().url.host
            val body = if (host == "ok.invalid") """{"list":[{"vod_id":1,"vod_name":"测试"}]}""" else "{}"
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(if (host == "ok.invalid") 200 else 500)
                .message("fixture")
                .body(body.toResponseBody()).build()
        }.build()

        val controller = Robolectric.buildActivity(SourceActivity::class.java).setup()
        try {
            val activity = controller.get()
            val testBtn = activity.findViewById<TextView>(R.id.btnTestSources)
            val summary = activity.findViewById<TextView>(R.id.tvSourceCheckSummary)
            val disableBtn = activity.findViewById<TextView>(R.id.btnDisableBroken)

            testBtn.performClick()
            await { testBtn.isEnabled && summary.text.toString().contains("接口响应 1 · 未通过 1") }
            assertEquals(View.VISIBLE, disableBtn.visibility)
            assertEquals("停用 1 项", disableBtn.text.toString())

            disableBtn.performClick()
            val cancel = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals(listOf("ok", "bad"), Prefs.enabledSources().map { it.key })
            cancel.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("ok", "bad"), Prefs.enabledSources().map { it.key })

            disableBtn.performClick()
            val confirm = ShadowDialog.getLatestDialog() as AlertDialog
            confirm.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(listOf("ok"), Prefs.enabledSources().map { it.key })
            assertEquals(listOf("ok", "bad"), Prefs.sources().map { it.key })
            assertEquals(View.GONE, disableBtn.visibility)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun libraryLongPressRemovesFavoriteAfterConfirmation() {
        val movie = Movie(name = "长按取藏测试片", type = "电影", year = "2026", vodId = "55")
        Db.saveFavorite(movie)

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.openLibrary(LibraryFragment.Section.FAVORITES)
            activity.supportFragmentManager.executePendingTransactions()
            val list = activity.findViewById<RecyclerView>(R.id.list)
            val adapter = list.adapter as PosterAdapter
            await { adapter.itemCount == 1 }

            val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(0))
            adapter.onBindViewHolder(holder, 0)
            assertTrue(holder.itemView.performLongClick())

            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            await { adapter.itemCount == 0 && Db.favorites().isEmpty() }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun playerSupportsReverseEpisodeOrderAndSleepCountdown() {
        val episodes = (1..5).map { Episode("第${it}集", "offline:$it") }
        val movie = Movie(name = "播放页优化剧", sourceKey = "fixture")
        val controller = Robolectric.buildActivity(
            PlayerActivity::class.java,
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_DETAIL, "{}")
                .putExtra(PlayerActivity.EXTRA_GROUP, "{}")
        ).create()
        try {
            val activity = controller.get()
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            call("bindViews")
            field("detail").set(activity, MovieDetail(movie, listOf(PlayLine("主线", episodes))))
            field("group").set(activity, MovieGroup(movie, listOf(movie)))
            var currentPos = 10_000L
            val fakePlayer = Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "getCurrentPosition" -> currentPos
                    "getDuration" -> 200_000L
                    "getPlaybackState" -> Player.STATE_READY
                    "getPlayWhenReady", "isPlaying" -> true
                    "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                    "seekTo" -> { currentPos = args!![0] as Long; null }
                    "setMediaItem" -> { currentPos = 0L; null }
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        Float::class.javaPrimitiveType -> 0f
                        else -> null
                    }
                }
            } as ExoPlayer
            field("player").set(activity, fakePlayer)
            call("setupGestures")
            call("setupPlayerControls")
            call("renderEpisodes")

            val episodeBox = activity.findViewById<LinearLayout>(R.id.episodeBox)
            val orderBtn = activity.findViewById<TextView>(R.id.btnPlayerEpisodeOrder)
            assertEquals(View.VISIBLE, orderBtn.visibility)
            assertEquals("第1集", (episodeBox.getChildAt(0) as TextView).text.toString())

            orderBtn.performClick()
            assertEquals("倒序 ⇅", orderBtn.text.toString())
            assertEquals("第5集", (episodeBox.getChildAt(0) as TextView).text.toString())
            episodeBox.getChildAt(0).performClick()
            assertEquals(4, field("episodeIndex").getInt(activity))

            val sleepChip = activity.findViewById<TextView>(R.id.tvSleepStatus)
            assertEquals(View.GONE, sleepChip.visibility)
            activity.findViewById<View>(R.id.btnSleepTimer).performClick()
            val dialog = field("optionsDialog").get(activity) as android.app.Dialog
            val column = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
            val list = column.getChildAt(1) as ListView
            list.performItemClick(null, 1, 1L)
            assertEquals(View.VISIBLE, sleepChip.visibility)
            assertTrue(sleepChip.text.toString().contains("定时暂停 · 剩余"))

            sleepChip.performClick()
            val dialog2 = field("optionsDialog").get(activity) as android.app.Dialog
            val list2 = (dialog2.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout).getChildAt(1) as ListView
            list2.performItemClick(null, 0, 0L)
            assertEquals(View.GONE, sleepChip.visibility)
        } finally {
            controller.destroy()
        }
    }
}
