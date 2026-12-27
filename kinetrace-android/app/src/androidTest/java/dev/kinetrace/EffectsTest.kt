package dev.kinetrace

import android.content.Context
import android.graphics.*
import android.opengl.GLES20.*
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.abs

private const val W = 320
private const val H = 180

private fun pose(x: Int) = FloatArray(POSE_SIZE).apply {
    this[0] = (x-16f)/W
    this[1] = 38f/H
    this[2] = 32f/W
    this[3] = 32f/H
    this[8] = 1f
    this[9] = .9f
    this[12] = 1f
    this[13] = 1f
    this[15] = x-60f
    this[23] = 1f
}

private fun scene(x: Int, flipped: Boolean = false): Bitmap {
    val bitmap = Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    if (flipped) canvas.scale(1f,-1f,W/2f,H/2f)
    canvas.drawColor(Color.BLUE)
    val paint = Paint().apply { color = Color.GREEN }
    canvas.drawRect(240f,0f,W.toFloat(),H.toFloat(),paint)
    paint.color = Color.RED
    canvas.drawRect(x-16f,38f,x+16f,70f,paint)
    return bitmap
}

private fun checkOutput(mode: EffectMode, image: Bitmap, flipped: Boolean) {
    fun pixel(x: Int, y: Int = 54) = image.getPixel(x,if (flipped) H-1-y else y)
    val current = pixel(160)
    check(Color.red(current) > 240) { "$mode missing foreground, GL=$flipped" }
    when (mode) {
        EffectMode.POP -> {
            val bg = pixel(10)
            check(abs(Color.blue(bg)-Color.red(bg)) < 3 && Color.red(bg) > 0)
        }
        EffectMode.ECHO -> {
            // Previous subject translates 32 px with the camera. Its old
            // position and mirrored position must be free of red pixels.
            check(Color.red(pixel(92)) in 90..220) { "echo ${pixel(92).toUInt().toString(16)}, GL=$flipped" }
            check(Color.red(pixel(60)) == 0 && Color.red(pixel(92,H-54)) == 0)
        }
        EffectMode.TRAILS -> {
            check(Color.green(pixel(125)) > 20)
            check(Color.green(pixel(70)) == 0)
            check((173..208).any { Color.green(pixel(it)) > 20 })
        }
        EffectMode.LOCK -> check(Color.green(pixel(239)) in 15..200)
        else -> error("Invalid mode")
    }
}

