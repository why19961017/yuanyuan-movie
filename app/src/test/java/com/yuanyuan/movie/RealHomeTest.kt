package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.widget.LinearLayout
import androidx.test.core.app.ApplicationProvider
import androidx.viewpager2.widget.ViewPager2
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@Category(IntegrationTest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class RealHomeTest {
    init { TestNet.install() }

    @Test
    fun realSourcesRenderHome() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Prefs.saveSources(Prefs.defaultSources)
        Db.init(ctx)

        val t0 = System.currentTimeMillis()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val rails = activity.findViewById<LinearLayout>(R.id.railContainer)
        var waited = 0
        while (rails.childCount == 0 && waited < 45_000) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(100)
            waited += 100
        }
        shadowOf(Looper.getMainLooper()).idle()

        val pager = activity.findViewById<ViewPager2>(R.id.heroPager)
        val count = pager.adapter?.itemCount ?: 0
        println("REAL_HOME rails=${rails.childCount} hero=$count wait=${waited}ms")
        assert(rails.childCount >= 3) { "首页只渲染出 ${rails.childCount} 条 rail" }
        assert(count >= 3) { "首图轮播只有 $count 项" }
    }
}
