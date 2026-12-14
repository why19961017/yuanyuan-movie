package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Rail
import com.yuanyuan.movie.data.Source
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class HomeCacheStoreTest {
    private fun init() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(listOf(Source("a", "A源", "https://a.example/api", true)))
        HomeCacheStore.clear()
    }

    private fun sampleFeed(): HomeFeed {
        val movie = Movie(name = "缓存测试片", pic = "https://img.example/1.jpg", type = "电影", vodId = "1", sourceKey = "a")
        val group = MovieGroup(movie, listOf(movie))
        return HomeFeed(
            hero = listOf(group),
            rails = listOf(Rail("电影", "院线新片", "最近更新", listOf(group))),
            total = 1,
            items = listOf(group),
            categories = listOf("全部", "电影"),
            page = 1,
            hasMore = true
        )
    }

    @Test
    fun saveReadFreshAndClear() {
        init()
        HomeCacheStore.save(sampleFeed())
        val cached = HomeCacheStore.read()
        assertNotNull("保存后应能读到首页快照", cached)
        assertTrue("刚保存的快照应命中新鲜窗口", HomeCacheStore.isFresh(cached!!))
        assertTrue("启动页应识别到可用快照", HomeCacheStore.hasUsableCache())

        HomeCacheStore.clear()
        assertFalse("清理后不应再有快照", HomeCacheStore.hasUsableCache())
    }

    @Test
    fun sourceChangeInvalidatesFreshnessButKeepsFallback() {
        init()
        HomeCacheStore.save(sampleFeed())
        Prefs.saveSources(listOf(Source("b", "B源", "https://b.example/api", true)))
        val cached = HomeCacheStore.read()
        assertNotNull("片源变化时仍可先显示旧快照", cached)
        assertFalse("片源变化后不应把旧快照当成新鲜缓存", HomeCacheStore.isFresh(cached!!))
    }
}
