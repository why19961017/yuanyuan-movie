package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.ui.PlayerGestureLayout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class PlayerGestureTest {

    private fun layout(
        onSpeedStart: (Float) -> Unit = {},
        onSpeedEnd: () -> Unit = {},
        onSeekPreview: (Long, Long, Long) -> Unit = { _, _, _ -> },
        onDoubleTap: (Long) -> Unit = {},
        onSeekCommit: (Long) -> Unit = {},
        onVerticalStart: (Boolean) -> Unit = {},
        onVerticalMove: (Float) -> Unit = {},
        onLockedTap: () -> Unit = {}
    ): PlayerGestureLayout {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val layout = PlayerGestureLayout(ctx)
        layout.measure(
            View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(500, View.MeasureSpec.EXACTLY)
        )
        layout.layout(0, 0, 1000, 500)
        layout.listener = object : PlayerGestureLayout.Listener {
            override fun currentPositionMs() = 10_000L
            override fun durationMs() = 120_000L
            override fun isPlaying() = true
            override fun onSeekStart() = Unit
            override fun onSeekPreview(targetMs: Long, durationMs: Long, deltaMs: Long) {
                onSeekPreview(targetMs, durationMs, deltaMs)
            }
            override fun onSeekCommit(targetMs: Long) = onSeekCommit(targetMs)
            override fun onSpeedStart(speed: Float) = onSpeedStart(speed)
            override fun onSpeedEnd() = onSpeedEnd()
            override fun onDoubleTap(deltaMs: Long, x: Float) = onDoubleTap(deltaMs)
            override fun onVerticalStart(brightness: Boolean) = onVerticalStart(brightness)
            override fun onVerticalMove(delta: Float) = onVerticalMove(delta)
            override fun onLockedTap() = onLockedTap()
        }
        return layout
    }

    @Test
    fun horizontalDragPreviewsAndCommitsSeek() {
        var preview = -1L
        val layout = layout(onSeekPreview = { target, _, _ -> preview = target })
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 500f, 180f, 0)
        val move = MotionEvent.obtain(0, 20, MotionEvent.ACTION_MOVE, 800f, 180f, 0)
        val up = MotionEvent.obtain(0, 40, MotionEvent.ACTION_UP, 800f, 180f, 0)
        assertTrue(layout.dispatchTouchEvent(down))
        assertTrue(layout.dispatchTouchEvent(move))
        assertTrue(layout.dispatchTouchEvent(up))

        // 300px / 1000px × 120s = 36s，起点 10s -> 46s。
        assertEquals(46_000L, preview)
        down.recycle(); move.recycle(); up.recycle()
    }

    @Test
    fun longPressStartsTwoXAndReleaseRestores() {
        var startedSpeed = -1f
        var ended = false
        val layout = layout(
            onSpeedStart = { startedSpeed = it },
            onSpeedEnd = { ended = true }
        )
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 500f, 200f, 0)
        layout.dispatchTouchEvent(down)
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        assertEquals("长按必须是固定 2x", 2f, startedSpeed, 0.01f)

        val up = MotionEvent.obtain(0, 700, MotionEvent.ACTION_UP, 500f, 200f, 0)
        layout.dispatchTouchEvent(up)
        assertTrue(ended)
        down.recycle(); up.recycle()
    }

    @Test
    fun verticalDragAfterLongPressKeepsTwoXAndNeverChangesSpeed() {
        var startedSpeed = -1f
        var preview = -1L
        var ended = false
        val layout = layout(
            onSpeedStart = { startedSpeed = it },
            onSpeedEnd = { ended = true },
            onSeekPreview = { target, _, _ -> preview = target }
        )
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 500f, 250f, 0)
        layout.dispatchTouchEvent(down)
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        assertEquals(2f, startedSpeed, 0.01f)

        val moveUp = MotionEvent.obtain(0, 700, MotionEvent.ACTION_MOVE, 500f, 150f, 0)
        layout.dispatchTouchEvent(moveUp)
        assertEquals("向上拖动不允许改倍速", 2f, startedSpeed, 0.01f)
        assertEquals("长按状态不允许进入快进预览", -1L, preview)

        val up = MotionEvent.obtain(0, 800, MotionEvent.ACTION_UP, 500f, 150f, 0)
        layout.dispatchTouchEvent(up)
        assertTrue("松手必须恢复原倍速", ended)
        down.recycle(); moveUp.recycle(); up.recycle()
    }

    @Test
    fun doubleTapLeftAndRightSeekByTenSeconds() {
        var delta = Long.MAX_VALUE
        val layout = layout(onDoubleTap = { delta = it })
        fun tap(x: Float, startMs: Long): Boolean {
            val down = MotionEvent.obtain(0, startMs, MotionEvent.ACTION_DOWN, x, 200f, 0)
            val up = MotionEvent.obtain(0, startMs + 40, MotionEvent.ACTION_UP, x, 200f, 0)
            val handled = layout.dispatchTouchEvent(down) and layout.dispatchTouchEvent(up)
            down.recycle(); up.recycle()
            return handled
        }
        tap(100f, 0)
        tap(100f, 100)
        assertEquals("左侧双击应快退 10 秒", -10_000L, delta)

        delta = Long.MAX_VALUE
        tap(900f, 1000)
        tap(900f, 1100)
        assertEquals("右侧双击应快进 10 秒", 10_000L, delta)
    }
    private fun drag(view: PlayerGestureLayout, x: Float, y: Float, endX: Float, endY: Float,
                     endAction: Int = MotionEvent.ACTION_UP) {
        listOf(Triple(MotionEvent.ACTION_DOWN, x, y), Triple(MotionEvent.ACTION_MOVE, endX, endY),
            Triple(endAction, endX, endY)).forEachIndexed { index, value ->
            val event = MotionEvent.obtain(0, index * 20L, value.first, value.second, value.third, 0)
            view.dispatchTouchEvent(event)
            event.recycle()
        }
    }

    @Test fun fullscreenLeftUpControlsBrightnessAndRightDownControlsVolume() {
        var brightness: Boolean? = null
        var delta = 0f
        val view = layout(onVerticalStart = { brightness = it }, onVerticalMove = { delta = it })
        view.fullscreenGestures = true
        drag(view, 250f, 240f, 255f, 180f)
        assertEquals(true, brightness)
        assertTrue(delta > 0)
        drag(view, 750f, 200f, 745f, 270f)
        assertEquals(false, brightness)
        assertTrue(delta < 0)
    }

    @Test fun portraitVerticalDragDoesNotChangeVolumeOrSeek() {
        var changes = 0
        val view = layout(onVerticalStart = { changes++ }, onSeekCommit = { changes++ })
        drag(view, 250f, 200f, 252f, 280f)
        assertEquals(0, changes)
    }

    @Test fun cancelledHorizontalDragDoesNotSeek() {
        var commits = 0
        val view = layout(onSeekCommit = { commits++ })
        drag(view, 500f, 200f, 800f, 200f, MotionEvent.ACTION_CANCEL)
        assertEquals(0, commits)
    }

    @Test fun lockedScreenIgnoresPlayerGestures() {
        var changes = 0
        val view = layout(onVerticalStart = { changes++ }, onSeekCommit = { changes++ }, onDoubleTap = { changes++ })
        view.fullscreenGestures = true
        view.gesturesLocked = true
        drag(view, 250f, 240f, 250f, 180f)
        drag(view, 500f, 200f, 800f, 200f)
        assertEquals(0, changes)
    }

    @Test fun lockedTapOnlyWakesLockControl() {
        var wakeups = 0
        var changes = 0
        val view = layout(onLockedTap = { wakeups++ }, onSpeedStart = { changes++ },
            onVerticalStart = { changes++ }, onSeekCommit = { changes++ }, onDoubleTap = { changes++ })
        view.gesturesLocked = true
        view.fullscreenGestures = true
        repeat(2) { drag(view, 500f, 200f, 500f, 200f) }
        assertEquals(2, wakeups)
        assertEquals(0, changes)
        assertTrue(view.gesturesLocked)
    }

    @Test fun lockedDragCancelAndLongPressDoNotWakeControl() {
        var wakeups = 0
        val view = layout(onLockedTap = { wakeups++ })
        view.gesturesLocked = true
        drag(view, 500f, 200f, 800f, 200f)
        drag(view, 500f, 200f, 500f, 280f)
        drag(view, 500f, 200f, 500f, 200f, MotionEvent.ACTION_CANCEL)
        val down = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, 500f, 200f, 0)
        val up = MotionEvent.obtain(0, 600, MotionEvent.ACTION_UP, 500f, 200f, 0)
        view.dispatchTouchEvent(down)
        view.dispatchTouchEvent(up)
        down.recycle(); up.recycle()
        assertEquals(0, wakeups)
        drag(view, 500f, 200f, 500f, 200f)
        assertEquals("取消后下一次轻点仍有效", 1, wakeups)
    }

    @Test fun horizontalDirectionStaysLockedWhenFingerMovesVerticallyLater() {
        var verticals = 0
        var commits = 0
        val view = layout(onVerticalStart = { verticals++ }, onSeekCommit = { commits++ })
        view.fullscreenGestures = true
        listOf(Triple(MotionEvent.ACTION_DOWN, 500f, 200f), Triple(MotionEvent.ACTION_MOVE, 650f, 205f),
            Triple(MotionEvent.ACTION_MOVE, 650f, 400f), Triple(MotionEvent.ACTION_UP, 650f, 400f)).forEachIndexed { index, value ->
            val event = MotionEvent.obtain(0, index * 20L, value.first, value.second, value.third, 0)
            view.dispatchTouchEvent(event); event.recycle()
        }
        assertEquals(0, verticals)
        assertEquals(1, commits)
    }

}
