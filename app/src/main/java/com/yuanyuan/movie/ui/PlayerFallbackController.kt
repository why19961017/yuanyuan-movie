package com.yuanyuan.movie.ui

import android.net.ConnectivityManager
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.SourceCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 播放失败回退与换源控制器：对接 PlaybackFallback，实现线路切换、跨源分批探测、
 * 自动回退原可播源及手动切线/切源流程。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerFallbackController(
    activity: AppCompatActivity,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val playerProvider: () -> ExoPlayer?,
    private val onSavePosition: () -> Unit,
    private val onRememberCurrentQuality: () -> Unit,
    private val onUpdateHeader: () -> Unit,
    private val onShowPlaybackStatus: (String, Boolean, Boolean) -> Unit,
    private val onShowPlaybackFailure: () -> Unit,
    private val onPlayEpisode: (Int, Boolean, Long?, Boolean) -> Unit,
    private val onCancelQualityProbe: () -> Unit,
    private val onCancelStutterProbe: () -> Unit,
    private val onCancelBufferingJob: () -> Unit,
    private val onSortFallbackCandidates: (List<Movie>) -> List<Movie>
) {
    private val activityRef = WeakReference(activity)
    private val appContext = activity.applicationContext
    private var recoveryJob: Job? = null
    private var sourcePreloadJob: Job? = null

    fun resetRecovery() {
        state.recoveryRevision++
        recoveryJob?.cancel()
        recoveryJob = null
        onCancelStutterProbe()
        onCancelBufferingJob()
        state.switchingSource = false
        state.recovering = false
        state.playbackFailed = false
        state.playbackErrorMessage = null
        state.pendingSwitchToast = null
        state.unverifiedFallbackCount = 0
        state.recoveryTarget = null
        state.searchedRecoverySources = false
        state.triedLines.clear()
        state.triedLines.add(state.lineIndex)
        state.triedSources.clear()
        state.triedSources.add(state.detail.movie.sourceKey)
    }

    fun beginRecovery() {
        if (state.recovering) return
        val player = playerProvider()
        onSavePosition()
        state.recoveryPosition = player?.currentPosition?.coerceAtLeast(0L) ?: 0L
        state.recoveryEpisode = state.episodeIndex
        state.recoveryName = state.currentEpisodes().getOrNull(state.episodeIndex)?.name.orEmpty()
        state.recoveryTarget = state.currentEpisodes().getOrNull(state.episodeIndex)
            ?.let { PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex) }
        state.recoveryAutoPlay = player?.playWhenReady ?: true
        state.recovering = true
    }

    /**
     * 当前线路播放失败：先自动换同一片源的下一条线路；
     * 所有线路都不通，再自动去片源组里的下一个源重新取详情并播放。
     */
    fun fallbackLine() {
        if (state.switchingSource) return
        onCancelQualityProbe()
        beginRecovery()
        val target = state.recoveryTarget ?: return allSourcesFailed()
        val original = target.detail.lines[target.lineIndex]
        state.triedLines.add(state.lineIndex)
        for (next in state.detail.lines.indices) {
            if (next in state.triedLines) continue
            val matched = PlaybackFallback.matchingEpisode(target.detail.movie, original, target.episode, state.detail.lines[next])
            state.triedLines.add(next)
            if (matched == null) continue
            state.lineIndex = next
            onUpdateHeader()
            val friendlyLine = PlaybackFallback.friendlyLineName(
                state.detail.movie.sourceName, state.detail.lines[next].name, next, state.detail.lines.size
            )
            state.pendingSwitchToast = "原线路异常，已切至 $friendlyLine"
            onShowPlaybackStatus("正在切换至 $friendlyLine 并恢复进度…", true, false)
            onPlayEpisode(matched, false, state.recoveryPosition, state.recoveryAutoPlay)
            return
        }
        fallbackSource()
    }

    fun preloadOtherSources() {
        if (state.offlineRequest != null || !state.detail.movie.directLines.isNullOrEmpty() ||
            state.group.sources.size >= Prefs.enabledSources().size || sourcePreloadJob?.isActive == true
        ) return
        sourcePreloadJob = scope.launch {
            try {
                val enriched = withContext(Dispatchers.IO) { CmsApi.enrichGroup(state.group) }
                state.group = enriched
                state.updateSourceMenu?.invoke()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
    }

    suspend fun joinSourcePreload() {
        sourcePreloadJob?.join()
    }

    fun keepManualSource() {
        state.manualSourceSelected = true
        state.sourceBeforeUpgrade = null
        state.sourceBeforeStutterSwitch = null
        onCancelStutterProbe()
        onCancelQualityProbe()
    }

    fun restoreSourceBeforeUpgrade(manual: Boolean): Boolean {
        val previous = state.sourceBeforeUpgrade ?: return false
        state.sourceBeforeUpgrade = null
        if (!manual) {
            val failedKey = state.detail.movie.sourceKey
            if (failedKey.isNotBlank()) state.sessionFailedSources[failedKey] = SystemClock.elapsedRealtime()
        }
        if (manual) keepManualSource()
        val player = playerProvider()
        val position = if (state.recovering || state.playbackFailed) state.recoveryPosition else (player?.currentPosition ?: 0L)
        val autoPlay = if (state.recovering) state.recoveryAutoPlay else (player?.playWhenReady ?: true)
        playResolvedTarget(previous, position, autoPlay)
        if (!manual) activityRef.get()?.toast("高清片源播放失败，已切回原片源")
        return true
    }

    private fun restoreSourceBeforeStutterSwitch(reasonText: String = "播放失败"): Boolean {
        val previous = state.sourceBeforeStutterSwitch ?: return false
        state.sourceBeforeStutterSwitch = null
        val failedKey = state.detail.movie.sourceKey
        if (failedKey.isNotBlank()) state.sessionFailedSources[failedKey] = SystemClock.elapsedRealtime()
        val player = playerProvider()
        val position = if (state.recovering || state.playbackFailed) state.recoveryPosition else (player?.currentPosition ?: 0L)
        val autoPlay = if (state.recovering) state.recoveryAutoPlay else (player?.playWhenReady ?: true)
        playResolvedTarget(previous, position, autoPlay)
        activityRef.get()?.toast("备用片源$reasonText，已切回原片源")
        return true
    }

    fun restoreRollbackTarget(manual: Boolean = false, reasonText: String = "播放失败"): Boolean =
        restoreSourceBeforeUpgrade(manual) || (!manual && restoreSourceBeforeStutterSwitch(reasonText))

    fun playResolvedTarget(target: PlaybackTarget, position: Long, autoPlay: Boolean) {
        onRememberCurrentQuality()
        onSavePosition()
        state.detail = target.detail
        state.lineIndex = target.lineIndex
        resetRecovery()
        state.recoveryPosition = position
        onUpdateHeader()
        onPlayEpisode(target.episodeIndex, false, position, autoPlay)
    }

    fun activeFailedSources(): Set<String> {
        val now = SystemClock.elapsedRealtime()
        val expired = state.sessionFailedSources.filterValues { now - it > PlayerState.FAILED_SOURCE_COOLDOWN_MS }.keys
        expired.forEach(state.sessionFailedSources::remove)
        return state.sessionFailedSources.keys.toSet()
    }

    private fun fallbackSource() {
        if (state.switchingSource) return
        state.switchingSource = true
        onCancelStutterProbe()
        val currentFailedKey = state.detail.movie.sourceKey
        if (currentFailedKey.isNotBlank()) {
            state.sessionFailedSources[currentFailedKey] = SystemClock.elapsedRealtime()
        }
        val revision = state.recoveryRevision
        recoveryJob = scope.launch {
            try {
                val currentKey = state.detail.movie.sourceKey
                val deferredFallbacks = ArrayList<PlaybackTarget>()
                val scannedInCall = HashSet<String>()
                while (true) {
                    val excluded = state.triedSources + activeFailedSources() + scannedInCall
                    val rawCandidates = PlaybackFallback.sourcesToTry(state.group.sources, currentKey, excluded)
                    val candidates = onSortFallbackCandidates(rawCandidates)
                    if (candidates.isEmpty()) {
                        if (state.searchedRecoverySources || !state.detail.movie.directLines.isNullOrEmpty()) break
                        state.searchedRecoverySources = true
                        onShowPlaybackStatus("正在寻找其他可用片源…", true, false)
                        withTimeoutOrNull(8_000L) {
                            sourcePreloadJob?.join()
                            val enriched = withContext(Dispatchers.IO) { CmsApi.enrichGroup(state.group, retry = false) }
                            if (enriched.sources.size > state.group.sources.size) state.group = enriched
                        }
                        state.updateSourceMenu?.invoke()
                        continue
                    }
                    onShowPlaybackStatus("正在检测可用片源，观看进度已保留…", true, false)
                    val batch = candidates.take(6)
                    val probe = probeSourcesBatch(batch, state.recoveryTarget, allowUnverified = true)
                    val deadNow = SystemClock.elapsedRealtime()
                    probe.definitelyDeadKeys.forEach { key -> state.sessionFailedSources[key] = deadNow }
                    state.triedSources.addAll(probe.deadOrUnavailableKeys)
                    scannedInCall.addAll(batch.map { it.sourceKey })
                    if (probe.verified != null) {
                        val winner = probe.verified
                        state.triedSources.add(winner.detail.movie.sourceKey)
                        switchToFallbackWinner(winner, revision, verified = true)
                        return@launch
                    }
                    deferredFallbacks.addAll(probe.unverifiedFallbacks)
                }
                // 所有批次都无明确可播源时，仅尝试少量未明确 404/410 的兜底候选（兼容拒收探测头的 CDN），避免连环跳死源。
                val fallbackWinner = if (state.unverifiedFallbackCount < PlayerState.MAX_UNVERIFIED_FALLBACKS) {
                    deferredFallbacks.firstOrNull { candidate ->
                        candidate.detail.movie.sourceKey !in state.triedSources &&
                            candidate.detail.movie.sourceKey !in activeFailedSources() &&
                            candidate.episode.url !in state.failedProbeUrls
                    }
                } else {
                    null
                }
                if (fallbackWinner != null) {
                    state.unverifiedFallbackCount++
                    state.triedSources.add(fallbackWinner.detail.movie.sourceKey)
                    switchToFallbackWinner(fallbackWinner, revision, verified = false)
                    return@launch
                }
                allSourcesFailed()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                allSourcesFailed()
            } finally {
                if (revision == state.recoveryRevision) state.switchingSource = false
            }
        }
    }

    private fun switchToFallbackWinner(winner: PlaybackTarget, revision: Int, verified: Boolean) {
        state.detail = winner.detail
        state.lineIndex = winner.lineIndex
        state.episodeIndex = winner.episodeIndex
        state.triedLines.clear()
        state.triedLines.add(state.lineIndex)
        if (revision == state.recoveryRevision) state.switchingSource = false
        onUpdateHeader()
        val switchedName = winner.detail.movie.sourceName.ifBlank { winner.detail.movie.sourceKey }
        if (verified) {
            state.pendingSwitchToast = switchedName.takeIf { it.isNotBlank() }?.let { "已自动切换片源 · $it" }
        } else {
            state.pendingSwitchToast = switchedName.takeIf { it.isNotBlank() }?.let { "已切换备用片源 · $it" }
            onShowPlaybackStatus(
                if (switchedName.isNotBlank()) "正在尝试备用片源 · $switchedName…" else "正在尝试备用片源…",
                true, false
            )
        }
        onPlayEpisode(state.episodeIndex, false, state.recoveryPosition, state.recoveryAutoPlay)
    }

    fun allSourcesFailed() {
        val revert = state.lastPlayableTarget?.takeIf {
            !state.restoredPlayableInCycle &&
                it.detail.movie.sourceKey != state.detail.movie.sourceKey &&
                it.detail.lines.getOrNull(it.lineIndex)?.episodes?.getOrNull(it.episodeIndex) != null
        }
        if (revert != null) {
            state.restoredPlayableInCycle = true
            state.sessionFailedSources.remove(revert.detail.movie.sourceKey)
            val pos = state.recoveryPosition.coerceAtLeast(0L)
            val autoPlay = state.recoveryAutoPlay
            playResolvedTarget(revert, pos, autoPlay)
            activityRef.get()?.toast("其他片源暂不可用，已切回原可播片源")
            return
        }
        scope.launch(Dispatchers.IO) { SourceCache.invalidate(state.group) }
        onShowPlaybackFailure()
    }

    fun handlePlaybackError(error: PlaybackException) {
        if (state.offlineRequest != null) {
            state.playbackErrorMessage = "这份缓存暂时无法播放，可在「已下载」中重新缓存"
            beginRecovery()
            onShowPlaybackFailure()
            return
        }
        val cm = appContext.getSystemService(ConnectivityManager::class.java)
        val noNetwork = error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED &&
            cm?.activeNetwork == null
        state.playbackErrorMessage = when {
            noNetwork -> "网络已断开，恢复网络后重试。播放进度已保留"
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "网络连接超时，可重试或换线路。播放进度已保留"
            error.errorCode in setOf(
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES
            ) -> "设备无法解码当前视频，可换线路。播放进度已保留"
            error.errorCode in setOf(
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED,
                PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED
            ) -> "当前媒体格式异常，可换线路。播放进度已保留"
            else -> "当前线路暂不可用，可重试或换线路。播放进度已保留"
        }
        if (noNetwork) {
            beginRecovery()
            onShowPlaybackFailure()
        } else if (!restoreRollbackTarget(manual = false, reasonText = "播放失败")) {
            fallbackLine()
        }
    }

    /**
     * 并发探测一批候选源（最多 6 个）：优先返回 HTTP 首字节校验通过（PLAYABLE）的源；
     * 明确 404/410 或非法清单死链直接剔除，不再喂给播放器连环报错；
     * 仅在 allowUnverified=true 时收集 403/超时等不确定候选供所有批次无 verified 后限量兜底。
     */
    suspend fun probeSourcesBatch(
        candidates: List<Movie>,
        target: PlaybackTarget?,
        allowUnverified: Boolean
    ): PlayerState.SourceProbeBatchResult = coroutineScope {
        val activeTarget = target ?: return@coroutineScope PlayerState.SourceProbeBatchResult(null, emptyList(), emptySet(), emptySet())
        val limited = candidates.take(6)
        if (limited.isEmpty()) return@coroutineScope PlayerState.SourceProbeBatchResult(null, emptyList(), emptySet(), emptySet())
        val verifiedChannel = Channel<PlaybackTarget>(Channel.UNLIMITED)
        val unverifiedFallbacks = CopyOnWriteArrayList<PlaybackTarget>()
        val remaining = AtomicInteger(limited.size)
        val deadOrUnavailable = ConcurrentHashMap.newKeySet<String>()
        val definitelyDead = ConcurrentHashMap.newKeySet<String>()
        val jobs = limited.map { candidate ->
            launch(Dispatchers.IO) {
                try {
                    val result = probeCandidate(candidate, activeTarget)
                    when {
                        result.verified != null -> verifiedChannel.send(result.verified)
                        result.unverifiedFallback != null && allowUnverified &&
                            result.unverifiedFallback.episode.url !in state.failedProbeUrls ->
                            unverifiedFallbacks.add(result.unverifiedFallback)
                        else -> {
                            deadOrUnavailable.add(candidate.sourceKey)
                            if (result.definitelyDead) definitelyDead.add(candidate.sourceKey)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    deadOrUnavailable.add(candidate.sourceKey)
                } finally {
                    if (remaining.decrementAndGet() == 0) verifiedChannel.close()
                }
            }
        }
        try {
            val verified = withTimeoutOrNull(14_000) { verifiedChannel.receiveCatching().getOrNull() }
            jobs.forEach { it.cancel() }
            jobs.joinAll()
            PlayerState.SourceProbeBatchResult(
                verified = verified,
                unverifiedFallbacks = unverifiedFallbacks.toList(),
                deadOrUnavailableKeys = deadOrUnavailable.toSet(),
                definitelyDeadKeys = definitelyDead.toSet()
            )
        } finally {
            jobs.forEach { it.cancel() }
            verifiedChannel.close()
        }
    }

    private suspend fun probeCandidate(
        candidate: Movie,
        target: PlaybackTarget
    ): PlayerState.CandidateProbeResult {
        val loaded = CmsApi.detail(candidate) ?: return PlayerState.CandidateProbeResult()
        val original = target.detail.lines[target.lineIndex]
        val matched = loaded.lines.mapIndexedNotNull { index, line ->
            val ep = PlaybackFallback.matchingEpisode(target.detail.movie, original, target.episode, line)
                ?: return@mapIndexedNotNull null
            val url = line.episodes[ep].url
            if (!CmsApi.isPlayableUrl(url)) return@mapIndexedNotNull null
            PlaybackTarget(loaded, index, ep)
        }
        if (matched.isEmpty()) return PlayerState.CandidateProbeResult()
        var uncertain: PlaybackTarget? = null
        var deadCount = 0
        for (item in matched) {
            when (CmsApi.probePlayableOutcome(item.episode.url)) {
                CmsApi.ProbeOutcome.PLAYABLE -> return PlayerState.CandidateProbeResult(verified = item)
                CmsApi.ProbeOutcome.REJECTED_OR_TIMEOUT -> if (uncertain == null) uncertain = item
                CmsApi.ProbeOutcome.DEFINITELY_DEAD -> {
                    deadCount++
                    state.failedProbeUrls.add(item.episode.url)
                }
            }
        }
        return PlayerState.CandidateProbeResult(
            unverifiedFallback = uncertain,
            definitelyDead = uncertain == null && deadCount == matched.size
        )
    }

    fun selectLine(index: Int) {
        val target = state.detail.lines.getOrNull(index) ?: return
        val matched = PlaybackFallback.episodeIndex(
            target.episodes,
            state.currentEpisodes().getOrNull(state.episodeIndex)?.name.orEmpty(),
            state.episodeIndex
        )
        if (matched == null) {
            activityRef.get()?.toast("这条线路没有当前集")
            return
        }
        onRememberCurrentQuality()
        keepManualSource()
        val player = playerProvider()
        val position = if (state.recovering || state.playbackFailed) state.recoveryPosition else (player?.currentPosition ?: 0L)
        val autoPlay = (player?.playWhenReady ?: false) || state.playbackFailed
        onSavePosition()
        resetRecovery()
        state.lineIndex = index
        state.triedLines.clear()
        state.triedLines.add(index)
        onUpdateHeader()
        onPlayEpisode(matched, false, position, autoPlay)
    }

    /** 详情没拿到或没有同一集，不等于当前线路播放失败。确认目标前保留原媒体和播放意图。 */
    private fun checkManualSource(movie: Movie, player: ExoPlayer) {
        recoveryJob?.cancel()
        if (state.menuProbeSources[movie.uid] == MenuProbeStage.NO_EPISODE) {
            activityRef.get()?.toast("未匹配到当前集，已保留原片源")
            return
        }
        val active = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
        onCancelQualityProbe()
        recoveryJob = scope.launch(start = CoroutineStart.LAZY) {
            val request = coroutineContext[Job]
            fun stillCurrent(): Boolean {
                val page = activityRef.get() ?: return false
                return recoveryJob === request && !page.isFinishing && !page.isDestroyed &&
                    !state.inBackground && !state.pipRequested && !page.isInPictureInPictureMode &&
                    state.interruptedByCast == null && !state.recovering && !state.playbackFailed &&
                    state.detail === active.detail && state.lineIndex == active.lineIndex &&
                    state.episodeIndex == active.episodeIndex
            }
            val hint = launch {
                delay(500)
                if (stillCurrent()) activityRef.get()?.toast("正在查找所选片源的当前集…")
            }
            val loaded = try {
                withContext(Dispatchers.IO) { CmsApi.detail(movie) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                hint.cancel()
            }
            if (!stillCurrent()) return@launch
            // 与“播放源与线路”的探测一致，不能按列表下标错换到其他集或预告。
            val target = loaded?.let { detail ->
                detail.lines.indices.firstNotNullOfOrNull { index ->
                    PlaybackQualityProbe.targetForLine(active, detail, index, strict = true)
                }
            }
            if (target == null) {
                activityRef.get()?.toast(if (loaded == null) "暂时无法读取所选片源，已保留原片源" else "未匹配到当前集，已保留原片源")
                return@launch
            }
            recoveryJob = null
            keepManualSource()
            state.sessionFailedSources.remove(movie.sourceKey)
            state.failedProbeUrls.remove(target.episode.url)
            // 等待期间用户可能拖动、暂停或继续播放，提交时再读一次。
            playResolvedTarget(target, player.currentPosition.coerceAtLeast(0L), player.playWhenReady)
        }
        recoveryJob?.start()
    }

    fun selectSource(movie: Movie) {
        val player = playerProvider()
        if (player != null && !state.recovering && !state.playbackFailed && !state.switchingSource &&
            state.interruptedByCast == null && state.currentEpisodes().getOrNull(state.episodeIndex) != null &&
            (player.playbackState == Player.STATE_READY ||
                (state.hasPlayedCurrentTarget && player.playbackState == Player.STATE_BUFFERING))
        ) {
            checkManualSource(movie, player)
            return
        }
        onRememberCurrentQuality()
        keepManualSource()
        state.sessionFailedSources.remove(movie.sourceKey)
        val position = if (state.recovering || state.playbackFailed) state.recoveryPosition else (player?.currentPosition ?: 0L)
        resetRecovery()
        beginRecovery()
        state.recoveryPosition = position
        state.switchingSource = true
        val revision = state.recoveryRevision
        onShowPlaybackStatus("正在加载所选片源…", true, false)
        player?.pause()
        recoveryJob = scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) { CmsApi.detail(movie) }
                val match = loaded?.lines?.mapIndexedNotNull { line, item ->
                    PlaybackFallback.episodeIndex(item.episodes, state.recoveryName, state.recoveryEpisode)?.let { line to it }
                }?.firstOrNull()
                if (loaded == null || match == null) {
                    allSourcesFailed()
                    activityRef.get()?.toast("所选片源暂不可用或没有当前集，可重试或选择其他片源")
                    return@launch
                }
                state.detail = loaded
                state.lineIndex = match.first
                state.triedLines.clear()
                state.triedLines.add(state.lineIndex)
                state.triedSources.add(movie.sourceKey)
                onUpdateHeader()
                onPlayEpisode(match.second, false, state.recoveryPosition, state.recoveryAutoPlay)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                allSourcesFailed()
            } finally {
                if (revision == state.recoveryRevision) state.switchingSource = false
            }
        }
    }

    fun release() {
        recoveryJob?.cancel()
        recoveryJob = null
        sourcePreloadJob?.cancel()
        sourcePreloadJob = null
        activityRef.clear()
    }
}
