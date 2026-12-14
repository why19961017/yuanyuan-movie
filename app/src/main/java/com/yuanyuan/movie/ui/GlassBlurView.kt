package com.yuanyuan.movie.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import androidx.annotation.RequiresApi
import com.yuanyuan.movie.R
import kotlin.math.hypot
import kotlin.math.max

/**
 * 实时光学液态玻璃容器（API 24–36 全版本兼容，零外部依赖）：
 * - API 33+（硬件加速）：零拷贝全帧率 GPU 管线——使用 `RenderNode` 仅录制玻璃区域内的硬件显示列表，
 *   再通过 `RenderEffect.createChainEffect` 在 GPU 上串联轻柔高斯光学扩散与全分辨率 AGSL 折射着色器
 *   （凸透镜边缘折射、光学微色散、双侧方向性 Fresnel 镜面高光与暗底自适应提亮），
 *   彻底消除主线程位图拷贝、CPU 像素模糊与 24ms 节流，支持 60/90/120Hz 快速滑动零延迟丝滑同步。
 * - API 31–32（硬件加速）：同样采用零拷贝 `RenderNode` + GPU `RenderEffect.createBlurEffect` 满帧实时模糊。
 * - API 24–30 / 软件画布（含 Robolectric）：自动安全降级为超轻量化 1/8 分辨率单遍模糊 + 多层高光玻璃。
 * - 奶油白主题保持原有纯色纸感外观，不开启模糊。
 */
