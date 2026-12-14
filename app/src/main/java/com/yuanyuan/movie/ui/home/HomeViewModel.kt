package com.yuanyuan.movie.ui.home

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.CatalogFacet
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.CatalogOrder
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Rail
import com.yuanyuan.movie.ui.PosterAdapter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class HomeUiState(
    val feed: HomeFeed? = null,
    val feedSavedAt: Long = 0L,
    val feedPartial: Boolean = false,
    val selectedCategory: String = "全部",
    val categories: List<String> = listOf("全部") + CmsApi.broadCategories,
    val order: CatalogOrder = CatalogOrder.UPDATED,
    val filters: CatalogFilter = CatalogFilter(),
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val showList: Boolean = false,
    val showEmpty: Boolean = false,
    val emptyMessage: String = "",
    val pageError: String? = null,
    val loadingMore: Boolean = false,
    val categoryLoading: Boolean = false,
    val hasMore: Boolean = true,
    val discoverItems: List<MovieGroup> = emptyList(),
    val historyGroups: List<MovieGroup> = emptyList(),
    val historyOverlays: Map<String, PosterAdapter.WatchOverlay> = emptyMap(),
    val replaceTick: Long = 0L,
    val railsVersion: Long = 0L
)

/**
 * 首页状态协调 ViewModel：通过 StateFlow 暴露状态并配合 SavedStateHandle 恢复选择，
 * 首页缓存加载、榜单/历史刷新与分类分页状态分别委托给独立 Repository / Store。
 */
internal class HomeViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {

    private companion object {
        const val KEY_CATEGORY = "home_selected_category"
        const val KEY_FILTER_PREFIX = "home_filter_"
    }

    private val feedRepository = HomeFeedRepository()
    private val rankRepository = HomeRankRepository()
    private val categoryStore = HomeCategoryStore(feedRepository)

    private fun restoreFiltersFromHandle(): CatalogFilter = CatalogFilter(
        CatalogFacet.entries.mapNotNull { facet ->
            savedStateHandle.get<String>(KEY_FILTER_PREFIX + facet.name)?.let { facet to it }
        }.toMap()
    )

    private val _uiState = MutableStateFlow(
        HomeUiState(
            selectedCategory = savedStateHandle.get<String>(KEY_CATEGORY) ?: "全部",
            order = runCatching { Prefs.catalogOrder }.getOrDefault(CatalogOrder.UPDATED),
            filters = restoreFiltersFromHandle()
        )
    )
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    private var feed: HomeFeed? = null
    private var feedSourceSignature: String? = null
    private var feedSavedAt = 0L
    private var feedPartial = false
    private var selectedCategory: String = _uiState.value.selectedCategory
    private var order: CatalogOrder = _uiState.value.order
    private var filters: CatalogFilter = _uiState.value.filters

    private var loadJob: Job? = null
    private var moreJob: Job? = null
    private var rankJob: Job? = null
    private var warmJob: Job? = null
    private var historyJob: Job? = null

    private var initialized = false
    private var homeLoaded = false
    private var generation = 0
    private var rankRevision = 0
    private var pageRevision = 0
    private var loadingMore = false
    private var categoryLoading = false
    private var pageError: String? = null
    private var historyGroups: List<MovieGroup> = emptyList()
    private var historyOverlays: Map<String, PosterAdapter.WatchOverlay> = emptyMap()

    fun discoverGroupsCollection(): Collection<MovieGroup> = categoryStore.discoverGroups.values

    fun restoreExternalState(category: String?, restoredFilters: CatalogFilter?) {
        if (!category.isNullOrBlank() && savedStateHandle.get<String>(KEY_CATEGORY) == null) {
            selectedCategory = category
            savedStateHandle[KEY_CATEGORY] = category
        }
        if (restoredFilters != null && !filters.active && restoredFilters.active) {
            filters = restoredFilters
            saveFiltersToHandle(restoredFilters)
        }
        publishState()
    }

