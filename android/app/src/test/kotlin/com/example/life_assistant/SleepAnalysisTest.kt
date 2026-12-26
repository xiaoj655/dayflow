package com.example.life_assistant

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SleepAnalysisTest {
    private val start = Instant.parse("2026-01-01T20:30:00Z").toEpochMilli() // 04:30 in Shanghai
    private fun epoch(i: Int) = SleepEpoch(start + i * EPOCH_MS, 0.001, 0.002, 0.006,
        60.0, null, null, 300, 1)

    @Test fun windowsUseTimeAndOmitUnreliableSamples() {
        val input = SleepFeatures(listOf(
            epoch(0), epoch(1).copy(worn = false, hr = 120.0),
            epoch(2).copy(hr = 64.0, hrCount = 0, accStd = 0.004),
            epoch(3).copy(accCount = 149), epoch(4).copy(hr = null),
            epoch(5).copy(hr = Double.NaN), epoch(31).copy(hr = 100.0)
        ))
        assertArrayEquals(floatArrayOf(0.002f, 0.006f, 0f, -4f, 0.002f, 0.003f, 0.003f,
            -2f, 2f, 2f), input.at(0), 0.000001f)
        for (i in listOf(1, 3, 4, 5)) assertNull(input.at(i))
        assertNotNull(input.at(2))
        assertNull(SleepFeatures(listOf(epoch(0).copy(worn = false))).at(0))
    }

    @Test fun windowNeedsTenMinutesInFifteenWithoutBridgingTimeGaps() {
        val stages = List(30) { if (it >= 10) "sleep" else "wake" }
        val epochs = List(30, ::epoch)
        val night = summarizeSleep(epochs, stages)
        assertEquals(epoch(10).startMs, night["sleepStart"])
        assertEquals(epoch(30).startMs, night["wakeAt"])
        assertEquals(false, night["valid"])
        assertNull(summarizeSleep(epochs, stages.dropLast(1) + "wake")["sleepStart"])
        assertNull(summarizeSleep(epochs.dropLast(1) + epoch(31), stages)["sleepStart"])
        assertNull(summarizeSleep(emptyList(), emptyList())["wakeAt"])
    }

    @Test fun isolatedVotesAndUnknownDataDoNotInflateSleepOrWakeDuration() {
        val stages = List(300) { i -> when (i) {
            0, 299 -> "sleep"
            in 40..99 -> "light"
            in 100..109 -> "unknown"
            in 120..179 -> "deep"
            in 180..239 -> "rem"
            else -> "wake"
        } }
        val epochs = List(300) { i -> epoch(i).copy(hr = if (i < 150) 60.0 else 68.0) }
        val night = summarizeSleep(epochs, stages)
        assertEquals(epoch(40).startMs, night["sleepStart"])
        assertEquals(epoch(240).startMs, night["wakeAt"])
        assertEquals(5400, night["sleepSeconds"])
        assertEquals(300, night["awakeSeconds"])
        assertEquals(64.0, night["nightHr"])
        assertEquals(true, night["valid"])
    }

    @Test fun censoredOrFragmentaryNightsDoNotFeedRecovery() {
        val stages = List(300) { if (it in 100..139) "unknown" else "sleep" }
        val epochs = List(300, ::epoch)
        assertEquals(false, summarizeSleep(epochs, List(300) { "sleep" })["valid"])
        assertEquals(false, summarizeSleep(epochs, listOf("wake") + stages.subList(1, 299) + "wake")["valid"])
        val tailGap = listOf("wake") + List(240) { "sleep" } + List(58) { "unknown" } + "wake"
        assertEquals(false, summarizeSleep(epochs, tailGap)["valid"])
        assertEquals(false, summarizeSleep(epochs, tailGap.reversed())["valid"])
        assertNull(summarizeSleep(epochs, List(300) { "unknown" })["nightHr"])
    }

    @Test fun morningRequiresThirtyFreshMinutesAfterSixInShanghai() {
        val epochs = List(240, ::epoch)
        val now = epoch(240).startMs
        assertTrue(canEndNight(epochs, now))
        assertFalse(canEndNight(epochs, now + 61_000L))
        assertFalse(canEndNight(epochs, now - 1L))
        assertFalse(canEndNight(List(240) { epoch(it - 1) }, now - EPOCH_MS))
    }
}
