package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.HistoryAdapter
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.library.LibraryFragment
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class ViewingFlowTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()
    private val episodes = (1..3).map { Episode("第${it}集", "http://127.0.0.1/$it.mp4") }
    private val movie = Movie(name = "续播样片", year = "2025", type = "国产剧", vodId = "42",
        sourceKey = "fixture", directLines = listOf(PlayLine("主线", episodes), PlayLine("备用", episodes.reversed())))

    @Before fun prepare() {
        Prefs.init(context)
        Prefs.saveSources(emptyList())
        Db.init(context)
    }

    private fun await(condition: () -> Boolean) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(15)
        } while (System.nanoTime() < until)
        assertTrue("页面状态未按预期更新", condition())
    }

    private fun detailIntent(resume: Boolean) = Intent(context, DetailActivity::class.java)
        .putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(MovieGroup(movie, listOf(movie))))
        .putExtra(DetailActivity.EXTRA_RESUME, resume)

    @Test fun homeSearchFocusesAndBackReturnsToSearchBeforeHome() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val main = controller.get()
            main.supportFragmentManager.executePendingTransactions()
            main.findViewById<View>(R.id.searchBar).performClick()
            val input = main.findViewById<EditText>(R.id.searchInput)
            assertTrue(input.hasFocus())
            input.setText("换片")
            assertTrue(main.findViewById<View>(R.id.btnSubmitSearch).performClick())
            val results = main.findViewById<View>(R.id.resultPanel)
            assertEquals(View.VISIBLE, results.visibility)
            main.onBackPressedDispatcher.onBackPressed()
            main.supportFragmentManager.executePendingTransactions()
            assertFalse(main.supportFragmentManager.findFragmentByTag("tab_1")!!.isHidden)
            assertEquals(View.GONE, results.visibility)
            assertEquals("换片", input.text.toString())

            main.findViewById<View>(R.id.btnClear).performClick()
            assertTrue(input.hasFocus())
            input.setText("下一部")
            input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
            input.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
            assertEquals(View.VISIBLE, results.visibility)
            input.setText("")
            assertEquals(View.GONE, results.visibility)
            assertEquals(View.GONE, main.findViewById<View>(R.id.btnSubmitSearch).visibility)
            main.onBackPressedDispatcher.onBackPressed()
            main.supportFragmentManager.executePendingTransactions()
            assertFalse(main.supportFragmentManager.findFragmentByTag("tab_0")!!.isHidden)
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun historyContinueOpensSavedEpisodeAndCardStillOpensDetails() {
        Db.saveHistory(movie, 0, 42_000, 100_000, "第1集", "备用")
        val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val main = mainController.get()
            main.openLibrary(LibraryFragment.Section.HISTORY)
            main.supportFragmentManager.executePendingTransactions()
            val list = main.findViewById<RecyclerView>(R.id.list)
            val adapter = list.adapter as HistoryAdapter
            await { adapter.itemCount == 1 }
            val row = adapter.onCreateViewHolder(list, 0)
            adapter.onBindViewHolder(row, 0)
            row.itemView.performClick()
            assertFalse(shadowOf(main).nextStartedActivity.getBooleanExtra(DetailActivity.EXTRA_RESUME, false))
            assertTrue(row.action.performClick())
            val detail = Robolectric.buildActivity(DetailActivity::class.java, shadowOf(main).nextStartedActivity).setup()
            try {
                val activity = detail.get()
                await { shadowOf(activity).peekNextStartedActivity() != null }
                val player = shadowOf(activity).nextStartedActivity
                assertEquals(PlayerActivity::class.java.name, player.component?.className)
                assertEquals(1, player.getIntExtra(PlayerActivity.EXTRA_LINE, -1))
                assertEquals(2, player.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
                assertTrue(activity.isFinishing)
            } finally { detail.pause().stop().destroy() }
        } finally { mainController.pause().stop().destroy() }
    }

    @Test fun homeContinueCardRequestsPlaybackInOneTap() {
        Db.saveHistory(movie, 1, 42_000, 100_000, "第2集", "主线")
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val main = controller.get()
            main.supportFragmentManager.executePendingTransactions()
            val rails = main.findViewById<ViewGroup>(R.id.railContainer)
            fun historyRail() = (0 until rails.childCount).map(rails::getChildAt).firstOrNull {
                it.findViewById<TextView>(R.id.railTitle)?.text == "继续观看"
            }
            await { historyRail() != null }
            val list = historyRail()!!.findViewById<RecyclerView>(R.id.railList)
            val adapter = list.adapter as PosterAdapter
            val card = adapter.onCreateViewHolder(list, adapter.getItemViewType(0))
            adapter.onBindViewHolder(card, 0)
            card.itemView.performClick()
            assertTrue(shadowOf(main).nextStartedActivity.getBooleanExtra(DetailActivity.EXTRA_RESUME, false))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun missingSavedEpisodeLetsViewerChooseInsteadOfStartingAnotherEpisode() {
        Db.saveHistory(movie, 1, 17_000, 100_000, "第4集", "主线")
        val controller = Robolectric.buildActivity(DetailActivity::class.java, detailIntent(true)).setup()
        try {
            val detail = controller.get()
            await { detail.findViewById<TextView>(R.id.tvPlayLabel).text == "立即播放" &&
                detail.findViewById<View>(R.id.btnPlay).isEnabled }
            assertNull(shadowOf(detail).peekNextStartedActivity())
            assertFalse(detail.isFinishing)
            detail.findViewById<View>(R.id.btnPlay).performClick()
            detail.findViewById<View>(R.id.btnPlay).performClick()
            assertEquals(0, shadowOf(detail).nextStartedActivity.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
            assertNull(shadowOf(detail).peekNextStartedActivity())
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun detailUsesLatestEpisodeAfterReturningFromPlayer() {
        Db.saveHistory(movie, 0, 8_000, 100_000)
        val controller = Robolectric.buildActivity(DetailActivity::class.java, detailIntent(false)).setup()
        try {
            val detail = controller.get()
            val label = detail.findViewById<TextView>(R.id.tvPlayLabel)
            await { label.text == "继续观看 · 第1集" }
            detail.findViewById<View>(R.id.btnPlay).performClick()
            assertEquals(0, shadowOf(detail).nextStartedActivity.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
            controller.pause().stop()
            Db.saveHistoryAsync(movie, 2, 27_000, 100_000, "第3集", "主线")
            controller.restart().start().resume()
            await { label.text == "继续观看 · 第3集" }
            detail.findViewById<View>(R.id.btnPlay).performClick()
            assertEquals(2, shadowOf(detail).nextStartedActivity.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
        } finally { controller.pause().stop().destroy() }
    }

    @Test fun v236DatabaseKeepsFavoritesAndPositionThroughUpgrade() {
        context.deleteDatabase("yuanyuan.db")
        val data = Json.gson.toJson(movie)
        context.openOrCreateDatabase("yuanyuan.db", Context.MODE_PRIVATE, null).use { old ->
            old.execSQL("CREATE TABLE history (name TEXT PRIMARY KEY, data TEXT, ep INTEGER, pos INTEGER, dur INTEGER, updated INTEGER)")
            old.execSQL("CREATE TABLE favorite (name TEXT PRIMARY KEY, data TEXT, added INTEGER)")
            old.execSQL("INSERT INTO history VALUES (?, ?, 2, 31000, 100000, 1)", arrayOf(movie.matchName, data))
            old.execSQL("INSERT INTO favorite VALUES (?, ?, 1)", arrayOf(movie.matchName, data))
            old.version = 1
        }
        Db.init(context)
        val history = checkNotNull(Db.historyOf(movie))
        assertEquals(31_000L, history.position)
        assertEquals("", history.episodeName)
        assertEquals(movie, Db.favorites().single())
        val controller = Robolectric.buildActivity(DetailActivity::class.java, detailIntent(true)).setup()
        try {
            val detail = controller.get()
            await { shadowOf(detail).peekNextStartedActivity() != null }
            assertEquals(2, shadowOf(detail).nextStartedActivity.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
        } finally { controller.pause().stop().destroy() }
        assertNull(Db.historyOf(movie.copy(year = "1995", vodId = "remake")))
    }
}
