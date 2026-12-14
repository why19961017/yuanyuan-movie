package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Source
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.experimental.categories.Category
import java.util.concurrent.TimeUnit

@Category(IntegrationTest::class)
class JvmNetTest {
    init { TestNet.install() }
    @Test
    fun plainJvmNetwork() {
        val c = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS).build()
        try {
            c.newCall(Request.Builder().url("https://cj.ffzyapi.com/api.php/provide/vod?ac=videolist&pg=1")
                .header("User-Agent", CmsApi.UA).build()).execute().use { r ->
                println("JVM code=${r.code} ct=${r.header("Content-Type")}")
            }
        } catch (e: Throwable) {
            println("JVM ERR ${e::class.java.name}: ${e.message}")
        }
        runBlocking {
            val s = Source("hnzy", "红牛", "https://www.hongniuzy2.com/api.php/provide/vod")
            val list = CmsApi.latest(s, 1)
            println("JVM latest=${list.size} first=${list.firstOrNull()?.name}")
        }
    }
}
