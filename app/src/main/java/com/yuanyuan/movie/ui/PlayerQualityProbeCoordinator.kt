package com.yuanyuan.movie.ui

import android.content.Context
import android.os.SystemClock
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.lang.ref.WeakReference

/**
 * 画质探测与当前画面分辨率记忆协调器：负责已播放视频轨分辨率回填、宽限期刷新及后台画质并发探测。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerQualityProbeCoordinator(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    private val canUpgradeSource: () -> Boolean,
    private val isMainPlayerStarving: () -> Boolean,
    private val onPreloadOtherSources: () -> Unit,
    private val onJoinSourcePreload: suspend () -> Unit
) {
    private var qualityProbeJob: Job? = null
    private var menuProbeFor: PlaybackTarget? = null
    private var menuProbeAt: Long = 0L
    private var qualityProbeForMenu: Boolean = false
    private var graceRefreshRunnable: Runnable? = null

    fun rememberQuality(url: String, quality: PlaybackQuality) {
        state.failedProbeUrls.remove(url)
        val prior = state.sourceQualities[url]
        val mergedLatency = quality.latencyMs.takeIf { it > 0L } ?: prior?.latencyMs ?: 0L
        val mergedThroughput = quality.throughputBps.takeIf { it > 0L } ?: prior?.throughputBps ?: 0L
        if (prior == null || quality.durationMs > 0 && prior.durationMs <= 0 ||
            (quality.durationMs > 0) == (prior.durationMs > 0) && quality.pixels >= prior.pixels
        ) {
            val merged = quality.copy(latencyMs = mergedLatency, throughputBps = mergedThroughput)
            state.sourceQualities[url] = merged
            state.qualityTargets.filter { it.episode.url == url }.forEach { state.routeQualities[it.resolutionKey] = merged }
        } else if (mergedLatency != prior.latencyMs || mergedThroughput != prior.throughputBps) {
            val updated = prior.copy(latencyMs = mergedLatency, throughputBps = mergedThroughput)
            state.sourceQualities[url] = updated
            state.qualityTargets.filter { it.episode.url == url }.forEach { state.routeQualities[it.resolutionKey] = updated }
        }
    }

    fun rememberCurrentQuality() {
        val player = playerProvider() ?: return
        if (player.playbackState != Player.STATE_READY) return
        if (state.currentEpisodes().getOrNull(state.episodeIndex) == null) return
        val active = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
        resolveCurrentVideoQuality()?.let {
            rememberQuality(active.episode.url, it.copy(latencyMs = state.currentStreamLatencyMs))
            state.routeQualities[active.resolutionKey] = state.sourceQualities.getValue(active.episode.url)
            state.qualityTargets = (state.qualityTargets + active).associateBy { target -> target.resolutionKey }.values.toList()
            state.offlineRequest?.let { offline ->
                OfflineDownloads.saveResolvedResolution(appContext, offline.id, it.width, it.height)
            }
        }
    }

    /**
     * READY 后统一的当前画面解析：等待新 VideoSize 的宽限期到期时，同尺寸切集也能回退到
     * 解码 videoFormat/唯一选中轨道；离线回填也复用这条路径，而不是只在菜单渲染时触发。
     */
    fun resolveCurrentVideoQuality(): PlaybackQuality? {
        val player = playerProvider() ?: return null
        if (player.playbackState != Player.STATE_READY) return null
        if (state.awaitingMediaVideo) {
            val waited = SystemClock.elapsedRealtime() - state.awaitingMediaSince
            if (waited < PlayerState.MEDIA_VIDEO_GRACE_MS) {
                scheduleGraceRefresh()
                return null
            }
            state.awaitingMediaVideo = false
        }
        return PlaybackQualityProbe.currentVideoQuality(player, includeRenderedSize = state.videoSizeTrusted)
    }

    private fun scheduleGraceRefresh() {
        if (state.graceRefreshScheduled) return
        state.graceRefreshScheduled = true
        val waited = SystemClock.elapsedRealtime() - state.awaitingMediaSince
        val delayMs = (PlayerState.MEDIA_VIDEO_GRACE_MS - waited).coerceAtLeast(0L) + 50L
        val runnable = Runnable {
            state.graceRefreshScheduled = false
            graceRefreshRunnable = null
            val act = activityRef.get() ?: return@Runnable
            if (act.isDestroyed || act.isFinishing) return@Runnable
            rememberCurrentQuality()
            state.updateSourceMenu?.invoke()
        }
        graceRefreshRunnable?.let(binding.playerView::removeCallbacks)
        graceRefreshRunnable = runnable
        binding.playerView.postDelayed(runnable, delayMs)
    }

    fun knownQuality(target: PlaybackTarget?): PlaybackQuality? = target?.let {
        state.sourceQualities[it.episode.url] ?: state.routeQualities[it.resolutionKey]
    }

    fun checkBetterSource(forMenu: Boolean = false, choice: MenuProbeChoice? = null) {
        val player = playerProvider() ?: return
        if (state.offlineRequest != null || state.currentEpisodes().getOrNull(state.episodeIndex) == null ||
            state.inBackground || isInPip() || state.interruptedByCast != null || CastManager.busy
        ) return
        if (forMenu) {
            checkMenuSources(PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex), choice)
            return
        }
        if (qualityProbeJob?.isActive == true || state.qualityChecked || !canUpgradeSource() || PlaybackQualityProbe.read(player) == null) return
        if (state.detail.lines.size <= 1 && state.group.sources.size <= 1 &&
            (!state.detail.movie.directLines.isNullOrEmpty() || Prefs.enabledSources().size <= 1)
        ) return
        val original = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
        if (state.scannedFor == original && (!forMenu || SystemClock.elapsedRealtime() - state.qualityScannedAt < 8_000L)) return
        qualityProbeJob = scope.launch(start = CoroutineStart.LAZY) {
            try {
                if (!forMenu) {
                    delay(3_500)
                    var waited = 0
                    while (isMainPlayerStarving() && waited < 15) {
                        delay(400)
                        waited++
                    }
                    // 弱网下等待超时主播放仍处于饥饿态：直接跳过本轮自动探源，等缓冲恢复后再探。
                    if (isMainPlayerStarving()) {
                        state.qualityProbeDeferredByWeakNet = true
                        return@launch
                    }
                }
                onPreloadOtherSources()
                onJoinSourcePreload()
                if (state.detail !== original.detail || state.lineIndex != original.lineIndex || state.episodeIndex != original.episodeIndex) return@launch
                val enabled = (Prefs.enabledSources() + Prefs.enabledSportsSources()).associateBy { it.key }
                val sources = state.group.sources.filter {
                    it.sourceKey != original.detail.movie.sourceKey &&
                        enabled[it.sourceKey]?.api?.trim()?.trimEnd('/') == it.sourceApi.trim().trimEnd('/')
                }.sortedBy { Prefs.sourceLatencyMs(it.sourceKey) ?: Long.MAX_VALUE }
                rememberCurrentQuality()
                val resolved = state.sourceQualities.filterValues {
                    (it.durationMs > 0 || state.manualSourceSelected) && it.latencyMs > 0L
                }.keys.toSet()
                val completed = PlaybackQualityProbe.scan(
                    appContext, original, sources, resolved,
                    onTargets = { found ->
                        state.qualityTargets = (state.qualityTargets + found).associateBy { target -> target.resolutionKey }.values.toList()
                        found.forEach { target ->
                            state.sourceQualities[target.episode.url]?.let { state.routeQualities[target.resolutionKey] = it }
                        }
                        state.updateSourceMenu?.invoke()
                    },
                    onQuality = { url, quality -> rememberQuality(url, quality); state.updateSourceMenu?.invoke() },
                    shouldPause = { !forMenu && isMainPlayerStarving() },
                    onFailed = { _ -> state.updateSourceMenu?.invoke() }
                )
                if (completed) {
                    state.scannedFor = original
                    state.qualityScannedAt = SystemClock.elapsedRealtime()
                    state.qualityProbeDeferredByWeakNet = false
                } else if (!forMenu) {
                    state.qualityProbeDeferredByWeakNet = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 探测失败时由当前视频继续播放。
            } finally {
                if (qualityProbeJob === coroutineContext[Job]) qualityProbeJob = null
                state.updateSourceMenu?.invoke()
            }
        }
        qualityProbeJob?.start()
        state.updateSourceMenu?.invoke()
    }

    private var explicitRetest = false

    private fun checkMenuSources(original: PlaybackTarget, choice: MenuProbeChoice?) {
        val same = menuProbeFor == original
        val running = qualityProbeForMenu && qualityProbeJob?.isActive == true && same
        if (running && (choice == null || explicitRetest)) return
        if (choice == null && same && SystemClock.elapsedRealtime() - menuProbeAt < 3_000L) return
        val enabled = (Prefs.enabledSources() + Prefs.enabledSportsSources()).associateBy { it.key }
        val candidates = state.group.sources.filter {
            it.sourceKey != original.detail.movie.sourceKey &&
                enabled[it.sourceKey]?.api?.trim()?.trimEnd('/') == it.sourceApi.trim().trimEnd('/')
        }.sortedBy { Prefs.sourceLatencyMs(it.sourceKey) ?: Long.MAX_VALUE }
        val selected = choice?.source
        if (selected != null && candidates.none { it.sameRecord(selected) }) {
            activityRef.get()?.toast("该片源已停用或地址已变更")
            return
        }
        val single = choice != null && choice != MenuProbeChoice.all
        // A user-initiated single check bypasses the reopen debounce and retains unrelated results.
        // If the automatic queue is busy, only unfinished entries resume behind the requested item.
        val lines = if (single) {
            val pending = if (running) state.menuProbeTargets.filter {
                state.menuProbeLines[it.episode.url]?.stage?.pending == true &&
                    (selected == null || !it.detail.movie.sameRecord(selected))
            } else emptyList()
            listOfNotNull(choice?.line) + pending
        } else null
        val sources = if (single) {
            val rest = if (running) candidates.filter {
                state.menuProbeSources[it.uid]?.pending == true && it.uid != selected?.uid
            } else emptyList()
            listOfNotNull(selected) + rest
        } else candidates
        val previousJob = qualityProbeJob
        previousJob?.cancel()
        menuProbeFor = original
        menuProbeAt = SystemClock.elapsedRealtime()
        qualityProbeForMenu = true
        explicitRetest = choice != null
        if (!single) {
            state.menuProbeTargets = emptyList()
            state.menuProbeLines.clear()
            state.menuProbeSources.clear()
        } else if (selected != null) {
            state.menuProbeTargets = state.menuProbeTargets.filterNot { it.detail.movie.sameRecord(selected) }
            state.menuProbeSources.remove(selected.uid)
        }
        qualityProbeJob = scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]
            fun isCurrent(): Boolean = qualityProbeJob === job && job?.isActive == true && state.detail === original.detail &&
                state.lineIndex == original.lineIndex && state.episodeIndex == original.episodeIndex
            try {
                previousJob?.join()
                if (!isCurrent()) return@launch
                PlaybackMenuProbe.scan(
                    original, sources,
                    // A fully cached short clip or a completely buffered ending is not starving.
                    shouldPause = {
                        val player = playerProvider()
                        isMainPlayerStarving() && !(player?.playbackState == Player.STATE_READY &&
                            player.duration > 0 && player.bufferedPosition >= player.duration)
                    },
                    initialLines = lines, sourceFirst = selected != null,
                    load = { source ->
                        // For an explicit retry of a configured CMS record, fetch its latest episode URLs.
                        val fresh = (choice == MenuProbeChoice.all || selected?.uid == source.uid) &&
                            source.vodId.isNotBlank() && source.sourceApi.isNotBlank()
                        com.yuanyuan.movie.data.CmsApi.detail(if (fresh) source.copy(directLines = null) else source)
                    },
                    onTargets = { found -> if (isCurrent()) {
                        state.menuProbeTargets = (state.menuProbeTargets + found).distinctBy { it.resolutionKey }
                        state.updateSourceMenu?.invoke()
                    } },
                    onSource = { key, stage -> if (isCurrent()) {
                        state.menuProbeSources[key] = stage
                        state.updateSourceMenu?.invoke()
                    } },
                    onLine = { url, report -> if (isCurrent()) {
                        state.menuProbeLines[url] = report
                        state.updateSourceMenu?.invoke()
                    } }
                )
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // A diagnostic failure is not a playback failure.
            } finally {
                if (qualityProbeJob === job) {
                    qualityProbeJob = null
                    qualityProbeForMenu = false
                    explicitRetest = false
                    state.updateSourceMenu?.invoke()
                }
            }
        }
        qualityProbeJob?.start()
        state.updateSourceMenu?.invoke()
    }

    fun isRetesting(): Boolean = explicitRetest && qualityProbeJob?.isActive == true

    fun cancelQualityProbe() {
        qualityProbeJob?.cancel()
        menuProbeFor = null
        state.menuProbeTargets = emptyList()
        state.menuProbeLines.clear()
        state.menuProbeSources.clear()
    }

    fun release() {
        cancelQualityProbe()
        graceRefreshRunnable?.let(binding.playerView::removeCallbacks)
        graceRefreshRunnable = null
        state.graceRefreshScheduled = false
        state.updateSourceMenu = null
    }
}
