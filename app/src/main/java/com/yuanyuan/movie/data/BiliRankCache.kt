package com.yuanyuan.movie.data

import com.google.gson.reflect.TypeToken

/**
 * B 站榜成品缓存：保存“已经和 CMS 匹配好的片单”，
 * 打开榜单页时先渲染缓存，再在后台做增量更新，避免每次全量补搜 100 条。
 */
object BiliRankCache {
    /** 完整成品至少覆盖 B 站榜单的 80%；低于此值视为补搜中断，不能覆盖旧榜。 */
    fun isComplete(items: List<MovieGroup>, total: Int = total()): Boolean {
        val expected = total.takeIf { it > 0 } ?: 100
        return items.isNotEmpty() && items.size >= (expected * 0.8).toInt()
    }
    fun items(): List<MovieGroup> {
        val raw = runCatching { Prefs.biliPage() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val type = object : TypeToken<List<MovieGroup>>() {}.type
        return runCatching {
            Json.gson.fromJson<List<MovieGroup>>(raw, type)
        }.getOrNull().orEmpty().let(::activeItems)
    }

    internal fun activeItems(items: List<MovieGroup>): List<MovieGroup> {
        if (items.isEmpty()) return emptyList()
        val enabled = Prefs.enabledSources().associate { it.key to it.api.trimEnd('/') }
        return items.mapNotNull { group ->
            val records = group.sources.filter { movie ->
                enabled[movie.sourceKey] == movie.sourceApi.orEmpty().trimEnd('/') && CmsApi.biliFeature(movie)
            }
            val primary = records.firstOrNull { it.sameRecord(group.movie) }
                ?: records.firstOrNull() ?: return@mapNotNull null
            group.copy(movie = primary.copy(name = group.name), sources = records)
        }
    }

    fun total(): Int = runCatching { Prefs.biliPageTotal() }.getOrDefault(0)

    fun at(): Long = runCatching { Prefs.biliPageAt() }.getOrDefault(0L)

    /** 分批补搜的中间结果：App 被杀后下次从断点继续，不用从 5 部重来。 */
    fun progressItems(): List<MovieGroup> {
        val raw = runCatching { Prefs.biliPageProgress() }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: return emptyList()
        val at = runCatching { Prefs.biliPageProgressAt() }.getOrDefault(0L)
        if (at <= 0L || System.currentTimeMillis() - at > 7L * 24 * 60 * 60 * 1000) return emptyList()
        val type = object : TypeToken<List<MovieGroup>>() {}.type
        return runCatching {
            Json.gson.fromJson<List<MovieGroup>>(raw, type)
        }.getOrNull().orEmpty().let(::activeItems)
    }

    fun progressTotal(): Int = runCatching { Prefs.biliPageProgressTotal() }.getOrDefault(0)

    fun progressAt(): Long = runCatching { Prefs.biliPageProgressAt() }.getOrDefault(0L)

    fun saveProgress(items: List<MovieGroup>, total: Int, at: Long = System.currentTimeMillis()) {
        if (items.isEmpty()) return
        // 已有完整成品时不再写进度，避免把完整榜降级。
        val saved = items()
        if (saved.isNotEmpty() && isComplete(saved, total())) return
        runCatching {
            Prefs.saveBiliPageProgress(Json.gson.toJson(items), total, at)
        }
    }

    fun save(items: List<MovieGroup>, total: Int, at: Long = System.currentTimeMillis()) {
        if (items.isEmpty()) return
        // 补搜超时只回来 20/22 部时，保留上一次完整榜，避免用户看到榜单缩水。
        if (!isComplete(items, total)) return
        runCatching {
            Prefs.saveBiliPage(Json.gson.toJson(items), total, at)
        }
    }

    /**
     * 记住“榜单里有、但所有片源都没有”的片名，下次刷新不再重复搜这些必失败项。
     * 只有成品片单已经接近完整时才记录；否则一次网络超时返回 22 部，
     * 会把另外 78 部误标成无源，之后再也不会重搜。
     */
    fun saveMissing(entries: List<PlatformRankStore.Entry>, at: Long = System.currentTimeMillis()) {
        if (items().size < 90) return
        runCatching {
            val present = items().map { PlatformRankStore.normalizeTitle(it.name) }.toSet()
            val missing = entries
                .map { PlatformRankStore.normalizeTitle(it.name) }
                .filter { it.isNotBlank() && it !in present }
                .distinct()
            Prefs.saveBiliPageMissing(Json.gson.toJson(missing), at)
        }
    }

    /** 7 天内的无源片名负缓存；成品明显不完整时忽略旧负缓存，强制重新补搜。 */
    fun missingTitles(): Set<String> {
        if (items().size < 90) return emptySet()
        val at = runCatching { Prefs.biliPageMissingAt() }.getOrDefault(0L)
        if (at <= 0L || System.currentTimeMillis() - at > 7L * 24 * 60 * 60 * 1000) return emptySet()
        val raw = runCatching { Prefs.biliPageMissing() }.getOrNull() ?: return emptySet()
        val type = object : TypeToken<List<String>>() {}.type
        return runCatching {
            Json.gson.fromJson<List<String>>(raw, type)
        }.getOrNull().orEmpty().filter { it.isNotBlank() }.toSet()
    }

    fun clearMissing() {
        runCatching { Prefs.saveBiliPageMissing("[]") }
    }

    fun clear() {
        BiliRankSync.clear()
        runCatching {
            Prefs.clearBiliPage()
            Prefs.clearBiliRank()
        }
        PlatformLiveRank.clearBilibiliMemory()
    }
}
