package com.example.life_assistant

import android.content.Context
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
}
