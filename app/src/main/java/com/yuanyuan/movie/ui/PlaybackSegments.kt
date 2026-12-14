package com.yuanyuan.movie.ui

internal object PlaybackSegments {
    // 片头片尾不能占满短视频；至少保留十秒正片。
    fun canSkip(durationMs: Long, introSeconds: Int, outroSeconds: Int): Boolean =
        durationMs > (introSeconds.coerceIn(0, 600) + outroSeconds.coerceIn(0, 600)) * 1000L + 10_000L
}
