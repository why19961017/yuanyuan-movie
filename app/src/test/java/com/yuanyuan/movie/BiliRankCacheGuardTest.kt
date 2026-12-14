package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.BiliRankCache
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.RankSourceHealth
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlatformLiveRank
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.PlatformRankStore
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class BiliRankCacheGuardTest {
    private fun groups(n: Int, offset: Int = 0): List<MovieGroup> {
        val s = Prefs.enabledSources().first()
        return (offset until offset + n).map { i ->
            val m = Movie(name = "影片$i", sourceKey = s.key, sourceName = s.name, sourceApi = s.api, vodId = "v$i")
            MovieGroup(m, listOf(m), rank = i)
        }
    }

    @Test fun partialCannotReplaceCompleteAndDailyIntervalIs24h() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        BiliRankCache.clear()
        BiliRankCache.save(groups(97), 100)
        assertEquals(97, BiliRankCache.items().size)
        BiliRankCache.save(groups(22), 100)
        assertEquals("残榜不能覆盖完整榜", 97, BiliRankCache.items().size)
        assertEquals(TimeUnit.HOURS.toMillis(24), PlatformLiveRank.BILI_FRESH_MS)
        assertTrue(BiliRankCache.isComplete(groups(97), 100))
    }

    @Test fun existingRankOnlyUpdatesOrderWithoutNetwork() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        BiliRankCache.clear()
        val cached = groups(3).mapIndexed { i, g -> g.copy(rank = i + 1) }
        val entries = cached.map { PlatformRankStore.Entry(it.name, listOf("bilibili"), 10 - (it.rank ?: 0)) }
        val result = CmsApi.bilibiliRankItems(entries, cached)
        assertEquals(3, result.size)
        assertEquals(7, result.first().rank)
        assertEquals(cached.first().sources.first().sourceKey, result.first().sources.first().sourceKey)
    }



    @Test fun progressSurvivesAndIsClearedByCompleteSave() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        BiliRankCache.clear()
        BiliRankCache.saveProgress(groups(63), 100, System.currentTimeMillis())
        assertEquals(63, BiliRankCache.progressItems().size)
        assertEquals(0, BiliRankCache.items().size)
        BiliRankCache.save(groups(97), 100, System.currentTimeMillis())
        assertEquals(97, BiliRankCache.items().size)
        assertEquals(0, BiliRankCache.progressItems().size)
    }

    @Test fun cachedSingleSourceReusesMatchingHomeSourcesWithoutAddingASequel() {
        val title = "归途来信"
        val movie = Movie(name = title, type = "剧情片", year = "2024", sourceKey = "rank", vodId = "1", doubanId = 123L)
        val cached = MovieGroup(movie, listOf(movie), rank = 8)
        val other = movie.copy(name = title + "2024", sourceKey = "other", vodId = "2")
        val sequel = movie.copy(name = title + "2", sourceKey = "sequel", vodId = "3")
        val entries = listOf(PlatformRankStore.Entry(title, listOf("bilibili"), 3))
        val found = CmsApi.bilibiliPreview(entries, listOf(cached, MovieGroup(other, listOf(other)), MovieGroup(sequel, listOf(sequel))))
        assertEquals(setOf("rank", "other"), found.single().sources.map { it.sourceKey }.toSet())
        assertEquals(3, found.single().rank)
    }

    @Test fun movieRankRejectsSeriesAndLeavesAmbiguousMovieUnmatched() {
        val entry = PlatformRankStore.Entry("归途", listOf("bilibili"), 1)
        val film = Movie(name = entry.name, type = "剧情片", year = "2025", vodId = "film", sourceKey = "a")
        val show = film.copy(type = "国产剧", vodId = "show")
        val remake = film.copy(year = "2022", vodId = "remake")
        fun preview(vararg candidates: Movie) = CmsApi.bilibiliPreview(
            listOf(entry), candidates.map { MovieGroup(it, listOf(it)) }
        )
        assertEquals("film", preview(show, film).single().primarySource.vodId)
        assertTrue(preview(show).isEmpty())
        assertTrue(preview(film, remake).isEmpty())
    }

    @Test fun rankCacheReanchorsOnAStillEnabledSource() {
        Prefs.init(ApplicationProvider.getApplicationContext<Context>())
        val removed = Source("a", "已禁用", "https://old.invalid/api")
        val retained = Source("b", "仍启用", "https://current.invalid/api")
        Prefs.saveSources(listOf(removed, retained))
        BiliRankCache.clear()
        val first = Movie(name = "归途", type = "剧情片", year = "2025", vodId = "1",
            sourceKey = removed.key, sourceApi = removed.api)
        val second = first.copy(vodId = "2", sourceKey = retained.key, sourceApi = retained.api)
        BiliRankCache.save(listOf(MovieGroup(first, listOf(first, second), 1)), 1)
        Prefs.toggleSource(removed.key, false)
        assertEquals(listOf(second), BiliRankCache.items().single().sources)
        assertEquals(retained.key, BiliRankCache.items().single().primarySource.sourceKey)
        Prefs.saveSources(listOf(retained.copy(api = "https://new.invalid/api")))
        assertTrue(BiliRankCache.items().isEmpty())
    }

    @Test fun sourceHealthCoolsDownThenRecovers() {
        RankSourceHealth.reset()
        RankSourceHealth.fail("slow")
        assertTrue(RankSourceHealth.available("slow"))
        RankSourceHealth.fail("slow")
        assertFalse(RankSourceHealth.available("slow"))
        RankSourceHealth.success("slow")
        assertTrue(RankSourceHealth.available("slow"))
        RankSourceHealth.reset()
    }

    @Test fun reusesHomeMatchAndPublishesFastTitleBeforeASlowOneFinishes() = runBlocking {
        Prefs.init(ApplicationProvider.getApplicationContext<Context>())
        Prefs.saveSources(listOf(Source("custom", "离线源", "https://bili-progress.invalid/api")))
        BiliRankCache.clear()
        val local = groups(1).single()
        val titles = listOf(local.name, "快片", "慢片")
        val entries = titles.mapIndexed { i, title -> PlatformRankStore.Entry(title, listOf("bilibili"), i + 1) }
        val fastWasPublished = CountDownLatch(1)
        val slowSawProgress = AtomicBoolean()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val word = request.url.queryParameter("wd")
            val result = when (word) {
                "快片" -> listOf(mapOf("vod_id" to "2", "vod_name" to word, "type_name" to "剧情片"))
                "慢片" -> {
                    slowSawProgress.set(fastWasPublished.await(1_500, TimeUnit.MILLISECONDS))
                    emptyList()
                }
                else -> error("已在首页匹配的片名无须网络补搜")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(Json.gson.toJson(mapOf("list" to result)).toResponseBody()).build()
        }.build()
        try {
            val progress = mutableListOf<List<String>>()
            val result = CmsApi.bilibiliRankItems(HomeFeed(items = listOf(local)), entries) { groups ->
                progress.add(groups.map { it.name })
                if (groups.any { it.name == "快片" }) fastWasPublished.countDown()
            }
            assertEquals(listOf(local.name), progress.first())
            assertTrue(slowSawProgress.get())
            assertEquals(listOf(local.name, "快片"), result.map { it.name })
            assertEquals(listOf(1, 2), result.map { it.rank })
        } finally { CmsApi.testClient = null }
    }
}
