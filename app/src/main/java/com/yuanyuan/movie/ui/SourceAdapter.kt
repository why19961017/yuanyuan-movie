package com.yuanyuan.movie.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.databinding.ItemSourceBinding

class SourceAdapter(
    private var sources: List<Source>,
    private var probeStates: Map<String, ProbeState> = emptyMap(),
    private val onToggle: (Source, Boolean) -> Unit,
    private val onDelete: (Source) -> Unit,
    private val onClick: (Source) -> Unit
) : RecyclerView.Adapter<SourceAdapter.VH>() {

    sealed class ProbeState(val label: String) {
        data object Queued : ProbeState("排队中")
        data object Testing : ProbeState("检测中…")
        data class Response(val latencyMs: Long, val historical: Boolean = false) :
            ProbeState((if (historical) "上次响应" else "接口响应") + " $latencyMs ms")
        data class Recognized(val count: Int) : ProbeState("已识别 $count 条")
        data class Failed(val reason: String) : ProbeState(reason)
    }

    inner class VH(binding: ItemSourceBinding) : RecyclerView.ViewHolder(binding.root) {
        val name: TextView = binding.tvName
        val status: TextView = binding.tvSourceStatus
        val api: TextView = binding.tvApi
        val switch: SwitchMaterial = binding.switchOn
        val delete: ImageView = binding.btnDelete
    }

    fun submit(newSources: List<Source>, newStates: Map<String, ProbeState>) {
        val previous = probeStates
        probeStates = newStates
        if (sources != newSources) {
            sources = newSources
            notifyDataSetChanged()
        } else {
            // 检测结果陆续返回，避免整列重绑导致开关或焦点跳动。
            sources.forEachIndexed { index, source ->
                if (previous[source.key] != newStates[source.key]) notifyItemChanged(index, Unit)
            }
        }
    }

    override fun getItemCount(): Int = sources.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemSourceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) onBindViewHolder(holder, position)
        else bindStatus(holder, sources[position])
    }

    private fun bindStatus(holder: VH, source: Source) {
        val state = probeStates[source.key]
        val label = state?.label ?: "未检测"
        holder.status.text = if (source.enabled) label else "已停用 · $label"
        val color = when {
            !source.enabled -> R.attr.yyTextSecondary
            state is ProbeState.Failed -> R.attr.yyRed
            state is ProbeState.Response && !state.historical -> R.attr.yyGreen
            else -> R.attr.yyTextSecondary
        }
        holder.status.setTextColor(holder.status.context.themeColor(color))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val source = sources[position]
        holder.name.text = source.name
        holder.api.text = if (source.sports) "体育 · " + source.api else source.api
        bindStatus(holder, source)
        holder.switch.contentDescription = "启用${source.name}"
        holder.delete.contentDescription = "删除${source.name}"
        holder.switch.setOnCheckedChangeListener(null)
        holder.switch.isChecked = source.enabled
        holder.switch.setOnCheckedChangeListener { _, checked -> onToggle(source, checked) }
        holder.delete.setOnClickListener { onDelete(source) }
        holder.itemView.applePress(pressedScale = 0.98f)
        holder.itemView.setOnClickListener { onClick(source) }
        holder.itemView.tvFocus()
        holder.delete.tvFocus()
    }
}
