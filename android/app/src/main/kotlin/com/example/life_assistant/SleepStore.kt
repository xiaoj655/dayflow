package com.example.life_assistant

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.hardware.Sensor
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.zip.GZIPInputStream

/** Shared by the sensor thread and the Flutter channel. Only the sensor service writes samples. */
class SleepStore(
    context: Context,
    private val wall: () -> Long = System::currentTimeMillis,
    private val elapsed: () -> Long = SystemClock::elapsedRealtimeNanos,
) {
    private val root = File(context.noBackupFilesDir, "sleep")
    private val dbFile = File(root, "nights.db")
    private fun rawFile(id: String) = File(root, "$id.raw")
    private val app = context.applicationContext
    private val analysis by lazy { SleepAnalysis(app) }

    private companion object {
        const val DAY_MS = 86_400_000L
        // Increment when shipping a new model or changing recovery calculations.
        const val ANALYSIS_VERSION = 3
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
        var nextCheck = started + 120 * 60_000L

        fun summary(end: Long, epochs: List<SleepEpoch>, level: Int? = null, reason: String? = null) =
            mapOf("id" to id, "startedAt" to started, "epochStart" to started,
                "endedAt" to end.takeIf { reason != null }, "batteryStart" to battery,
                "batteryEnd" to level, "reason" to reason) + samples.diagnostics(end, epochs)
    }

    private fun <T> database(block: SQLiteDatabase.() -> T): T {
        root.mkdirs()
        return SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { db ->
            if (db.version == 0) {
                db.beginTransaction()
                try {
                    db.execSQL("""CREATE TABLE IF NOT EXISTS nights (
                        id TEXT PRIMARY KEY, started INTEGER NOT NULL, ended INTEGER,
                        battery INTEGER NOT NULL, summary TEXT, epochs BLOB,
                        analysis_version INTEGER NOT NULL DEFAULT 0, synced INTEGER NOT NULL DEFAULT 0,
                        mismatch INTEGER NOT NULL DEFAULT 0, revision INTEGER NOT NULL DEFAULT 0
                    )""")
                    // Version 1.10 persisted diagnostics and epochs. Store large per-epoch
                    // predictions separately so loading 60 summaries stays inexpensive.
                    db.execSQL("ALTER TABLE nights ADD COLUMN detail TEXT")
                    db.version = 1
                    db.setTransactionSuccessful()
                } finally { db.endTransaction() }
            }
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
            session.samples.add(sensorType, offset.toInt(), receivedNs - sampleNs, accuracy, x, y, z, sampleNs)
        }
    }

    fun finish(atMs: Long, battery: Int, reason: String): Unit = synchronized(sessions) {
        val session = restore(atMs) ?: return@synchronized
        session.raw.flush()
        val end = atMs.coerceIn(session.started, session.started + DAY_MS)
        val epochs = session.samples.epochs(end, includeBeats = true)
        val summary = session.summary(end, epochs, battery, reason)
        // Persist the features independently of raw retention; later versions can replay inference.
        val features = JSONArray(epochs.map { it.localMap() }).toString().toByteArray().gzip()
        database {
            execSQL("UPDATE nights SET ended=?, summary=?, epochs=? WHERE id=? AND ended IS NULL",
                arrayOf<Any>(end, JSONObject(summary).toString(), features, session.id))
        }
        sessions.remove(root)
        database { analyzePending() }
    }

    fun status(): Map<String, Any?> = synchronized(sessions) {
        sessions[root]?.let {
            val now = wall()
            return@synchronized it.summary(now, it.samples.epochs(now))
        }
        if (!dbFile.isFile) return@synchronized emptyMap()
        database {
            rawQuery("SELECT summary,mismatch FROM nights WHERE ended IS NOT NULL ORDER BY started DESC LIMIT 1", null).use {
                if (!it.moveToFirst()) emptyMap() else it.summary()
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
        decodeValue(json.opt(it))
    }

    // Platform channels accept Java primitives, lists and maps, but no org.json containers.
    private fun decodeValue(value: Any?): Any? = when (value) {
        JSONObject.NULL -> null
        is JSONObject -> decode(value)
        is JSONArray -> List(value.length()) { decodeValue(value.opt(it)) }
        else -> value
    }

    private fun readEpochs(blob: ByteArray): List<SleepEpoch> {
        val rows = JSONArray(GZIPInputStream(blob.inputStream()).bufferedReader().use { it.readText() })
        fun JSONObject.number(name: String) = optDouble(name).takeIf { it.isFinite() }
        return List(rows.length()) { index ->
            val row = rows.getJSONObject(index)
            SleepEpoch(row.getLong("startMs"), row.number("accMean"), row.number("accStd"),
                row.number("accMax"), row.number("hr"), row.number("hrStd"), row.opt("worn") as? Boolean,
                row.getInt("accCount"), row.getInt("hrCount"), row.number("rmssd5MinMs"))
        }
    }

    fun shouldStop(nowMs: Long): Boolean = synchronized(sessions) {
        val current = sessions[root] ?: return@synchronized false
        if (nowMs < current.nextCheck) return@synchronized false
        current.nextCheck = nowMs + 5 * 60_000L
        val time = Instant.ofEpochMilli(nowMs).atZone(sleepZone)
        if (time.hour * 60 + time.minute < 390) return@synchronized false
        analysis.shouldStop(current.samples.epochs(nowMs), nowMs)
    }

    // User feedback is stored separately so re-running a new model never overwrites it.
    private fun Cursor.summary(): Map<String, Any?> {
        val json = JSONObject(getString(0))
        json.optJSONObject("recovery")?.put("mismatch", getInt(getColumnIndexOrThrow("mismatch")) != 0)
        return decode(json)
    }

    private fun SQLiteDatabase.recent(): List<Map<String, Any?>> = rawQuery(
        "SELECT summary,mismatch FROM nights WHERE ended IS NOT NULL AND analysis_version=? ORDER BY started DESC LIMIT 60",
        arrayOf(ANALYSIS_VERSION.toString())
    ).use { cursor ->
        buildList { while (cursor.moveToNext()) add(cursor.summary()) }
    }

    /** Reprocess retained features after an upgrade, oldest first, without requiring the raw files. */
    private fun SQLiteDatabase.analyzePending() {
        val ids = rawQuery(
            "SELECT id FROM nights WHERE ended IS NOT NULL AND analysis_version<? ORDER BY started",
            arrayOf(ANALYSIS_VERSION.toString())
        ).use { cursor -> buildList { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        if (ids.isEmpty()) return
        val previous = recent().toMutableList()
        for (id in ids) {
            val (stats, epochs) = rawQuery("SELECT summary,epochs FROM nights WHERE id=?", arrayOf(id)).use {
                check(it.moveToFirst())
                decode(JSONObject(it.getString(0))) to readEpochs(it.getBlob(1))
            }
            val result = stats + withSleepRmssd(epochs, analysis.analyze(epochs, previous))
            val detail = result.filterKeys { it == "stages" || it == "confidence" }
            val summary = result - detail.keys
            execSQL("UPDATE nights SET summary=?, detail=?, analysis_version=?, revision=revision+1, synced=0 WHERE id=?",
                arrayOf<Any>(JSONObject(summary).toString(), JSONObject(detail).toString(), ANALYSIS_VERSION, id))
            previous.add(0, summary)
            if (previous.size > 60) previous.removeAt(60)
        }
    }

    fun history(): List<Map<String, Any?>> = synchronized(sessions) {
        if (!dbFile.isFile) return@synchronized emptyList()
        database {
            analyzePending()
            recent()
        }
    }

    fun detail(id: String): Map<String, Any?>? = synchronized(sessions) {
        if (!dbFile.isFile) return@synchronized null
        database {
            analyzePending()
            rawQuery("SELECT summary,detail,mismatch FROM nights WHERE ended IS NOT NULL AND id=?", arrayOf(id)).use {
                if (!it.moveToFirst()) return@database null
                it.summary() + decode(JSONObject(it.getString(1)))
            }
        }
    }

    fun hasPending(): Boolean = synchronized(sessions) {
        dbFile.isFile && database {
            rawQuery("SELECT 1 FROM nights WHERE ended IS NOT NULL AND (synced=0 OR analysis_version<?) LIMIT 1",
                arrayOf(ANALYSIS_VERSION.toString())).use { it.moveToFirst() }
        }
    }

    fun pending(): Map<String, Any?>? = synchronized(sessions) {
        if (!dbFile.isFile) return@synchronized null
        database {
            analyzePending()
            rawQuery("SELECT summary,detail,epochs,revision,mismatch FROM nights WHERE ended IS NOT NULL AND synced=0 " +
                "ORDER BY started LIMIT 1", null).use {
                if (!it.moveToFirst()) return@database null
                it.summary() + decode(JSONObject(it.getString(1))) + mapOf(
                    "epochs" to readEpochs(it.getBlob(2)).map(SleepEpoch::toMap), "revision" to it.getInt(3))
            }
        }
    }

    fun setMismatch(id: String, mismatch: Boolean): Unit = synchronized(sessions) {
        database {
            val value = if (mismatch) 1 else 0
            execSQL("UPDATE nights SET mismatch=?, revision=revision+1, synced=0 " +
                "WHERE id=? AND ended IS NOT NULL AND mismatch<>?", arrayOf<Any>(value, id, value))
        }
    }

    fun ack(id: String, revision: Int): Unit = synchronized(sessions) {
        database {
            execSQL("UPDATE nights SET synced=1 WHERE id=? AND revision=? AND ended IS NOT NULL",
                arrayOf<Any>(id, revision))
        }
    }
}
