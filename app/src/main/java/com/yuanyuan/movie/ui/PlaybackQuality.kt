package com.yuanyuan.movie.ui

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.hls.playlist.HlsMediaPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsMultivariantPlaylist
import androidx.media3.exoplayer.hls.playlist.HlsPlaylistParser
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.android.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

internal data class PlaybackTarget(
    val detail: MovieDetail,
    val lineIndex: Int,
    val episodeIndex: Int
) {
    val episode: Episode get() = detail.lines[lineIndex].episodes[episodeIndex]
    val resolutionKey: List<Any> get() = listOf(detail.movie.uid, detail.movie.sourceApi,
        detail.lines[lineIndex].name, lineIndex, episode.name.trim(), episodeIndex)
}

internal enum class FluencyTier(val rank: Int) {
    FAST(0),
    NORMAL(1),
    SLOW(2)
}

internal data class PlaybackQuality(
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val latencyMs: Long = 0L,
    val throughputBps: Long = 0L
) {
    val pixels: Long get() = width.toLong() * height
    val resolution: String get() = resolutionLabel(width, height)

    val fluencyTier: FluencyTier get() = when {
        throughputBps in 1L until SLOW_THROUGHPUT_BPS -> FluencyTier.SLOW
        latencyMs > NORMAL_LATENCY_MS -> FluencyTier.SLOW
        latencyMs in 1L..FAST_LATENCY_MS ->
            if (throughputBps <= 0L || throughputBps >= FAST_THROUGHPUT_BPS) FluencyTier.FAST else FluencyTier.NORMAL
        latencyMs in (FAST_LATENCY_MS + 1L)..NORMAL_LATENCY_MS -> FluencyTier.NORMAL
        throughputBps >= FAST_THROUGHPUT_BPS -> FluencyTier.FAST
        else -> FluencyTier.NORMAL
    }

    /** 仅当候选源本身流畅（非慢源/限速源且实测视频延迟不高于 1.2s）才允许自动升画质，防止越升越卡。 */
    val isSmoothForUpgrade: Boolean get() =
        fluencyTier != FluencyTier.SLOW && (latencyMs <= 0L || latencyMs <= UPGRADE_MAX_LATENCY_MS)

    fun improves(current: PlaybackQuality, positionMs: Long): Boolean {
        if (durationMs <= 0 || current.durationMs <= 0) return false
        if (!isSmoothForUpgrade) return false
        val tolerance = (current.durationMs / 100).coerceIn(2_000L, 20_000L)
        return pixels > current.pixels &&
            abs(durationMs - current.durationMs) <= tolerance &&
            minOf(durationMs, current.durationMs) - positionMs > 8_000L
    }

    fun formatMenuTag(): String {
        if (latencyMs <= 0L) return resolution
        val lat = formatLatencyMs(latencyMs)
        return if (fluencyTier == FluencyTier.SLOW) "$resolution · $lat · 较慢" else "$resolution · $lat"
    }

    companion object {
        const val FAST_LATENCY_MS = 600L
        const val NORMAL_LATENCY_MS = 1_800L
        const val UPGRADE_MAX_LATENCY_MS = 1_200L
        const val SLOW_THROUGHPUT_BPS = 250_000L
        const val FAST_THROUGHPUT_BPS = 600_000L

        /** 先按流畅度分档（流畅 > 一般 > 较慢），同档内按分辨率降序，同分辨率再按实测延迟升序。 */
        val rankComparator: Comparator<PlaybackQuality> =
            compareBy<PlaybackQuality> { it.fluencyTier.rank }
                .thenByDescending { it.pixels }
                .thenBy { if (it.latencyMs > 0L) it.latencyMs else Long.MAX_VALUE }
                .thenByDescending { it.throughputBps }

        fun formatLatencyMs(ms: Long): String = when {
            ms < 1_000L -> "${ms}ms"
            else -> String.format(Locale.US, "%.1fs", ms / 1000.0)
        }
    }
}

/**
 * 滑动窗口卡顿追踪器：识别“播几秒卡一下、单次不到 10 秒却反复转圈”的劣化源。
 * 自动忽略首播加载与用户手动拖动进度条后 4 秒内的正常缓冲。
 */
