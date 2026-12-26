package com.example.life_assistant

import android.Manifest
import android.app.AlarmManager
import android.app.Application
import android.content.Context
import android.content.Intent
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepMonitorTest {
    private lateinit var app: Application
    private lateinit var monitor: SleepMonitor
    private lateinit var alarms: ShadowAlarmManager
    private fun epoch(time: String) = Instant.parse(time).toEpochMilli()
    private var now = epoch("2026-11-08T14:59:59Z") // Shanghai 22:59:59
    private val start = epoch("2026-11-08T15:00:00Z")
    private val end = epoch("2026-11-09T04:00:00Z")
    private val next = epoch("2026-11-09T15:00:00Z")

    @Before fun setup() {
        app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("dayflow_sleep_monitor", Context.MODE_PRIVATE).edit().clear().commit()
        monitor = SleepMonitor(app) { now }
        alarms = shadowOf(app.getSystemService(AlarmManager::class.java))
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS,
            monitor.heartPermission, monitor.backgroundPermission)
    }

    @Test fun crossMidnightUsesShanghaiTimeAndExclusiveEnd() {
        val window = SleepWindow()
        assertEquals(start, window.bounds(now).nextStart)
        assertEquals(SleepWindow.Bounds(start, end, next), window.bounds(start))
        assertEquals(SleepWindow.Bounds(start, end, next), window.bounds(end - 1))
        assertEquals(next, window.bounds(end).nextStart)
        assertEquals(next, window.bounds(next).start)
    }

    @Test fun sameDayAndInvalidWindows() {
        val window = SleepWindow(60, 480)
        val bounds = window.bounds(epoch("2026-11-08T19:00:00Z"))
        assertEquals(epoch("2026-11-08T17:00:00Z"), bounds.start)
        assertEquals(epoch("2026-11-09T00:00:00Z"), bounds.end)
        assertThrows(IllegalArgumentException::class.java) { SleepWindow(0, 0) }
        assertThrows(IllegalArgumentException::class.java) { SleepWindow(-1, 200) }
        assertThrows(IllegalArgumentException::class.java) { SleepWindow(20, 1440) }
    }

    @Test fun schedulingIsOptInAndDisablingCancelsPendingStart() {
        monitor.resume()
        monitor.reconcile()
        assertEquals(false, monitor.status()["enabled"])
        assertTrue(alarms.scheduledAlarms.isEmpty())
        monitor.configure(true)
        assertEquals(start, alarms.scheduledAlarms.single().triggerAtMs)
        assertNull(shadowOf(app).nextStartedService)
        now = start
        monitor.reconcile()
        assertEquals(SleepMonitorService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        assertEquals(end, alarms.scheduledAlarms.single().triggerAtMs)
        SleepMonitorReceiver().onReceive(app, Intent("DISABLE"))
        assertFalse(monitor.status()["enabled"] as Boolean)
        assertTrue(alarms.scheduledAlarms.isEmpty())
        monitor.reconcile()
        assertNull(shadowOf(app).nextStartedService)
    }

    @Test fun earlyWakePersistsAndLateAlarmDoesNotRestartSameNight() {
        monitor.configure(true)
        now = end - 3_600_000L
        monitor.completed(start)
        assertEquals(next, alarms.scheduledAlarms.single().triggerAtMs)
        SleepMonitor(app) { now }.resume()
        assertNull(shadowOf(app).nextStartedService)
        now = end + 1
        monitor.reconcile()
        assertNull(shadowOf(app).nextStartedService)
        now = next
        monitor.reconcile()
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun deniedBackgroundAccessUsesVisibleStartOnly() {
        shadowOf(app).denyPermissions(monitor.backgroundPermission)
        monitor.configure(true)
        assertEquals(true, monitor.status()["persistent"])
        assertNotNull(shadowOf(app).nextStartedService)
        now = start
        monitor.reconcile()
        assertNull(shadowOf(app).nextStartedService)
        assertNotNull(monitor.status()["error"])
        monitor.resume()
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun restoringAfterBootHonorsBackgroundAccessWhenExactAlarmsAreUnavailable() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        monitor.configure(true)
        assertNotNull(shadowOf(app).nextStartedService)
        val restored = SleepMonitor(app) { now }
        restored.reconcile(restoring = true)
        assertNotNull(shadowOf(app).nextStartedService)
        shadowOf(app).denyPermissions(monitor.backgroundPermission)
        restored.reconcile(restoring = true)
        assertNull(shadowOf(app).nextStartedService)
        assertNotNull(restored.status()["error"])
        restored.resume()
        assertNotNull(shadowOf(app).nextStartedService)
    }

    @Test fun missingExactAlarmFallsBackAndPermissionRevocationStillAllowsStop() {
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        monitor.configure(true, SleepWindow(1300, 600))
        assertEquals(true, monitor.status()["persistent"])
        assertEquals(1300, SleepMonitor(app).status()["startMinutes"])
        shadowOf(app).denyPermissions(monitor.heartPermission)
        monitor.configure(false)
        assertThrows(IllegalStateException::class.java) { monitor.configure(true) }
        assertEquals(false, monitor.status()["enabled"])
    }

    @Test fun disablingLeavesRawExpiryAlarmUntilTheLastSampleIsGone() {
        monitor.configure(true)
        monitor.setDeadline(end)
        monitor.clearDeadline()
        monitor.configure(false)
        assertEquals(AlarmManager.RTC, alarms.scheduledAlarms.single().getType())
    }

    @Test fun capabilityProbeDoesNotReportAnActiveSession() {
        val sensors = SleepSensors(app).describe()["sensors"] as Map<*, *>
        assertEquals(setOf("acc", "hr", "beat", "offBody", "skinTemp", "spo2"), sensors.keys)
        assertEquals(false, monitor.status()["running"])
        assertNull(shadowOf(app).nextStartedService)
    }
}
