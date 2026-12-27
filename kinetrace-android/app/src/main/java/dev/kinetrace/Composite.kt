package dev.kinetrace

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Trace
import android.util.Log
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi

// One instance per GL context. Media3 supplies upright 2D textures. Preview
// supplies the camera's external texture and its producer transform instead.
internal class Composite(camera: Boolean, val width: Int, val height: Int) : AutoCloseable {
    private val handle = Native.createComposite(camera,width,height).also { check(it != 0L) }
    val matrix = FloatArray(16).apply { Matrix.setIdentityM(this,0) }
    private val params = FloatArray(13)
    private var previous: Bitmap? = null
    private var options: EffectSettings? = null
    private var reset = true

    fun clear() { reset = true }

    fun draw(texture: Int, time: Long, pose: FloatArray, mask: Bitmap?, settings: EffectSettings,
             changed: Boolean, debug: DebugPreview? = null, scale: Float = 0f, live: Boolean = false,
             square: Boolean = false, divider: Float = 0f, cue: Int = 0, photo: Bitmap? = null,
             maskChanged: Boolean = false) {
        // Shader passes 0..3 are original, luma, silhouette and echo capture.
        params[0] = when (settings.mode) {
            EffectMode.ECHO -> 4f
            EffectMode.POP -> 5f
            EffectMode.LOCK -> if (settings.blur) 6f else 0f
            else -> 0f
        }
        params[1] = settings.strength
        params[2] = settings.copies.toFloat()
        params[3] = settings.durationUs.toFloat()
        params[4] = if (settings.freeze) 1f else 0f
        params[5] = if (mask != null) 1f else 0f
        params[6] = scale
        params[7] = if (live) 1f else 0f
        params[8] = if (square) 1f else 0f
        params[9] = if (settings.lock && settings.compare) divider else 0f
        params[10] = if (reset || options != settings) 1f else 0f
        params[11] = if (changed) 1f else 0f
        params[12] = cue.toFloat()
        check(Native.composite(handle,texture,matrix,pose,time,params,
            if (mask !== previous || maskChanged) mask else null,debug?.pixels,photo))
        previous = mask
        options = settings
        reset = false
    }

    override fun close() = Native.releaseComposite(handle)
}

internal class ViewSettings(val effect: EffectSettings = EffectSettings(), val live: Boolean = false,
                            val subject: Boolean = false, val square: Boolean = false,
                            val paneScale: Float = 0f, val maskOnly: Boolean = false)

@UnstableApi
internal class CameraGl private constructor() : AutoCloseable {
    private val display = GlUtil.getDefaultEglDisplay()
    private val context = GlUtil.createEglContext(display)
    private var window = EGL14.EGL_NO_SURFACE
    private var texture = 0
    lateinit var input: SurfaceTexture
        private set
    lateinit var renderer: Composite
        private set
    private val transform = FloatArray(16)
    private val orientation = FloatArray(16)
    private val size = IntArray(2)
    private val last = FloatArray(POSE_SIZE)
    private var time = 0L
    private var options = EffectSettings()
    private var binary: Bitmap? = null

    companion object {
        fun create(target: SurfaceTexture, degrees: Int, w: Int, h: Int): CameraGl? {
            var gl: CameraGl? = null
            return try {
                gl = CameraGl()
                gl.initialize(target,degrees,w,h)
                gl
            } catch (e: Exception) {
                Log.w("KineTrace","Using direct preview",e)
                gl?.close()
                null
            }
        }
    }

    private fun initialize(target: SurfaceTexture, degrees: Int, w: Int, h: Int) {
        val surface = Surface(target)
        try {
            window = GlUtil.createEglSurface(display,surface,C.COLOR_TRANSFER_SDR,false)
        } finally { surface.release() }
        GlUtil.focusEglSurface(display,context,window,w,h)
        texture = GlUtil.createExternalTexture()
        input = SurfaceTexture(texture)
        renderer = Composite(true,w,h)
        Matrix.setIdentityM(orientation,0)
        Matrix.translateM(orientation,0,.5f,.5f,0f)
        Matrix.rotateM(orientation,0,-degrees.toFloat(),0f,0f,1f)
        Matrix.translateM(orientation,0,-.5f,-.5f,0f)
    }

    fun draw(stamp: Long, pose: FloatArray, shape: MaskShape?, uncertain: Boolean,
             view: ViewSettings, debug: DebugPreview?, divider: Float) {
        trace("GL acquire") { input.updateTexImage() }
        if (input.timestamp == 0L) return
        Trace.setCounter("GL camera us",input.timestamp/1000)
        input.getTransformMatrix(transform)
        Matrix.multiplyMM(renderer.matrix,0,transform,0,orientation,0)
        check(EGL14.eglQuerySurface(display,window,EGL14.EGL_WIDTH,size,0))
        check(EGL14.eglQuerySurface(display,window,EGL14.EGL_HEIGHT,size,1))
        GLES20.glViewport(0,0,size[0],size[1])
        time = stamp/1000
        pose.copyInto(last)
        binary = shape?.binary
        options = view.effect
        val cue = when {
            view.maskOnly -> 9
            view.paneScale != 0f || shape == null || (pose[8]!=1f && pose[8]!=2f) -> 0
            options.active && pose[8]==1f && (!options.needsMask || binary != null) -> 0
            uncertain || pose[8]==2f -> 8
            else -> 7
        }
        val mask = if (cue == 7 || cue == 8) shape?.bitmap else binary
        renderer.draw(texture,time,pose,mask,options,true,debug,view.paneScale,
            view.live && (!view.subject || pose[8]!=0f),view.square,divider,cue)
        trace("GL submit") { check(EGL14.eglSwapBuffers(display,window)) }
    }

    fun photo(): Bitmap? {
        if (binary == null || last[8]!=1f || options.mode!=EffectMode.ECHO) return null
        return Bitmap.createBitmap(renderer.width,renderer.height,Bitmap.Config.ARGB_8888).also {
            renderer.draw(texture,time,last,binary,options,false,photo=it)
        }
    }

    override fun close() {
        if (::input.isInitialized) input.release()
        if (::renderer.isInitialized) renderer.close()
        if (window != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display,window)
        GlUtil.destroyEglContext(display,context)
    }
}
