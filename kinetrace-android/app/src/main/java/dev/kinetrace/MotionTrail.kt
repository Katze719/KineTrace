package dev.kinetrace

import android.graphics.*
import kotlin.math.*

// Positions and history are always in upright analysis pixels. The viewport
// (including a square crop or camera roll) is applied once, after compositing.
internal class SceneMotion(private val width: Int, private val height: Int) {
    private val last = FloatArray(4)
    val delta = Matrix()
    fun update(frame: FloatArray) {
        delta.setScale(exp(frame[22]-last[3]),exp(frame[22]-last[3]),width*.5f,height*.5f)
        delta.postRotate(Math.toDegrees((frame[21]-last[2]).toDouble()).toFloat(),width*.5f,height*.5f)
        delta.postTranslate((frame[19]-last[0])*width,(frame[20]-last[1])*height)
        frame.copyInto(last,0,19,23)
    }
}

internal class MotionTrail(private val w: Int, private val h: Int) {
    // At most two seconds at 120 Hz, with no per-frame point allocations.
    private val samples = FloatArray(4+8*241) // Layout shared with trail.cpp.
    private var lastTime = 0L
    private var count = 0
    private val unit = min(w,h)/360f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val dash = DashPathEffect(floatArrayOf(5*unit,5*unit),0f)
    private val prediction = Path()

    fun clear() { count = 0 }

    fun add(time: Long, frame: FloatArray, duration: Long) {
        val elapsed = if (count == 0) 0 else (time-lastTime).toInt()
        count = Native.trail(samples,count,frame,elapsed,duration.toInt(),w,h)
        lastTime = time
    }

    fun draw(canvas: Canvas, frame: FloatArray, options: EffectSettings) {
        if (count == 0) return
        val end = 4+8*(count-1)
        val x = samples[end]
        val y = samples[end+1]
        for (pass in 0..2) {
            val color = if (pass == 2) 6 else 5
            val alpha = options.strength * when (pass) { 0 -> 58; 1 -> 185; else -> 255 }
            val width = unit * when (pass) { 0 -> 10f; 1 -> 5f; else -> 1.8f }
            for (i in 12..end step 8) {
                paint.color = ((alpha*samples[i+7]).toInt() shl 24) or samples[i+color].toInt()
                paint.strokeWidth = width*samples[i+4]
                canvas.drawLine(samples[i-8],samples[i-7],samples[i],samples[i+1],paint)
            }
        }
        paint.color = Color.WHITE
        paint.alpha = (options.strength*235).toInt()
        paint.strokeWidth = 2*unit
        paint.pathEffect = dash
        prediction.rewind()
        prediction.moveTo(x,y)
        prediction.lineTo(x+frame[23]*w*.15f,y+frame[24]*h*.15f)
        canvas.drawPath(prediction,paint)
        paint.pathEffect = null
        canvas.drawCircle(x,y,4*unit,paint)
        if (options.speed) {
            val text = "${samples[end+3].roundToInt()} px/s"
            paint.style = Paint.Style.FILL
            paint.textSize = 14*unit
            val length = paint.measureText(text)
            val left = (x+10*unit).coerceAtMost(w-length-6*unit)
            val baseline = max(20*unit,y-10*unit)
            paint.color = 0xd009131e.toInt()
            canvas.drawRoundRect(left-4*unit,baseline-15*unit,left+length+4*unit,baseline+4*unit,4*unit,4*unit,paint)
            paint.color = Color.WHITE
            canvas.drawText(text,left,baseline,paint)
            paint.style = Paint.Style.STROKE
        }
    }
}
