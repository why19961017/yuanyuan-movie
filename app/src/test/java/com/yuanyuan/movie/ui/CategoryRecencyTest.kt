package com.yuanyuan.movie.ui

import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class CategoryRecencyTest {
    @Test fun distinguishesRecentSourceChangesFromReleaseYear() {
        val now = 1_800_000_000_000L
        val boundary = now - 7 * 86_400_000L
        val updated = MovieGroup(Movie(time = now + 500, year = "1991"), listOf(Movie(time = boundary)))
        val pool = listOf(updated, MovieGroup(Movie(time = boundary - 1)),
            MovieGroup(Movie(time = now + 1)), MovieGroup(Movie(year = "2026")))
        assertEquals(listOf(updated), recentSelection(pool, true, now))
        assertSame(pool, recentSelection(pool, false, now))
    }
}
