package com.yuanyuan.movie.ui

import android.os.Bundle
import androidx.core.view.isVisible
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.reflect.TypeToken
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.CategoryPager
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.CatalogOrder
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlatformLiveRank
import com.yuanyuan.movie.data.PlatformRankStore
import com.yuanyuan.movie.data.PremiereCatalog
import com.yuanyuan.movie.databinding.ActivityCategoryBinding
import com.yuanyuan.movie.widget.GridSpacing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class CategoryActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_TITLE = "title"
        const val EXTRA_ITEMS = "items"
        const val EXTRA_CATEGORY = "category"
    }

    private lateinit var binding: ActivityCategoryBinding
    private lateinit var pageTitle: String
    private lateinit var adapter: PosterAdapter
    private var items: List<MovieGroup> = emptyList()
    private var showWeek = false
    private var order = CatalogOrder.UPDATED
    private var filters = CatalogFilter()
    private var category: String? = null
    private var pager: CategoryPager? = null
    private val catalog = LinkedHashMap<String, MovieGroup>()
    private val more: TextView get() = binding.catalogMore.root
    private var loadingPage = false
    private var platformPage = false
    private var pageError = false
    private var biliSnapshot: BiliRankSync.Snapshot? = null
    private var premiereSnapshot: PremiereCatalog.Snapshot? = null
    private val premierePage get() = intent.getStringExtra(EXTRA_CATEGORY) == PremiereCatalog.KEY
    private var refreshJob: Job? = null
    private var refreshRevision = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        installPageReturn()
        enableEdgeToEdge(
            statusBarStyle = appBarStyle(),
            navigationBarStyle = appBarStyle()
        )
        binding = ActivityCategoryBinding.inflate(layoutInflater)
        setContentView(binding.root)

        pageTitle = intent.getStringExtra(EXTRA_TITLE).orEmpty().ifBlank { "全部影片" }
        val raw = intent.getStringExtra(EXTRA_ITEMS).orEmpty()
        val type = object : TypeToken<List<MovieGroup>>() {}.type
        items = runCatching {
            Json.gson.fromJson<List<MovieGroup>>(raw, type)
        }.getOrNull().orEmpty()
        val key = intent.getStringExtra(EXTRA_CATEGORY)
        val isBiliPage = key == "bilibili" || (key == null && pageTitle.contains("B站"))
        platformPage = key == "platform_rank" || (key == null && pageTitle.contains("热榜") && !isBiliPage)
        val ranked = premierePage || platformPage || isBiliPage || (key == null && pageTitle.contains("榜"))
        category = if (ranked) null else intent.getStringExtra(EXTRA_CATEGORY) ?: when (pageTitle) {
            "院线新片" -> "电影"
            "全部影片" -> "全部"
            else -> pageTitle
        }
        order = savedInstanceState?.getString("catalog_order")?.let { CatalogOrder.valueOf(it) }
            ?: if (ranked) CatalogOrder.RANK else Prefs.catalogOrder
        showWeek = savedInstanceState?.getBoolean("week") ?: false
        filters = savedInstanceState.restoreCatalogFilters()
        category?.let { name ->
            CmsApi.mergeInto(catalog, items.filter { CmsApi.matchesCategory(it, name) })
            if (name == "电影") CmsApi.mergeInto(catalog, HomeCacheStore.moviePreviewItems())
        }
        binding.swipeRefresh.isEnabled = category != null || premierePage || platformPage || isBiliPage
        if (premierePage) {
            premiereSnapshot = PremiereCatalog.cached()
            items = premiereSnapshot?.items.orEmpty()
        }
        if (isBiliPage) {
            val cached = BiliRankSync.cached(seed = items)
            biliSnapshot = cached
            items = cached.items
        }

        binding.tvTitle.text = pageTitle
        binding.btnBack.apply {
            tvFocus()
            applePress(pressedScale = 0.90f)
            setOnClickListener { finish() }
        }

        // 顶部标题栏必须让开状态栏/刘海，否则标题会和状态栏图标叠在一起。
        val headerBaseTop = binding.header.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.header) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val tvSafe = televisionInsets()
            binding.root.setPadding(bars.left + tvSafe.left, tvSafe.top, bars.right + tvSafe.right, tvSafe.bottom)
            v.setPadding(v.paddingLeft, headerBaseTop + bars.top, v.paddingRight, v.paddingBottom)
            insets
        }

        more.setOnClickListener { loadCatalog() }
        binding.btnClearFilters.apply {
            tvFocus()
            applePress(pressedScale = 0.95f)
            setOnClickListener {
                this@CategoryActivity.filters = CatalogFilter()
                showWeek = false
                render()
                binding.list.scrollToPosition(0)
                if (!isInTouchMode) binding.btnCatalogFilter.requestFocus()
            }
        }
        more.tvFocus()
        val list = binding.list
        val listBaseLeft = list.paddingLeft
        val listBaseTop = list.paddingTop
        val listBaseRight = list.paddingRight
        val listBaseBottom = list.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(list) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.setPadding(listBaseLeft, listBaseTop, listBaseRight, listBaseBottom + if (!more.isVisible) bottom else 0)
            (more.layoutParams as android.view.ViewGroup.MarginLayoutParams).let { params ->
                if (params.bottomMargin != bottom) {
                    params.bottomMargin = bottom
                    more.layoutParams = params
                }
            }
            insets
        }
        val grid = list.useGrid()
        list.addItemDecoration(GridSpacing(dp(12)))
        adapter = PosterAdapter(emptyList(), grid = true, ranked = ranked) {
            Nav.openDetail(this, it)
        }
        list.adapter = adapter

        binding.swipeRefresh.setOnRefreshListener {
            when {
                premierePage -> PremiereCatalog.refresh(force = true)
                category != null -> loadCatalog(reset = true)
                isBiliPage -> BiliRankSync.refresh(seed = items, force = true)
                else -> refreshRank()
            }
        }
        if (category != null) list.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(view: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0 && !pageError && grid.findLastVisibleItemPosition() >= grid.itemCount - 2 * grid.spanCount) {
                    loadCatalog()
                }
            }
        })

        binding.btnSortLatest.applePress(pressedScale = 0.93f)
        binding.btnSortWeek.applePress(pressedScale = 0.93f)
        binding.btnSortWeek.isVisible = !premierePage
        binding.btnSortWeek.setOnClickListener {
            showWeek = !showWeek
            render()
            list.scrollToPosition(0)
        }
        binding.btnSortWeek.tvFocus()
        binding.btnCatalogFilter.bindCatalogFilters(
            { recentSelection(if (category == null) items else catalog.values, showWeek) }, { filters }
        ) { selection ->
            filters = selection
            render()
            list.scrollToPosition(0)
        }
        render()
        // 热榜页打开时静默刷新一次：首页传进来的可能是上一次缓存的 20 条，
        // 重新抓平台榜并补搜后才拿到当前完整的可播放清单。
        if (premierePage) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    PremiereCatalog.state.collect {
                        premiereSnapshot = PremiereCatalog.cached()
                        items = premiereSnapshot?.items.orEmpty()
                        binding.swipeRefresh.isRefreshing = premiereSnapshot?.loading == true && items.isEmpty()
                        render()
                    }
                }
            }
            PremiereCatalog.refresh()
        } else if (category != null) {
            loadCatalog()
        } else if (platformPage) {
            binding.swipeRefresh.post { refreshRank(force = true) }
        } else if (isBiliPage) {
            lifecycleScope.launch {
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    BiliRankSync.state.collect { snapshot ->
                        if (snapshot != null && BiliRankSync.isCurrent(snapshot)) {
                            if (!snapshot.loading) binding.swipeRefresh.isRefreshing = false
                            if (!snapshot.loading || snapshot.items.size >= items.size) {
                                biliSnapshot = snapshot
                                items = snapshot.items
                                render()
                            }
                        }
                    }
                }
            }
            BiliRankSync.refresh(seed = items)
        }
    }

    private fun loadCatalog(reset: Boolean = false) {
        val name = category ?: return
        if (!reset && (refreshJob?.isActive == true || pager?.hasMore == false)) return
        if (reset) refreshJob?.cancel()
        val cursor = if (reset) CategoryPager(name) else pager ?: CategoryPager(name)
        val known = if (reset || pager == null) emptySet() else catalog.keys.toSet()
        val sourceSignature = HomeCacheStore.currentSourceSignature()
        val revision = ++refreshRevision
        pageError = false
        loadingPage = true
        if (catalog.isEmpty()) render() else updateFooter()
        refreshJob = lifecycleScope.launch {
            try {
                val batch = withContext(Dispatchers.IO) {
                    var lastRender = 0L
                    cursor.load(known) { groups ->
                        withContext(Dispatchers.Main) {
                            if (revision == refreshRevision) {
                                CmsApi.mergeInto(catalog, groups)
                                val now = android.os.SystemClock.elapsedRealtime()
                                if (lastRender == 0L || now - lastRender >= 180) {
                                    lastRender = now
                                    if (name == "电影") HomeCacheStore.publishMoviePreview(sourceSignature, catalog.values)
                                    render()
                                }
                            }
                        }
                    }
                }
                if (revision != refreshRevision) return@launch
                if (reset && batch.groups.isNotEmpty()) {
                    catalog.clear()
                    CmsApi.mergeInto(catalog, batch.groups)
                }
                pager = batch.next
                if (name == "电影") HomeCacheStore.publishMoviePreview(sourceSignature, catalog.values)
                pageError = batch.retryOnly
            } catch (e: CancellationException) { throw e } catch (_: Exception) {
                if (revision == refreshRevision) {
                    pageError = true
                    if (reset) pager = cursor
                }
            } finally {
                if (revision == refreshRevision) {
                    loadingPage = false
                    binding.swipeRefresh.isRefreshing = false
                    render()
                }
            }
        }
    }

    private fun updateFooter() {
        val available = category != null && (loadingPage || pageError || pager?.hasMore == true)
        if (more.isVisible != available) {
            more.isVisible = available
            ViewCompat.requestApplyInsets(binding.list)
        }
        if (!available) return
        more.isEnabled = !loadingPage
        more.text = when {
            loadingPage -> if (catalog.isEmpty()) "正在加载片库…" else "正在更新片库…"
            pageError -> if (catalog.isEmpty()) "点击重试" else "部分内容未加载，点击重试"
            filters.active || showWeek -> "继续筛选下一批"
            else -> "加载更多"
        }
    }

    private fun render() {
        val pool = if (category == null) items else catalog.values
        val filtered = recentSelection(pool, showWeek)
        val visible = order.sort(filters.apply(filtered))
        adapter.setRanked(order == CatalogOrder.RANK && !premierePage)
        adapter.showDoubanScore(order == CatalogOrder.DOUBAN)
        adapter.submit(visible)
        val narrowed = filters.active || showWeek
        val pending = loadingPage || premiereSnapshot?.loading == true ||
            biliSnapshot?.loading == true || (platformPage && binding.swipeRefresh.isRefreshing)
        val summary = when {
            narrowed -> "符合 ${visible.size} 部 / 已加载 ${pool.size} 部"
            biliSnapshot != null -> biliSnapshot?.subtitle.orEmpty().replaceFirst("可播", "已匹配")
            premierePage -> premiereSnapshot?.subtitle.orEmpty()
            pool.isEmpty() && pending -> "正在更新…"
            pool.isEmpty() && pageError -> "加载失败"
            else -> "已加载 ${visible.size} 部"
        }
        binding.tvCount.text = if (order == CatalogOrder.DOUBAN && visible.isNotEmpty() &&
            visible.first().doubanScore == null) "$summary / 暂无评分" else summary
        binding.emptyHint.isVisible = visible.isEmpty()
        binding.emptyHint.text = when {
            pending -> "正在查找影片…"
            narrowed && pool.isNotEmpty() -> "已加载的影片中没有符合条件的内容"
            pageError -> "片库暂时无法连接"
            !binding.swipeRefresh.isEnabled -> "暂无影片"
            category == null -> "暂未匹配到影片，下拉重试"
            pager?.hasMore == true -> "本批暂无影片，可继续加载"
            else -> "暂无影片，下拉刷新"
        }
        binding.btnClearFilters.isVisible = filters.active
        binding.btnClearFilters.text = (filters.selections.values.joinToString(" / ")
            .ifBlank { "清除" }) + "  ×"
        binding.btnClearFilters.contentDescription = "清除全部筛选条件，" +
            (if (showWeek) "近7天更新，" else "") + filters.selections.values.joinToString("，")
        binding.btnSortWeek.isSelected = showWeek
        binding.btnSortWeek.contentDescription = "仅看近7天有片源更新的影片"
        updateFooter()
        binding.btnCatalogFilter.showCatalogFilters(filters)
        binding.btnSortLatest.bindCatalogSort(order, category == null) { selected ->
            order = selected
            if (category != null) Prefs.catalogOrder = selected
            render()
            binding.list.scrollToPosition(0)
        }
        binding.btnSortWeek.setThemeBackground(
            if (showWeek) R.attr.yyBgChipAccent else R.attr.yyBgChip
        )
        binding.btnSortWeek.setTextColor(
            themeColor(if (showWeek) R.attr.yyAccentText else R.attr.yyTextSecondary)
        )
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("catalog_order", order.name)
        outState.putBoolean("week", showWeek)
        outState.saveCatalogFilters(filters)
    }

    override fun finish() {
        if (isFinishing || isDestroyed) return
        super.finish()
        configureBackTransition(afterFinish = true)
    }

    override fun onDestroy() {
        refreshRevision++
        refreshJob?.cancel()
        binding.list.adapter = null
        super.onDestroy()
    }

    /** 下拉控件会先打开转圈状态，因此用任务判断是否正在刷新。 */
    private fun refreshRank(force: Boolean = true, silent: Boolean = false) {
        if (!platformPage || refreshJob?.isActive == true) return
        if (!silent) binding.swipeRefresh.isRefreshing = true
        if (items.isEmpty()) render()
        val revision = ++refreshRevision
        refreshJob = lifecycleScope.launch {
            try {
                val freshItems = withContext(Dispatchers.IO) {
                    val feed = CmsApi.loadHome(1)
                    val entries = PlatformLiveRank.refreshIfStale(force = force) ?: PlatformRankStore.entries
                    CmsApi.enrichPlatformRank(feed, entries).rails
                        .firstOrNull { it.key == "电影" && it.title == "全网热榜" }?.items.orEmpty()
                }
                if (revision != refreshRevision) return@launch
                if (freshItems.isNotEmpty()) {
                    items = freshItems
                    render()
                    if (!silent) Toast.makeText(this@CategoryActivity,
                        "已刷新 · 共 " + items.size + " 部", Toast.LENGTH_SHORT).show()
                } else if (!silent) {
                    Toast.makeText(this@CategoryActivity, "刷新失败，保留当前榜单", Toast.LENGTH_SHORT).show()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (!silent) Toast.makeText(this@CategoryActivity, "刷新失败，保留当前榜单", Toast.LENGTH_SHORT).show()
            } finally {
                if (revision == refreshRevision) {
                    binding.swipeRefresh.isRefreshing = false
                    if (items.isEmpty()) render()
                }
            }
        }
    }
}
