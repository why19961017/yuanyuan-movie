package com.yuanyuan.movie.ui

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

/**
 * 全站共享的低功耗倾斜传感器中心：
 * - 仅在存在活跃订阅者时注册单个重力/加速度传感器，最后一个视图离开或退后台自动注销，息屏/静置零耗电。
 * - 内置自适应握持基准角与低通滤波：无论躺姿还是坐姿握持，轻转手腕都能输出居中平滑的 [-1, 1] 倾斜量。
 * - 内置静止死区：手机平放桌面时不触发回调，杜绝无效重绘。
 */
object TiltMotionHub : SensorEventListener {
    fun interface Listener {
        fun onTilt(tiltX: Float, tiltY: Float)
    }

    private val listeners = LinkedHashSet<Listener>()
    private var sensorManager: SensorManager? = null
    private var activeSensor: Sensor? = null
    private var registered = false

    private var hasBase = false
    private var baseX = 0f
    private var baseY = 0f
    private var smoothX = 0f
    private var smoothY = 0f
    private var lastEmittedX = 0f
    private var lastEmittedY = 0f

    fun register(context: Context, listener: Listener) {
        val added = listeners.add(listener)
        if (!added) return
        if (!registered) {
            start(context.applicationContext)
        } else {
            listener.onTilt(lastEmittedX, lastEmittedY)
        }
    }

    fun unregister(listener: Listener) {
        if (!listeners.remove(listener)) return
        if (listeners.isEmpty()) {
            stop()
        }
    }

    private fun start(appContext: Context) {
        val manager = sensorManager ?: runCatching {
            appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        }.getOrNull()?.also { sensorManager = it } ?: return
        val sensor = activeSensor ?: (
            manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            )?.also { activeSensor = it } ?: return

        hasBase = false
        smoothX = 0f
        smoothY = 0f
        lastEmittedX = 0f
        lastEmittedY = 0f
        registered = runCatching {
            manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
        }.getOrDefault(false)
    }

    private fun stop() {
        if (registered) {
            runCatching { sensorManager?.unregisterListener(this) }
            registered = false
        }
        hasBase = false
        smoothX = 0f
        smoothY = 0f
        lastEmittedX = 0f
        lastEmittedY = 0f
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (listeners.isEmpty() || event.values.size < 2) return
        // 重力向量归一化：右倾为正 X，前仰/后倾为 Y
        val gx = (-event.values[0] / 9.81f).coerceIn(-1f, 1f)
        val gy = (event.values[1] / 9.81f).coerceIn(-1f, 1f)

        if (!hasBase) {
            baseX = gx
            baseY = gy
            hasBase = true
            return
        }

        // 极缓自适应握持基准，避免长时间固定握姿导致视差偏移在一侧
        baseX += (gx - baseX) * 0.012f
        baseY += (gy - baseY) * 0.012f

        val targetX = ((gx - baseX) * 2.75f).coerceIn(-1f, 1f)
        val targetY = ((gy - baseY) * 2.75f).coerceIn(-1f, 1f)

        smoothX += (targetX - smoothX) * 0.16f
        smoothY += (targetY - smoothY) * 0.16f

        if (abs(smoothX - lastEmittedX) < 0.0045f && abs(smoothY - lastEmittedY) < 0.0045f) {
            return
        }
        lastEmittedX = smoothX
        lastEmittedY = smoothY

        val snapshot = listeners.toList()
        for (item in snapshot) {
            item.onTilt(lastEmittedX, lastEmittedY)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
