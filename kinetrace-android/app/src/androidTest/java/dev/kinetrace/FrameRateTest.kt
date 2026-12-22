package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Replay a moving circle through the actual asynchronous worker at camera
// cadence. This isolates mask throughput from camera and display GPU costs.
internal fun checkMaskCadence(context: Context, report: StringBuilder) {
    val thread = HandlerThread("test-camera").apply { start() }
    val handler = Handler(thread.looper)
    val done = CountDownLatch(1)
    val input = Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(input)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val pose = FloatArray(19).apply { this[8]=1f; this[9]=1f; this[12]=1f; this[18]=1f }
    val fps = 60
    val warmup = fps * 2
    val seconds = 5
    val end = warmup + fps * seconds
    var last = 0L
    var hits = 0
    var masks = 0
    var ordered = true
    fun center(i: Int) = 320f - 3f * (abs(i%240-120)-60)
    val worker = MaskWorker(context,handler,640,360,null) { stamp,_,shape ->
        val i = ((stamp-1)*fps/1000000000L).toInt()
        ordered = ordered && stamp > last
        last = stamp
        if (i in warmup until end) {
            masks++
            if (abs((shape.box[0]+shape.box[2]/2)*640-center(i)) < 20f) hits++
        }
        true
    }
    val start = SystemClock.uptimeMillis()
    val tick = object : Runnable {
        var i = 0
        override fun run() {
            if (i == end) {
                handler.postDelayed({ worker.close(); done.countDown() },500)
                return
            }
            val now = SystemClock.elapsedRealtime()
            val x = center(i)
            val tap = if (i==0) Prompt(floatArrayOf((x-42)/640,138f/360,84f/640,84f/360),
                x/640,.5f,true) else null
            val pixels = worker.acquire(now,tap,0)
            if (pixels != null) {
                canvas.drawColor(0xffbfdfdc.toInt())
                paint.color = 0xffc33c2c.toInt()
                canvas.drawCircle(x,180f,42f,paint)
                paint.color = 0xffffb6a0.toInt()
                canvas.drawCircle(x-14,166f,8f,paint)
                pixels.clear()
                input.copyPixelsToBuffer(pixels)
            }
            worker.submit(pixels,1+(i*1000000000L+fps-1)/fps,tap,pose,0,now)
            i++
            handler.postAtTime(this,start+i*1000L/fps)
        }
    }
    handler.post(tick)
    try {
        check(done.await(15,TimeUnit.SECONDS))
        report.appendLine("Moving circle input_fps=$fps seconds=$seconds masks_per_s=${masks.toFloat()/seconds} hits=$hits/$masks")
        check(ordered && masks > 0 && hits*10 >= masks*9)
    } finally {
        thread.quitSafely()
    }
}

internal fun checkFrameRates() {
    val normal = android.util.Range(30,30)
    val fast = android.util.Range(30,60)
    val fixed = android.util.Range(60,60)
    val rates = arrayOf(normal,fixed,fast,android.util.Range(120,120))
    val slowNs = 33333333L
    val fastNs = 16666667L
    check(previewRate(rates,normal,fastNs,fastNs) == fast)
    check(previewRate(rates,normal,slowNs,fastNs) == normal)
    check(previewRate(rates,normal,fastNs,slowNs) == normal)
    check(previewRate(rates,normal,0L,fastNs) == normal)
    check(previewRate(arrayOf(normal),normal,fastNs,fastNs) == normal)
    check(previewRate(arrayOf(normal,fixed),normal,fastNs,fastNs) == fixed)
    check(maskIntervalMs(0,0f) == 67L && maskIntervalMs(1,0f) == 150L)
    check(maskIntervalMs(2,0f) == 300L && maskIntervalMs(3,0f) == 500L)
    check(maskIntervalMs(0,2f) == 300L)
    val pace = MaskPacer()
    pace.measured(120)
    check(pace.interval(0,0f) == 67L)
    repeat(30) { pace.preview(it >= 6) }
    check(pace.interval(0,0f) == 150L)
    repeat(30) { pace.preview(it >= 4) }
    check(pace.interval(0,0f) == 150L)
    repeat(30) { pace.preview(true) }
    check(pace.interval(0,0f) == 67L)
    check(pace.interval(3,0f) == 500L)
}
