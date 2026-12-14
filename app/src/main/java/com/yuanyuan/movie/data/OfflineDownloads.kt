package com.yuanyuan.movie.data

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.StreamKey
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.scheduler.Scheduler
import com.yuanyuan.movie.R
import com.yuanyuan.movie.ui.MainActivity
import com.yuanyuan.movie.ui.PlaybackFallback
import com.yuanyuan.movie.ui.PlaybackQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@UnstableApi
internal object OfflineDownloads {
    data class Label(
        val title: String, val episode: String, val year: String = "", val type: String = "",
        val width: Int = 0, val height: Int = 0,
        val series: Boolean? = null, val doubanId: Long? = null,
        /** 新缓存记录写入的稳定作品身份；旧记录为空，归档时按保守规则拆分。 */
        val workKey: String? = null,
        val sourceKey: String? = null,
        val vodId: String? = null,
        val pic: String? = null
    ) {
        val pixels get() = width.toLong() * height
        val resolution get() = minOf(width, height).takeIf { it > 0 }?.let { "$it" + "p" }
    }
    data class BatchResult(val added: Int, val cached: Int, val unavailable: Int)
    private data class HlsTracks(val keys: List<StreamKey> = emptyList(), val width: Int = 0, val height: Int = 0)

    const val USER_PAUSED = 1
    private val preparationGate = Semaphore(3)
    private val recovery = Executors.newSingleThreadExecutor()
    private lateinit var cache: SimpleCache
    @Volatile private var downloadManager: DownloadManager? = null

    @Synchronized
    fun manager(context: Context): DownloadManager {
        downloadManager?.let { return it }
        val app = context.applicationContext
        val database = StandaloneDatabaseProvider(app)
        cache = SimpleCache(File(app.filesDir, "offline-media"), NoOpCacheEvictor(), database)
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(CmsApi.UA).setAllowCrossProtocolRedirects(true)
            .setContentTypePredicate { type ->
                !type.orEmpty().contains("text/html", ignoreCase = true) &&
                    !type.orEmpty().contains("application/json", ignoreCase = true)
            }
        val workers = Executors.newFixedThreadPool(OfflineTransfer.PARALLEL_DOWNLOADS * OfflineTransfer.PARTS_PER_DOWNLOAD)
        val transfer = OfflineTransfer(cache, upstream, workers)
        return DownloadManager(app, DefaultDownloadIndex(database), transfer).apply {
            maxParallelDownloads = OfflineTransfer.PARALLEL_DOWNLOADS
            resumeDownloads()
            downloadManager = this
        }
    }

    /** 启动失败时不要吞掉成“正在下载”；调用方可以据此继续等待回到前台。 */
    fun startService(context: Context): Boolean = try {
        DownloadService.startForeground(context, OfflineDownloadService::class.java)
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    } catch (_: Exception) {
        false
    }

    /**
     * App 启动时恢复上次未完成的下载。只读取已在 Media3 索引里的任务，不会重新创建
     * 已删除的准备项；启动失败会保持排队，等下次前台再试，不伪造进度。
     */
    fun recover(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        val state = app.getSharedPreferences("offline_state", Context.MODE_PRIVATE)
        if (!force && !state.getBoolean("pending", false) &&
            !File(app.filesDir, "offline-media").isDirectory) return
        recovery.execute {
            runCatching {
                val downloads = manager(app)
                val pending = downloads.downloadIndex.getDownloads(
                    Download.STATE_QUEUED, Download.STATE_DOWNLOADING,
                    Download.STATE_RESTARTING, Download.STATE_REMOVING
                ).use { it.moveToFirst() }
                if (pending) {
                    startService(app)
                } else {
                    state.edit().putBoolean("pending", false).apply()
                }
            }
        }
    }

    fun registeredRequests(context: Context, ids: Set<String>): Set<String>? = runCatching {
        val index = manager(context).downloadIndex
        ids.filterTo(HashSet()) { index.getDownload(it) != null }
    }.getOrNull()

    fun cacheOnly(context: Context): CacheDataSource.Factory {
        manager(context)
        return CacheDataSource.Factory().setCache(cache)
            .setCacheWriteDataSinkFactory(null)
    }

