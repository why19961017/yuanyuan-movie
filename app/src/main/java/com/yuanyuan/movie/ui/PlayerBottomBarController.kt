package com.yuanyuan.movie.ui

import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import com.yuanyuan.movie.databinding.ViewPlayerActionRowBinding

/**
 * 播放器底部控制行、倍速标签、选集条与 TV 焦点注册控制器。
 */
internal class PlayerBottomBarController(
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val actionRow: ViewPlayerActionRowBinding?,
    private val bottomControls: View?,
    private val exoProgress: View?,
    private val television: Boolean,
    private val onShowPlayerOptions: (String, List<String>, (Int) -> Unit) -> Unit,
    private val onNextEpisode: () -> Unit,
    private val onPrevEpisode: () -> Unit,
    private val onShowSkipSettings: () -> Unit,
    private val onShowSourcePicker: () -> Unit,
    private val onShowSpeedPicker: () -> Unit,
    private val onShowEpisodePicker: () -> Unit,
    private val onShowScaleModePicker: () -> Unit,
    private val onShowSleepTimer: () -> Unit,
    private val onSelectEpisode: (Int) -> Unit
) {
    fun setupBottomActionRow() {
        actionRow?.btnPlayerNext?.setOnClickListener { onNextEpisode() }
        actionRow?.btnPlayerPrev?.setOnClickListener { onPrevEpisode() }
        actionRow?.btnPlayerSkip?.setOnClickListener { onShowSkipSettings() }
        actionRow?.btnPlayerSources?.setOnClickListener { onShowSourcePicker() }
        actionRow?.btnPlayerSpeed?.setOnClickListener { onShowSpeedPicker() }
        actionRow?.btnPlayerEpisodes?.setOnClickListener { onShowEpisodePicker() }
        binding.btnPlayerEpisodeOrder.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener {
                state.episodeDescending = !state.episodeDescending
                renderEpisodes()
            }
        }
        // 自定义布局仍保留 Media3 的进度/播放绑定，仅接管设置入口。
        actionRow?.exoSettings?.setOnClickListener {
            onShowPlayerOptions("播放器设置", listOf("播放倍速", "播放源与线路", "选集", "片头/片尾", "画面比例", "定时暂停")) {
                when (it) {
                    0 -> onShowSpeedPicker()
                    1 -> onShowSourcePicker()
                    2 -> onShowEpisodePicker()
                    3 -> onShowSkipSettings()
                    4 -> onShowScaleModePicker()
                    5 -> onShowSleepTimer()
                }
            }
        }
        if (television) {
            binding.btnFullscreenExit.contentDescription = "返回"
            listOf<View?>(
                binding.btnBack, binding.btnCast, binding.btnFullscreen,
                binding.btnFullscreenExit, binding.btnPlayerMore,
                binding.btnPictureInPicture, binding.btnRotatePlayer, binding.btnPlayerLock,
                binding.btnRestartPlayback,
                actionRow?.btnPlayerNext,
                actionRow?.btnPlayerPrev,
                actionRow?.btnPlayerSkip,
                actionRow?.btnPlayerSources,
                actionRow?.btnPlayerSpeed,
                actionRow?.btnPlayerEpisodes,
                actionRow?.exoSettings,
                binding.btnFullscreenCast, binding.btnSleepTimer, binding.btnStretch,
                actionRow?.exoPlayPause,
                exoProgress
            ).forEach { it?.tvFocus() }
            binding.btnRetryPlayback.tvFocus()
            binding.btnNextSource.tvFocus()
        }
        updateSpeedLabels()
    }

    fun updateSpeedLabels() {
        val speed = state.selectedSpeed
        binding.btnSpeed.text = "倍速 " + PlayerState.formatSpeed(speed)
        actionRow?.btnPlayerSpeed?.text =
            if (speed == 1f) "倍速" else PlayerState.formatSpeed(speed)
    }

    fun updateEpisodeControls(index: Int, total: Int, episodeName: String) {
        binding.tvEpisodeCount.text = "第 ${index + 1} / $total 集 · $episodeName"
        actionRow?.btnPlayerNext?.apply {
            isVisible = total > 1
            isEnabled = index + 1 < total
            alpha = if (isEnabled) 1f else 0.35f
        }
        actionRow?.btnPlayerPrev?.apply {
            isVisible = total > 1
            isEnabled = index > 0
            alpha = if (isEnabled) 1f else 0.35f
        }
        actionRow?.btnPlayerEpisodes?.isVisible = total > 1
    }

    fun renderEpisodes() {
        val episodes = state.currentEpisodes()
        val ctx = binding.btnPlayerEpisodeOrder.context
        binding.btnPlayerEpisodeOrder.isVisible = episodes.size > 1
        binding.btnPlayerEpisodeOrder.text = if (state.episodeDescending) "倒序 ⇅" else "正序 ⇅"
        binding.btnPlayerEpisodeOrder.setTextColor(ctx.getColor(if (state.episodeDescending) R.color.gold else R.color.player_chip_text))
        EpisodeChips.renderRow(binding.episodeBox, episodes, state.episodeIndex, descending = state.episodeDescending, onSelect = onSelectEpisode)
        val visualIndex = if (state.episodeDescending) (episodes.lastIndex - state.episodeIndex).coerceAtLeast(0) else state.episodeIndex
        // 让当前集尽量出现在横向选集条的可见区域，长剧集不用手动找。
        binding.episodeScroll.post {
            val current = binding.episodeBox.getChildAt(visualIndex) ?: return@post
            binding.episodeScroll.smoothScrollTo((current.left - ctx.dp(20)).coerceAtLeast(0), 0)
        }
    }

    fun updateFullscreenActionVisibility(fullscreen: Boolean, inPip: Boolean) {
        actionRow?.fullscreenActions?.isVisible = fullscreen && !inPip
        actionRow?.exoSettings?.isVisible = !fullscreen
    }

    fun applyBottomBarInsets(
        act: AppCompatActivity,
        left: Int,
        right: Int,
        bottom: Int,
        compact: Boolean,
        playerWidth: Int
    ) {
        bottomControls?.setPadding(
            act.dp(12) + if (state.fullscreen) left else 0, 0,
            act.dp(12) + if (state.fullscreen) right else 0, act.dp(4) + bottom
        )
        bottomControls?.updateLayoutParams<FrameLayout.LayoutParams> {
            height = act.dp(104) + bottom
            width = if (state.fullscreen) minOf(playerWidth, act.dp(1120)) else ViewGroup.LayoutParams.MATCH_PARENT
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        }
        actionRow?.btnPlayerSources?.isVisible = state.offlineRequest == null
        val actions = actionRow?.fullscreenActions
        actions?.layoutParams = (actions?.layoutParams as? LinearLayout.LayoutParams)?.apply {
            width = if (compact) 0 else ViewGroup.LayoutParams.WRAP_CONTENT
            weight = if (compact) 4f else 0f
        }
    }

    fun requestPlayPauseFocus() {
        actionRow?.exoPlayPause?.requestFocus()
    }

    fun requestSeekFocus() {
        exoProgress?.requestFocus()
    }
}
