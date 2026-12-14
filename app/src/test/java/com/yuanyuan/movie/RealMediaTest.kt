package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Prefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class RealMediaTest {
    init { TestNet.install() }

    private val http = TestNet.client

    @Category(IntegrationTest::class)
    @Test
    fun everySourceGivesPlayableLineAndPoster() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(Prefs.defaultSources)

        val bad = mutableListOf<String>()
        println("KEY | MOVIE | LINES | ALL_PLAYABLE | MANIFEST | POSTER")
        runBlocking {
            Prefs.enabledSources().forEach { s ->
                val latest = runCatching { withContext(Dispatchers.IO) { CmsApi.latest(s, 1) } }
                    .onFailure { println("ERR ${s.key}: ${it::class.simpleName} ${it.message}") }
                    .getOrDefault(emptyList())
                val movie = latest.firstOrNull() ?: run { bad.add("${s.name}:最新页空"); return@forEach }
                val detail = runCatching { withContext(Dispatchers.IO) { CmsApi.detail(movie) } }.getOrNull()

                val lines = detail?.lines.orEmpty()
                val allPlayable = lines.isNotEmpty() && lines.all { l -> l.episodes.all { CmsApi.isPlayableUrl(it.url) } }
                val manifestOk = lines.firstOrNull()?.episodes?.firstOrNull()?.url?.let { url ->
                    (1..2).any {
                        runCatching {
                            http.newCall(Request.Builder().url(url).header("User-Agent", CmsApi.UA).build())
                                .execute().use { r -> r.isSuccessful && (r.body?.string()?.startsWith("#EXTM3U") == true) }
                        }.getOrDefault(false)
                    }
                } ?: false
                val posterOk = movie.pic.takeIf { it.isNotBlank() }?.let { pic ->
                    (1..2).any {
                        runCatching {
                            http.newCall(Request.Builder().url(pic).header("User-Agent", CmsApi.UA)
                                .header("Accept", "image/avif,image/webp,image/apng,image/*,*/*;q=0.8").build())
                                .execute().use { r -> r.isSuccessful && (r.body?.bytes()?.isNotEmpty() == true) }
                        }.getOrDefault(false)
                    }
                } ?: false

                println("${s.key} | ${movie.name.take(10)} | ${lines.size} | $allPlayable | $manifestOk | $posterOk")
                if (!allPlayable) bad.add("${s.name}:无可播线路")
                if (!manifestOk) bad.add("${s.name}:m3u8拉取失败")
                if (!posterOk) bad.add("${s.name}:封面拉取失败")
            }
        }
        assert(bad.isEmpty()) { "实测不通过：$bad" }
    }

    @Test
    fun shareUrlIsNotPlayable() {
        assert(!CmsApi.isPlayableUrl("https://hn.bfvvs.com/play/e73Aj7je"))
        assert(!CmsApi.isPlayableUrl("https://super.ffzy-online6.com/share/752071470c18b75b3e314a09a64953b3"))
        assert(CmsApi.isPlayableUrl("https://hn.bfvvs.com/play/e73Aj7je/index.m3u8"))
        assert(CmsApi.isPlayableUrl("https://x.com/a.mp4?token=1"))
    }
}