    fun castMedia(context: Context, request: DownloadRequest): OfflineCastMedia {
        val factory = cacheOnly(context)
        return OfflineCastMedia(request, cache, factory)
    }

    fun label(request: DownloadRequest): Label =
        runCatching { Json.gson.fromJson(request.data.decodeToString(), Label::class.java) }
            .getOrNull()?.let {
                // 旧版请求的 data 没有 workKey/sourceKey/vodId，Gson 会把缺失字段留成 null；
                // 用显式构造代替 copy，避免非空参数校验崩溃。
                Label(
                    title = it.title.orEmpty().ifBlank { "视频" },
                    episode = it.episode.orEmpty().ifBlank { "正片" },
                    year = it.year.orEmpty(),
                    type = it.type.orEmpty(),
                    width = it.width,
                    height = it.height,
                    series = it.series,
                    doubanId = it.doubanId,
                    workKey = it.workKey,
                    sourceKey = it.sourceKey,
                    vodId = it.vodId,
                    pic = it.pic?.takeIf { p -> p.isNotBlank() }
                )
            } ?: Label("视频", "正片")

    fun episodeLabel(movie: Movie, line: PlayLine, episode: Episode): Label = Label(
        movie.name, episode.name.ifBlank { "正片" }, movie.releaseYear?.toString().orEmpty(),
        movie.type, series = true.takeIf { line.episodes.size > 1 || movie.episodic == true },
        doubanId = movie.doubanId, workKey = MovieIdentity.archiveKey(movie),
        sourceKey = movie.sourceKey, vodId = movie.vodId,
        pic = movie.pic.takeIf { it.isNotBlank() }
    )

    private fun progress(context: Context) = context.getSharedPreferences("offline_positions", Context.MODE_PRIVATE)
    fun position(context: Context, id: String): Long = progress(context).getLong(id, 0L)
    fun savePosition(context: Context, id: String, position: Long) {
        progress(context).edit().putLong(id, position).apply()
    }

    /**
     * 旧下载的 Label 可能没有宽高。实际播放确认选中的视频尺寸后落一个旁路值，
     * 缓存列表据此显示可信分辨率；不使用片名或未播放的探测结果猜测。
     */
    fun saveResolvedResolution(context: Context, requestId: String, width: Int, height: Int) {
        if (width <= 0 || height <= 0 || requestId.isBlank()) return
        progress(context).edit().putString("resolution_$requestId", "${width}x${height}").apply()
    }

    fun resolvedResolutions(context: Context): Map<String, Pair<Int, Int>> {
        val out = HashMap<String, Pair<Int, Int>>()
        runCatching {
            for ((key, value) in progress(context).all) {
                if (!key.startsWith("resolution_") || value !is String) continue
                val parts = value.split('x')
                val width = parts.getOrNull(0)?.toIntOrNull() ?: continue
                val height = parts.getOrNull(1)?.toIntOrNull() ?: continue
                if (width > 0 && height > 0) out[key.removePrefix("resolution_")] = width to height
            }
        }
        return out
    }

    fun queue(context: Context, request: DownloadRequest): Boolean {
        val downloads = manager(context)
        val old = downloads.downloadIndex.getDownload(request.id)
        if (old?.state == Download.STATE_COMPLETED &&
            (old.request.streamKeys.isEmpty() || old.request.streamKeys.containsAll(request.streamKeys))) return false
        // 同一管理器按顺序处理入队和删除，避免延迟到达的服务指令重新添加任务。
        downloads.addDownload(request)
        context.applicationContext.getSharedPreferences("offline_state", Context.MODE_PRIVATE)
            .edit().putBoolean("pending", true).apply()
        startService(context)
        return true
    }

    fun remove(context: Context, ids: Set<String>) {
        if (ids.isEmpty()) return
        val downloads = manager(context)
        val positions = progress(context).edit()
        for (id in ids) {
            downloads.removeDownload(id)
            positions.remove(id)
        }
        positions.apply()
    }