class GlassBlurView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    private val liquidGlass = context.isLiquidGlassTheme()
    private val cream = context.isCreamTheme()

    var cornerRadiusDp: Float = 32f
        set(value) {
            if (field != value) {
                field = value
                rebuildPaths()
                invalidateOutline()
                effectDirty = true
                pendingSelfDraw = true
                invalidate()
            }
        }

    var focusCenterX: Float = 0.5f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field != clamped) {
                field = clamped
                effectDirty = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasHardwareCapture) {
                    updateHardwareEffectOnly()
                } else {
                    pendingSelfDraw = true
                    invalidate()
                }
            }
        }

    var dragIntensity: Float = 0f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (field != clamped) {
                field = clamped
                effectDirty = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasHardwareCapture) {
                    updateHardwareEffectOnly()
                } else {
                    pendingSelfDraw = true
                    invalidate()
                }
            }
        }

    /** 右侧零重排弹性收窄量（px）：滚动演变灵动双岛时 120Hz 无 requestLayout 平滑缩窄右侧圆角边。 */
    var trailingInsetPx: Float = 0f
        set(value) {
            val clamped = value.coerceAtLeast(0f)
            if (kotlin.math.abs(field - clamped) > 0.25f) {
                field = clamped
                rebuildPaths()
                invalidateOutline()
                effectDirty = true
                if (canUseHardwarePipeline() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val ew = effectiveWidth()
                    if (ew > 0 && height > 0) {
                        recordHardwareBackdrop(ew, height)
                    }
                }
                pendingSelfDraw = true
                invalidate()
            }
        }

    /** 供悬浮液态玻璃导航栏接入横向拖动拦截，同时完整保留子项单击。 */
    var onInterceptDockTouch: ((MotionEvent) -> Boolean)? = null
    var onDockTouch: ((MotionEvent) -> Boolean)? = null

    var glassTintColor: Int = when {
        liquidGlass -> 0x5CF6FAFF.toInt()
        cream -> context.themeColor(R.attr.yySurface)
        else -> 0x99121624.toInt()
    }
        set(value) {
            field = value
            tintPaint.color = value
            pendingSelfDraw = true
            invalidate()
        }

    var strokeColorTop: Int = when {
        liquidGlass -> 0x220F2042
        cream -> context.themeColor(R.attr.yyStroke)
        else -> 0x56FFFFFF
    }
        set(value) {
            field = value
            rebuildGradients()
            pendingSelfDraw = true
            invalidate()
        }

    var strokeColorBottom: Int = when {
        liquidGlass -> 0x1D0F2042
        cream -> context.themeColor(R.attr.yyStroke)
        else -> 0x1AFFFFFF
    }
        set(value) {
            field = value
            rebuildGradients()
            pendingSelfDraw = true
            invalidate()
        }

    // Only the home search capsule opts in. One reusable veil works over both
    // the AGSL and fallback backdrops, before the text, controls and focus ring.
    private var searchVeilPaint: Paint? = null

    internal fun updateSearchMaterial(collapse: Float) {
        if (!liquidGlass) return
        val p = collapse.coerceIn(0f, 1f)
        // Smooth ends; the same scroll position always produces the same finish.
        val density = (40f * p * p * (3f - 2f * p) + 0.5f).toInt()
        if ((searchVeilPaint?.alpha ?: 0) == density) return
        val veil = searchVeilPaint ?: Paint(Paint.ANTI_ALIAS_FLAG).also {
            it.color = glassTintColor
            searchVeilPaint = it
        }
        veil.alpha = density
        innerRimPaint.alpha = 255 - density
        strokePaint.alpha = 255 - density
        invalidate()
    }

    private var blurSource: View? = null

    // API 31+ 零拷贝纯 GPU RenderNode 管线状态
    private var backdropNode: Any? = null
    private var liquidShader: Any? = null
    private var cachedBlurEffect: Any? = null
    private var cachedBlurPx = -1f
    private var effectDirty = true
    private var effectWidth = 0
    private var effectHeight = 0
    private var hasHardwareCapture = false
    private var hasDrawnHardwareNode = false
    private var isRecordingSelf = false

    // 陀螺仪流光向量 + 触控水波纹折射状态
    private var lightDirX = -0.36f
    private var lightDirY = -0.93f
    private var rippleX = 0f
    private var rippleY = 0f
    private var rippleProgress = 0f
    private var rippleStrength = 0f
    private var rippleAnimator: ValueAnimator? = null
    private val rippleFallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val tiltListener = TiltMotionHub.Listener { tx, ty ->
        if (cream || !isShown || alpha <= 0.02f) return@Listener
        val lx = -0.36f + tx * 0.76f
        val ly = -0.93f + ty * 0.36f
        val len = hypot(lx.toDouble(), ly.toDouble()).toFloat().coerceAtLeast(0.001f)
        lightDirX = lx / len
        lightDirY = ly / len
        effectDirty = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasHardwareCapture) {
            updateHardwareEffectOnly()
        }
    }

    // API 24–30 轻量软件回退状态
    private var captureBitmap: Bitmap? = null
    private var captureCanvas: Canvas? = null
    private var blurBitmap: Bitmap? = null
    private var blurPixels: IntArray = IntArray(0)
    private var blurTemp: IntArray = IntArray(0)
    private var lastCaptureAt = 0L
    private var lastFingerprint = 0L
    private var hasSoftwareCapture = false
    private var pendingSelfDraw = false
    private val settleRunnable = Runnable {
        if (isAttachedToWindow && isShown && alpha > 0.02f && width > 0 && height > 0) {
            captureSoftwareBlur()
        }
    }

    private val clipPath = Path()
    private val rectF = RectF()
    private val strokeRectF = RectF()
    private val innerRimRectF = RectF()
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val selfLoc = IntArray(2)
    private val srcLoc = IntArray(2)
    private val relOffset = FloatArray(2)

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = glassTintColor
        style = Paint.Style.FILL
    }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val innerRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density * 1.1f
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.resources.displayMetrics.density * 1.05f
    }

    private val preDrawListener = ViewTreeObserver.OnPreDrawListener {
        if (cream || globalCapturingDepth > 0) return@OnPreDrawListener true
        if (!isShown || alpha <= 0.02f || width <= 0 || height <= 0) return@OnPreDrawListener true

        if (canUseHardwarePipeline()) {
            // 零节流、零延迟：在当前帧 performDraw() 之前直接更新 GPU RenderNode，
            // RenderThread 自动同帧同步并合入脏区，无需重复 invalidate()，既满帧又零静止耗电。
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val ew = effectiveWidth()
                val updated = ew > 0 && recordHardwareBackdrop(ew, height)
                if (updated && !hasDrawnHardwareNode) {
                    invalidate()
                }
            }
            return@OnPreDrawListener true
        }

        // API 24–30 软件降级路径：16ms 同步 + 内容指纹防静止循环
        if (pendingSelfDraw) return@OnPreDrawListener true
        val now = SystemClock.uptimeMillis()
        if (now - lastCaptureAt >= 16L) {
            removeCallbacks(settleRunnable)
            captureSoftwareBlur()
        } else {
            removeCallbacks(settleRunnable)
            postDelayed(settleRunnable, 18L)
        }
        true
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                val w = effectiveWidth()
                val h = view.height
                if (w <= 0 || h <= 0) return
                val r = (cornerRadiusDp * resources.displayMetrics.density).coerceAtMost(h * 0.5f)
                outline.setRoundRect(0, 0, w, h, r)
            }
        }
        if (liquidGlass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            outlineAmbientShadowColor = 0x260F2042
            outlineSpotShadowColor = 0x3D0F2042
        }
        if (!cream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            backdropNode = runCatching { RenderNode("YuanyuanLiquidGlass") }.getOrNull()
        }
        if (!cream && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            liquidShader = runCatching { RuntimeShader(LIQUID_GLASS_AGSL) }.getOrNull()
        }
    }

    private fun canUseHardwarePipeline(): Boolean =
        !cream &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            backdropNode != null &&
            isHardwareAccelerated

    fun attachBlurSource(source: View) {
        if (cream) return
        if (blurSource === source) return
        detachPreDrawListener()
        blurSource = source
        hasHardwareCapture = false
        hasSoftwareCapture = false
        lastFingerprint = 0L
        if (isAttachedToWindow) {
            attachPreDrawListener()
            post { refreshBackdropInitial() }
        }
    }

    private fun effectiveWidth(): Int {
        val raw = width
        if (raw <= 0) return 0
        val minW = height.coerceAtLeast(1).coerceAtMost(raw)
        return (raw - trailingInsetPx.toInt()).coerceIn(minW, raw)
    }

    private fun refreshBackdropInitial() {
        val ew = effectiveWidth()
        if (!isAttachedToWindow || ew <= 0 || height <= 0 || blurSource == null) return
        if (canUseHardwarePipeline() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (recordHardwareBackdrop(ew, height)) {
                invalidate()
            }
        } else if (!cream) {
            captureSoftwareBlur()
        }
    }

    /** 从触控坐标荡开一圈真实 AGSL 光学水波折射涟漪（460ms 自然消散）。 */
    fun triggerTouchRipple(xPx: Float, yPx: Float, strength: Float = 1f) {
        if (cream || width <= 0 || height <= 0) return
        rippleAnimator?.cancel()
        rippleX = xPx.coerceIn(0f, width.toFloat())
        rippleY = yPx.coerceIn(0f, height.toFloat())
        val targetStrength = strength.coerceIn(0.1f, 1.3f)
        rippleStrength = targetStrength
        rippleProgress = 0f
        rippleAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 460L
            interpolator = AppleMotion.EASE_OUT
            addUpdateListener { anim ->
                rippleProgress = anim.animatedValue as Float
                rippleStrength = targetStrength
                effectDirty = true
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasHardwareCapture) {
                    updateHardwareEffectOnly()
                } else {
                    pendingSelfDraw = true
                    invalidate()
                }
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    rippleStrength = 0f
                    rippleProgress = 0f
                    effectDirty = true
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && hasHardwareCapture) {
                        updateHardwareEffectOnly()
                    } else {
                        invalidate()
                    }
                }
            })
            start()
        }
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        val intercepted = onInterceptDockTouch?.invoke(ev) == true
        return intercepted || super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (onDockTouch?.invoke(event) == true) return true
        return super.onTouchEvent(event)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attachPreDrawListener()
        if (!cream && !context.isTelevision() && visibility == VISIBLE) {
            TiltMotionHub.register(context, tiltListener)
        }
        if (width > 0 && height > 0 && blurSource != null) {
            post { refreshBackdropInitial() }
        }
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (cream || !isAttachedToWindow || context.isTelevision()) return
        if (visibility == VISIBLE) {
            TiltMotionHub.register(context, tiltListener)
        } else {
            TiltMotionHub.unregister(tiltListener)
        }
    }

    override fun onDetachedFromWindow() {
        TiltMotionHub.unregister(tiltListener)
        rippleAnimator?.cancel()
        rippleAnimator = null
        rippleStrength = 0f
        removeCallbacks(settleRunnable)
        detachPreDrawListener()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (backdropNode as? RenderNode)?.apply {
                setRenderEffect(null)
                discardDisplayList()
            }
        }
        cachedBlurEffect = null
        cachedBlurPx = -1f
        effectDirty = true
        hasHardwareCapture = false
        hasDrawnHardwareNode = false

        captureBitmap?.recycle()
        captureBitmap = null
        captureCanvas = null
        blurBitmap?.recycle()
        blurBitmap = null
        hasSoftwareCapture = false
        lastFingerprint = 0L
        pendingSelfDraw = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildPaths()
        rebuildGradients()
        effectDirty = true
        if (w > 0 && h > 0 && blurSource != null) {
            post { refreshBackdropInitial() }
        }
    }

    private fun attachPreDrawListener() {
        val observer = blurSource?.viewTreeObserver ?: return
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(preDrawListener)
            observer.addOnPreDrawListener(preDrawListener)
        }
    }

    private fun detachPreDrawListener() {
        val observer = blurSource?.viewTreeObserver ?: return
        if (observer.isAlive) {
            observer.removeOnPreDrawListener(preDrawListener)
        }
    }

    private fun rebuildPaths() {
        val w = effectiveWidth().toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val r = (cornerRadiusDp * resources.displayMetrics.density).coerceAtMost(h * 0.5f)
        rectF.set(0f, 0f, w, h)
        val inset = strokePaint.strokeWidth * 0.5f
        strokeRectF.set(inset, inset, w - inset, h - inset)
        val innerInset = strokePaint.strokeWidth + innerRimPaint.strokeWidth * 0.45f
        innerRimRectF.set(innerInset, innerInset, w - innerInset, h - innerInset)
        clipPath.reset()
        clipPath.addRoundRect(rectF, r, r, Path.Direction.CW)
    }

    private fun rebuildGradients() {
        if (cream) {
            strokePaint.shader = null
            strokePaint.color = strokeColorTop
            return
        }
        val h = height.toFloat().coerceAtLeast(1f)
        if (liquidGlass) {
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x6EFFFFFF, 0x1EFFFFFF, 0x00FFFFFF, 0x14DCEBFF),
                floatArrayOf(0f, 0.22f, 0.70f, 1f),
                Shader.TileMode.CLAMP
            )
            innerRimPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0xF5FFFFFF.toInt(), 0x58FFFFFF, 0x10FFFFFF, 0x94FFFFFF.toInt()),
                floatArrayOf(0f, 0.18f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
            strokePaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(strokeColorTop, 0x1C0F2042, strokeColorBottom),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
        } else {
            sheenPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x2EFFFFFF, 0x0BFFFFFF, 0x00FFFFFF, 0x14000000),
                floatArrayOf(0f, 0.34f, 0.72f, 1f),
                Shader.TileMode.CLAMP
            )
            innerRimPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0x45FFFFFF, 0x10FFFFFF, 0x00FFFFFF, 0x1EFFFFFF),
                floatArrayOf(0f, 0.3f, 0.75f, 1f),
                Shader.TileMode.CLAMP
            )
            strokePaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(strokeColorTop, 0x22FFFFFF, strokeColorBottom),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP
            )
        }
    }

    /**
     * 精确亚像素坐标偏移计算：避免快速滚动或顶栏平滑折叠时因整数取整产生 1px 抖动。
     */
    /**
     * 精确亚像素坐标偏移计算：沿视图树逐级累加精确浮点坐标，彻底消除嵌套多层或平滑形变时的 1px 抖动。
     */
    private fun computeRelativeOffset(source: View, out: FloatArray) {
        var sx = 0f
        var sy = 0f
        var v: View? = this
        while (v != null) {
            sx += v.left + v.translationX
            sy += v.top + v.translationY
            val p = v.parent as? View
            if (p != null) {
                sx -= p.scrollX
                sy -= p.scrollY
            }
            v = p
        }
        var tx = 0f
        var ty = 0f
        var s: View? = source
        while (s != null) {
            tx += s.left + s.translationX
            ty += s.top + s.translationY
            val p = s.parent as? View
            if (p != null) {
                tx -= p.scrollX
                ty -= p.scrollY
            }
            s = p
        }
        out[0] = sx - tx
        out[1] = sy - ty
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun recordHardwareBackdrop(w: Int, h: Int): Boolean {
        val source = blurSource ?: return false
        val node = backdropNode as? RenderNode ?: return false
        if (isRecordingSelf || globalCapturingDepth > 0 || w <= 0 || h <= 0 || source.width <= 0 || source.height <= 0) {
            return false
        }

        isRecordingSelf = true
        globalCapturingDepth++
        try {
            computeRelativeOffset(source, relOffset)
            val dx = relOffset[0]
            val dy = relOffset[1]

            node.setPosition(0, 0, w, h)
            node.clipToBounds = true
            val rec = node.beginRecording(w, h)
            try {
                rec.drawColor(if (liquidGlass) 0xFFEAF3FE.toInt() else 0xFF0B0D14.toInt())
                rec.translate(-dx, -dy)
                // 精准裁切到玻璃自身区域（带 6dp 模糊采边余量），让 RecyclerView 跳过全部屏外海报绘制。
                val pad = 6f * resources.displayMetrics.density
                rec.clipRect(dx - pad, dy - pad, dx + w + pad, dy + h + pad)
                source.draw(rec)
            } finally {
                node.endRecording()
            }

            ensureHardwareRenderEffect(node, w, h)
            hasHardwareCapture = true
            return true
        } catch (_: Throwable) {
            return false
        } finally {
            globalCapturingDepth--
            isRecordingSelf = false
        }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun updateHardwareEffectOnly() {
        val node = backdropNode as? RenderNode ?: return
        val w = effectiveWidth()
        val h = height
        if (w <= 0 || h <= 0) return
        ensureHardwareRenderEffect(node, w, h)
        invalidate()
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun ensureHardwareRenderEffect(node: RenderNode, w: Int, h: Int) {
        if (!effectDirty && effectWidth == w && effectHeight == h) return
        val density = resources.displayMetrics.density
        val r = (cornerRadiusDp * density).coerceAtMost(h * 0.5f)
        val isPill = r >= 12f * density
        // Android RenderEffect 传入的是高斯 sigma；2.4dp/3.2dp 既清澈通透又彻底无块状锯齿
        val blurPx = (if (isPill) 2.4f else 3.2f) * density

        val blurEffect = if (cachedBlurEffect != null && cachedBlurPx == blurPx) {
            cachedBlurEffect as RenderEffect
        } else {
            RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP).also {
                cachedBlurEffect = it
                cachedBlurPx = blurPx
            }
        }

        val finalEffect = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val shader = liquidShader as? RuntimeShader
            if (shader != null) {
                shader.setFloatUniform("uViewSize", w.toFloat(), h.toFloat())
                shader.setFloatUniform("uRadius", r)
                shader.setFloatUniform("uDensity", density)
                shader.setFloatUniform("uBevel", if (isPill) 22f * density else 13f * density)
                shader.setFloatUniform("uRefract", if (isPill) 13f * density else 7.5f * density)
                shader.setFloatUniform("uDispersion", if (isPill) 1.35f * density else 0.75f * density)
                shader.setFloatUniform("uIsLight", if (liquidGlass) 1f else 0f)
                shader.setFloatUniform("uFocusCenter", focusCenterX, 0.5f)
                shader.setFloatUniform("uLightDir", lightDirX, lightDirY)
                shader.setFloatUniform("uRipple", rippleX, rippleY, rippleProgress, rippleStrength)
                shader.setFloatUniform("uDragBoost", dragIntensity)
                val shaderEffect = RenderEffect.createRuntimeShaderEffect(shader, "backdrop")
                RenderEffect.createChainEffect(shaderEffect, blurEffect)
            } else {
                blurEffect
            }
        } else {
            blurEffect
        }

        node.setRenderEffect(finalEffect)
        effectWidth = w
        effectHeight = h
        effectDirty = false
    }

    private fun captureSoftwareBlur() {
        val source = blurSource ?: return
        if (isRecordingSelf || globalCapturingDepth > 0 || width <= 0 || height <= 0 || source.width <= 0 || source.height <= 0) return
        val scale = 0.13f
        val bw = max(16, (width * scale).toInt()).coerceAtMost(160)
        val bh = max(10, (height * scale).toInt()).coerceAtMost(80)

        val needAlloc = captureBitmap?.let { it.isRecycled || it.width != bw || it.height != bh } ?: true ||
            blurBitmap?.let { it.isRecycled || it.width != bw || it.height != bh } ?: true
        if (needAlloc) {
            captureBitmap?.recycle()
            blurBitmap?.recycle()
            hasSoftwareCapture = false
            lastFingerprint = 0L
            val createdCapture = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            captureBitmap = createdCapture
            captureCanvas = Canvas(createdCapture)
            blurBitmap = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            blurPixels = IntArray(bw * bh)
            blurTemp = IntArray(bw * bh)
        }
        val capBmp = captureBitmap ?: return
        val outBmp = blurBitmap ?: return
        val canvas = captureCanvas ?: return

        isRecordingSelf = true
        globalCapturingDepth++
        lastCaptureAt = SystemClock.uptimeMillis()
        try {
            computeRelativeOffset(source, relOffset)
            val dx = relOffset[0]
            val dy = relOffset[1]

            canvas.save()
            capBmp.eraseColor(if (liquidGlass) 0xFFEAF3FE.toInt() else 0xFF0B0D14.toInt())
            canvas.scale(bw.toFloat() / width.toFloat(), bh.toFloat() / height.toFloat())
            canvas.translate(-dx, -dy)
            source.draw(canvas)
            canvas.restore()

            capBmp.getPixels(blurPixels, 0, bw, 0, 0, bw, bh)
            val fp = computeFingerprint(bw, bh, dx.toInt(), dy.toInt(), blurPixels)
            if (hasSoftwareCapture && fp == lastFingerprint) return

            fastBoxBlurPixels(blurPixels, blurTemp, bw, bh, radius = 2, passes = 1)
            outBmp.setPixels(blurPixels, 0, bw, 0, 0, bw, bh)
            lastFingerprint = fp
            hasSoftwareCapture = true
            pendingSelfDraw = true
            invalidate()
        } catch (_: Throwable) {
            // 任何离屏绘制异常均安全降级为多层半透镜面玻璃
        } finally {
            globalCapturingDepth--
            isRecordingSelf = false
        }
    }

    private fun computeFingerprint(bw: Int, bh: Int, dx: Int, dy: Int, pixels: IntArray): Long {
        var fp = -3750763034362895579L
        fp = (fp xor bw.toLong()) * 1099511628211L
        fp = (fp xor bh.toLong()) * 1099511628211L
        fp = (fp xor dx.toLong()) * 1099511628211L
        fp = (fp xor dy.toLong()) * 1099511628211L
        val total = pixels.size
        val step = max(1, total / 48)
        var i = 0
        while (i < total) {
            fp = (fp xor pixels[i].toLong()) * 1099511628211L
            i += step
        }
        return fp
    }

    override fun draw(canvas: Canvas) {
        // 仅拦截自身直接递归，绝不因其他玻璃视图正在离屏录制而清空本视图及其子控件的 RenderNode 缓存！
        if (isRecordingSelf) return
        pendingSelfDraw = false
        val w = effectiveWidth()
        val h = height
        if (w <= 0 || h <= 0) {
            if (trailingInsetPx > 0.5f) {
            val childSave = canvas.save()
            canvas.clipPath(clipPath)
            super.draw(canvas)
            canvas.restoreToCount(childSave)
        } else {
            super.draw(canvas)
        }
            return
        }
        val density = resources.displayMetrics.density
        val r = (cornerRadiusDp * density).coerceAtMost(h * 0.5f)

        val drewHardwareAgsl = !cream &&
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            canvas.isHardwareAccelerated &&
            drawHardwareNode(canvas, w, h, r)

        if (!drewHardwareAgsl) {
            val save = canvas.save()
            canvas.clipPath(clipPath)
            val bmp = blurBitmap?.takeIf { hasSoftwareCapture && !it.isRecycled }
            if (bmp != null) {
                srcRect.set(0, 0, bmp.width, bmp.height)
                dstRect.set(0, 0, w, h)
                canvas.drawBitmap(bmp, srcRect, dstRect, bitmapPaint)
            }
            canvas.drawRoundRect(rectF, r, r, tintPaint)
            if (!cream) {
                canvas.drawRoundRect(rectF, r, r, sheenPaint)
                val innerR = (r - strokePaint.strokeWidth).coerceAtLeast(0f)
                canvas.drawRoundRect(innerRimRectF, innerR, innerR, innerRimPaint)
                if (rippleStrength > 0.01f) {
                    val fade = (1f - rippleProgress).coerceIn(0f, 1f)
                    val maxR = max(w * 0.45f, h * 1.8f)
                    rippleFallbackPaint.color = if (liquidGlass) 0xFFFFFFFF.toInt() else 0xFF93C5FD.toInt()
                    rippleFallbackPaint.strokeWidth = (2.6f * fade + 0.6f) * density
                    rippleFallbackPaint.alpha = (fade * rippleStrength * 160f).toInt().coerceIn(0, 255)
                    canvas.drawCircle(rippleX, rippleY, rippleProgress * maxR, rippleFallbackPaint)
                }
            }
            canvas.restoreToCount(save)
        }

        searchVeilPaint?.let { if (it.alpha > 0) canvas.drawRoundRect(rectF, r, r, it) }
        if (trailingInsetPx > 0.5f) {
            val childSave = canvas.save()
            canvas.clipPath(clipPath)
            super.draw(canvas)
            canvas.restoreToCount(childSave)
        } else {
            super.draw(canvas)
        }

        if (r > 0.5f) {
            canvas.drawRoundRect(strokeRectF, r, r, strokePaint)
        } else if (!cream) {
            val y = h - strokePaint.strokeWidth * 0.5f
            canvas.drawLine(0f, y, w.toFloat(), y, strokePaint)
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun drawHardwareNode(canvas: Canvas, w: Int, h: Int, r: Float): Boolean {
        val node = backdropNode as? RenderNode ?: return false
        if (!hasHardwareCapture) {
            if (globalCapturingDepth > 0) {
                // 其他玻璃视图正在录制时跳过嵌套录制，先绘制半透底色与全部子控件，随后立即补录自身 GPU 底图
                post { refreshBackdropInitial() }
                return false
            }
            if (!recordHardwareBackdrop(w, h)) return false
        } else if (effectDirty || effectWidth != w || effectHeight != h) {
            ensureHardwareRenderEffect(node, w, h)
        }
        val useAgslAlphaClip = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && liquidShader != null
        return try {
            if (useAgslAlphaClip) {
                // API 33+：AGSL 片元着色器直接输出 SDF 亚像素抗锯齿圆角 Alpha，省去 GPU 模板裁切开销
                canvas.drawRenderNode(node)
            } else {
                // API 31–32：GPU 高斯模糊 + 浅色晶莹高光叠层
                val save = canvas.save()
                canvas.clipPath(clipPath)
                canvas.drawRenderNode(node)
                canvas.drawRoundRect(rectF, r, r, tintPaint)
                canvas.drawRoundRect(rectF, r, r, sheenPaint)
                val innerR = (r - strokePaint.strokeWidth).coerceAtLeast(0f)
                canvas.drawRoundRect(innerRimRectF, innerR, innerR, innerRimPaint)
                canvas.restoreToCount(save)
            }
            if (globalCapturingDepth == 0) {
                hasDrawnHardwareNode = true
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun fastBoxBlurPixels(pixels: IntArray, temp: IntArray, w: Int, h: Int, radius: Int, passes: Int = 1) {
        if (w <= 2 || h <= 2) return
        val window = radius * 2 + 1
        repeat(passes) {
            for (y in 0 until h) {
                val row = y * w
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -radius..radius) {
                    val px = pixels[row + i.coerceIn(0, w - 1)]
                    sr += (px ushr 16) and 0xFF
                    sg += (px ushr 8) and 0xFF
                    sb += px and 0xFF
                }
                for (x in 0 until w) {
                    temp[row + x] = Color.rgb(sr / window, sg / window, sb / window)
                    val outPx = pixels[row + (x - radius).coerceIn(0, w - 1)]
                    val inPx = pixels[row + (x + radius + 1).coerceIn(0, w - 1)]
                    sr += ((inPx ushr 16) and 0xFF) - ((outPx ushr 16) and 0xFF)
                    sg += ((inPx ushr 8) and 0xFF) - ((outPx ushr 8) and 0xFF)
                    sb += (inPx and 0xFF) - (outPx and 0xFF)
                }
            }
            for (x in 0 until w) {
                var sr = 0
                var sg = 0
                var sb = 0
                for (i in -radius..radius) {
                    val px = temp[i.coerceIn(0, h - 1) * w + x]
                    sr += (px ushr 16) and 0xFF
                    sg += (px ushr 8) and 0xFF
                    sb += px and 0xFF
                }
                for (y in 0 until h) {
                    pixels[y * w + x] = Color.rgb(sr / window, sg / window, sb / window)
                    val outPx = temp[(y - radius).coerceIn(0, h - 1) * w + x]
                    val inPx = temp[(y + radius + 1).coerceIn(0, h - 1) * w + x]
                    sr += ((inPx ushr 16) and 0xFF) - ((outPx ushr 16) and 0xFF)
                    sg += ((inPx ushr 8) and 0xFF) - ((outPx ushr 8) and 0xFF)
                    sb += (inPx and 0xFF) - (outPx and 0xFF)
                }
            }
        }
    }

    companion object {
        private var globalCapturingDepth = 0

        private const val LIQUID_GLASS_AGSL = """
            uniform shader backdrop;
            uniform float2 uViewSize;
            uniform float uRadius;
            uniform float uDensity;
            uniform float uBevel;
            uniform float uRefract;
            uniform float uDispersion;
            uniform float uIsLight;
            uniform float2 uFocusCenter;
            uniform float2 uLightDir;
            uniform float4 uRipple;
            uniform float uDragBoost;

            float sdRound(float2 p, float2 b, float r) {
                float2 q = abs(p) - b + float2(r);
                return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
            }

            half4 main(float2 fragCoord) {
                float2 halfSize = max(uViewSize * 0.5, float2(1.0));
                float r = clamp(uRadius, 0.0, min(halfSize.x, halfSize.y));
                float2 p = fragCoord - halfSize;
                float sdf = sdRound(p, halfSize, r);

                // 亚像素抗锯齿圆角 Alpha（纯 GPU 零 clipPath 裁切）
                float aa = clamp(0.5 - sdf, 0.0, 1.0);
                if (aa <= 0.001) {
                    return half4(0.0);
                }

                float2 grad = float2(
                    sdRound(p + float2(1.5, 0.0), halfSize, r) - sdRound(p - float2(1.5, 0.0), halfSize, r),
                    sdRound(p + float2(0.0, 1.5), halfSize, r) - sdRound(p - float2(0.0, 1.5), halfSize, r)
                );
                float2 N = grad / max(length(grad), 0.0001);

                float dpx = max(uDensity, 1.0);
                float distIn = max(-sdf, 0.0);
                float edgeT = clamp(1.0 - distIn / max(uBevel, 1.0), 0.0, 1.0);
                // 凸透镜边缘非线性曲率：外缘弯曲明显、中段清澈通透
                float rimCurve = pow(edgeT, 2.5);

                float xNorm = clamp(fragCoord.x / max(uViewSize.x, 1.0), 0.0, 1.0);
                float yNorm = clamp(fragCoord.y / max(uViewSize.y, 1.0), 0.0, 1.0);
                float lensDelta = (xNorm - uFocusCenter.x) * 3.8;
                float focusGlow = exp(-lensDelta * lensDelta);

                float2 refracted = fragCoord - N * (rimCurve * uRefract * (1.0 + 0.22 * uDragBoost * focusGlow));

                // 拖动时的局部水滴透镜微放大折射
                if (uDragBoost > 0.01) {
                    float2 dFocus = fragCoord - float2(uFocusCenter.x * uViewSize.x, uViewSize.y * 0.5);
                    float fDist = length(dFocus) / max(uViewSize.y * 0.85, 1.0);
                    float lensFalloff = exp(-fDist * fDist * 1.45) * uDragBoost;
                    refracted -= dFocus * (0.11 * lensFalloff);
                }

                // 触控水波纹光学折射：直接扭曲底层海报并带出清亮波峰高光
                float rippleHighlight = 0.0;
                if (uRipple.w > 0.005) {
                    float2 dRip = fragCoord - uRipple.xy;
                    float distRip = length(dRip);
                    float maxR = max(uViewSize.x * 0.46, uViewSize.y * 2.1);
                    float waveR = uRipple.z * maxR;
                    float band = 16.0 * dpx;
                    float rippleDelta = (distRip - waveR) / band;
                    float envelope = exp(-rippleDelta * rippleDelta) * (1.0 - uRipple.z) * uRipple.w;
                    float ring = sin((distRip - waveR) / (4.5 * dpx) * 3.14159) * envelope;
                    float2 ripDir = dRip / max(distRip, 0.001);
                    refracted -= ripDir * (ring * 5.0 * dpx);
                    rippleHighlight = max(ring, 0.0) * 0.13;
                }

                float disp = rimCurve * uDispersion * (1.0 + 0.30 * uDragBoost * focusGlow);
                float2 lo = float2(0.5);
                float2 hi = max(uViewSize - float2(0.5), float2(1.0));

                float2 cR = clamp(refracted - N * disp, lo, hi);
                float2 cG = clamp(refracted, lo, hi);
                float2 cB = clamp(refracted + N * disp, lo, hi);

                half3 bg = half3(
                    backdrop.eval(cR).r,
                    backdrop.eval(cG).g,
                    backdrop.eval(cB).b
                );

                float luma = dot(float3(bg), float3(0.299, 0.587, 0.114));

                // 动态陀螺仪光源向量（主光 + 对侧水晶折射焦散光）
                float2 L1 = normalize(uLightDir);
                float2 L2 = -L1;
                float rimBand = (1.0 - smoothstep(0.25 * dpx, 3.0 * dpx, distIn));
                float specMain = pow(max(dot(N, L1), 0.0), 1.45);
                float specBack = pow(max(dot(N, L2), 0.0), 2.0);
                float innerDepth = smoothstep(1.2 * dpx, 4.6 * dpx, distIn) *
                                   (1.0 - smoothstep(4.6 * dpx, 10.5 * dpx, distIn));

                half3 col;
                if (uIsLight > 0.5) {
                    half3 vibrant = half3(clamp(mix(float3(luma), float3(bg), 1.30) + float3(0.025, 0.032, 0.042), 0.0, 1.0));
                    half3 crystal = half3(0.955, 0.982, 1.0);
                    float darkBoost = (1.0 - smoothstep(0.05, 0.42, luma));
                    float baseTint = mix(0.16, 0.40, darkBoost);
                    float rimTint = mix(0.03, 0.16, darkBoost);
                    float tintAlpha = mix(baseTint, rimTint, rimCurve);
                    col = mix(vibrant, crystal, half(tintAlpha));
                    float topSheen = (1.0 - smoothstep(0.0, 0.26, yNorm)) * 0.105;
                    float bottomCaustic = smoothstep(0.78, 1.0, yNorm) * 0.07;
                    col += half3(topSheen + rippleHighlight);
                    col = mix(col, half3(0.84, 0.94, 1.0), half(bottomCaustic));
                    col -= half3(innerDepth * 0.042);
                    float rimHighlight = rimBand * (specMain * 0.65 + specBack * 0.30) * (0.93 + 0.14 * focusGlow);
                    col += half3(rimHighlight);
                } else {
                    half3 vibrant = half3(clamp(mix(float3(luma), float3(bg), 1.18), 0.0, 1.0));
                    half3 obsidian = half3(0.068, 0.084, 0.138);
                    float tintAlpha = mix(0.46, 0.24, rimCurve);
                    col = mix(vibrant, obsidian, half(tintAlpha));
                    float topSheen = (1.0 - smoothstep(0.0, 0.32, yNorm)) * 0.10;
                    col += half3(topSheen + rippleHighlight * 0.7);
                    col -= half3(innerDepth * 0.05);
                    float rimHighlight = rimBand * (specMain * 0.46 + specBack * 0.21) * (0.90 + 0.10 * focusGlow);
                    col += half3(rimHighlight);
                }
                half a = half(aa);
                return half4(clamp(col, half3(0.0), half3(1.0)) * a, a);
            }
        """
    }
}
