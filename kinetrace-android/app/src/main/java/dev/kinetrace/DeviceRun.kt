package dev.kinetrace

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import java.io.File

/**
 * One-shot, foreground-only device test. Only the silent debug package reads
 * this private file. No exported intent can request camera capture.
 */
internal class DeviceRun private constructor(private val context: Context, val seconds: Int, val preview: Boolean, val gpu: Boolean?) {
    private val metrics = File(context.filesDir, "device.csv")
    private val log = File(context.filesDir, "run.txt")
    private var next = 0L

    companion object {
        fun consume(context: Context): DeviceRun? {
            if (BuildConfig.SOUND || !BuildConfig.DEBUG) return null
            val request = File(context.filesDir, "duration")
            if (!request.isFile) return null
            val command = request.readText().trim()
            val fresh = System.currentTimeMillis() - request.lastModified() in 0..60000
            if (!request.delete() || !fresh) return null
            val preview = command.startsWith("preview ")
            val fields = command.removePrefix("preview ").split(" ")
            if (fields.size > (if (preview) 2 else 1)) return null
            val gpu = when (fields.getOrNull(1)) {
                "gpu" -> true
                "cpu" -> false
                null -> null
                else -> return null
            }
            val seconds = fields.first().toIntOrNull() ?: return null
            if (seconds !in 3..(if (preview) 60 else 1800)) return null
            return DeviceRun(context, seconds, preview, gpu)
        }
    }

    fun prepare() {
        log.writeText("model=${Build.MODEL} board=${Build.HARDWARE} android=${Build.VERSION.RELEASE} seconds=$seconds\n")
        if (preview) {
            report("preview only")
            return
        }
        repeat(3) { n ->
            val scalar = Native.differenceBench(false)
            val optimized = Native.differenceBench(true)
            check(scalar>0 && optimized>0)
            report("difference run=$n scalar_ns=$scalar optimized_ns=$optimized")
        }
        metrics.writeText("elapsed_ms,frames,gaps,thermal,battery_tenths_c,state,confidence,quality,analysis_ms\n")
        report("waiting for subject")
    }

    fun report(s: String) = log.appendText("$s\n")

    fun observe(ms: Long, recorder: Recorder, thermal: Int, result: FloatArray) {
        if (ms < next) return
        next = ms + 1000
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temperature = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE,-1) ?: -1
        metrics.appendText("$ms,${recorder.frameCount},${recorder.gaps},$thermal,$temperature," +
            "${result[8].toInt()},${result[9]},${result[10].toInt()},${result[11]}\n")
    }
}

// Perfetto slices only. No timing buffers or string formatting on normal frames.
internal inline fun <T> trace(name: String, work: () -> T): T {
    if (!android.os.Trace.isEnabled()) return work()
    android.os.Trace.beginSection(name)
    return try { work() } finally { android.os.Trace.endSection() }
}
