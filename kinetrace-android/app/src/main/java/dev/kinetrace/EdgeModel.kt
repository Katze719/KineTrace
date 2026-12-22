package dev.kinetrace

import android.content.Context
import android.graphics.RectF
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.masktracker.MaskTracker
import com.google.mediapipe.tasks.vision.masktracker.MaskTrackerOptions
import com.google.mediapipe.tasks.vision.masktracker.ObjectSelection
import java.nio.ByteBuffer

internal data class Prompt(val box: FloatArray, val x: Float, val y: Float, val drag: Boolean,
                           val detail: Boolean = false)

internal class EdgeModel(context: Context, gpu: Boolean) : AutoCloseable {
    private val tracker = MaskTracker.createFromOptions(context, MaskTrackerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath("edgetam/model.task")
            .setDelegate(if (gpu) Delegate.GPU else Delegate.CPU).build())
        .setRunningMode(RunningMode.VIDEO)
        .setMaskType(MaskTrackerOptions.MaskType.OBJECT_MASKS)
        .setEnableRoiTracking(true)
        .build())

    private var segmenter = runCatching { TapSegmenter(context) }
        .onFailure { Log.w("EdgeModel","Object segmenter unavailable",it) }.getOrNull()

    private fun addBox(b: FloatArray) {
        tracker.addObject(1,ObjectSelection.ofBox(RectF(b[0],b[1],b[0]+b[2],b[1]+b[3])))
    }

    // A drawn box and a detail tap are explicit instructions. Only a
    // whole-object tap needs an extra segmentation pass on the first frame.
    private fun select(rgba: ByteBuffer, w: Int, h: Int, prompt: Prompt): Prompt? {
        tracker.reset()
        if (prompt.drag) {
            addBox(prompt.box)
            return null
        }
        if (prompt.detail) {
            tracker.addObject(1,ObjectSelection.ofPositivePoint(prompt.x,prompt.y))
            return prompt
        }
        try {
            segmenter?.segment(rgba,w,h,prompt)?.use {
                tracker.addObject(1,it)
                return prompt
            }
        } catch (e: Exception) {
            Log.w("EdgeModel","Falling back to edge detection",e)
            segmenter?.close()
            segmenter = null
            tracker.reset()
        }
        val target = SubjectBounds.select(rgba,w,h,prompt)
        if (target.drag) {
            addBox(target.box)
            return prompt
        }
        tracker.addObject(1,ObjectSelection.ofPositivePoint(prompt.x,prompt.y))
        return null
    }

    fun track(rgba: ByteBuffer, width: Int, height: Int, timeMs: Long, prompt: Prompt?,
              consume: (RectF, Float, Float, Int, Int, ByteBuffer) -> Unit) {
        val retry = prompt?.let { trace("mask prompt") { select(rgba,width,height,it) } }
        rgba.rewind()
        val image = ByteBufferImageBuilder(rgba, width, height, MPImage.IMAGE_FORMAT_RGBA).build()
        try {
            fun evaluate(time: Long, verify: Prompt?): Boolean {
                val result = trace("EdgeTAM") { tracker.trackForVideo(image,time) }
                try {
                    val obj = result.trackedObjects().firstOrNull() ?: return false
                    val mask = result.masks().firstOrNull() ?: return false
                    val bytes = ByteBufferExtractor.extract(mask)
                    if (verify != null) {
                        val x = (verify.x*mask.width).toInt().coerceIn(0,mask.width-1)
                        val y = (verify.y*mask.height).toInt().coerceIn(0,mask.height-1)
                        if (obj.score()<=0 || obj.iouPrediction()<.45f || bytes[(y*mask.width+x)*4]>=0)
                            return false
                    }
                    trace("mask render") {
                        consume(obj.boundingBox(),obj.score(),obj.iouPrediction(),mask.width,mask.height,bytes)
                    }
                    return true
                } finally { result.masks().forEach { it.close() } }
            }
            // Retry once on the same frame. Keep an uncertain detail local,
            // or drop an inferred object mask that missed the tap.
            if (!evaluate(timeMs,retry) && retry != null) {
                tracker.reset()
                if (retry.detail) addBox(retry.box)
                else tracker.addObject(1,ObjectSelection.ofPositivePoint(retry.x,retry.y))
                evaluate(timeMs+1,null)
            }
        } finally { image.close() }
    }

    override fun close() {
        segmenter?.close()
        tracker.close()
    }
}