@UnstableApi
internal fun checkEffects(context: Context, report: StringBuilder) {
    val mask = Bitmap.createBitmap(W,H,Bitmap.Config.ALPHA_8)
    Canvas(mask).drawRect(44f,38f,76f,70f,Paint())
    val a = pose(60)
    val b = pose(160).also { it[19] = .1f }
    val settings = Stabilization(Stabilization.START_FRAME,false)
    check(EffectSettings().framing(settings) == settings)
    val color = PreviewColor(W,H)
    val slot = PreviewFrames()
    scene(60).copyPixelsToBuffer(color.pixels)
    check(slot.offer(a,10,5,0,null,null,false,null,color))
    check(!slot.canPublish(null,color))
    val displayed = slot.take()
    check(displayed.color!!.bitmap.sameAs(scene(60)))
    check(slot.canPublish(null,color))
    val glDisplay = GlUtil.getDefaultEglDisplay()
    val gl = GlUtil.createEglContext(glDisplay)
    val surface = GlUtil.createFocusedPlaceholderEglSurface(gl,glDisplay)
    try {
        checkGpuEcho(mask)
        report.appendLine("GL freeze, ring rollover, action photo, gap and track reset passed")
        for (mode in EffectMode.entries.drop(1)) {
            val options = EffectSettings(mode,blur = true)
            val framing = options.framing(settings)
            check(framing.needsSubject && !framing.locksStart)
            check(framing.live == (mode == EffectMode.LOCK))
            val fx = SubjectEffects(options,W,H)
            fx.update(0,a,mask) { scene(60) }
            fx.update(100000,b,mask) { scene(160) }
            val image = scene(160)
            fx.drawPreview(Canvas(image),b,scene(160))
            checkOutput(mode,image,false)
            val lost = b.copyOf().apply { this[8] = 3f }
            fx.update(150000,lost,mask) { error("Lost subject sampled") }
            val original = scene(160)
            fx.drawPreview(Canvas(original),lost,scene(160))
            check(original.sameAs(scene(160)))
            EffectRecording(context.cacheDir,options,W,H).use { capture ->
                capture.append(5_000_000_000,a,mask)
                capture.append(5_100_000_000,b,mask)
                capture.append(5_200_000_000,lost,null)
                capture.finish(0) // Exercise a different encoder clock.
                val shader = subjectProgram(capture,false)
                val output = GlUtil.createTexture(W,H,false)
                val fbo = GlUtil.createFboForTexture(output)
                val input = GlUtil.createTexture(scene(60,true))
                try {
                    GlUtil.focusFramebufferUsingCurrentContext(fbo,W,H)
                    shader.configure(W,H)
                    shader.drawFrame(input,0)
                    GlUtil.setTexture(input,scene(160,true))
                    shader.drawFrame(input,100000)
                    val bytes = ByteBuffer.allocateDirect(W*H*4)
                    glReadPixels(0,0,W,H,GL_RGBA,GL_UNSIGNED_BYTE,bytes)
                    GlUtil.checkGlError()
                    image.copyPixelsFromBuffer(bytes)
                    checkOutput(mode,image,true)
                    shader.drawFrame(input,200000)
                    check(capture.mask == null && capture.pose[8] == 3f)
                } finally {
                    shader.release()
                    GlUtil.deleteFbo(fbo)
                    GlUtil.deleteTexture(input)
                    GlUtil.deleteTexture(output)
                }
            }
            report.appendLine("$mode preview and GL export passed")
        }
    } finally {
        GlUtil.destroyEglSurface(glDisplay,surface)
        GlUtil.destroyEglContext(glDisplay,gl)
    }
    val frozen = SubjectEffects(EffectSettings(EffectMode.ECHO,durationMs=200,copies=2,freeze=true),W,H)
    for (i in 0..5) frozen.update(i*100000L,pose(60+40*i),mask) { scene(60+40*i) }
    val output = scene(260)
    frozen.drawPreview(Canvas(output),pose(260),scene(260))
    check(Color.red(output.getPixel(60,54)) > 100 && Color.red(output.getPixel(100,54)) > 100)
    check(output.getPixel(140,54) == Color.BLUE)
    val hidden = pose(260).apply { this[8] = 2f }
    frozen.update(600000,hidden,mask) { error("Predicted frame sampled") }
    frozen.update(700000,pose(260),mask) { error("Frozen sequence restarted") }
    val recovered = scene(260)
    frozen.drawPreview(Canvas(recovered),pose(260),scene(260))
    check(recovered.sameAs(output))
    val switched = pose(260).apply { this[12] = 2f }
    frozen.update(800000,switched,mask) { scene(260) }
    val reset = scene(260)
    frozen.drawPreview(Canvas(reset),switched,scene(260))
    check(reset.sameAs(scene(260)))
    val vision = DebugPreview(context,PreviewStage.VISION,W,H)
    vision.pixels!!.put(ByteArray(vision.stride*H) { 64 })
    vision.publish()
    val dashboard = checkNotNull(vision.vision)
    val shape = MaskShape(mask,floatArrayOf(0f,0f,1f,1f),1f,ByteArray(1024),mask)
    val pop = SubjectEffects(EffectSettings(EffectMode.POP),W,H)
    pop.update(0,b,mask) { scene(160) }
    val view = Bitmap.createBitmap(1280,720,Bitmap.Config.ARGB_8888)
    dashboard.measure(b,0,android.os.SystemClock.elapsedRealtimeNanos(),false)
    dashboard.draw(Canvas(view),1280,720,b,shape,scene(160),pop,vision,Matrix(),null,null)
    val paneWidth = 1280*(.5f*(1f-minOf(46*context.resources.displayMetrics.density/720,.2f)))
    val paneHeight = paneWidth*H/W
    val left = (640-paneWidth/2).toInt()
    val right = (640+paneWidth/2).toInt()
    val top = (.3f*paneHeight).toInt()
    val bottom = (1.3f*paneHeight).toInt()
    val point = floatArrayOf(left.toFloat(),top.toFloat())
    check(dashboard.mapTouch(point,1280,720,false))
    check(abs(point[0]-640)<3 && abs(point[1]-216)<3)
    check(!dashboard.mapTouch(floatArrayOf(820f,130f),1280,720,false))
    check(view.getPixel(left,top) == Color.RED)
    check(view.getPixel(right,top) == Color.rgb(64,64,64))
    check(view.getPixel(left,bottom) == Color.WHITE)
    check(view.getPixel(right,bottom) == Color.RED)
    val bg = view.getPixel(right-100,bottom)
    check(Color.red(bg) == Color.blue(bg))
    report.appendLine("Frozen copies, track reset and Live Vision passed")
}

// Exercise the same GL ring as the external-camera path. The synthetic video
// and one-shot photo have opposite origins, so asymmetric pixels catch flips.
@UnstableApi
private fun checkGpuEcho(mask: Bitmap) {
    val input = GlUtil.createTexture(scene(60,true))
    val image = Bitmap.createBitmap(W,H,Bitmap.Config.ARGB_8888)
    try {
        Composite(false,W,H).use { renderer ->
            val options = EffectSettings(EffectMode.ECHO,durationMs=400,copies=2,freeze=true)
            fun frame(time: Long, x: Int, id: Float = 1f, predicted: Boolean = false,
                      settings: EffectSettings = options) {
                val pose = pose(x).apply { this[12] = id; if (predicted) this[8] = 2f }
                GlUtil.setTexture(input,scene(x,true))
                renderer.draw(input,time,pose,mask,settings,true,photo=image)
                GlUtil.checkGlError()
            }
            frame(0,60)
            frame(200000,100)
            frame(400000,140)
            check(Color.red(image.getPixel(60,54)) > 100)
            check(Color.red(image.getPixel(100,54)) > 100)
            check(image.getPixel(60,H-54) == Color.BLUE)
            frame(500000,180,predicted=true)
            check(image.getPixel(60,54) == Color.BLUE)
            frame(600000,180)
            check(Color.red(image.getPixel(60,54)) > 100)
            frame(700000,180,id=2f)
            check(image.getPixel(60,54) == Color.BLUE)
            frame(1000000,60,id=2f)
            check(image.getPixel(180,54) == Color.BLUE)
            val moving = options.copy(freeze=false)
            frame(1100000,60,settings=moving)
            frame(1300000,100,settings=moving)
            frame(1500000,140,settings=moving)
            check(image.getPixel(60,54) == Color.BLUE)
            check(Color.red(image.getPixel(100,54)) > 80)
            check(image.getPixel(140,54) == Color.RED)
        }
    } finally { GlUtil.deleteTexture(input) }
}
