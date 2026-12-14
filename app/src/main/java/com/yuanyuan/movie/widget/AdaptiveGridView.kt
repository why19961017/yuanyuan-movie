package com.yuanyuan.movie.widget

import android.content.Context
import android.util.AttributeSet
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.isTelevision

class AdaptiveGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : RecyclerView(context, attrs) {

    private var compactColumns = 3
    private var columnWidthDp = 140

    fun useGrid(
        compactColumns: Int = 3,
        columnWidthDp: Int = if (context.isTelevision()) 168 else 140
    ): GridLayoutManager {
        this.compactColumns = compactColumns
        this.columnWidthDp = columnWidthDp
        return GridLayoutManager(context, compactColumns).also { layoutManager = it }
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val grid = layoutManager as? GridLayoutManager
        if (grid != null && MeasureSpec.getMode(widthSpec) == MeasureSpec.EXACTLY) {
            val width = MeasureSpec.getSize(widthSpec) - paddingLeft - paddingRight
            val minimum = if (width < context.dp(280)) minOf(compactColumns, 2) else compactColumns
            val columns = (width / context.dp(columnWidthDp)).coerceIn(minimum, 8)
            if (grid.spanCount != columns) {
                grid.spanCount = columns
                invalidateItemDecorations()
            }
        }
        super.onMeasure(widthSpec, heightSpec)
    }
}
