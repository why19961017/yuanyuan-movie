package com.yuanyuan.movie.ui.search

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yuanyuan.movie.data.CatalogFacet
import com.yuanyuan.movie.data.CatalogFilter
import com.yuanyuan.movie.data.CatalogOrder
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlatformRankStore
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.SearchSuggester
import com.yuanyuan.movie.data.SearchSuggestion
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.SportsCatalog
import com.yuanyuan.movie.data.SuggestionOrigin
import com.yuanyuan.movie.ui.Posters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class SearchMode { DISCOVER, SUGGEST, RESULT }

internal data class SearchUiState(
    val mode: SearchMode = SearchMode.DISCOVER,
    val submittedKeyword: String = "",
    val history: List<String> = emptyList(),
    val hotTitles: List<String> = emptyList(),
    val suggestQuery: String = "",
    val suggestLoading: Boolean = false,
    val suggestions: List<SearchSuggestion> = emptyList(),
    val groups: List<MovieGroup> = emptyList(),
    val visibleGroups: List<MovieGroup> = emptyList(),
    val searchOrder: CatalogOrder? = null,
    val filters: CatalogFilter = CatalogFilter(),
    val completed: Int = 0,
    val sourceCount: Int = 0,
    val failedCount: Int = 0,
    val hasNextPages: Boolean = false,
    val searchingMore: Boolean = false,
    val noEnabledSources: Boolean = false,
    val noMatchTitle: String = "",
    val noMatchHint: String = ""
)

/**
 * 搜索页 ViewModel：维护搜索结果、多源分页游标、联想防抖、排序/筛选与热搜历史，
 * 经由 StateFlow 暴露状态并在配置变更或进程重建后保留关键状态。
 */
internal class SearchViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {

    private companion object {
        const val KEY_MODE = "search_mode"
        const val KEY_KEYWORD = "search_keyword"
        const val KEY_ORDER = "search_order"
        const val KEY_FILTER_PREFIX = "search_filter_"
    }

    private val sentencePunctuation = Regex("[，,。！？!?、；;]")
    private val searchMovies = ArrayList<Movie>()
    private val groups: MutableList<MovieGroup> = ArrayList()
    private val failedSources = HashSet<Source>()
    private val nextPages = LinkedHashMap<Source, Int>()

    private var searchJob: Job? = null
    private var suggestJob: Job? = null
    private var hotJob: Job? = null
    private var historySavedForQuery = false
    private var suggestQuery = ""
    private var completed = 0
    private var sourceCount = 0
    private var searchingMore = false
    private var submittedKeyword: String = savedStateHandle.get<String>(KEY_KEYWORD).orEmpty()
    private var searchOrder: CatalogOrder? = savedStateHandle.get<String>(KEY_ORDER)?.let { name ->
        CatalogOrder.entries.firstOrNull { it.name == name }
    }
    private var filters: CatalogFilter = CatalogFilter(
        CatalogFacet.entries.mapNotNull { facet ->
            savedStateHandle.get<String>(KEY_FILTER_PREFIX + facet.name)?.let { facet to it }
        }.toMap()
    )
    private var noMatchTitle = ""
    private var noMatchHint = ""

    private val initialMode: SearchMode = savedStateHandle.get<String>(KEY_MODE)?.let { name ->
        SearchMode.entries.firstOrNull { it.name == name }
    } ?: SearchMode.DISCOVER

    private val _uiState = MutableStateFlow(
        SearchUiState(
            mode = if (initialMode == SearchMode.RESULT && submittedKeyword.isNotBlank()) SearchMode.RESULT else SearchMode.DISCOVER,
            submittedKeyword = submittedKeyword,
            searchOrder = searchOrder,
            filters = filters
        )
    )
    val uiState: StateFlow<SearchUiState> = _uiState.asStateFlow()

    fun currentGroups(): List<MovieGroup> = groups

    fun refreshHistory() {
        val items = Prefs.searchHistory().reversed()
        _uiState.update { it.copy(history = items) }
    }

    fun clearHistory() {
        Prefs.clearSearchHistory()
        refreshHistory()
    }

    fun removeHistory(keyword: String) {
        Prefs.removeSearchHistory(keyword)
        refreshHistory()
    }

    fun refreshHot() {
        if (hotJob?.isActive == true) return
        hotJob = viewModelScope.launch {
            val titles = withContext(Dispatchers.IO) { hotTitles(HomeCacheStore.read()?.feed) }
            _uiState.update { it.copy(hotTitles = titles) }
        }
    }

