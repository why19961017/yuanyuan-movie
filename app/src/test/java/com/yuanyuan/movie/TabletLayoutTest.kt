package com.yuanyuan.movie

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.widget.AdaptiveGridView
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "sw800dp-w1400dp-h900dp-land-xhdpi")
class TabletLayoutTest {
    private val context = ContextThemeWrapper(
        ApplicationProvider.getApplicationContext<Context>(), R.style.Theme_Yuanyuan
    )
    private val inflater get() = LayoutInflater.from(context)

    @Test fun widePagesKeepNavigationAndTextWithinReach() {
        val main = inflater.inflate(R.layout.activity_main, null, false)
        layout(main, 1400)
        assertCentered(main, main.findViewById(R.id.dockBlur), 480)
        assertCentered(main, main.findViewById(R.id.fragmentContainer), 1240)

        val detail = inflater.inflate(R.layout.activity_detail, null, false)
        layout(detail, 1400)
        val scroll = detail.findViewById<View>(R.id.detailScrollView)
        val back = detail.findViewById<View>(R.id.topBar)
        assertCentered(detail, scroll, 900)
        assertCentered(detail, detail.findViewById(R.id.stickyTopBar), 900)
        assertEquals(scroll.left + context.dp(14), back.left)

        val profile = inflater.inflate(R.layout.fragment_profile, null, false) as ViewGroup
        layout(profile, 1400)
        assertCentered(profile, profile.getChildAt(0), 640)
        layout(profile, 340)
        assertCentered(profile, profile.getChildAt(0), 340)
    }

    @Test fun libraryUsesAvailableWidthForPostersAndHistory() {
        val library = inflater.inflate(R.layout.fragment_library, null, false)
        val list = library.findViewById<AdaptiveGridView>(R.id.list)
        val posters = list.useGrid()
        layout(library, 1200)
        assertEquals(8, posters.spanCount)
        layout(library, 800)
        assertEquals(5, posters.spanCount)
        layout(library, 360)
        assertEquals(3, posters.spanCount)
        layout(library, 300)
        assertEquals(2, posters.spanCount)

        val history = list.useGrid(compactColumns = 1, columnWidthDp = 340)
        layout(library, 800)
        assertEquals(2, history.spanCount)
        layout(library, 300)
        assertEquals(1, history.spanCount)
    }

    private fun assertCentered(parent: View, child: View, widthDp: Int) {
        assertEquals(context.dp(widthDp), child.width)
        assertEquals((parent.width - child.width) / 2, child.left)
    }

    private fun layout(view: View, widthDp: Int) {
        val width = context.dp(widthDp)
        val height = context.dp(900)
        view.measure(
            View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, width, height)
    }
}
