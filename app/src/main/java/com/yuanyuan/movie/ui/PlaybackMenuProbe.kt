package com.yuanyuan.movie.ui

import android.os.SystemClock
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.CmsMediaProbe.MenuEvidence
import com.yuanyuan.movie.data.Episode
import com.yuanyuan.movie.data.Movie
import com.yuanyuan.movie.data.MovieDetail
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal enum class MenuProbeStage {
    QUEUED, WAITING_PLAYER, CHECKING, RESPONDED, UNCONFIRMED, GONE, NO_EPISODE,
    NOT_STARTED, PLAYBACK_FIRST, TIMEOUT, HTTP_ERROR, NOT_MEDIA, NETWORK_ERROR;

    val pending: Boolean get() = this == QUEUED || this == CHECKING || this == WAITING_PLAYER
}

internal data class MenuProbeReport(
    val stage: MenuProbeStage,
    val elapsedMs: Long = 0,
    val quality: PlaybackQuality? = null,
    val httpCode: Int? = null
)

internal data class MenuProbeChoice(
    val label: String,
    val line: PlaybackTarget? = null,
    val source: Movie? = null
) {
    companion object { val all = MenuProbeChoice("全部候选线路") }
}

internal object PlaybackMenuProbe {
    const val PARALLELISM = 3
    private const val TOTAL_MS = 24_000L

