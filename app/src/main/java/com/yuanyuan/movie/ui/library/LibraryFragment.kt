package com.yuanyuan.movie.ui.library

import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.HistoryEntry
import com.yuanyuan.movie.data.HomeCacheStore
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OfflineLibrary
import com.yuanyuan.movie.data.OfflinePreparations
import com.yuanyuan.movie.data.PlatformRankStore
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.databinding.FragmentLibraryBinding
import com.yuanyuan.movie.ui.HistoryAdapter
import com.yuanyuan.movie.ui.Nav
import com.yuanyuan.movie.ui.PosterAdapter
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.appleReveal
import com.yuanyuan.movie.ui.applyGlassWindow
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.toast
import com.yuanyuan.movie.ui.tvFocus
import com.yuanyuan.movie.widget.GridSpacing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

@OptIn(UnstableApi::class)
class LibraryFragment : Fragment(R.layout.fragment_library) {
    internal enum class Section(val label: String) { DOWNLOADS("下载"), FAVORITES("收藏"), HISTORY("历史") }

    companion object {
        internal fun downloadsOnly() = LibraryFragment().apply {
            arguments = Bundle().apply { putBoolean("downloads_only", true) }
        }
    }

    private val downloadsOnly get() = arguments?.getBoolean("downloads_only") == true
    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = checkNotNull(_binding)

    private val favorites = ArrayList<MovieGroup>()
    private val history = ArrayList<HistoryEntry>()
    private var reloadJob: Job? = null
    private var downloadJob: Job? = null
    private var pendingSection: Section? = null
    private var section = Section.DOWNLOADS
    private var openedWork: String? = null
    private var downloadSnapshot = emptyList<Download>()
    private var downloadWorks = emptyList<OfflineLibrary.Work>()
    private var selectingDownloads = false
    private var downloadRecoveryRequested = false
    private var selectableDownloads = emptySet<String>()
    private val selectedDownloads = LinkedHashSet<String>()
    private var posterByTitle = emptyMap<String, String>()
    private val lastBytesById = HashMap<String, Long>()
    private val lastTickById = HashMap<String, Long>()
    private val speedBpsById = HashMap<String, Long>()
    private val downloadAdapter by lazy { DownloadAdapter(::selectDownload, ::deleteDownloadRow) }

    private val favoriteAdapter by lazy {
        PosterAdapter(
            favorites,
            grid = true,
            onLongClick = {
                confirmRemoveFavorite(it)
                true
            }
        ) {
            Nav.openDetail(requireContext(), it)
        }
    }
    private val historyAdapter by lazy {
        HistoryAdapter(
            history,
            onClick = {
                Nav.openDetail(requireContext(), MovieGroup(it.movie, listOf(it.movie)))
            },
            onDelete = { confirmDeleteHistory(it) },
            onContinue = { Nav.openDetail(requireContext(), MovieGroup(it.movie, listOf(it.movie)), resumePlayback = true) }
        )
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val b = FragmentLibraryBinding.bind(view).also { _binding = it }
        b.btnDownloadsBack.applePress()
        b.btnDownloadsBack.tvFocus()
        b.btnDownloadsBack.setOnClickListener {
            if (!closeDownloadWork() && downloadsOnly) activity?.finish()
        }
        b.btnClearHistory.applePress(pressedScale = 0.92f)
        b.btnClearHistory.setOnClickListener { confirmClearHistory() }
        listOf(
            b.btnDownloadSelect,
            b.btnDownloadSelectAll,
            b.btnDownloadDeleteSelected,
            b.btnDownloadSelectionCancel
        ).forEach {
            it.applePress(pressedScale = 0.95f)
            it.tvFocus()
        }
        b.btnDownloadSelect.setOnClickListener {
            selectingDownloads = true
            renderDownloads()
            b.btnDownloadSelectAll.requestFocus()
        }
        b.btnDownloadSelectAll.setOnClickListener {
            if (selectedDownloads.size == selectableDownloads.size) selectedDownloads.clear()
            else selectedDownloads.addAll(selectableDownloads)
            renderDownloads()
        }
        b.btnDownloadDeleteSelected.setOnClickListener { confirmDeleteRows(selectedDownloads) }
        b.btnDownloadSelectionCancel.setOnClickListener { closeDownloadWork() }

        Section.entries.forEach { b.tabs.addTab(b.tabs.newTab().setText(it.label)) }
        b.tabs.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = switchMode(Section.entries[tab.position])
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        val restored = savedInstanceState?.getInt("library_section")?.let(Section.entries::getOrNull)
        openedWork = savedInstanceState?.getString("download_work") ?: openedWork
        val target = if (downloadsOnly) Section.DOWNLOADS else pendingSection ?: restored ?: section
        pendingSection = null
        if (target.ordinal == b.tabs.selectedTabPosition) switchMode(target)
        else b.tabs.getTabAt(target.ordinal)?.select()
    }