    suspend fun prepareBatch(
        detail: MovieDetail, group: MovieGroup, lineIndex: Int, selected: List<Int>,
        inspect: suspend (DownloadRequest) -> PlaybackQuality? = { null },
        onProgress: (Int, Int, Int) -> Unit = { _, _, _ -> },
        onPrepared: (Int, String?, Boolean) -> Unit = { _, _, _ -> },
        stillWanted: (Int) -> Boolean = { true },
        enqueue: (DownloadRequest) -> Boolean
    ): BatchResult = coroutineScope {
        val line = detail.lines.getOrNull(lineIndex) ?: return@coroutineScope BatchResult(0, 0, selected.size)
        if (selected.none(stillWanted)) return@coroutineScope BatchResult(0, 0, 0)
        val verified = group.withMatchingSources(listOf(detail.movie))
        val expanded = if (verified.acceptsDetail(detail.movie) && detail.movie.directLines.isNullOrEmpty())
            attempt { CmsApi.enrichGroup(verified, retry = true) } ?: verified else verified
        val alternatives = expanded.sources.filterNot { it.sameRecord(detail.movie) }
                .map { movie ->
                    async {
                        preparationGate.withPermit {
                            if (selected.none(stillWanted)) return@withPermit null
                            withTimeoutOrNull(9_000) {
                                attempt { CmsApi.detail(movie) }?.takeIf { expanded.acceptsDetail(it.movie) }
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
        val backups = detail.lines.filterIndexed { i, _ -> i != lineIndex } + alternatives.flatMap { it.lines }
        val results = selected.distinct().map { index ->
            async {
                if (!stillWanted(index)) return@async null
                val episode = line.episodes.getOrNull(index) ?: run {
                    onPrepared(index, null, false)
                    return@async null
                }
                val candidates = (listOf(episode) + backups.mapNotNull { other ->
                    PlaybackFallback.matchingEpisode(detail.movie, line, episode, other)?.let { other.episodes[it] }
                }).distinctBy { it.url }
                val checked = AtomicInteger()
                val episodeLabel = episodeLabel(detail.movie, line, episode)
                onProgress(index, 0, candidates.size)
                val choices = candidates.map { candidate ->
                    async {
                        val prepared = preparationGate.withPermit {
                            if (!stillWanted(index)) return@withPermit null
                            val request = attempt {
                                request(detail.movie, candidate.copy(name = episode.name.ifBlank { "正片" }))
                            } ?: return@withPermit null
                            val tag = label(request)
                            val measured = if (tag.pixels > 0) null else attempt { inspect(request) }
                            requestWithLabel(request, episodeLabel.copy(
                                width = measured?.width ?: tag.width, height = measured?.height ?: tag.height
                            ))
                        }
                        onProgress(index, checked.incrementAndGet(), candidates.size)
                        prepared
                    }
                }.awaitAll().filterNotNull()
                if (!stillWanted(index)) return@async null
                val ready = choices.maxByOrNull { label(it).pixels }
                val added = ready?.let { runCatching { enqueue(it) }.getOrNull() }
                onPrepared(index, ready?.id?.takeIf { added != null }, added == true)
                added
            }
        }.awaitAll()
        BatchResult(results.count { it == true }, results.count { it == false }, results.count { it == null })
    }

    private suspend fun <T> attempt(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun requestWithLabel(request: DownloadRequest, label: Label): DownloadRequest =
        DownloadRequest.Builder(request.id, request.uri)
            .setMimeType(request.mimeType).setStreamKeys(request.streamKeys)
            .setData(Json.gson.toJson(label).encodeToByteArray()).build()

    suspend fun request(movie: Movie, episode: Episode): DownloadRequest {
        val url = episode.url.toHttpUrlOrNull()
            ?.takeIf { it.username.isEmpty() && it.password.isEmpty() }
            ?: error("此线路没有可缓存的视频地址")
        val mime = if (episode.mimeType == MimeTypes.APPLICATION_M3U8 || url.encodedPath.endsWith(".m3u8", true)) {
            MimeTypes.APPLICATION_M3U8
        } else CmsApi.probeDownloadMime(url) ?: error("此地址暂不可缓存")
        val tracks = if (mime == MimeTypes.APPLICATION_M3U8) hlsTracks(url) else HlsTracks()
        val id = MessageDigest.getInstance("SHA-256").digest(url.toString().encodeToByteArray())
            .joinToString("") { "%02x".format(it) }
        return DownloadRequest.Builder(id, Uri.parse(url.toString()))
            .setMimeType(mime)
            .setStreamKeys(tracks.keys)
            .setData(Json.gson.toJson(Label(movie.name, episode.name, movie.releaseYear?.toString().orEmpty(),
                movie.type, tracks.width, tracks.height, movie.episodic, movie.doubanId,
                MovieIdentity.archiveKey(movie), movie.sourceKey, movie.vodId,
                movie.pic.takeIf { it.isNotBlank() }))
                .encodeToByteArray())
            .build()
    }

    private suspend fun playlist(url: HttpUrl, master: HlsMultivariantPlaylist? = null): HlsPlaylist {
        require(url.noCredentials)
        val (resolved, text) = CmsApi.fetchPlaylist(url) ?: error("暂时无法读取缓存线路")
        val parser = if (master == null) HlsPlaylistParser() else HlsPlaylistParser(master, null)
        return text.byteInputStream().use { parser.parse(Uri.parse(resolved.toString()), it) }
    }

    private suspend fun requireVod(value: HlsPlaylist) {
        if (value !is HlsMediaPlaylist || !value.hasEndTag || value.segments.isEmpty()) {
            error("此线路是直播或尚未完整发布")
        }
        if (value.protectionSchemes != null || value.segments.any { it.drmInitData != null }) {
            error("此线路受播放保护，无法使用本地缓存")
        }
        val segment = value.segments.firstOrNull { !it.hasGapTag } ?: error("没有可下载的视频分片")
        val url = value.baseUri.toHttpUrlOrNull()?.resolve(segment.url) ?: error("分片地址无效")
        require(CmsApi.probeDownloadPart(url, segment.byteRangeOffset, segment.byteRangeLength))
    }

    private suspend fun hlsTracks(url: HttpUrl): HlsTracks {
        val master = playlist(url)
        if (master !is HlsMultivariantPlaylist) {
            requireVod(master)
            return HlsTracks()
        }
        require(master.sessionKeyDrmInitData.isEmpty())
        val variants = master.variants.withIndex()
            .filter { (it.value.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY) == 0 }
            .sortedWith(compareByDescending<IndexedValue<HlsMultivariantPlaylist.Variant>> {
                it.value.format.width.coerceAtLeast(0).toLong() * it.value.format.height.coerceAtLeast(0)
            }.thenByDescending { it.value.format.bitrate })
        for ((index, variant) in variants) {
            val tracks = attempt {
                requireVod(playlist(variant.url.toString().toHttpUrlOrNull() ?: error("视频地址无效"), master))
                val audio = master.audios.withIndex().filter { it.value.groupId == variant.audioGroupId }
                    .maxByOrNull { it.value.format.selectionFlags and C.SELECTION_FLAG_DEFAULT }
                val keys = mutableListOf(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_VARIANT, index))
                audio?.value?.url?.let { audioUrl ->
                    requireVod(playlist(audioUrl.toString().toHttpUrlOrNull() ?: error("音轨地址无效"), master))
                    keys.add(StreamKey(HlsMultivariantPlaylist.GROUP_INDEX_AUDIO, audio.index))
                }
                HlsTracks(keys, variant.format.width.coerceAtLeast(0), variant.format.height.coerceAtLeast(0))
            }
            if (tracks != null) return tracks
        }
        error("找不到可缓存的画质")
    }
}

@UnstableApi
class OfflineDownloadService : DownloadService(34, 1000L, "offline_downloads", R.string.offline_cache, 0) {
    override fun getDownloadManager(): DownloadManager = OfflineDownloads.manager(this)
    override fun getScheduler(): Scheduler? = null

    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification {
        val open = PendingIntent.getActivity(this, 34, MainActivity.downloadsIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return DownloadNotificationHelper(this, "offline_downloads").buildProgressNotification(
            this, android.R.drawable.stat_sys_download, open, getString(R.string.offline_cache),
            downloads, notMetRequirements
        )
    }
}
