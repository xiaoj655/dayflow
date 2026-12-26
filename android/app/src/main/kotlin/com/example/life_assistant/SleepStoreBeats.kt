package com.example.life_assistant

import kotlin.math.abs
import kotlin.math.sqrt

private const val BLOCK_MS = 300_000
private const val BLOCK_EPOCHS = 10

/** Non-overlapping five-minute groups. Reject the entire group instead of editing intervals. */
internal class SleepStoreBeats {
    private val groups = mutableMapOf<Int, Group>()

    fun peak(ms: Int, ns: Long, confidence: Float) {
        groups.getOrPut(ms / BLOCK_MS) { Group() }.add(ms % BLOCK_MS, ns, confidence)
    }

    fun value(epochs: List<SleepEpoch>, index: Int): Double? = groups[index]?.value(epochs, index)

    private class Group {
        private var valid = true
        private var firstNs = 0L
        private var lastNs = 0L
        private var lastMs = 0
        private var lastInterval = 0.0
        private var squared = 0.0
        private var count = 0
        private val counts = IntArray(BLOCK_EPOCHS)

        fun add(ms: Int, ns: Long, confidence: Float) {
            if (!valid) return
            if (confidence !in 0.9f..1f || ns < 0 || (count == 0 && ms > 1500)) {
                valid = false
                return
            }
            if (count == 0) firstNs = ns else {
                val interval = (ns - lastNs) / 1_000_000.0
                val delta = interval - lastInterval
                if (interval !in 400.0..1500.0 || (count >= 2 && abs(delta) > lastInterval * 0.2)) {
                    valid = false
                    return
                }
                if (count >= 2) squared += delta * delta
                lastInterval = interval
            }
            counts[ms / EPOCH_MS.toInt()]++
            count++
            lastNs = ns
            lastMs = ms
        }

        fun value(epochs: List<SleepEpoch>, index: Int): Double? {
            if (!valid || squared <= 0.0 || lastMs < BLOCK_MS - 1500 || lastNs - firstNs < 297_000_000_000L) return null
            for (i in counts.indices) {
                val epoch = epochs[index * BLOCK_EPOCHS + i]
                val hr = epoch.hr ?: return null
                // Independently measured BPM only checks agreement. It never supplies a beat.
                if (epoch.worn != true || epoch.accCount < 150 || epoch.hrCount == 0 ||
                    !hr.isFinite() || abs(counts[i] * 2 - hr) > maxOf(5.0, hr * 0.1)) return null
            }
            return sqrt(squared / (count - 2))
        }
    }
}

/** Only include complete groups wholly within the main sleep interval, after the rating was computed. */
internal fun withSleepRmssd(epochs: List<SleepEpoch>, result: Map<String, Any?>): Map<String, Any?> {
    val start = (result["sleepStart"] as? Number)?.toLong() ?: return result
    val end = (result["wakeAt"] as? Number)?.toLong() ?: return result
    val stages = result["stages"] as? List<*> ?: return result
    val recovery = result["recovery"] as? Map<*, *> ?: return result
    val estimates = (0 until epochs.size / BLOCK_EPOCHS).mapNotNull { group ->
        val first = group * BLOCK_EPOCHS
        val epoch = epochs[first]
        if (epoch.rmssd5MinMs == null || epoch.startMs < start || epoch.startMs + BLOCK_MS > end) return@mapNotNull null
        for (i in first until first + BLOCK_EPOCHS) {
            if (epochs[i].startMs != epoch.startMs + (i - first) * EPOCH_MS) return@mapNotNull null
            when (stages.getOrNull(i)) {
                "sleep", "light", "deep", "rem" -> Unit
                else -> return@mapNotNull null
            }
        }
        epoch.rmssd5MinMs
    }
    if (estimates.isEmpty()) return result
    val enriched = recovery.entries.associate { it.key.toString() to it.value } +
        mapOf("rmssdMs" to estimates.median(), "rmssdWindows" to estimates.size)
    return result + ("recovery" to enriched)
}
