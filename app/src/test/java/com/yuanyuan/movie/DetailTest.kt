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
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.DetailActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class DetailTest {

    @Test
    fun detailRenders() {
        val detailJson = """{"code":1,"list":[{"vod_id":1,"vod_name":"测试影片","vod_pic":"",
            "type_name":"动作片","vod_year":"2026","vod_area":"中国","vod_remarks":"HD",
            "vod_content":"这是一段简介","vod_play_from":"ffm3u8",
            "vod_play_url":"第1集${'$'}http://127.0.0.1/a.m3u8#第2集${'$'}http://127.0.0.1/b.m3u8"}]}"""
        val bytes = detailJson.toByteArray(StandardCharsets.UTF_8)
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
        Db.init(ctx)

        val api = "http://127.0.0.1:$port/api.php/provide/vod"
        Prefs.saveSources(listOf(Source("mock", "Mock", api)))
        val movie = Movie(
            name = "测试影片", pic = "", type = "动作片", year = "2026", area = "中国",
            remarks = "HD", vodId = "1", sourceKey = "mock", sourceName = "Mock", sourceApi = api
        )
        val group = MovieGroup(movie, listOf(movie))
        val intent = Intent(ctx, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(group))
        val activity = Robolectric.buildActivity(DetailActivity::class.java, intent).setup().get()
        repeat(60) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30)
        }
        println("DETAIL_OK")
        server.close()
    }
}
