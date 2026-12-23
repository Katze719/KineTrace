package dev.kinetrace

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import java.nio.ByteBuffer

internal class MaskShape(val bitmap: Bitmap, val box: FloatArray, val quality: Float,
                         val foreground: ByteArray, val binary: Bitmap? = null)

// Convert the SDK-owned RGBA image before closing it. The resulting alpha
// bitmap can be tinted in the preview without touching the camera surface.
internal class MaskRenderer {
    fun render(bounds: RectF, score: Float, quality: Float, w: Int, h: Int, mask: ByteBuffer,
               keepBinary: Boolean = false): MaskShape? {
        if (!(score > 0 && quality >= .45f) || bounds.isEmpty) return null
        if (w <= 0 || h <= 0 || mask.remaining().toLong() != w.toLong()*h*4) return null
        val b = RectF(bounds)
        if (!b.intersect(0f,0f,1f,1f) || b.width()*b.height() > .93f) return null
        val bitmap = Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8)
        val binary = if (keepBinary) Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8) else null
        val source = if (mask.isDirect) mask else ByteBuffer.allocateDirect(mask.remaining()).apply {
            put(mask.duplicate())
            flip()
        }
        val offset = source.position()
        if (Native.renderMask(source,offset,bitmap,binary) < 24) return null
        val region = ByteArray(32*32)
        for (i in region.indices) {
            val x = ((b.left+b.width()*(i%32+.5f)/32)*w).toInt()
            val y = ((b.top+b.height()*(i/32+.5f)/32)*h).toInt()
            if (x in 0 until w && y in 0 until h && source.get(offset+(y*w+x)*4) < 0) region[i] = 1
        }
        return MaskShape(bitmap,floatArrayOf(b.left,b.top,b.width(),b.height()), quality,region,binary)
    }
}

// The tracker reports a similarity transform from the last accepted mask
// to this frame, in upright analysis pixels.
internal class MaskTransform {
    private val values = FloatArray(9).apply { this[8] = 1f }
    private val matrix = Matrix()

    fun at(frame: FloatArray, bitmap: Bitmap, w: Int, h: Int): Matrix {
        values[0] = frame[13]
        values[1] = -frame[14]
        values[2] = frame[15]
        values[3] = frame[14]
        values[4] = frame[13]
        values[5] = frame[16]
        matrix.setValues(values)
        matrix.postScale(w.toFloat()/bitmap.width,h.toFloat()/bitmap.height)
        return matrix
    }
}
