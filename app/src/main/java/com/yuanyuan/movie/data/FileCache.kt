package com.yuanyuan.movie.data

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 大块 JSON 缓存文件存储（位于 filesDir/cache）：
 * - 避免把数百 KB 的首页/片源/榜单 JSON 塞进 SharedPreferences（主线程解析与全量落盘卡顿）。
 * - 写入与删除走独立单线程后台队列，顺序原子落盘（临时文件 + rename），读路径带内存热缓存。
 * - 兼容旧版本：首次迁移时把旧 SharedPreferences 中的大块 JSON 落盘到文件后再移除旧键。
 */
internal object FileCache {

    private const val DIR_NAME = "cache"
    private const val ABSENT = "\u0000"

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "yy-file-cache").apply { isDaemon = true }
    }

    private val memory = ConcurrentHashMap<String, String>()

    @Volatile
    private var dir: File? = null

    fun init(context: Context) {
        flush()
        dir = File(context.applicationContext.filesDir, DIR_NAME)
        memory.clear()
    }

    fun read(name: String): String? {
        memory[name]?.let { cached -> return if (cached == ABSENT) null else cached }
        val file = fileFor(name) ?: return null
        val content = runCatching {
            if (file.isFile && file.length() > 0L) file.readText(Charsets.UTF_8) else null
        }.getOrNull()
        memory[name] = content ?: ABSENT
        return content
    }

    fun hasContent(name: String): Boolean {
        memory[name]?.let { cached -> return cached != ABSENT && cached.isNotBlank() }
        val file = fileFor(name) ?: return false
        return file.isFile && file.length() > 0L
    }

    fun bytesOf(name: String): Long {
        memory[name]?.let { cached ->
            return if (cached == ABSENT) 0L else cached.toByteArray(Charsets.UTF_8).size.toLong()
        }
        val file = fileFor(name) ?: return 0L
        return if (file.isFile) file.length() else 0L
    }

    fun writeAsync(name: String, content: String) {
        memory[name] = content
        val targetDir = dir ?: return
        io.execute { writeAtomic(targetDir, name, content) }
    }

    fun removeAsync(name: String) {
        memory[name] = ABSENT
        val targetDir = dir ?: return
        io.execute {
            runCatching { File(targetDir, name).delete() }
            runCatching { File(targetDir, "$name.tmp").delete() }
        }
    }

    /**
     * 兼容旧版本 SharedPreferences 的大块 JSON 键：
     * 仅在旧键存在时触发一次，先同步落盘到 filesDir/cache 再删除旧键，避免中途崩溃丢数据。
     */
    fun migrateFromPrefs(sp: SharedPreferences, legacyKey: String, fileName: String) {
        if (!sp.contains(legacyKey)) return
        val legacy = sp.getString(legacyKey, null)
        val targetDir = dir
        if (!legacy.isNullOrBlank()) {
            if (!hasContent(fileName)) {
                memory[fileName] = legacy
                if (targetDir != null) {
                    writeAtomic(targetDir, fileName, legacy)
                }
            }
        }
        sp.edit().remove(legacyKey).apply()
    }

    fun flush() {
        runCatching { io.submit { }.get() }
    }

    private fun fileFor(name: String): File? {
        val targetDir = dir ?: return null
        return File(targetDir, name)
    }

    private fun writeAtomic(targetDir: File, name: String, content: String) {
        runCatching {
            if (!targetDir.exists()) targetDir.mkdirs()
            val target = File(targetDir, name)
            val tmp = File(targetDir, "$name.tmp")
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
        }
    }
}
