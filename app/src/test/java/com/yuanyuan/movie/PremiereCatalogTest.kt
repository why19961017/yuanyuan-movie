package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.PremiereCatalog
import org.junit.Assert.*
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

class PremiereCatalogTest {
    private val now = Calendar.getInstance(TimeZone.getTimeZone("Asia/Shanghai")).apply {
        clear()
        set(2026, Calendar.NOVEMBER, 23, 12, 0, 0)
    }.timeInMillis

    @Test fun scheduleExcludesUpcomingTitlesAndLaterEpisodes() {
        val seconds = now / 1000 - 600
        val body = """{"code":0,"result":[{"episodes":[
            {"title":"本周新番","pub_index":"第1话","published":1,"pub_ts":$seconds},
            {"title":"长篇更新","pub_index":"第100话","published":1,"pub_ts":$seconds},
            {"title":"尚未首播","pub_index":"第1话","published":0,"pub_ts":$seconds}]}]}"""
        assertEquals(listOf("本周新番"), PremiereCatalog.bilibili(body, now).map { it.name })
        val html = """<script>window.__NUXT__=(function(a,b,c,d){return{data:[{allVideos:[
            {name:"昨晚上线",desc:"电视剧",cid:2,publishText:a,anchorId:0,id:1,btnType:d,sub:{},isOnline:b},
            {name:"预约电影",desc:"电影",cid:1,publishText:a,anchorId:0,id:2,btnType:d,sub:{},isOnline:c},
            {name:"去年的电影",desc:"电影",cid:1,publishText:"2025年11月22日",anchorId:0,id:3,btnType:d,sub:{},isOnline:b}
        ]}]}}("11月22日上线",true,false,"play"));</script>"""
            .lineSequence().map(String::trim).joinToString("")
        val releases = PremiereCatalog.iqiyi(html, now)
        assertEquals(listOf("昨晚上线"), releases.map { it.name })
        assertEquals("剧集", releases.single().category)
    }

    @Test fun premiereLookupRejectsOldRemakesAndClips() {
        val release = PremiereCatalog.Release("同名作品", "电影")
        fun record(year: String, type: String, id: String) =
            Movie(name = "同名作品", year = year, type = type, vodId = id, sourceKey = id)
        val old = record("2002", "剧情片", "old")
        val clip = record("2026", "预告片", "clip")
        val series = record("2026", "国产剧", "tv")
        val movie = record("2026", "剧情片", "film")
        assertNull(PremiereCatalog.match(release, CmsApi.groupMovies(listOf(old, clip, series)), now))
        assertEquals(movie, PremiereCatalog.match(release, CmsApi.groupMovies(listOf(old, clip, series, movie)), now)?.movie)
    }

    @Test fun carouselCandidateNeedsARecentPremiereDate() {
        val raw = """{"code":200,"data":{"hitDocs":[
            {"title":"同年电视","year":"2026","rightCorner":{"text":"VIP"}},
            {"title":"旧剧重播","year":"2023"}]}}"""
        val candidate = PremiereCatalog.mango(raw, "剧集", now).single()
        assertTrue(candidate.needsDate)
        val tv = Movie(name = "同年电视", type = "国产剧", year = "2026", sourceKey = "mock", vodId = "1",
            time = now)
        assertNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv)), now))
        assertNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv.copy(releaseDate = "2026-08-15"))), now))
        assertNotNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv.copy(releaseDate = "2026-11-22"))), now))
        assertNotNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv.copy(year = "",
            releaseDate = "2026-10-01"))), now))
        assertNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv.copy(releaseDate = "2026-11-24"))), now))
        assertNull(PremiereCatalog.match(candidate, CmsApi.groupMovies(listOf(tv.copy(releaseDate = "今日上线"))), now))
    }

    @Test fun youkuChannelReadsCarouselLabelsAndDistinguishesFreeRotation() {
        val cards = """
            <a title="" aria-label="首播 测试电影2">
                <div class="pack_mark_x"><span>首播</span></div><div class="newSummaryLeftText_x">新上线</div>
            </a>
            <a title="" aria-label="限免中 限免03-04集 轮换影片">
                <div class="pack_mark_x"><span>限免中</span></div><div class="newSummaryLeftText_x">新上线</div>
                <div class="lb_texts_wrap_x"><span class="lb_texts_23IEZ">限免03-04集</span></div>
            </a>
            <a title="" aria-label="预约 未上映影片">
                <div class="pack_mark_x"><span>预约</span></div><div class="newSummaryLeftText_x">新上线</div>
            </a>
            <a title="" aria-label="《某部电影》深度推荐">
                <div class="newSummaryLeftText_x">新上线</div>
            </a>
        """.trimIndent()
        val films = PremiereCatalog.youku(cards, "电影")
        assertEquals(listOf("测试电影2", "轮换影片"), films.map { it.name })
        assertTrue(films.all { it.category == "电影" })
        assertFalse(films.first().needsDate)
        assertTrue(films.last().needsDate)
        val first = Movie(name = "测试电影1", year = "2026", type = "剧情片", sourceKey = "a", vodId = "1")
        assertNull(PremiereCatalog.match(films.first(), CmsApi.groupMovies(listOf(first)), now))
    }
}
