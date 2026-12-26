package com.example.life_assistant

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.Context
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepUploadJobTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val jobs get() = app.getSystemService(JobScheduler::class.java)
    private val start = Instant.parse("2026-12-01T15:00:00Z").toEpochMilli()
    private val store get() = SleepStore(app)

    @Before fun prepare() {
        File(app.noBackupFilesDir, "sleep").deleteRecursively()
        app.getSharedPreferences("dayflow_sleep_monitor", Context.MODE_PRIVATE).edit().clear().commit()
        jobs.cancelAll()
    }

    @Test fun onlyCompletedUnsyncedRevisionsScheduleOnePersistentJob() {
        SleepUploadJob.enqueueIfNeeded(app)
        assertTrue(jobs.allPendingJobs.isEmpty())
        store.start(start, 90)
        SleepUploadJob.enqueueIfNeeded(app)
        assertTrue(jobs.allPendingJobs.isEmpty())
        store.finish(start + 60_000L, 89, "scheduled")
        repeat(2) { SleepUploadJob.enqueueIfNeeded(app) }
        val job = jobs.allPendingJobs.single()
        assertEquals(SleepUploadJob::class.java.name, job.service.className)
        assertTrue(job.isPersisted)
        assertEquals(JobInfo.NETWORK_TYPE_ANY, job.networkType)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, job.backoffPolicy)
        assertEquals(60_000L, job.initialBackoffMillis)
        val pending = store.pending()!!
        store.ack(pending["id"] as String, pending["revision"] as Int)
        jobs.cancel(job.id)
        SleepUploadJob.enqueueIfNeeded(app)
        assertTrue(jobs.allPendingJobs.isEmpty())
    }

    @Test fun nextWindowFinalizesAndSchedulesInterruptedNightEvenIfLessThanADayOld() {
        val next = start + 86_400_000L
        val window = SleepWindow(1380, 1410)
        val monitor = SleepMonitor(app) { next }
        val original = window.bounds(start)
        store.start(start + 60_000L, 85)
        monitor.setDeadline(original.end)
        monitor.expirePreviousWindow(original)
        assertNull(store.pending())
        monitor.expirePreviousWindow(window.bounds(next))
        val pending = store.pending()!!
        assertEquals(original.end, pending["endedAt"])
        assertEquals("interrupted", pending["reason"])
        assertEquals(1, jobs.allPendingJobs.size)
    }
}
