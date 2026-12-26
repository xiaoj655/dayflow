package com.example.life_assistant

import android.hardware.Sensor
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

internal const val EPOCH_MS = 30_000L

/** Values sent for inference and long-term storage. A held heart rate has hrCount == 0. */
data class SleepEpoch(
    val startMs: Long,
    val accMean: Double?,
    val accStd: Double?,
    val accMax: Double?,
    val hr: Double?,
    val hrStd: Double?,
    val worn: Boolean?,
    val accCount: Int,
    val hrCount: Int,
    val rmssd5MinMs: Double? = null, // Local only, on the first epoch of each qualified group.
) {
    fun localMap() = if (rmssd5MinMs == null) toMap() else toMap() + ("rmssd5MinMs" to rmssd5MinMs)
    fun toMap(): Map<String, Any?> = mapOf(
        "startMs" to startMs, "accMean" to accMean, "accStd" to accStd,
        "accMax" to accMax, "hr" to hr, "hrStd" to hrStd,
        "worn" to worn, "accCount" to accCount, "hrCount" to hrCount,
    )
}

private class Moments {
    var count = 0
    var mean = 0.0
    private var m2 = 0.0
    var max = 0.0
    val std get() = if (count > 0) sqrt(m2 / count) else null

    fun add(value: Double) {
        val delta = value - mean
        mean += delta / ++count
        m2 += delta * (value - mean)
        max = maxOf(max, value)
    }
}

private class Bucket {
    val acc = Moments()
    val hr = Moments()
    var seconds = 0 // 30-bit mask prevents bursts from filling previously missing seconds.
    var lastHr: Double? = null
    var hrTime = -1
    var wearSignal: Boolean? = null
    var lostContact = false
}

/** Android guarantees ordering per sensor only. Join independent FIFO batches by sample time. */
internal class SleepStoreEpochs(val startMs: Long) {
    private val beats = SleepStoreBeats()
    private val buckets = mutableMapOf<Int, Bucket>()
    private var lastAccMs = 0
    private var longestGapMs = 0
    private var maxDelayMs = 0L
    var lastSampleMs = 0
        private set

    fun add(type: Int, ms: Int, delayNs: Long, accuracy: Int, x: Float, y: Float, z: Float, sampleNs: Long = -1L) {
        val bucket = buckets.getOrPut(ms / EPOCH_MS.toInt()) { Bucket() }
        maxDelayMs = maxOf(maxDelayMs, delayNs / 1_000_000L)
        lastSampleMs = maxOf(lastSampleMs, ms)
        when (type) {
            Sensor.TYPE_HEART_BEAT -> beats.peak(ms, sampleNs,
                if (accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) 0f else x)
            Sensor.TYPE_ACCELEROMETER -> {
                val norm = sqrt(x.toDouble() * x + y.toDouble() * y + z.toDouble() * z)
                if (!norm.isFinite() || norm == 0.0) return
                bucket.acc.add(abs(norm / SensorManager.GRAVITY_EARTH - 1.0))
                bucket.seconds = bucket.seconds or (1 shl (ms / 1000 % 30))
                longestGapMs = maxOf(longestGapMs, ms - lastAccMs)
                lastAccMs = maxOf(lastAccMs, ms)
            }
            Sensor.TYPE_HEART_RATE -> {
                if (accuracy == SensorManager.SENSOR_STATUS_NO_CONTACT) bucket.lostContact = true
                bucket.hrTime = ms
                bucket.lastHr = if (accuracy > SensorManager.SENSOR_STATUS_UNRELIABLE && x.isFinite() && x > 0) {
                    x.toDouble().also(bucket.hr::add)
                } else null
            }
            Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT -> {
                bucket.wearSignal = x == 1f
                if (x != 1f) bucket.lostContact = true
            }
        }
    }

    /** Emit complete windows only. Gaps remain on the time axis, with explicit null measurements. */
    fun epochs(endMs: Long, includeBeats: Boolean = false): List<SleepEpoch> {
        var worn: Boolean? = null
        var heldHr: Double? = null
        var hrTime = -1
        val result = MutableList(((endMs - startMs) / EPOCH_MS).coerceIn(0, 2880).toInt()) { i ->
            val bucket = buckets[i]
            val start = i * EPOCH_MS
            val off = bucket?.lostContact == true || (worn == false && bucket?.wearSignal != true)
            bucket?.wearSignal?.let { worn = it }
            if (bucket != null && bucket.hrTime >= 0) {
                heldHr = bucket.lastHr
                hrTime = bucket.hrTime
            }
            if (off || start + EPOCH_MS - hrTime > 90_000L) heldHr = null
            val acc = bucket?.acc?.takeIf { it.count > 0 }
            val hr = bucket?.hr?.takeIf { it.count > 0 && !off }
            SleepEpoch(startMs + start, acc?.mean, acc?.std, acc?.max,
                hr?.mean ?: heldHr, hr?.std ?: heldHr?.let { 0.0 }, if (off) false else worn,
                acc?.count ?: 0, hr?.count ?: 0)
        }
        if (includeBeats) for (group in 0 until result.size / 10) {
            val value = beats.value(result, group) ?: continue
            result[group * 10] = result[group * 10].copy(rmssd5MinMs = value)
        }
        return result
    }

    fun diagnostics(endMs: Long, epochs: List<SleepEpoch>): Map<String, Any> {
        val duration = (endMs - startMs).coerceAtLeast(0L)
        val seconds = buckets.values.sumOf { it.seconds.countOneBits() }
        return mapOf(
            "accCount" to buckets.values.sumOf { it.acc.count },
            "hrCount" to buckets.values.sumOf { it.hr.count },
            "coveragePct" to (100.0 * seconds / maxOf(1L, (duration + 999) / 1000)).coerceAtMost(100.0),
            "hrCoveragePct" to 100.0 * epochs.count { it.hr != null } / maxOf(1, epochs.size),
            "maxGapSec" to maxOf(longestGapMs.toLong(), duration - lastAccMs) / 1000.0,
            "maxDelaySec" to maxDelayMs / 1000.0,
        )
    }
}
