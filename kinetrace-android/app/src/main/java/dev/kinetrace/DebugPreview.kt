package dev.kinetrace

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.*
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import java.nio.ByteBuffer

// Native codes select the luma buffer in kinetrace.h. The Kalman estimate
// already travels with each frame, and the mask comes from the mask worker.
internal enum class PreviewStage(val label: Int, val nativeCode: Int = 0) {
    CAMERA(R.string.debug_normal),
    INPUT(R.string.debug_input,1),
    DENOISE(R.string.debug_denoise,2),
    BRIGHTNESS(R.string.debug_brightness,3),
    FLOW(R.string.debug_flow,4),
    KALMAN(R.string.debug_kalman,3),
    MASK(R.string.debug_mask),
    VISION(R.string.live_vision,4)
}

internal fun Activity.pickDebugView(current: PreviewStage, select: (PreviewStage) -> Unit) {
    val options = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val dialog = AlertDialog.Builder(this).setTitle(R.string.debug_view)
        .setView(ScrollView(this).apply { addView(options) })
        .setNegativeButton(android.R.string.cancel,null)
        .create()
    val padding = (resources.displayMetrics.density*12).toInt()
    options.setPadding(padding,0,padding,0)
    for (pair in PreviewStage.entries.chunked(2)) {
        val row = LinearLayout(this)
        for (stage in pair) {
            val choice = RadioButton(this).apply {
                setText(stage.label)
                textSize = 14f
                minHeight = padding*4
                isChecked = stage == current
                setOnClickListener {
                    dialog.dismiss()
                    if (stage != current) select(stage)
                }
            }
            row.addView(choice,LinearLayout.LayoutParams(0,-2,1f))
        }
        options.addView(row)
    }
    dialog.show()
}

internal class DebugPreview(private val context: Context, val stage: PreviewStage, w: Int, h: Int, val gpu: Boolean = false) {
    val vision = if (stage == PreviewStage.VISION) LiveVision(context) else null
    private val image = if (stage.nativeCode == 0) null else Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8)
    val pixels = image?.let { ByteBuffer.allocateDirect(it.byteCount) }
    val stride = image?.rowBytes ?: 0
    // Camera thread writes gain, count, velocity and up to 32 pairs of endpoints.
    val stats = FloatArray(4 + 32*4)
    private val ui = FloatArray(stats.size)
    private val density = context.resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 2*density
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12*density }
    private val area = Rect()
    private val title = context.getString(stage.label)
    private var caption = title
    private var initialized = false

    // The UI copies the pending frame before MainActivity releases the slot.
    // onDraw never reads a buffer that the camera can be writing to.
    fun publish() {
        if (!gpu && image != null && pixels != null) {
            pixels.rewind()
            image.copyPixelsFromBuffer(pixels)
        }
        // A quiet frame reuses the tracked pose. Keep its last measured
        // vectors until the next real update, including an empty one.
        if ((stage == PreviewStage.FLOW || vision != null) && stats[1] < 0f) {
            if (initialized) return
            stats[1] = 0f
        }
        if (!initialized || stats[0] != ui[0] || stats[1] != ui[1]) {
            val info = when (stage) {
                PreviewStage.INPUT -> "${image!!.width}×${image.height}"
                PreviewStage.DENOISE, PreviewStage.BRIGHTNESS ->
                    if (stats[0] == 0f) context.getString(R.string.debug_bypass)
                    else if (stage == PreviewStage.BRIGHTNESS) context.getString(R.string.debug_gain,stats[0])
                    else null
                PreviewStage.FLOW -> context.getString(R.string.debug_points,stats[1].toInt())
                PreviewStage.KALMAN -> context.getString(R.string.debug_velocity)
                else -> null
            }
            caption = if (info == null) title else "$title  ·  $info"
        }
        stats.copyInto(ui)
        initialized = true
    }

    fun draw(canvas: Canvas, width: Int, height: Int, frame: FloatArray, mask: MaskShape?,
             locked: Boolean = false) {
        if (!gpu) canvas.drawColor(Color.BLACK)
        if (!initialized) return
        val w = width.toFloat()
        val h = height.toFloat()
        area.set(0,0,width,height)
        paint.color = Color.WHITE
        val bitmap = if (stage == PreviewStage.MASK) mask?.binary else image
        if (!gpu && bitmap != null) canvas.drawBitmap(bitmap,null,area,paint)
        val needsTarget = locked && (stage == PreviewStage.MASK || stage == PreviewStage.KALMAN)
        if (bitmap == null || needsTarget) {
            val message = context.getString(when {
                needsTarget -> R.string.debug_locked
                frame[8] == 0f -> R.string.debug_mask_empty
                else -> R.string.debug_mask_wait
            })
            canvas.drawText(message,(w-paint.measureText(message))/2,h/2,paint)
        }
        val mint = 0xff44f5bf.toInt()
        when (stage) {
            PreviewStage.FLOW, PreviewStage.VISION -> {
                for (i in 0 until ui[1].toInt()) {
                    val offset = 4+4*i
                    val x = ui[offset+2]*w
                    val y = ui[offset+3]*h
                    line.color = 0xffffb649.toInt()
                    canvas.drawLine(ui[offset]*w,ui[offset+1]*h,x,y,line)
                    paint.color = Color.BLACK
                    canvas.drawCircle(x,y,3*density,paint)
                    paint.color = mint
                    canvas.drawCircle(x,y,2*density,paint)
                }
            }
            PreviewStage.KALMAN -> if (frame[8] == 1f || frame[8] == 2f) {
                val x = (frame[0]+frame[2]/2)*w
                val y = (frame[1]+frame[3]/2)*h
                line.color = if (frame[8] == 1f) mint else 0xffffce58.toInt()
                canvas.drawRect(frame[0]*w,frame[1]*h,(frame[0]+frame[2])*w,(frame[1]+frame[3])*h,line)
                canvas.drawCircle(x,y,4*density,line)
                line.color = 0xffffb649.toInt()
                canvas.drawLine(x,y,x+ui[2]*w*.1f,y+ui[3]*h*.1f,line)
            }
            else -> Unit
        }
        if (vision != null) return
        val pad = 8*density
        paint.color = 0xdf0c151d.toInt()
        canvas.drawRoundRect(pad,pad,3*pad+paint.measureText(caption),4.5f*pad,pad/2,pad/2,paint)
        paint.color = Color.WHITE
        canvas.drawText(caption,2*pad,3.25f*pad,paint)
    }
}
