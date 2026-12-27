package dev.kinetrace

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.os.Trace
import java.nio.ByteBuffer

// The camera handler owns the queue, the UI snapshot and the native handle.
// The model and all its delegate resources stay on one other thread.
internal class MaskWorker(
    private val context: Context, private val camera: Handler,
    private val width: Int, private val height: Int, private val run: DeviceRun?,
    recycleMasks: Boolean = false,
    private val refine: (Long, Long, MaskShape) -> Boolean
) : AutoCloseable {
    private class Frame(val pixels: ByteBuffer, val stamp: Long, val id: Long,
                        val prompt: Prompt?, val generation: Long, val start: Long)
    private val thread = HandlerThread("kt-mask").apply { start() }
    private val worker = Handler(thread.looper)
    private val buffers = ArrayDeque<ByteBuffer>().apply {
        repeat(3) { add(ByteBuffer.allocateDirect(width*height*4)) }
    }
    private var waiting: Frame? = null
    private var busy = false
    val pace = MaskPacer()
    private var next = 0L
    private var generation = 0L
    private var closed = false
    private var disabled = false
    private var selection: Prompt? = null
    private var needsPrompt = false
    private var started = 0L
    private var lastGood = 0L
    private var failures = 0
    private var retry = false
    private val metrics = StringBuilder()
    var shape: MaskShape? = null
        private set
    var uncertain = false
        private set
    val selecting get() = selection?.takeIf { !disabled && shape == null && SystemClock.elapsedRealtime()-started < 1200 }

    // Worker thread only.
    private val renderer = MaskRenderer(recycleMasks)
    @Volatile var keepBinary = false
    // Mali-G77 on the Nord 2 needs over six seconds to compile the GPU graph.
    private var gpu = run?.gpu ?: (Build.HARDWARE != "mt6893" && Build.SUPPORTED_ABIS.first() != "x86_64")
    private var model: EdgeModel? = null
    private var lastMs = -1L
    private var lastPrompt: Prompt? = null

    init {
        worker.post {
            val start = SystemClock.elapsedRealtime()
            val ready = openModel()
            // Compile lazy CPU kernels before the first tap, using no camera data.
            // A real selection always resets the model's temporal memory.
            if (ready && !gpu) {
                val blank = ByteBuffer.allocateDirect(width*height*4)
                val center = Prompt(floatArrayOf(.4f,.4f,.2f,.2f),.5f,.5f,false)
                runCatching { model?.track(blank,width,height,0L,center) { _,_,_,_,_,_ -> } }
                lastMs = 0
            }
            val load = SystemClock.elapsedRealtime()-start
            val backend = if (gpu) "gpu" else "cpu"
            camera.post {
                if (!closed) {
                    disabled = !ready
                    run?.report("mask backend=$backend ready=$ready load_ms=$load")
                }
            }
        }
    }

    private fun openModel(): Boolean {
        model = runCatching { EdgeModel(context,gpu) }.getOrNull()
        if (model == null && gpu) {
            gpu = false
            return openModel()
        }
        return model != null
    }

    fun clear() {
        generation++
        selection = null
        needsPrompt = false
        waiting?.let { buffers.add(it.pixels) }
        waiting = null
        shape = null
        uncertain = false
        failures = 0
        retry = false
        lastGood = 0L
        next = 0L
    }

    // Restrict reduced cadence to confident masks after initial selection.
    // The tracker still inspects each frame and can wake the model immediately.
    fun canReuse(now: Long) = shape != null && !uncertain && !needsPrompt &&
        !retry && now-started >= 600 && now-lastGood < 400

    fun acquire(now: Long, prompt: Prompt?, thermal: Int): ByteBuffer? {
        if (disabled || closed || thermal >= PowerManager.THERMAL_STATUS_CRITICAL) return null
        // Preserve the exact frame for a new tap. For periodic updates, wait
        // for the model to be free before converting a fresh camera image.
        if (prompt == null && (selection == null || now < next || (busy && !needsPrompt))) return null
        return buffers.removeFirstOrNull()
    }

    fun submit(pixels: ByteBuffer?, stamp: Long, prompt: Prompt?, result: FloatArray, thermal: Int, now: Long) {
        if (stamp > 0 && prompt != null) {
            clear()
            started = now
            selection = prompt
            needsPrompt = true
        }
        if (shape != null && now-lastGood > 1200) shape = null
        if (pixels == null) return
        if (stamp == 0L || result[18] == 0f || disabled) {
            buffers.add(pixels)
            return
        }
        val interval = pace.interval(thermal,result[10])
        // Keep the average cadence across camera frame boundaries. Do not
        // catch up on lost time when the device needs to cool down.
        val base = if (next == 0L || interval >= 150L) now else maxOf(next,now - 33L)
        next = base + interval
        // After repeated partial masks, give the model the full area still
        // supported by optical flow. Keep the track ID and do not seed from
        // a predicted position or an old selection.
        val seed = when {
            needsPrompt -> selection
            retry && result[8]==1f && result[9]>.70f && now-lastGood<900 ->
                Prompt(result.copyOf(4),result[0]+result[2]/2,result[1]+result[3]/2,true)
            else -> null
        }
        if (seed != null) retry = false
        val frame = Frame(pixels,stamp,result[12].toLong(),seed,generation,now)
        needsPrompt = false
        if (busy) waiting = frame else launch(frame)
    }

    private fun infer(frame: Frame, held: MaskShape?): MaskShape? {
        val time = maxOf(frame.stamp/1000000, lastMs+2)
        lastMs = time
        var output: MaskShape? = null
        if (frame.prompt != null) lastPrompt = frame.prompt
        model!!.track(frame.pixels,width,height,time,frame.prompt) { box, score, iou, w, h, mask ->
            if (w == width && h == height) output = renderer.render(box,score,iou,w,h,mask,keepBinary,held)
        }
        return output
    }

    private fun launch(frame: Frame) {
        busy = true
        val held = shape // A rejected result must not overwrite the accepted mask.
        worker.post {
            val begin = SystemClock.elapsedRealtime()
            var attempt = runCatching { trace("mask inference") { infer(frame,held) } }
            if (attempt.isFailure && gpu) {
                runCatching { model?.close() }
                gpu = false
                if (openModel()) attempt = runCatching {
                    infer(Frame(frame.pixels,frame.stamp,frame.id,frame.prompt ?: lastPrompt,frame.generation,frame.start),held)
                }
            }
            val took = SystemClock.elapsedRealtime()-begin
            Trace.setCounter("mask ready",frame.stamp/1000)
            val backend = if (gpu) "gpu" else "cpu"
            camera.post deliver@{
                buffers.add(frame.pixels)
                busy = false
                if (closed) return@deliver
                disabled = attempt.isFailure
                if (generation == frame.generation) {
                    if (frame.prompt == null) pace.measured(took)
                    val mask = attempt.getOrNull()
                    val accepted = mask != null && trace("mask refine") {
                        refine(frame.stamp,frame.id,mask)
                    }
                    val now = SystemClock.elapsedRealtime()
                    if (accepted) {
                        Trace.setCounter("accepted mask",frame.stamp/1000)
                        shape = mask
                        lastGood = now
                        failures = 0
                        retry = false
                    } else {
                        failures++
                        if (failures == 2 && lastGood > 0) retry = true
                    }
                    uncertain = failures > 0 || (mask != null && mask.quality < .6f)
                    if (failures >= 3 && now-lastGood > 600) shape = null
                    if (run != null) {
                        val status = attempt.exceptionOrNull()?.javaClass?.simpleName ?: "ok"
                        val area = mask?.let { it.foreground.count { v -> v != 0.toByte() } *
                            it.box[2] * it.box[3] / 1024f } ?: 0f
                        metrics.appendLine("mask $backend ${now-started} $took ${now-frame.start} " +
                            "${mask?.quality ?: 0f} $accepted $status $area")
                    }
                }
                val nextFrame = waiting
                waiting = null
                if (nextFrame != null) {
                    if (disabled) buffers.add(nextFrame.pixels) else launch(nextFrame)
                }
            }
        }
    }

    fun report() { run?.report(metrics.toString()) }
    override fun close() {
        closed = true
        clear()
        worker.post { runCatching { model?.close() }; thread.quitSafely() }
    }
}
