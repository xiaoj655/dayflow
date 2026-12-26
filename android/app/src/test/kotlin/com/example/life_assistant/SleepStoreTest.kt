package com.example.life_assistant

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.hardware.Sensor
import android.hardware.SensorManager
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
class SleepStoreTest {
    private val start = Instant.parse("2026-12-01T15:00:00Z").toEpochMilli()
    private val g = SensorManager.GRAVITY_EARTH
    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val directory get() = File(context.noBackupFilesDir, "sleep")
    private fun store() = SleepStore(context, { start + 60_000L }, { 0L })

    @Before fun prepare() {
        directory.deleteRecursively()
    }

    @Test fun delayedSensorBatchesUseSampleTimeAndPopulationStatistics() {
        val data = SleepStoreEpochs(start)
        data.add(Sensor.TYPE_ACCELEROMETER, 100, 10_000_000_000L, 3, 0f, 0f, g)
        data.add(Sensor.TYPE_ACCELEROMETER, 10_100, 0, 3, 0f, 2 * g, 0f)
        data.add(Sensor.TYPE_ACCELEROMETER, 60_100, 0, 3, 0f, g, 0f)
        data.add(Sensor.TYPE_HEART_RATE, 300, 70_000_000_000L, 3, 62f, 0f, 0f)
        data.add(Sensor.TYPE_HEART_RATE, 1_300, 69_000_000_000L, 3, 60f, 0f, 0f)
        val epochs = data.epochs(start + 125_000)
        assertEquals(4, epochs.size)
        val first = epochs.first()
        assertEquals(start, first.startMs)
        assertEquals(0.5, first.accMean!!, 1e-6)
        assertEquals(0.5, first.accStd!!, 1e-6)
        assertEquals(1.0, first.accMax!!, 1e-6)
        assertEquals(61.0, first.hr!!, 0.0)
        assertEquals(1.0, first.hrStd!!, 0.0)
        assertNull(epochs[1].accMean)
        assertEquals(60.0, epochs[2].hr!!, 0.0)
        assertEquals(0, epochs[2].hrCount)
        assertNull(epochs[3].hr)
        val status = data.diagnostics(start + 120_000L, epochs)
        assertEquals(70.0, status["maxDelaySec"])
        assertEquals(59.9, status["maxGapSec"])
        assertEquals(75.0, status["hrCoveragePct"])
        assertEquals(2.5, status["coveragePct"])
    }

    @Test fun offWristAndUnreliableHeartRateCancelHeldValue() {
        val data = SleepStoreEpochs(start)
        fun hr(ms: Int, status: Int) = data.add(Sensor.TYPE_HEART_RATE, ms, 0, status, 65f, 0f, 0f)
        hr(0, 3)
        hr(30_000, SensorManager.SENSOR_STATUS_UNRELIABLE)
        hr(60_000, SensorManager.SENSOR_STATUS_NO_CONTACT)
        hr(90_000, 3)
        data.add(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, 95_000, 0, 3, 0f, 0f, 0f)
        data.add(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, 150_000, 0, 3, 1f, 0f, 0f)
        val epochs = data.epochs(start + 180_000)
        assertNull(epochs[0].worn)
        assertEquals(65.0, epochs[0].hr)
        assertTrue(epochs.drop(1).all { it.hr == null })
        assertTrue(epochs.slice(2..4).all { it.worn == false })
        assertEquals(true, epochs[5].worn)
    }

    @Test fun crashReplayDropsOnlyIncompleteRawFrame() {
        val file = File(context.cacheDir, "replay.raw")
        file.delete()
        val raw = SleepStoreRaw(file)
        raw.write(Sensor.TYPE_ACCELEROMETER, 0, 0, 0, 3, 0f, 0f, g)
        raw.write(Sensor.TYPE_HEART_RATE, 200, 200_000_000, 300_000_000, 3, 64f, 0f, 0f)
        raw.flush()
        val size = file.length()
        file.appendBytes(byteArrayOf(0, 0, 0, 120, 1, 2))
        val data = SleepStoreEpochs(start)
        SleepStoreRaw(file).restore(data)
        assertEquals(size, file.length())
        val epoch = data.epochs(start + EPOCH_MS).single()
        assertEquals(1, epoch.accCount)
        assertEquals(64.0, epoch.hr)
    }

    @Test fun independentChannelAndServiceShareSessionAndRetainSummaryAfterCleanup() {
        assertTrue(store().status().isEmpty())
        store().start(start, 80)
        store().start(start + 100L, 40)
        val live = store()
        repeat(60) { index ->
            val t = index * 1_000_000_000L
            live.sample(Sensor.TYPE_ACCELEROMETER, t, t, 3, floatArrayOf(0f, g, 0f))
        }
        val current = store().status()
        assertEquals(80, current["batteryStart"])
        assertEquals(60, current["accCount"])
        assertEquals(100.0, current["coveragePct"])
        assertNull(current["endedAt"])
        val end = start + 60_000L
        store().finish(end, 76, "scheduled")
        store().finish(end + 1_000L, -1, "interrupted")
        val finished = store().status()
        assertEquals(76, finished["batteryEnd"])
        assertEquals(end, finished["endedAt"])
        assertEquals("scheduled", finished["reason"])
        assertEquals(current["id"], finished["id"])
        val expiry = end + 7 * 86_400_000L
        assertTrue(store().cleanup(expiry - 1))
        assertFalse(store().cleanup(expiry))
        assertEquals(finished, store().status())
    }

