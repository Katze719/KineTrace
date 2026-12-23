package dev.kinetrace

import android.graphics.Bitmap
import java.io.*
import java.nio.ByteBuffer
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.InflaterInputStream
import kotlin.math.abs

// One sequential pass on the camera handler, then one on Media3's GL thread.
// Unlink immediately so even a killed process leaves no mask files behind.
internal class EffectRecording(cache: File, val settings: EffectSettings, val w: Int, val h: Int) : Closeable {
    private val input: DataInputStream
    private val output: DataOutputStream
    private val compressor = Deflater(Deflater.BEST_SPEED)
    private var previous: Bitmap? = null
    private var bytes: ByteArray? = null
    private var first = -1L
    private var origin = 0L
    private var next = Long.MAX_VALUE
    private var failure: IOException? = null
    private var writing = true
    val pose = FloatArray(POSE_SIZE)
    var mask: Bitmap? = null
        private set
    var stamp = -1L
        private set

    init {
        val temp = File.createTempFile("effect-",null,cache)
        try {
            input = DataInputStream(InflaterInputStream(temp.inputStream().buffered()).buffered())
            output = DataOutputStream(DeflaterOutputStream(temp.outputStream().buffered(),compressor).buffered())
        } finally { temp.delete() }
    }

    fun append(timeNs: Long, frame: FloatArray, binary: Bitmap?) {
        if (failure != null) return
        try {
            val time = timeNs/1000
            if (first < 0) first = time
            output.writeLong(time)
            for (v in frame) output.writeFloat(v)
            val current = if (settings.needsMask) binary else null
            when {
                current == null -> output.writeByte(0)
                current === previous -> output.writeByte(1)
                else -> {
                    output.writeByte(2)
                    val buffer = bytes ?: ByteArray(current.byteCount).also { bytes = it }
                    current.copyPixelsToBuffer(ByteBuffer.wrap(buffer))
                    output.write(buffer)
                }
            }
            previous = current
        } catch (e: IOException) {
            // Keep the original video recordable even if temporary storage fills.
            failure = e
        }
    }

    fun finish(baseUs: Long) {
        failure?.let { throw it }
        output.writeLong(Long.MAX_VALUE)
        output.close()
        writing = false
        compressor.end()
        previous = null
        // Match the sensor/encoder clock fallback in Live::save.
        origin = if (abs(first-baseUs) > 250_000) first else baseUs
        next = input.readLong()
    }

    fun advance(timeUs: Long): Boolean {
        var changed = false
        while (next <= origin+timeUs) {
            stamp = next-origin
            for (i in pose.indices) pose[i] = input.readFloat()
            when (input.readByte().toInt()) {
                0 -> mask = null
                2 -> {
                    val bitmap = mask ?: Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8)
                    val buffer = checkNotNull(bytes)
                    input.readFully(buffer)
                    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(buffer))
                    mask = bitmap
                }
            }
            changed = true
            next = input.readLong()
        }
        if (timeUs-stamp > 250_000 && pose[8] != 0f) {
            pose[8] = 0f
            changed = true
        }
        return changed
    }

    override fun close() {
        if (writing) {
            runCatching { output.close() }
            compressor.end()
            writing = false
        }
        input.close()
    }
}
