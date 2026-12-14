package com.yuanyuan.movie.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.imageview.ShapeableImageView
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.databinding.ItemHeroBinding

class HeroAdapter(
    items: List<MovieGroup> = emptyList(),
    private val onClick: (MovieGroup) -> Unit
) : ListAdapter<MovieGroup, HeroAdapter.VH>(PosterAdapter.DIFF) {

    init { submitList(items.toList()) }

    fun submit(list: List<MovieGroup>) {
        if (currentList != list) submitList(list.toList())
    }

    inner class VH(val binding: ItemHeroBinding) : RecyclerView.ViewHolder(binding.root) {
        val image: ImageView = binding.heroImage
        val poster: ShapeableImageView = binding.heroPoster
        val badge: TextView = binding.heroBadge
        val meta: TextView = binding.heroMeta
        val title: TextView = binding.heroTitle
        val remarks: TextView = binding.heroRemarks
        val play: LinearLayout = binding.heroPlay
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemHeroBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val movie = item.movie
        bindImages(holder, item)
        holder.badge.text = movie.type.ifBlank { "精选" }
        holder.meta.text = listOfNotNull(
            item.releaseYear?.toString(),
            movie.area.takeIf { it.isNotBlank() },
            movie.language.orEmpty().takeIf { it.isNotBlank() && it.length <= 8 }
        ).joinToString(" · ")
        holder.title.text = movie.name
        holder.remarks.text = movie.remarks
        holder.remarks.visibility = if (movie.remarks.isBlank()) android.view.View.GONE else android.view.View.VISIBLE
        holder.itemView.setOnClickListener { onClick(item) }
        holder.itemView.tvFocus()
        holder.play.setOnClickListener { onClick(item) }
        holder.play.applePress(pressedScale = 0.92f)
        holder.binding.heroCard.applePress(pressedScale = 0.98f, haptic = false)
    }

    override fun onViewRecycled(holder: VH) {
        Posters.cancel(holder.image)
        Posters.cancel(holder.poster)
        super.onViewRecycled(holder)
    }

    override fun onViewDetachedFromWindow(holder: VH) {
        Posters.cancel(holder.image)
        Posters.cancel(holder.poster)
        super.onViewDetachedFromWindow(holder)
    }

    override fun onViewAttachedToWindow(holder: VH) {
        super.onViewAttachedToWindow(holder)
        val index = holder.bindingAdapterPosition
        if (index != RecyclerView.NO_POSITION) {
            bindImages(holder, getItem(index))
        }
    }

    private fun bindImages(holder: VH, item: MovieGroup) {
        val movie = item.movie
        val candidates = CmsApi.posterCandidates(item)
        Posters.loadBlurred(holder.image, movie.pic, fallbackUrls = candidates, fallbackText = movie.name)
        Posters.load(holder.poster, movie.pic, fallbackText = movie.name, fallbackUrls = candidates)
    }
}
