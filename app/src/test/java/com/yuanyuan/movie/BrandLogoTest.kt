package com.yuanyuan.movie

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.children
import androidx.core.view.descendants
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class BrandLogoTest {
    private fun withHome(check: (MainActivity) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        val previous = Prefs.themeMode
        try {
            Prefs.saveSources(emptyList())
            Prefs.themeMode = Prefs.AppThemeMode.LIQUID_GLASS
            AppTheme.apply()
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                activity.supportFragmentManager.executePendingTransactions()
                check(activity)
            }
        } finally {
            Prefs.themeMode = previous
            AppTheme.apply()
        }
    }

    private fun assertSwirl(view: ImageView) {
        val actual = (view.drawable as BitmapDrawable).bitmap
        val expected = (view.context.getDrawable(R.drawable.ic_brand_swirl) as BitmapDrawable).bitmap
        assertTrue("The original blue swirl is required", actual === expected || actual.sameAs(expected))
    }

    @Test fun loadingHasOneProgressIndicatorAndTextWithoutDuplicateArtwork() = withHome { activity ->
        val loading = activity.findViewById<ViewGroup>(R.id.loadingState)
        assertFalse(loading.children.any { it is ImageView })
        assertEquals(1, loading.children.count { it is ProgressBar && it.isIndeterminate })
        assertTrue(loading.children.any { it is TextView && it.text.isNotBlank() })
        assertSwirl(activity.findViewById(R.id.ivHomeSkin))
        val splash = activity.layoutInflater.inflate(R.layout.activity_splash, null)
        assertSwirl(splash.findViewById(R.id.logo))
    }

    @Test fun logoTapOpensProfileAndBothProfileGesturesStillWork() = withHome { activity ->
        assertTrue(activity.findViewById<View>(R.id.btnProfile).performClick())
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
        val logo = activity.findViewById<ImageView>(R.id.ivBrandCrest)
        assertSwirl(logo)
        assertEquals(logo.layoutParams.width, logo.layoutParams.height)
        assertTrue(logo.performLongClick())
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("星芒共振"))
        repeat(3) { assertTrue(logo.performClick()) }
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("旋涡已充能"))
        assertTrue(activity.findViewById<View>(R.id.rowAbout).performClick())
        val dialog = checkNotNull(ShadowDialog.getLatestDialog())
        assertTrue(dialog.isShowing)
        val about = checkNotNull(dialog.window).decorView
        val images = (about as ViewGroup).descendants.filterIsInstance<ImageView>()
        val title = images.single { it.drawable is BitmapDrawable && it.layoutParams.width == it.layoutParams.height }
        assertSwirl(title)
        dialog.dismiss()
    }

    private fun profileLogo(activity: MainActivity): ImageView {
        val tab = activity.findViewById<View>(R.id.navProfile)
        assertTrue(tab.performClick())
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        return activity.findViewById(R.id.ivBrandCrest)
    }

    @Test fun bottomProfileTabKeepsItsLabelFocusAndSelection() = withHome { activity ->
        val tab = activity.findViewById<View>(R.id.navProfile)
        val icon = activity.findViewById<ImageView>(R.id.ivProfile)
        assertEquals(activity.getString(R.string.nav_profile), tab.contentDescription.toString())
        assertTrue(tab.isFocusable && tab.isClickable)
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, icon.importantForAccessibility)
        assertEquals(activity.findViewById<View>(R.id.ivSearch).layoutParams.width, icon.layoutParams.width)
        assertFalse(tab.isSelected)
        val unselected = icon.imageTintList?.defaultColor
        assertSwirl(profileLogo(activity))
        assertTrue(tab.isSelected)
        assertTrue(icon.imageTintList?.defaultColor != unselected)
        assertTrue(activity.findViewById<View>(R.id.navHome).performClick())
        activity.supportFragmentManager.executePendingTransactions()
        assertFalse(tab.isSelected)
        assertEquals(unselected, icon.imageTintList?.defaultColor)
    }

    // Pausing only the main looper still lets Robolectric finish an entire animation
    // on its first idle. Control vsync too so we can inspect real intermediate frames.
    private fun withProfileFrames(check: (MainActivity) -> Unit) = withHome { activity ->
        val wasPaused = ShadowChoreographer.isPaused()
        val frameDelay = ShadowChoreographer.getFrameDelay()
        try {
            ShadowChoreographer.setPaused(true)
            ShadowChoreographer.setFrameDelay(java.time.Duration.ofMillis(16))
            check(activity)
        } finally {
            ShadowChoreographer.setFrameDelay(frameDelay)
            ShadowChoreographer.setPaused(wasPaused)
        }
    }

    @Test fun longPressSpinsOnceSettlesAndKeepsProfileEggWithoutChangingTheme() = withProfileFrames { activity ->
        val logo = profileLogo(activity)
        val main = shadowOf(Looper.getMainLooper())
        assertTrue(logo.performLongClick())
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("星芒共振"))
        repeat(6) { main.idleFor(15, TimeUnit.MILLISECONDS) }
        val first = logo.rotation
        assertTrue("initial angle: $first", first > -360f && first < -1f)
        repeat(6) { main.idleFor(15, TimeUnit.MILLISECONDS) }
        assertTrue("second angle: ${logo.rotation}", logo.rotation > first && logo.rotation < 0f)
        repeat(50) { main.idleFor(16, TimeUnit.MILLISECONDS) }
        assertEquals(0f, logo.rotation, 0.01f)
        assertEquals(1f, logo.scaleX, 0.001f)
        assertEquals(1f, logo.scaleY, 0.001f)
        assertEquals(Prefs.AppThemeMode.LIQUID_GLASS, Prefs.themeMode)
        repeat(3) { assertTrue(logo.performClick()) }
        assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("旋涡已充能"))
        repeat(6) { main.idleFor(15, TimeUnit.MILLISECONDS) }
        assertTrue("a triple tap must not spin", kotlin.math.abs(logo.rotation) < 4f)
    }

    @Test fun interruptedSpinCannotLeakIntoTheNextVisit() = withProfileFrames { activity ->
        val logo = profileLogo(activity)
        val main = shadowOf(Looper.getMainLooper())
        assertTrue(logo.performLongClick())
        repeat(4) { main.idleFor(16, TimeUnit.MILLISECONDS) }
        val angle = logo.rotation
        assertTrue("interrupt during a visible turn", angle > -360f && angle < -1f)
        assertTrue(logo.performLongClick())
        assertEquals(angle, logo.rotation, 0.01f)
        assertTrue(activity.findViewById<View>(R.id.navHome).performClick())
        activity.supportFragmentManager.executePendingTransactions()
        main.idleFor(16, TimeUnit.MILLISECONDS)
        assertEquals(0f, logo.rotation, 0.01f)
        assertEquals(1f, logo.scaleY, 0.001f)
        val restored = profileLogo(activity)
        assertEquals(0f, restored.rotation, 0.01f)
        assertEquals(1f, restored.scaleX, 0.001f)
    }

    @Test fun disabledMotionStillRespondsToLongPressAndTripleTap() = withHome { activity ->
        val logo = profileLogo(activity)
        val setScale = android.animation.ValueAnimator::class.java.getDeclaredMethod(
            "setDurationScale", java.lang.Float.TYPE
        )
        val old = android.animation.ValueAnimator::class.java.getDeclaredMethod("getDurationScale").invoke(null)
        try {
            setScale.invoke(null, 0f)
            assertFalse(android.animation.ValueAnimator.areAnimatorsEnabled())
            assertTrue(logo.performLongClick())
            assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("星芒共振"))
            repeat(3) { assertTrue(logo.performClick()) }
            assertTrue(ShadowToast.getTextOfLatestToast().toString().contains("旋涡已充能"))
            assertEquals(0f, logo.rotation, 0f)
            assertEquals(1f, logo.scaleX, 0f)
            assertEquals(1f, logo.scaleY, 0f)
        } finally {
            setScale.invoke(null, old)
        }
    }


    @Test fun homeLongPressStillAdvancesTheme() = withHome { activity ->
        val profile = activity.findViewById<View>(R.id.btnProfile)
        assertTrue(profile.performLongClick())
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(Prefs.AppThemeMode.CREAM, Prefs.themeMode)
    }

    @Test @Config(qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch-dpad")
    fun tvBannerKeepsTheOriginalAspectAndUsesTheSameCenteredSwirl() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val banner = context.getDrawable(R.drawable.tv_banner) as LayerDrawable
        assertEquals(320, banner.intrinsicWidth)
        assertEquals(180, banner.intrinsicHeight)
        banner.setBounds(0, 0, 320, 180)
        val icon = banner.getDrawable(1) as BitmapDrawable
        val expected = (context.getDrawable(R.drawable.ic_brand_swirl) as BitmapDrawable).bitmap
        assertTrue(icon.bitmap === expected || icon.bitmap.sameAs(expected))
        assertEquals(icon.bounds.width(), icon.bounds.height())
        assertEquals(160, icon.bounds.centerX())
        assertEquals(90, icon.bounds.centerY())
    }
}

