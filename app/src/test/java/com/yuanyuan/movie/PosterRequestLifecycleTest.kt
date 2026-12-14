package com.yuanyuan.movie

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.widget.ImageView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.ui.Posters
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class PosterRequestLifecycleTest {
    @Test fun duplicateTargetsShareOneCallAndLastCancellationStopsIt() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        Posters.init(context)
        val calls = AtomicInteger()
        val call = AtomicReference<Call>()
        val release = CountDownLatch(1)
        Posters.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            call.set(chain.call())
            release.await(3, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(503).message("offline fixture").body("".toResponseBody()).build()
        }.build()
        val first = ImageView(context)
        val second = ImageView(context)
        val url = "https://audit.invalid/" + UUID.randomUUID() + ".png"
        try {
            Posters.load(first, url, fallbackText = "甲")
            Posters.load(second, url, fallbackText = "乙")
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (call.get() == null && System.nanoTime() < deadline) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(10)
            }
            assertNotNull(call.get())
            assertEquals(1, calls.get())
            assertFalse(first.drawable is BitmapDrawable)
            Posters.cancel(first)
            shadowOf(Looper.getMainLooper()).idle()
            assertFalse(call.get().isCanceled())
            Posters.cancel(second)
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(call.get().isCanceled())
        } finally {
            Posters.cancel(first)
            Posters.cancel(second)
            release.countDown()
            Posters.testClient = null
        }
    }
}
