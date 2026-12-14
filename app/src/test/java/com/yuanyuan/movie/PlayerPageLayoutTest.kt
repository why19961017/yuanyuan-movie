package com.yuanyuan.movie

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class PlayerPageLayoutTest {

    @Test
    fun topBarIsOutsideVideoAndEpisodesUseHorizontalRow() {
        val ctx = ContextThemeWrapper(
            ApplicationProvider.getApplicationContext<Context>(),
            R.style.Theme_Yuanyuan
        )
        val root = LayoutInflater.from(ctx).inflate(R.layout.activity_player, null, false) as LinearLayout
        val topBar = root.findViewById<View>(R.id.topBar)
        val playerContent = root.findViewById<LinearLayout>(R.id.playerContent)
        val videoBox = root.findViewById<View>(R.id.videoBox)
        val detailScroll = root.findViewById<View>(R.id.detailScroll)
        val episodeScroll = root.findViewById<HorizontalScrollView>(R.id.episodeScroll)
        val episodeBox = root.findViewById<View>(R.id.episodeBox)
        val fullscreenExit = root.findViewById<View>(R.id.btnFullscreenExit)
        val fullscreenHeader = root.findViewById<View>(R.id.fullscreenHeader)

        assertSame("顶部栏必须是根布局的直接子项", root, topBar.parent)
        assertTrue("顶部栏应排在视频区之前", root.indexOfChild(topBar) < root.indexOfChild(playerContent))
        assertSame("画面和选集使用同一个可调整的容器", playerContent, videoBox.parent)
        assertSame("选集区域独立滚动", playerContent, detailScroll.parent)
        assertSame("选集放在横向滚动容器里", episodeScroll, episodeBox.parent)
        assertSame("全屏退出键与集数同处左上角头部", fullscreenHeader, fullscreenExit.parent)
        assertEquals(View.GONE, fullscreenHeader.visibility)
        assertTrue(videoBox is com.yuanyuan.movie.ui.PlayerGestureLayout)
        assertEquals(View.GONE, root.findViewById<View>(R.id.gestureOverlay).visibility)
        assertNotNull(root.findViewById<ProgressBar>(R.id.gestureProgress))
        assertTrue(root.findViewById<View>(R.id.gestureOverlay).parent === videoBox)
        assertNotNull("YouTube 式中央播放按钮必须存在", root.findViewById<View>(R.id.btnCenterPlay))
        assertNotNull("双击反馈提示必须存在", root.findViewById<View>(R.id.tvDoubleTapHint))
    }
}
