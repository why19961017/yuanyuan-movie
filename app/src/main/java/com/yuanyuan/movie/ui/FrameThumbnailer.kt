package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.video.VideoFrameMetadataListener
import com.yuanyuan.movie.data.CmsApi
import kotlin.math.abs

/**
 * 拖动进度条时的 YouTube 风格视频帧缩略图渲染器。
 *
 * 关键保障：
 * 1. 通过 VideoFrameMetadataListener 校验每一帧的真实解码时间戳（兼容非零 PTS 基准），
 *    只有目标时间桶对应的新帧真正渲染到 TextureView 后才截屏入缓存，杜绝旧帧污染新时间点；
 * 2. 独占 TextureView.SurfaceTextureListener 并手动绑定 Surface(surfaceTexture)，
 *    避免 setVideoTextureView 覆盖帧更新回调；
 * 3. 50ms 极低起播缓冲 + CLOSEST_SYNC 关键帧跳转 + 最低码率优先 + 自动软解兜底。
 */
@UnstableApi
internal class FrameThumbnailer(
    private val context: Context,
    private val textureView: TextureView
) {
    companion object {
        private const val THUMB_WIDTH = 240
        private const val THUMB_HEIGHT = 135
        private const val FRAME_TIMEOUT_MS = 4_500L
        private const val MAX_CACHE = 48
        /** HLS 关键帧间隔通常 4~10 秒，允许 ±25 秒 GOP 容差，同时彻底拦住跨分钟旧帧。 */
        private const val PTS_TOLERANCE_MS = 25_000L

        /**
         * 将拖动位置量化到时间桶：
         * 20 分钟内每 4 秒一桶，60 分钟内每 8 秒一桶，更长影片每 10 秒一桶。
         */
        internal fun bucketOf(positionMs: Long, durationMs: Long): Long {
            val pos = positionMs.coerceAtLeast(0L)
            val step = when {
                durationMs <= 20 * 60_000L -> 4_000L
                durationMs <= 60 * 60_000L -> 8_000L
                else -> 10_000L
            }
            val bucket = (pos / step) * step
            return if (durationMs > 0L) bucket.coerceIn(0L, (durationMs - 500L).coerceAtLeast(0L)) else bucket
        }

        internal fun matchesTargetPts(
            ptsMs: Long,
            targetBucketMs: Long,
            ptsOffsetMs: Long?,
            lastCapturedPtsMs: Long?,
            lastCapturedBucketMs: Long?
        ): Boolean {
            val adjustedMs = if (ptsOffsetMs != null) ptsMs - ptsOffsetMs else ptsMs
            // 若本次目标与上次截帧位置相距较远，严格拒绝仍停留在上次截帧时间戳附近的残留帧
            if (lastCapturedPtsMs != null && lastCapturedBucketMs != null &&
                abs(targetBucketMs - lastCapturedBucketMs) > PTS_TOLERANCE_MS &&
                abs(ptsMs - lastCapturedPtsMs) <= 2_500L
            ) {
                return false
            }
            if (ptsOffsetMs != null) {
                return abs(adjustedMs - targetBucketMs) <= PTS_TOLERANCE_MS
            }
            return true
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var playerOfflineMode: Boolean? = null
    private var boundSurface: Surface? = null
    private var currentKey: String? = null

    @Volatile private var requestToken = 0
    @Volatile private var activeToken = 0
    @Volatile private var activeBucketMs = -1L
    @Volatile private var matchedToken = 0
    @Volatile private var matchedPtsMs: Long = C.TIME_UNSET
    @Volatile private var ptsOffsetMs: Long? = null
    @Volatile private var lastCapturedPtsMs: Long? = null
    @Volatile private var lastCapturedBucketMs: Long? = null

    private var activeKey: String? = null
    private var videoW = 0
    private var videoH = 0
    private var onFrameReady: ((Long, Bitmap?, Boolean) -> Unit)? = null
    private var timeoutRunnable: Runnable? = null

    private val cache = object : LinkedHashMap<Long, Bitmap>(MAX_CACHE + 8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Bitmap>?): Boolean = size > MAX_CACHE
    }

    private val frameMetadataListener = VideoFrameMetadataListener { presentationTimeUs, _, _: Format, _: MediaFormat? ->
        val token = activeToken
        if (token == 0 || matchedToken == token) return@VideoFrameMetadataListener
        val targetBucket = activeBucketMs
        if (targetBucket < 0L) return@VideoFrameMetadataListener
        val ptsMs = presentationTimeUs / 1_000L
        if (matchesTargetPts(ptsMs, targetBucket, ptsOffsetMs, lastCapturedPtsMs, lastCapturedBucketMs)) {
            if (ptsOffsetMs == null) {
                ptsOffsetMs = ptsMs - targetBucket
            }
            matchedPtsMs = ptsMs
            matchedToken = token
        }
    }

    private val surfaceListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            attachSurface(surface)
            applyCenterCrop(width, height)
            if (activeToken != 0) player?.playWhenReady = true
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            applyCenterCrop(width, height)
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            detachSurface()
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            captureIfMatched()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                videoW = videoSize.width
                videoH = videoSize.height
                applyCenterCrop(textureView.width, textureView.height)
            }
        }

        override fun onRenderedFirstFrame() {
            if (activeToken != 0 && matchedToken == activeToken) {
                captureIfMatched()
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            failPending()
        }
    }

    init {
        textureView.surfaceTextureListener = surfaceListener
    }

    fun cached(key: String, bucketMs: Long): Bitmap? =
        if (currentKey != key) null else cache[bucketMs]

    /**
     * 主播放器稳定起播后静默预热清单（不自动解码播流），显著缩短首次拖动缩略图冷启动时间。
     */
    fun prewarm(
        key: String,
        mediaItem: MediaItem,
        offlineDataSource: DataSource.Factory? = null
    ) {
        if (activeToken != 0) return
        val isOffline = offlineDataSource != null
        if (currentKey == key && player != null && playerOfflineMode == isOffline &&
            player?.playbackState != Player.STATE_IDLE
        ) return
        if (player != null && playerOfflineMode != isOffline) {
            releasePlayerOnly()
        }
        val localPlayer = ensurePlayer(offlineDataSource)
        if (currentKey != key) {
            currentKey = key
            cache.clear()
            ptsOffsetMs = null
            lastCapturedPtsMs = null
            lastCapturedBucketMs = null
            videoW = 0
            videoH = 0
        }
        localPlayer.playWhenReady = false
        localPlayer.setMediaItem(mediaItem, 0L)
        localPlayer.prepare()
    }

    fun requestFrame(
        key: String,
        mediaItem: MediaItem,
        bucketMs: Long,
        offlineDataSource: DataSource.Factory? = null,
        onResult: (bucketMs: Long, bitmap: Bitmap?, renderedLive: Boolean) -> Unit
    ) {
        cached(key, bucketMs)?.let { hit ->
            onResult(bucketMs, hit, false)
            return
        }
        cancelTimeout()
        val isOffline = offlineDataSource != null
        if (player != null && playerOfflineMode != isOffline) {
            releasePlayerOnly()
        }
        val localPlayer = ensurePlayer(offlineDataSource)
        if (boundSurface == null && textureView.isAvailable) {
            textureView.surfaceTexture?.let(::attachSurface)
        } else {
            boundSurface?.let(localPlayer::setVideoSurface)
        }

        val switched = currentKey != key
        if (switched) {
            currentKey = key
            cache.clear()
            ptsOffsetMs = null
            lastCapturedPtsMs = null
            lastCapturedBucketMs = null
            videoW = 0
            videoH = 0
        }

        // 先暂停旧播放，再切 token 发起新 seek，避免旧帧在 seek 前抢跑命中。
        localPlayer.playWhenReady = false
        val token = ++requestToken
        activeKey = key
        activeBucketMs = bucketMs
        matchedToken = 0
        matchedPtsMs = C.TIME_UNSET
        onFrameReady = onResult
        activeToken = token

        val timeout = Runnable { failPending(token) }
        timeoutRunnable = timeout
        mainHandler.postDelayed(timeout, FRAME_TIMEOUT_MS)

        if (switched || localPlayer.playbackState == Player.STATE_IDLE) {
            localPlayer.setMediaItem(mediaItem, bucketMs.coerceAtLeast(0L))
            localPlayer.prepare()
        } else {
            localPlayer.seekTo(bucketMs.coerceAtLeast(0L))
        }
        localPlayer.playWhenReady = true
    }

    fun pausePending() {
        cancelTimeout()
        activeToken = 0
        activeKey = null
        activeBucketMs = -1L
        matchedToken = 0
        matchedPtsMs = C.TIME_UNSET
        onFrameReady = null
        player?.playWhenReady = false
    }

    /** 切换剧集或片源时清空旧缩略图缓存，避免上一集画面串到新剧集。 */
    fun reset() {
        pausePending()
        currentKey = null
        ptsOffsetMs = null
        lastCapturedPtsMs = null
        lastCapturedBucketMs = null
        cache.clear()
        videoW = 0
        videoH = 0
        runCatching {
            player?.stop()
            player?.clearMediaItems()
        }
    }

    fun release() {
        pausePending()
        currentKey = null
        ptsOffsetMs = null
        lastCapturedPtsMs = null
        lastCapturedBucketMs = null
        cache.clear()
        textureView.surfaceTextureListener = null
        releasePlayerOnly()
        detachSurface()
    }

    private fun attachSurface(st: SurfaceTexture) {
        detachSurface()
        val surface = Surface(st)
        boundSurface = surface
        player?.setVideoSurface(surface)
    }

    private fun detachSurface() {
        val old = boundSurface ?: return
        boundSurface = null
        runCatching { player?.clearVideoSurface(old) }
        runCatching { old.release() }
    }

    private fun applyCenterCrop(viewW: Int, viewH: Int) {
        if (viewW <= 0 || viewH <= 0 || videoW <= 0 || videoH <= 0) return
        val viewRatio = viewW.toFloat() / viewH
        val videoRatio = videoW.toFloat() / videoH
        val scaleX: Float
        val scaleY: Float
        if (videoRatio > viewRatio) {
            scaleX = videoRatio / viewRatio
            scaleY = 1f
        } else {
            scaleX = 1f
            scaleY = viewRatio / videoRatio
        }
        val matrix = Matrix()
        matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
        textureView.setTransform(matrix)
    }

    private fun captureIfMatched() {
        val token = activeToken
        if (token == 0 || matchedToken != token || !textureView.isAvailable) return
        val bucket = activeBucketMs
        val key = activeKey ?: return
        val pts = matchedPtsMs
        val callback = onFrameReady

        cancelTimeout()
        activeToken = 0
        activeKey = null
        activeBucketMs = -1L
        matchedToken = 0
        matchedPtsMs = C.TIME_UNSET
        onFrameReady = null
        player?.playWhenReady = false

        val bmp = runCatching { textureView.getBitmap(THUMB_WIDTH, THUMB_HEIGHT) }.getOrNull()
        if (bmp != null && currentKey == key) {
            cache[bucket] = bmp
            if (pts != C.TIME_UNSET) lastCapturedPtsMs = pts
            lastCapturedBucketMs = bucket
        }
        callback?.invoke(bucket, bmp, true)
    }

    private fun failPending(expectedToken: Int = activeToken) {
        if (expectedToken == 0 || activeToken != expectedToken) return
        val bucket = activeBucketMs
        val callback = onFrameReady
        cancelTimeout()
        activeToken = 0
        activeKey = null
        activeBucketMs = -1L
        matchedToken = 0
        matchedPtsMs = C.TIME_UNSET
        onFrameReady = null
        player?.playWhenReady = false
        callback?.invoke(bucket, null, false)
    }

    private fun cancelTimeout() {
        timeoutRunnable?.let(mainHandler::removeCallbacks)
        timeoutRunnable = null
    }

    private fun ensurePlayer(offlineDataSource: DataSource.Factory?): ExoPlayer {
        player?.let { return it }
        val factory: DataSource.Factory = offlineDataSource ?: DefaultHttpDataSource.Factory()
            .setUserAgent(CmsApi.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(3_000)
            .setReadTimeoutMs(3_000)
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(1_000, 2_000, 50, 50)
            .build()
        val renderers = DefaultRenderersFactory(context.applicationContext)
            .setEnableDecoderFallback(true)
        playerOfflineMode = offlineDataSource != null
        return ExoPlayer.Builder(context.applicationContext, renderers)
            .setLoadControl(loadControl)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .build()
            .apply {
                setSeekParameters(SeekParameters.CLOSEST_SYNC)
                trackSelectionParameters = trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                    .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                    .setForceLowestBitrate(true)
                    .build()
                volume = 0f
                playWhenReady = false
                addListener(playerListener)
                setVideoFrameMetadataListener(frameMetadataListener)
                boundSurface?.let(::setVideoSurface)
            }
            .also { player = it }
    }

    private fun releasePlayerOnly() {
        runCatching {
            player?.removeListener(playerListener)
            player?.clearVideoFrameMetadataListener(frameMetadataListener)
            boundSurface?.let { player?.clearVideoSurface(it) }
            player?.release()
        }
        player = null
        playerOfflineMode = null
    }
}
