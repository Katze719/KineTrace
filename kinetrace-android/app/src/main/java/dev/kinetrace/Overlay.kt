package dev.kinetrace

import android.content.Context
import android.graphics.*
import android.os.Trace
import android.view.MotionEvent
import android.view.View
import kotlin.math.*

internal class Overlay(context: Context, private val select: (Prompt) -> Unit) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 2
    }
    private var down: PointF? = null
    private var drag: RectF? = null
    private val data = FloatArray(POSE_SIZE)
    private var shape: MaskShape? = null
    private var debug: DebugPreview? = null
    private var selecting: Prompt? = null
    private var uncertain = false
    private val tint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val pose = MaskTransform()
    val viewport = Matrix()
    private val inverse = Matrix()
    private val pointer = FloatArray(2)
    private val squareBounds = Rect()
    var bounds: Rect? = null
        private set
    private var stabilized = false
    var effects: SubjectEffects? = null
    private var source: Bitmap? = null
    var gpu = false
    var gpuEffect: EffectSettings? = null
    private val options get() = gpuEffect ?: effects?.options
    @Volatile var divider = .5f
        private set
    private var dividing = false
    private val comparing get() = options?.let { it.lock && it.compare } == true &&
        debug == null && stabilized && (gpu || source != null)
    private val split get() = (bounds?.left ?: 0) + divider*(bounds?.width() ?: width)
    private val original = Paint(Paint.FILTER_BITMAP_FLAG)
    private val full = Rect()

    val canSavePhoto get() = if (gpu) {
        gpuEffect?.mode == EffectMode.ECHO && shape?.binary != null && data[8] == 1f
    } else source != null && effects?.let {
        it.options.mode == EffectMode.ECHO && it.backgroundStrength > 0f
    } == true

    fun actionPhoto(): Bitmap? {
        val bitmap = source ?: return null
        val fx = effects ?: return null
        if (!canSavePhoto) return null
        val photo = bitmap.copy(Bitmap.Config.ARGB_8888,true)
        fx.drawPreview(Canvas(photo),data,bitmap)
        return photo
    }

    private fun drawComparison(canvas: Canvas) {
        if (!comparing) return
        val x = split
        val r = resources.displayMetrics.density
        full.set(0,0,width,height)
        canvas.save()
        canvas.clipRect(0f,0f,x,height.toFloat())
        source?.let { canvas.drawBitmap(it,null,full,original) }
        canvas.restore()
        original.color = Color.WHITE
        canvas.drawRect(x-r,0f,x+r,height.toFloat(),original)
        canvas.drawCircle(x,height*.5f,11*r,original)
        original.color = 0xff0c151d.toInt()
        canvas.drawRect(x-r,height*.5f-5*r,x+r,height*.5f+5*r,original)
    }

    // Texture, tracking cues and touch input share one source-to-view map.
    fun frameView(frame: FloatArray, live: Boolean, square: Boolean) {
        viewport.reset()
        inverse.reset()
        bounds = null
        stabilized = live && width>0 && height>0 && frame[6]>0 && frame[7]>0
        if (!stabilized) return
        val side = min(width,height)
        if (square) {
            squareBounds.set((width-side)/2,(height-side)/2,(width+side)/2,(height+side)/2)
            bounds = squareBounds
        }
        val w = if (square) side else width
        val h = if (square) side else height
        viewport.setTranslate(-(frame[4]+frame[6]/2)*width,-(frame[5]+frame[7]/2)*height)
        viewport.postRotate(-Math.toDegrees(frame[17].toDouble()).toFloat())
        viewport.postScale(w/(frame[6]*width),h/(frame[7]*height))
        viewport.postTranslate(width/2f,height/2f)
        viewport.invert(inverse)
    }

    var sensorTime = 0L
    var realtime = false
    var showCrop = false
        set(value) {
            field = value
            invalidate()
        }
    private var inputTime = 0L

    fun clearDebug() {
        debug = null
        source = null
        effects?.clear()
        shape = null
        invalidate()
    }

    fun show(frame: FloatArray, stamp: Long, input: Long, mask: MaskShape?, pending: Prompt?,
             weak: Boolean, preview: DebugPreview?, image: Bitmap? = null) {
        debug = preview
        source = image
        effects?.let { trace("effect update") { it.update(stamp/1000,frame,mask?.binary) { image } } }
        shape = mask
        selecting = pending
        uncertain = weak
        preview?.vision?.measure(frame,stamp,input,realtime)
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
        if (!isEnabled) {
            drag = null
            down = null
            return false
        }
        if (event.actionMasked==MotionEvent.ACTION_DOWN &&
            debug?.vision == null && bounds?.contains(event.x.toInt(),event.y.toInt())==false) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            dividing = comparing && abs(event.x-split) < 22*resources.displayMetrics.density
        }
        if (dividing) {
            divider = ((event.x-(bounds?.left ?: 0))/(bounds?.width() ?: width)).coerceIn(.04f,.96f)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL)
                dividing = false
            invalidate()
            return true
        }
        pointer[0] = event.x
        pointer[1] = event.y
        if (debug?.stage == PreviewStage.VISION) {
            if (debug?.vision?.mapTouch(pointer,width,height,down != null) != true) return false
        } else if (!comparing || event.x >= split) inverse.mapPoints(pointer)
        val p = PointF((pointer[0]/width).coerceIn(0f,1f), (pointer[1]/height).coerceIn(0f,1f))
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> down = p
            MotionEvent.ACTION_MOVE -> down?.let { drag = box(it,p) }
            MotionEvent.ACTION_UP -> {
                down?.let {
                    val r = box(it,p)
                    val area = abs(it.x-p.x)>=.025f && abs(it.y-p.y)>=.025f
                    select(Prompt(floatArrayOf(r.left,r.top,r.width(),r.height()),
                        if (area) r.centerX() else it.x, if (area) r.centerY() else it.y, area))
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
        val saved = canvas.save()
        Trace.beginSection("preview overlay")
        try {
            val now = android.os.SystemClock.elapsedRealtimeNanos()
            Trace.setCounter("overlay camera frame",sensorTime/1000)
            Trace.setCounter("input to overlay us", (now-inputTime)/1000)
            if (realtime && sensorTime <= inputTime) Trace.setCounter("preview age us", (now-sensorTime)/1000)
            fun rect(x: Float, y: Float, w: Float, h: Float, color: Int) {
                paint.color = color
                canvas.drawRect(x*width,y*height,(x+w)*width,(y+h)*height,paint)
            }
            debug?.let {
                if (it.vision != null) {
                    it.vision.draw(canvas,width,height,data,shape,source,effects,it,viewport,bounds,drag)
                    return
                }
                it.draw(canvas,width,height,data,shape,locked = !isEnabled)
                drag?.let { r -> rect(r.left,r.top,r.width(),r.height(),Color.CYAN) }
                return
            }
            if (showCrop && !stabilized) {
                canvas.save()
                canvas.rotate(Math.toDegrees(data[17].toDouble()).toFloat(),
                    (data[4]+data[6]/2)*width,(data[5]+data[7]/2)*height)
                rect(data[4],data[5],data[6],data[7],Color.WHITE)
                canvas.restore()
            }
            bounds?.let { canvas.clipRect(it) }
            val layer = canvas.save()
            canvas.concat(viewport)
            effects?.let { fx ->
                canvas.save()
                canvas.scale(width.toFloat()/fx.w,height.toFloat()/fx.h)
                fx.drawPreview(canvas,data,source)
                canvas.restore()
            }
            val point = selecting
            val bitmap = shape?.bitmap
            val mint = 0xff44f5bf.toInt()
            val color = if (data[8]==1f && !uncertain) mint else 0xffffce58.toInt()
            val showCue = options == null || data[8] == 2f ||
                (options?.needsMask == true && shape?.binary == null)
            if (point != null) {
                val r = resources.displayMetrics.density
                paint.color = mint
                canvas.drawCircle(point.x*width,point.y*height,r*(7f+3f*sin(now/100000000.0).toFloat()),paint)
                paint.style = Paint.Style.FILL
                canvas.drawCircle(point.x*width,point.y*height,r*3,paint)
                paint.style = Paint.Style.STROKE
                postInvalidateOnAnimation()
            } else if (showCue && (data[8]==1f || data[8]==2f)) {
                if (bitmap == null) rect(data[0],data[1],data[2],data[3],color)
                else if (!gpu) {
                    tint.color = color
                    canvas.drawBitmap(bitmap,pose.at(data,bitmap,width,height),tint)
                }
            }
            drag?.let { rect(it.left,it.top,it.width(),it.height(), Color.CYAN) }
            canvas.restoreToCount(layer)
            drawComparison(canvas)
        } finally {
            Trace.endSection()
            canvas.restoreToCount(saved)
        }
    }
}
