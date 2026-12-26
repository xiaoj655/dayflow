package com.example.life_assistant

import android.content.res.AssetManager
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

internal fun List<Double>.median(): Double {
    val values = sorted()
    return (values[(size - 1) / 2] + values[size / 2]) / 2
}

/** Feature order and units must match the offline PSG training pipeline. */
internal class SleepFeatures(private val epochs: List<SleepEpoch>) {
    companion object {
        val names = listOf(
            "accStd", "accMax", "hrStd", "hrDelta", "motion3", "motion11",
            "motion31", "hrMean11", "hrStd11", "hrStd31"
        )
    }

    // Heart rate sensors report changes. A short hold, bounded by the recorder,
    // is valid even when there was no new event during this particular epoch.
    private val valid = BooleanArray(epochs.size) { i ->
        val epoch = epochs[i]
        epoch.worn != false && epoch.accCount >= 150 &&
            epoch.accStd != null && epoch.accStd.isFinite() &&
            epoch.accMax != null && epoch.accMax.isFinite() &&
            epoch.hr != null && epoch.hr.isFinite() && epoch.hr > 0 &&
            (epoch.hrStd == null || epoch.hrStd.isFinite())
    }
    private val baseline = epochs.indices.mapNotNull { if (valid[it]) epochs[it].hr else null }
        .takeIf { it.isNotEmpty() }?.median() ?: 0.0

    /** Three centered windows (3, 11, 31 epochs). Missing measurements never become rest. */
    fun at(i: Int): FloatArray? {
        if (!valid[i]) return null
        val epoch = epochs[i]
        val count = IntArray(3)
        val motion = DoubleArray(3)
        val mean = DoubleArray(3)
        val m2 = DoubleArray(3)
        for (j in maxOf(0, i - 15)..minOf(epochs.lastIndex, i + 15)) {
            if (!valid[j]) continue
            val other = epochs[j]
            val distance = abs(other.startMs - epoch.startMs)
            if (distance > 15 * EPOCH_MS) continue
            val first = when {
                distance <= EPOCH_MS -> 0
                distance <= 5 * EPOCH_MS -> 1
                else -> 2
            }
            for (w in first..2) {
                motion[w] += other.accStd!!
                val delta = other.hr!! - mean[w]
                mean[w] += delta / ++count[w]
                m2[w] += delta * (other.hr - mean[w])
            }
        }
        return floatArrayOf(
            epoch.accStd!!.toFloat(), epoch.accMax!!.toFloat(), (epoch.hrStd ?: 0.0).toFloat(),
            (epoch.hr!! - baseline).toFloat(), (motion[0] / count[0]).toFloat(),
            (motion[1] / count[1]).toFloat(), (motion[2] / count[2]).toFloat(),
            (mean[1] - baseline).toFloat(), sqrt(max(0.0, m2[1] / count[1])).toFloat(),
            sqrt(max(0.0, m2[2] / count[2])).toFloat()
        )
    }
}

/** Compact, forward-only random forest exported by scripts/sleep_model. */
internal class SleepForest(json: JSONObject, private val labels: List<String>) {
    val version: String = json.getString("version")
    private val trees: List<List<DoubleArray>>

    init {
        fun strings(key: String) = json.getJSONArray(key).let { values ->
            List(values.length()) { values.getString(it) }
        }
        require(strings("features") == SleepFeatures.names && strings("classes") == labels)
        val forest = json.getJSONArray("trees")
        require(forest.length() > 0)
        trees = List(forest.length()) { tree ->
            val nodes = forest.getJSONArray(tree)
            require(nodes.length() > 0)
            List(nodes.length()) { index ->
                val values = nodes.getJSONArray(index)
                val node = DoubleArray(values.length()) { values.getDouble(it) }
                require(node.all(Double::isFinite))
                if (node[0] == -1.0) {
                    require(node.size == labels.size + 1)
                    require(node.drop(1).all { it in 0.0..1.0 })
                } else {
                    require(node.size == 4 && node[0].toInt() in SleepFeatures.names.indices)
                    require((2..3).all { node[it].toInt() in index + 1 until nodes.length() })
                }
                node
            }
        }
    }

    fun predict(features: FloatArray): DoubleArray {
        val votes = DoubleArray(labels.size)
        for (tree in trees) {
            var node = tree.first()
            while (node[0] != -1.0) {
                val branch = if (features[node[0].toInt()] <= node[1]) 2 else 3
                node = tree[node[branch].toInt()]
            }
            for (i in votes.indices) votes[i] += node[i + 1]
        }
        for (i in votes.indices) votes[i] = (votes[i] / trees.size).coerceIn(0.0, 1.0)
        return votes
    }

    companion object {
        fun load(assets: AssetManager, name: String, labels: List<String>): SleepForest? =
            try {
                val json = assets.open("sleep/$name.json").bufferedReader().use { it.readText() }
                SleepForest(JSONObject(json), labels)
            } catch (_: Exception) {
                // Leave the night unclassified if the asset is absent or incompatible.
                null
            }
    }
}
