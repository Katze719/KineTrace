package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import java.nio.ByteBuffer

internal fun checkDebugPreview(context: Context) {
    val w = 640
    val h = 360
    val result = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(result)
    val frame = FloatArray(19)
    frame[0] = .25f
    frame[1] = .25f
    frame[2] = .5f
    frame[3] = .5f
    frame[8] = 1f
    val mask = ByteBuffer.allocateDirect(w*h*4)
    for (y in 90 until 270) for (x in 160 until 480) mask.put((y*w+x)*4, -1)
    val bounds = RectF(.25f,.25f,.75f,.75f)
    val renderer = MaskRenderer()
    check(checkNotNull(renderer.render(bounds,1f,1f,w,h,mask)).binary == null)
    mask.rewind()
    val shape = checkNotNull(renderer.render(bounds,1f,1f,w,h,mask,keepBinary = true))
    for (stage in PreviewStage.entries.filter { it != PreviewStage.CAMERA }) {
        val view = DebugPreview(context,stage,w,h)
        view.pixels?.put(ByteArray(h*view.stride) { 64 })
        if (stage == PreviewStage.FLOW) {
            view.stats[1] = 1f
            floatArrayOf(.4f,.5f,.5f,.5f).copyInto(view.stats,4)
        }
        view.publish()
        // A subsequent camera write must not change the UI snapshot.
        view.stats.fill(0f)
        view.pixels?.put(0,0)
        canvas.drawColor(Color.RED)
        view.draw(canvas,w,h,frame,shape)
        val gray = Color.rgb(64,64,64)
        check(result.getPixel(0,0) == if (stage == PreviewStage.MASK) Color.BLACK else gray)
        when (stage) {
            PreviewStage.MASK -> check(result.getPixel(320,180) == Color.WHITE)
            PreviewStage.FLOW -> check(Color.green(result.getPixel(320,180)) > 200)
            PreviewStage.KALMAN -> check(Color.green(result.getPixel(160,180)) > 200)
            else -> check(result.getPixel(320,180) == gray)
        }
    }
}
