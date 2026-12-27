package dev.kinetrace

import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import java.io.Closeable
import java.io.File
import java.io.IOException
import kotlin.math.abs

// One sequential pass on the camera handler, then one on Media3's GL thread.
// Unlink immediately so even a killed process leaves no mask files behind.
internal class EffectRecording(cache: File, val settings: EffectSettings, val w: Int, val h: Int) : Closeable {
    private val decoded = if (settings.needsMask) Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8) else null
    private var handle: Long
    private var previous: Bitmap? = null
    private val tag = ByteArray(1)
    private var first = -1L
    private var origin = 0L
    private var next = Long.MAX_VALUE
    private var failed = false
    val pose = FloatArray(POSE_SIZE)
    var mask: Bitmap? = null
        private set
    var maskChanged = false
        private set
    var stamp = -1L
        private set

    init {
        val temp = File.createTempFile("effect-",null,cache)
        try {
            ParcelFileDescriptor.open(temp,ParcelFileDescriptor.MODE_READ_WRITE).use {
                handle = Native.createRecording(it.detachFd(),decoded?.byteCount ?: 0)
            }
        } finally { temp.delete() }
    }

    fun append(timeNs: Long, frame: FloatArray, binary: Bitmap?) {
        if (failed) return
        val time = timeNs/1000
        if (first < 0) first = time
        val current = if (settings.needsMask) binary else null
        val kind = when {
            current == null -> 0
            current === previous -> 1
            else -> 2
        }
        // Keep the original video recordable even if temporary storage fills.
        failed = !Native.recordEffect(handle,time,frame,kind,if (kind == 2) current else null)
        previous = current
    }

    fun finish(baseUs: Long) {
        if (failed) throw IOException("Could not write effect stream")
        previous = null
        origin = if (abs(first-baseUs) > 250_000) first else baseUs
        next = Native.finishRecording(handle)
        if (next < 0) throw IOException("Could not finish effect stream")
    }

    // Cancellation on the main thread may race with Media3's last read.
    @Synchronized fun advance(timeUs: Long): Boolean {
        var changed = false
        maskChanged = false
        while (next <= origin+timeUs) {
            stamp = next-origin
            next = Native.readEffect(handle,pose,decoded,tag)
            if (next < 0) throw IOException("Could not read effect stream")
            if (tag[0].toInt() != 1) maskChanged = true
            mask = if (tag[0].toInt() == 0) null else decoded
            changed = true
        }
        if (timeUs-stamp > 250_000 && pose[8] != 0f) {
            pose[8] = 0f
            changed = true
        }
        return changed
    }

    @Synchronized override fun close() {
        Native.releaseRecording(handle)
        handle = 0
    }
}