    fun setOrder(order: CatalogOrder?) {
        searchOrder = order
        savedStateHandle[KEY_ORDER] = order?.name
        publishResultStatus()
    }

    fun setFilters(selection: CatalogFilter) {
        filters = selection
        saveFilters(selection)
        publishResultStatus()
    }

    fun cancelSuggestions() {
        suggestJob?.cancel()
        _uiState.update { it.copy(suggestLoading = false) }
    }

    fun showDiscover() {
        searchJob?.cancel()
        suggestJob?.cancel()
        suggestQuery = ""
        savedStateHandle[KEY_MODE] = SearchMode.DISCOVER.name
        _uiState.update {
            it.copy(
                mode = SearchMode.DISCOVER,
                suggestQuery = "",
                suggestLoading = false,
                searchingMore = false
            )
        }
    }

    fun requestSuggestions(query: String, directLabel: String) {
        if (query == suggestQuery && _uiState.value.mode == SearchMode.SUGGEST && suggestJob?.isActive == true) return
        suggestQuery = query
        suggestJob?.cancel()
        if (_uiState.value.mode == SearchMode.RESULT) {
            searchJob?.cancel()
        }
        savedStateHandle[KEY_MODE] = SearchMode.SUGGEST.name
        _uiState.update {
            it.copy(
                mode = SearchMode.SUGGEST,
                suggestQuery = query,
                suggestLoading = false
            )
        }

        suggestJob = viewModelScope.launch {
            val directFallback = listOf(SearchSuggestion(query, SuggestionOrigin.DIRECT, directLabel))
            val local = withContext(Dispatchers.IO) { SearchSuggester.localSuggestions(query) }
            coroutineContext.ensureActive()
            if (suggestQuery != query || _uiState.value.mode != SearchMode.SUGGEST) return@launch
            _uiState.update {
                it.copy(suggestQuery = query, suggestions = local.ifEmpty { directFallback })
            }

            if (Prefs.enabledSources().isEmpty()) return@launch
            try {
                _uiState.update { it.copy(suggestLoading = true) }
                delay(280L)
                val remote = withContext(Dispatchers.IO) { SearchSuggester.remoteSuggestions(query) }
                coroutineContext.ensureActive()
                if (suggestQuery != query || _uiState.value.mode != SearchMode.SUGGEST) return@launch
                val merged = SearchSuggester.merge(query, local, remote)
                _uiState.update {
                    it.copy(suggestQuery = query, suggestions = merged.ifEmpty { directFallback })
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 保留已展示的本地联想或直接搜索入口
            } finally {
                if (suggestQuery == query) {
                    _uiState.update { it.copy(suggestLoading = false) }
                }
            }
        }
    }

    private var queriedSources = emptySet<Triple<String, String, Boolean>>()

    private fun enabledSearchSources() = Prefs.enabledSources() + Prefs.enabledSportsSources()

    // A renamed or reordered source is not a reason to send the same query again.
    private fun List<Source>.searchSignature() = mapTo(HashSet()) { Triple(it.key, it.api.trim(), it.sports) }

    fun retryEmptyAfterSourceChange(input: String) {
        val state = uiState.value
        if (state.mode != SearchMode.RESULT || state.submittedKeyword.isBlank() ||
            state.submittedKeyword != input.trim() || state.groups.isNotEmpty() ||
            state.searchingMore || state.completed < state.sourceCount
        ) return
        if (queriedSources != enabledSearchSources().searchSignature()) {
            search(state.submittedKeyword, state.noMatchTitle, state.noMatchHint)
        }
    }

    fun search(
        keyword: String,
        noMatchTitleText: String,
        noMatchHintText: String
    ) {
        val league = ChampionsLeagueSearch.parse(keyword)
        val sportsOnly = league != null || SportsCatalog.isSportsQuery(keyword)
        historySavedForQuery = false
        suggestJob?.cancel()
        suggestQuery = ""
        searchJob?.cancel()
        hotJob?.cancel()
        searchMovies.clear()
        groups.clear()
        completed = 0
        failedSources.clear()
        nextPages.clear()
        searchingMore = false
        submittedKeyword = keyword
        noMatchTitle = noMatchTitleText
        noMatchHint = noMatchHintText
        savedStateHandle[KEY_MODE] = SearchMode.RESULT.name
        savedStateHandle[KEY_KEYWORD] = keyword

        val sources = enabledSearchSources()
        queriedSources = sources.searchSignature()
        sourceCount = sources.size
        if (sources.isEmpty()) {
            _uiState.update {
                it.copy(
                    mode = SearchMode.RESULT,
                    submittedKeyword = keyword,
                    suggestQuery = "",
                    suggestLoading = false,
                    groups = emptyList(),
                    visibleGroups = emptyList(),
                    completed = 0,
                    sourceCount = 0,
                    failedCount = 0,
                    hasNextPages = false,
                    searchingMore = false,
                    noEnabledSources = true,
                    noMatchTitle = noMatchTitle,
                    noMatchHint = noMatchHint
                )
            }
            return
        }

        _uiState.update {
            it.copy(
                mode = SearchMode.RESULT,
                submittedKeyword = keyword,
                suggestQuery = "",
                suggestLoading = false,
                groups = emptyList(),
                visibleGroups = emptyList(),
                completed = 0,
                sourceCount = sourceCount,
                failedCount = 0,
                hasNextPages = false,
                searchingMore = false,
                noEnabledSources = false,
                noMatchTitle = noMatchTitle,
                noMatchHint = noMatchHint
            )
        }

        searchJob = viewModelScope.launch {
            val gate = Semaphore(5)
            sources.forEach { source ->
                launch {
                    val batch = try {
                        withContext(Dispatchers.IO) {
                            if (source.sports) {
                                val matches = SportsCatalog.entries(source).filter { movie ->
                                    league?.accepts(movie.name) ?: SportsCatalog.matches(movie, keyword)
                                }.take(100)
                                CmsApi.SearchBatch(matches, true)
                            } else {
                                gate.withPermit { searchCms(source, keyword, league, sportsOnly) }
                            }
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        CmsApi.SearchBatch(emptyList(), false)
                    }
                    coroutineContext.ensureActive()
                    merge(batch.items)
                    if (!batch.responded) failedSources.add(source)
                    if (!sportsOnly && !source.sports) rememberPage(source, 1, batch)
                    completed++
                    publishResultStatus()
                    if (!sportsOnly && completed == sources.size) {
                        refineCoverMatches()
                    }
                }
            }
        }
    }

    fun loadMore() {
        if (searchingMore || completed < sourceCount) return
        nextPages.keys.retainAll(Prefs.enabledSources().toSet())
        val pages = nextPages.toMap()
        if (pages.isEmpty()) {
            publishResultStatus()
            return
        }
        val keyword = submittedKeyword
        searchJob?.cancel()
        searchingMore = true
        publishResultStatus()
        searchJob = viewModelScope.launch {
            val gate = Semaphore(5)
            pages.map { (source, page) ->
                async {
                    val batch = gate.withPermit {
                        withContext(Dispatchers.IO) { searchSource(source, keyword, startPage = page) }
                    }
                    coroutineContext.ensureActive()
                    rememberPage(source, page, batch)
                    if (batch.responded) failedSources.remove(source) else failedSources.add(source)
                    merge(batch.items)
                    publishResultStatus()
                }
            }.awaitAll()
            searchingMore = false
            publishResultStatus()
            refineCoverMatches()
        }
    }

    private fun rememberPage(source: Source, page: Int, batch: CmsApi.SearchBatch) {
        val next = if (batch.responded) batch.nextPage else page
        if (next == null) nextPages.remove(source) else nextPages[source] = next
    }

    private suspend fun refineCoverMatches() {
        val fingerprints = Posters.identifyDuplicateCovers(groups.toList())
        kotlin.coroutines.coroutineContext.ensureActive()
        if (fingerprints.isEmpty()) return
        searchMovies.replaceAll { movie ->
            fingerprints[movie.pic]?.let { movie.copy(coverFingerprint = it) } ?: movie
        }
        publishGroups()
        publishResultStatus()
    }

    private suspend fun searchCms(
        source: Source, keyword: String, league: ChampionsLeagueSearch?, sportsOnly: Boolean
    ): CmsApi.SearchBatch {
        if (!sportsOnly) return searchSource(source, keyword)
        val terms = league?.keywords ?: listOf(keyword)
        val matches = coroutineScope {
            terms.map { term ->
                async { searchSource(source, term, pages = 3, timeoutMillis = 1_800, sports = true) }
            }.awaitAll()
        }
        val candidates = matches.flatMap { it.items }.distinctBy { it.vodId.ifBlank { it.matchName } }.filter { movie ->
            league?.accepts(movie.name) ?: (SportsCatalog.isSportsQuery(movie.type) || SportsCatalog.isSportsQuery(movie.name))
        }
        return CmsApi.SearchBatch(CmsApi.directSportsResults(source, candidates), matches.any { it.responded })
    }

    private suspend fun searchSource(
        source: Source, keyword: String, pages: Int = 1, timeoutMillis: Long = 6_000,
        sports: Boolean = false, startPage: Int = 1
    ): CmsApi.SearchBatch = try {
        withTimeoutOrNull(7_000) {
            CmsApi.searchSourceBatch(
                source, keyword, pages = pages, timeoutMillis = timeoutMillis, attempts = 1,
                includeDirectLines = sports, startPage = startPage
            )
        } ?: CmsApi.SearchBatch(emptyList(), false)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        CmsApi.SearchBatch(emptyList(), false)
    }

    private fun merge(list: List<Movie>) {
        if (list.isEmpty()) return
        val known = searchMovies.mapTo(HashSet()) { it.copy(coverFingerprint = null) }
        searchMovies.addAll(list.filter { known.add(it.copy(coverFingerprint = null)) })
        publishGroups()
    }

    private fun publishGroups() {
        val grouped = CmsApi.groupMovies(searchMovies, preferHighResSource = true)
        val normQuery = PlatformRankStore.normalizeTitle(submittedKeyword)
        val ranked = if (normQuery.length >= 2) {
            grouped.sortedWith(
                compareByDescending<MovieGroup> { titleRelevance(it, normQuery) }
                    .thenBy { CmsApi.isCommentaryOrClip(it) }
                    .thenByDescending { it.sourceCount }
            )
        } else {
            grouped
        }
        groups.clear()
        groups.addAll(ranked)
        // 只有真正搜到结果才写入搜索历史，避免无结果的误输入词污染历史记录。
        if (!historySavedForQuery && groups.isNotEmpty() && submittedKeyword.isNotBlank()) {
            historySavedForQuery = true
            Prefs.addSearchHistory(submittedKeyword)
            refreshHistory()
        }
        // 保留的筛选若与新结果不匹配则丢弃，避免"筛选 1 项"却 0 条结果的误导。
        filters = filters.prunedTo(groups)
        saveFilters(filters)
    }

    private fun titleRelevance(group: MovieGroup, normQuery: String): Int {
        val normTitle = PlatformRankStore.normalizeTitle(group.name)
        if (normTitle.isBlank()) return 0
        return when {
            normTitle == normQuery -> 4
            normTitle.startsWith(normQuery) -> 3
            normTitle.contains(normQuery) || (normTitle.length >= 2 && normQuery.contains(normTitle)) -> 2
            normQuery.length >= 3 && normTitle.contains(normQuery.take(2)) -> 1
            else -> 0
        }
    }

    private fun publishResultStatus() {
        val filtered = filters.apply(groups)
        val visible = searchOrder?.sort(filtered) ?: filtered.toList()
        _uiState.update {
            it.copy(
                groups = groups.toList(),
                visibleGroups = visible,
                searchOrder = searchOrder,
                filters = filters,
                completed = completed,
                sourceCount = sourceCount,
                failedCount = failedSources.size,
                // Failed sources retain a retry cursor, not a real next page.
                hasNextPages = nextPages.isNotEmpty() &&
                    (groups.isNotEmpty() || nextPages.keys.any { source -> source !in failedSources }),
                searchingMore = searchingMore,
                noEnabledSources = false
            )
        }
    }

    private fun hotTitles(feed: HomeFeed?): List<String> {
        val items = feed?.items.orEmpty()
        if (items.isEmpty()) return emptyList()
        return items.asSequence()
            .filter {
                val title = it.name.trim()
                title.isNotBlank() &&
                    title.length <= 11 &&
                    !sentencePunctuation.containsMatchIn(title) &&
                    !CmsApi.isAdult(title, it.movie.type) &&
                    !CmsApi.isCommentaryOrClip(it)
            }
            .sortedWith(
                compareByDescending<MovieGroup> { it.sourceCount }
                    .thenByDescending { it.latestTime }
            )
            .map { it.name.trim() }
            .distinctBy { it.lowercase() }
            .take(8)
            .toList()
    }

    private fun saveFilters(selection: CatalogFilter) {
        CatalogFacet.entries.forEach { facet ->
            val value = selection.selections[facet]
            if (value == null) savedStateHandle.remove<String>(KEY_FILTER_PREFIX + facet.name)
            else savedStateHandle[KEY_FILTER_PREFIX + facet.name] = value
        }
    }
}
