package com.yuanyuan.movie.ui.home

import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Rail
import org.junit.Assert.assertEquals
import org.junit.Test

class HomePresentationTest {
    private fun sample(id: String, year: String = "2026"): MovieGroup {
        val movie = Movie(name = "同名作品", year = year, type = "电影", sourceKey = "fixture", vodId = id)
        return MovieGroup(movie, listOf(movie))
    }

    @Test fun updatesStaySecondAndRestoredCategorySurvivesRefresh() {
        assertEquals(listOf("全部", HomePresentation.UPDATES, "电影", "剧集", "纪录片"),
            HomePresentation.tabs(listOf("全部", "电影", "剧集", "电影"), "纪录片"))
    }

    @Test fun heroAvoidsHistoryButRetainsRemakeAndFallsBackWhenNecessary() {
        val old = sample("1", "2001")
        val new = sample("2")
        assertEquals(listOf(new), HomePresentation.highlights(listOf(old, new, new), listOf(old)))
        assertEquals(listOf(old), HomePresentation.highlights(listOf(old), listOf(old)))
    }

    @Test fun sectionsPreserveRankOrderAndSeparatePersonalHistoryFromDiscovery() {
        val pair = listOf(sample("1"), sample("2", "2018"))
        val ranks = Rail("电影", "全网热榜", "", pair)
        val bili = Rail("bilibili", "B站电影榜", "", pair.reversed())
        val premiere = Rail("premieres", "平台上新", "核对中", emptyList())
        val sections = HomePresentation.sections(pair, premiere, listOf(bili, ranks, Rail("剧集", "剧集", "", pair)))
        assertEquals(listOf("继续观看", "平台上新", "电影热榜", "B站电影榜"), sections.map { it.title })
        assertEquals(bili, sections.last())
        assertEquals(pair, sections[2].items)
    }

    @Test fun expandedMoviePreviewDoesNotReplaceTheRankedList() {
        val preview = listOf(sample("2"))
        val rank = Rail("电影", "电影热榜", "", listOf(sample("1")))
        assertEquals(listOf(rank), HomePresentation.sections(emptyList(), null, listOf(rank), preview))
        assertEquals(preview, HomePresentation.sections(emptyList(), null, emptyList(), preview).single().items)
    }
}
