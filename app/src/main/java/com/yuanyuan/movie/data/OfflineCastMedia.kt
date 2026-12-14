package com.yuanyuan.movie.data

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.DownloadRequest
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@UnstableApi
internal class OfflineCastMedia(
    private val request: DownloadRequest, private val cache: Cache, private val factory: DataSource.Factory
) {
    val url = requireNotNull(request.uri.toString().toHttpUrlOrNull()?.takeIf { it.noCredentials })
    val mime = when (request.mimeType) {
        MimeTypes.APPLICATION_M3U8 -> CastProtocol.HLS
        MimeTypes.VIDEO_MP4 -> CastProtocol.MP4
        MimeTypes.VIDEO_WEBM -> MimeTypes.VIDEO_WEBM
        else -> CastProtocol.mimeType(url.toString())
    }
    val hls get() = mime == CastProtocol.HLS

    private fun key(url: HttpUrl): String =
        request.customCacheKey?.takeIf { url == this.url } ?: url.toString()

    fun length(url: HttpUrl): Long {
        val key = key(url)
        return ContentMetadata.getContentLength(cache.getContentMetadata(key)).takeIf { it >= 0 }
            ?: cache.getCachedSpans(key).lastOrNull()?.let { it.position + it.length } ?: 0L
    }

    fun contains(url: HttpUrl, start: Long, length: Long): Boolean =
        length > 0 && cache.isCached(key(url), start, length)

    fun <T> read(url: HttpUrl, start: Long, length: Long, block: (DataSource) -> T): T {
        require(contains(url, start, length))
        val source = factory.createDataSource()
        try {
            source.open(DataSpec.Builder().setUri(url.toString()).setKey(key(url))
                .setPosition(start).setLength(length).build())
            return block(source)
        } finally {
            source.close()
        }
    }

    fun playlist(url: HttpUrl, limit: Long): Pair<HttpUrl, String> {
        val size = length(url)
        require(size in 1..limit)
        val base = ContentMetadata.getRedirectedUri(cache.getContentMetadata(key(url)))
            ?.toString()?.toHttpUrlOrNull()?.takeIf { it.noCredentials } ?: url
        val bytes = ByteArray(size.toInt())
        read(url, 0, size) { source ->
            var offset = 0
            while (offset < bytes.size) {
                val count = source.read(bytes, offset, bytes.size - offset)
                check(count > 0)
                offset += count
            }
        }
        return base to bytes.decodeToString()
    }

    fun selectedStreams(base: HttpUrl, text: String): Set<HttpUrl>? {
        val manifest = HlsPlaylistParser().parse(Uri.parse(base.toString()), text.byteInputStream())
            as? HlsMultivariantPlaylist ?: return null
        val selected = if (request.streamKeys.isEmpty()) manifest else manifest.copy(request.streamKeys)
        return selected.mediaPlaylistUrls.mapNotNull { entry ->
            entry.toString().toHttpUrlOrNull()?.takeIf { it.noCredentials && contains(it, 0, length(it)) }
        }.toSet()
    }
}
