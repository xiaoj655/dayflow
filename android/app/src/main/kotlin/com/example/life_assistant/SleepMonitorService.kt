package com.example.life_assistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock

internal class SleepSensors(context: Context) {
    private val manager = context.getSystemService(SensorManager::class.java)
    private fun sensor(type: Int): Sensor? {
        val wake = manager.getDefaultSensor(type, true)
        // Avoid waking the watch 10 times a second when the accelerometer has no FIFO.
        if (type == Sensor.TYPE_ACCELEROMETER && wake?.fifoMaxEventCount == 0) {
            return manager.getDefaultSensor(type, false) ?: wake
        }
        return wake ?: manager.getDefaultSensor(type)
    }
    private val selected = mapOf(
        "acc" to sensor(Sensor.TYPE_ACCELEROMETER), "hr" to sensor(Sensor.TYPE_HEART_RATE),
        "beat" to sensor(Sensor.TYPE_HEART_BEAT), "offBody" to sensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT),
    )

    fun describe(): Map<String, Any> {
        // Android has no public Sensor.TYPE_* for these optional vendor sensors.
        val all = manager.getSensorList(Sensor.TYPE_ALL).joinToString(" ") { "${it.stringType} ${it.name}" }.lowercase()
        val available = selected.mapValues { it.value != null } + mapOf(
            "spo2" to listOf("spo2", "oxygen_saturation", "血氧").any { it in all },
            "skinTemp" to listOf("skin_temperature", "skin temp", "肤温").any { it in all },
        )
        val info = selected.mapNotNull { (name, sensor) ->
            sensor?.let { name to ("${it.name} · FIFO ${it.fifoMaxEventCount}" + if (it.isWakeUpSensor) " · 唤醒" else "") }
        }.toMap()
        return mapOf("sensors" to available, "sensorInfo" to info)
    }

    val heartRate get() = selected["hr"]

    // A continuous beat listener can keep the same optical hardware active between readings.
    fun registerContinuous(listener: SensorEventListener) = selected.filterKeys {
        it == "acc" || it == "offBody"
    }.mapValues { (_, sensor) ->
        if (sensor == null) false else try {
            val periodUs = if (sensor.type == Sensor.TYPE_ACCELEROMETER) 100_000 else 1_000_000
            val latencyUs = if (sensor.fifoMaxEventCount > 0) 10_000_000 else 0
            manager.registerListener(listener, sensor, periodUs, latencyUs, SleepWorker.io)
        } catch (_: RuntimeException) { false }
    }

    fun unregister(listener: SensorEventListener) = manager.unregisterListener(listener)
}

class SleepMonitorService : Service(), SensorEventListener {
    companion object {
        // This reference is only used on the main looper to change an existing foreground
        // service at a window boundary without attempting another background service start.
        internal var current: SleepMonitorService? = null
            private set
        internal val monitoring get() = current?.let { it.requested != null || it.collecting } == true
    }

