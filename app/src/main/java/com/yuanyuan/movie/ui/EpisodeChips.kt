package com.yuanyuan.movie.ui

import android.view.Gravity
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import com.google.android.flexbox.FlexboxLayout
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Episode

object EpisodeChips {

    const val CHUNK_SIZE = 50

    fun render(
        container: FlexboxLayout,
        episodes: List<Episode>,
        selected: Int,
        limit: Int = 60,
        onSelect: (Int) -> Unit
    ) {
        container.removeAllViews()
        val context = container.context
        val spacing = context.dp(4)
        episodes.take(limit).forEachIndexed { index, episode ->
            container.addView(createGridChip(context, labelOf(episode, index), index == selected, spacing) {
                onSelect(index)
            })
        }
        if (episodes.size > limit) {
            val more = TextView(context).apply {
                text = "展开全部 ${episodes.size} 集"
                textSize = 12.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(context.themeColor(R.attr.yyAccentText))
                setThemeBackground(R.attr.yyBgEpisode)
                layoutParams = FlexboxLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(48)
                ).apply { setMargins(spacing, spacing, spacing, spacing) }
                setPadding(context.dp(12), 0, context.dp(12), 0)
                setOnClickListener { render(container, episodes, selected, episodes.size, onSelect) }
                tvFocus()
            }
            container.addView(more)
        }
    }

    /** 详情页专用：支持正序/倒序以及超过 50 集时智能分段，避免长剧集卡顿。 */
    fun renderChunked(
        container: FlexboxLayout,
        rangeScroll: HorizontalScrollView?,
        rangeRow: LinearLayout?,
        episodes: List<Episode>,
        selected: Int,
        descending: Boolean,
        activeChunk: Int?,
        onChunkSelect: (Int) -> Unit,
        onSelect: (Int) -> Unit
    ) {
        container.removeAllViews()
        val context = container.context
        val spacing = context.dp(4)
        val indices = if (descending) episodes.indices.reversed().toList() else episodes.indices.toList()
        val visibleIndices = if (episodes.size <= CHUNK_SIZE) {
            rangeScroll?.isVisible = false
            rangeRow?.removeAllViews()
            indices
        } else {
            val chunks = indices.chunked(CHUNK_SIZE)
            val resolvedChunk = activeChunk?.takeIf { it in chunks.indices }
                ?: chunks.indexOfFirst { selected in it }.takeIf { it >= 0 }
                ?: 0
            if (rangeRow != null) {
                rangeScroll?.isVisible = true
                rangeRow.removeAllViews()
                chunks.forEachIndexed { i, chunk ->
                    val active = i == resolvedChunk
                    val chip = TextView(context).apply {
                        text = "${chunk.first() + 1}-${chunk.last() + 1}"
                        textSize = 12f
                        gravity = Gravity.CENTER
                        includeFontPadding = false
                        setTextColor(context.themeColor(if (active) R.attr.yyAccentText else R.attr.yyTextSecondary))
                        setThemeBackground(if (active) R.attr.yyBgChipAccent else R.attr.yyBgChip)
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(34)
                        ).apply { marginEnd = context.dp(8) }
                        setPadding(context.dp(13), 0, context.dp(13), 0)
                        applePress(pressedScale = 0.93f)
                        setOnClickListener { onChunkSelect(i) }
                        tvFocus()
                    }
                    rangeRow.addView(chip)
                }
                rangeScroll?.post {
                    val activeChip = rangeRow.getChildAt(resolvedChunk) ?: return@post
                    val targetX = (activeChip.left - rangeScroll.width / 2 + activeChip.width / 2).coerceAtLeast(0)
                    rangeScroll.smoothScrollTo(targetX, 0)
                }
            }
            chunks[resolvedChunk]
        }

        val uniformWidth = computeUniformCellWidth(container, episodes, visibleIndices, spacing)
        visibleIndices.forEach { origIndex ->
            val episode = episodes[origIndex]
            container.addView(
                createGridChip(context, labelOf(episode, origIndex), origIndex == selected, spacing, uniformWidth) {
                    onSelect(origIndex)
                }
            )
        }
        if (uniformWidth == null && visibleIndices.size >= 4 && container.width == 0) {
            container.post {
                val measured = computeUniformCellWidth(container, episodes, visibleIndices, spacing) ?: return@post
                for (i in 0 until container.childCount) {
                    val child = container.getChildAt(i)
                    val lp = child.layoutParams ?: continue
                    if (lp.width != measured) {
                        lp.width = measured
                        child.layoutParams = lp
                    }
                }
            }
        }
    }

    /** 多集短集名（如第01集）按 5 列/宽屏 8 列等宽铺满，彻底消除右侧大片留白。 */
    private fun computeUniformCellWidth(
        container: FlexboxLayout,
        episodes: List<Episode>,
        visibleIndices: List<Int>,
        spacing: Int
    ): Int? {
        if (visibleIndices.size < 4) return null
        val maxLen = visibleIndices.maxOfOrNull { labelOf(episodes[it], it).length } ?: return null
        if (maxLen > 7) return null
        val context = container.context
        val rawWidth = container.width.takeIf { it > 0 }
            ?: (context.resources.displayMetrics.widthPixels - context.dp(32))
        val usable = rawWidth - container.paddingStart - container.paddingEnd
        if (usable <= 0) return null
        val cols = if (usable >= context.dp(520)) 8 else 5
        val cell = (usable - spacing * 2 * cols) / cols
        return cell.takeIf { it >= context.dp(52) }
    }

    private fun createGridChip(
        context: android.content.Context,
        label: String,
        selected: Boolean,
        spacing: Int,
        fixedWidth: Int? = null,
        onClick: () -> Unit
    ): TextView = TextView(context).apply {
        text = label
        textSize = 12.5f
        gravity = Gravity.CENTER
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setTextColor(context.themeColor(if (selected) R.attr.yyAccentText else R.attr.yyTextSecondary))
        setThemeBackground(if (selected) R.attr.yyBgEpisodeSelected else R.attr.yyBgEpisode)
        layoutParams = FlexboxLayout.LayoutParams(
            fixedWidth ?: ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(48)
        ).apply {
            setMargins(spacing, spacing, spacing, spacing)
            marginStart = spacing
        }
        minWidth = context.dp(54)
        setPadding(context.dp(if (fixedWidth != null) 6 else 12), 0, context.dp(if (fixedWidth != null) 6 else 12), 0)
        applePress(pressedScale = 0.92f)
        setOnClickListener { onClick() }
        tvFocus()
    }

    /** 播放页专用：横向选集条，深色底 + 当前集橙色描边，支持正序/倒序。 */
    fun renderRow(
        container: LinearLayout,
        episodes: List<Episode>,
        selected: Int,
        descending: Boolean = false,
        onSelect: (Int) -> Unit
    ) {
        val stateKey = episodes.toList() to descending
        if (container.tag == stateKey && container.childCount == episodes.size) {
            for (childIdx in 0 until container.childCount) {
                val origIdx = if (descending) episodes.lastIndex - childIdx else childIdx
                val chip = container.getChildAt(childIdx) as TextView
                val active = origIdx == selected
                if (chip.isSelected != active) {
                    chip.isSelected = active
                    chip.setTextColor(container.context.getColor(if (active) R.color.gold else R.color.player_episode_text))
                }
            }
            return
        }
        container.tag = stateKey
        container.removeAllViews()
        val context = container.context
        val spacing = context.dp(8)
        val indices = if (descending) episodes.indices.reversed() else episodes.indices
        indices.forEach { origIdx ->
            val episode = episodes[origIdx]
            val chip = TextView(context).apply {
                text = labelOf(episode, origIdx)
                textSize = 12.5f
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                isSelected = origIdx == selected
                setTextColor(
                    context.getColor(
                        if (origIdx == selected) R.color.gold else R.color.player_episode_text
                    )
                )
                setBackgroundResource(R.drawable.bg_player_episode)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(48)
                ).apply { marginEnd = spacing }
                minWidth = context.dp(58)
                setPadding(context.dp(14), 0, context.dp(14), 0)
                applePress(pressedScale = 0.92f)
                setOnClickListener { onSelect(origIdx) }
                tvFocus()
            }
            container.addView(chip)
        }
    }

    private fun labelOf(episode: Episode, index: Int): String {
        val name = episode.name.trim()
        if (name.isBlank()) return "${index + 1}"
        return name
    }
}
