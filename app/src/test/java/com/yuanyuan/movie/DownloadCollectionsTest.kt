package com.yuanyuan.movie

import android.content.Context
import android.content.DialogInterface
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OfflineLibrary
import com.yuanyuan.movie.data.OfflinePreparations
import com.yuanyuan.movie.data.PlayLine
import com.yuanyuan.movie.ui.OfflineActivity
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.library.DownloadAdapter
import com.yuanyuan.movie.ui.library.LibraryFragment
import com.yuanyuan.movie.ui.showOfflineDownloadPicker
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DownloadCollectionsTest {
    @Before fun clearPreparations() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        resetOfflinePreparationMemory()
        app.getSharedPreferences("offline_preparations", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun twoOlderCachedEpisodesShareOneCardAndOpenTheSelectedEpisode() {
        val workKey = "旧剧\u001f2024\u001f剧集"
        val first = cachedItem("two", "旧剧（2024年）", "第02集", 1, workKey = workKey)
        val second = cachedItem("twelve", "旧剧", "第12集", 2, workKey = workKey)
        val controller = Robolectric.buildActivity(OfflineActivity::class.java).create().start()
        try {
            val activity = controller.get()
            val library = library(activity)
            ReflectionHelpers.setField(library, "downloadSnapshot", listOf(first, second))
            render(library)
            val list = activity.findViewById<RecyclerView>(R.id.list)
            val adapter = list.adapter as DownloadAdapter
            await { adapter.currentList.size == 1 && adapter.currentList.single().action == "选集" }
            assertEquals("旧剧", adapter.currentList.single().title)
            assertEquals("已下载 2/2 集", adapter.currentList.single().meta)
            click(adapter, list, 0)
            await { adapter.currentList.map { it.title } == listOf("第02集", "第12集") }
            click(adapter, list, 1)
            val play = shadowOf(activity).nextStartedActivity
            assertEquals(PlayerActivity::class.java.name, play.component?.className)
            assertEquals("twelve", play.getStringExtra(PlayerActivity.EXTRA_OFFLINE_ID))
        } finally { controller.stop().destroy() }
    }

    @Test fun sameTitleWithConflictingWorkIdsOrFormatsStaysSeparate() {
        val matches = listOf(
            cachedItem("series1", "长夜", "第1集", 1, workId = 101L),
            cachedItem("series2", "长夜", "第2集", 2, workId = 202L),
            cachedItem("film", "长夜", "正片", 3, type = "剧情片", workId = 303L)
        )
        assertEquals(3, OfflineLibrary.works(matches, emptyList()).size)
    }

    @Test fun selectAllUsesTheCurrentLevelAndCancelKeepsTheDownloads() {
        val controller = Robolectric.buildActivity(OfflineActivity::class.java).create().start()
        try {
            val activity = controller.get()
            val library = library(activity)
            val batchKey = "批量测试剧\u001f2024\u001f剧集"
            ReflectionHelpers.setField(library, "downloadSnapshot", listOf(
                cachedItem("a1", "批量测试剧", "第1集", 2, workKey = batchKey),
                cachedItem("a2", "批量测试剧", "第2集", 3, workKey = batchKey),
                cachedItem("b", "测试电影", "正片", 1, type = "剧情片")
            ))
            render(library)
            val list = activity.findViewById<RecyclerView>(R.id.list)
            val adapter = list.adapter as DownloadAdapter
            val multi = activity.findViewById<View>(R.id.btnDownloadSelect)
            val all = activity.findViewById<TextView>(R.id.btnDownloadSelectAll)
            val remove = activity.findViewById<View>(R.id.btnDownloadDeleteSelected)
            val counter = activity.findViewById<TextView>(R.id.tvCounter)
            await { adapter.currentList.size == 2 }

            multi.performClick()
            assertFalse(remove.isEnabled)
            await { adapter.currentList.all { it.selected == false } }
            click(adapter, list, 0)
            assertEquals("已选 1 部", counter.text.toString())
            all.performClick()
            assertEquals("取消全选", all.text.toString())
            await { adapter.currentList.all { it.selected == true } }
            all.performClick()
            assertFalse(remove.isEnabled)
            all.performClick()

            remove.performClick()
            var dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals("将删除所选的 3 项本地缓存和下载任务。", dialog.findViewById<TextView>(android.R.id.message)?.text?.toString())
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals("已选 2 部", counter.text.toString())
            activity.onBackPressedDispatcher.onBackPressed()
            assertEquals("2 部", counter.text.toString())
            await { adapter.currentList.firstOrNull()?.action == "选集" }

            click(adapter, list, 0)
            await { adapter.currentList.map { it.id } == listOf("a1", "a2") }
            multi.performClick()
            all.performClick()
            assertEquals("已选 2 项", counter.text.toString())
            remove.performClick()
            dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals("将删除所选的 2 项本地缓存和下载任务。", dialog.findViewById<TextView>(android.R.id.message)?.text?.toString())
            dialog.dismiss()
        } finally { controller.stop().destroy() }
    }

    @Test fun holdingSeriesDeletesItsPreparingEpisodesAndKeepsTheOtherWork() {
        val controller = Robolectric.buildActivity(OfflineActivity::class.java).create().start()
        val app = ApplicationProvider.getApplicationContext<Context>()
        val gate = CountDownLatch(1)
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            gate.await(10, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("fixture")
                .body("".toResponseBody()).build()
        }.build()
        fun prepare(title: String, type: String, vararg names: String) {
            val line = PlayLine("主线", names.mapIndexed { index, name ->
                Episode(name, "https://preparing.invalid/$index.mp4")
            })
            val movie = Movie(name = title, year = "2024", type = type, directLines = listOf(line))
            OfflinePreparations.start(app, MovieDetail(movie, listOf(line)), MovieGroup(movie, listOf(movie)),
                0, line.episodes.indices.toList())
        }
        val titles = setOf("整剧删除样片", "保留样片")
        try {
            val activity = controller.get()
            val library = library(activity)
            prepare("整剧删除样片", "国产剧", "第1集", "第2集")
            prepare("保留样片", "剧情片", "正片")
            render(library)
            val list = activity.findViewById<RecyclerView>(R.id.list)
            val adapter = list.adapter as DownloadAdapter
            await { adapter.currentList.map { it.title }.toSet() == titles }
            val holder = adapter.onCreateViewHolder(list, 0)
            adapter.onBindViewHolder(holder, adapter.currentList.indexOfFirst { it.title == "整剧删除样片" })
            assertTrue(holder.itemView.performLongClick())
            val dialog = ShadowDialog.getLatestDialog() as AlertDialog
            assertEquals("将删除《整剧删除样片》的 2 项本地缓存和下载任务。",
                dialog.findViewById<TextView>(android.R.id.message)?.text?.toString())
            assertEquals(3, OfflinePreparations.visible(app, emptySet()).size)
            dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            await { adapter.currentList.singleOrNull()?.title == "保留样片" }
            gate.countDown()
            await { OfflinePreparations.visible(app, emptySet()).singleOrNull()?.terminal == true }
            assertEquals("保留样片", OfflinePreparations.visible(app, emptySet()).single().label.title)
        } finally {
            gate.countDown()
            OfflinePreparations.remove(app, OfflinePreparations.visible(app, emptySet()).filter { it.label.title in titles })
            CmsApi.testClient = null
            controller.stop().destroy()
        }
    }

    @Test fun confirmingDownloadShowsComparisonAndFailureInTheDownloadsPage() {
        val controller = Robolectric.buildActivity(OfflineActivity::class.java).create().start()
        val gate = CountDownLatch(1)
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            gate.await(10, TimeUnit.SECONDS)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("fixture")
                .body("".toResponseBody()).build()
        }.build()
        val app = ApplicationProvider.getApplicationContext<Context>()
        val line = PlayLine("主线", listOf(Episode("正片", "https://preparing.invalid/one.mp4")))
        val movie = Movie(name = "准备状态样片", type = "剧情片", year = "2026",
            vodId = "1", sourceKey = "test", directLines = listOf(line))
        val label = OfflineDownloads.episodeLabel(movie, line, line.episodes.single())
        val key = OfflineLibrary.preparationKey(label)
        try {
            val activity = controller.get()
            val library = library(activity)
            activity.showOfflineDownloadPicker(MovieDetail(movie, listOf(line)), MovieGroup(movie, listOf(movie)), 0, 0)
            val picker = ShadowDialog.getLatestDialog() as AlertDialog
            picker.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertEquals(OfflineActivity::class.java.name, shadowOf(activity).nextStartedActivity?.component?.className)
            val adapter = activity.findViewById<RecyclerView>(R.id.list).adapter as DownloadAdapter
            await {
                render(library)
                adapter.currentList.singleOrNull()?.status?.contains("正在比较下载画质 · 0/1") == true
            }
            gate.countDown()
            await {
                render(library)
                adapter.currentList.singleOrNull()?.status?.contains("未能加入下载") == true
            }
            assertTrue(adapter.currentList.single().deletable)
        } finally {
            gate.countDown()
            OfflinePreparations.remove(app, OfflinePreparations.visible(app, emptySet()).filter { it.id == key })
            CmsApi.testClient = null
            controller.stop().destroy()
        }
    }

    @Test fun olderPreparationWithoutABatchRemainsVisibleAsInterrupted() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        val entry = mapOf("id" to "legacy", "label" to mapOf(
            "title" to "旧版准备任务", "episode" to "第1集", "year" to "2024", "type" to "国产剧"
        ), "at" to 1L, "phase" to "FINDING")
        app.getSharedPreferences("offline_preparations", Context.MODE_PRIVATE).edit()
            .putString("entries", Json.gson.toJson(listOf(entry))).commit()

        OfflinePreparations.recover(app)

        val saved = OfflinePreparations.visible(app, emptySet()).single()
        assertEquals("legacy", saved.id)
        assertEquals(OfflinePreparations.Phase.INTERRUPTED, saved.phase)
        assertEquals("旧版准备任务", saved.label.title)
    }

    @Test fun legacyDownloadsWithoutVerifiableIdentityStaySeparate() {
        val works = OfflineLibrary.works(listOf(
            cachedItem("legacy1", "旧剧", "第1集", 1),
            cachedItem("legacy2", "旧剧", "第2集", 2)
        ), emptyList())
        assertEquals(2, works.size)
        assertTrue(works.all { it.episodes.size == 1 })
    }

    @Test fun legacyDownloadLabelUsesTrustedPlaybackResolution() {
        val item = cachedItem("legacy-size", "旧剧", "第1集", 1, workKey = "旧剧\u001f2024\u001f剧集")
        val works = OfflineLibrary.works(listOf(item), emptyList(), mapOf(item.request.id to (1920 to 1080)))
        assertEquals("1080p", works.single().episodes.single().label.resolution)
    }

    @Test fun differentWorkKeysDoNotMergeEvenWhenTitleYearAndTypeMatch() {
        val works = OfflineLibrary.works(listOf(
            cachedItem("one", "旧剧", "第1集", 1, workKey = "旧剧\u001f2024\u001f剧集\u001fsrc:a"),
            cachedItem("two", "旧剧", "第2集", 2, workKey = "旧剧\u001f2024\u001f剧集\u001fsrc:b")
        ), emptyList())
        assertEquals(2, works.size)
    }

    private fun cachedItem(id: String, name: String, episode: String, at: Long,
                           type: String = "国产剧", workId: Long? = null,
                           workKey: String? = null): Download {
        val tag: Any = if (workId == null && workKey == null) {
            mapOf("title" to name, "episode" to episode, "year" to "2024", "type" to type)
        } else {
            OfflineDownloads.Label(name, episode, "2024", type, doubanId = workId, workKey = workKey)
        }
        val request = DownloadRequest.Builder(id, Uri.parse("https://fixture.invalid/$id.mp4"))
            .setMimeType(MimeTypes.VIDEO_MP4).setData(Json.gson.toJson(tag).encodeToByteArray()).build()
        return Download(request, Download.STATE_COMPLETED, at, at, 4096, 0, Download.FAILURE_REASON_NONE)
    }

    private fun library(activity: OfflineActivity): LibraryFragment {
        activity.supportFragmentManager.executePendingTransactions()
        return activity.supportFragmentManager.findFragmentById(R.id.downloadContainer) as LibraryFragment
    }

    private fun render(library: LibraryFragment) {
        LibraryFragment::class.java.getDeclaredMethod("renderDownloads").apply { isAccessible = true }.invoke(library)
    }

    private fun click(adapter: DownloadAdapter, list: RecyclerView, position: Int) {
        val holder = adapter.onCreateViewHolder(list, 0)
        adapter.onBindViewHolder(holder, position)
        holder.itemView.performClick()
    }

    private fun await(check: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            if (check()) return
            Thread.sleep(10L)
        }
        assertTrue(check())
    }
}
