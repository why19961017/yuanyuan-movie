package com.yuanyuan.movie

import android.content.Context
import android.content.Context.MODE_PRIVATE
import androidx.test.core.app.ApplicationProvider
import com.yuanyuan.movie.data.Json
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp-xxhdpi")
class MigrationTest {

    @Test
    fun oldInstallGetsNewSources() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sp = ctx.getSharedPreferences("yuanyuan_prefs", MODE_PRIVATE)
        val old = listOf(
            Source("ffzy", "非凡资源", "https://cj.ffzyapi.com/api.php/provide/vod"),
            Source("zuid", "最大资源", "https://api.zuidapi.com/api.php/provide/vod"),
            Source("mine", "我的私有源", "https://example.com/api.php/provide/vod")
        )
        sp.edit().putString("sources", Json.gson.toJson(old)).putInt("source_seed", 1).apply()

        Prefs.init(ctx)
        val now = Prefs.sources()
        println("MIGRATION size=${now.size} keys=${now.map { it.key }}")
        assert(now.none { it.key == "zuid" }) { "失效源未清理" }
        assert(now.any { it.key == "mine" }) { "用户自建源丢失" }
        assert(now.any { it.key == "lzzy" }) { "量子资源应重新加入" }
        assert(now.size == 15) { "迁移后应有 12 内置影视源 + 2 内置体育源 + 1 自建，实际 ${now.size}" }
    }

    @Test
    fun legacySharedPrefsCachesMigrateToFilesAndDeleteOldKeys() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val sp = ctx.getSharedPreferences("yuanyuan_prefs", MODE_PRIVATE)
        val cacheDir = File(ctx.filesDir, "cache")
        cacheDir.deleteRecursively()

        val legacyPayloads = mapOf(
            "home_cache_json" to ("home_cache.json" to """{"hero":[],"rails":[],"items":[]}"""),
            "detail_source_cache_json" to ("detail_source_cache.json" to """{"demo":{"at":1}}"""),
            "platform_rank_json" to ("platform_rank.json" to """[{"title":"热片"}]"""),
            "bili_rank_json" to ("bili_rank.json" to """[{"title":"B站热片"}]"""),
            "bili_page_json" to ("bili_page.json" to """[{"name":"片单"}]"""),
            "bili_page_progress_json" to ("bili_page_progress.json" to """[{"name":"进度"}]"""),
            "bili_page_missing" to ("bili_page_missing.json" to """["未匹配"]"""),
            "premiere_catalog" to ("premiere_catalog.json" to """{"at":123}""")
        )
        sp.edit().apply {
            legacyPayloads.forEach { (key, pair) -> putString(key, pair.second) }
            putBoolean("bili_rank_api_verified_v3", true)
            apply()
        }

        Prefs.init(ctx)

        legacyPayloads.forEach { (key, pair) ->
            val (fileName, expected) = pair
            assert(!sp.contains(key)) { "旧 SharedPreferences 键 $key 应在迁移后删除" }
            val file = File(cacheDir, fileName)
            assert(file.isFile) { "迁移目标文件 $fileName 应已创建" }
            assert(file.readText(Charsets.UTF_8) == expected) { "文件 $fileName 内容不匹配" }
        }
        assert(Prefs.homeCache() == legacyPayloads.getValue("home_cache_json").second)
        assert(Prefs.sourceCache() == legacyPayloads.getValue("detail_source_cache_json").second)
        assert(Prefs.platformRank() == legacyPayloads.getValue("platform_rank_json").second)
        assert(Prefs.biliRank() == legacyPayloads.getValue("bili_rank_json").second)
        assert(Prefs.biliPage() == legacyPayloads.getValue("bili_page_json").second)
        assert(Prefs.biliPageProgress() == legacyPayloads.getValue("bili_page_progress_json").second)
        assert(Prefs.biliPageMissing() == legacyPayloads.getValue("bili_page_missing").second)
        assert(Prefs.premiereCatalog() == legacyPayloads.getValue("premiere_catalog").second)

        // 模拟冷重启清空内存后再次读取，仍能从 filesDir/cache 恢复
        Prefs.init(ctx)
        assert(Prefs.homeCache() == legacyPayloads.getValue("home_cache_json").second)
        assert(Prefs.sourceCache() == legacyPayloads.getValue("detail_source_cache_json").second)
        assert(Prefs.hasHomeCache())
    }
}
