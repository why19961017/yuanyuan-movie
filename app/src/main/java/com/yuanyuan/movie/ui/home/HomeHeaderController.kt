package com.yuanyuan.movie.ui.home

import android.animation.ValueAnimator
import android.content.Context
import android.text.TextUtils
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.imageview.ShapeableImageView
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.databinding.FragmentHomeBinding
import com.yuanyuan.movie.ui.AppTheme
import com.yuanyuan.movie.ui.AppleMotion
import com.yuanyuan.movie.ui.GlassBlurView
import com.yuanyuan.movie.ui.SkinManager
import com.yuanyuan.movie.ui.SparkleOverlay
import com.yuanyuan.movie.ui.applePress
import com.yuanyuan.movie.ui.dp
import com.yuanyuan.movie.ui.isCreamTheme
import com.yuanyuan.movie.ui.toast
import com.yuanyuan.movie.ui.tvFocus
import com.yuanyuan.movie.widget.AdaptiveGridView
import kotlin.math.abs

/**
 * 首页顶部悬浮区控制器：负责灵动双岛折叠动画、热词搜索胶囊轮播、
 * 列表顶部安全留白同步以及右上角旋涡长按换肤彩蛋。
 */
internal class HomeHeaderController(
    binding: FragmentHomeBinding,
    private val television: Boolean,
    private val isViewAttached: () -> Boolean,
    private val onScrollToTop: () -> Unit,
    private val onOpenSearchInput: () -> Unit,
    private val onOpenSearchKeyword: (String) -> Unit,
    private val onOpenProfileTab: () -> Unit,
    private val onThemeChanged: (nightChanged: Boolean) -> Unit
) {
    private val discoverList: AdaptiveGridView = binding.discoverList
    private val refresh: SwipeRefreshLayout = binding.refresh
    private val appContext: Context = binding.root.context.applicationContext
    private var contextRef: Context? = binding.root.context
    private var homeHeaderOverlay: View? = binding.homeHeaderOverlay
    private var homeTopFade: View? = binding.homeTopFade
    private var homeTopBar: View? = binding.homeTopBar
    private var homeBrandTitleGroup: View? = binding.homeBrandTitleGroup
    private var searchGlassCapsule: GlassBlurView? = binding.searchGlassCapsule
    private var searchBar: View? = binding.searchBar
    private var tvSearchHint: TextView? = binding.tvSearchHint
    private var btnSearchQuick: TextView? = binding.btnSearchQuick
    private var btnHomeProfile: View? = binding.btnProfile
    private var ivHomeSkinView: ShapeableImageView? = binding.ivHomeSkin

    private var vortexChargeRunnable: Runnable? = null
    private var vortexApplyRunnable: Runnable? = null
    private var headerSettleAnimator: ValueAnimator? = null
    private var headerCollapsePx = 0f
    private var baseSwirlAngle = 0f
    private var swirlTilt = 0f
    private var vortexCharging = false
    private val collapsedInset = binding.root.context.dp(56)
    private val quickLabel = binding.btnSearchQuick.contentDescription
    private val hintLayoutListener = View.OnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
        if (right - left != oldRight - oldLeft) renderHint()
    }
    private var hotHintKeywords: List<String> = emptyList()
    private var hotHintIndex = 0
    private var currentHotHintKeyword: String? = null

    private val headerLayoutListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
        val headerH = bottom - top
        if (headerH > 0 && (headerH != oldBottom - oldTop || discoverList.paddingTop != headerH)) {
            discoverList.post {
                if (!isViewAttached()) return@post
                if (discoverList.paddingTop != headerH) {
                    val wasAtTop = !discoverList.canScrollVertically(-1)
                    discoverList.setPadding(
                        discoverList.paddingLeft,
                        headerH,
                        discoverList.paddingRight,
                        discoverList.paddingBottom
                    )
                    val ctx = contextRef ?: appContext
                    refresh.setProgressViewOffset(false, headerH - ctx.dp(8), headerH + ctx.dp(44))
                    if (wasAtTop) discoverList.scrollToPosition(0)
                }
            }
        }
    }

    init {
        val ctx = binding.root.context
        searchGlassCapsule?.apply {
            cornerRadiusDp = 25f
            if (!ctx.isCreamTheme()) {
                attachBlurSource(discoverList)
            }
        }
        homeBrandTitleGroup?.apply {
            applePress(pressedScale = 0.96f)
            tvFocus()
            setOnClickListener {
                onScrollToTop()
                searchGlassCapsule?.let { cap ->
                    cap.triggerTouchRipple(cap.width * 0.28f, cap.height * 0.5f, strength = 0.72f)
                }
            }
        }
        homeHeaderOverlay?.addOnLayoutChangeListener(headerLayoutListener)
        if (!television) tvSearchHint?.addOnLayoutChangeListener(hintLayoutListener)
        searchBar?.apply {
            tvFocus()
            setOnTouchListener { _, ev ->
                val cap = searchGlassCapsule
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        if (cap != null) {
                            cap.focusCenterX = (ev.x / cap.width.coerceAtLeast(1)).coerceIn(0.1f, 0.9f)
                            cap.triggerTouchRipple(ev.x, ev.y, strength = 0.85f)
                            cap.animate().cancel()
                            cap.animate().scaleX(0.975f).scaleY(0.96f).setDuration(95)
                                .setInterpolator(AppleMotion.EASE_OUT).start()
                        }
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        cap?.animate()?.cancel()
                        cap?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(300)
                            ?.setInterpolator(AppleMotion.SPRING_SNAPPY)?.start()
                    }
                }
                false
            }
            setOnClickListener { onOpenSearchInput() }
        }
        btnSearchQuick?.apply {
            applePress(pressedScale = 0.92f)
            if (television) {
                // TV 端由外层 searchBar 统一承接 D-Pad 焦点，避免同一搜索胶囊内二次停顿。
                isFocusable = false
                isFocusableInTouchMode = false
            }
            setOnClickListener {
                searchGlassCapsule?.let { cap ->
                    cap.triggerTouchRipple(cap.width * 0.82f, cap.height * 0.5f, strength = 0.85f)
                }
                val hot = currentHotHintKeyword
                if (!hot.isNullOrBlank()) onOpenSearchKeyword(hot) else onOpenSearchInput()
            }
        }
        val profileBtn = btnHomeProfile
        val homeSkin = ivHomeSkinView
        if (profileBtn != null && homeSkin != null) {
            profileBtn.tvFocus()
            homeSkin.setImageResource(SkinManager.MAIN)
            setupProfileVortexEgg(profileBtn, homeSkin)
        }
    }

    fun applySwirlTilt(tx: Float) {
        // Tilt and scroll can arrive in either order within the same display frame.
        swirlTilt = if (AppleMotion.animationsEnabled()) tx * 16f else 0f
        if (!vortexCharging) ivHomeSkinView?.rotation = baseSwirlAngle + swirlTilt
    }

    fun onScrolled(dy: Int, canScrollUp: Boolean) {
        if (television) return
        val topBar = homeTopBar ?: return
        val maxCollapse = topBar.height.toFloat()
        if (maxCollapse <= 0f || dy == 0) return
        headerSettleAnimator?.cancel()
        headerSettleAnimator = null
        val next = if (!canScrollUp) 0f else (headerCollapsePx + dy).coerceIn(0f, maxCollapse)
        if (next == headerCollapsePx) return
        headerCollapsePx = next
        applyHeaderCollapse(topBar, maxCollapse)
    }

    fun onScrollIdle(canScrollUp: Boolean) {
        if (television) return
        val topBar = homeTopBar ?: return
        val maxCollapse = topBar.height.toFloat()
        if (maxCollapse <= 0f) return
        val atTop = !canScrollUp
        val target = if (atTop || headerCollapsePx < maxCollapse * 0.5f) 0f else maxCollapse
        headerSettleAnimator?.cancel()
        headerSettleAnimator = null
        val remaining = abs(target - headerCollapsePx)
        if (remaining == 0f) return
        if (remaining <= 1f || !AppleMotion.animationsEnabled()) {
            headerCollapsePx = target
            applyHeaderCollapse(topBar, maxCollapse)
            return
        }
        // One bounded, distance-aware finish; an interrupted drag starts at its visible position.
        headerSettleAnimator = ValueAnimator.ofFloat(headerCollapsePx, target).apply {
            duration = 110L + (180f * (remaining / maxCollapse).coerceAtMost(0.5f)).toLong()
            interpolator = AppleMotion.EASE_OUT
            addUpdateListener { anim ->
                headerCollapsePx = (anim.animatedValue as Float).coerceIn(0f, maxCollapse)
                applyHeaderCollapse(topBar, maxCollapse)
            }
            start()
        }
    }

    /** 无重排灵动双岛演变：标题渐隐上浮，液态玻璃搜索胶囊上移并平滑收窄，与悬浮旋涡露珠自然并排对齐。 */
    private fun applyHeaderCollapse(topBar: View, maxCollapse: Float) {
        val ctx = contextRef ?: appContext
        val p = (headerCollapsePx / maxCollapse).coerceIn(0f, 1f)
        homeTopFade?.alpha = p * 0.86f

        topBar.pivotX = 0f
        topBar.pivotY = topBar.height * 0.5f
        topBar.translationY = -p * maxCollapse * 0.52f
        topBar.alpha = (1f - p * 1.45f).coerceIn(0f, 1f)
        val titleScale = 1f - p * 0.08f
        topBar.scaleX = titleScale
        topBar.scaleY = titleScale
        homeBrandTitleGroup?.isClickable = p < 0.35f

        val capsuleShiftY = -p * (maxCollapse - ctx.dp(1))
        val rightInset = p * collapsedInset
        val motionEnabled = AppleMotion.animationsEnabled()
        searchGlassCapsule?.apply {
            translationY = capsuleShiftY
            trailingInsetPx = rightInset
            updateSearchMaterial(if (motionEnabled) p else 0f)
        }
        btnSearchQuick?.translationX = -rightInset

        baseSwirlAngle = if (motionEnabled) p * 90f else 0f
        if (!vortexCharging) ivHomeSkinView?.rotation = baseSwirlAngle + swirlTilt
        btnHomeProfile?.apply {
            val sc = 1f - p * 0.04f
            scaleX = sc
            scaleY = sc
            isClickable = true
        }
    }

    fun resetHeaderCollapse() {
        headerSettleAnimator?.cancel()
        headerCollapsePx = 0f
        baseSwirlAngle = 0f
        homeTopFade?.alpha = 0f
        homeTopBar?.apply {
            animate().cancel()
            translationY = 0f
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
        }
        searchGlassCapsule?.apply {
            animate().cancel()
            translationY = 0f
            trailingInsetPx = 0f
            updateSearchMaterial(0f)
            scaleX = 1f
            scaleY = 1f
        }
        btnSearchQuick?.translationX = 0f
        btnHomeProfile?.apply {
            scaleX = 1f
            scaleY = 1f
            isClickable = true
        }
        if (!vortexCharging) {
            ivHomeSkinView?.rotation = swirlTilt
        }
        homeBrandTitleGroup?.isClickable = true
    }

    fun updateHotHints(result: HomeFeed) {
        val candidates = LinkedHashSet<String>()
        result.hero.forEach { g ->
            val name = g.movie.name.trim()
            if (name.length in 2..9) candidates.add(name)
        }
        result.items.take(24).forEach { g ->
            val name = g.movie.name.trim()
            if (name.length in 2..9) candidates.add(name)
        }
        hotHintKeywords = candidates.take(8)
    }

    // Reserve the fully collapsed button travel once, not by relaying out on every scroll tick.
    private fun renderHint() {
        val hint = tvSearchHint ?: return
        val keyword = currentHotHintKeyword
        val full = if (keyword == null) hint.context.getString(R.string.search_hint) else "\u641c\u300c$keyword\u300d\u8bd5\u8bd5"
        val width = hint.width - hint.compoundPaddingLeft - hint.compoundPaddingRight - collapsedInset
        val display = when {
            hint.width == 0 || hint.paint.measureText(full) <= width -> full
            else -> TextUtils.ellipsize(keyword ?: full, hint.paint, width.coerceAtLeast(0).toFloat(), TextUtils.TruncateAt.END)
        }
        if (!TextUtils.equals(hint.text, display)) hint.text = display
        btnSearchQuick?.contentDescription = if (keyword == null) quickLabel else "$quickLabel $keyword"
    }

    private fun canRotateHint(): Boolean =
        discoverList.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
            headerSettleAnimator?.isRunning != true && btnSearchQuick?.isPressed != true &&
            searchBar?.isPressed != true && AppleMotion.animationsEnabled()

    fun rotateSearchHint() {
        val hintView = tvSearchHint ?: return
        val list = hotHintKeywords
        if (list.isEmpty() || !canRotateHint()) return
        val ctx = contextRef ?: appContext
        val nextIndex = (hotHintIndex + 1) % (list.size + 1)
        val nextKeyword = if (nextIndex == 0) null else list[nextIndex - 1]
        val shift = ctx.dp(8).toFloat()
        hintView.animate().cancel()
        hintView.animate()
            .translationY(-shift)
            .alpha(0f)
            .setDuration(150)
            .setInterpolator(AppleMotion.EASE_OUT)
            .withEndAction {
                if (!isViewAttached()) return@withEndAction
                // Commit the action only when its label changes, never at fade-out start.
                if (canRotateHint() && list === hotHintKeywords) {
                    hotHintIndex = nextIndex
                    currentHotHintKeyword = nextKeyword
                    renderHint()
                    hintView.translationY = shift
                }
                hintView.animate()
                    .translationY(0f)
                    .alpha(1f)
                    .setDuration(220)
                    .setInterpolator(AppleMotion.EASE_OUT)
                    .start()
            }
            .start()
    }

    fun cancelVortexCharge() {
        vortexCharging = false
        swirlTilt = 0f
        val btn = btnHomeProfile
        vortexChargeRunnable?.let { btn?.removeCallbacks(it) }
        vortexChargeRunnable = null
        vortexApplyRunnable?.let { btn?.removeCallbacks(it) }
        vortexApplyRunnable = null
        ivHomeSkinView?.apply {
            animate().cancel()
            rotation = baseSwirlAngle
            scaleX = 1f
            scaleY = 1f
        }
    }

    /**
     * 首页右上角液态旋涡彩蛋：
     * - 短按：照常跳转「我的」页；
     * - 长按：旋涡加速蓄力旋转 + 蓝宝石星尘微粒 + 一键丝滑轮换三套主题（液态玻璃 → 奶油白 → 暗夜曜石）。
     */
    private fun setupProfileVortexEgg(btn: View, icon: ImageView) {
        btn.tvFocus()
        var vortexTriggered = false
        btn.setOnClickListener { onOpenProfileTab() }
        btn.setOnLongClickListener {
            vortexTriggered = true
            vortexChargeRunnable?.let(btn::removeCallbacks)
            vortexChargeRunnable = null
            btn.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            SparkleOverlay.burst(btn, count = 16, radiusDp = 64f)
            icon.animate().cancel()
            icon.animate()
                .rotationBy(360f)
                .scaleX(1.16f)
                .scaleY(1.16f)
                .setDuration(220)
                .setInterpolator(AppleMotion.EASE_OUT)
                .start()
            val apply = Runnable {
                vortexApplyRunnable = null
                if (!isViewAttached()) return@Runnable
                val ctx = contextRef ?: appContext
                val previous = Prefs.themeMode
                val next = when (previous) {
                    Prefs.AppThemeMode.LIQUID_GLASS -> Prefs.AppThemeMode.CREAM
                    Prefs.AppThemeMode.CREAM -> Prefs.AppThemeMode.OBSIDIAN
                    Prefs.AppThemeMode.OBSIDIAN -> Prefs.AppThemeMode.LIQUID_GLASS
                }
                val labelRes = when (next) {
                    Prefs.AppThemeMode.LIQUID_GLASS -> R.string.theme_liquid_glass
                    Prefs.AppThemeMode.CREAM -> R.string.theme_cream
                    Prefs.AppThemeMode.OBSIDIAN -> R.string.theme_obsidian
                }
                val nightChanged = (next == Prefs.AppThemeMode.OBSIDIAN) !=
                    (previous == Prefs.AppThemeMode.OBSIDIAN)
                Prefs.themeMode = next
                ctx.toast("✨ 涡流换肤 · 已切换至「${ctx.getString(labelRes)}」")
                AppTheme.apply()
                onThemeChanged(nightChanged)
            }
            vortexApplyRunnable?.let(btn::removeCallbacks)
            vortexApplyRunnable = apply
            btn.postDelayed(apply, 170L)
            true
        }
        btn.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    vortexTriggered = false
                    v.animate().cancel()
                    v.animate().scaleX(0.91f).scaleY(0.91f).alpha(0.94f)
                        .setDuration(95).setInterpolator(AppleMotion.EASE_OUT).start()
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    val charge = Runnable {
                        vortexCharging = true
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        icon.animate().cancel()
                        icon.animate()
                            .rotationBy(540f)
                            .scaleX(1.14f)
                            .scaleY(1.14f)
                            .setDuration(420)
                            .setInterpolator(AccelerateInterpolator(1.6f))
                            .start()
                    }
                    vortexChargeRunnable?.let(v::removeCallbacks)
                    vortexChargeRunnable = charge
                    v.postDelayed(charge, 140L)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    vortexCharging = false
                    vortexChargeRunnable?.let(v::removeCallbacks)
                    vortexChargeRunnable = null
                    v.animate().cancel()
                    v.animate().scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(320).setInterpolator(AppleMotion.SPRING_SNAPPY).start()
                    if (!vortexTriggered) {
                        icon.animate().cancel()
                        icon.animate().rotation(baseSwirlAngle + swirlTilt).scaleX(1f).scaleY(1f)
                            .setDuration(340).setInterpolator(AppleMotion.SPRING_BOUNCY).start()
                    }
                }
            }
            false
        }
    }

    fun release() {
        headerSettleAnimator?.cancel()
        headerSettleAnimator = null
        cancelVortexCharge()
        homeHeaderOverlay?.removeOnLayoutChangeListener(headerLayoutListener)
        tvSearchHint?.removeOnLayoutChangeListener(hintLayoutListener)
        tvSearchHint?.animate()?.cancel()
        searchGlassCapsule?.animate()?.cancel()
        homeTopBar?.animate()?.cancel()
        btnHomeProfile?.animate()?.cancel()
        ivHomeSkinView?.animate()?.cancel()
        homeHeaderOverlay = null
        homeTopFade = null
        homeTopBar = null
        homeBrandTitleGroup = null
        searchGlassCapsule = null
        searchBar = null
        tvSearchHint = null
        btnSearchQuick = null
        btnHomeProfile = null
        ivHomeSkinView = null
        contextRef = null
    }
}