    internal fun openSection(target: Section) {
        val b = _binding
        if (b == null) pendingSection = target
        else {
            if (target == Section.DOWNLOADS) closeDownloadWork()
            b.tabs.getTabAt(target.ordinal)?.select()
        }
    }

    internal fun closeDownloadWork(): Boolean {
        val b = _binding ?: return false
        if (section != Section.DOWNLOADS) return false
        if (selectingDownloads) {
            clearDownloadSelection()
            renderDownloads()
            b.btnDownloadSelect.requestFocus()
            return true
        }
        if (openedWork == null) return false
        openedWork = null
        renderDownloads()
        b.list.scrollToPosition(0)
        return true
    }

    private fun clearDownloadSelection() {
        selectingDownloads = false
        selectedDownloads.clear()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("library_section", section.ordinal)
        outState.putString("download_work", openedWork)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    private fun reload() {
        reloadJob?.cancel()
        if (section == Section.DOWNLOADS) return
        reloadJob = viewLifecycleOwner.lifecycleScope.launch {
            val (savedFavorites, savedHistory) = withContext(Dispatchers.IO) {
                Db.favorites().map { MovieGroup(it, listOf(it)) } to Db.history()
            }
            favorites.clear()
            favorites.addAll(savedFavorites)
            history.clear()
            history.addAll(savedHistory)
            val b = _binding ?: return@launch
            if (section == Section.FAVORITES) {
                favoriteAdapter.submit(favorites.toList())
                b.tvCounter.text = "${favorites.size} 部"
                b.emptyState.isVisible = favorites.isEmpty()
                b.emptyText.text = getString(R.string.empty_favorite)
            } else if (section == Section.HISTORY) {
                historyAdapter.submit(history.toList())
                b.tvCounter.text = "${history.size} 条"
                b.emptyState.isVisible = history.isEmpty()
                b.emptyText.text = getString(R.string.empty_history)
            }
            b.btnClearHistory.isVisible = section == Section.HISTORY && history.isNotEmpty()
        }
    }

    override fun onDestroyView() {
        reloadJob?.cancel()
        downloadJob?.cancel()
        _binding?.list?.adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun switchMode(target: Section) {
        val b = _binding ?: return
        clearDownloadSelection()
        section = target
        if (target != Section.DOWNLOADS) {
            openedWork = null
            b.tvLibraryHeading.text = when (target) {
                Section.FAVORITES -> "我的收藏"
                Section.HISTORY -> "观看历史"
                Section.DOWNLOADS -> getString(R.string.nav_library)
            }
            b.tabs.isVisible = !downloadsOnly
            b.btnDownloadsBack.isVisible = false
            b.btnDownloadSelect.isVisible = false
            b.downloadSelectionBar.isVisible = false
        }
        b.emptyIcon.setImageResource(
            if (target == Section.DOWNLOADS) R.drawable.ic_download else R.drawable.ic_bookmark
        )
        downloadJob?.cancel()
        while (b.list.itemDecorationCount > 0) b.list.removeItemDecorationAt(0)
        b.btnClearHistory.isVisible = target == Section.HISTORY && history.isNotEmpty()
        b.tvCounter.text = ""
        b.emptyState.isVisible = false
        if (target == Section.FAVORITES) {
            b.list.useGrid()
            b.list.adapter = favoriteAdapter
            b.list.addItemDecoration(GridSpacing(dp(12)))
            b.emptyText.text = getString(R.string.empty_favorite)
        } else {
            b.list.useGrid(compactColumns = 1, columnWidthDp = 340)
            b.list.adapter = if (target == Section.DOWNLOADS) downloadAdapter else historyAdapter
            b.list.addItemDecoration(GridSpacing(dp(12), rowSpacing = 0))
            b.emptyText.text = getString(if (target == Section.DOWNLOADS) R.string.empty_downloads else R.string.empty_history)
            if (target == Section.DOWNLOADS) {
                renderDownloads()
                observeDownloads()
            }
        }
        b.list.appleReveal(dyDp = 6)
        reload()
    }

    private fun observeDownloads() {
        downloadJob = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val manager = OfflineDownloads.manager(requireContext())
                if (!downloadRecoveryRequested) {
                    downloadRecoveryRequested = true
                    OfflineDownloads.recover(requireContext(), force = true)
                }
                val index = manager.downloadIndex
                posterByTitle = withContext(Dispatchers.IO) { loadPosterLookup() }
                while (isActive) {
                    val active = manager.currentDownloads.associateBy { it.request.id }
                    val stored = withContext(Dispatchers.IO) {
                        runCatching {
                            index.getDownloads().use { cursor ->
                                buildList { while (cursor.moveToNext()) add(cursor.download) }
                            }
                        }.getOrNull()
                    }
                    val records = stored ?: downloadSnapshot
                    downloadSnapshot = (records.associateBy { it.request.id } + active).values.toList()
                    updateDownloadSpeeds(downloadSnapshot)
                    renderDownloads()
                    delay(700L)
                }
            }
        }
    }

