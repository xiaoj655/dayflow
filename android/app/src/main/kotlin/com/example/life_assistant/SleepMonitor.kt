package com.example.life_assistant

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.time.Instant
import java.time.ZoneId

/** All store access and sensor callbacks are serialized off the UI thread. */
internal object SleepWorker {
    val main = Handler(Looper.getMainLooper())
    val io by lazy { Handler(HandlerThread("DayflowSleep").apply { start() }.looper) }
}

internal data class SleepWindow(val startMinutes: Int = 1380, val endMinutes: Int = 720) {
    init {
        require(startMinutes in 0..1439 && endMinutes in 0..1439 && startMinutes != endMinutes) {
            "请设置不同的监测开始和结束时间"
        }
    }

    data class Bounds(val start: Long, val end: Long, val nextStart: Long)

    /** Most recent start, corresponding end (exclusive), and next start in Shanghai. */
    fun bounds(now: Long): Bounds {
        val zone = ZoneId.of("Asia/Shanghai")
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone)
        var start = today.plusMinutes(startMinutes.toLong())
        if (start.toInstant().toEpochMilli() > now) start = start.minusDays(1)
        val end = start.plusMinutes(((endMinutes - startMinutes + 1440) % 1440).toLong())
        return Bounds(start.toInstant().toEpochMilli(), end.toInstant().toEpochMilli(),
            start.plusDays(1).toInstant().toEpochMilli())
    }
}

