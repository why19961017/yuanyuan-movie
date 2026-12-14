package com.yuanyuan.movie.ui

import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.view.View
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CatalogFacet
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.MovieGroup

internal fun TextView.bindCatalogFilters(
    items: () -> Collection<MovieGroup>,
    current: () -> CatalogFilter,
    apply: (CatalogFilter) -> Unit
) {
    applePress(pressedScale = 0.93f)
    setOnClickListener {
        val filter = current()
        val pool = items()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(context.dp(24), context.dp(8), context.dp(24), context.dp(10))
        }
        val selections = CatalogFacet.entries.associateWith { facet ->
            val options = listOf("全部") + filter.choices(facet, pool)
            val spinner = Spinner(context).apply {
                id = View.generateViewId()
                minimumHeight = context.dp(48)
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_item, options).apply {
                    setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
                }
                setSelection(options.indexOf(filter.selections[facet]).coerceAtLeast(0))
                tvFocus()
            }
            column.addView(TextView(context).apply {
                text = facet.label
                textSize = 14f
                labelFor = spinner.id
                setPadding(0, context.dp(8), 0, 0)
                setTextColor(context.themeColor(R.attr.yyTextSecondary))
            })
            column.addView(spinner, LinearLayout.LayoutParams(-1, -2))
            spinner
        }
        MaterialAlertDialogBuilder(context)
            .setTitle("筛选已加载的影片")
            .setView(ScrollView(context).apply { addView(column) })
            .setNegativeButton("取消", null)
            .setNeutralButton("重置") { _, _ -> apply(CatalogFilter()) }
            .setPositiveButton("应用") { _, _ ->
                apply(CatalogFilter(selections.mapNotNull { (facet, spinner) ->
                    if (spinner.selectedItemPosition <= 0) null else facet to spinner.selectedItem.toString()
                }.toMap()))
            }
            .create().also { it.applyGlassWindow(context); it.show() }
    }
    tvFocus()
}

internal fun TextView.showCatalogFilters(filter: CatalogFilter) {
    text = if (filter.active) "筛选 ${filter.selections.size}" else "筛选"
    isSelected = filter.active
    contentDescription = if (filter.active) "筛选，" + filter.selections.values.joinToString("，") else "筛选"
    setThemeBackground(if (filter.active) R.attr.yyBgChipAccent else R.attr.yyBgChip)
}

internal fun Bundle.saveCatalogFilters(filter: CatalogFilter) {
    for (facet in CatalogFacet.entries) putString("catalog_filter_${facet.name}", filter.selections[facet])
}

internal fun Bundle?.restoreCatalogFilters() = CatalogFilter(CatalogFacet.entries.mapNotNull { facet ->
    this?.getString("catalog_filter_${facet.name}")?.let { facet to it }
}.toMap())
