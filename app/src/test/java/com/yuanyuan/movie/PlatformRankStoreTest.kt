package com.yuanyuan.movie

import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlatformRankStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlatformRankStoreTest {

    private fun group(name: String, sourceKey: String = "s1") = MovieGroup(
        movie = Movie(name = name, sourceKey = sourceKey, vodId = name),
        sources = listOf(Movie(name = name, sourceKey = sourceKey, vodId = name))
    )

    @Test
    fun exactAndFuzzyNamesMatchExistingGroups() {
        val groups = listOf(
            group("八仙"),
            group("极限逃生2026"),
            group("空枪"),
            group("八仙过海"),
            group("完全无关的片名")
        )
        val picked = PlatformRankStore.pick(groups)
        val names = picked.map { it.name }
        assertEquals(listOf("八仙", "空枪", "极限逃生2026"), names)
        assertTrue(picked.none { it.name == "八仙过海" })
        assertTrue(picked.none { it.name == "完全无关的片名" })
    }

    @Test
    fun pickDoesNotKeepPlatformTitleWithoutSource() {
        val groups = listOf(group("八仙"), group("空枪"))
        val entries = listOf(
            com.yuanyuan.movie.data.PlatformRankStore.Entry("八仙！", listOf("bilibili"), 1),
            com.yuanyuan.movie.data.PlatformRankStore.Entry("空枪", listOf("iqiyi"), 2),
            com.yuanyuan.movie.data.PlatformRankStore.Entry("完全不存在的平台片名", listOf("tencent"), 3)
        )
        val rail = PlatformRankStore.pick(groups, entries)
        assertEquals(listOf("八仙", "空枪"), rail.map { it.name })
    }

    @Test
    fun noMatchWhenOnlyShortFuzzyNames() {
        val groups = listOf(group("八仙过海"), group("空枪2"))
        val picked = PlatformRankStore.pick(groups)
        assertFalse(picked.any { it.name == "八仙过海" })
    }
}
