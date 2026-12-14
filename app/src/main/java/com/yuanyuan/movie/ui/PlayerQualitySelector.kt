package com.yuanyuan.movie.ui

import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import java.lang.ref.WeakReference

/**
 * 画质择优与升级提示选择器：负责判断是否允许升级画质、挑选更高清或更流畅候选源，并执行无感切换与提示。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerQualitySelector(
    private val activityRef: WeakReference<AppCompatActivity>,
    private val state: PlayerState,
    private val binding: ActivityPlayerBinding,
    private val playerProvider: () -> ExoPlayer?,
    private val isInPip: () -> Boolean,
    private val isOptionsShowing: () -> Boolean,
    private val isCastDialogShowing: () -> Boolean,
    private val onActiveFailedSources: () -> Set<String>,
    private val onCancelQualityProbe: () -> Unit,
    private val onPlayResolvedTarget: (PlaybackTarget, Long, Boolean) -> Unit
) {
    fun canUpgradeSource(): Boolean {
        val act = activityRef.get() ?: return false
        val player = playerProvider() ?: return false
        return state.offlineRequest == null && !state.manualSourceSelected && !state.inBackground &&
            !state.pipRequested && !isInPip() && state.interruptedByCast == null && !CastManager.busy &&
            !act.isFinishing && !act.isDestroyed && !state.recovering && !state.switchingSource &&
            !state.playbackFailed && player.isPlaying
    }

    fun pickFastKnownFallback(
        active: PlaybackTarget,
        excludedSources: Set<String>,
        knownQuality: (PlaybackTarget) -> PlaybackQuality?
    ): QualityChoice? = state.qualityTargets.asSequence()
        .filter { it.detail.movie.sourceKey !in excludedSources && it.episode.url != active.episode.url && it.episode.url !in state.failedProbeUrls }
        .filter { state.group.acceptsDetail(it.detail.movie) }
        .filter { PlaybackQualityProbe.targetForLine(active, it.detail, it.lineIndex)?.episodeIndex == it.episodeIndex }
        .mapNotNull { target ->
            knownQuality(target)?.takeIf { it.fluencyTier != FluencyTier.SLOW }?.let { QualityChoice(target, it) }
        }
        .minWithOrNull(compareBy(PlaybackQuality.rankComparator) { it.quality })

    fun tryQualityUpgrade() {
        val player = playerProvider() ?: return
        if (state.qualityChecked || !canUpgradeSource() || isOptionsShowing() ||
            isCastDialogShowing() || binding.gestureOverlay.isVisible ||
            state.currentEpisodes().getOrNull(state.episodeIndex) == null
        ) return
        val current = PlaybackQualityProbe.playingQuality(player) ?: return
        val position = player.currentPosition
        if (state.sourceQualities.values.none { it.improves(current, position) }) return
        val active = PlaybackTarget(state.detail, state.lineIndex, state.episodeIndex)
        val failed = onActiveFailedSources()
        val better = state.qualityTargets.asSequence()
            .filter { it.episode.url != active.episode.url && it.detail.movie.sourceKey !in failed && state.group.acceptsDetail(it.detail.movie) }
            .filter {
                val target = PlaybackQualityProbe.targetForLine(active, it.detail, it.lineIndex)
                target?.episodeIndex == it.episodeIndex
            }
            .mapNotNull { target ->
                state.sourceQualities[target.episode.url]?.takeIf { it.improves(current, position) }
                    ?.let { QualityChoice(target, it) }
            }.minWithOrNull(compareBy(PlaybackQuality.rankComparator) { it.quality }) ?: return
        applyQualityUpgrade(active, better)
    }

    private fun applyQualityUpgrade(original: PlaybackTarget, better: QualityChoice) {
        val player = playerProvider() ?: return
        if (!canUpgradeSource() || isOptionsShowing() || isCastDialogShowing() ||
            binding.gestureOverlay.isVisible || state.detail !== original.detail ||
            state.lineIndex != original.lineIndex || state.episodeIndex != original.episodeIndex
        ) return
        val current = PlaybackQualityProbe.playingQuality(player) ?: return
        val position = player.currentPosition.coerceAtLeast(0L)
        if (!better.quality.improves(current, position)) return
        state.qualityChecked = true
        onCancelQualityProbe()
        state.sourceBeforeUpgrade = original
        onPlayResolvedTarget(better.target, position, player.playWhenReady)
        activityRef.get()?.toast("切换至更高清片源 · ${better.quality.resolution}")
    }
}
