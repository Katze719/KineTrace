package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.opengl.GLES20.*
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

// Exercise the external camera sampler, not the Media3 2D sampler. A fixed
// image isolates compositing. glFinish includes completion on the GPU but
// excludes camera acquisition, window swap and display scanout.
@UnstableApi
internal fun trackingDrawTimes(report: StringBuilder) {
    val display = GlUtil.getDefaultEglDisplay()
    val context = GlUtil.createEglContext(display)
    val window = GlUtil.createFocusedPlaceholderEglSurface(context,display)
    val input = GlUtil.createExternalTexture()
    val camera = SurfaceTexture(input)
    val surface = Surface(camera)
    val output = GlUtil.createTexture(1920,1080,false)
    val fbo = GlUtil.createFboForTexture(output)
    try {
        camera.setDefaultBufferSize(1920,1080)
        val canvas = surface.lockCanvas(null)
        canvas.drawColor(Color.rgb(38,48,60))
        surface.unlockCanvasAndPost(canvas)
        camera.updateTexImage()
        val mask = Bitmap.createBitmap(640,360,Bitmap.Config.ALPHA_8)
        Canvas(mask).drawRect(200f,100f,320f,220f,Paint())
        val options = EffectSettings()
        val pose = FloatArray(POSE_SIZE).apply { this[6]=1f; this[7]=1f; this[8]=1f; this[13]=1f }
        GlUtil.focusFramebufferUsingCurrentContext(fbo,1920,1080)
        Composite(true,640,360).use { renderer ->
            camera.getTransformMatrix(renderer.matrix)
            val normal = LongArray(240)
            val generic = LongArray(240)
            repeat(normal.size+60) { i ->
                pose[15] = (i%60).toFloat()
                // Identity crop forces the general shader on identical pixels.
                for (j in 0..1) {
                    val reference = (i+j)%2 == 0
                    val samples = if (reference) generic else normal
                    val start = System.nanoTime()
                    renderer.draw(input,i*33333L,pose,mask,options,true,cue=7,live=reference)
                    glFinish()
                    if (i>=60) samples[i-60] = System.nanoTime()-start
                }
            }
            normal.sort()
            generic.sort()
            val color = ByteBuffer.allocateDirect(4)
            fun green(x: Int): Int {
                glReadPixels(3*x,540,1,1,GL_RGBA,GL_UNSIGNED_BYTE,color)
                GlUtil.checkGlError()
                return color.get(1).toInt() and 255
            }
            for (reference in listOf(false,true)) {
                renderer.draw(input,10_000_000L,pose,mask,options,true,cue=7,live=reference)
                check(green(220) in 43..53 && green(350)>230 && green(390)<60)
                renderer.draw(input,10_033_333L,pose,mask,options,true,cue=8,live=reference)
                check(green(350) in 202..210)
            }
            report.appendLine("OES 1080p median_us=${normal[120]/1000} p95_us=${normal[228]/1000} " +
                "reference_us=${generic[120]/1000} reference_p95_us=${generic[228]/1000}")
        }
    } finally {
        GlUtil.deleteFbo(fbo)
        GlUtil.deleteTexture(output)
        surface.release()
        camera.release()
        GlUtil.destroyEglSurface(display,window)
        GlUtil.destroyEglContext(display,context)
    }
}

internal object TrackingReplay {
    init { System.loadLibrary("kinetrace") }
    external fun create(): Long
    external fun step(handle: Long, y: ByteBuffer, stamp: Long, tap: FloatArray?,
                      pose: FloatArray, request: Boolean, reuse: Boolean): Boolean
}

