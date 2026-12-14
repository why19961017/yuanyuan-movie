package com.yuanyuan.movie.ui.search

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.PopupMenu
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.flexbox.FlexboxLayout
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.CatalogOrder
import com.yuanyuan.movie.data.SportsCatalog
import com.yuanyuan.movie.data.directDetail
import com.yuanyuan.movie.databinding.FragmentSearchBinding
import com.yuanyuan.movie.ui.Nav
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.SourceActivity
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.appleReveal
import com.yuanyuan.movie.ui.applyAppleOpenTransition
import com.yuanyuan.movie.ui.bindCatalogFilters
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.isTelevision
import com.yuanyuan.movie.ui.setThemeBackground
import com.yuanyuan.movie.ui.settleAppleReveal
import com.yuanyuan.movie.ui.showCatalogFilters
import com.yuanyuan.movie.ui.themeColor
import com.yuanyuan.movie.ui.toast
import com.yuanyuan.movie.ui.tvFocus
import com.yuanyuan.movie.widget.GridSpacing
import kotlinx.coroutines.launch

class SearchFragment : Fragment(R.layout.fragment_search) {

    private val viewModel: SearchViewModel by viewModels()
    private var _binding: FragmentSearchBinding? = null
    private var adapter: PosterAdapter? = null
    private var suggestAdapter: SearchSuggestAdapter? = null
    private var suppressSuggest = false
    private var lastRenderedMode: SearchMode? = null
    private var lastHistory: List<String>? = null
    private var lastHotTitles: List<String>? = null

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = FragmentSearchBinding.bind(view)
        _binding = binding
        lastRenderedMode = null
        lastHistory = null
        lastHotTitles = null

