package com.yuanyuan.movie.ui.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yuanyuan.movie.databinding.ItemHistoryBinding
import com.yuanyuan.movie.ui.Posters
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.tvFocus

internal class DownloadAdapter(
    private val open: (String) -> Unit, private val delete: (String) -> Unit
) : ListAdapter<DownloadAdapter.Row, DownloadAdapter.Holder>(object : DiffUtil.ItemCallback<Row>() {
    override fun areItemsTheSame(old: Row, new: Row) = old.id == new.id
    override fun areContentsTheSame(old: Row, new: Row) = old == new
}) {
    data class Row(
        val id: String, val title: String, val meta: String, val status: String,
        val action: String = "", val percent: Int = -1, val deletable: Boolean = false,
        val selected: Boolean? = null, val pic: String = ""
    )

    class Holder(binding: ItemHistoryBinding) : RecyclerView.ViewHolder(binding.root) {
        val poster: ImageView = binding.poster
        val title: TextView = binding.title
        val meta: TextView = binding.meta
        val status: TextView = binding.status
        val progress: ProgressBar = binding.progress
        val action: TextView = binding.btnAction
        val delete: TextView = binding.btnDelete
        val check: CheckBox = binding.downloadRowCheck
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemHistoryBinding.inflate(LayoutInflater.from(parent.context), parent, false)).apply {
            itemView.applePress()
            itemView.tvFocus()
            action.applePress()
            delete.applePress()
            delete.tvFocus()
        }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val row = getItem(position)
        holder.poster.isVisible = true
        Posters.load(holder.poster, row.pic, fallbackText = row.title)
        holder.title.text = row.title
        holder.meta.text = row.meta
        holder.meta.isVisible = row.meta.isNotBlank()
        holder.status.text = row.status
        holder.progress.isVisible = row.percent >= 0
        holder.progress.progress = row.percent.coerceIn(0, 100)
        holder.action.text = row.action
        holder.action.isVisible = row.action.isNotEmpty()
        holder.delete.isVisible = row.deletable
        holder.check.isVisible = row.selected != null
        holder.check.isChecked = row.selected == true
        holder.check.contentDescription = "选择${row.title}"
        holder.check.setOnClickListener { open(row.id) }
        holder.action.setOnClickListener { if (row.action.isNotEmpty() || row.selected != null) open(row.id) }
        holder.itemView.setOnClickListener { if (row.action.isNotEmpty() || row.selected != null) open(row.id) }
        holder.itemView.setOnLongClickListener(if (row.deletable) View.OnLongClickListener {
            delete(row.id)
            true
        } else null)
        holder.itemView.isLongClickable = row.deletable
        holder.delete.setOnClickListener { delete(row.id) }
    }
}
