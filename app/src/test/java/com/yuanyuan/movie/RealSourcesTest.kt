package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Category(IntegrationTest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class RealSourcesTest {
    init { TestNet.install() }

    @Test
    fun allBuiltinSourcesWork() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(Prefs.defaultSources)

        val failures = mutableListOf<String>()
        println("KEY | NAME | LATEST | SEARCH | LINES | M3U8")
        runBlocking {
            Prefs.enabledSources().forEach { s ->
                val latest = runCatching { withContext(Dispatchers.IO) { CmsApi.latest(s, 1) } }.getOrDefault(emptyList())
                var search = emptyList<com.yuanyuan.movie.data.Movie>()
                for (kw in listOf("流浪地球", "复仇者联盟", "庆余年")) {
                    val got = runCatching {
                        withContext(Dispatchers.IO) { CmsApi.searchSource(s, kw) }
                    }.getOrDefault(emptyList())
                    if (got.size > search.size) search = got
                    if (search.isNotEmpty()) break
                }
                var detail: com.yuanyuan.movie.data.MovieDetail? = null
                repeat(2) { attempt ->
                    detail = latest.firstOrNull()?.let { m ->
                        runCatching { withContext(Dispatchers.IO) { CmsApi.detail(m) } }.getOrNull()
                    }
                    if (detail?.lines?.any { it.episodes.any { e -> e.url.contains(".m3u8") } } == true) return@repeat
                    if (attempt == 0) Thread.sleep(500)
                }
                val lines = detail?.lines?.size ?: 0
                val hasM3u8 = detail?.lines?.any { line -> line.episodes.any { it.url.contains(".m3u8") } } == true
                println("${s.key} | ${s.name} | ${latest.size} | ${search.size} | $lines | $hasM3u8")
                if (latest.isEmpty() || search.isEmpty() || !hasM3u8) failures.add(s.name)
            }
        }
        assert(failures.isEmpty()) { "以下内置源实测失败：$failures" }
    }
}