internal class PlaybackStutterTracker(
    private val windowMs: Long = WINDOW_MS,
    private val minStallMs: Long = MIN_STALL_MS,
    private val seekGraceMs: Long = SEEK_GRACE_MS,
    private val maxStallCount: Int = MAX_STALL_COUNT,
    private val maxCumulativeMs: Long = MAX_CUMULATIVE_MS
) {
    private data class StallEvent(val endMs: Long, val durationMs: Long)

    private val events = ArrayList<StallEvent>()
    private var everPlayed = false
    private var stallStartedAt = 0L
    private var lastUserSeekAt = 0L

    fun reset() {
        events.clear()
        everPlayed = false
        stallStartedAt = 0L
        lastUserSeekAt = 0L
    }

    fun onUserSeek(nowMs: Long) {
        lastUserSeekAt = nowMs
        stallStartedAt = 0L
    }

    fun onBufferingCancel() {
        stallStartedAt = 0L
    }

    fun onBufferingStart(nowMs: Long) {
        if (!everPlayed) return
        if (lastUserSeekAt > 0L && nowMs - lastUserSeekAt < seekGraceMs) return
        if (stallStartedAt == 0L) stallStartedAt = nowMs
    }

    fun onPlaying(nowMs: Long): Boolean {
        everPlayed = true
        if (stallStartedAt > 0L) {
            val dur = (nowMs - stallStartedAt).coerceAtLeast(0L)
            stallStartedAt = 0L
            if (dur >= minStallMs && (lastUserSeekAt == 0L || nowMs - lastUserSeekAt >= seekGraceMs)) {
                events.add(StallEvent(nowMs, dur))
            }
        }
        return shouldSwitch(nowMs)
    }

    fun onBufferingTick(nowMs: Long): Boolean {
        if (stallStartedAt <= 0L) return false
        return shouldSwitch(nowMs)
    }

    fun shouldSwitch(nowMs: Long): Boolean {
        prune(nowMs)
        val ongoing = if (stallStartedAt > 0L) (nowMs - stallStartedAt).coerceAtLeast(0L) else 0L
        val count = events.size + if (ongoing >= minStallMs) 1 else 0
        val total = events.sumOf { it.durationMs } + if (ongoing >= minStallMs) ongoing else 0L
        return count >= maxStallCount || total >= maxCumulativeMs
    }

    private fun prune(nowMs: Long) {
        val cutoff = nowMs - windowMs
        events.removeAll { it.endMs < cutoff }
    }

    companion object {
        const val WINDOW_MS = 45_000L
        const val MIN_STALL_MS = 1_200L
        const val SEEK_GRACE_MS = 4_000L
        const val MAX_STALL_COUNT = 3
        const val MAX_CUMULATIVE_MS = 12_000L
    }
}

internal data class QualityChoice(val target: PlaybackTarget, val quality: PlaybackQuality)

internal fun resolutionLabel(width: Int, height: Int): String =
    if (width > 0 && height > 0) "${minOf(width, height)}p" else "分辨率未知"

internal fun Episode.isHls(): Boolean = mimeType == MimeTypes.APPLICATION_M3U8 ||
    url.toHttpUrlOrNull()?.encodedPath?.substringAfterLast('.')?.lowercase() in setOf("m3u8", "m3u")

@OptIn(UnstableApi::class)
internal fun Episode.mediaItem(): MediaItem {
    val uri = Uri.parse(url)
    val path = uri.path.orEmpty()
    val mime = mimeType ?: MimeTypes.APPLICATION_M3U8.takeIf {
        path.endsWith(".m3u8", true) || path.endsWith(".m3u", true)
    }
    return MediaItem.Builder().setUri(uri).setMimeType(mime).build()
}

@OptIn(UnstableApi::class)
internal object PlaybackQualityProbe {
    private const val PROBE_TIMEOUT_MS = 5_000L
    private const val PROBE_BYTES = 2L * 1024 * 1024
    private const val SCAN_BYTES = 8L * 1024 * 1024
    private const val THROUGHPUT_MIN_BYTES = 64L * 1024
    private const val THROUGHPUT_MIN_SPAN_MS = 80L

