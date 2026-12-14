package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Bitmap
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.databinding.ViewPlayerScrubPreviewBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 进度条拖动缩略图控制器：封装预览气泡绑定、关键帧按需渲染与稳定播放后的静默预热。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerScrubThumbController(
    context: Context,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private var scrubBinding: ViewPlayerScrubPreviewBinding?,
    private val playerProvider: () -> ExoPlayer?,
    private val isFinished: () -> Boolean,
    private val isInPip: () -> Boolean,
    private val isMainPlayerStarving: () -> Boolean
) {
    private val appContext = context.applicationContext
    private var frameThumbnailer: FrameThumbnailer? = null
    private var prewarmJob: Job? = null

    fun bind(playerView: AspectPlayerView) {
        val sb = scrubBinding ?: return
        playerView.bindScrubPreview(
            preview = sb.scrubPreview,
            thumb = sb.ivScrubThumb,
            time = sb.tvScrubPreview,
            formatTime = PlayerState::formatTime,
            durationMs = { playerProvider()?.duration?.takeIf { it > 0L } ?: 0L },
            // 投屏期间本机已停止取流，拖动进度条要把目标位置转发给电视。
            onCommit = { position -> if (state.interruptedByCast != null) CastManager.seek(position) },
            mediaFrame = sb.scrubMediaFrame,
            loading = sb.scrubLoading,
            canShowMedia = { playerProvider() != null && state.interruptedByCast == null && scrubMediaKey() != null },
            onCachedThumb = ::cachedScrubThumbnail,
            onRequestThumb = ::requestScrubThumbnail,
            onScrubEnd = { frameThumbnailer?.pausePending() }
        )
    }

    fun scrubMediaKey(): String? {
        state.offlineRequest?.let { return "offline:${it.id}" }
        val episode = state.currentEpisodes().getOrNull(state.episodeIndex) ?: return null
        return episode.url.takeIf { it.isNotBlank() }
    }

    private fun cachedScrubThumbnail(bucketMs: Long): Bitmap? {
        if (state.interruptedByCast != null) return null
        val key = scrubMediaKey() ?: return null
        return frameThumbnailer?.cached(key, bucketMs)
    }

    /** 通过预览气泡内的 TextureView 实时渲染目标时间桶的关键帧，支持任意进度与离线缓存。 */
    private fun requestScrubThumbnail(bucketMs: Long, onResult: (Bitmap?, Boolean) -> Unit) {
        if (playerProvider() == null || state.interruptedByCast != null) {
            onResult(null, false)
            return
        }
        val offline = state.offlineRequest
        val key = scrubMediaKey()
        val mediaItem = offline?.toMediaItem() ?: state.currentEpisodes().getOrNull(state.episodeIndex)?.mediaItem()
        val textureView = scrubBinding?.scrubTextureView
        if (key == null || mediaItem == null || textureView == null) {
            onResult(null, false)
            return
        }
        val thumbnailer = frameThumbnailer ?: FrameThumbnailer(appContext, textureView).also { frameThumbnailer = it }
        val dataSource = if (offline != null) OfflineDownloads.cacheOnly(appContext) else null
        thumbnailer.requestFrame(key, mediaItem, bucketMs, offlineDataSource = dataSource) { _, bitmap, renderedLive ->
            onResult(bitmap, renderedLive)
        }
    }

    /** 主流稳定播放 2.5 秒且缓冲余量充足后静默预热缩略图清单，避免在慢源上抢占首播带宽。 */
    fun scheduleThumbnailPrewarm() {
        if (state.interruptedByCast != null || isInPip()) return
        val key = scrubMediaKey() ?: return
        val offline = state.offlineRequest
        val mediaItem = offline?.toMediaItem() ?: state.currentEpisodes().getOrNull(state.episodeIndex)?.mediaItem() ?: return
        prewarmJob?.cancel()
        prewarmJob = scope.launch {
            delay(2_500L)
            if (isFinished() || state.inBackground || state.interruptedByCast != null) return@launch
            val player = playerProvider() ?: return@launch
            if (player.playbackState != Player.STATE_READY || isMainPlayerStarving()) return@launch
            val textureView = scrubBinding?.scrubTextureView ?: return@launch
            val thumbnailer = frameThumbnailer ?: FrameThumbnailer(appContext, textureView).also { frameThumbnailer = it }
            val dataSource = if (offline != null) OfflineDownloads.cacheOnly(appContext) else null
            thumbnailer.prewarm(key, mediaItem, offlineDataSource = dataSource)
        }
    }

    fun reset() {
        prewarmJob?.cancel()
        frameThumbnailer?.reset()
    }

    fun release() {
        prewarmJob?.cancel()
        prewarmJob = null
        frameThumbnailer?.release()
        frameThumbnailer = null
        scrubBinding = null
    }
}
