package com.yuanyuan.movie

import androidx.media3.exoplayer.ExoPlayer
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.ui.PlayerActivity
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class PlayerBackgroundPauseTest {

    @Test
    fun onPausePausesPlayerWhenActivityGoesToBackground() = assertPauses(isPlaying = true)

    @Test
    fun onPauseAlsoPausesWhilePlayerIsBuffering() = assertPauses(isPlaying = false)

    private fun assertPauses(isPlaying: Boolean) {
        val intent = android.content.Intent(
            ApplicationProvider.getApplicationContext(),
            PlayerActivity::class.java
        ).putExtra(PlayerActivity.EXTRA_DETAIL, "{}")
        val controller = Robolectric.buildActivity(PlayerActivity::class.java, intent).create()
        val activity = controller.get()
        val pauses = AtomicInteger(0)
        val proxy = Proxy.newProxyInstance(
            ExoPlayer::class.java.classLoader,
            arrayOf(ExoPlayer::class.java)
        ) { _, method, _ ->
            when (method.name) {
                "isPlaying" -> isPlaying
                "getPlayWhenReady" -> true
                "pause" -> { pauses.incrementAndGet(); null }
                "toString" -> "FakeExoPlayer"
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            }
        } as ExoPlayer
        PlayerActivity::class.java.getDeclaredField("player").apply {
            isAccessible = true
        }.set(activity, proxy)

        controller.pause()

        assertTrue("返回桌面/锁屏时必须调用 player.pause()", pauses.get() > 0)
    }
}
