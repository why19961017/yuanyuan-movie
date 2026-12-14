package com.yuanyuan.movie.ui

import android.animation.ValueAnimator
import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.Interpolator
import android.view.animation.PathInterpolator
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.core.content.ContextCompat
import androidx.viewpager2.widget.ViewPager2
import com.yuanyuan.movie.R
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 苹果风物理弹簧动效与玻璃弹窗工具集。
 * 使用阻尼谐振子解析解驱动，无额外依赖，在 60/120Hz 与 Robolectric 下均稳定流畅。
 */
object AppleMotion {

    fun animationsEnabled(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled()

    /** Apple 流体减速曲线（接近 iOS cubic-bezier(0.22, 1, 0.36, 1)） */
    val EASE_OUT: Interpolator = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** 苹果轻快弹簧：用于按钮回弹、底部药丸滑动、胶囊切换 */
    val SPRING_SNAPPY: Interpolator = SpringInterpolator(dampingRatio = 0.76f, angularFrequency = 11.5f)

    /** 苹果微弹弹簧：用于点赞收藏心形爆发、图标激活 */
    val SPRING_BOUNCY: Interpolator = SpringInterpolator(dampingRatio = 0.58f, angularFrequency = 12.0f)

    /** 苹果柔顺弹簧：用于卡片进场、页面元素展开 */
    val SPRING_SMOOTH: Interpolator = SpringInterpolator(dampingRatio = 0.88f, angularFrequency = 9.2f)

    class SpringInterpolator(
        private val dampingRatio: Float = 0.75f,
        private val angularFrequency: Float = 11.0f
    ) : Interpolator {
        private val zeta = dampingRatio.coerceIn(0.2f, 0.99f)
        private val wd = angularFrequency * sqrt(1f - zeta * zeta)

        override fun getInterpolation(t: Float): Float {
            if (t <= 0f) return 0f
            if (t >= 1f) return 1f
            val decay = exp((-zeta * angularFrequency * t).toDouble()).toFloat()
            val cosPart = cos((wd * t).toDouble()).toFloat()
            val sinPart = (zeta / sqrt(1f - zeta * zeta)) * sin((wd * t).toDouble()).toFloat()
            return 1f - decay * (cosPart + sinPart)
        }
    }

    /** 首页轮播视差变换：前景海报与文案相对虚化背景产生景深位移 + 柔顺缩放。 */
    class HeroParallaxTransformer : ViewPager2.PageTransformer {
        override fun transformPage(page: View, position: Float) {
            val absPos = abs(position).coerceAtMost(1f)
            val scale = 0.94f + (1f - absPos) * 0.06f
            page.scaleX = scale
            page.scaleY = scale
            page.alpha = 0.72f + (1f - absPos) * 0.28f

            val width = page.width.toFloat()
            if (width > 0f) {
                page.findViewById<View>(R.id.heroPoster)?.translationX = -position * width * 0.14f
                page.findViewById<View>(R.id.heroTitle)?.translationX = -position * width * 0.08f
                page.findViewById<View>(R.id.heroRemarks)?.translationX = -position * width * 0.06f
            }
        }
    }
}

/** 苹果触感按压：瞬间柔顺压下 + 弹簧回弹 + 细腻震动反馈。 */
fun View.applePress(pressedScale: Float = 0.95f, haptic: Boolean = true) {
    if (isClickable) tvFocus()
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                v.animate().cancel()
                if (AppleMotion.animationsEnabled()) v.animate()
                    .setStartDelay(0L)
                    .scaleX(pressedScale)
                    .scaleY(pressedScale)
                    .setDuration(85)
                    .setInterpolator(AppleMotion.EASE_OUT)
                    .start()
                if (haptic) {
                    v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                v.animate().cancel()
                v.animate()
                    .setStartDelay(0L)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(205)
                    .setInterpolator(AppleMotion.SPRING_SNAPPY)
                    .start()
            }
        }
        false
    }
}

