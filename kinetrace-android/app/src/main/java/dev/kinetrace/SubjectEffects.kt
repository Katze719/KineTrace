package dev.kinetrace

import android.graphics.*
import kotlin.math.*

internal enum class EffectMode(val label: Int) {
    NORMAL(R.string.normal), TRAILS(R.string.trails), POP(R.string.pop),
    ECHO(R.string.echo), LOCK(R.string.cinematic)
}

internal data class EffectSettings(
    val mode: EffectMode = EffectMode.NORMAL,
    val intensity: Int = 100,
    val durationMs: Int = 800,
    val copies: Int = 4,
    val freeze: Boolean = false,
    val speed: Boolean = false,
    val anchorX: Int = 50,
    val anchorY: Int = 50,
    val compare: Boolean = false,
    val blur: Boolean = false
) {
    val strength get() = intensity/100f
    val durationUs get() = durationMs*1000L
    val lock get() = mode == EffectMode.LOCK
    val needsMask get() = mode == EffectMode.POP || mode == EffectMode.ECHO || (lock && blur)
    val needsColor get() = needsMask || (lock && compare)
    val active get() = mode != EffectMode.NORMAL
}

// Compositing happens before reframing, in the same coordinates as the
// tracker. The export pass uses the same matte, trail and echo renderer.
internal class SubjectEffects(val options: EffectSettings, val w: Int, val h: Int) {
    private val scene = SceneMotion(w,h)
    private val trail = if (options.mode == EffectMode.TRAILS) MotionTrail(w,h) else null
    private val matte = if (options.needsMask) Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888) else null
    private val matteCanvas = matte?.let { Canvas(it) }
    private val pose = MaskTransform()
    private val filter = Paint(Paint.FILTER_BITMAP_FLAG)
    private val erase = Paint().apply { blendMode = BlendMode.DST_OUT }
    private val cut = Paint().apply { blendMode = BlendMode.SRC_IN }
    private val mono = Paint().apply {
        colorFilter = ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1f-options.strength) })
    }
    private class Echo(val bitmap: Bitmap, val pose: Matrix, var time: Long)
    private val echoes = ArrayDeque<Echo>()
    private var lastTime = -1L
    private var lastId = -1f
    private var valid = false
    private var masked = false
    private var dx = 0f
    private var dy = 0f

    fun clear() {
        echoes.clear()
        trail?.clear()
        lastTime = -1L
        valid = false
        masked = false
    }

    // Only sample the color frame when an echo is due. Export can therefore
    // keep the full-resolution original in GPU memory for all other frames.
    fun update(timeUs: Long, frame: FloatArray, mask: Bitmap?, source: () -> Bitmap?) {
        val tracked = frame[8] == 1f
        val predicted = frame[8] == 2f
        if ((!tracked && !predicted) || lastId != frame[12] || timeUs <= lastTime ||
            timeUs-lastTime > 250_000) clear()
        if (!tracked && !predicted) return
        lastId = frame[12]
        lastTime = timeUs
        scene.update(frame)
        // Keep frozen cutouts registered through brief occlusions, without
        // ever adding the occluder to the sequence.
        for (echo in echoes) echo.pose.postConcat(scene.delta)
        valid = tracked
        masked = tracked && mask != null && matte != null
        if (predicted) {
            trail?.clear()
            return
        }
        trail?.add(timeUs,frame,scene.delta,options.durationUs)
        if (mask == null || matte == null) return
        matte.eraseColor(Color.TRANSPARENT)
        matteCanvas!!.drawBitmap(mask,pose.at(frame,mask,w,h),filter)
        dx = (frame[23]*w*.035f).coerceIn(-w*.06f,w*.06f)
        dy = (frame[24]*h*.035f).coerceIn(-h*.06f,h*.06f)
        if (options.mode != EffectMode.ECHO) return
        if (options.freeze && echoes.size == options.copies) return
        val last = echoes.lastOrNull()
        if (last != null && timeUs-last.time < options.durationUs/options.copies) return
        val image = source() ?: return
        val echo = if (echoes.size < options.copies) {
            Echo(Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888), Matrix(),timeUs)
        } else echoes.removeFirst()
        echo.time = timeUs
        echo.pose.reset()
        echo.bitmap.eraseColor(Color.TRANSPARENT)
        Canvas(echo.bitmap).apply {
            drawBitmap(matte,0f,0f,null)
            drawBitmap(image,0f,0f,cut)
        }
        echoes.add(echo)
    }

    // For Pop and background blur the shader needs only the alpha channel.
    fun drawLayer(canvas: Canvas, frame: FloatArray) {
        if (!valid) return
        trail?.draw(canvas,frame,options)
        if (!masked) return
        if (options.mode == EffectMode.ECHO) {
            for (echo in echoes) {
                val age = lastTime-echo.time
                val fade = if (options.freeze) .85f else (1f-age.toFloat()/options.durationUs).coerceAtLeast(0f)
                filter.alpha = (fade*options.strength*220).toInt()
                canvas.drawBitmap(echo.bitmap,echo.pose,filter)
            }
            filter.alpha = 255
            // Do not tint the current subject where a ghost overlaps it.
            canvas.drawBitmap(matte!!,0f,0f,erase)
        } else canvas.drawBitmap(matte!!,0f,0f,null)
    }

    val backgroundStrength get() = if (masked) options.strength else 0f
    val blurX get() = dx/w
    val blurY get() = dy/h

    fun drawPreview(canvas: Canvas, frame: FloatArray, source: Bitmap?) {
        if (!valid) return
        if (trail != null) return trail.draw(canvas,frame,options)
        if (!masked || source == null) return
        val saved = canvas.saveLayer(0f,0f,w.toFloat(),h.toFloat(),null)
        when (options.mode) {
            EffectMode.POP -> canvas.drawBitmap(source,0f,0f,mono)
            EffectMode.ECHO -> drawLayer(canvas,frame)
            EffectMode.LOCK -> {
                // Approximate a directional shutter with a short exposure stack.
                for (i in 0..6) {
                    filter.alpha = (255*options.strength/(i+1)).toInt()
                    canvas.drawBitmap(source,dx*(i/6f-.5f),dy*(i/6f-.5f),filter)
                }
                filter.alpha = 255
            }
            else -> Unit
        }
        if (options.mode != EffectMode.ECHO) canvas.drawBitmap(matte!!,0f,0f,erase)
        canvas.restoreToCount(saved)
    }
}

// A subject effect temporarily overrides the saved start-frame lock.
internal fun EffectSettings.framing(saved: Stabilization): Stabilization = when {
    lock -> Stabilization(128 or Stabilization.FOLLOW or (intensity shl 8) or
        (anchorX shl 16) or (anchorY shl 24),true)
    active -> Stabilization((saved.options and Stabilization.START_FRAME.inv()) or
        Stabilization.FOLLOW,saved.live)
    else -> saved
}
