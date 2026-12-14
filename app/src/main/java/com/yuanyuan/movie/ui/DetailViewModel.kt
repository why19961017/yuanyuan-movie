package com.yuanyuan.movie.ui

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.HistoryEntry
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.SourceCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class DetailUiState(
    val group: MovieGroup = MovieGroup(),
    val currentMovie: Movie = Movie(),
    val detail: MovieDetail? = null,
    val lineIndex: Int = 0,
    val episodeIndex: Int = 0,
    val episodeDescending: Boolean = false,
    val episodeChunk: Int? = null,
    val expanded: Boolean = false,
    val entryPosterUrl: String = "",
    val history: HistoryEntry? = null,
    val isFavorite: Boolean = false,
    val loadingDetail: Boolean = false,
    val detailFailed: Boolean = false,
    val loadingStatusText: String = "正在加载选集…",
    val enrichingSources: Boolean = false,
    val enrichFailed: Boolean = false,
    val similarGroups: List<MovieGroup> = emptyList(),
    val resumeRequested: Boolean = false,
    val autoResumeReadyTick: Long = 0L,
    val resumeNotFoundTick: Long = 0L
)

/**
 * 影片详情页 ViewModel：集中管理详情加载、多源补全、线路/剧集选中态与推荐片单，
 * 经由 StateFlow 驱动界面渲染，支持旋转与进程重建后恢复。
 */
internal class DetailViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {

    private companion object {
        const val KEY_LINE = "detail_line"
        const val KEY_EPISODE = "detail_episode"
        const val KEY_DESC = "detail_desc"
        const val KEY_CHUNK = "detail_chunk"
        const val KEY_EXPANDED = "detail_expanded"
        const val KEY_RESUME = "detail_resume"
    }

    private val _uiState = MutableStateFlow(
        DetailUiState(
            lineIndex = savedStateHandle.get<Int>(KEY_LINE) ?: 0,
            episodeIndex = savedStateHandle.get<Int>(KEY_EPISODE) ?: 0,
            episodeDescending = savedStateHandle.get<Boolean>(KEY_DESC) ?: false,
            episodeChunk = savedStateHandle.get<Int>(KEY_CHUNK),
            expanded = savedStateHandle.get<Boolean>(KEY_EXPANDED) ?: false,
            resumeRequested = savedStateHandle.get<Boolean>(KEY_RESUME) ?: false
        )
    )
    val uiState: StateFlow<DetailUiState> = _uiState.asStateFlow()

    private var initialized = false
    private var similarLoaded = false
    private var detailJob: Job? = null
    private var enrichJob: Job? = null

    fun isLoadingDetail(): Boolean = detailJob?.isActive == true
    fun isEnriching(): Boolean = enrichJob?.isActive == true

    fun initialize(parsedGroup: MovieGroup, resumeFromIntent: Boolean) {
        if (initialized) {
            refreshFavorite()
            return
        }
        initialized = true
        val entryPoster = parsedGroup.movie.pic.trim()
        val workedKey = PlayerActivity.lastWorkedSource(parsedGroup)
        val initialMovie = workedKey?.let { key -> parsedGroup.sources.firstOrNull { it.sourceKey == key } }
            ?: parsedGroup.primarySource
        val resolvedPoster = entryPoster.ifBlank { initialMovie.pic.trim() }
        val resume = savedStateHandle.get<Boolean>(KEY_RESUME) ?: resumeFromIntent
        savedStateHandle[KEY_RESUME] = resume

        _uiState.update {
            it.copy(
                group = parsedGroup,
                currentMovie = initialMovie,
                entryPosterUrl = resolvedPoster,
                isFavorite = Db.isFavorite(initialMovie),
                resumeRequested = resume
            )
        }
        loadDetail()
        enrichSources()
    }

    fun refreshFavorite() {
        val current = _uiState.value.currentMovie
        _uiState.update { it.copy(isFavorite = Db.isFavorite(current)) }
    }

    fun toggleFavorite(): Boolean {
        val current = _uiState.value.currentMovie
        val added = if (Db.isFavorite(current)) {
            Db.removeFavorite(current)
            false
        } else {
            Db.saveFavorite(current)
            true
        }
        _uiState.update { it.copy(isFavorite = added) }
        return added
    }