    suspend fun scan(
        from: PlaybackTarget,
        sources: List<Movie>,
        shouldPause: () -> Boolean,
        onTargets: (List<PlaybackTarget>) -> Unit,
        onSource: (String, MenuProbeStage) -> Unit,
        onLine: (String, MenuProbeReport) -> Unit,
        load: suspend (Movie) -> MovieDetail? = { CmsApi.detail(it) },
        check: suspend (String) -> MenuEvidence = { CmsApi.probeMenuOutcome(it) },
        size: suspend (Episode) -> PlaybackQuality? = { PlaybackQualityProbe.menuListedQuality(it) },
        clock: () -> Long = SystemClock::elapsedRealtime,
        initialLines: List<PlaybackTarget>? = null,
        sourceFirst: Boolean = false,
        totalMs: Long = TOTAL_MS,
        requestMs: Long = 4_800L
    ) {
        val gate = Semaphore(PARALLELISM)
        val planned = HashSet<String>()
        val openLines = LinkedHashMap<String, MenuProbeStage>()
        val openSources = LinkedHashMap<String, MenuProbeStage>()
        fun reportLine(url: String, report: MenuProbeReport) {
            if (report.stage.pending) openLines[url] = report.stage else openLines.remove(url)
            onLine(url, report)
        }
        fun reportSource(uid: String, stage: MenuProbeStage) {
            if (stage.pending) openSources[uid] = stage else openSources.remove(uid)
            onSource(uid, stage)
        }
        suspend fun waitForPlayer(waiting: () -> Unit) {
            if (shouldPause()) {
                waiting()
                do { delay(250) } while (shouldPause())
            }
        }
        fun targets(detail: MovieDetail) = detail.lines.indices.mapNotNull {
            PlaybackQualityProbe.targetForLine(from, detail, it, strict = true)
        }
        fun queue(items: List<PlaybackTarget>): List<Episode> {
            if (items.isNotEmpty()) onTargets(items)
            return items.map { it.episode }.filter { it.url != from.episode.url && planned.add(it.url) }
                .onEach { reportLine(it.url, MenuProbeReport(MenuProbeStage.QUEUED)) }
        }

        var expired = false
        try {
            expired = withTimeoutOrNull(totalMs) {
                coroutineScope {
                    suspend fun testLine(ep: Episode) {
                        waitForPlayer { reportLine(ep.url, MenuProbeReport(MenuProbeStage.WAITING_PLAYER)) }
                        reportLine(ep.url, MenuProbeReport(MenuProbeStage.CHECKING))
                        val started = clock()
                        val evidence = withTimeoutOrNull(requestMs) {
                            try { check(ep.url) }
                            catch (e: CancellationException) { throw e }
                            catch (_: Exception) { MenuEvidence(MenuEvidence.Kind.UNKNOWN) }
                        }
                        val elapsed = (clock() - started).coerceAtLeast(1L)
                        val stage = when (evidence?.kind) {
                            null, MenuEvidence.Kind.TIMEOUT -> MenuProbeStage.TIMEOUT
                            MenuEvidence.Kind.NETWORK_ERROR -> MenuProbeStage.NETWORK_ERROR
                            MenuEvidence.Kind.NOT_MEDIA -> MenuProbeStage.NOT_MEDIA
                            MenuEvidence.Kind.HTTP_ERROR -> if (evidence.code == 404 || evidence.code == 410)
                                MenuProbeStage.GONE else MenuProbeStage.HTTP_ERROR
                            MenuEvidence.Kind.MEDIA -> MenuProbeStage.RESPONDED
                            MenuEvidence.Kind.UNKNOWN -> MenuProbeStage.UNCONFIRMED
                        }
                        val report = MenuProbeReport(stage, elapsed, httpCode = evidence?.code)
                        reportLine(ep.url, report)
                        if (stage != MenuProbeStage.RESPONDED || evidence?.hls != true) return
                        // Schedule optional manifest parsing behind pending samples under the same 3 slots.
                        launch {
                            gate.withPermit {
                                if (shouldPause()) return@withPermit
                                val quality = withTimeoutOrNull(2_800) {
                                    try { size(ep.copy(mimeType = androidx.media3.common.MimeTypes.APPLICATION_M3U8)) }
                                    catch (e: CancellationException) { throw e }
                                    catch (_: Exception) { null }
                                }
                                if (quality != null) reportLine(ep.url, report.copy(quality = quality))
                            }
                        }
                    }
                    fun launchLine(ep: Episode) {
                        launch { gate.withPermit { testLine(ep) } }
                    }
                    fun launchSource(movie: Movie) {
                        reportSource(movie.uid, MenuProbeStage.QUEUED)
                        launch {
                            gate.withPermit {
                                waitForPlayer { reportSource(movie.uid, MenuProbeStage.WAITING_PLAYER) }
                                reportSource(movie.uid, MenuProbeStage.CHECKING)
                                val result = withTimeoutOrNull(requestMs) {
                                    try { Result.success(load(movie)) }
                                    catch (e: CancellationException) { throw e }
                                    catch (e: Exception) { Result.failure(e) }
                                }
                                val detail = result?.getOrNull()
                                if (detail == null) {
                                    reportSource(movie.uid, if (result == null) MenuProbeStage.TIMEOUT else MenuProbeStage.UNCONFIRMED)
                                    return@withPermit
                                }
                                val matched = targets(detail)
                                if (matched.isEmpty()) {
                                    reportSource(movie.uid, MenuProbeStage.NO_EPISODE)
                                    return@withPermit
                                }
                                val batch = queue(matched)
                                reportSource(movie.uid, MenuProbeStage.RESPONDED) // details resolved, NOT a playback verdict
                                // Keep the slot for the first media sample. Previously every remaining detail
                                // request jumped the queue ahead of even a fast source's first playable URL.
                                batch.drop(1).forEach(::launchLine)
                                batch.firstOrNull()?.let { testLine(it) }
                            }
                        }
                    }
                    val distinct = sources.distinctBy { it.uid }
                    if (sourceFirst) distinct.firstOrNull()?.let(::launchSource)
                    queue(initialLines ?: targets(from.detail)).forEach(::launchLine)
                    distinct.drop(if (sourceFirst) 1 else 0).forEach(::launchSource)
                }
                true
            } == null
        } finally {
            fun terminal(stage: MenuProbeStage) = when {
                !expired -> MenuProbeStage.UNCONFIRMED
                stage == MenuProbeStage.CHECKING -> MenuProbeStage.TIMEOUT
                stage == MenuProbeStage.WAITING_PLAYER -> MenuProbeStage.PLAYBACK_FIRST
                else -> MenuProbeStage.NOT_STARTED
            }
            openLines.toMap().forEach { (url, stage) -> reportLine(url, MenuProbeReport(terminal(stage))) }
            openSources.toMap().forEach { (uid, stage) -> reportSource(uid, terminal(stage)) }
        }
    }
}
