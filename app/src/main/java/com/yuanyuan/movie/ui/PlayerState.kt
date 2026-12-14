package com.yuanyuan.movie.ui

import android.view.KeyEvent
import androidx.core.graphics.Insets
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.offline.DownloadRequest
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/** 播放器各子控制器共享的状态容器与纯数据定义。 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerState {
    companion object {
        const val MEDIA_VIDEO_GRACE_MS = 1_200L
        const val FAILED_SOURCE_COOLDOWN_MS = 5 * 60_000L
        const val STUTTER_PROBE_COOLDOWN_MS = 90_000L
        const val MAX_UNVERIFIED_FALLBACKS = 2

        fun formatTime(ms: Long): String {
            val totalSeconds = ms.coerceAtLeast(0L) / 1000L
            val hours = totalSeconds / 3600
            val minutes = (totalSeconds % 3600) / 60
            val seconds = totalSeconds % 60
            return if (hours > 0) {
                String.format(Locale.CHINA, "%d:%02d:%02d", hours, minutes, seconds)
            } else {
                String.format(Locale.CHINA, "%02d:%02d", minutes, seconds)
            }
        }

        fun formatSpeed(speed: Float): String =
            if (speed == speed.toInt().toFloat()) "${speed.toInt()}.0x" else "${speed}x"
    }

    data class LocalCastPlayback(val item: MediaItem?, val wasPlaying: Boolean, val seekable: Boolean)

    data class SavedPositionSnapshot(
        val targetKey: String,
        val episodeIndex: Int,
        val episodeName: String,
        val lineName: String,
        val positionMs: Long,
        val durationMs: Long
    )

    enum class StutterProbeReason { STUTTER, SLOW_BUFFERING }

    data class CandidateProbeResult(
        val verified: PlaybackTarget? = null,
        val unverifiedFallback: PlaybackTarget? = null,
        val definitelyDead: Boolean = false
    )

    data class SourceProbeBatchResult(
        val verified: PlaybackTarget?,
        val unverifiedFallbacks: List<PlaybackTarget>,
        val deadOrUnavailableKeys: Set<String>,
        val definitelyDeadKeys: Set<String>
    )

    data class SourceOption(val label: String, val retest: MenuProbeChoice? = null, val action: () -> Unit)

    var detail: MovieDetail = MovieDetail()
    var group: MovieGroup = MovieGroup()
    var offlineRequest: DownloadRequest? = null
    var lineIndex: Int = 0
    var episodeIndex: Int = 0
    var episodeDescending: Boolean = false

    // 投屏衔接状态
    var interruptedByCast: LocalCastPlayback? = null
    var castPlaying: Boolean = true
    var awaitingCastResumeConfirm: Boolean = false
    var castStopUnconfirmedPositionMs: Long? = null
    var castStopUnconfirmedMessage: String? = null

    // 进度保存去重快照
    var lastSavedSnapshot: SavedPositionSnapshot? = null

    // 全屏、锁屏、倍速、跳过片头片尾、定时暂停、安全区
    var fullscreen: Boolean = false
    var remoteOpeningKey: Int = KeyEvent.KEYCODE_UNKNOWN
    var speedBeforeBoost: Float? = null
    var gestureSpeed: Float? = null
    val selectedSpeed: Float get() = gestureSpeed ?: Prefs.playSpeed
    var scaleMode: PlayerDisplayMode = PlayerDisplayMode.FIT
    var locked: Boolean = false
    var manualOrientation: Int? = null
    var stopAtEpisodeEnd: Boolean = false
    var sleepDeadline: Long = 0L
    var skipIntroSeconds: Int = 0
    var skipOutroSeconds: Int = 0
    var introPending: Boolean = false
    var outroHandled: Boolean = false
    var pipRequested: Boolean = false
    var systemBottomInset: Int = 0
    var safeLeft: Int = 0
    var safeRight: Int = 0
    var safeTop: Int = 0
    var playerInsets: Insets = Insets.NONE
    var videoWidth: Int = 0
    var videoHeight: Int = 0

    // 画质探测与卡顿检测状态
    var qualityChecked: Boolean = false
    var qualityProbeDeferredByWeakNet: Boolean = false
    var scannedFor: PlaybackTarget? = null
    var qualityScannedAt: Long = 0L
    var qualityTargets: List<PlaybackTarget> = emptyList()
    var menuProbeTargets: List<PlaybackTarget> = emptyList()
    val menuProbeLines = HashMap<String, MenuProbeReport>()
    val menuProbeSources = HashMap<String, MenuProbeStage>()
    val sourceQualities = HashMap<String, PlaybackQuality>()
    val routeQualities = HashMap<List<Any>, PlaybackQuality>()
    val failedProbeUrls: MutableSet<String> = ConcurrentHashMap.newKeySet()
    val stutterTracker = PlaybackStutterTracker()
    var currentPrepareStartedAt: Long = 0L
    var currentStreamLatencyMs: Long = 0L
    var updateSourceMenu: (() -> Unit)? = null
    var currentVideoResolution: String? = null
    var awaitingMediaVideo: Boolean = false
    var awaitingMediaSince: Long = 0L
    var videoSizeTrusted: Boolean = false
    var graceRefreshScheduled: Boolean = false

    // 换源与失败回退状态
    var manualSourceSelected: Boolean = false
    var sourceBeforeUpgrade: PlaybackTarget? = null
    var sourceBeforeStutterSwitch: PlaybackTarget? = null
    var lastPlayableTarget: PlaybackTarget? = null
    var hasPlayedCurrentTarget: Boolean = false
    var restoredPlayableInCycle: Boolean = false
    var unverifiedFallbackCount: Int = 0
    var stutterProbeReason: StutterProbeReason? = null
    var stutterProbeCooldownUntil: Long = 0L
    var pendingSwitchToast: String? = null

    val sessionFailedSources = HashMap<String, Long>()
    val triedLines = mutableSetOf<Int>()
    val triedSources = mutableSetOf<String>()
    var switchingSource: Boolean = false
    var recoveryRevision: Int = 0
    var recovering: Boolean = false
    var playbackFailed: Boolean = false
    var playbackErrorMessage: String? = null
    var inBackground: Boolean = false
    var recoveryPosition: Long = 0L
    var recoveryEpisode: Int = 0
    var recoveryName: String = ""
    var recoveryTarget: PlaybackTarget? = null
    var searchedRecoverySources: Boolean = false
    var recoveryAutoPlay: Boolean = true

    fun currentEpisodes(): List<Episode> = detail.lines.getOrNull(lineIndex)?.episodes.orEmpty()
}
