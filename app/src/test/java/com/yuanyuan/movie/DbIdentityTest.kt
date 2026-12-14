package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.Prefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class DbIdentityTest {
    private val context get() = ApplicationProvider.getApplicationContext<Context>()

    @Before fun prepare() {
        context.deleteDatabase("yuanyuan.db")
        Db.init(context)
        Prefs.init(context)
    }

    private fun movie(name: String, year: String, type: String = "剧情片",
                      source: String = "src", vodId: String = "1", douban: Long? = null) =
        Movie(name = name, year = year, type = type, sourceKey = source, sourceName = source,
            sourceApi = "https://$source.invalid/api", vodId = vodId, doubanId = douban)

    @Test fun sameTitleDifferentYearsKeepSeparateHistoryAndDeleteIndependently() {
        val old = movie("长夜", "1999", vodId = "1", source = "a")
        val remake = movie("长夜", "2024", vodId = "2", source = "b")
        Db.saveHistory(old, 1, 11_000, 100_000, "第2集", "主线")
        Db.saveHistory(remake, 7, 22_000, 100_000, "第8集", "主线")

        assertEquals(1, Db.historyOf(old)?.episodeIndex)
        assertEquals(7, Db.historyOf(remake)?.episodeIndex)
        assertEquals(2, Db.history().size)

        Db.removeHistory(old)
        assertNull(Db.historyOf(old))
        assertEquals(7, Db.historyOf(remake)?.episodeIndex)
    }

    @Test fun sameTitleSameYearDifferentDoubanStaysSeparateForFavorites() {
        val first = movie("归途", "2024", source = "a", douban = 101)
        val second = movie("归途", "2024", source = "b", vodId = "2", douban = 202)
        Db.saveFavorite(first)
        Db.saveFavorite(second)

        assertTrue(Db.isFavorite(first))
        assertTrue(Db.isFavorite(second))
        assertEquals(2, Db.favorites().size)

        Db.removeFavorite(first)
        assertFalse(Db.isFavorite(first))
        assertTrue(Db.isFavorite(second))
    }

    @Test fun sameWorkAcrossSourcesWithMissingDoubanMergesIntoSingleHistory() {
        val withId = movie("长夜", "2020", type = "国产剧", source = "a", douban = 9)
            .copy(pic = "https://covers.invalid/posters/92403504.jpg")
        val withoutId = withId.copy(sourceKey = "b", sourceApi = "https://b.invalid/api", vodId = "2", doubanId = null)
        Db.saveHistory(withoutId, 3, 33_000, 100_000, "第4集", "主线")
        assertEquals(3, Db.historyOf(withId)?.episodeIndex)

        Db.saveHistory(withId, 5, 55_000, 100_000, "第6集", "主线")
        assertEquals(5, Db.historyOf(withoutId)?.episodeIndex)
        assertEquals(1, Db.history().size)
    }

    @Test fun versionTwoRowsAreReKeyedAndStillReadable() {
        context.deleteDatabase("yuanyuan.db")
        val old = movie("旧档", "2018", source = "legacy")
        context.openOrCreateDatabase("yuanyuan.db", Context.MODE_PRIVATE, null).use { db ->
            db.execSQL(
                "CREATE TABLE history (name TEXT PRIMARY KEY, data TEXT, ep INTEGER, pos INTEGER, " +
                    "dur INTEGER, updated INTEGER, episode_name TEXT, line_name TEXT)"
            )
            db.execSQL("CREATE TABLE favorite (name TEXT PRIMARY KEY, data TEXT, added INTEGER)")
            db.execSQL(
                "INSERT INTO history VALUES (?, ?, 4, 44000, 100000, 1, '第5集', '主线')",
                arrayOf(old.matchName, Json.gson.toJson(old))
            )
            db.execSQL("INSERT INTO favorite VALUES (?, ?, 1)", arrayOf(old.matchName, Json.gson.toJson(old)))
            db.version = 2
        }
        Prefs.init(context)
        context.getSharedPreferences("yuanyuan_prefs", Context.MODE_PRIVATE).edit()
            .putInt("intro_旧档", 120).putInt("outro_旧档", 300).commit()
        Db.init(context)

        assertEquals(4, Db.historyOf(old)?.episodeIndex)
        assertEquals(120 to 300, Prefs.skipTimes(old))
        assertEquals(old, Db.favorites().single())
        val remake = movie("旧档", "2024", source = "new")
        Db.saveHistory(remake, 0, 1_000, 100_000)
        assertEquals(2, Db.history().size)
    }

    @Test fun oldTitleOnlySkipTimesWithoutHistoryDoNotTransferToAnUnverifiedWork() {
        val prefs = context.getSharedPreferences("yuanyuan_prefs", Context.MODE_PRIVATE)
        prefs.edit().putInt("intro_长夜", 120).putInt("outro_长夜", 300).commit()
        val old = movie("长夜", "1999")
        val remake = movie("长夜", "2024", vodId = "2", source = "b")

        assertEquals(0 to 0, Prefs.skipTimes(old))
        assertEquals(0 to 0, Prefs.skipTimes(remake))
        Prefs.saveSkipTimes(remake, 30, 60)
        assertEquals(30 to 60, Prefs.skipTimes(remake))
        assertEquals(0 to 0, Prefs.skipTimes(old))
        assertEquals(120, prefs.getInt("intro_长夜", 0))
    }

    @Test fun differentTypeWithSameTitleAndYearDoesNotShareFavorite() {
        val film = movie("长夜", "2024", type = "剧情片", source = "a")
        val series = movie("长夜", "2024", type = "国产剧", source = "b", vodId = "2")
        Db.saveFavorite(film)
        assertFalse(Db.isFavorite(series))
        Db.saveFavorite(series)
        assertEquals(2, Db.favorites().size)

        Db.removeHistory(film)
        assertTrue(Db.isFavorite(series))
    }

    @Test fun noIdRecordStaysIndependentFromTwoKnownSameNameWorks() {
        val cover = "https://covers.invalid/posters/92403504.jpg"
        val first = movie("长夜", "2024", source = "a", douban = 11).copy(pic = cover)
        val second = movie("长夜", "2024", source = "b", vodId = "2", douban = 22).copy(pic = cover)
        val unknown = movie("长夜", "2024", source = "c", vodId = "3").copy(pic = cover)

        Db.saveHistory(first, 1, 11_000, 100_000)
        Db.saveHistory(second, 2, 22_000, 100_000)
        Db.saveHistory(unknown, 3, 33_000, 100_000)
        assertEquals(3, Db.history().size)
        assertEquals(1, Db.historyOf(first)?.episodeIndex)
        assertEquals(2, Db.historyOf(second)?.episodeIndex)
        assertEquals(3, Db.historyOf(unknown)?.episodeIndex)

        // 再次保存任一已知版本也不能删除或继承无 ID 记录。
        Db.saveHistory(first, 9, 99_000, 100_000)
        assertEquals(3, Db.history().size)
        assertEquals(3, Db.historyOf(unknown)?.episodeIndex)

        Db.removeHistory(unknown)
        assertNotNull(Db.historyOf(first))
        assertNotNull(Db.historyOf(second))
        assertNull(Db.historyOf(unknown))

        Db.saveFavorite(first)
        Db.saveFavorite(second)
        Db.saveFavorite(unknown)
        assertEquals(3, Db.favorites().size)
        Db.saveFavorite(first)
        assertEquals(3, Db.favorites().size)
        assertTrue(Db.isFavorite(unknown))
        Db.removeFavorite(unknown)
        assertTrue(Db.isFavorite(first))
        assertTrue(Db.isFavorite(second))
        assertFalse(Db.isFavorite(unknown))
    }
}
