package com.yuanyuan.movie.ui

import android.content.DialogInterface
import android.content.Intent
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.yuanyuan.movie.R
import com.yuanyuan.movie.data.MovieDetail
import com.yuanyuan.movie.data.MovieGroup
import com.yuanyuan.movie.data.OfflinePreparations

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun AppCompatActivity.showOfflineDownloadPicker(
    detail: MovieDetail, group: MovieGroup, lineIndex: Int, episodeIndex: Int,
    onQueued: (Int) -> Unit = { startActivity(Intent(this, OfflineActivity::class.java)) }
) {
    val episodes = detail.lines.getOrNull(lineIndex)?.episodes.orEmpty()
    if (episodes.isEmpty()) {
        Toast.makeText(this, "当前线路还没有可选剧集", Toast.LENGTH_SHORT).show()
        return
    }
    val checked = BooleanArray(episodes.size)
    checked[episodeIndex.coerceIn(episodes.indices)] = true
    fun updateButtons(sheet: AlertDialog) {
        sheet.getButton(DialogInterface.BUTTON_POSITIVE).isEnabled = checked.any { it }
        sheet.getButton(DialogInterface.BUTTON_NEUTRAL).text = if (checked.all { it }) "取消全选" else "全选"
    }
    val dialog = MaterialAlertDialogBuilder(this)
        .setTitle(R.string.download_local)
        .setMultiChoiceItems(episodes.map { it.name.ifBlank { "正片" } }.toTypedArray(), checked) { sheet, index, value ->
            checked[index] = value
            updateButtons(sheet as AlertDialog)
        }
        .setNegativeButton("取消", null)
        .setNeutralButton("全选", null)
        .setPositiveButton("开始缓存") { _, _ ->
            val selected = checked.indices.filter { checked[it] }
            if (selected.isNotEmpty()) {
                OfflinePreparations.start(applicationContext, detail, group, lineIndex, selected)
                onQueued(selected.size)
            }
        }.create()
    dialog.applyGlassWindow(this)
    dialog.show()
    updateButtons(dialog)
    dialog.getButton(DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
        val select = !checked.all { it }
        checked.fill(select)
        for (index in episodes.indices) dialog.listView?.setItemChecked(index, select)
        updateButtons(dialog)
    }
}
