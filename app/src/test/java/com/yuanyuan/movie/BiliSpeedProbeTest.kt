package com.yuanyuan.movie

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.BiliRankCache
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.PlatformRankStore
import com.yuanyuan.movie.data.Prefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@Category(IntegrationTest::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class BiliSpeedProbeTest {
    private val titles = listOf(
        "八仙！",
        "蜘蛛侠：崭新之日",
        "空枪",
        "罗小黑战记2",
        "罗小黑战记",
        "痴迷",
        "功夫女足",
        "给阿嬷的情书",
        "老江湖",
        "玩具总动员5",
        "捕风追影",
        "食神",
        "挽救计划",
        "小黄人与大怪兽",
        "飞驰人生3",
        "哈利·波特与魔法石",
        "浪浪山小妖怪",
        "年会不能停！2",
        "哪吒之魔童闹海",
        "喜剧之王",
        "环太平洋",
        "长安的荔枝",
        "震耳欲聋",
        "绿皮书",
        "正义联盟：扎克·施奈德版",
        "一战成名",
        "肖申克的救赎",
        "哈利·波特与密室",
        "南京照相馆",
        "流浪地球2",
        "得闲谨制",
        "星际穿越",
        "指环王1：护戒使者",
        "坚如磐石",
        "终结者2：审判日",
        "功夫熊猫",
        "哈利·波特与火焰杯",
        "哈利·波特与阿兹卡班的囚徒",
        "教父",
        "功夫",
        "傲慢与偏见",
        "哈利·波特与凤凰社",
        "疯狂愚蠢的爱",
        "镖人：风起大漠",
        "沙丘",
        "龙与地下城：侠盗荣耀",
        "疯狂动物城2",
        "新神榜：杨戬",
        "冰刀双人组",
        "哈利·波特与混血王子",
        "楚门的世界",
        "王牌特工2：黄金圈",
        "火遮眼",
        "神奇动物：邓布利多之谜",
        "志愿军：浴血和平",
        "神奇动物在哪里",
        "爱乐之城",
        "西游降魔篇",
        "扬名立万",
        "哈利·波特与死亡圣器(上)",
        "乾隆下江南",
        "哈利·波特与死亡圣器(下)",
        "你行！你上！",
        "飞驰人生2",
        "暮光之城",
        "河狸变身计划 ",
        "抓娃娃",
        "惊天魔盗团2",
        "闪灵",
        "史密斯夫妇",
        "坏蛋联盟",
        "周处除三害",
        "天气之子",
        "聊斋：兰若寺",
        "熊出没·年年有熊",
        "敦煌英雄",
        "寄生狂潮",
        "叶问",
        "哈尔的移动城堡",
        "头号玩家",
        "复仇者联盟4：终局之战",
        "盗梦空间",
        "功夫熊猫2",
        "指环王3：王者归来",
        "沙丘2",
        "神奇动物：格林德沃之罪",
        "夏洛特烦恼",
        "中国乒乓之绝地反击",
        "将错就错",
        "疯狂的赛车",
        "指环王2：双塔奇兵",
        "第五元素",
        "唐顿庄园",
        "寻秦记",
        "精灵旅社4：变身大冒险 ",
        "寒战1994",
        "金刚狼",
        "铃芽之旅",
        "孤注一掷",
        "揭秘日"
    )

    @Test(timeout = 120_000)
    fun probe63ToCompleteSpeed() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        Prefs.init(ctx)
        com.yuanyuan.movie.data.BiliRankCache.clear()
        TestNet.install()
        val entries = titles.mapIndexed { i, name ->
            PlatformRankStore.Entry(name, listOf("bilibili"), i + 1)
        }
        val source = Prefs.enabledSources().first()
        val cached = entries.take(63).map { e ->
            val m = Movie(
                name = e.name,
                sourceKey = source.key,
                sourceName = source.name,
                sourceApi = source.api,
                vodId = "probe-${e.order}"
            )
            MovieGroup(m, listOf(m), rank = e.order)
        }
        BiliRankCache.saveProgress(cached, entries.size, System.currentTimeMillis())
        println("BILI_PROGRESS_SEED=" + BiliRankCache.progressItems().size)
        val counts = mutableListOf<Int>()
        val started = System.currentTimeMillis()
        // 模拟“上次已补到 63 部、App 重启”：不传内存缓存，只靠本地断点恢复。
        val result = CmsApi.bilibiliRankItems(entries, emptyList()) { groups ->
            counts += groups.size
            println("BILI_PROGRESS=" + groups.size + " at " + (System.currentTimeMillis() - started) + "ms")
        }
        val elapsed = System.currentTimeMillis() - started
        println("BILI_PROBE_FINAL=" + result.size + " elapsed=" + elapsed + "ms progress=" + counts)
        assertTrue("should report at least two progress steps", counts.size >= 2)
        assertTrue("should reach at least 90 playable titles, got " + result.size, result.size >= 90)
    }
}
