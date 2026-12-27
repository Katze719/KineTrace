package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint

// No camera or file fixtures. Same changing pose and binary silhouette for
// both implementations. Report measurements separately from correctness.
internal fun effectTimings(context: Context, report: StringBuilder) {
    val w = 640
    val h = 360
    val a = Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8)
    Canvas(a).drawOval(80f,20f,245f,340f, Paint())
    val b = a.copy(Bitmap.Config.ALPHA_8,true)
    val frame = FloatArray(POSE_SIZE).apply {
        this[2] = .25f; this[3] = .75f; this[8] = 1f; this[13] = 1f
    }
    fun summarize(name: String, ns: LongArray) {
        ns.sort()
        report.appendLine("$name median_us=${ns[ns.size/2]/1000.0} p95_us=${ns[ns.size*95/100]/1000.0}")
    }
    val image = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val trail = SubjectEffects(EffectSettings(EffectMode.TRAILS,durationMs=2000),w,h)
    val samples = LongArray(300)
    val total = LongArray(samples.size)
    repeat(samples.size+100) { i ->
        frame[0] = (i%50)*.01f
        frame[19] = i*.0005f
        image.eraseColor(Color.TRANSPARENT)
        val start = System.nanoTime()
        trail.update(i*33333L,frame,null) { null }
        val update = System.nanoTime()-start
        trail.drawPreview(canvas,frame,null)
        if (i >= 100) total[i-100] = System.nanoTime()-start
        if (i >= 100) samples[i-100] = update
    }
    summarize("trail update",samples)
    summarize("trail update and draw",total)
    val masks = LongArray(120)
    val reuse = LongArray(360)
    repeat(4) { run ->
        EffectRecording(context.cacheDir,EffectSettings(EffectMode.ECHO),w,h).use { capture ->
            repeat(480) { i ->
                frame[0] = i*.001f
                val mask = if (i%8 < 4) a else b
                val start = System.nanoTime()
                capture.append((i+1)*33333000L,frame,mask)
                val elapsed = System.nanoTime()-start
                if (i%4 == 0) masks[i/4] = elapsed else reuse[(i/4)*3+i%4-1] = elapsed
            }
            capture.finish(33333)
            for (i in 0 until 480) {
                check(capture.advance(i*33333L))
                check(capture.pose[0] == i*.001f && capture.mask!!.sameAs(a))
            }
            if (run > 0) {
                summarize("record fresh",masks)
                summarize("record repeat",reuse)
            }
        }
    }
}
