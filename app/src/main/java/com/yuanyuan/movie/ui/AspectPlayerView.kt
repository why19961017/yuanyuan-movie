package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Outline
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.util.Util
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.TimeBar
import androidx.media3.ui.R as Media3R
import com.yuanyuan.movie.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Formatter
import kotlin.math.roundToInt

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class AspectPlayerView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : PlayerView(context, attrs, defStyleAttr) {
    private var naturalRatio = 0f
    private var fixedRatio: Float? = null
    private val playbackControls by lazy { findViewById<PlayerControlView>(Media3R.id.exo_controller) }
    private val timelineBar by lazy { findViewById<DefaultTimeBar>(Media3R.id.exo_progress) }
    private val timelinePosition by lazy { findViewById<TextView>(Media3R.id.exo_position) }
    private val timelineDuration by lazy { findViewById<TextView>(Media3R.id.exo_duration) }
    private val playerActionRow by lazy { findViewById<View>(R.id.playerActionRow) }
    private val timeFormat = StringBuilder()
    private val formatter = Formatter(timeFormat)
    private var seekPreviewPosition: Long? = null
    private var seekPreviewDuration = 0L
    private var timeoutBeforeSeek = 0
    val isShowingTimelinePreview get() = seekPreviewPosition != null

    private var scrubPreviewView: View? = null
    private var scrubMediaFrameView: View? = null
    private var scrubTextureCoverView: View? = null
    private var scrubThumbView: ImageView? = null
    private var scrubLoadingView: View? = null
    private var scrubTimeView: TextView? = null
    private var scrubFormatTime: ((Long) -> String)? = null
    private var scrubDurationMs: (() -> Long)? = null
    private var scrubCanShowMedia: (() -> Boolean)? = null
    private var scrubCachedThumb: ((Long) -> Bitmap?)? = null
    private var scrubOnRequestThumb: ((Long, (Bitmap?, Boolean) -> Unit) -> Unit)? = null
    private var scrubOnThumb: (suspend (Long) -> Bitmap?)? = null
    private var scrubOnEnd: (() -> Unit)? = null
    private var scrubLastPosition: Long = -1L
    private var requestedBucketMs: Long = -1L
    private var inFlightBucketMs: Long = -1L
    private var queuedBucketMs: Long = -1L
    private var displayedBucketMs: Long = -1L
    private var liveDispatchGeneration: Int = 0
    private var hasRenderedFrameInScrub = false
    private var thumbJob: Job? = null

    var displayMode = PlayerDisplayMode.FIT
        set(value) {
            field = value
            fixedRatio = value.aspectRatio
            resizeMode = value.resizeMode
            findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
                ?.setAspectRatio(value.aspectRatio ?: naturalRatio)
        }

    override fun onContentAspectRatioChanged(contentFrame: AspectRatioFrameLayout?, aspectRatio: Float) {
        naturalRatio = aspectRatio
        // PlayerView 构造期间可能调用此方法，此时 Kotlin 属性尚未初始化。
        super.onContentAspectRatioChanged(contentFrame, fixedRatio ?: aspectRatio)
    }

    fun showTimelinePreview(positionMs: Long, durationMs: Long) {
        val starting = !isShowingTimelinePreview
        seekPreviewPosition = positionMs
        seekPreviewDuration = durationMs
        if (starting) {
            timeoutBeforeSeek = controllerShowTimeoutMs
            playerActionRow.visibility = View.INVISIBLE
            // Media3 的周期刷新先写入实际进度，再由这里恢复拖动预览。
            playbackControls.setProgressUpdateListener { _, _ -> renderTimelinePreview() }
            controllerShowTimeoutMs = 0
            showController()
        }
        renderTimelinePreview()
        showScrubCard(positionMs, debounceMs = if (starting) 0L else 100L)
    }

    private fun renderTimelinePreview() {
        val position = seekPreviewPosition ?: return
        timelineBar.setDuration(seekPreviewDuration)
        timelineBar.setPosition(position)
        val elapsed = Util.getStringForTime(timeFormat, formatter, position)
        val duration = Util.getStringForTime(timeFormat, formatter, seekPreviewDuration)
        if (timelinePosition.text != elapsed) timelinePosition.text = elapsed
        if (timelineDuration.text != duration) timelineDuration.text = duration
    }

    fun hideTimelinePreview(): Boolean {
        if (!isShowingTimelinePreview) return false
        seekPreviewPosition = null
        playbackControls.setProgressUpdateListener(null)
        hideScrubCard()
        playbackControls.hideImmediately()
        playerActionRow.visibility = View.VISIBLE
        controllerShowTimeoutMs = timeoutBeforeSeek
        return true
    }

    /**
     * 拖动进度条时在滑块上方显示 YouTube 风格预览：圆角视频帧缩略图 + 目标时间。
     * 用 addListener 叠加，不覆盖 Media3 自身负责提交 seek 的监听。
     */
    fun bindScrubPreview(
        preview: View, thumb: ImageView, time: TextView,
        formatTime: (Long) -> String, durationMs: () -> Long,
        onCommit: (Long) -> Unit = {},
        mediaFrame: View? = preview.findViewById(R.id.scrubMediaFrame),
        loading: View? = preview.findViewById(R.id.scrubLoading),
        canShowMedia: () -> Boolean = { false },
        onCachedThumb: (Long) -> Bitmap? = { null },
        onRequestThumb: ((Long, (Bitmap?, Boolean) -> Unit) -> Unit)? = null,
        onScrubEnd: () -> Unit = {},
        onThumb: (suspend (Long) -> Bitmap?)? = null
    ) {
        scrubPreviewView = preview
        scrubMediaFrameView = mediaFrame
        scrubTextureCoverView = mediaFrame?.findViewById(R.id.scrubTextureCover)
        scrubThumbView = thumb
        scrubLoadingView = loading
        scrubTimeView = time
        scrubFormatTime = formatTime
        scrubDurationMs = durationMs
        scrubCanShowMedia = canShowMedia
        scrubCachedThumb = onCachedThumb
        scrubOnRequestThumb = onRequestThumb
        scrubOnThumb = onThumb
        scrubOnEnd = onScrubEnd

        val roundTarget = mediaFrame ?: thumb
        roundTarget.clipToOutline = true
        roundTarget.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, context.dp(8).toFloat())
            }
        }
        preview.addOnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (preview.isVisible && scrubLastPosition >= 0L &&
                (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop)
            ) {
                positionScrubPreview(preview, scrubLastPosition, durationMs())
            }
        }

        timelineBar.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                showScrubCard(position, debounceMs = 0L)
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                showScrubCard(position, debounceMs = 100L)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                hideScrubCard()
                if (!canceled) onCommit(position)
            }
        })
    }

    private fun showScrubCard(position: Long, debounceMs: Long) {
        val preview = scrubPreviewView ?: return
        val thumb = scrubThumbView ?: return
        val time = scrubTimeView ?: return
        val format = scrubFormatTime ?: return
        val duration = scrubDurationMs?.invoke() ?: 0L

        scrubLastPosition = position
        preview.visibility = View.VISIBLE
        time.text = format(position)
        adjustMediaSize(preview, scrubMediaFrameView ?: thumb)
        positionScrubPreview(preview, position, duration)
        if (preview.width == 0 || preview.height == 0) {
            preview.post {
                if (preview.isVisible && scrubLastPosition >= 0L) {
                    positionScrubPreview(preview, scrubLastPosition, scrubDurationMs?.invoke() ?: duration)
                }
            }
        }
        requestThumb(preview, thumb, position, duration, debounceMs)
    }

    private fun hideScrubCard() {
        scrubLastPosition = -1L
        requestedBucketMs = -1L
        inFlightBucketMs = -1L
        queuedBucketMs = -1L
        displayedBucketMs = -1L
        liveDispatchGeneration++
        hasRenderedFrameInScrub = false
        thumbJob?.cancel()
        thumbJob = null
        scrubOnEnd?.invoke()
        scrubPreviewView?.visibility = View.GONE
        scrubMediaFrameView?.visibility = View.GONE
        scrubTextureCoverView?.visibility = View.VISIBLE
        scrubLoadingView?.visibility = View.GONE
        scrubThumbView?.apply {
            alpha = 1f
            visibility = View.GONE
            setImageDrawable(null)
        }
    }

    private fun adjustMediaSize(preview: View, target: View) {
        val parent = preview.parent as? ViewGroup ?: return
        val compact = parent.height in 1 until context.dp(240)
        val targetW = context.dp(if (compact) 128 else 160)
        val targetH = context.dp(if (compact) 72 else 90)
        val lp = target.layoutParams
        if (lp != null && (lp.width != targetW || lp.height != targetH)) {
            lp.width = targetW
            lp.height = targetH
            target.layoutParams = lp
        }
    }

    private fun requestThumb(
        preview: View,
        thumb: ImageView,
        position: Long,
        duration: Long,
        debounceMs: Long
    ) {
        val bucket = FrameThumbnailer.bucketOf(position, duration)
        val cached = scrubCachedThumb?.invoke(bucket)
        if (cached != null) {
            thumbJob?.cancel()
            if (inFlightBucketMs != -1L) {
                liveDispatchGeneration++
                inFlightBucketMs = -1L
                scrubOnEnd?.invoke()
            }
            queuedBucketMs = -1L
            requestedBucketMs = bucket
            displayedBucketMs = bucket
            hasRenderedFrameInScrub = true
            scrubMediaFrameView?.visibility = View.VISIBLE
            scrubLoadingView?.visibility = View.GONE
            showThumbBitmap(preview, thumb, cached)
            return
        }

        val liveRequester = scrubOnRequestThumb
        if (liveRequester != null) {
            if (scrubCanShowMedia?.invoke() != true) {
                scrubMediaFrameView?.visibility = View.GONE
                scrubLoadingView?.visibility = View.GONE
                return
            }
            // 让 TextureView 处于可见状态，系统才会创建硬件 SurfaceTexture 供解码器渲染；
            // 同时在尚未拿到本次拖动的新帧前保持遮罩层不透明，杜绝显存残留上次拖动的旧画面。
            if (scrubMediaFrameView?.isVisible != true) {
                scrubTextureCoverView?.visibility = View.VISIBLE
                scrubMediaFrameView?.visibility = View.VISIBLE
                repositionOnNextPass(preview)
            }
            if (displayedBucketMs != bucket) {
                scrubLoadingView?.visibility = View.VISIBLE
                if (thumb.isVisible) {
                    thumb.alpha = 0.5f
                } else {
                    scrubTextureCoverView?.visibility = View.VISIBLE
                }
            }
            // 领先 + 尾随节流：空闲时立即抓取首帧，抓帧中不强行打断而是排队追最新落点，
            // 让手指持续拖动时也能连贯刷新画面。
            if (inFlightBucketMs == -1L) {
                dispatchLiveFrame(preview, thumb, liveRequester, bucket)
            } else if (inFlightBucketMs != bucket) {
                queuedBucketMs = bucket
            }
            return
        }

        val suspendThumb = scrubOnThumb ?: return
        if (bucket == requestedBucketMs && thumbJob?.isActive == true) return
        requestedBucketMs = bucket
        thumbJob?.cancel()
        thumbJob = findViewTreeLifecycleOwner()?.lifecycleScope?.launch {
            try {
                if (debounceMs > 0L) delay(debounceMs)
                val frame = suspendThumb(bucket) ?: return@launch
                if (preview.isVisible) {
                    hasRenderedFrameInScrub = true
                    displayedBucketMs = bucket
                    scrubMediaFrameView?.visibility = View.VISIBLE
                    showThumbBitmap(preview, thumb, frame)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 抓帧失败时保持时间文本提示
            }
        }
    }

    private fun dispatchLiveFrame(
        preview: View,
        thumb: ImageView,
        liveRequester: (Long, (Bitmap?, Boolean) -> Unit) -> Unit,
        bucket: Long
    ) {
        inFlightBucketMs = bucket
        val gen = ++liveDispatchGeneration
        liveRequester(bucket) { frame, renderedLive ->
            if (gen != liveDispatchGeneration || !preview.isVisible) return@liveRequester
            inFlightBucketMs = -1L
            when {
                frame != null -> {
                    hasRenderedFrameInScrub = true
                    displayedBucketMs = bucket
                    scrubTextureCoverView?.visibility = View.VISIBLE
                    showThumbBitmap(preview, thumb, frame)
                }
                renderedLive -> {
                    hasRenderedFrameInScrub = true
                    displayedBucketMs = bucket
                    scrubTextureCoverView?.visibility = View.GONE
                    thumb.alpha = 1f
                    thumb.visibility = View.GONE
                }
            }
            val next = queuedBucketMs
            queuedBucketMs = -1L
            if (next >= 0L && next != bucket) {
                val cachedNext = scrubCachedThumb?.invoke(next)
                if (cachedNext != null) {
                    displayedBucketMs = next
                    hasRenderedFrameInScrub = true
                    scrubLoadingView?.visibility = View.GONE
                    showThumbBitmap(preview, thumb, cachedNext)
                } else {
                    scrubLoadingView?.visibility = View.VISIBLE
                    if (thumb.isVisible) thumb.alpha = 0.5f
                    dispatchLiveFrame(preview, thumb, liveRequester, next)
                }
            } else {
                scrubLoadingView?.visibility = View.GONE
                thumb.alpha = 1f
                if (!hasRenderedFrameInScrub && frame == null && !renderedLive) {
                    scrubMediaFrameView?.visibility = View.GONE
                    repositionOnNextPass(preview)
                }
            }
        }
    }

    private fun showThumbBitmap(preview: View, thumb: ImageView, frame: Bitmap) {
        thumb.alpha = 1f
        thumb.setImageBitmap(frame)
        if (!thumb.isVisible) {
            thumb.visibility = View.VISIBLE
            repositionOnNextPass(preview)
        }
    }

    private fun repositionOnNextPass(preview: View) {
        preview.post {
            if (preview.isVisible && scrubLastPosition >= 0L) {
                positionScrubPreview(preview, scrubLastPosition, scrubDurationMs?.invoke() ?: 0L)
            }
        }
    }

    private fun positionScrubPreview(preview: View, position: Long, duration: Long) {
        if (duration <= 0L) return
        val parent = preview.parent as? ViewGroup ?: return
        val barWidth = timelineBar.width - timelineBar.paddingStart - timelineBar.paddingEnd
        if (barWidth <= 0 || preview.width == 0 || parent.width == 0 || parent.height == 0) return

        val (barLeftInParent, barTopInParent) = offsetRelativeTo(timelineBar, parent)
        val ratio = (position.toDouble() / duration).coerceIn(0.0, 1.0)
        val targetX = barLeftInParent + timelineBar.paddingStart + barWidth * ratio
        val margin = context.dp(8)
        val maxLeft = (parent.width - preview.width - margin).coerceAtLeast(margin)
        preview.translationX = (targetX - preview.width / 2f).roundToInt()
            .coerceIn(margin, maxLeft).toFloat()

        // 垂直方向将预览底边贴在时间轴真实顶部上方 8dp，并钳位防止顶出视频区上沿。
        val topPadding = context.dp(4)
        val desiredBottom = barTopInParent - context.dp(8)
        val clampedBottom = if (desiredBottom - preview.height < topPadding) {
            (preview.height + topPadding).coerceAtMost(parent.height)
        } else {
            desiredBottom
        }
        val lift = (parent.height - clampedBottom).coerceAtLeast(0)
        preview.translationY = -lift.toFloat()
    }

    private fun offsetRelativeTo(child: View, ancestor: ViewGroup): Pair<Int, Int> {
        var x = 0
        var y = 0
        var current: View? = child
        while (current != null && current !== ancestor) {
            x += current.left
            y += current.top
            current = current.parent as? View
        }
        return x to y
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
enum class PlayerDisplayMode(val title: String, val description: String, val resizeMode: Int, val aspectRatio: Float? = null) {
    FIT("原始比例", "完整显示画面，必要时保留黑边", AspectRatioFrameLayout.RESIZE_MODE_FIT),
    ZOOM("等比铺满", "保持比例，裁去超出屏幕的边缘", AspectRatioFrameLayout.RESIZE_MODE_ZOOM),
    FILL("拉伸全屏", "填满屏幕，画面可能变形", AspectRatioFrameLayout.RESIZE_MODE_FILL),
    RATIO_16_9("16:9", "按 16:9 显示，可能改变原始比例", AspectRatioFrameLayout.RESIZE_MODE_FIT, 16f / 9f),
    RATIO_4_3("4:3", "按 4:3 显示，可能改变原始比例", AspectRatioFrameLayout.RESIZE_MODE_FIT, 4f / 3f);

    companion object {
        fun fromStored(value: String?) = entries.firstOrNull { it.name == value } ?: FIT
    }
}
