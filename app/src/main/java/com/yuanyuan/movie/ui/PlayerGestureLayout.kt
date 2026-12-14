package com.yuanyuan.movie.ui

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.min

/** 播放手势按首次明确方向锁定；纵向仅全屏启用，左右半屏分别控制亮度和音量。 */
class PlayerGestureLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    companion object {
        internal const val BOOST_SPEED = 2f
    }

    interface Listener {
        fun currentPositionMs(): Long
        fun durationMs(): Long
        fun isPlaying(): Boolean
        fun onSeekStart()
        fun onSeekPreview(targetMs: Long, durationMs: Long, deltaMs: Long)
        fun onSeekCommit(targetMs: Long)
        fun onSpeedStart(speed: Float)
        fun onSpeedEnd()
        fun isSpeedLocked(): Boolean = false
        fun onSpeedLock() {}
        fun onSpeedUnlock() {}
        /** 双击：deltaMs 为 -10s/+10s；0 表示双击中央播放/暂停。 */
        fun onDoubleTap(deltaMs: Long, x: Float)
        fun onVerticalStart(brightness: Boolean) {}
        fun onVerticalMove(delta: Float) {}
        fun onVerticalEnd() {}
        fun onGestureCancelled() {}
        fun onLockedTap() {}
    }

    var listener: Listener? = null
    var fullscreenGestures = false
    var gesturesLocked = false
        set(value) { cancelActiveGesture(); field = value }


    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
    private val topGuard = 56f * resources.displayMetrics.density
    private val bottomGuard = 72f * resources.displayMetrics.density
    private val speedLockDistance = maxOf(touchSlop * 2f, 32f * resources.displayMetrics.density)
    private val doubleTapSlop = 100f * resources.displayMetrics.density
    private val maxSeekMs = 120_000L

    private var downX = 0f
    private var downY = 0f
    private var tracking = false
    private var statusTouch = false
    private var seeking = false
    private var vertical = false
    private var speedMode = false
    private var canLockSpeed = false
    private var doubleTapMode = false
    private var doubleTapDelta = 0L
    private var lastTapUpAt = 0L
    private var lastTapX = 0f
    private var lastTapY = 0f
    private var seekStartMs = 0L
    private var seekDurationMs = 0L
    private var seekTargetMs = 0L

    private val longPressRunnable = Runnable {
        val l = listener ?: return@Runnable
        if (!tracking || seeking || vertical || speedMode || gesturesLocked) return@Runnable
        val unlocking = l.isSpeedLocked()
        if (!unlocking && (!l.isPlaying() || l.durationMs() <= 0L)) return@Runnable
        clearTapMemory()
        speedMode = true
        canLockSpeed = !unlocking
        cancelChildTouch()
        if (unlocking) l.onSpeedUnlock() else l.onSpeedStart(BOOST_SPEED)
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            val ids = intArrayOf(com.yuanyuan.movie.R.id.playbackStatus,
                com.yuanyuan.movie.R.id.fullscreenHeader, com.yuanyuan.movie.R.id.btnPlayerLock,
                com.yuanyuan.movie.R.id.playerBottomControls)
            statusTouch = ids.any { id ->
                val control = findViewById<android.view.View>(id)
                val bounds = android.graphics.Rect()
                control?.isShown == true && control.getGlobalVisibleRect(bounds) &&
                    bounds.contains(ev.rawX.toInt(), ev.rawY.toInt())
            }
        }
        if (statusTouch) {
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) statusTouch = false
            return super.dispatchTouchEvent(ev)
        }
        if (gesturesLocked) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x
                    downY = ev.y
                    tracking = ev.pointerCount == 1
                }
                MotionEvent.ACTION_MOVE -> {
                    if (ev.pointerCount > 1 || abs(ev.x - downX) > touchSlop || abs(ev.y - downY) > touchSlop) tracking = false
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_CANCEL -> tracking = false
                MotionEvent.ACTION_UP -> {
                    if (tracking && ev.eventTime - ev.downTime < longPressTimeout &&
                        abs(ev.x - downX) <= touchSlop && abs(ev.y - downY) <= touchSlop) listener?.onLockedTap()
                    tracking = false
                }
            }
            return true
        }
        val l = listener ?: return super.dispatchTouchEvent(ev)
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (ev.pointerCount > 1) {
                    resetGesture()
                    return super.dispatchTouchEvent(ev)
                }
                downX = ev.x
                downY = ev.y
                val controls = findViewById<android.view.View>(com.yuanyuan.movie.R.id.playerBottomControls)
                val guard = if (controls?.isShown == true) maxOf(bottomGuard, controls.height.toFloat()) else bottomGuard
                val inVideo = height > 0 &&
                    ev.y > topGuard &&
                    ev.y < height - guard &&
                    ev.x > 12f * resources.displayMetrics.density &&
                    ev.x < width - 12f * resources.displayMetrics.density
                if (!inVideo) return super.dispatchTouchEvent(ev)
                if (isSecondTap(ev, inVideo)) {
                    // 第二下点击：吃掉 down/up，不把点击传给 PlayerView，避免控制层被双击重复切换。
                    resetGesture()
                    tracking = true
                    doubleTapMode = true
                    doubleTapDelta = when {
                        ev.x < width / 3f -> -10_000L
                        ev.x > width * 2f / 3f -> 10_000L
                        else -> 0L
                    }
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    return true
                }
                tracking = true
                seeking = false
                speedMode = false
                doubleTapMode = false
                doubleTapDelta = 0L
                seekTargetMs = 0L
                // 先把 down 交给 PlayerView，保留控制层点击；父层仍接管后续事件。
                super.dispatchTouchEvent(ev)
                handler.postDelayed(longPressRunnable, longPressTimeout)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (!tracking) return super.dispatchTouchEvent(ev)
                if (ev.pointerCount > 1) {
                    cancelGesture()
                    return super.dispatchTouchEvent(ev)
                }
                val dx = ev.x - downX
                val dy = ev.y - downY
                if (doubleTapMode) {
                    // 双击后如果明显拖动，按双击取消处理，不触发 seek。
                    if (abs(dx) > touchSlop * 2 || abs(dy) > touchSlop * 2) {
                        doubleTapMode = false
                        doubleTapDelta = 0L
                    }
                    return true
                }
                if (speedMode) {
                    if (canLockSpeed && dy >= speedLockDistance && dy > abs(dx) * 1.2f) {
                        canLockSpeed = false
                        l.onSpeedLock()
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    return true
                }
                if (!seeking && !vertical && fullscreenGestures && abs(dy) > touchSlop && abs(dy) > abs(dx) * 1.2f) {
                    handler.removeCallbacks(longPressRunnable)
                    clearTapMemory()
                    cancelChildTouch()
                    vertical = true
                    l.onVerticalStart(downX < width / 2f)
                }
                if (vertical) {
                    l.onVerticalMove((-dy / (height * 0.65f).coerceAtLeast(1f)).coerceIn(-1f, 1f))
                    return true
                }
                if (!seeking && abs(dx) > touchSlop && abs(dx) > abs(dy) * 1.2f) {
                    handler.removeCallbacks(longPressRunnable)
                    clearTapMemory()
                    seeking = true
                    seekStartMs = l.currentPositionMs().coerceAtLeast(0L)
                    seekDurationMs = l.durationMs()
                    if (seekDurationMs <= 0L) {
                        seeking = false
                        return true
                    }
                    cancelChildTouch()
                    l.onSeekStart()
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (seeking) {
                    val width = width.toFloat().coerceAtLeast(1f)
                    val delta = (dx / width * min(seekDurationMs, maxSeekMs)).toLong()
                    seekTargetMs = (seekStartMs + delta).coerceIn(0L, seekDurationMs)
                    l.onSeekPreview(seekTargetMs, seekDurationMs, seekTargetMs - seekStartMs)
                    return true
                }
                if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                    handler.removeCallbacks(longPressRunnable)
                }
                super.dispatchTouchEvent(ev)
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (!tracking) return super.dispatchTouchEvent(ev)
                handler.removeCallbacks(longPressRunnable)
                if (doubleTapMode) {
                    l.onDoubleTap(doubleTapDelta, ev.x)
                    clearTapMemory()
                    resetGesture()
                    return true
                }
                if (vertical) {
                    l.onVerticalEnd()
                    resetGesture()
                    return true
                }
                if (seeking) {
                    l.onSeekCommit(seekTargetMs)
                    resetGesture()
                    return true
                }
                if (speedMode) {
                    l.onSpeedEnd()
                    resetGesture()
                    return true
                }
                // 普通点击：让 PlayerView 收到 up，暂停/设置/全屏等按钮照常工作。
                super.dispatchTouchEvent(ev)
                rememberTap(ev)
                resetGesture()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (tracking) cancelGesture()
                return super.dispatchTouchEvent(ev)
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelGesture()
                super.dispatchTouchEvent(ev)
                return true
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun cancelGesture() {
        handler.removeCallbacks(longPressRunnable)
        if (seeking) listener?.onGestureCancelled()
        if (vertical) listener?.onVerticalEnd()
        if (speedMode) listener?.onSpeedEnd()
        clearTapMemory()
        resetGesture()
    }

    private fun resetGesture() {
        handler.removeCallbacks(longPressRunnable)
        tracking = false
        seeking = false
        vertical = false
        speedMode = false
        canLockSpeed = false
        doubleTapMode = false
        doubleTapDelta = 0L
        seekStartMs = 0L
        seekDurationMs = 0L
        seekTargetMs = 0L
    }


    private fun rememberTap(ev: MotionEvent) {
        lastTapUpAt = SystemClock.uptimeMillis()
        lastTapX = ev.x
        lastTapY = ev.y
    }

    private fun clearTapMemory() {
        lastTapUpAt = 0L
        lastTapX = 0f
        lastTapY = 0f
    }

    private fun isSecondTap(ev: MotionEvent, inVideo: Boolean): Boolean {
        if (!inVideo || lastTapUpAt <= 0L) return false
        val elapsed = SystemClock.uptimeMillis() - lastTapUpAt
        if (elapsed > ViewConfiguration.getDoubleTapTimeout()) return false
        return abs(ev.x - lastTapX) <= doubleTapSlop && abs(ev.y - lastTapY) <= doubleTapSlop
    }
    /** 多指、页面退出或系统中断时不提交尚未确认的快进。 */
    fun cancelActiveGesture() = cancelGesture()

    private fun cancelChildTouch() {
        val event = MotionEvent.obtain(0, SystemClock.uptimeMillis(), MotionEvent.ACTION_CANCEL, downX, downY, 0)
        super.dispatchTouchEvent(event)
        event.recycle()
    }

    override fun onDetachedFromWindow() {
        cancelActiveGesture()
        super.onDetachedFromWindow()
    }
}
