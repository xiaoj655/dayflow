package com.example.life_assistant

import android.Manifest
import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel

// MethodChannel.Result allows replies from any thread. Keep both database reads
// and encoding potentially large lists of epochs off the Android UI thread.
internal fun sleepRead(result: MethodChannel.Result, block: () -> Any?) {
    SleepWorker.io.post {
        try { result.success(block()) }
        catch (_: Exception) { result.error("SLEEP_ERROR", "读写本地睡眠记录失败", null) }
    }
}

/** Foreground and background health permissions must be requested separately. */
internal class SleepMonitorChannel(
    private val activity: Activity,
    private val otherPermissionPending: () -> Boolean,
) : MethodChannel.MethodCallHandler {
    private val app = activity.applicationContext
    private val monitor = SleepMonitor(app)
    private val store by lazy { SleepStore(app) }
    private var request: Pair<SleepWindow, MethodChannel.Result>? = null
    val requesting get() = request != null

    override fun onMethodCall(call: MethodCall, result: MethodChannel.Result) {
        when (call.method) {
            "status" -> status(result)
            "history" -> sleepRead(result) { store.history() }
            "detail" -> sleepRead(result) { store.detail(requireNotNull(call.argument<String>("id"))) }
            "setMismatch" -> sleepRead(result) {
                store.setMismatch(requireNotNull(call.argument<String>("id")),
                    requireNotNull(call.argument<Boolean>("mismatch")))
                SleepUploadJob.enqueueIfNeeded(app)
                null
            }
            "configure" -> {
                if (requesting || otherPermissionPending()) {
                    result.error("SLEEP_ERROR", "正在等待系统授权", null)
                    return
                }
                try {
                    val window = SleepWindow(requireNotNull(call.argument<Int>("startMinutes")),
                        requireNotNull(call.argument<Int>("endMinutes")))
                    if (requireNotNull(call.argument<Boolean>("enabled"))) {
                        request = window to result
                        advance(0)
                    } else {
                        monitor.configure(false, window)
                        status(result)
                    }
                } catch (error: Exception) {
                    request = null
                    result.error("SLEEP_ERROR", error.message, null)
                }
            }
            else -> result.notImplemented()
        }
    }

    private fun status(result: MethodChannel.Result) {
        val state = monitor.status()
        sleepRead(result) {
            state + SleepSensors(app).describe() + mapOf("stats" to store.status(), "pending" to store.hasPending())
        }
    }

    fun onPermissionResult(code: Int) {
        if (code in 91..93 && requesting) advance(code)
    }

    private fun advance(code: Int) {
        val (window, result) = request ?: return
        try {
            when {
                Build.VERSION.SDK_INT >= 33 && !monitor.granted(Manifest.permission.POST_NOTIFICATIONS) -> {
                    check(code < 91) { "请允许通知，以便查看或关闭睡眠监测" }
                    activity.requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 91)
                }
                !monitor.granted(monitor.heartPermission) -> {
                    check(code < 92) { "请允许 Dayflow 在监测期间读取心率" }
                    activity.requestPermissions(arrayOf(monitor.heartPermission), 92)
                }
                Build.VERSION.SDK_INT >= 33 && code < 93 && !monitor.granted(monitor.backgroundPermission) &&
                    monitor.status()["enabled"] != true -> {
                    // Restricted background access is optional. The user can instead keep a
                    // foreground service alive from this visible activity between windows.
                    try { activity.requestPermissions(arrayOf(monitor.backgroundPermission), 93) }
                    catch (_: RuntimeException) { advance(93) }
                }
                else -> {
                    request = null
                    monitor.configure(true, window)
                    status(result)
                }
            }
        } catch (error: Exception) {
            request = null
            result.error("PERMISSION_REQUIRED", error.message ?: "请检查睡眠监测权限", null)
        }
    }
}

/** Android 16 health permission usage notice. Does not launch Flutter or read health data. */
class SleepMonitorPrivacyActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val margin = (resources.displayMetrics.widthPixels * .15).toInt()
        setContentView(ScrollView(this).apply {
            addView(TextView(context).apply {
                setPadding(margin, margin, margin, margin)
                text = "睡眠数据说明\n\n开启监测后，Dayflow 在设定的夜间时段读取心率、动作和佩戴状态，用于估算睡眠与恢复。" +
                    "原始样本只在手表保留 7 天，特征和分析结果同步到自建数据库。若已配置明文连接，传输内容未经加密。" +
                    "可在睡眠页关闭监测，或在系统设置中撤销权限。"
            })
        })
    }
}
