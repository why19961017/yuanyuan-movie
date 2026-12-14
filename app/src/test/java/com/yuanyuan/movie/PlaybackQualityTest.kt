package com.yuanyuan.movie

import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.ui.FluencyTier
import com.yuanyuan.movie.ui.PlaybackQuality
import com.yuanyuan.movie.ui.PlaybackQualityProbe
import com.yuanyuan.movie.ui.PlaybackStutterTracker
import com.yuanyuan.movie.ui.PlaybackTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackQualityTest {
    private fun episode(title: String, file: String) = Episode(title, "https://fixture.invalid/$file")

    @Test fun onlyHigherResolutionWithCompatibleDurationCanReplaceTheCurrentSource() {
        val current = PlaybackQuality(1280, 720, 7_200_000)
        val fullHd = PlaybackQuality(1920, 1080, 7_192_000)
        assertTrue(fullHd.improves(current, 1_000_000))
        assertTrue(PlaybackQuality(3840, 2160, 7_200_000).improves(fullHd, 1_000_000))
        assertFalse(current.improves(current, 1_000_000))
        assertFalse(current.improves(fullHd, 1_000_000))
        assertFalse(fullHd.copy(durationMs = 100_000).improves(current, 1_000))
        assertFalse(fullHd.improves(current, 7_190_000))
        assertFalse(fullHd.copy(durationMs = 0).improves(current, 1_000_000))
    }

    @Test fun resolutionLabelsAreShortAndHandleVerticalVideos() {
        assertEquals("720p", PlaybackQuality(1280, 720, 0).resolution)
        assertEquals("1080p", PlaybackQuality(1080, 1920, 0).resolution)
        assertEquals("2160p", PlaybackQuality(3840, 2160, 0).resolution)
        assertEquals("800p", PlaybackQuality(1920, 800, 0).resolution)
    }

    @Test fun singleFilmCanBeComparedAcrossDifferentEditionLabels() {
        val movie = Movie(name = "样片", type = "剧情片")
        val original = MovieDetail(movie, listOf(PlayLine("当前", listOf(episode("播放", "current.m3u8")))))
        val alternate = MovieDetail(movie, listOf(PlayLine("备用", listOf(episode("国语无水印", "other.m3u8")))))
        val from = PlaybackTarget(original, 0, 0)
        assertEquals(PlaybackTarget(alternate, 0, 0), PlaybackQualityProbe.targetForLine(from, alternate, 0, strict = false))
        assertEquals(listOf(PlaybackTarget(alternate, 0, 0)), PlaybackQualityProbe.candidates(from, listOf(alternate)))
    }

    @Test fun sourceScanRequiresTheSameEpisodeAndSkipsDuplicateAndPreviewAddresses() {
        val movie = Movie(name = "离线测试剧", type = "电视剧")
        val first = episode("第1集", "current-a.m3u8")
        val second = episode("第02集", "current-b.m3u8")
        val original = MovieDetail(movie, listOf(PlayLine("当前", listOf(first, second))))
        val better = episode("第2集", "better-b.mp4")
        val detail = MovieDetail(movie.copy(sourceKey = "new"), listOf(
            PlayLine("集序不同", listOf(better, episode("第01集", "better-a.mp4"))),
            PlayLine("缺集", listOf(first)),
            PlayLine("集数不明", listOf(episode("播放", "unknown.mp4"))),
            PlayLine("同一地址", listOf(second)),
            PlayLine("重复地址", listOf(better)),
            PlayLine("集号重复", listOf(better, episode("第02集", "ambiguous.mp4")))
        ))
        val matches = PlaybackQualityProbe.candidates(PlaybackTarget(original, 0, 1), listOf(original, detail))
        assertEquals(listOf(PlaybackTarget(detail, 0, 0)), matches)
    }

    @Test fun fullFilmLabelsCanDifferButClipsAndOtherPartsCannotReplaceTheFilm() {
        val movie = Movie(name = "离线测试电影", type = "剧情片")
        val original = MovieDetail(movie, listOf(PlayLine("当前", listOf(episode("正片", "current.m3u8")))))
        val detail = MovieDetail(movie.copy(sourceKey = "new"), listOf(
            PlayLine("正片", listOf(episode("HD中字", "better.mp4"))),
            PlayLine("预告", listOf(episode("预告", "preview.mp4"))),
            PlayLine("分段", listOf(episode("第2集", "part2.mp4")))
        ))
        assertEquals(listOf(PlaybackTarget(detail, 0, 0)),
            PlaybackQualityProbe.candidates(PlaybackTarget(original, 0, 0), listOf(detail)))
    }

    @Test fun tieredRankingOrdersByFluencyTierThenResolutionThenLatency() {
        val fast1080Fastest = PlaybackQuality(1920, 1080, 3_600_000, latencyMs = 180, throughputBps = 2_000_000)
        val fast1080Slower = PlaybackQuality(1920, 1080, 3_600_000, latencyMs = 340, throughputBps = 1_500_000)
        val fast720 = PlaybackQuality(1280, 720, 3_600_000, latencyMs = 140, throughputBps = 2_500_000)
        val normal1080 = PlaybackQuality(1920, 1080, 3_600_000, latencyMs = 1_100, throughputBps = 900_000)
        val slow1080Latency = PlaybackQuality(1920, 1080, 3_600_000, latencyMs = 2_200, throughputBps = 1_000_000)
        val slow1080Throttled = PlaybackQuality(1920, 1080, 3_600_000, latencyMs = 200, throughputBps = 180_000)

        assertEquals(FluencyTier.FAST, fast1080Fastest.fluencyTier)
        assertEquals(FluencyTier.FAST, fast720.fluencyTier)
        assertEquals(FluencyTier.NORMAL, normal1080.fluencyTier)
        assertEquals(FluencyTier.SLOW, slow1080Latency.fluencyTier)
        assertEquals(FluencyTier.SLOW, slow1080Throttled.fluencyTier)

        val sorted = listOf(slow1080Latency, normal1080, fast720, slow1080Throttled, fast1080Slower, fast1080Fastest)
            .sortedWith(PlaybackQuality.rankComparator)
        assertEquals(
            listOf(fast1080Fastest, fast1080Slower, fast720, normal1080, slow1080Throttled, slow1080Latency),
            sorted
        )
    }

    @Test fun slowOrThrottledHigherResolutionIsRejectedForAutoUpgradeAndFormattedCleanly() {
        val current = PlaybackQuality(1280, 720, 7_200_000, latencyMs = 240, throughputBps = 1_200_000)
        val smooth1080 = PlaybackQuality(1920, 1080, 7_200_000, latencyMs = 320, throughputBps = 1_800_000)
        val slowLatency1080 = PlaybackQuality(1920, 1080, 7_200_000, latencyMs = 2_100, throughputBps = 1_200_000)
        val throttled1080 = PlaybackQuality(1920, 1080, 7_200_000, latencyMs = 220, throughputBps = 150_000)

        assertTrue(smooth1080.improves(current, 1_000_000))
        assertFalse(slowLatency1080.improves(current, 1_000_000))
        assertFalse(throttled1080.improves(current, 1_000_000))

        assertEquals("1080p", PlaybackQuality(1920, 1080, 0).formatMenuTag())
        assertEquals("1080p · 320ms", smooth1080.formatMenuTag())
        assertEquals("1080p · 2.1s · 较慢", slowLatency1080.formatMenuTag())
        assertEquals("1080p · 220ms · 较慢", throttled1080.formatMenuTag())
    }

    @Test fun stutterTrackerDetectsFrequentStallsWhileIgnoringInitialAndSeekBuffering() {
        val tracker = PlaybackStutterTracker()
        // 首播加载（尚未播放过）不计为二次卡顿
        tracker.onBufferingStart(1_000L)
        assertFalse(tracker.onBufferingTick(8_000L))
        assertFalse(tracker.onPlaying(9_000L))

        // 手动拖动后 4 秒内的正常缓冲不计为卡顿
        tracker.onUserSeek(10_000L)
        tracker.onBufferingStart(10_500L)
        assertFalse(tracker.onPlaying(13_500L))

        // 45s 窗口内出现 3 次非拖动卡顿（每次 >= 1.2s）立即触发换源
        tracker.onBufferingStart(20_000L)
        assertFalse(tracker.onPlaying(22_500L)) // 1st stall (2.5s)
        tracker.onBufferingStart(28_000L)
        assertFalse(tracker.onPlaying(30_000L)) // 2nd stall (2.0s)
        tracker.onBufferingStart(35_000L)
        assertTrue(tracker.onBufferingTick(36_500L)) // 3rd ongoing stall >= 1.2s -> trigger!

        // 累计缓冲 >= 12s 同样触发（即便只有 2 次）
        tracker.reset()
        assertFalse(tracker.onPlaying(1_000L))
        tracker.onBufferingStart(5_000L)
        assertFalse(tracker.onPlaying(11_500L)) // 6.5s
        tracker.onBufferingStart(15_000L)
        assertTrue(tracker.onBufferingTick(21_000L)) // +6.0s = 12.5s >= 12s -> trigger!

        // 超过 45s 的旧卡顿自动过期，不误判长片偶发卡顿
        tracker.reset()
        assertFalse(tracker.onPlaying(1_000L))
        tracker.onBufferingStart(5_000L)
        assertFalse(tracker.onPlaying(7_000L))
        tracker.onBufferingStart(10_000L)
        assertFalse(tracker.onPlaying(12_000L))
        tracker.onBufferingStart(70_000L) // > 45s after 12_000L
        assertFalse(tracker.onPlaying(72_000L))
    }
}
