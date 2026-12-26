package com.example.life_assistant

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class SleepAnalysisRecoveryTest {
    private val today = Instant.parse("2026-03-16T00:00:00Z").toEpochMilli()
    private fun night(ago: Int, sleep: Int = 28_800, awake: Int = 900, hr: Double = 60.0,
                      onset: Int = -15, valid: Boolean = true): Map<String, Any?> {
        val wake = today - ago * 86_400_000L
        return mapOf("sleepStart" to wake - 8 * 3_600_000 + onset * 60_000,
            "wakeAt" to wake, "sleepSeconds" to sleep, "awakeSeconds" to awake,
            "nightHr" to hr, "valid" to valid)
    }

    @Test fun onlyPreviousDistinctValidWakeDatesInLast28DaysCount() {
        val history = (1..13).map { night(it) } + listOf(night(1), night(0), night(-1), night(29),
            night(20, valid = false), night(21) - "nightHr")
        val building = sleepRecovery(night(0), history, today)
        assertEquals(13, building["baselineNights"])
        assertEquals("building", building["level"])
        assertNull(building["hrDelta"])
        val enough = history + night(28)
        assertEquals("stable", sleepRecovery(night(0), enough, today)["level"])
        assertEquals("insufficient", sleepRecovery(emptyMap(), enough, today)["level"])
        assertEquals("insufficient", sleepRecovery(night(0, valid = false), enough, today)["level"])
    }

    @Test fun nocturnalDeltasTreatMidnightAsContinuousAndFlagsAreIndependent() {
        val history = (1..14).flatMap { listOf(night(it, sleep = 10_000), night(it)) }
        val one = sleepRecovery(night(0, hr = 61.0, onset = 5), history, today)
        assertEquals(14, one["baselineNights"])
        assertEquals("watch", one["level"])
        assertEquals(listOf("high_hr"), one["flags"])
        assertEquals(20, one["onsetDeltaMinutes"])
        assertEquals(1.0, one["hrDelta"])
        val all = sleepRecovery(night(0, sleep = 27_000, awake = 930, hr = 65.0), history, today)
        assertEquals("low", all["level"])
        assertEquals(listOf("short", "high_hr", "awake"), all["flags"])
        assertEquals(-1800, all["sleepDeltaSeconds"])
        assertEquals(30, all["awakeDeltaSeconds"])
    }

    @Test fun comparisonsUseQuartilesAndStrictThresholds() {
        val history = (0..13).map { night(it + 1, hr = 50.0 + it) }
        assertEquals("stable", sleepRecovery(night(0, hr = 59.75), history, today)["level"])
        assertEquals("watch", sleepRecovery(night(0, hr = 59.76), history, today)["level"])
    }
}
