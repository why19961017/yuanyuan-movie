package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Color
import android.media.AudioManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.common.C
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * 播放器手势与浮层提示控制器：处理亮度/音量/进度滑动、双击快进退、长按倍速锁定及对应 HUD 提示。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerGestureController(
    activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    private val onUpdatePlayerChrome: (Boolean) -> Unit,
    private val onToggleLockedControl: () -> Unit,
    private val onUpdateSpeedLabels: () -> Unit,
    private val onTogglePlayPause: () -> Unit
) {
    private val activityRef = WeakReference(activity)
    private val appContext = activity.applicationContext
    private val audioManager by lazy { appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var gestureHideJob: Job? = null
    private var doubleTapHintJob: Job? = null
    private var brightnessGesture = false
    private var gestureStartLevel = 0f

    fun setupGestures() {
        binding.videoBox.listener = object : PlayerGestureLayout.Listener {
            override fun currentPositionMs(): Long =
                playerProvider()?.currentPosition?.coerceAtLeast(0L) ?: 0L

            override fun durationMs(): Long {
                val player = playerProvider() ?: return 0L
                val duration = player.duration
                return if (duration == C.TIME_UNSET || duration <= 0L) 0L else duration
            }

            override fun isPlaying(): Boolean = playerProvider()?.isPlaying == true

            override fun onSeekStart() {
                hideGestureOverlayNow()
                if (state.fullscreen && !isInPip()) {
                    binding.playerView.showTimelinePreview(currentPositionMs(), durationMs())
                    onUpdatePlayerChrome(true)
                } else {
                    binding.playerView.hideController()
                }
            }

            override fun onSeekPreview(targetMs: Long, durationMs: Long, deltaMs: Long) {
                if (binding.playerView.isShowingTimelinePreview) {
                    binding.playerView.showTimelinePreview(targetMs, durationMs)
                } else {
                    showSeekOverlay(targetMs, durationMs, deltaMs)
                }
            }

            override fun onGestureCancelled() {
                if (binding.playerView.hideTimelinePreview()) onUpdatePlayerChrome(false)
                hideGestureOverlayNow()
            }

            override fun onLockedTap() = onToggleLockedControl()

            override fun onVerticalStart(brightness: Boolean) {
                brightnessGesture = brightness
                gestureStartLevel = if (brightness) currentBrightness() else {
                    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max
                }
                binding.playerView.hideController()
            }

            override fun onVerticalMove(delta: Float) {
                val level = (gestureStartLevel + delta).coerceIn(0f, 1f)
                if (brightnessGesture) {
                    setPlaybackBrightness(level)
                    showLevelOverlay("亮度", (level * 100).roundToInt())
                } else {
                    val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                    val requested = (level * max).roundToInt().coerceIn(0, max)
                    if (!audioManager.isVolumeFixed) runCatching {
                        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, requested, 0)
                    }
                    val actual = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
                    showLevelOverlay(
                        if (audioManager.isVolumeFixed) "设备音量固定" else "音量",
                        (actual * 100f / max).roundToInt()
                    )
                }
            }

            override fun onVerticalEnd() = hideGestureOverlaySoon(500)

            override fun onSeekCommit(targetMs: Long) {
                playerProvider()?.seekTo(targetMs)
                if (binding.playerView.hideTimelinePreview()) onUpdatePlayerChrome(false) else hideGestureOverlaySoon(650)
            }

            override fun isSpeedLocked() = state.gestureSpeed == PlayerGestureLayout.BOOST_SPEED

            override fun onSpeedStart(speed: Float) {
                val player = playerProvider() ?: return
                binding.playerView.hideController()
                state.speedBeforeBoost = player.playbackParameters.speed
                player.setPlaybackSpeed(speed)
                showSpeedOverlay("${PlayerState.formatSpeed(speed)} · 下拖锁定")
            }

            override fun onSpeedLock() {
                state.gestureSpeed = PlayerGestureLayout.BOOST_SPEED
                state.speedBeforeBoost = null
                onUpdateSpeedLabels()
                showSpeedOverlay("${PlayerState.formatSpeed(state.selectedSpeed)} 已锁定")
            }

            override fun onSpeedUnlock() {
                val player = playerProvider() ?: return
                binding.playerView.hideController()
                state.gestureSpeed = 1f
                player.setPlaybackSpeed(1f)
                onUpdateSpeedLabels()
                showSpeedOverlay(PlayerState.formatSpeed(1f))
            }

            override fun onSpeedEnd() {
                val previous = state.speedBeforeBoost
                state.speedBeforeBoost = null
                if (previous != null) {
                    playerProvider()?.setPlaybackSpeed(previous)
                    hideGestureOverlayNow()
                } else {
                    hideGestureOverlaySoon(500)
                }
            }

            override fun onDoubleTap(deltaMs: Long, x: Float) {
                val player = playerProvider() ?: return
                if (deltaMs == 0L) {
                    onTogglePlayPause()
                    return
                }
                val duration = player.duration.takeIf { it != C.TIME_UNSET && it > 0L }
                val target = (player.currentPosition + deltaMs).coerceIn(0L, duration ?: Long.MAX_VALUE)
                player.seekTo(target)
                showDoubleTapHint(deltaMs)
            }
        }
    }

    fun currentBrightness(): Float {
        val act = activityRef.get() ?: return 0.5f
        val custom = act.window.attributes.screenBrightness
        return if (custom >= 0f) custom else {
            Settings.System.getInt(act.contentResolver, Settings.System.SCREEN_BRIGHTNESS, 128) / 255f
        }.coerceIn(0.02f, 1f)
    }

    fun setPlaybackBrightness(level: Float) {
        val act = activityRef.get() ?: return
        act.window.attributes = act.window.attributes.apply { screenBrightness = level.coerceIn(0.02f, 1f) }
    }

    private fun showDoubleTapHint(deltaMs: Long) {
        val hint = binding.tvDoubleTapHint
        val ctx = hint.context
        doubleTapHintJob?.cancel()
        hint.animate().cancel()
        hint.text = if (deltaMs < 0) "快退 10 秒" else "快进 10 秒"
        (hint.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            if (deltaMs < 0) {
                lp.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                lp.marginStart = ctx.dp(20)
                lp.marginEnd = 0
            } else {
                lp.gravity = Gravity.END or Gravity.CENTER_VERTICAL
                lp.marginStart = 0
                lp.marginEnd = ctx.dp(20)
            }
            hint.layoutParams = lp
        }
        hint.alpha = 1f
        hint.visibility = View.VISIBLE
        doubleTapHintJob = scope.launch {
            delay(650)
            hint.animate().alpha(0f).setDuration(140).withEndAction {
                hint.visibility = View.GONE
                hint.alpha = 1f
            }.start()
        }
    }

    private fun showSeekOverlay(targetMs: Long, durationMs: Long, deltaMs: Long) {
        val overlay = binding.gestureOverlay
        val ctx = overlay.context
        gestureHideJob?.cancel()
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.visibility = View.VISIBLE
        overlay.setBackgroundResource(R.drawable.bg_player_gesture)
        overlay.setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(14))
        // 速度浮层曾经把容器移到顶部，进度浮层必须归位到画面中央。
        (overlay.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.CENTER
            lp.topMargin = 0
            overlay.layoutParams = lp
        }
        binding.tvGestureTitle.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        binding.tvGestureTitle.textSize = 16f
        binding.tvGestureTitle.text = PlayerState.formatTime(targetMs)
        binding.tvGestureTime.visibility = View.VISIBLE
        binding.tvGestureTime.text = if (deltaMs >= 0) {
            "快进 ${PlayerState.formatTime(deltaMs)} · ${PlayerState.formatTime(targetMs)} / ${PlayerState.formatTime(durationMs)}"
        } else {
            "快退 ${PlayerState.formatTime(-deltaMs)} · ${PlayerState.formatTime(targetMs)} / ${PlayerState.formatTime(durationMs)}"
        }
        binding.gestureProgress.visibility = View.VISIBLE
        binding.gestureProgress.progress = ((targetMs * 1000L) / durationMs.coerceAtLeast(1L)).toInt()
    }

    private fun showSpeedOverlay(label: String) {
        val overlay = binding.gestureOverlay
        val ctx = overlay.context
        gestureHideJob?.cancel()
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.visibility = View.VISIBLE
        // 倍速只显示顶部一个小字，不放在画面正中遮挡内容；没有黑框/背景。
        overlay.setBackgroundResource(0)
        overlay.setPadding(0, 0, 0, 0)
        (overlay.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            lp.topMargin = state.safeTop + ctx.dp(6)
            overlay.layoutParams = lp
        }
        binding.tvGestureTitle.textSize = 16f
        binding.tvGestureTitle.setShadowLayer(4f, 0f, 1f, Color.BLACK)
        binding.tvGestureTitle.text = label
        binding.tvGestureTime.visibility = View.GONE
        binding.gestureProgress.visibility = View.GONE
    }

    private fun showLevelOverlay(label: String, percent: Int) {
        val overlay = binding.gestureOverlay
        val ctx = overlay.context
        gestureHideJob?.cancel()
        overlay.animate().cancel()
        overlay.alpha = 1f
        overlay.isVisible = true
        overlay.setBackgroundResource(R.drawable.bg_player_gesture)
        overlay.setPadding(ctx.dp(20), ctx.dp(14), ctx.dp(20), ctx.dp(14))
        overlay.layoutParams = (overlay.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = Gravity.CENTER
            topMargin = 0
        }
        binding.tvGestureTitle.textSize = 16f
        binding.tvGestureTitle.text = label + "  " + percent + "%"
        binding.tvGestureTime.isVisible = false
        binding.gestureProgress.isVisible = true
        binding.gestureProgress.progress = percent * 10
    }

    /** 松手时立即移除浮层：不排队、不淡出、不延迟。 */
    fun hideGestureOverlayNow() {
        gestureHideJob?.cancel()
        binding.gestureOverlay.animate().cancel()
        binding.gestureOverlay.alpha = 1f
        binding.gestureOverlay.visibility = View.GONE
    }

    private fun hideGestureOverlaySoon(delayMs: Long) {
        gestureHideJob?.cancel()
        gestureHideJob = scope.launch {
            delay(delayMs)
            val overlay = binding.gestureOverlay
            if (overlay.visibility != View.VISIBLE) return@launch
            overlay.animate().alpha(0f).setDuration(140).withEndAction {
                if (overlay.alpha == 0f) {
                    overlay.visibility = View.GONE
                    overlay.alpha = 1f
                }
            }.start()
        }
    }

    fun cancelActiveGesture() {
        binding.videoBox.cancelActiveGesture()
    }

    fun release() {
        gestureHideJob?.cancel()
        gestureHideJob = null
        doubleTapHintJob?.cancel()
        doubleTapHintJob = null
        binding.gestureOverlay.animate().cancel()
        binding.tvDoubleTapHint.animate().cancel()
        binding.videoBox.listener = null
        activityRef.clear()
    }
}