    fun toggleExpand() {
        val next = !_uiState.value.expanded
        savedStateHandle[KEY_EXPANDED] = next
        _uiState.update { it.copy(expanded = next) }
    }

    fun toggleEpisodeOrder() {
        val next = !_uiState.value.episodeDescending
        savedStateHandle[KEY_DESC] = next
        savedStateHandle.remove<Int>(KEY_CHUNK)
        _uiState.update { it.copy(episodeDescending = next, episodeChunk = null) }
    }

    fun selectEpisodeChunk(chunk: Int) {
        savedStateHandle[KEY_CHUNK] = chunk
        _uiState.update { it.copy(episodeChunk = chunk) }
    }

    fun selectLine(index: Int) {
        val state = _uiState.value
        val d = state.detail ?: return
        if (index == state.lineIndex || index !in d.lines.indices) return
        val previous = d.lines.getOrNull(state.lineIndex)?.episodes?.getOrNull(state.episodeIndex)
        val nextEpisode = PlaybackFallback.episodeIndex(d.lines[index].episodes, previous?.name.orEmpty(), state.episodeIndex) ?: 0
        savedStateHandle[KEY_LINE] = index
        savedStateHandle[KEY_EPISODE] = nextEpisode
        savedStateHandle.remove<Int>(KEY_CHUNK)
        _uiState.update {
            it.copy(lineIndex = index, episodeIndex = nextEpisode, episodeChunk = null)
        }
    }

    fun selectEpisodeIndex(index: Int) {
        savedStateHandle[KEY_EPISODE] = index
        _uiState.update { it.copy(episodeIndex = index) }
    }

    fun switchSource(picked: Movie): Boolean {
        val state = _uiState.value
        if (state.group.sources.none { it.sameRecord(picked) }) return false
        if (picked.sourceApi == state.currentMovie.sourceApi && picked.vodId == state.currentMovie.vodId) return true
        savedStateHandle[KEY_LINE] = 0
        savedStateHandle[KEY_EPISODE] = 0
        savedStateHandle.remove<Int>(KEY_CHUNK)
        _uiState.update {
            it.copy(
                currentMovie = picked,
                lineIndex = 0,
                episodeIndex = 0,
                episodeChunk = null,
                isFavorite = Db.isFavorite(picked)
            )
        }
        loadDetail()
        return true
    }

    fun resetToPrimarySource() {
        val primary = _uiState.value.group.primarySource
        _uiState.update { it.copy(currentMovie = primary, isFavorite = Db.isFavorite(primary)) }
        loadDetail()
    }

    fun consumeResumeRequest() {
        savedStateHandle[KEY_RESUME] = false
        _uiState.update { it.copy(resumeRequested = false) }
    }

    fun onReturnFromPlayer() {
        val state = _uiState.value
        val ready = state.detail ?: return
        viewModelScope.launch {
            val workedKey = PlayerActivity.lastWorkedSource(state.group)
            val workedSource = workedKey?.takeIf { it != state.currentMovie.sourceKey }
                ?.let { key -> state.group.sources.firstOrNull { it.sourceKey == key } }
            if (workedSource != null) {
                savedStateHandle.remove<Int>(KEY_CHUNK)
                _uiState.update {
                    it.copy(
                        currentMovie = workedSource,
                        episodeChunk = null,
                        isFavorite = Db.isFavorite(workedSource)
                    )
                }
                loadDetail()
                return@launch
            }
            val latest = Db.latestHistoryOfGroup(state.group) ?: Db.latestHistoryOf(ready.movie)
            if (_uiState.value.detail !== ready || latest == _uiState.value.history) return@launch
            val restored = computeRestoredEpisode(ready, latest, _uiState.value.lineIndex, _uiState.value.episodeIndex)
            savedStateHandle[KEY_LINE] = restored.lineIndex
            savedStateHandle[KEY_EPISODE] = restored.episodeIndex
            if (restored.matched) savedStateHandle.remove<Int>(KEY_CHUNK)
            _uiState.update {
                it.copy(
                    history = latest,
                    lineIndex = restored.lineIndex,
                    episodeIndex = restored.episodeIndex,
                    episodeChunk = if (restored.matched) null else it.episodeChunk
                )
            }
        }
    }

