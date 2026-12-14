package com.yuanyuan.movie.data

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.RunnableFutureTask
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.ContentMetadataMutations
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.offline.DownloaderFactory
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.EOFException
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

@UnstableApi
internal class OfflineTransfer(
    private val cache: Cache, private val upstream: DataSource.Factory, private val pool: Executor
) : DownloaderFactory {
    override fun createDownloader(request: DownloadRequest): Downloader {
        val slots = Semaphore(PARTS_PER_DOWNLOAD)
        val executor = Executor { job ->
            slots.acquire()
            try {
                pool.execute { try { job.run() } finally { slots.release() } }
            } catch (error: RuntimeException) {
                slots.release()
                throw error
            }
        }
        val source = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
        val standard = DefaultDownloaderFactory(source, executor).createDownloader(request)
        val url = request.uri.toString().toHttpUrlOrNull()?.takeIf { it.noCredentials }
        return if (url != null && request.mimeType in setOf(MimeTypes.VIDEO_MP4, MimeTypes.VIDEO_WEBM)) {
            ParallelFileDownload(request, url, cache, executor, standard)
        } else standard
    }

    companion object {
        const val PARALLEL_DOWNLOADS = 5
        const val PARTS_PER_DOWNLOAD = 4
    }
}

@UnstableApi
private class ParallelFileDownload(
    private val request: DownloadRequest, private val url: HttpUrl, private val cache: Cache,
    private val executor: Executor, private val standard: Downloader
) : Downloader {
    private val key = request.customCacheKey ?: request.uri.toString()
    private val active = ArrayList<RunnableFutureTask<Unit, IOException>>()
    @Volatile private var cancelled = false
    @Volatile private var probeCall: Call? = null

    override fun download(progressListener: Downloader.ProgressListener?) {
        ensureRunning()
        val metadata = cache.getContentMetadata(key)
        val size = ContentMetadata.getContentLength(metadata)
        if (size > 0 && cache.isCached(key, 0, size)) {
            progressListener?.onProgress(size, size, 100f)
            return
        }
        val previous = metadata.get(PARALLEL_VALIDATOR, null as String?)
        if (previous == null && cache.getCachedSpans(key).isNotEmpty()) {
            standard.download(progressListener)
            return
        }
        val plan = try {
            probe()
        } catch (e: IOException) {
            ensureRunning()
            if (previous != null) throw e
            null
        }
        ensureRunning()
        if (previous != null && (plan == null || plan.identity != previous || size != plan.size)) discardParts()
        if (plan == null) {
            standard.download(progressListener)
            return
        }
        val mutations = ContentMetadataMutations().set(PARALLEL_VALIDATOR, plan.identity)
        ContentMetadataMutations.setContentLength(mutations, plan.size)
        cache.applyContentMetadataMutations(key, mutations)
        try {
            downloadParts(plan, progressListener)
        } catch (_: RangeRejected) {
            ensureRunning()
            discardParts()
            standard.download(progressListener)
        }
    }

    private fun discardParts() {
        cache.removeResource(key)
        cache.applyContentMetadataMutations(key, ContentMetadataMutations().remove(PARALLEL_VALIDATOR)
            .remove(ContentMetadata.KEY_CONTENT_LENGTH).remove(ContentMetadata.KEY_REDIRECTED_URI))
    }

    private fun probe(): RangePlan? {
        val call = http.newBuilder().callTimeout(4, TimeUnit.SECONDS).build().newCall(rangeRequest(url, 0, 0))
        probeCall = call
        try {
            ensureRunning()
            call.execute().use { response ->
                val bounds = response.bounds() ?: return null
                val tag = response.header("ETag")?.takeIf { it.length >= 2 && it.startsWith('"') && it.endsWith('"') }
                    ?: return null
                if (bounds[0] != 0L || bounds[1] != 0L || bounds[2] < MIN_PARALLEL_SIZE) return null
                return RangePlan(response.request.url, bounds[2], tag)
            }
        } finally {
            probeCall = null
        }
    }

    private fun downloadParts(plan: RangePlan, listener: Downloader.ProgressListener?) {
        val count = OfflineTransfer.PARTS_PER_DOWNLOAD
        val length = (plan.size - 1) / count + 1
        val bytes = LongArray(count)
        try {
            for (i in 0 until count) {
                val position = i * length
                val partLength = minOf(length, plan.size - position)
                val input = RangedSource(plan, position, position + partLength)
                val cacheSource = CacheDataSource.Factory().setCache(cache)
                    .setUpstreamDataSourceFactory { input }.createDataSourceForDownloading()
                val spec = DataSpec.Builder().setUri(request.uri).setKey(key)
                    .setPosition(position).setLength(partLength).setFlags(DataSpec.FLAG_ALLOW_CACHE_FRAGMENTATION).build()
                val writer = CacheWriter(cacheSource, spec, null) { _, cached, _ ->
                    synchronized(bytes) {
                        bytes[i] = cached.coerceIn(0, partLength)
                        val total = bytes.sum()
                        listener?.onProgress(plan.size, total, total * 100f / plan.size)
                    }
                }
                val job = object : RunnableFutureTask<Unit, IOException>() {
                    override fun doWork() { writer.cache() }
                    override fun cancelWork() { writer.cancel(); input.cancelTransfer() }
                }
                synchronized(active) {
                    ensureRunning()
                    active.add(job)
                }
                executor.execute(job)
            }
            active.forEach { it.get() }
            if (!cache.isCached(key, 0, plan.size)) throw EOFException("Incomplete download")
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (_: CancellationException) {
            throw InterruptedException()
        } finally {
            active.forEach { it.cancel(true) }
            active.forEach { it.blockUntilFinished() }
            synchronized(active) { active.clear() }
        }
    }

    private fun ensureRunning() {
        if (cancelled || Thread.currentThread().isInterrupted) throw InterruptedException()
    }

    override fun cancel() {
        cancelled = true
        probeCall?.cancel()
        standard.cancel()
        synchronized(active) { active.forEach { it.cancel(true) } }
    }

    override fun remove() = standard.remove()
}

private const val MIN_PARALLEL_SIZE = 8L * 1024 * 1024
private const val PARALLEL_VALIDATOR = "custom_offline_parallel_representation"
private val contentRange = Regex("""bytes (\d+)-(\d+)/(\d+)""", RegexOption.IGNORE_CASE)
private val http by lazy {
    Http.base.newBuilder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .build()
}

private data class RangePlan(val url: HttpUrl, val size: Long, val tag: String) {
    val identity get() = tag + "\n" + url
}

private class RangeRejected : IOException("The server did not return the requested file range")

private fun rangeRequest(url: HttpUrl, start: Long, end: Long, tag: String? = null): Request =
    Request.Builder().url(url).header("User-Agent", CmsApi.UA).header("Accept-Encoding", "identity")
        .header("Range", "bytes=$start-$end").apply { if (tag != null) header("If-Range", tag) }.build()

private fun Response.bounds(): List<Long>? {
    if (code != 206 || !request.url.noCredentials) return null
    val encoding = header("Content-Encoding")
    if (encoding != null && !encoding.equals("identity", ignoreCase = true)) return null
    val type = header("Content-Type").orEmpty().lowercase()
    if ("html" in type || "json" in type) return null
    val bounds = header("Content-Range")?.let(contentRange::matchEntire) ?: return null
    return bounds.groupValues.drop(1).map { it.toLongOrNull() ?: return null }
}

@UnstableApi
private class RangedSource(
    private val plan: RangePlan, private val first: Long, private val endExclusive: Long
) : BaseDataSource(true) {
    @Volatile private var call: Call? = null
    @Volatile private var cancelled = false
    private var response: Response? = null
    private var remaining = 0L
    private var openFailure: IOException? = null

    override fun open(spec: DataSpec): Long {
        openFailure?.let { throw it }
        if (spec.length <= 0 || spec.position < first || spec.position > endExclusive - spec.length) {
            throw RangeRejected()
        }
        transferInitializing(spec)
        val start = spec.position
        val end = start + spec.length - 1
        val request = http.newCall(rangeRequest(plan.url, start, end, plan.tag))
        call = request
        if (cancelled) { request.cancel(); throw IOException("Download cancelled") }
        val reply = try {
            request.execute()
        } catch (error: IOException) {
            openFailure = error
            throw error
        }
        val body = reply.body
        val advertised = body?.contentLength() ?: C.LENGTH_UNSET.toLong()
        if (reply.request.url != plan.url || reply.header("ETag") != plan.tag ||
            reply.bounds() != listOf(start, end, plan.size) || body == null ||
            (advertised >= 0 && advertised != spec.length)) {
            reply.close()
            throw RangeRejected().also { openFailure = it }
        }
        response = reply
        remaining = spec.length
        transferStarted(spec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val count = requireNotNull(response?.body).byteStream().read(buffer, offset, minOf(remaining, length.toLong()).toInt())
        if (count < 0) throw EOFException("Truncated file range")
        remaining -= count
        bytesTransferred(count)
        return count
    }

    fun cancelTransfer() { cancelled = true; call?.cancel() }

    override fun getUri(): Uri? = response?.request?.url?.let { Uri.parse(it.toString()) }

    override fun close() {
        val previous = response
        response = null
        call = null
        if (previous != null) {
            previous.close()
            transferEnded()
        }
    }
}
