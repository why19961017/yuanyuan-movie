package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import com.yuanyuan.movie.R
import kotlin.math.max

/**
 * 全站环境氛围光底板：
 * - 浅色液态玻璃：冰川冷白垂直渐变 + 轻盈天蓝/冰青柔和大气光晕，为前景玻璃层提供通透的折射底色。
 * - 奶油白：纯色温润纸感底面。
 * - 暗夜曜石：深邃曜石底色 + 暖琥珀与冷暮蓝柔光。
 */
class AmbientBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val basePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val primaryGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val secondaryGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val accentGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val baseColor = context.themeColor(R.attr.yyBg)
    private val liquidGlass = context.isLiquidGlassTheme()
    private val cream = context.isCreamTheme()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (cream || w <= 0 || h <= 0) return
        val wf = w.toFloat()
        val hf = h.toFloat()
        val maxDim = max(w, h).toFloat()

        if (liquidGlass) {
            basePaint.shader = LinearGradient(
                0f, 0f, wf * 0.28f, hf,
                intArrayOf(0xFFF6FAFF.toInt(), 0xFFE7F2FE.toInt(), 0xFFD9EAFC.toInt()),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            primaryGlowPaint.shader = RadialGradient(
                wf * 0.86f, hf * 0.08f, maxDim * 0.66f,
                intArrayOf(0x524F9CF9, 0x2693C5FD, 0x00E7F2FE),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
            secondaryGlowPaint.shader = RadialGradient(
                wf * 0.08f, hf * 0.44f, maxDim * 0.58f,
                intArrayOf(0x387B8CFF, 0x18A5B4FC, 0x00E7F2FE),
                floatArrayOf(0f, 0.50f, 1f),
                Shader.TileMode.CLAMP
            )
            accentGlowPaint.shader = RadialGradient(
                wf * 0.80f, hf * 0.86f, maxDim * 0.60f,
                intArrayOf(0x4638BDF8, 0x1E7DD3FC, 0x00D9EAFC),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            primaryGlowPaint.shader = RadialGradient(
                wf * 0.88f, hf * 0.08f, maxDim * 0.62f,
                intArrayOf(0x30F28D52, 0x14E87243, 0x00090A0F),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
            secondaryGlowPaint.shader = RadialGradient(
                wf * 0.12f, hf * 0.84f, maxDim * 0.65f,
                intArrayOf(0x264A6BFF, 0x102A3A80, 0x00090A0F),
                floatArrayOf(0f, 0.48f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    override fun onDraw(canvas: Canvas) {
        if (cream || width <= 0 || height <= 0) {
            canvas.drawColor(baseColor)
            return
        }
        val wf = width.toFloat()
        val hf = height.toFloat()
        if (liquidGlass) {
            canvas.drawRect(0f, 0f, wf, hf, basePaint)
            canvas.drawRect(0f, 0f, wf, hf, primaryGlowPaint)
            canvas.drawRect(0f, 0f, wf, hf, secondaryGlowPaint)
            canvas.drawRect(0f, 0f, wf, hf, accentGlowPaint)
        } else {
            canvas.drawColor(baseColor)
            canvas.drawRect(0f, 0f, wf, hf, primaryGlowPaint)
            canvas.drawRect(0f, 0f, wf, hf, secondaryGlowPaint)
        }
    }
}
