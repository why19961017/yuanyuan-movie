package com.yuanyuan.movie.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.imageview.ShapeableImageView
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.MovieIdentity
import com.yuanyuan.movie.databinding.ItemPosterBinding
import com.yuanyuan.movie.databinding.ItemPosterGridBinding

class PosterAdapter(
    items: List<MovieGroup>,
    private val grid: Boolean = false,
    private var ranked: Boolean = false,
    private val onLongClick: ((MovieGroup) -> Boolean)? = null,
    private val onClick: (MovieGroup) -> Unit
) : ListAdapter<MovieGroup, PosterAdapter.VH>(DIFF) {

    data class WatchOverlay(val label: String, val progressPercent: Int)

    private var submitted = items.toList()
    private var showDouban = false
    private var watchOverlays: Map<String, WatchOverlay> = emptyMap()

    init {
        stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY
        submitList(submitted)
    }

    companion object {
        internal val DIFF = object : DiffUtil.ItemCallback<MovieGroup>() {
            override fun areItemsTheSame(old: MovieGroup, new: MovieGroup): Boolean =
                old.catalogKey == new.catalogKey
            override fun areContentsTheSame(old: MovieGroup, new: MovieGroup): Boolean = old == new
        }
    }

    inner class VH private constructor(
        itemView: View,
        val poster: ShapeableImageView,
        val title: TextView,
        val sub: TextView,
        val badge: TextView,
        val remarks: TextView,
        val rank: TextView?,
        val posterProgress: ProgressBar?
    ) : RecyclerView.ViewHolder(itemView) {
        constructor(b: ItemPosterBinding) : this(
            b.root, b.poster, b.title, b.sub, b.badge, b.remarks, b.rank, b.posterProgress
        )
        constructor(b: ItemPosterGridBinding) : this(
            b.root, b.poster, b.title, b.sub, b.badge, b.remarks, b.rank, b.posterProgress
        )
    }

    fun submit(items: List<MovieGroup>) {
        if (submitted == items) return
        submitted = items.toList()
        submitList(submitted)
    }

    /** 分类切换需立即换掉整份列表，并使尚未完成的旧列表更新失效。 */
    fun replace(items: List<MovieGroup>) {
        submitted = items.toList()
        submitList(null)
        if (submitted.isNotEmpty()) submitList(submitted)
    }

    /** 榜单页显示完整名次角标；首页普通片单不显示。 */
    fun setRanked(value: Boolean) {
        if (ranked == value) return
        ranked = value
        notifyDataSetChanged()
    }

    fun setWatchOverlays(overlays: Map<String, WatchOverlay>) {
        if (watchOverlays == overlays) return
        watchOverlays = overlays
        if (itemCount > 0) notifyItemRangeChanged(0, itemCount)
    }

    fun showDoubanScore(value: Boolean) {
        if (showDouban == value) return
        showDouban = value
        notifyItemRangeChanged(0, itemCount)
    }

    fun append(items: List<MovieGroup>) {
        if (items.isEmpty()) return
        submit(submitted + items)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        if (grid) {
            return VH(ItemPosterGridBinding.inflate(inflater, parent, false))
        }
        val binding = ItemPosterBinding.inflate(inflater, parent, false)
        val params = binding.root.layoutParams as ViewGroup.MarginLayoutParams
        params.marginEnd = parent.context.dp(11)
        binding.root.layoutParams = params
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val movie = item.movie
        Posters.load(
            holder.poster,
            movie.pic,
            fallbackText = movie.name,
            fallbackUrls = CmsApi.posterCandidates(item),
            preferRgb565 = position >= if (grid) 6 else 4
        )
        holder.title.text = movie.name
        holder.sub.text = if (showDouban) {
            item.doubanScore?.let { "豆瓣 %.1f".format(java.util.Locale.CHINA, it) } ?: "暂无豆瓣评分"
        } else buildString {
            item.releaseYear?.let { append(it).append(" · ") }
            append(movie.type.ifBlank { "影视" })
        }
        val overlay = watchOverlays[MovieIdentity.workKey(movie)]
        if (overlay != null) {
            holder.remarks.text = overlay.label
            holder.remarks.setVisible(true)
            holder.posterProgress?.isVisible = true
            holder.posterProgress?.progress = overlay.progressPercent.coerceIn(3, 100)
        } else {
            holder.remarks.text = movie.remarks
            holder.remarks.setVisible(movie.remarks.isNotBlank())
            holder.posterProgress?.isVisible = false
        }

        holder.rank?.let { rank ->
            val show = ranked
            rank.visibility = if (show) View.VISIBLE else View.GONE
            if (show) rank.text = item.rank?.toString() ?: "${position + 1}"
        }

        if (item.sourceCount > 1) {
            holder.badge.text = "${item.sourceCount}源"
            holder.badge.setVisible(true)
        } else {
            holder.badge.setVisible(false)
        }

        holder.itemView.setOnClickListener { onClick(item) }
        if (onLongClick != null) {
            holder.itemView.isLongClickable = true
            holder.itemView.setOnLongClickListener { onLongClick.invoke(item) }
        } else {
            holder.itemView.isLongClickable = false
            holder.itemView.setOnLongClickListener(null)
        }
        holder.itemView.tvFocus()
        holder.itemView.contentDescription = movie.name + "，" + holder.sub.text + "，" + item.sourceCount + " 个片源"
        holder.poster.pressEffect()
    }

    override fun onViewRecycled(holder: VH) {
        Posters.cancel(holder.poster)
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        Posters.cancel(holder.poster)
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewAttachedToWindow(holder: VH) {
        super.onViewAttachedToWindow(holder)
        val index = holder.bindingAdapterPosition
        if (index != RecyclerView.NO_POSITION) {
            val item = getItem(index)
            val movie = item.movie
            Posters.load(
                holder.poster,
                movie.pic,
                fallbackText = movie.name,
                fallbackUrls = CmsApi.posterCandidates(item),
                preferRgb565 = index >= if (grid) 6 else 4
            )
        }
    }
}
