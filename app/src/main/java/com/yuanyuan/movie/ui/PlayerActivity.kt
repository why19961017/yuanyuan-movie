package com.yuanyuan.movie.ui

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager.LayoutParams
import androidx.activity.SystemBarStyle
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.yuanyuan.movie.data.CastManager
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OpenFilms
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityPlayerBinding
import com.yuanyuan.movie.databinding.ViewPlayerActionRowBinding
import com.yuanyuan.movie.databinding.ViewPlayerScrubPreviewBinding
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_DETAIL = "detail"
        const val EXTRA_GROUP = "group"
        const val EXTRA_LINE = "line"
        const val EXTRA_EPISODE = "episode"
        const val EXTRA_OFFLINE_ID = "offline_id"
        private const val STATE_PLAYBACK_BRIGHTNESS = "playback_brightness"
        private const val STATE_GESTURE_SPEED = "gesture_speed"

        /** 记录各影片组最近成功起播的片源，供详情页返回时同步切到可用源与续播进度。 */
        private val lastWorkedSourceByGroup = ConcurrentHashMap<String, String>()

        fun lastWorkedSource(group: MovieGroup): String? =
            group.titleBucket.ifBlank { group.catalogKey }.takeIf { it.isNotBlank() }?.let(lastWorkedSourceByGroup::get)

        internal fun rememberWorkedSource(group: MovieGroup, sourceKey: String) {
            if (OpenFilms.owns(group.movie)) return
            val k = group.titleBucket.ifBlank { group.catalogKey }
            if (k.isNotBlank() && sourceKey.isNotBlank()) {
                lastWorkedSourceByGroup[k] = sourceKey
            }
        }

        /**
         * 遇到 HTTP 403/404/410/451 等明确拒收错误时零重试立即失败，将坏源切换等待从 11s 缩至 <0.5s；
         * 临时网络抖动最多快速重试 1 次。
         */
        internal class FastFailLoadErrorPolicy : DefaultLoadErrorHandlingPolicy(1) {
            override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                val err = loadErrorInfo.exception
                val httpErr = err as? HttpDataSource.InvalidResponseCodeException
                    ?: err.cause as? HttpDataSource.InvalidResponseCodeException
                if (httpErr != null && PlaybackFallback.isPermanentHttpFailure(httpErr.responseCode)) {
                    return C.TIME_UNSET
                }
                if (loadErrorInfo.errorCount > 1) return C.TIME_UNSET
                return super.getRetryDelayMsFor(loadErrorInfo).let { delay ->
                    if (delay == C.TIME_UNSET) C.TIME_UNSET else delay.coerceAtMost(1_200L)
                }
            }
        }

        /** 竖屏视频全屏时保持竖屏，横屏视频才转横屏。 */
        internal fun fullscreenOrientationFor(width: Int, height: Int): Int =
            if (width > 0 && height > width) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
            }
    }

    private val state = PlayerState()
    private val television by lazy { isTelevision() }
    private lateinit var binding: ActivityPlayerBinding
    private lateinit var playerView: AspectPlayerView
    private lateinit var player: ExoPlayer
    private var playerListener: Player.Listener? = null
    private var controllersInitialized = false

    private lateinit var progressMemory: PlayerProgressMemory
    private lateinit var scrubThumbController: PlayerScrubThumbController
    private lateinit var pipController: PlayerPipController
    private lateinit var gestureController: PlayerGestureController
    private lateinit var castController: PlayerCastController
    private lateinit var settingsController: PlayerSettingsController
    private lateinit var chromeController: PlayerChromeController
    private lateinit var lockController: PlayerLockController
    private lateinit var qualityController: PlayerQualityController
    private lateinit var sourceMenuController: PlayerSourceMenuController
    private lateinit var fallbackController: PlayerFallbackController

    override fun attachBaseContext(newBase: Context) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureBackTransition()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        savedInstanceState?.getFloat(STATE_PLAYBACK_BRIGHTNESS, LayoutParams.BRIGHTNESS_OVERRIDE_NONE)
            ?.takeIf { it >= 0f }
            ?.let { level ->
                window.attributes = window.attributes.apply { screenBrightness = level.coerceIn(0.02f, 1f) }
            }
        state.gestureSpeed = savedInstanceState?.getFloat(STATE_GESTURE_SPEED)
            ?.takeIf { it == 1f || it == PlayerGestureLayout.BOOST_SPEED }
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        state.detail = runCatching {
            Json.gson.fromJson(intent.getStringExtra(EXTRA_DETAIL), MovieDetail::class.java)
        }.getOrDefault(MovieDetail())
        state.group = runCatching {
            Json.gson.fromJson(intent.getStringExtra(EXTRA_GROUP), MovieGroup::class.java)
        }.getOrNull()?.withMatchingSources() ?: MovieGroup()
        state.lineIndex = intent.getIntExtra(EXTRA_LINE, 0)
        state.episodeIndex = intent.getIntExtra(EXTRA_EPISODE, 0)
        intent.getStringExtra(EXTRA_OFFLINE_ID)?.let { id ->
            state.offlineRequest = runCatching { OfflineDownloads.manager(this).downloadIndex.getDownload(id) }
                .getOrNull()?.takeIf { it.state == Download.STATE_COMPLETED }?.request
            if (state.offlineRequest == null) {
                toast("缓存尚未完成或已删除")
                finish()
                return
            }
        }

        if (state.detail.lines.isEmpty()) {
            toast("没有可播放的地址")
            finish()
            return
        }
        if (state.group.movie.name.isNotBlank() && !state.group.acceptsDetail(state.detail.movie)) {
            toast("片源与当前影片不一致，请重新选择")
            finish()
            return
        }

        bindViews()
        initPlayer()
        setupGestures()
        setupPlayerControls()
        state.triedLines.add(state.lineIndex)
        state.triedSources.add(state.detail.movie.sourceKey.ifBlank { state.group.movie.sourceKey })
        chromeController.updateHeader()
        chromeController.renderEpisodes()
        playEpisode(state.episodeIndex, resume = true)

        binding.btnBack.apply {
            setOnClickListener { chromeController.handleBack() }
            tvFocus()
        }
        binding.btnFullscreenExit.setOnClickListener { chromeController.handleBack() }
        binding.btnStretch.setOnClickListener { settingsController.showScaleModePicker() }
        state.scaleMode = PlayerDisplayMode.fromStored(Prefs.playerDisplayMode)
        settingsController.updateScaleButton()
        binding.btnFullscreen.apply {
            setOnClickListener { chromeController.setFullscreen(!state.fullscreen) }
            tvFocus()
        }
        binding.btnCast.apply {
            setOnClickListener { castController.showCastSheet() }
            tvFocus()
        }
        binding.btnCastChip.apply {
            setOnClickListener {
                if (state.awaitingCastResumeConfirm && CastManager.current == null) {
                    castController.resumeLocalAfterCastNow(state.castStopUnconfirmedPositionMs, forcePlay = true)
                } else {
                    castController.showCastSheet()
                }
            }
            applePress(pressedScale = 0.93f)
        }
        binding.btnSpeed.apply {
            setOnClickListener { settingsController.showSpeedPicker() }
            applePress(pressedScale = 0.93f)
        }
        binding.btnLine.apply {
            contentDescription = "播放源与线路"
            setOnClickListener { sourceMenuController.showSourcePicker() }
            applePress(pressedScale = 0.93f)
        }
        binding.btnCenterPlay.apply {
            setOnClickListener { togglePlayPause() }
            applePress(pressedScale = 0.90f)
        }

        onBackPressedDispatcher.addCallback(this) { chromeController.handleBack() }
        if (television) chromeController.setFullscreen(true)

        lifecycleScope.launch {
            var lastProgressSave = 0L
            while (isActive) {
                delay(1000)
                if (!controllersInitialized) continue
                settingsController.applySegmentSkip()
                qualityController.tryQualityUpgrade()
                qualityController.checkStutterTick()
                if (state.qualityProbeDeferredByWeakNet && state.hasPlayedCurrentTarget && !qualityController.isMainPlayerStarving()) {
                    state.qualityProbeDeferredByWeakNet = false
                    qualityController.checkBetterSource()
                }
                settingsController.updateSleepIndicator()
                if (SystemClock.elapsedRealtime() - lastProgressSave >= 4000) {
                    savePosition()
                    lastProgressSave = SystemClock.elapsedRealtime()
                }
            }
        }
    }

    private fun bindViews() {
        if (!::binding.isInitialized) {
            binding = ActivityPlayerBinding.inflate(layoutInflater)
            setContentView(binding.root)
        }
        if (controllersInitialized) {
            releaseControllers()
        }
        playerView = binding.playerView
        val playerRef = { if (::player.isInitialized) player else null }
        val scrubBinding = binding.playerView.findViewById<View>(R.id.scrubPreview)
            ?.let(ViewPlayerScrubPreviewBinding::bind)
        val actionRowBinding = binding.playerView.findViewById<View>(R.id.playerActionRow)
            ?.let(ViewPlayerActionRowBinding::bind)
        val bottomControls = actionRowBinding?.root?.parent as? View
        val exoProgress = binding.playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress)

        progressMemory = PlayerProgressMemory(this, state)
        scrubThumbController = PlayerScrubThumbController(
            context = this,
            scope = lifecycleScope,
            state = state,
            scrubBinding = scrubBinding,
            playerProvider = playerRef,
            isFinished = { isFinishing || isDestroyed },
            isInPip = ::inPictureInPicture,
            isMainPlayerStarving = { controllersInitialized && qualityController.isMainPlayerStarving() }
        )
        pipController = PlayerPipController(
            this, state, binding, playerRef,
            onUnlock = { lockController.setPlayerLocked(false) },
            onDismissOptions = { settingsController.dismissOptionsDialog() },
            onCancelGesture = { gestureController.cancelActiveGesture() },
            onUpdateKeepScreenOn = { chromeController.updateKeepScreenOn() },
            onHideGestureOverlay = { gestureController.hideGestureOverlayNow() },
            onUpdateVideoArea = { chromeController.updateVideoArea() },
            onUpdatePlayerChrome = { chromeController.updatePlayerChrome(it) },
            onShowPlaybackFailure = { chromeController.showPlaybackFailure() },
            onHoldUnconfirmedCastStop = { pos, msg -> castController.holdLocalAfterUnconfirmedCastStop(pos, msg) },
            onUpdatePlaybackStatus = { st -> chromeController.updatePlaybackStatus(st) { qualityController.cancelStutterProbe() } }
        )
        lockController = PlayerLockController(
            lifecycleScope, state, binding, ::inPictureInPicture,
            onUpdatePlayerChrome = { chromeController.updatePlayerChrome(it) }
        )
        gestureController = PlayerGestureController(
            this, lifecycleScope, state, binding, playerRef, ::inPictureInPicture,
            onUpdatePlayerChrome = { chromeController.updatePlayerChrome(it) },
            onToggleLockedControl = { lockController.toggleLockedControl() },
            onUpdateSpeedLabels = { chromeController.updateSpeedLabels() },
            onTogglePlayPause = ::togglePlayPause
        )
        castController = PlayerCastController(
            this, state, binding, television, playerRef,
            onCancelProbes = { qualityController.cancelAllProbes() },
            onSavePosition = ::savePosition,
            onResetRecovery = { fallbackController.resetRecovery() },
            onUpdateCenterPlay = { chromeController.updateCenterPlay() },
            onShowPlaybackStatus = { text, busy, actions -> chromeController.showPlaybackStatus(text, busy, actions) }
        )
        settingsController = PlayerSettingsController(
            this, lifecycleScope, state, binding, television, playerRef,
            { chromeController.playerWidth() }, { chromeController.playerHeight() }, ::inPictureInPicture,
            onApplySystemBars = { chromeController.applySystemBars() },
            onUpdateSpeedLabels = { chromeController.updateSpeedLabels() },
            onSelectEpisode = ::selectEpisode, onNextEpisode = ::nextEpisode, onSavePosition = ::savePosition
        )
        chromeController = PlayerChromeController(
            this, lifecycleScope, state, binding, actionRowBinding, bottomControls, exoProgress,
            television, playerRef,
            ::inPictureInPicture, { pipController.isSupported() },
            onCancelGesture = { gestureController.cancelActiveGesture() },
            onRelayoutOptions = { settingsController.relayoutOptionsDialog() },
            onShowSleepTimer = { settingsController.showSleepTimer() },
            onStartPip = { pipController.startPictureInPicture() },
            onShowCastSheet = { castController.showCastSheet() },
            onShowScaleModePicker = { settingsController.showScaleModePicker() },
            onOpenDownloadPicker = { settingsController.openDownloadPicker() },
            onShowPlayerOptions = { title, labels, choose -> settingsController.showPlayerOptions(title, labels, choose = choose) },
            onNextEpisode = ::nextEpisode, onPrevEpisode = ::prevEpisode,
            onShowSkipSettings = { settingsController.showSkipSettings() },
            onShowSourcePicker = { sourceMenuController.showSourcePicker() },
            onShowSpeedPicker = { settingsController.showSpeedPicker() },
            onShowEpisodePicker = { settingsController.showEpisodePicker() },
            onSelectEpisode = ::selectEpisode,
            onUpdateSleepIndicator = { settingsController.updateSleepIndicator() },
            onTogglePlayPause = ::togglePlayPause, onSavePosition = ::savePosition,
            onFallbackLine = { fallbackController.fallbackLine() },
            onRestoreRollbackTarget = { manual, reason -> fallbackController.restoreRollbackTarget(manual, reason) },
            onHandleSlowBufferingOnWorkingSource = { qualityController.handleSlowBufferingOnWorkingSource() },
            onBindScrubPreview = { scrubThumbController.bind(binding.playerView) },
            onRetryPlayback = {
                if (state.awaitingCastResumeConfirm) {
                    castController.resumeLocalAfterCastNow(state.castStopUnconfirmedPositionMs, forcePlay = true)
                } else {
                    val pos = if (state.recovering || state.playbackFailed) state.recoveryPosition else (playerRef()?.currentPosition ?: 0L)
                    state.sessionFailedSources.remove(state.detail.movie.sourceKey)
                    fallbackController.resetRecovery()
                    playEpisode(state.episodeIndex, resume = false, positionMs = pos)
                }
            },
            onNextSourceClick = {
                fallbackController.keepManualSource()
                val pos = if (state.recovering || state.playbackFailed) state.recoveryPosition else (playerRef()?.currentPosition ?: 0L)
                fallbackController.resetRecovery()
                fallbackController.beginRecovery()
                state.recoveryPosition = pos
                fallbackController.fallbackLine()
            },
            onSetPlayerLocked = { lockController.setPlayerLocked(it) }
        )
        qualityController = PlayerQualityController(
            this, lifecycleScope, state, binding, playerRef, ::inPictureInPicture,
            { settingsController.isOptionsShowing() }, { castController.isDialogShowing() },
            onShowPlaybackStatus = { text, busy, actions -> chromeController.showPlaybackStatus(text, busy, actions) },
            onPlayResolvedTarget = { target, pos, autoPlay -> fallbackController.playResolvedTarget(target, pos, autoPlay) },
            onPreloadOtherSources = { fallbackController.preloadOtherSources() },
            onJoinSourcePreload = { fallbackController.joinSourcePreload() },
            onActiveFailedSources = { fallbackController.activeFailedSources() },
            onProbeSourcesBatch = { batch, target, allowUnverified -> fallbackController.probeSourcesBatch(batch, target, allowUnverified) },
            onBestTargetForSource = { sourceMenuController.bestTargetForSource(it) },
            onSortFallbackCandidates = { sourceMenuController.sortFallbackCandidates(it) }
        )
        sourceMenuController = PlayerSourceMenuController(
            state, playerRef,
            knownQuality = { qualityController.knownQuality(it) },
            resolveCurrentVideoQuality = { qualityController.resolveCurrentVideoQuality() },
            isRetesting = { qualityController.isRetesting() },
            currentOptionsDialog = { settingsController.optionsDialog },
            onShowPlayerOptions = { title, labels, checked, action, choose -> settingsController.showPlayerOptions(title, labels, checked, action, choose) },
            onSelectLine = { fallbackController.selectLine(it) },
            onSelectSource = { fallbackController.selectSource(it) },
            onPreloadOtherSources = { fallbackController.preloadOtherSources() },
            onCheckBetterSourceForMenu = { qualityController.checkBetterSource(forMenu = true, choice = it) },
            onKeepManualSource = { fallbackController.keepManualSource() },
            onRestoreSourceBeforeUpgrade = { fallbackController.restoreSourceBeforeUpgrade(it) },
            onPlayResolvedTarget = { target, pos, autoPlay -> fallbackController.playResolvedTarget(target, pos, autoPlay) },
            onActiveFailedSources = { fallbackController.activeFailedSources() }
        )
        fallbackController = PlayerFallbackController(
            this, lifecycleScope, state, playerRef,
            onSavePosition = ::savePosition,
            onRememberCurrentQuality = { qualityController.rememberCurrentQuality() },
            onUpdateHeader = { chromeController.updateHeader() },
            onShowPlaybackStatus = { text, busy, actions -> chromeController.showPlaybackStatus(text, busy, actions) },
            onShowPlaybackFailure = { chromeController.showPlaybackFailure() },
            onPlayEpisode = ::playEpisode,
            onCancelQualityProbe = { qualityController.cancelQualityProbe() },
            onCancelStutterProbe = { qualityController.cancelStutterProbe() },
            onCancelBufferingJob = { chromeController.cancelBufferingJob() },
            onSortFallbackCandidates = { sourceMenuController.sortFallbackCandidates(it) }
        )
        controllersInitialized = true
        chromeController.bindLayoutAndInsets()
    }

    private fun initPlayer() {
        val created = PlayerEngine.create(
            context = this,
            state = state,
            onUpdatePlaybackStatus = { st -> chromeController.updatePlaybackStatus(st) { qualityController.cancelStutterProbe() } },
            onUpdateCenterPlay = { chromeController.updateCenterPlay() },
            onApplySegmentSkip = { settingsController.applySegmentSkip() },
            onSavePosition = ::savePosition,
            onUpdateSleepIndicator = { settingsController.updateSleepIndicator() },
            onPlayNextEpisode = { playEpisode(state.episodeIndex + 1, resume = false) },
            onHandlePlaybackError = { fallbackController.handlePlaybackError(it) },
            onCancelStutterProbe = { qualityController.cancelStutterProbe() },
            onToast = ::toast,
            onRememberCurrentQuality = { qualityController.rememberCurrentQuality() },
            onHandleFrequentStutter = { qualityController.handleFrequentStutter() },
            onCheckBetterSource = { qualityController.checkBetterSource() },
            onScheduleThumbnailPrewarm = { scrubThumbController.scheduleThumbnailPrewarm() },
            onUpdateKeepScreenOn = { chromeController.updateKeepScreenOn() },
            onApplyFullscreenLayout = { chromeController.applyFullscreenLayout() }
        )
        player = created.player
        playerListener = created.listener
        playerView.resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
        playerView.setControllerAnimationEnabled(false)
        if (television) playerView.controllerShowTimeoutMs = 8000
        playerView.player = player
        chromeController.updateCenterPlay()
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            chromeController.updatePlayerChrome(visibility == View.VISIBLE)
        })
    }

    private fun setupGestures() {
        gestureController.setupGestures()
    }

    private fun setupPlayerControls() {
        chromeController.setupControls()
    }

    private fun togglePlayPause() {
        if (!::player.isInitialized) return
        if (controllersInitialized && castController.togglePlayPauseIfCasting()) return
        if (player.playbackState == Player.STATE_ENDED) {
            player.seekTo(0L)
            player.play()
        } else if (player.playWhenReady) {
            player.pause()
        } else {
            player.play()
        }
    }

    private fun playEpisode(index: Int, resume: Boolean, positionMs: Long? = null, autoPlay: Boolean = true) {
        val episodes = state.currentEpisodes()
        val episode = episodes.getOrNull(index) ?: return
        gestureController.cancelActiveGesture()
        qualityController.cancelAllProbes()
        state.hasPlayedCurrentTarget = false
        if (state.awaitingCastResumeConfirm) {
            state.awaitingCastResumeConfirm = false
            state.castStopUnconfirmedPositionMs = null
            state.castStopUnconfirmedMessage = null
            state.interruptedByCast = null
            castController.updateCastChip()
        }
        scrubThumbController.reset()
        if (positionMs == null) {
            state.qualityChecked = false
            state.qualityProbeDeferredByWeakNet = false
            state.scannedFor = null
            state.qualityTargets = emptyList()
            state.sourceQualities.clear()
            state.routeQualities.clear()
            state.failedProbeUrls.clear()
            state.sourceBeforeUpgrade = null
            state.sourceBeforeStutterSwitch = null
            state.lastPlayableTarget = null
            state.restoredPlayableInCycle = false
            state.stutterProbeCooldownUntil = 0L
            fallbackController.resetRecovery()
        }
        state.stutterTracker.reset()
        state.currentStreamLatencyMs = 0L
        state.currentPrepareStartedAt = SystemClock.elapsedRealtime()
        chromeController.hideResumeHint()
        state.episodeIndex = index
        val skips = Prefs.skipTimes(state.detail.movie)
        state.skipIntroSeconds = skips.first
        state.skipOutroSeconds = skips.second
        state.outroHandled = false
        val offline = state.offlineRequest
        val resumedFromHistory = positionMs == null && resume && offline == null
        val startPosition = progressMemory.resolveStartPosition(index, resume, positionMs)
        // 仅在从观看历史恢复时提示，避免每次切集/换线路都弹。
        if (resumedFromHistory && startPosition > 5_000L) chromeController.showResumeHint(startPosition)
        state.introPending = startPosition == 0L
        state.currentVideoResolution = null
        state.awaitingMediaVideo = true
        state.awaitingMediaSince = SystemClock.elapsedRealtime()
        state.videoSizeTrusted = false
        state.videoWidth = 0
        state.videoHeight = 0
        player.setMediaItem(offline?.toMediaItem() ?: episode.mediaItem(), startPosition.coerceAtLeast(0L))
        player.prepare()
        player.playWhenReady = autoPlay && !state.inBackground
        player.setPlaybackSpeed(state.selectedSpeed)
        chromeController.updateEpisodeControls(index, episodes.size, episode.name)
        chromeController.renderEpisodes()
    }

    private fun nextEpisode() {
        if (state.episodeIndex + 1 >= state.currentEpisodes().size) {
            toast("已经是最后一集")
            return
        }
        savePosition()
        playEpisode(state.episodeIndex + 1, resume = false)
    }

    private fun prevEpisode() {
        if (state.episodeIndex <= 0) {
            toast("已经是第一集")
            return
        }
        savePosition()
        playEpisode(state.episodeIndex - 1, resume = false)
    }

    private fun selectEpisode(index: Int) {
        if (index == state.episodeIndex) return
        savePosition()
        playEpisode(index, resume = false)
    }

    private fun savePosition() {
        if (controllersInitialized && ::player.isInitialized) {
            progressMemory.savePosition(player)
        }
    }

    private fun inPictureInPicture(): Boolean = Build.VERSION.SDK_INT >= 26 && isInPictureInPictureMode

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (controllersInitialized && chromeController.dispatchKeyEvent(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
            configureBackTransition()
        }
        if (controllersInitialized) {
            pipController.onPictureInPictureModeChanged(isInPictureInPictureMode)
        } else {
            state.pipRequested = false
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (controllersInitialized) {
            gestureController.cancelActiveGesture()
            chromeController.updateVideoArea()
            chromeController.applySystemBars()
        }
    }

    /** 返回桌面、锁屏、切到别的 App 时 Activity 会进入不可见状态，主动暂停 ExoPlayer。 */
    private fun pauseForBackground() {
        if (!::player.isInitialized) return
        // 已经确认关闭时，生命周期暂停不应在离场画面唤醒 Media3 进度条。
        if (isFinishing && state.inBackground && !isChangingConfigurations && controllersInitialized) {
            playerView.controllerAutoShow = false
        }
        runCatching { player.pause() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val brightness = window.attributes.screenBrightness
        if (brightness >= 0f) outState.putFloat(STATE_PLAYBACK_BRIGHTNESS, brightness)
        state.gestureSpeed?.let { outState.putFloat(STATE_GESTURE_SPEED, it) }
    }

    override fun onResume() {
        super.onResume()
        state.inBackground = false
        if (controllersInitialized) {
            if (!CastManager.busy && !state.awaitingCastResumeConfirm) castController.resumeLocalAfterCast()
            castController.updateCastChip()
            chromeController.updateKeepScreenOn()
            chromeController.applySystemBars()
            chromeController.updatePlayerChrome(binding.playerView.isControllerFullyVisible)
            if (state.locked) lockController.showLockedControl()
            if (::player.isInitialized) qualityController.checkBetterSource()
        }
    }

    override fun finish() {
        if (isFinishing || isDestroyed) return
        super.finish()
        configureBackTransition(afterFinish = true)
    }

    override fun onPause() {
        state.inBackground = !inPictureInPicture() && !state.pipRequested
        if (controllersInitialized) {
            chromeController.updateKeepScreenOn()
            qualityController.cancelAllProbes()
            gestureController.cancelActiveGesture()
            lockController.onPauseHideLock()
        }
        // 配置变更（例如旋转）会短暂 onPause，不能误暂停；真正的后台/锁屏要暂停。
        if (!isChangingConfigurations && state.inBackground) pauseForBackground()
        super.onPause()
    }

    override fun onStop() {
        // 锁屏/返回桌面时部分机型只走 onStop，兜底再暂停一次。
        if (controllersInitialized) {
            qualityController.cancelAllProbes()
        }
        pauseForBackground()
        window.clearFlags(LayoutParams.FLAG_KEEP_SCREEN_ON)
        savePosition()
        super.onStop()
    }

    private fun releaseControllers() {
        if (!controllersInitialized) return
        castController.release()
        settingsController.release()
        chromeController.release()
        lockController.release()
        fallbackController.release()
        qualityController.release()
        gestureController.release()
        scrubThumbController.release()
        pipController.release()
        controllersInitialized = false
    }

    override fun onDestroy() {
        savePosition()
        releaseControllers()
        if (::player.isInitialized) {
            playerListener?.let(player::removeListener)
            playerListener = null
            player.release()
        }
        super.onDestroy()
    }
}
