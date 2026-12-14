package com.yuanyuan.movie.ui

import android.view.WindowManager.LayoutParams
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * 播放器缓冲/错误状态浮层、续播提示、中央播放按钮与屏幕常亮控制器。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerStatusOverlayController(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val television: Boolean,
    private val playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    private val onFallbackLine: () -> Unit,
    private val onRestoreRollbackTarget: (Boolean, String) -> Boolean,
    private val onHandleSlowBufferingOnWorkingSource: () -> Unit,
    private val onRetryPlayback: () -> Unit,
    private val onNextSourceClick: () -> Unit
) {
    private var bufferingJob: Job? = null
    private var resumeHintJob: Job? = null

    fun bindStatusActions() {
        binding.btnRetryPlayback.setOnClickListener { onRetryPlayback() }
        binding.btnNextSource.setOnClickListener { onNextSourceClick() }
    }

    fun updateCenterPlay() {
        // 暂停回调仍会在窗口退出期间到达，维持离场前的按钮状态。
        if (activityRef.get()?.isFinishing != false) return
        val player = playerProvider() ?: return
        binding.btnCenterPlay.isVisible = !television && !state.locked && !isInPip() && !binding.playbackStatus.isVisible &&
            !binding.playerView.isShowingTimelinePreview &&
            (player.playbackState == Player.STATE_ENDED ||
                (!player.playWhenReady && player.playbackState == Player.STATE_READY))
    }

    /** 从观看历史恢复时提示续播位置，并给出「从头播放」入口。 */
    fun showResumeHint(positionMs: Long) {
        val act = activityRef.get() ?: return
        if (isInPip() || act.isFinishing || act.isDestroyed) return
        resumeHintJob?.cancel()
        val hint = binding.resumeHint
        binding.tvResumeHint.text = "已从 ${PlayerState.formatTime(positionMs)} 继续播放"
        binding.btnRestartPlayback.setOnClickListener {
            resumeHintJob?.cancel()
            hint.isVisible = false
            playerProvider()?.apply {
                seekTo(0L)
                play()
            }
        }
        hint.isVisible = true
        hint.alpha = 1f
        resumeHintJob = scope.launch {
            delay(4_000)
            hint.animate().alpha(0f).setDuration(160).withEndAction {
                hint.isVisible = false
                hint.alpha = 1f
            }.start()
        }
    }

    fun hideResumeHint() {
        resumeHintJob?.cancel()
        binding.resumeHint.isVisible = false
    }

    fun showPlaybackStatus(text: String, busy: Boolean, actions: Boolean = false) {
        if (isInPip()) {
            binding.playbackStatus.isVisible = false
            return
        }
        binding.playbackStatus.isVisible = true
        binding.tvPlaybackStatus.text = text
        binding.playbackProgress.isVisible = busy
        binding.btnRetryPlayback.text = "重试播放"
        binding.btnRetryPlayback.isVisible = actions
        binding.btnNextSource.isVisible = actions && state.offlineRequest == null
        if (television && actions) binding.btnRetryPlayback.requestFocus()
        updateCenterPlay()
    }

    fun updatePlaybackStatus(playbackState: Int, onCancelSlowBufferingProbe: () -> Unit) {
        bufferingJob?.cancel()
        when (playbackState) {
            Player.STATE_READY -> {
                state.recovering = false
                state.playbackFailed = false
                state.playbackErrorMessage = null
                binding.playbackStatus.isVisible = false
                if (state.stutterProbeReason == PlayerState.StutterProbeReason.SLOW_BUFFERING) {
                    onCancelSlowBufferingProbe()
                }
            }
            Player.STATE_BUFFERING -> {
                showPlaybackStatus(if (state.recovering) "正在恢复播放进度…" else "正在缓冲…", busy = true)
                bufferingJob = scope.launch {
                    delay(10_000)
                    val player = playerProvider() ?: return@launch
                    if (player.playbackState == Player.STATE_BUFFERING && !state.switchingSource) {
                        if (state.offlineRequest == null && player.playWhenReady && state.interruptedByCast == null) {
                            if (onRestoreRollbackTarget(false, "缓冲超时")) return@launch
                            if (state.hasPlayedCurrentTarget) {
                                onHandleSlowBufferingOnWorkingSource()
                            } else {
                                onFallbackLine()
                            }
                        } else {
                            val tip = if (state.offlineRequest != null) "正在读取离线缓存，可重试"
                            else "网络较慢，可重试或更换线路"
                            showPlaybackStatus(tip, busy = true, actions = true)
                        }
                    }
                }
            }
            Player.STATE_ENDED -> binding.playbackStatus.isVisible = false
        }
    }

    fun showPlaybackFailure() {
        state.playbackFailed = true
        state.pendingSwitchToast = null
        bufferingJob?.cancel()
        showPlaybackStatus(state.playbackErrorMessage ?: "暂时无法播放，进度已保留", busy = false, actions = true)
    }

    fun cancelBufferingJob() {
        bufferingJob?.cancel()
    }

    fun updateKeepScreenOn() {
        val act = activityRef.get() ?: return
        val player = playerProvider()
        val keepScreenOn = player != null && !state.inBackground && !state.pipRequested && !isInPip() &&
            player.playWhenReady && player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
        val flag = LayoutParams.FLAG_KEEP_SCREEN_ON
        if ((act.window.attributes.flags and flag != 0) != keepScreenOn) {
            act.window.setFlags(if (keepScreenOn) flag else 0, flag)
        }
    }

    fun release() {
        bufferingJob?.cancel()
        bufferingJob = null
        resumeHintJob?.cancel()
        resumeHintJob = null
        binding.resumeHint.animate().cancel()
    }
}
