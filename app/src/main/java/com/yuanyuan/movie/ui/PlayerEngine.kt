package com.yuanyuan.movie.ui

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.Prefs

/**
 * 播放器内核构建与事件监听分发：封装 ExoPlayer 参数、音频属性、首帧延迟/卡顿统计及轨道/画面回调。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object PlayerEngine {

    data class Created(val player: ExoPlayer, val listener: Player.Listener)

    fun create(
        context: Context,
        state: PlayerState,
        onUpdatePlaybackStatus: (Int) -> Unit,
        onUpdateCenterPlay: () -> Unit,
        onApplySegmentSkip: () -> Unit,
        onSavePosition: () -> Unit,
        onUpdateSleepIndicator: () -> Unit,
        onPlayNextEpisode: () -> Unit,
        onHandlePlaybackError: (PlaybackException) -> Unit,
        onCancelStutterProbe: () -> Unit,
        onToast: (String) -> Unit,
        onRememberCurrentQuality: () -> Unit,
        onHandleFrequentStutter: () -> Unit,
        onCheckBetterSource: () -> Unit,
        onScheduleThumbnailPrewarm: () -> Unit,
        onUpdateKeepScreenOn: () -> Unit,
        onApplyFullscreenLayout: () -> Unit
    ): Created {
        val appContext = context.applicationContext
        val dataSource = if (state.offlineRequest != null) {
            OfflineDownloads.cacheOnly(appContext)
        } else {
            DefaultHttpDataSource.Factory()
                .setUserAgent(CmsApi.UA)
                .setConnectTimeoutMs(5_000)
                .setReadTimeoutMs(6_000)
                .setAllowCrossProtocolRedirects(true)
        }
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20_000, 75_000, 1_500, 3_000)
            .setBackBuffer(15_000, true)
            .build()
        lateinit var player: ExoPlayer
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val now = SystemClock.elapsedRealtime()
                if (playbackState == Player.STATE_READY && state.currentStreamLatencyMs == 0L && state.currentPrepareStartedAt > 0L) {
                    state.currentStreamLatencyMs = (now - state.currentPrepareStartedAt).coerceAtLeast(1L)
                }
                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        if (state.offlineRequest == null && player.playWhenReady && state.interruptedByCast == null &&
                            !state.switchingSource && !state.inBackground
                        ) {
                            state.stutterTracker.onBufferingStart(now)
                        }
                    }
                    Player.STATE_IDLE, Player.STATE_ENDED -> state.stutterTracker.onBufferingCancel()
                }
                onUpdatePlaybackStatus(playbackState)
                onUpdateCenterPlay()
                if (playbackState == Player.STATE_READY) onApplySegmentSkip()
                state.updateSourceMenu?.invoke()
                if (playbackState == Player.STATE_ENDED) {
                    onSavePosition()
                    if (state.stopAtEpisodeEnd) {
                        state.stopAtEpisodeEnd = false
                        onUpdateSleepIndicator()
                        player.pause()
                    } else if (Prefs.autoNext && state.episodeIndex + 1 < state.currentEpisodes().size) {
                        onPlayNextEpisode()
                    }
                }
            }

            override fun onPositionDiscontinuity(
                oldPosition: Player.PositionInfo,
                newPosition: Player.PositionInfo,
                reason: Int
            ) {
                if (reason == Player.DISCONTINUITY_REASON_SEEK) {
                    state.stutterTracker.onUserSeek(SystemClock.elapsedRealtime())
                }
            }

            override fun onPlayerError(error: PlaybackException) = onHandlePlaybackError(error)

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                onUpdateCenterPlay()
                if (isPlaying) {
                    val now = SystemClock.elapsedRealtime()
                    state.hasPlayedCurrentTarget = true
                    state.restoredPlayableInCycle = false
                    state.unverifiedFallbackCount = 0
                    if (state.stutterProbeReason == PlayerState.StutterProbeReason.SLOW_BUFFERING) {
                        onCancelStutterProbe()
                    }
                    state.currentEpisodes().getOrNull(state.episodeIndex)?.let {
                        state.lastPlayableTarget = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
                    }
                    state.pendingSwitchToast?.let { msg ->
                        state.pendingSwitchToast = null
                        onToast(msg)
                    }
                    PlayerActivity.rememberWorkedSource(state.group, state.detail.movie.sourceKey)
                    state.sessionFailedSources.remove(state.detail.movie.sourceKey)
                    onRememberCurrentQuality()
                    if (state.offlineRequest == null && !state.switchingSource && state.stutterTracker.onPlaying(now)) {
                        onHandleFrequentStutter()
                        return
                    }
                    onCheckBetterSource()
                    onScheduleThumbnailPrewarm()
                } else if (!player.playWhenReady) {
                    state.stutterTracker.onBufferingCancel()
                }
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) = onUpdateCenterPlay()

            override fun onEvents(player: Player, events: Player.Events) {
                if (events.containsAny(
                        Player.EVENT_PLAYBACK_STATE_CHANGED,
                        Player.EVENT_PLAY_WHEN_READY_CHANGED,
                        Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED
                    )
                ) {
                    onUpdateKeepScreenOn()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                state.videoWidth = videoSize.width
                state.videoHeight = videoSize.height
                if (state.videoWidth > 0 && state.videoHeight > 0) {
                    state.awaitingMediaVideo = false
                    state.videoSizeTrusted = true
                    state.currentVideoResolution = resolutionLabel(state.videoWidth, state.videoHeight)
                    state.offlineRequest?.let {
                        OfflineDownloads.saveResolvedResolution(appContext, it.id, state.videoWidth, state.videoHeight)
                    }
                } else if (player.playbackState == Player.STATE_READY && !PlaybackQualityProbe.hasVideoTrack(player)) {
                    state.awaitingMediaVideo = false
                }
                onRememberCurrentQuality()
                if (state.fullscreen) onApplyFullscreenLayout()
                state.updateSourceMenu?.invoke()
                onCheckBetterSource()
            }

            override fun onTracksChanged(tracks: Tracks) {
                // 自适应换档或切轨后，旧画面的尺寸不能继续冒充当前实际画质。
                state.currentVideoResolution = null
                if (player.playbackState == Player.STATE_READY && !PlaybackQualityProbe.hasVideoTrack(player)) {
                    state.awaitingMediaVideo = false
                }
                onRememberCurrentQuality()
                state.updateSourceMenu?.invoke()
            }
        }
        player = ExoPlayer.Builder(context)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(dataSource).setLoadErrorHandlingPolicy(PlayerActivity.Companion.FastFailLoadErrorPolicy())
            )
            .build().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .setUsage(C.USAGE_MEDIA)
                        .build(),
                    true
                )
                addListener(listener)
            }
        return Created(player, listener)
    }
}
