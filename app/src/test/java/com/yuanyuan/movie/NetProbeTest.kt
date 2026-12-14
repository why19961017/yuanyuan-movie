package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@Category(IntegrationTest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class NetProbeTest {
    init { TestNet.install() }
    @Test
    fun probe() {
        val c = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(10, TimeUnit.SECONDS).build()
        try {
            c.newCall(Request.Builder().url("https://cj.ffzyapi.com/api.php/provide/vod?ac=videolist&pg=1")
                .header("User-Agent", CmsApi.UA).build()).execute().use { r ->
                println("PROBE code=${r.code} len=${r.body?.contentLength()} ct=${r.header("Content-Type")}")
            }
        } catch (e: Throwable) {
            println("PROBE ERR ${e::class.java.name}: ${e.message}")
            e.printStackTrace()
        }
    }
}
