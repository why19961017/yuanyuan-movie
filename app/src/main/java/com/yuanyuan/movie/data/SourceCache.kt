package com.yuanyuan.movie.data

import com.google.gson.reflect.TypeToken

/**
 * 已补全过的多源片单本地缓存。
 *
 * 详情页打开时先读它，播放不再等“正在补全可用片源”；
 * 只有缓存超过 24 小时、片源配置变化，或播放器把所有源都试失败后才重新补搜。
 */
object SourceCache {
    private const val TTL_MS = 24L * 60 * 60 * 1000
    private const val MAX_ENTRIES = 180

    data class Entry(
        val group: MovieGroup = MovieGroup(),
        val savedAt: Long = 0L,
        val signature: String = ""
    )

    @Volatile
    private var memory: Map<String, Entry>? = null

    fun signature(): String = Prefs.enabledSources()
        .sortedBy { it.key }
        .joinToString("|") { "${it.key}:${it.api}" }

    fun keyOf(group: MovieGroup): String {
        val record = group.primarySource
        return "work-v6|${record.uid}|${record.sourceApi}|${record.matchName}|${signature()}"
    }

    @Synchronized
    fun get(group: MovieGroup): MovieGroup? = read()[keyOf(group)]?.group
        ?.takeIf { group.primarySource.matchesDetail(it.primarySource) }
        ?.let { group.withMatchingSources(it.sources) }

    @Synchronized
    fun isFresh(group: MovieGroup): Boolean {
        val entry = read()[keyOf(group)] ?: return false
        if (!group.primarySource.matchesDetail(entry.group.primarySource)) return false
        val ttl = if (entry.group.sources.size < Prefs.enabledSources().size) 10L * 60 * 1000 else TTL_MS
        return System.currentTimeMillis() - entry.savedAt <= ttl
    }

    @Synchronized
    fun save(group: MovieGroup) {
        if (group.sources.isEmpty()) return
        val map = read().toMutableMap()
        map[keyOf(group)] = Entry(
            group = group,
            savedAt = System.currentTimeMillis(),
            signature = signature()
        )
        val trimmed = if (map.size > MAX_ENTRIES) {
            map.entries.sortedByDescending { it.value.savedAt }
                .take(MAX_ENTRIES)
                .associate { it.key to it.value }
        } else {
            map.toMap()
        }
        memory = trimmed
        runCatching {
            Prefs.saveSourceCache(Json.gson.toJson(trimmed))
        }
    }

    @Synchronized
    fun invalidate(group: MovieGroup) {
        val map = read().toMutableMap()
        map.remove(keyOf(group))
        memory = map.toMap()
        runCatching {
            Prefs.saveSourceCache(Json.gson.toJson(map))
        }
    }

    fun clear() {
        memory = emptyMap()
        runCatching { Prefs.clearSourceCache() }
    }

    @Synchronized
    private fun read(): Map<String, Entry> {
        memory?.let { return it }
        val raw = runCatching { Prefs.sourceCache() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: run {
            memory = emptyMap()
            return emptyMap()
        }
        val type = object : TypeToken<Map<String, Entry>>() {}.type
        val parsed = runCatching {
            Json.gson.fromJson<Map<String, Entry>>(raw, type)
        }.getOrNull().orEmpty()
        memory = parsed
        return parsed
    }
}
