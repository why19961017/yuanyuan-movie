package com.yuanyuan.movie

import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.SportsCatalog
import com.yuanyuan.movie.data.directDetail
import com.yuanyuan.movie.ui.search.ChampionsLeagueSearch
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test

class SportsCatalogTest {
    private val endpoint = "https://sports-fixture.invalid/catalog/live"
    private val source = Source("sample-sports", "体育片单", endpoint, sports = true)

    @Test fun readsPlaylistNamesAndRelativeMediaAndSkipsWebLinks() {
        val content = "\uFEFF" + """
            #EXTM3U
            #EXTINF:-1 group-title="足球,直播",26/27 欧冠 甲队,乙队
            round/game.m3u8?key=1
            #EXTINF:-1,网页线路
            https://sports-fixture.invalid/play?url=game.m3u8
            #EXTINF:90 group-title="篮球",2026篮球锦标赛
            /archive/game.mp4
        """.trimIndent()
        val entries = SportsCatalog.parsePlaylist(source, endpoint.toHttpUrl(), content)
        assertEquals(listOf("26/27 欧冠 甲队,乙队", "2026篮球锦标赛"), entries.map { it.name })
        assertEquals("足球,直播", entries.first().type)
        assertEquals("https://sports-fixture.invalid/catalog/round/game.m3u8?key=1",
            entries.first().directDetail()?.lines?.single()?.episodes?.single()?.url)
        assertTrue(SportsCatalog.matches(entries.last(), "篮球"))
        assertFalse(SportsCatalog.isSportsQuery("少林足球"))
    }

    @Test fun verifiedHlsEndpointStaysOneItemEvenWhenTheUrlHasNoSuffix() {
        val entries = SportsCatalog.parsePlaylist(source, endpoint.toHttpUrl(),
            "#EXTM3U\n#EXT-X-VERSION:3\n#EXTINF:3,\nsegment.ts")
        val episode = entries.single().directDetail()!!.lines.single().episodes.single()
        assertEquals(endpoint, episode.url)
        assertEquals("application/x-mpegURL", episode.mimeType)
    }

    @Test fun openSportsCatalogHasRealFormatsAndItsArchivedClipDoesNotMatchTheNewSeason() = runBlocking {
        val items = SportsCatalog.builtInSources.flatMap { SportsCatalog.entries(it) }
        assertEquals(4, items.size)
        assertTrue(items.all { it.directDetail() != null })
        assertTrue(items.any { it.name.contains("全场回放") && SportsCatalog.matches(it, "足球") })
        val latest = requireNotNull(ChampionsLeagueSearch.parse("2026-2027欧冠"))
        assertFalse(items.any { latest.accepts(it.name) })
    }
}
