package com.yuanyuan.movie.ui.search

import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.SearchSuggester
import com.yuanyuan.movie.data.SearchSuggestion
import com.yuanyuan.movie.data.SuggestionOrigin
import com.yuanyuan.movie.databinding.ItemSearchSuggestBinding
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.themeColor
import com.yuanyuan.movie.ui.tintAttr
import com.yuanyuan.movie.ui.tvFocus

class SearchSuggestAdapter(
    private val onSelect: (SearchSuggestion) -> Unit,
    private val onFill: (SearchSuggestion) -> Unit
) : RecyclerView.Adapter<SearchSuggestAdapter.Holder>() {

    private var query: String = ""
    private var items: List<SearchSuggestion> = emptyList()

    val currentList: List<SearchSuggestion> get() = items

    fun submit(query: String, suggestions: List<SearchSuggestion>) {
        if (this.query == query && this.items == suggestions) return
        this.query = query
        this.items = suggestions
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        val binding = ItemSearchSuggestBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return Holder(binding)
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = items[position]
        val context = holder.itemView.context
        val accent = context.themeColor(R.attr.yyAccentText)

        when (item.origin) {
            SuggestionOrigin.HISTORY -> {
                holder.icon.setImageResource(R.drawable.ic_history)
                holder.icon.tintAttr(R.attr.yyAccentText)
            }
            SuggestionOrigin.WATCHED -> {
                holder.icon.setImageResource(R.drawable.ic_history)
                holder.icon.tintAttr(R.attr.yyTextSecondary)
            }
            SuggestionOrigin.FAVORITE -> {
                holder.icon.setImageResource(R.drawable.ic_heart)
                holder.icon.tintAttr(R.attr.yyAccentText)
            }
            SuggestionOrigin.DIRECT -> {
                holder.icon.setImageResource(R.drawable.ic_search)
                holder.icon.tintAttr(R.attr.yyAccentText)
            }
            else -> {
                holder.icon.setImageResource(R.drawable.ic_search)
                holder.icon.tintAttr(R.attr.yyTextTertiary)
            }
        }

        if (item.origin == SuggestionOrigin.DIRECT) {
            val label = "搜索「${item.title}」"
            holder.title.text = highlight(label, item.title, accent)
            holder.tag.isVisible = false
            holder.fill.isVisible = false
            holder.fill.setOnClickListener(null)
        } else {
            holder.title.text = highlight(item.title, query, accent)
            holder.tag.isVisible = true
            holder.tag.text = item.origin.tag
            holder.tag.setTextColor(
                context.themeColor(
                    when (item.origin) {
                        SuggestionOrigin.HISTORY, SuggestionOrigin.FAVORITE, SuggestionOrigin.HOT -> R.attr.yyAccentText
                        else -> R.attr.yyTextSecondary
                    }
                )
            )
            holder.fill.isVisible = true
            holder.fill.setOnClickListener { onFill(item) }
        }

        holder.meta.isVisible = item.meta.isNotBlank()
        holder.meta.text = item.meta
        holder.itemView.setOnClickListener { onSelect(item) }
    }

    class Holder(binding: ItemSearchSuggestBinding) : RecyclerView.ViewHolder(binding.root) {
        val icon: ImageView = binding.ivSuggestIcon
        val title: TextView = binding.tvSuggestTitle
        val meta: TextView = binding.tvSuggestMeta
        val tag: TextView = binding.tvSuggestTag
        val fill: ImageView = binding.btnFillSuggest

        init {
            binding.root.tvFocus()
            fill.applePress(pressedScale = 0.88f)
            fill.tvFocus()
        }
    }

    companion object {
        internal fun highlight(title: String, query: String, color: Int): CharSequence {
            val trimmed = query.trim()
            if (trimmed.isEmpty() || title.isEmpty()) return title
            val builder = SpannableStringBuilder(title)
            val directIndex = title.indexOf(trimmed, ignoreCase = true)
            if (directIndex >= 0) {
                val end = (directIndex + trimmed.length).coerceAtMost(title.length)
                builder.setSpan(ForegroundColorSpan(color), directIndex, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), directIndex, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                return builder
            }
            val normQuery = SearchSuggester.normalize(trimmed)
            if (normQuery.isEmpty()) return title
            val normChars = StringBuilder(title.length)
            val origIndices = ArrayList<Int>(title.length)
            for (i in title.indices) {
                val piece = SearchSuggester.normalize(title[i].toString())
                for (ch in piece) {
                    normChars.append(ch)
                    origIndices.add(i)
                }
            }
            val normStart = normChars.toString().indexOf(normQuery)
            if (normStart < 0) return title
            var runStart = -1
            var runEnd = -1
            val matchEnd = (normStart + normQuery.length).coerceAtMost(origIndices.size)
            for (k in normStart until matchEnd) {
                val orig = origIndices[k]
                if (runStart < 0) {
                    runStart = orig
                    runEnd = orig + 1
                } else if (orig < runEnd) {
                    continue
                } else if (orig == runEnd) {
                    runEnd = orig + 1
                } else {
                    builder.setSpan(ForegroundColorSpan(color), runStart, runEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    builder.setSpan(StyleSpan(Typeface.BOLD), runStart, runEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    runStart = orig
                    runEnd = orig + 1
                }
            }
            if (runStart >= 0) {
                builder.setSpan(ForegroundColorSpan(color), runStart, runEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                builder.setSpan(StyleSpan(Typeface.BOLD), runStart, runEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            return builder
        }
    }
}
