package com.yuanyuan.movie.data

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object MovieIdentity {
    private val creditSeparator = Regex("[、,，/|;；]+")
    private val creditPunctuation = Regex("[\\s·.．—-]+")
    private val emptyCredits = setOf("未知", "暂无", "暂无资料", "内详", "不详", "佚名", "无", "unknown", "none", "na", "n", "a")
    private val placeholder = Regex("(default|no.?pic|no.?image|placeholder|loading|logo|blank|无封面|暂无)", RegexOption.IGNORE_CASE)
    private val imageId = Regex("(p\\d{8,}|[a-f\\d]{24,64})", RegexOption.IGNORE_CASE)
    private val imageTypes = setOf("jpg", "jpeg", "webp", "png", "avif")
    private val serialKinds = setOf("剧集", "短剧", "综艺")
    private val featureKinds = setOf("电影", "纪录片")

    private class Evidence(val movie: Movie, val index: Int = 0) {
        val title = movie.identityTitle
        val year = movie.releaseYear
        val kind = movie.mediaKind
        val id = movie.doubanId
        val directors = names(movie.director)
        val actors = names(movie.actors).take(5)
        val cover = posterKey(movie.pic)
        val serial = movie.episodic

        fun contradicts(other: Evidence): Boolean =
            (title != other.title && movie.identityName != other.movie.identityName) ||
                different(year, other.year) ||
                different(id, other.id) ||
                different(serial, other.serial) ||
                (directors.isNotEmpty() && other.directors.isNotEmpty() && directors.none(other.directors::contains)) ||
                ((id == null || id != other.id) && actors.size >= 2 && other.actors.size >= 2 && actors.none(other.actors::contains))

        fun matches(other: Evidence, requireProof: Boolean = false): Boolean {
            if (title.isBlank() || contradicts(other)) return false
            if (movie.clipKind != other.movie.clipKind) return false
            if (movie.sameRecord(other.movie)) return true
            val sameYear = year != null && year == other.year
            val sameId = id != null && id == other.id
            val firstPrint = movie.coverFingerprint
            val otherPrint = other.movie.coverFingerprint
            val sameCover = cover != null && cover == other.cover ||
                firstPrint != null && otherPrint != null && firstPrint.matches(otherPrint)
            val sameCredits = directors.any(other.directors::contains) && actors.any(other.actors::contains)
            val compatibleKind = kind == other.kind || kind.isBlank() || other.kind.isBlank()
            // 紧贴片名的年份也可能是系列名的一部分，只在有额外证据时视作同名。
            if (movie.identityName != other.movie.identityName && !sameId && !(sameYear && (sameCover || sameCredits))) return false
            if (sameId && (compatibleKind || sameCover || sameCredits)) return true
            val formatConflict = kind in serialKinds && other.kind in featureKinds ||
                kind in featureKinds && other.kind in serialKinds
            if (sameCover && (!formatConflict || serial != null && serial == other.serial)) return true
            if (!sameYear) return false
            if (compatibleKind) return sameCredits ||
                !requireProof && kind.isNotBlank() && kind == other.kind && id == other.id && (cover == null || other.cover == null)
            return sameCredits
        }
    }

    fun partition(movies: List<Movie>): List<List<Movie>> =
        movies.groupBy { it.titleBucket }.values.flatMap(::partitionTitle)

    /** 同一作品的基础身份：标题（去年份后缀）+ 年份 + 媒介类型；不含来源和豆瓣号。 */
    fun baseKey(movie: Movie): String = listOf(
        movie.identityTitle.ifBlank { movie.matchName.ifBlank { movie.name } },
        movie.releaseYear?.toString().orEmpty(),
        movie.mediaKind
    ).joinToString(KEY_SEPARATOR)

    /** 历史/收藏的持久化键：有豆瓣号时用它区分同名同年作品。 */
    fun workKey(movie: Movie): String {
        val douban = movie.doubanId
        val record = if (douban != null) "d:$douban" else {
            val detail = if (movie.vodId.isNotBlank()) movie.vodId else "${movie.recordKey}$KEY_SEPARATOR${movie.pic}"
            listOf("src", movie.sourceKey, movie.sourceApi, detail).joinToString(KEY_SEPARATOR)
        }
        return baseKey(movie) + KEY_SEPARATOR + record
    }

    fun archiveKey(movie: Movie): String = workKey(movie)

    fun sameSavedWork(first: Movie, second: Movie): Boolean {
        if (first == second) return true
        // 缺豆瓣号的记录不能主动认领任何已知作品；反方向仍允许证据确认的跨源回查。
        if (first.doubanId == null && second.doubanId != null) return false
        return Evidence(first).matches(Evidence(second), requireProof = true)
    }

    fun sameWork(first: Movie, second: Movie): Boolean =
        partition(listOf(first, second)).size == 1

    private const val KEY_SEPARATOR = "\u001f"

    fun couldShareCover(first: Movie, second: Movie): Boolean =
        first.pic.isNotBlank() && second.pic.isNotBlank() && first.pic != second.pic &&
            first.titleBucket == second.titleBucket && first.clipKind == second.clipKind &&
            !Evidence(first).contradicts(Evidence(second))

    private fun partitionTitle(movies: List<Movie>): List<List<Movie>> {
        if (movies.size == 1) return listOf(movies)
        val records = movies.mapIndexed { index, movie -> Evidence(movie, index) }
        val ordered = records.sortedWith(
            compareByDescending<Evidence> { it.id != null }
                .thenByDescending { it.year != null }
                .thenByDescending { it.directors.isNotEmpty() }
                .thenByDescending { it.serial != null }
                .thenByDescending { it.kind.isNotBlank() }
                .thenBy { it.movie.uid }
        )
        val works = ArrayList<MutableList<Evidence>>()
        for (record in ordered) {
            // 每条记录须与整组相容。也吻合多个不同作品的记录保持独立。
            val targets = works.asSequence().filter { work -> work.all(record::matches) }.take(2).toList()
            targets.singleOrNull()?.add(record) ?: works.add(mutableListOf(record))
        }
        return works.map { it.sortedBy(Evidence::index) }.sortedBy { it.first().index }
            .map { group -> group.map(Evidence::movie) }
    }

    fun compatibleDetail(first: Movie, returned: Movie): Boolean {
        if (first.vodId.isBlank() || first.vodId != returned.vodId) return false
        val reference = Evidence(first)
        val known = Evidence(if (returned.name.isBlank()) returned.copy(name = first.name) else returned)
        if (reference.contradicts(known) || returned.clipKind != null && first.clipKind != returned.clipKind) return false
        val sameId = reference.id != null && reference.id == known.id
        val sameCoverYear = reference.year != null && reference.year == known.year &&
            reference.cover != null && reference.cover == known.cover
        if (returned.name.isNotBlank() && first.identityName != returned.identityName && !sameId && !sameCoverYear) return false
        return reference.kind.isBlank() || known.kind.isBlank() || reference.kind == known.kind ||
            sameId || sameCoverYear
    }

    private fun <T> different(first: T?, second: T?): Boolean = first != null && second != null && first != second

    private fun names(raw: String): List<String> = creditSeparator.split(raw)
        .map { it.trim().lowercase().replace(creditPunctuation, "") }
        .filter { it.isNotBlank() && it !in emptyCredits }.distinct()

    private fun posterKey(raw: String): String? {
        val url = raw.toHttpUrlOrNull() ?: return null
        val file = url.pathSegments.lastOrNull()?.substringBeforeLast('.')?.takeIf { it.isNotBlank() } ?: return null
        if (url.pathSegments.last().substringAfterLast('.', "").lowercase() !in imageTypes ||
            placeholder.containsMatchIn(file)) return null
        if (imageId.matches(file)) return file.lowercase()
        return url.host + ":" + url.port + url.encodedPath + url.encodedQuery?.let { "?$it" }.orEmpty()
    }
}
