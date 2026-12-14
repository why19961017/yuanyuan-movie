package com.yuanyuan.movie

import com.yuanyuan.movie.data.CastRelay
import com.yuanyuan.movie.data.CastProtocol
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CastRelayTest {
    private val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).callTimeout(4, TimeUnit.SECONDS).build()

    @Test fun redirectedHlsUsesCompatibleVariantAndPrefetchesNextSegment() {
        CastHttpFixture().use { upstream ->
            val second = AtomicInteger()
            upstream.route("/entry.m3u8") {
                it.responseHeaders["Location"] = "/vod/master.m3u8"
                it.reply(302)
            }
            upstream.route("/vod/master.m3u8") { it.reply(body = """
                #EXTM3U
                #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="audio",NAME="普通话",DEFAULT=YES,URI="audio/main.m3u8"
                #EXT-X-STREAM-INF:BANDWIDTH=8000000,RESOLUTION=3840x2160,CODECS="hvc1.1.2.L150,mp4a.40.2"
                v/4k.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=2100000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2",AUDIO="audio"
                v/720.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=180000,CODECS="mp4a.40.2"
                audio/only.m3u8
            """.trimIndent()) }
            upstream.route("/vod/v/720.m3u8") { it.reply(body = """
                #EXTM3U
                #EXT-X-TARGETDURATION:4
                #EXTINF:4.0,
                first.ts
                #EXTINF:4.0,
                second.ts
                #EXT-X-ENDLIST
            """.trimIndent()) }
            upstream.route("/vod/v/first.ts") { it.reply(body = "first-video", mime = "video/mp2t") }
            upstream.route("/vod/v/second.ts") {
                check(it.header("User-Agent")?.contains("Android") == true)
                if (second.incrementAndGet() == 1) it.reply(body = "second-video", mime = "video/mp2t")
                else it.reply(503)
            }
            val relay = runBlocking {
                CastRelay.open(upstream.address, upstream.address, (upstream.url + "/entry.m3u8").toHttpUrl(), true, client)
            }
            relay.use {
                relay.playlistMime = CastProtocol.HLS_LEGACY
                val base = relay.url.toHttpUrl()
                val master = get(relay.url).use { response ->
                    assertEquals(CastProtocol.HLS_LEGACY, response.header("Content-Type"))
                    response.body!!.string()
                }
                assertTrue(master.contains("""URI="/""") && "GROUP-ID=\"audio\"" in master)
                assertTrue("1280x720" in master)
                assertFalse("3840x2160" in master || "BANDWIDTH=180000" in master || upstream.url in master)
                val variant = base.resolve(resources(master).single())!!
                val playlist = get(variant.toString()).use { response -> response.body!!.string() }
                val urls = resources(playlist).map { path -> variant.resolve(path)!!.toString() }
                assertEquals("first-video", get(urls.first()).use { response -> response.body!!.string() })
                val deadline = System.nanoTime() + 2_000_000_000L
                while (second.get() == 0 && System.nanoTime() < deadline) Thread.sleep(10)
                assertEquals("电视请求第二段前已由手机预读", 1, second.get())
                assertEquals("second-video", get(urls.last()).use { response -> response.body!!.string() })
                assertEquals(1, second.get())
                assertTrue(relay.startedMedia)
                get(urls.last(), "bytes=1-3").use { response ->
                    assertEquals(206, response.code)
                    assertEquals("bytes 1-3/12", response.header("Content-Range"))
                    assertEquals("eco", response.body!!.string())
                }
                get(base.resolve("/other/unknown.mp4").toString()).use { response ->
                    assertEquals(404, response.code)
                }
            }
        }
    }

    @Test fun progressiveRelayPreservesHeadAndRangeForTvSeeking() {
        CastHttpFixture().use { upstream ->
            upstream.route("/movie.mp4") {
                it.responseHeaders["Accept-Ranges"] = "bytes"
                if (it.method == "HEAD") {
                    it.reply(mime = "video/mp4", length = 10)
                } else {
                    assertEquals("bytes=4-7", it.header("Range"))
                    it.responseHeaders["Content-Range"] = "bytes 4-7/10"
                    it.reply(code = 206, body = "4567", mime = "video/mp4")
                }
            }
            val relay = runBlocking {
                CastRelay.open(upstream.address, upstream.address, (upstream.url + "/movie.mp4").toHttpUrl(), false, client)
            }
            relay.use {
                client.newCall(Request.Builder().url(relay.url).head().build()).execute().use { result ->
                    assertEquals(200, result.code)
                    assertEquals("10", result.header("Content-Length"))
                    assertEquals("bytes", result.header("Accept-Ranges"))
                }
                assertFalse(relay.startedMedia)
                get(relay.url, "bytes=4-7").use { result ->
                    assertEquals(206, result.code)
                    assertEquals("bytes 4-7/10", result.header("Content-Range"))
                    assertEquals("4567", result.body!!.string())
                }
            }
        }
    }

    @Test fun smoothCastingPrimesTwoSegmentsAndReusesSlowPrefetch() {
        CastHttpFixture().use { upstream ->
            val variantReads = AtomicInteger()
            val nextReads = AtomicInteger()
            val nextStarted = CountDownLatch(1)
            upstream.route("/master.m3u8") { it.reply(body = """
                #EXTM3U
                #EXT-X-STREAM-INF:BANDWIDTH=2200000,RESOLUTION=1280x720,CODECS="avc1.4d401f,mp4a.40.2"
                720.m3u8
                #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=854x480,CODECS="avc1.4d401e,mp4a.40.2"
                480.m3u8
            """.trimIndent()) }
            upstream.route("/480.m3u8") {
                variantReads.incrementAndGet()
                it.reply(body = """
                    #EXTM3U
                    #EXT-X-TARGETDURATION:4
                    #EXTINF:4.0,
                    first.ts
                    #EXTINF:4.0,
                    second.ts
                    #EXT-X-ENDLIST
                """.trimIndent())
            }
            upstream.route("/first.ts") { it.reply(body = "first", mime = "video/mp2t") }
            upstream.route("/second.ts") {
                if (nextReads.incrementAndGet() == 1) {
                    nextStarted.countDown()
                    Thread.sleep(1_800)
                    it.reply(body = "second", mime = "video/mp2t")
                } else it.reply(503)
            }
            val relay = runBlocking {
                CastRelay.open(upstream.address, upstream.address, (upstream.url + "/master.m3u8").toHttpUrl(),
                    hls = true, upstream = client, smooth = true)
            }
            relay.use {
                val master = get(relay.url).use { it.body!!.string() }
                assertTrue("854x480" in master)
                assertFalse("1280x720" in master)
                val variant = relay.url.toHttpUrl().resolve(resources(master).single())!!
                val playlist = get(variant.toString()).use { it.body!!.string() }
                assertEquals(1, variantReads.get())
                assertTrue(nextStarted.await(2, TimeUnit.SECONDS))
                val second = variant.resolve(resources(playlist)[1])!!
                get(second.toString()).use {
                    assertEquals(200, it.code)
                    assertEquals("second", it.body!!.string())
                }
                assertEquals(1, nextReads.get())
            }
        }
    }

    private fun resources(playlist: String): List<String> =
        playlist.lineSequence().filter { it.isNotBlank() && !it.startsWith('#') }.toList()

    private fun get(url: String, range: String? = null): Response = client.newCall(Request.Builder().url(url)
        .apply { if (range != null) header("Range", range) }.build()).execute()
}
