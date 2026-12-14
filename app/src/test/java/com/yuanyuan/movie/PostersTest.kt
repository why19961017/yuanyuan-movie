package com.yuanyuan.movie

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.util.Base64
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.CoverFingerprint
import com.yuanyuan.movie.ui.Posters
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PostersTest {

    private val png = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",
        Base64.DEFAULT
    )

    @Test
    fun localPosterLoadsAndCaches() {
        val server = ServerSocket(0)
        thread {
            while (!server.isClosed) runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isBlank()) break
                    }
                    val body = png
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: image/png\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    socket.getOutputStream().write(head.toByteArray())
                    socket.getOutputStream().write(body)
                    socket.getOutputStream().flush()
                }
            }
        }
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Posters.init(ctx)
        val url = "http://127.0.0.1:${server.localPort}/a.png"
        println("POSTERS bytes=${Posters.downloadForTest(url)?.size}")

        val iv = ImageView(ctx)
        Posters.load(iv, url, fallbackText = "远")
        shadowOf(Looper.getMainLooper()).idle()
        println("POSTERS drawable=${iv.drawable?.javaClass?.simpleName}")
        assert(Posters.downloadForTest(url) != null)
        server.close()
    }

    @Test
    fun lowResPosterUpscalesToArgb8888AndHdKeepsNativeSize() {
        val small = Bitmap.createBitmap(270, 382, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.rgb(220, 120, 70))
        }
        val smallBytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val enhanced = Posters.decodeForTest(smallBytes)
        assertNotNull(enhanced)
        assertEquals(540, enhanced!!.width)
        assertEquals(764, enhanced.height)
        assertEquals(Bitmap.Config.ARGB_8888, enhanced.config)

        val blur = Posters.createBackdropBlur(enhanced)
        assertEquals(96, blur.width)
        assertEquals(Bitmap.Config.ARGB_8888, blur.config)

        val hd = Bitmap.createBitmap(540, 810, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.rgb(40, 80, 140))
        }
        val hdBytes = ByteArrayOutputStream().also { hd.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val decodedHd = Posters.decodeForTest(hdBytes)
        assertNotNull(decodedHd)
        assertEquals(540, decodedHd!!.width)
        assertEquals(810, decodedHd.height)
        assertEquals(Bitmap.Config.ARGB_8888, decodedHd.config)
    }

    @Test
    fun targetSizeDownsamplingAndRgb565ReduceMemory() {
        val large = Bitmap.createBitmap(1200, 1800, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.rgb(60, 110, 170))
        }
        val jpegBytes = ByteArrayOutputStream().also { large.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val downsampled = Posters.decodeForTest(jpegBytes, maxWidth = 360, maxHeight = 540, preferRgb565 = true)
        assertNotNull(downsampled)
        assertTrue("应按目标尺寸降采样，实际宽=${downsampled!!.width}", downsampled.width <= 600)
        assertEquals(Bitmap.Config.RGB_565, downsampled.config)
    }

    @Test
    fun groupMoviesPrefersHighResPosterSource() {
        val lowRes = Movie(
            name = "测试电影",
            year = "2026",
            type = "电影",
            doubanId = 901L,
            pic = "https://fffgood.com/upload/vod/low.jpg",
            vodId = "1",
            sourceKey = "ffzy",
            sourceName = "非凡资源",
            time = 2000L
        )
        val highRes = Movie(
            name = "测试电影",
            year = "2026",
            type = "电影",
            doubanId = 901L,
            pic = "https://img.ukuapi88.com/upload/vod/hd.webp",
            vodId = "2",
            sourceKey = "ukuzy",
            sourceName = "优质资源",
            time = 1000L
        )
        val groups = CmsApi.groupMovies(listOf(lowRes, highRes))
        assertEquals(1, groups.size)
        assertEquals(highRes.pic, groups.first().movie.pic)
        val candidates = CmsApi.posterCandidates(groups.first())
        assertTrue(candidates.first() == highRes.pic)
        assertEquals(2, candidates.size)
    }

    @Test
    fun identicalCoverImagesCanMergeAcrossUrlsWithoutJoiningConflictingWorks() {
        val colors = List(9) { index -> Color.rgb(30 + index * 18, 110 + index * 4, 200 - index * 10) }
        val signature = CoverFingerprint(666, 0b101001L, colors)
        val resized = CoverFingerprint(667, 0b101000L, colors.toList())
        val first = Movie(name = "烟火城", sourceKey = "first", vodId = "1", type = "剧情片",
            pic = "https://first.invalid/small.png", coverFingerprint = signature)
        val second = first.copy(sourceKey = "second", vodId = "2", type = "动漫",
            pic = "https://second.invalid/high.webp", coverFingerprint = resized)
        assertEquals(2, CmsApi.groupMovies(listOf(first, second)).single().sourceCount)
        assertEquals(2, CmsApi.groupMovies(listOf(first.copy(year = "1998"), second.copy(year = "2024"))).size)
        assertEquals(2, CmsApi.groupMovies(listOf(first, second.copy(type = "电影预告"))).size)
        assertFalse(signature.matches(resized.copy(colors = List(9) { Color.WHITE })))
    }
}
