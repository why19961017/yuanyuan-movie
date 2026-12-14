package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.view.KeyEvent
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.SplashActivity
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.isTelevision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw540dp-w960dp-h540dp-land-television-xhdpi-notouch-dpad")
class TvLayoutTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()

    @Test fun televisionCanLaunchAndNavigateToSearchWithTheRemote() {
        assertTrue(context.isTelevision())
        val launch = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            .setPackage(context.packageName)
        val launcher = context.packageManager.resolveActivity(launch, 0)
        assertEquals(SplashActivity::class.java.name, launcher?.activityInfo?.name)
        assertEquals("远远影视", launcher?.loadLabel(context.packageManager)?.toString())
        assertEquals(R.drawable.tv_banner, launcher?.activityInfo?.banner)

        Prefs.init(context)
        Prefs.saveSources(emptyList())
        Db.init(context)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val root = activity.findViewById<View>(R.id.root)
            ViewCompat.dispatchApplyWindowInsets(root, WindowInsetsCompat.Builder().build())
            val width = activity.dp(960)
            val height = activity.dp(540)
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
            val dock = activity.findViewById<View>(R.id.dockBlur)
            val content = activity.findViewById<View>(R.id.fragmentContainer)
            assertEquals(activity.dp(48), root.paddingLeft)
            assertEquals(activity.dp(27), dock.top)
            assertTrue(content.paddingTop >= dock.bottom)

            val home = activity.findViewById<View>(R.id.navHome)
            val search = activity.findViewById<View>(R.id.navSearch)
            assertNotNull(home.foreground)
            assertTrue(home.requestFocus())
            assertSame(search, home.focusSearch(View.FOCUS_RIGHT))
            assertTrue(search.requestFocus())
            search.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER))
            search.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DPAD_CENTER))
            activity.supportFragmentManager.executePendingTransactions()
            val input = activity.findViewById<View>(R.id.searchInput)
            assertTrue(input.isFocusable)
            assertNotNull(input.foreground)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test fun dockHomeOverlayAndPlayerControlsPreserveAccessibilityAndFocusOrder() {
        Prefs.init(context)
        Prefs.saveSources(emptyList())
        Db.init(context)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val activity = controller.get()
            val navHome = activity.findViewById<View>(R.id.navHome)
            val navSearch = activity.findViewById<View>(R.id.navSearch)
            val navLibrary = activity.findViewById<View>(R.id.navLibrary)
            val navProfile = activity.findViewById<View>(R.id.navProfile)
            listOf(navHome, navSearch, navLibrary, navProfile).forEach { tab ->
                assertTrue("Dock 标签应可聚焦", tab.isFocusable)
                assertTrue("Dock 标签应有 contentDescription", !tab.contentDescription.isNullOrBlank())
                assertEquals(R.id.fragmentContainer, tab.nextFocusDownId)
            }
            assertEquals(R.id.navSearch, navHome.nextFocusRightId)
            assertEquals(R.id.navLibrary, navSearch.nextFocusRightId)
            assertEquals(R.id.navProfile, navLibrary.nextFocusRightId)
            assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, activity.findViewById<View>(R.id.ivHome).importantForAccessibility)

            val searchBar = activity.findViewById<View>(R.id.searchBar)
            val btnSearchQuick = activity.findViewById<View>(R.id.btnSearchQuick)
            val btnProfile = activity.findViewById<View>(R.id.btnProfile)
            val brandGroup = activity.findViewById<View>(R.id.homeBrandTitleGroup)
            assertTrue("首页搜索栏应可聚焦", searchBar.isFocusable)
            assertTrue("首页搜索栏应有 contentDescription", !searchBar.contentDescription.isNullOrBlank())
            assertTrue("TV 端搜索胶囊内不应产生双层焦点陷阱", !btnSearchQuick.isFocusable)
            assertTrue("首页头像入口应可聚焦", btnProfile.isFocusable)
            assertTrue("首页品牌栏应有 contentDescription", !brandGroup.contentDescription.isNullOrBlank())

            val playerRoot = android.view.LayoutInflater.from(
                android.view.ContextThemeWrapper(context, R.style.Theme_Yuanyuan)
            ).inflate(R.layout.activity_player, null, false)
            listOf(R.id.btnBack, R.id.btnCast, R.id.btnFullscreen, R.id.btnSpeed, R.id.btnLine, R.id.btnCastChip).forEach { id ->
                val v = playerRoot.findViewById<View>(id)
                assertTrue("播放器控件应可点击", v.isClickable)
                assertTrue("播放器控件应可聚焦", v.isFocusable)
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
