package com.yuanyuan.movie.ui

import android.app.PictureInPictureParams
import android.content.pm.PackageManager
import android.os.Build
import android.util.Rational
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * 画中画（PiP）控制器：管理进入画中画的宽高比参数、权限降级提示以及退出时的界面状态恢复。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerPipController(
    activity: AppCompatActivity,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val playerProvider: () -> ExoPlayer?,
    private val onUnlock: () -> Unit,
    private val onDismissOptions: () -> Unit,
    private val onCancelGesture: () -> Unit,
    private val onUpdateKeepScreenOn: () -> Unit,
    private val onHideGestureOverlay: () -> Unit,
    private val onUpdateVideoArea: () -> Unit,
    private val onUpdatePlayerChrome: (Boolean) -> Unit,
    private val onShowPlaybackFailure: () -> Unit,
    private val onHoldUnconfirmedCastStop: (Long?, String) -> Unit,
    private val onUpdatePlaybackStatus: (Int) -> Unit
) {
    private val activityRef = WeakReference(activity)

    fun inPictureInPicture(): Boolean {
        val act = activityRef.get() ?: return false
        return Build.VERSION.SDK_INT >= 26 && act.isInPictureInPictureMode
    }

    fun isSupported(): Boolean {
        val act = activityRef.get() ?: return false
        return Build.VERSION.SDK_INT >= 26 &&
            act.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
    }

    fun startPictureInPicture() {
        val act = activityRef.get() ?: return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || !isSupported()) {
            act.toast("此设备不支持画中画")
            return
        }
        if (state.locked) onUnlock()
        onDismissOptions()
        onCancelGesture()
        val ratio = (if (state.videoWidth > 0 && state.videoHeight > 0) {
            state.videoWidth.toFloat() / state.videoHeight
        } else 16f / 9f).coerceIn(0.42f, 2.39f)
        state.pipRequested = true
        val entered = runCatching {
            act.enterPictureInPictureMode(
                PictureInPictureParams.Builder()
                    .setAspectRatio(Rational((ratio * 1000).roundToInt(), 1000))
                    .build()
            )
        }.getOrDefault(false)
        if (!entered) {
            state.pipRequested = false
            act.toast("无法进入画中画，请检查系统权限")
        }
    }

    fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean) {
        state.pipRequested = false
        onUpdateKeepScreenOn()
        binding.playerView.useController = !isInPictureInPictureMode
        binding.playerView.displayMode = if (isInPictureInPictureMode) {
            PlayerDisplayMode.FIT
        } else if (state.fullscreen) {
            state.scaleMode
        } else {
            PlayerDisplayMode.FIT
        }
        if (isInPictureInPictureMode) {
            binding.playerView.hideController()
            onHideGestureOverlay()
            binding.playbackStatus.isVisible = false
        }
        onUpdateVideoArea()
        onUpdatePlayerChrome(!isInPictureInPictureMode)
        if (!isInPictureInPictureMode) {
            val act = activityRef.get()
            if (state.playbackFailed) {
                onShowPlaybackFailure()
            } else if (state.awaitingCastResumeConfirm) {
                val hint = state.castStopUnconfirmedMessage
                    ?: act?.getString(R.string.cast_stop_unconfirmed_hint)
                    ?: ""
                onHoldUnconfirmedCastStop(state.castStopUnconfirmedPositionMs, hint)
            } else {
                playerProvider()?.let { onUpdatePlaybackStatus(it.playbackState) }
            }
        }
    }

    fun release() {
        activityRef.clear()
    }
}
