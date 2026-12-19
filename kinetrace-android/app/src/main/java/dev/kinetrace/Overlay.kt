package dev.kinetrace

import android.content.Context
import android.graphics.*
import android.os.Trace
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

internal class Overlay(context: Context, private val select: (FloatArray) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2
    }
    private var down: PointF? = null
    private var drag: RectF? = null
    private val data = FloatArray(12)
    var sensorTime = 0L
    var realtime = false
    var showCrop = false
        set(value) {
            field = value
            invalidate()
        }
    private var inputTime = 0L

    fun show(frame: FloatArray, stamp: Long, input: Long) {
        inputTime = input
        frame.copyInto(data)
        sensorTime = stamp
        invalidate()
    }

    private fun box(a: PointF, b: PointF): RectF {
        val w = abs(a.x-b.x)
        val h = abs(a.y-b.y)
        if (w >= .025f && h >= .025f) return RectF(min(a.x,b.x),min(a.y,b.y),max(a.x,b.x),max(a.y,b.y))
        val x = (a.x-.066f).coerceIn(0f,.868f)
        val y = (a.y-.1f).coerceIn(0f,.8f)
        return RectF(x,y,x+.132f,y+.2f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val p = PointF((event.x/width).coerceIn(0f,1f), (event.y/height).coerceIn(0f,1f))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> down = p
            MotionEvent.ACTION_MOVE -> down?.let { drag = box(it,p) }
            MotionEvent.ACTION_UP -> {
                down?.let {
                    val r = box(it,p)
                    select(floatArrayOf(r.left,r.top,r.width(),r.height()))
                }
                drag = null
                down = null
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> { drag = null; down = null }
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }

    override fun onDraw(canvas: Canvas) {
        if (sensorTime == 0L) return
        Trace.beginSection("preview overlay")
        try {
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            Trace.setCounter("input to overlay us", (now-inputTime)/1000)
            if (realtime && sensorTime <= inputTime) Trace.setCounter("preview age us", (now-sensorTime)/1000)
            fun rect(x: Float, y: Float, w: Float, h: Float, color: Int) {
                paint.color = color
                canvas.drawRect(x*width,y*height,(x+w)*width,(y+h)*height,paint)
            }
            if (showCrop) rect(data[4],data[5],data[6],data[7],Color.WHITE)
            if (data[8]>0) rect(data[0],data[1],data[2],data[3],if(data[8]==1f) 0xff44f5bf.toInt() else Color.YELLOW)
            drag?.let { rect(it.left,it.top,it.width(),it.height(), Color.CYAN) }
        } finally {
            Trace.endSection()
        }
    }
}
