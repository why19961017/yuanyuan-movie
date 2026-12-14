package com.yuanyuan.movie.widget

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView

class GridSpacing(
    private val spacing: Int,
    private val edge: Int = 0,
    private val rowSpacing: Int = spacing
) : RecyclerView.ItemDecoration() {
    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        val grid = parent.layoutManager as? GridLayoutManager ?: return
        val params = view.layoutParams as GridLayoutManager.LayoutParams
        val position = parent.getChildViewHolder(view).bindingAdapterPosition
        if (position == RecyclerView.NO_POSITION || params.spanSize != 1) return
        val columns = grid.spanCount
        val column = if (parent.layoutDirection == View.LAYOUT_DIRECTION_RTL)
            columns - 1 - params.spanIndex else params.spanIndex
        val left = edge + (spacing - 2 * edge) * column / columns
        val right = edge + (spacing - 2 * edge) * (columns - 1 - column) / columns
        outRect.set(left, if (position < columns) rowSpacing else 0, right, rowSpacing)
    }
}