/** 收藏/高亮心形弹簧爆发效果 */
fun View.appleHeartBurst() {
    animate().cancel()
    if (!AppleMotion.animationsEnabled()) {
        scaleX = 1f
        scaleY = 1f
        return
    }
    scaleX = 0.72f
    scaleY = 0.72f
    animate()
        .setStartDelay(0L)
        .scaleX(1f)
        .scaleY(1f)
        .setDuration(300)
        .setInterpolator(AppleMotion.SPRING_BOUNCY)
        .start()
    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
}

/** 轻量淡入上浮入场 */
fun View.appleReveal(delayMs: Long = 0L, dyDp: Int = 10) {
    animate().cancel()
    if (!AppleMotion.animationsEnabled()) {
        alpha = 1f
        translationY = 0f
        return
    }
    alpha = 0.90f
    translationY = context.dp(dyDp).toFloat()
    animate()
        .alpha(1f)
        .translationY(0f)
        .setStartDelay(delayMs)
        .setDuration(205)
        .setInterpolator(AppleMotion.EASE_OUT)
        .start()
}

/** iOS 风格进场过渡 */
fun Activity.applyAppleOpenTransition() {
    runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, R.anim.apple_enter, R.anim.apple_exit)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(R.anim.apple_enter, R.anim.apple_exit)
        }
    }
}

// Back is a handoff, not a second page entrance. Also settle any interrupted
// tab reveal before the first draw; only the page root owns these properties.
internal fun View.settleAppleReveal() {
    animate().cancel()
    alpha = 1f
    translationY = 0f
}

// Only plain child pages use this callback. Player and downloads already
// own Back (unlock / leave fullscreen / close a nested downloads panel).
// On Android 14+ the system's cross-activity preview can shrink the front
// window and dim its parent even when a custom CLOSE animation is supplied.
// Let Android recognize/cancel the edge gesture. Do not mutate either view
// during preview. A committed Back and the top arrow both go through finish().
internal fun ComponentActivity.installPageReturn() {
    configureBackTransition()
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isTaskRoot && !isTelevision()) {
        onBackPressedDispatcher.addCallback(this) {
            if (!isFinishing && !isDestroyed) finish()
        }
    }
}

// Window-level motion keeps the previous surface in place. Moving only the
// content view would expose its own window background instead of the parent.
internal fun Activity.configureBackTransition(afterFinish: Boolean = false) {
    val modern = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE
    if (modern == afterFinish) return
    try {
        val slide = AppleMotion.animationsEnabled() && !isTelevision() &&
            !isTaskRoot && !isInPictureInPictureMode
        val incoming = if (slide) R.anim.page_return_hold else 0
        val outgoing = if (slide) R.anim.page_return_slide else 0
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, incoming, outgoing)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(incoming, outgoing)
        }
    } catch (_: RuntimeException) {
        // An OEM rejecting a window override must not prevent navigation.
    }
}

/** 为弹窗套用液态毛玻璃圆角容器 + Android 12+ 真实窗口级背景模糊。 */
fun Dialog.applyGlassWindow(context: Context, blurBehindDp: Int = 24) {
    window?.let { win ->
        val bg = context.themeDrawable(R.attr.yyBgGlassDialog)
            ?: ContextCompat.getDrawable(context, R.drawable.bg_glass_dialog)
            ?: ColorDrawable(Color.TRANSPARENT)
        win.setBackgroundDrawable(bg)
        win.setWindowAnimations(R.style.Anim_AppleDialog)
        val dim = when {
            context.isLiquidGlassTheme() -> 0.11f
            context.isCreamTheme() -> 0.34f
            else -> 0.46f
        }
        win.setDimAmount(dim)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                win.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                win.attributes = win.attributes.apply {
                    blurBehindRadius = context.dp(if (context.isLiquidGlassTheme()) 18 else blurBehindDp)
                }
                win.setBackgroundBlurRadius(context.dp(if (context.isLiquidGlassTheme()) 26 else 32))
            }
        }
    }
}