    private val monitor by lazy { SleepMonitor(this) }
    private val store by lazy { SleepStore(applicationContext) }
    private val sensors by lazy { SleepSensors(this) }
    private val io get() = SleepWorker.io
    private var revision = 0
    private var promoted = false
    private var requested: SleepWindow.Bounds? = null
    // Only the worker touches these fields and the registered sensors.
    private var session: SleepWindow.Bounds? = null
    private var nextCheck = 0L
    @Volatile private var continuous: Map<String, Boolean> = emptyMap()
    @Volatile private var heart: SleepHeartRate? = null
    internal val registered get() = continuous + ("hr" to (heart?.listening == true))
    @Volatile internal var collecting = false
        private set

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        current = this
        monitor.error(null)
        monitor.reconcile()
        return START_STICKY
    }

    private fun foreground(active: Boolean) {
        val channel = NotificationChannel("sleep_monitor", "睡眠监测", NotificationManager.IMPORTANCE_LOW)
        channel.setSound(null, null)
        channel.enableVibration(false)
        val notifications = getSystemService(NotificationManager::class.java)
        if (!promoted) notifications.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(this, 91, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val disable = PendingIntent.getBroadcast(this, 91,
            Intent(this, SleepMonitorReceiver::class.java).setAction("DISABLE"), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, channel.id)
            .setSmallIcon(R.drawable.ic_notification).setContentTitle("Dayflow · 睡眠监测")
            .setContentText(if (active) "正在采集夜间数据" else "等待监测时段 · 传感器已停止")
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setLocalOnly(true)
            .addAction(Notification.Action.Builder(null, "关闭监测", disable).build()).build()
        if (promoted) {
            // A resident service already holds its foreground grant. Refresh its
            // notification without promoting from the background a second time.
            notifications.notify(91, notification)
        } else if (Build.VERSION.SDK_INT >= 34) {
            startForeground(91, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH)
        } else startForeground(91, notification)
        promoted = true
    }

    internal fun update(bounds: SleepWindow.Bounds?, resident: Boolean) {
        if (bounds == null && !resident) return shutdown("scheduled")
        try {
            foreground(bounds != null)
        } catch (_: RuntimeException) {
            monitor.backgroundFailed()
            shutdown("permission")
            return
        }
        revision++
        requested = bounds
        io.post {
            if (bounds != session) {
                close("scheduled")
                if (bounds != null) open(bounds)
            }
        }
    }

    internal fun shutdown(reason: String) {
        requested = null
        val expected = ++revision
        // Keep the service alive until the final record has been written to private storage.
        io.post {
            close(reason)
            SleepWorker.main.post {
                if (expected == revision) {
                    promoted = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
    }

    private fun battery(): Int = getSystemService(BatteryManager::class.java)
        .getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY).takeIf { it in 0..100 } ?: -1

    private fun open(bounds: SleepWindow.Bounds) {
        try {
            val now = System.currentTimeMillis()
            if (now !in bounds.start until bounds.end) {
                SleepWorker.main.post { monitor.reconcile() }
                return
            }
            monitor.expirePreviousWindow(bounds)
            session = bounds
            monitor.setDeadline(bounds.end)
            store.start(now, battery())
            continuous = sensors.registerContinuous(this)
            if (continuous["acc"] != true) return fail("加速度计不可用，无法监测睡眠")
            val sensor = sensors.heartRate
            if (sensor == null) monitor.error("心率缺失，无法识别睡眠")
            else {
                heart = SleepHeartRate(this, sensor, io,
                    inWindow = { System.currentTimeMillis() in bounds.start until bounds.end },
                    registration = { monitor.error(if (it) null else "心率监听失败，将在下一分钟重试") },
                    sample = ::onSensorChanged)
                heart?.start()
            }
            collecting = true
            nextCheck = now + 60_000L
        } catch (_: Exception) { fail("无法开始睡眠采集，请检查传感器与存储空间") }
    }

    private fun close(reason: String) {
        val window = session ?: return
        collecting = false
        session = null
        continuous = emptyMap()
        heart?.stop()
        heart = null
        try {
            sensors.unregister(this)
            store.finish(minOf(System.currentTimeMillis(), window.end), battery(), reason)
            monitor.clearDeadline()
            SleepUploadJob.enqueueIfNeeded(applicationContext)
        } catch (_: Exception) { monitor.error("睡眠记录未能完整保存") }
    }

    private fun completed(reason: String) {
        val window = session ?: return
        close(reason)
        SleepWorker.main.post {
            if (current === this && requested == window) monitor.completed(window.start)
        }
    }

    private fun fail(message: String) {
        monitor.error(message)
        completed("error")
    }

    override fun onSensorChanged(event: SensorEvent) {
        val window = session ?: return
        val now = System.currentTimeMillis()
        if (now >= window.end || now < window.start) {
            close("scheduled")
            SleepWorker.main.post { monitor.reconcile() }
            return
        }
        try {
            val received = SystemClock.elapsedRealtimeNanos()
            heart?.checkDue(received)
            store.sample(event.sensor.type, event.timestamp, received, event.accuracy, event.values)
            if (now >= nextCheck) {
                nextCheck = now + 60_000L
                if (store.shouldStop(now)) completed("awake")
            }
        } catch (_: Exception) { fail("睡眠数据写入失败，请检查存储空间") }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    override fun onDestroy() {
        if (current === this) current = null
        io.post { close("interrupted") }
        super.onDestroy()
    }
}