        binding.searchInput.tvFocus()
        binding.btnSearchMore.apply {
            applePress()
            tvFocus()
            setOnClickListener { viewModel.loadMore() }
        }
        binding.btnSearchSort.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener {
                val popup = PopupMenu(context, this)
                val choices: List<CatalogOrder?> = listOf(null, CatalogOrder.DOUBAN, CatalogOrder.RELEASE_YEAR, CatalogOrder.UPDATED)
                choices.forEachIndexed { index, choice ->
                    popup.menu.add(1, index, index, choice?.label ?: "默认相关").isCheckable = true
                }
                popup.menu.setGroupCheckable(1, true, true)
                val currentOrder = viewModel.uiState.value.searchOrder
                popup.menu.findItem(choices.indexOf(currentOrder).coerceAtLeast(0))?.isChecked = true
                popup.setOnMenuItemClickListener { item ->
                    viewModel.setOrder(choices[item.itemId])
                    _binding?.resultList?.scrollToPosition(0)
                    true
                }
                popup.show()
            }
        }
        binding.btnSearchFilter.bindCatalogFilters(
            { viewModel.currentGroups() },
            { viewModel.uiState.value.filters }
        ) { selection ->
            viewModel.setFilters(selection)
            _binding?.resultList?.scrollToPosition(0)
        }

        adapter = PosterAdapter(emptyList(), grid = true) { group ->
            val direct = group.sources.firstNotNullOfOrNull { it.directDetail() }
            if (direct == null) Nav.openDetail(requireContext(), group)
            else Nav.openPlayer(requireContext(), direct, group, direct.lines.indexOf(direct.defaultLine).coerceAtLeast(0), 0)
        }
        binding.resultList.useGrid()
        binding.resultList.addItemDecoration(GridSpacing(dp(12)))
        binding.resultList.adapter = adapter

        suggestAdapter = SearchSuggestAdapter(
            onSelect = { item ->
                setQuerySilently(item.title)
                doSearch(item.title)
            },
            onFill = { item ->
                binding.searchInput.setText(item.title)
                binding.searchInput.setSelection(binding.searchInput.text?.length ?: 0)
                editQuery()
            }
        )
        binding.suggestList.layoutManager = LinearLayoutManager(requireContext())
        binding.suggestList.itemAnimator = null
        binding.suggestList.adapter = suggestAdapter
        binding.suggestList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) {
                    val b = _binding ?: return
                    val manager = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    manager?.hideSoftInputFromWindow(b.searchInput.windowToken, 0)
                }
            }
        })

        binding.searchInput.setOnFocusChangeListener { _, hasFocus ->
            _binding?.searchBox?.setThemeBackground(if (hasFocus) R.attr.yyBgSearchFocused else R.attr.yyBgSearch)
        }
        binding.btnSubmitSearch.apply {
            applePress()
            setOnClickListener { submitInput() }
            tvFocus()
        }
        binding.btnClear.apply {
            applePress(pressedScale = 0.88f)
            setOnClickListener {
                _binding?.searchInput?.setText("")
                editQuery()
            }
            tvFocus()
        }
        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val b = _binding ?: return
                val query = s?.toString()?.trim().orEmpty()
                b.btnClear.isVisible = query.isNotEmpty()
                b.btnSubmitSearch.isVisible = query.isNotEmpty()
                if (query.isEmpty()) {
                    viewModel.showDiscover()
                } else if (!suppressSuggest) {
                    // EditText restores its text after onViewCreated. It is not a new query.
                    val current = viewModel.uiState.value
                    if (current.mode == SearchMode.RESULT && query == current.submittedKeyword) return
                    viewModel.requestSuggestions(query, getString(R.string.search_suggest_direct))
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        binding.searchInput.setOnEditorActionListener { _, actionId, event ->
            val enter = event?.keyCode == KeyEvent.KEYCODE_ENTER || event?.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
            if (actionId != EditorInfo.IME_ACTION_SEARCH && actionId != EditorInfo.IME_ACTION_DONE && !enter) {
                return@setOnEditorActionListener false
            }
            if (event == null || (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0)) submitInput()
            true
        }
        binding.searchInput.setOnKeyListener { _, keyCode, event ->
            if ((keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER) &&
                event.action == KeyEvent.ACTION_UP
            ) {
                submitInput()
                true
            } else {
                false
            }
        }
        for (button in listOf(binding.btnEmptyOpenSources, binding.btnEmptyBackHot)) {
            button.applePress(pressedScale = 0.94f)
            button.tvFocus()
        }
        binding.btnBackDiscover.apply {
            setOnClickListener { closeResults() }
            tvFocus()
        }
        binding.btnClearHistory.apply {
            setOnClickListener { viewModel.clearHistory() }
            tvFocus()
        }

        // 进程重建后若恢复了上次搜索关键词但尚无结果，自动补查。
        val initial = viewModel.uiState.value
        if (initial.mode == SearchMode.RESULT && initial.submittedKeyword.isNotBlank()) {
            setQuerySilently(initial.submittedKeyword)
            if (!initial.noEnabledSources && initial.groups.isEmpty() && initial.sourceCount == 0) {
                doSearch(initial.submittedKeyword)
            }
        }
        viewModel.refreshHistory()
        viewModel.refreshHot()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::renderState)
            }
        }
    }

    private fun renderState(state: SearchUiState) {
        val binding = _binding ?: return
        val modeChanged = lastRenderedMode != null && lastRenderedMode != state.mode
        lastRenderedMode = state.mode

        binding.discoverPanel.isVisible = state.mode == SearchMode.DISCOVER
        binding.suggestPanel.isVisible = state.mode == SearchMode.SUGGEST
        binding.resultPanel.isVisible = state.mode == SearchMode.RESULT
        if (modeChanged) {
            when (state.mode) {
                SearchMode.DISCOVER -> binding.root.settleAppleReveal()
                SearchMode.SUGGEST -> binding.suggestPanel.appleReveal(dyDp = 6)
                SearchMode.RESULT -> binding.resultPanel.appleReveal(dyDp = 6)
            }
        }

        if (lastHistory != state.history) {
            lastHistory = state.history
            renderHistory(binding, state.history)
        }
        if (lastHotTitles != state.hotTitles) {
            lastHotTitles = state.hotTitles
            renderHotChips(binding, state.hotTitles)
        }

        binding.suggestProgress.isVisible = state.mode == SearchMode.SUGGEST && state.suggestLoading
        binding.tvSuggestHeader.text = getString(
            if (state.suggestLoading) R.string.search_suggest_loading else R.string.search_suggest_title
        )
        if (state.mode == SearchMode.SUGGEST) {
            suggestAdapter?.submit(state.suggestQuery, state.suggestions)
        }

        if (state.mode != SearchMode.RESULT) {
            binding.searchProgress.isVisible = false
            return
        }

        binding.resultStatus.isVisible = true
        if (state.noEnabledSources) {
            binding.searchProgress.isVisible = false
            binding.resultStatus.text = "请先启用片源"
            binding.btnSearchMore.isVisible = false
            binding.btnSearchSort.isVisible = false
            binding.btnSearchFilter.isVisible = false
            binding.resultList.isVisible = false
            adapter?.submit(emptyList())
            binding.resultEmpty.isVisible = true
            binding.renderEmpty(state)
            return
        }

        val done = state.completed >= state.sourceCount
        binding.searchProgress.isVisible = !done || state.searchingMore
        binding.btnSearchMore.isVisible = done && (state.searchingMore || state.hasNextPages)
        binding.btnSearchMore.isEnabled = !state.searchingMore
        adapter?.showDoubanScore(state.searchOrder == CatalogOrder.DOUBAN)
        adapter?.submit(state.visibleGroups)
        val hasGroups = state.groups.isNotEmpty()
        binding.btnSearchSort.isVisible = hasGroups
        binding.btnSearchSort.text = "排序 · ${state.searchOrder?.label ?: "相关"} ▾"
        binding.btnSearchSort.contentDescription = "排序，当前按${state.searchOrder?.label ?: "默认相关"}"
        binding.btnSearchSort.setThemeBackground(if (state.searchOrder != null) R.attr.yyBgChipAccent else R.attr.yyBgChip)
        binding.btnSearchFilter.isVisible = hasGroups
        binding.btnSearchFilter.showCatalogFilters(state.filters)

        val found = if (state.filters.active) "符合 ${state.visibleGroups.size} / ${state.groups.size} 条" else "找到 ${state.groups.size} 条"
        val unavailable = if (state.failedCount > 0) " · ${state.failedCount} 个片源未响应" else ""
        binding.resultStatus.text = when {
            state.completed == 0 && !done && !state.searchingMore && state.groups.isEmpty() -> "正在搜索全部片源…"
            state.searchingMore -> "正在加载后续结果 · $found"
            done -> "$found$unavailable"
            else -> "${state.completed}/${state.sourceCount} 个片源 · $found$unavailable"
        }
        val empty = done && !state.searchingMore && state.visibleGroups.isEmpty()
        binding.resultList.isVisible = !empty
        binding.resultEmpty.isVisible = empty
        if (empty) binding.renderEmpty(state)
    }

    private fun FragmentSearchBinding.renderEmpty(state: SearchUiState) {
        // Reuse the two focusable controls. Bind text and action together for each state.
        val primary = btnEmptyOpenSources
        val secondary = btnEmptyBackHot
        fun TextView.action(label: String, block: () -> Unit) {
            text = label
            setOnClickListener {
                if (resultPanel.isVisible && resultEmpty.isVisible) block()
            }
        }
        fun manageSources() {
            startActivity(Intent(requireContext(), SourceActivity::class.java))
            activity?.applyAppleOpenTransition()
        }
        when {
            state.noEnabledSources -> {
                resultEmptyIcon.setImageResource(R.drawable.ic_empty_sources)
                resultEmptyTitle.text = "没有启用片源"
                resultEmptyHint.text = "启用后返回，会自动搜索刚才的关键词。"
                primary.action("管理片源", ::manageSources)
                secondary.action("返回热门") {
                    setQuerySilently("")
                    closeResults()
                }
            }
            state.groups.isNotEmpty() && state.filters.active -> {
                resultEmptyIcon.setImageResource(R.drawable.ic_empty_filter)
                resultEmptyTitle.text = "没有符合筛选条件的结果"
                resultEmptyHint.text = "已找到 ${state.groups.size} 条，清除筛选即可查看。"
                primary.action("清除筛选") {
                    if (primary.hasFocus()) btnSearchFilter.requestFocus()
                    viewModel.setFilters(CatalogFilter())
                    resultList.scrollToPosition(0)
                }
                secondary.action("调整筛选") { btnSearchFilter.performClick() }
            }
            state.failedCount > 0 -> {
                val allFailed = state.failedCount == state.sourceCount
                resultEmptyIcon.setImageResource(if (allFailed) R.drawable.ic_empty_unreachable else R.drawable.ic_empty_partial)
                resultEmptyTitle.text = if (allFailed) "片源暂未响应" else "部分片源未响应"
                resultEmptyHint.text = if (allFailed) "请检查网络后重试，或在片源管理中测试连接。"
                    else "已响应的片源没有匹配结果，可重试或修改关键词。"
                primary.action("重新搜索") { doSearch(state.submittedKeyword) }
                secondary.action("管理片源", ::manageSources)
            }
            else -> {
                resultEmptyIcon.setImageResource(R.drawable.ic_empty_no_match)
                resultEmptyTitle.text = state.noMatchTitle
                resultEmptyHint.text = state.noMatchHint
                primary.action("修改关键词") { editQuery(selectAll = true) }
                secondary.action("管理片源", ::manageSources)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            viewModel.retryEmptyAfterSourceChange(_binding?.searchInput?.text?.toString().orEmpty())
        }
        viewModel.refreshHistory()
        viewModel.refreshHot()
    }

    override fun onPause() {
        viewModel.cancelSuggestions()
        _binding?.let {
            it.suggestProgress.isVisible = false
            it.tvSuggestHeader.text = getString(R.string.search_suggest_title)
        }
        super.onPause()
    }

    override fun onDestroyView() {
        _binding?.suggestList?.adapter = null
        _binding?.resultList?.adapter = null
        suggestAdapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun setQuerySilently(text: String) {
        val input = _binding?.searchInput ?: return
        suppressSuggest = true
        try {
            input.setText(text)
            input.setSelection(input.text?.length ?: 0)
            val hasText = text.trim().isNotEmpty()
            _binding?.btnClear?.isVisible = hasText
            _binding?.btnSubmitSearch?.isVisible = hasText
        } finally {
            suppressSuggest = false
        }
    }

    internal fun closeResults(): Boolean {
        val binding = _binding ?: return false
        if (!binding.resultPanel.isVisible && !binding.suggestPanel.isVisible) {
            // Back can arrive before editQuery's posted keyboard request.
            if (binding.searchInput.hasFocus() && !requireContext().isTelevision()) hideKeyboard()
            return false
        }
        viewModel.showDiscover()
        hideKeyboard()
        return true
    }

    internal fun editQuery(selectAll: Boolean = false) {
        val input = _binding?.searchInput ?: return
        input.requestFocus()
        if (selectAll) input.selectAll()
        if (!requireContext().isTelevision()) {
            input.post {
                val active = _binding?.searchInput ?: return@post
                if (isResumed && !isHidden && active.hasFocus()) {
                    active.context.getSystemService(InputMethodManager::class.java)
                        ?.showSoftInput(active, InputMethodManager.SHOW_IMPLICIT)
                }
            }
        }
    }

    fun searchKeyword(keyword: String) {
        val cleaned = keyword.trim()
        if (cleaned.isEmpty() || _binding == null) return
        setQuerySilently(cleaned)
        doSearch(cleaned)
    }

    private fun submitInput() {
        val query = _binding?.searchInput?.text?.toString()?.trim().orEmpty()
        if (query.isNotEmpty()) doSearch(query)
    }

    private fun doSearch(keyword: String) {
        val league = ChampionsLeagueSearch.parse(keyword)
        val sportsOnly = league != null || SportsCatalog.isSportsQuery(keyword)
        hideKeyboard()
        _binding?.resultList?.scrollToPosition(0)
        val noMatchTitle = league?.season?.let { getString(R.string.ucl_season_empty, it) }
            ?: getString(if (sportsOnly) R.string.sports_empty else R.string.search_no_matches)
        val noMatchHint = getString(if (sportsOnly) R.string.sports_empty_hint else R.string.search_empty_hint)
        viewModel.search(keyword, noMatchTitle, noMatchHint)
    }

    private fun renderHistory(binding: FragmentSearchBinding, items: List<String>) {
        binding.historyBox.removeAllViews()
        binding.historyEmpty.isVisible = items.isEmpty()
        binding.btnClearHistory.isVisible = items.isNotEmpty()
        items.forEach { keyword ->
            binding.historyBox.addView(chip(
                keyword,
                gold = false,
                onLongClick = {
                    viewModel.removeHistory(keyword)
                    requireContext().toast("已删除「$keyword」")
                    true
                }
            ) {
                setQuerySilently(keyword)
                doSearch(keyword)
            })
        }
    }

    private fun renderHotChips(binding: FragmentSearchBinding, titles: List<String>) {
        binding.hotBox.removeAllViews()
        if (titles.isEmpty()) {
            binding.tvHotHint.text = "输入片名即可搜索"
            return
        }
        binding.tvHotHint.text = "多源动态 · ${titles.size} 个"
        titles.forEachIndexed { index, keyword ->
            binding.hotBox.addView(chip(keyword, gold = index < 3) {
                setQuerySilently(keyword)
                doSearch(keyword)
            })
        }
    }

    private fun chip(
        text: String,
        gold: Boolean,
        onLongClick: (() -> Boolean)? = null,
        onClick: () -> Unit
    ): TextView {
        val context = requireContext()
        return TextView(context).apply {
            this.text = text
            textSize = 13f
            minHeight = context.dp(48)
            minWidth = context.dp(48)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(context.dp(14), context.dp(7), context.dp(14), context.dp(7))
            setTextColor(context.themeColor(if (gold) R.attr.yyAccentText else R.attr.yyTextSecondary))
            setThemeBackground(if (gold) R.attr.yyBgChipAccent else R.attr.yyBgChip)
            layoutParams = FlexboxLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { setMargins(0, 0, context.dp(8), context.dp(8)) }
            applePress(pressedScale = 0.93f)
            setOnClickListener { onClick() }
            if (onLongClick != null) setOnLongClickListener { onLongClick() }
            tvFocus()
        }
    }

    private fun hideKeyboard() {
        val input = _binding?.searchInput ?: return
        val manager = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        manager.hideSoftInputFromWindow(input.windowToken, 0)
        input.clearFocus()
    }
}
