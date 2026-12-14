package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.CategoryActivity
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class TabsTest {

    @Test
    fun allTabsAndCategoryInflate() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(emptyList())

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(10) { shadowOf(Looper.getMainLooper()).idle() }

        listOf(1, 2, 3, 0).forEach { tab ->
            activity.openTab(tab)
            activity.supportFragmentManager.executePendingTransactions()
            repeat(12) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(20) }
            println("TAB_$tab OK")
        }

        val movie = Movie(name = "测试影片", type = "动作片", vodId = "1", sourceKey = "k", sourceName = "s", sourceApi = "http://x")
        val items = List(6) { movie.copy(name = "测试影片$it", vodId = "$it") }
        val groups = items.map { MovieGroup(it, listOf(it)) }
        val intent = Intent(ctx, CategoryActivity::class.java)
            .putExtra(CategoryActivity.EXTRA_TITLE, "电影")
            .putExtra(CategoryActivity.EXTRA_ITEMS, Json.gson.toJson(groups))
        Robolectric.buildActivity(CategoryActivity::class.java, intent).setup()
        repeat(10) { shadowOf(Looper.getMainLooper()).idle() }
        println("CATEGORY_OK")
    }
}
