package com.yuanyuan.movie

import android.content.Context
import android.content.DialogInterface
import android.os.Looper
import android.text.Spanned
import android.text.style.ClickableSpan
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.media3.exoplayer.ExoPlayer
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OpenFilms
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.directDetail
import com.yuanyuan.movie.ui.PlayerActivity
import com.yuanyuan.movie.ui.PlayerProgressMemory
import com.yuanyuan.movie.ui.PlayerState
import com.yuanyuan.movie.ui.SourceActivity
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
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
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger

/** No network or media is required: Robolectric captures the launch Intent. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w360dp-h720dp-xxhdpi")
class OpenFilmsTest {
    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val source = Source("cms", "样例", "https://cms.invalid/api")
    private val calls = AtomicInteger()

    @Before fun prepare() {
        Db.init(context)
        Prefs.init(context)
        Db.clearHistory()
        Prefs.saveSources(listOf(source))
        CmsApi.testClient = OkHttpClient.Builder().addInterceptor {
            calls.incrementAndGet()
            throw AssertionError("独立短片不应请求 CMS")
        }.build()
    }

    @After fun cleanup() {
        CmsApi.testClient = null
        Db.clearHistory()
    }

    @Test fun onlyTheCheckedProgressiveFilesAreSelected() {
        val verified = mapOf(
            "Glass Half" to "64222c8a-c4c7-4b3b-9850-7fb2078edcf6",
            "WING IT!" to "9178581e-4d24-4a67-adf2-a30eadfaf32f",
            "Big Buck Bunny" to "6402b77c-b61f-4a06-96ca-c8420a2becf4"
        )
        assertEquals(verified.keys, OpenFilms.films.map { it.title }.toSet())
        assertEquals(3, OpenFilms.films.map { it.id }.distinct().size)
        for (film in OpenFilms.films) {
            val movie = film.movie()
            val media = requireNotNull(movie.directDetail()).lines.single().episodes.single()
            assertEquals("https://video.blender.org/object-storage/web_videos/${verified[film.title]}-1080.mp4", media.url)
            assertEquals("video/mp4", media.mimeType)
            assertTrue(CmsApi.isPlayableUrl(media.url))
            assertTrue(movie.sourceApi.isEmpty())
            assertTrue(OpenFilms.owns(movie))
            assertFalse(OpenFilms.owns(movie.copy(sourceKey = source.key)))
            assertFalse(OpenFilms.owns(movie.copy(directLines = null)))
            assertEquals("video.blender.org", film.watchUrl.toHttpUrl().host)
            assertTrue(film.rightsUrl.toHttpUrl().host.endsWith(".blender.org"))
            assertEquals("https://creativecommons.org/licenses/by/" +
                (if (film.title == "WING IT!") "4.0/" else "3.0/"), film.licenseUrl)
        }
    }

    private fun withSheet(block: (SourceActivity, AlertDialog) -> Unit) {
        val screen = Robolectric.buildActivity(SourceActivity::class.java).setup()
        val activity = screen.get()
        val before = Prefs.sources()
        val latency = Prefs.sourceLatencies()
        try {
            val entry = activity.findViewById<View>(R.id.btnOpenFilms)
            assertTrue(entry.isFocusable && entry.isClickable)
            assertTrue(activity.findViewById<RecyclerView>(R.id.list).adapter!!.itemCount == before.size)
            entry.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val sheet = ShadowDialog.getLatestDialog() as AlertDialog
            assertNull(shadowOf(activity).nextStartedActivity)
            block(activity, sheet)
            if (sheet.isShowing) sheet.dismiss()
            assertEquals(before, Prefs.sources())
            assertEquals(latency, Prefs.sourceLatencies())
            assertEquals(0, calls.get())
        } finally {
            screen.pause().stop().destroy()
        }
    }

    @Test fun tappingOneRowHandsOffExactlyOneSelfContainedFilm() {
        for (film in OpenFilms.films) withSheet { activity, sheet ->
            val row = requireNotNull(sheet.window!!.decorView.findViewWithTag<TextView>(film.id))
            assertTrue(row.text.contains(film.title) && row.isFocusable)
            row.performClick()
            row.performClick() // Even a stale action must not enqueue another player.
            val intent = requireNotNull(shadowOf(activity).nextStartedActivity)
            assertEquals(PlayerActivity::class.java.name, intent.component?.className)
            val detail = Json.gson.fromJson(intent.getStringExtra(PlayerActivity.EXTRA_DETAIL), MovieDetail::class.java)
            val group = Json.gson.fromJson(intent.getStringExtra(PlayerActivity.EXTRA_GROUP), MovieGroup::class.java)
                .withMatchingSources()
            assertTrue(group.acceptsDetail(detail.movie))
            assertEquals(film.movie(), group.sources.single())
            assertEquals(film.mediaUrl, detail.lines.single().episodes.single().url)
            assertEquals(0, intent.getIntExtra(PlayerActivity.EXTRA_LINE, -1))
            assertEquals(0, intent.getIntExtra(PlayerActivity.EXTRA_EPISODE, -1))
            assertNull(shadowOf(activity).nextStartedActivity)
        }
    }

    @Test fun creditsAndCancelDoNotLaunchAMovieOrChangeSources() = withSheet { activity, sheet ->
        sheet.getButton(DialogInterface.BUTTON_NEUTRAL).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        val info = ShadowDialog.getLatestDialog() as AlertDialog
        val message = requireNotNull(info.findViewById<TextView>(android.R.id.message)).text as Spanned
        for (film in OpenFilms.films) {
            assertTrue(message.contains(film.title) && message.contains(film.director))
            assertTrue(message.contains(film.license) && message.contains(film.attribution))
        }
        assertEquals(9, message.getSpans(0, message.length, ClickableSpan::class.java).size)
        info.dismiss()
        assertTrue(sheet.isShowing)
        sheet.cancel()
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @Test fun sameTitledOrdinaryMovieKeepsItsLastWorkingSource() {
        val film = OpenFilms.films.first().movie()
        val regular = film.copy(sourceKey = source.key, sourceApi = source.api)
        val normalGroup = MovieGroup(regular, listOf(regular))
        val privateGroup = MovieGroup(film, listOf(film))
        assertEquals(normalGroup.titleBucket, privateGroup.titleBucket)
        PlayerActivity.rememberWorkedSource(normalGroup, source.key)
        PlayerActivity.rememberWorkedSource(privateGroup, film.sourceKey)
        assertEquals(source.key, PlayerActivity.lastWorkedSource(normalGroup))
        PlayerActivity.rememberWorkedSource(normalGroup, "another")
        assertEquals("another", PlayerActivity.lastWorkedSource(normalGroup))
    }

    @Test fun openFilmsLeaveHistoryAloneAndOrdinaryDirectPlaybackStillResumes() {
        val film = OpenFilms.films.first().movie()
        val state = PlayerState().apply { detail = requireNotNull(film.directDetail()) }
        val memory = PlayerProgressMemory(context, state)
        val player = Proxy.newProxyInstance(ExoPlayer::class.java.classLoader, arrayOf(ExoPlayer::class.java)) { _, method, _ ->
            when (method.name) {
                "getDuration" -> 190_000L
                "getCurrentPosition" -> 27_000L
                else -> null
            }
        } as ExoPlayer
        memory.savePosition(player)
        assertNull(runBlocking { Db.latestHistoryOf(film) })
        assertTrue(Db.history().isEmpty())
        assertEquals(0L, memory.resolveStartPosition(0, true, null))
        assertEquals(54_000L, memory.resolveStartPosition(0, true, 54_000L))

        val regular = film.copy(sourceKey = source.key, sourceApi = source.api)
        state.detail = requireNotNull(regular.directDetail())
        memory.savePosition(player)
        assertEquals(27_000L, runBlocking { Db.latestHistoryOf(regular) }!!.position)
        assertEquals(27_000L, memory.resolveStartPosition(0, true, null))
        state.detail = requireNotNull(film.directDetail())
        assertEquals(0L, memory.resolveStartPosition(0, true, null))
        assertEquals(source.key, Db.history().single().movie.sourceKey)
    }
}
