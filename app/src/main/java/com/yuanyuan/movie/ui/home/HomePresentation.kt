package com.yuanyuan.movie.ui.home

import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.MovieIdentity
import com.yuanyuan.movie.data.Rail

internal object HomePresentation {
    // UI-only sentinel, never passed to the CMS or saved as a real category.
    const val UPDATES = "__yy_catalog_updates__"

    fun tabs(categories: List<String>, current: String): List<String> =
        (listOf("全部", UPDATES) + categories + current).filter { it.isNotBlank() }.distinct()

    fun highlights(hero: List<MovieGroup>, history: List<MovieGroup>): List<MovieGroup> {
        val distinct = mutableListOf<MovieGroup>()
        for (item in hero) {
            if (item.sources.isEmpty() || distinct.any { same(it, item) }) continue
            distinct.add(item)
        }
        return distinct.filterNot { item -> history.any { same(it, item) } }.ifEmpty { distinct }
    }

    private fun same(a: MovieGroup, b: MovieGroup) =
        a.catalogKey == b.catalogKey || MovieIdentity.sameSavedWork(a.movie, b.movie)

    fun sections(history: List<MovieGroup>, premiere: Rail?, rails: List<Rail>, movies: List<MovieGroup> = emptyList()): List<Rail> = buildList {
        if (history.isNotEmpty()) add(Rail("history", "继续观看", "", history))
        // Keep the catalogue entry reachable even when the platform is still matching titles.
        if (premiere != null) add(premiere)
        val film = rails.firstOrNull { it.key == "电影" && it.items.isNotEmpty() }
        when {
            film != null && film.title.contains("榜") -> add(film.copy(title = "电影热榜"))
            movies.isNotEmpty() -> add(Rail("电影", "电影", "浏览电影片库", movies))
            film?.title == "电影" -> add(film)
        }
        rails.firstOrNull { it.key == "bilibili" }?.let { add(it) }
    }
}
