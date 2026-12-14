package com.yuanyuan.movie.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.view.View
import android.widget.ImageView
import androidx.annotation.DrawableRes
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.CoverFingerprint
import com.yuanyuan.movie.data.Http
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.awaitBody
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.lang.ref.WeakReference
import java.net.URI
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * 海报加载门面：相同 URL 共用下载，最后一个可见目标离开时取消排队及底层连接；
 * 内存缓存、100MB 磁盘缓存、目标尺寸解码与封面指纹去重分别由独立子模块承担。
 */
object Posters {
    internal var testClient: OkHttpClient? = null

    private val client by lazy {
        Http.base.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .callTimeout(6, TimeUnit.SECONDS)
            .build()
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val slots = Semaphore(6)
    private val memoryCache = PosterMemoryCache()
    private val diskCache = PosterDiskCache()

    private data class SharedRequest(val result: Deferred<Bitmap?>, var users: Int = 0)
    private data class Target(
        val key: String,
        val url: String,
        val job: Job,
        val listener: View.OnAttachStateChangeListener
    )

    private val requests = mutableMapOf<String, SharedRequest>()
    private val targets = WeakHashMap<ImageView, Target>()
    @Volatile private var generation = 0

    fun init(context: Context) {
        diskCache.init(context)
    }

    fun trimMemory(level: Int) {
        memoryCache.trimMemory(level)
    }

    fun loadBlurred(
        view: ImageView,
        url: String?,
        fallbackUrls: List<String> = emptyList(),
        @DrawableRes placeholder: Int = R.drawable.bg_poster_placeholder,
        fallbackText: String? = null
    ) = load(
        view = view,
        url = url,
        placeholder = placeholder,
        fallbackText = fallbackText,
        fallbackUrls = fallbackUrls,
        blurred = true
    )

    fun load(
        view: ImageView,
        url: String?,
        @DrawableRes placeholder: Int = R.drawable.bg_poster_placeholder,
        fallbackText: String? = null,
        fallbackUrls: List<String> = emptyList(),
        blurred: Boolean = false,
        preferRgb565: Boolean = false
    ) {
        if (!diskCache.isInitialized()) init(view.context)
        memoryCache.pruneExpiredFailures()
        val orderedCandidates = buildList {
            url?.trim()?.takeIf { it.isNotBlank() }?.let(::add)
            fallbackUrls.forEach { u ->
                val cleaned = u.trim()
                if (cleaned.isNotBlank() && cleaned !in this) add(cleaned)
            }
        }
        // 主地址已处于失败冷却期时，直接顺延到下一个未失效候选地址，不再白白退回纯文字占位。
        val effectivePrimary = orderedCandidates.firstOrNull { !memoryCache.isFailed(it) }
            ?: orderedCandidates.firstOrNull().orEmpty()
        val remainingFallbacks = orderedCandidates.filter { it != effectivePrimary && !memoryCache.isFailed(it) }
        val spec = PosterDecoder.resolveDecodeSpec(view, blurred, preferRgb565)
        val cacheKey = if (effectivePrimary.isBlank()) "" else effectivePrimary + spec.suffix
        val tagKey = if (blurred) "blur:$effectivePrimary" else cacheKey
        if (targets[view]?.let { it.key == tagKey && it.job.isActive } == true) return
        cancel(view)
        view.setTag(R.id.poster_tag_key, tagKey)
        if (effectivePrimary.isNotBlank()) {
            val hit = memoryCache.getBitmap(tagKey)
                ?: if (!blurred && spec.suffix.isNotEmpty()) memoryCache.getBitmap(effectivePrimary) else null
            hit?.let {
                view.animate().cancel()
                view.alpha = 1f
                view.setImageBitmap(it)
                return
            }
        }
        val cachedHd = if (blurred && effectivePrimary.isNotBlank()) {
            memoryCache.getBitmap(effectivePrimary) ?: memoryCache.getBitmap(cacheKey)
        } else null
        applyPlaceholder(view, placeholder, fallbackText, blurred)
        if (effectivePrimary.isBlank()) return

        if (cachedHd != null) {
            scheduleBlurredFromCached(view, effectivePrimary, tagKey, placeholder, fallbackText, remainingFallbacks, cachedHd)
            return
        }
        if (memoryCache.isFailed(effectivePrimary)) return

        val shared = requests.getOrPut(cacheKey) {
            val epoch = generation
            SharedRequest(scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                slots.withPermit {
                    try {
                        withTimeoutOrNull(12_000) { fetch(effectivePrimary, cacheKey, spec, epoch, remainingFallbacks) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        null
                    }
                }
            })
        }
        shared.users++
        val reference = WeakReference(view)
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (targets[v]?.listener === this) {
                    load(v as ImageView, effectivePrimary, placeholder, fallbackText, remainingFallbacks, blurred, preferRgb565)
                }
            }
            override fun onViewDetachedFromWindow(v: View) {
                targets[v]?.job?.cancel()
            }
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val bitmap = shared.result.await()
                val image = reference.get()
                if (bitmap == null) memoryCache.markFailed(effectivePrimary)
                if (bitmap != null && image?.getTag(R.id.poster_tag_key) == tagKey) {
                    if (blurred) {
                        val blurBmp = memoryCache.getBitmap(tagKey) ?: withContext(Dispatchers.Default) {
                            PosterDecoder.createBackdropBlur(bitmap)
                        }.also { memoryCache.putBitmap(tagKey, it) }
                        if (image.getTag(R.id.poster_tag_key) == tagKey) {
                            image.setImageBitmap(blurBmp)
                            fadeInImage(image)
                        }
                    } else {
                        image.setImageBitmap(bitmap)
                        fadeInImage(image)
                    }
                }
            } finally {
                shared.users--
                if (shared.users == 0) {
                    if (requests[cacheKey] === shared) requests.remove(cacheKey)
                    if (!shared.result.isCompleted) shared.result.cancel()
                }
                reference.get()?.let { image ->
                    if (targets[image]?.listener === listener && image.isAttachedToWindow) {
                        targets.remove(image)
                        image.removeOnAttachStateChangeListener(listener)
                    }
                }
            }
        }
        targets[view] = Target(tagKey, effectivePrimary, job, listener)
        view.addOnAttachStateChangeListener(listener)
        job.start()
    }

    private fun applyPlaceholder(view: ImageView, @DrawableRes placeholder: Int, fallbackText: String?, blurred: Boolean) {
        val placeholderStyle = when {
            blurred && view.context.isLiquidGlassTheme() -> PlaceholderStyle.LIQUID_GLASS_DARK
            blurred || view.context.isNightModeUi() -> PlaceholderStyle.DARK
            view.context.isLiquidGlassTheme() -> PlaceholderStyle.LIQUID_GLASS
            else -> PlaceholderStyle.CREAM
        }
        val resolvedPlaceholder = if (placeholder == R.drawable.bg_poster_placeholder) {
            view.context.themeDrawableRes(R.attr.yyBgPosterPlaceholder).takeIf { it != 0 } ?: placeholder
        } else placeholder
        if (fallbackText.isNullOrBlank()) view.setImageResource(resolvedPlaceholder)
        else view.setImageDrawable(LetterPlaceholder(fallbackText, placeholderStyle))
    }

    private fun scheduleBlurredFromCached(
        view: ImageView,
        effectivePrimary: String,
        tagKey: String,
        @DrawableRes placeholder: Int,
        fallbackText: String?,
        remainingFallbacks: List<String>,
        cachedHd: Bitmap
    ) {
        val reference = WeakReference(view)
        val epoch = generation
        val listener = object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) {
                if (targets[v]?.listener === this) {
                    load(v as ImageView, effectivePrimary, placeholder, fallbackText, remainingFallbacks, true)
                }
            }
            override fun onViewDetachedFromWindow(v: View) {
                targets[v]?.job?.cancel()
            }
        }
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val blurBmp = withContext(Dispatchers.Default) { PosterDecoder.createBackdropBlur(cachedHd) }
                if (epoch == generation) memoryCache.putBitmap(tagKey, blurBmp)
                val image = reference.get()
                if (image?.getTag(R.id.poster_tag_key) == tagKey) {
                    image.setImageBitmap(blurBmp)
                }
            } finally {
                reference.get()?.let { image ->
                    if (targets[image]?.listener === listener && image.isAttachedToWindow) {
                        targets.remove(image)
                        image.removeOnAttachStateChangeListener(listener)
                    }
                }
            }
        }
        targets[view] = Target(tagKey, effectivePrimary, job, listener)
        view.addOnAttachStateChangeListener(listener)
        job.start()
    }

    fun cancel(view: ImageView) {
        view.animate().cancel()
        view.alpha = 1f
        targets.remove(view)?.let {
            view.removeOnAttachStateChangeListener(it.listener)
            it.job.cancel()
        }
        view.setTag(R.id.poster_tag_key, null)
    }

    suspend fun clear() {
        withContext(Dispatchers.Main.immediate) {
            generation++
            targets.keys.toList().forEach(::cancel)
            requests.values.forEach { it.result.cancel() }
            requests.clear()
            memoryCache.clear()
        }
        withContext(Dispatchers.IO) { diskCache.clear() }
    }

    private suspend fun fetch(
        url: String,
        cacheKey: String,
        spec: PosterDecoder.DecodeSpec,
        epoch: Int,
        fallbackUrls: List<String>
    ): Bitmap? {
        memoryCache.getBitmap(cacheKey)?.let { return it }
        if (spec.suffix.isNotEmpty()) memoryCache.getBitmap(url)?.let { return it }
        val cached = diskCache.readBytes(url)
        if (cached != null) {
            PosterDecoder.decode(cached, spec.maxWidth, spec.maxHeight, spec.preferRgb565)?.let {
                if (epoch == generation) memoryCache.putBitmap(cacheKey, it)
                return it
            }
        }
        if (epoch == generation) diskCache.deleteIfPresent(url)

        val candidates = (listOf(url) + fallbackUrls)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        for (candidate in candidates) {
            val origin = runCatching {
                URI(candidate).let { it.scheme + "://" + it.host + "/" }
            }.getOrDefault("")
            val headers = listOf(
                mapOf("User-Agent" to CmsApi.UA, "Accept" to "*/*"),
                mapOf("User-Agent" to CmsApi.UA, "Accept" to "*/*", "Referer" to origin),
                emptyMap()
            )
            for (values in headers) {
                val bytes = imageBytes(candidate, values, PosterDiskCache.MAX_IMAGE_BYTES) ?: continue
                val bitmap = PosterDecoder.decode(bytes, spec.maxWidth, spec.maxHeight, spec.preferRgb565) ?: continue
                if (url == candidate && epoch == generation && memoryCache.getFingerprint(url) == null) {
                    PosterFingerprint.fingerprint(bitmap)?.let { memoryCache.putFingerprint(url, it) }
                }
                if (epoch == generation) {
                    memoryCache.putBitmap(cacheKey, bitmap)
                    diskCache.writeBytes(url, bytes)
                }
                return bitmap
            }
        }
        return null
    }

    private suspend fun imageBytes(url: String, headers: Map<String, String>, limit: Long): ByteArray? = try {
        val request = Request.Builder().url(url).apply {
            headers.forEach { (key, value) -> if (value.isNotBlank()) header(key, value) }
        }.build()
        (testClient ?: client).newCall(request).awaitBody { response ->
            if (!response.isSuccessful) return@awaitBody null
            val body = response.body ?: return@awaitBody null
            if (body.contentLength() > limit) return@awaitBody null
            val input = body.source()
            if (input.request(limit + 1)) return@awaitBody null
            input.readByteArray()
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    internal suspend fun identifyDuplicateCovers(groups: List<MovieGroup>): Map<String, CoverFingerprint> =
        PosterFingerprint.identifyDuplicateCovers(groups, memoryCache, ::imageBytes)

    internal fun fingerprint(bitmap: Bitmap): CoverFingerprint? = PosterFingerprint.fingerprint(bitmap)

    internal fun decodeForTest(
        bytes: ByteArray,
        maxWidth: Int = PosterDecoder.MAX_DECODE_WIDTH,
        maxHeight: Int = PosterDecoder.MAX_DECODE_HEIGHT,
        preferRgb565: Boolean = false
    ): Bitmap? = PosterDecoder.decode(bytes, maxWidth, maxHeight, preferRgb565)

    internal fun enhanceLowResPoster(src: Bitmap, preferRgb565: Boolean = false): Bitmap =
        PosterDecoder.enhanceLowResPoster(src, preferRgb565)

    internal fun createBackdropBlur(src: Bitmap): Bitmap = PosterDecoder.createBackdropBlur(src)

    internal fun downloadForTest(url: String): ByteArray? = runCatching {
        val request = Request.Builder().url(url).header("User-Agent", CmsApi.UA).build()
        (testClient ?: client).newCall(request).execute().use { if (it.isSuccessful) it.body?.bytes() else null }
    }.getOrNull()

    private fun fadeInImage(view: ImageView) {
        view.animate().cancel()
        view.alpha = 0.25f
        view.animate()
            .alpha(1f)
            .setDuration(220)
            .setInterpolator(AppleMotion.EASE_OUT)
            .start()
    }

    private fun Context.isNightModeUi(): Boolean {
        val mode = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK
        return mode == android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    private enum class PlaceholderStyle { LIQUID_GLASS, LIQUID_GLASS_DARK, CREAM, DARK }

    /** 占位直接绘制，避免每个片名在主线程分配位图；按三套主题匹配冰川蓝、深蓝夜幕、暖杏色或深曜石渐变。 */
    private class LetterPlaceholder(text: String, private val style: PlaceholderStyle = PlaceholderStyle.DARK) : Drawable() {
        private val letter = text.trim().take(1).ifBlank { "影" }
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: Canvas) {
            val colors = when (style) {
                PlaceholderStyle.LIQUID_GLASS -> intArrayOf(0xFFEBF3FD.toInt(), 0xFFDCE9FA.toInt(), 0xFFCFE0F7.toInt())
                PlaceholderStyle.LIQUID_GLASS_DARK -> intArrayOf(0xFF1F304D.toInt(), 0xFF132038.toInt(), 0xFF0C1526.toInt())
                PlaceholderStyle.CREAM -> intArrayOf(0xFFF3EAE0.toInt(), 0xFFEADFD0.toInt(), 0xFFE1D4C2.toInt())
                PlaceholderStyle.DARK -> intArrayOf(0xFF212638.toInt(), 0xFF151926.toInt(), 0xFF0E111B.toInt())
            }
            paint.shader = LinearGradient(
                bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(),
                colors,
                null, Shader.TileMode.CLAMP
            )
            canvas.drawRect(bounds, paint)
            paint.shader = null
            paint.color = when (style) {
                PlaceholderStyle.LIQUID_GLASS -> 0x660F52BA
                PlaceholderStyle.LIQUID_GLASS_DARK -> 0x408CC4FF
                PlaceholderStyle.CREAM -> 0x66884122
                PlaceholderStyle.DARK -> 0x55FFA563
            }
            paint.textSize = bounds.width() * 0.42f
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(letter, bounds.exactCenterX(), bounds.exactCenterY() - (paint.descent() + paint.ascent()) / 2, paint)
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha; invalidateSelf() }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter; invalidateSelf() }
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.OPAQUE
    }
}
