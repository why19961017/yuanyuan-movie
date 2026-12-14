package com.yuanyuan.movie

import android.animation.ValueAnimator
import android.app.Activity
import android.graphics.Matrix
import android.view.animation.AnimationUtils
import android.view.animation.Transformation
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import android.content.Context
import android.view.View
import android.widget.EditText
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.configureBackTransition
import com.yuanyuan.movie.ui.installPageReturn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class BackContinuityTest {
    class WindowProbe : ComponentActivity() {
        val calls = mutableListOf<List<Int>>()
        var rejectOverride = false
        var taskRoot = false
        var pip = false
        var finishes = 0

        override fun isTaskRoot() = taskRoot
        override fun isInPictureInPictureMode() = pip

        override fun finish() {
            finishes++
            super.finish()
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun overridePendingTransition(enterAnim: Int, exitAnim: Int) {
            calls.add(listOf(enterAnim, exitAnim))
            check(!rejectOverride)
        }

        override fun overrideActivityTransition(overrideType: Int, enterAnim: Int, exitAnim: Int) {
            calls.add(listOf(overrideType, enterAnim, exitAnim))
            check(!rejectOverride)
        }
    }

    private fun withWindow(block: (WindowProbe) -> Unit) {
        Robolectric.buildActivity(WindowProbe::class.java).setup().use {
            val page = it.get()
            page.calls.clear()
            block(page)
        }
    }

    @Test fun legacyFinishSlidesOnlyTheOutgoingPageAndDoesNotOverrideOpen() = withWindow { page ->
        page.configureBackTransition()
        assertTrue(page.calls.isEmpty())
        page.configureBackTransition(afterFinish = true)
        assertEquals(listOf(listOf(R.anim.page_return_hold, R.anim.page_return_slide)), page.calls)
    }

    @Test @Config(sdk = [34])
    fun android14ConfiguresOnlyCloseOnceBeforeCommit() = withWindow { page ->
        page.configureBackTransition()
        assertEquals(listOf(listOf(Activity.OVERRIDE_TRANSITION_CLOSE,
            R.anim.page_return_hold, R.anim.page_return_slide)), page.calls)
        page.configureBackTransition(afterFinish = true)
        assertEquals(1, page.calls.size)
    }

    @Test @Config(sdk = [34])
    fun cancelledEdgeDoesNotMoveTheWindowOrExitAndCommitFinishesOnce() = withWindow { page ->
        page.installPageReturn()
        val dispatcher = page.onBackPressedDispatcher
        assertTrue(dispatcher.hasEnabledCallbacks())
        val root = page.window.decorView
        for (edge in listOf(BackEventCompat.EDGE_LEFT, BackEventCompat.EDGE_RIGHT)) {
            dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 80f, 0f, edge))
            dispatcher.dispatchOnBackProgressed(BackEventCompat(140f, 80f, 0.46f, edge))
            dispatcher.dispatchOnBackCancelled()
            assertEquals(0, page.finishes)
            assertFalse(page.isFinishing)
            assertEquals(1f, root.alpha, 0f)
            assertEquals(1f, root.scaleX, 0f)
            assertEquals(1f, root.scaleY, 0f)
            assertEquals(0f, root.translationX, 0f)
        }
        dispatcher.dispatchOnBackStarted(BackEventCompat(0f, 90f, 0f, BackEventCompat.EDGE_LEFT))
        dispatcher.dispatchOnBackProgressed(BackEventCompat(180f, 90f, 0.65f, BackEventCompat.EDGE_LEFT))
        dispatcher.onBackPressed()
        assertTrue(page.isFinishing)
        dispatcher.onBackPressed()
        assertEquals(1, page.finishes)
        assertEquals(1, page.calls.size)
    }

    @Test fun cancelAndCommitDoNotBypassNestedBackHandling() = withWindow { page ->
        page.installPageReturn()
        var pending = true
        page.onBackPressedDispatcher.addCallback(page) {
            pending = false
            isEnabled = false
        }
        page.onBackPressedDispatcher.onBackPressed()
        assertFalse(pending)
        assertFalse(page.isFinishing)
    }

    @Test fun systemRootAndPipDoNotSlide() = withWindow { page ->
        page.taskRoot = true
        page.configureBackTransition(afterFinish = true)
        page.taskRoot = false
        page.pip = true
        page.configureBackTransition(afterFinish = true)
        assertEquals(listOf(listOf(0, 0), listOf(0, 0)), page.calls)
    }

    @Test @Config(qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch-dpad")
    fun televisionHasNoPageMotion() = withWindow { page ->
        page.configureBackTransition(afterFinish = true)
        assertEquals(listOf(listOf(0, 0)), page.calls)
    }

    @Test fun disabledAnimationsKeepAnInstantReturn() = withWindow { page ->
        val setScale = ValueAnimator::class.java.getDeclaredMethod("setDurationScale", java.lang.Float.TYPE)
        val previous = ValueAnimator::class.java.getDeclaredMethod("getDurationScale").invoke(null)
        try {
            setScale.invoke(null, 0f)
            assertFalse(ValueAnimator.areAnimatorsEnabled())
            page.configureBackTransition(afterFinish = true)
            assertEquals(listOf(listOf(0, 0)), page.calls)
        } finally {
            setScale.invoke(null, previous)
        }
    }

    @Test fun returnIsHorizontalMonotonicOpaqueAndUnscaledAtEverySample() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (width in listOf(360, 1080, 1920)) {
            val incoming = AnimationUtils.loadAnimation(context, R.anim.page_return_hold)
            val outgoing = AnimationUtils.loadAnimation(context, R.anim.page_return_slide)
            assertEquals(incoming.duration, outgoing.duration)
            assertTrue(outgoing.duration > 0)
            for (animation in listOf(incoming, outgoing)) {
                animation.initialize(width, 960, width, 960)
                animation.startTime = 1000L
                var last = 0f
                for (i in 0..32) {
                    val frame = Transformation()
                    animation.getTransformation(1000L + animation.duration * i / 32, frame)
                    val m = FloatArray(9)
                    frame.matrix.getValues(m)
                    assertEquals(1f, frame.alpha, 0f)
                    assertEquals(1f, m[Matrix.MSCALE_X], 0f)
                    assertEquals(1f, m[Matrix.MSCALE_Y], 0f)
                    assertEquals(0f, m[Matrix.MTRANS_Y], 0f)
                    val x = m[Matrix.MTRANS_X]
                    if (animation === incoming || i == 0) assertEquals(0f, x, 0f)
                    if (animation === outgoing) {
                        assertTrue(x >= last && x <= width)
                        if (i == 16) assertTrue(x > 0f && x < width)
                        if (i == 32) assertEquals(width.toFloat(), x, 0.001f)
                    }
                    last = x
                }
            }
        }
    }

    @Test fun rejectedTransitionDoesNotInterruptNavigation() = withWindow { page ->
        page.rejectOverride = true
        page.configureBackTransition(afterFinish = true)
        assertEquals(1, page.calls.size)
    }

    private fun withMain(block: (MainActivity) -> Unit) {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(context)
        Db.init(context)
        Prefs.saveSources(emptyList())
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            controller.get().supportFragmentManager.executePendingTransactions()
            block(controller.get())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun assertSettled(page: View) {
        assertEquals(View.VISIBLE, page.visibility)
        assertEquals(1f, page.alpha, 0f)
        assertEquals(0f, page.translationY, 0f)
    }

    @Test fun backRestoresInterruptedHomeWithoutReplayingTabEntrance() = withMain { main ->
        val manager = main.supportFragmentManager
        val home = manager.findFragmentByTag("tab_0")!!.requireView()
        fun tap(id: Int) {
            assertTrue(main.findViewById<View>(id).performClick())
            manager.executePendingTransactions()
        }
        tap(R.id.navProfile)
        tap(R.id.navHome)
        // A tap, unlike Back, still starts the normal content motion.
        assertTrue(home.translationY > 0f)
        tap(R.id.navSearch)
        main.onBackPressedDispatcher.onBackPressed()
        manager.executePendingTransactions()
        assertFalse(manager.findFragmentByTag("tab_0")!!.isHidden)
        assertSettled(home)
        assertTrue(main.findViewById<View>(R.id.navHome).isSelected)
    }

    @Test fun backFromSearchShowsDiscoveryWithoutRevealingTheWholePageAgain() = withMain { main ->
        main.findViewById<View>(R.id.searchBar).performClick()
        val input = main.findViewById<EditText>(R.id.searchInput)
        input.setText("fixture")
        main.findViewById<View>(R.id.btnSubmitSearch).performClick()
        assertEquals(View.VISIBLE, main.findViewById<View>(R.id.resultPanel).visibility)
        main.onBackPressedDispatcher.onBackPressed()
        val manager = main.supportFragmentManager
        manager.executePendingTransactions()
        assertSettled(manager.findFragmentByTag("tab_1")!!.requireView())
        assertSettled(main.findViewById(R.id.discoverPanel))
        assertEquals("fixture", input.text.toString())
        main.onBackPressedDispatcher.onBackPressed()
        manager.executePendingTransactions()
        assertSettled(manager.findFragmentByTag("tab_0")!!.requireView())
        assertFalse(main.isFinishing)
    }
}
