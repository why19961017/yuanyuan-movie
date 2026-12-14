package com.yuanyuan.movie.ui

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import com.yuanyuan.movie.data.Db
import com.yuanyuan.movie.data.OfflineDownloads
import com.yuanyuan.movie.data.OpenFilms

/**
 * 播放进度记忆控制器：统一处理观看历史与离线缓存的续播点读取、
 * 按影片/剧集/线路/进度去重后的防抖保存。
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class PlayerProgressMemory(
    context: Context,
    private val state: PlayerState
) {
    private val appContext = context.applicationContext

    fun resolveStartPosition(index: Int, resume: Boolean, positionMs: Long?): Long {
        if (positionMs != null) return positionMs
        if (!resume) return 0L
        val offline = state.offlineRequest
        if (offline != null) return OfflineDownloads.position(appContext, offline.id)
        if (OpenFilms.owns(state.detail.movie)) return 0L
        val line = state.detail.lines.getOrNull(state.lineIndex) ?: return 0L
        return Db.historyOf(state.detail.movie)
            ?.takeIf { !it.finished && it.episodeIn(line) == index }
            ?.position ?: 0L
    }

    fun savePosition(player: ExoPlayer?) {
        val activePlayer = player ?: return
        val duration = activePlayer.duration
        if (duration <= 0L || state.recovering || state.playbackFailed) return
        val pos = activePlayer.currentPosition.coerceAtLeast(0L)
        val offline = state.offlineRequest
        if (offline != null) {
            val snapshot = PlayerState.SavedPositionSnapshot(
                targetKey = "offline:${offline.id}",
                episodeIndex = state.episodeIndex,
                episodeName = "",
                lineName = "",
                positionMs = pos,
                durationMs = duration
            )
            if (snapshot == state.lastSavedSnapshot) return
            state.lastSavedSnapshot = snapshot
            OfflineDownloads.savePosition(appContext, offline.id, pos)
        } else {
            if (OpenFilms.owns(state.detail.movie)) return
            val line = state.detail.lines.getOrNull(state.lineIndex) ?: return
            val episodeName = line.episodes.getOrNull(state.episodeIndex)?.name.orEmpty()
            val targetKey = "${state.detail.movie.sourceKey}|${state.detail.movie.vodId}|${state.detail.movie.uid}"
            val snapshot = PlayerState.SavedPositionSnapshot(
                targetKey = targetKey,
                episodeIndex = state.episodeIndex,
                episodeName = episodeName,
                lineName = line.name,
                positionMs = pos,
                durationMs = duration
            )
            if (snapshot == state.lastSavedSnapshot) return
            state.lastSavedSnapshot = snapshot
            Db.saveHistoryAsync(state.detail.movie, state.episodeIndex, pos, duration, episodeName, line.name)
        }
    }
}