    private fun renderDownloads() {
        val known = downloadSnapshot.mapTo(HashSet()) { it.request.id }
        if (selectingDownloads) {
            // 比较画质完成后，同一个任务会从准备项变成正式下载项。
            for (id in selectedDownloads.toList()) {
                val requestId = findDownload(id)?.preparation?.queuedRequest ?: continue
                if (requestId in known) {
                    selectedDownloads.remove(id)
                    selectedDownloads.add(requestId)
                }
            }
        }
        downloadWorks = OfflineLibrary.works(
            downloadSnapshot,
            OfflinePreparations.visible(requireContext(), known),
            OfflineDownloads.resolvedResolutions(requireContext())
        )
        val b = _binding ?: return
        val work = downloadWorks.firstOrNull { it.key == openedWork }
        if (openedWork != null && work == null) clearDownloadSelection()
        if (downloadWorks.isNotEmpty()) openedWork = work?.key
        b.tvLibraryHeading.text = work?.title ?: getString(R.string.nav_library)
        b.btnDownloadsBack.isVisible = work != null || downloadsOnly
        b.tabs.isVisible = work == null && !downloadsOnly
        val rows = work?.episodes?.map { episodeRow(it, it.label.episode) } ?: downloadWorks.map(::workRow)
        selectableDownloads = rows.filter { it.deletable }.mapTo(HashSet()) { it.id }
        selectedDownloads.retainAll(selectableDownloads)
        if (selectableDownloads.isEmpty()) clearDownloadSelection()
        b.btnDownloadSelect.isVisible = !selectingDownloads && selectableDownloads.isNotEmpty()
        b.downloadSelectionBar.isVisible = selectingDownloads
        b.btnDownloadSelectAll.text = if (selectedDownloads.size == selectableDownloads.size) "取消全选" else "全选"
        b.btnDownloadDeleteSelected.isEnabled = selectedDownloads.isNotEmpty()
        b.btnDownloadDeleteSelected.alpha = if (b.btnDownloadDeleteSelected.isEnabled) 1f else 0.45f
        downloadAdapter.submitList(if (selectingDownloads) rows.map {
            it.copy(action = "", deletable = false, selected = if (it.deletable) it.id in selectedDownloads else null)
        } else rows)
        val count = if (selectingDownloads) "已选 ${selectedDownloads.size}" else rows.size.toString()
        b.tvCounter.text = count + if (work == null) " 部" else " 项"
        b.emptyState.isVisible = rows.isEmpty()
    }

    private fun workRow(work: OfflineLibrary.Work): DownloadAdapter.Row {
        // 旧缓存无法证明属于同一部作品时会拆成单集卡片，直接显示为可播放/可删除的行。
        if (work.episodes.size == 1) {
            return episodeRow(work.episodes.single(), work.title, showEpisode = true)
        }
        val episodes = work.episodes.groupBy { OfflineLibrary.episodeKey(it.label.episode) }.values
        val done = episodes.count { it.any(OfflineLibrary.EpisodeEntry::completed) }
        val comparing = work.episodes.count { it.preparation?.phase == OfflinePreparations.Phase.COMPARING }
        val finding = work.episodes.count { it.preparation?.phase == OfflinePreparations.Phase.FINDING }
        val downloading = work.episodes.count { it.download?.state == Download.STATE_DOWNLOADING }
        val terminal = work.episodes.count { it.preparation?.terminal == true || it.download?.state == Download.STATE_FAILED }
        val status = when {
            comparing > 0 -> "正在比较下载画质 · $comparing 集"
            finding > 0 -> "正在查找片源 · $finding 集"
            downloading > 0 -> "正在下载 · $downloading 集"
            terminal > 0 -> "$terminal 项下载待重试"
            done == episodes.size -> "可选集播放"
            work.episodes.any { it.download?.state == Download.STATE_STOPPED } -> "有已暂停任务"
            else -> "等待下载"
        }
        val pic = work.episodes.firstNotNullOfOrNull { it.label.pic?.takeIf(String::isNotBlank) }
            ?: posterFor(work.title)
        return DownloadAdapter.Row("work:" + work.key, work.title, "已下载 $done/" + episodes.size + " 集",
            status, "选集", deletable = work.episodes.any { it.deletable }, pic = pic)
    }

