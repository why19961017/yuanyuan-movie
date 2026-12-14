package com.yuanyuan.movie.data

import android.content.Context
import androidx.annotation.MainThread
import androidx.media3.common.util.UnstableApi
import com.yuanyuan.movie.ui.PlaybackQualityProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

@UnstableApi
internal object OfflinePreparations {
    enum class Phase { FINDING, COMPARING, QUEUED, FAILED, INTERRUPTED }

    class Preparation {
        var cancelled = false
        var queuedRequest: String? = null
    }

    data class Entry(
        val id: String, val label: OfflineDownloads.Label, val at: Long,
        val phase: Phase = Phase.FINDING, val checked: Int = 0, val total: Int = 0,
        val requestId: String? = null,
        val batchId: String? = null, val episodeIndex: Int = -1,
        @Transient val preparation: Preparation? = null
    ) {
        val terminal: Boolean get() = phase == Phase.FAILED || phase == Phase.INTERRUPTED
        val queuedRequest: String? get() = if (preparation == null) requestId else preparation.queuedRequest
        val status: String get() = when (phase) {
            Phase.FINDING -> "正在查找可下载片源…"
            Phase.COMPARING -> "正在比较下载画质 · $checked/$total"
            Phase.QUEUED -> "已选好画质 · 等待下载"
            Phase.FAILED -> "未能加入下载 · 请重新尝试"
            Phase.INTERRUPTED -> "准备已中断 · 请重新尝试"
        }
    }

    /** 为了进程退出后能恢复，准备任务本身的输入也持久化；完成后立即删除。 */
    data class Batch(
        val id: String, val detail: MovieDetail, val group: MovieGroup, val lineIndex: Int,
        val selected: List<Int>, val attempts: Int = 0, val at: Long = 0L
    )

    private const val MAX_AUTO_RETRY = 1
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var items: List<Entry>? = null
    private var batches: MutableMap<String, Batch>? = null
    private fun store(context: Context) = context.getSharedPreferences("offline_preparations", Context.MODE_PRIVATE)

