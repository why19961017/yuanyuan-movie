package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.CategoryPager
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import kotlinx.coroutines.runBlocking
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class CategoryFetchTest {

    @Test
    fun categoryQueryReturnsMatchingMoviesAndFiltersAdult() = runBlocking {
        val body = """
            {"code":1,"pagecount":1,"list":[
              {"vod_id":1,"vod_name":"动作测试A","vod_pic":"","type_name":"动作片",
               "vod_year":"2026","vod_play_url":"第1集${'$'}http://127.0.0.1/a.m3u8"},
              {"vod_id":2,"vod_name":"动作测试B","vod_pic":"","type_name":"动作片",
               "vod_year":"2026","vod_play_url":"第1集${'$'}http://127.0.0.1/b.m3u8"},
              {"vod_id":3,"vod_name":"成人内容测试","vod_pic":"","type_name":"动作片",
               "vod_year":"2026","vod_play_url":"第1集${'$'}http://127.0.0.1/c.m3u8"}
            ]}
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)
        val server = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        Thread {
            while (!server.isClosed) {
                runCatching {
                    server.accept().use { socket ->
                        socket.getInputStream().bufferedReader().readLine()
                        val out = socket.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                            "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                        out.write(body)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(listOf(Source("mock", "Mock", "http://127.0.0.1:$port/api.php/provide/vod")))
        val batch = CategoryPager("动作片").load()
        check(batch.groups.isNotEmpty()) { "动作片分类不应为空" }
        check(batch.groups.all { CmsApi.matchesCategory(it.movie, "动作片") })
        check(batch.groups.none { CmsApi.isAdult(it.movie.name, it.movie.type) })
        server.close()
    }
}
