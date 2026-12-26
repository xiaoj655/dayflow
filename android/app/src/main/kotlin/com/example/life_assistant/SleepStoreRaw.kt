package com.example.life_assistant

import android.hardware.Sensor
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

internal fun ByteArray.gzip(): ByteArray {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(this) }
    return out.toByteArray()
}

/**
 * One private file per night. Independently compressed frames allow crash recovery
 * without a gzip footer for the entire night. Sample and receipt times are monotonic
 * nanoseconds; offsetMs anchors the sample to the session, even across a reboot.
 */
internal class SleepStoreRaw(private val file: File) {
    private val pending = ByteArrayOutputStream()
    private val out = DataOutputStream(pending)
    private var lastFlushNs = -1L

    fun write(type: Int, offsetMs: Int, sampleNs: Long, receivedNs: Long,
              accuracy: Int, x: Float, y: Float, z: Float) {
        out.writeByte(type)
        out.writeInt(offsetMs)
        out.writeLong(sampleNs)
        out.writeLong(receivedNs)
        out.writeByte(accuracy)
        out.writeFloat(x)
        if (type == Sensor.TYPE_ACCELEROMETER) {
            out.writeFloat(y)
            out.writeFloat(z)
        }
        if (lastFlushNs < 0 || receivedNs - lastFlushNs >= 30_000_000_000L || pending.size() >= 64 * 1024) {
            flush()
            lastFlushNs = receivedNs
        }
    }

    fun flush() {
        if (pending.size() == 0) return
        val data = pending.toByteArray().gzip()
        DataOutputStream(FileOutputStream(file, true).buffered()).use {
            it.writeInt(data.size)
            it.write(data)
        }
        pending.reset()
    }

    fun restore(epochs: SleepStoreEpochs) {
        if (!file.isFile) return
        RandomAccessFile(file, "rw").use { raw ->
            while (raw.filePointer < raw.length()) {
                val frameStart = raw.filePointer
                val length = if (raw.length() - frameStart >= 4) raw.readInt() else 0
                if (length !in 1..131072 || length > raw.length() - raw.filePointer) {
                    raw.setLength(frameStart) // Power loss between the frame prefix and payload.
                    break
                }
                val compressed = ByteArray(length).also { raw.readFully(it) }
                val frame = GZIPInputStream(compressed.inputStream()).use { it.readBytes() }
                DataInputStream(frame.inputStream()).use { input ->
                    while (input.available() > 0) {
                        val type = input.readUnsignedByte()
                        val ms = input.readInt()
                        val sample = input.readLong()
                        val receipt = input.readLong()
                        val accuracy = input.readByte().toInt()
                        val x = input.readFloat()
                        val xyz = type == Sensor.TYPE_ACCELEROMETER
                        val y = if (xyz) input.readFloat() else 0f
                        val z = if (xyz) input.readFloat() else 0f
                        epochs.add(type, ms, receipt - sample, accuracy, x, y, z, sample)
                    }
                }
            }
        }
    }
}
