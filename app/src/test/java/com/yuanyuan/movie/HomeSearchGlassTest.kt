package com.yuanyuan.movie

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Paint
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.FragmentHomeBinding
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.AppleMotion
import com.yuanyuan.movie.ui.home.HomeHeaderController
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w320dp-h640dp-notnight-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeSearchGlassTest {
    private fun withHeader(
        mode: Prefs.AppThemeMode,
        test: (FragmentHomeBinding, HomeHeaderController) -> Unit
    ) {
        val app = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(app)
        val previous = Prefs.themeMode
        try {
            Prefs.themeMode = mode
            val ctx = ContextThemeWrapper(app, AppTheme.themeRes(mode))
            val views = FragmentHomeBinding.inflate(LayoutInflater.from(ctx))
            val header = HomeHeaderController(views, false, { true }, {}, {}, {}, {}, {})
            try {
                views.homeTopBar.layout(0, 0, 320, 100)
                views.searchGlassCapsule.layout(0, 0, 284, 50)
                test(views, header)
            } finally {
                header.release()
            }
        } finally {
            Prefs.themeMode = previous
        }
    }

    private fun veil(views: FragmentHomeBinding): Paint? =
        ReflectionHelpers.getField(views.searchGlassCapsule, "searchVeilPaint")

    @Test fun reversibleMaterialSharesTheHeaderPositionNotTheElapsedTime() {
        withHeader(Prefs.AppThemeMode.LIQUID_GLASS) { views, header ->
            assertTrue(AppleMotion.animationsEnabled())
            assertNull(veil(views))
            val hintColor = views.tvSearchHint.currentTextColor
            val normal = views.searchGlassCapsule.glassTintColor
            val rim = ReflectionHelpers.getField<Paint>(views.searchGlassCapsule, "innerRimPaint")
            val initialShader = rim.shader
            header.onScrolled(25, true)
            val paint = requireNotNull(veil(views))
            assertEquals(normal and 0xFFFFFF, paint.color and 0xFFFFFF)
            assertEquals(6, paint.alpha)
            for ((dy, expected) in listOf(25 to 20, 25 to 34, 25 to 40, -25 to 34,
                -25 to 20, -25 to 6, -25 to 0)) {
                header.onScrolled(dy, true)
                assertSame(paint, veil(views))
                assertSame(initialShader, rim.shader)
                assertEquals(expected, paint.alpha)
                assertEquals(255 - expected, rim.alpha)
                assertEquals(hintColor, views.tvSearchHint.currentTextColor)
                assertEquals(1f, views.searchGlassCapsule.alpha, 0f)
                assertEquals(1f, views.btnSearchQuick.alpha, 0f)
            }
            header.onScrolled(100, true)
            assertEquals(40, paint.alpha)
            assertEquals(-56f, views.btnSearchQuick.translationX, 0.01f)
            assertEquals(90f, views.ivHomeSkin.rotation, 0.01f)
            header.resetHeaderCollapse()
            assertEquals(0, paint.alpha)
            assertEquals(255, rim.alpha)
        }
    }

    @Test fun disablingMotionClearsTheVeilAndStillSnapsTheSearchHitArea() {
        withHeader(Prefs.AppThemeMode.LIQUID_GLASS) { views, header ->
            header.onScrolled(40, true)
            val paint = requireNotNull(veil(views))
            val previous = ReflectionHelpers.getStaticField<Float>(ValueAnimator::class.java, "sDurationScale")
            try {
                ReflectionHelpers.setStaticField(ValueAnimator::class.java, "sDurationScale", 0f)
                assertFalse(AppleMotion.animationsEnabled())
                header.onScrolled(30, true)
                header.onScrollIdle(true)
                assertEquals(0, paint.alpha)
                assertEquals(-56f, views.btnSearchQuick.translationX, 0.01f)
                shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
                assertEquals(0, paint.alpha)
                assertEquals(-56f, views.btnSearchQuick.translationX, 0.01f)
            } finally {
                ReflectionHelpers.setStaticField(ValueAnimator::class.java, "sDurationScale", previous)
            }
        }
    }

    @Test fun otherThemesKeepTheirExistingSurface() {
        for (mode in listOf(Prefs.AppThemeMode.CREAM, Prefs.AppThemeMode.OBSIDIAN)) {
            withHeader(mode) { views, header ->
                val before = views.searchGlassCapsule.glassTintColor
                header.onScrolled(100, true)
                assertNull(veil(views))
                assertEquals(before, views.searchGlassCapsule.glassTintColor)
                assertEquals(-56f, views.btnSearchQuick.translationX, 0.01f)
            }
        }
    }
}
