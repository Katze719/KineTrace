package dev.kinetrace

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Bundle
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.abs

/** No camera access. Exercise both prompts on a moving target at two brightness levels. */
@androidx.media3.common.util.UnstableApi
class MaskBenchmark : Instrumentation() {
    private var gpu = false
    private var timing = false
    private var tracking = false
    private var replay: String? = null
    private var video = false
    override fun onCreate(arguments: Bundle?) {
        gpu = arguments?.getString("gpu") == "true"
        timing = arguments?.getString("timing") == "true"
        tracking = arguments?.getString("tracking") == "true"
        replay = arguments?.getString("replay")
        video = arguments?.getString("video") == "true"
        start()
    }

    override fun onStart() {
        val report = StringBuilder()
        val result = runCatching {
            val ctx = targetContext
            replay?.let { return@runCatching trackingReplay(ctx,report,it == "adaptive") }
            if (tracking) return@runCatching trackingDrawTimes(report)
            if (video) return@runCatching videoTimings(ctx,report)
            if (timing) return@runCatching effectTimings(ctx,report)
            checkMaskCadence(ctx,report)
            checkFrameRates()
            checkRecordings(ctx)
            report.appendLine("Recording versions and isolated deletion passed")
            checkStabilization(ctx)
            report.appendLine("Rotation and preview mapping passed")
            checkDebugPreview(ctx,report)
            checkEffects(ctx,report)
            report.appendLine("Single-stage debug previews passed")
            val start = SystemClock.elapsedRealtime()
            EdgeModel(ctx, gpu).use { model ->
                report.appendLine("load ${SystemClock.elapsedRealtime()-start} ms")
                val renderer = MaskRenderer()
                val pixels = ByteBuffer.allocateDirect(640*360*4)
                val input = Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888)
                val canvas = Canvas(input)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG)
                for (drag in listOf(false,true)) {
                    val times = mutableListOf<Long>()
                    var hits = 0
                    for (i in 0..20) {
                        val x = 96f + i*18
                        canvas.drawColor(0xffbfdfdc.toInt())
                        paint.color = 0xffc33c2c.toInt()
                        canvas.drawCircle(x,180f,42f,paint)
                        paint.color = 0xffffb6a0.toInt()
                        canvas.drawCircle(x-14,166f,8f,paint)
                        if (drag) canvas.drawColor(0x85000000.toInt())
                        pixels.clear()
                        input.copyPixelsToBuffer(pixels)
                        val prompt = if (i==0) Prompt(floatArrayOf(54f/640,138f/360,84f/640,84f/360),
                            x/640,.5f,drag) else null
                        val now = SystemClock.elapsedRealtime()
                        val pts = (if (drag) 5000L else 100L)+i*150
                        model.track(pixels,640,360,pts,prompt) { box, score, iou, w, h, mask ->
                            check(w==640 && h==360)
                            val shape = renderer.render(box,score,iou,w,h,mask)
                            if (shape != null && shape.foreground.any { it.toInt()!=0 } &&
                                abs(box.centerX()-x/640)<.045 && abs(box.centerY()-.5f)<.05) hits++
                        }
                        times.add(SystemClock.elapsedRealtime()-now)
                    }
                    report.appendLine("drag=$drag dim=$drag hits=$hits/${times.size} first_ms=${times.first()} median_ms=${times.sorted()[10]}")
                    check(hits>=16) { "Lost the moving target" }
                }
                turningBottle(model, report)
            }
        }
        result.exceptionOrNull()?.let { report.append(it.stackTraceToString()) }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
               Bundle().apply { putString("stream",report.toString()) })
    }
}
