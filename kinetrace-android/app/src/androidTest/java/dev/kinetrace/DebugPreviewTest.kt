package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.RectF
import java.nio.ByteBuffer

internal fun checkDebugPreview(context: Context, report: StringBuilder) {
    checkMaskPixels()
    checkTapMask()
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
    checkFrameDelivery(context,shape)
    val pool = MaskRenderer(reuse = true)
    var held: MaskShape? = null
    for (binary in listOf(false,true)) {
        val planes = mutableSetOf<Bitmap>()
        val times = LongArray(60)
        repeat(80) { i ->
            mask.rewind()
            val start = System.nanoTime()
            val output = checkNotNull(pool.render(bounds,1f,1f,w,h,mask,binary,held))
            val elapsed = System.nanoTime() - start
            if (i >= 20) times[i-20] = elapsed
            check(output.foreground.contentEquals(shape.foreground))
            check(output.bitmap !== held?.bitmap)
            planes.add(output.bitmap)
            output.binary?.let { planes.add(it) }
            held = output
        }
        check(planes.size == if (binary) 4 else 2)
        times.sort()
        report.appendLine("Mask render binary=$binary median_us=${times[30]/1000} p90_us=${times[54]/1000}")
    }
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

// Validate both output planes with an independent nearest-edge calculation.
private fun checkMaskPixels() {
    val w = 37
    val h = 31
    fun inside(x: Int, y: Int) = x in 0 until w && y in 0 until h &&
        (x < 27 || y > 24) && !(x in 9..13 && y in 10..14)
    val edges = mutableListOf<Pair<Int,Int>>()
    val rgba = ByteArray(7+w*h*4) { -1 }
    for (y in 0 until h) for (x in 0 until w) {
        rgba[7+(y*w+x)*4] = if (inside(x,y)) 128.toByte() else 127
        if (inside(x,y) && !(inside(x-1,y) && inside(x+1,y) && inside(x,y-1) && inside(x,y+1)))
            edges.add(x to y)
    }
    val bounds = RectF(0f,0f,.9f,1f)
    val renderer = MaskRenderer()
    val direct = ByteBuffer.allocateDirect(rgba.size).apply { put(rgba) }.asReadOnlyBuffer()
    for (input in listOf(direct,ByteBuffer.wrap(rgba))) {
        input.position(7)
        val shape = checkNotNull(renderer.render(bounds,1f,1f,w,h,input,true))
        val binary = checkNotNull(shape.binary)
        for (y in 0 until h) for (x in 0 until w) {
            val distance = edges.minOf { (i,j) -> (x-i)*(x-i)+(y-j)*(y-j) }
            val expected = when {
                distance <= 1 -> 255
                distance <= 4 -> 145
                distance <= 9 -> 74
                inside(x,y) -> 45
                else -> 0
            }
            check(Color.alpha(shape.bitmap.getPixel(x,y)) == expected)
            check(Color.alpha(binary.getPixel(x,y)) == if (inside(x,y)) 255 else 0)
        }
        for (i in shape.foreground.indices) {
            val x = ((i%32+.5f)*.9f*w/32).toInt()
            val y = ((i/32+.5f)*h/32).toInt()
            check((shape.foreground[i].toInt() == 1) == inside(x,y))
        }
    }
    val tiny = ByteBuffer.allocateDirect(w*h*4)
    repeat(23) { tiny.put(it*4,-1) }
    check(renderer.render(bounds,1f,1f,w,h,tiny) == null)
    tiny.put(23*4,-1)
    check(renderer.render(bounds,1f,1f,w,h,tiny) != null)
}

private fun checkFrameDelivery(context: Context, shape: MaskShape) {
    val frames = PreviewFrames()
    val debug = DebugPreview(context,PreviewStage.INPUT,64,32)
    val pose = FloatArray(19)
    val tap = Prompt(floatArrayOf(.2f,.2f,.3f,.3f),.3f,.3f,false)
    check(frames.offer(pose,1,10,0,null,tap,false,null))
    check(!frames.canPublish(debug) && frames.canPublish(null))
    pose[0] = .25f
    check(!frames.offer(pose,2,20,1,shape,null,true,null))
    val newest = frames.take()
    check(newest.mask === shape && newest.selecting == null && newest.uncertain)
    check(newest.stamp == 2L && newest.inputTime == 20L && newest.elapsed == 1L)
    check(frames.canPublish(debug))
    pose[0] = .75f
    check(frames.offer(pose,3,30,2,null,tap,false,debug))
    check(newest.pose[0] == .25f && !frames.canPublish(debug))
    val next = frames.take()
    check(next.pose[0] == .75f && next.debug === debug && frames.canPublish(debug))
    check(next.selecting === tap && next.mask == null && !next.uncertain)
}

private fun checkTapMask() {
    val side = 32
    val w = 67
    val h = 43
    val scores = ByteBuffer.allocateDirect(side*side*4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
    val queue = ByteBuffer.allocateDirect(side*side*4).order(java.nio.ByteOrder.nativeOrder()).asIntBuffer()
    val seed = ByteBuffer.allocateDirect(w*h*4)
    fun select(x: Int, y: Int) = Native.seedMask(scores,queue,side,x,y,seed,w,h)
    // Two objects touching at a single corner must stay separate.
    for (j in 0 until side) for (i in 0 until side) {
        val foreground = (i < 9 && j < 11) || (i in 9..25 && j in 11..21)
        scores.put(j*side+i,if (foreground) .5f else .49f)
    }
    check(!select(30,30))
    check(select(0,0))
    for (j in 0 until h) for (i in 0 until w) {
        val inside = (2*i+1)*side/(2*w) < 9 && (2*j+1)*side/(2*h) < 11
        val index = (j*w+i)*4
        for (c in 0..2) check(seed[index+c].toInt() == if (inside) -1 else 0)
        check(seed[index+3].toInt() == -1)
    }
    for (i in 0 until side*side) scores.put(i,1f)
    check(!select(12,13))
    for (i in 0 until side*side) scores.put(i,if (i/side < 5) 1f else 0f)
    check(!select(1,1))
}
