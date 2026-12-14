package com.yuanyuan.movie

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OfflineLibrary
import com.yuanyuan.movie.data.OfflinePrepareService
import com.yuanyuan.movie.data.OfflinePreparations
import com.yuanyuan.movie.data.PlayLine
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class OfflinePreparationRecoveryTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Test fun interruptedBatchResumesOnceAndStopsAfterFailure() = verifyRecovery()

    @Test fun queuedRequestMissingFromIndexIsRetried() = verifyRecovery(requestId = "not-indexed")

    @Test fun forbiddenForegroundStartDoesNotConsumeTheRetry() = verifyRecovery(denyFirstStart = true)

    private fun verifyRecovery(requestId: String? = null, denyFirstStart: Boolean = false) {
        val line = PlayLine("主线", listOf(Episode("第1集", "https://recover.invalid/1.mp4")))
        val movie = Movie(name = "恢复样片", type = "国产剧", year = "2026", vodId = "1",
            sourceKey = "recover", sourceApi = "https://recover.invalid/api", directLines = listOf(line))
        val detail = MovieDetail(movie, listOf(line))
        val group = MovieGroup(movie, listOf(movie))
        val label = OfflineDownloads.episodeLabel(movie, line, line.episodes.single())
        val id = OfflineLibrary.preparationKey(label)
        val batch = OfflinePreparations.Batch("batch-recover", detail, group, 0, listOf(0),
            attempts = 0, at = System.currentTimeMillis())
        val phase = if (requestId == null) OfflinePreparations.Phase.FINDING else OfflinePreparations.Phase.QUEUED
        val entry = OfflinePreparations.Entry(id, label, System.currentTimeMillis(), phase = phase,
            requestId = requestId, batchId = batch.id, episodeIndex = 0)

        val prefs = context.getSharedPreferences("offline_preparations", Context.MODE_PRIVATE)
        prefs.edit()
            .putString("entries", Json.gson.toJson(listOf(entry)))
            .putString("batches", Json.gson.toJson(mapOf(batch.id to batch)))
            .commit()
        resetOfflinePreparationMemory()

        val calls = AtomicInteger()
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            calls.incrementAndGet()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(404).message("fixture").body("".toResponseBody()).build()
        }.build()
        try {
            if (denyFirstStart) {
                val denied = object : ContextWrapper(context) {
                    override fun getApplicationContext(): Context = this
                    override fun startForegroundService(service: Intent): android.content.ComponentName? =
                        throw IllegalStateException("foreground start denied")
                }
                OfflinePreparations.recover(denied)
                assertEquals(0, calls.get())
                val persisted = Json.gson.fromJson(prefs.getString("batches", null), com.google.gson.JsonObject::class.java)
                assertEquals(0, persisted.getAsJsonObject(batch.id).get("attempts").asInt)
            }
            OfflinePreparations.recover(context)
            await {
                OfflinePreparations.visible(context, emptySet()).any { it.phase == OfflinePreparations.Phase.FAILED } &&
                    !OfflinePreparations.hasActive(context)
            }
            assertFalse(OfflinePreparations.hasActive(context))
            val firstCalls = calls.get()
            assertTrue("恢复应真正尝试准备一次", firstCalls > 0)

            // 再调用一次不能因为旧批次反复重试。
            OfflinePreparations.recover(context)
            Thread.sleep(300)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(calls.get() - firstCalls <= 1)
            assertFalse(OfflinePreparations.hasActive(context))
        } finally {
            CmsApi.testClient = null
            OfflinePreparations.remove(context, OfflinePreparations.visible(context, emptySet()))
            OfflinePrepareService.stop()
            prefs.edit().clear().commit()
            resetOfflinePreparationMemory()
        }
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + 6_000_000_000L
        while (System.nanoTime() < deadline) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(20)
        }
        assertTrue(check())
    }
}

internal fun resetOfflinePreparationMemory() {
    listOf("items", "batches").forEach { name ->
        OfflinePreparations::class.java.getDeclaredField(name).apply { isAccessible = true }
            .set(OfflinePreparations, null)
    }
}
