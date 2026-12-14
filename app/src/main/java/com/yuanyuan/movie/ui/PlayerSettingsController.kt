package com.yuanyuan.movie.ui

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.google.android.material.snackbar.Snackbar
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference
import kotlin.math.roundToInt

/**
 * 播放器设置与弹层控制器：承载倍速、画面比例、片头片尾滑块、选集面板、定时暂停与离线缓存弹窗。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerSettingsController(
    activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val television: Boolean,
    private val playerProvider: () -> ExoPlayer?,
    private val playerWidthProvider: () -> Int,
    private val playerHeightProvider: () -> Int,
    private val isInPip: () -> Boolean,
    private val onApplySystemBars: () -> Unit,
    private val onUpdateSpeedLabels: () -> Unit,
    private val onSelectEpisode: (Int) -> Unit,
    private val onNextEpisode: () -> Unit,
    private val onSavePosition: () -> Unit
) {
    private val activityRef = WeakReference(activity)
    var optionsDialog: Dialog? = null
        private set
    private var sleepJob: Job? = null

    fun isOptionsShowing(): Boolean = optionsDialog?.isShowing == true

    fun dismissOptionsDialog() {
        optionsDialog?.dismiss()
    }

    fun relayoutOptionsDialog() {
        optionsDialog?.let(::layoutPlayerPanel)
    }

    fun showSpeedPicker() {
        val values = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f, 3.0f)
        showPlayerOptions("播放倍速", values.map(PlayerState::formatSpeed), values.indexOf(state.selectedSpeed)) { index ->
            state.gestureSpeed = null
            Prefs.playSpeed = values[index]
            playerProvider()?.setPlaybackSpeed(values[index])
            onUpdateSpeedLabels()
        }
    }

    fun updateScaleButton() {
        binding.btnStretch.contentDescription = "画面比例：" + state.scaleMode.title
    }

    fun showScaleModePicker() {
        showPlayerOptions(
            "画面比例",
            PlayerDisplayMode.entries.map { it.title + "\n" + it.description },
            PlayerDisplayMode.entries.indexOf(state.scaleMode)
        ) { index ->
            state.scaleMode = PlayerDisplayMode.entries[index]
            Prefs.playerDisplayMode = state.scaleMode.name
            binding.playerView.displayMode = if (state.fullscreen) state.scaleMode else PlayerDisplayMode.FIT
            updateScaleButton()
        }
    }

    fun showEpisodePicker() {
        val episodes = state.currentEpisodes()
        showPlayerOptions("选集 · 共 ${episodes.size} 集", episodes.map { it.name }, state.episodeIndex, choose = onSelectEpisode)
    }

    fun openDownloadPicker() {
        val act = activityRef.get() ?: return
        if (state.offlineRequest != null) return
        act.showOfflineDownloadPicker(state.detail, state.group, state.lineIndex, state.episodeIndex) { count ->
            val host = activityRef.get() ?: return@showOfflineDownloadPicker
            Snackbar.make(binding.root, "已提交 $count 集缓存", Snackbar.LENGTH_LONG)
                .setAction("查看下载") { host.startActivity(Intent(host, OfflineActivity::class.java)) }
                .show()
        }
    }

    fun showPlayerOptions(
        title: String,
        labels: List<String>,
        checked: Int = -1,
        headerAction: ((TextView) -> Unit)? = null,
        choose: (Int) -> Unit
    ): ArrayAdapter<String>? {
        val dialog = newPlayerPanel(title, headerAction) ?: return null
        val width = playerWidthProvider()
        val height = playerHeightProvider()
        val landscape = width > height
        val items = ArrayAdapter(dialog.context, android.R.layout.simple_list_item_single_choice, labels.toMutableList())
        val list = ListView(dialog.context).apply {
            dividerHeight = 0
            choiceMode = ListView.CHOICE_MODE_SINGLE
            adapter = items
            if (checked >= 0) setItemChecked(checked, true)
            setOnItemClickListener { _, _, index, _ -> dialog.dismiss(); choose(index) }
        }
        (dialog.findViewById<View>(android.R.id.content) as ViewGroup).let { frame ->
            val column = frame.getChildAt(0) as LinearLayout
            val lp = if (landscape) {
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            } else {
                val maxH = (height * 0.52f).roundToInt().coerceAtLeast(dialog.context.dp(160))
                val desiredH = (labels.size.coerceAtLeast(1) * dialog.context.dp(52) + dialog.context.dp(8)).coerceAtMost(maxH)
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, desiredH)
            }
            column.addView(list, lp)
        }
        if (checked >= 0) list.setSelection(checked)
        return items
    }

    fun newPlayerPanel(title: String, headerAction: ((TextView) -> Unit)? = null): Dialog? {
        val act = activityRef.get() ?: return null
        optionsDialog?.dismiss()
        binding.playerView.hideController()
        val dialog = Dialog(act, R.style.Theme_Yuanyuan_PlayerPanel)
        val landscape = playerWidthProvider() > playerHeightProvider()
        val column = LinearLayout(dialog.context).apply {
            orientation = LinearLayout.VERTICAL
            val topPad = if (landscape) act.dp(12) + state.safeTop else act.dp(12)
            setPadding(act.dp(18), topPad, act.dp(14) + if (landscape) state.safeRight else 0, act.dp(16) + state.systemBottomInset)
            setBackgroundResource(R.drawable.bg_glass_dialog)
        }
        val header = LinearLayout(dialog.context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = act.dp(52)
        }
        header.addView(TextView(dialog.context).apply {
            text = title
            textSize = 17f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (headerAction != null) {
            header.addView(TextView(dialog.context).apply {
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(act.getColor(R.color.gold))
                minimumWidth = act.dp(72)
                setPadding(act.dp(6), 0, act.dp(6), 0)
                isFocusable = true
                tvFocus()
                headerAction(this)
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, act.dp(48)))
        }
        header.addView(TextView(dialog.context).apply {
            text = "✕"
            textSize = 18f
            setTextColor(0xCCFFFFFF.toInt())
            gravity = Gravity.CENTER
            contentDescription = "关闭"
            isClickable = true
            isFocusable = true
            setOnClickListener { dialog.dismiss() }
            tvFocus()
        }, LinearLayout.LayoutParams(act.dp(48), act.dp(48)))
        column.addView(header)
        dialog.setContentView(column)
        dialog.setOnDismissListener {
            if (optionsDialog === dialog) {
                optionsDialog = null
                state.updateSourceMenu = null
            }
            val host = activityRef.get()
            if (host != null && !host.isFinishing && !state.locked && !isInPip()) {
                binding.playerView.showController()
            }
            onApplySystemBars()
        }
        optionsDialog = dialog
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.32f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                runCatching {
                    addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                    attributes = attributes.apply { blurBehindRadius = act.dp(20) }
                }
            }
        }
        layoutPlayerPanel(dialog)
        return dialog
    }

    fun layoutPlayerPanel(dialog: Dialog) {
        val act = activityRef.get() ?: return
        val width = playerWidthProvider()
        val height = playerHeightProvider()
        val landscape = width > height
        val tvSafe = act.televisionInsets()
        dialog.window?.apply {
            setGravity(if (landscape) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            attributes = attributes.apply { x = tvSafe.right }
            setLayout(
                if (landscape) minOf(act.dp(360), width * 3 / 5) else minOf(act.dp(480), width),
                when {
                    television && landscape -> height - tvSafe.top - tvSafe.bottom
                    landscape -> ViewGroup.LayoutParams.MATCH_PARENT
                    else -> ViewGroup.LayoutParams.WRAP_CONTENT
                }
            )
        }
    }

    fun showSkipSettings() {
        val act = activityRef.get() ?: return
        val dialog = newPlayerPanel("片头 / 片尾") ?: return
        val frame = dialog.findViewById<ViewGroup>(android.R.id.content)
        val container = frame.getChildAt(0) as LinearLayout
        val column = LinearLayout(dialog.context).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(dialog.context).apply { addView(column) }
        val skipLp = if (playerWidthProvider() > playerHeightProvider()) {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        } else {
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        container.addView(scroll, skipLp)
        val current = Prefs.skipTimes(state.detail.movie)

        fun slider(label: String, initial: Int): SeekBar {
            val heading = LinearLayout(dialog.context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = act.dp(40)
            }
            heading.addView(TextView(dialog.context).apply {
                text = label
                textSize = 15f
                setTextColor(Color.WHITE)
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val value = TextView(dialog.context).apply {
                textSize = 14f
                setTextColor(act.getColor(R.color.gold))
            }
            heading.addView(value)
            column.addView(heading)
            val row = LinearLayout(dialog.context).apply { gravity = Gravity.CENTER_VERTICAL }
            val seek = SeekBar(dialog.context).apply {
                max = 600
                progress = initial
                keyProgressIncrement = 5
                contentDescription = label
                minimumHeight = act.dp(48)
                progressTintList = ColorStateList.valueOf(act.getColor(R.color.gold))
                thumbTintList = progressTintList
                progressBackgroundTintList = ColorStateList.valueOf(0x55FFFFFF)
                tvFocus()
            }
            fun updateValue(seconds: Int) {
                value.text = when {
                    seconds == 0 -> "关闭"
                    seconds < 60 -> "$seconds 秒"
                    seconds % 60 == 0 -> "${seconds / 60} 分钟"
                    else -> "${seconds / 60} 分 ${seconds % 60} 秒"
                }
                ViewCompat.setStateDescription(seek, value.text)
            }
            seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = updateValue(progress)
                override fun onStartTrackingTouch(bar: SeekBar) { scroll.requestDisallowInterceptTouchEvent(true) }
                override fun onStopTrackingTouch(bar: SeekBar) { scroll.requestDisallowInterceptTouchEvent(false) }
            })
            fun nudge(delta: Int) = TextView(dialog.context).apply {
                text = if (delta < 0) "−5秒" else "+5秒"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                contentDescription = label + if (delta < 0) "减少5秒" else "增加5秒"
                isFocusable = true
                setOnClickListener { seek.progress = (seek.progress + delta).coerceIn(0, seek.max) }
                tvFocus()
            }
            row.addView(nudge(-5), LinearLayout.LayoutParams(act.dp(48), act.dp(48)))
            row.addView(seek, LinearLayout.LayoutParams(0, act.dp(48), 1f))
            row.addView(nudge(5), LinearLayout.LayoutParams(act.dp(48), act.dp(48)))
            column.addView(row)
            updateValue(initial)
            return seek
        }

        val intro = slider("跳过片头", current.first)
        val outro = slider("跳过片尾", current.second)
        column.addView(TextView(dialog.context).apply {
            text = if (television) "用遥控器左右键调整。设为 0 秒可关闭，保存后仅对此影片或剧集生效。"
            else "拖动调整 0–10 分钟，左右按钮微调 5 秒；最左侧关闭。保存后仅对此影片/剧集生效。"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setPadding(0, act.dp(12), 0, act.dp(12))
        })
        column.addView(TextView(dialog.context).apply {
            text = "保存"
            setTextColor(act.getColor(R.color.gold))
            gravity = Gravity.CENTER
            minHeight = act.dp(48)
            setOnClickListener {
                val first = intro.progress
                val last = outro.progress
                Prefs.saveSkipTimes(state.detail.movie, first, last)
                state.skipIntroSeconds = first
                state.skipOutroSeconds = last
                state.introPending = true
                state.outroHandled = false
                dialog.dismiss()
                applySegmentSkip()
            }
        })
    }

    fun applySegmentSkip() {
        val player = playerProvider() ?: return
        if (player.playbackState != Player.STATE_READY || state.recovering || state.playbackFailed) return
        val duration = player.duration
        if (!PlaybackSegments.canSkip(duration, state.skipIntroSeconds, state.skipOutroSeconds)) return
        if (state.introPending) {
            state.introPending = false
            val introEnd = state.skipIntroSeconds * 1000L
            if (player.currentPosition < introEnd) player.seekTo(introEnd)
        }
        if (!state.outroHandled && player.playWhenReady && state.skipOutroSeconds > 0 &&
            player.currentPosition >= duration - state.skipOutroSeconds * 1000L
        ) {
            state.outroHandled = true
            onSavePosition()
            if (state.stopAtEpisodeEnd) {
                state.stopAtEpisodeEnd = false
                updateSleepIndicator()
                player.pause()
            } else if (Prefs.autoNext && state.episodeIndex + 1 < state.currentEpisodes().size) {
                onNextEpisode()
            } else {
                player.pause()
                player.seekTo(duration)
            }
        }
    }

    fun updateSleepIndicator() {
        val active = state.stopAtEpisodeEnd || state.sleepDeadline > 0L
        binding.btnSleepTimer.tintColor(if (active) R.color.gold else R.color.white)
        binding.tvSleepStatus.isVisible = active
        if (state.stopAtEpisodeEnd) {
            binding.tvSleepStatus.text = "定时暂停 · 本集结束"
        } else if (state.sleepDeadline > 0L) {
            val remaining = ((state.sleepDeadline - SystemClock.elapsedRealtime() + 59_999L) / 60_000L).coerceAtLeast(1)
            binding.tvSleepStatus.text = "定时暂停 · 剩余 $remaining 分钟"
        }
    }

    fun showSleepTimer() {
        val labels = listOf("关闭定时", "15 分钟后暂停", "30 分钟后暂停", "60 分钟后暂停", "本集结束后暂停")
        val remaining = ((state.sleepDeadline - SystemClock.elapsedRealtime()) / 60000).coerceAtLeast(0)
        val title = if (state.stopAtEpisodeEnd) {
            "定时暂停 · 本集结束"
        } else if (state.sleepDeadline > 0) {
            "定时暂停 · 约剩 $remaining 分钟"
        } else {
            "定时暂停"
        }
        showPlayerOptions(title, labels) { index ->
            sleepJob?.cancel()
            state.stopAtEpisodeEnd = index == 4
            state.sleepDeadline = 0L
            if (index in 1..3) {
                val millis = listOf(15, 30, 60)[index - 1] * 60_000L
                state.sleepDeadline = SystemClock.elapsedRealtime() + millis
                sleepJob = scope.launch {
                    delay(millis)
                    state.sleepDeadline = 0L
                    updateSleepIndicator()
                    if (state.recovering) state.recoveryAutoPlay = false
                    playerProvider()?.pause()
                    activityRef.get()?.toast("已按定时设置暂停")
                }
            }
            updateSleepIndicator()
            activityRef.get()?.toast(labels[index])
        }
    }

    fun release() {
        sleepJob?.cancel()
        sleepJob = null
        optionsDialog?.dismiss()
        optionsDialog = null
        activityRef.clear()
    }
}
