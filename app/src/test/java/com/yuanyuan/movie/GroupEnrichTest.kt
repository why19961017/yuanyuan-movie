package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.SourceCache
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class GroupEnrichTest {

    @Test
    fun enrichGroupDiscardsOldMergesAndOnlyAddsMatchingSources() = runBlocking {
        val json = """{"code":1,"pagecount":1,"list":[
            {"vod_id":2,"vod_name":"阿凡达：火与烬","type_name":"科幻片","vod_year":"2009"},
            {"vod_id":3,"vod_name":"阿凡达：火与烬","type_name":"电影解说","vod_year":"2025"},
            {"vod_id":1,
            "vod_name":"阿凡达：火与烬","vod_pic":"","type_name":"科幻片",
            "vod_year":"2025","vod_area":"美国","vod_remarks":"HD",
            "vod_time":"2026-11-14 10:00:00","vod_play_from":"ffm3u8",
            "vod_play_url":"正片${'$'}http://127.0.0.1/a.m3u8"}]}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        Thread {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { socket ->
                        socket.getInputStream().bufferedReader().readLine()
                        val out = socket.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        val before = Prefs.sources()
        Prefs.saveSources(listOf(
            Source("mock1", "Mock 1", "http://127.0.0.1:$port/api.php/provide/vod"),
            Source("mock2", "Mock 2", "http://127.0.0.1:$port/api.php/provide/vod")
        ))
        val movie = Movie(
            name = "阿凡达：火与烬", type = "科幻片", year = "2025", area = "美国",
            remarks = "HD", vodId = "1", sourceKey = "mock1", sourceName = "Mock 1",
            sourceApi = "http://127.0.0.1:$port/api.php/provide/vod"
        )
        val other = movie.copy(year = "2009", sourceKey = "mock2", vodId = "2")
        val group = MovieGroup(movie, listOf(movie, other))
        try {
            SourceCache.save(group)
            assertEquals(listOf(movie), SourceCache.get(group)?.sources)
            assertNull(SourceCache.get(MovieGroup(other, listOf(other))))
            SourceCache.clear()
            val enriched = CmsApi.enrichGroup(group)
            assertEquals(listOf("mock1:1", "mock2:1"), enriched.sources.map { it.uid })
        } finally {
            SourceCache.clear()
            Prefs.saveSources(before)
            server.close()
        }
    }

    @Test
    fun enrichGroupDoesNotStopAtThreeSources() = runBlocking {
        val json = """{"code":1,"pagecount":1,"list":[{"vod_id":1,
            "vod_name":"阿凡达：火与烬","vod_pic":"","type_name":"科幻片",
            "vod_year":"2025","vod_area":"美国","vod_remarks":"HD",
            "vod_time":"2026-11-14 10:00:00","vod_play_from":"ffm3u8",
            "vod_play_url":"正片${'$'}http://127.0.0.1/a.m3u8"}]}"""
        val bytes = json.toByteArray(StandardCharsets.UTF_8)
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        Thread {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { socket ->
                        socket.getInputStream().bufferedReader().readLine()
                        val out = socket.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        val before = Prefs.sources()
        val base = "http://127.0.0.1:$port/api.php/provide/vod"
        Prefs.saveSources(listOf(
            Source("mock1", "Mock 1", base),
            Source("mock2", "Mock 2", base),
            Source("mock3", "Mock 3", base),
            Source("mock4", "Mock 4", base)
        ))
        val items = (1..3).map { index ->
            Movie(
                name = "阿凡达：火与烬", type = "科幻片", year = "2025", area = "美国",
                remarks = "HD", vodId = "1", sourceKey = "mock$index", sourceName = "Mock $index",
                sourceApi = base
            )
        }
        val enriched = CmsApi.enrichGroup(MovieGroup(items.first(), items))
        println("ENRICH_THREE_PLUS sources=${enriched.sources.map { it.sourceName }}")
        assertEquals(4, enriched.sources.size)
        Prefs.saveSources(before)
        server.close()
    }

}
