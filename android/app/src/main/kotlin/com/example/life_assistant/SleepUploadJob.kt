package com.example.life_assistant

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import io.flutter.FlutterInjector
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel

/** A single, network-constrained owner of the Dart/MySQL upload queue. */
class SleepUploadJob : JobService() {
    companion object {
        private const val ID = 92
        private const val TIMEOUT_MS = 180_000L

        /** Called only on the sleep worker, after committing the local session. */
        fun enqueueIfNeeded(context: Context) {
            val app = context.applicationContext
            // A failed scheduling attempt leaves every revision pending for the next resume.
            runCatching { if (SleepStore(app).hasPending()) enqueue(app) }
        }

        private fun enqueue(app: Context) {
            val scheduler = app.getSystemService(JobScheduler::class.java)
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(JobInfo.Builder(ID, ComponentName(app, SleepUploadJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setBackoffCriteria(60_000L, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build())
        }
    }

    private val store by lazy { SleepStore(applicationContext) }
    private val main get() = SleepWorker.main
    private var active: JobParameters? = null
    private var engine: FlutterEngine? = null
    private var channel: MethodChannel? = null
    private val timeout = Runnable { active?.let { complete(it, retry = true) } }

    override fun onStartJob(params: JobParameters): Boolean {
        active = params
        main.postDelayed(timeout, TIMEOUT_MS)
        SleepWorker.io.post {
            val pending = runCatching { store.hasPending() }
            main.post resume@{
                if (active !== params) return@resume
                when {
                    pending.isFailure || SleepMonitorService.monitoring -> complete(params, retry = true)
                    !pending.getOrThrow() -> complete(params, retry = false)
                    else -> launch(params)
                }
            }
        }
        return true
    }

    private fun launch(params: JobParameters) {
        try {
            // No Activity, UI plugins, or access to the settings/permission channel.
            val flutter = FlutterEngine(applicationContext, null, false)
            engine = flutter
            val methods = MethodChannel(flutter.dartExecutor.binaryMessenger, "life_assistant/sleep")
            channel = methods
            methods.setMethodCallHandler { call, result ->
                when (call.method) {
                    "pending" -> sleepRead(result) { store.pending() }
                    "ack" -> sleepRead(result) {
                        store.ack(requireNotNull(call.argument<String>("id")),
                            requireNotNull(call.argument<Int>("revision")))
                        null
                    }
                    "uploadFinished" -> {
                        val success = call.argument<Boolean>("success") == true
                        result.success(null)
                        // A feedback edit may have raced the last pending() query.
                        SleepWorker.io.post {
                            val retry = !success || runCatching { store.hasPending() }.getOrDefault(true)
                            main.post { complete(params, retry) }
                        }
                    }
                    else -> result.notImplemented()
                }
            }
            val bundle = FlutterInjector.instance().flutterLoader().findAppBundlePath()
            flutter.dartExecutor.executeDartEntrypoint(DartExecutor.DartEntrypoint(bundle, "sleepUpload"))
        } catch (_: Exception) { complete(params, retry = true) }
    }

    private fun complete(params: JobParameters, retry: Boolean) {
        if (active !== params) return
        release()
        jobFinished(params, retry)
    }

    private fun release() {
        active = null
        main.removeCallbacks(timeout)
        channel?.setMethodCallHandler(null)
        channel = null
        engine?.destroy()
        engine = null
    }

    override fun onStopJob(params: JobParameters): Boolean {
        release()
        return true
    }

    override fun onDestroy() {
        release()
        super.onDestroy()
    }
}
