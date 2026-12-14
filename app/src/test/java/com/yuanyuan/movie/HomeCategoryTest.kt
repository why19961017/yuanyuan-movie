package com.yuanyuan.movie

import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieGroup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeCategoryTest {

    private fun group(type: String, name: String = "测试影片") =
        MovieGroup(Movie(name = name, type = type), listOf(Movie(name = name, type = type)))

    @Test
    fun categoriesAlwaysContainCompleteBroadSet() {
        val chips = CmsApi.categoriesOf(
            listOf(
                group("动作片", "动作片A"),
                group("国产剧", "国产剧B"),
                group("短剧", "短剧C"),
                group("纪录片", "纪录D"),
                group("动漫", "动漫E")
            )
        )
        assertEquals("全部", chips.first())
        listOf("电影", "剧集", "动漫", "综艺", "纪录片", "短剧", "儿童").forEach {
            assertTrue("缺少大类 $it", it in chips)
        }
        assertTrue("缺少动作片子类", "动作片" in chips)
    }

    @Test
    fun categoryFilterKeepsBroadAndSubCategories() {
        assertTrue(CmsApi.matchesCategory(Movie(type = "动作片"), "电影"))
        assertTrue(CmsApi.matchesCategory(Movie(type = "动作片"), "动作片"))
        assertTrue(CmsApi.matchesCategory(Movie(type = "短剧"), "剧集"))
        assertTrue(CmsApi.matchesCategory(Movie(type = "短剧"), "短剧"))
        assertTrue(CmsApi.matchesCategory(Movie(type = "纪录片"), "纪录片"))
        assertEquals("剧集", CmsApi.bucketOf("短剧"))
        assertEquals("电影", CmsApi.categoryOf("动作片"))
    }
}
