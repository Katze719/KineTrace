package dev.kinetrace

import android.content.Context
import android.graphics.*
import android.os.Process
import android.os.SystemClock
import kotlin.math.*

internal class LiveVision(context: Context) {
    private val labels = intArrayOf(R.string.original,R.string.vision_flow,R.string.vision_mask,R.string.vision_output)
        .map { context.getString(it) }
    private val select = context.getString(R.string.vision_select)
    private val waiting = context.getString(R.string.effect_mask_wait)
    private val density = context.resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val area = Rect()
    private val pose = MaskTransform()
    private val metrics = Array(4) { FloatArray(72) }
    private val lines = FloatArray(4*72)
    private var count = 0
    private var previous = 0L
    private var lastCpu = Process.getElapsedCpuTime()
    private var lastMeasurement = SystemClock.elapsedRealtime()
    private var cpu = 0f
    private var fps = 0f
    private val titles = Array(4) { "" }
    private val colors = intArrayOf(0xff54f0be.toInt(),0xffffbb58.toInt(),0xff6fcaff.toInt(),0xffc7a2ff.toInt())

    fun measure(frame: FloatArray, stamp: Long, input: Long, realtime: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now-lastMeasurement >= 500) {
            val current = Process.getElapsedCpuTime()
            cpu = (current-lastCpu)*100f/(now-lastMeasurement)
            lastCpu = current
            lastMeasurement = now
        }
        val sensor = realtime && stamp <= input
        val latency = (SystemClock.elapsedRealtimeNanos()-(if (sensor) stamp else input))/1e6f
        if (previous != 0L && stamp > previous) {
            val rate = 1e9f/(stamp-previous)
            fps = if (fps == 0f) rate else .85f*fps+.15f*rate
        }
        previous = stamp
        val i = count%metrics[0].size
        metrics[0][i] = fps/60
        metrics[1][i] = latency/100
        metrics[2][i] = frame[9]
        metrics[3][i] = cpu/200
        if (count++ % 5 == 0) {
            titles[0] = "${fps.roundToInt()} FPS"
            titles[1] = (if (sensor) "Age " else "UI ") + "${latency.roundToInt()} ms"
            titles[2] = "Match ${(100*frame[9]).roundToInt()}%"
            titles[3] = "CPU ${cpu.roundToInt()}%"
        }
    }

    fun scale(height: Int) = .5f*(1f-min(46*density/height,.2f))

    // Only the original pane accepts selection. Drag coordinates remain
    // clamped to it even after crossing into another pane.
    fun mapTouch(point: FloatArray, width: Int, height: Int, dragging: Boolean): Boolean {
        val s = scale(height)
        val x = (point[0]-width*(.5f-s))/s
        val y = point[1]/s
        if (!dragging && (x !in 0f..width.toFloat() || y !in 0f..height.toFloat())) return false
        point[0] = x.coerceIn(0f,width.toFloat())
        point[1] = y.coerceIn(0f,height.toFloat())
        return true
    }

    fun draw(canvas: Canvas, width: Int, height: Int, frame: FloatArray, mask: MaskShape?,
             image: Bitmap?, effects: SubjectEffects?, debug: DebugPreview, viewport: Matrix,
             bounds: Rect?, drag: RectF?) {
        if (!debug.gpu) canvas.drawColor(0xff08141b.toInt())
        val s = scale(height)
        val unit = min(density,height/300f)
        area.set(0,0,width,height)
        val binary = mask?.binary
        for (pane in 0..3) {
            canvas.save()
            canvas.translate(width*(.5f-s + (pane%2)*s),height*s*(pane/2))
            canvas.scale(s,s)
            canvas.clipRect(1,1,width-1,height-1)
            paint.color = Color.WHITE
            paint.textSize = unit*11/s
            when (pane) {
                0 -> {
                    image?.let { canvas.drawBitmap(it,null,area,paint) }
                    if (drag != null || frame[8] == 1f) {
                        paint.style = Paint.Style.STROKE
                        paint.strokeWidth = 2*unit/s
                        paint.color = colors[0]
                        canvas.drawRect((drag?.left ?: frame[0])*width,(drag?.top ?: frame[1])*height,
                            (drag?.right ?: (frame[0]+frame[2]))*width,(drag?.bottom ?: (frame[1]+frame[3]))*height,paint)
                        paint.style = Paint.Style.FILL
                    }
                }
                1 -> debug.draw(canvas,width,height,frame,mask)
                2 -> {
                    if (!debug.gpu) canvas.drawColor(Color.BLACK)
                    if (binary != null && frame[8] == 1f) {
                        if (!debug.gpu) canvas.drawBitmap(binary,pose.at(frame,binary,width,height),paint)
                    } else {
                        val hint = if (frame[8] == 0f) select else waiting
                        canvas.drawText(hint,(width-paint.measureText(hint))*.5f,height*.5f,paint)
                    }
                }
                3 -> {
                    canvas.save()
                    bounds?.let { canvas.clipRect(it) }
                    canvas.concat(viewport)
                    if (image != null) {
                        canvas.scale(width.toFloat()/image.width,height.toFloat()/image.height)
                        canvas.drawBitmap(image,0f,0f,paint)
                        effects?.drawPreview(canvas,frame,image)
                    } else if (debug.gpu && effects != null) {
                        canvas.scale(width.toFloat()/effects.w,height.toFloat()/effects.h)
                        effects.drawPreview(canvas,frame,null)
                    }
                    canvas.restore()
                }
            }
            val pad = unit*5/s
            paint.color = 0xdb09141d.toInt()
            canvas.drawRoundRect(pad,pad,3*pad+paint.measureText(labels[pane]),5*pad,pad/2,pad/2,paint)
            paint.color = Color.WHITE
            canvas.drawText(labels[pane],2*pad,3.8f*pad,paint)
            canvas.restore()
        }
        val top = height*2*s
        val span = width*.25f
        val n = min(count,metrics[0].size)
        paint.strokeWidth = unit*1.35f
        paint.textSize = min(unit*11,span/8)
        for (i in metrics.indices) {
            paint.color = colors[i]
            canvas.drawText(titles[i],span*i+6*unit,top+14*unit,paint)
            var k = 0
            for (j in 0 until n) {
                val index = (count-n+j)%metrics[i].size
                val x = span*(i+1)-6*unit-(n-j-1)*(span-12*unit)/metrics[i].size
                val y = height-4*unit-(height-top-23*unit)*metrics[i][index].coerceIn(0f,1f)
                if (j > 0) { lines[k++] = x; lines[k++] = y }
                if (j+1 < n) { lines[k++] = x; lines[k++] = y }
            }
            canvas.drawLines(lines,0,k,paint)
        }
    }
}
