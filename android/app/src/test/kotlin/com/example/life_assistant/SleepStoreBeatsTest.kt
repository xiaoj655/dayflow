package com.example.life_assistant

import android.hardware.Sensor
import org.junit.Assert.*
import org.junit.Test

class SleepStoreBeatsTest {
    private val epochs = List(10) { SleepEpoch(it * EPOCH_MS, 0.01, 0.01, 0.03,
        60.0, 0.0, true, 300, 1) }

    private fun peaks(low: Int = -1, skip: Int = -1, artifact: Int = -1, shift: Long = 10_250_000L) =
        SleepStoreBeats().apply {
            repeat(300) { i ->
                if (i != skip) {
                    val ns = i * 1_000_000_000L + (i % 2) * shift + if (i == artifact) 300_000_000L else 0L
                    peak((ns / 1_000_000).toInt(), ns, if (i == low) 0.5f else 0.95f)
                }
            }
        }

    @Test fun truePeakTimesSupplyIntervalsWithoutExposingPrivateWindowData() {
        val data = SleepStoreEpochs(0)
        data.add(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT, 0, 0, 3, 1f, 0f, 0f)
        repeat(3000) { i -> data.add(Sensor.TYPE_ACCELEROMETER, i * 100, 0, 3, 0f, 0f, 9.81f) }
        repeat(10) { i -> data.add(Sensor.TYPE_HEART_RATE, i * 30_000, 0, 3, 60f, 0f, 0f) }
        assertNull(data.epochs(300_000, true).first().rmssd5MinMs)
        repeat(300) { i ->
            val ns = i * 1_000_000_000L + (i % 2) * 10_250_000L
            data.add(Sensor.TYPE_HEART_BEAT, (ns / 1_000_000).toInt(), 50_000_000, 3, 0.99f, 0f, 0f, ns)
        }
        val first = data.epochs(300_000, true).first()
        assertEquals(20.5, first.rmssd5MinMs!!, 1e-8)
        assertEquals(20.5, first.localMap()["rmssd5MinMs"])
        assertFalse(first.toMap().containsKey("rmssd5MinMs"))
    }

    @Test fun rejectsMissingOrQuestionableBeatsAndInsufficientIndependentSignals() {
        for (invalid in listOf(peaks(low = 11), peaks(skip = 100), peaks(artifact = 12), peaks(shift = 0))) {
            assertNull(invalid.value(epochs, 0))
        }
        val first = epochs.first()
        for (bad in listOf(first.copy(hr = 90.0), first.copy(hrCount = 0), first.copy(worn = null),
            first.copy(worn = false), first.copy(accCount = 100))) {
            assertNull(peaks().value(listOf(bad) + epochs.drop(1), 0))
        }
    }

    @Test fun medianIncludesOnlyGroupsEntirelyInsideMainSleepAndDoesNotAlterRating() {
        val series = List(50) { i -> epochs[i % 10].copy(startMs = i * EPOCH_MS,
            rmssd5MinMs = if (i % 10 == 0) 10.0 + i else null) }
        val data = mapOf("sleepStart" to EPOCH_MS, "wakeAt" to 50 * EPOCH_MS,
            "stages" to List(50) { when (it) { 15 -> "wake"; 21 -> "unknown"; else -> "light" } },
            "recovery" to mapOf("level" to "building"))
        val output = withSleepRmssd(series, data)["recovery"] as Map<*, *>
        assertEquals(45.0, output["rmssdMs"])
        assertEquals(2, output["rmssdWindows"])
        assertEquals("building", output["level"])
        assertEquals(data, withSleepRmssd(epochs, data))
    }
}
