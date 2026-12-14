package com.yuanyuan.movie.ui

import android.content.Context
import android.os.SystemClock
import java.io.File
import java.security.MessageDigest

/**
 * 海报磁盘缓存（cacheDir/posters，上限 100MB）：
 * - 按 URL MD5 映射文件，原子临时文件 rename 落盘；
 * - 命中时更新 lastModified，定期按 LRU 淘汰最旧文件。
 */
internal class PosterDiskCache {

    companion object {
        const val MAX_IMAGE_BYTES = 8L * 1024 * 1024
        const val MAX_DISK_BYTES = 100L * 1024 * 1024
        private const val TRIM_INTERVAL_MS = 60_000L
    }

    private val lock = Any()
    private var lastTrimAt = 0L

    @Volatile
    private var dir: File? = null

    fun init(context: Context) {
        dir = File(context.applicationContext.cacheDir, "posters")
    }

    fun isInitialized(): Boolean = dir != null

    fun readBytes(url: String): ByteArray? {
        val file = diskFile(url) ?: return null
        return synchronized(lock) {
            file.takeIf { it.length() in 1..MAX_IMAGE_BYTES }?.let {
                runCatching { it.readBytes() }.getOrNull()?.also {
                    file.setLastModified(System.currentTimeMillis())
                }
            }
        }
    }

    fun deleteIfPresent(url: String) {
        val file = diskFile(url) ?: return
        synchronized(lock) {
            if (file.exists()) file.delete()
        }
    }

    fun writeBytes(url: String, bytes: ByteArray) {
        val targetDir = dir ?: return
        val file = diskFile(url) ?: return
        synchronized(lock) {
            runCatching {
                targetDir.mkdirs()
                val temporary = File(targetDir, file.name + ".tmp")
                temporary.writeBytes(bytes)
                if (!temporary.renameTo(file)) temporary.delete()
                trimLocked(targetDir)
            }
        }
    }

    fun clear() {
        val targetDir = dir ?: return
        synchronized(lock) {
            targetDir.listFiles()?.forEach { it.delete() }
        }
    }

    private fun trimLocked(targetDir: File) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrimAt < TRIM_INTERVAL_MS && lastTrimAt != 0L) return
        lastTrimAt = now
        val files = targetDir.listFiles()?.filter { it.isFile } ?: return
        var bytes = files.sumOf { it.length() }
        for (file in files.sortedBy { it.lastModified() }) {
            if (bytes <= MAX_DISK_BYTES) break
            val size = file.length()
            if (file.delete()) bytes -= size
        }
    }

    private fun diskFile(url: String): File? {
        val targetDir = dir ?: return null
        val key = MessageDigest.getInstance("MD5").digest(url.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(targetDir, key)
    }
}
