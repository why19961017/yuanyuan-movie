package com.yuanyuan.movie.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.widget.ImageView
import kotlin.math.abs

/**
 * 海报解码、按目标尺寸降采样、低清 2× Catmull-Rom 锐化与背景柔光模糊模块。
 */
internal object PosterDecoder {

    const val MAX_DECODE_WIDTH = 720
    const val MAX_DECODE_HEIGHT = 2048
    private const val COMPACT_BUCKET_WIDTH = 360
    private const val COMPACT_BUCKET_HEIGHT = 540

    data class DecodeSpec(val maxWidth: Int, val maxHeight: Int, val preferRgb565: Boolean) {
        val suffix: String
            get() = buildString {
                if (maxWidth < MAX_DECODE_WIDTH || maxHeight < MAX_DECODE_HEIGHT) {
                    append("@").append(maxWidth).append("x").append(maxHeight)
                }
                if (preferRgb565) append(":565")
            }
    }

    fun resolveDecodeSpec(view: ImageView, blurred: Boolean, preferRgb565: Boolean): DecodeSpec {
        if (blurred) return DecodeSpec(COMPACT_BUCKET_WIDTH, COMPACT_BUCKET_HEIGHT, false)
        val rawW = view.width.takeIf { it > 0 } ?: view.layoutParams?.width?.takeIf { it > 0 } ?: 0
        val rawH = view.height.takeIf { it > 0 } ?: view.layoutParams?.height?.takeIf { it > 0 } ?: 0
        val compact = (rawW in 1..400) || (rawH in 1..560)
        return if (compact) {
            DecodeSpec(COMPACT_BUCKET_WIDTH, COMPACT_BUCKET_HEIGHT, preferRgb565)
        } else {
            DecodeSpec(MAX_DECODE_WIDTH, MAX_DECODE_HEIGHT, preferRgb565)
        }
    }

