package com.yuanyuan.movie.ui

import android.app.Dialog
import android.content.DialogInterface
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CastDevice
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.data.CastProtocol
import com.yuanyuan.movie.data.CastResult
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import com.yuanyuan.movie.databinding.DialogCastBinding
import kotlinx.coroutines.Job
import java.lang.ref.WeakReference

/**
 * 投屏入口与本机衔接控制器：负责局域网设备扫描弹窗、本机停流让带宽、
 * 电视停播未确认时的暂停守卫及显式「在手机继续」续播。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerCastController(
    activity: AppCompatActivity,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val television: Boolean,
    private val playerProvider: () -> ExoPlayer?,
    private val onCancelProbes: () -> Unit,
    private val onSavePosition: () -> Unit,
    private val onResetRecovery: () -> Unit,
    private val onUpdateCenterPlay: () -> Unit,
    private val onShowPlaybackStatus: (String, Boolean, Boolean) -> Unit
) {
    private val activityRef = WeakReference(activity)
    private var discovery: Job? = null
    private var castDialog: Dialog? = null

    fun isDialogShowing(): Boolean = castDialog?.isShowing == true

    /** 投屏状态常驻显示：未投屏时由顶栏按钮承担入口，避免竖屏出现两个重复投屏按钮。 */
    fun updateCastChip() {
        val ctx = binding.btnCastChip.context
        val device = CastManager.current
        when {
            device != null -> {
                binding.btnCastChip.isVisible = true
                binding.btnCastChip.text = "投屏中 · ${device.name}" + if (state.castPlaying) "" else " · 已暂停"
                binding.btnCastChip.setTextColor(ctx.getColor(R.color.gold))
                binding.btnCastChip.setBackgroundResource(R.drawable.bg_chip_gold)
            }
            state.awaitingCastResumeConfirm -> {
                binding.btnCastChip.isVisible = true
                binding.btnCastChip.text = ctx.getString(R.string.cast_resume_local)
                binding.btnCastChip.setTextColor(ctx.getColor(R.color.gold))
                binding.btnCastChip.setBackgroundResource(R.drawable.bg_chip_gold)
            }
            else -> {
                binding.btnCastChip.isVisible = false
                binding.btnCastChip.text = ctx.getString(R.string.cast_button)
                binding.btnCastChip.setTextColor(ctx.getColor(R.color.player_chip_text))
                binding.btnCastChip.setBackgroundResource(R.drawable.bg_player_chip)
            }
        }
    }

    /** 投屏期间接管播放/暂停键：转发给电视，或在停播未确认时触发手机手动续播。 */
    fun togglePlayPauseIfCasting(): Boolean {
        if (state.interruptedByCast == null) return false
        if (state.awaitingCastResumeConfirm) {
            resumeLocalAfterCastNow(state.castStopUnconfirmedPositionMs, forcePlay = true)
            return true
        }
        if (state.castPlaying) {
            CastManager.pause()
            state.castPlaying = false
        } else {
            CastManager.resume()
            state.castPlaying = true
        }
        updateCastChip()
        return true
    }

    /** 停止本机取流，释放带宽给电视，回到本机时继续原进度。 */
    fun suspendLocalForCast() {
        val player = playerProvider() ?: return
        onCancelProbes()
        val preserved = if (state.awaitingCastResumeConfirm) state.interruptedByCast else null
        state.awaitingCastResumeConfirm = false
        state.castStopUnconfirmedPositionMs = null
        state.castStopUnconfirmedMessage = null
        state.interruptedByCast = preserved ?: PlayerState.LocalCastPlayback(
            player.currentMediaItem,
            player.playWhenReady,
            player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive
        )
        state.castPlaying = true
        onSavePosition()
        onResetRecovery()
        player.pause()
        player.stop()
        binding.playbackStatus.isVisible = false
        onUpdateCenterPlay()
        updateCastChip()
    }

    /** 电视端未确认停止时保持手机暂停，给出显式「在手机继续」操作，防止双端同时出声。 */
    fun holdLocalAfterUnconfirmedCastStop(positionMs: Long?, message: String) {
        if (state.interruptedByCast == null) {
            state.awaitingCastResumeConfirm = false
            state.castStopUnconfirmedPositionMs = null
            state.castStopUnconfirmedMessage = null
            updateCastChip()
            return
        }
        val ctx = binding.btnRetryPlayback.context
        state.awaitingCastResumeConfirm = true
        state.castStopUnconfirmedPositionMs = positionMs
        state.castStopUnconfirmedMessage = message
        updateCastChip()
        onShowPlaybackStatus(message, false, false)
        binding.btnRetryPlayback.text = ctx.getString(R.string.cast_resume_local)
        binding.btnRetryPlayback.isVisible = true
        binding.btnNextSource.isVisible = false
        if (television) binding.btnRetryPlayback.requestFocus()
        onUpdateCenterPlay()
    }

    fun resumeLocalAfterCast(positionMs: Long? = null) {
        resumeLocalAfterCastNow(positionMs, forcePlay = false)
    }

    fun resumeLocalAfterCastNow(positionMs: Long? = null, forcePlay: Boolean = false) {
        val (item, wasPlaying, seekable) = state.interruptedByCast ?: return
        state.interruptedByCast = null
        state.awaitingCastResumeConfirm = false
        state.castStopUnconfirmedPositionMs = null
        state.castStopUnconfirmedMessage = null
        binding.playbackStatus.isVisible = false
        updateCastChip()
        val act = activityRef.get() ?: return
        val player = playerProvider() ?: return
        if (act.isDestroyed || item != player.currentMediaItem || player.playbackState != Player.STATE_IDLE) return
        if (seekable && positionMs != null) player.seekTo(positionMs)
        player.prepare()
        player.playWhenReady = (forcePlay || wasPlaying) && !state.inBackground
        onUpdateCenterPlay()
    }

    fun showCastSheet() {
        val act = activityRef.get() ?: return
        if (castDialog?.isShowing == true) return
        val active = CastManager.current
        if (CastManager.busy && active == null) {
            act.toast(act.getString(R.string.cast_busy))
            return
        }

        val castBinding = DialogCastBinding.inflate(act.layoutInflater)
        val status = castBinding.tvCastStatus
        val progress = castBinding.castProgress
        val list = castBinding.castList
        val rescan = castBinding.btnCastRescan
        val guide = castBinding.castGuide
        val smooth = castBinding.castSmooth
        smooth.isVisible = active == null && state.offlineRequest == null &&
            state.currentEpisodes().getOrNull(state.episodeIndex)?.url?.let(CastProtocol::mimeType) == CastProtocol.HLS
        smooth.tvFocus()
        var connecting = false
        rescan.applePress(pressedScale = 0.94f)

        val builder = MaterialAlertDialogBuilder(act)
            .setTitle(R.string.cast_title)
            .setView(castBinding.root)
            .setNegativeButton("关闭", null)
        if (active != null) builder.setPositiveButton(R.string.cast_stop) { _, _ ->
            CastManager.stop { result ->
                val host = activityRef.get() ?: return@stop
                if (host.isDestroyed || host.isFinishing) return@stop
                if (result.stopped) {
                    host.toast("已停止投屏")
                    resumeLocalAfterCast(result.positionMs)
                } else {
                    host.toast("停止指令未送达，请在电视端停止播放")
                    holdLocalAfterUnconfirmedCastStop(
                        result.positionMs,
                        host.getString(R.string.cast_stop_unconfirmed_hint)
                    )
                }
            }
        }
        val dialog = builder.create()
        dialog.applyGlassWindow(act)
        castDialog = dialog

        fun addDevice(device: CastDevice) {
            val host = activityRef.get() ?: return
            if (device.controlUrl == CastManager.current?.controlUrl) return
            val row = TextView(host).apply {
                text = if (device.model.isBlank()) device.name else "${device.name}\n${device.model}"
                textSize = 14f
                setTextColor(host.getColor(R.color.text_primary))
                setPadding(host.dp(4), host.dp(12), host.dp(4), host.dp(12))
                setLineSpacing(0f, 1.1f)
                background = host.getDrawable(R.drawable.bg_chip)
            }
            row.setOnClickListener {
                val curHost = activityRef.get() ?: return@setOnClickListener
                val switching = CastManager.current != null
                if (connecting || (CastManager.busy && !switching)) return@setOnClickListener
                val episode = state.currentEpisodes().getOrNull(state.episodeIndex)
                if (!switching && (episode == null || episode.url.isBlank())) {
                    curHost.toast(curHost.getString(R.string.cast_invalid_media))
                    return@setOnClickListener
                }
                discovery?.cancel()
                connecting = true
                status.text = curHost.getString(if (switching) R.string.cast_switching else R.string.cast_connecting, device.name)
                progress.isVisible = true
                rescan.isVisible = false
                guide.isVisible = false
                smooth.isEnabled = false
                dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.isEnabled = false
                val complete: (CastResult, Long?) -> Unit = complete@{ result, position ->
                    val h = activityRef.get() ?: return@complete
                    if (h.isDestroyed || h.isFinishing) return@complete
                    connecting = false
                    progress.isVisible = false
                    smooth.isEnabled = true
                    if (result.connected) {
                        val message = when (result) {
                            CastResult.PLAYING -> R.string.cast_success
                            CastResult.RESUME_FAILED -> R.string.cast_resume_failed
                            else -> R.string.cast_sent
                        }
                        h.toast(h.getString(message, device.name))
                        updateCastChip()
                        dialog.dismiss()
                    } else {
                        val message = when (result) {
                            CastResult.UNREACHABLE -> R.string.cast_unreachable
                            CastResult.TIMED_OUT -> R.string.cast_timeout
                            CastResult.INVALID_MEDIA -> R.string.cast_invalid_media
                            CastResult.CANCELLED -> R.string.cast_cancelled
                            CastResult.SWITCH_STOP_FAILED -> R.string.cast_switch_stop_failed
                            else -> R.string.cast_fail
                        }
                        status.text = h.getString(message)
                        rescan.isVisible = true
                        rescan.setText(R.string.cast_retry)
                        guide.setText(if (result == CastResult.UNREACHABLE) R.string.cast_discovery_guide
                            else R.string.cast_playback_guide)
                        guide.isVisible = true
                        if (!dialog.isShowing) h.toast(h.getString(message))
                        if (!CastManager.busy) {
                            if (result == CastResult.SWITCH_STOP_FAILED) {
                                holdLocalAfterUnconfirmedCastStop(position, h.getString(R.string.cast_switch_stop_failed))
                            } else {
                                resumeLocalAfterCast(position)
                            }
                        }
                    }
                }
                if (switching) CastManager.switchDevice(device, { dialog.isShowing }, complete)
                else if (episode != null) {
                    val cached = state.offlineRequest?.let { runCatching { OfflineDownloads.castMedia(curHost, it) }.getOrNull() }
                    if (state.offlineRequest != null && cached == null) {
                        complete(CastResult.INVALID_MEDIA, null)
                        return@setOnClickListener
                    }
                    val urls = if (cached != null) emptyList() else {
                        val selectedLine = state.detail.lines[state.lineIndex]
                        val alternateUrls = state.detail.lines.mapNotNull { line ->
                            PlaybackFallback.matchingEpisode(state.detail.movie, selectedLine, episode, line)?.let { line.episodes[it].url }
                        }.filter { it.isNotBlank() && it != episode.url }.distinct()
                            .sortedByDescending { CastProtocol.mimeType(it) == CastProtocol.MP4 }
                        listOf(episode.url) + alternateUrls.take(2)
                    }
                    val player = playerProvider()
                    val unconfirmedPos = state.castStopUnconfirmedPositionMs
                    val start = when {
                        state.awaitingCastResumeConfirm && unconfirmedPos != null -> unconfirmedPos.coerceAtLeast(0L)
                        player != null && player.isCurrentMediaItemSeekable && !player.isCurrentMediaItemLive ->
                            player.currentPosition.coerceAtLeast(0L)
                        else -> 0L
                    }
                    suspendLocalForCast()
                    CastManager.cast(
                        curHost, device, urls,
                        "${state.detail.movie.name} · ${episode.name}", start, cached,
                        smoothHls = smooth.isVisible && smooth.isChecked
                    ) { result -> complete(result, null) }
                }
            }
            row.tvFocus()
            list.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = host.dp(6) })
        }

        fun search() {
            val host = activityRef.get() ?: return
            list.removeAllViews()
            progress.isVisible = true
            rescan.isVisible = false
            guide.isVisible = false
            status.text = host.getString(R.string.cast_searching)
            discovery?.cancel()
            discovery = CastManager.discover(host, onDevice = { device ->
                addDevice(device)
                val h = activityRef.get()
                if (h != null && list.childCount > 0) status.text = h.getString(R.string.cast_device_count, list.childCount)
            }) {
                progress.isVisible = false
                if (list.childCount == 0) {
                    status.setText(if (CastManager.current == null) R.string.cast_empty else R.string.cast_switch_empty)
                    guide.setText(R.string.cast_discovery_guide)
                    guide.isVisible = true
                }
                rescan.isVisible = true
            }
        }

        dialog.setOnDismissListener {
            if (connecting) CastManager.cancelConnection()
            if (castDialog === dialog) {
                discovery?.cancel()
                discovery = null
                castDialog = null
            }
        }
        rescan.setOnClickListener { search() }
        rescan.tvFocus()
        dialog.show()
        if (active == null) search() else {
            status.text = act.getString(R.string.cast_casting, active.name)
            progress.isVisible = false
            rescan.setText(R.string.cast_switch_search)
            rescan.isVisible = true
        }
    }

    fun release() {
        discovery?.cancel()
        discovery = null
        castDialog?.dismiss()
        castDialog = null
        activityRef.clear()
    }
}
