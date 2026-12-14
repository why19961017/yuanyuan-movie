package com.yuanyuan.movie.data

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

internal data class CatalogType(val id: Int, val parent: Int, val name: String)

internal class CatalogTypes(entries: List<CatalogType>) {
    val byId = entries.associateBy { it.id }

    fun lineage(id: Int?): List<CatalogType> {
        val path = ArrayList<CatalogType>()
        var current = byId[id]
        while (current != null && current !in path) {
            path.add(current)
            current = byId[current.parent]
        }
        return path
    }

    fun matching(category: String): List<Int> {
        val parents = byId.values.mapTo(HashSet()) { it.parent }
        return byId.values.filter { type ->
            val path = lineage(type.id)
            path.none { CmsApi.isAdult(it.name) } && path.any { CmsApi.matchesType(it.name, category) }
        }.sortedBy { it.id in parents }.map { it.id }
    }
}

/** 每个片源及其子分类单独翻页。未成功的请求留在原页，取消时原游标仍然可用。 */
internal class CategoryPager private constructor(
    private val category: String, private val sources: List<SourceState>
) {
    constructor(category: String) : this(category, Prefs.enabledSources().map { SourceState(it) })
    companion object {
        const val BATCH_SIZE = 36

        fun afterHome(firstPages: Map<String, Boolean>): CategoryPager {
            val sources = Prefs.enabledSources().map { source ->
                val routes = when (firstPages[source.key]) {
                    false -> emptyList()
                    true -> listOf(Route(null, 2))
                    null -> listOf(Route(null))
                }
                SourceState(source, CatalogTypes(emptyList()), routes)
            }
            return CategoryPager("全部", sources)
        }
    }

    private data class Route(val type: Int?, val page: Int = 1, val previousIds: List<String> = emptyList())
    private data class SourceState(
        val source: Source, val types: CatalogTypes? = null, val routes: List<Route>? = null,
        val matched: Set<String> = emptySet(), val searchedAllTypes: Boolean = false
    )
    private data class Step(val state: SourceState, val received: Boolean, val failed: Set<Int?>)
    data class Batch(val groups: List<MovieGroup>, val next: CategoryPager, val retryOnly: Boolean)

    val hasMore: Boolean get() = sources.any { it.routes == null || it.routes.isNotEmpty() }

    suspend fun load(
        knownKeys: Set<String> = emptySet(), onProgress: suspend (List<MovieGroup>) -> Unit = {}
    ): Batch = coroutineScope {
        val collected = LinkedHashMap<String, MovieGroup>()
        val publish = Mutex()
        val start = System.nanoTime()
        var received = false
        var newTitles = 0
        val completed = sources.map { initial ->
            async {
                var state = initial
                var failed = emptySet<Int?>()
                for (round in 1..12) {
                    if (state.routes?.none { it.type !in failed } == true) break
                    if (round > 1 && (System.nanoTime() - start >= 9_000_000_000L ||
                            publish.withLock { newTitles >= BATCH_SIZE })) break
                    val step = read(state, failed) { groups ->
                        publish.withLock {
                            CmsApi.mergeInto(collected, groups)
                            newTitles = collected.keys.count { it !in knownKeys }
                            onProgress(groups)
                        }
                    }
                    state = step.state
                    failed = failed + step.failed
                    if (step.received) publish.withLock { received = true }
                }
                state to failed
            }
        }.awaitAll()
        if (!received && completed.any { it.second.isNotEmpty() }) throw IOException("分类暂时无法连接")
        val next = CategoryPager(category, completed.map { it.first })
        val retryOnly = next.hasMore && completed.none { (state, failed) ->
            state.routes?.any { it.type !in failed } != false
        }
        Batch(collected.values.toList(), next, retryOnly)
    }

    private suspend fun read(
        state: SourceState, blocked: Set<Int?>, publishPage: suspend (List<MovieGroup>) -> Unit
    ): Step = coroutineScope {
        val types = state.types ?: CmsApi.catalogTypes(state.source)
        val routes = state.routes ?: (if (category == "全部") emptyList() else types.matching(category))
            .map { Route(it) }.ifEmpty { listOf(Route(null)) }
        val selected = routes.filter { it.type !in blocked }.take(2)
        val pages = selected.map { route -> async {
            val page = CmsApi.catalogPage(state.source, route.page, route.type, types)
            val movies = page?.items.orEmpty().filter { CmsApi.matchesCategory(it, category) }
            if (movies.isNotEmpty()) publishPage(CmsApi.groupMovies(movies))
            page to movies
        } }.awaitAll()
        val pending = routes.filterNot { it in selected }.toMutableList()
        val learned = LinkedHashMap<Int, CatalogType>()
        val failed = HashSet<Int?>()
        selected.zip(pages).forEach { (route, result) ->
            val page = result.first
            if (page == null) {
                pending.add(route)
                failed.add(route.type)
            } else {
                if (category != "全部" && route.type == null) {
                    page.observedTypes.filter { it.id !in types.byId && CmsApi.matchesType(it.name, category) }
                        .forEach { learned[it.id] = it }
                }
                val repeated = page.pageIds.isNotEmpty() && page.pageIds == route.previousIds
                if (page.hasMore && !repeated) pending.add(Route(route.type, route.page + 1, page.pageIds))
            }
        }
        val matched = if (state.matched.size >= BATCH_SIZE) state.matched else
            (state.matched.asSequence() + CmsApi.groupMovies(pages.flatMap { it.second }).asSequence()
                .map { it.catalogKey }).distinct().take(BATCH_SIZE).toSet()
        val searchedAllTypes = state.searchedAllTypes || selected.any { it.type == null }
        val hasWorkingRoute = pending.any { it.type !in blocked && it.type !in failed }
        if (!hasWorkingRoute && !searchedAllTypes && matched.size < BATCH_SIZE) pending.add(Route(null))
        val nextTypes = if (learned.isEmpty()) types else CatalogTypes(types.byId.values + learned.values)
        pending.addAll(0, learned.keys.map { Route(it) })
        Step(SourceState(state.source, nextTypes, pending, matched, searchedAllTypes), pages.any { it.first != null }, failed)
    }
}
