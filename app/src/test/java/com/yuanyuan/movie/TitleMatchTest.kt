package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test

class TitleMatchTest {
    @Test
    fun languageEditionSuffixesShareCanonicalTitle() {
        assertEquals(
            Movie(name = "阿凡达：火与烬").matchName,
            Movie(name = "阿凡达,火与烬普通话版").matchName
        )
    }

    @Test
    fun differentFilmsStaySeparate() {
        assertNotEquals(
            Movie(name = "阿凡达：火与烬").matchName,
            Movie(name = "阿凡达：水之道").matchName
        )
        assertNotEquals(
            Movie(name = "阿凡达：火与烬").matchName,
            Movie(name = "阿凡达3：火与烬[预告片]").matchName
        )
    }

    @Test
    fun onlyMatchingWorkSharesSources() {
        val movie = Movie(name = "奥德赛", type = "剧情片", year = "2026", sourceKey = "a", vodId = "1", doubanId = 101L)
        val match = movie.copy(name = "奥德赛国语版", type = "电影", sourceKey = "b")
        val otherWorks = listOf(
            movie.copy(year = "1997", sourceKey = "old"),
            movie.copy(type = "纪录片", sourceKey = "documentary"),
            movie.copy(type = "电影解说", sourceKey = "commentary"),
            movie.copy(doubanId = 102L, sourceKey = "other"),
            movie.copy(name = "奥德赛2", sourceKey = "sequel"),
            movie.copy(year = "", doubanId = null, sourceKey = "unknown1"),
            movie.copy(year = "", doubanId = null, sourceKey = "unknown2")
        )
        val all = listOf(movie, match) + otherWorks
        val groups = CmsApi.groupMovies(all)
        assertEquals(otherWorks.size + 1, groups.size)
        assertEquals(listOf(movie, match), groups.single { it.sourceCount == 2 }.sources)
        assertEquals(listOf(movie, match), MovieGroup(movie, all).withMatchingSources().sources)
    }

    @Test
    fun matchingCoverOrCreditsCanConfirmOneWorkAcrossTypes() {
        val film = Movie(name = "南城来信", type = "剧情片", year = "2024", sourceKey = "alpha", vodId = "8",
            pic = "https://img1.doubanio.com/view/photo/s_ratio_poster/public/p1234567890.jpg",
            doubanId = 1234, director = "林明", actors = "陈晨,朱宁")
        val cover = film.copy(type = "动漫", year = "2024年", sourceKey = "beta", vodId = "9",
            pic = "https://img9.doubanio.com/view/photo/l/public/p1234567890.webp", doubanId = null)
        val credits = cover.copy(type = "其他", sourceKey = "gamma", vodId = "10",
            pic = "https://fixture.invalid/another-art.jpg", actors = "陈晨、朱宁")
        val outsider = film.copy(name = "南城来信2", sourceKey = "sequel")
        val groups = CmsApi.groupMovies(listOf(film, cover, credits, outsider))
        assertEquals(2, groups.size)
        assertEquals(setOf("alpha", "beta", "gamma"),
            groups.single { it.name == film.name }.sources.map { it.sourceKey }.toSet())
    }

    @Test
    fun conflictingYearsIdsCreditsAndFormatsDoNotMergeEvenWithSharedCover() {
        val film = Movie(name = "雪线", type = "剧情片", year = "2024", sourceKey = "feature", vodId = "8",
            pic = "https://fixture.invalid/snow.jpg", doubanId = 101, director = "林明", episodeTotal = 1)
        val unrelated = listOf(
            film.copy(sourceKey = "old-film", year = "1997"),
            film.copy(sourceKey = "other-id", doubanId = 202),
            film.copy(sourceKey = "other-director", director = "赵凯"),
            film.copy(sourceKey = "other-format", type = "电视连续剧", episodeTotal = 8),
            film.copy(sourceKey = "preview", type = "电影预告"),
            film.copy(sourceKey = "yearless", year = "", doubanId = null)
        )
        val groups = CmsApi.groupMovies(listOf(film) + unrelated)
        assertEquals(1 + unrelated.size, groups.size)
        assertEquals(listOf(film), MovieGroup(film, listOf(film) + unrelated).withMatchingSources().sources)
    }

    @Test
    fun laterConflictingIdentityCannotJoinThroughARecordWithMissingId() {
        val film = Movie(name = "远方", type = "剧情片", year = "2025", sourceKey = "src-a", vodId = "10",
            pic = "https://fixture.invalid/far-away.jpg", doubanId = 101)
        val ambiguous = film.copy(sourceKey = "src-unknown", doubanId = null, type = "动漫")
        val other = film.copy(sourceKey = "src-b", doubanId = 102)
        val groups = LinkedHashMap<String, MovieGroup>()

        CmsApi.mergeInto(groups, CmsApi.groupMovies(listOf(film, ambiguous)))
        assertEquals(2, groups.values.single().sourceCount)
        CmsApi.mergeInto(groups, CmsApi.groupMovies(listOf(other)))
        assertEquals(3, groups.size)
        assertEquals(3, groups.values.count { it.sourceCount == 1 })
        val revalidated = MovieGroup(film, listOf(film, ambiguous)).withMatchingSources(listOf(other))
        assertEquals(listOf(film), revalidated.sources)
        assertFalse(revalidated.acceptsDetail(ambiguous))
    }

    @Test
    fun distinctCoversNeedAnAdditionalLinkEvenWithSameTitleYearAndType() {
        val first = Movie(name = "远方", type = "剧情片", year = "2025", sourceKey = "first", vodId = "4",
            pic = "https://fixture.invalid/far-first.jpg")
        val second = first.copy(sourceKey = "second", pic = "https://fixture.invalid/far-second.jpg")
        val sharedTypeOnly = CmsApi.groupMovies(listOf(first, second))
        assertEquals(2, sharedTypeOnly.size)
    }

    @Test
    fun explicitReleaseYearAndEpisodeRemarksConnectTheSameSeriesOnly() {
        val first = Movie(name = "林间故事（２０１１年）", type = "中国动漫", year = "2011", sourceKey = "primary",
            vodId = "1", pic = "https://fixture.invalid/p1234567890.jpg", remarks = "第44集", episodeTotal = 1)
        val second = first.copy(name = "林间故事", type = "动漫", sourceKey = "alternate",
            vodId = "2", remarks = "更新至44集", episodeTotal = 44)
        val separate = listOf(
            second.copy(sourceKey = "remake", year = "2020"),
            second.copy(sourceKey = "sequel", name = "林间故事第2季"),
            second.copy(sourceKey = "film", type = "动画电影", episodeTotal = 1, remarks = "正片"),
            second.copy(sourceKey = "clip", type = "电影解说")
        )
        val groups = CmsApi.groupMovies(listOf(first, second) + separate)
        assertEquals(5, groups.size)
        assertEquals(setOf("primary", "alternate"), groups.single { it.sourceCount == 2 }.sources.map { it.sourceKey }.toSet())
        assertEquals(listOf(first, second), MovieGroup(first, listOf(first, second) + separate).withMatchingSources().sources)
    }
}
