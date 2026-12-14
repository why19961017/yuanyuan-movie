package com.yuanyuan.movie.ui.home

import android.animation.ValueAnimator
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.recyclerview.widget.ConcatAdapter
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.CatalogOrder
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PremiereCatalog
import com.yuanyuan.movie.data.Rail
import com.yuanyuan.movie.databinding.ItemHeroBinding
import com.yuanyuan.movie.databinding.ItemHomeFooterBinding
import com.yuanyuan.movie.databinding.ItemHomeHeaderBinding
import com.yuanyuan.movie.databinding.ItemRailBinding
import com.yuanyuan.movie.ui.AppleMotion
import com.yuanyuan.movie.ui.HeroAdapter
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.bindCatalogFilters
import com.yuanyuan.movie.ui.bindCatalogSort
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.isTelevision
import com.yuanyuan.movie.ui.setThemeBackground
import com.yuanyuan.movie.ui.showCatalogFilters
import com.yuanyuan.movie.ui.themeColor
import com.yuanyuan.movie.ui.tvFocus
import com.yuanyuan.movie.widget.AdaptiveGridView
import com.yuanyuan.movie.widget.GridSpacing

/**
 * 首页信息流渲染器：负责 Hero 轮播与陀螺仪视差、分类胶囊条、横向榜单/继续观看片单行、
 * 发现网格及底部加载提示条。
 */
