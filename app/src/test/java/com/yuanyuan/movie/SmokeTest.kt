package com.yuanyuan.movie

import android.content.Context
import android.os.Looper
import android.view.View
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.ui.MainActivity
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class SmokeTest {

    @Test
    fun launchesHomeWithoutSources() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        Db.init(ctx)
        Prefs.saveSources(emptyList())

        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(40)
        }
        val activity = controller.get()
        assert(activity.findViewById<View>(R.id.fragmentContainer) != null)
        println("SMOKE_OK")
    }
}
