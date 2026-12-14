package com.yuanyuan.movie.ui

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import com.yuanyuan.movie.databinding.ViewPlayerActionRowBinding
import kotlinx.coroutines.CoroutineScope
import java.lang.ref.WeakReference

/**
 * 播放器界面壳协调器：负责全屏/分屏布局与系统栏适配，
 * 将顶栏、底部栏、状态浮层与遥控器按键分别委托给独立子控制器。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerChromeController(
    activity: AppCompatActivity,
    scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    actionRow: ViewPlayerActionRowBinding?,
    bottomControls: View?,
    exoProgress: View?,
    private val television: Boolean,
    playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    isPipSupported: () -> Boolean,
    private val onCancelGesture: () -> Unit,
    private val onRelayoutOptions: () -> Unit,
    onShowSleepTimer: () -> Unit,
    onStartPip: () -> Unit,
    onShowCastSheet: () -> Unit,
    onShowScaleModePicker: () -> Unit,
    onOpenDownloadPicker: () -> Unit,
    onShowPlayerOptions: (String, List<String>, (Int) -> Unit) -> Unit,
    onNextEpisode: () -> Unit,
    onPrevEpisode: () -> Unit,
    onShowSkipSettings: () -> Unit,
    onShowSourcePicker: () -> Unit,
    onShowSpeedPicker: () -> Unit,
    onShowEpisodePicker: () -> Unit,
    onSelectEpisode: (Int) -> Unit,
    onUpdateSleepIndicator: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onSavePosition: () -> Unit,
    onFallbackLine: () -> Unit,
    onRestoreRollbackTarget: (Boolean, String) -> Boolean,
    onHandleSlowBufferingOnWorkingSource: () -> Unit,
    private val onBindScrubPreview: () -> Unit,
    onRetryPlayback: () -> Unit,
    onNextSourceClick: () -> Unit,
    private val onSetPlayerLocked: (Boolean) -> Unit
) {
    private val activityRef = WeakReference(activity)

    private val bottomBar = PlayerBottomBarController(
        state, binding, actionRow, bottomControls, exoProgress, television,
        onShowPlayerOptions, onNextEpisode, onPrevEpisode, onShowSkipSettings,
        onShowSourcePicker, onShowSpeedPicker, onShowEpisodePicker,
        onShowScaleModePicker, onShowSleepTimer, onSelectEpisode
    )

    private val topBar = PlayerTopBarController(
        activityRef, state, binding, television, isPipSupported,
        onShowSleepTimer, onStartPip, onShowCastSheet, onShowScaleModePicker,
        onOpenDownloadPicker, onShowPlayerOptions, onUpdateSleepIndicator,
        onSetPlayerLocked, ::applyFullscreenLayout, bottomBar::updateSpeedLabels
    )

    private val statusOverlay = PlayerStatusOverlayController(
        activityRef, scope, state, binding, television, playerProvider, isInPip,
        onFallbackLine, onRestoreRollbackTarget, onHandleSlowBufferingOnWorkingSource,
        onRetryPlayback, onNextSourceClick
    )

    private val remoteKeyHandler = PlayerRemoteKeyHandler(
        activityRef, state, binding, television, playerProvider,
        onNextEpisode, onPrevEpisode, onTogglePlayPause, onSavePosition,
        onSetPlayerLocked, { setFullscreen(false) },
        bottomBar::requestPlayPauseFocus, bottomBar::requestSeekFocus
    )

    fun playerWidth(): Int {
        val w = binding.playerRoot.windowWidth
        if (w > 0) return w
        val ctx = binding.playerRoot.context
        return ctx.dp(ctx.resources.configuration.screenWidthDp)
    }

    fun playerHeight(): Int {
        val h = binding.playerRoot.windowHeight
        if (h > 0) return h
        val ctx = binding.playerRoot.context
        return ctx.dp(ctx.resources.configuration.screenHeightDp)
    }

    fun bindLayoutAndInsets() {
        statusOverlay.bindStatusActions()
        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            if (state.playerInsets != bars) {
                state.playerInsets = bars
                val ctx = binding.topBar.context
                binding.topBar.setPadding(ctx.dp(6) + bars.left, ctx.dp(6) + bars.top, ctx.dp(6) + bars.right, ctx.dp(6))
                updateVideoArea()
            }
            insets
        }
        binding.playerRoot.onWindowSizeChanged = ::updateVideoArea
        updateVideoArea()
    }

    fun setupControls() {
        val act = activityRef.get() ?: return
        act.volumeControlStream = AudioManager.STREAM_MUSIC
        topBar.setupTopBarControls()
        bottomBar.setupBottomActionRow()
        ViewCompat.setOnApplyWindowInsetsListener(binding.videoBox) { _, insets ->
            val cutout = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
            state.safeLeft = cutout.left
            state.safeRight = cutout.right
            state.safeTop = cutout.top
            state.systemBottomInset = maxOf(cutout.bottom, insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom)
            applyControlInsets()
            insets
        }
        onBindScrubPreview()
    }

    fun updateHeader() = topBar.updateHeader()

    fun updateSpeedLabels() = bottomBar.updateSpeedLabels()

    fun updateCenterPlay() = statusOverlay.updateCenterPlay()

    fun updateEpisodeControls(index: Int, total: Int, episodeName: String) {
        bottomBar.updateEpisodeControls(index, total, episodeName)
        topBar.updateFullscreenTitle(episodeName)
    }

    fun renderEpisodes() = bottomBar.renderEpisodes()

    fun showResumeHint(positionMs: Long) = statusOverlay.showResumeHint(positionMs)

    fun hideResumeHint() = statusOverlay.hideResumeHint()

    fun showPlaybackStatus(text: String, busy: Boolean, actions: Boolean = false) =
        statusOverlay.showPlaybackStatus(text, busy, actions)

    fun updatePlaybackStatus(playbackState: Int, onCancelSlowBufferingProbe: () -> Unit) =
        statusOverlay.updatePlaybackStatus(playbackState, onCancelSlowBufferingProbe)

    fun showPlaybackFailure() = statusOverlay.showPlaybackFailure()

    fun cancelBufferingJob() = statusOverlay.cancelBufferingJob()

    fun setFullscreen(on: Boolean) {
        if (state.fullscreen == on) return
        onCancelGesture()
        if (state.locked) onSetPlayerLocked(false)
        state.fullscreen = on
        state.manualOrientation = null
        updateVideoArea()
        if (on) {
            applyFullscreenLayout()
            binding.playerView.showController()
        } else {
            activityRef.get()?.requestedOrientation = if (followsWindowOrientation()) {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            } else {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            }
            binding.playerView.displayMode = PlayerDisplayMode.FIT
        }
        updatePlayerChrome(binding.playerView.isControllerFullyVisible)
        applySystemBars()
    }

    fun updateVideoArea() {
        val act = activityRef.get() ?: return
        val onlyVideo = state.fullscreen || isInPip()
        val width = playerWidth()
        val height = playerHeight()
        val contentWidth = (width - state.playerInsets.left - state.playerInsets.right).coerceAtLeast(1)
        val headerHeight = act.dp(61) + state.playerInsets.top
        val contentHeight = (height - headerHeight - state.playerInsets.bottom).coerceAtLeast(1)
        val sideBySide = !onlyVideo && contentWidth >= act.dp(840) && contentHeight >= act.dp(400) &&
            act.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val videoWidth = minOf(contentWidth, act.dp(960))
        binding.playerContent.orientation = if (sideBySide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        val padding = if (onlyVideo) Insets.NONE else state.playerInsets
        binding.playerContent.setPadding(padding.left, 0, padding.right, padding.bottom)
        binding.videoBox.updateLayoutParams<LinearLayout.LayoutParams> {
            this.width = when {
                onlyVideo -> ViewGroup.LayoutParams.MATCH_PARENT
                sideBySide -> 0
                else -> videoWidth
            }
            this.height = if (onlyVideo || sideBySide) ViewGroup.LayoutParams.MATCH_PARENT
            else minOf((videoWidth * 9 / 16).coerceAtLeast(act.dp(180)), contentHeight * 2 / 3)
            weight = if (sideBySide) 1f else 0f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        binding.detailScroll.updateLayoutParams<LinearLayout.LayoutParams> {
            this.width = if (sideBySide) (contentWidth / 3).coerceIn(act.dp(300), act.dp(380))
            else minOf(contentWidth, act.dp(760))
            this.height = if (sideBySide) ViewGroup.LayoutParams.MATCH_PARENT else 0
            weight = if (sideBySide) 0f else 1f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        binding.topBar.isVisible = !onlyVideo
        binding.playerDivider.isVisible = !onlyVideo
        binding.detailScroll.isVisible = !onlyVideo
        binding.videoBox.fullscreenGestures = state.fullscreen && !television && !isInPip()
        bottomBar.updateFullscreenActionVisibility(state.fullscreen, isInPip())
        binding.ivFullscreenIcon.setImageResource(if (state.fullscreen) R.drawable.ic_fullscreen_exit else R.drawable.ic_fullscreen)
        applyControlInsets()
        onRelayoutOptions()
    }

    private fun followsWindowOrientation(): Boolean {
        val act = activityRef.get() ?: return television
        return television || act.isInMultiWindowMode || act.resources.configuration.smallestScreenWidthDp >= 600
    }

    fun applyFullscreenLayout() {
        val act = activityRef.get() ?: return
        if (!state.fullscreen || isInPip()) return
        val defaultOrientation = if (followsWindowOrientation()) {
            ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        } else {
            PlayerActivity.fullscreenOrientationFor(state.videoWidth, state.videoHeight)
        }
        act.requestedOrientation = if (act.isInMultiWindowMode) defaultOrientation else state.manualOrientation ?: defaultOrientation
        binding.playerView.displayMode = state.scaleMode
    }

    fun applySystemBars() {
        val act = activityRef.get() ?: return
        val bars = WindowInsetsControllerCompat(act.window, act.window.decorView)
        if (state.fullscreen || isInPip()) {
            bars.hide(WindowInsetsCompat.Type.systemBars())
            bars.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            bars.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    fun applyControlInsets() {
        val act = activityRef.get() ?: return
        val tvSafe = act.televisionInsets()
        val left = state.safeLeft + tvSafe.left
        val right = state.safeRight + tvSafe.right
        val top = state.safeTop + tvSafe.top
        val bottom = if (state.fullscreen) state.systemBottomInset + tvSafe.bottom else 0
        val compact = playerWidth() - left - right < act.dp(650)
        topBar.applyTopBarInsets(act, left, right, top, compact)
        bottomBar.applyBottomBarInsets(act, left, right, bottom, compact, playerWidth())
    }

    fun updatePlayerChrome(shown: Boolean) {
        val act = activityRef.get() ?: return
        val normal = state.fullscreen && !isInPip()
        val showChrome = shown && !binding.playerView.isShowingTimelinePreview
        val header = binding.fullscreenHeader
        val showHeader = normal && showChrome && !state.locked
        if (header.isVisible != showHeader) {
            header.animate().cancel()
            header.isVisible = showHeader
            if (showHeader && !television && AppleMotion.animationsEnabled()) {
                header.appleReveal(dyDp = -3)
            } else {
                header.alpha = 1f
                header.translationY = 0f
            }
        }
        if (!normal || !state.locked) {
            binding.btnPlayerLock.isVisible = !television && normal && showChrome
        }
        if (showChrome && normal) {
            if (television) {
                if (act.currentFocus?.isShown != true || act.currentFocus === binding.playerView) {
                    bottomBar.requestPlayPauseFocus()
                }
                return
            }
            topBar.updateBatteryDisplay(act)
        }
        statusOverlay.updateCenterPlay()
    }

    fun updateKeepScreenOn() = statusOverlay.updateKeepScreenOn()

    fun dispatchKeyEvent(event: KeyEvent): Boolean = remoteKeyHandler.dispatchKeyEvent(event)

    fun handleBack() = remoteKeyHandler.handleBack()

    fun release() {
        binding.fullscreenHeader.animate().cancel()
        statusOverlay.release()
        binding.playerRoot.onWindowSizeChanged = null
        ViewCompat.setOnApplyWindowInsetsListener(binding.playerRoot, null)
        ViewCompat.setOnApplyWindowInsetsListener(binding.videoBox, null)
        binding.playerView.setControllerVisibilityListener(null as PlayerView.ControllerVisibilityListener?)
        activityRef.clear()
    }
}
