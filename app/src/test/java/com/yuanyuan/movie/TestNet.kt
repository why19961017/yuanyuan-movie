package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import okhttp3.OkHttpClient
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/** 本机出口经过网关，证书链不在 JDK/Robolectric 信任库中；测试放行，生产代码不使用 */
object TestNet {
    private val tm = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    val client: OkHttpClient by lazy {
        val ssl = SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }.socketFactory
        OkHttpClient.Builder()
            .sslSocketFactory(ssl, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .build()
    }

    fun install() {
        CmsApi.testClient = client
        com.yuanyuan.movie.ui.Posters.testClient = client
    }
}
