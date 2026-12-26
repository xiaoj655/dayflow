package com.example.life_assistant

import android.content.Context
import java.time.Instant
import java.time.ZoneId

internal val sleepZone: ZoneId = ZoneId.of("Asia/Shanghai")

/** Runs on the sensor worker, never the main thread. Model assets are loaded once per instance. */
internal class SleepAnalysis(context: Context) {
    private val assets = context.applicationContext.assets
    private val wake by lazy { SleepForest.load(assets, "wake", listOf("wake", "sleep")) }

    private val stageNames = listOf("wake", "light", "deep", "rem")
    private val staging by lazy { SleepForest.load(assets, "stages", stageNames) }

    fun analyze(
        epochs: List<SleepEpoch>,
        history: List<Map<String, Any?>>
    ): Map<String, Any?> {
        val input = SleepFeatures(epochs)
        val stages = MutableList(epochs.size) { "unknown" }
        val confidence = MutableList<Double?>(epochs.size) { null }
        val binary = wake
        val details = binary?.let { staging }
        if (binary != null) {
            for (i in epochs.indices) {
                val features = input.at(i) ?: continue
                val votes = binary.predict(features)
                if (votes[0] >= 0.5) {
                    stages[i] = "wake"
                    confidence[i] = votes[0]
                } else {
                    stages[i] = "sleep"
                    confidence[i] = votes[1]
                    // A weak or conflicting stage estimate never changes the sleep/wake decision.
                    val scores = details?.predict(features) ?: continue
                    val index = sleepStageIndex(scores) ?: continue
                    stages[i] = stageNames[index]
                    confidence[i] = scores[index]
                }
            }
        }
        val summary = summarizeSleep(epochs, stages)
        val recovery = sleepRecovery(summary, history, epochs.lastOrNull()?.startMs?.plus(EPOCH_MS) ?: 0L)
        return summary + mapOf(
            "model" to when {
                binary == null -> "unavailable"
                details == null -> binary.version
                else -> binary.version + "+" + details.version
            },
            "stages" to stages, "confidence" to confidence, "recovery" to recovery
        )
    }

    fun shouldStop(epochs: List<SleepEpoch>, nowMs: Long): Boolean {
        if (!canEndNight(epochs, nowMs)) return false
        val binary = wake ?: return false
        val input = SleepFeatures(epochs)
        // Scan backwards. On normal sleeping nights this returns after just one vote.
        for (i in epochs.lastIndex downTo epochs.size - MORNING_EPOCHS) {
            val row = input.at(i) ?: return false
            if (binary.predict(row)[0] < 0.5) return false
        }
        val stages = epochs.indices.map { i ->
            val row = input.at(i)
            when {
                row == null -> "unknown"
                binary.predict(row)[0] >= 0.5 -> "wake"
                else -> "sleep"
            }
        }
        return summarizeSleep(epochs, stages)["sleepSeconds"] as Int >= MIN_NIGHT_SECONDS
    }
}

internal fun sleepStageIndex(scores: DoubleArray): Int? {
    val best = scores.indices.maxBy { scores[it] }
    return best.takeIf { it != 0 && scores[it] >= .4 }
}

private const val MORNING_EPOCHS = 60
private const val MIN_NIGHT_SECONDS = 90 * 60

internal fun canEndNight(epochs: List<SleepEpoch>, nowMs: Long): Boolean {
    if (epochs.size < MORNING_EPOCHS + MIN_NIGHT_SECONDS / 30) return false
    val start = epochs[epochs.size - MORNING_EPOCHS].startMs
    val end = epochs.last().startMs + EPOCH_MS
    if (end - start != MORNING_EPOCHS * EPOCH_MS || nowMs - end !in 0L..60_000L) return false
    val morning = Instant.ofEpochMilli(nowMs).atZone(sleepZone).toLocalDate()
        .atTime(6, 0).atZone(sleepZone).toInstant().toEpochMilli()
    return start >= morning
}

private fun String.isSleepStage() = this == "sleep" || this == "light" || this == "deep" || this == "rem"

/** A short isolated sleep vote should not extend either end of the main sleep interval. */
internal fun summarizeSleep(epochs: List<SleepEpoch>, stages: List<String>): Map<String, Any?> {
    require(epochs.size == stages.size)
    var first = -1
    var last = -1
    var run = 0
    var sleeping = 0
    for (i in stages.indices) {
        if (i > 0 && epochs[i].startMs - epochs[i - 1].startMs != EPOCH_MS) {
            run = 0
            sleeping = 0
        }
        run++
        if (stages[i].isSleepStage()) sleeping++
        if (run > 30 && stages[i - 30].isSleepStage()) sleeping--
        // At least 10 minutes of sleep in a 15-minute window.
        if (run >= 30 && sleeping >= 20) {
            if (first < 0) first = (i - 29..i).first { stages[it].isSleepStage() }
            last = (i downTo i - 29).first { stages[it].isSleepStage() }
        }
    }
    val start = epochs.getOrNull(first)?.startMs
    val end = epochs.getOrNull(last)?.startMs?.plus(EPOCH_MS)
    val heartRates = mutableListOf<Double>()
    var asleep = 0
    var awake = 0
    if (first >= 0) {
        for (i in first..last) {
            if (stages[i].isSleepStage()) {
                asleep += 30
                epochs[i].hr?.let(heartRates::add)
            } else if (stages[i] == "wake") awake += 30
        }
    }
    // Missing or off-wrist epochs count towards the span but neither duration.
    // Require wake evidence within five minutes of both boundaries. An isolated
    // reading hours before an off-wrist gap cannot establish a full night.
    val valid = start != null && end != null && asleep >= MIN_NIGHT_SECONDS &&
        (asleep + awake) * 1000L >= (end - start) * 0.90 &&
        (0 until first).any { stages[it] == "wake" && start - epochs[it].startMs <= 300_000L } &&
        (last + 1..stages.lastIndex).any { stages[it] == "wake" && epochs[it].startMs - end < 300_000L }
    return mapOf(
        "sleepStart" to start, "wakeAt" to end, "sleepSeconds" to asleep,
        "awakeSeconds" to awake, "nightHr" to heartRates.takeIf { it.isNotEmpty() }?.median(),
        "valid" to valid
    )
}
