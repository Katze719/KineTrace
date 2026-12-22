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
    private val queue = direct(side*side*4).asIntBuffer()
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
        trace("MagicTouch") { model.run(input,output) }
        output.rewind()
        seed.rewind()
        val found = trace("isolate tap") { Native.seedMask(output,queue,side,x,y,seed,w,h) }
        if (!found) return null
        return ByteBufferImageBuilder(seed,w,h,MPImage.IMAGE_FORMAT_RGBA).build()
    }

    override fun close() = model.close()
}
