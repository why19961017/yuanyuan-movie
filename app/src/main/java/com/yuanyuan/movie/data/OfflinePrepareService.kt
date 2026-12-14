package com.yuanyuan.movie.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.yuanyuan.movie.R
import com.yuanyuan.movie.ui.MainActivity

/**
 * 准备阶段的前台服务：用户在详情页确认缓存后立刻建立，避免准备/画质比较期间
 * 进程被回收；批次结束后自行停止。真正下载仍由 Media3 的 OfflineDownloadService 负责。
 */
class OfflinePrepareService : Service() {
    companion object {
        private const val CHANNEL = "offline_prepare"
        private const val NOTIFICATION_ID = 35
        private var running: OfflinePrepareService? = null

        fun start(context: Context): Boolean = try {
            ContextCompat.startForegroundService(context, Intent(context, OfflinePrepareService::class.java))
            true
        } catch (_: Exception) {
            false
        }

        fun stop() {
            running?.stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = this
        channel()
        startForegroundCompat()
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        if (!OfflinePreparations.hasActive(this)) stopSelf()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (running === this) running = null
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.offline_cache))
            .setContentText(getString(R.string.offline_preparing))
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(
                PendingIntent.getActivity(this, NOTIFICATION_ID, MainActivity.downloadsIntent(this),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            )
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun channel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.offline_cache), NotificationManager.IMPORTANCE_LOW)
            )
        }
    }
}