    fun ensureInitialized(isResumed: () -> Boolean) {
        order = Prefs.catalogOrder
        if (initialized && feed != null) {
            publishState()
            refreshHistory()
            return
        }
        initialized = false
        categoryLoading = false
        loadingMore = false
        publishState(loading = true, showList = false, showEmpty = false)
        viewModelScope.launch {
            val start = generation
            val cached = feedRepository.readCached()?.takeIf { it.sourceSignature == feedRepository.currentSourceSignature() }
            val restored = cached?.let { withContext(Dispatchers.IO) { feedRepository.withCachedBili(it.feed) } }
            if (start != generation) {
                initialized = true
                return@launch
            }
            if (cached != null && restored != null && cached.sourceSignature == feedRepository.currentSourceSignature()) {
                applyFeed(restored, sourceSignature = cached.sourceSignature, savedAt = cached.savedAt)
                homeLoaded = true
            }
            initialized = true
            if (cached != null) publishState(loading = false)
            if (cached == null || !feedRepository.isFresh(cached)) {
                load(manual = false, isResumed = isResumed)
            } else {
                refreshLiveRank(isResumed = isResumed())
                fillShortHomeIfNeeded()
            }
            refreshHistory()
        }
    }

    fun onResume(isResumed: () -> Boolean) {
        if (!initialized) return
        if (order != Prefs.catalogOrder) {
            order = Prefs.catalogOrder
            publishState()
        }
        refreshHistory()
        val stale = feedRepository.isStale(homeLoaded, feedSourceSignature, feedSavedAt)
        if (stale && loadJob?.isActive != true) {
            load(manual = false, isResumed = isResumed)
        } else {
            refreshLiveRank(isResumed = isResumed())
        }
    }

    fun onPause() {
        rankRevision++
        rankJob?.cancel()
        warmJob?.cancel()
    }

    fun onRefresh(isResumed: () -> Boolean) {
        if (selectedCategory == "全部") load(manual = true, isResumed = isResumed)
        else loadCategory(reset = true)
    }

    fun setOrder(selected: CatalogOrder) {
        order = selected
        Prefs.catalogOrder = selected
        publishState()
    }

    fun setFilters(selection: CatalogFilter) {
        filters = selection
        saveFiltersToHandle(selection)
        publishState(bumpRails = true)
    }

    fun notifyExternalRailsChanged() {
        publishState(bumpRails = true)
    }

    fun onBiliSyncSnapshot(snapshot: BiliRankSync.Snapshot?) {
        if (snapshot != null && BiliRankSync.isCurrent(snapshot)) {
            val existing = feed?.rails?.firstOrNull { it.key == "bilibili" }
            if (existing == null || snapshot.items.size >= existing.items.size) {
                updateRail(snapshot.rail())
            }
        }
    }

    fun refreshHistory() {
        historyJob?.cancel()
        historyJob = viewModelScope.launch {
            val snap = rankRepository.loadHistory(10)
            if (snap.groups != historyGroups || snap.overlays != historyOverlays) {
                historyGroups = snap.groups
                historyOverlays = snap.overlays
                publishState(bumpRails = true)
            }
        }
    }

    fun load(manual: Boolean, isResumed: () -> Boolean = { true }) {
        if (manual && loadJob?.isActive == true) {
            publishState(refreshing = true)
            return
        }
        val request = feedRepository.beginRequest()
        val epoch = ++generation
        rankRevision++
        pageRevision++
        loadJob?.cancel()
        rankJob?.cancel()
        warmJob?.cancel()
        moreJob?.cancel()
        loadingMore = false
        categoryLoading = false
        pageError = null
        val cold = feed?.items.isNullOrEmpty()
        publishState(loading = cold, refreshing = manual, showList = !cold, showEmpty = false)
        loadJob = viewModelScope.launch {
            try {
                val result = feedRepository.loadFirstPage { partial ->
                    if (cold) {
                        val cachedRank = feedRepository.withCachedBili(partial)
                        withContext(Dispatchers.Main) {
                            if (epoch == generation && feedRepository.accepts(request)) {
                                applyFeed(cachedRank, request.signature, 0L)
                                publishState(loading = false)
                            }
                        }
                    }
                }
                if (epoch != generation || !feedRepository.accepts(request)) return@launch
                if (result.items.isEmpty()) {
                    showHomeFailure()
                    return@launch
                }
                val previousBili = feed?.takeIf { feedSourceSignature == request.signature }?.rails?.firstOrNull { it.key == "bilibili" }?.items.orEmpty()
                val initial = withContext(Dispatchers.IO) { feedRepository.withCachedBili(result, previousBili) }
                if (epoch != generation || !feedRepository.accepts(request)) return@launch
                val at = System.currentTimeMillis()
                applyFeed(initial, request.signature, at)
                homeLoaded = true
                feedRepository.save(request, initial, at)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (epoch == generation) showHomeFailure()
            } finally {
                if (epoch == generation) {
                    publishState(loading = false, refreshing = false)
                }
            }
            if (epoch == generation && homeLoaded) {
                if (loadJob === coroutineContext[Job]) loadJob = null
                refreshLiveRank(force = manual, isResumed = isResumed())
                fillShortHomeIfNeeded()
                val seeds = feed?.items.orEmpty()
                warmJob = viewModelScope.launch {
                    delay(8000)
                    if (isResumed()) feedRepository.prewarmSources(seeds, limit = 3)
                }
            }
        }
    }

