package com.yuanyuan.movie.data

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.yuanyuan.movie.R

/** 手机熄屏或退出播放页时，允许电视继续从手机读取当前影片。 */
internal class CastRelayService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val wake by lazy {
        getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "${packageName}:cast")
            .apply { setReferenceCounted(false) }
    }
    private var sessionId = ""
    private val check = object : Runnable {
        override fun run() {
            val idle = CastManager.hostIdleForMs(sessionId)
            if (idle == null || idle > 20 * 60_000L) {
                CastManager.stopFromHost(sessionId)
                stopSelf()
                return
            }
            if (idle < 120_000L) wake.acquire(120_000L) else releaseWake()
            handler.postDelayed(this, 30_000L)
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getStringExtra(EXTRA_ID).orEmpty()
        if (intent?.action == ACTION_STOP) {
            CastManager.stopFromHost(id)
            if (sessionId.isEmpty()) stopSelf(startId)
            return START_NOT_STICKY
        }
        sessionId = id
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.cast_title), NotificationManager.IMPORTANCE_LOW)
            )
        }
        val stop = PendingIntent.getService(this, id.hashCode(), Intent(this, CastRelayService::class.java).apply {
            action = ACTION_STOP
            putExtra(EXTRA_ID, sessionId)
        }, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        startForeground(172, NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_cast).setContentTitle(getString(R.string.cast_title))
            .setContentText(getString(R.string.cast_relay_running)).setOngoing(true)
            .addAction(0, getString(R.string.cast_stop), stop).build())
        handler.removeCallbacks(check)
        check.run()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(check)
        releaseWake()
        CastManager.stopFromHost(sessionId)
        super.onDestroy()
    }

    private fun releaseWake() { if (wake.isHeld) wake.release() }

    companion object {
        private const val CHANNEL = "cast_playback"
        private const val EXTRA_ID = "session"
        private const val ACTION_STOP = "com.yuanyuan.movie.cast.STOP"

        fun start(context: Context, id: String): Boolean = runCatching {
            ContextCompat.startForegroundService(context,
                Intent(context, CastRelayService::class.java).putExtra(EXTRA_ID, id))
            true
        }.getOrDefault(false)

        fun stop(context: Context) { context.stopService(Intent(context, CastRelayService::class.java)) }
    }
}
