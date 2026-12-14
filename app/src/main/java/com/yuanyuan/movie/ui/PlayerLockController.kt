package com.yuanyuan.movie.ui

import androidx.core.view.isVisible
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 播放器锁屏控制器：管理防误触锁定、锁图标自动隐藏计时以及前后台切换恢复。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerLockController(
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val isInPip: () -> Boolean,
    private val onUpdatePlayerChrome: (Boolean) -> Unit
) {
    private var lockHideJob: Job? = null

    fun setPlayerLocked(value: Boolean) {
        lockHideJob?.cancel()
        state.locked = value
        binding.videoBox.gesturesLocked = value
        binding.playerView.useController = !value && !isInPip()
        binding.btnPlayerLock.apply {
            setImageResource(if (value) R.drawable.ic_player_lock else R.drawable.ic_player_unlock)
            contentDescription = if (value) "解锁屏幕" else "锁定屏幕"
        }
        if (value) binding.playerView.hideController() else binding.playerView.showController()
        onUpdatePlayerChrome(!value)
        if (value) showLockedControl()
    }

    fun showLockedControl() {
        if (!state.locked || !state.fullscreen || state.inBackground || isInPip()) return
        binding.btnPlayerLock.isVisible = true
        lockHideJob?.cancel()
        lockHideJob = scope.launch {
            delay(3_000L)
            binding.btnPlayerLock.isVisible = false
        }
    }

    fun toggleLockedControl() {
        if (binding.btnPlayerLock.isVisible) {
            lockHideJob?.cancel()
            binding.btnPlayerLock.isVisible = false
        } else {
            showLockedControl()
        }
    }

    fun onPauseHideLock() {
        lockHideJob?.cancel()
        if (state.locked) binding.btnPlayerLock.isVisible = false
    }

    fun release() {
        lockHideJob?.cancel()
        lockHideJob = null
    }
}
