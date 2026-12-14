package com.yuanyuan.movie.ui

import com.yuanyuan.movie.data.MovieGroup

internal fun recentSelection(
    pool: Collection<MovieGroup>, enabled: Boolean, now: Long = System.currentTimeMillis()
): Collection<MovieGroup> {
    if (!enabled) return pool
    val window = (now - 7L * 86_400_000L)..now
    return pool.filter { it.latestTimeBefore(now) in window }
}
