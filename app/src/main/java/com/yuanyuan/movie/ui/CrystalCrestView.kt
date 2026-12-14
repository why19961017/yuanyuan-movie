package com.yuanyuan.movie.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.os.SystemClock
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.appcompat.widget.AppCompatImageView

/**
 * 个人页旋叶交互视图：
 * - 陀螺仪 3D 视差微倾 + 仅贴合透明抠图轮廓内部的「钻石流光」（SRC_ATOP 精准蒙版）。
 * - 轻点微弹；长按顺时针旋转一周，连续轻点 3 次或长按触发「星芒共振」：蓝宝石星芒脉冲发光、星尘微粒爆裂与隐藏趣味彩蛋回调。
 */
class CrystalCrestView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onResonanceTriggered: (() -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    }
    private val starGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val sheenMatrix = Matrix()
    private var sheenShader: LinearGradient? = null

    private var tiltX = 0f
    private var tiltY = 0f
    private var sweepProgress = -1f
    private var glowAlpha = 0f
    private var sweepAnimator: ValueAnimator? = null

    private var tapCount = 0
    private var lastTapAt = 0L

    private val tiltListener = TiltMotionHub.Listener { tx, ty ->
        if (!isShown) return@Listener
        tiltX = tx
        tiltY = ty
        rotationY = tx * 11.5f
        rotationX = -ty * 8.5f
        translationX = tx * 4.5f * density
        translationY = ty * 2.8f * density
        invalidate()
    }

    init {
        cameraDistance = 6400f * density
        isClickable = true
        isFocusable = true
        setOnClickListener { handleTap() }
        setOnLongClickListener {
            tapCount = 0
            triggerResonance(spin = true)
            true
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (!context.isTelevision()) {
            TiltMotionHub.register(context, tiltListener)
        }
    }

    override fun onDetachedFromWindow() {
        TiltMotionHub.unregister(tiltListener)
        resetFeedback()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (!isAttachedToWindow) return
        if (visibility == VISIBLE) {
            if (!context.isTelevision()) TiltMotionHub.register(context, tiltListener)
        } else {
            TiltMotionHub.unregister(tiltListener)
            resetFeedback()
        }
    }

    private fun resetFeedback() {
        animate().cancel()
        sweepAnimator?.cancel()
        sweepAnimator = null
        sweepProgress = -1f
        glowAlpha = 0f
        rotation = 0f
        scaleX = 1f
        scaleY = 1f
        tapCount = 0
        lastTapAt = 0L
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) return
        val bandW = w * 0.42f
        sheenShader = LinearGradient(
            -bandW * 0.5f, 0f, bandW * 0.5f, h * 0.35f,
            intArrayOf(0x00FFFFFF, 0x3893C5FD, 0xA8FFFFFF.toInt(), 0x387DD3FC, 0x00FFFFFF),
            floatArrayOf(0f, 0.28f, 0.50f, 0.72f, 1f),
            Shader.TileMode.CLAMP
        )
        sheenPaint.shader = sheenShader
        starGlowPaint.shader = RadialGradient(
            w * 0.5f, h * 0.19f, h * 0.42f,
            intArrayOf(0xCC60A5FA.toInt(), 0x5538BDF8, 0x001668E8),
            floatArrayOf(0f, 0.45f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    private fun handleTap() {
        val now = SystemClock.uptimeMillis()
        tapCount = if (now - lastTapAt <= 1600L) tapCount + 1 else 1
        lastTapAt = now

        if (tapCount >= 3) {
            tapCount = 0
            triggerResonance()
            return
        }

        // 轻点微弹反馈 + 轻扫流光
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (!AppleMotion.animationsEnabled()) return
        animate().cancel()
        scaleX = 0.94f
        scaleY = 0.96f
        rotation = if (tapCount % 2 == 1) -2.2f else 2.2f
        animate()
            .scaleX(1f)
            .scaleY(1f)
            .rotation(0f)
            .setDuration(380)
            .setInterpolator(AppleMotion.SPRING_BOUNCY)
            .start()
        playSheenSweep(durationMs = 520L, withStarGlow = false)
    }

    private fun triggerResonance(spin: Boolean = false) {
        performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (!AppleMotion.animationsEnabled()) {
            resetFeedback()
            onResonanceTriggered?.invoke()
            return
        }
        animate().cancel()
        if (!spin) {
            scaleX = 1.11f
            scaleY = 0.91f
            animate()
                .scaleX(1f)
                .scaleY(1f)
                .rotation(0f)
                .setDuration(560)
                .setInterpolator(AppleMotion.SPRING_BOUNCY)
                .start()
        }

        playSheenSweep(durationMs = 820L, withStarGlow = true, spin = spin)
        SparkleOverlay.burst(this, xRatio = 0.5f, yRatio = 0.19f, count = 18, radiusDp = 76f)
        onResonanceTriggered?.invoke()
    }

    private fun playSheenSweep(durationMs: Long, withStarGlow: Boolean, spin: Boolean = false) {
        sweepAnimator?.cancel()
        // 与流光共用同一时间轴；-360° 与静止等价，连按时从当前角度接续。
        val startAngle = if (rotation < -3f) rotation else -360f
        val startScale = if (rotation < -3f) scaleX else 1.10f
        sweepAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = durationMs
            interpolator = null // linear time; each effect uses its own duration
            addUpdateListener { anim ->
                val progress = anim.animatedFraction
                val t = AppleMotion.EASE_OUT.getInterpolation(progress)
                if (spin) {
                    val turn = (progress * durationMs / 520f).coerceIn(0f, 1f)
                    val remaining = 1f - AppleMotion.EASE_OUT.getInterpolation(turn)
                    rotation = startAngle * remaining
                    scaleX = 1f + (startScale - 1f) * remaining
                    scaleY = scaleX
                }
                sweepProgress = t
                glowAlpha = if (withStarGlow) {
                    val peak = if (t < 0.25f) t / 0.25f else (1f - t) / 0.75f
                    peak.coerceIn(0f, 1f)
                } else {
                    0f
                }
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) {
            super.onDraw(canvas)
            return
        }

        // 蓝宝石星芒底层脉冲光晕
        if (glowAlpha > 0.01f) {
            starGlowPaint.alpha = (glowAlpha * 235f).toInt().coerceIn(0, 255)
            canvas.drawCircle(w * 0.5f, h * 0.19f, h * 0.42f * (0.85f + 0.35f * glowAlpha), starGlowPaint)
        }

        val showSweep = sweepProgress in 0f..0.999f
        val showTiltSheen = !context.isCreamTheme() && (kotlin.math.abs(tiltX) > 0.02f || kotlin.math.abs(tiltY) > 0.02f)

        if (!showSweep && !showTiltSheen) {
            super.onDraw(canvas)
            return
        }

        val layer = canvas.saveLayer(0f, 0f, w, h, null)
        super.onDraw(canvas)

        val shader = sheenShader
        if (shader != null) {
            if (showTiltSheen) {
                val tx = w * (0.5f + tiltX * 0.62f)
                val ty = h * (tiltY * 0.25f)
                sheenMatrix.setTranslate(tx, ty)
                shader.setLocalMatrix(sheenMatrix)
                sheenPaint.alpha = (80 + kotlin.math.abs(tiltX) * 75f).toInt().coerceIn(0, 180)
                canvas.drawRect(0f, 0f, w, h, sheenPaint)
            }
            if (showSweep) {
                val tx = -w * 0.35f + sweepProgress * (w * 1.70f)
                sheenMatrix.setTranslate(tx, 0f)
                shader.setLocalMatrix(sheenMatrix)
                val envelope = kotlin.math.sin(sweepProgress * Math.PI).toFloat().coerceIn(0f, 1f)
                sheenPaint.alpha = (envelope * 235f).toInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, w, h, sheenPaint)
            }
        }
        canvas.restoreToCount(layer)
    }
}
