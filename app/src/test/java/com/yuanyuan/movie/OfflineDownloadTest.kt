package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.test.core.app.ApplicationProvider
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.yuanyuan.movie.data.CastRelay
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflineCastMedia
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.PlaybackQuality
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.robolectric.Robolectric
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.Inet4Address
import java.net.Proxy
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class OfflineDownloadTest {
    private var cacheFixture: CacheFixture? = null

    private class CacheFixture(context: Context) {
        private val database = StandaloneDatabaseProvider(context)
        val cache = SimpleCache(Files.createTempDirectory(context.cacheDir.toPath(), "download-fixture").toFile(),
            NoOpCacheEvictor(), database)
        private val workers = Executors.newFixedThreadPool(2)
        val manager = DownloadManager(context, database, cache, DefaultHttpDataSource.Factory(), workers).apply {
            setRequirements(Requirements(0))
            resumeDownloads()
        }
        val readOnly = CacheDataSource.Factory().setCache(cache).setCacheWriteDataSinkFactory(null)

        fun close() {
            manager.release()
            workers.shutdown()
            cache.release()
        }
    }

    @After fun closeCacheFixture() { cacheFixture?.close() }

    @Test fun selectedHlsVariantMustBeComplete() = runBlocking {
        var end = true
        var highestComplete = true
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val content = if (req.url.encodedPath.endsWith("/part.ts")) {
                "video-fragment"
            } else if (req.url.encodedPath.endsWith("/main.m3u8")) {
                "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=600000,RESOLUTION=640x360\nsd.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1920x1080\nhd.m3u8\n" +
                    "#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160\nuhd.m3u8\n"
            } else "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\npart.ts\n" +
                if (end && (highestComplete || req.url.encodedPath != "/uhd.m3u8")) "#EXT-X-ENDLIST\n" else ""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(content.toResponseBody()).build()
        }.build()
        try {
            val movie = Movie(name = "缓存样片", year = "2026")
            val episode = Episode("正片", "https://fixture.invalid/main.m3u8")
            val request = OfflineDownloads.request(movie, episode)
            assertEquals(MimeTypes.APPLICATION_M3U8, request.mimeType)
            assertEquals(2, request.streamKeys.single().streamIndex)
            assertEquals("2160p", OfflineDownloads.label(request).resolution)
            assertEquals("缓存样片", OfflineDownloads.label(request).title)
            highestComplete = false
            assertEquals(1, OfflineDownloads.request(movie, episode).streamKeys.single().streamIndex)
            end = false
            assertTrue(runCatching { OfflineDownloads.request(movie, episode) }.isFailure)
        } finally { CmsApi.testClient = null }
    }

    @Test fun partiallyGroupedSeriesStillFindsAndChoosesTheSharpestDownload() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        val sources = (1..4).map {
            Source("quality$it", "测试源$it", "https://fixture.invalid/source$it")
        }
        Prefs.saveSources(sources)
        val title = "样片短剧"
        val base = Movie(title, pic = "https://fixture.invalid/p1234567890.jpg", type = "国产剧", year = "2011",
            doubanId = 8121L, vodId = "1", sourceKey = sources.first().key, sourceApi = sources.first().api,
            episodeTotal = 1, remarks = "第44集")
        val known = (0..2).map { index ->
            base.copy(sourceKey = sources[index].key, sourceApi = sources[index].api, vodId = (index + 1).toString())
        }
        fun cms(id: Int, path: String) = """{"list":[{"vod_id":$id,"vod_name":"$title","type_name":"国产剧",
            "vod_year":"2011","vod_pic":"https://fixture.invalid/p1234567890.jpg","vod_douban_id":"8121",
            "vod_total":"44","vod_play_url":"EP.2\u0024https://fixture.invalid/$path"}]}"""
        val inspected = CopyOnWriteArrayList<String>()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            val (code, body) = when (path) {
                "/source2" -> 200 to cms(2, "broken8k.m3u8")
                "/source3" -> 200 to cms(3, "bad3.mp4")
                "/source4" -> 200 to cms(4, "better.m3u8")
                "/better.m3u8" -> 200 to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=3840x2160\nbetterChild.m3u8\n"
                "/betterChild.m3u8" -> 200 to "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nclip.ts\n#EXT-X-ENDLIST\n"
                "/broken8k.m3u8" -> 200 to "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=16000000,RESOLUTION=7680x4320\nbrokenChild.m3u8\n"
                "/brokenChild.m3u8" -> 200 to "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4,\nmissing.ts\n#EXT-X-ENDLIST\n"
                "/clip.ts" -> 200 to "video-fragment"
                "/source1" -> 200 to """{"list":[]}"""
                else -> 404 to ""
            }
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
            if (path == "/lower.mp4") {
                response.code(200).header("Content-Type", "video/mp4")
                    .body(ByteArray(24) { 6 }.toResponseBody()).build()
            } else response.code(code).body(body.toResponseBody()).build()
        }.build()
        try {
            val original = PlayLine("默认", listOf(Episode("第2集", "https://fixture.invalid/bad1.mp4")))
            val lower = PlayLine("备用", listOf(Episode("02", "https://fixture.invalid/lower.mp4")))
            var ready: DownloadRequest? = null
            val result = OfflineDownloads.prepareBatch(MovieDetail(base, listOf(original, lower)), MovieGroup(base, known),
                0, listOf(0), inspect = {
                    inspected.add(it.uri.path.orEmpty())
                    PlaybackQuality(1920, 1080, 20_000)
                }) { ready = it; true }
            assertEquals(OfflineDownloads.BatchResult(1, 0, 0), result)
            assertEquals("/better.m3u8", ready?.uri?.path)
            assertEquals("2160p", OfflineDownloads.label(checkNotNull(ready)).resolution)
            assertEquals(listOf("/lower.mp4"), inspected)
        } finally { CmsApi.testClient = null }
    }

    @Test fun batchTriesOtherLinesAndSourcesForTheSameEpisode() = runBlocking {
        val visited = CopyOnWriteArrayList<String>()
        val requests = CopyOnWriteArrayList<DownloadRequest>()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val path = req.url.encodedPath
            visited.add(path)
            val response = Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
            when (path) {
                "/remote" -> response.body("""{"list":[{"vod_id":"2","vod_name":"下载样剧","type_name":"国产剧",
                    "vod_year":"2026","vod_douban_id":"9051","vod_play_from":"备用",
                    "vod_play_url":"02\u0024https://fixture.invalid/wrong.mp4#03\u0024https://fixture.invalid/correct3.mp4"}]}"""
                    .toResponseBody("application/json".toMediaType()))
                "/live.m3u8" -> response.body("#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\npart.ts\n".toResponseBody())
                "/first", "/correct3.mp4" -> response.body(ByteArray(24) { 5 }.toResponseBody("video/mp4".toMediaType()))
                    .header("Content-Type", "video/mp4")
                else -> response.body("<html>不可用</html>".toResponseBody("text/html".toMediaType()))
                    .header("Content-Type", "text/html")
            }.build()
        }.build()
        try {
            val primary = Movie(name = "下载样剧", type = "国产剧", year = "2026", doubanId = 9051L,
                vodId = "1", sourceKey = "primary", sourceApi = "https://fixture.invalid/main")
            val alternate = primary.copy(vodId = "2", sourceKey = "alternate", sourceApi = "https://fixture.invalid/remote")
            val main = PlayLine("主线", listOf(
                Episode("第1集", "https://fixture.invalid/live.m3u8"),
                Episode("第2集", "https://fixture.invalid/unselected.mp4"),
                Episode("第3集", "https://fixture.invalid/bad3.mp4")
            ))
            val backup = PlayLine("本源备用", listOf(Episode("01", "https://fixture.invalid/first")))
            val batch = OfflineDownloads.prepareBatch(MovieDetail(primary, listOf(main, backup)),
                MovieGroup(primary, listOf(primary, alternate)), 0, listOf(0, 2)) { requests.add(it) }
            assertEquals(OfflineDownloads.BatchResult(2, 0, 0), batch)
            assertEquals(mapOf("第1集" to "/first", "第3集" to "/correct3.mp4"),
                requests.associate { OfflineDownloads.label(it).episode to it.uri.path })
            assertTrue(requests.all { it.mimeType == MimeTypes.VIDEO_MP4 })
            assertFalse(visited.any { it == "/wrong.mp4" || it == "/unselected.mp4" })
        } finally { CmsApi.testClient = null }
    }

    @Test fun aRemovedPreparationDoesNotEnqueueAfterCheckingTheSource() = runBlocking {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .header("Content-Type", "video/mp4").body(ByteArray(24) { 5 }.toResponseBody()).build()
        }.build()
        try {
            val line = PlayLine("主线", (1..2).map { Episode("第${it}集", "https://fixture.invalid/$it.mp4") })
            val movie = Movie(name = "删除任务样片", type = "国产剧", directLines = listOf(line))
            val queued = ArrayList<String>()
            var removed = false
            OfflineDownloads.prepareBatch(MovieDetail(movie, listOf(line)), MovieGroup(movie, listOf(movie)), 0,
                listOf(0, 1), onProgress = { index, checked, _ -> if (index == 0 && checked > 0) removed = true },
                stillWanted = { it != 0 || !removed }
            ) { queued.add(OfflineDownloads.label(it).episode) }
            assertTrue(removed)
            assertEquals(listOf("第2集"), queued)
        } finally { CmsApi.testClient = null }
    }

    @Test fun completedDownloadCanBeReadAfterUpstreamCloses() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val bytes = ByteArray(2048) { (it % 211).toByte() }
        val server = ServerSocket(0, 10, InetAddress.getByName("127.0.0.1"))
        try {
            Thread {
                repeat(2) {
                    runCatching {
                        server.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader()
                            while (reader.readLine()?.isNotEmpty() == true) Unit
                            val output = socket.getOutputStream()
                            output.write(("HTTP/1.1 200 OK\r\nContent-Length: " + bytes.size +
                                "\r\nContent-Type: video/mp4\r\nConnection: close\r\n\r\n").encodeToByteArray())
                            output.write(bytes)
                            output.flush()
                        }
                    }
                }
            }.apply { isDaemon = true }.start()
            val request = runBlocking {
                OfflineDownloads.request(Movie(name = "缓存样片"),
                    Episode("正片", "http://127.0.0.1:" + server.localPort + "/movie.mp4"))
            }
            val fixture = CacheFixture(context).also { cacheFixture = it }
            val manager = fixture.manager
            manager.addDownload(request)
            val until = System.nanoTime() + 8_000_000_000L
            while (System.nanoTime() < until && manager.downloadIndex.getDownload(request.id)?.state != Download.STATE_COMPLETED) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertEquals(Download.STATE_COMPLETED, manager.downloadIndex.getDownload(request.id)?.state)
            server.close()
            val source = fixture.readOnly.createDataSource()
            try {
                source.open(DataSpec(request.uri))
                assertArrayEquals(bytes, DataSourceUtil.readToEnd(source))
            } finally { source.close() }
            val loopback = InetAddress.getByName("127.0.0.1") as Inet4Address
            val media = OfflineCastMedia(request, fixture.cache, fixture.readOnly)
            runBlocking { CastRelay.openCached(loopback, loopback, media) }.use { relay ->
                val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(4, TimeUnit.SECONDS).build()
                http.newCall(Request.Builder().url(relay.url).head().build()).execute().use {
                    assertEquals("2048", it.header("Content-Length"))
                    assertEquals(200, it.code)
                }
                http.newCall(Request.Builder().url(relay.url).header("Range", "bytes=4-9").build()).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 4-9/2048", it.header("Content-Range"))
                    assertArrayEquals(bytes.copyOfRange(4, 10), it.body!!.bytes())
                }
            }
        } finally { server.close() }
    }

    @Test fun offlineHlsRelayExposesOnlyTheDownloadedVideoAndAudio() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val http = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(4, TimeUnit.SECONDS).build()
        val fixture = CacheFixture(context).also { cacheFixture = it }
        val manager = fixture.manager
        val request = CastHttpFixture().use { upstream ->
            upstream.route("/root.m3u8") { it.reply(body = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="a",NAME="主音轨",DEFAULT=YES,URI="audio.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
                sd.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160,AUDIO="a"
                uhd.m3u8
            """.trimIndent()) }
            fun manifest(segment: String) = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXTINF:4.0,\n$segment\n#EXT-X-ENDLIST\n"
            upstream.route("/uhd.m3u8") { it.reply(body = manifest("video.ts")) }
            upstream.route("/audio.m3u8") { it.reply(body = manifest("main.aac")) }
            upstream.route("/video.ts") { it.reply(body = "video-bytes", mime = "video/mp2t") }
            upstream.route("/main.aac") { it.reply(body = "audio-bytes", mime = "audio/aac") }
            val item = DownloadRequest.Builder("offline-hls-fixture", android.net.Uri.parse(upstream.url + "/root.m3u8"))
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setStreamKeys(listOf(StreamKey(0, 1), StreamKey(1, 0))).build()
            manager.addDownload(item)
            await { manager.downloadIndex.getDownload(item.id)?.state == Download.STATE_COMPLETED }
            item
        }
        fun text(url: String) = http.newCall(Request.Builder().url(url).build()).execute().use {
            assertEquals(200, it.code)
            it.body!!.string()
        }
        fun firstPath(playlist: String) = playlist.lineSequence().first { it.isNotBlank() && !it.startsWith("#") }
        val address = InetAddress.getByName("127.0.0.1") as Inet4Address
        val media = OfflineCastMedia(request, fixture.cache, fixture.readOnly)
        runBlocking { CastRelay.openCached(address, address, media) }.use { relay ->
            val base = relay.url.toHttpUrl()
            val master = text(relay.url)
            assertTrue("3840x2160" in master)
            assertFalse("1280x720" in master || request.uri.host.orEmpty() in master)
            val video = base.resolve(firstPath(master))!!
            assertEquals("video-bytes", text(video.resolve(firstPath(text(video.toString()))).toString()))
            val audio = base.resolve(Regex("""URI="([^"]+)"""").find(master)!!.groupValues[1])!!
            assertEquals("audio-bytes", text(audio.resolve(firstPath(text(audio.toString()))).toString()))
        }
    }

    @Test fun theDownloadsEntryKeepsFavoritesAndHistoryWithinTheSameScreen() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val controller = Robolectric.buildActivity(MainActivity::class.java, MainActivity.downloadsIntent(context)).create().start()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            assertEquals("已下载", activity.findViewById<android.widget.TextView>(R.id.tvLibrary).text.toString())
            val tabs = activity.findViewById<TabLayout>(R.id.tabs)
            assertEquals(listOf("下载", "收藏", "历史"), (0 until tabs.tabCount).map { tabs.getTabAt(it)?.text.toString() })
            assertEquals(0, tabs.selectedTabPosition)
            val list = activity.findViewById<RecyclerView>(R.id.list)
            val downloads = list.adapter
            tabs.getTabAt(1)!!.select()
            assertNotSame(downloads, list.adapter)
            tabs.getTabAt(2)!!.select()
            assertEquals(2, tabs.selectedTabPosition)
            activity.findViewById<android.view.View>(R.id.navLibrary).performClick()
            assertEquals(0, tabs.selectedTabPosition)
        } finally { controller.stop().destroy() }
    }

    @Test fun theDetailPageSwitchesSourcesWhenItCannotLoadEpisodes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        val original = Movie("选集切源样片", type = "国产剧", year = "2026", vodId = "1", sourceKey = "broken",
            sourceApi = "https://fixture.invalid/broken", sourceName = "旧测试源", doubanId = 8893)
        val standby = original.copy(vodId = "2", sourceKey = "standby",
            sourceApi = "https://fixture.invalid/standby", sourceName = "可用测试源")
        Prefs.saveSources(listOf(original, standby).map { Source(it.sourceKey, it.sourceName, it.sourceApi) })
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val row = when (request.url.encodedPath) {
                "/broken" -> original to ""
                else -> standby to "第1集\u0024https://fixture.invalid/first.mp4#第2集\u0024https://fixture.invalid/second.mp4"
            }
            val body = if (request.url.queryParameter("ids") != null) Json.gson.toJson(mapOf("list" to listOf(
                mapOf("vod_id" to row.first.vodId, "vod_name" to row.first.name, "type_name" to row.first.type,
                    "vod_year" to row.first.year, "vod_douban_id" to row.first.doubanId, "vod_play_url" to row.second)
            ))) else """{"list":[]}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toResponseBody()).build()
        }.build()
        val route = Intent(context, DetailActivity::class.java).putExtra(DetailActivity.EXTRA_GROUP,
            Json.gson.toJson(MovieGroup(original, listOf(original, standby))))
        val controller = Robolectric.buildActivity(DetailActivity::class.java, route).setup()
        try {
            val detail = controller.get()
            await { detail.findViewById<android.widget.TextView>(R.id.tvEpisodeCount).text.contains("全 2 集") }
            detail.findViewById<android.view.View>(R.id.btnPlay).performClick()
            val player = shadowOf(detail).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, player.component?.className)
            val loaded = Json.gson.fromJson(player.getStringExtra(PlayerActivity.EXTRA_DETAIL), MovieDetail::class.java)
            assertEquals(standby.sourceKey, loaded.movie.sourceKey)
        } finally {
            controller.pause().stop().destroy()
            CmsApi.testClient = null
        }
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + 8_000_000_000L
        while (!check() && System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(10)
        }
        assertTrue(check())
    }
}
