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
internal class DeviceRun private constructor(private val context: Context, val seconds: Int, val preview: Boolean) {
    private val metrics = File(context.filesDir, "device.csv")
    private val log = File(context.filesDir, "run.txt")
    private var next = 0L

    companion object {
        fun consume(context: Context): DeviceRun? {
            if (BuildConfig.SOUND || !BuildConfig.DEBUG) return null
            val request = File(context.filesDir, "duration")
            if (!request.isFile) return null
            val command = request.readText().trim()
            val preview = command.startsWith("preview ")
            val seconds = command.removePrefix("preview ").toIntOrNull()
            val fresh = System.currentTimeMillis() - request.lastModified() in 0..60000
            if (!request.delete() || !fresh || seconds==null || seconds !in 3..1800) return null
            if (preview && seconds > 60) return null
            return DeviceRun(context, seconds, preview)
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
