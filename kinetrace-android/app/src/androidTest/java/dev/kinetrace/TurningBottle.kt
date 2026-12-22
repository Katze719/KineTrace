package dev.kinetrace

import android.graphics.*
import java.nio.ByteBuffer
import kotlin.math.*

/** A high contrast label on a dark, low contrast subject turning through 90 degrees. */
internal fun turningBottle(model: EdgeModel, report: StringBuilder) {
    val bitmap = Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888)
    val pixels = ByteBuffer.allocateDirect(640*360*4)
    val canvas = Canvas(bitmap)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val glass = LinearGradient(-48f,0f,48f,0f,
        intArrayOf(0xff183c40.toInt(),0xff538281.toInt(),0xff214b4c.toInt()),null, Shader.TileMode.CLAMP)
    val body = Path().apply {
        moveTo(-20f,-145f)
        lineTo(-20f,-96f)
        cubicTo(-20f,-69f,-48f,-80f,-48f,-42f)
        lineTo(-48f,124f)
        quadTo(-48f,142f,-32f,142f)
        lineTo(32f,142f)
        quadTo(48f,142f,48f,124f)
        lineTo(48f,-42f)
        cubicTo(48f,-80f,20f,-69f,20f,-96f)
        lineTo(20f,-145f)
        close()
    }
    val renderer = MaskRenderer()
    var hits = 0
    for (i in 0..19) {
        val angle = ((i-3)*7.5f).coerceIn(0f,90f)
        val x = 300f + 36f*sin(i*.2f)
        canvas.drawColor(0xff443e38.toInt())
        paint.color = 0xff241c1a.toInt()
        canvas.drawRect(0f,240f,640f,360f,paint)
        canvas.save()
        canvas.translate(x,180f)
        canvas.rotate(-angle)
        paint.shader = glass
        canvas.drawPath(body,paint)
        paint.shader = null
        paint.color = 0xff3756a2.toInt()
        canvas.drawRect(-22f,-155f,22f,-131f,paint)
        paint.color = 0xffd0cabe.toInt()
        canvas.drawRect(-48f,-10f,48f,85f,paint)
        paint.color = 0xff1a3830.toInt()
        paint.textSize = 25f
        canvas.drawText("WATER",-43f,44f,paint)
        canvas.restore()
        pixels.clear()
        bitmap.copyPixelsToBuffer(pixels)
        val prompt = when (i) {
            0 -> Prompt(floatArrayOf(.4f,.47f,.132f,.2f), x/640,.57f,false)
            19 -> Prompt(floatArrayOf(.4f,.4f,.132f,.2f), (x+25)/640,.5f,false)
            else -> null
        }
        if (i == 0) {
            var labelOnly = false
            val detail = checkNotNull(prompt).copy(detail = true)
            model.track(pixels,640,360,9500L,detail) { box, score, iou, w, h, mask ->
                val shape = renderer.render(box,score,iou,w,h,mask)
                fun covers(y: Int) = shape != null && Color.alpha(shape.bitmap.getPixel(x.toInt(),y)) > 0
                labelOnly = covers((detail.y*h).toInt()) && !covers(70) && !covers(295)
            }
            check(labelOnly) { "Detail tap did not isolate the label" }
            report.appendLine("Detail tap isolated the bottle label")
        }
        model.track(pixels,640,360,10000L+i*160,prompt) { box, score, iou, w, h, mask ->
            val shape = renderer.render(box,score,iou,w,h,mask)
            val rad = angle*PI/180
            fun covers(d: Int): Boolean {
                val u = (x+d*sin(rad)).roundToInt()
                val v = (180+d*cos(rad)).roundToInt()
                return shape != null && Color.alpha(shape.bitmap.getPixel(u,v))>0
            }
            val whole = covers(-110) && covers(115)
            if (i == 0) check(whole) { "The same tap in Object mode missed the neck or base" }
            if (whole) hits++
            else report.appendLine("Incomplete silhouette at $angle degrees")
        }
    }
    report.appendLine("turning bottle, neck and base covered $hits/20")
    check(hits>=18) { "Tracked a detail instead of the full subject" }
}
