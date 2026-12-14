package com.yuanyuan.movie

import com.yuanyuan.movie.data.*
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class PremiereCoverageTest {
    private val now = 1_790_000_000_000L
    private val release = PremiereCatalog.Release("星海第二季", "剧集", year = 2026)
    private val lines = listOf(PlayLine("sample", listOf(Episode("1", "https://example.invalid/one.mp4"))))
    private val tv = Movie(name = "星海第2季", year = "2026", type = "国产剧", vodId = "a",
        sourceKey = "test", sourceApi = "local", directLines = lines)

    @Test fun usesOnlyTheEnabledCompatibleRowsFromAMixedGroup() {
        val unavailable = tv.copy(sourceKey = "disabled")
        val group = MovieGroup(unavailable, listOf(unavailable, tv.copy(sourceApi = "old"),
            tv.copy(directLines = emptyList()), tv.copy(name = "星海第一季"), tv))
        val ready = PremiereCatalog.readyGroups(listOf(group), mapOf("test" to "local"))
        assertEquals(listOf(tv), PremiereCatalog.match(release, ready, now)?.sources)
    }

    @Test fun numericSeasonFallbackSurvivesWrongYearAndWrongKindOnFirstPage() = runBlocking {
        val queries = mutableListOf<String>()
        val result = PremiereCatalog.resolve(release, now, { term, page ->
            queries += "$term:$page"
            CmsApi.SearchBatch(if (term == release.name)
                listOf(tv.copy(year = "2021"), tv.copy(type = "动作片")) else listOf(tv), true)
        }, { error("No details for a parsed line") })
        assertEquals(listOf("星海第二季:1", "星海第2季:1"), queries)
        assertEquals(tv.vodId, result.group?.movie?.vodId)
    }

    @Test fun secondPageIsBoundedAndOnlyRequestedWhenAdvertised() = runBlocking {
        val pages = mutableListOf<Int>()
        val result = PremiereCatalog.resolve(release, now, { _, page ->
            pages += page
            CmsApi.SearchBatch(if (page == 1) emptyList() else listOf(tv), true, page + 1)
        }, { error("unexpected detail") })
        assertEquals(listOf(1, 2), pages)
        assertNotNull(result.group)
        assertTrue(result.complete)
    }

    @Test fun rejectsWrongSeasonSequelEditionAndAmbiguousOrMissingLines() = runBlocking {
        for (rows in listOf(listOf(tv.copy(name = "星海第一季")), listOf(tv.copy(name = "星海")),
            listOf(tv.copy(name = "星海第二季导演剪辑版")), listOf(tv.copy(year = "2024")),
            listOf(tv, tv.copy(vodId = "b")), listOf(tv.copy(directLines = listOf(PlayLine()))))) {
            assertNull(PremiereCatalog.resolve(release, now, { _, _ -> CmsApi.SearchBatch(rows, true) }, { null }).group)
        }
        val film = PremiereCatalog.Release("Ａ城：起点", "电影", year = 2026)
        val first = tv.copy(name = "A城起点", type = "动作片")
        assertNotNull(PremiereCatalog.match(film, listOf(MovieGroup(first, listOf(first))), now))
        val sequel = first.copy(name = "A城起点2")
        assertNull(PremiereCatalog.match(film, listOf(MovieGroup(sequel, listOf(sequel))), now))
    }

    @Test fun timeoutDoesNotDropCompletedSiblingOrStartNextBatch() = runBlocking {
        val hits = mutableListOf<Int>()
        val started = mutableListOf<Int>()
        val completed = PremiereCatalog.scanSource((0..8).toList(), 250L, { index ->
            started += index
            if (index == 1) awaitCancellation()
            PremiereCatalog.Lookup(true, MovieGroup(tv, listOf(tv)))
        }) { rows -> hits += rows.keys; true }
        assertEquals((0..5).toSet(), started.toSet())
        assertEquals(setOf(0, 2, 3, 4, 5), completed)
        assertEquals(completed, hits.toSet())
        assertEquals(5, hits.size)
    }

    @Test fun noRetryAfterNoResponseAndNoFalseSuccessOnFailedDetail() = runBlocking {
        var calls = 0
        val noAnswer = PremiereCatalog.resolve(release, now, { _, _ ->
            calls++
            CmsApi.SearchBatch(emptyList(), false)
        }, { error("unexpected detail") })
        assertFalse(noAnswer.complete)
        assertEquals(1, calls)
        val unknown = PremiereCatalog.resolve(release, now, { _, _ ->
            CmsApi.SearchBatch(listOf(tv.copy(directLines = null)), true)
        }, { null })
        assertFalse(unknown.complete)
        assertNull(unknown.group)
    }
}
