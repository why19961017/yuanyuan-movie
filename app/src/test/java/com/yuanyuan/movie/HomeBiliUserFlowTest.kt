package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.BiliRankCache
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.home.HomeFragment
import org.junit.Assert.assertTrue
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
class HomeBiliUserFlowTest {

    private fun findBiliRail(root: View): RecyclerView? {
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val child = root.getChildAt(i)
                val title = child.findViewById<TextView?>(R.id.railTitle)
                if (title?.text == "B站电影榜") {
                    return child.findViewById(R.id.railList)
                }
                findBiliRail(child)?.let { return it }
            }
        }
        return null
    }

    @Test(timeout = 180_000)
    fun coldStartShowsBiliRailEarlyAndCardsGrow() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        HomeCacheStore.clear()
        BiliRankCache.clear()
        Prefs.clearPlatformRank()
        TestNet.install()

        val started = System.currentTimeMillis()
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val home = activity.supportFragmentManager.findFragmentByTag("tab_0") as HomeFragment
        var firstSeenAt = -1L
        var firstCount = -1
        var maxCount = 0
        var lastProgressAt = -1L

        repeat(360) {
            shadowOf(Looper.getMainLooper()).idle()
            val list = findBiliRail(home.requireView())
            val count = list?.adapter?.itemCount ?: -1
            val elapsed = System.currentTimeMillis() - started
            if (count > 0 && firstSeenAt < 0) {
                firstSeenAt = elapsed
                firstCount = count
            }
            if (count > maxCount) {
                maxCount = count
                lastProgressAt = elapsed
            }
            if (maxCount >= 90) return@repeat
            Thread.sleep(400)
        }
        println("HOME_BILI_FIRST=${firstSeenAt}ms firstCount=$firstCount max=$maxCount lastProgressAt=${lastProgressAt}ms")
        assertTrue("B 站 rail should appear early", firstSeenAt >= 0 && firstSeenAt <= 20_000)
        assertTrue("B 站 cards should grow", maxCount >= 90)
    }
}
