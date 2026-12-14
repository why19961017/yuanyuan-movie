package com.yuanyuan.movie

import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.ui.SourceActivity
import com.yuanyuan.movie.ui.SourceAdapter
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h720dp-xxhdpi")
class SourceManagementTest {
    private val good = Source("good", "样例甲", "https://good.invalid/api")
    private val other = Source("other", "样例乙", "https://other.invalid/api")
    private val listJson = """{"list":[]}"""
    private val looper get() = shadowOf(Looper.getMainLooper())

    @Before fun setUp() {
        Prefs.init(ApplicationProvider.getApplicationContext())
        Prefs.saveSources(emptyList())
        Prefs.saveSourceLatencies(Prefs.sourceLatencies().mapValues { 0L })
        offline { listJson }
    }

    @After fun tearDown() {
        CmsApi.testClient = null
    }

    // 无真实域名、无网络回退。所有请求到此为止。
    private fun offline(reply: (String) -> String) {
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200)
                .message("local fixture").body(reply(request.url.host).toResponseBody()).build()
        }.build()
    }

    private fun screen(block: SourceActivity.() -> Unit) {
        val controller = Robolectric.buildActivity(SourceActivity::class.java).setup()
        try {
            controller.get().block()
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(6)
        while (System.nanoTime() < deadline) {
            looper.idle()
            if (condition()) return
            Thread.sleep(15L)
        }
        looper.idle()
        assertTrue("未收到离线检测结果", condition())
    }

    private fun SourceActivity.row(index: Int): SourceAdapter.VH {
        val list = findViewById<RecyclerView>(R.id.list)
        val adapter = list.adapter as SourceAdapter
        val holder = adapter.onCreateViewHolder(list, adapter.getItemViewType(index))
        adapter.onBindViewHolder(holder, index)
        return holder
    }

    private fun SourceActivity.editor(index: Int? = null): AlertDialog {
        if (index == null) findViewById<View>(R.id.btnAdd).performClick() else row(index).itemView.performClick()
        looper.idle()
        return ShadowDialog.getLatestDialog() as AlertDialog
    }

    private fun AlertDialog.save(api: String, name: String = "新的名称") {
        requireNotNull(findViewById<EditText>(R.id.inputName)).setText(name)
        requireNotNull(findViewById<EditText>(R.id.inputApi)).setText(api)
        getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        looper.idle()
    }

    @Test fun staleSuccessIsRemovedAndRetryTouchesOnlyFailedEndpoints() {
        val goodCalls = AtomicInteger()
        val otherCalls = AtomicInteger()
        offline { host ->
            if (host == "good.invalid") {
                goodCalls.incrementAndGet()
                listJson
            } else if (otherCalls.incrementAndGet() == 1) "{}" else listJson
        }
        val sources = listOf(good, other.copy(enabled = false))
        Prefs.saveSources(sources)
        Prefs.saveSourceLatencies(mapOf(other.key to 123L))
        screen {
            assertTrue(row(1).status.text.contains("上次响应 123 ms"))
            val all = findViewById<TextView>(R.id.btnTestSources)
            all.performClick()
            await { all.isEnabled }
            assertTrue(row(0).status.text.startsWith("接口响应"))
            assertTrue(row(1).status.text.contains("格式"))
            assertTrue(row(1).status.text.contains("已停用"))
            assertNull(Prefs.sourceLatencyMs(other.key))
            assertEquals(View.GONE, findViewById<View>(R.id.btnDisableBroken).visibility)
            val retry = findViewById<TextView>(R.id.btnRetryFailed)
            assertEquals(View.VISIBLE, retry.visibility)
            retry.performClick()
            await { all.isEnabled }
            assertEquals(1, goodCalls.get())
            assertEquals(2, otherCalls.get())
            assertTrue(row(1).status.text.contains("接口响应"))
            assertEquals(View.GONE, retry.visibility)
            assertEquals(sources, Prefs.sources())
        }
    }

    @Test fun directMediaRecognitionIsNotNetworkLatencyOrPlaybackEvidence() {
        val calls = AtomicInteger()
        offline { calls.incrementAndGet(); listJson }
        val sports = Source("clip", "本地样例", "https://clip.invalid/sample.mp4", sports = true)
        Prefs.saveSources(listOf(sports))
        Prefs.saveSourceLatencies(mapOf(sports.key to 1L))
        screen {
            assertEquals("未检测", row(0).status.text.toString())
            val all = findViewById<TextView>(R.id.btnTestSources)
            all.performClick()
            await { all.isEnabled }
            assertEquals("已识别 1 条", row(0).status.text.toString())
            assertNull(Prefs.sourceLatencyMs(sports.key))
            assertEquals(0, calls.get())
        }
    }

    @Test fun duplicateAddAndEditNeverReplaceExistingConfigurations() {
        val sources = listOf(good, other.copy(api = "https://other.invalid/api/", enabled = false))
        Prefs.saveSources(sources)
        screen {
            val add = editor()
            assertEquals("添加片源", add.findViewById<TextView>(R.id.tvSourceTitle)?.text.toString())
            add.save("https://GOOD.invalid:443/api/")
            assertTrue(add.isShowing)
            assertTrue(add.findViewById<TextView>(R.id.tvTip)?.text.toString().contains(good.name))
            assertEquals(sources, Prefs.sources())
            add.dismiss()
            looper.idle()

            val edit = editor(1)
            assertEquals("编辑片源", edit.findViewById<TextView>(R.id.tvSourceTitle)?.text.toString())
            edit.save(good.api)
            assertTrue(edit.isShowing)
            assertEquals(sources, Prefs.sources())
            edit.save(sources.last().api)
            await { findViewById<View>(R.id.btnTestSources).isEnabled }
            assertEquals(listOf(good, sources.last().copy(name = "新的名称")), Prefs.sources())
            val replacement = "https://new.invalid/api"
            val editAgain = editor(1)
            editAgain.save(replacement)
            await { findViewById<View>(R.id.btnTestSources).isEnabled }
            assertFalse(editAgain.isShowing)
            assertEquals(listOf(good, sources.last().copy(name = "新的名称", api = replacement)), Prefs.sources())
            assertTrue(row(1).status.text.contains("接口响应"))
        }
    }

    @Test fun batchDoesNotWriteOldLatencyWhenAddressChangesOutsideThisScreen() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        offline { entered.countDown(); release.await(12L, TimeUnit.SECONDS); listJson }
        Prefs.saveSources(listOf(good))
        try {
            screen {
                val all = findViewById<View>(R.id.btnTestSources)
                all.performClick()
                await { entered.count == 0L }
                Prefs.saveSources(listOf(good.copy(api = other.api)))
                release.countDown()
                await { all.isEnabled }
                assertNull(Prefs.sourceLatencyMs(good.key))
                assertEquals("未检测", row(0).status.text.toString())
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun savingSameEndpointAgainSupersedesItsInFlightBatchCheck() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val calls = AtomicInteger()
        offline {
            if (calls.incrementAndGet() == 1) {
                entered.countDown()
                release.await(12L, TimeUnit.SECONDS)
                finished.countDown()
                listJson
            } else "{}"
        }
        Prefs.saveSources(listOf(good))
        Prefs.saveSourceLatencies(mapOf(good.key to 90L))
        try {
            screen {
                val all = findViewById<View>(R.id.btnTestSources)
                all.performClick()
                await { entered.count == 0L }
                editor(0).save(good.api)
                await { all.isEnabled && calls.get() == 2 }
                release.countDown()
                await { finished.count == 0L }
                looper.idle()
                assertTrue(row(0).status.text.contains("格式"))
                assertNull(Prefs.sourceLatencyMs(good.key))
                assertEquals(listOf(good.copy(name = "新的名称")), Prefs.sources())
            }
        } finally {
            release.countDown()
        }
    }

    @Test fun fourWorkersQueueTheFifthAndTimeOutOnlyAfterAcquiringASlot() {
        val entered = CountDownLatch(4)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        offline {
            if (calls.incrementAndGet() <= 4) {
                entered.countDown()
                release.await(12L, TimeUnit.SECONDS)
            }
            listJson
        }
        Prefs.saveSources((0..4).map { Source("k$it", "样例$it", "https://s$it.invalid/api") })
        try {
            screen {
                val all = findViewById<View>(R.id.btnTestSources)
                all.performClick()
                await { entered.count == 0L }
                assertEquals("排队中", row(4).status.text.toString())
                assertEquals(4, calls.get())
                assertEquals(View.GONE, findViewById<View>(R.id.btnDisableBroken).visibility)
                looper.idleFor(7_100L, TimeUnit.MILLISECONDS)
                await { all.isEnabled }
                assertEquals(5, calls.get())
                for (i in 0..3) assertEquals("请求超时", row(i).status.text.toString())
                assertTrue(row(4).status.text.startsWith("接口响应"))
                assertEquals(View.VISIBLE, findViewById<View>(R.id.btnRetryFailed).visibility)
            }
        } finally {
            release.countDown()
        }
    }
}
