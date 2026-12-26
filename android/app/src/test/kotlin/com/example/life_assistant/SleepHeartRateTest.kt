package com.example.life_assistant

import android.app.AlarmManager
import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import org.robolectric.shadows.ShadowSensor
import org.robolectric.shadows.ShadowSensorManager
import org.robolectric.shadows.ShadowSystemClock
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepHeartRateTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private val sensors get() = shadowOf(app.getSystemService(SensorManager::class.java))
    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java))
    private val next get() = alarms.scheduledAlarms.single()
    private val now get() = SystemClock.elapsedRealtimeNanos()
    private val samples = mutableListOf<Boolean>()
    private val registrations = mutableListOf<Boolean>()
    private var inWindow = true
    private lateinit var heart: SleepHeartRate
    private lateinit var sensor: Sensor
    private var start = 0L

    @Before fun setup() {
        sensor = ShadowSensor.newInstance(Sensor.TYPE_HEART_RATE)
        sensors.addSensor(sensor)
        ShadowAlarmManager.setAutoSchedule(false)
        heart = SleepHeartRate(app, sensor, Handler(Looper.getMainLooper()), { inWindow },
            { registrations.add(it) }, { samples.add(heart.listening) })
        start = SystemClock.elapsedRealtime()
    }

    private fun event(bpm: Float, status: Int = 3, time: Long = now) {
        heart.onSensorChanged(ShadowSensorManager.createSensorEvent(1).also {
            it.sensor = sensor
            it.timestamp = time
            it.values[0] = bpm
            it.accuracy = status
        })
    }

    private fun elapsed(ms: Long) = ShadowSystemClock.simulateDeepSleep(Duration.ofMillis(ms))
    private fun fire() {
        alarms.fireAlarm(next)
        shadowOf(Looper.getMainLooper()).idle()
    }

    @Test fun firstFreshReadingDetachesBeforeRecordingAndNextStartUsesOriginalMinute() {
        heart.start()
        heart.start()
        assertTrue(sensors.hasListener(heart, sensor))
        assertEquals(AlarmManager.ELAPSED_REALTIME_WAKEUP, next.getType())
        assertEquals(start + 15_000, next.triggerAtMs)
        val timeout = requireNotNull(next.onAlarmListener)
        elapsed(8_000)
        event(72f)
        event(73f)
        assertEquals(listOf(false), samples)
        assertFalse(sensors.hasListener(heart))
        assertEquals(start + 60_000, next.triggerAtMs)
        elapsed(52_000)
        fire()
        timeout.onAlarm()
        assertTrue(sensors.hasListener(heart, sensor))
        assertEquals(start + 75_000, next.triggerAtMs)
    }

    @Test fun staleEventsAreIgnoredAndContactOrUnreliableEventsCannotEndARound() {
        heart.start()
        event(70f, time = now - 1)
        event(70f, time = now + 1)
        assertTrue(samples.isEmpty())
        event(0f)
        event(-1f)
        event(Float.NaN)
        event(Float.POSITIVE_INFINITY)
        event(61f, SensorManager.SENSOR_STATUS_NO_CONTACT)
        event(61f, SensorManager.SENSOR_STATUS_UNRELIABLE)
        assertEquals(List(6) { true }, samples)
        elapsed(14_999)
        event(65f, SensorManager.SENSOR_STATUS_ACCURACY_LOW)
        assertFalse(heart.listening)
        assertEquals(7, samples.size)
    }

    @Test fun noReadingTimesOutEvenWithoutAnySensorTraffic() {
        heart.start()
        elapsed(15_000)
        fire()
        assertFalse(sensors.hasListener(heart))
        assertEquals(start + 60_000, next.triggerAtMs)
        event(72f)
        assertTrue(samples.isEmpty())
        elapsed(45_000)
        fire()
        assertTrue(heart.listening)
    }

    @Test fun awakeWorkerCanTimeOutWhenAlarmDeliveryIsDeferred() {
        heart.start()
        val looper = shadowOf(Looper.getMainLooper())
        looper.idleFor(Duration.ofSeconds(15))
        assertFalse(sensors.hasListener(heart))
        assertEquals(start + 60_000, next.triggerAtMs)
        looper.idleFor(Duration.ofSeconds(45))
        assertTrue(sensors.hasListener(heart, sensor))
        heart.stop()
        looper.idleFor(Duration.ofMinutes(2))
        assertFalse(sensors.hasListener(heart))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun lateAlarmDoesNotAdmitLateReadingsOrReplayMissedRounds() {
        heart.start()
        elapsed(15_000)
        event(70f, time = now - 1)
        assertTrue(samples.isEmpty())
        assertFalse(heart.listening)
        elapsed(176_000)
        heart.checkDue(now)
        assertTrue(sensors.hasListener(heart, sensor))
        event(70f, time = now - 1)
        assertTrue(samples.isEmpty())
        event(70f)
        assertEquals(start + 251_000, next.triggerAtMs)
        assertEquals(listOf(false), samples)
    }

    @Test fun failedRegistrationRetriesOnceNextMinuteAndStopCancelsEverything() {
        sensors.setForceListenersToFail(true)
        heart.start()
        assertFalse(heart.listening)
        assertEquals(start + 60_000, next.triggerAtMs)
        sensors.setForceListenersToFail(false)
        elapsed(60_000)
        fire()
        assertEquals(listOf(false, true), registrations)
        val old = requireNotNull(next.onAlarmListener)
        heart.stop()
        elapsed(120_000)
        old.onAlarm()
        heart.checkDue(now)
        event(65f)
        assertFalse(sensors.hasListener(heart))
        assertTrue(alarms.scheduledAlarms.isEmpty())
        assertTrue(samples.isEmpty())
    }

    @Test fun expiredWindowDoesNotStartAnotherMeasurement() {
        heart.start()
        event(72f)
        inWindow = false
        elapsed(60_000)
        fire()
        assertFalse(sensors.hasListener(heart))
        assertTrue(alarms.scheduledAlarms.isEmpty())
    }

    @Test fun continuousRegistrationExcludesBothOpticalSignals() {
        val acc = ShadowSensor.newInstance(Sensor.TYPE_ACCELEROMETER)
        val beat = ShadowSensor.newInstance(Sensor.TYPE_HEART_BEAT)
        sensors.addSensor(acc)
        sensors.addSensor(beat)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) = Unit
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        val selection = SleepSensors(app)
        selection.registerContinuous(listener)
        heart.start()
        event(67f)
        assertTrue(sensors.hasListener(listener, acc))
        assertFalse(sensors.hasListener(listener, beat))
        assertFalse(sensors.hasListener(listener, sensor))
        selection.unregister(listener)
        heart.stop()
    }
}
