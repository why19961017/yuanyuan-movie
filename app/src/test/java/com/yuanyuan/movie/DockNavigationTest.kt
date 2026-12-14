package com.yuanyuan.movie

import android.content.Context
import android.graphics.Color
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.home.HomeFragment
import com.yuanyuan.movie.ui.library.LibraryFragment
import com.yuanyuan.movie.ui.profile.ProfileFragment
import com.yuanyuan.movie.ui.search.SearchFragment
import com.yuanyuan.movie.ui.themeColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class DockNavigationTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val tabs = listOf(R.id.navHome, R.id.navSearch, R.id.navLibrary, R.id.navProfile)
    private val icons = listOf(R.id.ivHome, R.id.ivSearch, R.id.ivLibrary, R.id.ivProfile)
    private val labels = listOf(R.id.tvHome, R.id.tvSearch, R.id.tvLibrary, R.id.tvProfile)
    private val names = listOf(R.string.nav_home, R.string.nav_search, R.string.nav_library, R.string.nav_profile)
    private val drawings = listOf(
        R.drawable.ic_nav_home, R.drawable.ic_nav_search,
        R.drawable.ic_nav_download, R.drawable.ic_nav_profile
    )
    private val pages = listOf(
        HomeFragment::class.java, SearchFragment::class.java,
        LibraryFragment::class.java, ProfileFragment::class.java
    )

    @Test fun compiledIconsUseOneOutlineStyleIncludingHome() {
        val ns = "http://schemas.android.com/apk/res/android"
        drawings.forEach { res ->
            context.resources.getXml(res).use { xml ->
                // Android's compiled XmlBlock can emit START_DOCUMENT on the first next().
                var event = xml.next()
                while (event != XmlPullParser.START_TAG && event != XmlPullParser.END_DOCUMENT) {
                    event = xml.next()
                }
                assertEquals(XmlPullParser.START_TAG, event)
                assertEquals("vector", xml.name)
                assertEquals(24f, xml.getAttributeFloatValue(ns, "viewportWidth", -1f), 0f)
                assertEquals(24f, xml.getAttributeFloatValue(ns, "viewportHeight", -1f), 0f)
                assertEquals(XmlPullParser.START_TAG, xml.nextTag())
                assertEquals("path", xml.name)
                assertEquals(Color.TRANSPARENT, xml.getAttributeIntValue(ns, "fillColor", Color.BLACK))
                assertEquals(Color.WHITE, xml.getAttributeIntValue(ns, "strokeColor", Color.BLACK))
                assertEquals(1.5f, xml.getAttributeFloatValue(ns, "strokeWidth", -1f), 0f)
                assertEquals(1, xml.getAttributeIntValue(ns, "strokeLineCap", -1)) // round
                assertEquals(1, xml.getAttributeIntValue(ns, "strokeLineJoin", -1)) // round
                assertEquals(XmlPullParser.END_TAG, xml.nextTag())
                assertEquals(XmlPullParser.END_TAG, xml.nextTag())
            }
        }
    }

    @Test fun liquidGlassDock() = verifyDock(Prefs.AppThemeMode.LIQUID_GLASS)
    @Test fun creamDock() = verifyDock(Prefs.AppThemeMode.CREAM)
    @Test fun obsidianDock() = verifyDock(Prefs.AppThemeMode.OBSIDIAN)

    private fun verifyDock(mode: Prefs.AppThemeMode) {
        Prefs.init(context)
        val previous = Prefs.themeMode
        try {
            Prefs.saveSources(emptyList())
            Prefs.themeMode = mode
            AppTheme.apply()
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                val manager = activity.supportFragmentManager
                // Inspect first launch, then enter each tab through the actual control and return home.
                listOf(0, 1, 2, 3, 0).forEachIndexed { step, selected ->
                    if (step != 0) assertTrue(activity.findViewById<View>(tabs[selected]).performClick())
                    manager.executePendingTransactions()
                    assertTrue(pages[selected].isInstance(manager.fragments.single { it.isVisible }))
                    tabs.indices.forEach { i ->
                        val tab = activity.findViewById<View>(tabs[i])
                        val icon = activity.findViewById<ImageView>(icons[i])
                        val label = activity.findViewById<TextView>(labels[i])
                        val tint = activity.themeColor(if (i == selected) R.attr.yyAccentText else R.attr.yyTextSecondary)
                        assertEquals(i == selected, tab.isSelected)
                        assertTrue(tab.isFocusable && tab.isClickable)
                        assertEquals(activity.getString(names[i]), tab.contentDescription.toString())
                        assertEquals(tab.contentDescription.toString(), label.text.toString())
                        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_NO, icon.importantForAccessibility)
                        assertEquals(activity.dp(22), icon.layoutParams.width)
                        assertEquals(activity.dp(22), icon.layoutParams.height)
                        assertEquals(drawings[i], shadowOf(icon.drawable).createdFromResId)
                        assertEquals(tint, icon.imageTintList?.defaultColor)
                        assertEquals(tint, label.currentTextColor)
                    }
                }
            }
        } finally {
            Prefs.themeMode = previous
            AppTheme.apply()
        }
    }
}