    private class ProbeMetrics {
        @Volatile var firstOpenAt = 0L
        @Volatile var firstByteAt = 0L
        @Volatile var lastReadAt = 0L
        val totalBytes = AtomicLong(0L)

        fun recordOpen(nowMs: Long) {
            if (firstOpenAt == 0L) firstOpenAt = nowMs
        }

        fun recordRead(nowMs: Long, count: Int) {
            if (count <= 0) return
            if (firstByteAt == 0L) firstByteAt = nowMs
            lastReadAt = nowMs
            totalBytes.addAndGet(count.toLong())
        }

        fun latencyMs(fallbackStartAt: Long, nowMs: Long): Long {
            val open = firstOpenAt
            val first = firstByteAt
            return if (open > 0L && first >= open) (first - open).coerceAtLeast(1L)
            else (nowMs - fallbackStartAt).coerceAtLeast(1L)
        }

        fun throughputBps(): Long {
            val bytes = totalBytes.get()
            val span = lastReadAt - firstByteAt
            return if (bytes >= THROUGHPUT_MIN_BYTES && span >= THROUGHPUT_MIN_SPAN_MS) {
                bytes * 1000L / span
            } else {
                0L
            }
        }
    }
    private val clipWords = listOf("预告", "花絮", "片花", "解说", "片段")
    private val fullFilmLabel = Regex("(播放|正片|全片|完整版|原画|蓝光|超清|高清|标清|(HD|BD|4K|2K|\\d{3,4}P)(中字|国语|粤语|版)?)", RegexOption.IGNORE_CASE)
    private val numberedPart = Regex("^(?:第\\s*\\d+|\\d+\\s*(?:集|话|部|期|篇)|[上中下](?:集|部|篇)?$|(?:part|ep|s\\d+e)\\s*\\.?\\s*\\d+|\\d+$)", RegexOption.IGNORE_CASE)

    fun read(player: Player): PlaybackQuality? {
        return readForMenu(player)?.takeIf { it.durationMs > 0 }
    }

    fun playingQuality(player: Player): PlaybackQuality? {
        // 只返回实际选中的画面尺寸；不能拿未选中的高档轨道冒充正在播放的画质。
        return currentVideoQuality(player)
    }

    /** 当前实际画面：优先 VideoSize，其次 ExoPlayer 当前解码 videoFormat；最后只用无歧义的选中轨道。 */
    fun currentVideoQuality(player: Player, includeRenderedSize: Boolean = true): PlaybackQuality? {
        val rendered = player.videoSize
        if (includeRenderedSize && rendered.width > 0 && rendered.height > 0) {
            return PlaybackQuality(rendered.width, rendered.height, durationMs(player))
        }
        val decoded = (player as? ExoPlayer)?.videoFormat
        if (decoded != null && decoded.width > 0 && decoded.height > 0) {
            return PlaybackQuality(decoded.width, decoded.height, durationMs(player))
        }
        val selected = selectedVideoFormat(player) ?: return null
        if (selected.width <= 0 || selected.height <= 0) return null
        return PlaybackQuality(selected.width, selected.height, durationMs(player))
    }

    fun hasVideoTrack(player: Player): Boolean = player.currentTracks.groups.any { group ->
        group.type == C.TRACK_TYPE_VIDEO && group.length > 0
    }

    fun isLoadingVideo(player: Player): Boolean =
        player.playbackState == Player.STATE_IDLE || player.playbackState == Player.STATE_BUFFERING

    private fun durationMs(player: Player): Long =
        player.duration.takeIf { it > 0 && player.isCurrentMediaItemSeekable &&
            !player.isCurrentMediaItemLive && !player.isCurrentMediaItemDynamic } ?: 0L

