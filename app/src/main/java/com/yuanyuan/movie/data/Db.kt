package com.yuanyuan.movie.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext

class DbHelper(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "yuanyuan.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        createHistory(db)
        createFavorite(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE history ADD COLUMN episode_name TEXT")
            db.execSQL("ALTER TABLE history ADD COLUMN line_name TEXT")
        }
        if (oldVersion < 3) {
            rebuildHistory(db)
            rebuildFavorite(db)
        }
    }

    private fun createHistory(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE history (name TEXT PRIMARY KEY, base_key TEXT, data TEXT, ep INTEGER, " +
                "pos INTEGER, dur INTEGER, updated INTEGER, episode_name TEXT, line_name TEXT)"
        )
        db.execSQL("CREATE INDEX history_base ON history(base_key)")
    }

    private fun createFavorite(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE favorite (name TEXT PRIMARY KEY, base_key TEXT, data TEXT, added INTEGER)")
        db.execSQL("CREATE INDEX favorite_base ON favorite(base_key)")
    }

    /**
     * v3 按作品保存记录，使用片名索引缩小跨源查询范围。
     */
    private fun rebuildHistory(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE history RENAME TO history_v2")
        createHistory(db)
        val migrated = ArrayList<Movie>()
        db.rawQuery(
            "SELECT name, data, ep, pos, dur, updated, episode_name, line_name FROM history_v2 " +
                "ORDER BY updated ASC", null
        ).use { c ->
            while (c.moveToNext()) {
                val movie = parseMovie(c.getString(1)) ?: continue
                val values = ContentValues().apply {
                    put("name", MovieIdentity.workKey(movie))
                    put("base_key", movie.titleBucket)
                    put("data", c.getString(1))
                    put("ep", c.getInt(2))
                    put("pos", c.getLong(3))
                    put("dur", c.getLong(4))
                    put("updated", c.getLong(5))
                    put("episode_name", c.getString(6).orEmpty())
                    put("line_name", c.getString(7).orEmpty())
                }
                db.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE)
                migrated.add(movie)
            }
        }
        db.execSQL("DROP TABLE history_v2")
        // 旧片头片尾只按片名存，仅在旧历史里该片名唯一时回填；多个同名作品时宁可不迁移。
        migrated.groupBy { it.matchName.ifBlank { it.name } }
            .values.filter { it.size == 1 }
            .forEach { Prefs.migrateLegacySkipTimes(it.single()) }
    }

    private fun rebuildFavorite(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE favorite RENAME TO favorite_v2")
        createFavorite(db)
        db.rawQuery("SELECT name, data, added FROM favorite_v2 ORDER BY added ASC", null).use { c ->
            while (c.moveToNext()) {
                val movie = parseMovie(c.getString(1)) ?: continue
                val values = ContentValues().apply {
                    put("name", MovieIdentity.workKey(movie))
                    put("base_key", movie.titleBucket)
                    put("data", c.getString(1))
                    put("added", c.getLong(2))
                }
                db.insertWithOnConflict("favorite", null, values, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }
        db.execSQL("DROP TABLE favorite_v2")
    }

    private fun parseMovie(json: String?): Movie? =
        runCatching { Json.gson.fromJson(json, Movie::class.java) }.getOrNull()
}

object Db {
    private var helper: DbHelper? = null
    private val historyWriter = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val historyDispatcher = historyWriter.asCoroutineDispatcher()
    private const val historyColumns = "data, ep, pos, dur, updated, episode_name, line_name"
    private val historyLock = Any()
    private var historyRevision = 0L

    fun init(context: Context) {
        helper = DbHelper(context)
    }

    private fun db(): SQLiteDatabase? = helper?.writableDatabase

    private fun historyRows(movie: Movie): List<Pair<String, HistoryEntry>> {
        val list = ArrayList<Pair<String, HistoryEntry>>()
        val base = movie.titleBucket
        runCatching {
            db()?.rawQuery(
                "SELECT name, $historyColumns FROM history WHERE base_key=? " +
                    "ORDER BY updated DESC",
                arrayOf(base)
            )?.use { c ->
                while (c.moveToNext()) {
                    val entry = c.historyEntry(1) ?: continue
                    list.add(c.getString(0) to entry)
                }
            }
        }
        return matchingRows(movie, list) { it.movie }
    }

    private fun favoriteRows(movie: Movie): List<Pair<String, Movie>> {
        val list = ArrayList<Pair<String, Movie>>()
        val base = movie.titleBucket
        runCatching {
            db()?.rawQuery(
                "SELECT name, data FROM favorite WHERE base_key=? ORDER BY added DESC",
                arrayOf(base)
            )?.use { c ->
                while (c.moveToNext()) {
                    val stored = parseMovie(c.getString(1)) ?: continue
                    list.add(c.getString(0) to stored)
                }
            }
        }
        return matchingRows(movie, list) { it }
    }

    private fun <T> matchingRows(movie: Movie, rows: List<Pair<String, T>>, record: (T) -> Movie): List<Pair<String, T>> {
        val key = MovieIdentity.workKey(movie)
        val identified = rows.map { record(it.second) }.filter { it.doubanId != null }
        val matches = rows.filter { row ->
            val stored = record(row.second)
            if (row.first == key) return@filter true
            if (!MovieIdentity.sameSavedWork(movie, stored)) return@filter false
            if (movie.doubanId == null || stored.doubanId != null || movie.sameRecord(stored)) return@filter true
            identified.none { other ->
                other.doubanId != movie.doubanId && MovieIdentity.sameSavedWork(stored, other)
            }
        }
        val ambiguous = matches.indices.any { first ->
            (first + 1 until matches.size).any { second ->
                !MovieIdentity.sameSavedWork(record(matches[first].second), record(matches[second].second))
            }
        }
        val chosen = if (!ambiguous) matches else matches.filter { it.first == key || movie.sameRecord(record(it.second)) }
        // 有精确作品键时优先它；无 ID 记录绝不能被更新的同名已知版本挤出。
        return chosen.sortedWith(compareByDescending<Pair<String, T>> { it.first == key })
    }

    /** 删除只触及同豆瓣身份的行；无 ID 记录不会被已知作品连带删除。 */
    private fun <T> sameIdentityRows(movie: Movie, rows: List<Pair<String, T>>, record: (T) -> Movie): List<Pair<String, T>> {
        val key = MovieIdentity.workKey(movie)
        return rows.filter { it.first == key || record(it.second).doubanId == movie.doubanId }
    }

    fun saveHistory(movie: Movie, episodeIndex: Int, position: Long, duration: Long,
                    episodeName: String = "", lineName: String = "") {
        synchronized(historyLock) {
            val rows = historyRows(movie)
            val inherited = rows.firstNotNullOfOrNull { it.second.movie.doubanId }
            val stored = if (movie.doubanId == null && inherited != null) movie.copy(doubanId = inherited) else movie
            val key = mergeKey(rows, stored) { it.movie }
            val base = stored.titleBucket
            val values = ContentValues().apply {
                put("name", key)
                put("base_key", base)
                put("data", Json.gson.toJson(stored))
                put("ep", episodeIndex)
                put("pos", position)
                put("dur", duration)
                put("updated", System.currentTimeMillis())
                put("episode_name", episodeName)
                put("line_name", lineName)
            }
            runCatching {
                val database = db() ?: return
                database.beginTransaction()
                try {
                    check(database.insertWithOnConflict("history", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                    // 只合并同豆瓣身份的行；无 ID 记录始终保留独立来源键。
                    rows.filter { it.first != key && it.second.movie.doubanId == stored.doubanId }
                        .forEach {
                            database.delete("history", "name=?", arrayOf(it.first))
                        }
                    database.setTransactionSuccessful()
                } finally {
                    database.endTransaction()
                }
            }
        }
    }

    private fun targetKey(existing: List<String>, movie: Movie): String =
        if (movie.doubanId == null) existing.firstOrNull() ?: MovieIdentity.workKey(movie)
        else MovieIdentity.workKey(movie)

    /**
     * 有 ID 的作品遇到唯一且证据可确认的无 ID 行时，沿用无 ID 行的键写入合并后的数据，
     * 这样同一行既能被无 ID 来源按原键读到，也能被有 ID 来源按作品身份读到；存在竞争版本时不合并。
     */
    private fun <T> mergeKey(rows: List<Pair<String, T>>, stored: Movie, record: (T) -> Movie): String {
        if (stored.doubanId != null && rows.size == 1) {
            val only = rows.single()
            if (record(only.second).doubanId == null) return only.first
        }
        return targetKey(rows.map { it.first }, stored)
    }

    fun history(limit: Int = 60): List<HistoryEntry> {
        val list = ArrayList<HistoryEntry>()
        runCatching {
            db()?.rawQuery(
                "SELECT $historyColumns FROM history ORDER BY updated DESC LIMIT $limit", null
            )?.use { c ->
                while (c.moveToNext()) {
                    val entry = c.historyEntry() ?: continue
                    if (!CmsApi.isAdult(entry.movie.name, entry.movie.type)) list.add(entry)
                }
            }
        }
        return list
    }

    fun historyOf(movie: Movie): HistoryEntry? = runCatching { historyRows(movie).firstOrNull()?.second }.getOrNull()

    private fun Cursor.historyEntry(offset: Int = 0): HistoryEntry? {
        val movie = parseMovie(getString(offset)) ?: return null
        return HistoryEntry(movie, getInt(offset + 1), getLong(offset + 2), getLong(offset + 3),
            getLong(offset + 4), getString(offset + 5).orEmpty(), getString(offset + 6).orEmpty())
    }

    // 播放页退出时异步保存，详情页排在同一队列读取，才能显示刚切到的那一集。
    suspend fun latestHistoryOf(movie: Movie): HistoryEntry? = withContext(historyDispatcher) { historyOf(movie) }

    /** 跨片源查询同一聚合组下最新的观看记录，避免播放页自动换源后详情页丢续播进度。 */
    suspend fun latestHistoryOfGroup(group: MovieGroup): HistoryEntry? = withContext(historyDispatcher) {
        val candidates = (listOf(group.movie) + group.sources).distinctBy { "${it.sourceKey}:${it.vodId}:${it.matchName}" }
        candidates.mapNotNull { historyOf(it) }.maxByOrNull { it.updatedAt }
    }

    fun saveHistoryAsync(movie: Movie, episodeIndex: Int, position: Long, duration: Long,
                         episodeName: String = "", lineName: String = "") {
        val revision = synchronized(historyLock) { historyRevision }
        historyWriter.execute {
            synchronized(historyLock) {
                if (revision == historyRevision) saveHistory(movie, episodeIndex, position, duration, episodeName, lineName)
            }
        }
    }

    fun removeHistory(movie: Movie) {
        synchronized(historyLock) {
            historyRevision++
            val keys = sameIdentityRows(movie, historyRows(movie)) { it.movie }.map { it.first }
            runCatching {
                val database = db() ?: return
                keys.distinct().forEach { database.delete("history", "name=?", arrayOf(it)) }
            }
        }
    }

    fun clearHistory() {
        synchronized(historyLock) {
            historyRevision++
            runCatching { db()?.delete("history", null, null) }
        }
    }

    @Synchronized
    fun saveFavorite(movie: Movie) {
        val rows = favoriteRows(movie)
        val inherited = rows.firstNotNullOfOrNull { it.second.doubanId }
        val stored = if (movie.doubanId == null && inherited != null) movie.copy(doubanId = inherited) else movie
        val key = mergeKey(rows, stored) { it }
        val values = ContentValues().apply {
            put("name", key)
            put("base_key", movie.titleBucket)
            put("data", Json.gson.toJson(stored))
            put("added", System.currentTimeMillis())
        }
        runCatching {
            val database = db() ?: return
            database.beginTransaction()
            try {
                check(database.insertWithOnConflict("favorite", null, values, SQLiteDatabase.CONFLICT_REPLACE) != -1L)
                rows.filter { it.first != key && it.second.doubanId == stored.doubanId }
                    .forEach { database.delete("favorite", "name=?", arrayOf(it.first)) }
                database.setTransactionSuccessful()
            } finally {
                database.endTransaction()
            }
        }
    }

    @Synchronized
    fun removeFavorite(movie: Movie) {
        runCatching {
            val database = db() ?: return
            val keys = sameIdentityRows(movie, favoriteRows(movie)) { it }.map { it.first }
            keys.distinct().forEach { database.delete("favorite", "name=?", arrayOf(it)) }
        }
    }

    fun isFavorite(movie: Movie): Boolean = favoriteRows(movie).isNotEmpty()

    fun favorites(): List<Movie> {
        val list = ArrayList<Movie>()
        runCatching {
            db()?.rawQuery("SELECT data FROM favorite ORDER BY added DESC", null)?.use { c ->
                while (c.moveToNext()) {
                    parseMovie(c.getString(0))
                        ?.takeUnless { CmsApi.isAdult(it.name, it.type) }?.let { list.add(it) }
                }
            }
        }
        return list
    }

    @Synchronized
    fun clearFavorites() {
        runCatching { db()?.delete("favorite", null, null) }
    }

    private fun parseMovie(json: String?): Movie? =
        runCatching { Json.gson.fromJson(json, Movie::class.java) }.getOrNull()
}
