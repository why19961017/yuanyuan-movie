package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.imageview.ShapeableImageView
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.GlassBlurView
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.isCreamTheme
import com.yuanyuan.movie.ui.isLiquidGlassTheme
import com.yuanyuan.movie.ui.themeColor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class AppThemeTest {
    @Test
    fun newInstallUsesLiquidGlassDefaultAndFeedbackOpensASmsDraft() {
        ApplicationProvider.getApplicationContext<Context>()
        assertEquals(Prefs.AppThemeMode.LIQUID_GLASS, Prefs.themeMode)
        assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
        Prefs.saveSources(emptyList())

        Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
            val activity = controller.get()
            assertTrue(activity.isLiquidGlassTheme())
            assertFalse(activity.isCreamTheme())
            assertEquals(0xFFEEF4FB.toInt(), activity.themeColor(R.attr.yyBg))
            assertEquals(0xFF1668E8.toInt(), activity.themeColor(R.attr.yyAccent))
            activity.supportFragmentManager.executePendingTransactions()
            assertTrue(activity.findViewById<View>(R.id.searchGlassCapsule) is GlassBlurView)
            val slogans = arrayListOf<View>()
            activity.findViewById<View>(R.id.homeTopBar).findViewsWithText(
                slogans, activity.getString(R.string.slogan), View.FIND_VIEWS_WITH_TEXT
            )
            assertEquals(1, slogans.size)
            openProfile(activity)
            assertEquals("液态玻璃", activity.findViewById<TextView>(R.id.tvThemeValue).text.toString())
            val feedback = activity.findViewById<View>(R.id.rowFeedback)
            assertTrue(feedback.isFocusable)
            assertTrue(feedback.performClick())
            val draft = shadowOf(activity).nextStartedActivity
            val expectedUrl = activity.getString(R.string.feedback_url)
            assertEquals(Intent.ACTION_VIEW, draft.action)
            assertEquals(expectedUrl, draft.dataString)

            val app = shadowOf(activity.application)
            app.checkActivities(true)
            try {
                feedback.performClick()
                assertEquals(activity.getString(R.string.feedback_browser_unavailable, expectedUrl),
                    ShadowToast.getTextOfLatestToast())
            } finally {
                app.checkActivities(false)
            }
        }
    }

    @Test
    fun creamDetailButtonsHaveRoundedBackgroundsWithoutShadows() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val previous = Prefs.themeMode
        Prefs.themeMode = Prefs.AppThemeMode.CREAM
        AppTheme.apply()
        Prefs.saveSources(emptyList())
        val movie = Movie(
            name = "离线样片",
            directLines = listOf(PlayLine("离线", listOf(Episode("正片", "file:///sample.mp4"))))
        )
        val intent = Intent(context, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(MovieGroup(movie, listOf(movie))))
        try {
            Robolectric.buildActivity(DetailActivity::class.java, intent).setup().use { controller ->
                val activity = controller.get()
                assertTrue(activity.isCreamTheme())
                val back = activity.findViewById<View>(R.id.topBar)
                assertEquals(activity.themeColor(R.attr.yySurface), (back.background as GradientDrawable).color?.defaultColor)
                assertNull(back.outlineProvider)
                assertTrue(back.z > activity.findViewById<View>(R.id.stickyTopBar).z)
                for (id in listOf(R.id.btnPlay, R.id.btnFav)) {
                    val button = activity.findViewById<View>(id)
                    assertTrue((button.background as GradientDrawable).cornerRadius > 0f)
                    assertNull(button.outlineProvider)
                }
            }
        } finally {
            Prefs.themeMode = previous
            AppTheme.apply()
        }
    }

    @Test
    fun profileSwitchesAcrossAllThreeThemesAndPersistsEachPalette() {
        val previous = Prefs.themeMode
        val client = CmsApi.testClient
        Prefs.themeMode = Prefs.AppThemeMode.OBSIDIAN
        AppTheme.apply()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor {
            Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("offline").body("""{"list":[]}""".toResponseBody()).build()
        }.build()
        try {
            // 1. 暗夜曜石 -> 切换奶油白
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                openProfile(activity)
                assertFalse(activity.isCreamTheme())
                assertFalse(activity.isLiquidGlassTheme())
                assertEquals("暗夜曜石", activity.findViewById<TextView>(R.id.tvThemeValue).text.toString())
                assertTrue(activity.findViewById<View>(R.id.btnProfile).background is LayerDrawable)
                assertTrue(activity.findViewById<View>(R.id.btnProfile).elevation > 0f)
                assertTrue(activity.findViewById<View>(R.id.ivBrandCrest).visibility == View.VISIBLE)
                selectTheme(activity, 1)
                assertEquals(Prefs.AppThemeMode.CREAM, Prefs.themeMode)
                assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
                shadowOf(Looper.getMainLooper()).idle()
            }
            // 2. 奶油白 -> 切换液态玻璃
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                openProfile(activity)
                assertTrue(activity.isCreamTheme())
                assertEquals(0xFFF8F3E9.toInt(), activity.themeColor(R.attr.yyBg))
                assertEquals("奶油白", activity.findViewById<TextView>(R.id.tvThemeValue).text.toString())
                val button = activity.findViewById<View>(R.id.btnProfile)
                val frame = button.background as GradientDrawable
                assertEquals(activity.themeColor(R.attr.yySurface), frame.color?.defaultColor)
                assertEquals(0f, button.elevation, 0f)
                val homeAvatar = activity.findViewById<ShapeableImageView>(R.id.ivHomeSkin)
                assertEquals(0xFFEBC8A9.toInt(), homeAvatar.strokeColor?.defaultColor)
                // The button retains the single theme rim. Its child must not draw a second disc.
                assertEquals(0f, homeAvatar.strokeWidth, 0f)
                val expected = activity.getDrawable(R.drawable.ic_brand_swirl) as android.graphics.drawable.BitmapDrawable
                val actual = homeAvatar.drawable as android.graphics.drawable.BitmapDrawable
                assertTrue(actual.bitmap === expected.bitmap || actual.bitmap.sameAs(expected.bitmap))
                assertTrue(activity.findViewById<View>(R.id.ivBrandCrest).visibility == View.VISIBLE)
                selectTheme(activity, 0)
                assertEquals(Prefs.AppThemeMode.LIQUID_GLASS, Prefs.themeMode)
                assertEquals(AppCompatDelegate.MODE_NIGHT_NO, AppCompatDelegate.getDefaultNightMode())
                shadowOf(Looper.getMainLooper()).idle()
            }
            // 3. 液态玻璃 -> 切换暗夜曜石
            Robolectric.buildActivity(MainActivity::class.java).setup().use { controller ->
                val activity = controller.get()
                openProfile(activity)
                assertTrue(activity.isLiquidGlassTheme())
                assertEquals(0xFFEEF4FB.toInt(), activity.themeColor(R.attr.yyBg))
                assertEquals("液态玻璃", activity.findViewById<TextView>(R.id.tvThemeValue).text.toString())
                assertTrue(activity.findViewById<View>(R.id.btnProfile).background is LayerDrawable)
                selectTheme(activity, 2)
                assertEquals(Prefs.AppThemeMode.OBSIDIAN, Prefs.themeMode)
                assertEquals(AppCompatDelegate.MODE_NIGHT_YES, AppCompatDelegate.getDefaultNightMode())
                shadowOf(Looper.getMainLooper()).idle()
            }
        } finally {
            Prefs.themeMode = previous
            AppTheme.apply()
            CmsApi.testClient = client
        }
    }

    private fun openProfile(activity: MainActivity) {
        activity.openTab(3)
        activity.supportFragmentManager.executePendingTransactions()
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun selectTheme(activity: MainActivity, mode: Int) {
        activity.findViewById<View>(R.id.rowTheme).performClick()
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        val options = dialog.listView!!
        options.performItemClick(null, mode, options.getItemIdAtPosition(mode))
    }
}
