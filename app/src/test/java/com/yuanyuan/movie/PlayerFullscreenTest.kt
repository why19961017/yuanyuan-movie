package com.yuanyuan.movie

import android.content.pm.ActivityInfo
import com.yuanyuan.movie.ui.PlayerActivity
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerFullscreenTest {
    @Test
    fun portraitVideoKeepsPortraitFullscreen() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
            PlayerActivity.fullscreenOrientationFor(1080, 1920)
        )
    }

    @Test
    fun landscapeVideoUsesLandscapeFullscreen() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            PlayerActivity.fullscreenOrientationFor(1920, 1080)
        )
    }

    @Test
    fun unknownVideoSizeFallsBackToLandscape() {
        assertEquals(
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            PlayerActivity.fullscreenOrientationFor(0, 0)
        )
    }
}
