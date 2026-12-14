package com.yuanyuan.movie.ui

import android.view.KeyEvent
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import java.lang.ref.WeakReference

/**
 * TV 遥控器按键分发与播放器返回键决策处理器。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerRemoteKeyHandler(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val television: Boolean,
    private val playerProvider: () -> ExoPlayer?,
    private val onNextEpisode: () -> Unit,
    private val onPrevEpisode: () -> Unit,
    private val onTogglePlayPause: () -> Unit,
    private val onSavePosition: () -> Unit,
    private val onSetPlayerLocked: (Boolean) -> Unit,
    private val onExitFullscreen: () -> Unit,
    private val onFocusPlayPause: () -> Unit,
    private val onFocusSeekBar: () -> Unit
) {
    fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val player = playerProvider() ?: return false
        if (!television || !state.fullscreen) return false
        // 遥控器上下集键优先处理，避免被 Media3 的媒体键分发吞掉。
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_PAGE_DOWN -> { onNextEpisode(); return true }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_PAGE_UP -> { onPrevEpisode(); return true }
            }
        }
        if (binding.playerView.dispatchMediaKeyEvent(event)) {
            binding.playerView.showController()
            return true
        }
        val key = event.keyCode
        val opening = state.remoteOpeningKey == key
        if (opening && event.action == KeyEvent.ACTION_UP) {
            state.remoteOpeningKey = KeyEvent.KEYCODE_UNKNOWN
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || binding.btnRetryPlayback.isVisible ||
            (!opening && binding.playerView.isControllerFullyVisible)
        ) return false

        val seekBy = when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> -10_000L
            KeyEvent.KEYCODE_DPAD_RIGHT -> 10_000L
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (event.repeatCount == 0) onTogglePlayPause()
                0L
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> 0L
            else -> return false
        }
        if (seekBy != 0L && player.isCurrentMediaItemSeekable && event.repeatCount % 4 == 0) {
            val end = player.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            player.seekTo((player.currentPosition + seekBy).coerceIn(0L, end))
        }
        state.remoteOpeningKey = key
        binding.playerView.showController()
        if (seekBy == 0L) onFocusPlayPause() else onFocusSeekBar()
        return true
    }

    fun handleBack() {
        val act = activityRef.get() ?: return
        if (state.locked) {
            onSetPlayerLocked(false)
            return
        }
        if (state.fullscreen && !television) {
            onExitFullscreen()
        } else {
            onSavePosition()
            act.finish()
        }
    }
}
