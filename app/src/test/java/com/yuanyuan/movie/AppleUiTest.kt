package com.yuanyuan.movie

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.core.widget.NestedScrollView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.AmbientBackdropView
import com.yuanyuan.movie.ui.AppleMotion
import com.yuanyuan.movie.ui.DetailActivity
import com.yuanyuan.movie.ui.GlassBlurView
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class AppleUiTest {

    @Test
    fun springInterpolatorOvershootsAndSettlesCleanly() {
        val bouncy = AppleMotion.SPRING_BOUNCY
        assertEquals(0f, bouncy.getInterpolation(0f), 0.0001f)
        assertEquals(1f, bouncy.getInterpolation(1f), 0.0001f)
        var peak = 0f
        for (i in 1..99) {
            val v = bouncy.getInterpolation(i / 100f)
            assertTrue("弹簧输出必须有限: $v", v.isFinite())
            if (v > peak) peak = v
        }
        assertTrue("弹性弹簧应存在轻微过冲: peak=$peak", peak > 1.02f)
    }

    @Test
    fun glassBlurAndAmbientBackdropRenderSafely() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val ambient = AmbientBackdropView(ctx)
        ambient.measure(View.MeasureSpec.makeMeasureSpec(360, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY))
        ambient.layout(0, 0, 360, 640)

        val glass = GlassBlurView(ctx).apply {
            cornerRadiusDp = 28f
            attachBlurSource(ambient)
        }
        glass.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(64, View.MeasureSpec.EXACTLY))
        glass.layout(0, 0, 320, 64)

        val bmp = Bitmap.createBitmap(360, 640, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        ambient.draw(canvas)
        glass.draw(canvas)
        assertTrue(bmp.width == 360 && bmp.height == 640)
        bmp.recycle()
    }

    @Test
    fun heroParallaxTransformerAppliesDepthOffset() {
        val ctx = ContextThemeWrapper(ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan)
        val page = LayoutInflater.from(ctx).inflate(R.layout.item_hero, FrameLayout(ctx), false)
        page.measure(View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY))
        page.layout(0, 0, 900, 600)

        val transformer = AppleMotion.HeroParallaxTransformer()
        transformer.transformPage(page, 0f)
        assertEquals(1f, page.scaleX, 0.001f)
        assertEquals(0f, page.findViewById<View>(R.id.heroPoster).translationX, 0.01f)

        transformer.transformPage(page, 0.5f)
        assertTrue(page.scaleX < 1f)
        assertTrue(page.findViewById<View>(R.id.heroPoster).translationX < 0f)
    }

    @Test
    fun mainFloatingGlassDockAndDetailStickyBarWork() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(emptyList())

        val mainController = Robolectric.buildActivity(MainActivity::class.java).setup()
        try {
            val main = mainController.get()
            shadowOf(Looper.getMainLooper()).idle()
            assertNotNull(main.findViewById<GlassBlurView>(R.id.dockBlur))
            assertNotNull(main.findViewById<View>(R.id.navIndicator))
            main.openTab(1)
            main.openTab(2)
            main.openTab(3)
            main.openTab(0)
            shadowOf(Looper.getMainLooper()).idle()
        } finally {
            mainController.pause().stop().destroy()
        }

        val movie = Movie(name = "玻璃测试电影", type = "科幻片", vodId = "99", sourceKey = "mock", sourceName = "Mock", sourceApi = "http://127.0.0.1:1/api")
        val group = MovieGroup(movie, listOf(movie))
        val detailIntent = Intent(ctx, DetailActivity::class.java)
            .putExtra(DetailActivity.EXTRA_GROUP, Json.gson.toJson(group))
        val detailController = Robolectric.buildActivity(DetailActivity::class.java, detailIntent).setup()
        try {
            val detail = detailController.get()
            shadowOf(Looper.getMainLooper()).idle()
            val sticky = detail.findViewById<GlassBlurView>(R.id.stickyTopBar)
            val scroll = detail.findViewById<NestedScrollView>(R.id.detailScrollView)
            val body = detail.findViewById<View>(R.id.detailBody)
            body.minimumHeight = 4000
            scroll.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY)
            )
            scroll.layout(0, 0, 1080, 1920)
            assertEquals(0f, sticky.alpha, 0.01f)
            scroll.scrollTo(0, 900)
            assertTrue("滚动后背景应产生视差位移", detail.findViewById<View>(R.id.backdrop).translationY > 0f)
            assertTrue("滚动后吸顶毛玻璃标题栏应渐显", sticky.alpha > 0.5f)
        } finally {
            detailController.pause().stop().destroy()
        }
    }
}
