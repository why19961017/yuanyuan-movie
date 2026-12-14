package com.yuanyuan.movie.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.CoverFingerprint
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.MovieIdentity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * 封面视觉指纹计算与跨源同片封面去重模块。
 */
internal object PosterFingerprint {

    suspend fun identifyDuplicateCovers(
        groups: List<MovieGroup>,
        memoryCache: PosterMemoryCache,
        fetchBytes: suspend (String, Map<String, String>, Long) -> ByteArray?
    ): Map<String, CoverFingerprint> {
        val urls = groups.groupBy { it.titleBucket }.values.asSequence().filter { it.size > 1 }
            .flatMap { candidates ->
                val records = candidates.flatMap { it.sources }
                records.asSequence().filter { first -> records.any { MovieIdentity.couldShareCover(first, it) } }
            }.map { it.pic }.distinct().take(16).toList()
        if (urls.isEmpty()) return emptyMap()
        val found = ConcurrentHashMap<String, CoverFingerprint>()
        val gate = Semaphore(3)
        withTimeoutOrNull(4_000L) {
            coroutineScope {
                urls.map { url ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val mark = memoryCache.getFingerprint(url) ?: fetchFingerprint(url, fetchBytes)
                            if (mark != null) {
                                memoryCache.putFingerprint(url, mark)
                                found[url] = mark
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return found.toMap()
    }

    private suspend fun fetchFingerprint(
        url: String,
        fetchBytes: suspend (String, Map<String, String>, Long) -> ByteArray?
    ): CoverFingerprint? {
        val bytes = fetchBytes(url, mapOf("User-Agent" to CmsApi.UA, "Accept" to "image/*"), 786_432)
            ?: return null
        val bitmap = decodeFingerprintBitmap(bytes) ?: return null
        return try { fingerprint(bitmap) } finally { bitmap.recycle() }
    }

    private fun decodeFingerprintBitmap(bytes: ByteArray): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth < 18 || bounds.outHeight < 16) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 256) sample *= 2
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
    }.getOrNull()

    fun fingerprint(bitmap: Bitmap): CoverFingerprint? = runCatching {
        if (bitmap.width < 9 || bitmap.height < 8) return null
        val small = Bitmap.createScaledBitmap(bitmap, 9, 8, true)
        val pixels = IntArray(72)
        small.getPixels(pixels, 0, 9, 0, 0, 9, 8)
        if (small !== bitmap) small.recycle()
        val luma = pixels.map { color ->
            3 * (color shr 16 and 255) + 6 * (color shr 8 and 255) + (color and 255)
        }
        if (luma.max() - luma.min() < 210) return null
        var edges = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            if (luma[y * 9 + x] > luma[y * 9 + x + 1]) edges = edges or (1L shl (y * 8 + x))
        }
        val colors = (0 until 9).map { tile ->
            val x = (tile % 3) * 3 + 1
            val y = (tile / 3) * 3
            pixels[(y + 1) * 9 + x]
        }
        CoverFingerprint(bitmap.width * 1_000 / bitmap.height, edges, colors)
    }.getOrNull()
}
