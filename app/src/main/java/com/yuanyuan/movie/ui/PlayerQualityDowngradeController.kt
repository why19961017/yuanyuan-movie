package com.yuanyuan.movie.ui

import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.lang.ref.WeakReference

/**
 * 卡顿监控与自动降级切源控制器：监测频繁二次缓冲与慢缓冲，后台严格校验替代流畅源，
 * 优先退回自动切换前的可用流畅源，不盲切丢掉唯一可播片源。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerQualityDowngradeController(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    private val knownQuality: (PlaybackTarget?) -> PlaybackQuality?,
    private val pickFastKnownFallback: (PlaybackTarget, Set<String>) -> QualityChoice?,
    private val onShowPlaybackStatus: (String, Boolean, Boolean) -> Unit,
    private val onPlayResolvedTarget: (PlaybackTarget, Long, Boolean) -> Unit,
    private val onJoinSourcePreload: suspend () -> Unit,
    private val onActiveFailedSources: () -> Set<String>,
    private val onProbeSourcesBatch: suspend (List<Movie>, PlaybackTarget?, Boolean) -> PlayerState.SourceProbeBatchResult,
    private val onBestTargetForSource: (Movie) -> PlaybackTarget?,
    private val onSortFallbackCandidates: (List<Movie>) -> List<Movie>
) {
    private var stutterProbeJob: Job? = null

    fun isMainPlayerStarving(): Boolean {
        val player = playerProvider() ?: return false
        if (player.playbackState == Player.STATE_BUFFERING) return true
        val buffered = player.bufferedPosition
        val pos = player.currentPosition
        return buffered > 0L && buffered >= pos && (buffered - pos) < 6_000L
    }

    fun checkStutterTick() {
        val player = playerProvider() ?: return
        if (state.offlineRequest != null || state.switchingSource || state.recovering ||
            state.playbackFailed || state.interruptedByCast != null || state.inBackground || isInPip()
        ) return
        if (player.playbackState == Player.STATE_BUFFERING && player.playWhenReady) {
            if (state.stutterTracker.onBufferingTick(SystemClock.elapsedRealtime())) {
                handleFrequentStutter()
            }
        }
    }

    /** 滑动窗口检测到频繁二次缓冲：先退回自动切换前的流畅源，否则仅在确认有可用流畅新源时切换，绝不盲切丢掉唯一可播源。 */
    fun handleFrequentStutter() {
        val player = playerProvider() ?: return
        if (state.offlineRequest != null || state.switchingSource || state.recovering || state.playbackFailed ||
            state.interruptedByCast != null || state.inBackground || isInPip()
        ) return
        state.stutterTracker.reset()
        val now = SystemClock.elapsedRealtime()
        val slowKey = state.detail.movie.sourceKey
        if (state.sourceBeforeUpgrade != null) {
            if (slowKey.isNotBlank()) state.sessionFailedSources[slowKey] = now
            val previous = state.sourceBeforeUpgrade ?: return
            state.sourceBeforeUpgrade = null
            val position = player.currentPosition.coerceAtLeast(0L)
            onPlayResolvedTarget(previous, position, player.playWhenReady)
            activityRef.get()?.toast("高清片源较卡顿，已切回原流畅片源")
            return
        }
        if (state.sourceBeforeStutterSwitch != null) {
            if (slowKey.isNotBlank()) state.sessionFailedSources[slowKey] = now
            val previous = state.sourceBeforeStutterSwitch ?: return
            state.sourceBeforeStutterSwitch = null
            val position = player.currentPosition.coerceAtLeast(0L)
            onPlayResolvedTarget(previous, position, player.playWhenReady)
            activityRef.get()?.toast("备用片源同样卡顿，已切回原片源")
            return
        }
        if (state.manualSourceSelected) {
            if (player.playbackState == Player.STATE_BUFFERING) {
                onShowPlaybackStatus("当前源较卡顿，建议切换更流畅片源", true, true)
            } else {
                activityRef.get()?.toast("当前源较卡顿，可点击「播放源」切换更流畅片源")
            }
            return
        }
        val active = state.currentEpisodes().getOrNull(state.episodeIndex)
            ?.let { PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex) } ?: return
        val excluded = state.triedSources + onActiveFailedSources() + slowKey
        val fastKnown = pickFastKnownFallback(active, excluded)
        if (fastKnown != null) {
            state.sourceBeforeStutterSwitch = active
            val pos = player.currentPosition.coerceAtLeast(0L)
            onPlayResolvedTarget(fastKnown.target, pos, player.playWhenReady)
            val name = fastKnown.target.detail.movie.sourceName.ifBlank { fastKnown.target.detail.movie.sourceKey }
            activityRef.get()?.toast("当前源较卡顿，已切至更流畅片源 · $name")
            return
        }
        probeBetterSourceInBackground(PlayerState.StutterProbeReason.STUTTER)
    }

    /** 已经播起来的源中途缓冲超过 10 秒：保持当前源继续缓冲，同时在后台严格校验替代源，避免拆桥后跳进一堆死源。 */
    fun handleSlowBufferingOnWorkingSource() {
        val player = playerProvider() ?: return
        if (state.manualSourceSelected) {
            onShowPlaybackStatus("当前网络较慢，可继续等待或切换片源", true, true)
            return
        }
        val active = state.currentEpisodes().getOrNull(state.episodeIndex)
            ?.let { PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex) } ?: return
        val slowKey = active.detail.movie.sourceKey
        val excluded = onActiveFailedSources() + slowKey
        val fastKnown = pickFastKnownFallback(active, excluded)
        if (fastKnown != null) {
            state.sourceBeforeStutterSwitch = active
            val pos = player.currentPosition.coerceAtLeast(0L)
            onPlayResolvedTarget(fastKnown.target, pos, player.playWhenReady)
            val name = fastKnown.target.detail.movie.sourceName.ifBlank { fastKnown.target.detail.movie.sourceKey }
            activityRef.get()?.toast("当前源缓冲较慢，已切至更流畅片源 · $name")
            return
        }
        probeBetterSourceInBackground(PlayerState.StutterProbeReason.SLOW_BUFFERING)
    }

    /**
     * 后台静默探测可用替代源：全程不中断当前正在播放/缓冲的可用源，也不把它拉黑；
     * 只有拿到明确通过 HTTP 校验（PLAYABLE）的候选时才切换，并记录回退底牌。
     */
    private fun probeBetterSourceInBackground(reason: PlayerState.StutterProbeReason) {
        if (state.offlineRequest != null || state.switchingSource || state.recovering || state.playbackFailed ||
            state.interruptedByCast != null || state.inBackground || isInPip() || state.manualSourceSelected
        ) return
        if (stutterProbeJob?.isActive == true) return
        val now = SystemClock.elapsedRealtime()
        if (now < state.stutterProbeCooldownUntil) {
            if (reason == PlayerState.StutterProbeReason.SLOW_BUFFERING && playerProvider()?.playbackState == Player.STATE_BUFFERING) {
                onShowPlaybackStatus("网络较慢，其他片源暂不可用，继续等待缓冲或可重试", true, true)
            }
            return
        }
        val original = state.currentEpisodes().getOrNull(state.episodeIndex)
            ?.let { PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex) } ?: return
        state.stutterProbeReason = reason
        if (reason == PlayerState.StutterProbeReason.SLOW_BUFFERING) {
            onShowPlaybackStatus("网络较慢，正在后台检测更流畅片源…", true, true)
        }
        stutterProbeJob = scope.launch {
            try {
                withTimeoutOrNull(3_000L) { onJoinSourcePreload() }
                if (state.detail !== original.detail || state.lineIndex != original.lineIndex || state.episodeIndex != original.episodeIndex) {
                    return@launch
                }
                val originalLine = original.detail.lines[original.lineIndex]
                var verifiedWinner: PlaybackTarget? = null
                for (next in original.detail.lines.indices) {
                    if (next == original.lineIndex) continue
                    val ep = PlaybackFallback.matchingEpisode(
                        original.detail.movie, originalLine, original.episode, original.detail.lines[next]
                    ) ?: continue
                    val candidateUrl = original.detail.lines[next].episodes[ep].url
                    if (!CmsApi.isPlayableUrl(candidateUrl) || candidateUrl in state.failedProbeUrls) continue
                    if (CmsApi.probePlayableOutcome(candidateUrl) == CmsApi.ProbeOutcome.PLAYABLE) {
                        verifiedWinner = PlaybackTarget(original.detail, next, ep)
                        break
                    }
                }
                if (verifiedWinner == null) {
                    val slowKey = original.detail.movie.sourceKey
                    val scanned = HashSet<String>()
                    while (verifiedWinner == null) {
                        val excluded = onActiveFailedSources() + slowKey + scanned
                        val rawCandidates = PlaybackFallback.sourcesToTry(state.group.sources, slowKey, excluded)
                            .filterNot { source ->
                                val q = onBestTargetForSource(source)?.let(knownQuality)
                                q?.fluencyTier == FluencyTier.SLOW
                            }
                        val candidates = onSortFallbackCandidates(rawCandidates)
                        if (candidates.isEmpty()) break
                        val batch = candidates.take(6)
                        scanned.addAll(batch.map { it.sourceKey })
                        val result = onProbeSourcesBatch(batch, original, false)
                        val deadNow = SystemClock.elapsedRealtime()
                        result.definitelyDeadKeys.forEach { key -> state.sessionFailedSources[key] = deadNow }
                        if (result.verified != null) {
                            verifiedWinner = result.verified
                            break
                        }
                    }
                }
                val act = activityRef.get()
                if (state.detail !== original.detail || state.lineIndex != original.lineIndex || state.episodeIndex != original.episodeIndex ||
                    state.switchingSource || state.recovering || state.playbackFailed || state.manualSourceSelected ||
                    act == null || act.isFinishing || act.isDestroyed
                ) {
                    return@launch
                }
                val player = playerProvider() ?: return@launch
                if (verifiedWinner != null) {
                    if (stutterProbeJob === coroutineContext[Job]) {
                        stutterProbeJob = null
                        state.stutterProbeReason = null
                    }
                    state.sourceBeforeStutterSwitch = original
                    val livePos = player.currentPosition.coerceAtLeast(0L)
                    val liveAutoPlay = player.playWhenReady
                    val switchedName = verifiedWinner.detail.movie.sourceName.ifBlank { verifiedWinner.detail.movie.sourceKey }
                    onPlayResolvedTarget(verifiedWinner, livePos, liveAutoPlay)
                    val prefix = if (reason == PlayerState.StutterProbeReason.SLOW_BUFFERING) "当前源缓冲较慢" else "当前源较卡顿"
                    if (switchedName.isNotBlank()) act.toast("$prefix，已切至更流畅片源 · $switchedName")
                } else {
                    state.stutterProbeCooldownUntil = SystemClock.elapsedRealtime() + PlayerState.STUTTER_PROBE_COOLDOWN_MS
                    if (reason == PlayerState.StutterProbeReason.SLOW_BUFFERING && player.playbackState == Player.STATE_BUFFERING) {
                        onShowPlaybackStatus("网络较慢，其他片源暂不可用，继续等待缓冲或可重试", true, true)
                    } else if (reason == PlayerState.StutterProbeReason.STUTTER) {
                        act.toast("其他片源暂不可用，继续使用当前片源")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                if (reason == PlayerState.StutterProbeReason.SLOW_BUFFERING && playerProvider()?.playbackState == Player.STATE_BUFFERING) {
                    onShowPlaybackStatus("网络较慢，可重试或更换线路", true, true)
                }
            } finally {
                if (stutterProbeJob === coroutineContext[Job]) {
                    stutterProbeJob = null
                    state.stutterProbeReason = null
                }
            }
        }
    }

    fun cancelStutterProbe() {
        stutterProbeJob?.cancel()
        stutterProbeJob = null
        state.stutterProbeReason = null
    }

    fun release() {
        cancelStutterProbe()
    }
}
