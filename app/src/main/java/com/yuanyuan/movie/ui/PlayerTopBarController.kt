package com.yuanyuan.movie.ui

import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.BatteryManager
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import java.lang.ref.WeakReference

/**
 * 播放器顶栏、全屏标题栏、锁屏入口与电量展示控制器。
 */
internal class PlayerTopBarController(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val television: Boolean,
    private val isPipSupported: () -> Boolean,
    private val onShowSleepTimer: () -> Unit,
    private val onStartPip: () -> Unit,
    private val onShowCastSheet: () -> Unit,
    private val onShowScaleModePicker: () -> Unit,
    private val onOpenDownloadPicker: () -> Unit,
    private val onShowPlayerOptions: (String, List<String>, (Int) -> Unit) -> Unit,
    private val onUpdateSleepIndicator: () -> Unit,
    private val onSetPlayerLocked: (Boolean) -> Unit,
    private val onApplyFullscreenLayout: () -> Unit,
    private val onUpdateSpeedLabels: () -> Unit
) {
    fun setupTopBarControls() {
        for (view in listOf<View>(binding.btnDownloadLocal, binding.btnFullscreenDownload)) {
            view.isVisible = state.offlineRequest == null
            view.tvFocus()
            view.setOnClickListener { onOpenDownloadPicker() }
        }
        binding.btnPlayerMore.setOnClickListener {
            val host = activityRef.get() ?: return@setOnClickListener
            val actions = buildList<Pair<String, () -> Unit>> {
                add("定时暂停" to onShowSleepTimer)
                add("画中画" to onStartPip)
                add("投屏" to onShowCastSheet)
                add("画面比例" to onShowScaleModePicker)
                if (state.offlineRequest == null) add(host.getString(R.string.download_local) to onOpenDownloadPicker)
            }
            onShowPlayerOptions("更多播放功能", actions.map { it.first }) { index ->
                actions.getOrNull(index)?.second?.invoke()
            }
        }
        binding.tvSleepStatus.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener { onShowSleepTimer() }
        }
        onUpdateSleepIndicator()
        binding.btnPlayerLock.setOnClickListener { onSetPlayerLocked(!state.locked) }
        binding.btnFullscreenCast.setOnClickListener { onShowCastSheet() }
        binding.btnSleepTimer.setOnClickListener { onShowSleepTimer() }
        binding.btnPictureInPicture.setOnClickListener { onStartPip() }
        binding.btnPictureInPicture.isVisible = isPipSupported()
        binding.btnRotatePlayer.setOnClickListener {
            val host = activityRef.get() ?: return@setOnClickListener
            state.manualOrientation = if (host.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
            onApplyFullscreenLayout()
        }
    }

    fun updateHeader() {
        binding.tvTitle.text = state.detail.movie.name
        binding.tvTopTitle.text = state.detail.movie.name
        binding.tvMeta.text = listOfNotNull(
            state.detail.movie.releaseYear?.toString(),
            state.detail.movie.type.takeIf { it.isNotBlank() },
            state.detail.movie.sourceName.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
        val line = state.detail.lines.getOrNull(state.lineIndex)
        val friendlyLine = PlaybackFallback.friendlyLineName(
            state.detail.movie.sourceName, line?.name.orEmpty(), state.lineIndex, state.detail.lines.size
        )
        binding.btnLine.text = "片源 · $friendlyLine"
        val desc = state.detail.desc.trim()
        binding.tvPlayerDesc.text = desc
        binding.tvPlayerDesc.isVisible = desc.isNotBlank()
        onUpdateSpeedLabels()
    }

    fun updateFullscreenTitle(episodeName: String) {
        binding.tvFullscreenEpisode.text = state.detail.movie.name + " · " + episodeName
    }

    fun applyTopBarInsets(
        act: AppCompatActivity,
        left: Int,
        right: Int,
        top: Int,
        compact: Boolean
    ) {
        binding.fullscreenHeader.setPadding(act.dp(12) + left, top, act.dp(12) + right, 0)
        binding.fullscreenHeader.layoutParams = binding.fullscreenHeader.layoutParams.apply { height = act.dp(56) + top }
        binding.btnPlayerLock.layoutParams =
            (binding.btnPlayerLock.layoutParams as FrameLayout.LayoutParams).apply {
                marginStart = act.dp(12) + state.safeLeft
            }
        binding.btnRotatePlayer.isVisible = !television && !act.isInMultiWindowMode
        binding.btnPlayerMore.isVisible = compact
        binding.btnSleepTimer.isVisible = !compact
        binding.btnFullscreenCast.isVisible = !compact
        binding.btnFullscreenDownload.isVisible = !compact && state.offlineRequest == null
        binding.playerDeviceStatus.isVisible = !television && !compact
        binding.btnPictureInPicture.isVisible = !television && !compact && isPipSupported()
    }

    fun updateBatteryDisplay(act: AppCompatActivity) {
        val battery = act.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val max = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        binding.tvPlayerBattery.text = if (level >= 0 && max > 0) "${level * 100 / max}%" else ""
    }
}
