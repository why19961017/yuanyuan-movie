package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.LayoutParams
import android.widget.EditText
import android.widget.ImageButton
import android.widget.SeekBar
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import com.yuanyuan.movie.ui.AspectPlayerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.*
import com.yuanyuan.movie.ui.PlaybackQuality
import com.yuanyuan.movie.ui.PlaybackQualityProbe
import com.yuanyuan.movie.ui.PlaybackTarget
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.PlayerGestureLayout
import com.yuanyuan.movie.ui.dp
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.TimeUnit

/** 不创建播放器引擎，不设置网络连接；用替身核对控件与状态的真实调用链。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w891dp-h411dp-land-xxhdpi")
class PlayerControlsBehaviorTest {
    private lateinit var controller: ActivityController<PlayerActivity>
    private lateinit var activity: PlayerActivity
    private var position = 42_000L
    private var playing = true
    private var playbackState = Player.STATE_READY
    private var playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private var playbackSpeed = 1f
    private var seekable = false
    private var live = false
    private var tracks = Tracks.EMPTY
    private var videoSize = VideoSize(854, 480)
    private var videoFormat: Format? = null
    private val movie = Movie(name = "离线控件测试剧", sourceKey = "fixture")
    private fun field(name: String) = PlayerTestReflect.field(activity, name)
    private fun call(name: String, vararg args: Any?) = PlayerTestReflect.call(activity, name, *args)

    @Before fun prepare() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context); Db.init(context)
        controller = Robolectric.buildActivity(PlayerActivity::class.java,
            Intent(context, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_DETAIL, "{}").putExtra(PlayerActivity.EXTRA_GROUP, "{}")).create()
        activity = controller.get()
        call("bindViews")
        val episodes = listOf(Episode("第1集", "offline:1"), Episode("第2集", "offline:2"))
        field("detail").set(activity, MovieDetail(movie, listOf(PlayLine("主线", episodes), PlayLine("备用", episodes.reversed()))))
        field("group").set(activity, MovieGroup(movie, listOf(movie)))
        val fake = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, args ->
            when (method.name) {
                "getCurrentPosition" -> position
                "getDuration" -> 300_000L
                "getPlaybackState" -> playbackState
                "getPlaybackSuppressionReason" -> playbackSuppressionReason
                "getPlayWhenReady", "isPlaying" -> playing
                "getPlaybackParameters" -> PlaybackParameters(playbackSpeed)
                "setPlaybackSpeed" -> { playbackSpeed = args!![0] as Float; null }
                "getCurrentTracks" -> tracks
                "getVideoSize" -> videoSize
                "getVideoFormat" -> videoFormat
                "isCurrentMediaItemSeekable" -> seekable
                "isCurrentMediaItemLive" -> live
                "seekTo" -> { position = args!![0] as Long; null }
                "setMediaItem" -> { if (args!!.size > 1 && args[1] is Long) position = args[1] as Long; null }
                "pause" -> { playing = false; null }
                "play" -> { playing = true; null }
                "stop" -> { playbackState = Player.STATE_IDLE; null }
                "prepare" -> { playbackState = Player.STATE_READY; null }
                "setPlayWhenReady" -> { playing = args!![0] as Boolean; null }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        field("player").set(activity, fake)
        call("setupGestures"); call("setupPlayerControls")
    }

    @After fun finish() { if (::controller.isInitialized) controller.destroy() }

    // 这里的替身在 prepare 里使用空地址跳过引擎初始化，先恢复真实页面的非结束状态。
    @Test fun committedBackPausesPlaybackWithoutWakingHiddenControls() {
        shadowOf(activity).resetIsFinishing()
        val view = activity.findViewById<PlayerView>(R.id.playerView)
        val center = activity.findViewById<View>(R.id.btnCenterPlay)
        view.setControllerAnimationEnabled(false)
        view.hideController()
        call("updateCenterPlay")
        assertTrue(view.controllerAutoShow)
        assertFalse(view.isControllerFullyVisible)
        assertNotEquals(View.VISIBLE, center.visibility)
        call("handleBack")
        assertTrue(activity.isFinishing)
        controller.pause()
        assertFalse(playing)
        // 替身不发送 Media3 事件，模拟暂停后到达的刷新回调。
        call("updateCenterPlay")
        assertFalse(view.controllerAutoShow)
        assertFalse(view.isControllerFullyVisible)
        assertNotEquals(View.VISIBLE, center.visibility)
    }

    @Test fun backgroundAndManualPauseKeepPlaybackControlsUsable() {
        shadowOf(activity).resetIsFinishing()
        val view = activity.findViewById<PlayerView>(R.id.playerView)
        val center = activity.findViewById<View>(R.id.btnCenterPlay)
        call("togglePlayPause")
        call("updateCenterPlay")
        assertEquals(View.VISIBLE, center.visibility)
        call("togglePlayPause")
        call("updateCenterPlay")
        assertNotEquals(View.VISIBLE, center.visibility)
        controller.pause()
        call("updateCenterPlay")
        assertFalse(activity.isFinishing)
        assertFalse(playing)
        assertTrue(view.controllerAutoShow)
        assertEquals(View.VISIBLE, center.visibility)
    }

    @Test fun unlockThenExitFullscreenDoesNotStartPageExitOrSuppressControls() {
        shadowOf(activity).resetIsFinishing()
        val view = activity.findViewById<PlayerView>(R.id.playerView)
        call("setFullscreen", true)
        activity.findViewById<View>(R.id.btnPlayerLock).performClick()
        assertTrue(field("locked").getBoolean(activity))
        call("handleBack")
        assertFalse(field("locked").getBoolean(activity))
        assertTrue(field("fullscreen").getBoolean(activity))
        assertFalse(activity.isFinishing)
        call("handleBack")
        assertFalse(field("fullscreen").getBoolean(activity))
        assertFalse(activity.isFinishing)
        assertTrue(view.controllerAutoShow)
        assertTrue(playing)
    }

    private fun prepareCurrentEpisodeForSwitch(startPlaying: Boolean): MovieDetail {
        shadowOf(activity).resetIsFinishing()
        val original = field("detail").get(activity) as MovieDetail
        field("episodeIndex").setInt(activity, 1)
        field("hasPlayedCurrentTarget").setBoolean(activity, true)
        field("lastPlayableTarget").set(activity, PlaybackTarget(original, 0, 1))
        playing = startPlaying
        return original
    }

    private fun switchCandidateOnly(label: String) = movie.copy(
        sourceKey = "manual", sourceName = "手动候选",
        directLines = listOf(PlayLine("备用", listOf(Episode(label, "https://fixture.invalid/alt.mp4"))))
    )

    private fun awaitSourceLookup() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if ((field("recoveryJob").get(activity) as? kotlinx.coroutines.Job)?.isActive != true) return
            Thread.sleep(10)
        }
        fail("切源未及时完成")
    }

    @Test fun manualSourceWithoutCurrentEpisodeDoesNotBreakWorkingPlayback() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = true)
        call("selectSource", switchCandidateOnly("第1集"))
        awaitSourceLookup()
        assertTrue("第2集正在播放，候选缺集不应暂停原片源", playing)
        assertSame(original, field("detail").get(activity))
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertEquals(42_000L, position)
        assertFalse(field("playbackFailed").getBoolean(activity))
        assertFalse(field("recovering").getBoolean(activity))
        assertFalse(field("switchingSource").getBoolean(activity))
        assertNotEquals(View.VISIBLE, activity.findViewById<View>(R.id.playbackStatus).visibility)
    }

    @Test fun manualSourceWithNoDetailDoesNotReplacePausedPlaybackWithFailure() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = false)
        call("selectSource", movie.copy(sourceKey = "empty", vodId = ""))
        awaitSourceLookup()
        assertSame(original, field("detail").get(activity))
        assertFalse(playing)
        assertEquals(42_000L, position)
        assertFalse("无详情不应把原来可播的暂停页误报为失败", field("playbackFailed").getBoolean(activity))
        assertFalse(field("recovering").getBoolean(activity))
        assertNotEquals(View.VISIBLE, activity.findViewById<View>(R.id.playbackStatus).visibility)
    }

    @Test fun manualSourceUsesLatestPositionAndPauseIntentWhenEpisodeIsReady() {
        prepareCurrentEpisodeForSwitch(startPlaying = true)
        call("selectSource", switchCandidateOnly("EP.02"))
        assertTrue("尚未选定可用目标，不应先暂停原片源", playing)
        position = 45_000L
        playing = false
        awaitSourceLookup()
        assertEquals("manual", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
        assertEquals(0, field("episodeIndex").getInt(activity))
        assertEquals(45_000L, position)
        assertFalse(playing)
    }


    @Test fun manualSourceMarkedMissingNeverUsesAnOldQualityTarget() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = true)
        val alt = switchCandidateOnly("第1集")
        field("group").set(activity, MovieGroup(movie, listOf(movie, alt)))
        assertTrue(activity.findViewById<View>(R.id.btnPlayerSources).performClick())
        val options = field("optionsDialog").get(activity) as android.app.Dialog
        val content = options.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val list = content.getChildAt(1) as ListView
        val target = PlaybackTarget(MovieDetail(alt, alt.directLines!!), 0, 0)
        field("qualityTargets").set(activity, listOf(target))
        @Suppress("UNCHECKED_CAST")
        val sizes = field("sourceQualities").get(activity) as MutableMap<String, PlaybackQuality>
        sizes[target.episode.url] = PlaybackQuality(960, 540, 300_000)
        @Suppress("UNCHECKED_CAST")
        val stages = field("menuProbeSources").get(activity) as MutableMap<String, com.yuanyuan.movie.ui.MenuProbeStage>
        stages[alt.uid] = com.yuanyuan.movie.ui.MenuProbeStage.NO_EPISODE
        @Suppress("UNCHECKED_CAST")
        (field("updateSourceMenu").get(activity) as () -> Unit).invoke()
        // Same-source rows can also show an unmatched episode. Assert this exact cross-source row.
        val index = (0 until list.count).single { list.getItemAtPosition(it).toString().startsWith("片源 · 手动候选 · ") }
        assertEquals("片源 · 手动候选 · 未匹配到当前集", list.getItemAtPosition(index).toString())
        list.performItemClick(null, index, index.toLong())
        assertTrue(playing)
        assertEquals(42_000L, position)
        assertSame(original, field("detail").get(activity))
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertFalse(field("manualSourceSelected").getBoolean(activity))
        assertNull(field("recoveryJob").get(activity))
    }

    @Test fun manualSourceDetailTimeoutKeepsWorkingPlayback() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = true)
        val previous = CmsApi.testClient
        val calls = java.util.concurrent.atomic.AtomicInteger()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet()
            throw java.net.SocketTimeoutException("模拟详情超时")
        }.build()
        try {
            call("selectSource", movie.copy(sourceKey = "timeout", sourceApi = "https://fixture.invalid/slow", vodId = "8"))
            awaitSourceLookup()
            assertTrue(calls.get() > 0)
            assertTrue(playing)
            assertSame(original, field("detail").get(activity))
            assertFalse(field("playbackFailed").getBoolean(activity))
            assertFalse(field("manualSourceSelected").getBoolean(activity))
            assertEquals(42_000L, position)
        } finally {
            CmsApi.testClient = previous
        }
    }

    @Test fun manualSourceWithSameEpisodeKeepsPlayIntentAndLatestPosition() {
        prepareCurrentEpisodeForSwitch(startPlaying = true)
        call("selectSource", switchCandidateOnly("第02集"))
        position = 49_000L
        awaitSourceLookup()
        assertEquals("manual", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
        assertTrue(field("manualSourceSelected").getBoolean(activity))
        assertFalse(field("playbackFailed").getBoolean(activity))
        assertTrue(playing)
        assertEquals(49_000L, position)
    }

    @Test fun manualSourceLookupCannotReplaceANewerEpisodeSelection() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = true)
        call("selectSource", switchCandidateOnly("第02集"))
        val pending = field("recoveryJob").get(activity) as kotlinx.coroutines.Job
        call("selectEpisode", 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(pending.isCancelled)
        assertSame(original, field("detail").get(activity))
        assertEquals(0, field("episodeIndex").getInt(activity))
        assertEquals(0L, position)
        assertTrue(playing)
    }

    @Test fun manualSourceLookupCannotStartMediaWhileInBackground() {
        val original = prepareCurrentEpisodeForSwitch(startPlaying = true)
        call("selectSource", switchCandidateOnly("第02集"))
        controller.pause()
        awaitSourceLookup()
        assertSame(original, field("detail").get(activity))
        assertFalse(playing)
        assertEquals(42_000L, position)
        assertFalse(field("playbackFailed").getBoolean(activity))
    }

    @Test fun manualSourceLookupDoesNotHideARealPlaybackFailure() {
        prepareCurrentEpisodeForSwitch(startPlaying = false)
        field("recovering").setBoolean(activity, true)
        field("playbackFailed").setBoolean(activity, true)
        field("recoveryPosition").setLong(activity, 38_000L)
        call("selectSource", switchCandidateOnly("第1集"))
        awaitSourceLookup()
        assertFalse(playing)
        assertTrue(field("playbackFailed").getBoolean(activity))
        assertEquals(38_000L, field("recoveryPosition").getLong(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnRetryPlayback).visibility)
    }

    @Test fun choosingCurrentEpisodeFromRowOrPanelPreservesPausedPosition() {
        playing = false
        call("renderEpisodes")
        val row = activity.findViewById<LinearLayout>(R.id.episodeBox)
        row.getChildAt(0).performClick()
        assertEquals(42_000L, position)
        assertFalse(playing)
        activity.findViewById<View>(R.id.btnPlayerEpisodes).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val column = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val list = column.getChildAt(1) as ListView
        list.performItemClick(null, 0, 0L)
        assertEquals(42_000L, position)
        assertFalse(playing)
        row.getChildAt(1).performClick()
        assertEquals(0L, position)
        assertTrue(playing)
    }

    @Test fun reorderedEpisodesResumeAtSavedTimeOnlyForTheMatchingEpisode() {
        Db.saveHistory(movie, 0, 34_000, 100_000, "第2集", "主线")
        call("playEpisode", 1, true, null, true)
        assertEquals(34_000L, position)
        call("playEpisode", 0, true, null, true)
        assertEquals(0L, position)
    }

    @Test fun finishedEpisodeReplaysAndUnfinishedCreditsStillResume() {
        Db.saveHistory(movie, 0, 100_000, 100_000, "第1集", "主线")
        call("playEpisode", 0, true, null, true)
        assertEquals(0L, position)
        // 95% 阈值：播到 99.2% 视为已看完，不再续播到片尾。
        Db.saveHistory(movie, 0, 99_200, 100_000, "第1集", "主线")
        call("playEpisode", 0, true, null, true)
        assertEquals(0L, position)
        // 未到 95% 仍按原进度续播。
        Db.saveHistory(movie, 0, 90_000, 100_000, "第1集", "主线")
        call("playEpisode", 0, true, null, true)
        assertEquals(90_000L, position)
    }

    @Test fun queuingDownloadsFromPlayerKeepsPlayingUntilViewerOpensDownloads() {
        activity.findViewById<View>(R.id.btnDownloadLocal).performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(shadowOf(activity).peekNextStartedActivity())
        assertEquals(42_000L, position)
        assertTrue(playing)
        val action = activity.findViewById<TextView>(com.google.android.material.R.id.snackbar_action)
        assertEquals("查看下载", action.text)
        action.performClick()
        assertEquals(com.yuanyuan.movie.ui.OfflineActivity::class.java.name,
            shadowOf(activity).nextStartedActivity.component?.className)
    }

    @Test fun playerDownloadOpensAMultipleEpisodePicker() {
        val button = activity.findViewById<View>(R.id.btnDownloadLocal)
        assertEquals("下载到本地", button.contentDescription)
        assertTrue(button.performClick())
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val list = checkNotNull(dialog.listView)
        val width = activity.dp(300)
        val height = activity.dp(120)
        list.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, width, height)
        assertEquals(ListView.CHOICE_MODE_MULTIPLE, list.choiceMode)
        assertTrue(list.isItemChecked(0))
        assertFalse(list.isItemChecked(1))
        dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).performClick()
        assertTrue(list.isItemChecked(0))
        assertTrue(list.isItemChecked(1))
        dialog.dismiss()
    }

    @Test fun castStopsPhoneDownloadingAndRestoresPlaybackAtSamePosition() {
        call("suspendLocalForCast")
        assertEquals(Player.STATE_IDLE, playbackState)
        assertFalse(playing)
        call("resumeLocalAfterCast", null)
        assertEquals(Player.STATE_READY, playbackState)
        assertTrue(playing)
        assertEquals(42_000L, position)
    }

    @Test fun endingCastUsesTheTelevisionPositionForTheSameEpisode() {
        seekable = true
        call("suspendLocalForCast")
        call("resumeLocalAfterCast", 87_000L)
        assertEquals(87_000L, position)
        assertTrue(playing)
    }

    @Test fun offlinePlaybackErrorKeepsTheCurrentEpisodeUntilRetry() {
        shadowOf(activity.getSystemService(ConnectivityManager::class.java)).setDefaultNetworkActive(false)
        val error = androidx.media3.common.PlaybackException("offline", null,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED)
        call("handlePlaybackError", error)
        assertTrue(activity.findViewById<TextView>(R.id.tvPlaybackStatus).text.contains("网络已断开"))
        assertEquals(0, field("lineIndex").getInt(activity))
        assertEquals(42_000L, field("recoveryPosition").getLong(activity))
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnRetryPlayback).visibility)
    }

    @Test fun gesturesChangeWindowBrightnessAndMediaVolumeWithinLimits() {
        val gestures = activity.findViewById<PlayerGestureLayout>(R.id.videoBox).listener!!
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = 0.5f }
        gestures.onVerticalStart(true)
        gestures.onVerticalMove(1f)
        assertEquals(1f, activity.window.attributes.screenBrightness, 0.001f)
        gestures.onVerticalMove(-1f)
        assertEquals(0.02f, activity.window.attributes.screenBrightness, 0.001f)
        val audio = activity.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        gestures.onVerticalStart(false)
        gestures.onVerticalMove(1f)
        assertEquals(audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC), audio.getStreamVolume(AudioManager.STREAM_MUSIC))
        gestures.onVerticalMove(-1f)
        assertEquals(0, audio.getStreamVolume(AudioManager.STREAM_MUSIC))
    }

    @Test fun screenStaysOnDuringForegroundPlaybackAndBuffering() {
        controller.resume()
        assertTrue(keepsScreenOn())

        playbackState = Player.STATE_BUFFERING
        call("updateKeepScreenOn")
        assertTrue(keepsScreenOn())

        playing = false
        call("updateKeepScreenOn")
        assertFalse(keepsScreenOn())

        playing = true
        playbackState = Player.STATE_ENDED
        call("updateKeepScreenOn")
        assertFalse(keepsScreenOn())

        playbackState = Player.STATE_READY
        playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        call("updateKeepScreenOn")
        assertFalse(keepsScreenOn())

        playbackSuppressionReason = Player.PLAYBACK_SUPPRESSION_REASON_NONE
        call("updateKeepScreenOn")
        assertTrue(keepsScreenOn())
        controller.pause()
        assertFalse(keepsScreenOn())
    }

    @Test fun manualBrightnessSurvivesTheOverlayTimeoutAndWindowRecreation() {
        controller.resume()
        val gestures = activity.findViewById<PlayerGestureLayout>(R.id.videoBox).listener!!
        activity.window.attributes = activity.window.attributes.apply { screenBrightness = 0.45f }
        gestures.onVerticalStart(true)
        gestures.onVerticalMove(0.4f)
        gestures.onVerticalEnd()

        shadowOf(Looper.getMainLooper()).idleFor(90, TimeUnit.SECONDS)
        assertTrue(keepsScreenOn())
        assertEquals(0.85f, activity.window.attributes.screenBrightness, 0.001f)

        val saved = Bundle()
        controller.saveInstanceState(saved)
        Robolectric.buildActivity(PlayerActivity::class.java, Intent(activity.intent)).create(saved).use { restored ->
            assertEquals(0.85f, restored.get().window.attributes.screenBrightness, 0.001f)
        }
    }

    private fun keepsScreenOn(): Boolean =
        activity.window.attributes.flags and LayoutParams.FLAG_KEEP_SCREEN_ON != 0

    @Test fun fullscreenSwipePreviewsOnTheNativeTimelineAndOnlySeeksOnRelease() {
        val playerView = activity.findViewById<AspectPlayerView>(R.id.playerView)
        playerView.setControllerAnimationEnabled(false)
        call("setFullscreen", true)
        val root = activity.findViewById<View>(R.id.playerRoot)
        layoutPlayer(root, 891, 411)
        val video = root.findViewById<PlayerGestureLayout>(R.id.videoBox)
        val actions = root.findViewById<View>(R.id.playerActionRow)
        val elapsed = root.findViewById<TextView>(androidx.media3.ui.R.id.exo_position)
        val duration = root.findViewById<TextView>(androidx.media3.ui.R.id.exo_duration)
        val bar = root.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
        val timeout = playerView.controllerShowTimeoutMs
        val x = video.width / 4f
        val y = video.height / 2f

        var downTime = SystemClock.uptimeMillis()
        touch(video, MotionEvent.ACTION_DOWN, x, y, downTime)
        touch(video, MotionEvent.ACTION_MOVE, 2 * x, y, downTime)
        assertTrue(playerView.isShowingTimelinePreview)
        assertEquals("01:12", elapsed.text.toString())
        assertEquals("05:00", duration.text.toString())
        assertEquals(72_000L, ReflectionHelpers.getField<Long>(bar, "position").toLong())
        assertEquals(View.INVISIBLE, actions.visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.fullscreenHeader).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.btnPlayerLock).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.gestureOverlay).visibility)
        assertEquals(42_000L, position)

        val controls = playerView.findViewById<PlayerControlView>(androidx.media3.ui.R.id.exo_controller)
        val progressUpdate = ReflectionHelpers.getField<PlayerControlView.ProgressUpdateListener>(
            controls, "progressUpdateListener"
        )
        elapsed.text = "00:42"
        bar.setPosition(42_000L)
        progressUpdate.onProgressUpdate(42_000L, 100_000L)
        shadowOf(Looper.getMainLooper()).idleFor(4, TimeUnit.SECONDS)
        assertEquals("01:12", elapsed.text.toString())
        assertEquals(72_000L, ReflectionHelpers.getField<Long>(bar, "position").toLong())
        assertTrue(playerView.isControllerFullyVisible)

        touch(video, MotionEvent.ACTION_CANCEL, 2 * x, y, downTime)
        assertFalse(playerView.isShowingTimelinePreview)
        assertFalse(playerView.isControllerFullyVisible)
        assertEquals(42_000L, position)
        assertEquals(timeout, playerView.controllerShowTimeoutMs)

        downTime = SystemClock.uptimeMillis()
        touch(video, MotionEvent.ACTION_DOWN, x, y, downTime)
        touch(video, MotionEvent.ACTION_MOVE, 2 * x, y, downTime)
        touch(video, MotionEvent.ACTION_UP, 2 * x, y, downTime)
        assertEquals(72_000L, position)
        assertFalse(playerView.isShowingTimelinePreview)
        assertEquals(View.VISIBLE, actions.visibility)
        assertEquals(timeout, playerView.controllerShowTimeoutMs)
    }

    @Test fun downwardLongPressLocksTwoXAndTheNextLongPressRestoresOneX() {
        Prefs.playSpeed = 1.5f
        playbackSpeed = Prefs.playSpeed
        activity.findViewById<PlayerView>(R.id.playerView).setControllerAnimationEnabled(false)
        call("setFullscreen", true)
        layoutPlayer(activity.findViewById(R.id.playerRoot), 891, 411)
        val video = activity.findViewById<PlayerGestureLayout>(R.id.videoBox)
        val x = video.width / 2f
        val y = video.height / 2f

        fun pressAndHold(): Long {
            val downTime = SystemClock.uptimeMillis()
            touch(video, MotionEvent.ACTION_DOWN, x, y, downTime)
            shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
            return downTime
        }

        var downTime = pressAndHold()
        assertEquals(2f, playbackSpeed, 0.001f)
        touch(video, MotionEvent.ACTION_UP, x, y, downTime)
        assertEquals(1.5f, playbackSpeed, 0.001f)

        downTime = pressAndHold()
        touch(video, MotionEvent.ACTION_MOVE, x, y + activity.dp(12), downTime)
        assertFalse(video.listener!!.isSpeedLocked())
        touch(video, MotionEvent.ACTION_MOVE, x, y + activity.dp(56), downTime)
        assertTrue(video.listener!!.isSpeedLocked())
        assertTrue(activity.findViewById<TextView>(R.id.tvGestureTitle).text.contains("已锁定"))
        touch(video, MotionEvent.ACTION_UP, x, y + activity.dp(56), downTime)
        assertEquals(2f, playbackSpeed, 0.001f)

        activity.findViewById<View>(R.id.btnPlayerNext).performClick()
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertEquals(2f, playbackSpeed, 0.001f)
        call("selectLine", 1)
        assertEquals(2f, playbackSpeed, 0.001f)

        playing = false
        downTime = pressAndHold()
        assertFalse(video.listener!!.isSpeedLocked())
        assertEquals(1f, playbackSpeed, 0.001f)
        touch(video, MotionEvent.ACTION_MOVE, x, y + activity.dp(56), downTime)
        touch(video, MotionEvent.ACTION_UP, x, y + activity.dp(56), downTime)
        assertEquals(1f, playbackSpeed, 0.001f)
        assertEquals(1.5f, Prefs.playSpeed, 0.001f)
    }

    private fun touch(view: View, action: Int, x: Float, y: Float, downTime: Long) {
        val event = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, x, y, 0)
        try {
            view.dispatchTouchEvent(event)
        } finally {
            event.recycle()
        }
    }

    @Test fun nextEpisodeButtonAndManualLineSwitchPreserveCorrectEpisode() {
        call("selectLine", 1)
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertEquals(42_000L, position)
        call("selectLine", 0)
        activity.findViewById<View>(R.id.btnPlayerNext).performClick()
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertEquals(0L, position)
        assertFalse(activity.findViewById<View>(R.id.btnPlayerNext).isEnabled)
    }

    @Test fun failedSelectedEpisodeSearchesPastKnownSourcesAndResumesTheSameEpisode() {
        val primary = movie.copy(type = "国产剧", year = "2026", vodId = "1", doubanId = 901,
            sourceApi = "https://fixture.invalid/primary")
        val partial = primary.copy(vodId = "2", sourceKey = "partial", sourceApi = "https://fixture.invalid/partial")
        val good = primary.copy(vodId = "3", sourceKey = "good", sourceApi = "https://fixture.invalid/good")
        Prefs.saveSources(listOf(primary, partial, good).map { Source(it.sourceKey, it.sourceKey, it.sourceApi) })
        val lines = listOf(
            PlayLine("主线", listOf(Episode("第1集", "offline:1"), Episode("第2集", "offline:2"))),
            PlayLine("备用", listOf(Episode("第1集", "offline:other1"), Episode("幕后花絮", "offline:other2")))
        )
        field("detail").set(activity, MovieDetail(primary, lines))
        field("group").set(activity, MovieGroup(primary, listOf(primary, partial)))
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val (id, episode) = when (req.url.encodedPath) {
                "/good" -> "3" to "EP.02\u0024https://fixture.invalid/good2.mp4"
                "/partial" -> "2" to "第1集\u0024https://fixture.invalid/partial1.mp4"
                else -> "" to ""
            }
            val body = when {
                req.url.encodedPath.endsWith(".mp4") -> "media"
                id.isEmpty() -> """{"list":[]}"""
                else -> """{"list":[{"vod_id":"$id","vod_name":"${primary.name}","vod_year":"2026",
                    "vod_douban_id":901,"type_name":"国产剧","vod_play_url":"$episode"}]}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            activity.findViewById<View>(R.id.btnPlayerNext).performClick()
            assertEquals(1, field("episodeIndex").getInt(activity))
            position = 19_000L
            val error = androidx.media3.common.PlaybackException("fixture", null,
                androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS)
            call("handlePlaybackError", error)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
            while ((field("detail").get(activity) as MovieDetail).movie.sourceKey != good.sourceKey &&
                System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            val winner = field("detail").get(activity) as MovieDetail
            assertEquals(good.sourceKey, winner.movie.sourceKey)
            assertEquals("EP.02", winner.lines.single().episodes.single().name)
            assertEquals(19_000L, position)
            assertTrue(playing)
        } finally { CmsApi.testClient = null }
    }

    @Test fun resolutionComparisonUsesSupportedVideoTracksAndSkipsLiveStreams() {
        val player = field("player").get(activity) as ExoPlayer
        val supported = Format.Builder().setSampleMimeType("video/avc").setWidth(1920).setHeight(1080).build()
        val unsupported = supported.buildUpon().setWidth(3840).setHeight(2160).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(supported, unsupported), true,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_EXCEEDS_CAPABILITIES), booleanArrayOf(true, false))))
        assertNull(PlaybackQualityProbe.read(player))
        seekable = true
        assertEquals(1920, PlaybackQualityProbe.read(player)?.width)
        assertEquals(854, PlaybackQualityProbe.playingQuality(player)?.width)
        live = true
        assertNull(PlaybackQualityProbe.read(player))
    }

    @Test fun currentResolutionUsesSelectedTrackWhenVideoSizeMissing() {
        videoSize = VideoSize(0, 0)
        val selected = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(selected), false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        val original = field("detail").get(activity) as MovieDetail
        assertEquals("720p", call("sourceResolution", PlaybackTarget(original, 0, 0), true))
    }

    @Test fun currentResolutionDoesNotUseUnselectedHigherTrack() {
        videoSize = VideoSize(0, 0)
        val selected = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        val unselected = selected.buildUpon().setWidth(3840).setHeight(2160).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(selected, unselected), true,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, false))))
        val original = field("detail").get(activity) as MovieDetail
        assertEquals("720p", call("sourceResolution", PlaybackTarget(original, 0, 0), true))
    }

    @Test fun currentResolutionPrefersDecodedVideoFormatOverTrackCollection() {
        videoSize = VideoSize(0, 0)
        videoFormat = Format.Builder().setSampleMimeType("video/avc").setWidth(1920).setHeight(1080).build()
        val low = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        val high = low.buildUpon().setWidth(3840).setHeight(2160).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(low, high), true,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, true))))
        val original = field("detail").get(activity) as MovieDetail
        assertEquals("1080p", call("sourceResolution", PlaybackTarget(original, 0, 0), true))
    }

    @Test fun multipleSelectedAdaptiveTracksWithoutDecodedFormatAreUnknown() {
        videoSize = VideoSize(0, 0)
        videoFormat = null
        val low = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        val high = low.buildUpon().setWidth(3840).setHeight(2160).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(low, high), true,
            intArrayOf(C.FORMAT_HANDLED, C.FORMAT_HANDLED), booleanArrayOf(true, true))))
        val original = field("detail").get(activity) as MovieDetail
        assertEquals("分辨率未知", call("sourceResolution", PlaybackTarget(original, 0, 0), true))
    }

    @Test fun newMediaDoesNotReuseOldVideoSizeWhileWaitingForNewCallback() {
        playbackState = Player.STATE_READY
        videoSize = VideoSize(1920, 1080)
        val original = field("detail").get(activity) as MovieDetail
        val nextMovie = original.movie.copy(sourceKey = "next", vodId = "next")
        val next = MovieDetail(nextMovie, listOf(PlayLine("HD", listOf(Episode("第1集", "offline:next")))))
        val target = PlaybackTarget(next, 0, 0)
        call("playResolvedTarget", target, 42_000L, true)
        assertEquals("正在识别", call("sourceResolution", target, true))
    }

    @Test fun readyWithoutNewVideoSizeFallsBackToDecodedFormat() {
        playbackState = Player.STATE_READY
        videoSize = VideoSize(1920, 1080)
        videoFormat = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        val original = field("detail").get(activity) as MovieDetail
        val nextMovie = original.movie.copy(sourceKey = "next", vodId = "next")
        val next = MovieDetail(nextMovie, listOf(PlayLine("HD", listOf(Episode("第1集", "offline:next")))))
        val target = PlaybackTarget(next, 0, 0)
        call("playResolvedTarget", target, 42_000L, true)
        field("awaitingMediaSince").setLong(activity, SystemClock.elapsedRealtime() - 2_000L)
        assertEquals("720p", call("sourceResolution", target, true))
    }

    @Test fun bufferingDoesNotReportCachedResolutionBeforeReady() {
        val original = field("detail").get(activity) as MovieDetail
        val target = PlaybackTarget(original, 0, 0)
        playbackState = Player.STATE_BUFFERING
        field("currentVideoResolution").set(activity, "1080p")
        assertEquals("正在识别", call("sourceResolution", target, true))
    }

    @Test fun graceExpiryRefreshesQualityForOfflineBackfillWithoutMenu() {
        playbackState = Player.STATE_READY
        videoSize = VideoSize(0, 0)
        videoFormat = Format.Builder().setSampleMimeType("video/avc").setWidth(1280).setHeight(720).build()
        val original = field("detail").get(activity) as MovieDetail
        val nextMovie = original.movie.copy(sourceKey = "next", vodId = "next")
        val next = MovieDetail(nextMovie, listOf(PlayLine("HD", listOf(Episode("第1集", "offline:next")))))
        call("playResolvedTarget", PlaybackTarget(next, 0, 0), 42_000L, true)
        @Suppress("UNCHECKED_CAST")
        val sizes = field("sourceQualities").get(activity) as MutableMap<String, PlaybackQuality>
        sizes.clear()
        field("awaitingMediaSince").setLong(activity, SystemClock.elapsedRealtime() - 2_000L)
        call("rememberCurrentQuality")
        assertEquals(720, sizes.values.single().height)
    }

    @Test fun currentResolutionSeparatesLoadingNoVideoAndUnknown() {
        videoSize = VideoSize(0, 0)
        val original = field("detail").get(activity) as MovieDetail
        val target = PlaybackTarget(original, 0, 0)
        playbackState = Player.STATE_BUFFERING
        tracks = Tracks.EMPTY
        assertEquals("正在识别", call("sourceResolution", target, true))

        playbackState = Player.STATE_READY
        assertEquals("无视频", call("sourceResolution", target, true))

        val noSize = Format.Builder().setSampleMimeType("video/avc").build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(noSize), false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        assertEquals("分辨率未知", call("sourceResolution", target, true))
    }

    @Test fun upgradedPlaybackCanSwitchBackFromTheSourceMenuAtTheLatestPosition() {
        val original = field("detail").get(activity) as MovieDetail
        val before = PlaybackTarget(original, 0, 0)
        val newMovie = movie.copy(sourceKey = "hd", sourceName = "高清源")
        val upgraded = MovieDetail(newMovie, listOf(PlayLine("高清", listOf(
            Episode("第2集", "offline:second"), Episode("第1集", "offline:hd")
        ))))
        field("sourceBeforeUpgrade").set(activity, before)
        call("playResolvedTarget", PlaybackTarget(upgraded, 0, 1), position, true)
        assertEquals("hd", (field("detail").get(activity) as MovieDetail).movie.sourceKey)
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertEquals(42_000L, position)

        position = 58_000L
        playing = false
        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val content = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val list = content.getChildAt(1) as ListView
        val restore = (0 until list.count).single { list.getItemAtPosition(it).toString().startsWith("切回原片源") }
        list.performItemClick(null, restore, list.getItemIdAtPosition(restore))

        assertEquals(original, field("detail").get(activity))
        assertEquals(0, field("episodeIndex").getInt(activity))
        assertEquals(58_000L, position)
        assertFalse(playing)
        assertTrue(field("manualSourceSelected").getBoolean(activity))
        assertNull(field("sourceBeforeUpgrade").get(activity))
    }

    @Test fun sourceMenuShowsCurrentAndMeasuredResolutionAndUsesTheMatchingLine() {
        val original = field("detail").get(activity) as MovieDetail
        val alternate = movie.copy(vodId = "hd-record", sourceKey = "test-hd", sourceName = "候选源")
        val unknown = movie.copy(vodId = "unknown", sourceKey = "test-unknown", sourceName = "未识别源")
        val low = Episode("第1集", "https://fixture.invalid/low.mp4")
        val high = Episode("第1集", "https://fixture.invalid/high.m3u8")
        val loaded = MovieDetail(alternate, listOf(PlayLine("低清线路", listOf(low)), PlayLine("高清线路", listOf(high))))
        field("group").set(activity, MovieGroup(movie, listOf(movie, alternate, unknown)))
        field("scannedFor").set(activity, PlaybackTarget(original, 0, 0))
        field("qualityScannedAt").setLong(activity, SystemClock.elapsedRealtime())
        field("awaitingMediaVideo").setBoolean(activity, false)
        field("videoSizeTrusted").setBoolean(activity, true)
        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val content = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val list = content.getChildAt(1) as ListView
        assertTrue(list.getItemAtPosition(0).toString().endsWith("当前 · 480p"))
        assertTrue((0 until list.count).any { list.getItemAtPosition(it).toString().contains("候选源 · 分辨率未知") })

        field("qualityTargets").set(activity, listOf(PlaybackTarget(loaded, 0, 0), PlaybackTarget(loaded, 1, 0)))
        @Suppress("UNCHECKED_CAST")
        val sizes = field("sourceQualities").get(activity) as MutableMap<String, PlaybackQuality>
        sizes[low.url] = PlaybackQuality(854, 480, 300_000)
        sizes[high.url] = PlaybackQuality(1920, 1080, 300_000)
        @Suppress("UNCHECKED_CAST")
        (field("updateSourceMenu").get(activity) as () -> Unit).invoke()
        val better = (0 until list.count).single { list.getItemAtPosition(it).toString().contains("候选源 · 1080p") }
        assertTrue((0 until list.count).any { list.getItemAtPosition(it).toString().contains("未识别源 · 分辨率未知") })

        list.performItemClick(null, better, list.getItemIdAtPosition(better))
        assertEquals(alternate, (field("detail").get(activity) as MovieDetail).movie)
        assertEquals(1, field("lineIndex").getInt(activity))
        assertEquals(42_000L, position)
        assertTrue(field("manualSourceSelected").getBoolean(activity))
    }

    private fun withProbePanel(
        files: List<String>,
        block: (android.app.Dialog, LinearLayout, ListView, java.util.concurrent.atomic.AtomicBoolean, List<String>) -> Unit
    ) {
        val before = CmsApi.testClient
        val restored = java.util.concurrent.atomic.AtomicBoolean()
        val visited = java.util.concurrent.CopyOnWriteArrayList<String>()
        val lines = (listOf("active") + files).map { file ->
            PlayLine(file, listOf(Episode("第1集", "https://fixture.invalid/$file.mp4")))
        }
        val original = MovieDetail(movie, lines)
        field("detail").set(activity, original)
        field("currentStreamLatencyMs").setLong(activity, 869L)
        field("awaitingMediaVideo").setBoolean(activity, false)
        field("videoSizeTrusted").setBoolean(activity, true)
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val key = request.url.encodedPath.removePrefix("/").substringBefore('.')
            visited += key
            val sample = if (restored.get()) "ok" else key
            val code = when (sample) {
                "denied" -> 403
                "busy" -> 503
                "gone" -> 410
                "timeout" -> throw java.net.SocketTimeoutException()
                else -> 200
            }
            val payload = if (sample == "html") "<html>error</html>" else "xxxxftypisom"
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(code).message("fixture").body(payload.toResponseBody()).build()
        }.build()
        try {
            activity.findViewById<View>(R.id.btnPlayerSources).performClick()
            val dialog = field("optionsDialog").get(activity) as android.app.Dialog
            val content = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
            val header = content.getChildAt(0) as LinearLayout
            val list = content.getChildAt(1) as ListView
            awaitMenuProbe()
            block(dialog, header, list, restored, visited)
            assertSame(original, field("detail").get(activity))
            assertEquals(0, field("lineIndex").getInt(activity))
            assertEquals(0, field("episodeIndex").getInt(activity))
            assertEquals(42_000L, position)
            assertFalse(field("playbackFailed").getBoolean(activity))
            assertFalse(visited.contains("active"))
            assertTrue(dialog.isShowing)
        } finally {
            (field("qualityProbeJob").get(activity) as? kotlinx.coroutines.Job)?.cancel()
            CmsApi.testClient = before
        }
    }

    private fun awaitMenuProbe() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if ((field("qualityProbeJob").get(activity) as? kotlinx.coroutines.Job)?.isActive != true) return
            Thread.sleep(10)
        }
        fail("菜单抽测未及时完成")
    }

    @Test fun probePanelSeparatesHttpNonMediaTimeoutAndResponse() {
        withProbePanel(listOf("denied", "busy", "html", "timeout", "gone", "ok")) { _, _, list, _, _ ->
            val rows = (0 until list.count).map { list.getItemAtPosition(it).toString() }
            for ((i, expected) in listOf("就绪 869ms", "HTTP 403", "HTTP 503", "未识别到媒体",
                "探测超时", "失效", "未试播").withIndex()) {
                assertTrue(rows.toString(), rows[i].contains(expected))
            }
            assertTrue(rows.toString(), rows[6].contains("响应"))
            assertEquals(1, rows.count { it.contains("失效") })
            assertFalse(rows.any { it.contains("可播") || it.contains("可重测") })
            assertTrue(playing)
        }
    }

    @Test fun probePanelRetestDoesNotChangePlayingOrPausedMedia() {
        withProbePanel(listOf("busy")) { dialog, header, list, restored, visited ->
            fun retryButton() = (0 until header.childCount).map { header.getChildAt(it) }
                .filterIsInstance<TextView>().singleOrNull { it.text.toString() == "重测线路" }
            val action = retryButton()
            assertNotNull("缺少独立的重测线路按钮", action)
            assertEquals(listOf("busy"), visited)
            restored.set(true)
            assertTrue(action!!.isEnabled && action.isFocusable)
            assertTrue(action.performClick())
            assertFalse(action.isEnabled)
            awaitMenuProbe()
            assertTrue(dialog.isShowing && playing)
            assertEquals(listOf("busy", "busy"), visited)
            assertTrue(list.getItemAtPosition(1).toString().contains("未试播"))
            assertTrue(action.isEnabled)
            playing = false
            restored.set(false)
            assertTrue(action.performClick())
            awaitMenuProbe()
            assertEquals(listOf("busy", "busy", "busy"), visited)
            assertTrue(list.getItemAtPosition(1).toString().contains("HTTP 503"))
            assertFalse(playing)
        }
    }

    @Test fun probePanelRetestsOneLineOrAllWithoutSelectingAnotherRow() {
        withProbePanel(listOf("busy", "denied")) { _, header, list, restored, visited ->
            val action = (0 until header.childCount).map { header.getChildAt(it) }
                .filterIsInstance<TextView>().single { it.text.toString() == "重测线路" }
            fun retest(index: Int) {
                assertTrue(action.performClick())
                val popup = org.robolectric.shadows.ShadowPopupMenu.getLatestPopupMenu()
                assertEquals(3, popup.menu.size())
                assertEquals("全部候选线路", popup.menu.getItem(0).title.toString())
                assertTrue(popup.menu.getItem(1).title.toString().contains("busy"))
                assertTrue(popup.menu.getItem(2).title.toString().contains("denied"))
                assertTrue(shadowOf(popup).onMenuItemClickListener.onMenuItemClick(popup.menu.getItem(index)))
                popup.dismiss()
                awaitMenuProbe()
            }
            val prior = visited.size
            restored.set(true)
            retest(1)
            assertEquals(listOf("busy"), visited.drop(prior))
            assertTrue(list.getItemAtPosition(1).toString().contains("未试播"))
            assertTrue(list.getItemAtPosition(2).toString().contains("HTTP 403"))
            retest(0)
            assertEquals(listOf("busy", "denied"), visited.drop(prior + 1).sorted())
            assertTrue(list.getItemAtPosition(2).toString().contains("未试播"))
            assertTrue(playing)
        }
    }

    @Test fun probePanelRetestRefetchesEnabledSourceInsteadOfReusingExpiredDirectUrls() {
        val prior = CmsApi.testClient
        val sourcesBefore = Prefs.sources()
        val base = "http://127.0.0.1:1"
        val other = movie.copy(vodId = "11", sourceKey = "retry", sourceName = "测试候选", sourceApi = "$base/api",
            directLines = listOf(PlayLine("stale", listOf(Episode("第1集", "$base/old.mp4")))))
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        Prefs.saveSources(listOf(Source(other.sourceKey, other.sourceName, other.sourceApi)))
        field("group").set(activity, MovieGroup(movie, listOf(movie, other)))
        val original = field("detail").get(activity)
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            val file = req.url.encodedPath
            seen += file
            val data = if (file == "/api") Json.gson.toJson(mapOf("list" to listOf(mapOf(
                "vod_id" to 11, "vod_name" to movie.name, "vod_play_url" to "第1集" + '$' + "$base/new.mp4"
            )))) else "xxxxftypisom"
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).message("fixture")
                .code(if (file == "/old.mp4") 503 else 200).body(data.toResponseBody()).build()
        }.build()
        try {
            activity.findViewById<View>(R.id.btnPlayerSources).performClick()
            awaitMenuProbe()
            val dialog = field("optionsDialog").get(activity) as android.app.Dialog
            val column = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
            val header = column.getChildAt(0) as LinearLayout
            val rows = column.getChildAt(1) as ListView
            assertEquals(listOf("/old.mp4"), seen)
            assertTrue(rows.getItemAtPosition(2).toString().contains("HTTP 503"))
            val retry = (0 until header.childCount).map { header.getChildAt(it) }
                .filterIsInstance<TextView>().single { it.text.toString() == "重测线路" }
            retry.performClick()
            awaitMenuProbe()
            assertEquals(listOf("/old.mp4", "/api", "/new.mp4"), seen)
            assertTrue(rows.getItemAtPosition(2).toString().contains("未试播"))
            assertTrue(dialog.isShowing && playing)
            assertSame(original, field("detail").get(activity))
            assertEquals(42_000L, position)
            rows.performItemClick(null, 2, rows.getItemIdAtPosition(2))
            val selected = field("detail").get(activity) as MovieDetail
            assertEquals("$base/new.mp4", selected.lines.single().episodes.single().url)
            assertEquals(42_000L, position)
        } finally {
            (field("qualityProbeJob").get(activity) as? kotlinx.coroutines.Job)?.cancel()
            CmsApi.testClient = prior
            Prefs.saveSources(sourcesBefore)
        }
    }
    
    @Test fun sourceMenuReadsTheOtherSourcesPlaylistWithoutSwitchingPlayback() {
        val original = field("detail").get(activity) as MovieDetail
        val base = "http://127.0.0.1:1"
        val alternate = movie.copy(vodId = "11", sourceKey = "measured", sourceName = "候选源", sourceApi = "$base/api")
        val before = Prefs.sources()
        val lastClient = CmsApi.testClient
        Prefs.saveSources(listOf(Source(alternate.sourceKey, alternate.sourceName, alternate.sourceApi)))
        field("group").set(activity, MovieGroup(movie, listOf(movie, alternate)))
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val body = when (request.url.encodedPath) {
                "/api" -> Json.gson.toJson(mapOf("list" to listOf(mapOf(
                    "vod_id" to 11, "vod_name" to movie.name, "vod_play_url" to "${original.lines[0].episodes[0].name}${'$'}$base/master.m3u8"
                ))))
                "/master.m3u8" -> """
                    #EXTM3U
                    #EXT-X-I-FRAME-STREAM-INF:BANDWIDTH=800000,RESOLUTION=3840x2160,URI="trick.m3u8"
                    #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
                    hd.m3u8
                """.trimIndent()
                else -> ""
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("offline fixture")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            activity.findViewById<View>(R.id.btnPlayerSources).performClick()
            val dialog = field("optionsDialog").get(activity) as android.app.Dialog
            val content = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
            val list = content.getChildAt(1) as ListView
            fun labels() = (0 until list.count).map { list.getItemAtPosition(it).toString() }
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (labels().none { it.contains("候选源 · 抽测有响应 · 720p") } && System.nanoTime() < end) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10L)
            }
            assertTrue(labels().toString(), labels().any { it.contains("候选源 · 抽测有响应 · 720p") })
            assertEquals(original, field("detail").get(activity))
            assertEquals(42_000L, position)
        } finally {
            (field("qualityProbeJob").get(activity) as? kotlinx.coroutines.Job)?.cancel()
            CmsApi.testClient = lastClient
            Prefs.saveSources(before)
        }
    }

    @Test fun resolutionsStayVisibleDuringSwitchAndAfterSignedUrlsRefresh() {
        val original = field("detail").get(activity) as MovieDetail
        val alternative = movie.copy(vodId = "alternate", sourceKey = "hd", sourceName = "高清源")
        val episode = Episode("第1集", "https://fixture.invalid/high.m3u8?token=first")
        val loaded = MovieDetail(alternative, listOf(PlayLine("HD", listOf(episode))))
        val target = PlaybackTarget(loaded, 0, 0)
        field("group").set(activity, MovieGroup(movie, listOf(movie, alternative)))
        field("qualityTargets").set(activity, listOf(target))
        call("rememberQuality", episode.url, PlaybackQuality(1920, 1080, 300_000))
        call("playResolvedTarget", target, position, true)
        playbackState = Player.STATE_BUFFERING
        field("scannedFor").set(activity, target)
        field("qualityScannedAt").setLong(activity, SystemClock.elapsedRealtime())
        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val column = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        assertTrue((column.getChildAt(1) as ListView).getItemAtPosition(0).toString().endsWith("当前 · 正在识别"))
        dialog.dismiss()

        val rotatedUrl = episode.copy(url = "https://fixture.invalid/high.m3u8?token=second")
        val refreshed = loaded.copy(lines = listOf(PlayLine("HD", listOf(rotatedUrl))))
        val newTarget = PlaybackTarget(refreshed, 0, 0)
        field("detail").set(activity, original)
        field("qualityTargets").set(activity, listOf(newTarget))
        field("scannedFor").set(activity, PlaybackTarget(original, 0, 0))
        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        val reopened = field("optionsDialog").get(activity) as android.app.Dialog
        val reopenedColumn = reopened.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
        val rows = reopenedColumn.getChildAt(1) as ListView
        assertTrue((0 until rows.count).any { rows.getItemAtPosition(it).toString() == "片源 · 高清源 · 1080p" })
    }

    @Test fun measuredUpgradeWaitsForTheSourceMenuToCloseAndContinuesAtTheLatestPosition() {
        ReflectionHelpers.setField(activity, "mFinished", false)
        seekable = true
        val hd = Format.Builder().setSampleMimeType("video/avc").setWidth(1920).setHeight(1080).build()
        tracks = Tracks(listOf(Tracks.Group(TrackGroup(hd), false,
            intArrayOf(C.FORMAT_HANDLED), booleanArrayOf(true))))
        val original = field("detail").get(activity) as MovieDetail
        val alternate = movie.copy(vodId = "hd", sourceKey = "other", sourceName = "高清")
        val targetEpisode = Episode("第1集", "https://fixture.invalid/hd.m3u8")
        val better = MovieDetail(alternate, listOf(PlayLine("高清", listOf(targetEpisode))))
        field("group").set(activity, MovieGroup(movie, listOf(movie, alternate)))
        field("qualityTargets").set(activity, listOf(PlaybackTarget(better, 0, 0)))
        call("rememberQuality", targetEpisode.url, PlaybackQuality(1920, 1080, 300_000))
        field("scannedFor").set(activity, PlaybackTarget(original, 0, 0))
        field("qualityScannedAt").setLong(activity, SystemClock.elapsedRealtime())

        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        call("tryQualityUpgrade")
        assertEquals(original, field("detail").get(activity))
        assertFalse(field("qualityChecked").getBoolean(activity))
        (field("optionsDialog").get(activity) as android.app.Dialog).dismiss()
        shadowOf(Looper.getMainLooper()).idle()
        position = 61_000L
        call("tryQualityUpgrade")
        assertEquals(better, field("detail").get(activity))
        assertEquals(61_000L, position)
        assertTrue(field("qualityChecked").getBoolean(activity))
        assertTrue(call("restoreSourceBeforeUpgrade", true) == true)
        call("tryQualityUpgrade")
        assertEquals(original, field("detail").get(activity))
    }

    private fun skipEditorViews(): Pair<android.app.Dialog, List<View>> {
        activity.findViewById<View>(R.id.btnPlayerSkip).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        fun descendants(view: View): List<View> = listOf(view) + if (view is ViewGroup)
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) } else emptyList()
        return dialog to descendants(dialog.findViewById(android.R.id.content))
    }

    @Test fun skipSlidersRestoreExactValuesPreviewAndSave() {
        Prefs.saveSkipTimes(movie, 63, 91)
        val (_, views) = skipEditorViews()
        val sliders = views.filterIsInstance<SeekBar>()
        assertEquals(2, sliders.size)
        assertTrue("不再出现秒数输入框", views.none { it is EditText })
        assertEquals(listOf(63, 91), sliders.map { it.progress })
        assertTrue(views.filterIsInstance<TextView>().any { it.text.toString() == "1 分 3 秒" })
        sliders[0].progress = 60
        sliders[1].progress = 90
        assertTrue(views.filterIsInstance<TextView>().any { it.text.toString() == "1 分 30 秒" })
        assertEquals("拖动只预览，保存前不改配置", 63 to 91, Prefs.skipTimes(movie))
        views.filterIsInstance<TextView>().first { it.text.toString() == "保存" }.performClick()
        assertEquals(60 to 90, Prefs.skipTimes(movie))
        assertEquals(60_000L, position)
    }

    @Test fun skipSlidersDismissWithoutSavingAndZeroDisables() {
        Prefs.saveSkipTimes(movie, 120, 90)
        val (dialog, firstViews) = skipEditorViews()
        firstViews.filterIsInstance<SeekBar>().forEach { it.progress = 0 }
        dialog.dismiss()
        assertEquals(120 to 90, Prefs.skipTimes(movie))
        val (_, secondViews) = skipEditorViews()
        val sliders = secondViews.filterIsInstance<SeekBar>()
        assertEquals(listOf(120, 90), sliders.map { it.progress })
        sliders.forEach { it.progress = 0 }
        assertEquals(2, secondViews.filterIsInstance<TextView>().count { it.text.toString() == "关闭" })
        secondViews.filterIsInstance<TextView>().first { it.text.toString() == "保存" }.performClick()
        assertEquals(0 to 0, Prefs.skipTimes(movie))
        assertEquals(42_000L, position)
    }

    @Test fun skipSlidersNudgeWithinBounds() {
        Prefs.saveSkipTimes(movie, 599, 2)
        val (_, views) = skipEditorViews()
        views.first { it.contentDescription == "跳过片头增加5秒" }.performClick()
        views.first { it.contentDescription == "跳过片尾减少5秒" }.performClick()
        val sliders = views.filterIsInstance<SeekBar>()
        assertEquals(listOf(600, 0), sliders.map { it.progress })
        views.first { it.contentDescription == "跳过片头增加5秒" }.performClick()
        views.first { it.contentDescription == "跳过片尾减少5秒" }.performClick()
        assertEquals(listOf(600, 0), sliders.map { it.progress })
        views.filterIsInstance<TextView>().first { it.text.toString() == "保存" }.performClick()
        assertEquals(600 to 0, Prefs.skipTimes(movie))
    }

    @Test fun roundPlayerIconsKeepTheirSlotsAndSwitchBothLockStates() {
        call("setFullscreen", true)
        val icons = mapOf(
            R.id.btnSleepTimer to R.drawable.ic_player_sleep,
            R.id.btnPictureInPicture to R.drawable.ic_player_pip,
            R.id.btnStretch to R.drawable.ic_stretch,
            R.id.btnRotatePlayer to R.drawable.ic_player_rotate,
            R.id.btnPlayerLock to R.drawable.ic_player_unlock,
            R.id.btnPlayerPrev to R.drawable.ic_player_prev,
            R.id.btnPlayerNext to R.drawable.ic_player_next
        )
        for ((id, res) in icons) {
            val button = activity.findViewById<ImageButton>(id)
            assertEquals(res, shadowOf(button.drawable).createdFromResId)
            assertEquals(activity.dp(48), button.layoutParams.width)
            assertEquals(activity.dp(48), button.layoutParams.height)
            assertFalse(button.contentDescription.isNullOrBlank())
        }
        val lock = activity.findViewById<ImageButton>(R.id.btnPlayerLock)
        assertEquals("锁定屏幕", lock.contentDescription.toString())
        assertTrue(lock.performClick())
        assertEquals(R.drawable.ic_player_lock, shadowOf(lock.drawable).createdFromResId)
        assertEquals("解锁屏幕", lock.contentDescription.toString())
        assertTrue(lock.performClick())
        assertEquals(R.drawable.ic_player_unlock, shadowOf(lock.drawable).createdFromResId)
        assertEquals("锁定屏幕", lock.contentDescription.toString())
    }

    @Test fun roundPreviousNextAndRotateControlsStillActOnTheCurrentPlayer() {
        val prev = activity.findViewById<ImageButton>(R.id.btnPlayerPrev)
        val next = activity.findViewById<ImageButton>(R.id.btnPlayerNext)
        assertTrue(next.performClick())
        assertEquals(1, field("episodeIndex").getInt(activity))
        assertFalse(next.isEnabled)
        assertTrue(prev.isEnabled)
        assertTrue(prev.performClick())
        assertEquals(0, field("episodeIndex").getInt(activity))
        assertFalse(prev.isEnabled)
        assertTrue(next.isEnabled)
        call("setFullscreen", true)
        assertTrue(activity.findViewById<View>(R.id.btnRotatePlayer).performClick())
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT, field("manualOrientation").get(activity))
    }

    @Test
    @Config(qualifiers = "w360dp-h780dp-port-xxhdpi")
    fun compactPlayerOffersRatioSelectionAndUnsupportedPipFeedback() {
        shadowOf(activity.packageManager).setSystemFeature(
            android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE, false
        )
        call("setFullscreen", true)
        call("updatePlayerChrome", true)
        fun choices(): ListView {
            val dialog = field("optionsDialog").get(activity) as android.app.Dialog
            val column = dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout
            return column.getChildAt(1) as ListView
        }
        fun open(label: String) {
            assertTrue(activity.findViewById<View>(R.id.btnPlayerMore).performClick())
            val options = choices()
            val index = (0 until options.count).single { options.getItemAtPosition(it) == label }
            assertTrue(options.performItemClick(null, index, index.toLong()))
        }
        open("画面比例")
        val ratios = choices()
        val ratio = (0 until ratios.count).single { ratios.getItemAtPosition(it).toString().startsWith("4:3\n") }
        assertTrue(ratios.performItemClick(null, ratio, ratio.toLong()))
        assertEquals("画面比例：4:3", activity.findViewById<View>(R.id.btnStretch).contentDescription.toString())
        assertTrue(field("fullscreen").getBoolean(activity))
        open("画中画")
        assertEquals("此设备不支持画中画", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
    }

    @Test fun lockButtonTapTogglesVisibility() {
        call("setFullscreen", true)
        val button = activity.findViewById<View>(R.id.btnPlayerLock)
        val videoBox = activity.findViewById<PlayerGestureLayout>(R.id.videoBox)
        button.performClick()
        assertEquals(View.VISIBLE, button.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(3_001, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, button.visibility)
        call("updatePlayerChrome", true)
        assertEquals("播放器回调不能重新显示锁图标", View.GONE, button.visibility)
        videoBox.listener!!.onLockedTap()
        assertEquals(View.VISIBLE, button.visibility)
        assertTrue(videoBox.gesturesLocked)
        assertFalse((field("playerView").get(activity) as androidx.media3.ui.PlayerView).useController)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.fullscreenHeader).visibility)
        shadowOf(Looper.getMainLooper()).idleFor(2_000, TimeUnit.MILLISECONDS)
        videoBox.listener!!.onLockedTap()
        assertEquals("轻点应立即隐藏锁图标", View.GONE, button.visibility)
        videoBox.listener!!.onLockedTap()
        assertEquals("再次轻点应重新显示并启动计时", View.VISIBLE, button.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(2_000, TimeUnit.MILLISECONDS)
        assertEquals(View.VISIBLE, button.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(1_001, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, button.visibility)
        assertEquals(42_000L, position)
        assertTrue(playing)
    }

    @Test fun lockButtonUnlockAndFullscreenExitCancelTimeout() {
        call("setFullscreen", true)
        val button = activity.findViewById<View>(R.id.btnPlayerLock)
        button.performClick()
        shadowOf(Looper.getMainLooper()).idleFor(1_000, TimeUnit.MILLISECONDS)
        button.performClick()
        shadowOf(Looper.getMainLooper()).idleFor(3_001, TimeUnit.MILLISECONDS)
        assertFalse(activity.findViewById<PlayerGestureLayout>(R.id.videoBox).gesturesLocked)
        assertEquals("旧计时不能隐藏已解锁的控件", View.VISIBLE, button.visibility)
        button.performClick()
        call("setFullscreen", false)
        shadowOf(Looper.getMainLooper()).idleFor(3_001, TimeUnit.MILLISECONDS)
        assertFalse(activity.findViewById<PlayerGestureLayout>(R.id.videoBox).gesturesLocked)
        assertEquals(View.GONE, button.visibility)
    }

    @Test fun lockButtonPauseResumeKeepsLockAndRestartsTimeout() {
        controller.start().resume()
        call("setFullscreen", true)
        val button = activity.findViewById<View>(R.id.btnPlayerLock)
        button.performClick()
        controller.pause()
        assertEquals(View.GONE, button.visibility)
        assertFalse((field("lockHideJob").get(activity) as kotlinx.coroutines.Job).isActive)
        controller.resume()
        assertTrue(activity.findViewById<PlayerGestureLayout>(R.id.videoBox).gesturesLocked)
        assertEquals(View.VISIBLE, button.visibility)
        shadowOf(Looper.getMainLooper()).idleFor(3_001, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, button.visibility)
    }

    @Test fun lockDisablesControlsAndSleepAtEpisodeEndSuppressesAutoNext() {
        call("setFullscreen", true)
        activity.findViewById<View>(R.id.btnPlayerLock).performClick()
        assertTrue(activity.findViewById<PlayerGestureLayout>(R.id.videoBox).gesturesLocked)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.fullscreenHeader).visibility)
        call("handleBack")
        assertFalse(activity.findViewById<PlayerGestureLayout>(R.id.videoBox).gesturesLocked)
        assertTrue(field("fullscreen").getBoolean(activity))
        activity.findViewById<View>(R.id.btnSleepTimer).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val column = (dialog.findViewById<android.view.ViewGroup>(android.R.id.content)).getChildAt(0) as LinearLayout
        val list = column.getChildAt(1) as ListView
        list.performItemClick(null, 4, 4)
        assertTrue(field("stopAtEpisodeEnd").getBoolean(activity))
        val timer = activity.findViewById<ImageButton>(R.id.btnSleepTimer)
        assertEquals(activity.getColor(R.color.gold), timer.imageTintList?.defaultColor)
        assertEquals(R.drawable.ic_player_sleep, shadowOf(timer.drawable).createdFromResId)
        field("skipOutroSeconds").setInt(activity, 30)
        position = 280_000L
        call("applySegmentSkip")
        assertFalse(playing)
        assertEquals(0, field("episodeIndex").getInt(activity))
    }
    @Test
    @Config(qualifiers = "w360dp-h780dp-port-xxhdpi")
    fun portraitFullscreenKeepsTitleSpaceAndOffersOverflow() {
        call("setFullscreen", true)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.btnPlayerMore).visibility)
        assertEquals(View.GONE, activity.findViewById<View>(R.id.btnSleepTimer).visibility)
        // 替身未绑定到 PlayerView，显式模拟控制层显示回调。
        call("updatePlayerChrome", true)
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        root.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2340, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 1080, 2340)
        assertTrue("竖屏标题宽度=" + activity.findViewById<View>(R.id.tvFullscreenEpisode).width, activity.findViewById<View>(R.id.tvFullscreenEpisode).width >= 300)
        activity.findViewById<View>(R.id.btnPlayerMore).performClick()
        assertNotNull(field("optionsDialog").get(activity))
    }

    @Test
    @Config(qualifiers = "sw800dp-w1200dp-h800dp-land-xhdpi")
    fun tabletLandscapeKeepsVideoAndEpisodesVisibleAcrossFullscreenAndResize() {
        val root = activity.findViewById<LinearLayout>(R.id.playerRoot)
        val video = root.findViewById<View>(R.id.videoBox)
        val episodes = root.findViewById<View>(R.id.detailScroll)
        layoutPlayer(root, 1200, 800)
        assertEquals(video.right, episodes.left)
        assertTrue(video.width > episodes.width && episodes.height > 0)

        call("setFullscreen", true)
        layoutPlayer(root, 1200, 800)
        assertEquals(View.GONE, episodes.visibility)
        assertEquals(root.width, video.width)
        assertEquals(root.height, video.height)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)

        call("setFullscreen", false)
        layoutPlayer(root, 410, 800)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        assertEquals(View.VISIBLE, episodes.visibility)
        assertTrue(episodes.height > 0)
        assertEquals(video.bottom, episodes.top)
        assertSame(video, root.findViewById<View>(R.id.videoBox))
    }

    @Test
    @Config(qualifiers = "sw800dp-w800dp-h1200dp-port-xhdpi")
    fun tabletPortraitKeepsWidescreenVideoAndExposesFullscreenShortcuts() {
        val root = activity.findViewById<LinearLayout>(R.id.playerRoot)
        val video = root.findViewById<View>(R.id.videoBox)
        val episodes = root.findViewById<View>(R.id.detailScroll)
        layoutPlayer(root, 800, 1200)
        assertEquals(video.width * 9 / 16, video.height)
        assertEquals(video.bottom, episodes.top)
        assertTrue(episodes.height > 0)

        call("setFullscreen", true)
        assertEquals(View.GONE, root.findViewById<View>(R.id.btnPlayerMore).visibility)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.btnSleepTimer).visibility)
        assertEquals(View.VISIBLE, root.findViewById<View>(R.id.btnFullscreenDownload).visibility)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        root.findViewById<View>(R.id.btnSleepTimer).performClick()
        val options = field("optionsDialog").get(activity) as android.app.Dialog
        assertEquals(activity.dp(480), options.window!!.attributes.width)
    }

    @Test
    @Config(qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch-dpad")
    fun televisionDpadPausesAndSeeksWithoutTouchControls() {
        val root = activity.findViewById<LinearLayout>(R.id.playerRoot)
        val playerView = root.findViewById<PlayerView>(R.id.playerView)
        playerView.setControllerAnimationEnabled(false)
        call("setFullscreen", true)
        layoutPlayer(root, 960, 540)
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        assertEquals(View.GONE, root.findViewById<View>(R.id.btnRotatePlayer).visibility)
        assertEquals(View.GONE, root.findViewById<View>(R.id.btnPlayerLock).visibility)
        assertTrue(root.findViewById<View>(R.id.btnPlayerSources).isFocusable)
        assertNotNull(root.findViewById<View>(R.id.btnPlayerSources).foreground)

        playerView.hideController()
        assertTrue(remoteKey(KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(playing)
        assertTrue(playerView.isControllerFullyVisible)
        assertEquals(42_000L, position)

        seekable = true
        playerView.hideController()
        assertTrue(remoteKey(KeyEvent.KEYCODE_DPAD_RIGHT))
        assertEquals(52_000L, position)
        assertFalse(playing)
        assertTrue(playerView.isControllerFullyVisible)
    }

    private fun remoteKey(keyCode: Int): Boolean {
        val handled = activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        return activity.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode)) && handled
    }

    private fun layoutPlayer(root: View, widthDp: Int, heightDp: Int) {
        val width = activity.dp(widthDp)
        val height = activity.dp(heightDp)
        repeat(2) {
            root.measure(
                View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
            )
            root.layout(0, 0, width, height)
        }
    }

    @Test fun draggingTimelineShowsPreviewAndHidesItOnRelease() {
        val playerView = activity.findViewById<AspectPlayerView>(R.id.playerView)
        playerView.setControllerAnimationEnabled(false)
        val preview = playerView.findViewById<View>(R.id.scrubPreview)
        val time = playerView.findViewById<TextView>(R.id.tvScrubPreview)
        val thumb = playerView.findViewById<android.widget.ImageView>(R.id.ivScrubThumb)
        val bar = playerView.findViewById<DefaultTimeBar>(androidx.media3.ui.R.id.exo_progress)
        assertEquals("未拖动时预览必须隐藏", View.GONE, preview.visibility)

        // 直接触发 Media3 的 scrub 回调，等价于按住进度条拖动。
        // 注意：listeners 里第一个是 Media3 自己的 ComponentListener，必须按类名取我们注册的那个。
        val listeners = ReflectionHelpers.getField<CopyOnWriteArraySet<*>>(bar, "listeners")
        val scrub = listeners.first { it.javaClass.name.contains("bindScrubPreview") } as TimeBar.OnScrubListener

        scrub.onScrubStart(bar, 120_000L)
        assertEquals(View.VISIBLE, preview.visibility)
        assertEquals("02:00", time.text.toString())
        // 抓不到帧时（未缓冲/失败）缩略图保持隐藏，只显示时间文本。
        assertEquals(View.GONE, thumb.visibility)

        // 控制层必须处于显示状态并完成布局，进度条和预览才有真实宽度可供定位。
        playerView.showController()
        layoutPlayer(activity.findViewById(R.id.playerRoot), 891, 411)
        scrub.onScrubMove(bar, 240_000L)
        assertEquals("04:00", time.text.toString())
        assertTrue("预览应随滑块右移", preview.translationX > 0f)
        val maxLeft = (playerView.width - preview.width - activity.dp(8)).toFloat()
        assertTrue("预览不得越出右边界", preview.translationX <= maxLeft)
        assertTrue("预览应抬到进度条上方", preview.translationY < 0f)
        val visualTop = preview.top + preview.translationY
        assertTrue("预览顶部不得飞出播放器上沿: visualTop=$visualTop", visualTop >= 0f)

        scrub.onScrubStop(bar, 240_000L, false)
        assertEquals(View.GONE, preview.visibility)
        assertEquals(View.GONE, thumb.visibility)
        // 预览只是叠加监听，Media3 自己的 seek 提交不受影响。
        assertEquals(42_000L, position)
    }

    @Test fun scrubPreviewDisplaysDecodedThumbnailAndWorksInFullscreenGesture() {
        val playerView = activity.findViewById<AspectPlayerView>(R.id.playerView)
        playerView.setControllerAnimationEnabled(false)
        val preview = playerView.findViewById<View>(R.id.scrubPreview)
        val time = playerView.findViewById<TextView>(R.id.tvScrubPreview)
        val thumb = playerView.findViewById<android.widget.ImageView>(R.id.ivScrubThumb)
        val sampleBitmap = android.graphics.Bitmap.createBitmap(240, 135, android.graphics.Bitmap.Config.ARGB_8888)

        playerView.bindScrubPreview(
            preview = preview,
            thumb = thumb,
            time = time,
            formatTime = { ms -> "%02d:%02d".format(ms / 60_000L, (ms / 1_000L) % 60L) },
            durationMs = { 600_000L },
            onCachedThumb = { bucket -> if (bucket == 120_000L) sampleBitmap else null },
            onThumb = { sampleBitmap }
        )
        playerView.showController()
        layoutPlayer(activity.findViewById(R.id.playerRoot), 891, 411)

        // 全屏横滑触发 showTimelinePreview 时也应弹出缩略图与时间气泡，且处于视频区内部
        playerView.showTimelinePreview(122_000L, 600_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, preview.visibility)
        assertEquals(View.VISIBLE, thumb.visibility)
        assertNotNull(thumb.drawable)
        assertEquals("02:02", time.text.toString())
        assertTrue("预览应保留在视频可视区域内", preview.top + preview.translationY >= 0f)

        assertTrue(playerView.hideTimelinePreview())
        assertEquals(View.GONE, preview.visibility)
        assertEquals(View.GONE, thumb.visibility)
        assertNull(thumb.drawable)

        // 验证 TextureView 实时回调路径与首尾节流队列：
        // 拖动时首帧立即触发；抓帧期间继续滑动不打断当前解码，而是排队追最新落点（跳过中间过期桶）
        val mediaFrame = playerView.findViewById<View>(R.id.scrubMediaFrame)
        val loading = playerView.findViewById<View>(R.id.scrubLoading)
        val sampleBitmap2 = android.graphics.Bitmap.createBitmap(240, 135, android.graphics.Bitmap.Config.ARGB_8888)
        var ended = false
        val requestedBuckets = mutableListOf<Long>()
        val callbacks = mutableMapOf<Long, (android.graphics.Bitmap?, Boolean) -> Unit>()
        playerView.bindScrubPreview(
            preview = preview,
            thumb = thumb,
            time = time,
            formatTime = { ms -> "%02d:%02d".format(ms / 60_000L, (ms / 1_000L) % 60L) },
            durationMs = { 600_000L },
            mediaFrame = mediaFrame,
            loading = loading,
            canShowMedia = { true },
            onRequestThumb = { bucket, cb ->
                requestedBuckets += bucket
                callbacks[bucket] = cb
            },
            onScrubEnd = { ended = true }
        )
        playerView.showTimelinePreview(180_000L, 600_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, mediaFrame.visibility)
        assertEquals(View.VISIBLE, loading.visibility)
        assertEquals(listOf(180_000L), requestedBuckets)

        // 首帧解码未完成前连续滑过 240s -> 300s：不打断 180s，只排队最新落点 300s
        playerView.showTimelinePreview(240_000L, 600_000L)
        playerView.showTimelinePreview(300_000L, 600_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf(180_000L), requestedBuckets)

        // 180s 帧返回后应先展示并立刻追最新落点 300s（旧帧降透明并保持加载态提示刷新中）
        callbacks.getValue(180_000L).invoke(sampleBitmap, true)
        assertEquals(listOf(180_000L, 300_000L), requestedBuckets)
        assertEquals(View.VISIBLE, thumb.visibility)
        assertTrue("追帧期间旧图应半透明提示正在刷新", thumb.alpha < 1f)
        assertEquals(View.VISIBLE, loading.visibility)

        // 300s 帧返回后恢复清晰并隐藏加载圈
        callbacks.getValue(300_000L).invoke(sampleBitmap2, true)
        assertEquals(View.GONE, loading.visibility)
        assertEquals(1f, thumb.alpha, 0.001f)
        assertEquals(View.VISIBLE, thumb.visibility)

        assertTrue(playerView.hideTimelinePreview())
        assertTrue(ended)
        assertEquals(View.GONE, mediaFrame.visibility)

        // 验证时间桶量化规则（4s / 8s / 10s）
        assertEquals(120_000L, com.yuanyuan.movie.ui.FrameThumbnailer.bucketOf(123_999L, 600_000L))
        assertEquals(120_000L, com.yuanyuan.movie.ui.FrameThumbnailer.bucketOf(127_999L, 3_600_000L))
        assertEquals(120_000L, com.yuanyuan.movie.ui.FrameThumbnailer.bucketOf(129_999L, 7_200_000L))

        // 验证 PTS 校验：远距离跳转拒绝旧帧残留，接受新目标关键帧与非零 PTS 偏移，允许同 GOP 微调
        assertFalse(
            com.yuanyuan.movie.ui.FrameThumbnailer.matchesTargetPts(
                ptsMs = 600_500L,
                targetBucketMs = 2_880_000L,
                ptsOffsetMs = 0L,
                lastCapturedPtsMs = 600_000L,
                lastCapturedBucketMs = 600_000L
            )
        )
        assertTrue(
            com.yuanyuan.movie.ui.FrameThumbnailer.matchesTargetPts(
                ptsMs = 2_874_000L,
                targetBucketMs = 2_880_000L,
                ptsOffsetMs = 0L,
                lastCapturedPtsMs = 600_000L,
                lastCapturedBucketMs = 600_000L
            )
        )
        assertTrue(
            com.yuanyuan.movie.ui.FrameThumbnailer.matchesTargetPts(
                ptsMs = 3_885_000L,
                targetBucketMs = 2_880_000L,
                ptsOffsetMs = 1_000_000L,
                lastCapturedPtsMs = 1_600_000L,
                lastCapturedBucketMs = 600_000L
            )
        )
        assertTrue(
            com.yuanyuan.movie.ui.FrameThumbnailer.matchesTargetPts(
                ptsMs = 300_000L,
                targetBucketMs = 304_000L,
                ptsOffsetMs = 0L,
                lastCapturedPtsMs = 300_000L,
                lastCapturedBucketMs = 300_000L
            )
        )
    }

    @Test fun scrubTextureCoverBlocksStaleFramesAcrossSessions() {
        val playerView = activity.findViewById<AspectPlayerView>(R.id.playerView)
        val preview = playerView.findViewById<View>(R.id.scrubPreview)
        val thumb = playerView.findViewById<android.widget.ImageView>(R.id.ivScrubThumb)
        val time = playerView.findViewById<TextView>(R.id.tvScrubPreview)
        val mediaFrame = playerView.findViewById<View>(R.id.scrubMediaFrame)
        val loading = playerView.findViewById<View>(R.id.scrubLoading)
        val cover = playerView.findViewById<View>(R.id.scrubTextureCover)
        val callbacks = mutableMapOf<Long, (android.graphics.Bitmap?, Boolean) -> Unit>()

        playerView.bindScrubPreview(
            preview = preview,
            thumb = thumb,
            time = time,
            formatTime = { ms -> "%02d:%02d".format(ms / 60_000L, (ms / 1_000L) % 60L) },
            durationMs = { 600_000L },
            mediaFrame = mediaFrame,
            loading = loading,
            canShowMedia = { true },
            onRequestThumb = { bucket, cb -> callbacks[bucket] = cb },
            onScrubEnd = {}
        )

        // 首次拖动未返回帧前，不透明遮罩必须保持 VISIBLE 挡住底层 TextureView 的旧帧残留
        playerView.showTimelinePreview(120_000L, 600_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, cover.visibility)
        assertEquals(View.GONE, thumb.visibility)

        // 实时帧回退路径（无 bitmap 但 renderedLive=true）允许露出 TextureView
        callbacks.getValue(120_000L).invoke(null, true)
        assertEquals(View.GONE, cover.visibility)

        // 松手结束拖动后，遮罩必须重新复位为 VISIBLE，避免下一次拖动前透出旧帧
        assertTrue(playerView.hideTimelinePreview())
        assertEquals(View.VISIBLE, cover.visibility)

        // 第二次拖动收到新鲜 bitmap 时，遮罩依旧盖住 TextureView 而仅显示 ivScrubThumb
        playerView.showTimelinePreview(360_000L, 600_000L)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.VISIBLE, cover.visibility)
        val freshBitmap = android.graphics.Bitmap.createBitmap(160, 90, android.graphics.Bitmap.Config.ARGB_8888)
        callbacks.getValue(360_000L).invoke(freshBitmap, true)
        assertEquals(View.VISIBLE, cover.visibility)
        assertEquals(View.VISIBLE, thumb.visibility)
        assertEquals(View.GONE, loading.visibility)
    }

    @Test fun sourceMenuSortsByFluencyThenResolutionThenLatencyAndSinksFailedSources() {
        val original = field("detail").get(activity) as MovieDetail
        val slowHd = movie.copy(vodId = "s1", sourceKey = "slow-hd", sourceName = "慢速1080源")
        val fast720 = movie.copy(vodId = "s2", sourceKey = "fast-720", sourceName = "流畅720源")
        val fast1080Slow = movie.copy(vodId = "s3", sourceKey = "fast-1080-b", sourceName = "次快1080源")
        val fast1080Best = movie.copy(vodId = "s4", sourceKey = "fast-1080-a", sourceName = "最快1080源")
        val deadSrc = movie.copy(vodId = "s5", sourceKey = "dead-src", sourceName = "冷却异常源")

        fun targetFor(m: Movie, url: String) = PlaybackTarget(
            MovieDetail(m, listOf(PlayLine("主线", listOf(Episode("第1集", url))))), 0, 0
        )
        val tSlow = targetFor(slowHd, "https://fixture.invalid/slow1080.m3u8")
        val t720 = targetFor(fast720, "https://fixture.invalid/fast720.m3u8")
        val t1080b = targetFor(fast1080Slow, "https://fixture.invalid/fast1080b.m3u8")
        val t1080a = targetFor(fast1080Best, "https://fixture.invalid/fast1080a.m3u8")

        field("group").set(activity, MovieGroup(movie, listOf(movie, slowHd, fast720, deadSrc, fast1080Slow, fast1080Best)))
        field("scannedFor").set(activity, PlaybackTarget(original, 0, 0))
        field("qualityScannedAt").setLong(activity, SystemClock.elapsedRealtime())
        field("qualityTargets").set(activity, listOf(tSlow, t720, t1080b, t1080a))

        @Suppress("UNCHECKED_CAST")
        val sizes = field("sourceQualities").get(activity) as MutableMap<String, PlaybackQuality>
        sizes[tSlow.episode.url] = PlaybackQuality(1920, 1080, 300_000, latencyMs = 2_200, throughputBps = 900_000)
        sizes[t720.episode.url] = PlaybackQuality(1280, 720, 300_000, latencyMs = 140, throughputBps = 2_000_000)
        sizes[t1080b.episode.url] = PlaybackQuality(1920, 1080, 300_000, latencyMs = 340, throughputBps = 1_600_000)
        sizes[t1080a.episode.url] = PlaybackQuality(1920, 1080, 300_000, latencyMs = 160, throughputBps = 2_100_000)

        @Suppress("UNCHECKED_CAST")
        val failedMap = field("sessionFailedSources").get(activity) as MutableMap<String, Long>
        failedMap[deadSrc.sourceKey] = SystemClock.elapsedRealtime()

        activity.findViewById<View>(R.id.btnPlayerSources).performClick()
        val dialog = field("optionsDialog").get(activity) as android.app.Dialog
        val list = (dialog.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as LinearLayout).getChildAt(1) as ListView
        val sourceRows = (0 until list.count).map { list.getItemAtPosition(it).toString() }.filter { it.startsWith("片源 · ") }

        assertEquals(
            listOf(
                "片源 · 最快1080源 · 1080p · 160ms · 采样 2.10 MB/s",
                "片源 · 次快1080源 · 1080p · 340ms · 采样 1.60 MB/s",
                "片源 · 流畅720源 · 720p · 140ms · 采样 2.00 MB/s",
                "片源 · 慢速1080源 · 1080p · 2.2s · 较慢 · 采样 0.90 MB/s",
                "片源 · 冷却异常源 · 近期播放失败"
            ),
            sourceRows
        )
        dialog.dismiss()
    }

    @Test fun frequentStutterRestoresOriginalAfterUpgradeAndOtherwiseSwitchesToFastestSmoothSource() {
        val original = field("detail").get(activity) as MovieDetail
        val slowUpgraded = movie.copy(vodId = "hd-slow", sourceKey = "hd-slow", sourceName = "卡顿高清源")
        val fastAlt = movie.copy(vodId = "fast-alt", sourceKey = "fast-alt", sourceName = "极速流畅源")
        val upgradedDetail = MovieDetail(slowUpgraded, listOf(PlayLine("主线", listOf(Episode("第1集", "https://fixture.invalid/slow.m3u8")))))
        val fastDetail = MovieDetail(fastAlt, listOf(PlayLine("主线", listOf(Episode("第1集", "https://fixture.invalid/fast.m3u8")))))

        // 场景 1：自动升画质后的高清源频繁卡顿 -> 立即退回原流畅片源
        field("detail").set(activity, upgradedDetail)
        field("sourceBeforeUpgrade").set(activity, PlaybackTarget(original, 0, 0))
        call("handleFrequentStutter")
        assertEquals(original, field("detail").get(activity))
        assertNull(field("sourceBeforeUpgrade").get(activity))

        // 场景 2：普通播放频繁卡顿且已有预探测的流畅源 -> 直接秒切至流畅源并保留进度
        val fastTarget = PlaybackTarget(fastDetail, 0, 0)
        field("group").set(activity, MovieGroup(movie, listOf(movie, fastAlt)))
        field("qualityTargets").set(activity, listOf(fastTarget))
        @Suppress("UNCHECKED_CAST")
        val sizes = field("sourceQualities").get(activity) as MutableMap<String, PlaybackQuality>
        sizes[fastTarget.episode.url] = PlaybackQuality(1920, 1080, 300_000, latencyMs = 150, throughputBps = 2_000_000)
        position = 65_000L
        call("handleFrequentStutter")
        assertEquals(fastDetail, field("detail").get(activity))
        assertEquals(65_000L, position)
    }
}