    private fun showHomeFailure() {
        if (feed?.items.isNullOrEmpty()) {
            homeLoaded = false
            val msg = if (Prefs.enabledSources().isEmpty()) {
                "尚未启用片源，请到「我的 → 片源管理」开启"
            } else {
                "暂时没有获取到内容，请重试或检查片源"
            }
            publishState(showList = false, showEmpty = true, emptyMessage = msg)
        } else {
            pageError = "更新失败，已保留当前内容；下拉刷新重试"
            publishState()
        }
    }

    /** 后台只更新对应榜单，保留已加载的分类和首页页码。 */
    private fun refreshLiveRank(force: Boolean = false, isResumed: Boolean = true) {
        if (!homeLoaded || !isResumed) return
        val base = feed ?: return
        rankRepository.triggerExternalRefresh(categoryStore.allGroups.values.toList(), base, force)
        if (rankJob?.isActive == true) return
        val epoch = generation
        val revision = ++rankRevision
        rankJob = viewModelScope.launch {
            try {
                val movieRail = rankRepository.refreshPlatformLiveRank(base, force)
                if (epoch != generation || revision != rankRevision) return@launch
                movieRail?.let(::updateRail)
                // Rank data has its own cache. Saving a feed here would renew the CMS timestamp.
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    fun updateRail(rail: Rail) {
        val base = feed ?: return
        val updated = rankRepository.mergeRail(base, rail) ?: return
        feed = updated
        publishState(bumpRails = true)
    }

    private fun applyFeed(
        result: HomeFeed,
        sourceSignature: String,
        savedAt: Long
    ) {
        val sourcesChanged = categoryStore.resetIfSourcesChanged(sourceSignature, selectedCategory)
        if (sourcesChanged && selectedCategory != "全部") {
            pageRevision++
            moreJob?.cancel()
            categoryLoading = false
        }
        feed = feedRepository.applyLatestBiliRail(result)
        feedSourceSignature = sourceSignature
        feedSavedAt = savedAt
        feedPartial = savedAt > 0L && feedRepository.partial(result)
        val shouldLoadCategory = categoryStore.applyFirstPage(
            result, sourceSignature, selectedCategory, sourcesChanged, categoryLoading
        )
        if (shouldLoadCategory) loadCategory()
        publishState(showList = true, showEmpty = false, bumpRails = true)
    }

    fun fillShortHomeIfNeeded() {
        if (categoryStore.shouldFillShortHome(selectedCategory)) {
            loadMore()
        }
    }

    fun loadMore() {
        if (loadingMore || categoryLoading || !categoryStore.hasMore) return
        if (selectedCategory != "全部") {
            loadCategory()
            return
        }
        if (loadJob?.isActive == true) return
        val sourceSignature = feedSourceSignature ?: feedRepository.currentSourceSignature()
        val cursor = categoryStore.nextGlobalCursor(feed?.firstPages.orEmpty())
        val known = categoryStore.allGroups.keys.toSet()
        val revision = ++pageRevision
        loadingMore = true
        pageError = null
        publishState()
        moreJob = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) { cursor.load(known) }
                if (revision != pageRevision) return@launch
                categoryStore.applyGlobalPageResult(next, sourceSignature)
                if (next.retryOnly) pageError = "部分片源未响应，点这里重试"
                publishState()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (revision == pageRevision) pageError = "加载失败，点这里重试"
            } finally {
                if (revision == pageRevision) {
                    loadingMore = false
                    publishState()
                }
            }
        }
    }

