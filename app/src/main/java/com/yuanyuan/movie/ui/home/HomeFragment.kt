package com.yuanyuan.movie.ui.home

import android.os.Bundle
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.BiliRankSync
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.PremiereCatalog
import com.yuanyuan.movie.data.Rail
import com.yuanyuan.movie.databinding.FragmentHomeBinding
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.Nav
import com.yuanyuan.movie.ui.TiltMotionHub
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.isTelevision
import com.yuanyuan.movie.ui.restoreCatalogFilters
import com.yuanyuan.movie.ui.saveCatalogFilters
import com.yuanyuan.movie.ui.themeColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class HomeFragment : Fragment(R.layout.fragment_home) {

    private val viewModel: HomeViewModel by viewModels()
    private var _binding: FragmentHomeBinding? = null
    private var headerController: HomeHeaderController? = null
    private var feedRenderer: HomeFeedRenderer? = null
    private var lastReplaceTick = 0L
    private var lastHotHintFeed: com.yuanyuan.movie.data.HomeFeed? = null
    private var updatesOnly = false
    private var scrolledAfterRestore = false

    private val heroTiltListener = TiltMotionHub.Listener { tx, ty ->
        headerController?.applySwirlTilt(tx)
        feedRenderer?.applyHeroTilt(tx, ty)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = FragmentHomeBinding.bind(view)
        _binding = binding
        lastReplaceTick = viewModel.uiState.value.replaceTick
        lastHotHintFeed = null
        scrolledAfterRestore = false

        val television = requireContext().isTelevision()
        if (savedInstanceState != null) {
            updatesOnly = savedInstanceState.getBoolean("home_updates_only")
            viewModel.restoreExternalState(
                category = savedInstanceState.getString("home_selected_category"),
                restoredFilters = savedInstanceState.restoreCatalogFilters()
            )
        }

        feedRenderer = HomeFeedRenderer(
            inflater = layoutInflater,
            discoverList = binding.discoverList,
            television = television,
            initialOrder = viewModel.uiState.value.order,
            filtersProvider = { viewModel.uiState.value.filters },
            discoverGroupsProvider = { viewModel.discoverGroupsCollection() },
            onOpenDetail = { group, resume -> Nav.openDetail(requireContext(), group, resumePlayback = resume) },
            onOpenCategory = { title, json, category -> Nav.openCategory(requireContext(), title, json, category) },
            onSelectCategory = { name, _ ->
                val updates = name == HomePresentation.UPDATES
                val modeChanged = updatesOnly != updates
                updatesOnly = updates
                val category = if (updates) "全部" else name
                if (category == "全部" && viewModel.uiState.value.filters.active) {
                    viewModel.setFilters(com.yuanyuan.movie.data.CatalogFilter())
                }
                if (viewModel.selectCategory(category) || modeChanged) {
                    if (modeChanged) renderState(viewModel.uiState.value, false)
                    headerController?.resetHeaderCollapse()
                    _binding?.discoverList?.scrollToPosition(0)
                }
            },
            onOrderChanged = { selected -> viewModel.setOrder(selected) },
            onFiltersChanged = { selection ->
                viewModel.setFilters(selection)
                headerController?.resetHeaderCollapse()
                _binding?.discoverList?.scrollToPosition(0)
            },
            onLoadMore = ::loadMore
        )

        headerController = HomeHeaderController(
            binding = binding,
            television = television,
            isViewAttached = { isAdded && _binding != null },
            onScrollToTop = ::scrollToTop,
            onOpenSearchInput = { (activity as? MainActivity)?.openSearchInput() },
            onOpenSearchKeyword = { hot -> (activity as? MainActivity)?.openSearchKeyword(hot) },
            onOpenProfileTab = { (activity as? MainActivity)?.openTab(3) },
            onThemeChanged = { nightChanged -> if (!nightChanged) activity?.recreate() }
        )

        binding.discoverList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(list: RecyclerView, dx: Int, dy: Int) {
                headerController?.onScrolled(dy, list.canScrollVertically(-1))
                if (dy <= 0 || viewModel.uiState.value.pageError != null) return
                val manager = list.layoutManager as GridLayoutManager
                if (manager.findLastVisibleItemPosition() >= manager.itemCount - (2 * manager.spanCount + 1)) loadMore()
            }

            override fun onScrollStateChanged(list: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                    headerController?.onScrollIdle(list.canScrollVertically(-1))
                }
            }
        })
        binding.btnRetryHome.apply {
            applePress()
            setOnClickListener { viewModel.load(manual = true, isResumed = ::isResumedState) }
        }
        binding.refresh.setColorSchemeColors(requireContext().themeColor(R.attr.yyAccent))
        binding.refresh.setProgressBackgroundColorSchemeColor(requireContext().themeColor(R.attr.yySurface2))
        binding.refresh.setOnRefreshListener {
            viewModel.onRefresh(isResumed = ::isResumedState)
        }

        val hasSavedInstance = savedInstanceState != null
        viewModel.ensureInitialized(isResumed = ::isResumedState)

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderState(state, hasSavedInstance)
                    }
                }
                launch { PremiereCatalog.state.collect { viewModel.notifyExternalRailsChanged() } }
                launch { HomeCacheStore.moviePreviews.collect { viewModel.notifyExternalRailsChanged() } }
                launch { BiliRankSync.state.collect { viewModel.onBiliSyncSnapshot(it) } }
            }
        }
        if (!television) {
            viewLifecycleOwner.lifecycleScope.launch {
                viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                    launch {
                        while (true) {
                            delay(4800)
                            feedRenderer?.advanceHeroIfIdle()
                        }
                    }
                    launch {
                        while (true) {
                            delay(3800)
                            headerController?.rotateSearchHint()
                        }
                    }
                }
            }
        }
    }

    private fun renderState(state: HomeUiState, hasSavedInstance: Boolean) {
        val binding = _binding ?: return
        val renderer = feedRenderer ?: return
        binding.discoverList.isVisible = state.showList
        binding.loadingState.isVisible = state.loading
        binding.emptyState.isVisible = state.showEmpty
        binding.refresh.isRefreshing = state.refreshing
        if (state.showEmpty && state.emptyMessage.isNotBlank()) {
            binding.tvHomeError.text = state.emptyMessage
        }
        state.feed?.let { feed ->
            renderer.submitHero(HomePresentation.highlights(feed.hero, state.historyGroups))
            if (lastHotHintFeed !== feed) {
                lastHotHintFeed = feed
                headerController?.updateHotHints(feed)
            }
        }
        val current = if (updatesOnly && state.selectedCategory == "全部") HomePresentation.UPDATES else state.selectedCategory
        renderer.buildChips(state.categories, current)
        renderer.renderRails(
            feed = state.feed,
            selectedCategory = current,
            filters = state.filters,
            historyGroups = state.historyGroups,
            historyOverlays = state.historyOverlays
        )
        val replace = state.replaceTick != lastReplaceTick
        lastReplaceTick = state.replaceTick
        renderer.renderDiscover(
            selectedCategory = current,
            discoverGroups = state.discoverItems,
            order = if (current == HomePresentation.UPDATES) com.yuanyuan.movie.data.CatalogOrder.UPDATED else state.order,
            feedSavedAt = state.feedSavedAt,
            feedPartial = state.feedPartial,
            filters = state.filters,
            categoryLoading = state.categoryLoading,
            loadingMore = state.loadingMore,
            hasMore = state.hasMore,
            pageError = state.pageError,
            replace = replace
        )
        if (hasSavedInstance && !scrolledAfterRestore && state.feed != null && state.selectedCategory == "全部") {
            scrolledAfterRestore = true
            binding.discoverList.scrollToPosition(0)
        }
    }

    private fun isResumedState(): Boolean =
        isAdded && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    private fun updateRail(rail: Rail) = viewModel.updateRail(rail)

    private fun loadMore() = viewModel.loadMore()

    fun scrollToTop() {
        headerController?.resetHeaderCollapse()
        _binding?.discoverList?.smoothScrollToPosition(0)
    }

    override fun onResume() {
        super.onResume()
        if (!requireContext().isTelevision()) {
            TiltMotionHub.register(requireContext(), heroTiltListener)
        }
        viewModel.onResume(isResumed = ::isResumedState)
    }

    override fun onPause() {
        TiltMotionHub.unregister(heroTiltListener)
        feedRenderer?.resetHeroTilt()
        headerController?.cancelVortexCharge()
        viewModel.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        TiltMotionHub.unregister(heroTiltListener)
        headerController?.release()
        headerController = null
        feedRenderer?.release()
        feedRenderer = null
        _binding = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val state = viewModel.uiState.value
        outState.putBoolean("home_updates_only", updatesOnly)
        outState.putString("home_selected_category", state.selectedCategory)
        outState.saveCatalogFilters(state.filters)
    }
}
