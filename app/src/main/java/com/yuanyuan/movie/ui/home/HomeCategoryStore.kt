package com.yuanyuan.movie.ui.home

import com.yuanyuan.movie.data.CategoryPager
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.HomeFeed
import com.yuanyuan.movie.data.MovieGroup

/**
 * 首页分类缓存与分页状态存储：管理全部分页、各分类独立游标与切换分类时的快照恢复。
 */
internal class HomeCategoryStore(
    private val feedRepository: HomeFeedRepository
) {
    companion object {
        const val CATEGORY_FRESH_MS = 10 * 60 * 1000L
    }

    data class CategorySnapshot(
        val groups: LinkedHashMap<String, MovieGroup>,
        val pager: CategoryPager?,
        val savedAt: Long
    )

    enum class CategoryRefreshAction { NONE, LOAD, RESET }

    var currentPage: Int = 1
    var globalPager: CategoryPager? = null
    var categoryPager: CategoryPager? = null
    var hasMore: Boolean = true
    var globalHasMore: Boolean = true
    val allGroups = LinkedHashMap<String, MovieGroup>()
    val discoverGroups = LinkedHashMap<String, MovieGroup>()
    val categoryCache = LinkedHashMap<String, CategorySnapshot>()
    var categoryCacheSignature: String? = null

    fun resetIfSourcesChanged(sourceSignature: String, selectedCategory: String): Boolean {
        val changed = categoryCacheSignature != sourceSignature
        if (changed) {
            categoryCache.clear()
            categoryPager = null
            if (selectedCategory != "全部") {
                discoverGroups.clear()
            }
            categoryCacheSignature = sourceSignature
        }
        return changed
    }

    /** 应用首页首屏数据，返回当前非“全部”分类是否需要立即触发加载。 */
    fun applyFirstPage(
        result: HomeFeed,
        sourceSignature: String,
        selectedCategory: String,
        sourcesChanged: Boolean,
        categoryLoading: Boolean
    ): Boolean {
        currentPage = 1
        globalPager = null
        globalHasMore = result.hasMore
        allGroups.clear()
        result.items.forEach { allGroups[it.catalogKey] = it }
        feedRepository.publishMoviePreview(sourceSignature, result.items)
        seedCategoryCache(result)
        if (selectedCategory == "全部") {
            discoverGroups.clear()
            discoverGroups.putAll(allGroups)
            hasMore = globalHasMore
            return false
        }
        if (!categoryLoading && (sourcesChanged || categoryPager == null)) {
            CmsApi.mergeInto(discoverGroups, categoryCache[selectedCategory]?.groups?.values.orEmpty())
            hasMore = true
            return true
        }
        return false
    }

    private fun seedCategoryCache(result: HomeFeed) {
        for (category in result.categories) {
            if (category == "全部" || categoryCache[category]?.pager != null) continue
            val groups = result.items.filter { CmsApi.matchesCategory(it, category) }
                .associateByTo(LinkedHashMap()) { it.catalogKey }
            if (groups.isNotEmpty()) {
                categoryCache[category] = CategorySnapshot(groups, null, System.currentTimeMillis())
            }
        }
    }

    fun shouldFillShortHome(selectedCategory: String): Boolean =
        selectedCategory == "全部" &&
            currentPage == 1 &&
            globalHasMore &&
            allGroups.size in 1 until CategoryPager.BATCH_SIZE

    fun saveInProgressSnapshot(selectedCategory: String, categoryLoading: Boolean) {
        if (selectedCategory != "全部" && categoryLoading && discoverGroups.isNotEmpty()) {
            val savedAt = categoryCache[selectedCategory]?.savedAt ?: 0L
            categoryCache[selectedCategory] = CategorySnapshot(LinkedHashMap(discoverGroups), categoryPager, savedAt)
        }
    }

    fun switchCategory(name: String): CategoryRefreshAction {
        discoverGroups.clear()
        if (name == "全部") {
            discoverGroups.putAll(allGroups)
            hasMore = globalHasMore
            return CategoryRefreshAction.NONE
        }
        val snapshot = categoryCache[name]
        categoryPager = snapshot?.pager
        if (snapshot != null) discoverGroups.putAll(snapshot.groups)
        if (name == "电影") CmsApi.mergeInto(discoverGroups, feedRepository.moviePreviewItems())
        val preview = allGroups.values.filter { it.catalogKey !in discoverGroups && CmsApi.matchesCategory(it, name) }
        if (discoverGroups.isEmpty()) {
            preview.associateByTo(discoverGroups) { it.catalogKey }
        } else {
            CmsApi.mergeInto(discoverGroups, preview)
        }
        hasMore = categoryPager?.hasMore ?: true
        return when {
            categoryPager == null -> CategoryRefreshAction.LOAD
            snapshot != null && System.currentTimeMillis() - snapshot.savedAt > CATEGORY_FRESH_MS -> CategoryRefreshAction.RESET
            else -> CategoryRefreshAction.NONE
        }
    }

    fun nextGlobalCursor(firstPages: Map<String, Boolean>): CategoryPager =
        globalPager ?: CategoryPager.afterHome(firstPages)

    fun applyGlobalPageResult(next: CategoryPager.Batch, sourceSignature: String) {
        currentPage++
        globalPager = next.next
        CmsApi.mergeInto(allGroups, next.groups)
        feedRepository.publishMoviePreview(sourceSignature, next.groups)
        discoverGroups.clear()
        discoverGroups.putAll(allGroups)
        hasMore = next.next.hasMore
        globalHasMore = hasMore
    }

    fun nextCategoryCursor(category: String, reset: Boolean): CategoryPager =
        if (reset) CategoryPager(category) else categoryPager ?: CategoryPager(category)

    fun knownCategoryKeys(reset: Boolean): Set<String> =
        if (reset || categoryPager == null) emptySet() else discoverGroups.keys.toSet()

    fun mergeCategoryPartial(category: String, sourceSignature: String, groups: List<MovieGroup>) {
        CmsApi.mergeInto(discoverGroups, groups)
        if (category == "电影") feedRepository.publishMoviePreview(sourceSignature, discoverGroups.values)
    }

    fun applyCategoryPageResult(
        category: String,
        sourceSignature: String,
        reset: Boolean,
        next: CategoryPager.Batch
    ) {
        if (reset && next.groups.isNotEmpty()) {
            discoverGroups.clear()
            CmsApi.mergeInto(discoverGroups, allGroups.values.filter { CmsApi.matchesCategory(it, category) })
            CmsApi.mergeInto(discoverGroups, next.groups)
        }
        categoryPager = next.next
        hasMore = next.next.hasMore
        categoryCache[category] = CategorySnapshot(LinkedHashMap(discoverGroups), next.next, System.currentTimeMillis())
        if (category == "电影") feedRepository.publishMoviePreview(sourceSignature, discoverGroups.values)
    }
}
