package com.yuanyuan.movie.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import kotlinx.coroutines.CoroutineScope
import java.lang.ref.WeakReference

/**
 * 清晰度探测与卡顿降级协调器：组合画质探测、择优升级与卡顿自动降级三个子模块。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerQualityController(
    activity: AppCompatActivity,
    scope: CoroutineScope,
    state: PlayerState,
    binding: ActivityPlayerBinding,
    playerProvider: () -> ExoPlayer?,
    isInPip: () -> Boolean,
    isOptionsShowing: () -> Boolean,
    isCastDialogShowing: () -> Boolean,
    onShowPlaybackStatus: (String, Boolean, Boolean) -> Unit,
    onPlayResolvedTarget: (PlaybackTarget, Long, Boolean) -> Unit,
    onPreloadOtherSources: () -> Unit,
    onJoinSourcePreload: suspend () -> Unit,
    onActiveFailedSources: () -> Set<String>,
    onProbeSourcesBatch: suspend (List<Movie>, PlaybackTarget?, Boolean) -> PlayerState.SourceProbeBatchResult,
    onBestTargetForSource: (Movie) -> PlaybackTarget?,
    onSortFallbackCandidates: (List<Movie>) -> List<Movie>
) {
    private val activityRef = WeakReference(activity)
    private val appContext = activity.applicationContext

    private val selector = PlayerQualitySelector(
        activityRef, state, binding, playerProvider, isInPip,
        isOptionsShowing, isCastDialogShowing, onActiveFailedSources,
        onCancelQualityProbe = { probeCoordinator.cancelQualityProbe() },
        onPlayResolvedTarget = onPlayResolvedTarget
    )

    private val probeCoordinator: PlayerQualityProbeCoordinator = PlayerQualityProbeCoordinator(
        activityRef, appContext, scope, state, binding, playerProvider, isInPip,
        canUpgradeSource = selector::canUpgradeSource,
        isMainPlayerStarving = { downgradeController.isMainPlayerStarving() },
        onPreloadOtherSources = onPreloadOtherSources,
        onJoinSourcePreload = onJoinSourcePreload
    )

    private val downgradeController: PlayerQualityDowngradeController = PlayerQualityDowngradeController(
        activityRef, scope, state, playerProvider, isInPip,
        knownQuality = probeCoordinator::knownQuality,
        pickFastKnownFallback = { active, excluded ->
            selector.pickFastKnownFallback(active, excluded, probeCoordinator::knownQuality)
        },
        onShowPlaybackStatus = onShowPlaybackStatus,
        onPlayResolvedTarget = onPlayResolvedTarget,
        onJoinSourcePreload = onJoinSourcePreload,
        onActiveFailedSources = onActiveFailedSources,
        onProbeSourcesBatch = onProbeSourcesBatch,
        onBestTargetForSource = onBestTargetForSource,
        onSortFallbackCandidates = onSortFallbackCandidates
    )

    fun canUpgradeSource(): Boolean = selector.canUpgradeSource()

    fun rememberQuality(url: String, quality: PlaybackQuality) = probeCoordinator.rememberQuality(url, quality)

    fun rememberCurrentQuality() = probeCoordinator.rememberCurrentQuality()

    fun resolveCurrentVideoQuality(): PlaybackQuality? = probeCoordinator.resolveCurrentVideoQuality()

    fun knownQuality(target: PlaybackTarget?): PlaybackQuality? = probeCoordinator.knownQuality(target)

    fun isMainPlayerStarving(): Boolean = downgradeController.isMainPlayerStarving()

    fun checkStutterTick() = downgradeController.checkStutterTick()

    fun handleFrequentStutter() = downgradeController.handleFrequentStutter()

    fun handleSlowBufferingOnWorkingSource() = downgradeController.handleSlowBufferingOnWorkingSource()

    fun checkBetterSource(forMenu: Boolean = false, choice: MenuProbeChoice? = null) = probeCoordinator.checkBetterSource(forMenu, choice)

    fun tryQualityUpgrade() = selector.tryQualityUpgrade()

    fun isRetesting(): Boolean = probeCoordinator.isRetesting()

    fun cancelQualityProbe() = probeCoordinator.cancelQualityProbe()

    fun cancelStutterProbe() = downgradeController.cancelStutterProbe()

    fun cancelAllProbes() {
        cancelQualityProbe()
        cancelStutterProbe()
    }

    fun release() {
        probeCoordinator.release()
        downgradeController.release()
        activityRef.clear()
    }
}