    fun enrichSources(retry: Boolean = false) {
        val enabledCount = Prefs.enabledSources().size
        val currentGroup = _uiState.value.group
        if (enabledCount <= 1 || currentGroup.sources.size >= enabledCount) return
        _uiState.update { it.copy(enrichingSources = true, enrichFailed = false) }
        enrichJob = viewModelScope.launch {
            try {
                val local = withContext(Dispatchers.IO) { SourceCache.get(_uiState.value.group) }
                if (local != null && local != _uiState.value.group) {
                    applyEnrichedGroup(local)
                }
                val enriched = withContext(Dispatchers.IO) { CmsApi.enrichGroup(_uiState.value.group, retry) }
                if (enriched != _uiState.value.group) {
                    applyEnrichedGroup(enriched)
                }
                _uiState.update { it.copy(enrichingSources = false, enrichFailed = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(enrichingSources = false, enrichFailed = true) }
            }
        }
    }

    private fun applyEnrichedGroup(updated: MovieGroup) {
        _uiState.update { state ->
            val baseline = state.entryPosterUrl.ifBlank { state.currentMovie.pic }
            val best = CmsApi.pickBestPoster(updated.sources, baseline)
            val upgradePoster = best.isNotBlank() && CmsApi.posterPriority(best) > CmsApi.posterPriority(baseline)
            state.copy(
                group = updated,
                entryPosterUrl = if (upgradePoster) best else state.entryPosterUrl,
                currentMovie = if (upgradePoster) state.currentMovie.copy(pic = best) else state.currentMovie
            )
        }
    }

    fun loadDetail() {
        detailJob?.cancel()
        val requested = _uiState.value.currentMovie
        savedStateHandle.remove<Int>(KEY_CHUNK)
        _uiState.update {
            it.copy(
                detail = null,
                episodeChunk = null,
                loadingDetail = true,
                detailFailed = false,
                loadingStatusText = "正在加载选集…"
            )
        }
        detailJob = viewModelScope.launch {
            val tried = mutableListOf(requested)
            var result = readPlayableDetail(requested)
            if (result == null) {
                _uiState.update { it.copy(loadingStatusText = "正在从其他片源加载选集…") }
                result = loadAlternateDetail(tried)
                if (result == null && requested.directLines.isNullOrEmpty()) {
                    enrichJob?.join()
                    result = loadAlternateDetail(tried)
                    if (result == null && _uiState.value.group.sources.size < Prefs.enabledSources().size) {
                        enrichSources(retry = true)
                        enrichJob?.join()
                        result = loadAlternateDetail(tried)
                    }
                }
            }
            if (!isActive) return@launch
            if (result == null) {
                _uiState.update {
                    it.copy(
                        loadingDetail = false,
                        detailFailed = true,
                        loadingStatusText = "已尝试同片片源，暂未找到可用选集"
                    )
                }
                return@launch
            }
            val currentState = _uiState.value
            val latest = Db.latestHistoryOfGroup(currentState.group) ?: Db.latestHistoryOf(result.movie)
            val mergedMovie = if (currentState.entryPosterUrl.isNotBlank() &&
                CmsApi.posterPriority(currentState.entryPosterUrl) >= CmsApi.posterPriority(result.movie.pic)
            ) {
                result.movie.copy(pic = currentState.entryPosterUrl)
            } else {
                result.movie
            }
            val preferredLine = preferredLineIndex(result)
            val restored = computeRestoredEpisode(result, latest, preferredLine, 0)
            val wantsResume = currentState.resumeRequested
            savedStateHandle[KEY_LINE] = restored.lineIndex
            savedStateHandle[KEY_EPISODE] = restored.episodeIndex
            if (wantsResume && !restored.matched) {
                savedStateHandle[KEY_RESUME] = false
            }
            _uiState.update { prev ->
                prev.copy(
                    detail = result,
                    currentMovie = mergedMovie,
                    isFavorite = Db.isFavorite(mergedMovie),
                    history = latest,
                    lineIndex = restored.lineIndex,
                    episodeIndex = restored.episodeIndex,
                    episodeChunk = null,
                    loadingDetail = false,
                    detailFailed = false,
                    resumeRequested = if (wantsResume && !restored.matched) false else prev.resumeRequested,
                    autoResumeReadyTick = if (wantsResume && restored.matched) prev.autoResumeReadyTick + 1 else prev.autoResumeReadyTick,
                    resumeNotFoundTick = if (wantsResume && !restored.matched) prev.resumeNotFoundTick + 1 else prev.resumeNotFoundTick
                )
            }
            if (!(wantsResume && restored.matched)) {
                loadSimilar(result)
            }
        }
    }

    private suspend fun readPlayableDetail(movie: Movie): MovieDetail? = try {
        val loaded = withTimeoutOrNull(8_000L) { withContext(Dispatchers.IO) { CmsApi.detail(movie) } }
        loaded?.takeIf { _uiState.value.group.acceptsDetail(it.movie) && it.lines.any { line -> line.episodes.isNotEmpty() } }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun loadAlternateDetail(tried: MutableList<Movie>): MovieDetail? = coroutineScope {
        val candidates = _uiState.value.group.sources.filterNot { movie -> tried.any(movie::sameRecord) }
        if (candidates.isEmpty()) return@coroutineScope null
        tried.addAll(candidates)
        val replies = Channel<MovieDetail?>(candidates.size)
        val limit = Semaphore(4)
        val jobs = candidates.map { candidate ->
            launch { replies.send(limit.withPermit { readPlayableDetail(candidate) }) }
        }
        try {
            repeat(candidates.size) { replies.receive()?.let { return@coroutineScope it } }
            null
        } finally {
            jobs.forEach { it.cancel() }
            replies.cancel()
        }
    }

    private fun preferredLineIndex(d: MovieDetail): Int {
        val hit = d.lines.indexOfFirst { line -> line.episodes.any { CmsApi.isPlayableUrl(it.url) } }
        return if (hit >= 0) hit else 0
    }

    private data class RestoredTarget(val lineIndex: Int, val episodeIndex: Int, val matched: Boolean)

    private fun computeRestoredEpisode(
        d: MovieDetail,
        entry: HistoryEntry?,
        defaultLine: Int,
        defaultEpisode: Int
    ): RestoredTarget {
        if (entry == null) return RestoredTarget(defaultLine, defaultEpisode, false)
        val savedLine = d.lines.indexOfFirst { entry.lineName.isNotBlank() && it.name == entry.lineName }
        val candidates = if (entry.episodeName.isBlank()) listOf(defaultLine)
        else (listOf(savedLine, defaultLine) + d.lines.indices).distinct()
        for (index in candidates) {
            val line = d.lines.getOrNull(index) ?: continue
            val found = entry.episodeIn(line) ?: continue
            return RestoredTarget(index, found, true)
        }
        return RestoredTarget(defaultLine, defaultEpisode, false)
    }

    private fun loadSimilar(d: MovieDetail) {
        if (similarLoaded) return
        similarLoaded = true
        val current = _uiState.value.currentMovie
        viewModelScope.launch {
            val bucket = CmsApi.bucketOf(d.movie.type)
            val source = Source(current.sourceKey, current.sourceName, current.sourceApi)
            val all = withContext(Dispatchers.IO) { CmsApi.latest(source, 1) }
            val targetType = d.movie.type.trim()
            val targetArea = d.movie.area.trim()
            val filtered = all
                .filterNot { CmsApi.isAdult(it.name, it.type) || it.name.contains("电影解说") }
                .filter { it.name != d.movie.name && CmsApi.bucketOf(it.type) == bucket && it.pic.isNotBlank() }
                .distinctBy { it.matchName }
                .sortedWith(
                    compareByDescending<Movie> { targetType.isNotBlank() && it.type.trim() == targetType }
                        .thenByDescending {
                            targetArea.isNotBlank() && it.area.trim().let { a ->
                                a.isNotBlank() && (a.contains(targetArea) || targetArea.contains(a))
                            }
                        }
                )
                .take(12)
            if (filtered.isEmpty()) return@launch
            val groups = filtered.map { MovieGroup(it, listOf(it)) }
            _uiState.update { it.copy(similarGroups = groups) }
        }
    }
}
