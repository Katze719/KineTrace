package dev.kinetrace

import android.content.Context
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import org.tensorflow.lite.Interpreter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/** MagicTouch supplies the initial silhouette for a whole-object tap.
 * Runs on the mask worker and shares no buffers with the camera thread. */
internal class TapSegmenter(context: Context) : AutoCloseable {
    private val model = context.assets.openFd("magictouch/model.tflite").use { asset ->
        asset.createInputStream().use { stream ->
            val weights = stream.channel.map(FileChannel.MapMode.READ_ONLY,asset.startOffset,asset.length)
            Interpreter(weights,Interpreter.Options().apply { setNumThreads(3) })
        }
    }

    private val side = 512
    private val input = direct(side*side*16).asFloatBuffer()
    private val output = direct(side*side*4).asFloatBuffer()
    private val row = FloatArray(side*4)
    private val mask = FloatArray(side*side)
    private val queue = IntArray(mask.size)
    private var bytes = ByteArray(0)
    private var seed = direct(0)

    private fun direct(size: Int) = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder())

    fun segment(rgba: ByteBuffer, w: Int, h: Int, prompt: Prompt): MPImage? {
        val x = (prompt.x*side).toInt().coerceIn(0,side-1)
        val y = (prompt.y*side).toInt().coerceIn(0,side-1)
        if (bytes.size != w*h*4) {
            bytes = ByteArray(w*h*4)
            seed = direct(bytes.size)
        }
        rgba.duplicate().apply { rewind(); get(bytes) }

        // RGB in [0,1]. Channel four encodes a small brush at the tap,
        // independent of source resolution and aspect ratio.
        input.rewind()
        for (j in 0 until side) {
            val offset = (2*j+1)*h/(2*side)*w
            for (i in 0 until side) {
                val src = (offset + (2*i+1)*w/(2*side))*4
                for (c in 0..2) row[4*i+c] = (bytes[src+c].toInt() and 255)/255f
                row[4*i+3] = if ((i-x)*(i-x)+(j-y)*(j-y)<=2) 1f else 0f
            }
            input.put(row)
        }
        input.rewind()
        output.rewind()
        model.run(input,output)
        output.rewind()
        output.get(mask)
        if (!isolate(x,y)) return null

        // EdgeTAM expects a full-resolution, binary RGBA mask.
        seed.rewind()
        for (j in 0 until h) {
            val offset = (2*j+1)*side/(2*h)*side
            for (i in 0 until w) {
                val selected = mask[offset+(2*i+1)*side/(2*w)] < 0f
                seed.putInt(if (selected) -1 else 0xff000000.toInt())
            }
        }
        seed.rewind()
        return ByteBufferImageBuilder(seed,w,h,MPImage.IMAGE_FORMAT_RGBA).build()
    }

    // Keep only the connected foreground under the finger. A second object
    // elsewhere in the image must not enlarge the track or its crop.
    private fun isolate(x: Int, y: Int): Boolean {
        var head = 0
        var tail = 0
        fun visit(i: Int) {
            if (mask[i] >= .5f) {
                mask[i] = -1f
                queue[tail++] = i
            }
        }
        visit(y*side+x)
        var left = x
        var top = y
        var right = x
        var bottom = y
        while (head<tail) {
            val pos = queue[head++]
            val u = pos%side
            val v = pos/side
            left = minOf(left,u)
            right = maxOf(right,u)
            top = minOf(top,v)
            bottom = maxOf(bottom,v)
            if (u>0) visit(pos-1)
            if (u<side-1) visit(pos+1)
            if (v>0) visit(pos-side)
            if (v<side-1) visit(pos+side)
        }
        return right-left>=5 && bottom-top>=5 && (right-left)*(bottom-top)<.91f*mask.size
    }

    override fun close() = model.close()
}