    /**
     * 多个轨道同时被标记为选中时（HLS 适配集合）无法确定当前解码档，直接返回 null；
     * 只有恰好一个明确选中的轨道才可用，绝不读取未选中的兄弟轨道。
     */
    private fun selectedVideoFormat(player: Player): Format? {
        var found: Format? = null
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (index in 0 until group.length) {
                if (!group.isTrackSelected(index)) continue
                val format = group.getTrackFormat(index)
                if (format.width <= 0 || format.height <= 0) continue
                if (found != null && (found.width != format.width || found.height != format.height)) return null
                found = format
            }
        }
        return found
    }

    fun readForMenu(player: Player): PlaybackQuality? {
        val duration = player.duration.takeIf { it > 0 && player.isCurrentMediaItemSeekable &&
            !player.isCurrentMediaItemLive && !player.isCurrentMediaItemDynamic } ?: 0L
        val video = player.videoSize
        var best = PlaybackQuality(video.width, video.height, duration).takeIf { video.width > 0 && video.height > 0 }
        var reported: PlaybackQuality? = null
        for (group in player.currentTracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO) continue
            for (index in 0 until group.length) {
                val format = group.getTrackFormat(index)
                if (format.width <= 0 || format.height <= 0) continue
                if (group.isTrackSupported(index)) {
                    val quality = PlaybackQuality(format.width, format.height, duration)
                    if (best == null || quality.pixels > best.pixels) best = quality
                } else {
                    val quality = PlaybackQuality(format.width, format.height, 0L)
                    if (reported == null || quality.pixels > reported.pixels) reported = quality
                }
            }
        }
        return best ?: reported
    }

    fun candidates(from: PlaybackTarget, details: List<MovieDetail>): List<PlaybackTarget> =
        targets(from, details, strict = true).filter { it.episode.url != from.episode.url }.distinctBy { it.episode.url }

    private fun targets(from: PlaybackTarget, details: List<MovieDetail>, strict: Boolean): List<PlaybackTarget> =
        details.flatMap { detail -> detail.lines.indices.mapNotNull { targetForLine(from, detail, it, strict) } }

    fun targetForLine(from: PlaybackTarget, detail: MovieDetail, lineIndex: Int, strict: Boolean = true): PlaybackTarget? {
        val active = from.episode
        if (clipWords.any(active.name::contains)) return null
        val fromLine = from.detail.lines[from.lineIndex]
        val line = detail.lines[lineIndex]
        val matched = line.episodes.withIndex().filter {
            PlaybackFallback.episodeIndex(listOf(it.value), active.name, -1) == 0
        }
        val episodeIndex = when {
            matched.size == 1 -> matched.single().index
            fromLine.episodes.size == 1 && line.episodes.size == 1 &&
                (CmsApi.matchesCategory(from.detail.movie, "电影") || CmsApi.matchesCategory(detail.movie, "电影")) &&
                isUnnumberedFilm(active) && isUnnumberedFilm(line.episodes.single()) -> 0
            !strict -> PlaybackFallback.episodeIndex(line.episodes, active.name, from.episodeIndex) ?: return null
            else -> return null
        }
        val episode = line.episodes[episodeIndex]
        if (clipWords.any(episode.name::contains) || !CmsApi.isPlayableUrl(episode.url)) return null
        return PlaybackTarget(detail, lineIndex, episodeIndex)
    }

    private fun isUnnumberedFilm(episode: Episode): Boolean =
        fullFilmLabel.matches(episode.name.trim()) || !numberedPart.containsMatchIn(episode.name.trim())

    suspend fun menuListedQuality(episode: Episode): PlaybackQuality? {
        var listed: PlaybackQuality? = null
        val result = withTimeoutOrNull(2_450) { playlistResolution(episode) { listed = it } }
        return result ?: listed
    }

    private suspend fun playlistResolution(episode: Episode, onListed: (PlaybackQuality) -> Unit): PlaybackQuality? {
        if (!episode.isHls()) return null
        val address = episode.url.toHttpUrlOrNull() ?: return null
        return try {
            val startAt = SystemClock.elapsedRealtime()
            val (resolved, text) = CmsApi.fetchPlaylist(address, maxBytes = 131_072) ?: return null
            val latencyMs = (SystemClock.elapsedRealtime() - startAt).coerceAtLeast(1L)
            val manifest = HlsPlaylistParser().parse(Uri.parse(resolved.toString()), text.byteInputStream())
                as? HlsMultivariantPlaylist ?: return null
            val variants = manifest.variants.filter {
                it.format.width > 0 && it.format.height > 0 && (it.format.roleFlags and C.ROLE_FLAG_TRICK_PLAY) == 0
            }.sortedByDescending { it.format.width.toLong() * it.format.height }
            val listed = variants.firstOrNull()?.format ?: return null
            val dimensions = PlaybackQuality(listed.width, listed.height, 0L, latencyMs = latencyMs)
            onListed(dimensions)
            val supported = withContext(Dispatchers.Default) { variants.firstOrNull { supportsFormat(it.format) } }
                ?: return dimensions
            val childUrl = supported.url.toString().toHttpUrlOrNull() ?: return dimensions
            val (childAddress, childText) = CmsApi.fetchPlaylist(childUrl, maxBytes = 262_144) ?: return dimensions
            val timeline = HlsPlaylistParser(manifest, null).parse(
                Uri.parse(childAddress.toString()), childText.byteInputStream()
            ) as? HlsMediaPlaylist ?: return dimensions
            if (!timeline.hasEndTag || timeline.durationUs <= 0 || timeline.segments.isEmpty() ||
                timeline.protectionSchemes != null) return dimensions
            PlaybackQuality(supported.format.width, supported.format.height, timeline.durationUs / 1_000, latencyMs = latencyMs)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun supportsFormat(format: Format): Boolean {
        val mime = MimeTypes.getVideoMediaMimeType(format.codecs) ?: return false
        return runCatching {
            val sample = format.buildUpon().setSampleMimeType(mime).build()
            MediaCodecUtil.getDecoderInfos(mime, false, false).any { it.isFormatSupported(sample) }
        }.getOrDefault(false)
    }

    suspend fun scan(
        context: Context,
        from: PlaybackTarget,
        sources: List<Movie>,
        knownUrls: Set<String>,
        onTargets: (List<PlaybackTarget>) -> Unit,
        onQuality: (String, PlaybackQuality) -> Unit,
        shouldPause: () -> Boolean = { false },
        onFailed: (String) -> Unit = {}
    ): Boolean {
        val gate = Semaphore(4)
        val details = coroutineScope {
            sources.map { source ->
                async(Dispatchers.IO) {
                    gate.withPermit {
                        withTimeoutOrNull(6_500) {
                            try {
                                CmsApi.detail(source)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                null
                            }
                        }
                    }
                }
            }.awaitAll().filterNotNull()
        }
        val targets = targets(from, details + from.detail, strict = false)
        onTargets(targets)
        val alternatives = targets.asSequence().map { it.episode }.distinctBy { it.url }
            .filter { it.url !in knownUrls && it.url != from.episode.url }.toList()
        if (alternatives.isEmpty()) return true
        val manifests = coroutineScope {
            alternatives.filter { it.isHls() }.map { episode ->
                async {
                    gate.withPermit {
                        val quality = playlistResolution(episode) { onQuality(episode.url, it) } ?: return@withPermit null
                        if (quality.durationMs > 0) onQuality(episode.url, quality)
                        episode.url to quality
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        val remaining = alternatives.filter { (manifests[it.url]?.durationMs ?: 0L) <= 0L }
            .sortedWith(
                compareBy<Episode> { manifests[it.url]?.fluencyTier?.rank ?: 1 }
                    .thenByDescending { manifests[it.url]?.pixels ?: 0L }
                    .thenBy { manifests[it.url]?.latencyMs?.takeIf { l -> l > 0L } ?: Long.MAX_VALUE }
            )
        if (remaining.isEmpty()) return true

        var deferredByWeakNet = false
        withProbe(context) { probe ->
            val budget = AtomicLong(SCAN_BYTES)
            withTimeoutOrNull(38_000) {
                for (episode in remaining) {
                    if (budget.get() <= 0L) break
                    // 主播放器正在缓冲或余量不足时主动让出带宽；超时仍未恢复则直接跳过本轮探测。
                    var waited = 0
                    while (shouldPause() && waited < 15) {
                        delay(400)
                        waited++
                    }
                    if (shouldPause()) {
                        deferredByWeakNet = true
                        break
                    }
                    val quality = inspect(probe, episode, budget, episode.url in manifests)
                    if (quality != null) {
                        val manifestLatency = manifests[episode.url]?.latencyMs ?: 0L
                        val merged = if (quality.latencyMs > 0L) quality else quality.copy(latencyMs = manifestLatency)
                        withContext(Dispatchers.Main.immediate) { onQuality(episode.url, merged) }
                    } else if (episode.url !in manifests) {
                        withContext(Dispatchers.Main.immediate) { onFailed(episode.url) }
                    }
                }
            }
        }
        return !deferredByWeakNet
    }

    suspend fun inspectDownload(context: Context, request: DownloadRequest): PlaybackQuality? =
        withProbe(context) { probe ->
            inspect(probe, Episode(url = request.uri.toString(), mimeType = request.mimeType),
                AtomicLong(PROBE_BYTES), hasManifestSize = false, media = request.toMediaItem())
        }

    private suspend fun <T> withProbe(context: Context, block: suspend (ExoPlayer) -> T): T {
        val thread = HandlerThread("SourceQuality", Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        try {
            return withContext(Handler(thread.looper).asCoroutineDispatcher()) {
                val probe = ExoPlayer.Builder(context)
                    .setLooper(thread.looper)
                    .setBandwidthMeter(DefaultBandwidthMeter.Builder(context).build())
                    .build()
                try {
                    // 保留轨道能力检查，关闭音视频输出，避免与当前视频争用解码器。
                    probe.trackSelectionParameters = probe.trackSelectionParameters.buildUpon()
                        .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                        .setTrackTypeDisabled(C.TRACK_TYPE_METADATA, true)
                        .build()
                    block(probe)
                } finally {
                    probe.release()
                }
            }
        } finally {
            thread.quitSafely()
        }
    }

    private suspend fun inspect(
        probe: ExoPlayer, episode: Episode, budget: AtomicLong, hasManifestSize: Boolean,
        media: MediaItem = episode.mediaItem()
    ): PlaybackQuality? =
        withTimeoutOrNull(PROBE_TIMEOUT_MS) {
            val metrics = ProbeMetrics()
            val inspectStartAt = SystemClock.elapsedRealtime()
            val result = CompletableDeferred<PlaybackQuality?>()
            val listener = object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (player.playbackState == Player.STATE_READY) {
                        val base = readForMenu(player)
                        val enriched = base?.copy(
                            latencyMs = metrics.latencyMs(inspectStartAt, SystemClock.elapsedRealtime()),
                            throughputBps = metrics.throughputBps()
                        )
                        result.complete(enriched)
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    result.complete(null)
                }
            }
            probe.addListener(listener)
            try {
                val data = boundedDataSource(budget, metrics)
                val factory = if (episode.isHls()) {
                    // 清单无尺寸时读取首个媒体分片的轨道格式。
                    HlsMediaSource.Factory(data).setAllowChunklessPreparation(hasManifestSize)
                } else DefaultMediaSourceFactory(data)
                val source = factory.setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(0))
                    .createMediaSource(media)
                probe.setMediaSource(source)
                probe.prepare()
                result.await()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            } finally {
                probe.removeListener(listener)
                probe.stop()
                probe.clearMediaItems()
            }
        }

    private fun boundedDataSource(budget: AtomicLong, metrics: ProbeMetrics): DataSource.Factory {
        val upstream = DefaultHttpDataSource.Factory()
            .setUserAgent(CmsApi.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(2_500)
            .setReadTimeoutMs(2_500)
        val remaining = AtomicLong(PROBE_BYTES)
        val deadline = SystemClock.elapsedRealtime() + PROBE_TIMEOUT_MS
        return DataSource.Factory {
            val http = upstream.createDataSource()
            object : DataSource by http {
                override fun open(dataSpec: DataSpec): Long {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= deadline) throw IOException("Probe timed out")
                    metrics.recordOpen(now)
                    return http.open(dataSpec)
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val now = SystemClock.elapsedRealtime()
                    val available = minOf(remaining.get(), budget.get())
                    if (available <= 0 || now >= deadline) throw IOException("Probe limit reached")
                    val count = http.read(buffer, offset, minOf(length.toLong(), available).toInt())
                    if (count > 0) {
                        metrics.recordRead(SystemClock.elapsedRealtime(), count)
                        remaining.addAndGet(-count.toLong())
                        budget.addAndGet(-count.toLong())
                    }
                    return count
                }
            }
        }
    }
}