    private fun read(context: Context): List<Entry> = items ?: (
        runCatching {
            Json.gson.fromJson(store(context).getString("entries", null), Array<Entry>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList()).map { entry ->
            val old = entry.copy(batchId = entry.batchId.orEmpty())
            if (old.terminal) old else old.copy(phase = Phase.INTERRUPTED)
        }
    ).also { items = it }

    private fun write(context: Context, entries: List<Entry>, save: Boolean = true) {
        items = entries
        if (save) {
            store(context).edit().putString("entries", Json.gson.toJson(entries)).apply()
        }
    }

    private fun readBatches(context: Context): MutableMap<String, Batch> = batches ?: run {
        val type = object : com.google.gson.reflect.TypeToken<Map<String, Batch>>() {}.type
        val parsed = runCatching {
            Json.gson.fromJson<Map<String, Batch>>(store(context).getString("batches", null), type)
        }.getOrNull().orEmpty().toMutableMap()
        batches = parsed
        parsed
    }

    private fun writeBatches(context: Context, map: Map<String, Batch>, entries: List<Entry>? = null) {
        batches = map.toMutableMap()
        val editor = store(context).edit().putString("batches", Json.gson.toJson(map))
        if (entries != null) {
            items = entries
            editor.putString("entries", Json.gson.toJson(entries))
        }
        // 恢复次数与任务输入通过同一个 Editor 原子更新内存并异步顺序落盘，避免阻塞主线程。
        editor.apply()
    }

    @MainThread
    fun visible(context: Context, registered: Set<String>): List<Entry> {
        val previous = read(context)
        val remaining = previous.filterNot { it.requestId != null && it.requestId in registered }
        if (remaining.size != previous.size) {
            write(context, remaining)
            pruneBatches(context, remaining)
        }
        return remaining
    }

    @MainThread
    fun remove(context: Context, selected: List<Entry>): Set<String> {
        if (selected.isEmpty()) return emptySet()
        selected.forEach { it.preparation?.cancelled = true }
        val remaining = read(context).filterNot { current ->
            selected.any { entry ->
                if (entry.preparation != null) current.preparation === entry.preparation
                else current.preparation == null && current.id == entry.id && current.at == entry.at
            }
        }
        write(context, remaining)
        pruneBatches(context, remaining)
        return selected.mapNotNull(Entry::queuedRequest).toSet()
    }

    @MainThread
    fun start(context: Context, detail: MovieDetail, group: MovieGroup, lineIndex: Int, selected: List<Int>) {
        if (detail.lines.getOrNull(lineIndex) == null) return
        val batch = Batch(UUID.randomUUID().toString(), detail, group, lineIndex,
            selected.distinct(), at = System.currentTimeMillis())
        launchBatch(context.applicationContext, batch, batch.selected)
    }

    /**
     * 进程退出后由 App 启动时调用。只恢复被中断且输入仍完整的批次，每个批次最多自动重试一次；
     * 已删除的批次不会出现在持久化里，已入队的集也不会重复准备。
     */
    @MainThread
    fun recover(context: Context) {
        val app = context.applicationContext
        if (hasActive(app)) OfflinePrepareService.start(app)
        val pending = read(app).filter { it.phase == Phase.INTERRUPTED }.mapNotNull(Entry::requestId).toSet()
        if (pending.isEmpty()) {
            resumeInterrupted(app, emptySet())
        } else {
            scope.launch {
                val registered = withContext(Dispatchers.IO) { OfflineDownloads.registeredRequests(app, pending) }
                    ?: emptySet()
                visible(app, registered)
                resumeInterrupted(app, pending - registered)
            }
        }
    }

    private fun resumeInterrupted(app: Context, unregistered: Set<String>) {
        val current = read(app)
        val referenced = current.mapTo(HashSet(), Entry::batchId)
        val saved = readBatches(app)
        val orphans = saved.keys.filter { it !in referenced }
        if (orphans.isNotEmpty()) {
            writeBatches(app, saved.filterKeys { it !in orphans })
        }
        val interrupted = current.filter {
            it.phase == Phase.INTERRUPTED && (it.requestId == null || it.requestId in unregistered) &&
                !it.batchId.isNullOrBlank() && it.episodeIndex >= 0
        }
        if (interrupted.isEmpty()) return
        val resumed = ArrayList<Pair<Batch, List<Int>>>()
        for ((batchId, entries) in interrupted.groupBy { it.batchId }) {
            val batch = saved[batchId] ?: continue
            if (batch.attempts >= MAX_AUTO_RETRY) continue
            val episodes = batch.detail.lines.getOrNull(batch.lineIndex)?.episodes ?: continue
            val indexes = entries.map { it.episodeIndex }.filter { it in episodes.indices }.distinct()
            if (indexes.isEmpty()) continue
            resumed.add(batch.copy(attempts = batch.attempts + 1) to indexes)
        }
        if (resumed.isEmpty()) return
        resumed.forEach { (batch, indexes) -> launchBatch(app, batch, indexes) }
    }

    @MainThread
    fun hasActive(context: Context): Boolean = read(context).any { entry ->
        (entry.phase == Phase.FINDING || entry.phase == Phase.COMPARING) && entry.preparation?.cancelled == false
    }

    private fun launchBatch(context: Context, batch: Batch, selected: List<Int>) {
        val line = batch.detail.lines.getOrNull(batch.lineIndex) ?: return
        val app = context.applicationContext
        val now = System.currentTimeMillis()
        val existing = read(app)
        val active = existing.filterNot(Entry::terminal).mapTo(HashSet(), Entry::id)
        val tasks = selected.distinct().mapNotNull { index ->
            val episode = line.episodes.getOrNull(index) ?: return@mapNotNull null
            val label = OfflineDownloads.episodeLabel(batch.detail.movie, line, episode)
            val id = OfflineLibrary.preparationKey(label)
            if (active.add(id)) index to Entry(id, label, now, batchId = batch.id,
                episodeIndex = index, preparation = Preparation()) else null
        }.toMap()
        if (tasks.isEmpty()) {
            removeBatch(app, batch.id)
            return
        }
        val foreground = OfflinePrepareService.start(app)
        if (!foreground && batch.attempts > 0) return
        val keys = tasks.values.mapTo(HashSet(), Entry::id)
        val entries = if (foreground) tasks.values.toList() else tasks.values.map { pending ->
            pending.copy(phase = Phase.INTERRUPTED, preparation = null)
        }
        writeBatches(app, readBatches(app) + (batch.id to batch), existing.filterNot { it.id in keys } + entries)
        if (!foreground) return
        scope.launch {
            fun update(index: Int, save: Boolean = true, transform: (Entry) -> Entry) {
                val preparation = tasks[index]?.preparation ?: return
                if (preparation.cancelled) return
                write(app, read(app).map { if (it.preparation === preparation) transform(it) else it }, save)
            }
            try {
                OfflineDownloads.prepareBatch(batch.detail, batch.group, batch.lineIndex, tasks.keys.toList(),
                    inspect = { PlaybackQualityProbe.inspectDownload(app, it) },
                    onProgress = { index, checked, total ->
                        update(index, save = false) { it.copy(phase = Phase.COMPARING, checked = checked, total = total) }
                    },
                    onPrepared = { index, requestId, added ->
                        if (added) tasks[index]?.preparation?.queuedRequest = requestId
                        update(index) { it.copy(phase = if (requestId == null) Phase.FAILED else Phase.QUEUED,
                            requestId = requestId) }
                    },
                    stillWanted = { tasks[it]?.preparation?.cancelled == false }
                ) { OfflineDownloads.queue(app, it) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                val started = tasks.values.mapNotNull(Entry::preparation).toSet()
                write(app, read(app).map {
                    if (it.preparation in started && (it.phase == Phase.FINDING || it.phase == Phase.COMPARING)) {
                        it.copy(phase = Phase.FAILED)
                    } else it
                })
            } finally {
                // Media3 入队是异步的，等下载索引确认后再由 visible() 丢弃最后一份恢复数据。
                if (read(app).none { it.batchId == batch.id && it.phase == Phase.QUEUED }) removeBatch(app, batch.id)
                if (!hasActive(app)) OfflinePrepareService.stop()
            }
        }
    }

    private fun removeBatch(context: Context, batchId: String) {
        val map = readBatches(context).toMutableMap()
        if (map.remove(batchId) == null) return
        writeBatches(context, map)
        if (!hasActive(context)) OfflinePrepareService.stop()
    }

    private fun pruneBatches(context: Context, entries: List<Entry>) {
        val ids = entries.filterNot { it.phase == Phase.FAILED }.mapTo(HashSet(), Entry::batchId)
        val map = readBatches(context).filterValues { it.id in ids }.toMutableMap()
        if (map.size != readBatches(context).size) {
            writeBatches(context, map)
            if (!hasActive(context)) OfflinePrepareService.stop()
        }
    }
}