    fun decode(
        bytes: ByteArray,
        maxWidth: Int = MAX_DECODE_WIDTH,
        maxHeight: Int = MAX_DECODE_HEIGHT,
        preferRgb565: Boolean = false
    ): Bitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val targetW = maxWidth.coerceIn(180, MAX_DECODE_WIDTH)
        val targetH = maxHeight.coerceIn(180, MAX_DECODE_HEIGHT)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetW && bounds.outHeight / (sample * 2) >= targetH) {
            sample *= 2
        }
        while (bounds.outWidth / (sample * 2) >= MAX_DECODE_WIDTH || bounds.outHeight / sample > MAX_DECODE_HEIGHT) {
            sample *= 2
        }
        val preferredConfig = if (preferRgb565) Bitmap.Config.RGB_565 else Bitmap.Config.ARGB_8888
        val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = preferredConfig
        }) ?: return null
        if (raw.width >= targetW && raw.height >= targetH) raw else enhanceLowResPoster(raw, preferRgb565)
    }.getOrNull()

    /**
     * 对低分辨率（< 440px 宽）的采集站缩略图在后台线程做 2× Catmull-Rom 三次插值 + 亮度反锐化掩模，
     * 避免系统硬件双线性放大导致海报文案与五官发糊。
     */
    fun enhanceLowResPoster(src: Bitmap, preferRgb565: Boolean = false): Bitmap {
        val w = src.width
        val h = src.height
        if (w !in 80..440 || h !in 80..760) return src
        return runCatching {
            val w2 = w * 2
            val h2 = h * 2
            val pixels = IntArray(w * h)
            src.getPixels(pixels, 0, w, 0, 0, w, h)

            val horiz = IntArray(w2 * h)
            for (y in 0 until h) {
                val row = y * w
                val outRow = y * w2
                for (x in 0 until w) {
                    val pm1 = pixels[row + (if (x > 0) x - 1 else 0)]
                    val p0 = pixels[row + x]
                    val p1 = pixels[row + (if (x + 1 < w) x + 1 else w - 1)]
                    val p2 = pixels[row + (if (x + 2 < w) x + 2 else w - 1)]
                    horiz[outRow + x * 2] = cubicQuarter(pm1, p0, p1, p2)
                    horiz[outRow + x * 2 + 1] = cubicThreeQuarter(pm1, p0, p1, p2)
                }
            }

            val up = IntArray(w2 * h2)
            for (y in 0 until h) {
                val ym1 = (if (y > 0) y - 1 else 0) * w2
                val y0 = y * w2
                val yp1 = (if (y + 1 < h) y + 1 else h - 1) * w2
                val yp2 = (if (y + 2 < h) y + 2 else h - 1) * w2
                val o0 = (y * 2) * w2
                val o1 = (y * 2 + 1) * w2
                for (x in 0 until w2) {
                    val pm1 = horiz[ym1 + x]
                    val p0 = horiz[y0 + x]
                    val p1 = horiz[yp1 + x]
                    val p2 = horiz[yp2 + x]
                    up[o0 + x] = cubicQuarter(pm1, p0, p1, p2)
                    up[o1 + x] = cubicThreeQuarter(pm1, p0, p1, p2)
                }
            }

            val lum = IntArray(w2 * h2)
            for (i in up.indices) {
                val c = up[i]
                val r = (c ushr 16) and 0xFF
                val g = (c ushr 8) and 0xFF
                val b = c and 0xFF
                lum[i] = (77 * r + 150 * g + 29 * b) ushr 8
            }

            val sharpened = up.copyOf()
            for (y in 1 until h2 - 1) {
                val row = y * w2
                for (x in 1 until w2 - 1) {
                    val i = row + x
                    val blur = (
                        4 * lum[i] +
                            2 * (lum[i - 1] + lum[i + 1] + lum[i - w2] + lum[i + w2]) +
                            lum[i - w2 - 1] + lum[i - w2 + 1] + lum[i + w2 - 1] + lum[i + w2 + 1]
                        ) ushr 4
                    val diff = lum[i] - blur
                    if (abs(diff) > 3) {
                        val delta = ((diff * 9) shr 4).coerceIn(-26, 26)
                        val c = up[i]
                        val a = (c ushr 24) and 0xFF
                        val r = (((c ushr 16) and 0xFF) + delta).coerceIn(0, 255)
                        val g = (((c ushr 8) and 0xFF) + delta).coerceIn(0, 255)
                        val b = ((c and 0xFF) + delta).coerceIn(0, 255)
                        sharpened[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }

            val outConfig = if (preferRgb565 && src.config == Bitmap.Config.RGB_565) {
                Bitmap.Config.RGB_565
            } else {
                Bitmap.Config.ARGB_8888
            }
            Bitmap.createBitmap(w2, h2, outConfig).apply {
                setPixels(sharpened, 0, w2, 0, 0, w2, h2)
                if (this !== src) src.recycle()
            }
        }.getOrElse { src }
    }

    private fun cubicQuarter(pm1: Int, p0: Int, p1: Int, p2: Int): Int {
        val a = (((p0 ushr 24) and 0xFF) * 3 + ((p1 ushr 24) and 0xFF)) ushr 2
        val r = ((-9 * ((pm1 ushr 16) and 0xFF) + 111 * ((p0 ushr 16) and 0xFF) + 29 * ((p1 ushr 16) and 0xFF) - 3 * ((p2 ushr 16) and 0xFF) + 64) shr 7).coerceIn(0, 255)
        val g = ((-9 * ((pm1 ushr 8) and 0xFF) + 111 * ((p0 ushr 8) and 0xFF) + 29 * ((p1 ushr 8) and 0xFF) - 3 * ((p2 ushr 8) and 0xFF) + 64) shr 7).coerceIn(0, 255)
        val b = ((-9 * (pm1 and 0xFF) + 111 * (p0 and 0xFF) + 29 * (p1 and 0xFF) - 3 * (p2 and 0xFF) + 64) shr 7).coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun cubicThreeQuarter(pm1: Int, p0: Int, p1: Int, p2: Int): Int {
        val a = (((p0 ushr 24) and 0xFF) + ((p1 ushr 24) and 0xFF) * 3) ushr 2
        val r = ((-3 * ((pm1 ushr 16) and 0xFF) + 29 * ((p0 ushr 16) and 0xFF) + 111 * ((p1 ushr 16) and 0xFF) - 9 * ((p2 ushr 16) and 0xFF) + 64) shr 7).coerceIn(0, 255)
        val g = ((-3 * ((pm1 ushr 8) and 0xFF) + 29 * ((p0 ushr 8) and 0xFF) + 111 * ((p1 ushr 8) and 0xFF) - 9 * ((p2 ushr 8) and 0xFF) + 64) shr 7).coerceIn(0, 255)
        val b = ((-3 * (pm1 and 0xFF) + 29 * (p0 and 0xFF) + 111 * (p1 and 0xFF) - 9 * (p2 and 0xFF) + 64) shr 7).coerceIn(0, 255)
        return (a shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** 为首页轮播与详情页顶图生成柔光暗化氛围背景，避免小图拉满屏产生像素颗粒感。 */
    fun createBackdropBlur(src: Bitmap): Bitmap = runCatching {
        val bw = 96
        val bh = (src.height * bw / src.width.coerceAtLeast(1)).coerceIn(64, 160)
        val small = Bitmap.createScaledBitmap(src, bw, bh, true)
        val work = if (small === src) src.copy(Bitmap.Config.ARGB_8888, false) else small
        val pixels = IntArray(bw * bh)
        work.getPixels(pixels, 0, bw, 0, 0, bw, bh)
        if (work !== src) work.recycle()

        val tmp = IntArray(bw * bh)
        val radius = 5
        val div = radius * 2 + 1
        repeat(2) { pass ->
            for (y in 0 until bh) {
                val row = y * bw
                for (x in 0 until bw) {
                    var sr = 0; var sg = 0; var sb = 0
                    for (dx in -radius..radius) {
                        val c = pixels[row + (x + dx).coerceIn(0, bw - 1)]
                        sr += (c ushr 16) and 0xFF
                        sg += (c ushr 8) and 0xFF
                        sb += c and 0xFF
                    }
                    tmp[row + x] = (0xFF shl 24) or ((sr / div) shl 16) or ((sg / div) shl 8) or (sb / div)
                }
            }
            for (y in 0 until bh) {
                val row = y * bw
                for (x in 0 until bw) {
                    var sr = 0; var sg = 0; var sb = 0
                    for (dy in -radius..radius) {
                        val c = tmp[(y + dy).coerceIn(0, bh - 1) * bw + x]
                        sr += (c ushr 16) and 0xFF
                        sg += (c ushr 8) and 0xFF
                        sb += c and 0xFF
                    }
                    var r = sr / div
                    var g = sg / div
                    var b = sb / div
                    if (pass == 1) {
                        r = (r * 165) shr 8
                        g = (g * 165) shr 8
                        b = (b * 165) shr 8
                    }
                    pixels[row + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, bw, 0, 0, bw, bh)
        }
    }.getOrElse { src }
}
