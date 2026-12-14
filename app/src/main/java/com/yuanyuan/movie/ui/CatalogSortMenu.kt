package com.yuanyuan.movie.ui

import android.widget.TextView
import android.widget.PopupMenu
import com.yuanyuan.movie.data.CatalogOrder

internal fun TextView.bindCatalogSort(order: CatalogOrder, ranked: Boolean = false, select: (CatalogOrder) -> Unit) {
    text = (if (order == CatalogOrder.UPDATED) "片源更新" else order.label) + " ▾"
    contentDescription = "排序，当前按${order.label}"
    tvFocus()
    setOnClickListener {
        val popup = PopupMenu(context, this)
        val choices = CatalogOrder.entries.filter { ranked || it != CatalogOrder.RANK }
        choices.forEachIndexed { index, choice ->
            popup.menu.add(1, index, index, choice.label).isCheckable = true
        }
        popup.menu.setGroupCheckable(1, true, true)
        popup.menu.findItem(choices.indexOf(order))?.isChecked = true
        popup.setOnMenuItemClickListener {
            select(choices[it.itemId])
            true
        }
        popup.show()
    }
}