    @Test fun replayAfterUpgradeUsesOnlyStoredFeaturesAndRejectsLateAcknowledgement() {
        val source = store()
        assertFalse(source.hasPending())
        source.start(start, 92)
        source.sample(Sensor.TYPE_HEART_RATE, 0, 0, 3, floatArrayOf(63f))
        source.sample(Sensor.TYPE_ACCELEROMETER, 0, 0, 3, floatArrayOf(0f, 0f, g))
        assertNull(source.pending())
        assertFalse(source.shouldStop(start + EPOCH_MS))
        source.finish(start + 2 * EPOCH_MS, 91, "scheduled")
        assertFalse(source.cleanup(start + 8 * 86_400_000L))
        val night = store().pending()!!
        val id = night["id"] as String
        val firstRevision = night["revision"] as Int
        val windows = night["epochs"] as List<*>
        assertEquals(2, windows.size)
        assertEquals(63.0, (windows[0] as Map<*, *>)["hr"])
        assertNull((windows[1] as Map<*, *>)["accMean"])
        assertEquals(listOf("unknown", "unknown"), night["stages"])
        assertEquals(listOf(null, null), night["confidence"])
        assertFalse(night.containsKey("raw"))
        store().ack(id, firstRevision)
        assertNull(store().pending())
        assertFalse(store().hasPending())
        // Simulate upgrading from an earlier release after its raw samples expired.
        SQLiteDatabase.openOrCreateDatabase(File(directory, "nights.db"), null).use {
            it.execSQL("UPDATE nights SET analysis_version=0")
        }
        assertTrue(store().hasPending())
        val recalculated = store().pending()!!
        assertEquals(windows, recalculated["epochs"])
        val revision = recalculated["revision"] as Int
        assertTrue(revision > firstRevision)
        store().ack(id, firstRevision)
        assertTrue(store().hasPending())
        store().ack(id, revision)
        assertFalse(store().hasPending())
        val history = store().history().single()
        assertEquals(id, history["id"])
        assertTrue(listOf("stages", "confidence", "epochs").none { history.containsKey(it) })
        val detail = store().detail(id)!!
        assertEquals(night["stages"], detail["stages"])
        assertEquals(night["confidence"], detail["confidence"])
        assertFalse(detail.containsKey("epochs"))
        assertNull(store().detail("unknown"))
    }

    @Test fun feedbackSurvivesReanalysisAndAnEarlierUploadCannotAcknowledgeIt() {
        fun feedback(night: Map<String, Any?>) = (night["recovery"] as Map<*, *>)["mismatch"]
        store().start(start, 90)
        store().finish(start + 60_000L, 89, "scheduled")
        val original = store().pending()!!
        val id = original["id"] as String
        assertEquals(false, feedback(original))
        store().setMismatch(id, true)
        store().ack(id, original["revision"] as Int)
        assertEquals(true, feedback(store().pending()!!))
        SQLiteDatabase.openOrCreateDatabase(File(directory, "nights.db"), null).use {
            it.execSQL("UPDATE nights SET analysis_version=0")
        }
        val updated = store().pending()!!
        assertEquals(true, feedback(updated))
        assertEquals(true, feedback(store().history().single()))
        assertEquals(true, feedback(store().detail(id)!!))
        store().ack(id, updated["revision"] as Int)
        store().setMismatch(id, true)
        assertFalse(store().hasPending())
        store().setMismatch(id, false)
        assertEquals(false, feedback(store().pending()!!))
    }

    @Test fun firstAnalysisMigratesAnUnmodifiedCaptureOnlyDatabase() {
        directory.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(File(directory, "nights.db"), null).use {
            it.execSQL("""CREATE TABLE nights (
                id TEXT PRIMARY KEY, started INTEGER NOT NULL, ended INTEGER,
                battery INTEGER NOT NULL, summary TEXT, epochs BLOB,
                analysis_version INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                mismatch INTEGER NOT NULL DEFAULT 0, revision INTEGER NOT NULL DEFAULT 0
            )""")
            val metadata = """{"id":"legacy","startedAt":$start,"endedAt":${start + EPOCH_MS}}"""
            val data = """[{"startMs":$start,"accCount":0,"hrCount":0}]""".toByteArray().gzip()
            it.execSQL("INSERT INTO nights(id,started,ended,battery,summary,epochs) VALUES('legacy',?,?,80,?,?)",
                arrayOf<Any>(start, start + EPOCH_MS, metadata, data))
        }
        val record = store().pending()!!
        assertEquals("legacy", record["id"])
        assertEquals(listOf("unknown"), record["stages"])
        assertEquals(1, store().history().size)
    }
}