// Compare the same 30 Hz sequence with and without refresh suppression.
// Frames 0..89 warm the model, 90..239 hold still, 240..359 translate.
internal fun trackingReplay(context: Context, report: StringBuilder, adaptive: Boolean) {
    val thread = HandlerThread("test-camera").apply { start() }
    val handler = Handler(thread.looper)
    val done = CountDownLatch(1)
    val source = Bitmap.createBitmap(640,360,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(source)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    val pose = FloatArray(POSE_SIZE)
    val y = ByteBuffer.allocateDirect(640*360)
    val handle = TrackingReplay.create().also { check(it != 0L) }
    val worker = MaskWorker(context,handler,640,360,null,true) { stamp,id,mask ->
        Native.refine(handle,stamp,id,mask.box,mask.quality,mask.foreground)
    }
    val tap = Prompt(floatArrayOf(178f/640,138f/360,84f/640,84f/360),220f/640,.5f,true)
    var error: Throwable? = null
    var cpu = 0L
    var stillCpu = 0L
    var stillRequests = 0
    var motionRequests = 0
    var movingStart = -1
    var tracked = 0
    var masked = 0
    val deviations = FloatArray(120)
    val start = SystemClock.uptimeMillis()
    val tick = object : Runnable {
        var i = 0
        override fun run() {
            try {
                if (i == 90) cpu = Process.getElapsedCpuTime()
                if (i == 240) {
                    stillCpu = Process.getElapsedCpuTime()-cpu
                    cpu = Process.getElapsedCpuTime()
                }
                val x = if (i < 240) 220 else 220+3*(60-abs(i-299))
                val stamp = 1_000_000_000L+i*1_000_000_000L/30
                val prompt = if (i == 0) tap else null
                val now = SystemClock.elapsedRealtime()
                val pixels = worker.acquire(now,prompt,0)
                if (i == 0 || i>=240) {
                    y.clear()
                    y.put(background)
                    for (dy in -42..42) {
                        val span = kotlin.math.sqrt(42.0*42-dy*dy).toInt()
                        y.position((180+dy)*640+x-span)
                        y.put(red,0,span*2+1)
                    }
                    for (dy in -8..8) {
                        val span = kotlin.math.sqrt(64.0-dy*dy).toInt()
                        y.position((166+dy)*640+x-14-span)
                        y.put(light,0,span*2+1)
                    }
                }
                check(TrackingReplay.step(handle,y,stamp,prompt?.box,pose,pixels!=null,
                    adaptive && worker.canReuse(now)))
                if (pixels != null && pose[18] != 0f) {
                    if (i in 90..239) stillRequests++
                    if (i>=240) {
                        if (movingStart < 0) movingStart = i-240
                        motionRequests++
                    }
                    canvas.drawColor(0xffbfdfdc.toInt())
                    paint.color = 0xffc33c2c.toInt()
                    canvas.drawCircle(x.toFloat(),180f,42f,paint)
                    paint.color = 0xffffb6a0.toInt()
                    canvas.drawCircle(x-14f,166f,8f,paint)
                    pixels.clear()
                    source.copyPixelsToBuffer(pixels)
                }
                worker.submit(pixels,stamp,prompt,pose,0,now)
                if (i>=90 && pose[8]==1f) tracked++
                if (i>=90 && worker.shape!=null) masked++
                if (i>=240) deviations[i-240] = abs((pose[0]+pose[2]/2)*640-x)
                if (++i<360) {
                    handler.postAtTime(this,start+i*1000L/30)
                    return
                }
                deviations.sort()
                val motionCpu = Process.getElapsedCpuTime()-cpu
                report.appendLine("adaptive=$adaptive tracked=$tracked/270 masked=$masked/270 " +
                    "still_cpu_ms=$stillCpu still_requests=$stillRequests moving_cpu_ms=$motionCpu " +
                    "moving_requests=$motionRequests resume_frames=$movingStart " +
                    "error_median_px=${deviations[60]} error_p95_px=${deviations[114]}")
                check(tracked>=265 && masked>=260 && deviations[114]<12 && movingStart in 0..10)
            } catch (e: Throwable) {
                error = e
            }
            worker.close()
            done.countDown()
        }
        private val background = ByteArray(640*360) { 213.toByte() }
        private val red = ByteArray(85) { 99 }
        private val light = ByteArray(17) { 201.toByte() }
    }
    try {
        handler.post(tick)
        check(done.await(25,TimeUnit.SECONDS))
        error?.let { throw it }
    } finally {
        thread.quitSafely()
        thread.join()
        Native.close(handle)
    }
}
