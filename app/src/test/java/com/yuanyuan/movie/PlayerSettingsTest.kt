package com.yuanyuan.movie

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.View
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AspectPlayerView
import com.yuanyuan.movie.ui.PlayerDisplayMode
import com.yuanyuan.movie.ui.PlaybackSegments
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PlayerSettingsTest {
    @Test fun allAspectModesApplyAndRestoreNaturalRatio() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val view = AspectPlayerView(ctx)
        val content = view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        val update = AspectPlayerView::class.java.getDeclaredMethod("onContentAspectRatioChanged", AspectRatioFrameLayout::class.java, Float::class.javaPrimitiveType)
            .apply { isAccessible = true }
        update.invoke(view, content, 2.35f)
        for (mode in PlayerDisplayMode.entries) {
            view.displayMode = mode
            assertEquals(mode.resizeMode, view.resizeMode)
            view.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 1200, 700)
            val expected = if (mode == PlayerDisplayMode.FILL) 1200f / 700 else mode.aspectRatio ?: 2.35f
            assertEquals(expected, content.width.toFloat() / content.height, 0.01f)
        }
        view.displayMode = PlayerDisplayMode.FIT
        view.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1200, 700)
        assertEquals(2.35f, content.width.toFloat() / content.height, 0.01f)
        assertEquals(PlayerDisplayMode.FIT, PlayerDisplayMode.fromStored("old_invalid_value"))
    }

    @Test fun fixedRatiosActuallyChangeVideoFrameDimensions() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val view = AspectPlayerView(ctx)
        val content = view.findViewById<AspectRatioFrameLayout>(androidx.media3.ui.R.id.exo_content_frame)
        for (mode in listOf(PlayerDisplayMode.RATIO_16_9, PlayerDisplayMode.RATIO_4_3)) {
            view.displayMode = mode
            view.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(700, View.MeasureSpec.EXACTLY))
            view.layout(0, 0, 1200, 700)
            assertEquals(mode.aspectRatio!!, content.width.toFloat() / content.height, 0.01f)
        }
    }

    @Test fun skipPreferencesArePerTitleAndBounded() {
        Prefs.init(ApplicationProvider.getApplicationContext())
        val one = Movie(name = "测试剧甲")
        val two = Movie(name = "测试剧乙")
        Prefs.saveSkipTimes(one, 90, 120)
        assertEquals(90 to 120, Prefs.skipTimes(one))
        assertEquals(0 to 0, Prefs.skipTimes(two))
        Prefs.saveSkipTimes(one, -1, 9999)
        assertEquals(0 to 600, Prefs.skipTimes(one))
    }

    @Test fun introAndOutroCannotConsumeShortVideo() {
        assertFalse(PlaybackSegments.canSkip(-1, 10, 10))
        assertFalse(PlaybackSegments.canSkip(30_000, 10, 10))
        assertFalse(PlaybackSegments.canSkip(45_000, 60, 30))
        assertTrue(PlaybackSegments.canSkip(1_800_000, 90, 120))
    }
}
