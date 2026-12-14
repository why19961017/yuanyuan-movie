package com.yuanyuan.movie.ui

import android.app.Dialog
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import android.widget.TextView
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.Prefs
import java.util.Locale

/**
 * 播放源与线路选择菜单控制器：排序展示当前/候选线路清晰度与延迟标签，并实时刷新探测结果。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerSourceMenuController(
    private val state: PlayerState,
    private val playerProvider: () -> ExoPlayer?,
    private val knownQuality: (PlaybackTarget?) -> PlaybackQuality?,
    private val resolveCurrentVideoQuality: () -> PlaybackQuality?,
    private val isRetesting: () -> Boolean,
    private val currentOptionsDialog: () -> Dialog?,
    private val onShowPlayerOptions: (String, List<String>, Int, ((TextView) -> Unit)?, (Int) -> Unit) -> ArrayAdapter<String>?,
    private val onSelectLine: (Int) -> Unit,
    private val onSelectSource: (Movie) -> Unit,
    private val onPreloadOtherSources: () -> Unit,
    private val onCheckBetterSourceForMenu: (MenuProbeChoice?) -> Unit,
    private val onKeepManualSource: () -> Unit,
    private val onRestoreSourceBeforeUpgrade: (Boolean) -> Boolean,
    private val onPlayResolvedTarget: (PlaybackTarget, Long, Boolean) -> Unit,
    private val onActiveFailedSources: () -> Set<String>
) {
    fun bestTargetForSource(source: Movie): PlaybackTarget? =
        state.qualityTargets.asSequence()
            .filter { it.detail.movie.sameRecord(source) }
            .mapNotNull { target -> knownQuality(target)?.let { q -> target to q } }
            .minWithOrNull(compareBy(PlaybackQuality.rankComparator) { it.second })
            ?.first

    fun sortFallbackCandidates(candidates: List<Movie>): List<Movie> =
        candidates.sortedWith(
            compareBy<Movie> { source ->
                val target = bestTargetForSource(source)
                val q = target?.let(knownQuality)
                when {
                    q != null -> q.fluencyTier.rank
                    state.qualityTargets.any { it.detail.movie.sameRecord(source) && it.episode.url in state.failedProbeUrls } -> 4
                    else -> 3
                }
            }.thenByDescending { source ->
                bestTargetForSource(source)?.let(knownQuality)?.pixels ?: 0L
            }.thenBy { source ->
                bestTargetForSource(source)?.let(knownQuality)?.latencyMs?.takeIf { it > 0L }
                    ?: Prefs.sourceLatencyMs(source.sourceKey)
                    ?: Long.MAX_VALUE
            }
        )

    private fun sourceOptions(active: PlaybackTarget): List<PlayerState.SourceOption> {
        val previous = state.sourceBeforeUpgrade
        val failedKeys = onActiveFailedSources()
        val lines = state.detail.lines.mapIndexed { index, line ->
            val current = index == state.lineIndex
            val target = if (current) active else PlaybackQualityProbe.targetForLine(active, state.detail, index, strict = true)
            val sourceName = state.detail.movie.sourceName.ifBlank { state.detail.movie.sourceKey }
            val friendly = PlaybackFallback.friendlyLineName(sourceName, line.name, index, state.detail.lines.size)
            val label = if (current) {
                val baseRes = sourceResolution(active, current = true)
                val currentTag = if (state.currentStreamLatencyMs > 0L && baseRes != "正在识别" && baseRes != "无视频") {
                    "$baseRes · 就绪 ${PlaybackQuality.formatLatencyMs(state.currentStreamLatencyMs)}"
                } else {
                    baseRes
                }
                "$friendly · 当前 · $currentTag"
            } else {
                val tag = when {
                    target == null -> "未匹配到当前集"
                    target.episode.url == active.episode.url -> "与当前线路同地址"
                    else -> formatTargetMenuTag(target, isFailedSource = false)
                }
                "$friendly · ${line.episodes.size} 集 · $tag"
            }
            val retry = target?.takeUnless { current || it.episode.url == active.episode.url }
                ?.let { MenuProbeChoice("线路 ${index + 1} · $friendly", line = it) }
            PlayerState.SourceOption(label, retry) { onSelectLine(index) }
        }
        val sources = state.group.sources.filter { it.sourceKey != state.detail.movie.sourceKey && it.uid != previous?.detail?.movie?.uid }
        val restore = previous?.let {
            val movie = it.detail.movie
            PlayerState.SourceOption("切回原片源 · ${movie.sourceName.ifBlank { movie.sourceKey }} · ${formatTargetMenuTag(it, isFailedSource = false)}") {
                onRestoreSourceBeforeUpgrade(true)
            }
        }
        data class RankedSource(
            val source: Movie,
            val target: PlaybackTarget?,
            val quality: PlaybackQuality?,
            val failed: Boolean,
            val apiLatencyMs: Long
        )
        val rankedSources = sources.map { source ->
            val target = bestTargetForSource(source)
            val quality = target?.let(knownQuality)
            val failed = source.sourceKey in failedKeys
            RankedSource(
                source = source,
                target = target,
                quality = quality,
                failed = failed,
                apiLatencyMs = Prefs.sourceLatencyMs(source.sourceKey) ?: Long.MAX_VALUE
            )
        }.sortedWith(
            compareBy<RankedSource> { item ->
                when {
                    item.failed -> 4
                    item.quality != null -> item.quality.fluencyTier.rank
                    else -> 3
                }
            }.thenByDescending { it.quality?.pixels ?: 0L }
                .thenBy { item -> item.quality?.latencyMs?.takeIf { it > 0L } ?: item.apiLatencyMs }
                .thenByDescending { it.quality?.throughputBps ?: 0L }
        )
        return lines + listOfNotNull(restore) + rankedSources.map { item ->
            val source = item.source
            val target = respondingTarget(source) ?: item.target
            val tag = sourceMenuTag(source, target, item.failed, active)
            val name = source.sourceName.ifBlank { source.sourceKey }
            PlayerState.SourceOption("片源 · $name · $tag", MenuProbeChoice("片源 · $name", source = source)) {
                if (target == null || state.menuProbeSources[source.uid] == MenuProbeStage.NO_EPISODE) {
                    onSelectSource(source)
                } else {
                    val player = playerProvider() ?: return@SourceOption
                    state.sessionFailedSources.remove(source.sourceKey)
                    state.failedProbeUrls.remove(target.episode.url)
                    val position = if (state.recovering || state.playbackFailed) state.recoveryPosition else player.currentPosition
                    val autoPlay = player.playWhenReady || state.playbackFailed
                    onKeepManualSource()
                    onPlayResolvedTarget(target, position, autoPlay)
                }
            }
        }
    }

    private fun formatTargetMenuTag(target: PlaybackTarget?, isFailedSource: Boolean): String {
        val quality = knownQuality(target)
        val report = target?.episode?.url?.let(state.menuProbeLines::get)
        if (report != null) return menuReportTag(report, quality)
        if (isFailedSource) return "近期播放失败"
        if (quality != null) return menuQualityTag(quality)
        return sourceResolution(target, current = false) + " · 未测"
    }

    private fun sourceMenuTag(source: Movie, knownTarget: PlaybackTarget?, recentFailure: Boolean, active: PlaybackTarget): String {
        val matched = state.menuProbeTargets.filter { it.detail.movie.sameRecord(source) }
        val urls = matched.map { it.episode.url }.distinct()
        val reports = urls.mapNotNull(state.menuProbeLines::get)
        val respondingTarget = respondingTarget(source)
        val responding = respondingTarget?.episode?.url?.let(state.menuProbeLines::get)
        if (responding != null) {
            val tag = menuReportTag(responding, knownQuality(respondingTarget))
            return if (recentFailure) "$tag · 近期播放失败" else tag
        }
        if (urls.isNotEmpty() && urls.size == reports.size && reports.all { it.stage == MenuProbeStage.GONE }) {
            return "当前集链接失效（404/410）"
        }
        if (active.episode.url in urls) return "与当前线路同地址"
        val sourceStage = state.menuProbeSources[source.uid]
        val tag = when (sourceStage) {
            MenuProbeStage.CHECKING -> "正在查找当前集"
            MenuProbeStage.NO_EPISODE -> "未匹配到当前集"
            MenuProbeStage.UNCONFIRMED -> "详情未确认"
            MenuProbeStage.TIMEOUT -> "详情超时"
            MenuProbeStage.RESPONDED, null -> {
                // A single dead URL cannot condemn a source that also has an untested/slow URL.
                val live = reports.filterNot { it.stage == MenuProbeStage.GONE }
                val sample = live.firstOrNull { it.stage == MenuProbeStage.CHECKING }
                    ?: live.firstOrNull { it.stage.pending } ?: live.firstOrNull()
                if (sample == null) return formatTargetMenuTag(knownTarget, recentFailure)
                menuReportTag(sample, null)
            }
            else -> menuReportTag(MenuProbeReport(sourceStage), null)
        }
        return if (recentFailure) "$tag · 近期播放失败" else tag
    }

    private fun respondingTarget(source: Movie): PlaybackTarget? = state.menuProbeTargets.asSequence()
        .filter { it.detail.movie.sameRecord(source) }
        .mapNotNull { target -> state.menuProbeLines[target.episode.url]
            ?.takeIf { it.stage == MenuProbeStage.RESPONDED }?.let { target to it.elapsedMs } }
        .minByOrNull { it.second }?.first

    private fun menuReportTag(report: MenuProbeReport, quality: PlaybackQuality?): String = when (report.stage) {
        MenuProbeStage.QUEUED -> "排队待测"
        MenuProbeStage.WAITING_PLAYER -> "等待当前视频缓冲"
        MenuProbeStage.NOT_STARTED -> "本轮未测"
        MenuProbeStage.PLAYBACK_FIRST -> "本轮未测 · 播放优先"
        MenuProbeStage.CHECKING -> "正在抽测"
        MenuProbeStage.GONE -> "当前集链接失效（" + (report.httpCode?.toString() ?: "404/410") + "）"
        MenuProbeStage.NO_EPISODE -> "未匹配到当前集"
        MenuProbeStage.UNCONFIRMED -> "线路未确认"
        MenuProbeStage.TIMEOUT -> "探测超时"
        MenuProbeStage.HTTP_ERROR -> "HTTP " + report.httpCode
        MenuProbeStage.NOT_MEDIA -> "未识别到媒体"
        MenuProbeStage.NETWORK_ERROR -> "网络连接失败"
        MenuProbeStage.RESPONDED -> {
            val measured = report.quality ?: quality
            val time = PlaybackQuality.formatLatencyMs(report.elapsedMs)
            val sample = if (measured != null) "抽测有响应 · " + measured.resolution + " · " + time
                else "响应 " + time
            "$sample · 未试播" + sampleSpeedTag(quality)
        }
    }

    private fun menuQualityTag(quality: PlaybackQuality): String = quality.formatMenuTag() + sampleSpeedTag(quality)

    private fun sampleSpeedTag(quality: PlaybackQuality?): String {
        val bytesPerSecond = quality?.throughputBps ?: 0L
        if (bytesPerSecond <= 0L) return ""
        val speed = String.format(Locale.US, "%.2f MB/s", bytesPerSecond / 1_000_000.0)
        return " · 采样 $speed"
    }

    fun sourceResolution(target: PlaybackTarget?, current: Boolean = false): String {
        val player = playerProvider()
        if (current) {
            if (state.playbackFailed) return "暂不可用"
            // 必须先确认 READY，再允许读取上一次回调留下的缓存尺寸。
            if (player == null || player.playbackState != Player.STATE_READY) return "正在识别"
            if (!state.awaitingMediaVideo) state.currentVideoResolution?.let { return it }
            val quality = resolveCurrentVideoQuality()
            if (quality != null) {
                state.currentVideoResolution = quality.resolution
                return quality.resolution
            }
            if (state.awaitingMediaVideo) return "正在识别"
            return if (PlaybackQualityProbe.hasVideoTrack(player)) "分辨率未知" else "无视频"
        }
        knownQuality(target)?.let { return it.resolution }
        return "分辨率未知"
    }

    fun showSourcePicker() {
        if (state.offlineRequest != null || state.currentEpisodes().getOrNull(state.episodeIndex) == null) return
        val active = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
        var rows = sourceOptions(active)
        var button: TextView? = null
        val header: ((TextView) -> Unit)? = if (rows.none { it.retest != null }) null else { view ->
            button = view
            view.setOnClickListener {
                val dialog = currentOptionsDialog() ?: return@setOnClickListener
                if (!dialog.isShowing || isRetesting()) return@setOnClickListener
                // Snapshot the actual targets, not row indices: their ranking may change mid-menu.
                val choices = rows.mapNotNull { it.retest }
                fun request(choice: MenuProbeChoice) {
                    if (currentOptionsDialog() === dialog && dialog.isShowing &&
                        state.detail === active.detail && state.lineIndex == active.lineIndex &&
                        state.episodeIndex == active.episodeIndex
                    ) onCheckBetterSourceForMenu(choice)
                }
                if (choices.size == 1) {
                    request(choices.single())
                } else if (choices.isNotEmpty()) {
                    val options = listOf(MenuProbeChoice.all) + choices
                    PopupMenu(view.context, view).apply {
                        options.forEachIndexed { index, option -> menu.add(0, index + 1, index, option.label) }
                        setOnMenuItemClickListener { item ->
                            options.getOrNull(item.itemId - 1)?.let(::request)
                            true
                        }
                        show()
                    }
                }
            }
        }
        val adapter = onShowPlayerOptions("播放源与线路", rows.map { it.label }, state.lineIndex, header) { index ->
            rows.getOrNull(index)?.action?.invoke()
        } ?: return
        val menu = currentOptionsDialog()
        state.updateSourceMenu = refresh@{
            if (currentOptionsDialog() !== menu || menu?.isShowing != true) return@refresh
            if (state.detail !== active.detail || state.lineIndex != active.lineIndex || state.episodeIndex != active.episodeIndex) {
                menu.dismiss()
                return@refresh
            }
            button?.apply {
                val busy = isRetesting()
                isEnabled = !busy
                alpha = if (busy) 0.72f else 1f
                text = if (busy) "重测中…" else "重测线路"
                contentDescription = if (busy) "正在重测候选线路" else "重测线路，不切换当前播放"
            }
            val updated = sourceOptions(active)
            if (updated.map { it.label } != rows.map { it.label }) {
                adapter.setNotifyOnChange(false)
                adapter.clear()
                adapter.addAll(updated.map { it.label })
                adapter.notifyDataSetChanged()
            }
            rows = updated
        }
        onCheckBetterSourceForMenu(null)
        state.updateSourceMenu?.invoke()
    }
}
