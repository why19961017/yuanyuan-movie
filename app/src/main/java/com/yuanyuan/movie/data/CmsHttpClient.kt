package com.yuanyuan.movie.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Apple CMS 采集协议的 HTTP 请求层：
 * 统一复用 [Http.base]，集中处理全局并发限流、短重试、可取消请求与 70% 渐进宽限等待。
 */
internal object CmsHttpClient {

    /** 仅测试使用：注入一个放行本机网关证书的客户端，生产环境为 null */
    var testClient: OkHttpClient? = null

    private val defaultClient: OkHttpClient by lazy {
        Http.base.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(16, TimeUnit.SECONDS)
            .callTimeout(22, TimeUnit.SECONDS)
            .build()
    }

    val client: OkHttpClient
        get() = testClient ?: defaultClient

    /**
     * 采集站对突发并发很敏感，13 个源同时打过去时常见 503/403。
     * 全局限流 + 一次短重试，比“并发越多越快”更符合真实可用性。
     */
    private val requestGate = Semaphore(16)

    fun buildUrl(api: String, params: String): String {
        val base = api.trim().trimEnd('/')
        return if (base.contains("?")) "$base&$params" else "$base?$params"
    }

    suspend fun extractM3u8(pageUrl: String): String? = try {
        val request = Request.Builder().url(pageUrl).header("User-Agent", Http.UA).build()
        client.newCall(request).awaitBody { response ->
            if (!response.isSuccessful) return@awaitBody null
            val source = response.body?.source() ?: return@awaitBody null
            if (source.request(1_048_577)) return@awaitBody null
            val cleaned = source.readUtf8().replace("\\/", "/")
            Regex("https?://[^\"'\\s<>]+?\\.m3u8", RegexOption.IGNORE_CASE).find(cleaned)?.value
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    suspend fun fetchPlaylist(url: HttpUrl, maxBytes: Long = 2_097_152): Pair<HttpUrl, String>? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder().url(url)
                .header("User-Agent", Http.UA)
                .header("Accept", "application/vnd.apple.mpegurl, audio/x-mpegurl, text/plain, */*")
                .build()
            client.newBuilder().callTimeout(4, TimeUnit.SECONDS).build().newCall(request).awaitBody { response ->
                if (!response.isSuccessful) return@awaitBody null
                val body = response.body ?: return@awaitBody null
                val input = body.source()
                if (input.request(maxBytes + 1)) return@awaitBody null
                response.request.url to input.readUtf8()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    /** 平台公开页面/接口的纯文本读取；仅用于片名采集，不用于采集源协议。 */
    suspend fun fetchText(
        url: String,
        timeoutMillis: Long = 3_000L,
        userAgent: String = Http.UA
    ): String? = withContext(Dispatchers.IO) {
        try {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", userAgent)
                .header("Accept", "text/html,application/json,text/plain,*/*")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .header("Referer", when {
                    url.contains("bilibili.com") -> "https://www.bilibili.com/"
                    url.contains("iqiyi.com") -> "https://www.iqiyi.com/"
                    url.contains("v.qq.com") -> "https://v.qq.com/"
                    else -> ""
                })
                .build()
            val callClient = client.newBuilder()
                .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
                .build()
            callClient.newCall(request).awaitBody { response ->
                if (!response.isSuccessful) return@awaitBody null
                response.body?.string()?.takeIf { it.isNotBlank() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    suspend fun getJson(
        url: String,
        timeoutMillis: Long = 0L,
        attempts: Int = 2
    ): JsonObject? = withContext(Dispatchers.IO) {
        requestGate.withPermit {
            var result: JsonObject? = null
            repeat(attempts.coerceAtLeast(1)) { attempt ->
                result = fetchJsonOnce(url, timeoutMillis)
                if (result != null) return@withPermit result
                if (attempt + 1 < attempts) delay(320L)
            }
            result
        }
    }

    /**
     * 可取消的请求：协程被取消（例如首页已拿到足够数据、放弃慢源）时立刻中断底层 HTTP 连接，
     * 不会再让 coroutineScope 干等到超时。
     */
    private suspend fun fetchJsonOnce(url: String, timeoutMillis: Long): JsonObject? = try {
        val request = Request.Builder().url(url)
            .header("User-Agent", Http.UA).header("Accept", "application/json, text/plain, */*").build()
        val callClient = if (timeoutMillis > 0) client.newBuilder()
            .callTimeout(timeoutMillis, TimeUnit.MILLISECONDS).build() else client
        callClient.newCall(request).awaitBody { response ->
            if (!response.isSuccessful) return@awaitBody null
            val body = response.body?.string().orEmpty()
            val element = runCatching { JsonParser.parseString(body) }.getOrNull()
            element?.takeIf { it.isJsonObject }?.asJsonObject
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    /**
     * 渐进等待：所有源都回来就立即返回；否则当 70% 的源已返回后，再最多宽限 [graceMs] 毫秒，
     * 之后直接放弃最慢的几个源。首页不再被 1~2 个慢采集站拖住 5 秒。
     */
    suspend fun <T> awaitWithGrace(
        jobs: List<Deferred<List<T>>>,
        graceMs: Long = 1_200L
    ): List<T> {
        if (jobs.isEmpty()) return emptyList()
        val need = kotlin.math.ceil(jobs.size * 0.7).toInt().coerceAtLeast(1)
        var quorumAt = 0L
        while (true) {
            val done = jobs.count { it.isCompleted }
            if (done == jobs.size) break
            val now = System.currentTimeMillis()
            if (done >= need) {
                if (quorumAt == 0L) quorumAt = now
                if (now - quorumAt >= graceMs) break
            }
            delay(40)
        }
        val out = ArrayList<T>()
        jobs.forEach { job ->
            if (job.isCompleted && !job.isCancelled) {
                out.addAll(job.await())
            } else {
                job.cancel()
            }
        }
        return out
    }
}