internal class SleepMonitor(context: Context, private val clock: () -> Long = System::currentTimeMillis) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("dayflow_sleep_monitor", Context.MODE_PRIVATE)
    private val alarms = app.getSystemService(AlarmManager::class.java)
    private val enabled get() = prefs.getBoolean("enabled", false)
    private val window get() = SleepWindow(prefs.getInt("start", 1380), prefs.getInt("end", 720))
    private val exact get() = Build.VERSION.SDK_INT < 31 || alarms.canScheduleExactAlarms()
    private val background get() = Build.VERSION.SDK_INT < 33 || granted(backgroundPermission)
    private val persistent get() = !background || !exact || prefs.getBoolean("fallback", false)

    fun granted(name: String) = app.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
    val heartPermission get() = if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEART_RATE"
        else Manifest.permission.BODY_SENSORS
    val backgroundPermission get() = if (Build.VERSION.SDK_INT >= 36) "android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND"
        else "android.permission.BODY_SENSORS_BACKGROUND"

    fun status(): Map<String, Any?> = mapOf(
        "enabled" to enabled, "startMinutes" to window.startMinutes, "endMinutes" to window.endMinutes,
        "running" to (enabled && SleepMonitorService.current?.collecting == true),
        "persistent" to (enabled && persistent), "background" to background, "exact" to exact,
        "model" to Build.MODEL, "sdk" to Build.VERSION.SDK_INT, "error" to prefs.getString("error", null),
        "registered" to (SleepMonitorService.current?.registered?.takeIf { enabled } ?: emptyMap<String, Boolean>()),
    )

    fun configure(enable: Boolean, times: SleepWindow = window) {
        if (enable) {
            check(granted(heartPermission)) { "请先授予心率权限" }
            check(Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS)) {
                "请允许通知，以便查看或关闭睡眠监测"
            }
        }
        val edit = prefs.edit().putBoolean("enabled", enable)
            .putInt("start", times.startMinutes).putInt("end", times.endMinutes).remove("error")
        if (!enable || times != window) edit.remove("completedStart")
        if (!enable) edit.remove("fallback")
        check(edit.commit()) { "无法保存睡眠设置" }
        reconcile(visible = true)
    }

    fun error(message: String?) { prefs.edit().putString("error", message).apply() }

    fun backgroundFailed() {
        prefs.edit().putBoolean("fallback", true).apply()
        error("系统阻止了后台启动，请打开 Dayflow 恢复常驻监测")
    }

    fun completed(start: Long) {
        prefs.edit().putLong("completedStart", start).apply()
        reconcile()
    }

    fun resume() {
        if (enabled && SleepMonitorService.current == null) reconcile(visible = true)
        // Do not start a worker when sleep monitoring has never been configured.
        if (configured() && !SleepMonitorService.monitoring) {
            SleepWorker.io.post { SleepUploadJob.enqueueIfNeeded(app) }
        }
    }

    private fun alarm(action: String) = PendingIntent.getBroadcast(app, 91,
        Intent(app, SleepMonitorReceiver::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE)

    private fun schedule(at: Long) {
        val alarm = alarm("BOUNDARY")
        if (exact) {
            try {
                alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm)
                return
            } catch (_: SecurityException) {
                prefs.edit().putBoolean("fallback", true).apply()
            }
        }
        alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, alarm)
    }

    /** Re-evaluate the current window, including on delayed alarms and clock changes. */
    fun reconcile(visible: Boolean = false, restoring: Boolean = false) {
        val now = clock()
        val bounds = window.bounds(now)
        val active = enabled && now < bounds.end && prefs.getLong("completedStart", -1L) != bounds.start
        if (enabled) schedule(if (active) bounds.end else bounds.nextStart)
        else alarms.cancel(alarm("BOUNDARY"))
        val service = SleepMonitorService.current
        if (!enabled || !granted(heartPermission)) {
            if (enabled) error("心率权限已失效，请重新授权")
            service?.shutdown(if (enabled) "permission" else "disabled")
            if (service == null) finalizeInterrupted(now)
            return
        }
        val resident = persistent
        if (service != null) {
            service.update(if (active) bounds else null, resident)
            return
        }
        if (!active) finalizeInterrupted(now)
        if (!active && !resident) return
        // Boot and app replacement allow a foreground-service start when background
        // health permission is present, even on a watch without exact alarms.
        if (resident && !visible && !(restoring && background)) {
            error("请打开 Dayflow 恢复常驻监测")
            return
        }
        try {
            app.startForegroundService(Intent(app, SleepMonitorService::class.java))
        } catch (_: RuntimeException) {
            backgroundFailed()
        }
    }

    fun hasInterruptedSession() = prefs.contains("deadline") && SleepMonitorService.current == null
    fun configured() = prefs.contains("enabled")

    /** A process death must not turn a missing tail into extra sleep. */
    private fun finalizeInterrupted(now: Long) {
        val previous = prefs.getLong("deadline", 0L)
        if (previous == 0L) return
        SleepWorker.io.post {
            if (prefs.getLong("deadline", 0L) == previous) {
                runCatching { finishInterrupted(now) }.onFailure { error("睡眠记录恢复失败") }
            }
        }
    }

    // Called on the sensor worker before replacing the old deadline. Two successive
    // nights may start less than 24 h apart after a missed end alarm or a reboot.
    fun expirePreviousWindow(bounds: SleepWindow.Bounds) {
        if (prefs.getLong("deadline", 0L) != bounds.end) finishInterrupted(clock())
    }

    private fun finishInterrupted(now: Long) {
        val deadline = prefs.getLong("deadline", 0L)
        if (deadline == 0L) return
        SleepStore(app).finish(minOf(deadline, now), -1, "interrupted")
        clearDeadline()
        SleepUploadJob.enqueueIfNeeded(app)
    }

    fun setDeadline(deadline: Long) {
        prefs.edit().putLong("deadline", deadline).putBoolean("cleanup", true).apply()
        scheduleCleanup()
    }

    fun clearDeadline() { prefs.edit().remove("deadline").apply() }

    // Non-waking cleanup continues until the last raw sample expires, even when disabled.
    fun scheduleCleanup() {
        if (!prefs.getBoolean("cleanup", false)) return
        val next = SleepWindow(720, 721).bounds(clock()).nextStart
        alarms.set(AlarmManager.RTC, next, alarm("CLEANUP"))
    }

    fun cleanup() {
        if (SleepStore(app).cleanup(clock()) || prefs.contains("deadline")) scheduleCleanup()
        else prefs.edit().remove("cleanup").apply()
    }
}

class SleepMonitorReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val monitor = SleepMonitor(context)
        val restoring = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        val recovering = monitor.hasInterruptedSession()
        when (intent.action) {
            "DISABLE" -> monitor.configure(false)
            "CLEANUP" -> {
                val pending = goAsync()
                SleepWorker.io.post {
                    try { monitor.cleanup() }
                    catch (_: Exception) { monitor.scheduleCleanup() }
                    finally { pending.finish() }
                }
                return
            }
            else -> {
                monitor.reconcile(restoring = restoring)
                if (intent.action != "BOUNDARY") monitor.scheduleCleanup()
            }
        }
        if (recovering || (restoring && monitor.configured())) {
            // Keep the receiver's process alive until queued interrupted-session
            // finalization completes. Recheck a possible crash between commit and enqueue.
            val pending = goAsync()
            val app = context.applicationContext
            SleepWorker.io.post {
                try { if (restoring) SleepUploadJob.enqueueIfNeeded(app) }
                finally { pending?.finish() }
            }
        }
    }
}
