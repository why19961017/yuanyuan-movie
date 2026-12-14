package com.yuanyuan.movie.data

import android.os.SystemClock
import android.util.LruCache
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/** 只允许本次投屏的电视请求由片源清单登记的资源。 */
@OptIn(UnstableApi::class)
internal class CastRelay private constructor(
    localAddress: Inet4Address,
    private val receiver: Inet4Address,
    private val root: CastAsset,
    private val upstream: OkHttpClient,
    private val cached: OfflineCastMedia? = null,
    private val smooth: Boolean = false
) : Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val server = ServerSocket().apply { bind(InetSocketAddress(localAddress, 0), 8) }
    private val prefix = "/${UUID.randomUUID()}/"
    private val assets = HashMap<String, CastAsset>()
    private val sockets = ConcurrentHashMap.newKeySet<Socket>()
    private val slots = Semaphore(8)
    private val nextSegments = ConcurrentHashMap<CastAsset, CastAsset>()
    private val warming = ConcurrentHashMap<CastAsset, Job>()
    private val playlists = LruCache<CastAsset, PlaylistBytes>(8)
    private val segments = object : LruCache<CastAsset, Payload>(20 * 1024 * 1024) {
        override fun sizeOf(key: CastAsset, value: Payload) = value.bytes.size
    }
    val url = "http://${localAddress.hostAddress}:${server.localPort}${path(root)}"

    @Volatile private var lastUse = SystemClock.elapsedRealtime()
    @Volatile var playlistMime = CastProtocol.HLS
    @Volatile var startedMedia = false
        private set

    fun idleForMs() = SystemClock.elapsedRealtime() - lastUse

    private data class Payload(val bytes: ByteArray, val mime: String)
    private data class PlaylistBytes(val payload: Payload, val expires: Long, val variant: CastAsset?)

    private fun path(asset: CastAsset): String {
        val ext = when (asset.kind) {
            CastAssetKind.PLAYLIST -> "m3u8"
            else -> asset.url.pathSegments.last().substringAfterLast('.', "").lowercase()
                .takeIf { it in setOf("mp4", "m4v", "ts", "m4s", "aac", "mp3", "vtt") } ?: "bin"
        }
        val hash = UUID.nameUUIDFromBytes("(${asset.kind})${asset.url}".toByteArray())
        val key = "$hash.$ext"
        synchronized(assets) {
            require(assets.containsKey(key) || assets.size < MAX_ASSETS)
            assets[key] = asset
        }
        return prefix + key
    }

    private fun start() {
        scope.launch {
            while (isActive) {
                val socket = try { server.accept() } catch (_: IOException) { break }
                if (!isActive || socket.inetAddress != receiver || !slots.tryAcquire()) {
                    socket.close()
                    continue
                }
                sockets.add(socket)
                scope.launch {
                    try {
                        socket.use { handle(it) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // HTTP 客户端切集或取消读取时，当前连接即结束。
                    } finally {
                        sockets.remove(socket)
                        slots.release()
                    }
                }.invokeOnCompletion { runCatching { socket.close() } }
            }
        }
    }

    private suspend fun handle(socket: Socket) {
        socket.soTimeout = 3_000
        val input = socket.source().buffer()
        val request = input.readUtf8LineStrict(4_096).split(' ')
        val method = request.firstOrNull()
        if ((method != "GET" && method != "HEAD") || request.size != 3) return
        val target = request[1].substringBefore('?')
        val asset = if (target.startsWith(prefix)) {
            synchronized(assets) { assets[target.removePrefix(prefix)] }
        } else null
        val stream = socket.sink().buffer().apply { timeout().timeout(8, TimeUnit.SECONDS) }
        val output = RelayResponse(stream, method == "HEAD")
        if (asset == null) {
            output.headers(404, length = 0)
            return
        }
        val headerDeadline = SystemClock.elapsedRealtime() + 3_000
        var range: String? = null
        var headersEnded = false
        repeat(40) {
            if (headersEnded) return@repeat
            if (SystemClock.elapsedRealtime() > headerDeadline) return
            val line = input.readUtf8LineStrict(2_048)
            if (line.isEmpty()) headersEnded = true
            if (line.startsWith("Range:", true)) range = line.substringAfter(':').trim()
        }
        if (!headersEnded) return
        if (range?.let { !RANGE.matches(it) } == true) {
            output.headers(416, length = 0)
            return
        }
        lastUse = SystemClock.elapsedRealtime()
        try {
            if (asset.kind == CastAssetKind.PLAYLIST) {
                output.send(readPlaylist(asset).payload.copy(mime = playlistMime), range)
            } else if (cached != null) {
                forwardCached(cached, asset, method, range, output)
            } else {
                // 预读已有独立超时，电视等待同一次请求即可，避免慢网时重新拉取整段。
                if (method == "GET") warming[asset]?.join()
                val cached = segments.get(asset)
                if (cached != null) {
                    if (method == "GET") warmFollowing(asset)
                    if (output.send(cached, range) && method == "GET") startedMedia = true
                } else {
                    forward(asset, method, range, output)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (!output.started) output.headers(502, length = 0)
        } finally {
            lastUse = SystemClock.elapsedRealtime()
        }
    }

    private suspend fun readPlaylist(asset: CastAsset): PlaylistBytes {
        playlists.get(asset)?.takeIf { it.expires > SystemClock.elapsedRealtime() }?.let { return it }
        val (base, raw) = if (cached != null) cached.playlist(asset.url, MAX_PLAYLIST) else
            upstream.newCall(request(asset.url)).apply { timeout().timeout(5, TimeUnit.SECONDS) }
            .awaitBody { response ->
                if (!response.isSuccessful) throw IOException("HLS HTTP ${response.code}")
                val bytes = response.peekBody(MAX_PLAYLIST + 1).bytes()
                require(bytes.size <= MAX_PLAYLIST)
                response.request.url to bytes.toString(Charsets.UTF_8)
            }
        val selected = cached?.takeIf { asset == root }?.selectedStreams(base, raw)
        val playlist = CastPlaylist.rewrite(raw, base, ::path, selected, smooth)
        playlist.segments.zipWithNext().forEach { (current, next) -> nextSegments[current] = next }
        val bytes = Payload(playlist.text.toByteArray(Charsets.UTF_8), CastProtocol.HLS)
        val expires = if (cached != null || playlist.static) Long.MAX_VALUE else SystemClock.elapsedRealtime() + 1_500L
        if (cached == null && playlist.static) {
            playlist.segments.take(PREFETCH_DEPTH).forEach(::warm)
        }
        return PlaylistBytes(bytes, expires, playlist.variant).also { playlists.put(asset, it) }
    }

    private fun forwardCached(media: OfflineCastMedia, asset: CastAsset, method: String,
                              range: String?, output: RelayResponse) {
        val total = media.length(asset.url)
        if (total <= 0) {
            output.headers(404, length = 0)
            return
        }
        val span = byteRange(total, range)
        if (span == null) {
            output.headers(416, length = 0, range = "bytes */$total")
            return
        }
        val length = span.last - span.first + 1
        check(media.contains(asset.url, span.first, length))
        val mime = if (asset == root) media.mime else mediaMime(asset, null)
        val contentRange = range?.let { "bytes ${span.first}-${span.last}/$total" }
        output.headers(if (range == null) 200 else 206, mime, length, contentRange, "bytes")
        if (method == "HEAD") return
        media.read(asset.url, span.first, length) { input ->
            val bytes = ByteArray(64 * 1024)
            var remaining = length
            while (remaining > 0) {
                val count = input.read(bytes, 0, minOf(bytes.size.toLong(), remaining).toInt())
                if (count <= 0) throw IOException("Missing cached data")
                output.write(bytes, count)
                remaining -= count
                lastUse = SystemClock.elapsedRealtime()
                if (asset == root || asset.kind == CastAssetKind.SEGMENT) startedMedia = true
            }
            output.flush()
        }
    }

    private fun warmFollowing(asset: CastAsset) {
        generateSequence(nextSegments[asset]) { nextSegments[it] }
            .take(PREFETCH_DEPTH).forEach(::warm)
    }

    private fun warm(asset: CastAsset) {
        synchronized(warming) {
            if (warming.size >= PREFETCH_DEPTH || warming.containsKey(asset) || segments.get(asset) != null) return
            val job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    upstream.newCall(request(asset.url)).apply { timeout().timeout(6, TimeUnit.SECONDS) }
                        .awaitBody { response ->
                            if (response.code == 200 && (response.body?.contentLength() ?: -1) <= MAX_SEGMENT) {
                                val bytes = response.peekBody(MAX_SEGMENT + 1).bytes()
                                if (bytes.isNotEmpty() && bytes.size <= MAX_SEGMENT) {
                                    segments.put(asset, Payload(bytes, mediaMime(asset, response.header("Content-Type"))))
                                }
                            }
                        }
                } catch (e: CancellationException) { throw e } catch (_: IOException) { }
            }
            warming[asset] = job
            job.invokeOnCompletion { warming.remove(asset, job) }
            job.start()
        }
    }

    private suspend fun forward(asset: CastAsset, method: String, range: String?, output: RelayResponse) {
        repeat(2) { attempt ->
            try {
                upstream.newCall(request(asset.url, method, range)).awaitBody { response ->
                    if (response.code in setOf(500, 502, 503, 504)) throw IOException("片源暂不可用")
                    if (response.code !in setOf(200, 206, 416)) {
                        output.headers(502, length = 0)
                        return@awaitBody
                    }
                    val body = response.body
                    output.headers(
                        response.code, mediaMime(asset, response.header("Content-Type")),
                        response.header("Content-Length")?.toLongOrNull() ?: -1L,
                        response.header("Content-Range"), response.header("Accept-Ranges")
                    )
                    if (method == "GET" && response.isSuccessful && body != null) {
                        val input = body.byteStream()
                        val buffer = ByteArray(64 * 1024)
                        var first = true
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, count)
                            if (first) {
                                first = false
                                warmFollowing(asset)
                            }
                            if (asset == root || asset.kind == CastAssetKind.SEGMENT) startedMedia = true
                            lastUse = SystemClock.elapsedRealtime()
                        }
                        output.flush()
                    }
                }
                return
            } catch (e: IOException) {
                if (output.started || attempt == 1) throw e
                delay(180)
            }
        }
    }

    override fun close() {
        scope.cancel()
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        segments.evictAll()
        playlists.evictAll()
    }

    private class RelayResponse(private val output: BufferedSink, private val head: Boolean) {
        var started = false
            private set
        fun headers(code: Int, mime: String? = null, length: Long,
                    range: String? = null, accepts: String? = null) {
            started = true
            val status = when (code) {
                200 -> "OK"
                206 -> "Partial Content"
                404 -> "Not Found"
                416 -> "Range Not Satisfiable"
                else -> "Bad Gateway"
            }
            val headers = buildString {
                append("HTTP/1.1 $code $status\r\nConnection: close\r\ntransferMode.dlna.org: Streaming\r\n")
                if (mime != null) append("Content-Type: $mime\r\n")
                if (length >= 0) append("Content-Length: $length\r\n")
                if (range != null) append("Content-Range: $range\r\n")
                if (accepts != null) append("Accept-Ranges: $accepts\r\n")
                append("\r\n")
            }
            output.write(headers.toByteArray(Charsets.ISO_8859_1))
            output.flush()
        }

        fun send(payload: Payload, range: String?): Boolean {
            val size = payload.bytes.size
            if (range == null) {
                headers(200, payload.mime, size.toLong(), accepts = "bytes")
                if (!head) { write(payload.bytes, size); flush() }
                return true
            }
            val span = byteRange(size.toLong(), range)
            if (span == null) {
                headers(416, length = 0, range = "bytes */$size")
                return false
            }
            val (start, end) = span.first to span.last
            val length = (end - start + 1).toInt()
            headers(206, payload.mime, length.toLong(), "bytes $start-$end/$size", "bytes")
            if (!head) { output.write(payload.bytes, start.toInt(), length); flush() }
            return true
        }

        fun write(bytes: ByteArray, count: Int) = output.write(bytes, 0, count)
        fun flush() = output.flush()
    }

    companion object {
        private const val MAX_ASSETS = 12_000
        private const val MAX_PLAYLIST = 1024L * 1024
        private const val MAX_SEGMENT = 6L * 1024 * 1024
        private const val PREFETCH_DEPTH = 2
        private val RANGE = Regex("bytes=(?:[0-9]{1,18}-[0-9]{0,18}|-[0-9]{1,18})", RegexOption.IGNORE_CASE)
        private fun byteRange(size: Long, range: String?): LongRange? {
            if (range == null) return (0L until size).takeUnless { it.isEmpty() }
            val (left, right) = range.substringAfter('=').split('-', limit = 2)
            val start = if (left.isBlank()) (size - (right.toLongOrNull() ?: 0L)).coerceAtLeast(0)
                else left.toLongOrNull() ?: Long.MAX_VALUE
            val end = if (left.isBlank()) size - 1L else minOf(right.toLongOrNull() ?: (size - 1L), size - 1L)
            return (start..end).takeUnless { it.isEmpty() }
        }
        private val client by lazy {
            Http.base.newBuilder()
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .proxy(Proxy.NO_PROXY)
                .dns(object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = Dns.SYSTEM.lookup(hostname).filterNot {
                        it.isAnyLocalAddress || it.isLoopbackAddress || it.isLinkLocalAddress || it.isMulticastAddress
                    }
                })
                .build()
        }

        suspend fun open(local: Inet4Address, receiver: Inet4Address, source: HttpUrl, hls: Boolean,
                         upstream: OkHttpClient = client, smooth: Boolean = false): CastRelay {
            val asset = CastAsset(source, if (hls) CastAssetKind.PLAYLIST else CastAssetKind.OTHER)
            val relay = CastRelay(local, receiver, asset, upstream, smooth = smooth)
            try {
                if (hls) relay.readPlaylist(asset).variant?.let { relay.readPlaylist(it) }
                relay.start()
                return relay
            } catch (e: Exception) {
                relay.close()
                throw e
            }
        }

        suspend fun openCached(local: Inet4Address, receiver: Inet4Address, media: OfflineCastMedia): CastRelay {
            check(media.contains(media.url, 0, media.length(media.url)))
            val root = CastAsset(media.url, if (media.hls) CastAssetKind.PLAYLIST else CastAssetKind.OTHER)
            val relay = CastRelay(local, receiver, root, client, media)
            try {
                if (media.hls) relay.readPlaylist(root).variant?.let { relay.readPlaylist(it) }
                relay.start()
                return relay
            } catch (e: Exception) {
                relay.close()
                throw e
            }
        }

        private fun request(url: HttpUrl, method: String = "GET", range: String? = null) =
            Request.Builder().url(url).header("User-Agent", CmsApi.UA).header("Accept-Encoding", "identity")
                .method(method, null).apply { if (range != null) header("Range", range) }.build()

        private fun mediaMime(asset: CastAsset, header: String?): String {
            val type = header?.substringBefore(';')?.trim()
            return if (type.isNullOrBlank() || type == "application/octet-stream") {
                CastProtocol.mimeType(asset.url.toString()).takeUnless { it == "video/*" } ?: "application/octet-stream"
            } else type
        }
    }
}