    private fun loadCategory(reset: Boolean = false) {
        if ((categoryLoading && !reset) || selectedCategory == "全部") return
        val category = selectedCategory
        val sourceSignature = feedRepository.currentSourceSignature()
        val cursor = categoryStore.nextCategoryCursor(category, reset)
        val known = categoryStore.knownCategoryKeys(reset)
        val revision = ++pageRevision
        moreJob?.cancel()
        categoryLoading = true
        pageError = null
        publishState()
        moreJob = viewModelScope.launch {
            try {
                val next = withContext(Dispatchers.IO) {
                    var lastRender = 0L
                    cursor.load(known) { groups ->
                        withContext(Dispatchers.Main) {
                            if (revision == pageRevision) {
                                categoryStore.mergeCategoryPartial(category, sourceSignature, groups)
                                val now = SystemClock.elapsedRealtime()
                                if (lastRender == 0L || now - lastRender >= 180) {
                                    lastRender = now
                                    publishState()
                                }
                            }
                        }
                    }
                }
                if (revision != pageRevision) return@launch
                categoryStore.applyCategoryPageResult(category, sourceSignature, reset, next)
                if (next.retryOnly) pageError = "部分片源未响应，点这里重试"
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (revision == pageRevision) {
                    categoryStore.hasMore = true
                    if (reset) categoryStore.categoryPager = cursor
                    pageError = "加载「" + category + "」失败，点这里重试"
                }
            } finally {
                if (revision == pageRevision) {
                    categoryLoading = false
                    publishState(refreshing = false)
                }
            }
        }
    }

    fun selectCategory(name: String): Boolean {
        if (selectedCategory == name) return false
        categoryStore.saveInProgressSnapshot(selectedCategory, categoryLoading)
        pageRevision++
        moreJob?.cancel()
        categoryLoading = false
        loadingMore = false
        pageError = null
        selectedCategory = name
        savedStateHandle[KEY_CATEGORY] = name
        val action = categoryStore.switchCategory(name)
        publishState(refreshing = false, replace = true, bumpRails = true)
        when {
            name == "全部" -> fillShortHomeIfNeeded()
            action == HomeCategoryStore.CategoryRefreshAction.LOAD -> loadCategory()
            action == HomeCategoryStore.CategoryRefreshAction.RESET -> loadCategory(reset = true)
        }
        return true
    }

    private fun saveFiltersToHandle(selection: CatalogFilter) {
        CatalogFacet.entries.forEach { facet ->
            val value = selection.selections[facet]
            if (value == null) savedStateHandle.remove<String>(KEY_FILTER_PREFIX + facet.name)
            else savedStateHandle[KEY_FILTER_PREFIX + facet.name] = value
        }
    }

    private fun fallbackCategories() = listOf("全部") + CmsApi.broadCategories

    private fun publishState(
        loading: Boolean = _uiState.value.loading,
        refreshing: Boolean = _uiState.value.refreshing,
        showList: Boolean = _uiState.value.showList,
        showEmpty: Boolean = _uiState.value.showEmpty,
        emptyMessage: String = _uiState.value.emptyMessage,
        replace: Boolean = false,
        bumpRails: Boolean = false
    ) {
        val currentFeed = feed
        _uiState.update { prev ->
            prev.copy(
                feed = currentFeed,
                feedSavedAt = feedSavedAt,
                feedPartial = feedPartial,
                selectedCategory = selectedCategory,
                categories = currentFeed?.categories?.takeIf { it.isNotEmpty() } ?: fallbackCategories(),
                order = order,
                filters = filters,
                loading = loading,
                refreshing = refreshing,
                showList = showList,
                showEmpty = showEmpty,
                emptyMessage = emptyMessage,
                pageError = pageError,
                loadingMore = loadingMore,
                categoryLoading = categoryLoading,
                hasMore = categoryStore.hasMore,
                discoverItems = categoryStore.discoverGroups.values.toList(),
                historyGroups = historyGroups,
                historyOverlays = historyOverlays,
                replaceTick = if (replace) prev.replaceTick + 1 else prev.replaceTick,
                railsVersion = if (bumpRails) prev.railsVersion + 1 else prev.railsVersion
            )
        }
    }
}
