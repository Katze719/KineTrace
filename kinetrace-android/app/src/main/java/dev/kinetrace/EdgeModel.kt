package dev.kinetrace

import android.content.Context
import android.graphics.RectF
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

internal data class Prompt(val box: FloatArray, val x: Float, val y: Float, val drag: Boolean)

internal class EdgeModel(context: Context, gpu: Boolean) : AutoCloseable {
    private val tracker = MaskTracker.createFromOptions(context, MaskTrackerOptions.builder()
        .setBaseOptions(BaseOptions.builder().setModelAssetPath("edgetam/model.task")
            .setDelegate(if (gpu) Delegate.GPU else Delegate.CPU).build())
        .setRunningMode(RunningMode.VIDEO)
        .setMaskType(MaskTrackerOptions.MaskType.OBJECT_MASKS)
        .setEnableRoiTracking(true)
        .build())

    fun track(rgba: ByteBuffer, width: Int, height: Int, timeMs: Long, prompt: Prompt?,
              consume: (RectF, Float, Float, Int, Int, ByteBuffer) -> Unit) {
        val target = prompt?.let { SubjectBounds.select(rgba,width,height,it) }
        if (target != null) {
            tracker.reset()
            val b = target.box
            tracker.addObject(1, if (target.drag) ObjectSelection.ofBox(
                RectF(b[0], b[1], b[0]+b[2], b[1]+b[3]))
                else ObjectSelection.ofPositivePoint(target.x, target.y))
        }
        rgba.rewind()
        val image = ByteBufferImageBuilder(rgba, width, height, MPImage.IMAGE_FORMAT_RGBA).build()
        try {
            fun evaluate(time: Long, verify: Prompt?): Boolean {
                val result = tracker.trackForVideo(image,time)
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
                    consume(obj.boundingBox(),obj.score(),obj.iouPrediction(),mask.width,mask.height,bytes)
                    return true
                } finally { result.masks().forEach { it.close() } }
            }
            // An inferred box must actually segment the tapped point. Retry
            // once on this same image with the unmodified tap if it misses.
            val inferred = prompt?.takeIf { target !== it }
            if (!evaluate(timeMs,inferred) && inferred != null) {
                tracker.reset()
                tracker.addObject(1,ObjectSelection.ofPositivePoint(inferred.x,inferred.y))
                evaluate(timeMs+1,null)
            }
        } finally { image.close() }
    }

    override fun close() = tracker.close()
}
