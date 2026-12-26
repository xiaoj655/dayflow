package com.example.life_assistant

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.hardware.Sensor
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Shared by the sensor thread and the Flutter channel. Only the sensor service writes samples. */
class SleepStore(
    context: Context,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val root = File(context.noBackupFilesDir, "sleep")
    private val dbFile = File(root, "nights.db")
    private fun rawFile(id: String) = File(root, "$id.raw")

    private companion object {
        const val DAY_MS = 86_400_000L
        // The channel and the service use distinct SleepStore instances in the same process.
        val sessions = mutableMapOf<File, Session>()
    }

    private class Session(
        val id: String,
        val started: Long,
        val battery: Int,
        val raw: SleepStoreRaw,
        val anchorMs: Long,
        val anchorNs: Long,
    ) {
        val samples = SleepStoreEpochs(started)

        fun summary(end: Long, epochs: List<SleepEpoch>, level: Int? = null, reason: String? = null) =
            mapOf("id" to id, "startedAt" to started, "epochStart" to started,
                "endedAt" to end.takeIf { reason != null }, "batteryStart" to battery,
                "batteryEnd" to level, "reason" to reason) + samples.diagnostics(end, epochs)
    }

    private fun <T> database(block: SQLiteDatabase.() -> T): T {
        root.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            db.execSQL("""CREATE TABLE IF NOT EXISTS nights (
                id TEXT PRIMARY KEY, started INTEGER NOT NULL, ended INTEGER,
                battery INTEGER NOT NULL, summary TEXT, epochs BLOB,
                analysis_version INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                mismatch INTEGER NOT NULL DEFAULT 0, revision INTEGER NOT NULL DEFAULT 0
            )""")
            db.block()
        }
    }

    private fun restore(atMs: Long): Session? {
        sessions[root]?.let { return it }
        val session = database {
            rawQuery("SELECT id, started, battery FROM nights WHERE ended IS NULL LIMIT 1", null).use {
                if (!it.moveToFirst()) return@database null
                val id = it.getString(0)
                Session(id, it.getLong(1), it.getInt(2), SleepStoreRaw(rawFile(id)), atMs, elapsed())
            }
        } ?: return null
        session.raw.restore(session.samples)
        sessions[root] = session
        return session
    }

    fun start(atMs: Long, battery: Int): Unit = synchronized(sessions) {
        val existing = restore(atMs)
        if (existing != null) {
            if (atMs in existing.started until existing.started + DAY_MS) return@synchronized
            finish(existing.started + existing.samples.lastSampleMs, -1, "interrupted")
        }
        cleanup(atMs)
        val id = UUID.randomUUID().toString()
        val session = Session(id, atMs, battery, SleepStoreRaw(rawFile(id)), atMs, elapsed())
        database {
            execSQL("INSERT INTO nights(id,started,battery) VALUES(?,?,?)", arrayOf<Any>(id, atMs, battery))
        }
        sessions[root] = session
    }

    fun sample(sensorType: Int, sampleNs: Long, receivedNs: Long, accuracy: Int, values: FloatArray) {
        synchronized(sessions) {
            val session = sessions[root] ?: return
            if (values.isEmpty() || (sensorType == Sensor.TYPE_ACCELEROMETER && values.size < 3)) return
            val offset = session.anchorMs - session.started + (sampleNs - session.anchorNs) / 1_000_000L
            if (offset !in 0 until DAY_MS) return
            val x = values[0]
            val y = values.getOrNull(1) ?: 0f
            val z = values.getOrNull(2) ?: 0f
            session.raw.write(sensorType, offset.toInt(), sampleNs, receivedNs, accuracy, x, y, z)
            session.samples.add(sensorType, offset.toInt(), receivedNs - sampleNs, accuracy, x, y, z)
        }
    }

    fun finish(atMs: Long, battery: Int, reason: String): Unit = synchronized(sessions) {
        val session = restore(atMs) ?: return@synchronized
        session.raw.flush()
        val end = atMs.coerceIn(session.started, session.started + DAY_MS)
        val epochs = session.samples.epochs(end)
        val summary = session.summary(end, epochs, battery, reason)
        // Persist the features independently of raw retention; later versions can replay inference.
        val features = JSONArray(epochs.map { it.toMap() }).toString().toByteArray().gzip()
        database {
            execSQL("UPDATE nights SET ended=?, summary=?, epochs=? WHERE id=? AND ended IS NULL",
                arrayOf<Any>(end, JSONObject(summary).toString(), features, session.id))
        }
        sessions.remove(root)
    }

    fun status(): Map<String, Any?> = synchronized(sessions) {
        sessions[root]?.let {
            val now = wall()
            return@synchronized it.summary(now, it.samples.epochs(now))
        }
        if (!dbFile.isFile) return@synchronized emptyMap()
        database {
            rawQuery("SELECT summary FROM nights WHERE ended IS NOT NULL ORDER BY started DESC LIMIT 1", null).use {
                if (!it.moveToFirst()) emptyMap() else decode(JSONObject(it.getString(0)))
            }
        }
    }

    /** Keep raw samples for seven days after monitoring ends, even when sync is offline. */
    fun cleanup(nowMs: Long): Boolean = synchronized(sessions) {
        if (!dbFile.isFile) return@synchronized false
        val cutoff = nowMs - 7 * DAY_MS
        database {
            rawQuery("SELECT id FROM nights WHERE coalesce(ended,started) <= CAST(? AS INTEGER)",
                arrayOf(cutoff.toString())).use {
                while (it.moveToNext()) rawFile(it.getString(0)).delete()
            }
            execSQL("DELETE FROM nights WHERE synced=1 AND ended <= ? AND id NOT IN " +
                "(SELECT id FROM nights ORDER BY started DESC LIMIT 60)", arrayOf(cutoff))
        }
        root.listFiles()?.any { it.extension == "raw" } == true
    }

    private fun decode(json: JSONObject): Map<String, Any?> = json.keys().asSequence().associateWith {
        json.get(it).takeUnless { value -> value == JSONObject.NULL }
    }

    fun shouldStop(nowMs: Long) = false
    fun history(): List<Map<String, Any?>> = emptyList()
    fun pending(): Map<String, Any?>? = null
    fun ack(id: String) = Unit
}
