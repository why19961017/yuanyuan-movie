package com.yuanyuan.movie.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.LinearLayout

class PlayerPageLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LinearLayout(context, attrs) {
    var onWindowSizeChanged: (() -> Unit)? = null
    var windowWidth = 0
        private set
    var windowHeight = 0
        private set

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val width = MeasureSpec.getSize(widthSpec)
        val height = MeasureSpec.getSize(heightSpec)
        if (width != windowWidth || height != windowHeight) {
            windowWidth = width
            windowHeight = height
            onWindowSizeChanged?.invoke()
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}
