package com.example.life_assistant

import android.app.AlarmManager
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.SystemClock

internal fun validHeartRate(accuracy: Int, bpm: Float) =
    accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE && bpm.isFinite() && bpm > 0

/** A single sleep session. All changes and callbacks run on the sensor worker. */
internal class SleepHeartRate(
    context: Context,
    private val sensor: Sensor,
    private val worker: Handler,
    private val inWindow: () -> Boolean,
    private val registration: (Boolean) -> Unit,
    private val sample: (SensorEvent) -> Unit,
) : SensorEventListener {
    private companion object {
        const val INTERVAL_NS = 60_000_000_000L
        const val TIMEOUT_NS = 15_000_000_000L
    }

    private val sensors = context.getSystemService(SensorManager::class.java)
    private val alarms = context.getSystemService(AlarmManager::class.java)
    private var startedNs = 0L
    private var dueNs = Long.MAX_VALUE
    private var registeredLastTime: Boolean? = null
    private var alarm: AlarmManager.OnAlarmListener? = null
    private val fallback = Runnable { checkDue(SystemClock.elapsedRealtimeNanos()) }
    @Volatile var listening = false
        private set

    fun start() {
        if (dueNs == Long.MAX_VALUE) begin(SystemClock.elapsedRealtimeNanos())
    }

    private fun begin(now: Long) {
        if (!inWindow()) return stop()
        startedNs = now
        // On Xiaomi Watch 6 even a 60 s sampling period leaves a continuous stream.
        // Request unbatched events and actually detach between measurements.
        listening = try {
            sensors.registerListener(this, sensor, 1_000_000, 0, worker)
        } catch (_: RuntimeException) { false }
        if (listening != registeredLastTime) {
            registeredLastTime = listening
            registration(listening)
        }
        schedule(startedNs + (if (listening) TIMEOUT_NS else INTERVAL_NS))
    }

    private fun detach() {
        if (!listening) return
        listening = false
        sensors.unregisterListener(this)
    }

    fun stop() {
        dueNs = Long.MAX_VALUE
        detach()
        cancelTimer()
    }

    // Sensor traffic also checks elapsed time if idle mode defers an alarm. Never replay
    // missed minutes, and never base the next start on how long a reading took.
    fun checkDue(now: Long) {
        if (now < dueNs) return
        detach()
        if (now >= startedNs + INTERVAL_NS) begin(now)
        else schedule(startedNs + INTERVAL_NS)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (!listening) return
        val now = SystemClock.elapsedRealtimeNanos()
        if (now >= dueNs) return checkDue(now)
        // Some devices immediately deliver the cached value from an earlier registration.
        if (event.timestamp !in startedNs..now || event.values.isEmpty()) return
        if (validHeartRate(event.accuracy, event.values[0])) {
            detach()
            schedule(startedNs + INTERVAL_NS)
        }
        // Invalid/contact events still invalidate held values in the epoch aggregator.
        sample(event)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun cancelTimer() {
        alarm?.let { alarms.cancel(it) }
        alarm = null
        worker.removeCallbacks(fallback)
    }

    private fun schedule(atNs: Long) {
        cancelTimer()
        dueNs = atNs
        // Handler delays alone exclude deep sleep. Only the current timeout or next
        // measurement needs an alarm, scoped to this running foreground service.
        val atMs = (atNs + 999_999L) / 1_000_000L
        val timer = object : AlarmManager.OnAlarmListener {
            override fun onAlarm() {
                if (alarm !== this) return
                alarm = null
                checkDue(SystemClock.elapsedRealtimeNanos())
            }
        }
        // An ordinary delayed callback also works while the CPU is awake but the
        // system is deferring alarms. Whichever fires first cancels the other.
        worker.postDelayed(fallback, (atMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L))
        try {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, atMs, "Dayflow:heart", timer, worker)
            alarm = timer
        } catch (_: RuntimeException) {
            // Continue using the worker timer and sensor callbacks on restricted devices.
        }
    }
}
