package com.yuanyuan.movie

import com.yuanyuan.movie.data.PlatformLiveRank
import org.junit.Assert.assertEquals
import org.junit.Test

class PlatformLiveRankTest {
    @Test
    fun readsPublicBilibiliRanksWithoutLosingValidTitlesBesideMalformedRows() {
        val payload = """{"code":0,"data":{"list":[{"title":"八仙！"},null,{"title":42},{"title":" "},{"title":"空枪"}]}}"""
        assertEquals(listOf("八仙！", "空枪"), PlatformLiveRank.parseBilibiliRankJson(payload))
        assertEquals(emptyList<String>(), PlatformLiveRank.parseBilibiliRankJson("""{"code":-412,"data":null}"""))
    }

    @Test
    fun parsesBilibiliMovieTitles() {
        val html = """
            <li class="side-item"><a href="#"><div class="title">《八仙！》</div></a></li>
            <li class="side-item"><a href="#"><div class="title">《蜘蛛侠：崭新之日》</div></a></li>
        """.trimIndent()
        assertEquals(listOf("八仙！", "蜘蛛侠：崭新之日"), PlatformLiveRank.parseBilibili(html))
    }

    @Test
    fun parsesIqiyiRankTitles() {
        val html = """
            <div title="八仙！" class="rvi__tit1">1</div>
            <div title="空枪" class="rvi__tit1">3</div>
            <div title="某个演员" class="other">x</div>
        """.trimIndent()
        assertEquals(listOf("八仙！", "空枪"), PlatformLiveRank.parseIqiyi(html))
    }

    @Test
    fun parsesTencentMovieTitles() {
        val html = """foo,mzTitle:"八仙！",bar;mzTitle:"空枪",baz"""
        assertEquals(listOf("八仙！", "空枪"), PlatformLiveRank.parseTencent(html))
    }
}
