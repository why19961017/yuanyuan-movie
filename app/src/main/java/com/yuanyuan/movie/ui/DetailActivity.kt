package com.yuanyuan.movie.ui

import android.graphics.Color
import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withResumed
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.ActivityDetailBinding
import kotlinx.coroutines.launch
import java.util.Locale

class DetailActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_GROUP = "group"
        const val EXTRA_RESUME = "resume_playback"
    }

    private val viewModel: DetailViewModel by viewModels()
    private lateinit var binding: ActivityDetailBinding
    private var returningFromPlayer = false
    private var lightStatusBarApplied = false
    private var lastPosterSignature: String? = null
    private var lastAutoResumeTick = 0L
    private var lastResumeNotFoundTick = 0L
    private var similarRendered: List<MovieGroup>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        installPageReturn()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = appBarStyle()
        )
        binding = ActivityDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val raw = intent.getStringExtra(EXTRA_GROUP).orEmpty()
        val parsedGroup = runCatching { Json.gson.fromJson(raw, MovieGroup::class.java) }
            .getOrNull()?.withMatchingSources() ?: MovieGroup()
        if (parsedGroup.movie.name.isBlank()) {
            finish()
            return
        }
        val resumeFromIntent = savedInstanceState?.getBoolean(EXTRA_RESUME)
            ?: intent.getBooleanExtra(EXTRA_RESUME, false)

        lastAutoResumeTick = viewModel.uiState.value.autoResumeReadyTick
        lastResumeNotFoundTick = viewModel.uiState.value.resumeNotFoundTick

        applyInsets()
        setupScrollEffects()
        setupListeners()
        viewModel.initialize(parsedGroup, resumeFromIntent)
        renderState(viewModel.uiState.value)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect(::renderState)
            }
        }
        if (isTelevision()) binding.btnPlay.requestFocus()
    }

    private fun setupListeners() {
        val cream = isCreamTheme()
        binding.topBar.apply {
            if (cream) outlineProvider = null
            applePress(pressedScale = 0.90f)
            setOnClickListener { finish() }
        }
        binding.btnPlay.apply {
            if (cream) outlineProvider = null
            applePress(pressedScale = 0.96f)
            setOnClickListener { play(viewModel.uiState.value.episodeIndex) }
        }
        binding.btnCacheOffline.apply {
            applePress()
            tvFocus()
            setOnClickListener {
                val state = viewModel.uiState.value
                val ready = state.detail
                if (ready == null) toast("正在加载剧集，请稍候")
                else showOfflineDownloadPicker(ready, state.group, state.lineIndex, state.episodeIndex)
            }
        }
        binding.btnFav.apply {
            if (cream) outlineProvider = null
            applePress(pressedScale = 0.90f)
            setOnClickListener { toggleFavorite() }
        }
        binding.sourceRow.apply {
            applePress(pressedScale = 0.97f)
            setOnClickListener { showSourcePicker() }
        }
        binding.btnExpand.setOnClickListener { toggleExpand() }
        binding.btnExpand.tvFocus()
        binding.btnEpisodeOrder.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener { viewModel.toggleEpisodeOrder() }
        }
    }

    override fun finish() {
        if (isFinishing || isDestroyed) return
        super.finish()
        configureBackTransition(afterFinish = true)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean(EXTRA_RESUME, viewModel.uiState.value.resumeRequested)
        super.onSaveInstanceState(outState)
    }

    override fun onResume() {
        super.onResume()
        if (!returningFromPlayer) return
        returningFromPlayer = false
        viewModel.onReturnFromPlayer()
    }

    override fun onDestroy() {
        if (::binding.isInitialized) {
            Posters.cancel(binding.backdrop)
            Posters.cancel(binding.posterCard)
        }
        super.onDestroy()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.topBar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val tvSafe = televisionInsets()
            binding.root.setPadding(bars.left + tvSafe.left, tvSafe.top, bars.right + tvSafe.right, bars.bottom + tvSafe.bottom)
            val params = v.layoutParams as ViewGroup.MarginLayoutParams
            params.topMargin = dp(12) + bars.top
            v.layoutParams = params
            val stickyLp = binding.stickyTopBar.layoutParams
            stickyLp.height = dp(64) + bars.top
            binding.stickyTopBar.layoutParams = stickyLp
            binding.stickyTopBar.setPadding(0, bars.top, 0, 0)
            insets
        }
    }

    private fun setupScrollEffects() {
        binding.stickyTopBar.cornerRadiusDp = 0f
        binding.stickyTopBar.attachBlurSource(binding.detailScrollView)
        binding.detailScrollView.setOnScrollChangeListener(NestedScrollView.OnScrollChangeListener { _, _, scrollY, _, _ ->
            // Apple TV+ 背景视差 + 微缩放
            binding.backdrop.translationY = scrollY * 0.42f
            val zoom = 1f + (scrollY / 2000f).coerceIn(0f, 0.08f)
            binding.backdrop.scaleX = zoom
            binding.backdrop.scaleY = zoom

            val progress = ((scrollY - dp(190)).toFloat() / dp(84)).coerceIn(0f, 1f)
            binding.stickyTopBar.alpha = progress
            binding.tvStickyTitle.translationY = (1f - progress) * dp(8)
            // 浅色主题（液态玻璃 / 奶油白）吸顶顶栏出现时切为深色状态栏图标，防止浅底白字看不见时间与电量。
            val shouldLight = isLightTheme() && progress >= 0.5f
            if (shouldLight != lightStatusBarApplied) {
                lightStatusBarApplied = shouldLight
                WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars = shouldLight
            }
        })
    }

    private fun orderedPosterCandidates(state: DetailUiState): List<String> = buildList {
        state.entryPosterUrl.takeIf { it.isNotBlank() }?.let(::add)
        CmsApi.posterCandidates(state.group).forEach { u ->
            if (u.isNotBlank() && u !in this) add(u)
        }
        state.currentMovie.pic.trim().takeIf { it.isNotBlank() && it !in this }?.let(::add)
    }

    private fun renderState(state: DetailUiState) {
        if (state.currentMovie.name.isBlank() && state.group.movie.name.isBlank()) return
        renderHeader(state)
        renderSourceCount(state)
        binding.tvDesc.maxLines = if (state.expanded) Int.MAX_VALUE else 3

        val ready = state.detail
        if (ready == null) {
            binding.episodeBox.removeAllViews()
            binding.lineRow.removeAllViews()
            binding.btnEpisodeOrder.isVisible = false
            binding.episodeRangeScroll.isVisible = false
            binding.tvDesc.text = ""
            binding.btnExpand.isVisible = false
            if (state.loadingDetail) {
                binding.tvEpisodeCount.text = state.loadingStatusText
                binding.tvPlayLabel.text = "加载选集…"
                binding.btnPlay.isEnabled = false
                binding.btnPlay.alpha = 0.6f
            } else if (state.detailFailed) {
                binding.tvPlayLabel.text = "重试加载"
                binding.tvEpisodeCount.text = state.loadingStatusText
                binding.btnPlay.isEnabled = true
                binding.btnPlay.alpha = 1f
            }
        } else {
            binding.btnPlay.isEnabled = true
            binding.btnPlay.alpha = 1f
            renderDetail(state, ready)
        }

        if (state.similarGroups.isNotEmpty() && similarRendered !== state.similarGroups) {
            similarRendered = state.similarGroups
            binding.similarSection.isVisible = true
            binding.similarList.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
            binding.similarList.adapter = PosterAdapter(state.similarGroups, false) { Nav.openDetail(this, it) }
        }

        if (state.autoResumeReadyTick != lastAutoResumeTick) {
            lastAutoResumeTick = state.autoResumeReadyTick
            lifecycleScope.launch {
                lifecycle.withResumed {
                    val latest = viewModel.uiState.value
                    if (latest.resumeRequested && !isFinishing) {
                        viewModel.consumeResumeRequest()
                        play(latest.episodeIndex)
                        finish()
                    }
                }
            }
        }
        if (state.resumeNotFoundTick != lastResumeNotFoundTick) {
            lastResumeNotFoundTick = state.resumeNotFoundTick
            toast("暂时无法定位上次观看的剧集，请重新选集")
        }
    }

    private fun renderHeader(state: DetailUiState) {
        val currentMovie = state.currentMovie
        val candidates = orderedPosterCandidates(state)
        val primaryPoster = when {
            state.entryPosterUrl.isNotBlank() &&
                CmsApi.posterPriority(state.entryPosterUrl) >= CmsApi.posterPriority(currentMovie.pic) -> state.entryPosterUrl
            CmsApi.posterPriority(currentMovie.pic) >= CmsApi.posterPriority(candidates.firstOrNull().orEmpty()) ->
                currentMovie.pic
            else -> candidates.firstOrNull().orEmpty().ifBlank { currentMovie.pic }
        }
        val posterSig = "$primaryPoster|${candidates.joinToString(",")}|${currentMovie.name}"
        if (lastPosterSignature != posterSig) {
            lastPosterSignature = posterSig
            Posters.loadBlurred(binding.backdrop, primaryPoster, fallbackUrls = candidates, fallbackText = currentMovie.name)
            Posters.load(binding.posterCard, primaryPoster, fallbackText = currentMovie.name, fallbackUrls = candidates)
        }
        binding.tvTag.text = currentMovie.type.ifBlank { "影视" }
        binding.tvTitle.text = currentMovie.name
        binding.tvStickyTitle.text = currentMovie.name
        binding.tvMeta.text = listOfNotNull(
            currentMovie.releaseYear?.toString(),
            currentMovie.area.takeIf { it.isNotBlank() },
            currentMovie.remarks.takeIf { it.isNotBlank() }
        ).joinToString(" · ").ifBlank { "暂无更多信息" }

        binding.ivFav.setImageResource(if (state.isFavorite) R.drawable.ic_heart_fill else R.drawable.ic_heart)
        binding.ivFav.tintAttr(if (state.isFavorite) R.attr.yyAccentText else R.attr.yyTextSecondary)
        binding.btnFav.contentDescription = if (state.isFavorite) "取消收藏" else "收藏"
    }

    private fun renderSourceCount(state: DetailUiState) {
        val suffix = when {
            state.enrichingSources && state.group.sources.size < Prefs.enabledSources().size -> " · 后台补全中"
            state.enrichFailed -> " · 补全失败"
            else -> ""
        }
        binding.tvSourceCount.text = "${state.group.sources.size} 个源可选$suffix"
    }

    private fun toggleFavorite() {
        val added = viewModel.toggleFavorite()
        if (added) {
            toast("已加入收藏")
            SparkleOverlay.burst(binding.btnFav, count = 16, radiusDp = 62f)
        } else {
            toast("已取消收藏")
        }
        binding.ivFav.appleHeartBurst()
    }

    private fun renderDetail(state: DetailUiState, d: MovieDetail) {
        binding.tvSource.text = "当前片源：${d.movie.sourceName}"
        renderLines(state, d)

        val lines = d.lines
        if (lines.isEmpty()) {
            binding.tvEpisodeCount.text = "暂无可用播放地址"
            binding.tvPlayLabel.text = "重试加载"
            binding.btnEpisodeOrder.isVisible = false
            binding.episodeRangeScroll.isVisible = false
            binding.episodeBox.removeAllViews()
            return
        }
        val lineIndex = state.lineIndex.takeIf { it in lines.indices } ?: 0
        val episodes = lines[lineIndex].episodes
        val friendlyLine = PlaybackFallback.friendlyLineName(
            d.movie.sourceName, lines[lineIndex].name, lineIndex, lines.size
        )
        binding.tvEpisodeCount.text = "全 ${episodes.size} 集 · $friendlyLine"
        val episodeIndex = state.episodeIndex.takeIf { it in episodes.indices } ?: 0
        binding.btnEpisodeOrder.isVisible = episodes.size > 1
        binding.btnEpisodeOrder.text = if (state.episodeDescending) "倒序 ⇅" else "正序 ⇅"
        binding.btnEpisodeOrder.setThemeBackground(if (state.episodeDescending) R.attr.yyBgChipAccent else R.attr.yyBgChip)
        binding.btnEpisodeOrder.setTextColor(themeColor(if (state.episodeDescending) R.attr.yyAccentText else R.attr.yyTextSecondary))
        val label = episodes.getOrNull(episodeIndex)?.name.orEmpty().ifBlank { "第${episodeIndex + 1}集" }
        val minTimeForLabel = if (episodes.size == 1) 5_000L else 60_000L
        val resumePos = state.history?.takeIf {
            it.episodeIn(lines[lineIndex]) == episodeIndex && !it.finished && it.position >= minTimeForLabel
        }?.position
        binding.tvPlayLabel.text = when {
            state.history?.episodeIn(lines[lineIndex]) == episodeIndex -> when {
                state.history.finished -> "重新播放 · $label"
                resumePos != null -> "继续观看 · $label ${formatResumeTime(resumePos)}"
                else -> "继续观看 · $label"
            }
            episodeIndex > 0 -> "播放 · $label"
            else -> "立即播放"
        }
        renderEpisodes(episodes, episodeIndex, state.episodeDescending, state.episodeChunk)

        binding.tvDesc.text = d.desc.ifBlank { "暂无简介" }
        binding.btnExpand.isVisible = d.desc.length > 70
        binding.btnExpand.text = if (state.expanded) "收起" else "展开全文"
    }

    private fun renderLines(state: DetailUiState, d: MovieDetail) {
        binding.lineRow.removeAllViews()
        if (d.lines.size <= 1) {
            binding.lineRow.isVisible = false
            return
        }
        binding.lineRow.isVisible = true
        val context = this
        d.lines.forEachIndexed { index, line ->
            val chip = TextView(context).apply {
                text = PlaybackFallback.friendlyLineName(d.movie.sourceName, line.name, index, d.lines.size)
                textSize = 12f
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(context.dp(12), 0, context.dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(30)
                ).apply { marginEnd = context.dp(8) }
                setTextColor(themeColor(if (index == state.lineIndex) R.attr.yyAccentText else R.attr.yyTextSecondary))
                setThemeBackground(if (index == state.lineIndex) R.attr.yyBgChipAccent else R.attr.yyBgChip)
                applePress(pressedScale = 0.93f)
                setOnClickListener { viewModel.selectLine(index) }
            }
            binding.lineRow.addView(chip)
        }
    }

    private fun renderEpisodes(episodes: List<Episode>, episodeIndex: Int, descending: Boolean, chunk: Int?) {
        EpisodeChips.renderChunked(
            binding.episodeBox,
            binding.episodeRangeScroll,
            binding.episodeRangeRow,
            episodes,
            episodeIndex,
            descending,
            chunk,
            onChunkSelect = { selected -> viewModel.selectEpisodeChunk(selected) },
            onSelect = ::play
        )
    }

    private fun play(index: Int) {
        if (returningFromPlayer || isFinishing) return
        val state = viewModel.uiState.value
        val d = state.detail ?: run {
            if (viewModel.isLoadingDetail()) toast("选集加载中，请稍候") else viewModel.loadDetail()
            return
        }
        if (!state.group.acceptsDetail(d.movie)) {
            viewModel.resetToPrimarySource()
            toast("片源匹配已更新，正在重新加载")
            return
        }
        val line = d.lines.getOrNull(state.lineIndex)
        if (line == null || line.episodes.isEmpty()) {
            viewModel.loadDetail()
            return
        }
        val playIndex = index.coerceIn(0, line.episodes.lastIndex)
        if (state.episodeIndex != playIndex) {
            viewModel.selectEpisodeIndex(playIndex)
        }
        returningFromPlayer = true
        Nav.openPlayer(this, d, state.group, state.lineIndex, playIndex)
    }

    private fun showSourcePicker() {
        val state = viewModel.uiState.value
        if (state.group.sources.size <= 1) {
            if (viewModel.isEnriching()) {
                toast("正在补全其他片源，请稍候")
            } else if (state.group.rank != null && Prefs.enabledSources().size > 1) {
                viewModel.enrichSources(retry = true)
                toast("正在重新查找其他片源")
            } else {
                toast("当前只有这一个片源")
            }
            return
        }
        val sources = state.group.sources
        val names = sources.map { src ->
            val active = src.sourceApi == state.currentMovie.sourceApi && src.vodId == state.currentMovie.vodId
            val latency = Prefs.sourceLatencyMs(src.sourceKey)?.let { ms ->
                if (ms >= 1000L) String.format(Locale.US, "%.1fs", ms / 1000.0) else "${ms}ms"
            }
            val parts = listOfNotNull(
                src.sourceName.ifBlank { src.sourceKey },
                src.remarks.ifBlank { "在线播放" },
                latency,
                if (active) "当前" else null
            )
            (if (active) "✓ " else "") + parts.joinToString(" · ")
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("切换片源")
            .setItems(names.toTypedArray()) { _, which ->
                val picked = sources[which]
                if (!viewModel.switchSource(picked)) {
                    toast("片源列表已更新，请重新选择")
                }
            }
            .create()
            .also {
                it.applyGlassWindow(this)
                it.show()
            }
    }

    private fun toggleExpand() {
        TransitionManager.beginDelayedTransition(
            binding.descCard,
            AutoTransition().apply {
                duration = 260
                interpolator = AppleMotion.EASE_OUT
            }
        )
        viewModel.toggleExpand()
    }

    private fun formatResumeTime(ms: Long): String {
        val totalSec = (ms / 1_000L).coerceAtLeast(0L)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}
