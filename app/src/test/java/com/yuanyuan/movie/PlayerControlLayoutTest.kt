package com.yuanyuan.movie

import android.content.Context
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.media3.ui.PlayerView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w891dp-h411dp-land-xxhdpi")
class PlayerControlLayoutTest {
    @Test fun timelineAndActionButtonsHaveSeparateRows() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val root = LayoutInflater.from(ctx).inflate(R.layout.player_control_view, null, false)
        root.findViewById<View>(R.id.fullscreenActions).visibility = View.VISIBLE
        root.findViewById<View>(androidx.media3.ui.R.id.exo_settings).visibility = View.GONE
        val density = ctx.resources.displayMetrics.density
        val w = (760 * density).toInt(); val h = (360 * density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val progress = root.findViewById<View>(androidx.media3.ui.R.id.exo_progress_placeholder)
        val play = root.findViewById<View>(androidx.media3.ui.R.id.exo_play_pause)
        val p = Rect(); val b = Rect()
        progress.getGlobalVisibleRect(p); play.getGlobalVisibleRect(b)
        assertTrue("进度条与按钮不得重叠", p.bottom <= b.top)
        assertTrue("时间轴应保持足够宽度", p.width() > w / 2)
        listOf(R.id.btnPlayerNext, R.id.btnPlayerSkip, R.id.btnPlayerSources, R.id.btnPlayerSpeed, R.id.btnPlayerEpisodes).forEach {
            val button = root.findViewById<View>(it)
            val bounds = Rect()
            assertTrue(button.getGlobalVisibleRect(bounds))
            assertTrue(bounds.height() >= 48 * density)
            assertTrue(bounds.right <= w)
        }
    }

    @Test fun media3BindsTimelineAndAllFullscreenShortcutsExist() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_player, null, false)
        val player = root.findViewById<PlayerView>(R.id.playerView)
        assertNotNull(player.findViewById<View>(androidx.media3.ui.R.id.exo_progress))
        listOf(R.id.btnSleepTimer, R.id.btnPictureInPicture, R.id.btnStretch, R.id.btnFullscreenCast,
            R.id.btnRotatePlayer, R.id.btnPlayerLock).forEach {
            val button = root.findViewById<View>(it)
            assertNotNull(button)
            assertTrue(button.layoutParams.width >= 48 * ctx.resources.displayMetrics.density)
            assertFalse(button.contentDescription.isNullOrBlank())
        }
    }
    @Test fun scrubPreviewStartsHiddenAndStaysClearOfTheTimeline() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val root = LayoutInflater.from(ctx).inflate(R.layout.player_control_view, null, false)
        val density = ctx.resources.displayMetrics.density
        val w = (760 * density).toInt(); val h = (360 * density).toInt()
        root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, w, h)
        val preview = root.findViewById<View>(R.id.scrubPreview)
        assertNotNull("拖动预览应存在", preview)
        assertEquals("未拖动时必须隐藏", View.GONE, preview.visibility)
        assertFalse("预览不得拦截进度条触摸", preview.isClickable)
        assertFalse("预览不得抢焦点", preview.isFocusable)
        // 缩略图默认隐藏：抓不到帧时只显示时间文本。
        assertEquals(View.GONE, root.findViewById<View>(R.id.ivScrubThumb).visibility)
        // 设为可见后确认不与时间轴重叠，避免遮挡拖动区域。
        preview.visibility = View.VISIBLE
        val bubble = Rect(); val timeline = Rect()
        preview.getGlobalVisibleRect(bubble)
        root.findViewById<View>(androidx.media3.ui.R.id.exo_progress_placeholder).getGlobalVisibleRect(timeline)
        assertTrue("预览应位于时间轴上方", bubble.bottom <= timeline.top)
    }

    @Test fun smallVideoKeepsItsBottomControlsVisible() {
        val controller = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup()
        try {
            val activity = controller.get()
            val ctx = ContextThemeWrapper(activity, R.style.Theme_Yuanyuan)
            // 验证应用实际使用的自定义控制布局，而非 Media3 的默认布局。
            val root = LayoutInflater.from(ctx).inflate(R.layout.activity_player, null, false)
            activity.setContentView(root)
            val actual = root.findViewById<PlayerView>(R.id.playerView)
            actual.setControllerAnimationEnabled(false)
            root.findViewById<View>(R.id.videoBox).layoutParams.height = (180 * ctx.resources.displayMetrics.density).toInt()
            root.measure(View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2000, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, 960, 2000)
            actual.showController()
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            assertEquals(View.VISIBLE, actual.findViewById<View>(R.id.playerBottomControls).visibility)
            assertTrue(actual.findViewById<View>(androidx.media3.ui.R.id.exo_progress).height > 0)
        } finally { controller.pause().stop().destroy() }
    }

}