    private fun episodeRow(
        entry: OfflineLibrary.EpisodeEntry, title: String, showEpisode: Boolean = false
    ): DownloadAdapter.Row {
        val meta = listOfNotNull(entry.label.episode.takeIf { showEpisode }, entry.label.resolution).joinToString(" · ")
        val pic = entry.label.pic?.takeIf(String::isNotBlank) ?: posterFor(entry.label.title)
        entry.preparation?.let {
            val percent = if (it.phase == OfflinePreparations.Phase.COMPARING && it.total > 0)
                it.checked * 100 / it.total else -1
            return DownloadAdapter.Row(entry.id, title, meta, it.status, percent = percent, deletable = true, pic = pic)
        }
        val download = checkNotNull(entry.download)
        val percent = download.percentDownloaded.toInt()
        val downloadedSize = download.bytesDownloaded.takeIf { it > 0L }?.let(::formatBytes)
        val liveSpeed = speedBpsById[download.request.id]?.let(::formatSpeed)
        val (status, action) = when (download.state) {
            Download.STATE_COMPLETED -> listOfNotNull("可离线播放", downloadedSize).joinToString(" · ") to "播放"
            Download.STATE_DOWNLOADING -> {
                val base = if (percent >= 0) "正在下载 · $percent%" else "正在下载…"
                listOfNotNull(base, liveSpeed, downloadedSize).joinToString(" · ") to "暂停"
            }
            Download.STATE_STOPPED -> listOfNotNull("已暂停", downloadedSize).joinToString(" · ") to "继续"
            Download.STATE_FAILED -> "下载失败" to "重试"
            Download.STATE_REMOVING -> "正在删除" to ""
            else -> "等待下载" to "暂停"
        }
        return DownloadAdapter.Row(entry.id, title, meta, status, action,
            if (download.state == Download.STATE_DOWNLOADING) percent else -1, entry.deletable, pic = pic)
    }

    private fun loadPosterLookup(): Map<String, String> = buildMap {
        fun record(name: String, pic: String) {
            if (name.isBlank() || pic.isBlank()) return
            putIfAbsent(name.trim(), pic)
            val norm = PlatformRankStore.normalizeTitle(name)
            if (norm.isNotBlank()) putIfAbsent(norm, pic)
        }
        runCatching { Db.history() }.getOrDefault(emptyList()).forEach { record(it.movie.name, it.movie.pic) }
        runCatching { Db.favorites() }.getOrDefault(emptyList()).forEach { record(it.name, it.pic) }
        runCatching { HomeCacheStore.read()?.feed?.items }.getOrNull().orEmpty().forEach { record(it.name, it.movie.pic) }
    }

    private fun posterFor(title: String): String {
        if (title.isBlank()) return ""
        return posterByTitle[title.trim()]
            ?: posterByTitle[PlatformRankStore.normalizeTitle(title)]
            ?: ""
    }

    private fun updateDownloadSpeeds(downloads: List<Download>) {
        val now = SystemClock.elapsedRealtime()
        val activeIds = HashSet<String>(downloads.size)
        for (item in downloads) {
            val id = item.request.id
            activeIds.add(id)
            if (item.state != Download.STATE_DOWNLOADING) {
                lastBytesById.remove(id)
                lastTickById.remove(id)
                speedBpsById.remove(id)
                continue
            }
            val bytes = item.bytesDownloaded.coerceAtLeast(0L)
            val prevBytes = lastBytesById[id]
            val prevTick = lastTickById[id]
            if (prevBytes != null && prevTick != null) {
                val dt = now - prevTick
                val delta = bytes - prevBytes
                if (dt >= 250L && delta >= 0L) {
                    val instantBps = delta * 1000L / dt
                    val prevSpeed = speedBpsById[id] ?: 0L
                    speedBpsById[id] = if (prevSpeed > 0L && instantBps > 0L) {
                        (prevSpeed * 2L + instantBps) / 3L
                    } else {
                        instantBps
                    }
                    lastBytesById[id] = bytes
                    lastTickById[id] = now
                }
            } else {
                lastBytesById[id] = bytes
                lastTickById[id] = now
            }
        }
        lastBytesById.keys.retainAll(activeIds)
        lastTickById.keys.retainAll(activeIds)
        speedBpsById.keys.retainAll(activeIds)
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes < 1024L -> "${bytes} B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
    }

