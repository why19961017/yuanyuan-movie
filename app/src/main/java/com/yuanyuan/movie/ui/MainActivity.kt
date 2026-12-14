package com.yuanyuan.movie.ui

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.media3.common.util.UnstableApi
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OfflinePreparations
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlin.math.exp
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import com.yuanyuan.movie.R
import com.yuanyuan.movie.databinding.ActivityMainBinding
import com.yuanyuan.movie.ui.home.HomeFragment
import com.yuanyuan.movie.ui.library.LibraryFragment
import com.yuanyuan.movie.ui.profile.ProfileFragment
import com.yuanyuan.movie.ui.search.SearchFragment
import java.lang.ref.WeakReference

class MainActivity : AppCompatActivity() {

    private var currentIndex = -1
    private var currentFragment: Fragment? = null
    private var lastBackExitAt = 0L
    private val television by lazy { isTelevision() }

    private lateinit var binding: ActivityMainBinding
    private val dockBlur: GlassBlurView get() = binding.dockBlur
    private val navIndicator: View get() = binding.navIndicator
    private val bottomBar: LinearLayout get() = binding.bottomBar
    private var dockDragging = false
    private var dragDownX = 0f
    private var dragDownY = 0f
    private var dragLastX = 0f
    private var dragLastTime = 0L
    private var dragHoveredIndex = 0
    private var dragBoostAnimator: ValueAnimator? = null
    private var indicatorAnimator: ValueAnimator? = null

    private val navTabs by lazy(LazyThreadSafetyMode.NONE) {
        listOf(binding.navHome, binding.navSearch, binding.navLibrary, binding.navProfile)
    }
    private val navIcons by lazy(LazyThreadSafetyMode.NONE) {
        listOf(binding.ivHome, binding.ivSearch, binding.ivLibrary, binding.ivProfile)
    }
    private val navTexts by lazy(LazyThreadSafetyMode.NONE) {
        listOf(binding.tvHome, binding.tvSearch, binding.tvLibrary, binding.tvProfile)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        instance = WeakReference(this)
        enableEdgeToEdge(
            statusBarStyle = appBarStyle(),
            navigationBarStyle = appBarStyle()
        )
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val container = binding.fragmentContainer
        dockBlur.cornerRadiusDp = 32f
        dockBlur.attachBlurSource(binding.blurContentHost)
        if (!television) setupDraggableLiquidDock()

        if (television) {
            dockBlur.layoutParams = (dockBlur.layoutParams as ConstraintLayout.LayoutParams).apply {
                topToTop = ConstraintSet.PARENT_ID
                bottomToBottom = ConstraintSet.UNSET
            }
            binding.dockFade.visibility = View.GONE
        }
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { root, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val tvSafe = televisionInsets()
            root.setPadding(bars.left + tvSafe.left, 0, bars.right + tvSafe.right, 0)
            val top = bars.top + tvSafe.top
            val bottom = bars.bottom + tvSafe.bottom
            container.setPadding(0, top + if (television) dp(76) else 0, 0, bottom)
            val params = dockBlur.layoutParams as ViewGroup.MarginLayoutParams
            params.topMargin = if (television) top else 0
            params.bottomMargin = if (television) 0 else dp(10) + bottom
            dockBlur.layoutParams = params
            insets
        }

        bottomBar.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ ->
            if (right - left != oldRight - oldLeft && currentIndex >= 0) {
                bottomBar.post { if (currentIndex >= 0) moveIndicator(currentIndex, animate = false) }
            }
        }

