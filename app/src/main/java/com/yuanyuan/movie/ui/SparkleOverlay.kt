package com.yuanyuan.movie.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import android.view.ViewGroup
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * 轻量纯 Canvas 液态水珠涟漪 + 蓝宝石星尘微粒爆裂层：
 * - 用于收藏心形点亮、个人页旋叶「星芒共振」与首页旋涡长按换肤。
 * - 临时挂载到 Activity decorView，动画结束自动移除，零常驻内存与点击拦截。
 */
object SparkleOverlay {

    fun burst(
        anchor: View,
        xRatio: Float = 0.5f,
        yRatio: Float = 0.5f,
        count: Int = 14,
        radiusDp: Float = 56f
    ) {
        val activity = anchor.context.findActivity() ?: return
        val decor = activity.window?.decorView as? ViewGroup ?: return
        if (!anchor.isAttachedToWindow || anchor.width <= 0 || anchor.height <= 0) return

        val loc = IntArray(2)
        anchor.getLocationInWindow(loc)
        val cx = loc[0] + anchor.width * xRatio
        val cy = loc[1] + anchor.height * yRatio
        val palette = when {
            anchor.context.isLiquidGlassTheme() -> intArrayOf(
                0xFF1668E8.toInt(),
                0xFF38BDF8.toInt(),
                0xFF60A5FA.toInt(),
                0xFFFFFFFF.toInt(),
                0xFF93C5FD.toInt()
            )
            anchor.context.isCreamTheme() -> intArrayOf(
                0xFFD9773B.toInt(),
                0xFFF59E0B.toInt(),
                0xFFFDBA74.toInt(),
                0xFFFFFFFF.toInt()
            )
            else -> intArrayOf(
                0xFFF28D52.toInt(),
                0xFF60A5FA.toInt(),
                0xFFFFD8A8.toInt(),
                0xFFFFFFFF.toInt()
            )
        }

        val overlay = BurstView(activity, cx, cy, count, anchor.context.dp(radiusDp.toInt()).toFloat(), palette)
        decor.addView(
            overlay,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        overlay.start { decor.removeView(overlay) }
    }

    private fun Context.findActivity(): Activity? {
        var cur: Context? = this
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private data class Particle(
        val angle: Float,
        val distance: Float,
        val size: Float,
        val color: Int,
        val isStar: Boolean,
        val spin: Float,
        val gravity: Float
    )

    private class BurstView(
        context: Context,
        private val cx: Float,
        private val cy: Float,
        count: Int,
        private val maxRadius: Float,
        palette: IntArray
    ) : View(context) {
        private val density = resources.displayMetrics.density
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = palette.first()
        }
        private val innerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xFFFFFFFF.toInt()
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val starPath = Path()
        private var progress = 0f

        private val particles = List(count) { i ->
            val baseAngle = (i.toFloat() / count) * (2f * PI.toFloat())
            val jitter = (Random.nextFloat() - 0.5f) * (1.2f / count * 2f * PI.toFloat())
            Particle(
                angle = baseAngle + jitter,
                distance = maxRadius * (0.62f + Random.nextFloat() * 0.58f),
                size = (2.6f + Random.nextFloat() * 3.4f) * density,
                color = palette[i % palette.size],
                isStar = i % 2 == 0,
                spin = (Random.nextFloat() - 0.5f) * 140f,
                gravity = (10f + Random.nextFloat() * 14f) * density
            )
        }

        init {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        fun start(onEnd: () -> Unit) {
            ValueAnimator.ofFloat(0f, 1f).apply {
                duration = 700L
                interpolator = AppleMotion.EASE_OUT
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = onEnd()
                    override fun onAnimationCancel(animation: Animator) = onEnd()
                })
                start()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val t = progress
            val fade = (1f - t).coerceIn(0f, 1f)

            // 1. 扩散的液态水波环 + 内侧水晶高光环
            val ringR = maxRadius * (0.18f + t * 0.92f)
            ringPaint.strokeWidth = (3.2f * fade + 0.6f) * density
            ringPaint.alpha = (fade * fade * 170f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, ringR, ringPaint)

            val innerR = maxRadius * (0.08f + t * 0.66f)
            innerRingPaint.strokeWidth = (1.8f * fade + 0.4f) * density
            innerRingPaint.alpha = (fade * fade * 210f).toInt().coerceIn(0, 255)
            canvas.drawCircle(cx, cy, innerR, innerRingPaint)

            // 2. 放射状蓝宝石星芒与水珠微粒
            val easeDist = 1f - (1f - t) * (1f - t) * (1f - t)
            for (p in particles) {
                val px = cx + cos(p.angle) * p.distance * easeDist
                val py = cy + sin(p.angle) * p.distance * easeDist + p.gravity * t * t
                val scale = (1f - t * 0.65f).coerceAtLeast(0.15f)
                val sz = p.size * scale
                dotPaint.color = p.color
                dotPaint.alpha = (fade * 245f).toInt().coerceIn(0, 255)

                if (p.isStar) {
                    canvas.save()
                    canvas.translate(px, py)
                    canvas.rotate(p.spin * t)
                    drawFourPointStar(canvas, sz, dotPaint)
                    canvas.restore()
                } else {
                    canvas.drawCircle(px, py, sz * 0.62f, dotPaint)
                }
            }
        }

        private fun drawFourPointStar(canvas: Canvas, r: Float, paint: Paint) {
            val inner = r * 0.34f
            starPath.reset()
            starPath.moveTo(0f, -r)
            starPath.lineTo(inner, -inner)
            starPath.lineTo(r, 0f)
            starPath.lineTo(inner, inner)
            starPath.lineTo(0f, r)
            starPath.lineTo(-inner, inner)
            starPath.lineTo(-r, 0f)
            starPath.lineTo(-inner, -inner)
            starPath.close()
            canvas.drawPath(starPath, paint)
        }
    }
}
