package com.yuanyuan.movie.ui

import android.os.Bundle
import android.os.SystemClock
import android.view.View
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.data.CmsApi
import com.yuanyuan.movie.data.Prefs
import com.yuanyuan.movie.data.Source
import com.yuanyuan.movie.data.SportsCatalog
import com.yuanyuan.movie.databinding.ActivitySourceBinding
import com.yuanyuan.movie.databinding.DialogSourceBinding
import com.yuanyuan.movie.ui.SourceAdapter.ProbeState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class SourceActivity : AppCompatActivity() {

    private lateinit var binding: ActivitySourceBinding

    // 地址/类型决定检测对象，修订号还要区分同一 key 连续 A → B → A 的两次 A。
    private data class Target(val key: String, val api: String, val sports: Boolean)
    private val Source.target get() = Target(key, api, sports)
    private data class Pending(val revision: Long, val job: Job)
    private val probeStates = HashMap<Target, ProbeState>()
    private val pending = HashMap<String, Pending>()
    private val slots = Semaphore(4)
    private var revision = 0L
    private var completed = 0
    private var adapter: SourceAdapter? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        AppTheme.applyTo(this)
        super.onCreate(savedInstanceState)
        installPageReturn()
        enableEdgeToEdge(
            statusBarStyle = appBarStyle(),
            navigationBarStyle = appBarStyle()
        )
        binding = ActivitySourceBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val headerBaseTop = binding.header.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(binding.header) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val tvSafe = televisionInsets()
            binding.root.setPadding(bars.left + tvSafe.left, tvSafe.top, bars.right + tvSafe.right, tvSafe.bottom)
            v.setPadding(v.paddingLeft, headerBaseTop + bars.top, v.paddingRight, v.paddingBottom)
            insets
        }

        binding.btnTestSources.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener { if (pending.isEmpty()) checkSources(Prefs.sources()) }
        }
        binding.btnRetryFailed.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener {
                if (pending.isEmpty()) checkSources(Prefs.sources().filter { probeStates[it.target] is ProbeState.Failed })
            }
        }
        binding.btnSortBySpeed.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener { sortSourcesBySpeed() }
        }
        binding.btnDisableBroken.apply {
            applePress(pressedScale = 0.93f)
            tvFocus()
            setOnClickListener { disableBrokenSources() }
        }

        binding.btnOpenFilms.apply {
            setOnClickListener { showOpenFilms() }
            applePress(pressedScale = 0.98f)
        }

        val listBaseBottom = binding.list.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(binding.list) { v, insets ->
            val bottom = insets.getInsets(WindowInsetsCompat.Type.systemBars()).bottom
            v.setPadding(v.paddingLeft, v.paddingTop, v.paddingRight, listBaseBottom + bottom)
            insets
        }
        binding.list.layoutManager = LinearLayoutManager(this)
        binding.btnBack.apply {
            applePress(pressedScale = 0.90f)
            setOnClickListener { finish() }
        }
        binding.btnAdd.apply {
            applePress(pressedScale = 0.90f)
            setOnClickListener { showEditor(null) }
        }
        restoreSavedLatencies()
        reload()
    }

    private fun restoreSavedLatencies() {
        for (source in Prefs.sources()) {
            // 体育内置目录和媒体直链可能根本不发请求，不能拿旧的识别耗时当网络延迟。
            if (source.sports) continue
            val ms = Prefs.sourceLatencyMs(source.key) ?: continue
            probeStates[source.target] = ProbeState.Response(ms, historical = true)
        }
    }

    override fun finish() {
        if (isFinishing || isDestroyed) return
        super.finish()
        configureBackTransition(afterFinish = true)
    }

    private fun reload() {
        val sorted = Prefs.sources().sortedByDescending { it.enabled }
        val states = sorted.mapNotNull { source ->
            probeStates[source.target]?.let { source.key to it }
        }.toMap()
        updateProbeSummary(sorted, states)
        val current = adapter
        if (current == null) {
            adapter = SourceAdapter(
                sorted,
                probeStates = states,
                onToggle = { source, checked ->
                    if (hasTarget(source)) Prefs.toggleSource(source.key, checked)
                    reload()
                },
                onDelete = { source -> confirmDelete(source) },
                onClick = { source -> showEditor(source) }
            )
            binding.list.adapter = adapter
        } else {
            current.submit(sorted, states)
        }
    }

    private fun hasTarget(source: Source) = Prefs.sources().any { it.target == source.target }

    private fun forgetProbe(source: Source) {
        pending.remove(source.key)?.job?.cancel()
        probeStates.remove(source.target)
        saveLatency(source.key, null)
    }

    private fun saveLatency(key: String, ms: Long?) {
        // Prefs 采用增量合并；省略失败项会在下一次打开时恢复旧的成功结果。
        if (Prefs.sourceLatencyMs(key) != ms) Prefs.saveSourceLatencies(mapOf(key to (ms ?: 0L)))
    }

    private fun checkSources(sources: List<Source>, notifySaved: Boolean = false) {
        if (sources.isEmpty()) {
            toast("暂无待检测的片源")
            return
        }
        if (pending.isEmpty()) completed = 0
        // 先登记完整队列再启动，单项保存、复测、批量检测共享同一组名额。
        val jobs = sources.map { source ->
            pending.remove(source.key)?.job?.cancel()
            val ticket = ++revision
            probeStates[source.target] = ProbeState.Queued
            val job = lifecycleScope.launch(start = CoroutineStart.LAZY) {
                val result = slots.withPermit {
                    if (pending[source.key]?.revision != ticket || !hasTarget(source)) return@withPermit null
                    probeStates[source.target] = ProbeState.Testing
                    reload()
                    probe(source)
                }
                if (pending[source.key]?.revision != ticket) return@launch
                pending.remove(source.key)
                completed++
                if (result != null && hasTarget(source)) {
                    probeStates[source.target] = result
                    saveLatency(source.key, (result as? ProbeState.Response)?.latencyMs)
                    if (notifySaved) toast(source.name + " · " + result.label)
                } else {
                    probeStates.remove(source.target)
                }
                reload()
            }
            pending[source.key] = Pending(ticket, job)
            job
        }
        reload()
        jobs.forEach { it.start() }
    }

    private suspend fun probe(source: Source): ProbeState = try {
        withTimeoutOrNull(7_000L) {
            withContext(Dispatchers.IO) {
                if (source.sports) {
                    val count = SportsCatalog.entries(source, refresh = true).size
                    if (count > 0) ProbeState.Recognized(count) else ProbeState.Failed("未识别到条目")
                } else {
                    val start = SystemClock.elapsedRealtime()
                    val (ok, message) = CmsApi.testSource(source)
                    if (ok) ProbeState.Response((SystemClock.elapsedRealtime() - start).coerceAtLeast(1L))
                    else ProbeState.Failed(message.substringBefore('，'))
                }
            }
        } ?: ProbeState.Failed("请求超时")
    } catch (e: CancellationException) {
        throw e
    } catch (_: ClassCastException) {
        ProbeState.Failed("列表格式不符")
    } catch (_: Exception) {
        ProbeState.Failed("检测异常")
    }

    private fun updateProbeSummary(sources: List<Source>, states: Map<String, ProbeState>) {
        val finished = pending.isEmpty()
        val responses = states.values.filterIsInstance<ProbeState.Response>()
        val historical = responses.count { it.historical }
        val recognized = states.values.count { it is ProbeState.Recognized }
        val failed = sources.filter { states[it.key] is ProbeState.Failed }
        val enabledFailed = failed.count { it.enabled }

        binding.tvSourceHint.text = "已启用 ${sources.count { it.enabled }}/${sources.size}。只检测 Apple CMS 接口或片单，不代表影片能播放。"
        binding.btnTestSources.text = if (finished) "一键检测" else "检测中…"
        binding.btnTestSources.isEnabled = finished
        binding.sourceCheckBar.isVisible = states.isNotEmpty()
        binding.tvSourceCheckSummary.text = if (!finished) {
            "已检测 $completed/${completed + pending.size} · 最多 4 路并发"
        } else {
            buildList {
                if (responses.size > historical) add("接口响应 ${responses.size - historical}")
                if (recognized > 0) add("识别片单 $recognized")
                if (historical > 0) add("上次响应 $historical")
                if (failed.isNotEmpty()) add("未通过 ${failed.size}")
            }.joinToString(" · ")
        }
        binding.btnSortBySpeed.isVisible = finished && responses.size >= 2
        binding.btnRetryFailed.isVisible = finished && failed.isNotEmpty()
        binding.btnRetryFailed.text = "复测 ${failed.size} 项"
        binding.btnRetryFailed.contentDescription = "只复测未通过的 ${failed.size} 个片源"
        binding.btnDisableBroken.isVisible = finished && enabledFailed > 0
        binding.btnDisableBroken.text = "停用 $enabledFailed 项"
        binding.sourceCheckActions.isVisible = binding.btnSortBySpeed.isVisible || binding.btnRetryFailed.isVisible
    }

    private fun sortSourcesBySpeed() {
        val current = Prefs.sources()
        if (current.size < 2 || pending.isNotEmpty()) return
        val ordered = current.sortedWith(
            compareBy<Source> { !it.enabled }
                .thenBy { it.sports }
                .thenBy { source ->
                    when (probeStates[source.target]) {
                        is ProbeState.Response -> 0
                        is ProbeState.Failed -> 2
                        else -> 1
                    }
                }
                .thenBy { source ->
                    (probeStates[source.target] as? ProbeState.Response)?.latencyMs
                        ?: Long.MAX_VALUE
                }
        )
        Prefs.saveSources(ordered)
        reload()
        binding.list.scrollToPosition(0)
        toast("已按响应延迟从快到慢排序")
    }

    private fun disableBrokenSources() {
        if (pending.isNotEmpty()) return
        val targets = Prefs.sources().filter { it.enabled && probeStates[it.target] is ProbeState.Failed }
        if (targets.isEmpty()) return
        val snapshot = revision
        val names = targets.joinToString("、", limit = 3, truncated = "…") { it.name }
        MaterialAlertDialogBuilder(this)
            .setTitle("停用 ${targets.size} 个片源？")
            .setMessage("$names\n\n检测未通过也可能是网络波动。停用不会删除片源，稍后可重新打开开关。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认停用") { _, _ ->
                val live = Prefs.sources()
                if (revision != snapshot || !live.containsAll(targets)) {
                    toast("片源已变化，请重新确认")
                } else {
                    Prefs.saveSources(live.map { if (it in targets) it.copy(enabled = false) else it })
                    toast("已停用 ${targets.size} 个片源")
                }
                reload()
            }
            .create().also { it.applyGlassWindow(this); it.show() }
    }

    private fun normalizedAddress(api: String): String {
        val url = api.toHttpUrlOrNull() ?: return api
        val path = url.encodedPath.trimEnd('/').ifEmpty { "/" }
        return url.newBuilder().encodedPath(path).fragment(null).build().toString()
    }

    private fun showEditor(existing: Source?) {
        if (existing != null && SportsCatalog.isBuiltIn(existing)) {
            MaterialAlertDialogBuilder(this)
                .setTitle(existing.name)
                .setMessage(SportsCatalog.credits(existing))
                .setPositiveButton("关闭", null)
                .create().also { it.applyGlassWindow(this); it.show() }
            return
        }
        val dialogBinding = DialogSourceBinding.inflate(layoutInflater)
        dialogBinding.tvSourceTitle.text = if (existing == null) "添加片源" else "编辑片源"
        val inputName = dialogBinding.inputName
        val inputApi = dialogBinding.inputApi
        val sports = dialogBinding.checkSportsSource
        val tip = dialogBinding.tvTip
        inputName.setText(existing?.name.orEmpty())
        inputApi.setText(existing?.api.orEmpty())
        sports.isChecked = existing?.sports == true

        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setNegativeButton("取消", null)
            .setPositiveButton(if (existing == null) "添加" else "保存", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = inputName.text.toString().trim()
                val address = inputApi.text.toString().trim()
                // 只改名称时保留原始地址和分类，尤其是已有的尾斜杠或带参数地址。
                val sameAddress = address == existing?.api
                val isSports = sports.isChecked || (!sameAddress && SportsCatalog.looksLikeMedia(address))
                val api = if (isSports || sameAddress || '?' in address) address else address.trimEnd('/')
                if (name.isBlank()) {
                    tip.text = "请填写片源名称"
                    tip.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                if (api.toHttpUrlOrNull() == null) {
                    tip.text = "请输入有效的 HTTP 或 HTTPS 地址"
                    tip.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val live = Prefs.sources()
                val original = live.firstOrNull { it.key == existing?.key }
                if (existing != null && original != existing) {
                    tip.text = "片源已变化，请重新打开后编辑"
                    tip.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val normalized = normalizedAddress(api)
                val duplicate = live.firstOrNull { it.key != existing?.key && normalizedAddress(it.api) == normalized }
                if (duplicate != null && api != existing?.api) {
                    tip.text = "此地址已在「${duplicate.name}」中，请直接编辑原片源"
                    tip.visibility = View.VISIBLE
                    return@setOnClickListener
                }
                val source = original?.copy(name = name, api = api, sports = isSports)
                    ?: Source("s_${System.currentTimeMillis()}", name, api, sports = isSports)
                if (original == null) {
                    if (live.any { it.key == source.key }) return@setOnClickListener
                    Prefs.addSource(source)
                } else {
                    forgetProbe(original)
                    Prefs.saveSources(live.map { if (it.key == original.key) source else it })
                }
                dialog.dismiss()
                toast("已保存，正在检测…")
                checkSources(listOf(source), notifySaved = true)
            }
        }
        dialog.applyGlassWindow(this)
        dialog.show()
    }

    private fun confirmDelete(source: Source) {
        MaterialAlertDialogBuilder(this)
            .setTitle("删除片源")
            .setMessage("确定删除「${source.name}」吗？删除后该源的影片将不再出现在搜索和首页。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                if (!hasTarget(source)) return@setPositiveButton
                forgetProbe(source)
                Prefs.removeSource(source.key)
                reload()
                if (Prefs.sources().isEmpty()) toast("已删除全部片源，记得再添加一个")
            }
            .create()
            .also {
                it.applyGlassWindow(this)
                it.show()
            }
    }
}
