package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Assert.assertEquals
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
class SearchResultTest {

    @Test
    fun searchResultsAreActuallyRendered() {
        val body = """
            {"code":1,"pagecount":1,"list":[
              {"vod_id":1,"vod_name":"甄嬛传A","vod_pic":"","type_name":"国产剧",
               "vod_year":"2026","vod_play_url":"第1集${'$'}http://127.0.0.1/a.m3u8"},
              {"vod_id":2,"vod_name":"甄嬛传B","vod_pic":"","type_name":"国产剧",
               "vod_year":"2026","vod_play_url":"第1集${'$'}http://127.0.0.1/b.m3u8"}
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
        Db.init(ctx)
        Prefs.saveSources(listOf(Source("mock", "Mock", "http://127.0.0.1:$port/api.php/provide/vod")))

        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        activity.openTab(1)
        activity.supportFragmentManager.executePendingTransactions()

        val input = activity.findViewById<EditText>(R.id.searchInput)
        input.setText("甄嬛传")
        input.onEditorAction(EditorInfo.IME_ACTION_SEARCH)

        repeat(80) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(25)
        }

        val list = activity.findViewById<RecyclerView>(R.id.resultList)
        assertEquals("搜索到 2 部但列表没有渲染", 2, list.adapter?.itemCount)
        server.close()
    }
}
