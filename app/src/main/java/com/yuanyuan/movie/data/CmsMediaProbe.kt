package com.yuanyuan.movie.data

import androidx.media3.common.MimeTypes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.Request
import okio.Buffer
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 源健康检查与播放/下载媒体头探测。
 */
internal object CmsMediaProbe {

    suspend fun probePlayable(url: String): Boolean =
        probePlayableOutcome(url) == CmsApi.ProbeOutcome.PLAYABLE

    /** The picker reports a sample, never a decoder verdict. No result here blacklists a stream. */
    internal data class MenuEvidence(
        val kind: Kind,
        val code: Int? = null,
        val hls: Boolean = false
    ) {
        enum class Kind { MEDIA, HTTP_ERROR, NOT_MEDIA, TIMEOUT, NETWORK_ERROR, UNKNOWN }
    }

    suspend fun inspectMenu(url: String): MenuEvidence = withContext(Dispatchers.IO) {
        if (!CmsParser.isPlayableUrl(url)) return@withContext MenuEvidence(MenuEvidence.Kind.UNKNOWN)
        val client = CmsHttpClient.client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()
        suspend fun sample(range: Boolean): MenuEvidence {
            val request = Request.Builder().url(url).header("User-Agent", Http.UA)
                .header("Accept", "*/*")
                .apply { if (range) header("Range", "bytes=0-1023") }
                .build()
            return client.newCall(request).awaitBody { response ->
                if (!response.isSuccessful) return@awaitBody MenuEvidence(MenuEvidence.Kind.HTTP_ERROR, response.code)
                val source = response.body?.source() ?: return@awaitBody MenuEvidence(MenuEvidence.Kind.NOT_MEDIA)
                // A CDN can redirect a .mp4 address to a playlist (or serve .m3u as octet-stream).
                // Peek at a bounded prefix instead of waiting for 1 KiB or EOF on a slow connection.
                source.request(12)
                val prefixBytes = source.buffer.clone().readByteArray(minOf(source.buffer.size, 1024L))
                val text = prefixBytes.decodeToString().trimStart('\uFEFF', ' ', '\n', '\r', '\t')
                val hls = text.substringBefore('\n').trimEnd().equals("#EXTM3U", ignoreCase = true)
                val mp4 = prefixBytes.size >= 8 && prefixBytes.decodeToString(4, 8) == "ftyp"
                val webm = prefixBytes.size >= 4 && prefixBytes[0] == 0x1A.toByte() &&
                    prefixBytes[1] == 0x45.toByte() && prefixBytes[2] == 0xDF.toByte() && prefixBytes[3] == 0xA3.toByte()
                val mime = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
                val looksBinary = prefixBytes.any { it.toInt() in 0..8 || it.toInt() < 0 }
                val knownType = (mime.startsWith("video/") || mime.startsWith("audio/")) && looksBinary
                val errorPage = text.startsWith("<") || text.startsWith("{") || text.startsWith("[")
                if (!errorPage && (hls || mp4 || webm || knownType)) MenuEvidence(MenuEvidence.Kind.MEDIA, hls = hls)
                else MenuEvidence(MenuEvidence.Kind.NOT_MEDIA)
            }
        }
        try {
            val ranged = !url.substringBefore('?').substringBefore('#').endsWith(".m3u8", true) &&
                !url.substringBefore('?').substringBefore('#').endsWith(".m3u", true)
            val first = sample(range = ranged)
            // Some hosts reject only range requests. Confirm even a ranged 404/410 with one
            // plain GET in the SAME deadline before labelling this episode link missing.
            if (ranged && first.code in setOf(403, 404, 405, 410, 416, 501)) sample(range = false) else first
        } catch (e: CancellationException) {
            throw e
        } catch (_: java.io.InterruptedIOException) {
            MenuEvidence(MenuEvidence.Kind.TIMEOUT)
        } catch (_: IOException) {
            MenuEvidence(MenuEvidence.Kind.NETWORK_ERROR)
        } catch (_: Exception) {
            MenuEvidence(MenuEvidence.Kind.UNKNOWN)
        }
    }

