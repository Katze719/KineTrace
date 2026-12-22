package dev.kinetrace

import android.graphics.Bitmap
import android.graphics.RectF
import java.nio.ByteBuffer

internal class MaskShape(val bitmap: Bitmap, val box: FloatArray, val quality: Float,
                         val foreground: ByteArray, val binary: Bitmap? = null)

// Convert the SDK-owned RGBA image before closing it. The resulting alpha
// bitmap can be tinted in the preview without touching the camera surface.
internal class MaskRenderer {
    private var bytes = ByteArray(0)
    private var alpha = ByteArray(0)
    fun render(bounds: RectF, score: Float, quality: Float, w: Int, h: Int, mask: ByteBuffer,
               keepBinary: Boolean = false): MaskShape? {
        if (!(score > 0 && quality >= .45f) || bounds.isEmpty || mask.remaining() != w*h*4) return null
        val b = RectF(bounds)
        if (!b.intersect(0f,0f,1f,1f) || b.width()*b.height() > .93f) return null
        val bitmap = Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8)
        val stride = bitmap.rowBytes
        if (bytes.size != w*h*4) bytes = ByteArray(w*h*4)
        mask.get(bytes)
        if (alpha.size != stride*h) alpha = ByteArray(stride*h) else alpha.fill(0)
        fun inside(x: Int, y: Int) = x in 0 until w && y in 0 until h && bytes[(y*w+x)*4] < 0
        val region = ByteArray(32*32)
        var area = 0
        for (y in 0 until h) for (x in 0 until w) {
            if (!inside(x,y)) continue
            area++
            val i = y*stride+x
            if (inside(x-1,y) && inside(x+1,y) && inside(x,y-1) && inside(x,y+1)) {
                if (alpha[i] == 0.toByte()) alpha[i] = 45
            } else {
                for (j in maxOf(0,y-3)..minOf(h-1,y+3)) for (k in maxOf(0,x-3)..minOf(w-1,x+3)) {
                    val d = (x-k)*(x-k)+(y-j)*(y-j)
                    val value = when { d<=1 -> 255; d<=4 -> 145; d<=9 -> 74; else -> 0 }
                    val pos = j*stride+k
                    if ((alpha[pos].toInt() and 255) < value) alpha[pos] = value.toByte()
                }
            }
        }
        if (area < 24) return null
        for (i in region.indices) {
            val x = ((b.left+b.width()*(i%32+.5f)/32)*w).toInt()
            val y = ((b.top+b.height()*(i/32+.5f)/32)*h).toInt()
            if (inside(x,y)) region[i] = 1
        }
        bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(alpha))
        val binary = if (keepBinary) Bitmap.createBitmap(w,h,Bitmap.Config.ALPHA_8).apply {
            for (y in 0 until h) for (x in 0 until w)
                alpha[y*stride+x] = if (inside(x,y)) -1 else 0
            copyPixelsFromBuffer(ByteBuffer.wrap(alpha))
        } else null
        return MaskShape(bitmap,floatArrayOf(b.left,b.top,b.width(),b.height()), quality,region,binary)
    }
}
