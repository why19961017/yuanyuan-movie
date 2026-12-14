package com.yuanyuan.movie.data

internal enum class CatalogFacet(val label: String) {
    TYPE("类型"), AREA("地区"), LANGUAGE("语言"), YEAR("年份");

    companion object {
        const val UNKNOWN = "未知"
        private val split = Regex("[,，、/／|;；]+")
        private val missing = setOf("", UNKNOWN, "全部", "不详", "未填写", "null", "n/a", "-", "—")
    }

    fun tags(group: MovieGroup): Set<String> = buildSet {
        fun addRecord(movie: Movie) {
            if (this@CatalogFacet == YEAR) {
                movie.releaseYear?.let { add(it.toString()) }
                return
            }
            val raw = when (this@CatalogFacet) {
                TYPE -> movie.type + "," + movie.genres.orEmpty()
                AREA -> movie.area.orEmpty()
                LANGUAGE -> movie.language.orEmpty()
                YEAR -> error("Year uses a numeric value")
            }
            raw.split(split).forEach {
                val token = it.trim()
                if (token.lowercase() !in missing) add(normalize(token))
            }
        }
        addRecord(group.movie)
        group.sources.forEach(::addRecord)
        if (isEmpty()) add(UNKNOWN)
    }

    private fun normalize(value: String): String = when (this) {
        AREA -> when (value) {
            "大陆", "内地", "中国内地" -> "中国大陆"
            "香港", "港台香港" -> "中国香港"
            "台湾" -> "中国台湾"
            "澳门" -> "中国澳门"
            else -> value
        }
        LANGUAGE -> when (value) {
            "国语", "汉语", "汉语普通话", "中文普通话", "Mandarin" -> "普通话"
            "广东话", "Cantonese" -> "粤语"
            "英文", "English" -> "英语"
            "日文", "Japanese" -> "日语"
            "韩文", "Korean" -> "韩语"
            else -> value
        }
        else -> value
    }
}

internal data class CatalogFilter(val selections: Map<CatalogFacet, String> = emptyMap()) {
    val active get() = selections.isNotEmpty()
    fun matches(movie: MovieGroup) = selections.all { (facet, value) -> value in facet.tags(movie) }
    fun apply(items: Collection<MovieGroup>): Collection<MovieGroup> = if (active) items.filter(::matches) else items

    /**
     * 保留的筛选条件若在新结果里已不存在，直接丢弃：
     * 否则会出现"筛选 1 项"却 0 条结果、用户以为没搜到内容。
     */
    fun prunedTo(items: Collection<MovieGroup>): CatalogFilter {
        if (!active) return this
        val kept = selections.filter { (facet, value) -> items.any { value in facet.tags(it) } }
        return if (kept.size == selections.size) this else CatalogFilter(kept)
    }

    fun choices(facet: CatalogFacet, items: Collection<MovieGroup>): List<String> {
        val values = items.flatMapTo(HashSet()) { facet.tags(it) }
        selections[facet]?.let(values::add)
        val needsUnknown = values.remove(CatalogFacet.UNKNOWN)
        return (if (facet == CatalogFacet.YEAR) values.sortedDescending() else values.sorted()) +
            if (needsUnknown) listOf(CatalogFacet.UNKNOWN) else emptyList()
    }
}