    suspend fun probePlayableOutcome(url: String): CmsApi.ProbeOutcome = withContext(Dispatchers.IO) {
        if (!CmsParser.isPlayableUrl(url)) return@withContext CmsApi.ProbeOutcome.DEFINITELY_DEAD
        val isM3u8Url = url.contains(".m3u8", true)
        val probeClient = CmsHttpClient.client.newBuilder().callTimeout(6, TimeUnit.SECONDS).build()

        suspend fun attempt(useRange: Boolean): Int {
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", Http.UA)
                .header("Accept", "*/*")
                .apply { if (useRange) header("Range", "bytes=0-1023") }
                .build()
            return probeClient.newCall(request).awaitBody { response ->
                if (!response.isSuccessful) return@awaitBody -response.code
                val body = response.body ?: return@awaitBody 0
                val contentType = response.header("Content-Type").orEmpty()
                if (!isM3u8Url && !contentType.contains("mpegurl", true)) {
                    return@awaitBody if (contentType.contains("html", true)) 0 else 1
                }
                val buffer = Buffer()
                val source = body.source()
                while (buffer.size < 1024L) {
                    val read = source.read(buffer, 1024L - buffer.size)
                    if (read == -1L) break
                }
                val text = buffer.readUtf8().removePrefix("\uFEFF")
                if (text.contains("#EXTM3U", true) || text.contains("#EXTINF", true)) 1 else 0
            }
        }

        try {
            val first = attempt(useRange = !isM3u8Url)
            if (first > 0) return@withContext CmsApi.ProbeOutcome.PLAYABLE
            if (first == 0 || first == -404 || first == -410) return@withContext CmsApi.ProbeOutcome.DEFINITELY_DEAD
            if (!isM3u8Url && first in setOf(-403, -405, -416, -501)) {
                val retry = attempt(useRange = false)
                return@withContext when {
                    retry > 0 -> CmsApi.ProbeOutcome.PLAYABLE
                    retry == 0 || retry == -404 || retry == -410 -> CmsApi.ProbeOutcome.DEFINITELY_DEAD
                    else -> CmsApi.ProbeOutcome.REJECTED_OR_TIMEOUT
                }
            }
            CmsApi.ProbeOutcome.REJECTED_OR_TIMEOUT
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            CmsApi.ProbeOutcome.REJECTED_OR_TIMEOUT
        }
    }

    suspend fun testSource(source: Source): Pair<Boolean, String> {
        val json = CmsHttpClient.getJson(CmsHttpClient.buildUrl(source.api, "ac=videolist&pg=1"))
            ?: return false to "无法连接，检查地址是否正确"
        val list = json.getAsJsonArray("list") ?: return false to "返回格式不是 Apple CMS"
        return true to "连接成功，本页 ${list.size()} 条数据"
    }

    suspend fun probeDownloadMime(url: HttpUrl): String? = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url)
            .header("User-Agent", Http.UA)
            .header("Range", "bytes=0-511")
            .build()
        try {
            CmsHttpClient.client.newBuilder().callTimeout(4, TimeUnit.SECONDS).build().newCall(request).awaitBody { response ->
                if (!response.isSuccessful) return@awaitBody null
                val type = response.header("Content-Type").orEmpty().substringBefore(';').trim().lowercase(Locale.ROOT)
                if (type.contains("html") || type.contains("json")) return@awaitBody null
                val input = response.body?.source() ?: return@awaitBody null
                input.request(16)
                val bytes = input.buffer.clone().readByteArray(minOf(input.buffer.size, 16L))
                if (bytes.isEmpty()) return@awaitBody null
                val prefix = bytes.decodeToString().trimStart('\uFEFF', ' ', '\r', '\n')
                if (prefix.startsWith("<") || prefix.startsWith("{")) return@awaitBody null
                when {
                    prefix.startsWith("#EXTM3U") || type.contains("mpegurl") -> MimeTypes.APPLICATION_M3U8
                    type == MimeTypes.VIDEO_MP4 || (bytes.size >= 8 && bytes.decodeToString(4, 8) == "ftyp") ->
                        MimeTypes.VIDEO_MP4
                    type == MimeTypes.VIDEO_WEBM || bytes.take(4) == listOf(0x1A, 0x45, 0xDF, 0xA3).map(Int::toByte) ->
                        MimeTypes.VIDEO_WEBM
                    else -> null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            null
        }
    }

    suspend fun probeDownloadPart(url: HttpUrl, position: Long, length: Long): Boolean {
        if (!url.noCredentials || position !in 0..Long.MAX_VALUE - 31) return false
        val count = length.takeIf { it > 0 }?.coerceAtMost(32L) ?: 32L
        val request = Request.Builder().url(url).header("User-Agent", Http.UA)
            .header("Range", "bytes=$position-" + (position + count - 1)).build()
        return try {
            CmsHttpClient.client.newBuilder().callTimeout(3, TimeUnit.SECONDS).build().newCall(request).awaitBody { response ->
                val type = response.header("Content-Type").orEmpty().lowercase(Locale.ROOT)
                if (!response.isSuccessful || "html" in type || "json" in type) return@awaitBody false
                val input = response.body?.source() ?: return@awaitBody false
                input.request(16)
                val size = minOf(input.buffer.size, 16)
                val prefix = input.buffer.clone().readByteArray(size).decodeToString().trimStart().lowercase(Locale.ROOT)
                size > 0 && !prefix.startsWith("<html") && !prefix.startsWith("<!") &&
                    !prefix.startsWith("<?xml") && !prefix.startsWith("{\"")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            false
        }
    }
}
