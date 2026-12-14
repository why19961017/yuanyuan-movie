package com.yuanyuan.movie

import android.content.Context
import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSourceUtil
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.OfflineTransfer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class OfflineTransferTest {
    @Test fun largeFileUsesFourConcurrentRangesAndKeepsTheOriginalBytes() = verifyFile(rejectRange = false)

    @Test fun inconsistentRangeResponsesFallBackToOneFullDownload() = verifyFile(rejectRange = true)

    private fun verifyFile(rejectRange: Boolean) {
        val bytes = ByteArray(8 * 1024 * 1024 + 37) { (it % 197).toByte() }
        val arrivals = CountDownLatch(4)
        val parallel = AtomicInteger()
        val ordinary = AtomicInteger()
        val guarded = AtomicInteger()
        withServer({ http ->
            val range = http.header("Range")
            val tag = http.header("If-Range")
            http.responseHeaders["ETag"] = "\"original\""
            when {
                range == "bytes=0-0" && tag == null -> {
                    http.responseHeaders["Content-Range"] = "bytes 0-0/" + bytes.size
                    http.replyBytes(bytes, 206, "video/mp4", count = 1)
                }
                tag == "\"original\"" -> {
                    guarded.incrementAndGet()
                    val (start, end) = checkNotNull(range).substringAfter('=').split('-').map(String::toInt)
                    arrivals.countDown()
                    if (arrivals.await(5, TimeUnit.SECONDS)) parallel.incrementAndGet()
                    http.responseHeaders["Content-Range"] = "bytes $start-$end/" + bytes.size
                    val dataLength = end - start + 1
                    if (rejectRange) {
                        http.responseHeaders["ETag"] = "\"different\""
                        http.replyBytes(ByteArray(dataLength) { 42 }, 206, "video/mp4")
                    } else http.replyBytes(bytes, 206, "video/mp4", offset = start, count = dataLength)
                }
                else -> {
                    ordinary.incrementAndGet()
                    http.replyBytes(bytes, mime = "video/mp4")
                }
            }
        }) { base, cache, transfer ->
            val request = DownloadRequest.Builder("large-fixture", Uri.parse("$base/movie.mp4"))
                .setMimeType(MimeTypes.VIDEO_MP4).build()
            var downloaded = 0L
            transfer.createDownloader(request).download { _, current, _ -> downloaded = current }
            assertTrue("Four guarded range requests overlapped", parallel.get() >= 4)
            assertEquals(if (rejectRange) 1 else 0, ordinary.get())
            assertEquals(4, guarded.get())
            assertEquals(bytes.size.toLong(), downloaded)
            assertArrayEquals(bytes, cacheBytes(cache, request.uri))
        }
    }

    @Test fun hlsSegmentsUseTheSamePerVideoParallelism() {
        val arrivals = CountDownLatch(4)
        val segments = (1..4).map { "/part-$it.ts" }
        val overlapped = AtomicInteger()
        withServer({ http ->
            val path = http.path
            val payload = if (path == "/vod.m3u8") {
                "#EXTM3U\n#EXT-X-TARGETDURATION:4\n" +
                    segments.joinToString("") { "#EXTINF:4,\n$it\n" } + "#EXT-X-ENDLIST\n"
            } else {
                arrivals.countDown()
                if (arrivals.await(5, TimeUnit.SECONDS)) overlapped.incrementAndGet()
                path
            }
            http.reply(body = payload, mime = "application/octet-stream")
        }) { base, cache, transfer ->
            val request = DownloadRequest.Builder("hls-fixture", Uri.parse("$base/vod.m3u8"))
                .setMimeType(MimeTypes.APPLICATION_M3U8).build()
            transfer.createDownloader(request).download(null)
            assertEquals(4, overlapped.get())
            for (segment in segments) {
                assertEquals(segment, cacheBytes(cache, Uri.parse(base + segment)).decodeToString())
            }
        }
    }

    private fun cacheBytes(cache: SimpleCache, uri: Uri): ByteArray {
        val data = CacheDataSource.Factory().setCache(cache).setCacheWriteDataSinkFactory(null).createDataSource()
        try {
            data.open(DataSpec(uri))
            return DataSourceUtil.readToEnd(data)
        } finally { data.close() }
    }

    private fun withServer(
        handle: (CastHttpRequest) -> Unit, run: (String, SimpleCache, OfflineTransfer) -> Unit
    ) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val folder = Files.createTempDirectory(context.cacheDir.toPath(), "parallel-test").toFile()
        val cache = SimpleCache(folder, NoOpCacheEvictor(), StandaloneDatabaseProvider(context))
        val serverPool = Executors.newCachedThreadPool()
        val workers = Executors.newFixedThreadPool(OfflineTransfer.PARTS_PER_DOWNLOAD)
        val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                serverPool.execute {
                    socket.use {
                        try { handle(CastHttpRequest(socket)) } catch (_: IOException) { }
                    }
                }
            }
        }
        try {
            run("http://127.0.0.1:" + server.localPort, cache,
                OfflineTransfer(cache, DefaultHttpDataSource.Factory(), workers))
        } finally {
            server.close()
            serverPool.shutdownNow()
            workers.shutdownNow()
            cache.release()
        }
    }
}
