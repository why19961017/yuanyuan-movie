package com.yuanyuan.movie.ui

import android.content.ComponentCallbacks2
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.LruCache
import com.yuanyuan.movie.data.CoverFingerprint

/**
 * 海报内存缓存与失败冷却表：
 * - 位图 LruCache 上限 48MB（或可用堆的 1/6）；
 * - 封面指纹 LruCache 最多保留 192 项；
 * - 记录下载失败 URL 的 30 秒冷却窗口，避免滚动时对死链反复重试。
 */
internal class PosterMemoryCache {

    companion object {
        private const val FAIL_COOLDOWN_MS = 30_000L
        private const val MAX_MEMORY_BYTES = 48 * 1024 * 1024
    }

    private val bitmaps = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 6).toInt().coerceAtMost(MAX_MEMORY_BYTES)
    ) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val coverFingerprints = LruCache<String, CoverFingerprint>(192)
    private val failed = mutableMapOf<String, Long>()

    fun getBitmap(key: String): Bitmap? = bitmaps.get(key)

    fun putBitmap(key: String, bitmap: Bitmap) {
        bitmaps.put(key, bitmap)
    }

    fun getFingerprint(url: String): CoverFingerprint? = coverFingerprints.get(url)

    fun putFingerprint(url: String, fingerprint: CoverFingerprint) {
        coverFingerprints.put(url, fingerprint)
    }

    fun pruneExpiredFailures() {
        val now = SystemClock.elapsedRealtime()
        failed.entries.removeAll { now - it.value >= FAIL_COOLDOWN_MS }
    }

    fun isFailed(url: String): Boolean = failed.containsKey(url)

    fun markFailed(url: String) {
        failed[url] = SystemClock.elapsedRealtime()
    }

    fun trimMemory(level: Int) {
        @Suppress("DEPRECATION")
        when {
            level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE -> bitmaps.evictAll()
            level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> bitmaps.trimToSize(bitmaps.maxSize() / 2)
        }
    }

    fun clear() {
        bitmaps.evictAll()
        coverFingerprints.evictAll()
        failed.clear()
    }
}
