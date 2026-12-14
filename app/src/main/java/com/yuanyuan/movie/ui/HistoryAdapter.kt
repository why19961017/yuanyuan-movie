package com.yuanyuan.movie.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.DiffUtil
import com.google.android.material.imageview.ShapeableImageView
import com.yuanyuan.movie.data.HistoryEntry
import com.yuanyuan.movie.databinding.ItemHistoryBinding

class HistoryAdapter(
    items: List<HistoryEntry> = emptyList(),
    private val onClick: (HistoryEntry) -> Unit,
    private val onDelete: (HistoryEntry) -> Unit = {},
    private val onContinue: (HistoryEntry) -> Unit = onClick
) : ListAdapter<HistoryEntry, HistoryAdapter.VH>(object : DiffUtil.ItemCallback<HistoryEntry>() {
    override fun areItemsTheSame(old: HistoryEntry, new: HistoryEntry) = old.movie.matchName == new.movie.matchName
    override fun areContentsTheSame(old: HistoryEntry, new: HistoryEntry) = old == new
}) {

    init { submitList(items.toList()) }

    fun submit(list: List<HistoryEntry>) {
        if (currentList != list) submitList(list.toList())
    }

    inner class VH(binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root) {
        val poster: ShapeableImageView = binding.poster
        val title: TextView = binding.title
        val meta: TextView = binding.meta
        val progress: ProgressBar = binding.progress
        val status: TextView = binding.status
        val action: TextView = binding.btnAction
        val delete: TextView = binding.btnDelete
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val entry = getItem(position)
        val movie = entry.movie
        Posters.load(holder.poster, movie.pic, fallbackText = movie.name)
        holder.title.text = movie.name
        holder.meta.text = listOfNotNull(
            movie.releaseYear?.toString(),
            movie.type.takeIf { it.isNotBlank() },
            movie.sourceName
        ).joinToString(" · ")
        holder.progress.progress = (entry.progress * 100).toInt().coerceIn(0, 100)
        val episodeLabel = entry.episodeName.ifBlank { "第 ${entry.episodeIndex + 1} 集" }
        holder.status.text = if (entry.finished) "$episodeLabel · 已看完"
            else "看到 $episodeLabel · 已观看 ${"%.0f".format(entry.progress * 100)}%"
        holder.action.text = if (entry.finished) "重播" else "继续"
        holder.action.isVisible = true
        holder.action.applePress(pressedScale = 0.92f)
        holder.action.setOnClickListener { onContinue(entry) }
        holder.action.tvFocus()
        holder.delete.applePress(pressedScale = 0.92f)
        holder.delete.setOnClickListener { onDelete(entry) }
        holder.itemView.applePress(pressedScale = 0.97f)
        holder.itemView.setOnClickListener { onClick(entry) }
        holder.itemView.tvFocus()
        holder.delete.tvFocus()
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
            val movie = getItem(index).movie
            Posters.load(holder.poster, movie.pic, fallbackText = movie.name)
        }
    }
}
