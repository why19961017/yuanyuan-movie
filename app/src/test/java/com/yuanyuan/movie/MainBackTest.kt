package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.SplashActivity
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class MainBackTest {

    private fun initApp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(emptyList())
    }

    @Test
    fun backFromNonHomeGoesHomeThenDoublePressExits() {
        initApp()
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(10) { shadowOf(android.os.Looper.getMainLooper()).idle() }

        activity.openTab(2)
        activity.supportFragmentManager.executePendingTransactions()
        repeat(10) { shadowOf(android.os.Looper.getMainLooper()).idle() }

        activity.onBackPressedDispatcher.onBackPressed()
        repeat(5) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertFalse("非首页第一次返回应先回到首页，不退出", activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed()
        repeat(5) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertFalse("首页第一次返回应提示再按一次，不退出", activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed()
        repeat(5) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertTrue("首页第二次返回应退出应用", activity.isFinishing)
    }

    @Test
    fun splashReusesAliveMainInsteadOfRebuildingHome() {
        initApp()
        val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        repeat(10) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertTrue("主界面存活标记应可用", MainActivity.isAlive())

        val splash = Robolectric.buildActivity(SplashActivity::class.java).setup().get()
        repeat(5) { shadowOf(android.os.Looper.getMainLooper()).idle() }
        assertTrue("已有主界面时启动页应立即结束，不重建主页", splash.isFinishing)
        assertFalse("已有主界面不应被结束", main.isFinishing)
    }
}
