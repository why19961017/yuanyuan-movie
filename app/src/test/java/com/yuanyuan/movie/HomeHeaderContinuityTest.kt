package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.FragmentHomeBinding
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.home.HomeHeaderController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w320dp-h640dp-mdpi")
@LooperMode(LooperMode.Mode.PAUSED)
class HomeHeaderContinuityTest {
    private lateinit var views: FragmentHomeBinding
    private lateinit var header: HomeHeaderController
    private val actions = mutableListOf<String>()

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(app)
        val ctx = ContextThemeWrapper(app, R.style.Theme_Yuanyuan)
        views = FragmentHomeBinding.inflate(LayoutInflater.from(ctx))
        header = HomeHeaderController(views, false, { true }, {}, { actions.add("input") },
            { actions.add(it) }, {}, {})
        views.homeTopBar.layout(0, 0, 320, 100)
    }

    @After fun tearDown() = header.release()

    @Test fun tiltAndScrollComposeInEitherOrderWithoutMovingTheList() {
        val start = views.discoverList.top
        header.applySwirlTilt(0.5f)
        header.onScrolled(50, true)
        assertEquals(53f, views.ivHomeSkin.rotation, 0.001f)
        header.applySwirlTilt(0.5f)
        assertEquals(53f, views.ivHomeSkin.rotation, 0.001f)
        header.onScrolled(100, true)
        header.applySwirlTilt(0f)
        assertEquals(90f, views.ivHomeSkin.rotation, 0.001f)
        assertEquals(0.96f, views.btnProfile.scaleX, 0.001f)
        assertEquals(-56f, views.btnSearchQuick.translationX, 0.001f)
        header.onScrolled(-1, false)
        assertEquals(0f, views.ivHomeSkin.rotation, 0.001f)
        assertEquals(0f, views.searchGlassCapsule.trailingInsetPx, 0.001f)
        assertEquals(start, views.discoverList.top)
    }

    @Test fun aReverseDragOwnsTheNextFrameAndTheLastPixelSettlesExactly() {
        header.onScrolled(99, true)
        header.onScrollIdle(true)
        assertEquals(90f, views.ivHomeSkin.rotation, 0.001f)
        header.onScrolled(-35, true)
        header.onScrollIdle(true)
        val visible = views.ivHomeSkin.rotation
        header.onScrolled(-10, true)
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        assertEquals(visible - 9f, views.ivHomeSkin.rotation, 0.01f)
    }

    @Test fun aQuickTapDuringHintFadeSearchesOnlyTheVisibleTitle() {
        val movie = Movie(name = "ABCDEFGHI", sourceKey = "fixture")
        header.updateHotHints(HomeFeed(hero = listOf(MovieGroup(movie, listOf(movie)))))
        val hint = views.tvSearchHint
        val reserve = hint.context.dp(56)
        val textWidth = kotlin.math.ceil(hint.paint.measureText(movie.name)).toInt()
        hint.layout(0, 0, reserve + textWidth, 24)
        header.rotateSearchHint()
        views.btnSearchQuick.performClick()
        assertEquals(listOf("input"), actions)
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        assertEquals(movie.name, hint.text.toString())
        header.onScrolled(100, true)
        assertTrue(hint.paint.measureText(hint.text.toString()) <= hint.width + views.btnSearchQuick.translationX)
        assertTrue(views.btnSearchQuick.contentDescription.toString().endsWith(movie.name))
        views.btnSearchQuick.isPressed = true
        header.rotateSearchHint()
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        views.btnSearchQuick.isPressed = false
        views.btnSearchQuick.performClick()
        assertEquals(listOf("input", movie.name), actions)
        assertFalse(hint.text.isEmpty())
    }
}
