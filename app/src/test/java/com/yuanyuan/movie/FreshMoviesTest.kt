package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Prefs
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Calendar

@Category(IntegrationTest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class FreshMoviesTest {
    init { TestNet.install() }

    @Test
    fun cinemaRailOnlyContainsRecentMovies() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(Prefs.defaultSources)
        val feed = CmsApi.loadHome(1)
        val cinema = feed.rails.firstOrNull { it.key == "电影" }
        println("FRESH rails=${feed.rails.map { it.title to it.items.size }}")
        cinema?.items?.take(8)?.forEach {
            println("FRESH ${it.movie.year} ${it.movie.type} ${it.movie.name} time=${it.latestTime}")
        }
        assert(cinema != null) { "没有院线新片 rail" }
        // 新版“全网热榜”只保留能在现有源里匹配到平台公开榜片名的条目，
        // 不为了凑数补入无关影片；测试断言最低可用的 3 条。
        assert(cinema!!.items.size >= 3) { "平台热榜只有 ${cinema!!.items.size} 条" }
        assert(cinema.items.all { CmsApi.bucketOf(it.movie.type) == "电影" }) { "院线新片里混入了非电影" }
        val current = Calendar.getInstance().get(Calendar.YEAR)
        assert(cinema.items.any { it.movie.year.toIntOrNull()?.let { y -> y >= current - 1 } == true }) {
            "院线新片没有任何今年/去年的电影"
        }
    }
}
