package dev.kinetrace

import android.app.Activity
import android.app.Instrumentation
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.os.Bundle
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** No camera access. Exercise both prompts and a dimmed moving subject on the packaged clip. */
@androidx.media3.common.util.UnstableApi
class MaskBenchmark : Instrumentation() {
    private var gpu = false
    override fun onCreate(arguments: Bundle?) {
        gpu = arguments?.getString("gpu") == "true"
        start()
    }

    override fun onStart() {
        val report = StringBuilder()
        val result = runCatching {
            val ctx = targetContext
            checkRecordings(ctx)
            report.appendLine("Recording versions and isolated deletion passed")
            checkStabilization(ctx)
            report.appendLine("Rotation and preview mapping passed")
            val start = SystemClock.elapsedRealtime()
            EdgeModel(ctx, gpu).use { model ->
                report.appendLine("load ${SystemClock.elapsedRealtime()-start} ms")
                val video = MediaMetadataRetriever()
                try {
                    ctx.resources.openRawResourceFd(R.raw.demo_original).use {
                        video.setDataSource(it.fileDescriptor, it.startOffset, it.length)
                    }
                    val renderer = MaskRenderer()
                    val pixels = ByteBuffer.allocateDirect(640*360*4)
                    val input = Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(input)
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    val dark = ColorMatrixColorFilter(ColorMatrix().apply { setScale(.48f,.48f,.48f,1f) })
                    for (drag in listOf(false,true)) {
                        val times = mutableListOf<Long>()
                        var hits = 0
                        for (i in 0..20) {
                            val frame = video.getFrameAtTime(i*150000L, MediaMetadataRetriever.OPTION_CLOSEST)!!
                            paint.colorFilter = if (drag) dark else null
                            canvas.drawBitmap(frame,null,Rect(0,0,640,360),paint)
                            frame.recycle()
                            pixels.clear()
                            input.copyPixelsToBuffer(pixels)
                            val prompt = if (i==0) Prompt(floatArrayOf(.029f,.522f,.113f,.111f), .085f,.574f,drag) else null
                            val now = SystemClock.elapsedRealtime()
                            val pts = (if (drag) 5000L else 100L)+i*150
                            model.track(pixels,640,360,pts,prompt) { box, score, iou, w, h, mask ->
                                check(w==640 && h==360)
                                val shape = renderer.render(box,score,iou,w,h,mask)
                                // Same trajectory as tests/showcase/render.py.
                                val t = ((i*4.5-12)/272).coerceIn(0.0,1.0)
                                val expected = (82+795*(t-sin(2*PI*t)/(2*PI)))/960
                                if (shape != null && shape.foreground.any { it.toInt()!=0 } &&
                                    abs(box.centerX()-expected)<.045 && abs(box.centerY()-.574)<.05) hits++
                            }
                            times.add(SystemClock.elapsedRealtime()-now)
                        }
                        report.appendLine("drag=$drag dim=$drag hits=$hits/${times.size} first_ms=${times.first()} median_ms=${times.sorted()[10]}")
                        check(hits>=16) { "Lost the moving demo car" }
                    }
                } finally { video.release() }
                turningBottle(model, report)
            }
        }
        result.exceptionOrNull()?.let { report.append(it.stackTraceToString()) }
        finish(if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED,
               Bundle().apply { putString("stream",report.toString()) })
    }
}
