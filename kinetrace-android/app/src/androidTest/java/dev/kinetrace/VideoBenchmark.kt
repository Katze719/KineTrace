package dev.kinetrace

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLExt
import android.opengl.GLES20.*
import android.os.Handler
import android.os.Looper
import android.util.Size
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.*
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val FRAMES = 90

// Deterministic 30 Hz input for the real Android codec and Media3. The red
// target moves four analysis pixels per frame across a blue background.
@UnstableApi
private fun generate(file: File) {
    val writer = Recorder(file)
    val input = writer.prepare(Size(1920,1080),false)
    val display = GlUtil.getDefaultEglDisplay()
    val context = GlUtil.createEglContext(display)
    val surface = GlUtil.createEglSurface(display,input,C.COLOR_TRANSFER_SDR,true)
    writer.start(0)
    try {
        GlUtil.focusEglSurface(display,context,surface,1920,1080)
        repeat(FRAMES) { i ->
            glDisable(GL_SCISSOR_TEST)
            glClearColor(0f,0f,1f,1f)
            glClear(GL_COLOR_BUFFER_BIT)
            glEnable(GL_SCISSOR_TEST)
            glScissor((80+4*i)*3,120*3,40*3,120*3)
            glClearColor(1f,0f,0f,1f)
            glClear(GL_COLOR_BUFFER_BIT)
            check(EGLExt.eglPresentationTimeANDROID(display,surface,1_000_000_000L+i*1_000_000_000L/30))
            check(EGL14.eglSwapBuffers(display,surface))
        }
    } finally {
        GlUtil.destroyEglSurface(display,surface)
        GlUtil.destroyEglContext(display,context)
        writer.finish()
    }
    check(writer.frameCount == FRAMES.toLong() && writer.gaps == 0L)
}

private fun verifyVideo(file: File, mode: EffectMode) {
    val demux = MediaExtractor()
    try {
        demux.setDataSource(file.path)
        demux.selectTrack(0)
        val times = mutableListOf<Long>()
        while (demux.sampleTime >= 0) {
            times.add(demux.sampleTime)
            if (!demux.advance()) break
        }
        check(times.size == FRAMES) { "$mode frames ${times.size}" }
        times.sort()
        check(times.zipWithNext().all { (a,b) -> b-a in 32000..35000 })
    } finally { demux.release() }
    val reader = MediaMetadataRetriever()
    try {
        reader.setDataSource(file.path)
        val image = checkNotNull(reader.getFrameAtIndex(45))
        fun pixel(x: Int) = image.getPixel(x*image.width/640,image.height/2)
        check(Color.red(pixel(280)) > 180) { "$mode missing foreground on frame 45" }
        val background = pixel(580)
        if (mode == EffectMode.POP) {
            check(abs(Color.blue(background)-Color.red(background)) < 18) { "Pop background" }
        } else {
            check(Color.blue(background)>180 && Color.red(pixel(250))>30) { "Echo history" }
        }
    } finally { reader.release() }
}

@UnstableApi
internal fun videoTimings(context: Context, report: StringBuilder) {
    val clip = Clip(Files.createTempDirectory(context.cacheDir.toPath(),"kt-video").toFile())
    try {
        generate(clip.original)
        val mask = Bitmap.createBitmap(640,360,Bitmap.Config.ALPHA_8)
        Canvas(mask).drawRect(80f,120f,120f,240f,Paint())
        val main = Handler(Looper.getMainLooper())
        repeat(3) { run ->
            for (mode in listOf(EffectMode.POP,EffectMode.ECHO)) {
                EffectRecording(context.cacheDir,EffectSettings(mode),640,360).use { capture ->
                    val frame = FloatArray(POSE_SIZE).apply { this[8]=1f; this[13]=1f }
                    repeat(FRAMES) { i ->
                        frame[15] = i*4f
                        capture.append(i*1_000_000_000L/30,frame,mask)
                    }
                    capture.finish(0)
                    val latch = CountDownLatch(1)
                    var error: Throwable? = null
                    val output = clip.rendered(false)
                    val cpuStart = android.os.Process.getElapsedCpuTime()
                    val start = System.nanoTime()
                    main.post {
                        // Benchmark the isolated effect with a full-size output.
                        val item = EditedMediaItem.Builder(
                            MediaItem.fromUri(Uri.fromFile(clip.original)))
                            .setEffects(Effects(emptyList(),listOf(EffectExport(capture)))).build()
                        val listener = object : Transformer.Listener {
                            override fun onCompleted(composition: Composition,
                                                     exportResult: ExportResult) {
                                latch.countDown()
                            }
                            override fun onError(composition: Composition,
                                                 exportResult: ExportResult,
                                                 exportException: ExportException) {
                                error = exportException
                                latch.countDown()
                            }
                        }
                        runCatching {
                            Transformer.Builder(context).addListener(listener)
                                .build().start(item,output.path)
                        }.onFailure { error = it; latch.countDown() }
                    }
                    check(latch.await(60,TimeUnit.SECONDS)) { "Export timeout" }
                    val ms = (System.nanoTime()-start)/1_000_000
                    val cpuMs = android.os.Process.getElapsedCpuTime()-cpuStart
                    error?.let { throw it }
                    verifyVideo(output,mode)
                    report.appendLine("$mode run=$run frames=$FRAMES export_ms=$ms cpu_ms=$cpuMs")
                    check(output.delete())
                }
            }
        }
    } finally { clip.dir.deleteRecursively() }
}
