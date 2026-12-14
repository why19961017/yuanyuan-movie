package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.MainActivity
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
class HomeFeedTest {

    private fun body(): String {
        val types = listOf("动作片", "国产剧", "动漫", "综艺", "科幻片", "欧美剧")
        val items = types.mapIndexed { i, t ->
            """{"vod_id":${i + 1},"vod_name":"测试影片${i + 1}","vod_pic":"",
               "type_name":"$t","vod_year":"2026","vod_area":"中国",
               "vod_remarks":"HD","vod_time":"2026-11-12 10:0$i:00",
               "vod_play_from":"ffm3u8","vod_play_url":"第1集${'$'}http://127.0.0.1/a.m3u8"}"""
        }.joinToString(",")
        return """{"code":1,"pagecount":1,"list":[$items]}"""
    }

    @Test
    fun homeLoadsFromMockSource() {
        val bytes = body().toByteArray(StandardCharsets.UTF_8)
        val serverSocket = ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"))
        val port = serverSocket.localPort
        Thread {
            while (!serverSocket.isClosed) {
                runCatching {
                    serverSocket.accept().use { socket ->
                        socket.getInputStream().bufferedReader().readLine()
                        val out = socket.getOutputStream()
                        out.write(
                            ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray()
                        )
                        out.write(bytes)
                        out.flush()
                    }
                }
            }
        }.apply { isDaemon = true }.start()

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(listOf(Source("mock", "Mock", "http://127.0.0.1:$port/api.php/provide/vod")))

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        activity.supportFragmentManager.executePendingTransactions()

        repeat(80) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(30)
        }

        val rail = activity.findViewById<LinearLayout>(R.id.railContainer)
        println("RAILS=" + rail.childCount)
        assert(rail.childCount > 0) { "首页没有渲染出任何 rail" }
        serverSocket.close()
    }

    @Test
    fun heroQualityFilterAndSourceLatencyPersistenceWork() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)

        val commentary = com.yuanyuan.movie.data.Movie(name = "三分钟看懂【电影解说】沙丘", type = "电影解说", sourceKey = "s1")
        val sportsClip = com.yuanyuan.movie.data.Movie(name = "足球德甲精彩集锦", type = "体育赛事", sourceKey = "s1")
        val realMovie = com.yuanyuan.movie.data.Movie(name = "猎毒风暴2", type = "动作片", sourceKey = "s1")
        val realMovie2 = realMovie.copy(sourceKey = "s2")

        org.junit.Assert.assertTrue(com.yuanyuan.movie.data.CmsApi.isCommentaryOrClip(com.yuanyuan.movie.data.MovieGroup(commentary, listOf(commentary))))
        org.junit.Assert.assertTrue(com.yuanyuan.movie.data.CmsApi.isLowQualityHero(com.yuanyuan.movie.data.MovieGroup(sportsClip, listOf(sportsClip))))
        org.junit.Assert.assertFalse(com.yuanyuan.movie.data.CmsApi.isLowQualityHero(com.yuanyuan.movie.data.MovieGroup(realMovie, listOf(realMovie, realMovie2))))

        Prefs.saveSourceLatencies(mapOf("lz" to 180L, "ff" to 320L))
        org.junit.Assert.assertEquals(180L, Prefs.sourceLatencyMs("lz"))
        org.junit.Assert.assertEquals(320L, Prefs.sourceLatencyMs("ff"))
        org.junit.Assert.assertNull(Prefs.sourceLatencyMs("missing"))
    }

    @Test
    fun scrollingHomeUsesGpuTranslationWithoutTogglingTopBarVisibilityOrShiftingListTop() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(emptyList())

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            activity.supportFragmentManager.executePendingTransactions()
            val list = activity.findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.discoverList)
            val overlay = activity.findViewById<View>(R.id.homeHeaderOverlay)
            val topBar = activity.findViewById<View>(R.id.homeTopBar)

            // 模拟已测量高度并校验滑动时绝不切换 homeTopBar.visibility 或改变 discoverList.top
            topBar.layout(0, 0, 1080, 180)
            overlay.layout(0, 0, 1080, 340)
            val initialTop = list.top
            org.junit.Assert.assertEquals(View.VISIBLE, topBar.visibility)

            // 模拟列表不在顶部时的向下滚动回调（通过反射调用 OnScrollListener 校验位移与可见性）
            @Suppress("UNCHECKED_CAST")
            val listenersField = androidx.recyclerview.widget.RecyclerView::class.java.getDeclaredField("mScrollListeners")
                .apply { isAccessible = true }
            val listeners = listenersField.get(list) as List<androidx.recyclerview.widget.RecyclerView.OnScrollListener>
            // 无论向上/向下触发多少次 onScrolled，homeTopBar 必须始终保持 VISIBLE 且 discoverList.top 不跳变
            repeat(10) {
                listeners.forEach { it.onScrolled(list, 0, 40) }
                org.junit.Assert.assertEquals("滑动期间禁止切换 visibility 引发重排频闪", View.VISIBLE, topBar.visibility)
                org.junit.Assert.assertEquals("滑动期间 discoverList.top 不得跳变", initialTop, list.top)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
