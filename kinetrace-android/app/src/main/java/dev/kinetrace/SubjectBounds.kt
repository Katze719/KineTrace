package dev.kinetrace

import java.nio.ByteBuffer
import kotlin.math.*

// A tap on lettering can select just one glyph. Look for an enclosing pair
// of sustained edges on either axis before prompting the segmentation model.
// Without strong evidence keep the user's original point or explicit box.
internal object SubjectBounds {
    private data class Span(val box: FloatArray, val strength: Float)

    fun select(input: ByteBuffer, w: Int, h: Int, prompt: Prompt): Prompt {
        if (prompt.drag) return prompt
        val data = ByteArray(w*h*4)
        input.duplicate().apply { rewind(); get(data) }
        val vertical = find(data,w,h,prompt,false)
        val horizontal = find(data,w,h,prompt,true)
        val span = listOfNotNull(vertical,horizontal).maxByOrNull { it.strength } ?: return prompt
        return Prompt(span.box,prompt.x,prompt.y,true)
    }

    private fun find(data: ByteArray, w: Int, h: Int, p: Prompt, swap: Boolean): Span? {
        val width = if (swap) h else w
        val height = if (swap) w else h
        val u = ((if (swap) p.y else p.x)*width).toInt().coerceIn(0,width-1)
        val v = ((if (swap) p.x else p.y)*height).toInt().coerceIn(0,height-1)
        val step = max(2,min(w,h)/120)
        val stride = if (swap) w*4 else 4
        fun edge(a: Int, b: Int): Int {
            if (a !in step until width-step || b !in 0 until height) return 0
            val index = if (swap) (a*w+b)*4 else (b*w+a)*4
            var difference = 0
            for (c in 0..2) {
                val left = data[index+c-step*stride].toInt() and 255
                val right = data[index+c+step*stride].toInt() and 255
                difference += abs(right-left)
            }
            return difference
        }

        // Cap individual votes so a bright label cannot outvote longer edges.
        fun side(direction: Int): Int {
            var best = 0
            var chosen = u
            for (d in 5*step..30*step step step) {
                val a = u+d*direction
                var votes = 0
                for (j in -30..30) {
                    val contrast = edge(a,v+j*step)
                    if (contrast >= 48) votes += min(contrast,96)
                }
                if (votes > best) { best = votes; chosen = a }
            }
            return if (best >= 20*96) chosen else u
        }
        val left = side(-1)
        val right = side(1)
        val breadth = right-left
        if (min(u-left,right-u) < breadth*.18f || breadth < 12*step) return null

        // Continue through rounded shoulders, stopping at an open end.
        fun end(direction: Int): Int {
            var l = left
            var r = right
            var last = v
            var misses = 0
            for (d in 0 until height step step) {
                val b = v+d*direction
                if (b !in 0 until height) break
                fun nearest(a: Int): Int? {
                    for (i in 0..4) {
                        if (edge(a-i*step,b)>=48) return a-i*step
                        if (edge(a+i*step,b)>=48) return a+i*step
                    }
                    return null
                }
                val nextLeft = nearest(l)
                val nextRight = nearest(r)
                if (nextLeft==null || nextRight==null ||
                    (nextRight-nextLeft).toFloat() !in breadth*.28f..breadth*1.25f) {
                    if (++misses >= 3) break
                    continue
                }
                l = nextLeft
                r = nextRight
                misses = 0
                last = b
            }
            return last
        }
        val top = end(-1)
        val bottom = end(1)
        val length = bottom-top
        if (length < breadth*1.65f || length < 36*step || min(v-top,bottom-v)<breadth*.35f) return null
        val a = left.toFloat()/width
        val b = top.toFloat()/height
        val c = breadth.toFloat()/width
        val d = length.toFloat()/height
        return Span(if (swap) floatArrayOf(b,a,d,c) else floatArrayOf(a,b,c,d), length.toFloat()/breadth)
    }
}
