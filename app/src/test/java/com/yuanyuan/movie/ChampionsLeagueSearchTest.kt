package com.yuanyuan.movie

import com.yuanyuan.movie.ui.search.ChampionsLeagueSearch
import org.junit.Assert.*
import org.junit.Test

class ChampionsLeagueSearchTest {
    @Test fun acceptsCommonSeasonFormatsWithoutMixingInEarlierSeasonsOrOtherCompetitions() {
        for (keyword in listOf("欧冠2026-2027", "26/27赛季欧冠", "欧洲冠军联赛 ２０２６／２７", "欧冠杯2026年至2027年")) {
            val search = requireNotNull(ChampionsLeagueSearch.parse(keyword))
            assertEquals(keyword, "2026/27", search.season)
            assertTrue(keyword, search.accepts("【回放】26/27赛季欧冠联赛第4轮"))
            assertFalse(keyword, search.accepts("24/25赛季欧冠决赛"))
            assertTrue(keyword, search.accepts("2026-11-05 欧冠回放"))
            assertFalse(keyword, search.accepts("2026-05-30 欧冠决赛回放"))
            assertFalse(keyword, search.accepts("25/26赛季欧冠回放 2026-11-05 重播"))
            assertFalse(keyword, search.accepts("26/27赛季女足欧冠"))
            assertFalse(keyword, search.accepts("26/27赛季欧联杯"))
        }
    }

    @Test fun preservesMatchTermsAndSupportsSearchWithoutASeason() {
        val search = requireNotNull(ChampionsLeagueSearch.parse("欧冠 2026/27 第4轮 皇马"))
        assertTrue(search.accepts("26-27欧冠联赛阶段第4轮 皇马VS雅典AEK"))
        assertFalse(search.accepts("26-27欧冠联赛阶段第5轮 皇马VS埃因霍温"))
        assertFalse(search.accepts("26-27欧冠联赛阶段第4轮 曼联VS罗马"))
        assertEquals("2024/25", requireNotNull(ChampionsLeagueSearch.parse("欧冠24/25")).season)
        assertTrue(requireNotNull(ChampionsLeagueSearch.parse("欧洲冠军联赛")).accepts("2018/19欧冠 皇家马德里"))
        assertNull(ChampionsLeagueSearch.parse("女足欧冠 2026/27"))
        assertNull(ChampionsLeagueSearch.parse("普通电影 2026/27"))
    }
}