        navTabs.forEachIndexed { index, tabView ->
            tabView.applePress(pressedScale = 0.92f, haptic = false)
            tabView.setOnClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                if (index == 2) openLibrary(LibraryFragment.Section.DOWNLOADS)
                else selectTab(index, animated = true)
            }
            if (television) {
                tabView.nextFocusDownId = R.id.fragmentContainer
            } else {
                tabView.nextFocusUpId = R.id.fragmentContainer
            }
            tabView.tvFocus()
        }

        val start = if (intent.getBooleanExtra(EXTRA_DOWNLOADS, false)) 2 else savedInstanceState?.getInt(KEY_TAB) ?: 0
        selectTab(start, animated = false)
        if (intent.getBooleanExtra(EXTRA_DOWNLOADS, false)) showDownloads(intent)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if ((currentFragment as? LibraryFragment)?.closeDownloadWork() == true) return
                if ((currentFragment as? SearchFragment)?.closeResults() == true) return
                if (currentIndex != 0) {
                    selectTab(0, revealContent = false)
                    return
                }
                if (television) {
                    if (container.hasFocus()) binding.navHome.requestFocus() else finishAffinity()
                    return
                }
                val now = System.currentTimeMillis()
                if (now - lastBackExitAt <= EXIT_DOUBLE_PRESS_MS) {
                    finishAffinity()
                    return
                }
                lastBackExitAt = now
                Toast.makeText(this@MainActivity, "再按一次返回退出", Toast.LENGTH_SHORT).show()
            }
        })
    }

    fun openTab(index: Int) {
        selectTab(index, animated = true)
    }

    internal fun openSearchInput() {
        selectTab(1)
        supportFragmentManager.executePendingTransactions()
        (currentFragment as? SearchFragment)?.editQuery(selectAll = true)
    }

    internal fun openSearchKeyword(keyword: String) {
        selectTab(1)
        supportFragmentManager.executePendingTransactions()
        (currentFragment as? SearchFragment)?.searchKeyword(keyword)
    }

    internal fun openLibrary(section: LibraryFragment.Section) {
        selectTab(2)
        (currentFragment as? LibraryFragment)?.openSection(section)
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    override fun onResume() {
        super.onResume()
        OfflinePreparations.recover(this)
        OfflineDownloads.recover(this)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_DOWNLOADS, false)) showDownloads(intent)
    }

    private fun showDownloads(intent: Intent) {
        intent.removeExtra(EXTRA_DOWNLOADS)
        openLibrary(LibraryFragment.Section.DOWNLOADS)
    }

    private fun selectTab(index: Int, animated: Boolean = true, revealContent: Boolean = animated) {
        if (index == currentIndex) {
            (currentFragment as? HomeFragment)?.scrollToTop()
            if (television || !AppleMotion.animationsEnabled()) return
            navIcons[index].let { icon ->
                icon.animate().cancel()
                icon.scaleX = 0.96f
                icon.scaleY = 0.96f
                icon.animate().scaleX(1.06f).scaleY(1.06f).setDuration(200)
                    .setInterpolator(AppleMotion.SPRING_SNAPPY).start()
            }
            return
        }
        val tag = "tab_$index"
        lastBackExitAt = 0L
        val manager = supportFragmentManager
        manager.executePendingTransactions()
        val transaction = manager.beginTransaction()
        val existing = manager.findFragmentByTag(tag)
        val target = existing ?: createFragment(index).also {
            transaction.add(R.id.fragmentContainer, it, tag)
        }
        manager.fragments.filter { it !== target && it.tag?.startsWith("tab_") == true }.forEach {
            transaction.hide(it)
            transaction.setMaxLifecycle(it, Lifecycle.State.STARTED)
        }
        transaction.show(target)
        transaction.setMaxLifecycle(target, Lifecycle.State.RESUMED)
        // Back restores the existing page in place. The dock can still track
        // the selection independently, and explicit tab taps keep their reveal.
        transaction.runOnCommit {
            if (currentIndex == index && target.isAdded && !target.isHidden) {
                if (revealContent && !television) target.view?.appleReveal(dyDp = 4)
                else target.view?.settleAppleReveal()
            }
        }
        transaction.commitAllowingStateLoss()

        currentFragment = target
        currentIndex = index
        updateNavigation(animated)
        if (television) navTabs[index].requestFocus()
    }

    private fun createFragment(index: Int): Fragment = when (index) {
        0 -> HomeFragment()
        1 -> SearchFragment()
        2 -> LibraryFragment()
        else -> ProfileFragment()
    }

    private fun updateNavigation(animated: Boolean) {
        val useMotion = animated && !television && AppleMotion.animationsEnabled()
        navTabs.indices.forEach { index ->
            val selected = index == currentIndex
            navTabs[index].isSelected = selected
            val icon = navIcons[index]
            val label = navTexts[index]
            icon.tintAttr(if (selected) R.attr.yyAccentText else R.attr.yyTextSecondary)
            label.setTextColor(
                themeColor(if (selected) R.attr.yyAccentText else R.attr.yyTextSecondary)
            )
            icon.animate().cancel()
            label.animate().cancel()
            if (useMotion && selected) {
                icon.animate()
                    .scaleX(1.06f)
                    .scaleY(1.06f)
                    .alpha(1f)
                    .setDuration(225)
                    .setInterpolator(AppleMotion.SPRING_SNAPPY)
                    .start()
                label.animate().alpha(1f).setDuration(160).start()
            } else {
                icon.alpha = if (selected || isLightTheme()) 1f else 0.74f
                icon.scaleX = if (selected) 1.06f else 1f
                icon.scaleY = if (selected) 1.06f else 1f
                label.alpha = if (selected || isLightTheme()) 1f else 0.80f
            }
        }
        moveIndicator(currentIndex, animated)
    }

    private fun moveIndicator(index: Int, animate: Boolean) {
        val innerWidth = (bottomBar.width - bottomBar.paddingLeft - bottomBar.paddingRight)
        if (innerWidth <= 0) {
            bottomBar.post { if (currentIndex >= 0) moveIndicator(currentIndex, animate = false) }
            return
        }
        val slotWidth = innerWidth / navTabs.size.toFloat()
        val pillWidth = (slotWidth - dp(4)).toInt().coerceAtLeast(dp(48))
        if (navIndicator.layoutParams.width != pillWidth) {
            if (navIndicator.isInLayout) {
                navIndicator.post {
                    if (navIndicator.layoutParams.width != pillWidth) {
                        navIndicator.layoutParams = navIndicator.layoutParams.apply { width = pillWidth }
                    }
                }
            } else {
                navIndicator.layoutParams = navIndicator.layoutParams.apply { width = pillWidth }
            }
        }
        val targetX = index * slotWidth + (slotWidth - pillWidth) * 0.5f
        val maxX = (navTabs.lastIndex * slotWidth).coerceAtLeast(1f)
        fun place(x: Float, scaleX: Float, scaleY: Float) {
            navIndicator.translationX = x
            navIndicator.scaleX = scaleX
            navIndicator.scaleY = scaleY
            val relative = ((x + pillWidth * 0.5f) / innerWidth).coerceIn(0.10f, 0.90f)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) dockBlur.focusCenterX = relative
        }
        indicatorAnimator?.cancel()
        indicatorAnimator = null
        if (!animate || television || !AppleMotion.animationsEnabled()) {
            place(targetX, 1f, 1f)
            return
        }
        val fromX = navIndicator.translationX
        val fromSx = navIndicator.scaleX
        val fromSy = navIndicator.scaleY
        val distance = abs(targetX - fromX)
        if (distance < 0.5f && abs(fromSx - 1f) < 0.01f && abs(fromSy - 1f) < 0.01f) {
            place(targetX, 1f, 1f)
            return
        }
        val stretch = (distance / maxX).coerceIn(0f, 1f) * 0.065f
        indicatorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = if (distance < slotWidth * 1.1f) 255L else 305L
            interpolator = AppleMotion.EASE_OUT
            addUpdateListener { animation ->
                val progress = animation.animatedValue as Float
                val pulse = 4f * progress * (1f - progress) * stretch
                place(
                    fromX + (targetX - fromX) * progress,
                    fromSx + (1f - fromSx) * progress + pulse,
                    fromSy + (1f - fromSy) * progress - pulse * 0.42f
                )
            }
            start()
        }
    }

    /**
     * iOS 26 液态玻璃可拖动悬浮胶囊：
     * - 轻点保持瞬时切页并触发水波折射；
     * - 横向按住拖动时药丸化作受压水滴 1:1 跟随手指、随滑速果冻形变、边缘橡皮筋阻尼、
     *   AGSL 聚焦透镜与镜面高光实时追光、跨标签刻度微震动，松手弹簧吸附切换页面。
     */
    private fun setupDraggableLiquidDock() {
        val touchSlop = (ViewConfiguration.get(this).scaledTouchSlop * 0.62f).coerceAtLeast(dp(5).toFloat())

        dockBlur.onInterceptDockTouch = { ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dragDownX = ev.x
                    dragDownY = ev.y
                    dragLastX = ev.x
                    dragLastTime = ev.eventTime
                    dockDragging = false
                    dragHoveredIndex = currentIndex.coerceAtLeast(0)
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!dockDragging) {
                        val dx = abs(ev.x - dragDownX)
                        val dy = abs(ev.y - dragDownY)
                        if (dx > touchSlop && dx > dy * 0.85f) {
                            dockDragging = true
                            dockBlur.parent?.requestDisallowInterceptTouchEvent(true)
                            indicatorAnimator?.cancel()
                            indicatorAnimator = null
                            animateDockDragBoost(0.30f, durationMs = 130L)
                            dockBlur.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            updateDockDrag(ev.x, ev.eventTime)
                        }
                    }
                    dockDragging
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    dockDragging = false
                    false
                }
                else -> false
            }
        }

        dockBlur.onDockTouch = { ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_MOVE -> {
                    if (dockDragging) updateDockDrag(ev.x, ev.eventTime)
                    dockDragging
                }
                MotionEvent.ACTION_UP -> {
                    if (dockDragging) {
                        finishDockDrag(canceled = false)
                        true
                    } else false
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dockDragging) {
                        finishDockDrag(canceled = true)
                        true
                    } else false
                }
                else -> dockDragging
            }
        }
    }

    private fun updateDockDrag(x: Float, eventTime: Long) {
        val innerWidth = (bottomBar.width - bottomBar.paddingLeft - bottomBar.paddingRight)
        if (innerWidth <= 0) return
        val slotWidth = innerWidth / navTabs.size.toFloat()
        val pillWidth = navIndicator.width.takeIf { it > 0 }?.toFloat() ?: (slotWidth - dp(4)).coerceAtLeast(dp(48).toFloat())
        val minTx = (slotWidth - pillWidth) * 0.5f
        val maxTx = navTabs.lastIndex * slotWidth + minTx

        val localX = x - bottomBar.paddingLeft
        val rawTx = localX - pillWidth * 0.5f
        val elasticRange = slotWidth * 0.42f
        val clampedTx = when {
            rawTx < minTx -> minTx - rubberBand(minTx - rawTx, elasticRange)
            rawTx > maxTx -> maxTx + rubberBand(rawTx - maxTx, elasticRange)
            else -> rawTx
        }
        navIndicator.translationX = clampedTx

        // 依据瞬时滑动速度产生液态水滴拉丝形变
        val dt = (eventTime - dragLastTime).coerceAtLeast(4L).toFloat()
        val vx = abs(x - dragLastX) / dt
        dragLastX = x
        dragLastTime = eventTime
        val targetSx = if (AppleMotion.animationsEnabled()) 1.025f + (vx * 0.025f).coerceAtMost(0.065f) else 1f
        val targetSy = 1f - (targetSx - 1f) * 0.35f
        val response = if (AppleMotion.animationsEnabled()) 1f - exp(-dt / 27f) else 1f
        navIndicator.scaleX += (targetSx - navIndicator.scaleX) * response
        navIndicator.scaleY += (targetSy - navIndicator.scaleY) * response

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            dockBlur.focusCenterX = ((clampedTx + pillWidth * 0.5f) / innerWidth).coerceIn(0.10f, 0.90f)
        }

        val nearest = (localX / slotWidth).toInt().coerceIn(0, navTabs.lastIndex)
        if (nearest != dragHoveredIndex) {
            dragHoveredIndex = nearest
            dockBlur.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            highlightDockPreview(nearest)
        }
    }

    private fun highlightDockPreview(activeIndex: Int) {
        navTabs.indices.forEach { index ->
            val active = index == activeIndex
            val icon = navIcons[index]
            val label = navTexts[index]
            icon.tintAttr(if (active) R.attr.yyAccentText else R.attr.yyTextSecondary)
            label.setTextColor(themeColor(if (active) R.attr.yyAccentText else R.attr.yyTextSecondary))
            icon.animate().cancel()
            val scale = if (active) 1.06f else 1f
            val opacity = if (active || isLightTheme()) 1f else 0.74f
            if (AppleMotion.animationsEnabled()) {
                icon.animate().scaleX(scale).scaleY(scale).alpha(opacity)
                    .setStartDelay(0L).setDuration(140).setInterpolator(AppleMotion.EASE_OUT).start()
            } else {
                icon.scaleX = scale
                icon.scaleY = scale
                icon.alpha = opacity
            }
            label.alpha = if (active || isLightTheme()) 1f else 0.80f
        }
    }

    private fun finishDockDrag(canceled: Boolean) {
        dockDragging = false
        animateDockDragBoost(0f, durationMs = 240L)
        val target = if (canceled) currentIndex.coerceAtLeast(0) else dragHoveredIndex
        if (target == currentIndex) {
            updateNavigation(animated = true)
        } else if (target == 2) {
            openLibrary(LibraryFragment.Section.DOWNLOADS)
        } else {
            selectTab(target, animated = true)
        }
    }

    private fun animateDockDragBoost(target: Float, durationMs: Long) {
        dragBoostAnimator?.cancel()
        dragBoostAnimator = null
        if (!AppleMotion.animationsEnabled()) {
            dockBlur.dragIntensity = 0f
            return
        }
        dragBoostAnimator = ValueAnimator.ofFloat(dockBlur.dragIntensity, target).apply {
            duration = durationMs
            interpolator = AppleMotion.EASE_OUT
            addUpdateListener { dockBlur.dragIntensity = it.animatedValue as Float }
            start()
        }
    }

    private fun rubberBand(overshoot: Float, maxRange: Float): Float =
        (maxRange * overshoot) / (maxRange + overshoot)

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(KEY_TAB, currentIndex)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        dragBoostAnimator?.cancel()
        dragBoostAnimator = null
        indicatorAnimator?.cancel()
        indicatorAnimator = null
        instance = null
        super.onDestroy()
    }

    companion object {
        private const val KEY_TAB = "current_tab"
        private const val EXTRA_DOWNLOADS = "show_downloads"
        private const val EXIT_DOUBLE_PRESS_MS = 2_000L

        @Volatile
        private var instance: WeakReference<MainActivity>? = null

        fun isAlive(): Boolean = instance?.get() != null
        internal fun downloadsIntent(context: Context) = Intent(context, MainActivity::class.java)
            .putExtra(EXTRA_DOWNLOADS, true)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    }
}
