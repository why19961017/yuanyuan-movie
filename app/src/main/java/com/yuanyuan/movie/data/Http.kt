package com.yuanyuan.movie.data

import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * 全局统一 OkHttpClient 基础设施：
 * - 集中复用单个连接池（16 连接 / 5 分钟保活）与线程池（总并发 64 / 单主机 8），
 *   避免各模块各自维护独立连接池与线程。
 * - 提供通用 User-Agent（调用方已显式指定时保持原值）与失败自动重试；
 *   各模块通过 `Http.base.newBuilder()...build()` 派生并保留自身超时、代理或网络绑定策略。
 */
object Http {
    const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/122.0.0.0 Mobile Safari/537.36"

    private val defaultUserAgentInterceptor = Interceptor { chain ->
        val request = chain.request()
        if (request.header("User-Agent") != null) {
            chain.proceed(request)
        } else {
            chain.proceed(request.newBuilder().header("User-Agent", UA).build())
        }
    }

    val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(16, 5, TimeUnit.MINUTES))
            .dispatcher(Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 8
            })
            .retryOnConnectionFailure(true)
            .addInterceptor(defaultUserAgentInterceptor)
            .build()
    }
}