    private fun formatSpeed(bps: Long): String? = when {
        bps >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bps / (1024.0 * 1024.0))
        bps >= 1024L -> String.format(Locale.US, "%.0f KB/s", bps / 1024.0)
        else -> null
    }

    private fun findDownload(id: String) =
        downloadWorks.asSequence().flatMap { it.episodes.asSequence() }.firstOrNull { it.id == id }

    private fun selectDownload(id: String) {
        if (selectingDownloads) {
            if (id in selectableDownloads) {
                if (!selectedDownloads.add(id)) selectedDownloads.remove(id)
                renderDownloads()
            }
            return
        }
        if (id.startsWith("work:")) {
            openedWork = id.removePrefix("work:")
            renderDownloads()
            _binding?.list?.scrollToPosition(0)
        } else findDownload(id)?.download?.let(::openDownload)
    }

    private fun deleteDownloadRow(id: String) {
        if (!selectingDownloads) confirmDeleteRows(setOf(id))
    }

    private fun openDownload(item: Download) {
        val context = requireContext()
        val request = item.request
        when (item.state) {
            Download.STATE_COMPLETED -> {
                val label = OfflineDownloads.label(request)
                val movie = Movie(name = label.title, type = label.type, year = label.year)
                val episode = Episode(label.episode, request.uri.toString(), request.mimeType)
                val detail = MovieDetail(movie, listOf(PlayLine("离线缓存", listOf(episode))))
                Nav.openPlayer(context, detail, MovieGroup(), 0, 0, request.id)
            }
            Download.STATE_STOPPED, Download.STATE_FAILED -> runCatching { OfflineDownloads.queue(context, request) }
                .onFailure { context.toast("暂时无法开始下载，请重试") }
            Download.STATE_REMOVING -> Unit
            else -> OfflineDownloads.manager(context).setStopReason(request.id, OfflineDownloads.USER_PAUSED)
        }
    }

    private fun confirmDeleteRows(ids: Set<String>) {
        val entries = downloadWorks.flatMap { work ->
            if ("work:" + work.key in ids) work.episodes else work.episodes.filter { it.id in ids }
        }.filter { it.deletable }.distinctBy { it.id }
        if (entries.isEmpty()) return
        val work = ids.singleOrNull()?.takeIf { it.startsWith("work:") }?.let { id ->
            downloadWorks.firstOrNull { it.key == id.removePrefix("work:") }
        }
        val context = requireContext()
        val title = if (work == null) "删除所选缓存？" else "删除整部缓存？"
        val subject = if (work == null) "所选的" else "《${work.title}》的"
        MaterialAlertDialogBuilder(context)
            .setTitle(title)
            .setMessage("将删除${subject} ${entries.size} 项本地缓存和下载任务。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                val queued = OfflinePreparations.remove(context, entries.mapNotNull { it.preparation })
                OfflineDownloads.remove(context, queued + entries.mapNotNull { it.download?.request?.id })
                clearDownloadSelection()
                if (view != null && section == Section.DOWNLOADS) renderDownloads()
            }.create().also {
                it.applyGlassWindow(context)
                it.show()
            }
    }

    private fun confirmRemoveFavorite(group: MovieGroup) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("取消收藏？")
            .setMessage("将从我的收藏中移除《${group.name}》。")
            .setNegativeButton("取消", null)
            .setPositiveButton("移除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        Db.removeFavorite(group.movie)
                    }
                    reload()
                    requireContext().toast("已取消收藏")
                }
            }
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }

    private fun confirmDeleteHistory(entry: HistoryEntry) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("删除这条观看记录？")
            .setMessage("将从观看历史中删除《${entry.movie.name}》，不会影响收藏。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { Db.removeHistory(entry.movie) }
                    reload()
                    requireContext().toast("已删除观看记录")
                }
            }
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }

    private fun confirmClearHistory() {
        if (history.isEmpty()) {
            requireContext().toast("暂时没有观看记录")
            return
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle("清空观看历史？")
            .setMessage("将删除全部 ${history.size} 条观看记录，不会影响收藏。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ ->
                viewLifecycleOwner.lifecycleScope.launch {
                    withContext(Dispatchers.IO) { Db.clearHistory() }
                    reload()
                    requireContext().toast("观看历史已清空")
                }
            }
            .create()
            .also {
                it.applyGlassWindow(requireContext())
                it.show()
            }
    }
}
