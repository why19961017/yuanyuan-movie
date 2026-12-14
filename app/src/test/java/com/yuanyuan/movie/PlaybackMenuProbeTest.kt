package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.CmsMediaProbe.MenuEvidence
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.ui.MenuProbeReport
import com.yuanyuan.movie.ui.MenuProbeStage
import com.yuanyuan.movie.ui.PlaybackMenuProbe
import com.yuanyuan.movie.ui.PlaybackTarget
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.MediaType.Companion.toMediaType
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PlaybackMenuProbeTest {
    @After fun cleanup() { CmsApi.testClient = null }

    private fun target(vararg files: String): PlaybackTarget = PlaybackTarget(
        MovieDetail(
            Movie(name = "Fixture", sourceKey = "current", vodId = "one"),
            files.mapIndexed { i, file ->
                PlayLine("line-$i", listOf(Episode("第1集", "https://probe.invalid/$file.mp4")))
            }
        ), 0, 0
    )

    @Test
    fun menuHttpEvidenceKeepsHtmlForbiddenAndServerFailuresUnconfirmed() = runBlocking {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val name = request.url.pathSegments.last().substringBefore('.')
            val code = when (name) { "gone" -> 410; "missing" -> 404; "denied" -> 403; "down" -> 503; else -> 200 }
            val payload = when (name) {
                "media" -> "xxxxftypisom"
                "playlist" -> "#EXTM3U\n#EXTINF:5,\n0.ts"
                else -> "<html>not media</html>"
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("fixture").body(payload.toResponseBody("application/octet-stream".toMediaType())).build()
        }.build()
        assertEquals(MenuEvidence(MenuEvidence.Kind.MEDIA), CmsApi.probeMenuOutcome("https://probe.invalid/media.mp4"))
        assertEquals(MenuEvidence(MenuEvidence.Kind.MEDIA, hls = true), CmsApi.probeMenuOutcome("https://probe.invalid/playlist.m3u8"))
        for ((file, code) in mapOf("gone" to 410, "missing" to 404, "denied" to 403, "down" to 503)) {
            assertEquals(MenuEvidence(MenuEvidence.Kind.HTTP_ERROR, code), CmsApi.probeMenuOutcome("https://probe.invalid/$file.mp4"))
        }
        assertEquals(MenuEvidence(MenuEvidence.Kind.NOT_MEDIA), CmsApi.probeMenuOutcome("https://probe.invalid/html.mp4"))
    }

    @Test
    fun publishesFastLinesBeforeSlowSourceAndCapsParallelWork() = runBlocking {
        val reports = mutableMapOf<String, MenuProbeReport>()
        val visited = mutableListOf<String>()
        val fastLine = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        var maxRunning = 0
        var running = 0
        var tick = 0L
        val extra = Movie(name = "Fixture", sourceKey = "other", vodId = "one")
        val scan = launch {
            PlaybackMenuProbe.scan(
                target("active", "fast", "fast", "gone", "denied", "extra"), listOf(extra),
                shouldPause = { false },
                onTargets = {},
                onSource = { _, _ -> },
                onLine = { url, report ->
                    reports[url] = report
                    if (url.endsWith("/fast.mp4") && report.stage == MenuProbeStage.RESPONDED) fastLine.complete(Unit)
                },
                load = {
                    running++
                    maxRunning = maxOf(maxRunning, running)
                    try { releaseDetail.await(); null } finally { running-- }
                },
                check = { url ->
                    running++
                    maxRunning = maxOf(maxRunning, running)
                    try {
                        visited += url
                        delay(25)
                        when {
                            url.endsWith("/gone.mp4") -> MenuEvidence(MenuEvidence.Kind.HTTP_ERROR, 410)
                            url.endsWith("/denied.mp4") -> MenuEvidence(MenuEvidence.Kind.HTTP_ERROR, 403)
                            else -> MenuEvidence(MenuEvidence.Kind.MEDIA)
                        }
                    } finally { running-- }
                },
                size = { null }, clock = { ++tick }
            )
        }
        withTimeout(3_000) { fastLine.await() }
        assertFalse(releaseDetail.isCompleted)
        releaseDetail.complete(Unit)
        scan.join()
        assertEquals(PlaybackMenuProbe.PARALLELISM, maxRunning)
        assertEquals(1, visited.count { it.endsWith("/fast.mp4") })
        assertEquals(MenuProbeStage.GONE, reports["https://probe.invalid/gone.mp4"]?.stage)
        assertEquals(MenuProbeStage.HTTP_ERROR, reports["https://probe.invalid/denied.mp4"]?.stage)
        assertEquals(403, reports["https://probe.invalid/denied.mp4"]?.httpCode)
        assertTrue(reports.values.none { it.stage in listOf(MenuProbeStage.QUEUED, MenuProbeStage.CHECKING) })
    }

    @Test
    fun rangeOnly404IsNotProofOfAnExpiredMediaLink() = runBlocking {
        val hits = java.util.concurrent.CopyOnWriteArrayList<String>()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val code = req.url.pathSegments.last().substringBefore('.').toInt()
            val hasRange = req.header("Range") != null
            hits += if (hasRange) "range:$code" else "plain:$code"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(if (hasRange) code else 200).message("fixture")
                .body("xxxxftypisom".toResponseBody()).build()
        }.build()
        for (code in listOf(403, 404, 405, 410, 416, 501)) {
            val response = CmsApi.probeMenuOutcome("https://probe.invalid/$code.mp4")
            assertEquals(MenuEvidence.Kind.MEDIA, response.kind)
            assertEquals(listOf("range:$code", "plain:$code"), hits.takeLast(2))
        }
        assertEquals(12, hits.size)
    }

    @Test
    fun menuSniffsThePlaylistNotItsExtensionAndDoesNotTrustHttp200() = runBlocking {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val file = req.url.pathSegments.last()
            val payload = when (file) {
                "fake.m3u8" -> "<html>#EXTM3U\n#EXTINF:5,\n0.ts</html>"
                "blank.mp4" -> ""
                "bad.mp4" -> "This is a web error message."
                "not.mp4" -> "{\"message\":\"#EXTM3U\"}"
                else -> "\uFEFF#EXTM3U\r\n#EXTINF:5,\r\n0.ts"
            }
            val mime = if (file == "bad.mp4") "video/mp4" else "application/octet-stream"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                .code(200).message("fixture").body(payload.toResponseBody(mime.toMediaType())).build()
        }.build()
        for (file in listOf("fake.m3u8", "blank.mp4", "bad.mp4", "not.mp4")) {
            assertEquals(MenuEvidence.Kind.NOT_MEDIA, CmsApi.probeMenuOutcome("https://probe.invalid/$file").kind)
        }
        for (file in listOf("disguised.mp4", "plain.m3u", "real.m3u8")) {
            assertEquals(MenuEvidence(MenuEvidence.Kind.MEDIA, hls = true), CmsApi.probeMenuOutcome("https://probe.invalid/$file"))
        }
    }

    @Test
    fun deadlineSeparatesUnstartedCellsFromRealTimeoutsAndPlaybackDeferral() = runBlocking {
        val stages = mutableMapOf<String, MenuProbeStage>()
        val detail = Movie(name = "Fixture", sourceKey = "other", vodId = "one")
        var sourceStage: MenuProbeStage? = null
        suspend fun attempt(starving: Boolean) {
            stages.clear()
            PlaybackMenuProbe.scan(
                target("active", "a", "b", "c", "d"), listOf(detail), shouldPause = { starving },
                onTargets = {}, onSource = { _, stage -> sourceStage = stage },
                onLine = { url, report -> stages[url] = report.stage },
                load = { error("No extra capacity") },
                check = { delay(2_000); error("Should expire") }, totalMs = 250
            )
        }
        attempt(false)
        assertEquals(3, stages.values.count { it == MenuProbeStage.TIMEOUT })
        assertEquals(1, stages.values.count { it == MenuProbeStage.NOT_STARTED })
        assertEquals(MenuProbeStage.NOT_STARTED, sourceStage)
        attempt(true)
        assertEquals(3, stages.values.count { it == MenuProbeStage.PLAYBACK_FIRST })
        assertEquals(1, stages.values.count { it == MenuProbeStage.NOT_STARTED })
        assertEquals(MenuProbeStage.NOT_STARTED, sourceStage)
    }

    @Test
    fun detailTimeoutAndMissingDetailCannotBeReportedAsDeadMedia() = runBlocking {
        val states = mutableMapOf<String, MenuProbeStage>()
        val sources = listOf("slow", "missing", "nomatch").map { Movie(name = "Fixture", sourceKey = it, vodId = "one") }
        PlaybackMenuProbe.scan(
            target("active"), sources, shouldPause = { false }, onTargets = {},
            onSource = { uid, stage -> states[uid] = stage }, onLine = { _, _ -> error("No matching URL loaded") },
            load = { when (it.sourceKey) {
                "slow" -> { delay(1_000); null }
                "missing" -> null
                else -> MovieDetail(it, emptyList())
            } }, requestMs = 120
        )
        assertEquals(MenuProbeStage.TIMEOUT, states[sources[0].uid])
        assertEquals(MenuProbeStage.UNCONFIRMED, states[sources[1].uid])
        assertEquals(MenuProbeStage.NO_EPISODE, states[sources[2].uid])
    }

    @Test
    fun theFirstResolvedSourceChecksMediaBeforeTheRestOfTheSlowDetailQueue() = runBlocking {
        val seen = mutableListOf<String>()
        val sources = (0 until 10).map { Movie(name = "Fixture", sourceKey = "source$it", vodId = "one") }
        var final: MenuProbeStage? = null
        PlaybackMenuProbe.scan(
            target("active"), sources, shouldPause = { false }, onTargets = {},
            onSource = { _, _ -> }, onLine = { _, report -> final = report.stage },
            load = { movie ->
                seen += movie.sourceKey
                if (movie == sources.first()) {
                    delay(30)
                    MovieDetail(movie, target("fast").detail.lines)
                } else { delay(2_000); null }
            },
            check = { seen += "sample"; MenuEvidence(MenuEvidence.Kind.MEDIA) },
            totalMs = 350
        )
        assertEquals(MenuProbeStage.RESPONDED, final)
        assertEquals("sample", seen[3])
    }

    @Test
    fun aWaitingLineResumesWhenThePrimaryBufferRecovers() = runBlocking {
        val trace = mutableListOf<MenuProbeStage>()
        var blocked = true
        PlaybackMenuProbe.scan(
            target("active", "other"), emptyList(), shouldPause = { blocked },
            onTargets = {}, onSource = { _, _ -> },
            onLine = { _, report ->
                trace += report.stage
                if (report.stage == MenuProbeStage.WAITING_PLAYER) blocked = false
            },
            check = { MenuEvidence(MenuEvidence.Kind.MEDIA) }, totalMs = 1_500
        )
        assertEquals(listOf(MenuProbeStage.QUEUED, MenuProbeStage.WAITING_PLAYER,
            MenuProbeStage.CHECKING, MenuProbeStage.RESPONDED), trace)
    }

    @Test
    fun cancellingAWaitingScanClearsPendingStatus() = runBlocking {
        val reports = mutableMapOf<String, MenuProbeStage>()
        val queued = CompletableDeferred<Unit>()
        val worker = launch {
            PlaybackMenuProbe.scan(
                target("active", "other"), emptyList(), shouldPause = { true },
                onTargets = {}, onSource = { _, _ -> },
                onLine = { url, report -> reports[url] = report.stage; queued.complete(Unit) },
                check = { error("Must never probe while paused") }
            )
        }
        withTimeout(3_000) { queued.await() }
        worker.cancel()
        worker.join()
        assertEquals(MenuProbeStage.UNCONFIRMED, reports["https://probe.invalid/other.mp4"])
    }
}

