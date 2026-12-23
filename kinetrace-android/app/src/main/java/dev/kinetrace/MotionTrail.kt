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
    private val times = LongArray(241)
    private val points = FloatArray(2*times.size)
    private val speed = FloatArray(times.size)
    private val acceleration = FloatArray(times.size)
    private var count = 0
    private val unit = min(w,h)/360f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val dash = DashPathEffect(floatArrayOf(5*unit,5*unit),0f)
    private val hsv = floatArrayOf(0f,.85f,1f)
    private val prediction = Path()

    fun clear() { count = 0 }

    fun add(time: Long, frame: FloatArray, delta: Matrix, duration: Long) {
        var first = if (count == times.size) 1 else 0
        while (first < count && time-times[first] > duration) first++
        if (first > 0) {
            points.copyInto(points,0,2*first,2*count)
            times.copyInto(times,0,first,count)
            speed.copyInto(speed,0,first,count)
            acceleration.copyInto(acceleration,0,first,count)
            count -= first
        }
        delta.mapPoints(points,0,points,0,count)
        val i = count++
        val x = (frame[0]+frame[2]/2)*w
        val y = (frame[1]+frame[3]/2)*h
        points[2*i] = x
        points[2*i+1] = y
        times[i] = time
        val dt = if (i == 0) 0f else (time-times[i-1])*1e-6f
        speed[i] = if (dt <= 0f) 0f else hypot(x-points[2*i-2],y-points[2*i-1])/dt
        acceleration[i] = if (i < 2 || dt <= 0f) 0f else
            (abs(speed[i]-speed[i-1])/(dt*w*5)).coerceAtMost(1f)
    }

    fun draw(canvas: Canvas, frame: FloatArray, options: EffectSettings) {
        if (count == 0) return
        val end = count-1
        val x = points[2*end]
        val y = points[2*end+1]
        for (pass in 0..2) for (i in 1..end) {
            val fade = 1f-(times[end]-times[i]).toFloat()/options.durationUs
            hsv[0] = 184f-167f*(speed[i]/w).coerceIn(0f,1f)
            hsv[1] = if (pass == 2) .22f else .93f
            val alpha = when (pass) { 0 -> 58; 1 -> 185; else -> 255 }
            paint.color = Color.HSVToColor((alpha*fade*options.strength).toInt(),hsv)
            paint.strokeWidth = unit*(1f+acceleration[i]) * when (pass) {
                0 -> 10f
                1 -> 5f
                else -> 1.8f
            }
            canvas.drawLine(points[2*i-2],points[2*i-1],points[2*i],points[2*i+1],paint)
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
            val text = "${speed[end].roundToInt()} px/s"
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