internal class HomeFeedRenderer(
    private val inflater: LayoutInflater,
    private val discoverList: AdaptiveGridView,
    private val television: Boolean,
    initialOrder: CatalogOrder,
    private val filtersProvider: () -> CatalogFilter,
    private val discoverGroupsProvider: () -> Collection<MovieGroup>,
    private val onOpenDetail: (MovieGroup, Boolean) -> Unit,
    private val onOpenCategory: (String, String, String?) -> Unit,
    private val onSelectCategory: (String, List<String>) -> Unit,
    private val onOrderChanged: (CatalogOrder) -> Unit,
    private val onFiltersChanged: (CatalogFilter) -> Unit,
    private val onLoadMore: () -> Unit
) {
    private data class RailRow(val binding: ItemRailBinding, val adapter: PosterAdapter, var rail: Rail)

    private class StaticViewAdapter(private val view: View) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemCount() = 1
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            object : RecyclerView.ViewHolder(view) {}
        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) = Unit
    }

    private val grid: GridLayoutManager = discoverList.useGrid()
    private val headerBinding: ItemHomeHeaderBinding = ItemHomeHeaderBinding.inflate(inflater, discoverList, false)
    private val content: View = headerBinding.root
    private val heroPager: ViewPager2 = headerBinding.heroPager
    private val heroPanel: View = heroPager.parent as View
    private val heroDots: LinearLayout = headerBinding.heroDots
    private val chipRow: LinearLayout = headerBinding.chipRow
    private val chipScroll: HorizontalScrollView = headerBinding.chipScroll
    private val railContainer: LinearLayout = headerBinding.railContainer
    private val discoverSub: TextView = headerBinding.tvDiscoverSub
    private val tvDiscoverTitle: TextView = headerBinding.tvDiscoverTitle
    private val btnCatalogSort: TextView = headerBinding.btnCatalogSort
    private val btnCatalogFilter: TextView = headerBinding.btnCatalogFilter
    private val loadMoreTip: TextView = ItemHomeFooterBinding.inflate(inflater, discoverList, false).root

    private val heroAdapter = HeroAdapter { onOpenDetail(it, false) }
    private val discoverAdapter = PosterAdapter(emptyList(), grid = true) { onOpenDetail(it, false) }
    private val railRows = LinkedHashMap<String, RailRow>()
    private var chipNames: List<String> = emptyList()
    private val activeDotAnimators = mutableListOf<ValueAnimator>()

    private val heroPageCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) = updateDots(position)
        override fun onPageScrollStateChanged(state: Int) {
            if (state != ViewPager2.SCROLL_STATE_IDLE) resetHeroTilt()
        }
    }

    private val heroLayoutListener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        val newW = right - left
        if (newW > 0 && newW != oldRight - oldLeft) {
            heroPanel.post {
                val ctx = heroPanel.context
                val width = minOf(newW, ctx.dp(900))
                val targetH = if (television) ctx.dp(218) else (width * 3 / 8).coerceIn(ctx.dp(252), ctx.dp(320))
                val lp = heroPanel.layoutParams ?: return@post
                if (lp.width != width || lp.height != targetH) {
                    lp.width = width
                    lp.height = targetH
                    heroPanel.layoutParams = lp
                }
            }
        }
    }

    init {
        val ctx = discoverList.context
        grid.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int) =
                if (position == 0 || position == discoverAdapter.itemCount + 1) grid.spanCount else 1
        }
        discoverList.addOnLayoutChangeListener(heroLayoutListener)
        btnCatalogSort.bindCatalogSort(initialOrder) { selected -> onOrderChanged(selected) }
        btnCatalogFilter.bindCatalogFilters(discoverGroupsProvider, filtersProvider) { selection ->
            onFiltersChanged(selection)
        }
        heroPager.adapter = heroAdapter
        heroPager.offscreenPageLimit = 1
        heroPager.setPageTransformer(AppleMotion.HeroParallaxTransformer())
        heroPager.registerOnPageChangeCallback(heroPageCallback)

        discoverList.adapter = ConcatAdapter(StaticViewAdapter(content), discoverAdapter, StaticViewAdapter(loadMoreTip))
        discoverList.itemAnimator = null
        discoverList.addItemDecoration(GridSpacing(ctx.dp(12), edge = ctx.dp(18)))
        loadMoreTip.setOnClickListener { onLoadMore() }
        loadMoreTip.tvFocus()
    }

    fun submitHero(hero: List<MovieGroup>) {
        if (heroAdapter.currentList != hero) {
            heroAdapter.submit(hero)
            buildDots(hero.size)
        }
    }

    fun advanceHeroIfIdle() {
        if (heroAdapter.itemCount > 1 && heroPager.scrollState == ViewPager2.SCROLL_STATE_IDLE &&
            heroPager.isShown && !heroPager.isPressed && !discoverList.canScrollVertically(-1)
        ) {
            heroPager.setCurrentItem((heroPager.currentItem + 1) % heroAdapter.itemCount, true)
        }
    }

    fun applyHeroTilt(tx: Float, ty: Float) {
        if (!heroPager.isShown ||
            heroPager.scrollState != ViewPager2.SCROLL_STATE_IDLE ||
            discoverList.canScrollVertically(-1)
        ) return
        val page = currentHeroPageView() ?: return
        val heroBinding = ItemHeroBinding.bind(page)
        val d = heroPager.resources.displayMetrics.density
        heroBinding.heroImage.apply {
            scaleX = 1.09f
            scaleY = 1.09f
            translationX = -tx * 9f * d
            translationY = -ty * 6f * d
        }
        heroBinding.heroPoster.apply {
            cameraDistance = 6000f * d
            translationX = tx * 11f * d
            translationY = ty * 7f * d
            rotationY = tx * 7f
            rotationX = -ty * 5f
        }
        heroBinding.heroTitle.apply {
            translationX = tx * 3.5f * d
        }
    }

    fun resetHeroTilt() {
        val page = currentHeroPageView() ?: return
        val heroBinding = ItemHeroBinding.bind(page)
        heroBinding.heroImage.animate()
            .translationX(0f).translationY(0f).scaleX(1f).scaleY(1f).setDuration(180).start()
        heroBinding.heroPoster.animate()
            .translationX(0f).translationY(0f).rotationX(0f).rotationY(0f).setDuration(180).start()
        heroBinding.heroTitle.animate()
            .translationX(0f).setDuration(180).start()
    }

    private fun currentHeroPageView(): View? {
        val rv = heroPager.getChildAt(0) as? RecyclerView ?: return null
        return rv.findViewHolderForAdapterPosition(heroPager.currentItem)?.itemView
    }

    fun buildChips(categories: List<String>, selectedCategory: String) {
        val ctx = chipRow.context
        val names = HomePresentation.tabs(categories, selectedCategory)
        val rebuilt = chipNames != names
        if (rebuilt) {
            chipNames = names
            chipRow.removeAllViews()
            names.forEach { name ->
                chipRow.addView(TextView(ctx).apply {
                    text = when (name) {
                        "全部" -> "精选"
                        HomePresentation.UPDATES -> "片库更新"
                        else -> name
                    }
                    textSize = if (context.isTelevision()) 16f else 13f
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    minWidth = ctx.dp(52)
                    setPadding(ctx.dp(12), 0, ctx.dp(12), 0)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ctx.dp(48)
                    ).apply {
                        marginEnd = ctx.dp(4)
                        topMargin = ctx.dp(4)
                        bottomMargin = ctx.dp(4)
                    }
                    applePress(pressedScale = 0.93f)
                    setOnClickListener {
                        onSelectCategory(name, chipNames)
                        chipScroll.smoothScrollTo((left - chipScroll.width / 2 + width / 2).coerceAtLeast(0), 0)
                    }
                    tvFocus()
                })
            }
        }
        for (index in names.indices) {
            val chip = chipRow.getChildAt(index) as TextView
            val selected = names[index] == selectedCategory
            if (chip.isSelected == selected && chip.background != null) continue
            if (selected && rebuilt) chip.post {
                if (chip.isSelected) chipScroll.scrollTo((chip.left - (chipScroll.width - chip.width) / 2).coerceAtLeast(0), 0)
            }
            chip.isSelected = selected
            chip.setTextColor(ctx.themeColor(if (selected) R.attr.yyAccentText else R.attr.yyTextSecondary))
            chip.setThemeBackground(if (selected) R.attr.yyBgChipAccent else R.attr.yyBgChip)
            chip.animate().scaleX(if (selected) 1.03f else 1f).scaleY(if (selected) 1.03f else 1f)
                .setDuration(240).setInterpolator(AppleMotion.SPRING_SNAPPY).start()
        }
    }

    private fun buildDots(count: Int) {
        val ctx = heroDots.context
        if (heroDots.childCount != count) {
            heroDots.removeAllViews()
            repeat(count) {
                heroDots.addView(View(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(ctx.dp(6), ctx.dp(6)).apply { marginEnd = ctx.dp(6) }
                })
            }
        }
        updateDots(heroPager.currentItem.coerceAtMost((count - 1).coerceAtLeast(0)))
    }

    private fun updateDots(position: Int) {
        val ctx = heroDots.context
        val activeW = ctx.dp(20)
        val idleW = ctx.dp(6)
        activeDotAnimators.forEach { it.cancel() }
        activeDotAnimators.clear()
        for (index in 0 until heroDots.childCount) {
            val dot = heroDots.getChildAt(index)
            val active = index == position
            dot.setThemeBackground(if (active) R.attr.yyBgDot else R.attr.yyBgDotDim)
            val targetW = if (active) activeW else idleW
            val currentW = dot.layoutParams.width
            if (currentW != targetW) {
                ValueAnimator.ofInt(currentW, targetW).apply {
                    duration = 280
                    interpolator = AppleMotion.SPRING_SNAPPY
                    addUpdateListener { anim ->
                        val lp = dot.layoutParams ?: return@addUpdateListener
                        lp.width = anim.animatedValue as Int
                        dot.layoutParams = lp
                    }
                    activeDotAnimators.add(this)
                    start()
                }
            }
        }
    }

    fun renderRails(
        feed: HomeFeed?,
        selectedCategory: String,
        filters: CatalogFilter,
        historyGroups: List<MovieGroup>,
        historyOverlays: Map<String, PosterAdapter.WatchOverlay>
    ) {
        val showHome = selectedCategory == "全部" && !filters.active
        heroPanel.isVisible = showHome && feed?.hero?.isNotEmpty() == true
        railContainer.isVisible = showHome
        if (!showHome) return
        val rails = HomePresentation.sections(
            historyGroups, feed?.let { PremiereCatalog.cached().rail() }, feed?.rails.orEmpty(), HomeCacheStore.moviePreviewItems()
        )
        val keys = rails.map { it.key }.toSet()
        railRows.keys.filter { it !in keys }.forEach { key ->
            railRows.remove(key)?.let { row ->
                row.binding.railList.adapter = null
                railContainer.removeView(row.binding.root)
            }
        }
        rails.forEachIndexed { index, rail ->
            val row = railRows[rail.key] ?: createRail(rail).also { railRows[rail.key] = it }
            val rowRoot = row.binding.root
            if (rowRoot.parent == null) railContainer.addView(rowRoot, index)
            else if (railContainer.indexOfChild(rowRoot) != index) {
                railContainer.removeView(rowRoot)
                railContainer.addView(rowRoot, index)
            }
            row.rail = rail
            row.binding.railTitle.text = rail.title
            row.binding.railSub.text = rail.subtitle
            val showMore = rail.key in listOf("bilibili", PremiereCatalog.KEY) ||
                (rail.key != "history" && rail.items.any { it.sources.isNotEmpty() })
            row.binding.railMore.text =
                if (rail.key == "bilibili" && rail.items.isEmpty()) "查看榜单" else "全部"
            row.binding.railMore.contentDescription = "查看全部" + rail.title
            row.binding.railMore.isVisible = showMore
            row.binding.icMore.isVisible = showMore
            row.binding.railList.isVisible = rail.items.isNotEmpty()
            row.adapter.setRanked(rail.title.contains("榜"))
            row.adapter.setWatchOverlays(if (rail.key == "history") historyOverlays else emptyMap())
            row.adapter.submit(rail.items)
        }
    }

    private fun createRail(rail: Rail): RailRow {
        val rowBinding = ItemRailBinding.inflate(inflater, railContainer, false)
        val adapter = PosterAdapter(rail.items, ranked = rail.title.contains("榜")) {
            if (it.sources.isNotEmpty()) onOpenDetail(it, rail.key == "history")
        }
        val row = RailRow(rowBinding, adapter, rail)
        val list = rowBinding.railList
        list.layoutManager = LinearLayoutManager(rowBinding.root.context, RecyclerView.HORIZONTAL, false)
        list.itemAnimator = null
        list.adapter = adapter
        val open = View.OnClickListener {
            val section = row.rail
            if (section.key == PremiereCatalog.KEY) {
                onOpenCategory(section.title, "[]", PremiereCatalog.KEY)
                return@OnClickListener
            }
            val category = when (section.key) {
                "bilibili" -> "bilibili"
                "电影" -> if (section.title.contains("榜")) "platform_rank" else "电影"
                else -> section.key.takeIf { it in CmsApi.broadCategories }
            }
            val preview = if (category != "platform_rank") section.items.take(20) else section.items
            onOpenCategory(section.title, Json.gson.toJson(preview), category)
        }
        rowBinding.railMore.apply {
            setOnClickListener(open)
            tvFocus()
        }
        rowBinding.icMore.apply {
            setOnClickListener(open)
            if (context.isTelevision()) isFocusable = false
        }
        return row
    }

    fun renderDiscover(
        selectedCategory: String,
        discoverGroups: Collection<MovieGroup>,
        order: CatalogOrder,
        feedSavedAt: Long,
        feedPartial: Boolean,
        filters: CatalogFilter,
        categoryLoading: Boolean,
        loadingMore: Boolean,
        hasMore: Boolean,
        pageError: String?,
        replace: Boolean = false
    ) {
        val rawPool = if (selectedCategory == "电影") {
            discoverGroups.filterNot { CmsApi.isCommentaryOrClip(it) }
                .ifEmpty { discoverGroups.toList() }
        } else {
            discoverGroups
        }
        val sorted = order.sort(filters.apply(rawPool))
        discoverAdapter.showDoubanScore(order == CatalogOrder.DOUBAN)
        if (replace) discoverAdapter.replace(sorted) else discoverAdapter.submit(sorted)
        val updates = selectedCategory == HomePresentation.UPDATES
        val global = updates || selectedCategory == "全部"
        btnCatalogSort.isVisible = !updates
        tvDiscoverTitle.text = when {
            !global -> selectedCategory
            order == CatalogOrder.UPDATED -> "片库更新"
            else -> "全部影片"
        }
        discoverSub.text = when {
            global && feedSavedAt > 0L && feedPartial && !filters.active -> "部分片源未响应，已保留可用内容"
            global && feedSavedAt > 0L && !filters.active && order == CatalogOrder.UPDATED ->
                "首页同步 " + android.text.format.DateFormat.format("MM/dd HH:mm", feedSavedAt)
            global && feedSavedAt == 0L && !filters.active -> "正在同步片库…"
            categoryLoading && discoverGroups.isEmpty() -> "正在加载 ${selectedCategory}…"
            filters.active -> "符合 ${sorted.size} 部 · 已加载 ${discoverGroups.size} 部"
            categoryLoading -> "已显示 ${sorted.size} 部 · 正在补充片单"
            order == CatalogOrder.DOUBAN && sorted.isNotEmpty() && sorted.first().doubanScore == null ->
                "已加载 ${sorted.size} 部 · 暂无豆瓣评分"
            else -> "已加载 ${sorted.size} 部"
        }
        btnCatalogSort.bindCatalogSort(order) { selected -> onOrderChanged(selected) }
        btnCatalogFilter.showCatalogFilters(filters)
        updateLoadMoreTip(discoverGroups, filters, categoryLoading, loadingMore, hasMore, pageError)
    }

    fun updateLoadMoreTip(
        discoverGroups: Collection<MovieGroup>,
        filters: CatalogFilter,
        categoryLoading: Boolean,
        loadingMore: Boolean,
        hasMore: Boolean,
        pageError: String?
    ) {
        loadMoreTip.text = pageError ?: when {
            loadingMore || categoryLoading -> "正在加载更多…"
            filters.active && hasMore -> "点这里继续筛选下一批影片"
            filters.active && discoverGroups.none(filters::matches) -> "已加载的影片中暂无匹配"
            discoverGroups.isEmpty() && hasMore -> "点这里继续加载"
            discoverGroups.isEmpty() -> "这个分类暂时没有内容"
            hasMore -> "继续下滑，或点这里加载更多"
            else -> "已经到底了 · 共 " + discoverGroups.size + " 部"
        }
    }

    fun release() {
        activeDotAnimators.forEach { it.cancel() }
        activeDotAnimators.clear()
        discoverList.removeOnLayoutChangeListener(heroLayoutListener)
        heroPager.unregisterOnPageChangeCallback(heroPageCallback)
        resetHeroTilt()
        heroPager.adapter = null
        discoverList.adapter = null
        railRows.values.forEach { it.binding.railList.adapter = null }
        railRows.clear()
        chipNames = emptyList()
    }
}
