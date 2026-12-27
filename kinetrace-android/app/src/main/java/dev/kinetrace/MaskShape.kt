package dev.kinetrace

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import java.nio.ByteBuffer

internal class MaskShape(val bitmap: Bitmap, val box: FloatArray, val quality: Float,
                         val foreground: ByteArray, val binary: Bitmap? = null)

// Convert the SDK-owned RGBA image before closing it. The resulting alpha
// bitmap can be tinted in the preview without touching the camera surface.
internal class MaskRenderer(private val reuse: Boolean = false) {
    // Only the GL path can recycle planes. All CPU consumers and GL uploads
    // finish on the camera handler. HWUI never sees these mutable pixels.
    private val planes = arrayOfNulls<Bitmap>(4)
    private fun plane(slot: Int, w: Int, h: Int): Bitmap {
        val existing = planes[slot]
        if (existing != null && existing.width == w && existing.height == h) return existing
        return Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8).also { if (reuse) planes[slot] = it }
    }

    fun render(bounds: RectF, score: Float, quality: Float, w: Int, h: Int, mask: ByteBuffer,
               keepBinary: Boolean = false, held: MaskShape? = null): MaskShape? {
        if (!(score > 0 && quality >= .45f) || bounds.isEmpty) return null
        if (w <= 0 || h <= 0 || mask.remaining().toLong() != w.toLong()*h*4) return null
        val b = RectF(bounds)
        if (!b.intersect(0f,0f,1f,1f) || b.width()*b.height() > .93f) return null
        val slot = if (held != null && held.bitmap === planes[0]) 2 else 0
        val bitmap = plane(slot,w,h)
        val binary = if (keepBinary) plane(slot+1,w,h) else null
        val source = if (mask.isDirect) mask else ByteBuffer.allocateDirect(mask.remaining()).apply {
            put(mask.duplicate())
            flip()
        }
        val box = floatArrayOf(b.left,b.top,b.width(),b.height())
        val region = ByteArray(32*32)
        if (Native.renderMask(source,source.position(),bitmap,binary,box,region) < 24) return null
        return MaskShape(bitmap,box,quality,region,binary)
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
