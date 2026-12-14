package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.os.Looper
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.PlaybackFallback
import com.yuanyuan.movie.ui.PlaybackTarget
import com.yuanyuan.movie.ui.PlayerActivity
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class PlaybackFallbackTest {

    @After fun cleanUp() {
        CmsApi.testClient = null
    }

    @Test
    fun sourceSwitchMatchesEpisodeNumberInsteadOfListPosition() {
        val reordered = listOf(Episode("第03集"), Episode("第01集"), Episode("第02集"))
        assertEquals(0, PlaybackFallback.episodeIndex(reordered, "第3集", 2))
        assertEquals(2, PlaybackFallback.episodeIndex(reordered, "02", 1))
    }

    @Test
    fun sourceWithoutCurrentEpisodeIsSkipped() {
        assertNull(PlaybackFallback.episodeIndex(listOf(Episode("第1集")), "第8集", 7))
        assertNull(PlaybackFallback.episodeIndex(listOf(Episode("第1集"), Episode("第3集")), "第2集", 1))
        assertEquals(0, PlaybackFallback.episodeIndex(listOf(Episode("HD")), "正片", 0))
    }

    @Test
    fun nextLineSkipsTriedAndEmptyLines() {
        val lines = listOf(
            PlayLine("线路1", listOf(Episode("正片", "http://a/1.m3u8"))),
            PlayLine("空线路", emptyList()),
            PlayLine("线路3", listOf(Episode("正片", "http://a/3.m3u8"))),
            PlayLine("线路4", listOf(Episode("正片", "http://a/4.m3u8")))
        )
        assertEquals(2, PlaybackFallback.nextLine(lines, setOf(0)))
        assertEquals(3, PlaybackFallback.nextLine(lines, setOf(0, 2)))
        assertNull(PlaybackFallback.nextLine(lines, setOf(0, 1, 2, 3)))
    }

    @Test
    fun sourceCandidatesSkipCurrentTriedAndDuplicate() {
        val sources = listOf(
            Movie(name = "片", sourceKey = "a", sourceName = "A"),
            Movie(name = "片", sourceKey = "b", sourceName = "B"),
            Movie(name = "片", sourceKey = "b", sourceName = "B2"),
            Movie(name = "片", sourceKey = "c", sourceName = "C"),
            Movie(name = "片", sourceKey = "", sourceName = "空")
        )
        val candidates = PlaybackFallback.sourcesToTry(sources, "a", setOf("a", "c"))
        assertEquals(listOf("b"), candidates.map { it.sourceKey })
        assertNull(PlaybackFallback.sourcesToTry(sources, "a", setOf("a", "b", "c")).firstOrNull())
    }

    @Test
    fun movieMultiEditionLinesMatchAcrossSourcesAndPreferLanguage() {
        val film = Movie(name = "沙丘2", type = "科幻片", year = "2024")
        val twoEditions = PlayLine(
            "主线",
            listOf(
                Episode("HD中字", "https://a.invalid/sub.m3u8"),
                Episode("HD国语", "https://a.invalid/cn.m3u8")
            )
        )
        val singleHd = PlayLine("备用", listOf(Episode("HD", "https://b.invalid/hd.m3u8")))
        assertEquals(0, PlaybackFallback.matchingEpisode(film, twoEditions, twoEditions.episodes[0], singleHd))

        val multiBackup = PlayLine(
            "备用2",
            listOf(
                Episode("TC抢先版", "https://c.invalid/tc.m3u8"),
                Episode("预告片", "https://c.invalid/trailer.m3u8"),
                Episode("HD中字", "https://c.invalid/sub.m3u8"),
                Episode("HD国语", "https://c.invalid/cn.m3u8")
            )
        )
        assertEquals(3, PlaybackFallback.matchingEpisode(film, twoEditions, twoEditions.episodes[1], multiBackup))
        assertEquals(2, PlaybackFallback.matchingEpisode(film, singleHd, singleHd.episodes[0], multiBackup))

        // 仅含预告片或分集剧集缺集时仍必须跳过
        val trailerOnly = PlayLine("预告", listOf(Episode("预告片", "https://d.invalid/t.m3u8")))
        assertNull(PlaybackFallback.matchingEpisode(film, singleHd, singleHd.episodes[0], trailerOnly))

        val doc = Movie(name = "地球脉动电影版", type = "纪录片", year = "2024")
        assertEquals(0, PlaybackFallback.matchingEpisode(doc, singleHd, singleHd.episodes[0], PlayLine("备", listOf(Episode("超清", "https://e.invalid/1.m3u8")))))

        val series = Movie(name = "测试剧", type = "国产剧", year = "2025")
        val epLine = PlayLine("主", listOf(Episode("第1集", "https://s.invalid/1.m3u8"), Episode("第2集", "https://s.invalid/2.m3u8")))
        val shortLine = PlayLine("备", listOf(Episode("第1集", "https://s2.invalid/1.m3u8")))
        assertNull(PlaybackFallback.matchingEpisode(series, epLine, epLine.episodes[1], shortLine))
    }

    @Test
    fun probePlayableRetriesWithoutRangeOn403AndAcceptsBomM3u8() = runBlocking {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.endsWith("/video.mp4") && req.header("Range") != null ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(403).message("No Range").body("".toResponseBody()).build()
                url.endsWith("/video.mp4") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body("ftypmp42".toResponseBody()).build()
                url.endsWith("/bom.m3u8") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body("\uFEFF#EXTM3U\n#EXTINF:5,\n0.ts".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(404).message("Not Found").body("".toResponseBody()).build()
            }
        }.build()

        assertTrue(CmsApi.probePlayable("https://cdn.invalid/video.mp4"))
        assertTrue(CmsApi.probePlayable("https://cdn.invalid/bom.m3u8"))
        assertFalse(CmsApi.probePlayable("https://cdn.invalid/missing.m3u8"))
    }

    @Test
    fun playerFallbackSourceRecoversAcrossElevenSourcesEvenWhenProbeRejects() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        Db.init(context)

        val sources = (1..11).map { i ->
            Movie(
                name = "十一源测试电影",
                type = "动作片",
                year = "2026",
                vodId = i.toString(),
                sourceKey = "s$i",
                sourceName = "片源$i",
                sourceApi = "https://s$i.invalid/api"
            )
        }
        val currentDetail = MovieDetail(
            movie = sources.first(),
            lines = listOf(
                PlayLine(
                    "主线",
                    listOf(
                        Episode("HD中字", "https://s1.invalid/broken_sub.m3u8"),
                        Episode("HD国语", "https://s1.invalid/broken_cn.m3u8")
                    )
                )
            )
        )
        val group = MovieGroup(sources.first(), sources)

        // s2..s7 无详情；s8 有详情且片名标签为 HD，但其 CDN 拒绝 probePlayable(403)；s9..s11 无详情。
        // 修复后自动换源应跨过前 6 个失败批，最终将已加载的 s8 交给 ExoPlayer 播放而非报无片源。
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val host = req.url.host
            when {
                host == "s8.invalid" && req.url.encodedPath == "/api" -> {
                    val json = """{"list":[{"vod_id":"8","vod_name":"十一源测试电影","type_name":"动作片","vod_year":"2026","vod_play_from":"m3u8","vod_play_url":"HD${'$'}https://s8.invalid/play.m3u8"}]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(json.toResponseBody()).build()
                }
                host == "s8.invalid" && req.url.encodedPath == "/play.m3u8" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(403).message("Probe Rejected").body("".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("Empty").body("""{"list":[]}""".toResponseBody()).build()
            }
        }.build()

        val controller = Robolectric.buildActivity(
            PlayerActivity::class.java,
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_DETAIL, Json.gson.toJson(currentDetail))
                .putExtra(PlayerActivity.EXTRA_GROUP, Json.gson.toJson(group))
        ).create()
        try {
            val activity = controller.get()
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            call("bindViews")
            field("detail").set(activity, currentDetail)
            field("group").set(activity, group)
            var lastPlayedUri = ""
            val fakePlayer = Proxy.newProxyInstance(
                ExoPlayer::class.java.classLoader,
                arrayOf(ExoPlayer::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "getCurrentPosition" -> 12_000L
                    "getDuration" -> 6_000_000L
                    "getPlaybackState" -> Player.STATE_READY
                    "getPlayWhenReady", "isPlaying" -> true
                    "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                    "setMediaItem" -> {
                        val item = args!![0] as androidx.media3.common.MediaItem
                        lastPlayedUri = item.localConfiguration?.uri?.toString().orEmpty()
                        null
                    }
                    else -> when (method.returnType) {
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        Float::class.javaPrimitiveType -> 0f
                        else -> null
                    }
                }
            } as ExoPlayer
            field("player").set(activity, fakePlayer)
            call("setupGestures")
            call("setupPlayerControls")
            call("playEpisode", 0, false, 0L, true)

            call("fallbackLine")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (lastPlayedUri == "https://s8.invalid/play.m3u8") break
                Thread.sleep(15L)
            }
            shadowOf(Looper.getMainLooper()).idle()
            val switched = field("detail").get(activity) as MovieDetail
            assertEquals("应自动跨越前 6 源并切到 s8", "s8", switched.movie.sourceKey)
            assertEquals("https://s8.invalid/play.m3u8", lastPlayedUri)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun permanentHttpFailureCodesFailFast() {
        assertTrue(PlaybackFallback.isPermanentHttpFailure(403))
        assertTrue(PlaybackFallback.isPermanentHttpFailure(404))
        assertTrue(PlaybackFallback.isPermanentHttpFailure(410))
        assertTrue(PlaybackFallback.isPermanentHttpFailure(451))
        assertFalse(PlaybackFallback.isPermanentHttpFailure(200))
        assertFalse(PlaybackFallback.isPermanentHttpFailure(500))
        assertFalse(PlaybackFallback.isPermanentHttpFailure(503))
        assertFalse(PlaybackFallback.isPermanentHttpFailure(-1))
    }

    @Test
    fun friendlyLineNameHidesRawCmsProtocolCodes() {
        assertEquals("非凡资源", PlaybackFallback.friendlyLineName("非凡资源", "ffm3u8", 0, 1))
        assertEquals("量子资源 · 线路 2", PlaybackFallback.friendlyLineName("量子资源", "lzm3u8", 1, 2))
        assertEquals("非凡资源", PlaybackFallback.friendlyLineName("非凡资源", "dyttm3u8", 0, 1))
        assertEquals("蓝光专线", PlaybackFallback.friendlyLineName("红牛资源", "蓝光专线", 0, 1))
        assertEquals("默认线路", PlaybackFallback.friendlyLineName("", "bfzym3u8", 0, 1))
        assertEquals("线路 2", PlaybackFallback.friendlyLineName("", "bfzym3u8", 1, 2))
    }

    @Test
    fun probePlayableOutcomeDistinguishesPlayableDeadAndRejected() = runBlocking {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            when {
                url.endsWith("/ok.m3u8") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body("#EXTM3U\n#EXTINF:5,\n0.ts".toResponseBody()).build()
                url.endsWith("/gone.m3u8") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(410).message("Gone").body("".toResponseBody()).build()
                url.endsWith("/html.m3u8") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body("<html>404 not found</html>".toResponseBody()).build()
                url.endsWith("/html.mp4") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").header("Content-Type", "text/html; charset=utf-8")
                        .body("<html>blocked</html>".toResponseBody()).build()
                url.endsWith("/cdn403.m3u8") ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(403).message("Forbidden").body("".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(404).message("Not Found").body("".toResponseBody()).build()
            }
        }.build()

        assertEquals(CmsApi.ProbeOutcome.PLAYABLE, CmsApi.probePlayableOutcome("https://cdn.invalid/ok.m3u8"))
        assertEquals(CmsApi.ProbeOutcome.DEFINITELY_DEAD, CmsApi.probePlayableOutcome("https://cdn.invalid/missing.m3u8"))
        assertEquals(CmsApi.ProbeOutcome.DEFINITELY_DEAD, CmsApi.probePlayableOutcome("https://cdn.invalid/gone.m3u8"))
        assertEquals(CmsApi.ProbeOutcome.DEFINITELY_DEAD, CmsApi.probePlayableOutcome("https://cdn.invalid/html.m3u8"))
        assertEquals(CmsApi.ProbeOutcome.DEFINITELY_DEAD, CmsApi.probePlayableOutcome("https://cdn.invalid/html.mp4"))
        assertEquals(CmsApi.ProbeOutcome.REJECTED_OR_TIMEOUT, CmsApi.probePlayableOutcome("https://cdn.invalid/cdn403.m3u8"))
    }

    private fun buildFakePlayerActivity(
        currentDetail: MovieDetail,
        group: MovieGroup,
        onPlayUri: (String) -> Unit
    ): Pair<org.robolectric.android.controller.ActivityController<PlayerActivity>, PlayerActivity> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        Db.init(context)
        val controller = Robolectric.buildActivity(
            PlayerActivity::class.java,
            Intent(context, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_DETAIL, Json.gson.toJson(currentDetail))
                .putExtra(PlayerActivity.EXTRA_GROUP, Json.gson.toJson(group))
        ).create()
        val activity = controller.get()
        fun field(name: String) = PlayerTestReflect.field(activity, name)
        fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

        (field("player").get(activity) as? ExoPlayer)?.release()
        (field("sourcePreloadJob").get(activity) as? kotlinx.coroutines.Job)?.cancel()
        shadowOf(Looper.getMainLooper()).idle()

        call("bindViews")
        field("detail").set(activity, currentDetail)
        field("group").set(activity, group)
        val fakePlayer = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> 45_000L
                "getDuration" -> 5_400_000L
                "getPlaybackState" -> Player.STATE_READY
                "getPlayWhenReady", "isPlaying" -> true
                "getPlaybackParameters" -> PlaybackParameters.DEFAULT
                "setMediaItem" -> {
                    val item = args!![0] as androidx.media3.common.MediaItem
                    onPlayUri(item.localConfiguration?.uri?.toString().orEmpty())
                    null
                }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        field("player").set(activity, fakePlayer)
        @Suppress("UNCHECKED_CAST")
        (field("sessionFailedSources").get(activity) as MutableMap<String, Long>).clear()
        call("resetRecovery")
        call("setupGestures")
        call("setupPlayerControls")
        call("playEpisode", 0, false, 0L, true)
        return controller to activity
    }

    @Test
    fun stutterOnOnlyPlayableSourceNeverSwitchesToDeadSourcesOrBlacklistsCurrent() {
        val s360 = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "1", sourceKey = "360zy", sourceName = "360资源", sourceApi = "https://s360.invalid/api")
        val others = (2..6).map { i ->
            Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "$i", sourceKey = "dead$i", sourceName = "死源$i", sourceApi = "https://dead$i.invalid/api")
        }
        val currentDetail = MovieDetail(s360, listOf(PlayLine("360m3u8", listOf(Episode("HD", "https://s360.invalid/play.m3u8")))))
        val group = MovieGroup(s360, listOf(s360) + others)

        // 其余 5 个源分别返回 404、410、HTML 200、403、403（全部不可播）
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val host = req.url.host
            when {
                req.url.encodedPath == "/api" -> {
                    val id = host.removePrefix("dead").removeSuffix(".invalid")
                    val json = """{"list":[{"vod_id":"$id","vod_name":"不夜港","type_name":"动作片","vod_year":"2026","vod_play_from":"m3u8","vod_play_url":"HD${'$'}https://$host/play.m3u8"}]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1)
                        .code(200).message("OK").body(json.toResponseBody()).build()
                }
                host == "dead2.invalid" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found").body("".toResponseBody()).build()
                host == "dead3.invalid" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(410).message("Gone").body("".toResponseBody()).build()
                host == "dead4.invalid" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("<html>dead</html>".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden").body("".toResponseBody()).build()
            }
        }.build()

        val playedUris = mutableListOf<String>()
        val (controller, activity) = buildFakePlayerActivity(currentDetail, group) { playedUris.add(it) }
        try {
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            field("hasPlayedCurrentTarget").setBoolean(activity, true)
            field("lastPlayableTarget").set(activity, PlaybackTarget(currentDetail, 0, 0))
            playedUris.clear()

            call("handleFrequentStutter")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                val job = field("stutterProbeJob").get(activity) as? kotlinx.coroutines.Job
                if (job == null || job.isCompleted) break
                Thread.sleep(15L)
            }
            shadowOf(Looper.getMainLooper()).idle()

            val active = field("detail").get(activity) as MovieDetail
            assertEquals("所有备用源均不可播时必须留在 360 资源", "360zy", active.movie.sourceKey)
            assertTrue("不应切去任何死源: $playedUris", playedUris.isEmpty())
            assertFalse("不应进入播放失败状态", field("playbackFailed").getBoolean(activity))
            @Suppress("UNCHECKED_CAST")
            val failedSources = field("sessionFailedSources").get(activity) as Map<String, Long>
            assertFalse("不能把唯一可播的 360 资源拉黑", "360zy" in failedSources)
            assertTrue("明确 404 源应被标为冷却不可用", "dead2" in failedSources)
            assertTrue("应设置卡顿探测冷却期，避免反复骚扰探测", field("stutterProbeCooldownUntil").getLong(activity) > 0L)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun stutterSwitchesToVerifiedSourceAndRevertsWhenNewSourceFails() {
        val s360 = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "1", sourceKey = "360zy", sourceName = "360资源", sourceApi = "https://s360.invalid/api")
        val dead404 = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "2", sourceKey = "dead404", sourceName = "死源", sourceApi = "https://dead404.invalid/api")
        val goodAlt = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "3", sourceKey = "good3", sourceName = "可用快源", sourceApi = "https://good3.invalid/api")
        val currentDetail = MovieDetail(s360, listOf(PlayLine("360m3u8", listOf(Episode("HD", "https://s360.invalid/play.m3u8")))))
        val group = MovieGroup(s360, listOf(s360, dead404, goodAlt))

        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val host = req.url.host
            when {
                host == "dead404.invalid" && req.url.encodedPath == "/api" -> {
                    val json = """{"list":[{"vod_id":"2","vod_name":"不夜港","type_name":"动作片","vod_year":"2026","vod_play_from":"m3u8","vod_play_url":"HD${'$'}https://dead404.invalid/play.m3u8"}]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(json.toResponseBody()).build()
                }
                host == "dead404.invalid" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found").body("".toResponseBody()).build()
                host == "good3.invalid" && req.url.encodedPath == "/api" -> {
                    val json = """{"list":[{"vod_id":"3","vod_name":"不夜港","type_name":"动作片","vod_year":"2026","vod_play_from":"m3u8","vod_play_url":"HD${'$'}https://good3.invalid/play.m3u8"}]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(json.toResponseBody()).build()
                }
                host == "good3.invalid" ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("#EXTM3U\n#EXTINF:5,\n0.ts".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found").body("".toResponseBody()).build()
            }
        }.build()

        val playedUris = mutableListOf<String>()
        val (controller, activity) = buildFakePlayerActivity(currentDetail, group) { playedUris.add(it) }
        try {
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            field("hasPlayedCurrentTarget").setBoolean(activity, true)
            playedUris.clear()

            call("handleFrequentStutter")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (playedUris.lastOrNull() == "https://good3.invalid/play.m3u8") break
                Thread.sleep(15L)
            }
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("good3", (field("detail").get(activity) as MovieDetail).movie.sourceKey)

            // 切过去的新源如果随后播放失败/缓冲超时，必须自动退回原 360 资源并拉黑故障新源
            val restored = call("restoreRollbackTarget", false, "缓冲超时") as Boolean
            assertTrue("应触发自动回退", restored)
            assertEquals("360zy", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
            assertEquals("https://s360.invalid/play.m3u8", playedUris.lastOrNull())
            @Suppress("UNCHECKED_CAST")
            val failedSources = field("sessionFailedSources").get(activity) as Map<String, Long>
            assertTrue("故障的新源应进入冷却黑名单", "good3" in failedSources)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun fallbackPrefersVerifiedSourceInLaterBatchOverEarlier403SourcesAndSkips404s() {
        val sources = (1..9).map { i ->
            Movie(name = "跨批优选电影", type = "动作片", year = "2026", vodId = "$i", sourceKey = "s$i", sourceName = "片源$i", sourceApi = "https://s$i.invalid/api")
        }
        val currentDetail = MovieDetail(sources.first(), listOf(PlayLine("主线", listOf(Episode("HD", "https://s1.invalid/broken.m3u8")))))
        val group = MovieGroup(sources.first(), sources)

        // s2..s4 返回 404，s5..s7 返回 403，s8（第 2 批）返回合法 200 #EXTM3U
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val host = req.url.host
            val id = host.removePrefix("s").removeSuffix(".invalid").toIntOrNull() ?: 0
            when {
                req.url.encodedPath == "/api" -> {
                    val json = """{"list":[{"vod_id":"$id","vod_name":"跨批优选电影","type_name":"动作片","vod_year":"2026","vod_play_from":"m3u8","vod_play_url":"HD${'$'}https://$host/play.m3u8"}]}"""
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body(json.toResponseBody()).build()
                }
                id in 2..4 ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found").body("".toResponseBody()).build()
                id in 5..7 ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden").body("".toResponseBody()).build()
                id == 8 ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK").body("#EXTM3U\n#EXTINF:5,\n0.ts".toResponseBody()).build()
                else ->
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found").body("".toResponseBody()).build()
            }
        }.build()

        val playedUris = mutableListOf<String>()
        val (controller, activity) = buildFakePlayerActivity(currentDetail, group) { playedUris.add(it) }
        try {
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            playedUris.clear()
            call("fallbackLine")

            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while (System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                if (playedUris.isNotEmpty()) break
                Thread.sleep(15L)
            }
            shadowOf(Looper.getMainLooper()).idle()

            assertEquals("应跳过前批 404/403，一步直达第 2 批明确可播的 s8", listOf("https://s8.invalid/play.m3u8"), playedUris)
            assertEquals("s8", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun allSourcesFailedRevertsToLastPlayableSourceOnceInsteadOfStrandingUser() {
        val s360 = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "1", sourceKey = "360zy", sourceName = "360资源", sourceApi = "https://s360.invalid/api")
        val badAlt = Movie(name = "不夜港", type = "动作片", year = "2026", vodId = "2", sourceKey = "bad2", sourceName = "坏源", sourceApi = "https://bad2.invalid/api")
        val s360Detail = MovieDetail(s360, listOf(PlayLine("360m3u8", listOf(Episode("HD", "https://s360.invalid/play.m3u8")))))
        val badDetail = MovieDetail(badAlt, listOf(PlayLine("badm3u8", listOf(Episode("HD", "https://bad2.invalid/play.m3u8")))))
        val group = MovieGroup(s360, listOf(s360, badAlt))

        val playedUris = mutableListOf<String>()
        val (controller, activity) = buildFakePlayerActivity(badDetail, group) { playedUris.add(it) }
        try {
            fun field(name: String) = PlayerTestReflect.field(activity, name)
            fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

            field("lastPlayableTarget").set(activity, PlaybackTarget(s360Detail, 0, 0))
            @Suppress("UNCHECKED_CAST")
            (field("sessionFailedSources").get(activity) as MutableMap<String, Long>)["360zy"] = 1234L
            playedUris.clear()

            call("allSourcesFailed")
            assertEquals("全源失败时应自动切回最近可播的 360 资源", "360zy", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
            assertEquals(listOf("https://s360.invalid/play.m3u8"), playedUris)
            assertFalse(field("playbackFailed").getBoolean(activity))
            assertTrue(field("restoredPlayableInCycle").getBoolean(activity))

            // 切回后若仍然彻底失败，不再死循环，正常进入失败提示态
            call("allSourcesFailed")
            assertTrue(field("playbackFailed").getBoolean(activity))
        } finally {
            controller.destroy()
        }
    }
}
