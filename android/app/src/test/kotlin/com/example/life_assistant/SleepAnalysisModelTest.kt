package com.example.life_assistant

import android.content.Context
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SleepAnalysisModelTest {
    private val context: Context get() = RuntimeEnvironment.getApplication()

    @Test fun binaryForestMatchesPythonExport() {
        val forest = checkNotNull(SleepForest.load(context.assets, "wake", listOf("wake", "sleep")))
        val sample = floatArrayOf(.003f, .02f, 1.25f, -2f, .003f, .005f, .006f, -2.5f, 1.7f, 2.8f)
        assertArrayEquals(doubleArrayOf(.26320766, .73679234), forest.predict(sample), 1e-6)
    }

    @Test fun stageForestMatchesPythonAndAbstainsWhenConfidenceIsLow() {
        val labels = listOf("wake", "light", "deep", "rem")
        val forest = checkNotNull(SleepForest.load(context.assets, "stages", labels))
        val sample = floatArrayOf(.003f, .02f, 1.25f, -2f, .003f, .005f, .006f, -2.5f, 1.7f, 2.8f)
        val votes = forest.predict(sample)
        assertArrayEquals(doubleArrayOf(.16026108, .44088852, .0448691, .35398129), votes, 1e-6)
        assertEquals(1, sleepStageIndex(votes))
        assertEquals(3, sleepStageIndex(doubleArrayOf(.2, .2, .2, .4)))
        assertNull(sleepStageIndex(doubleArrayOf(.25, .35, .15, .25)))
        assertNull(sleepStageIndex(doubleArrayOf(.60, .15, .15, .10)))
    }

    @Test fun offlineInferenceStopsOnlyWithSustainedObservedMorningWake() {
        val analysis = SleepAnalysis(context)
        val start = Instant.parse("2026-01-01T19:00:00Z").toEpochMilli()
        val epochs = List(480) { i ->
            val motion = if (i in 60 until 400) .002 else .1
            SleepEpoch(start + i * EPOCH_MS, motion, motion, 3 * motion, 60.0, 0.0, true, 300, 1)
        }
        val now = start + epochs.size * EPOCH_MS
        val result = analysis.analyze(epochs, emptyList())
        assertEquals(true, result["valid"])
        assertEquals("deep", (result["stages"] as List<*>)[200])
        assertEquals("wake", (result["stages"] as List<*>).last())
        assertEquals(epochs.size, (result["confidence"] as List<*>).size)
        assertTrue(analysis.shouldStop(epochs, now))
        val gap = epochs.toMutableList().apply { set(450, get(450).copy(worn = false)) }
        assertFalse(analysis.shouldStop(gap, now))
        val interrupted = analysis.analyze(gap, emptyList())
        assertEquals("unknown", (interrupted["stages"] as List<*>)[450])
        assertNull((interrupted["confidence"] as List<*>)[450])
        assertFalse(analysis.shouldStop(epochs.map { it.copy(accStd = .1, accMax = .3) }, now))
    }
}
