package com.example.life_assistant

import java.time.Instant
import java.time.LocalDate
import kotlin.math.roundToInt

private data class RecoveryNight(
    val date: LocalDate,
    val onset: Double,
    val sleep: Double,
    val awake: Double,
    val heartRate: Double,
)

private fun Map<String, Any?>.night(): RecoveryNight? {
    if (get("valid") != true) return null
    val wake = (get("wakeAt") as? Number)?.toLong() ?: return null
    val sleepStart = (get("sleepStart") as? Number)?.toLong() ?: return null
    val sleep = (get("sleepSeconds") as? Number)?.toDouble() ?: return null
    val awake = (get("awakeSeconds") as? Number)?.toDouble() ?: return null
    val hr = (get("nightHr") as? Number)?.toDouble() ?: return null
    if (sleepStart >= wake || sleep <= 0 || awake < 0 || !hr.isFinite() || hr <= 0) return null
    // Center nighttime clock values around midnight, so 23:55 and 00:05 are ten minutes apart.
    val minute = Instant.ofEpochMilli(sleepStart).atZone(sleepZone).toLocalTime().toSecondOfDay() / 60.0
    return RecoveryNight(Instant.ofEpochMilli(wake).atZone(sleepZone).toLocalDate(),
        if (minute >= 720) minute - 1440 else minute, sleep, awake, hr)
}

/** Linear interpolation at (N-1) * q. Strict thresholds avoid flagging tied values. */
private fun List<Double>.quantile(q: Double): Double {
    val x = (size - 1) * q
    val lo = x.toInt()
    return this[lo] + (this[lo + 1] - this[lo]) * (x - lo)
}

/** Descriptive comparison against previous valid nights only, not a medical score. */
internal fun sleepRecovery(
    summary: Map<String, Any?>,
    history: List<Map<String, Any?>>,
    endMs: Long,
): Map<String, Any?> {
    val current = summary.night()
    val asOf = (summary["wakeAt"] as? Number)?.toLong() ?: endMs
    val today = Instant.ofEpochMilli(asOf).atZone(sleepZone).toLocalDate()
    val earliest = today.minusDays(28)
    val prior = history.mapNotNull { it.night() }
        .filter { it.date >= earliest && it.date < today }
        .groupBy { it.date }.values.map { day -> day.maxBy { it.sleep } }
    val result = mutableMapOf<String, Any?>(
        "level" to if (current == null) "insufficient" else "building",
        "baselineNights" to prior.size, "sleepDeltaSeconds" to null, "awakeDeltaSeconds" to null,
        "hrDelta" to null, "onsetDeltaMinutes" to null, "flags" to emptyList<String>()
    )
    if (current == null || prior.size < 14) return result

    val sleep = prior.map { it.sleep }.sorted()
    val hr = prior.map { it.heartRate }.sorted()
    val awake = prior.map { it.awake }.sorted()
    val flags = buildList {
        if (current.sleep < sleep.quantile(.25)) add("short")
        if (current.heartRate > hr.quantile(.75)) add("high_hr")
        if (current.awake > awake.quantile(.75)) add("awake")
    }
    result["flags"] = flags
    result["level"] = when (flags.size) {
        0 -> "stable"
        1 -> "watch"
        else -> "low"
    }
    result["sleepDeltaSeconds"] = (current.sleep - sleep.quantile(.5)).roundToInt()
    result["awakeDeltaSeconds"] = (current.awake - awake.quantile(.5)).roundToInt()
    result["hrDelta"] = current.heartRate - hr.quantile(.5)
    result["onsetDeltaMinutes"] = (current.onset - prior.map { it.onset }.median()).roundToInt()
    return result
}
